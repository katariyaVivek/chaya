//! The moments of a video worth watching on their own, found by the person's AI model (`ai`), as Vimpo's AI
//! Highlights: the model is given the video's title and its subtitles, numbered line by line, and answers with ranges
//! of lines, each with a title and the reason it stands out. Chaya checks every range (inside the video, in order,
//! not overlapping) and turns lines into times, so a highlight starts with a line and never in the middle of a word.
//!
//! A long video goes in parts, each asked for its share of the highlights with a score, and the best are kept.

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::sync::watch;

use crate::ai::{self, AiError, Ask, Endpoint};
use crate::subtitles::Line;

/// A part of the subtitles in one request, at most this many characters of them.
const PART: usize = 60_000;
/// How long the model's answer may run (Anthropic's protocol asks).
const MAX_TOKENS: u32 = 4_096;
/// The most highlights asked for, and the fewest.
pub const MOST: usize = 20;

/// A highlight: its title, why it stands out, its lines (from 0, both included), and its times in milliseconds.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Highlight {
    pub title: String,
    pub reason: String,
    pub first: usize,
    pub last: usize,
    pub start: u64,
    pub end: u64,
}

const SYSTEM: &str = "You find the moments of a video worth watching on their own: a clear claim, a striking story, \
a turn, a joke that lands, a useful answer. Each is a run of whole lines that makes sense without the rest, usually \
twenty seconds to two minutes long. Give each a short title (a few words, no quotes) and the reason it stands out \
(one short sentence). Answer with one JSON object and nothing else.";

/// What highlights are found in: the video's title, its subtitles, and the language they are in ("French"), which the
/// titles and reasons are written in too.
pub struct Video<'a> {
    pub title: &'a str,
    pub lines: &'a [Line],
    pub language: &'a str,
}

/// Finds about `count` highlights in `video` with `model`; the best of them, in the order they come in the video.
/// `stop` turning true stops it.
pub async fn find(
    endpoint: &Endpoint,
    model: &str,
    video: &Video<'_>,
    count: usize,
    stop: &watch::Receiver<bool>,
) -> Result<Vec<Highlight>, AiError> {
    let lines = video.lines;
    let count = count.clamp(1, MOST);
    let parts = parts(lines);
    let mut found: Vec<(f64, Highlight)> = Vec::new();
    for (from, to) in &parts {
        // Each part asked for its share, and a little more to choose from.
        let share = (count * (to - from)).div_ceil(lines.len().max(1)).max(1) + usize::from(parts.len() > 1);
        let user = question(video, *from, *to, share);
        let ask = Ask { model, system: SYSTEM, user: &user, max_tokens: MAX_TOKENS };
        let mut stop = stop.clone();
        let mut reply = Err(AiError::NotJson);
        // A reply that isn't the JSON asked for, once more.
        for _ in 0..2 {
            reply = tokio::select! {
                reply = ai::ask_json(endpoint, &ask, |v| v["highlights"].is_array()) => reply,
                _ = stop.wait_for(|stopped| *stopped) => return Err(AiError::Stopped),
            };
            if !matches!(reply, Err(AiError::NotJson)) {
                break;
            }
        }
        found.extend(read(&reply?, lines, *from, *to));
    }
    Ok(best(found, count))
}

/// The subtitles in parts of at most `PART` characters, as (first line, line after the last).
fn parts(lines: &[Line]) -> Vec<(usize, usize)> {
    let mut parts = Vec::new();
    let (mut from, mut chars) = (0, 0);
    for (i, line) in lines.iter().enumerate() {
        let line_chars = line.text.chars().count();
        if chars > 0 && chars + line_chars > PART {
            parts.push((from, i));
            from = i;
            chars = 0;
        }
        chars += line_chars + 16;
    }
    if from < lines.len() {
        parts.push((from, lines.len()));
    }
    parts
}

fn clock(ms: u64) -> String {
    let seconds = ms / 1000;
    format!("{}:{:02}", seconds / 60, seconds % 60)
}

/// The question for lines `from..to`: the title, the lines numbered (from 1, with their times), and how many to find.
fn question(video: &Video<'_>, from: usize, to: usize, count: usize) -> String {
    let (title, lines) = (video.title, video.lines);
    let numbered: Vec<String> = (from..to)
        .map(|n| format!("{} [{}] {}", n + 1, clock(lines[n].start), lines[n].text.replace('\n', " ")))
        .collect();
    format!(
        "Video title: {title}\n\nIts subtitles, line by line (number [time] text):\n{lines}\n\nFind the {count} best \
         highlights in these lines. Answer with {{\"highlights\": [{{\"from\": first line's number, \"to\": last \
         line's number, \"title\": \"…\", \"reason\": \"…\", \"score\": 1 to 10}}]}}, using only the numbers {first} to \
         {last}. Write the titles and reasons in {language}.",
        lines = numbered.join("\n"),
        language = video.language,
        first = from + 1,
        last = to,
    )
}

/// The highlights in a reply that can be used: inside lines `from..to`, the right way round, with a title; a range
/// given backwards is turned round, and its times come from its lines. Each with its score (5 when not given).
fn read(reply: &Value, lines: &[Line], from: usize, to: usize) -> Vec<(f64, Highlight)> {
    let number = |v: &Value| -> Option<usize> {
        if let Some(n) = v.as_u64() {
            return usize::try_from(n).ok();
        }
        if let Some(n) = v.as_f64() {
            if n.is_finite() && n >= 0.0 && n.fract() == 0.0 && n < (u64::MAX as f64) {
                return usize::try_from(n as u64).ok();
            }
            return None;
        }
        v.as_str()?.trim().parse().ok()
    };
    reply["highlights"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|item| {
            let (a, b) = (number(&item["from"])?, number(&item["to"])?);
            let (first, last) = (a.min(b).checked_sub(1)?, a.max(b).checked_sub(1)?);
            if first < from || last >= to {
                return None;
            }
            let title = item["title"].as_str()?.trim().trim_matches('"').chars().take(80).collect::<String>();
            if title.is_empty() {
                return None;
            }
            let reason = item["reason"].as_str().unwrap_or("").trim().chars().take(240).collect::<String>();
            let score = item["score"].as_f64().unwrap_or(5.0);
            let (start, end) = (lines[first].start, lines[last].end);
            Some((score, Highlight { title, reason, first, last, start, end }))
        })
        .collect()
}

/// The `count` best highlights by score, none overlapping another, in the order they come in the video.
fn best(mut found: Vec<(f64, Highlight)>, count: usize) -> Vec<Highlight> {
    found.sort_by(|a, b| b.0.total_cmp(&a.0));
    let mut kept: Vec<Highlight> = Vec::new();
    for (_, highlight) in found {
        let overlaps = kept.iter().any(|k| highlight.first <= k.last && k.first <= highlight.last);
        if !overlaps && kept.len() < count {
            kept.push(highlight);
        }
    }
    kept.sort_by_key(|h| h.first);
    kept
}

#[cfg(test)]
mod tests {
    use serde::Deserialize;
    use serde_json::json;

    use super::*;
    use crate::ai::stand_in::{Answer, StandIn};
    use crate::ai::Settings;

    const FIXTURE: &str = include_str!("../tests/fixtures/highlights.json");

    #[derive(Deserialize)]
    struct Fixture {
        find_cases: Vec<FindCase>,
        prose_reply: ProseReplyCase,
        long_video_parts: LongVideoPartsCase,
    }

    #[derive(Deserialize)]
    struct FindCase {
        name: String,
        title: String,
        language: String,
        line_count: usize,
        ask_count: usize,
        reply_highlights: Value,
        expected: Vec<ExpectedHighlight>,
        prompt_contains: Vec<String>,
    }

    #[derive(Deserialize)]
    struct ExpectedHighlight {
        title: String,
        reason: String,
        first: usize,
        last: usize,
        start: u64,
        end: u64,
    }

    #[derive(Deserialize)]
    struct ProseReplyCase {
        title: String,
        language: String,
        line_count: usize,
        ask_count: usize,
        prose: String,
        expected_requests: usize,
    }

    #[derive(Deserialize)]
    struct LongVideoPartsCase {
        title: String,
        language: String,
        line_count: usize,
        step_ms: u64,
        duration_ms: u64,
        line_text: String,
        ask_count: usize,
        max_overhead: usize,
    }

    fn endpoint(stand_in: &StandIn) -> Endpoint {
        let settings =
            Settings { service: Some("openai".into()), address: Some(stand_in.url("/v1")), model: Some("m".into()) };
        Endpoint::new(&settings, Some("k".into())).unwrap()
    }

    /// `count` lines, each 4 s long with a second between.
    fn lines(count: usize) -> Vec<Line> {
        (0..count as u64)
            .map(|i| Line { start: i * 5_000, end: i * 5_000 + 4_000, text: format!("Line {} of the talk.", i + 1) })
            .collect()
    }

    fn answering(highlights: Value) -> StandIn {
        let content = json!({"highlights": highlights}).to_string();
        let body = json!({"choices": [{"message": {"content": content}}]}).to_string();
        StandIn::start(vec![("/v1/chat/completions", Answer::ok(body))])
    }

    async fn run(
        stand_in: &StandIn,
        title: &str,
        lines: &[Line],
        language: &str,
        count: usize,
    ) -> Result<Vec<Highlight>, AiError> {
        let (_tx, stop) = watch::channel(false);
        let video = Video { title, lines, language };
        find(&endpoint(stand_in), "m", &video, count, &stop).await
    }

    #[tokio::test]
    async fn shared_fixture_find_cases_match() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();
        for case in &fixture.find_cases {
            let stand_in = answering(case.reply_highlights.clone());
            let found =
                run(&stand_in, &case.title, &lines(case.line_count), &case.language, case.ask_count).await.unwrap();
            let actual: Vec<(&str, &str, usize, usize, u64, u64)> =
                found.iter().map(|h| (h.title.as_str(), h.reason.as_str(), h.first, h.last, h.start, h.end)).collect();
            let expected: Vec<(&str, &str, usize, usize, u64, u64)> = case
                .expected
                .iter()
                .map(|h| (h.title.as_str(), h.reason.as_str(), h.first, h.last, h.start, h.end))
                .collect();
            assert_eq!(actual, expected, "case {}", case.name);
            if !case.prompt_contains.is_empty() {
                let body: Value = serde_json::from_str(&stand_in.sent()[0].body).unwrap();
                let user = body["messages"][1]["content"].as_str().unwrap();
                for needle in &case.prompt_contains {
                    assert!(user.contains(needle), "case {} prompt missing {needle:?}", case.name);
                }
            }
        }
    }

    #[tokio::test]
    async fn shared_fixture_prose_reply_is_retried_once() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();
        let case = &fixture.prose_reply;
        let body = json!({"choices": [{"message": {"content": case.prose}}]});
        let stand_in = StandIn::start(vec![("/v1/chat/completions", Answer::ok(body.to_string()))]);
        assert_eq!(
            run(&stand_in, &case.title, &lines(case.line_count), &case.language, case.ask_count).await,
            Err(AiError::NotJson)
        );
        assert_eq!(stand_in.sent().len(), case.expected_requests);
    }

    #[test]
    fn shared_fixture_long_video_goes_in_parts() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();
        let case = &fixture.long_video_parts;
        let long: Vec<Line> = (0..case.line_count as u64)
            .map(|i| Line {
                start: i * case.step_ms,
                end: i * case.step_ms + case.duration_ms,
                text: case.line_text.clone(),
            })
            .collect();
        let parts = parts(&long);
        assert!(parts.len() > 1, "{parts:?}");
        assert_eq!(parts.first().unwrap().0, 0);
        assert_eq!(parts.last().unwrap().1, long.len());
        assert!(parts.windows(2).all(|p| p[0].1 == p[1].0), "every line in one part");
        let video = Video { title: &case.title, lines: &long, language: &case.language };
        let question = question(&video, parts[1].0, parts[1].1, case.ask_count);
        assert!(question.len() < PART + case.max_overhead);
        assert!(question.contains(&format!("using only the numbers {} to {}", parts[1].0 + 1, parts[1].1)));
    }

    #[test]
    fn parts_counts_unicode_scalar_values_not_utf8_bytes() {
        let emoji_lines = vec![
            Line { start: 0, end: 4_000, text: "😀".repeat(25_000) },
            Line { start: 5_000, end: 9_000, text: "😀".repeat(25_000) },
        ];
        assert_eq!(parts(&emoji_lines), vec![(0, 2)]);

        let cjk_lines = vec![
            Line { start: 0, end: 4_000, text: "漢".repeat(25_000) },
            Line { start: 5_000, end: 9_000, text: "漢".repeat(25_000) },
        ];
        assert_eq!(parts(&cjk_lines), vec![(0, 2)]);
    }

    #[tokio::test]
    async fn read_and_find_accept_integer_floats_and_reject_invalid_floats() {
        let subtitle_lines = lines(5);
        let highlights = json!([
            {"from": 1.0, "to": 3.0, "title": "Integer float", "reason": "Accepted.", "score": 9},
            {"from": 1.5, "to": 2, "title": "Fractional from", "reason": "Rejected."},
            {"from": 1, "to": 2.5, "title": "Fractional to", "reason": "Rejected."},
            {"from": -1.0, "to": 2.0, "title": "Negative", "reason": "Rejected."},
            {"from": 1e30, "to": 2.0, "title": "Overflow", "reason": "Rejected."},
        ]);
        let expected = Highlight {
            title: "Integer float".into(),
            reason: "Accepted.".into(),
            first: 0,
            last: 2,
            start: subtitle_lines[0].start,
            end: subtitle_lines[2].end,
        };

        let parsed = read(&json!({"highlights": highlights}), &subtitle_lines, 0, subtitle_lines.len());
        assert_eq!(parsed, vec![(9.0, expected.clone())]);

        let stand_in = answering(highlights);
        let found = run(&stand_in, "Float talk", &subtitle_lines, "English", 5).await.unwrap();
        assert_eq!(found, vec![expected]);
    }
}

//! Subtitles: read from SRT and WebVTT into lines, the line shown at a time, which of a site's tracks to save with a
//! video, and the SRT files kept next to it ("name.en.srt"), where VLC and other players find them too.
//!
//! Chaya draws subtitles itself rather than with `<track>`, so a later step can stack two languages and style each;
//! the window gets the lines and a timeline of which one shows when (`timeline`).

use std::collections::{BTreeMap, BinaryHeap};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::media::{Media, SubtitleTrack};

/// One subtitle line: shown from `start` until `end` (milliseconds), its text without styling, lines joined by "\n".
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Line {
    pub start: u64,
    pub end: u64,
    pub text: String,
}

/// Reads SRT or WebVTT (told apart by nothing: both are blocks of a timing line and text) into lines, in the order
/// they start. Blocks without a timing line (VTT's header, NOTE, STYLE and REGION, an SRT's stray numbers) are left
/// out, as are lines with no text once their styling is taken off.
pub fn parse(text: &str) -> Vec<Line> {
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    // YouTube's machine captions roll: each line comes again at the top of the next, with each word's time inside it.
    let rolling = text.contains("><c>") || has_inline_times(text);
    let mut lines: Vec<Line> = Vec::new();
    let mut cue: Cue = None;
    // A text line right after a line of spaces, kept apart: when a timing line follows it, it was the next block's
    // number, in a file whose blocks are parted by spaces instead of empty lines.
    let mut after_spaces = false;
    let mut maybe_number = false;
    for raw in text.lines() {
        let line = raw.trim_end_matches('\r');
        if let Some((start, end)) = timing(line) {
            if maybe_number {
                if let Some((_, _, text)) = cue.as_mut() {
                    text.pop();
                }
            }
            close(&mut cue, &mut lines);
            cue = Some((start, end, Vec::new()));
            (after_spaces, maybe_number) = (false, false);
        } else if line.is_empty() {
            close(&mut cue, &mut lines);
            (after_spaces, maybe_number) = (false, false);
        } else if let Some((_, _, text)) = cue.as_mut() {
            maybe_number = after_spaces;
            after_spaces = line.trim().is_empty();
            text.push(line.to_string());
        }
    }
    close(&mut cue, &mut lines);
    lines.sort_by_key(|l| l.start);
    if rolling {
        settle_rolling(&mut lines);
    }
    lines
}

type Cue = Option<(u64, u64, Vec<String>)>;

/// Ends the cue being read, keeping it when it has text and lasts.
fn close(cue: &mut Cue, lines: &mut Vec<Line>) {
    if let Some((start, end, text)) = cue.take() {
        let text = text.iter().map(|l| clean(l)).filter(|l| !l.is_empty()).collect::<Vec<_>>().join("\n");
        if !text.is_empty() && end > start {
            lines.push(Line { start, end, text });
        }
    }
}

/// YouTube's machine captions as one line after another: the line carried over from the cue before is taken off
/// each cue, and the moments a cue only holds what was already shown are left out.
fn settle_rolling(lines: &mut Vec<Line>) {
    let mut shown: Vec<String> = Vec::new();
    lines.retain_mut(|line| {
        let mut rows: Vec<&str> = line.text.split('\n').collect();
        while rows.first().is_some_and(|row| shown.iter().any(|s| s == row)) {
            rows.remove(0);
        }
        let kept = rows.join("\n");
        shown = line.text.split('\n').map(str::to_string).collect();
        if kept.is_empty() {
            return false;
        }
        line.text = kept;
        true
    });
}

fn has_inline_times(text: &str) -> bool {
    text.match_indices('<').any(|(i, _)| {
        let rest = &text[i + 1..];
        rest.find('>').is_some_and(|close| time(&rest[..close]).is_some())
    })
}

/// "00:01:02,500 --> 00:01:04,000" (SRT) or "01:02.500 --> 01:04.000 align:start" (VTT, with its cue settings).
fn timing(line: &str) -> Option<(u64, u64)> {
    let (start, rest) = line.split_once("-->")?;
    let end = rest.split_whitespace().next()?;
    Some((time(start.trim())?, time(end)?))
}

/// "hh:mm:ss,ttt", "hh:mm:ss.ttt" or "mm:ss.ttt", in milliseconds; a fraction of fewer than three digits is read
/// as the decimal it is.
fn time(text: &str) -> Option<u64> {
    let (clock, fraction) = match text.split_once([',', '.']) {
        Some((clock, fraction)) => (clock, fraction),
        None => (text, ""),
    };
    let parts: Vec<&str> = clock.split(':').collect();
    if !(2..=3).contains(&parts.len()) || fraction.len() > 3 {
        return None;
    }
    let number = |s: &str| (!s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())).then(|| s.parse::<u64>().ok())?;
    let mut seconds = 0;
    for (i, part) in parts.iter().enumerate() {
        let n = number(part)?;
        if i > 0 && n >= 60 {
            return None;
        }
        seconds = seconds * 60 + n;
    }
    let millis = match fraction {
        "" => 0,
        f => number(f)? * 10u64.pow(3 - f.len() as u32),
    };
    Some(seconds * 1000 + millis)
}

/// A text line without its styling: HTML-like tags (`<i>`, `<font>`, VTT's `<c.yellow>`, `<v Name>` and word times),
/// SSA overrides (`{\an8}`), and entities read as the characters they stand for.
fn clean(line: &str) -> String {
    let mut out = String::with_capacity(line.len());
    let mut chars = line.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '<' if line.contains('>') => {
                for c in chars.by_ref() {
                    if c == '>' {
                        break;
                    }
                }
            }
            '{' if chars.peek() == Some(&'\\') => {
                for c in chars.by_ref() {
                    if c == '}' {
                        break;
                    }
                }
            }
            c => out.push(c),
        }
    }
    let out = out
        .replace("&nbsp;", " ")
        .replace("&lrm;", "")
        .replace("&rlm;", "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&amp;", "&");
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Lines as an SRT file, numbered from 1.
pub fn to_srt(lines: &[Line]) -> String {
    let stamp =
        |ms: u64| format!("{:02}:{:02}:{:02},{:03}", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000);
    let mut out = String::new();
    for (i, line) in lines.iter().enumerate() {
        out.push_str(&format!("{}\n{} --> {}\n{}\n\n", i + 1, stamp(line.start), stamp(line.end), line.text));
    }
    out
}

/// A stretch of time and the line shown in it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct Span {
    pub start: u64,
    pub end: u64,
    /// Its index in the lines.
    pub line: usize,
}

/// Which line shows when: stretches that do not overlap, in order, with nothing between lines. Where two lines
/// overlap, the one that started later shows; when it ends, an earlier one still running shows again. The window
/// finds the line at a time in this by halving.
pub fn timeline(lines: &[Line]) -> Vec<Span> {
    let mut edges: Vec<u64> = Vec::with_capacity(lines.len().saturating_mul(2));
    let mut starts: Vec<(u64, usize)> = Vec::with_capacity(lines.len());
    for (i, l) in lines.iter().enumerate() {
        if l.start < l.end {
            edges.push(l.start);
            edges.push(l.end);
            starts.push((l.start, i));
        }
    }
    if edges.len() < 2 {
        return Vec::new();
    }
    edges.sort_unstable();
    edges.dedup();
    starts.sort_unstable_by_key(|&(start, _)| start);

    let mut active: BinaryHeap<usize> = BinaryHeap::new();
    let mut next_start = 0usize;
    let mut spans: Vec<Span> = Vec::new();
    for pair in edges.windows(2) {
        let (start, end) = (pair[0], pair[1]);
        while next_start < starts.len() && starts[next_start].0 <= start {
            active.push(starts[next_start].1);
            next_start += 1;
        }
        while active.peek().is_some_and(|&i| lines[i].end <= start) {
            active.pop();
        }
        let Some(&line) = active.peek() else { continue };
        match spans.last_mut() {
            Some(last) if last.line == line && last.end == start => last.end = end,
            _ => spans.push(Span { start, end, line }),
        }
    }
    spans
}

/// The line shown at `at` milliseconds, by its index, from `timeline`'s spans.
pub fn line_at(spans: &[Span], at: u64) -> Option<usize> {
    let i = spans.partition_point(|s| s.start <= at).checked_sub(1)?;
    (at < spans[i].end).then_some(spans[i].line)
}

/// A site's subtitles to fetch for a download, in the language its file is named by ("en"), with the headers the
/// site's server expects (the video's own).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct FromSite {
    pub language: String,
    pub url: String,
    #[serde(default, serialize_with = "crate::download::http::serialize_without_credentials")]
    pub headers: BTreeMap<String, String>,
}

/// The headers to send for subtitles at `subtitles_url`, from those of the video's file at `file_url`: all of them
/// when both use HTTP(S) and share the same origin, otherwise without credential headers (`Cookie`, `Authorization`,
/// `Proxy-Authorization`) so a sign-in never goes to another origin.
pub fn headers_for(
    subtitles_url: &str,
    file_url: &str,
    headers: &BTreeMap<String, String>,
) -> BTreeMap<String, String> {
    crate::download::http::headers_for_url(subtitles_url, file_url, headers)
}

/// The subtitles to save with a video from `media`, fetched with `headers` (its file's, filtered for `file_url`).
pub fn to_save(media: &Media, file_url: &str, headers: &BTreeMap<String, String>) -> Option<FromSite> {
    let track = pick(&media.subtitles, media.language.as_deref())?;
    Some(FromSite {
        language: file_language(&track.language)?,
        url: track.url.clone(),
        headers: headers_for(&track.url, file_url, headers),
    })
}

/// Which of a site's tracks is saved with a video in `language` (the video's own, when the site says): its own
/// language's subtitles, then a machine caption in that language (yt-dlp marks the original one "-orig"); a video
/// whose language is not known gets the site's first subtitles. Machine captions in other languages are machine
/// translations, never taken.
pub fn pick<'a>(tracks: &'a [SubtitleTrack], language: Option<&str>) -> Option<&'a SubtitleTrack> {
    let base = |tag: &str| tag.split(['-', '_']).next().unwrap_or("").to_ascii_lowercase();
    let own = language.map(base).filter(|l| !l.is_empty());
    let made = || tracks.iter().filter(|t| !t.automatic);
    let machine = || tracks.iter().filter(|t| t.automatic);
    match &own {
        Some(own) => made()
            .find(|t| base(&t.language) == *own)
            .or_else(|| machine().find(|t| t.language.ends_with("-orig") && base(&t.language) == *own))
            .or_else(|| machine().find(|t| base(&t.language) == *own)),
        None => made().next().or_else(|| machine().find(|t| t.language.ends_with("-orig"))),
    }
}

/// The language as it is written into a file name: "en", "pt-BR", "zh-Hans"; YouTube's "-orig" mark and a named
/// track's own suffix ("en-nP7-2PuUl7o") are left off. None when nothing in it names a language.
pub fn file_language(tag: &str) -> Option<String> {
    let tag = tag.strip_suffix("-orig").unwrap_or(tag);
    let mut parts = tag.split(['-', '_']);
    let first = parts.next()?;
    if !(2..=3).contains(&first.len()) || !first.bytes().all(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    let mut out = first.to_ascii_lowercase();
    for part in parts {
        let script = part.len() == 4 && part.bytes().all(|b| b.is_ascii_alphabetic());
        let region = (part.len() == 2 && part.bytes().all(|b| b.is_ascii_alphabetic()))
            || (part.len() == 3 && part.bytes().all(|b| b.is_ascii_digit()));
        if !(script || region) {
            break;
        }
        out.push('-');
        out.push_str(part);
    }
    Some(out)
}

/// Where subtitles in `language` are kept for the video at `video`: "Clip (720p).en.srt" beside "Clip (720p).mp4".
pub fn file_for(video: &Path, language: &str) -> PathBuf {
    let stem = video.file_stem().unwrap_or_default().to_string_lossy();
    video.with_file_name(format!("{stem}.{language}.srt"))
}

/// A subtitles file found next to a video, and the language its name gives (None for "Clip.srt").
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Found {
    pub language: Option<String>,
    pub path: PathBuf,
}

/// The SRT and VTT files next to the video at `video` that belong to it ("Clip.srt", "Clip.en.srt", "Clip.pt-BR.vtt"),
/// by language; not another video's ("Clip (1).en.srt").
pub fn files_for(video: &Path) -> Vec<Found> {
    let (Some(folder), Some(stem)) = (video.parent(), video.file_stem().and_then(|s| s.to_str())) else {
        return Vec::new();
    };
    let Ok(entries) = std::fs::read_dir(folder) else { return Vec::new() };
    let mut found: Vec<Found> = entries
        .filter_map(Result::ok)
        .filter_map(|entry| {
            let name = entry.file_name().into_string().ok()?;
            let language = belongs_to(&name, stem)?;
            entry.file_type().ok()?.is_file().then(|| Found { language, path: entry.path() })
        })
        .collect();
    found.sort_by(|a, b| a.language.cmp(&b.language).then(a.path.cmp(&b.path)));
    found
}

/// Whether the file `name` holds subtitles for the video whose name without its extension is `stem` ("Clip.srt",
/// "Clip.en.srt", "Clip.pt-BR.vtt"), and in which language (None for "Clip.srt"); None when it does not.
pub fn belongs_to(name: &str, stem: &str) -> Option<Option<String>> {
    let (rest, ext) = name.rsplit_once('.')?;
    if !(ext.eq_ignore_ascii_case("srt") || ext.eq_ignore_ascii_case("vtt")) {
        return None;
    }
    if rest == stem {
        return Some(None);
    }
    let tag = rest.strip_prefix(stem)?.strip_prefix('.')?;
    Some(Some(file_language(tag).filter(|l| l.len() == tag.len())?))
}

/// What deleting a language's subtitles did: the files deleted, and those left because Chaya may not delete them (the
/// person's own).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Deleted {
    pub deleted: Vec<PathBuf>,
    pub left: Vec<PathBuf>,
}

/// Deletes the subtitles in `language` (None: "Clip.srt", which names none) next to the video at `video`: each of its
/// files `allowed` lets go, and no other language's or video's. Stops at the first that can't be deleted.
pub fn delete_language(
    video: &Path,
    language: Option<&str>,
    allowed: impl Fn(&Path) -> bool,
) -> std::io::Result<Deleted> {
    let mut done = Deleted::default();
    for found in files_for(video).into_iter().filter(|f| f.language.as_deref() == language) {
        if allowed(&found.path) {
            std::fs::remove_file(&found.path)?;
            done.deleted.push(found.path);
        } else {
            done.left.push(found.path);
        }
    }
    Ok(done)
}

/// One language's subtitles for a video, as the player gets them: the lines, and which shows when.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Track {
    pub language: Option<String>,
    pub lines: Vec<Line>,
    pub spans: Vec<Span>,
}

/// Every language of subtitles kept next to the video at `video`, read; files that hold no lines are left out.
pub fn tracks_for(video: &Path) -> Vec<Track> {
    files_for(video)
        .into_iter()
        .filter_map(|found| {
            let bytes = std::fs::read(&found.path).ok()?;
            let lines = parse(&String::from_utf8_lossy(&bytes));
            let spans = timeline(&lines);
            (!lines.is_empty()).then_some(Track { language: found.language, lines, spans })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn texts(lines: &[Line]) -> Vec<&str> {
        lines.iter().map(|l| l.text.as_str()).collect()
    }

    #[test]
    fn deleting_a_language_deletes_only_its_files_and_leaves_those_it_may_not() {
        let dir = tempfile::tempdir().unwrap();
        let video = dir.path().join("Clip.mp4");
        let srt = "1\n00:00:01,000 --> 00:00:02,000\nHola\n";
        for name in ["Clip.es.srt", "Clip.es.vtt", "Clip.en.srt", "Clip.srt", "Clip (1).es.srt", "Other.es.srt"] {
            std::fs::write(dir.path().join(name), srt).unwrap();
        }
        let done = delete_language(&video, Some("es"), |p| !p.ends_with("Clip.es.vtt")).unwrap();
        assert_eq!(done.deleted, [dir.path().join("Clip.es.srt")]);
        assert_eq!(done.left, [dir.path().join("Clip.es.vtt")], "the one it may not delete stays");
        let mut left: Vec<_> =
            std::fs::read_dir(dir.path()).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        left.sort();
        assert_eq!(left, ["Clip (1).es.srt", "Clip.en.srt", "Clip.es.vtt", "Clip.srt", "Other.es.srt"]);
        assert_eq!(tracks_for(&video).len(), 3);

        let unnamed = delete_language(&video, None, |_| true).unwrap();
        assert_eq!(unnamed.deleted, [dir.path().join("Clip.srt")], "None is the file that names no language");
        assert_eq!(delete_language(&video, Some("fr"), |_| true).unwrap(), Deleted::default());
    }

    #[test]
    fn shared_fixture_cases_match() {
        #[derive(Deserialize)]
        struct Fixture {
            parse: Vec<ParseCase>,
            words: Vec<WordsCase>,
            clean: Vec<CleanCase>,
            times: Vec<TimeCase>,
            timings: Vec<TimingCase>,
            to_srt: Vec<ToSrtCase>,
            timelines: Vec<TimelineCase>,
            pick: Vec<PickCase>,
            file_language: Vec<FileLanguageCase>,
        }

        #[derive(Deserialize)]
        struct FixtureLine {
            start: u64,
            end: u64,
            text: String,
        }

        #[derive(Deserialize)]
        struct ParseCase {
            name: String,
            input: String,
            expected: Vec<FixtureLine>,
        }

        #[derive(Deserialize)]
        struct WordsCase {
            input: String,
            expected: Vec<String>,
        }

        #[derive(Deserialize)]
        struct CleanCase {
            input: String,
            expected: String,
        }

        #[derive(Deserialize)]
        struct TimeCase {
            input: String,
            expected: Option<u64>,
        }

        #[derive(Deserialize)]
        struct TimingCase {
            input: String,
            expected: Option<(u64, u64)>,
        }

        #[derive(Deserialize)]
        struct ToSrtCase {
            name: String,
            lines: Vec<FixtureLine>,
            expected: String,
        }

        #[derive(Deserialize)]
        struct TimelineQuery {
            at: u64,
            expected: Option<usize>,
        }

        #[derive(Deserialize)]
        struct TimelineCase {
            name: String,
            lines: Vec<(u64, u64)>,
            expected_spans: Vec<(u64, u64, usize)>,
            queries: Vec<TimelineQuery>,
        }

        #[derive(Deserialize)]
        struct FixtureTrack {
            language: String,
            automatic: bool,
        }

        #[derive(Deserialize)]
        struct PickCase {
            name: String,
            tracks: Vec<FixtureTrack>,
            video_language: Option<String>,
            expected: Option<String>,
        }

        #[derive(Deserialize)]
        struct FileLanguageCase {
            input: String,
            expected: Option<String>,
        }

        const FIXTURE: &str = include_str!("../tests/fixtures/subtitles.json");
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();

        for case in &fixture.parse {
            let expected: Vec<Line> =
                case.expected.iter().map(|l| Line { start: l.start, end: l.end, text: l.text.clone() }).collect();
            assert_eq!(parse(&case.input), expected, "parse case {}", case.name);
        }

        for case in &fixture.words {
            let words: Vec<&str> = case.input.split_whitespace().collect();
            assert_eq!(words, case.expected, "words case {:?}", case.input);
        }

        for case in &fixture.clean {
            assert_eq!(clean(&case.input), case.expected, "clean case {:?}", case.input);
        }

        for case in &fixture.times {
            assert_eq!(time(&case.input), case.expected, "time case {:?}", case.input);
        }

        for case in &fixture.timings {
            assert_eq!(timing(&case.input), case.expected, "timing case {:?}", case.input);
        }

        for case in &fixture.to_srt {
            let lines: Vec<Line> =
                case.lines.iter().map(|l| Line { start: l.start, end: l.end, text: l.text.clone() }).collect();
            let srt = to_srt(&lines);
            assert_eq!(srt, case.expected, "to_srt case {}", case.name);
            assert_eq!(parse(&srt), lines, "to_srt round-trip {}", case.name);
        }

        for case in &fixture.timelines {
            let lines: Vec<Line> = case.lines.iter().map(|&(s, e)| line(s, e)).collect();
            let spans = timeline(&lines);
            let expected: Vec<Span> =
                case.expected_spans.iter().map(|&(start, end, line)| Span { start, end, line }).collect();
            assert_eq!(spans, expected, "timeline case {}", case.name);
            assert_eq!(spans, reference_timeline(&lines), "timeline oracle {}", case.name);
            for query in &case.queries {
                assert_eq!(line_at(&spans, query.at), query.expected, "line_at {} @ {}", case.name, query.at);
            }
        }

        for case in &fixture.pick {
            let tracks: Vec<SubtitleTrack> = case.tracks.iter().map(|t| track(&t.language, t.automatic)).collect();
            assert_eq!(
                pick(&tracks, case.video_language.as_deref()).map(|t| t.language.as_str()),
                case.expected.as_deref(),
                "pick case {}",
                case.name
            );
        }

        for case in &fixture.file_language {
            assert_eq!(file_language(&case.input), case.expected, "file_language {:?}", case.input);
        }
    }

    fn line(start: u64, end: u64) -> Line {
        Line { start, end, text: format!("{start}") }
    }

    /// Original O(N^2) backward scan kept as a test-only oracle for equivalence and benchmarking.
    fn reference_timeline(lines: &[Line]) -> Vec<Span> {
        let mut edges: Vec<u64> = lines.iter().flat_map(|l| [l.start, l.end]).collect();
        edges.sort_unstable();
        edges.dedup();
        let mut spans: Vec<Span> = Vec::new();
        for pair in edges.windows(2) {
            let (start, end) = (pair[0], pair[1]);
            let Some(line) = lines.iter().rposition(|l| l.start <= start && l.end >= end) else { continue };
            match spans.last_mut() {
                Some(last) if last.line == line && last.end == start => last.end = end,
                _ => spans.push(Span { start, end, line }),
            }
        }
        spans
    }

    struct SplitMix64(u64);

    impl SplitMix64 {
        fn next_u64(&mut self) -> u64 {
            self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
            let mut z = self.0;
            z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
            z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
            z ^ (z >> 31)
        }

        fn range(&mut self, bound: u64) -> u64 {
            self.next_u64() % bound
        }
    }

    #[test]
    fn timeline_matches_reference_scan_across_seeded_random_cases() {
        let mut rng = SplitMix64(0x5eed_c0de_1234_5678);
        for case in 0..600 {
            let count = (rng.range(45) as usize) + usize::from(case % 10 != 0);
            let mut lines = Vec::with_capacity(count);
            let mode = case % 6;
            for i in 0..count {
                let (start, end) = match mode {
                    // Dense overlaps in a small timestamp window
                    0 => {
                        let a = rng.range(12) * 100;
                        let b = a + (rng.range(8) + 1) * 100;
                        (a, b)
                    }
                    // Nested intervals with occasional short overlays
                    1 => {
                        let a = (i as u64) * 50;
                        let b = a + (rng.range(10) + 1) * 200;
                        (a, b)
                    }
                    // Heavy identical timestamps and touching boundaries
                    2 => {
                        let a = rng.range(5) * 500;
                        let b = a + (rng.range(3) + 1) * 500;
                        (a, b)
                    }
                    // Mix of valid, zero-length, and reversed intervals
                    3 => {
                        let a = rng.range(20) * 100;
                        let b = rng.range(20) * 100;
                        (a, b)
                    }
                    // Unsorted random intervals including degenerate ones
                    4 => {
                        let a = rng.range(30) * 100;
                        let kind = rng.range(5);
                        let b = match kind {
                            0 => a,
                            1 => a.saturating_sub((rng.range(5) + 1) * 100),
                            _ => a + (rng.range(10) + 1) * 100,
                        };
                        (a, b)
                    }
                    // Mostly sorted with occasional out-of-order entries
                    _ => {
                        let base = (i as u64) * 100;
                        let start = if rng.range(4) == 0 { rng.range(base.max(1)) } else { base };
                        let end = start + rng.range(6) * 100;
                        (start, end)
                    }
                };
                lines.push(line(start, end));
            }
            if mode == 0 || mode == 1 || mode == 2 {
                lines.sort_by_key(|l| l.start);
            }
            assert_eq!(
                timeline(&lines),
                reference_timeline(&lines),
                "mismatch on seeded case {case} (mode {mode}, count {count})"
            );
        }
    }

    fn realistic_track(count: usize) -> Vec<Line> {
        let mut lines = Vec::with_capacity(count);
        let mut cursor = 0u64;
        for i in 0..count {
            let start = if i > 0 && i % 20 < 3 { cursor.saturating_sub(500) } else { cursor };
            let end = start + 2000;
            lines.push(line(start, end));
            cursor = end;
        }
        lines
    }

    fn nested_track(count: usize) -> Vec<Line> {
        (0..count).map(|i| line((i as u64) * 10, ((2 * count - i) as u64) * 10)).collect()
    }

    fn median_duration(runs: usize, mut f: impl FnMut()) -> std::time::Duration {
        let mut samples = Vec::with_capacity(runs);
        for _ in 0..runs {
            let started = std::time::Instant::now();
            f();
            samples.push(started.elapsed());
        }
        samples.sort_unstable();
        samples[runs / 2]
    }

    /// The fastest of `runs`: other tests share the machine, and the fastest run is the one they slowed least.
    fn fastest_duration(runs: usize, mut f: impl FnMut()) -> std::time::Duration {
        (0..runs)
            .map(|_| {
                let started = std::time::Instant::now();
                f();
                started.elapsed()
            })
            .min()
            .unwrap_or_default()
    }

    #[test]
    fn timeline_produces_expected_span_counts_on_nested_tracks() {
        assert_eq!(timeline(&nested_track(1_000)).len(), 1_999);
        assert_eq!(timeline(&nested_track(10_000)).len(), 19_999);
    }

    #[test]
    #[ignore = "benchmark: run with cargo test -p chaya-core --release subtitles::tests -- --ignored --nocapture"]
    fn timeline_scales_subquadratically_on_long_tracks() {
        // Ten times the lines: O(N log N) takes about 13 times as long, O(N^2) 100 times. A 5x step left
        // 6x against 25x, and other tests running alongside once stretched a sound build to 16x.
        let small = nested_track(1_000);
        let large = nested_track(10_000);
        let t_small = fastest_duration(5, || {
            let spans = std::hint::black_box(timeline(&small));
            assert_eq!(spans.len(), 1_999);
        });
        let t_large = fastest_duration(5, || {
            let spans = std::hint::black_box(timeline(&large));
            assert_eq!(spans.len(), 19_999);
        });
        // Generous upper bound that holds even in unoptimized debug builds on slow CI runners.
        assert!(
            t_large < std::time::Duration::from_secs(1),
            "10,000-line nested timeline took {t_large:?} (expected < 1s)"
        );
        let floor_ns = 100_000.0_f64;
        let ratio = t_large.as_nanos() as f64 / (t_small.as_nanos() as f64).max(floor_ns);
        assert!(
            ratio < 45.0,
            "scaling ratio 10000/1000 was {ratio:.2}x (t1000={t_small:?}, t10000={t_large:?}); expected sub-quadratic"
        );
    }

    #[test]
    #[ignore = "benchmark: run with cargo test -p chaya-core --release subtitles::tests -- --ignored --nocapture"]
    fn benchmark_timeline_before_and_after() {
        for (label, generator) in
            [("15% overlap", realistic_track as fn(usize) -> Vec<Line>), ("nested overlaps", nested_track)]
        {
            for &count in &[1_000usize, 3_000, 5_000] {
                let lines = generator(count);
                let expected = reference_timeline(&lines);
                let actual = timeline(&lines);
                assert_eq!(actual, expected);

                let before = median_duration(3, || {
                    std::hint::black_box(reference_timeline(&lines));
                });
                let after = median_duration(7, || {
                    std::hint::black_box(timeline(&lines));
                });
                let speedup = before.as_secs_f64() / after.as_secs_f64().max(1e-9);
                println!(
                    "[rust] {label:15} n={count:5} | before={:8.3} ms | after={:7.3} ms | speedup={speedup:6.1}x",
                    before.as_secs_f64() * 1000.0,
                    after.as_secs_f64() * 1000.0
                );
                if count == 5_000 && !cfg!(debug_assertions) {
                    assert!(
                        after < std::time::Duration::from_millis(5),
                        "release Rust 5,000-line ({label}) took {after:?}, expected < 5ms"
                    );
                }
            }
        }
    }

    fn track(language: &str, automatic: bool) -> SubtitleTrack {
        SubtitleTrack { language: language.into(), url: format!("https://subs.example/{language}"), automatic }
    }

    #[test]
    fn a_videos_subtitles_are_the_files_named_after_it() {
        let dir = tempfile::tempdir().unwrap();
        let video = dir.path().join("Clip (720p).mp4");
        for name in [
            "Clip (720p).mp4",
            "Clip (720p).en.srt",
            "Clip (720p).pt-BR.VTT",
            "Clip (720p).srt",
            "Clip (720p) (1).en.srt",
            "Clip (720p).en.txt",
            "Clip (720p).not a language.srt",
            "Other.en.srt",
        ] {
            std::fs::write(dir.path().join(name), "").unwrap();
        }
        let found = files_for(&video);
        let names: Vec<(Option<&str>, String)> = found
            .iter()
            .map(|f| (f.language.as_deref(), f.path.file_name().unwrap().to_string_lossy().into_owned()))
            .collect();
        assert_eq!(
            names,
            [
                (None, "Clip (720p).srt".to_string()),
                (Some("en"), "Clip (720p).en.srt".to_string()),
                (Some("pt-BR"), "Clip (720p).pt-BR.VTT".to_string()),
            ]
        );
        assert_eq!(file_for(&video, "en"), dir.path().join("Clip (720p).en.srt"));
        assert!(files_for(&dir.path().join("missing").join("x.mp4")).is_empty());
    }

    #[test]
    fn the_player_gets_each_languages_lines_and_when_each_shows() {
        let dir = tempfile::tempdir().unwrap();
        let video = dir.path().join("Clip.mp4");
        std::fs::write(dir.path().join("Clip.en.srt"), to_srt(&[line(1000, 2000), line(3000, 4000)])).unwrap();
        std::fs::write(dir.path().join("Clip.es.vtt"), "WEBVTT\n\n00:01.000 --> 00:02.000\nHola\n").unwrap();
        std::fs::write(dir.path().join("Clip.de.srt"), "nothing here").unwrap();
        let tracks = tracks_for(&video);
        assert_eq!(tracks.iter().map(|t| t.language.as_deref()).collect::<Vec<_>>(), [Some("en"), Some("es")]);
        assert_eq!(texts(&tracks[0].lines), ["1000", "3000"]);
        assert_eq!(line_at(&tracks[0].spans, 3500), Some(1));
        assert_eq!(texts(&tracks[1].lines), ["Hola"]);
    }

    fn header_map(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
        pairs.iter().map(|(k, v)| ((*k).to_string(), (*v).to_string())).collect()
    }

    #[test]
    fn headers_for_keeps_credentials_only_on_same_http_origin() {
        let all = header_map(&[
            ("Cookie", "sid=secret"),
            ("Authorization", "Bearer token"),
            ("Proxy-Authorization", "Basic creds"),
            ("User-Agent", "Mozilla/5.0"),
            ("Referer", "https://video.example/watch"),
        ]);
        let stripped = header_map(&[("User-Agent", "Mozilla/5.0"), ("Referer", "https://video.example/watch")]);

        // Same origin (exact match, implicit default port, host casing).
        assert_eq!(headers_for("https://video.example/subs.vtt", "https://video.example/video.mp4", &all), all);
        assert_eq!(headers_for("https://video.example:443/subs.vtt", "https://video.example/video.mp4", &all), all);
        assert_eq!(headers_for("https://VIDEO.EXAMPLE/subs.vtt", "https://video.example/video.mp4", &all), all);
        assert_eq!(headers_for("http://video.example:80/subs.vtt", "http://video.example/video.mp4", &all), all);

        // Different host.
        assert_eq!(headers_for("https://subs.example/subs.vtt", "https://video.example/video.mp4", &all), stripped);
        // Different port.
        assert_eq!(
            headers_for("https://video.example:8443/subs.vtt", "https://video.example/video.mp4", &all),
            stripped
        );
        // HTTPS-to-HTTP downgrade and HTTP-to-HTTPS scheme mismatch.
        assert_eq!(headers_for("http://video.example/subs.vtt", "https://video.example/video.mp4", &all), stripped);
        assert_eq!(headers_for("https://video.example/subs.vtt", "http://video.example/video.mp4", &all), stripped);
        // Non-HTTP(S) schemes and invalid URLs fail closed.
        assert_eq!(headers_for("ftp://video.example/subs.vtt", "ftp://video.example/video.mp4", &all), stripped);
        assert_eq!(headers_for("file:///tmp/subs.vtt", "file:///tmp/video.mp4", &all), stripped);
        assert_eq!(headers_for("not a url", "https://video.example/video.mp4", &all), stripped);
        assert_eq!(headers_for("https://video.example/subs.vtt", "not a url", &all), stripped);

        // Case-insensitive credential header names.
        let mixed = header_map(&[
            ("cookie", "a=1"),
            ("COOKIE", "b=2"),
            ("authorization", "Bearer x"),
            ("PROXY-AUTHORIZATION", "Basic y"),
            ("User-Agent", "Mozilla/5.0"),
        ]);
        assert_eq!(
            headers_for("https://other.example/subs.vtt", "https://video.example/video.mp4", &mixed),
            header_map(&[("User-Agent", "Mozilla/5.0")])
        );
    }

    #[test]
    fn to_save_filters_credential_headers_using_the_video_file_url() {
        let media = Media {
            language: Some("en".into()),
            subtitles: vec![SubtitleTrack {
                language: "en".into(),
                url: "https://subs.example/en.vtt".into(),
                automatic: false,
            }],
            ..Media::default()
        };
        let headers =
            header_map(&[("Cookie", "sid=secret"), ("Authorization", "Bearer token"), ("User-Agent", "Mozilla/5.0")]);

        let cross = to_save(&media, "https://video.example/file.mp4", &headers).unwrap();
        assert_eq!(cross.headers, header_map(&[("User-Agent", "Mozilla/5.0")]));

        let same = to_save(&media, "https://subs.example/file.mp4", &headers).unwrap();
        assert_eq!(same.headers, headers);
    }

    #[test]
    fn from_site_serialization_strips_credential_headers_case_insensitively() {
        let headers = header_map(&[
            ("Cookie", "sid=secret-1"),
            ("cookie", "sid=secret-2"),
            ("COOKIE", "sid=secret-3"),
            ("Authorization", "Bearer secret-a"),
            ("aUtHoRiZaTiOn", "Bearer secret-b"),
            ("Proxy-Authorization", "Basic secret-p1"),
            ("PROXY-AUTHORIZATION", "Basic secret-p2"),
            ("User-Agent", "Mozilla/5.0"),
            ("Referer", "https://video.example/watch"),
        ]);
        let from_site =
            FromSite { language: "en".into(), url: "https://video.example/subs.vtt".into(), headers: headers.clone() };

        let json = serde_json::to_string(&from_site).unwrap();
        let lower = json.to_ascii_lowercase();
        for forbidden in ["secret-1", "secret-2", "secret-3", "secret-a", "secret-b", "secret-p1", "secret-p2"] {
            assert!(!lower.contains(forbidden), "serialized FromSite leaked {forbidden}: {json}");
        }

        let decoded: FromSite = serde_json::from_str(&json).unwrap();
        assert_eq!(
            decoded.headers,
            header_map(&[("User-Agent", "Mozilla/5.0"), ("Referer", "https://video.example/watch")])
        );
        // In-memory headers remain intact for the active session.
        assert_eq!(from_site.headers, headers);
    }
}

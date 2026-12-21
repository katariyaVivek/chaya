//! Subtitles put right by the person, in the file next to the video that players read: a line's words corrected (or the
//! line taken out), and the timing of a whole track moved: shifted, or stretched between two lines when it drifts (a
//! file made for another cut of the video, or for another frame rate). The file keeps its format, SRT or WebVTT.

use std::path::Path;

use crate::subtitles::{self, Line};

/// How far a stretch may go: a track at most this much faster or slower than the video (25 against 23.976 frames a
/// second is 4%; a file for another cut can be further off, but not twice as fast).
const STRETCH: f64 = 0.25;
/// Two lines closer than this are too close to stretch between: a small mistake in either would stretch it wildly.
const NEAREST_ANCHORS: u64 = 5_000;
/// The longest line kept, in characters, as the window's field allows.
const LONGEST_TEXT: usize = 500;

/// A change of a track's timing: every time `t` becomes `t × scale + offset` (milliseconds).
#[derive(Clone, Copy, Debug, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct Retime {
    pub scale: f64,
    pub offset: f64,
}

/// What the person asked for: a shift by `by` milliseconds, or the line at `from` to start at `to` while the line
/// already put right at `fixed` stays where it is.
#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum Ask {
    Shift { by: i64 },
    Through { fixed: u64, from: u64, to: u64 },
}

impl Retime {
    pub fn shift(by: i64) -> Retime {
        Retime { scale: 1.0, offset: by as f64 }
    }

    /// The change `ask` means: a stretch keeps `fixed` where it is and takes `from` to `to`; when the two lines are
    /// too close, or the stretch would be more than `STRETCH`, it is a plain shift of `from` to `to`.
    pub fn of(ask: Ask) -> Retime {
        match ask {
            Ask::Shift { by } => Retime::shift(by),
            Ask::Through { fixed, from, to } => {
                let shift = Retime::shift(to as i64 - from as i64);
                if from.abs_diff(fixed) < NEAREST_ANCHORS || to.abs_diff(fixed) < NEAREST_ANCHORS {
                    return shift;
                }
                let scale = (to as f64 - fixed as f64) / (from as f64 - fixed as f64);
                if !(1.0 - STRETCH..=1.0 + STRETCH).contains(&scale) {
                    return shift;
                }
                Retime { scale, offset: fixed as f64 - fixed as f64 * scale }
            }
        }
    }

    fn at(&self, ms: u64) -> f64 {
        ms as f64 * self.scale + self.offset
    }

    /// `lines` with their times changed: kept in order; a line that would end before the video starts is left out,
    /// and one that would start before it starts at 0.
    pub fn apply(&self, lines: &[Line]) -> Vec<Line> {
        lines
            .iter()
            .filter_map(|line| {
                let (start, end) = (self.at(line.start), self.at(line.end));
                if end <= 0.0 {
                    return None;
                }
                let start = start.max(0.0).round() as u64;
                Some(Line { start, end: (end.round() as u64).max(start + 1), text: line.text.clone() })
            })
            .collect()
    }
}

/// `lines` with line `index` saying `text` instead: its breaks kept, spaces at its ends taken off; empty, the line is
/// taken out. `None` when there is no such line.
pub fn with_text(lines: &[Line], index: usize, text: &str) -> Option<Vec<Line>> {
    if index >= lines.len() {
        return None;
    }
    let text: String = text
        .replace("\r\n", "\n")
        .split('\n')
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .collect::<Vec<_>>()
        .join("\n")
        .chars()
        .take(LONGEST_TEXT)
        .collect();
    let mut out = lines.to_vec();
    if text.is_empty() {
        out.remove(index);
    } else {
        out[index].text = text;
    }
    Some(out)
}

/// Lines as a WebVTT file.
pub fn to_vtt(lines: &[Line]) -> String {
    let stamp =
        |ms: u64| format!("{:02}:{:02}:{:02}.{:03}", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000);
    let mut out = String::from("WEBVTT\n\n");
    for line in lines {
        out.push_str(&format!("{} --> {}\n{}\n\n", stamp(line.start), stamp(line.end), line.text));
    }
    out
}

/// Writes `lines` to the subtitle file at `path`, in its own format (WebVTT for ".vtt", SRT for the rest), whole to a
/// file beside it first so a crash never leaves half.
pub fn write(path: &Path, lines: &[Line]) -> std::io::Result<()> {
    let vtt = path.extension().is_some_and(|e| e.eq_ignore_ascii_case("vtt"));
    let text = if vtt { to_vtt(lines) } else { subtitles::to_srt(lines) };
    let part = path.with_extension(format!("{}.part", path.extension().and_then(|e| e.to_str()).unwrap_or("srt")));
    std::fs::write(&part, text)?;
    std::fs::rename(&part, path)
}

/// The file the player shows `language`'s subtitles from, for the video at `video` (the first of that language, as
/// `subtitles::tracks_for` lists them).
pub fn file_of(video: &Path, language: Option<&str>) -> Option<std::path::PathBuf> {
    subtitles::files_for(video).into_iter().find(|f| f.language.as_deref() == language).map(|f| f.path)
}

#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use super::*;

    const FIXTURE: &str = include_str!("../tests/fixtures/fix.json");

    #[derive(Deserialize)]
    struct Fixture {
        walk: Vec<FixtureLine>,
        retime: Vec<RetimeCase>,
        with_text: Vec<WithTextCase>,
        long_text: LongTextCase,
    }

    #[derive(Deserialize)]
    struct FixtureLine {
        start: u64,
        end: u64,
        text: String,
    }

    #[derive(Deserialize)]
    struct RetimeCase {
        name: String,
        ask: Ask,
        expected_scale: f64,
        expected_offset: f64,
        expected_times: Vec<(u64, u64)>,
    }

    #[derive(Deserialize)]
    struct WithTextCase {
        name: String,
        index: usize,
        text: String,
        expected_texts: Option<Vec<String>>,
        preserves_times: bool,
    }

    #[derive(Deserialize)]
    struct LongTextCase {
        index: usize,
        repeat_char: String,
        repeat_count: usize,
        expected_length: usize,
    }

    fn line(start: u64, end: u64, text: &str) -> Line {
        Line { start, end, text: text.into() }
    }

    fn times(lines: &[Line]) -> Vec<(u64, u64)> {
        lines.iter().map(|l| (l.start, l.end)).collect()
    }

    #[test]
    fn shared_fixture_cases_match() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();
        let walk: Vec<Line> =
            fixture.walk.iter().map(|l| Line { start: l.start, end: l.end, text: l.text.clone() }).collect();

        for case in &fixture.retime {
            let retime = Retime::of(case.ask);
            assert!((retime.scale - case.expected_scale).abs() < 1e-9, "scale for {}", case.name);
            assert!((retime.offset - case.expected_offset).abs() < 1e-9, "offset for {}", case.name);
            assert_eq!(times(&retime.apply(&walk)), case.expected_times, "times for {}", case.name);
        }

        for case in &fixture.with_text {
            let fixed = with_text(&walk, case.index, &case.text);
            match (&fixed, &case.expected_texts) {
                (Some(lines), Some(expected)) => {
                    let texts: Vec<&str> = lines.iter().map(|l| l.text.as_str()).collect();
                    assert_eq!(texts, expected.iter().map(String::as_str).collect::<Vec<_>>(), "{}", case.name);
                    if case.preserves_times {
                        assert_eq!(times(lines), times(&walk), "times for {}", case.name);
                    }
                }
                (None, None) => {}
                _ => panic!("mismatch for {}: got {fixed:?}", case.name),
            }
        }

        let long = fixture.long_text.repeat_char.repeat(fixture.long_text.repeat_count);
        assert_eq!(
            with_text(&walk, fixture.long_text.index, &long).unwrap()[fixture.long_text.index].text.len(),
            fixture.long_text.expected_length
        );
        assert_eq!(fixture.long_text.expected_length, LONGEST_TEXT);
    }

    #[test]
    fn what_the_window_asks_is_read() {
        let shift: Ask = serde_json::from_str(r#"{"kind": "shift", "by": -500}"#).unwrap();
        assert_eq!(shift, Ask::Shift { by: -500 });
        let through: Ask =
            serde_json::from_str(r#"{"kind": "through", "fixed": 6200, "from": 26200, "to": 27000}"#).unwrap();
        assert_eq!(through, Ask::Through { fixed: 6_200, from: 26_200, to: 27_000 });
        assert!(serde_json::from_str::<Ask>(r#"{"kind": "spin", "by": 1}"#).is_err());
    }

    #[test]
    fn a_file_is_written_in_its_own_format_and_reads_back_the_same() {
        let dir = tempfile::tempdir().unwrap();
        let lines = vec![line(1_000, 4_000, "One"), line(3_723_456, 3_725_000, "Two\nlines")];
        for name in ["Clip.en.srt", "Clip.fr.vtt"] {
            let path = dir.path().join(name);
            write(&path, &lines).unwrap();
            let text = std::fs::read_to_string(&path).unwrap();
            assert_eq!(text.starts_with("WEBVTT"), name.ends_with(".vtt"), "{text}");
            assert_eq!(subtitles::parse(&text), lines, "{name}");
            assert!(!path.with_extension(format!("{}.part", &name[name.len() - 3..])).exists());
        }
        std::fs::write(dir.path().join("Clip.mp4"), b"").unwrap();
        let video = dir.path().join("Clip.mp4");
        assert_eq!(file_of(&video, Some("fr")), Some(dir.path().join("Clip.fr.vtt")));
        assert_eq!(file_of(&video, Some("de")), None);
    }
}

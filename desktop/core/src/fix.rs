//! Subtitles put right by the person, in the file next to the video that players read: a line's words corrected (or the
//! line taken out), and the timing of a whole track moved: shifted, or stretched between two lines when it drifts (a
//! file made for another cut of the video, or for another frame rate). The file keeps its format, SRT or WebVTT.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, PoisonError};

use crate::speech::whisper::{Segment, Transcript, Word};
use crate::subtitles::{self, Line, Track};
use crate::video::Videos;

/// How far a stretch may go: a track at most this much faster or slower than the video (25 against 23.976 frames a
/// second is 4%; a file for another cut can be further off, but not twice as fast).
const STRETCH: f64 = 0.25;
/// Two lines closer than this are too close to stretch between: a small mistake in either would stretch it wildly.
const NEAREST_ANCHORS: u64 = 5_000;
/// The longest line kept, in characters, as the window's field allows.
const LONGEST_TEXT: usize = 500;
/// The most changes of one video that can be undone.
pub const UNDOS: usize = 20;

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

    fn span(&self, start: u64, end: u64) -> Option<(u64, u64)> {
        let (start, end) = (self.at(start), self.at(end));
        if end <= 0.0 {
            return None;
        }
        let start = start.max(0.0).round() as u64;
        Some((start, (end.round() as u64).max(start + 1)))
    }

    /// `lines` with their times changed: kept in order; a line that would end before the video starts is left out,
    /// and one that would start before it starts at 0.
    pub fn apply(&self, lines: &[Line]) -> Vec<Line> {
        lines
            .iter()
            .filter_map(|line| {
                let (start, end) = self.span(line.start, line.end)?;
                Some(Line { start, end, text: line.text.clone() })
            })
            .collect()
    }

    /// `words` with their times changed by the same shift/stretch as `apply`, keeping word text and confidence `p`.
    pub fn apply_words(&self, words: &[Word]) -> Vec<Word> {
        words
            .iter()
            .filter_map(|word| {
                let (start, end) = self.span(word.start, word.end)?;
                Some(Word { text: word.text.clone(), start, end, p: word.p })
            })
            .collect()
    }

    /// `transcript` with its segment and word times changed by the same shift/stretch as `apply`, preserving `language`.
    pub fn apply_transcript(&self, transcript: &Transcript) -> Transcript {
        Transcript {
            language: transcript.language.clone(),
            segments: transcript
                .segments
                .iter()
                .filter_map(|segment| {
                    let (start, end) = self.span(segment.start, segment.end)?;
                    Some(Segment { start, end, text: segment.text.clone(), words: self.apply_words(&segment.words) })
                })
                .collect(),
        }
    }
}

/// The files (and optional saved transcript) of a change as they were before it.
struct Before {
    files: Vec<(PathBuf, Vec<u8>)>,
    transcript: Option<Transcript>,
}

/// Each video's changes that can be undone, the latest last.
#[derive(Default)]
pub struct Fixes(Mutex<HashMap<u64, Vec<Before>>>);

impl Fixes {
    /// Writes `changed` (each file and its new lines) and optional retimed transcript, keeping prior contents for Undo.
    fn change(
        &self,
        id: u64,
        changed: Vec<(PathBuf, Vec<Line>)>,
        transcript: Option<(Transcript, Transcript, &Videos)>,
    ) -> Result<(), String> {
        let before_files: Vec<(PathBuf, Vec<u8>)> = changed
            .iter()
            .map(|(path, _)| std::fs::read(path).map(|bytes| (path.clone(), bytes)))
            .collect::<Result<_, _>>()
            .map_err(|_| "Chaya couldn't read the subtitles next to the video.".to_string())?;
        for (path, lines) in &changed {
            write(path, lines).map_err(|_| "Chaya couldn't write the subtitles next to the video.".to_string())?;
        }
        let before_transcript = match transcript {
            Some((before, after, videos)) => {
                if videos.change(id, |data| data.transcript = Some(after)).is_err() {
                    for (path, bytes) in &before_files {
                        let _ = std::fs::write(path, bytes);
                    }
                    return Err("Chaya couldn't update the saved word timings.".to_string());
                }
                Some(before)
            }
            None => None,
        };
        let mut undos = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        let kept = undos.entry(id).or_default();
        kept.push(Before { files: before_files, transcript: before_transcript });
        if kept.len() > UNDOS {
            kept.remove(0);
        }
        Ok(())
    }

    /// Line `index` of `video`'s subtitles in `language` says `text` instead (empty: the line is taken out). Its
    /// subtitles after.
    pub fn edit_line(
        &self,
        id: u64,
        video: &Path,
        language: Option<&str>,
        index: usize,
        text: &str,
    ) -> Result<Vec<Track>, String> {
        let path = file_of(video, language).ok_or("Those subtitles aren't next to the video any more.")?;
        let lines =
            subtitles::parse(&String::from_utf8_lossy(&std::fs::read(&path).map_err(|_| "Chaya couldn't read them.")?));
        let lines = with_text(&lines, index, text).ok_or("That line isn't there any more.")?;
        self.change(id, vec![(path, lines)], None)?;
        Ok(subtitles::tracks_for(video))
    }

    /// `video`'s subtitles in `language` (or in every language, `every`) retimed as `ask` says. When the video has a
    /// saved transcript matching the retimed language (or `every` is true), its word timings are retimed through
    /// `videos` and snapshotted for Undo.
    pub fn retime(
        &self,
        id: u64,
        video: &Path,
        language: Option<&str>,
        ask: Ask,
        every: bool,
        videos: &Videos,
    ) -> Result<Vec<Track>, String> {
        let retime = Retime::of(ask);
        let files: Vec<PathBuf> = if every {
            subtitles::files_for(video).into_iter().map(|f| f.path).collect()
        } else {
            file_of(video, language).into_iter().collect()
        };
        if files.is_empty() {
            return Err("Those subtitles aren't next to the video any more.".into());
        }
        let changed: Vec<(PathBuf, Vec<Line>)> = files
            .into_iter()
            .filter_map(|path| {
                let lines = subtitles::parse(&String::from_utf8_lossy(&std::fs::read(&path).ok()?));
                (!lines.is_empty()).then(|| (path, retime.apply(&lines)))
            })
            .collect();
        let transcript = videos.load_transcript(id).and_then(|prior| {
            let heard_in = subtitles::file_language(&prior.language);
            let matches = every || (heard_in.is_some() && heard_in.as_deref() == language);
            matches.then(|| {
                let retimed = retime.apply_transcript(&prior);
                (prior, retimed, videos)
            })
        });
        self.change(id, changed, transcript)?;
        Ok(subtitles::tracks_for(video))
    }

    /// Puts back `video`'s subtitle files (and any retimed transcript) as they were before the last change. Its
    /// subtitles after.
    pub fn undo(&self, id: u64, video: &Path, videos: &Videos) -> Result<Vec<Track>, String> {
        let before = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .get_mut(&id)
            .and_then(Vec::pop)
            .ok_or("There's nothing to undo.")?;
        for (path, bytes) in before.files {
            std::fs::write(&path, bytes).map_err(|_| "Chaya couldn't put the subtitles back.".to_string())?;
        }
        if let Some(transcript) = before.transcript {
            videos
                .change(id, |data| data.transcript = Some(transcript))
                .map_err(|_| "Chaya couldn't put the subtitles back.".to_string())?;
        }
        Ok(subtitles::tracks_for(video))
    }

    /// How many of download `id`'s changes can be undone.
    pub fn undos(&self, id: u64) -> usize {
        self.0.lock().unwrap_or_else(PoisonError::into_inner).get(&id).map_or(0, Vec::len)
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
        words: Vec<FixtureWord>,
        retime_words: Vec<RetimeWordCase>,
    }

    #[derive(Deserialize)]
    struct FixtureLine {
        start: u64,
        end: u64,
        text: String,
    }

    #[derive(Deserialize)]
    struct FixtureWord {
        text: String,
        start: u64,
        end: u64,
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
    struct RetimeWordCase {
        name: String,
        ask: Ask,
        expected_words: Vec<FixtureWord>,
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

    fn word(text: &str, start: u64, end: u64, p: f32) -> Word {
        Word { text: text.into(), start, end, p }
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

        let words: Vec<Word> = fixture
            .words
            .iter()
            .enumerate()
            .map(|(i, w)| word(&w.text, w.start, w.end, 0.75 + i as f32 * 0.05))
            .collect();
        for case in &fixture.retime_words {
            let retime = Retime::of(case.ask);
            let got = retime.apply_words(&words);
            let expected: Vec<(&str, u64, u64)> =
                case.expected_words.iter().map(|w| (w.text.as_str(), w.start, w.end)).collect();
            let actual: Vec<(&str, u64, u64)> = got.iter().map(|w| (w.text.as_str(), w.start, w.end)).collect();
            assert_eq!(actual, expected, "words for {}", case.name);
            for w in &got {
                let orig = words.iter().find(|o| o.text == w.text).unwrap();
                assert_eq!(w.p, orig.p, "confidence p for {} in {}", w.text, case.name);
            }

            // apply_transcript transforms segments and words identically while preserving language.
            let transcript = Transcript {
                language: "en".into(),
                segments: vec![
                    Segment { start: 1_000, end: 1_600, text: "Hello".into(), words: vec![words[0].clone()] },
                    Segment {
                        start: 1_700,
                        end: 60_900,
                        text: "world later finale".into(),
                        words: words[1..].to_vec(),
                    },
                ],
            };
            let retimed = retime.apply_transcript(&transcript);
            assert_eq!(retimed.language, "en");
            let flat: Vec<(&str, u64, u64)> =
                retimed.segments.iter().flat_map(|s| &s.words).map(|w| (w.text.as_str(), w.start, w.end)).collect();
            assert_eq!(flat, expected, "transcript words for {}", case.name);
            if case.name == "shift_earlier_drops_before_zero" {
                assert_eq!(retimed.segments.len(), 1, "segment ending at 0 is dropped");
            }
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

    fn sample_transcript(language: &str) -> Transcript {
        Transcript {
            language: language.into(),
            segments: vec![
                Segment {
                    start: 1_000,
                    end: 2_600,
                    text: "Hello world".into(),
                    words: vec![word("Hello", 1_000, 1_700, 0.92), word(" world", 1_800, 2_600, 0.88)],
                },
                Segment {
                    start: 20_000,
                    end: 21_500,
                    text: "Stay here".into(),
                    words: vec![word("Stay", 20_000, 20_700, 0.95), word(" here", 20_800, 21_500, 0.91)],
                },
                Segment {
                    start: 60_000,
                    end: 61_600,
                    text: "Drift end".into(),
                    words: vec![word("Drift", 60_000, 60_700, 0.9), word(" end", 60_800, 61_600, 0.94)],
                },
            ],
        }
    }

    fn setup_video(dir: &Path, transcript_lang: &str) -> (PathBuf, Videos, Transcript) {
        let video = dir.join("Clip.mp4");
        std::fs::write(&video, b"").unwrap();
        let lines = vec![
            line(1_000, 2_600, "Hello world"),
            line(20_000, 21_500, "Stay here"),
            line(60_000, 61_600, "Drift end"),
        ];
        write(&dir.join("Clip.en.srt"), &lines).unwrap();
        write(&dir.join("Clip.es.srt"), &[line(1_000, 2_600, "Hola mundo")]).unwrap();
        let videos = Videos::in_folder(dir.join("videos"));
        let transcript = sample_transcript(transcript_lang);
        videos.heard(7, transcript.clone(), "tiny", crate::speech::whisper::Device::Processor).unwrap();
        (video, videos, transcript)
    }

    #[test]
    fn retime_updates_transcript_and_keeps_word_looks_synced_beyond_1000ms() {
        use crate::export::{ass, Burn, Language, Look, Style};

        let dir = tempfile::tempdir().unwrap();
        let (video, videos, _) = setup_video(dir.path(), "en");
        let fixes = Fixes::default();

        // Shift by +2,500 ms (beyond WORDS_SLACK = 1,000 ms).
        let tracks = fixes.retime(7, &video, Some("en"), Ask::Shift { by: 2_500 }, false, &videos).unwrap();
        let en = tracks.iter().find(|t| t.language.as_deref() == Some("en")).unwrap();
        assert_eq!(en.lines[0].start, 3_500);
        assert_eq!(en.lines[0].end, 5_100);

        let updated = videos.load_transcript(7).unwrap();
        assert_eq!(updated.segments[0].words[0].start, 3_500);
        assert_eq!(updated.segments[0].words[0].end, 4_200);
        assert_eq!(updated.segments[0].words[1].start, 4_300);
        assert_eq!(updated.segments[0].words[1].end, 5_100);

        let words: Vec<Word> = updated.segments.iter().flat_map(|s| s.words.iter().cloned()).collect();
        for look in [Look::Highlight, Look::Karaoke, Look::Pop, Look::OneAtATime] {
            let burn = Burn {
                look,
                first: Language { lines: &en.lines, style: Style::default(), words: &words },
                second: None,
                second_on_top: false,
            };
            let out = ass(&burn, 3_000, 6_000, 1280, 720);
            let dialogues: Vec<&str> = out.lines().filter(|l| l.starts_with("Dialogue:")).collect();
            match look {
                Look::Karaoke => {
                    assert!(
                        dialogues.iter().any(|d| d.contains("\\kf")),
                        "Karaoke should emit word-level \\kf tags, got:\n{out}"
                    );
                }
                Look::Highlight | Look::Pop | Look::OneAtATime => {
                    assert!(
                        dialogues.len() >= 2,
                        "{look:?} should emit per-word dialogue events (not static fallback), got:\n{out}"
                    );
                }
                _ => unreachable!(),
            }
        }

        // Stretch via Through also keeps transcript aligned for export.
        let tracks = fixes
            .retime(7, &video, Some("en"), Ask::Through { fixed: 22_500, from: 62_500, to: 65_000 }, false, &videos)
            .unwrap();
        let en = tracks.iter().find(|t| t.language.as_deref() == Some("en")).unwrap();
        let stretched = videos.load_transcript(7).unwrap();
        assert_eq!(stretched.segments[2].words[0].start, en.lines[2].start);
        let words: Vec<Word> = stretched.segments.iter().flat_map(|s| s.words.iter().cloned()).collect();
        let burn = Burn {
            look: Look::Highlight,
            first: Language { lines: &en.lines, style: Style::default(), words: &words },
            second: None,
            second_on_top: false,
        };
        let out = ass(&burn, 64_500, 67_500, 1280, 720);
        let dialogues: Vec<&str> = out.lines().filter(|l| l.starts_with("Dialogue:")).collect();
        assert!(dialogues.len() >= 2, "Through-stretched Highlight should animate per word, got:\n{out}");
    }

    #[test]
    fn retime_respects_language_matching_and_every_flag() {
        let dir = tempfile::tempdir().unwrap();
        let (video, videos, original) = setup_video(dir.path(), "en");
        let fixes = Fixes::default();

        // Retiming a different language track with every = false leaves the speech transcript unchanged.
        fixes.retime(7, &video, Some("es"), Ask::Shift { by: 3_000 }, false, &videos).unwrap();
        assert_eq!(videos.load_transcript(7).unwrap(), original);

        // Retiming with every = true updates the transcript even when the active language differs.
        fixes.retime(7, &video, Some("es"), Ask::Shift { by: 1_500 }, true, &videos).unwrap();
        assert_eq!(videos.load_transcript(7).unwrap(), Retime::shift(1_500).apply_transcript(&original));

        // Undo restores the transcript from the every = true retime, then the earlier es-only retime leaves it alone.
        fixes.undo(7, &video, &videos).unwrap();
        assert_eq!(videos.load_transcript(7).unwrap(), original);

        // When transcript has no file language and track language is None, every = false does not match.
        let unnamed_dir = tempfile::tempdir().unwrap();
        let unnamed_video = unnamed_dir.path().join("Clip.mp4");
        std::fs::write(&unnamed_video, b"").unwrap();
        write(&unnamed_dir.path().join("Clip.srt"), &[line(1_000, 2_600, "Hello world")]).unwrap();
        let unnamed_videos = Videos::in_folder(unnamed_dir.path().join("videos"));
        let unnamed_transcript = sample_transcript("");
        unnamed_videos.heard(9, unnamed_transcript.clone(), "tiny", crate::speech::whisper::Device::Processor).unwrap();
        fixes.retime(9, &unnamed_video, None, Ask::Shift { by: 2_000 }, false, &unnamed_videos).unwrap();
        assert_eq!(unnamed_videos.load_transcript(9).unwrap(), unnamed_transcript);
        fixes.retime(9, &unnamed_video, None, Ask::Shift { by: 2_000 }, true, &unnamed_videos).unwrap();
        assert_eq!(
            unnamed_videos.load_transcript(9).unwrap(),
            Retime::shift(2_000).apply_transcript(&unnamed_transcript)
        );
    }

    #[test]
    fn undo_restores_subtitle_files_and_exact_prior_transcript() {
        let dir = tempfile::tempdir().unwrap();
        let (video, videos, original) = setup_video(dir.path(), "en");
        let fixes = Fixes::default();

        fixes.retime(7, &video, Some("en"), Ask::Shift { by: 1_500 }, false, &videos).unwrap();
        let after_first = videos.load_transcript(7).unwrap();
        assert_eq!(after_first, Retime::shift(1_500).apply_transcript(&original));

        fixes.retime(7, &video, Some("en"), Ask::Shift { by: 2_000 }, false, &videos).unwrap();
        assert_eq!(fixes.undos(7), 2);
        assert_eq!(videos.load_transcript(7).unwrap().segments[0].words[0].start, 4_500);

        // First undo restores to after_first.
        let tracks = fixes.undo(7, &video, &videos).unwrap();
        let en = tracks.iter().find(|t| t.language.as_deref() == Some("en")).unwrap();
        assert_eq!(en.lines[0].start, 2_500);
        assert_eq!(videos.load_transcript(7).unwrap(), after_first);

        // Second undo restores to exact original.
        let tracks = fixes.undo(7, &video, &videos).unwrap();
        let en = tracks.iter().find(|t| t.language.as_deref() == Some("en")).unwrap();
        assert_eq!(en.lines[0].start, 1_000);
        assert_eq!(videos.load_transcript(7).unwrap(), original);
        assert_eq!(fixes.undos(7), 0);
        assert!(fixes.undo(7, &video, &videos).is_err());
    }

    #[test]
    fn edit_line_and_undo_leave_transcript_untouched() {
        let dir = tempfile::tempdir().unwrap();
        let (video, videos, original) = setup_video(dir.path(), "en");
        let fixes = Fixes::default();

        fixes.edit_line(7, &video, Some("en"), 0, "Hello, world!").unwrap();
        assert_eq!(videos.load_transcript(7).unwrap(), original);

        // Mutate transcript independently to prove edit_line's Undo does not overwrite it.
        let shifted = Retime::shift(500).apply_transcript(&original);
        videos.change(7, |d| d.transcript = Some(shifted.clone())).unwrap();

        let tracks = fixes.undo(7, &video, &videos).unwrap();
        let en = tracks.iter().find(|t| t.language.as_deref() == Some("en")).unwrap();
        assert_eq!(en.lines[0].text, "Hello world");
        assert_eq!(videos.load_transcript(7).unwrap(), shifted);
    }

    #[test]
    fn retime_migrates_legacy_inline_transcript_and_undo_restores_it() {
        let dir = tempfile::tempdir().unwrap();
        let video = dir.path().join("Clip.mp4");
        std::fs::write(&video, b"").unwrap();
        write(&dir.path().join("Clip.en.srt"), &[line(1_000, 2_600, "Hello world")]).unwrap();

        let videos_dir = dir.path().join("videos");
        std::fs::create_dir_all(&videos_dir).unwrap();
        let original = sample_transcript("en");
        let legacy_meta = serde_json::json!({
            "stopped_at": 42.0,
            "transcript": original,
            "transcript_model": "tiny"
        });
        std::fs::write(videos_dir.join("7.json"), serde_json::to_vec(&legacy_meta).unwrap()).unwrap();
        assert!(!videos_dir.join("7.transcript.json").exists());

        let videos = Videos::in_folder(videos_dir.clone());
        let fixes = Fixes::default();

        fixes.retime(7, &video, Some("en"), Ask::Shift { by: 2_000 }, false, &videos).unwrap();
        assert!(videos_dir.join("7.transcript.json").exists(), "sidecar should be created");
        let meta_after: serde_json::Value =
            serde_json::from_slice(&std::fs::read(videos_dir.join("7.json")).unwrap()).unwrap();
        assert!(meta_after.get("transcript").is_none(), "inline transcript should be cleared from meta");
        assert_eq!(videos.load_transcript(7).unwrap(), Retime::shift(2_000).apply_transcript(&original));

        fixes.undo(7, &video, &videos).unwrap();
        assert_eq!(videos.load_transcript(7).unwrap(), original);
    }

    #[test]
    fn undos_are_capped_at_twenty() {
        let dir = tempfile::tempdir().unwrap();
        let (video, videos, _) = setup_video(dir.path(), "en");
        let fixes = Fixes::default();

        for _ in 0..(UNDOS + 5) {
            fixes.retime(7, &video, Some("en"), Ask::Shift { by: 100 }, false, &videos).unwrap();
        }
        assert_eq!(fixes.undos(7), UNDOS);
    }
}

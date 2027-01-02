//! Listening to a video: ffmpeg turns its sound into the 16 kHz mono WAV the speech models hear, then the program the
//! model runs in writes what was said, each segment and each word with its times, as JSON, saying how far it has got as
//! it goes. For Whisper that is whisper.cpp's command-line program (`desktop/engine/build_whisper.sh`); for Cohere
//! Transcribe it is Chaya's own chaya-listen (`desktop/engine/build_listen.sh`), which takes the same arguments and
//! writes the same JSON. All run with no console window, and stop when asked.
//!
//! The engine carries two builds of each, here of whisper-cli: one for the processor, and one with Vulkan, which runs on the
//! graphics card. The Vulkan build is tried first where Windows has Vulkan (the graphics driver installs
//! vulkan-1.dll) and the person has not turned the graphics card off; it says when it uses the card ("using Vulkan0
//! backend"), and it runs on the processor itself when there is no card. If it fails, for a driver that crashes or
//! a card without the memory a large model needs, the processor build listens again, the person is told, and what the
//! Vulkan build said is kept in the speech folder as `graphics-card.log` (without what it heard).
//!
//! whisper-cli reads its arguments in the PC's code page, not Unicode, so it runs from inside Chaya's speech folder
//! and is given only short relative paths there ("models/ggml-tiny.bin", "work/12/sound.wav"): a person's name with
//! letters outside that code page, in the path of their profile, never reaches it.

use std::path::{Path, PathBuf};
use std::process::Stdio;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::process::Command;
use tokio::sync::watch;

use crate::program::program;
use crate::subtitles::Line;

use super::SpeechError;

/// One of the listening programs, whisper-cli or chaya-listen: the processor's build, and the Vulkan build when the
/// engine has it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Whisper {
    pub program: PathBuf,
    pub vulkan: Option<PathBuf>,
}

impl Whisper {
    /// The whisper-cli in the engine folder, or `CHAYA_WHISPER` in development, with whisper-cli-vulkan beside it
    /// (or `CHAYA_WHISPER_VULKAN`); `None` when there is no whisper-cli, and the app then offers no subtitles made on
    /// the PC.
    pub fn find(engine_folder: &Path) -> Option<Whisper> {
        Self::named(engine_folder, "whisper-cli", "CHAYA_WHISPER")
    }

    /// The chaya-listen in the engine folder, or `CHAYA_LISTEN` in development, with chaya-listen-vulkan beside it (or
    /// `CHAYA_LISTEN_VULKAN`); `None` when there is none, and Cohere Transcribe is then not offered.
    pub fn find_cohere(engine_folder: &Path) -> Option<Whisper> {
        Self::named(engine_folder, "chaya-listen", "CHAYA_LISTEN")
    }

    fn named(engine_folder: &Path, name: &str, variable: &str) -> Option<Whisper> {
        let find = |name: String, variable: String| {
            [format!("{name}.exe"), name]
                .iter()
                .map(|name| engine_folder.join(name))
                .find(|path| path.is_file())
                .or_else(|| std::env::var_os(variable).map(PathBuf::from).filter(|p| p.is_file()))
        };
        let program = find(name.to_string(), variable.to_string())?;
        let vulkan = find(format!("{name}-vulkan"), format!("{variable}_VULKAN"));
        Some(Whisper { program, vulkan })
    }

    /// The Vulkan build, when there is one and Windows has Vulkan for it.
    pub fn on_card(&self) -> Option<&Path> {
        self.vulkan.as_deref().filter(|_| has_vulkan())
    }
}

/// Whether Windows has Vulkan: vulkan-1.dll, which the graphics driver installs, in System32 or on the PATH. Without
/// it the Vulkan build could not start, and Windows would say so in a box of its own.
#[cfg(windows)]
fn has_vulkan() -> bool {
    let system = std::env::var_os("SystemRoot").map(|root| PathBuf::from(root).join("System32"));
    let path = std::env::var_os("PATH").map(|p| std::env::split_paths(&p).collect::<Vec<_>>()).unwrap_or_default();
    system.into_iter().chain(path).any(|folder| folder.join("vulkan-1.dll").is_file())
}

/// Elsewhere (the core's tests) the Vulkan build is a stand-in, which always starts.
#[cfg(not(windows))]
fn has_vulkan() -> bool {
    true
}

/// One word whisper.cpp heard, and when (milliseconds); `p` is how sure it was, from 0 to 1.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Word {
    pub text: String,
    pub start: u64,
    pub end: u64,
    pub p: f32,
}

/// One stretch of speech as whisper.cpp wrote it, its words with their times.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Segment {
    pub start: u64,
    pub end: u64,
    pub text: String,
    #[serde(default)]
    pub words: Vec<Word>,
}

/// What whisper.cpp heard in a video: the language (detected, or the one it was told), and what was said.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Transcript {
    pub language: String,
    pub segments: Vec<Segment>,
}

impl Transcript {
    /// The subtitle lines: short ones that follow the speech (`lines`), leaving out the silences whisper.cpp marks.
    pub fn lines(&self) -> Vec<Line> {
        super::lines::lines(self)
    }
}

/// whisper.cpp's word for a stretch with nothing said in it.
pub(crate) fn is_marker(text: &str) -> bool {
    matches!(text, "[BLANK_AUDIO]" | "[ Silence ]" | "[SILENCE]")
}

/// What `transcribe` is doing: turning the sound into WAV, then listening, `percent` of the way through.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Stage {
    Sound,
    Listening { percent: u8, on: Device },
}

/// Where the sound is listened to: by whisper.cpp on this PC, or by a service it was sent to (`cloud`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Device {
    #[default]
    Processor,
    GraphicsCard,
    /// The processor, once the graphics card had failed.
    ProcessorAfterCard,
    /// A service the person chose, sent the sound.
    Service,
}

/// The file in the speech folder that keeps what the Vulkan build said when it last failed.
pub const CARD_LOG: &str = "graphics-card.log";

/// What `transcribe` needs: the folder the program runs in, and inside it the model, and for Whisper which of
/// whisper.cpp's attention-head presets times its words (`dtw`, "large.v3.turbo"; None for chaya-listen, which needs
/// none), a work folder for this video, the language ("en"), or None to detect it, how many of the processor's threads
/// it may use, and whether it may use the graphics card.
pub struct Request<'a> {
    pub folder: &'a Path,
    pub model: &'a Path,
    pub dtw: Option<&'a str>,
    pub work: &'a Path,
    pub language: Option<&'a str>,
    pub threads: usize,
    pub card: bool,
}

/// What whisper.cpp heard, and where it listened.
#[derive(Clone, Debug, PartialEq)]
pub struct Heard {
    pub transcript: Transcript,
    pub on: Device,
}

/// How many threads whisper.cpp listens with: about one a core (Windows counts each core twice when it runs two
/// threads at once, which gains whisper.cpp little), at least four where there are, and at most twelve.
pub fn threads() -> usize {
    let logical = std::thread::available_parallelism().map_or(4, |n| n.get());
    (logical / 2).max(logical.min(4)).min(12)
}

/// Turns `video`'s sound into WAV with `ffmpeg`, listens to it with `whisper` (the Vulkan build first, when it may,
/// then the processor's if that fails), and reads what was heard. `stop` turning true stops whichever is running
/// (`SpeechError::Stopped`). The work folder is left for the caller to delete.
pub async fn transcribe(
    ffmpeg: &Path,
    whisper: &Whisper,
    video: &Path,
    request: &Request<'_>,
    stop: &watch::Receiver<bool>,
    on_stage: &mut (dyn FnMut(Stage) + Send),
) -> Result<Heard, SpeechError> {
    let relative = |path: &Path| path.strip_prefix(request.folder).map(Path::to_path_buf).unwrap_or(path.into());
    tokio::fs::create_dir_all(request.work).await.map_err(|_| SpeechError::CantWrite)?;
    let sound = request.work.join("sound.wav");
    let out = request.work.join("words");

    on_stage(Stage::Sound);
    let mut command = program(ffmpeg);
    command
        .args(["-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i"])
        .arg(video)
        .args(["-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "wav"])
        .arg(&sound);
    if !run(command, stop, &mut |_| {}).await? {
        return Err(SpeechError::NoSound);
    }

    // Milliseconds of sound: 16,000 two-byte samples a second, after the WAV's 44-byte header.
    let length = tokio::fs::metadata(&sound).await.map_or(0, |m| m.len().saturating_sub(44) / 32);
    let card = whisper.on_card().filter(|_| request.card);
    // On a PC with integrated graphics and a card of its own, the card (`card`); read from Vulkan once, off the async
    // threads, and only when the card is to be used. A device named by the person (the variable set) is left as it is.
    let device = match card {
        Some(_) if std::env::var_os(super::card::VISIBLE).is_none() => {
            tokio::task::spawn_blocking(super::card::chosen).await.ok().flatten()
        }
        _ => None,
    };
    let programs = card.into_iter().chain([whisper.program.as_path()]);
    let mut card_failed = false;
    for program in programs {
        let first = if card_failed { Device::ProcessorAfterCard } else { Device::Processor };
        on_stage(Stage::Listening { percent: 0, on: first });
        let json = out.with_extension("json");
        let _ = tokio::fs::remove_file(&json).await;
        let mut command = crate::program::program(program);
        command
            .current_dir(request.folder)
            .arg("-m")
            .arg(relative(request.model))
            .arg("-f")
            .arg(relative(&sound))
            .args(["-l", request.language.unwrap_or("auto"), "-t", &request.threads.to_string()]);
        if let Some(dtw) = request.dtw {
            command
                .args(["-ojf", "-pp"])
                // Each word's time from the attention heads (DTW), which needs flash attention off: with it on, every
                // time comes back as -1.
                .args(["-dtw", dtw, "-nfa"])
                // Each 30 seconds heard afresh, not led by the text before (-mc 0): led by it, whisper falls into
                // saying one line over and over through music or noise, for minutes.
                .args(["-mc", "0"])
                // Greedy, not a beam of five: as good to read (a two-minute test said the same, word for word but
                // one), a third faster on the processor, and more on a graphics card, where decoding is most of the
                // time.
                .args(["-bs", "1"]);
        }
        command.arg("-of").arg(relative(&out));
        if let (Some(device), true) = (device, program != whisper.program) {
            command.env(super::card::VISIBLE, device.to_string());
        }
        let (mut on, mut percent) = (first, 0);
        // What it says of itself, for graphics-card.log: not the stretches of speech it heard.
        let mut said = Vec::new();
        let listened = run(command, stop, &mut |line| {
            // whisper-cli says how far it has got only every 5% of the sound, which with a large model on the
            // processor can be minutes; each stretch of speech it writes says how far into the sound it has heard.
            let until = heard_until(line);
            let heard = until.filter(|_| length > 0).map(|until| (until * 100 / length).min(99) as u8);
            let now = progress(line).max(heard).unwrap_or(percent).max(percent);
            let device = if uses_card(line) { Device::GraphicsCard } else { on };
            if (now, device) != (percent, on) {
                (percent, on) = (now, device);
                on_stage(Stage::Listening { percent, on });
            }
            if until.is_none() && progress(line).is_none() {
                said.push(line.to_string());
            }
        })
        .await;
        let listened = match listened {
            // The Vulkan build that would not start, as one that failed: the processor's is next.
            Err(SpeechError::NoProgram) if program != whisper.program => {
                said.push("It would not start.".into());
                false
            }
            other => other?,
        };
        if let (true, Ok(json)) = (listened, tokio::fs::read(&json).await) {
            return parse(&String::from_utf8_lossy(&json)).map(|transcript| Heard { transcript, on });
        }
        if program != whisper.program {
            card_failed = true;
            let kept = said.len().saturating_sub(CARD_LOG_LINES);
            let log = format!("{}\n{}\n", program.display(), said[kept..].join("\n"));
            let _ = tokio::fs::write(request.folder.join(CARD_LOG), log).await;
        }
    }
    Err(SpeechError::CouldNotListen)
}

/// How many of its last lines graphics-card.log keeps of what the Vulkan build said.
const CARD_LOG_LINES: usize = 200;

/// Whether whisper-cli says it is listening on the graphics card: "whisper_backend_init_gpu: using Vulkan0 backend".
fn uses_card(line: &str) -> bool {
    line.contains("using Vulkan") && line.trim_end().ends_with("backend")
}

/// Runs `command` until it ends (true when it succeeded) or `stop` turns true (`SpeechError::Stopped`), handing each
/// line it writes, to either stream, to `on_line`. Both are read to their end, whatever bytes they carry: a stream
/// left unread fills, and the program writing to it waits for ever.
pub(super) async fn run(
    mut command: Command,
    stop: &watch::Receiver<bool>,
    on_line: &mut (dyn FnMut(&str) + Send),
) -> Result<bool, SpeechError> {
    command.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped()).kill_on_drop(true);
    let mut child = command.spawn().map_err(|_| SpeechError::NoProgram)?;
    let mut out = BufReader::new(child.stdout.take().ok_or(SpeechError::NoProgram)?).split(b'\n');
    let mut err = BufReader::new(child.stderr.take().ok_or(SpeechError::NoProgram)?).split(b'\n');
    let (mut out_open, mut err_open) = (true, true);
    let mut stop = stop.clone();
    while out_open || err_open {
        tokio::select! {
            line = out.next_segment(), if out_open => match line {
                Ok(Some(line)) => on_line(String::from_utf8_lossy(&line).trim_end()),
                _ => out_open = false,
            },
            line = err.next_segment(), if err_open => match line {
                Ok(Some(line)) => on_line(String::from_utf8_lossy(&line).trim_end()),
                _ => err_open = false,
            },
            _ = stop.wait_for(|stopped| *stopped) => return Err(SpeechError::Stopped),
        }
    }
    let status = tokio::select! {
        status = child.wait() => status,
        _ = stop.wait_for(|stopped| *stopped) => return Err(SpeechError::Stopped),
    };
    Ok(status.is_ok_and(|s| s.success()))
}

/// How far into the sound a stretch of speech whisper-cli wrote ends, in milliseconds: "[00:01:02.340 -->
/// 00:01:05.000]  And so my fellow Americans,".
fn heard_until(line: &str) -> Option<u64> {
    let (_, rest) = line.strip_prefix('[')?.split_once("-->")?;
    let (time, _) = rest.split_once(']')?;
    let mut parts = time.trim().splitn(3, ':');
    let (hours, minutes, seconds) = (parts.next()?, parts.next()?, parts.next()?);
    let (seconds, millis) = seconds.split_once('.')?;
    let number = |text: &str| text.parse::<u64>().ok();
    Some(((number(hours)? * 60 + number(minutes)?) * 60 + number(seconds)?) * 1_000 + number(millis)?)
}

/// How far whisper-cli says it has got: "whisper_print_progress_callback: progress =  42%".
fn progress(line: &str) -> Option<u8> {
    let (_, rest) = line.split_once("progress =")?;
    let percent: u32 = rest.trim().trim_end_matches('%').trim().parse().ok()?;
    Some(percent.min(100) as u8)
}

/// Reads whisper-cli's full JSON (`-ojf`): the language it heard, and each segment with its words. Tokens that are
/// not words (`[_BEG_]`, `[_TT_150]`) are left out, and a word whisper.cpp split into pieces (" Amer", "icans") is put
/// back together. whisper-cli escapes only quotes and backslashes in what it writes, so a control character in what it
/// heard is taken out before reading.
///
/// A word starts at its first piece's DTW time (`t_dtw`, in hundredths of a second: when the attention heads say it
/// was said). It lasts until its last piece's, which for a word with punctuation after it ("Americans,") is about when
/// it ended, or else twice a usual word's length; never past the next word's start. Without that cap a word followed
/// by silence would run on through it, and the silence is where a line ends. Without DTW times (-1, as with flash
/// attention on), a word has whisper.cpp's own rougher times.
pub fn parse(json: &str) -> Result<Transcript, SpeechError> {
    let cleaned: String =
        json.chars().map(|c| if c.is_control() && !matches!(c, '\n' | '\r' | '\t') { ' ' } else { c }).collect();
    // A "p" or "t_dtw" whisper-cli could not compute is written as nan or inf, which JSON has no word for.
    let cleaned = cleaned
        .replace(": -nan", ": null")
        .replace(": nan", ": null")
        .replace(": -inf", ": null")
        .replace(": inf", ": null");
    let root: Value = serde_json::from_str(&cleaned).map_err(|_| SpeechError::Unreadable)?;
    let segments = root["transcription"].as_array().ok_or(SpeechError::Unreadable)?;
    let mut language = root["result"]["language"].as_str().unwrap_or("").to_string();
    if language.is_empty() {
        // chaya-listen, asked to detect the language, cannot say which it was: the words do.
        let text: Vec<&str> = segments.iter().filter_map(|s| s["text"].as_str()).collect();
        language = super::language::guess(&text.join(" ")).to_string();
    }
    let unspaced = super::lines::is_unspaced(&language);
    let offset = |v: &Value, end: &str| v["offsets"][end].as_u64();
    // Whether every word has a DTW time.
    let mut timed = true;
    let mut segments: Vec<Segment> = segments
        .iter()
        .filter_map(|s| {
            let mut words: Vec<Word> = Vec::new();
            for token in s["tokens"].as_array().into_iter().flatten() {
                let text = token["text"].as_str().unwrap_or("");
                if text.starts_with("[_") || text.is_empty() {
                    continue;
                }
                let (Some(from), Some(to)) = (offset(token, "from"), offset(token, "to")) else { continue };
                let dtw = token["t_dtw"].as_i64().filter(|t| *t >= 0).map(|t| t as u64 * 10);
                timed &= dtw.is_some();
                let (start, end) = (dtw.unwrap_or(from), dtw.unwrap_or(to));
                let p = token["p"].as_f64().unwrap_or(0.0) as f32;
                if unspaced {
                    push_unspaced_token(&mut words, text, start, end, p);
                } else {
                    match words.last_mut() {
                        // A piece of the word before: no space in front of it.
                        Some(word) if !text.starts_with(' ') => {
                            word.text.push_str(text);
                            word.end = word.end.max(end);
                            word.p = word.p.min(p);
                        }
                        _ => words.push(Word { text: text.trim_start().to_string(), start, end, p }),
                    }
                }
            }
            words.retain(|w| !w.text.trim().is_empty());
            Some(Segment {
                start: offset(s, "from")?,
                end: offset(s, "to")?,
                text: s["text"].as_str().unwrap_or("").trim().to_string(),
                words,
            })
        })
        .collect();
    if timed {
        end_words(&mut segments);
    }
    drop_repeats(&mut segments);
    Ok(Transcript { language, segments })
}

/// Appends one whisper.cpp token for a language written without spaces: each non-punctuation token becomes its own
/// `Word`, while contiguous ASCII words, trailing punctuation, opening brackets/quotes, and incomplete UTF-8 pieces
/// merge with their neighbour. Existing spaces around embedded Latin words or numbers are kept on the new token.
fn push_unspaced_token(words: &mut Vec<Word>, text: &str, start: u64, end: u64, p: f32) {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return;
    }
    let has_leading_space = text.starts_with(char::is_whitespace);
    let is_trailing_punct = trimmed.chars().all(|c| {
        (!c.is_alphanumeric() || super::lines::is_combining_mark(c))
            && !c.is_whitespace()
            && !super::lines::is_opening_punct(c)
    });
    let is_ascii_cont = |c: char| c.is_ascii_alphanumeric() || matches!(c, '\'' | '-');
    let next_first = trimmed.chars().next();
    let merge = match words.last() {
        None => false,
        Some(prev) => {
            let prev_trimmed = prev.text.trim();
            let prev_last = prev_trimmed.chars().last();
            let incomplete_utf8 = text.contains('\u{FFFD}') || prev.text.ends_with('\u{FFFD}');
            let prev_is_opening = !prev_trimmed.is_empty() && prev_trimmed.chars().all(super::lines::is_opening_punct);
            let ascii_pair = !has_leading_space
                && prev_last.is_some_and(is_ascii_cont)
                && (next_first.is_some_and(is_ascii_cont)
                    || (next_first == Some('.') && trimmed.chars().nth(1).is_some_and(|c| c.is_ascii_digit())));
            incomplete_utf8 || is_trailing_punct || prev_is_opening || ascii_pair
        }
    };
    if merge {
        if let Some(word) = words.last_mut() {
            let piece = if is_trailing_punct { trimmed } else { text };
            word.text.push_str(piece);
            word.end = word.end.max(end);
            word.p = word.p.min(p);
        }
    } else {
        let keep_space = has_leading_space
            && words.last().is_some_and(|prev| {
                prev.text.trim().chars().last().is_some_and(|c| c.is_ascii_alphanumeric())
                    || next_first.is_some_and(|c| c.is_ascii_alphanumeric())
            });
        let stored = if keep_space { format!(" {trimmed}") } else { trimmed.to_string() };
        words.push(Word { text: stored, start, end, p });
    }
}

/// Leaves out a segment that says just what the one before said: whisper.cpp, stuck, says one line over and over.
fn drop_repeats(segments: &mut Vec<Segment>) {
    let said = |s: &Segment| s.text.to_lowercase().chars().filter(|c| c.is_alphanumeric()).collect::<String>();
    let mut last = String::new();
    segments.retain(|segment| {
        let text = said(segment);
        let repeat = !text.is_empty() && text == last;
        last = text;
        !repeat
    });
}

/// A word whose length is known only from its start lasts no longer than this many times the usual word's.
const LONGEST_WORD: u64 = 2;

/// Ends each word timed by DTW at its last piece's time, or twice a usual word's length after its start if that is
/// later; never after the next word starts, nor the last of a segment after the segment's end.
fn end_words(segments: &mut [Segment]) {
    let starts: Vec<u64> = segments.iter().flat_map(|s| s.words.iter().map(|w| w.start)).collect();
    let mut lengths: Vec<u64> = starts.windows(2).map(|w| w[1].saturating_sub(w[0])).collect();
    lengths.sort_unstable();
    // The usual word: the median gap from one word's start to the next, between a fifth and a half of a second.
    let usual = lengths.get(lengths.len() / 2).copied().unwrap_or(400).clamp(200, 500);
    let mut next = starts.iter().skip(1);
    for segment in segments.iter_mut() {
        let count = segment.words.len();
        for (i, word) in segment.words.iter_mut().enumerate() {
            let mut until = next.next().copied().unwrap_or(u64::MAX);
            if i + 1 == count && segment.end > word.start {
                until = until.min(segment.end);
            }
            word.end = until.min(word.end.max(word.start + LONGEST_WORD * usual)).max(word.start);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// What whisper-cli 1.9.5 writes with `-ojf` (as `output_json` in examples/cli/cli.cpp does), for the start of
    /// the JFK sample: model and system details, then each segment, its tokens and their times.
    const JFK: &str = include_str!("../../tests/fixtures/whisper-jfk.json");

    #[test]
    fn whisper_cpps_json_is_read_into_segments_and_words() {
        let transcript = parse(JFK).unwrap();
        assert_eq!(transcript.language, "en");
        assert_eq!(transcript.segments.len(), 2);
        let first = &transcript.segments[0];
        assert_eq!((first.start, first.end), (0, 7_600));
        assert_eq!(first.text, "And so my fellow Americans,");
        let words: Vec<&str> = first.words.iter().map(|w| w.text.as_str()).collect();
        assert_eq!(words, ["And", "so", "my", "fellow", "Americans,"], "pieces of a word put back together");
        assert_eq!((first.words[4].start, first.words[4].end), (3_200, 4_400));
        assert!((first.words[4].p - 0.71).abs() < 0.001, "the least sure piece");
        assert_eq!(transcript.segments[1].words.first().map(|w| w.text.as_str()), Some("ask"));
    }

    /// What whisper-cli 1.9.5 heard, with Large v3 Turbo and its DTW times (`-dtw large.v3.turbo -nfa`), in George W.
    /// Bush's address on the loss of the shuttle Columbia, 1 February 2003 (a work of the US government, in the public
    /// domain; the recording is on Wikimedia Commons), cut down to what `parse` reads.
    const COLUMBIA: &str = include_str!("../../tests/fixtures/whisper-columbia.json");

    #[test]
    fn a_word_starts_at_its_dtw_time_and_ends_at_its_punctuation_or_soon_after() {
        let transcript = parse(COLUMBIA).unwrap();
        let words: Vec<&Word> = transcript.segments.iter().flat_map(|s| &s.words).collect();
        let find = |text: &str| words.iter().find(|w| w.text == text).unwrap();
        // " Americans" at 1.82 s, its comma at 2.88 s; " this" at 3.58 s.
        assert_eq!((find("Americans,").start, find("Americans,").end), (1_820, 2_880));
        assert_eq!(find("this").start, 3_580);
        // " news" at 4.92 s and " and" not until 6.42 s: the word is taken to last twice a usual word, and the rest is
        // the pause after it.
        let news = find("news");
        assert_eq!(news.start, 4_920);
        assert!(news.end > 5_100 && news.end < 6_000, "{news:?}");
        for pair in words.windows(2) {
            assert!(pair[0].start <= pair[0].end && pair[0].end <= pair[1].start, "{pair:?}");
        }
    }

    #[test]
    fn a_recorded_speech_comes_out_in_short_lines_that_follow_it() {
        let transcript = parse(COLUMBIA).unwrap();
        let lines = transcript.lines();
        for line in &lines {
            eprintln!("{:>6} {:>6} {:>4}  {}", line.start, line.end, line.text.chars().count(), line.text);
        }
        assert_eq!(transcript.segments.len(), 39);
        assert!(lines.len() >= 70, "{} lines", lines.len());
        let said: Vec<&str> = transcript.segments.iter().flat_map(|s| s.text.split_whitespace()).collect();
        let shown: Vec<&str> = lines.iter().flat_map(|l| l.text.split_whitespace()).collect();
        assert_eq!(shown, said, "every word, once, in order");
        for pair in lines.windows(2) {
            assert!(pair[0].start < pair[0].end && pair[0].end <= pair[1].start, "{pair:?}");
        }
        for line in &lines {
            let one_word = !line.text.contains(' ');
            assert!(one_word || line.text.chars().count() <= 44, "{line:?}");
            assert!(line.end - line.start <= 5_500, "{line:?}");
            for word in ["the", "a", "of", "to", "our"] {
                assert!(!line.text.ends_with(&format!(" {word}")), "{line:?}");
            }
        }
        let text = |i: usize| lines[i].text.as_str();
        assert!((0..lines.len()).any(|i| text(i) == "My fellow Americans,"), "a pause after a comma");
        assert!((0..lines.len()).all(|i| !text(i).ends_with("overlook the")), "not where whisper.cpp's segment ended");
    }

    #[test]
    fn without_dtw_times_lines_are_cut_by_whisper_cpps_own() {
        let mut transcript = parse(JFK).unwrap();
        transcript.segments.push(Segment { start: 11_000, end: 12_000, text: "[BLANK_AUDIO]".into(), words: vec![] });
        let lines = transcript.lines();
        let texts: Vec<&str> = lines.iter().map(|l| l.text.as_str()).collect();
        assert_eq!(
            texts,
            [
                "And so my fellow Americans,",
                "ask not what your country can do for you,",
                "ask what you can do for your country."
            ]
        );
        assert_eq!(lines[0].start, 0);
        assert_eq!(lines[2].end, 11_000 + 300);
    }

    #[test]
    fn a_line_said_over_and_over_is_kept_once() {
        let said = [
            "We walked to the river.",
            "And then we sat down.",
            "And then we sat down",
            "and then we sat down.",
            "The water was cold.",
            "And then we sat down.",
        ];
        let segments: Vec<Value> = (0..)
            .zip(said)
            .map(|(i, text)| {
                serde_json::json!({"offsets": {"from": i * 2_000, "to": i * 2_000 + 2_000}, "text": text, "tokens": []})
            })
            .collect();
        let json = serde_json::json!({"result": {"language": "en"}, "transcription": segments});
        let texts: Vec<String> = parse(&json.to_string()).unwrap().segments.into_iter().map(|s| s.text).collect();
        assert_eq!(
            texts,
            ["We walked to the river.", "And then we sat down.", "The water was cold.", "And then we sat down."],
            "a repeat right after is left out; the same line later is kept"
        );
    }

    #[test]
    fn what_whisper_cli_writes_that_json_has_no_word_for_is_still_read() {
        let json =
            "{\"result\": {\"language\": \"de\"}, \"transcription\": [{\"offsets\": {\"from\": 0, \"to\": 1000},\
            \"text\": \" Hallo\u{7}\", \"tokens\": [{\"text\": \" Hallo\", \"offsets\": {\"from\": 0, \"to\": 900},\
            \"p\": -nan, \"t_dtw\": -1}]}]}";
        let transcript = parse(json).unwrap();
        assert_eq!(transcript.language, "de");
        assert_eq!(transcript.segments[0].words[0].text, "Hallo");
        assert_eq!(transcript.segments[0].words[0].p, 0.0);
        assert_eq!(parse("not json"), Err(SpeechError::Unreadable));
        assert_eq!(parse("{\"result\": {}}"), Err(SpeechError::Unreadable));
    }

    /// A stand-in program: a shell script.
    #[cfg(unix)]
    fn program(path: &Path, script: &str) -> PathBuf {
        use std::os::unix::fs::PermissionsExt;
        std::fs::write(path, format!("#!/bin/sh\n{script}\n")).unwrap();
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o755)).unwrap();
        path.to_path_buf()
    }

    /// A stand-in whisper-cli that says `said` on its error stream and writes what it heard in `language` where `-of`
    /// says.
    #[cfg(unix)]
    fn listener(path: &Path, said: &str, language: &str) -> PathBuf {
        let json = format!(
            r#"{{"result": {{"language": "{language}"}}, "transcription": [{{"offsets": {{"from": 0, "to": 900}}, "text": " Hi.", "tokens": []}}]}}"#
        );
        program(
            path,
            &format!(
                "while [ \"$1\" != -of ]; do shift; done\necho '{said}' >&2\n\
                 echo '[00:00:00.000 --> 00:00:02.500]  Hi.'\nsleep 0.2\n\
                 echo 'whisper_print_progress_callback: progress = 50%' >&2\necho '{json}' > \"$2.json\""
            ),
        )
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn the_graphics_card_listens_first_and_the_processor_when_it_fails() {
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("speech");
        std::fs::create_dir_all(folder.join("models")).unwrap();
        std::fs::write(folder.join("models").join("ggml-tiny.bin"), b"").unwrap();
        let video = dir.path().join("clip.mp4");
        std::fs::write(&video, b"").unwrap();
        // Ten seconds of sound, after the WAV header.
        let ffmpeg =
            program(&dir.path().join("ffmpeg"), r#"for a; do out="$a"; done; head -c 320044 /dev/zero > "$out""#);
        let processor = listener(&dir.path().join("whisper-cli"), "whisper_backend_init_gpu: no GPU found", "de");
        let card = listener(&dir.path().join("card"), "whisper_backend_init_gpu: using Vulkan0 backend", "fr");
        let broken = program(
            &dir.path().join("broken"),
            "echo 'whisper_backend_init_gpu: using Vulkan0 backend' >&2; echo '[00:00:00.000 --> 00:00:01.000]  Hi.'
            echo 'ggml_vulkan: Device memory allocation of size 1048576000 failed.' >&2; exit 1",
        );
        let model = folder.join("models").join("ggml-tiny.bin");
        let work = folder.join("work").join("1");
        let request = |card| Request {
            folder: &folder,
            model: &model,
            dtw: Some("tiny"),
            work: &work,
            language: None,
            threads: 2,
            card,
        };
        let (_tx, stop) = watch::channel(false);
        let listen = |vulkan: Option<&PathBuf>, card: bool| {
            let whisper = Whisper { program: processor.clone(), vulkan: vulkan.cloned() };
            let (ffmpeg, video, stop) = (ffmpeg.clone(), video.clone(), stop.clone());
            let request = request(card);
            async move {
                let mut stages = Vec::new();
                let heard = transcribe(&ffmpeg, &whisper, &video, &request, &stop, &mut |s| stages.push(s)).await;
                (heard.map(|h| (h.transcript.language, h.on)), stages)
            }
        };

        use Device::*;
        let (heard, stages) = listen(Some(&card), true).await;
        assert_eq!(heard, Ok(("fr".into(), GraphicsCard)), "the Vulkan build, which used the card");
        let heard = [25, 50].map(|percent| Stage::Listening { percent, on: GraphicsCard });
        assert!(heard.iter().all(|s| stages.contains(s)), "2.5 s of 10 heard, then whisper-cli's 50%: {stages:?}");
        assert!(!folder.join(CARD_LOG).exists());
        let (heard, stages) = listen(Some(&broken), true).await;
        assert_eq!(heard, Ok(("de".into(), ProcessorAfterCard)), "the processor's, once the Vulkan build failed");
        assert_eq!(stages[1], Stage::Listening { percent: 0, on: Processor });
        assert!(stages.contains(&Stage::Listening { percent: 0, on: ProcessorAfterCard }), "again: {stages:?}");
        let log = std::fs::read_to_string(folder.join(CARD_LOG)).unwrap();
        assert!(log.contains("broken") && log.contains("ggml_vulkan: Device memory allocation"), "{log}");
        assert!(!log.contains("Hi."), "what it heard stays out of the log");
        let (heard, _) = listen(Some(&dir.path().join("not there")), true).await;
        assert_eq!(heard, Ok(("de".into(), ProcessorAfterCard)), "a Vulkan build that would not start");
        let (heard, _) = listen(Some(&card), false).await;
        assert_eq!(heard, Ok(("de".into(), Processor)), "the graphics card turned off");
        let (heard, _) = listen(None, true).await;
        assert_eq!(heard, Ok(("de".into(), Processor)), "no Vulkan build");
        assert!(uses_card("whisper_backend_init_gpu: using Vulkan0 backend\r"));
        assert!(!uses_card("whisper_backend_init_gpu: no GPU found"));
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn a_program_writing_bytes_that_are_not_utf_8_and_plenty_of_them_still_ends() {
        let dir = tempfile::tempdir().unwrap();
        // A byte that is not UTF-8, then more than a pipe holds, on both streams.
        let noisy = program(
            &dir.path().join("noisy"),
            r"printf 'caf\351\n' >&2; printf 'caf\351\n'; head -c 300000 /dev/zero | tr '\0' 'a' >&2
            head -c 300000 /dev/zero | tr '\0' 'b'; echo; echo >&2; echo done >&2",
        );
        let (_tx, stop) = watch::channel(false);
        let mut lines = Vec::new();
        let ran = tokio::time::timeout(
            std::time::Duration::from_secs(20),
            run(crate::program::program(&noisy), &stop, &mut |line| {
                lines.push(line.chars().take(8).collect::<String>())
            }),
        )
        .await;
        assert_eq!(ran.expect("it ended"), Ok(true));
        assert!(lines.contains(&"caf\u{fffd}".to_string()), "{lines:?}");
        // Each stream to its end: the last line of each, in whichever order the two streams came in.
        assert!(lines.iter().any(|l| l == "done") && lines.iter().any(|l| l.starts_with('b')), "{lines:?}");
    }

    #[test]
    fn progress_is_read_from_what_whisper_cli_says() {
        assert_eq!(progress("whisper_print_progress_callback: progress =  42%"), Some(42));
        assert_eq!(progress("whisper_print_progress_callback: progress = 100%"), Some(100));
        assert_eq!(progress("whisper_print_progress_callback: progress = 272%"), Some(100));
        assert_eq!(progress("whisper_full_with_state: auto-detected language: en (p = 0.97)"), None);
        assert_eq!(heard_until("[00:01:02.340 --> 01:00:05.000]  And so my fellow Americans,"), Some(3_605_000));
        assert_eq!(heard_until("[00:00:00.000 --> 00:00:02.500]  "), Some(2_500));
        assert_eq!(heard_until("whisper_print_progress_callback: progress =  42%"), None);
        assert_eq!(heard_until("[BLANK_AUDIO]"), None);
    }

    #[test]
    fn unspaced_tokens_keep_boundaries_while_merging_ascii_punctuation_and_incomplete_utf8() {
        let json = serde_json::json!({
            "result": { "language": "zh" },
            "transcription": [{
                "offsets": { "from": 0, "to": 3000 },
                "text": " 我用 ChatGPT 写了代码，对吧？",
                "tokens": [
                    { "text": " 我", "offsets": { "from": 0, "to": 200 }, "p": 0.9, "t_dtw": 0 },
                    { "text": "用", "offsets": { "from": 200, "to": 400 }, "p": 0.9, "t_dtw": 20 },
                    { "text": " Chat", "offsets": { "from": 400, "to": 700 }, "p": 0.85, "t_dtw": 40 },
                    { "text": "GPT", "offsets": { "from": 700, "to": 900 }, "p": 0.8, "t_dtw": 70 },
                    { "text": " 写", "offsets": { "from": 900, "to": 1100 }, "p": 0.9, "t_dtw": 90 },
                    { "text": "了", "offsets": { "from": 1100, "to": 1300 }, "p": 0.9, "t_dtw": 110 },
                    { "text": "代码", "offsets": { "from": 1300, "to": 1600 }, "p": 0.9, "t_dtw": 130 },
                    { "text": "，", "offsets": { "from": 1600, "to": 1700 }, "p": 0.9, "t_dtw": 160 },
                    { "text": "对", "offsets": { "from": 2000, "to": 2200 }, "p": 0.9, "t_dtw": 200 },
                    { "text": "\u{FFFD}", "offsets": { "from": 2200, "to": 2300 }, "p": 0.5, "t_dtw": 220 },
                    { "text": "吧", "offsets": { "from": 2300, "to": 2500 }, "p": 0.9, "t_dtw": 230 },
                    { "text": "？", "offsets": { "from": 2500, "to": 2600 }, "p": 0.9, "t_dtw": 250 }
                ]
            }]
        });
        let transcript = parse(&json.to_string()).unwrap();
        let words: Vec<&str> = transcript.segments[0].words.iter().map(|w| w.text.as_str()).collect();
        assert_eq!(words, ["我", "用", " ChatGPT", " 写", "了", "代码，", "对\u{FFFD}吧？"]);
        let lines = transcript.lines();
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].text, "我用 ChatGPT 写了代码，对\u{FFFD}吧？");
    }

    #[test]
    fn unspaced_thai_combining_mark_tokens_merge_into_preceding_consonant() {
        let json = serde_json::json!({
            "result": { "language": "th" },
            "transcription": [
                {
                    "offsets": { "from": 0, "to": 2000 },
                    "text": "วันนี้ที่",
                    "tokens": [
                        { "text": "ว", "offsets": { "from": 0, "to": 200 }, "p": 0.9, "t_dtw": 0 },
                        { "text": "\u{0E31}", "offsets": { "from": 200, "to": 300 }, "p": 0.8, "t_dtw": 20 },
                        { "text": "น", "offsets": { "from": 300, "to": 500 }, "p": 0.9, "t_dtw": 30 },
                        { "text": "น", "offsets": { "from": 500, "to": 700 }, "p": 0.9, "t_dtw": 50 },
                        { "text": "\u{0E35}", "offsets": { "from": 700, "to": 800 }, "p": 0.85, "t_dtw": 70 },
                        { "text": "\u{0E49}", "offsets": { "from": 800, "to": 900 }, "p": 0.8, "t_dtw": 80 },
                        { "text": "ท", "offsets": { "from": 900, "to": 1100 }, "p": 0.9, "t_dtw": 90 },
                        { "text": "\u{0E35}\u{0E48}", "offsets": { "from": 1100, "to": 1300 }, "p": 0.75, "t_dtw": 110 }
                    ]
                },
                {
                    "offsets": { "from": 6000, "to": 6400 },
                    "text": "\u{0E31}ก",
                    "tokens": [
                        { "text": "\u{0E31}", "offsets": { "from": 6000, "to": 6100 }, "p": 0.7, "t_dtw": 600 },
                        { "text": "ก", "offsets": { "from": 6100, "to": 6400 }, "p": 0.9, "t_dtw": 610 }
                    ]
                }
            ]
        });
        let transcript = parse(&json.to_string()).unwrap();
        let words: Vec<&str> = transcript.segments[0].words.iter().map(|w| w.text.as_str()).collect();
        assert_eq!(words, ["วั", "น", "นี้", "ที่"]);
        // Leading combining mark with no preceding Word starts a new Word.
        let leading_words: Vec<&str> = transcript.segments[1].words.iter().map(|w| w.text.as_str()).collect();
        assert_eq!(leading_words, ["\u{0E31}", "ก"]);
        let lines = transcript.lines();
        assert_eq!(lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>(), ["วันนี้ที่", "\u{0E31}ก"]);
    }

    #[test]
    fn shared_parity_fixture_matches_parse_and_lines() {
        let fixture: Value = serde_json::from_str(include_str!("../../tests/fixtures/speech-parity.json")).unwrap();
        for case in fixture["parse_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let raw = serde_json::to_string(&case["json"]).unwrap();
            let transcript = parse(&raw).unwrap_or_else(|e| panic!("{name}: parse failed: {e:?}"));
            assert_eq!(transcript.language, case["expected_language"].as_str().unwrap(), "{name}: language");
            let expected_segments = case["expected_segments"].as_array().unwrap();
            assert_eq!(transcript.segments.len(), expected_segments.len(), "{name}: segment count");
            for (seg, exp_seg) in transcript.segments.iter().zip(expected_segments) {
                assert_eq!(seg.start, exp_seg["start"].as_u64().unwrap(), "{name}: seg.start");
                assert_eq!(seg.end, exp_seg["end"].as_u64().unwrap(), "{name}: seg.end");
                assert_eq!(seg.text, exp_seg["text"].as_str().unwrap(), "{name}: seg.text");
                let exp_words = exp_seg["words"].as_array().unwrap();
                assert_eq!(seg.words.len(), exp_words.len(), "{name}: word count");
                for (w, exp_w) in seg.words.iter().zip(exp_words) {
                    assert_eq!(w.text, exp_w["text"].as_str().unwrap(), "{name}: word.text");
                    assert_eq!(w.start, exp_w["start"].as_u64().unwrap(), "{name}: word.start");
                    assert_eq!(w.end, exp_w["end"].as_u64().unwrap(), "{name}: word.end");
                    assert!(
                        (w.p - exp_w["p"].as_f64().unwrap() as f32).abs() < 0.001,
                        "{name}: word.p {} != {}",
                        w.p,
                        exp_w["p"]
                    );
                }
            }
            let expected_lines: Vec<&str> =
                case["expected_lines"].as_array().unwrap().iter().map(|v| v.as_str().unwrap()).collect();
            let actual_lines: Vec<String> = transcript.lines().into_iter().map(|l| l.text).collect();
            assert_eq!(actual_lines, expected_lines, "{name}: lines");
        }
    }

    #[test]
    fn whisper_listens_with_about_a_thread_a_core() {
        let n = threads();
        assert!((1..=12).contains(&n), "{n}");
    }
}

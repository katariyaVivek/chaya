//! Subtitles made by a service the person chose, which is sent the video's sound: Groq's or OpenAI's Whisper, or
//! Google's Gemini Transcribe, with the key saved under AI model; or a service at an address the person gives that
//! answers OpenAI's `/audio/transcriptions` (a Whisper server on a PC, or a host they choose). ffmpeg turns the sound
//! into 16 kHz mono samples, sent five minutes at a time; what comes back, each word with its time, becomes the same
//! `Transcript` whisper.cpp's does, so the same `lines` cut it. This is the phone's `CloudSpeech`, ported.
//!
//! The key is never kept here: the app reads it from Windows Credential Manager and hands it in with the `Endpoint`.

use std::io::SeekFrom;
use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::sync::watch;

use super::whisper::{run, Device, Segment, Stage, Transcript, Word};
use super::SpeechError;
use crate::ai::{self, AiError, Endpoint};
use crate::program::program;

/// A service that makes subtitles, as Settings › Speech recognition offers it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Cloud {
    Groq,
    OpenAi,
    Gemini,
    /// The person's own: its address, model and key are theirs, and so is its price.
    Own,
}

/// How a service is asked to listen.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Wire {
    /// OpenAI's `/audio/transcriptions`, which Groq and many others speak: a WAV file up, `verbose_json` back.
    Whisper,
    /// Google's Interactions API (`/interactions`), for Gemini Transcribe: the WAV in the request, each word's time back.
    Gemini,
}

/// The name the person's own service's key is kept under, beside the AI model's keys; no AI model service has it.
pub const OWN_KEY: &str = "speech";

/// Five minutes of sound to a request: 9.6 MB as WAV, so an upload that fails loses little.
pub const PIECE_SECONDS: u64 = 300;

/// Checkpoint file written inside `work` after each completed five-minute piece.
pub(crate) const PROGRESS_FILE: &str = "progress.json";

/// How often a request refused for too many requests is tried again, the wait when `Retry-After` is omitted, and the
/// longest wait before retrying.
const RATE_TRIES: usize = 4;
const DEFAULT_RETRY_AFTER: u64 = 20;
const LONGEST_WAIT: u64 = 90;

const RATE: u64 = 16_000;

/// The revision of Google's Interactions API whose answers `from_gemini` reads.
pub const GEMINI_REVISION: &str = "2026-05-20";

impl Cloud {
    pub const ALL: [Cloud; 4] = [Cloud::Groq, Cloud::OpenAi, Cloud::Gemini, Cloud::Own];

    /// The AI model service whose key it uses (`ai::SERVICES`), or `OWN_KEY`.
    pub fn key_name(self) -> &'static str {
        match self {
            Cloud::Groq => "groq",
            Cloud::OpenAi => "openai",
            Cloud::Gemini => "gemini",
            Cloud::Own => OWN_KEY,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Cloud::Groq => "Groq",
            Cloud::OpenAi => "OpenAI",
            Cloud::Gemini => "Gemini",
            Cloud::Own => "Your service",
        }
    }

    /// Its model; the person names their own service's.
    pub fn model(self) -> &'static str {
        match self {
            Cloud::Groq => "whisper-large-v3",
            // The only OpenAI model that gives each word's time; OpenAI says it ends in February 2027.
            Cloud::OpenAi => "whisper-1",
            Cloud::Gemini => "gemini-transcribe-1",
            Cloud::Own => "",
        }
    }

    /// Its price, as the settings say it.
    pub fn price(self) -> &'static str {
        match self {
            Cloud::Groq => "about 11¢ an hour of video",
            Cloud::OpenAi => "about 36¢ an hour of video",
            // Google's blended estimate is $0.0032 a minute; on its free tier Google may learn from what is sent.
            Cloud::Gemini => {
                "about 19¢ an hour of video, or free on Google's free tier, where Google may use it to improve its \
                 products"
            }
            Cloud::Own => "",
        }
    }

    fn wire(self) -> Wire {
        match self {
            Cloud::Gemini => Wire::Gemini,
            _ => Wire::Whisper,
        }
    }
}

/// Where `cloud` is reached, with `key`: its own address, or the person's (`own_address`), which must be https, or
/// http on this PC or the local network, as the AI model's own address must.
pub fn endpoint(cloud: Cloud, own_address: Option<&str>, key: Option<String>) -> Result<Endpoint, AiError> {
    let settings = match cloud {
        Cloud::Own => {
            ai::Settings { service: Some("custom".into()), address: own_address.map(str::to_string), model: None }
        }
        _ => ai::Settings { service: Some(cloud.key_name().into()), address: None, model: None },
    };
    Endpoint::new(&settings, key)
}

/// What to ask: which service, where, for which model, and the language when it is known.
pub struct Ask<'a> {
    pub cloud: Cloud,
    pub endpoint: &'a Endpoint,
    pub model: &'a str,
    pub language: Option<&'a str>,
}

/// Identifies the transcription job so a checkpoint is only resumed for the same service, model, endpoint host/path,
/// requested language, and extracted PCM length. Never stores credentials or API keys.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
struct Fingerprint {
    cloud: Cloud,
    model: String,
    host: String,
    path: String,
    requested_language: Option<String>,
    total: u64,
}

impl Fingerprint {
    fn for_ask(ask: &Ask<'_>, total: u64) -> Fingerprint {
        Fingerprint {
            cloud: ask.cloud,
            model: ask.model.to_string(),
            host: ask.endpoint.address.host_str().unwrap_or("").to_string(),
            path: ask.endpoint.address.path().to_string(),
            requested_language: ask.language.map(str::to_string),
            total,
        }
    }
}

/// Saved partial transcription progress written to `progress.json` after each completed chunk.
#[derive(Clone, Debug, Serialize, Deserialize)]
struct Progress {
    fingerprint: Fingerprint,
    done: u64,
    language: String,
    segments: Vec<Segment>,
}

/// Loads `progress.json` from `work` when it matches `fingerprint` and points to a valid partial offset; discards
/// stale or corrupt checkpoints so transcription falls back cleanly to chunk zero.
async fn load_progress(work: &Path, fingerprint: &Fingerprint) -> Option<Progress> {
    let path = work.join(PROGRESS_FILE);
    let bytes = match tokio::fs::read(&path).await {
        Ok(bytes) => bytes,
        Err(_) => return None,
    };
    let valid = serde_json::from_slice::<Progress>(&bytes).ok().filter(|p| {
        p.fingerprint == *fingerprint && p.done > 0 && p.done < fingerprint.total && p.done.is_multiple_of(2)
    });
    if valid.is_none() {
        let _ = tokio::fs::remove_file(&path).await;
    }
    valid
}

/// Atomically persists `progress` to `progress.json` via `progress.json.part` and rename.
async fn save_progress(work: &Path, progress: &Progress) {
    let Ok(bytes) = serde_json::to_vec(progress) else {
        return;
    };
    let path = work.join(PROGRESS_FILE);
    let part = work.join("progress.json.part");
    if tokio::fs::write(&part, &bytes).await.is_ok() && tokio::fs::rename(&part, &path).await.is_err() {
        let _ = tokio::fs::remove_file(&part).await;
    }
}

/// Sends one PCM chunk to the service, retrying HTTP 429 (`AiError::RateLimited`) up to `RATE_TRIES` attempts with
/// `Retry-After` backoff (defaulting to 20 s, capped at 90 s) and immediate cancellation when `stop` becomes true.
async fn listen_with_retry(
    client: &reqwest::Client,
    piece: &Ask<'_>,
    pcm: &[u8],
    stop: &watch::Receiver<bool>,
) -> Result<Transcript, SpeechError> {
    let mut stopped = stop.clone();
    for tried in 1.. {
        if *stopped.borrow() {
            return Err(SpeechError::Stopped);
        }
        let said = tokio::select! {
            said = listen(client, piece, pcm) => said,
            _ = stopped.wait_for(|s| *s) => return Err(SpeechError::Stopped),
        };
        match said {
            Ok(transcript) => return Ok(transcript),
            Err(AiError::RateLimited(after)) if tried < RATE_TRIES => {
                let wait = Duration::from_secs(after.unwrap_or(DEFAULT_RETRY_AFTER).min(LONGEST_WAIT));
                tokio::select! {
                    _ = tokio::time::sleep(wait) => {}
                    _ = stopped.wait_for(|s| *s) => return Err(SpeechError::Stopped),
                }
            }
            Err(error) => return Err(SpeechError::Service(error.message(&named(piece)))),
        }
    }
    unreachable!("the loop returns")
}

/// Turns `video`'s sound into samples with `ffmpeg` (in `work`, left for the caller to delete), sends them to the
/// service five minutes at a time, and puts what each piece heard at its place in the video. The language heard in the
/// first piece is asked for in the rest, when none was chosen. `stop` turning true stops it between pieces, while a
/// piece is sent, or during a rate-limit wait (`SpeechError::Stopped`); a service's refusal is said in its words
/// (`SpeechError::Service`). Completed pieces are checkpointed to `progress.json` so stopped or failed jobs resume.
pub async fn transcribe(
    ffmpeg: &Path,
    video: &Path,
    work: &Path,
    ask: &Ask<'_>,
    stop: &watch::Receiver<bool>,
    on_stage: &mut (dyn FnMut(Stage) + Send),
) -> Result<Transcript, SpeechError> {
    tokio::fs::create_dir_all(work).await.map_err(|_| SpeechError::CantWrite)?;
    let sound = work.join("sound.pcm");
    on_stage(Stage::Sound);
    let mut command = program(ffmpeg);
    command
        .args(["-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i"])
        .arg(video)
        .args(["-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "s16le"])
        .arg(&sound);
    match run(command, stop, &mut |_| {}).await {
        Ok(true) => {}
        Ok(false) => return Err(SpeechError::NoSound),
        Err(error) => {
            if matches!(error, SpeechError::Stopped | SpeechError::Service(_)) {
                let _ = tokio::fs::remove_file(&sound).await;
            }
            return Err(error);
        }
    }
    let total = tokio::fs::metadata(&sound).await.map_or(0, |m| m.len());
    if total < 2 {
        return Err(SpeechError::NoSound);
    }
    let fingerprint = Fingerprint::for_ask(ask, total);
    let result = transcribe_pieces(&sound, work, ask, &fingerprint, total, stop, on_stage).await;
    if matches!(result, Err(SpeechError::Stopped | SpeechError::Service(_))) {
        let _ = tokio::fs::remove_file(&sound).await;
    }
    result
}

async fn transcribe_pieces(
    sound: &Path,
    work: &Path,
    ask: &Ask<'_>,
    fingerprint: &Fingerprint,
    total: u64,
    stop: &watch::Receiver<bool>,
    on_stage: &mut (dyn FnMut(Stage) + Send),
) -> Result<Transcript, SpeechError> {
    let piece_bytes = PIECE_SECONDS * RATE * 2;
    let mut file = tokio::fs::File::open(sound).await.map_err(|_| SpeechError::NoSound)?;
    let client = ask.endpoint.client_for(Duration::from_secs(PIECE_SECONDS));
    let (mut heard, mut language, mut done) = match load_progress(work, fingerprint).await {
        Some(saved) => {
            let language = ask
                .language
                .map(str::to_string)
                .or_else(|| (!saved.language.is_empty()).then(|| saved.language.clone()));
            (Transcript { language: saved.language, segments: saved.segments }, language, saved.done)
        }
        None => (Transcript { language: String::new(), segments: Vec::new() }, ask.language.map(str::to_string), 0u64),
    };
    if done > 0 {
        file.seek(SeekFrom::Start(done)).await.map_err(|_| SpeechError::NoSound)?;
    }
    on_stage(Stage::Listening { percent: (done * 100 / total) as u8, on: Device::Service });
    while done < total {
        if *stop.borrow() {
            return Err(SpeechError::Stopped);
        }
        let mut pcm = vec![0u8; piece_bytes.min(total - done) as usize];
        file.read_exact(&mut pcm).await.map_err(|_| SpeechError::NoSound)?;
        let at = done / 2 * 1000 / RATE;
        let piece = Ask { language: language.as_deref(), ..*ask };
        let said = listen_with_retry(&client, &piece, &pcm, stop).await?;
        if language.is_none() && !said.language.is_empty() {
            language = Some(said.language.clone());
        }
        if heard.language.is_empty() {
            heard.language = said.language.clone();
        }
        heard.segments.extend(said.segments.into_iter().map(|s| moved(s, at)));
        done += pcm.len() as u64;
        save_progress(
            work,
            &Progress {
                fingerprint: fingerprint.clone(),
                done,
                language: heard.language.clone(),
                segments: heard.segments.clone(),
            },
        )
        .await;
        on_stage(Stage::Listening { percent: (done * 100 / total) as u8, on: Device::Service });
    }
    Ok(heard)
}

/// How a sentence names the service: its name, or the host of the person's own.
pub fn named(ask: &Ask<'_>) -> String {
    match ask.cloud {
        Cloud::Own => ask.endpoint.address.host_str().unwrap_or("The service").to_string(),
        cloud => cloud.label().to_string(),
    }
}

/// `segment` from a piece that starts `at` ms into the video, put at its place.
fn moved(segment: Segment, at: u64) -> Segment {
    Segment {
        start: segment.start + at,
        end: segment.end + at,
        words: segment.words.into_iter().map(|w| Word { start: w.start + at, end: w.end + at, ..w }).collect(),
        ..segment
    }
}

/// What was said in `pcm` (16 kHz mono, 16-bit little-endian), as the service heard it.
pub async fn listen(client: &reqwest::Client, ask: &Ask<'_>, pcm: &[u8]) -> Result<Transcript, AiError> {
    let wav = wav(pcm);
    let request = match ask.cloud.wire() {
        Wire::Whisper => {
            let (boundary, body) = form(ask, &wav);
            let request = client
                .post(ask.endpoint.address.join("audio/transcriptions").map_err(|_| AiError::BadAddress)?)
                .header("Content-Type", format!("multipart/form-data; boundary={boundary}"))
                .body(body);
            match &ask.endpoint.key {
                Some(key) => request.bearer_auth(key),
                None => request,
            }
        }
        Wire::Gemini => {
            let request = client
                .post(gemini_address(ask.endpoint).map_err(|_| AiError::BadAddress)?)
                .header("Content-Type", "application/json")
                .header("Api-Revision", GEMINI_REVISION)
                .body(gemini_body(ask, &wav));
            match &ask.endpoint.key {
                Some(key) => request.header("x-goog-api-key", key),
                None => request,
            }
        }
    };
    let response = request.send().await.map_err(|_| AiError::Unreachable)?;
    if !response.status().is_success() {
        return Err(ai::failure(response).await);
    }
    let text = response.text().await.map_err(|_| AiError::Unreachable)?;
    let length = pcm.len() as u64 / 2 * 1000 / RATE;
    let heard = match ask.cloud.wire() {
        Wire::Whisper => from_verbose(&text),
        Wire::Gemini => from_gemini(&text, length),
    };
    // An answer without the times asked for would make subtitles with nothing to place them by
    heard.ok_or_else(|| failed_in(&text).unwrap_or(AiError::NotJson))
}

/// `pcm` as a 16 kHz mono 16-bit WAV file.
pub fn wav(pcm: &[u8]) -> Vec<u8> {
    let data = pcm.len() as u32;
    let mut out = Vec::with_capacity(44 + pcm.len());
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data).to_le_bytes());
    out.extend_from_slice(b"WAVEfmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&1u16.to_le_bytes()); // one channel
    out.extend_from_slice(&(RATE as u32).to_le_bytes());
    out.extend_from_slice(&(RATE as u32 * 2).to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data.to_le_bytes());
    out.extend_from_slice(pcm);
    out
}

/// OpenAI's form: the WAV, the model, `verbose_json` with every word's and segment's time, and the language if known.
fn form(ask: &Ask<'_>, wav: &[u8]) -> (String, Vec<u8>) {
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_nanos());
    let boundary = format!("chaya-{nanos:x}");
    let mut body = Vec::with_capacity(wav.len() + 1024);
    let mut field = |name: &str, value: &str| {
        let part = format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}\r\n");
        body.extend_from_slice(part.as_bytes());
    };
    field("model", ask.model);
    field("response_format", "verbose_json");
    field("timestamp_granularities[]", "word");
    field("timestamp_granularities[]", "segment");
    field("temperature", "0");
    if let Some(language) = ask.language {
        field("language", language);
    }
    body.extend_from_slice(
        format!(
            "--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sound.wav\"\r\nContent-Type: \
             audio/wav\r\n\r\n"
        )
        .as_bytes(),
    );
    body.extend_from_slice(wav);
    body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    (boundary, body)
}

/// Gemini's own API, where its OpenAI-compatible one is kept: `…/v1beta/openai/` is beside `…/v1beta/interactions`.
fn gemini_address(endpoint: &Endpoint) -> Result<url::Url, url::ParseError> {
    let address = endpoint.address.as_str();
    url::Url::parse(address.strip_suffix("openai/").unwrap_or(address))?.join("interactions")
}

/// Gemini Transcribe's request: verbatim, every word's time, not stored by Google for later, and the WAV as base64,
/// written straight from its bytes.
fn gemini_body(ask: &Ask<'_>, wav: &[u8]) -> Vec<u8> {
    let mut config = Map::new();
    config.insert("mode".into(), serde_json::json!({"type": "verbatim", "timestamp_granularities": ["word"]}));
    if let Some(language) = ask.language {
        config.insert("language_codes".into(), serde_json::json!([language]));
    }
    let head = serde_json::json!({
        "model": ask.model,
        "store": false,
        "generation_config": {"transcription_config": config},
    })
    .to_string();
    let mut body = Vec::with_capacity(wav.len() * 4 / 3 + head.len() + 128);
    body.extend_from_slice(&head.as_bytes()[..head.len() - 1]);
    body.extend_from_slice(br#","input":[{"type":"audio","mime_type":"audio/wav","data":""#);
    base64(wav, &mut body);
    body.extend_from_slice(br#""}]}"#);
    body
}

/// `bytes` as standard base64, onto `out`.
fn base64(bytes: &[u8], out: &mut Vec<u8>) {
    const ABC: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    for chunk in bytes.chunks(3) {
        let n =
            (chunk[0] as u32) << 16 | (*chunk.get(1).unwrap_or(&0) as u32) << 8 | *chunk.get(2).unwrap_or(&0) as u32;
        out.push(ABC[(n >> 18) as usize & 63]);
        out.push(ABC[(n >> 12) as usize & 63]);
        out.push(if chunk.len() > 1 { ABC[(n >> 6) as usize & 63] } else { b'=' });
        out.push(if chunk.len() > 2 { ABC[n as usize & 63] } else { b'=' });
    }
}

/// The words of an answer that came back but said it failed: Gemini's `errors`, or a step's `error`.
fn failed_in(json: &str) -> Option<AiError> {
    let root: Value = serde_json::from_str(json).ok()?;
    let step_error = root["steps"].as_array().and_then(|steps| steps.iter().find_map(|s| s.get("error")));
    let error = root["errors"].get(0).or(step_error)?;
    let said = error["message"].as_str()?.trim();
    (!said.is_empty()).then(|| AiError::Said(said.chars().take(200).collect::<String>().trim().to_string()))
}

fn ms(seconds: f64) -> u64 {
    let millis = seconds * 1000.0;
    if !seconds.is_finite() || !millis.is_finite() || millis <= 0.0 {
        0
    } else {
        millis.round() as u64
    }
}

/// The service's `verbose_json`: its segments, each with the words it gave in its time (by their middle); a segment
/// given without words has them spread evenly over it, so lines can still be cut. None when it is not that, or when it
/// gives what was said without any times (a service that answered `json` or `text` instead).
pub fn from_verbose(json: &str) -> Option<Transcript> {
    let root: Value = serde_json::from_str(json).ok()?;
    let words: Vec<Word> = root["words"]
        .as_array()
        .map(|list| {
            list.iter()
                .filter_map(|w| {
                    let text = w["word"].as_str()?.trim();
                    (!text.is_empty()).then(|| Word {
                        text: text.to_string(),
                        start: ms(w["start"].as_f64().unwrap_or(0.0)),
                        end: ms(w["end"].as_f64().unwrap_or(0.0)),
                        p: 1.0,
                    })
                })
                .collect()
        })
        .unwrap_or_default();
    let listed = root["segments"].as_array().filter(|s| !s.is_empty());
    let segments: Vec<Segment> = match listed {
        // Words only: one segment holding them all
        None if words.is_empty() => Vec::new(),
        None => {
            let text = words.iter().map(|w| w.text.as_str()).collect::<Vec<_>>().join(" ");
            vec![Segment { start: words[0].start, end: words[words.len() - 1].end, text, words }]
        }
        Some(list) => list
            .iter()
            .filter_map(|s| {
                let (start, end) = (ms(s["start"].as_f64()?), ms(s["end"].as_f64()?));
                let text = s["text"].as_str().unwrap_or("").trim().to_string();
                let inside: Vec<Word> = words
                    .iter()
                    .filter(|w| ((w.start + w.end) / 2) >= start && ((w.start + w.end) / 2) < end.max(start + 1))
                    .cloned()
                    .collect();
                let words = if inside.is_empty() { spread(&text, start, end) } else { inside };
                Some(Segment { start, end, text, words })
            })
            .collect(),
    };
    let said = root["text"].as_str();
    if segments.is_empty() && said.is_none_or(|t| !t.trim().is_empty()) {
        return None;
    }
    Some(Transcript { language: language_code(root["language"].as_str().unwrap_or("")), segments })
}

/// A word as Gemini placed it: what is shown, with the space after it, and when it was said.
struct Heard {
    shown: String,
    start: u64,
    end: u64,
}

/// Gemini Transcribe's answer: the text of its model output, and a `word_info` for each word with its time
/// ("1.200s"). A word is shown as the text from where it starts to where the next does, so it keeps the punctuation
/// after it; segments end with sentences. A text given without times is spread over the piece (`length`, in ms).
/// None when it is not that answer.
pub fn from_gemini(json: &str, length: u64) -> Option<Transcript> {
    let root: Value = serde_json::from_str(json).ok()?;
    let blocks: Vec<&Value> = root["steps"]
        .as_array()?
        .iter()
        .filter(|step| step["type"] == "model_output")
        .filter_map(|step| step["content"].as_array())
        .flatten()
        .filter(|content| content["type"] == "text")
        .collect();
    if blocks.is_empty() {
        return None;
    }
    let mut languages: Vec<String> = Vec::new();
    let segments = blocks.into_iter().flat_map(|block| gemini_segments(block, length, &mut languages)).collect();
    let mut counted: Vec<(String, usize)> = Vec::new();
    for language in languages {
        match counted.iter_mut().find(|(l, _)| *l == language) {
            Some((_, n)) => *n += 1,
            None => counted.push((language, 1)),
        }
    }
    let language = counted
        .into_iter()
        .fold(None, |best: Option<(String, usize)>, (lang, n)| match best {
            Some((_, max)) if n <= max => best,
            _ => Some((lang, n)),
        })
        .map(|(l, _)| l)
        .unwrap_or_default();
    Some(Transcript { language, segments })
}

fn gemini_segments(block: &Value, length: u64, languages: &mut Vec<String>) -> Vec<Segment> {
    let text = block["text"].as_str().unwrap_or("");
    let bytes = text.as_bytes();
    let infos: Vec<&Value> = block["annotations"]
        .as_array()
        .map(|list| list.iter().filter(|a| a["type"] == "word_info").collect())
        .unwrap_or_default();
    for info in &infos {
        if let Some(code) = info["language_code"].as_str().filter(|c| !c.trim().is_empty()) {
            languages.push(code.split('-').next().unwrap_or(code).to_lowercase());
        }
    }
    // Where each word starts in the text, while they run in order on character boundaries; else each word's own text
    let at: Vec<Option<usize>> = infos.iter().map(|i| i["start_index"].as_u64().map(|n| n as usize)).collect();
    let placed = at.iter().all(|a| a.is_some_and(|a| a <= bytes.len() && text.is_char_boundary(a)))
        && at.windows(2).all(|pair| pair[0] <= pair[1]);
    let heard: Vec<Heard> = infos
        .iter()
        .enumerate()
        .filter_map(|(i, info)| {
            let start = offset(&info["start_offset"])?;
            let end = offset(&info["end_offset"]).unwrap_or(start).max(start);
            let shown = if placed {
                let from = at[i].unwrap_or(0);
                let to = at.get(i + 1).copied().flatten().unwrap_or(bytes.len());
                text[from..to].to_string()
            } else {
                format!("{} ", info["text"].as_str().unwrap_or(""))
            };
            (!shown.trim().is_empty()).then_some(Heard { shown, start, end })
        })
        .collect();
    if heard.is_empty() {
        let said = text.trim();
        return if said.is_empty() {
            Vec::new()
        } else {
            vec![Segment { start: 0, end: length, text: said.to_string(), words: spread(said, 0, length) }]
        };
    }
    // A segment to each sentence, so a language written without spaces still has lines of a sentence each
    let mut sentences: Vec<Vec<Heard>> = vec![Vec::new()];
    for word in heard {
        let ends = word.shown.trim_end().chars().last().is_some_and(|c| ".!?…。！？".contains(c));
        if let Some(open) = sentences.last_mut() {
            open.push(word);
        }
        if ends {
            sentences.push(Vec::new());
        }
    }
    sentences
        .into_iter()
        .filter(|words| !words.is_empty())
        .map(|words| Segment {
            start: words[0].start,
            end: words[words.len() - 1].end,
            text: words.iter().map(|w| w.shown.as_str()).collect::<String>().trim().to_string(),
            words: words
                .iter()
                .map(|w| Word { text: w.shown.trim().to_string(), start: w.start, end: w.end, p: 1.0 })
                .collect(),
        })
        .collect()
}

/// "1.200s" (or a number of seconds) in ms; None when it is neither.
fn offset(value: &Value) -> Option<u64> {
    let seconds = match value {
        Value::Number(n) => n.as_f64()?,
        Value::String(s) => s.trim().strip_suffix('s').unwrap_or(s.trim()).parse().ok()?,
        _ => return None,
    };
    let millis = seconds * 1000.0;
    if !seconds.is_finite() || !millis.is_finite() || seconds < 0.0 {
        return None;
    }
    Some(millis.round() as u64)
}

/// `text`'s words spread evenly from `start` to `end`.
fn spread(text: &str, start: u64, end: u64) -> Vec<Word> {
    let words: Vec<&str> = text.split_whitespace().collect();
    if words.is_empty() {
        return Vec::new();
    }
    let each = ((end.saturating_sub(start)) / words.len() as u64).max(1);
    words
        .iter()
        .enumerate()
        .map(|(i, w)| Word {
            text: w.to_string(),
            start: start + i as u64 * each,
            end: start + (i as u64 + 1) * each,
            p: 1.0,
        })
        .collect()
}

/// Whisper's languages, as services name them in `verbose_json` ("English", "english") and their codes.
const LANGUAGES: &str = "en english,zh chinese,de german,es spanish,ru russian,ko korean,fr french,ja japanese,\
pt portuguese,tr turkish,pl polish,ca catalan,nl dutch,ar arabic,sv swedish,it italian,id indonesian,hi hindi,\
fi finnish,vi vietnamese,he hebrew,uk ukrainian,el greek,ms malay,cs czech,ro romanian,da danish,hu hungarian,\
ta tamil,no norwegian,th thai,ur urdu,hr croatian,bg bulgarian,lt lithuanian,la latin,mi maori,ml malayalam,\
cy welsh,sk slovak,te telugu,fa persian,lv latvian,bn bengali,sr serbian,az azerbaijani,sl slovenian,kn kannada,\
et estonian,mk macedonian,br breton,eu basque,is icelandic,hy armenian,ne nepali,mn mongolian,bs bosnian,\
kk kazakh,sq albanian,sw swahili,gl galician,mr marathi,pa punjabi,si sinhala,km khmer,sn shona,yo yoruba,\
so somali,af afrikaans,oc occitan,ka georgian,be belarusian,tg tajik,sd sindhi,gu gujarati,am amharic,\
yi yiddish,lo lao,uz uzbek,fo faroese,ht haitian creole,ps pashto,tk turkmen,nn nynorsk,mt maltese,\
sa sanskrit,lb luxembourgish,my myanmar,bo tibetan,tl tagalog,mg malagasy,as assamese,tt tatar,haw hawaiian,\
ln lingala,ha hausa,ba bashkir,jw javanese,su sundanese,yue cantonese";

/// "en" for "en", "english" or "English": services name the language either way. Empty when it is none of them.
pub fn language_code(said: &str) -> String {
    let name = said.trim().to_lowercase();
    if (2..=3).contains(&name.len()) && name.bytes().all(|b| b.is_ascii_alphabetic()) {
        return name;
    }
    LANGUAGES
        .split(',')
        .filter_map(|pair| pair.split_once(' '))
        .find(|(_, language)| *language == name)
        .map(|(code, _)| code.to_string())
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ai::stand_in::{Answer, StandIn};
    use serde_json::json;

    fn at(stand_in: &StandIn, service: &str, path: &str, key: Option<&str>) -> Endpoint {
        let settings = ai::Settings { service: Some(service.into()), address: Some(stand_in.url(path)), model: None };
        Endpoint::new(&settings, key.map(String::from)).unwrap()
    }

    fn ask<'a>(cloud: Cloud, endpoint: &'a Endpoint, language: Option<&'a str>) -> Ask<'a> {
        let model = if cloud == Cloud::Own { "Systran/faster-whisper-large-v3" } else { cloud.model() };
        Ask { cloud, endpoint, model, language }
    }

    /// What Groq answers with verbose_json and both granularities, for "Ask not what your country can do for you."
    fn groq() -> String {
        let words: Vec<Value> = "Ask not what your country can do for you."
            .split(' ')
            .enumerate()
            .map(|(i, w)| json!({"word": w, "start": i as f64 * 0.4, "end": i as f64 * 0.4 + 0.35}))
            .collect();
        json!({
            "task": "transcribe", "language": "English", "duration": 4.2,
            "text": " Ask not what your country can do for you.",
            "segments": [{"id": 0, "start": 0.0, "end": 4.2, "text": " Ask not what your country can do for you."}],
            "words": words,
        })
        .to_string()
    }

    /// What Gemini Transcribe answers with word timings: the text, and a `word_info` for each word, its text without
    /// the punctuation after it, where it starts in the text (in bytes) and when it was said.
    fn gemini(text: &str, language: &str) -> String {
        let mut infos = Vec::new();
        let mut from = None;
        for (i, c) in text.char_indices().chain([(text.len(), ' ')]) {
            let inside = !(c.is_whitespace() || ".,!?。？、".contains(c));
            match (from, inside) {
                (None, true) => from = Some(i),
                (Some(start), false) => {
                    let n = infos.len() as f64;
                    infos.push(json!({
                        "type": "word_info", "text": &text[start..i], "start_index": start, "end_index": i,
                        "start_offset": format!("{:.3}s", n * 0.4), "end_offset": format!("{:.3}s", n * 0.4 + 0.35),
                        "language_code": language,
                    }));
                    from = None;
                }
                _ => {}
            }
        }
        json!({
            "id": "v1_abc", "status": "completed", "model": "gemini-transcribe-1",
            "steps": [{"type": "model_output", "content": [{"type": "text", "text": text, "annotations": infos}]}],
        })
        .to_string()
    }

    fn pcm(seconds: f64) -> Vec<u8> {
        vec![1u8; (seconds * 32_000.0) as usize]
    }

    #[tokio::test]
    async fn whispers_form_carries_the_wav_the_model_and_both_timings_and_the_key_only_as_a_bearer() {
        let stand_in = StandIn::start(vec![("/openai/v1/audio/transcriptions", Answer::ok(groq()))]);
        let endpoint = at(&stand_in, "groq", "/openai/v1", Some("gsk_test"));
        let heard = listen(&endpoint.client(), &ask(Cloud::Groq, &endpoint, Some("en")), &pcm(1.0)).await.unwrap();
        assert_eq!(heard.language, "en");
        assert_eq!(heard.lines()[0].text, "Ask not what your country can do for you.");
        assert_eq!((heard.segments[0].words[3].start, heard.segments[0].words[3].end), (1_200, 1_550));
        let sent = &stand_in.sent()[0];
        assert_eq!(sent.authorization.as_deref(), Some("Bearer gsk_test"));
        for part in
            ["name=\"model\"", "whisper-large-v3", "verbose_json", "name=\"language\"", "filename=\"sound.wav\""]
        {
            assert!(sent.body.contains(part), "{part}");
        }
        assert_eq!(sent.body.matches("timestamp_granularities[]").count(), 2, "both timings");
        assert!(sent.body.contains("RIFF") && sent.body.contains("WAVEfmt "), "a WAV file");
    }

    #[test]
    fn a_wav_is_16_khz_mono_16_bit_around_the_samples_as_they_were() {
        let wav = wav(&[1, 2, 3, 4]);
        assert_eq!(wav.len(), 48);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(u32::from_le_bytes(wav[24..28].try_into().unwrap()), 16_000);
        assert_eq!(u16::from_le_bytes(wav[22..24].try_into().unwrap()), 1);
        assert_eq!(u16::from_le_bytes(wav[34..36].try_into().unwrap()), 16);
        assert_eq!(u32::from_le_bytes(wav[40..44].try_into().unwrap()), 4);
        assert_eq!(&wav[44..], &[1, 2, 3, 4]);
        let mut out = Vec::new();
        for (bytes, written) in [(&b"Man"[..], "TWFu"), (b"Ma", "TWE="), (b"M", "TQ=="), (b"", "")] {
            out.clear();
            base64(bytes, &mut out);
            assert_eq!(String::from_utf8(out.clone()).unwrap(), written);
        }
    }

    #[tokio::test]
    async fn gemini_transcribe_is_sent_the_sound_in_the_request_with_the_key_only_as_googles_header_and_not_kept() {
        let said = "Ask not what your country can do for you. And so, my fellow Americans.";
        let stand_in = StandIn::start(vec![("/v1beta/interactions", Answer::ok(gemini(said, "en-US")))]);
        let endpoint = at(&stand_in, "gemini", "/v1beta/openai", Some("AIza_test"));
        let sound = pcm(1.0);
        let heard = listen(&endpoint.client(), &ask(Cloud::Gemini, &endpoint, Some("en")), &sound).await.unwrap();
        assert_eq!(heard.language, "en");
        let sent = &stand_in.sent()[0];
        assert_eq!(sent.goog_api_key.as_deref(), Some("AIza_test"));
        assert_eq!(sent.authorization, None, "the key goes nowhere else");
        assert_eq!(sent.api_revision.as_deref(), Some(GEMINI_REVISION));
        let body: Value = serde_json::from_str(&sent.body).unwrap();
        assert_eq!(body["model"], "gemini-transcribe-1");
        assert_eq!(body["store"], false, "not stored by Google for later");
        let config = &body["generation_config"]["transcription_config"];
        assert_eq!(config["mode"], json!({"type": "verbatim", "timestamp_granularities": ["word"]}));
        assert_eq!(config["language_codes"], json!(["en"]));
        let audio = &body["input"][0];
        assert_eq!((audio["type"].as_str(), audio["mime_type"].as_str()), (Some("audio"), Some("audio/wav")));
        let data = audio["data"].as_str().unwrap();
        assert!(data.starts_with("UklGR"), "a WAV file, as base64");
        assert_eq!(data.len(), (44 + sound.len()).div_ceil(3) * 4);
    }

    #[test]
    fn geminis_words_keep_the_punctuation_after_them_at_their_times_and_each_sentence_is_a_segment() {
        let said = "Ask not what your country can do for you. And so, my fellow Americans.";
        let heard = from_gemini(&gemini(said, "en-US"), 10_000).unwrap();
        let texts: Vec<&str> = heard.segments.iter().map(|s| s.text.as_str()).collect();
        assert_eq!(texts, ["Ask not what your country can do for you.", "And so, my fellow Americans."]);
        let words: Vec<&Word> = heard.segments.iter().flat_map(|s| &s.words).collect();
        let shown: Vec<&str> = words[8..11].iter().map(|w| w.text.as_str()).collect();
        assert_eq!(shown, ["you.", "And", "so,"]);
        assert_eq!((words[3].start, words[3].end), (1_200, 1_550));
        assert_eq!(heard.lines()[0].text, "Ask not what your country can do for you.");

        let japanese = from_gemini(&gemini("こんにちは。元気ですか？", "ja-JP"), 10_000).unwrap();
        assert_eq!(japanese.language, "ja");
        let texts: Vec<&str> = japanese.segments.iter().map(|s| s.text.as_str()).collect();
        assert_eq!(texts, ["こんにちは。", "元気ですか？"], "cut by the bytes Gemini counts");
        assert_eq!(japanese.segments[1].start, 400);
    }

    #[tokio::test]
    async fn geminis_text_without_times_is_spread_and_an_answer_that_failed_or_refused_the_key_says_so() {
        let untimed = json!({"status": "completed", "steps": [{"type": "model_output",
            "content": [{"type": "text", "text": "Hello there"}]}]});
        let spread = from_gemini(&untimed.to_string(), 4_000).unwrap();
        let times: Vec<(u64, u64)> = spread.segments[0].words.iter().map(|w| (w.start, w.end)).collect();
        assert_eq!(times, [(0, 2_000), (2_000, 4_000)]);
        assert_eq!(from_gemini(r#"{"status": "completed", "steps": []}"#, 4_000), None);

        let failed = r#"{"status": "failed", "errors": [{"code": 3, "message": "The audio could not be read."}]}"#;
        let refused = r#"{"error": {"code": 400, "message": "API key not valid. Please pass a valid API key."}}"#;
        let stand_in = StandIn::answering(move |sent| match sent.goog_api_key.as_deref() {
            Some("bad") => Answer::status(400, refused),
            _ => Answer::ok(failed),
        });
        let good = at(&stand_in, "gemini", "/v1beta/openai", Some("good"));
        let heard = listen(&good.client(), &ask(Cloud::Gemini, &good, None), &pcm(0.1)).await;
        assert_eq!(heard, Err(AiError::Said("The audio could not be read.".into())));
        let bad = at(&stand_in, "gemini", "/v1beta/openai", Some("bad"));
        assert_eq!(listen(&bad.client(), &ask(Cloud::Gemini, &bad, None), &pcm(0.1)).await, Err(AiError::RefusedKey));
    }

    #[tokio::test]
    async fn the_persons_own_service_is_asked_for_their_model_with_no_key_and_silence_or_no_times_are_told_apart() {
        let stand_in = StandIn::answering(|sent| {
            if sent.body.contains("silence") {
                Answer::ok(r#"{"text": "", "segments": []}"#)
            } else if sent.body.contains("untimed") {
                Answer::ok(r#"{"text": "Ask not what your country can do for you."}"#)
            } else {
                Answer::ok(groq())
            }
        });
        let own = endpoint(Cloud::Own, Some(&stand_in.url("/v1")), None).unwrap();
        let heard = listen(&own.client(), &ask(Cloud::Own, &own, None), &pcm(0.5)).await.unwrap();
        assert_eq!(heard.lines()[0].text, "Ask not what your country can do for you.");
        let sent = &stand_in.sent()[0];
        assert_eq!(sent.path, "/v1/audio/transcriptions");
        assert_eq!(sent.authorization, None);
        assert!(sent.body.contains("Systran/faster-whisper-large-v3"), "its model");
        let quiet = Ask { model: "silence", ..ask(Cloud::Own, &own, None) };
        assert!(listen(&own.client(), &quiet, &pcm(0.1)).await.unwrap().segments.is_empty(), "silence is nothing said");
        let untimed = Ask { model: "untimed", ..ask(Cloud::Own, &own, None) };
        assert_eq!(listen(&own.client(), &untimed, &pcm(0.1)).await, Err(AiError::NotJson), "no times, no subtitles");
    }

    #[test]
    fn each_service_is_reached_at_its_own_address_and_the_persons_own_as_the_ai_models_would_be() {
        let groq = endpoint(Cloud::Groq, None, Some("gsk".into())).unwrap();
        assert_eq!(groq.address.as_str(), "https://api.groq.com/openai/v1/");
        let gemini = endpoint(Cloud::Gemini, None, Some("AIza".into())).unwrap();
        assert_eq!(
            gemini_address(&gemini).unwrap().as_str(),
            "https://generativelanguage.googleapis.com/v1beta/interactions"
        );
        assert_eq!(endpoint(Cloud::OpenAi, None, None).err(), Some(AiError::NoKey));
        assert!(endpoint(Cloud::Own, Some("https://speech.example.com/v1"), None).is_ok(), "a key it can do without");
        assert!(endpoint(Cloud::Own, Some("http://192.168.1.10:8000/v1"), None).is_ok());
        assert_eq!(endpoint(Cloud::Own, Some("http://speech.example.com/v1"), None).err(), Some(AiError::BadAddress));
        assert_eq!(endpoint(Cloud::Own, None, None).err(), Some(AiError::BadAddress));
        assert_eq!(language_code("English"), "en");
        assert_eq!(language_code("haitian creole"), "ht");
        assert_eq!(language_code("fr"), "fr");
        assert_eq!(language_code("Klingon"), "");
        assert_eq!(serde_json::to_string(&Cloud::OpenAi).unwrap(), r#""openai""#);
    }

    /// A stand-in for ffmpeg that writes `bytes` of sound wherever it is told to.
    #[cfg(unix)]
    fn ffmpeg(dir: &Path, bytes: u64) -> std::path::PathBuf {
        use std::os::unix::fs::PermissionsExt;
        let path = dir.join("ffmpeg");
        std::fs::write(&path, format!("#!/bin/sh\nfor a; do out=\"$a\"; done\nhead -c {bytes} /dev/zero > \"$out\"\n"))
            .unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
        path
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn a_video_is_sent_five_minutes_at_a_time_each_pieces_words_at_its_place_in_the_language_heard_first() {
        let dir = tempfile::tempdir().unwrap();
        // Five minutes and one second of sound: two pieces
        let ffmpeg = ffmpeg(dir.path(), (PIECE_SECONDS + 1) * 32_000);
        let stand_in = StandIn::start(vec![("/v1/audio/transcriptions", Answer::ok(groq()))]);
        let endpoint = at(&stand_in, "openai", "/v1", Some("sk"));
        let (_tx, stop) = watch::channel(false);
        let mut stages = Vec::new();
        let ask = ask(Cloud::OpenAi, &endpoint, None);
        let heard =
            transcribe(&ffmpeg, Path::new("video.mp4"), &dir.path().join("work"), &ask, &stop, &mut |s| stages.push(s))
                .await
                .unwrap();
        let sent = stand_in.sent();
        assert_eq!(sent.len(), 2);
        assert!(!sent[0].body.contains("name=\"language\""), "the first piece's language is heard");
        assert!(sent[1].body.contains("name=\"language\"\r\n\r\nen\r\n"), "and asked for after");
        assert!(sent[0].body.len() > sent[1].body.len(), "five minutes, then one second");
        assert_eq!(heard.language, "en");
        assert_eq!(heard.segments[1].start, PIECE_SECONDS * 1000);
        assert_eq!(heard.segments[1].words[3].start, PIECE_SECONDS * 1000 + 1_200);
        assert_eq!(stages.first(), Some(&Stage::Sound));
        assert_eq!(stages.last(), Some(&Stage::Listening { percent: 100, on: Device::Service }));

        let work = dir.path().join("work");
        let (tx, stopped) = watch::channel(true);
        let gone = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask, &stopped, &mut |_| {}).await;
        assert_eq!(gone.err(), Some(SpeechError::Stopped));
        drop(tx);
        let refused = StandIn::start(vec![("/v1/audio/transcriptions", Answer::status(401, "{}"))]);
        let endpoint = at(&refused, "openai", "/v1", Some("sk"));
        let ask = Ask { endpoint: &endpoint, ..ask };
        let failed = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask, &stop, &mut |_| {}).await;
        let words = "OpenAI refused the key. Check it, or make a new one.";
        assert_eq!(failed.err(), Some(SpeechError::Service(words.into())));
    }

    #[tokio::test]
    async fn redirects_are_not_followed_and_never_forward_keys() {
        for status in [307u16, 302] {
            let target = StandIn::answering(|_| Answer::ok("{}"));
            let location = target.url("/stolen");
            let source = StandIn::answering(move |_| Answer::redirect(status, location.clone()));

            let gemini = at(&source, "gemini", "/v1beta/openai", Some("chaya-canary-gemini-key"));
            let client = gemini.client_for(std::time::Duration::from_secs(10));
            assert_eq!(
                listen(&client, &ask(Cloud::Gemini, &gemini, None), &[0u8; 32]).await,
                Err(AiError::Status(status)),
                "gemini listen {status}"
            );

            let groq = at(&source, "groq", "/openai/v1", Some("chaya-canary-groq-key"));
            let client = groq.client_for(std::time::Duration::from_secs(10));
            assert_eq!(
                listen(&client, &ask(Cloud::Groq, &groq, None), &[0u8; 32]).await,
                Err(AiError::Status(status)),
                "groq listen {status}"
            );

            assert_eq!(source.sent().len(), 2, "source saw both requests for {status}");
            assert!(
                target.sent().is_empty(),
                "redirect target must receive zero requests for {status}, got: {:?}",
                target.sent()
            );
        }
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn rate_limited_429_retries_with_retry_after_and_non_429_does_not_retry() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::sync::Arc;

        let dir = tempfile::tempdir().unwrap();
        let ffmpeg = ffmpeg(dir.path(), 32_000);
        let calls = Arc::new(AtomicUsize::new(0));
        let counted = calls.clone();
        let stand_in = StandIn::answering(move |_| {
            let n = counted.fetch_add(1, Ordering::SeqCst);
            if n < 3 {
                Answer { status: 429, headers: vec![("Retry-After".into(), "0".into())], body: "{}".into() }
            } else {
                Answer::ok(groq())
            }
        });
        let endpoint = at(&stand_in, "openai", "/v1", Some("sk"));
        let (_tx, stop) = watch::channel(false);
        let ask = ask(Cloud::OpenAi, &endpoint, Some("en"));
        let heard = transcribe(&ffmpeg, Path::new("video.mp4"), &dir.path().join("ok"), &ask, &stop, &mut |_| {})
            .await
            .unwrap();
        assert_eq!(heard.language, "en");
        assert_eq!(calls.load(Ordering::SeqCst), 4, "3 rate limits then success on the 4th attempt");

        // Exceeding 4 attempts fails with SpeechError::Service.
        let always_429 = StandIn::answering(|_| Answer {
            status: 429,
            headers: vec![("Retry-After".into(), "0".into())],
            body: "{}".into(),
        });
        let endpoint = at(&always_429, "openai", "/v1", Some("sk"));
        let ask_429 = Ask { endpoint: &endpoint, ..ask };
        let work_429 = dir.path().join("exhausted");
        let err =
            transcribe(&ffmpeg, Path::new("video.mp4"), &work_429, &ask_429, &stop, &mut |_| {}).await.unwrap_err();
        assert!(matches!(err, SpeechError::Service(_)));
        assert_eq!(always_429.sent().len(), RATE_TRIES);
        assert!(!work_429.join("sound.pcm").exists(), "sound.pcm removed on service error");

        // Non-429 errors (401 RefusedKey, NotJson) are never retried.
        for answer in [Answer::status(401, "{}"), Answer::ok(r#"{"text": "no times"}"#)] {
            let stand_in = StandIn::answering(move |_| answer.clone());
            let endpoint = at(&stand_in, "openai", "/v1", Some("sk"));
            let ask_err = Ask { endpoint: &endpoint, ..ask };
            let err =
                transcribe(&ffmpeg, Path::new("video.mp4"), &dir.path().join("no-retry"), &ask_err, &stop, &mut |_| {})
                    .await
                    .unwrap_err();
            assert!(matches!(err, SpeechError::Service(_)));
            assert_eq!(stand_in.sent().len(), 1, "non-429 error must not be retried");
        }
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn stop_during_retry_after_sleep_cancels_immediately_and_preserves_prior_chunks() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::sync::Arc;
        use tokio::sync::Notify;

        let dir = tempfile::tempdir().unwrap();
        let ffmpeg = ffmpeg(dir.path(), (PIECE_SECONDS + 1) * 32_000);
        let (tx, stop) = watch::channel(false);
        let calls = Arc::new(AtomicUsize::new(0));
        let counted = calls.clone();
        let rate_limited = Arc::new(Notify::new());
        let notify_rate_limited = rate_limited.clone();
        let stop_tx = tx.clone();
        let stop_task = tokio::spawn(async move {
            rate_limited.notified().await;
            tokio::task::yield_now().await;
            let _ = stop_tx.send(true);
        });
        let stand_in = StandIn::answering(move |_| {
            let n = counted.fetch_add(1, Ordering::SeqCst);
            if n == 0 {
                Answer::ok(groq())
            } else {
                // Trigger stop after returning a 60s Retry-After so transcribe cancels during the sleep.
                notify_rate_limited.notify_one();
                Answer { status: 429, headers: vec![("Retry-After".into(), "60".into())], body: "{}".into() }
            }
        });
        let endpoint = at(&stand_in, "openai", "/v1", Some("sk-secret-key"));
        let ask = ask(Cloud::OpenAi, &endpoint, None);
        let work = dir.path().join("work");
        let err = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask, &stop, &mut |_| {}).await.unwrap_err();
        stop_task.await.unwrap();
        assert_eq!(err, SpeechError::Stopped);
        assert_eq!(calls.load(Ordering::SeqCst), 2, "must not retry after stop during Retry-After sleep");
        assert!(!work.join("sound.pcm").exists(), "sound.pcm removed on early stop");
        assert!(work.join(PROGRESS_FILE).is_file(), "chunk 1 checkpoint preserved");
        let saved = std::fs::read_to_string(work.join(PROGRESS_FILE)).unwrap();
        assert!(!saved.contains("sk-secret-key"), "API key must never be written to progress.json");
    }

    #[tokio::test(start_paused = true)]
    async fn listen_with_retry_cancels_during_retry_after_sleep_in_paused_time() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::sync::Arc;
        use tokio::sync::Notify;
        use tokio::time::Instant;

        let (tx, stop) = watch::channel(false);
        let calls = Arc::new(AtomicUsize::new(0));
        let counted = calls.clone();
        let rate_limited = Arc::new(Notify::new());
        let notify_rate_limited = rate_limited.clone();
        let stop_task = tokio::spawn(async move {
            rate_limited.notified().await;
            tokio::task::yield_now().await;
            let _ = tx.send(true);
        });
        let stand_in = StandIn::answering(move |_| {
            counted.fetch_add(1, Ordering::SeqCst);
            notify_rate_limited.notify_one();
            Answer { status: 429, headers: vec![("Retry-After".into(), "60".into())], body: "{}".into() }
        });
        let endpoint = at(&stand_in, "openai", "/v1", Some("sk-secret-key"));
        let ask = ask(Cloud::OpenAi, &endpoint, None);
        let started = Instant::now();
        let err = listen_with_retry(&reqwest::Client::new(), &ask, &pcm(1.0), &stop).await.unwrap_err();
        stop_task.await.unwrap();
        assert_eq!(err, SpeechError::Stopped);
        assert!(started.elapsed() < Duration::from_secs(60), "must cancel immediately during Retry-After sleep");
        assert_eq!(calls.load(Ordering::SeqCst), 1, "must not issue another request after stop");
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn changing_service_model_language_or_corrupt_checkpoint_restarts_from_chunk_one() {
        let dir = tempfile::tempdir().unwrap();
        let total = (PIECE_SECONDS + 1) * 32_000;
        let ffmpeg = ffmpeg(dir.path(), total);
        let stand_in = StandIn::start(vec![
            ("/v1/audio/transcriptions", Answer::ok(groq())),
            ("/v2/audio/transcriptions", Answer::ok(groq())),
            ("/openai/v1/audio/transcriptions", Answer::ok(groq())),
        ]);
        let (_tx, stop) = watch::channel(false);

        let write_chunk1 = |work: &Path, endpoint: &Endpoint, cloud: Cloud, model: &str, req_lang: Option<&str>| {
            std::fs::create_dir_all(work).unwrap();
            let ask = Ask { cloud, endpoint, model, language: req_lang };
            let progress = Progress {
                fingerprint: Fingerprint::for_ask(&ask, total),
                done: PIECE_SECONDS * RATE * 2,
                language: "en".into(),
                segments: vec![Segment { start: 0, end: 1_000, text: "stale".into(), words: Vec::new() }],
            };
            std::fs::write(work.join(PROGRESS_FILE), serde_json::to_vec(&progress).unwrap()).unwrap();
        };

        let openai_v1 = at(&stand_in, "openai", "/v1", Some("sk"));
        let openai_v2 = at(&stand_in, "openai", "/v2", Some("sk"));
        let groq_v1 = at(&stand_in, "groq", "/openai/v1", Some("gsk"));

        // 1. Different cloud service (OpenAI -> Groq)
        let work = dir.path().join("diff-service");
        write_chunk1(&work, &openai_v1, Cloud::OpenAi, Cloud::OpenAi.model(), None);
        let before = stand_in.sent().len();
        let ask_groq = ask(Cloud::Groq, &groq_v1, None);
        let heard = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask_groq, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(stand_in.sent().len() - before, 2, "service change restarts from chunk 1");
        assert_ne!(heard.segments[0].text, "stale");

        // 2. Different model
        let work = dir.path().join("diff-model");
        write_chunk1(&work, &openai_v1, Cloud::OpenAi, "old-model", None);
        let before = stand_in.sent().len();
        let ask_model = Ask { model: "new-model", ..ask(Cloud::OpenAi, &openai_v1, None) };
        let heard = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask_model, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(stand_in.sent().len() - before, 2, "model change restarts from chunk 1");
        assert_ne!(heard.segments[0].text, "stale");

        // 3. Different requested language
        let work = dir.path().join("diff-lang");
        write_chunk1(&work, &openai_v1, Cloud::OpenAi, Cloud::OpenAi.model(), None);
        let before = stand_in.sent().len();
        let ask_lang = ask(Cloud::OpenAi, &openai_v1, Some("es"));
        let heard = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask_lang, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(stand_in.sent().len() - before, 2, "requested language change restarts from chunk 1");
        assert_ne!(heard.segments[0].text, "stale");

        // 4. Different endpoint path
        let work = dir.path().join("diff-path");
        write_chunk1(&work, &openai_v1, Cloud::OpenAi, Cloud::OpenAi.model(), None);
        let before = stand_in.sent().len();
        let ask_path = ask(Cloud::OpenAi, &openai_v2, None);
        let heard = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask_path, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(stand_in.sent().len() - before, 2, "endpoint path change restarts from chunk 1");
        assert_ne!(heard.segments[0].text, "stale");

        // 5. Corrupt progress.json falls back cleanly to chunk 0
        let work = dir.path().join("corrupt");
        std::fs::create_dir_all(&work).unwrap();
        std::fs::write(work.join(PROGRESS_FILE), b"{not valid json").unwrap();
        let before = stand_in.sent().len();
        let ask_ok = ask(Cloud::OpenAi, &openai_v1, None);
        let heard = transcribe(&ffmpeg, Path::new("video.mp4"), &work, &ask_ok, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(stand_in.sent().len() - before, 2, "corrupt progress.json restarts cleanly from chunk 1");
        assert_eq!(heard.segments.len(), 2);
    }

    fn assert_transcript_matches(name: &str, actual: Option<Transcript>, expected: &Value) {
        if expected.is_null() {
            assert_eq!(actual, None, "{name}: expected None");
            return;
        }
        let transcript = actual.unwrap_or_else(|| panic!("{name}: expected Some(Transcript), got None"));
        assert_eq!(transcript.language, expected["language"].as_str().unwrap(), "{name}: language");
        let expected_segments = expected["segments"].as_array().unwrap();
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
            }
        }
        let expected_lines: Vec<&str> =
            expected["lines"].as_array().unwrap().iter().map(|v| v.as_str().unwrap()).collect();
        let actual_lines: Vec<String> = transcript.lines().into_iter().map(|l| l.text).collect();
        assert_eq!(actual_lines, expected_lines, "{name}: lines");
    }

    #[test]
    fn shared_cloud_speech_parity_fixture_matches_direct_parsers() {
        let fixture: Value =
            serde_json::from_str(include_str!("../../tests/fixtures/cloud-speech-parity.json")).unwrap();
        for case in fixture["verbose_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let raw = serde_json::to_string(&case["json"]).unwrap();
            assert_transcript_matches(name, from_verbose(&raw), &case["expected"]);
        }
        for case in fixture["gemini_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let length_ms = case["length_ms"].as_u64().unwrap();
            let raw = serde_json::to_string(&case["json"]).unwrap();
            assert_transcript_matches(name, from_gemini(&raw, length_ms), &case["expected"]);
        }
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn shared_cloud_speech_parity_fixture_matches_transcribe_and_listen_paths() {
        let fixture: Value =
            serde_json::from_str(include_str!("../../tests/fixtures/cloud-speech-parity.json")).unwrap();
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);

        for case in fixture["verbose_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let raw = serde_json::to_string(&case["json"]).unwrap();
            let stand_in = StandIn::start(vec![("/openai/v1/audio/transcriptions", Answer::ok(raw))]);
            let endpoint = at(&stand_in, "groq", "/openai/v1", Some("gsk_test"));
            let request = ask(Cloud::Groq, &endpoint, None);
            let listened = listen(&endpoint.client(), &request, &pcm(1.0)).await;
            let ffmpeg_bin = ffmpeg(dir.path(), 32_000);
            let work = dir.path().join(format!("verbose-{name}"));
            let transcribed =
                transcribe(&ffmpeg_bin, Path::new("video.mp4"), &work, &request, &stop, &mut |_| {}).await;
            if case["expected"].is_null() {
                assert_eq!(listened, Err(AiError::NotJson), "{name}: listen expected NotJson");
                assert_eq!(
                    transcribed,
                    Err(SpeechError::Service(AiError::NotJson.message(&named(&request)))),
                    "{name}: transcribe expected NotJson"
                );
            } else {
                assert_transcript_matches(name, Some(listened.unwrap()), &case["expected"]);
                assert_transcript_matches(name, Some(transcribed.unwrap()), &case["expected"]);
            }
        }

        for case in fixture["gemini_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let length_ms = case["length_ms"].as_u64().unwrap();
            let raw = serde_json::to_string(&case["json"]).unwrap();
            let stand_in = StandIn::start(vec![("/v1beta/interactions", Answer::ok(raw))]);
            let endpoint = at(&stand_in, "gemini", "/v1beta/openai", Some("AIza_test"));
            let request = ask(Cloud::Gemini, &endpoint, None);
            let bytes = length_ms * RATE * 2 / 1000;
            let listened = listen(&endpoint.client(), &request, &vec![1u8; bytes as usize]).await;
            let ffmpeg_bin = ffmpeg(dir.path(), bytes);
            let work = dir.path().join(format!("gemini-{name}"));
            let transcribed =
                transcribe(&ffmpeg_bin, Path::new("video.mp4"), &work, &request, &stop, &mut |_| {}).await;
            assert_transcript_matches(name, Some(listened.unwrap()), &case["expected"]);
            assert_transcript_matches(name, Some(transcribed.unwrap()), &case["expected"]);
        }

        for case in fixture["error_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let wire = case["wire"].as_str().unwrap();
            let raw = serde_json::to_string(&case["json"]).unwrap();
            let expected_ai_error = match case["expected_error"].as_str().unwrap() {
                "not_json" => AiError::NotJson,
                "said" => AiError::Said(case["expected_message"].as_str().unwrap().to_string()),
                other => panic!("{name}: unexpected expected_error: {other}"),
            };
            let (stand_in, endpoint, cloud) = match wire {
                "gemini" => {
                    let s = StandIn::start(vec![("/v1beta/interactions", Answer::ok(raw))]);
                    let e = at(&s, "gemini", "/v1beta/openai", Some("AIza_test"));
                    (s, e, Cloud::Gemini)
                }
                "whisper" => {
                    let s = StandIn::start(vec![("/openai/v1/audio/transcriptions", Answer::ok(raw))]);
                    let e = at(&s, "groq", "/openai/v1", Some("gsk_test"));
                    (s, e, Cloud::Groq)
                }
                other => panic!("{name}: unexpected wire: {other}"),
            };
            let request = ask(cloud, &endpoint, None);
            let listened = listen(&endpoint.client(), &request, &pcm(1.0)).await;
            assert_eq!(listened, Err(expected_ai_error.clone()), "{name}: listen error");
            let ffmpeg_bin = ffmpeg(dir.path(), 32_000);
            let work = dir.path().join(format!("error-{name}"));
            let transcribed =
                transcribe(&ffmpeg_bin, Path::new("video.mp4"), &work, &request, &stop, &mut |_| {}).await;
            assert_eq!(
                transcribed,
                Err(SpeechError::Service(expected_ai_error.message(&named(&request)))),
                "{name}: transcribe error"
            );
            drop(stand_in);
        }
    }
}

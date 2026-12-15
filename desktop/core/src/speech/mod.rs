//! Subtitles made on the PC: a saved video's sound is listened to by whisper.cpp with a speech model the person
//! picks (`models`), fetched the first time it is needed, and what was said is saved next to the video as
//! "name.en.srt" (`subtitles`), in the language heard or the one the person picked. Nothing is uploaded: the model is
//! the only thing fetched, once, and the listening is done on the PC (`whisper`).
//!
//! Everything lives in Chaya's data folder under `speech/`: `models/` (the models), `work/ID/` (a video's sound and
//! what whisper.cpp wrote, while it listens), and `settings.json` (the model picked, the language, and whether every
//! download gets subtitles).

pub mod card;
pub mod cloud;
pub mod lines;
pub mod models;
pub mod whisper;

use std::path::{Path, PathBuf};

use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::watch;

use crate::download::error::{DownloadError, DownloadErrorInfo};
use crate::download::http::Progress;
use crate::subtitles;

use self::cloud::{Ask, Cloud};
use self::models::{Model, Models};
use self::whisper::{Device, Heard, Request, Stage, Transcript, Whisper};

/// Why subtitles could not be made.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SpeechError {
    /// whisper.cpp or ffmpeg is not in the engine, or would not start.
    NoProgram,
    ModelFetch(DownloadError),
    /// The model that arrived is not the one Chaya pins.
    WrongSum,
    /// ffmpeg found no sound it could read.
    NoSound,
    /// whisper.cpp stopped with an error.
    CouldNotListen,
    /// whisper.cpp's answer could not be read.
    Unreadable,
    /// Nothing was said, or nothing whisper.cpp could make out.
    NothingHeard,
    CantWrite,
    /// A subtitle file in that language is next to the person's own video, and Chaya did not write it.
    Taken,
    /// The person stopped it.
    Stopped,
    /// The service the sound was sent to could not be reached or refused it, as the window says it.
    Service(String),
}

/// Structured speech error code and parameters serialized across IPC for UI localization.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct SpeechErrorInfo {
    pub code: &'static str,
    #[serde(rename = "downloadError", skip_serializing_if = "Option::is_none")]
    pub download_error: Option<DownloadErrorInfo>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub detail: Option<String>,
}

impl SpeechError {
    /// Structured variant code and parameters for UI localization, independent of English prose.
    pub fn info(&self) -> SpeechErrorInfo {
        let plain = |code| SpeechErrorInfo { code, download_error: None, detail: None };
        match self {
            SpeechError::NoProgram => plain("no_program"),
            SpeechError::ModelFetch(error) => {
                SpeechErrorInfo { code: "model_fetch", download_error: Some(error.info()), detail: None }
            }
            SpeechError::WrongSum => plain("wrong_sum"),
            SpeechError::NoSound => plain("no_sound"),
            SpeechError::CouldNotListen => plain("could_not_listen"),
            SpeechError::Unreadable => plain("unreadable"),
            SpeechError::NothingHeard => plain("nothing_heard"),
            SpeechError::CantWrite => plain("cant_write"),
            SpeechError::Taken => plain("taken"),
            SpeechError::Stopped => plain("stopped"),
            SpeechError::Service(said) => {
                SpeechErrorInfo { code: "service", download_error: None, detail: Some(said.clone()) }
            }
        }
    }

    /// What the window says.
    pub fn message(&self) -> String {
        match self {
            SpeechError::NoProgram => {
                "Chaya couldn't start its speech recognition. Installing Chaya again puts it back.".into()
            }
            SpeechError::ModelFetch(error) => format!("The speech model couldn't be fetched. {}", error.message()),
            SpeechError::WrongSum => {
                "The speech model that arrived isn't the one Chaya expects, so it wasn't kept. Try again.".into()
            }
            SpeechError::NoSound => "This file has no sound Chaya can read.".into(),
            SpeechError::Taken => "There's already a subtitle file in that language next to this video that Chaya \
                                   didn't make, so Chaya left it as it is. Rename or move it, then make subtitles again."
                .into(),
            SpeechError::CouldNotListen | SpeechError::Unreadable => "Speech recognition stopped with an error.".into(),
            SpeechError::NothingHeard => "No speech was heard in this video.".into(),
            SpeechError::CantWrite => "Chaya couldn't write the subtitles next to the video.".into(),
            SpeechError::Stopped => "Stopped.".into(),
            SpeechError::Service(said) => said.clone(),
        }
    }
}

/// What the person chose in Settings › Speech recognition.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Settings {
    /// The model listened with (`models::Model::id`).
    pub model: String,
    /// The language spoken ("en"), or None to have whisper.cpp detect it.
    pub language: Option<String>,
    /// Make subtitles for every video downloaded that came without any.
    pub every_download: bool,
    /// Listen on the graphics card, where there is one (`whisper`'s Vulkan build); the processor only when false.
    #[serde(default = "yes")]
    pub graphics_card: bool,
    /// The service the sound is sent to instead of listening on this PC, when the person chose one (`cloud`).
    #[serde(default)]
    pub service: Option<Cloud>,
    /// The person's own service: where it answers, ending before `/audio/transcriptions`, and its model.
    #[serde(default)]
    pub own_address: Option<String>,
    #[serde(default)]
    pub own_model: Option<String>,
}

fn yes() -> bool {
    true
}

impl Default for Settings {
    fn default() -> Settings {
        Settings {
            model: models::default_model().id.clone(),
            language: None,
            every_download: false,
            graphics_card: true,
            service: None,
            own_address: None,
            own_model: None,
        }
    }
}

impl Settings {
    /// The model picked, or the default when the one named is not offered any more.
    pub fn model(&self) -> &'static Model {
        models::find(&self.model).unwrap_or_else(models::default_model)
    }

    /// The model `service` is asked for: its own, or the one the person named for theirs.
    pub fn service_model(&self, service: Cloud) -> String {
        match service {
            Cloud::Own => self.own_model.as_deref().unwrap_or("").trim().to_string(),
            cloud => cloud.model().to_string(),
        }
    }
}

/// What `transcribe` is doing, as a step of making subtitles.
fn step_of(stage: Stage) -> Step {
    match stage {
        Stage::Sound => Step::Sound,
        Stage::Listening { percent, on } => Step::Listening { percent, on },
    }
}

/// What one video's subtitles are being made from, and how far it has got.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Step {
    /// The model is being fetched: `done` of `total` bytes.
    Model {
        done: u64,
        total: u64,
    },
    Sound,
    Listening {
        percent: u8,
        on: Device,
    },
}

/// The programs that make subtitles: ffmpeg for the sound, whisper.cpp to listen.
#[derive(Clone, Debug)]
pub struct Tools {
    pub ffmpeg: PathBuf,
    pub whisper: Whisper,
}

/// Subtitles made: where they were saved, what was heard (kept in the video's own file, `video`), and where it was
/// heard.
#[derive(Clone, Debug, PartialEq)]
pub struct Made {
    pub path: PathBuf,
    pub transcript: Transcript,
    pub on: Device,
}

/// Chaya's speech folder.
#[derive(Clone, Debug)]
pub struct Speech {
    folder: PathBuf,
    pub models: Models,
}

impl Speech {
    pub fn in_folder(folder: PathBuf) -> Speech {
        let models = Models::in_folder(folder.join("models"));
        Speech { folder, models }
    }

    /// With models fetched from `source` (a local test server).
    pub fn with_source(folder: PathBuf, source: &str) -> Speech {
        let models = Models::from_source(folder.join("models"), source);
        Speech { folder, models }
    }

    pub fn settings(&self) -> Settings {
        std::fs::read(self.folder.join("settings.json"))
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default()
    }

    pub fn save_settings(&self, settings: &Settings) -> std::io::Result<()> {
        std::fs::create_dir_all(&self.folder)?;
        std::fs::write(self.folder.join("settings.json"), serde_json::to_vec_pretty(settings)?)
    }

    /// Makes subtitles for download `id`, the video at `video`, as `settings` say: fetches their model if it is not
    /// here yet, listens in their language (or detects it), on the graphics card if they allow it, and saves what was
    /// heard next to the video as "name.LANGUAGE.srt", replacing a file of that name when `may_write` allows it.
    /// `stop` turning true stops it; what a model fetch had brought is kept for next time. When the person chose a
    /// service (`service`: its endpoint, with the key, from the app), the sound is sent to it instead, and no model is
    /// fetched.
    #[allow(clippy::too_many_arguments)]
    pub async fn make(
        &self,
        id: u64,
        video: &Path,
        settings: &Settings,
        service: Option<&Ask<'_>>,
        tools: &Tools,
        client: &Client,
        stop: &watch::Receiver<bool>,
        may_write: &(dyn Fn(&Path) -> bool + Send + Sync),
        on_step: &mut (dyn FnMut(Step) + Send),
    ) -> Result<Made, SpeechError> {
        let (model, language) = (settings.model(), settings.language.as_deref());
        let work = self.folder.join("work").join(id.to_string());
        let heard = match service {
            Some(ask) => {
                cloud::transcribe(&tools.ffmpeg, video, &work, ask, stop, &mut |stage| on_step(step_of(stage)))
                    .await
                    .map(|transcript| Heard { transcript, on: Device::Service })
            }
            None => {
                let total = model.size;
                let path = self
                    .models
                    .get(client, model, stop, &mut |p: Progress| on_step(Step::Model { done: p.done, total }))
                    .await?;
                let request = Request {
                    folder: &self.folder,
                    model: &path,
                    dtw: &model.dtw,
                    work: &work,
                    language,
                    threads: whisper::threads(),
                    card: settings.graphics_card,
                };
                let staged = &mut |stage| on_step(step_of(stage));
                whisper::transcribe(&tools.ffmpeg, &tools.whisper, video, &request, stop, staged).await
            }
        };
        let _ = tokio::fs::remove_dir_all(&work).await;
        let Heard { transcript, on } = heard?;
        let lines = transcript.lines();
        if lines.is_empty() {
            return Err(SpeechError::NothingHeard);
        }
        let tag = language.or(Some(transcript.language.as_str())).and_then(subtitles::file_language);
        let path = subtitles::file_for(video, tag.as_deref().unwrap_or("und"));
        if !may_write(&path) {
            return Err(SpeechError::Taken);
        }
        tokio::fs::write(&path, subtitles::to_srt(&lines)).await.map_err(|_| SpeechError::CantWrite)?;
        Ok(Made { path, transcript, on })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_start_with_the_default_model_detecting_the_language_for_no_download() {
        let dir = tempfile::tempdir().unwrap();
        let speech = Speech::in_folder(dir.path().join("speech"));
        let settings = speech.settings();
        let default = Settings {
            model: "large-v3-turbo-q5_0".into(),
            language: None,
            every_download: false,
            graphics_card: true,
            service: None,
            own_address: None,
            own_model: None,
        };
        assert_eq!(settings, default);
        // Settings saved before the graphics card could be chosen use it.
        std::fs::create_dir_all(dir.path().join("speech")).unwrap();
        std::fs::write(
            dir.path().join("speech").join("settings.json"),
            r#"{"model": "tiny", "language": null, "everyDownload": true}"#,
        )
        .unwrap();
        assert!(speech.settings().graphics_card);
        let chosen = Settings {
            model: "tiny".into(),
            language: Some("es".into()),
            every_download: true,
            graphics_card: false,
            service: Some(Cloud::Own),
            own_address: Some("http://192.168.1.10:8000/v1".into()),
            own_model: Some(" large-v3 ".into()),
        };
        speech.save_settings(&chosen).unwrap();
        assert_eq!(speech.settings(), chosen);
        assert_eq!(speech.settings().model().name, "Tiny");
        assert_eq!(speech.settings().service_model(Cloud::Own), "large-v3");
        assert_eq!(speech.settings().service_model(Cloud::Gemini), "gemini-transcribe-1");
        let gone = Settings { model: "a model no longer offered".into(), ..chosen };
        assert_eq!(gone.model().id, "large-v3-turbo-q5_0");
    }

    #[test]
    fn every_failure_has_a_sentence_for_the_window() {
        for error in [
            SpeechError::NoProgram,
            SpeechError::ModelFetch(DownloadError::Network),
            SpeechError::WrongSum,
            SpeechError::NoSound,
            SpeechError::CouldNotListen,
            SpeechError::Unreadable,
            SpeechError::NothingHeard,
            SpeechError::CantWrite,
        ] {
            let message = error.message();
            assert!(message.ends_with('.') && message.len() > 20, "{error:?}: {message}");
        }
    }

    /// The JFK sample whisper.cpp ships (public domain), as a video's sound, listened to for real by whisper-cli
    /// (`CHAYA_WHISPER`) with the Tiny model (`CHAYA_WHISPER_MODEL`), the sound made by ffmpeg (`CHAYA_FFMPEG`). CI sets
    /// all three; without them this test says it was skipped.
    #[tokio::test(flavor = "multi_thread")]
    async fn the_jfk_sample_comes_back_as_what_was_said_saved_next_to_it() {
        let env = |name| std::env::var_os(name).map(PathBuf::from).filter(|p| p.is_file());
        let (Some(whisper), Some(model), Some(ffmpeg)) =
            (env("CHAYA_WHISPER"), env("CHAYA_WHISPER_MODEL"), env("CHAYA_FFMPEG"))
        else {
            eprintln!("CHAYA_WHISPER, CHAYA_WHISPER_MODEL or CHAYA_FFMPEG is not set; skipping the JFK sample.");
            return;
        };
        let dir = tempfile::tempdir().unwrap();
        // The model where Chaya keeps it, as if fetched before; nothing is fetched here.
        let speech = Speech::with_source(dir.path().join("speech"), "http://127.0.0.1:9");
        let tiny = models::find("tiny").unwrap();
        let settings = Settings { model: tiny.id.clone(), ..Settings::default() };
        std::fs::create_dir_all(dir.path().join("speech").join("models")).unwrap();
        std::fs::copy(&model, speech.models.path(tiny)).unwrap();
        let downloads = dir.path().join("Downloads");
        std::fs::create_dir_all(&downloads).unwrap();
        let video = downloads.join("Inaugural address.m4a");
        std::fs::copy(concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/jfk.m4a"), &video).unwrap();
        // With CHAYA_WHISPER_VULKAN too (Windows, with a Vulkan driver that runs on the processor), the Vulkan build.
        let vulkan = env("CHAYA_WHISPER_VULKAN");
        let card = vulkan.is_some() && std::env::var_os("CHAYA_EXPECT_CARD").is_some();
        let tools = Tools { ffmpeg, whisper: Whisper { program: whisper, vulkan } };
        let (_tx, stop) = watch::channel(false);
        let mut steps = Vec::new();

        let made = speech
            .make(1, &video, &settings, None, &tools, &Client::new(), &stop, &|_| true, &mut |s| steps.push(s))
            .await
            .unwrap();

        assert_eq!(made.transcript.language, "en");
        assert_eq!(made.on == Device::GraphicsCard, card, "on the graphics card when one was expected");
        assert_eq!(made.path, downloads.join("Inaugural address.en.srt"));
        let srt = std::fs::read_to_string(&made.path).unwrap();
        let lines = subtitles::parse(&srt);
        let heard = lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>().join(" ").to_lowercase();
        assert!(heard.contains("ask not what your country can do for you"), "{srt}");
        assert!(lines.len() >= 2 && lines.iter().all(|l| l.end - l.start <= 5_500), "short lines: {srt}");
        let words: Vec<&str> =
            made.transcript.segments.iter().flat_map(|s| &s.words).map(|w| w.text.as_str()).collect();
        assert!(words.iter().any(|w| w.trim_matches(|c: char| !c.is_alphanumeric()).eq_ignore_ascii_case("country")));
        assert_eq!(steps.first(), Some(&Step::Sound));
        assert!(steps.iter().any(|s| matches!(s, Step::Listening { .. })));
        assert!(!dir.path().join("speech").join("work").join("1").exists(), "its work folder is gone");

        // A file Chaya may not write (the person's own, next to their own video) is left as it is.
        std::fs::write(&made.path, "theirs").unwrap();
        let taken =
            speech.make(1, &video, &settings, None, &tools, &Client::new(), &stop, &|_| false, &mut |_| {}).await;
        assert_eq!(taken.err(), Some(SpeechError::Taken));
        assert_eq!(std::fs::read_to_string(&made.path).unwrap(), "theirs");
    }

    /// A service chosen is sent the sound in place of whisper.cpp: no model is fetched (the models' server here is
    /// nowhere), and its words are saved next to the video in the language it heard.
    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn a_service_chosen_is_sent_the_sound_and_its_words_are_saved_with_no_model_fetched() {
        use crate::ai::stand_in::{Answer, StandIn};
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let ffmpeg = dir.path().join("ffmpeg");
        std::fs::write(&ffmpeg, "#!/bin/sh\nfor a; do out=\"$a\"; done\nhead -c 64000 /dev/zero > \"$out\"\n").unwrap();
        std::fs::set_permissions(&ffmpeg, std::fs::Permissions::from_mode(0o755)).unwrap();
        let answer = serde_json::json!({"language": "spanish", "text": "Hola a todos.",
            "segments": [{"start": 0.2, "end": 1.6, "text": " Hola a todos."}]});
        let stand_in = StandIn::start(vec![("/v1/audio/transcriptions", Answer::ok(answer.to_string()))]);
        let endpoint = cloud::endpoint(Cloud::Own, Some(&stand_in.url("/v1")), None).unwrap();
        let ask = Ask { cloud: Cloud::Own, endpoint: &endpoint, model: "large-v3", language: None };
        let speech = Speech::with_source(dir.path().join("speech"), "http://127.0.0.1:9");
        let tools = Tools { ffmpeg, whisper: Whisper { program: dir.path().join("no whisper"), vulkan: None } };
        let video = dir.path().join("Clip.mp4");
        std::fs::write(&video, b"video").unwrap();
        let (_tx, stop) = watch::channel(false);
        let mut steps = Vec::new();
        let settings = Settings { service: Some(Cloud::Own), ..Settings::default() };
        let made = speech
            .make(1, &video, &settings, Some(&ask), &tools, &Client::new(), &stop, &|_| true, &mut |s| steps.push(s))
            .await
            .unwrap();
        assert_eq!(made.on, Device::Service);
        assert_eq!(made.path, dir.path().join("Clip.es.srt"));
        assert!(std::fs::read_to_string(&made.path).unwrap().contains("Hola a todos."));
        assert!(!steps.iter().any(|s| matches!(s, Step::Model { .. })), "no model fetched: {steps:?}");
        assert!(!dir.path().join("speech").join("work").join("1").exists(), "its work folder is gone");
    }

    #[test]
    fn every_speech_error_serializes_structured_info_and_parameters() {
        let model_fetch = serde_json::to_value(SpeechError::ModelFetch(DownloadError::Http(503)).info()).unwrap();
        assert_eq!(
            model_fetch,
            serde_json::json!({
                "code": "model_fetch",
                "downloadError": { "code": "http_server", "status": 503 }
            })
        );

        let service = serde_json::to_value(SpeechError::Service("Groq refused the key.".into()).info()).unwrap();
        assert_eq!(service, serde_json::json!({"code": "service", "detail": "Groq refused the key."}));

        let plain_cases = [
            (SpeechError::NoProgram, "no_program"),
            (SpeechError::WrongSum, "wrong_sum"),
            (SpeechError::NoSound, "no_sound"),
            (SpeechError::CouldNotListen, "could_not_listen"),
            (SpeechError::Unreadable, "unreadable"),
            (SpeechError::NothingHeard, "nothing_heard"),
            (SpeechError::CantWrite, "cant_write"),
            (SpeechError::Taken, "taken"),
            (SpeechError::Stopped, "stopped"),
        ];
        for (error, expected_code) in plain_cases {
            let json = serde_json::to_value(error.info()).unwrap();
            assert_eq!(json, serde_json::json!({"code": expected_code}));
        }
    }
}

//! Subtitles made on the PC: a saved video's sound is listened to by whisper.cpp or transcribe.cpp with a speech model
//! the person picks (`models`), fetched the first time it is needed, and what was said is saved next to the video as
//! "name.en.srt" (`subtitles`), in the language heard or the one the person picked. Nothing is uploaded: the model is
//! the only thing fetched, once, and the listening is done on the PC (`whisper`).
//!
//! Everything lives in Chaya's data folder under `speech/`: `models/` (the models), `work/ID/` (a video's sound and
//! what whisper.cpp wrote, while it listens), and `settings.json` (the model picked, the language, and whether every
//! download gets subtitles).

pub mod card;
pub mod cloud;
pub mod language;
pub mod lines;
pub mod models;
pub mod whisper;

use std::path::{Path, PathBuf};

use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::watch;

use crate::download::error::DownloadError;
use crate::download::http::Progress;
use crate::subtitles;

use self::cloud::{Ask, Cloud};
use self::models::{Engine, Model, Models};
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

impl SpeechError {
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
        models::offered().find(|m| m.id == self.model).unwrap_or_else(models::default_model)
    }

    /// The model that listens: the one picked, or the default, which hears any language, when the language chosen is
    /// one the picked model does not know.
    pub fn listening_model(&self) -> &'static Model {
        Some(self.model()).filter(|m| m.knows(self.language.as_deref())).unwrap_or_else(models::default_model)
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

/// The programs that make subtitles: ffmpeg for the sound, whisper.cpp to listen, and chaya-listen for Cohere
/// Transcribe, where the engine has it.
#[derive(Clone, Debug)]
pub struct Tools {
    pub ffmpeg: PathBuf,
    pub whisper: Whisper,
    pub cohere: Option<Whisper>,
}

impl Tools {
    /// The program `engine`'s models run in.
    pub fn listener(&self, engine: Engine) -> Option<&Whisper> {
        match engine {
            Engine::Whisper => Some(&self.whisper),
            Engine::Cohere => self.cohere.as_ref(),
        }
    }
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

    /// Removes any saved work folder (`work/{id}`) for download `id`.
    pub fn forget(&self, id: u64) {
        let _ = std::fs::remove_dir_all(self.folder.join("work").join(id.to_string()));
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
        let model = settings.listening_model();
        self.make_with(model, id, video, settings, service, tools, client, stop, may_write, on_step).await
    }

    /// [`Speech::make`], with `model` listening.
    #[allow(clippy::too_many_arguments)]
    async fn make_with(
        &self,
        model: &Model,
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
        let language = settings.language.as_deref();
        let work = self.folder.join("work").join(id.to_string());
        let heard = match service {
            Some(ask) => {
                cloud::transcribe(&tools.ffmpeg, video, &work, ask, stop, &mut |stage| on_step(step_of(stage)))
                    .await
                    .map(|transcript| Heard { transcript, on: Device::Service })
            }
            None => {
                let listener = tools.listener(model.engine).ok_or(SpeechError::NoProgram)?;
                let total = model.size;
                let path = self
                    .models
                    .get(client, model, stop, &mut |p: Progress| on_step(Step::Model { done: p.done, total }))
                    .await?;
                let request = Request {
                    folder: &self.folder,
                    model: &path,
                    dtw: (model.engine == Engine::Whisper).then_some(model.dtw.as_str()),
                    work: &work,
                    language,
                    threads: whisper::threads(),
                    card: settings.graphics_card,
                };
                let staged = &mut |stage| on_step(step_of(stage));
                whisper::transcribe(&tools.ffmpeg, listener, video, &request, stop, staged).await
            }
        };
        let keep_work = service.is_some()
            && matches!(heard, Err(SpeechError::Stopped | SpeechError::Service(_)))
            && tokio::fs::try_exists(work.join(cloud::PROGRESS_FILE)).await.unwrap_or(false);
        if !keep_work {
            let _ = tokio::fs::remove_dir_all(&work).await;
        }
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
            model: "cohere-transcribe-2.0".into(),
            language: Some("es".into()),
            every_download: true,
            graphics_card: false,
            service: Some(Cloud::Own),
            own_address: Some("http://192.168.1.10:8000/v1".into()),
            own_model: Some(" large-v3 ".into()),
        };
        speech.save_settings(&chosen).unwrap();
        assert_eq!(speech.settings(), chosen);
        assert_eq!(speech.settings().model().name, "Cohere Transcribe");
        assert_eq!(speech.settings().service_model(Cloud::Own), "large-v3");
        assert_eq!(speech.settings().service_model(Cloud::Gemini), "gemini-transcribe-1");
        for gone in ["a model no longer offered", "tiny", "large-v3"] {
            let gone = Settings { model: gone.into(), ..chosen.clone() };
            assert_eq!(gone.model().id, "large-v3-turbo-q5_0");
        }
    }

    #[test]
    fn a_language_the_picked_model_does_not_know_is_heard_by_the_one_that_hears_any() {
        let settings = |language: Option<&str>| Settings {
            model: "cohere-transcribe-2.0".into(),
            language: language.map(Into::into),
            ..Settings::default()
        };
        assert_eq!(settings(None).listening_model().name, "Cohere Transcribe");
        assert_eq!(settings(Some("ja")).listening_model().name, "Cohere Transcribe");
        assert_eq!(settings(Some("ru")).listening_model().name, "Large v3 Turbo");
        assert_eq!(settings(Some("ru")).model().name, "Cohere Transcribe", "what was picked stays picked");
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
    /// all three; without them this test says it was skipped. Tiny is no longer offered, but runs as the offered
    /// Whisper does and is small enough for CI to fetch.
    #[tokio::test(flavor = "multi_thread")]
    async fn the_jfk_sample_comes_back_from_whisper_as_what_was_said_saved_next_to_it() {
        let test = "the_jfk_sample_comes_back_from_whisper_as_what_was_said_saved_next_to_it";
        let program = crate::test_tools::whisper(test);
        let model = crate::test_tools::whisper_model(test);
        let ffmpeg = crate::test_tools::ffmpeg(test);
        // With CHAYA_WHISPER_VULKAN too (Windows, with a Vulkan driver that runs on the processor), the Vulkan build.
        let vulkan = crate::test_tools::whisper_vulkan();
        let (Some(program), Some(model), Some(ffmpeg)) = (program, model, ffmpeg) else {
            return;
        };
        let whisper = Whisper { program, vulkan: vulkan.program };
        let tools = Tools { ffmpeg, whisper, cohere: None };
        the_jfk_sample_is_heard(models::find("tiny").unwrap(), &model, &tools, vulkan.expect_card).await;
    }

    /// The same, by chaya-listen (`CHAYA_LISTEN`, and `CHAYA_LISTEN_VULKAN`) with Cohere Transcribe Nano
    /// (`CHAYA_LISTEN_MODEL`), which does not say which language it heard: that it is English comes from the words.
    #[tokio::test(flavor = "multi_thread")]
    async fn the_jfk_sample_comes_back_from_cohere_as_what_was_said_saved_next_to_it() {
        let test = "the_jfk_sample_comes_back_from_cohere_as_what_was_said_saved_next_to_it";
        let program = crate::test_tools::listen(test);
        let model = crate::test_tools::listen_model(test);
        let ffmpeg = crate::test_tools::ffmpeg(test);
        let vulkan = crate::test_tools::listen_vulkan();
        let (Some(program), Some(model), Some(ffmpeg)) = (program, model, ffmpeg) else {
            return;
        };
        let whisper = Whisper { program: PathBuf::from("no whisper"), vulkan: None };
        let tools = Tools { ffmpeg, whisper, cohere: Some(Whisper { program, vulkan: vulkan.program }) };
        let nano = models::find("cohere-transcribe-2.0-nano").unwrap();
        the_jfk_sample_is_heard(nano, &model, &tools, vulkan.expect_card).await;
    }

    async fn the_jfk_sample_is_heard(model: &Model, file: &Path, tools: &Tools, card: bool) {
        let dir = tempfile::tempdir().unwrap();
        // The model where Chaya keeps it, as if fetched before; nothing is fetched here.
        let speech = Speech::with_source(dir.path().join("speech"), "http://127.0.0.1:9");
        let settings = Settings::default();
        std::fs::create_dir_all(dir.path().join("speech").join("models")).unwrap();
        std::fs::copy(file, speech.models.path(model)).unwrap();
        let downloads = dir.path().join("Downloads");
        std::fs::create_dir_all(&downloads).unwrap();
        let video = downloads.join("Inaugural address.m4a");
        std::fs::copy(concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/jfk.m4a"), &video).unwrap();
        let (_tx, stop) = watch::channel(false);
        let mut steps = Vec::new();

        let made = speech
            .make_with(model, 1, &video, &settings, None, tools, &Client::new(), &stop, &|_| true, &mut |s| {
                steps.push(s)
            })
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
        let taken = speech
            .make_with(model, 1, &video, &settings, None, tools, &Client::new(), &stop, &|_| false, &mut |_| {})
            .await;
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
        let tools =
            Tools { ffmpeg, whisper: Whisper { program: dir.path().join("no whisper"), vulkan: None }, cohere: None };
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

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn cloud_speech_resumes_from_checkpoint_and_cleans_up_on_completion_no_sound_or_forget() {
        use crate::ai::stand_in::{Answer, StandIn};
        use std::os::unix::fs::PermissionsExt;
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::sync::Arc;

        let dir = tempfile::tempdir().unwrap();
        let total = (cloud::PIECE_SECONDS + 1) * 32_000;
        let ffmpeg = dir.path().join("ffmpeg");
        std::fs::write(
            &ffmpeg,
            format!("#!/bin/sh\nfor a; do out=\"$a\"; done\nhead -c {total} /dev/zero > \"$out\"\n"),
        )
        .unwrap();
        std::fs::set_permissions(&ffmpeg, std::fs::Permissions::from_mode(0o755)).unwrap();

        let chunk1 = serde_json::json!({
            "language": "english",
            "text": "First piece.",
            "segments": [{"start": 0.0, "end": 2.0, "text": "First piece."}]
        })
        .to_string();
        let chunk2 = serde_json::json!({
            "language": "english",
            "text": "Second piece.",
            "segments": [{"start": 0.0, "end": 1.0, "text": "Second piece."}]
        })
        .to_string();

        // First call succeeds on chunk 1, fails with 500 on chunk 2; next call succeeds on chunk 2.
        let calls = Arc::new(AtomicUsize::new(0));
        let counted = calls.clone();
        let c1 = chunk1.clone();
        let c2 = chunk2.clone();
        let stand_in = StandIn::answering(move |_| match counted.fetch_add(1, Ordering::SeqCst) {
            0 => Answer::ok(c1.clone()),
            1 => Answer::status(500, r#"{"error": {"message": "temporary outage"}}"#),
            _ => Answer::ok(c2.clone()),
        });
        let endpoint = cloud::endpoint(Cloud::Own, Some(&stand_in.url("/v1")), Some("sk-own-secret".into())).unwrap();
        let ask = Ask { cloud: Cloud::Own, endpoint: &endpoint, model: "large-v3", language: None };
        let speech = Speech::with_source(dir.path().join("speech"), "http://127.0.0.1:9");
        let whisper = Whisper { program: dir.path().join("no"), vulkan: None };
        let tools = Tools { ffmpeg: ffmpeg.clone(), whisper, cohere: None };
        let video = dir.path().join("Long.mp4");
        std::fs::write(&video, b"video").unwrap();
        let (_tx, stop) = watch::channel(false);
        let settings = Settings { service: Some(Cloud::Own), ..Settings::default() };

        // Run 1: fails on chunk 2 -> progress.json kept, sound.pcm removed.
        let first =
            speech.make(7, &video, &settings, Some(&ask), &tools, &Client::new(), &stop, &|_| true, &mut |_| {}).await;
        assert!(matches!(first, Err(SpeechError::Service(_))));
        let work = dir.path().join("speech").join("work").join("7");
        assert!(work.join(cloud::PROGRESS_FILE).is_file(), "checkpoint preserved after service error");
        assert!(!work.join("sound.pcm").exists(), "sound.pcm removed after service error");
        let saved = std::fs::read_to_string(work.join(cloud::PROGRESS_FILE)).unwrap();
        assert!(!saved.contains("sk-own-secret"), "checkpoint must not contain API key");
        assert_eq!(stand_in.sent().len(), 2, "chunk 1 + failed chunk 2");

        // Run 2: resumes directly at chunk 2 without re-uploading chunk 1, then deletes work folder.
        let mut steps = Vec::new();
        let made = speech
            .make(7, &video, &settings, Some(&ask), &tools, &Client::new(), &stop, &|_| true, &mut |s| steps.push(s))
            .await
            .unwrap();
        assert_eq!(stand_in.sent().len(), 3, "only chunk 2 uploaded on resume");
        assert!(
            stand_in.sent()[2].body.contains("name=\"language\"\r\n\r\nen\r\n"),
            "detected language from chunk 1 carried into resumed chunk 2"
        );
        let expected_resumed = (cloud::PIECE_SECONDS * 100 / (cloud::PIECE_SECONDS + 1)) as u8;
        assert!(
            steps.contains(&Step::Listening { percent: expected_resumed, on: Device::Service }),
            "emits initial resumed percentage: {steps:?}"
        );
        assert_eq!(made.transcript.segments.len(), 2);
        assert_eq!(made.transcript.segments[0].text, "First piece.");
        assert_eq!(made.transcript.segments[1].text, "Second piece.");
        assert_eq!(made.transcript.segments[1].start, cloud::PIECE_SECONDS * 1000);
        assert!(!work.exists(), "work folder deleted on completion");

        // Non-recoverable error (NoSound) deletes work folder even if a stale checkpoint existed.
        let bad_ffmpeg = dir.path().join("bad-ffmpeg");
        std::fs::write(&bad_ffmpeg, "#!/bin/sh\nexit 1\n").unwrap();
        std::fs::set_permissions(&bad_ffmpeg, std::fs::Permissions::from_mode(0o755)).unwrap();
        let bad_tools = Tools { ffmpeg: bad_ffmpeg, ..tools.clone() };
        std::fs::create_dir_all(&work).unwrap();
        std::fs::write(work.join(cloud::PROGRESS_FILE), b"{}").unwrap();
        let err = speech
            .make(7, &video, &settings, Some(&ask), &bad_tools, &Client::new(), &stop, &|_| true, &mut |_| {})
            .await
            .unwrap_err();
        assert_eq!(err, SpeechError::NoSound);
        assert!(!work.exists(), "work folder deleted on NoSound");

        // Speech::forget(id) removes any leftover work folder.
        std::fs::create_dir_all(&work).unwrap();
        std::fs::write(work.join(cloud::PROGRESS_FILE), b"{}").unwrap();
        speech.forget(7);
        assert!(!work.exists(), "Speech::forget removes work folder");
    }
}

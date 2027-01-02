//! Subtitles made on the PC, for the window (`chaya-core`'s `speech`): *Make subtitles* on a saved video, or every
//! video downloaded when the person turns that on. Or, when the person chose one in Settings › Speech recognition, by
//! a service sent the sound (`cloud`): Groq, OpenAI or Gemini with the AI model's key for it, or their own service,
//! whose key is kept in Credential Manager beside the AI model's (`cloud::OWN_KEY`). One video at a time, the rest waiting their turn; the window hears
//! how each goes as `speech` events, and finds the subtitles next to the video when they are made.

use std::path::Path;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use chaya_core::ai::Endpoint;
use chaya_core::download::join::Joiner;
use chaya_core::download::manager::{Kind, Manager as DownloadManager, State as TaskState, Task};
use chaya_core::jobs::{EnqueueResult, QueuedJobs, RunToken, StopOutcome};
use chaya_core::reqwest::Client;
use chaya_core::speech::cloud::{self, Ask, Cloud};
use chaya_core::speech::models::{self, Model};
use chaya_core::speech::whisper::{Device, Whisper};
use chaya_core::speech::{Made, Settings, Speech, SpeechError, Step, Tools};
use chaya_core::subtitles;
use chaya_core::video::{VideoData, Videos};
use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};
use tokio::sync::{watch, Notify};

use crate::{lock, Downloads};

/// How often a model's fetch tells the window how far it has got.
const PROGRESS_EVERY: Duration = Duration::from_millis(250);

pub struct Speaking {
    speech: Speech,
    /// ffmpeg and whisper.cpp, when the engine carries both; without them, subtitles are not offered.
    tools: Option<Tools>,
    client: Client,
    jobs: Mutex<QueuedJobs<SpeechJob, watch::Sender<bool>, JobView>>,
    wake: Notify,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
struct SpeechJob {
    pipeline_token: Option<RunToken>,
}

/// How making a video's subtitles is going, as the window shows it.
#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct JobView {
    pub id: u64,
    /// "waiting", "model" (fetching it), "sound", "listening", "done" or "failed".
    pub state: &'static str,
    /// For "model": bytes of the model fetched, of `total`.
    pub done: u64,
    pub total: u64,
    /// For "listening": how far.
    pub percent: u8,
    /// For "failed": why, in words.
    pub message: Option<String>,
    /// For "listening" and "done": where whisper.cpp listened, the graphics card or the processor (and whether that
    /// was after the card failed).
    pub on: Device,
    /// For "done": the language of the subtitles made ("en"), the model that heard it ("Large v3 Turbo"), and how many
    /// seconds listening took (with the sound, not the model's fetch), for the person to compare.
    pub language: Option<String>,
    pub model: Option<String>,
    pub seconds: Option<u64>,
}

/// Event and pipeline-callback seam decoupling `Speaking` queue transitions from `tauri::AppHandle`.
pub(crate) trait SpeechSink {
    fn emit_speech(&self, view: JobView);
    fn on_speech_finished(&self, id: u64, token: Option<RunToken>, state: &str, message: Option<String>);
}

impl SpeechSink for AppHandle {
    fn emit_speech(&self, view: JobView) {
        let _ = self.emit("speech", view);
    }

    fn on_speech_finished(&self, id: u64, token: Option<RunToken>, state: &str, message: Option<String>) {
        self.state::<crate::pipeline::Pipeline>().on_speech_finished(self, id, token, state, message);
    }
}

impl Speaking {
    /// Chaya's speech folder, with the ffmpeg, whisper.cpp and chaya-listen of `engine_dir`.
    pub fn new(folder: std::path::PathBuf, engine_dir: &Path, client: Client) -> Speaking {
        let tools = match (Joiner::find(engine_dir), Whisper::find(engine_dir)) {
            (Some(joiner), Some(whisper)) => {
                Some(Tools { ffmpeg: joiner.ffmpeg, whisper, cohere: Whisper::find_cohere(engine_dir) })
            }
            _ => None,
        };
        Speaking { speech: Speech::in_folder(folder), tools, client, jobs: Mutex::default(), wake: Notify::new() }
    }

    /// Stops any active or queued speech job for download `id` and removes its saved speech work folder.
    pub fn forget(&self, id: u64) {
        if let StopOutcome::StoppedRunning { stop, .. } = lock(&self.jobs).stop_and_forget(id) {
            let _ = stop.send(true);
        }
        self.speech.forget(id);
    }

    /// Asks for download `id`'s subtitles to be made, after any already asked for, optionally associated with a
    /// `Pipeline` stage token.
    pub(crate) fn ask_for(&self, app: &AppHandle, id: u64, pipeline_token: Option<RunToken>) {
        self.ask_for_with(app, id, pipeline_token);
    }

    pub(crate) fn ask_for_with(&self, sink: &impl SpeechSink, id: u64, pipeline_token: Option<RunToken>) {
        if self.tools.is_none() {
            return;
        }
        let waiting_view = JobView { id, state: "waiting", ..JobView::default() };
        let wanted = SpeechJob { pipeline_token };
        let enqueued = {
            let mut jobs = lock(&self.jobs);
            matches!(
                jobs.enqueue_or_update(id, wanted, waiting_view.clone(), |active| {
                    if pipeline_token.is_some() {
                        active.pipeline_token = pipeline_token;
                    }
                }),
                EnqueueResult::Enqueued(_)
            )
        };
        if enqueued {
            sink.emit_speech(waiting_view);
            self.wake.notify_one();
        }
    }

    /// Stops making download `id`'s subtitles, or takes it out of the queue. Returns the stopped job's pipeline
    /// stage token, if any.
    pub(crate) fn stop_for(&self, app: &AppHandle, id: u64) -> Option<RunToken> {
        self.stop_for_with(app, id)
    }

    pub(crate) fn stop_for_with(&self, sink: &impl SpeechSink, id: u64) -> Option<RunToken> {
        let outcome = lock(&self.jobs).stop(id);
        match outcome {
            StopOutcome::StoppedRunning { payload, stop, .. } => {
                let _ = stop.send(true);
                sink.emit_speech(JobView { id, state: "stopped", ..JobView::default() });
                payload.pipeline_token
            }
            StopOutcome::RemovedQueued { payload, .. } => {
                sink.emit_speech(JobView { id, state: "stopped", ..JobView::default() });
                payload.pipeline_token
            }
            StopOutcome::ClearedView => {
                sink.emit_speech(JobView { id, state: "stopped", ..JobView::default() });
                None
            }
            StopOutcome::Idle => None,
        }
    }

    /// Asks for download `id`'s subtitles to be made, after any already asked for.
    fn ask(&self, app: &AppHandle, id: u64) {
        self.ask_for(app, id, None);
    }

    /// A video downloaded and its site subtitles have settled: its subtitles are made when the person asked for every
    /// download's, and it came without any. A video of the person's own is not a download: its subtitles are made when
    /// they ask, so a folder of videos dropped on the window does not keep the PC busy for hours.
    pub fn downloaded(&self, app: &AppHandle, task: &Task) {
        self.downloaded_with(app, task);
    }

    fn downloaded_with(&self, sink: &impl SpeechSink, task: &Task) {
        let wanted = task.kind == Kind::Video
            && !task.is_own()
            && task.state == TaskState::Completed
            && self.speech.settings().every_download
            && subtitles::files_for(&task.path).is_empty();
        if wanted {
            self.ask_for_with(sink, task.id, None);
        }
    }

    fn show_if_current(&self, sink: &impl SpeechSink, token: RunToken, view: JobView) {
        if lock(&self.jobs).update_view(view.id, token, view.clone()) {
            sink.emit_speech(view);
        }
    }

    fn finish_job_with(&self, sink: &impl SpeechSink, id: u64, token: RunToken, result: Result<JobView, SpeechError>) {
        match result {
            Ok(done) => {
                let done_view = JobView { id, state: "done", ..done };
                let finished = lock(&self.jobs).finish(id, token, Some(done_view.clone()));
                if let Some(finished) = finished {
                    sink.emit_speech(done_view);
                    sink.on_speech_finished(id, finished.pipeline_token, "done", None);
                }
            }
            Err(SpeechError::Stopped) => {
                let finished = lock(&self.jobs).finish(id, token, None);
                if let Some(finished) = finished {
                    sink.emit_speech(JobView { id, state: "stopped", ..JobView::default() });
                    sink.on_speech_finished(id, finished.pipeline_token, "stopped", None);
                }
            }
            Err(error) => {
                let message = error.message();
                let failed_view = JobView { id, state: "failed", message: Some(message.clone()), ..JobView::default() };
                let finished = lock(&self.jobs).finish(id, token, Some(failed_view.clone()));
                if let Some(finished) = finished {
                    sink.emit_speech(failed_view);
                    sink.on_speech_finished(id, finished.pipeline_token, "failed", Some(message));
                }
            }
        }
    }

    /// Makes the subtitles asked for, one video at a time, for as long as the app runs.
    pub async fn work(app: AppHandle) {
        loop {
            let speaking = app.state::<Speaking>();
            let next = lock(&speaking.jobs).start_next(|| watch::channel(false));
            let Some((queued, stop)) = next else {
                speaking.wake.notified().await;
                continue;
            };
            let id = queued.id;
            let token = queued.token;
            let result = speaking.make(&app, id, token, &stop).await;
            speaking.finish_job_with(&app, id, token, result);
        }
    }

    /// Makes download `id`'s subtitles; the language they are in, where they were heard, and how long that took.
    async fn make(
        &self,
        app: &AppHandle,
        id: u64,
        token: RunToken,
        stop: &watch::Receiver<bool>,
    ) -> Result<JobView, SpeechError> {
        let tools = self.tools.as_ref().ok_or(SpeechError::NoProgram)?;
        let task = app.state::<Downloads>().manager.get(id).filter(|t| t.state == TaskState::Completed);
        let task = task.ok_or(SpeechError::NoSound)?;
        let settings = self.speech.settings();
        let model = settings.listening_model();
        // A service chosen that can still listen (its key not forgotten since), reached with its key; or why not, in
        // words, before any sound is read. One that can't is not offered, and this PC listens, as Settings shows.
        let service = settings.service.filter(|&cloud| ready(cloud, &settings));
        let reached = service.map(|cloud| reach(cloud, &settings).map(|endpoint| (cloud, endpoint)));
        let reached = reached.transpose()?;
        let service_model = service.map(|cloud| settings.service_model(cloud)).unwrap_or_default();
        let ask = reached.as_ref().map(|(cloud, endpoint)| Ask {
            cloud: *cloud,
            endpoint,
            model: &service_model,
            language: settings.language.as_deref(),
        });
        let heard_by = ask.as_ref().map(|ask| format!("{} ({})", cloud::named(ask), ask.model));
        let mut told = Instant::now() - PROGRESS_EVERY;
        let mut began = None;
        // Next to the person's own video, a subtitle file they made is never written over.
        let videos = app.state::<Videos>();
        let own = task.is_own();
        let may_write = |path: &Path| videos.may_write(id, path, own);
        let made = self
            .speech
            .make(id, &task.path, &settings, ask.as_ref(), tools, &self.client, stop, &may_write, &mut |step| {
                if !matches!(step, Step::Model { .. }) {
                    began.get_or_insert_with(Instant::now);
                }
                let view = match step {
                    Step::Model { done, total } => {
                        if told.elapsed() < PROGRESS_EVERY && done < total {
                            return;
                        }
                        told = Instant::now();
                        JobView { id, state: "model", done, total, ..JobView::default() }
                    }
                    Step::Sound => JobView { id, state: "sound", ..JobView::default() },
                    Step::Listening { percent, on } => {
                        // A service is named while it listens: "Making subtitles with Gemini (gemini-transcribe-1)"
                        let model = heard_by.clone();
                        JobView { id, state: "listening", percent, on, model, ..JobView::default() }
                    }
                };
                self.show_if_current(app, token, view);
            })
            .await?;
        let heard_with = if ask.is_some() { service_model.clone() } else { model.id.clone() };
        let (language, on) =
            self.persist_made(&app.state::<Downloads>().manager, videos.inner(), &task, token, made, &heard_with)?;
        let seconds = began.map(|began| began.elapsed().as_secs());
        let model = heard_by.or_else(|| Some(model.name.clone()));
        Ok(JobView { id, language, model, on, seconds, ..JobView::default() })
    }

    /// Persists transcription metadata for `task` only if `(task.id, token)` is still the current speech job and
    /// `task` is still a completed entry in `downloads` at the same path (guarding against removal or ID reuse).
    fn persist_made(
        &self,
        downloads: &DownloadManager,
        videos: &Videos,
        task: &Task,
        token: RunToken,
        made: Made,
        heard_with: &str,
    ) -> Result<(Option<String>, Device), SpeechError> {
        if !lock(&self.jobs).is_current(task.id, token) {
            return Err(SpeechError::Stopped);
        }
        let still_present =
            downloads.get(task.id).is_some_and(|t| t.state == TaskState::Completed && t.path == task.path);
        if !still_present {
            return Err(SpeechError::Stopped);
        }
        let language = made.path.file_stem().and_then(|s| s.to_str()).and_then(|s| s.rsplit_once('.')).map(|(_, l)| l);
        let language = language.map(str::to_string);
        let _ = videos.wrote(task.id, &made.path);
        let _ = videos.heard(task.id, made.transcript, heard_with, made.on);
        Ok((language, made.on))
    }

    #[cfg(test)]
    pub(crate) fn for_test(dir: &Path, has_tools: bool) -> Speaking {
        let tools = has_tools.then(|| Tools {
            ffmpeg: std::path::PathBuf::from("ffmpeg"),
            whisper: Whisper { program: std::path::PathBuf::from("whisper-cli"), vulkan: None },
            cohere: None,
        });
        Speaking {
            speech: Speech::in_folder(dir.join("speech")),
            tools,
            client: Client::new(),
            jobs: Mutex::default(),
            wake: Notify::new(),
        }
    }

    #[cfg(test)]
    pub(crate) fn start_next_for_test(&self) -> Option<(u64, RunToken, watch::Receiver<bool>)> {
        lock(&self.jobs).start_next(|| watch::channel(false)).map(|(queued, rx)| (queued.id, queued.token, rx))
    }

    #[cfg(test)]
    pub(crate) fn has_view_for_test(&self, id: u64) -> bool {
        lock(&self.jobs).view(id).is_some()
    }
}

/// Where `cloud` is reached, with its key from Credential Manager: the AI model's key for Groq, OpenAI or Gemini, or
/// the person's own service's; or why not, in words.
fn reach(cloud: Cloud, settings: &Settings) -> Result<Endpoint, SpeechError> {
    let own = settings.own_address.as_deref().filter(|a| !a.trim().is_empty());
    if cloud == Cloud::Own && (own.is_none() || settings.service_model(cloud).is_empty()) {
        let words = "Give your subtitle service's address and model in Settings › Speech recognition first.";
        return Err(SpeechError::Service(words.into()));
    }
    let named = match cloud {
        Cloud::Own => own
            .and_then(|a| chaya_core::reqwest::Url::parse(a.trim()).ok())
            .and_then(|u| u.host_str().map(str::to_string)),
        _ => None,
    };
    let named = named.unwrap_or_else(|| cloud.label().to_string());
    cloud::endpoint(cloud, own.map(str::trim), crate::ai::key_of(cloud.key_name()))
        .map_err(|error| SpeechError::Service(error.message(&named)))
}

/// A service Settings › Speech recognition can send the sound to: whether it can be chosen (a key saved for it, or,
/// for the person's own, an address and a model), what it is asked for and what it costs.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudView {
    id: Cloud,
    name: &'static str,
    model: String,
    price: &'static str,
    ready: bool,
}

/// A speech model as Settings › Speech recognition lists it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelView {
    id: String,
    name: String,
    size: u64,
    note: String,
    default: bool,
    /// The languages it knows, or none for a model that hears any.
    languages: Vec<String>,
    /// No longer offered: shown to be deleted, not picked.
    retired: bool,
    /// Here, whole; or how much of it a fetch stopped part-way left here.
    fetched: bool,
    arrived: u64,
}

/// Settings › Speech recognition: whether subtitles can be made here at all, and on a graphics card (the Vulkan build,
/// with Windows' Vulkan), what the person chose, the models and the room they take on this PC, and how each video
/// asked for is getting on.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpeechStatus {
    available: bool,
    card: bool,
    used: u64,
    settings: Settings,
    models: Vec<ModelView>,
    jobs: Vec<JobView>,
    clouds: Vec<CloudView>,
    /// Whether a key is kept for the person's own service.
    own_key: bool,
}

#[tauri::command]
pub fn speech_status(speaking: State<'_, Speaking>) -> SpeechStatus {
    let settings = speaking.speech.settings();
    // The one saved, or the default where it is no longer offered, so the window shows which is in use.
    let settings = Settings { model: settings.model().id.clone(), ..settings };
    let models = models::pinned()
        .iter()
        // A retired model is shown only while a copy of it takes up room, to be deleted.
        .filter(|m| !m.retired || speaking.speech.models.is_fetched(m) || speaking.speech.models.arrived(m) > 0)
        .filter(|m| speaking.tools.as_ref().is_none_or(|tools| tools.listener(m.engine).is_some()))
        .map(|m: &Model| ModelView {
            id: m.id.clone(),
            name: m.name.clone(),
            size: m.size,
            note: m.note.clone(),
            default: m.default,
            languages: m.languages.clone(),
            retired: m.retired,
            fetched: speaking.speech.models.is_fetched(m),
            arrived: speaking.speech.models.arrived(m),
        })
        .collect::<Vec<_>>();
    let used = models.iter().map(|m| if m.fetched { m.size } else { m.arrived }).sum();
    SpeechStatus {
        available: speaking.tools.is_some(),
        used,
        card: speaking.tools.as_ref().is_some_and(|tools| tools.whisper.on_card().is_some()),
        clouds: clouds(&settings),
        own_key: crate::ai::key_of(cloud::OWN_KEY).is_some(),
        settings,
        models,
        jobs: lock(&speaking.jobs).views(),
    }
}

/// Every service, and whether it can be chosen now.
fn clouds(settings: &Settings) -> Vec<CloudView> {
    Cloud::ALL
        .iter()
        .map(|&cloud| CloudView {
            id: cloud,
            name: cloud.label(),
            model: settings.service_model(cloud),
            price: cloud.price(),
            ready: ready(cloud, settings),
        })
        .collect()
}

/// Whether `cloud` can be chosen: a key saved for it under AI model, or, for the person's own, an address and a model.
fn ready(cloud: Cloud, settings: &Settings) -> bool {
    match cloud {
        Cloud::Own => {
            settings.own_address.as_deref().is_some_and(|a| !a.trim().is_empty())
                && !settings.service_model(cloud).is_empty()
        }
        _ => crate::ai::key_of(cloud.key_name()).is_some(),
    }
}

/// Keeps the person's own subtitle service's key in Credential Manager.
#[tauri::command]
pub fn set_speech_key(key: String) -> Result<(), String> {
    crate::ai::keep_key(cloud::OWN_KEY, &key)
}

#[tauri::command]
pub fn forget_speech_key() -> Result<(), String> {
    crate::ai::drop_key(cloud::OWN_KEY)
}

/// Settings › Speech recognition's *Test*: sends the person's own service, as typed, a second of silence; how many
/// seconds its answer took, or why it failed, in words.
#[tauri::command]
pub async fn test_speech_service(settings: Settings) -> Result<f64, String> {
    let endpoint = reach(Cloud::Own, &settings).map_err(|error| error.message())?;
    let model = settings.service_model(Cloud::Own);
    let ask = Ask { cloud: Cloud::Own, endpoint: &endpoint, model: &model, language: None };
    let started = Instant::now();
    let silence = vec![0u8; 32_000];
    cloud::listen(&endpoint.client(), &ask, &silence).await.map_err(|error| error.message(&cloud::named(&ask)))?;
    Ok(started.elapsed().as_secs_f64())
}

#[tauri::command]
pub fn set_speech(settings: Settings, speaking: State<'_, Speaking>) -> Result<(), String> {
    let settings = Settings { model: settings.model().id.clone(), ..settings };
    speaking.speech.save_settings(&settings).map_err(|_| "Chaya couldn't save this setting.".to_string())
}

/// Deletes a speech model from the PC; it is fetched again when next needed. Not while subtitles are being made.
#[tauri::command]
pub fn delete_speech_model(id: String, speaking: State<'_, Speaking>) -> Result<(), String> {
    let model = models::find(&id).ok_or("There is no such model.")?;
    if lock(&speaking.jobs).is_worker_busy() {
        return Err("Subtitles are being made. Delete the model once they are done.".into());
    }
    speaking.speech.models.delete(model);
    Ok(())
}

/// The subtitles Chaya made for saved video `id`, as the player names them: their language's file tag ("en"), the
/// model that heard it, and where.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MadeView {
    language: String,
    model: String,
    on: Option<Device>,
}

pub fn made_from_meta(data: &VideoData) -> Option<MadeView> {
    let language = subtitles::file_language(data.transcript_language.as_deref()?)?;
    let id = data.transcript_model.clone()?;
    let model = models::find(&id).map_or(id, |m| m.name.clone());
    Some(MadeView { language, model, on: data.transcript_on })
}

#[tauri::command]
pub fn made_subtitles(id: u64, videos: State<'_, Videos>) -> Option<MadeView> {
    made_from_meta(&videos.load_metadata(id))
}

#[tauri::command]
pub fn make_subtitles(id: u64, app: AppHandle, speaking: State<'_, Speaking>) {
    speaking.ask(&app, id);
}

/// Stops making download `id`'s subtitles, or takes it out of the queue. A model's fetch keeps what arrived.
#[tauri::command]
pub fn stop_subtitles(id: u64, app: AppHandle, speaking: State<'_, Speaking>) {
    let pipeline_token = speaking.stop_for(&app, id);
    app.state::<crate::pipeline::Pipeline>().on_speech_finished(&app, id, pipeline_token, "stopped", None);
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use chaya_core::download::http::Source;
    use chaya_core::jobs::{PipelineRuns, PipelineStageKind, PipelineStart};

    use super::*;

    struct TestDir(PathBuf);

    impl TestDir {
        fn new(label: &str) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-speech-test-{label}-{}-{n}", std::process::id()));
            let _ = std::fs::remove_dir_all(&path);
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for TestDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    #[derive(Debug, PartialEq, Eq)]
    struct FinishedSpeech {
        id: u64,
        token: Option<RunToken>,
        state: String,
        message: Option<String>,
    }

    #[derive(Default)]
    struct FakeSink {
        events: Mutex<Vec<JobView>>,
        finished: Mutex<Vec<FinishedSpeech>>,
    }

    impl SpeechSink for FakeSink {
        fn emit_speech(&self, view: JobView) {
            lock(&self.events).push(view);
        }

        fn on_speech_finished(&self, id: u64, token: Option<RunToken>, state: &str, message: Option<String>) {
            lock(&self.finished).push(FinishedSpeech { id, token, state: state.to_string(), message });
        }
    }

    fn speaking_for_test(dir: &Path, has_tools: bool) -> Speaking {
        Speaking::for_test(dir, has_tools)
    }

    fn sample_pipeline_token(id: u64) -> RunToken {
        let mut runs = PipelineRuns::default();
        match runs.begin(id, PipelineStageKind::Transcribing) {
            PipelineStart::Started(token) => token,
            PipelineStart::AlreadyActive(_) => unreachable!("fresh PipelineRuns must issue a token"),
        }
    }

    fn make_task(id: u64, path: PathBuf, kind: Kind, state: TaskState, own: bool) -> Task {
        let url = if own { format!("file:///{}", path.display()) } else { "https://example.com/v.mp4".into() };
        Task {
            id,
            title: format!("Video {id}"),
            page_url: String::new(),
            lookup_from: None,
            choice: "720p".into(),
            kind,
            path,
            source: Source { url, ..Source::default() },
            thumbnail: None,
            group: None,
            state,
            done: 0,
            total: None,
            added: 0,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        }
    }

    #[test]
    fn ask_for_deduplicates_active_video_attaches_pipeline_token_and_respects_missing_tools() {
        let dir = TestDir::new("dedup");
        let no_tools = speaking_for_test(&dir.0, false);
        let sink = FakeSink::default();

        no_tools.ask_for_with(&sink, 1, None);
        assert!(lock(&sink.events).is_empty(), "must not enqueue without tools");
        assert!(lock(&no_tools.jobs).views().is_empty());

        let speaking = speaking_for_test(&dir.0, true);
        let token = sample_pipeline_token(1);

        // First enqueue emits "waiting"; second enqueue for same ID is deduplicated and attaches pipeline_token.
        speaking.ask_for_with(&sink, 1, None);
        speaking.ask_for_with(&sink, 1, Some(token));

        let events = lock(&sink.events);
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].id, 1);
        assert_eq!(events[0].state, "waiting");
        drop(events);

        // Stopping returns the attached pipeline token.
        assert_eq!(speaking.stop_for_with(&sink, 1), Some(token));
    }

    #[test]
    fn stop_for_cancels_queued_job_and_returns_pipeline_token() {
        let dir = TestDir::new("stop-queued");
        let speaking = speaking_for_test(&dir.0, true);
        let sink = FakeSink::default();
        let token2 = sample_pipeline_token(2);

        speaking.ask_for_with(&sink, 1, None);
        speaking.ask_for_with(&sink, 2, Some(token2));

        // Start video 1 so video 2 remains waiting in the queue.
        let (running, _stop_rx) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        assert_eq!(running.id, 1);

        let stopped_token = speaking.stop_for_with(&sink, 2);
        assert_eq!(stopped_token, Some(token2));

        // Finish video 1; queue must now be empty because video 2 was removed.
        speaking.finish_job_with(&sink, running.id, running.token, Ok(JobView::default()));
        assert!(lock(&speaking.jobs).start_next(|| watch::channel(false)).is_none());

        let stopped_events: Vec<u64> =
            lock(&sink.events).iter().filter(|e| e.state == "stopped").map(|e| e.id).collect();
        assert_eq!(stopped_events, vec![2]);
    }

    #[test]
    fn stop_for_cancels_running_job_signals_watch_suppresses_stale_completion_and_allows_reenqueue() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("stop-running");
            let speaking = speaking_for_test(&dir.0, true);
            let sink = FakeSink::default();
            let token1 = sample_pipeline_token(1);

            speaking.ask_for_with(&sink, 1, Some(token1));
            let (queued, mut stop_rx) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
            let started = Notify::new();

            let worker = async {
                started.notify_one();
                stop_rx.changed().await.unwrap();
                assert!(*stop_rx.borrow(), "stop_for must signal watch sender with true");
                // Stale unwinding completion must not emit duplicate events or notify pipeline again.
                speaking.finish_job_with(&sink, queued.id, queued.token, Err(SpeechError::Stopped));
            };

            let controller = async {
                started.notified().await;
                let returned = speaking.stop_for_with(&sink, 1);
                assert_eq!(returned, Some(token1));
                // While previous run is Stopping, immediate re-enqueue is accepted with a new waiting view.
                speaking.ask_for_with(&sink, 1, None);
            };

            tokio::join!(worker, controller);

            // Only the synchronous stop_for emitted "stopped"; the unwinding run did not emit or notify pipeline.
            let states: Vec<&'static str> = lock(&sink.events).iter().map(|e| e.state).collect();
            assert_eq!(states, vec!["waiting", "stopped", "waiting"]);
            assert!(lock(&sink.finished).is_empty());

            // The re-enqueued job is now ready to start on the worker with a fresh token.
            let (next, _stop2) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
            assert_eq!(next.id, 1);
            assert_ne!(next.token, queued.token);
        });
    }

    #[test]
    fn worker_dispatches_done_and_failed_to_sink_and_pipeline() {
        let dir = TestDir::new("worker-dispatch");
        let speaking = speaking_for_test(&dir.0, true);
        let sink = FakeSink::default();
        let t1 = sample_pipeline_token(1);
        let t2 = sample_pipeline_token(2);

        speaking.ask_for_with(&sink, 1, Some(t1));
        speaking.ask_for_with(&sink, 2, Some(t2));

        let (q1, _s1) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        speaking.show_if_current(
            &sink,
            q1.token,
            JobView { id: 1, state: "listening", percent: 50, ..JobView::default() },
        );
        speaking.finish_job_with(
            &sink,
            q1.id,
            q1.token,
            Ok(JobView { id: 1, language: Some("en".into()), model: Some("Tiny".into()), ..JobView::default() }),
        );

        let (q2, _s2) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        speaking.finish_job_with(&sink, q2.id, q2.token, Err(SpeechError::NoSound));

        let finished = lock(&sink.finished);
        assert_eq!(finished.len(), 2);
        assert_eq!(finished[0], FinishedSpeech { id: 1, token: Some(t1), state: "done".into(), message: None });
        assert_eq!(
            finished[1],
            FinishedSpeech {
                id: 2,
                token: Some(t2),
                state: "failed".into(),
                message: Some(SpeechError::NoSound.message())
            }
        );
        drop(finished);

        // Clearing a terminal view emits "stopped", and stopping again while idle is a no-op.
        let before = lock(&sink.events).len();
        assert_eq!(speaking.stop_for_with(&sink, 1), None);
        assert_eq!(lock(&sink.events).len(), before + 1);
        assert_eq!(lock(&sink.events).last().unwrap().state, "stopped");
        assert_eq!(speaking.stop_for_with(&sink, 1), None);
        assert_eq!(lock(&sink.events).len(), before + 1);
    }

    #[test]
    fn downloaded_gates_on_every_download_existing_subtitles_and_task_kind() {
        let dir = TestDir::new("every-download");
        let speaking = speaking_for_test(&dir.0, true);
        let sink = FakeSink::default();

        let v1 = dir.0.join("v1.mp4");
        let task1 = make_task(1, v1.clone(), Kind::Video, TaskState::Completed, false);

        // every_download defaults to false -> does not enqueue.
        speaking.downloaded_with(&sink, &task1);
        assert!(lock(&sink.events).is_empty());

        // Turn every_download on.
        speaking.speech.save_settings(&Settings { every_download: true, ..Settings::default() }).unwrap();

        // Video with existing subtitles -> skipped.
        let v_with_sub = dir.0.join("has_sub.mp4");
        std::fs::write(subtitles::file_for(&v_with_sub, "en"), "1\n00:00:00,000 --> 00:00:01,000\nHi\n").unwrap();
        speaking.downloaded_with(&sink, &make_task(2, v_with_sub, Kind::Video, TaskState::Completed, false));

        // Own video, audio, and incomplete download -> skipped.
        speaking.downloaded_with(&sink, &make_task(3, dir.0.join("own.mp4"), Kind::Video, TaskState::Completed, true));
        speaking.downloaded_with(&sink, &make_task(4, dir.0.join("a.mp3"), Kind::Audio, TaskState::Completed, false));
        speaking
            .downloaded_with(&sink, &make_task(5, dir.0.join("dl.mp4"), Kind::Video, TaskState::Downloading, false));
        assert!(lock(&sink.events).is_empty());

        // Completed non-own video with no subtitles -> enqueued.
        speaking.downloaded_with(&sink, &task1);
        let events = lock(&sink.events);
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].id, 1);
        assert_eq!(events[0].state, "waiting");
    }

    #[test]
    fn forget_removes_saved_work_folder() {
        let dir = TestDir::new("forget");
        let speaking = speaking_for_test(&dir.0, true);
        let sink = FakeSink::default();
        let work_dir = dir.0.join("speech").join("work").join("42");
        std::fs::create_dir_all(&work_dir).unwrap();
        std::fs::write(work_dir.join("sound.wav"), b"wav").unwrap();
        assert!(work_dir.exists());

        // Active and queued jobs for 42/43 are stopped before work folders are deleted.
        speaking.ask_for_with(&sink, 42, None);
        speaking.ask_for_with(&sink, 43, None);
        let (running, stop_rx) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        assert_eq!(running.id, 42);

        speaking.forget(42);
        assert!(*stop_rx.borrow(), "forget must signal active speech worker to stop");
        assert!(!lock(&speaking.jobs).is_current(42, running.token));
        assert!(!work_dir.exists());

        speaking.forget(43);
        speaking.finish_job_with(&sink, 42, running.token, Err(SpeechError::Stopped));
        assert!(lock(&speaking.jobs).start_next(|| watch::channel(false)).is_none(), "queued job must be removed");
    }

    #[test]
    fn persist_made_writes_metadata_only_when_job_is_current_and_download_still_matches() {
        use chaya_core::speech::whisper::Transcript;

        let dir = TestDir::new("persist-made");
        let speaking = speaking_for_test(&dir.0, true);
        let sink = FakeSink::default();
        let videos_dir = dir.0.join("videos");
        let videos = Videos::in_folder(videos_dir.clone());

        let v1 = dir.0.join("one.mp4");
        let v2 = dir.0.join("two.mp4");
        let v3 = dir.0.join("three.mp4");
        let v3_reused = dir.0.join("reused.mp4");
        let t1 = make_task(1, v1.clone(), Kind::Video, TaskState::Completed, false);
        let t2 = make_task(2, v2.clone(), Kind::Video, TaskState::Completed, false);
        let t3 = make_task(3, v3.clone(), Kind::Video, TaskState::Completed, false);

        let store_path = dir.0.join("downloads.json");
        std::fs::write(&store_path, serde_json::to_string(&[&t1, &t2, &t3]).unwrap()).unwrap();
        let manager = DownloadManager::with_limit(
            store_path,
            Client::new(),
            tauri::async_runtime::handle().inner().clone(),
            Box::new(|_| {}),
            0,
        );

        let sample_made = |video_path: &Path| Made {
            path: subtitles::file_for(video_path, "en"),
            transcript: Transcript { language: "en".into(), segments: Vec::new() },
            on: Device::Processor,
        };

        // 1. Current job + matching completed download -> persists wrote + heard metadata.
        speaking.ask_for_with(&sink, 1, None);
        let (q1, _s1) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        let (lang, on) = speaking.persist_made(&manager, &videos, &t1, q1.token, sample_made(&v1), "tiny").unwrap();
        assert_eq!(lang.as_deref(), Some("en"));
        assert_eq!(on, Device::Processor);
        let meta1 = videos.load_metadata(1);
        assert!(meta1.written.contains(&"one.en.srt".to_string()));
        assert_eq!(meta1.transcript_model.as_deref(), Some("tiny"));
        speaking.finish_job_with(&sink, 1, q1.token, Ok(JobView::default()));

        // 2. Removed download while speech job is still current -> refuses to write videos/2.*.
        speaking.ask_for_with(&sink, 2, None);
        let (q2, _s2) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        manager.remove(2);
        videos.forget(2);
        let err2 = speaking.persist_made(&manager, &videos, &t2, q2.token, sample_made(&v2), "tiny").unwrap_err();
        assert!(matches!(err2, SpeechError::Stopped));
        assert!(!videos_dir.join("2.json").exists());
        assert!(!videos_dir.join("2.transcript.json").exists());
        speaking.finish_job_with(&sink, 2, q2.token, Err(SpeechError::Stopped));

        // 3. Stopped job even while download still exists -> refuses to write videos/3.*.
        speaking.ask_for_with(&sink, 3, None);
        let (q3, _s3) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        speaking.stop_for_with(&sink, 3);
        let err3 = speaking.persist_made(&manager, &videos, &t3, q3.token, sample_made(&v3), "tiny").unwrap_err();
        assert!(matches!(err3, SpeechError::Stopped));
        assert!(!videos_dir.join("3.json").exists());
        speaking.finish_job_with(&sink, 3, q3.token, Err(SpeechError::Stopped));

        // 4. Download ID reused for a different path -> refuses to write metadata for the old task.
        let store2_path = dir.0.join("downloads-reused.json");
        std::fs::write(
            &store2_path,
            serde_json::to_string(&[make_task(3, v3_reused, Kind::Video, TaskState::Completed, false)]).unwrap(),
        )
        .unwrap();
        let manager_reused = DownloadManager::with_limit(
            store2_path,
            Client::new(),
            tauri::async_runtime::handle().inner().clone(),
            Box::new(|_| {}),
            0,
        );
        speaking.ask_for_with(&sink, 3, None);
        let (q4, _s4) = lock(&speaking.jobs).start_next(|| watch::channel(false)).unwrap();
        let err4 =
            speaking.persist_made(&manager_reused, &videos, &t3, q4.token, sample_made(&v3), "tiny").unwrap_err();
        assert!(matches!(err4, SpeechError::Stopped));
        assert!(!videos_dir.join("3.json").exists());
    }
}

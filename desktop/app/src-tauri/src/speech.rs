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
use chaya_core::download::manager::{Kind, State as TaskState, Task};
use chaya_core::jobs::{EnqueueResult, QueuedJobs, RunToken, StopOutcome};
use chaya_core::reqwest::Client;
use chaya_core::speech::cloud::{self, Ask, Cloud};
use chaya_core::speech::models::{self, Model};
use chaya_core::speech::whisper::{Device, Whisper};
use chaya_core::speech::{Settings, Speech, SpeechError, Step, Tools};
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

impl Speaking {
    /// Chaya's speech folder, with the ffmpeg and whisper.cpp of `engine_dir`.
    pub fn new(folder: std::path::PathBuf, engine_dir: &Path, client: Client) -> Speaking {
        let tools = match (Joiner::find(engine_dir), Whisper::find(engine_dir)) {
            (Some(joiner), Some(whisper)) => Some(Tools { ffmpeg: joiner.ffmpeg, whisper }),
            _ => None,
        };
        Speaking { speech: Speech::in_folder(folder), tools, client, jobs: Mutex::default(), wake: Notify::new() }
    }

    /// Removes any saved speech work folder for download `id`.
    pub fn forget(&self, id: u64) {
        self.speech.forget(id);
    }

    /// Asks for download `id`'s subtitles to be made, after any already asked for, optionally associated with a
    /// `Pipeline` stage token.
    pub(crate) fn ask_for(&self, app: &AppHandle, id: u64, pipeline_token: Option<RunToken>) {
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
            let _ = app.emit("speech", waiting_view);
            self.wake.notify_one();
        }
    }

    /// Stops making download `id`'s subtitles, or takes it out of the queue. Returns the stopped job's pipeline
    /// stage token, if any.
    pub(crate) fn stop_for(&self, app: &AppHandle, id: u64) -> Option<RunToken> {
        let outcome = lock(&self.jobs).stop(id);
        match outcome {
            StopOutcome::StoppedRunning { payload, stop, .. } => {
                let _ = stop.send(true);
                let _ = app.emit("speech", JobView { id, state: "stopped", ..JobView::default() });
                payload.pipeline_token
            }
            StopOutcome::RemovedQueued { payload, .. } => {
                let _ = app.emit("speech", JobView { id, state: "stopped", ..JobView::default() });
                payload.pipeline_token
            }
            StopOutcome::ClearedView => {
                let _ = app.emit("speech", JobView { id, state: "stopped", ..JobView::default() });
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
        let wanted = task.kind == Kind::Video
            && !task.is_own()
            && task.state == TaskState::Completed
            && self.speech.settings().every_download
            && subtitles::files_for(&task.path).is_empty();
        if wanted {
            self.ask(app, task.id);
        }
    }

    fn show_if_current(&self, app: &AppHandle, token: RunToken, view: JobView) {
        if lock(&self.jobs).update_view(view.id, token, view.clone()) {
            let _ = app.emit("speech", view);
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
            match result {
                Ok(done) => {
                    let done_view = JobView { id, state: "done", ..done };
                    let finished = lock(&speaking.jobs).finish(id, token, Some(done_view.clone()));
                    if let Some(finished) = finished {
                        let _ = app.emit("speech", done_view);
                        app.state::<crate::pipeline::Pipeline>().on_speech_finished(
                            &app,
                            id,
                            finished.pipeline_token,
                            "done",
                            None,
                        );
                    }
                }
                Err(SpeechError::Stopped) => {
                    let finished = lock(&speaking.jobs).finish(id, token, None);
                    if let Some(finished) = finished {
                        let _ = app.emit("speech", JobView { id, state: "stopped", ..JobView::default() });
                        app.state::<crate::pipeline::Pipeline>().on_speech_finished(
                            &app,
                            id,
                            finished.pipeline_token,
                            "stopped",
                            None,
                        );
                    }
                }
                Err(error) => {
                    let message = error.message();
                    let failed_view =
                        JobView { id, state: "failed", message: Some(message.clone()), ..JobView::default() };
                    let finished = lock(&speaking.jobs).finish(id, token, Some(failed_view.clone()));
                    if let Some(finished) = finished {
                        let _ = app.emit("speech", failed_view);
                        app.state::<crate::pipeline::Pipeline>().on_speech_finished(
                            &app,
                            id,
                            finished.pipeline_token,
                            "failed",
                            Some(message),
                        );
                    }
                }
            }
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
        let model = settings.model();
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
        if !lock(&self.jobs).is_current(id, token) {
            return Err(SpeechError::Stopped);
        }
        let language = made.path.file_stem().and_then(|s| s.to_str()).and_then(|s| s.rsplit_once('.')).map(|(_, l)| l);
        let language = language.map(str::to_string);
        let seconds = began.map(|began| began.elapsed().as_secs());
        let _ = videos.wrote(id, &made.path);
        let heard_with = if ask.is_some() { service_model.clone() } else { model.id.clone() };
        let _ = videos.heard(id, made.transcript, &heard_with, made.on);
        let model = heard_by.or_else(|| Some(model.name.clone()));
        Ok(JobView { id, language, model, on: made.on, seconds, ..JobView::default() })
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
    let models = models::all()
        .iter()
        .map(|m: &Model| ModelView {
            id: m.id.clone(),
            name: m.name.clone(),
            size: m.size,
            note: m.note.clone(),
            default: m.default,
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

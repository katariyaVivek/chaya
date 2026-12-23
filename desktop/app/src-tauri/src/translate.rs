//! A saved video's subtitles translated by the person's AI model (`chaya-core`'s `translate`), from the player's
//! *Translate*: one video at a time, the rest waiting their turn. The window hears how each goes as `translate`
//! events. What is translated is kept in the video's file (`videos/ID.json`) after every batch, so a translation
//! stopped or failed part-way carries on from there; a whole one is saved next to the video as "name.es.srt".

use std::path::Path;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use chaya_core::ai::{Service, Settings};
use chaya_core::download::manager::State as TaskState;
use chaya_core::jobs::{EnqueueResult, QueuedJobs, RunToken, StopOutcome};
use chaya_core::subtitles::{self, Line};
use chaya_core::translate::{self, Job, TranslateError};
use chaya_core::video::{Translation, Videos};
use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};
use tokio::sync::{watch, Notify};

use crate::ai::{self as person_ai, AiPlace};
use crate::{lock, Downloads};

/// A translation asked for: of download `id`'s subtitles in `from`, into `to` ("es"), whose name is `into`
/// ("Spanish", for the model).
#[derive(Clone, Debug, PartialEq)]
struct Wanted {
    id: u64,
    from: Option<String>,
    to: String,
    into: String,
    pipeline_token: Option<RunToken>,
}

#[derive(Default)]
pub struct Translating {
    jobs: Mutex<QueuedJobs<Wanted, watch::Sender<bool>, TranslateView>>,
    wake: Notify,
}

/// How translating a video is going, as the window shows it.
#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TranslateView {
    pub id: u64,
    /// "waiting", "translating", "done", "failed" or "stopped".
    pub state: &'static str,
    /// Lines translated, of `total`.
    pub done: usize,
    pub total: usize,
    /// The language translated into ("es").
    pub language: String,
    /// The model translating ("Gemini · gemini-3.5-flash-lite").
    pub model: String,
    pub message: Option<String>,
}

impl Translating {
    /// Queues a translation for download `id` into `to` ("es", named `into`, "Spanish"). Deduplicates active jobs.
    pub(crate) fn ask(
        &self,
        app: &AppHandle,
        id: u64,
        from: Option<String>,
        to: String,
        into: String,
    ) -> Result<(), String> {
        self.ask_for_pipeline(app, id, from, to, into, None)
    }

    /// Queues a translation for download `id`, optionally associated with a `Pipeline` stage token.
    pub(crate) fn ask_for_pipeline(
        &self,
        app: &AppHandle,
        id: u64,
        from: Option<String>,
        to: String,
        into: String,
        pipeline_token: Option<RunToken>,
    ) -> Result<(), String> {
        let to = subtitles::file_language(&to).ok_or("Chaya doesn't know that language.")?;
        if from.as_deref() == Some(to.as_str()) {
            return Err("These subtitles are already in that language.".into());
        }
        let into = into.trim().chars().take(60).collect::<String>();
        let waiting_view = TranslateView { id, state: "waiting", language: to.clone(), ..TranslateView::default() };
        let wanted = Wanted { id, from, to, into, pipeline_token };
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
            let _ = app.emit("translate", waiting_view);
            self.wake.notify_one();
        }
        Ok(())
    }

    /// Stops translating download `id`, or removes it from the queue. Returns the stopped job's pipeline stage token,
    /// if any.
    pub(crate) fn stop_for(&self, app: &AppHandle, id: u64) -> Option<RunToken> {
        let outcome = lock(&self.jobs).stop(id);
        match outcome {
            StopOutcome::StoppedRunning { payload, stop, .. } => {
                let _ = stop.send(true);
                let _ = app.emit("translate", TranslateView { id, state: "stopped", ..TranslateView::default() });
                payload.pipeline_token
            }
            StopOutcome::RemovedQueued { payload, .. } => {
                let _ = app.emit("translate", TranslateView { id, state: "stopped", ..TranslateView::default() });
                payload.pipeline_token
            }
            StopOutcome::ClearedView => {
                let _ = app.emit("translate", TranslateView { id, state: "stopped", ..TranslateView::default() });
                None
            }
            StopOutcome::Idle => None,
        }
    }

    fn show_if_current(&self, app: &AppHandle, token: RunToken, view: TranslateView) {
        if lock(&self.jobs).update_view(view.id, token, view.clone()) {
            let _ = app.emit("translate", view);
        }
    }

    /// Translates what was asked for, one video at a time, for as long as the app runs.
    pub async fn work(app: AppHandle) {
        loop {
            let translating = app.state::<Translating>();
            let next = lock(&translating.jobs).start_next(|| watch::channel(false));
            let Some((queued, stop)) = next else {
                translating.wake.notified().await;
                continue;
            };
            let wanted = queued.payload;
            let token = queued.token;
            let base = TranslateView { id: wanted.id, language: wanted.to.clone(), ..TranslateView::default() };
            let result = translating.translate(&app, &wanted, token, &stop).await;
            match result {
                Ok(view) => {
                    let done_view = TranslateView { state: "done", ..view };
                    let finished = lock(&translating.jobs).finish(wanted.id, token, Some(done_view.clone()));
                    if let Some(finished) = finished {
                        let _ = app.emit("translate", done_view);
                        app.state::<crate::pipeline::Pipeline>().on_translate_finished(
                            &app,
                            wanted.id,
                            finished.pipeline_token,
                            "done",
                            None,
                        );
                    }
                }
                Err((TranslateError::Stopped, _)) => {
                    let finished = lock(&translating.jobs).finish(wanted.id, token, None);
                    if let Some(finished) = finished {
                        let _ = app.emit("translate", TranslateView { state: "stopped", ..base });
                        app.state::<crate::pipeline::Pipeline>().on_translate_finished(
                            &app,
                            wanted.id,
                            finished.pipeline_token,
                            "stopped",
                            None,
                        );
                    }
                }
                Err((_, message)) => {
                    let failed_view = TranslateView { state: "failed", message: Some(message.clone()), ..base };
                    let finished = lock(&translating.jobs).finish(wanted.id, token, Some(failed_view.clone()));
                    if let Some(finished) = finished {
                        let _ = app.emit("translate", failed_view);
                        app.state::<crate::pipeline::Pipeline>().on_translate_finished(
                            &app,
                            wanted.id,
                            finished.pipeline_token,
                            "failed",
                            Some(message),
                        );
                    }
                }
            }
        }
    }

    /// Translates `wanted`, carrying on from a translation by the same model left part-way.
    async fn translate(
        &self,
        app: &AppHandle,
        wanted: &Wanted,
        token: RunToken,
        stop: &watch::Receiver<bool>,
    ) -> Result<TranslateView, (TranslateError, String)> {
        let failed = |message: &str| (TranslateError::Incomplete(0), message.to_string());
        let work =
            person_ai::prepare_subtitles(app, wanted.id, wanted.from.as_deref()).map_err(|message| failed(&message))?;
        let texts: Vec<String> = work.source.lines.iter().map(|l| l.text.clone()).collect();

        let label = label(work.service, &work.model);
        let videos = app.state::<Videos>();
        let same = |t: &Translation| t.from == wanted.from && t.to == wanted.to && t.model == label;
        let kept = videos.load_translations(wanted.id).into_iter().find(same);
        let made = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs());
        let mut translation = kept.filter(|t| t.lines.len() == texts.len()).unwrap_or(Translation {
            from: wanted.from.clone(),
            to: wanted.to.clone(),
            model: label.clone(),
            made,
            lines: Vec::new(),
            in_file: false,
        });
        let view = |done: &[Option<String>]| TranslateView {
            id: wanted.id,
            state: "translating",
            done: done.iter().flatten().count(),
            total: texts.len(),
            language: wanted.to.clone(),
            model: label.clone(),
            message: None,
        };
        if !lock(&self.jobs).is_current(wanted.id, token) {
            return Err((TranslateError::Stopped, String::new()));
        }
        self.show_if_current(app, token, view(&translation.lines));

        let job = Job { title: &work.task.title, lines: &texts, into: &wanted.into, model: work.model.trim() };
        let mut lines = std::mem::take(&mut translation.lines);
        let result = translate::translate(&work.endpoint, &job, &mut lines, stop, &mut |done| {
            if lock(&self.jobs).is_current(wanted.id, token) {
                let _ = videos.translated(wanted.id, &Translation { lines: done.to_vec(), ..translation.clone() });
                self.show_if_current(app, token, view(done));
            }
        })
        .await;
        translation.lines = lines;
        let (is_current, can_persist_on_cancel) = {
            let jobs = lock(&self.jobs);
            (jobs.is_current(wanted.id, token), jobs.can_persist_on_cancel(wanted.id, token))
        };
        let should_persist =
            if matches!(result, Err(TranslateError::Stopped)) { can_persist_on_cancel } else { is_current };
        if should_persist {
            let _ = videos.translated(wanted.id, &translation);
        }
        result.map_err(|error| {
            let message = error.message(work.named);
            (error, message)
        })?;
        if !lock(&self.jobs).is_current(wanted.id, token) {
            return Err((TranslateError::Stopped, String::new()));
        }

        save(&videos, wanted.id, &work.task.path, work.task.is_own(), &work.source.lines, &translation)
            .map_err(|message| failed(&message))?;
        Ok(view(&translation.lines))
    }
}

/// Saves whole `translation` next to the video at `video` as "name.es.srt", timed as the original's `lines`, and
/// marks it as the version there.
fn save(
    videos: &Videos,
    id: u64,
    video: &Path,
    own: bool,
    lines: &[Line],
    translation: &Translation,
) -> Result<(), String> {
    if lines.len() != translation.lines.len() || !translation.is_whole() {
        return Err("The original subtitles have changed since. Translate them again.".into());
    }
    let path = subtitles::file_for(video, &translation.to);
    // Next to the person's own video, a subtitle file they made is never written over.
    if !videos.may_write(id, &path, own) {
        return Err("There's already a subtitle file in that language next to this video that Chaya didn't make, so \
                    Chaya left it as it is. Rename or move it, then use this translation again."
            .into());
    }
    let translated: Vec<Line> = lines
        .iter()
        .zip(&translation.lines)
        .map(|(line, text)| Line { text: text.clone().unwrap_or_default(), ..line.clone() })
        .collect();
    std::fs::write(&path, subtitles::to_srt(&translated))
        .map_err(|_| "Chaya couldn't write the translation next to the video.".to_string())?;
    let _ = videos.wrote(id, &path);
    let _ = videos.in_file(id, &translation.to, &translation.model);
    Ok(())
}

/// A version of a video's translation, as the player lists them.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VersionView {
    to: String,
    from: Option<String>,
    model: String,
    made: u64,
    whole: bool,
    in_file: bool,
}

/// Every translation of download `id`'s subtitles, a version for each language and model.
#[tauri::command]
pub fn video_translations(id: u64, videos: State<'_, Videos>) -> Vec<VersionView> {
    videos
        .load_translations(id)
        .into_iter()
        .map(|t| {
            let whole = t.is_whole();
            VersionView { to: t.to, from: t.from, model: t.model, made: t.made, whole, in_file: t.in_file }
        })
        .collect()
}

/// Saves download `id`'s translation into `to` by `model` next to the video, in place of the version there.
#[tauri::command]
pub fn use_translation(
    id: u64,
    to: String,
    model: String,
    videos: State<'_, Videos>,
    downloads: State<'_, Downloads>,
) -> Result<(), String> {
    let task = downloads
        .manager
        .get(id)
        .filter(|t| t.state == TaskState::Completed)
        .ok_or("This video isn't saved any more.")?;
    let translations = videos.load_translations(id);
    let translation = translations
        .iter()
        .find(|t| t.to == to && t.model == model && t.is_whole())
        .ok_or("That version isn't whole. Translate again with that model.")?;
    let source = subtitles::tracks_for(&task.path).into_iter().find(|t| t.language == translation.from);
    let source = source.ok_or("The original subtitles aren't next to the video any more.")?;
    save(&videos, id, &task.path, task.is_own(), &source.lines, translation)
}

/// Translates download `id`'s subtitles in `from` into `to` ("es", named `into`, "Spanish"), after any asked for
/// before.
#[tauri::command]
pub fn translate_video(
    id: u64,
    from: Option<String>,
    to: String,
    into: String,
    app: AppHandle,
    translating: State<'_, Translating>,
) -> Result<(), String> {
    translating.ask(&app, id, from, to, into)
}

/// Stops translating download `id`, or takes it out of the queue; what is translated is kept.
#[tauri::command]
pub fn stop_translation(id: u64, app: AppHandle, translating: State<'_, Translating>) {
    let pipeline_token = translating.stop_for(&app, id);
    app.state::<crate::pipeline::Pipeline>().on_translate_finished(&app, id, pipeline_token, "stopped", None);
}

/// How each video asked for is getting on, for a window opened again.
#[tauri::command]
pub fn translations_status(translating: State<'_, Translating>) -> Vec<TranslateView> {
    lock(&translating.jobs).views()
}

/// What the window says of the person's model beside *Translate*: its name, or None when it is not set up.
#[tauri::command]
pub fn translator(place: State<'_, AiPlace>) -> Option<String> {
    let settings = Settings::load(&place.0);
    let service = settings.service()?;
    let model = settings.model.filter(|m| !m.trim().is_empty())?;
    Some(label(service, &model))
}

/// A model as a translation is labelled: "Gemini · gemini-3.5-flash-lite".
pub(crate) fn label(service: &Service, model: &str) -> String {
    format!("{} · {}", if service.id == "custom" { "Your service" } else { service.name }, model.trim())
}

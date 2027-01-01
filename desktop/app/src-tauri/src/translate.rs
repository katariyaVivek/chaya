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

/// Event and pipeline-callback seam decoupling `Translating` queue transitions from `tauri::AppHandle`.
pub(crate) trait TranslateSink: Sync {
    fn emit_translate(&self, view: TranslateView);
    fn on_translate_finished(&self, id: u64, token: Option<RunToken>, state: &str, message: Option<String>);
}

impl TranslateSink for AppHandle {
    fn emit_translate(&self, view: TranslateView) {
        let _ = self.emit("translate", view);
    }

    fn on_translate_finished(&self, id: u64, token: Option<RunToken>, state: &str, message: Option<String>) {
        self.state::<crate::pipeline::Pipeline>().on_translate_finished(self, id, token, state, message);
    }
}

/// Async batch translator seam so partial-batch resume and cancellation tests run without network I/O.
trait BatchTranslator {
    async fn run(
        &self,
        job: &Job<'_>,
        lines: &mut Vec<Option<String>>,
        stop: &watch::Receiver<bool>,
        on_batch: &mut (impl FnMut(&[Option<String>]) + Send),
    ) -> Result<(), TranslateError>;
}

impl BatchTranslator for chaya_core::ai::Endpoint {
    async fn run(
        &self,
        job: &Job<'_>,
        lines: &mut Vec<Option<String>>,
        stop: &watch::Receiver<bool>,
        on_batch: &mut (impl FnMut(&[Option<String>]) + Send),
    ) -> Result<(), TranslateError> {
        translate::translate(self, job, lines, stop, on_batch).await
    }
}

struct TranslateWork<'a> {
    videos: &'a Videos,
    task: &'a chaya_core::download::manager::Task,
    source: &'a chaya_core::subtitles::Track,
    service: &'static Service,
    named: &'static str,
    model: &'a str,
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
        self.ask_for_pipeline_inner(app, id, from, to, into, pipeline_token)
    }

    #[cfg(test)]
    pub(crate) fn ask_for_pipeline_with(
        &self,
        sink: &impl TranslateSink,
        id: u64,
        from: Option<String>,
        to: String,
        into: String,
        pipeline_token: Option<RunToken>,
    ) -> Result<(), String> {
        self.ask_for_pipeline_inner(sink, id, from, to, into, pipeline_token)
    }

    fn ask_for_pipeline_inner(
        &self,
        sink: &impl TranslateSink,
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
            sink.emit_translate(waiting_view);
            self.wake.notify_one();
        }
        Ok(())
    }

    /// Stops translating download `id`, or removes it from the queue. Keeps `latest_token` so partial progress is
    /// persisted on manual stop. Returns the stopped job's pipeline stage token, if any.
    pub(crate) fn stop_for(&self, app: &AppHandle, id: u64) -> Option<RunToken> {
        self.stop_for_with(app, id)
    }

    pub(crate) fn stop_for_with(&self, sink: &impl TranslateSink, id: u64) -> Option<RunToken> {
        let outcome = lock(&self.jobs).stop(id);
        self.apply_stop(sink, id, outcome)
    }

    /// Stops translating download `id` and forgets its `latest_token` so an unwinding run cannot recreate
    /// `videos/{id}.translations.json` or write `.srt` files after download removal.
    pub(crate) fn forget_for(&self, app: &AppHandle, id: u64) -> Option<RunToken> {
        self.forget_for_with(app, id)
    }

    pub(crate) fn forget_for_with(&self, sink: &impl TranslateSink, id: u64) -> Option<RunToken> {
        let outcome = lock(&self.jobs).stop_and_forget(id);
        self.apply_stop(sink, id, outcome)
    }

    fn apply_stop(
        &self,
        sink: &impl TranslateSink,
        id: u64,
        outcome: StopOutcome<Wanted, watch::Sender<bool>>,
    ) -> Option<RunToken> {
        match outcome {
            StopOutcome::StoppedRunning { payload, stop, .. } => {
                let _ = stop.send(true);
                sink.emit_translate(TranslateView { id, state: "stopped", ..TranslateView::default() });
                payload.pipeline_token
            }
            StopOutcome::RemovedQueued { payload, .. } => {
                sink.emit_translate(TranslateView { id, state: "stopped", ..TranslateView::default() });
                payload.pipeline_token
            }
            StopOutcome::ClearedView => {
                sink.emit_translate(TranslateView { id, state: "stopped", ..TranslateView::default() });
                None
            }
            StopOutcome::Idle => None,
        }
    }

    fn show_if_current(&self, sink: &impl TranslateSink, token: RunToken, view: TranslateView) {
        if lock(&self.jobs).update_view(view.id, token, view.clone()) {
            sink.emit_translate(view);
        }
    }

    fn finish_job_with(
        &self,
        sink: &impl TranslateSink,
        wanted: &Wanted,
        token: RunToken,
        result: Result<TranslateView, (TranslateError, String)>,
    ) {
        let base = TranslateView { id: wanted.id, language: wanted.to.clone(), ..TranslateView::default() };
        match result {
            Ok(view) => {
                let done_view = TranslateView { state: "done", ..view };
                let finished = lock(&self.jobs).finish(wanted.id, token, Some(done_view.clone()));
                if let Some(finished) = finished {
                    sink.emit_translate(done_view);
                    sink.on_translate_finished(wanted.id, finished.pipeline_token, "done", None);
                }
            }
            Err((TranslateError::Stopped, _)) => {
                let finished = lock(&self.jobs).finish(wanted.id, token, None);
                if let Some(finished) = finished {
                    sink.emit_translate(TranslateView { state: "stopped", ..base });
                    sink.on_translate_finished(wanted.id, finished.pipeline_token, "stopped", None);
                }
            }
            Err((_, message)) => {
                let failed_view = TranslateView { state: "failed", message: Some(message.clone()), ..base };
                let finished = lock(&self.jobs).finish(wanted.id, token, Some(failed_view.clone()));
                if let Some(finished) = finished {
                    sink.emit_translate(failed_view);
                    sink.on_translate_finished(wanted.id, finished.pipeline_token, "failed", Some(message));
                }
            }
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
            let result = translating.translate(&app, &wanted, token, &stop).await;
            translating.finish_job_with(&app, &wanted, token, result);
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
        let videos = app.state::<Videos>();
        let ctx = TranslateWork {
            videos: videos.inner(),
            task: &work.task,
            source: &work.source,
            service: work.service,
            named: work.named,
            model: &work.model,
        };
        self.translate_with(app, &ctx, wanted, token, stop, &work.endpoint).await
    }

    async fn translate_with(
        &self,
        sink: &impl TranslateSink,
        work: &TranslateWork<'_>,
        wanted: &Wanted,
        token: RunToken,
        stop: &watch::Receiver<bool>,
        translator: &impl BatchTranslator,
    ) -> Result<TranslateView, (TranslateError, String)> {
        let failed = |message: &str| (TranslateError::Incomplete(0), message.to_string());
        let texts: Vec<String> = work.source.lines.iter().map(|l| l.text.clone()).collect();

        let label = label(work.service, work.model);
        let same = |t: &Translation| t.from == wanted.from && t.to == wanted.to && t.model == label;
        let kept = work.videos.load_translations(wanted.id).into_iter().find(same);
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
        self.show_if_current(sink, token, view(&translation.lines));

        let job = Job { title: &work.task.title, lines: &texts, into: &wanted.into, model: work.model.trim() };
        let mut lines = std::mem::take(&mut translation.lines);
        let result = translator
            .run(&job, &mut lines, stop, &mut |done| {
                if lock(&self.jobs).is_current(wanted.id, token) {
                    let _ =
                        work.videos.translated(wanted.id, &Translation { lines: done.to_vec(), ..translation.clone() });
                    self.show_if_current(sink, token, view(done));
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
            let _ = work.videos.translated(wanted.id, &translation);
        }
        result.map_err(|error| {
            let message = error.message(work.named);
            (error, message)
        })?;
        if !lock(&self.jobs).is_current(wanted.id, token) {
            return Err((TranslateError::Stopped, String::new()));
        }

        save(work.videos, wanted.id, &work.task.path, work.task.is_own(), &work.source.lines, &translation)
            .map_err(|message| failed(&message))?;
        Ok(view(&translation.lines))
    }

    #[cfg(test)]
    pub(crate) fn start_next_for_test(&self) -> Option<(u64, RunToken, watch::Receiver<bool>)> {
        lock(&self.jobs).start_next(|| watch::channel(false)).map(|(queued, rx)| (queued.id, queued.token, rx))
    }

    #[cfg(test)]
    pub(crate) fn has_view_for_test(&self, id: u64) -> bool {
        lock(&self.jobs).view(id).is_some()
    }

    #[cfg(test)]
    pub(crate) fn can_persist_on_cancel_for_test(&self, id: u64, token: RunToken) -> bool {
        lock(&self.jobs).can_persist_on_cancel(id, token)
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

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use chaya_core::ai;
    use chaya_core::download::http::Source;
    use chaya_core::download::manager::{Kind, Task};
    use chaya_core::jobs::{PipelineRuns, PipelineStageKind, PipelineStart};
    use chaya_core::subtitles::Track;

    use super::*;

    struct TestDir(PathBuf);

    impl TestDir {
        fn new(label: &str) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-translate-test-{label}-{}-{n}", std::process::id()));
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
    struct FinishedTranslate {
        id: u64,
        token: Option<RunToken>,
        state: String,
        message: Option<String>,
    }

    #[derive(Default)]
    struct FakeSink {
        events: Mutex<Vec<TranslateView>>,
        finished: Mutex<Vec<FinishedTranslate>>,
    }

    impl TranslateSink for FakeSink {
        fn emit_translate(&self, view: TranslateView) {
            lock(&self.events).push(view);
        }

        fn on_translate_finished(&self, id: u64, token: Option<RunToken>, state: &str, message: Option<String>) {
            lock(&self.finished).push(FinishedTranslate { id, token, state: state.to_string(), message });
        }
    }

    fn sample_pipeline_token(id: u64) -> RunToken {
        let mut runs = PipelineRuns::default();
        match runs.begin(id, PipelineStageKind::Translating) {
            PipelineStart::Started(token) => token,
            PipelineStart::AlreadyActive(_) => unreachable!("fresh PipelineRuns must issue a token"),
        }
    }

    fn make_task(id: u64, path: PathBuf, own: bool) -> Task {
        let url = if own { format!("file:///{}", path.display()) } else { "https://example.com/v.mp4".into() };
        Task {
            id,
            title: format!("Video {id}"),
            page_url: String::new(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            path,
            source: Source { url, ..Source::default() },
            thumbnail: None,
            group: None,
            state: TaskState::Completed,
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

    fn sample_lines() -> Vec<Line> {
        vec![Line { start: 0, end: 1500, text: "Hello".into() }, Line { start: 1500, end: 3000, text: "World".into() }]
    }

    #[test]
    fn ask_validates_language_rejects_same_language_and_deduplicates_active_video() {
        let translating = Translating::default();
        let sink = FakeSink::default();

        assert_eq!(
            translating.ask_for_pipeline_with(&sink, 1, Some("en".into()), "???".into(), "Bad".into(), None),
            Err("Chaya doesn't know that language.".into())
        );
        assert_eq!(
            translating.ask_for_pipeline_with(&sink, 1, Some("en".into()), "en".into(), "English".into(), None),
            Err("These subtitles are already in that language.".into())
        );
        assert!(lock(&sink.events).is_empty());

        let token = sample_pipeline_token(1);
        translating.ask_for_pipeline_with(&sink, 1, Some("en".into()), "es".into(), "Spanish".into(), None).unwrap();
        // Second request for the same video is deduplicated and attaches the pipeline token.
        translating
            .ask_for_pipeline_with(&sink, 1, Some("en".into()), "es".into(), "Spanish".into(), Some(token))
            .unwrap();

        let events = lock(&sink.events);
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].id, 1);
        assert_eq!(events[0].state, "waiting");
        assert_eq!(events[0].language, "es");
        drop(events);

        assert_eq!(translating.stop_for_with(&sink, 1), Some(token));
    }

    #[test]
    fn stop_for_cancels_queued_and_running_jobs_and_suppresses_stale_completion() {
        tauri::async_runtime::block_on(async {
            let translating = Translating::default();
            let sink = FakeSink::default();
            let t1 = sample_pipeline_token(1);
            let t2 = sample_pipeline_token(2);

            translating
                .ask_for_pipeline_with(&sink, 1, Some("en".into()), "es".into(), "Spanish".into(), Some(t1))
                .unwrap();
            translating
                .ask_for_pipeline_with(&sink, 2, Some("en".into()), "fr".into(), "French".into(), Some(t2))
                .unwrap();

            let (queued, mut stop_rx) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
            assert_eq!(queued.id, 1);

            // Cancel queued job 2 before it ever starts.
            assert_eq!(translating.stop_for_with(&sink, 2), Some(t2));

            let started = Notify::new();
            let worker = async {
                started.notify_one();
                stop_rx.changed().await.unwrap();
                assert!(*stop_rx.borrow(), "stop_for must signal running translation to stop");
                translating.finish_job_with(
                    &sink,
                    &queued.payload,
                    queued.token,
                    Err((TranslateError::Stopped, String::new())),
                );
            };
            let controller = async {
                started.notified().await;
                assert_eq!(translating.stop_for_with(&sink, 1), Some(t1));
            };
            tokio::join!(worker, controller);

            // Neither job remains queued and unwinding job 1 did not emit a duplicate event or notify pipeline.
            assert!(lock(&translating.jobs).start_next(|| watch::channel(false)).is_none());
            assert!(lock(&sink.finished).is_empty());
            let stopped_ids: Vec<u64> =
                lock(&sink.events).iter().filter(|e| e.state == "stopped").map(|e| e.id).collect();
            assert_eq!(stopped_ids, vec![2, 1]);
        });
    }

    #[test]
    fn worker_dispatches_done_and_failed_to_sink_and_pipeline() {
        let translating = Translating::default();
        let sink = FakeSink::default();
        let t1 = sample_pipeline_token(1);
        let t2 = sample_pipeline_token(2);

        translating
            .ask_for_pipeline_with(&sink, 1, Some("en".into()), "es".into(), "Spanish".into(), Some(t1))
            .unwrap();
        translating.ask_for_pipeline_with(&sink, 2, Some("en".into()), "fr".into(), "French".into(), Some(t2)).unwrap();

        let (q1, _s1) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
        translating.finish_job_with(
            &sink,
            &q1.payload,
            q1.token,
            Ok(TranslateView { id: 1, done: 2, total: 2, language: "es".into(), ..TranslateView::default() }),
        );

        let (q2, _s2) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
        translating.finish_job_with(
            &sink,
            &q2.payload,
            q2.token,
            Err((TranslateError::Incomplete(1), "model stopped early".into())),
        );

        let finished = lock(&sink.finished);
        assert_eq!(finished.len(), 2);
        assert_eq!(finished[0], FinishedTranslate { id: 1, token: Some(t1), state: "done".into(), message: None });
        assert_eq!(
            finished[1],
            FinishedTranslate {
                id: 2,
                token: Some(t2),
                state: "failed".into(),
                message: Some("model stopped early".into()),
            }
        );
    }

    struct PartialThenStop<'a> {
        started: &'a Notify,
    }

    impl BatchTranslator for PartialThenStop<'_> {
        async fn run(
            &self,
            job: &Job<'_>,
            lines: &mut Vec<Option<String>>,
            stop: &watch::Receiver<bool>,
            on_batch: &mut (impl FnMut(&[Option<String>]) + Send),
        ) -> Result<(), TranslateError> {
            if lines.is_empty() {
                lines.resize(job.lines.len(), None);
            }
            lines[0] = Some("Hola".into());
            on_batch(lines);
            let mut stop = stop.clone();
            self.started.notify_one();
            stop.changed().await.unwrap();
            Err(TranslateError::Stopped)
        }
    }

    struct ResumeRemaining;

    impl BatchTranslator for ResumeRemaining {
        async fn run(
            &self,
            _job: &Job<'_>,
            lines: &mut Vec<Option<String>>,
            _stop: &watch::Receiver<bool>,
            on_batch: &mut (impl FnMut(&[Option<String>]) + Send),
        ) -> Result<(), TranslateError> {
            assert_eq!(lines.as_slice(), &[Some("Hola".to_string()), None], "must resume from kept partial lines");
            lines[1] = Some("Mundo".into());
            on_batch(lines);
            Ok(())
        }
    }

    #[test]
    fn partial_batch_is_persisted_on_cancel_and_resumed_on_next_run() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("partial-resume");
            let videos = Videos::in_folder(dir.0.join("videos"));
            let video_path = dir.0.join("clip.mp4");
            let task = make_task(7, video_path.clone(), false);
            let source = Track { language: Some("en".into()), lines: sample_lines(), spans: Vec::new() };
            let service = ai::find("ollama").unwrap();
            let ctx = TranslateWork {
                videos: &videos,
                task: &task,
                source: &source,
                service,
                named: "Ollama",
                model: "llama3",
            };

            let translating = Translating::default();
            let sink = FakeSink::default();

            // Run 1: translates line 0, persists partial batch, then is stopped.
            translating
                .ask_for_pipeline_with(&sink, 7, Some("en".into()), "es".into(), "Spanish".into(), None)
                .unwrap();
            let (q1, stop1) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
            let started = Notify::new();
            let run1 = async {
                let res = translating
                    .translate_with(&sink, &ctx, &q1.payload, q1.token, &stop1, &PartialThenStop { started: &started })
                    .await;
                assert!(matches!(res, Err((TranslateError::Stopped, _))));
                translating.finish_job_with(&sink, &q1.payload, q1.token, res);
            };
            let cancel1 = async {
                started.notified().await;
                translating.stop_for_with(&sink, 7);
            };
            tokio::join!(run1, cancel1);

            let saved_partial = videos.load_translations(7);
            assert_eq!(saved_partial.len(), 1);
            assert_eq!(saved_partial[0].lines, vec![Some("Hola".into()), None]);
            assert!(!saved_partial[0].in_file);

            // Run 2: resumes from kept partial translation, completes line 1, and writes clip.es.srt.
            translating
                .ask_for_pipeline_with(&sink, 7, Some("en".into()), "es".into(), "Spanish".into(), None)
                .unwrap();
            let (q2, stop2) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
            let res2 = translating.translate_with(&sink, &ctx, &q2.payload, q2.token, &stop2, &ResumeRemaining).await;
            let done_view = res2.as_ref().unwrap().clone();
            assert_eq!(done_view.done, 2);
            assert_eq!(done_view.total, 2);
            translating.finish_job_with(&sink, &q2.payload, q2.token, res2);

            let srt_path = subtitles::file_for(&video_path, "es");
            let srt = std::fs::read_to_string(&srt_path).unwrap();
            assert!(srt.contains("Hola"));
            assert!(srt.contains("Mundo"));
            assert!(videos.load_translations(7)[0].in_file);
        });
    }

    #[test]
    fn forget_for_stops_active_translation_without_recreating_metadata_after_videos_forget() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("forget-active");
            let videos_dir = dir.0.join("videos");
            let videos = Videos::in_folder(videos_dir.clone());
            let video_path = dir.0.join("clip.mp4");
            let task = make_task(14, video_path.clone(), false);
            let source = Track { language: Some("en".into()), lines: sample_lines(), spans: Vec::new() };
            let service = ai::find("ollama").unwrap();
            let ctx = TranslateWork {
                videos: &videos,
                task: &task,
                source: &source,
                service,
                named: "Ollama",
                model: "llama3",
            };

            let translating = Translating::default();
            let sink = FakeSink::default();

            translating
                .ask_for_pipeline_with(&sink, 14, Some("en".into()), "es".into(), "Spanish".into(), None)
                .unwrap();
            let (q1, stop1) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
            let started = Notify::new();

            let worker = async {
                let res = translating
                    .translate_with(&sink, &ctx, &q1.payload, q1.token, &stop1, &PartialThenStop { started: &started })
                    .await;
                assert!(matches!(res, Err((TranslateError::Stopped, _))));
                translating.finish_job_with(&sink, &q1.payload, q1.token, res);
            };
            let remover = async {
                started.notified().await;
                // Simulate download removal: forget translation job, then forget video metadata.
                translating.forget_for_with(&sink, 14);
                videos.forget(14);
            };
            tokio::join!(worker, remover);

            assert!(videos.load_translations(14).is_empty(), "unwinding run must not recreate translations");
            assert!(!videos_dir.join("14.translations.json").exists());
            assert!(!videos_dir.join("14.json").exists());
            assert!(!subtitles::file_for(&video_path, "es").exists());
        });
    }

    #[test]
    fn forget_for_after_manual_stop_before_unwind_blocks_metadata_resurrection() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("forget-after-stop");
            let videos_dir = dir.0.join("videos");
            let videos = Videos::in_folder(videos_dir.clone());
            let video_path = dir.0.join("clip.mp4");
            let task = make_task(15, video_path.clone(), false);
            let source = Track { language: Some("en".into()), lines: sample_lines(), spans: Vec::new() };
            let service = ai::find("ollama").unwrap();
            let ctx = TranslateWork {
                videos: &videos,
                task: &task,
                source: &source,
                service,
                named: "Ollama",
                model: "llama3",
            };

            let translating = Translating::default();
            let sink = FakeSink::default();

            translating
                .ask_for_pipeline_with(&sink, 15, Some("en".into()), "es".into(), "Spanish".into(), None)
                .unwrap();
            let (q1, stop1) = lock(&translating.jobs).start_next(|| watch::channel(false)).unwrap();
            let started = Notify::new();

            let worker = async {
                let res = translating
                    .translate_with(&sink, &ctx, &q1.payload, q1.token, &stop1, &PartialThenStop { started: &started })
                    .await;
                assert!(matches!(res, Err((TranslateError::Stopped, _))));
                translating.finish_job_with(&sink, &q1.payload, q1.token, res);
            };
            let controller = async {
                started.notified().await;
                // First a manual stop, then download removal before the worker unwinds.
                translating.stop_for_with(&sink, 15);
                translating.forget_for_with(&sink, 15);
                videos.forget(15);
            };
            tokio::join!(worker, controller);

            assert!(videos.load_translations(15).is_empty());
            assert!(!videos_dir.join("15.translations.json").exists());
            assert!(!subtitles::file_for(&video_path, "es").exists());
        });
    }

    #[test]
    fn save_writes_srt_protects_own_video_subtitles_and_rejects_incomplete() {
        let dir = TestDir::new("save");
        let videos = Videos::in_folder(dir.0.join("videos"));
        let video_path = dir.0.join("own.mp4");
        let lines = sample_lines();

        let partial = Translation {
            from: Some("en".into()),
            to: "es".into(),
            model: "Ollama · llama3".into(),
            made: 1,
            lines: vec![Some("Hola".into()), None],
            in_file: false,
        };
        assert!(save(&videos, 9, &video_path, true, &lines, &partial).is_err());

        let whole = Translation { lines: vec![Some("Hola".into()), Some("Mundo".into())], ..partial };
        videos.translated(9, &whole).unwrap();

        // Pre-existing user subtitle file next to own video must not be overwritten.
        let srt_path = subtitles::file_for(&video_path, "es");
        std::fs::write(&srt_path, "user subtitles").unwrap();
        let err = save(&videos, 9, &video_path, true, &lines, &whole).unwrap_err();
        assert!(err.contains("Chaya didn't make"), "unexpected error: {err}");
        assert_eq!(std::fs::read_to_string(&srt_path).unwrap(), "user subtitles");

        // Once removed, Chaya writes the SRT and records ownership so subsequent saves succeed.
        std::fs::remove_file(&srt_path).unwrap();
        save(&videos, 9, &video_path, true, &lines, &whole).unwrap();
        let written = std::fs::read_to_string(&srt_path).unwrap();
        assert!(written.contains("00:00:00,000 --> 00:00:01,500"));
        assert!(written.contains("Hola"));
        assert!(written.contains("Mundo"));
        assert!(videos.load_translations(9)[0].in_file);

        // Chaya can overwrite the subtitle file it previously wrote itself.
        save(&videos, 9, &video_path, true, &lines, &whole).unwrap();
    }
}

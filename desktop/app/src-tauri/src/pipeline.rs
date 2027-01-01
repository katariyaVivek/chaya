//! Per-item subtitle pipeline coordinator for Chaya for Windows: listens for completed video downloads, checks for
//! existing subtitles, queues `Speaking` and `Translating` in order, resumes unfinished pipelines on startup, and
//! keeps the window updated via `pipeline` events.

use std::sync::Mutex;

use chaya_core::download::manager::{Kind, State as TaskState, Task};
use chaya_core::jobs::{PipelineRuns, PipelineStageKind, PipelineStart, RunToken};
use chaya_core::pipeline::{next_action_for_video, PipelineAction, PipelineStage, SubtitlePipeline};
use chaya_core::video::Videos;
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter, Manager, State};

use crate::speech::Speaking;
use crate::translate::Translating;
use crate::{lock, Downloads};

/// Paste-time subtitle choices sent from the window when saving a video.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitlePlanInput {
    #[serde(default)]
    pub make_subtitles: bool,
    #[serde(default)]
    pub target_language: Option<String>,
}

impl SubtitlePlanInput {
    pub fn into_pipeline(self) -> SubtitlePipeline {
        SubtitlePipeline::new(self.make_subtitles, self.target_language)
    }
}

/// A video's current subtitle pipeline state, as the window displays it on Library rows.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PipelineView {
    pub id: u64,
    pub make_subtitles: bool,
    pub target_language: Option<String>,
    pub stage: PipelineStage,
    pub error: Option<String>,
}

impl PipelineView {
    fn from_plan(id: u64, plan: &SubtitlePipeline) -> PipelineView {
        PipelineView {
            id,
            make_subtitles: plan.make_subtitles,
            target_language: plan.target_language.clone(),
            stage: plan.stage,
            error: plan.error.clone(),
        }
    }
}

/// Host seam decoupling `Pipeline` orchestration from `tauri::AppHandle` so lifecycle tests run without a window.
pub(crate) trait PipelineHost {
    fn videos(&self) -> &Videos;
    fn task(&self, id: u64) -> Option<Task>;
    fn tasks(&self) -> Vec<Task>;
    fn emit_pipeline(&self, view: PipelineView);
    fn queue_speech(&self, id: u64, token: Option<RunToken>);
    fn on_downloaded_without_plan(&self, task: &Task);
    fn queue_translate(
        &self,
        id: u64,
        from: Option<String>,
        to: String,
        into: String,
        token: Option<RunToken>,
    ) -> Result<(), String>;
    fn stop_speech(&self, id: u64);
    fn stop_translate(&self, id: u64);
    fn forget_translate(&self, id: u64);
}

impl PipelineHost for AppHandle {
    fn videos(&self) -> &Videos {
        self.state::<Videos>().inner()
    }

    fn task(&self, id: u64) -> Option<Task> {
        self.state::<Downloads>().manager.get(id)
    }

    fn tasks(&self) -> Vec<Task> {
        self.state::<Downloads>().manager.list()
    }

    fn emit_pipeline(&self, view: PipelineView) {
        let _ = self.emit("pipeline", view);
    }

    fn queue_speech(&self, id: u64, token: Option<RunToken>) {
        self.state::<Speaking>().ask_for(self, id, token);
    }

    fn on_downloaded_without_plan(&self, task: &Task) {
        self.state::<Speaking>().downloaded(self, task);
    }

    fn queue_translate(
        &self,
        id: u64,
        from: Option<String>,
        to: String,
        into: String,
        token: Option<RunToken>,
    ) -> Result<(), String> {
        self.state::<Translating>().ask_for_pipeline(self, id, from, to, into, token)
    }

    fn stop_speech(&self, id: u64) {
        self.state::<Speaking>().stop_for(self, id);
    }

    fn stop_translate(&self, id: u64) {
        self.state::<Translating>().stop_for(self, id);
    }

    fn forget_translate(&self, id: u64) {
        self.state::<Translating>().forget_for(self, id);
    }
}

/// Coordinates persisted per-item subtitle pipelines across download completion, transcription, and translation.
#[derive(Default)]
pub struct Pipeline {
    runs: Mutex<PipelineRuns>,
}

impl Pipeline {
    /// Emits the current persisted pipeline state for download `id` to the window.
    fn emit(&self, host: &impl PipelineHost, id: u64, plan: &SubtitlePipeline) {
        host.emit_pipeline(PipelineView::from_plan(id, plan));
    }

    /// Updates download `id`'s persisted stage and notifies the window.
    fn set_stage(&self, host: &impl PipelineHost, id: u64, stage: PipelineStage, error: Option<String>) {
        let videos = host.videos();
        let _ = videos.set_pipeline_stage(id, stage, error);
        if let Some(plan) = videos.load_metadata(id).pipeline {
            self.emit(host, id, &plan);
        }
    }

    /// Called once a completed download's site subtitles have settled (either saved, failed, or none offered).
    /// Only acts on completed video downloads (never local imports, audio-only files, images, or archives).
    pub fn on_subtitles_settled(&self, app: &AppHandle, task: &Task) {
        self.on_subtitles_settled_with(app, task);
    }

    fn on_subtitles_settled_with(&self, host: &impl PipelineHost, task: &Task) {
        if task.kind != Kind::Video || task.is_own() || task.state != TaskState::Completed {
            return;
        }
        let videos = host.videos();
        if let Some(plan) = videos.load_metadata(task.id).pipeline {
            self.advance(host, task, &plan);
        } else {
            // No per-link plan saved (e.g. copied-link shortcut or older download): preserve `every_download`.
            host.on_downloaded_without_plan(task);
        }
    }

    /// Resumes any persisted pipelines whose downloads already completed before an app restart.
    pub fn restore(&self, app: &AppHandle) {
        self.restore_with(app);
    }

    fn restore_with(&self, host: &impl PipelineHost) {
        let videos = host.videos();
        for task in host.tasks() {
            if task.kind != Kind::Video || task.is_own() || task.state != TaskState::Completed {
                continue;
            }
            if let Some(plan) = videos.load_metadata(task.id).pipeline {
                if plan.stage.is_active() {
                    self.advance(host, &task, &plan);
                }
            }
        }
    }

    /// Clears any active stage token for `id` and marks its pipeline `Done`.
    fn stop(&self, host: &impl PipelineHost, id: u64) {
        lock(&self.runs).clear(id);
        self.set_stage(host, id, PipelineStage::Done, None);
    }

    /// Stops any active subtitle pipeline stage and signals both workers to cancel `id`, keeping partial translation
    /// progress for manual stops.
    pub(crate) fn stop_all(&self, host: &impl PipelineHost, id: u64) {
        self.stop(host, id);
        host.stop_speech(id);
        host.stop_translate(id);
    }

    /// Stops any active subtitle pipeline stage and both workers for download teardown, forgetting translation
    /// `latest_token` so unwinding jobs cannot recreate `videos/{id}.*` metadata after `videos.forget(id)`.
    pub(crate) fn forget_all(&self, host: &impl PipelineHost, id: u64) {
        self.stop(host, id);
        host.stop_speech(id);
        host.forget_translate(id);
    }

    /// Retries a failed subtitle pipeline for download `id` from the next unfinished stage.
    fn retry_with(&self, host: &impl PipelineHost, id: u64) {
        let Some(task) = host.task(id).filter(|t| t.state == TaskState::Completed) else { return };
        let videos = host.videos();
        let Some(mut plan) = videos.load_metadata(id).pipeline else { return };
        if !plan.has_work() {
            return;
        }
        lock(&self.runs).clear(id);
        plan.stage = PipelineStage::Pending;
        plan.error = None;
        let _ = videos.set_pipeline(id, Some(plan.clone()));
        self.emit(host, id, &plan);
        self.advance(host, &task, &plan);
    }

    /// Evaluates `plan` against the subtitle files next to `task` and queues the next stage.
    fn advance(&self, host: &impl PipelineHost, task: &Task, plan: &SubtitlePipeline) {
        match next_action_for_video(plan, &task.path) {
            PipelineAction::None => {}
            PipelineAction::Transcribe => {
                let PipelineStart::Started(token) = lock(&self.runs).begin(task.id, PipelineStageKind::Transcribing)
                else {
                    return;
                };
                self.set_stage(host, task.id, PipelineStage::Transcribing, None);
                host.queue_speech(task.id, Some(token));
            }
            PipelineAction::Translate { from, to } => {
                let PipelineStart::Started(token) = lock(&self.runs).begin(task.id, PipelineStageKind::Translating)
                else {
                    return;
                };
                self.set_stage(host, task.id, PipelineStage::Translating, None);
                let into = language_name(&to);
                if let Err(message) = host.queue_translate(task.id, from, to, into, Some(token)) {
                    lock(&self.runs).finish(task.id, PipelineStageKind::Translating, Some(token));
                    self.set_stage(host, task.id, PipelineStage::Failed, Some(message));
                }
            }
            PipelineAction::Complete => {
                lock(&self.runs).clear(task.id);
                self.set_stage(host, task.id, PipelineStage::Done, None);
            }
            PipelineAction::Fail(message) => {
                lock(&self.runs).clear(task.id);
                self.set_stage(host, task.id, PipelineStage::Failed, Some(message));
            }
        }
    }

    /// Called by `Speaking` when a transcription job finishes, fails, or is stopped.
    pub fn on_speech_finished(
        &self,
        app: &AppHandle,
        id: u64,
        token: Option<RunToken>,
        state: &str,
        message: Option<String>,
    ) {
        self.on_speech_finished_with(app, id, token, state, message);
    }

    fn on_speech_finished_with(
        &self,
        host: &impl PipelineHost,
        id: u64,
        token: Option<RunToken>,
        state: &str,
        message: Option<String>,
    ) {
        if !lock(&self.runs).finish(id, PipelineStageKind::Transcribing, token) {
            return;
        }
        let videos = host.videos();
        let Some(plan) = videos.load_metadata(id).pipeline else { return };
        if !plan.stage.is_active() {
            return;
        }
        match state {
            "done" => {
                if let Some(task) = host.task(id) {
                    self.advance(host, &task, &plan);
                }
            }
            "stopped" => {
                self.set_stage(host, id, PipelineStage::Done, None);
            }
            "failed" => {
                let err = message.unwrap_or_else(|| "Subtitles couldn't be made.".to_string());
                self.set_stage(host, id, PipelineStage::Failed, Some(err));
            }
            _ => {}
        }
    }

    /// Called by `Translating` when a translation job finishes, fails, or is stopped.
    pub fn on_translate_finished(
        &self,
        app: &AppHandle,
        id: u64,
        token: Option<RunToken>,
        state: &str,
        message: Option<String>,
    ) {
        self.on_translate_finished_with(app, id, token, state, message);
    }

    fn on_translate_finished_with(
        &self,
        host: &impl PipelineHost,
        id: u64,
        token: Option<RunToken>,
        state: &str,
        message: Option<String>,
    ) {
        if !lock(&self.runs).finish(id, PipelineStageKind::Translating, token) {
            return;
        }
        let videos = host.videos();
        let Some(plan) = videos.load_metadata(id).pipeline else { return };
        if !plan.stage.is_active() {
            return;
        }
        match state {
            "done" | "stopped" => {
                self.set_stage(host, id, PipelineStage::Done, None);
            }
            "failed" => {
                let err = message.unwrap_or_else(|| "The translation couldn't be finished.".to_string());
                self.set_stage(host, id, PipelineStage::Failed, Some(err));
            }
            _ => {}
        }
    }
}

fn pipeline_views(tasks: Vec<Task>, videos: &Videos) -> Vec<PipelineView> {
    tasks
        .into_iter()
        .filter_map(|task| {
            let plan = videos.load_metadata(task.id).pipeline?;
            if plan.has_work() {
                Some(PipelineView::from_plan(task.id, &plan))
            } else {
                None
            }
        })
        .collect()
}

/// Returns every video's persisted pipeline state (for active or failed rows when the window opens).
#[tauri::command]
pub fn pipeline_status(downloads: State<'_, Downloads>, videos: State<'_, Videos>) -> Vec<PipelineView> {
    pipeline_views(downloads.manager.list(), videos.inner())
}

/// Stops any active subtitle pipeline stage (speech recognition or translation) for download `id`.
#[tauri::command]
pub fn stop_pipeline(
    id: u64,
    app: AppHandle,
    pipeline: State<'_, Pipeline>,
    _speaking: State<'_, Speaking>,
    _translating: State<'_, Translating>,
) {
    pipeline.stop_all(&app, id);
}

/// Retries a failed subtitle pipeline for download `id` from the next unfinished stage.
#[tauri::command]
pub fn retry_pipeline(
    id: u64,
    app: AppHandle,
    pipeline: State<'_, Pipeline>,
    _downloads: State<'_, Downloads>,
    _videos: State<'_, Videos>,
) {
    pipeline.retry_with(&app, id);
}

/// English display name of a language tag for the translation prompt.
fn language_name(code: &str) -> String {
    match code.split('-').next().unwrap_or(code).to_ascii_lowercase().as_str() {
        "en" => "English",
        "es" => "Spanish",
        "hi" => "Hindi",
        "ar" => "Arabic",
        "fr" => "French",
        "pt" => "Portuguese",
        "bn" => "Bengali",
        "ru" => "Russian",
        "ja" => "Japanese",
        "de" => "German",
        "zh" => "Chinese",
        "ko" => "Korean",
        "it" => "Italian",
        "tr" => "Turkish",
        "vi" => "Vietnamese",
        "id" => "Indonesian",
        "ur" => "Urdu",
        "fa" => "Persian",
        "pl" => "Polish",
        "nl" => "Dutch",
        "uk" => "Ukrainian",
        "th" => "Thai",
        "sv" => "Swedish",
        "el" => "Greek",
        "he" => "Hebrew",
        "ro" => "Romanian",
        "cs" => "Czech",
        "hu" => "Hungarian",
        "ta" => "Tamil",
        "te" => "Telugu",
        "mr" => "Marathi",
        "gu" => "Gujarati",
        "pa" => "Punjabi",
        "ml" => "Malayalam",
        "kn" => "Kannada",
        "sw" => "Swahili",
        _ => code,
    }
    .to_string()
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU64, Ordering};

    use chaya_core::download::http::Source;

    use super::*;

    struct TestDir(PathBuf);

    impl TestDir {
        fn new(label: &str) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-pipeline-test-{label}-{}-{n}", std::process::id()));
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

    fn write_srt(video_path: &Path, lang: &str) {
        let srt = chaya_core::subtitles::file_for(video_path, lang);
        std::fs::write(srt, "1\n00:00:00,000 --> 00:00:01,000\nHello\n").unwrap();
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

    #[derive(Debug, PartialEq, Eq)]
    struct TranslateRequest {
        id: u64,
        from: Option<String>,
        to: String,
        into: String,
        token: Option<RunToken>,
    }

    struct FakeHost {
        videos: Videos,
        tasks: Mutex<HashMap<u64, Task>>,
        events: Mutex<Vec<PipelineView>>,
        speech_queued: Mutex<Vec<(u64, Option<RunToken>)>>,
        fallback_downloaded: Mutex<Vec<u64>>,
        translate_queued: Mutex<Vec<TranslateRequest>>,
        translate_error: Mutex<Option<String>>,
        speech_stopped: Mutex<Vec<u64>>,
        translate_stopped: Mutex<Vec<u64>>,
        translate_forgotten: Mutex<Vec<u64>>,
    }

    impl FakeHost {
        fn new(dir: &Path) -> Self {
            Self {
                videos: Videos::in_folder(dir.join("videos")),
                tasks: Mutex::default(),
                events: Mutex::default(),
                speech_queued: Mutex::default(),
                fallback_downloaded: Mutex::default(),
                translate_queued: Mutex::default(),
                translate_error: Mutex::default(),
                speech_stopped: Mutex::default(),
                translate_stopped: Mutex::default(),
                translate_forgotten: Mutex::default(),
            }
        }

        fn insert_task(&self, task: Task) {
            lock(&self.tasks).insert(task.id, task);
        }

        fn set_plan(&self, id: u64, plan: SubtitlePipeline) {
            self.videos.set_pipeline(id, Some(plan)).unwrap();
        }
    }

    impl PipelineHost for FakeHost {
        fn videos(&self) -> &Videos {
            &self.videos
        }

        fn task(&self, id: u64) -> Option<Task> {
            lock(&self.tasks).get(&id).cloned()
        }

        fn tasks(&self) -> Vec<Task> {
            let mut list: Vec<Task> = lock(&self.tasks).values().cloned().collect();
            list.sort_by_key(|t| t.id);
            list
        }

        fn emit_pipeline(&self, view: PipelineView) {
            lock(&self.events).push(view);
        }

        fn queue_speech(&self, id: u64, token: Option<RunToken>) {
            lock(&self.speech_queued).push((id, token));
        }

        fn on_downloaded_without_plan(&self, task: &Task) {
            lock(&self.fallback_downloaded).push(task.id);
        }

        fn queue_translate(
            &self,
            id: u64,
            from: Option<String>,
            to: String,
            into: String,
            token: Option<RunToken>,
        ) -> Result<(), String> {
            if let Some(err) = lock(&self.translate_error).clone() {
                return Err(err);
            }
            lock(&self.translate_queued).push(TranslateRequest { id, from, to, into, token });
            Ok(())
        }

        fn stop_speech(&self, id: u64) {
            lock(&self.speech_stopped).push(id);
        }

        fn stop_translate(&self, id: u64) {
            lock(&self.translate_stopped).push(id);
        }

        fn forget_translate(&self, id: u64) {
            lock(&self.translate_forgotten).push(id);
        }
    }

    #[test]
    fn on_subtitles_settled_advances_from_transcribe_to_translate_to_done() {
        let dir = TestDir::new("advance-full");
        let host = FakeHost::new(&dir.0);
        let video_path = dir.0.join("clip.mp4");
        let task = make_task(1, video_path.clone(), Kind::Video, TaskState::Completed, false);
        host.insert_task(task.clone());
        host.set_plan(1, SubtitlePipeline::new(true, Some("es".into())));

        let pipeline = Pipeline::default();
        pipeline.on_subtitles_settled_with(&host, &task);

        let speech = lock(&host.speech_queued).clone();
        assert_eq!(speech.len(), 1);
        assert_eq!(speech[0].0, 1);
        let speech_token = speech[0].1;
        assert!(speech_token.is_some());
        assert_eq!(host.videos.load_metadata(1).pipeline.unwrap().stage, PipelineStage::Transcribing);

        // Transcription creates English subtitles on disk, then notifies the pipeline.
        write_srt(&video_path, "en");
        pipeline.on_speech_finished_with(&host, 1, speech_token, "done", None);

        let translate = lock(&host.translate_queued);
        assert_eq!(translate.len(), 1);
        assert_eq!(translate[0].id, 1);
        assert_eq!(translate[0].from.as_deref(), Some("en"));
        assert_eq!(translate[0].to, "es");
        assert_eq!(translate[0].into, "Spanish");
        let translate_token = translate[0].token;
        drop(translate);
        assert!(translate_token.is_some());
        assert_eq!(host.videos.load_metadata(1).pipeline.unwrap().stage, PipelineStage::Translating);

        pipeline.on_translate_finished_with(&host, 1, translate_token, "done", None);
        assert_eq!(host.videos.load_metadata(1).pipeline.unwrap().stage, PipelineStage::Done);

        let stages: Vec<PipelineStage> = lock(&host.events).iter().map(|e| e.stage).collect();
        assert_eq!(stages, vec![PipelineStage::Transcribing, PipelineStage::Translating, PipelineStage::Done]);
    }

    #[test]
    fn on_subtitles_settled_skips_transcription_when_source_subtitles_exist() {
        let dir = TestDir::new("skip-transcribe");
        let host = FakeHost::new(&dir.0);
        let video_path = dir.0.join("clip.mp4");
        write_srt(&video_path, "en");
        let task = make_task(2, video_path, Kind::Video, TaskState::Completed, false);
        host.insert_task(task.clone());
        host.set_plan(2, SubtitlePipeline::new(true, Some("fr".into())));

        let pipeline = Pipeline::default();
        pipeline.on_subtitles_settled_with(&host, &task);

        assert!(lock(&host.speech_queued).is_empty());
        let translate = lock(&host.translate_queued);
        assert_eq!(translate.len(), 1);
        assert_eq!(translate[0].from.as_deref(), Some("en"));
        assert_eq!(translate[0].to, "fr");
        assert_eq!(translate[0].into, "French");
    }

    #[test]
    fn on_subtitles_settled_filters_tasks_and_falls_back_when_no_plan_saved() {
        let dir = TestDir::new("filters-fallback");
        let host = FakeHost::new(&dir.0);
        let pipeline = Pipeline::default();

        let audio = make_task(10, dir.0.join("a.mp3"), Kind::Audio, TaskState::Completed, false);
        let own = make_task(11, dir.0.join("own.mp4"), Kind::Video, TaskState::Completed, true);
        let downloading = make_task(12, dir.0.join("dl.mp4"), Kind::Video, TaskState::Downloading, false);
        let no_plan = make_task(13, dir.0.join("plain.mp4"), Kind::Video, TaskState::Completed, false);

        for task in [&audio, &own, &downloading, &no_plan] {
            host.insert_task(task.clone());
            pipeline.on_subtitles_settled_with(&host, task);
        }

        assert!(lock(&host.speech_queued).is_empty());
        assert!(lock(&host.translate_queued).is_empty());
        assert_eq!(*lock(&host.fallback_downloaded), vec![13]);
    }

    #[test]
    fn advance_does_not_queue_same_stage_twice_while_active() {
        let dir = TestDir::new("dedup-stage");
        let host = FakeHost::new(&dir.0);
        let video_path = dir.0.join("clip.mp4");
        let task = make_task(3, video_path.clone(), Kind::Video, TaskState::Completed, false);
        host.insert_task(task.clone());
        host.set_plan(3, SubtitlePipeline::new(true, Some("de".into())));

        let pipeline = Pipeline::default();
        pipeline.on_subtitles_settled_with(&host, &task);
        pipeline.on_subtitles_settled_with(&host, &task);

        assert_eq!(lock(&host.speech_queued).len(), 1, "transcribing must not be queued twice");

        let speech_token = lock(&host.speech_queued)[0].1;
        write_srt(&video_path, "en");
        pipeline.on_speech_finished_with(&host, 3, speech_token, "done", None);
        pipeline.on_subtitles_settled_with(&host, &task);

        assert_eq!(lock(&host.translate_queued).len(), 1, "translating must not be queued twice");
    }

    #[test]
    fn advance_fails_on_missing_subtitles_or_translate_enqueue_error() {
        let dir = TestDir::new("fail-paths");
        let host = FakeHost::new(&dir.0);
        let pipeline = Pipeline::default();

        // Translate-only with no subtitles on disk fails immediately.
        let t1 = make_task(20, dir.0.join("nosub.mp4"), Kind::Video, TaskState::Completed, false);
        host.insert_task(t1.clone());
        host.set_plan(20, SubtitlePipeline::new(false, Some("es".into())));
        pipeline.on_subtitles_settled_with(&host, &t1);

        let plan1 = host.videos.load_metadata(20).pipeline.unwrap();
        assert_eq!(plan1.stage, PipelineStage::Failed);
        assert_eq!(plan1.error.as_deref(), Some("This video has no subtitles to translate."));

        // Translate enqueue rejection marks stage Failed and releases the run token.
        let v2 = dir.0.join("hasub.mp4");
        write_srt(&v2, "en");
        let t2 = make_task(21, v2, Kind::Video, TaskState::Completed, false);
        host.insert_task(t2.clone());
        host.set_plan(21, SubtitlePipeline::new(false, Some("es".into())));
        *lock(&host.translate_error) = Some("Language unavailable.".into());

        pipeline.on_subtitles_settled_with(&host, &t2);
        let plan2 = host.videos.load_metadata(21).pipeline.unwrap();
        assert_eq!(plan2.stage, PipelineStage::Failed);
        assert_eq!(plan2.error.as_deref(), Some("Language unavailable."));
    }

    #[test]
    fn stop_pipeline_stops_workers_marks_done_and_ignores_stale_completion() {
        let dir = TestDir::new("stop");
        let host = FakeHost::new(&dir.0);
        let video_path = dir.0.join("clip.mp4");
        let task = make_task(4, video_path.clone(), Kind::Video, TaskState::Completed, false);
        host.insert_task(task.clone());
        host.set_plan(4, SubtitlePipeline::new(true, Some("es".into())));

        let pipeline = Pipeline::default();
        pipeline.on_subtitles_settled_with(&host, &task);
        let stale_token = lock(&host.speech_queued)[0].1;

        pipeline.stop_all(&host, 4);
        assert_eq!(host.videos.load_metadata(4).pipeline.unwrap().stage, PipelineStage::Done);
        assert_eq!(*lock(&host.speech_stopped), vec![4]);
        assert_eq!(*lock(&host.translate_stopped), vec![4]);
        assert!(lock(&host.translate_forgotten).is_empty(), "manual stop_all keeps partial translation progress");

        // Even if subtitles appear and the old speech worker unwinds, it must not advance or fail the stopped pipeline.
        write_srt(&video_path, "en");
        pipeline.on_speech_finished_with(&host, 4, stale_token, "done", None);
        pipeline.on_speech_finished_with(&host, 4, stale_token, "failed", Some("late error".into()));
        assert!(lock(&host.translate_queued).is_empty());
        assert_eq!(host.videos.load_metadata(4).pipeline.unwrap().stage, PipelineStage::Done);
    }

    #[test]
    fn forget_all_stops_speech_forgets_translation_and_ignores_stale_completions() {
        let dir = TestDir::new("forget-all");
        let host = FakeHost::new(&dir.0);
        let video_path = dir.0.join("clip.mp4");
        write_srt(&video_path, "en");
        let task = make_task(6, video_path, Kind::Video, TaskState::Completed, false);
        host.insert_task(task.clone());
        host.set_plan(6, SubtitlePipeline::new(false, Some("es".into())));

        let pipeline = Pipeline::default();
        pipeline.on_subtitles_settled_with(&host, &task);
        let stale_token = lock(&host.translate_queued)[0].token;
        assert!(stale_token.is_some());

        pipeline.forget_all(&host, 6);
        assert_eq!(host.videos.load_metadata(6).pipeline.unwrap().stage, PipelineStage::Done);
        assert_eq!(*lock(&host.speech_stopped), vec![6]);
        assert!(lock(&host.translate_stopped).is_empty());
        assert_eq!(*lock(&host.translate_forgotten), vec![6]);

        // After videos.forget(6), stale callbacks must be ignored and must not recreate metadata.
        host.videos.forget(6);
        pipeline.on_translate_finished_with(&host, 6, stale_token, "done", None);
        pipeline.on_translate_finished_with(&host, 6, stale_token, "failed", Some("late error".into()));
        assert!(!dir.0.join("videos").join("6.json").exists());
    }

    #[test]
    fn retry_pipeline_resets_failed_stage_and_ignores_stale_tokens() {
        let dir = TestDir::new("retry");
        let host = FakeHost::new(&dir.0);
        let video_path = dir.0.join("clip.mp4");
        let task = make_task(5, video_path.clone(), Kind::Video, TaskState::Completed, false);
        host.insert_task(task.clone());
        host.set_plan(5, SubtitlePipeline::new(true, Some("es".into())));

        let pipeline = Pipeline::default();
        pipeline.on_subtitles_settled_with(&host, &task);
        let first_token = lock(&host.speech_queued)[0].1;

        pipeline.on_speech_finished_with(&host, 5, first_token, "failed", Some("model failed".into()));
        let failed = host.videos.load_metadata(5).pipeline.unwrap();
        assert_eq!(failed.stage, PipelineStage::Failed);
        assert_eq!(failed.error.as_deref(), Some("model failed"));

        // Retry resets error, emits Pending, and re-queues transcription with a fresh token.
        pipeline.retry_with(&host, 5);
        assert_eq!(lock(&host.speech_queued).len(), 2);
        let second_token = lock(&host.speech_queued)[1].1;
        assert_ne!(first_token, second_token);
        let active = host.videos.load_metadata(5).pipeline.unwrap();
        assert_eq!(active.stage, PipelineStage::Transcribing);
        assert_eq!(active.error, None);

        // Stale completion from the first token is ignored.
        write_srt(&video_path, "en");
        pipeline.on_speech_finished_with(&host, 5, first_token, "done", None);
        assert!(lock(&host.translate_queued).is_empty());

        // Current token advances to translation.
        pipeline.on_speech_finished_with(&host, 5, second_token, "done", None);
        assert_eq!(lock(&host.translate_queued).len(), 1);

        // Retrying a failed translation after source subtitles exist skips straight to translation.
        let t_token = lock(&host.translate_queued)[0].token;
        pipeline.on_translate_finished_with(&host, 5, t_token, "failed", Some("rate limit".into()));
        assert_eq!(host.videos.load_metadata(5).pipeline.unwrap().stage, PipelineStage::Failed);

        pipeline.retry_with(&host, 5);
        assert_eq!(lock(&host.speech_queued).len(), 2, "must not re-run completed transcription");
        assert_eq!(lock(&host.translate_queued).len(), 2, "must re-queue translation");
    }

    #[test]
    fn retry_pipeline_ignores_incomplete_or_no_work_tasks() {
        let dir = TestDir::new("retry-guards");
        let host = FakeHost::new(&dir.0);
        let pipeline = Pipeline::default();

        let incomplete = make_task(30, dir.0.join("inc.mp4"), Kind::Video, TaskState::Paused, false);
        host.insert_task(incomplete);
        host.set_plan(30, SubtitlePipeline::new(true, None));
        pipeline.retry_with(&host, 30);

        let no_work = make_task(31, dir.0.join("off.mp4"), Kind::Video, TaskState::Completed, false);
        host.insert_task(no_work);
        host.set_plan(31, SubtitlePipeline::new(false, None));
        pipeline.retry_with(&host, 31);

        assert!(lock(&host.speech_queued).is_empty());
        assert!(lock(&host.translate_queued).is_empty());
        assert!(lock(&host.events).is_empty());
    }

    #[test]
    fn restore_resumes_only_active_completed_video_pipelines_after_restart() {
        let dir = TestDir::new("restore");
        let host = FakeHost::new(&dir.0);

        // 1: Pending with no subtitles -> Transcribe
        let v1 = dir.0.join("v1.mp4");
        host.insert_task(make_task(1, v1, Kind::Video, TaskState::Completed, false));
        host.set_plan(1, SubtitlePipeline::new(true, Some("es".into())));

        // 2: Was Transcribing before crash, source subs exist now -> Translate
        let v2 = dir.0.join("v2.mp4");
        write_srt(&v2, "en");
        host.insert_task(make_task(2, v2, Kind::Video, TaskState::Completed, false));
        let mut p2 = SubtitlePipeline::new(true, Some("fr".into()));
        p2.stage = PipelineStage::Transcribing;
        host.set_plan(2, p2);

        // 3: Was Translating before crash, target subs already exist -> Complete (Done)
        let v3 = dir.0.join("v3.mp4");
        write_srt(&v3, "en");
        write_srt(&v3, "de");
        host.insert_task(make_task(3, v3, Kind::Video, TaskState::Completed, false));
        let mut p3 = SubtitlePipeline::new(true, Some("de".into()));
        p3.stage = PipelineStage::Translating;
        host.set_plan(3, p3);

        // 4: Failed -> skipped on restore
        host.insert_task(make_task(4, dir.0.join("v4.mp4"), Kind::Video, TaskState::Completed, false));
        let mut p4 = SubtitlePipeline::new(true, None);
        p4.stage = PipelineStage::Failed;
        host.set_plan(4, p4);

        // 5: Done -> skipped on restore
        host.insert_task(make_task(5, dir.0.join("v5.mp4"), Kind::Video, TaskState::Completed, false));
        let mut p5 = SubtitlePipeline::new(true, None);
        p5.stage = PipelineStage::Done;
        host.set_plan(5, p5);

        // 6: Own video -> skipped on restore
        host.insert_task(make_task(6, dir.0.join("v6.mp4"), Kind::Video, TaskState::Completed, true));
        host.set_plan(6, SubtitlePipeline::new(true, None));

        // 7: Downloading -> skipped on restore
        host.insert_task(make_task(7, dir.0.join("v7.mp4"), Kind::Video, TaskState::Downloading, false));
        host.set_plan(7, SubtitlePipeline::new(true, None));

        let pipeline = Pipeline::default();
        pipeline.restore_with(&host);

        let speech_ids: Vec<u64> = lock(&host.speech_queued).iter().map(|(id, _)| *id).collect();
        let translate_ids: Vec<u64> = lock(&host.translate_queued).iter().map(|r| r.id).collect();
        assert_eq!(speech_ids, vec![1]);
        assert_eq!(translate_ids, vec![2]);
        assert_eq!(host.videos.load_metadata(3).pipeline.unwrap().stage, PipelineStage::Done);
        assert_eq!(host.videos.load_metadata(4).pipeline.unwrap().stage, PipelineStage::Failed);
        assert_eq!(host.videos.load_metadata(5).pipeline.unwrap().stage, PipelineStage::Done);
    }

    #[test]
    fn pipeline_views_returns_only_plans_with_work() {
        let dir = TestDir::new("status");
        let host = FakeHost::new(&dir.0);

        let t1 = make_task(1, dir.0.join("v1.mp4"), Kind::Video, TaskState::Completed, false);
        let t2 = make_task(2, dir.0.join("v2.mp4"), Kind::Video, TaskState::Completed, false);
        let t3 = make_task(3, dir.0.join("v3.mp4"), Kind::Video, TaskState::Completed, false);
        host.set_plan(1, SubtitlePipeline::new(true, None));
        host.set_plan(2, SubtitlePipeline::new(false, None));

        let views = pipeline_views(vec![t1, t2, t3], &host.videos);
        assert_eq!(views.len(), 1);
        assert_eq!(views[0].id, 1);
        assert!(views[0].make_subtitles);
    }
}

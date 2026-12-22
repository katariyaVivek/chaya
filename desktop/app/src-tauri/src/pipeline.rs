//! Per-item subtitle pipeline coordinator for Chaya for Windows: listens for completed video downloads, checks for
//! existing subtitles, queues `Speaking` and `Translating` in order, resumes unfinished pipelines on startup, and
//! keeps the window updated via `pipeline` events.

use std::sync::Mutex;

use chaya_core::download::manager::{Kind, State as TaskState, Task};
use chaya_core::jobs::{PipelineRuns, PipelineStageKind, PipelineStart, RunToken};
use chaya_core::pipeline::{next_action, PipelineAction, PipelineStage, SubtitlePipeline};
use chaya_core::subtitles;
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

/// Coordinates persisted per-item subtitle pipelines across download completion, transcription, and translation.
#[derive(Default)]
pub struct Pipeline {
    runs: Mutex<PipelineRuns>,
}

impl Pipeline {
    /// Emits the current persisted pipeline state for download `id` to the window.
    fn emit(&self, app: &AppHandle, id: u64, plan: &SubtitlePipeline) {
        let _ = app.emit("pipeline", PipelineView::from_plan(id, plan));
    }

    /// Updates download `id`'s persisted stage and notifies the window.
    fn set_stage(&self, app: &AppHandle, id: u64, stage: PipelineStage, error: Option<String>) {
        let videos = app.state::<Videos>();
        let _ = videos.set_pipeline_stage(id, stage, error);
        if let Some(plan) = videos.load_metadata(id).pipeline {
            self.emit(app, id, &plan);
        }
    }

    /// Called whenever a download changes state. Only acts on completed video downloads (never local imports,
    /// audio-only files, images, or archives).
    pub fn on_download_changed(&self, app: &AppHandle, task: &Task) {
        if task.kind != Kind::Video || task.is_own() || task.state != TaskState::Completed {
            return;
        }
        let videos = app.state::<Videos>();
        if let Some(plan) = videos.load_metadata(task.id).pipeline {
            self.advance(app, task, &plan);
        } else {
            // No per-link plan saved (e.g. copied-link shortcut or older download): preserve `every_download`.
            app.state::<Speaking>().downloaded(app, task);
        }
    }

    /// Resumes any persisted pipelines whose downloads already completed before an app restart.
    pub fn restore(&self, app: &AppHandle) {
        let downloads = app.state::<Downloads>();
        let videos = app.state::<Videos>();
        for task in downloads.manager.list() {
            if task.kind != Kind::Video || task.is_own() || task.state != TaskState::Completed {
                continue;
            }
            if let Some(plan) = videos.load_metadata(task.id).pipeline {
                if plan.stage.is_active() {
                    self.advance(app, &task, &plan);
                }
            }
        }
    }

    /// Clears any active stage token for `id` and marks its pipeline `Done`.
    fn stop(&self, app: &AppHandle, id: u64) {
        lock(&self.runs).clear(id);
        self.set_stage(app, id, PipelineStage::Done, None);
    }

    /// Evaluates `plan` against the subtitle files next to `task` and queues the next stage.
    fn advance(&self, app: &AppHandle, task: &Task, plan: &SubtitlePipeline) {
        let existing: Vec<Option<String>> =
            subtitles::tracks_for(&task.path).into_iter().map(|track| track.language).collect();
        match next_action(plan, &existing) {
            PipelineAction::None => {}
            PipelineAction::Transcribe => {
                let PipelineStart::Started(token) = lock(&self.runs).begin(task.id, PipelineStageKind::Transcribing)
                else {
                    return;
                };
                self.set_stage(app, task.id, PipelineStage::Transcribing, None);
                app.state::<Speaking>().ask_for(app, task.id, Some(token));
            }
            PipelineAction::Translate { from, to } => {
                let PipelineStart::Started(token) = lock(&self.runs).begin(task.id, PipelineStageKind::Translating)
                else {
                    return;
                };
                self.set_stage(app, task.id, PipelineStage::Translating, None);
                let into = language_name(&to);
                if let Err(message) =
                    app.state::<Translating>().ask_for_pipeline(app, task.id, from, to, into, Some(token))
                {
                    lock(&self.runs).finish(task.id, PipelineStageKind::Translating, Some(token));
                    self.set_stage(app, task.id, PipelineStage::Failed, Some(message));
                }
            }
            PipelineAction::Complete => {
                lock(&self.runs).clear(task.id);
                self.set_stage(app, task.id, PipelineStage::Done, None);
            }
            PipelineAction::Fail(message) => {
                lock(&self.runs).clear(task.id);
                self.set_stage(app, task.id, PipelineStage::Failed, Some(message));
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
        if !lock(&self.runs).finish(id, PipelineStageKind::Transcribing, token) {
            return;
        }
        let videos = app.state::<Videos>();
        let Some(plan) = videos.load_metadata(id).pipeline else { return };
        if !plan.stage.is_active() {
            return;
        }
        match state {
            "done" => {
                if let Some(task) = app.state::<Downloads>().manager.get(id) {
                    self.advance(app, &task, &plan);
                }
            }
            "stopped" => {
                self.set_stage(app, id, PipelineStage::Done, None);
            }
            "failed" => {
                let err = message.unwrap_or_else(|| "Subtitles couldn't be made.".to_string());
                self.set_stage(app, id, PipelineStage::Failed, Some(err));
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
        if !lock(&self.runs).finish(id, PipelineStageKind::Translating, token) {
            return;
        }
        let videos = app.state::<Videos>();
        let Some(plan) = videos.load_metadata(id).pipeline else { return };
        if !plan.stage.is_active() {
            return;
        }
        match state {
            "done" | "stopped" => {
                self.set_stage(app, id, PipelineStage::Done, None);
            }
            "failed" => {
                let err = message.unwrap_or_else(|| "The translation couldn't be finished.".to_string());
                self.set_stage(app, id, PipelineStage::Failed, Some(err));
            }
            _ => {}
        }
    }
}

/// Returns every video's persisted pipeline state (for active or failed rows when the window opens).
#[tauri::command]
pub fn pipeline_status(downloads: State<'_, Downloads>, videos: State<'_, Videos>) -> Vec<PipelineView> {
    downloads
        .manager
        .list()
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

/// Stops any active subtitle pipeline stage (speech recognition or translation) for download `id`.
#[tauri::command]
pub fn stop_pipeline(
    id: u64,
    app: AppHandle,
    pipeline: State<'_, Pipeline>,
    speaking: State<'_, Speaking>,
    translating: State<'_, Translating>,
) {
    pipeline.stop(&app, id);
    speaking.stop_for(&app, id);
    translating.stop_for(&app, id);
}

/// Retries a failed subtitle pipeline for download `id` from the next unfinished stage.
#[tauri::command]
pub fn retry_pipeline(
    id: u64,
    app: AppHandle,
    pipeline: State<'_, Pipeline>,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
) {
    let Some(task) = downloads.manager.get(id).filter(|t| t.state == TaskState::Completed) else { return };
    let Some(mut plan) = videos.load_metadata(id).pipeline else { return };
    if !plan.has_work() {
        return;
    }
    lock(&pipeline.runs).clear(id);
    plan.stage = PipelineStage::Pending;
    plan.error = None;
    let _ = videos.set_pipeline(id, Some(plan.clone()));
    pipeline.emit(&app, id, &plan);
    pipeline.advance(&app, &task, &plan);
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

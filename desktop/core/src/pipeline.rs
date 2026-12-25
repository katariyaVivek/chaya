//! Per-item subtitle pipeline chosen at paste time: persisted beside each video (`VideoData`) so queued
//! transcription and translation stages survive an app restart, skip speech recognition when source subtitles
//! already exist, and advance cleanly from download completion through transcription and translation.

use serde::{Deserialize, Serialize};

use crate::subtitles;

/// Current stage of a video's paste-time subtitle pipeline.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum PipelineStage {
    /// Waiting for download completion or ready to advance to the next stage.
    #[default]
    Pending,
    /// Speech recognition is queued or running.
    Transcribing,
    /// AI subtitle translation is queued or running.
    Translating,
    /// All requested stages have finished (or nothing was requested).
    Done,
    /// The active stage failed; can be retried.
    Failed,
}

impl PipelineStage {
    /// Whether this stage still has work to run or resume after a restart.
    pub fn is_active(self) -> bool {
        matches!(self, PipelineStage::Pending | PipelineStage::Transcribing | PipelineStage::Translating)
    }
}

/// The per-item subtitle plan saved with a video download.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitlePipeline {
    #[serde(default)]
    pub make_subtitles: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_language: Option<String>,
    #[serde(default)]
    pub stage: PipelineStage,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl SubtitlePipeline {
    /// Builds a new persisted plan from paste-time choices. When neither transcription nor translation is requested,
    /// the plan starts as `Done` so a per-link override of `every_download` is respected.
    pub fn new(make_subtitles: bool, target_language: Option<String>) -> SubtitlePipeline {
        let target_language = target_language.and_then(|lang| subtitles::file_language(&lang));
        let stage =
            if make_subtitles || target_language.is_some() { PipelineStage::Pending } else { PipelineStage::Done };
        SubtitlePipeline { make_subtitles, target_language, stage, error: None }
    }

    /// Whether this plan has any subtitle work configured.
    pub fn has_work(&self) -> bool {
        self.make_subtitles || self.target_language.is_some()
    }
}

/// What the pipeline coordinator should do next for a completed video download.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PipelineAction {
    /// Nothing to run (already done, failed, or nothing requested).
    None,
    /// Queue speech recognition to create source subtitles.
    Transcribe,
    /// Queue subtitle translation from `from` into `to`.
    Translate { from: Option<String>, to: String },
    /// Mark the pipeline as `Done` (all requested stages are already satisfied).
    Complete,
    /// Mark the pipeline as `Failed` with a user-facing reason.
    Fail(String),
}

/// Decides the next step for a completed video with `plan` and existing subtitle tracks (each entry is a track's
/// language tag, or `None` for an untagged track).
pub fn next_action(plan: &SubtitlePipeline, existing_tracks: &[Option<String>]) -> PipelineAction {
    if !plan.stage.is_active() {
        return PipelineAction::None;
    }
    let has_subtitles = !existing_tracks.is_empty();
    let target = plan.target_language.as_deref();

    if has_subtitles {
        let Some(to) = target else {
            return PipelineAction::Complete;
        };
        // Already has subtitles in the target language.
        if existing_tracks.iter().any(|lang| same_language(lang.as_deref(), to)) {
            return PipelineAction::Complete;
        }
        // Pick the first available source track that isn't already in the target language.
        let from = existing_tracks.first().cloned().unwrap_or(None);
        return PipelineAction::Translate { from, to: to.to_string() };
    }

    // No subtitles next to the video yet.
    if plan.make_subtitles {
        return PipelineAction::Transcribe;
    }
    if target.is_some() {
        return PipelineAction::Fail("This video has no subtitles to translate.".to_string());
    }
    PipelineAction::Complete
}

/// Decides the next step for a completed video at `video_path` with `plan`, inspecting the subtitle tracks currently
/// on disk beside it.
pub fn next_action_for_video(plan: &SubtitlePipeline, video_path: &std::path::Path) -> PipelineAction {
    let existing: Vec<Option<String>> =
        subtitles::tracks_for(video_path).into_iter().map(|track| track.language).collect();
    next_action(plan, &existing)
}

/// Whether two BCP-47 language tags share the same base language ("en-US" and "en").
fn same_language(a: Option<&str>, b: &str) -> bool {
    let Some(a) = a else { return false };
    base_language(a).eq_ignore_ascii_case(base_language(b))
}

fn base_language(tag: &str) -> &str {
    tag.split('-').next().unwrap_or(tag)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_subtitles_and_make_enabled_queues_transcription() {
        let plan = SubtitlePipeline::new(true, Some("en".into()));
        assert_eq!(plan.stage, PipelineStage::Pending);
        assert_eq!(next_action(&plan, &[]), PipelineAction::Transcribe);
    }

    #[test]
    fn existing_subtitles_in_other_language_skips_transcription_and_translates() {
        let plan = SubtitlePipeline::new(true, Some("en".into()));
        assert_eq!(
            next_action(&plan, &[Some("es".into())]),
            PipelineAction::Translate { from: Some("es".into()), to: "en".into() }
        );
    }

    #[test]
    fn existing_subtitles_already_in_target_language_completes() {
        let plan = SubtitlePipeline::new(true, Some("en".into()));
        assert_eq!(next_action(&plan, &[Some("en-US".into())]), PipelineAction::Complete);
    }

    #[test]
    fn transcribe_only_completes_once_subtitles_exist() {
        let plan = SubtitlePipeline::new(true, None);
        assert_eq!(next_action(&plan, &[Some("ja".into())]), PipelineAction::Complete);
    }

    #[test]
    fn translate_without_make_subtitles_fails_when_no_source_subtitles_exist() {
        let plan = SubtitlePipeline::new(false, Some("en".into()));
        assert_eq!(next_action(&plan, &[]), PipelineAction::Fail("This video has no subtitles to translate.".into()));
    }

    #[test]
    fn off_plan_starts_done_and_takes_no_action() {
        let plan = SubtitlePipeline::new(false, None);
        assert_eq!(plan.stage, PipelineStage::Done);
        assert!(!plan.has_work());
        assert_eq!(next_action(&plan, &[]), PipelineAction::None);
    }

    #[test]
    fn done_or_failed_stage_takes_no_action() {
        let mut plan = SubtitlePipeline::new(true, Some("es".into()));
        plan.stage = PipelineStage::Done;
        assert_eq!(next_action(&plan, &[]), PipelineAction::None);
        plan.stage = PipelineStage::Failed;
        assert_eq!(next_action(&plan, &[]), PipelineAction::None);
    }

    #[test]
    fn resuming_after_restart_from_transcribing_or_translating_re_evaluates_tracks() {
        let mut plan = SubtitlePipeline::new(true, Some("en".into()));
        plan.stage = PipelineStage::Transcribing;
        assert_eq!(next_action(&plan, &[]), PipelineAction::Transcribe);
        assert_eq!(
            next_action(&plan, &[Some("ja".into())]),
            PipelineAction::Translate { from: Some("ja".into()), to: "en".into() }
        );
        plan.stage = PipelineStage::Translating;
        assert_eq!(next_action(&plan, &[Some("ja".into()), Some("en".into())]), PipelineAction::Complete);
    }
}

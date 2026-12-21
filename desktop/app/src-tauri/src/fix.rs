//! Subtitles put right from the player (`chaya-core`'s `fix`): a line's words corrected or the line taken out, and a
//! track's timing shifted or stretched, in one language or every language next to the video. Each change keeps the
//! files (and retimed transcript word timings) as they were before it, so Undo puts them back exactly; the last few
//! changes of each video, while the app runs.

use std::path::PathBuf;

use chaya_core::download::manager::State as TaskState;
use chaya_core::fix::Ask;
use chaya_core::subtitles::Track;
use chaya_core::video::Videos;
use tauri::State;

use crate::Downloads;

/// Each video's changes that can be undone, the latest last.
pub use chaya_core::fix::Fixes;

/// The saved video `id`'s file.
fn video_of(id: u64, downloads: &Downloads) -> Result<PathBuf, String> {
    let task = downloads.manager.get(id).filter(|t| t.state == TaskState::Completed);
    task.map(|t| t.path).ok_or_else(|| "This video isn't saved any more.".to_string())
}

/// Line `index` of download `id`'s subtitles in `language` says `text` instead (empty: the line is taken out). Its
/// subtitles after.
#[tauri::command]
pub fn edit_line(
    id: u64,
    language: Option<String>,
    index: usize,
    text: String,
    downloads: State<'_, Downloads>,
    fixes: State<'_, Fixes>,
) -> Result<Vec<Track>, String> {
    let video = video_of(id, &downloads)?;
    fixes.edit_line(id, &video, language.as_deref(), index, &text)
}

/// Download `id`'s subtitles in `language` (or in every language, `every`) retimed as `ask` says. Its subtitles after.
#[tauri::command]
pub fn retime_subtitles(
    id: u64,
    language: Option<String>,
    ask: Ask,
    every: bool,
    downloads: State<'_, Downloads>,
    fixes: State<'_, Fixes>,
    videos: State<'_, Videos>,
) -> Result<Vec<Track>, String> {
    let video = video_of(id, &downloads)?;
    fixes.retime(id, &video, language.as_deref(), ask, every, &videos)
}

/// Puts back download `id`'s subtitle files (and any retimed transcript) as they were before the last change. Its
/// subtitles after.
#[tauri::command]
pub fn undo_subtitles(
    id: u64,
    downloads: State<'_, Downloads>,
    fixes: State<'_, Fixes>,
    videos: State<'_, Videos>,
) -> Result<Vec<Track>, String> {
    let video = video_of(id, &downloads)?;
    fixes.undo(id, &video, &videos)
}

/// How many of download `id`'s changes can be undone.
#[tauri::command]
pub fn subtitle_undos(id: u64, fixes: State<'_, Fixes>) -> usize {
    fixes.undos(id)
}

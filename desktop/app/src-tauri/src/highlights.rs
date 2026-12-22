//! A saved video's highlights, found by the person's AI model (`chaya-core`'s `highlights`) from the player's
//! Highlights tab, in the subtitles shown; kept in the video's file (`videos/ID.json`) for the next time it opens.

use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use chaya_core::ai::AiError;
use chaya_core::highlights;
use chaya_core::jobs::ConcurrentJobs;
use chaya_core::video::{Highlights, Videos};
use tauri::{AppHandle, Manager, State};
use tokio::sync::watch;

use crate::ai as person_ai;
use crate::translate::label;

/// The searches running, each tracked by a monotonic run token and what stops it.
#[derive(Default)]
pub struct Finding(Mutex<ConcurrentJobs<watch::Sender<bool>>>);

/// Finds about `count` highlights in download `id`'s subtitles in `from` (named `language`, "French", which their
/// titles are written in), keeps them, and gives them back.
#[tauri::command]
pub async fn find_highlights(
    id: u64,
    from: Option<String>,
    language: String,
    count: usize,
    app: AppHandle,
) -> Result<Highlights, String> {
    let work = person_ai::prepare_subtitles(&app, id, from.as_deref())?;

    let (tx, stop) = watch::channel(false);
    let (token, superseded) = crate::lock(&app.state::<Finding>().0).start(id, tx);
    if let Some(prev) = superseded {
        let _ = prev.send(true);
    }
    let language = language.trim().chars().take(60).collect::<String>();
    let video = highlights::Video { title: &work.task.title, lines: &work.source.lines, language: &language };
    let found = highlights::find(&work.endpoint, work.model.trim(), &video, count, &stop).await;
    let current = crate::lock(&app.state::<Finding>().0).finish(id, token);
    let items = found.map_err(|error| error.message(work.named))?;
    if !current {
        return Err(AiError::Stopped.message(work.named));
    }
    if items.is_empty() {
        return Err(AiError::NotJson.message(work.named));
    }
    let made = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs());
    let kept = Highlights { from, model: label(work.service, &work.model), made, items };
    let _ = app.state::<Videos>().highlighted(id, kept.clone());
    Ok(kept)
}

/// Stops finding download `id`'s highlights.
#[tauri::command]
pub fn stop_highlights(id: u64, finding: State<'_, Finding>) {
    let stop = crate::lock(&finding.0).stop(id);
    if let Some(stop) = stop {
        let _ = stop.send(true);
    }
}

/// The highlights found for download `id` before, if any.
/// Takes `highlight` out of download `id`'s highlights: the ones left, or none.
#[tauri::command]
pub fn remove_highlight(
    id: u64,
    highlight: highlights::Highlight,
    videos: State<'_, Videos>,
) -> Result<Option<Highlights>, String> {
    videos.remove_highlight(id, &highlight).map_err(|_| "Chaya couldn't change this video's highlights.".to_string())
}

#[tauri::command]
pub fn video_highlights(id: u64, videos: State<'_, Videos>) -> Option<Highlights> {
    videos.load_metadata(id).highlights
}

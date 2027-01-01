//! Tauri commands and deferred-queue resolver for YouTube playlists and channels.
//!
//! Flat listing runs signed out via `Engine::list_playlist` and streams entries from `<list>.partial` as
//! `"playlist"` events. Queued videos are resolved lazily one-by-one (also signed out) when their turn in the
//! download queue arrives.

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chaya_core::copied::Wanted;
use chaya_core::download::manager::{DeferredResolver, Kind, NewDeferred, Task, TaskView};
use chaya_core::engine::{cancel_flag, CancelFlag, Engine};
use chaya_core::links::{self, PlaylistKind};
use chaya_core::playlist::{
    error_from_failure, partial_of, read_entries_dedup, read_new_entries, resolve_video, PlaylistEntry,
    PlaylistListRequest, PlaylistListed,
};
use chaya_core::video::Videos;
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter, Manager, State};

use crate::{lock, pipeline, Downloads, Lookups};

static NEXT_DIR_ID: AtomicU64 = AtomicU64::new(1);

struct ActiveListing {
    run: u64,
    stop_file: PathBuf,
    cancel: CancelFlag,
}

/// Tracks the single active playlist/channel flat-listing run so a new paste or closing the card stops it cleanly.
#[derive(Default)]
pub(crate) struct PlaylistListing {
    active: Mutex<Option<ActiveListing>>,
}

impl PlaylistListing {
    pub(crate) fn stop(&self) {
        let prev = lock(&self.active).take();
        if let Some(active) = prev {
            stop_active(&active);
        }
    }

    fn replace(&self, next: ActiveListing) {
        let prev = lock(&self.active).replace(next);
        if let Some(active) = prev {
            stop_active(&active);
        }
    }

    fn clear_if(&self, run: u64) {
        let mut guard = lock(&self.active);
        if guard.as_ref().is_some_and(|a| a.run == run) {
            *guard = None;
        }
    }
}

fn stop_active(active: &ActiveListing) {
    active.cancel.store(true, Ordering::Release);
    let _ = std::fs::write(&active.stop_file, b"stop");
}

#[derive(Clone, Debug, Serialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub(crate) enum PlaylistEvent {
    Entries {
        run: u64,
        entries: Vec<PlaylistEntry>,
    },
    Done {
        run: u64,
        count: usize,
        skipped: usize,
        #[serde(skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        stopped: bool,
    },
    Failed {
        run: u64,
        message: String,
    },
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PlaylistVideoInput {
    pub id: String,
    pub title: String,
    pub url: String,
    pub thumbnail: Option<String>,
}

/// Starts flat-listing a YouTube playlist or channel signed out, streaming entries as `"playlist"` events.
#[tauri::command]
pub(crate) fn list_playlist(
    run: u64,
    url: String,
    app: AppHandle,
    lookups: State<'_, Lookups>,
    listing: State<'_, PlaylistListing>,
) -> Result<(), String> {
    let Some(matched) = links::match_playlist(&url) else {
        let _ = app.emit(
            "playlist",
            PlaylistEvent::Failed { run, message: "This isn't a YouTube playlist or channel Chaya can list.".into() },
        );
        return Ok(());
    };
    let target_url = match matched.kind {
        PlaylistKind::WatchPlaylist => format!("https://www.youtube.com/playlist?list={}", matched.id),
        PlaylistKind::Playlist | PlaylistKind::Channel => matched.url,
    };

    let cache_root =
        app.path().app_cache_dir().map_err(|_| "Chaya couldn't prepare a folder to list this playlist.".to_string())?;
    let dir_id = NEXT_DIR_ID.fetch_add(1, Ordering::Relaxed);
    let work_dir = cache_root.join("playlist-listings").join(format!("run-{run}-{dir_id}"));
    std::fs::create_dir_all(&work_dir)
        .map_err(|_| "Chaya couldn't prepare a folder to list this playlist.".to_string())?;

    let list_path = work_dir.join("list.jsonl");
    let stop_file = work_dir.join("stop");
    let cancel = cancel_flag();
    listing.replace(ActiveListing { run, stop_file: stop_file.clone(), cancel: cancel.clone() });

    let engine = lookups.engine.clone();
    let job = ListingJob { run, url: target_url, work_dir, list_path, stop_file, cancel, engine, app };
    std::thread::spawn(move || run_listing(job));
    Ok(())
}

struct ListingJob {
    run: u64,
    url: String,
    work_dir: PathBuf,
    list_path: PathBuf,
    stop_file: PathBuf,
    cancel: CancelFlag,
    engine: Engine,
    app: AppHandle,
}

fn run_listing(job: ListingJob) {
    let ListingJob { run, url, work_dir, list_path, stop_file, cancel, engine, app } = job;
    let partial_path = partial_of(&list_path);
    let finished = Arc::new(AtomicBool::new(false));
    let seen = Arc::new(Mutex::new(HashSet::<String>::new()));

    // Poll `<list>.partial` while the engine runs and emit newly written entries incrementally.
    let poller_finished = finished.clone();
    let poller_cancel = cancel.clone();
    let poller_seen = seen.clone();
    let poller_partial = partial_path.clone();
    let poller_app = app.clone();
    let poller = std::thread::spawn(move || {
        let mut from_line = 0usize;
        while !poller_finished.load(Ordering::Acquire) && !poller_cancel.load(Ordering::Acquire) {
            let mut guard = lock(&poller_seen);
            let read = read_new_entries(&poller_partial, from_line, &mut guard);
            drop(guard);
            if let Ok((batch, next_line)) = read {
                from_line = next_line;
                if !batch.is_empty() {
                    let _ = poller_app.emit("playlist", PlaylistEvent::Entries { run, entries: batch });
                }
            }
            std::thread::sleep(Duration::from_millis(150));
        }
    });

    let request = PlaylistListRequest { url, list: list_path.clone(), stop: stop_file, cancel: cancel.clone() };
    let result = engine.list_playlist(&request);

    // Stop and join the poller BEFORE emitting any final entries or terminal event so a late read cannot
    // race with `Done` or `Failed`.
    finished.store(true, Ordering::Release);
    let _ = poller.join();

    // Flush any remaining entries from the finalized list (or `.partial` if stopped).
    if !cancel.load(Ordering::Acquire) {
        let final_source = if list_path.is_file() { &list_path } else { &partial_path };
        if final_source.is_file() {
            if let Ok(all) = read_entries_dedup(final_source) {
                let mut guard = lock(&seen);
                let tail: Vec<PlaylistEntry> = all.into_iter().filter(|e| guard.insert(e.id.clone())).collect();
                drop(guard);
                if !tail.is_empty() {
                    let _ = app.emit("playlist", PlaylistEvent::Entries { run, entries: tail });
                }
            }
        }
    }

    let total_seen = lock(&seen).len();
    match result {
        Ok(PlaylistListed::Whole { count, skipped, title }) => {
            let _ = app.emit(
                "playlist",
                PlaylistEvent::Done { run, count: count.max(total_seen), skipped, title, stopped: false },
            );
        }
        Ok(PlaylistListed::Stopped) => {
            let _ = app.emit(
                "playlist",
                PlaylistEvent::Done { run, count: total_seen, skipped: 0, title: None, stopped: true },
            );
        }
        Err(failure) => {
            if !cancel.load(Ordering::Acquire) {
                let _ =
                    app.emit("playlist", PlaylistEvent::Failed { run, message: failure.kind.message().to_string() });
            }
        }
    }

    app.state::<PlaylistListing>().clear_if(run);
    let _ = std::fs::remove_dir_all(&work_dir);
}

/// Stops any active playlist/channel listing run.
#[tauri::command]
pub(crate) fn stop_playlist(listing: State<'_, PlaylistListing>) {
    listing.stop();
}

/// Queues the chosen playlist videos as deferred downloads (no per-video lookup yet; each video resolves lazily
/// signed out when its turn in the download queue arrives). Off the window's thread: a big channel's videos each have
/// their subtitle plan written.
#[tauri::command]
pub(crate) async fn save_playlist(
    videos: Vec<PlaylistVideoInput>,
    wanted: Wanted,
    subtitle_plan: Option<pipeline::SubtitlePlanInput>,
    app: AppHandle,
) -> Result<Vec<TaskView>, String> {
    tauri::async_runtime::spawn_blocking(move || {
        save_playlist_with(videos, wanted, subtitle_plan, &app.state::<Downloads>(), &app.state::<Videos>())
    })
    .await
    .unwrap_or_else(|_| Err("Chaya couldn't queue these videos. Try again.".into()))
}

pub(crate) fn save_playlist_with(
    videos: Vec<PlaylistVideoInput>,
    wanted: Wanted,
    subtitle_plan: Option<pipeline::SubtitlePlanInput>,
    downloads: &Downloads,
    video_store: &Videos,
) -> Result<Vec<TaskView>, String> {
    let mut seen = HashSet::new();
    let unique: Vec<PlaylistVideoInput> = videos
        .into_iter()
        .filter(|v| !v.id.trim().is_empty() && !v.url.trim().is_empty() && seen.insert(v.id.clone()))
        .collect();
    if unique.is_empty() {
        return Err("Pick at least one video to save.".into());
    }

    let pipeline =
        (wanted != Wanted::Sound).then(|| subtitle_plan.map(pipeline::SubtitlePlanInput::into_pipeline)).flatten();

    let videos = unique
        .into_iter()
        .map(|video| NewDeferred {
            title: if video.title.trim().is_empty() { video.id } else { video.title },
            page_url: video.url,
            wanted,
            folder: downloads.folder.clone(),
            thumbnail: video.thumbnail,
        })
        .collect();
    let added = downloads.manager.add_all_deferred(videos, |id| {
        if let Some(plan) = &pipeline {
            let _ = video_store.set_pipeline(id, Some(plan.clone()));
        }
    });
    Ok(added.iter().map(TaskView::from).collect())
}

/// Builds the signed-out deferred-video resolver wired into [`DownloadManager`].
pub(crate) fn deferred_resolver(app: AppHandle, engine: Engine, joins: bool) -> DeferredResolver {
    Arc::new(move |task: Task, wanted: Wanted, cancel: CancelFlag| {
        let app = app.clone();
        let engine = engine.clone();
        Box::pin(async move {
            let folder = task.path.parent().unwrap_or_else(|| Path::new("")).to_path_buf();
            let page_url = task.page_url.clone();
            let task_id = task.id;
            let media = tauri::async_runtime::spawn_blocking(move || engine.look_up_with_cancel(&page_url, &cancel))
                .await
                .unwrap_or(Err(chaya_core::media::Failure {
                    kind: chaya_core::media::FailureKind::Engine,
                    detail: None,
                }))
                .map_err(|failure| error_from_failure(failure.kind))?;

            let resolved = resolve_video(&media, wanted, &task.page_url, &folder, |_| joins, joins)?;
            if resolved.kind == Kind::Video && !resolved.chapters.is_empty() {
                let _ = app.state::<Videos>().keep_chapters(task_id, &resolved.chapters);
            }
            Ok(resolved)
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use chaya_core::download::manager::Manager as DownloadManager;
    use chaya_core::reqwest::Client;
    use std::sync::atomic::AtomicU64;

    fn temp_dir(label: &str) -> PathBuf {
        static N: AtomicU64 = AtomicU64::new(1);
        let dir = std::env::temp_dir().join(format!(
            "chaya-playlist-tauri-{label}-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn save_playlist_with_rejects_empty_and_deduplicates_entries() {
        let dir = temp_dir("dedup");
        let rt = tokio::runtime::Runtime::new().unwrap();
        let manager =
            DownloadManager::open(dir.join("downloads.json"), Client::new(), rt.handle().clone(), Box::new(|_| {}));
        let downloads = Downloads { manager, folder: dir.join("Downloads"), joins: true };
        let video_store = Videos::in_folder(dir.join("videos"));

        assert!(save_playlist_with(vec![], Wanted::UpTo1080, None, &downloads, &video_store).is_err());

        let views = save_playlist_with(
            vec![
                PlaylistVideoInput {
                    id: "v1".into(),
                    title: "First".into(),
                    url: "https://www.youtube.com/watch?v=v1".into(),
                    thumbnail: None,
                },
                PlaylistVideoInput {
                    id: "v1".into(),
                    title: "First duplicate".into(),
                    url: "https://www.youtube.com/watch?v=v1".into(),
                    thumbnail: None,
                },
                PlaylistVideoInput {
                    id: "v2".into(),
                    title: "Second".into(),
                    url: "https://www.youtube.com/watch?v=v2".into(),
                    thumbnail: None,
                },
            ],
            Wanted::UpTo1080,
            None,
            &downloads,
            &video_store,
        )
        .unwrap();

        assert_eq!(views.len(), 2);
        assert_eq!(views[0].title, "First");
        assert_eq!(views[1].title, "Second");
        for v in &views {
            let task = downloads.manager.get(v.id).unwrap();
            assert_eq!(task.group, None);
            assert_eq!(task.deferred, Some(Wanted::UpTo1080));
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn stopping_playlist_listing_marks_cancel_and_writes_stop_file() {
        let dir = temp_dir("stop");
        let stop_file = dir.join("stop");
        let cancel = cancel_flag();
        let listing = PlaylistListing::default();
        listing.replace(ActiveListing { run: 1, stop_file: stop_file.clone(), cancel: cancel.clone() });

        listing.stop();
        assert!(cancel.load(Ordering::Acquire));
        assert!(stop_file.is_file());
        let _ = std::fs::remove_dir_all(&dir);
    }
}

//! What the Downloads list's find box finds: downloads by name (`chaya-core`'s `library::named`), and lines across
//! every saved video (its `search`). The index of lines is kept in memory only, never written anywhere; before each
//! search it looks again at the subtitle files when the list changed or a second has passed, and reads only those
//! that changed.

use std::sync::{Arc, Mutex};
use std::time::Instant;

use chaya_core::download::manager::{Kind, State as TaskState};
use chaya_core::library::{named, Named};
use chaya_core::own::name_of;
use chaya_core::search::{Index, Reach, Results, Video, MOST};
use tauri::State;

use crate::Downloads;

#[derive(Default)]
pub struct Searching(Arc<Mutex<Index>>);

/// The downloads (of those `among`, the ones the list's narrowing keeps) whose names hold every word of `query`; when
/// none does, the nearest.
#[tauri::command]
pub async fn find_downloads(
    query: String,
    among: Option<Vec<u64>>,
    downloads: State<'_, Downloads>,
) -> Result<Named, String> {
    Ok(named(&downloads.manager.list(), &query, among.as_deref()))
}

/// The lines of every saved video and sound (or of those `among`, the ones the list's narrowing keeps) that hold every
/// word of `query`: at most `MOST`, by video in the list's order (newest first), then by time; and how many in all. When
/// none does, the nearest, unless a download's name holds the words: then they are spelt as meant.
#[tauri::command]
pub async fn search_lines(
    query: String,
    among: Option<Vec<u64>>,
    downloads: State<'_, Downloads>,
    searching: State<'_, Searching>,
) -> Result<Results, String> {
    let list = downloads.manager.list();
    let videos: Vec<Video> = list
        .iter()
        .filter(|t| t.state == TaskState::Completed && matches!(t.kind, Kind::Video | Kind::Audio))
        .map(|t| Video {
            id: t.id,
            title: if t.title.is_empty() { name_of(&t.path) } else { t.title.clone() },
            path: t.path.clone(),
        })
        .collect();
    let index = searching.0.clone();
    // Files are looked at, and many lines gone through: off the window's thread.
    tauri::async_runtime::spawn_blocking(move || {
        let mut index = crate::lock(&index);
        index.keep_up(&videos, Instant::now());
        let names = named(&list, &query, among.as_deref());
        let reach = if names.closest || names.ids.is_empty() { Reach::Closest } else { Reach::AsTyped };
        index.search(&query, among.as_deref(), reach, MOST)
    })
    .await
    .map_err(|_| "Couldn't search your subtitles right now.".into())
}

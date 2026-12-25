//! Finding files on the internet by name (`chaya-core`'s `files`): the window asks each place on its own, so what one
//! found shows while the others look. Only a file the window's search listed can be saved.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use chaya_core::files::{self, FileKind, FoundFile, Place, Problem};
use tauri::State;

use crate::{lock, Downloads, Lookups, TaskView};

/// The search the window shows, by its number, and what it has found so far, by address.
#[derive(Default)]
pub struct FileSearch {
    run: Arc<AtomicU64>,
    found: Arc<Mutex<(u64, HashMap<String, FoundFile>)>>,
}

/// Files named like `words` in one place, for the window's search `run`. A newer search stops this one, whose answer
/// the window no longer wants. It does not wait for a link being looked up, nor hold one up.
#[tauri::command]
pub async fn find_files(
    run: u64,
    place: Place,
    words: String,
    kind: Option<FileKind>,
    search: State<'_, FileSearch>,
    lookups: State<'_, Lookups>,
) -> Result<Vec<FoundFile>, Problem> {
    search.run.fetch_max(run, Ordering::SeqCst);
    let (newest, engine) = (search.run.clone(), lookups.engine.clone());
    let files = tauri::async_runtime::spawn_blocking(move || {
        engine.search_files(place, &words, kind, || newest.load(Ordering::SeqCst) == run)
    })
    .await
    .unwrap_or(Err(Problem::Unavailable))?;
    let mut found = lock(&search.found);
    if run > found.0 {
        *found = (run, HashMap::new());
    }
    if run == found.0 {
        found.1.extend(files.iter().map(|f| (f.url.clone(), f.clone())));
    }
    Ok(files)
}

/// The window closed its search: `run` is the number after it, which nothing searches for yet.
#[tauri::command]
pub fn stop_finding_files(run: u64, search: State<'_, FileSearch>) {
    search.run.fetch_max(run, Ordering::SeqCst);
}

/// Saves the file at `url`, which the search on show listed.
#[tauri::command]
pub fn save_found_file(
    url: String,
    search: State<'_, FileSearch>,
    downloads: State<'_, Downloads>,
) -> Result<Vec<TaskView>, String> {
    let file = lock(&search.found).1.get(&url).cloned().ok_or("This file isn't listed any more. Search again.")?;
    let new = files::download(&file, &downloads.folder).ok_or("Chaya can't save this yet.")?;
    Ok(vec![TaskView::from(&downloads.manager.add(new))])
}

//! Finding files on the internet by name (`chaya-core`'s `files`): the window asks each place on its own, so what one
//! found shows while the others look. Only a file the window's search listed can be saved.

use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Mutex;

use chaya_core::engine::{cancel_flag, CancelFlag};
use chaya_core::files::{self, FileKind, FoundFile, Place, Problem};
use tauri::State;

use crate::{lock, Downloads, Lookups, TaskView};

#[derive(Default)]
pub struct FileSearch(Mutex<Search>);

/// The search the window shows: its number, what stops it, and what it has found so far, by address.
#[derive(Default)]
struct Search {
    run: u64,
    cancel: CancelFlag,
    found: HashMap<String, FoundFile>,
}

impl Search {
    /// The search `run`, asked for by the window: a newer one than the last stops it and starts empty. None when the
    /// window has moved on from `run` already.
    fn take(&mut self, run: u64) -> Option<CancelFlag> {
        if run > self.run {
            self.cancel.store(true, Ordering::Release);
            *self = Search { run, cancel: cancel_flag(), found: HashMap::new() };
        }
        (run == self.run).then(|| self.cancel.clone())
    }

    /// Keeps what `run` found, if it is still the search on show.
    fn keep(&mut self, run: u64, files: &[FoundFile]) {
        if run == self.run {
            self.found.extend(files.iter().map(|f| (f.url.clone(), f.clone())));
        }
    }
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
    let cancel = lock(&search.0).take(run).ok_or(Problem::Unavailable)?;
    let engine = lookups.engine.clone();
    let files = tauri::async_runtime::spawn_blocking(move || engine.search_files(place, &words, kind, &cancel))
        .await
        .unwrap_or(Err(Problem::Unavailable))?;
    lock(&search.0).keep(run, &files);
    Ok(files)
}

/// The window closed its search: `run` is the number after it, which nothing searches for yet.
#[tauri::command]
pub fn stop_finding_files(run: u64, search: State<'_, FileSearch>) {
    lock(&search.0).take(run);
}

/// Saves the file at `url`, which the search on show listed.
#[tauri::command]
pub fn save_found_file(
    url: String,
    search: State<'_, FileSearch>,
    downloads: State<'_, Downloads>,
) -> Result<Vec<TaskView>, String> {
    let file = lock(&search.0).found.get(&url).cloned().ok_or("This file isn't listed any more. Search again.")?;
    let new = files::download(&file, &downloads.folder).ok_or("Chaya can't save this yet.")?;
    Ok(vec![TaskView::from(&downloads.manager.add(new))])
}

#[cfg(test)]
mod tests {
    use super::*;

    fn file(name: &str) -> FoundFile {
        let answer = format!(r#"{{"results": [{{"name": "{name}", "url": "https://files.example/{name}"}}]}}"#);
        files::parse(&answer).unwrap().remove(0)
    }

    #[test]
    fn a_newer_search_stops_the_last_and_only_its_files_can_be_saved() {
        let mut search = Search::default();
        let (first, same) = (search.take(1).unwrap(), search.take(1).unwrap());
        search.keep(1, &[file("moon.mp4")]);
        assert!(!first.load(Ordering::Acquire) && !same.load(Ordering::Acquire), "each place's part of it goes on");

        let second = search.take(2).unwrap();
        assert!(first.load(Ordering::Acquire) && same.load(Ordering::Acquire) && !second.load(Ordering::Acquire));
        search.keep(1, &[file("late.mp4")]);
        search.keep(2, &[file("sun.mp4")]);
        assert_eq!(search.found.keys().collect::<Vec<_>>(), ["https://files.example/sun.mp4"]);
        assert!(search.take(1).is_none(), "asked for too late");
    }
}

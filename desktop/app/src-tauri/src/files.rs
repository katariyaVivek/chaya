//! Finding files on the internet by name (`chaya-core`'s `files`): the window asks each place on its own, so what one
//! found shows while the others look. Only a file the window's search listed can be saved.

use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use chaya_core::engine::{cancel_flag, CancelFlag};
use chaya_core::files::{self, FoundFile, Place, Problem, Query, SiteStatus};
use tauri::{AppHandle, State};
use tauri_plugin_opener::OpenerExt;

use crate::{lock, Downloads, Lookups, TaskView};

/// How long an answer serves the same search again, so going back to one, or between the closest and the newest, asks
/// nobody twice. In memory only.
const KEPT_FOR: Duration = Duration::from_secs(5 * 60);

#[derive(Default)]
pub struct FileSearch(Mutex<Search>);

/// The search the window shows: its number, what stops it, and what it has found so far, by address; and what the last
/// searches found.
#[derive(Default)]
struct Search {
    run: u64,
    cancel: CancelFlag,
    found: HashMap<String, FoundFile>,
    kept: Vec<Kept>,
}

struct Kept {
    place: Place,
    query: Query,
    at: Instant,
    files: Vec<FoundFile>,
}

impl Search {
    /// The search `run`, asked for by the window: a newer one than the last stops it and starts empty. None when the
    /// window has moved on from `run` already.
    fn take(&mut self, run: u64) -> Option<CancelFlag> {
        if run > self.run {
            self.cancel.store(true, Ordering::Release);
            *self = Search { run, cancel: cancel_flag(), found: HashMap::new(), kept: std::mem::take(&mut self.kept) };
        }
        (run == self.run).then(|| self.cancel.clone())
    }

    /// Keeps what `run` found, if it is still the search on show.
    fn keep(&mut self, run: u64, files: &[FoundFile]) {
        if run == self.run {
            self.found.extend(files.iter().map(|f| (f.url.clone(), f.clone())));
        }
    }

    /// Remembers an answer. More of the person's own sites is known at every search, so those are asked each time.
    fn remember(&mut self, place: Place, query: &Query, files: &[FoundFile], now: Instant) {
        self.kept.retain(|k| now.duration_since(k.at) < KEPT_FOR);
        if !matches!(place, Place::Mine | Place::Known) {
            self.kept.push(Kept { place, query: everybodys(query), at: now, files: files.to_vec() });
        }
    }

    fn remembered(&self, place: Place, query: &Query, now: Instant) -> Option<Vec<FoundFile>> {
        let query = everybodys(query);
        self.kept
            .iter()
            .find(|k| k.place == place && k.query == query && now.duration_since(k.at) < KEPT_FOR)
            .map(|k| k.files.clone())
    }
}

/// `query` as every place but the person's own sites is asked it.
fn everybodys(query: &Query) -> Query {
    Query { sites: Vec::new(), ..query.clone() }
}

/// What one place has for `query`, for the window's search `run`. A newer search stops this one, whose answer the
/// window no longer wants. It does not wait for a link being looked up, nor hold one up.
#[tauri::command]
pub async fn find_files(
    run: u64,
    place: Place,
    query: Query,
    search: State<'_, FileSearch>,
    lookups: State<'_, Lookups>,
) -> Result<Vec<FoundFile>, Problem> {
    let (cancel, remembered) = {
        let mut search = lock(&search.0);
        (search.take(run).ok_or(Problem::Unavailable)?, search.remembered(place, &query, Instant::now()))
    };
    let files = match remembered {
        Some(files) => files,
        None => {
            let (engine, asked) = (lookups.engine.clone(), query.clone());
            let files = tauri::async_runtime::spawn_blocking(move || engine.search_files(place, &asked, &cancel))
                .await
                .unwrap_or(Err(Problem::Unavailable))?;
            lock(&search.0).remember(place, &query, &files, Instant::now());
            files
        }
    };
    lock(&search.0).keep(run, &files);
    Ok(files)
}

/// Reads the person's own sites, which the window keeps, and says how much of each is known; any other is forgotten.
#[tauri::command]
pub async fn read_sites(sites: Vec<String>, lookups: State<'_, Lookups>) -> Result<Vec<SiteStatus>, ()> {
    let engine = lookups.engine.clone();
    tauri::async_runtime::spawn_blocking(move || engine.read_sites(&sites, &cancel_flag()))
        .await
        .ok()
        .flatten()
        .ok_or(())
}

/// Opens a torrent, which the search on show listed, in the app Windows has for them.
#[tauri::command]
pub fn open_torrent(url: String, app: AppHandle, search: State<'_, FileSearch>) -> Result<(), String> {
    let listed = lock(&search.0).found.get(&url).is_some_and(FoundFile::is_torrent);
    if !listed {
        return Err("This torrent isn't listed any more. Search again.".into());
    }
    app.opener().open_url(url, None::<&str>).map_err(|_| "No app on this PC opens torrents.".into())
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

    #[test]
    fn an_answer_serves_the_same_search_for_five_minutes_but_never_the_persons_own_sites() {
        let mut search = Search::default();
        let (start, moon) = (Instant::now(), Query { words: "moon".into(), ..Query::default() });
        search.take(1);
        for place in [Place::Archive, Place::Mine, Place::Known] {
            search.remember(place, &moon, &[file("moon.mp4")], start);
        }
        search.take(2);
        let with_sites = Query { sites: vec!["https://a.example/".into()], ..moon.clone() };
        let after = |secs| start + Duration::from_secs(secs);
        assert_eq!(search.remembered(Place::Archive, &with_sites, after(299)).unwrap().len(), 1);
        assert!(search.remembered(Place::Archive, &moon, after(300)).is_none(), "too long ago");
        assert!(search.remembered(Place::Mine, &moon, start).is_none());
        assert!(search.remembered(Place::Known, &moon, start).is_none());
        assert!(
            search.remembered(Place::Archive, &Query { newest: true, ..moon }, start).is_none(),
            "another question"
        );
    }
}

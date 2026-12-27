//! Finding files on the internet by name (`chaya-core`'s `files`): the window asks each place on its own, so what one
//! found shows while the others look. Only a file the window's search listed can be saved.

use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::Ordering;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use chaya_core::download::manager::NewDownload;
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

/// Tauri-free core of [`find_files`]: checks the run number and cache, runs `run_search` on a blocking thread on a
/// cache miss, remembers non-personal answers, and updates `found` only if `run` is still current.
async fn find_files_with<F>(
    run: u64,
    place: Place,
    query: Query,
    search: &FileSearch,
    now: impl Fn() -> Instant,
    run_search: F,
) -> Result<Vec<FoundFile>, Problem>
where
    F: FnOnce(Place, Query, CancelFlag) -> Result<Vec<FoundFile>, Problem> + Send + 'static,
{
    let (cancel, remembered) = {
        let mut search = lock(&search.0);
        (search.take(run).ok_or(Problem::Unavailable)?, search.remembered(place, &query, now()))
    };
    let files = match remembered {
        Some(files) => files,
        None => {
            let asked = query.clone();
            let files = tauri::async_runtime::spawn_blocking(move || run_search(place, asked, cancel))
                .await
                .unwrap_or(Err(Problem::Unavailable))?;
            lock(&search.0).remember(place, &query, &files, now());
            files
        }
    };
    lock(&search.0).keep(run, &files);
    Ok(files)
}

/// Tauri-free core of [`read_sites`]: runs `run_read` on a blocking thread and maps panics or `None` to `Err(())`.
async fn read_sites_with<F>(sites: Vec<String>, run_read: F) -> Result<Vec<SiteStatus>, ()>
where
    F: FnOnce(Vec<String>, CancelFlag) -> Option<Vec<SiteStatus>> + Send + 'static,
{
    tauri::async_runtime::spawn_blocking(move || run_read(sites, cancel_flag())).await.ok().flatten().ok_or(())
}

/// Tauri-free core of [`open_torrent`]: verifies `url` is a torrent in the current search before calling `open_url`.
fn open_torrent_with<E>(
    url: String,
    search: &FileSearch,
    open_url: impl FnOnce(String) -> Result<(), E>,
) -> Result<(), String> {
    let listed = lock(&search.0).found.get(&url).is_some_and(FoundFile::is_torrent);
    if !listed {
        return Err("This torrent isn't listed any more. Search again.".into());
    }
    open_url(url).map_err(|_| "No app on this PC opens torrents.".into())
}

/// Tauri-free core of [`stop_finding_files`]: advances `search` to `run` if newer, canceling the prior run and clearing
/// its listed files.
fn stop_finding_files_with(run: u64, search: &FileSearch) {
    lock(&search.0).take(run);
}

/// Tauri-free core of [`save_found_file`]: verifies `url` is in the current search and downloadable before calling
/// `enqueue`.
fn save_found_file_with(
    url: String,
    search: &FileSearch,
    folder: &Path,
    enqueue: impl FnOnce(NewDownload) -> TaskView,
) -> Result<Vec<TaskView>, String> {
    let file = lock(&search.0).found.get(&url).cloned().ok_or("This file isn't listed any more. Search again.")?;
    let new = files::download(&file, folder).ok_or("Chaya can't save this yet.")?;
    Ok(vec![enqueue(new)])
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
    let engine = lookups.engine.clone();
    find_files_with(run, place, query, &search, Instant::now, move |place, asked, cancel| {
        engine.search_files(place, &asked, &cancel)
    })
    .await
}

/// Reads the person's own sites, which the window keeps, and says how much of each is known; any other is forgotten.
#[tauri::command]
pub async fn read_sites(sites: Vec<String>, lookups: State<'_, Lookups>) -> Result<Vec<SiteStatus>, ()> {
    let engine = lookups.engine.clone();
    read_sites_with(sites, move |sites, cancel| engine.read_sites(&sites, &cancel)).await
}

/// Opens a torrent, which the search on show listed, in the app Windows has for them.
#[tauri::command]
pub fn open_torrent(url: String, app: AppHandle, search: State<'_, FileSearch>) -> Result<(), String> {
    open_torrent_with(url, &search, |url| app.opener().open_url(url, None::<&str>))
}

/// The window closed its search: `run` is the number after it, which nothing searches for yet.
#[tauri::command]
pub fn stop_finding_files(run: u64, search: State<'_, FileSearch>) {
    stop_finding_files_with(run, &search);
}

/// Saves the file at `url`, which the search on show listed.
#[tauri::command]
pub fn save_found_file(
    url: String,
    search: State<'_, FileSearch>,
    downloads: State<'_, Downloads>,
) -> Result<Vec<TaskView>, String> {
    save_found_file_with(url, &search, &downloads.folder, |new| TaskView::from(&downloads.manager.add(new)))
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicUsize, Ordering as AtomicOrdering};
    use std::sync::{mpsc, Arc};

    use chaya_core::download::manager::Kind;
    use chaya_core::library::Site;

    use super::*;

    fn file(name: &str) -> FoundFile {
        let answer = format!(r#"{{"results": [{{"name": "{name}", "url": "https://files.example/{name}"}}]}}"#);
        files::parse(Place::Odcrawler, &answer).unwrap().remove(0)
    }

    fn torrent(name: &str, hash: &str) -> FoundFile {
        let answer = format!(
            r#"{{"results": [{{"name": "{name}", "url": "magnet:?xt=urn:btih:{hash}", "link": true, "seeds": 5}}]}}"#
        );
        files::parse(Place::Torrents, &answer).unwrap().remove(0)
    }

    fn link_entry(name: &str, url: &str, page: bool) -> FoundFile {
        let answer = format!(r#"{{"results": [{{"name": "{name}", "url": "{url}", "link": true, "page": {page}}}]}}"#);
        files::parse(Place::Mine, &answer).unwrap().remove(0)
    }

    fn query(words: &str) -> Query {
        Query { words: words.into(), ..Query::default() }
    }

    fn view_for(new: &NewDownload) -> TaskView {
        TaskView {
            id: 1,
            title: new.title.clone(),
            choice: new.choice.clone(),
            kind: new.kind,
            site: Site::Other,
            added: 0,
            ended: None,
            file_name: new.file_name.clone(),
            folder: new.folder.display().to_string(),
            thumbnail: new.thumbnail.clone(),
            group: new.group.clone(),
            state: "queued",
            error: None,
            retryable: false,
            done: 0,
            total: new.source.expected_size,
            step: None,
            archive: None,
            own: false,
        }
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
        let (start, moon) = (Instant::now(), query("moon"));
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

    #[test]
    fn find_files_rejects_stale_run_without_calling_engine() {
        tauri::async_runtime::block_on(async {
            let search = FileSearch::default();
            stop_finding_files_with(2, &search);
            let calls = Arc::new(AtomicUsize::new(0));
            let called = calls.clone();

            let result = find_files_with(1, Place::Archive, query("moon"), &search, Instant::now, move |_, _, _| {
                called.fetch_add(1, AtomicOrdering::SeqCst);
                Ok(vec![file("moon.mp4")])
            })
            .await;

            assert_eq!(result, Err(Problem::Unavailable));
            assert_eq!(calls.load(AtomicOrdering::SeqCst), 0);
            assert!(lock(&search.0).found.is_empty());
        });
    }

    #[test]
    fn find_files_caches_for_five_minutes_and_populates_found_on_cache_hit() {
        tauri::async_runtime::block_on(async {
            let search = FileSearch::default();
            let start = Instant::now();
            let now = Arc::new(Mutex::new(start));
            let clock = {
                let now = now.clone();
                move || *lock(&now)
            };
            let calls = Arc::new(AtomicUsize::new(0));

            let first = {
                let calls = calls.clone();
                find_files_with(1, Place::Archive, query("moon"), &search, clock.clone(), move |place, asked, _| {
                    calls.fetch_add(1, AtomicOrdering::SeqCst);
                    assert_eq!(place, Place::Archive);
                    assert_eq!(asked.words, "moon");
                    Ok(vec![file("moon.mp4")])
                })
                .await
            };
            assert_eq!(first, Ok(vec![file("moon.mp4")]));
            assert_eq!(calls.load(AtomicOrdering::SeqCst), 1);

            // Within 5 minutes, even with different `sites`, a newer run gets a cache hit and populates `found`.
            *lock(&now) = start + Duration::from_secs(299);
            let with_sites = Query { sites: vec!["https://own.example/".into()], ..query("moon") };
            let second = {
                let calls = calls.clone();
                find_files_with(2, Place::Archive, with_sites, &search, clock.clone(), move |_, _, _| {
                    calls.fetch_add(1, AtomicOrdering::SeqCst);
                    Ok(vec![file("should-not-run.mp4")])
                })
                .await
            };
            assert_eq!(second, Ok(vec![file("moon.mp4")]));
            assert_eq!(calls.load(AtomicOrdering::SeqCst), 1, "must serve from cache without calling engine");
            assert!(
                lock(&search.0).found.contains_key("https://files.example/moon.mp4"),
                "cache hit must still allow saving the file in the new run"
            );

            // At 5 minutes, the cached entry expires and the engine is called again.
            *lock(&now) = start + Duration::from_secs(300);
            let third = {
                let calls = calls.clone();
                find_files_with(3, Place::Archive, query("moon"), &search, clock, move |_, _, _| {
                    calls.fetch_add(1, AtomicOrdering::SeqCst);
                    Ok(vec![file("fresh.mp4")])
                })
                .await
            };
            assert_eq!(third, Ok(vec![file("fresh.mp4")]));
            assert_eq!(calls.load(AtomicOrdering::SeqCst), 2);
            assert!(!lock(&search.0).found.contains_key("https://files.example/moon.mp4"));
            assert!(lock(&search.0).found.contains_key("https://files.example/fresh.mp4"));
        });
    }

    #[test]
    fn find_files_never_caches_mine_or_known_places() {
        tauri::async_runtime::block_on(async {
            let search = FileSearch::default();
            let start = Instant::now();
            let clock = move || start;
            let mut run = 0;

            for place in [Place::Mine, Place::Known] {
                let calls = Arc::new(AtomicUsize::new(0));
                for step in 1..=2 {
                    run += 1;
                    let calls = calls.clone();
                    let name = format!("{}-{step}.mp4", place.id());
                    let expected = file(&name);
                    let returned = expected.clone();
                    let res = find_files_with(run, place, query("moon"), &search, clock, move |_, _, _| {
                        calls.fetch_add(1, AtomicOrdering::SeqCst);
                        Ok(vec![returned])
                    })
                    .await;
                    assert_eq!(res, Ok(vec![expected]));
                }
                assert_eq!(
                    calls.load(AtomicOrdering::SeqCst),
                    2,
                    "{place:?} must bypass cache and query engine every time"
                );
            }
        });
    }

    #[test]
    fn find_files_late_answer_caches_result_without_polluting_newer_run_found_allowlist() {
        tauri::async_runtime::block_on(async {
            let search = Arc::new(FileSearch::default());
            let start = Instant::now();
            let clock = move || start;
            let (started_tx, started_rx) = mpsc::channel();
            let (release_tx, release_rx) = mpsc::channel();

            let search_for_first = search.clone();
            let first = tauri::async_runtime::spawn(async move {
                find_files_with(1, Place::Archive, query("moon"), &search_for_first, clock, move |_, _, cancel| {
                    started_tx.send(()).unwrap();
                    release_rx.recv().unwrap();
                    assert!(cancel.load(Ordering::Acquire), "newer run must cancel the in-flight search");
                    Ok(vec![file("late.mp4")])
                })
                .await
            });

            started_rx.recv().unwrap();

            // Run 2 starts while run 1 is still in flight, canceling run 1 and populating its own file.
            let second = find_files_with(2, Place::Archive, query("sun"), &search, clock, move |_, _, _| {
                Ok(vec![file("sun.mp4")])
            })
            .await;
            assert_eq!(second, Ok(vec![file("sun.mp4")]));

            // Release run 1 so its late answer arrives after run 2 is active.
            release_tx.send(()).unwrap();
            let first_result = first.await.unwrap();
            assert_eq!(first_result, Ok(vec![file("late.mp4")]));

            // Run 1's late file must NOT be in run 2's allowlist, while run 2's file remains saveable.
            let folder = PathBuf::from("/tmp/downloads");
            assert_eq!(
                save_found_file_with("https://files.example/late.mp4".into(), &search, &folder, |_| {
                    panic!("late file must not be enqueued")
                }),
                Err("This file isn't listed any more. Search again.".into())
            );
            assert!(lock(&search.0).found.contains_key("https://files.example/sun.mp4"));

            // Yet run 1's non-personal late answer WAS remembered in the cache for a later search for "moon".
            let engine_calls = Arc::new(AtomicUsize::new(0));
            let calls = engine_calls.clone();
            let third = find_files_with(3, Place::Archive, query("moon"), &search, clock, move |_, _, _| {
                calls.fetch_add(1, AtomicOrdering::SeqCst);
                Ok(vec![file("unexpected.mp4")])
            })
            .await;
            assert_eq!(third, Ok(vec![file("late.mp4")]));
            assert_eq!(engine_calls.load(AtomicOrdering::SeqCst), 0);
            assert!(lock(&search.0).found.contains_key("https://files.example/late.mp4"));
        });
    }

    #[test]
    fn find_files_propagates_engine_errors_without_caching_and_maps_panics_to_unavailable() {
        tauri::async_runtime::block_on(async {
            let search = FileSearch::default();
            let start = Instant::now();
            let clock = move || start;

            for (idx, problem) in [Problem::Network, Problem::RateLimited, Problem::Unavailable].into_iter().enumerate()
            {
                let run = (idx as u64) + 1;
                let res =
                    find_files_with(run, Place::Archive, query("moon"), &search, clock, move |_, _, _| Err(problem))
                        .await;
                assert_eq!(res, Err(problem));
            }

            // A blocking panic maps to Problem::Unavailable.
            let panicked = find_files_with(4, Place::Archive, query("moon"), &search, clock, move |_, _, _| {
                panic!("simulated engine panic");
            })
            .await;
            assert_eq!(panicked, Err(Problem::Unavailable));

            // None of the errors were cached, so a subsequent run calls the engine and succeeds.
            let calls = Arc::new(AtomicUsize::new(0));
            let called = calls.clone();
            let ok = find_files_with(5, Place::Archive, query("moon"), &search, clock, move |_, _, _| {
                called.fetch_add(1, AtomicOrdering::SeqCst);
                Ok(vec![file("moon.mp4")])
            })
            .await;
            assert_eq!(ok, Ok(vec![file("moon.mp4")]));
            assert_eq!(calls.load(AtomicOrdering::SeqCst), 1);
        });
    }

    #[test]
    fn read_sites_returns_statuses_and_maps_none_and_panics_to_err() {
        tauri::async_runtime::block_on(async {
            let expected = vec![
                SiteStatus {
                    address: "https://files.example/".into(),
                    count: 12,
                    whole: true,
                    plugin: false,
                    problem: None,
                },
                SiteStatus {
                    address: "https://plugin.example/".into(),
                    count: 0,
                    whole: false,
                    plugin: true,
                    problem: Some("not_a_plugin".into()),
                },
            ];
            let returned = expected.clone();
            let ok = read_sites_with(
                vec!["https://files.example/".into(), "https://plugin.example/".into()],
                move |sites, cancel| {
                    assert_eq!(sites, vec!["https://files.example/", "https://plugin.example/"]);
                    assert!(!cancel.load(Ordering::Acquire));
                    Some(returned)
                },
            )
            .await;
            assert_eq!(ok, Ok(expected));

            let none = read_sites_with(vec!["https://files.example/".into()], move |_, _| None).await;
            assert_eq!(none, Err(()));

            let panicked = read_sites_with(vec!["https://files.example/".into()], move |_, _| {
                panic!("simulated read_sites panic");
            })
            .await;
            assert_eq!(panicked, Err(()));
        });
    }

    #[test]
    fn open_torrent_enforces_allowlist_torrent_check_and_maps_opener_failure() {
        let search = FileSearch::default();
        let magnet = torrent("Ubuntu", "aa11");
        let regular = file("moon.mp4");
        let page = link_entry("Watch page", "https://video.example/watch", true);
        let non_link_magnet = files::parse(
            Place::Mine,
            r#"{"results": [{"name": "Plugin magnet", "url": "magnet:?xt=urn:btih:bb22", "link": false}]}"#,
        )
        .unwrap()
        .remove(0);

        {
            let mut inner = lock(&search.0);
            inner.take(1);
            inner.keep(1, &[magnet.clone(), regular.clone(), page.clone(), non_link_magnet.clone()]);
        }

        // Unlisted, non-torrent file, and web link are all rejected without calling opener.
        for bad_url in ["magnet:?xt=urn:btih:unlisted", regular.url.as_str(), page.url.as_str()] {
            let mut opened = false;
            let err = open_torrent_with(bad_url.into(), &search, |_| -> Result<(), ()> {
                opened = true;
                Ok(())
            });
            assert_eq!(err, Err("This torrent isn't listed any more. Search again.".into()));
            assert!(!opened, "opener must never run for {bad_url}");
        }

        // Listed torrent invokes opener with exact magnet URL, regardless of `link`.
        for listed_magnet in [&magnet, &non_link_magnet] {
            let mut opened_url = None;
            let ok = open_torrent_with(listed_magnet.url.clone(), &search, |url| -> Result<(), ()> {
                opened_url = Some(url);
                Ok(())
            });
            assert_eq!(ok, Ok(()));
            assert_eq!(opened_url.as_deref(), Some(listed_magnet.url.as_str()));
        }

        // Opener failure maps to the user-facing torrent app message.
        let err = open_torrent_with(magnet.url.clone(), &search, |_| Err("missing handler"));
        assert_eq!(err, Err("No app on this PC opens torrents.".into()));

        // A superseded run clears the allowlist and rejects the previously listed torrent.
        stop_finding_files_with(2, &search);
        let mut opened = false;
        let err = open_torrent_with(magnet.url, &search, |_| -> Result<(), ()> {
            opened = true;
            Ok(())
        });
        assert_eq!(err, Err("This torrent isn't listed any more. Search again.".into()));
        assert!(!opened);
    }

    #[test]
    fn stop_finding_files_cancels_active_flag_clears_found_and_ignores_older_runs() {
        let search = FileSearch::default();
        let active_flag = {
            let mut inner = lock(&search.0);
            let flag = inner.take(3).unwrap();
            inner.keep(3, &[file("moon.mp4")]);
            flag
        };

        // Older and equal runs must neither cancel the active flag nor clear `found`.
        stop_finding_files_with(2, &search);
        stop_finding_files_with(3, &search);
        assert!(!active_flag.load(Ordering::Acquire));
        assert!(lock(&search.0).found.contains_key("https://files.example/moon.mp4"));

        // Newer run cancels the active flag, clears `found`, and causes older runs to be rejected.
        stop_finding_files_with(4, &search);
        assert!(active_flag.load(Ordering::Acquire));
        assert!(lock(&search.0).found.is_empty());
        assert!(lock(&search.0).take(3).is_none());
    }

    #[test]
    fn save_found_file_enforces_allowlist_rejects_links_and_queues_valid_file() {
        let search = FileSearch::default();
        let folder = PathBuf::from("/tmp/chaya-downloads");
        let video = file("moon.mp4");
        let page_link = link_entry("Found page", "https://pages.example/post", true);
        let page_only = files::parse(
            Place::Mine,
            r#"{"results": [{"name": "Page only", "url": "https://pages.example/only", "link": false, "page": true}]}"#,
        )
        .unwrap()
        .remove(0);
        let video_link = link_entry("Video link", "https://video.example/clip", false);
        let magnet = torrent("Ubuntu", "aa11");
        let non_link_magnet = files::parse(
            Place::Mine,
            r#"{"results": [{"name": "Plugin torrent", "url": "magnet:?xt=urn:btih:cc33", "link": false}]}"#,
        )
        .unwrap()
        .remove(0);

        {
            let mut inner = lock(&search.0);
            inner.take(1);
            inner.keep(
                1,
                &[
                    video.clone(),
                    page_link.clone(),
                    page_only.clone(),
                    video_link.clone(),
                    magnet.clone(),
                    non_link_magnet.clone(),
                ],
            );
        }

        // Unlisted URL is rejected before queuing.
        let mut queued = false;
        let err = save_found_file_with("https://files.example/unlisted.mp4".into(), &search, &folder, |new| {
            queued = true;
            view_for(&new)
        });
        assert_eq!(err, Err("This file isn't listed any more. Search again.".into()));
        assert!(!queued);

        // Links, pages (even with `link: false`), and torrents (even with `link: false`) are rejected by `files::download`.
        for entry in [&page_link, &page_only, &video_link, &magnet, &non_link_magnet] {
            let mut queued = false;
            let err = save_found_file_with(entry.url.clone(), &search, &folder, |new| {
                queued = true;
                view_for(&new)
            });
            assert_eq!(err, Err("Chaya can't save this yet.".into()));
            assert!(!queued, "must not enqueue non-file entry {}", entry.url);
        }

        // Valid listed file is converted via `files::download` and queued.
        let mut received = None;
        let ok = save_found_file_with(video.url.clone(), &search, &folder, |new| {
            let view = view_for(&new);
            received = Some(new);
            view
        });
        let views = ok.expect("valid listed file must queue");
        let new = received.expect("enqueue callback must receive NewDownload");
        assert_eq!(new.title, "moon");
        assert_eq!(new.folder, folder);
        assert_eq!(new.source.url, video.url);
        assert_eq!(new.kind, Kind::File);
        assert_eq!(views.len(), 1);
        assert_eq!(views[0].title, "moon");
        assert_eq!(views[0].state, "queued");

        // After a newer run / stop, the previously listed file can no longer be saved.
        stop_finding_files_with(2, &search);
        let mut queued = false;
        let err = save_found_file_with(video.url, &search, &folder, |new| {
            queued = true;
            view_for(&new)
        });
        assert_eq!(err, Err("This file isn't listed any more. Search again.".into()));
        assert!(!queued);
    }
}

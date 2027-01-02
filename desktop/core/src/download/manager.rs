//! Every download and its state, as on the phone (`DownloadManager`):
//!
//!   Queued → Downloading ⇄ Paused → Completed | Failed
//!
//! Up to three run at once; the rest wait their turn. The list is kept in a JSON file and written on every
//! change of state (progress stays in memory). A download that was running when the app closed comes back
//! paused, its `.part` file ready to continue. Cancelling deletes what arrived; removing a finished download
//! from the list keeps its file.
//!
//! The person's own videos and sounds (`own`) are listed here too, as finished entries pointing at the file where it
//! is: their source is the file itself (`file:///…`), so nothing ever fetches them, and an older Chaya that reads the
//! list keeps them as they are.

use std::collections::{HashMap, HashSet};
use std::fs::OpenOptions;
use std::future::Future;
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::runtime::Handle;
use tokio::sync::{watch, Semaphore};

use crate::chapters::Chapter;
use crate::copied::Wanted;
use crate::engine::{cancel_flag, CancelFlag, CancelOnDrop};
use crate::library::{site_of, Site};
use crate::media::LookupFrom;
use crate::playlist::wanted_label;
use crate::subtitles::{self, FromSite};

use super::archive::{self, Account, ArchiveProgress, ListRequest, Listed, Lister, Packed};
use super::error::DownloadError;
use super::http::{self, Outcome, Progress, Source};
use super::join::Joiner;
use super::names;
use super::pieces;
use super::stream;
use super::torrent::{self, RqbitDownloader, TorrentCallbacks, TorrentDownloader, TorrentOutcome};
use crate::own;

pub const AT_ONCE: usize = 3;
/// Maximum number of deferred playlist video lookups running at the same time.
pub const DEFERRED_LOOKUPS_AT_ONCE: usize = 2;
/// How often progress reaches the window.
const PROGRESS_EVERY: Duration = Duration::from_millis(250);
/// How long a video's subtitles may take to arrive, and how big they may be.
const SUBTITLES_WITHIN: Duration = Duration::from_secs(30);
const SUBTITLES_AT_MOST: u64 = 20 * 1024 * 1024;
/// How long a paused or cancelled archive listing gets to notice `folder/stop` gracefully before its cancel flag
/// kills Python (`Engine::list_profile`).
const LISTING_STOP_GRACE: Duration = Duration::from_secs(2);
/// Waits between bounded retries when renaming `downloads.json.saving` over `downloads.json` hits a transient lock.
const SAVE_RENAME_RETRY_WAITS: [Duration; 4] =
    [Duration::from_millis(20), Duration::from_millis(50), Duration::from_millis(100), Duration::from_millis(200)];

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Video,
    Audio,
    Picture,
    /// Everything an account has posted, as one ZIP.
    Archive,
    /// Any other file, found by name (`files`): a document, a ZIP, an app.
    File,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "state", content = "error", rename_all = "lowercase")]
pub enum State {
    Queued,
    Downloading,
    Paused,
    Completed,
    Failed(DownloadError),
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Task {
    pub id: u64,
    pub title: String,
    /// The link that was looked up, so Retry can look it up again for a fresh address.
    pub page_url: String,
    /// The lookup that found the tracks, including whether it used the person's sign-in.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lookup_from: Option<LookupFrom>,
    /// The choice it was saved as: "720p", "Audio only", or a post's "Picture 3".
    pub choice: String,
    pub kind: Kind,
    pub path: PathBuf,
    pub source: Source,
    pub thumbnail: Option<String>,
    /// The post it came from, so a post's files stay together.
    pub group: Option<String>,
    #[serde(flatten)]
    pub state: State,
    pub done: u64,
    pub total: Option<u64>,
    /// Seconds since 1970, when it was added.
    pub added: u64,
    /// Seconds since 1970, when it was saved or failed; None while it runs, and for downloads kept before this was.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ended: Option<u64>,
    /// For a quality whose picture and sound come apart: the sound, fetched after the picture (`source`) and
    /// joined to it.
    #[serde(default)]
    pub sound: Option<Source>,
    /// Where a joined download has got to.
    #[serde(default)]
    pub step: Option<Step>,
    /// For a ZIP of an account's posts: the account (`archive`). Its `source` is then unused.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub account: Option<Account>,
    /// How far a ZIP has got while it runs; worked out again from its folder, so never stored.
    #[serde(skip)]
    pub archive: Option<ArchiveProgress>,
    /// The site's subtitles, saved next to the file once it is whole ("name.en.srt").
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subtitles: Option<FromSite>,
    /// Quality cap for a deferred download (e.g. a playlist video) whose media address is looked up only when its
    /// turn in the queue comes. Cleared once resolved into `source` and final `path`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deferred: Option<Wanted>,
}

/// The steps of a download whose picture and sound come apart, or that is a stream. What is left is decided
/// from the files that exist ("name.picture", "name.sound", "name.stream"), so pause, a closed app and Retry
/// all carry on from the right place.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Step {
    /// Looking up a deferred video's stream address when its turn comes.
    Finding,
    Picture,
    Sound,
    Joining,
    /// A stream that arrived whole, being copied into an MP4.
    Saving,
    /// Looking for peers for a torrent download.
    FindingPeers,
    /// Packing a many-file torrent into a single ZIP.
    Packing,
}

impl Task {
    /// Strips credential headers (`Cookie`, `Authorization`, `Proxy-Authorization`) from every header map on the task.
    /// Called when loading `downloads.json` so lists written by older versions are scrubbed on startup.
    fn scrub_credentials(&mut self) {
        self.source.headers = http::without_credentials(&self.source.headers);
        if let Some(sound) = &mut self.sound {
            sound.headers = http::without_credentials(&sound.headers);
        }
        if let Some(subtitles) = &mut self.subtitles {
            subtitles.headers = http::without_credentials(&subtitles.headers);
        }
    }

    /// One of the person's own files, listed where it is (`Manager::add_own`), not downloaded.
    pub fn is_own(&self) -> bool {
        self.source.url.starts_with("file:")
    }

    /// Whether this task is a BitTorrent magnet download.
    pub fn is_torrent(&self) -> bool {
        torrent::link::is_one(&self.source.url)
    }

    /// Where an unfinished torrent keeps its downloaded `files/` and `resume` metadata (`<path>.files`).
    pub fn torrent_folder(&self) -> PathBuf {
        archive::folder_of(&self.path)
    }

    /// Older tasks saved from a video link can be looked up without sign-in.
    pub fn lookup_from(&self) -> Option<LookupFrom> {
        self.lookup_from.clone().or_else(|| {
            if self.account.is_some() || self.source.session || self.is_own() || self.is_torrent() {
                return None;
            }
            crate::links::match_any_media(&self.page_url).map(|_| LookupFrom::Link { sign_in: false })
        })
    }

    pub fn part_path(&self) -> PathBuf {
        with_suffix(&self.path, ".part")
    }

    /// "name.picture" or "name.sound", one half of a joined download, or "name.stream", a stream before it
    /// becomes an MP4; each once whole.
    fn half(&self, which: &str) -> PathBuf {
        with_suffix(&self.path, &format!(".{which}"))
    }

    /// Every file a download leaves on the way to its own: the `.part`, the halves, and their piece logs.
    fn leftovers(&self) -> Vec<PathBuf> {
        let mut files = vec![self.part_path()];
        for half in [self.half("picture"), self.half("sound"), self.half("stream")] {
            files.push(with_suffix(&half, ".part"));
            files.push(half);
        }
        let logs: Vec<PathBuf> =
            files.iter().flat_map(|f| [pieces::log_path(f), stream::log_path(f), stream::log_tmp_path(f)]).collect();
        files.extend(logs);
        files
    }
}

async fn discard_track(task: &Task, whole: Option<&Path>) -> Result<(), DownloadError> {
    let part = if let Some(whole) = whole {
        http::remove(whole).await?;
        with_suffix(whole, ".part")
    } else {
        task.part_path()
    };
    http::remove(&part).await?;
    http::remove(&pieces::log_path(&part)).await?;
    http::remove(&stream::log_path(&part)).await?;
    http::remove(&stream::log_tmp_path(&part)).await
}

fn with_suffix(path: &Path, suffix: &str) -> PathBuf {
    let mut name = path.file_name().unwrap_or_default().to_os_string();
    name.push(suffix);
    path.with_file_name(name)
}

/// A download as the window shows it.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TaskView {
    pub id: u64,
    pub title: String,
    pub choice: String,
    pub kind: Kind,
    /// The site it came from, for the list's site filter.
    pub site: Site,
    /// When it was added, and when it was saved or failed (seconds since 1970), for the list's sections.
    pub added: u64,
    pub ended: Option<u64>,
    pub file_name: String,
    pub folder: String,
    pub thumbnail: Option<String>,
    pub group: Option<String>,
    /// "queued", "downloading", "paused", "completed" or "failed".
    pub state: &'static str,
    /// Why it failed, in words.
    pub error: Option<String>,
    pub retryable: bool,
    pub done: u64,
    pub total: Option<u64>,
    /// "picture", "sound" or "joining", for a download whose picture and sound come apart; "saving" for a
    /// stream being copied into an MP4.
    pub step: Option<Step>,
    /// For a ZIP of an account's posts, while it runs: files found, and saved so far.
    pub archive: Option<ArchiveProgress>,
    /// One of the person's own files, listed where it is: taking it off the list never touches it.
    pub own: bool,
}

impl From<&Task> for TaskView {
    fn from(task: &Task) -> TaskView {
        let (state, error) = match task.state {
            State::Queued => ("queued", None),
            State::Downloading => ("downloading", None),
            State::Paused => ("paused", None),
            State::Completed => ("completed", None),
            State::Failed(error) => ("failed", Some(error)),
        };
        TaskView {
            id: task.id,
            title: task.title.clone(),
            choice: task.choice.clone(),
            kind: task.kind,
            site: if task.is_own() { Site::Pc } else { site_of(&task.page_url, &task.source.url) },
            added: task.added,
            ended: task.ended,
            file_name: task.path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default(),
            folder: task.path.parent().map(|f| f.display().to_string()).unwrap_or_default(),
            thumbnail: task.thumbnail.clone(),
            group: task.group.clone(),
            state,
            error: error.map(DownloadError::message),
            retryable: error.is_some_and(|error| {
                error.retryable() && (!error.refused() || task.lookup_from().is_some() || task.account.is_some())
            }),
            done: task.done,
            total: task.total,
            step: task.step.filter(|_| task.state == State::Downloading),
            archive: task.archive.filter(|_| task.state == State::Downloading),
            own: task.is_own(),
        }
    }
}

/// What the window asked to save.
#[derive(Clone, Debug)]
pub struct NewDownload {
    pub title: String,
    pub page_url: String,
    pub lookup_from: Option<LookupFrom>,
    pub choice: String,
    pub kind: Kind,
    /// The name it is saved as; made unique in `folder`.
    pub file_name: String,
    pub folder: PathBuf,
    pub source: Source,
    /// The sound to join to `source`, for a quality whose picture and sound come apart.
    pub sound: Option<Source>,
    pub thumbnail: Option<String>,
    pub group: Option<String>,
    /// The site's subtitles for it, saved next to it once it is whole.
    pub subtitles: Option<FromSite>,
}

/// An account to save as one ZIP.
#[derive(Clone, Debug)]
pub struct NewArchive {
    pub account: Account,
    pub title: String,
    /// The account's page.
    pub page_url: String,
    /// The name it is saved as ("someone (Instagram).zip"); made unique in `folder`.
    pub file_name: String,
    pub folder: PathBuf,
}

/// A BitTorrent magnet link to save in `folder`.
#[derive(Clone, Debug)]
pub struct NewTorrent {
    pub magnet: String,
    pub title: Option<String>,
    pub page_url: String,
    pub folder: PathBuf,
    pub thumbnail: Option<String>,
}

/// One video queued from a playlist or channel before its stream address is looked up.
#[derive(Clone, Debug)]
pub struct NewDeferred {
    pub title: String,
    pub page_url: String,
    pub wanted: Wanted,
    pub folder: PathBuf,
    pub thumbnail: Option<String>,
}

impl From<NewDeferred> for NewDownload {
    /// The row a deferred video has until its turn comes: no address yet, and a name from its title.
    fn from(new: NewDeferred) -> Self {
        let (kind, ext) = if new.wanted == Wanted::Sound { (Kind::Audio, "m4a") } else { (Kind::Video, "mp4") };
        NewDownload {
            file_name: names::file_name(&new.title, None, ext),
            title: new.title,
            page_url: new.page_url,
            lookup_from: Some(LookupFrom::Link { sign_in: false }),
            choice: wanted_label(new.wanted).into(),
            kind,
            folder: new.folder,
            source: Source::default(),
            sound: None,
            thumbnail: new.thumbnail,
            group: None,
            subtitles: None,
        }
    }
}

/// Resolved tracks and metadata returned by a [`DeferredResolver`] when a queued video's turn arrives.
#[derive(Clone, Debug)]
pub struct ResolvedDeferred {
    pub title: Option<String>,
    pub choice: String,
    pub kind: Kind,
    pub file_name: String,
    pub source: Source,
    pub sound: Option<Source>,
    pub thumbnail: Option<String>,
    pub subtitles: Option<FromSite>,
    pub chapters: Vec<Chapter>,
}

/// Looks up one deferred video's watch address signed out when its turn in the queue arrives.
pub type DeferredResolver = Arc<
    dyn Fn(Task, Wanted, CancelFlag) -> Pin<Box<dyn Future<Output = Result<ResolvedDeferred, DownloadError>> + Send>>
        + Send
        + Sync,
>;

/// A download's addresses, from looking its link up again: the sites' addresses expire.
#[derive(Clone, Debug, PartialEq)]
pub struct Fresh {
    pub source: Source,
    pub sound: Option<Source>,
    pub subtitles: Option<FromSite>,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Event {
    /// Boxed: a task is large next to the other events, which come many times a second.
    Changed(Box<Task>),
    /// Fires once per completed download after site subtitle handling settles (immediately when there are no site
    /// subtitles, or after `save_subtitles` finishes when there are). Never fires for a cancelled or removed download.
    SubtitlesSettled(Box<Task>),
    Progress {
        id: u64,
        done: u64,
        total: Option<u64>,
        bytes_per_second: u64,
    },
    Removed(u64),
}

type Listener = Box<dyn Fn(Event) + Send + Sync>;

/// Looks the original link up again. The app can supply the sign-in the person chose.
pub type Refresh = Arc<dyn Fn(Task) -> Pin<Box<dyn Future<Output = Option<Fresh>> + Send>> + Send + Sync>;

#[derive(Debug, PartialEq, Eq)]
enum RefreshOutcome {
    NotTried,
    Fresh,
    KeptOld,
}

/// Freshness of an archive's `list.jsonl` in the current run.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ArchiveList {
    /// The list from the start of the archive (freshly listed when none existed, or reused from disk).
    Initial,
    /// Re-listed once in this run after an expired-address refusal or on Try again.
    Refreshed,
}

#[derive(Debug, PartialEq, Eq)]
enum EntryOutcome {
    /// Fetched whole, or permanently gone (HTTP 404 or exhausted non-network/5xx error).
    Done,
    /// Paused or cancelled.
    Stopped,
    /// Refused with an expired-address status (HTTP 401, 403, or 410).
    Expired(DownloadError),
}

/// The browser's own headers for an address (its cookies and user agent), for a source saved from a page. It may
/// wait on the browser, so it is called off the runtime's threads.
pub type Session = Arc<dyn Fn(&str) -> Vec<(String, String)> + Send + Sync>;

/// Active or cancelled-draining worker state held in `Inner::running` until `Manager::run` finishes
/// (including `delete_leftovers` on cancel).
struct Running {
    stop: watch::Sender<bool>,
    path: PathBuf,
    /// True after `finish_file` moves `.part` to its final path while `commit_completed` persists `State::Completed`.
    /// While true, `pause`, `pause_all`, and `pause_all_and_wait` leave the task finishing rather than overwriting it
    /// to `State::Paused`.
    finishing: bool,
}

#[derive(Clone)]
pub struct Manager {
    inner: Arc<Inner>,
}

struct Inner {
    client: Client,
    runtime: Handle,
    store: PathBuf,
    at_once: usize,
    listener: Listener,
    /// Serializes writes to `downloads.json.saving` and `downloads.json`.
    /// Always acquired before `tasks` to prevent deadlocks.
    save_lock: Mutex<()>,
    tasks: Mutex<Vec<Task>>,
    /// Strictly monotonic task ID counter; cancelled or removed IDs are never reused in this session.
    next_id: AtomicU64,
    /// Downloads waiting for a fresh lookup when their turn comes.
    retries: Mutex<HashSet<u64>>,
    refresh: Mutex<Option<Refresh>>,
    /// The stop signal and reserved destination path of each download that is running. A stopped or cancelled
    /// download stays here until its transfer has really stopped and (if cancelled) `delete_leftovers` has
    /// finished, so resuming or re-adding straight away never starts a second transfer into the same file.
    running: Mutex<HashMap<u64, Running>>,
    /// Set under `running`'s lock once Chaya is closing: `take_next_queued` starts no new downloads after this.
    closing: AtomicBool,
    /// Notified whenever `running` becomes empty, so `pause_all_and_wait` wakes as soon as active workers exit.
    idle: Condvar,
    /// What joins picture and sound, and turns streams into MP4s; without it, such downloads fail.
    joiner: Mutex<Option<Joiner>>,
    /// The browser's sign-in, for sources saved from a page; without it, they are fetched without one.
    session: Mutex<Option<Session>>,
    /// `downloads.json` was there at the start but could not be read or moved aside, so what it holds is not in
    /// `tasks`: the next save moves it aside before it writes. Read and changed only under `save_lock`.
    unread_store: std::sync::atomic::AtomicBool,
    /// What lists an account for its ZIP; without it, such downloads fail.
    lister: Mutex<Option<Lister>>,
    /// Resolves deferred playlist videos when their turn comes; without it, such downloads fail.
    deferred_resolver: Mutex<Option<DeferredResolver>>,
    /// Bounds concurrent deferred video lookups so a large playlist looks up only a few at once.
    deferred_sem: Arc<Semaphore>,
    /// Embedded BitTorrent engine (lazy session: starts on first active torrent, closes when the last stops).
    torrents: Mutex<Arc<dyn TorrentDownloader>>,
    #[cfg(test)]
    torrent_free_bytes: Mutex<Option<TorrentFreeBytesHook>>,
    #[cfg(test)]
    save_count: std::sync::atomic::AtomicUsize,
    #[cfg(test)]
    fail_finish_once: std::sync::atomic::AtomicBool,
    #[cfg(test)]
    fail_rollback_once: std::sync::atomic::AtomicBool,
    #[cfg(test)]
    on_pack_check: Mutex<Option<Arc<dyn Fn() + Send + Sync>>>,
    #[cfg(test)]
    on_pack_sync: Mutex<Option<PackSyncHook>>,
    #[cfg(test)]
    on_archive_entry: Mutex<Option<ArchiveEntryHook>>,
    #[cfg(test)]
    on_delete_leftovers: Mutex<Option<DeleteLeftoversHook>>,
    #[cfg(test)]
    on_before_finish: Mutex<Option<TaskHook>>,
    #[cfg(test)]
    on_before_commit: Mutex<Option<TaskHook>>,
    #[cfg(test)]
    on_save_rename: Mutex<Option<SaveRenameHook>>,
    #[cfg(test)]
    save_rename_retry_waits: Mutex<Vec<Duration>>,
    #[cfg(test)]
    archive_retry_waits: Mutex<Vec<Duration>>,
    #[cfg(test)]
    archive_backoff_entered: std::sync::atomic::AtomicUsize,
    #[cfg(test)]
    archive_backoff_completed: std::sync::atomic::AtomicUsize,
    #[cfg(test)]
    archive_backoff_notify: tokio::sync::Notify,
    #[cfg(test)]
    idle_wait_count: std::sync::atomic::AtomicUsize,
    #[cfg(test)]
    http_retry_waits: Mutex<Vec<Duration>>,
}

#[cfg(test)]
type PackSyncHook = Arc<dyn Fn(&std::fs::File) -> std::io::Result<()> + Send + Sync>;
#[cfg(test)]
type ArchiveEntryHook = Arc<dyn Fn(&str) -> Option<DownloadError> + Send + Sync>;
#[cfg(test)]
type DeleteLeftoversHook = Arc<dyn Fn(&Task) + Send + Sync>;
#[cfg(test)]
type TaskHook = Arc<dyn Fn(&Task) + Send + Sync>;
#[cfg(test)]
type SaveRenameHook = Arc<dyn Fn(&Path, &Path, &[Task]) -> std::io::Result<()> + Send + Sync>;
#[cfg(test)]
type TorrentFreeBytesHook = Arc<dyn Fn(&Path) -> Option<u64> + Send + Sync>;

#[derive(Debug, PartialEq, Eq)]
enum FinishOutcome {
    /// Moved `.part` into an exclusive path and updated `task.path` in memory.
    Finished(PathBuf),
    /// The task was cancelled or is no longer finishable before finalizing.
    Cancelled,
}

#[derive(Debug, PartialEq, Eq)]
enum CommitOutcome {
    /// Persisted `State::Completed`, deleted leftovers, and updated memory.
    Committed,
    /// The task was cancelled before completion was committed.
    Cancelled,
    /// Persisting `State::Completed` failed; memory and intermediates were left untouched.
    SaveFailed(DownloadError),
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Ensures every worker spawned by `Manager::run` removes its slot from `running` and notifies `idle`
/// on normal return, early exit, or panic.
struct RunGuard {
    manager: Manager,
    id: u64,
    released: bool,
}

impl RunGuard {
    fn new(manager: Manager, id: u64) -> Self {
        Self { manager, id, released: false }
    }

    fn release(mut self) {
        if !self.released {
            self.released = true;
            self.manager.release_running(self.id);
        }
    }

    fn mark_released(&mut self) {
        self.released = true;
    }
}

impl Drop for RunGuard {
    fn drop(&mut self) {
        if !self.released {
            self.released = true;
            self.manager.release_running(self.id);
        }
    }
}

fn pause_active_locked(running: &HashMap<u64, Running>, tasks: &mut [Task]) -> Vec<u64> {
    let mut ids = Vec::new();
    for task in tasks.iter_mut() {
        if running.get(&task.id).is_some_and(|entry| entry.finishing) {
            continue;
        }
        if matches!(task.state, State::Queued | State::Downloading) {
            task.state = State::Paused;
            if let Some(entry) = running.get(&task.id) {
                let _ = entry.stop.send(true);
            }
            ids.push(task.id);
        }
    }
    for entry in running.values() {
        let _ = entry.stop.send(true);
    }
    ids
}

impl Manager {
    /// The downloads kept in `store`, those that were running brought back paused.
    pub fn open(store: PathBuf, client: Client, runtime: Handle, listener: Listener) -> Manager {
        Manager::with_limit(store, client, runtime, listener, AT_ONCE)
    }

    pub fn with_limit(store: PathBuf, client: Client, runtime: Handle, listener: Listener, at_once: usize) -> Manager {
        let Loaded { mut tasks, store: found } = load_store(&store);
        for task in &mut tasks {
            task.scrub_credentials();
            if matches!(task.state, State::Downloading | State::Queued) {
                task.state = State::Paused;
            }
        }
        sweep_completed_leftovers(&tasks);
        let max_task_id = tasks.iter().map(|t| t.id).max().unwrap_or(0);
        let next_id = max_task_id.max(max_video_id(&store)).saturating_add(1);
        let manager = Manager {
            inner: Arc::new(Inner {
                client,
                runtime,
                store,
                at_once,
                listener,
                save_lock: Mutex::new(()),
                tasks: Mutex::new(tasks),
                next_id: AtomicU64::new(next_id),
                retries: Mutex::new(HashSet::new()),
                refresh: Mutex::new(None),
                running: Mutex::new(HashMap::new()),
                closing: AtomicBool::new(false),
                idle: Condvar::new(),
                joiner: Mutex::new(None),
                session: Mutex::new(None),
                unread_store: std::sync::atomic::AtomicBool::new(found == Found::Unread),
                lister: Mutex::new(None),
                deferred_resolver: Mutex::new(None),
                deferred_sem: Arc::new(Semaphore::new(DEFERRED_LOOKUPS_AT_ONCE.min(at_once.max(1)))),
                torrents: Mutex::new(Arc::new(RqbitDownloader::new(true))),
                #[cfg(test)]
                torrent_free_bytes: Mutex::new(None),
                #[cfg(test)]
                save_count: std::sync::atomic::AtomicUsize::new(0),
                #[cfg(test)]
                fail_finish_once: std::sync::atomic::AtomicBool::new(false),
                #[cfg(test)]
                fail_rollback_once: std::sync::atomic::AtomicBool::new(false),
                #[cfg(test)]
                on_pack_check: Mutex::new(None),
                #[cfg(test)]
                on_pack_sync: Mutex::new(None),
                #[cfg(test)]
                on_archive_entry: Mutex::new(None),
                #[cfg(test)]
                on_delete_leftovers: Mutex::new(None),
                #[cfg(test)]
                on_before_finish: Mutex::new(None),
                #[cfg(test)]
                on_before_commit: Mutex::new(None),
                #[cfg(test)]
                on_save_rename: Mutex::new(None),
                #[cfg(test)]
                save_rename_retry_waits: Mutex::new(SAVE_RENAME_RETRY_WAITS.to_vec()),
                #[cfg(test)]
                archive_retry_waits: Mutex::new(archive::RETRY_WAITS.to_vec()),
                #[cfg(test)]
                archive_backoff_entered: std::sync::atomic::AtomicUsize::new(0),
                #[cfg(test)]
                archive_backoff_completed: std::sync::atomic::AtomicUsize::new(0),
                #[cfg(test)]
                archive_backoff_notify: tokio::sync::Notify::new(),
                #[cfg(test)]
                idle_wait_count: std::sync::atomic::AtomicUsize::new(0),
                #[cfg(test)]
                http_retry_waits: Mutex::new(http::RETRY_WAITS.to_vec()),
            }),
        };
        if found == Found::Known {
            manager.save();
        }
        manager
    }

    pub fn set_refresh(&self, refresh: Refresh) {
        *lock(&self.inner.refresh) = Some(refresh);
    }

    /// Sets where a source saved from a page gets the browser's sign-in from.
    pub fn set_session(&self, session: Option<Session>) {
        *lock(&self.inner.session) = session;
    }

    /// Sets what joins picture and sound, and saves streams (`Joiner::find`).
    pub fn set_joiner(&self, joiner: Option<Joiner>) {
        *lock(&self.inner.joiner) = joiner;
    }

    /// Sets what lists an account's files for its ZIP (the engine's `profile` command).
    pub fn set_lister(&self, lister: Option<Lister>) {
        *lock(&self.inner.lister) = lister;
    }

    /// Sets what looks up deferred playlist videos when their turn in the queue arrives.
    pub fn set_deferred_resolver(&self, resolver: DeferredResolver) {
        *lock(&self.inner.deferred_resolver) = Some(resolver);
    }

    /// Replaces the BitTorrent engine (for example with `RqbitDownloader::local_only()` in tests).
    pub fn set_torrent_downloader(&self, downloader: Arc<dyn TorrentDownloader>) {
        *lock(&self.inner.torrents) = downloader;
    }

    #[cfg(test)]
    fn set_torrent_free_bytes(&self, hook: Option<TorrentFreeBytesHook>) {
        *lock(&self.inner.torrent_free_bytes) = hook;
    }

    #[cfg(test)]
    fn set_archive_retry_waits(&self, waits: Vec<Duration>) {
        *lock(&self.inner.archive_retry_waits) = waits;
    }

    #[cfg(test)]
    fn archive_backoff_entered(&self) -> usize {
        self.inner.archive_backoff_entered.load(Ordering::SeqCst)
    }

    #[cfg(test)]
    fn archive_backoff_completed(&self) -> usize {
        self.inner.archive_backoff_completed.load(Ordering::SeqCst)
    }

    #[cfg(test)]
    async fn wait_for_archive_backoff(&self) {
        loop {
            let notified = self.inner.archive_backoff_notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if self.inner.archive_backoff_entered.load(Ordering::SeqCst) > 0 {
                return;
            }
            notified.await;
        }
    }

    #[cfg(test)]
    fn set_http_retry_waits(&self, waits: Vec<Duration>) {
        *lock(&self.inner.http_retry_waits) = waits;
    }

    #[cfg(test)]
    fn set_on_delete_leftovers(&self, hook: Option<DeleteLeftoversHook>) {
        *lock(&self.inner.on_delete_leftovers) = hook;
    }

    #[cfg(test)]
    fn set_on_before_finish(&self, hook: Option<TaskHook>) {
        *lock(&self.inner.on_before_finish) = hook;
    }

    #[cfg(test)]
    fn set_on_before_commit(&self, hook: Option<TaskHook>) {
        *lock(&self.inner.on_before_commit) = hook;
    }

    #[cfg(test)]
    fn set_on_save_rename(&self, hook: Option<SaveRenameHook>) {
        *lock(&self.inner.on_save_rename) = hook;
    }

    #[cfg(test)]
    fn set_save_rename_retry_waits(&self, waits: Vec<Duration>) {
        *lock(&self.inner.save_rename_retry_waits) = waits;
    }

    #[cfg(test)]
    fn set_on_archive_entry(&self, hook: Option<ArchiveEntryHook>) {
        *lock(&self.inner.on_archive_entry) = hook;
    }

    fn cleanup_leftovers(&self, task: &Task) {
        #[cfg(test)]
        if let Some(hook) = lock(&self.inner.on_delete_leftovers).clone() {
            hook(task);
        }
        delete_leftovers(task);
    }

    /// Newest first.
    pub fn list(&self) -> Vec<Task> {
        let mut tasks = lock(&self.inner.tasks).clone();
        tasks.sort_by(|a, b| b.added.cmp(&a.added).then(b.id.cmp(&a.id)));
        tasks
    }

    pub fn get(&self, id: u64) -> Option<Task> {
        lock(&self.inner.tasks).iter().find(|t| t.id == id).cloned()
    }

    /// Starts a ZIP of everything `new.account` has posted.
    pub fn add_archive(&self, new: NewArchive) -> Task {
        let file_name = if new.file_name.trim().is_empty() {
            names::archive_file_name(&new.account.username, new.account.platform.display_name())
        } else {
            names::neutralize_reserved(&new.file_name)
        };
        let source = Source { url: new.page_url.clone(), ..Source::default() };
        self.add_task(
            NewDownload {
                title: new.title,
                page_url: new.page_url,
                lookup_from: None,
                choice: "All posts".into(),
                kind: Kind::Archive,
                file_name,
                folder: new.folder,
                source,
                sound: None,
                thumbnail: None,
                group: None,
                subtitles: None,
            },
            Some(new.account),
            None,
            |_| {},
        )
    }

    /// Queues a BitTorrent magnet download, deduplicating by canonical info hash (hex or Base32).
    /// Returns `(task, true)` when newly queued, or `(existing, false)` when a task with the same info hash
    /// is already present.
    pub fn add_torrent(&self, new: NewTorrent) -> Result<(Task, bool), DownloadError> {
        let hash = torrent::link::id_of(&new.magnet).ok_or(DownloadError::InvalidTorrent)?;
        let title = new
            .title
            .as_deref()
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .map(String::from)
            .or_else(|| torrent::link::name_in(&new.magnet))
            .unwrap_or_else(|| "Torrent".into());
        let file_name = names::file_name(&title, None, "");
        let task = {
            let running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            if let Some(existing) =
                tasks.iter().find(|t| torrent::link::id_of(&t.source.url).as_deref() == Some(hash.as_str()))
            {
                return Ok((existing.clone(), false));
            }
            let taken = reserved_file_names(&tasks, &running, None);
            let id = self.next_id();
            let task = new_task(
                id,
                NewDownload {
                    title,
                    page_url: new.page_url,
                    lookup_from: None,
                    choice: "Torrent".into(),
                    kind: Kind::File,
                    file_name,
                    folder: new.folder,
                    source: Source { url: new.magnet, ..Source::default() },
                    sound: None,
                    thumbnail: new.thumbnail,
                    group: None,
                    subtitles: None,
                },
                None,
                None,
                &taken,
            );
            tasks.push(task.clone());
            task
        };
        self.changed(task.id);
        self.pump();
        Ok((self.get(task.id).unwrap_or(task), true))
    }

    pub fn add(&self, new: NewDownload) -> Task {
        self.add_with_setup(new, |_| {})
    }

    /// Adds `new` to the queue, running `before_start` with its assigned download ID before the task enters the queue
    /// or can be started by `pump`. Callers use this to persist per-video metadata (chapters, subtitle pipeline) so a
    /// fast download can never complete before that metadata is on disk.
    pub fn add_with_setup(&self, new: NewDownload, before_start: impl FnOnce(u64)) -> Task {
        self.add_task(new, None, None, before_start)
    }

    /// Queues a deferred video whose stream address will be looked up signed out when its turn comes.
    /// Stores the watch address and `Wanted` quality cap in `downloads.json` before `pump` can start it.
    pub fn add_deferred(&self, new: NewDeferred) -> Task {
        self.add_deferred_with_setup(new, |_| {})
    }

    /// Like [`Manager::add_deferred`], running `before_start` with the assigned download ID before the task enters
    /// the queue or can be started by `pump`.
    pub fn add_deferred_with_setup(&self, new: NewDeferred, before_start: impl FnOnce(u64)) -> Task {
        let wanted = new.wanted;
        self.add_task(new.into(), None, Some(wanted), before_start)
    }

    /// Queues many deferred videos in order, writing `downloads.json` once for all of them: a write for each, flushed
    /// to disk, would take minutes for a channel's thousands of videos. `before_start` runs with each video's ID
    /// before any of them enters the queue.
    pub fn add_all_deferred(&self, new: Vec<NewDeferred>, before_start: impl Fn(u64)) -> Vec<Task> {
        let new: Vec<(u64, NewDeferred)> = new.into_iter().map(|video| (self.next_id(), video)).collect();
        for (id, _) in &new {
            before_start(*id);
        }
        let added: Vec<Task> = {
            let running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            let mut taken = reserved_file_names(&tasks, &running, None);
            new.into_iter()
                .map(|(id, video)| {
                    let wanted = video.wanted;
                    let task = new_task(id, video.into(), None, Some(wanted), &taken);
                    taken.extend(task.path.file_name().and_then(|name| name.to_str()).map(str::to_lowercase));
                    tasks.push(task.clone());
                    task
                })
                .collect()
        };
        self.save();
        for task in &added {
            self.notify_changed(task.id);
        }
        self.pump();
        added.into_iter().map(|task| self.get(task.id).unwrap_or(task)).collect()
    }

    fn next_id(&self) -> u64 {
        self.inner.next_id.fetch_add(1, Ordering::Relaxed)
    }

    /// Lists the person's own file at `path` (checked first with `own::check`) as a finished entry, where it is: it is
    /// never copied, moved or changed. A file already on the list, as their own or as a download, is not listed twice:
    /// that entry is given back, with false.
    pub fn add_own(&self, path: &Path, title: String, kind: Kind) -> (Task, bool) {
        let task = {
            let mut tasks = lock(&self.inner.tasks);
            if let Some(known) = tasks.iter().find(|t| t.state == State::Completed && own::same_file(&t.path, path)) {
                return (known.clone(), false);
            }
            let size = file_size(path);
            let at = now();
            let url = url::Url::from_file_path(path).map_or_else(|_| format!("file:{}", path.display()), String::from);
            let task = Task {
                id: self.next_id(),
                title,
                page_url: String::new(),
                lookup_from: None,
                choice: if kind == Kind::Audio { "Sound".into() } else { "Video".into() },
                kind,
                path: path.to_path_buf(),
                source: Source { url, ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Completed,
                done: size,
                total: Some(size),
                added: at,
                ended: Some(at),
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            tasks.push(task.clone());
            task
        };
        self.changed(task.id);
        (task, true)
    }

    fn add_task(
        &self,
        new: NewDownload,
        account: Option<Account>,
        deferred: Option<Wanted>,
        before_start: impl FnOnce(u64),
    ) -> Task {
        let id = self.next_id();
        before_start(id);
        let task = {
            let running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            let taken = reserved_file_names(&tasks, &running, None);
            let task = new_task(id, new, account, deferred, &taken);
            tasks.push(task.clone());
            task
        };
        self.changed(task.id);
        self.pump();
        self.get(task.id).unwrap_or(task)
    }

    pub fn pause(&self, id: u64) {
        let changed = {
            let running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            if running.get(&id).is_some_and(|entry| entry.finishing) {
                return;
            }
            match tasks.iter_mut().find(|t| t.id == id && matches!(t.state, State::Queued | State::Downloading)) {
                Some(task) => {
                    task.state = State::Paused;
                    if let Some(entry) = running.get(&id) {
                        let _ = entry.stop.send(true);
                    }
                    true
                }
                None => false,
            }
        };
        if changed {
            self.changed(id);
        }
    }

    /// Pauses every queued or active download (except any already finishing) and signals every running transfer to stop.
    pub fn pause_all(&self) {
        let changed_ids: Vec<u64> = {
            let running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            pause_active_locked(&running, &mut tasks)
        };
        if !changed_ids.is_empty() {
            self.save();
            for id in changed_ids {
                self.notify_changed(id);
            }
        }
    }

    /// Pauses every queued or active download (except any already finishing), stops new downloads from starting, and
    /// waits up to `timeout` for every running worker to exit (reaping child processes and finishing any in-flight
    /// completion). For app shutdown: returns `true` if all active workers exited before `timeout`, and returns
    /// immediately when nothing is running or when called again.
    pub fn pause_all_and_wait(&self, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        let changed_ids: Vec<u64> = {
            let running = lock(&self.inner.running);
            self.inner.closing.store(true, Ordering::Release);
            let mut tasks = lock(&self.inner.tasks);
            pause_active_locked(&running, &mut tasks)
        };
        if !changed_ids.is_empty() {
            self.save();
            for id in changed_ids {
                self.notify_changed(id);
            }
        }
        let mut running = lock(&self.inner.running);
        loop {
            for entry in running.values() {
                let _ = entry.stop.send(true);
            }
            if running.is_empty() {
                return true;
            }
            let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
                return false;
            };
            if remaining.is_zero() {
                return false;
            }
            #[cfg(test)]
            self.inner.idle_wait_count.fetch_add(1, Ordering::SeqCst);
            let (guard, wait_res) =
                self.inner.idle.wait_timeout(running, remaining).unwrap_or_else(PoisonError::into_inner);
            running = guard;
            if wait_res.timed_out() && running.is_empty() {
                return true;
            }
        }
    }

    pub fn resume(&self, id: u64) {
        if self.set_state(id, |s| *s == State::Paused, State::Queued) {
            self.pump();
        }
    }

    /// Tries a failed download again, looking up fresh addresses first when it came from a link and its address may have
    /// expired.
    pub fn retry(&self, id: u64) {
        {
            let mut tasks = lock(&self.inner.tasks);
            let Some(task) = tasks.iter_mut().find(|t| t.id == id && matches!(t.state, State::Failed(_))) else {
                return;
            };
            let State::Failed(error) = task.state else {
                return;
            };
            if task.lookup_from().is_some() || task.account.is_some() {
                if error.address_expired()
                    || (task.account.is_some()
                        && matches!(
                            error,
                            DownloadError::CouldNotList | DownloadError::SignInAgain(_) | DownloadError::NothingToSave
                        ))
                {
                    lock(&self.inner.retries).insert(id);
                }
            } else if error.refused() || (task.is_torrent() && !error.retryable()) {
                return;
            }
            task.state = State::Queued;
        }
        self.changed(id);
        self.pump();
    }

    /// Stops a download and deletes what arrived; a running download deletes its leftovers as it stops (`run`).
    pub fn cancel(&self, id: u64) {
        let Some((task, was_running)) = self.take(id) else { return };
        if !was_running {
            delete_leftovers(&task);
        }
    }

    /// Takes a finished or failed download off the list. A finished file stays where it is.
    pub fn remove(&self, id: u64) {
        let Some(task) = self.get(id) else { return };
        match task.state {
            State::Completed => {
                self.take(id);
            }
            _ => self.cancel(id),
        }
    }

    fn take(&self, id: u64) -> Option<(Task, bool)> {
        let (task, was_running) = {
            let running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            let index = tasks.iter().position(|t| t.id == id)?;
            lock(&self.inner.retries).remove(&id);
            let was_running = if let Some(entry) = running.get(&id) {
                let _ = entry.stop.send(true);
                true
            } else {
                false
            };
            (tasks.remove(index), was_running)
        };
        self.save();
        (self.inner.listener)(Event::Removed(id));
        Some((task, was_running))
    }

    fn apply_state(&self, id: u64, from: impl Fn(&State) -> bool, to: State) -> bool {
        let mut tasks = lock(&self.inner.tasks);
        match tasks.iter_mut().find(|t| t.id == id && from(&t.state)) {
            Some(task) => {
                if matches!(to, State::Completed | State::Failed(_)) {
                    task.ended = Some(now());
                }
                task.state = to;
                true
            }
            None => false,
        }
    }

    /// Changes `id`'s state to `to` when `from` accepts its current one; true when it did.
    fn set_state(&self, id: u64, from: impl Fn(&State) -> bool, to: State) -> bool {
        if !self.apply_state(id, from, to) {
            return false;
        }
        self.changed(id);
        true
    }

    async fn set_state_async(&self, id: u64, from: impl Fn(&State) -> bool, to: State) -> bool {
        if !self.apply_state(id, from, to) {
            return false;
        }
        self.changed_async(id).await;
        true
    }

    fn release_running(&self, id: u64) {
        let mut running = lock(&self.inner.running);
        if running.remove(&id).is_some() && running.is_empty() {
            self.inner.idle.notify_all();
        }
    }

    fn take_next_queued(&self) -> Option<(Task, bool, watch::Receiver<bool>)> {
        let mut running = lock(&self.inner.running);
        if self.inner.closing.load(Ordering::Acquire) || running.len() >= self.inner.at_once {
            return None;
        }
        let mut tasks = lock(&self.inner.tasks);
        let task = tasks
            .iter_mut()
            .filter(|t| t.state == State::Queued && !running.contains_key(&t.id))
            .min_by_key(|t| (t.added, t.id))?;
        task.state = State::Downloading;
        let retry = lock(&self.inner.retries).contains(&task.id);
        let (stop_tx, stop_rx) = watch::channel(false);
        running.insert(task.id, Running { stop: stop_tx, path: task.path.clone(), finishing: false });
        Some((task.clone(), retry, stop_rx))
    }

    fn spawn_run(&self, next: Task, retry: bool, stop_rx: watch::Receiver<bool>) {
        let manager = self.clone();
        self.inner.runtime.spawn(async move { manager.run(next, retry, stop_rx).await });
    }

    /// Starts waiting downloads, oldest first, while fewer than `at_once` run.
    fn pump(&self) {
        while let Some((next, retry, stop_rx)) = self.take_next_queued() {
            self.changed(next.id);
            self.spawn_run(next, retry, stop_rx);
        }
    }

    async fn pump_async(&self) {
        while let Some((next, retry, stop_rx)) = self.take_next_queued() {
            self.changed_async(next.id).await;
            self.spawn_run(next, retry, stop_rx);
        }
    }

    async fn run(&self, mut task: Task, retry: bool, stop: watch::Receiver<bool>) {
        let mut guard = RunGuard::new(self.clone(), task.id);
        if task.is_torrent() {
            let result = self.run_torrent(&mut task, &stop).await;
            let still_running = !*stop.borrow();
            if self.get(task.id).is_none() {
                self.cleanup_leftovers(&task);
                guard.release();
                self.pump_async().await;
                return;
            }
            match result {
                Ok(Outcome::Done) | Ok(Outcome::Stopped) => {}
                Err(error) if still_running => {
                    self.set_state_async(task.id, |s| *s == State::Downloading, State::Failed(error)).await;
                }
                Err(_) => {}
            }
            let cancelled_late = {
                let mut running = lock(&self.inner.running);
                let tasks = lock(&self.inner.tasks);
                let absent = !tasks.iter().any(|t| t.id == task.id);
                if !absent {
                    if running.remove(&task.id).is_some() && running.is_empty() {
                        self.inner.idle.notify_all();
                    }
                    guard.mark_released();
                }
                absent
            };
            if cancelled_late {
                self.cleanup_leftovers(&task);
                guard.release();
            }
            self.pump_async().await;
            return;
        }
        let result = self.transfer(&mut task, retry, &stop).await;
        // Recompute after transfer because resolving a deferred task updates `task.path` to the final filename.
        let part = task.part_path();
        // Not signalled means nobody paused or cancelled it while it ran.
        let still_running = !*stop.borrow();
        if self.get(task.id).is_none() {
            // Cancelled while it ran. Cancelling deleted what had arrived, but a file opened since (the `.part`
            // as the server answered, a half renamed into place) is deleted here, now that nothing writes.
            self.cleanup_leftovers(&task);
            guard.release();
            self.pump_async().await;
            return;
        }
        match result {
            // Whole, even if a pause came at the last moment: a finished file is finished.
            Ok(Outcome::Done) => {
                #[cfg(test)]
                {
                    let hook = lock(&self.inner.on_before_finish).clone();
                    if let Some(hook) = hook {
                        hook(&task);
                    }
                }
                match self.finish_file(task.id, &part) {
                    Ok(FinishOutcome::Finished(path)) => {
                        if task.kind == Kind::File {
                            mark_from_the_web(&path);
                        }
                        #[cfg(test)]
                        {
                            let hook = lock(&self.inner.on_before_commit).clone();
                            if let Some(hook) = hook {
                                hook(&task);
                            }
                        }
                        match self.commit_completed(&task, &path).await {
                            CommitOutcome::Committed => {
                                if let Some(from) = task.subtitles.clone() {
                                    let manager = self.clone();
                                    let id = task.id;
                                    let source_url = task.source.url.clone();
                                    self.inner.runtime.spawn(async move {
                                        manager.save_subtitles(&from, &source_url, &path).await;
                                        manager.notify_subtitles_settled(id);
                                    });
                                } else {
                                    self.notify_subtitles_settled(task.id);
                                }
                            }
                            CommitOutcome::Cancelled => {
                                let _ = std::fs::remove_file(&path);
                                delete_leftovers(&task);
                            }
                            CommitOutcome::SaveFailed(error) => {
                                if self.rollback_finish(task.id, &path, &part, &task.path) {
                                    self.set_state_async(
                                        task.id,
                                        |s| matches!(s, State::Downloading | State::Paused | State::Queued),
                                        State::Failed(error),
                                    )
                                    .await;
                                } else {
                                    let _ = std::fs::remove_file(&path);
                                    delete_leftovers(&task);
                                }
                            }
                        }
                    }
                    Ok(FinishOutcome::Cancelled) => {}
                    Err(error) => {
                        self.set_state_async(
                            task.id,
                            |s| matches!(s, State::Downloading | State::Paused | State::Queued),
                            State::Failed(error),
                        )
                        .await;
                    }
                }
            }
            // Paused or cancelled: whoever stopped it already changed its state.
            Ok(Outcome::Stopped) => {}
            Err(error) if still_running => {
                self.set_state_async(task.id, |s| *s == State::Downloading, State::Failed(error)).await;
            }
            Err(_) => {}
        }
        // A resume that came while the old transfer was stopping can now take its turn.
        // If `cancel` arrived after `transfer` returned (while `id` was still in `running`), `cancel` deferred
        // cleanup to us; delete leftovers before releasing the slot.
        let cancelled_late = {
            let mut running = lock(&self.inner.running);
            let tasks = lock(&self.inner.tasks);
            let absent = !tasks.iter().any(|t| t.id == task.id);
            if !absent {
                if running.remove(&task.id).is_some() && running.is_empty() {
                    self.inner.idle.notify_all();
                }
                guard.mark_released();
            }
            absent
        };
        if cancelled_late {
            self.cleanup_leftovers(&task);
            guard.release();
        }
        self.pump_async().await;
    }

    fn finish_file(&self, id: u64, part: &Path) -> Result<FinishOutcome, DownloadError> {
        let mut running = lock(&self.inner.running);
        let mut tasks = lock(&self.inner.tasks);
        let Some(index) = tasks
            .iter()
            .position(|t| t.id == id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
        else {
            return Ok(FinishOutcome::Cancelled);
        };
        #[cfg(test)]
        if self.inner.fail_finish_once.swap(false, Ordering::SeqCst) {
            return Err(DownloadError::CantWrite);
        }
        let taken = reserved_file_names(&tasks, &running, Some(id));
        let path = tasks[index].path.clone();
        let target = finish_with_taken(part, &path, &taken)?;
        tasks[index].path = target.clone();
        if let Some(entry) = running.get_mut(&id) {
            entry.finishing = true;
        }
        Ok(FinishOutcome::Finished(target))
    }

    /// Undoes `finish_file` after `commit_completed` fails to persist `State::Completed`: moves the finished file
    /// back to its original `.part` without overwriting any existing file and restores `task.path` to its original
    /// value. Returns `false` if the task was cancelled meanwhile so the caller can remove its exclusive finished
    /// file and leftovers.
    fn rollback_finish(&self, id: u64, finished_path: &Path, part: &Path, original_path: &Path) -> bool {
        let mut running = lock(&self.inner.running);
        let mut tasks = lock(&self.inner.tasks);
        if let Some(entry) = running.get_mut(&id) {
            entry.finishing = false;
        }
        let Some(task) = tasks
            .iter_mut()
            .find(|t| t.id == id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
        else {
            return false;
        };
        #[cfg(test)]
        let rollback_result = if self.inner.fail_rollback_once.swap(false, Ordering::SeqCst) {
            Err(std::io::Error::new(ErrorKind::PermissionDenied, "injected rollback failure"))
        } else {
            move_without_clobber(finished_path, part)
        };
        #[cfg(not(test))]
        let rollback_result = move_without_clobber(finished_path, part);
        let _ = rollback_result;
        task.path = original_path.to_path_buf();
        true
    }

    /// Persists `State::Completed` and final metadata to `downloads.json`, deletes intermediates only after
    /// persistence succeeds, then updates the in-memory list.
    async fn commit_completed(&self, task: &Task, path: &Path) -> CommitOutcome {
        let manager = self.clone();
        let id = task.id;
        let task = task.clone();
        let path = path.to_path_buf();
        let size = file_size(&path);
        let ended = now();
        let outcome = self
            .inner
            .runtime
            .spawn_blocking(move || {
                let apply = |t: &mut Task| {
                    t.path = path.clone();
                    t.step = None;
                    t.archive = None;
                    t.done = size;
                    t.total = Some(size);
                    t.ended = Some(ended);
                    t.state = State::Completed;
                };
                let _guard = lock(&manager.inner.save_lock);
                let mut snapshot = lock(&manager.inner.tasks).clone();
                let Some(saved) = snapshot
                    .iter_mut()
                    .find(|t| t.id == id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
                else {
                    return CommitOutcome::Cancelled;
                };
                apply(saved);
                if let Err(err) = manager.save_tasks(&snapshot) {
                    return CommitOutcome::SaveFailed(DownloadError::from_io(&err));
                }
                delete_leftovers(&task);
                let mut tasks = lock(&manager.inner.tasks);
                let Some(current) = tasks
                    .iter_mut()
                    .find(|t| t.id == id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
                else {
                    return CommitOutcome::Cancelled;
                };
                apply(current);
                CommitOutcome::Committed
            })
            .await
            .unwrap_or(CommitOutcome::SaveFailed(DownloadError::CantWrite));
        if outcome == CommitOutcome::Committed {
            self.notify_changed(id);
        }
        outcome
    }

    fn free_bytes_for(&self, folder: &Path) -> Option<u64> {
        #[cfg(test)]
        if let Some(hook) = lock(&self.inner.torrent_free_bytes).clone() {
            return hook(folder);
        }
        torrent::files::free_bytes(folder)
    }

    async fn run_torrent(&self, task: &mut Task, stop: &watch::Receiver<bool>) -> Result<Outcome, DownloadError> {
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        prepare_folder(&task.path).await?;
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }

        let downloader = lock(&self.inner.torrents).clone();
        let folder = task.torrent_folder();
        let save_dir = task.path.parent().unwrap_or_else(|| Path::new(".")).to_path_buf();
        let id = task.id;

        let found_manager = self.clone();
        let found_stop = stop.clone();
        let found_dir = save_dir.clone();
        let found = Box::new(move |name: &str, total: u64, here: u64| -> Result<(), DownloadError> {
            let needed = total.saturating_sub(here).saturating_add(torrent::files::MIN_FREE_BYTES_TO_START);
            if let Some(free) = found_manager.free_bytes_for(&found_dir) {
                if free < needed {
                    return Err(DownloadError::StorageFull);
                }
            }
            if *found_stop.borrow() {
                return Ok(());
            }
            let updated = {
                let mut tasks = lock(&found_manager.inner.tasks);
                match tasks.iter_mut().find(|t| t.id == id && t.state == State::Downloading) {
                    Some(current) => {
                        if current.title == "Torrent" && !name.trim().is_empty() {
                            current.title = name.trim().to_string();
                        }
                        current.total = Some(total);
                        true
                    }
                    None => false,
                }
            };
            if updated {
                found_manager.save();
                found_manager.notify_changed(id);
            }
            Ok(())
        });

        let prog_manager = self.clone();
        let prog_stop = stop.clone();
        let progress = Box::new(move |done: u64, total: Option<u64>, peers: usize| {
            if *prog_stop.borrow() {
                return;
            }
            let (reported_total, step_changed) = {
                let mut tasks = lock(&prog_manager.inner.tasks);
                let Some(current) = tasks.iter_mut().find(|t| t.id == id && t.state == State::Downloading) else {
                    return;
                };
                current.done = done;
                if let Some(total) = total {
                    current.total = Some(total);
                }
                let next_step = if peers == 0 { Some(Step::FindingPeers) } else { None };
                let changed = current.step != next_step;
                current.step = next_step;
                (current.total, changed)
            };
            if step_changed {
                prog_manager.notify_changed(id);
            }
            (prog_manager.inner.listener)(Event::Progress { id, done, total: reported_total, bytes_per_second: 0 });
        });

        let outcome =
            downloader.download(&task.source.url, &folder, stop.clone(), TorrentCallbacks { found, progress }).await?;
        if outcome == TorrentOutcome::Stopped {
            return Ok(Outcome::Stopped);
        }
        // Sharing has already stopped. Re-check cancellation before committing completed files.
        let Some(latest) = self.get(task.id) else {
            return Ok(Outcome::Stopped);
        };
        *task = latest;
        self.finish_torrent(task, &folder, stop).await
    }

    async fn finish_torrent(
        &self,
        task: &Task,
        folder: &Path,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        let files_root = torrent::engine::files_dir(folder);
        let files = torrent::files::whole_in(&files_root);
        if files.is_empty() {
            return Err(DownloadError::NothingToSave);
        }
        if torrent::files::need_zip(&files) {
            return self.finish_torrent_zip(task, folder, &files_root, files, stop).await;
        }
        self.commit_torrent_files(task, folder, files).await
    }

    async fn finish_torrent_zip(
        &self,
        task: &Task,
        folder: &Path,
        files_root: &Path,
        files: Vec<PathBuf>,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        {
            let mut tasks = lock(&self.inner.tasks);
            if let Some(current) = tasks.iter_mut().find(|t| t.id == task.id && t.state == State::Downloading) {
                current.step = Some(Step::Packing);
            } else {
                return Ok(Outcome::Stopped);
            }
        }
        self.notify_changed(task.id);

        let zip_part = with_suffix(&task.path, ".zip.part");
        let zip_target = with_suffix(&task.path, ".zip");
        let pack_root = files_root.to_path_buf();
        let pack_out = zip_part.clone();
        let pack_stop = stop.clone();
        let packed = self
            .inner
            .runtime
            .spawn_blocking(move || torrent::files::pack_zip(&pack_root, &files, &pack_out, || *pack_stop.borrow()))
            .await
            .map_err(|_| DownloadError::CantWrite)??;
        if packed == Packed::Stopped || self.get(task.id).is_none() {
            let _ = std::fs::remove_file(&zip_part);
            return Ok(Outcome::Stopped);
        }

        let target = {
            let mut running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            let Some(index) = tasks
                .iter()
                .position(|t| t.id == task.id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
            else {
                let _ = std::fs::remove_file(&zip_part);
                return Ok(Outcome::Stopped);
            };
            let taken = reserved_file_names(&tasks, &running, Some(task.id));
            let target = finish_with_taken(&zip_part, &zip_target, &taken)?;
            tasks[index].path = target.clone();
            tasks[index].kind = Kind::Archive;
            if let Some(entry) = running.get_mut(&task.id) {
                entry.finishing = true;
            }
            target
        };
        mark_from_the_web(&target);

        let manager = self.clone();
        let id = task.id;
        let folder = folder.to_path_buf();
        let size = file_size(&target);
        let ended = now();
        let commit = self
            .inner
            .runtime
            .spawn_blocking(move || {
                let apply = |t: &mut Task| {
                    t.path = target.clone();
                    t.kind = Kind::Archive;
                    t.step = None;
                    t.done = size;
                    t.total = Some(size);
                    t.ended = Some(ended);
                    t.state = State::Completed;
                };
                let _guard = lock(&manager.inner.save_lock);
                let mut snapshot = lock(&manager.inner.tasks).clone();
                let Some(saved) = snapshot
                    .iter_mut()
                    .find(|t| t.id == id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
                else {
                    return CommitOutcome::Cancelled;
                };
                apply(saved);
                if let Err(err) = manager.save_tasks(&snapshot) {
                    return CommitOutcome::SaveFailed(DownloadError::from_io(&err));
                }
                let _ = std::fs::remove_dir_all(&folder);
                let mut tasks = lock(&manager.inner.tasks);
                let Some(current) = tasks
                    .iter_mut()
                    .find(|t| t.id == id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
                else {
                    return CommitOutcome::Cancelled;
                };
                apply(current);
                CommitOutcome::Committed
            })
            .await
            .unwrap_or(CommitOutcome::SaveFailed(DownloadError::CantWrite));

        match commit {
            CommitOutcome::Committed => {
                self.notify_changed(task.id);
                self.notify_subtitles_settled(task.id);
                Ok(Outcome::Done)
            }
            CommitOutcome::Cancelled => Ok(Outcome::Stopped),
            CommitOutcome::SaveFailed(err) => Err(err),
        }
    }

    async fn commit_torrent_files(
        &self,
        task: &Task,
        folder: &Path,
        files: Vec<PathBuf>,
    ) -> Result<Outcome, DownloadError> {
        {
            let mut running = lock(&self.inner.running);
            let tasks = lock(&self.inner.tasks);
            if !tasks
                .iter()
                .any(|t| t.id == task.id && matches!(t.state, State::Downloading | State::Paused | State::Queued))
            {
                return Ok(Outcome::Stopped);
            }
            if let Some(entry) = running.get_mut(&task.id) {
                entry.finishing = true;
            }
        }

        let album = files.len() > 1 && torrent::files::are_pictures(&files);
        let group = album.then(|| format!("{}\n{}", task.source.url, task.id));
        let base_name = if !task.title.trim().is_empty() {
            task.title.clone()
        } else {
            task.path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_else(|| "Torrent".into())
        };
        let ended = now();
        let total_files = files.len();

        let mut completed = Vec::with_capacity(total_files);
        for (index, file) in files.iter().enumerate() {
            let kind = torrent::files::kind_of(file);
            if kind == Kind::File {
                mark_from_the_web(file);
            }
            let size = file_size(file);
            let title = if album {
                format!("{base_name} ({} of {total_files})", index + 1)
            } else {
                file.file_stem()
                    .and_then(|s| s.to_str())
                    .filter(|s| !s.trim().is_empty())
                    .or_else(|| file.file_name().and_then(|s| s.to_str()))
                    .unwrap_or(&base_name)
                    .to_string()
            };
            let id = if index == 0 { task.id } else { self.next_id() };
            let mut entry = task.clone();
            entry.id = id;
            entry.title = title;
            entry.kind = kind;
            entry.path = file.clone();
            entry.thumbnail = if index == 0 { task.thumbnail.clone() } else { None };
            entry.group = group.clone();
            entry.state = State::Completed;
            entry.done = size;
            entry.total = Some(size);
            entry.ended = Some(ended);
            entry.step = None;
            completed.push(entry);
        }

        let ids: Vec<u64> = completed.iter().map(|t| t.id).collect();
        let manager = self.clone();
        let primary_id = task.id;
        let resume = torrent::engine::resume_file(folder);
        let commit = self
            .inner
            .runtime
            .spawn_blocking(move || {
                let _guard = lock(&manager.inner.save_lock);
                let mut snapshot = lock(&manager.inner.tasks).clone();
                let Some(pos) = snapshot.iter().position(|t| {
                    t.id == primary_id && matches!(t.state, State::Downloading | State::Paused | State::Queued)
                }) else {
                    return CommitOutcome::Cancelled;
                };
                snapshot[pos] = completed[0].clone();
                snapshot.extend(completed[1..].iter().cloned());
                if let Err(err) = manager.save_tasks(&snapshot) {
                    return CommitOutcome::SaveFailed(DownloadError::from_io(&err));
                }
                let _ = std::fs::remove_file(&resume);
                let mut tasks = lock(&manager.inner.tasks);
                let Some(pos) = tasks.iter().position(|t| {
                    t.id == primary_id && matches!(t.state, State::Downloading | State::Paused | State::Queued)
                }) else {
                    return CommitOutcome::Cancelled;
                };
                tasks[pos] = completed[0].clone();
                tasks.extend(completed.into_iter().skip(1));
                CommitOutcome::Committed
            })
            .await
            .unwrap_or(CommitOutcome::SaveFailed(DownloadError::CantWrite));

        match commit {
            CommitOutcome::Committed => {
                for id in ids {
                    self.notify_changed(id);
                    self.notify_subtitles_settled(id);
                }
                Ok(Outcome::Done)
            }
            CommitOutcome::Cancelled => Ok(Outcome::Stopped),
            CommitOutcome::SaveFailed(err) => Err(err),
        }
    }

    async fn transfer(
        &self,
        task: &mut Task,
        retry: bool,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        prepare_folder(&task.path).await?;
        if task.account.is_some() {
            return self.make_archive(task, retry, stop).await;
        }
        if let Some(wanted) = task.deferred {
            if self.resolve_deferred(task, wanted, stop).await? == Outcome::Stopped {
                return Ok(Outcome::Stopped);
            }
            // Freshly resolved just now; no pre-fetch refresh needed on this turn.
            let result = self.fetch_task(task, stop).await;
            return result;
        }
        let mut lookup = if retry {
            let result = self.refresh(task, stop).await;
            if !*stop.borrow() {
                lock(&self.inner.retries).remove(&task.id);
            }
            result?
        } else {
            RefreshOutcome::NotTried
        };
        let mut result = self.fetch_task(task, stop).await;
        if result.is_err_and(DownloadError::refused)
            && lookup == RefreshOutcome::NotTried
            && !*stop.borrow()
            && task.lookup_from().is_some()
        {
            lookup = self.refresh(task, stop).await?;
            if lookup != RefreshOutcome::NotTried {
                result = self.fetch_task(task, stop).await;
            }
        }
        result.map_err(|error| match lookup {
            RefreshOutcome::Fresh if error.refused() => DownloadError::RefusedAgain,
            RefreshOutcome::KeptOld if error.refused() => DownloadError::OldAddressRefused,
            _ => error,
        })
    }

    /// Resolves a deferred video's stream address when its turn comes, bounded by `deferred_sem`, and re-checks pause
    /// and cancel state after every wait before committing the resolved tracks or starting the download.
    async fn resolve_deferred(
        &self,
        task: &mut Task,
        wanted: Wanted,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        let Some(resolver) = lock(&self.inner.deferred_resolver).clone() else {
            return Err(DownloadError::CouldNotLookUp);
        };
        let mut stop_wait = stop.clone();
        let _permit = tokio::select! {
            biased;
            _ = http::until_stopped(&mut stop_wait) => return Ok(Outcome::Stopped),
            permit = self.inner.deferred_sem.clone().acquire_owned() => match permit {
                Ok(permit) => permit,
                Err(_) => return Ok(Outcome::Stopped),
            },
        };
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        // Only mark Step::Finding if the task is still actively downloading.
        let still_active = {
            let mut tasks = lock(&self.inner.tasks);
            match tasks.iter_mut().find(|t| t.id == task.id && t.state == State::Downloading) {
                Some(current) => {
                    current.step = Some(Step::Finding);
                    true
                }
                None => false,
            }
        };
        if !still_active {
            return Ok(Outcome::Stopped);
        }
        self.changed_async(task.id).await;

        let cancel = cancel_flag();
        let _cancel_on_drop = CancelOnDrop::new(cancel.clone());
        let mut stop_lookup = stop.clone();
        let resolved = tokio::select! {
            biased;
            _ = http::until_stopped(&mut stop_lookup) => {
                cancel.store(true, Ordering::Release);
                return Ok(Outcome::Stopped);
            }
            res = resolver(task.clone(), wanted, cancel.clone()) => res,
        };
        let resolved = match resolved {
            Ok(resolved) => resolved,
            Err(error) => {
                if *stop.borrow() {
                    return Ok(Outcome::Stopped);
                }
                if let Some(current) = lock(&self.inner.tasks).iter_mut().find(|t| t.id == task.id) {
                    current.step = None;
                }
                return Err(error);
            }
        };

        // Re-check after waiting on the resolver: a pause, cancel, or delete during the lookup stands.
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        let updated = {
            let mut running = lock(&self.inner.running);
            let mut tasks = lock(&self.inner.tasks);
            let taken = reserved_file_names(&tasks, &running, Some(task.id));
            let Some(current) = tasks.iter_mut().find(|t| t.id == task.id && t.state == State::Downloading) else {
                return Ok(Outcome::Stopped);
            };
            let folder = current.path.parent().unwrap_or_else(|| Path::new("")).to_path_buf();
            let new_path = names::unique_path(&folder, &resolved.file_name, &taken);
            current.deferred = None;
            if let Some(title) = resolved.title {
                current.title = title;
            }
            current.choice = resolved.choice;
            current.kind = resolved.kind;
            current.path = new_path.clone();
            current.source = resolved.source;
            current.sound = resolved.sound;
            if let Some(thumb) = resolved.thumbnail {
                current.thumbnail = Some(thumb);
            }
            current.subtitles = resolved.subtitles;
            current.group = None;
            current.step = None;
            if let Some(entry) = running.get_mut(&task.id) {
                entry.path = new_path;
            }
            current.clone()
        };
        *task = updated;
        self.changed_async(task.id).await;
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        Ok(Outcome::Done)
    }

    async fn fetch_task(&self, task: &Task, stop: &watch::Receiver<bool>) -> Result<Outcome, DownloadError> {
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        let task = self.signed_in(task.clone()).await;
        if task.sound.is_none() && !task.source.stream {
            self.fetch_into(&task, &task.source, &task.part_path(), (0, Some(0)), stop).await
        } else {
            self.fetch_and_copy(&task, stop).await
        }
    }

    async fn refresh(&self, task: &mut Task, stop: &watch::Receiver<bool>) -> Result<RefreshOutcome, DownloadError> {
        let Some(refresh) = lock(&self.inner.refresh).clone() else { return Ok(RefreshOutcome::NotTried) };
        if *stop.borrow() {
            return Ok(RefreshOutcome::NotTried);
        }
        let mut stop = stop.clone();
        let fresh = tokio::select! {
            biased;
            _ = http::until_stopped(&mut stop) => return Ok(RefreshOutcome::NotTried),
            fresh = refresh(task.clone()) => fresh,
        };
        let Some(mut fresh) = fresh.filter(|f| f.sound.is_some() == task.sound.is_some()) else {
            return Ok(RefreshOutcome::KeptOld);
        };
        fresh.source.session = task.source.session;
        if let Some((fresh, old)) = fresh.sound.as_mut().zip(task.sound.as_ref()) {
            fresh.session = old.session;
        }
        let picture = if task.sound.is_some() {
            Some(task.half("picture"))
        } else if task.source.stream {
            Some(task.half("stream"))
        } else {
            None
        };
        let keep_picture = self.keep_track(task, &task.source, &fresh.source, picture.as_deref(), &mut stop).await;
        let sound = task.half("sound");
        let keep_sound = match task.sound.as_ref().zip(fresh.sound.as_ref()) {
            Some((old, new)) => self.keep_track(task, old, new, Some(&sound), &mut stop).await,
            None => true,
        };
        if *stop.borrow() {
            return Ok(RefreshOutcome::NotTried);
        }
        if !keep_picture {
            discard_track(task, picture.as_deref()).await?;
        }
        if !keep_sound {
            discard_track(task, Some(&sound)).await?;
        }
        if task.sound.is_none() && task.source.stream != fresh.source.stream {
            let stream = task.half("stream");
            discard_track(task, fresh.source.stream.then_some(stream.as_path())).await?;
        }
        fresh.source.restarted_after_lookup = !keep_picture;
        if let Some(sound) = &mut fresh.sound {
            sound.restarted_after_lookup = !keep_sound;
        }
        task.source = fresh.source;
        task.sound = fresh.sound;
        task.subtitles = fresh.subtitles.or(task.subtitles.take());
        let restart = !keep_picture || !keep_sound;
        let fresh = (task.source.clone(), task.sound.clone(), task.subtitles.clone());
        let apply = move |saved: &mut Task| {
            saved.source = fresh.0.clone();
            saved.sound = fresh.1.clone();
            saved.subtitles = fresh.2.clone();
            if restart {
                saved.done = 0;
                saved.total = None;
                saved.step = None;
            }
        };
        // Keep the new addresses before writing any bytes from them. They join the list only once they are on disk,
        // so nothing shows addresses that a failed save would have to take back.
        let manager = self.clone();
        let id = task.id;
        let saved = self
            .inner
            .runtime
            .spawn_blocking(move || manager.save_changed(id, apply))
            .await
            .unwrap_or_else(|e| Err(std::io::Error::other(e)));
        match saved {
            Ok(true) => self.notify_changed(task.id),
            Ok(false) => return Ok(RefreshOutcome::NotTried),
            Err(error) => return Err(DownloadError::from_io(&error)),
        }
        Ok(RefreshOutcome::Fresh)
    }

    async fn keep_track(
        &self,
        task: &Task,
        old: &Source,
        fresh: &Source,
        whole: Option<&Path>,
        stop: &mut watch::Receiver<bool>,
    ) -> bool {
        if !old.same_track(fresh) || old.stream || fresh.stream {
            return false;
        }
        let part = whole.map_or_else(|| task.part_path(), |path| with_suffix(path, ".part"));
        let path = whole.filter(|path| path.exists()).unwrap_or(&part);
        tokio::select! {
            biased;
            _ = http::until_stopped(stop) => false,
            matches = async {
                let mut fresh = fresh.clone();
                self.add_session_headers(&mut fresh).await;
                http::spot_check(&self.inner.client, &fresh, path).await
            } => matches,
        }
    }

    /// Fetches the site's subtitles `from` and keeps them as SRT next to the file at `video`. A video is whole without
    /// them: subtitles that can't be fetched or read are left out, and the download is saved all the same.
    async fn save_subtitles(&self, from: &FromSite, source_url: &str, video: &Path) {
        let mut request = self.inner.client.get(&from.url).timeout(SUBTITLES_WITHIN);
        for (name, value) in subtitles::headers_for(&from.url, source_url, &from.headers) {
            request = request.header(name, value);
        }
        let Ok(mut answer) = request.send().await.and_then(reqwest::Response::error_for_status) else { return };
        if answer.content_length().is_some_and(|len| len > SUBTITLES_AT_MOST) {
            return;
        }
        let mut bytes = Vec::new();
        loop {
            match answer.chunk().await {
                Ok(Some(chunk)) => {
                    if (bytes.len() as u64).saturating_add(chunk.len() as u64) > SUBTITLES_AT_MOST {
                        return;
                    }
                    bytes.extend_from_slice(&chunk);
                }
                Ok(None) => break,
                Err(_) => return,
            }
        }
        let lines = subtitles::parse(&String::from_utf8_lossy(&bytes));
        if !lines.is_empty() && video.exists() {
            let _ = std::fs::write(subtitles::file_for(video, &from.language), subtitles::to_srt(&lines));
        }
    }

    /// `task` as it is fetched: a source saved from a page carries the browser's cookies and user agent for its
    /// address, as they are now. Only this copy carries them; the list of downloads never does.
    async fn signed_in(&self, mut task: Task) -> Task {
        for source in std::iter::once(&mut task.source).chain(task.sound.as_mut()) {
            self.add_session_headers(source).await;
        }
        task
    }

    async fn add_session_headers(&self, source: &mut Source) {
        if !source.session {
            return;
        }
        let Some(session) = lock(&self.inner.session).clone() else { return };
        let url = source.url.clone();
        let headers = self.inner.runtime.spawn_blocking(move || session(&url)).await.unwrap_or_default();
        for (name, value) in headers {
            source.headers.retain(|have, _| !have.eq_ignore_ascii_case(&name));
            source.headers.insert(name, value);
        }
    }

    /// Fetches `source` into `part`. Its progress is counted among other files: `before` bytes already
    /// whole, and `after` bytes (when known) still to come.
    async fn fetch_into(
        &self,
        task: &Task,
        source: &Source,
        part: &Path,
        (before, after): (u64, Option<u64>),
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        let mut meter = Meter::new(task.id);
        let manager = self.clone();
        #[cfg(test)]
        let http_waits = lock(&self.inner.http_retry_waits).clone();
        #[cfg(test)]
        {
            http::fetch_with_waits(
                &self.inner.client,
                source,
                part,
                stop,
                &mut |p| {
                    // Halves of unknown size count once they start, rather than leaving no total at all.
                    let total = p.total.map(|this| before + this + after.unwrap_or(0));
                    manager.progress(&mut meter, Progress { done: before + p.done, total })
                },
                &http_waits,
            )
            .await
        }
        #[cfg(not(test))]
        {
            http::fetch(&self.inner.client, source, part, stop, &mut |p| {
                // Halves of unknown size count once they start, rather than leaving no total at all.
                let total = p.total.map(|this| before + this + after.unwrap_or(0));
                manager.progress(&mut meter, Progress { done: before + p.done, total })
            })
            .await
        }
    }

    /// The picture, then the sound, each into its half once whole, then the two joined into the `.part` file; or
    /// for a stream, its pieces into "name.stream", then copied into an MP4. Halves already whole (from before a
    /// pause, or a closed app) are not fetched again.
    async fn fetch_and_copy(&self, task: &Task, stop: &watch::Receiver<bool>) -> Result<Outcome, DownloadError> {
        let joiner = lock(&self.inner.joiner).clone().ok_or(match task.sound {
            Some(_) => DownloadError::CouldNotJoin,
            None => DownloadError::CouldNotConvert,
        })?;
        let halves: Vec<(Option<Step>, &Source, PathBuf)> = match &task.sound {
            Some(sound) => vec![
                (Some(Step::Picture), &task.source, task.half("picture")),
                (Some(Step::Sound), sound, task.half("sound")),
            ],
            None => vec![(None, &task.source, task.half("stream"))],
        };
        let mut before = 0;
        for (i, (step, source, file)) in halves.iter().enumerate() {
            // The halves still to come, by the size the site gave; this one's own is the server's (or for a
            // stream, worked out from its pieces), which is nearer.
            let after = halves[i + 1..].iter().map(|(_, source, _)| source.expected_size).sum::<Option<u64>>();
            if !file.exists() {
                if let Some(step) = step {
                    self.set_step(task.id, *step).await;
                }
                let part = with_suffix(file, ".part");
                if self.fetch_into(task, source, &part, (before, after), stop).await? == Outcome::Stopped {
                    return Ok(Outcome::Stopped);
                }
                std::fs::rename(&part, file).map_err(|e| DownloadError::from_io(&e))?;
            }
            before += file_size(file);
        }
        let outcome = match halves.as_slice() {
            [(_, _, picture), (_, _, sound)] => {
                self.set_step(task.id, Step::Joining).await;
                joiner.join(picture, sound, &task.part_path(), stop).await?
            }
            [(_, _, stream)] => {
                self.set_step(task.id, Step::Saving).await;
                joiner.convert(stream, &task.part_path(), stop).await?
            }
            _ => unreachable!("a download has one source or two"),
        };
        Ok(outcome)
    }

    /// A ZIP of an account's posts: its list (made once, by the lister, and refreshed once per run on HTTP 401, 403,
    /// or 410), each file not yet fetched, then the ZIP packed into the `.part` file. What is done is read from the
    /// archive's folder, so it carries on from there.
    async fn make_archive(
        &self,
        task: &Task,
        retry: bool,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        let account = task.account.clone().ok_or(DownloadError::CouldNotList)?;
        let folder = archive::folder_of(&task.path);
        tokio::fs::create_dir_all(&folder).await.map_err(|e| DownloadError::from_io(&e))?;
        let list = folder.join(archive::LIST);
        let had_list = list.exists();
        let mut freshness = if !had_list || retry {
            if self.list_again(task, account.clone(), &folder, stop).await? == Listed::Stopped || *stop.borrow() {
                return Ok(Outcome::Stopped);
            }
            if retry {
                lock(&self.inner.retries).remove(&task.id);
            }
            if had_list {
                ArchiveList::Refreshed
            } else {
                ArchiveList::Initial
            }
        } else {
            ArchiveList::Initial
        };
        let mut entries = archive::read_entries(&list).map_err(|e| DownloadError::from_io(&e))?;
        if entries.is_empty() {
            return Err(DownloadError::NothingToSave);
        }
        let mut refused_after_refresh = HashSet::new();
        'fetch: loop {
            let mut before: u64 = entries.iter().map(|e| file_size(&folder.join(&e.name))).sum();
            for entry in &entries {
                if *stop.borrow() {
                    return Ok(Outcome::Stopped);
                }
                if archive::is_done(&folder, entry) || refused_after_refresh.contains(&entry.name) {
                    continue;
                }
                let saved = entries
                    .iter()
                    .filter(|e| archive::is_done(&folder, e) || refused_after_refresh.contains(&e.name))
                    .count();
                self.set_archive(task.id, ArchiveProgress { found: entries.len(), saved, listing: false });
                #[cfg(test)]
                if let Some(error) = lock(&self.inner.on_archive_entry).as_ref().and_then(|hook| hook(&entry.name)) {
                    return Err(error);
                }
                match self.fetch_entry(task, &folder, entry, before, stop).await? {
                    EntryOutcome::Done => {}
                    EntryOutcome::Stopped => return Ok(Outcome::Stopped),
                    EntryOutcome::Expired(_) => match freshness {
                        ArchiveList::Initial => {
                            if self.list_again(task, account.clone(), &folder, stop).await? == Listed::Stopped
                                || *stop.borrow()
                            {
                                return Ok(Outcome::Stopped);
                            }
                            freshness = ArchiveList::Refreshed;
                            entries = archive::read_entries(&list).map_err(|e| DownloadError::from_io(&e))?;
                            if entries.is_empty() {
                                return Err(DownloadError::NothingToSave);
                            }
                            continue 'fetch;
                        }
                        ArchiveList::Refreshed => {
                            refused_after_refresh.insert(entry.name.clone());
                        }
                    },
                }
                before += file_size(&folder.join(&entry.name));
            }
            break;
        }
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        if !refused_after_refresh.is_empty() {
            if !entries.iter().any(|e| folder.join(&e.name).exists()) {
                return Err(DownloadError::RefusedAgain);
            }
            for entry in &entries {
                if refused_after_refresh.contains(&entry.name) {
                    let marker = folder.join(format!("{}{}", entry.name, archive::LEFT_OUT));
                    std::fs::write(&marker, b"").map_err(|e| DownloadError::from_io(&e))?;
                }
            }
        }
        self.set_archive(task.id, ArchiveProgress { found: entries.len(), saved: entries.len(), listing: false });
        let (out, packed_from) = (task.part_path(), folder.clone());
        let pack_stop = stop.clone();
        #[cfg(test)]
        let on_pack_check = lock(&self.inner.on_pack_check).clone();
        #[cfg(test)]
        let on_pack_sync = lock(&self.inner.on_pack_sync).clone();
        let packed = self
            .inner
            .runtime
            .spawn_blocking(move || {
                let is_stopped = || {
                    #[cfg(test)]
                    if let Some(hook) = &on_pack_check {
                        hook();
                    }
                    *pack_stop.borrow()
                };
                #[cfg(test)]
                if let Some(hook) = on_pack_sync {
                    return archive::pack_with_sync(&packed_from, &entries, &out, is_stopped, |file| hook(file));
                }
                archive::pack(&packed_from, &entries, &out, is_stopped)
            })
            .await
            .unwrap_or(Err(DownloadError::CantWrite));
        match packed {
            Ok(Packed::Done) => Ok(Outcome::Done),
            Ok(Packed::Stopped) => {
                // Remove the partial ZIP; fetched files stay for resume (cancel deletes the folder in `run`).
                let _ = std::fs::remove_file(task.part_path());
                Ok(Outcome::Stopped)
            }
            Err(error) => {
                // The fetched files stay, so Retry only packs them again.
                let _ = std::fs::remove_file(task.part_path());
                Err(error)
            }
        }
    }

    /// [`Self::list_account`], keeping in the new list what an earlier one named and is already done: a post may be
    /// gone from the account by now, but its saved files still belong in the ZIP.
    async fn list_again(
        &self,
        task: &Task,
        account: Account,
        folder: &Path,
        stop: &watch::Receiver<bool>,
    ) -> Result<Listed, DownloadError> {
        let list = folder.join(archive::LIST);
        let before = archive::read_entries(&list).unwrap_or_default();
        let listed = self.list_account(task, account, folder, stop).await?;
        // Before any stop is looked at: the old list is replaced by now, and a resume reads only the new one.
        if listed == Listed::Whole
            && archive::keep_done(folder, &list, &before).map_err(|e| DownloadError::from_io(&e))? == 0
        {
            return Err(DownloadError::NothingToSave);
        }
        Ok(listed)
    }

    /// Lists `account` into the archive's folder, telling the window how many files it has found as it goes. A
    /// pause or cancel writes `folder/stop`, waits briefly for a graceful stop, and then flips `request.cancel` so
    /// a stalled engine process is killed promptly.
    async fn list_account(
        &self,
        task: &Task,
        account: Account,
        folder: &Path,
        stop: &watch::Receiver<bool>,
    ) -> Result<Listed, DownloadError> {
        let lister = lock(&self.inner.lister).clone().ok_or(DownloadError::CouldNotList)?;
        let cancel = crate::engine::cancel_flag();
        let _cancel_on_drop = crate::engine::CancelOnDrop::new(cancel.clone());
        let request = ListRequest {
            account,
            list: folder.join(archive::LIST),
            stop: folder.join(archive::STOP),
            cancel: cancel.clone(),
        };
        let _ = std::fs::remove_file(&request.stop);
        let partial = archive::partial_of(&request.list);
        let _ = std::fs::remove_file(&partial);
        let stop_file = request.stop.clone();
        self.set_archive(task.id, ArchiveProgress { found: 0, saved: 0, listing: true });
        let mut listing = self.inner.runtime.spawn_blocking(move || lister(&request));
        let mut stop = stop.clone();
        let mut stop_written = *stop.borrow_and_update();
        let mut force_at: Option<Pin<Box<tokio::time::Sleep>>> = None;
        if stop_written {
            let _ = std::fs::write(&stop_file, b"");
            force_at = Some(Box::pin(tokio::time::sleep(LISTING_STOP_GRACE)));
        }
        let mut every_second = tokio::time::interval(Duration::from_secs(1));
        let listed = loop {
            tokio::select! {
                result = &mut listing => break result.unwrap_or(Err(DownloadError::CouldNotList))?,
                _ = every_second.tick() => {
                    let found = archive::count_lines(&partial);
                    self.set_archive(task.id, ArchiveProgress { found, saved: 0, listing: true });
                }
                changed = stop.changed(), if !stop_written => {
                    if changed.is_err() || *stop.borrow_and_update() {
                        let _ = std::fs::write(&stop_file, b"");
                        stop_written = true;
                        force_at = Some(Box::pin(tokio::time::sleep(LISTING_STOP_GRACE)));
                    }
                }
                _ = async {
                    if let Some(sleep) = force_at.as_mut() {
                        sleep.await;
                    }
                }, if force_at.is_some() => {
                    cancel.store(true, Ordering::Release);
                    force_at = None;
                }
            }
        };
        let _ = std::fs::remove_file(&stop_file);
        Ok(listed)
    }

    /// Fetches one file of an archive into "name.part", then renames it whole. A file the site no longer has (HTTP
    /// 404) is left out at once; an expired-address refusal (HTTP 401, 403, or 410) returns [`EntryOutcome::Expired`]
    /// immediately so `make_archive` can re-list once. Anything else that may pass is asked for again after a wait, a
    /// few times; after that, a connection or a site that is still failing stops the archive so the person can retry
    /// later, and a file that keeps failing on its own is left out, so one bad file never holds up the rest.
    async fn fetch_entry(
        &self,
        task: &Task,
        folder: &Path,
        entry: &archive::Entry,
        before: u64,
        stop: &watch::Receiver<bool>,
    ) -> Result<EntryOutcome, DownloadError> {
        let whole = folder.join(&entry.name);
        let part = folder.join(format!("{}.part", entry.name));
        // Never the browser's cookies: an archive uses the person's sign-in only to list, and only if chosen.
        let source =
            Source { url: entry.url.clone(), headers: entry.headers.iter().cloned().collect(), ..Source::default() };
        #[cfg(test)]
        let waits_override = lock(&self.inner.archive_retry_waits).clone();
        #[cfg(test)]
        let mut waits = waits_override.iter();
        #[cfg(not(test))]
        let mut waits = archive::RETRY_WAITS.iter();
        loop {
            match self.fetch_into(task, &source, &part, (before, None), stop).await {
                Ok(Outcome::Done) => {
                    std::fs::rename(&part, &whole).map_err(|e| DownloadError::from_io(&e))?;
                    return Ok(EntryOutcome::Done);
                }
                Ok(Outcome::Stopped) => return Ok(EntryOutcome::Stopped),
                Err(error @ (DownloadError::StorageFull | DownloadError::CantWrite)) => return Err(error),
                Err(error) if error.address_expired() => {
                    let _ = std::fs::remove_file(&part);
                    return Ok(EntryOutcome::Expired(error));
                }
                Err(DownloadError::Http(404)) => break,
                Err(error) => match waits.next() {
                    Some(wait) => {
                        #[cfg(test)]
                        {
                            self.inner.archive_backoff_entered.fetch_add(1, Ordering::SeqCst);
                            self.inner.archive_backoff_notify.notify_one();
                        }
                        let mut stop = stop.clone();
                        tokio::select! {
                            _ = tokio::time::sleep(*wait) => {
                                #[cfg(test)]
                                self.inner.archive_backoff_completed.fetch_add(1, Ordering::SeqCst);
                            }
                            _ = stop.wait_for(|stopped| *stopped) => return Ok(EntryOutcome::Stopped),
                        }
                    }
                    None if matches!(error, DownloadError::Network | DownloadError::Http(429 | 500..=599)) => {
                        return Err(error);
                    }
                    None => break,
                },
            }
        }
        let _ = std::fs::remove_file(&part);
        std::fs::write(folder.join(format!("{}{}", entry.name, archive::LEFT_OUT)), b"")
            .map_err(|e| DownloadError::from_io(&e))?;
        Ok(EntryOutcome::Done)
    }

    fn set_archive(&self, id: u64, progress: ArchiveProgress) {
        let changed = {
            let mut tasks = lock(&self.inner.tasks);
            match tasks.iter_mut().find(|t| t.id == id) {
                Some(task) if task.archive != Some(progress) => {
                    task.archive = Some(progress);
                    true
                }
                _ => false,
            }
        };
        if changed {
            self.notify_changed(id);
        }
    }

    async fn set_step(&self, id: u64, step: Step) {
        if let Some(task) = lock(&self.inner.tasks).iter_mut().find(|t| t.id == id) {
            task.step = Some(step);
        }
        self.changed_async(id).await;
    }

    fn progress(&self, meter: &mut Meter, progress: Progress) {
        if let Some(task) = lock(&self.inner.tasks).iter_mut().find(|t| t.id == meter.id) {
            task.done = progress.done;
            task.total = progress.total;
        }
        if let Some(bytes_per_second) = meter.tick(progress.done) {
            (self.inner.listener)(Event::Progress {
                id: meter.id,
                done: progress.done,
                total: progress.total,
                bytes_per_second,
            });
        }
    }

    fn notify_changed(&self, id: u64) {
        if let Some(task) = self.get(id) {
            (self.inner.listener)(Event::Changed(Box::new(task)));
        }
    }

    fn notify_subtitles_settled(&self, id: u64) {
        if let Some(task) = self.get(id).filter(|t| t.state == State::Completed) {
            (self.inner.listener)(Event::SubtitlesSettled(Box::new(task)));
        }
    }

    fn changed(&self, id: u64) {
        self.save();
        self.notify_changed(id);
    }

    async fn changed_async(&self, id: u64) {
        let _ = self.save_async().await;
        self.notify_changed(id);
    }

    fn save_snapshot(&self) -> std::io::Result<()> {
        let _guard = lock(&self.inner.save_lock);
        let snapshot = lock(&self.inner.tasks).clone();
        self.save_tasks(&snapshot)
    }

    /// Writes the list with `change` made to `id`, then makes it in the list too; false when `id` is gone. Others
    /// see the change only once it is saved, and a save failure leaves the list as it was.
    fn save_changed(&self, id: u64, change: impl Fn(&mut Task)) -> std::io::Result<bool> {
        let _guard = lock(&self.inner.save_lock);
        let mut snapshot = lock(&self.inner.tasks).clone();
        let Some(saved) = snapshot.iter_mut().find(|t| t.id == id) else { return Ok(false) };
        change(saved);
        self.save_tasks(&snapshot)?;
        let mut tasks = lock(&self.inner.tasks);
        let Some(current) = tasks.iter_mut().find(|t| t.id == id) else { return Ok(false) };
        change(current);
        Ok(true)
    }

    fn save(&self) {
        let _ = self.save_snapshot();
    }

    async fn save_async(&self) -> std::io::Result<()> {
        let manager = self.clone();
        self.inner
            .runtime
            .spawn_blocking(move || manager.save_snapshot())
            .await
            .unwrap_or_else(|e| Err(std::io::Error::other(e)))
    }

    /// Written whole to a temporary file, flushed to disk, and moved into place, so a crash never leaves half a list.
    fn save_tasks(&self, tasks: &[Task]) -> std::io::Result<()> {
        #[cfg(test)]
        self.inner.save_count.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let json = serde_json::to_vec_pretty(tasks)?;
        let temporary = saving_path_for(&self.inner.store);
        if let Some(folder) = self.inner.store.parent() {
            std::fs::create_dir_all(folder)?;
        }
        if self.inner.unread_store.load(Ordering::Relaxed) {
            match backup_corrupt_store(&self.inner.store) {
                Ok(_) => {}
                Err(error) if error.kind() == ErrorKind::NotFound => {}
                Err(error) => return Err(error),
            }
            self.inner.unread_store.store(false, Ordering::Relaxed);
        }
        let result = (|| -> std::io::Result<()> {
            let mut file = OpenOptions::new().create(true).write(true).truncate(true).open(&temporary)?;
            file.write_all(&json)?;
            file.sync_all()?;
            drop(file);
            self.rename_store(&temporary, tasks)
        })();
        if result.is_err() {
            let _ = std::fs::remove_file(&temporary);
        }
        result
    }

    /// Renames `temporary` over `self.inner.store`, retrying boundedly on transient file-lock errors.
    /// Called only while holding `save_lock` (never `tasks` or `running`).
    fn rename_store(&self, temporary: &Path, tasks: &[Task]) -> std::io::Result<()> {
        #[cfg(test)]
        let waits = lock(&self.inner.save_rename_retry_waits).clone();
        #[cfg(not(test))]
        let waits = SAVE_RENAME_RETRY_WAITS;
        #[cfg(test)]
        let hook = lock(&self.inner.on_save_rename).clone();

        let mut waits = waits.iter();
        loop {
            #[cfg(test)]
            let attempt = match &hook {
                Some(hook) => hook(temporary, &self.inner.store, tasks),
                None => std::fs::rename(temporary, &self.inner.store),
            };
            #[cfg(not(test))]
            let attempt = {
                let _ = tasks;
                std::fs::rename(temporary, &self.inner.store)
            };
            match attempt {
                Ok(()) => return Ok(()),
                Err(error) if is_transient_rename_error(&error) => match waits.next() {
                    Some(wait) => {
                        if !wait.is_zero() {
                            std::thread::sleep(*wait);
                        }
                    }
                    None => return Err(error),
                },
                Err(error) => return Err(error),
            }
        }
    }
}

fn saving_path_for(store: &Path) -> PathBuf {
    store.with_extension("json.saving")
}

fn load_tasks_from(path: &Path) -> Option<Vec<Task>> {
    std::fs::read(path).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok())
}

/// What became of the `downloads.json` on disk at the start.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Found {
    /// All it held is in the list (or there was none), so the list can be saved straight away.
    Known,
    /// It was damaged and is now kept under another name; there is nothing to save yet.
    MovedAside,
    /// It is still in place with downloads the list may lack; it is moved aside before anything is saved over it.
    Unread,
}

struct Loaded {
    tasks: Vec<Task>,
    store: Found,
}

/// Moves a corrupt `downloads.json` aside under a unique name so its contents are preserved for inspection.
fn backup_corrupt_store(store: &Path) -> std::io::Result<PathBuf> {
    let name = store.file_name().and_then(|n| n.to_str()).unwrap_or("downloads.json");
    let timestamp = now();
    let folder = store.parent().unwrap_or(Path::new("."));
    let mut candidate = folder.join(format!("{name}.corrupt.{timestamp}"));
    let mut suffix = 1u64;
    while candidate.exists() {
        candidate = folder.join(format!("{name}.corrupt.{timestamp}.{suffix}"));
        suffix += 1;
    }
    std::fs::rename(store, &candidate)?;
    Ok(candidate)
}

/// Loads the list from `store` on startup.
///
/// Corrupt stores are backed up rather than overwritten with `[]`, recovering from a valid `downloads.json.saving`
/// when available. A store that can't be read (locked, no access) is left as it is, and never written over later.
fn load_store(store: &Path) -> Loaded {
    match std::fs::read(store) {
        Ok(bytes) => match serde_json::from_slice::<Vec<Task>>(&bytes) {
            Ok(tasks) => Loaded { tasks, store: Found::Known },
            Err(_) => {
                let recovered = load_tasks_from(&saving_path_for(store));
                let moved = backup_corrupt_store(store).is_ok();
                let store = match (moved, &recovered) {
                    (true, Some(_)) => Found::Known,
                    (true, None) => Found::MovedAside,
                    (false, _) => Found::Unread,
                };
                Loaded { tasks: recovered.unwrap_or_default(), store }
            }
        },
        Err(error) if error.kind() == ErrorKind::NotFound => {
            let tasks = load_tasks_from(&saving_path_for(store)).unwrap_or_default();
            Loaded { tasks, store: Found::Known }
        }
        Err(_) => Loaded { tasks: Vec::new(), store: Found::Unread },
    }
}

/// Highest numeric download ID seen among `videos/<id>.*` sidecar files beside `store`.
fn max_video_id(store: &Path) -> u64 {
    let Some(folder) = store.parent() else { return 0 };
    let Ok(entries) = std::fs::read_dir(folder.join(crate::video::FOLDER)) else { return 0 };
    entries
        .filter_map(Result::ok)
        .filter_map(|entry| {
            let name = entry.file_name();
            let name = name.to_str()?;
            let (prefix, rest) = name.split_once('.')?;
            if rest.is_empty() {
                return None;
            }
            prefix.parse::<u64>().ok()
        })
        .max()
        .unwrap_or(0)
}

/// Deletes what a cancelled download left on the way to its file: its `.part` and halves, or an archive's folder.
fn delete_leftovers(task: &Task) {
    for file in task.leftovers() {
        let _ = std::fs::remove_file(file);
    }
    if task.account.is_some() || (task.is_torrent() && task.state != State::Completed) {
        let _ = std::fs::remove_dir_all(archive::folder_of(&task.path));
    }
    if task.is_torrent() {
        let _ = std::fs::remove_file(with_suffix(&task.path, ".zip.part"));
    }
}

fn path_key(path: &Path) -> String {
    path.to_string_lossy().to_lowercase()
}

/// Deletes leftover work files for persisted completed downloads on startup (e.g. after a crash between
/// `save_tasks` and `delete_leftovers`), never touching a person's own files or any work file or folder
/// belonging to an unfinished download.
fn sweep_completed_leftovers(tasks: &[Task]) {
    let mut protected_files = HashSet::new();
    let mut protected_dirs = HashSet::new();
    for task in tasks {
        protected_files.insert(path_key(&task.path));
        if task.state != State::Completed {
            for file in task.leftovers() {
                protected_files.insert(path_key(&file));
            }
            if task.account.is_some() || task.is_torrent() {
                protected_dirs.insert(path_key(&archive::folder_of(&task.path)));
            }
        }
    }
    for task in tasks {
        if task.state != State::Completed || task.is_own() {
            continue;
        }
        for file in task.leftovers() {
            if !protected_files.contains(&path_key(&file)) {
                let _ = std::fs::remove_file(file);
            }
        }
        if task.account.is_some() {
            let folder = archive::folder_of(&task.path);
            if !protected_dirs.contains(&path_key(&folder)) {
                let _ = std::fs::remove_dir_all(folder);
            }
        }
    }
}

fn is_transient_rename_error(error: &std::io::Error) -> bool {
    if matches!(
        error.kind(),
        ErrorKind::PermissionDenied | ErrorKind::WouldBlock | ErrorKind::Interrupted | ErrorKind::ResourceBusy
    ) {
        return true;
    }
    #[cfg(windows)]
    if matches!(error.raw_os_error(), Some(5 | 32 | 33)) {
        // ERROR_ACCESS_DENIED (5), ERROR_SHARING_VIOLATION (32), ERROR_LOCK_VIOLATION (33).
        return true;
    }
    false
}

fn file_size(path: &Path) -> u64 {
    std::fs::metadata(path).map_or(0, |m| m.len())
}

async fn prepare_folder(path: &Path) -> Result<(), DownloadError> {
    match path.parent() {
        Some(folder) => tokio::fs::create_dir_all(folder).await.map_err(|e| DownloadError::from_io(&e)),
        None => Ok(()),
    }
}

/// Moves the whole `.part` file to its name, or the next free one if a file of that name appeared meanwhile.
/// Seconds since 1970.
fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs())
}

/// Lowercased file names currently reserved by unfinished tasks and active/draining workers,
/// optionally excluding `exclude_id` (the download currently finalizing).
/// A download as it enters the queue, under a name no file and none of `taken` has.
fn new_task(
    id: u64,
    new: NewDownload,
    account: Option<Account>,
    deferred: Option<Wanted>,
    taken: &HashSet<String>,
) -> Task {
    Task {
        id,
        title: new.title,
        page_url: new.page_url,
        lookup_from: new.lookup_from,
        choice: new.choice,
        kind: new.kind,
        path: names::unique_path(&new.folder, &new.file_name, taken),
        source: new.source,
        thumbnail: new.thumbnail,
        group: new.group,
        state: State::Queued,
        done: 0,
        total: None,
        added: now(),
        ended: None,
        sound: new.sound,
        step: None,
        account,
        archive: None,
        subtitles: new.subtitles,
        deferred,
    }
}

fn reserved_file_names(tasks: &[Task], running: &HashMap<u64, Running>, exclude_id: Option<u64>) -> HashSet<String> {
    tasks
        .iter()
        .filter(|t| t.state != State::Completed && Some(t.id) != exclude_id)
        .map(|t| &t.path)
        .chain(running.iter().filter(|(&id, _)| Some(id) != exclude_id).map(|(_, r)| &r.path))
        .filter_map(|p| p.file_name()?.to_str().map(str::to_lowercase))
        .collect()
}

fn is_name_taken(path: &Path, taken: &HashSet<String>) -> bool {
    path.file_name().and_then(|n| n.to_str()).is_some_and(|n| taken.contains(&n.to_lowercase()))
}

fn is_hard_link_unsupported(error: &std::io::Error) -> bool {
    if matches!(error.kind(), ErrorKind::Unsupported | ErrorKind::CrossesDevices | ErrorKind::PermissionDenied) {
        return true;
    }
    #[cfg(windows)]
    if matches!(error.raw_os_error(), Some(1 | 50)) {
        // ERROR_INVALID_FUNCTION (1) / ERROR_NOT_SUPPORTED (50) on FAT32/exFAT volumes.
        return true;
    }
    false
}

/// Moves `src` to `dst` without overwriting an existing file at `dst`.
fn move_without_clobber(src: &Path, dst: &Path) -> std::io::Result<()> {
    move_without_clobber_with(src, dst, |s, d| std::fs::hard_link(s, d), |s, d| std::fs::rename(s, d))
}

fn move_without_clobber_with(
    src: &Path,
    dst: &Path,
    mut link: impl FnMut(&Path, &Path) -> std::io::Result<()>,
    mut rename: impl FnMut(&Path, &Path) -> std::io::Result<()>,
) -> std::io::Result<()> {
    match link(src, dst) {
        Ok(()) => {
            let _ = std::fs::remove_file(src);
            Ok(())
        }
        Err(error) if error.kind() == ErrorKind::AlreadyExists => Err(error),
        Err(error) if is_hard_link_unsupported(&error) => {
            if dst.exists() {
                return Err(std::io::Error::new(ErrorKind::AlreadyExists, "destination already exists"));
            }
            rename(src, dst)
        }
        Err(error) => Err(error),
    }
}

/// Moves the whole `.part` file to its name, or the next free one if a file of that name appeared meanwhile.
#[cfg(test)]
fn finish(part: &Path, path: &Path) -> Result<PathBuf, DownloadError> {
    finish_with_taken(part, path, &HashSet::new())
}

fn finish_with_taken(part: &Path, path: &Path, taken: &HashSet<String>) -> Result<PathBuf, DownloadError> {
    finish_with_mover(part, path, taken, |src, dst| std::fs::hard_link(src, dst), |src, dst| std::fs::rename(src, dst))
}

fn finish_with_mover(
    part: &Path,
    path: &Path,
    taken: &HashSet<String>,
    mut link: impl FnMut(&Path, &Path) -> std::io::Result<()>,
    mut rename: impl FnMut(&Path, &Path) -> std::io::Result<()>,
) -> Result<PathBuf, DownloadError> {
    let folder = path.parent().unwrap_or(Path::new("."));
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("Download");
    let mut avoided = taken.clone();
    for attempt in 0..=(names::MAX_COLLISION_ATTEMPTS + 1) {
        let target = if attempt == 0 && !path.exists() && !is_name_taken(path, &avoided) {
            path.to_path_buf()
        } else {
            names::unique_path(folder, name, &avoided)
        };
        match link(part, &target) {
            Ok(()) => {
                let _ = std::fs::remove_file(part);
                return Ok(target);
            }
            Err(error) if error.kind() == ErrorKind::AlreadyExists => {
                if let Some(n) = target.file_name().and_then(|n| n.to_str()) {
                    avoided.insert(n.to_lowercase());
                }
            }
            Err(error) if is_hard_link_unsupported(&error) => {
                if target.exists() {
                    if let Some(n) = target.file_name().and_then(|n| n.to_str()) {
                        avoided.insert(n.to_lowercase());
                    }
                    continue;
                }
                rename(part, &target).map_err(|e| DownloadError::from_io(&e))?;
                return Ok(target);
            }
            Err(error) => return Err(DownloadError::from_io(&error)),
        }
    }
    Err(DownloadError::CantWrite)
}

/// Tells Windows the file came from the internet, as browsers do, so it checks an app or a document before opening it.
/// Only the zone is written, not the address. A disk that cannot hold the mark (FAT) keeps the file without it.
fn mark_from_the_web(path: &Path) {
    if cfg!(windows) {
        let mut mark = path.as_os_str().to_owned();
        mark.push(":Zone.Identifier");
        let _ = std::fs::write(mark, "[ZoneTransfer]\r\nZoneId=3\r\n");
    }
}

/// Speed over the last few seconds, reported at most every `PROGRESS_EVERY`.
struct Meter {
    id: u64,
    samples: Vec<(Instant, u64)>,
    last_report: Option<Instant>,
}

impl Meter {
    fn new(id: u64) -> Meter {
        Meter { id, samples: Vec::new(), last_report: None }
    }

    fn tick(&mut self, done: u64) -> Option<u64> {
        let now = Instant::now();
        self.samples.push((now, done));
        self.samples.retain(|(at, _)| now.duration_since(*at) <= Duration::from_secs(3));
        if self.last_report.is_some_and(|at| now.duration_since(at) < PROGRESS_EVERY) {
            return None;
        }
        self.last_report = Some(now);
        let (first_at, first_done) = self.samples[0];
        let seconds = now.duration_since(first_at).as_secs_f64();
        Some(if seconds > 0.2 { ((done.saturating_sub(first_done)) as f64 / seconds) as u64 } else { 0 })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::download::testserver::{Behaviour, Gate, TestServer};
    use std::sync::Arc;

    struct Setup {
        manager: Manager,
        events: Arc<Mutex<Vec<Event>>>,
        folder: tempfile::TempDir,
    }

    fn setup(at_once: usize) -> Setup {
        let folder = tempfile::tempdir().unwrap();
        let events = Arc::new(Mutex::new(Vec::new()));
        let seen = events.clone();
        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |e| seen.lock().unwrap().push(e)),
            at_once,
        );
        Setup { manager, events, folder }
    }

    fn new_download(setup: &Setup, server: &TestServer, name: &str) -> NewDownload {
        NewDownload {
            title: "Me at the zoo".into(),
            page_url: "https://www.youtube.com/watch?v=jNQXAC9IVRw".into(),
            lookup_from: None,
            choice: "Audio only".into(),
            kind: Kind::Audio,
            file_name: name.into(),
            folder: setup.folder.path().join("Downloads"),
            source: Source {
                url: server.url("/file"),
                headers: Default::default(),
                expected_size: None,
                ..Source::default()
            },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: None,
        }
    }

    fn fresh_on_retry(s: &Setup, fresh: Fresh) {
        s.manager.set_refresh(Arc::new(move |_| {
            let fresh = fresh.clone();
            Box::pin(async move { Some(fresh) })
        }));
    }

    fn body(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i % 253) as u8).collect()
    }

    async fn wait_for(manager: &Manager, id: u64, want: impl Fn(&State) -> bool) -> Task {
        // A minute, and only a stuck download uses it up: a busy Windows runner needs over ten seconds for a hundred files
        for _ in 0..2400 {
            if let Some(task) = manager.get(id).filter(|t| want(&t.state)) {
                return task;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        panic!("download {id} never reached the state wanted: {:?}", manager.get(id));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_download_is_saved_under_its_name_and_remembered() {
        let content = body(400_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let s = setup(AT_ONCE);

        let task = s.manager.add(new_download(&s, &server, "Me at the zoo.m4a"));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        // The list is saved before the window is told, so the last event can trail the state a moment.
        for _ in 0..200 {
            let told =
                s.events.lock().unwrap().iter().any(|e| matches!(e, Event::Changed(t) if t.state == State::Completed));
            if told {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }

        assert_eq!(done.path, s.folder.path().join("Downloads").join("Me at the zoo.m4a"));
        // When it was saved, for the list's day; never before it was added.
        assert!(done.ended.is_some_and(|ended| ended >= done.added), "{:?}", done.ended);
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(!done.part_path().exists());
        assert_eq!((done.done, done.total), (400_000, Some(400_000)));

        let states: Vec<State> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) => Some(t.state),
                _ => None,
            })
            .collect();
        assert_eq!(states.first(), Some(&State::Queued));
        assert!(states.contains(&State::Downloading));
        assert_eq!(states.last(), Some(&State::Completed));

        // Opened again, the finished download is still listed.
        let again = Manager::open(
            s.folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
        );
        assert_eq!(again.list(), vec![done]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_videos_subtitles_from_the_site_are_saved_beside_it_as_srt() {
        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\n<c.white>Hello</c> there.\n".as_bytes().to_vec();
        let server = TestServer::with_files(
            vec![("/file".into(), body(50_000)), ("/subs.vtt".into(), vtt)],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let subtitles = |path: &str| FromSite {
            language: "en".into(),
            url: server.url(path),
            headers: [("User-Agent".to_string(), "Mozilla/5.0".to_string())].into(),
        };
        let new = NewDownload { subtitles: Some(subtitles("/subs.vtt")), ..new_download(&s, &server, "Clip.mp4") };
        let task = s.manager.add(new);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        let srt_path = done.path.with_file_name("Clip.en.srt");
        wait_for_file(&srt_path).await;
        let srt = std::fs::read_to_string(&srt_path).unwrap();
        assert_eq!(srt, "1\n00:00:00,500 --> 00:00:02,000\nHello there.\n\n");
        assert!(server.requests().iter().any(|r| r.contains("/subs.vtt")));

        // Subtitles the site no longer has: the video is saved all the same, without them.
        let new = NewDownload { subtitles: Some(subtitles("/gone.vtt")), ..new_download(&s, &server, "Other.mp4") };
        let task = s.manager.add(new);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        for _ in 0..200 {
            if server.requests().iter().any(|r| r.contains("/gone.vtt")) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert_eq!(std::fs::read(&done.path).unwrap(), body(50_000));
        assert!(!done.path.with_file_name("Other.en.srt").exists());
    }

    fn padded_vtt(total_bytes: usize) -> Vec<u8> {
        let prefix = b"WEBVTT\n\n00:00.500 --> 00:02.000\nHello there.\n\nNOTE ";
        assert!(total_bytes >= prefix.len());
        let mut buf = Vec::with_capacity(total_bytes);
        buf.extend_from_slice(prefix);
        buf.resize(total_bytes, b'a');
        buf
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn chunked_subtitles_are_capped_at_subtitles_at_most() {
        let max_bytes = usize::try_from(SUBTITLES_AT_MOST).unwrap();
        let exact = padded_vtt(max_bytes);
        let too_big = padded_vtt(max_bytes + 1);
        let server = TestServer::with_files(
            vec![("/exact.vtt".into(), exact), ("/too-big.vtt".into(), too_big)],
            Behaviour { chunked_200: true, ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        let downloads_dir = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&downloads_dir).unwrap();

        let exact_video = downloads_dir.join("Exact.mp4");
        std::fs::write(&exact_video, b"video").unwrap();
        let from_exact = FromSite { language: "en".into(), url: server.url("/exact.vtt"), headers: Default::default() };
        s.manager.save_subtitles(&from_exact, &server.url("/file"), &exact_video).await;
        let exact_srt = exact_video.with_file_name("Exact.en.srt");
        assert_eq!(std::fs::read_to_string(&exact_srt).unwrap(), "1\n00:00:00,500 --> 00:00:02,000\nHello there.\n\n");

        let big_video = downloads_dir.join("TooBig.mp4");
        std::fs::write(&big_video, b"video").unwrap();
        let from_big = FromSite { language: "en".into(), url: server.url("/too-big.vtt"), headers: Default::default() };
        s.manager.save_subtitles(&from_big, &server.url("/file"), &big_video).await;
        assert!(!big_video.with_file_name("TooBig.en.srt").exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn download_completes_when_chunked_subtitles_succeed_or_exceed_limit() {
        let max_bytes = usize::try_from(SUBTITLES_AT_MOST).unwrap();
        let small = "WEBVTT\n\n00:00.500 --> 00:02.000\nChunked ok.\n".as_bytes().to_vec();
        let too_big = padded_vtt(max_bytes + 1);
        let video_server = TestServer::with_files(vec![("/file".into(), body(50_000))], Behaviour::default());
        let sub_server = TestServer::with_files(
            vec![("/ok.vtt".into(), small), ("/big.vtt".into(), too_big)],
            Behaviour { chunked_200: true, ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        let subtitles =
            |path: &str| FromSite { language: "en".into(), url: sub_server.url(path), headers: Default::default() };

        let ok_task = s.manager.add(NewDownload {
            subtitles: Some(subtitles("/ok.vtt")),
            ..new_download(&s, &video_server, "ChunkedOk.mp4")
        });
        let ok_done = wait_for(&s.manager, ok_task.id, |st| *st == State::Completed).await;
        let ok_srt = ok_done.path.with_file_name("ChunkedOk.en.srt");
        wait_for_file(&ok_srt).await;
        assert_eq!(std::fs::read_to_string(&ok_srt).unwrap(), "1\n00:00:00,500 --> 00:00:02,000\nChunked ok.\n\n");

        let big_task = s.manager.add(NewDownload {
            subtitles: Some(subtitles("/big.vtt")),
            ..new_download(&s, &video_server, "ChunkedBig.mp4")
        });
        let big_done = wait_for(&s.manager, big_task.id, |st| *st == State::Completed).await;
        for _ in 0..200 {
            if sub_server.requests().iter().any(|r| r.contains("/big.vtt")) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert_eq!(std::fs::read(&big_done.path).unwrap(), body(50_000));
        assert!(!big_done.path.with_file_name("ChunkedBig.en.srt").exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn truncated_chunked_subtitles_are_not_written() {
        let vtt = padded_vtt(64 * 1024);
        let server = TestServer::with_files(
            vec![("/cut.vtt".into(), vtt)],
            Behaviour { chunked_200: true, cut_first_after: Some(32 * 1024), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        let downloads_dir = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&downloads_dir).unwrap();

        let video = downloads_dir.join("Cut.mp4");
        std::fs::write(&video, b"video").unwrap();
        let from = FromSite { language: "en".into(), url: server.url("/cut.vtt"), headers: Default::default() };
        s.manager.save_subtitles(&from, &server.url("/file"), &video).await;
        assert!(!video.with_file_name("Cut.en.srt").exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cross_host_subtitle_fetch_omits_credential_headers() {
        use crate::download::plan;
        use crate::media::{Format, Media, SubtitleTrack};

        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nHello there.\n".as_bytes().to_vec();
        let video_server = TestServer::with_files(vec![("/video.mp4".into(), body(20_000))], Behaviour::default());
        let sub_server = TestServer::with_files(vec![("/subs.vtt".into(), vtt.clone())], Behaviour::default());
        let s = setup(AT_ONCE);
        let downloads_dir = s.folder.path().join("Downloads");

        // Video on localhost:<video_port> with credential headers; subtitles on 127.0.0.1:<sub_port>.
        let video_url = video_server.url("/video.mp4").replace("127.0.0.1", "localhost");
        let sub_url = sub_server.url("/subs.vtt");
        let media = Media {
            title: "CrossOrigin".into(),
            language: Some("en".into()),
            formats: vec![Format {
                id: "22".into(),
                url: video_url.clone(),
                ext: Some("mp4".into()),
                width: Some(1280),
                height: Some(720),
                video_codec: Some("avc1".into()),
                audio_codec: Some("mp4a".into()),
                headers: [
                    ("Cookie".into(), "chaya_canary=1".into()),
                    ("Authorization".into(), "Bearer secret".into()),
                    ("Proxy-Authorization".into(), "Basic secret".into()),
                    ("User-Agent".into(), "Mozilla/5.0".into()),
                ]
                .into(),
                ..Format::default()
            }],
            subtitles: vec![SubtitleTrack { language: "en".into(), url: sub_url.clone(), automatic: false }],
            ..Media::default()
        };

        let planned =
            plan::plan(&media, "720p", "http://localhost/watch?v=1", &downloads_dir, |_| false, true).unwrap();
        let task = s.manager.add(planned.into_iter().next().unwrap());
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        wait_for_file(&done.path.with_file_name("CrossOrigin (720p).en.srt")).await;
        assert!(video_server.requests().iter().any(|r| r.contains("cookie: chaya_canary=1")));
        let sub_received = sub_server.requests();
        assert!(!sub_received.is_empty());
        assert!(sub_received.iter().any(|r| r.contains("user-agent: mozilla/5.0")));
        assert!(!sub_received.iter().any(|r| r.contains("cookie:")));
        assert!(!sub_received.iter().any(|r| r.contains("authorization:")));
        assert!(!sub_received.iter().any(|r| r.contains("proxy-authorization:")));

        // Defense-in-depth: even if FromSite already contains credential headers (e.g. from an older downloads.json),
        // Manager::save_subtitles strips them when fetching from a different origin.
        let legacy = NewDownload {
            kind: Kind::Video,
            source: Source { url: video_url, headers: Default::default(), ..Source::default() },
            subtitles: Some(FromSite {
                language: "en".into(),
                url: sub_url,
                headers: [
                    ("Cookie".into(), "legacy_canary=1".into()),
                    ("Authorization".into(), "Bearer legacy".into()),
                    ("Proxy-Authorization".into(), "Basic legacy".into()),
                    ("User-Agent".into(), "LegacyAgent/1.0".into()),
                ]
                .into(),
            }),
            ..new_download(&s, &video_server, "Legacy.mp4")
        };
        let task = s.manager.add(legacy);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        wait_for_file(&done.path.with_file_name("Legacy.en.srt")).await;
        let sub_received = sub_server.requests();
        assert!(sub_received.iter().any(|r| r.contains("user-agent: legacyagent/1.0")));
        assert!(!sub_received.iter().any(|r| r.contains("cookie:")));
        assert!(!sub_received.iter().any(|r| r.contains("authorization:")));
        assert!(!sub_received.iter().any(|r| r.contains("proxy-authorization:")));

        // Same-origin subtitle fetch preserves credential headers.
        let same_server = TestServer::with_files(
            vec![("/video.mp4".into(), body(20_000)), ("/subs.vtt".into(), vtt)],
            Behaviour::default(),
        );
        let same = NewDownload {
            kind: Kind::Video,
            source: Source { url: same_server.url("/video.mp4"), headers: Default::default(), ..Source::default() },
            subtitles: Some(FromSite {
                language: "en".into(),
                url: same_server.url("/subs.vtt"),
                headers: [("Cookie".into(), "same_origin=1".into()), ("Authorization".into(), "Bearer same".into())]
                    .into(),
            }),
            ..new_download(&s, &same_server, "SameOrigin.mp4")
        };
        let task = s.manager.add(same);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        wait_for_file(&done.path.with_file_name("SameOrigin.en.srt")).await;
        let same_sub_req = same_server.requests().into_iter().find(|r| r.contains("/subs.vtt")).unwrap();
        assert!(same_sub_req.contains("cookie: same_origin=1"));
        assert!(same_sub_req.contains("authorization: bearer same"));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_paused_download_keeps_what_arrived_and_continues_from_it() {
        let content = body(3_000_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);

        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        wait_for(&s.manager, task.id, |_| s.manager.get(task.id).is_some_and(|t| t.done > 200_000)).await;
        s.manager.pause(task.id);
        let paused = wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        tokio::time::sleep(Duration::from_millis(200)).await;
        let kept = std::fs::metadata(paused.part_path()).unwrap().len();
        assert!(kept > 0 && kept < content.len() as u64);

        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(server.requests().iter().any(|r| r.contains("range: bytes=")), "resumed with a range");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn resuming_straight_after_a_pause_waits_for_the_paused_transfer_to_stop() {
        let content = body(3_000_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);

        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        for _ in 0..3 {
            let done = s.manager.get(task.id).unwrap().done;
            wait_for(&s.manager, task.id, |_| s.manager.get(task.id).is_some_and(|t| t.done > done + 100_000)).await;
            s.manager.pause(task.id);
            s.manager.resume(task.id);
        }
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content, "one transfer at a time wrote the file");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_pages_download_carries_the_browsers_sign_in_as_it_is_now_and_never_keeps_it() {
        let content = body(3_000_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        let asked = Arc::new(Mutex::new(Vec::new()));
        let seen = asked.clone();
        s.manager.set_session(Some(Arc::new(move |url: &str| {
            let mut seen = seen.lock().unwrap();
            seen.push(url.to_string());
            vec![("Cookie".into(), format!("sid={}", seen.len())), ("User-Agent".into(), "Browser/1".into())]
        })));

        let mut from_page = new_download(&s, &server, "Clip.mp4");
        from_page.source.session = true;
        let task = s.manager.add(from_page);
        wait_for(&s.manager, task.id, |_| s.manager.get(task.id).is_some_and(|t| t.done > 200_000)).await;
        s.manager.pause(task.id);
        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        tokio::time::sleep(Duration::from_millis(200)).await;
        s.manager.resume(task.id);
        wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(*asked.lock().unwrap(), vec![server.url("/file"), server.url("/file")], "asked at each start");
        let requests = server.requests();
        assert!(
            requests[0].contains("\ncookie: sid=1") && requests[0].contains("\nuser-agent: browser/1"),
            "{}",
            requests[0]
        );
        let resumed = requests.iter().find(|r| r.contains("range: bytes=")).expect("a resumed request");
        assert!(resumed.contains("\ncookie: sid=2"), "the sign-in as it is when the download resumes: {resumed}");
        let kept = std::fs::read_to_string(s.folder.path().join("data").join("downloads.json")).unwrap();
        assert!(!kept.contains("sid=") && !kept.contains("Browser/1"), "never written down: {kept}");
        assert!(s.manager.list().iter().all(|t| !t.source.headers.contains_key("Cookie")));

        // A link's download is never given the browser's sign-in.
        let link = s.manager.add(new_download(&s, &server, "Link.mp4"));
        wait_for(&s.manager, link.id, |st| *st == State::Completed).await;
        assert_eq!(asked.lock().unwrap().len(), 2);
        assert!(!server.requests().last().unwrap().contains("cookie"));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_deletes_what_arrived_and_the_entry() {
        let server = TestServer::start(
            body(3_000_000),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);

        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        wait_for(&s.manager, task.id, |_| s.manager.get(task.id).is_some_and(|t| t.done > 100_000)).await;
        s.manager.cancel(task.id);
        tokio::time::sleep(Duration::from_millis(300)).await;

        assert!(s.manager.get(task.id).is_none());
        assert!(!task.part_path().exists());
        assert!(!task.path.exists());
        assert!(s.events.lock().unwrap().contains(&Event::Removed(task.id)));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_refused_download_fails_and_retry_with_a_fresh_address_finishes_it() {
        let refusing = TestServer::start(body(10), Behaviour { status: Some(403), ..Behaviour::default() });
        let content = body(100_000);
        let fresh = TestServer::start(content.clone(), Behaviour::default());
        let s = setup(AT_ONCE);

        let task = s.manager.add(new_download(&s, &refusing, "Clip.mp4"));
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        assert_eq!(failed.state, State::Failed(DownloadError::Http(403)));

        let source =
            Source { url: fresh.url("/file"), headers: Default::default(), expected_size: None, ..Source::default() };
        fresh_on_retry(&s, Fresh { source, sound: None, subtitles: None });
        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert_eq!(done.source.url, fresh.url("/file"));
    }

    fn write_partial(task: &Task, saved: &[u8], piece_log: Option<&str>) {
        let part = task.part_path();
        std::fs::create_dir_all(part.parent().unwrap()).unwrap();
        std::fs::write(&part, saved).unwrap();
        if let Some(log) = piece_log {
            std::fs::write(pieces::log_path(&part), log).unwrap();
        }
    }

    async fn expired_with_bytes(s: &Setup, saved: &[u8], total: u64, piece_log: Option<&str>) -> Task {
        let server = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
        let mut new = new_download(s, &server, "Clip.mp4");
        new.source.format_id = Some("140".into());
        new.source.exact_size = Some(total);
        new.source.version = Some("321".into());
        let task = s.manager.add(new);
        // Use the assigned path. The download runs once this test yields.
        write_partial(&task, saved, piece_log);
        let task = wait_for(&s.manager, task.id, |state| *state == State::Failed(DownloadError::Http(403))).await;
        assert!(server.requests()[0].contains(&format!("range: bytes={}-", saved.len())));
        task
    }

    async fn retry_from(s: &Setup, task: &Task, source: Source) -> Task {
        fresh_on_retry(s, Fresh { source, sound: None, subtitles: None });
        s.manager.retry(task.id);
        wait_for(&s.manager, task.id, |state| *state == State::Completed).await
    }

    #[tokio::test]
    async fn a_fresh_address_with_different_bytes_starts_again_even_when_the_track_matches() {
        let s = setup(AT_ONCE);
        let content = body(150_000);
        let saved = vec![255; 100_000];
        let task = expired_with_bytes(&s, &saved, content.len() as u64, None).await;
        let server = TestServer::start(content.clone(), Behaviour::default());

        let done = retry_from(&s, &task, Source { url: server.url("/fresh"), ..task.source.clone() }).await;

        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests[0].contains("range: bytes=34464-99999"));
        assert!(!requests[1].contains("range:"), "the whole file is fetched from its start");
    }

    #[tokio::test]
    async fn a_fresh_address_for_the_same_bytes_carries_on_where_the_file_stopped() {
        let s = setup(AT_ONCE);
        let content = body(150_000);
        let task = expired_with_bytes(&s, &content[..100_000], content.len() as u64, None).await;
        let server = TestServer::start(content.clone(), Behaviour::default());

        let done = retry_from(&s, &task, Source { url: server.url("/fresh"), ..task.source.clone() }).await;

        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests[0].contains("range: bytes=34464-99999"));
        assert!(requests[1].contains("range: bytes=100000-"));
    }

    #[tokio::test]
    async fn a_fresh_address_that_will_not_serve_the_check_restarts_the_track() {
        let s = setup(AT_ONCE);
        let content = body(100_000);
        let task = expired_with_bytes(&s, &content[..10_000], content.len() as u64, None).await;
        let server = TestServer::start(content.clone(), Behaviour { refuse_pieces: true, ..Behaviour::default() });

        let done = retry_from(&s, &task, Source { url: server.url("/fresh"), ..task.source.clone() }).await;

        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests[0].contains("range: bytes=0-9999"));
        assert!(!requests[1].contains("range:"));
    }

    #[tokio::test]
    async fn a_changed_or_missing_track_identity_forgets_the_file_and_its_pieces() {
        for (field, absent) in (0..3).flat_map(|field| [(field, false), (field, true)]) {
            let s = setup(AT_ONCE);
            let content = body(100_000);
            let mut task = expired_with_bytes(&s, &content, content.len() as u64, Some("0\n")).await;
            let server = TestServer::start(content.clone(), Behaviour::default());
            let mut source = Source { url: server.url("/fresh"), ..task.source.clone() };
            match (field, absent) {
                (0, false) => source.format_id = Some("141".into()),
                (1, false) => source.exact_size = Some(100_001),
                (2, false) => source.version = Some("322".into()),
                (0, true) => source.format_id = None,
                (1, true) => source.exact_size = None,
                (2, true) => source.version = None,
                _ => unreachable!(),
            }

            task = retry_from(&s, &task, source).await;

            assert_eq!(std::fs::read(&task.path).unwrap(), content);
            assert!(!pieces::log_path(&task.part_path()).exists());
            let requests = server.requests();
            assert_eq!(requests.len(), 1, "no check when identity differs or is absent: {field}, {absent}");
            assert!(!requests[0].contains("range:"), "the fresh track starts at its beginning");
        }
    }

    #[tokio::test]
    async fn the_first_refusal_is_looked_up_again_and_the_second_ends_the_download() {
        for saved in [0, 10] {
            let s = setup(AT_ONCE);
            let server = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
            let url = server.url("/fresh");
            let calls = Arc::new(Mutex::new(Vec::new()));
            let seen = calls.clone();
            s.manager.set_refresh(Arc::new(move |task| {
                seen.lock().unwrap().push((task.page_url.clone(), task.lookup_from()));
                let source = Source { url: url.clone(), ..task.source };
                Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
            }));
            let mut new = new_download(&s, &server, "Clip.mp4");
            new.lookup_from = Some(LookupFrom::Link { sign_in: true });

            new.source.format_id = Some("140".into());
            new.source.exact_size = Some(100);
            new.source.version = Some("321".into());
            let task = s.manager.add(new);
            if saved > 0 {
                write_partial(&task, &[0; 10], None);
            }
            let failed = wait_for(&s.manager, task.id, |state| matches!(state, State::Failed(_))).await;

            assert_eq!(failed.state, State::Failed(DownloadError::RefusedAgain));
            assert_eq!(TaskView::from(&failed).error.as_deref(), Some("The site refused the download again."));
            assert!(TaskView::from(&failed).retryable);
            assert_eq!(*calls.lock().unwrap(), [(task.page_url.clone(), Some(LookupFrom::Link { sign_in: true }))]);
            let requests = server.requests();
            assert!(requests[0].starts_with("get /file "));
            if saved > 0 {
                assert_eq!(requests.len(), 3, "two download requests and one spot check");
                assert!(requests[0].contains("range: bytes=10-"));
                assert!(requests[1].starts_with("get /fresh "));
                assert!(requests[1].contains("range: bytes=0-9"));
                assert!(!task.part_path().exists());
            } else {
                assert_eq!(requests.len(), 2, "only two download requests");
            }
            let second_attempt = requests.last().unwrap();
            assert!(second_attempt.starts_with("get /fresh "));
            assert!(!second_attempt.contains("range:"), "the second download attempt starts over");
        }
    }

    #[tokio::test]
    async fn a_refused_address_is_refreshed_in_the_background_and_saved() {
        let s = setup(AT_ONCE);
        let content = body(100_000);
        let server =
            TestServer::start(content.clone(), Behaviour { refuse_path: Some("/file".into()), ..Behaviour::default() });
        let source = Source { url: server.url("/fresh"), ..Source::default() };
        fresh_on_retry(&s, Fresh { source, sound: None, subtitles: None });

        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        let done = wait_for(&s.manager, task.id, |state| matches!(state, State::Completed | State::Failed(_))).await;
        assert_eq!(done.state, State::Completed);
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert_eq!(server.requests().len(), 2);
    }

    #[tokio::test]
    async fn a_refused_spot_check_restarts_the_track_without_spending_another_attempt() {
        let content = body(100_000);
        for status in [401, 403] {
            let s = setup(AT_ONCE);
            let server = TestServer::start(
                content.clone(),
                Behaviour {
                    refuse_path: Some("/file".into()),
                    bounded_range_status: Some(status),
                    ..Behaviour::default()
                },
            );
            let mut new = new_download(&s, &server, "Clip.mp4");
            new.source.format_id = Some("140".into());
            new.source.exact_size = Some(content.len() as u64);
            new.source.version = Some("321".into());
            let source = Source { url: server.url("/fresh"), ..new.source.clone() };
            fresh_on_retry(&s, Fresh { source, sound: None, subtitles: None });

            let task = s.manager.add(new);
            write_partial(&task, &[255; 10], None);
            let done =
                wait_for(&s.manager, task.id, |state| matches!(state, State::Completed | State::Failed(_))).await;

            assert_eq!(done.state, State::Completed);
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            let requests = server.requests();
            assert_eq!(requests.len(), 3);
            assert!(requests[0].starts_with("get /file "));
            assert!(requests[0].contains("range: bytes=10-"));
            assert!(requests[1].starts_with("get /fresh "));
            assert!(requests[1].contains("range: bytes=0-9"));
            assert!(requests[2].starts_with("get /fresh "));
            assert!(!requests[2].contains("range:"));
        }
    }

    #[tokio::test]
    async fn trying_again_looks_up_the_link_once_even_when_the_fresh_address_is_refused() {
        let s = setup(AT_ONCE);
        let server = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        wait_for(&s.manager, task.id, |state| *state == State::Failed(DownloadError::Http(403))).await;
        let calls = Arc::new(Mutex::new(0));
        let seen = calls.clone();
        let url = server.url("/fresh");
        s.manager.set_refresh(Arc::new(move |task| {
            *seen.lock().unwrap() += 1;
            let source = Source { url: url.clone(), ..task.source };
            Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
        }));

        s.manager.retry(task.id);
        let failed = wait_for(&s.manager, task.id, |state| matches!(state, State::Failed(_))).await;

        assert_eq!(*calls.lock().unwrap(), 1);
        assert_eq!(failed.state, State::Failed(DownloadError::RefusedAgain));
        assert_eq!(server.requests().len(), 2);
        assert!(server.requests()[1].starts_with("get /fresh "));
    }

    #[tokio::test]
    async fn refusal_of_the_old_address_explains_that_the_lookup_could_not_refresh_it() {
        for different_shape in [false, true] {
            let s = setup(AT_ONCE);
            let server = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
            s.manager.set_refresh(Arc::new(move |task| {
                let fresh = different_shape.then(|| Fresh {
                    sound: Some(task.source.clone()),
                    source: task.source,
                    subtitles: None,
                });
                Box::pin(async move { fresh })
            }));

            let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
            let failed = wait_for(&s.manager, task.id, |state| matches!(state, State::Failed(_))).await;

            let view = TaskView::from(&failed);
            assert_eq!(
                view.error.as_deref(),
                Some("Chaya couldn't look up the link again. The site refused the old address.")
            );
            assert!(view.retryable);
            let requests = server.requests();
            assert_eq!(requests.len(), 2);
            assert!(requests.iter().all(|request| request.starts_with("get /file ")));
        }
    }

    #[tokio::test]
    async fn a_retry_uses_the_old_address_when_the_lookup_fails() {
        let s = setup(AT_ONCE);
        let server = TestServer::start(Vec::new(), Behaviour { status: Some(410), ..Behaviour::default() });
        let calls = Arc::new(Mutex::new(Vec::new()));
        let seen = calls.clone();
        s.manager.set_refresh(Arc::new(move |task| {
            seen.lock().unwrap().push(task.lookup_from());
            Box::pin(async { None })
        }));
        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        let failed = State::Failed(DownloadError::Http(410));
        wait_for(&s.manager, task.id, |state| *state == failed).await;

        s.manager.retry(task.id);
        wait_for(&s.manager, task.id, |state| *state == failed).await;

        assert_eq!(*calls.lock().unwrap(), [Some(LookupFrom::Link { sign_in: false })]);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests.iter().all(|request| request.starts_with("get /file ")));
    }

    #[tokio::test]
    async fn a_file_saved_from_a_page_cannot_be_retried_after_a_refusal() {
        for status in [401, 403] {
            let s = setup(AT_ONCE);
            let server = TestServer::start(Vec::new(), Behaviour { status: Some(status), ..Behaviour::default() });
            s.manager.set_refresh(Arc::new(|_| panic!("a page's file has no link to look up")));
            let mut new = new_download(&s, &server, "Clip.mp4");
            new.source.session = true;

            let task = s.manager.add(new);
            let failed = wait_for(&s.manager, task.id, |state| matches!(state, State::Failed(_))).await;
            assert_eq!(failed.state, State::Failed(DownloadError::Http(status)));
            assert!(!TaskView::from(&failed).retryable);
            s.manager.retry(task.id);
            assert_eq!(s.manager.get(task.id).unwrap().state, failed.state);
            assert_eq!(server.requests().len(), 1);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn downloads_beyond_the_limit_wait_their_turn() {
        let server = TestServer::start(
            body(1_500_000),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let s = setup(2);

        let ids: Vec<u64> =
            ["a.mp4", "b.mp4", "c.mp4"].iter().map(|n| s.manager.add(new_download(&s, &server, n)).id).collect();
        let states: Vec<State> = ids.iter().map(|id| s.manager.get(*id).unwrap().state).collect();
        assert_eq!(states, [State::Downloading, State::Downloading, State::Queued]);

        for id in ids {
            wait_for(&s.manager, id, |st| *st == State::Completed).await;
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn two_downloads_of_one_name_get_two_files() {
        let server = TestServer::start(body(1_000), Behaviour::default());
        let s = setup(AT_ONCE);

        let first = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        let second = s.manager.add(new_download(&s, &server, "Clip.mp4"));

        assert_eq!(second.path.file_name().unwrap(), "Clip (2).mp4");
        wait_for(&s.manager, first.id, |st| *st == State::Completed).await;
        wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        assert!(first.path.exists() && second.path.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_download_running_when_the_app_closed_comes_back_paused() {
        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("downloads.json");
        let task = Task {
            id: 7,
            title: "Clip".into(),
            page_url: "https://youtu.be/x".into(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            path: folder.path().join("Clip (720p).mp4"),
            source: Source {
                url: "https://cdn.example/x".into(),
                headers: Default::default(),
                expected_size: None,
                ..Source::default()
            },
            thumbnail: None,
            group: None,
            state: State::Downloading,
            done: 10,
            total: Some(100),
            added: 1,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        };
        std::fs::write(&store, serde_json::to_vec(&vec![task.clone()]).unwrap()).unwrap();

        let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));

        assert_eq!(manager.list(), vec![Task { state: State::Paused, ..task }]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn removing_a_finished_download_keeps_its_file() {
        let server = TestServer::start(body(1_000), Behaviour::default());
        let s = setup(AT_ONCE);
        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        s.manager.remove(task.id);

        assert!(s.manager.list().is_empty());
        assert!(done.path.exists());
    }

    /// The person's own video, somewhere outside Downloads.
    fn own_video(s: &Setup, name: &str) -> PathBuf {
        let folder = s.folder.path().join("Videos").join("Meetings");
        std::fs::create_dir_all(&folder).unwrap();
        let path = folder.join(name);
        std::fs::write(&path, body(12_345)).unwrap();
        path
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn the_persons_own_video_is_listed_finished_where_it_is() {
        let s = setup(AT_ONCE);
        let path = own_video(&s, "Team meeting.mp4");
        let before = std::fs::metadata(&path).unwrap().modified().unwrap();

        let (task, added) = s.manager.add_own(&path, "Team meeting".into(), Kind::Video);

        assert!(added);
        assert_eq!(task.state, State::Completed);
        assert_eq!(task.path, path, "the file where it is, not a copy");
        assert_eq!((task.done, task.total), (12_345, Some(12_345)));
        assert!(task.is_own());
        assert!(task.ended.is_some());
        assert_eq!(s.manager.get(task.id), Some(task.clone()));
        // Nothing was written into its folder, and the file is as it was.
        assert_eq!(std::fs::read_dir(path.parent().unwrap()).unwrap().count(), 1);
        assert_eq!(std::fs::read(&path).unwrap(), body(12_345));
        assert_eq!(std::fs::metadata(&path).unwrap().modified().unwrap(), before);
        assert!(!s.folder.path().join("Downloads").exists());
        // The window is told, as of any download that changed.
        assert!(s.events.lock().unwrap().iter().any(|e| matches!(e, Event::Changed(t) if t.id == task.id)));

        let view = serde_json::to_value(TaskView::from(&task)).unwrap();
        assert_eq!(view["own"], true);
        assert_eq!(view["site"], "pc");
        assert_eq!(view["state"], "completed");
        assert_eq!(view["fileName"], "Team meeting.mp4");
        // A download is not the person's own.
        let download = Task { source: Source { url: "https://example.com/a.mp4".into(), ..Source::default() }, ..task };
        assert_eq!(serde_json::to_value(TaskView::from(&download)).unwrap()["own"], false);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_file_already_listed_is_not_listed_twice() {
        let s = setup(AT_ONCE);
        let path = own_video(&s, "Interview.mkv");
        let (first, _) = s.manager.add_own(&path, "Interview".into(), Kind::Video);
        let roundabout = path.parent().unwrap().join("..").join("Meetings").join("Interview.mkv");

        let (again, added) = s.manager.add_own(&roundabout, "Interview".into(), Kind::Video);

        assert!(!added);
        assert_eq!(again, first);
        assert_eq!(s.manager.list().len(), 1);

        // Nor is a file Chaya downloaded, dropped on it again.
        let server = TestServer::start(body(1_000), Behaviour::default());
        let task = s.manager.add(new_download(&s, &server, "Clip.m4a"));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        let (known, added) = s.manager.add_own(&done.path, "Clip".into(), Kind::Audio);
        assert!(!added);
        assert_eq!(known.id, done.id);
        assert!(!known.is_own());
        assert_eq!(s.manager.list().len(), 2);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn the_persons_own_video_is_kept_on_the_list_across_a_restart_and_removing_it_keeps_the_file() {
        let s = setup(AT_ONCE);
        let path = own_video(&s, "Lecture.mov");
        let (task, _) = s.manager.add_own(&path, "Lecture".into(), Kind::Video);
        let store = s.folder.path().join("data").join("downloads.json");

        let again = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
        assert_eq!(again.list(), vec![task.clone()]);
        assert!(again.get(task.id).unwrap().is_own());
        // Kept as a download is, with nothing an older Chaya would not read: its source is the file itself.
        let kept: serde_json::Value = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(kept[0]["state"], "completed");
        assert!(kept[0]["source"]["url"].as_str().unwrap().starts_with("file:///"), "{}", kept[0]["source"]);
        assert!(kept[0].get("own").is_none());

        // Neither taking it off the list nor cancelling it touches the file.
        again.remove(task.id);
        assert!(again.list().is_empty());
        assert_eq!(std::fs::read(&path).unwrap(), body(12_345));
        let (task, _) = again.add_own(&path, "Lecture".into(), Kind::Video);
        again.cancel(task.id);
        assert_eq!(std::fs::read(&path).unwrap(), body(12_345));
        // Nor do pause, resume and retry, which have nothing to do for a finished file.
        let (task, _) = again.add_own(&path, "Lecture".into(), Kind::Video);
        again.pause(task.id);
        again.resume(task.id);
        again.retry(task.id);
        assert_eq!(again.get(task.id).unwrap().state, State::Completed);
        assert_eq!(std::fs::read(&path).unwrap(), body(12_345));
    }

    #[cfg(windows)]
    #[test]
    fn a_found_file_is_marked_as_from_the_internet() {
        let folder = tempfile::tempdir().unwrap();
        let file = folder.path().join("setup.exe");
        std::fs::write(&file, b"MZ").unwrap();
        mark_from_the_web(&file);
        let mark = std::fs::read_to_string(format!("{}:Zone.Identifier", file.display())).unwrap();
        assert!(mark.contains("ZoneId=3"), "{mark}");
        assert_eq!(std::fs::read(&file).unwrap(), b"MZ");
    }

    #[test]
    fn the_window_sees_the_file_its_state_and_why_it_failed() {
        let task = Task {
            id: 3,
            title: "Me at the zoo".into(),
            page_url: "p".into(),
            lookup_from: Some(LookupFrom::Link { sign_in: false }),
            choice: "Audio only".into(),
            kind: Kind::Audio,
            path: PathBuf::from("Downloads").join("Me at the zoo.m4a"),
            source: Source { url: "u".into(), headers: Default::default(), expected_size: None, ..Source::default() },
            thumbnail: None,
            group: None,
            state: State::Failed(DownloadError::Http(403)),
            done: 10,
            total: Some(100),
            added: 0,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        };
        let view = serde_json::to_value(TaskView::from(&task)).unwrap();
        assert_eq!(view["fileName"], "Me at the zoo.m4a");
        assert_eq!(view["folder"], "Downloads");
        assert_eq!(view["state"], "failed");
        assert_eq!(view["error"], "The site refused the download. Its address may have expired.");
        assert_eq!(view["retryable"], true);
        assert_eq!(view["kind"], "audio");
    }

    fn joiner() -> Option<Joiner> {
        let ffmpeg = std::env::var_os("CHAYA_FFMPEG").map(PathBuf::from).unwrap_or_else(|| "ffmpeg".into());
        let works =
            crate::program::program_blocking(&ffmpeg).arg("-version").output().is_ok_and(|o| o.status.success());
        if !works {
            eprintln!("No ffmpeg here; skipping the joined download test.");
        }
        works.then_some(Joiner { ffmpeg })
    }

    const PICTURE: &[u8] = include_bytes!("../../tests/fixtures/picture.mp4");
    const SOUND: &[u8] = include_bytes!("../../tests/fixtures/sound.m4a");

    fn joined_download(s: &Setup, picture: &TestServer, sound: &TestServer) -> NewDownload {
        NewDownload {
            choice: "240p".into(),
            kind: Kind::Video,
            file_name: "Me at the zoo (240p).mp4".into(),
            source: Source {
                url: picture.url("/133"),
                headers: Default::default(),
                expected_size: Some(PICTURE.len() as u64),
                ..Source::default()
            },
            sound: Some(Source {
                url: sound.url("/140"),
                headers: Default::default(),
                expected_size: Some(SOUND.len() as u64),
                ..Source::default()
            }),
            ..new_download(s, picture, "unused.mp4")
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_quality_whose_picture_and_sound_come_apart_is_saved_as_one_mp4() {
        let Some(joiner) = joiner() else { return };
        let (picture, sound) = (
            TestServer::start(PICTURE.to_vec(), Behaviour::default()),
            TestServer::start(SOUND.to_vec(), Behaviour::default()),
        );
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        let task = s.manager.add(joined_download(&s, &picture, &sound));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        let file = std::fs::read(&done.path).unwrap();
        assert_eq!(&file[4..8], b"ftyp");
        assert!(file.len() > PICTURE.len(), "picture and sound are both in it");
        assert!(done.leftovers().iter().all(|f| !f.exists()), "the halves are gone");
        assert_eq!(done.step, None);
        assert_eq!(done.total, Some(file.len() as u64), "the joined file's size, not the halves'");
        let steps: Vec<Step> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) => t.step,
                _ => None,
            })
            .collect();
        assert!(
            steps.contains(&Step::Picture) && steps.contains(&Step::Sound) && steps.contains(&Step::Joining),
            "{steps:?}"
        );
    }

    /// Seeds a paused task at `new.folder.join(&new.file_name)` so tests of resuming from existing
    /// sidecars (e.g. `.picture` or `.sound.part` from before a restart) exercise `resume` rather
    /// than `add` (which intentionally picks a fresh name when sidecars already exist on disk).
    fn seed_paused(manager: &Manager, new: NewDownload) -> Task {
        let task = Task {
            id: manager.next_id(),
            title: new.title,
            page_url: new.page_url,
            lookup_from: new.lookup_from,
            choice: new.choice,
            kind: new.kind,
            path: new.folder.join(&new.file_name),
            source: new.source,
            thumbnail: new.thumbnail,
            group: new.group,
            state: State::Paused,
            done: 0,
            total: None,
            added: now(),
            ended: None,
            sound: new.sound,
            step: None,
            account: None,
            archive: None,
            subtitles: new.subtitles,
            deferred: None,
        };
        lock(&manager.inner.tasks).push(task.clone());
        manager.save();
        task
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_joined_download_carries_on_from_the_halves_already_whole() {
        let Some(joiner) = joiner() else { return };
        let (picture, sound) = (
            TestServer::start(PICTURE.to_vec(), Behaviour::default()),
            TestServer::start(SOUND.to_vec(), Behaviour::default()),
        );
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));
        // The picture arrived before the app closed.
        let folder = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&folder).unwrap();
        std::fs::write(folder.join("Me at the zoo (240p).mp4.picture"), PICTURE).unwrap();

        let task = seed_paused(&s.manager, joined_download(&s, &picture, &sound));
        s.manager.resume(task.id);
        wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert!(picture.requests().is_empty(), "the whole picture is not fetched again");
        assert_eq!(sound.requests().len(), 1);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_gives_a_joined_download_a_fresh_address_for_its_sound_too() {
        let Some(joiner) = joiner() else { return };
        let picture = TestServer::start(PICTURE.to_vec(), Behaviour::default());
        let expired = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
        let fresh = TestServer::start(SOUND.to_vec(), Behaviour::default());
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        let mut new = joined_download(&s, &picture, &expired);
        new.source.format_id = Some("133".into());
        new.source.exact_size = Some(PICTURE.len() as u64);
        new.source.version = Some("123".into());
        let sound_part = new.folder.join("Me at the zoo (240p).mp4.sound.part");
        std::fs::create_dir_all(&new.folder).unwrap();
        std::fs::write(&sound_part, vec![0; 1_000]).unwrap();
        let task = seed_paused(&s.manager, new.clone());
        s.manager.resume(task.id);
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        assert_eq!(failed.state, State::Failed(DownloadError::Http(403)));

        let sound = Source { url: fresh.url("/140"), ..new.sound.clone().unwrap() };
        fresh_on_retry(&s, Fresh { source: new.source.clone(), sound: Some(sound), subtitles: None });
        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(done.sound.unwrap().url, fresh.url("/140"));
        let requests = picture.requests();
        assert_eq!(requests.len(), 2, "the first fetch and the spot check");
        assert!(requests[1].contains("range: bytes="), "the whole picture is not fetched again");
        assert!(expired.requests()[0].contains("range: bytes=1000-"));
        assert!(!fresh.requests()[0].contains("range:"), "the sound starts again on its own");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn fresh_addresses_of_another_shape_are_not_used() {
        let server = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
        let s = setup(AT_ONCE);
        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;

        let other = Source { url: "http://127.0.0.1:9/other".into(), ..task.source.clone() };
        fresh_on_retry(&s, Fresh { source: other.clone(), sound: Some(other), subtitles: None });
        s.manager.retry(task.id);
        let again = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;

        assert_eq!((again.source, again.sound), (task.source, None));
    }

    const STREAM: &[u8] = include_bytes!("../../tests/fixtures/stream.ts");

    /// The stream fixture served as an HLS playlist of four pieces, as "/index.m3u8", cut on MPEG-TS's 188-byte
    /// packets as a packager cuts it.
    fn stream_server() -> TestServer {
        let packets = STREAM.len() / 188;
        let mut playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n".to_string();
        let mut files = Vec::new();
        for i in 0..4 {
            let (start, end) = (packets * i / 4 * 188, packets * (i + 1) / 4 * 188);
            playlist.push_str(&format!("#EXTINF:0.25,\nseg-{i}.ts\n"));
            files.push((format!("/seg-{i}.ts"), STREAM[start..end].to_vec()));
        }
        playlist.push_str("#EXT-X-ENDLIST\n");
        files.push(("/index.m3u8".to_string(), playlist.into_bytes()));
        TestServer::with_files(files, Behaviour::default())
    }

    fn stream_download(s: &Setup, server: &TestServer) -> NewDownload {
        NewDownload {
            choice: "720p".into(),
            kind: Kind::Video,
            file_name: "Clip (720p).mp4".into(),
            source: Source {
                url: server.url("/index.m3u8"),
                headers: Default::default(),
                expected_size: None,
                stream: true,
                ..Source::default()
            },
            ..new_download(s, server, "unused.mp4")
        }
    }

    fn steps_seen(s: &Setup) -> Vec<Step> {
        s.events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) => t.step,
                _ => None,
            })
            .collect()
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_stream_is_saved_as_one_mp4() {
        let Some(joiner) = joiner() else { return };
        let server = stream_server();
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        let task = s.manager.add(stream_download(&s, &server));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        let file = std::fs::read(&done.path).unwrap();
        assert_eq!(&file[4..8], b"ftyp");
        let has = |name: &[u8]| file.windows(4).any(|w| w == name);
        assert!(has(b"avcC") && has(b"mp4a"), "the stream's picture and sound are both in it");
        assert!(done.leftovers().iter().all(|f| !f.exists()), "the stream's pieces are gone");
        assert_eq!(steps_seen(&s), [Step::Saving]);
        assert_eq!(server.requests().len(), 5, "the playlist and four pieces");
        assert_eq!((done.done, done.total), (file.len() as u64, Some(file.len() as u64)), "the MP4's size");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_picture_only_stream_is_joined_to_its_sound() {
        let Some(joiner) = joiner() else { return };
        let (picture, sound) = (stream_server(), TestServer::start(SOUND.to_vec(), Behaviour::default()));
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        let new = NewDownload {
            sound: Some(Source {
                url: sound.url("/audio.m4a"),
                headers: Default::default(),
                expected_size: None,
                ..Source::default()
            }),
            ..stream_download(&s, &picture)
        };
        let task = s.manager.add(new);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        let file = std::fs::read(&done.path).unwrap();
        assert_eq!(&file[4..8], b"ftyp");
        assert!(done.leftovers().iter().all(|f| !f.exists()));
        assert_eq!(steps_seen(&s), [Step::Picture, Step::Sound, Step::Joining]);
    }

    const FRAGMENTED: &[u8] = include_bytes!("../../tests/fixtures/picture-fragmented.mp4");

    #[tokio::test(flavor = "multi_thread")]
    async fn a_dash_picture_from_its_listed_pieces_is_joined_to_its_sound() {
        let Some(joiner) = joiner() else { return };
        // As a DASH representation comes: its initialization section (ftyp and moov), then pieces of fragmented
        // MP4, here the rest of the file in two.
        let cuts = [0, 805, 805 + (FRAGMENTED.len() - 805) / 2, FRAGMENTED.len()];
        let files: Vec<(String, Vec<u8>)> =
            (0..3).map(|i| (format!("/v/{i}.m4s"), FRAGMENTED[cuts[i]..cuts[i + 1]].to_vec())).collect();
        let picture = TestServer::with_files(files, Behaviour::default());
        let sound = TestServer::start(SOUND.to_vec(), Behaviour::default());
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        let new = NewDownload {
            source: Source {
                url: "https://cdn.example/manifest.mpd".into(),
                stream: true,
                fragments: (0..3).map(|i| picture.url(&format!("/v/{i}.m4s"))).collect(),
                ..Source::default()
            },
            sound: Some(Source { url: sound.url("/audio.m4a"), ..Source::default() }),
            ..stream_download(&s, &picture)
        };
        let task = s.manager.add(new);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        let file = std::fs::read(&done.path).unwrap();
        let has = |name: &[u8]| file.windows(4).any(|w| w == name);
        assert!(has(b"ftyp") && has(b"avcC") && has(b"mp4a"));
        assert!(!has(b"moof"), "one plain MP4, not fragments");
        assert_eq!(picture.requests().len(), 3, "the listed pieces, and no manifest");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_streams_own_size_counts_over_the_sites_estimate() {
        let Some(joiner) = joiner() else { return };
        let (picture, sound) = (stream_server(), TestServer::start(SOUND.to_vec(), Behaviour::default()));
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        // yt-dlp's estimate of the stream is far below what it is.
        let mut new = stream_download(&s, &picture);
        new.source.expected_size = Some(1_000);
        new.sound = Some(Source {
            url: sound.url("/audio.m4a"),
            headers: Default::default(),
            expected_size: Some(SOUND.len() as u64),
            ..Source::default()
        });
        let task = s.manager.add(new);
        wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        let seen: Vec<(u64, Option<u64>)> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) if t.step == Some(Step::Sound) => Some((t.done, t.total)),
                _ => None,
            })
            .collect();
        assert_eq!(seen, [(STREAM.len() as u64, Some((STREAM.len() + SOUND.len()) as u64))]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_sound_of_unknown_size_still_leaves_a_total_to_show() {
        let Some(joiner) = joiner() else { return };
        let (picture, sound) = (stream_server(), TestServer::start(SOUND.to_vec(), Behaviour::default()));
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(joiner));

        let new = NewDownload {
            sound: Some(Source {
                url: sound.url("/audio.m4a"),
                headers: Default::default(),
                expected_size: None,
                ..Source::default()
            }),
            ..stream_download(&s, &picture)
        };
        let task = s.manager.add(new);
        wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        let at_sound: Vec<Option<u64>> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) if t.step == Some(Step::Sound) => Some(t.total),
                _ => None,
            })
            .collect();
        assert_eq!(at_sound, [Some(STREAM.len() as u64)], "the picture's size, until the sound's is known");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn without_ffmpeg_a_stream_says_it_cannot_be_saved() {
        let server = stream_server();
        let s = setup(AT_ONCE);

        let task = s.manager.add(stream_download(&s, &server));
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;

        assert_eq!(failed.state, State::Failed(DownloadError::CouldNotConvert));
        assert!(server.requests().is_empty(), "nothing is fetched that could not be saved");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn without_ffmpeg_a_joined_download_says_it_cannot_join() {
        let (picture, sound) = (
            TestServer::start(PICTURE.to_vec(), Behaviour::default()),
            TestServer::start(SOUND.to_vec(), Behaviour::default()),
        );
        let s = setup(AT_ONCE);

        let task = s.manager.add(joined_download(&s, &picture, &sound));
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;

        assert_eq!(failed.state, State::Failed(DownloadError::CouldNotJoin));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_a_joined_download_deletes_its_halves() {
        let server = TestServer::start(
            body(3_000_000),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(Joiner { ffmpeg: "ffmpeg".into() }));
        let folder = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&folder).unwrap();
        std::fs::write(folder.join("Me at the zoo (240p).mp4.picture"), PICTURE).unwrap();

        let task = seed_paused(&s.manager, joined_download(&s, &server, &server));
        s.manager.resume(task.id);
        wait_for(&s.manager, task.id, |_| s.manager.get(task.id).is_some_and(|t| t.step == Some(Step::Sound))).await;
        s.manager.cancel(task.id);
        tokio::time::sleep(Duration::from_millis(300)).await;

        assert!(task.leftovers().iter().all(|f| !f.exists()), "{:?}", task.leftovers());
    }

    #[test]
    fn the_saved_video_the_windows_tour_puts_in_place_is_read_as_one() {
        // desktop/app/tour/tour.py writes this into downloads.json before Chaya starts, its path and times filled in.
        let task: Task = serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
        assert_eq!((task.kind, task.state), (Kind::Video, State::Completed));
        assert_eq!(task.subtitles, None);
    }

    #[tokio::test]
    async fn a_download_saved_before_track_identity_was_kept_still_loads() {
        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("downloads.json");
        std::fs::write(
            &store,
            r#"[{
            "id": 7, "title": "Clip", "page_url": "https://youtu.be/jNQXAC9IVRw", "choice": "720p",
            "kind": "video", "path": "Clip.mp4", "source": {"url": "https://cdn.example/picture", "expected_size": 55},
            "sound": {"url": "https://cdn.example/sound"}, "state": "paused", "done": 10, "added": 1
        }]"#,
        )
        .unwrap();

        let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
        let task = manager.get(7).unwrap();

        assert_eq!(task.state, State::Paused);
        assert_eq!(task.lookup_from, None);
        assert_eq!(task.lookup_from(), Some(LookupFrom::Link { sign_in: false }));
        assert_eq!(task.source.expected_size, Some(55));
        for source in [&task.source, task.sound.as_ref().unwrap()] {
            assert_eq!((&source.format_id, source.exact_size, &source.version), (&None, None, &None));
            assert!(!source.restarted_after_lookup);
        }
    }

    #[test]
    fn a_task_from_another_site_can_still_be_refreshed_from_its_page_link() {
        let task = Task {
            id: 1,
            title: "Clip".into(),
            page_url: "https://vimeo.com/123456789".into(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            path: "C:/Downloads/Clip.mp4".into(),
            source: Source { url: "https://cdn.example/clip.mp4".into(), ..Source::default() },
            thumbnail: None,
            group: None,
            state: State::Paused,
            done: 0,
            total: None,
            added: 1,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        };

        assert_eq!(task.lookup_from(), Some(LookupFrom::Link { sign_in: false }));
    }

    #[test]
    fn a_task_is_stored_with_its_state_alongside() {
        let json = serde_json::to_value(Task {
            id: 1,
            title: "T".into(),
            page_url: "p".into(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            path: "C:/Downloads/T (720p).mp4".into(),
            source: Source { url: "u".into(), headers: Default::default(), expected_size: None, ..Source::default() },
            thumbnail: None,
            group: None,
            state: State::Failed(DownloadError::Http(403)),
            done: 0,
            total: None,
            added: 0,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        })
        .unwrap();
        assert_eq!(json["state"], "failed");
        assert_eq!(json["error"], serde_json::json!({"kind": "http", "status": 403}));
    }

    // ── ZIPs of an account's posts ──────────────────────────────────────────────────────────

    use crate::download::archive::{self as zip_archive, Account, ListRequest, Listed};
    use crate::links::Platform;
    use std::io::Read;

    fn new_archive(s: &Setup) -> NewArchive {
        NewArchive {
            account: Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false },
            title: "@someone · Instagram posts".into(),
            page_url: "https://www.instagram.com/someone/".into(),
            file_name: "someone (Instagram).zip".into(),
            folder: s.folder.path().join("Downloads"),
        }
    }

    #[tokio::test]
    async fn archive_with_dotted_reserved_handle_gets_a_windows_safe_zip_name() {
        let s = setup(AT_ONCE);
        let from_helper = s.manager.add_archive(NewArchive {
            account: Account { platform: Platform::Instagram, username: "nul.art".into(), sign_in: false },
            title: "@nul.art · Instagram posts".into(),
            page_url: "https://www.instagram.com/nul.art/".into(),
            file_name: names::archive_file_name("nul.art", Platform::Instagram.display_name()),
            folder: s.folder.path().join("Downloads"),
        });
        assert_eq!(from_helper.path, s.folder.path().join("Downloads").join("nul_.art (Instagram).zip"));

        let from_raw = s.manager.add_archive(NewArchive {
            account: Account { platform: Platform::Instagram, username: "nul.art".into(), sign_in: false },
            title: "@nul.art · Instagram posts".into(),
            page_url: "https://www.instagram.com/nul.art/".into(),
            file_name: "nul.art (Instagram).zip".into(),
            folder: s.folder.path().join("Downloads"),
        });
        assert_eq!(from_raw.path, s.folder.path().join("Downloads").join("nul_.art (Instagram) (2).zip"));

        let from_empty = s.manager.add_archive(NewArchive {
            account: Account { platform: Platform::Instagram, username: "nul.art".into(), sign_in: false },
            title: "@nul.art · Instagram posts".into(),
            page_url: "https://www.instagram.com/nul.art/".into(),
            file_name: String::new(),
            folder: s.folder.path().join("Downloads"),
        });
        assert_eq!(from_empty.path, s.folder.path().join("Downloads").join("nul_.art (Instagram) (3).zip"));
    }

    /// A lister that writes `entries` (name, path on `server`) as the engine would, and counts its calls.
    fn listing(server: &TestServer, entries: &[(&str, &str)], calls: Arc<Mutex<Vec<Account>>>) -> Lister {
        let lines: Vec<String> = entries
            .iter()
            .map(|(name, path)| serde_json::json!({"name": name, "url": server.url(path), "http_headers": {"Referer": "https://www.instagram.com/"}}).to_string())
            .collect();
        Arc::new(move |request: &ListRequest| {
            calls.lock().unwrap().push(request.account.clone());
            std::fs::write(&request.list, lines.join("\n")).unwrap();
            Ok(Listed::Whole)
        })
    }

    fn zip_names(path: &Path) -> Vec<String> {
        let mut zip = zip::ZipArchive::new(std::fs::File::open(path).unwrap()).unwrap();
        (0..zip.len()).map(|i| zip.by_index(i).unwrap().name().unwrap().to_string()).collect()
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn an_accounts_posts_are_saved_as_one_zip_and_a_file_the_site_no_longer_has_is_named() {
        let server = TestServer::with_files(
            vec![("/a.jpg".into(), b"picture".to_vec()), ("/b.mp4".into(), body(300_000))],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let calls = Arc::new(Mutex::new(Vec::new()));
        s.manager.set_lister(Some(listing(
            &server,
            &[
                ("2024-05-01 Cabc 1.jpg", "/a.jpg"),
                ("2024-05-01 Cabc 2.mp4", "/b.mp4"),
                ("2024-04-01 Cgone 1.jpg", "/gone.jpg"),
            ],
            calls.clone(),
        )));

        let task = s.manager.add_archive(new_archive(&s));
        assert_eq!(task.kind, Kind::Archive);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(done.path, s.folder.path().join("Downloads").join("someone (Instagram).zip"));
        assert_eq!(
            zip_names(&done.path),
            ["2024-05-01 Cabc 1.jpg", "2024-05-01 Cabc 2.mp4", zip_archive::NOT_SAVED_NOTE]
        );
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut video = Vec::new();
        zip.by_name("2024-05-01 Cabc 2.mp4").unwrap().read_to_end(&mut video).unwrap();
        assert_eq!(video, body(300_000));
        assert!(!zip_archive::folder_of(&done.path).exists(), "its folder is gone once packed");
        assert_eq!(calls.lock().unwrap().len(), 1);
        assert!(!calls.lock().unwrap()[0].sign_in, "listed as a visitor, as asked");
        // The list's headers went with each file, and nothing of the browser's.
        assert!(server
            .requests()
            .iter()
            .all(|r| r.contains("referer: https://www.instagram.com/") && !r.contains("cookie")));
        // The window saw it list, then save file by file.
        let seen: Vec<ArchiveProgress> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) => t.archive,
                _ => None,
            })
            .collect();
        assert!(seen.first().is_some_and(|p| p.listing), "{seen:?}");
        assert!(seen.iter().any(|p| !p.listing && p.found == 3 && p.saved == 3), "{seen:?}");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_while_an_account_is_listed_stops_the_listing_and_resuming_lists_it_again() {
        let server = TestServer::with_files(vec![("/a.jpg".into(), b"picture".to_vec())], Behaviour::default());
        let s = setup(AT_ONCE);
        let calls = Arc::new(Mutex::new(0));
        let (counted, url) = (calls.clone(), server.url("/a.jpg"));
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let call = {
                let mut calls = counted.lock().unwrap();
                *calls += 1;
                *calls
            };
            if call == 1 {
                // A long account: one file found, then the listing waits on the site until asked to stop.
                std::fs::write(zip_archive::partial_of(&request.list), "{}\n").unwrap();
                while !request.stop.exists() {
                    std::thread::sleep(Duration::from_millis(20));
                }
                return Ok(Listed::Stopped);
            }
            std::fs::write(&request.list, serde_json::json!({"name": "a.jpg", "url": url}).to_string()).unwrap();
            Ok(Listed::Whole)
        })));

        let task = s.manager.add_archive(new_archive(&s));
        for _ in 0..200 {
            if s.manager.get(task.id).and_then(|t| t.archive).is_some_and(|p| p.found == 1) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        assert_eq!(s.manager.get(task.id).unwrap().archive.map(|p| (p.found, p.listing)), Some((1, true)));
        s.manager.pause(task.id);
        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        for _ in 0..200 {
            if !lock(&s.manager.inner.running).contains_key(&task.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        assert!(!lock(&s.manager.inner.running).contains_key(&task.id), "the listing stopped when asked");

        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(*calls.lock().unwrap(), 2);
        assert_eq!(zip_names(&done.path), ["a.jpg"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn an_account_that_cannot_be_listed_fails_with_why() {
        let s = setup(AT_ONCE);
        s.manager.set_lister(Some(Arc::new(|_: &ListRequest| Err(DownloadError::PrivateAccount))));
        let task = s.manager.add_archive(new_archive(&s));
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        assert_eq!(failed.state, State::Failed(DownloadError::PrivateAccount));
        assert!(!TaskView::from(&failed).retryable);

        // Nothing posted that can be saved.
        s.manager.set_lister(Some(Arc::new(|request: &ListRequest| {
            std::fs::write(&request.list, "").unwrap();
            Ok(Listed::Whole)
        })));
        let empty = s.manager.add_archive(new_archive(&s));
        let failed = wait_for(&s.manager, empty.id, |st| matches!(st, State::Failed(_))).await;
        assert_eq!(failed.state, State::Failed(DownloadError::NothingToSave));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_archive_deletes_its_folder() {
        let server = TestServer::with_files(
            vec![("/slow.mp4".into(), body(2_000_000))],
            Behaviour { chunk_delay: Duration::from_millis(20), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        s.manager.set_lister(Some(listing(&server, &[("slow.mp4", "/slow.mp4")], Arc::new(Mutex::new(Vec::new())))));
        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        for _ in 0..200 {
            if folder.join("slow.mp4.part").exists() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        assert!(folder.join("slow.mp4.part").exists());
        s.manager.cancel(task.id);
        for _ in 0..200 {
            if !folder.exists() && !lock(&s.manager.inner.running).contains_key(&task.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        assert!(!folder.exists(), "what arrived is deleted");
        assert!(s.manager.get(task.id).is_none());
    }

    #[test]
    fn an_archive_is_stored_with_its_account_and_never_its_progress() {
        let task = Task {
            id: 7,
            title: "@someone · Instagram posts".into(),
            page_url: "https://www.instagram.com/someone/".into(),
            lookup_from: None,
            choice: "All posts".into(),
            kind: Kind::Archive,
            path: PathBuf::from("/d/someone (Instagram).zip"),
            source: Source::default(),
            thumbnail: None,
            group: None,
            state: State::Paused,
            done: 0,
            total: None,
            added: 1,
            ended: None,
            sound: None,
            step: None,
            account: Some(Account { platform: Platform::X, username: "someone".into(), sign_in: true }),
            archive: Some(ArchiveProgress { found: 3, saved: 1, listing: false }),
            subtitles: None,
            deferred: None,
        };
        let json = serde_json::to_value(&task).unwrap();
        assert_eq!(json["kind"], "archive");
        assert_eq!(json["account"], serde_json::json!({"platform": "x", "username": "someone", "sign_in": true}));
        assert!(json.get("archive").is_none());
        let back: Task = serde_json::from_value(json).unwrap();
        assert_eq!(back.account, task.account);
        assert_eq!(back.archive, None);
    }

    fn seed_tasks(folder: &Path, count: usize) -> Vec<Task> {
        (1..=count as u64)
            .map(|id| Task {
                id,
                title: format!("Sample video title number {id} with realistic metadata"),
                page_url: format!("https://www.youtube.com/watch?v=video_{id:05}"),
                lookup_from: Some(LookupFrom::Link { sign_in: false }),
                choice: "1080p".into(),
                kind: Kind::Video,
                path: folder.join(format!("Sample video {id}.mp4")),
                source: Source {
                    url: format!("https://cdn.example.invalid/media/{id}.mp4?token=abcdef1234567890"),
                    headers: [("User-Agent".into(), "Mozilla/5.0".into())].into(),
                    expected_size: Some(50_000_000),
                    ..Source::default()
                },
                thumbnail: Some(format!("https://cdn.example.invalid/thumbs/{id}.jpg")),
                group: None,
                state: State::Completed,
                done: 50_000_000,
                total: Some(50_000_000),
                added: 1_700_000_000 + id,
                ended: Some(1_700_000_100 + id),
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            })
            .collect()
    }

    fn percentile_ms(samples: &mut [Duration], pct: f64) -> f64 {
        samples.sort_unstable();
        let idx = (((samples.len() as f64) * pct).ceil() as usize).saturating_sub(1).min(samples.len() - 1);
        samples[idx].as_secs_f64() * 1_000.0
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn set_archive_emits_events_without_rewriting_downloads_json() {
        use std::sync::atomic::Ordering;

        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        let mut seeded = seed_tasks(&folder.path().join("Downloads"), 500);
        seeded[0].kind = Kind::Archive;
        seeded[0].state = State::Downloading;
        std::fs::write(&store, serde_json::to_vec_pretty(&seeded).unwrap()).unwrap();

        let events = Arc::new(Mutex::new(Vec::new()));
        let seen = events.clone();
        let manager = Manager::open(
            store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(move |e| seen.lock().unwrap().push(e)),
        );

        let before_bytes = std::fs::read(&store).unwrap();
        let before_modified = std::fs::metadata(&store).unwrap().modified().unwrap();
        let before_saves = manager.inner.save_count.load(Ordering::Relaxed);

        for i in 0..50 {
            manager.set_archive(1, ArchiveProgress { found: 50, saved: i, listing: i == 0 });
        }

        assert_eq!(manager.inner.save_count.load(Ordering::Relaxed), before_saves, "no downloads.json writes");
        assert_eq!(std::fs::read(&store).unwrap(), before_bytes, "downloads.json content unchanged");
        assert_eq!(
            std::fs::metadata(&store).unwrap().modified().unwrap(),
            before_modified,
            "downloads.json mtime unchanged"
        );

        let archive_events: Vec<ArchiveProgress> = events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Changed(t) if t.id == 1 => t.archive,
                _ => None,
            })
            .collect();
        assert_eq!(archive_events.len(), 50);
        assert_eq!(archive_events[0], ArchiveProgress { found: 50, saved: 0, listing: true });
        assert_eq!(archive_events[49], ArchiveProgress { found: 50, saved: 49, listing: false });
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn refresh_that_cannot_save_never_shows_its_addresses_and_keeps_a_pause_made_meanwhile() {
        let s = setup(AT_ONCE);
        let original = Task {
            id: 1,
            title: "Clip".into(),
            page_url: "https://www.youtube.com/watch?v=jNQXAC9IVRw".into(),
            lookup_from: Some(LookupFrom::Link { sign_in: false }),
            choice: "720p".into(),
            kind: Kind::Video,
            path: s.folder.path().join("Downloads").join("Clip.mp4"),
            source: Source {
                url: "https://cdn.example/old-video".into(),
                format_id: Some("136".into()),
                ..Source::default()
            },
            thumbnail: None,
            group: None,
            state: State::Downloading,
            done: 4096,
            total: Some(8192),
            added: 1_700_000_001,
            ended: None,
            sound: Some(Source {
                url: "https://cdn.example/old-audio".into(),
                format_id: Some("140".into()),
                ..Source::default()
            }),
            step: Some(Step::Picture),
            account: None,
            archive: None,
            subtitles: Some(FromSite {
                language: "en".into(),
                url: "https://cdn.example/old.vtt".into(),
                headers: Default::default(),
            }),
            deferred: None,
        };
        lock(&s.manager.inner.tasks).push(original.clone());
        s.manager.save();

        let fresh_source = Source {
            url: "https://cdn.example/fresh-video".into(),
            format_id: Some("247".into()),
            ..Source::default()
        };
        let fresh_sound = Source {
            url: "https://cdn.example/fresh-audio".into(),
            format_id: Some("251".into()),
            ..Source::default()
        };
        let fresh_subtitles = FromSite {
            language: "en".into(),
            url: "https://cdn.example/fresh.vtt".into(),
            headers: Default::default(),
        };
        fresh_on_retry(
            &s,
            Fresh { source: fresh_source.clone(), sound: Some(fresh_sound), subtitles: Some(fresh_subtitles) },
        );

        // Force save_tasks to fail: a folder where it writes its temporary file can't be written over, on any
        // system and by any user (a read-only file still lets root write it).
        let store = s.folder.path().join("data").join("downloads.json");
        let saving_path = store.with_extension("json.saving");
        std::fs::create_dir_all(&saving_path).unwrap();

        // Hold save_lock on a helper thread so refresh, once it has its fresh addresses, waits to save them.
        let (locked_tx, locked_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let holder_manager = s.manager.clone();
        let lock_holder = std::thread::spawn(move || {
            let _guard = lock(&holder_manager.inner.save_lock);
            locked_tx.send(()).unwrap();
            release_rx.recv().unwrap();
        });
        locked_rx.recv().unwrap();

        let (_stop_tx, stop_rx) = watch::channel(false);
        let refresh_manager = s.manager.clone();
        let mut task_arg = original.clone();
        let refresh_handle = tokio::spawn(async move { refresh_manager.refresh(&mut task_arg, &stop_rx).await });
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert_eq!(s.manager.get(1).unwrap().source, original.source, "addresses not yet saved must not show");

        // The person pauses while refresh waits to save.
        let pause_manager = s.manager.clone();
        let pause_handle = std::thread::spawn(move || pause_manager.pause(1));
        for _ in 0..200 {
            if s.manager.get(1).is_some_and(|t| t.state == State::Paused) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert_eq!(s.manager.get(1).unwrap().state, State::Paused);

        release_tx.send(()).unwrap();
        lock_holder.join().unwrap();
        let result = refresh_handle.await.unwrap();
        pause_handle.join().unwrap();

        assert_eq!(result, Err(DownloadError::CantWrite));
        let after = s.manager.get(1).unwrap();
        assert_eq!(after.source, original.source);
        assert_eq!(after.sound, original.sound);
        assert_eq!(after.subtitles, original.subtitles);
        assert_eq!(after.done, original.done);
        assert_eq!(after.total, original.total);
        assert_eq!(after.step, original.step);
        assert_eq!(after.state, State::Paused, "concurrent pause transition must be preserved");
        assert!(
            !s.events
                .lock()
                .unwrap()
                .iter()
                .any(|e| matches!(e, Event::Changed(t) if t.source.url == fresh_source.url)),
            "failed refresh must not emit Event::Changed with the rolled-back address"
        );
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    #[ignore = "benchmark: run with cargo test -p chaya-core download::manager::tests -- --ignored --nocapture"]
    async fn contention_benchmark_list_progress_and_archive_writes() {
        use std::sync::atomic::{AtomicBool, Ordering};

        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        let seeded = seed_tasks(&folder.path().join("Downloads"), 500);
        std::fs::write(&store, serde_json::to_vec_pretty(&seeded).unwrap()).unwrap();

        let manager = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
        let stop = Arc::new(AtomicBool::new(false));

        let saver_manager = manager.clone();
        let saver_stop = stop.clone();
        let saver = tokio::task::spawn_blocking(move || {
            let mut count = 0usize;
            while !saver_stop.load(Ordering::Relaxed) && count < 30 {
                saver_manager.save();
                count += 1;
                std::thread::sleep(Duration::from_millis(1));
            }
            count
        });

        let list_manager = manager.clone();
        let list_stop = stop.clone();
        let lister = tokio::task::spawn_blocking(move || {
            let mut times = Vec::new();
            while !list_stop.load(Ordering::Relaxed) {
                let start = Instant::now();
                let items = list_manager.list();
                times.push(start.elapsed());
                assert_eq!(items.len(), 500);
                std::thread::sleep(Duration::from_micros(500));
            }
            times
        });

        let prog_manager = manager.clone();
        let prog_stop = stop.clone();
        let progresser = tokio::task::spawn_blocking(move || {
            let mut meter = Meter::new(1);
            let mut times = Vec::new();
            let mut done = 0u64;
            while !prog_stop.load(Ordering::Relaxed) {
                done += 1024;
                let start = Instant::now();
                prog_manager.progress(&mut meter, Progress { done, total: Some(50_000_000) });
                times.push(start.elapsed());
                std::thread::sleep(Duration::from_micros(500));
            }
            times
        });

        let saves_done = saver.await.unwrap();
        stop.store(true, Ordering::Relaxed);
        let mut list_times = lister.await.unwrap();
        let mut prog_times = progresser.await.unwrap();

        let list_p95_ms = percentile_ms(&mut list_times, 0.95);
        let prog_p95_ms = percentile_ms(&mut prog_times, 0.95);
        eprintln!(
            "BENCHMARK: saves={saves_done}, list_samples={}, list_p95={list_p95_ms:.3}ms, prog_samples={}, prog_p95={prog_p95_ms:.3}ms",
            list_times.len(),
            prog_times.len()
        );
        assert!(list_p95_ms < 5.0, "Manager::list p95 latency regressed: {list_p95_ms:.3}ms");
        assert!(prog_p95_ms < 5.0, "Manager::progress p95 latency regressed: {prog_p95_ms:.3}ms");
    }

    #[tokio::test]
    async fn archive_download_writes_store_only_on_state_transitions() {
        use std::sync::atomic::Ordering;

        // 100-file archive run write count: only Queued + Downloading + Completed (0 from set_archive).
        let files: Vec<(String, Vec<u8>)> = (0..100).map(|i| (format!("/f{i:03}.jpg"), vec![b'x'; 64])).collect();
        let entries_owned: Vec<(String, String)> =
            (0..100).map(|i| (format!("file_{i:03}.jpg"), format!("/f{i:03}.jpg"))).collect();
        let entries_ref: Vec<(&str, &str)> = entries_owned.iter().map(|(a, b)| (a.as_str(), b.as_str())).collect();
        let server = TestServer::with_files(files, Behaviour::default());
        let s = setup(AT_ONCE);
        let calls = Arc::new(Mutex::new(Vec::new()));
        s.manager.set_lister(Some(listing(&server, &entries_ref, calls)));
        let before_writes = s.manager.inner.save_count.load(Ordering::Relaxed);
        let task = s.manager.add_archive(new_archive(&s));
        let _done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        for _ in 0..200 {
            if s.events.lock().unwrap().iter().any(|e| matches!(e, Event::Changed(t) if t.state == State::Completed)) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        let archive_writes = s.manager.inner.save_count.load(Ordering::Relaxed) - before_writes;
        assert_eq!(archive_writes, 3, "archive listing and file progress must trigger zero downloads.json writes");
    }

    #[tokio::test]
    async fn storage_and_write_failures_stay_retryable_and_resume_from_partial_file() {
        let s = setup(AT_ONCE);
        let content = body(80_000);
        let server = TestServer::start(content.clone(), Behaviour::default());

        // 1. CantWrite: destination folder blocked by a file -> fails with CantWrite, TaskView.retryable is true,
        //    removing the blocker and retrying runs prepare_folder and completes.
        let blocked = s.folder.path().join("blocked");
        std::fs::write(&blocked, b"not a folder").unwrap();
        let mut req = new_download(&s, &server, "cant-write.mp4");
        req.folder = blocked.clone();
        let task = s.manager.add(req);
        let failed = wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::CantWrite)).await;
        let view = TaskView::from(&failed);
        assert!(view.retryable, "CantWrite must expose Try again");
        assert_eq!(
            view.error.as_deref(),
            Some("Chaya couldn't write the file to its folder. Check folder access and try again.")
        );

        std::fs::remove_file(&blocked).unwrap();
        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);

        // 2. StorageFull with an existing .part file: TaskView.retryable is true and retry resumes via Range.
        let mut storage_task = new_download(&s, &server, "storage-full.mp4");
        storage_task.folder = s.folder.path().join("storage");
        let saved_len = 25_000usize;
        let added = s.manager.add(storage_task);
        let _ = wait_for(&s.manager, added.id, |st| *st == State::Completed).await;
        // Re-seed as a StorageFull-failed task with a partial file on disk.
        let part_path = added.part_path();
        std::fs::remove_file(&added.path).unwrap();
        std::fs::write(&part_path, &content[..saved_len]).unwrap();
        {
            let mut tasks = lock(&s.manager.inner.tasks);
            let t = tasks.iter_mut().find(|t| t.id == added.id).unwrap();
            t.state = State::Failed(DownloadError::StorageFull);
            t.done = saved_len as u64;
            t.total = Some(content.len() as u64);
        }
        let failed_full = s.manager.get(added.id).unwrap();
        let view = TaskView::from(&failed_full);
        assert!(view.retryable, "StorageFull must expose Try again");
        assert_eq!(view.error.as_deref(), Some("There isn't enough space on the disk. Free up space and try again."));

        let before_reqs = server.requests().len();
        s.manager.retry(added.id);
        let resumed = wait_for(&s.manager, added.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&resumed.path).unwrap(), content);
        let new_reqs = &server.requests()[before_reqs..];
        assert!(
            new_reqs.iter().any(|r| r.contains(&format!("range: bytes={saved_len}-"))),
            "retry after StorageFull must resume from the existing .part file; got {new_reqs:?}"
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_a_queued_download_does_not_stop_a_concurrent_resume() {
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::OnceLock;

        let folder = tempfile::tempdir().unwrap();
        let slow_content = body(3_000_000);
        let slow_server = TestServer::start(
            slow_content,
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let target_content = body(200_000);
        let target_server = TestServer::start(
            target_content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );

        let manager_slot: Arc<OnceLock<Manager>> = Arc::new(OnceLock::new());
        let hook_manager = manager_slot.clone();
        let blocker_id_slot: Arc<OnceLock<u64>> = Arc::new(OnceLock::new());
        let hook_blocker = blocker_id_slot.clone();
        let target_id_slot: Arc<OnceLock<u64>> = Arc::new(OnceLock::new());
        let hook_target = target_id_slot.clone();
        let fired = Arc::new(AtomicBool::new(false));
        let hook_fired = fired.clone();

        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                let Event::Changed(task) = event else { return };
                let Some(&target_id) = hook_target.get() else { return };
                if task.id != target_id || task.state != State::Paused || hook_fired.swap(true, Ordering::SeqCst) {
                    return;
                }
                let manager = hook_manager.get().unwrap();
                let blocker_id = *hook_blocker.get().unwrap();
                manager.cancel(blocker_id);
                manager.resume(target_id);
                for _ in 0..400 {
                    if manager.get(target_id).is_some_and(|t| t.state == State::Downloading)
                        && lock(&manager.inner.running).contains_key(&target_id)
                    {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
            }),
            1,
        );
        manager_slot.set(manager.clone()).ok().unwrap();

        let make_req = |server: &TestServer, name: &str| NewDownload {
            title: name.into(),
            page_url: "https://example.com/watch".into(),
            lookup_from: None,
            choice: "Audio only".into(),
            kind: Kind::Audio,
            file_name: name.into(),
            folder: folder.path().join("Downloads"),
            source: Source { url: server.url("/file"), ..Source::default() },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: None,
        };

        let blocker = manager.add(make_req(&slow_server, "Blocker.mp4"));
        blocker_id_slot.set(blocker.id).unwrap();
        wait_for(&manager, blocker.id, |st| *st == State::Downloading).await;

        let target = manager.add(make_req(&target_server, "Queued.mp4"));
        assert_eq!(target.state, State::Queued);
        target_id_slot.set(target.id).unwrap();

        manager.pause(target.id);
        assert!(fired.load(Ordering::SeqCst), "Event::Changed(Paused) hook should have run");

        let done = wait_for(&manager, target.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), target_content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_a_downloading_task_does_not_stop_a_concurrent_resume_after_prior_worker_exits() {
        use std::io::{BufRead, BufReader, Write};
        use std::net::TcpListener;
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::{mpsc, OnceLock};

        let content = body(200_000);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (connected_tx, connected_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let release_tx = Arc::new(Mutex::new(Some(release_tx)));
        let server_body = content.clone();

        std::thread::spawn(move || {
            let mut request_num = 0usize;
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                request_num += 1;
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                        break;
                    }
                }
                if request_num == 1 {
                    let _ = connected_tx.send(());
                    let _ = release_rx.recv_timeout(Duration::from_secs(5));
                    let _ = stream.write_all(b"HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n");
                    let _ = stream.flush();
                } else {
                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\n\r\n",
                        server_body.len()
                    );
                    let _ = stream.write_all(header.as_bytes());
                    for chunk in server_body.chunks(16_384) {
                        if stream.write_all(chunk).is_err() {
                            break;
                        }
                        let _ = stream.flush();
                        std::thread::sleep(Duration::from_millis(5));
                    }
                    break;
                }
            }
        });

        let folder = tempfile::tempdir().unwrap();
        let manager_slot: Arc<OnceLock<Manager>> = Arc::new(OnceLock::new());
        let hook_manager = manager_slot.clone();
        let target_id_slot: Arc<OnceLock<u64>> = Arc::new(OnceLock::new());
        let hook_target = target_id_slot.clone();
        let hook_release = release_tx.clone();
        let fired = Arc::new(AtomicBool::new(false));
        let hook_fired = fired.clone();

        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                let Event::Changed(task) = event else { return };
                let Some(&target_id) = hook_target.get() else { return };
                if task.id != target_id || task.state != State::Paused || hook_fired.swap(true, Ordering::SeqCst) {
                    return;
                }
                if let Some(tx) = hook_release.lock().unwrap().take() {
                    let _ = tx.send(());
                }
                let manager = hook_manager.get().unwrap();
                for _ in 0..400 {
                    if !lock(&manager.inner.running).contains_key(&target_id) {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
                manager.resume(target_id);
                for _ in 0..400 {
                    if manager.get(target_id).is_some_and(|t| t.state == State::Downloading)
                        && lock(&manager.inner.running).contains_key(&target_id)
                    {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
            }),
            AT_ONCE,
        );
        manager_slot.set(manager.clone()).ok().unwrap();

        let task = manager.add(NewDownload {
            title: "Downloading".into(),
            page_url: "https://example.com/watch".into(),
            lookup_from: None,
            choice: "Audio only".into(),
            kind: Kind::Audio,
            file_name: "Downloading.mp4".into(),
            folder: folder.path().join("Downloads"),
            source: Source { url: format!("http://127.0.0.1:{port}/file"), ..Source::default() },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: None,
        });
        target_id_slot.set(task.id).unwrap();

        connected_rx.recv_timeout(Duration::from_secs(5)).expect("first worker should connect");
        wait_for(&manager, task.id, |st| *st == State::Downloading).await;

        manager.pause(task.id);
        assert!(fired.load(Ordering::SeqCst), "Event::Changed(Paused) hook should have run");

        let done = wait_for(&manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_a_download_does_not_stop_a_new_download_reusing_its_id() {
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::OnceLock;

        let content = body(200_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let folder = tempfile::tempdir().unwrap();
        let downloads_dir = folder.path().join("Downloads");

        let manager_slot: Arc<OnceLock<Manager>> = Arc::new(OnceLock::new());
        let hook_manager = manager_slot.clone();
        let target_id_slot: Arc<OnceLock<u64>> = Arc::new(OnceLock::new());
        let hook_target = target_id_slot.clone();
        let reused_id_slot: Arc<OnceLock<u64>> = Arc::new(OnceLock::new());
        let hook_reused = reused_id_slot.clone();
        let fired = Arc::new(AtomicBool::new(false));
        let hook_fired = fired.clone();
        let replacement_url = server.url("/file");
        let replacement_folder = downloads_dir.clone();

        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                let Event::Removed(removed_id) = event else { return };
                let Some(&target_id) = hook_target.get() else { return };
                if removed_id != target_id || hook_fired.swap(true, Ordering::SeqCst) {
                    return;
                }
                let manager = hook_manager.get().unwrap();
                let replacement = manager.add(NewDownload {
                    title: "Replacement".into(),
                    page_url: "https://example.com/watch".into(),
                    lookup_from: None,
                    choice: "Audio only".into(),
                    kind: Kind::Audio,
                    file_name: "Replacement.mp4".into(),
                    folder: replacement_folder.clone(),
                    source: Source { url: replacement_url.clone(), ..Source::default() },
                    sound: None,
                    thumbnail: None,
                    group: None,
                    subtitles: None,
                });
                let _ = hook_reused.set(replacement.id);
                for _ in 0..400 {
                    if manager.get(replacement.id).is_some_and(|t| t.state == State::Downloading)
                        && lock(&manager.inner.running).contains_key(&replacement.id)
                    {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(5));
                }
            }),
            AT_ONCE,
        );
        manager_slot.set(manager.clone()).ok().unwrap();

        let first = manager.add(NewDownload {
            title: "Cancelled".into(),
            page_url: "https://example.com/watch".into(),
            lookup_from: None,
            choice: "Audio only".into(),
            kind: Kind::Audio,
            file_name: "Cancelled.mp4".into(),
            folder: downloads_dir,
            source: Source { url: server.url("/file"), ..Source::default() },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: None,
        });
        target_id_slot.set(first.id).unwrap();

        manager.pause(first.id);
        wait_for(&manager, first.id, |st| *st == State::Paused).await;
        for _ in 0..400 {
            if !lock(&manager.inner.running).contains_key(&first.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }

        manager.cancel(first.id);
        assert!(fired.load(Ordering::SeqCst), "Event::Removed hook should have run");
        let replacement_id = reused_id_slot.get().copied().expect("replacement download should be added");
        assert!(replacement_id > first.id, "new task must allocate a fresh monotonic id");

        let done = wait_for(&manager, replacement_id, |st| *st == State::Completed).await;
        assert_eq!(done.title, "Replacement");
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_active_download_and_adding_another_allocates_a_fresh_id_and_cleans_up_leftovers() {
        let first_content = body(3_000_000);
        let second_content = vec![b'S'; 120_000];
        let slow_server = TestServer::start(
            first_content,
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let fast_server = TestServer::start(second_content.clone(), Behaviour::default());
        let s = setup(1);

        let first = s.manager.add(new_download(&s, &slow_server, "First.mp4"));
        wait_for(&s.manager, first.id, |_| s.manager.get(first.id).is_some_and(|t| t.done > 100_000)).await;
        assert!(lock(&s.manager.inner.running).contains_key(&first.id));

        s.manager.cancel(first.id);
        let mut second_req = new_download(&s, &fast_server, "Second.mp4");
        second_req.title = "Second".into();
        let second = s.manager.add(second_req);
        assert!(second.id > first.id, "new download must not reuse cancelled id {}", first.id);

        for _ in 0..400 {
            if !lock(&s.manager.inner.running).contains_key(&first.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(!lock(&s.manager.inner.running).contains_key(&first.id));

        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        assert!(!first.part_path().exists(), "cancelled download leftover .part must be deleted");
        assert!(!first.path.exists(), "cancelled download target file must not exist");
        assert_eq!(done.title, "Second");
        assert_eq!(done.path, s.folder.path().join("Downloads").join("Second.mp4"));
        assert_eq!(std::fs::read(&done.path).unwrap(), second_content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_active_archive_and_adding_another_allocates_a_fresh_id_and_cleans_up_leftovers() {
        let slow_server = TestServer::with_files(
            vec![("/first.mp4".into(), body(3_000_000))],
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let second_bytes = b"second archive picture".to_vec();
        let fast_server =
            TestServer::with_files(vec![("/second.jpg".into(), second_bytes.clone())], Behaviour::default());
        let s = setup(1);
        let slow_url = slow_server.url("/first.mp4");
        let fast_url = fast_server.url("/second.jpg");
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let line = if request.account.username == "first" {
                serde_json::json!({"name": "first.mp4", "url": slow_url}).to_string()
            } else {
                serde_json::json!({"name": "second.jpg", "url": fast_url}).to_string()
            };
            std::fs::write(&request.list, line).unwrap();
            Ok(Listed::Whole)
        })));

        let first = s.manager.add_archive(NewArchive {
            account: Account { platform: Platform::Instagram, username: "first".into(), sign_in: false },
            title: "@first · Instagram posts".into(),
            page_url: "https://www.instagram.com/first/".into(),
            file_name: "first (Instagram).zip".into(),
            folder: s.folder.path().join("Downloads"),
        });
        wait_for(&s.manager, first.id, |_| s.manager.get(first.id).is_some_and(|t| t.done > 100_000)).await;
        assert!(lock(&s.manager.inner.running).contains_key(&first.id));

        s.manager.cancel(first.id);
        let second = s.manager.add_archive(NewArchive {
            account: Account { platform: Platform::Instagram, username: "second".into(), sign_in: false },
            title: "@second · Instagram posts".into(),
            page_url: "https://www.instagram.com/second/".into(),
            file_name: "second (Instagram).zip".into(),
            folder: s.folder.path().join("Downloads"),
        });
        assert!(second.id > first.id, "new archive must not reuse cancelled id {}", first.id);

        for _ in 0..400 {
            if !lock(&s.manager.inner.running).contains_key(&first.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(!lock(&s.manager.inner.running).contains_key(&first.id));

        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        assert!(!zip_archive::folder_of(&first.path).exists(), "cancelled archive folder must be deleted");
        assert!(!first.part_path().exists(), "cancelled archive .part must be deleted");
        assert!(!first.path.exists(), "cancelled archive target file must not exist");
        assert_eq!(done.title, "@second · Instagram posts");
        assert_eq!(done.path, s.folder.path().join("Downloads").join("second (Instagram).zip"));
        assert_eq!(zip_names(&done.path), ["second.jpg"]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut extracted = Vec::new();
        zip.by_name("second.jpg").unwrap().read_to_end(&mut extracted).unwrap();
        assert_eq!(extracted, second_bytes);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_active_download_and_adding_own_file_allocates_a_fresh_id_and_preserves_own_entry() {
        let slow_server = TestServer::start(
            body(3_000_000),
            Behaviour { chunk_delay: Duration::from_millis(5), ..Behaviour::default() },
        );
        let fast_server = TestServer::start(body(4_000), Behaviour::default());
        let s = setup(1);
        let own_path = own_video(&s, "Local clip.mp4");

        let first = s.manager.add(new_download(&s, &slow_server, "Cancelled.mp4"));
        wait_for(&s.manager, first.id, |_| s.manager.get(first.id).is_some_and(|t| t.done > 100_000)).await;
        assert!(lock(&s.manager.inner.running).contains_key(&first.id));

        s.manager.cancel(first.id);
        let (own, added) = s.manager.add_own(&own_path, "Local clip".into(), Kind::Video);
        assert!(added);
        assert!(own.id > first.id, "own file must not reuse cancelled id {}", first.id);

        // Duplicate add_own returns the existing entry without consuming an ID.
        let (dup, dup_added) = s.manager.add_own(&own_path, "Local clip".into(), Kind::Video);
        assert!(!dup_added);
        assert_eq!(dup, own);
        let after_dup = s.manager.add(new_download(&s, &fast_server, "AfterDup.mp4"));
        assert_eq!(after_dup.id, own.id + 1, "duplicate add_own must not consume an id");

        for _ in 0..400 {
            if !lock(&s.manager.inner.running).contains_key(&first.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(!lock(&s.manager.inner.running).contains_key(&first.id));

        let done_after = wait_for(&s.manager, after_dup.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done_after.path).unwrap(), body(4_000));
        assert!(!first.part_path().exists(), "cancelled download leftover .part must be deleted");
        assert!(!first.path.exists(), "cancelled download target file must not exist");
        assert_eq!(s.manager.get(own.id), Some(own));
        assert_eq!(std::fs::read(&own_path).unwrap(), body(12_345));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn reopening_a_manager_seeds_next_id_above_persisted_max_and_never_reuses_cancelled_ids() {
        let server = TestServer::start(body(4_000), Behaviour::default());
        let s = setup(AT_ONCE);
        let store = s.folder.path().join("data").join("downloads.json");

        let t1 = s.manager.add(new_download(&s, &server, "One.mp4"));
        let t2 = s.manager.add(new_download(&s, &server, "Two.mp4"));
        let t3 = s.manager.add(new_download(&s, &server, "Three.mp4"));
        wait_for(&s.manager, t1.id, |st| *st == State::Completed).await;
        wait_for(&s.manager, t2.id, |st| *st == State::Completed).await;
        wait_for(&s.manager, t3.id, |st| *st == State::Completed).await;
        s.manager.remove(t2.id);

        let reopened = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
        let t4 = reopened.add(new_download(&s, &server, "Four.mp4"));
        assert_eq!(t4.id, t3.id + 1, "reopened manager must seed next_id above max persisted id");
        wait_for(&reopened, t4.id, |st| *st == State::Completed).await;

        reopened.cancel(t4.id);
        let t5 = reopened.add(new_download(&s, &server, "Five.mp4"));
        assert_eq!(t5.id, t4.id + 1, "reopened manager must not reuse a cancelled id");
        wait_for(&reopened, t5.id, |st| *st == State::Completed).await;
    }

    #[cfg(unix)]
    fn fake_ffmpeg(path: &Path, body: &str) -> Joiner {
        use std::os::unix::fs::PermissionsExt;
        std::fs::write(path, format!("#!/bin/sh\n{body}\n")).unwrap();
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o755)).unwrap();
        // Let any concurrent test fork finish exec'ing and close its inherited O_CLOEXEC fd (avoids Linux ETXTBSY).
        std::thread::sleep(Duration::from_millis(20));
        Joiner { ffmpeg: path.to_path_buf() }
    }

    #[cfg(unix)]
    async fn wait_for_pid_file(path: &Path) -> u32 {
        for _ in 0..400 {
            if let Ok(text) = std::fs::read_to_string(path) {
                if let Ok(pid) = text.trim().parse::<u32>() {
                    return pid;
                }
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("fake ffmpeg never wrote pid file {}", path.display());
    }

    /// Waits until `server` has been asked for each of `paths`.
    async fn wait_for_requests(server: &TestServer, paths: &[&str]) {
        for _ in 0..1000 {
            let requests = server.requests();
            if paths.iter().all(|path| requests.iter().any(|r| r.contains(path))) {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("never asked for all of {paths:?}: {:?}", server.requests());
    }

    async fn wait_until_not_running(manager: &Manager, id: u64) {
        for _ in 0..400 {
            if !lock(&manager.inner.running).contains_key(&id) {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("download {id} never released its running slot");
    }

    #[cfg(unix)]
    fn two_phase_fake_ffmpeg(folder: &Path, pid1_file: &Path, overlap_file: &Path, runs_file: &Path) -> Joiner {
        let script = format!(
            r#"
in1=""
in2=""
out=""
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-i" ]; then
        shift
        if [ -z "$in1" ]; then in1="$1"; else in2="$1"; fi
    else
        out="$1"
    fi
    shift
done
echo $$ >> '{runs}'
if [ ! -f '{pid1}' ]; then
    exec 3< "$in1"
    if [ -n "$in2" ]; then exec 4< "$in2"; fi
    exec 5> "$out"
    printf 'half-written' >&5
    echo $$ > '{pid1}.tmp'
    mv '{pid1}.tmp' '{pid1}'
    exec sleep 60
fi
old_pid=$(cat '{pid1}')
if [ -d "/proc/$old_pid" ] || kill -0 "$old_pid" 2>/dev/null; then
    echo "overlap:$old_pid" > '{overlap}'
    exit 1
fi
exec 3< "$in1"
if [ -n "$in2" ]; then exec 4< "$in2"; fi
cat "$in1" > "$out"
if [ -n "$in2" ]; then cat "$in2" >> "$out"; fi
"#,
            pid1 = pid1_file.display(),
            overlap = overlap_file.display(),
            runs = runs_file.display(),
        );
        fake_ffmpeg(&folder.join("fake-ffmpeg"), &script)
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn first_start_joining_and_saving_complete_with_fake_ffmpeg() {
        let script = r#"
in1=""
in2=""
out=""
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-i" ]; then
        shift
        if [ -z "$in1" ]; then in1="$1"; else in2="$1"; fi
    else
        out="$1"
    fi
    shift
done
exec 3< "$in1"
if [ -n "$in2" ]; then exec 4< "$in2"; fi
cat "$in1" > "$out"
if [ -n "$in2" ]; then cat "$in2" >> "$out"; fi
"#;

        // Joining (picture + sound)
        let (picture, sound) = (
            TestServer::start(b"PIC".to_vec(), Behaviour::default()),
            TestServer::start(b"SND".to_vec(), Behaviour::default()),
        );
        let s = setup(AT_ONCE);
        s.manager.set_joiner(Some(fake_ffmpeg(&s.folder.path().join("fake-ffmpeg"), script)));
        let task = s.manager.add(joined_download(&s, &picture, &sound));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), b"PICSND");
        assert!(done.leftovers().iter().all(|f| !f.exists()));

        // Stream saving
        let stream_srv = stream_server();
        let s2 = setup(AT_ONCE);
        s2.manager.set_joiner(Some(fake_ffmpeg(&s2.folder.path().join("fake-ffmpeg"), script)));
        let task2 = s2.manager.add(stream_download(&s2, &stream_srv));
        let done2 = wait_for(&s2.manager, task2.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done2.path).unwrap().len(), STREAM.len());
        assert!(done2.leftovers().iter().all(|f| !f.exists()));
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_during_joining_and_saving_waits_for_child_exit_and_deletes_leftovers() {
        for is_join in [true, false] {
            let s = setup(AT_ONCE);
            let pid_file = s.folder.path().join("child.pid");
            let overlap_file = s.folder.path().join("overlap");
            let runs_file = s.folder.path().join("runs");
            s.manager.set_joiner(Some(two_phase_fake_ffmpeg(s.folder.path(), &pid_file, &overlap_file, &runs_file)));

            let task = if is_join {
                let (picture, sound) = (
                    TestServer::start(b"PIC".to_vec(), Behaviour::default()),
                    TestServer::start(b"SND".to_vec(), Behaviour::default()),
                );
                s.manager.add(joined_download(&s, &picture, &sound))
            } else {
                let stream_srv = stream_server();
                s.manager.add(stream_download(&s, &stream_srv))
            };

            let pid = wait_for_pid_file(&pid_file).await;
            let expected_step = if is_join { Step::Joining } else { Step::Saving };
            assert_eq!(s.manager.get(task.id).and_then(|t| t.step), Some(expected_step));
            assert!(lock(&s.manager.inner.running).contains_key(&task.id));

            s.manager.cancel(task.id);
            wait_until_not_running(&s.manager, task.id).await;

            assert!(s.manager.get(task.id).is_none());
            #[cfg(target_os = "linux")]
            assert!(
                !Path::new(&format!("/proc/{pid}")).exists(),
                "child pid {pid} must exit before running slot is released"
            );
            let _ = pid;
            assert!(task.leftovers().iter().all(|f| !f.exists()), "leftovers remained: {:?}", task.leftovers());
            assert!(!task.path.exists());
        }
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_and_resuming_during_joining_and_saving_keeps_halves_and_completes() {
        for is_join in [true, false] {
            let s = setup(AT_ONCE);
            let pid_file = s.folder.path().join("child.pid");
            let overlap_file = s.folder.path().join("overlap");
            let runs_file = s.folder.path().join("runs");
            s.manager.set_joiner(Some(two_phase_fake_ffmpeg(s.folder.path(), &pid_file, &overlap_file, &runs_file)));

            let task = if is_join {
                let (picture, sound) = (
                    TestServer::start(b"PIC".to_vec(), Behaviour::default()),
                    TestServer::start(b"SND".to_vec(), Behaviour::default()),
                );
                s.manager.add(joined_download(&s, &picture, &sound))
            } else {
                let stream_srv = stream_server();
                s.manager.add(stream_download(&s, &stream_srv))
            };

            let pid = wait_for_pid_file(&pid_file).await;
            s.manager.pause(task.id);
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_until_not_running(&s.manager, task.id).await;

            #[cfg(target_os = "linux")]
            assert!(!Path::new(&format!("/proc/{pid}")).exists(), "paused child pid {pid} must exit");
            let _ = pid;
            assert!(!task.part_path().exists(), "partial output removed on pause");
            if is_join {
                assert!(task.half("picture").exists() && task.half("sound").exists());
            } else {
                assert!(task.half("stream").exists());
            }

            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert!(!overlap_file.exists(), "second run overlapped with first child");
            assert!(done.leftovers().iter().all(|f| !f.exists()));
            if is_join {
                assert_eq!(std::fs::read(&done.path).unwrap(), b"PICSND");
            } else {
                assert_eq!(std::fs::read(&done.path).unwrap().len(), STREAM.len());
            }
        }
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn rapid_pause_and_resume_during_joining_and_saving_waits_for_first_child_before_second_run() {
        for is_join in [true, false] {
            let s = setup(AT_ONCE);
            let pid_file = s.folder.path().join("child.pid");
            let overlap_file = s.folder.path().join("overlap");
            let runs_file = s.folder.path().join("runs");
            s.manager.set_joiner(Some(two_phase_fake_ffmpeg(s.folder.path(), &pid_file, &overlap_file, &runs_file)));

            let task = if is_join {
                let (picture, sound) = (
                    TestServer::start(b"PIC".to_vec(), Behaviour::default()),
                    TestServer::start(b"SND".to_vec(), Behaviour::default()),
                );
                s.manager.add(joined_download(&s, &picture, &sound))
            } else {
                let stream_srv = stream_server();
                s.manager.add(stream_download(&s, &stream_srv))
            };

            let _pid = wait_for_pid_file(&pid_file).await;
            assert!(lock(&s.manager.inner.running).contains_key(&task.id));

            s.manager.pause(task.id);
            s.manager.resume(task.id);

            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert!(!overlap_file.exists(), "second ffmpeg started before first child exited");
            let runs = std::fs::read_to_string(&runs_file).unwrap();
            assert_eq!(runs.lines().count(), 2, "expected first stopped run and second completed run");
            assert!(done.leftovers().iter().all(|f| !f.exists()));
            if is_join {
                assert_eq!(std::fs::read(&done.path).unwrap(), b"PICSND");
            } else {
                assert_eq!(std::fs::read(&done.path).unwrap().len(), STREAM.len());
            }
        }
    }

    fn test_joiner(folder: &Path) -> Option<Joiner> {
        if let Some(j) = joiner() {
            return Some(j);
        }
        #[cfg(unix)]
        {
            let script = r#"
in1=""
in2=""
out=""
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-i" ]; then
        shift
        if [ -z "$in1" ]; then in1="$1"; else in2="$1"; fi
    else
        out="$1"
    fi
    shift
done
cat "$in1" > "$out"
if [ -n "$in2" ]; then cat "$in2" >> "$out"; fi
"#;
            Some(fake_ffmpeg(&folder.join("test-ffmpeg"), script))
        }
        #[cfg(not(unix))]
        {
            let _ = folder;
            None
        }
    }

    fn seed_failed_task(manager: &Manager, task: Task) {
        lock(&manager.inner.tasks).push(task);
        manager.save();
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_after_transient_single_file_errors_keeps_partial_file_with_refresh_enabled() {
        for error in
            [DownloadError::StorageFull, DownloadError::CantWrite, DownloadError::Network, DownloadError::Http(503)]
        {
            let s = setup(AT_ONCE);
            let content = body(80_000);
            let saved_len = 25_000usize;
            let server = TestServer::start(content.clone(), Behaviour::default());
            let refresh_calls = Arc::new(Mutex::new(0usize));
            let seen = refresh_calls.clone();
            let fresh_url = server.url("/fresh");
            s.manager.set_refresh(Arc::new(move |_| {
                *seen.lock().unwrap() += 1;
                let source = Source { url: fresh_url.clone(), ..Source::default() };
                Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
            }));

            let folder = s.folder.path().join("Downloads");
            let task = Task {
                id: 1,
                title: "Clip".into(),
                page_url: "https://example.com/watch".into(),
                lookup_from: Some(LookupFrom::Link { sign_in: false }),
                choice: "Audio only".into(),
                kind: Kind::Audio,
                path: folder.join("Clip.mp4"),
                source: Source { url: server.url("/file"), ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Failed(error),
                done: saved_len as u64,
                total: Some(content.len() as u64),
                added: 1,
                ended: Some(2),
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            write_partial(&task, &content[..saved_len], None);
            seed_failed_task(&s.manager, task.clone());

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert_eq!(*refresh_calls.lock().unwrap(), 0, "retry after {error:?} must not pre-fetch refresh");
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            let requests = server.requests();
            assert_eq!(requests.len(), 1, "expected a single resumed request for {error:?}, got {requests:?}");
            assert!(
                requests[0].starts_with("get /file ") && requests[0].contains(&format!("range: bytes={saved_len}-")),
                "retry after {error:?} must resume from .part; got {requests:?}"
            );
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_after_transient_joined_errors_keeps_halves_with_refresh_enabled() {
        for error in [DownloadError::CouldNotJoin, DownloadError::StorageFull, DownloadError::Http(503)] {
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            let (picture, sound) = (
                TestServer::start(PICTURE.to_vec(), Behaviour::default()),
                TestServer::start(SOUND.to_vec(), Behaviour::default()),
            );
            let refresh_calls = Arc::new(Mutex::new(0usize));
            let seen = refresh_calls.clone();
            let (fresh_pic, fresh_snd) = (picture.url("/fresh-133"), sound.url("/fresh-140"));
            s.manager.set_refresh(Arc::new(move |_| {
                *seen.lock().unwrap() += 1;
                let source = Source { url: fresh_pic.clone(), ..Source::default() };
                let sound = Some(Source { url: fresh_snd.clone(), ..Source::default() });
                Box::pin(async move { Some(Fresh { source, sound, subtitles: None }) })
            }));
            s.manager.set_joiner(Some(joiner));

            let folder = s.folder.path().join("Downloads");
            std::fs::create_dir_all(&folder).unwrap();
            let task = Task {
                id: 1,
                title: "Joined".into(),
                page_url: "https://example.com/watch".into(),
                lookup_from: Some(LookupFrom::Link { sign_in: false }),
                choice: "240p".into(),
                kind: Kind::Video,
                path: folder.join("Joined.mp4"),
                source: Source {
                    url: picture.url("/133"),
                    expected_size: Some(PICTURE.len() as u64),
                    ..Source::default()
                },
                thumbnail: None,
                group: None,
                state: State::Failed(error),
                done: (PICTURE.len() + SOUND.len()) as u64,
                total: Some((PICTURE.len() + SOUND.len()) as u64),
                added: 1,
                ended: Some(2),
                sound: Some(Source {
                    url: sound.url("/140"),
                    expected_size: Some(SOUND.len() as u64),
                    ..Source::default()
                }),
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            std::fs::write(task.half("picture"), PICTURE).unwrap();
            std::fs::write(task.half("sound"), SOUND).unwrap();
            seed_failed_task(&s.manager, task.clone());

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert_eq!(*refresh_calls.lock().unwrap(), 0, "retry after {error:?} must not pre-fetch refresh");
            assert!(picture.requests().is_empty(), "picture half must not be discarded or re-fetched for {error:?}");
            assert!(sound.requests().is_empty(), "sound half must not be discarded or re-fetched for {error:?}");
            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_after_transient_stream_errors_keeps_saved_stream_with_refresh_enabled() {
        for error in [
            DownloadError::StorageFull,
            DownloadError::CantWrite,
            DownloadError::Network,
            DownloadError::Http(503),
            DownloadError::CouldNotConvert,
        ] {
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            let server = stream_server();
            let refresh_calls = Arc::new(Mutex::new(0usize));
            let seen = refresh_calls.clone();
            let fresh_url = server.url("/index.m3u8");
            s.manager.set_refresh(Arc::new(move |_| {
                *seen.lock().unwrap() += 1;
                let source = Source { url: fresh_url.clone(), stream: true, ..Source::default() };
                Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
            }));
            s.manager.set_joiner(Some(joiner));

            let folder = s.folder.path().join("Downloads");
            std::fs::create_dir_all(&folder).unwrap();
            let task = Task {
                id: 1,
                title: "Stream".into(),
                page_url: "https://example.com/watch".into(),
                lookup_from: Some(LookupFrom::Link { sign_in: false }),
                choice: "720p".into(),
                kind: Kind::Video,
                path: folder.join("Stream.mp4"),
                source: Source { url: server.url("/index.m3u8"), stream: true, ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Failed(error),
                done: STREAM.len() as u64,
                total: Some(STREAM.len() as u64),
                added: 1,
                ended: Some(2),
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            std::fs::write(task.half("stream"), STREAM).unwrap();
            seed_failed_task(&s.manager, task.clone());

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert_eq!(*refresh_calls.lock().unwrap(), 0, "retry after {error:?} must not pre-fetch refresh");
            assert!(server.requests().is_empty(), "saved .stream must not be discarded or re-fetched for {error:?}");
            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_after_reopening_downloads_json_keeps_partial_file_with_refresh_enabled() {
        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        let downloads_dir = folder.path().join("Downloads");
        let content = body(80_000);
        let saved_len = 20_000usize;
        let server = TestServer::start(content.clone(), Behaviour::default());

        let task = Task {
            id: 9,
            title: "Restored".into(),
            page_url: "https://example.com/watch".into(),
            lookup_from: Some(LookupFrom::Link { sign_in: false }),
            choice: "Audio only".into(),
            kind: Kind::Audio,
            path: downloads_dir.join("Restored.mp4"),
            source: Source { url: server.url("/file"), ..Source::default() },
            thumbnail: None,
            group: None,
            state: State::Failed(DownloadError::StorageFull),
            done: saved_len as u64,
            total: Some(content.len() as u64),
            added: 1,
            ended: Some(2),
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        };
        write_partial(&task, &content[..saved_len], None);
        std::fs::write(&store, serde_json::to_vec(&vec![task.clone()]).unwrap()).unwrap();

        let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
        let refresh_calls = Arc::new(Mutex::new(0usize));
        let seen = refresh_calls.clone();
        let fresh_url = server.url("/fresh");
        manager.set_refresh(Arc::new(move |_| {
            *seen.lock().unwrap() += 1;
            let source = Source { url: fresh_url.clone(), ..Source::default() };
            Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
        }));

        manager.retry(task.id);
        let done = wait_for(&manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(*refresh_calls.lock().unwrap(), 0, "reopened retry after StorageFull must not pre-fetch refresh");
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 1);
        assert!(requests[0].starts_with("get /file ") && requests[0].contains(&format!("range: bytes={saved_len}-")));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_after_transient_error_falls_back_to_refresh_when_old_url_returns_403() {
        let s = setup(AT_ONCE);
        let content = body(80_000);
        let saved_len = 25_000usize;
        let server =
            TestServer::start(content.clone(), Behaviour { refuse_path: Some("/file".into()), ..Behaviour::default() });
        let refresh_calls = Arc::new(Mutex::new(0usize));
        let seen = refresh_calls.clone();
        let fresh_url = server.url("/fresh");
        s.manager.set_refresh(Arc::new(move |task| {
            *seen.lock().unwrap() += 1;
            let source = Source { url: fresh_url.clone(), ..task.source };
            Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
        }));

        let folder = s.folder.path().join("Downloads");
        let task = Task {
            id: 1,
            title: "ExpiredLater".into(),
            page_url: "https://example.com/watch".into(),
            lookup_from: Some(LookupFrom::Link { sign_in: false }),
            choice: "Audio only".into(),
            kind: Kind::Audio,
            path: folder.join("ExpiredLater.mp4"),
            source: Source {
                url: server.url("/file"),
                format_id: Some("140".into()),
                exact_size: Some(content.len() as u64),
                version: Some("321".into()),
                ..Source::default()
            },
            thumbnail: None,
            group: None,
            state: State::Failed(DownloadError::Network),
            done: saved_len as u64,
            total: Some(content.len() as u64),
            added: 1,
            ended: Some(2),
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        };
        write_partial(&task, &content[..saved_len], None);
        seed_failed_task(&s.manager, task.clone());

        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(*refresh_calls.lock().unwrap(), 1, "403 on the old URL must fall back to refresh");
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 3, "old URL 403, fresh spot-check, fresh Range resume; got {requests:?}");
        assert!(
            requests[0].starts_with("get /file ") && requests[0].contains(&format!("range: bytes={saved_len}-")),
            "old URL must be tried first with Range; got {:?}",
            requests[0]
        );
        assert!(requests[1].starts_with("get /fresh ") && requests[1].contains("range: bytes=0-24999"));
        assert!(requests[2].starts_with("get /fresh ") && requests[2].contains(&format!("range: bytes={saved_len}-")));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn retry_after_expired_address_and_refusal_variants_refreshes_before_fetching() {
        for error in [
            DownloadError::Http(401),
            DownloadError::Http(403),
            DownloadError::Http(410),
            DownloadError::RefusedAgain,
            DownloadError::OldAddressRefused,
        ] {
            let s = setup(AT_ONCE);
            let content = body(40_000);
            let server = TestServer::start(
                content.clone(),
                Behaviour { refuse_path: Some("/file".into()), ..Behaviour::default() },
            );
            let refresh_calls = Arc::new(Mutex::new(0usize));
            let seen = refresh_calls.clone();
            let fresh_url = server.url("/fresh");
            s.manager.set_refresh(Arc::new(move |task| {
                *seen.lock().unwrap() += 1;
                let source = Source { url: fresh_url.clone(), ..task.source };
                Box::pin(async move { Some(Fresh { source, sound: None, subtitles: None }) })
            }));

            let folder = s.folder.path().join("Downloads");
            let task = Task {
                id: 1,
                title: "Expired".into(),
                page_url: "https://example.com/watch".into(),
                lookup_from: Some(LookupFrom::Link { sign_in: false }),
                choice: "Audio only".into(),
                kind: Kind::Audio,
                path: folder.join("Expired.mp4"),
                source: Source { url: server.url("/file"), ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Failed(error),
                done: 0,
                total: None,
                added: 1,
                ended: Some(2),
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            seed_failed_task(&s.manager, task.clone());

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert_eq!(*refresh_calls.lock().unwrap(), 1, "retry after {error:?} must refresh before fetching");
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            let requests = server.requests();
            assert_eq!(requests.len(), 1, "old URL must not be requested on retry after {error:?}; got {requests:?}");
            assert!(requests[0].starts_with("get /fresh "), "expected /fresh for {error:?}, got {:?}", requests[0]);
        }
    }

    async fn wait_for_file(path: &Path) {
        for _ in 0..400 {
            if path.exists() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        panic!("file never appeared: {}", path.display());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn transient_finish_failure_reuses_preserved_intermediates_on_retry() {
        // 1. Joined video (picture + sound)
        {
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(joiner));
            let picture = TestServer::start(PICTURE.to_vec(), Behaviour::default());
            let sound = TestServer::start(SOUND.to_vec(), Behaviour::default());
            s.manager.inner.fail_finish_once.store(true, Ordering::SeqCst);

            let task = s.manager.add(joined_download(&s, &picture, &sound));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert!(failed.half("picture").exists(), "picture half must stay until State::Completed is saved");
            assert!(failed.half("sound").exists(), "sound half must stay until State::Completed is saved");
            let pic_reqs = picture.requests().len();
            let snd_reqs = sound.requests().len();
            assert_eq!((pic_reqs, snd_reqs), (1, 1));

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(picture.requests().len(), pic_reqs, "retry must not re-fetch picture");
            assert_eq!(sound.requests().len(), snd_reqs, "retry must not re-fetch sound");
            assert!(done.path.exists());
            assert!(done.leftovers().iter().all(|f| !f.exists()), "intermediates must be deleted after Completed");
        }

        // 2. Stream
        {
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(joiner));
            let server = stream_server();
            s.manager.inner.fail_finish_once.store(true, Ordering::SeqCst);

            let task = s.manager.add(stream_download(&s, &server));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert!(failed.half("stream").exists(), "stream intermediate must stay until State::Completed is saved");
            let reqs_before_retry = server.requests().len();

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(server.requests().len(), reqs_before_retry, "retry must not re-fetch stream");
            assert!(done.path.exists());
            assert!(
                done.leftovers().iter().all(|f| !f.exists()),
                "stream intermediates must be deleted after Completed"
            );
        }

        // 3. Archive
        {
            let s = setup(AT_ONCE);
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), b"picture".to_vec()), ("/b.mp4".into(), body(40_000))],
                Behaviour::default(),
            );
            let calls = Arc::new(Mutex::new(Vec::new()));
            s.manager.set_lister(Some(listing(
                &server,
                &[("2024-05-01 a.jpg", "/a.jpg"), ("2024-05-01 b.mp4", "/b.mp4")],
                calls.clone(),
            )));
            s.manager.inner.fail_finish_once.store(true, Ordering::SeqCst);

            let task = s.manager.add_archive(new_archive(&s));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert!(
                zip_archive::folder_of(&failed.path).exists(),
                "archive folder must stay until State::Completed is saved"
            );
            let reqs_before_retry = server.requests().len();
            assert_eq!(calls.lock().unwrap().len(), 1);

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(calls.lock().unwrap().len(), 1, "retry must not re-list the account");
            assert_eq!(server.requests().len(), reqs_before_retry, "retry must not re-fetch archive posts");
            assert_eq!(zip_names(&done.path), ["2024-05-01 a.jpg", "2024-05-01 b.mp4"]);
            assert!(
                !zip_archive::folder_of(&done.path).exists(),
                "archive folder must be deleted after State::Completed"
            );
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn crash_during_slow_subtitle_fetch_reopens_as_completed_without_duplicate() {
        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nHello slow world.\n".as_bytes().to_vec();
        let video_server = TestServer::with_files(vec![("/video.mp4".into(), body(30_000))], Behaviour::default());
        let sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), vtt)],
            Behaviour { response_delay: Duration::from_millis(1200), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        let new = NewDownload {
            kind: Kind::Video,
            source: Source { url: video_server.url("/video.mp4"), ..Source::default() },
            subtitles: Some(FromSite {
                language: "en".into(),
                url: sub_server.url("/subs.vtt"),
                headers: Default::default(),
            }),
            ..new_download(&s, &video_server, "SlowSub.mp4")
        };
        let task = s.manager.add(new);

        // Wait until the slow subtitle request has reached the server (meaning finish() already ran and
        // save_subtitles is actively awaiting the slow response).
        for _ in 0..400 {
            if sub_server.requests().iter().any(|r| r.contains("/subs.vtt")) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(sub_server.requests().iter().any(|r| r.contains("/subs.vtt")));

        // Simulate a crash right now by reopening downloads.json with Manager::with_limit.
        let store = s.folder.path().join("data").join("downloads.json");
        let reopened = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
        let restored = reopened.get(task.id).expect("task must exist in downloads.json");
        assert_eq!(restored.state, State::Completed, "must reopen as Completed, not Paused");
        assert_eq!(restored.path, s.folder.path().join("Downloads").join("SlowSub.mp4"));
        assert!(!s.folder.path().join("Downloads").join("SlowSub (2).mp4").exists());

        // The async subtitle fetch still finishes and writes the .srt beside the completed video.
        let srt_path = restored.path.with_file_name("SlowSub.en.srt");
        wait_for_file(&srt_path).await;
        assert!(std::fs::read_to_string(&srt_path).unwrap().contains("Hello slow world."));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn slow_subtitle_fetch_frees_slot_immediately_and_skips_orphan_srt_when_video_removed() {
        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nLate subtitle.\n".as_bytes().to_vec();
        let video_server = TestServer::with_files(
            vec![("/first.mp4".into(), body(20_000)), ("/second.mp4".into(), body(20_000))],
            Behaviour::default(),
        );
        let gate = Gate::default();
        let sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), vtt)],
            Behaviour { on_path: HashMap::from([("/subs.vtt".into(), gate.hook())]), ..Behaviour::default() },
        );
        let s = setup(1);

        let first = s.manager.add(NewDownload {
            kind: Kind::Video,
            source: Source { url: video_server.url("/first.mp4"), ..Source::default() },
            subtitles: Some(FromSite {
                language: "en".into(),
                url: sub_server.url("/subs.vtt"),
                headers: Default::default(),
            }),
            ..new_download(&s, &video_server, "First.mp4")
        });
        let second = s.manager.add(NewDownload {
            kind: Kind::Video,
            source: Source { url: video_server.url("/second.mp4"), ..Source::default() },
            subtitles: None,
            ..new_download(&s, &video_server, "Second.mp4")
        });

        // The first download's subtitles are held back until the gate opens: the second can only end if its slot is free.
        wait_for(&s.manager, second.id, |st| *st == State::Completed).await;

        // Once the slow subtitle request is in flight, cancel/remove the first download and delete its file.
        wait_for_requests(&sub_server, &["/subs.vtt"]).await;
        s.manager.cancel(first.id);
        let _ = std::fs::remove_file(&first.path);
        assert!(!first.path.exists());

        // Now the subtitles arrive; give a late .srt time to be written.
        gate.open();
        tokio::time::sleep(Duration::from_millis(500)).await;
        assert!(
            !first.path.with_file_name("First.en.srt").exists(),
            "must not write a late .srt beside a missing video file"
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancel_before_finish_never_orphans_renamed_file_and_frees_slot() {
        let slow_server = TestServer::start(
            body(500_000),
            Behaviour { chunk_delay: Duration::from_millis(25), ..Behaviour::default() },
        );
        let fast_server = TestServer::start(body(20_000), Behaviour::default());
        let s = setup(1);

        let first = s.manager.add(new_download(&s, &slow_server, "Cancelled.mp4"));
        let second = s.manager.add(new_download(&s, &fast_server, "Next.mp4"));

        wait_for(&s.manager, first.id, |st| *st == State::Downloading).await;
        s.manager.cancel(first.id);
        wait_until_not_running(&s.manager, first.id).await;

        let second_done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&second_done.path).unwrap(), body(20_000));
        assert!(!first.path.exists(), "cancelled download must not leave a renamed file");
        assert!(first.leftovers().iter().all(|f| !f.exists()), "cancelled download must not leave leftovers");
    }

    fn sample_task(id: u64, folder: &Path, state: State) -> Task {
        Task {
            id,
            title: format!("Clip {id}"),
            page_url: "https://www.youtube.com/watch?v=jNQXAC9IVRw".into(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            path: folder.join(format!("Clip-{id}.mp4")),
            source: Source { url: "https://cdn.example/video.mp4".into(), ..Source::default() },
            thumbnail: None,
            group: None,
            state,
            done: 1024,
            total: Some(4096),
            added: 1_700_000_000 + id,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        }
    }

    fn corrupt_backups_in(dir: &Path) -> Vec<PathBuf> {
        let mut found: Vec<PathBuf> = std::fs::read_dir(dir)
            .unwrap()
            .filter_map(Result::ok)
            .map(|e| e.path())
            .filter(|p| {
                p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.starts_with("downloads.json.corrupt."))
            })
            .collect();
        found.sort();
        found
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn corrupt_downloads_json_is_backed_up_and_not_overwritten_with_empty_list() {
        for (label, payload) in [("truncated", b"[{\"id\":1,\"title\":\"half" as &[u8]), ("empty", b"" as &[u8])] {
            let folder = tempfile::tempdir().unwrap();
            let data_dir = folder.path().join("data");
            std::fs::create_dir_all(&data_dir).unwrap();
            let store = data_dir.join("downloads.json");
            std::fs::write(&store, payload).unwrap();

            let manager =
                Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

            assert!(manager.list().is_empty(), "{label}: corrupt store should start with empty task list");
            assert_eq!(
                manager.inner.save_count.load(Ordering::Relaxed),
                0,
                "{label}: startup must not save [] over a corrupt store"
            );
            assert!(!store.exists(), "{label}: corrupt downloads.json should be moved to a backup, not replaced");

            let backups = corrupt_backups_in(&data_dir);
            assert_eq!(backups.len(), 1, "{label}: expected one corrupt backup, found {backups:?}");
            assert_eq!(std::fs::read(&backups[0]).unwrap(), payload, "{label}: backup must preserve corrupt bytes");

            // A second corrupt startup in the same second must not overwrite the earlier backup.
            let second_payload = b"{not-json-second";
            std::fs::write(&store, second_payload).unwrap();
            let manager2 =
                Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
            assert_eq!(manager2.inner.save_count.load(Ordering::Relaxed), 0);
            let backups2 = corrupt_backups_in(&data_dir);
            assert_eq!(backups2.len(), 2, "{label}: second corrupt startup must keep a distinct backup");
            let saved_contents: Vec<Vec<u8>> = backups2.iter().map(|p| std::fs::read(p).unwrap()).collect();
            assert!(saved_contents.contains(&payload.to_vec()));
            assert!(saved_contents.contains(&second_payload.to_vec()));
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn corrupt_downloads_json_recovers_from_valid_saving_file() {
        let folder = tempfile::tempdir().unwrap();
        let data_dir = folder.path().join("data");
        std::fs::create_dir_all(&data_dir).unwrap();
        let store = data_dir.join("downloads.json");
        let saving = store.with_extension("json.saving");

        let corrupt_bytes = b"[{\"id\":1,\"broken\":";
        std::fs::write(&store, corrupt_bytes).unwrap();

        let kept =
            vec![sample_task(3, folder.path(), State::Completed), sample_task(7, folder.path(), State::Downloading)];
        std::fs::write(&saving, serde_json::to_vec_pretty(&kept).unwrap()).unwrap();

        let manager = Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

        assert_eq!(manager.list().len(), 2);
        assert_eq!(manager.get(3).unwrap().state, State::Completed);
        assert_eq!(manager.get(7).unwrap().state, State::Paused, "recovered active task must come back paused");
        assert_eq!(manager.inner.save_count.load(Ordering::Relaxed), 1);

        let backups = corrupt_backups_in(&data_dir);
        assert_eq!(backups.len(), 1, "corrupt downloads.json must still be preserved as a backup");
        assert_eq!(std::fs::read(&backups[0]).unwrap(), corrupt_bytes);

        let persisted: Vec<Task> = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(persisted.len(), 2);
        assert!(!saving.exists(), "saving file should be cleanly renamed into place");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn unreadable_downloads_json_is_not_overwritten_on_startup() {
        let folder = tempfile::tempdir().unwrap();
        let data_dir = folder.path().join("data");
        let store = data_dir.join("downloads.json");
        // A directory at downloads.json triggers a non-NotFound read error on every OS/user.
        std::fs::create_dir_all(&store).unwrap();

        let manager = Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

        assert!(manager.list().is_empty());
        assert_eq!(
            manager.inner.save_count.load(Ordering::Relaxed),
            0,
            "non-NotFound read errors must not trigger manager.save()"
        );
        assert!(store.is_dir(), "unreadable store path must not be moved or overwritten");
        assert!(corrupt_backups_in(&data_dir).is_empty());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_store_that_could_not_be_read_is_moved_aside_before_the_first_save_replaces_it() {
        let folder = tempfile::tempdir().unwrap();
        let data_dir = folder.path().join("data");
        let store = data_dir.join("downloads.json");
        // Unreadable at the start, as a file another program holds is: a folder can't be read on any system.
        std::fs::create_dir_all(&store).unwrap();
        let manager = Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

        // It can be read again by the time something is saved.
        let earlier = serde_json::to_vec_pretty(&vec![sample_task(5, folder.path(), State::Completed)]).unwrap();
        std::fs::remove_dir(&store).unwrap();
        std::fs::write(&store, &earlier).unwrap();
        manager.save_tasks(&[sample_task(9, folder.path(), State::Completed)]).unwrap();

        let backups = corrupt_backups_in(&data_dir);
        assert_eq!(backups.len(), 1, "the earlier list must be kept, not saved over");
        assert_eq!(std::fs::read(&backups[0]).unwrap(), earlier);

        // Only the first save moves anything: the list is Chaya's own from then on.
        manager.save_tasks(&[sample_task(10, folder.path(), State::Completed)]).unwrap();
        assert_eq!(corrupt_backups_in(&data_dir).len(), 1);
        let saved: Vec<Task> = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(saved.iter().map(|t| t.id).collect::<Vec<_>>(), [10]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn startup_next_id_skips_existing_video_sidecar_ids_when_store_is_corrupt() {
        let folder = tempfile::tempdir().unwrap();
        let data_dir = folder.path().join("data");
        let videos_dir = data_dir.join(crate::video::FOLDER);
        std::fs::create_dir_all(&videos_dir).unwrap();

        std::fs::write(videos_dir.join("7.json"), b"{}").unwrap();
        std::fs::write(videos_dir.join("12.transcript.json"), b"{}").unwrap();
        std::fs::write(videos_dir.join("42.jpg"), b"poster").unwrap();
        std::fs::write(videos_dir.join("playback.json"), b"{}").unwrap();

        let store = data_dir.join("downloads.json");
        std::fs::write(&store, b"{corrupt").unwrap();

        let manager = Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

        let server = TestServer::start(body(1_024), Behaviour::default());
        let added = manager.add(NewDownload {
            title: "Fresh".into(),
            page_url: "https://www.youtube.com/watch?v=jNQXAC9IVRw".into(),
            lookup_from: None,
            choice: "Audio only".into(),
            kind: Kind::Audio,
            file_name: "Fresh.m4a".into(),
            folder: folder.path().join("Downloads"),
            source: Source { url: server.url("/file"), ..Source::default() },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: None,
        });

        assert_eq!(added.id, 43, "next_id must skip past existing videos/<id>.* sidecar IDs");
        wait_for(&manager, added.id, |st| *st == State::Completed).await;
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn save_tasks_writes_syncs_renames_and_removes_saving_on_failure() {
        let folder = tempfile::tempdir().unwrap();
        let data_dir = folder.path().join("data");
        let store = data_dir.join("downloads.json");
        let saving = store.with_extension("json.saving");

        let manager = Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

        let first = vec![sample_task(1, folder.path(), State::Completed)];
        manager.save_tasks(&first).unwrap();
        assert!(!saving.exists(), "temporary saving file must be renamed into place");
        let saved: Vec<Task> = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(saved.len(), 1);
        assert_eq!(saved[0].id, 1);

        // If downloads.json.saving is a directory, opening it fails and existing downloads.json stays intact.
        std::fs::create_dir_all(&saving).unwrap();
        let second = vec![sample_task(2, folder.path(), State::Completed)];
        assert!(manager.save_tasks(&second).is_err());
        let still_first: Vec<Task> = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(still_first.len(), 1);
        assert_eq!(still_first[0].id, 1);
        std::fs::remove_dir(&saving).unwrap();

        // A directory at downloads.json forces rename to fail after write+sync+drop; .saving must be cleaned up.
        let blocked_store = folder.path().join("blocked").join("downloads.json");
        let blocked_saving = blocked_store.with_extension("json.saving");
        let blocked_manager =
            Manager::with_limit(blocked_store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
        std::fs::remove_file(&blocked_store).unwrap();
        std::fs::create_dir_all(&blocked_store).unwrap();
        assert!(blocked_manager.save_tasks(&second).is_err());
        assert!(!blocked_saving.exists(), "temporary saving file must be removed when rename fails");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_archive_during_listing_writes_stop_file_then_deletes_folder_and_frees_slot() {
        let s = setup(AT_ONCE);
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let saw_stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let folder_vanished = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let (saw_stop_bg, folder_vanished_bg) = (saw_stop.clone(), folder_vanished.clone());

        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let _ = started_tx.send(());
            let folder = request.stop.parent().unwrap();
            let deadline = Instant::now() + Duration::from_secs(3);
            while Instant::now() < deadline {
                if request.stop.exists() {
                    saw_stop_bg.store(true, Ordering::SeqCst);
                    return Ok(Listed::Stopped);
                }
                if !folder.exists() {
                    folder_vanished_bg.store(true, Ordering::SeqCst);
                    return Ok(Listed::Stopped);
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Ok(Listed::Stopped)
        })));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        started_rx.recv_timeout(Duration::from_secs(3)).expect("lister started");

        s.manager.cancel(task.id);
        assert!(s.manager.get(task.id).is_none());

        for _ in 0..300 {
            if !lock(&s.manager.inner.running).contains_key(&task.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(!folder_vanished.load(Ordering::SeqCst), "folder must stay intact until lister sees stop");
        assert!(saw_stop.load(Ordering::SeqCst), "list_account must write folder/stop before folder is deleted");
        assert!(!lock(&s.manager.inner.running).contains_key(&task.id), "running slot must be released");
        assert!(!folder.exists(), "archive folder must be deleted once lister exits");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_archive_stuck_in_listing_lets_a_queued_download_start_and_complete() {
        let server = TestServer::start(b"queued download body".to_vec(), Behaviour::default());
        let s = setup(1);
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let saw_stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let saw_stop_bg = saw_stop.clone();

        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let _ = started_tx.send(());
            let deadline = Instant::now() + Duration::from_secs(3);
            while Instant::now() < deadline {
                if request.stop.exists() {
                    saw_stop_bg.store(true, Ordering::SeqCst);
                    return Ok(Listed::Stopped);
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Ok(Listed::Stopped)
        })));

        let archive = s.manager.add_archive(new_archive(&s));
        let archive_folder = zip_archive::folder_of(&archive.path);
        started_rx.recv_timeout(Duration::from_secs(3)).expect("lister started");

        let queued = s.manager.add(new_download(&s, &server, "Queued.mp4"));
        assert_eq!(queued.state, State::Queued);

        s.manager.cancel(archive.id);

        let done = wait_for(&s.manager, queued.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), b"queued download body");
        assert!(saw_stop.load(Ordering::SeqCst), "lister must stop via folder/stop");
        assert!(!archive_folder.exists(), "cancelled archive folder must be deleted");
        assert!(lock(&s.manager.inner.running).is_empty(), "all running slots must be freed");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn list_account_writes_stop_file_immediately_when_stop_was_already_signalled() {
        let s = setup(AT_ONCE);
        let saw_stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let saw_stop_bg = saw_stop.clone();
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let deadline = Instant::now() + Duration::from_secs(2);
            while Instant::now() < deadline {
                if request.stop.exists() {
                    saw_stop_bg.store(true, Ordering::SeqCst);
                    return Ok(Listed::Stopped);
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Ok(Listed::Whole)
        })));

        let account = Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false };
        let task = sample_task(1, s.folder.path(), State::Downloading);
        let folder = s.folder.path().join("prestopped.zip.files");
        std::fs::create_dir_all(&folder).unwrap();
        let (_stop_tx, stop_rx) = watch::channel(true);

        let listed = s.manager.list_account(&task, account, &folder, &stop_rx).await.unwrap();
        assert_eq!(listed, Listed::Stopped);
        assert!(saw_stop.load(Ordering::SeqCst), "folder/stop must be written before select! loop");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn make_archive_stops_before_creating_folder_or_listing_when_already_stopped() {
        let s = setup(AT_ONCE);
        let lister_called = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let lister_called_bg = lister_called.clone();
        s.manager.set_lister(Some(Arc::new(move |_: &ListRequest| {
            lister_called_bg.store(true, Ordering::SeqCst);
            Ok(Listed::Whole)
        })));

        let mut task = sample_task(1, s.folder.path(), State::Downloading);
        task.path = s.folder.path().join("Downloads").join("prestopped (Instagram).zip");
        task.account = Some(Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false });
        let folder = zip_archive::folder_of(&task.path);
        let (_stop_tx, stop_rx) = watch::channel(true);

        let outcome = s.manager.make_archive(&task, false, &stop_rx).await.unwrap();
        assert_eq!(outcome, Outcome::Stopped);
        assert!(!folder.exists(), "make_archive must not create archive folder when already stopped");
        assert!(!lister_called.load(Ordering::SeqCst), "make_archive must not start listing when already stopped");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_an_archive_during_packing_stops_promptly_and_cleans_up() {
        let server = TestServer::with_files(vec![("/big.mp4".into(), body(256 * 1024))], Behaviour::default());
        let s = setup(AT_ONCE);
        s.manager.set_lister(Some(listing(&server, &[("big.mp4", "/big.mp4")], Arc::new(Mutex::new(Vec::new())))));

        let (packing_tx, packing_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let release_rx = Arc::new(Mutex::new(release_rx));
        let check_count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        *lock(&s.manager.inner.on_pack_check) = Some(Arc::new(move || {
            // 1: before file create, 2: before entry 1, 3: before first chunk (after .part is created)
            if check_count.fetch_add(1, Ordering::SeqCst) == 2 {
                let _ = packing_tx.send(());
                let _ = release_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
            }
        }));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        packing_rx.recv_timeout(Duration::from_secs(5)).expect("entered archive::pack");
        assert!(task.part_path().exists(), "partial zip must exist while packing");

        s.manager.cancel(task.id);
        let _ = release_tx.send(());

        for _ in 0..300 {
            if !lock(&s.manager.inner.running).contains_key(&task.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(!lock(&s.manager.inner.running).contains_key(&task.id), "running slot must be freed");
        assert!(s.manager.get(task.id).is_none());
        assert!(!task.part_path().exists(), "partial zip must be removed");
        assert!(!task.path.exists(), "final zip must not exist");
        assert!(!folder.exists(), "archive folder must be deleted on cancel");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_and_resuming_an_archive_during_packing_removes_part_keeps_files_and_completes() {
        let server = TestServer::with_files(
            vec![("/a.jpg".into(), b"picture".to_vec()), ("/big.mp4".into(), body(256 * 1024))],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let list_calls = Arc::new(Mutex::new(Vec::new()));
        s.manager.set_lister(Some(listing(
            &server,
            &[("a.jpg", "/a.jpg"), ("big.mp4", "/big.mp4")],
            list_calls.clone(),
        )));

        let (packing_tx, packing_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let release_rx = Arc::new(Mutex::new(release_rx));
        let check_count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        *lock(&s.manager.inner.on_pack_check) = Some(Arc::new(move || {
            if check_count.fetch_add(1, Ordering::SeqCst) == 2 {
                let _ = packing_tx.send(());
                let _ = release_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
            }
        }));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        packing_rx.recv_timeout(Duration::from_secs(5)).expect("entered archive::pack");

        s.manager.pause(task.id);
        let _ = release_tx.send(());

        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        for _ in 0..300 {
            if !lock(&s.manager.inner.running).contains_key(&task.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(!lock(&s.manager.inner.running).contains_key(&task.id), "running slot must be freed on pause");
        assert!(!task.part_path().exists(), "partial zip must be removed on pause during packing");
        assert!(folder.exists(), "archive folder must be preserved on pause");
        assert!(folder.join("a.jpg").exists(), "fetched files must remain for resume");
        assert!(folder.join("big.mp4").exists(), "fetched files must remain for resume");

        let reqs_before_resume = server.requests().len();
        let list_calls_before_resume = list_calls.lock().unwrap().len();

        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(server.requests().len(), reqs_before_resume, "resume must not re-fetch files");
        assert_eq!(list_calls.lock().unwrap().len(), list_calls_before_resume, "resume must not re-list account");
        assert_eq!(zip_names(&done.path), ["a.jpg", "big.mp4"]);
        assert!(!folder.exists(), "archive folder must be deleted once completed");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_a_paused_or_queued_archive_deletes_its_folder_immediately() {
        // 1. Paused archive: cancel deletes its folder synchronously because it is not running.
        let s = setup(AT_ONCE);
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let _ = started_tx.send(());
            while !request.stop.exists() {
                std::thread::sleep(Duration::from_millis(10));
            }
            Ok(Listed::Stopped)
        })));

        let paused = s.manager.add_archive(new_archive(&s));
        let paused_folder = zip_archive::folder_of(&paused.path);
        started_rx.recv_timeout(Duration::from_secs(3)).expect("lister started");
        s.manager.pause(paused.id);
        wait_for(&s.manager, paused.id, |st| *st == State::Paused).await;
        for _ in 0..300 {
            if !lock(&s.manager.inner.running).contains_key(&paused.id) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(paused_folder.exists(), "paused archive keeps its folder");

        s.manager.cancel(paused.id);
        assert!(!paused_folder.exists(), "cancelling a paused archive must delete its folder immediately");

        // 2. Queued archive: cancel deletes its folder synchronously because it is not running.
        let slow_server = TestServer::with_files(
            vec![("/blocker.mp4".into(), body(2_000_000))],
            Behaviour { chunk_delay: Duration::from_millis(20), ..Behaviour::default() },
        );
        let s1 = setup(1);
        let blocker = s1.manager.add(new_download(&s1, &slow_server, "blocker.mp4"));
        wait_for(&s1.manager, blocker.id, |st| *st == State::Downloading).await;

        let queued = s1.manager.add_archive(new_archive(&s1));
        assert_eq!(queued.state, State::Queued);
        let queued_folder = zip_archive::folder_of(&queued.path);
        std::fs::create_dir_all(&queued_folder).unwrap();
        std::fs::write(queued_folder.join("leftover.jpg"), b"data").unwrap();

        s1.manager.cancel(queued.id);
        assert!(!queued_folder.exists(), "cancelling a queued archive must delete its folder immediately");
        s1.manager.cancel(blocker.id);
    }

    async fn wait_not_running(manager: &Manager, id: u64) {
        for _ in 0..400 {
            if !lock(&manager.inner.running).contains_key(&id) {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("task {id} still running after wait");
    }

    fn path_request_count(server: &TestServer, path: &str) -> usize {
        let needle = format!("get {} ", path.to_lowercase());
        server.requests().iter().filter(|r| r.starts_with(&needle)).count()
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_and_resuming_an_archive_mid_fetch_reuses_list_skips_done_and_accumulates_bytes() {
        use crate::download::testserver::PathHook;
        use std::sync::atomic::AtomicBool;

        let a_bytes = body(1_024);
        let b_bytes = body(2_048);
        let c_bytes = body(512);
        let (entered_b_tx, entered_b_rx) = std::sync::mpsc::channel();
        let (release_b_tx, release_b_rx) = std::sync::mpsc::channel();
        let release_b_rx = Arc::new(Mutex::new(release_b_rx));
        let gated_once = Arc::new(AtomicBool::new(false));
        let behaviour = Behaviour {
            on_path: HashMap::from([(
                "/b.mp4".into(),
                PathHook::new(move |_| {
                    if !gated_once.swap(true, Ordering::SeqCst) {
                        let _ = entered_b_tx.send(());
                        let _ = release_b_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
                    }
                }),
            )]),
            ..Behaviour::default()
        };
        let server = TestServer::with_files(
            vec![
                ("/a.jpg".into(), a_bytes.clone()),
                ("/b.mp4".into(), b_bytes.clone()),
                ("/c.jpg".into(), c_bytes.clone()),
            ],
            behaviour,
        );
        let s = setup(AT_ONCE);
        let list_calls = Arc::new(Mutex::new(Vec::new()));
        s.manager.set_lister(Some(listing(
            &server,
            &[("a.jpg", "/a.jpg"), ("b.mp4", "/b.mp4"), ("c.jpg", "/c.jpg")],
            list_calls.clone(),
        )));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        entered_b_rx.recv_timeout(Duration::from_secs(5)).expect("reached second entry /b.mp4");
        assert!(folder.join(zip_archive::LIST).exists(), "list.jsonl must exist before fetch");
        assert!(folder.join("a.jpg").exists(), "first entry must already be fetched whole");

        s.manager.pause(task.id);
        let _ = release_b_tx.send(());
        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(list_calls.lock().unwrap().len(), 1);
        assert_eq!(path_request_count(&server, "/a.jpg"), 1);
        assert_eq!(path_request_count(&server, "/c.jpg"), 0);
        s.events.lock().unwrap().clear();

        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(list_calls.lock().unwrap().len(), 1, "resume must reuse existing list.jsonl");
        assert_eq!(path_request_count(&server, "/a.jpg"), 1, "completed entry must be skipped via archive::is_done");
        assert_eq!(path_request_count(&server, "/c.jpg"), 1);
        assert_eq!(zip_names(&done.path), ["a.jpg", "b.mp4", "c.jpg"]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut got_a = Vec::new();
        let mut got_b = Vec::new();
        let mut got_c = Vec::new();
        zip.by_name("a.jpg").unwrap().read_to_end(&mut got_a).unwrap();
        zip.by_name("b.mp4").unwrap().read_to_end(&mut got_b).unwrap();
        zip.by_name("c.jpg").unwrap().read_to_end(&mut got_c).unwrap();
        assert_eq!(got_a, a_bytes);
        assert_eq!(got_b, b_bytes);
        assert_eq!(got_c, c_bytes);
        assert!(!folder.exists(), "archive folder must be removed on completion");

        let progress_after_resume: Vec<(u64, Option<u64>)> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::Progress { id, done, total, .. } if *id == task.id => Some((*done, *total)),
                _ => None,
            })
            .collect();
        let a_len = a_bytes.len() as u64;
        let ab_len = (a_bytes.len() + b_bytes.len()) as u64;
        let abc_len = (a_bytes.len() + b_bytes.len() + c_bytes.len()) as u64;
        assert!(
            progress_after_resume.iter().any(|&(d, t)| d >= a_len && t == Some(ab_len)),
            "resumed fetch of b.mp4 must accumulate before=a.jpg bytes: {progress_after_resume:?}"
        );
        assert!(
            progress_after_resume.iter().any(|&(d, t)| d >= ab_len && t == Some(abc_len)),
            "subsequent fetch of c.jpg must accumulate before=a.jpg+b.mp4 bytes: {progress_after_resume:?}"
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn restarting_manager_restores_downloading_archive_paused_and_resumes_from_disk() {
        let a_bytes = b"already fetched picture".to_vec();
        let c_bytes = b"remaining video payload".to_vec();
        let server = TestServer::with_files(
            vec![
                ("/a.jpg".into(), a_bytes.clone()),
                ("/gone.jpg".into(), b"should not be requested".to_vec()),
                ("/c.jpg".into(), c_bytes.clone()),
            ],
            Behaviour::default(),
        );
        let dir = tempfile::tempdir().unwrap();
        let store = dir.path().join("data").join("downloads.json");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        let zip_path = dir.path().join("Downloads").join("someone (Instagram).zip");
        let folder = zip_archive::folder_of(&zip_path);
        std::fs::create_dir_all(&folder).unwrap();

        let lines = [
            serde_json::json!({"name": "a.jpg", "url": server.url("/a.jpg")}).to_string(),
            serde_json::json!({"name": "gone.jpg", "url": server.url("/gone.jpg")}).to_string(),
            serde_json::json!({"name": "c.jpg", "url": server.url("/c.jpg")}).to_string(),
        ];
        std::fs::write(folder.join(zip_archive::LIST), lines.join("\n")).unwrap();
        std::fs::write(folder.join("a.jpg"), &a_bytes).unwrap();
        std::fs::write(folder.join(format!("gone.jpg{}", zip_archive::LEFT_OUT)), b"").unwrap();

        let persisted = Task {
            id: 42,
            title: "@someone · Instagram posts".into(),
            page_url: "https://www.instagram.com/someone/".into(),
            lookup_from: None,
            choice: "All posts".into(),
            kind: Kind::Archive,
            path: zip_path.clone(),
            source: Source { url: "https://www.instagram.com/someone/".into(), ..Source::default() },
            thumbnail: None,
            group: None,
            state: State::Downloading,
            done: a_bytes.len() as u64,
            total: None,
            added: 1,
            ended: None,
            sound: None,
            step: None,
            account: Some(Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false }),
            archive: None,
            subtitles: None,
            deferred: None,
        };
        std::fs::write(&store, serde_json::to_vec_pretty(&[persisted]).unwrap()).unwrap();

        let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
        let list_calls = Arc::new(Mutex::new(Vec::new()));
        manager.set_lister(Some(listing(&server, &[], list_calls.clone())));

        let restored = manager.get(42).expect("persisted archive must reload");
        assert_eq!(restored.state, State::Paused, "persisted Downloading archive must reload as Paused");

        manager.resume(42);
        let done = wait_for(&manager, 42, |st| *st == State::Completed).await;

        assert!(list_calls.lock().unwrap().is_empty(), "restart recovery must not re-list when list.jsonl exists");
        assert_eq!(path_request_count(&server, "/a.jpg"), 0, "already fetched file must not be re-fetched");
        assert_eq!(path_request_count(&server, "/gone.jpg"), 0, ".gone marker must be skipped");
        assert_eq!(path_request_count(&server, "/c.jpg"), 1, "only remaining entry must be fetched");
        assert_eq!(zip_names(&done.path), ["a.jpg", "c.jpg", zip_archive::NOT_SAVED_NOTE]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut note = String::new();
        zip.by_name(zip_archive::NOT_SAVED_NOTE).unwrap().read_to_string(&mut note).unwrap();
        assert!(note.contains("gone.jpg"), "{note}");
        assert!(!folder.exists(), "archive folder must be deleted once packed");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_entry_retries_transient_429_and_503_and_completes() {
        let rate_bytes = b"rate limited then ok".to_vec();
        let unavail_bytes = b"503 then ok".to_vec();
        let behaviour = Behaviour {
            path_status: HashMap::from([("/rate.jpg".into(), (429, Some(2))), ("/unavail.jpg".into(), (503, Some(1)))]),
            ..Behaviour::default()
        };
        let server = TestServer::with_files(
            vec![("/rate.jpg".into(), rate_bytes.clone()), ("/unavail.jpg".into(), unavail_bytes.clone())],
            behaviour,
        );
        let s = setup(AT_ONCE);
        s.manager.set_archive_retry_waits(vec![Duration::ZERO; 3]);
        s.manager.set_lister(Some(listing(
            &server,
            &[("rate.jpg", "/rate.jpg"), ("unavail.jpg", "/unavail.jpg")],
            Arc::new(Mutex::new(Vec::new())),
        )));

        let task = s.manager.add_archive(new_archive(&s));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(path_request_count(&server, "/rate.jpg"), 3, "two 429s then 200");
        assert_eq!(path_request_count(&server, "/unavail.jpg"), 2, "one 503 then 200");
        assert_eq!(zip_names(&done.path), ["rate.jpg", "unavail.jpg"]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut got_rate = Vec::new();
        let mut got_unavail = Vec::new();
        zip.by_name("rate.jpg").unwrap().read_to_end(&mut got_rate).unwrap();
        zip.by_name("unavail.jpg").unwrap().read_to_end(&mut got_unavail).unwrap();
        assert_eq!(got_rate, rate_bytes);
        assert_eq!(got_unavail, unavail_bytes);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_entry_exhausted_5xx_fails_and_retry_recovers_without_refetching_done_entries() {
        let ok_bytes = b"already saved".to_vec();
        let flaky_bytes = b"recovered on retry".to_vec();
        // 4 archive attempts (initial + 3 retries) x 3 http::fetch attempts (initial + 2 retries) = 12 failures
        // with 503; 13th request (after Manager::retry) succeeds.
        let behaviour =
            Behaviour { path_status: HashMap::from([("/flaky.jpg".into(), (503, Some(12)))]), ..Behaviour::default() };
        let server = TestServer::with_files(
            vec![("/ok.jpg".into(), ok_bytes.clone()), ("/flaky.jpg".into(), flaky_bytes.clone())],
            behaviour,
        );
        let s = setup(AT_ONCE);
        s.manager.set_archive_retry_waits(vec![Duration::ZERO; 3]);
        s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);
        let list_calls = Arc::new(Mutex::new(Vec::new()));
        s.manager.set_lister(Some(listing(
            &server,
            &[("ok.jpg", "/ok.jpg"), ("flaky.jpg", "/flaky.jpg")],
            list_calls.clone(),
        )));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(failed.state, State::Failed(DownloadError::Http(503)));
        assert!(TaskView::from(&failed).retryable);
        assert_eq!(path_request_count(&server, "/ok.jpg"), 1);
        assert_eq!(path_request_count(&server, "/flaky.jpg"), 12, "4 archive attempts x 3 http::fetch attempts");
        assert!(folder.join("ok.jpg").exists(), "completed entry must stay on disk for retry");
        assert!(
            !folder.join(format!("flaky.jpg{}", zip_archive::LEFT_OUT)).exists(),
            "exhausted 5xx must fail archive instead of writing .gone"
        );

        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(list_calls.lock().unwrap().len(), 1, "retry must reuse list.jsonl");
        assert_eq!(path_request_count(&server, "/ok.jpg"), 1, "retry must not re-fetch ok.jpg");
        assert_eq!(path_request_count(&server, "/flaky.jpg"), 13, "retry fetches flaky.jpg once and succeeds");
        assert_eq!(zip_names(&done.path), ["ok.jpg", "flaky.jpg"]);
        assert!(!folder.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_entry_exhausted_418_writes_gone_marker_and_completes() {
        let behaviour =
            Behaviour { path_status: HashMap::from([("/teapot.jpg".into(), (418, None))]), ..Behaviour::default() };
        let server = TestServer::with_files(
            vec![("/ok.jpg".into(), b"picture".to_vec()), ("/teapot.jpg".into(), b"unused".to_vec())],
            behaviour,
        );
        let s = setup(AT_ONCE);
        s.manager.set_archive_retry_waits(vec![Duration::ZERO; 3]);
        s.manager.set_lister(Some(listing(
            &server,
            &[("ok.jpg", "/ok.jpg"), ("teapot.jpg", "/teapot.jpg")],
            Arc::new(Mutex::new(Vec::new())),
        )));

        let task = s.manager.add_archive(new_archive(&s));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(path_request_count(&server, "/teapot.jpg"), 4, "initial attempt + 3 retries before .gone");
        assert_eq!(zip_names(&done.path), ["ok.jpg", zip_archive::NOT_SAVED_NOTE]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut note = String::new();
        zip.by_name(zip_archive::NOT_SAVED_NOTE).unwrap().read_to_string(&mut note).unwrap();
        assert!(note.contains("teapot.jpg"), "{note}");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_an_archive_during_retry_backoff_stops_immediately_and_resumes() {
        let behaviour =
            Behaviour { path_status: HashMap::from([("/retry.jpg".into(), (503, Some(1)))]), ..Behaviour::default() };
        let server = TestServer::with_files(vec![("/retry.jpg".into(), b"after backoff".to_vec())], behaviour);
        let s = setup(AT_ONCE);
        s.manager.set_http_retry_waits(vec![]);
        s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
        s.manager.set_lister(Some(listing(&server, &[("retry.jpg", "/retry.jpg")], Arc::new(Mutex::new(Vec::new())))));

        let task = s.manager.add_archive(new_archive(&s));
        tokio::time::timeout(Duration::from_secs(10), s.manager.wait_for_archive_backoff())
            .await
            .expect("worker entered retry backoff after 503");

        s.manager.pause(task.id);
        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(s.manager.archive_backoff_entered(), 1, "worker must have entered retry backoff");
        assert_eq!(
            s.manager.archive_backoff_completed(),
            0,
            "pause must cancel 30s backoff via stop.wait_for before sleep completes"
        );
        assert_eq!(path_request_count(&server, "/retry.jpg"), 1, "must not retry after backoff pause");

        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(path_request_count(&server, "/retry.jpg"), 2);
        assert_eq!(zip_names(&done.path), ["retry.jpg"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_entry_cant_write_fails_immediately_without_retrying() {
        let server = TestServer::with_files(vec![("/blocked.jpg".into(), body(16 * 1024))], Behaviour::default());
        let s = setup(AT_ONCE);
        // Long retry wait ensures any retry attempt would noticeably stall the test.
        s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
        let url = server.url("/blocked.jpg");
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            std::fs::write(&request.list, serde_json::json!({"name": "blocked.jpg", "url": url}).to_string()).unwrap();
            // Blocking entry.part with a directory triggers DownloadError::CantWrite cross-platform.
            let folder = request.list.parent().unwrap();
            std::fs::create_dir_all(folder.join("blocked.jpg.part")).unwrap();
            Ok(Listed::Whole)
        })));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
        assert_eq!(s.manager.archive_backoff_entered(), 0, "CantWrite must fail immediately without backoff");
        assert_eq!(path_request_count(&server, "/blocked.jpg"), 1, "CantWrite must not retry");
        assert!(!folder.join(format!("blocked.jpg{}", zip_archive::LEFT_OUT)).exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_pack_failure_keeps_fetched_files_and_retry_packs_without_refetching() {
        let a_bytes = b"picture payload".to_vec();
        let b_bytes = b"video payload".to_vec();
        let server = TestServer::with_files(
            vec![("/a.jpg".into(), a_bytes.clone()), ("/b.mp4".into(), b_bytes.clone())],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let list_calls = Arc::new(Mutex::new(Vec::new()));
        let calls_bg = list_calls.clone();
        let lines = [
            serde_json::json!({"name": "a.jpg", "url": server.url("/a.jpg")}).to_string(),
            serde_json::json!({"name": "b.mp4", "url": server.url("/b.mp4")}).to_string(),
        ];
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            calls_bg.lock().unwrap().push(request.account.clone());
            std::fs::write(&request.list, lines.join("\n")).unwrap();
            // Block task.part_path() (<zip>.part) with a directory after add_archive chose the name,
            // so archive::pack returns DownloadError::CantWrite cross-platform.
            let folder = request.list.parent().unwrap();
            let folder_name = folder.file_name().unwrap().to_str().unwrap();
            let zip_name = folder_name.strip_suffix(".files").unwrap();
            let part_path = folder.with_file_name(format!("{zip_name}.part"));
            std::fs::create_dir_all(part_path).unwrap();
            Ok(Listed::Whole)
        })));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
        assert!(task.part_path().is_dir(), "blocking directory at task.part_path() caused pack failure");
        assert!(folder.exists(), "archive folder must remain intact after pack failure");
        assert!(folder.join("a.jpg").exists(), "fetched files must remain intact after pack failure");
        assert!(folder.join("b.mp4").exists(), "fetched files must remain intact after pack failure");
        assert_eq!(list_calls.lock().unwrap().len(), 1);
        let reqs_before_retry = server.requests().len();
        assert_eq!(reqs_before_retry, 2);

        std::fs::remove_dir(task.part_path()).unwrap();
        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(list_calls.lock().unwrap().len(), 1, "retry after pack failure must not re-list");
        assert_eq!(server.requests().len(), reqs_before_retry, "retry after pack failure must not re-fetch");
        assert_eq!(zip_names(&done.path), ["a.jpg", "b.mp4"]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut got_a = Vec::new();
        let mut got_b = Vec::new();
        zip.by_name("a.jpg").unwrap().read_to_end(&mut got_a).unwrap();
        zip.by_name("b.mp4").unwrap().read_to_end(&mut got_b).unwrap();
        assert_eq!(got_a, a_bytes);
        assert_eq!(got_b, b_bytes);
        assert!(!folder.exists(), "archive folder must be removed once packed");
    }

    const GOOGLEVIDEO_HOST: &str = "rr1---sn-test.googlevideo.com";

    fn piece_content() -> Vec<u8> {
        let len = (pieces::PIECE + 4096) as usize;
        let mut data = vec![0x5au8; len];
        data[0] = 0x11;
        data[pieces::PIECE as usize - 1] = 0x22;
        data[pieces::PIECE as usize..].fill(0xa5);
        data
    }

    fn setup_for_googlevideo(server: &TestServer) -> Setup {
        let folder = tempfile::tempdir().unwrap();
        let events = Arc::new(Mutex::new(Vec::new()));
        let seen = events.clone();
        let client = Client::builder()
            .resolve(GOOGLEVIDEO_HOST, std::net::SocketAddr::from(([127, 0, 0, 1], server.port())))
            .build()
            .unwrap();
        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            client,
            Handle::current(),
            Box::new(move |e| seen.lock().unwrap().push(e)),
            AT_ONCE,
        );
        Setup { manager, events, folder }
    }

    fn googlevideo_download(setup: &Setup, server: &TestServer, name: &str, total: u64) -> NewDownload {
        let mut new = new_download(setup, server, name);
        new.source.url = format!("http://{GOOGLEVIDEO_HOST}:{}/videoplayback", server.port());
        new.source.exact_size = Some(total);
        new
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn googlevideo_pieces_first_start_completes_and_removes_piece_log() {
        let content = piece_content();
        let total = content.len() as u64;
        let server = TestServer::start(content.clone(), Behaviour::default());
        let s = setup_for_googlevideo(&server);

        let task = s.manager.add(googlevideo_download(&s, &server, "Clip.mp4", total));
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(!task.part_path().exists());
        assert!(!pieces::log_path(&task.part_path()).exists());
        let mut asked: Vec<String> = server
            .requests()
            .iter()
            .filter_map(|r| r.lines().find(|l| l.starts_with("range:")).map(String::from))
            .collect();
        asked.sort();
        assert_eq!(
            asked,
            [format!("range: bytes=0-{}", pieces::PIECE - 1), format!("range: bytes={}-{}", pieces::PIECE, total - 1),]
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn googlevideo_pieces_resume_with_stale_log_prunes_before_resizing_and_completes() {
        use crate::download::testserver::PathHook;
        use std::sync::atomic::AtomicUsize;

        let content = piece_content();
        let total = content.len() as u64;
        let (hit0_tx, hit0_rx) = std::sync::mpsc::channel();
        let (release0_tx, release0_rx) = std::sync::mpsc::channel();
        let release0_rx = Arc::new(Mutex::new(release0_rx));
        let (hit1_tx, hit1_rx) = std::sync::mpsc::channel();
        let (release1_tx, release1_rx) = std::sync::mpsc::channel();
        let release1_rx = Arc::new(Mutex::new(release1_rx));
        let hits = Arc::new(AtomicUsize::new(0));
        let behaviour = Behaviour {
            // Hold hit 0 (initial start) and hit 1 (first resume after set_len(total)) so we can pause cleanly.
            on_path: HashMap::from([(
                "/videoplayback".into(),
                PathHook::new(move |_| match hits.fetch_add(1, Ordering::SeqCst) {
                    0 => {
                        let _ = hit0_tx.send(());
                        let _ = release0_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
                    }
                    1 => {
                        let _ = hit1_tx.send(());
                        let _ = release1_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
                    }
                    _ => {}
                }),
            )]),
            ..Behaviour::default()
        };
        let server = TestServer::start(content.clone(), behaviour);
        let s = setup_for_googlevideo(&server);

        let task = s.manager.add(googlevideo_download(&s, &server, "Resume.mp4", total));
        hit0_rx.recv_timeout(Duration::from_secs(5)).expect("first request reached server");
        s.manager.pause(task.id);
        let _ = release0_tx.send(());
        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        wait_not_running(&s.manager, task.id).await;

        // Replace .part with only piece 0 while <part>.pieces stales piece 1.
        let part = task.part_path();
        let log = pieces::log_path(&part);
        std::fs::write(&part, &content[..pieces::PIECE as usize]).unwrap();
        std::fs::write(&log, "0\n1\n").unwrap();

        // First resume prunes stale piece 1 and calls set_len(total); pause while piece 1 is in flight.
        s.manager.resume(task.id);
        hit1_rx.recv_timeout(Duration::from_secs(5)).expect("resumed request for piece 1 reached server");
        s.manager.pause(task.id);
        let _ = release1_tx.send(());
        wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(std::fs::metadata(&part).unwrap().len(), total);
        assert_eq!(
            pieces::logged_pieces(&std::fs::read_to_string(&log).unwrap()),
            std::collections::BTreeSet::from([0]),
            "stale piece 1 must be pruned from <part>.pieces before set_len(total)"
        );

        // Second resume fetches piece 1 and completes with exact bytes.
        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(!log.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn googlevideo_pieces_retry_with_stale_log_prunes_before_resizing_and_completes() {
        let content = piece_content();
        let total = content.len() as u64;
        // Piece 1 returns 403 on the first two attempts (initial run + first retry), then succeeds on second retry.
        let server = TestServer::start(
            content.clone(),
            Behaviour {
                range_status: HashMap::from([(pieces::PIECE as usize, (403, Some(2)))]),
                ..Behaviour::default()
            },
        );
        let s = setup_for_googlevideo(&server);

        let task = s.manager.add(googlevideo_download(&s, &server, "Retry.mp4", total));
        let failed = wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::Http(403))).await;
        wait_not_running(&s.manager, task.id).await;
        assert_eq!(failed.state, State::Failed(DownloadError::Http(403)));

        // Shorten .part to piece 0 and inject a stale piece 1 entry into <part>.pieces.
        let part = task.part_path();
        let log = pieces::log_path(&part);
        std::fs::write(&part, &content[..pieces::PIECE as usize]).unwrap();
        std::fs::write(&log, "0\n1\n").unwrap();

        // First retry (Try again) prunes stale piece 1 before set_len(total), then fails on the second 403.
        s.manager.retry(task.id);
        wait_for(&s.manager, task.id, |st| *st == State::Downloading).await;
        wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::Http(403))).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(std::fs::metadata(&part).unwrap().len(), total);
        assert_eq!(
            pieces::logged_pieces(&std::fs::read_to_string(&log).unwrap()),
            std::collections::BTreeSet::from([0]),
            "retry must prune stale piece 1 before resizing .part"
        );

        // Second retry succeeds and produces exact bytes without zero-filled gaps.
        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(!log.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn googlevideo_pieces_restored_after_restart_prunes_stale_log_and_completes() {
        let content = piece_content();
        let total = content.len() as u64;
        // Piece 0 fails with 403 on the first attempt after restart, then succeeds on retry.
        let server = TestServer::start(
            content.clone(),
            Behaviour { range_status: HashMap::from([(0usize, (403, Some(1)))]), ..Behaviour::default() },
        );
        let s = setup_for_googlevideo(&server);
        let store = s.folder.path().join("data").join("downloads.json");

        // Add task and immediately wait for initial 403 failure (which persists the task to downloads.json).
        let task = s.manager.add(googlevideo_download(&s, &server, "Restart.mp4", total));
        wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::Http(403))).await;
        wait_not_running(&s.manager, task.id).await;

        let part = task.part_path();
        let log = pieces::log_path(&part);
        // Simulate a restarted app where .part is missing while <part>.pieces still lists stale pieces 0 and 1.
        let _ = std::fs::remove_file(&part);
        std::fs::create_dir_all(part.parent().unwrap()).unwrap();
        std::fs::write(&log, "0\n1\n").unwrap();

        // Start a fresh server that fails piece 0 once after restart so we verify pruning before set_len(total).
        let server2 = TestServer::start(
            content.clone(),
            Behaviour { range_status: HashMap::from([(0usize, (403, Some(1)))]), ..Behaviour::default() },
        );
        let saved_json = std::fs::read_to_string(&store).unwrap().replace(
            &format!("{GOOGLEVIDEO_HOST}:{}", server.port()),
            &format!("{GOOGLEVIDEO_HOST}:{}", server2.port()),
        );
        std::fs::write(&store, saved_json).unwrap();
        let client2 = Client::builder()
            .resolve(GOOGLEVIDEO_HOST, std::net::SocketAddr::from(([127, 0, 0, 1], server2.port())))
            .build()
            .unwrap();
        let reopened = Manager::with_limit(store, client2, Handle::current(), Box::new(|_| {}), AT_ONCE);

        reopened.retry(task.id);
        wait_for(&reopened, task.id, |st| *st == State::Downloading).await;
        wait_for(&reopened, task.id, |st| *st == State::Failed(DownloadError::Http(403))).await;
        wait_not_running(&reopened, task.id).await;

        assert_eq!(std::fs::metadata(&part).unwrap().len(), total);
        // Piece 0 failed with 403, so it must NOT be logged; piece 1 may have completed in parallel and if so its bytes are real.
        let logged = pieces::logged_pieces(&std::fs::read_to_string(&log).unwrap());
        assert!(!logged.contains(&0), "stale piece 0 must have been pruned before set_len(total)");

        reopened.retry(task.id);
        let done = wait_for(&reopened, task.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(!log.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_syncs_packed_zip_before_finish_on_all_entry_paths() {
        use std::sync::atomic::AtomicUsize;

        let install_sync_probe = |manager: &Manager, zip_path: PathBuf| -> Arc<AtomicUsize> {
            let sync_calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = sync_calls.clone();
            let part_path = PathBuf::from(format!("{}.part", zip_path.display()));
            let folder = zip_archive::folder_of(&zip_path);
            *lock(&manager.inner.on_pack_sync) = Some(Arc::new(move |file| {
                calls_bg.fetch_add(1, Ordering::SeqCst);
                assert!(part_path.exists(), "partial ZIP must exist when sync_all() runs");
                assert!(!zip_path.exists(), "sync_all() must run before finish_file renames .part to .zip");
                assert!(folder.exists(), "sync_all() must run before delete_leftovers removes .files");
                // The flushed .part file must already be a readable ZIP before sync_all() runs.
                let zip = zip::ZipArchive::new(std::fs::File::open(&part_path).unwrap()).unwrap();
                assert!(!zip.is_empty(), "flushed .part ZIP must contain entries before sync_all()");
                file.sync_all()
            }));
            sync_calls
        };

        // 1. First start (add_archive).
        {
            let server = TestServer::with_files(vec![("/a.jpg".into(), b"first start".to_vec())], Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_lister(Some(listing(&server, &[("a.jpg", "/a.jpg")], Arc::new(Mutex::new(Vec::new())))));
            let expected_zip = s.folder.path().join("Downloads").join("someone (Instagram).zip");
            let sync_calls = install_sync_probe(&s.manager, expected_zip);

            let task = s.manager.add_archive(new_archive(&s));
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(sync_calls.load(Ordering::SeqCst), 1, "first start must sync packed ZIP once");
            assert_eq!(zip_names(&done.path), ["a.jpg"]);
            assert!(!zip_archive::folder_of(&done.path).exists());
        }

        // 2. Resume after pause (pause during packing, then resume).
        {
            let server = TestServer::with_files(vec![("/big.mp4".into(), body(256 * 1024))], Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_lister(Some(listing(&server, &[("big.mp4", "/big.mp4")], Arc::new(Mutex::new(Vec::new())))));
            let expected_zip = s.folder.path().join("Downloads").join("someone (Instagram).zip");
            let sync_calls = install_sync_probe(&s.manager, expected_zip);

            let (packing_tx, packing_rx) = std::sync::mpsc::channel();
            let (release_tx, release_rx) = std::sync::mpsc::channel();
            let release_rx = Arc::new(Mutex::new(release_rx));
            let check_count = Arc::new(AtomicUsize::new(0));
            *lock(&s.manager.inner.on_pack_check) = Some(Arc::new(move || {
                if check_count.fetch_add(1, Ordering::SeqCst) == 2 {
                    let _ = packing_tx.send(());
                    let _ = release_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
                }
            }));

            let task = s.manager.add_archive(new_archive(&s));
            packing_rx.recv_timeout(Duration::from_secs(5)).expect("entered archive::pack");
            s.manager.pause(task.id);
            let _ = release_tx.send(());
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;
            assert_eq!(sync_calls.load(Ordering::SeqCst), 0, "paused pack must not call sync_all()");

            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(sync_calls.load(Ordering::SeqCst), 1, "resume must sync packed ZIP once");
            assert_eq!(zip_names(&done.path), ["big.mp4"]);
            assert!(!zip_archive::folder_of(&done.path).exists());
        }

        // 3. Try again after failure (fetch failure then retry).
        {
            let behaviour = Behaviour {
                path_status: HashMap::from([("/flaky.jpg".into(), (503, Some(12)))]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(vec![("/flaky.jpg".into(), b"recovered".to_vec())], behaviour);
            let s = setup(AT_ONCE);
            s.manager.set_archive_retry_waits(vec![Duration::ZERO; 3]);
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);
            s.manager.set_lister(Some(listing(
                &server,
                &[("flaky.jpg", "/flaky.jpg")],
                Arc::new(Mutex::new(Vec::new())),
            )));
            let expected_zip = s.folder.path().join("Downloads").join("someone (Instagram).zip");
            let sync_calls = install_sync_probe(&s.manager, expected_zip);

            let task = s.manager.add_archive(new_archive(&s));
            wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;
            assert_eq!(sync_calls.load(Ordering::SeqCst), 0);

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(sync_calls.load(Ordering::SeqCst), 1, "retry must sync packed ZIP once");
            assert_eq!(zip_names(&done.path), ["flaky.jpg"]);
            assert!(!zip_archive::folder_of(&done.path).exists());
        }

        // 4. Restored after restart (Manager::with_limit then resume).
        {
            let a_bytes = b"restored from disk".to_vec();
            let server = TestServer::with_files(vec![("/a.jpg".into(), a_bytes.clone())], Behaviour::default());
            let dir = tempfile::tempdir().unwrap();
            let store = dir.path().join("data").join("downloads.json");
            std::fs::create_dir_all(store.parent().unwrap()).unwrap();
            let zip_path = dir.path().join("Downloads").join("someone (Instagram).zip");
            let folder = zip_archive::folder_of(&zip_path);
            std::fs::create_dir_all(&folder).unwrap();
            std::fs::write(
                folder.join(zip_archive::LIST),
                serde_json::json!({"name": "a.jpg", "url": server.url("/a.jpg")}).to_string(),
            )
            .unwrap();
            std::fs::write(folder.join("a.jpg"), &a_bytes).unwrap();

            let persisted = Task {
                id: 77,
                title: "@someone · Instagram posts".into(),
                page_url: "https://www.instagram.com/someone/".into(),
                lookup_from: None,
                choice: "All posts".into(),
                kind: Kind::Archive,
                path: zip_path.clone(),
                source: Source { url: "https://www.instagram.com/someone/".into(), ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Downloading,
                done: a_bytes.len() as u64,
                total: None,
                added: 1,
                ended: None,
                sound: None,
                step: None,
                account: Some(Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false }),
                archive: None,
                subtitles: None,
                deferred: None,
            };
            std::fs::write(&store, serde_json::to_vec_pretty(&[persisted]).unwrap()).unwrap();

            let manager = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
            manager.set_lister(Some(listing(&server, &[], Arc::new(Mutex::new(Vec::new())))));
            let sync_calls = install_sync_probe(&manager, zip_path);

            assert_eq!(manager.get(77).unwrap().state, State::Paused);
            manager.resume(77);
            let done = wait_for(&manager, 77, |st| *st == State::Completed).await;
            assert_eq!(sync_calls.load(Ordering::SeqCst), 1, "restored archive resume must sync packed ZIP once");
            assert_eq!(zip_names(&done.path), ["a.jpg"]);
            assert!(!folder.exists());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_sync_failure_removes_part_keeps_files_and_retry_succeeds_without_refetching() {
        use std::sync::atomic::{AtomicBool, AtomicUsize};

        let a_bytes = b"picture payload".to_vec();
        let b_bytes = b"video payload".to_vec();
        let server = TestServer::with_files(
            vec![("/a.jpg".into(), a_bytes.clone()), ("/b.mp4".into(), b_bytes.clone())],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let list_calls = Arc::new(Mutex::new(Vec::new()));
        s.manager.set_lister(Some(listing(&server, &[("a.jpg", "/a.jpg"), ("b.mp4", "/b.mp4")], list_calls.clone())));

        let fail_sync = Arc::new(AtomicBool::new(true));
        let sync_attempts = Arc::new(AtomicUsize::new(0));
        let fail_bg = fail_sync.clone();
        let attempts_bg = sync_attempts.clone();
        let expected_zip = s.folder.path().join("Downloads").join("someone (Instagram).zip");
        let expected_part = PathBuf::from(format!("{}.part", expected_zip.display()));
        let expected_folder = zip_archive::folder_of(&expected_zip);
        *lock(&s.manager.inner.on_pack_sync) = Some(Arc::new(move |file| {
            attempts_bg.fetch_add(1, Ordering::SeqCst);
            assert!(expected_part.exists(), ".part file must exist when sync_all() runs");
            assert!(!expected_zip.exists(), "final ZIP must not exist before sync_all() succeeds");
            assert!(expected_folder.exists(), "archive folder must still exist when sync_all() runs");
            if fail_bg.load(Ordering::SeqCst) {
                return Err(std::io::Error::new(std::io::ErrorKind::StorageFull, "disk full"));
            }
            file.sync_all()
        }));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        wait_not_running(&s.manager, task.id).await;

        assert_eq!(failed.state, State::Failed(DownloadError::StorageFull));
        assert_eq!(sync_attempts.load(Ordering::SeqCst), 1);
        assert!(!task.part_path().exists(), "make_archive must remove .part after sync failure");
        assert!(!task.path.exists(), "final ZIP must not exist after sync failure");
        assert!(folder.exists(), "archive folder must be preserved after sync failure");
        assert!(folder.join("a.jpg").exists(), "fetched files must remain intact after sync failure");
        assert!(folder.join("b.mp4").exists(), "fetched files must remain intact after sync failure");
        assert_eq!(list_calls.lock().unwrap().len(), 1);
        let reqs_before_retry = server.requests().len();
        assert_eq!(reqs_before_retry, 2);

        fail_sync.store(false, Ordering::SeqCst);
        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(sync_attempts.load(Ordering::SeqCst), 2, "retry must call sync_all() again");
        assert_eq!(list_calls.lock().unwrap().len(), 1, "retry after sync failure must not re-list");
        assert_eq!(server.requests().len(), reqs_before_retry, "retry after sync failure must not re-fetch");
        assert_eq!(zip_names(&done.path), ["a.jpg", "b.mp4"]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut got_a = Vec::new();
        let mut got_b = Vec::new();
        zip.by_name("a.jpg").unwrap().read_to_end(&mut got_a).unwrap();
        zip.by_name("b.mp4").unwrap().read_to_end(&mut got_b).unwrap();
        assert_eq!(got_a, a_bytes);
        assert_eq!(got_b, b_bytes);
        assert!(!folder.exists(), "archive folder must be removed once synced and completed");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn http_fetch_retries_5xx_and_multi_drop_progress_across_all_entry_paths() {
        let content = body(200_000);

        // 1. First start: transient 503s followed by 4 drops with forward progress recover and complete.
        {
            let server = TestServer::start(
                content.clone(),
                Behaviour {
                    path_status: HashMap::from([("/file".into(), (503, Some(2)))]),
                    path_cut_after: HashMap::from([("/file".into(), (40_000, Some(4)))]),
                    ..Behaviour::default()
                },
            );
            let s = setup(AT_ONCE);
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let task = s.manager.add(new_download(&s, &server, "First start.m4a"));
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert_eq!(server.requests().len(), 7, "two 503s + four drops with progress + final request");
        }

        // 2. Pause and resume: resumes through transient 503 and multiple drops with forward progress.
        {
            let server = TestServer::start(
                content.clone(),
                Behaviour {
                    chunk_delay: Duration::from_millis(15),
                    path_status: HashMap::from([("/resume".into(), (503, Some(2)))]),
                    path_cut_after: HashMap::from([("/resume".into(), (32_000, Some(3)))]),
                    ..Behaviour::default()
                },
            );
            let s = setup(AT_ONCE);
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let mut dl = new_download(&s, &server, "Pause resume.m4a");
            dl.source.url = server.url("/file");
            let task = s.manager.add(dl);
            wait_for(&s.manager, task.id, |st| *st == State::Downloading).await;
            for _ in 0..200 {
                if s.manager.get(task.id).is_some_and(|t| t.done > 0) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            s.manager.pause(task.id);
            let paused = wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;
            assert!(paused.part_path().exists());

            // Switch the task's URL to the flaky /resume path to exercise 5xx + multi-drop after resume.
            {
                let mut tasks = lock(&s.manager.inner.tasks);
                tasks.iter_mut().find(|t| t.id == task.id).unwrap().source.url = server.url("/resume");
            }
            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert!(path_request_count(&server, "/resume") >= 6, "two 503s + three drops + finish");
        }

        // 3. Try again after failure: exhausted 503 preserves Http(503) and recovers on retry;
        //    exhausted Incomplete preserves Incomplete instead of collapsing to Network.
        {
            let server = TestServer::start(
                content.clone(),
                Behaviour { path_status: HashMap::from([("/flaky".into(), (503, Some(3)))]), ..Behaviour::default() },
            );
            let s = setup(AT_ONCE);
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let mut dl = new_download(&s, &server, "Retry 503.m4a");
            dl.source.url = server.url("/flaky");
            let task = s.manager.add(dl);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::Http(503)));
            let view = TaskView::from(&failed);
            assert!(view.retryable);
            assert_eq!(view.error.as_deref(), Some("The site had a problem. Try again in a while."));
            assert_eq!(path_request_count(&server, "/flaky"), 3);

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert_eq!(path_request_count(&server, "/flaky"), 4);
        }
        {
            let server = TestServer::start(
                content.clone(),
                Behaviour { cut_first_after: Some(40_000), partial_206_len: Some(0), ..Behaviour::default() },
            );
            let s = setup(AT_ONCE);
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let task = s.manager.add(new_download(&s, &server, "Incomplete.m4a"));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::Incomplete));
            let view = TaskView::from(&failed);
            assert!(view.retryable);
            assert_eq!(view.error.as_deref(), Some("The download ended before the whole file arrived."));
            assert_eq!(
                server.requests().len(),
                3,
                "first 200 writes 40k then drops; two 206s with 0 bytes exhaust retries"
            );
        }

        // 4. Restored after restart: persisted Downloading task with .part comes back Paused and
        //    completes on resume through transient 503s and repeated drops with forward progress.
        {
            let server = TestServer::start(
                content.clone(),
                Behaviour {
                    path_status: HashMap::from([("/restored".into(), (503, Some(2)))]),
                    path_cut_after: HashMap::from([("/restored".into(), (32_000, Some(3)))]),
                    ..Behaviour::default()
                },
            );
            let dir = tempfile::tempdir().unwrap();
            let store = dir.path().join("data").join("downloads.json");
            std::fs::create_dir_all(store.parent().unwrap()).unwrap();
            let downloads = dir.path().join("Downloads");
            std::fs::create_dir_all(&downloads).unwrap();
            let target = downloads.join("Restored.m4a");
            let part = with_suffix(&target, ".part");
            std::fs::write(&part, &content[..32_000]).unwrap();

            let persisted = Task {
                id: 91,
                title: "Restored".into(),
                page_url: "https://example.com/restored".into(),
                lookup_from: None,
                choice: "Audio only".into(),
                kind: Kind::Audio,
                path: target.clone(),
                source: Source { url: server.url("/restored"), ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Downloading,
                done: 32_000,
                total: Some(content.len() as u64),
                added: 1,
                ended: None,
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            std::fs::write(&store, serde_json::to_vec_pretty(&[persisted]).unwrap()).unwrap();

            let manager = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
            manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            assert_eq!(manager.get(91).unwrap().state, State::Paused);
            manager.resume(91);
            let done = wait_for(&manager, 91, |st| *st == State::Completed).await;

            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert_eq!(path_request_count(&server, "/restored"), 6, "two 503s + three drops + final request");
        }
    }

    fn stream_server_with(behaviour: Behaviour) -> TestServer {
        let packets = STREAM.len() / 188;
        let mut playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n".to_string();
        let mut files = Vec::new();
        for i in 0..4 {
            let (start, end) = (packets * i / 4 * 188, packets * (i + 1) / 4 * 188);
            playlist.push_str(&format!("#EXTINF:0.25,\nseg-{i}.ts\n"));
            files.push((format!("/seg-{i}.ts"), STREAM[start..end].to_vec()));
        }
        playlist.push_str("#EXT-X-ENDLIST\n");
        files.push(("/index.m3u8".to_string(), playlist.into_bytes()));
        TestServer::with_files(files, behaviour)
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn stream_retries_5xx_and_incomplete_across_all_entry_paths() {
        use crate::download::testserver::PathHook;

        // 1. First start (add): transient 5xx on playlist and segment + transient Incomplete on segment recover.
        {
            let server = stream_server_with(Behaviour {
                path_status: HashMap::from([
                    ("/index.m3u8".into(), (503, Some(2))),
                    ("/seg-1.ts".into(), (502, Some(2))),
                ]),
                unsolicited_206_path: Some("/seg-2.ts".into()),
                unsolicited_206_limit: Some(2),
                ..Behaviour::default()
            });
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(joiner));
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let task = s.manager.add(stream_download(&s, &server));
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
            assert!(done.leftovers().iter().all(|f| !f.exists()));
            assert_eq!(path_request_count(&server, "/index.m3u8"), 3);
            assert_eq!(path_request_count(&server, "/seg-1.ts"), 3);
            assert_eq!(path_request_count(&server, "/seg-2.ts"), 3);
        }

        // 2. Resume after pause: pause mid-stream, then resume through transient 5xx and Incomplete on remaining pieces.
        {
            let paused_once = Arc::new(std::sync::atomic::AtomicBool::new(false));
            let (hit_tx, hit_rx) = std::sync::mpsc::channel();
            let (release_tx, release_rx) = std::sync::mpsc::channel();
            let release_rx = Arc::new(Mutex::new(release_rx));
            let hit_tx = Arc::new(Mutex::new(Some(hit_tx)));
            let mut behaviour = Behaviour {
                path_status: HashMap::from([("/seg-2.ts".into(), (503, Some(2)))]),
                unsolicited_206_path: Some("/seg-3.ts".into()),
                unsolicited_206_limit: Some(2),
                ..Behaviour::default()
            };
            behaviour.on_path.insert(
                "/seg-1.ts".into(),
                PathHook::new(move |_| {
                    if !paused_once.swap(true, Ordering::SeqCst) {
                        if let Some(tx) = hit_tx.lock().unwrap().take() {
                            let _ = tx.send(());
                        }
                        let _ = release_rx.lock().unwrap().recv_timeout(Duration::from_secs(5));
                    }
                }),
            );
            let server = stream_server_with(behaviour);
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(joiner));
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let task = s.manager.add(stream_download(&s, &server));
            hit_rx.recv_timeout(Duration::from_secs(5)).expect("stream reached seg-1");
            s.manager.pause(task.id);
            let _ = release_tx.send(());
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;

            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
            assert!(done.leftovers().iter().all(|f| !f.exists()));
            assert!(path_request_count(&server, "/seg-2.ts") >= 3);
            assert!(path_request_count(&server, "/seg-3.ts") >= 3);
        }

        // 3. Try again (retry): exhausted 503 preserves Http(503) and recovers on retry;
        //    exhausted Incomplete preserves Incomplete and recovers on retry without re-fetching completed pieces.
        {
            let server = stream_server_with(Behaviour {
                path_status: HashMap::from([("/seg-2.ts".into(), (503, Some(3)))]),
                ..Behaviour::default()
            });
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(joiner));
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let task = s.manager.add(stream_download(&s, &server));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::Http(503)));
            let view = TaskView::from(&failed);
            assert!(view.retryable);
            assert_eq!(view.error.as_deref(), Some("The site had a problem. Try again in a while."));
            assert_eq!(path_request_count(&server, "/seg-2.ts"), 3);

            let seg0_before = path_request_count(&server, "/seg-0.ts");
            let seg1_before = path_request_count(&server, "/seg-1.ts");
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
            assert_eq!(path_request_count(&server, "/seg-2.ts"), 4);
            assert_eq!(path_request_count(&server, "/seg-0.ts"), seg0_before, "seg-0 must not be re-fetched on retry");
            assert_eq!(path_request_count(&server, "/seg-1.ts"), seg1_before, "seg-1 must not be re-fetched on retry");
        }
        {
            let server = stream_server_with(Behaviour {
                unsolicited_206_path: Some("/seg-2.ts".into()),
                unsolicited_206_limit: Some(3),
                ..Behaviour::default()
            });
            let s = setup(AT_ONCE);
            let Some(joiner) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(joiner));
            s.manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            let task = s.manager.add(stream_download(&s, &server));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::Incomplete));
            let view = TaskView::from(&failed);
            assert!(view.retryable);
            assert_eq!(view.error.as_deref(), Some("The download ended before the whole file arrived."));
            assert_eq!(path_request_count(&server, "/seg-2.ts"), 3);

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
            assert_eq!(path_request_count(&server, "/seg-2.ts"), 4);
        }

        // 4. Restored after restart: persisted Downloading stream with .stream.part and .segments log comes back
        //    Paused and completes on resume through transient 5xx and Incomplete without re-fetching earlier pieces.
        {
            let server = stream_server_with(Behaviour {
                path_status: HashMap::from([("/seg-2.ts".into(), (503, Some(2)))]),
                unsolicited_206_path: Some("/seg-3.ts".into()),
                unsolicited_206_limit: Some(2),
                ..Behaviour::default()
            });
            let dir = tempfile::tempdir().unwrap();
            let Some(joiner) = test_joiner(dir.path()) else { return };
            let store = dir.path().join("data").join("downloads.json");
            std::fs::create_dir_all(store.parent().unwrap()).unwrap();
            let downloads = dir.path().join("Downloads");
            std::fs::create_dir_all(&downloads).unwrap();
            let target = downloads.join("Restored Stream.mp4");

            let packets = STREAM.len() / 188;
            let first_two_end = packets * 2 / 4 * 188;
            let persisted = Task {
                id: 92,
                title: "Restored Stream".into(),
                page_url: "https://example.com/restored-stream".into(),
                lookup_from: None,
                choice: "720p".into(),
                kind: Kind::Video,
                path: target.clone(),
                source: Source { url: server.url("/index.m3u8"), stream: true, ..Source::default() },
                thumbnail: None,
                group: None,
                state: State::Downloading,
                done: first_two_end as u64,
                total: Some(STREAM.len() as u64),
                added: 1,
                ended: None,
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            };
            let stream_part = with_suffix(&persisted.half("stream"), ".part");
            std::fs::write(&stream_part, &STREAM[..first_two_end]).unwrap();
            std::fs::write(stream::log_path(&stream_part), format!("2 {first_two_end} 4\n")).unwrap();
            std::fs::write(&store, serde_json::to_vec_pretty(&[persisted]).unwrap()).unwrap();

            let manager = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
            manager.set_joiner(Some(joiner));
            manager.set_http_retry_waits(vec![Duration::ZERO; 2]);

            assert_eq!(manager.get(92).unwrap().state, State::Paused);
            manager.resume(92);
            let done = wait_for(&manager, 92, |st| *st == State::Completed).await;

            assert!(done.path.exists() && std::fs::metadata(&done.path).unwrap().len() > 0);
            assert_eq!(path_request_count(&server, "/seg-0.ts"), 0, "restored stream must not re-fetch seg-0");
            assert_eq!(path_request_count(&server, "/seg-1.ts"), 0, "restored stream must not re-fetch seg-1");
            assert_eq!(path_request_count(&server, "/seg-2.ts"), 3);
            assert_eq!(path_request_count(&server, "/seg-3.ts"), 3);
        }
    }

    #[derive(Clone, Default)]
    struct StalledListerStats {
        started: Arc<std::sync::atomic::AtomicUsize>,
        cancelled_exits: Arc<std::sync::atomic::AtomicUsize>,
        timed_out: Arc<std::sync::atomic::AtomicBool>,
    }

    /// A lister that ignores `request.stop` on its first call (simulating gallery-dl stalled on a socket or 429
    /// backoff) and only exits when `request.cancel` turns true (or after a safety timeout so a failing test exits).
    fn stalled_lister(stats: StalledListerStats, follow_up_url: Option<String>) -> Lister {
        Arc::new(move |request: &ListRequest| {
            let call = stats.started.fetch_add(1, Ordering::SeqCst) + 1;
            if call == 1 || follow_up_url.is_none() {
                let deadline = Instant::now() + Duration::from_secs(30);
                while Instant::now() < deadline {
                    if request.cancel.load(Ordering::Acquire) {
                        stats.cancelled_exits.fetch_add(1, Ordering::SeqCst);
                        return Ok(Listed::Stopped);
                    }
                    std::thread::sleep(Duration::from_millis(15));
                }
                stats.timed_out.store(true, Ordering::SeqCst);
                return Ok(Listed::Stopped);
            }
            std::fs::write(
                &request.list,
                serde_json::json!({"name": "a.jpg", "url": follow_up_url.as_ref().unwrap()}).to_string(),
            )
            .unwrap();
            Ok(Listed::Whole)
        })
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pausing_a_stalled_archive_listing_and_immediately_resuming_frees_slot_and_completes() {
        let server = TestServer::with_files(vec![("/a.jpg".into(), b"picture".to_vec())], Behaviour::default());
        let s = setup(AT_ONCE);
        let stats = StalledListerStats::default();
        s.manager.set_lister(Some(stalled_lister(stats.clone(), Some(server.url("/a.jpg")))));

        let task = s.manager.add_archive(new_archive(&s));
        for _ in 0..200 {
            if stats.started.load(Ordering::SeqCst) >= 1 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert_eq!(stats.started.load(Ordering::SeqCst), 1);

        s.manager.pause(task.id);
        s.manager.resume(task.id);

        let done =
            tokio::time::timeout(Duration::from_secs(20), wait_for(&s.manager, task.id, |st| *st == State::Completed))
                .await
                .expect("pause + immediate resume on stalled listing must complete");
        assert_eq!(stats.cancelled_exits.load(Ordering::SeqCst), 1, "stalled listing must exit via request.cancel");
        assert!(!stats.timed_out.load(Ordering::SeqCst), "stalled listing must not hit safety deadline");
        assert_eq!(stats.started.load(Ordering::SeqCst), 2);
        assert_eq!(zip_names(&done.path), ["a.jpg"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_a_stalled_archive_listing_frees_slot_and_cleans_up_files_folder() {
        let s = setup(AT_ONCE);
        let stats = StalledListerStats::default();
        s.manager.set_lister(Some(stalled_lister(stats.clone(), None)));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        for _ in 0..200 {
            if stats.started.load(Ordering::SeqCst) >= 1 && folder.exists() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(folder.exists());

        s.manager.cancel(task.id);

        tokio::time::timeout(Duration::from_secs(20), wait_not_running(&s.manager, task.id))
            .await
            .expect("cancelling stalled listing must free slot");
        assert_eq!(stats.cancelled_exits.load(Ordering::SeqCst), 1, "stalled listing must exit via request.cancel");
        assert!(!stats.timed_out.load(Ordering::SeqCst), "stalled listing must not hit safety deadline");
        assert!(!folder.exists(), ".files/ folder must be deleted once cancelled listing stops");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn removing_a_stalled_archive_listing_frees_slot_and_cleans_up_files_folder() {
        let s = setup(AT_ONCE);
        let stats = StalledListerStats::default();
        s.manager.set_lister(Some(stalled_lister(stats.clone(), None)));

        let task = s.manager.add_archive(new_archive(&s));
        let folder = zip_archive::folder_of(&task.path);
        for _ in 0..200 {
            if stats.started.load(Ordering::SeqCst) >= 1 && folder.exists() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(folder.exists());

        s.manager.remove(task.id);

        tokio::time::timeout(Duration::from_secs(20), wait_not_running(&s.manager, task.id))
            .await
            .expect("removing stalled listing must free slot");
        assert_eq!(stats.cancelled_exits.load(Ordering::SeqCst), 1, "stalled listing must exit via request.cancel");
        assert!(!stats.timed_out.load(Ordering::SeqCst), "stalled listing must not hit safety deadline");
        assert!(!folder.exists(), ".files/ folder must be deleted once removed listing stops");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_one_of_three_stalled_archive_listings_starts_fourth_queued_download() {
        let server = TestServer::start(body(2_000), Behaviour::default());
        let s = setup(AT_ONCE);
        let stats = StalledListerStats::default();
        s.manager.set_lister(Some(stalled_lister(stats.clone(), None)));

        let a1 = s.manager.add_archive(new_archive(&s));
        let a2 = s.manager.add_archive(new_archive(&s));
        let a3 = s.manager.add_archive(new_archive(&s));
        for _ in 0..200 {
            if stats.started.load(Ordering::SeqCst) == AT_ONCE {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert_eq!(stats.started.load(Ordering::SeqCst), AT_ONCE);

        let fourth = s.manager.add(new_download(&s, &server, "Fourth.mp4"));
        assert_eq!(s.manager.get(fourth.id).unwrap().state, State::Queued);

        s.manager.cancel(a1.id);

        tokio::time::timeout(Duration::from_secs(20), wait_for(&s.manager, fourth.id, |st| *st == State::Completed))
            .await
            .expect("4th queued download must start and finish after cancelling one stalled listing");
        assert_eq!(stats.cancelled_exits.load(Ordering::SeqCst), 1, "cancelled listing must exit via request.cancel");
        assert!(!stats.timed_out.load(Ordering::SeqCst), "stalled listing must not hit safety deadline");

        s.manager.cancel(a2.id);
        s.manager.cancel(a3.id);
        wait_not_running(&s.manager, a2.id).await;
        wait_not_running(&s.manager, a3.id).await;
        assert_eq!(stats.cancelled_exits.load(Ordering::SeqCst), 3);
        assert!(!stats.timed_out.load(Ordering::SeqCst));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_or_pausing_during_401_403_or_retry_refresh_triggers_drop_guard_and_releases_turn() {
        use crate::engine::{cancel_flag, CancelOnDrop};
        use crate::session::{CookieFile, SessionCookie};

        async fn run_case(status: u16, via_retry: bool, cancel_task: bool) {
            let server = TestServer::start(body(1_000), Behaviour { status: Some(status), ..Behaviour::default() });
            let s = setup(AT_ONCE);
            let turn = Arc::new(Mutex::new(()));
            let in_refresh = Arc::new(std::sync::atomic::AtomicBool::new(false));
            let cancelled_by_flag = Arc::new(std::sync::atomic::AtomicBool::new(false));
            let cookie_dir = s.folder.path().join("sign-in");
            let cookie_path_slot: Arc<Mutex<Option<PathBuf>>> = Arc::new(Mutex::new(None));

            if via_retry {
                // First fail with 403 and no refresh installed, then install the blocking refresh and call retry().
                let mut dl = new_download(&s, &server, "Clip.mp4");
                dl.page_url = "https://youtu.be/x".into();
                let task = s.manager.add(dl);
                wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
                wait_not_running(&s.manager, task.id).await;

                let (turn_r, in_r, cancelled_r, dir_r, path_r) = (
                    turn.clone(),
                    in_refresh.clone(),
                    cancelled_by_flag.clone(),
                    cookie_dir.clone(),
                    cookie_path_slot.clone(),
                );
                s.manager.set_refresh(Arc::new(move |_| {
                    let (turn, in_refresh, cancelled_by_flag, cookie_dir, cookie_path_slot) =
                        (turn_r.clone(), in_r.clone(), cancelled_r.clone(), dir_r.clone(), path_r.clone());
                    Box::pin(async move {
                        let flag = cancel_flag();
                        let _guard = CancelOnDrop::new(flag.clone());
                        let cookies = CookieFile::write(
                            &cookie_dir,
                            &[SessionCookie {
                                domain: Some(".youtube.com".into()),
                                name: "SID".into(),
                                value: "secret".into(),
                                ..SessionCookie::default()
                            }],
                            "",
                        )
                        .unwrap()
                        .unwrap();
                        *lock(&cookie_path_slot) = Some(cookies.path().to_path_buf());
                        let _ = tokio::task::spawn_blocking(move || {
                            let _turn = lock(&turn);
                            in_refresh.store(true, Ordering::Release);
                            let deadline = Instant::now() + Duration::from_secs(30);
                            while Instant::now() < deadline {
                                if flag.load(Ordering::Acquire) {
                                    cancelled_by_flag.store(true, Ordering::Release);
                                    break;
                                }
                                std::thread::sleep(Duration::from_millis(15));
                            }
                            drop(cookies);
                        })
                        .await;
                        None
                    })
                }));

                s.manager.retry(task.id);
                for _ in 0..200 {
                    if in_refresh.load(Ordering::Acquire) {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
                assert!(in_refresh.load(Ordering::Acquire));

                if cancel_task {
                    s.manager.cancel(task.id);
                } else {
                    s.manager.pause(task.id);
                }
                let _unblocked = lock(&turn);
                assert!(
                    cancelled_by_flag.load(Ordering::Acquire),
                    "refresh loop must exit via CancelOnDrop flag rather than safety deadline"
                );
                let cookie_path = lock(&cookie_path_slot).clone().unwrap();
                assert!(!cookie_path.exists(), "CookieFile must be removed after cancelled refresh");
                return;
            }

            let (turn_r, in_r, cancelled_r, dir_r, path_r) = (
                turn.clone(),
                in_refresh.clone(),
                cancelled_by_flag.clone(),
                cookie_dir.clone(),
                cookie_path_slot.clone(),
            );
            s.manager.set_refresh(Arc::new(move |_| {
                let (turn, in_refresh, cancelled_by_flag, cookie_dir, cookie_path_slot) =
                    (turn_r.clone(), in_r.clone(), cancelled_r.clone(), dir_r.clone(), path_r.clone());
                Box::pin(async move {
                    let flag = cancel_flag();
                    let _guard = CancelOnDrop::new(flag.clone());
                    let cookies = CookieFile::write(
                        &cookie_dir,
                        &[SessionCookie {
                            domain: Some(".youtube.com".into()),
                            name: "SID".into(),
                            value: "secret".into(),
                            ..SessionCookie::default()
                        }],
                        "",
                    )
                    .unwrap()
                    .unwrap();
                    *lock(&cookie_path_slot) = Some(cookies.path().to_path_buf());
                    let _ = tokio::task::spawn_blocking(move || {
                        let _turn = lock(&turn);
                        in_refresh.store(true, Ordering::Release);
                        let deadline = Instant::now() + Duration::from_secs(30);
                        while Instant::now() < deadline {
                            if flag.load(Ordering::Acquire) {
                                cancelled_by_flag.store(true, Ordering::Release);
                                break;
                            }
                            std::thread::sleep(Duration::from_millis(15));
                        }
                        drop(cookies);
                    })
                    .await;
                    None
                })
            }));

            let mut dl = new_download(&s, &server, "Clip.mp4");
            dl.page_url = "https://youtu.be/x".into();
            let task = s.manager.add(dl);
            for _ in 0..200 {
                if in_refresh.load(Ordering::Acquire) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            assert!(in_refresh.load(Ordering::Acquire));

            if cancel_task {
                s.manager.cancel(task.id);
            } else {
                s.manager.pause(task.id);
            }
            let _unblocked = lock(&turn);
            assert!(
                cancelled_by_flag.load(Ordering::Acquire),
                "refresh loop must exit via CancelOnDrop flag rather than safety deadline"
            );
            let cookie_path = lock(&cookie_path_slot).clone().unwrap();
            assert!(!cookie_path.exists(), "CookieFile must be removed after cancelled refresh");
        }

        // Pause on 403 auto-refresh, cancel on 401 auto-refresh, and cancel on Retry refresh.
        run_case(403, false, false).await;
        run_case(401, false, true).await;
        run_case(403, true, true).await;
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_pauses_active_and_queued_downloads() {
        let s = setup(1);
        let stats = StalledListerStats::default();
        s.manager.set_lister(Some(stalled_lister(stats.clone(), None)));

        let first = s.manager.add_archive(new_archive(&s));
        for _ in 0..200 {
            if stats.started.load(Ordering::SeqCst) == 1 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        let second = s.manager.add_archive(new_archive(&s));
        assert_eq!(s.manager.get(second.id).unwrap().state, State::Queued);

        s.manager.pause_all();

        assert_eq!(s.manager.get(first.id).unwrap().state, State::Paused);
        assert_eq!(s.manager.get(second.id).unwrap().state, State::Paused);
        tokio::time::timeout(Duration::from_secs(20), wait_not_running(&s.manager, first.id))
            .await
            .expect("pause_all must stop active listing");
        assert_eq!(stats.cancelled_exits.load(Ordering::SeqCst), 1, "active listing must exit via request.cancel");
        assert!(!stats.timed_out.load(Ordering::SeqCst), "active listing must not hit safety deadline");
    }

    async fn wait_for_settled(events: &Arc<Mutex<Vec<Event>>>, id: u64) -> Task {
        for _ in 0..400 {
            if let Some(task) = events.lock().unwrap().iter().find_map(|e| match e {
                Event::SubtitlesSettled(t) if t.id == id => Some((**t).clone()),
                _ => None,
            }) {
                return task;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("timed out waiting for Event::SubtitlesSettled for task {id}");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn translate_only_pipeline_waits_for_delayed_site_subtitles_without_blocking_completion() {
        use crate::pipeline::{next_action_for_video, PipelineAction, SubtitlePipeline};
        use crate::video::Videos;

        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nHola mundo.\n".as_bytes().to_vec();
        let video_server = TestServer::with_files(
            vec![("/first.mp4".into(), body(20_000)), ("/second.mp4".into(), body(20_000))],
            Behaviour::default(),
        );
        let gate = Gate::default();
        let sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), vtt)],
            Behaviour { on_path: HashMap::from([("/subs.vtt".into(), gate.hook())]), ..Behaviour::default() },
        );

        let folder = tempfile::tempdir().unwrap();
        let videos = Arc::new(Videos::in_folder(folder.path().join("data").join("videos")));
        let events = Arc::new(Mutex::new(Vec::<Event>::new()));
        let action_on_completed = Arc::new(Mutex::new(HashMap::<u64, PipelineAction>::new()));
        let action_on_settled = Arc::new(Mutex::new(HashMap::<u64, PipelineAction>::new()));

        let ev = events.clone();
        let vids = videos.clone();
        let on_comp = action_on_completed.clone();
        let on_set = action_on_settled.clone();
        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                match &event {
                    Event::Changed(task) if task.state == State::Completed => {
                        if let Some(plan) = vids.load_metadata(task.id).pipeline {
                            on_comp.lock().unwrap().insert(task.id, next_action_for_video(&plan, &task.path));
                        }
                    }
                    Event::SubtitlesSettled(task) => {
                        if let Some(plan) = vids.load_metadata(task.id).pipeline {
                            on_set.lock().unwrap().insert(task.id, next_action_for_video(&plan, &task.path));
                        }
                    }
                    _ => {}
                }
                ev.lock().unwrap().push(event);
            }),
            1,
        );

        let translate_only = SubtitlePipeline::new(false, Some("en".into()));
        let vids_setup = videos.clone();
        let first = manager.add_with_setup(
            NewDownload {
                title: "First".into(),
                page_url: String::new(),
                lookup_from: None,
                choice: "720p".into(),
                kind: Kind::Video,
                file_name: "First.mp4".into(),
                folder: folder.path().join("Downloads"),
                source: Source { url: video_server.url("/first.mp4"), ..Source::default() },
                sound: None,
                thumbnail: None,
                group: None,
                subtitles: Some(FromSite {
                    language: "es".into(),
                    url: sub_server.url("/subs.vtt"),
                    headers: Default::default(),
                }),
            },
            |id| {
                vids_setup.set_pipeline(id, Some(translate_only.clone())).unwrap();
            },
        );
        let second = manager.add(NewDownload {
            title: "Second".into(),
            page_url: String::new(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            file_name: "Second.mp4".into(),
            folder: folder.path().join("Downloads"),
            source: Source { url: video_server.url("/second.mp4"), ..Source::default() },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: None,
        });

        // The first download's subtitles are held back until the gate opens: the second can only end if its slot is free.
        wait_for(&manager, second.id, |st| *st == State::Completed).await;

        // Second download has no site subtitles, so SubtitlesSettled fires immediately.
        let second_settled = wait_for_settled(&events, second.id).await;
        assert_eq!(second_settled.state, State::Completed);

        // First download's SubtitlesSettled fires once after the delayed site subtitle file lands.
        gate.open();
        let first_settled = wait_for_settled(&events, first.id).await;
        assert_eq!(first_settled.state, State::Completed);
        assert!(first_settled.path.with_file_name("First.es.srt").exists());

        // Without the fix (acting on Changed(Completed)), translate-only fails because .srt hadn't landed yet.
        assert_eq!(
            action_on_completed.lock().unwrap().get(&first.id),
            Some(&PipelineAction::Fail("This video has no subtitles to translate.".into()))
        );
        // With the fix (acting on SubtitlesSettled), translate-only translates the fetched site track.
        assert_eq!(
            action_on_settled.lock().unwrap().get(&first.id),
            Some(&PipelineAction::Translate { from: Some("es".into()), to: "en".into() })
        );

        let settled_count = events
            .lock()
            .unwrap()
            .iter()
            .filter(|e| matches!(e, Event::SubtitlesSettled(t) if t.id == first.id))
            .count();
        assert_eq!(settled_count, 1, "SubtitlesSettled must fire exactly once per completed download");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn make_plus_translate_pipeline_skips_transcription_when_delayed_site_subtitles_land() {
        use crate::pipeline::{next_action_for_video, PipelineAction, SubtitlePipeline};
        use crate::video::Videos;

        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nBonjour le monde.\n".as_bytes().to_vec();
        let video_server = TestServer::with_files(vec![("/video.mp4".into(), body(20_000))], Behaviour::default());
        let sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), vtt)],
            Behaviour { response_delay: Duration::from_millis(350), ..Behaviour::default() },
        );

        let folder = tempfile::tempdir().unwrap();
        let videos = Arc::new(Videos::in_folder(folder.path().join("data").join("videos")));
        let events = Arc::new(Mutex::new(Vec::<Event>::new()));
        let action_on_completed = Arc::new(Mutex::new(None::<PipelineAction>));
        let action_on_settled = Arc::new(Mutex::new(None::<PipelineAction>));

        let ev = events.clone();
        let vids = videos.clone();
        let on_comp = action_on_completed.clone();
        let on_set = action_on_settled.clone();
        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                match &event {
                    Event::Changed(task) if task.state == State::Completed => {
                        if let Some(plan) = vids.load_metadata(task.id).pipeline {
                            *on_comp.lock().unwrap() = Some(next_action_for_video(&plan, &task.path));
                        }
                    }
                    Event::SubtitlesSettled(task) => {
                        if let Some(plan) = vids.load_metadata(task.id).pipeline {
                            *on_set.lock().unwrap() = Some(next_action_for_video(&plan, &task.path));
                        }
                    }
                    _ => {}
                }
                ev.lock().unwrap().push(event);
            }),
            AT_ONCE,
        );

        let plan = SubtitlePipeline::new(true, Some("en".into()));
        let vids_setup = videos.clone();
        let task = manager.add_with_setup(
            NewDownload {
                title: "MakeAndTranslate".into(),
                page_url: String::new(),
                lookup_from: None,
                choice: "720p".into(),
                kind: Kind::Video,
                file_name: "MakeAndTranslate.mp4".into(),
                folder: folder.path().join("Downloads"),
                source: Source { url: video_server.url("/video.mp4"), ..Source::default() },
                sound: None,
                thumbnail: None,
                group: None,
                subtitles: Some(FromSite {
                    language: "fr".into(),
                    url: sub_server.url("/subs.vtt"),
                    headers: Default::default(),
                }),
            },
            |id| {
                vids_setup.set_pipeline(id, Some(plan.clone())).unwrap();
            },
        );

        wait_for_settled(&events, task.id).await;
        // Without the fix, Changed(Completed) would redundantly queue Transcribe.
        assert_eq!(*action_on_completed.lock().unwrap(), Some(PipelineAction::Transcribe));
        // With the fix, SubtitlesSettled skips transcription and translates the site track directly.
        assert_eq!(
            *action_on_settled.lock().unwrap(),
            Some(PipelineAction::Translate { from: Some("fr".into()), to: "en".into() })
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn every_download_skips_transcription_when_delayed_subtitles_land_and_runs_when_fetch_fails() {
        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nSite captions.\n".as_bytes().to_vec();
        let video_server = TestServer::with_files(
            vec![
                ("/ok.mp4".into(), body(15_000)),
                ("/fail_sub.mp4".into(), body(15_000)),
                ("/no_sub.mp4".into(), body(15_000)),
            ],
            Behaviour::default(),
        );
        let ok_sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), vtt)],
            Behaviour { response_delay: Duration::from_millis(300), ..Behaviour::default() },
        );
        let fail_sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), Vec::new())],
            Behaviour { status: Some(500), response_delay: Duration::from_millis(150), ..Behaviour::default() },
        );

        let folder = tempfile::tempdir().unwrap();
        let events = Arc::new(Mutex::new(Vec::<Event>::new()));
        let would_transcribe_on_completed = Arc::new(Mutex::new(HashMap::<u64, bool>::new()));
        let would_transcribe_on_settled = Arc::new(Mutex::new(HashMap::<u64, bool>::new()));

        let ev = events.clone();
        let on_comp = would_transcribe_on_completed.clone();
        let on_set = would_transcribe_on_settled.clone();
        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                match &event {
                    Event::Changed(task) if task.state == State::Completed => {
                        on_comp.lock().unwrap().insert(task.id, subtitles::files_for(&task.path).is_empty());
                    }
                    Event::SubtitlesSettled(task) => {
                        on_set.lock().unwrap().insert(task.id, subtitles::files_for(&task.path).is_empty());
                    }
                    _ => {}
                }
                ev.lock().unwrap().push(event);
            }),
            AT_ONCE,
        );

        let mk = |name: &str, url: String, subs: Option<FromSite>| NewDownload {
            title: name.into(),
            page_url: String::new(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            file_name: format!("{name}.mp4"),
            folder: folder.path().join("Downloads"),
            source: Source { url, ..Source::default() },
            sound: None,
            thumbnail: None,
            group: None,
            subtitles: subs,
        };

        let with_ok_sub = manager.add(mk(
            "WithSub",
            video_server.url("/ok.mp4"),
            Some(FromSite { language: "en".into(), url: ok_sub_server.url("/subs.vtt"), headers: Default::default() }),
        ));
        let with_failed_sub = manager.add(mk(
            "FailedSub",
            video_server.url("/fail_sub.mp4"),
            Some(FromSite {
                language: "en".into(),
                url: fail_sub_server.url("/subs.vtt"),
                headers: Default::default(),
            }),
        ));
        let without_sub = manager.add(mk("NoSub", video_server.url("/no_sub.mp4"), None));

        wait_for_settled(&events, with_ok_sub.id).await;
        wait_for_settled(&events, with_failed_sub.id).await;
        wait_for_settled(&events, without_sub.id).await;

        // Without the fix, Changed(Completed) saw no files and would have transcribed WithSub unnecessarily.
        assert_eq!(would_transcribe_on_completed.lock().unwrap().get(&with_ok_sub.id), Some(&true));
        // With the fix, SubtitlesSettled skips transcription when site subtitles landed, and runs it when they
        // failed or were absent.
        assert_eq!(would_transcribe_on_settled.lock().unwrap().get(&with_ok_sub.id), Some(&false));
        assert_eq!(would_transcribe_on_settled.lock().unwrap().get(&with_failed_sub.id), Some(&true));
        assert_eq!(would_transcribe_on_settled.lock().unwrap().get(&without_sub.id), Some(&true));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn add_with_setup_persists_chapters_and_pipeline_before_transfer_can_start() {
        use crate::chapters::Chapter;
        use crate::pipeline::SubtitlePipeline;
        use crate::video::Videos;

        let server = TestServer::with_files(
            vec![("/paste.mp4".into(), body(1024)), ("/browser.mp4".into(), body(1024))],
            Behaviour::default(),
        );
        let folder = tempfile::tempdir().unwrap();
        let videos = Arc::new(Videos::in_folder(folder.path().join("data").join("videos")));
        let events = Arc::new(Mutex::new(Vec::<Event>::new()));
        let seen_metadata = Arc::new(Mutex::new(Vec::<(u64, &'static str, usize, bool)>::new()));

        let ev = events.clone();
        let vids = videos.clone();
        let seen = seen_metadata.clone();
        let manager = Manager::with_limit(
            folder.path().join("data").join("downloads.json"),
            Client::new(),
            Handle::current(),
            Box::new(move |event| {
                match &event {
                    Event::Changed(task) => {
                        let meta = vids.load_metadata(task.id);
                        let label = match task.state {
                            State::Queued => "queued",
                            State::Downloading => "downloading",
                            State::Completed => "completed",
                            _ => "other",
                        };
                        seen.lock().unwrap().push((task.id, label, meta.chapters.len(), meta.pipeline.is_some()));
                    }
                    Event::SubtitlesSettled(task) => {
                        let meta = vids.load_metadata(task.id);
                        seen.lock().unwrap().push((task.id, "settled", meta.chapters.len(), meta.pipeline.is_some()));
                    }
                    _ => {}
                }
                ev.lock().unwrap().push(event);
            }),
            AT_ONCE,
        );

        let chapters = vec![
            Chapter { title: "Intro".into(), start: 0, end: 10_000 },
            Chapter { title: "Main".into(), start: 10_000, end: 30_000 },
        ];
        let plan = SubtitlePipeline::new(true, Some("es".into()));

        // Paste-time and browser-initiated flows both persist chapters and pipeline via add_with_setup.
        for (name, path) in [("PasteFast.mp4", "/paste.mp4"), ("BrowserFast.mp4", "/browser.mp4")] {
            let vids_setup = videos.clone();
            let ch = chapters.clone();
            let pl = plan.clone();
            let task = manager.add_with_setup(
                NewDownload {
                    title: name.into(),
                    page_url: String::new(),
                    lookup_from: None,
                    choice: "720p".into(),
                    kind: Kind::Video,
                    file_name: name.into(),
                    folder: folder.path().join("Downloads"),
                    source: Source { url: server.url(path), ..Source::default() },
                    sound: None,
                    thumbnail: None,
                    group: None,
                    subtitles: None,
                },
                |id| {
                    vids_setup.keep_chapters(id, &ch).unwrap();
                    vids_setup.set_pipeline(id, Some(pl)).unwrap();
                },
            );
            wait_for_settled(&events, task.id).await;
        }

        let observations = seen_metadata.lock().unwrap();
        assert!(observations.len() >= 6, "expected Queued, Completed, and SubtitlesSettled observations");
        for &(id, stage, chapter_count, has_pipeline) in observations.iter() {
            assert_eq!(chapter_count, 2, "task {id} missing chapters at stage {stage}");
            assert!(has_pipeline, "task {id} missing pipeline plan at stage {stage}");
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn subtitles_settled_never_fires_for_cancelled_or_removed_downloads() {
        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nLate subtitle.\n".as_bytes().to_vec();
        let slow_video = TestServer::start(
            body(500_000),
            Behaviour { chunk_delay: Duration::from_millis(20), ..Behaviour::default() },
        );
        let fast_video = TestServer::with_files(
            vec![("/cancel_sub.mp4".into(), body(15_000)), ("/remove_sub.mp4".into(), body(15_000))],
            Behaviour::default(),
        );
        let gate = Gate::default();
        let sub_server = TestServer::with_files(
            vec![("/cancel.vtt".into(), vtt.clone()), ("/remove.vtt".into(), vtt)],
            Behaviour {
                on_path: HashMap::from([("/cancel.vtt".into(), gate.hook()), ("/remove.vtt".into(), gate.hook())]),
                ..Behaviour::default()
            },
        );
        let s = setup(AT_ONCE);

        // 1. Cancelled mid-transfer.
        let mid = s.manager.add(new_download(&s, &slow_video, "CancelMid.mp4"));
        wait_for(&s.manager, mid.id, |st| *st == State::Downloading).await;
        s.manager.cancel(mid.id);
        wait_until_not_running(&s.manager, mid.id).await;

        // 2. Cancelled while slow save_subtitles is in flight (with file removed).
        let cancel_during_sub = s.manager.add(NewDownload {
            kind: Kind::Video,
            source: Source { url: fast_video.url("/cancel_sub.mp4"), ..Source::default() },
            subtitles: Some(FromSite {
                language: "en".into(),
                url: sub_server.url("/cancel.vtt"),
                headers: Default::default(),
            }),
            ..new_download(&s, &fast_video, "CancelDuringSub.mp4")
        });

        // 3. Removed via remove() while slow save_subtitles is in flight.
        let remove_during_sub = s.manager.add(NewDownload {
            kind: Kind::Video,
            source: Source { url: fast_video.url("/remove_sub.mp4"), ..Source::default() },
            subtitles: Some(FromSite {
                language: "en".into(),
                url: sub_server.url("/remove.vtt"),
                headers: Default::default(),
            }),
            ..new_download(&s, &fast_video, "RemoveDuringSub.mp4")
        });

        // Both are cancelled while the server holds their subtitles back.
        wait_for_requests(&sub_server, &["/cancel.vtt", "/remove.vtt"]).await;
        s.manager.cancel(cancel_during_sub.id);
        let _ = std::fs::remove_file(&cancel_during_sub.path);
        s.manager.remove(remove_during_sub.id);

        // Now the subtitles arrive; give a late event time to come.
        gate.open();
        tokio::time::sleep(Duration::from_millis(500)).await;

        let settled_ids: Vec<u64> = s
            .events
            .lock()
            .unwrap()
            .iter()
            .filter_map(|e| match e {
                Event::SubtitlesSettled(t) => Some(t.id),
                _ => None,
            })
            .collect();
        assert!(
            settled_ids.is_empty(),
            "cancelled or removed downloads must never emit SubtitlesSettled: {settled_ids:?}"
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn subtitles_settled_fires_once_through_resume_retry_and_restart_restore() {
        use crate::pipeline::{next_action_for_video, PipelineAction, SubtitlePipeline};
        use crate::video::Videos;

        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nHola otra vez.\n".as_bytes().to_vec();
        let resume_server = TestServer::with_files(
            vec![("/resume.mp4".into(), body(200_000))],
            Behaviour { chunk_delay: Duration::from_millis(15), ..Behaviour::default() },
        );
        let retry_server = TestServer::with_files(
            vec![("/retry.mp4".into(), body(20_000))],
            Behaviour { path_status: HashMap::from([("/retry.mp4".into(), (404, Some(1)))]), ..Behaviour::default() },
        );
        let sub_server = TestServer::with_files(
            vec![("/subs.vtt".into(), vtt)],
            Behaviour { response_delay: Duration::from_millis(250), ..Behaviour::default() },
        );

        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        let videos = Arc::new(Videos::in_folder(folder.path().join("data").join("videos")));
        let events = Arc::new(Mutex::new(Vec::<Event>::new()));

        let ev = events.clone();
        let manager = Manager::with_limit(
            store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(move |event| ev.lock().unwrap().push(event)),
            AT_ONCE,
        );

        let plan = SubtitlePipeline::new(false, Some("en".into()));

        // 1. Pause -> Resume flow.
        let vids_r = videos.clone();
        let resumed = manager.add_with_setup(
            NewDownload {
                title: "Resumed".into(),
                page_url: String::new(),
                lookup_from: None,
                choice: "720p".into(),
                kind: Kind::Video,
                file_name: "Resumed.mp4".into(),
                folder: folder.path().join("Downloads"),
                source: Source { url: resume_server.url("/resume.mp4"), ..Source::default() },
                sound: None,
                thumbnail: None,
                group: None,
                subtitles: Some(FromSite {
                    language: "es".into(),
                    url: sub_server.url("/subs.vtt"),
                    headers: Default::default(),
                }),
            },
            |id| {
                vids_r.set_pipeline(id, Some(plan.clone())).unwrap();
            },
        );
        wait_for(&manager, resumed.id, |st| *st == State::Downloading).await;
        manager.pause(resumed.id);
        wait_until_not_running(&manager, resumed.id).await;
        assert!(
            !events.lock().unwrap().iter().any(|e| matches!(e, Event::SubtitlesSettled(t) if t.id == resumed.id)),
            "paused download must not emit SubtitlesSettled"
        );
        manager.resume(resumed.id);
        let resumed_settled = wait_for_settled(&events, resumed.id).await;
        assert_eq!(
            next_action_for_video(&videos.load_metadata(resumed.id).pipeline.unwrap(), &resumed_settled.path),
            PipelineAction::Translate { from: Some("es".into()), to: "en".into() }
        );

        // 2. Fail -> Retry ("Try again") flow.
        let vids_t = videos.clone();
        let retried = manager.add_with_setup(
            NewDownload {
                title: "Retried".into(),
                page_url: String::new(),
                lookup_from: None,
                choice: "720p".into(),
                kind: Kind::Video,
                file_name: "Retried.mp4".into(),
                folder: folder.path().join("Downloads"),
                source: Source { url: retry_server.url("/retry.mp4"), ..Source::default() },
                sound: None,
                thumbnail: None,
                group: None,
                subtitles: Some(FromSite {
                    language: "es".into(),
                    url: sub_server.url("/subs.vtt"),
                    headers: Default::default(),
                }),
            },
            |id| {
                vids_t.set_pipeline(id, Some(plan.clone())).unwrap();
            },
        );
        wait_for(&manager, retried.id, |st| matches!(st, State::Failed(_))).await;
        assert!(
            !events.lock().unwrap().iter().any(|e| matches!(e, Event::SubtitlesSettled(t) if t.id == retried.id)),
            "failed download must not emit SubtitlesSettled"
        );
        manager.retry(retried.id);
        let retried_settled = wait_for_settled(&events, retried.id).await;
        assert_eq!(
            next_action_for_video(&videos.load_metadata(retried.id).pipeline.unwrap(), &retried_settled.path),
            PipelineAction::Translate { from: Some("es".into()), to: "en".into() }
        );

        for id in [resumed.id, retried.id] {
            let count =
                events.lock().unwrap().iter().filter(|e| matches!(e, Event::SubtitlesSettled(t) if t.id == id)).count();
            assert_eq!(count, 1, "task {id} must emit SubtitlesSettled exactly once");
        }

        // 3. App restart (Pipeline::restore path): reopening downloads.json must not re-emit SubtitlesSettled,
        // and active persisted plans resume directly from on-disk subtitle tracks.
        let reopen_events = Arc::new(Mutex::new(Vec::<Event>::new()));
        let rev = reopen_events.clone();
        let reopened = Manager::with_limit(
            store,
            Client::new(),
            Handle::current(),
            Box::new(move |event| rev.lock().unwrap().push(event)),
            AT_ONCE,
        );
        assert!(
            !reopen_events.lock().unwrap().iter().any(|e| matches!(e, Event::SubtitlesSettled(_))),
            "reopening downloads.json must not emit SubtitlesSettled for already-completed downloads"
        );
        for id in [resumed.id, retried.id] {
            let restored = reopened.get(id).expect("completed task must survive restart");
            assert_eq!(restored.state, State::Completed);
            let active_plan = videos.load_metadata(id).pipeline.expect("pipeline must survive restart");
            assert!(active_plan.stage.is_active());
            assert_eq!(
                next_action_for_video(&active_plan, &restored.path),
                PipelineAction::Translate { from: Some("es".into()), to: "en".into() }
            );
        }
    }

    fn credential_headers(tag: &str) -> std::collections::BTreeMap<String, String> {
        [
            ("cOoKiE", format!("sid=cookie-{tag}")),
            ("aUtHoRiZaTiOn", format!("Bearer auth-{tag}")),
            ("PrOxY-AuThOrIzAtIoN", format!("Basic proxy-{tag}")),
            ("User-Agent", "Chaya-test".to_string()),
            ("Referer", "https://site.example/watch".to_string()),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_string(), v))
        .collect()
    }

    fn kept_non_credential_headers() -> std::collections::BTreeMap<String, String> {
        [
            ("Referer".to_string(), "https://site.example/watch".to_string()),
            ("User-Agent".to_string(), "Chaya-test".to_string()),
        ]
        .into_iter()
        .collect()
    }

    fn assert_no_credential_keys(headers: &std::collections::BTreeMap<String, String>, label: &str) {
        for key in headers.keys() {
            assert!(
                !key.eq_ignore_ascii_case("cookie")
                    && !key.eq_ignore_ascii_case("authorization")
                    && !key.eq_ignore_ascii_case("proxy-authorization"),
                "{label} still contains credential header {key:?}: {headers:?}"
            );
        }
    }

    fn assert_store_has_no_credentials(store: &Path, tags: &[&str]) {
        let raw = std::fs::read_to_string(store).expect("downloads.json must exist");
        let lower = raw.to_ascii_lowercase();
        for tag in tags {
            for secret in [format!("cookie-{tag}"), format!("auth-{tag}"), format!("proxy-{tag}")] {
                assert!(!lower.contains(&secret.to_ascii_lowercase()), "downloads.json leaked {secret}: {raw}");
            }
        }
        let tasks: Vec<Task> = serde_json::from_str(&raw).expect("downloads.json must be valid JSON");
        for task in &tasks {
            assert_no_credential_keys(&task.source.headers, "source.headers on disk");
            if let Some(sound) = &task.sound {
                assert_no_credential_keys(&sound.headers, "sound.headers on disk");
            }
            if let Some(subtitles) = &task.subtitles {
                assert_no_credential_keys(&subtitles.headers, "subtitles.headers on disk");
            }
        }
    }

    fn assert_request_has_credentials(request: &str, tag: &str, label: &str) {
        assert!(request.contains(&format!("cookie: sid=cookie-{tag}")), "{label} missing Cookie: {request}");
        assert!(
            request.contains(&format!("authorization: bearer auth-{tag}")),
            "{label} missing Authorization: {request}"
        );
        assert!(
            request.contains(&format!("proxy-authorization: basic proxy-{tag}")),
            "{label} missing Proxy-Authorization: {request}"
        );
        assert!(request.contains("user-agent: chaya-test"), "{label} missing User-Agent: {request}");
        assert!(request.contains("referer: https://site.example/watch"), "{label} missing Referer: {request}");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn first_start_keeps_credentials_in_memory_and_never_writes_them_to_downloads_json() {
        let vtt = b"WEBVTT\n\n00:00.500 --> 00:02.000\nSigned in.\n".to_vec();
        let content = body(50_000);
        let server = TestServer::with_files(
            vec![("/video.mp4".into(), content.clone()), ("/subs.vtt".into(), vtt)],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let store = s.folder.path().join("data").join("downloads.json");
        let headers = credential_headers("first");

        let task = s.manager.add(NewDownload {
            kind: Kind::Video,
            source: Source { url: server.url("/video.mp4"), headers: headers.clone(), ..Source::default() },
            subtitles: Some(FromSite { language: "en".into(), url: server.url("/subs.vtt"), headers }),
            ..new_download(&s, &server, "First.mp4")
        });
        let done = wait_for_settled(&s.events, task.id).await;

        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        assert!(done.path.with_file_name("First.en.srt").exists());
        let reqs = server.requests();
        let video_req = reqs.iter().find(|r| r.contains("get /video.mp4")).expect("video request");
        let subs_req = reqs.iter().find(|r| r.contains("get /subs.vtt")).expect("subtitles request");
        assert_request_has_credentials(video_req, "first", "first-start video");
        assert_request_has_credentials(subs_req, "first", "first-start same-origin subtitles");

        assert_store_has_no_credentials(&store, &["first"]);
        let persisted: Vec<Task> = serde_json::from_str(&std::fs::read_to_string(&store).unwrap()).unwrap();
        assert_eq!(persisted[0].source.headers, kept_non_credential_headers());
        assert_eq!(persisted[0].subtitles.as_ref().unwrap().headers, kept_non_credential_headers());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_and_resume_in_same_session_keeps_credentials_in_memory_off_disk() {
        let content = body(300_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(15), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);
        let store = s.folder.path().join("data").join("downloads.json");

        let task = s.manager.add(NewDownload {
            source: Source { url: server.url("/slow.mp4"), headers: credential_headers("resume"), ..Source::default() },
            ..new_download(&s, &server, "PauseResume.mp4")
        });
        for _ in 0..200 {
            if s.manager.get(task.id).is_some_and(|t| t.state == State::Downloading && t.done > 0) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(
            s.manager.get(task.id).is_some_and(|t| t.state == State::Downloading && t.done > 0),
            "expected transfer to make progress before pausing"
        );
        s.manager.pause(task.id);
        wait_until_not_running(&s.manager, task.id).await;

        assert_store_has_no_credentials(&store, &["resume"]);
        // In-memory headers stay intact for same-session resume.
        assert_eq!(s.manager.get(task.id).unwrap().source.headers, credential_headers("resume"));

        s.manager.resume(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;

        assert_eq!(std::fs::read(&done.path).unwrap(), content);
        let reqs = server.requests();
        assert!(reqs.len() >= 2, "expected initial and resumed requests: {reqs:?}");
        assert!(reqs.last().unwrap().contains("range: bytes="), "expected ranged resume request: {reqs:?}");
        assert_request_has_credentials(reqs.last().unwrap(), "resume", "resumed request");
        assert_store_has_no_credentials(&store, &["resume"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn try_again_keeps_and_refreshes_credentials_without_writing_them_to_disk() {
        let vtt = b"WEBVTT\n\n00:00.500 --> 00:02.000\nRetried.\n".to_vec();
        let content = body(40_000);
        let server = TestServer::with_files(
            vec![
                ("/flaky.mp4".into(), content.clone()),
                ("/expired.mp4".into(), content.clone()),
                ("/fresh.mp4".into(), content.clone()),
                ("/fresh.vtt".into(), vtt),
            ],
            Behaviour {
                path_status: HashMap::from([
                    ("/flaky.mp4".into(), (404, Some(1))),
                    ("/expired.mp4".into(), (410, None)),
                ]),
                ..Behaviour::default()
            },
        );
        let s = setup(AT_ONCE);
        let store = s.folder.path().join("data").join("downloads.json");

        // 1. Try again without refresh (non-expired 404): keeps in-memory credentials.
        let flaky = s.manager.add(NewDownload {
            source: Source { url: server.url("/flaky.mp4"), headers: credential_headers("try1"), ..Source::default() },
            ..new_download(&s, &server, "Flaky.mp4")
        });
        wait_for(&s.manager, flaky.id, |st| matches!(st, State::Failed(DownloadError::Http(404)))).await;
        assert_store_has_no_credentials(&store, &["try1"]);

        s.manager.retry(flaky.id);
        let done_flaky = wait_for(&s.manager, flaky.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done_flaky.path).unwrap(), content);
        let flaky_reqs: Vec<_> = server.requests().into_iter().filter(|r| r.contains("get /flaky.mp4")).collect();
        assert_eq!(flaky_reqs.len(), 2);
        assert_request_has_credentials(&flaky_reqs[1], "try1", "Try again without refresh");
        assert_store_has_no_credentials(&store, &["try1"]);

        // 2. Try again with refresh (expired 410): refreshes credentials in memory, never on disk.
        fresh_on_retry(
            &s,
            Fresh {
                source: Source {
                    url: server.url("/fresh.mp4"),
                    headers: credential_headers("try2fresh"),
                    ..Source::default()
                },
                sound: None,
                subtitles: Some(FromSite {
                    language: "en".into(),
                    url: server.url("/fresh.vtt"),
                    headers: credential_headers("try2fresh"),
                }),
            },
        );
        let expired = s.manager.add(NewDownload {
            kind: Kind::Video,
            lookup_from: Some(LookupFrom::Link { sign_in: true }),
            source: Source {
                url: server.url("/expired.mp4"),
                headers: credential_headers("try2old"),
                ..Source::default()
            },
            ..new_download(&s, &server, "Expired.mp4")
        });
        wait_for(&s.manager, expired.id, |st| matches!(st, State::Failed(DownloadError::Http(410)))).await;
        assert_store_has_no_credentials(&store, &["try1", "try2old"]);

        s.manager.retry(expired.id);
        let done_expired = wait_for_settled(&s.events, expired.id).await;
        assert_eq!(std::fs::read(&done_expired.path).unwrap(), content);
        assert!(done_expired.path.with_file_name("Expired.en.srt").exists());
        let reqs = server.requests();
        let fresh_vid = reqs.iter().find(|r| r.contains("get /fresh.mp4")).expect("refreshed video");
        let fresh_sub = reqs.iter().find(|r| r.contains("get /fresh.vtt")).expect("refreshed subtitles");
        assert_request_has_credentials(fresh_vid, "try2fresh", "Try again refreshed video");
        assert_request_has_credentials(fresh_sub, "try2fresh", "Try again refreshed subtitles");
        assert_store_has_no_credentials(&store, &["try1", "try2old", "try2fresh"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn refresh_after_401_or_403_uses_fresh_credentials_without_writing_them_to_disk() {
        let vtt = b"WEBVTT\n\n00:00.500 --> 00:02.000\nRefreshed.\n".to_vec();
        let content = body(40_000);
        for status in [401u16, 403u16] {
            let server = TestServer::with_files(
                vec![
                    ("/stale.mp4".into(), content.clone()),
                    ("/fresh.mp4".into(), content.clone()),
                    ("/fresh.vtt".into(), vtt.clone()),
                ],
                Behaviour {
                    path_status: HashMap::from([("/stale.mp4".into(), (status, None))]),
                    ..Behaviour::default()
                },
            );
            let s = setup(AT_ONCE);
            let store = s.folder.path().join("data").join("downloads.json");
            let old_tag = format!("old{status}");
            let new_tag = format!("new{status}");

            fresh_on_retry(
                &s,
                Fresh {
                    source: Source {
                        url: server.url("/fresh.mp4"),
                        headers: credential_headers(&new_tag),
                        ..Source::default()
                    },
                    sound: None,
                    subtitles: Some(FromSite {
                        language: "en".into(),
                        url: server.url("/fresh.vtt"),
                        headers: credential_headers(&new_tag),
                    }),
                },
            );

            let task = s.manager.add(NewDownload {
                kind: Kind::Video,
                lookup_from: Some(LookupFrom::Link { sign_in: true }),
                source: Source {
                    url: server.url("/stale.mp4"),
                    headers: credential_headers(&old_tag),
                    ..Source::default()
                },
                ..new_download(&s, &server, &format!("Refused{status}.mp4"))
            });
            let done = wait_for_settled(&s.events, task.id).await;

            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert!(done.path.with_file_name(format!("Refused{status}.en.srt")).exists());
            let reqs = server.requests();
            let stale_req = reqs.iter().find(|r| r.contains("get /stale.mp4")).expect("stale request");
            let fresh_vid = reqs.iter().find(|r| r.contains("get /fresh.mp4")).expect("fresh video");
            let fresh_sub = reqs.iter().find(|r| r.contains("get /fresh.vtt")).expect("fresh subtitles");
            assert_request_has_credentials(stale_req, &old_tag, &format!("initial {status} request"));
            assert_request_has_credentials(fresh_vid, &new_tag, &format!("refreshed {status} video"));
            assert_request_has_credentials(fresh_sub, &new_tag, &format!("refreshed {status} subtitles"));

            assert_store_has_no_credentials(&store, &[&old_tag, &new_tag]);
            let persisted: Vec<Task> = serde_json::from_str(&std::fs::read_to_string(&store).unwrap()).unwrap();
            assert_eq!(persisted[0].source.headers, kept_non_credential_headers());
            assert_eq!(persisted[0].subtitles.as_ref().unwrap().headers, kept_non_credential_headers());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn restart_strips_credentials_and_recovers_via_refresh_on_401_or_403() {
        let vtt = b"WEBVTT\n\n00:00.500 --> 00:02.000\nAfter restart.\n".to_vec();
        let content = body(40_000);
        for status in [401u16, 403u16] {
            let server = TestServer::with_files(
                vec![
                    ("/old.mp4".into(), content.clone()),
                    ("/fresh.mp4".into(), content.clone()),
                    ("/fresh.vtt".into(), vtt.clone()),
                ],
                Behaviour { path_status: HashMap::from([("/old.mp4".into(), (status, None))]), ..Behaviour::default() },
            );
            let folder = tempfile::tempdir().unwrap();
            let store = folder.path().join("data").join("downloads.json");
            let old_tag = format!("before{status}");
            let new_tag = format!("after{status}");

            // Queue a download before shutdown (at_once = 0 keeps it Queued without hitting the server yet).
            let first_session =
                Manager::with_limit(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}), 0);
            let task = first_session.add(NewDownload {
                title: "Restarted".into(),
                page_url: "https://www.youtube.com/watch?v=jNQXAC9IVRw".into(),
                lookup_from: Some(LookupFrom::Link { sign_in: true }),
                choice: "720p".into(),
                kind: Kind::Video,
                file_name: format!("Restart{status}.mp4"),
                folder: folder.path().join("Downloads"),
                source: Source {
                    url: server.url("/old.mp4"),
                    headers: credential_headers(&old_tag),
                    ..Source::default()
                },
                sound: None,
                thumbnail: None,
                group: None,
                subtitles: Some(FromSite {
                    language: "en".into(),
                    url: server.url("/old.vtt"),
                    headers: credential_headers(&old_tag),
                }),
            });
            drop(first_session);
            assert_store_has_no_credentials(&store, &[&old_tag]);

            // Restart: reopened task has no credentials, returns paused, and recovers via 401/403 refresh.
            let events = Arc::new(Mutex::new(Vec::<Event>::new()));
            let ev = events.clone();
            let reopened = Manager::with_limit(
                store.clone(),
                Client::new(),
                Handle::current(),
                Box::new(move |e| ev.lock().unwrap().push(e)),
                AT_ONCE,
            );
            let loaded = reopened.get(task.id).expect("task restored after restart");
            assert_eq!(loaded.state, State::Paused);
            assert_eq!(loaded.source.headers, kept_non_credential_headers());
            assert_eq!(loaded.subtitles.as_ref().unwrap().headers, kept_non_credential_headers());

            let fresh = Fresh {
                source: Source {
                    url: server.url("/fresh.mp4"),
                    headers: credential_headers(&new_tag),
                    ..Source::default()
                },
                sound: None,
                subtitles: Some(FromSite {
                    language: "en".into(),
                    url: server.url("/fresh.vtt"),
                    headers: credential_headers(&new_tag),
                }),
            };
            reopened.set_refresh(Arc::new(move |_| {
                let fresh = fresh.clone();
                Box::pin(async move { Some(fresh) })
            }));

            reopened.resume(task.id);
            let done = wait_for_settled(&events, task.id).await;
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert!(done.path.with_file_name(format!("Restart{status}.en.srt")).exists());

            let reqs = server.requests();
            let old_req = reqs.iter().find(|r| r.contains("get /old.mp4")).expect("old request after restart");
            assert!(!old_req.contains("cookie:"), "restarted request must not send persisted Cookie: {old_req}");
            assert!(
                !old_req.contains("authorization:"),
                "restarted request must not send persisted Authorization: {old_req}"
            );
            assert!(
                !old_req.contains("proxy-authorization:"),
                "restarted request must not send persisted Proxy-Authorization: {old_req}"
            );
            let fresh_vid = reqs.iter().find(|r| r.contains("get /fresh.mp4")).expect("fresh video after restart");
            let fresh_sub = reqs.iter().find(|r| r.contains("get /fresh.vtt")).expect("fresh subs after restart");
            assert_request_has_credentials(fresh_vid, &new_tag, &format!("restarted {status} fresh video"));
            assert_request_has_credentials(fresh_sub, &new_tag, &format!("restarted {status} fresh subtitles"));
            assert_store_has_no_credentials(&store, &[&old_tag, &new_tag]);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn legacy_downloads_json_with_credentials_on_source_sound_and_subtitles_is_scrubbed_on_load() {
        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        let legacy_json = serde_json::json!([
            {
                "id": 1,
                "title": "Legacy download",
                "page_url": "https://www.youtube.com/watch?v=jNQXAC9IVRw",
                "choice": "1080p",
                "kind": "video",
                "path": folder.path().join("Downloads").join("Legacy.mp4"),
                "source": {
                    "url": "https://media.example/video.mp4",
                    "headers": {
                        "Cookie": "sid=cookie-legacysrc",
                        "AUTHORIZATION": "Bearer auth-legacysrc",
                        "proxy-authorization": "Basic proxy-legacysrc",
                        "User-Agent": "Chaya-test",
                        "Referer": "https://site.example/watch"
                    }
                },
                "thumbnail": null,
                "group": null,
                "state": "paused",
                "done": 0,
                "total": null,
                "added": 1700000000,
                "sound": {
                    "url": "https://media.example/audio.m4a",
                    "headers": {
                        "cookie": "sid=cookie-legacysnd",
                        "Authorization": "Bearer auth-legacysnd",
                        "PROXY-AUTHORIZATION": "Basic proxy-legacysnd",
                        "User-Agent": "Chaya-test",
                        "Referer": "https://site.example/watch"
                    }
                },
                "step": null,
                "subtitles": {
                    "language": "en",
                    "url": "https://media.example/subs.vtt",
                    "headers": {
                        "COOKIE": "sid=cookie-legacysub",
                        "aUtHoRiZaTiOn": "Bearer auth-legacysub",
                        "Proxy-Authorization": "Basic proxy-legacysub",
                        "User-Agent": "Chaya-test",
                        "Referer": "https://site.example/watch"
                    }
                }
            }
        ]);
        std::fs::write(&store, serde_json::to_vec_pretty(&legacy_json).unwrap()).unwrap();

        let manager = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
        let loaded = manager.get(1).expect("legacy task loaded");
        let expected = kept_non_credential_headers();
        assert_eq!(loaded.source.headers, expected, "source headers scrubbed in memory");
        assert_eq!(loaded.sound.as_ref().unwrap().headers, expected, "sound headers scrubbed in memory");
        assert_eq!(loaded.subtitles.as_ref().unwrap().headers, expected, "subtitles headers scrubbed in memory");

        assert_store_has_no_credentials(&store, &["legacysrc", "legacysnd", "legacysub"]);
        let persisted: Vec<Task> = serde_json::from_str(&std::fs::read_to_string(&store).unwrap()).unwrap();
        assert_eq!(persisted[0].source.headers, expected);
        assert_eq!(persisted[0].sound.as_ref().unwrap().headers, expected);
        assert_eq!(persisted[0].subtitles.as_ref().unwrap().headers, expected);
    }

    #[derive(Clone, Default)]
    struct TestGate(Arc<(Mutex<bool>, std::sync::Condvar)>);

    impl TestGate {
        fn wait(&self) {
            let (open, opened) = &*self.0;
            drop(opened.wait_while(open.lock().unwrap(), |open| !*open).unwrap());
        }

        fn open(&self) {
            let (open, opened) = &*self.0;
            *open.lock().unwrap() = true;
            opened.notify_all();
        }

        fn open_on_drop(&self) -> OpenOnDrop {
            OpenOnDrop(self.clone())
        }
    }

    struct OpenOnDrop(TestGate);

    impl Drop for OpenOnDrop {
        fn drop(&mut self) {
            self.0.open();
        }
    }

    async fn wait_for_running_clear(manager: &Manager, id: u64) {
        for _ in 0..400 {
            if !lock(&manager.inner.running).contains_key(&id) {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("running slot for download {id} was never released");
    }

    fn hold_cleanup_for(manager: &Manager, target_id: u64) -> (std::sync::mpsc::Receiver<()>, TestGate, OpenOnDrop) {
        let gate = TestGate::default();
        let guard = gate.open_on_drop();
        let gate_bg = gate.clone();
        let (tx, rx) = std::sync::mpsc::channel();
        manager.set_on_delete_leftovers(Some(Arc::new(move |task| {
            if task.id == target_id {
                let _ = tx.send(());
                gate_bg.wait();
            }
        })));
        (rx, gate, guard)
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_single_file_before_response_and_readding_same_name_allocates_distinct_path() {
        let first_gate = TestGate::default();
        let _open_first = first_gate.open_on_drop();
        let (arrived_tx, arrived_rx) = std::sync::mpsc::channel();
        let first_gate_bg = first_gate.clone();
        let on_first = crate::download::testserver::PathHook::new(move |_| {
            let _ = arrived_tx.send(());
            first_gate_bg.wait();
        });
        let second_content = b"fresh single file bytes".to_vec();
        let server = TestServer::with_files(
            vec![("/first".into(), b"stale first bytes".to_vec()), ("/second".into(), second_content.clone())],
            Behaviour { on_path: [("/first".to_string(), on_first)].into(), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);

        let mut first_req = new_download(&s, &server, "Clip.mp4");
        first_req.source.url = server.url("/first");
        let first = s.manager.add(first_req);
        arrived_rx.recv_timeout(Duration::from_secs(3)).expect("first request reached server");
        assert!(!first.part_path().exists(), "pre-response transfer has not created .part yet");
        assert!(lock(&s.manager.inner.running).contains_key(&first.id));

        let (draining_rx, release_cleanup, _open_cleanup) = hold_cleanup_for(&s.manager, first.id);

        // Cancel and immediately re-add with the same name (and also different casing) while first is still draining.
        s.manager.cancel(first.id);
        draining_rx.recv_timeout(Duration::from_secs(3)).expect("first worker reached delete_leftovers");
        assert!(!first.part_path().exists(), "pre-response cancel still has no .part on disk");
        assert!(lock(&s.manager.inner.running).contains_key(&first.id), "draining worker still holds running slot");

        let mut second_req = new_download(&s, &server, "Clip.mp4");
        second_req.source.url = server.url("/second");
        let second = s.manager.add(second_req);
        assert_eq!(
            second.path,
            s.folder.path().join("Downloads").join("Clip (2).mp4"),
            "re-added download must not reuse draining path before delete_leftovers finishes",
        );

        let mut cased_req = new_download(&s, &server, "CLIP.MP4");
        cased_req.source.url = server.url("/second");
        let cased = s.manager.add(cased_req);
        assert_eq!(
            cased.path,
            s.folder.path().join("Downloads").join("CLIP (3).MP4"),
            "draining path reservation must match case-insensitively",
        );

        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        let done_cased = wait_for(&s.manager, cased.id, |st| *st == State::Completed).await;

        // Release the cancelled worker so delete_leftovers runs after second has finished.
        release_cleanup.open();
        first_gate.open();
        wait_for_running_clear(&s.manager, first.id).await;

        assert!(!first.path.exists());
        assert!(!first.part_path().exists());
        assert_eq!(std::fs::read(&done.path).unwrap(), second_content);
        assert_eq!(std::fs::read(&done_cased.path).unwrap(), second_content);

        // Once cleanup finishes, a later add reuses the original name.
        let mut third_req = new_download(&s, &server, "Clip.mp4");
        third_req.source.url = server.url("/second");
        let third = s.manager.add(third_req);
        assert_eq!(third.path, s.folder.path().join("Downloads").join("Clip.mp4"));
        let done_third = wait_for(&s.manager, third.id, |st| *st == State::Completed).await;
        assert_eq!(std::fs::read(&done_third.path).unwrap(), second_content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_single_file_mid_transfer_and_readding_same_name_preserves_new_download() {
        let first_content = body(128 * 1024);
        let second_content = vec![b'B'; 64 * 1024];
        let gate = TestGate::default();
        let _open_gate = gate.open_on_drop();
        let (second_req_tx, second_req_rx) = std::sync::mpsc::channel();
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let gate_bg = gate.clone();
        let hits_bg = hits.clone();
        let on_first = crate::download::testserver::PathHook::new(move |_| {
            if hits_bg.fetch_add(1, Ordering::SeqCst) == 1 {
                let _ = second_req_tx.send(());
                gate_bg.wait();
            }
        });
        let server = TestServer::with_files(
            vec![("/first".into(), first_content), ("/second".into(), second_content.clone())],
            Behaviour {
                cut_first_after: Some(32 * 1024),
                on_path: [("/first".to_string(), on_first)].into(),
                ..Behaviour::default()
            },
        );
        let s = setup(AT_ONCE);
        s.manager.set_http_retry_waits(vec![Duration::ZERO]);

        let mut first_req = new_download(&s, &server, "Clip.mp4");
        first_req.source.url = server.url("/first");
        let first = s.manager.add(first_req);
        second_req_rx.recv_timeout(Duration::from_secs(3)).expect("first download reached retry after writing .part");
        assert!(first.part_path().exists(), "mid-transfer download must have .part on disk");

        let (draining_rx, release_cleanup, _open_cleanup) = hold_cleanup_for(&s.manager, first.id);

        s.manager.cancel(first.id);
        draining_rx.recv_timeout(Duration::from_secs(3)).expect("first worker reached delete_leftovers");

        let mut second_req = new_download(&s, &server, "Clip.mp4");
        second_req.source.url = server.url("/second");
        let second = s.manager.add(second_req);
        assert_eq!(second.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));

        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        release_cleanup.open();
        gate.open();
        wait_for_running_clear(&s.manager, first.id).await;

        assert!(!first.part_path().exists(), "cancelled .part must be deleted");
        assert!(!first.path.exists());
        assert_eq!(std::fs::read(&done.path).unwrap(), second_content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_two_track_download_and_readding_same_name_avoids_half_collisions() {
        let s = setup(AT_ONCE);
        let Some(joiner) = test_joiner(s.folder.path()) else { return };
        s.manager.set_joiner(Some(joiner));
        s.manager.set_http_retry_waits(vec![Duration::ZERO]);

        // Cancel while fetching .sound.part (after .picture is already whole on disk) and re-add immediately.
        let gate = TestGate::default();
        let _open_gate = gate.open_on_drop();
        let (sound_retry_tx, sound_retry_rx) = std::sync::mpsc::channel();
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let gate_bg = gate.clone();
        let hits_bg = hits.clone();
        let on_sound = crate::download::testserver::PathHook::new(move |_| {
            if hits_bg.fetch_add(1, Ordering::SeqCst) == 1 {
                let _ = sound_retry_tx.send(());
                gate_bg.wait();
            }
        });
        let slow_picture = TestServer::start(PICTURE.to_vec(), Behaviour::default());
        let slow_sound = TestServer::start(
            SOUND.to_vec(),
            Behaviour {
                cut_first_after: Some(1024),
                on_path: [("/140".to_string(), on_sound)].into(),
                ..Behaviour::default()
            },
        );
        let fast_picture = TestServer::start(PICTURE.to_vec(), Behaviour::default());
        let fast_sound = TestServer::start(SOUND.to_vec(), Behaviour::default());

        let first = s.manager.add(joined_download(&s, &slow_picture, &slow_sound));
        sound_retry_rx.recv_timeout(Duration::from_secs(3)).expect("first reached sound fetch with .sound.part");
        assert!(first.half("picture").exists(), "picture half should be whole on disk");
        assert!(with_suffix(&first.half("sound"), ".part").exists(), "sound .part should be on disk");
        assert!(!first.part_path().exists(), "final .part does not exist yet during sound fetch");

        let (draining_rx, release_cleanup, _open_cleanup) = hold_cleanup_for(&s.manager, first.id);

        s.manager.cancel(first.id);
        draining_rx.recv_timeout(Duration::from_secs(3)).expect("first two-track worker reached delete_leftovers");

        let second = s.manager.add(joined_download(&s, &fast_picture, &fast_sound));
        assert_eq!(
            second.path,
            s.folder.path().join("Downloads").join("Me at the zoo (240p) (2).mp4"),
            "re-added two-track download must get a distinct path",
        );

        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        release_cleanup.open();
        gate.open();
        wait_for_running_clear(&s.manager, first.id).await;

        assert!(!first.half("picture").exists());
        assert!(!with_suffix(&first.half("sound"), ".part").exists());
        assert!(!first.path.exists());
        assert!(done.path.exists() && file_size(&done.path) > 0);

        // Standalone cancel during picture fetch (.picture.part) cleans up cleanly without re-add.
        let pic_gate = TestGate::default();
        let _open_pic = pic_gate.open_on_drop();
        let (pic_retry_tx, pic_retry_rx) = std::sync::mpsc::channel();
        let pic_hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let pic_gate_bg = pic_gate.clone();
        let pic_hits_bg = pic_hits.clone();
        let on_pic = crate::download::testserver::PathHook::new(move |_| {
            if pic_hits_bg.fetch_add(1, Ordering::SeqCst) == 1 {
                let _ = pic_retry_tx.send(());
                pic_gate_bg.wait();
            }
        });
        let gated_picture = TestServer::start(
            PICTURE.to_vec(),
            Behaviour {
                cut_first_after: Some(1024),
                on_path: [("/133".to_string(), on_pic)].into(),
                ..Behaviour::default()
            },
        );
        let solo = s.manager.add(joined_download(&s, &gated_picture, &fast_sound));
        pic_retry_rx.recv_timeout(Duration::from_secs(3)).expect("solo reached picture retry");
        assert!(with_suffix(&solo.half("picture"), ".part").exists());
        s.manager.cancel(solo.id);
        pic_gate.open();
        wait_for_running_clear(&s.manager, solo.id).await;
        assert!(!with_suffix(&solo.half("picture"), ".part").exists());
        assert!(!solo.half("picture").exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_stream_download_and_readding_same_name_avoids_stream_part_collisions() {
        let s = setup(AT_ONCE);
        let Some(joiner) = test_joiner(s.folder.path()) else { return };
        s.manager.set_joiner(Some(joiner));

        let gate = TestGate::default();
        let _open_gate = gate.open_on_drop();
        let (seg1_tx, seg1_rx) = std::sync::mpsc::channel();
        let gate_bg = gate.clone();
        let on_seg1 = crate::download::testserver::PathHook::new(move |_| {
            let _ = seg1_tx.send(());
            gate_bg.wait();
        });
        let slow_stream = stream_server_with(Behaviour {
            on_path: [("/seg-1.ts".to_string(), on_seg1)].into(),
            ..Behaviour::default()
        });
        let fast_stream = stream_server();

        let first = s.manager.add(stream_download(&s, &slow_stream));
        seg1_rx.recv_timeout(Duration::from_secs(3)).expect("first stream reached seg-1");
        let stream_part = with_suffix(&first.half("stream"), ".part");
        wait_for_file(&stream::log_path(&stream_part)).await;
        assert!(stream_part.exists(), ".stream.part should exist after seg-0");
        assert!(stream::log_path(&stream_part).exists(), ".stream.part.segments should exist after seg-0");
        assert!(!first.part_path().exists(), "final .part does not exist yet during stream fetch");

        let (draining_rx, release_cleanup, _open_cleanup) = hold_cleanup_for(&s.manager, first.id);

        s.manager.cancel(first.id);
        draining_rx.recv_timeout(Duration::from_secs(3)).expect("first stream worker reached delete_leftovers");

        let second = s.manager.add(stream_download(&s, &fast_stream));
        assert_eq!(
            second.path,
            s.folder.path().join("Downloads").join("Clip (720p) (2).mp4"),
            "re-added stream download must get a distinct path",
        );

        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        release_cleanup.open();
        gate.open();
        wait_for_running_clear(&s.manager, first.id).await;

        assert!(!stream_part.exists());
        assert!(!stream::log_path(&stream_part).exists());
        assert!(!first.path.exists());
        assert!(done.path.exists() && file_size(&done.path) > 0);

        // Standalone stream cancel cleans up .stream.part and .segments cleanly.
        let solo_gate = TestGate::default();
        let _open_solo = solo_gate.open_on_drop();
        let (solo_tx, solo_rx) = std::sync::mpsc::channel();
        let solo_gate_bg = solo_gate.clone();
        let on_solo_seg1 = crate::download::testserver::PathHook::new(move |_| {
            let _ = solo_tx.send(());
            solo_gate_bg.wait();
        });
        let solo_server = stream_server_with(Behaviour {
            on_path: [("/seg-1.ts".to_string(), on_solo_seg1)].into(),
            ..Behaviour::default()
        });
        let solo = s.manager.add(stream_download(&s, &solo_server));
        solo_rx.recv_timeout(Duration::from_secs(3)).expect("solo stream reached seg-1");
        let solo_part = with_suffix(&solo.half("stream"), ".part");
        assert!(solo_part.exists());
        s.manager.cancel(solo.id);
        solo_gate.open();
        wait_for_running_clear(&s.manager, solo.id).await;
        assert!(!solo_part.exists());
        assert!(!stream::log_path(&solo_part).exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancelling_archive_during_listing_and_readding_same_account_preserves_stop_sentinel_and_new_files() {
        let entry_bytes = b"fresh archive entry bytes".to_vec();
        let server = TestServer::with_files(vec![("/photo.jpg".into(), entry_bytes.clone())], Behaviour::default());
        let s = setup(AT_ONCE);

        let (first_started_tx, first_started_rx) = std::sync::mpsc::channel();
        let (first_saw_stop_tx, first_saw_stop_rx) = std::sync::mpsc::channel();
        let release_first = TestGate::default();
        let _open_first = release_first.open_on_drop();
        let release_first_bg = release_first.clone();
        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let calls_bg = calls.clone();
        let photo_url = server.url("/photo.jpg");

        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let call = calls_bg.fetch_add(1, Ordering::SeqCst);
            if call == 0 {
                let _ = first_started_tx.send(request.stop.clone());
                let deadline = Instant::now() + Duration::from_secs(3);
                while Instant::now() < deadline {
                    if request.stop.exists() {
                        let _ = first_saw_stop_tx.send(());
                        // Hold here until the second archive has listed and completed, verifying
                        // list_account for the second archive never removes this stop file.
                        release_first_bg.wait();
                        return Ok(Listed::Stopped);
                    }
                    std::thread::sleep(Duration::from_millis(10));
                }
                panic!("first archive lister never saw folder/stop");
            }
            let line = serde_json::json!({"name": "photo.jpg", "url": photo_url}).to_string();
            std::fs::write(&request.list, line).unwrap();
            Ok(Listed::Whole)
        })));

        let first = s.manager.add_archive(new_archive(&s));
        let first_stop_file = first_started_rx.recv_timeout(Duration::from_secs(3)).expect("first lister started");
        let first_folder = zip_archive::folder_of(&first.path);

        s.manager.cancel(first.id);
        let second = s.manager.add_archive(new_archive(&s));
        assert_eq!(
            second.path,
            s.folder.path().join("Downloads").join("someone (Instagram) (2).zip"),
            "re-added archive must use a distinct ZIP and .files folder",
        );

        first_saw_stop_rx.recv_timeout(Duration::from_secs(3)).expect("first lister saw folder/stop");
        let done = wait_for(&s.manager, second.id, |st| *st == State::Completed).await;
        assert!(first_stop_file.exists(), "second archive's list_account must not remove first archive's folder/stop");

        release_first.open();
        wait_for_running_clear(&s.manager, first.id).await;

        assert!(!first_folder.exists(), "cancelled archive's .files folder must be deleted");
        assert!(!first.path.exists());
        assert_eq!(zip_names(&done.path), ["photo.jpg"]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut extracted = Vec::new();
        zip.by_name("photo.jpg").unwrap().read_to_end(&mut extracted).unwrap();
        assert_eq!(extracted, entry_bytes);
    }

    #[test]
    fn finish_avoids_colliding_with_active_sidecars_when_target_exists() {
        let folder = tempfile::tempdir().unwrap();
        let target = folder.path().join("Clip.mp4");
        let part = folder.path().join("Clip.mp4.part");
        std::fs::write(&target, b"existing").unwrap();
        std::fs::write(&part, b"finished bytes").unwrap();
        std::fs::write(folder.path().join("Clip (2).mp4.picture.part"), b"in progress").unwrap();
        std::fs::create_dir_all(folder.path().join("Clip (3).mp4.files")).unwrap();

        let final_path = finish(&part, &target).unwrap();
        assert_eq!(final_path, folder.path().join("Clip (4).mp4"));
        assert_eq!(std::fs::read(&final_path).unwrap(), b"finished bytes");
    }

    #[test]
    fn finish_with_taken_skips_reserved_names_even_without_existing_file() {
        let folder = tempfile::tempdir().unwrap();
        let target = folder.path().join("Clip.mp4");
        let part = folder.path().join("Clip.mp4.part");
        std::fs::write(&part, b"finished bytes").unwrap();

        // Even when Clip.mp4 does not exist on disk, reserved names in `taken` are skipped case-insensitively.
        let taken: HashSet<String> = ["clip.mp4".to_string(), "clip (2).mp4".to_string()].into();
        let final_path = finish_with_taken(&part, &target, &taken).unwrap();
        assert_eq!(final_path, folder.path().join("Clip (3).mp4"));
        assert_eq!(std::fs::read(&final_path).unwrap(), b"finished bytes");
        assert!(!part.exists());
        assert!(!target.exists());

        // When target exists on disk and Clip (2).mp4 is reserved in `taken`, finalization moves to Clip (3).mp4.
        let folder2 = tempfile::tempdir().unwrap();
        let target2 = folder2.path().join("Clip.mp4");
        let part2 = folder2.path().join("Clip.mp4.part");
        std::fs::write(&target2, b"existing").unwrap();
        std::fs::write(&part2, b"new bytes").unwrap();
        let taken2: HashSet<String> = ["clip (2).mp4".to_string()].into();
        let final_path2 = finish_with_taken(&part2, &target2, &taken2).unwrap();
        assert_eq!(final_path2, folder2.path().join("Clip (3).mp4"));
        assert_eq!(std::fs::read(&target2).unwrap(), b"existing");
        assert_eq!(std::fs::read(&final_path2).unwrap(), b"new bytes");
        assert!(!part2.exists());
    }

    #[test]
    fn finish_with_mover_retries_on_already_exists_without_clobbering() {
        let folder = tempfile::tempdir().unwrap();
        let target = folder.path().join("Clip.mp4");
        let part = folder.path().join("Clip.mp4.part");
        std::fs::write(&part, b"finished bytes").unwrap();

        let mut link_attempts = 0usize;
        let final_path = finish_with_mover(
            &part,
            &target,
            &HashSet::new(),
            |src, dst| {
                link_attempts += 1;
                if link_attempts == 1 {
                    // Simulate an external process creating Clip.mp4 right before hard_link.
                    std::fs::write(dst, b"external file").unwrap();
                }
                std::fs::hard_link(src, dst)
            },
            |src, dst| std::fs::rename(src, dst),
        )
        .unwrap();

        assert_eq!(link_attempts, 2);
        assert_eq!(final_path, folder.path().join("Clip (2).mp4"));
        assert_eq!(std::fs::read(&target).unwrap(), b"external file");
        assert_eq!(std::fs::read(&final_path).unwrap(), b"finished bytes");
        assert!(!part.exists());
    }

    #[test]
    fn finish_with_mover_falls_back_to_rename_when_hard_link_unsupported() {
        // Case 1: target does not exist -> falls back to rename at target.
        let folder = tempfile::tempdir().unwrap();
        let target = folder.path().join("Clip.mp4");
        let part = folder.path().join("Clip.mp4.part");
        std::fs::write(&part, b"fat32 bytes").unwrap();

        let mut rename_calls = 0usize;
        let final_path = finish_with_mover(
            &part,
            &target,
            &HashSet::new(),
            |_, _| Err(std::io::Error::new(ErrorKind::Unsupported, "hard links unsupported")),
            |src, dst| {
                rename_calls += 1;
                std::fs::rename(src, dst)
            },
        )
        .unwrap();
        assert_eq!(rename_calls, 1);
        assert_eq!(final_path, target);
        assert_eq!(std::fs::read(&final_path).unwrap(), b"fat32 bytes");
        assert!(!part.exists());

        // Case 2: external file appears before fallback -> re-check skips Clip.mp4 and renames to Clip (2).mp4.
        let folder2 = tempfile::tempdir().unwrap();
        let target2 = folder2.path().join("Clip.mp4");
        let part2 = folder2.path().join("Clip.mp4.part");
        std::fs::write(&part2, b"fat32 bytes 2").unwrap();

        let mut first_call = true;
        let final_path2 = finish_with_mover(
            &part2,
            &target2,
            &HashSet::new(),
            |_, dst| {
                if first_call {
                    first_call = false;
                    std::fs::write(dst, b"appeared concurrently").unwrap();
                }
                Err(std::io::Error::new(ErrorKind::Unsupported, "hard links unsupported"))
            },
            |src, dst| std::fs::rename(src, dst),
        )
        .unwrap();
        assert_eq!(final_path2, folder2.path().join("Clip (2).mp4"));
        assert_eq!(std::fs::read(&target2).unwrap(), b"appeared concurrently");
        assert_eq!(std::fs::read(&final_path2).unwrap(), b"fat32 bytes 2");
        assert!(!part2.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn finish_failure_keeps_task_path_and_part_for_try_again() {
        let content = b"retryable finished bytes".to_vec();
        let server = TestServer::start(content.clone(), Behaviour::default());
        let s = setup(AT_ONCE);
        let downloads = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&downloads).unwrap();

        let (hit_tx, hit_rx) = std::sync::mpsc::channel();
        let release = TestGate::default();
        let _open = release.open_on_drop();
        let release_bg = release.clone();
        s.manager.set_on_before_finish(Some(Arc::new(move |_| {
            let _ = hit_tx.send(());
            release_bg.wait();
        })));

        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        hit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_finish");
        std::fs::write(&task.path, b"occupied before finish").unwrap();
        s.manager.inner.fail_finish_once.store(true, Ordering::SeqCst);
        s.manager.set_on_before_finish(None);
        release.open();

        let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
        assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
        assert_eq!(failed.path, task.path, "task.path must stay unchanged on finish I/O error");
        assert!(failed.part_path().exists(), ".part file must remain for Try again");

        s.manager.retry(task.id);
        let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        assert_eq!(done.path, downloads.join("Clip (2).mp4"));
        assert_eq!(std::fs::read(&task.path).unwrap(), b"occupied before finish");
        assert_eq!(std::fs::read(&done.path).unwrap(), content);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn finalization_respects_reserved_paths_on_first_start_resume_retry_and_restart() {
        let first_bytes = b"first download payload".to_vec();
        let second_bytes = b"second reserved payload".to_vec();

        // 1. First start: Task 1 finishes while Clip.mp4 exists and queued Task 2 reserves Clip (2).mp4 (no .part yet).
        {
            let server = TestServer::with_files(
                vec![("/first".into(), first_bytes.clone()), ("/second".into(), second_bytes.clone())],
                Behaviour::default(),
            );
            let s = setup(1);
            let (hit_tx, hit_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |task| {
                if task.id == 1 {
                    let _ = hit_tx.send(());
                    release_bg.wait();
                }
            })));

            let mut req1 = new_download(&s, &server, "Clip.mp4");
            req1.source.url = server.url("/first");
            let task1 = s.manager.add(req1);
            hit_rx.recv_timeout(Duration::from_secs(3)).expect("first start reached before_finish");

            std::fs::write(&task1.path, b"preexisting clip").unwrap();
            let mut req2 = new_download(&s, &server, "Clip.mp4");
            req2.source.url = server.url("/second");
            let task2 = s.manager.add(req2);
            assert_eq!(task2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
            assert!(!task2.part_path().exists(), "queued task2 has no .part on disk yet");

            release.open();
            let done1 = wait_for(&s.manager, task1.id, |st| *st == State::Completed).await;
            let done2 = wait_for(&s.manager, task2.id, |st| *st == State::Completed).await;
            assert_eq!(done1.path, s.folder.path().join("Downloads").join("Clip (3).mp4"));
            assert_eq!(done2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
            assert_eq!(std::fs::read(&task1.path).unwrap(), b"preexisting clip");
            assert_eq!(std::fs::read(&done1.path).unwrap(), first_bytes);
            assert_eq!(std::fs::read(&done2.path).unwrap(), second_bytes);
        }

        // 2. Resume: paused Task 1 resumes while Clip.mp4 exists and paused Task 2 reserves Clip (2).mp4.
        {
            let full_first = body(96 * 1024);
            let gate = TestGate::default();
            let _open_gate = gate.open_on_drop();
            let (retry_tx, retry_rx) = std::sync::mpsc::channel();
            let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let gate_bg = gate.clone();
            let hits_bg = hits.clone();
            let on_first = crate::download::testserver::PathHook::new(move |_| {
                if hits_bg.fetch_add(1, Ordering::SeqCst) == 1 {
                    let _ = retry_tx.send(());
                    gate_bg.wait();
                }
            });
            let server = TestServer::with_files(
                vec![("/first".into(), full_first.clone()), ("/second".into(), second_bytes.clone())],
                Behaviour {
                    cut_first_after: Some(16 * 1024),
                    on_path: [("/first".to_string(), on_first)].into(),
                    ..Behaviour::default()
                },
            );
            let s = setup(1);
            s.manager.set_http_retry_waits(vec![Duration::ZERO]);

            let mut req1 = new_download(&s, &server, "Clip.mp4");
            req1.source.url = server.url("/first");
            let task1 = s.manager.add(req1);
            retry_rx.recv_timeout(Duration::from_secs(3)).expect("task1 wrote partial bytes");
            s.manager.pause(task1.id);
            gate.open();
            wait_for_running_clear(&s.manager, task1.id).await;
            assert!(task1.part_path().exists());

            // Resume task1 with a before_finish gate; once it finishes transferring, occupy Clip.mp4 and queue task2.
            let (hit_tx, hit_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open_release = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |task| {
                if task.id == task1.id {
                    let _ = hit_tx.send(());
                    release_bg.wait();
                }
            })));
            s.manager.resume(task1.id);
            hit_rx.recv_timeout(Duration::from_secs(3)).expect("resumed task1 reached before_finish");

            std::fs::write(&task1.path, b"preexisting on resume").unwrap();
            let mut req2 = new_download(&s, &server, "Clip.mp4");
            req2.source.url = server.url("/second");
            let task2 = s.manager.add(req2);
            assert_eq!(task2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
            assert!(!task2.part_path().exists());

            release.open();
            let done1 = wait_for(&s.manager, task1.id, |st| *st == State::Completed).await;
            let done2 = wait_for(&s.manager, task2.id, |st| *st == State::Completed).await;
            assert_eq!(done1.path, s.folder.path().join("Downloads").join("Clip (3).mp4"));
            assert_eq!(done2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
            assert_eq!(std::fs::read(&task1.path).unwrap(), b"preexisting on resume");
            assert_eq!(std::fs::read(&done1.path).unwrap(), full_first);
            assert_eq!(std::fs::read(&done2.path).unwrap(), second_bytes);
        }

        // 3. Try again (retry): failed Task 1 retries while Clip.mp4 exists and queued Task 2 reserves Clip (2).mp4.
        {
            let refusing = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
            let fresh_server = TestServer::with_files(
                vec![("/fresh".into(), first_bytes.clone()), ("/second".into(), second_bytes.clone())],
                Behaviour::default(),
            );
            let s = setup(1);
            let task1 = s.manager.add(new_download(&s, &refusing, "Clip.mp4"));
            let failed = wait_for(&s.manager, task1.id, |st| matches!(st, State::Failed(_))).await;
            assert_eq!(failed.state, State::Failed(DownloadError::Http(403)));
            wait_for_running_clear(&s.manager, task1.id).await;

            let (hit_tx, hit_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open_release = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |task| {
                if task.id == task1.id {
                    let _ = hit_tx.send(());
                    release_bg.wait();
                }
            })));
            fresh_on_retry(
                &s,
                Fresh {
                    source: Source { url: fresh_server.url("/fresh"), ..Source::default() },
                    sound: None,
                    subtitles: None,
                },
            );
            s.manager.retry(task1.id);
            hit_rx.recv_timeout(Duration::from_secs(3)).expect("retried task1 reached before_finish");

            std::fs::write(&task1.path, b"preexisting on retry").unwrap();
            let mut req2 = new_download(&s, &fresh_server, "Clip.mp4");
            req2.source.url = fresh_server.url("/second");
            let task2 = s.manager.add(req2);
            assert_eq!(task2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
            assert!(!task2.part_path().exists());

            release.open();
            let done1 = wait_for(&s.manager, task1.id, |st| *st == State::Completed).await;
            let done2 = wait_for(&s.manager, task2.id, |st| *st == State::Completed).await;
            assert_eq!(done1.path, s.folder.path().join("Downloads").join("Clip (3).mp4"));
            assert_eq!(done2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
            assert_eq!(std::fs::read(&task1.path).unwrap(), b"preexisting on retry");
            assert_eq!(std::fs::read(&done1.path).unwrap(), first_bytes);
            assert_eq!(std::fs::read(&done2.path).unwrap(), second_bytes);
        }

        // 4. Restored after restart: both Task 1 (Clip.mp4) and Task 2 (Clip (2).mp4, no .part) come back Paused.
        {
            let server = TestServer::with_files(
                vec![("/first".into(), first_bytes.clone()), ("/second".into(), second_bytes.clone())],
                Behaviour::default(),
            );
            let folder = tempfile::tempdir().unwrap();
            let store = folder.path().join("data").join("downloads.json");
            let downloads = folder.path().join("Downloads");
            std::fs::create_dir_all(store.parent().unwrap()).unwrap();
            std::fs::create_dir_all(&downloads).unwrap();

            let path1 = downloads.join("Clip.mp4");
            let path2 = downloads.join("Clip (2).mp4");
            let restored_json = serde_json::json!([
                {
                    "id": 1,
                    "title": "Clip 1",
                    "page_url": "https://example.com/1",
                    "choice": "Audio only",
                    "kind": "audio",
                    "path": path1,
                    "source": { "url": server.url("/first") },
                    "thumbnail": null,
                    "group": null,
                    "state": "paused",
                    "done": 0,
                    "total": null,
                    "added": 1700000000
                },
                {
                    "id": 2,
                    "title": "Clip 2",
                    "page_url": "https://example.com/2",
                    "choice": "Audio only",
                    "kind": "audio",
                    "path": path2,
                    "source": { "url": server.url("/second") },
                    "thumbnail": null,
                    "group": null,
                    "state": "paused",
                    "done": 0,
                    "total": null,
                    "added": 1700000001
                }
            ]);
            std::fs::write(&store, serde_json::to_vec_pretty(&restored_json).unwrap()).unwrap();
            std::fs::write(&path1, b"preexisting after restart").unwrap();

            let reopened = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
            assert!(!with_suffix(&path2, ".part").exists());

            reopened.resume(1);
            let done1 = wait_for(&reopened, 1, |st| *st == State::Completed).await;
            assert_eq!(done1.path, downloads.join("Clip (3).mp4"));
            assert_eq!(std::fs::read(&path1).unwrap(), b"preexisting after restart");
            assert_eq!(std::fs::read(&done1.path).unwrap(), first_bytes);

            reopened.resume(2);
            let done2 = wait_for(&reopened, 2, |st| *st == State::Completed).await;
            assert_eq!(done2.path, path2);
            assert_eq!(std::fs::read(&done2.path).unwrap(), second_bytes);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn finalization_skips_draining_cancelled_task_path() {
        let second_gate = TestGate::default();
        let _open_second = second_gate.open_on_drop();
        let (arrived_tx, arrived_rx) = std::sync::mpsc::channel();
        let second_gate_bg = second_gate.clone();
        let on_second = crate::download::testserver::PathHook::new(move |_| {
            let _ = arrived_tx.send(());
            second_gate_bg.wait();
        });
        let first_bytes = b"first bytes avoiding draining".to_vec();
        let server = TestServer::with_files(
            vec![("/first".into(), first_bytes.clone()), ("/second".into(), b"cancelled".to_vec())],
            Behaviour { on_path: [("/second".to_string(), on_second)].into(), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);

        let (finish_tx, finish_rx) = std::sync::mpsc::channel();
        let release_finish = TestGate::default();
        let _open_finish = release_finish.open_on_drop();
        let release_finish_bg = release_finish.clone();
        s.manager.set_on_before_finish(Some(Arc::new(move |task| {
            if task.id == 1 {
                let _ = finish_tx.send(());
                release_finish_bg.wait();
            }
        })));

        let mut req1 = new_download(&s, &server, "Clip.mp4");
        req1.source.url = server.url("/first");
        let task1 = s.manager.add(req1);
        finish_rx.recv_timeout(Duration::from_secs(3)).expect("task1 reached before_finish");

        // Occupy Clip.mp4 on disk, add task2 (gets Clip (2).mp4), then cancel task2 while holding it in draining cleanup.
        std::fs::write(&task1.path, b"occupied clip").unwrap();
        let mut req2 = new_download(&s, &server, "Clip.mp4");
        req2.source.url = server.url("/second");
        let task2 = s.manager.add(req2);
        assert_eq!(task2.path, s.folder.path().join("Downloads").join("Clip (2).mp4"));
        arrived_rx.recv_timeout(Duration::from_secs(3)).expect("task2 reached server pre-response");
        assert!(!task2.part_path().exists());

        let (draining_rx, release_cleanup, _open_cleanup) = hold_cleanup_for(&s.manager, task2.id);
        s.manager.cancel(task2.id);
        draining_rx.recv_timeout(Duration::from_secs(3)).expect("task2 draining in delete_leftovers");
        assert!(s.manager.get(task2.id).is_none());
        assert!(lock(&s.manager.inner.running).contains_key(&task2.id));

        // Release task1: it must see task2's draining path in Inner::running and choose Clip (3).mp4.
        release_finish.open();
        let done1 = wait_for(&s.manager, task1.id, |st| *st == State::Completed).await;
        release_cleanup.open();
        second_gate.open();
        wait_for_running_clear(&s.manager, task2.id).await;

        assert_eq!(done1.path, s.folder.path().join("Downloads").join("Clip (3).mp4"));
        assert_eq!(std::fs::read(&task1.path).unwrap(), b"occupied clip");
        assert_eq!(std::fs::read(&done1.path).unwrap(), first_bytes);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn concurrent_completions_colliding_on_fallback_path_never_overwrite_each_other() {
        let bytes_a = b"payload from download A".to_vec();
        let bytes_b = b"payload from download B".to_vec();
        let server = TestServer::with_files(
            vec![("/a".into(), bytes_a.clone()), ("/b".into(), bytes_b.clone())],
            Behaviour::default(),
        );
        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        let downloads = folder.path().join("Downloads");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        std::fs::create_dir_all(&downloads).unwrap();

        let path_a = downloads.join("Clip.mp4");
        let path_b = downloads.join("Clip (2).mp4");
        // Seed two tasks whose original paths are both occupied on disk, so both must pick fallback names at once.
        let seeded = serde_json::json!([
            {
                "id": 1,
                "title": "Clip A",
                "page_url": "https://example.com/a",
                "choice": "Audio only",
                "kind": "audio",
                "path": path_a,
                "source": { "url": server.url("/a") },
                "thumbnail": null,
                "group": null,
                "state": "paused",
                "done": 0,
                "total": null,
                "added": 1700000000
            },
            {
                "id": 2,
                "title": "Clip B",
                "page_url": "https://example.com/b",
                "choice": "Audio only",
                "kind": "audio",
                "path": path_b,
                "source": { "url": server.url("/b") },
                "thumbnail": null,
                "group": null,
                "state": "paused",
                "done": 0,
                "total": null,
                "added": 1700000001
            }
        ]);
        std::fs::write(&store, serde_json::to_vec_pretty(&seeded).unwrap()).unwrap();
        std::fs::write(&path_a, b"existing A").unwrap();
        std::fs::write(&path_b, b"existing B").unwrap();

        let manager = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let barrier_bg = barrier.clone();
        manager.set_on_before_finish(Some(Arc::new(move |_| {
            barrier_bg.wait();
        })));

        manager.resume(1);
        manager.resume(2);
        let done_a = wait_for(&manager, 1, |st| *st == State::Completed).await;
        let done_b = wait_for(&manager, 2, |st| *st == State::Completed).await;

        assert_ne!(done_a.path, done_b.path, "concurrent completions must land on distinct paths");
        assert_eq!(std::fs::read(&path_a).unwrap(), b"existing A");
        assert_eq!(std::fs::read(&path_b).unwrap(), b"existing B");
        assert_eq!(std::fs::read(&done_a.path).unwrap(), bytes_a);
        assert_eq!(std::fs::read(&done_b.path).unwrap(), bytes_b);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn late_cancel_before_finish_and_before_commit_never_deletes_another_downloads_file() {
        let server = TestServer::start(b"cancelled download payload".to_vec(), Behaviour::default());

        // Case A: cancel arrives after transfer completes but before finish_file acquires locks.
        {
            let s = setup(AT_ONCE);
            let (hit_tx, hit_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |_| {
                let _ = hit_tx.send(());
                release_bg.wait();
            })));

            let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
            hit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_finish");

            // Another completed download owns Clip.mp4 on disk.
            std::fs::write(&task.path, b"other completed download").unwrap();
            s.manager.cancel(task.id);
            release.open();
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(
                std::fs::read(&task.path).unwrap(),
                b"other completed download",
                "late cancel before finish_file must never delete another download's file",
            );
            assert!(!task.part_path().exists(), "cancelled task .part must be cleaned up");
            assert!(
                !s.folder.path().join("Downloads").join("Clip (2).mp4").exists(),
                "cancelled task must not rename into a fallback path",
            );
        }

        // Case B: cancel arrives after finish_file moved to an exclusive fallback path, before commit_completed.
        {
            let s = setup(AT_ONCE);
            let (finish_tx, finish_rx) = std::sync::mpsc::channel();
            let release_finish = TestGate::default();
            let _open_finish = release_finish.open_on_drop();
            let release_finish_bg = release_finish.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |_| {
                let _ = finish_tx.send(());
                release_finish_bg.wait();
            })));

            let (commit_tx, commit_rx) = std::sync::mpsc::channel();
            let release_commit = TestGate::default();
            let _open_commit = release_commit.open_on_drop();
            let release_commit_bg = release_commit.clone();
            s.manager.set_on_before_commit(Some(Arc::new(move |_| {
                let _ = commit_tx.send(());
                release_commit_bg.wait();
            })));

            let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
            finish_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_finish");

            // Another completed download owns Clip.mp4; finish_file will claim Clip (2).mp4 exclusively.
            std::fs::write(&task.path, b"other completed download").unwrap();
            release_finish.open();
            commit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_commit");

            let exclusive = s.folder.path().join("Downloads").join("Clip (2).mp4");
            assert!(exclusive.exists(), "finish_file must have moved .part to exclusive Clip (2).mp4");

            s.manager.cancel(task.id);
            release_commit.open();
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(
                std::fs::read(&task.path).unwrap(),
                b"other completed download",
                "late cancel before commit_completed must leave other download's file untouched",
            );
            assert!(!exclusive.exists(), "late cancel must remove only the cancelled task's own exclusive file");
            assert!(!task.part_path().exists(), "cancelled task .part must be gone");
        }
    }

    #[test]
    fn move_without_clobber_refuses_to_overwrite_existing_file_and_keeps_source() {
        // Hard-link path: moves when destination is free.
        let folder = tempfile::tempdir().unwrap();
        let src = folder.path().join("Clip.mp4");
        let dst = folder.path().join("Clip.mp4.part");
        std::fs::write(&src, b"finished bytes").unwrap();
        move_without_clobber(&src, &dst).unwrap();
        assert!(!src.exists());
        assert_eq!(std::fs::read(&dst).unwrap(), b"finished bytes");

        // Hard-link path: refuses to overwrite when destination exists, keeping both intact.
        let src2 = folder.path().join("Clip2.mp4");
        let dst2 = folder.path().join("Clip2.mp4.part");
        std::fs::write(&src2, b"finished bytes 2").unwrap();
        std::fs::write(&dst2, b"existing part").unwrap();
        let err = move_without_clobber(&src2, &dst2).unwrap_err();
        assert_eq!(err.kind(), ErrorKind::AlreadyExists);
        assert_eq!(std::fs::read(&src2).unwrap(), b"finished bytes 2");
        assert_eq!(std::fs::read(&dst2).unwrap(), b"existing part");

        // Fallback rename path (FAT32/exFAT): refuses to overwrite when destination exists.
        let src3 = folder.path().join("Clip3.mp4");
        let dst3 = folder.path().join("Clip3.mp4.part");
        std::fs::write(&src3, b"fat32 finished").unwrap();
        std::fs::write(&dst3, b"fat32 existing").unwrap();
        let mut rename_called = false;
        let err = move_without_clobber_with(
            &src3,
            &dst3,
            |_, _| Err(std::io::Error::new(ErrorKind::Unsupported, "no hard links")),
            |s, d| {
                rename_called = true;
                std::fs::rename(s, d)
            },
        )
        .unwrap_err();
        assert_eq!(err.kind(), ErrorKind::AlreadyExists);
        assert!(!rename_called, "fallback must not rename over an existing destination");
        assert_eq!(std::fs::read(&src3).unwrap(), b"fat32 finished");
        assert_eq!(std::fs::read(&dst3).unwrap(), b"fat32 existing");

        // Fallback rename path: moves when destination is free.
        std::fs::remove_file(&dst3).unwrap();
        move_without_clobber_with(
            &src3,
            &dst3,
            |_, _| Err(std::io::Error::new(ErrorKind::Unsupported, "no hard links")),
            |s, d| std::fs::rename(s, d),
        )
        .unwrap();
        assert!(!src3.exists());
        assert_eq!(std::fs::read(&dst3).unwrap(), b"fat32 finished");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn transient_save_rename_lock_retries_and_completes_all_download_kinds() {
        // 1. Single-file: transient PermissionDenied twice, plus verify tasks & running stay unlocked during wait.
        {
            let content = b"single file transient retry payload".to_vec();
            let server = TestServer::start(content.clone(), Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 4]);

            let attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let attempts_bg = attempts.clone();
            let (paused_tx, paused_rx) = std::sync::mpsc::channel();
            let gate = TestGate::default();
            let _open_gate = gate.open_on_drop();
            let gate_bg = gate.clone();

            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) {
                    let n = attempts_bg.fetch_add(1, Ordering::SeqCst);
                    if n == 0 {
                        let _ = paused_tx.send(());
                        gate_bg.wait();
                        return Err(std::io::Error::new(ErrorKind::PermissionDenied, "transient lock 1"));
                    }
                    if n == 1 {
                        return Err(std::io::Error::new(ErrorKind::ResourceBusy, "transient lock 2"));
                    }
                }
                std::fs::rename(src, dst)
            })));

            let task = s.manager.add(new_download(&s, &server, "Transient.mp4"));
            paused_rx.recv_timeout(Duration::from_secs(3)).expect("hit completion rename");

            // While save_tasks is blocked in rename_store, neither `running` nor `tasks` is held.
            assert!(lock(&s.manager.inner.running).contains_key(&task.id));
            assert_eq!(s.manager.get(task.id).unwrap().state, State::Downloading);
            gate.open();

            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            wait_for_running_clear(&s.manager, task.id).await;
            assert_eq!(attempts.load(Ordering::SeqCst), 3, "two transient errors followed by success");
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert!(!done.part_path().exists());
            assert!(!saving_path_for(&s.folder.path().join("data").join("downloads.json")).exists());
            let persisted = load_tasks_from(&s.folder.path().join("data").join("downloads.json")).unwrap();
            assert_eq!(persisted[0].state, State::Completed);
        }

        // 2. Joined download: transient rename failure recovers and removes .picture / .sound.
        {
            let s = setup(AT_ONCE);
            let Some(j) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(j));
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 4]);

            let attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let attempts_bg = attempts.clone();
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) && attempts_bg.fetch_add(1, Ordering::SeqCst) < 2 {
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "transient lock"));
                }
                std::fs::rename(src, dst)
            })));

            let picture = TestServer::with_files(vec![("/133".into(), PICTURE.to_vec())], Behaviour::default());
            let sound = TestServer::with_files(vec![("/140".into(), SOUND.to_vec())], Behaviour::default());
            let task = s.manager.add(joined_download(&s, &picture, &sound));
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(attempts.load(Ordering::SeqCst), 3);
            assert!(done.path.exists());
            assert!(!done.part_path().exists());
            assert!(!done.half("picture").exists());
            assert!(!done.half("sound").exists());
        }

        // 3. Stream download: transient rename failure recovers and removes .stream.
        {
            let s = setup(AT_ONCE);
            let Some(j) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(j));
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 4]);

            let attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let attempts_bg = attempts.clone();
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) && attempts_bg.fetch_add(1, Ordering::SeqCst) < 2 {
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "transient lock"));
                }
                std::fs::rename(src, dst)
            })));

            let server = stream_server();
            let task = s.manager.add(stream_download(&s, &server));
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(attempts.load(Ordering::SeqCst), 3);
            assert!(done.path.exists());
            assert!(!done.part_path().exists());
            assert!(!done.half("stream").exists());
        }

        // 4. Archive download: transient rename failure recovers and removes .zip.files/.
        {
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 4]);
            let entry_bytes = b"archive photo bytes".to_vec();
            let server = TestServer::with_files(vec![("/photo.jpg".into(), entry_bytes.clone())], Behaviour::default());
            let photo_url = server.url("/photo.jpg");
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let line = serde_json::json!({"name": "photo.jpg", "url": photo_url}).to_string();
                std::fs::write(&request.list, line).unwrap();
                Ok(Listed::Whole)
            })));

            let attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let attempts_bg = attempts.clone();
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) && attempts_bg.fetch_add(1, Ordering::SeqCst) < 2 {
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "transient lock"));
                }
                std::fs::rename(src, dst)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(attempts.load(Ordering::SeqCst), 3);
            assert!(done.path.exists());
            assert!(!done.part_path().exists());
            assert!(!zip_archive::folder_of(&done.path).exists());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn persistent_save_failure_rolls_back_and_fails_without_duplicates_across_all_download_kinds() {
        // 1. Single-file (PermissionDenied -> CantWrite, then StorageFull -> StorageFull without retries).
        {
            let content = b"persistent save failure payload".to_vec();
            let server = TestServer::start(content.clone(), Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 3]);

            let attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let attempts_bg = attempts.clone();
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) {
                    attempts_bg.fetch_add(1, Ordering::SeqCst);
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
                }
                std::fs::rename(src, dst)
            })));

            let task = s.manager.add(new_download(&s, &server, "Persist.mp4"));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert_eq!(attempts.load(Ordering::SeqCst), 4, "1 initial + 3 retries");
            assert_eq!(failed.path, task.path);
            assert!(!task.path.exists(), "finished file must be rolled back to .part");
            assert_eq!(std::fs::read(task.part_path()).unwrap(), content);
            assert!(!saving_path_for(&s.folder.path().join("data").join("downloads.json")).exists());
            assert!(
                !s.events
                    .lock()
                    .unwrap()
                    .iter()
                    .any(|e| matches!(e, Event::Changed(t) if t.id == task.id && t.state == State::Completed)),
                "must never emit Completed when save_tasks fails",
            );

            // Non-transient StorageFull fails immediately (1 attempt) and maps to DownloadError::StorageFull.
            let full_attempts = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let full_attempts_bg = full_attempts.clone();
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) {
                    full_attempts_bg.fetch_add(1, Ordering::SeqCst);
                    return Err(std::io::Error::from(ErrorKind::StorageFull));
                }
                std::fs::rename(src, dst)
            })));
            s.manager.retry(task.id);
            let full_failed =
                wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::StorageFull)).await;
            wait_for_running_clear(&s.manager, task.id).await;
            assert_eq!(full_attempts.load(Ordering::SeqCst), 1, "StorageFull is not retried");
            assert_eq!(full_failed.path, task.path);
            assert_eq!(std::fs::read(task.part_path()).unwrap(), content);

            // Clearing the save failure lets Try again finish at the original path with no duplicate.
            s.manager.set_on_save_rename(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, task.path);
            assert_eq!(std::fs::read(&done.path).unwrap(), content);
            assert!(!done.part_path().exists());
            assert!(!s.folder.path().join("Downloads").join("Persist (2).mp4").exists());
        }

        // 2. Joined download: intermediates (.picture & .sound) stay intact, retry completes without duplicate.
        {
            let s = setup(AT_ONCE);
            let Some(j) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(j));
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 2]);
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) {
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
                }
                std::fs::rename(src, dst)
            })));

            let picture = TestServer::with_files(vec![("/133".into(), PICTURE.to_vec())], Behaviour::default());
            let sound = TestServer::with_files(vec![("/140".into(), SOUND.to_vec())], Behaviour::default());
            let task = s.manager.add(joined_download(&s, &picture, &sound));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert!(!task.path.exists());
            assert!(task.part_path().exists());
            assert!(task.half("picture").exists(), "picture half must stay intact on save failure");
            assert!(task.half("sound").exists(), "sound half must stay intact on save failure");

            s.manager.set_on_save_rename(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, task.path);
            assert!(done.path.exists());
            assert!(!done.part_path().exists());
            assert!(!done.half("picture").exists());
            assert!(!done.half("sound").exists());
        }

        // 3. Stream download: .stream intermediate stays intact, retry completes without duplicate.
        {
            let s = setup(AT_ONCE);
            let Some(j) = test_joiner(s.folder.path()) else { return };
            s.manager.set_joiner(Some(j));
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 2]);
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) {
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
                }
                std::fs::rename(src, dst)
            })));

            let server = stream_server();
            let task = s.manager.add(stream_download(&s, &server));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert!(!task.path.exists());
            assert!(task.part_path().exists());
            assert!(task.half("stream").exists(), "stream half must stay intact on save failure");

            s.manager.set_on_save_rename(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, task.path);
            assert!(done.path.exists());
            assert!(!done.part_path().exists());
            assert!(!done.half("stream").exists());
        }

        // 4. Archive download: .zip.files/ stays intact, retry completes without duplicate.
        {
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO; 2]);
            let entry_bytes = b"archive retry bytes".to_vec();
            let server = TestServer::with_files(vec![("/photo.jpg".into(), entry_bytes.clone())], Behaviour::default());
            let photo_url = server.url("/photo.jpg");
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let line = serde_json::json!({"name": "photo.jpg", "url": photo_url}).to_string();
                std::fs::write(&request.list, line).unwrap();
                Ok(Listed::Whole)
            })));
            s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
                if tasks.iter().any(|t| t.state == State::Completed) {
                    return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
                }
                std::fs::rename(src, dst)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert!(!task.path.exists());
            assert!(task.part_path().exists());
            assert!(zip_archive::folder_of(&task.path).exists(), "archive .files folder must stay intact");

            s.manager.set_on_save_rename(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, task.path);
            assert!(done.path.exists());
            assert!(!done.part_path().exists());
            assert!(!zip_archive::folder_of(&done.path).exists());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn persistent_save_failure_with_fallback_name_restores_original_path_and_part_for_all_entry_paths() {
        let payload = b"fallback rollback payload bytes".to_vec();
        let fail_completed_save: SaveRenameHook = Arc::new(|src, dst, tasks| {
            if tasks.iter().any(|t| t.state == State::Completed) {
                return Err(std::io::Error::new(ErrorKind::PermissionDenied, "locked"));
            }
            std::fs::rename(src, dst)
        });

        // 1. First start + Try again + restart: Clip.mp4 is occupied before finish, so finish_file claims Clip (2).mp4;
        //    save failure must roll Clip (2).mp4 back to Clip.mp4.part and restore task.path to Clip.mp4.
        {
            let server = TestServer::start(payload.clone(), Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);
            s.manager.set_on_save_rename(Some(fail_completed_save.clone()));

            let (hit_tx, hit_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |_| {
                let _ = hit_tx.send(());
                release_bg.wait();
            })));

            let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
            hit_rx.recv_timeout(Duration::from_secs(3)).expect("first start hit before_finish");
            std::fs::write(&task.path, b"preexisting clip").unwrap();
            s.manager.set_on_before_finish(None);
            release.open();

            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;
            let fallback = s.folder.path().join("Downloads").join("Clip (2).mp4");
            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert_eq!(failed.path, task.path, "task.path must be restored to original path");
            assert!(!fallback.exists(), "fallback file must be rolled back");
            assert_eq!(std::fs::read(task.part_path()).unwrap(), payload);
            assert_eq!(std::fs::read(&task.path).unwrap(), b"preexisting clip");

            // Try again completes into Clip (2).mp4 with no Clip (3).mp4 duplicate.
            s.manager.set_on_save_rename(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, fallback);
            assert_eq!(std::fs::read(&done.path).unwrap(), payload);
            assert!(!s.folder.path().join("Downloads").join("Clip (3).mp4").exists());
        }

        // 2. Resume -> persistent save failure -> restart -> retry: no duplicate file created.
        {
            let full = body(64 * 1024);
            let gate = TestGate::default();
            let _open_gate = gate.open_on_drop();
            let (retry_tx, retry_rx) = std::sync::mpsc::channel();
            let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
            let gate_bg = gate.clone();
            let hits_bg = hits.clone();
            let on_file = crate::download::testserver::PathHook::new(move |_| {
                if hits_bg.fetch_add(1, Ordering::SeqCst) == 1 {
                    let _ = retry_tx.send(());
                    gate_bg.wait();
                }
            });
            let server = TestServer::with_files(
                vec![("/file".into(), full.clone())],
                Behaviour {
                    cut_first_after: Some(16 * 1024),
                    on_path: [("/file".to_string(), on_file)].into(),
                    ..Behaviour::default()
                },
            );
            let s = setup(AT_ONCE);
            s.manager.set_http_retry_waits(vec![Duration::ZERO]);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);

            let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
            retry_rx.recv_timeout(Duration::from_secs(3)).expect("partial bytes written");
            s.manager.pause(task.id);
            gate.open();
            wait_for_running_clear(&s.manager, task.id).await;

            std::fs::write(&task.path, b"occupied before resume").unwrap();
            s.manager.set_on_save_rename(Some(fail_completed_save.clone()));
            s.manager.resume(task.id);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;
            let fallback = s.folder.path().join("Downloads").join("Clip (2).mp4");
            assert_eq!(failed.path, task.path);
            assert!(!fallback.exists());
            assert_eq!(std::fs::read(task.part_path()).unwrap(), full);

            // Simulate app restart: reopen store and retry/resume from the rolled-back .part.
            let reopened = Manager::with_limit(
                s.folder.path().join("data").join("downloads.json"),
                Client::new(),
                Handle::current(),
                Box::new(|_| {}),
                AT_ONCE,
            );
            let restored = reopened.get(task.id).unwrap();
            assert_eq!(restored.path, task.path);
            assert_eq!(std::fs::read(restored.part_path()).unwrap(), full);
            match restored.state {
                State::Failed(_) => reopened.retry(task.id),
                State::Paused => reopened.resume(task.id),
                other => panic!("unexpected state after restart: {other:?}"),
            }
            let done = wait_for(&reopened, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, fallback);
            assert_eq!(std::fs::read(&done.path).unwrap(), full);
            assert!(!s.folder.path().join("Downloads").join("Clip (3).mp4").exists());
        }

        // 3. Try again (after 403 refresh) -> persistent save failure -> Try again succeeds without duplicate.
        {
            let refusing = TestServer::start(Vec::new(), Behaviour { status: Some(403), ..Behaviour::default() });
            let fresh_server = TestServer::start(payload.clone(), Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);

            let task = s.manager.add(new_download(&s, &refusing, "Clip.mp4"));
            wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::Http(403))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            std::fs::create_dir_all(task.path.parent().unwrap()).unwrap();
            std::fs::write(&task.path, b"occupied before retry").unwrap();
            fresh_on_retry(
                &s,
                Fresh {
                    source: Source { url: fresh_server.url("/file"), ..Source::default() },
                    sound: None,
                    subtitles: None,
                },
            );
            s.manager.set_on_save_rename(Some(fail_completed_save));
            s.manager.retry(task.id);
            let failed = wait_for(&s.manager, task.id, |st| *st == State::Failed(DownloadError::CantWrite)).await;
            wait_for_running_clear(&s.manager, task.id).await;

            let fallback = s.folder.path().join("Downloads").join("Clip (2).mp4");
            assert_eq!(failed.path, task.path);
            assert!(!fallback.exists());
            assert_eq!(std::fs::read(task.part_path()).unwrap(), payload);

            s.manager.set_on_save_rename(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
            assert_eq!(done.path, fallback);
            assert_eq!(std::fs::read(&done.path).unwrap(), payload);
            assert!(!s.folder.path().join("Downloads").join("Clip (3).mp4").exists());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn rollback_failure_and_existing_part_keep_finished_bytes_intact() {
        let payload = b"finished bytes that must never be deleted on rollback failure".to_vec();
        let fail_completed_save: SaveRenameHook = Arc::new(|src, dst, tasks| {
            if tasks.iter().any(|t| t.state == State::Completed) {
                return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
            }
            std::fs::rename(src, dst)
        });

        // Case A: injected rollback I/O failure keeps finished bytes at target and still transitions to Failed.
        {
            let server = TestServer::start(payload.clone(), Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);
            s.manager.set_on_save_rename(Some(fail_completed_save.clone()));
            s.manager.inner.fail_rollback_once.store(true, Ordering::SeqCst);

            let task = s.manager.add(new_download(&s, &server, "KeepBytes.mp4"));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert_eq!(failed.path, task.path);
            assert_eq!(std::fs::read(&task.path).unwrap(), payload, "finished bytes must stay intact");
        }

        // Case B: if another file appears at .part before rollback, rollback never overwrites it and keeps finished bytes.
        {
            let server = TestServer::start(payload.clone(), Behaviour::default());
            let s = setup(AT_ONCE);
            s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);
            s.manager.set_on_save_rename(Some(fail_completed_save));
            s.manager.set_on_before_commit(Some(Arc::new(|task| {
                // External file appears at .part after finish_file moved the original .part away.
                std::fs::write(task.part_path(), b"do not clobber").unwrap();
            })));

            let task = s.manager.add(new_download(&s, &server, "NoClobber.mp4"));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
            wait_for_running_clear(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::CantWrite));
            assert_eq!(failed.path, task.path);
            assert_eq!(std::fs::read(task.part_path()).unwrap(), b"do not clobber");
            assert_eq!(std::fs::read(&task.path).unwrap(), payload, "finished bytes must stay intact");
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancel_during_failing_completion_save_still_stands() {
        let server = TestServer::start(b"cancelled while save failing".to_vec(), Behaviour::default());
        let s = setup(AT_ONCE);
        s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);

        let (finish_tx, finish_rx) = std::sync::mpsc::channel();
        let release_finish = TestGate::default();
        let _open_finish = release_finish.open_on_drop();
        let release_finish_bg = release_finish.clone();
        s.manager.set_on_before_finish(Some(Arc::new(move |_| {
            let _ = finish_tx.send(());
            release_finish_bg.wait();
        })));

        let (save_tx, save_rx) = std::sync::mpsc::channel();
        let release_save = TestGate::default();
        let _open_save = release_save.open_on_drop();
        let release_save_bg = release_save.clone();
        let signaled = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let signaled_bg = signaled.clone();
        s.manager.set_on_save_rename(Some(Arc::new(move |src, dst, tasks| {
            if tasks.iter().any(|t| t.state == State::Completed) {
                if !signaled_bg.swap(true, Ordering::SeqCst) {
                    let _ = save_tx.send(());
                    release_save_bg.wait();
                }
                return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
            }
            std::fs::rename(src, dst)
        })));

        let task = s.manager.add(new_download(&s, &server, "Clip.mp4"));
        finish_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_finish");
        // Another completed download owns Clip.mp4, so finish_file claims exclusive Clip (2).mp4.
        std::fs::write(&task.path, b"other download's file").unwrap();
        release_finish.open();

        save_rx.recv_timeout(Duration::from_secs(3)).expect("entered completion save_tasks");
        let exclusive = s.folder.path().join("Downloads").join("Clip (2).mp4");
        assert!(exclusive.exists());

        // Cancel lands while completion save is in flight and about to fail.
        let manager_for_cancel = s.manager.clone();
        let cancel_handle = tokio::task::spawn_blocking(move || manager_for_cancel.cancel(task.id));
        // Wait until take() has removed the task from `tasks` (take() blocks on save_lock only AFTER removing it).
        for _ in 0..400 {
            if s.manager.get(task.id).is_none() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert!(s.manager.get(task.id).is_none());

        release_save.open();
        cancel_handle.await.unwrap();
        wait_for_running_clear(&s.manager, task.id).await;

        assert!(s.manager.get(task.id).is_none(), "cancel must still stand");
        assert_eq!(std::fs::read(&task.path).unwrap(), b"other download's file");
        assert!(!exclusive.exists(), "cancelled task's exclusive finished file must be removed");
        assert!(!task.part_path().exists(), "cancelled task's .part must be gone");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn startup_sweeps_completed_leftovers_without_touching_own_or_unfinished_downloads() {
        let folder = tempfile::tempdir().unwrap();
        let store = folder.path().join("data").join("downloads.json");
        let downloads = folder.path().join("Downloads");
        std::fs::create_dir_all(store.parent().unwrap()).unwrap();
        std::fs::create_dir_all(&downloads).unwrap();

        let done_single = downloads.join("Done.mp4");
        let done_joined = downloads.join("Joined.mp4");
        let done_stream = downloads.join("Stream.mp4");
        let done_archive = downloads.join("acct (Instagram).zip");
        let own_file = downloads.join("Own.mp4");
        let shared_completed = downloads.join("Shared.mp4");
        let shared_unfinished = downloads.join("shared.mp4");
        let shared_archive = downloads.join("shared (Instagram).zip");

        // Final files
        for f in [&done_single, &done_joined, &done_stream, &done_archive, &own_file] {
            std::fs::write(f, b"final bytes").unwrap();
        }

        // Leftovers for completed non-own tasks (MUST be swept on startup)
        let single_part = with_suffix(&done_single, ".part");
        let single_log = pieces::log_path(&single_part);
        std::fs::write(&single_part, b"stale part").unwrap();
        std::fs::write(&single_log, b"0\n").unwrap();

        let joined_pic = with_suffix(&done_joined, ".picture");
        let joined_snd = with_suffix(&done_joined, ".sound");
        let joined_pic_part = with_suffix(&joined_pic, ".part");
        std::fs::write(&joined_pic, b"pic").unwrap();
        std::fs::write(&joined_snd, b"snd").unwrap();
        std::fs::write(&joined_pic_part, b"pic part").unwrap();

        let stream_half = with_suffix(&done_stream, ".stream");
        let stream_part = with_suffix(&stream_half, ".part");
        let stream_log = stream::log_path(&stream_part);
        std::fs::write(&stream_half, b"ts").unwrap();
        std::fs::write(&stream_part, b"ts part").unwrap();
        std::fs::write(&stream_log, b"0\n").unwrap();

        let archive_dir = zip_archive::folder_of(&done_archive);
        let archive_part = with_suffix(&done_archive, ".part");
        std::fs::create_dir_all(&archive_dir).unwrap();
        std::fs::write(archive_dir.join("photo.jpg"), b"img").unwrap();
        std::fs::write(&archive_part, b"zip part").unwrap();

        // Sibling files beside person's own file (MUST NOT be touched)
        let own_part = with_suffix(&own_file, ".part");
        let own_pic = with_suffix(&own_file, ".picture");
        std::fs::write(&own_part, b"user's own sibling part").unwrap();
        std::fs::write(&own_pic, b"user's own sibling pic").unwrap();

        // Work files belonging to unfinished downloads that share a path with a completed entry (MUST NOT be touched)
        let shared_part = with_suffix(&shared_completed, ".part");
        let shared_pic = with_suffix(&shared_completed, ".picture");
        std::fs::write(&shared_part, b"in-progress download bytes").unwrap();
        std::fs::write(&shared_pic, b"in-progress picture").unwrap();

        let shared_archive_dir = zip_archive::folder_of(&shared_archive);
        let shared_archive_part = with_suffix(&shared_archive, ".part");
        std::fs::create_dir_all(&shared_archive_dir).unwrap();
        std::fs::write(shared_archive_dir.join("1.jpg"), b"in-progress archive item").unwrap();
        std::fs::write(&shared_archive_part, b"in-progress archive part").unwrap();

        let own_url = url::Url::from_file_path(&own_file).unwrap().to_string();
        let seeded = serde_json::json!([
            {
                "id": 1, "title": "Done", "page_url": "https://example.com/1", "choice": "Audio only",
                "kind": "audio", "path": done_single, "source": { "url": "https://example.com/1.mp4" },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 1
            },
            {
                "id": 2, "title": "Joined", "page_url": "https://example.com/2", "choice": "720p",
                "kind": "video", "path": done_joined, "source": { "url": "https://example.com/2.mp4" },
                "sound": { "url": "https://example.com/2.m4a" },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 2
            },
            {
                "id": 3, "title": "Stream", "page_url": "https://example.com/3", "choice": "720p",
                "kind": "video", "path": done_stream, "source": { "url": "https://example.com/3.m3u8", "stream": true },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 3
            },
            {
                "id": 4, "title": "Archive", "page_url": "https://instagram.com/acct", "choice": "All posts",
                "kind": "archive", "path": done_archive, "source": { "url": "https://instagram.com/acct" },
                "account": { "platform": "instagram", "username": "acct", "sign_in": false },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 4
            },
            {
                "id": 5, "title": "Own", "page_url": "", "choice": "Video",
                "kind": "video", "path": own_file, "source": { "url": own_url },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 5
            },
            {
                "id": 6, "title": "Shared Completed", "page_url": "https://example.com/6", "choice": "Video",
                "kind": "video", "path": shared_completed, "source": { "url": "https://example.com/6.mp4" },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 6
            },
            {
                "id": 7, "title": "Shared Unfinished", "page_url": "https://example.com/7", "choice": "Video",
                "kind": "video", "path": shared_unfinished, "source": { "url": "https://example.com/7.mp4" },
                "thumbnail": null, "group": null, "state": "paused", "done": 5, "total": 10, "added": 7
            },
            {
                "id": 8, "title": "Shared Archive Completed", "page_url": "https://instagram.com/shared",
                "choice": "All posts", "kind": "archive", "path": shared_archive,
                "source": { "url": "https://instagram.com/shared" },
                "account": { "platform": "instagram", "username": "shared", "sign_in": false },
                "thumbnail": null, "group": null, "state": "completed", "done": 11, "total": 11, "added": 8
            },
            {
                "id": 9, "title": "Shared Archive Failed", "page_url": "https://instagram.com/shared",
                "choice": "All posts", "kind": "archive", "path": shared_archive,
                "source": { "url": "https://instagram.com/shared" },
                "account": { "platform": "instagram", "username": "shared", "sign_in": false },
                "thumbnail": null, "group": null, "state": "failed", "error": { "kind": "network" },
                "done": 0, "total": null, "added": 9
            }
        ]);
        std::fs::write(&store, serde_json::to_vec_pretty(&seeded).unwrap()).unwrap();

        let _manager = Manager::with_limit(store, Client::new(), Handle::current(), Box::new(|_| {}), AT_ONCE);

        // Completed non-own leftovers are swept, while finished files remain intact.
        for f in [&done_single, &done_joined, &done_stream, &done_archive, &own_file] {
            assert_eq!(std::fs::read(f).unwrap(), b"final bytes");
        }
        assert!(!single_part.exists() && !single_log.exists());
        assert!(!joined_pic.exists() && !joined_snd.exists() && !joined_pic_part.exists());
        assert!(!stream_half.exists() && !stream_part.exists() && !stream_log.exists());
        assert!(!archive_dir.exists() && !archive_part.exists());

        // Own file's sibling files are never touched.
        assert_eq!(std::fs::read(&own_part).unwrap(), b"user's own sibling part");
        assert_eq!(std::fs::read(&own_pic).unwrap(), b"user's own sibling pic");

        // Unfinished downloads' work files and archive folders are never touched.
        assert_eq!(std::fs::read(&shared_part).unwrap(), b"in-progress download bytes");
        assert_eq!(std::fs::read(&shared_pic).unwrap(), b"in-progress picture");
        assert_eq!(std::fs::read(&shared_archive_part).unwrap(), b"in-progress archive part");
        assert_eq!(std::fs::read(shared_archive_dir.join("1.jpg")).unwrap(), b"in-progress archive item");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_during_completion_never_overwrites_to_paused() {
        let payload = b"finished bytes during pause_all".to_vec();
        let server = TestServer::start(payload.clone(), Behaviour::default());
        let s = setup(AT_ONCE);

        let (commit_tx, commit_rx) = std::sync::mpsc::channel();
        let release_commit = TestGate::default();
        let _open_commit = release_commit.open_on_drop();
        let release_commit_bg = release_commit.clone();
        s.manager.set_on_before_commit(Some(Arc::new(move |_| {
            let _ = commit_tx.send(());
            release_commit_bg.wait();
        })));

        let task = s.manager.add(new_download(&s, &server, "Finishing.mp4"));
        commit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_commit after finish_file");
        assert!(task.path.exists(), "finish_file moved .part to final path");
        assert!(!task.part_path().exists(), ".part is already gone");

        // pause_all lands between finish_file and commit_completed: it must never overwrite to Paused.
        s.manager.pause_all();

        assert_ne!(
            s.manager.get(task.id).unwrap().state,
            State::Paused,
            "finishing task must not be overwritten to Paused in memory"
        );
        let on_disk_mid = load_tasks_from(&s.manager.inner.store).unwrap();
        assert_ne!(
            on_disk_mid.iter().find(|t| t.id == task.id).unwrap().state,
            State::Paused,
            "finishing task must not be saved as Paused with .part gone"
        );

        release_commit.open();
        let completed = wait_for(&s.manager, task.id, |st| *st == State::Completed).await;
        wait_for_running_clear(&s.manager, task.id).await;
        assert_eq!(completed.state, State::Completed);
        assert_eq!(std::fs::read(&completed.path).unwrap(), payload);
        assert!(!task.part_path().exists());

        // Reopening the store keeps it Completed.
        let reopened = Manager::with_limit(
            s.manager.inner.store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
            AT_ONCE,
        );
        assert_eq!(reopened.get(task.id).unwrap().state, State::Completed);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_and_wait_drains_active_transfer_and_persists_paused() {
        let gate = Gate::default();
        let server = TestServer::with_files(
            vec![("/video.mp4".into(), body(64 * 1024))],
            Behaviour { on_path: HashMap::from([("/video.mp4".into(), gate.hook())]), ..Behaviour::default() },
        );
        let s = setup(AT_ONCE);

        let task = s.manager.add(NewDownload {
            source: Source { url: server.url("/video.mp4"), ..Source::default() },
            ..new_download(&s, &server, "Transfer.mp4")
        });
        wait_for_requests(&server, &["/video.mp4"]).await;
        assert!(lock(&s.manager.inner.running).contains_key(&task.id));

        let manager = s.manager.clone();
        let drained =
            tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2))).await.unwrap();
        gate.open();

        assert!(drained, "pause_all_and_wait must drain active HTTP transfer");
        assert!(lock(&s.manager.inner.running).is_empty(), "no workers may remain running");
        assert_eq!(s.manager.get(task.id).unwrap().state, State::Paused);
        let on_disk = load_tasks_from(&s.manager.inner.store).unwrap();
        assert_eq!(on_disk.iter().find(|t| t.id == task.id).unwrap().state, State::Paused);

        let reopened = Manager::with_limit(
            s.manager.inner.store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
            AT_ONCE,
        );
        assert_eq!(reopened.get(task.id).unwrap().state, State::Paused);
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_and_wait_reaps_ffmpeg_child_during_join_and_persists_paused() {
        use std::os::unix::fs::PermissionsExt;

        let server = TestServer::with_files(
            vec![("/pic.mp4".into(), b"picture-bytes".to_vec()), ("/snd.m4a".into(), b"sound-bytes".to_vec())],
            Behaviour::default(),
        );
        let s = setup(AT_ONCE);
        let pid_file = s.folder.path().join("ffmpeg.pid");
        let fake_path = s.folder.path().join("fake-ffmpeg");
        let script = format!(
            r#"#!/bin/sh
out=""
while [ "$#" -gt 0 ]; do
    out="$1"
    shift
done
exec 5> "$out"
printf 'half-joined' >&5
echo $$ > '{pid}.tmp'
mv '{pid}.tmp' '{pid}'
exec sleep 60
"#,
            pid = pid_file.display()
        );
        std::fs::write(&fake_path, script).unwrap();
        std::fs::set_permissions(&fake_path, std::fs::Permissions::from_mode(0o755)).unwrap();
        // Avoid Linux ETXTBSY if a concurrent test forks before our write fd closes.
        tokio::task::yield_now().await;
        s.manager.set_joiner(Some(Joiner { ffmpeg: fake_path }));

        let task = s.manager.add(NewDownload {
            source: Source { url: server.url("/pic.mp4"), ..Source::default() },
            sound: Some(Source { url: server.url("/snd.m4a"), ..Source::default() }),
            ..new_download(&s, &server, "Joined.mp4")
        });

        let pid = {
            let mut found = None;
            for _ in 0..400 {
                if let Ok(text) = std::fs::read_to_string(&pid_file) {
                    if let Ok(pid) = text.trim().parse::<u32>() {
                        found = Some(pid);
                        break;
                    }
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            found.expect("fake ffmpeg never started and wrote its pid file")
        };
        assert!(task.part_path().exists(), "fake ffmpeg opened .part output");

        let manager = s.manager.clone();
        let drained =
            tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2))).await.unwrap();

        assert!(drained, "pause_all_and_wait must reap ffmpeg and drain worker within 2 s");
        assert!(lock(&s.manager.inner.running).is_empty(), "worker must have exited before returning");
        #[cfg(target_os = "linux")]
        assert!(
            !Path::new(&format!("/proc/{pid}")).exists(),
            "ffmpeg child pid {pid} must be reaped before pause_all_and_wait returns"
        );
        let _ = pid;
        assert!(!task.part_path().exists(), "partial joined output must be removed");
        assert!(task.half("picture").exists() && task.half("sound").exists(), "input halves stay for resume");
        assert_eq!(s.manager.get(task.id).unwrap().state, State::Paused);

        let on_disk = load_tasks_from(&s.manager.inner.store).unwrap();
        assert_eq!(on_disk.iter().find(|t| t.id == task.id).unwrap().state, State::Paused);

        let reopened = Manager::with_limit(
            s.manager.inner.store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
            AT_ONCE,
        );
        assert_eq!(reopened.get(task.id).unwrap().state, State::Paused);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_and_wait_waits_for_finishing_download_to_commit_completed() {
        let payload = b"finished bytes during shutdown drain".to_vec();

        // Case A: shutdown lands between finish_file and commit_completed.
        {
            let server = TestServer::start(payload.clone(), Behaviour::default());
            let s = setup(AT_ONCE);

            let (commit_tx, commit_rx) = std::sync::mpsc::channel();
            let release_commit = TestGate::default();
            let _open_commit = release_commit.open_on_drop();
            let release_commit_bg = release_commit.clone();
            s.manager.set_on_before_commit(Some(Arc::new(move |_| {
                let _ = commit_tx.send(());
                release_commit_bg.wait();
            })));

            let task = s.manager.add(new_download(&s, &server, "CommitDrain.mp4"));
            commit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_commit");

            let manager = s.manager.clone();
            let drain_handle = tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2)));
            for _ in 0..400 {
                if s.manager.inner.closing.load(Ordering::Acquire) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            assert!(s.manager.inner.closing.load(Ordering::Acquire));
            assert_ne!(s.manager.get(task.id).unwrap().state, State::Paused);

            release_commit.open();
            let drained = drain_handle.await.unwrap();

            assert!(drained);
            assert!(lock(&s.manager.inner.running).is_empty());
            assert_eq!(s.manager.get(task.id).unwrap().state, State::Completed);
            assert_eq!(std::fs::read(&task.path).unwrap(), payload);
            assert!(!task.part_path().exists());

            let on_disk = load_tasks_from(&s.manager.inner.store).unwrap();
            assert_eq!(on_disk.iter().find(|t| t.id == task.id).unwrap().state, State::Completed);

            let reopened = Manager::with_limit(
                s.manager.inner.store.clone(),
                Client::new(),
                Handle::current(),
                Box::new(|_| {}),
                AT_ONCE,
            );
            assert_eq!(reopened.get(task.id).unwrap().state, State::Completed);
        }

        // Case B: shutdown lands just after transfer returns Done, before finish_file runs.
        {
            let server = TestServer::start(payload.clone(), Behaviour::default());
            let s = setup(AT_ONCE);

            let (finish_tx, finish_rx) = std::sync::mpsc::channel();
            let release_finish = TestGate::default();
            let _open_finish = release_finish.open_on_drop();
            let release_finish_bg = release_finish.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |_| {
                let _ = finish_tx.send(());
                release_finish_bg.wait();
            })));

            let task = s.manager.add(new_download(&s, &server, "FinishDrain.mp4"));
            finish_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_finish");

            let manager = s.manager.clone();
            let drain_handle = tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2)));
            for _ in 0..400 {
                if s.manager.inner.closing.load(Ordering::Acquire) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            assert!(s.manager.inner.closing.load(Ordering::Acquire));

            release_finish.open();
            let drained = drain_handle.await.unwrap();

            assert!(drained);
            assert!(lock(&s.manager.inner.running).is_empty());
            assert_eq!(s.manager.get(task.id).unwrap().state, State::Completed);
            assert_eq!(std::fs::read(&task.path).unwrap(), payload);
            assert!(!task.part_path().exists());

            let on_disk = load_tasks_from(&s.manager.inner.store).unwrap();
            assert_eq!(on_disk.iter().find(|t| t.id == task.id).unwrap().state, State::Completed);

            let reopened = Manager::with_limit(
                s.manager.inner.store.clone(),
                Client::new(),
                Handle::current(),
                Box::new(|_| {}),
                AT_ONCE,
            );
            assert_eq!(reopened.get(task.id).unwrap().state, State::Completed);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn cancel_during_completion_still_stands_while_pause_all_and_wait_drains() {
        let server = TestServer::start(b"cancelled during shutdown completion".to_vec(), Behaviour::default());
        let s = setup(AT_ONCE);

        let (commit_tx, commit_rx) = std::sync::mpsc::channel();
        let release_commit = TestGate::default();
        let _open_commit = release_commit.open_on_drop();
        let release_commit_bg = release_commit.clone();
        s.manager.set_on_before_commit(Some(Arc::new(move |_| {
            let _ = commit_tx.send(());
            release_commit_bg.wait();
        })));

        let task = s.manager.add(new_download(&s, &server, "CancelDuringDrain.mp4"));
        commit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_commit");

        let manager = s.manager.clone();
        let drain_handle = tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2)));
        for _ in 0..400 {
            if s.manager.inner.closing.load(Ordering::Acquire) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert!(s.manager.inner.closing.load(Ordering::Acquire));

        // User's cancel arrives while completion is in flight and shutdown is waiting.
        s.manager.cancel(task.id);
        release_commit.open();

        let drained = drain_handle.await.unwrap();
        assert!(drained);
        assert!(lock(&s.manager.inner.running).is_empty());
        assert!(s.manager.get(task.id).is_none(), "cancel must still stand");
        assert!(!task.path.exists(), "cancelled final file must be removed");
        assert!(!task.part_path().exists(), "cancelled .part must be removed");

        let reopened = Manager::with_limit(
            s.manager.inner.store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
            AT_ONCE,
        );
        assert!(reopened.get(task.id).is_none());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_and_wait_preserves_rollback_when_completion_save_fails() {
        let payload = b"rollback during shutdown drain".to_vec();
        let server = TestServer::start(payload.clone(), Behaviour::default());
        let s = setup(AT_ONCE);
        s.manager.set_save_rename_retry_waits(vec![Duration::ZERO]);
        s.manager.set_on_save_rename(Some(Arc::new(|src, dst, tasks| {
            if tasks.iter().any(|t| t.state == State::Completed) {
                return Err(std::io::Error::new(ErrorKind::PermissionDenied, "persistent lock"));
            }
            std::fs::rename(src, dst)
        })));

        let (commit_tx, commit_rx) = std::sync::mpsc::channel();
        let release_commit = TestGate::default();
        let _open_commit = release_commit.open_on_drop();
        let release_commit_bg = release_commit.clone();
        s.manager.set_on_before_commit(Some(Arc::new(move |_| {
            let _ = commit_tx.send(());
            release_commit_bg.wait();
        })));

        let task = s.manager.add(new_download(&s, &server, "RollbackDrain.mp4"));
        commit_rx.recv_timeout(Duration::from_secs(3)).expect("reached before_commit");

        let manager = s.manager.clone();
        let drain_handle = tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2)));
        for _ in 0..400 {
            if s.manager.inner.closing.load(Ordering::Acquire) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        release_commit.open();

        let drained = drain_handle.await.unwrap();
        assert!(drained);
        assert!(lock(&s.manager.inner.running).is_empty());
        assert_eq!(s.manager.get(task.id).unwrap().state, State::Failed(DownloadError::CantWrite));
        assert!(!task.path.exists(), "rollback moved finished file back to .part");
        assert_eq!(std::fs::read(task.part_path()).unwrap(), payload);

        let reopened = Manager::with_limit(
            s.manager.inner.store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
            AT_ONCE,
        );
        assert_eq!(reopened.get(task.id).unwrap().state, State::Failed(DownloadError::CantWrite));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_and_wait_pauses_queued_and_refuses_new_starts_after_closing() {
        let s = setup(1);
        let started = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let started_bg = started.clone();
        let (active_tx, active_rx) = std::sync::mpsc::channel();
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let n = started_bg.fetch_add(1, Ordering::SeqCst) + 1;
            if n == 1 {
                let _ = active_tx.send(());
            }
            let deadline = Instant::now() + Duration::from_secs(5);
            while Instant::now() < deadline {
                if request.stop.exists() || request.cancel.load(Ordering::Acquire) {
                    return Ok(Listed::Stopped);
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Ok(Listed::Stopped)
        })));

        let first = s.manager.add_archive(new_archive(&s));
        active_rx.recv_timeout(Duration::from_secs(3)).expect("first archive started");
        let second = s.manager.add_archive(new_archive(&s));
        assert_eq!(s.manager.get(second.id).unwrap().state, State::Queued);

        let manager = s.manager.clone();
        let drained =
            tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2))).await.unwrap();

        assert!(drained);
        assert!(lock(&s.manager.inner.running).is_empty());
        assert_eq!(started.load(Ordering::SeqCst), 1, "queued download must never start when closing");
        assert_eq!(s.manager.get(first.id).unwrap().state, State::Paused);
        assert_eq!(s.manager.get(second.id).unwrap().state, State::Paused);

        // Resuming or adding after closing must never start a worker.
        s.manager.resume(second.id);
        let third = s.manager.add_archive(new_archive(&s));
        assert!(lock(&s.manager.inner.running).is_empty());
        assert_eq!(started.load(Ordering::SeqCst), 1);
        assert_eq!(s.manager.get(third.id).unwrap().state, State::Queued);

        let reopened = Manager::with_limit(
            s.manager.inner.store.clone(),
            Client::new(),
            Handle::current(),
            Box::new(|_| {}),
            AT_ONCE,
        );
        assert_eq!(reopened.get(first.id).unwrap().state, State::Paused);
        assert_eq!(reopened.get(second.id).unwrap().state, State::Paused);
        assert_eq!(reopened.get(third.id).unwrap().state, State::Paused);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_all_and_wait_is_idempotent_bounds_stuck_workers_and_clears_on_panic() {
        // 1. Idle manager returns immediately, and calling twice is idempotent with no extra saves.
        {
            let s = setup(AT_ONCE);
            let saves_before = s.manager.inner.save_count.load(Ordering::Relaxed);
            assert!(s.manager.pause_all_and_wait(Duration::ZERO));
            assert!(s.manager.pause_all_and_wait(Duration::ZERO));
            assert_eq!(
                s.manager.inner.idle_wait_count.load(Ordering::SeqCst),
                0,
                "idle pause_all_and_wait must short-circuit before idle.wait_timeout"
            );
            assert_eq!(s.manager.inner.save_count.load(Ordering::Relaxed), saves_before);
        }

        // 2. A stuck worker bounds the wait to the timeout and returns false; once unstuck, a second call returns true.
        {
            let server = TestServer::start(b"stuck".to_vec(), Behaviour::default());
            let s = setup(AT_ONCE);
            let (entered_tx, entered_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |_| {
                let _ = entered_tx.send(());
                release_bg.wait();
            })));

            let _task = s.manager.add(new_download(&s, &server, "Stuck.mp4"));
            entered_rx.recv_timeout(Duration::from_secs(3)).expect("worker entered hook");

            let manager = s.manager.clone();
            let drained = tokio::time::timeout(
                Duration::from_secs(15),
                tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_millis(40))),
            )
            .await
            .expect("bounded pause_all_and_wait must return before safety timeout")
            .unwrap();
            assert!(!drained, "stuck worker must cause bounded timeout to return false");

            release.open();
            let manager = s.manager.clone();
            let drained_second =
                tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2))).await.unwrap();
            assert!(drained_second, "second call after worker exits returns true");
            assert!(s.manager.pause_all_and_wait(Duration::from_secs(2)), "calling again when idle returns at once");
        }

        // 3. A worker that panics still releases its running slot and wakes pause_all_and_wait via RunGuard.
        {
            let server = TestServer::start(b"panic".to_vec(), Behaviour::default());
            let s = setup(AT_ONCE);
            let (entered_tx, entered_rx) = std::sync::mpsc::channel();
            let release = TestGate::default();
            let _open = release.open_on_drop();
            let release_bg = release.clone();
            s.manager.set_on_before_finish(Some(Arc::new(move |_| {
                let _ = entered_tx.send(());
                release_bg.wait();
                panic!("simulated worker panic");
            })));

            let _task = s.manager.add(new_download(&s, &server, "Panic.mp4"));
            entered_rx.recv_timeout(Duration::from_secs(3)).expect("worker entered hook");

            let manager = s.manager.clone();
            let drain_handle = tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(2)));
            for _ in 0..400 {
                if s.manager.inner.closing.load(Ordering::Acquire) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            release.open();

            assert!(drain_handle.await.unwrap(), "RunGuard must clear running and notify idle on panic");
            assert!(lock(&s.manager.inner.running).is_empty());
        }
    }

    fn write_list_atomically(list: &Path, lines: &[String]) {
        let partial = zip_archive::partial_of(list);
        std::fs::write(&partial, lines.join("\n")).unwrap();
        std::fs::rename(&partial, list).unwrap();
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_refreshes_list_once_on_401_403_410_across_all_entry_paths() {
        use crate::download::testserver::PathHook;
        use std::sync::atomic::{AtomicBool, AtomicUsize};

        for status in [401u16, 403, 410] {
            // 1. First start: mid-run expiry after first entry is saved.
            {
                let a_bytes = b"first entry".to_vec();
                let b_bytes = b"second entry after refresh".to_vec();
                let behaviour = Behaviour {
                    path_status: HashMap::from([("/old-b.jpg".into(), (status, None))]),
                    ..Behaviour::default()
                };
                let server = TestServer::with_files(
                    vec![
                        ("/a.jpg".into(), a_bytes.clone()),
                        ("/old-b.jpg".into(), b"expired".to_vec()),
                        ("/fresh-b.jpg".into(), b_bytes.clone()),
                    ],
                    behaviour,
                );
                let s = setup(AT_ONCE);
                // Long retry wait proves HTTP 401 does not sleep through archive::RETRY_WAITS.
                s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(Mutex::new(Vec::new()));
                let calls_bg = calls.clone();
                let (url_a, url_old_b, url_fresh_b) =
                    (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
                s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    let call = {
                        let mut guard = calls_bg.lock().unwrap();
                        guard.push(request.account.clone());
                        guard.len()
                    };
                    let b_url = if call == 1 { &url_old_b } else { &url_fresh_b };
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": url_a, "http_headers": {"Referer": "https://www.instagram.com/"}}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": b_url, "http_headers": {"Referer": "https://www.instagram.com/"}}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                let mut archive = new_archive(&s);
                archive.account.sign_in = true;
                let task = s.manager.add_archive(archive);
                let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;

                assert_eq!(done.state, State::Completed, "status {status} first start must recover");
                assert_eq!(
                    s.manager.archive_backoff_entered(),
                    0,
                    "status {status} must not sleep through RETRY_WAITS"
                );
                assert_eq!(calls.lock().unwrap().len(), 2, "status {status}: must re-list once");
                assert!(calls.lock().unwrap().iter().all(|a| a.sign_in), "sign_in choice must stay unchanged");
                assert_eq!(path_request_count(&server, "/a.jpg"), 1, "already-saved entry must not be fetched twice");
                assert_eq!(path_request_count(&server, "/old-b.jpg"), 1);
                assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
                assert!(server.requests().iter().all(|r| !r.contains("cookie")), "media fetches never send cookies");
                assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
                let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
                let mut got_b = Vec::new();
                zip.by_name("b.jpg").unwrap().read_to_end(&mut got_b).unwrap();
                assert_eq!(got_b, b_bytes);
                assert!(!zip_archive::folder_of(&done.path).exists());
            }

            // 2. Resume after pause: list.jsonl on disk has expired URL for remaining entry.
            {
                let a_bytes = b"saved before pause".to_vec();
                let b_bytes = b"fresh after resume".to_vec();
                let (entered_b_tx, entered_b_rx) = std::sync::mpsc::channel();
                let gate = TestGate::default();
                let _open = gate.open_on_drop();
                let gate_bg = gate.clone();
                let paused_once = Arc::new(AtomicBool::new(false));
                let behaviour = Behaviour {
                    // First hit on /b.jpg is gated so we can pause; second hit (after resume) returns expired status.
                    on_path: HashMap::from([(
                        "/b.jpg".into(),
                        PathHook::new(move |_| {
                            if !paused_once.swap(true, Ordering::SeqCst) {
                                let _ = entered_b_tx.send(());
                                gate_bg.wait();
                            }
                        }),
                    )]),
                    path_status: HashMap::from([("/b.jpg".into(), (status, None))]),
                    ..Behaviour::default()
                };
                let server = TestServer::with_files(
                    vec![
                        ("/a.jpg".into(), a_bytes.clone()),
                        ("/b.jpg".into(), b"expired".to_vec()),
                        ("/fresh-b.jpg".into(), b_bytes.clone()),
                    ],
                    behaviour,
                );
                let s = setup(AT_ONCE);
                s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(AtomicUsize::new(0));
                let calls_bg = calls.clone();
                let (url_a, url_b, url_fresh_b) =
                    (server.url("/a.jpg"), server.url("/b.jpg"), server.url("/fresh-b.jpg"));
                s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                    let b_url = if call == 1 { &url_b } else { &url_fresh_b };
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": url_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                let task = s.manager.add_archive(new_archive(&s));
                entered_b_rx.recv_timeout(Duration::from_secs(5)).expect("reached /b.jpg");
                s.manager.pause(task.id);
                gate.open();
                wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
                wait_not_running(&s.manager, task.id).await;
                assert_eq!(calls.load(Ordering::SeqCst), 1);

                s.manager.resume(task.id);
                let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
                assert_eq!(done.state, State::Completed, "status {status} resume must recover");
                assert_eq!(calls.load(Ordering::SeqCst), 2, "resume must re-list once on expiry");
                assert_eq!(path_request_count(&server, "/a.jpg"), 1, "saved file must not be re-fetched");
                assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
                assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
            }

            // 3. Restored after restart: persisted Downloading archive reloads as Paused with expired list.jsonl.
            {
                let a_bytes = b"already on disk".to_vec();
                let b_bytes = b"recovered after restart".to_vec();
                let behaviour = Behaviour {
                    path_status: HashMap::from([("/old-b.jpg".into(), (status, None))]),
                    ..Behaviour::default()
                };
                let server = TestServer::with_files(
                    vec![
                        ("/a.jpg".into(), a_bytes.clone()),
                        ("/old-b.jpg".into(), b"expired".to_vec()),
                        ("/fresh-b.jpg".into(), b_bytes.clone()),
                    ],
                    behaviour,
                );
                let dir = tempfile::tempdir().unwrap();
                let store = dir.path().join("data").join("downloads.json");
                std::fs::create_dir_all(store.parent().unwrap()).unwrap();
                let zip_path = dir.path().join("Downloads").join("someone (Instagram).zip");
                let folder = zip_archive::folder_of(&zip_path);
                std::fs::create_dir_all(&folder).unwrap();
                let initial_lines = [
                    serde_json::json!({"name": "a.jpg", "url": server.url("/a.jpg")}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": server.url("/old-b.jpg")}).to_string(),
                ];
                std::fs::write(folder.join(zip_archive::LIST), initial_lines.join("\n")).unwrap();
                std::fs::write(folder.join("a.jpg"), &a_bytes).unwrap();

                let persisted = Task {
                    id: 77,
                    title: "@someone · Instagram posts".into(),
                    page_url: "https://www.instagram.com/someone/".into(),
                    lookup_from: None,
                    choice: "All posts".into(),
                    kind: Kind::Archive,
                    path: zip_path.clone(),
                    source: Source { url: "https://www.instagram.com/someone/".into(), ..Source::default() },
                    thumbnail: None,
                    group: None,
                    state: State::Downloading,
                    done: a_bytes.len() as u64,
                    total: None,
                    added: 1,
                    ended: None,
                    sound: None,
                    step: None,
                    account: Some(Account { platform: Platform::Instagram, username: "someone".into(), sign_in: true }),
                    archive: None,
                    subtitles: None,
                    deferred: None,
                };
                std::fs::write(&store, serde_json::to_vec_pretty(&[persisted]).unwrap()).unwrap();

                let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
                manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(Mutex::new(Vec::new()));
                let calls_bg = calls.clone();
                let (url_a, url_fresh_b) = (server.url("/a.jpg"), server.url("/fresh-b.jpg"));
                manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    calls_bg.lock().unwrap().push(request.account.clone());
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": url_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": url_fresh_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                assert_eq!(manager.get(77).unwrap().state, State::Paused);
                manager.resume(77);
                let done = wait_for(&manager, 77, |st| matches!(st, State::Completed | State::Failed(_))).await;
                assert_eq!(done.state, State::Completed, "status {status} restart recovery must complete");
                assert_eq!(calls.lock().unwrap().len(), 1);
                assert!(calls.lock().unwrap()[0].sign_in);
                assert_eq!(path_request_count(&server, "/a.jpg"), 0, "saved file must not be re-fetched");
                assert_eq!(path_request_count(&server, "/old-b.jpg"), 1);
                assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
                assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
                assert!(!folder.exists());
            }

            // 4. Try again after failure: all entries refused even after refresh -> RefusedAgain -> Try again lists afresh.
            {
                let a_bytes = b"fresh a".to_vec();
                let b_bytes = b"fresh b".to_vec();
                let behaviour = Behaviour {
                    path_status: HashMap::from([
                        ("/old-a.jpg".into(), (status, None)),
                        ("/old-b.jpg".into(), (status, None)),
                        ("/still-a.jpg".into(), (status, None)),
                        ("/still-b.jpg".into(), (status, None)),
                    ]),
                    ..Behaviour::default()
                };
                let server = TestServer::with_files(
                    vec![("/fresh-a.jpg".into(), a_bytes.clone()), ("/fresh-b.jpg".into(), b_bytes.clone())],
                    behaviour,
                );
                let s = setup(AT_ONCE);
                s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(AtomicUsize::new(0));
                let calls_bg = calls.clone();
                let urls = [
                    (server.url("/old-a.jpg"), server.url("/old-b.jpg")),
                    (server.url("/still-a.jpg"), server.url("/still-b.jpg")),
                    (server.url("/fresh-a.jpg"), server.url("/fresh-b.jpg")),
                ];
                s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                    let (a_url, b_url) = &urls[call.min(2)];
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                let task = s.manager.add_archive(new_archive(&s));
                let folder = zip_archive::folder_of(&task.path);
                let failed =
                    wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
                wait_not_running(&s.manager, task.id).await;

                assert_eq!(failed.state, State::Failed(DownloadError::RefusedAgain), "status {status}");
                assert!(TaskView::from(&failed).retryable, "RefusedAgain archive must offer Try again");
                assert_eq!(calls.load(Ordering::SeqCst), 2, "initial list + one refresh before RefusedAgain");
                assert!(folder.exists(), "working folder must be kept on RefusedAgain");
                assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());
                assert!(!folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists());

                let still_a_before = path_request_count(&server, "/still-a.jpg");
                s.manager.retry(task.id);
                let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
                assert_eq!(done.state, State::Completed, "status {status} Try again must recover");
                assert_eq!(calls.load(Ordering::SeqCst), 3, "Try again must refresh list.jsonl before fetching");
                assert_eq!(
                    path_request_count(&server, "/still-a.jpg"),
                    still_a_before,
                    "Try again must not hit stale URL before refreshing list.jsonl"
                );
                assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
                assert!(!folder.exists());
            }
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_defers_post_refresh_gone_markers_across_pause_and_resume() {
        use crate::download::testserver::PathHook;
        use std::sync::atomic::{AtomicBool, AtomicUsize};

        for status in [401u16, 403, 410] {
            // 1. Zero-media pause after post-refresh refusal: no .gone markers leak, resume fetches previously refused entry.
            {
                let a_bytes = b"fresh a after pause".to_vec();
                let b_bytes = b"fresh b after pause".to_vec();
                let (entered_b_tx, entered_b_rx) = std::sync::mpsc::channel();
                let gate = TestGate::default();
                let _open = gate.open_on_drop();
                let gate_bg = gate.clone();
                let gated_once = Arc::new(AtomicBool::new(false));
                let behaviour = Behaviour {
                    path_status: HashMap::from([
                        ("/old-a.jpg".into(), (status, None)),
                        ("/still-a.jpg".into(), (status, None)),
                    ]),
                    on_path: HashMap::from([(
                        "/gated-b.jpg".into(),
                        PathHook::new(move |_| {
                            if !gated_once.swap(true, Ordering::SeqCst) {
                                let _ = entered_b_tx.send(());
                                gate_bg.wait();
                            }
                        }),
                    )]),
                    ..Behaviour::default()
                };
                let server = TestServer::with_files(
                    vec![
                        ("/gated-b.jpg".into(), b"gated".to_vec()),
                        ("/fresh-a.jpg".into(), a_bytes.clone()),
                        ("/fresh-b.jpg".into(), b_bytes.clone()),
                    ],
                    behaviour,
                );
                let s = setup(AT_ONCE);
                s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(AtomicUsize::new(0));
                let calls_bg = calls.clone();
                let urls = [
                    (server.url("/old-a.jpg"), server.url("/gated-b.jpg")),
                    (server.url("/still-a.jpg"), server.url("/gated-b.jpg")),
                    (server.url("/fresh-a.jpg"), server.url("/fresh-b.jpg")),
                ];
                s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                    let (a_url, b_url) = &urls[call.min(2)];
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                let task = s.manager.add_archive(new_archive(&s));
                let folder = zip_archive::folder_of(&task.path);
                entered_b_rx.recv_timeout(Duration::from_secs(5)).expect("reached /gated-b.jpg");
                assert_eq!(
                    s.manager.get(task.id).unwrap().archive,
                    Some(ArchiveProgress { found: 2, saved: 1, listing: false }),
                    "status {status}: progress must count in-memory post-refresh refusal"
                );
                s.manager.pause(task.id);
                gate.open();
                wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
                wait_not_running(&s.manager, task.id).await;

                assert!(
                    !folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists(),
                    "status {status}: a.jpg.gone must not leak on pause"
                );
                assert!(
                    !folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists(),
                    "status {status}: b.jpg.gone must not leak on pause"
                );

                s.manager.resume(task.id);
                let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
                assert_eq!(done.state, State::Completed, "status {status}: resume must recover refused entry");
                assert_eq!(
                    path_request_count(&server, "/fresh-a.jpg"),
                    1,
                    "status {status}: previously refused entry must be fetched"
                );
                assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
                assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
                assert!(!folder.exists());
            }
        }

        // 2. Zero-media pause + resume where entries remain refused: fails with RefusedAgain, never packs empty ZIP.
        {
            let (entered_b_tx, entered_b_rx) = std::sync::mpsc::channel();
            let gate = TestGate::default();
            let _open = gate.open_on_drop();
            let gate_bg = gate.clone();
            let gated_once = Arc::new(AtomicBool::new(false));
            let behaviour = Behaviour {
                path_status: HashMap::from([
                    ("/old-a.jpg".into(), (403, None)),
                    ("/still-a.jpg".into(), (403, None)),
                    ("/gated-b.jpg".into(), (403, None)),
                    ("/still2-a.jpg".into(), (403, None)),
                    ("/still2-b.jpg".into(), (403, None)),
                ]),
                on_path: HashMap::from([(
                    "/gated-b.jpg".into(),
                    PathHook::new(move |_| {
                        if !gated_once.swap(true, Ordering::SeqCst) {
                            let _ = entered_b_tx.send(());
                            gate_bg.wait();
                        }
                    }),
                )]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(vec![], behaviour);
            let s = setup(AT_ONCE);
            s.manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let urls = [
                (server.url("/old-a.jpg"), server.url("/gated-b.jpg")),
                (server.url("/still-a.jpg"), server.url("/gated-b.jpg")),
                (server.url("/still2-a.jpg"), server.url("/still2-b.jpg")),
            ];
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                let (a_url, b_url) = &urls[call.min(2)];
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            entered_b_rx.recv_timeout(Duration::from_secs(5)).expect("reached /gated-b.jpg");
            s.manager.pause(task.id);
            gate.open();
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;
            assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());

            s.manager.resume(task.id);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;
            assert_eq!(failed.state, State::Failed(DownloadError::RefusedAgain));
            assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());
            assert!(!folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists());
        }

        // 3. Partial-media pause after saving a.jpg and hitting post-refresh refusal on b.jpg: a.jpg stays, b.jpg retries.
        {
            let a_bytes = b"saved media".to_vec();
            let b_bytes = b"recovered b".to_vec();
            let c_bytes = b"third file".to_vec();
            let (entered_c_tx, entered_c_rx) = std::sync::mpsc::channel();
            let gate = TestGate::default();
            let _open = gate.open_on_drop();
            let gate_bg = gate.clone();
            let gated_once = Arc::new(AtomicBool::new(false));
            let behaviour = Behaviour {
                path_status: HashMap::from([("/old-b.jpg".into(), (403, None)), ("/still-b.jpg".into(), (403, None))]),
                on_path: HashMap::from([(
                    "/gated-c.jpg".into(),
                    PathHook::new(move |_| {
                        if !gated_once.swap(true, Ordering::SeqCst) {
                            let _ = entered_c_tx.send(());
                            gate_bg.wait();
                        }
                    }),
                )]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(
                vec![
                    ("/a.jpg".into(), a_bytes.clone()),
                    ("/fresh-b.jpg".into(), b_bytes.clone()),
                    ("/gated-c.jpg".into(), c_bytes.clone()),
                    ("/fresh-c.jpg".into(), c_bytes.clone()),
                ],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let urls = [
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/gated-c.jpg")),
                (server.url("/a.jpg"), server.url("/still-b.jpg"), server.url("/gated-c.jpg")),
                (server.url("/a.jpg"), server.url("/fresh-b.jpg"), server.url("/fresh-c.jpg")),
            ];
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                let (a_url, b_url, c_url) = &urls[call.min(2)];
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                    serde_json::json!({"name": "c.jpg", "url": c_url}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            entered_c_rx.recv_timeout(Duration::from_secs(5)).expect("reached /gated-c.jpg");
            s.manager.pause(task.id);
            gate.open();
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;

            assert!(folder.join("a.jpg").exists(), "saved media file must stay on disk");
            assert!(
                !folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists(),
                "b.jpg.gone must not leak on pause"
            );

            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed);
            assert_eq!(path_request_count(&server, "/a.jpg"), 1, "already-saved file must not be re-fetched");
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1, "refused entry must retry after pause");
            assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg", "c.jpg"]);
        }

        // 4. Pause during ZIP packing after at least one media file is saved: deferred .gone marker is persisted so resume skips b.jpg.
        {
            let a_bytes = b"saved media before pack".to_vec();
            let behaviour = Behaviour {
                path_status: HashMap::from([("/old-b.jpg".into(), (403, None)), ("/still-b.jpg".into(), (403, None))]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(vec![("/a.jpg".into(), a_bytes.clone())], behaviour);
            let s = setup(AT_ONCE);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_still_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/still-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                let b_url = if call == 0 { &u_old_b } else { &u_still_b };
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let manager_bg = s.manager.clone();
            let paused_during_pack = Arc::new(AtomicBool::new(false));
            let paused_bg = paused_during_pack.clone();
            let task_id = Arc::new(Mutex::new(None::<u64>));
            let task_id_bg = task_id.clone();
            *lock(&s.manager.inner.on_pack_check) = Some(Arc::new(move || {
                if !paused_bg.swap(true, Ordering::SeqCst) {
                    if let Some(id) = *task_id_bg.lock().unwrap() {
                        manager_bg.pause(id);
                    }
                }
            }));

            let task = s.manager.add_archive(new_archive(&s));
            *task_id.lock().unwrap() = Some(task.id);
            let folder = zip_archive::folder_of(&task.path);
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;

            assert!(folder.join("a.jpg").exists());
            assert!(
                folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists(),
                "deferred .gone marker must be written before packing starts"
            );

            *lock(&s.manager.inner.on_pack_check) = None;
            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed);
            assert_eq!(
                path_request_count(&server, "/still-b.jpg"),
                1,
                "resume during packing must skip b.jpg via persisted .gone"
            );
            assert_eq!(zip_names(&done.path), ["a.jpg", zip_archive::NOT_SAVED_NOTE]);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_defers_post_refresh_gone_markers_across_reopen() {
        use crate::download::testserver::PathHook;
        use std::sync::atomic::{AtomicBool, AtomicUsize};

        // 1. Stop mid-run after post-refresh refusal, reopen via Manager::open, resume recovers both entries.
        {
            let a_bytes = b"fresh a after reopen".to_vec();
            let b_bytes = b"fresh b after reopen".to_vec();
            let (entered_b_tx, entered_b_rx) = std::sync::mpsc::channel();
            let gate = TestGate::default();
            let _open = gate.open_on_drop();
            let gate_bg = gate.clone();
            let gated_once = Arc::new(AtomicBool::new(false));
            let behaviour = Behaviour {
                path_status: HashMap::from([("/old-a.jpg".into(), (403, None)), ("/still-a.jpg".into(), (403, None))]),
                on_path: HashMap::from([(
                    "/gated-b.jpg".into(),
                    PathHook::new(move |_| {
                        if !gated_once.swap(true, Ordering::SeqCst) {
                            let _ = entered_b_tx.send(());
                            gate_bg.wait();
                        }
                    }),
                )]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(
                vec![
                    ("/gated-b.jpg".into(), b"gated".to_vec()),
                    ("/fresh-a.jpg".into(), a_bytes.clone()),
                    ("/fresh-b.jpg".into(), b_bytes.clone()),
                ],
                behaviour,
            );
            let dir = tempfile::tempdir().unwrap();
            let store = dir.path().join("data").join("downloads.json");
            let downloads = dir.path().join("Downloads");

            let (task_id, folder) = {
                let manager = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
                manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(AtomicUsize::new(0));
                let calls_bg = calls.clone();
                let urls = [
                    (server.url("/old-a.jpg"), server.url("/gated-b.jpg")),
                    (server.url("/still-a.jpg"), server.url("/gated-b.jpg")),
                ];
                manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                    let (a_url, b_url) = &urls[call.min(1)];
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                let task = manager.add_archive(NewArchive {
                    title: "@someone · Instagram posts".into(),
                    page_url: "https://www.instagram.com/someone/".into(),
                    file_name: "someone (Instagram).zip".into(),
                    account: Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false },
                    folder: downloads.clone(),
                });
                let folder = zip_archive::folder_of(&task.path);
                entered_b_rx.recv_timeout(Duration::from_secs(5)).expect("reached /gated-b.jpg");
                manager.pause(task.id);
                gate.open();
                wait_for(&manager, task.id, |st| *st == State::Paused).await;
                wait_not_running(&manager, task.id).await;
                assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());
                assert!(!folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists());
                (task.id, folder)
            };

            let reopened = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            reopened.set_archive_retry_waits(vec![Duration::from_secs(30)]);
            let (u_fresh_a, u_fresh_b) = (server.url("/fresh-a.jpg"), server.url("/fresh-b.jpg"));
            reopened.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_fresh_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": u_fresh_b}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            assert_eq!(reopened.get(task_id).unwrap().state, State::Paused);
            reopened.resume(task_id);
            let done = wait_for(&reopened, task_id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed);
            assert_eq!(
                path_request_count(&server, "/fresh-a.jpg"),
                1,
                "reopened resume must fetch previously refused a.jpg"
            );
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
            assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
            assert!(!folder.exists());
        }

        // 2. Reopen where all entries remain refused fails with RefusedAgain and leaves zero .gone markers.
        {
            let (entered_b_tx, entered_b_rx) = std::sync::mpsc::channel();
            let gate = TestGate::default();
            let _open = gate.open_on_drop();
            let gate_bg = gate.clone();
            let gated_once = Arc::new(AtomicBool::new(false));
            let behaviour = Behaviour {
                path_status: HashMap::from([
                    ("/old-a.jpg".into(), (410, None)),
                    ("/still-a.jpg".into(), (410, None)),
                    ("/gated-b.jpg".into(), (410, None)),
                    ("/still2-a.jpg".into(), (410, None)),
                    ("/still2-b.jpg".into(), (410, None)),
                ]),
                on_path: HashMap::from([(
                    "/gated-b.jpg".into(),
                    PathHook::new(move |_| {
                        if !gated_once.swap(true, Ordering::SeqCst) {
                            let _ = entered_b_tx.send(());
                            gate_bg.wait();
                        }
                    }),
                )]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(vec![], behaviour);
            let dir = tempfile::tempdir().unwrap();
            let store = dir.path().join("data").join("downloads.json");
            let downloads = dir.path().join("Downloads");

            let (task_id, folder) = {
                let manager = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
                manager.set_archive_retry_waits(vec![Duration::from_secs(30)]);
                let calls = Arc::new(AtomicUsize::new(0));
                let calls_bg = calls.clone();
                let urls = [
                    (server.url("/old-a.jpg"), server.url("/gated-b.jpg")),
                    (server.url("/still-a.jpg"), server.url("/gated-b.jpg")),
                ];
                manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                    let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                    let (a_url, b_url) = &urls[call.min(1)];
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    Ok(Listed::Whole)
                })));

                let task = manager.add_archive(NewArchive {
                    title: "@someone · Instagram posts".into(),
                    page_url: "https://www.instagram.com/someone/".into(),
                    file_name: "someone (Instagram).zip".into(),
                    account: Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false },
                    folder: downloads.clone(),
                });
                let folder = zip_archive::folder_of(&task.path);
                entered_b_rx.recv_timeout(Duration::from_secs(5)).expect("reached /gated-b.jpg");
                manager.pause(task.id);
                gate.open();
                wait_for(&manager, task.id, |st| *st == State::Paused).await;
                wait_not_running(&manager, task.id).await;
                assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());
                (task.id, folder)
            };

            let reopened = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            reopened.set_archive_retry_waits(vec![Duration::from_secs(30)]);
            let (u_still2_a, u_still2_b) = (server.url("/still2-a.jpg"), server.url("/still2-b.jpg"));
            reopened.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_still2_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": u_still2_b}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            reopened.resume(task_id);
            let failed = wait_for(&reopened, task_id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&reopened, task_id).await;
            assert_eq!(failed.state, State::Failed(DownloadError::RefusedAgain));
            assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());
            assert!(!folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_defers_post_refresh_gone_markers_on_fetch_errors_and_retry() {
        use std::sync::atomic::{AtomicBool, AtomicUsize};

        enum EarlyFailure {
            Http503,
            Network,
            StorageFull,
        }

        let dead_port = {
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            listener.local_addr().unwrap().port()
        };

        for failure in [EarlyFailure::Http503, EarlyFailure::Network, EarlyFailure::StorageFull] {
            let a_bytes = b"fresh a after error".to_vec();
            let b_bytes = b"fresh b after error".to_vec();
            let behaviour = Behaviour {
                path_status: HashMap::from([
                    ("/old-a.jpg".into(), (403, None)),
                    ("/still-a.jpg".into(), (403, None)),
                    ("/fail-b.jpg".into(), (503, None)),
                ]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(
                vec![
                    ("/ok-b.jpg".into(), b_bytes.clone()),
                    ("/fresh-a.jpg".into(), a_bytes.clone()),
                    ("/fresh-b.jpg".into(), b_bytes.clone()),
                ],
                behaviour,
            );
            let s = setup(AT_ONCE);
            s.manager.set_archive_retry_waits(vec![]);
            s.manager.set_http_retry_waits(vec![]);

            let (fail_b_url, expected_error) = match failure {
                EarlyFailure::Http503 => (server.url("/fail-b.jpg"), DownloadError::Http(503)),
                EarlyFailure::Network => (format!("http://127.0.0.1:{dead_port}/dead-b.jpg"), DownloadError::Network),
                EarlyFailure::StorageFull => {
                    let fail_once = Arc::new(AtomicBool::new(true));
                    s.manager.set_on_archive_entry(Some(Arc::new(move |name| {
                        if name == "b.jpg" && fail_once.swap(false, Ordering::SeqCst) {
                            Some(DownloadError::StorageFull)
                        } else {
                            None
                        }
                    })));
                    (server.url("/ok-b.jpg"), DownloadError::StorageFull)
                }
            };

            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let urls = [
                (server.url("/old-a.jpg"), fail_b_url.clone()),
                (server.url("/still-a.jpg"), fail_b_url),
                (server.url("/fresh-a.jpg"), server.url("/fresh-b.jpg")),
            ];
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                let (a_url, b_url) = &urls[call.min(2)];
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(expected_error));
            assert!(folder.exists(), "working folder must stay for retry");
            assert!(
                !folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists(),
                "a.jpg.gone must not leak on {expected_error:?}"
            );
            assert!(
                !folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists(),
                "b.jpg.gone must not leak on {expected_error:?}"
            );

            s.manager.set_on_archive_entry(None);
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed, "retry after {expected_error:?} must recover");
            assert_eq!(path_request_count(&server, "/fresh-a.jpg"), 1, "retry must fetch previously refused a.jpg");
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
            assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
            assert!(!folder.exists());
        }

        // Zero-media retry after transient 503 when all entries stay refused: fails with RefusedAgain, zero .gone markers.
        {
            let behaviour = Behaviour {
                path_status: HashMap::from([
                    ("/old-a.jpg".into(), (401, None)),
                    ("/still-a.jpg".into(), (401, None)),
                    ("/fail-b.jpg".into(), (503, None)),
                    ("/still2-a.jpg".into(), (401, None)),
                    ("/still2-b.jpg".into(), (401, None)),
                ]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(vec![], behaviour);
            let s = setup(AT_ONCE);
            s.manager.set_archive_retry_waits(vec![]);
            s.manager.set_http_retry_waits(vec![]);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let urls = [
                (server.url("/old-a.jpg"), server.url("/fail-b.jpg")),
                (server.url("/still-a.jpg"), server.url("/fail-b.jpg")),
                (server.url("/still2-a.jpg"), server.url("/still2-b.jpg")),
            ];
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst);
                let (a_url, b_url) = &urls[call.min(2)];
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": a_url}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;
            assert_eq!(failed.state, State::Failed(DownloadError::Http(503)));
            assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());

            s.manager.retry(task.id);
            let refused = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;
            assert_eq!(refused.state, State::Failed(DownloadError::RefusedAgain));
            assert!(!folder.join(format!("a.jpg{}", zip_archive::LEFT_OUT)).exists());
            assert!(!folder.join(format!("b.jpg{}", zip_archive::LEFT_OUT)).exists());
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_marks_persistently_refused_entry_gone_after_one_refresh_and_keeps_404_gone() {
        use std::sync::atomic::AtomicUsize;

        let ok_bytes = b"already good".to_vec();
        let rec_bytes = b"recovered after refresh".to_vec();
        let behaviour = Behaviour {
            path_status: HashMap::from([
                ("/missing.jpg".into(), (404, None)),
                ("/refused-old.jpg".into(), (403, None)),
                ("/refused-new.jpg".into(), (403, None)),
                ("/rec-old.jpg".into(), (410, None)),
            ]),
            ..Behaviour::default()
        };
        let server = TestServer::with_files(
            vec![("/ok.jpg".into(), ok_bytes.clone()), ("/rec-new.jpg".into(), rec_bytes.clone())],
            behaviour,
        );
        let s = setup(AT_ONCE);
        let calls = Arc::new(AtomicUsize::new(0));
        let calls_bg = calls.clone();
        let (u_ok, u_miss, u_ref_old, u_ref_new, u_rec_old, u_rec_new) = (
            server.url("/ok.jpg"),
            server.url("/missing.jpg"),
            server.url("/refused-old.jpg"),
            server.url("/refused-new.jpg"),
            server.url("/rec-old.jpg"),
            server.url("/rec-new.jpg"),
        );
        s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
            let lines = if call == 1 {
                [
                    serde_json::json!({"name": "ok.jpg", "url": u_ok}).to_string(),
                    serde_json::json!({"name": "missing.jpg", "url": u_miss}).to_string(),
                    serde_json::json!({"name": "refused.jpg", "url": u_ref_old}).to_string(),
                    serde_json::json!({"name": "recovered.jpg", "url": u_rec_old}).to_string(),
                ]
            } else {
                [
                    serde_json::json!({"name": "ok.jpg", "url": u_ok}).to_string(),
                    serde_json::json!({"name": "missing.jpg", "url": u_miss}).to_string(),
                    serde_json::json!({"name": "refused.jpg", "url": u_ref_new}).to_string(),
                    serde_json::json!({"name": "recovered.jpg", "url": u_rec_new}).to_string(),
                ]
            };
            write_list_atomically(&request.list, &lines);
            Ok(Listed::Whole)
        })));

        let task = s.manager.add_archive(new_archive(&s));
        let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;

        assert_eq!(done.state, State::Completed);
        assert_eq!(calls.load(Ordering::SeqCst), 2, "must re-list at most once per run");
        assert_eq!(path_request_count(&server, "/ok.jpg"), 1, "saved file must not be re-fetched");
        assert_eq!(path_request_count(&server, "/missing.jpg"), 1, "404 must be marked .gone immediately");
        assert_eq!(path_request_count(&server, "/refused-old.jpg"), 1);
        assert_eq!(path_request_count(&server, "/refused-new.jpg"), 1);
        assert_eq!(path_request_count(&server, "/rec-new.jpg"), 1);
        assert_eq!(zip_names(&done.path), ["ok.jpg", "recovered.jpg", zip_archive::NOT_SAVED_NOTE]);
        let mut zip = zip::ZipArchive::new(std::fs::File::open(&done.path).unwrap()).unwrap();
        let mut note = String::new();
        zip.by_name(zip_archive::NOT_SAVED_NOTE).unwrap().read_to_string(&mut note).unwrap();
        assert!(note.contains("missing.jpg") && note.contains("refused.jpg"), "{note}");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_failed_relisting_keeps_working_folder_and_try_again_lists_afresh() {
        use std::sync::atomic::AtomicUsize;

        for relist_error in
            [DownloadError::CouldNotList, DownloadError::SignInAgain(Platform::Instagram), DownloadError::Network]
        {
            let a_bytes = b"saved before failure".to_vec();
            let b_bytes = b"recovered on retry".to_vec();
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), a_bytes.clone()), ("/fresh-b.jpg".into(), b_bytes.clone())],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_fresh_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 2 {
                    return Err(relist_error);
                }
                let b_url = if call == 1 { &u_old_b } else { &u_fresh_b };
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": b_url}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(relist_error));
            assert!(TaskView::from(&failed).retryable, "{relist_error:?} must be retryable");
            assert!(folder.exists() && folder.join("a.jpg").exists(), "working folder and saved file must stay");

            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed, "Try again after {relist_error:?} must succeed");
            assert_eq!(calls.load(Ordering::SeqCst), 3);
            assert_eq!(path_request_count(&server, "/a.jpg"), 1, "saved file must not be re-fetched");
            assert_eq!(zip_names(&done.path), ["a.jpg", "b.jpg"]);
            assert!(!folder.exists());
        }

        // Empty list on second listing fails with NothingToSave and keeps working folder intact.
        {
            let a_bytes = b"saved before empty relist".to_vec();
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(vec![("/a.jpg".into(), a_bytes.clone())], behaviour);
            let s = setup(AT_ONCE);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b) = (server.url("/a.jpg"), server.url("/old-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": u_old_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                } else {
                    write_list_atomically(&request.list, &[]);
                }
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::NothingToSave));
            assert!(folder.exists() && folder.join("a.jpg").exists(), "working folder must remain on empty relist");
            assert!(!task.path.exists(), "must not produce an incomplete ZIP");
        }

        // TaskView and Manager::retry allow retrying refused archive errors (HTTP 401/403).
        {
            let server = TestServer::with_files(vec![("/a.jpg".into(), b"ok".to_vec())], Behaviour::default());
            let s = setup(AT_ONCE);
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let u_a = server.url("/a.jpg");
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    return Err(DownloadError::Http(403));
                }
                write_list_atomically(&request.list, &[serde_json::json!({"name": "a.jpg", "url": u_a}).to_string()]);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let failed = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(failed.state, State::Failed(DownloadError::Http(403)));
            assert!(TaskView::from(&failed).retryable, "archive failed with 403 must be retryable");
            s.manager.retry(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed);
            assert_eq!(calls.load(Ordering::SeqCst), 2);
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_keeps_a_saved_file_whose_post_is_gone_from_the_new_list() {
        use std::sync::atomic::AtomicUsize;

        // `fail_second`: the second listing fails, so Try again makes the new list. `pause`: a pause lands as the
        // second listing ends, so the resume reads only what is on disk.
        for (fail_second, pause) in [(false, false), (true, false), (false, true)] {
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), b"saved, then deleted there".to_vec()), ("/fresh-b.jpg".into(), b"b".to_vec())],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let (relisting_tx, relisting_rx) = std::sync::mpsc::channel();
            let gate = TestGate::default();
            let _open = gate.open_on_drop();
            let gate_bg = gate.clone();
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_fresh_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": u_old_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    return Ok(Listed::Whole);
                }
                if call == 2 && fail_second {
                    return Err(DownloadError::CouldNotList);
                }
                if call == 2 && pause {
                    let _ = relisting_tx.send(());
                    gate_bg.wait();
                }
                let line = serde_json::json!({"name": "b.jpg", "url": u_fresh_b}).to_string();
                write_list_atomically(&request.list, &[line]);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            if pause {
                relisting_rx.recv_timeout(Duration::from_secs(5)).expect("entered second listing");
                s.manager.pause(task.id);
                gate.open();
                wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
                wait_not_running(&s.manager, task.id).await;
                s.manager.resume(task.id);
            } else if fail_second {
                wait_for(&s.manager, task.id, |st| matches!(st, State::Failed(_))).await;
                wait_not_running(&s.manager, task.id).await;
                s.manager.retry(task.id);
            }
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;

            assert_eq!(done.state, State::Completed, "fail_second {fail_second}, pause {pause}");
            let mut names = zip_names(&done.path);
            names.sort();
            assert_eq!(names, ["a.jpg", "b.jpg"], "fail_second {fail_second}, pause {pause}");
            assert_eq!(path_request_count(&server, "/a.jpg"), 1, "a saved file is not fetched again");
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn archive_pause_cancel_and_close_during_second_listing_stop_cleanly() {
        use std::sync::atomic::AtomicUsize;

        // 1. Pause during second listing when lister returns Listed::Stopped, then resume.
        {
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), b"a".to_vec()), ("/fresh-b.jpg".into(), b"b".to_vec())],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let (relist_started_tx, relist_started_rx) = std::sync::mpsc::channel();
            let release_relist = TestGate::default();
            let _open = release_relist.open_on_drop();
            let release_bg = release_relist.clone();
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_fresh_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": u_old_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    return Ok(Listed::Whole);
                }
                if call == 2 {
                    let _ = relist_started_tx.send(());
                    release_bg.wait();
                    return Ok(Listed::Stopped);
                }
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": u_fresh_b}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            relist_started_rx.recv_timeout(Duration::from_secs(5)).expect("entered second listing");
            s.manager.pause(task.id);
            release_relist.open();
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 0, "pause must prevent fetching after relist");
            assert!(folder.exists() && folder.join("a.jpg").exists());

            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed);
            assert_eq!(path_request_count(&server, "/a.jpg"), 1);
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
        }

        // 2. Pause racing with second listing returning Listed::Whole: stop signal still stands.
        {
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), b"a".to_vec()), ("/fresh-b.jpg".into(), b"b".to_vec())],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let (relist_started_tx, relist_started_rx) = std::sync::mpsc::channel();
            let release_relist = TestGate::default();
            let _open = release_relist.open_on_drop();
            let release_bg = release_relist.clone();
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_fresh_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": u_old_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    return Ok(Listed::Whole);
                }
                let _ = relist_started_tx.send(());
                release_bg.wait();
                // Even if lister finishes and writes list.jsonl right as pause lands, stop must win.
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": u_fresh_b}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            relist_started_rx.recv_timeout(Duration::from_secs(5)).expect("entered second listing");
            s.manager.pause(task.id);
            release_relist.open();
            wait_for(&s.manager, task.id, |st| *st == State::Paused).await;
            wait_not_running(&s.manager, task.id).await;

            assert_eq!(s.manager.get(task.id).unwrap().state, State::Paused);
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 0, "stop check after relist must prevent fetch");

            s.manager.resume(task.id);
            let done = wait_for(&s.manager, task.id, |st| matches!(st, State::Completed | State::Failed(_))).await;
            assert_eq!(done.state, State::Completed);
            assert_eq!(path_request_count(&server, "/a.jpg"), 1);
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 1);
        }

        // 3. Cancel during second listing deletes working folder and frees slot.
        {
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), b"a".to_vec()), ("/fresh-b.jpg".into(), b"b".to_vec())],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let (relist_started_tx, relist_started_rx) = std::sync::mpsc::channel();
            let release_relist = TestGate::default();
            let _open = release_relist.open_on_drop();
            let release_bg = release_relist.clone();
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_fresh_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": u_old_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    return Ok(Listed::Whole);
                }
                let _ = relist_started_tx.send(());
                release_bg.wait();
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": u_fresh_b}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            let folder = zip_archive::folder_of(&task.path);
            relist_started_rx.recv_timeout(Duration::from_secs(5)).expect("entered second listing");
            s.manager.cancel(task.id);
            release_relist.open();
            wait_not_running(&s.manager, task.id).await;

            assert!(s.manager.get(task.id).is_none());
            assert!(!folder.exists(), "cancel during second listing must delete working folder");
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 0);
        }

        // 4. Closing Chaya (pause_all_and_wait) during second listing stops cleanly and starts no new work.
        {
            let behaviour =
                Behaviour { path_status: HashMap::from([("/old-b.jpg".into(), (403, None))]), ..Behaviour::default() };
            let server = TestServer::with_files(
                vec![("/a.jpg".into(), b"a".to_vec()), ("/fresh-b.jpg".into(), b"b".to_vec())],
                behaviour,
            );
            let s = setup(AT_ONCE);
            let (relist_started_tx, relist_started_rx) = std::sync::mpsc::channel();
            let release_relist = TestGate::default();
            let _open = release_relist.open_on_drop();
            let release_bg = release_relist.clone();
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_bg = calls.clone();
            let (u_a, u_old_b, u_fresh_b) =
                (server.url("/a.jpg"), server.url("/old-b.jpg"), server.url("/fresh-b.jpg"));
            s.manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
                let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
                if call == 1 {
                    let lines = [
                        serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                        serde_json::json!({"name": "b.jpg", "url": u_old_b}).to_string(),
                    ];
                    write_list_atomically(&request.list, &lines);
                    return Ok(Listed::Whole);
                }
                let _ = relist_started_tx.send(());
                release_bg.wait();
                let lines = [
                    serde_json::json!({"name": "a.jpg", "url": u_a}).to_string(),
                    serde_json::json!({"name": "b.jpg", "url": u_fresh_b}).to_string(),
                ];
                write_list_atomically(&request.list, &lines);
                Ok(Listed::Whole)
            })));

            let task = s.manager.add_archive(new_archive(&s));
            relist_started_rx.recv_timeout(Duration::from_secs(5)).expect("entered second listing");
            let manager = s.manager.clone();
            let drain = tokio::task::spawn_blocking(move || manager.pause_all_and_wait(Duration::from_secs(3)));
            for _ in 0..400 {
                if s.manager.inner.closing.load(Ordering::Acquire) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            release_relist.open();

            assert!(drain.await.unwrap(), "pause_all_and_wait must drain cleanly during second listing");
            assert_eq!(s.manager.get(task.id).unwrap().state, State::Paused);
            assert_eq!(path_request_count(&server, "/fresh-b.jpg"), 0);
            assert!(lock(&s.manager.inner.running).is_empty());
        }
    }

    fn new_deferred(s: &Setup, title: &str, page_url: &str, wanted: Wanted) -> NewDeferred {
        NewDeferred {
            title: title.into(),
            page_url: page_url.into(),
            wanted,
            folder: s.folder.path().join("Downloads"),
            thumbnail: None,
        }
    }

    fn direct_source(url: String) -> Source {
        Source { url, ..Source::default() }
    }

    #[tokio::test]
    async fn deferred_download_resolves_downloads_avoids_name_collision_and_keeps_group_none() {
        let payload = b"resolved-video-bytes".to_vec();
        let server = TestServer::with_files(vec![("/v1.mp4".into(), payload.clone())], Behaviour::default());
        let s = setup(AT_ONCE);
        let downloads = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&downloads).unwrap();
        // Pre-create a colliding file so names::unique_path must rename the resolved video.
        std::fs::write(downloads.join("Talk.mp4"), b"existing").unwrap();

        let video_url = server.url("/v1.mp4");
        s.manager.set_deferred_resolver(Arc::new(move |_task, wanted, _cancel| {
            let video_url = video_url.clone();
            Box::pin(async move {
                assert_eq!(wanted, Wanted::UpTo1080);
                Ok(ResolvedDeferred {
                    title: Some("Talk".into()),
                    choice: "1080p MP4".into(),
                    kind: Kind::Video,
                    file_name: "Talk.mp4".into(),
                    source: direct_source(video_url),
                    sound: None,
                    thumbnail: Some("https://img.example/t.jpg".into()),
                    subtitles: None,
                    chapters: vec![],
                })
            })
        }));

        let task =
            s.manager.add_deferred(new_deferred(&s, "Talk", "https://www.youtube.com/watch?v=v1", Wanted::UpTo1080));
        assert_eq!(task.deferred, Some(Wanted::UpTo1080));
        assert_eq!(task.group, None);

        wait_not_running(&s.manager, task.id).await;
        let done = s.manager.get(task.id).unwrap();
        assert_eq!(done.state, State::Completed);
        assert_eq!(done.deferred, None);
        assert_eq!(done.group, None);
        assert_eq!(done.choice, "1080p MP4");
        assert_eq!(done.path.file_name().unwrap(), "Talk (2).mp4");
        assert_eq!(std::fs::read(&done.path).unwrap(), payload);
        assert_eq!(std::fs::read(downloads.join("Talk.mp4")).unwrap(), b"existing");
    }

    #[tokio::test]
    async fn many_deferred_videos_are_queued_in_order_with_one_write_and_their_own_names() {
        let s = setup(AT_ONCE);
        s.manager.set_deferred_resolver(Arc::new(|_task, _wanted, _cancel| Box::pin(std::future::pending())));
        let videos: Vec<NewDeferred> = (0..200)
            .map(|n| {
                let url = format!("https://www.youtube.com/watch?v=v{n}");
                new_deferred(&s, "Same title", &url, Wanted::UpTo1080)
            })
            .collect();
        let before = s.manager.inner.save_count.load(Ordering::Relaxed);
        let prepared = Mutex::new(Vec::new());

        let added = s.manager.add_all_deferred(videos, |id| {
            assert!(s.manager.get(id).is_none(), "prepared before it is queued");
            lock(&prepared).push(id);
        });

        // One write for the list, one for each download started, and what the started ones write meanwhile.
        let writes = s.manager.inner.save_count.load(Ordering::Relaxed) - before;
        assert!(writes <= 1 + 3 * AT_ONCE, "{writes} writes for {} videos", added.len());
        assert_eq!(added.iter().map(|t| t.id).collect::<Vec<_>>(), *lock(&prepared));
        assert!(added.iter().enumerate().all(|(n, t)| t.page_url.ends_with(&format!("=v{n}"))));
        let names: HashSet<_> = added.iter().map(|t| t.path.clone()).collect();
        assert_eq!(names.len(), added.len(), "every video has a name of its own");
        let stored: Vec<Task> = serde_json::from_slice(&std::fs::read(&s.manager.inner.store).unwrap()).unwrap();
        assert_eq!(stored.iter().filter(|t| t.deferred == Some(Wanted::UpTo1080)).count(), 200);
        for task in &added {
            s.manager.cancel(task.id);
        }
    }

    #[tokio::test]
    async fn deferred_lookups_are_bounded_to_two_at_once() {
        use std::sync::atomic::AtomicUsize;
        let server = TestServer::with_files(
            vec![
                ("/1.mp4".into(), b"1".to_vec()),
                ("/2.mp4".into(), b"2".to_vec()),
                ("/3.mp4".into(), b"3".to_vec()),
                ("/4.mp4".into(), b"4".to_vec()),
            ],
            Behaviour::default(),
        );
        // Allow 4 simultaneous downloads so only DEFERRED_LOOKUPS_AT_ONCE (2) bounds lookups.
        let s = setup(4);
        let active = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        let (entered_tx, mut entered_rx) = tokio::sync::mpsc::unbounded_channel();
        let (release_tx, release_rx) = watch::channel(false);

        let active_bg = active.clone();
        let peak_bg = peak.clone();
        let urls = [server.url("/1.mp4"), server.url("/2.mp4"), server.url("/3.mp4"), server.url("/4.mp4")];
        s.manager.set_deferred_resolver(Arc::new(move |task, _wanted, _cancel| {
            let active = active_bg.clone();
            let peak = peak_bg.clone();
            let entered_tx = entered_tx.clone();
            let mut release_rx = release_rx.clone();
            let idx: usize = task.title.parse().unwrap();
            let url = urls[idx - 1].clone();
            Box::pin(async move {
                let now = active.fetch_add(1, Ordering::SeqCst) + 1;
                peak.fetch_max(now, Ordering::SeqCst);
                let _ = entered_tx.send(idx);
                let _ = release_rx.wait_for(|&open| open).await;
                active.fetch_sub(1, Ordering::SeqCst);
                Ok(ResolvedDeferred {
                    title: None,
                    choice: "720p MP4".into(),
                    kind: Kind::Video,
                    file_name: format!("video-{idx}.mp4"),
                    source: direct_source(url),
                    sound: None,
                    thumbnail: None,
                    subtitles: None,
                    chapters: vec![],
                })
            })
        }));

        let tasks: Vec<_> = (1..=4)
            .map(|i| {
                s.manager.add_deferred(new_deferred(
                    &s,
                    &i.to_string(),
                    &format!("https://www.youtube.com/watch?v=v{i}"),
                    Wanted::UpTo720,
                ))
            })
            .collect();

        // Wait for the first two lookups to enter the resolver.
        tokio::time::timeout(Duration::from_secs(5), entered_rx.recv()).await.unwrap().expect("first lookup");
        tokio::time::timeout(Duration::from_secs(5), entered_rx.recv()).await.unwrap().expect("second lookup");
        tokio::task::yield_now().await;
        // No third lookup may enter while the first two hold the semaphore.
        assert!(entered_rx.try_recv().is_err(), "more than two deferred lookups ran at once");
        assert_eq!(peak.load(Ordering::SeqCst), DEFERRED_LOOKUPS_AT_ONCE);

        let _ = release_tx.send(true);
        for task in &tasks {
            wait_not_running(&s.manager, task.id).await;
            assert_eq!(s.manager.get(task.id).unwrap().state, State::Completed);
        }
        assert!(peak.load(Ordering::SeqCst) <= DEFERRED_LOOKUPS_AT_ONCE);
    }

    #[tokio::test]
    async fn deferred_download_pause_and_resume_during_lookup() {
        use std::sync::atomic::AtomicUsize;
        let payload = b"resumed-video".to_vec();
        let server = TestServer::with_files(vec![("/v.mp4".into(), payload.clone())], Behaviour::default());
        let s = setup(AT_ONCE);
        let calls = Arc::new(AtomicUsize::new(0));
        let (started_tx, mut started_rx) = tokio::sync::mpsc::unbounded_channel();
        let (release_tx, release_rx) = watch::channel(false);

        let calls_bg = calls.clone();
        let url = server.url("/v.mp4");
        s.manager.set_deferred_resolver(Arc::new(move |_task, _wanted, cancel| {
            let call = calls_bg.fetch_add(1, Ordering::SeqCst) + 1;
            let started_tx = started_tx.clone();
            let mut release_rx = release_rx.clone();
            let url = url.clone();
            Box::pin(async move {
                if call == 1 {
                    let _ = started_tx.send(());
                    let _ = release_rx.wait_for(|&open| open).await;
                    assert!(cancel.load(Ordering::Acquire), "pause must cancel in-flight lookup");
                }
                Ok(ResolvedDeferred {
                    title: None,
                    choice: "1080p MP4".into(),
                    kind: Kind::Video,
                    file_name: "Paused.mp4".into(),
                    source: direct_source(url),
                    sound: None,
                    thumbnail: None,
                    subtitles: None,
                    chapters: vec![],
                })
            })
        }));

        let task = s.manager.add_deferred(new_deferred(
            &s,
            "Paused",
            "https://www.youtube.com/watch?v=paused",
            Wanted::UpTo1080,
        ));
        tokio::time::timeout(Duration::from_secs(5), started_rx.recv()).await.unwrap().expect("lookup started");
        assert_eq!(s.manager.get(task.id).unwrap().step, Some(Step::Finding));

        s.manager.pause(task.id);
        let _ = release_tx.send(true);
        wait_not_running(&s.manager, task.id).await;

        let paused = s.manager.get(task.id).unwrap();
        assert_eq!(paused.state, State::Paused);
        assert_eq!(paused.deferred, Some(Wanted::UpTo1080), "paused before resolving keeps deferred");
        assert_eq!(path_request_count(&server, "/v.mp4"), 0);

        s.manager.resume(task.id);
        wait_not_running(&s.manager, task.id).await;
        let done = s.manager.get(task.id).unwrap();
        assert_eq!(done.state, State::Completed);
        assert_eq!(done.deferred, None);
        assert_eq!(std::fs::read(&done.path).unwrap(), payload);
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn deferred_download_cancel_during_lookup_stops_flag_and_writes_nothing() {
        let server = TestServer::with_files(vec![("/v.mp4".into(), b"nope".to_vec())], Behaviour::default());
        let s = setup(AT_ONCE);
        let downloads = s.folder.path().join("Downloads");
        std::fs::create_dir_all(&downloads).unwrap();
        let (started_tx, mut started_rx) = tokio::sync::mpsc::unbounded_channel();
        let (release_tx, release_rx) = watch::channel(false);
        let cancel_observed = Arc::new(AtomicBool::new(false));

        let cancel_observed_bg = cancel_observed.clone();
        let url = server.url("/v.mp4");
        s.manager.set_deferred_resolver(Arc::new(move |_task, _wanted, cancel| {
            let started_tx = started_tx.clone();
            let mut release_rx = release_rx.clone();
            let cancel_observed = cancel_observed_bg.clone();
            let url = url.clone();
            Box::pin(async move {
                let _ = started_tx.send(cancel.clone());
                let _ = release_rx.wait_for(|&open| open).await;
                cancel_observed.store(cancel.load(Ordering::Acquire), Ordering::Release);
                Ok(ResolvedDeferred {
                    title: None,
                    choice: "1080p MP4".into(),
                    kind: Kind::Video,
                    file_name: "Cancelled.mp4".into(),
                    source: direct_source(url),
                    sound: None,
                    thumbnail: None,
                    subtitles: None,
                    chapters: vec![],
                })
            })
        }));

        let task = s.manager.add_deferred(new_deferred(
            &s,
            "Cancelled",
            "https://www.youtube.com/watch?v=cancel",
            Wanted::UpTo1080,
        ));
        let lookup_cancel =
            tokio::time::timeout(Duration::from_secs(5), started_rx.recv()).await.unwrap().expect("lookup started");
        s.manager.cancel(task.id);
        let _ = release_tx.send(true);
        wait_not_running(&s.manager, task.id).await;

        assert!(lookup_cancel.load(Ordering::Acquire), "cancel must raise the lookup cancel flag");
        assert!(s.manager.get(task.id).is_none());
        assert_eq!(path_request_count(&server, "/v.mp4"), 0);
        assert!(std::fs::read_dir(&downloads).unwrap().next().is_none(), "no file may be written");
    }

    #[tokio::test]
    async fn deferred_download_failure_isolation_and_retry() {
        use std::sync::atomic::AtomicUsize;
        let payload = b"good-video".to_vec();
        let server = TestServer::with_files(vec![("/good.mp4".into(), payload.clone())], Behaviour::default());
        let s = setup(AT_ONCE);
        let flaky_attempts = Arc::new(AtomicUsize::new(0));
        let flaky_bg = flaky_attempts.clone();
        let good_url = server.url("/good.mp4");

        s.manager.set_deferred_resolver(Arc::new(move |task, _wanted, _cancel| {
            let flaky = flaky_bg.clone();
            let good_url = good_url.clone();
            Box::pin(async move {
                match task.page_url.as_str() {
                    "https://www.youtube.com/watch?v=private" => Err(DownloadError::VideoPrivate),
                    "https://www.youtube.com/watch?v=flaky" => {
                        if flaky.fetch_add(1, Ordering::SeqCst) == 0 {
                            Err(DownloadError::CouldNotLookUp)
                        } else {
                            Ok(ResolvedDeferred {
                                title: None,
                                choice: "1080p MP4".into(),
                                kind: Kind::Video,
                                file_name: "Flaky.mp4".into(),
                                source: direct_source(good_url),
                                sound: None,
                                thumbnail: None,
                                subtitles: None,
                                chapters: vec![],
                            })
                        }
                    }
                    _ => Ok(ResolvedDeferred {
                        title: None,
                        choice: "1080p MP4".into(),
                        kind: Kind::Video,
                        file_name: "Good.mp4".into(),
                        source: direct_source(good_url),
                        sound: None,
                        thumbnail: None,
                        subtitles: None,
                        chapters: vec![],
                    }),
                }
            })
        }));

        let priv_task = s.manager.add_deferred(new_deferred(
            &s,
            "Private",
            "https://www.youtube.com/watch?v=private",
            Wanted::UpTo1080,
        ));
        let flaky_task = s.manager.add_deferred(new_deferred(
            &s,
            "Flaky",
            "https://www.youtube.com/watch?v=flaky",
            Wanted::UpTo1080,
        ));
        let good_task =
            s.manager.add_deferred(new_deferred(&s, "Good", "https://www.youtube.com/watch?v=good", Wanted::UpTo1080));

        for id in [priv_task.id, flaky_task.id, good_task.id] {
            wait_not_running(&s.manager, id).await;
        }

        let priv_done = s.manager.get(priv_task.id).unwrap();
        assert_eq!(priv_done.state, State::Failed(DownloadError::VideoPrivate));
        assert!(!DownloadError::VideoPrivate.retryable());

        let flaky_failed = s.manager.get(flaky_task.id).unwrap();
        assert_eq!(flaky_failed.state, State::Failed(DownloadError::CouldNotLookUp));
        assert!(DownloadError::CouldNotLookUp.retryable());
        assert_eq!(flaky_failed.deferred, Some(Wanted::UpTo1080));

        // Sibling video succeeded despite failures.
        assert_eq!(s.manager.get(good_task.id).unwrap().state, State::Completed);

        // Try again on the retryable video succeeds.
        s.manager.retry(flaky_task.id);
        wait_not_running(&s.manager, flaky_task.id).await;
        let flaky_done = s.manager.get(flaky_task.id).unwrap();
        assert_eq!(flaky_done.state, State::Completed);
        assert_eq!(flaky_done.deferred, None);
        assert_eq!(std::fs::read(&flaky_done.path).unwrap(), payload);
    }

    #[tokio::test]
    async fn deferred_download_persists_across_restart_and_legacy_file_loads_cleanly() {
        let payload = b"after-restart".to_vec();
        let server = TestServer::with_files(vec![("/restored.mp4".into(), payload.clone())], Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let store = dir.path().join("downloads.json");
        let downloads = dir.path().join("downloads");
        std::fs::create_dir_all(&downloads).unwrap();

        // First run: enqueue a deferred task, pause it while looking up, and drop the manager.
        let id = {
            let mgr = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
            let (started_tx, mut started_rx) = tokio::sync::mpsc::unbounded_channel();
            let (release_tx, release_rx) = watch::channel(false);
            mgr.set_deferred_resolver(Arc::new(move |_task, _wanted, _cancel| {
                let started_tx = started_tx.clone();
                let mut release_rx = release_rx.clone();
                Box::pin(async move {
                    let _ = started_tx.send(());
                    let _ = release_rx.wait_for(|&open| open).await;
                    Err(DownloadError::CouldNotLookUp)
                })
            }));
            let task = mgr.add_deferred(NewDeferred {
                title: "Restored".into(),
                page_url: "https://www.youtube.com/watch?v=restored".into(),
                wanted: Wanted::Sound,
                folder: downloads.clone(),
                thumbnail: None,
            });
            tokio::time::timeout(Duration::from_secs(5), started_rx.recv()).await.unwrap().expect("lookup started");
            mgr.pause(task.id);
            let _ = release_tx.send(true);
            wait_not_running(&mgr, task.id).await;
            task.id
        };

        // Reopen from downloads.json: task must come back Paused with deferred: Some(Wanted::Sound).
        let reopened = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
        let restored = reopened.get(id).unwrap();
        assert_eq!(restored.state, State::Paused);
        assert_eq!(restored.deferred, Some(Wanted::Sound));
        assert_eq!(restored.page_url, "https://www.youtube.com/watch?v=restored");

        let url = server.url("/restored.mp4");
        reopened.set_deferred_resolver(Arc::new(move |_task, wanted, _cancel| {
            let url = url.clone();
            Box::pin(async move {
                assert_eq!(wanted, Wanted::Sound);
                Ok(ResolvedDeferred {
                    title: None,
                    choice: "Audio only · M4A".into(),
                    kind: Kind::Audio,
                    file_name: "Restored.m4a".into(),
                    source: direct_source(url),
                    sound: None,
                    thumbnail: None,
                    subtitles: None,
                    chapters: vec![],
                })
            })
        }));

        reopened.resume(id);
        wait_not_running(&reopened, id).await;
        let done = reopened.get(id).unwrap();
        assert_eq!(done.state, State::Completed);
        assert_eq!(done.deferred, None);
        assert_eq!(done.kind, Kind::Audio);
        assert_eq!(std::fs::read(&done.path).unwrap(), payload);

        // Legacy downloads.json without a "deferred" field loads cleanly with deferred: None.
        let mut raw: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(&store).unwrap()).unwrap();
        if let Some(arr) = raw.as_array_mut() {
            for item in arr {
                if let Some(obj) = item.as_object_mut() {
                    obj.remove("deferred");
                }
            }
        }
        std::fs::write(&store, serde_json::to_string_pretty(&raw).unwrap()).unwrap();
        let legacy = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
        assert_eq!(legacy.get(id).unwrap().deferred, None);
    }

    mod torrent_tests {
        use super::*;
        use std::net::{Ipv4Addr, SocketAddr};
        use std::sync::atomic::AtomicBool;

        async fn start_local_seeder(seed_root: &Path, target: &Path) -> (Arc<librqbit::Session>, String, String) {
            let seeder = librqbit::Session::new_with_opts(
                seed_root.to_path_buf(),
                librqbit::SessionOptions {
                    dht: None,
                    disable_local_service_discovery: true,
                    persistence: None,
                    listen: Some(librqbit::ListenerOptions {
                        mode: librqbit::ListenerMode::TcpOnly,
                        listen_addr: SocketAddr::from((Ipv4Addr::LOCALHOST, 0)),
                        enable_upnp_port_forwarding: false,
                        ipv4_only: true,
                        ..librqbit::ListenerOptions::default()
                    }),
                    ipv4_only: true,
                    ..librqbit::SessionOptions::default()
                },
            )
            .await
            .unwrap();
            let (created, _handle) = seeder.create_and_serve_torrent(target, Default::default()).await.unwrap();
            let addr = seeder.listen_addr().expect("seeder listen addr");
            let hash_hex = created.info_hash().as_string();
            let magnet =
                format!("magnet:?xt=urn:btih:{hash_hex}&dn=Local+Seed&ws=https://blocked.example/seed&x.pe={addr}");
            (seeder, hash_hex, magnet)
        }

        fn hex_to_base32(hex: &str) -> String {
            const ALPHABET: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
            let bytes: Vec<u8> =
                (0..hex.len()).step_by(2).map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap()).collect();
            let mut out = String::new();
            let mut buf: u32 = 0;
            let mut bits: u8 = 0;
            for b in bytes {
                buf = (buf << 8) | u32::from(b);
                bits += 8;
                while bits >= 5 {
                    bits -= 5;
                    out.push(ALPHABET[((buf >> bits) & 0x1f) as usize] as char);
                }
            }
            out
        }

        #[tokio::test]
        async fn torrent_first_start_downloads_from_local_peer_and_deduplicates_hex_and_base32() {
            let dir = tempfile::tempdir().unwrap();
            let seed_dir = dir.path().join("seed");
            let dl_dir = dir.path().join("downloads");
            std::fs::create_dir_all(&seed_dir).unwrap();
            let payload = b"chaya local torrent payload! ".repeat(256);
            let seed_file = seed_dir.join("sample.txt");
            std::fs::write(&seed_file, &payload).unwrap();

            let (seeder, hash_hex, magnet) = start_local_seeder(&seed_dir, &seed_file).await;
            let downloader = Arc::new(RqbitDownloader::local_only());
            let store = dir.path().join("downloads.json");
            let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            manager.set_torrent_downloader(downloader.clone());

            let (task, added) = manager
                .add_torrent(NewTorrent {
                    magnet: magnet.clone(),
                    title: None,
                    page_url: String::new(),
                    folder: dl_dir.clone(),
                    thumbnail: None,
                })
                .unwrap();
            assert!(added);

            // Adding the same torrent with a Base32 info hash deduplicates to the existing task.
            let b32_magnet = format!("magnet:?xt=urn:btih:{}&dn=Duplicate", hex_to_base32(&hash_hex));
            let (dup, added_dup) = manager
                .add_torrent(NewTorrent {
                    magnet: b32_magnet,
                    title: None,
                    page_url: String::new(),
                    folder: dl_dir,
                    thumbnail: None,
                })
                .unwrap();
            assert!(!added_dup);
            assert_eq!(dup.id, task.id);

            wait_not_running(&manager, task.id).await;
            let done = manager.get(task.id).unwrap();
            assert_eq!(done.state, State::Completed);
            assert_eq!(done.kind, Kind::File);
            assert_eq!(std::fs::read(&done.path).unwrap(), payload);
            assert!(!downloader.is_online(), "session must shut down immediately on completion");

            seeder.stop().await;
        }

        #[tokio::test]
        async fn torrent_pause_and_resume_with_local_peer() {
            let dir = tempfile::tempdir().unwrap();
            let seed_dir = dir.path().join("seed");
            let dl_dir = dir.path().join("downloads");
            std::fs::create_dir_all(&seed_dir).unwrap();
            let payload = b"pause and resume local peer! ".repeat(256);
            let seed_file = seed_dir.join("movie.mp4");
            std::fs::write(&seed_file, &payload).unwrap();

            let (seeder, _hash_hex, magnet) = start_local_seeder(&seed_dir, &seed_file).await;

            // Wrap RqbitDownloader so the first attempt pauses deterministically while active,
            // and the second attempt (after resume) completes from the real local peer.
            struct PauseOnceDownloader {
                inner: Arc<RqbitDownloader>,
                paused_once: AtomicBool,
                entered_tx: Mutex<Option<tokio::sync::oneshot::Sender<()>>>,
            }
            impl TorrentDownloader for PauseOnceDownloader {
                fn download<'a>(
                    &'a self,
                    magnet: &'a str,
                    folder: &'a Path,
                    mut stop: watch::Receiver<bool>,
                    callbacks: TorrentCallbacks,
                ) -> Pin<Box<dyn Future<Output = Result<TorrentOutcome, DownloadError>> + Send + 'a>> {
                    Box::pin(async move {
                        if !self.paused_once.swap(true, Ordering::SeqCst) {
                            if let Some(tx) = lock(&self.entered_tx).take() {
                                let _ = tx.send(());
                            }
                            http::until_stopped(&mut stop).await;
                            return Ok(TorrentOutcome::Stopped);
                        }
                        self.inner.download(magnet, folder, stop, callbacks).await
                    })
                }
                fn is_online(&self) -> bool {
                    self.inner.is_online()
                }
            }

            let inner = Arc::new(RqbitDownloader::local_only());
            let (entered_tx, entered_rx) = tokio::sync::oneshot::channel();
            let wrapped = Arc::new(PauseOnceDownloader {
                inner: inner.clone(),
                paused_once: AtomicBool::new(false),
                entered_tx: Mutex::new(Some(entered_tx)),
            });

            let store = dir.path().join("downloads.json");
            let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            manager.set_torrent_downloader(wrapped);

            let (task, _) = manager
                .add_torrent(NewTorrent {
                    magnet,
                    title: None,
                    page_url: String::new(),
                    folder: dl_dir,
                    thumbnail: None,
                })
                .unwrap();

            entered_rx.await.unwrap();
            manager.pause(task.id);
            wait_not_running(&manager, task.id).await;
            assert_eq!(manager.get(task.id).unwrap().state, State::Paused);
            assert!(!inner.is_online());

            manager.resume(task.id);
            wait_not_running(&manager, task.id).await;
            let done = manager.get(task.id).unwrap();
            assert_eq!(done.state, State::Completed);
            assert_eq!(done.kind, Kind::Video);
            assert_eq!(std::fs::read(&done.path).unwrap(), payload);
            assert!(!inner.is_online());

            seeder.stop().await;
        }

        #[tokio::test]
        async fn torrent_try_again_after_storage_full_succeeds_from_local_peer() {
            let dir = tempfile::tempdir().unwrap();
            let seed_dir = dir.path().join("seed");
            let dl_dir = dir.path().join("downloads");
            std::fs::create_dir_all(&seed_dir).unwrap();
            let payload = b"retry after storage full! ".repeat(256);
            let seed_file = seed_dir.join("track.mp3");
            std::fs::write(&seed_file, &payload).unwrap();

            let (seeder, _hash_hex, magnet) = start_local_seeder(&seed_dir, &seed_file).await;
            let downloader = Arc::new(RqbitDownloader::local_only());
            let store = dir.path().join("downloads.json");
            let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            manager.set_torrent_downloader(downloader.clone());
            // Simulate less than 50 MiB free space.
            manager.set_torrent_free_bytes(Some(Arc::new(|_| Some(1024))));

            let (task, _) = manager
                .add_torrent(NewTorrent {
                    magnet,
                    title: None,
                    page_url: String::new(),
                    folder: dl_dir,
                    thumbnail: None,
                })
                .unwrap();

            wait_not_running(&manager, task.id).await;
            let failed = manager.get(task.id).unwrap();
            assert_eq!(failed.state, State::Failed(DownloadError::StorageFull));
            assert!(TaskView::from(&failed).retryable, "StorageFull must expose Try again");
            assert!(!downloader.is_online());

            // Free up space and click Try again.
            manager.set_torrent_free_bytes(None);
            manager.retry(task.id);
            wait_not_running(&manager, task.id).await;

            let done = manager.get(task.id).unwrap();
            assert_eq!(done.state, State::Completed);
            assert_eq!(done.kind, Kind::Audio);
            assert_eq!(std::fs::read(&done.path).unwrap(), payload);
            assert!(!downloader.is_online());

            seeder.stop().await;
        }

        #[tokio::test]
        async fn torrent_cancel_while_finding_metadata_cleans_up_and_closes_session() {
            let dir = tempfile::tempdir().unwrap();
            let dl_dir = dir.path().join("downloads");
            let silent = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let silent_addr = silent.local_addr().unwrap();
            let (accepted_tx, accepted_rx) = tokio::sync::oneshot::channel();
            let server = tokio::spawn(async move {
                if let Ok((_stream, _)) = silent.accept().await {
                    let _ = accepted_tx.send(());
                    std::future::pending::<()>().await;
                }
            });

            let downloader = Arc::new(RqbitDownloader::local_only());
            let store = dir.path().join("downloads.json");
            let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            manager.set_torrent_downloader(downloader.clone());

            let magnet =
                format!("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Pending&x.pe={silent_addr}");
            let (task, _) = manager
                .add_torrent(NewTorrent {
                    magnet,
                    title: None,
                    page_url: String::new(),
                    folder: dl_dir,
                    thumbnail: None,
                })
                .unwrap();
            let work_folder = task.torrent_folder();

            accepted_rx.await.unwrap();
            assert!(downloader.is_online(), "session should be online while finding metadata");

            manager.cancel(task.id);
            wait_not_running(&manager, task.id).await;

            assert!(manager.get(task.id).is_none());
            assert!(!downloader.is_online(), "session must close immediately after cancel");
            assert!(!work_folder.exists(), "torrent work folder must be deleted on cancel");
            server.abort();
        }

        #[tokio::test]
        async fn torrent_restored_after_restart_resumes_and_completes_from_local_peer() {
            let dir = tempfile::tempdir().unwrap();
            let seed_dir = dir.path().join("seed");
            let dl_dir = dir.path().join("downloads");
            std::fs::create_dir_all(&seed_dir).unwrap();
            let payload = b"restored after restart! ".repeat(256);
            let seed_file = seed_dir.join("restored.txt");
            std::fs::write(&seed_file, &payload).unwrap();

            let (seeder, _hash_hex, magnet) = start_local_seeder(&seed_dir, &seed_file).await;
            let store = dir.path().join("downloads.json");

            // First run: start against a silent downloader so we pause cleanly on app close.
            let (entered_tx, entered_rx) = tokio::sync::oneshot::channel();
            struct WaitUntilStop(Mutex<Option<tokio::sync::oneshot::Sender<()>>>);
            impl TorrentDownloader for WaitUntilStop {
                fn download<'a>(
                    &'a self,
                    _magnet: &'a str,
                    _folder: &'a Path,
                    mut stop: watch::Receiver<bool>,
                    _callbacks: TorrentCallbacks,
                ) -> Pin<Box<dyn Future<Output = Result<TorrentOutcome, DownloadError>> + Send + 'a>> {
                    Box::pin(async move {
                        if let Some(tx) = lock(&self.0).take() {
                            let _ = tx.send(());
                        }
                        http::until_stopped(&mut stop).await;
                        Ok(TorrentOutcome::Stopped)
                    })
                }
            }

            let manager = Manager::open(store.clone(), Client::new(), Handle::current(), Box::new(|_| {}));
            manager.set_torrent_downloader(Arc::new(WaitUntilStop(Mutex::new(Some(entered_tx)))));
            let (task, _) = manager
                .add_torrent(NewTorrent {
                    magnet,
                    title: None,
                    page_url: String::new(),
                    folder: dl_dir,
                    thumbnail: None,
                })
                .unwrap();
            entered_rx.await.unwrap();
            let close_manager = manager.clone();
            assert!(tokio::task::spawn_blocking(move || close_manager.pause_all_and_wait(Duration::from_secs(5)))
                .await
                .unwrap());

            // Reopen from downloads.json and complete from the real local peer.
            let reopened = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            let downloader = Arc::new(RqbitDownloader::local_only());
            reopened.set_torrent_downloader(downloader.clone());

            let restored = reopened.get(task.id).unwrap();
            assert_eq!(restored.state, State::Paused);
            assert!(restored.is_torrent());

            reopened.resume(task.id);
            wait_not_running(&reopened, task.id).await;

            let done = reopened.get(task.id).unwrap();
            assert_eq!(done.state, State::Completed);
            assert_eq!(std::fs::read(&done.path).unwrap(), payload);
            assert!(!downloader.is_online());

            seeder.stop().await;
        }

        #[tokio::test]
        async fn torrent_multi_file_album_mixed_and_zip_completion_from_local_peer() {
            let dir = tempfile::tempdir().unwrap();
            let dl_dir = dir.path().join("downloads");
            let store = dir.path().join("downloads.json");
            let manager = Manager::open(store, Client::new(), Handle::current(), Box::new(|_| {}));
            let downloader = Arc::new(RqbitDownloader::local_only());
            manager.set_torrent_downloader(downloader.clone());

            // 1. All-picture torrent -> grouped album.
            let pics_seed = dir.path().join("seed_pics");
            let pics_folder = pics_seed.join("Holiday");
            std::fs::create_dir_all(&pics_folder).unwrap();
            std::fs::write(pics_folder.join("01.jpg"), b"jpg-one").unwrap();
            std::fs::write(pics_folder.join("02.jpg"), b"jpg-two").unwrap();
            let (seeder_pics, _, magnet_pics) = start_local_seeder(&pics_seed, &pics_folder).await;
            let (pics_task, _) = manager
                .add_torrent(NewTorrent {
                    magnet: magnet_pics,
                    title: Some("Holiday".into()),
                    page_url: String::new(),
                    folder: dl_dir.clone(),
                    thumbnail: None,
                })
                .unwrap();
            wait_not_running(&manager, pics_task.id).await;
            let pic_entries: Vec<Task> = manager
                .list()
                .into_iter()
                .filter(|t| t.group.as_deref() == Some(&format!("{}\n{}", pics_task.source.url, pics_task.id)))
                .collect();
            assert_eq!(pic_entries.len(), 2);
            assert!(pic_entries.iter().all(|t| t.state == State::Completed && t.kind == Kind::Picture));
            seeder_pics.stop().await;

            // 2. Mixed torrent -> individual entries, largest file becomes primary task.
            let mixed_seed = dir.path().join("seed_mixed");
            let mixed_folder = mixed_seed.join("Release");
            std::fs::create_dir_all(&mixed_folder).unwrap();
            std::fs::write(mixed_folder.join("notes.txt"), b"hi").unwrap();
            std::fs::write(mixed_folder.join("feature.mp4"), b"0123456789abcdef".repeat(32)).unwrap();
            let (seeder_mixed, _, magnet_mixed) = start_local_seeder(&mixed_seed, &mixed_folder).await;
            let (mixed_task, _) = manager
                .add_torrent(NewTorrent {
                    magnet: magnet_mixed,
                    title: Some("Release".into()),
                    page_url: String::new(),
                    folder: dl_dir.clone(),
                    thumbnail: None,
                })
                .unwrap();
            wait_not_running(&manager, mixed_task.id).await;
            let primary = manager.get(mixed_task.id).unwrap();
            assert_eq!(primary.state, State::Completed);
            assert_eq!(primary.kind, Kind::Video);
            assert_eq!(primary.group, None);
            assert_eq!(primary.path.file_name().unwrap(), "feature.mp4");
            seeder_mixed.stop().await;

            // 3. >100 non-picture files -> single ZIP archive.
            let many_seed = dir.path().join("seed_many");
            let many_folder = many_seed.join("ManyFiles");
            std::fs::create_dir_all(&many_folder).unwrap();
            for i in 0..101 {
                std::fs::write(many_folder.join(format!("file_{i:03}.txt")), format!("content-{i}")).unwrap();
            }
            let (seeder_many, _, magnet_many) = start_local_seeder(&many_seed, &many_folder).await;
            let (many_task, _) = manager
                .add_torrent(NewTorrent {
                    magnet: magnet_many,
                    title: Some("ManyFiles".into()),
                    page_url: String::new(),
                    folder: dl_dir,
                    thumbnail: None,
                })
                .unwrap();
            wait_not_running(&manager, many_task.id).await;
            let archived = manager.get(many_task.id).unwrap();
            assert_eq!(archived.state, State::Completed);
            assert_eq!(archived.kind, Kind::Archive);
            assert_eq!(archived.path.extension().and_then(|e| e.to_str()), Some("zip"));
            let zip_file = std::fs::File::open(&archived.path).unwrap();
            let archive = zip::ZipArchive::new(zip_file).unwrap();
            assert_eq!(archive.len(), 101);
            assert!(!many_task.torrent_folder().exists(), "source folder should be removed after packing ZIP");
            seeder_many.stop().await;

            assert!(!downloader.is_online());
        }

        #[test]
        fn older_downloads_json_still_loads_cleanly() {
            let dir = tempfile::tempdir().unwrap();
            let store = dir.path().join("downloads.json");
            let legacy_json = serde_json::json!([{
                "id": 42,
                "title": "Old Video",
                "page_url": "https://example.com/watch",
                "choice": "720p",
                "kind": "video",
                "path": dir.path().join("Old Video.mp4"),
                "source": { "url": "https://example.com/v.mp4" },
                "thumbnail": null,
                "group": null,
                "state": "completed",
                "done": 100,
                "total": 100,
                "added": 1700000000
            }]);
            std::fs::write(&store, serde_json::to_string_pretty(&legacy_json).unwrap()).unwrap();

            let rt = tokio::runtime::Runtime::new().unwrap();
            let manager = Manager::open(store, Client::new(), rt.handle().clone(), Box::new(|_| {}));
            let loaded = manager.get(42).expect("legacy task must still load");
            assert_eq!(loaded.title, "Old Video");
            assert_eq!(loaded.state, State::Completed);
            assert!(!loaded.is_torrent());
        }
    }
}

//! Running the engine: the bundled Python with `chaya_engine`, as a program.
//!
//! The phone calls the engine through Chaquopy. On Windows the app starts
//! `python -I run.py extract URL --cache DIR --fragments --subtitles [--js-runtime qjs.exe]` and reads the one line of JSON it
//! prints
//! (`chaya_engine/cli.py`). A lookup that runs too long is stopped; an engine that crashes, or prints something
//! that is not its answer, is reported as the engine's failure, not the link's.

use std::collections::HashMap;
use std::ffi::OsString;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Child, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::thread;
use std::time::{Duration, Instant};

use serde_json::Value;

use crate::download::archive::{ListRequest, Listed};
use crate::download::error::DownloadError;
use crate::files::{self, FoundFile, Place, Problem, Query, SiteStatus};
use crate::links::Platform;
use crate::media::{self, Failure, FailureKind, Media};
use crate::playlist::{self, PlaylistListRequest, PlaylistListed};
use crate::program::program_blocking;

/// Shared cancellation signal polled by synchronous [`Engine`] subprocesses.
pub type CancelFlag = Arc<AtomicBool>;

/// Creates an unset [`CancelFlag`].
pub fn cancel_flag() -> CancelFlag {
    Arc::new(AtomicBool::new(false))
}

/// Flips its [`CancelFlag`] when dropped, so cancelling an async future stops the blocking engine thread behind it.
#[derive(Debug)]
pub struct CancelOnDrop(pub CancelFlag);

impl CancelOnDrop {
    pub fn new(flag: CancelFlag) -> Self {
        Self(flag)
    }
}

impl Drop for CancelOnDrop {
    fn drop(&mut self) {
        self.0.store(true, Ordering::Release);
    }
}

/// Tracks active synchronous [`Engine`] runs so app shutdown can signal and wait for all of them to exit.
#[derive(Clone, Debug, Default)]
pub struct ProcessRegistry {
    inner: Arc<ProcessRegistryInner>,
}

#[derive(Debug, Default)]
struct ProcessRegistryInner {
    next_id: AtomicU64,
    entries: Mutex<HashMap<u64, CancelFlag>>,
    /// Set, under `entries`' lock, once Chaya is closing: a run registered after that is cancelled before it starts.
    closing: AtomicBool,
    idle: Condvar,
}

fn lock_registry<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

struct ProcessGuard {
    registry: ProcessRegistry,
    id: u64,
}

impl Drop for ProcessGuard {
    fn drop(&mut self) {
        let mut entries = lock_registry(&self.registry.inner.entries);
        entries.remove(&self.id);
        if entries.is_empty() {
            self.registry.inner.idle.notify_all();
        }
    }
}

impl ProcessRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    fn register(&self, flag: CancelFlag) -> ProcessGuard {
        let id = self.inner.next_id.fetch_add(1, Ordering::Relaxed);
        let mut entries = lock_registry(&self.inner.entries);
        if self.inner.closing.load(Ordering::Acquire) {
            flag.store(true, Ordering::Release);
        }
        entries.insert(id, flag);
        drop(entries);
        ProcessGuard { registry: self.clone(), id }
    }

    /// Number of currently tracked active engine runs.
    pub fn active_count(&self) -> usize {
        lock_registry(&self.inner.entries).len()
    }

    /// Signals every active engine run to cancel.
    pub fn cancel_all(&self) {
        let entries = lock_registry(&self.inner.entries);
        for flag in entries.values() {
            flag.store(true, Ordering::Release);
        }
    }

    /// Signals every active engine run to cancel and waits up to `timeout` for them to exit and reap their children.
    /// For app shutdown: a run asked for afterwards (a lookup that was waiting its turn) is refused, not started.
    /// Returns `true` if all active runs exited before `timeout`.
    pub fn cancel_all_and_wait(&self, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        let mut entries = lock_registry(&self.inner.entries);
        self.inner.closing.store(true, Ordering::Release);
        loop {
            for flag in entries.values() {
                flag.store(true, Ordering::Release);
            }
            if entries.is_empty() {
                return true;
            }
            let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
                return false;
            };
            if remaining.is_zero() {
                return false;
            }
            let (guard, wait_res) =
                self.inner.idle.wait_timeout(entries, remaining).unwrap_or_else(PoisonError::into_inner);
            entries = guard;
            if wait_res.timed_out() && entries.is_empty() {
                return true;
            }
        }
    }
}

/// How long one lookup may take. yt-dlp gives up on a silent server after 20 s and tries twice more, and a
/// YouTube page with a challenge to solve takes several seconds on its own.
pub const LOOKUP_TIMEOUT: Duration = Duration::from_secs(120);
/// How long listing an account may take. gallery-dl goes at the site's pace, and a big account takes many minutes;
/// a pause stops it sooner (`ListRequest::stop` and `ListRequest::cancel`).
pub const LISTING_TIMEOUT: Duration = Duration::from_secs(4 * 60 * 60);
/// How long flat-listing a YouTube playlist or channel may take; closing the picker stops it sooner.
pub const PLAYLIST_LISTING_TIMEOUT: Duration = Duration::from_secs(10 * 60);

/// How long one place may take to search for files. Each request it makes gives up sooner; the slowest place seen took
/// 17 s.
pub const SEARCH_TIMEOUT: Duration = Duration::from_secs(60);

#[derive(Clone, Debug)]
pub struct Engine {
    pub python: PathBuf,
    pub script: PathBuf,
    /// QuickJS, for YouTube's challenges; `None` in a development engine without one.
    pub js_runtime: Option<PathBuf>,
    /// yt-dlp's cache (YouTube's player scripts, which are slow to fetch).
    pub cache_dir: PathBuf,
    pub timeout: Duration,
    /// Active engine runs started from this engine (or its clones), signalled on shutdown.
    pub registry: ProcessRegistry,
}

impl Engine {
    /// The engine `desktop/engine/prepare.py` put in `folder`. Its own Python on Windows; elsewhere, for
    /// development, `CHAYA_ENGINE_PYTHON` or `python3`.
    pub fn in_folder(folder: &Path, cache_dir: PathBuf) -> Engine {
        let bundled = folder.join("python").join("python.exe");
        let python = if bundled.is_file() {
            bundled
        } else {
            std::env::var_os("CHAYA_ENGINE_PYTHON").map(PathBuf::from).unwrap_or_else(|| "python3".into())
        };
        let qjs = folder.join("qjs.exe");
        Engine {
            python,
            script: folder.join("run.py"),
            js_runtime: qjs.is_file().then_some(qjs),
            cache_dir,
            timeout: LOOKUP_TIMEOUT,
            registry: ProcessRegistry::new(),
        }
    }

    /// Looks `url` up: its title, poster, and the formats it can be saved in, or why not.
    pub fn look_up(&self, url: &str) -> Result<Media, Failure> {
        self.look_up_with_cancel(url, &cancel_flag())
    }

    /// Looks `url` up, stopping promptly if `cancel` turns true.
    pub fn look_up_with_cancel(&self, url: &str, cancel: &CancelFlag) -> Result<Media, Failure> {
        self.extract(url, None, None, false, cancel)
    }

    /// As `look_up_with_cancel`; when yt-dlp has no reader for the link's site, the page itself is read for what it
    /// plays or shows (`chaya_engine.page_media`).
    pub fn look_up_page_with_cancel(&self, url: &str, cancel: &CancelFlag) -> Result<Media, Failure> {
        self.extract(url, None, None, true, cancel)
    }

    /// Looks `url` up with the person's sign-in for its site (`session::CookieFile`), only when they chose it.
    pub fn look_up_signed_in(&self, url: &str, cookies: &Path) -> Result<Media, Failure> {
        self.look_up_signed_in_with_cancel(url, cookies, &cancel_flag())
    }

    /// Looks `url` up with `cookies`, stopping promptly if `cancel` turns true.
    pub fn look_up_signed_in_with_cancel(
        &self,
        url: &str,
        cookies: &Path,
        cancel: &CancelFlag,
    ) -> Result<Media, Failure> {
        self.extract(url, None, Some(cookies), false, cancel)
    }

    /// Looks up a stream's own address, found on the page at `referer` (an HLS playlist, a DASH manifest), for its
    /// qualities; its server may answer only the page's player, so the page goes with the request, and with
    /// `cookies` (the browser's for the stream, `session::CookieFile`) when it has any.
    pub fn look_up_stream(&self, url: &str, referer: &str, cookies: Option<&Path>) -> Result<Media, Failure> {
        self.look_up_stream_with_cancel(url, referer, cookies, &cancel_flag())
    }

    /// Looks up a stream's own address, stopping promptly if `cancel` turns true.
    pub fn look_up_stream_with_cancel(
        &self,
        url: &str,
        referer: &str,
        cookies: Option<&Path>,
        cancel: &CancelFlag,
    ) -> Result<Media, Failure> {
        self.extract(url, Some(referer), cookies, false, cancel)
    }

    fn extract(
        &self,
        url: &str,
        referer: Option<&str>,
        cookies: Option<&Path>,
        page: bool,
        cancel: &CancelFlag,
    ) -> Result<Media, Failure> {
        let mut args: Vec<OsString> =
            vec!["extract".into(), url.into(), "--cache".into(), self.cache_dir.clone().into()];
        if let Some(cookies) = cookies {
            args.extend(["--cookies".into(), cookies.into()]);
        }
        if let Some(referer) = referer {
            args.extend(["--referer".into(), referer.into()]);
        }
        if page {
            args.push("--page".into());
        }
        // DASH formats with their pieces listed: the app fetches those itself (`download::stream`). And the site's
        // subtitles, which a video's download saves beside it (`subtitles`).
        args.extend(["--fragments".into(), "--subtitles".into()]);
        if let Some(qjs) = &self.js_runtime {
            args.extend(["--js-runtime".into(), qjs.clone().into()]);
        }
        media::parse(&self.run(&args, cancel)?)
    }

    /// Lists everything `request.account` has posted into `request.list`, for its ZIP (`profiles.list_profile`), with
    /// `cookies` (the person's sign-in, `session::CookieFile`) only when they chose it. Stops when `request.stop`
    /// appears or `request.cancel` turns true.
    pub fn list_profile(&self, request: &ListRequest, cookies: Option<&Path>) -> Result<Listed, DownloadError> {
        let account = &request.account;
        let mut args: Vec<OsString> = vec![
            "profile".into(),
            account.site().into(),
            account.username.clone().into(),
            "--cache".into(),
            self.cache_dir.clone().into(),
            "--out".into(),
            request.list.clone().into(),
            "--stop".into(),
            request.stop.clone().into(),
        ];
        if let Some(cookies) = cookies {
            args.extend(["--cookies".into(), cookies.into()]);
        }
        match self.run_for_outcome(&args, LISTING_TIMEOUT, &request.cancel) {
            Ok(line) => listing_summary(&line, account.platform, cookies.is_some()),
            Err(RunError::Cancelled) => Ok(Listed::Stopped),
            Err(RunError::Failed(_)) if request.cancel.load(Ordering::Acquire) => Ok(Listed::Stopped),
            Err(RunError::Failed(failure)) => Err(match failure.kind {
                FailureKind::Network => DownloadError::Network,
                _ => DownloadError::CouldNotList,
            }),
        }
    }

    /// Flat-lists a YouTube playlist or channel into `request.list` (`playlists.list_playlist`), always signed out
    /// (never passing cookies). Stops when `request.stop` appears or `request.cancel` turns true.
    pub fn list_playlist(&self, request: &PlaylistListRequest) -> Result<PlaylistListed, Failure> {
        let args: Vec<OsString> = vec![
            "playlist".into(),
            request.url.clone().into(),
            "--cache".into(),
            self.cache_dir.clone().into(),
            "--out".into(),
            request.list.clone().into(),
            "--stop".into(),
            request.stop.clone().into(),
        ];
        match self.run_for_outcome(&args, PLAYLIST_LISTING_TIMEOUT, &request.cancel) {
            Ok(line) => playlist::parse_summary(&line),
            Err(RunError::Cancelled) => Ok(PlaylistListed::Stopped),
            Err(RunError::Failed(_)) if request.cancel.load(Ordering::Acquire) => Ok(PlaylistListed::Stopped),
            Err(RunError::Failed(failure)) => Err(failure),
        }
    }

    /// Asks one place for what `query` says (`search.search`). Stopped as soon as `cancel` says so: the person has
    /// searched for something else, or closed the search.
    pub fn search_files(&self, place: Place, query: &Query, cancel: &CancelFlag) -> Result<Vec<FoundFile>, Problem> {
        let mut args: Vec<OsString> =
            vec!["search".into(), place.id().into(), "--cache".into(), self.cache_dir.clone().into()];
        if let Some(kind) = query.kind {
            args.extend(["--kind".into(), kind.id().into()]);
        }
        if query.newest {
            args.push("--newest".into());
        }
        if matches!(place, Place::Mine | Place::Known) {
            args.extend(sites_args(&query.sites));
        }
        // After "--", so words that start with a dash are still words.
        args.extend(["--".into(), query.words.clone().into()]);
        let line = self.run_for(&args, self.timeout.min(SEARCH_TIMEOUT), cancel).map_err(|f| match f.kind {
            FailureKind::Network => Problem::Network,
            _ => Problem::Unavailable,
        })?;
        files::parse(place, &line)
    }

    /// Reads the person's own sites for a while, forgetting any other, and says how much of each is known
    /// (`own_sites.status`). None when the engine has no answer.
    pub fn read_sites(&self, sites: &[String], cancel: &CancelFlag) -> Option<Vec<SiteStatus>> {
        let mut args: Vec<OsString> = vec!["sites".into(), "--cache".into(), self.cache_dir.clone().into()];
        args.extend(sites_args(sites));
        files::parse_sites(&self.run_for(&args, self.timeout.min(SEARCH_TIMEOUT), cancel).ok()?)
    }

    /// The engine's versions and whether its pieces fit together, without using the network.
    pub fn selftest(&self) -> Result<Value, Failure> {
        let mut args: Vec<OsString> = vec!["selftest".into()];
        if let Some(qjs) = &self.js_runtime {
            args.extend(["--js-runtime".into(), qjs.clone().into()]);
        }
        let line = self.run(&args, &cancel_flag())?;
        serde_json::from_str(&line).map_err(|e| Failure::new(FailureKind::Engine, format!("Unreadable selftest: {e}")))
    }

    /// Runs the engine with `args` and returns the last line it printed.
    fn run(&self, args: &[OsString], cancel: &CancelFlag) -> Result<String, Failure> {
        self.run_for(args, self.timeout, cancel)
    }

    fn run_for(&self, args: &[OsString], timeout: Duration, cancel: &CancelFlag) -> Result<String, Failure> {
        self.run_for_outcome(args, timeout, cancel).map_err(|err| match err {
            RunError::Cancelled => Failure::new(FailureKind::Network, "The lookup was cancelled."),
            RunError::Failed(failure) => failure,
        })
    }

    fn run_for_outcome(&self, args: &[OsString], timeout: Duration, cancel: &CancelFlag) -> Result<String, RunError> {
        if cancel.load(Ordering::Acquire) {
            return Err(RunError::Cancelled);
        }
        let _guard = self.registry.register(cancel.clone());
        if cancel.load(Ordering::Acquire) {
            return Err(RunError::Cancelled);
        }
        let mut command = program_blocking(&self.python);
        command
            .arg("-I")
            .arg(&self.script)
            .args(args)
            // Only the app's own pinned yt-dlp runs: no plugins from the person's yt-dlp folders, which would see
            // everything the engine is given, a sign-in included.
            .env("YTDLP_NO_PLUGINS", "1")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        let mut child = command.spawn().map_err(|e| {
            RunError::Failed(Failure::new(
                FailureKind::Engine,
                format!("Could not start {}: {e}", self.python.display()),
            ))
        })?;

        let stdout = read_in_background(child.stdout.take());
        let stderr = read_in_background(child.stderr.take());
        let outcome = wait_at_most(&mut child, timeout, cancel);
        let out = stdout.join().unwrap_or_default();
        let err = stderr.join().unwrap_or_default();

        let status = match outcome {
            WaitOutcome::Exited(status) => status,
            WaitOutcome::Cancelled => return Err(RunError::Cancelled),
            WaitOutcome::TimedOut => {
                return Err(RunError::Failed(Failure::new(
                    FailureKind::Network,
                    format!("The lookup took longer than {} s and was stopped.", timeout.as_secs()),
                )));
            }
        };
        if !status.success() {
            return Err(RunError::Failed(Failure::new(
                FailureKind::Engine,
                format!("The engine exited with {status}: {}", tail(&err)),
            )));
        }
        out.lines().rev().map(str::trim).find(|line| !line.is_empty()).map(str::to_string).ok_or_else(|| {
            RunError::Failed(Failure::new(FailureKind::Engine, format!("The engine printed nothing: {}", tail(&err))))
        })
    }
}

/// What the engine's listing summary says: {"count": n}, {"stopped": true}, or {"error": {"kind": ...}}, the kinds
/// explained as the phone's `ProfileLister` explains them.
fn listing_summary(line: &str, platform: Platform, signed_in: bool) -> Result<Listed, DownloadError> {
    let summary: Value = serde_json::from_str(line).map_err(|_| DownloadError::CouldNotList)?;
    if let Some(kind) = summary.get("error").and_then(|e| e.get("kind")).and_then(Value::as_str) {
        return Err(match kind {
            "needs_login" | "bot_check" if signed_in => DownloadError::SignInAgain(platform),
            "needs_login" | "bot_check" => DownloadError::SignInNeeded(platform),
            "private" => DownloadError::PrivateAccount,
            "unavailable" => DownloadError::NoSuchAccount,
            "rate_limited" => DownloadError::Http(429),
            "network" => DownloadError::Network,
            _ => DownloadError::CouldNotList,
        });
    }
    if summary.get("stopped").and_then(Value::as_bool) == Some(true) {
        return Ok(Listed::Stopped);
    }
    match summary.get("count") {
        Some(_) => Ok(Listed::Whole),
        None => Err(DownloadError::CouldNotList),
    }
}

/// Reads a pipe to its end on its own thread, so a chatty engine never blocks on a full pipe.
fn read_in_background(pipe: Option<impl Read + Send + 'static>) -> thread::JoinHandle<String> {
    thread::spawn(move || {
        let mut bytes = Vec::new();
        if let Some(mut pipe) = pipe {
            let _ = pipe.read_to_end(&mut bytes);
        }
        String::from_utf8_lossy(&bytes).into_owned()
    })
}

enum RunError {
    Cancelled,
    Failed(Failure),
}

enum WaitOutcome {
    Exited(std::process::ExitStatus),
    TimedOut,
    Cancelled,
}

/// Polls `child` every 25 ms until it exits, `cancel` turns true, or `timeout` elapses. Always calls `child.wait()`
/// after `child.kill()` before returning so the child is reaped and Windows closes file handles on `.files/` and
/// `CookieFile`.
///
/// Known limitation: `child.kill()` terminates `python.exe` directly and does not automatically terminate detached
/// grandchild `qjs.exe` processes on Windows.
fn wait_at_most(child: &mut Child, timeout: Duration, cancel: &CancelFlag) -> WaitOutcome {
    let deadline = Instant::now() + timeout;
    loop {
        if cancel.load(Ordering::Acquire) {
            let _ = child.kill();
            let _ = child.wait();
            return WaitOutcome::Cancelled;
        }
        match child.try_wait() {
            Ok(Some(status)) => return WaitOutcome::Exited(status),
            Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(25)),
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                return WaitOutcome::TimedOut;
            }
        }
    }
}

/// The end of what the engine wrote to stderr, where Python puts the reason for a crash.
fn tail(text: &str) -> String {
    let text = text.trim();
    let start = text.char_indices().rev().nth(399).map_or(0, |(i, _)| i);
    text[start..].to_string()
}

/// Answers kept for a while, so going back to a link does not look it up again. Twenty minutes, as on the
/// phone: the addresses inside an answer stop working not long after. Signed-in and unsigned answers stay apart
/// so an unsigned lookup never receives a signed-in answer, and a signed-in download never reuses an unsigned one.
#[derive(Debug, Default)]
pub struct AnswerCache {
    answers: Vec<(String, bool, Instant, Media)>,
}

pub const ANSWERS_KEPT_FOR: Duration = Duration::from_secs(20 * 60);

impl AnswerCache {
    pub fn get(&mut self, url: &str, signed_in: bool, now: Instant) -> Option<Media> {
        self.answers.retain(|(_, _, at, _)| now.saturating_duration_since(*at) < ANSWERS_KEPT_FOR);
        self.answers.iter().find(|(u, s, _, _)| u == url && *s == signed_in).map(|(_, _, _, media)| media.clone())
    }

    pub fn put(&mut self, url: &str, signed_in: bool, media: Media, now: Instant) {
        self.answers.retain(|(u, s, _, _)| u != url || *s != signed_in);
        self.answers.push((url.to_string(), signed_in, now, media));
        // A handful is plenty for going back and forth.
        if self.answers.len() > 20 {
            self.answers.remove(0);
        }
    }
}

/// The person's sites as the engine takes them; joined to the option, so one that starts with a dash is still a site.
fn sites_args(sites: &[String]) -> impl Iterator<Item = OsString> + '_ {
    sites.iter().map(|site| format!("--site={site}").into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    /// An engine whose run.py is `body`, in a fresh folder.
    fn fake_engine(body: &str, timeout: Duration) -> Option<(Engine, tempfile::TempDir)> {
        let python = crate::test_tools::python("the engine runner")?;
        let folder = tempfile::tempdir().unwrap();
        fs::write(folder.path().join("run.py"), body).unwrap();
        let engine = Engine {
            python,
            script: folder.path().join("run.py"),
            js_runtime: Some(folder.path().join("qjs.exe")),
            cache_dir: folder.path().join("cache"),
            timeout,
            registry: ProcessRegistry::new(),
        };
        Some((engine, folder))
    }

    #[test]
    fn the_last_line_the_engine_prints_is_its_answer_and_it_is_given_the_link_and_folders() {
        let Some((engine, _dir)) = fake_engine(
            r#"
import json, sys
print("a warning yt-dlp printed")
print(json.dumps({"media": {"title": " ".join(sys.argv[1:]), "formats": []}}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let media = engine.look_up("https://youtu.be/x").unwrap();
        let expected = format!(
            "extract https://youtu.be/x --cache {} --fragments --subtitles --js-runtime {}",
            engine.cache_dir.display(),
            engine.js_runtime.as_ref().unwrap().display()
        );
        assert_eq!(media.title, expected);
        let of_a_page = engine.look_up_page_with_cancel("https://youtu.be/x", &cancel_flag()).unwrap();
        assert_eq!(of_a_page.title, expected.replace("--fragments", "--page --fragments"));
    }

    #[test]
    fn a_file_search_names_its_place_and_kind_and_keeps_the_words_apart() {
        let Some((engine, _dir)) = fake_engine(
            r#"
import json, sys
print(json.dumps({"results": [{"name": "|".join(sys.argv[1:]), "url": "https://files.example/x"}]}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let cache = engine.cache_dir.display().to_string();
        let asked = |kind| {
            let query = Query { words: "-rf moon".into(), kind, ..Query::default() };
            engine.search_files(Place::Odcrawler, &query, &cancel_flag()).unwrap().remove(0).name
        };
        assert_eq!(asked(None), format!("search|odcrawler|--cache|{cache}|--|-rf moon"));
        assert_eq!(
            asked(Some(files::FileKind::Picture)),
            format!("search|odcrawler|--cache|{cache}|--kind|picture|--|-rf moon")
        );

        // The person's sites are told to nobody but the part of the engine that reads them
        let query = Query {
            words: "moon".into(),
            kind: None,
            newest: true,
            sites: vec!["https://a.example/".into(), "-x".into()],
        };
        let asked = |place| engine.search_files(place, &query, &cancel_flag()).unwrap().remove(0).name;
        assert_eq!(asked(Place::Archive), format!("search|archive|--cache|{cache}|--newest|--|moon"));
        assert_eq!(
            asked(Place::Mine),
            format!("search|mine|--cache|{cache}|--newest|--site=https://a.example/|--site=-x|--|moon")
        );
        assert_eq!(
            asked(Place::Known),
            format!("search|known|--cache|{cache}|--newest|--site=https://a.example/|--site=-x|--|moon")
        );
    }

    #[test]
    fn search_files_applies_place_rules_to_engine_answers() {
        let Some((engine, _dir)) = fake_engine(
            r#"
import json
print(json.dumps({"results": [
    {"name": "Ubuntu", "url": "magnet:?xt=urn:btih:aa11", "link": False},
    {"name": "Web", "url": "https://files.example/web.iso", "link": False},
]}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let query = Query { words: "ubuntu".into(), ..Query::default() };
        let names = |place| {
            engine.search_files(place, &query, &cancel_flag()).unwrap().into_iter().map(|f| f.name).collect::<Vec<_>>()
        };
        assert_eq!(names(Place::Torrents), ["Ubuntu"]);
        assert_eq!(names(Place::Mine), ["Ubuntu", "Web"]);
        assert_eq!(names(Place::Known), ["Ubuntu", "Web"]);
        assert_eq!(names(Place::Odcrawler), ["Web"]);
    }

    #[test]
    fn the_persons_sites_are_read_and_what_is_known_of_each_comes_back() {
        let Some((engine, _dir)) = fake_engine(
            r#"
import json, sys
sites = [a.removeprefix("--site=") for a in sys.argv[1:] if a.startswith("--site=")]
print(json.dumps({"sites": [{"address": s, "count": 2, "whole": True, "problem": None} for s in sites]}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let known = engine.read_sites(&["https://a.example/".into()], &cancel_flag()).unwrap();
        assert_eq!((known[0].address.as_str(), known[0].count), ("https://a.example/", 2));
        assert_eq!(engine.read_sites(&[], &cancel_flag()), Some(vec![]));
    }

    #[test]
    fn a_file_search_nobody_waits_for_is_stopped_and_a_broken_engine_is_no_answer() {
        let Some((slow, dir)) = fake_engine(
            r#"
import os, time
with open(os.path.join(os.path.dirname(__file__), "started"), "w") as f:
    f.write("1")
time.sleep(30)
with open(os.path.join(os.path.dirname(__file__), "finished"), "w") as f:
    f.write("1")
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let started_marker = dir.path().join("started");
        let finished_marker = dir.path().join("finished");
        let moon = Query { words: "moon".into(), ..Query::default() };
        let cancel = cancel_flag();
        let stop = CancelOnDrop::new(cancel.clone());
        let marker = started_marker.clone();
        let stopping = thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(10);
            while !marker.is_file() {
                assert!(Instant::now() < deadline, "slow file search never started");
                thread::sleep(Duration::from_millis(10));
            }
            drop(stop);
        });
        assert!(slow.search_files(Place::Archive, &moon, &cancel).is_err());
        stopping.join().unwrap();
        assert!(started_marker.is_file(), "child process must have started before cancellation");
        assert!(!finished_marker.exists(), "stopped, not waited for");
        assert_eq!(slow.registry.active_count(), 0, "registry entry must be cleaned up");

        let Some((broken, _dir)) = fake_engine("raise SystemExit(3)", LOOKUP_TIMEOUT) else {
            return;
        };
        assert_eq!(broken.search_files(Place::Archive, &moon, &cancel_flag()), Err(Problem::Unavailable));
    }

    #[test]
    fn an_account_is_listed_with_its_folders_and_a_sign_in_only_when_chosen() {
        use crate::download::archive::Account;
        let Some((engine, dir)) = fake_engine(
            r#"
import json, sys
args = sys.argv[1:]
out = args[args.index("--out") + 1]
with open(out, "w") as f:
    f.write(json.dumps({"args": args}))
print(json.dumps({"count": 1}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let request = ListRequest {
            account: Account { platform: Platform::X, username: "someone".into(), sign_in: true },
            list: dir.path().join("list.jsonl"),
            stop: dir.path().join("stop"),
            cancel: cancel_flag(),
        };
        let cookies = dir.path().join("cookies.txt");
        assert_eq!(engine.list_profile(&request, Some(&cookies)), Ok(Listed::Whole));
        let written: Value = serde_json::from_str(&fs::read_to_string(&request.list).unwrap()).unwrap();
        let expected: Vec<String> = vec![
            "profile".into(),
            "twitter".into(),
            "someone".into(),
            "--cache".into(),
            engine.cache_dir.display().to_string(),
            "--out".into(),
            request.list.display().to_string(),
            "--stop".into(),
            request.stop.display().to_string(),
            "--cookies".into(),
            cookies.display().to_string(),
        ];
        assert_eq!(written["args"], serde_json::json!(expected));
    }

    #[test]
    fn a_listings_summary_is_explained_as_on_the_phone() {
        let ig = Platform::Instagram;
        assert_eq!(listing_summary(r#"{"count": 12}"#, ig, false), Ok(Listed::Whole));
        assert_eq!(listing_summary(r#"{"stopped": true, "count": 3}"#, ig, false), Ok(Listed::Stopped));
        let error = |kind: &str| format!(r#"{{"error": {{"kind": "{kind}", "detail": "x"}}}}"#);
        assert_eq!(listing_summary(&error("needs_login"), ig, false), Err(DownloadError::SignInNeeded(ig)));
        assert_eq!(listing_summary(&error("needs_login"), ig, true), Err(DownloadError::SignInAgain(ig)));
        assert_eq!(listing_summary(&error("private"), ig, true), Err(DownloadError::PrivateAccount));
        assert_eq!(listing_summary(&error("unavailable"), ig, true), Err(DownloadError::NoSuchAccount));
        assert_eq!(listing_summary(&error("rate_limited"), ig, false), Err(DownloadError::Http(429)));
        assert_eq!(listing_summary(&error("rate_limited"), ig, true), Err(DownloadError::Http(429)));
        assert_eq!(listing_summary(&error("network"), ig, false), Err(DownloadError::Network));
        assert_eq!(listing_summary(&error("something"), ig, false), Err(DownloadError::CouldNotList));
        assert_eq!(listing_summary("not json", ig, false), Err(DownloadError::CouldNotList));
    }

    #[test]
    fn a_rate_limited_profile_listing_is_reported_as_http_429() {
        use crate::download::archive::Account;
        let Some((engine, dir)) = fake_engine(
            r#"print('{"error": {"kind": "rate_limited", "detail": "HTTP 429: Too Many Requests"}}')"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let visitor = ListRequest {
            account: Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false },
            list: dir.path().join("visitor.jsonl"),
            stop: dir.path().join("visitor.stop"),
            cancel: cancel_flag(),
        };
        assert_eq!(engine.list_profile(&visitor, None), Err(DownloadError::Http(429)));

        let signed_in = ListRequest {
            account: Account { platform: Platform::X, username: "someone".into(), sign_in: true },
            list: dir.path().join("signed_in.jsonl"),
            stop: dir.path().join("signed_in.stop"),
            cancel: cancel_flag(),
        };
        let cookies = dir.path().join("cookies.txt");
        assert_eq!(engine.list_profile(&signed_in, Some(&cookies)), Err(DownloadError::Http(429)));
    }

    #[test]
    fn the_engine_never_loads_yt_dlp_plugins() {
        let Some((engine, _dir)) = fake_engine(
            r#"
import json, os
print(json.dumps({"media": {"title": os.environ.get("YTDLP_NO_PLUGINS", "plugins on"), "formats": []}}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        assert_eq!(engine.look_up_signed_in("https://www.instagram.com/p/x/", Path::new("c.txt")).unwrap().title, "1");
    }

    #[test]
    fn a_stream_found_on_a_page_is_looked_up_with_the_page_as_referrer() {
        let Some((engine, _dir)) = fake_engine(
            r#"
import json, sys
print(json.dumps({"media": {"title": " ".join(sys.argv[1:]), "formats": []}}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let media = engine.look_up_stream("https://cdn.example/v/out.mpd", "https://example.com/watch", None).unwrap();
        assert!(
            media.title.starts_with("extract https://cdn.example/v/out.mpd --cache ")
                && media.title.contains(" --referer https://example.com/watch --fragments"),
            "{}",
            media.title
        );
        assert!(!media.title.contains("--cookies"), "no sign-in unless the browser has one for the stream");

        let cookies = Path::new("sign-in.txt");
        let media = engine.look_up_stream("https://cdn.example/v/out.mpd", "https://example.com/watch", Some(cookies));
        assert!(media.unwrap().title.contains(" --cookies sign-in.txt --referer "));
    }

    #[test]
    fn the_links_own_failure_keeps_its_kind() {
        let Some((engine, _dir)) =
            fake_engine(r#"print('{"error": {"kind": "private", "detail": "Private video"}}')"#, LOOKUP_TIMEOUT)
        else {
            return;
        };
        assert_eq!(engine.look_up("https://youtu.be/x").unwrap_err().kind, FailureKind::Private);
    }

    #[test]
    fn a_crash_is_the_engines_failure_with_pythons_reason() {
        let Some((engine, _dir)) = fake_engine("raise SystemExit('No module named yt_dlp')", LOOKUP_TIMEOUT) else {
            return;
        };
        let failure = engine.look_up("https://youtu.be/x").unwrap_err();
        assert_eq!(failure.kind, FailureKind::Engine);
        assert!(failure.detail.unwrap().contains("No module named yt_dlp"));
    }

    #[test]
    fn an_engine_that_prints_nothing_or_nonsense_has_failed() {
        let Some((silent, _a)) = fake_engine("pass", LOOKUP_TIMEOUT) else { return };
        assert_eq!(silent.look_up("https://youtu.be/x").unwrap_err().kind, FailureKind::Engine);
        let Some((nonsense, _b)) = fake_engine("print('Traceback?')", LOOKUP_TIMEOUT) else { return };
        assert_eq!(nonsense.look_up("https://youtu.be/x").unwrap_err().kind, FailureKind::Engine);
    }

    #[test]
    fn a_lookup_that_runs_too_long_is_stopped() {
        let Some((engine, dir)) = fake_engine(
            r#"
import os, time
time.sleep(30)
with open(os.path.join(os.path.dirname(__file__), "finished"), "w") as f:
    f.write("1")
"#,
            Duration::from_millis(500),
        ) else {
            return;
        };
        let finished_marker = dir.path().join("finished");
        let failure = engine.look_up("https://youtu.be/x").unwrap_err();
        assert_eq!(failure.kind, FailureKind::Network);
        assert!(
            failure.detail.as_deref().is_some_and(|d| d.contains("took longer than")),
            "expected timeout failure detail, got {:?}",
            failure.detail
        );
        assert!(!finished_marker.exists(), "timed-out child must be terminated before finishing its sleep");
        assert_eq!(engine.registry.active_count(), 0, "registry entry must be cleaned up");
    }

    #[test]
    fn a_missing_python_is_the_engines_failure() {
        let engine = Engine {
            python: "/nowhere/python.exe".into(),
            script: "run.py".into(),
            js_runtime: None,
            cache_dir: "cache".into(),
            timeout: LOOKUP_TIMEOUT,
            registry: ProcessRegistry::new(),
        };
        assert_eq!(engine.look_up("https://youtu.be/x").unwrap_err().kind, FailureKind::Engine);
    }

    #[test]
    fn a_folder_without_its_own_python_or_quickjs_uses_the_computers_python() {
        let folder = tempfile::tempdir().unwrap();
        let engine = Engine::in_folder(folder.path(), "cache".into());
        assert_eq!(engine.script, folder.path().join("run.py"));
        assert_eq!(engine.js_runtime, None);
        assert!(!engine.python.starts_with(folder.path()));

        fs::create_dir(folder.path().join("python")).unwrap();
        fs::write(folder.path().join("python").join("python.exe"), "").unwrap();
        fs::write(folder.path().join("qjs.exe"), "").unwrap();
        let bundled = Engine::in_folder(folder.path(), "cache".into());
        assert_eq!(bundled.python, folder.path().join("python").join("python.exe"));
        assert_eq!(bundled.js_runtime, Some(folder.path().join("qjs.exe")));
    }

    #[test]
    fn answers_are_kept_for_twenty_minutes() {
        let mut cache = AnswerCache::default();
        let start = Instant::now();
        cache.put("https://youtu.be/a", false, Media { title: "A".into(), ..Media::default() }, start);
        assert_eq!(cache.get("https://youtu.be/a", false, start + Duration::from_secs(19 * 60)).unwrap().title, "A");
        assert!(cache.get("https://youtu.be/b", false, start).is_none());
        assert!(cache.get("https://youtu.be/a", false, start + ANSWERS_KEPT_FOR).is_none());
    }

    #[test]
    fn answer_cache_keeps_signed_in_and_unsigned_answers_apart() {
        let mut cache = AnswerCache::default();
        let start = Instant::now();
        let url = "https://youtu.be/member";

        cache.put(url, true, Media { title: "Signed in".into(), ..Media::default() }, start);
        assert!(cache.get(url, false, start).is_none(), "unsigned lookup must never receive a signed-in answer");
        assert_eq!(cache.get(url, true, start).unwrap().title, "Signed in");

        cache.put(url, false, Media { title: "Unsigned".into(), ..Media::default() }, start);
        assert_eq!(cache.get(url, false, start).unwrap().title, "Unsigned");
        assert_eq!(
            cache.get(url, true, start).unwrap().title,
            "Signed in",
            "unsigned put must not overwrite the signed-in entry"
        );

        let expired = start + ANSWERS_KEPT_FOR;
        assert!(cache.get(url, true, expired).is_none());
        assert!(cache.get(url, false, expired).is_none());

        // Unsigned-only entry must never satisfy a signed-in read
        cache.put(url, false, Media { title: "Unsigned only".into(), ..Media::default() }, expired);
        assert!(cache.get(url, true, expired).is_none(), "signed-in read must never reuse an unsigned answer");
    }

    #[test]
    fn answer_cache_evicts_oldest_entry_past_twenty_kept() {
        let mut cache = AnswerCache::default();
        let start = Instant::now();
        let first = "https://youtu.be/first";
        cache.put(first, true, Media { title: "First signed in".into(), ..Media::default() }, start);
        for i in 0..20 {
            let url = format!("https://youtu.be/other{i}");
            cache.put(&url, false, Media { title: format!("Other {i}"), ..Media::default() }, start);
        }
        assert!(cache.get(first, true, start).is_none(), "21st entry must evict the oldest signed-in entry");
        assert_eq!(cache.get("https://youtu.be/other19", false, start).unwrap().title, "Other 19");
    }

    #[test]
    fn only_the_end_of_a_long_crash_is_kept() {
        let long = "x".repeat(1000) + "the reason";
        let kept = tail(&long);
        assert_eq!(kept.chars().count(), 400);
        assert!(kept.ends_with("the reason"));
        assert_eq!(tail("  short  "), "short");
    }

    #[test]
    fn setting_cancel_flag_stops_a_sleeping_engine_long_before_its_timeout_and_reaps_it() {
        let Some((engine, dir)) = fake_engine(
            r#"
import os, sys, time
pid_file = sys.argv[2]
with open(pid_file, "w") as f:
    f.write(str(os.getpid()))
time.sleep(30)
"#,
            Duration::from_secs(20),
        ) else {
            return;
        };
        let pid_file = dir.path().join("child.pid");
        let flag = cancel_flag();
        let trigger = flag.clone();
        let pid_path = pid_file.clone();
        let stopper = thread::spawn(move || {
            for _ in 0..200 {
                if pid_path.is_file() {
                    break;
                }
                thread::sleep(Duration::from_millis(10));
            }
            trigger.store(true, Ordering::Release);
        });

        let result = engine.look_up_with_cancel(&pid_file.display().to_string(), &flag);
        stopper.join().unwrap();

        let failure = result.expect_err("cancelled lookup must return Err");
        assert_eq!(
            failure.detail.as_deref(),
            Some("The lookup was cancelled."),
            "cancel must stop the engine with cancellation rather than timing out"
        );
        assert_eq!(engine.registry.active_count(), 0, "registry entry must be cleaned up");
    }

    #[test]
    fn list_profile_returns_stopped_when_cancel_flag_is_set() {
        use crate::download::archive::Account;
        let Some((engine, dir)) = fake_engine(
            r#"
import sys, time
args = sys.argv[1:]
out = args[args.index("--out") + 1]
with open(out + ".started", "w") as f:
    f.write("1")
time.sleep(30)
with open(out + ".finished", "w") as f:
    f.write("1")
"#,
            Duration::from_secs(20),
        ) else {
            return;
        };
        let list_path = dir.path().join("list.jsonl");
        let started_marker = dir.path().join("list.jsonl.started");
        let finished_marker = dir.path().join("list.jsonl.finished");
        let flag = cancel_flag();
        let trigger = flag.clone();
        let stopper = thread::spawn(move || {
            for _ in 0..200 {
                if started_marker.is_file() {
                    break;
                }
                thread::sleep(Duration::from_millis(10));
            }
            trigger.store(true, Ordering::Release);
        });

        let request = ListRequest {
            account: Account { platform: Platform::Instagram, username: "someone".into(), sign_in: false },
            list: list_path,
            stop: dir.path().join("stop"),
            cancel: flag,
        };
        let result = engine.list_profile(&request, None);
        stopper.join().unwrap();

        assert_eq!(result, Ok(Listed::Stopped));
        assert!(!finished_marker.exists(), "cancelled child must be terminated before finishing its sleep");
        assert_eq!(engine.registry.active_count(), 0, "registry entry must be cleaned up");
    }

    #[test]
    fn a_run_asked_for_after_shutdown_never_starts_python() {
        // A lookup waiting its turn is not registered yet, so closing Chaya must refuse it, not only stop what runs.
        let Some((engine, dir)) = fake_engine(
            r#"
import json, sys
with open(sys.argv[2], "w") as f:
    f.write("spawned")
print(json.dumps({"media": {"title": "OK", "formats": []}}))
"#,
            Duration::from_secs(10),
        ) else {
            return;
        };
        let marker = dir.path().join("spawned");
        assert!(engine.registry.cancel_all_and_wait(Duration::from_millis(500)));

        assert!(engine.clone().look_up(&marker.display().to_string()).is_err());
        assert!(!marker.exists(), "nothing may start once Chaya is closing");
    }

    #[test]
    fn registry_cancel_all_terminates_all_active_fake_engine_processes() {
        let Some((engine, dir)) = fake_engine(
            r#"
import sys, time
marker = sys.argv[2]
with open(marker, "w") as f:
    f.write("1")
time.sleep(30)
"#,
            Duration::from_secs(20),
        ) else {
            return;
        };
        let m1 = dir.path().join("m1");
        let m2 = dir.path().join("m2");
        let e1 = engine.clone();
        let e2 = engine.clone();
        let p1 = m1.display().to_string();
        let p2 = m2.display().to_string();
        let h1 = thread::spawn(move || e1.look_up(&p1));
        let h2 = thread::spawn(move || e2.look_up(&p2));

        for _ in 0..200 {
            if m1.is_file() && m2.is_file() && engine.registry.active_count() == 2 {
                break;
            }
            thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(engine.registry.active_count(), 2);

        assert!(engine.registry.cancel_all_and_wait(Duration::from_secs(5)), "both runs must stop when told to");

        assert!(h1.join().unwrap().is_err());
        assert!(h2.join().unwrap().is_err());
        assert_eq!(engine.registry.active_count(), 0);
    }

    #[test]
    fn a_playlist_is_listed_signed_out_with_out_and_stop_paths_and_returns_summary() {
        let Some((engine, dir)) = fake_engine(
            r#"
import json, sys
args = sys.argv[1:]
out = args[args.index("--out") + 1]
with open(out, "w") as f:
    f.write(json.dumps({"id": "abc12345678", "title": "First", "url": "https://www.youtube.com/watch?v=abc12345678", "args": args}) + "\n")
print(json.dumps({"count": 1, "skipped": 2, "title": "My Playlist"}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let request = PlaylistListRequest {
            url: "https://www.youtube.com/playlist?list=PLtest123".into(),
            list: dir.path().join("playlist.jsonl"),
            stop: dir.path().join("stop"),
            cancel: cancel_flag(),
        };
        let listed = engine.list_playlist(&request).unwrap();
        assert_eq!(listed, PlaylistListed::Whole { count: 1, skipped: 2, title: Some("My Playlist".into()) });
        let written: Value = serde_json::from_str(fs::read_to_string(&request.list).unwrap().trim()).unwrap();
        let expected: Vec<String> = vec![
            "playlist".into(),
            request.url.clone(),
            "--cache".into(),
            engine.cache_dir.display().to_string(),
            "--out".into(),
            request.list.display().to_string(),
            "--stop".into(),
            request.stop.display().to_string(),
        ];
        assert_eq!(written["args"], serde_json::json!(expected));
        assert!(
            !written["args"].as_array().unwrap().iter().any(|a| a.as_str() == Some("--cookies")),
            "playlist listing must run signed out"
        );
    }

    #[test]
    fn a_playlist_listing_can_be_stopped_and_errors_are_reported() {
        let Some((engine, dir)) = fake_engine(
            r#"
import json, sys
args = sys.argv[1:]
if "error-case" in args[1]:
    print(json.dumps({"error": {"kind": "private", "detail": "private playlist"}}))
elif "stopped-case" in args[1]:
    print(json.dumps({"stopped": True, "count": 4, "skipped": 1, "title": "Partial"}))
"#,
            LOOKUP_TIMEOUT,
        ) else {
            return;
        };
        let err = engine
            .list_playlist(&PlaylistListRequest {
                url: "https://www.youtube.com/playlist?list=error-case".into(),
                list: dir.path().join("err.jsonl"),
                stop: dir.path().join("err.stop"),
                cancel: cancel_flag(),
            })
            .unwrap_err();
        assert_eq!(err.kind, FailureKind::Private);

        let stopped = engine
            .list_playlist(&PlaylistListRequest {
                url: "https://www.youtube.com/playlist?list=stopped-case".into(),
                list: dir.path().join("stop.jsonl"),
                stop: dir.path().join("stop.stop"),
                cancel: cancel_flag(),
            })
            .unwrap();
        assert_eq!(stopped, PlaylistListed::Stopped);
    }
}

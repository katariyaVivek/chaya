//! The built-in browser: tabs, each a page in a webview of its own inside the window, where the window's own content
//! (`ui/main.js`) leaves room for it and says so. One tab is shown at a time (or none, while the window shows its
//! own home); the window draws the bar and the tabs around it and asks here to go back, forward, reload, switch or
//! close. Up to ten tabs, as on the phone at first; a tab's webview is made the first time it is shown, so the tabs
//! kept from the last run (`tabs.json`: each one's address and title) cost nothing until then.
//!
//! A page gets nothing of the app. Its webview is not the window's: the app's commands are granted to the
//! window's own content only (`capabilities/default.json`), and a page from the web is never local. A page can
//! go only to the web (`browse::may_open`); a window it tries to open is held back and the window asked. A
//! download it starts of a video, a sound, a picture or a stream goes to Chaya's list (without the page's
//! cookies); any other file is saved as any browser saves it.
//!
//! What a page's players load is found by `detector.js`, run in every document of the page. The app reads it
//! (`page_media`) without the page ever being handed a way in: the script keeps its list under a random name the
//! page's own scripts do not know, and the app evaluates a call to it.
//!
//! Ads are blocked as on the phone (`ads`): the page's requests on Windows, its ad pop-ups, and the ad boxes in
//! its top document.

use std::collections::hash_map::RandomState;
use std::collections::{BTreeMap, HashSet};
use std::hash::{BuildHasher, Hasher};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use chaya_core::adblock::{kind, AdBlocker, Shield, Verdict};
use chaya_core::browse;
use chaya_core::download::http::Source;
use chaya_core::download::join::Joiner;
use chaya_core::download::live::{self, ClipWindow};
use chaya_core::download::manager::{Kind as DownloadKind, NewDownload, Task};
use chaya_core::download::names;
use chaya_core::download::plan::plan;
use chaya_core::found::{self, Found, FoundKind, Report};
use chaya_core::links::{self, Platform};
use chaya_core::lookup::Lookup;
use chaya_core::media::{Failure, FailureKind, Format, Media};
use chaya_core::session::{self, CookieFile, SessionCookie};
use chaya_core::video::Videos;
use serde::{Deserialize, Serialize};
use tauri::webview::{DownloadEvent, NewWindowResponse, PageLoadEvent, WebviewBuilder};
use tauri::{AppHandle, Emitter, LogicalPosition, LogicalSize, Manager, Rect, Url, Webview, WebviewUrl};
use tokio::sync::watch;

use crate::ads::{self, Ads};
use crate::{Downloads, Lookups};

/// Most tabs open at once.
pub const MAX_TABS: usize = 10;

/// Where the page goes in the window, in the window's own (logical) pixels.
#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub struct Bounds {
    x: f64,
    y: f64,
    width: f64,
    height: f64,
}

/// What the window hears about the page, as `page` events.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum PageEvent {
    /// The page started loading `url`.
    Loading {
        url: String,
    },
    /// The page at `url` finished loading.
    Loaded {
        url: String,
    },
    Title {
        title: String,
    },
    /// The page tried to open `url` in a new window.
    Popup {
        url: String,
    },
    /// Chaya's guard stopped the page going to `url`, or opening a window (`popup`) there, and offers it.
    Blocked {
        url: String,
        popup: bool,
    },
    /// A download the page started is saved in Chaya's list as `name`.
    Saving {
        name: String,
    },
}

/// A page event, and the tab it is about.
#[derive(Clone, Serialize)]
struct TabEvent {
    tab: u64,
    #[serde(flatten)]
    event: PageEvent,
}

/// A live HLS stream detected on the active tab from playlists the page itself loaded.
#[derive(Clone, Debug, PartialEq)]
struct LiveStream {
    url: String,
    title: String,
    referer: String,
    available_secs: f64,
    segment_count: usize,
    media_sequence: u64,
}

/// One tab: what the app knows about its page.
struct Tab {
    id: u64,
    url: String,
    /// Its title, for the tab and for naming what it downloads.
    title: String,
    loading: bool,
    /// The name its detector keeps its list under, and what was found on it when the window last asked.
    key: String,
    found: Vec<Found>,
    live: Vec<LiveStream>,
    /// Its own page and count of what was blocked; the rules and the person's choices are the browser's.
    blocker: Arc<AdBlocker>,
    /// Whether its webview exists: a tab kept from the last run has none until it is shown.
    opened: bool,
}

impl Tab {
    fn new(id: u64, url: String, title: String, blocker: &AdBlocker) -> Tab {
        Tab {
            id,
            url,
            title,
            loading: false,
            key: format!("__chaya_{}", random_word()),
            found: Vec::new(),
            live: Vec::new(),
            blocker: Arc::new(blocker.for_another_page()),
            opened: false,
        }
    }
}

/// The browser's tabs, the one shown, and where its page goes in the window.
#[derive(Default)]
pub struct Tabs(Mutex<TabsInner>);

#[derive(Default)]
struct TabsInner {
    tabs: Vec<Tab>,
    /// The tab shown; None while the window shows its own home.
    active: Option<u64>,
    next: u64,
    bounds: Option<Bounds>,
    /// Where the tabs are kept for the next run.
    store: Option<PathBuf>,
    fullscreen: Option<Fullscreen>,
}

/// A page showing something fullscreen (a video's own fullscreen button): the window is fullscreen, and that tab's
/// page covers all of it, until the page leaves fullscreen (Esc, or its own button) or another tab or the home is
/// shown.
struct Fullscreen {
    tab: u64,
    /// Whether the window was fullscreen already, so leaving gives it back as it was.
    window_was: bool,
}

/// A tab as it is kept for the next run: where it was, and what it was called.
#[derive(Serialize, Deserialize)]
struct Kept {
    url: String,
    title: String,
}

impl Tabs {
    /// The tabs kept at `store` from the last run, none of them shown yet.
    pub fn open(store: PathBuf, blocker: &AdBlocker) -> Tabs {
        let kept: Vec<Kept> =
            std::fs::read(&store).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok()).unwrap_or_default();
        let tabs: Vec<Tab> = kept
            .into_iter()
            .filter(|k| Url::parse(&k.url).is_ok_and(|u| browse::may_open(&u) && u.scheme() != "about"))
            .take(MAX_TABS)
            .enumerate()
            .map(|(i, k)| Tab::new(i as u64 + 1, k.url, k.title, blocker))
            .collect();
        let next = tabs.len() as u64 + 1;
        Tabs(Mutex::new(TabsInner { tabs, active: None, next, bounds: None, store: Some(store), fullscreen: None }))
    }
}

/// A tab as the window shows it.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct TabView {
    id: u64,
    title: String,
    url: String,
    loading: bool,
}

/// Every tab, in order, and the one shown.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct TabsView {
    tabs: Vec<TabView>,
    active: Option<u64>,
}

/// Host seam decoupling browser tab, fullscreen, navigation, and media handoffs from `tauri::AppHandle` and
/// `tauri::Webview` so lifecycle tests run without a live window.
trait BrowserHost: Sync {
    fn tabs(&self) -> MutexGuard<'_, TabsInner>;
    fn ad_blocker(&self) -> Arc<AdBlocker>;
    fn emit_tabs(&self, view: TabsView);
    fn emit_page(&self, tab: u64, event: PageEvent);
    fn has_page(&self, id: u64) -> bool;
    fn page_url(&self, id: u64) -> Option<String>;
    fn navigate_page(&self, id: u64, url: Url) -> Result<(), String>;
    fn show_page(&self, id: u64);
    fn hide_page(&self, id: u64);
    fn close_page(&self, id: u64);
    fn place_page(&self, id: u64, bounds: Bounds);
    fn eval_page(&self, id: u64, script: &str) -> Result<(), String>;
    fn reload_page(&self, id: u64) -> Result<(), String>;
    fn make_page(&self, id: u64, url: &str, bounds: Option<Bounds>) -> Result<(), String>;
    async fn ask_page(&self, id: u64, call: String) -> Option<String>;
    fn window_bounds(&self) -> Option<Bounds>;
    #[cfg_attr(not(windows), allow(dead_code))]
    fn window_is_fullscreen(&self) -> Option<bool>;
    fn set_window_fullscreen(&self, fullscreen: bool);
    fn downloads_folder(&self) -> PathBuf;
    fn downloads_joins(&self) -> bool;
    fn joiner(&self) -> Option<Joiner>;
    fn can_join(&self, format: &Format) -> bool;
    fn session_headers(&self, url: &str) -> Vec<(String, String)>;
    fn add_download(&self, new: NewDownload) -> Task;
    fn add_download_with_setup(&self, new: NewDownload, setup: impl FnOnce(u64)) -> Task;
    fn add_own_download(&self, path: &Path, title: String, kind: DownloadKind) -> Task;
    fn videos(&self) -> &Videos;
}

impl BrowserHost for AppHandle {
    fn tabs(&self) -> MutexGuard<'_, TabsInner> {
        tabs(self)
    }

    fn ad_blocker(&self) -> Arc<AdBlocker> {
        self.state::<Ads>().blocker.clone()
    }

    fn emit_tabs(&self, view: TabsView) {
        let _ = self.emit("tabs", view);
    }

    fn emit_page(&self, tab: u64, event: PageEvent) {
        let _ = self.emit("page", TabEvent { tab, event });
    }

    fn has_page(&self, id: u64) -> bool {
        self.get_webview(&label(id)).is_some()
    }

    fn page_url(&self, id: u64) -> Option<String> {
        self.get_webview(&label(id)).and_then(|p| p.url().ok()).map(|u| u.to_string())
    }

    fn navigate_page(&self, id: u64, url: Url) -> Result<(), String> {
        self.get_webview(&label(id))
            .ok_or_else(|| "The page couldn't be opened.".to_string())?
            .navigate(url)
            .map_err(|_| "The page couldn't be opened.".to_string())
    }

    fn show_page(&self, id: u64) {
        if let Some(page) = self.get_webview(&label(id)) {
            let _ = page.show();
        }
    }

    fn hide_page(&self, id: u64) {
        if let Some(page) = self.get_webview(&label(id)) {
            let _ = page.hide();
        }
    }

    fn close_page(&self, id: u64) {
        if let Some(page) = self.get_webview(&label(id)) {
            let _ = page.close();
        }
    }

    fn place_page(&self, id: u64, bounds: Bounds) {
        if let Some(page) = self.get_webview(&label(id)) {
            place(&page, bounds);
        }
    }

    fn eval_page(&self, id: u64, script: &str) -> Result<(), String> {
        self.get_webview(&label(id))
            .ok_or_else(|| "The page didn't respond.".to_string())?
            .eval(script)
            .map_err(|_| "The page didn't respond.".to_string())
    }

    fn reload_page(&self, id: u64) -> Result<(), String> {
        self.get_webview(&label(id))
            .ok_or_else(|| "The page didn't respond.".to_string())?
            .reload()
            .map_err(|_| "The page didn't respond.".to_string())
    }

    fn make_page(&self, id: u64, url: &str, bounds: Option<Bounds>) -> Result<(), String> {
        make_page(self, id, url, bounds)
    }

    async fn ask_page(&self, id: u64, call: String) -> Option<String> {
        let page = self.get_webview(&label(id))?;
        ask(&page, call).await
    }

    fn window_bounds(&self) -> Option<Bounds> {
        window_bounds(self)
    }

    fn window_is_fullscreen(&self) -> Option<bool> {
        let window = self.get_window("main")?;
        Some(window.is_fullscreen().unwrap_or(false))
    }

    fn set_window_fullscreen(&self, fullscreen: bool) {
        if let Some(window) = self.get_window("main") {
            let _ = window.set_fullscreen(fullscreen);
        }
    }

    fn downloads_folder(&self) -> PathBuf {
        self.state::<Downloads>().folder.clone()
    }

    fn downloads_joins(&self) -> bool {
        self.state::<Downloads>().joins
    }

    fn joiner(&self) -> Option<Joiner> {
        self.state::<crate::clips::Ffmpeg>().0.clone().map(|ffmpeg| Joiner { ffmpeg })
    }

    fn can_join(&self, format: &Format) -> bool {
        self.state::<Downloads>().can_join(format)
    }

    fn session_headers(&self, url: &str) -> Vec<(String, String)> {
        session_headers(self, url)
    }

    fn add_download(&self, new: NewDownload) -> Task {
        self.state::<Downloads>().manager.add(new)
    }

    fn add_download_with_setup(&self, new: NewDownload, setup: impl FnOnce(u64)) -> Task {
        self.state::<Downloads>().manager.add_with_setup(new, setup)
    }

    fn add_own_download(&self, path: &Path, title: String, kind: DownloadKind) -> Task {
        let (task, _) = self.state::<Downloads>().manager.add_own(path, title, kind);
        task
    }

    fn videos(&self) -> &Videos {
        self.state::<Videos>().inner()
    }
}

/// Async stream lookup seam decoupling `look_up_found` and `download_found` from cookie-file writing and the bundled
/// engine so media handoff tests run without yt-dlp or a live cookie store.
trait StreamLookup {
    async fn stream_sign_in(&self, url: &str) -> Option<CookieFile>;
    async fn stream_media(&self, url: String, referer: String, cookies: Option<CookieFile>) -> Result<Media, Failure>;
}

impl StreamLookup for AppHandle {
    async fn stream_sign_in(&self, url: &str) -> Option<CookieFile> {
        stream_sign_in(self, url).await
    }

    async fn stream_media(&self, url: String, referer: String, cookies: Option<CookieFile>) -> Result<Media, Failure> {
        self.state::<Lookups>().stream_media(url, referer, cookies).await
    }
}

fn tabs(app: &AppHandle) -> MutexGuard<'_, TabsInner> {
    crate::lock(&app.state::<Tabs>().inner().0)
}

/// A tab's webview's label.
fn label(id: u64) -> String {
    format!("page-{id}")
}

/// The tab whose webview is `page`.
fn tab_of(page: &Webview) -> Option<u64> {
    page.label().strip_prefix("page-")?.parse().ok()
}

/// The tab shown, when its webview exists.
fn active_tab(host: &impl BrowserHost) -> Option<u64> {
    let id = host.tabs().active?;
    host.has_page(id).then_some(id)
}

/// The tab shown, and its page.
fn active_page(app: &AppHandle) -> Option<(u64, Webview)> {
    let id = tabs(app).active?;
    Some((id, app.get_webview(&label(id))?))
}

/// The page of the tab `id`, while the tab is open.
pub fn tab_page(app: &AppHandle, id: u64) -> Option<Webview> {
    tabs(app).tabs.iter().any(|t| t.id == id && t.opened).then(|| app.get_webview(&label(id)))?
}

fn tab_blocker_with(host: &impl BrowserHost, id: u64) -> Option<Arc<AdBlocker>> {
    host.tabs().tabs.iter().find(|t| t.id == id).map(|t| t.blocker.clone())
}

/// The ad blocker of the tab `id`; None once it is closed.
pub fn tab_blocker(app: &AppHandle, id: u64) -> Option<Arc<AdBlocker>> {
    tab_blocker_with(app, id)
}

#[cfg_attr(not(windows), allow(dead_code))]
fn is_active_with(host: &impl BrowserHost, id: u64) -> bool {
    host.tabs().active == Some(id)
}

/// Whether the tab `id` is the one shown.
pub fn is_active(app: &AppHandle, id: u64) -> bool {
    is_active_with(app, id)
}

/// The ad blocker of the tab shown.
pub fn active_blocker(app: &AppHandle) -> Option<Arc<AdBlocker>> {
    let inner = tabs(app);
    let id = inner.active?;
    inner.tabs.iter().find(|t| t.id == id).map(|t| t.blocker.clone())
}

fn view(inner: &TabsInner) -> TabsView {
    TabsView {
        tabs: inner
            .tabs
            .iter()
            .map(|t| TabView { id: t.id, title: t.title.clone(), url: t.url.clone(), loading: t.loading })
            .collect(),
        active: inner.active,
    }
}

/// Tells the window how the tabs are now, and keeps them for the next run.
fn tabs_changed(host: &impl BrowserHost) {
    let (view, store, kept) = {
        let inner = host.tabs();
        let kept: Vec<Kept> = inner
            .tabs
            .iter()
            .filter(|t| !t.url.is_empty() && !t.url.starts_with("about:"))
            .map(|t| Kept { url: t.url.clone(), title: t.title.clone() })
            .collect();
        (view(&inner), inner.store.clone(), kept)
    };
    host.emit_tabs(view);
    if let Some(store) = store {
        if let Ok(json) = serde_json::to_vec(&kept) {
            let saving = store.with_extension("json.saving");
            if std::fs::write(&saving, json).is_ok() {
                let _ = std::fs::rename(&saving, &store);
            }
        }
    }
}

/// Changes what the app knows of the tab `id`, then tells the window.
fn update_tab(host: &impl BrowserHost, id: u64, change: impl FnOnce(&mut Tab)) {
    let found = {
        let mut inner = host.tabs();
        inner.tabs.iter_mut().find(|t| t.id == id).map(change).is_some()
    };
    if found {
        tabs_changed(host);
    }
}

fn list_tabs_with(host: &impl BrowserHost) -> TabsView {
    view(&host.tabs())
}

#[tauri::command]
pub fn list_tabs(app: AppHandle) -> TabsView {
    list_tabs_with(&app)
}

/// The browser's user agent, sent with what a page downloads as its sign-in is.
#[derive(Default)]
pub struct Agent(Mutex<Option<String>>);

/// A word no page can guess: 128 bits from the hasher's random keys, which the system seeds.
fn random_word() -> String {
    (0..2)
        .map(|i| {
            let mut hasher = RandomState::new().build_hasher();
            hasher.write_u64(i);
            format!("{:016x}", hasher.finish())
        })
        .collect()
}

/// The detector, with this page's names in it.
fn detector(key: &str, nonce: &str) -> String {
    include_str!("detector.js").replace("__CHAYA_KEY__", key).replace("__CHAYA_NONCE__", nonce)
}

/// What `call`, evaluated in the page's top document, returns: a string, or None when the page did not answer.
pub async fn ask(page: &Webview, call: String) -> Option<String> {
    let (tx, rx) = tokio::sync::oneshot::channel::<String>();
    let tx = Mutex::new(Some(tx));
    page.eval_with_callback(call, move |answer| {
        if let Some(tx) = crate::lock(&tx).take() {
            let _ = tx.send(answer);
        }
    })
    .ok()?;
    let answer = tokio::time::timeout(Duration::from_secs(3), rx).await.ok()?.ok()?;
    // The answer is the call's value written as JSON.
    serde_json::from_str::<String>(&answer).ok()
}

fn emit(host: &impl BrowserHost, tab: u64, event: PageEvent) {
    host.emit_page(tab, event);
}

/// Files dragged from Explorer over a page, as the window hears them (`page-drop` events): `kind` "enter", "over",
/// "drop" or "leave", and the files' paths on "enter" and "drop".
#[derive(Clone, Serialize)]
struct PageDrop {
    #[serde(rename = "type")]
    kind: &'static str,
    paths: Vec<PathBuf>,
}

/// Hands files dropped on a page to the window, as if dropped on it: they are the person's own videos to list
/// (`own`). Tauri's drop handler takes the drop from WebView2, so the page never opens the file or learns its name.
fn forward_drop(app: AppHandle) -> impl Fn(&tauri::WebviewEvent) + Send + 'static {
    use tauri::DragDropEvent;
    move |event| {
        let tauri::WebviewEvent::DragDrop(event) = event else { return };
        let drop = match event {
            DragDropEvent::Enter { paths, .. } => PageDrop { kind: "enter", paths: paths.clone() },
            DragDropEvent::Over { .. } => PageDrop { kind: "over", paths: Vec::new() },
            DragDropEvent::Drop { paths, .. } => PageDrop { kind: "drop", paths: paths.clone() },
            _ => PageDrop { kind: "leave", paths: Vec::new() },
        };
        let _ = app.emit_to("main", "page-drop", drop);
    }
}

fn open_page_with(
    host: &impl BrowserHost,
    text: String,
    bounds: Bounds,
    sign_in: Option<bool>,
    new_tab: Option<bool>,
) -> Result<String, String> {
    // A video's link is looked up, not opened; only to sign in to its site is its page opened.
    let link = links::recognise(&text);
    let address = if sign_in.unwrap_or(false) { browse::sign_in_page(&link) } else { browse::page_for(&link) };
    let address = address.ok_or("This is looked up, not opened.")?;
    let url = Url::parse(&address).map_err(|_| "This isn't an address Chaya can open.".to_string())?;
    if !browse::may_open(&url) {
        return Err("Chaya opens only web pages.".into());
    }
    host.tabs().bounds = Some(bounds);
    match active_tab(host).filter(|_| !new_tab.unwrap_or(false)) {
        Some(id) => {
            // The person's own: where the page sends them on at once from there is part of it.
            if let Some(blocker) = tab_blocker_with(host, id) {
                blocker.person_navigated(url.as_str());
            }
            host.navigate_page(id, url)?;
            host.show_page(id);
        }
        None => {
            new_tab_at(host, url)?;
        }
    }
    Ok(address)
}

/// Opens what `text` names (an address, a site, an account, or words to search for): in the tab shown, or in a new
/// tab when `new_tab` asks for one or none is shown (from the window's home). `bounds` is where the page goes. Returns
/// the address opened, for the address bar.
#[tauri::command]
pub async fn open_page(
    text: String,
    bounds: Bounds,
    sign_in: Option<bool>,
    new_tab: Option<bool>,
    app: AppHandle,
) -> Result<String, String> {
    open_page_with(&app, text, bounds, sign_in, new_tab)
}

fn open_blocked_with(host: &impl BrowserHost, tab: u64, url: String, popup: bool) -> Result<(), String> {
    let url = Url::parse(&url).map_err(|_| "This isn't an address Chaya can open.".to_string())?;
    if !browse::may_open(&url) {
        return Err("Chaya opens only web pages.".into());
    }
    if popup {
        return new_tab_at(host, url).map(|_| ());
    }
    let opened = host.tabs().tabs.iter().any(|t| t.id == tab && t.opened);
    if !(opened && host.has_page(tab)) {
        return Err("This tab is closed.".into());
    }
    if let Some(blocker) = tab_blocker_with(host, tab) {
        blocker.person_navigated(url.as_str());
    }
    host.navigate_page(tab, url)
}

/// Opens `url`, which Chaya's guard stopped tab `tab`'s page going to, or opening as a window (`popup`), and offered:
/// the person chose it, so it goes. A window opens in a new tab; a redirect, in the tab.
#[tauri::command]
pub async fn open_blocked(tab: u64, url: String, popup: bool, app: AppHandle) -> Result<(), String> {
    open_blocked_with(&app, tab, url, popup)
}

/// Opens `url` in a new tab and shows it.
fn new_tab_at(host: &impl BrowserHost, url: Url) -> Result<u64, String> {
    let id = {
        let mut inner = host.tabs();
        if inner.tabs.len() >= MAX_TABS {
            return Err(format!("{MAX_TABS} tabs are open. Close one to open another."));
        }
        let id = inner.next;
        inner.next += 1;
        let blocker = host.ad_blocker();
        let tab = Tab::new(id, url.to_string(), String::new(), &blocker);
        // Beside the tab it came from, as browsers place a new tab; at the end from the home.
        let at =
            inner.active.and_then(|a| inner.tabs.iter().position(|t| t.id == a)).map_or(inner.tabs.len(), |i| i + 1);
        inner.tabs.insert(at, tab);
        id
    };
    show_tab(host, id)?;
    Ok(id)
}

/// Shows the tab `id` in the page's place, hiding the one shown before; its page is made the first time.
fn show_tab(host: &impl BrowserHost, id: u64) -> Result<(), String> {
    if host.tabs().fullscreen.as_ref().is_some_and(|f| f.tab != id) {
        leave_fullscreen(host);
    }
    let (previous, opened, url, bounds) = {
        let mut inner = host.tabs();
        let previous = inner.active.replace(id).filter(|p| *p != id);
        let tab = inner.tabs.iter_mut().find(|t| t.id == id).ok_or("This tab is closed.")?;
        let opened = std::mem::replace(&mut tab.opened, true);
        (previous, opened, tab.url.clone(), inner.bounds)
    };
    if let Some(p) = previous {
        host.hide_page(p);
    }
    if opened {
        if host.has_page(id) {
            if let Some(bounds) = bounds {
                host.place_page(id, bounds);
            }
            host.show_page(id);
        }
    } else {
        if let Err(error) = host.make_page(id, &url, bounds) {
            update_tab(host, id, |t| t.opened = false);
            return Err(error);
        }
        // `make_page` runs without the lock: bounds may have changed (the sidebar sliding to the rail) or the
        // tab may have been closed or left while the webview was being created.
        let (still_open, still_active, latest_bounds, fullscreen) = {
            let inner = host.tabs();
            (
                inner.tabs.iter().any(|t| t.id == id),
                inner.active == Some(id),
                inner.bounds,
                inner.fullscreen.as_ref().map(|f| f.tab),
            )
        };
        if !still_open {
            host.close_page(id);
            return Ok(());
        }
        if !still_active {
            host.hide_page(id);
            return Ok(());
        }
        let window = (fullscreen == Some(id)).then(|| host.window_bounds()).flatten();
        let target = match latest_bounds {
            Some(latest) => Some(page_bounds(id, fullscreen, latest, window)),
            None => window,
        };
        if let Some(target) = target.filter(|target| Some(*target) != bounds) {
            host.place_page(id, target);
        }
    }
    tabs_changed(host);
    Ok(())
}

/// Makes the tab `id`'s page and sends it to `url`: blank first, so ad blocking is in place before it loads anything.
fn make_page(app: &AppHandle, id: u64, url: &str, bounds: Option<Bounds>) -> Result<(), String> {
    let url = Url::parse(url).map_err(|_| "This isn't an address Chaya can open.".to_string())?;
    let window = app.get_window("main").ok_or("The window is gone.")?;
    let ads = app.state::<Ads>();
    ads.start();
    let (key, blocker) = {
        let inner = tabs(app);
        let tab = inner.tabs.iter().find(|t| t.id == id).ok_or("This tab is closed.")?;
        (tab.key.clone(), tab.blocker.clone())
    };
    let hide_key = format!("__chaya_{}", random_word());
    let ask_key = random_word();
    let told = Arc::new(ads::Told::default());
    let (events, titles, popups) = (app.clone(), app.clone(), app.clone());
    let (navigations, popup_blocker, stops, clicks) = (blocker.clone(), blocker.clone(), told.clone(), told.clone());
    let blank = Url::parse("about:blank").expect("a valid address");
    let builder = WebviewBuilder::new(label(id), WebviewUrl::External(blank)).on_navigation(move |url| {
        // What Chaya's guard stopped (Windows, `ads::block_requests`): this callback's answer is the last word.
        if stops.stopped(url.as_str()) {
            return false;
        }
        let allowed = browse::may_open(url);
        // On Windows the page's own handler (ads) judges the navigation and begins the page; elsewhere this does.
        if allowed && !cfg!(windows) {
            navigations.begin_page(url.as_str());
        }
        allowed
    });
    // The phone's scriptlets, before the page's own scripts in every document: on Windows, where the webview answers
    // what they ask (ads); WebKitGTK has no such hook.
    #[cfg(windows)]
    let builder = builder.initialization_script_for_all_frames(ads::scriptlets(&ask_key));
    let builder = builder
        .initialization_script_for_all_frames(detector(&key, &random_word()))
        .initialization_script(ads::hider(&hide_key))
        .on_page_load(move |_, payload| {
            let url = payload.url().to_string();
            let started = payload.event() == PageLoadEvent::Started;
            let known = url.clone();
            update_tab(&events, id, move |t| {
                if started {
                    t.found.clear();
                }
                if !known.starts_with("about:") {
                    t.url = known;
                }
                t.loading = started;
            });
            emit(&events, id, if started { PageEvent::Loading { url } } else { PageEvent::Loaded { url } });
        })
        .on_document_title_changed(move |_, title| {
            let kept = title.clone();
            update_tab(&titles, id, move |t| t.title = kept);
            emit(&titles, id, PageEvent::Title { title });
        })
        .on_new_window(move |url, _| {
            // A window the page opened on its own, or an ad's, is refused; one the person may not have meant (a
            // click on something other than a link to it) is refused and offered. The shield counts both. Any other
            // opens in a new tab, as a link that opens a new window does in a browser (and on the phone); once the
            // tabs are full, the window asks instead.
            if !browse::may_open(&url) {
                return NewWindowResponse::Deny;
            }
            // Windows says whether a click started it (ads); without a word from it, a click is taken to have.
            let verdict = if cfg!(windows) {
                popup_blocker.judge_window(url.as_str(), clicks.clicked(url.as_str()).unwrap_or(true))
            } else if popup_blocker.should_block_popup(url.as_str()) {
                Verdict::BlockQuietly
            } else {
                Verdict::Allow
            };
            let app = popups.clone();
            match verdict {
                Verdict::Allow => {
                    // Not from inside the page's own callback: the new tab's page is made on the window's thread.
                    tauri::async_runtime::spawn(async move {
                        if new_tab_at(&app, url.clone()).is_err() {
                            emit(&app, id, PageEvent::Popup { url: url.to_string() });
                        }
                    });
                }
                Verdict::BlockAndOffer => emit(&app, id, PageEvent::Blocked { url: url.to_string(), popup: true }),
                Verdict::BlockQuietly => {}
            }
            NewWindowResponse::Deny
        })
        .on_download(page_download);
    let bounds = bounds.unwrap_or(Bounds { x: 0.0, y: 0.0, width: 1.0, height: 1.0 });
    let page = window
        .add_child(builder, position(bounds), size(bounds))
        .map_err(|_| "The page couldn't be opened.".to_string())?;
    let offers = app.clone();
    let on_blocked: ads::OnBlocked = Arc::new(move |url, popup| emit(&offers, id, PageEvent::Blocked { url, popup }));
    let first = blocker.clone();
    let _ = ads::block_requests(&page, blocker, ask_key, told, on_blocked);
    let _ = page_input::attach(&page, app.clone(), id);
    page.on_webview_event(forward_drop(app.clone()));
    // A new tab opens where the person asked (an address, a link, a window they chose): a link shortener's page
    // sending them on from there at once is part of it.
    first.person_navigated(url.as_str());
    page.navigate(url).map_err(|_| "The page couldn't be opened.".to_string())?;
    tauri::async_runtime::spawn(learn_agent(app.clone()));
    tauri::async_runtime::spawn(ads::hide_ads(app.clone(), hide_key, id));
    Ok(())
}

fn switch_tab_with(host: &impl BrowserHost, id: u64, bounds: Bounds) -> Result<(), String> {
    host.tabs().bounds = Some(bounds);
    show_tab(host, id)
}

/// Shows the tab `id`, the page where `bounds` says. Async, as every command that may make a page must be: a tab kept
/// from the last run has its page made here, and made on the window's own thread (a synchronous command's) WebView2
/// waits for that thread while it waits for WebView2, and Chaya freezes.
#[tauri::command]
pub async fn switch_tab(id: u64, bounds: Bounds, app: AppHandle) -> Result<(), String> {
    switch_tab_with(&app, id, bounds)
}

fn close_tab_with(host: &impl BrowserHost, id: u64) -> Result<(), String> {
    if host.tabs().fullscreen.as_ref().is_some_and(|f| f.tab == id) {
        leave_fullscreen(host);
    }
    let next = {
        let mut inner = host.tabs();
        let Some(at) = inner.tabs.iter().position(|t| t.id == id) else { return Ok(()) };
        inner.tabs.remove(at);
        if inner.active == Some(id) {
            inner.active = None;
            inner.tabs.get(at).or_else(|| inner.tabs.last()).map(|t| t.id)
        } else {
            None
        }
    };
    host.close_page(id);
    match next {
        Some(next) => show_tab(host, next),
        None => {
            tabs_changed(host);
            Ok(())
        }
    }
}

/// Closes the tab `id`. Closing the tab shown shows the one beside it, or the window's home when it was the last. Async
/// as `switch_tab` is: the one beside it may be a tab kept from the last run, whose page is made here.
#[tauri::command]
pub async fn close_tab(id: u64, app: AppHandle) -> Result<(), String> {
    close_tab_with(&app, id)
}

fn go_home_with(host: &impl BrowserHost) {
    leave_fullscreen(host);
    let previous = host.tabs().active.take();
    if let Some(id) = previous {
        host.hide_page(id);
    }
    tabs_changed(host);
}

/// The window's own home: every tab stays open behind it, hidden.
#[tauri::command]
pub fn go_home(app: AppHandle) {
    go_home_with(&app);
}

/// Reads the browser's user agent from the window's own content, once: the page's could be told anything.
async fn learn_agent(app: AppHandle) {
    if crate::lock(&app.state::<Agent>().0).is_some() {
        return;
    }
    let Some(window) = app.get_webview("main") else { return };
    let agent = ask(&window, "navigator.userAgent".into()).await;
    if let Some(agent) = agent.filter(|a| (1..=512).contains(&a.len()) && session::is_header_safe(a)) {
        *crate::lock(&app.state::<Agent>().0) = Some(agent);
    }
}

/// The cookies the browser holds for `url`, as it would send them there. They may wait on the browser, so this is
/// never called on the window's thread.
fn browser_cookies(app: &AppHandle, url: &Url) -> Vec<SessionCookie> {
    // One cookie store serves every webview of the app, so the window's own reads it when no page is open.
    let page = app.webviews().into_iter().find(|(label, _)| label.starts_with("page-")).map(|(_, page)| page);
    let Some(webview) = page.or_else(|| app.get_webview("main")) else { return Vec::new() };
    webview
        .cookies_for_url(url.clone())
        .unwrap_or_default()
        .iter()
        .map(|c| SessionCookie {
            name: c.name().to_string(),
            value: c.value().to_string(),
            // For the address's own host: these are the cookies the browser sends there, and no further.
            domain: None,
            path: None,
            secure: c.secure().unwrap_or(false),
            http_only: c.http_only().unwrap_or(false),
            expires: c.expires_datetime().map(|t| t.unix_timestamp()),
        })
        .collect()
}

/// The person's sign-in on `platform`, as the browser holds it: the cookies of each of its sites, for the site
/// and its subdomains, as the phone reads them (`WebViewSignIn`). It may wait on the browser, so it runs off the
/// window's thread.
pub async fn site_sign_in(app: &AppHandle, platform: Platform) -> Vec<SessionCookie> {
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        session::sign_in_sites(platform)
            .iter()
            .filter_map(|site| Url::parse(&format!("https://www.{site}/")).ok().map(|url| (site, url)))
            .flat_map(|(site, url)| {
                browser_cookies(&app, &url)
                    .into_iter()
                    .map(|c| SessionCookie { domain: Some(site.to_string()), ..c })
                    .collect::<Vec<_>>()
            })
            .collect()
    })
    .await
    .unwrap_or_default()
}

/// The browser's sign-in for `url`, for a download saved from a page (`Source::session`): its cookies there, and
/// its user agent. Read each time the download starts; nothing of it is kept.
pub fn session_headers(app: &AppHandle, url: &str) -> Vec<(String, String)> {
    let Ok(url) = Url::parse(url) else { return Vec::new() };
    if !matches!(url.scheme(), "http" | "https") {
        return Vec::new();
    }
    let mut headers = Vec::new();
    if let Some(cookies) = session::cookie_header(&browser_cookies(app, &url)) {
        headers.push(("Cookie".to_string(), cookies));
    }
    if let Some(agent) = crate::lock(&app.state::<Agent>().0).clone() {
        headers.push(("User-Agent".to_string(), agent));
    }
    headers
}

/// The browser's sign-in for a stream found on the page, in a file for yt-dlp that is deleted when the lookup ends;
/// None when it has none there.
async fn stream_sign_in(app: &AppHandle, url: &str) -> Option<CookieFile> {
    let url = Url::parse(url).ok().filter(|u| matches!(u.scheme(), "http" | "https"))?;
    let dir = crate::sign_in_cache_dir(&app.path().app_cache_dir().ok()?);
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let host = url.host_str().unwrap_or_default().to_string();
        CookieFile::write(&dir, &browser_cookies(&app, &url), &host).ok().flatten()
    })
    .await
    .ok()
    .flatten()
}

fn page_download_with(host: &impl BrowserHost, id: Option<u64>, url: &str, page_url: &str) -> bool {
    let title =
        id.and_then(|id| host.tabs().tabs.iter().find(|t| t.id == id).map(|t| t.title.clone())).unwrap_or_default();
    let folder = host.downloads_folder();
    let joins = host.downloads_joins();
    match browse::page_download(url, page_url, &title, &folder, joins) {
        Some(new) => {
            let task = host.add_download(new);
            let name = task.path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            emit(host, id.unwrap_or_default(), PageEvent::Saving { name });
            // The browser's own download is cancelled: Chaya's list has it.
            false
        }
        None => true,
    }
}

/// A download the page started: Chaya's own when it is media (`browse::page_download`), else the browser's.
fn page_download(page: Webview, event: DownloadEvent<'_>) -> bool {
    let DownloadEvent::Requested { url, .. } = event else { return true };
    let app = page.app_handle();
    let page_url = page.url().map(|u| u.to_string()).unwrap_or_default();
    let id = tab_of(&page);
    page_download_with(app, id, url.as_str(), &page_url)
}

fn place_page_with(host: &impl BrowserHost, bounds: Bounds) {
    let (open, fullscreen) = {
        let mut inner = host.tabs();
        inner.bounds = Some(bounds);
        let open: Vec<u64> = inner.tabs.iter().filter(|t| t.opened).map(|t| t.id).collect();
        (open, inner.fullscreen.as_ref().map(|f| f.tab))
    };
    // The window's layout changes as it goes fullscreen; the fullscreen page keeps covering all of it.
    let window = host.window_bounds();
    for id in open {
        if host.has_page(id) {
            let bounds = page_bounds(id, fullscreen, bounds, window);
            host.place_page(id, bounds);
        }
    }
}

/// Moves the pages to where the window now leaves room for them: every open tab's, so a tab shown later is in place.
#[tauri::command]
pub fn place_page(bounds: Bounds, app: AppHandle) {
    place_page_with(&app, bounds);
}

/// Where the tab `id`'s page goes: where the window leaves room for it (`bounds`), or, while it shows something
/// fullscreen, the whole `window`.
fn page_bounds(id: u64, fullscreen: Option<u64>, bounds: Bounds, window: Option<Bounds>) -> Bounds {
    match window {
        Some(window) if fullscreen == Some(id) => window,
        _ => bounds,
    }
}

/// The window's inside, from its top left corner, in the logical points the page is placed in.
fn window_bounds(app: &AppHandle) -> Option<Bounds> {
    let window = app.get_window("main")?;
    let inner = window.inner_size().ok()?.to_logical::<f64>(window.scale_factor().ok()?);
    Some(Bounds { x: 0.0, y: 0.0, width: inner.width, height: inner.height })
}

#[cfg_attr(not(windows), allow(dead_code))]
fn page_fullscreen_with(host: &impl BrowserHost, tab: u64, on: bool) {
    if !on {
        if host.tabs().fullscreen.as_ref().is_some_and(|f| f.tab == tab) {
            leave_fullscreen(host);
        }
        return;
    }
    let Some(window_was) = host.window_is_fullscreen() else { return };
    if !is_active_with(host, tab) {
        return;
    }
    host.tabs().fullscreen.get_or_insert(Fullscreen { tab, window_was });
    host.set_window_fullscreen(true);
    if let (true, Some(bounds)) = (host.has_page(tab), host.window_bounds()) {
        host.place_page(tab, bounds);
    }
}

/// The tab `tab`'s page shows something fullscreen (`on`), or no longer does. Only the tab shown may take the window.
#[cfg_attr(not(windows), allow(dead_code))]
fn page_fullscreen(app: &AppHandle, tab: u64, on: bool) {
    page_fullscreen_with(app, tab, on);
}

/// The window and the page as they were before a page went fullscreen; the page is asked to leave fullscreen too,
/// for when it is shown again.
fn leave_fullscreen(host: &impl BrowserHost) {
    let (left, bounds) = {
        let mut inner = host.tabs();
        (inner.fullscreen.take(), inner.bounds)
    };
    let Some(left) = left else { return };
    if !left.window_was {
        host.set_window_fullscreen(false);
    }
    if host.has_page(left.tab) {
        let _ = host.eval_page(left.tab, "document.fullscreenElement && document.exitFullscreen()");
        if let Some(bounds) = bounds {
            host.place_page(left.tab, bounds);
        }
    }
}

fn show_page_with(host: &impl BrowserHost, visible: bool) {
    if let Some(id) = active_tab(host) {
        if visible {
            host.show_page(id);
        } else {
            host.hide_page(id);
        }
    }
}

/// Shows or hides the tab shown's page, while the window shows something in its place (the downloads, a panel).
#[tauri::command]
pub fn show_page(visible: bool, app: AppHandle) {
    show_page_with(&app, visible);
}

/// A still picture of the page as it is, as a `data:` address (a JPEG), for the window to show in the page's place
/// while a panel lies over it: the page is drawn over the window, so nothing the window draws can lie over the page
/// itself. None when there is no page, or off Windows.
#[tauri::command]
pub async fn page_picture(app: AppHandle) -> Option<String> {
    let (_, page) = active_page(&app)?;
    picture::take(&page).await
}

#[cfg(windows)]
mod picture {
    use std::time::Duration;

    use base64::Engine;
    use tokio::sync::oneshot;
    use webview2_com::CapturePreviewCompletedHandler;
    use webview2_com::Microsoft::Web::WebView2::Win32::*;
    use windows::Win32::Foundation::E_OUTOFMEMORY;
    use windows::Win32::System::Com::{IStream, STATFLAG_NONAME, STATSTG, STREAM_SEEK_SET};
    use windows::Win32::UI::Shell::SHCreateMemStream;

    pub async fn take(page: &tauri::Webview) -> Option<String> {
        let (tx, rx) = oneshot::channel();
        page.with_webview(move |webview| {
            if let Err(e) = capture(&webview.controller(), tx) {
                eprintln!("Chaya: the page's picture could not be taken: {e}");
            }
        })
        .ok()?;
        let jpeg = tokio::time::timeout(Duration::from_secs(2), rx).await.ok()?.ok()??;
        Some(format!("data:image/jpeg;base64,{}", base64::engine::general_purpose::STANDARD.encode(jpeg)))
    }

    fn capture(controller: &ICoreWebView2Controller, tx: oneshot::Sender<Option<Vec<u8>>>) -> windows_core::Result<()> {
        // SAFETY: called on the window's thread (`with_webview`), on the page's own live webview; the stream is kept
        // alive by the handler until WebView2 has written the picture into it.
        unsafe {
            let stream = SHCreateMemStream(None).ok_or_else(|| windows_core::Error::from(E_OUTOFMEMORY))?;
            let written = stream.clone();
            let handler = CapturePreviewCompletedHandler::create(Box::new(move |result| {
                let _ = tx.send(result.ok().and_then(|()| read_all(&written).ok()));
                Ok(())
            }));
            controller.CoreWebView2()?.CapturePreview(COREWEBVIEW2_CAPTURE_PREVIEW_IMAGE_FORMAT_JPEG, &stream, &handler)
        }
    }

    /// Everything written into `stream`.
    unsafe fn read_all(stream: &IStream) -> windows_core::Result<Vec<u8>> {
        // SAFETY: `stream` is a live memory stream; the buffer is as long as the length given with it.
        unsafe {
            let mut stat = STATSTG::default();
            stream.Stat(&mut stat, STATFLAG_NONAME)?;
            stream.Seek(0, STREAM_SEEK_SET, None)?;
            let mut bytes = vec![0u8; usize::try_from(stat.cbSize).unwrap_or(0)];
            let mut read = 0u32;
            stream
                .Read(bytes.as_mut_ptr().cast(), u32::try_from(bytes.len()).unwrap_or(u32::MAX), Some(&mut read))
                .ok()?;
            bytes.truncate(read as usize);
            Ok(bytes)
        }
    }
}

#[cfg(not(windows))]
mod picture {
    /// WebKitGTK's page is not pictured; the window shows its ground in the page's place instead.
    pub async fn take(_page: &tauri::Webview) -> Option<String> {
        None
    }
}

/// What a tab key pressed with the focus in a page does, for the window to act on as if pressed in its own bar
/// (`tab-key`): "new-tab" (Ctrl+T), "close-tab" (Ctrl+W), "next-tab" and "previous-tab" (Ctrl+Tab, Ctrl+Shift+Tab),
/// "tab-1" to "tab-9" (Ctrl+1 to 9), "address" (Ctrl+L). None for every other key, which stays the page's. `key` is
/// Windows' virtual key; Ctrl with Alt is AltGr, which types a character.
#[cfg_attr(not(windows), allow(dead_code))]
fn tab_key(key: u32, ctrl: bool, shift: bool, alt: bool) -> Option<String> {
    if !ctrl || alt {
        return None;
    }
    let name = match (key, shift) {
        (0x54, false) => "new-tab".to_string(),
        (0x57, false) => "close-tab".to_string(),
        (0x09, false) => "next-tab".to_string(),
        (0x09, true) => "previous-tab".to_string(),
        (0x31..=0x39, false) => format!("tab-{}", key - 0x30),
        (0x4C, false) => "address".to_string(),
        _ => return None,
    };
    Some(name)
}

/// The tab keys pressed in a page go to the window: WebView2 keeps the keys pressed in a page for the page, so
/// otherwise Ctrl+W, Ctrl+T and Ctrl+Tab would work only while the focus is in Chaya's own bar. And a page's
/// `app-region: drag` is ignored (wry turns it on for every webview): only Chaya's own title bar moves the window.
#[cfg(windows)]
mod page_input {
    use tauri::{AppHandle, Emitter, Manager};
    use webview2_com::Microsoft::Web::WebView2::Win32::*;
    use webview2_com::{AcceleratorKeyPressedEventHandler, ContainsFullScreenElementChangedEventHandler};
    use windows::Win32::UI::Input::KeyboardAndMouse::{GetKeyState, VIRTUAL_KEY, VK_CONTROL, VK_MENU, VK_SHIFT};
    use windows_core::Interface;

    pub fn attach(page: &tauri::Webview, app: AppHandle, tab: u64) -> tauri::Result<()> {
        page.with_webview(move |webview| {
            let controller = webview.controller();
            if let Err(e) = no_drag(&controller) {
                eprintln!("Chaya: a page could still drag the window: {e}");
            }
            if let Err(e) = watch_fullscreen(&controller, app.clone(), tab) {
                eprintln!("Chaya: a page's fullscreen could not be followed: {e}");
            }
            if let Err(e) = forward_keys(&controller, app) {
                eprintln!("Chaya: the page's tab keys could not be set up: {e}");
            }
        })
    }

    /// A page's fullscreen (a video's own button) takes the whole window, as in any browser; left to WebView2, it
    /// would fill only the page's place under the bar.
    fn watch_fullscreen(controller: &ICoreWebView2Controller, app: AppHandle, tab: u64) -> windows_core::Result<()> {
        let handler = ContainsFullScreenElementChangedEventHandler::create(Box::new(move |sender, _| {
            let Some(webview) = sender else { return Ok(()) };
            let mut on = windows_core::BOOL::default();
            // SAFETY: WebView2 calls this on the window's thread with the page's live webview.
            unsafe { webview.ContainsFullScreenElement(&mut on)? };
            let (app, on) = (app.clone(), on.as_bool());
            // Off the window's thread: the window's size is asked for, which that thread answers.
            tauri::async_runtime::spawn(async move { super::page_fullscreen(&app, tab, on) });
            Ok(())
        }));
        let mut token = 0i64;
        // SAFETY: called on the window's thread (`with_webview`), on the page's own live webview.
        unsafe { controller.CoreWebView2()?.add_ContainsFullScreenElementChanged(&handler, &mut token) }
    }

    /// Takes effect from the page's next navigation: the page is made on about:blank and sent on after this.
    fn no_drag(controller: &ICoreWebView2Controller) -> windows_core::Result<()> {
        // SAFETY: called on the window's thread (`with_webview`), on the page's own live webview.
        unsafe {
            controller
                .CoreWebView2()?
                .Settings()?
                .cast::<ICoreWebView2Settings9>()?
                .SetIsNonClientRegionSupportEnabled(false)
        }
    }

    fn forward_keys(controller: &ICoreWebView2Controller, app: AppHandle) -> windows_core::Result<()> {
        let handler = AcceleratorKeyPressedEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else { return Ok(()) };
            // SAFETY: WebView2 calls this on the window's thread with live arguments, as its documentation says.
            unsafe {
                let mut kind = COREWEBVIEW2_KEY_EVENT_KIND_KEY_DOWN;
                args.KeyEventKind(&mut kind)?;
                if kind != COREWEBVIEW2_KEY_EVENT_KIND_KEY_DOWN {
                    return Ok(());
                }
                let mut key = 0u32;
                args.VirtualKey(&mut key)?;
                let down = |k: VIRTUAL_KEY| GetKeyState(i32::from(k.0)) < 0;
                if let Some(name) = super::tab_key(key, down(VK_CONTROL), down(VK_SHIFT), down(VK_MENU)) {
                    args.SetHandled(true)?;
                    // A key held down repeats; one press closes one tab.
                    let mut status = COREWEBVIEW2_PHYSICAL_KEY_STATUS::default();
                    args.PhysicalKeyStatus(&mut status)?;
                    if !status.WasKeyDown.as_bool() {
                        // The bar's address takes typing next: the keyboard goes to Chaya's own webview first.
                        if name == "address" || name == "new-tab" {
                            if let Some(main) = app.get_webview("main") {
                                tauri::async_runtime::spawn(async move { main.set_focus() });
                            }
                        }
                        let _ = app.emit_to("main", "tab-key", name);
                    }
                }
            }
            Ok(())
        }));
        let mut token = 0i64;
        // SAFETY: called on the window's thread (`with_webview`), on the page's own live webview.
        unsafe { controller.add_AcceleratorKeyPressed(&handler, &mut token) }
    }
}

#[cfg(not(windows))]
mod page_input {
    /// WebKitGTK passes the keys a page leaves alone on to the window, which has its own, and has no `app-region`.
    pub fn attach(_page: &tauri::Webview, _app: tauri::AppHandle, _tab: u64) -> tauri::Result<()> {
        Ok(())
    }
}

fn page_action_with(host: &impl BrowserHost, action: String) -> Result<(), String> {
    let id = active_tab(host).ok_or("No page is open.")?;
    match action.as_str() {
        "back" => host.eval_page(id, "history.back()"),
        "forward" => host.eval_page(id, "history.forward()"),
        "reload" => host.reload_page(id),
        "stop" => host.eval_page(id, "window.stop()"),
        _ => Err(format!("Unknown action: {action}")),
    }
}

/// "back", "forward", "reload" or "stop".
#[tauri::command]
pub fn page_action(action: String, app: AppHandle) -> Result<(), String> {
    page_action_with(&app, action)
}

/// Something found on the page, as the window lists it.
#[derive(Clone, Serialize)]
pub struct FoundView {
    url: String,
    kind: FoundKind,
    name: String,
    host: String,
    main: bool,
    ad: bool,
    /// Whether the app can save it as it is: a file, or with ffmpeg an HLS stream.
    savable: bool,
    /// Whether its qualities can be looked up: a stream, when the app carries ffmpeg to save one.
    qualities: bool,
}

/// Local serde representation of the `live` array emitted by `detector.js` (kept outside `chaya_core::found`).
#[derive(Default, Deserialize)]
struct DetectorLiveReport {
    #[serde(default)]
    live: Vec<DetectedLive>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DetectedLive {
    url: String,
    #[serde(default)]
    available_secs: f64,
    #[serde(default)]
    segment_count: usize,
    #[serde(default)]
    media_sequence: u64,
    #[serde(default)]
    frame: String,
}

/// Live HLS stream summary exposed to the window in [`PageMedia`].
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveView {
    url: String,
    title: String,
    available_secs: f64,
    segment_count: usize,
    savable: bool,
}

/// Result of probing a live HLS playlist on demand (when opening the side sheet).
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveProbeView {
    url: String,
    is_live: bool,
    available_secs: f64,
    segment_count: usize,
}

/// Result of saving a live HLS past-window clip to Downloads and registering it in the Library.
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedLiveClipView {
    task: crate::TaskView,
    actual_secs: f64,
    segments_saved: usize,
    segments_missed: usize,
}

/// What the page holds, as the window last asked: where it is now (a page that changes its address itself, as
/// YouTube does, loads nothing new), what its players have loaded so far, the main video first, and how many ads
/// were blocked on it.
#[derive(Clone, Serialize)]
pub struct PageMedia {
    url: String,
    items: Vec<FoundView>,
    live: Vec<LiveView>,
    ads: Shield,
}

async fn page_media_with(host: &impl BrowserHost) -> Result<PageMedia, String> {
    let id = active_tab(host).ok_or("No page is open.")?;
    let (key, blocker, tab_title) = {
        let inner = host.tabs();
        let tab = inner.tabs.iter().find(|t| t.id == id).ok_or("No page is open.")?;
        (tab.key.clone(), tab.blocker.clone(), tab.title.clone())
    };
    // The page's own document runs this; a page whose detector is missing (a page that failed to load) has none.
    let call =
        format!("(function () {{ var read = window['{key}']; return typeof read === 'function' ? read() : ''; }})()");
    let answer = host.ask_page(id, call).await.ok_or("The page didn't respond.")?;
    let bounded = Some(answer).filter(|text| text.len() <= 2 * 1024 * 1024);
    // The page's word is checked by `found`.
    let mut report: Report = bounded.as_deref().and_then(|text| serde_json::from_str(text).ok()).unwrap_or_default();
    let mut live_report: DetectorLiveReport =
        bounded.as_deref().and_then(|text| serde_json::from_str(text).ok()).unwrap_or_default();
    // An ad the blocker stops is never offered, even where its address was seen.
    blocker.retain_unblocked(&mut report.items, kind::MEDIA, |seen| &seen.url);
    blocker.retain_unblocked(&mut live_report.live, kind::MEDIA, |seen| &seen.url);
    let page_url = host.page_url(id).unwrap_or_default();
    let list = found::found(&report, &page_url);
    let joins = host.downloads_joins();
    let views = list
        .iter()
        .map(|f| FoundView {
            url: f.url.clone(),
            kind: f.kind,
            name: f.name.clone(),
            host: f.host.clone(),
            main: f.main,
            ad: f.ad,
            savable: browse::can_save_found(f, joins),
            qualities: joins && matches!(f.kind, FoundKind::Stream | FoundKind::Dash),
        })
        .collect();
    let mut live_streams = Vec::new();
    for entry in live_report.live {
        let Ok(parsed) = Url::parse(&entry.url) else { continue };
        if !matches!(parsed.scheme(), "http" | "https") {
            continue;
        }
        if !entry.available_secs.is_finite() || entry.available_secs <= 0.0 || entry.segment_count == 0 {
            continue;
        }
        let referer = Url::parse(&entry.frame)
            .ok()
            .filter(|u| matches!(u.scheme(), "http" | "https"))
            .map(|_| entry.frame.clone())
            .unwrap_or_else(|| page_url.clone());
        let title = list
            .iter()
            .find(|f| f.url == entry.url)
            .map(|f| f.name.clone())
            .filter(|t| !t.trim().is_empty())
            .or_else(|| (!tab_title.trim().is_empty()).then(|| tab_title.clone()))
            .unwrap_or_else(|| parsed.host_str().unwrap_or("Live stream").to_string());
        live_streams.push(LiveStream {
            url: entry.url,
            title,
            referer,
            available_secs: entry.available_secs,
            segment_count: entry.segment_count,
            media_sequence: entry.media_sequence,
        });
    }
    let live_views = live_streams
        .iter()
        .map(|s| LiveView {
            url: s.url.clone(),
            title: s.title.clone(),
            available_secs: s.available_secs,
            segment_count: s.segment_count,
            savable: joins,
        })
        .collect();
    if let Some(tab) = host.tabs().tabs.iter_mut().find(|t| t.id == id) {
        tab.found = list;
        tab.live = live_streams;
    }
    Ok(PageMedia { url: page_url, items: views, live: live_views, ads: blocker.shield() })
}

#[tauri::command]
pub async fn page_media(app: AppHandle) -> Result<PageMedia, String> {
    page_media_with(&app).await
}

async fn look_up_found_with(host: &impl BrowserHost, lookup: &impl StreamLookup, url: String) -> Result<Lookup, ()> {
    let Some(item) = found_stream(host, &url) else {
        return Ok(Lookup::failed(FailureKind::Unsupported));
    };
    let sign_in = lookup.stream_sign_in(&item.url).await;
    Ok(match lookup.stream_media(item.url.clone(), item.referer.clone(), sign_in).await {
        Ok(media) => Lookup::from_media(&named(media, &item), |f| host.can_join(f), host.downloads_joins()),
        Err(failure) => Lookup::from_failure(&failure),
    })
}

/// The qualities of a stream found on the page (an HLS playlist or a DASH manifest), as the bundled engine reads
/// them, with the page (or its player's frame) as referrer. Only an address the page's detector found is ever
/// looked up this way.
#[tauri::command]
pub async fn look_up_found(url: String, app: AppHandle) -> Result<Lookup, ()> {
    look_up_found_with(&app, &app, url).await
}

async fn download_found_with(
    host: &impl BrowserHost,
    lookup: &impl StreamLookup,
    url: String,
    choice: String,
    subtitle_plan: Option<crate::pipeline::SubtitlePlanInput>,
) -> Result<Vec<crate::TaskView>, String> {
    let item = found_stream(host, &url).ok_or("This is no longer on the page.")?;
    let page_url = active_tab(host).and_then(|id| host.page_url(id)).unwrap_or_default();
    let sign_in = lookup.stream_sign_in(&item.url).await;
    let media =
        lookup.stream_media(item.url.clone(), item.referer.clone(), sign_in).await.map_err(|f| f.kind.message())?;
    let media = named(media, &item);
    let folder = host.downloads_folder();
    let joins = host.downloads_joins();
    let mut plans = plan(&media, &choice, &page_url, &folder, |f| host.can_join(f), joins)
        .ok_or("This choice can't be saved any more. Look it up again.")?;
    // The stream is fetched as the page's player fetched it: with the browser's sign-in for its server.
    for new in &mut plans {
        new.source.session = true;
        if let Some(sound) = &mut new.sound {
            sound.session = true;
        }
    }
    let pipeline = subtitle_plan.map(crate::pipeline::SubtitlePlanInput::into_pipeline);
    let videos = host.videos();
    Ok(plans
        .into_iter()
        .map(|p| {
            let video = p.kind == chaya_core::download::manager::Kind::Video;
            let plan = pipeline.clone();
            let task = host.add_download_with_setup(p, |id| {
                if video {
                    let _ = videos.keep_chapters(id, &media.chapters);
                    if let Some(plan) = plan {
                        let _ = videos.set_pipeline(id, Some(plan));
                    }
                }
            });
            crate::TaskView::from(&task)
        })
        .collect())
}

/// Saves `choice` ("720p", "Audio only") of a stream found on the page, as `look_up_found` offered it.
#[tauri::command]
pub async fn download_found(
    url: String,
    choice: String,
    subtitle_plan: Option<crate::pipeline::SubtitlePlanInput>,
    app: AppHandle,
) -> Result<Vec<crate::TaskView>, String> {
    download_found_with(&app, &app, url, choice, subtitle_plan).await
}

/// What was last found on the tab shown at `url` that `wanted` accepts.
fn found_on_page(host: &impl BrowserHost, url: &str, wanted: impl Fn(&Found) -> bool) -> Option<Found> {
    let inner = host.tabs();
    let id = inner.active?;
    inner.tabs.iter().find(|t| t.id == id)?.found.iter().find(|f| f.url == url && wanted(f)).cloned()
}

/// The stream at `url` in what the page was last found to hold.
fn found_stream(host: &impl BrowserHost, url: &str) -> Option<Found> {
    found_on_page(host, url, |f| matches!(f.kind, FoundKind::Stream | FoundKind::Dash))
}

/// A stream's own address names nothing ("manifest", "index"): it is called what the page calls it.
fn named(mut media: Media, item: &Found) -> Media {
    media.title = item.name.clone();
    media
}

fn save_found_with(host: &impl BrowserHost, url: String) -> Result<Vec<crate::TaskView>, String> {
    let item = found_on_page(host, &url, |_| true).ok_or("This is no longer on the page.")?;
    let page_url = active_tab(host).and_then(|id| host.page_url(id)).unwrap_or_default();
    let new = browse::found_download(&item, &page_url, &host.downloads_folder(), host.downloads_joins())
        .ok_or("Chaya can't save this yet.")?;
    Ok(vec![crate::TaskView::from(&host.add_download(new))])
}

/// Saves what the window listed at `url` on the page.
#[tauri::command]
pub fn save_found(url: String, app: AppHandle) -> Result<Vec<crate::TaskView>, String> {
    save_found_with(&app, url)
}

/// Finds a live stream (or seen HLS stream) on the active tab so `probe_live` and `save_live_past` never touch
/// URLs the active tab did not load.
fn active_live_stream(host: &impl BrowserHost, url: &str) -> Option<LiveStream> {
    let inner = host.tabs();
    let id = inner.active?;
    let tab = inner.tabs.iter().find(|t| t.id == id)?;
    if let Some(live) = tab.live.iter().find(|s| s.url == url) {
        return Some(live.clone());
    }
    tab.found.iter().find(|f| f.url == url && f.kind == FoundKind::Stream).map(|f| LiveStream {
        url: f.url.clone(),
        title: f.name.clone(),
        referer: f.referer.clone(),
        available_secs: 0.0,
        segment_count: 0,
        media_sequence: 0,
    })
}

fn live_source_for(host: &impl BrowserHost, stream: &LiveStream) -> Source {
    let mut headers: BTreeMap<String, String> = host.session_headers(&stream.url).into_iter().collect();
    if !stream.referer.is_empty() {
        headers.entry("Referer".to_string()).or_insert_with(|| stream.referer.clone());
    }
    Source { url: stream.url.clone(), headers, stream: true, ..Source::default() }
}

fn format_clip_label(seconds: f64) -> String {
    let secs = seconds.round().max(1.0) as u64;
    if secs < 60 {
        format!("Live {secs}s")
    } else if secs.is_multiple_of(60) {
        format!("Live {}m", secs / 60)
    } else {
        format!("Live {}m {}s", secs / 60, secs % 60)
    }
}

async fn probe_live_with(host: &impl BrowserHost, url: String) -> Result<LiveProbeView, String> {
    let stream = active_live_stream(host, &url).ok_or("This stream is no longer on the page.")?;
    let source = live_source_for(host, &stream);
    let (_tx, stop) = watch::channel(false);
    let probed = live::probe_source(&source, &stop).await.map_err(|e| e.message())?;
    if let Some(id) = active_tab(host) {
        if let Some(tab) = host.tabs().tabs.iter_mut().find(|t| t.id == id) {
            if let Some(entry) = tab.live.iter_mut().find(|s| s.url == url) {
                entry.available_secs = probed.available_secs;
                entry.segment_count = probed.segment_count;
                entry.media_sequence = probed.media_sequence;
            }
        }
    }
    Ok(LiveProbeView {
        url: stream.url,
        is_live: probed.is_live,
        available_secs: probed.available_secs,
        segment_count: probed.segment_count,
    })
}

/// Probes a live HLS stream seen on the active tab for its exact available past seconds.
#[tauri::command]
pub async fn probe_live(url: String, app: AppHandle) -> Result<LiveProbeView, String> {
    probe_live_with(&app, url).await
}

async fn save_live_past_with(
    host: &impl BrowserHost,
    url: String,
    seconds: Option<f64>,
) -> Result<SavedLiveClipView, String> {
    let stream = active_live_stream(host, &url).ok_or("This stream is no longer on the page.")?;
    let joiner = host.joiner().ok_or("Saving live clips needs Chaya's ffmpeg.")?;
    let source = live_source_for(host, &stream);
    let window = match seconds {
        Some(s) if s.is_finite() && s > 0.0 => ClipWindow::Seconds(s),
        _ => ClipWindow::AllAvailable,
    };
    let folder = host.downloads_folder();
    let label = match window {
        ClipWindow::Seconds(s) => format_clip_label(s),
        ClipWindow::AllAvailable => "Live clip".to_string(),
    };
    let file_name = names::file_name(&stream.title, Some(&label), "mp4");
    let out_path = names::unique_path(&folder, &file_name, &HashSet::new());
    let (_tx, stop) = watch::channel(false);
    let saved = live::save_past_source(&source, window, &out_path, &joiner, &stop).await.map_err(|e| e.message())?;
    let clip_title = format!("{} ({})", stream.title, format_clip_label(saved.actual_secs));
    let task = host.add_own_download(&saved.path, clip_title, DownloadKind::Video);
    Ok(SavedLiveClipView {
        task: crate::TaskView::from(&task),
        actual_secs: saved.actual_secs,
        segments_saved: saved.segments_saved,
        segments_missed: saved.segments_missed,
    })
}

/// Saves the trailing `seconds` (or all available past video when `None`) of a live HLS stream on the active tab
/// as a playable MP4 in Downloads and registers it in the Library.
#[tauri::command]
pub async fn save_live_past(url: String, seconds: Option<f64>, app: AppHandle) -> Result<SavedLiveClipView, String> {
    save_live_past_with(&app, url, seconds).await
}

/// Puts `page` at `bounds` in one step: its place and size set apart, the page stood for a moment at its new place
/// with its old size, which showed while it followed a moving edge (a panel opening, the sidebar narrowing).
fn place(page: &Webview, bounds: Bounds) {
    let _ = page.set_bounds(Rect { position: position(bounds).into(), size: size(bounds).into() });
}

fn position(bounds: Bounds) -> LogicalPosition<f64> {
    LogicalPosition::new(bounds.x, bounds.y)
}

fn size(bounds: Bounds) -> LogicalSize<f64> {
    LogicalSize::new(bounds.width.max(1.0), bounds.height.max(1.0))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_page_gets_names_no_page_can_guess() {
        let (a, b) = (random_word(), random_word());
        assert_eq!(a.len(), 32);
        assert!(a.chars().all(|c| c.is_ascii_hexdigit()));
        assert_ne!(a, b);
    }

    #[test]
    fn a_page_showing_something_fullscreen_covers_the_window_and_the_others_keep_their_place() {
        let bar = Bounds { x: 0.0, y: 99.0, width: 1200.0, height: 700.0 };
        let window = Bounds { x: 0.0, y: 0.0, width: 1920.0, height: 1080.0 };
        assert_eq!(page_bounds(2, Some(2), bar, Some(window)), window);
        assert_eq!(page_bounds(1, Some(2), bar, Some(window)), bar, "another tab, hidden behind it");
        assert_eq!(page_bounds(2, None, bar, Some(window)), bar, "left fullscreen");
        assert_eq!(page_bounds(2, Some(2), bar, None), bar, "the window's size unknown");
    }

    #[test]
    fn the_tab_keys_pressed_in_a_page_go_to_the_window_and_no_other_key_does() {
        let ctrl = |key, shift| tab_key(key, true, shift, false);
        assert_eq!(ctrl(0x54, false).as_deref(), Some("new-tab"));
        assert_eq!(ctrl(0x57, false).as_deref(), Some("close-tab"));
        assert_eq!(ctrl(0x09, false).as_deref(), Some("next-tab"));
        assert_eq!(ctrl(0x09, true).as_deref(), Some("previous-tab"));
        assert_eq!(ctrl(0x31, false).as_deref(), Some("tab-1"));
        assert_eq!(ctrl(0x39, false).as_deref(), Some("tab-9"));
        assert_eq!(ctrl(0x4C, false).as_deref(), Some("address"));
        // The page's own: Ctrl+C, Ctrl+0 (its zoom), Ctrl+Shift+T, a W typed, and AltGr+W (Ctrl+Alt), which types.
        assert_eq!(ctrl(0x43, false), None);
        assert_eq!(ctrl(0x30, false), None);
        assert_eq!(ctrl(0x54, true), None);
        assert_eq!(tab_key(0x57, false, false, false), None);
        assert_eq!(tab_key(0x57, true, false, true), None);
    }

    #[test]
    fn the_detector_carries_this_pages_names_and_nothing_left_to_fill() {
        let script = detector("__chaya_key1", "nonce1");
        assert!(script.contains("'__chaya_key1'") && script.contains("'nonce1'"));
        assert!(!script.contains("__CHAYA_KEY__") && !script.contains("__CHAYA_NONCE__"));
    }

    use std::collections::{HashMap, HashSet};
    use std::sync::atomic::{AtomicU64, Ordering};

    use chaya_core::adblock::settings::Settings;
    use chaya_core::adblock::{public_suffix_site, Builder as AdBuilder};
    use chaya_core::chapters::Chapter;
    use chaya_core::download::manager::State as DownloadState;

    struct TestDir(PathBuf);

    impl TestDir {
        fn new(label: &str) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-browser-test-{label}-{}-{n}", std::process::id()));
            let _ = std::fs::remove_dir_all(&path);
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for TestDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    #[derive(Clone, Debug, PartialEq)]
    enum WebviewCall {
        Make { id: u64, url: String, bounds: Option<Bounds> },
        Navigate { id: u64, url: String },
        Show(u64),
        Hide(u64),
        Close(u64),
        Place { id: u64, bounds: Bounds },
        Eval { id: u64, script: String },
        Reload(u64),
        Ask { id: u64, call: String },
    }

    type MakePageHook = Box<dyn FnOnce(&FakeBrowserHost, u64) + Send>;

    struct FakeBrowserHost {
        tabs: Mutex<TabsInner>,
        blocker: Arc<AdBlocker>,
        pages: Mutex<HashSet<u64>>,
        page_urls: Mutex<HashMap<u64, String>>,
        make_page_error: Mutex<Option<String>>,
        on_make_page: Mutex<Option<MakePageHook>>,
        navigate_error: Mutex<Option<String>>,
        eval_error: Mutex<Option<String>>,
        reload_error: Mutex<Option<String>>,
        ask_answer: Mutex<Option<String>>,
        window_bounds: Mutex<Option<Bounds>>,
        window_is_fullscreen: Mutex<Option<bool>>,
        downloads_folder: PathBuf,
        downloads_joins: Mutex<bool>,
        joiner: Mutex<Option<Joiner>>,
        session_headers: Mutex<Vec<(String, String)>>,
        own_downloads: Mutex<Vec<(PathBuf, String, DownloadKind)>>,
        videos: Videos,
        next_task_id: AtomicU64,
        webview_calls: Mutex<Vec<WebviewCall>>,
        tabs_events: Mutex<Vec<TabsView>>,
        page_events: Mutex<Vec<(u64, PageEvent)>>,
        fullscreen_calls: Mutex<Vec<bool>>,
        queued_downloads: Mutex<Vec<NewDownload>>,
    }

    impl FakeBrowserHost {
        fn new(dir: &TestDir) -> Self {
            Self::with_blocker(dir, test_blocker(dir, &[]))
        }

        fn with_blocker(dir: &TestDir, blocker: Arc<AdBlocker>) -> Self {
            let downloads_folder = dir.0.join("downloads");
            std::fs::create_dir_all(&downloads_folder).unwrap();
            Self {
                tabs: Mutex::new(TabsInner {
                    tabs: Vec::new(),
                    active: None,
                    next: 1,
                    bounds: None,
                    store: Some(dir.0.join("tabs.json")),
                    fullscreen: None,
                }),
                blocker,
                pages: Mutex::new(HashSet::new()),
                page_urls: Mutex::new(HashMap::new()),
                make_page_error: Mutex::new(None),
                on_make_page: Mutex::new(None),
                navigate_error: Mutex::new(None),
                eval_error: Mutex::new(None),
                reload_error: Mutex::new(None),
                ask_answer: Mutex::new(None),
                window_bounds: Mutex::new(Some(Bounds { x: 0.0, y: 0.0, width: 1920.0, height: 1080.0 })),
                window_is_fullscreen: Mutex::new(Some(false)),
                downloads_folder,
                downloads_joins: Mutex::new(true),
                joiner: Mutex::new(None),
                session_headers: Mutex::new(Vec::new()),
                own_downloads: Mutex::new(Vec::new()),
                videos: Videos::in_folder(dir.0.join("videos")),
                next_task_id: AtomicU64::new(1),
                webview_calls: Mutex::new(Vec::new()),
                tabs_events: Mutex::new(Vec::new()),
                page_events: Mutex::new(Vec::new()),
                fullscreen_calls: Mutex::new(Vec::new()),
                queued_downloads: Mutex::new(Vec::new()),
            }
        }

        fn with_tabs(dir: &TestDir, tabs: Tabs, blocker: Arc<AdBlocker>) -> Self {
            let host = Self::with_blocker(dir, blocker);
            *crate::lock(&host.tabs) = crate::lock(&tabs.0).take_inner();
            host
        }

        fn make_task(&self, new: &NewDownload) -> Task {
            let id = self.next_task_id.fetch_add(1, Ordering::Relaxed);
            Task {
                id,
                title: new.title.clone(),
                page_url: new.page_url.clone(),
                lookup_from: new.lookup_from.clone(),
                choice: new.choice.clone(),
                kind: new.kind,
                path: new.folder.join(&new.file_name),
                source: new.source.clone(),
                thumbnail: new.thumbnail.clone(),
                group: new.group.clone(),
                state: DownloadState::Queued,
                done: 0,
                total: None,
                added: 0,
                ended: None,
                sound: new.sound.clone(),
                step: None,
                account: None,
                archive: None,
                subtitles: new.subtitles.clone(),
                deferred: None,
            }
        }

        fn take_webview_calls(&self) -> Vec<WebviewCall> {
            std::mem::take(&mut *crate::lock(&self.webview_calls))
        }

        fn take_fullscreen_calls(&self) -> Vec<bool> {
            std::mem::take(&mut *crate::lock(&self.fullscreen_calls))
        }

        fn take_tabs_events(&self) -> Vec<TabsView> {
            std::mem::take(&mut *crate::lock(&self.tabs_events))
        }

        fn take_page_events(&self) -> Vec<(u64, PageEvent)> {
            std::mem::take(&mut *crate::lock(&self.page_events))
        }
    }

    impl TabsInner {
        fn take_inner(&mut self) -> TabsInner {
            std::mem::take(self)
        }
    }

    impl BrowserHost for FakeBrowserHost {
        fn tabs(&self) -> MutexGuard<'_, TabsInner> {
            crate::lock(&self.tabs)
        }

        fn ad_blocker(&self) -> Arc<AdBlocker> {
            self.blocker.clone()
        }

        fn emit_tabs(&self, view: TabsView) {
            crate::lock(&self.tabs_events).push(view);
        }

        fn emit_page(&self, tab: u64, event: PageEvent) {
            crate::lock(&self.page_events).push((tab, event));
        }

        fn has_page(&self, id: u64) -> bool {
            crate::lock(&self.pages).contains(&id)
        }

        fn page_url(&self, id: u64) -> Option<String> {
            crate::lock(&self.page_urls).get(&id).cloned()
        }

        fn navigate_page(&self, id: u64, url: Url) -> Result<(), String> {
            crate::lock(&self.webview_calls).push(WebviewCall::Navigate { id, url: url.to_string() });
            if let Some(err) = crate::lock(&self.navigate_error).clone() {
                return Err(err);
            }
            crate::lock(&self.page_urls).insert(id, url.to_string());
            Ok(())
        }

        fn show_page(&self, id: u64) {
            if self.has_page(id) {
                crate::lock(&self.webview_calls).push(WebviewCall::Show(id));
            }
        }

        fn hide_page(&self, id: u64) {
            if self.has_page(id) {
                crate::lock(&self.webview_calls).push(WebviewCall::Hide(id));
            }
        }

        fn close_page(&self, id: u64) {
            if crate::lock(&self.pages).remove(&id) {
                crate::lock(&self.page_urls).remove(&id);
                crate::lock(&self.webview_calls).push(WebviewCall::Close(id));
            }
        }

        fn place_page(&self, id: u64, bounds: Bounds) {
            if self.has_page(id) {
                crate::lock(&self.webview_calls).push(WebviewCall::Place { id, bounds });
            }
        }

        fn eval_page(&self, id: u64, script: &str) -> Result<(), String> {
            crate::lock(&self.webview_calls).push(WebviewCall::Eval { id, script: script.to_string() });
            if let Some(err) = crate::lock(&self.eval_error).clone() {
                return Err(err);
            }
            Ok(())
        }

        fn reload_page(&self, id: u64) -> Result<(), String> {
            crate::lock(&self.webview_calls).push(WebviewCall::Reload(id));
            if let Some(err) = crate::lock(&self.reload_error).clone() {
                return Err(err);
            }
            Ok(())
        }

        fn make_page(&self, id: u64, url: &str, bounds: Option<Bounds>) -> Result<(), String> {
            crate::lock(&self.webview_calls).push(WebviewCall::Make { id, url: url.to_string(), bounds });
            let hook = crate::lock(&self.on_make_page).take();
            if let Some(hook) = hook {
                hook(self, id);
            }
            if let Some(err) = crate::lock(&self.make_page_error).clone() {
                return Err(err);
            }
            crate::lock(&self.pages).insert(id);
            crate::lock(&self.page_urls).insert(id, url.to_string());
            Ok(())
        }

        async fn ask_page(&self, id: u64, call: String) -> Option<String> {
            crate::lock(&self.webview_calls).push(WebviewCall::Ask { id, call });
            crate::lock(&self.ask_answer).clone()
        }

        fn window_bounds(&self) -> Option<Bounds> {
            *crate::lock(&self.window_bounds)
        }

        fn window_is_fullscreen(&self) -> Option<bool> {
            *crate::lock(&self.window_is_fullscreen)
        }

        fn set_window_fullscreen(&self, fullscreen: bool) {
            crate::lock(&self.fullscreen_calls).push(fullscreen);
            let mut slot = crate::lock(&self.window_is_fullscreen);
            if slot.is_some() {
                *slot = Some(fullscreen);
            }
        }

        fn downloads_folder(&self) -> PathBuf {
            self.downloads_folder.clone()
        }

        fn downloads_joins(&self) -> bool {
            *crate::lock(&self.downloads_joins)
        }

        fn joiner(&self) -> Option<Joiner> {
            crate::lock(&self.joiner).clone()
        }

        fn can_join(&self, _: &Format) -> bool {
            *crate::lock(&self.downloads_joins)
        }

        fn session_headers(&self, _: &str) -> Vec<(String, String)> {
            crate::lock(&self.session_headers).clone()
        }

        fn add_download(&self, new: NewDownload) -> Task {
            let task = self.make_task(&new);
            crate::lock(&self.queued_downloads).push(new);
            task
        }

        fn add_download_with_setup(&self, new: NewDownload, setup: impl FnOnce(u64)) -> Task {
            let task = self.make_task(&new);
            setup(task.id);
            crate::lock(&self.queued_downloads).push(new);
            task
        }

        fn add_own_download(&self, path: &Path, title: String, kind: DownloadKind) -> Task {
            let id = self.next_task_id.fetch_add(1, Ordering::Relaxed);
            let size = std::fs::metadata(path).map_or(0, |m| m.len());
            crate::lock(&self.own_downloads).push((path.to_path_buf(), title.clone(), kind));
            Task {
                id,
                title,
                page_url: String::new(),
                lookup_from: None,
                choice: "Video".into(),
                kind,
                path: path.to_path_buf(),
                source: Source::default(),
                thumbnail: None,
                group: None,
                state: DownloadState::Completed,
                done: size,
                total: Some(size),
                added: 0,
                ended: Some(0),
                sound: None,
                step: None,
                account: None,
                archive: None,
                subtitles: None,
                deferred: None,
            }
        }

        fn videos(&self) -> &Videos {
            &self.videos
        }
    }

    struct FakeStreamLookup {
        sign_in_dir: Option<PathBuf>,
        sign_in_calls: Mutex<Vec<String>>,
        stream_calls: Mutex<Vec<(String, String, bool)>>,
        result: Mutex<Result<Media, Failure>>,
    }

    impl FakeStreamLookup {
        fn ok(media: Media) -> Self {
            Self {
                sign_in_dir: None,
                sign_in_calls: Mutex::new(Vec::new()),
                stream_calls: Mutex::new(Vec::new()),
                result: Mutex::new(Ok(media)),
            }
        }

        fn err(failure: Failure) -> Self {
            Self {
                sign_in_dir: None,
                sign_in_calls: Mutex::new(Vec::new()),
                stream_calls: Mutex::new(Vec::new()),
                result: Mutex::new(Err(failure)),
            }
        }

        fn with_sign_in_dir(mut self, dir: PathBuf) -> Self {
            self.sign_in_dir = Some(dir);
            self
        }
    }

    impl StreamLookup for FakeStreamLookup {
        async fn stream_sign_in(&self, url: &str) -> Option<CookieFile> {
            crate::lock(&self.sign_in_calls).push(url.to_string());
            let dir = self.sign_in_dir.as_ref()?;
            let cookie = SessionCookie {
                name: "sid".into(),
                value: "secret".into(),
                domain: Some("cdn.example.com".into()),
                path: Some("/".into()),
                secure: true,
                http_only: true,
                expires: None,
            };
            CookieFile::write(dir, &[cookie], "cdn.example.com").ok().flatten()
        }

        async fn stream_media(
            &self,
            url: String,
            referer: String,
            cookies: Option<CookieFile>,
        ) -> Result<Media, Failure> {
            crate::lock(&self.stream_calls).push((url, referer, cookies.is_some()));
            crate::lock(&self.result).clone()
        }
    }

    fn test_blocker(dir: &TestDir, rules: &[&str]) -> Arc<AdBlocker> {
        let blocker = Arc::new(AdBlocker::new(Settings::open(dir.0.join("adblock.json")), public_suffix_site));
        if !rules.is_empty() {
            let mut builder = AdBuilder::new(public_suffix_site);
            builder.add_list(rules.iter().copied());
            blocker.use_engine(builder.build());
        }
        blocker
    }

    fn bar_bounds() -> Bounds {
        Bounds { x: 0.0, y: 99.0, width: 1200.0, height: 700.0 }
    }

    fn run_async<F: std::future::Future>(future: F) -> F::Output {
        tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(future)
    }

    fn sample_stream_media() -> Media {
        Media {
            title: "master".into(),
            page_url: Some("https://cdn.example.com/live/master.m3u8".into()),
            formats: vec![
                Format {
                    id: "v720".into(),
                    url: "https://cdn.example.com/live/720.m3u8".into(),
                    ext: Some("mp4".into()),
                    protocol: Some("m3u8_native".into()),
                    width: Some(1280),
                    height: Some(720),
                    video_codec: Some("avc1.64001f".into()),
                    audio_codec: Some("none".into()),
                    ..Format::default()
                },
                Format {
                    id: "a128".into(),
                    url: "https://cdn.example.com/live/audio.m3u8".into(),
                    ext: Some("m4a".into()),
                    protocol: Some("m3u8_native".into()),
                    video_codec: Some("none".into()),
                    audio_codec: Some("mp4a.40.2".into()),
                    audio_bitrate_kbps: Some(128.0),
                    ..Format::default()
                },
            ],
            chapters: vec![
                Chapter { start: 0, end: 30_000, title: "Intro".into() },
                Chapter { start: 30_000, end: 90_000, title: "Main".into() },
            ],
            ..Media::default()
        }
    }

    // --- Requirement 5: Tabs::open and tabs_changed ---

    #[test]
    fn tabs_open_recovers_from_malformed_json_and_filters_schemes_and_caps_at_max_tabs() {
        let dir = TestDir::new("tabs-open");
        let blocker = test_blocker(&dir, &[]);
        let store = dir.0.join("tabs.json");

        // Malformed JSON falls back to empty state with next = 1.
        std::fs::write(&store, b"{not valid json").unwrap();
        let malformed = Tabs::open(store.clone(), &blocker);
        let inner = crate::lock(&malformed.0);
        assert!(inner.tabs.is_empty());
        assert_eq!(inner.active, None);
        assert_eq!(inner.next, 1);
        drop(inner);

        // Mix of disallowed schemes, about:blank, invalid URLs, and > MAX_TABS valid URLs.
        let mut kept = vec![
            Kept { url: "file:///etc/passwd".into(), title: "File".into() },
            Kept { url: "javascript:alert(1)".into(), title: "JS".into() },
            Kept { url: "about:blank".into(), title: "Blank".into() },
            Kept { url: "not a url".into(), title: "Bad".into() },
        ];
        for i in 1..=(MAX_TABS + 3) {
            kept.push(Kept { url: format!("https://example.com/{i}"), title: format!("Tab {i}") });
        }
        std::fs::write(&store, serde_json::to_vec(&kept).unwrap()).unwrap();

        let opened = Tabs::open(store, &blocker);
        let inner = crate::lock(&opened.0);
        assert_eq!(inner.tabs.len(), MAX_TABS);
        assert_eq!(inner.active, None);
        assert_eq!(inner.next, MAX_TABS as u64 + 1);
        for (idx, tab) in inner.tabs.iter().enumerate() {
            assert_eq!(tab.id, idx as u64 + 1);
            assert_eq!(tab.url, format!("https://example.com/{}", idx + 1));
            assert_eq!(tab.title, format!("Tab {}", idx + 1));
            assert!(!tab.opened);
        }
    }

    #[test]
    fn tabs_changed_filters_empty_and_about_urls_and_writes_atomically() {
        let dir = TestDir::new("tabs-changed");
        let host = FakeBrowserHost::new(&dir);
        let store = dir.0.join("tabs.json");
        let saving = store.with_extension("json.saving");
        {
            let mut inner = host.tabs();
            inner.tabs.push(Tab::new(1, "https://example.com/one".into(), "One".into(), &host.blocker));
            inner.tabs.push(Tab::new(2, "".into(), "Empty".into(), &host.blocker));
            inner.tabs.push(Tab::new(3, "about:blank".into(), "Blank".into(), &host.blocker));
            inner.tabs.push(Tab::new(4, "http://example.org/two".into(), "Two".into(), &host.blocker));
            inner.active = Some(1);
        }

        tabs_changed(&host);

        let events = host.take_tabs_events();
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].active, Some(1));
        assert_eq!(events[0].tabs.len(), 4);

        assert!(store.exists(), "tabs.json should be written");
        assert!(!saving.exists(), ".json.saving temp file should be renamed away");
        let persisted: Vec<Kept> = serde_json::from_slice(&std::fs::read(&store).unwrap()).unwrap();
        assert_eq!(persisted.len(), 2);
        assert_eq!(persisted[0].url, "https://example.com/one");
        assert_eq!(persisted[0].title, "One");
        assert_eq!(persisted[1].url, "http://example.org/two");
        assert_eq!(persisted[1].title, "Two");
    }

    // --- Requirement 6: Navigation guards, tab lifecycle, rollback, neighbor selection ---

    #[test]
    fn open_page_enforces_scheme_and_sign_in_guards_and_routes_in_place_or_new_tab() {
        let dir = TestDir::new("open-page");
        let host = FakeBrowserHost::new(&dir);
        let bounds = bar_bounds();

        // Media links are looked up, not opened unless sign_in = Some(true).
        let yt = "https://www.youtube.com/watch?v=dQw4w9WgXcQ".to_string();
        assert_eq!(open_page_with(&host, yt.clone(), bounds, None, None), Err("This is looked up, not opened.".into()));
        assert!(list_tabs_with(&host).tabs.is_empty());

        // With sign_in = Some(true), the media link opens in a new tab.
        let opened = open_page_with(&host, yt.clone(), bounds, Some(true), None).unwrap();
        assert_eq!(opened, yt);
        assert_eq!(list_tabs_with(&host).tabs.len(), 1);
        assert_eq!(list_tabs_with(&host).active, Some(1));

        // Empty input is rejected before creating a tab.
        assert_eq!(
            open_page_with(&host, "   ".into(), bounds, None, None),
            Err("This is looked up, not opened.".into())
        );

        // Non-web schemes typed into the bar are never opened directly; they fall back to a web search.
        let searched = open_page_with(&host, "file:///C:/secret.txt".into(), bounds, None, Some(false)).unwrap();
        assert!(searched.starts_with("https://www.google.com/search?q="));
        assert!(!searched.starts_with("file:"));
        let js_searched = open_page_with(&host, "javascript:alert(1)".into(), bounds, None, Some(false)).unwrap();
        assert!(js_searched.starts_with("https://www.google.com/search?q="));
        assert!(!js_searched.starts_with("javascript:"));

        // Navigating with an active tab and new_tab != true navigates in-place and shows the page.
        host.take_webview_calls();
        let in_place = open_page_with(&host, "https://example.com/docs".into(), bounds, None, Some(false)).unwrap();
        assert_eq!(in_place, "https://example.com/docs");
        assert_eq!(list_tabs_with(&host).tabs.len(), 1);
        assert_eq!(
            host.take_webview_calls(),
            vec![WebviewCall::Navigate { id: 1, url: "https://example.com/docs".into() }, WebviewCall::Show(1),]
        );

        // With new_tab = Some(true), opens a second tab beside the active one.
        let second = open_page_with(&host, "https://example.org/".into(), bounds, None, Some(true)).unwrap();
        assert_eq!(second, "https://example.org/");
        let view = list_tabs_with(&host);
        assert_eq!(view.tabs.len(), 2);
        assert_eq!(view.active, Some(2));
    }

    #[test]
    fn open_blocked_validates_scheme_and_routes_popup_vs_redirect() {
        let dir = TestDir::new("open-blocked");
        let host = FakeBrowserHost::new(&dir);
        let bounds = bar_bounds();

        open_page_with(&host, "https://example.com/start".into(), bounds, None, None).unwrap();

        // Invalid URL and non-web schemes are refused.
        assert_eq!(
            open_blocked_with(&host, 1, "not a url".into(), false),
            Err("This isn't an address Chaya can open.".into())
        );
        assert_eq!(
            open_blocked_with(&host, 1, "file:///etc/passwd".into(), false),
            Err("Chaya opens only web pages.".into())
        );

        // Redirect on a closed/nonexistent tab is refused.
        assert_eq!(
            open_blocked_with(&host, 99, "https://example.com/next".into(), false),
            Err("This tab is closed.".into())
        );

        // Redirect on an open tab navigates that tab in place.
        host.take_webview_calls();
        open_blocked_with(&host, 1, "https://example.com/redirect".into(), false).unwrap();
        assert_eq!(
            host.take_webview_calls(),
            vec![WebviewCall::Navigate { id: 1, url: "https://example.com/redirect".into() }]
        );

        // Popup opens a new tab.
        open_blocked_with(&host, 1, "https://popup.example.com/".into(), true).unwrap();
        let view = list_tabs_with(&host);
        assert_eq!(view.tabs.len(), 2);
        assert_eq!(view.active, Some(2));
        assert_eq!(view.tabs[1].url, "https://popup.example.com/");
    }

    #[test]
    fn new_tab_at_places_beside_active_or_at_end_from_home_and_enforces_max_tabs() {
        let dir = TestDir::new("new-tab-at");
        let host = FakeBrowserHost::new(&dir);

        let t1 = new_tab_at(&host, Url::parse("https://example.com/1").unwrap()).unwrap();
        let t2 = new_tab_at(&host, Url::parse("https://example.com/2").unwrap()).unwrap();
        switch_tab_with(&host, t1, bar_bounds()).unwrap();

        // Active is t1 (index 0): new tab inserts at index 1, between t1 and t2.
        let t3 = new_tab_at(&host, Url::parse("https://example.com/3").unwrap()).unwrap();
        let ids: Vec<u64> = list_tabs_with(&host).tabs.iter().map(|t| t.id).collect();
        assert_eq!(ids, vec![t1, t3, t2]);

        // From home (active = None), new tab inserts at the end.
        go_home_with(&host);
        let t4 = new_tab_at(&host, Url::parse("https://example.com/4").unwrap()).unwrap();
        let ids: Vec<u64> = list_tabs_with(&host).tabs.iter().map(|t| t.id).collect();
        assert_eq!(ids, vec![t1, t3, t2, t4]);

        // Fill up to MAX_TABS, then the next one fails.
        for i in 5..=MAX_TABS {
            new_tab_at(&host, Url::parse(&format!("https://example.com/{i}")).unwrap()).unwrap();
        }
        assert_eq!(
            new_tab_at(&host, Url::parse("https://example.com/overflow").unwrap()),
            Err(format!("{MAX_TABS} tabs are open. Close one to open another."))
        );
    }

    #[test]
    fn show_tab_rolls_back_opened_on_make_page_error_and_reuses_opened_page() {
        let dir = TestDir::new("show-tab-rollback");
        let blocker = test_blocker(&dir, &[]);
        let store = dir.0.join("tabs.json");
        std::fs::write(
            &store,
            serde_json::to_vec(&vec![
                Kept { url: "https://example.com/one".into(), title: "One".into() },
                Kept { url: "https://example.com/two".into(), title: "Two".into() },
            ])
            .unwrap(),
        )
        .unwrap();
        let host = FakeBrowserHost::with_tabs(&dir, Tabs::open(store, &blocker), blocker);

        // First tab succeeds.
        switch_tab_with(&host, 1, bar_bounds()).unwrap();
        assert!(host.tabs().tabs[0].opened);

        // Second tab fails in make_page: tab.opened must roll back to false.
        *crate::lock(&host.make_page_error) = Some("The page couldn't be opened.".into());
        host.take_webview_calls();
        host.take_tabs_events();
        let err = switch_tab_with(&host, 2, bar_bounds()).unwrap_err();
        assert_eq!(err, "The page couldn't be opened.");
        assert!(!host.tabs().tabs[1].opened, "tab.opened must roll back to false on make_page error");
        assert_eq!(host.take_tabs_events().len(), 1, "rollback calls update_tab -> tabs_changed");
        assert!(host.take_webview_calls().contains(&WebviewCall::Hide(1)));

        // Switching back to already-opened tab 1 places and shows without calling make_page again.
        *crate::lock(&host.make_page_error) = None;
        let new_bounds = Bounds { x: 10.0, y: 80.0, width: 1000.0, height: 600.0 };
        switch_tab_with(&host, 1, new_bounds).unwrap();
        assert_eq!(
            host.take_webview_calls(),
            vec![WebviewCall::Place { id: 1, bounds: new_bounds }, WebviewCall::Show(1)]
        );
    }

    #[test]
    fn close_tab_selects_right_neighbor_then_last_then_home_and_ignores_inactive() {
        let dir = TestDir::new("close-tab");
        let host = FakeBrowserHost::new(&dir);
        let t1 = new_tab_at(&host, Url::parse("https://example.com/1").unwrap()).unwrap();
        let t2 = new_tab_at(&host, Url::parse("https://example.com/2").unwrap()).unwrap();
        let t3 = new_tab_at(&host, Url::parse("https://example.com/3").unwrap()).unwrap();
        // Order: [t1, t2, t3], active = t3.
        switch_tab_with(&host, t1, bar_bounds()).unwrap();

        // Closing an inactive tab (t2) leaves active = t1.
        close_tab_with(&host, t2).unwrap();
        assert_eq!(list_tabs_with(&host).active, Some(t1));
        assert_eq!(list_tabs_with(&host).tabs.iter().map(|t| t.id).collect::<Vec<_>>(), vec![t1, t3]);

        // Add t4 beside t1 -> [t1, t4, t3], active = t4. Close t4 -> selects right neighbor t3.
        let t4 = new_tab_at(&host, Url::parse("https://example.com/4").unwrap()).unwrap();
        assert_eq!(list_tabs_with(&host).tabs.iter().map(|t| t.id).collect::<Vec<_>>(), vec![t1, t4, t3]);
        close_tab_with(&host, t4).unwrap();
        assert_eq!(list_tabs_with(&host).active, Some(t3));

        // Close rightmost active tab t3 -> falls back to last remaining tab t1.
        close_tab_with(&host, t3).unwrap();
        assert_eq!(list_tabs_with(&host).active, Some(t1));

        // Close last tab t1 -> goes home (active = None).
        close_tab_with(&host, t1).unwrap();
        assert_eq!(list_tabs_with(&host).active, None);
        assert!(list_tabs_with(&host).tabs.is_empty());

        // Closing a nonexistent tab is a no-op.
        close_tab_with(&host, 999).unwrap();
    }

    #[test]
    fn go_home_show_page_page_action_and_page_download_delegate_cleanly() {
        let dir = TestDir::new("home-actions");
        let host = FakeBrowserHost::new(&dir);

        // No active page -> page_action errors.
        assert_eq!(page_action_with(&host, "reload".into()), Err("No page is open.".into()));

        let t1 = new_tab_at(&host, Url::parse("https://example.com/video").unwrap()).unwrap();
        update_tab(&host, t1, |t| t.title = "My Video".into());
        host.take_webview_calls();

        show_page_with(&host, false);
        show_page_with(&host, true);
        page_action_with(&host, "back".into()).unwrap();
        page_action_with(&host, "forward".into()).unwrap();
        page_action_with(&host, "reload".into()).unwrap();
        page_action_with(&host, "stop".into()).unwrap();
        assert_eq!(page_action_with(&host, "bogus".into()), Err("Unknown action: bogus".into()));

        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Hide(t1),
                WebviewCall::Show(t1),
                WebviewCall::Eval { id: t1, script: "history.back()".into() },
                WebviewCall::Eval { id: t1, script: "history.forward()".into() },
                WebviewCall::Reload(t1),
                WebviewCall::Eval { id: t1, script: "window.stop()".into() },
            ]
        );

        // Media download is intercepted by Chaya (returns false) and emits PageEvent::Saving.
        assert!(!page_download_with(&host, Some(t1), "https://example.com/clip.mp4", "https://example.com/video"));
        assert_eq!(crate::lock(&host.queued_downloads).len(), 1);
        assert_eq!(host.take_page_events(), vec![(t1, PageEvent::Saving { name: "clip.mp4".into() })]);
        // Non-media download is left to the browser (returns true).
        assert!(page_download_with(&host, Some(t1), "https://example.com/readme.pdf", "https://example.com/video"));

        // go_home hides the active tab and clears active while keeping tabs open.
        host.take_webview_calls();
        go_home_with(&host);
        assert_eq!(list_tabs_with(&host).active, None);
        assert_eq!(list_tabs_with(&host).tabs.len(), 1);
        assert_eq!(host.take_webview_calls(), vec![WebviewCall::Hide(t1)]);
    }

    // --- Requirement 7: page_fullscreen, leave_fullscreen, and place_page ---

    #[test]
    fn page_fullscreen_enforces_active_tab_captures_window_was_and_restores_on_exit() {
        let dir = TestDir::new("fullscreen");
        let host = FakeBrowserHost::new(&dir);
        let bar = bar_bounds();
        let window = Bounds { x: 0.0, y: 0.0, width: 1920.0, height: 1080.0 };

        let t1 = new_tab_at(&host, Url::parse("https://example.com/1").unwrap()).unwrap();
        let t2 = new_tab_at(&host, Url::parse("https://example.com/2").unwrap()).unwrap();
        switch_tab_with(&host, t1, bar).unwrap();
        host.take_webview_calls();
        host.take_fullscreen_calls();

        // Inactive tab t2 cannot take fullscreen.
        page_fullscreen_with(&host, t2, true);
        assert!(host.tabs().fullscreen.is_none());
        assert!(host.take_fullscreen_calls().is_empty());

        // Active tab t1 enters fullscreen when window was not fullscreen.
        page_fullscreen_with(&host, t1, true);
        {
            let inner = host.tabs();
            let fs = inner.fullscreen.as_ref().expect("fullscreen should be active");
            assert_eq!(fs.tab, t1);
            assert!(!fs.window_was);
        }
        assert_eq!(host.take_fullscreen_calls(), vec![true]);
        assert_eq!(host.take_webview_calls(), vec![WebviewCall::Place { id: t1, bounds: window }]);

        // Repeated on=true keeps original window_was = false (get_or_insert).
        page_fullscreen_with(&host, t1, true);
        assert!(!host.tabs().fullscreen.as_ref().unwrap().window_was);
        host.take_webview_calls();
        host.take_fullscreen_calls();

        // place_page while fullscreen keeps fullscreen tab at window bounds and other open tab at bar bounds.
        let resized = Bounds { x: 0.0, y: 120.0, width: 1400.0, height: 800.0 };
        place_page_with(&host, resized);
        assert_eq!(
            host.take_webview_calls(),
            vec![WebviewCall::Place { id: t1, bounds: window }, WebviewCall::Place { id: t2, bounds: resized },]
        );

        // Non-fullscreen tab calling on=false does nothing.
        page_fullscreen_with(&host, t2, false);
        assert!(host.tabs().fullscreen.is_some());

        // Fullscreen tab calling on=false restores window fullscreen=false, exits DOM fullscreen, restores bounds.
        page_fullscreen_with(&host, t1, false);
        assert!(host.tabs().fullscreen.is_none());
        assert_eq!(host.take_fullscreen_calls(), vec![false]);
        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Eval { id: t1, script: "document.fullscreenElement && document.exitFullscreen()".into() },
                WebviewCall::Place { id: t1, bounds: resized },
            ]
        );
    }

    #[test]
    fn leave_fullscreen_preserves_prior_window_fullscreen_and_triggers_on_switch_close_and_home() {
        let dir = TestDir::new("fullscreen-transitions");
        let host = FakeBrowserHost::new(&dir);
        let bar = bar_bounds();

        let t1 = new_tab_at(&host, Url::parse("https://example.com/1").unwrap()).unwrap();
        let t2 = new_tab_at(&host, Url::parse("https://example.com/2").unwrap()).unwrap();
        switch_tab_with(&host, t1, bar).unwrap();

        // Case 1: Window was already fullscreen -> leaving does NOT call set_window_fullscreen(false).
        *crate::lock(&host.window_is_fullscreen) = Some(true);
        page_fullscreen_with(&host, t1, true);
        assert!(host.tabs().fullscreen.as_ref().unwrap().window_was);
        host.take_fullscreen_calls();
        host.take_webview_calls();

        // Switching to t2 leaves fullscreen on t1 without clearing window fullscreen.
        switch_tab_with(&host, t2, bar).unwrap();
        assert!(host.tabs().fullscreen.is_none());
        assert!(host.take_fullscreen_calls().is_empty(), "window_was=true must not exit window fullscreen");
        let calls = host.take_webview_calls();
        assert!(calls.contains(&WebviewCall::Eval {
            id: t1,
            script: "document.fullscreenElement && document.exitFullscreen()".into(),
        }));
        assert!(calls.contains(&WebviewCall::Place { id: t1, bounds: bar }));

        // Case 2: Window was not fullscreen; go_home leaves fullscreen and restores window.
        *crate::lock(&host.window_is_fullscreen) = Some(false);
        page_fullscreen_with(&host, t2, true);
        host.take_fullscreen_calls();
        go_home_with(&host);
        assert!(host.tabs().fullscreen.is_none());
        assert_eq!(host.take_fullscreen_calls(), vec![false]);

        // Case 3: Closing the fullscreen tab leaves fullscreen and restores window.
        switch_tab_with(&host, t2, bar).unwrap();
        page_fullscreen_with(&host, t2, true);
        host.take_fullscreen_calls();
        close_tab_with(&host, t2).unwrap();
        assert!(host.tabs().fullscreen.is_none());
        assert_eq!(host.take_fullscreen_calls(), vec![false]);
    }

    // --- Requirement 8: page_media, look_up_found, download_found, save_found ---

    #[test]
    fn page_media_enforces_2mib_cap_filters_ads_and_stores_found_items() {
        let dir = TestDir::new("page-media");
        let blocker = test_blocker(&dir, &["||ads.example.com^"]);
        let host = FakeBrowserHost::with_blocker(&dir, blocker);

        // No active page -> error.
        assert_eq!(run_async(page_media_with(&host)).err(), Some("No page is open.".into()));

        let t1 = new_tab_at(&host, Url::parse("https://watch.example.com/show").unwrap()).unwrap();
        host.tabs().tabs[0].blocker.begin_page("https://watch.example.com/show");

        // Over-2-MiB JSON is rejected and treated as an empty report.
        let huge = format!(
            r#"{{"items":[{{"url":"https://cdn.example.com/a.mp4","how":"video","kind":"file"}}],"meta":{{"title":"{}"}}}}"#,
            "x".repeat(2 * 1024 * 1024)
        );
        assert!(huge.len() > 2 * 1024 * 1024);
        *crate::lock(&host.ask_answer) = Some(huge);
        let empty = run_async(page_media_with(&host)).unwrap();
        assert!(empty.items.is_empty());
        assert!(host.tabs().tabs[0].found.is_empty());

        // Normal report: ad-blocked media is stripped by blocker.retain_unblocked; stream + video kept.
        let report_json = serde_json::json!({
            "items": [
                { "url": "https://ads.example.com/preroll.mp4", "how": "video", "kind": "file" },
                { "url": "https://cdn.example.com/live/master.m3u8", "how": "fetch", "kind": "hls" },
                { "url": "https://cdn.example.com/clip.mp4", "how": "video", "kind": "file" }
            ],
            "meta": { "title": "Evening Show" }
        })
        .to_string();
        *crate::lock(&host.ask_answer) = Some(report_json);

        let media = run_async(page_media_with(&host)).unwrap();
        assert_eq!(media.url, "https://watch.example.com/show");
        let urls: Vec<&str> = media.items.iter().map(|i| i.url.as_str()).collect();
        assert!(!urls.contains(&"https://ads.example.com/preroll.mp4"), "ad-blocked media must be filtered");
        assert!(urls.contains(&"https://cdn.example.com/live/master.m3u8"));
        assert!(urls.contains(&"https://cdn.example.com/clip.mp4"));

        let stream_view = media.items.iter().find(|i| i.url.ends_with("master.m3u8")).unwrap();
        assert!(stream_view.savable);
        assert!(stream_view.qualities);
        let file_view = media.items.iter().find(|i| i.url.ends_with("clip.mp4")).unwrap();
        assert!(file_view.savable);
        assert!(!file_view.qualities);
        assert_eq!(host.tabs().tabs.iter().find(|t| t.id == t1).unwrap().found.len(), 2);
    }

    #[test]
    fn look_up_found_enforces_active_tab_stream_allowlist_and_maps_results() {
        let dir = TestDir::new("look-up-found");
        let host = FakeBrowserHost::new(&dir);
        let t1 = new_tab_at(&host, Url::parse("https://watch.example.com/1").unwrap()).unwrap();
        let t2 = new_tab_at(&host, Url::parse("https://watch.example.com/2").unwrap()).unwrap();

        let stream_url = "https://cdn.example.com/live/master.m3u8".to_string();
        let video_url = "https://cdn.example.com/clip.mp4".to_string();
        {
            let mut inner = host.tabs();
            let tab1 = inner.tabs.iter_mut().find(|t| t.id == t1).unwrap();
            tab1.found.push(Found {
                url: stream_url.clone(),
                kind: FoundKind::Stream,
                name: "Evening Show".into(),
                host: "cdn.example.com".into(),
                main: true,
                ad: false,
                referer: "https://watch.example.com/1".into(),
            });
            tab1.found.push(Found {
                url: video_url.clone(),
                kind: FoundKind::Video,
                name: "Clip".into(),
                host: "cdn.example.com".into(),
                main: false,
                ad: false,
                referer: "https://watch.example.com/1".into(),
            });
        }

        // Active tab is t2, so t1's stream is rejected by active-tab allowlist.
        let runner = FakeStreamLookup::ok(sample_stream_media()).with_sign_in_dir(dir.0.join("sign-in"));
        let denied = run_async(look_up_found_with(&host, &runner, stream_url.clone())).unwrap();
        assert_eq!(denied, Lookup::failed(FailureKind::Unsupported));
        assert!(crate::lock(&runner.stream_calls).is_empty());

        // Switch to t1: non-stream URL is still rejected; stream URL succeeds and uses item.name as title.
        switch_tab_with(&host, t1, bar_bounds()).unwrap();
        let non_stream = run_async(look_up_found_with(&host, &runner, video_url)).unwrap();
        assert_eq!(non_stream, Lookup::failed(FailureKind::Unsupported));

        let ok = run_async(look_up_found_with(&host, &runner, stream_url.clone())).unwrap();
        match ok {
            Lookup::Found(found) => {
                assert_eq!(found.title, "Evening Show");
                assert!(found.choices.iter().any(|c| c.label == "720p"));
                assert!(found.choices.iter().any(|c| c.label == "Audio only"));
            }
            other => panic!("expected Lookup::Found, got {other:?}"),
        }
        assert_eq!(*crate::lock(&runner.sign_in_calls), vec![stream_url.clone()]);
        assert_eq!(
            *crate::lock(&runner.stream_calls),
            vec![(stream_url.clone(), "https://watch.example.com/1".into(), true)]
        );

        // Failure from StreamLookup maps to Lookup::Failed.
        let failing = FakeStreamLookup::err(Failure::new(FailureKind::Network, "offline"));
        let failed = run_async(look_up_found_with(&host, &failing, stream_url)).unwrap();
        assert!(matches!(failed, Lookup::Failed { reason: FailureKind::Network, .. }));
        let _ = t2;
    }

    #[test]
    fn download_found_sets_session_flags_and_attaches_chapters_and_pipeline_for_video() {
        let dir = TestDir::new("download-found");
        let host = FakeBrowserHost::new(&dir);
        let t1 = new_tab_at(&host, Url::parse("https://watch.example.com/show").unwrap()).unwrap();
        let stream_url = "https://cdn.example.com/live/master.m3u8".to_string();
        {
            let mut inner = host.tabs();
            inner.tabs.iter_mut().find(|t| t.id == t1).unwrap().found.push(Found {
                url: stream_url.clone(),
                kind: FoundKind::Stream,
                name: "Evening Show".into(),
                host: "cdn.example.com".into(),
                main: true,
                ad: false,
                referer: "https://watch.example.com/show".into(),
            });
        }

        let runner = FakeStreamLookup::ok(sample_stream_media());

        // Unknown URL is rejected by allowlist.
        assert_eq!(
            run_async(download_found_with(
                &host,
                &runner,
                "https://cdn.example.com/other.m3u8".into(),
                "720p".into(),
                None,
            )),
            Err("This is no longer on the page.".into())
        );

        // Video choice ("720p") joins video + sound: both source.session and sound.session must be true,
        // and add_with_setup attaches chapters + subtitle pipeline to Videos.
        let sub_plan = crate::pipeline::SubtitlePlanInput { make_subtitles: true, target_language: Some("es".into()) };
        let views =
            run_async(download_found_with(&host, &runner, stream_url.clone(), "720p".into(), Some(sub_plan))).unwrap();
        assert_eq!(views.len(), 1);
        let video_id = views[0].id;
        assert_eq!(views[0].kind, DownloadKind::Video);
        {
            let queued = crate::lock(&host.queued_downloads);
            assert_eq!(queued.len(), 1);
            assert!(queued[0].source.session, "video source must set session = true");
            let sound = queued[0].sound.as_ref().expect("720p joined plan should include sound track");
            assert!(sound.session, "joined sound track must set session = true");
        }
        let saved_video = host.videos.load_metadata(video_id);
        assert_eq!(saved_video.chapters.len(), 2);
        let saved_pipeline = saved_video.pipeline.expect("video pipeline should be attached");
        assert!(saved_pipeline.make_subtitles);
        assert_eq!(saved_pipeline.target_language.as_deref(), Some("es"));

        // Audio-only choice sets source.session = true and does NOT attach chapters or subtitle pipeline.
        let audio_views = run_async(download_found_with(
            &host,
            &runner,
            stream_url,
            "Audio only".into(),
            Some(crate::pipeline::SubtitlePlanInput { make_subtitles: true, target_language: None }),
        ))
        .unwrap();
        assert_eq!(audio_views.len(), 1);
        let audio_id = audio_views[0].id;
        assert_eq!(audio_views[0].kind, DownloadKind::Audio);
        assert!(crate::lock(&host.queued_downloads)[1].source.session);
        let saved_audio = host.videos.load_metadata(audio_id);
        assert!(saved_audio.chapters.is_empty());
        assert!(saved_audio.pipeline.is_none());
    }

    #[test]
    fn save_found_enforces_active_tab_allowlist_and_queues_savable_media() {
        let dir = TestDir::new("save-found");
        let host = FakeBrowserHost::new(&dir);
        let t1 = new_tab_at(&host, Url::parse("https://watch.example.com/1").unwrap()).unwrap();
        let t2 = new_tab_at(&host, Url::parse("https://watch.example.com/2").unwrap()).unwrap();

        let video_url = "https://cdn.example.com/clip.mp4".to_string();
        let dash_url = "https://cdn.example.com/manifest.mpd".to_string();
        {
            let mut inner = host.tabs();
            let tab1 = inner.tabs.iter_mut().find(|t| t.id == t1).unwrap();
            tab1.found.push(Found {
                url: video_url.clone(),
                kind: FoundKind::Video,
                name: "Clip".into(),
                host: "cdn.example.com".into(),
                main: true,
                ad: false,
                referer: "https://watch.example.com/1".into(),
            });
            tab1.found.push(Found {
                url: dash_url.clone(),
                kind: FoundKind::Dash,
                name: "Dash Stream".into(),
                host: "cdn.example.com".into(),
                main: false,
                ad: false,
                referer: "https://watch.example.com/1".into(),
            });
        }

        // Active tab is t2 -> t1's item is rejected.
        assert_eq!(save_found_with(&host, video_url.clone()), Err("This is no longer on the page.".into()));

        // Switch to t1 -> savable video queues download; unsavable DASH stream returns error.
        switch_tab_with(&host, t1, bar_bounds()).unwrap();
        let saved = save_found_with(&host, video_url).unwrap();
        assert_eq!(saved.len(), 1);
        assert_eq!(saved[0].title, "Clip");
        assert_eq!(crate::lock(&host.queued_downloads).len(), 1);

        assert_eq!(save_found_with(&host, dash_url), Err("Chaya can't save this yet.".into()));
        let _ = t2;
    }

    #[test]
    fn page_media_exposes_live_streams_and_filters_ad_blocked_live_urls() {
        let dir = TestDir::new("page-media-live");
        let blocker = test_blocker(&dir, &["||ads-network.test^"]);
        let host = FakeBrowserHost::with_blocker(&dir, blocker);
        let tab = new_tab_at(&host, Url::parse("https://live.example.com/coast").unwrap()).unwrap();
        {
            let mut inner = host.tabs();
            let t = inner.tabs.iter_mut().find(|t| t.id == tab).unwrap();
            t.title = "Coastal Weather Cam".into();
            t.blocker.begin_page("https://live.example.com/coast");
        }
        *crate::lock(&host.ask_answer) = Some(
            serde_json::json!({
                "items": [
                    { "url": "https://cdn.example.com/live.m3u8", "how": "fetch", "kind": "hls", "type": "application/vnd.apple.mpegurl", "frame": "" }
                ],
                "live": [
                    { "url": "https://cdn.example.com/live.m3u8", "availableSecs": 192.0, "segmentCount": 32, "mediaSequence": 40, "frame": "" },
                    { "url": "https://ads-network.test/ad.m3u8", "availableSecs": 30.0, "segmentCount": 5, "mediaSequence": 1, "frame": "" }
                ],
                "meta": { "title": "Coastal Weather Cam", "ogTitle": "", "siteName": "", "heading": "", "players": [] }
            })
            .to_string(),
        );

        let media = tauri::async_runtime::block_on(page_media_with(&host)).unwrap();
        assert_eq!(media.live.len(), 1, "ad-blocked live playlist must be stripped");
        assert_eq!(media.live[0].url, "https://cdn.example.com/live.m3u8");
        assert_eq!(media.live[0].available_secs, 192.0);
        assert_eq!(media.live[0].segment_count, 32);
        assert!(media.live[0].savable);
    }

    #[test]
    fn save_live_past_and_probe_live_reject_unseen_urls() {
        let dir = TestDir::new("live-unseen");
        let host = FakeBrowserHost::new(&dir);
        let _tab = new_tab_at(&host, Url::parse("https://live.example.com/coast").unwrap()).unwrap();

        let probe_err =
            tauri::async_runtime::block_on(probe_live_with(&host, "https://evil.example/other.m3u8".into()))
                .unwrap_err();
        assert!(probe_err.contains("no longer on the page"), "got: {probe_err}");

        let save_err = tauri::async_runtime::block_on(save_live_past_with(
            &host,
            "https://evil.example/other.m3u8".into(),
            Some(30.0),
        ))
        .err()
        .expect("unseen URL must fail");
        assert!(save_err.contains("no longer on the page"), "got: {save_err}");
    }

    #[test]
    fn kept_tab_shown_is_placed_at_newer_bounds_received_during_make_page() {
        let dir = TestDir::new("kept-tab-bounds-race");
        let blocker = test_blocker(&dir, &[]);
        let store = dir.0.join("tabs.json");
        std::fs::write(
            &store,
            serde_json::to_vec(&vec![Kept { url: "https://example.com/kept".into(), title: "Kept".into() }]).unwrap(),
        )
        .unwrap();
        let host = FakeBrowserHost::with_tabs(&dir, Tabs::open(store, &blocker), blocker);
        let stale = Bounds { x: 232.0, y: 96.0, width: 1048.0, height: 700.0 };
        let settled = Bounds { x: 64.0, y: 96.0, width: 1216.0, height: 700.0 };

        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, _| {
            place_page_with(host, settled);
        }));

        switch_tab_with(&host, 1, stale).unwrap();

        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Make { id: 1, url: "https://example.com/kept".into(), bounds: Some(stale) },
                WebviewCall::Place { id: 1, bounds: settled },
            ]
        );
    }

    #[test]
    fn new_tab_from_open_page_is_placed_at_newer_bounds_received_during_make_page() {
        let dir = TestDir::new("open-page-bounds-race");
        let host = FakeBrowserHost::new(&dir);
        let stale = Bounds { x: 232.0, y: 96.0, width: 1048.0, height: 700.0 };
        let settled = Bounds { x: 64.0, y: 96.0, width: 1216.0, height: 700.0 };

        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, _| {
            place_page_with(host, settled);
        }));

        open_page_with(&host, "https://example.com/new".into(), stale, None, Some(true)).unwrap();

        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Make { id: 1, url: "https://example.com/new".into(), bounds: Some(stale) },
                WebviewCall::Place { id: 1, bounds: settled },
            ]
        );
    }

    #[test]
    fn neighbor_tab_shown_by_close_tab_is_placed_at_newer_bounds_received_during_make_page() {
        let dir = TestDir::new("close-tab-bounds-race");
        let blocker = test_blocker(&dir, &[]);
        let store = dir.0.join("tabs.json");
        std::fs::write(
            &store,
            serde_json::to_vec(&vec![
                Kept { url: "https://example.com/one".into(), title: "One".into() },
                Kept { url: "https://example.com/two".into(), title: "Two".into() },
            ])
            .unwrap(),
        )
        .unwrap();
        let host = FakeBrowserHost::with_tabs(&dir, Tabs::open(store, &blocker), blocker);
        let initial = Bounds { x: 232.0, y: 96.0, width: 1048.0, height: 700.0 };
        let settled = Bounds { x: 64.0, y: 96.0, width: 1216.0, height: 700.0 };

        switch_tab_with(&host, 1, initial).unwrap();
        host.take_webview_calls();

        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, _| {
            place_page_with(host, settled);
        }));

        close_tab_with(&host, 1).unwrap();

        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Close(1),
                WebviewCall::Make { id: 2, url: "https://example.com/two".into(), bounds: Some(initial) },
                WebviewCall::Place { id: 2, bounds: settled },
            ]
        );
    }

    #[test]
    fn popup_window_tab_is_placed_at_newer_bounds_received_during_make_page() {
        let dir = TestDir::new("popup-bounds-race");
        let host = FakeBrowserHost::new(&dir);
        let initial = Bounds { x: 232.0, y: 96.0, width: 1048.0, height: 700.0 };
        let settled = Bounds { x: 64.0, y: 96.0, width: 1216.0, height: 700.0 };

        open_page_with(&host, "https://example.com/start".into(), initial, None, None).unwrap();
        host.take_webview_calls();

        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, _| {
            place_page_with(host, settled);
        }));

        open_blocked_with(&host, 1, "https://popup.example.com/".into(), true).unwrap();

        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Hide(1),
                WebviewCall::Make { id: 2, url: "https://popup.example.com/".into(), bounds: Some(initial) },
                WebviewCall::Place { id: 1, bounds: settled },
                WebviewCall::Place { id: 2, bounds: settled },
            ]
        );
    }

    #[test]
    fn fullscreen_page_keeps_window_bounds_when_place_page_arrives_during_make_page() {
        let dir = TestDir::new("fullscreen-make-page-race");
        let host = FakeBrowserHost::new(&dir);
        let stale = Bounds { x: 232.0, y: 96.0, width: 1048.0, height: 700.0 };
        let settled = Bounds { x: 64.0, y: 96.0, width: 1216.0, height: 700.0 };
        let window = Bounds { x: 0.0, y: 0.0, width: 1920.0, height: 1080.0 };

        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, id| {
            page_fullscreen_with(host, id, true);
            place_page_with(host, settled);
        }));

        open_page_with(&host, "https://example.com/video".into(), stale, None, Some(true)).unwrap();

        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Make { id: 1, url: "https://example.com/video".into(), bounds: Some(stale) },
                WebviewCall::Place { id: 1, bounds: window },
            ]
        );
    }

    #[test]
    fn tab_closed_during_make_page_is_closed_and_does_not_come_back() {
        let dir = TestDir::new("closed-during-make-page");
        let blocker = test_blocker(&dir, &[]);
        let store = dir.0.join("tabs.json");
        std::fs::write(
            &store,
            serde_json::to_vec(&vec![
                Kept { url: "https://example.com/one".into(), title: "One".into() },
                Kept { url: "https://example.com/two".into(), title: "Two".into() },
            ])
            .unwrap(),
        )
        .unwrap();
        let host = FakeBrowserHost::with_tabs(&dir, Tabs::open(store, &blocker), blocker);
        let bounds = bar_bounds();

        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, id| {
            close_tab_with(host, id).unwrap();
        }));

        switch_tab_with(&host, 1, bounds).unwrap();

        let view = list_tabs_with(&host);
        assert_eq!(view.tabs.iter().map(|t| t.id).collect::<Vec<_>>(), vec![2]);
        assert_eq!(view.active, Some(2));
        assert!(!host.has_page(1), "closed tab's webview must be closed");
        assert!(host.has_page(2), "neighbor tab's webview must stay open");
        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Make { id: 1, url: "https://example.com/one".into(), bounds: Some(bounds) },
                WebviewCall::Make { id: 2, url: "https://example.com/two".into(), bounds: Some(bounds) },
                WebviewCall::Close(1),
            ]
        );
    }

    #[test]
    fn tab_left_during_make_page_is_hidden_and_not_shown() {
        let dir = TestDir::new("left-during-make-page");
        let blocker = test_blocker(&dir, &[]);
        let store = dir.0.join("tabs.json");
        std::fs::write(
            &store,
            serde_json::to_vec(&vec![
                Kept { url: "https://example.com/one".into(), title: "One".into() },
                Kept { url: "https://example.com/two".into(), title: "Two".into() },
            ])
            .unwrap(),
        )
        .unwrap();
        let host = FakeBrowserHost::with_tabs(&dir, Tabs::open(store, &blocker), blocker);
        let bounds = bar_bounds();

        // Leaving for Home while tab 1 is being made hides tab 1 once created.
        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, _| {
            go_home_with(host);
        }));
        switch_tab_with(&host, 1, bounds).unwrap();
        assert_eq!(list_tabs_with(&host).active, None);
        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Make { id: 1, url: "https://example.com/one".into(), bounds: Some(bounds) },
                WebviewCall::Hide(1),
            ]
        );

        // Switching to tab 1 while tab 2 is being made hides tab 2 once created.
        *crate::lock(&host.on_make_page) = Some(Box::new(move |host, _| {
            switch_tab_with(host, 1, bounds).unwrap();
        }));
        switch_tab_with(&host, 2, bounds).unwrap();
        assert_eq!(list_tabs_with(&host).active, Some(1));
        assert_eq!(
            host.take_webview_calls(),
            vec![
                WebviewCall::Make { id: 2, url: "https://example.com/two".into(), bounds: Some(bounds) },
                WebviewCall::Place { id: 1, bounds },
                WebviewCall::Show(1),
                WebviewCall::Hide(2),
            ]
        );
    }
}

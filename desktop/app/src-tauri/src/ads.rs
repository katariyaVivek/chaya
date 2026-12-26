//! Ad blocking in the built-in browser, as on the phone: the same lists (EasyList, EasyPrivacy, uBlock Origin's own and
//! Peter Lowe's), read by `chaya-core`'s `adblock`, and the same scriptlets. The lists are read in the background when
//! the browser first opens (pages load unblocked until then); those the app does not carry are fetched then, and fresh
//! copies of all of them about once a week.
//!
//! - **Requests** (Windows): the page's webview hands each request it makes to `AdBlocker`, and an ad's or a
//!   tracker's gets an empty answer, or the harmless stand-in its rule names (an empty video-ad answer, a Google IMA
//!   that says "no ads"), so a player waiting for it goes on. The page's own document is never blocked. WebKitGTK,
//!   used only to try the app on Linux, offers no such hook, so there only hiding and pop-up blocking apply.
//! - **Scriptlets** (Windows): `bridge.js` runs the phone's scriptlets at the start of every document, before the
//!   page's own scripts, and asks the tab's webview which ones apply ([`answer_asked`]) at an address nothing on the
//!   network answers, under a key only that script knows.
//! - **Pop-ups and redirects** (Windows): each navigation and new window the page starts is judged by the lists and
//!   by Chaya's guard (what the person clicked); one the person may not have meant is stopped and offered (`browser`).
//! - **Hiding**: `hider.js`, in the page's top document, notes the classes and ids the document holds once asked.
//!   Like the detector it hands the page nothing: the app asks it under a random name a few times a second and
//!   evaluates the CSS for what it reported back into the same document.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use chaya_core::adblock::lists::{self, Lists};
use chaya_core::adblock::settings::Settings;
use chaya_core::adblock::{public_suffix_site, AdBlocker, Shield};
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Manager, State};

use crate::browser;

/// How often the page's top document is asked what it holds.
const ASK_EVERY: Duration = Duration::from_millis(250);
/// Most names a document reports at once; the rest come at the next ask.
const MAX_NAMES: usize = 4000;

pub struct Ads {
    pub blocker: Arc<AdBlocker>,
    lists: Arc<Lists>,
    client: chaya_core::reqwest::Client,
    started: AtomicBool,
}

impl Ads {
    pub fn new(app: &AppHandle, _client: chaya_core::reqwest::Client) -> tauri::Result<Ads> {
        let data = app.path().app_data_dir()?;
        let bundled = app.path().resource_dir()?.join("adblock");
        let client = lists::http_client().map_err(|e| std::io::Error::other(e.to_string()))?;
        Ok(Ads {
            blocker: Arc::new(AdBlocker::new(Settings::open(data.join("adblock.json")), public_suffix_site)),
            lists: Arc::new(Lists::new(bundled, data.join("adblock"), lists::default_sources())),
            client,
            started: AtomicBool::new(false),
        })
    }

    /// Reads the lists in the background, then fetches fresh copies when a week has passed. Called when the
    /// browser first opens; later calls do nothing.
    pub fn start(&self) {
        if self.started.swap(true, Ordering::SeqCst) {
            return;
        }
        let (blocker, lists, client) = (self.blocker.clone(), self.lists.clone(), self.client.clone());
        tauri::async_runtime::spawn(async move {
            read(&blocker, &lists).await;
            if lists.update_if_due(&client, now()).await {
                read(&blocker, &lists).await;
            }
        });
    }
}

async fn read(blocker: &Arc<AdBlocker>, lists: &Arc<Lists>) {
    let lists = lists.clone();
    match tauri::async_runtime::spawn_blocking(move || lists.build_engine(public_suffix_site)).await {
        Ok(Ok(engine)) => blocker.use_engine(engine),
        Ok(Err(e)) => eprintln!("Chaya: the ad lists could not be read: {e}"),
        Err(_) => {}
    }
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs())
}

/// What the window's ad blocker panel shows.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AdsView {
    shield: Shield,
    /// When fresh lists were last fetched (seconds since 1970); None while the app's own copies are in use.
    updated: Option<u64>,
}

/// The ad blocker as the tab shown has it (its page and count), or the browser's before any tab is shown.
#[tauri::command]
pub fn ad_blocking(app: AppHandle, ads: State<'_, Ads>) -> AdsView {
    let blocker = browser::active_blocker(&app).unwrap_or_else(|| ads.blocker.clone());
    AdsView { shield: blocker.shield(), updated: ads.lists.last_updated() }
}

/// Blocks ads everywhere, or nowhere: in every tab, whose blockers share the person's choices.
#[tauri::command]
pub fn block_ads(on: bool, app: AppHandle, ads: State<'_, Ads>) -> Result<AdsView, String> {
    ads.blocker.settings().set_enabled(on).map_err(|_| "The setting couldn't be saved.".to_string())?;
    Ok(ad_blocking(app, ads))
}

/// Lets `site` show its ads, or blocks them there again. The window reloads the page.
#[tauri::command]
pub fn allow_ads_on(site: String, allowed: bool, app: AppHandle, ads: State<'_, Ads>) -> Result<AdsView, String> {
    ads.blocker.settings().set_allowed(&site, allowed).map_err(|_| "The setting couldn't be saved.".to_string())?;
    Ok(ad_blocking(app, ads))
}

/// The hider, with this page's name for it in it.
pub fn hider(key: &str) -> String {
    include_str!("hider.js").replace("__CHAYA_HIDE_KEY__", key)
}

/// Where Chaya's scriptlets ask the tab's webview (`bridge.js`): a name no one can register, answered on the PC.
#[cfg(any(windows, test))]
pub const ASK_AT: &str = "https://chaya.invalid/";
/// The most a document sends when it asks: two addresses, and a little more.
#[cfg(any(windows, test))]
const MAX_ASK_BYTES: usize = 20 * 1024;

/// The phone's scriptlets, for every document of a tab, asking under `key` (see `bridge.js`).
#[cfg(any(windows, test))]
pub fn scriptlets(key: &str) -> String {
    include_str!("bridge.js").replace("__CHAYA_ASK_KEY__", key).replace(
        "/*__CHAYA_SCRIPTLETS__*/",
        include_str!("../../../../app/src/main/assets/adblock/chaya_scriptlets.js"),
    )
}

/// What a document of the tab asked at [`ASK_AT`] (`uri`, with `body`), answered: the scriptlets it runs, as JSON, or
/// nothing for a click it reports. None when it was not Chaya's script asking (the tab's `key` is not the body's
/// first line) or not something it asks; the request is then refused.
#[cfg(any(windows, test))]
pub fn answer_asked(blocker: &AdBlocker, key: &str, uri: &str, body: &[u8]) -> Option<String> {
    let what = uri.strip_prefix(ASK_AT)?;
    if body.len() > MAX_ASK_BYTES {
        return None;
    }
    let mut lines = std::str::from_utf8(body).ok()?.splitn(4, '\n');
    if !same(lines.next()?.as_bytes(), key.as_bytes()) {
        return None;
    }
    let top = lines.next()? == "1";
    let url = lines.next()?;
    match what {
        "scriptlets" => serde_json::to_string(&blocker.scriptlets_for(url, top)).ok(),
        "tap" => {
            let target = lines.next().unwrap_or("");
            let target =
                if target.get(..11).is_some_and(|s| s.eq_ignore_ascii_case("javascript:")) { "" } else { target };
            blocker.tapped(target, url, top);
            Some(String::new())
        }
        _ => None,
    }
}

/// Whether two keys are the same, taking as long whatever their first difference.
#[cfg(any(windows, test))]
fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0, |differ, (x, y)| differ | (x ^ y)) == 0
}

/// A navigation the tab's page starts, judged: `user` is whether the person's click started it, `redirect` whether
/// it is a server's redirect of one already going, `history` whether it goes back, forward or reloads (which always
/// goes). A navigation that goes is the tab's new page. One to an address that is not a web page is Tauri's own
/// callback's to refuse (`browse::may_open`), and is never the tab's page: the page shown stays judged as itself.
#[cfg(any(windows, test))]
pub fn navigation_starting(
    blocker: &AdBlocker,
    url: &str,
    user: bool,
    redirect: bool,
    history: bool,
) -> chaya_core::adblock::Verdict {
    use chaya_core::adblock::Verdict;
    if !tauri::Url::parse(url).is_ok_and(|url| chaya_core::browse::may_open(&url)) {
        return Verdict::Allow;
    }
    let verdict = if history { Verdict::Allow } else { blocker.judge_navigation(url, user, redirect) };
    if verdict == Verdict::Allow {
        blocker.begin_page(url);
    }
    verdict
}

/// What the tab's webview tells Chaya's own handlers (`block_requests`) that Tauri's callbacks are not told: whether
/// the person's click started each new window the page asked for, and which navigation Chaya's guard stopped.
#[derive(Default)]
pub struct Told {
    windows: std::sync::Mutex<std::collections::VecDeque<(String, bool, std::time::Instant)>>,
    stopped: std::sync::Mutex<Option<String>>,
    #[cfg(any(windows, test))]
    document: std::sync::Mutex<Option<(String, std::time::Instant)>>,
}

impl Told {
    const KEEP: Duration = Duration::from_secs(5);

    /// The page asked for a new window at `url`, on a click when `user`.
    #[cfg(any(windows, test))]
    pub fn window(&self, url: &str, user: bool) {
        let mut windows = crate::lock(&self.windows);
        windows.retain(|(_, _, at)| at.elapsed() < Self::KEEP);
        windows.push_back((as_tauri_writes(url), user, std::time::Instant::now()));
        while windows.len() > 16 {
            windows.pop_front();
        }
    }

    /// Whether a click started the window at `url`, once; None when the webview did not say.
    pub fn clicked(&self, url: &str) -> Option<bool> {
        let mut windows = crate::lock(&self.windows);
        let at = windows.iter().rposition(|(u, _, at)| u == url && at.elapsed() < Self::KEEP)?;
        windows.remove(at).map(|(_, user, _)| user)
    }

    /// The navigation starting, as Chaya's guard judged it: the address it stopped, or None for one it let go.
    #[cfg(any(windows, test))]
    pub fn navigation(&self, stopped: Option<&str>) {
        let stopped = stopped.map(as_tauri_writes);
        if let Some(stopped) = &stopped {
            *crate::lock(&self.document) = Some((stopped.clone(), std::time::Instant::now()));
        }
        *crate::lock(&self.stopped) = stopped;
    }

    /// Whether Chaya's guard stopped the navigation to `url` that Tauri's own callback is asked about; told once.
    /// wry's handler sets a navigation's fate from that callback's answer alone, and may run after Chaya's, so
    /// without this the callback would let go what the guard stopped.
    pub fn stopped(&self, url: &str) -> bool {
        crate::lock(&self.stopped).take().is_some_and(|stopped| stopped == url)
    }

    /// Whether the page's webview asks for the document at `url` of a navigation the guard stopped moments ago, all
    /// the same: answered with nothing (204), which keeps the page shown, it never reaches the address. Once.
    #[cfg(any(windows, test))]
    pub fn refuses_document(&self, url: &str) -> bool {
        let mut document = crate::lock(&self.document);
        let url = as_tauri_writes(url);
        if document.as_ref().is_some_and(|(stopped, at)| *stopped == url && at.elapsed() < Self::KEEP) {
            *document = None;
            return true;
        }
        false
    }
}

/// `url` as Tauri hands it to its callbacks.
#[cfg(any(windows, test))]
fn as_tauri_writes(url: &str) -> String {
    tauri::Url::parse(url).map_or_else(|_| url.to_string(), String::from)
}

/// What the page's top document reports when asked.
#[derive(Deserialize)]
struct Names {
    doc: String,
    url: String,
    names: Vec<String>,
}

/// Hides the ads in each document the tab `tab` shows, for as long as the tab is open. A tab not shown is asked once
/// it is: its ads are hidden within a moment of the person seeing it.
pub async fn hide_ads(app: AppHandle, key: String, tab: u64) {
    let mut last_doc = String::new();
    loop {
        tokio::time::sleep(ASK_EVERY).await;
        let (Some(page), Some(blocker)) = (browser::tab_page(&app, tab), browser::tab_blocker(&app, tab)) else {
            return;
        };
        if !browser::is_active(&app, tab) || !blocker.hides() {
            continue;
        }
        let call = format!(
            "(function () {{ var hide = window['{key}']; return typeof hide === 'function' ? hide('names') : ''; }})()"
        );
        let Some(report) = browser::ask(&page, call).await.and_then(|text| parse(&text)) else { continue };
        let new_document = report.doc != last_doc;
        let css = blocker.hiding_css(&report.url, new_document, report.names.iter().map(String::as_str));
        last_doc = report.doc;
        if css.is_empty() {
            continue;
        }
        let call = format!(
            "(function () {{ var hide = window['{key}']; if (typeof hide === 'function') hide('hide', {}, {}); }})()",
            serde_json::to_string(&last_doc).unwrap_or_default(),
            serde_json::to_string(&css).unwrap_or_default(),
        );
        let _ = page.eval(call);
    }
}

/// The document's report, checked: it is still the page's word.
fn parse(answer: &str) -> Option<Names> {
    let mut names: Names = serde_json::from_str(answer).ok().filter(|_| answer.len() <= 1024 * 1024)?;
    if names.doc.len() > 64 || names.url.len() > 4096 {
        return None;
    }
    names.names.truncate(MAX_NAMES);
    names.names.retain(|n| (2..=200).contains(&n.len()));
    Some(names)
}

/// What the tab's webview tells the browser: a navigation or window Chaya's guard stopped and offers (its address,
/// and whether it was a window).
pub type OnBlocked = Arc<dyn Fn(String, bool) + Send + Sync>;

#[cfg(windows)]
pub use webview2::block_requests;

/// WebKitGTK offers no way to answer a page's requests or judge its navigations, so on Linux (where the app is only
/// tried) nothing is.
#[cfg(not(windows))]
pub fn block_requests(
    _page: &tauri::Webview,
    _blocker: Arc<AdBlocker>,
    _key: String,
    _told: Arc<Told>,
    _on_blocked: OnBlocked,
) -> tauri::Result<()> {
    Ok(())
}

#[cfg(windows)]
mod webview2 {
    use std::sync::Arc;

    use chaya_core::adblock::{kind, resources, AdBlocker, Verdict};
    use webview2_com::Microsoft::Web::WebView2::Win32::*;
    use webview2_com::{
        take_pwstr, NavigationStartingEventHandler, NewWindowRequestedEventHandler, WebResourceRequestedEventHandler,
    };
    use windows::Win32::System::Com::IStream;
    use windows::Win32::UI::Shell::SHCreateMemStream;
    use windows_core::{w, Interface, BOOL, HSTRING, PWSTR};

    use super::{OnBlocked, Told, ASK_AT, MAX_ASK_BYTES};

    /// Judges what the tab's page does: each request it makes (an ad's or a tracker's gets an empty answer or its
    /// stand-in, the rest load), what its scriptlets ask at [`ASK_AT`] under `key`, each navigation it starts (one the
    /// person did not ask for is stopped, and offered through `on_blocked`), and whether a click started each window it
    /// asks for. What Tauri's own callbacks must know of it, the browser's reads from `told`: they must refuse what the
    /// guard stopped (`Told::stopped`). Set up before the page loads anything: the page opens on about:blank, and is
    /// sent on after this.
    pub fn block_requests(
        page: &tauri::Webview,
        blocker: Arc<AdBlocker>,
        key: String,
        told: Arc<Told>,
        on_blocked: OnBlocked,
    ) -> tauri::Result<()> {
        page.with_webview(move |webview| {
            if let Err(e) = attach(&webview.controller(), &webview.environment(), blocker, key, told, on_blocked) {
                eprintln!("Chaya: ad blocking could not start: {e}");
            }
        })
    }

    fn attach(
        controller: &ICoreWebView2Controller,
        environment: &ICoreWebView2Environment,
        blocker: Arc<AdBlocker>,
        key: String,
        told: Arc<Told>,
        on_blocked: OnBlocked,
    ) -> windows_core::Result<()> {
        let environment = environment.clone();
        let (requests, documents) = (blocker.clone(), told.clone());
        let handler = WebResourceRequestedEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else { return Ok(()) };
            // SAFETY: WebView2 calls this on the window's thread with live arguments, as its documentation says.
            unsafe {
                let request = args.Request()?;
                let mut uri = PWSTR::null();
                request.Uri(&mut uri)?;
                let uri = take_pwstr(uri);
                let response = if uri.starts_with(ASK_AT) {
                    // Never sent anywhere: answered here, or refused.
                    let body = read_body(&request);
                    match super::answer_asked(&requests, &key, &uri, &body) {
                        Some(answer) => Some(respond(&environment, 200, "application/json", answer.as_bytes(), None)?),
                        None => Some(environment.CreateWebResourceResponse(None, 403, w!("Forbidden"), w!(""))?),
                    }
                } else {
                    let mut context = COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL;
                    args.ResourceContext(&mut context)?;
                    let kind = kind_of(context, &uri);
                    if context == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT && documents.refuses_document(&uri) {
                        // A navigation the guard stopped, asked for all the same: a 204 keeps the page shown.
                        Some(environment.CreateWebResourceResponse(None, 204, w!("No Content"), w!(""))?)
                    } else {
                        match requests.block(&uri, kind) {
                            None => None,
                            Some(block) => Some(match resources::answer(block.redirect.as_deref(), kind, &uri) {
                                Some(stand_in) => respond(
                                    &environment,
                                    200,
                                    stand_in.mime,
                                    stand_in.body,
                                    origin_of(&request).as_deref(),
                                )?,
                                None => environment.CreateWebResourceResponse(None, 204, w!("No Content"), w!(""))?,
                            }),
                        }
                    }
                };
                if let Some(response) = response {
                    args.SetResponse(&response)?;
                }
            }
            Ok(())
        }));

        // wry's own handler (added when the webview was made) sets each navigation's fate from Tauri's callback alone, and
        // WebView2 runs it after this one: what this stops, it tells that callback (`Told::stopped`), which refuses it
        // too. Were wry's to run first, one it refused (not a web page) stays refused, and this stop is the last word.
        let (navigations, offers, stops) = (blocker.clone(), on_blocked.clone(), told.clone());
        let navigation = NavigationStartingEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else { return Ok(()) };
            stops.navigation(None);
            // SAFETY: as above.
            unsafe {
                let mut cancelled = BOOL::default();
                args.Cancel(&mut cancelled)?;
                if cancelled.as_bool() {
                    return Ok(());
                }
                let mut uri = PWSTR::null();
                args.Uri(&mut uri)?;
                let uri = take_pwstr(uri);
                let (mut user, mut redirect) = (BOOL::default(), BOOL::default());
                args.IsUserInitiated(&mut user)?;
                args.IsRedirected(&mut redirect)?;
                // Back, forward and reload, where WebView2 says (from version 1.0.2210).
                let history = args.cast::<ICoreWebView2NavigationStartingEventArgs3>().ok().is_some_and(|args| {
                    let mut kind = COREWEBVIEW2_NAVIGATION_KIND_NEW_DOCUMENT;
                    args.NavigationKind(&mut kind).is_ok() && kind != COREWEBVIEW2_NAVIGATION_KIND_NEW_DOCUMENT
                });
                let verdict =
                    super::navigation_starting(&navigations, &uri, user.as_bool(), redirect.as_bool(), history);
                if verdict != Verdict::Allow {
                    stops.navigation(Some(&uri));
                    args.SetCancel(true)?;
                }
                if verdict == Verdict::BlockAndOffer {
                    offers(uri, false);
                }
            }
            Ok(())
        }));

        // Tauri's new-window callback runs after this, and is told only the address: note whether a click started it.
        let new_window = NewWindowRequestedEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else { return Ok(()) };
            // SAFETY: as above.
            unsafe {
                let mut uri = PWSTR::null();
                args.Uri(&mut uri)?;
                let mut user = BOOL::default();
                args.IsUserInitiated(&mut user)?;
                told.window(&take_pwstr(uri), user.as_bool());
            }
            Ok(())
        }));

        let mut token = 0i64;
        // SAFETY: called on the window's thread (`with_webview`), on the page's own live webview.
        unsafe {
            let webview = controller.CoreWebView2()?;
            // The plain filter sees only the page's own document's requests. Ads come in frames from their networks'
            // sites, and those frames' requests (and workers') are watched only when asked for by source.
            match webview.cast::<ICoreWebView2_22>() {
                Ok(webview) => webview.AddWebResourceRequestedFilterWithRequestSourceKinds(
                    w!("*"),
                    COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL,
                    COREWEBVIEW2_WEB_RESOURCE_REQUEST_SOURCE_KINDS_ALL,
                )?,
                Err(_) => webview.AddWebResourceRequestedFilter(w!("*"), COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL)?,
            }
            webview.add_WebResourceRequested(&handler, &mut token)?;
            webview.add_NavigationStarting(&navigation, &mut token)?;
            webview.add_NewWindowRequested(&new_window, &mut token)
        }
    }

    /// A request's body, up to what a document of Chaya's sends when it asks; empty when it has none.
    unsafe fn read_body(request: &ICoreWebView2WebResourceRequest) -> Vec<u8> {
        let mut body = Vec::new();
        // SAFETY: the caller's live request; the buffer outlives each read, which writes at most its length.
        unsafe {
            let Ok(content) = request.Content() else { return body };
            let Ok(stream) = content.cast::<IStream>() else { return body };
            let mut buffer = [0u8; 4096];
            loop {
                let mut read = 0u32;
                if stream.Read(buffer.as_mut_ptr().cast(), buffer.len() as u32, Some(&mut read)).is_err() || read == 0 {
                    break;
                }
                body.extend_from_slice(&buffer[..read as usize]);
                if body.len() > MAX_ASK_BYTES {
                    break;
                }
            }
        }
        body
    }

    /// The page's origin, from a request's Origin header: what a stand-in names as allowed to read it.
    unsafe fn origin_of(request: &ICoreWebView2WebResourceRequest) -> Option<String> {
        // SAFETY: the caller's live request.
        unsafe {
            let headers = request.Headers().ok()?;
            let mut has = BOOL::default();
            headers.Contains(w!("Origin"), &mut has).ok()?;
            if !has.as_bool() {
                return None;
            }
            let mut origin = PWSTR::null();
            headers.GetHeader(w!("Origin"), &mut origin).ok()?;
            Some(take_pwstr(origin)).filter(|o| !o.is_empty() && o != "null")
        }
    }

    /// An answer of `status` with `body`, never kept, that the page's own scripts may read (`origin`'s, with its
    /// cookies, or anyone's without).
    unsafe fn respond(
        environment: &ICoreWebView2Environment,
        status: i32,
        mime: &str,
        body: &[u8],
        origin: Option<&str>,
    ) -> windows_core::Result<ICoreWebView2WebResourceResponse> {
        let allowed = match origin {
            Some(origin) => format!("Access-Control-Allow-Origin: {origin}\r\nAccess-Control-Allow-Credentials: true"),
            None => "Access-Control-Allow-Origin: *".to_string(),
        };
        let headers = HSTRING::from(format!("Content-Type: {mime}\r\nCache-Control: no-store\r\n{allowed}"));
        // SAFETY: the stream copies `body`; the environment is the page's own, live.
        unsafe {
            let stream = if body.is_empty() { None } else { SHCreateMemStream(Some(body)) };
            environment.CreateWebResourceResponse(stream.as_ref(), status, w!("OK"), &headers)
        }
    }

    /// The kind of request WebView2 says it is, as the lists name kinds.
    fn kind_of(context: COREWEBVIEW2_WEB_RESOURCE_CONTEXT, uri: &str) -> u16 {
        match context {
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT => kind::DOCUMENT,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_STYLESHEET => kind::STYLESHEET,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_IMAGE => kind::IMAGE,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_MEDIA | COREWEBVIEW2_WEB_RESOURCE_CONTEXT_TEXT_TRACK => kind::MEDIA,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_FONT => kind::FONT,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_SCRIPT => kind::SCRIPT,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_XML_HTTP_REQUEST
            | COREWEBVIEW2_WEB_RESOURCE_CONTEXT_FETCH
            | COREWEBVIEW2_WEB_RESOURCE_CONTEXT_EVENT_SOURCE => kind::XHR,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_WEBSOCKET => kind::WEBSOCKET,
            COREWEBVIEW2_WEB_RESOURCE_CONTEXT_PING | COREWEBVIEW2_WEB_RESOURCE_CONTEXT_CSP_VIOLATION_REPORT => {
                kind::PING
            }
            _ => kind::by_extension(uri),
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::AtomicU64;

    use super::*;

    #[test]
    fn the_hider_carries_this_pages_name_and_nothing_left_to_fill() {
        let script = hider("__chaya_hide1");
        assert!(script.contains("'__chaya_hide1'"));
        assert!(!script.contains("__CHAYA_HIDE_KEY__"));
    }

    fn blocking_tab() -> AdBlocker {
        let blocker = AdBlocker::new(Settings::in_memory(), public_suffix_site);
        let mut rules = chaya_core::adblock::Builder::new(public_suffix_site);
        rules.add("news.example##+js(aopr, ads.init)");
        rules.add("||ads.example^");
        blocker.use_engine(rules.build());
        blocker.begin_page("https://www.news.example/story");
        blocker
    }

    fn blocking_tab_with_clock(now: Arc<AtomicU64>) -> AdBlocker {
        let clock: chaya_core::adblock::Clock = Arc::new(move || now.load(Ordering::SeqCst));
        let blocker = AdBlocker::with_clock(Settings::in_memory(), public_suffix_site, clock);
        let mut rules = chaya_core::adblock::Builder::new(public_suffix_site);
        rules.add("news.example##+js(aopr, ads.init)");
        rules.add("||ads.example^");
        blocker.use_engine(rules.build());
        blocker.begin_page("https://www.news.example/story");
        blocker
    }

    fn ask(blocker: &AdBlocker, what: &str, body: &str) -> Option<String> {
        answer_asked(blocker, "k3y", &format!("{ASK_AT}{what}"), body.as_bytes())
    }

    #[test]
    fn the_scriptlets_carry_the_tabs_key_and_the_phones_script_whole() {
        let script = scriptlets("abc123");
        assert!(script.contains("var KEY = 'abc123';"));
        assert!(script.contains("S['chaya-guard']") && script.contains("S['trusted-edit-inbound-object']"));
        assert!(!script.contains("__CHAYA_ASK_KEY__") && !script.contains("__CHAYA_SCRIPTLETS__"));
    }

    #[test]
    fn a_document_asking_with_the_key_gets_its_scriptlets_chayas_own_first() {
        let blocker = blocking_tab();
        let answer = ask(&blocker, "scriptlets", "k3y\n1\nhttps://www.news.example/story").unwrap();
        let calls: Vec<Vec<String>> = serde_json::from_str(&answer).unwrap();
        assert_eq!(calls[0], vec!["chaya-guard"]);
        assert!(calls.contains(&vec!["abort-on-property-read".to_string(), "ads.init".to_string()]), "{calls:?}");
    }

    #[test]
    fn anyone_without_the_key_or_asking_something_else_is_refused() {
        let blocker = blocking_tab();
        assert_eq!(ask(&blocker, "scriptlets", "wrong\n1\nhttps://www.news.example/"), None);
        assert_eq!(ask(&blocker, "scriptlets", "k3\n1\nhttps://www.news.example/"), None);
        assert_eq!(ask(&blocker, "scriptlets", "k3y"), None);
        assert_eq!(ask(&blocker, "rules", "k3y\n1\nhttps://www.news.example/"), None);
        assert_eq!(answer_asked(&blocker, "k3y", "https://other.example/scriptlets", b"k3y\n1\nx"), None);
        let huge = format!("k3y\n1\nhttps://www.news.example/?{}", "a".repeat(MAX_ASK_BYTES));
        assert_eq!(ask(&blocker, "scriptlets", &huge), None);
        assert_eq!(
            answer_asked(&blocker, "k3y", &format!("{ASK_AT}scriptlets"), &[b'k', b'3', b'y', b'\n', 0xff]),
            None
        );
    }

    #[test]
    fn a_click_the_script_reports_lets_the_window_it_opens_through() {
        use chaya_core::adblock::Verdict;
        let blocker = blocking_tab();
        ask(&blocker, "scriptlets", "k3y\n1\nhttps://www.news.example/story").unwrap();
        assert_eq!(blocker.judge_window("https://docs.example.org/", true), Verdict::BlockAndOffer);
        let reported = "k3y\n1\nhttps://www.news.example/story\nhttps://docs.example.org/";
        assert_eq!(ask(&blocker, "tap", reported).as_deref(), Some(""));
        assert_eq!(blocker.judge_window("https://docs.example.org/", true), Verdict::Allow);
        // A script link is no place to go: reported as a click on nothing.
        ask(&blocker, "tap", "k3y\n1\nhttps://www.news.example/story\nJavaScript:void(0)").unwrap();
    }

    #[test]
    fn a_navigation_that_goes_is_the_tabs_new_page_and_one_stopped_is_not() {
        use chaya_core::adblock::Verdict;
        let now = Arc::new(AtomicU64::new(1_000_000));
        let blocker = blocking_tab_with_clock(now.clone());
        ask(&blocker, "scriptlets", "k3y\n1\nhttps://www.news.example/story").unwrap();
        // Long after anything was clicked, the page sends itself to another site.
        now.fetch_add(20_000, Ordering::SeqCst);
        let verdict = navigation_starting(&blocker, "https://redirect-ad.example/", false, false, false);
        assert_eq!(verdict, Verdict::BlockAndOffer);
        assert_eq!(blocker.shield().site, "news.example");
        assert_eq!(navigation_starting(&blocker, "https://other.example/", false, false, true), Verdict::Allow);
        assert_eq!(blocker.shield().site, "other.example", "back, forward and reload always go");
    }

    #[test]
    fn an_address_the_person_opened_goes_though_webview2_says_a_click_started_it() {
        use chaya_core::adblock::Verdict;
        let now = Arc::new(AtomicU64::new(1_000_000));
        let blocker = blocking_tab_with_clock(now.clone());
        // A page that reports its clicks, long after the last one.
        ask(&blocker, "scriptlets", "k3y\n1\nhttps://www.news.example/story").unwrap();
        now.fetch_add(20_000, Ordering::SeqCst);
        // The address bar's: WebView2 calls the app's own navigation user-initiated, with no click in the page.
        blocker.person_navigated("https://other.example/international");
        let verdict = navigation_starting(&blocker, "https://other.example/international", true, false, false);
        assert_eq!(verdict, Verdict::Allow);
        assert_eq!(blocker.shield().site, "other.example");
    }

    #[test]
    fn an_address_that_is_not_a_web_page_is_left_to_tauri_and_the_page_shown_stays_judged_as_itself() {
        use chaya_core::adblock::Verdict;
        let blocker = blocking_tab();
        ask(&blocker, "scriptlets", "k3y\n1\nhttps://www.news.example/story").unwrap();
        for address in ["mailto:editor@news.example", "chaya-file://localhost/1", "not an address"] {
            assert_eq!(navigation_starting(&blocker, address, true, false, false), Verdict::Allow, "{address}");
        }
        assert_eq!(blocker.shield().site, "news.example");
    }

    #[test]
    fn whether_a_click_opened_a_window_is_kept_for_its_address_once() {
        let told = Told::default();
        told.window("https://docs.example.org", true);
        told.window("https://pop.example/x", false);
        assert_eq!(told.clicked("https://docs.example.org/"), Some(true), "the address as Tauri writes it");
        assert_eq!(told.clicked("https://docs.example.org/"), None);
        assert_eq!(told.clicked("https://pop.example/x"), Some(false));
        assert_eq!(told.clicked("https://never.example/"), None);
    }

    #[test]
    fn tauris_navigation_callback_is_told_once_what_the_guard_stopped() {
        let told = Told::default();
        told.navigation(Some("https://redirect-ad.example"));
        assert!(told.stopped("https://redirect-ad.example/"), "the address as Tauri writes it");
        assert!(!told.stopped("https://redirect-ad.example/"), "once: the person's own Open goes");
        told.navigation(Some("https://redirect-ad.example/"));
        assert!(!told.stopped("https://news.example/"), "another navigation's");
        assert!(!told.stopped("https://redirect-ad.example/"), "and that one is not kept for later");
        told.navigation(Some("https://redirect-ad.example/"));
        told.navigation(None);
        assert!(!told.stopped("https://redirect-ad.example/"), "the next navigation, let go, replaces it");
    }

    #[test]
    fn the_document_of_a_navigation_the_guard_stopped_is_refused_once_if_still_asked_for() {
        let told = Told::default();
        assert!(!told.refuses_document("https://redirect-ad.example/"));
        told.navigation(Some("https://redirect-ad.example"));
        told.navigation(None);
        assert!(!told.refuses_document("https://news.example/"), "another page's");
        assert!(told.refuses_document("https://redirect-ad.example/"), "a navigation let go since does not undo it");
        assert!(!told.refuses_document("https://redirect-ad.example/"), "once: the person's own Open goes");
    }

    #[test]
    fn a_documents_report_is_checked_before_it_is_used() {
        let ok = parse(r#"{"doc":"d1","url":"https://news.example/","names":[".ad-banner","x",".article"]}"#).unwrap();
        assert_eq!(ok.names, vec![".ad-banner", ".article"], "a name too short to be a class or id is dropped");
        assert!(parse("not json").is_none());
        assert!(parse(&format!(r#"{{"doc":"{}","url":"","names":[]}}"#, "d".repeat(65))).is_none());
        let many = (0..5000).map(|i| format!("\".n{i}\"")).collect::<Vec<_>>().join(",");
        let report = parse(&format!(r#"{{"doc":"d","url":"","names":[{many}]}}"#)).unwrap();
        assert_eq!(report.names.len(), MAX_NAMES);
    }
}

/// A page in a real WebView2, against a page served from this machine: its ads are never fetched, the rest of it is,
/// its scriptlets run, and it cannot send the person to another site unasked. Windows only: elsewhere none of this
/// is (see `block_requests`).
#[cfg(all(test, windows))]
mod webview_tests {
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::sync::{Arc, Mutex};
    use std::time::{Duration, Instant};

    use chaya_core::adblock::settings::Settings;
    use chaya_core::adblock::{public_suffix_site, AdBlocker, Builder};
    use tauri::webview::WebviewBuilder;
    use tauri::{LogicalPosition, LogicalSize, Manager, Url, WebviewUrl};

    use super::{block_requests, scriptlets, OnBlocked, Told};

    /// A news page with ads, a frame from another site, a script that says what a scriptlet set, and one that sends
    /// the page to another site once the moment after it was opened has passed, with no click.
    const PAGE: &str = "<!doctype html><title>News</title><p>Story</p>\
        <script src=\"/ads/banner.js\"></script><img src=\"/ads/banner.gif\"><img src=\"/photo.png\">\
        <iframe src=\"http://localhost:PORT/frame.html\"></iframe>\
        <script>new Image().src = '/seen-' + (window.chayaTest === true) + '.png';\
        setTimeout(function () { location.href = 'http://localhost:PORT/elsewhere.html'; }, 6500);</script>";
    /// A frame from another site, as an ad network's is: what it loads is asked for from inside the frame.
    const FRAME: &str = "<!doctype html><img src=\"/ads/inframe.gif\"><img src=\"/frame-photo.png\">";

    /// What happened, in order, with when: what the server was asked for, what Tauri's navigation callback was asked
    /// and answered, what was offered. Printed with every failure.
    #[derive(Clone)]
    struct Timeline(Arc<Mutex<Vec<String>>>, Instant);

    impl Timeline {
        fn new() -> Timeline {
            Timeline(Arc::new(Mutex::new(Vec::new())), Instant::now())
        }
        fn note(&self, what: String) {
            self.0.lock().unwrap().push(format!("{:>6} ms  {what}", self.1.elapsed().as_millis()));
        }
        fn read(&self) -> String {
            self.0.lock().unwrap().join("\n")
        }
    }

    /// Serves the page at any path, and notes each path asked for.
    fn serve(asked: Arc<Mutex<Vec<String>>>, timeline: Timeline) -> u16 {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let mut line = String::new();
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                if reader.read_line(&mut line).is_err() {
                    continue;
                }
                let path = line.split_whitespace().nth(1).unwrap_or("/").to_string();
                loop {
                    let mut header = String::new();
                    if reader.read_line(&mut header).map_or(true, |n| n == 0) || header == "\r\n" {
                        break;
                    }
                }
                asked.lock().unwrap().push(path.clone());
                timeline.note(format!("the server is asked for {path}"));
                let page = PAGE.replace("PORT", &port.to_string());
                let (kind, body) = match path.as_str() {
                    "/frame.html" => ("text/html", FRAME.to_string()),
                    p if p.ends_with(".html") => ("text/html", page),
                    _ => ("text/plain", String::new()),
                };
                let mut stream = stream;
                let _ = write!(
                    stream,
                    "HTTP/1.1 200 OK\r\ncontent-type: {kind}\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                    body.len()
                );
            }
        });
        port
    }

    /// One app, as a process has one event loop: the page is opened as a tab's is, with the app's own wiring.
    #[test]
    fn a_pages_ads_are_never_fetched_its_scriptlets_run_and_it_cannot_send_the_person_elsewhere_unasked() {
        let asked = Arc::new(Mutex::new(Vec::new()));
        let timeline = Timeline::new();
        let url: Url =
            format!("http://127.0.0.1:{}/story.html", serve(asked.clone(), timeline.clone())).parse().unwrap();
        let blocker = Arc::new(AdBlocker::new(Settings::in_memory(), public_suffix_site));
        let mut rules = Builder::new(public_suffix_site);
        rules.add("/ads/banner.");
        rules.add("/ads/inframe.");
        rules.add("127.0.0.1##+js(set-constant, chayaTest, true)");
        blocker.use_engine(rules.build());
        let offered = Arc::new(Mutex::new(Vec::new()));
        let on_blocked: OnBlocked = {
            let (offered, timeline) = (offered.clone(), timeline.clone());
            Arc::new(move |url, popup| {
                timeline.note(format!("offered {url}"));
                offered.lock().unwrap().push((url, popup))
            })
        };
        let shown = Arc::new(Mutex::new(None));

        let (pages, watched, page_url, seen_offer) = (blocker.clone(), asked.clone(), url.clone(), offered.clone());
        let (asked_tauri, last_shown) = (timeline.clone(), shown.clone());
        let app = tauri::Builder::default()
            .any_thread()
            .setup(move |app| {
                let window = app.get_window("main").expect("the window");
                let key = "test-key".to_string();
                let told = Arc::new(Told::default());
                let stops = told.clone();
                // As `browser::make_page`'s: Tauri's callback refuses what the guard stopped.
                let builder = WebviewBuilder::new("page", WebviewUrl::External("about:blank".parse()?))
                    .on_navigation(move |url| {
                        let goes = !stops.stopped(url.as_str());
                        asked_tauri.note(format!("Tauri's callback is asked about {url}: goes {goes}"));
                        goes
                    })
                    .initialization_script_for_all_frames(scriptlets(&key));
                let page = window.add_child(builder, LogicalPosition::new(0.0, 0.0), LogicalSize::new(800.0, 600.0))?;
                block_requests(&page, pages.clone(), key, told, on_blocked)?;
                // As `browser::open_page` does: what the page does moments later was asked for, not 6 s later.
                pages.person_navigated(page_url.as_str());
                page.navigate(page_url)?;
                let handle = app.handle().clone();
                std::thread::spawn(move || {
                    let start = Instant::now();
                    let loaded = || {
                        let asked = watched.lock().unwrap();
                        ["/photo.png", "/frame-photo.png"].iter().all(|want| asked.iter().any(|p| p == want))
                            && asked.iter().any(|p| p.starts_with("/seen-"))
                    };
                    while start.elapsed() < Duration::from_secs(60)
                        && !(loaded() && !seen_offer.lock().unwrap().is_empty())
                    {
                        std::thread::sleep(Duration::from_millis(100));
                    }
                    // Time for a late request to arrive, were one coming.
                    std::thread::sleep(Duration::from_secs(1));
                    *last_shown.lock().unwrap() =
                        handle.get_webview("page").and_then(|page| page.url().ok()).map(String::from);
                    handle.exit(0);
                });
                Ok(())
            })
            .build(tauri::generate_context!())
            .expect("the app");
        app.run_return(|_, _| {});

        let asked = asked.lock().unwrap().clone();
        let shown = shown.lock().unwrap().clone();
        let what_happened = format!("{}\nthe page shown at the end: {shown:?}", timeline.read());
        eprintln!("{what_happened}");
        assert!(asked.iter().any(|p| p == "/story.html"), "{asked:?}");
        assert!(asked.iter().any(|p| p == "/photo.png"), "the rest of the page loads: {asked:?}");
        assert!(asked.iter().any(|p| p == "/frame-photo.png"), "and the frame's: {asked:?}");
        assert!(
            !asked.iter().any(|p| p.starts_with("/ads/")),
            "the ads are never fetched, in a frame either: {asked:?}"
        );
        assert!(
            asked.iter().any(|p| p == "/seen-true.png"),
            "the site's scriptlet ran before the page's script: {asked:?}"
        );
        assert_eq!(shown.as_deref(), Some(url.as_str()), "the page stays:\n{what_happened}");
        assert!(
            !asked.iter().any(|p| p == "/elsewhere.html"),
            "the page sending itself to another site, unasked, never gets there:\n{what_happened}"
        );
        let elsewhere = url.as_str().replace("127.0.0.1", "localhost").replace("story", "elsewhere");
        assert_eq!(*offered.lock().unwrap(), vec![(elsewhere, false)], "and the person is offered it");
        assert_eq!(blocker.shield().blocked, 4, "three ads, and the redirect");
    }
}

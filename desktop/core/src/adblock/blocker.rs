//! The ad blocker for the browser's page: the rules, the person's settings, the page shown, and how much was
//! blocked there. The page's webview asks it about each request (on Windows), each navigation and window the page
//! starts, the scriptlets each document runs, and what to hide in each document the page shows.

use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError, RwLock};
use std::time::Instant;

use serde::Serialize;

use super::engine::Block;
use super::guard::{Guard, Verdict};
use super::scriptlets::{BUILT_IN, HIDE};
use super::settings::Settings;
use super::{host_of, kind, FilterEngine, PageContext, SiteOf};

/// Milliseconds on a clock that only goes forward, for the guard's "moments ago".
pub type Clock = Arc<dyn Fn() -> u64 + Send + Sync>;

fn monotonic_millis() -> u64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as u64
}

/// What the window shows about ad blocking on the page.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Shield {
    /// The page's site (example.com), which the person can let show ads; empty for a page that has none.
    pub site: String,
    /// Whether ads are blocked at all.
    pub enabled: bool,
    /// Whether they are blocked on this site.
    pub blocking: bool,
    /// Requests and windows blocked on the page shown now.
    pub blocked: u32,
    /// Rules in use; None while the lists are being read.
    pub rules: Option<usize>,
}

#[derive(Default)]
struct Page {
    generation: u64,
    url: String,
    site: String,
    blocked: Arc<AtomicU32>,
    /// What the lists say about the page, by the rules it was worked out with.
    judged: Option<(Arc<FilterEngine>, PageContext)>,
}

pub(super) struct PageSnapshot {
    pub generation: u64,
    pub url: String,
    pub site: String,
    pub blocked: Arc<AtomicU32>,
    pub cached: Option<PageContext>,
}

struct JudgedPage {
    engine: Arc<FilterEngine>,
    context: PageContext,
    blocked: Arc<AtomicU32>,
}

pub struct AdBlocker {
    /// The person's choices and the rules are the browser's; the page, its count and its hiding are this tab's.
    settings: Arc<Settings>,
    site_of: SiteOf,
    engine: Arc<RwLock<Option<Arc<FilterEngine>>>>,
    page: Mutex<Page>,
    /// The document whose hiding rules were last worked out, as for `page`.
    hiding: Mutex<Option<(Arc<FilterEngine>, PageContext)>>,
    /// What the person asked for in this tab, against pop-ups and redirects the lists do not know.
    guard: Mutex<Guard>,
    clock: Clock,
}

impl AdBlocker {
    pub fn new(settings: Settings, site_of: SiteOf) -> AdBlocker {
        AdBlocker::with_clock(settings, site_of, Arc::new(monotonic_millis))
    }

    /// A blocker whose guard tells time by `clock`, for tests.
    pub fn with_clock(settings: Settings, site_of: SiteOf, clock: Clock) -> AdBlocker {
        AdBlocker {
            settings: Arc::new(settings),
            site_of,
            engine: Arc::new(RwLock::new(None)),
            page: Mutex::new(Page::default()),
            hiding: Mutex::new(None),
            guard: Mutex::new(Guard::new(site_of)),
            clock,
        }
    }

    /// A blocker for another tab: the same settings and rules (and the rules read later), its own page, count and
    /// guard.
    pub fn for_another_page(&self) -> AdBlocker {
        AdBlocker {
            settings: self.settings.clone(),
            site_of: self.site_of,
            engine: self.engine.clone(),
            page: Mutex::new(Page::default()),
            hiding: Mutex::new(None),
            guard: Mutex::new(Guard::new(self.site_of)),
            clock: self.clock.clone(),
        }
    }

    fn guard(&self) -> MutexGuard<'_, Guard> {
        self.guard.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn now(&self) -> u64 {
        (self.clock)()
    }

    pub fn settings(&self) -> &Settings {
        &self.settings
    }

    /// The rules to block by, once the lists are read; until then nothing is blocked.
    pub fn use_engine(&self, engine: FilterEngine) {
        *self.engine.write().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(engine));
    }

    pub(super) fn engine(&self) -> Option<Arc<FilterEngine>> {
        self.engine.read().unwrap_or_else(PoisonError::into_inner).clone()
    }

    fn page(&self) -> MutexGuard<'_, Page> {
        self.page.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// A new page is loading at `url`: count afresh, and judge what it loads by it.
    pub fn begin_page(&self, url: &str) {
        let host = host_of(url);
        let web = url.starts_with("http://") || url.starts_with("https://");
        let site = if host.is_empty() || !web { String::new() } else { (self.site_of)(&host) };
        {
            let mut page = self.page();
            let generation = page.generation.wrapping_add(1);
            *page = Page { generation, url: url.to_string(), site, blocked: Arc::new(AtomicU32::new(0)), judged: None };
        }
        let mut guard = self.guard();
        guard.shown(url);
        guard.set_reporting(false);
    }

    /// Whether to block a request the page makes for `url`, of `kind` (see [`kind`]); counts it when blocked.
    /// The page's own document is never blocked; any other document is a frame in it.
    pub fn should_block(&self, url: &str, kind: u16) -> bool {
        self.block(url, kind).is_some()
    }

    /// The lists' answer to a request the page makes for `url`, of `kind`: None to let it through, else what it gets
    /// instead (see [`super::resources::answer`]). Counted when blocked.
    pub fn block(&self, url: &str, kind: u16) -> Option<Block> {
        self.judge_request(url, kind, true)
    }

    /// Whether a request for `url` would be blocked on the page shown, without counting it: what the page was
    /// found to hold is never offered when it is an ad.
    pub fn blocks(&self, url: &str, kind: u16) -> bool {
        self.judge_request(url, kind, false).is_some()
    }

    /// Keeps only the items in `items` whose address (from `url_of`) is not blocked on the page shown, without
    /// counting them. Snapshots the page and rules once for the whole list.
    pub fn retain_unblocked<T>(&self, items: &mut Vec<T>, kind: u16, mut url_of: impl FnMut(&T) -> &str) {
        let Some(judged) = self.judge() else { return };
        items.retain(|item| {
            let url = url_of(item);
            let kind = match kind {
                kind::DOCUMENT if url == judged.context.url => return true,
                kind::DOCUMENT => kind::SUBDOCUMENT,
                kind => kind,
            };
            judged.engine.block(url, kind, &judged.context).is_none()
        });
    }

    fn judge_request(&self, url: &str, kind: u16, count: bool) -> Option<Block> {
        let judged = self.judge()?;
        let kind = match kind {
            kind::DOCUMENT if url == judged.context.url => return None,
            kind::DOCUMENT => kind::SUBDOCUMENT,
            kind => kind,
        };
        let block = judged.engine.block(url, kind, &judged.context)?;
        if count {
            judged.blocked.fetch_add(1, Ordering::Relaxed);
        }
        Some(block)
    }

    /// Whether the page shown may go to `target` ([`Guard::navigation`]): by the lists, and by what the person asked
    /// for. `has_gesture`: the person's click started it; `is_redirect`: a server's redirect of a navigation already
    /// going. Counted when blocked; everything goes where ads are not blocked.
    pub fn judge_navigation(&self, target: &str, has_gesture: bool, is_redirect: bool) -> Verdict {
        let Some(judged) = self.judge() else { return Verdict::Allow };
        let listed = judged.engine.should_block_navigation(target, &judged.context);
        let verdict =
            self.guard().navigation(target, &judged.context.url, has_gesture, is_redirect, listed, self.now());
        if verdict != Verdict::Allow {
            judged.blocked.fetch_add(1, Ordering::Relaxed);
        }
        verdict
    }

    /// Whether the page shown may open a new window (a new tab) for `target` ([`Guard::window`]); `user_gesture`: a
    /// click started it. Counted when blocked; where ads are not blocked, a window the person clicked for opens.
    pub fn judge_window(&self, target: &str, user_gesture: bool) -> Verdict {
        let Some(judged) = self.judge() else {
            return if user_gesture { Verdict::Allow } else { Verdict::BlockQuietly };
        };
        let listed = judged.engine.should_block_navigation(target, &judged.context);
        let verdict = self.guard().window(target, &judged.context.url, user_gesture, listed, self.now());
        if verdict != Verdict::Allow {
            judged.blocked.fetch_add(1, Ordering::Relaxed);
        }
        verdict
    }

    /// The guard script saw the person click `target` (a link or form; empty for anything else) in the document at
    /// `frame_url`, the page itself when `top`.
    pub fn tapped(&self, target: &str, frame_url: &str, top: bool) {
        let now = self.now();
        self.guard().tapped(target, frame_url, top, now);
    }

    /// The person opened `target` in this tab themselves: it goes, and what follows from it moments later was asked
    /// for.
    pub fn person_navigated(&self, target: &str) {
        let now = self.now();
        self.guard().person_navigated(target, now);
    }

    /// The scriptlets for a document at `frame_url`, the page itself when `top`, each its name then its arguments:
    /// Chaya's own ([`BUILT_IN`]), then the lists'. None where ads are not blocked on the page shown. The page's own
    /// document asking is what tells the guard its clicks are reported.
    pub fn scriptlets_for(&self, frame_url: &str, top: bool) -> Vec<Vec<String>> {
        if top {
            let now = self.now();
            self.guard().document_started(now);
        }
        let Some(judged) = self.judge() else { return Vec::new() };
        if !frame_url.starts_with("http://") && !frame_url.starts_with("https://") {
            return Vec::new();
        }
        let frame = judged.engine.page(frame_url);
        if frame.allow_all {
            return Vec::new();
        }
        let mut calls: Vec<Vec<String>> = BUILT_IN.iter().map(|name| vec![name.to_string()]).collect();
        calls.extend(judged.engine.scriptlets(&frame, (!top).then_some(&judged.context)));
        let hide = judged.engine.procedural(&frame);
        if !hide.is_empty() {
            calls.push(std::iter::once(HIDE.to_string()).chain(hide).collect());
        }
        calls
    }

    /// Whether a window the page tries to open at `url` is an ad pop-up; counts it when it is.
    pub fn should_block_popup(&self, url: &str) -> bool {
        let Some(judged) = self.judge() else { return false };
        let block = judged.engine.should_block_popup(url, &judged.context);
        if block {
            judged.blocked.fetch_add(1, Ordering::Relaxed);
        }
        block
    }

    /// Snapshots the current page metadata under `self.page` and releases the lock before any filter matching.
    pub(super) fn snapshot_page(&self, engine: &Arc<FilterEngine>) -> Option<PageSnapshot> {
        let page = self.page();
        if page.site.is_empty() {
            return None;
        }
        let cached = match &page.judged {
            Some((judged_by, context)) if Arc::ptr_eq(judged_by, engine) => Some(context.clone()),
            _ => None,
        };
        Some(PageSnapshot {
            generation: page.generation,
            url: page.url.clone(),
            site: page.site.clone(),
            blocked: page.blocked.clone(),
            cached,
        })
    }

    /// Stores a computed [`PageContext`] on `self.page` only if the page has not changed since `generation`.
    pub(super) fn cache_page_context(&self, generation: u64, engine: &Arc<FilterEngine>, context: &PageContext) {
        let mut page = self.page();
        if page.generation == generation {
            page.judged = Some((engine.clone(), context.clone()));
        }
    }

    /// The rules and what they say about the page, when ads are blocked on it; None to let everything through.
    fn judge(&self) -> Option<JudgedPage> {
        let engine = self.engine()?;
        let snapshot = self.snapshot_page(&engine)?;
        if !self.settings.blocks_on(&snapshot.site) {
            return None;
        }
        let context = match snapshot.cached {
            Some(context) => context,
            None => {
                let context = engine.page(&snapshot.url);
                self.cache_page_context(snapshot.generation, &engine, &context);
                context
            }
        };
        Some(JudgedPage { engine, context, blocked: snapshot.blocked })
    }

    /// Whether to hide anything on the page shown now: asking its documents what they hold is pointless if not.
    pub fn hides(&self) -> bool {
        let site = self.page().site.clone();
        self.engine().is_some() && !site.is_empty() && self.settings.blocks_on(&site)
    }

    /// CSS hiding the ads in the document at `url` that holds the classes and ids `names` (`.ad-box`, `#top`).
    /// `new_document` adds what is hidden there whatever it holds, for a document not asked about before.
    pub fn hiding_css<'a>(&self, url: &str, new_document: bool, names: impl IntoIterator<Item = &'a str>) -> String {
        let Some(engine) = self.engine() else { return String::new() };
        let cached = {
            let hiding = self.hiding.lock().unwrap_or_else(PoisonError::into_inner);
            match &*hiding {
                Some((judged_by, context)) if Arc::ptr_eq(judged_by, &engine) && context.url == url => {
                    Some(context.clone())
                }
                _ => None,
            }
        };
        let context = match cached {
            Some(context) => context,
            None => {
                let context = engine.page(url);
                let mut hiding = self.hiding.lock().unwrap_or_else(PoisonError::into_inner);
                *hiding = Some((engine.clone(), context.clone()));
                context
            }
        };
        if context.site.is_empty() || !self.settings.blocks_on(&context.site) {
            return String::new();
        }
        let mut css = if new_document { engine.page_css(&context) } else { String::new() };
        css.push_str(&engine.generic_css(&context, names));
        css
    }

    pub fn shield(&self) -> Shield {
        let (site, blocked) = {
            let page = self.page();
            (page.site.clone(), page.blocked.load(Ordering::Relaxed))
        };
        Shield {
            enabled: self.settings.enabled(),
            blocking: !site.is_empty() && self.settings.blocks_on(&site),
            site,
            blocked,
            rules: self.engine().map(|e| e.rule_count()),
        }
    }
}

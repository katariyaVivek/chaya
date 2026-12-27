//! Chaya's own pop-up and redirect blocker, for one tab, beside the lists (which know ad hosts by name and so miss
//! the new ones ad networks register every day): the phone's `NavigationGuard`, ported. It tells what the person
//! asked for from what a page does on its own:
//!
//! - **Asked for**: a link or form the person clicked (the page's guard script reports which, see
//!   [`Guard::tapped`]), an address the person opened ([`Guard::person_navigated`]), and the redirects that follow
//!   either within moments.
//! - **Not asked for**: a page sending itself to another site when the person clicked something that is not a link
//!   to it (the play button of a page whose click handler goes to an ad instead), or long after anything was
//!   clicked; a window a page opens to another site on a click that was not on a link to it (a pop-under). A video
//!   or sound file on another site is no ad's page: a Download button's script may go there on a click.
//!
//! What was not asked for is blocked, and the person is offered the way through ([`Verdict::BlockAndOffer`]), since a
//! guess can be wrong; the same site, a site this tab came from (a sign-in returning), and well-known sign-in pages
//! always go through.
//!
//! On Windows the guard script reports clicks through a channel only Chaya's own script knows the key to (see the
//! app's `ads`), and only clicks the browser itself made (`isTrusted`), so a report needs no further check. A page
//! whose rules forbid that channel (its `connect-src`) reports nothing: there a click the browser vouches for counts
//! as asked for, as in a browser without the guard ([`Guard::set_reporting`]).

use std::collections::{HashMap, VecDeque};

use super::{host_of, SiteOf};

/// What becomes of a navigation or a window.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Verdict {
    Allow,
    /// Blocked without a word: a page doing something on its own the lists name as an ad.
    BlockQuietly,
    /// Blocked, and the person is offered to go there anyway.
    BlockAndOffer,
}

/// How long after a click the navigation or window it started may come.
pub const TAP_MATCH_MILLIS: u64 = 3_000;
/// How long after a navigation the person asked for its server's redirects may come.
pub const REDIRECT_CHAIN_MILLIS: u64 = 15_000;
/// How long after a navigation the person asked for the page may send itself on, if not clicked since, when its
/// document started is not known (a page whose rules forbid the guard's channel).
pub const SCRIPT_CHAIN_MILLIS: u64 = 5_000;
/// How long after its document started a page may send itself on, if not clicked since: a redirect page (t.co, a
/// search engine's) goes on at once; an ad's timer fires later.
pub const SCRIPT_START_MILLIS: u64 = 1_000;
/// How long a host blocked and offered is then blocked without offering again.
pub const OFFER_QUIET_MILLIS: u64 = 60_000;
const MAX_TAPS: usize = 8;
const MAX_OFFERED: usize = 64;
const MAX_VISITED: usize = 32;

/// Video and sound file extensions a Download button's script may navigate or open a window to on another site.
const MEDIA_FILES: [&str; 15] =
    ["mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac"];

/// Sign-in and payment pages a site sends the person to on a click, never an ad's destination.
const SIGN_IN_HOSTS: [&str; 14] = [
    "accounts.google.com",
    "github.com",
    "login.microsoftonline.com",
    "login.live.com",
    "appleid.apple.com",
    "www.facebook.com",
    "m.facebook.com",
    "api.twitter.com",
    "x.com",
    "twitter.com",
    "discord.com",
    "www.paypal.com",
    "checkout.stripe.com",
    "www.instagram.com",
];

/// A link or form the person clicked, in the page or a frame of it, as the guard script reported it.
struct Tap {
    target: String,
    frame_site: String,
    top: bool,
    at: u64,
}

/// The guard for one tab. Times are milliseconds on any clock that only goes forward.
pub struct Guard {
    site_of: SiteOf,
    taps: VecDeque<Tap>,
    /// When the person last clicked in the page, link or not.
    touched_at: Option<u64>,
    /// When a navigation the person asked for (or one following it) last went ahead.
    hop_at: Option<u64>,
    /// The address the person last opened themselves, and when.
    opened: Option<(String, u64)>,
    /// When each host was last offered, so a page that keeps trying is offered once.
    offered_at: HashMap<String, u64>,
    /// The sites this tab has shown, latest last: a site sending the person back to one is not an ad.
    visited: VecDeque<String>,
    /// Whether the page shown reports clicks (see the module's notes).
    reporting: bool,
    /// When the page shown's own document started, once it asked for its scriptlets.
    started_at: Option<u64>,
}

impl Guard {
    pub fn new(site_of: SiteOf) -> Guard {
        Guard {
            site_of,
            taps: VecDeque::new(),
            touched_at: None,
            hop_at: None,
            opened: None,
            offered_at: HashMap::new(),
            visited: VecDeque::new(),
            reporting: false,
            started_at: None,
        }
    }

    /// The guard script saw the person click: `target` is the address of the link or form clicked, empty for
    /// anything else; `frame_url` is the document it was in, `top` whether that is the page itself.
    pub fn tapped(&mut self, target: &str, frame_url: &str, top: bool, now: u64) {
        self.touched_at = Some(now);
        if target.is_empty() {
            return;
        }
        let frame_site = self.site_of_url(frame_url);
        self.taps.push_back(Tap { target: target.to_string(), frame_site, top, at: now });
        while self.taps.len() > MAX_TAPS {
            self.taps.pop_front();
        }
    }

    /// The person opened `target` themselves (the address bar, a bookmark, *Open*): it goes, and so does what follows
    /// from it moments later.
    pub fn person_navigated(&mut self, target: &str, now: u64) {
        self.hop_at = Some(now);
        self.opened = Some((target.to_string(), now));
    }

    /// Whether the page shown reports clicks: false from the start of each page until its own document asks for its
    /// scriptlets, which a page whose rules forbid the channel never does.
    pub fn set_reporting(&mut self, reporting: bool) {
        self.reporting = reporting;
    }

    /// The page shown's own document started (it asked for its scriptlets): the first time since [`Guard::shown`]
    /// counts, so a page asking again later cannot move it.
    pub fn document_started(&mut self, now: u64) {
        self.reporting = true;
        self.started_at.get_or_insert(now);
    }

    /// The tab now shows a page at `url`: a site it came from.
    pub fn shown(&mut self, url: &str) {
        self.started_at = None;
        let site = self.site_of_url(url);
        if site.is_empty() || self.visited.back() == Some(&site) {
            return;
        }
        self.visited.retain(|s| *s != site);
        self.visited.push_back(site);
        while self.visited.len() > MAX_VISITED {
            self.visited.pop_front();
        }
    }

    /// The page at `page` is about to go to `target`. `has_gesture` and `is_redirect` are the browser's: whether the
    /// person's click started it, and whether it is a server's redirect of a navigation already going. `listed`: the
    /// lists say no.
    pub fn navigation(
        &mut self,
        target: &str,
        page: &str,
        has_gesture: bool,
        is_redirect: bool,
        listed: bool,
        now: u64,
    ) -> Verdict {
        let target_host = host_of(&target.to_lowercase());
        if target_host.is_empty() {
            return Verdict::Allow;
        }
        let since_hop = self.hop_at.map(|at| now.saturating_sub(at));
        // The address the person opened, on its way. WebView2 counts a navigation the app starts as the person's
        // gesture, with no click in the page to match it: a typed address on another site was stopped as a redirect.
        let opened = self.opened.as_ref().is_some_and(|(address, at)| {
            now.saturating_sub(*at) <= TAP_MATCH_MILLIS && leads_to(address, target, &target_host)
        });
        let in_chain = if opened {
            true
        } else if is_redirect {
            since_hop.is_some_and(|t| t <= REDIRECT_CHAIN_MILLIS)
        } else if has_gesture {
            false
        } else {
            // A page sending itself on without a click: a redirect page (t.co, a search engine's) does it as its
            // document starts; an ad's timer a while later.
            let prompt = match (self.started_at, self.hop_at) {
                (Some(started), Some(hop)) if started >= hop => {
                    now.saturating_sub(started) <= SCRIPT_START_MILLIS
                        && now.saturating_sub(hop) <= REDIRECT_CHAIN_MILLIS
                }
                _ => since_hop.is_some_and(|t| t <= SCRIPT_CHAIN_MILLIS),
            };
            prompt && self.touched_at <= self.hop_at
        };
        if listed {
            return self.offer_if(has_gesture || in_chain, &target_host, now);
        }
        let target_site = (self.site_of)(&target_host);
        let page_site = self.site_of_url(page);
        let asked = page_site.is_empty()
            || target_site == page_site
            || (has_gesture
                && (!self.reporting || self.matches_tap(target, &target_host, &target_site, &page_site, now)))
            || in_chain
            || (SIGN_IN_HOSTS.contains(&target_host.as_str()) && (has_gesture || is_redirect || self.loading(now)))
            || (has_gesture && saves_media(target))
            || self.visited.contains(&target_site);
        if !asked {
            return self.offer_if(true, &target_host, now);
        }
        if has_gesture || in_chain {
            self.hop_at = Some(now);
        }
        Verdict::Allow
    }

    /// The page at `page` opens a new window for `target`; `user_gesture` is the browser's, whether a click started
    /// it. `listed`: the lists say it is an ad pop-up or an ad host.
    pub fn window(&mut self, target: &str, page: &str, user_gesture: bool, listed: bool, now: u64) -> Verdict {
        if !user_gesture {
            return Verdict::BlockQuietly;
        }
        let target_host = host_of(&target.to_lowercase());
        if target_host.is_empty() {
            return Verdict::BlockQuietly;
        }
        let target_site = (self.site_of)(&target_host);
        let page_site = self.site_of_url(page);
        let tapped_link = self.matches_tap(target, &target_host, &target_site, &page_site, now);
        if listed {
            return self.offer_if(tapped_link, &target_host, now);
        }
        if tapped_link
            || !self.reporting
            || target_site == page_site
            || SIGN_IN_HOSTS.contains(&target_host.as_str())
            || saves_media(target)
        {
            return Verdict::Allow;
        }
        self.offer_if(true, &target_host, now)
    }

    /// Whether the page is still on its way from a navigation the person asked for, with no click since: an app
    /// sending the person to its sign-in page once it has loaded.
    fn loading(&self, now: u64) -> bool {
        self.hop_at.is_some_and(|hop| now.saturating_sub(hop) <= REDIRECT_CHAIN_MILLIS)
            && self.touched_at <= self.hop_at
    }

    fn offer_if(&mut self, offer: bool, host: &str, now: u64) -> Verdict {
        if !offer {
            return Verdict::BlockQuietly;
        }
        if self.offered_at.get(host).is_some_and(|&last| now.saturating_sub(last) < OFFER_QUIET_MILLIS) {
            return Verdict::BlockQuietly;
        }
        if self.offered_at.len() > MAX_OFFERED {
            self.offered_at.clear();
        }
        self.offered_at.insert(host.to_string(), now);
        Verdict::BlockAndOffer
    }

    /// Whether the person clicked, moments ago, a link or form that leads to `target`: its address, the same page
    /// with other parameters, or an address that carries `target`'s host inside it (a site's `/out?url=` link). A
    /// click in a frame from another site counts only for that frame's own site: an ad frame's link is not the page's.
    fn matches_tap(&self, target: &str, target_host: &str, target_site: &str, page_site: &str, now: u64) -> bool {
        self.taps.iter().any(|tap| {
            now.saturating_sub(tap.at) <= TAP_MATCH_MILLIS
                && (tap.top || tap.frame_site == page_site || tap.frame_site == target_site)
                && leads_to(&tap.target, target, target_host)
        })
    }

    fn site_of_url(&self, url: &str) -> String {
        let host = host_of(&url.to_lowercase());
        if host.is_empty() {
            String::new()
        } else {
            (self.site_of)(&host)
        }
    }
}

/// Whether a link to `link` leads to `target`: the same address, the same page, or one carrying it.
pub(crate) fn leads_to(link: &str, target: &str, target_host: &str) -> bool {
    let without_fragment = |s: &str| s.split('#').next().unwrap_or("").to_string();
    if without_fragment(link) == without_fragment(target) {
        return true;
    }
    let link_lower = link.to_lowercase();
    let target_lower = target.to_lowercase();
    if host_of(&link_lower) == target_host && path_of(&link_lower) == path_of(&target_lower) {
        return true;
    }
    if target_host.len() < 4 {
        return false;
    }
    let Some((_, query)) = link_lower.split_once('?') else { return false };
    if query.is_empty() {
        return false;
    }
    let decoded = percent_decoded(query);
    // The host, as a whole name: after a separator or the start, before one or the end.
    let before = |c: Option<char>| c.is_none_or(|c| matches!(c, '/' | '.' | '=' | ':' | '@'));
    let after = |c: Option<char>| c.is_none_or(|c| matches!(c, '/' | '?' | '#' | ':' | '&'));
    decoded.match_indices(target_host).any(|(at, found)| {
        before(decoded[..at].chars().next_back()) && after(decoded[at + found.len()..].chars().next())
    })
}

/// Whether `target` is a video or sound file by its path's last segment, which sites keep on a server of another
/// name. Strips query and fragment before looking for a path and does not trim trailing slashes, so host-only URLs,
/// query-only extensions, and directory paths like `/clip.mp4/` do not match.
fn saves_media(target: &str) -> bool {
    let after_scheme = target.split_once("://").map_or(target, |(_, rest)| rest);
    let before_query = after_scheme.split(['?', '#']).next().unwrap_or("");
    let Some((_, path)) = before_query.split_once('/') else {
        return false;
    };
    let file_name = path.rsplit('/').next().unwrap_or("");
    let Some((_, ext)) = file_name.rsplit_once('.') else {
        return false;
    };
    MEDIA_FILES.iter().any(|allowed| ext.eq_ignore_ascii_case(allowed))
}

fn path_of(url: &str) -> &str {
    let rest = url.split_once("://").map_or(url, |(_, rest)| rest);
    let rest = rest.split(['#', '?']).next().unwrap_or("");
    rest.split_once('/').map_or("", |(_, path)| path).trim_end_matches('/')
}

/// `%2F` and `+` read back as `/` and a space, as a form's parameters are written; bytes that do not make text are
/// left as they were.
fn percent_decoded(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    let hex = |c: u8| (c as char).to_digit(16).map(|d| d as u8);
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => match (hex(bytes[i + 1]), hex(bytes[i + 2])) {
                (Some(high), Some(low)) => {
                    out.push(high << 4 | low);
                    i += 3;
                    continue;
                }
                _ => out.push(b'%'),
            },
            b'+' => out.push(b' '),
            c => out.push(c),
        }
        i += 1;
    }
    String::from_utf8(out).unwrap_or_else(|_| text.to_string())
}

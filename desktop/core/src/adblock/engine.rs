//! Decides what to block and hide, from ad lists in the Adblock Plus format that EasyList and EasyPrivacy use, with
//! uBlock Origin's additions its own lists rely on: the phone's `FilterEngine`, ported.
//!
//! Network rules block requests: most are a bare host (`||ads.example.com^`), kept in a set and looked up by the
//! request's host and its parents; the rest are indexed by one word of their pattern and tried only on addresses
//! containing that word, or, with no such word, by the sites they are for (`$domain=`). Rules for whole pages
//! (`$document`, uBlock's badware and scam sites) are kept apart: they never block what a page loads, only a page
//! sending the person there. Hiding rules are handed over whole for a site, and for every site (thousands of
//! `.ad-banner`-like selectors) only for the classes and ids a page actually has. Scriptlets (`##+js(...)`) are
//! handed to the page's start script ([`FilterEngine::scriptlets`]), those Chaya carries.
//!
//! A list's `!#if` blocks are read as uBlock Origin on a desktop Chromium reads them, without HTML filtering.
//!
//! Not supported, so skipped rather than half-applied: procedural selectors other than `:style()` and `:remove()`
//! (`:has-text`...), HTML filters (`##^`), and options that rewrite rather than block (`csp`, `removeparam`,
//! `replace`...) or that Chaya cannot see (`method`, `header`, `ipaddress`).

use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use super::cosmetic::{self, suffixes_of, CosmeticRules};
use super::filter::{DomainConstraint, NetworkFilter, RegexRule};
use super::scriptlets::{self, ScriptletRules};
use super::{host_of, kind, PageContext, Request, SiteOf};

const PAGE_DOCUMENT: u8 = 1;
const PAGE_ELEMHIDE: u8 = 2;
const PAGE_GENERICHIDE: u8 = 4;

/// Words in nearly every address; a rule indexed by one of them would be tried on almost every request.
const COMMON_WORDS: [&str; 10] = ["http", "https", "www", "com", "net", "org", "js", "html", "php", "cdn"];

/// A request the lists block, and what it gets instead: an empty answer, or the stand-in `redirect` names.
#[derive(Clone, Debug, PartialEq)]
pub struct Block {
    pub redirect: Option<String>,
}

/// Network rules of one kind (blocking, exceptions, or whole pages), indexed for lookup.
#[derive(Default)]
struct Rules {
    /// Bare `||host^` rules with no options.
    hosts: HashSet<String>,
    /// Other `||host^` rules, by that host.
    by_host: HashMap<String, Vec<NetworkFilter>>,
    /// Rules by one whole word of their pattern.
    by_token: HashMap<String, Vec<NetworkFilter>>,
    /// Rules with no such word that are for some sites only, by each site (`name.*` for every ending).
    by_page: HashMap<String, Vec<NetworkFilter>>,
    /// Rules with no word to look them up by, tried on every request.
    untokenized: Vec<NetworkFilter>,
}

impl Rules {
    fn is_empty(&self) -> bool {
        self.hosts.is_empty()
            && self.by_host.is_empty()
            && self.by_token.is_empty()
            && self.by_page.is_empty()
            && self.untokenized.is_empty()
    }

    /// Returns the first matching filter in this tier, exiting on the first hit.
    /// Used for `important` and `redirects` tiers (which never store bare `hosts`).
    fn find_first(&self, request: &Request<'_>, page: &PageContext) -> Option<&NetworkFilter> {
        if self.is_empty() {
            return None;
        }
        if !self.by_host.is_empty() {
            let mut suffix = request.host;
            loop {
                for f in self.by_host.get(suffix).into_iter().flatten() {
                    if f.applies(request, page) && f.matches_target(request) {
                        return Some(f);
                    }
                }
                match suffix.find('.') {
                    Some(dot) => suffix = &suffix[dot + 1..],
                    None => break,
                }
            }
        }
        self.find_non_host(request, page)
    }

    /// Returns `true` on the first matching rule in this tier (including bare-host rules).
    fn any_match(&self, request: &Request<'_>, page: &PageContext) -> bool {
        if self.is_empty() {
            return false;
        }
        if !self.hosts.is_empty() || !self.by_host.is_empty() {
            // A bare `||host^` rule applies to the host and everything under it.
            let mut suffix = request.host;
            loop {
                if self.hosts.contains(suffix) {
                    return true;
                }
                for f in self.by_host.get(suffix).into_iter().flatten() {
                    if f.applies(request, page) && f.matches_target(request) {
                        return true;
                    }
                }
                match suffix.find('.') {
                    Some(dot) => suffix = &suffix[dot + 1..],
                    None => break,
                }
            }
        }
        self.find_non_host(request, page).is_some()
    }

    fn find_non_host(&self, request: &Request<'_>, page: &PageContext) -> Option<&NetworkFilter> {
        if !self.by_token.is_empty() {
            let mut seen_stack = [""; 32];
            let mut seen_len = 0usize;
            let mut seen_overflow: Option<HashSet<&str>> = None;
            for word in words(request.lower) {
                if word.len() < 2 {
                    continue;
                }
                if seen_stack[..seen_len].contains(&word) {
                    continue;
                }
                if seen_len < seen_stack.len() {
                    seen_stack[seen_len] = word;
                    seen_len += 1;
                } else if !seen_overflow.get_or_insert_with(HashSet::new).insert(word) {
                    continue;
                }
                for f in self.by_token.get(word).into_iter().flatten() {
                    if f.matches(request, page) {
                        return Some(f);
                    }
                }
            }
        }
        for f in &self.untokenized {
            if f.matches(request, page) {
                return Some(f);
            }
        }
        if !self.by_page.is_empty() {
            let pages = suffixes_of(&page.host).chain(std::iter::once(page.site_wildcard.as_str()));
            for name in pages {
                for f in self.by_page.get(name).into_iter().flatten() {
                    if f.matches(request, page) {
                        return Some(f);
                    }
                }
            }
        }
        None
    }

    fn add(&mut self, filter: NetworkFilter) {
        if filter.regex.is_none() {
            let bare_host = (filter.host_anchored && !filter.end_anchored)
                .then(|| filter.pattern.strip_suffix('^'))
                .flatten()
                .filter(|h| !h.is_empty() && h.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'.' || c == b'-'))
                .map(str::to_string);
            if let Some(host) = bare_host {
                let plain = filter.any_kind
                    && filter.third_party.is_none()
                    && filter.domains.is_none()
                    && !filter.important
                    && filter.deny_allow.is_none()
                    && filter.to.is_none()
                    && filter.redirect.is_none();
                if plain {
                    self.hosts.insert(host);
                } else {
                    self.by_host.entry(host).or_default().push(filter);
                }
                return;
            }
        }
        let token = match &filter.regex {
            Some(regex) => regex_token(&regex.source),
            None => best_token(&filter.pattern, filter.host_anchored || filter.start_anchored, filter.end_anchored),
        };
        if let Some(token) = token {
            self.by_token.entry(token).or_default().push(filter);
            return;
        }
        // Found through the page instead: such a rule cannot apply on any other.
        let pages: Vec<String> = filter.domains.as_ref().map(|d| d.include.clone()).unwrap_or_default();
        if pages.is_empty() {
            self.untokenized.push(filter);
        } else {
            for page in pages {
                self.by_page.entry(page).or_default().push(filter.clone());
            }
        }
    }
}

pub struct FilterEngine {
    site_of: SiteOf,
    important: Rules,
    redirects: Rules,
    blocking: Rules,
    exceptions: Rules,
    /// Whole pages the lists keep people from (`$document`).
    documents: Rules,
    popups: Vec<NetworkFilter>,
    popup_exceptions: Vec<NetworkFilter>,
    page_exceptions: Vec<(NetworkFilter, u8)>,
    cosmetics: CosmeticRules,
    scriptlets: ScriptletRules,
    rule_count: usize,
}

impl FilterEngine {
    /// Rules in use, for the window to show.
    pub fn rule_count(&self) -> usize {
        self.rule_count
    }

    /// The name `host` is registered under, as this engine judges first and third party.
    pub fn site_of(&self, host: &str) -> String {
        (self.site_of)(host)
    }

    /// What the lists say about the page at `url`.
    pub fn page(&self, url: &str) -> PageContext {
        let lower = url.to_lowercase();
        let host = host_of(&lower);
        let site = if host.is_empty() { String::new() } else { (self.site_of)(&host) };
        let mut flags = 0;
        for (filter, flag) in &self.page_exceptions {
            if flags & flag == *flag || !filter.domains.as_ref().is_none_or(|d| d.allows(&host, &site)) {
                continue;
            }
            if filter.matches_address(if filter.match_case { url } else { &lower }) {
                flags |= flag;
            }
        }
        let site_wildcard = format!("{}.*", site.split('.').next().unwrap_or(""));
        PageContext {
            url: url.to_string(),
            host,
            site,
            site_wildcard,
            allow_all: flags & PAGE_DOCUMENT != 0,
            no_hiding: flags & (PAGE_DOCUMENT | PAGE_ELEMHIDE) != 0,
            no_generic_hiding: flags & PAGE_GENERICHIDE != 0,
        }
    }

    /// Whether a request for `url`, of kind `kind` (see [`kind`]), made by `page` should be blocked.
    pub fn should_block(&self, url: &str, kind: u16, page: &PageContext) -> bool {
        self.block(url, kind, page).is_some()
    }

    /// The lists' answer to a request for `url`, of kind `kind`, made by `page`: None to let it through.
    pub fn block(&self, url: &str, kind: u16, page: &PageContext) -> Option<Block> {
        if page.allow_all {
            return None;
        }
        let lower = url.to_lowercase();
        if !lower.starts_with("http://") && !lower.starts_with("https://") {
            return None;
        }
        let host = host_of(&lower);
        if host.is_empty() {
            return None;
        }
        let request = Request::new(url, &lower, &host, kind, self.site_of);
        if !self.important.is_empty() {
            if let Some(hit) = self.important.find_first(&request, page) {
                return Some(Block { redirect: hit.redirect.clone() });
            }
        }
        if !self.redirects.is_empty() {
            if let Some(hit) = self.redirects.find_first(&request, page) {
                if self.exceptions.any_match(&request, page) {
                    return None;
                }
                return Some(Block { redirect: hit.redirect.clone() });
            }
        }
        if !self.blocking.any_match(&request, page) {
            return None;
        }
        if self.exceptions.any_match(&request, page) {
            return None;
        }
        Some(Block { redirect: None })
    }

    /// Whether a new window opening `url` from `page` is an ad pop-up.
    pub fn should_block_popup(&self, url: &str, page: &PageContext) -> bool {
        if page.allow_all {
            return false;
        }
        let lower = url.to_lowercase();
        let host = host_of(&lower);
        if host.is_empty() {
            return false;
        }
        let request = Request::new(url, &lower, &host, kind::UNKNOWN, self.site_of);
        let popup = |f: &&NetworkFilter| {
            f.allowed_on(page)
                && f.third_party.is_none_or(|third| third == request.is_third_party(page))
                && f.matches_target(&request)
                && f.matches_address(if f.match_case { url } else { &lower })
        };
        match self.popups.iter().find(popup) {
            None => false,
            Some(blocking) => blocking.important || !self.popup_exceptions.iter().any(|f| popup(&f)),
        }
    }

    /// Whether `url` is a page the lists keep the person from (`$document`: uBlock's badware, scam and
    /// fake-download sites), unless the lists also let that page show everything.
    pub fn is_blocked_page(&self, url: &str, page: &PageContext) -> bool {
        if page.allow_all {
            return false;
        }
        let lower = url.to_lowercase();
        if !lower.starts_with("http://") && !lower.starts_with("https://") {
            return false;
        }
        let host = host_of(&lower);
        if host.is_empty() {
            return false;
        }
        let request = Request::new(url, &lower, &host, kind::UNKNOWN, self.site_of);
        self.documents.any_match(&request, page) && !self.page(url).allow_all
    }

    /// Whether the page should be stopped from going to `url`, or a window from opening it: an ad pop-up by the
    /// lists, an address on a host the lists block outright (`||ads.example^`, rules for every kind of request), as
    /// uBlock Origin blocks such a page, or a page the lists keep people from ([`FilterEngine::is_blocked_page`]).
    pub fn should_block_navigation(&self, url: &str, page: &PageContext) -> bool {
        self.should_block_popup(url, page)
            || self.should_block(url, kind::UNKNOWN, page)
            || self.is_blocked_page(url, page)
    }

    /// The scriptlets to run in a document at `frame` (the page itself, or a frame's own address), each its name then
    /// its arguments. `top` is the page the frame is in, for rules written for a page's frames (`example.com>>##+js`).
    pub fn scriptlets(&self, frame: &PageContext, top: Option<&PageContext>) -> Vec<Vec<String>> {
        if frame.allow_all || top.is_some_and(|t| t.allow_all) {
            return Vec::new();
        }
        self.scriptlets.for_page(frame, top)
    }

    /// CSS hiding what the lists hide on `page` whatever it holds: rules for its site, and the few rules for every
    /// site that cannot be looked up by a class or id. Empty when nothing is hidden there.
    pub fn page_css(&self, page: &PageContext) -> String {
        if page.allow_all || page.no_hiding {
            return String::new();
        }
        self.cosmetics.page_css(page)
    }

    /// CSS hiding the rules for every site that start with one of `names` (`.class` or `#id` on the page).
    pub fn generic_css<'a>(&self, page: &PageContext, names: impl IntoIterator<Item = &'a str>) -> String {
        if !self.hides_generically(page) {
            return String::new();
        }
        self.cosmetics.generic_css(page, names)
    }

    /// The procedural selectors for `page` (uBlock Origin's `:has-text()`, `:upward()`...), which the page script runs
    /// (`chaya-hide`); empty where nothing is hidden.
    pub fn procedural(&self, page: &PageContext) -> Vec<String> {
        if page.allow_all || page.no_hiding {
            return Vec::new();
        }
        self.cosmetics.procedural(page)
    }

    /// Whether rules for every site apply on `page`, so it is worth reporting its classes and ids.
    pub fn hides_generically(&self, page: &PageContext) -> bool {
        !(page.allow_all || page.no_hiding || page.no_generic_hiding)
    }
}

fn is_token_char(c: u8) -> bool {
    c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'%'
}

/// The words of a lower-case address, as rules are indexed by them.
fn words(lower: &str) -> impl Iterator<Item = &str> {
    lower.split(|c: char| !c.is_ascii() || !is_token_char(c as u8)).filter(|w| !w.is_empty())
}

/// The word of `pattern` to index a rule by: a run of letters and digits that is a whole word in any address the
/// rule matches, so it is bounded by separators or anchors and never by a `*`. The longest uncommon one, or None
/// when there is none.
pub(crate) fn best_token(pattern: &str, anchored_start: bool, anchored_end: bool) -> Option<String> {
    let lower = pattern.to_lowercase();
    let bytes = lower.as_bytes();
    let mut best: Option<&str> = None;
    let mut best_score = 0;
    let mut start: Option<usize> = None;
    for i in 0..=bytes.len() {
        let word = i < bytes.len() && is_token_char(bytes[i]);
        match (word, start) {
            (true, None) => start = Some(i),
            (false, Some(s)) => {
                let left_bounded = if s == 0 { anchored_start } else { bytes[s - 1] != b'*' };
                let right_bounded = if i == bytes.len() { anchored_end } else { bytes[i] != b'*' };
                if left_bounded && right_bounded && i - s >= 2 {
                    let candidate = &lower[s..i];
                    let score = (i - s) + if COMMON_WORDS.contains(&candidate) { 0 } else { 100 };
                    if score > best_score {
                        best = Some(candidate);
                        best_score = score;
                    }
                }
                start = None;
            }
            _ => {}
        }
    }
    best.map(str::to_string)
}

/// One item of a regular expression, as [`regex_token`] reads it.
#[derive(Clone, Copy, PartialEq)]
enum Item {
    Char(u8),
    Any,
    Start,
    End,
}

/// A word every address the regular expression `source` matches holds whole, to index the rule by: a run of letters
/// and digits written plainly, outside any group or class and not made optional, with a separator written plainly on
/// each side (`\/`, `\.`, `=`, `-`) or the start or end of the address. None when there is no such word, or the
/// expression has an alternative at its top.
pub(crate) fn regex_token(source: &str) -> Option<String> {
    let s = source.as_bytes();
    let mut items: Vec<Item> = Vec::new();
    let mut optional: Vec<bool> = Vec::new();
    let mut i = 0;
    while i < s.len() {
        let item = match s[i] {
            b'\\' => {
                let &next = s.get(i + 1)?;
                i += 2;
                // \d, \w, \b, \x2f... stand for more than one character; \/ and \. for themselves.
                if next.is_ascii_alphanumeric() {
                    Item::Any
                } else {
                    Item::Char(next)
                }
            }
            b'[' => {
                i = end_of_class(s, i);
                Item::Any
            }
            b'(' => {
                let mut depth = 1;
                i += 1;
                while i < s.len() && depth > 0 {
                    match s[i] {
                        b'\\' => i += 1,
                        b'[' => i = end_of_class(s, i) - 1,
                        b'(' => depth += 1,
                        b')' => depth -= 1,
                        _ => {}
                    }
                    i += 1;
                }
                Item::Any
            }
            b'|' => return None,
            b'^' => {
                i += 1;
                if items.is_empty() {
                    Item::Start
                } else {
                    Item::Any
                }
            }
            b'$' => {
                i += 1;
                Item::End
            }
            b'?' | b'*' | b'+' => {
                if let Some(last) = optional.last_mut() {
                    *last = true;
                }
                i += 1;
                continue;
            }
            b'{' => {
                if let Some(last) = optional.last_mut() {
                    *last = true;
                }
                i += s[i..].iter().position(|&c| c == b'}')? + 1;
                continue;
            }
            b'.' => {
                i += 1;
                Item::Any
            }
            c => {
                i += 1;
                Item::Char(c.to_ascii_lowercase())
            }
        };
        items.push(item);
        optional.push(false);
    }
    let is_word = |k: usize| !optional[k] && matches!(items[k], Item::Char(c) if is_token_char(c));
    let is_separator = |k: usize| !optional[k] && matches!(items[k], Item::Char(c) if !is_token_char(c));
    let mut best: Option<String> = None;
    let mut best_score = 0;
    let mut start: Option<usize> = None;
    for k in 0..=items.len() {
        if k < items.len() && is_word(k) {
            start.get_or_insert(k);
            continue;
        }
        let Some(first) = start.take() else { continue };
        let left = first > 0 && (items[first - 1] == Item::Start || is_separator(first - 1));
        let right = k < items.len() && (items[k] == Item::End || is_separator(k));
        if left && right && k - first >= 3 {
            let word: String =
                items[first..k].iter().map(|item| if let Item::Char(c) = item { *c as char } else { '?' }).collect();
            let score = word.len() + if COMMON_WORDS.contains(&word.as_str()) { 0 } else { 100 };
            if score > best_score {
                best = Some(word);
                best_score = score;
            }
        }
    }
    best
}

/// Where the character class opening at `open` ends: just after its `]`.
fn end_of_class(s: &[u8], open: usize) -> usize {
    let mut i = open + 1;
    if s.get(i) == Some(&b'^') {
        i += 1;
    }
    if s.get(i) == Some(&b']') {
        i += 1;
    }
    while i < s.len() && s[i] != b']' {
        if s[i] == b'\\' {
            i += 1;
        }
        i += 1;
    }
    (i + 1).min(s.len())
}

/// A rule's text for comparing with a `$badfilter`: its options in one order. A `$badfilter` rule names the rule it
/// takes back exactly, give or take the order of its options.
fn normalized(line: &str) -> String {
    let body = line.trim().trim_end_matches(['$', ',']);
    if body.len() >= 2 && body.starts_with('/') && body.ends_with('/') {
        return body.to_string();
    }
    let Some(dollar) = body.rfind('$') else { return body.to_string() };
    let mut options: Vec<&str> = body[dollar + 1..].split(',').map(str::trim).filter(|o| !o.is_empty()).collect();
    options.sort_unstable();
    if options.is_empty() {
        body[..dollar].to_string()
    } else {
        format!("{}${}", &body[..dollar], options.join(","))
    }
}

/// The `badfilter` option of a rule, as its own option (not part of another's name or value).
fn badfilter_removed(line: &str) -> Option<String> {
    let dollar = line.rfind('$')?;
    let options: Vec<&str> = line[dollar + 1..].split(',').collect();
    if !options.iter().any(|o| o.trim() == "badfilter") {
        return None;
    }
    let kept: Vec<&str> = options.into_iter().filter(|o| o.trim() != "badfilter").collect();
    Some(if kept.iter().all(|o| o.trim().is_empty()) {
        line[..dollar].to_string()
    } else {
        format!("{}${}", &line[..dollar], kept.join(","))
    })
}

/// The conditions of a list's `!#if` lines, as uBlock Origin answers them on a desktop Chromium (WebView2 is
/// Microsoft Edge's): without HTML filtering or IP addresses. Names it does not know are false, as uBlock reads them.
pub(crate) fn condition_holds(expression: &str) -> bool {
    const TRUE: [&str; 3] = ["env_chromium", "cap_user_stylesheet", "ext_ublock"];
    struct Parser<'a> {
        text: &'a [u8],
        at: usize,
    }
    impl Parser<'_> {
        fn skip(&mut self) {
            while self.text.get(self.at) == Some(&b' ') {
                self.at += 1;
            }
        }
        fn take(&mut self, token: &str) -> bool {
            self.skip();
            if !self.text[self.at..].starts_with(token.as_bytes()) {
                return false;
            }
            self.at += token.len();
            true
        }
        fn or(&mut self) -> bool {
            let mut value = self.and();
            while self.take("||") {
                value = self.and() || value;
            }
            value
        }
        fn and(&mut self) -> bool {
            let mut value = self.unary();
            while self.take("&&") {
                value = self.unary() && value;
            }
            value
        }
        fn unary(&mut self) -> bool {
            self.skip();
            if self.take("!") {
                return !self.unary();
            }
            if self.take("(") {
                let value = self.or();
                self.take(")");
                return value;
            }
            let start = self.at;
            while self.text.get(self.at).is_some_and(|c| c.is_ascii_alphanumeric() || *c == b'_') {
                self.at += 1;
            }
            let name = std::str::from_utf8(&self.text[start..self.at]).unwrap_or("");
            TRUE.contains(&name)
        }
    }
    Parser { text: expression.trim().as_bytes(), at: 0 }.or()
}

/// Collects rules line by line, then builds the engine.
pub struct Builder {
    site_of: SiteOf,
    important: Rules,
    redirects: Rules,
    blocking: Rules,
    exceptions: Rules,
    documents: Rules,
    popups: Vec<NetworkFilter>,
    popup_exceptions: Vec<NetworkFilter>,
    page_exceptions: Vec<(NetworkFilter, u8)>,
    cosmetics: cosmetic::Builder,
    scriptlets: scriptlets::Builder,
    /// Network rules, read once every list is in so a `$badfilter` can take back a rule from any list.
    network_lines: Vec<String>,
    bad_filters: HashSet<String>,
    /// The `!#if` blocks the line being read is in: whether each one's lines apply.
    conditions: Vec<bool>,
    /// Whether the list being read is one of uBlock Origin's own, which may use the scriptlets uBlock keeps for them
    /// (`trusted-...`).
    trusted: bool,
    count: usize,
}

impl Builder {
    pub fn new(site_of: SiteOf) -> Builder {
        Builder {
            site_of,
            important: Rules::default(),
            redirects: Rules::default(),
            blocking: Rules::default(),
            exceptions: Rules::default(),
            documents: Rules::default(),
            popups: Vec::new(),
            popup_exceptions: Vec::new(),
            page_exceptions: Vec::new(),
            cosmetics: cosmetic::Builder::default(),
            scriptlets: scriptlets::Builder::default(),
            network_lines: Vec::new(),
            bad_filters: HashSet::new(),
            conditions: Vec::new(),
            trusted: false,
            count: 0,
        }
    }

    /// Whether the lines added next come from one of uBlock Origin's own lists.
    pub fn set_trusted(&mut self, trusted: bool) {
        self.trusted = trusted;
    }

    /// Adds one line of a list; comments, blank lines and rules this engine does not support are skipped.
    pub fn add(&mut self, line: &str) {
        let line = line.trim();
        if line.starts_with("!#") {
            self.directive(line);
            return;
        }
        if self.conditions.last() == Some(&false) {
            return;
        }
        if line.is_empty() || line.starts_with('!') || line.starts_with('[') {
            return;
        }
        if let Some(separator) = cosmetic::separator_in(line) {
            let after = line.find(separator).map_or("", |at| &line[at + separator.len()..]);
            let added = if after.starts_with("+js(") {
                self.scriptlets.add(line, separator, self.trusted)
            } else {
                self.cosmetics.add(line, separator)
            };
            if added {
                self.count += 1;
            }
            return;
        }
        // Scriptlet and CSS-injecting rules in AdGuard's syntax (`#$#`, `#%#`...) are not applied.
        if is_other_cosmetic(line) {
            return;
        }
        if line.contains("badfilter") {
            if let Some(taken_back) = badfilter_removed(line) {
                self.bad_filters.insert(normalized(&taken_back));
                return;
            }
        }
        self.network_lines.push(line.to_string());
    }

    /// Adds a whole list; an `!#if` it leaves open ends with it.
    pub fn add_list<'a>(&mut self, lines: impl IntoIterator<Item = &'a str>) {
        for line in lines {
            self.add(line);
        }
        self.end_list();
    }

    /// The list being read line by line ([`Builder::add`]) has ended: an `!#if` it left open ends with it.
    pub fn end_list(&mut self) {
        self.conditions.clear();
    }

    pub fn build(mut self) -> FilterEngine {
        let lines = std::mem::take(&mut self.network_lines);
        for line in &lines {
            if !self.bad_filters.is_empty() && self.bad_filters.contains(&normalized(line)) {
                continue;
            }
            if self.add_network(line) {
                self.count += 1;
            }
        }
        FilterEngine {
            site_of: self.site_of,
            important: self.important,
            redirects: self.redirects,
            blocking: self.blocking,
            exceptions: self.exceptions,
            documents: self.documents,
            popups: self.popups,
            popup_exceptions: self.popup_exceptions,
            page_exceptions: self.page_exceptions,
            cosmetics: self.cosmetics.build(),
            scriptlets: self.scriptlets.build(),
            rule_count: self.count,
        }
    }

    /// `!#if`, `!#else` and `!#endif`; other `!#` lines (an `!#include` left in a list) are comments.
    fn directive(&mut self, line: &str) {
        let outer = self.conditions.last().copied().unwrap_or(true);
        if let Some(expression) = line.strip_prefix("!#if") {
            if expression.is_empty() || expression.starts_with(' ') {
                self.conditions.push(outer && condition_holds(expression));
            }
        } else if line.starts_with("!#else") {
            let n = self.conditions.len();
            if n > 0 {
                let enclosing = n < 2 || self.conditions[n - 2];
                self.conditions[n - 1] = enclosing && !self.conditions[n - 1];
            }
        } else if line.starts_with("!#endif") {
            self.conditions.pop();
        }
    }

    fn add_network(&mut self, line: &str) -> bool {
        let (exception, line) = match line.strip_prefix("@@") {
            Some(rest) => (true, rest),
            None => (false, line),
        };
        let whole_regex = line.len() >= 2 && line.starts_with('/') && line.ends_with('/');
        let (body, options) = match line.rfind('$') {
            Some(dollar) if !whole_regex => (&line[..dollar], &line[dollar + 1..]),
            _ => (line, ""),
        };
        let is_regex = body.len() >= 2 && body.starts_with('/') && body.ends_with('/');

        let (mut positive, mut negative) = (0u16, 0u16);
        let mut third_party = None;
        let mut domains = None;
        let (mut important, mut match_case, mut popup, mut document, mut all) = (false, false, false, false, false);
        let mut page_flags = 0u8;
        let mut deny_allow = None;
        let mut to = None;
        let mut redirect: Option<String> = None;
        for raw in options.split(',') {
            let option = raw.trim();
            if option.is_empty() {
                continue;
            }
            let (negated, option) = match option.strip_prefix('~') {
                Some(rest) => (true, rest),
                None => (false, option),
            };
            let (name, value) = option.split_once('=').unwrap_or((option, ""));
            let name = name.to_lowercase();
            if let Some(kind) = kind::of_option(&name) {
                if negated {
                    negative |= kind;
                } else {
                    positive |= kind;
                }
                continue;
            }
            match name.as_str() {
                "third-party" | "3p" | "strict3p" => third_party = Some(!negated),
                "first-party" | "1p" | "strict1p" => third_party = Some(negated),
                "domain" | "from" => domains = DomainConstraint::parse(value, '|'),
                "to" => match DomainConstraint::parse(value, '|') {
                    Some(c) => to = Some(c),
                    None => return false,
                },
                "denyallow" => {
                    let hosts: Vec<String> = value
                        .to_lowercase()
                        .split('|')
                        .map(|h| h.trim().to_string())
                        .filter(|h| !h.is_empty() && !h.starts_with('~'))
                        .collect();
                    if hosts.is_empty() {
                        return false;
                    }
                    deny_allow = Some(hosts);
                }
                "important" => important = true,
                "match-case" => match_case = true,
                "popup" => popup = true,
                "document" | "doc" if exception => page_flags |= PAGE_DOCUMENT,
                "document" | "doc" => document = true,
                "elemhide" | "ehide" if exception => page_flags |= PAGE_ELEMHIDE,
                "generichide" | "ghide" if exception => page_flags |= PAGE_GENERICHIDE,
                // A blocking rule that hands the page a harmless stand-in: the stand-in when Chaya has it.
                "redirect" if !exception => {
                    redirect = Some(value.to_lowercase().split(':').next().unwrap_or("").to_string());
                }
                "empty" if !exception => redirect = Some("empty".into()),
                "mp4" if !exception => redirect = Some("noopmp4-1s".into()),
                // Every kind of request, and pop-ups and pages too.
                "all" => all = true,
                // Rewrites, redirect-rule, csp, removeparam, method, header, elemhide on a blocking rule...
                _ => return false,
            }
        }

        let mut pattern = body;
        let (mut host_anchored, mut start_anchored, mut end_anchored) = (false, false, false);
        let mut regex = None;
        if is_regex {
            let source = &body[1..body.len() - 1];
            if source.is_empty() {
                return false;
            }
            // A regular expression with nothing to narrow it would be tried on every address of every page.
            let narrowed = domains.is_some() || to.is_some() || positive != 0 || third_party.is_some() || popup;
            if !narrowed && page_flags == 0 && regex_token(source).is_none() {
                return false;
            }
            let Some(compiled) = RegexRule::compile(source, match_case) else {
                return false;
            };
            regex = Some(Arc::new(compiled));
        } else {
            if let Some(rest) = pattern.strip_prefix("||") {
                host_anchored = true;
                pattern = rest;
            } else if let Some(rest) = pattern.strip_prefix('|') {
                start_anchored = true;
                pattern = rest;
            }
            if let Some(rest) = pattern.strip_suffix('|') {
                end_anchored = true;
                pattern = rest;
            }
            if !host_anchored && !start_anchored {
                pattern = pattern.trim_start_matches('*');
            }
            if !end_anchored {
                pattern = pattern.trim_end_matches('*');
            }
        }
        let pattern = if is_regex {
            String::new()
        } else if match_case {
            pattern.to_string()
        } else {
            pattern.to_lowercase()
        };
        // A rule matching everything with nothing to narrow it would block the web; lists never mean that.
        if !is_regex && pattern.is_empty() && domains.is_none() && to.is_none() && !popup && page_flags == 0 {
            return false;
        }

        let any_kind = positive == 0 && negative == 0;
        let kinds = match (positive, negative) {
            (0, 0) => kind::ALL,
            (0, negative) => kind::ALL & !negative,
            (positive, _) => positive,
        };
        let filter = NetworkFilter {
            pattern,
            host_anchored,
            start_anchored,
            end_anchored,
            match_case,
            kinds,
            any_kind,
            third_party,
            domains,
            important,
            deny_allow,
            to,
            redirect,
            regex,
        };

        if page_flags != 0 {
            self.page_exceptions.push((filter, page_flags));
            return true;
        }
        if popup || all {
            let list = if exception { &mut self.popup_exceptions } else { &mut self.popups };
            list.push(filter.clone());
        }
        // Whole pages are never blocked as a request, only as a place the page or a pop-up sends the person.
        if (document || all) && !exception {
            self.documents.add(filter.clone());
        }
        // A rule only for pop-ups or pages (`$popup`, `$doc`) leaves the page's own requests alone.
        if all || !any_kind || !(popup || document) {
            let rules = if exception {
                &mut self.exceptions
            } else if filter.important {
                &mut self.important
            } else if filter.redirect.is_some() {
                &mut self.redirects
            } else {
                &mut self.blocking
            };
            rules.add(filter);
        }
        true
    }
}

/// `#?#`, `#$#`, `#%#` and their `#@` exceptions.
fn is_other_cosmetic(line: &str) -> bool {
    let bytes = line.as_bytes();
    bytes.iter().enumerate().any(|(i, &c)| {
        if c != b'#' {
            return false;
        }
        let mut j = i + 1;
        if bytes.get(j) == Some(&b'@') {
            j += 1;
        }
        matches!(bytes.get(j), Some(b'?' | b'$' | b'%')) && bytes.get(j + 1) == Some(&b'#')
    })
}

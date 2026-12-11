//! Scriptlet rules (`example.com##+js(set-constant, ads.enabled, false)`), the part of uBlock Origin's lists that runs
//! a small script at the start of a page: it turns off an ad's property, stops a pop-under's `window.open`, or takes
//! the ads out of a video player's data before the player reads it. The phone's `ScriptletRules`, ported: only
//! scriptlets Chaya's own script carries (`app/src/main/assets/adblock/chaya_scriptlets.js`, which both apps run) are
//! kept, by their full names; the rest are skipped. The ones uBlock keeps for its own lists (`trusted-...`, which
//! rewrite what a page reads) are kept only from those lists.
//!
//! A site written `example.com>>` means the frames inside that site's pages too, whatever their own address.
//!
//! Exceptions: `example.com#@#+js(name, args)` turns that one off on the site, `example.com#@#+js()` all of them.

use std::collections::{HashMap, HashSet};

use super::cosmetic::suffixes_of;
use super::filter::covers;
use super::PageContext;

/// Every scriptlet chaya_scriptlets.js carries: its full name, then the other names the lists use for it.
pub(crate) const NAMES: &[&[&str]] = &[
    &["set-constant", "set"],
    &["abort-on-property-read", "aopr"],
    &["abort-on-property-write", "aopw"],
    &["abort-current-script", "acs", "abort-current-inline-script", "acis"],
    &["addEventListener-defuser", "aeld", "prevent-addEventListener"],
    &["no-setTimeout-if", "nostif", "prevent-setTimeout", "setTimeout-defuser"],
    &["no-setInterval-if", "nosiif", "prevent-setInterval", "setInterval-defuser"],
    &["no-window-open-if", "nowoif", "prevent-window-open", "window.open-defuser"],
    &["json-prune"],
    &["json-prune-fetch-response", "jpfr"],
    &["json-prune-xhr-response", "jpxr"],
    &["no-fetch-if", "prevent-fetch"],
    &["no-xhr-if", "prevent-xhr"],
    &["nano-setTimeout-booster", "nano-stb"],
    &["nano-setInterval-booster", "nano-sib"],
    &["remove-attr", "ra"],
    &["remove-class", "rc"],
    &["remove-node-text", "rmnt"],
    &["noeval-if", "prevent-eval-if", "noeval"],
    &["abort-on-stack-trace", "aost"],
    &["nowebrtc"],
    &["set-cookie"],
    &["remove-cookie", "cookie-remover"],
    &["set-local-storage-item"],
    &["set-session-storage-item"],
    &["href-sanitizer"],
    &["xml-prune"],
    &["m3u-prune"],
    &["refresh-defuser"],
    &["no-requestAnimationFrame-if", "norafif", "prevent-requestAnimationFrame"],
    &["disable-newtab-links"],
    &["popads-dummy"],
    &["nobab", "bab-defuser"],
    &["nofab", "fuckadblock.js-3.2.0"],
    // JSONPath edits (uBlock Origin's YouTube rules): without a value written, they only take things out.
    &["json-edit"],
    &["json-edit-fetch-response"],
    &["json-edit-xhr-response"],
    &["json-edit-fetch-request"],
    &["json-edit-xhr-request"],
    &["edit-inbound-object"],
    &["edit-outbound-object"],
    // uBlock Origin keeps these for its own lists: they write whatever the rule says into the page.
    &["trusted-set-constant", "trusted-set"],
    &["trusted-replace-xhr-response"],
    &["trusted-replace-fetch-response", "trusted-rpfr"],
    &["trusted-replace-node-text", "trusted-rpnt", "replace-node-text", "rpnt"],
    &["trusted-set-cookie"],
    &["trusted-set-local-storage-item"],
    &["trusted-set-session-storage-item"],
    &["trusted-prevent-xhr"],
    &["trusted-prevent-fetch"],
    &["trusted-prevent-dom-bypass"],
    &["trusted-json-edit"],
    &["trusted-json-edit-fetch-response"],
    &["trusted-json-edit-xhr-response"],
    &["trusted-json-edit-fetch-request"],
    &["trusted-json-edit-xhr-request"],
    &["trusted-edit-inbound-object"],
    &["trusted-edit-outbound-object"],
];

/// The scriptlets Chaya runs on every page and frame, before the lists' own (see chaya_scriptlets.js): its guard
/// against pop-ups and redirects nobody asked for, the emptying of video ads' data, and YouTube's ad skipping.
pub const BUILT_IN: [&str; 3] = ["chaya-guard", "chaya-video-ads", "chaya-youtube"];

/// Chaya's script that runs a document's procedural element-hiding rules, given as its arguments.
pub const HIDE: &str = "chaya-hide";

/// The full name of the scriptlet a list calls `name`, or None when Chaya does not carry it.
pub(crate) fn full_name(name: &str) -> Option<&'static str> {
    let name = name.strip_suffix(".js").unwrap_or(name);
    NAMES.iter().find(|names| names.contains(&name)).map(|names| names[0])
}

/// One scriptlet, the sites it is not for, and its key (name and arguments) for exceptions.
struct SiteScriptlet {
    call: Vec<String>,
    except: Vec<String>,
    key: String,
}

impl SiteScriptlet {
    fn new(call: Vec<String>, except: Vec<String>) -> SiteScriptlet {
        let key = call.join("\u{0}");
        SiteScriptlet { call, except, key }
    }

    fn excepted_on(&self, page: &PageContext) -> bool {
        self.except.iter().any(|d| covers(d, &page.host, &page.site))
    }
}

pub(crate) struct ScriptletRules {
    by_site: HashMap<String, Vec<usize>>,
    /// Rules for the frames inside a site's pages (`example.com>>`), by that site.
    frames_by_site: HashMap<String, Vec<usize>>,
    generic: Vec<usize>,
    rules: Vec<SiteScriptlet>,
    exceptions_by_site: HashMap<String, HashSet<String>>,
    off_by_site: HashSet<String>,
}

impl ScriptletRules {
    /// The scriptlets for a document at `page` (inside `top` when it is a frame), each its name then its arguments,
    /// once each, in the lists' order.
    pub fn for_page(&self, page: &PageContext, top: Option<&PageContext>) -> Vec<Vec<String>> {
        let names = names_of(page);
        if names.iter().any(|n| self.off_by_site.contains(n)) {
            return Vec::new();
        }
        let excepted: HashSet<&str> =
            names.iter().filter_map(|n| self.exceptions_by_site.get(n)).flatten().map(String::as_str).collect();
        let mut seen: HashSet<&str> = HashSet::new();
        let mut out = Vec::new();
        let mut take = |index: usize, on: &PageContext, out: &mut Vec<Vec<String>>| {
            let rule = &self.rules[index];
            if excepted.contains(rule.key.as_str()) || rule.excepted_on(on) || !seen.insert(rule.key.as_str()) {
                return;
            }
            out.push(rule.call.clone());
        };
        for &index in &self.generic {
            take(index, page, &mut out);
        }
        for name in &names {
            for &index in self.by_site.get(name).into_iter().flatten() {
                take(index, page, &mut out);
            }
        }
        if let Some(top) = top.filter(|_| !self.frames_by_site.is_empty()) {
            for name in names_of(top) {
                for &index in self.frames_by_site.get(&name).into_iter().flatten() {
                    take(index, top, &mut out);
                }
            }
        }
        out
    }
}

fn names_of(page: &PageContext) -> Vec<String> {
    let any_ending = format!("{}.*", page.site.split('.').next().unwrap_or(""));
    suffixes_of(&page.host).chain(std::iter::once(any_ending)).collect()
}

#[derive(Default)]
pub(crate) struct Builder {
    by_site: HashMap<String, Vec<usize>>,
    frames_by_site: HashMap<String, Vec<usize>>,
    generic: Vec<usize>,
    rules: Vec<SiteScriptlet>,
    exceptions_by_site: HashMap<String, HashSet<String>>,
    off_by_site: HashSet<String>,
}

impl Builder {
    /// Adds a `##+js(...)` or `#@#+js(...)` rule (`separator` is `##` or `#@#`) from a list that is `trusted` or not;
    /// false when it is not one, or names a scriptlet Chaya does not carry or that the list may not use.
    pub fn add(&mut self, line: &str, separator: &str, trusted: bool) -> bool {
        let Some(at) = line.find(separator) else { return false };
        let body = line[at + separator.len()..].trim();
        let Some(inside) = body.strip_prefix("+js(").and_then(|b| b.strip_suffix(')')) else { return false };
        let sites: Vec<String> =
            line[..at].split(',').map(|s| s.trim().to_lowercase()).filter(|s| !s.is_empty()).collect();
        let include: Vec<&str> = sites.iter().map(String::as_str).filter(|s| !s.starts_with('~')).collect();
        let except: Vec<String> =
            sites.iter().filter_map(|s| s.strip_prefix('~')).map(|s| s.trim_end_matches(">>").to_string()).collect();
        let args = parse_arguments(inside);

        if separator == "#@#" {
            // An exception everywhere is not something the lists rely on.
            if include.is_empty() {
                return false;
            }
            let names = include.iter().map(|s| s.trim_end_matches(">>").to_string());
            if args.is_empty() {
                self.off_by_site.extend(names);
                return true;
            }
            let Some(call) = canonical(args, true) else { return false };
            let key = SiteScriptlet::new(call, Vec::new()).key;
            for name in names {
                self.exceptions_by_site.entry(name).or_default().insert(key.clone());
            }
            return true;
        }
        let Some(call) = canonical(args, trusted) else { return false };
        let index = self.rules.len();
        self.rules.push(SiteScriptlet::new(call, except));
        if include.is_empty() {
            self.generic.push(index);
        }
        for site in include {
            match site.strip_suffix(">>") {
                Some(name) => {
                    self.by_site.entry(name.to_string()).or_default().push(index);
                    self.frames_by_site.entry(name.to_string()).or_default().push(index);
                }
                None => self.by_site.entry(site.to_string()).or_default().push(index),
            }
        }
        true
    }

    pub fn build(self) -> ScriptletRules {
        ScriptletRules {
            by_site: self.by_site,
            frames_by_site: self.frames_by_site,
            generic: self.generic,
            rules: self.rules,
            exceptions_by_site: self.exceptions_by_site,
            off_by_site: self.off_by_site,
        }
    }
}

/// `args` with its first item, the scriptlet's name, made the full name; None when Chaya does not carry it, or it
/// is one only uBlock Origin's own lists may use and the list is not `trusted`.
fn canonical(mut args: Vec<String>, trusted: bool) -> Option<Vec<String>> {
    let full = full_name(args.first()?)?;
    if full.starts_with("trusted-") && !trusted {
        return None;
    }
    args[0] = full.to_string();
    Some(args)
}

/// The arguments of `+js(...)`: split at commas (a `\,` is a comma inside one), trimmed, and unquoted when one is
/// wrapped whole in matching quotes.
pub(crate) fn parse_arguments(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut current = String::new();
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '\\' if chars.peek() == Some(&',') => {
                current.push(',');
                chars.next();
            }
            ',' => {
                out.push(unquote(current.trim()));
                current.clear();
            }
            _ => current.push(c),
        }
    }
    let last = current.trim();
    if !last.is_empty() || !out.is_empty() {
        out.push(unquote(last));
    }
    out
}

fn unquote(arg: &str) -> String {
    let bytes = arg.as_bytes();
    if bytes.len() >= 2 && bytes[0] == bytes[bytes.len() - 1] && matches!(bytes[0], b'\'' | b'"' | b'`') {
        return arg[1..arg.len() - 1].to_string();
    }
    arg.to_string()
}

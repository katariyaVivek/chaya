//! Element-hiding rules (`example.com##.ad-box`, `##.ad-banner`, exceptions `example.com#@#.ad-banner`), turned
//! into CSS that sets `display: none` on what they select. uBlock Origin's `:remove()` hides as well, and its
//! `:style(...)` sets the style it names instead (`##.player-ad:style(height: 0 !important)`).
//!
//! A site's rules that CSS cannot apply alone, uBlock Origin's procedural selectors
//! (`example.com##.post:has-text(Sponsored)`, `#?#div:-abp-has(> .adv)`), are kept apart ([`CosmeticRules::procedural`]):
//! the page script runs them (`chaya-hide` in the phone's chaya_scriptlets.js). uBlock Origin applies them only on the
//! sites they name, and so does Chaya.

use std::collections::{HashMap, HashSet};

use super::filter::{covers, DomainConstraint};
use super::PageContext;

/// A page asking about more names than this at once gets answers for the first ones only.
pub(crate) const MAX_NAMES: usize = 4000;

/// Words that make a selector something CSS cannot apply alone (uBlock's procedural selectors).
const PROCEDURAL: [&str; 21] = [
    ":-abp-",
    ":has-text(",
    ":xpath(",
    ":matches-css",
    ":style(",
    ":remove(",
    ":upward(",
    ":min-text-length(",
    ":matches-path(",
    ":watch-attr(",
    ":others(",
    ":if(",
    ":if-not(",
    ":matches-attr(",
    ":matches-prop(",
    ":nth-ancestor(",
    ":remove-attr(",
    ":remove-class(",
    ":contains(",
    ":matches-media(",
    ":shadow(",
];

struct SiteRule {
    selector: String,
    /// Sites the rule is not for (`~live.example.com`).
    except: Vec<String>,
}

impl SiteRule {
    fn applies(&self, page: &PageContext) -> bool {
        !self.except.iter().any(|d| covers(d, &page.host, &page.site))
    }
}

pub(crate) struct CosmeticRules {
    /// Rules for particular sites, by each site they name.
    by_site: HashMap<String, Vec<SiteRule>>,
    /// Rules for every site that start with a class or id, by that `.class` or `#id`.
    generic_by_name: HashMap<String, Vec<String>>,
    /// Rules for every site that cannot be looked up by a class or id (`a[href^="https://ads."]`...).
    generic_always: Vec<String>,
    /// Rules for every site except some (`~example.com##.ad`).
    generic_except: Vec<SiteRule>,
    /// Exceptions for particular sites: selectors not hidden there, by site.
    exceptions_by_site: HashMap<String, HashSet<String>>,
    /// Procedural rules for particular sites, by each site they name.
    procedural_by_site: HashMap<String, Vec<SiteRule>>,
}

impl CosmeticRules {
    /// The procedural selectors for `page`'s site, less its exceptions, for the page script to run.
    pub fn procedural(&self, page: &PageContext) -> Vec<String> {
        if self.procedural_by_site.is_empty() {
            return Vec::new();
        }
        let excepted = self.exceptions_for(page);
        let mut out: Vec<String> = Vec::new();
        let keys = suffixes_of(&page.host).chain(std::iter::once(any_ending(&page.site)));
        for key in keys {
            for rule in self.procedural_by_site.get(&key).into_iter().flatten() {
                if rule.applies(page) && !excepted.contains(rule.selector.as_str()) && !out.contains(&rule.selector) {
                    out.push(rule.selector.clone());
                }
            }
        }
        out
    }

    pub fn page_css(&self, page: &PageContext) -> String {
        let excepted = self.exceptions_for(page);
        let mut out = String::new();
        // Rules for `example.*` are filed under the site's first label followed by ".*".
        let keys = suffixes_of(&page.host).chain(std::iter::once(any_ending(&page.site)));
        for key in keys {
            for rule in self.by_site.get(&key).into_iter().flatten() {
                if rule.applies(page) {
                    hide(&mut out, &rule.selector, &excepted);
                }
            }
        }
        if !page.no_generic_hiding {
            for selector in &self.generic_always {
                hide(&mut out, selector, &excepted);
            }
            for rule in &self.generic_except {
                if rule.applies(page) {
                    hide(&mut out, &rule.selector, &excepted);
                }
            }
        }
        out
    }

    pub fn generic_css<'a>(&self, page: &PageContext, names: impl IntoIterator<Item = &'a str>) -> String {
        let excepted = self.exceptions_for(page);
        let mut out = String::new();
        for name in names.into_iter().take(MAX_NAMES) {
            for selector in self.generic_by_name.get(name).into_iter().flatten() {
                hide(&mut out, selector, &excepted);
            }
        }
        out
    }

    fn exceptions_for(&self, page: &PageContext) -> HashSet<&str> {
        suffixes_of(&page.host)
            .chain(std::iter::once(any_ending(&page.site)))
            .filter_map(|key| self.exceptions_by_site.get(&key))
            .flatten()
            .map(String::as_str)
            .collect()
    }
}

fn any_ending(site: &str) -> String {
    format!("{}.*", site.split('.').next().unwrap_or(""))
}

fn hide(out: &mut String, rule: &str, excepted: &HashSet<&str>) {
    if excepted.contains(rule) {
        return;
    }
    // One rule per selector: a selector this browser cannot read then loses only its own rule.
    match rule.strip_suffix(')').and_then(|r| r.rfind(":style(").map(|at| (&r[..at], &r[at + 7..]))) {
        Some((selector, declarations)) => {
            out.push_str(selector);
            out.push('{');
            out.push_str(declarations);
            out.push_str("}\n");
        }
        None => {
            out.push_str(rule.strip_suffix(":remove()").unwrap_or(rule));
            out.push_str("{display:none!important}\n");
        }
    }
}

#[derive(Default)]
pub(crate) struct Builder {
    by_site: HashMap<String, Vec<SiteRule>>,
    generic_by_name: HashMap<String, Vec<String>>,
    generic_always: Vec<String>,
    generic_except: Vec<SiteRule>,
    exceptions_by_site: HashMap<String, HashSet<String>>,
    generic_exceptions: HashSet<String>,
    procedural_by_site: HashMap<String, Vec<SiteRule>>,
}

impl Builder {
    /// Adds a rule; false when it is one this engine does not apply. `separator` is `##`, `#@#`, or the same with
    /// `?` (`#?#`, `#@?#`, Adblock Plus's mark for a procedural selector).
    pub fn add(&mut self, line: &str, separator: &str) -> bool {
        let Some(at) = line.find(separator) else { return false };
        let sites = &line[..at];
        let selector = line[at + separator.len()..].trim();
        let plain = is_plain_selector(selector) || is_styled(selector);
        if !plain && !is_procedural(selector) {
            return false;
        }
        // `example.com>>` (that site's pages and their frames): the page itself is what Chaya styles.
        let names: Vec<String> = sites
            .split(',')
            .map(|s| s.trim().to_lowercase().trim_end_matches(">>").to_string())
            .filter(|s| !s.is_empty())
            .collect();
        let include: Vec<String> = names.iter().filter(|s| !s.starts_with('~')).cloned().collect();
        let except: Vec<String> = names.iter().filter_map(|s| s.strip_prefix('~')).map(str::to_string).collect();

        if separator.starts_with("#@") {
            if include.is_empty() {
                self.generic_exceptions.insert(selector.to_string());
            } else {
                for site in include {
                    self.exceptions_by_site.entry(site).or_default().insert(selector.to_string());
                }
            }
            return true;
        }
        if !plain {
            // As uBlock Origin: a procedural rule for every site is not applied.
            if include.is_empty() {
                return false;
            }
            for site in include {
                self.procedural_by_site
                    .entry(site)
                    .or_default()
                    .push(SiteRule { selector: selector.to_string(), except: except.clone() });
            }
            return true;
        }
        if !include.is_empty() {
            for site in include {
                self.by_site
                    .entry(site)
                    .or_default()
                    .push(SiteRule { selector: selector.to_string(), except: except.clone() });
            }
        } else if DomainConstraint::parse(sites, ',').is_some() {
            self.generic_except.push(SiteRule { selector: selector.to_string(), except });
        } else {
            match leading_name(selector) {
                Some(name) => self.generic_by_name.entry(name.to_string()).or_default().push(selector.to_string()),
                None => self.generic_always.push(selector.to_string()),
            }
        }
        true
    }

    pub fn build(mut self) -> CosmeticRules {
        let gone = &self.generic_exceptions;
        if !gone.is_empty() {
            self.generic_always.retain(|s| !gone.contains(s));
            self.generic_except.retain(|r| !gone.contains(&r.selector));
            for selectors in self.generic_by_name.values_mut() {
                selectors.retain(|s| !gone.contains(s));
            }
            for rules in self.procedural_by_site.values_mut() {
                rules.retain(|r| !gone.contains(&r.selector));
            }
        }
        CosmeticRules {
            by_site: self.by_site,
            generic_by_name: self.generic_by_name,
            generic_always: self.generic_always,
            generic_except: self.generic_except,
            exceptions_by_site: self.exceptions_by_site,
            procedural_by_site: self.procedural_by_site,
        }
    }
}

/// The hiding separator in `line` (`##`, `#@#`, `#?#` or `#@?#`), or None when it is not an element-hiding rule.
pub(crate) fn separator_in(line: &str) -> Option<&'static str> {
    let rest = &line[line.find('#')?..];
    ["#@#", "##", "#?#", "#@?#"].into_iter().find(|separator| rest.starts_with(separator))
}

/// A selector CSS can apply as it is. Scriptlets (`+js(...)`), HTML filters (`^...`) and procedural selectors are
/// not; neither is anything that could end the rule early and add CSS of its own.
pub(crate) fn is_plain_selector(selector: &str) -> bool {
    if selector.is_empty() || selector.starts_with("+js(") || selector.starts_with('^') {
        return false;
    }
    if selector.contains(['{', '}', '<', '\n', '\r', '\\']) || selector.contains("/*") {
        return false;
    }
    !PROCEDURAL.iter().any(|p| selector.contains(p))
}

const UNSAFE_STYLE: [&str; 11] =
    ["{", "}", "<", "\\", "/*", "url(", "image-set(", "@import", "expression(", "\n", "\r"];

/// A procedural selector the page script can run (`chaya-hide`): one with uBlock Origin's operators, and nothing that
/// could end the rule or load anything. The script reads it, and leaves out one it cannot.
pub(crate) fn is_procedural(selector: &str) -> bool {
    if selector.is_empty() || selector.starts_with("+js(") || selector.starts_with('^') {
        return false;
    }
    if selector.contains(['{', '}', '<', '\n', '\r']) || selector.contains(":shadow(") {
        return false;
    }
    if !PROCEDURAL.iter().any(|p| selector.contains(p)) {
        return false;
    }
    let lower = selector.to_lowercase();
    !UNSAFE_STYLE.iter().filter(|u| !matches!(**u, "{" | "}" | "<" | "\\")).any(|u| lower.contains(u))
}

/// A plain selector ending in uBlock Origin's `:remove()`, or in `:style(...)` with declarations that only set
/// styles: nothing that loads anything (`url(`), imports, or ends the rule.
pub(crate) fn is_styled(rule: &str) -> bool {
    if let Some(selector) = rule.strip_suffix(":remove()") {
        return is_plain_selector(selector);
    }
    let Some(inside) = rule.strip_suffix(')') else { return false };
    let Some(at) = inside.rfind(":style(").filter(|&at| at > 0) else { return false };
    let declarations = inside[at + 7..].to_lowercase();
    if declarations.trim().is_empty() || UNSAFE_STYLE.iter().any(|u| declarations.contains(u)) {
        return false;
    }
    is_plain_selector(&inside[..at])
}

/// `.ad-box` for `.ad-box > span`, `#banner` for `#banner.wide`; None when the selector starts otherwise.
pub(crate) fn leading_name(selector: &str) -> Option<&str> {
    let bytes = selector.as_bytes();
    if bytes.len() < 2 || (bytes[0] != b'.' && bytes[0] != b'#') {
        return None;
    }
    let end = 1 + bytes[1..].iter().take_while(|c| c.is_ascii_alphanumeric() || **c == b'-' || **c == b'_').count();
    (end > 1).then(|| &selector[..end])
}

/// The host and each name it is under: a.b.example.com, b.example.com, example.com, com.
pub(crate) fn suffixes_of(host: &str) -> impl Iterator<Item = String> + '_ {
    let mut next = (!host.is_empty()).then_some(host);
    std::iter::from_fn(move || {
        let suffix = next?;
        next = suffix.find('.').map(|dot| &suffix[dot + 1..]);
        Some(suffix.to_string())
    })
}

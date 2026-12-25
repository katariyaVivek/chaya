//! One network rule, such as `||ads.example.com/banner^$script,third-party`, after parsing, and the sites a rule
//! is limited to.

use std::sync::Arc;

use regex::{Regex, RegexBuilder};

use super::{kind, PageContext, Request};

/// A rule written as a regular expression (`/^https?:\/\/[a-z]{8}\.com\//`), validated and compiled eagerly when
/// added so invalid or unsupported syntax is rejected rather than counted and silently ignored.
pub(crate) struct RegexRule {
    pub source: String,
    compiled: Regex,
}

impl RegexRule {
    /// Compiles `source` if this engine reads it as JavaScript does and it fits within the size cap.
    pub fn compile(source: &str, match_case: bool) -> Option<RegexRule> {
        if !is_supported_regex(source) {
            return None;
        }
        let compiled = RegexBuilder::new(source).case_insensitive(!match_case).size_limit(1 << 20).build().ok()?;
        Some(RegexRule { source: source.to_string(), compiled })
    }

    pub fn is_match(&self, url: &str) -> bool {
        self.compiled.is_match(url)
    }
}

/// Rejects regex constructs JavaScript has and Rust's `regex` lacks or reads differently (Android's engine has
/// look-arounds and back-references, so it keeps those rules): empty patterns, `[^]`,
/// look-arounds, back-references, named capture groups (`(?<` / `(?P<`), and character-class intersections (`&&`
/// inside `[...]`). Escaped sequences and character-class literals are skipped so valid patterns still compile.
pub(crate) fn is_supported_regex(source: &str) -> bool {
    let bytes = source.as_bytes();
    if bytes.is_empty() {
        return false;
    }
    let mut in_class = false;
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if in_class {
            match b {
                b'\\' => {
                    if i + 1 >= bytes.len() {
                        return false;
                    }
                    i += 2;
                }
                b'&' if i + 1 < bytes.len() && bytes[i + 1] == b'&' => return false,
                b']' => {
                    in_class = false;
                    i += 1;
                }
                _ => i += 1,
            }
        } else {
            match b {
                b'\\' => {
                    if i + 1 >= bytes.len() {
                        return false;
                    }
                    let next = bytes[i + 1];
                    if (b'1'..=b'9').contains(&next) {
                        return false;
                    }
                    if next == b'k' && i + 2 < bytes.len() && bytes[i + 2] == b'<' {
                        return false;
                    }
                    i += 2;
                }
                b'[' => {
                    if i + 2 < bytes.len() && bytes[i + 1] == b'^' && bytes[i + 2] == b']' {
                        return false;
                    }
                    in_class = true;
                    i += 1;
                    if i < bytes.len() && bytes[i] == b'^' {
                        i += 1;
                    }
                    if i < bytes.len() && bytes[i] == b']' {
                        i += 1;
                    }
                }
                b'(' => {
                    if i + 2 < bytes.len() && bytes[i + 1] == b'?' {
                        match bytes[i + 2] {
                            b'=' | b'!' | b'<' => return false,
                            b'P' if i + 3 < bytes.len() && bytes[i + 3] == b'<' => return false,
                            _ => {}
                        }
                    }
                    i += 1;
                }
                _ => i += 1,
            }
        }
    }
    true
}

#[derive(Clone)]
pub(crate) struct NetworkFilter {
    /// The address pattern without its anchors: `*` stands for anything, `^` for a separator (any character that
    /// is not a letter, digit or one of `_-.%`, or the end of the address). Lower case unless `match_case`.
    pub pattern: String,
    /// `||`: the pattern starts at the beginning of the address's host or of one of its labels.
    pub host_anchored: bool,
    /// `|` at the start: the pattern starts at the beginning of the address.
    pub start_anchored: bool,
    /// `|` at the end: the pattern ends at the end of the address.
    pub end_anchored: bool,
    pub match_case: bool,
    /// The kinds of request it applies to; `kind::ALL` when the rule names none.
    pub kinds: u16,
    /// The rule names no kind of request, so it also applies to requests of unknown kind.
    pub any_kind: bool,
    /// Third-party requests only (`Some(true)`), first-party only (`Some(false)`), or both.
    pub third_party: Option<bool>,
    pub domains: Option<DomainConstraint>,
    pub important: bool,
    /// `$denyallow=a.com|b.com`: the rule leaves requests to these hosts (and under them) alone.
    pub deny_allow: Option<Vec<String>>,
    /// `$to=a.com|~b.com`: the rule applies only to requests to these hosts.
    pub to: Option<DomainConstraint>,
    /// `$redirect=noop.js`: what a blocked request gets instead (see `resources`); None for an empty answer.
    pub redirect: Option<String>,
    /// A rule written as a regular expression; its pattern is then unused.
    pub regex: Option<Arc<RegexRule>>,
}

impl NetworkFilter {
    pub fn matches(&self, request: &Request<'_>, page: &PageContext) -> bool {
        self.applies(request, page)
            && self.matches_target(request)
            && self.matches_address(if self.match_case { request.url } else { request.lower })
    }

    /// Whether the rule's options allow it for this request on this page, its address aside.
    pub fn applies(&self, request: &Request<'_>, page: &PageContext) -> bool {
        let kind = request.kind;
        let kind_ok = if self.any_kind {
            kind == kind::UNKNOWN || self.kinds & kind != 0
        } else {
            kind != kind::UNKNOWN && self.kinds & kind != 0
        };
        kind_ok && self.allowed_on(page) && self.third_party.is_none_or(|third| third == request.is_third_party(page))
    }

    pub fn allowed_on(&self, page: &PageContext) -> bool {
        self.domains.as_ref().is_none_or(|d| d.allows(&page.host, &page.site))
    }

    /// Whether `$denyallow` and `$to` let the rule apply to a request to this host.
    pub fn matches_target(&self, request: &Request<'_>) -> bool {
        if self.deny_allow.is_none() && self.to.is_none() {
            return true;
        }
        let host = request.host;
        if let Some(deny) = &self.deny_allow {
            if deny.iter().any(|d| covers(d, host, "")) {
                return false;
            }
        }
        self.to.as_ref().is_none_or(|to| to.allows(host, request.site()))
    }

    /// Whether the address matches the pattern, honouring the anchors.
    pub fn matches_address(&self, url: &str) -> bool {
        if let Some(regex) = &self.regex {
            return regex.is_match(url);
        }
        if self.host_anchored {
            let Some(host_start) = url.find("://").map(|i| i + 3) else { return false };
            let host_end = host_end_of(url, host_start);
            let mut start = host_start;
            while start < host_end {
                if self.match_from(url, start) {
                    return true;
                }
                match url[start..host_end].find('.') {
                    Some(dot) => start += dot + 1,
                    None => return false,
                }
            }
            return false;
        }
        if self.start_anchored {
            return self.match_from(url, 0);
        }
        let Some(first) = self.pattern.chars().next() else { return true };
        // Unanchored: try every place the pattern's first plain character appears.
        if first == '*' || first == '^' {
            return url
                .char_indices()
                .map(|(start, _)| start)
                .chain(std::iter::once(url.len()))
                .any(|start| self.match_from(url, start));
        }
        url.match_indices(first).any(|(start, _)| self.match_from(url, start))
    }

    fn match_from(&self, url: &str, url_index: usize) -> bool {
        let pattern = self.pattern.as_bytes();
        let url_bytes = url.as_bytes();
        let mut i = 0;
        let mut j = url_index;
        let mut star_i: Option<usize> = None;
        let mut star_j = 0;

        loop {
            if i < pattern.len() {
                match pattern[i] {
                    b'*' => {
                        while i < pattern.len() && pattern[i] == b'*' {
                            i += 1;
                        }
                        if i == pattern.len() {
                            return true;
                        }
                        star_i = Some(i);
                        star_j = j;
                        continue;
                    }
                    b'^' => {
                        if j == url.len() {
                            // A separator may also be the end of the address.
                            i += 1;
                            continue;
                        }
                        if let Some(ch) = url[j..].chars().next() {
                            if is_separator(ch) {
                                i += 1;
                                j += ch.len_utf8();
                                continue;
                            }
                        }
                    }
                    c => {
                        if c < 0x80 {
                            if j < url_bytes.len() && url_bytes[j] == c {
                                i += 1;
                                j += 1;
                                continue;
                            }
                        } else if let (Some(pc), Some(uc)) = (self.pattern[i..].chars().next(), url[j..].chars().next())
                        {
                            if pc == uc {
                                i += pc.len_utf8();
                                j += uc.len_utf8();
                                continue;
                            }
                        }
                    }
                }
            } else if !self.end_anchored || j == url.len() {
                return true;
            }

            if let Some(si) = star_i {
                if let Some(ch) = url[star_j..].chars().next() {
                    star_j += ch.len_utf8();
                    j = star_j;
                    i = si;
                    continue;
                }
            }
            return false;
        }
    }
}

pub(crate) fn is_separator(c: char) -> bool {
    !(c.is_alphanumeric() || matches!(c, '_' | '-' | '.' | '%'))
}

/// Where the host part of an address ends: at its path, query, fragment or port.
fn host_end_of(url: &str, host_start: usize) -> usize {
    url[host_start..].find(['/', '?', '#', ':']).map_or(url.len(), |i| host_start + i)
}

/// Which pages a rule applies on (`domain=a.com|~b.a.com`). A name ending in `.*` stands for that name under any
/// ending (`example.*` for example.com, example.co.uk...).
#[derive(Clone)]
pub(crate) struct DomainConstraint {
    /// The sites named (a host, or `name.*` for every site of that name); empty when the rule names only exclusions.
    pub include: Vec<String>,
    exclude: Vec<String>,
}

impl DomainConstraint {
    pub fn allows(&self, host: &str, site: &str) -> bool {
        if self.exclude.iter().any(|d| covers(d, host, site)) {
            return false;
        }
        self.include.is_empty() || self.include.iter().any(|d| covers(d, host, site))
    }

    /// Parses `a.com|~b.a.com` (a `domain=` option) or `a.com,~b.a.com` (a hiding rule's sites).
    pub fn parse(value: &str, separator: char) -> Option<DomainConstraint> {
        let (mut include, mut exclude) = (Vec::new(), Vec::new());
        for raw in value.split(separator) {
            let name = raw.trim().to_lowercase();
            match name.strip_prefix('~') {
                _ if name.is_empty() => {}
                Some(excluded) => exclude.push(excluded.to_string()),
                None => include.push(name),
            }
        }
        (!include.is_empty() || !exclude.is_empty()).then_some(DomainConstraint { include, exclude })
    }
}

/// Whether a site named in a rule covers a page on `host` (whose site is `site`).
pub(crate) fn covers(domain: &str, host: &str, site: &str) -> bool {
    if let Some(name) = domain.strip_suffix(".*") {
        return site.split('.').next() == Some(name);
    }
    host == domain || host.strip_suffix(domain).is_some_and(|rest| rest.ends_with('.'))
}

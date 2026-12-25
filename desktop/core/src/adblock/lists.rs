//! The ad lists Chaya blocks with, the phone's: EasyList (ads) and EasyPrivacy (trackers), uBlock Origin's own lists
//! beside them (its filters, badware, privacy, quick fixes and unbreak), which stop the pop-ups, pop-unders and video
//! ads EasyList leaves to them, and Peter Lowe's list of ad servers. The app carries a copy of EasyList and
//! EasyPrivacy (the phone's, `app/src/main/assets/adblock`), so blocking works from the first page and offline; the
//! others are fetched the first time the browser opens, each from its own site. About once a week Chaya fetches fresh
//! copies of all of them; a fetch sends nothing about the person (no cookies, no history), and a copy that does not
//! look like the list is thrown away.
//!
//! uBlock Origin keeps most of its rules in sub-lists its lists name (`!#include filters-2024.txt`); those are
//! fetched from the same folder with the list and saved inside it, where the line naming them was.

use std::collections::HashMap;
use std::io::{self, BufRead, BufReader};
use std::path::{Path, PathBuf};

use futures_util::future::try_join_all;
use serde::{Deserialize, Serialize};
use tokio::sync::Semaphore;

use super::{Builder, FilterEngine, SiteOf};

pub const UPDATE_EVERY_SECS: u64 = 7 * 24 * 60 * 60;
pub const RETRY_AFTER_SECS: u64 = 6 * 60 * 60;
/// Fewer rules than this means a cut-off or wrong file, not a real copy of a list.
pub const MIN_RULES: usize = 1_000;
/// Most filter list and sub-list requests kept in flight at once during an update.
pub(crate) const MAX_CONCURRENCY: usize = 6;
/// A list bigger than this is not one (EasyList is about 2 MB).
const MAX_BYTES: usize = 32 * 1024 * 1024;
/// Most redirect hops followed for one list or sub-list request.
pub(crate) const MAX_REDIRECTS: usize = 5;
/// More sub-lists than this in one list means something other than uBlock Origin's lists.
const MAX_INCLUDES: usize = 32;

/// Builds a dedicated HTTP client for adblock list fetches with automatic redirects disabled,
/// so [`Lists::update_if_due`] validates each redirect hop and its scheme itself.
pub fn http_client() -> reqwest::Result<reqwest::Client> {
    reqwest::Client::builder()
        .connect_timeout(std::time::Duration::from_secs(20))
        .read_timeout(std::time::Duration::from_secs(30))
        .redirect(reqwest::redirect::Policy::none())
        .build()
}

/// Where uBlock Origin publishes its lists, as its own updater fetches them.
const UBLOCK: &str = "https://ublockorigin.github.io/uAssets/filters";
/// Peter Lowe's list in Adblock Plus form, as uBlock Origin fetches it.
const PGL: &str = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=1&mimetype=plaintext";

/// One list: `file_name` among the copies the app carries (when `bundled`) and the fetched ones, fetched from `url`.
/// A fetched copy has at least `min_rules` lines. A `trusted` list (uBlock Origin's own) may use the scriptlets uBlock
/// keeps for its own lists (`trusted-...`), which rewrite what a page reads.
#[derive(Clone, Debug)]
pub struct Source {
    pub file_name: String,
    pub url: String,
    pub bundled: bool,
    pub min_rules: usize,
    pub trusted: bool,
}

impl Source {
    fn new(file_name: &str, url: &str) -> Source {
        Source { file_name: file_name.into(), url: url.into(), bundled: false, min_rules: MIN_RULES, trusted: false }
    }
}

pub fn default_sources() -> Vec<Source> {
    let ublock =
        |file_name: &str, list: &str| Source { trusted: true, ..Source::new(file_name, &format!("{UBLOCK}/{list}")) };
    vec![
        Source { bundled: true, ..Source::new("easylist.txt", "https://easylist.to/easylist/easylist.txt") },
        Source { bundled: true, ..Source::new("easyprivacy.txt", "https://easylist.to/easylist/easyprivacy.txt") },
        ublock("ublock-filters.txt", "filters.txt"),
        ublock("ublock-badware.txt", "badware.txt"),
        ublock("ublock-privacy.txt", "privacy.txt"),
        Source { min_rules: 100, ..ublock("ublock-quick-fixes.txt", "quick-fixes.txt") },
        ublock("ublock-unbreak.txt", "unbreak.txt"),
        Source::new("pgl-adservers.txt", PGL),
        // EasyList's companion for sites in India's languages, as Brave and uBlock Origin add a region's list.
        Source::new("indianlist.txt", "https://easylist-downloads.adblockplus.org/indianlist.txt"),
        // AdGuard's build for uBlock Origin of its Popups list: the sign-up, notification and "turn off your ad blocker"
        // boxes pages lay over themselves.
        Source::new("adguard-popups.txt", "https://filters.adtidy.org/extension/ublock/filters/19.txt"),
    ]
}

/// When the lists were last fetched and last tried, in seconds since 1970.
#[derive(Default, Deserialize, Serialize)]
struct Fetched {
    updated: u64,
    tried: u64,
}

pub struct Lists {
    /// The copies the app carries.
    bundled: PathBuf,
    /// Fetched copies, used instead of the app's; and when they were fetched.
    dir: PathBuf,
    sources: Vec<Source>,
    /// Requires HTTPS for list and sub-list URLs and redirects; disabled only in tests against a local cleartext server.
    require_https: bool,
}

impl Lists {
    pub fn new(bundled: PathBuf, dir: PathBuf, sources: Vec<Source>) -> Lists {
        Lists { bundled, dir, sources, require_https: true }
    }

    #[cfg(test)]
    pub(crate) fn allow_http_for_tests(mut self) -> Lists {
        self.require_https = false;
        self
    }

    /// Reads every list, the fetched copy where there is one, into a new engine; a list the app does not carry and
    /// that was not fetched yet is left out. Slow (a second or two): not on the window's thread.
    pub fn build_engine(&self, site_of: SiteOf) -> io::Result<FilterEngine> {
        let mut builder = Builder::new(site_of);
        for source in &self.sources {
            let fetched = self.dir.join(&source.file_name);
            let path = match () {
                _ if fetched.is_file() => fetched,
                _ if source.bundled => self.bundled.join(&source.file_name),
                _ => continue,
            };
            builder.set_trusted(source.trusted);
            for line in BufReader::new(std::fs::File::open(path)?).lines() {
                // A line that is not text is no rule; the rest of the list still is.
                match line {
                    Ok(line) => builder.add(&line),
                    Err(e) if e.kind() == io::ErrorKind::InvalidData => continue,
                    Err(e) => return Err(e),
                }
            }
            builder.end_list();
        }
        Ok(builder.build())
    }

    fn fetched(&self) -> Fetched {
        std::fs::read(self.dir.join("fetched.json"))
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default()
    }

    fn note(&self, fetched: &Fetched) -> io::Result<()> {
        std::fs::create_dir_all(&self.dir)?;
        std::fs::write(self.dir.join("fetched.json"), serde_json::to_vec(fetched)?)
    }

    /// When the lists were last fetched, or None while the app's own copies are in use.
    pub fn last_updated(&self) -> Option<u64> {
        Some(self.fetched().updated).filter(|&t| t > 0)
    }

    /// Whether it is time to fetch: a week since the last fetch, or a list the app does not carry has no copy yet;
    /// and not within hours of a failed try.
    pub fn is_update_due(&self, now: u64) -> bool {
        let fetched = self.fetched();
        let missing = self.sources.iter().any(|s| !s.bundled && !self.dir.join(&s.file_name).is_file());
        (missing || now.saturating_sub(fetched.updated) >= UPDATE_EVERY_SECS)
            && now.saturating_sub(fetched.tried) >= RETRY_AFTER_SECS
    }

    /// Fetches fresh copies of every list when [`Lists::is_update_due`]. True when new copies were saved, so the
    /// engine should be built again; false when nothing was due or the fetch failed (the copies in use stay).
    pub async fn update_if_due(&self, client: &reqwest::Client, now: u64) -> bool {
        if !self.is_update_due(now) {
            return false;
        }
        let mut fetched = self.fetched();
        fetched.tried = now;
        if self.note(&fetched).is_err() {
            return false;
        }
        // Every list is fetched before any is replaced: a list from this week beside one from last week could
        // disagree about their exceptions.
        let semaphore = Semaphore::new(MAX_CONCURRENCY);
        let sem = &semaphore;
        let require_https = self.require_https;
        let Ok(lists) = try_join_all(self.sources.iter().map(|source| async move {
            let body = fetch_with_includes(client, source, sem, require_https).await.ok_or(())?;
            Ok::<_, ()>((source, body))
        }))
        .await
        else {
            return false;
        };
        let saved = lists.iter().all(|(source, body)| put(&self.dir, &source.file_name, body).is_ok());
        if saved {
            fetched.updated = now;
            let _ = self.note(&fetched);
        }
        saved
    }
}

/// `source` with the sub-lists it includes put in place of the lines naming them, or None when any of it fails.
async fn fetch_with_includes(
    client: &reqwest::Client,
    source: &Source,
    semaphore: &Semaphore,
    require_https: bool,
) -> Option<Vec<u8>> {
    let body = fetch(client, &source.url, source.min_rules, semaphore, require_https).await?;
    let text = String::from_utf8_lossy(&body);
    let mut names: Vec<&str> = text.lines().filter_map(include_of).collect();
    if names.is_empty() {
        return Some(body);
    }
    names.sort_unstable();
    names.dedup();
    if names.len() > MAX_INCLUDES {
        return None;
    }
    let base = reqwest::Url::parse(&source.url).ok()?;
    let resolved: Vec<(&str, reqwest::Url)> = names
        .into_iter()
        .map(|name| {
            // A name with no folder in it resolves beside the list, on its own server, as uBlock Origin resolves it.
            let url = base.join(name).ok().filter(|u| u.host_str() == base.host_str())?;
            Some((name, url))
        })
        .collect::<Option<Vec<_>>>()?;
    let parts: HashMap<&str, Vec<u8>> = try_join_all(resolved.into_iter().map(|(name, url)| async move {
        let part = fetch(client, url.as_str(), 1, semaphore, require_https).await.ok_or(())?;
        Ok::<_, ()>((name, part))
    }))
    .await
    .ok()?
    .into_iter()
    .collect();
    let mut joined = Vec::with_capacity(body.len());
    for line in text.lines() {
        match include_of(line).and_then(|name| parts.get(name)) {
            // One level, as uBlock Origin reads them: a sub-list's own includes are left out.
            Some(part) => {
                for inner in String::from_utf8_lossy(part).lines().filter(|l| include_of(l).is_none()) {
                    joined.extend_from_slice(inner.as_bytes());
                    joined.push(b'\n');
                }
            }
            None => {
                joined.extend_from_slice(line.as_bytes());
                joined.push(b'\n');
            }
        }
    }
    Some(joined)
}

/// The sub-list a line includes (`!#include filters-2024.txt`), or None; only a name in the list's own folder.
pub(crate) fn include_of(line: &str) -> Option<&str> {
    let name = line.trim().strip_prefix("!#include")?;
    if !name.starts_with([' ', '\t']) {
        return None;
    }
    let name = name.trim();
    let mut chars = name.chars();
    let plain = chars.next().is_some_and(|c| c.is_ascii_alphanumeric())
        && chars.all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'));
    (plain && name.ends_with(".txt")).then_some(name)
}

/// Resolves a redirect `location` against `current`, refusing cleartext downgrades and non-HTTP(S) schemes.
pub(crate) fn resolve_redirect(current: &reqwest::Url, location: &str, require_https: bool) -> Option<reqwest::Url> {
    let location = location.trim();
    if location.is_empty() {
        return None;
    }
    let target = current.join(location).ok()?;
    if require_https || current.scheme() == "https" {
        if target.scheme() != "https" {
            return None;
        }
    } else if !matches!(target.scheme(), "http" | "https") {
        return None;
    }
    Some(target)
}

/// A list from `url`, or None when the server fails, exceeds [`MAX_REDIRECTS`], downgrades off HTTPS, or sends
/// something else.
async fn fetch(
    client: &reqwest::Client,
    url: &str,
    min_rules: usize,
    semaphore: &Semaphore,
    require_https: bool,
) -> Option<Vec<u8>> {
    let _permit = semaphore.acquire().await.ok()?;
    let mut current = reqwest::Url::parse(url).ok()?;
    if require_https && current.scheme() != "https" {
        return None;
    }
    let mut redirects = 0usize;
    let mut response = loop {
        let response =
            client.get(current.clone()).header(reqwest::header::CACHE_CONTROL, "no-cache").send().await.ok()?;
        if matches!(response.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
            if redirects >= MAX_REDIRECTS {
                return None;
            }
            let location = response.headers().get(reqwest::header::LOCATION)?.to_str().ok()?;
            current = resolve_redirect(&current, location, require_https)?;
            redirects += 1;
            continue;
        }
        break response;
    };
    if require_https && response.url().scheme() != "https" {
        return None;
    }
    if !response.status().is_success() {
        return None;
    }
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_BYTES {
            return None;
        }
    }
    looks_like_list(&body, min_rules).then_some(body)
}

/// Writes a list whole, then puts it in place, so a list in use is never half written.
fn put(dir: &Path, file_name: &str, body: &[u8]) -> io::Result<()> {
    std::fs::create_dir_all(dir)?;
    let temp = dir.join(format!("{file_name}.download"));
    std::fs::write(&temp, body)?;
    std::fs::rename(&temp, dir.join(file_name)).inspect_err(|_| {
        let _ = std::fs::remove_file(&temp);
    })
}

/// An ad list: an Adblock Plus header (`[Adblock Plus 2.0]`, `![Adblock Plus 2.0]` in AdGuard's) or uBlock Origin's
/// (`! Title: ...`), then at least `min_rules` lines.
pub(crate) fn looks_like_list(body: &[u8], min_rules: usize) -> bool {
    let body = body.strip_prefix("\u{feff}".as_bytes()).unwrap_or(body);
    let header = body.strip_prefix(b"!").unwrap_or(body);
    if !header.starts_with(b"[Adblock Plus") && !header.starts_with(b" Title:") {
        return false;
    }
    body.split(|&b| b == b'\n')
        .skip(1)
        .map(|l| l.strip_suffix(b"\r").unwrap_or(l))
        .filter(|l| l.iter().any(|b| !b.is_ascii_whitespace()))
        .take(min_rules)
        .count()
        >= min_rules
}

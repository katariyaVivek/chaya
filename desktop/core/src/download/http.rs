//! Fetching one file over HTTP into a `.part` file, resuming from what is already there.
//!
//! As on the phone (`HttpDownloader`): the site's own headers are sent (its user agent and referer), a
//! partial file is continued with a `Range` request, a server that ignores the range starts the file
//! again, and a dropped connection is tried again from where it stopped. Stopping (pause, cancel) leaves
//! the `.part` file as it is; the caller decides whether to keep it.

use std::collections::BTreeMap;
use std::io::SeekFrom;
use std::path::Path;
use std::time::Duration;

use futures_util::StreamExt;
use reqwest::header::{HeaderMap, CONTENT_LENGTH, CONTENT_RANGE, RANGE};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::fs::OpenOptions;
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt, BufWriter};
use tokio::sync::watch;
use url::Url;

use super::error::DownloadError;
use super::pieces::{self, PieceOutcome};
use super::stream;

/// Whether `name` is a credential header that must stay on the originating HTTP(S) origin.
fn is_credential_header(name: &str) -> bool {
    name.eq_ignore_ascii_case("cookie")
        || name.eq_ignore_ascii_case("authorization")
        || name.eq_ignore_ascii_case("proxy-authorization")
}

/// Returns `headers` without credential headers (`Cookie`, `Authorization`, `Proxy-Authorization`).
pub(crate) fn without_credentials(headers: &BTreeMap<String, String>) -> BTreeMap<String, String> {
    headers
        .iter()
        .filter(|(name, _)| !is_credential_header(name))
        .map(|(name, value)| (name.clone(), value.clone()))
        .collect()
}

/// Serializes `headers` without credential headers (`Cookie`, `Authorization`, `Proxy-Authorization`), so
/// persisted lists never write sign-in credentials to disk while keeping them in memory for the running session.
pub(crate) fn serialize_without_credentials<S>(
    headers: &BTreeMap<String, String>,
    serializer: S,
) -> Result<S::Ok, S::Error>
where
    S: serde::Serializer,
{
    without_credentials(headers).serialize(serializer)
}

/// Whether `target` and `source` both use HTTP(S) and share the same `url::Origin`.
pub(crate) fn same_http_origin(target: &Url, source: &Url) -> bool {
    matches!(target.scheme(), "http" | "https")
        && matches!(source.scheme(), "http" | "https")
        && target.origin() == source.origin()
}

/// The headers to send to `target_url` from a request originating at `source_url`: all of them when both URLs
/// use HTTP(S) and share the same `url::Origin`, otherwise without credential headers (`Cookie`, `Authorization`,
/// `Proxy-Authorization`).
pub(crate) fn headers_for_url(
    target_url: &str,
    source_url: &str,
    headers: &BTreeMap<String, String>,
) -> BTreeMap<String, String> {
    let same_origin = match (Url::parse(target_url), Url::parse(source_url)) {
        (Ok(target), Ok(source)) => same_http_origin(&target, &source),
        _ => false,
    };
    if same_origin {
        headers.clone()
    } else {
        without_credentials(headers)
    }
}

/// What to fetch: an address and the headers its server expects.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Source {
    pub url: String,
    #[serde(default, serialize_with = "serialize_without_credentials")]
    pub headers: BTreeMap<String, String>,
    /// The size the site gave (exact or estimated), used for progress totals.
    #[serde(default)]
    pub expected_size: Option<u64>,
    /// Hard upper bound on total bytes; when set, responses or streams exceeding it abort and delete `.part`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_bytes: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub format_id: Option<String>,
    /// The exact file size from the site, which decides whether a file is fetched in pieces.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exact_size: Option<u64>,
    /// The encode's last-modified time (YouTube's lmt).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub version: Option<String>,
    /// The lookup made this track start over. A 416 alone cannot finish that transfer.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub restarted_after_lookup: bool,
    /// A stream: its pieces are what is fetched (`stream`). For HLS, `url` is its playlist.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub stream: bool,
    /// A DASH stream's pieces in order, as yt-dlp listed them; `url` is then its manifest, not fetched.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub fragments: Vec<String>,
    /// Saved from a page: fetched with the browser's own sign-in, its cookies and user agent for `url`. They are
    /// asked for each time the download starts (`Manager::set_session`) and never kept with it.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub session: bool,
}

impl Source {
    pub(super) fn same_track(&self, fresh: &Self) -> bool {
        self.format_id.is_some()
            && self.format_id == fresh.format_id
            && self.exact_size.is_some()
            && self.exact_size == fresh.exact_size
            && self.version.is_some()
            && self.version == fresh.version
    }
}

/// Checks the last 64 KiB actually written (the file may have room for pieces that haven't arrived).
pub(super) async fn spot_check(client: &Client, source: &Source, path: &Path) -> bool {
    const CHECK_BYTES: u64 = 64 * 1024;
    let Some(total) = source.exact_size else { return false };
    let Ok(mut file) = tokio::fs::File::open(path).await else { return false };
    let Ok(meta) = file.metadata().await else { return false };
    let log = pieces::log_path(path);
    let range = match tokio::fs::read_to_string(log).await {
        Ok(text) => {
            let whole = pieces::logged_pieces(&text);
            let Some(last) = whole.last().copied().filter(|i| *i < total.div_ceil(pieces::PIECE)) else {
                return false;
            };
            let end = ((last + 1).saturating_mul(pieces::PIECE)).min(total);
            let mut first = last;
            // A short final piece can share the check with the end of the piece before it, if both arrived.
            if end - last * pieces::PIECE < CHECK_BYTES && last.checked_sub(1).is_some_and(|i| whole.contains(&i)) {
                first -= 1;
            }
            (first * pieces::PIECE, end)
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => (0, meta.len()),
        Err(_) => return false,
    };
    let (first, end) = range;
    if first >= end || end > total || end > meta.len() {
        return false;
    }
    let start = first.max(end.saturating_sub(CHECK_BYTES));
    let mut saved = vec![0; (end - start) as usize];
    if file.seek(SeekFrom::Start(start)).await.is_err() || file.read_exact(&mut saved).await.is_err() {
        return false;
    }
    let mut request = client.get(&source.url);
    for (name, value) in &source.headers {
        if !name.eq_ignore_ascii_case("range") {
            request = request.header(name.as_str(), value.as_str());
        }
    }
    let Ok(response) = request.header(RANGE, format!("bytes={start}-{}", end - 1)).send().await else {
        return false;
    };
    let exact_range = byte_range(response.headers()).is_some_and(|(first, last, length)| {
        first == start && last == end - 1 && length.is_none_or(|length| length == total)
    });
    if response.status().as_u16() != 206 || !exact_range {
        return false;
    }
    let mut body = response.bytes_stream();
    let mut checked = 0;
    while let Some(chunk) = body.next().await {
        let Ok(chunk) = chunk else { return false };
        if saved.get(checked..checked + chunk.len()) != Some(chunk.as_ref()) {
            return false;
        }
        checked += chunk.len();
    }
    checked == saved.len()
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Progress {
    pub done: u64,
    pub total: Option<u64>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    /// The whole file is in the `.part` file.
    Done,
    /// The stop signal was raised; the `.part` file keeps what arrived.
    Stopped,
}

/// Tries after a dropped connection or transient server error before giving up, and how long to wait before each.
pub(super) const RETRY_WAITS: [Duration; 2] = [Duration::from_secs(1), Duration::from_secs(3)];

async fn part_size(part: &Path) -> u64 {
    tokio::fs::metadata(part).await.map(|m| m.len()).unwrap_or(0)
}

/// Fetches `source` into `part`, continuing what `part` already holds. `stop` turning true stops it.
pub async fn fetch(
    client: &Client,
    source: &Source,
    part: &Path,
    stop: &watch::Receiver<bool>,
    on_progress: &mut (dyn FnMut(Progress) + Send),
) -> Result<Outcome, DownloadError> {
    fetch_inner(client, source, part, stop, on_progress, &RETRY_WAITS).await
}

#[cfg(test)]
pub(super) async fn fetch_with_waits(
    client: &Client,
    source: &Source,
    part: &Path,
    stop: &watch::Receiver<bool>,
    on_progress: &mut (dyn FnMut(Progress) + Send),
    retry_waits: &[Duration],
) -> Result<Outcome, DownloadError> {
    fetch_inner(client, source, part, stop, on_progress, retry_waits).await
}

async fn fetch_inner(
    client: &Client,
    source: &Source,
    part: &Path,
    stop: &watch::Receiver<bool>,
    on_progress: &mut (dyn FnMut(Progress) + Send),
    retry_waits: &[Duration],
) -> Result<Outcome, DownloadError> {
    if source.stream {
        #[cfg(test)]
        return stream::fetch_with_waits(client, source, part, stop, on_progress, retry_waits).await;
        #[cfg(not(test))]
        return stream::fetch(client, source, part, stop, on_progress).await;
    }
    // YouTube's servers send one request at about the speed of playback; several pieces at once go faster.
    if let Some(total) =
        source.exact_size.filter(|total| *total > 0 && source.max_bytes.is_none() && pieces::wanted(source))
    {
        match pieces::fetch(client, source, part, pieces::Layout::for_file(total), stop, on_progress).await? {
            PieceOutcome::Finished(outcome) => return Ok(outcome),
            // The server would not serve pieces: the rest comes the ordinary way.
            PieceOutcome::NoPieces => {}
        }
    }
    let mut waits = retry_waits.iter();
    loop {
        let before = part_size(part).await;
        match fetch_once(client, source, part, stop.clone(), on_progress).await {
            Err(error @ (DownloadError::Network | DownloadError::Incomplete | DownloadError::Http(500..=599)))
                if !*stop.borrow() =>
            {
                if part_size(part).await > before {
                    waits = retry_waits.iter();
                }
                match waits.next() {
                    Some(wait) => {
                        if stoppable_sleep(*wait, stop.clone()).await {
                            return Ok(Outcome::Stopped);
                        }
                    }
                    None => return Err(error),
                }
            }
            other => return other,
        }
    }
}

/// Returns once the stop signal is raised (or its sender is gone). The guard `wait_for` returns is dropped
/// here, so the futures waiting on this stay `Send`.
pub(crate) async fn until_stopped(stop: &mut watch::Receiver<bool>) {
    let _ = stop.wait_for(|stopped| *stopped).await;
}

/// Waits `duration`; true when the stop signal came first.
async fn stoppable_sleep(duration: Duration, mut stop: watch::Receiver<bool>) -> bool {
    let stopped = stop.clone();
    tokio::select! {
        _ = tokio::time::sleep(duration) => *stopped.borrow(),
        _ = until_stopped(&mut stop) => true,
    }
}

async fn fetch_once(
    client: &Client,
    source: &Source,
    part: &Path,
    mut stop: watch::Receiver<bool>,
    on_progress: &mut (dyn FnMut(Progress) + Send),
) -> Result<Outcome, DownloadError> {
    if *stop.borrow() {
        return Ok(Outcome::Stopped);
    }
    let have = tokio::fs::metadata(part).await.map(|m| m.len()).unwrap_or(0);
    let log = pieces::log_path(part);
    if let Some(max) = source.max_bytes {
        if have > max {
            remove(part).await?;
            remove(&log).await?;
            return Err(DownloadError::SizeExceeded);
        }
    }
    let has_pieces = match tokio::fs::metadata(&log).await {
        Ok(_) => true,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
        Err(e) => return Err(DownloadError::from_io(&e)),
    };
    let mut request = client.get(&source.url);
    for (name, value) in &source.headers {
        request = request.header(name.as_str(), value.as_str());
    }
    if have > 0 {
        request = request.header(RANGE, format!("bytes={have}-"));
    }
    let response = tokio::select! {
        response = request.send() => response.map_err(|e| DownloadError::from_http(&e))?,
        _ = until_stopped(&mut stop) => return Ok(Outcome::Stopped),
    };

    let status = response.status().as_u16();
    let (start, total) = match status {
        206 => match content_range(response.headers()) {
            // Continuing where the file stops.
            Some((start, total)) if start == have && !has_pieces => (have, total),
            // A range the request did not ask for: start the file again rather than piece it together wrong.
            _ => {
                remove(part).await?;
                remove(&log).await?;
                return Err(DownloadError::Incomplete);
            }
        },
        // The server ignored the range and sends the whole file: start again.
        200 => (0, content_length(response.headers())),
        // Nothing left to send: the file may already be whole.
        416 if have > 0 => {
            if source.max_bytes.is_some_and(|max| content_range_total(response.headers()).is_some_and(|t| t > max)) {
                remove(part).await?;
                remove(&log).await?;
                return Err(DownloadError::SizeExceeded);
            }
            if !has_pieces && !source.restarted_after_lookup && content_range_total(response.headers()) == Some(have) {
                on_progress(Progress { done: have, total: Some(have) });
                return Ok(Outcome::Done);
            }
            remove(part).await?;
            remove(&log).await?;
            return Err(DownloadError::Incomplete);
        }
        _ => return Err(DownloadError::Http(status)),
    };
    let total = total.or_else(|| content_length(response.headers()).map(|length| start.saturating_add(length)));
    if let Some(max) = source.max_bytes {
        if start > max || total.is_some_and(|t| t > max) {
            remove(part).await?;
            remove(&log).await?;
            return Err(DownloadError::SizeExceeded);
        }
    }

    let file = OpenOptions::new()
        .create(true)
        .write(true)
        .append(start > 0)
        .truncate(start == 0)
        .open(part)
        .await
        .map_err(|e| DownloadError::from_io(&e))?;
    if has_pieces {
        remove(&log).await?;
    }
    let mut file = BufWriter::with_capacity(256 * 1024, file);
    let mut done = start;
    on_progress(Progress { done, total });

    let mut body = response.bytes_stream();
    loop {
        let chunk = tokio::select! {
            chunk = body.next() => chunk,
            _ = until_stopped(&mut stop) => {
                file.flush().await.map_err(|e| DownloadError::from_io(&e))?;
                return Ok(Outcome::Stopped);
            }
        };
        match chunk {
            Some(Ok(bytes)) => {
                if let Some(max) = source.max_bytes {
                    if (bytes.len() as u64) > max.saturating_sub(done) {
                        drop(file);
                        remove(part).await?;
                        remove(&log).await?;
                        return Err(DownloadError::SizeExceeded);
                    }
                }
                file.write_all(&bytes).await.map_err(|e| DownloadError::from_io(&e))?;
                done += bytes.len() as u64;
                on_progress(Progress { done, total });
            }
            Some(Err(_)) => {
                // Keep what arrived, so the next try continues from it.
                file.flush().await.map_err(|e| DownloadError::from_io(&e))?;
                return Err(DownloadError::Network);
            }
            None => break,
        }
    }
    file.flush().await.map_err(|e| DownloadError::from_io(&e))?;
    file.get_ref().sync_all().await.map_err(|e| DownloadError::from_io(&e))?;
    match total {
        Some(total) if done != total => Err(DownloadError::Incomplete),
        _ => Ok(Outcome::Done),
    }
}

pub(super) async fn remove(part: &Path) -> Result<(), DownloadError> {
    match tokio::fs::remove_file(part).await {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(DownloadError::from_io(&e)),
        _ => Ok(()),
    }
}

fn content_length(headers: &HeaderMap) -> Option<u64> {
    headers.get(CONTENT_LENGTH)?.to_str().ok()?.trim().parse().ok()
}

/// "bytes 100-999/1000" → (100, Some(1000)); a total of "*" is unknown.
fn content_range(headers: &HeaderMap) -> Option<(u64, Option<u64>)> {
    byte_range(headers).map(|(start, _, total)| (start, total))
}

pub(super) fn byte_range(headers: &HeaderMap) -> Option<(u64, u64, Option<u64>)> {
    let value = headers.get(CONTENT_RANGE)?.to_str().ok()?.trim();
    let (range, total) = value.strip_prefix("bytes ")?.split_once('/')?;
    let (start, end) = range.split_once('-')?;
    let total = match total.trim() {
        "*" => None,
        total => Some(total.parse().ok()?),
    };
    Some((start.trim().parse().ok()?, end.trim().parse().ok()?, total))
}

/// "bytes */1000" → 1000, as a 416 answer gives it.
fn content_range_total(headers: &HeaderMap) -> Option<u64> {
    let value = headers.get(CONTENT_RANGE)?.to_str().ok()?;
    value.trim().strip_prefix("bytes */")?.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::download::testserver::{Behaviour, TestServer};

    fn body(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i % 251) as u8).collect()
    }

    async fn run(server: &TestServer, part: &Path) -> (Result<Outcome, DownloadError>, Vec<Progress>) {
        let (_tx, stop) = watch::channel(false);
        let source = Source {
            url: server.url("/file"),
            headers: [("User-Agent".to_string(), "Chaya-test".to_string())].into(),
            expected_size: None,
            ..Source::default()
        };
        let mut seen = Vec::new();
        let result = fetch(&Client::new(), &source, part, &stop, &mut |p| seen.push(p)).await;
        (result, seen)
    }

    #[tokio::test]
    async fn a_416_for_a_preallocated_file_does_not_mean_the_pieces_are_whole() {
        let content = body(150_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("clip.mp4.part");
        std::fs::write(&part, vec![0; content.len()]).unwrap();
        std::fs::write(pieces::log_path(&part), "").unwrap();

        let (result, _) = run(&server, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!pieces::log_path(&part).exists());
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests[0].contains("range: bytes=150000-"), "the server answers this with 416");
        assert!(!requests[1].contains("range:"));
    }

    #[tokio::test]
    async fn a_416_alone_cannot_finish_a_track_that_restarted_after_lookup() {
        let content = body(10_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("clip.mp4.part");
        std::fs::write(&part, vec![0; content.len()]).unwrap();
        let source = Source { url: server.url("/fresh"), restarted_after_lookup: true, ..Source::default() };
        let (_tx, stop) = watch::channel(false);

        let result = fetch(&Client::new(), &source, &part, &stop, &mut |_| {}).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests[0].contains("range: bytes=10000-"));
        assert!(!requests[1].contains("range:"));
    }

    #[tokio::test]
    async fn a_spot_check_reads_the_last_logged_piece_even_when_the_file_has_holes() {
        let size = (3 * pieces::PIECE) as usize;
        let content = body(size);
        let mut partial = vec![0; size];
        let piece = pieces::PIECE as usize;
        partial[piece..2 * piece].copy_from_slice(&content[piece..2 * piece]);
        let server = TestServer::start(content, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("clip.mp4.part");
        std::fs::write(&part, partial).unwrap();
        std::fs::write(pieces::log_path(&part), "1\n").unwrap();
        let source = Source { url: server.url("/fresh"), exact_size: Some(size as u64), ..Source::default() };

        assert!(spot_check(&Client::new(), &source, &part).await);
        let requests = server.requests();
        assert_eq!(requests.len(), 1);
        assert!(requests[0].contains("range: bytes=20905984-20971519"));
    }

    #[tokio::test]
    async fn a_whole_file_arrives_with_the_sites_headers() {
        let content = body(300_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");

        let (result, seen) = run(&server, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert_eq!(seen.last(), Some(&Progress { done: 300_000, total: Some(300_000) }));
        assert!(server.requests()[0].contains("user-agent: chaya-test"), "{:?}", server.requests());
    }

    #[tokio::test]
    async fn a_partial_file_is_continued_with_a_range_request() {
        let content = body(100_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        std::fs::write(&part, &content[..40_000]).unwrap();

        let (result, seen) = run(&server, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(server.requests()[0].contains("range: bytes=40000-"));
        assert_eq!(seen[0], Progress { done: 40_000, total: Some(100_000) });
    }

    #[tokio::test]
    async fn a_server_that_ignores_the_range_gets_the_file_started_again() {
        let content = body(50_000);
        let server = TestServer::start(content.clone(), Behaviour { ignore_range: true, ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        std::fs::write(&part, b"stale bytes from an older copy").unwrap();

        let (result, _) = run(&server, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
    }

    #[tokio::test]
    async fn a_dropped_connection_is_resumed_from_where_it_stopped() {
        let content = body(200_000);
        let server =
            TestServer::start(content.clone(), Behaviour { cut_first_after: Some(70_000), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");

        let (result, _) = run(&server, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests[1].contains("range: bytes="), "the second request continues: {}", requests[1]);
    }

    #[tokio::test]
    async fn an_error_status_is_reported_and_nothing_is_written() {
        let server = TestServer::start(body(10), Behaviour { status: Some(403), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");

        let (result, _) = run(&server, &part).await;

        assert_eq!(result, Err(DownloadError::Http(403)));
        assert!(!part.exists());
        assert_eq!(server.requests().len(), 1, "a refusal is not retried as it is");
    }

    #[tokio::test]
    async fn a_file_already_whole_is_recognised_from_the_servers_416() {
        let content = body(5_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        std::fs::write(&part, &content).unwrap();

        let (result, _) = run(&server, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
    }

    #[tokio::test]
    async fn stopping_keeps_what_arrived() {
        let content = body(2_000_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(20), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (stop_tx, stop) = watch::channel(false);
        let source =
            Source { url: server.url("/file"), headers: BTreeMap::new(), expected_size: None, ..Source::default() };

        let mut seen = 0u64;
        let result = fetch(&Client::new(), &source, &part, &stop, &mut |p| {
            seen = p.done;
            if p.done > 100_000 {
                let _ = stop_tx.send(true);
            }
        })
        .await;

        assert_eq!(result, Ok(Outcome::Stopped));
        let kept = std::fs::read(&part).unwrap();
        assert!(!kept.is_empty() && kept.len() < content.len());
        assert_eq!(kept, content[..kept.len()]);
        assert_eq!(kept.len() as u64, seen);
    }

    #[tokio::test]
    async fn an_unreachable_site_is_a_network_failure() {
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);
        // Port 1: nothing listens there, and no other test can take it (binding it needs root), as a port bound
        // and closed here could be, by a test's own server started meanwhile.
        let source = Source {
            url: "http://127.0.0.1:1/file".to_string(),
            headers: BTreeMap::new(),
            expected_size: None,
            ..Source::default()
        };

        let result = fetch(&Client::new(), &source, &dir.path().join("a.part"), &stop, &mut |_| {}).await;

        assert_eq!(result, Err(DownloadError::Network));
    }

    #[test]
    fn content_ranges_are_read() {
        let mut headers = HeaderMap::new();
        headers.insert(CONTENT_RANGE, "bytes 100-999/1000".parse().unwrap());
        assert_eq!(content_range(&headers), Some((100, Some(1000))));
        headers.insert(CONTENT_RANGE, "bytes 0-9/*".parse().unwrap());
        assert_eq!(content_range(&headers), Some((0, None)));
        headers.insert(CONTENT_RANGE, "bytes */1000".parse().unwrap());
        assert_eq!(content_range_total(&headers), Some(1000));
    }

    #[test]
    fn shared_credential_filter_checks_http_origin_and_strips_case_insensitively() {
        let map = |pairs: &[(&str, &str)]| -> BTreeMap<String, String> {
            pairs.iter().map(|(k, v)| ((*k).to_string(), (*v).to_string())).collect()
        };
        let all = map(&[
            ("Cookie", "sid=1"),
            ("Authorization", "Bearer tok"),
            ("Proxy-Authorization", "Basic creds"),
            ("Referer", "https://site.example/watch"),
            ("User-Agent", "Chaya-test"),
        ]);
        let kept = map(&[("Referer", "https://site.example/watch"), ("User-Agent", "Chaya-test")]);

        // Same origin: exact, default port, and host casing.
        assert_eq!(headers_for_url("https://video.example/seg.ts", "https://video.example/index.m3u8", &all), all);
        assert_eq!(headers_for_url("https://video.example:443/seg.ts", "https://video.example/index.m3u8", &all), all);
        assert_eq!(headers_for_url("https://VIDEO.EXAMPLE/seg.ts", "https://video.example/index.m3u8", &all), all);
        assert_eq!(headers_for_url("http://video.example:80/seg.ts", "http://video.example/index.m3u8", &all), all);

        // Host change, port change, HTTPS->HTTP downgrade, HTTP->HTTPS upgrade.
        assert_eq!(headers_for_url("https://cdn.example/seg.ts", "https://video.example/index.m3u8", &all), kept);
        assert_eq!(
            headers_for_url("https://video.example:8443/seg.ts", "https://video.example/index.m3u8", &all),
            kept
        );
        assert_eq!(headers_for_url("http://video.example/seg.ts", "https://video.example/index.m3u8", &all), kept);
        assert_eq!(headers_for_url("https://video.example/seg.ts", "http://video.example/index.m3u8", &all), kept);

        // Non-HTTP(S) schemes and invalid URLs fail closed.
        assert_eq!(headers_for_url("ftp://video.example/a", "ftp://video.example/b", &all), kept);
        assert_eq!(headers_for_url("file:///tmp/a", "file:///tmp/b", &all), kept);
        assert_eq!(headers_for_url("ws://video.example/a", "ws://video.example/b", &all), kept);
        assert_eq!(headers_for_url("not a url", "https://video.example/index.m3u8", &all), kept);
        assert_eq!(headers_for_url("https://video.example/seg.ts", "not a url", &all), kept);

        // Case-insensitive credential header stripping.
        let mixed = map(&[
            ("cookie", "a=1"),
            ("COOKIE", "b=2"),
            ("authorization", "Bearer a"),
            ("AUTHORIZATION", "Bearer b"),
            ("proxy-authorization", "Basic a"),
            ("PROXY-AUTHORIZATION", "Basic b"),
            ("User-Agent", "Chaya-test"),
        ]);
        assert_eq!(without_credentials(&mixed), map(&[("User-Agent", "Chaya-test")]));
    }

    fn googlevideo_client(server: &TestServer) -> Client {
        Client::builder()
            .no_proxy()
            .resolve("rr1.googlevideo.com", std::net::SocketAddr::from(([127, 0, 0, 1], server.port())))
            .build()
            .unwrap()
    }

    fn googlevideo_url(server: &TestServer, path: &str) -> String {
        format!("http://rr1.googlevideo.com:{}{path}", server.port())
    }

    fn has_bounded_range(request: &str) -> bool {
        request.lines().any(|line| {
            line.strip_prefix("range: bytes=")
                .and_then(|r| r.split_once('-'))
                .is_some_and(|(_, end)| !end.trim().is_empty())
        })
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn estimated_size_only_skips_piece_mode_on_first_start_resume_and_try_again() {
        let content = body(pieces::PIECE as usize + 256 * 1024);
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);

        // Cover both a 10 MiB-multiple estimated size and a non-multiple estimated size.
        for (label, estimated) in [("multiple", pieces::PIECE), ("non_multiple", pieces::PIECE + 512 * 1024)] {
            // 1. First start: downloads via ordinary HTTP without entering piece mode.
            let server = TestServer::start(content.clone(), Behaviour::default());
            let client = googlevideo_client(&server);
            let source = Source {
                url: googlevideo_url(&server, "/videoplayback"),
                expected_size: Some(estimated),
                exact_size: None,
                ..Source::default()
            };
            assert!(pieces::wanted(&source), "test host exercises pieces::wanted");

            let part = dir.path().join(format!("{label}-first.mp4.part"));
            let result = fetch(&client, &source, &part, &stop, &mut |_| {}).await;
            assert_eq!(result, Ok(Outcome::Done), "{label} first start");
            assert_eq!(std::fs::read(&part).unwrap(), content);
            assert!(!pieces::log_path(&part).exists());
            let requests = server.requests();
            assert_eq!(requests.len(), 1, "{label} first start uses one ordinary request");
            assert!(!has_bounded_range(&requests[0]), "{label} first start sends no bounded range");

            // 2. Pause and resume after fallback: preserves every byte already on disk past 10 MiB.
            let resume_server = TestServer::start(content.clone(), Behaviour::default());
            let resume_client = googlevideo_client(&resume_server);
            let resume_source = Source {
                url: googlevideo_url(&resume_server, "/videoplayback"),
                expected_size: Some(estimated),
                exact_size: None,
                ..Source::default()
            };
            let part = dir.path().join(format!("{label}-resume.mp4.part"));
            let have = pieces::PIECE as usize + 64 * 1024;
            std::fs::write(&part, &content[..have]).unwrap();

            let result = fetch(&resume_client, &resume_source, &part, &stop, &mut |_| {}).await;
            assert_eq!(result, Ok(Outcome::Done), "{label} resume");
            assert_eq!(std::fs::read(&part).unwrap(), content);
            assert!(!pieces::log_path(&part).exists());
            let requests = resume_server.requests();
            assert_eq!(requests.len(), 1, "{label} resume sends one open-ended range request");
            assert!(
                requests[0].contains(&format!("range: bytes={have}-")),
                "{label} resume continues from exact byte offset: {}",
                requests[0]
            );
            assert!(!has_bounded_range(&requests[0]));

            // 3. Try again after a dropped connection: continues from every byte received without piece mode.
            let cut_at = pieces::PIECE as usize + 32 * 1024;
            let retry_server =
                TestServer::start(content.clone(), Behaviour { cut_first_after: Some(cut_at), ..Behaviour::default() });
            let retry_client = googlevideo_client(&retry_server);
            let retry_source = Source {
                url: googlevideo_url(&retry_server, "/videoplayback"),
                expected_size: Some(estimated),
                exact_size: None,
                ..Source::default()
            };
            let part = dir.path().join(format!("{label}-retry.mp4.part"));

            let result = fetch(&retry_client, &retry_source, &part, &stop, &mut |_| {}).await;
            assert_eq!(result, Ok(Outcome::Done), "{label} try again");
            assert_eq!(std::fs::read(&part).unwrap(), content);
            assert!(!pieces::log_path(&part).exists());
            let requests = retry_server.requests();
            assert_eq!(requests.len(), 2, "{label} try again recovers in two ordinary requests");
            assert!(requests.iter().all(|r| !has_bounded_range(r)), "{label} try again sends no bounded ranges");
            assert!(requests[1].contains("range: bytes="), "{label} second request continues from partial file");
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn exact_size_uses_piece_mode_on_googlevideo_and_falls_back_cleanly_on_mismatch() {
        let content = body(pieces::PIECE as usize + 256 * 1024);
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);

        // Verified exact_size still uses parallel bounded-range piece downloads on googlevideo.com.
        let server = TestServer::start(content.clone(), Behaviour::default());
        let client = googlevideo_client(&server);
        let source = Source {
            url: googlevideo_url(&server, "/videoplayback"),
            expected_size: Some(content.len() as u64),
            exact_size: Some(content.len() as u64),
            ..Source::default()
        };
        let part = dir.path().join("exact.mp4.part");
        let result = fetch(&client, &source, &part, &stop, &mut |_| {}).await;
        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!pieces::log_path(&part).exists());
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert!(requests.iter().all(|r| has_bounded_range(r)), "exact_size uses piece mode");

        // Even if exact_size disagrees with the server (10 MiB-multiple or non-multiple), pause/resume after
        // fallback preserves every byte on disk and finishes cleanly via ordinary HTTP.
        for (label, stale_exact) in [("multiple", pieces::PIECE), ("non_multiple", pieces::PIECE + 512 * 1024)] {
            let server = TestServer::start(content.clone(), Behaviour::default());
            let client = googlevideo_client(&server);
            let source = Source {
                url: googlevideo_url(&server, "/videoplayback"),
                expected_size: Some(stale_exact),
                exact_size: Some(stale_exact),
                ..Source::default()
            };
            let part = dir.path().join(format!("mismatch-{label}.mp4.part"));
            let have = pieces::PIECE as usize + 64 * 1024;
            std::fs::write(&part, &content[..have]).unwrap();

            let result = fetch(&client, &source, &part, &stop, &mut |_| {}).await;
            assert_eq!(result, Ok(Outcome::Done), "{label} mismatch resume");
            assert_eq!(std::fs::read(&part).unwrap(), content);
            assert!(!pieces::log_path(&part).exists());
            let requests = server.requests();
            assert!(
                requests.last().unwrap().contains(&format!("range: bytes={have}-")),
                "{label} fallback continues from exact byte offset without truncating: {:?}",
                requests
            );
        }
    }

    #[tokio::test]
    async fn transient_5xx_responses_are_retried_and_recover() {
        let content = body(120_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { path_status: [("/file".to_string(), (503, Some(2)))].into(), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert_eq!(server.requests().len(), 3, "two 503s then 200");
    }

    #[tokio::test]
    async fn persistent_5xx_exhausts_retries_and_preserves_http_error() {
        let server = TestServer::start(
            body(10_000),
            Behaviour { path_status: [("/file".to_string(), (503, None))].into(), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Err(DownloadError::Http(503)));
        assert_eq!(result.unwrap_err().message(), "The site had a problem. Try again in a while.");
        assert_eq!(server.requests().len(), 3, "initial attempt + 2 retries");
        assert!(!part.exists());
    }

    #[tokio::test]
    async fn persistent_incomplete_exhausts_retries_and_preserves_incomplete_error() {
        let content = body(100_000);
        let server = TestServer::start(content.clone(), Behaviour { partial_206_len: Some(0), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        std::fs::write(&part, &content[..40_000]).unwrap();
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Err(DownloadError::Incomplete));
        assert_eq!(result.unwrap_err().message(), "The download ended before the whole file arrived.");
        assert_eq!(server.requests().len(), 3, "initial attempt + 2 retries");
        assert_eq!(std::fs::read(&part).unwrap().len(), 40_000);
    }

    #[tokio::test]
    async fn repeated_drops_with_forward_progress_reset_the_retry_budget() {
        let content = body(200_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { path_cut_after: [("/file".to_string(), (40_000, Some(4)))].into(), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        let requests = server.requests();
        assert_eq!(requests.len(), 5, "4 drops with forward progress exceed the 2-retry budget and finish on the 5th");
        for (i, req) in requests.iter().enumerate().skip(1) {
            assert!(req.contains("range: bytes="), "request {i} resumes from partial file: {req}");
        }
    }

    #[tokio::test]
    async fn non_resumable_200_drops_do_not_reset_the_retry_budget() {
        let content = body(200_000);
        let server = TestServer::start(
            content,
            Behaviour {
                ignore_range: true,
                path_cut_after: [("/file".to_string(), (40_000, None))].into(),
                ..Behaviour::default()
            },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Err(DownloadError::Network));
        assert_eq!(
            server.requests().len(),
            3,
            "first 200 grows .part (0 -> 40k), next two truncate to 40k without progress and exhaust retries"
        );
    }

    #[tokio::test]
    async fn non_retryable_4xx_statuses_fail_immediately() {
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);
        for status in [401, 403, 404, 410, 429] {
            let server = TestServer::start(body(10), Behaviour { status: Some(status), ..Behaviour::default() });
            let part = dir.path().join(format!("{status}.mp4.part"));
            let source = Source { url: server.url("/file"), ..Source::default() };

            let result =
                fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

            assert_eq!(result, Err(DownloadError::Http(status)), "HTTP {status}");
            assert_eq!(server.requests().len(), 1, "HTTP {status} must not be retried");
        }
    }

    #[test]
    fn source_serialization_strips_credential_headers_case_insensitively() {
        let headers: BTreeMap<String, String> = [
            ("Cookie", "sid=secret-1"),
            ("cookie", "sid=secret-2"),
            ("COOKIE", "sid=secret-3"),
            ("Authorization", "Bearer secret-a"),
            ("aUtHoRiZaTiOn", "Bearer secret-b"),
            ("Proxy-Authorization", "Basic secret-p1"),
            ("PROXY-AUTHORIZATION", "Basic secret-p2"),
            ("User-Agent", "Chaya-test"),
            ("Referer", "https://site.example/watch"),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect();
        let source =
            Source { url: "https://media.example/video.mp4".into(), headers: headers.clone(), ..Source::default() };

        let json = serde_json::to_string(&source).unwrap();
        let lower = json.to_ascii_lowercase();
        for forbidden in ["secret-1", "secret-2", "secret-3", "secret-a", "secret-b", "secret-p1", "secret-p2"] {
            assert!(!lower.contains(forbidden), "serialized Source leaked {forbidden}: {json}");
        }

        let decoded: Source = serde_json::from_str(&json).unwrap();
        assert_eq!(
            decoded.headers,
            BTreeMap::from([
                ("Referer".to_string(), "https://site.example/watch".to_string()),
                ("User-Agent".to_string(), "Chaya-test".to_string()),
            ])
        );
        // In-memory headers remain intact for the active session.
        assert_eq!(source.headers, headers);
    }

    #[tokio::test]
    async fn max_bytes_rejects_oversized_fresh_content_length_and_deletes_part() {
        let content = body(100_000);
        let server = TestServer::start(content, Behaviour { ignore_range: true, ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("model.bin.part");
        std::fs::write(&part, b"existing partial").unwrap();
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), max_bytes: Some(50_000), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Err(DownloadError::SizeExceeded));
        assert!(!part.exists(), ".part must be deleted when declared size exceeds max_bytes");
        assert_eq!(server.requests().len(), 1, "SizeExceeded must not be retried");
    }

    #[tokio::test]
    async fn max_bytes_aborts_oversized_chunked_stream_and_deletes_part() {
        let content = body(100_000);
        let server = TestServer::start(content, Behaviour { chunked_200: true, ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("model.bin.part");
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: server.url("/file"), max_bytes: Some(50_000), ..Source::default() };

        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;

        assert_eq!(result, Err(DownloadError::SizeExceeded));
        assert!(!part.exists(), ".part must be closed and deleted when chunked stream exceeds max_bytes");
        assert_eq!(server.requests().len(), 1, "SizeExceeded must not be retried");
    }

    #[tokio::test]
    async fn max_bytes_rejects_resumed_part_overflow_and_oversized_existing_part() {
        let content = body(100_000);
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);

        // 1. Resumed 206 with declared Content-Range total > max_bytes.
        let declared_server = TestServer::start(content.clone(), Behaviour::default());
        let part = dir.path().join("declared-resume.part");
        std::fs::write(&part, &content[..40_000]).unwrap();
        let source = Source { url: declared_server.url("/file"), max_bytes: Some(80_000), ..Source::default() };
        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;
        assert_eq!(result, Err(DownloadError::SizeExceeded));
        assert!(!part.exists());
        assert_eq!(declared_server.requests().len(), 1);

        // 2. Resumed 206 with chunked transfer and unknown Content-Range total (*).
        let chunked_server = TestServer::start(
            content.clone(),
            Behaviour {
                chunked_206: true,
                content_range_override: Some(Some("bytes 40000-99999/*".to_string())),
                ..Behaviour::default()
            },
        );
        let part = dir.path().join("chunked-resume.part");
        std::fs::write(&part, &content[..40_000]).unwrap();
        let source = Source { url: chunked_server.url("/file"), max_bytes: Some(80_000), ..Source::default() };
        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;
        assert_eq!(result, Err(DownloadError::SizeExceeded));
        assert!(!part.exists());
        assert_eq!(chunked_server.requests().len(), 1);

        // 3. Existing .part already larger than max_bytes fails before any network request.
        let untouched_server = TestServer::start(content.clone(), Behaviour::default());
        let part = dir.path().join("already-too-large.part");
        std::fs::write(&part, &content[..90_000]).unwrap();
        let source = Source { url: untouched_server.url("/file"), max_bytes: Some(80_000), ..Source::default() };
        let result = fetch_with_waits(&Client::new(), &source, &part, &stop, &mut |_| {}, &[Duration::ZERO; 2]).await;
        assert_eq!(result, Err(DownloadError::SizeExceeded));
        assert!(!part.exists());
        assert_eq!(untouched_server.requests().len(), 0);
    }

    #[tokio::test]
    async fn ordinary_download_without_max_bytes_allows_body_larger_than_estimated_expected_size() {
        let content = body(100_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("media.mp4.part");
        let (_tx, stop) = watch::channel(false);
        let source =
            Source { url: server.url("/file"), expected_size: Some(50_000), max_bytes: None, ..Source::default() };

        let result = fetch(&Client::new(), &source, &part, &stop, &mut |_| {}).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), content);
    }
}

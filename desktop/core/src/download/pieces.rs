//! Fetching a file in pieces, several at once, for YouTube's servers (`googlevideo.com`), which send one
//! request at about the speed of playback. As on the phone (`HttpDownloader`, `PieceLog`): 10 MB pieces, three
//! at a time, each written at its place in the `.part` file, and `<part>.pieces` listing the pieces that are
//! whole, so a resume asks only for the missing ones. A server that answers a piece with anything but that
//! piece gets the rest of the file the ordinary way.

use std::collections::BTreeSet;
use std::io::SeekFrom;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use futures_util::stream::{FuturesUnordered, StreamExt};
use reqwest::header::RANGE;
use reqwest::Client;
use tokio::fs::OpenOptions;
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tokio::sync::watch;

use super::error::DownloadError;
use super::http::{self, until_stopped, Outcome, Progress, Source};

pub const PIECE: u64 = 10 * 1024 * 1024;
pub const AT_ONCE: usize = 3;

/// How a file of `total` bytes is fetched: in pieces of `piece` bytes, `at_once` at a time.
#[derive(Clone, Copy, Debug)]
pub struct Layout {
    pub total: u64,
    pub piece: u64,
    pub at_once: usize,
}

impl Layout {
    /// YouTube's file, as the phone fetches it.
    pub fn for_file(total: u64) -> Layout {
        Layout { total, piece: PIECE, at_once: AT_ONCE }
    }
}

/// Whether `source` is on a server that is faster in pieces.
pub fn wanted(source: &Source) -> bool {
    url::Url::parse(&source.url).is_ok_and(|url| is_googlevideo(&url))
}

pub(super) fn is_googlevideo(url: &url::Url) -> bool {
    url.domain().is_some_and(|host| host == "googlevideo.com" || host.ends_with(".googlevideo.com"))
}

/// How it went: the file is whole, it was stopped, or the server would not serve pieces (the `.part` file then
/// holds the whole pieces from its start, ready to be continued the ordinary way).
#[derive(Debug, PartialEq, Eq)]
pub enum PieceOutcome {
    Finished(Outcome),
    NoPieces,
}

pub fn log_path(part: &Path) -> PathBuf {
    let mut name = part.file_name().unwrap_or_default().to_os_string();
    name.push(".pieces");
    part.with_file_name(name)
}

/// Fetches `source` into `part` in pieces, as `layout` says.
pub async fn fetch(
    client: &Client,
    source: &Source,
    part: &Path,
    layout: Layout,
    stop: &watch::Receiver<bool>,
    on_progress: &mut (dyn FnMut(Progress) + Send),
) -> Result<PieceOutcome, DownloadError> {
    let Layout { total, piece, at_once } = layout;
    let log = log_path(part);
    let count = total.div_ceil(piece);
    let has_log = tokio::fs::try_exists(&log).await.map_err(io)?;
    let (mut whole, pruned) = whole_pieces(part, &log, layout).await?;
    let range = |i: u64| (i * piece, ((i + 1) * piece).min(total) - 1);
    let mut waiting: Vec<u64> = (0..count).filter(|i| !whole.contains(i)).collect();
    waiting.reverse();

    let mut stop_signal = stop.clone();
    let first_confirmed = if !has_log {
        // Without a piece log, do not trust an inferred completion from .part's length; let the ordinary
        // HTTP path confirm completion or fetch the rest from the server.
        let Some(first_i) = waiting.pop() else {
            return Ok(PieceOutcome::NoPieces);
        };
        if *stop_signal.borrow() {
            return Ok(PieceOutcome::Finished(Outcome::Stopped));
        }
        let (start, end) = range(first_i);
        match request_piece_with_retry(client, source, (start, end, total), &mut stop_signal).await {
            Ok((response, tries)) => Some((first_i, response, tries)),
            // The server would not serve this piece at `total`; leave .part untouched for the ordinary way.
            Err(PieceError::Refused) => return Ok(PieceOutcome::NoPieces),
            Err(PieceError::Stopped) => return Ok(PieceOutcome::Finished(Outcome::Stopped)),
            Err(PieceError::Failed(error)) => return Err(error),
        }
    } else {
        None
    };

    // Keep a log even before the first piece has arrived, and rewrite it if any stale entries were pruned before
    // resizing .part. From now on the length no longer says what arrived.
    if !has_log || pruned {
        let mut file = OpenOptions::new().create(true).write(true).truncate(true).open(&log).await.map_err(io)?;
        for i in &whole {
            file.write_all(format!("{i}\n").as_bytes()).await.map_err(io)?;
        }
        file.sync_all().await.map_err(io)?;
    }
    // The file at its full length, so each piece can be written at its place.
    let file = OpenOptions::new().create(true).write(true).truncate(false).open(part).await.map_err(io)?;
    file.set_len(total).await.map_err(io)?;
    file.sync_all().await.map_err(io)?;
    drop(file);

    let arrived = Arc::new(AtomicU64::new(whole.iter().map(|i| range(*i).1 - range(*i).0 + 1).sum()));
    let mut running = FuturesUnordered::new();
    let mut ticker = tokio::time::interval(Duration::from_millis(200));
    let (stop_pieces, piece_stop) = watch::channel(false);
    on_progress(Progress { done: arrived.load(Ordering::Relaxed), total: Some(total) });

    let mut first_confirmed = first_confirmed;
    let result = loop {
        while running.len() < at_once {
            let (i, initial) = match first_confirmed.take() {
                Some((i, response, tries)) => (i, Some((response, tries))),
                None => match waiting.pop() {
                    Some(i) => (i, None),
                    None => break,
                },
            };
            let (start, end) = range(i);
            let (client, source, part, arrived) = (client.clone(), source.clone(), part.to_path_buf(), arrived.clone());
            let stop = piece_stop.clone();
            running.push(async move {
                (i, fetch_piece(&client, &source, &part, (start, end, total), &arrived, stop, initial).await)
            });
        }
        if running.is_empty() {
            break Ok(Outcome::Done);
        }
        tokio::select! {
            Some((i, result)) = running.next() => match result {
                Ok(()) => {
                    if let Err(error) = note_whole(&log, i).await {
                        break Err(PieceError::Failed(error));
                    }
                    whole.insert(i);
                }
                Err(error) => break Err(error),
            },
            _ = ticker.tick() => on_progress(Progress { done: arrived.load(Ordering::Relaxed), total: Some(total) }),
            _ = until_stopped(&mut stop_signal) => break Ok(Outcome::Stopped),
        }
    };
    // Let writes already in progress finish before any fallback or fresh address can touch the file.
    let _ = stop_pieces.send(true);
    drain_running(&mut running, &log, &mut whole).await;
    match result {
        Ok(Outcome::Done) => {
            let file = OpenOptions::new().write(true).open(part).await.map_err(io)?;
            file.sync_all().await.map_err(io)?;
            drop(file);
            on_progress(Progress { done: total, total: Some(total) });
            http::remove(&log).await?;
            Ok(PieceOutcome::Finished(Outcome::Done))
        }
        Ok(Outcome::Stopped) | Err(PieceError::Stopped) => Ok(PieceOutcome::Finished(Outcome::Stopped)),
        Err(PieceError::Refused) => {
            keep_leading_pieces(part, &log, &whole, piece).await?;
            Ok(PieceOutcome::NoPieces)
        }
        Err(PieceError::Failed(error)) => Err(error),
    }
}

/// Drains in-flight piece workers, recording any that completed cleanly without masking the primary exit result.
async fn drain_running<F>(running: &mut FuturesUnordered<F>, log: &Path, whole: &mut BTreeSet<u64>)
where
    F: std::future::Future<Output = (u64, Result<(), PieceError>)>,
{
    while let Some((i, outcome)) = running.next().await {
        if outcome.is_ok() && note_whole(log, i).await.is_ok() {
            whole.insert(i);
        }
    }
}

enum PieceError {
    /// The server answered with something other than the piece.
    Refused,
    Stopped,
    Failed(DownloadError),
}

/// Sends a piece request with the same retry policy as `fetch_piece`, returning the confirmed response and the
/// number of retries already spent.
async fn request_piece_with_retry(
    client: &Client,
    source: &Source,
    piece: (u64, u64, u64),
    stop: &mut watch::Receiver<bool>,
) -> Result<(reqwest::Response, u64), PieceError> {
    let mut tries = 0;
    loop {
        match request_piece(client, source, piece, stop).await {
            Err(PieceError::Failed(DownloadError::Network | DownloadError::Http(500..=599))) if tries < 2 => {
                tries += 1;
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(1 + 2 * tries)) => {}
                    _ = until_stopped(stop) => return Err(PieceError::Stopped),
                }
            }
            Err(error) => return Err(error),
            Ok(response) => return Ok((response, tries)),
        }
    }
}

/// Fetches bytes `start..=end` into their place in `part`, trying a dropped connection or temporary server error
/// twice more.
async fn fetch_piece(
    client: &Client,
    source: &Source,
    part: &Path,
    piece: (u64, u64, u64),
    arrived: &AtomicU64,
    mut stop: watch::Receiver<bool>,
    mut initial: Option<(reqwest::Response, u64)>,
) -> Result<(), PieceError> {
    let mut tries = initial.as_ref().map_or(0, |(_, tries)| *tries);
    loop {
        let mut written = 0;
        let result = match initial.take() {
            Some((response, _)) => write_piece_response(response, part, piece, arrived, &mut written, &mut stop).await,
            None => match request_piece(client, source, piece, &mut stop).await {
                Ok(response) => write_piece_response(response, part, piece, arrived, &mut written, &mut stop).await,
                Err(error) => Err(error),
            },
        };
        match result {
            Err(PieceError::Failed(DownloadError::Network | DownloadError::Http(500..=599))) if tries < 2 => {
                tries += 1;
                arrived.fetch_sub(written, Ordering::Relaxed);
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(1 + 2 * tries)) => {}
                    _ = until_stopped(&mut stop) => return Err(PieceError::Stopped),
                }
            }
            Err(error) => {
                arrived.fetch_sub(written, Ordering::Relaxed);
                return Err(error);
            }
            Ok(()) => return Ok(()),
        }
    }
}

/// Sends a bounded `Range` request for `piece` (`(first byte, last byte, the file's length)`) and checks that the
/// server answered `206` with that exact `Content-Range`.
async fn request_piece(
    client: &Client,
    source: &Source,
    (start, end, total): (u64, u64, u64),
    stop: &mut watch::Receiver<bool>,
) -> Result<reqwest::Response, PieceError> {
    let failed = |e: &reqwest::Error| PieceError::Failed(DownloadError::from_http(e));
    let mut request = client.get(&source.url).header(RANGE, format!("bytes={start}-{end}"));
    for (name, value) in &source.headers {
        request = request.header(name.as_str(), value.as_str());
    }
    let response = tokio::select! {
        biased;
        _ = until_stopped(stop) => return Err(PieceError::Stopped),
        response = request.send() => response.map_err(|e| failed(&e))?,
    };
    match response.status().as_u16() {
        206 => {}
        // The address was refused, so another request for the same file will not help.
        status @ (401 | 403 | 404 | 410 | 429) => return Err(PieceError::Failed(DownloadError::Http(status))),
        // Temporary server errors are retried as piece failures rather than treated as piece-mode refusals.
        status @ 500..=599 => return Err(PieceError::Failed(DownloadError::Http(status))),
        _ => return Err(PieceError::Refused),
    }
    // "bytes start-end/total": the piece asked for, of a file as long as expected. A size yt-dlp only estimated
    // is caught here, and the file then comes the ordinary way.
    if http::byte_range(response.headers()) != Some((start, end, Some(total))) {
        return Err(PieceError::Refused);
    }
    Ok(response)
}

/// Streams a confirmed piece response into `part` at `start..=end`.
async fn write_piece_response(
    response: reqwest::Response,
    part: &Path,
    (start, end, _total): (u64, u64, u64),
    arrived: &AtomicU64,
    written: &mut u64,
    stop: &mut watch::Receiver<bool>,
) -> Result<(), PieceError> {
    let mut file = OpenOptions::new().write(true).open(part).await.map_err(|e| PieceError::Failed(io(e)))?;
    file.seek(SeekFrom::Start(start)).await.map_err(|e| PieceError::Failed(io(e)))?;
    let mut body = response.bytes_stream();
    let length = end - start + 1;
    loop {
        let chunk = tokio::select! {
            biased;
            _ = until_stopped(stop) => {
                file.flush().await.map_err(|e| PieceError::Failed(io(e)))?;
                return Err(PieceError::Stopped);
            }
            chunk = body.next() => chunk,
        };
        let Some(chunk) = chunk else { break };
        let Ok(chunk) = chunk else {
            file.flush().await.map_err(|e| PieceError::Failed(io(e)))?;
            return Err(PieceError::Failed(DownloadError::Network));
        };
        let room = (length - *written).min(chunk.len() as u64) as usize;
        file.write_all(&chunk[..room]).await.map_err(|e| PieceError::Failed(io(e)))?;
        *written += room as u64;
        arrived.fetch_add(room as u64, Ordering::Relaxed);
    }
    file.flush().await.map_err(|e| PieceError::Failed(io(e)))?;
    if *written != length {
        return Err(PieceError::Failed(DownloadError::Network));
    }
    file.sync_data().await.map_err(|e| PieceError::Failed(io(e)))?;
    Ok(())
}

/// The pieces already whole: those the log lists, or for a `.part` file from an ordinary download, the whole
/// pieces at its start. Also reports whether any stale indices were pruned from an existing log.
async fn whole_pieces(part: &Path, log: &Path, layout: Layout) -> Result<(BTreeSet<u64>, bool), DownloadError> {
    let Layout { total, piece, .. } = layout;
    let length = match tokio::fs::metadata(part).await {
        Ok(meta) => meta.len(),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => 0,
        Err(e) => return Err(io(e)),
    };
    match tokio::fs::read_to_string(log).await {
        Ok(text) => {
            let logged = logged_pieces(&text);
            let whole: BTreeSet<u64> = logged
                .iter()
                .copied()
                .filter(|i| *i < total.div_ceil(piece) && (i + 1).saturating_mul(piece).min(total) <= length)
                .collect();
            let pruned = whole.len() < logged.len();
            Ok((whole, pruned))
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(((0..(length.min(total) / piece)).collect(), false)),
        Err(e) => Err(io(e)),
    }
}

pub(super) fn logged_pieces(text: &str) -> BTreeSet<u64> {
    text.lines().filter_map(|l| l.trim().parse().ok()).collect()
}

/// Notes a whole piece, before anything else depends on it.
async fn note_whole(log: &Path, i: u64) -> Result<(), DownloadError> {
    let mut file = OpenOptions::new().create(true).append(true).open(log).await.map_err(io)?;
    file.write_all(format!("{i}\n").as_bytes()).await.map_err(io)?;
    file.sync_all().await.map_err(io)
}

/// Cuts `part` back to the whole pieces at its start, for the ordinary way to continue from, and forgets the log.
async fn keep_leading_pieces(part: &Path, log: &Path, whole: &BTreeSet<u64>, piece: u64) -> Result<(), DownloadError> {
    let leading = (0..).take_while(|i| whole.contains(i)).count() as u64;
    let file = OpenOptions::new().write(true).open(part).await.map_err(io)?;
    file.set_len(leading * piece).await.map_err(io)?;
    file.sync_all().await.map_err(io)?;
    drop(file);
    http::remove(log).await
}

fn io(error: std::io::Error) -> DownloadError {
    DownloadError::from_io(&error)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::download::testserver::{Behaviour, TestServer};

    fn body(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i * 7 % 255) as u8).collect()
    }

    fn source(server: &TestServer) -> Source {
        Source {
            url: server.url("/videoplayback"),
            headers: Default::default(),
            expected_size: None,
            ..Source::default()
        }
    }

    #[test]
    fn only_youtubes_file_servers_are_fetched_in_pieces() {
        let at = |url: &str| Source {
            url: url.into(),
            headers: Default::default(),
            expected_size: None,
            ..Source::default()
        };
        assert!(wanted(&at("https://rr3---sn-abc.googlevideo.com/videoplayback?id=1")));
        assert!(!wanted(&at("https://www.youtube.com/watch?v=x")));
        assert!(!wanted(&at("https://googlevideo.com.example/videoplayback")));
        assert!(!wanted(&at("https://cdn.tiktok.example/video.mp4")));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn the_pieces_are_fetched_three_at_a_time_and_put_in_their_places() {
        let content = body(1_050_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);
        let mut last = None;

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 1_050_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |p| last = Some(p),
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!log_path(&part).exists(), "the log goes once the file is whole");
        assert_eq!(last, Some(Progress { done: 1_050_000, total: Some(1_050_000) }));
        let requests = server.requests();
        assert_eq!(requests.len(), 11);
        assert!(requests.iter().any(|r| r.contains("range: bytes=1000000-1049999")), "the last piece is short");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_resume_asks_only_for_the_pieces_the_log_does_not_list() {
        let content = body(500_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        // Pieces 1 and 3 arrived before the pause; their bytes are in place.
        let mut partial = vec![0u8; 500_000];
        for i in [1usize, 3] {
            partial[i * 100_000..(i + 1) * 100_000].copy_from_slice(&content[i * 100_000..(i + 1) * 100_000]);
        }
        std::fs::write(&part, &partial).unwrap();
        std::fs::write(log_path(&part), "1\n3\n").unwrap();
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 500_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        let mut asked: Vec<String> = server
            .requests()
            .iter()
            .filter_map(|r| r.lines().find(|l| l.starts_with("range:")).map(String::from))
            .collect();
        asked.sort();
        assert_eq!(asked, ["range: bytes=0-99999", "range: bytes=200000-299999", "range: bytes=400000-499999"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_file_from_an_ordinary_download_keeps_the_whole_pieces_at_its_start() {
        let content = body(300_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        std::fs::write(&part, &content[..150_000]).unwrap();
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert_eq!(server.requests().len(), 2, "piece 0 was already whole");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_server_that_will_not_serve_pieces_leaves_the_leading_pieces_for_the_ordinary_way() {
        let server = TestServer::start(body(300_000), Behaviour { refuse_pieces: true, ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::NoPieces));
        assert!(!part.exists(), "a refusal before confirmation does not create .part");
        assert!(!log_path(&part).exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_refused_piece_fails_the_download_for_retry() {
        let server = TestServer::start(body(10), Behaviour { status: Some(403), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Err(DownloadError::Http(403)));
        assert!(!part.exists(), "a 403 before confirmation does not preallocate .part");
        assert!(!log_path(&part).exists(), "a 403 before confirmation does not create <part>.pieces");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn stopping_keeps_the_log_of_whole_pieces() {
        let content = body(2_000_000);
        let server =
            TestServer::start(content, Behaviour { chunk_delay: Duration::from_millis(10), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (stop_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 2_000_000, piece: 50_000, at_once: 3 },
            &stop,
            &mut |p| {
                if p.done > 300_000 {
                    let _ = stop_tx.send(true);
                }
            },
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::Finished(Outcome::Stopped)));
        let listed = std::fs::read_to_string(log_path(&part)).unwrap();
        assert!(!listed.trim().is_empty(), "whole pieces are remembered");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_transient_503_on_a_piece_is_retried_and_recovers() {
        let content = body(300_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { range_status: [(100_000, (503, Some(1)))].into(), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!log_path(&part).exists());
        let piece1_requests =
            server.requests().into_iter().filter(|r| r.contains("range: bytes=100000-199999")).count();
        assert_eq!(piece1_requests, 2, "piece 1 failed once with 503 and succeeded on retry");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_persistent_503_fails_without_wiping_partial_progress_while_piece_0_is_in_flight() {
        let content = body(300_000);
        // Piece 0 stays in flight long enough for piece 1 to exhaust its 2 retries (3s + 5s = 8s),
        // while piece 2 completes immediately.
        let server = TestServer::start(
            content.clone(),
            Behaviour {
                range_status: [(100_000, (503, None))].into(),
                range_delay: [(0, Duration::from_secs(12))].into(),
                ..Behaviour::default()
            },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        // Piece mode is already confirmed (log present), so all 3 pieces launch in parallel.
        std::fs::write(&part, vec![0u8; 300_000]).unwrap();
        std::fs::write(log_path(&part), "").unwrap();
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Err(DownloadError::Http(503)));
        let partial = std::fs::read(&part).unwrap();
        assert_eq!(partial.len(), 300_000, ".part stays preallocated instead of being truncated to 0");
        assert_eq!(&partial[200_000..300_000], &content[200_000..300_000], "piece 2 bytes stay intact");
        let logged = logged_pieces(&std::fs::read_to_string(log_path(&part)).unwrap());
        assert_eq!(logged, BTreeSet::from([2]), "piece 2 stays recorded in <part>.pieces");
        let piece1_requests =
            server.requests().into_iter().filter(|r| r.contains("range: bytes=100000-199999")).count();
        assert_eq!(piece1_requests, 3, "initial request plus two retries");

        // Resuming against a healthy server asks only for the missing pieces (0 and 1).
        let healthy = TestServer::start(content.clone(), Behaviour::default());
        let resumed = fetch(
            &Client::new(),
            &source(&healthy),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(resumed, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!log_path(&part).exists());
        let mut asked: Vec<String> = healthy
            .requests()
            .iter()
            .filter_map(|r| r.lines().find(|l| l.starts_with("range:")).map(String::from))
            .collect();
        asked.sort();
        assert_eq!(asked, ["range: bytes=0-99999", "range: bytes=100000-199999"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn draining_running_records_finished_pieces_and_keeps_leading_pieces_on_refusal() {
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.mp4.part");
        let log = log_path(&part);
        std::fs::write(&part, vec![0u8; 300_000]).unwrap();
        std::fs::write(&log, "").unwrap();

        let mut running = FuturesUnordered::new();
        running.push(std::future::ready((0u64, Ok(()))));
        running.push(std::future::ready((1u64, Err(PieceError::Stopped))));
        running.push(std::future::ready((2u64, Ok(()))));
        let mut whole = BTreeSet::new();

        drain_running(&mut running, &log, &mut whole).await;

        assert_eq!(whole, BTreeSet::from([0, 2]));
        assert_eq!(logged_pieces(&std::fs::read_to_string(&log).unwrap()), BTreeSet::from([0, 2]));

        // When a leading piece finishes during drain after a refusal, keep_leading_pieces preserves it.
        keep_leading_pieces(&part, &log, &whole, 100_000).await.unwrap();
        assert_eq!(std::fs::metadata(&part).unwrap().len(), 100_000);
        assert!(!log.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn draining_running_omits_piece_when_log_write_fails() {
        let dir = tempfile::tempdir().unwrap();
        // A directory cannot be opened for appending, so note_whole fails.
        let unwritable_log = dir.path().join("a.mp4.part.pieces");
        std::fs::create_dir(&unwritable_log).unwrap();

        let mut running = FuturesUnordered::new();
        running.push(async { (0u64, Ok(())) });
        let mut whole = BTreeSet::new();

        drain_running(&mut running, &unwritable_log, &mut whole).await;

        assert!(whole.is_empty(), "a piece whose log write failed is not inserted into whole");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_416_bounded_range_refusal_still_falls_back_and_429_does_not_retry() {
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);

        let refused =
            TestServer::start(body(300_000), Behaviour { bounded_range_status: Some(416), ..Behaviour::default() });
        let part_416 = dir.path().join("refused.mp4.part");
        let res_416 = fetch(
            &Client::new(),
            &source(&refused),
            &part_416,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;
        assert_eq!(res_416, Ok(PieceOutcome::NoPieces));
        assert!(!part_416.exists());
        assert!(!log_path(&part_416).exists());

        let rate_limited = TestServer::start(body(300_000), Behaviour { status: Some(429), ..Behaviour::default() });
        let part_429 = dir.path().join("limited.mp4.part");
        let res_429 = fetch(
            &Client::new(),
            &source(&rate_limited),
            &part_429,
            Layout { total: 300_000, piece: 100_000, at_once: 1 },
            &stop,
            &mut |_| {},
        )
        .await;
        assert_eq!(res_429, Err(DownloadError::Http(429)));
        assert_eq!(rate_limited.requests().len(), 1, "429 fails immediately without retry");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn absent_log_with_part_covering_total_returns_no_pieces_without_modifying_part() {
        let content = body(300_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let (_tx, stop) = watch::channel(false);

        for existing_len in [200_000usize, 250_000usize] {
            let part = dir.path().join(format!("existing-{existing_len}.mp4.part"));
            std::fs::write(&part, &content[..existing_len]).unwrap();

            let result = fetch(
                &Client::new(),
                &source(&server),
                &part,
                Layout { total: 200_000, piece: 100_000, at_once: 3 },
                &stop,
                &mut |_| {},
            )
            .await;

            assert_eq!(result, Ok(PieceOutcome::NoPieces));
            assert_eq!(std::fs::read(&part).unwrap(), &content[..existing_len], ".part is untouched");
            assert!(!log_path(&part).exists());
        }
        assert!(server.requests().is_empty(), "no piece requests sent when waiting is empty without a log");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn first_piece_content_range_mismatch_preserves_existing_part_bytes_without_preallocating() {
        let content = body(320_000);
        let server = TestServer::start(content.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("partial.mp4.part");
        std::fs::write(&part, &content[..150_000]).unwrap();
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 250_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::NoPieces));
        assert_eq!(server.requests().len(), 1, "only the first piece probe is sent before confirmation");
        assert_eq!(
            std::fs::read(&part).unwrap(),
            &content[..150_000],
            "existing bytes past piece boundary are neither truncated nor preallocated"
        );
        assert!(!log_path(&part).exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn first_start_content_range_mismatch_does_not_preallocate_or_create_log() {
        let content = body(260_000);
        let server = TestServer::start(content, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("fresh.mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = fetch(
            &Client::new(),
            &source(&server),
            &part,
            Layout { total: 300_000, piece: 100_000, at_once: 3 },
            &stop,
            &mut |_| {},
        )
        .await;

        assert_eq!(result, Ok(PieceOutcome::NoPieces));
        assert_eq!(server.requests().len(), 1, "only the first piece probe is sent");
        assert!(!part.exists());
        assert!(!log_path(&part).exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_and_resume_with_shortened_part_prunes_stale_piece_log_before_resizing() {
        let content = body(300_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(20), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("shortened.mp4.part");
        let log = log_path(&part);
        // Only piece 0's bytes are on disk, while the log stales piece 2 beyond .part's length.
        std::fs::write(&part, &content[..100_000]).unwrap();
        std::fs::write(&log, "0\n2\n").unwrap();

        let (stop_tx, stop) = watch::channel(false);
        let layout = Layout { total: 300_000, piece: 100_000, at_once: 3 };
        let stopped = fetch(&Client::new(), &source(&server), &part, layout, &stop, &mut |_| {
            // Stop immediately after set_len(total) on the initial progress callback, before any piece finishes.
            let _ = stop_tx.send(true);
        })
        .await;

        assert_eq!(stopped, Ok(PieceOutcome::Finished(Outcome::Stopped)));
        assert_eq!(std::fs::metadata(&part).unwrap().len(), 300_000);
        assert_eq!(
            logged_pieces(&std::fs::read_to_string(&log).unwrap()),
            BTreeSet::from([0]),
            "stale piece 2 must be pruned from <part>.pieces before set_len(total)"
        );

        // Resume on a fresh server: both missing pieces (1 and 2) must be fetched, leaving no zero-filled gap.
        let healthy = TestServer::start(content.clone(), Behaviour::default());
        let (_tx2, stop2) = watch::channel(false);
        let resumed = fetch(&Client::new(), &source(&healthy), &part, layout, &stop2, &mut |_| {}).await;

        assert_eq!(resumed, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!log.exists(), "<part>.pieces must be removed on completion");
        let mut asked: Vec<String> = healthy
            .requests()
            .iter()
            .filter_map(|r| r.lines().find(|l| l.starts_with("range:")).map(String::from))
            .collect();
        asked.sort();
        assert_eq!(asked, ["range: bytes=100000-199999", "range: bytes=200000-299999"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pause_and_resume_with_missing_part_prunes_all_stale_piece_log_entries() {
        let content = body(300_000);
        let server = TestServer::start(
            content.clone(),
            Behaviour { chunk_delay: Duration::from_millis(20), ..Behaviour::default() },
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("missing.mp4.part");
        let log = log_path(&part);
        // .part is missing while <part>.pieces still claims pieces 0, 1, and 2 are complete.
        std::fs::write(&log, "0\n1\n2\n").unwrap();

        let (stop_tx, stop) = watch::channel(false);
        let layout = Layout { total: 300_000, piece: 100_000, at_once: 3 };
        let stopped = fetch(&Client::new(), &source(&server), &part, layout, &stop, &mut |_| {
            let _ = stop_tx.send(true);
        })
        .await;

        assert_eq!(stopped, Ok(PieceOutcome::Finished(Outcome::Stopped)));
        assert_eq!(std::fs::metadata(&part).unwrap().len(), 300_000);
        assert!(
            logged_pieces(&std::fs::read_to_string(&log).unwrap()).is_empty(),
            "all stale entries must be cleared from <part>.pieces when .part was missing"
        );

        // Resume must re-download every piece and remove <part>.pieces on completion.
        let healthy = TestServer::start(content.clone(), Behaviour::default());
        let (_tx2, stop2) = watch::channel(false);
        let resumed = fetch(&Client::new(), &source(&healthy), &part, layout, &stop2, &mut |_| {}).await;

        assert_eq!(resumed, Ok(PieceOutcome::Finished(Outcome::Done)));
        assert_eq!(std::fs::read(&part).unwrap(), content);
        assert!(!log.exists(), "<part>.pieces must be removed on completion");
        let mut asked: Vec<String> = healthy
            .requests()
            .iter()
            .filter_map(|r| r.lines().find(|l| l.starts_with("range:")).map(String::from))
            .collect();
        asked.sort();
        assert_eq!(asked, ["range: bytes=0-99999", "range: bytes=100000-199999", "range: bytes=200000-299999"]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn whole_pieces_reports_pruned_only_when_stale_indices_are_removed() {
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("check.mp4.part");
        let log = log_path(&part);
        let layout = Layout { total: 300_000, piece: 100_000, at_once: 3 };

        std::fs::write(&part, vec![0u8; 300_000]).unwrap();
        std::fs::write(&log, "0\n2\n").unwrap();
        assert_eq!(whole_pieces(&part, &log, layout).await, Ok((BTreeSet::from([0, 2]), false)));

        // Out-of-range piece index (>= count) is pruned even when .part is full length.
        std::fs::write(&log, "0\n2\n9\n").unwrap();
        assert_eq!(whole_pieces(&part, &log, layout).await, Ok((BTreeSet::from([0, 2]), true)));

        // Truncated .part causes piece 2 to be pruned while piece 0 remains valid.
        std::fs::write(&part, vec![0u8; 100_000]).unwrap();
        std::fs::write(&log, "0\n2\n").unwrap();
        assert_eq!(whole_pieces(&part, &log, layout).await, Ok((BTreeSet::from([0]), true)));
    }
}

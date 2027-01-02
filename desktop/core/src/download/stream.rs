//! Saving a stream, which comes as short pieces rather than as one file: HLS, whose playlist lists them, or DASH,
//! whose pieces yt-dlp listed from its manifest. As on the phone, where Media3 fetches a stream's pieces: an HLS
//! playlist is read (and when it lists the stream at several qualities, the best one's), the pieces are fetched
//! in order, three at a time, with the site's headers,
//! pieces encrypted with AES-128 are decrypted with their key, and each is written after the one before into
//! the `.part` file: MPEG-TS, or fragmented MP4 after its initialization section. ffmpeg then copies that into
//! an MP4 (`join.rs`). `<part>.segments` notes how many pieces are written, so a resume asks only for the rest.
//! A stream protected with DRM (SAMPLE-AES, or a key system other than plain AES-128) is refused.

use std::collections::{BTreeMap, HashMap};
use std::io::SeekFrom;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use aes::cipher::{block_padding::Pkcs7, BlockModeDecrypt, KeyIvInit};
use futures_util::stream::{self, StreamExt};
use reqwest::header::RANGE;
use reqwest::Client;
use tokio::fs::OpenOptions;
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tokio::sync::{watch, Mutex};
use url::Url;

use super::error::DownloadError;
use super::http::{same_http_origin, until_stopped, without_credentials, Outcome, Progress, Source};

/// Pieces fetched at once, as for YouTube's files (`pieces`).
pub const AT_ONCE: usize = 3;

/// Tries after a dropped connection, transient server error, or incomplete response, and how long to wait before each.
pub(crate) const RETRY_WAITS: [Duration; 2] = [Duration::from_secs(1), Duration::from_secs(3)];

/// Maximum bytes buffered in memory for an AES-128 key.
const MAX_KEY_BYTES: usize = 16;

/// Maximum bytes buffered in memory for an HLS playlist.
pub(crate) const MAX_PLAYLIST_BYTES: usize = 4 * 1024 * 1024;

/// Maximum bytes buffered in memory for one stream piece. A piece is a few seconds of video; 4K at 80 Mbit/s in
/// 10-second pieces is 100 MB, so this leaves room for real streams while a server that never stops sending is
/// still cut off.
const MAX_SEGMENT_BYTES: usize = 256 * 1024 * 1024;

/// One thing to fetch and write, in order: a piece of the stream, or the initialization section that comes
/// before pieces of fragmented MP4.
#[derive(Clone, Debug, PartialEq)]
pub(crate) struct Piece {
    pub url: Url,
    /// (first byte, length), for a piece that is part of a larger file.
    pub range: Option<(u64, u64)>,
    pub key: Option<Key>,
}

/// An AES-128 key, fetched from `url`, and the IV this piece was encrypted with.
#[derive(Clone, Debug, PartialEq)]
pub(crate) struct Key {
    pub url: Url,
    pub iv: [u8; 16],
}

/// The key named by the last `EXT-X-KEY`: its address, and the IV it gives, if any.
type KeyInForce = Option<(Url, Option<[u8; 16]>)>;

/// `#EXT-X-PLAYLIST-TYPE` value in an HLS media playlist.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlaylistType {
    Vod,
    Event,
    Other(String),
}

/// One media segment in an HLS media playlist, with its timing, sequence number, and active `#EXT-X-MAP`.
#[derive(Clone, Debug, PartialEq)]
pub(crate) struct MediaSegment {
    pub piece: Piece,
    /// Duration from `#EXTINF` in seconds.
    pub duration_secs: f64,
    /// Media sequence number (`EXT-X-MEDIA-SEQUENCE` + segment index).
    pub sequence: u64,
    /// Timestamp from `#EXT-X-PROGRAM-DATE-TIME`, if present on this segment.
    pub program_date_time: Option<String>,
    /// Whether `#EXT-X-DISCONTINUITY` immediately preceded this segment.
    pub discontinuity: bool,
    /// Active `#EXT-X-MAP` initialization section required before decoding this segment, if any.
    pub map: Option<Piece>,
}

/// A parsed HLS media playlist with liveness and timing metadata.
#[derive(Clone, Debug, PartialEq)]
pub(crate) struct MediaPlaylist {
    pub segments: Vec<MediaSegment>,
    pub endlist: bool,
    pub media_sequence: u64,
    pub target_duration: Option<f64>,
    pub playlist_type: Option<PlaylistType>,
}

impl MediaPlaylist {
    /// Whether this media playlist represents a live broadcast (no `#EXT-X-ENDLIST`, not `VOD`, and has segments).
    pub fn is_live(&self) -> bool {
        !self.endlist && self.playlist_type != Some(PlaylistType::Vod) && !self.segments.is_empty()
    }

    /// Exact total duration in seconds across all `#EXTINF` segments in this playlist.
    pub fn total_duration_secs(&self) -> f64 {
        self.segments.iter().map(|s| s.duration_secs).sum()
    }
}

#[derive(Debug, PartialEq)]
pub(crate) enum ParsedPlaylist {
    Variants(Vec<(u64, Url)>),
    Media(MediaPlaylist),
}

#[derive(Debug, PartialEq)]
pub(crate) enum Playlist {
    /// The stream at several qualities, each its own playlist, with its bandwidth.
    Variants(Vec<(u64, Url)>),
    Pieces(Vec<Piece>),
}

pub fn log_path(part: &Path) -> PathBuf {
    let mut name = part.file_name().unwrap_or_default().to_os_string();
    name.push(".segments");
    part.with_file_name(name)
}

pub fn log_tmp_path(part: &Path) -> PathBuf {
    log_tmp_for(&log_path(part))
}

fn log_tmp_for(log: &Path) -> PathBuf {
    let mut name = log.file_name().unwrap_or_default().to_os_string();
    name.push(".tmp");
    log.with_file_name(name)
}

/// Fetches the stream `source` into `part`, continuing what `part` already holds.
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
    let mut stop_signal = stop.clone();
    let sent = Sent::new(source);
    let pieces = if source.fragments.is_empty() {
        tokio::select! {
            biased;
            _ = until_stopped(&mut stop_signal) => return Ok(Outcome::Stopped),
            pieces = pieces_of(client, source, &sent, stop, retry_waits) => pieces?,
        }
    } else {
        listed(&source.fragments)?
    };
    let log = log_path(part);
    let (mut count, mut written) = resume_point(part, &log, pieces.len()).await;
    let mut file = OpenOptions::new().create(true).write(true).truncate(false).open(part).await.map_err(io)?;
    // Anything after the pieces the log counts is a piece that was being written when the app stopped.
    file.set_len(written).await.map_err(io)?;
    file.seek(SeekFrom::End(0)).await.map_err(io)?;

    // How big the whole stream is: what yt-dlp estimated, until a few pieces have shown their size.
    let estimate = |count: usize, written: u64| {
        let measured = (count >= AT_ONCE.min(pieces.len())).then(|| written * pieces.len() as u64 / count as u64);
        measured.or(source.expected_size).map(|total| total.max(written))
    };
    let arrived = AtomicU64::new(written);
    let keys = Mutex::new(HashMap::new());
    let (headers, keys, arrived_so_far) = (&sent, &keys, &arrived);
    // Owned pieces, and references copied into each future, keep this future `Send` for the runtime.
    let mut queue =
        stream::iter(pieces[count..].to_vec())
            .map(move |piece| async move {
                fetch_piece(client, headers, &piece, keys, arrived_so_far, stop, retry_waits).await
            })
            .buffered(AT_ONCE);
    let mut ticker = tokio::time::interval(Duration::from_millis(200));
    on_progress(Progress { done: written, total: estimate(count, written) });

    loop {
        tokio::select! {
            biased;
            _ = until_stopped(&mut stop_signal) => return Ok(Outcome::Stopped),
            next = queue.next() => match next {
                Some(Ok(bytes)) => {
                    file.write_all(&bytes).await.map_err(io)?;
                    file.sync_data().await.map_err(io)?;
                    count += 1;
                    written += bytes.len() as u64;
                    note(&log, count, written, pieces.len()).await?;
                }
                Some(Err(error)) => return Err(error),
                None => break,
            },
            _ = ticker.tick() => {
                let done = arrived.load(Ordering::Relaxed).max(written);
                on_progress(Progress { done, total: estimate(count, written).map(|t| t.max(done)) });
            }
        }
    }
    file.sync_all().await.map_err(io)?;
    on_progress(Progress { done: written, total: Some(written) });
    let _ = tokio::fs::remove_file(&log).await;
    let _ = tokio::fs::remove_file(log_tmp_for(&log)).await;
    Ok(Outcome::Done)
}

/// A DASH stream's pieces, as yt-dlp listed them: its initialization section, then its pieces of fragmented MP4
/// (or WebM), which follow each other as one file does.
fn listed(fragments: &[String]) -> Result<Vec<Piece>, DownloadError> {
    fragments
        .iter()
        .map(|url| {
            let url = Url::parse(url).map_err(|_| DownloadError::UnreadableStream)?;
            Ok(Piece { url, range: None, key: None })
        })
        .collect()
}

/// The pieces of the HLS stream at `source`: its playlist's, or for a playlist of qualities, the best one's.
async fn pieces_of(
    client: &Client,
    source: &Source,
    sent: &Sent<'_>,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<Vec<Piece>, DownloadError> {
    let mut url = Url::parse(&source.url).map_err(|_| DownloadError::UnreadableStream)?;
    for _ in 0..2 {
        // Pieces named relative to the playlist are found from where it really is, after any redirect.
        let (at, body) =
            fetch_bytes_inner(client, sent.to(&url), &url, None, MAX_PLAYLIST_BYTES, None, Some(stop), retry_waits)
                .await?;
        match parse(&String::from_utf8_lossy(&body), &at)? {
            Playlist::Pieces(pieces) => return Ok(pieces),
            Playlist::Variants(variants) => {
                url = variants.into_iter().max_by_key(|(bandwidth, _)| *bandwidth).map(|(_, url)| url).unwrap_or(url);
            }
        }
    }
    // A playlist of qualities whose best quality is again a playlist of qualities.
    Err(DownloadError::UnreadableStream)
}

/// Reads an HLS playlist (RFC 8216), with addresses in it taken relative to `base`.
pub(crate) fn parse(text: &str, base: &Url) -> Result<Playlist, DownloadError> {
    match parse_detailed(text, base)? {
        ParsedPlaylist::Variants(variants) => Ok(Playlist::Variants(variants)),
        ParsedPlaylist::Media(media) => {
            let mut pieces = Vec::new();
            let mut map_written: Option<Piece> = None;
            for segment in media.segments {
                if let Some(init) = segment.map.filter(|m| map_written.as_ref() != Some(m)) {
                    map_written = Some(init.clone());
                    pieces.push(init);
                }
                pieces.push(segment.piece);
            }
            Ok(Playlist::Pieces(pieces))
        }
    }
}

/// Reads an HLS playlist (RFC 8216) with full liveness, timing, sequence, discontinuity, and init-map metadata.
pub(crate) fn parse_detailed(text: &str, base: &Url) -> Result<ParsedPlaylist, DownloadError> {
    let mut lines = text.trim_start_matches('\u{feff}').lines().map(str::trim).filter(|l| !l.is_empty());
    if !lines.next().is_some_and(|first| first.starts_with("#EXTM3U")) {
        return Err(DownloadError::UnreadableStream);
    }
    let address = |uri: &str| base.join(uri).map_err(|_| DownloadError::UnreadableStream);
    let mut variants = Vec::new();
    let mut segments_out = Vec::new();
    // The bandwidth of the quality the next address is the playlist of.
    let mut variant: Option<u64> = None;
    let mut sequence = 0u64;
    // Pieces of the stream listed so far, not counting initialization sections.
    let mut segments = 0u64;
    let mut key: KeyInForce = None;
    let mut map: Option<Piece> = None;
    let mut range: Option<(u64, Option<u64>)> = None;
    let mut previous_end: Option<(Url, u64)> = None;
    let mut endlist = false;
    let mut target_duration: Option<f64> = None;
    let mut playlist_type: Option<PlaylistType> = None;
    let mut extinf_duration: Option<f64> = None;
    let mut program_date_time: Option<String> = None;
    let mut discontinuity = false;

    for line in lines {
        if let Some(tag) = line.strip_prefix('#') {
            let (name, value) = tag.split_once(':').unwrap_or((tag, ""));
            match name {
                "EXT-X-STREAM-INF" => {
                    variant = Some(attributes(value).get("BANDWIDTH").and_then(|b| b.parse().ok()).unwrap_or(0));
                }
                "EXT-X-MEDIA-SEQUENCE" => sequence = value.trim().parse().unwrap_or(0),
                "EXT-X-TARGETDURATION" => {
                    target_duration = value.trim().parse::<f64>().ok().filter(|d| d.is_finite() && *d >= 0.0);
                }
                "EXT-X-PLAYLIST-TYPE" => {
                    let kind = value.trim().to_ascii_uppercase();
                    playlist_type = match kind.as_str() {
                        "VOD" => Some(PlaylistType::Vod),
                        "EVENT" => Some(PlaylistType::Event),
                        "" => None,
                        _ => Some(PlaylistType::Other(kind)),
                    };
                }
                "EXT-X-ENDLIST" => endlist = true,
                "EXTINF" => {
                    let dur = value
                        .split(',')
                        .next()
                        .and_then(|d| d.trim().parse::<f64>().ok())
                        .filter(|d| d.is_finite() && *d >= 0.0)
                        .unwrap_or(0.0);
                    extinf_duration = Some(dur);
                }
                "EXT-X-PROGRAM-DATE-TIME" => {
                    let pdt = value.trim();
                    if !pdt.is_empty() {
                        program_date_time = Some(pdt.to_string());
                    }
                }
                "EXT-X-DISCONTINUITY" => discontinuity = true,
                "EXT-X-KEY" => key = key_of(&attributes(value), &address)?,
                "EXT-X-MAP" => {
                    let a = attributes(value);
                    let uri = a.get("URI").ok_or(DownloadError::UnreadableStream)?;
                    let range = match a.get("BYTERANGE") {
                        Some(r) => byte_range(r).map(|(length, offset)| Some((offset.unwrap_or(0), length)))?,
                        None => None,
                    };
                    // Decrypted with the key in force where it is declared, as yt-dlp does.
                    map = Some(Piece { url: address(uri)?, range, key: key_at(&key, sequence + segments) });
                }
                "EXT-X-BYTERANGE" => range = Some(byte_range(value)?),
                _ => {}
            }
            continue;
        }
        let url = address(line)?;
        if let Some(bandwidth) = variant.take() {
            variants.push((bandwidth, url));
            continue;
        }
        let range = range.take().map(|(length, offset)| {
            let start =
                offset.or_else(|| previous_end.as_ref().filter(|(at, _)| *at == url).map(|(_, end)| *end)).unwrap_or(0);
            (start, length)
        });
        if let Some((start, length)) = range {
            previous_end = Some((url.clone(), start + length));
        }
        let seq = sequence + segments;
        let piece_key = key_at(&key, seq);
        segments_out.push(MediaSegment {
            piece: Piece { url, range, key: piece_key },
            duration_secs: extinf_duration.take().unwrap_or(0.0),
            sequence: seq,
            program_date_time: program_date_time.take(),
            discontinuity: std::mem::take(&mut discontinuity),
            map: map.clone(),
        });
        segments += 1;
    }
    match (variants.is_empty(), segments_out.is_empty()) {
        (false, _) => Ok(ParsedPlaylist::Variants(variants)),
        (true, false) => Ok(ParsedPlaylist::Media(MediaPlaylist {
            segments: segments_out,
            endlist,
            media_sequence: sequence,
            target_duration,
            playlist_type,
        })),
        (true, true) => Err(DownloadError::UnreadableStream),
    }
}

/// The key in force for the piece numbered `n` in the stream: the IV given with the key, or else `n`.
fn key_at(key: &KeyInForce, n: u64) -> Option<Key> {
    key.as_ref().map(|(url, iv)| Key { url: url.clone(), iv: iv.unwrap_or((n as u128).to_be_bytes()) })
}

/// `METHOD=AES-128,URI="...",IV=0x...`: the key's address and IV, `None` for `METHOD=NONE`.
fn key_of(
    a: &BTreeMap<String, String>,
    address: &impl Fn(&str) -> Result<Url, DownloadError>,
) -> Result<KeyInForce, DownloadError> {
    match a.get("METHOD").map(String::as_str) {
        None | Some("NONE") => Ok(None),
        Some("AES-128") if a.get("KEYFORMAT").is_none_or(|format| format == "identity") => {
            let url = address(a.get("URI").ok_or(DownloadError::UnreadableStream)?)?;
            let iv = match a.get("IV") {
                Some(iv) => {
                    let digits = iv.trim_start_matches("0x").trim_start_matches("0X");
                    let iv = u128::from_str_radix(digits, 16).map_err(|_| DownloadError::UnreadableStream)?;
                    Some(iv.to_be_bytes())
                }
                None => None,
            };
            Ok(Some((url, iv)))
        }
        // SAMPLE-AES, or a key that only a DRM system can open.
        _ => Err(DownloadError::Protected),
    }
}

/// An attribute list, `NAME=value,NAME="quoted, with commas"`.
fn attributes(list: &str) -> BTreeMap<String, String> {
    let mut found = BTreeMap::new();
    let mut rest = list.trim();
    while let Some((name, after)) = rest.split_once('=') {
        let (value, next) = match after.strip_prefix('"') {
            Some(quoted) => quoted.split_once('"').unwrap_or((quoted, "")),
            None => after.split_once(',').unwrap_or((after, "")),
        };
        found.insert(name.trim().to_ascii_uppercase(), value.trim().to_string());
        rest = next.trim_start_matches(',').trim_start();
    }
    found
}

/// "1000@200" → (1000, Some(200)): a length, and where it starts when given.
fn byte_range(value: &str) -> Result<(u64, Option<u64>), DownloadError> {
    let (length, offset) = value.split_once('@').map_or((value, None), |(l, o)| (l, Some(o)));
    let length = length.trim().parse().map_err(|_| DownloadError::UnreadableStream)?;
    let offset = offset.map(|o| o.trim().parse().map_err(|_| DownloadError::UnreadableStream)).transpose()?;
    Ok((length, offset))
}

/// Where to carry on from: the pieces the log counts and their bytes, when the log is of this stream's pieces
/// and the `.part` file still holds them; otherwise the start.
async fn resume_point(part: &Path, log: &Path, pieces: usize) -> (usize, u64) {
    let length = tokio::fs::metadata(part).await.map_or(0, |m| m.len());
    let noted = tokio::fs::read_to_string(log).await.ok().and_then(|text| {
        let mut numbers = text.split_whitespace().map(|n| n.parse::<u64>().ok());
        Some((numbers.next()??, numbers.next()??, numbers.next()??))
    });
    match noted {
        Some((count, bytes, of)) if of == pieces as u64 && count <= of && bytes <= length => (count as usize, bytes),
        _ => (0, 0),
    }
}

/// Notes that `count` of `of` pieces, `bytes` in all, are written.
async fn note(log: &Path, count: usize, bytes: u64, of: usize) -> Result<(), DownloadError> {
    let tmp = log_tmp_for(log);
    let result: std::io::Result<()> = async {
        let mut file = OpenOptions::new().create(true).write(true).truncate(true).open(&tmp).await?;
        file.write_all(format!("{count} {bytes} {of}\n").as_bytes()).await?;
        file.sync_all().await?;
        drop(file);
        tokio::fs::rename(&tmp, log).await?;
        Ok(())
    }
    .await;
    if let Err(error) = result {
        let _ = tokio::fs::remove_file(&tmp).await;
        return Err(io(error));
    }
    Ok(())
}

/// The headers a stream's requests carry. Credentials (`Cookie`, `Authorization`, `Proxy-Authorization`, e.g. from
/// a page's sign-in in `Source::session`) go only to the HTTP(S) origin of the stream's own address; pieces,
/// playlists and keys from another origin get the rest, as a browser's would not get them.
pub(crate) struct Sent<'a> {
    source: Option<Url>,
    all: &'a BTreeMap<String, String>,
    elsewhere: BTreeMap<String, String>,
}

impl<'a> Sent<'a> {
    pub(crate) fn new(source: &'a Source) -> Sent<'a> {
        Sent {
            source: Url::parse(&source.url).ok(),
            all: &source.headers,
            elsewhere: without_credentials(&source.headers),
        }
    }

    /// The headers for a request to `url`.
    pub(crate) fn to(&self, url: &Url) -> &BTreeMap<String, String> {
        if self.source.as_ref().is_some_and(|origin| same_http_origin(url, origin)) {
            self.all
        } else {
            &self.elsewhere
        }
    }
}

/// Fetches `piece` and decrypts it when it is encrypted.
pub(crate) async fn fetch_piece(
    client: &Client,
    headers: &Sent<'_>,
    piece: &Piece,
    keys: &Mutex<HashMap<Url, [u8; 16]>>,
    arrived: &AtomicU64,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<Vec<u8>, DownloadError> {
    let (_, mut bytes) = fetch_bytes_inner(
        client,
        headers.to(&piece.url),
        &piece.url,
        piece.range,
        MAX_SEGMENT_BYTES,
        Some(arrived),
        Some(stop),
        retry_waits,
    )
    .await?;
    if let Some(key) = &piece.key {
        let secret = key_bytes(client, headers, &key.url, keys, stop, retry_waits).await?;
        let length = cbc::Decryptor::<aes::Aes128>::new(&secret.into(), &key.iv.into())
            .decrypt_padded::<Pkcs7>(&mut bytes)
            .map_err(|_| DownloadError::UnreadableStream)?
            .len();
        bytes.truncate(length);
    }
    Ok(bytes)
}

/// The key at `url`, fetched once for all the pieces it opens.
async fn key_bytes(
    client: &Client,
    headers: &Sent<'_>,
    url: &Url,
    keys: &Mutex<HashMap<Url, [u8; 16]>>,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<[u8; 16], DownloadError> {
    let mut keys = keys.lock().await;
    if let Some(key) = keys.get(url) {
        return Ok(*key);
    }
    let (_, body) =
        fetch_bytes_inner(client, headers.to(url), url, None, MAX_KEY_BYTES, None, Some(stop), retry_waits).await?;
    let key: [u8; 16] = body.try_into().map_err(|_| DownloadError::UnreadableStream)?;
    keys.insert(url.clone(), key);
    Ok(key)
}

/// Fetches `url` (bytes `range` of it, when given) up to `max_bytes`, trying a dropped connection, transient server
/// error, or incomplete response twice more; returns where it really came from and what it holds. What arrives is
/// counted in `arrived` as it comes.
#[cfg(test)]
async fn fetch_bytes(
    client: &Client,
    headers: &BTreeMap<String, String>,
    url: &Url,
    range: Option<(u64, u64)>,
    max_bytes: usize,
    arrived: Option<&AtomicU64>,
) -> Result<(Url, Vec<u8>), DownloadError> {
    fetch_bytes_inner(client, headers, url, range, max_bytes, arrived, None, &RETRY_WAITS).await
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn fetch_bytes_inner(
    client: &Client,
    headers: &BTreeMap<String, String>,
    url: &Url,
    range: Option<(u64, u64)>,
    max_bytes: usize,
    arrived: Option<&AtomicU64>,
    stop: Option<&watch::Receiver<bool>>,
    retry_waits: &[Duration],
) -> Result<(Url, Vec<u8>), DownloadError> {
    let mut waits = retry_waits.iter();
    loop {
        let mut received = 0;
        let result = fetch_bytes_once(client, headers, url, range, max_bytes, arrived, &mut received).await;
        if let (Err(_), Some(arrived)) = (&result, arrived) {
            arrived.fetch_sub(received, Ordering::Relaxed);
        }
        match result {
            Err(error @ (DownloadError::Network | DownloadError::Http(500..=599) | DownloadError::Incomplete)) => {
                if stop.is_some_and(|s| *s.borrow()) {
                    return Err(error);
                }
                match waits.next() {
                    Some(wait) => tokio::time::sleep(*wait).await,
                    None => return Err(error),
                }
            }
            other => return other,
        }
    }
}

async fn fetch_bytes_once(
    client: &Client,
    headers: &BTreeMap<String, String>,
    url: &Url,
    range: Option<(u64, u64)>,
    max_bytes: usize,
    arrived: Option<&AtomicU64>,
    received: &mut u64,
) -> Result<(Url, Vec<u8>), DownloadError> {
    let mut request = client.get(url.as_str());
    for (name, value) in headers {
        request = request.header(name.as_str(), value.as_str());
    }
    if let Some((start, length)) = range {
        if length > max_bytes as u64 {
            return Err(DownloadError::UnreadableStream);
        }
        let end = start.checked_add(length.max(1) - 1).ok_or(DownloadError::UnreadableStream)?;
        request = request.header(RANGE, format!("bytes={start}-{end}"));
    }
    let response = request.send().await.map_err(|e| DownloadError::from_http(&e))?;
    let status = response.status().as_u16();
    if !matches!(status, 200 | 206) {
        return Err(DownloadError::Http(status));
    }
    // A server that ignored the range sends the whole file: only the piece's own bytes are kept, so memory holds
    // no more than the piece however far into the file it is, and reading stops at its end.
    let (wanted, expected_len) = match (status, range) {
        (206, None) => return Err(DownloadError::Incomplete),
        (206, Some((start, length))) => {
            if length == 0 {
                return Err(DownloadError::Incomplete);
            }
            let end = start + length - 1;
            match super::http::byte_range(response.headers()) {
                Some((r_start, r_end, total)) if r_start == start && r_end == end && total.is_none_or(|t| t > end) => {}
                _ => return Err(DownloadError::Incomplete),
            }
            if response.content_length().is_some_and(|len| len != length) {
                return Err(DownloadError::Incomplete);
            }
            (None, Some(length))
        }
        (200, Some((start, length))) => {
            let end = start.checked_add(length).ok_or(DownloadError::UnreadableStream)?;
            (Some((start, end)), None)
        }
        _ => {
            if response.content_length().is_some_and(|len| len > max_bytes as u64) {
                return Err(DownloadError::UnreadableStream);
            }
            (None, None)
        }
    };
    let at = response.url().clone();
    let mut body = Vec::new();
    let mut position = 0u64;
    let mut chunks = response.bytes_stream();
    while let Some(chunk) = chunks.next().await {
        let chunk = chunk.map_err(|_| DownloadError::Network)?;
        let kept = match wanted {
            Some((start, end)) => {
                let from = start.saturating_sub(position).min(chunk.len() as u64) as usize;
                let to = end.saturating_sub(position).min(chunk.len() as u64) as usize;
                position += chunk.len() as u64;
                &chunk[from..to.max(from)]
            }
            None => &chunk[..],
        };
        if expected_len.is_some_and(|expected| (body.len().saturating_add(kept.len()) as u64) > expected) {
            return Err(DownloadError::Incomplete);
        }
        if body.len().saturating_add(kept.len()) > max_bytes {
            return Err(DownloadError::UnreadableStream);
        }
        body.extend_from_slice(kept);
        *received += kept.len() as u64;
        if let Some(arrived) = arrived {
            arrived.fetch_add(kept.len() as u64, Ordering::Relaxed);
        }
        if wanted.is_some_and(|(_, end)| position >= end) {
            break;
        }
    }
    if let Some((start, end)) = wanted {
        if (body.len() as u64) < end - start {
            return Err(DownloadError::Incomplete);
        }
    }
    if let Some(expected) = expected_len {
        if body.len() as u64 != expected {
            return Err(DownloadError::Incomplete);
        }
    }
    Ok((at, body))
}

fn io(error: std::io::Error) -> DownloadError {
    DownloadError::from_io(&error)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::download::testserver::{Behaviour, TestServer};
    use aes::cipher::BlockModeEncrypt;

    fn base() -> Url {
        Url::parse("https://cdn.example/video/720/index.m3u8").unwrap()
    }

    fn pieces(text: &str) -> Vec<Piece> {
        match parse(text, &base()).unwrap() {
            Playlist::Pieces(pieces) => pieces,
            other => panic!("not pieces: {other:?}"),
        }
    }

    fn body(len: usize, seed: usize) -> Vec<u8> {
        (0..len).map(|i| ((i + seed) % 251) as u8).collect()
    }

    #[test]
    fn a_playlists_pieces_are_read_in_order_with_their_addresses() {
        let found = pieces(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:7\n\
             #EXTINF:6.0,\nseg-0.ts\n#EXTINF:6.0,\n../shared/seg-1.ts?token=a\n\
             #EXTINF:4.0,\nhttps://other.example/seg-2.ts\n#EXT-X-ENDLIST\n",
        );
        let urls: Vec<&str> = found.iter().map(|p| p.url.as_str()).collect();
        assert_eq!(
            urls,
            [
                "https://cdn.example/video/720/seg-0.ts",
                "https://cdn.example/video/shared/seg-1.ts?token=a",
                "https://other.example/seg-2.ts"
            ]
        );
        assert!(found.iter().all(|p| p.range.is_none() && p.key.is_none()));
    }

    #[test]
    fn an_encrypted_pieces_iv_is_its_own_or_its_number_in_the_stream() {
        let found = pieces(
            "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:6,\na.ts\n\
             #EXT-X-KEY:METHOD=AES-128,URI=\"https://keys.example/k2\",IV=0x000102030405060708090A0B0C0D0E0F\n\
             #EXTINF:6,\nb.ts\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:6,\nc.ts\n",
        );
        let first = found[0].key.as_ref().unwrap();
        assert_eq!(first.url.as_str(), "https://cdn.example/video/720/key.bin");
        assert_eq!(first.iv, 5u128.to_be_bytes(), "the first piece is number 5");
        let second = found[1].key.as_ref().unwrap();
        assert_eq!(second.url.as_str(), "https://keys.example/k2");
        assert_eq!(second.iv, core::array::from_fn(|i| i as u8));
        assert_eq!(found[2].key, None);
    }

    #[test]
    fn pieces_that_are_ranges_of_one_file_follow_each_other() {
        let found = pieces(
            "#EXTM3U\n#EXT-X-MAP:URI=\"main.mp4\",BYTERANGE=\"720@0\"\n#EXTINF:4,\n#EXT-X-BYTERANGE:1000@720\n\
             main.mp4\n#EXTINF:4,\n#EXT-X-BYTERANGE:500\nmain.mp4\n",
        );
        let ranges: Vec<Option<(u64, u64)>> = found.iter().map(|p| p.range).collect();
        assert_eq!(ranges, [Some((0, 720)), Some((720, 1000)), Some((1720, 500))]);
    }

    #[test]
    fn an_initialization_section_comes_once_before_its_pieces_and_again_when_it_changes() {
        let found = pieces(
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n1.m4s\n#EXTINF:4,\n2.m4s\n\
             #EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"init-b.mp4\"\n#EXTINF:4,\n3.m4s\n",
        );
        let names: Vec<&str> = found.iter().map(|p| p.url.path_segments().unwrap().next_back().unwrap()).collect();
        assert_eq!(names, ["init.mp4", "1.m4s", "2.m4s", "init-b.mp4", "3.m4s"]);
    }

    #[test]
    fn an_initialization_section_is_decrypted_only_by_a_key_declared_before_it() {
        let clear =
            pieces("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:4,\n1.m4s\n");
        assert_eq!((clear[0].key.is_none(), clear[1].key.is_some()), (true, true));
        let encrypted = pieces(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0x1\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n1.m4s\n",
        );
        assert_eq!(encrypted[0].key.as_ref().unwrap().iv, 1u128.to_be_bytes());
    }

    #[test]
    fn a_playlist_of_qualities_lists_each_with_its_bandwidth() {
        let found = parse(
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.4d401e,mp4a.40.2\"\n\
             360/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720\n720/index.m3u8\n",
            &Url::parse("https://cdn.example/video/master.m3u8").unwrap(),
        )
        .unwrap();
        let Playlist::Variants(variants) = found else { panic!("not qualities") };
        assert_eq!(variants[1].0, 2_400_000);
        assert_eq!(variants[1].1.as_str(), "https://cdn.example/video/720/index.m3u8");
    }

    #[test]
    fn a_stream_with_drm_is_refused_and_a_page_that_is_not_a_playlist_unreadable() {
        for key in [
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\"",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"data:text/plain;base64,AAAA\",KEYFORMAT=\"urn:uuid:edef8ba9\"",
            "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"k\"",
        ] {
            let text = format!("#EXTM3U\n{key}\n#EXTINF:6,\na.ts\n");
            assert_eq!(parse(&text, &base()), Err(DownloadError::Protected), "{key}");
        }
        assert_eq!(parse("<html>Not found</html>", &base()), Err(DownloadError::UnreadableStream));
        assert_eq!(parse("#EXTM3U\n#EXT-X-ENDLIST\n", &base()), Err(DownloadError::UnreadableStream));
    }

    #[test]
    fn attribute_lists_keep_quoted_commas() {
        let a = attributes("BANDWIDTH=800000,CODECS=\"avc1.4d401e,mp4a.40.2\",RESOLUTION=640x360");
        assert_eq!(a["CODECS"], "avc1.4d401e,mp4a.40.2");
        assert_eq!(a["RESOLUTION"], "640x360");
        assert_eq!(a["BANDWIDTH"], "800000");
    }

    /// A playlist of `parts` served with them, as "/index.m3u8" and "/seg-N.ts".
    fn stream(parts: &[Vec<u8>], behaviour: Behaviour) -> TestServer {
        let mut playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n".to_string();
        let mut files = Vec::new();
        for (i, part) in parts.iter().enumerate() {
            playlist.push_str(&format!("#EXTINF:2.0,\nseg-{i}.ts\n"));
            files.push((format!("/seg-{i}.ts"), part.clone()));
        }
        playlist.push_str("#EXT-X-ENDLIST\n");
        files.push(("/index.m3u8".into(), playlist.into_bytes()));
        TestServer::with_files(files, behaviour)
    }

    fn source(server: &TestServer, path: &str) -> Source {
        Source {
            url: server.url(path),
            headers: [("Referer".to_string(), "https://site.example/".to_string())].into(),
            stream: true,
            ..Source::default()
        }
    }

    async fn run(source: &Source, part: &Path) -> (Result<Outcome, DownloadError>, Vec<Progress>) {
        let (_tx, stop) = watch::channel(false);
        let mut seen = Vec::new();
        let result = fetch(&Client::new(), source, part, &stop, &mut |p| seen.push(p)).await;
        (result, seen)
    }

    #[tokio::test]
    async fn a_streams_pieces_are_written_one_after_another_with_the_sites_headers() {
        let parts: Vec<Vec<u8>> = (0..7).map(|i| body(40_000 + i * 1000, i)).collect();
        let server = stream(&parts, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("Clip.mp4.stream.part");

        let (result, seen) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
        let total = parts.concat().len() as u64;
        assert_eq!(seen.last(), Some(&Progress { done: total, total: Some(total) }));
        let requests = server.requests();
        assert_eq!(requests.len(), 8, "the playlist and each piece once");
        assert!(requests.iter().all(|r| r.contains("referer: https://site.example/")), "{requests:?}");
        assert!(!log_path(&part).exists());
    }

    #[tokio::test]
    async fn a_pages_sign_in_goes_only_to_the_streams_own_server() {
        let elsewhere = TestServer::with_files(vec![("/seg-1.ts".into(), body(20_000, 1))], Behaviour::default());
        let playlist = format!(
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg-0.ts\n#EXTINF:2.0,\n{}\n#EXT-X-ENDLIST\n",
            elsewhere.url("/seg-1.ts")
        );
        let own = TestServer::with_files(
            vec![("/index.m3u8".into(), playlist.into_bytes()), ("/seg-0.ts".into(), body(20_000, 0))],
            Behaviour::default(),
        );
        let mut signed_in = source(&own, "/index.m3u8");
        signed_in.headers.insert("Cookie".into(), "sid=abc".into());
        let dir = tempfile::tempdir().unwrap();

        let (result, _) = run(&signed_in, &dir.path().join("a.part")).await;

        assert_eq!(result, Ok(Outcome::Done));
        let (own, elsewhere) = (own.requests(), elsewhere.requests());
        assert_eq!(own.len(), 2);
        assert!(own.iter().all(|r| r.contains("\ncookie: sid=abc")), "{own:?}");
        assert_eq!(elsewhere.len(), 1);
        assert!(!elsewhere[0].contains("cookie"), "{elsewhere:?}");
        assert!(elsewhere[0].contains("referer: https://site.example/"), "other headers still go");
    }

    #[tokio::test]
    async fn a_dash_streams_listed_pieces_are_fetched_without_its_manifest() {
        let parts: Vec<Vec<u8>> = (0..4).map(|i| body(30_000, i)).collect();
        let server = stream(&parts, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        let dash = Source {
            url: server.url("/manifest.mpd"),
            fragments: (0..4).map(|i| server.url(&format!("/seg-{i}.ts"))).collect(),
            ..source(&server, "/manifest.mpd")
        };

        let (result, _) = run(&dash, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
        let requests = server.requests();
        assert_eq!(requests.len(), 4, "the pieces only: {requests:?}");
        assert!(requests.iter().all(|r| r.contains("referer: https://site.example/")));
    }

    #[tokio::test]
    async fn a_playlist_of_qualities_gets_its_best_saved() {
        let parts = [body(5_000, 1), body(5_000, 2)];
        let mut files: Vec<(String, Vec<u8>)> = vec![
            (
                "/master.m3u8".into(),
                b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=300000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nhigh.m3u8\n"
                    .to_vec(),
            ),
            ("/low.m3u8".into(), b"#EXTM3U\n#EXTINF:2,\nlow.ts\n".to_vec()),
            ("/high.m3u8".into(), b"#EXTM3U\n#EXTINF:2,\nh0.ts\n#EXTINF:2,\nh1.ts\n".to_vec()),
            ("/low.ts".into(), body(10, 9)),
        ];
        files.push(("/h0.ts".into(), parts[0].clone()));
        files.push(("/h1.ts".into(), parts[1].clone()));
        let server = TestServer::with_files(files, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");

        let (result, _) = run(&source(&server, "/master.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
    }

    fn encrypt(plain: &[u8], key: [u8; 16], iv: [u8; 16]) -> Vec<u8> {
        let mut buffer = plain.to_vec();
        buffer.resize(plain.len() + 16, 0);
        let length = cbc::Encryptor::<aes::Aes128>::new(&key.into(), &iv.into())
            .encrypt_padded::<Pkcs7>(&mut buffer, plain.len())
            .unwrap()
            .len();
        buffer.truncate(length);
        buffer
    }

    #[tokio::test]
    async fn pieces_encrypted_with_aes_128_are_decrypted_with_a_key_fetched_once() {
        let key = *b"0123456789abcdef";
        let plain: Vec<Vec<u8>> = (0..4).map(|i| body(9_000 + i * 7, i)).collect();
        let mut playlist = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:20\n#EXT-X-KEY:METHOD=AES-128,URI=\"/key\"\n".to_string();
        let mut files = vec![("/key".to_string(), key.to_vec())];
        for (i, piece) in plain.iter().enumerate() {
            playlist.push_str(&format!("#EXTINF:2,\nseg-{i}.ts\n"));
            files.push((format!("/seg-{i}.ts"), encrypt(piece, key, (20 + i as u128).to_be_bytes())));
        }
        files.push(("/index.m3u8".into(), playlist.into_bytes()));
        let server = TestServer::with_files(files, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");

        let (result, _) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), plain.concat());
        assert_eq!(server.requests().iter().filter(|r| r.starts_with("get /key ")).count(), 1);
    }

    #[tokio::test]
    async fn a_resume_asks_only_for_the_pieces_the_log_does_not_count() {
        let parts: Vec<Vec<u8>> = (0..5).map(|i| body(20_000, i)).collect();
        let server = stream(&parts, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        // Two pieces written and noted, and half of a third that was being written when the app closed.
        let mut kept = parts[..2].concat();
        kept.extend_from_slice(&parts[2][..7_000]);
        std::fs::write(&part, kept).unwrap();
        std::fs::write(log_path(&part), "2 40000 5\n").unwrap();

        let (result, seen) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
        let asked: Vec<String> = server.requests().iter().map(|r| r.lines().next().unwrap().to_string()).collect();
        assert!(!asked.iter().any(|r| r.contains("/seg-0.ts") || r.contains("/seg-1.ts")), "{asked:?}");
        assert_eq!(seen[0].done, 40_000);
    }

    #[tokio::test]
    async fn a_log_of_another_stream_starts_it_again() {
        let parts: Vec<Vec<u8>> = (0..3).map(|i| body(1_000, i)).collect();
        let server = stream(&parts, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        std::fs::write(&part, body(5_000, 99)).unwrap();
        std::fs::write(log_path(&part), "2 2000 9\n").unwrap();

        let (result, _) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
    }

    #[tokio::test]
    async fn a_refused_piece_fails_the_download_for_retry_to_look_up_again() {
        let parts: Vec<Vec<u8>> = (0..4).map(|i| body(1_000, i)).collect();
        let server = stream(&parts, Behaviour { refuse_path: Some("/seg-2.ts".into()), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");

        let (result, _) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Err(DownloadError::Http(403)));
        // The pieces before it stay, noted, for Retry to continue from.
        assert_eq!(std::fs::read(&part).unwrap(), parts[..2].concat());
        assert_eq!(std::fs::read_to_string(log_path(&part)).unwrap(), "2 2000 4\n");
    }

    #[tokio::test]
    async fn a_dropped_connection_is_tried_again() {
        let parts: Vec<Vec<u8>> = (0..2).map(|i| body(60_000, i)).collect();
        let server = stream(&parts, Behaviour { cut_first_after: Some(20_000), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");

        let (result, seen) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
        assert!(server.requests().len() > 3, "the cut pieces were asked for again");
        assert!(seen.iter().all(|p| p.done <= 120_000), "a cut try's bytes are not counted twice: {seen:?}");
    }

    #[tokio::test]
    async fn stopping_keeps_the_whole_pieces_and_their_log() {
        let parts: Vec<Vec<u8>> = (0..20).map(|i| body(100_000, i)).collect();
        let server = stream(&parts, Behaviour { chunk_delay: Duration::from_millis(10), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        let (stop_tx, stop) = watch::channel(false);

        let result = fetch(&Client::new(), &source(&server, "/index.m3u8"), &part, &stop, &mut |p| {
            if p.done > 300_000 {
                let _ = stop_tx.send(true);
            }
        })
        .await;

        assert_eq!(result, Ok(Outcome::Stopped));
        let (count, bytes) = resume_point(&part, &log_path(&part), parts.len()).await;
        assert!(count > 0 && count < parts.len(), "{count} pieces");
        assert_eq!(std::fs::read(&part).unwrap()[..bytes as usize], parts[..count].concat());
    }

    struct ChunkedServer {
        addr: std::net::SocketAddr,
        sent_bytes: std::sync::Arc<std::sync::atomic::AtomicUsize>,
        stream_requests: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    }

    impl ChunkedServer {
        /// Serves `files` with `Content-Length`, and streams `total_bytes` of zero bytes via
        /// `Transfer-Encoding: chunked` at `stream_path`. After `throttle_after` bytes are written,
        /// pauses briefly between chunks so a dropped client socket is observed before the full
        /// stream can fit into the loopback kernel buffer.
        fn start(
            files: Vec<(String, Vec<u8>)>,
            stream_path: &'static str,
            total_bytes: usize,
            chunk_size: usize,
            throttle_after: usize,
        ) -> Self {
            use std::io::{BufRead, BufReader, Write};
            use std::net::TcpListener;
            use std::sync::atomic::AtomicUsize;
            use std::sync::Arc;

            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let addr = listener.local_addr().unwrap();
            let files: Arc<HashMap<String, Vec<u8>>> = Arc::new(files.into_iter().collect());
            let sent_bytes = Arc::new(AtomicUsize::new(0));
            let stream_requests = Arc::new(AtomicUsize::new(0));
            let sent = sent_bytes.clone();
            let reqs = stream_requests.clone();

            std::thread::spawn(move || {
                for stream in listener.incoming() {
                    let Ok(mut conn) = stream else { continue };
                    let (files, sent, reqs) = (files.clone(), sent.clone(), reqs.clone());
                    std::thread::spawn(move || {
                        let mut reader = BufReader::new(conn.try_clone().unwrap());
                        let mut first = String::new();
                        if reader.read_line(&mut first).is_err() {
                            return;
                        }
                        loop {
                            let mut line = String::new();
                            if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                                break;
                            }
                        }
                        let path = first.split_whitespace().nth(1).unwrap_or("/");
                        if path == stream_path {
                            reqs.fetch_add(1, Ordering::SeqCst);
                            let header = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                            if conn.write_all(header.as_bytes()).is_err() {
                                return;
                            }
                            let zeros = vec![0u8; chunk_size];
                            let mut written = 0usize;
                            while written < total_bytes {
                                let n = chunk_size.min(total_bytes - written);
                                let prefix = format!("{n:x}\r\n");
                                if conn.write_all(prefix.as_bytes()).is_err()
                                    || conn.write_all(&zeros[..n]).is_err()
                                    || conn.write_all(b"\r\n").is_err()
                                    || conn.flush().is_err()
                                {
                                    return;
                                }
                                written += n;
                                sent.fetch_add(n, Ordering::SeqCst);
                                if written > throttle_after {
                                    std::thread::sleep(Duration::from_millis(1));
                                }
                            }
                            let _ = conn.write_all(b"0\r\n\r\n");
                            let _ = conn.flush();
                        } else if let Some(body) = files.get(path) {
                            let head = format!(
                                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                                body.len()
                            );
                            let _ = conn.write_all(head.as_bytes());
                            let _ = conn.write_all(body);
                            let _ = conn.flush();
                        } else {
                            let _ = conn
                                .write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                        }
                    });
                }
            });

            ChunkedServer { addr, sent_bytes, stream_requests }
        }
    }

    #[tokio::test]
    async fn an_oversized_chunked_aes_key_aborts_early_as_unreadable() {
        let total = 16 * 1024 * 1024;
        let playlist =
            b"#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/oversized-key\"\n#EXTINF:2.0,\nseg-0.ts\n#EXT-X-ENDLIST\n";
        let server = ChunkedServer::start(
            vec![("/index.m3u8".into(), playlist.to_vec()), ("/seg-0.ts".into(), vec![0u8; 32])],
            "/oversized-key",
            total,
            16 * 1024,
            MAX_KEY_BYTES,
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        let (_tx, stop) = watch::channel(false);
        let source = Source { url: format!("http://{}/index.m3u8", server.addr), stream: true, ..Source::default() };

        let result = crate::download::http::fetch(&Client::new(), &source, &part, &stop, &mut |_| {}).await;

        assert_eq!(result, Err(DownloadError::UnreadableStream));
        assert_eq!(server.stream_requests.load(Ordering::SeqCst), 1, "oversized key must not be retried");
        let sent = server.sent_bytes.load(Ordering::SeqCst);
        assert!(sent < total, "expected early abort before {total} bytes, server sent {sent}");
    }

    #[tokio::test]
    async fn an_oversized_chunked_playlist_aborts_early_as_unreadable() {
        let total = MAX_PLAYLIST_BYTES + 16 * 1024 * 1024;
        let server = ChunkedServer::start(vec![], "/index.m3u8", total, 64 * 1024, MAX_PLAYLIST_BYTES);
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        let source = Source { url: format!("http://{}/index.m3u8", server.addr), stream: true, ..Source::default() };

        let (result, _) = run(&source, &part).await;

        assert_eq!(result, Err(DownloadError::UnreadableStream));
        assert_eq!(server.stream_requests.load(Ordering::SeqCst), 1, "oversized playlist must not be retried");
        let sent = server.sent_bytes.load(Ordering::SeqCst);
        assert!(sent < total, "expected early abort before {total} bytes, server sent {sent}");
    }

    #[tokio::test]
    async fn an_oversized_chunked_segment_aborts_early_as_unreadable() {
        let total = MAX_SEGMENT_BYTES + 16 * 1024 * 1024;
        let playlist = b"#EXTM3U\n#EXTINF:2.0,\nseg-0.ts\n#EXT-X-ENDLIST\n";
        let server = ChunkedServer::start(
            vec![("/index.m3u8".into(), playlist.to_vec())],
            "/seg-0.ts",
            total,
            256 * 1024,
            MAX_SEGMENT_BYTES,
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("a.part");
        let source = Source { url: format!("http://{}/index.m3u8", server.addr), stream: true, ..Source::default() };

        let (result, _) = run(&source, &part).await;

        assert_eq!(result, Err(DownloadError::UnreadableStream));
        assert_eq!(server.stream_requests.load(Ordering::SeqCst), 1, "oversized segment must not be retried");
        let sent = server.sent_bytes.load(Ordering::SeqCst);
        assert!(sent < total, "expected early abort before {total} bytes, server sent {sent}");
    }

    #[tokio::test]
    async fn an_oversized_content_length_is_rejected_before_reading_the_body() {
        use std::io::{BufRead, BufReader, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        std::thread::spawn(move || {
            if let Ok((mut conn, _)) = listener.accept() {
                let mut reader = BufReader::new(conn.try_clone().unwrap());
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                        break;
                    }
                }
                let head = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    MAX_PLAYLIST_BYTES + 1
                );
                let _ = conn.write_all(head.as_bytes());
                let _ = conn.flush();
                // Hold the socket open without sending the body; the client must abort on the header alone.
                std::thread::sleep(Duration::from_secs(5));
            }
        });

        let url = Url::parse(&format!("http://{addr}/index.m3u8")).unwrap();
        let result = fetch_bytes(&Client::new(), &BTreeMap::new(), &url, None, MAX_PLAYLIST_BYTES, None).await;
        assert_eq!(result, Err(DownloadError::UnreadableStream));
    }

    #[tokio::test]
    async fn a_piece_past_the_cap_in_a_file_whose_server_ignores_ranges_is_cut_out_of_it() {
        // The piece starts past the cap: only its own bytes are kept, not the file up to it.
        let max = 1024;
        let file: Vec<u8> = (0..4096u32).map(|i| (i % 251) as u8).collect();
        let server = TestServer::with_files(
            vec![("/main.mp4".into(), file.clone())],
            Behaviour { ignore_range: true, ..Behaviour::default() },
        );
        let url = Url::parse(&server.url("/main.mp4")).unwrap();
        let arrived = AtomicU64::new(0);

        let (_, body) =
            fetch_bytes(&Client::new(), &BTreeMap::new(), &url, Some((3000, 500)), max, Some(&arrived)).await.unwrap();

        assert_eq!(body, file[3000..3500]);
        assert_eq!(arrived.load(Ordering::Relaxed), 500, "progress counts the piece, not the bytes skipped");
    }

    #[tokio::test]
    async fn a_piece_the_whole_file_does_not_reach_is_incomplete() {
        let server = TestServer::with_files(
            vec![("/main.mp4".into(), vec![7u8; 64])],
            Behaviour { ignore_range: true, ..Behaviour::default() },
        );
        let url = Url::parse(&server.url("/main.mp4")).unwrap();

        let result = fetch_bytes(&Client::new(), &BTreeMap::new(), &url, Some((32, 64)), 1024, None).await;

        assert_eq!(result, Err(DownloadError::Incomplete));
    }

    #[tokio::test]
    async fn a_range_longer_than_the_cap_is_refused_before_asking() {
        let server = TestServer::with_files(vec![("/main.mp4".into(), vec![0u8; 64])], Behaviour::default());
        let url = Url::parse(&server.url("/main.mp4")).unwrap();

        let result = fetch_bytes(&Client::new(), &BTreeMap::new(), &url, Some((0, 2048)), 1024, None).await;

        assert_eq!(result, Err(DownloadError::UnreadableStream));
    }

    fn signed_in_source(url: String) -> Source {
        Source {
            url,
            headers: [
                ("Cookie".to_string(), "sid=abc".to_string()),
                ("Authorization".to_string(), "Bearer secret-token".to_string()),
                ("Proxy-Authorization".to_string(), "Basic proxy-creds".to_string()),
                ("Referer".to_string(), "https://site.example/".to_string()),
                ("User-Agent".to_string(), "Chaya-test".to_string()),
            ]
            .into(),
            stream: true,
            ..Source::default()
        }
    }

    fn assert_has_credentials(req: &str) {
        assert!(req.contains("\ncookie: sid=abc"), "expected Cookie header: {req}");
        assert!(req.contains("\nauthorization: bearer secret-token"), "expected Authorization header: {req}");
        assert!(req.contains("\nproxy-authorization: basic proxy-creds"), "expected Proxy-Authorization header: {req}");
        assert!(req.contains("\nreferer: https://site.example/"), "expected Referer header: {req}");
        assert!(req.contains("\nuser-agent: chaya-test"), "expected User-Agent header: {req}");
    }

    fn assert_stripped_credentials(req: &str) {
        assert!(!req.contains("\ncookie:"), "Cookie must not be sent cross-origin: {req}");
        assert!(!req.contains("\nauthorization:"), "Authorization must not be sent cross-origin: {req}");
        assert!(!req.contains("\nproxy-authorization:"), "Proxy-Authorization must not be sent cross-origin: {req}");
        assert!(req.contains("\nreferer: https://site.example/"), "Referer must be kept cross-origin: {req}");
        assert!(req.contains("\nuser-agent: chaya-test"), "User-Agent must be kept cross-origin: {req}");
    }

    #[test]
    fn sent_strips_all_credential_headers_off_origin_and_for_non_http_schemes() {
        let source = Source {
            url: "https://video.example/live/index.m3u8".into(),
            headers: [
                ("cookie".to_string(), "sid=abc".to_string()),
                ("AUTHORIZATION".to_string(), "Bearer tok".to_string()),
                ("Proxy-Authorization".to_string(), "Basic creds".to_string()),
                ("Referer".to_string(), "https://site.example/".to_string()),
                ("User-Agent".to_string(), "Chaya-test".to_string()),
            ]
            .into(),
            stream: true,
            ..Source::default()
        };
        let sent = Sent::new(&source);
        let kept: BTreeMap<String, String> = [
            ("Referer".to_string(), "https://site.example/".to_string()),
            ("User-Agent".to_string(), "Chaya-test".to_string()),
        ]
        .into();

        // Same HTTPS origin (including default port and host casing).
        assert_eq!(sent.to(&Url::parse("https://video.example/seg.ts").unwrap()), &source.headers);
        assert_eq!(sent.to(&Url::parse("https://VIDEO.EXAMPLE:443/seg.ts").unwrap()), &source.headers);

        // Host change, port change, HTTPS->HTTP downgrade.
        assert_eq!(sent.to(&Url::parse("https://cdn.example/seg.ts").unwrap()), &kept);
        assert_eq!(sent.to(&Url::parse("https://video.example:8443/seg.ts").unwrap()), &kept);
        assert_eq!(sent.to(&Url::parse("http://video.example/seg.ts").unwrap()), &kept);

        // HTTP->HTTPS upgrade strips credentials too.
        let http_source = Source { url: "http://video.example/index.m3u8".into(), ..source.clone() };
        let http_sent = Sent::new(&http_source);
        assert_eq!(http_sent.to(&Url::parse("http://video.example:80/seg.ts").unwrap()), &http_source.headers);
        assert_eq!(http_sent.to(&Url::parse("https://video.example/seg.ts").unwrap()), &kept);

        // Non-HTTP(S) schemes strip credentials even when both URLs share the same non-HTTP origin.
        let ftp_source = Source { url: "ftp://video.example/index.m3u8".into(), ..source };
        let ftp_sent = Sent::new(&ftp_source);
        assert_eq!(ftp_sent.to(&Url::parse("ftp://video.example/seg.ts").unwrap()), &kept);
    }

    #[tokio::test]
    async fn cross_origin_hls_variant_playlist_and_segments_strip_all_credential_headers() {
        let seg_cdn = body(8_000, 2);
        let variant = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\ncdn-seg.ts\n#EXT-X-ENDLIST\n";
        let cdn = TestServer::with_files(
            vec![("/high.m3u8".into(), variant.as_bytes().to_vec()), ("/cdn-seg.ts".into(), seg_cdn.clone())],
            Behaviour::default(),
        );
        let own = TestServer::with_files(
            vec![(
                "/master.m3u8".into(),
                format!("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\n{}\n", cdn.url("/high.m3u8")).into_bytes(),
            )],
            Behaviour::default(),
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("variant.part");

        let (result, _) = run(&signed_in_source(own.url("/master.m3u8")), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), seg_cdn);
        let own_reqs = own.requests();
        assert_eq!(own_reqs.len(), 1, "master playlist: {own_reqs:?}");
        assert_has_credentials(&own_reqs[0]);
        let cdn_reqs = cdn.requests();
        assert_eq!(cdn_reqs.len(), 2, "variant playlist and cdn segment: {cdn_reqs:?}");
        for req in &cdn_reqs {
            assert_stripped_credentials(req);
        }
    }

    #[tokio::test]
    async fn cross_origin_hls_init_map_and_aes_key_strip_all_credential_headers() {
        let key = *b"0123456789abcdef";
        let init_plain = body(4_000, 10);
        let seg_plain = body(8_000, 20);
        let seg_enc = encrypt(&seg_plain, key, 1u128.to_be_bytes());

        let key_server = TestServer::with_files(vec![("/key.bin".into(), key.to_vec())], Behaviour::default());
        let map_server = TestServer::with_files(vec![("/init.mp4".into(), init_plain.clone())], Behaviour::default());
        let playlist = format!(
            "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXT-X-MAP:URI=\"{}\"\n\
             #EXT-X-KEY:METHOD=AES-128,URI=\"{}\"\n#EXTINF:2,\nseg-0.m4s\n#EXT-X-ENDLIST\n",
            map_server.url("/init.mp4"),
            key_server.url("/key.bin"),
        );
        let own = TestServer::with_files(
            vec![("/index.m3u8".into(), playlist.into_bytes()), ("/seg-0.m4s".into(), seg_enc)],
            Behaviour::default(),
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("encrypted.part");

        let (result, _) = run(&signed_in_source(own.url("/index.m3u8")), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), [init_plain, seg_plain].concat());
        let own_reqs = own.requests();
        assert_eq!(own_reqs.len(), 2, "playlist and encrypted segment: {own_reqs:?}");
        for req in &own_reqs {
            assert_has_credentials(req);
        }
        let map_reqs = map_server.requests();
        assert_eq!(map_reqs.len(), 1, "EXT-X-MAP init section: {map_reqs:?}");
        assert_stripped_credentials(&map_reqs[0]);
        let key_reqs = key_server.requests();
        assert_eq!(key_reqs.len(), 1, "AES-128 EXT-X-KEY: {key_reqs:?}");
        assert_stripped_credentials(&key_reqs[0]);
    }

    #[tokio::test]
    async fn cross_origin_dash_fragments_strip_all_credential_headers() {
        let frag_own = body(6_000, 3);
        let frag_cdn = body(6_000, 4);
        let own = TestServer::with_files(vec![("/seg-0.m4s".into(), frag_own.clone())], Behaviour::default());
        let cdn = TestServer::with_files(vec![("/seg-1.m4s".into(), frag_cdn.clone())], Behaviour::default());
        let mut dash = signed_in_source(own.url("/manifest.mpd"));
        dash.fragments = vec![own.url("/seg-0.m4s"), cdn.url("/seg-1.m4s")];
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("dash.part");

        let (result, _) = run(&dash, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), [frag_own, frag_cdn].concat());
        let own_reqs = own.requests();
        assert_eq!(own_reqs.len(), 1);
        assert_has_credentials(&own_reqs[0]);
        let cdn_reqs = cdn.requests();
        assert_eq!(cdn_reqs.len(), 1);
        assert_stripped_credentials(&cdn_reqs[0]);
    }

    #[tokio::test]
    async fn resumed_stream_download_strips_credential_headers_cross_origin() {
        let seg0 = body(5_000, 1);
        let seg1 = body(5_000, 2);
        let seg2 = body(5_000, 3);
        let cdn = TestServer::with_files(vec![("/seg-2.ts".into(), seg2.clone())], Behaviour::default());
        let playlist = format!(
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nseg-0.ts\n#EXTINF:2,\nseg-1.ts\n#EXTINF:2,\n{}\n#EXT-X-ENDLIST\n",
            cdn.url("/seg-2.ts")
        );
        let own = TestServer::with_files(
            vec![
                ("/index.m3u8".into(), playlist.into_bytes()),
                ("/seg-0.ts".into(), seg0.clone()),
                ("/seg-1.ts".into(), seg1.clone()),
            ],
            Behaviour::default(),
        );
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("resumed.part");
        // First piece is already on disk and logged; resume must fetch seg-1 (same-origin) and seg-2 (cross-origin).
        std::fs::write(&part, &seg0).unwrap();
        std::fs::write(log_path(&part), format!("1 {} 3\n", seg0.len())).unwrap();

        let (result, _) = run(&signed_in_source(own.url("/index.m3u8")), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), [seg0, seg1, seg2].concat());
        let own_reqs = own.requests();
        assert_eq!(own_reqs.len(), 2, "playlist and seg-1 only: {own_reqs:?}");
        for req in &own_reqs {
            assert_has_credentials(req);
        }
        let cdn_reqs = cdn.requests();
        assert_eq!(cdn_reqs.len(), 1, "resumed cross-origin seg-2: {cdn_reqs:?}");
        assert_stripped_credentials(&cdn_reqs[0]);
    }

    #[tokio::test]
    async fn https_to_http_downgrade_strips_all_credential_headers() {
        let frag = body(4_000, 7);
        let http_server = TestServer::with_files(vec![("/seg-0.m4s".into(), frag.clone())], Behaviour::default());
        let http_url = http_server.url("/seg-0.m4s");
        // Source manifest is on https://, while the fragment downgrades to http:// on the same host and port.
        let https_manifest = http_url.replacen("http://", "https://", 1).replace("/seg-0.m4s", "/manifest.mpd");
        let mut dash = signed_in_source(https_manifest);
        dash.fragments = vec![http_url];
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("downgrade.part");

        let (result, _) = run(&dash, &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), frag);
        let reqs = http_server.requests();
        assert_eq!(reqs.len(), 1);
        assert_stripped_credentials(&reqs[0]);
    }

    #[tokio::test]
    async fn a_partial_segments_tmp_left_by_a_crash_does_not_lose_prior_progress_and_is_cleaned_up() {
        let parts: Vec<Vec<u8>> = (0..5).map(|i| body(20_000, i)).collect();
        let server = stream(&parts, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("crash.part");
        // Two pieces synced and noted, partial third piece in .part, and a half-written .segments.tmp from a crash.
        let mut kept = parts[..2].concat();
        kept.extend_from_slice(&parts[2][..5_000]);
        std::fs::write(&part, kept).unwrap();
        std::fs::write(log_path(&part), "2 40000 5\n").unwrap();
        std::fs::write(log_tmp_path(&part), "3 600").unwrap();

        let (result, seen) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
        let asked: Vec<String> = server.requests().iter().map(|r| r.lines().next().unwrap().to_string()).collect();
        assert!(!asked.iter().any(|r| r.contains("/seg-0.ts") || r.contains("/seg-1.ts")), "{asked:?}");
        assert_eq!(seen[0].done, 40_000);
        assert!(!log_path(&part).exists());
        assert!(!log_tmp_path(&part).exists());
    }

    #[tokio::test]
    async fn note_replaces_the_log_atomically_and_removes_tmp_on_rename_failure() {
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("atomic.part");
        let log = log_path(&part);
        let tmp = log_tmp_path(&part);

        note(&log, 1, 1_000, 4).await.unwrap();
        assert_eq!(std::fs::read_to_string(&log).unwrap(), "1 1000 4\n");
        assert!(!tmp.exists());

        note(&log, 2, 2_500, 4).await.unwrap();
        assert_eq!(std::fs::read_to_string(&log).unwrap(), "2 2500 4\n");
        assert!(!tmp.exists());

        // A directory at the target path forces rename to fail; the temporary file must be removed.
        let blocked_part = dir.path().join("blocked.part");
        let blocked_log = log_path(&blocked_part);
        let blocked_tmp = log_tmp_path(&blocked_part);
        std::fs::create_dir(&blocked_log).unwrap();

        assert!(note(&blocked_log, 1, 1_000, 4).await.is_err());
        assert!(!blocked_tmp.exists(), "temporary segment log must be removed when rename fails");
    }

    #[tokio::test]
    async fn an_unsolicited_206_without_a_range_is_rejected_as_incomplete() {
        let parts: Vec<Vec<u8>> = (0..3).map(|i| body(8_000, i)).collect();
        let server =
            stream(&parts, Behaviour { unsolicited_206_path: Some("/seg-1.ts".into()), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("unsolicited.part");

        let (result, _) = run(&source(&server, "/index.m3u8"), &part).await;

        assert_eq!(result, Err(DownloadError::Incomplete));
        assert_eq!(std::fs::read(&part).unwrap(), parts[0]);
        assert_eq!(std::fs::read_to_string(log_path(&part)).unwrap(), format!("1 {} 3\n", parts[0].len()));
    }

    #[tokio::test]
    async fn a_ranged_206_with_mismatched_or_invalid_content_range_is_rejected_as_incomplete() {
        let file = body(1_000, 5);
        for content_range_override in [
            Some(Some("bytes 101-299/1000".to_string())),
            Some(Some("bytes 100-298/1000".to_string())),
            Some(Some("bytes 100-299/299".to_string())),
            Some(Some("bytes 100-299/200".to_string())),
            Some(None),
        ] {
            let server = TestServer::with_files(
                vec![("/main.mp4".into(), file.clone())],
                Behaviour { content_range_override: content_range_override.clone(), ..Behaviour::default() },
            );
            let url = Url::parse(&server.url("/main.mp4")).unwrap();

            let result = fetch_bytes(&Client::new(), &BTreeMap::new(), &url, Some((100, 200)), 1024, None).await;

            assert_eq!(result, Err(DownloadError::Incomplete), "override: {content_range_override:?}");
        }
    }

    #[tokio::test]
    async fn a_ranged_206_with_unknown_total_is_accepted() {
        let file = body(1_000, 5);
        let server = TestServer::with_files(
            vec![("/main.mp4".into(), file.clone())],
            Behaviour { content_range_override: Some(Some("bytes 100-299/*".to_string())), ..Behaviour::default() },
        );
        let url = Url::parse(&server.url("/main.mp4")).unwrap();

        let (_, bytes) =
            fetch_bytes(&Client::new(), &BTreeMap::new(), &url, Some((100, 200)), 1024, None).await.unwrap();

        assert_eq!(bytes, file[100..300]);
    }

    #[tokio::test]
    async fn a_truncated_or_oversized_ranged_206_is_rejected_as_incomplete() {
        let file = body(1_000, 9);
        for (partial_206_len, chunked_206) in [(150, false), (150, true), (250, false), (250, true)] {
            let server = TestServer::with_files(
                vec![("/main.mp4".into(), file.clone())],
                Behaviour { partial_206_len: Some(partial_206_len), chunked_206, ..Behaviour::default() },
            );
            let url = Url::parse(&server.url("/main.mp4")).unwrap();

            let result = fetch_bytes(&Client::new(), &BTreeMap::new(), &url, Some((100, 200)), 1024, None).await;

            assert_eq!(
                result,
                Err(DownloadError::Incomplete),
                "partial_206_len={partial_206_len}, chunked_206={chunked_206}"
            );
        }
    }

    async fn run_fast(source: &Source, part: &Path) -> (Result<Outcome, DownloadError>, Vec<Progress>) {
        let (_tx, stop) = watch::channel(false);
        let mut seen = Vec::new();
        let result =
            fetch_with_waits(&Client::new(), source, part, &stop, &mut |p| seen.push(p), &[Duration::ZERO; 2]).await;
        (result, seen)
    }

    fn path_hits(server: &TestServer, path: &str) -> usize {
        let prefix = format!("get {} ", path.to_lowercase());
        server.requests().iter().filter(|r| r.starts_with(&prefix)).count()
    }

    #[tokio::test]
    async fn transient_5xx_recovers_for_hls_playlists_keys_init_maps_segments_ranged_pieces_and_dash() {
        // 1. HLS master playlist, media playlist, AES-128 key, EXT-X-MAP init map, and segments.
        {
            let key = *b"0123456789abcdef";
            let init_plain = body(4_000, 1);
            let seg0_plain = body(6_000, 2);
            let seg1_plain = body(6_000, 3);
            let seg0_enc = encrypt(&seg0_plain, key, 1u128.to_be_bytes());
            let seg1_enc = encrypt(&seg1_plain, key, 2u128.to_be_bytes());
            let master = b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nhigh.m3u8\n";
            let media = b"#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXT-X-MAP:URI=\"init.mp4\"\n\
                          #EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:2,\nseg-0.m4s\n#EXTINF:2,\nseg-1.m4s\n#EXT-X-ENDLIST\n";
            let behaviour = Behaviour {
                path_status: HashMap::from([
                    ("/master.m3u8".into(), (502, Some(2))),
                    ("/high.m3u8".into(), (503, Some(2))),
                    ("/key.bin".into(), (500, Some(2))),
                    ("/init.mp4".into(), (504, Some(2))),
                    ("/seg-0.m4s".into(), (503, Some(2))),
                ]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(
                vec![
                    ("/master.m3u8".into(), master.to_vec()),
                    ("/high.m3u8".into(), media.to_vec()),
                    ("/key.bin".into(), key.to_vec()),
                    ("/init.mp4".into(), init_plain.clone()),
                    ("/seg-0.m4s".into(), seg0_enc),
                    ("/seg-1.m4s".into(), seg1_enc),
                ],
                behaviour,
            );
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("hls-5xx.part");

            let (result, _) = run_fast(&source(&server, "/master.m3u8"), &part).await;

            assert_eq!(result, Ok(Outcome::Done));
            assert_eq!(std::fs::read(&part).unwrap(), [init_plain, seg0_plain, seg1_plain].concat());
            assert_eq!(path_hits(&server, "/master.m3u8"), 3);
            assert_eq!(path_hits(&server, "/high.m3u8"), 3);
            assert_eq!(path_hits(&server, "/key.bin"), 3, "key retried once under mutex for all encrypted segments");
            assert_eq!(path_hits(&server, "/init.mp4"), 3);
            assert_eq!(path_hits(&server, "/seg-0.m4s"), 3);
            assert_eq!(path_hits(&server, "/seg-1.m4s"), 1);
        }

        // 2. Ranged HLS pieces (EXT-X-MAP + EXT-X-BYTERANGE).
        {
            let file = body(2_400, 11);
            let media = b"#EXTM3U\n#EXT-X-MAP:URI=\"main.mp4\",BYTERANGE=\"400@0\"\n\
                          #EXTINF:2,\n#EXT-X-BYTERANGE:1000@400\nmain.mp4\n\
                          #EXTINF:2,\n#EXT-X-BYTERANGE:1000@1400\nmain.mp4\n#EXT-X-ENDLIST\n";
            let behaviour = Behaviour {
                range_status: HashMap::from([(0, (502, Some(2))), (1400, (503, Some(2)))]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(
                vec![("/index.m3u8".into(), media.to_vec()), ("/main.mp4".into(), file.clone())],
                behaviour,
            );
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("ranged-5xx.part");

            let (result, _) = run_fast(&source(&server, "/index.m3u8"), &part).await;

            assert_eq!(result, Ok(Outcome::Done));
            assert_eq!(std::fs::read(&part).unwrap(), file);
            assert_eq!(
                path_hits(&server, "/main.mp4"),
                7,
                "two retries on range 0, one try on 400, two retries on 1400"
            );
        }

        // 3. DASH fragments.
        {
            let parts = [body(5_000, 1), body(5_000, 2), body(5_000, 3)];
            let behaviour = Behaviour {
                path_status: HashMap::from([("/frag-1.m4s".into(), (503, Some(2)))]),
                ..Behaviour::default()
            };
            let server = TestServer::with_files(
                vec![
                    ("/frag-0.m4s".into(), parts[0].clone()),
                    ("/frag-1.m4s".into(), parts[1].clone()),
                    ("/frag-2.m4s".into(), parts[2].clone()),
                ],
                behaviour,
            );
            let dash = Source {
                url: server.url("/manifest.mpd"),
                fragments: (0..3).map(|i| server.url(&format!("/frag-{i}.m4s"))).collect(),
                ..source(&server, "/manifest.mpd")
            };
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("dash-5xx.part");

            let (result, _) = run_fast(&dash, &part).await;

            assert_eq!(result, Ok(Outcome::Done));
            assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
            assert_eq!(path_hits(&server, "/frag-1.m4s"), 3);
        }
    }

    #[tokio::test]
    async fn transient_incomplete_recovers_for_hls_playlists_keys_init_maps_segments_ranged_pieces_and_dash() {
        // 1. HLS master playlist, media playlist, AES-128 key, EXT-X-MAP init map, and segment.
        for flaky_path in ["/master.m3u8", "/high.m3u8", "/key.bin", "/init.mp4", "/seg-0.m4s"] {
            let key = *b"0123456789abcdef";
            let init_plain = body(3_000, 1);
            let seg0_plain = body(5_000, 2);
            let seg1_plain = body(5_000, 3);
            let seg0_enc = encrypt(&seg0_plain, key, 1u128.to_be_bytes());
            let seg1_enc = encrypt(&seg1_plain, key, 2u128.to_be_bytes());
            let master = b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nhigh.m3u8\n";
            let media = b"#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXT-X-MAP:URI=\"init.mp4\"\n\
                          #EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:2,\nseg-0.m4s\n#EXTINF:2,\nseg-1.m4s\n#EXT-X-ENDLIST\n";
            let server = TestServer::with_files(
                vec![
                    ("/master.m3u8".into(), master.to_vec()),
                    ("/high.m3u8".into(), media.to_vec()),
                    ("/key.bin".into(), key.to_vec()),
                    ("/init.mp4".into(), init_plain.clone()),
                    ("/seg-0.m4s".into(), seg0_enc),
                    ("/seg-1.m4s".into(), seg1_enc),
                ],
                Behaviour {
                    unsolicited_206_path: Some(flaky_path.into()),
                    unsolicited_206_limit: Some(2),
                    ..Behaviour::default()
                },
            );
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("hls-incomplete.part");

            let (result, _) = run_fast(&source(&server, "/master.m3u8"), &part).await;

            assert_eq!(result, Ok(Outcome::Done), "flaky_path={flaky_path}");
            assert_eq!(std::fs::read(&part).unwrap(), [init_plain, seg0_plain, seg1_plain].concat());
            assert_eq!(path_hits(&server, flaky_path), 3, "flaky_path={flaky_path}");
        }

        // 2. Ranged HLS piece truncated twice with chunked 206, then succeeds on 3rd try.
        {
            let file = body(1_000, 7);
            let media = b"#EXTM3U\n#EXTINF:2,\n#EXT-X-BYTERANGE:400@200\nmain.mp4\n#EXT-X-ENDLIST\n";
            let server = TestServer::with_files(
                vec![("/index.m3u8".into(), media.to_vec()), ("/main.mp4".into(), file.clone())],
                Behaviour {
                    partial_206_len: Some(150),
                    partial_206_limit: Some(2),
                    chunked_206: true,
                    ..Behaviour::default()
                },
            );
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("ranged-incomplete.part");

            let (result, seen) = run_fast(&source(&server, "/index.m3u8"), &part).await;

            assert_eq!(result, Ok(Outcome::Done));
            assert_eq!(std::fs::read(&part).unwrap(), file[200..600]);
            assert_eq!(path_hits(&server, "/main.mp4"), 3);
            assert!(seen.iter().all(|p| p.done <= 400), "retried incomplete bytes must not double-count: {seen:?}");
        }

        // 3. DASH fragment with transient Incomplete.
        {
            let parts = [body(4_000, 4), body(4_000, 5)];
            let server = TestServer::with_files(
                vec![("/frag-0.m4s".into(), parts[0].clone()), ("/frag-1.m4s".into(), parts[1].clone())],
                Behaviour {
                    unsolicited_206_path: Some("/frag-1.m4s".into()),
                    unsolicited_206_limit: Some(2),
                    ..Behaviour::default()
                },
            );
            let dash = Source {
                url: server.url("/manifest.mpd"),
                fragments: (0..2).map(|i| server.url(&format!("/frag-{i}.m4s"))).collect(),
                ..source(&server, "/manifest.mpd")
            };
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("dash-incomplete.part");

            let (result, _) = run_fast(&dash, &part).await;

            assert_eq!(result, Ok(Outcome::Done));
            assert_eq!(std::fs::read(&part).unwrap(), parts.concat());
            assert_eq!(path_hits(&server, "/frag-1.m4s"), 3);
        }
    }

    #[tokio::test]
    async fn retry_exhaustion_preserves_http_5xx_and_incomplete_and_keeps_completed_pieces() {
        let parts: Vec<Vec<u8>> = (0..3).map(|i| body(4_000, i)).collect();

        // Persistent 503 preserves DownloadError::Http(503).
        {
            let server = stream(
                &parts,
                Behaviour { path_status: HashMap::from([("/seg-1.ts".into(), (503, None))]), ..Behaviour::default() },
            );
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("exhaust-503.part");

            let (result, _) = run_fast(&source(&server, "/index.m3u8"), &part).await;

            assert_eq!(result, Err(DownloadError::Http(503)));
            assert_eq!(path_hits(&server, "/seg-1.ts"), 3, "initial attempt + 2 retries");
            assert_eq!(std::fs::read(&part).unwrap(), parts[0]);
            assert_eq!(std::fs::read_to_string(log_path(&part)).unwrap(), format!("1 {} 3\n", parts[0].len()));
        }

        // Persistent Incomplete preserves DownloadError::Incomplete.
        {
            let server =
                stream(&parts, Behaviour { unsolicited_206_path: Some("/seg-1.ts".into()), ..Behaviour::default() });
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("exhaust-incomplete.part");

            let (result, _) = run_fast(&source(&server, "/index.m3u8"), &part).await;

            assert_eq!(result, Err(DownloadError::Incomplete));
            assert_eq!(path_hits(&server, "/seg-1.ts"), 3, "initial attempt + 2 retries");
            assert_eq!(std::fs::read(&part).unwrap(), parts[0]);
            assert_eq!(std::fs::read_to_string(log_path(&part)).unwrap(), format!("1 {} 3\n", parts[0].len()));
        }
    }

    #[tokio::test]
    async fn non_retryable_4xx_and_unreadable_stream_fail_on_first_attempt() {
        let parts: Vec<Vec<u8>> = (0..2).map(|i| body(2_000, i)).collect();
        let dir = tempfile::tempdir().unwrap();

        for status in [401, 403, 404, 410, 429] {
            let server = stream(
                &parts,
                Behaviour {
                    path_status: HashMap::from([("/seg-0.ts".into(), (status, None))]),
                    ..Behaviour::default()
                },
            );
            let part = dir.path().join(format!("err-{status}.part"));

            let (result, _) = run_fast(&source(&server, "/index.m3u8"), &part).await;

            assert_eq!(result, Err(DownloadError::Http(status)), "HTTP {status}");
            assert_eq!(path_hits(&server, "/seg-0.ts"), 1, "HTTP {status} must fail on attempt 1");
        }

        // UnreadableStream: non-playlist response fails on attempt 1.
        let bad_playlist =
            TestServer::with_files(vec![("/index.m3u8".into(), b"<html>error</html>".to_vec())], Behaviour::default());
        let (result, _) = run_fast(&source(&bad_playlist, "/index.m3u8"), &dir.path().join("bad.part")).await;
        assert_eq!(result, Err(DownloadError::UnreadableStream));
        assert_eq!(path_hits(&bad_playlist, "/index.m3u8"), 1);

        // UnreadableStream: wrong-sized AES-128 key fails on attempt 1.
        let bad_key = TestServer::with_files(
            vec![
                (
                    "/index.m3u8".into(),
                    b"#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/key\"\n#EXTINF:2,\nseg-0.ts\n#EXT-X-ENDLIST\n".to_vec(),
                ),
                ("/key".into(), vec![0u8; 8]),
                ("/seg-0.ts".into(), vec![0u8; 32]),
            ],
            Behaviour::default(),
        );
        let (result, _) = run_fast(&source(&bad_key, "/index.m3u8"), &dir.path().join("bad-key.part")).await;
        assert_eq!(result, Err(DownloadError::UnreadableStream));
        assert_eq!(path_hits(&bad_key, "/key"), 1);
    }

    #[tokio::test]
    async fn arrived_progress_rolls_back_on_retried_incomplete_responses() {
        let file = body(1_000, 3);
        let server = TestServer::with_files(
            vec![("/main.mp4".into(), file.clone())],
            Behaviour {
                partial_206_len: Some(150),
                partial_206_limit: Some(2),
                chunked_206: true,
                ..Behaviour::default()
            },
        );
        let url = Url::parse(&server.url("/main.mp4")).unwrap();
        let arrived = AtomicU64::new(0);

        let (_, bytes) = fetch_bytes_inner(
            &Client::new(),
            &BTreeMap::new(),
            &url,
            Some((100, 200)),
            1024,
            Some(&arrived),
            None,
            &[Duration::ZERO; 2],
        )
        .await
        .unwrap();

        assert_eq!(bytes, file[100..300]);
        assert_eq!(path_hits(&server, "/main.mp4"), 3);
        assert_eq!(
            arrived.load(Ordering::Relaxed),
            200,
            "partial bytes from retried incomplete attempts must be rolled back"
        );
    }

    // Real time, not paused: the stop comes from the test server's own thread after its answer has gone, and a paused
    // clock jumps over the whole wait before that thread gets its turn.
    #[tokio::test]
    async fn cancel_or_pause_during_retry_backoff_stops_immediately() {
        use crate::download::testserver::PathHook;
        use std::time::Instant;

        let parts: Vec<Vec<u8>> = (0..3).map(|i| body(4_000, i)).collect();
        let long_waits = [Duration::from_secs(10), Duration::from_secs(10)];

        for (label, target_path, behaviour_base) in [
            (
                "playlist 503",
                "/index.m3u8",
                Behaviour { path_status: HashMap::from([("/index.m3u8".into(), (503, None))]), ..Behaviour::default() },
            ),
            (
                "playlist incomplete",
                "/index.m3u8",
                Behaviour { unsolicited_206_path: Some("/index.m3u8".into()), ..Behaviour::default() },
            ),
            (
                "segment 503",
                "/seg-1.ts",
                Behaviour { path_status: HashMap::from([("/seg-1.ts".into(), (503, None))]), ..Behaviour::default() },
            ),
            (
                "segment incomplete",
                "/seg-1.ts",
                Behaviour { unsolicited_206_path: Some("/seg-1.ts".into()), ..Behaviour::default() },
            ),
        ] {
            let (stop_tx, stop) = watch::channel(false);
            let mut behaviour = behaviour_base;
            behaviour.after_path.insert(
                target_path.into(),
                PathHook::new(move |_| {
                    let _ = stop_tx.send(true);
                }),
            );
            let server = stream(&parts, behaviour);
            let dir = tempfile::tempdir().unwrap();
            let part = dir.path().join("stop.part");

            let started = Instant::now();
            let result = fetch_with_waits(
                &Client::new(),
                &source(&server, "/index.m3u8"),
                &part,
                &stop,
                &mut |_| {},
                &long_waits,
            )
            .await;
            let elapsed = started.elapsed();

            assert_eq!(result, Ok(Outcome::Stopped), "{label}");
            assert!(elapsed < Duration::from_secs(10), "{label}: expected immediate stop, took {elapsed:?}");
            assert_eq!(path_hits(&server, target_path), 1, "{label}: must not issue another request after stop");
        }
    }

    #[test]
    fn parse_detailed_records_live_tags_durations_timestamps_and_maps() {
        let base = Url::parse("https://live.example/hls/stream.m3u8").unwrap();
        let text = "\
#EXTM3U
#EXT-X-VERSION:7
#EXT-X-TARGETDURATION:6
#EXT-X-MEDIA-SEQUENCE:42
#EXT-X-PLAYLIST-TYPE:EVENT
#EXT-X-MAP:URI=\"init.mp4\"
#EXT-X-PROGRAM-DATE-TIME:2027-01-02T10:00:00Z
#EXTINF:5.5,
seg42.m4s
#EXT-X-DISCONTINUITY
#EXT-X-PROGRAM-DATE-TIME:2027-01-02T10:00:06Z
#EXTINF:6.0,live title
seg43.m4s
";
        let ParsedPlaylist::Media(media) = parse_detailed(text, &base).unwrap() else {
            panic!("expected media playlist");
        };
        assert!(media.is_live());
        assert!(!media.endlist);
        assert_eq!(media.media_sequence, 42);
        assert_eq!(media.target_duration, Some(6.0));
        assert_eq!(media.playlist_type, Some(PlaylistType::Event));
        assert!((media.total_duration_secs() - 11.5).abs() < 1e-6);
        assert_eq!(media.segments.len(), 2);
        assert_eq!(media.segments[0].sequence, 42);
        assert_eq!(media.segments[0].program_date_time.as_deref(), Some("2027-01-02T10:00:00Z"));
        assert!(!media.segments[0].discontinuity);
        assert_eq!(media.segments[0].map.as_ref().unwrap().url.as_str(), "https://live.example/hls/init.mp4");
        assert_eq!(media.segments[1].sequence, 43);
        assert!(media.segments[1].discontinuity);
        assert_eq!(media.segments[1].program_date_time.as_deref(), Some("2027-01-02T10:00:06Z"));
        assert_eq!(media.segments[1].map.as_ref().unwrap().url.as_str(), "https://live.example/hls/init.mp4");
    }

    #[test]
    fn parse_detailed_marks_endlist_and_vod_as_not_live() {
        let base = Url::parse("https://vod.example/index.m3u8").unwrap();
        let with_endlist = "#EXTM3U\n#EXTINF:4.0,\na.ts\n#EXT-X-ENDLIST\n";
        let ParsedPlaylist::Media(m1) = parse_detailed(with_endlist, &base).unwrap() else { panic!() };
        assert!(!m1.is_live());
        assert!(m1.endlist);

        let vod_type = "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:4.0,\na.ts\n";
        let ParsedPlaylist::Media(m2) = parse_detailed(vod_type, &base).unwrap() else { panic!() };
        assert!(!m2.is_live());
        assert_eq!(m2.playlist_type, Some(PlaylistType::Vod));
    }
}

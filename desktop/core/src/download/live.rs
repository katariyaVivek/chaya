//! Live HLS past-window clipping: probing a live media playlist's available past window, selecting the trailing
//! segments for a requested length, fetching oldest pieces first (before a sliding window forgets them), decrypting
//! AES-128 segments and prepending any active `#EXT-X-MAP` initialization section, and remuxing into a fast-start MP4.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicU64;
use std::time::Duration;

use reqwest::Client;
use tokio::fs::OpenOptions;
use tokio::io::AsyncWriteExt;
use tokio::sync::{watch, Mutex};
use url::Url;

use super::error::DownloadError;
use super::http::{until_stopped, Outcome, Source};
use super::join::Joiner;
use super::stream::{
    fetch_bytes_inner, fetch_piece, parse_detailed, MediaPlaylist, MediaSegment, ParsedPlaylist, Piece, Sent,
    MAX_PLAYLIST_BYTES, RETRY_WAITS,
};

/// Metadata discovered by probing an HLS stream for live clipping.
#[derive(Clone, Debug, PartialEq)]
pub struct LiveProbe {
    /// Final resolved media playlist URL (after following master variants and redirects).
    pub playlist_url: String,
    /// True when the media playlist has segments, no `#EXT-X-ENDLIST`, and is not `VOD`.
    pub is_live: bool,
    /// Exact available past duration in seconds (sum of `#EXTINF` durations).
    pub available_secs: f64,
    pub segment_count: usize,
    pub target_duration: Option<f64>,
    pub media_sequence: u64,
    pub oldest_program_date_time: Option<String>,
    pub newest_program_date_time: Option<String>,
}

/// How far back from the press to clip.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum ClipWindow {
    /// Save the trailing `seconds` (e.g. 30.0 or 120.0), capped at whatever the playlist holds.
    Seconds(f64),
    /// Save every segment currently retained in the playlist.
    AllAvailable,
}

/// Details of a completed live clip saved to disk.
#[derive(Clone, Debug, PartialEq)]
pub struct SavedClip {
    pub path: PathBuf,
    /// Exact sum of `#EXTINF` durations of the segments actually fetched and written.
    pub actual_secs: f64,
    pub requested_secs: Option<f64>,
    pub segments_saved: usize,
    /// Older segments that had already rolled off the sliding window (404/410) before they could be fetched.
    pub segments_missed: usize,
    pub oldest_sequence: u64,
    pub newest_sequence: u64,
    pub oldest_program_date_time: Option<String>,
    pub newest_program_date_time: Option<String>,
}

/// Selects the trailing segments for `window`, returned in chronological order (oldest first).
/// Never returns more segments than the playlist holds.
pub(crate) fn select_trailing(playlist: &MediaPlaylist, window: ClipWindow) -> Vec<MediaSegment> {
    if playlist.segments.is_empty() {
        return Vec::new();
    }
    match window {
        ClipWindow::AllAvailable => playlist.segments.clone(),
        ClipWindow::Seconds(target) => {
            if !target.is_finite() || target <= 0.0 {
                return Vec::new();
            }
            let mut acc = 0.0;
            let mut start = playlist.segments.len();
            for (idx, seg) in playlist.segments.iter().enumerate().rev() {
                start = idx;
                acc += seg.duration_secs;
                if acc + 1e-6 >= target {
                    break;
                }
            }
            playlist.segments[start..].to_vec()
        }
    }
}

/// Resolves `source.url` (following a master variant playlist to the highest-bandwidth media playlist if needed)
/// using origin-scoped credentials from `sent`.
async fn resolve_media_playlist(
    client: &Client,
    source: &Source,
    sent: &Sent<'_>,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<(Url, MediaPlaylist), DownloadError> {
    let mut url = Url::parse(&source.url).map_err(|_| DownloadError::UnreadableStream)?;
    for _ in 0..2 {
        let (at, body) =
            fetch_bytes_inner(client, sent.to(&url), &url, None, MAX_PLAYLIST_BYTES, None, Some(stop), retry_waits)
                .await?;
        match parse_detailed(&String::from_utf8_lossy(&body), &at)? {
            ParsedPlaylist::Media(media) => return Ok((at, media)),
            ParsedPlaylist::Variants(variants) => {
                url = variants.into_iter().max_by_key(|(bandwidth, _)| *bandwidth).map(|(_, u)| u).unwrap_or(url);
            }
        }
    }
    Err(DownloadError::UnreadableStream)
}

fn live_client() -> Result<Client, DownloadError> {
    Client::builder().connect_timeout(Duration::from_secs(15)).build().map_err(|_| DownloadError::Network)
}

/// Probes a live HLS playlist using a default HTTP client.
pub async fn probe_source(source: &Source, stop: &watch::Receiver<bool>) -> Result<LiveProbe, DownloadError> {
    let client = live_client()?;
    probe(&client, source, stop).await
}

/// Saves the trailing `window` of a live HLS stream to `out_mp4` using a default HTTP client.
pub async fn save_past_source(
    source: &Source,
    window: ClipWindow,
    out_mp4: &Path,
    joiner: &Joiner,
    stop: &watch::Receiver<bool>,
) -> Result<SavedClip, DownloadError> {
    let client = live_client()?;
    save_past(&client, source, window, out_mp4, joiner, stop).await
}

/// Probes a live HLS playlist to report liveness and exact available past duration.
pub async fn probe(client: &Client, source: &Source, stop: &watch::Receiver<bool>) -> Result<LiveProbe, DownloadError> {
    probe_with_waits(client, source, stop, &RETRY_WAITS).await
}

pub(crate) async fn probe_with_waits(
    client: &Client,
    source: &Source,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<LiveProbe, DownloadError> {
    let sent = Sent::new(source);
    let (at, media) = resolve_media_playlist(client, source, &sent, stop, retry_waits).await?;
    Ok(LiveProbe {
        playlist_url: at.to_string(),
        is_live: media.is_live(),
        available_secs: media.total_duration_secs(),
        segment_count: media.segments.len(),
        target_duration: media.target_duration,
        media_sequence: media.media_sequence,
        oldest_program_date_time: media.segments.first().and_then(|s| s.program_date_time.clone()),
        newest_program_date_time: media.segments.last().and_then(|s| s.program_date_time.clone()),
    })
}

/// Saves the trailing `window` of a live HLS stream to `out_mp4` as a fast-start MP4.
///
/// Re-fetches the playlist right now (counting back from the press) and fetches the oldest selected pieces first
/// before the sliding window drops them. If older pieces have already rolled off (HTTP 404/410), the remaining
/// pieces are saved and `SavedClip` reports the exact duration saved and how many pieces were missed.
pub async fn save_past(
    client: &Client,
    source: &Source,
    window: ClipWindow,
    out_mp4: &Path,
    joiner: &Joiner,
    stop: &watch::Receiver<bool>,
) -> Result<SavedClip, DownloadError> {
    save_past_with_waits(client, source, window, out_mp4, joiner, stop, &RETRY_WAITS).await
}

pub(crate) async fn save_past_with_waits(
    client: &Client,
    source: &Source,
    window: ClipWindow,
    out_mp4: &Path,
    joiner: &Joiner,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<SavedClip, DownloadError> {
    let mut stop_signal = stop.clone();
    let sent = Sent::new(source);
    let (_, media) = tokio::select! {
        biased;
        _ = until_stopped(&mut stop_signal) => return Err(DownloadError::Incomplete),
        res = resolve_media_playlist(client, source, &sent, stop, retry_waits) => res?,
    };
    let selected = select_trailing(&media, window);
    if selected.is_empty() {
        return Err(DownloadError::NothingToSave);
    }

    let stream_part = sidecar_path(out_mp4, ".stream.part");
    let mp4_part = sidecar_path(out_mp4, ".part");

    let fetch_result = fetch_segments_oldest_first(client, &sent, &selected, &stream_part, stop, retry_waits).await;

    let fetched = match fetch_result {
        Ok(f) => f,
        Err(err) => {
            let _ = tokio::fs::remove_file(&stream_part).await;
            return Err(err);
        }
    };

    let convert_result = joiner.convert(&stream_part, &mp4_part, stop).await;
    let _ = tokio::fs::remove_file(&stream_part).await;

    match convert_result {
        Ok(Outcome::Done) => {}
        Ok(Outcome::Stopped) => {
            let _ = tokio::fs::remove_file(&mp4_part).await;
            return Err(DownloadError::Incomplete);
        }
        Err(err) => {
            let _ = tokio::fs::remove_file(&mp4_part).await;
            return Err(err);
        }
    }

    if let Err(err) = tokio::fs::rename(&mp4_part, out_mp4).await {
        let _ = tokio::fs::remove_file(&mp4_part).await;
        return Err(DownloadError::from_io(&err));
    }

    Ok(SavedClip {
        path: out_mp4.to_path_buf(),
        actual_secs: fetched.actual_secs,
        requested_secs: match window {
            ClipWindow::Seconds(s) => Some(s),
            ClipWindow::AllAvailable => None,
        },
        segments_saved: fetched.segments_saved,
        segments_missed: fetched.segments_missed,
        oldest_sequence: fetched.oldest_sequence,
        newest_sequence: fetched.newest_sequence,
        oldest_program_date_time: fetched.oldest_program_date_time,
        newest_program_date_time: fetched.newest_program_date_time,
    })
}

struct FetchedSegments {
    actual_secs: f64,
    segments_saved: usize,
    segments_missed: usize,
    oldest_sequence: u64,
    newest_sequence: u64,
    oldest_program_date_time: Option<String>,
    newest_program_date_time: Option<String>,
}

/// Fetches `selected` strictly oldest-first, decrypting AES-128 and prepending any active `#EXT-X-MAP` init section
/// before the first saved segment that needs it. Skips segments that already rolled off (404/410).
async fn fetch_segments_oldest_first(
    client: &Client,
    sent: &Sent<'_>,
    selected: &[MediaSegment],
    stream_part: &Path,
    stop: &watch::Receiver<bool>,
    retry_waits: &[Duration],
) -> Result<FetchedSegments, DownloadError> {
    let mut stop_signal = stop.clone();
    let mut file = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(stream_part)
        .await
        .map_err(|e| DownloadError::from_io(&e))?;

    let keys = Mutex::new(HashMap::new());
    let arrived = AtomicU64::new(0);
    let mut map_written: Option<Piece> = None;
    let mut actual_secs = 0.0;
    let mut segments_saved = 0usize;
    let mut segments_missed = 0usize;
    let mut oldest_sequence = 0u64;
    let mut newest_sequence = 0u64;
    let mut oldest_pdt: Option<String> = None;
    let mut newest_pdt: Option<String> = None;

    for seg in selected {
        let bytes = tokio::select! {
            biased;
            _ = until_stopped(&mut stop_signal) => return Err(DownloadError::Incomplete),
            res = fetch_piece(client, sent, &seg.piece, &keys, &arrived, stop, retry_waits) => res,
        };
        let bytes = match bytes {
            Ok(b) => b,
            Err(DownloadError::Http(404 | 410)) => {
                segments_missed += 1;
                continue;
            }
            Err(err) => return Err(err),
        };

        if let Some(init) = seg.map.as_ref().filter(|m| map_written.as_ref() != Some(*m)) {
            let init_bytes = tokio::select! {
                biased;
                _ = until_stopped(&mut stop_signal) => return Err(DownloadError::Incomplete),
                res = fetch_piece(client, sent, init, &keys, &arrived, stop, retry_waits) => res?,
            };
            file.write_all(&init_bytes).await.map_err(|e| DownloadError::from_io(&e))?;
            map_written = Some(init.clone());
        }

        file.write_all(&bytes).await.map_err(|e| DownloadError::from_io(&e))?;
        if segments_saved == 0 {
            oldest_sequence = seg.sequence;
            oldest_pdt = seg.program_date_time.clone();
        }
        newest_sequence = seg.sequence;
        newest_pdt = seg.program_date_time.clone();
        actual_secs += seg.duration_secs;
        segments_saved += 1;
    }

    if segments_saved == 0 {
        return Err(DownloadError::NothingToSave);
    }

    file.sync_all().await.map_err(|e| DownloadError::from_io(&e))?;
    Ok(FetchedSegments {
        actual_secs,
        segments_saved,
        segments_missed,
        oldest_sequence,
        newest_sequence,
        oldest_program_date_time: oldest_pdt,
        newest_program_date_time: newest_pdt,
    })
}

fn sidecar_path(out: &Path, suffix: &str) -> PathBuf {
    let mut name = out.file_name().unwrap_or_default().to_os_string();
    name.push(suffix);
    out.with_file_name(name)
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;

    use aes::cipher::{block_padding::Pkcs7, BlockModeEncrypt, KeyIvInit};

    use super::*;
    use crate::download::testserver::{Behaviour, LiveHlsServer, LiveSegment, LiveWindow, TestServer};

    const STREAM_TS: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/stream.ts");

    fn live_source(url: String) -> Source {
        Source { url, stream: true, ..Source::default() }
    }

    #[test]
    fn select_trailing_picks_oldest_first_and_never_exceeds_playlist() {
        let base = Url::parse("http://127.0.0.1/live.m3u8").unwrap();
        let text = "\
#EXTM3U
#EXT-X-MEDIA-SEQUENCE:100
#EXTINF:10.0,
seg100.ts
#EXTINF:10.0,
seg101.ts
#EXTINF:10.0,
seg102.ts
#EXTINF:10.0,
seg103.ts
#EXTINF:10.0,
seg104.ts
";
        let ParsedPlaylist::Media(media) = parse_detailed(text, &base).unwrap() else { panic!() };
        assert!(media.is_live());

        let last_25 = select_trailing(&media, ClipWindow::Seconds(25.0));
        let seqs: Vec<u64> = last_25.iter().map(|s| s.sequence).collect();
        assert_eq!(seqs, vec![102, 103, 104], "oldest of the trailing window first");

        let last_120 = select_trailing(&media, ClipWindow::Seconds(120.0));
        assert_eq!(last_120.len(), 5, "never exceeds what the playlist holds");
        assert_eq!(last_120[0].sequence, 100);

        let all = select_trailing(&media, ClipWindow::AllAvailable);
        assert_eq!(all.len(), 5);
        assert_eq!(all[0].sequence, 100);
        assert_eq!(all[4].sequence, 104);
    }

    #[tokio::test]
    async fn sliding_window_clip_contains_video_from_before_press_and_fetches_oldest_first() {
        let Some(joiner) = crate::test_tools::joiner("sliding_window_clip_contains_video_from_before_press") else {
            return;
        };
        let ts_bytes = std::fs::read(STREAM_TS).unwrap();
        let window = LiveWindow::new(5);
        // Push 7 segments of 6s each into a 5-segment sliding window: seq 0 and 1 are forgotten; 2..=6 remain (30s).
        for seq in 0..7u64 {
            window.push(LiveSegment {
                sequence: seq,
                duration_secs: 6.0,
                program_date_time: Some(format!("2027-01-02T12:00:{:02}Z", seq * 6)),
                data: ts_bytes.clone(),
            });
        }
        let server = LiveHlsServer::start(window);
        let (_tx, stop) = watch::channel(false);
        let client = Client::new();
        let src = live_source(server.url("/live.m3u8"));

        let probed = probe_with_waits(&client, &src, &stop, &[]).await.unwrap();
        assert!(probed.is_live);
        assert!((probed.available_secs - 30.0).abs() < 1e-6);
        assert_eq!(probed.media_sequence, 2);

        // If the broadcast ends (#EXT-X-ENDLIST), probe reports is_live == false.
        server.window().set_endlist(true);
        let ended = probe_with_waits(&client, &src, &stop, &[]).await.unwrap();
        assert!(!ended.is_live);
        server.window().set_endlist(false);

        // Now advance the sliding window once more before the press: seq 2 is forgotten, seq 7 arrives.
        // At press time, the playlist holds seq 3..=7 (12:00:18Z .. 12:00:42Z).
        server.window().push(LiveSegment {
            sequence: 7,
            duration_secs: 6.0,
            program_date_time: Some("2027-01-02T12:00:42Z".into()),
            data: ts_bytes,
        });

        let dir = tempfile::tempdir().unwrap();
        let out = dir.path().join("Coastal Cam (Last 18 s).mp4");
        let saved =
            save_past_with_waits(&client, &src, ClipWindow::Seconds(18.0), &out, &joiner, &stop, &[]).await.unwrap();

        assert_eq!(saved.segments_saved, 3);
        assert_eq!(saved.segments_missed, 0);
        assert!((saved.actual_secs - 18.0).abs() < 1e-6);
        // Trailing 18s from seq 3..=7 is seq 5, 6, 7 -> starts 12s BEFORE the newest segment at press time!
        assert_eq!(saved.oldest_sequence, 5);
        assert_eq!(saved.newest_sequence, 7);
        assert_eq!(saved.oldest_program_date_time.as_deref(), Some("2027-01-02T12:00:30Z"));
        assert_eq!(saved.newest_program_date_time.as_deref(), Some("2027-01-02T12:00:42Z"));

        // Verify the request order was oldest segment first: seg_5, seg_6, seg_7.
        let seg_paths: Vec<String> = server
            .requests()
            .into_iter()
            .filter_map(|req| req.split_whitespace().nth(1).map(str::to_string))
            .filter(|p| p.starts_with("/seg_"))
            .collect();
        assert_eq!(seg_paths, vec!["/seg_5.ts", "/seg_6.ts", "/seg_7.ts"]);

        // Verify output is a real fast-start MP4 (ftyp + moov before mdat).
        let mp4 = std::fs::read(&out).unwrap();
        assert_eq!(&mp4[4..8], b"ftyp");
        let pos = |tag: &[u8]| mp4.windows(4).position(|w| w == tag).unwrap();
        assert!(pos(b"moov") < pos(b"mdat"), "saved live clip must be fast-start MP4");
    }

    #[tokio::test]
    async fn evicted_oldest_segments_are_skipped_and_actual_duration_is_reported() {
        let Some(joiner) = crate::test_tools::joiner("evicted_oldest_segments_are_skipped") else {
            return;
        };
        let ts_bytes = std::fs::read(STREAM_TS).unwrap();
        let window = LiveWindow::new(4);
        for seq in 10..14u64 {
            window.push(LiveSegment {
                sequence: seq,
                duration_secs: 5.0,
                program_date_time: Some(format!("2027-01-02T12:01:{:02}Z", (seq - 10) * 5)),
                data: ts_bytes.clone(),
            });
        }
        // Deterministically evict seq 10 right as seg_10 is requested (simulating it rolling off right after playlist fetch).
        let evicted = Arc::new(AtomicBool::new(false));
        let evicted_flag = evicted.clone();
        window.on_request(move |path, win| {
            if path == "/seg_10.ts" && !evicted_flag.swap(true, Ordering::SeqCst) {
                win.drop_oldest();
            }
        });
        let server = LiveHlsServer::start(window);
        let (_tx, stop) = watch::channel(false);
        let dir = tempfile::tempdir().unwrap();
        let out = dir.path().join("Partial Live.mp4");

        let saved = save_past_with_waits(
            &Client::new(),
            &live_source(server.url("/live.m3u8")),
            ClipWindow::AllAvailable,
            &out,
            &joiner,
            &stop,
            &[],
        )
        .await
        .unwrap();

        assert_eq!(saved.segments_missed, 1, "seg_10 rolled off");
        assert_eq!(saved.segments_saved, 3, "seg_11, seg_12, seg_13 saved");
        assert!((saved.actual_secs - 15.0).abs() < 1e-6);
        assert_eq!(saved.oldest_sequence, 11);
        assert_eq!(saved.newest_sequence, 13);
        assert!(out.is_file());
    }

    #[tokio::test]
    async fn aes_128_live_segments_are_decrypted_and_init_map_is_prepended() {
        let key_bytes = [0x11u8; 16];
        let iv_bytes = [0x22u8; 16];
        let encrypt = |plain: &[u8]| -> Vec<u8> {
            let mut buf = plain.to_vec();
            let pos = buf.len();
            buf.resize(pos + 16, 0);
            let out = cbc::Encryptor::<aes::Aes128>::new(&key_bytes.into(), &iv_bytes.into())
                .encrypt_padded::<Pkcs7>(&mut buf, pos)
                .unwrap();
            out.to_vec()
        };

        let window = LiveWindow::new(4);
        window.set_aes_key("/key.bin", key_bytes.to_vec(), Some("0x22222222222222222222222222222222".into()));
        window.set_map("/init.mp4", encrypt(b"INIT_HEADER_"));
        window.push(LiveSegment {
            sequence: 1,
            duration_secs: 4.0,
            program_date_time: None,
            data: encrypt(b"SEG_ONE_"),
        });
        window.push(LiveSegment {
            sequence: 2,
            duration_secs: 4.0,
            program_date_time: None,
            data: encrypt(b"SEG_TWO_"),
        });
        let server = LiveHlsServer::start(window);
        let (_tx, stop) = watch::channel(false);
        let src = live_source(server.url("/live.m3u8"));
        let sent = Sent::new(&src);
        let (_, media) = resolve_media_playlist(&Client::new(), &src, &sent, &stop, &[]).await.unwrap();
        let selected = select_trailing(&media, ClipWindow::AllAvailable);

        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("decrypted.stream.part");
        let fetched = fetch_segments_oldest_first(&Client::new(), &sent, &selected, &part, &stop, &[]).await.unwrap();
        assert_eq!(fetched.segments_saved, 2);
        assert_eq!(std::fs::read(&part).unwrap(), b"INIT_HEADER_SEG_ONE_SEG_TWO_");
    }

    #[tokio::test]
    async fn drm_protected_live_stream_is_refused_with_protected_error() {
        for drm_line in [
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"/key.bin\"",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"/key.bin\",KEYFORMAT=\"com.apple.streamingkeydelivery\"",
        ] {
            let window = LiveWindow::new(4);
            window.set_drm_key_line(drm_line);
            window.push(LiveSegment { sequence: 1, duration_secs: 4.0, program_date_time: None, data: vec![0; 16] });
            let server = LiveHlsServer::start(window);
            let (_tx, stop) = watch::channel(false);
            let result = probe_with_waits(&Client::new(), &live_source(server.url("/live.m3u8")), &stop, &[]).await;
            assert_eq!(result, Err(DownloadError::Protected), "must refuse {drm_line}");
        }
    }

    #[tokio::test]
    async fn cross_origin_live_segments_and_keys_strip_credentials() {
        let key_bytes = [0x33u8; 16];
        let iv_bytes = [0x44u8; 16];
        let mut seg_buf = b"CROSS_ORIGIN_SEG".to_vec();
        let pos = seg_buf.len();
        seg_buf.resize(pos + 16, 0);
        let enc_seg = cbc::Encryptor::<aes::Aes128>::new(&key_bytes.into(), &iv_bytes.into())
            .encrypt_padded::<Pkcs7>(&mut seg_buf, pos)
            .unwrap()
            .to_vec();

        // Separate server (different port = different HTTP origin) hosts the key and segment.
        let cdn = TestServer::with_files(
            vec![("/key.bin".into(), key_bytes.to_vec()), ("/seg1.ts".into(), enc_seg)],
            Behaviour::default(),
        );
        let playlist = format!(
            "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:1\n#EXT-X-KEY:METHOD=AES-128,URI=\"{}\",IV=0x44444444444444444444444444444444\n#EXTINF:4.0,\n{}\n",
            cdn.url("/key.bin"),
            cdn.url("/seg1.ts"),
        );
        let origin = TestServer::with_files(vec![("/live.m3u8".into(), playlist.into_bytes())], Behaviour::default());

        let mut headers = BTreeMap::new();
        headers.insert("Cookie".into(), "session=secret".into());
        headers.insert("Authorization".into(), "Bearer tok".into());
        headers.insert("Referer".into(), "https://page.example/live".into());
        let src = Source { url: origin.url("/live.m3u8"), headers, stream: true, ..Source::default() };

        let (_tx, stop) = watch::channel(false);
        let sent = Sent::new(&src);
        let (_, media) = resolve_media_playlist(&Client::new(), &src, &sent, &stop, &[]).await.unwrap();
        let selected = select_trailing(&media, ClipWindow::AllAvailable);
        let dir = tempfile::tempdir().unwrap();
        let part = dir.path().join("cross.part");
        let fetched = fetch_segments_oldest_first(&Client::new(), &sent, &selected, &part, &stop, &[]).await.unwrap();
        assert_eq!(fetched.segments_saved, 1);
        assert_eq!(std::fs::read(&part).unwrap(), b"CROSS_ORIGIN_SEG");

        // Origin received credentials; CDN did NOT receive Cookie or Authorization, but DID receive Referer.
        let origin_req = origin.requests().join("\n");
        assert!(origin_req.contains("cookie: session=secret"));
        assert!(origin_req.contains("authorization: bearer tok"));

        let cdn_reqs = cdn.requests().join("\n");
        assert!(!cdn_reqs.contains("cookie:"), "cross-origin must strip Cookie");
        assert!(!cdn_reqs.contains("authorization:"), "cross-origin must strip Authorization");
        assert!(cdn_reqs.contains("referer: https://page.example/live"));
    }
}

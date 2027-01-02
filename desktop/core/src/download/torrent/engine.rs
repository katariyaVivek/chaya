//! `TorrentDownloader` abstraction and its `librqbit` implementation (`RqbitDownloader`).
//!
//! Matches Android's `LibtorrentDownloader.kt` lifecycle and guardrails:
//! - Lazy session: opened on the first active torrent, closed when the last one stops.
//! - Local service discovery and UPnP port forwarding are disabled.
//! - Neutral peer ID and client name never identify Chaya.
//! - Non-public IP blocklist applied via `file://` `blocklist_url`; trackers filtered before use.
//! - Global upload rate capped at 100 KiB/s.
//! - Sharing stops immediately on finish, pause, cancel, delete, or app close.

use std::collections::HashMap;
use std::future::Future;
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr};
use std::num::NonZeroU32;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

use librqbit::api::TorrentIdOrHash;
use librqbit::limits::LimitsConfig;
use librqbit::{
    AddTorrent, AddTorrentOptions, AddTorrentResponse, DhtSessionConfig, ListenerMode, ListenerOptions, ManagedTorrent,
    Session, SessionOptions, TorrentStatsState,
};
use tokio::sync::{watch, Mutex as AsyncMutex};
use url::Url;

use crate::download::error::DownloadError;
use crate::download::http;

use super::files;
use super::link;
use super::privacy::{self, MOST_CONNECTIONS, NEUTRAL_CLIENT_NAME, UPLOAD_BYTES_A_SECOND};

/// Result of a single torrent download run.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TorrentOutcome {
    /// Every file is complete in `folder/files`, and sharing has already stopped.
    Done,
    /// Paused or cancelled; sharing has already stopped and partial files remain on disk.
    Stopped,
}

/// Callback fired once torrent metadata is known and file paths have been validated.
pub type OnTorrentFound = Box<dyn Fn(&str, u64, u64) -> Result<(), DownloadError> + Send + Sync>;

/// Callback fired with `(downloaded_bytes, total_bytes, live_peers)`.
pub type OnTorrentProgress = Box<dyn Fn(u64, Option<u64>, usize) + Send + Sync>;

/// Callbacks fired while a torrent runs.
pub struct TorrentCallbacks {
    /// Fired once torrent metadata is known and file paths have been validated, before any payload is written.
    /// Returning `Err` (for example `DownloadError::StorageFull`) aborts the download immediately.
    pub found: OnTorrentFound,
    /// Fired with `(downloaded_bytes, total_bytes, live_peers)`. `total_bytes` is `None` while finding metadata.
    pub progress: OnTorrentProgress,
}

/// Abstraction over the BitTorrent engine so `Manager` can run with `RqbitDownloader` in production and with
/// local-only or fake downloaders in tests.
pub trait TorrentDownloader: Send + Sync {
    fn download<'a>(
        &'a self,
        magnet: &'a str,
        folder: &'a Path,
        stop: watch::Receiver<bool>,
        callbacks: TorrentCallbacks,
    ) -> Pin<Box<dyn Future<Output = Result<TorrentOutcome, DownloadError>> + Send + 'a>>;

    /// Whether the underlying BitTorrent session is currently online and reachable by peers.
    fn is_online(&self) -> bool {
        false
    }
}

/// Subdirectory inside a torrent's work folder where its downloaded files live.
pub fn files_dir(folder: &Path) -> PathBuf {
    folder.join("files")
}

/// Saved torrent metadata (`.torrent` bytes) inside a torrent's work folder so pause/resume skips metadata fetch.
pub fn resume_file(folder: &Path) -> PathBuf {
    folder.join("resume")
}

struct SessionState {
    session: Option<Arc<Session>>,
    using: usize,
    blocklist_path: Option<PathBuf>,
}

/// Pure-Rust BitTorrent downloader backed by `librqbit` 9.1.0.
pub struct RqbitDownloader {
    open_internet: bool,
    poll_interval: Duration,
    online: AtomicBool,
    state: AsyncMutex<SessionState>,
    turns: std::sync::Mutex<HashMap<String, Arc<AsyncMutex<()>>>>,
}

impl RqbitDownloader {
    /// Production downloader: DHT and public trackers enabled, non-public IP blocklist enforced, LSD/UPnP disabled.
    pub fn new(open_internet: bool) -> Self {
        Self {
            open_internet,
            poll_interval: if open_internet { Duration::from_millis(250) } else { Duration::from_millis(25) },
            online: AtomicBool::new(false),
            state: AsyncMutex::new(SessionState { session: None, using: 0, blocklist_path: None }),
            turns: std::sync::Mutex::new(HashMap::new()),
        }
    }

    /// Test-only downloader restricted to loopback (`127.0.0.1`), with DHT disabled.
    pub fn local_only() -> Self {
        Self::new(false)
    }

    /// Builds the `SessionOptions` used when opening a lazy session. Exposed for unit tests to inspect guardrails.
    pub fn build_session_options(&self, blocklist_url: Option<String>) -> SessionOptions {
        let listen_addr = if self.open_internet {
            SocketAddr::from((Ipv6Addr::UNSPECIFIED, 0))
        } else {
            SocketAddr::from((Ipv4Addr::LOCALHOST, 0))
        };
        SessionOptions {
            dht: if self.open_internet {
                Some(DhtSessionConfig { persistence: None, ..DhtSessionConfig::default() })
            } else {
                None
            },
            disable_trackers: false,
            fastresume: false,
            persistence: None,
            peer_id: Some(privacy::neutral_peer_id()),
            listen: Some(ListenerOptions {
                mode: ListenerMode::TcpOnly,
                listen_addr,
                enable_upnp_port_forwarding: false,
                ipv4_only: !self.open_internet,
                ..ListenerOptions::default()
            }),
            ratelimits: LimitsConfig { upload_bps: NonZeroU32::new(UPLOAD_BYTES_A_SECOND), download_bps: None },
            blocklist_url,
            peer_limit: Some(MOST_CONNECTIONS),
            disable_local_service_discovery: true,
            ipv4_only: !self.open_internet,
            client_name_and_version: Some(NEUTRAL_CLIENT_NAME.to_string()),
            ..SessionOptions::default()
        }
    }

    fn turn_lock(&self, info_hash: &str) -> Arc<AsyncMutex<()>> {
        let mut guard = self.turns.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.entry(info_hash.to_string()).or_insert_with(|| Arc::new(AsyncMutex::new(()))).clone()
    }

    async fn open(&self, default_folder: &Path) -> Result<Arc<Session>, DownloadError> {
        let mut state = self.state.lock().await;
        state.using += 1;
        if let Some(session) = &state.session {
            return Ok(session.clone());
        }

        let (blocklist_url, blocklist_path) = if self.open_internet {
            match write_blocklist_file() {
                Ok((url, path)) => (Some(url), Some(path)),
                Err(err) => {
                    state.using -= 1;
                    return Err(err);
                }
            }
        } else {
            (None, None)
        };

        let opts = self.build_session_options(blocklist_url);
        match Session::new_with_opts(default_folder.to_path_buf(), opts).await {
            Ok(session) => {
                state.session = Some(session.clone());
                state.blocklist_path = blocklist_path;
                self.online.store(true, Ordering::Release);
                Ok(session)
            }
            Err(_) => {
                state.using -= 1;
                if let Some(path) = blocklist_path {
                    let _ = std::fs::remove_file(path);
                }
                Err(DownloadError::TorrentFailed)
            }
        }
    }

    async fn close(&self) {
        let (session, blocklist_path) = {
            let mut state = self.state.lock().await;
            state.using = state.using.saturating_sub(1);
            if state.using > 0 {
                return;
            }
            self.online.store(false, Ordering::Release);
            (state.session.take(), state.blocklist_path.take())
        };
        if let Some(session) = session {
            session.stop().await;
        }
        if let Some(path) = blocklist_path {
            let _ = std::fs::remove_file(path);
        }
    }

    async fn run_download(
        &self,
        magnet: &str,
        folder: &Path,
        mut stop: watch::Receiver<bool>,
        callbacks: TorrentCallbacks,
    ) -> Result<TorrentOutcome, DownloadError> {
        if *stop.borrow() {
            return Ok(TorrentOutcome::Stopped);
        }
        let info_hash = link::id_of(magnet).ok_or(DownloadError::InvalidTorrent)?;

        let turn = self.turn_lock(&info_hash);
        let _turn_guard = tokio::select! {
            biased;
            _ = http::until_stopped(&mut stop) => return Ok(TorrentOutcome::Stopped),
            guard = turn.lock() => guard,
        };
        if *stop.borrow() {
            return Ok(TorrentOutcome::Stopped);
        }

        let raw_trackers = link::extract_trackers(magnet);
        let filtered_trackers = tokio::select! {
            biased;
            _ = http::until_stopped(&mut stop) => return Ok(TorrentOutcome::Stopped),
            kept = privacy::filter_trackers(&raw_trackers, self.open_internet) => kept,
        };
        if *stop.borrow() {
            return Ok(TorrentOutcome::Stopped);
        }

        let filtered_peers = privacy::filter_peers(&link::extract_initial_peers(magnet), self.open_internet);
        let sanitized_magnet =
            link::sanitize_magnet(magnet, &filtered_trackers).ok_or(DownloadError::InvalidTorrent)?;

        let files_root = files_dir(folder);
        let resume = resume_file(folder);
        std::fs::create_dir_all(folder).map_err(|e| DownloadError::from_io(&e))?;

        let session = self.open(&files_root).await?;
        let outcome = self
            .run_in_session(
                &session,
                &sanitized_magnet,
                magnet,
                &files_root,
                &resume,
                &filtered_trackers,
                &filtered_peers,
                &mut stop,
                &callbacks,
            )
            .await;
        self.close().await;
        outcome
    }

    #[allow(clippy::too_many_arguments)]
    async fn run_in_session(
        &self,
        session: &Arc<Session>,
        sanitized_magnet: &str,
        raw_magnet: &str,
        files_root: &Path,
        resume: &Path,
        filtered_trackers: &[String],
        filtered_peers: &[SocketAddr],
        stop: &mut watch::Receiver<bool>,
        callbacks: &TorrentCallbacks,
    ) -> Result<TorrentOutcome, DownloadError> {
        if *stop.borrow() {
            return Ok(TorrentOutcome::Stopped);
        }

        let files_root_str = files_root.to_str().ok_or(DownloadError::CantWrite)?.to_string();

        // Step 1: Obtain metadata without writing any payload files to disk (from saved resume or magnet `list_only`).
        let list_only = match self
            .resolve_metadata(
                session,
                sanitized_magnet,
                &files_root_str,
                resume,
                filtered_trackers,
                filtered_peers,
                stop,
                callbacks,
            )
            .await?
        {
            Some(resp) => resp,
            None => return Ok(TorrentOutcome::Stopped),
        };
        if *stop.borrow() {
            return Ok(TorrentOutcome::Stopped);
        }

        // Step 2: Validate every torrent file path BEFORE creating any directory or file inside `files_root`.
        let mut rel_paths = Vec::new();
        let mut total_bytes: u64 = 0;
        let mut here_bytes: u64 = 0;
        for detail in list_only.info.iter_file_details() {
            let rel = detail.filename.to_pathbuf();
            total_bytes = total_bytes.saturating_add(detail.len);
            if let Ok(meta) = std::fs::symlink_metadata(files_root.join(&rel)) {
                if !meta.file_type().is_symlink() && meta.is_file() {
                    here_bytes = here_bytes.saturating_add(meta.len().min(detail.len));
                }
            }
            rel_paths.push(rel);
        }
        files::validate_torrent_paths(files_root, &rel_paths)?;

        // Step 3: Notify Manager (free disk-space check + title/total update).
        let name = list_only
            .info
            .name()
            .map(|cow| cow.into_owned())
            .filter(|n| !n.trim().is_empty())
            .or_else(|| link::name_in(raw_magnet))
            .unwrap_or_default();
        (callbacks.found)(&name, total_bytes, here_bytes)?;
        if *stop.borrow() {
            return Ok(TorrentOutcome::Stopped);
        }

        // Step 4: Persist `.torrent` metadata atomically so pause/resume/restart skips metadata resolution.
        let _ = write_resume_bytes(resume, list_only.torrent_bytes.as_ref());

        // Step 5: Start downloading into `files_root`.
        std::fs::create_dir_all(files_root).map_err(|e| DownloadError::from_io(&e))?;
        let mut initial_peers = filtered_peers.to_vec();
        for peer in privacy::filter_peers(&list_only.seen_peers, self.open_internet) {
            if !initial_peers.contains(&peer) {
                initial_peers.push(peer);
            }
        }
        let add_opts = AddTorrentOptions {
            paused: false,
            overwrite: true,
            list_only: false,
            output_folder: Some(files_root_str),
            disable_trackers: filtered_trackers.is_empty(),
            initial_peers: (!initial_peers.is_empty()).then_some(initial_peers),
            peer_limit: Some(MOST_CONNECTIONS),
            ..AddTorrentOptions::default()
        };

        let added = tokio::select! {
            biased;
            _ = http::until_stopped(stop) => return Ok(TorrentOutcome::Stopped),
            res = session.add_torrent(AddTorrent::from_bytes(list_only.torrent_bytes), Some(add_opts)) => res,
        };
        let (torrent_id, handle) = match added {
            Ok(AddTorrentResponse::Added(id, handle)) | Ok(AddTorrentResponse::AlreadyManaged(id, handle)) => {
                (id, handle)
            }
            Ok(AddTorrentResponse::ListOnly(_)) => return Err(DownloadError::TorrentFailed),
            Err(err) => return Err(map_rqbit_error(&err)),
        };

        // Always remove the torrent from the session before returning so sharing stops immediately.
        let result = if *stop.borrow() {
            Ok(TorrentOutcome::Stopped)
        } else {
            self.wait_for_completion(&handle, stop, callbacks).await
        };

        let _ = session.delete(TorrentIdOrHash::Id(torrent_id), false).await;
        result
    }

    #[allow(clippy::too_many_arguments)]
    async fn resolve_metadata(
        &self,
        session: &Arc<Session>,
        sanitized_magnet: &str,
        files_root_str: &str,
        resume: &Path,
        filtered_trackers: &[String],
        filtered_peers: &[SocketAddr],
        stop: &mut watch::Receiver<bool>,
        callbacks: &TorrentCallbacks,
    ) -> Result<Option<librqbit::ListOnlyResponse>, DownloadError> {
        if let Ok(bytes) = std::fs::read(resume) {
            if !bytes.is_empty() {
                let opts = AddTorrentOptions {
                    list_only: true,
                    output_folder: Some(files_root_str.to_string()),
                    disable_trackers: true,
                    ..AddTorrentOptions::default()
                };
                if let Ok(AddTorrentResponse::ListOnly(resp)) =
                    session.add_torrent(AddTorrent::from_bytes(bytes), Some(opts)).await
                {
                    return Ok(Some(resp));
                }
            }
        }

        (callbacks.progress)(0, None, 0);
        let opts = AddTorrentOptions {
            list_only: true,
            output_folder: Some(files_root_str.to_string()),
            disable_trackers: filtered_trackers.is_empty(),
            initial_peers: (!filtered_peers.is_empty()).then_some(filtered_peers.to_vec()),
            peer_limit: Some(MOST_CONNECTIONS),
            ..AddTorrentOptions::default()
        };
        let resolved = tokio::select! {
            biased;
            _ = http::until_stopped(stop) => return Ok(None),
            res = session.add_torrent(AddTorrent::from_url(sanitized_magnet), Some(opts)) => res,
        };
        match resolved {
            Ok(AddTorrentResponse::ListOnly(resp)) => Ok(Some(resp)),
            Ok(_) => Err(DownloadError::TorrentFailed),
            Err(err) => {
                if *stop.borrow() {
                    Ok(None)
                } else {
                    Err(map_rqbit_error(&err))
                }
            }
        }
    }

    async fn wait_for_completion(
        &self,
        handle: &Arc<ManagedTorrent>,
        stop: &mut watch::Receiver<bool>,
        callbacks: &TorrentCallbacks,
    ) -> Result<TorrentOutcome, DownloadError> {
        loop {
            if *stop.borrow() {
                return Ok(TorrentOutcome::Stopped);
            }
            let stats = handle.stats();
            if matches!(stats.state, TorrentStatsState::Error) {
                let msg = stats.error.unwrap_or_default();
                return Err(map_error_message(&msg));
            }
            if stats.finished {
                (callbacks.progress)(stats.total_bytes, Some(stats.total_bytes), 0);
                return Ok(TorrentOutcome::Done);
            }
            if !matches!(stats.state, TorrentStatsState::Initializing { .. }) {
                let peers = stats.live.as_ref().map_or(0, |l| l.snapshot.peer_stats.live as usize);
                (callbacks.progress)(stats.progress_bytes, Some(stats.total_bytes), peers);
            }
            tokio::select! {
                biased;
                _ = http::until_stopped(stop) => return Ok(TorrentOutcome::Stopped),
                _ = tokio::time::sleep(self.poll_interval) => {}
            }
        }
    }
}

impl TorrentDownloader for RqbitDownloader {
    fn download<'a>(
        &'a self,
        magnet: &'a str,
        folder: &'a Path,
        stop: watch::Receiver<bool>,
        callbacks: TorrentCallbacks,
    ) -> Pin<Box<dyn Future<Output = Result<TorrentOutcome, DownloadError>> + Send + 'a>> {
        Box::pin(self.run_download(magnet, folder, stop, callbacks))
    }

    fn is_online(&self) -> bool {
        self.online.load(Ordering::Acquire)
    }
}

fn write_blocklist_file() -> Result<(String, PathBuf), DownloadError> {
    let dir = std::env::temp_dir();
    let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_nanos());
    let path = dir.join(format!("chaya-bt-blocklist-{}-{stamp}.txt", std::process::id()));
    std::fs::write(&path, privacy::blocklist_contents()).map_err(|e| DownloadError::from_io(&e))?;
    let url = Url::from_file_path(&path).map_err(|_| DownloadError::CantWrite)?.to_string();
    Ok((url, path))
}

fn write_resume_bytes(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let tmp = path.with_extension("new");
    std::fs::write(&tmp, bytes)?;
    if let Err(err) = std::fs::rename(&tmp, path) {
        let _ = std::fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(())
}

fn map_rqbit_error(err: &impl std::fmt::Display) -> DownloadError {
    map_error_message(&format!("{err:#}"))
}

fn map_error_message(msg: &str) -> DownloadError {
    let lower = msg.to_ascii_lowercase();
    if lower.contains("no space left") || lower.contains("disk full") || lower.contains("not enough space") {
        return DownloadError::StorageFull;
    }
    if lower.contains("path traversal") {
        return DownloadError::UnsafeTorrent;
    }
    if lower.contains("not a valid magnet") || lower.contains("infohash") {
        return DownloadError::InvalidTorrent;
    }
    DownloadError::TorrentFailed
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn session_options_enforce_all_privacy_and_rate_guardrails() {
        let prod = RqbitDownloader::new(true);
        assert!(!prod.is_online(), "session must be lazy and offline before first torrent");

        let opts = prod.build_session_options(Some("file:///tmp/blocklist.txt".into()));
        assert!(opts.disable_local_service_discovery, "LSD must be disabled");
        assert!(opts.dht.is_some(), "DHT should be enabled in production");
        assert!(opts.dht.as_ref().unwrap().persistence.is_none(), "DHT persistence should be off");
        assert!(opts.persistence.is_none(), "session persistence should be off");
        assert_eq!(opts.ratelimits.upload_bps, NonZeroU32::new(100 * 1024), "upload cap must be 100 KiB/s");
        assert_eq!(opts.peer_limit, Some(100));
        assert_eq!(opts.blocklist_url.as_deref(), Some("file:///tmp/blocklist.txt"));
        let listen = opts.listen.expect("listener options should be configured");
        assert!(!listen.enable_upnp_port_forwarding, "UPnP port forwarding must be disabled");
        assert_eq!(listen.listen_addr.port(), 0, "must bind a random free port");
        let client = opts.client_name_and_version.expect("client name must be overridden");
        assert!(!client.to_ascii_lowercase().contains("chaya"), "client name must not mention Chaya: {client}");
        assert!(!client.to_ascii_lowercase().contains("rqbit"), "client name must not mention rqbit: {client}");
        assert!(opts.peer_id.is_some(), "neutral peer_id must be explicitly set");

        let local = RqbitDownloader::local_only();
        let local_opts = local.build_session_options(None);
        assert!(local_opts.dht.is_none(), "local test mode must disable DHT");
        assert!(local_opts.disable_local_service_discovery, "local test mode must disable LSD");
        assert_eq!(local_opts.listen.unwrap().listen_addr.ip(), std::net::IpAddr::V4(Ipv4Addr::LOCALHOST));
    }

    #[tokio::test]
    async fn local_peer_downloads_magnet_and_shuts_down_session_immediately() {
        let seeder_dir = tempfile::tempdir().unwrap();
        let payload_dir = seeder_dir.path().join("seed");
        std::fs::create_dir_all(&payload_dir).unwrap();
        let expected = b"hello from local torrent peer! ".repeat(512);
        std::fs::write(payload_dir.join("greeting.txt"), &expected).unwrap();

        let seeder = Session::new_with_opts(
            seeder_dir.path().to_path_buf(),
            SessionOptions {
                dht: None,
                disable_local_service_discovery: true,
                persistence: None,
                listen: Some(ListenerOptions {
                    mode: ListenerMode::TcpOnly,
                    listen_addr: SocketAddr::from((Ipv4Addr::LOCALHOST, 0)),
                    enable_upnp_port_forwarding: false,
                    ipv4_only: true,
                    ..ListenerOptions::default()
                }),
                ipv4_only: true,
                ..SessionOptions::default()
            },
        )
        .await
        .unwrap();

        let (created, _handle) =
            seeder.create_and_serve_torrent(&payload_dir.join("greeting.txt"), Default::default()).await.unwrap();
        let seeder_addr = seeder.listen_addr().expect("seeder must have a listen address");
        let hash_hex = created.info_hash().as_string();
        let magnet = format!(
            "magnet:?xt=urn:btih:{hash_hex}&dn=greeting.txt&ws=https://blocked.example/webseed&x.pe={seeder_addr}"
        );

        let downloader = RqbitDownloader::local_only();
        assert!(!downloader.is_online());

        let work_dir = tempfile::tempdir().unwrap();
        let (_stop_tx, stop_rx) = watch::channel(false);
        let found_name = Arc::new(std::sync::Mutex::new(String::new()));
        let found_name_cb = found_name.clone();
        let expected_len = expected.len() as u64;
        let outcome = downloader
            .download(
                &magnet,
                work_dir.path(),
                stop_rx,
                TorrentCallbacks {
                    found: Box::new(move |name, total, _here| {
                        *found_name_cb.lock().unwrap() = name.to_string();
                        assert_eq!(total, expected_len);
                        Ok(())
                    }),
                    progress: Box::new(|_, _, _| {}),
                },
            )
            .await
            .unwrap();

        assert_eq!(outcome, TorrentOutcome::Done);
        assert!(!downloader.is_online(), "session must shut down immediately once the last torrent completes");
        assert_eq!(*found_name.lock().unwrap(), "greeting.txt");
        let downloaded = std::fs::read(files_dir(work_dir.path()).join("greeting.txt")).unwrap();
        assert_eq!(downloaded, expected);
        assert!(resume_file(work_dir.path()).is_file(), "resume metadata should be persisted");

        seeder.stop().await;
    }

    #[tokio::test]
    async fn cancelling_while_finding_metadata_stops_promptly_and_closes_session() {
        let downloader = RqbitDownloader::local_only();
        let work_dir = tempfile::tempdir().unwrap();
        let (stop_tx, stop_rx) = watch::channel(false);

        // Bind a TCP listener that accepts and holds the connection without replying, so metadata fetch waits.
        let silent = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let silent_addr = silent.local_addr().unwrap();
        let (accepted_tx, accepted_rx) = tokio::sync::oneshot::channel();
        let server = tokio::spawn(async move {
            if let Ok((_stream, _)) = silent.accept().await {
                let _ = accepted_tx.send(());
                // Hold connection open until cancelled.
                std::future::pending::<()>().await;
            }
        });

        let magnet =
            format!("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Waiting&x.pe={silent_addr}");
        let dl_fut = downloader.download(
            &magnet,
            work_dir.path(),
            stop_rx,
            TorrentCallbacks { found: Box::new(|_, _, _| Ok(())), progress: Box::new(|_, _, _| {}) },
        );
        tokio::pin!(dl_fut);

        // Wait deterministically until the peer connection is established, then trigger stop.
        tokio::select! {
            _ = accepted_rx => {
                assert!(downloader.is_online(), "session should be online while finding metadata");
                let _ = stop_tx.send(true);
            }
            res = &mut dl_fut => panic!("download returned unexpectedly before stop: {res:?}"),
        }

        let outcome = dl_fut.await.unwrap();
        assert_eq!(outcome, TorrentOutcome::Stopped);
        assert!(!downloader.is_online(), "session must close immediately after cancel during metadata fetch");
        server.abort();
    }
}

//! Embedded BitTorrent engine (`librqbit`) with Android-equivalent privacy and safety guardrails:
//!
//! - Lazy session: starts on the first active torrent and shuts down when the last one stops.
//! - Privacy: UPnP, NAT-PMP, LSD, and HTTP web seeds (`ws=`) are disabled; peer ID and client string are neutral
//!   and never name Chaya; loopback, RFC 1918, link-local, CGNAT, and IPv6 local addresses are blocked for peers
//!   and filtered for trackers; global upload rate is capped at 100 KiB/s; sharing stops immediately on finish,
//!   pause, cancel, delete, and app close.
//! - Safety: every torrent file path is validated against traversal, absolute paths, Windows drive letters,
//!   reserved device names, and symlinks before any file is written.

pub mod engine;
pub mod files;
pub mod link;
pub mod privacy;

pub use engine::{RqbitDownloader, TorrentCallbacks, TorrentDownloader, TorrentOutcome};

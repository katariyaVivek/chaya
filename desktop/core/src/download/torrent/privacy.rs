//! Privacy and network guardrails for `librqbit`, matching Android's `LibtorrentDownloader.kt`:
//!
//! - Blocks unspecified, loopback, RFC 1918 private, link-local, CGNAT, IPv6 ULA, IPv6 link-local, and
//!   IPv4-mapped IPv6 non-public addresses for peers (via `SessionOptions::blocklist_url`) and trackers
//!   (including hostnames that resolve to non-public addresses).
//! - Generates a neutral random peer ID and neutral client string that never name Chaya.
//! - Caps global upload speed at 100 KiB/s and peer connections at 100.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use librqbit::dht::Id20;
use url::Url;

/// Global upload rate limit matching Android's `LibtorrentDownloader.UPLOAD_BYTES_A_SECOND` (100 KiB/s).
pub const UPLOAD_BYTES_A_SECOND: u32 = 100 * 1024;

/// Maximum peer connections per torrent matching Android's `LibtorrentDownloader.MOST_CONNECTIONS`.
pub const MOST_CONNECTIONS: usize = 100;

/// Neutral client name sent in tracker `User-Agent` and BEP-10 extended handshakes; never names Chaya.
pub const NEUTRAL_CLIENT_NAME: &str = "BitTorrent";

/// Non-public IPv4 ranges blocked in production (matching `LibtorrentDownloader.NON_PUBLIC_IPV4_RANGES`).
const NON_PUBLIC_IPV4_RANGES: [(&str, &str, &str); 7] = [
    ("unspecified4", "0.0.0.0", "0.255.255.255"),
    ("rfc1918_10", "10.0.0.0", "10.255.255.255"),
    ("cgnat", "100.64.0.0", "100.127.255.255"),
    ("loopback4", "127.0.0.0", "127.255.255.255"),
    ("linklocal4", "169.254.0.0", "169.254.255.255"),
    ("rfc1918_172", "172.16.0.0", "172.31.255.255"),
    ("rfc1918_192", "192.168.0.0", "192.168.255.255"),
];

/// Non-public IPv6 ranges blocked in production (matching `LibtorrentDownloader.NON_PUBLIC_IPV6_RANGES`).
const NON_PUBLIC_IPV6_RANGES: [(&str, &str, &str); 4] = [
    ("unspecified6", "::", "::"),
    ("loopback6", "::1", "::1"),
    ("ula6", "fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"),
    ("linklocal6", "fe80::", "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff"),
];

/// Whether `ip` falls in any non-public range (unspecified, loopback, RFC 1918, CGNAT, link-local, IPv6 ULA,
/// IPv6 link-local, or IPv4-mapped IPv6 equivalents).
pub fn is_non_public_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_non_public_ipv4(v4),
        IpAddr::V6(v6) => is_non_public_ipv6(v6),
    }
}

fn is_non_public_ipv4(v4: Ipv4Addr) -> bool {
    let [a, b, _, _] = v4.octets();
    a == 0
        || a == 10
        || (a == 100 && (64..=127).contains(&b))
        || a == 127
        || (a == 169 && b == 254)
        || (a == 172 && (16..=31).contains(&b))
        || (a == 192 && b == 168)
}

fn is_non_public_ipv6(v6: Ipv6Addr) -> bool {
    if v6.is_unspecified() || v6.is_loopback() {
        return true;
    }
    if let Some(mapped) = v6.to_ipv4_mapped() {
        return is_non_public_ipv4(mapped);
    }
    let seg0 = v6.segments()[0];
    // fc00::/7 (unique-local) or fe80::/10 (link-local).
    (seg0 & 0xfe00) == 0xfc00 || (seg0 & 0xffc0) == 0xfe80
}

/// P2P blocklist text in `librqbit::ip_ranges` format (`name:start-end`), blocking every non-public IPv4, IPv6,
/// and IPv4-mapped IPv6 range. Passed to `SessionOptions::blocklist_url` via a `file://` URL.
pub fn blocklist_contents() -> String {
    let mut out = String::new();
    for (name, start, end) in NON_PUBLIC_IPV4_RANGES {
        out.push_str(&format!("{name}:{start}-{end}\n"));
    }
    for (name, start, end) in NON_PUBLIC_IPV6_RANGES {
        out.push_str(&format!("{name}:{start}-{end}\n"));
    }
    for (name, start, end) in NON_PUBLIC_IPV4_RANGES {
        out.push_str(&format!("mapped_{name}:::ffff:{start}-::ffff:{end}\n"));
    }
    out
}

/// Filters initial peers from a magnet link (`x.pe=`), dropping non-public addresses when `open_internet` is true.
pub fn filter_peers(peers: &[SocketAddr], open_internet: bool) -> Vec<SocketAddr> {
    if !open_internet {
        return peers.to_vec();
    }
    peers.iter().copied().filter(|addr| !is_non_public_ip(addr.ip())).collect()
}

/// Filters tracker URLs from a magnet link. When `open_internet` is true:
/// - Only `http`, `https`, and `udp` schemes are permitted.
/// - IP literals in non-public ranges are refused.
/// - Hostnames are resolved via DNS and refused if resolution fails or any resolved address is non-public.
pub async fn filter_trackers(trackers: &[String], open_internet: bool) -> Vec<String> {
    let mut kept = Vec::new();
    for raw in trackers {
        let Ok(url) = Url::parse(raw) else { continue };
        if !matches!(url.scheme(), "http" | "https" | "udp") {
            continue;
        }
        if !open_internet {
            kept.push(raw.clone());
            continue;
        }
        if tracker_host_is_public(&url).await {
            kept.push(raw.clone());
        }
    }
    kept
}

async fn tracker_host_is_public(url: &Url) -> bool {
    let Some(host) = url.host() else {
        return false;
    };
    match host {
        url::Host::Ipv4(v4) => !is_non_public_ipv4(v4),
        url::Host::Ipv6(v6) => !is_non_public_ipv6(v6),
        url::Host::Domain(domain) => {
            let port = url.port_or_known_default().unwrap_or(80);
            let Ok(addrs) = tokio::net::lookup_host((domain, port)).await else {
                return false;
            };
            let mut saw_any = false;
            for addr in addrs {
                saw_any = true;
                if is_non_public_ip(addr.ip()) {
                    return false;
                }
            }
            saw_any
        }
    }
}

/// Generates a random 20-byte neutral peer ID that contains no client prefix or version (neither Chaya nor rqbit).
pub fn neutral_peer_id() -> Id20 {
    let mut bytes = [0u8; 20];
    fill_random(&mut bytes);
    // Avoid accidentally starting with '-' (Azureus-style client prefix like "-CH" or "-rQ").
    if bytes[0] == b'-' {
        bytes[0] = b'0';
    }
    Id20::new(bytes)
}

fn fill_random(dest: &mut [u8]) {
    use std::collections::hash_map::RandomState;
    use std::hash::{BuildHasher, Hasher};
    let mut offset = 0;
    while offset < dest.len() {
        let mut hasher = RandomState::new().build_hasher();
        hasher.write_usize(offset);
        let chunk = hasher.finish().to_ne_bytes();
        let take = chunk.len().min(dest.len() - offset);
        dest[offset..offset + take].copy_from_slice(&chunk[..take]);
        offset += take;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn non_public_ip_matches_android_filter_ranges() {
        let blocked = [
            "0.0.0.0",
            "0.1.2.3",
            "10.0.0.1",
            "10.255.255.255",
            "100.64.0.1",
            "100.127.255.254",
            "127.0.0.1",
            "127.255.255.254",
            "169.254.1.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.255.254",
            "::",
            "::1",
            "fc00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "febf::1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.1",
            "::ffff:10.0.0.5",
            "::ffff:100.64.0.1",
        ];
        for ip in blocked {
            let parsed: IpAddr = ip.parse().unwrap();
            assert!(is_non_public_ip(parsed), "{ip} should be blocked");
        }

        let allowed = [
            "1.1.1.1",
            "8.8.8.8",
            "100.63.255.255",
            "100.128.0.0",
            "172.15.255.255",
            "172.32.0.0",
            "192.167.255.255",
            "192.169.0.1",
            "2606:4700:4700::1111",
            "::ffff:8.8.8.8",
        ];
        for ip in allowed {
            let parsed: IpAddr = ip.parse().unwrap();
            assert!(!is_non_public_ip(parsed), "{ip} should be allowed");
        }
    }

    #[tokio::test]
    async fn generated_blocklist_loads_in_librqbit_and_blocks_all_non_public_ips() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("blocklist.txt");
        std::fs::write(&path, blocklist_contents()).unwrap();
        let url = Url::from_file_path(&path).unwrap().to_string();

        let session = librqbit::Session::new_with_opts(
            dir.path().to_path_buf(),
            librqbit::SessionOptions {
                dht: None,
                disable_local_service_discovery: true,
                persistence: None,
                listen: None,
                blocklist_url: Some(url),
                ..librqbit::SessionOptions::default()
            },
        )
        .await
        .unwrap();
        let ranges = &session.blocklist;
        assert!(ranges.len() >= 18, "expected IPv4, IPv6, and IPv4-mapped ranges, got {}", ranges.len());

        for ip in [
            "0.0.0.1",
            "10.0.0.1",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.1.1",
            "172.16.0.1",
            "192.168.1.1",
            "::",
            "::1",
            "fc00::1",
            "fdff::1",
            "fe80::1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.1",
        ] {
            let parsed: IpAddr = ip.parse().unwrap();
            assert!(ranges.has(parsed), "librqbit blocklist must block {ip}");
        }
        for ip in ["1.1.1.1", "8.8.8.8", "2606:4700:4700::1111"] {
            let parsed: IpAddr = ip.parse().unwrap();
            assert!(!ranges.has(parsed), "librqbit blocklist must allow {ip}");
        }
        session.stop().await;
    }

    #[tokio::test]
    async fn filter_trackers_refuses_non_public_literals_localhost_and_bad_schemes() {
        let candidates = vec![
            "http://127.0.0.1:6969/announce".to_string(),
            "http://10.0.0.1:6969/announce".to_string(),
            "udp://192.168.1.1:6969/announce".to_string(),
            "http://100.64.0.1:6969/announce".to_string(),
            "http://169.254.169.254/latest/meta-data".to_string(),
            "http://[::1]:6969/announce".to_string(),
            "http://[fd00::1]:6969/announce".to_string(),
            "http://localhost:6969/announce".to_string(),
            "file:///etc/passwd".to_string(),
            "http://8.8.8.8:6969/announce".to_string(),
            "udp://1.1.1.1:6969/announce".to_string(),
        ];
        let kept = filter_trackers(&candidates, true).await;
        assert_eq!(kept, vec!["http://8.8.8.8:6969/announce", "udp://1.1.1.1:6969/announce"]);

        // In local test mode (`open_internet = false`), loopback trackers are allowed, but non-tracker schemes are not.
        let local_kept =
            filter_trackers(&["http://127.0.0.1:6969/announce".to_string(), "file:///etc/passwd".to_string()], false)
                .await;
        assert_eq!(local_kept, vec!["http://127.0.0.1:6969/announce"]);
    }

    #[test]
    fn neutral_identity_never_names_chaya_or_rqbit() {
        assert!(!NEUTRAL_CLIENT_NAME.to_ascii_lowercase().contains("chaya"));
        assert!(!NEUTRAL_CLIENT_NAME.to_ascii_lowercase().contains("rqbit"));
        for _ in 0..16 {
            let id = neutral_peer_id();
            assert_ne!(id.0[0], b'-');
            let text = String::from_utf8_lossy(&id.0).to_ascii_lowercase();
            assert!(!text.contains("chaya"));
            assert!(!text.contains("rqbit"));
        }
    }
}

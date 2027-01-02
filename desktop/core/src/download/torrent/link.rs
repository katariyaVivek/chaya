//! Magnet link parsing and sanitization, matching Android's `TorrentLink.kt`.

use std::net::SocketAddr;

const SCHEME: &str = "magnet:?";
const BASE32: &[u8; 32] = b"abcdefghijklmnopqrstuvwxyz234567";

/// Whether `address` is a `magnet:?` link with a valid BitTorrent v1 (`btih`) or v2 (`btmh`) info hash.
pub fn is_one(address: &str) -> bool {
    starts_with_scheme(address) && id_of(address).is_some()
}

/// The first valid `magnet:?` link in `text` (as copied or shared), or `None` if there is none.
pub fn in_text(text: &str) -> Option<&str> {
    let bytes = text.as_bytes();
    let mut i = 0;
    while i + SCHEME.len() <= bytes.len() {
        if starts_with_scheme(&text[i..]) {
            let rest = &text[i..];
            let end = rest.find(char::is_whitespace).unwrap_or(rest.len());
            let candidate = &rest[..end];
            if is_one(candidate) {
                return Some(candidate);
            }
            i += SCHEME.len();
        } else {
            i += text[i..].chars().next().map_or(1, char::len_utf8);
        }
    }
    None
}

/// Canonical lowercase hex info hash of `address`, normalizing Base32 v1 info hashes to 40-char hex so two links
/// for the same torrent deduplicate regardless of encoding. Returns `None` for non-magnet or invalid links.
pub fn id_of(address: &str) -> Option<String> {
    if !starts_with_scheme(address) {
        return None;
    }
    let query = &address[SCHEME.len()..];
    for param in query.split('&') {
        let Some((key, value)) = param.split_once('=') else { continue };
        if !key.eq_ignore_ascii_case("xt") {
            continue;
        }
        let decoded = percent_decode(value);
        let lower = decoded.to_ascii_lowercase();
        if let Some(hash) = lower.strip_prefix("urn:btih:") {
            if let Some(hex) = normalize_btih(hash) {
                return Some(hex);
            }
        } else if let Some(hash) = lower.strip_prefix("urn:btmh:") {
            if is_valid_btmh(hash) {
                return Some(hash.to_string());
            }
        }
    }
    None
}

/// The display name (`dn=`) carried by `address`, or `None` when absent or blank.
pub fn name_in(address: &str) -> Option<String> {
    if !starts_with_scheme(address) {
        return None;
    }
    let query = &address[SCHEME.len()..];
    for param in query.split('&') {
        let Some((key, value)) = param.split_once('=') else { continue };
        if key.eq_ignore_ascii_case("dn") {
            let decoded = percent_decode(&value.replace('+', " "));
            let trimmed = decoded.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

/// Extracts all tracker URLs (`tr=`) from a magnet link.
pub fn extract_trackers(address: &str) -> Vec<String> {
    if !starts_with_scheme(address) {
        return Vec::new();
    }
    let query = &address[SCHEME.len()..];
    let mut trackers = Vec::new();
    for param in query.split('&') {
        let Some((key, value)) = param.split_once('=') else { continue };
        if key.eq_ignore_ascii_case("tr") {
            let decoded = percent_decode(&value.replace('+', " "));
            let trimmed = decoded.trim();
            if !trimmed.is_empty() {
                trackers.push(trimmed.to_string());
            }
        }
    }
    trackers
}

/// Extracts all explicit peer socket addresses (`x.pe=`) from a magnet link.
pub fn extract_initial_peers(address: &str) -> Vec<SocketAddr> {
    if !starts_with_scheme(address) {
        return Vec::new();
    }
    let query = &address[SCHEME.len()..];
    let mut peers = Vec::new();
    for param in query.split('&') {
        let Some((key, value)) = param.split_once('=') else { continue };
        if key.eq_ignore_ascii_case("x.pe") {
            let decoded = percent_decode(value);
            if let Ok(addr) = decoded.trim().parse::<SocketAddr>() {
                peers.push(addr);
            }
        }
    }
    peers
}

/// Rebuilds `address` with all HTTP web seeds (`ws=`, `as=`), untrusted trackers (`tr=`), and untrusted peers
/// (`x.pe=`) stripped, keeping `xt=` and `dn=` plus only the validated `allowed_trackers`.
///
/// Note: `allowed_peers` are passed separately via `AddTorrentOptions::initial_peers` rather than serialized into
/// the magnet URI, because `librqbit` reads initial peers from `AddTorrentOptions::initial_peers`.
pub fn sanitize_magnet(address: &str, allowed_trackers: &[String]) -> Option<String> {
    if !is_one(address) {
        return None;
    }
    let query = &address[SCHEME.len()..];
    let mut params: Vec<String> = Vec::new();
    for param in query.split('&') {
        let Some((key, _value)) = param.split_once('=') else { continue };
        // Keep only exact-topic (`xt`) and display-name (`dn`); strip `ws` (web seeds), `as` (acceptable sources),
        // `tr` (replaced below with validated trackers), `x.pe` (passed separately after IP filtering), and unknown
        // parameters that could carry external URLs.
        if key.eq_ignore_ascii_case("xt") || key.eq_ignore_ascii_case("dn") {
            params.push(param.to_string());
        }
    }
    for tracker in allowed_trackers {
        params.push(format!("tr={}", percent_encode_param(tracker)));
    }
    Some(format!("{SCHEME}{}", params.join("&")))
}

fn starts_with_scheme(s: &str) -> bool {
    s.len() >= SCHEME.len() && s.is_char_boundary(SCHEME.len()) && s[..SCHEME.len()].eq_ignore_ascii_case(SCHEME)
}

fn normalize_btih(hash: &str) -> Option<String> {
    if hash.len() == 40 && hash.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Some(hash.to_ascii_lowercase());
    }
    if hash.len() == 32 {
        return base32_to_hex(hash);
    }
    None
}

fn is_valid_btmh(hash: &str) -> bool {
    // BEP 52 multihash: 2-byte prefix (1220 for SHA-256) + 64 hex chars = 68 hex chars, or general even hex >= 40.
    hash.len() >= 40 && hash.len().is_multiple_of(2) && hash.bytes().all(|b| b.is_ascii_hexdigit())
}

fn base32_to_hex(input: &str) -> Option<String> {
    let bytes = input.as_bytes();
    if bytes.len() != 32 {
        return None;
    }
    let mut out = String::with_capacity(40);
    for chunk in bytes.as_chunks::<8>().0 {
        let mut bits: u64 = 0;
        for &b in chunk {
            let lower = b.to_ascii_lowercase();
            let pos = BASE32.iter().position(|&c| c == lower)?;
            bits = (bits << 5) | (pos as u64);
        }
        out.push_str(&format!("{bits:010x}"));
    }
    Some(out)
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn percent_encode_param(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for &b in input.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const HEX_HASH: &str = "0123456789abcdef0123456789abcdef01234567";
    // Base32 encoding of 0123456789abcdef0123456789abcdef01234567
    const BASE32_HASH: &str = "AERUKZ4JVPG66AJDIVTYTK6N54ASGRLH";

    #[test]
    fn parses_v1_hex_and_base32_to_the_same_info_hash() {
        let hex_link = format!("magnet:?xt=urn:btih:{HEX_HASH}&dn=Ubuntu+ISO");
        let b32_link = format!("MAGNET:?xt=urn:btih:{BASE32_HASH}&dn=Ubuntu");
        assert!(is_one(&hex_link));
        assert!(is_one(&b32_link));
        assert_eq!(id_of(&hex_link), Some(HEX_HASH.to_string()));
        assert_eq!(id_of(&b32_link), Some(HEX_HASH.to_string()));
        assert_eq!(name_in(&hex_link), Some("Ubuntu ISO".to_string()));
    }

    #[test]
    fn parses_v2_btmh_info_hash() {
        let v2 = "1220cafebabecafebabecafebabecafebabecafebabecafebabecafebabecafebabe";
        let link = format!("magnet:?xt=urn:btmh:{v2}&dn=Sample%20File");
        assert!(is_one(&link));
        assert_eq!(id_of(&link), Some(v2.to_string()));
        assert_eq!(name_in(&link), Some("Sample File".to_string()));
    }

    #[test]
    fn rejects_invalid_or_non_magnet_links() {
        assert!(!is_one("https://example.com/file.torrent"));
        assert!(!is_one("magnet:?dn=NoHash"));
        assert!(!is_one("magnet:?xt=urn:btih:tooshort"));
        assert!(!is_one("magnet:?xt=urn:btih:zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"));
        assert_eq!(id_of("magnet:?xt=urn:btih:invalid"), None);
    }

    #[test]
    fn finds_magnet_link_in_surrounding_text() {
        let magnet = format!("magnet:?xt=urn:btih:{HEX_HASH}&dn=Test");
        let text = format!("Grab it here: {magnet} right now");
        assert_eq!(in_text(&text), Some(magnet.as_str()));
        assert_eq!(in_text("no magnet here"), None);
    }

    #[test]
    fn sanitize_magnet_strips_web_seeds_and_untrusted_trackers_and_peers() {
        let raw = format!(
            "magnet:?xt=urn:btih:{HEX_HASH}&dn=My+File&ws=https://evil.example/seed&as=https://evil.example/alt\
             &tr=http://127.0.0.1:6969/announce&x.pe=192.168.1.5:6881"
        );
        let sanitized = sanitize_magnet(&raw, &["https://tracker.example/announce".to_string()]).unwrap();
        assert!(!sanitized.contains("ws="), "web seed must be stripped: {sanitized}");
        assert!(!sanitized.contains("as="), "acceptable source must be stripped: {sanitized}");
        assert!(!sanitized.contains("127.0.0.1"), "untrusted tracker must be stripped: {sanitized}");
        assert!(!sanitized.contains("x.pe="), "raw x.pe must be stripped: {sanitized}");
        assert!(sanitized.contains(&format!("xt=urn:btih:{HEX_HASH}")));
        assert!(sanitized.contains("dn=My+File"));
        assert_eq!(extract_trackers(&sanitized), vec!["https://tracker.example/announce"]);
    }

    #[test]
    fn extracts_trackers_and_initial_peers() {
        let raw = format!(
            "magnet:?xt=urn:btih:{HEX_HASH}&tr=udp%3A%2F%2Ftracker.example%3A80%2Fannounce\
             &x.pe=127.0.0.1:6881&x.pe=[::1]:6882&x.pe=not-a-peer"
        );
        assert_eq!(extract_trackers(&raw), vec!["udp://tracker.example:80/announce"]);
        assert_eq!(extract_initial_peers(&raw), vec!["127.0.0.1:6881".parse().unwrap(), "[::1]:6882".parse().unwrap()]);
    }
}

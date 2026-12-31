//! Telling what a pasted link is: one video or post on a supported site, an account whose posts
//! can be saved together, some other web address, or not a link at all.
//!
//! Ported from the Android app's `PlatformMatcher` and `ProfileMatcher`
//! (`app/src/main/java/com/chaya/app/platform/`), with the same test table, so both apps agree on
//! which links count.

use serde::{Deserialize, Serialize};
use url::Url;

/// The sites Chaya can fetch a video or post from when given a link to it.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Platform {
    YouTube,
    Instagram,
    TikTok,
    /// X, formerly Twitter.
    X,
    Pinterest,
    /// Any other http(s) site supported by yt-dlp; its normalized hostname lives on `MediaLink::host`.
    Other,
}

impl Platform {
    pub fn display_name(self) -> &'static str {
        match self {
            Platform::YouTube => "YouTube",
            Platform::Instagram => "Instagram",
            Platform::TikTok => "TikTok",
            Platform::X => "X",
            Platform::Pinterest => "Pinterest",
            Platform::Other => "Other",
        }
    }
}

/// A link to one video or post. `url` is the link as given (trimmed); `id` names the item on its site.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct MediaLink {
    pub platform: Platform,
    pub id: String,
    pub url: String,
    /// Normalized lowercase hostname (without leading `www.`) for `Platform::Other`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host: Option<String>,
}

impl MediaLink {
    /// The site name shown in the UI: a known platform's brand name, or the normalized hostname for `Platform::Other`.
    pub fn site_name(&self) -> &str {
        if self.platform == Platform::Other {
            if let Some(host) = self.host.as_deref().filter(|h| !h.is_empty()) {
                return host;
            }
        }
        self.platform.display_name()
    }

    /// What a lookup is finding. An Instagram post or a tweet may hold only pictures, so for those
    /// it is the post, and a Pinterest pin is a pin; a reel, a YouTube video or a TikTok is a video.
    pub fn looking_for(&self) -> &'static str {
        match self.platform {
            Platform::X => "post",
            Platform::Pinterest => "pin",
            Platform::Instagram if self.id.split('/').next() == Some("p") => "post",
            _ => "video",
        }
    }
}

/// An account on Instagram or X, whose posts can be saved together as one ZIP.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct AccountLink {
    pub platform: Platform,
    pub username: String,
    pub url: String,
}

/// What kind of YouTube collection a `PlaylistLink` points to.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlaylistKind {
    Playlist,
    Channel,
    WatchPlaylist,
}

/// A YouTube playlist, channel, or watch link that also names a playlist (`list=`).
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct PlaylistLink {
    pub platform: Platform,
    pub kind: PlaylistKind,
    pub id: String,
    pub url: String,
    /// The single video's id when `kind` is `PlaylistKind::WatchPlaylist`; `None` otherwise.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub video_id: Option<String>,
}

/// What a pasted piece of text is, for the address bar.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
pub enum Link {
    Media {
        #[serde(flatten)]
        link: MediaLink,
        #[serde(rename = "site")]
        site: &'static str,
        #[serde(rename = "lookingFor")]
        looking_for: &'static str,
    },
    Account {
        #[serde(flatten)]
        link: AccountLink,
        site: &'static str,
    },
    /// An http(s) address on some other site, or a page on a supported site that is neither.
    Web { url: String },
    /// Words, or anything else that is not an http(s) address.
    Text { text: String },
}

/// Recognises `input` as the address bar would.
pub fn recognise(input: &str) -> Link {
    let text = input.trim();
    if let Some(link) = match_media(text) {
        let site = link.platform.display_name();
        let looking_for = link.looking_for();
        return Link::Media { link, site, looking_for };
    }
    if let Some(link) = match_account(text) {
        let site = link.platform.display_name();
        return Link::Account { link, site };
    }
    match parse_http(text) {
        Some(_) => Link::Web { url: text.to_string() },
        None => Link::Text { text: text.to_string() },
    }
}

const YOUTUBE_HOSTS: &[&str] = &["youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com"];
const YOUTUBE_CHANNEL_PREFIXES: &[&str] = &["channel", "c", "user"];
const YOUTUBE_CHANNEL_TABS: &[&str] = &["videos", "shorts", "streams", "featured"];
const TIKTOK_HOSTS: &[&str] = &["tiktok.com", "www.tiktok.com", "m.tiktok.com", "vm.tiktok.com", "vt.tiktok.com"];
const INSTAGRAM_HOSTS: &[&str] = &["instagram.com", "www.instagram.com", "m.instagram.com"];
const X_HOSTS: &[&str] =
    &["twitter.com", "www.twitter.com", "mobile.twitter.com", "x.com", "www.x.com", "mobile.x.com", "t.co"];

/// Recognises a link to a single video or post. Profile pages, search pages and other sites are `None`.
pub fn match_media(input: &str) -> Option<MediaLink> {
    let url = input.trim();
    let parsed = parse_http(url)?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    let parts = segments(&parsed);
    let found = |platform, id: &str| Some(MediaLink { platform, id: id.to_string(), url: url.to_string(), host: None });

    if YOUTUBE_HOSTS.contains(&host.as_str()) || host.ends_with(".youtube.com") || host == "youtu.be" {
        if host == "youtu.be" {
            return parts.first().and_then(|id| found(Platform::YouTube, id));
        }
        if let Some(id) = query_param(&parsed, "v") {
            return found(Platform::YouTube, id);
        }
        if parts.len() >= 2 && matches!(parts[0], "shorts" | "embed" | "live") {
            return found(Platform::YouTube, parts[1]);
        }
        return None;
    }
    if TIKTOK_HOSTS.contains(&host.as_str()) {
        if let Some(i) = parts.iter().position(|p| *p == "video") {
            if let Some(id) = parts.get(i + 1) {
                return found(Platform::TikTok, id);
            }
        }
        if parts.len() >= 2 && parts[0] == "t" {
            return found(Platform::TikTok, parts[1]);
        }
        if host == "vm.tiktok.com" || host == "vt.tiktok.com" {
            return parts.first().and_then(|id| found(Platform::TikTok, id));
        }
        return None;
    }
    if INSTAGRAM_HOSTS.contains(&host.as_str()) {
        if parts.first() == Some(&"share") {
            if parts.len() == 2 && !matches!(parts[1], "p" | "reel" | "reels" | "tv") {
                let id = format!("share/{}", parts[1]);
                return found(Platform::Instagram, &id);
            }
            if parts.len() >= 3 && matches!(parts[1], "p" | "reel" | "reels" | "tv") {
                let id = parts[1..3].join("/");
                return found(Platform::Instagram, &id);
            }
            return None;
        }
        if parts.len() >= 2 && matches!(parts[0], "p" | "reel" | "reels" | "tv" | "stories") {
            let id = parts.iter().take(3).copied().collect::<Vec<_>>().join("/");
            return found(Platform::Instagram, &id);
        }
        if parts.len() >= 3 && matches!(parts[1], "p" | "reel" | "reels" | "tv") {
            let id = parts[1..3].join("/");
            return found(Platform::Instagram, &id);
        }
        return None;
    }
    if X_HOSTS.contains(&host.as_str()) {
        if host == "t.co" {
            return parts.first().and_then(|id| found(Platform::X, id));
        }
        if let Some(i) = parts.iter().position(|p| *p == "status") {
            if let Some(id) = parts.get(i + 1) {
                return found(Platform::X, id);
            }
        }
        return None;
    }
    if is_pinterest_host(&host) {
        if host == "pin.it" {
            return parts.first().and_then(|id| found(Platform::Pinterest, id));
        }
        // "/pin/123/", or "/pin/some-title--123/" as newer links have it.
        if parts.len() >= 2 && parts[0] == "pin" {
            let id = parts[1].rsplit("--").next().unwrap_or(parts[1]);
            return found(Platform::Pinterest, id);
        }
        return None;
    }
    None
}

/// Whether `host` (already lowercase) belongs to one of the five fast-matched sites.
pub(crate) fn is_known_site_host(host: &str) -> bool {
    YOUTUBE_HOSTS.contains(&host)
        || host.ends_with(".youtube.com")
        || host == "youtu.be"
        || TIKTOK_HOSTS.contains(&host)
        || INSTAGRAM_HOSTS.contains(&host)
        || X_HOSTS.contains(&host)
        || is_pinterest_host(host)
}

/// Normalizes a hostname for display: lowercase, without a leading `www.`.
pub fn normalize_host(host: &str) -> String {
    let lower = host.to_ascii_lowercase();
    lower.strip_prefix("www.").unwrap_or(&lower).to_string()
}

/// Recognises a link to one video or post on the five known sites, or any other valid `http`/`https` URL as
/// `Platform::Other` carrying its normalized hostname. Non-media pages on the five known sites (such as channels,
/// profiles, or home pages) still return `None`.
pub fn match_any_media(input: &str) -> Option<MediaLink> {
    if let Some(link) = match_media(input) {
        return Some(link);
    }
    let url = input.trim();
    let parsed = parse_http(url)?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    if is_known_site_host(&host) {
        return None;
    }
    Some(MediaLink {
        platform: Platform::Other,
        id: url.to_string(),
        url: url.to_string(),
        host: Some(normalize_host(&host)),
    })
}

/// Recognises a YouTube playlist (`/playlist?list=...`), channel (`/@handle`, `/channel/...`, `/c/...`, `/user/...`),
/// or watch link that also carries `list=`. Kept separate from `match_media` and `match_any_media` so single-video
/// matching stays unchanged.
pub fn match_playlist(input: &str) -> Option<PlaylistLink> {
    let url = input.trim();
    let parsed = parse_http(url)?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    let parts = segments(&parsed);

    if host == "youtu.be" {
        let video_id = *parts.first()?;
        let list_id = query_param(&parsed, "list")?;
        return Some(PlaylistLink {
            platform: Platform::YouTube,
            kind: PlaylistKind::WatchPlaylist,
            id: list_id.to_string(),
            url: url.to_string(),
            video_id: Some(video_id.to_string()),
        });
    }
    if !YOUTUBE_HOSTS.contains(&host.as_str()) && !host.ends_with(".youtube.com") {
        return None;
    }

    let list_id = query_param(&parsed, "list");
    if parts.len() == 1 && parts[0] == "playlist" {
        return list_id.map(|id| PlaylistLink {
            platform: Platform::YouTube,
            kind: PlaylistKind::Playlist,
            id: id.to_string(),
            url: url.to_string(),
            video_id: None,
        });
    }
    if let (Some(video_id), Some(list_id)) = (query_param(&parsed, "v"), list_id) {
        return Some(PlaylistLink {
            platform: Platform::YouTube,
            kind: PlaylistKind::WatchPlaylist,
            id: list_id.to_string(),
            url: url.to_string(),
            video_id: Some(video_id.to_string()),
        });
    }
    let first = *parts.first()?;
    if first.starts_with('@') && first.len() > 1 {
        if parts.len() == 1 || (parts.len() == 2 && YOUTUBE_CHANNEL_TABS.contains(&parts[1])) {
            return Some(PlaylistLink {
                platform: Platform::YouTube,
                kind: PlaylistKind::Channel,
                id: first.to_string(),
                url: url.to_string(),
                video_id: None,
            });
        }
        return None;
    }
    if parts.len() >= 2
        && YOUTUBE_CHANNEL_PREFIXES.contains(&first)
        && (parts.len() == 2 || (parts.len() == 3 && YOUTUBE_CHANNEL_TABS.contains(&parts[2])))
    {
        return Some(PlaylistLink {
            platform: Platform::YouTube,
            kind: PlaylistKind::Channel,
            id: format!("{first}/{}", parts[1]),
            url: url.to_string(),
            video_id: None,
        });
    }
    None
}

/// pinterest.com, its country sites (pinterest.co.uk, de.pinterest.com, pinterest.com.au...), and pin.it short
/// links: the phone's `(?:[a-z0-9-]+\.)*pinterest\.(?:com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})|pin\.it`.
pub(crate) fn is_pinterest_host(host: &str) -> bool {
    if host == "pin.it" {
        return true;
    }
    let labels: Vec<&str> = host.split('.').collect();
    let Some(at) = labels.iter().rposition(|l| *l == "pinterest") else { return false };
    let label = |l: &str| !l.is_empty() && l.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-');
    let country = |l: &str| l.len() == 2 && l.chars().all(|c| c.is_ascii_lowercase());
    labels[..at].iter().all(|l| label(l))
        && match labels[at + 1..] {
            ["com"] => true,
            [code] => country(code),
            ["co" | "com", code] => country(code),
            _ => false,
        }
}

const ACCOUNT_INSTAGRAM_HOSTS: &[&str] = &["instagram.com", "www.instagram.com", "m.instagram.com"];
const ACCOUNT_X_HOSTS: &[&str] =
    &["x.com", "www.x.com", "twitter.com", "www.twitter.com", "mobile.twitter.com", "mobile.x.com"];
const INSTAGRAM_PAGES: &[&str] = &[
    "p",
    "reel",
    "reels",
    "tv",
    "stories",
    "share",
    "explore",
    "accounts",
    "direct",
    "about",
    "developer",
    "legal",
    "web",
    "challenge",
    "emails",
    "privacy",
    "terms",
    "session",
    "oauth",
    "directory",
];
const X_PAGES: &[&str] = &[
    "home",
    "explore",
    "notifications",
    "messages",
    "i",
    "settings",
    "search",
    "compose",
    "login",
    "logout",
    "signup",
    "tos",
    "privacy",
    "hashtag",
    "intent",
    "share",
    "jobs",
    "download",
    "account",
];
const INSTAGRAM_TABS: &[&str] = &["posts", "reels", "tagged"];
const X_TABS: &[&str] = &["media", "with_replies", "highlights", "likes", "photo"];

/// Recognises a link to an account on Instagram or X: instagram.com/someone, x.com/someone, or their
/// posts and media pages. A post, a reel or any of the sites' own pages is not an account.
pub fn match_account(input: &str) -> Option<AccountLink> {
    let url = input.trim();
    let parsed = parse_http(url)?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    let parts = segments(&parsed);
    let name = *parts.first()?;
    if parts.len() > 2 {
        return None;
    }
    let tab = parts.get(1).copied();
    let lower = name.to_ascii_lowercase();
    let platform = if ACCOUNT_INSTAGRAM_HOSTS.contains(&host.as_str())
        && !INSTAGRAM_PAGES.contains(&lower.as_str())
        && tab.is_none_or(|t| INSTAGRAM_TABS.contains(&t))
    {
        Platform::Instagram
    } else if ACCOUNT_X_HOSTS.contains(&host.as_str())
        && !X_PAGES.contains(&lower.as_str())
        && tab.is_none_or(|t| X_TABS.contains(&t))
    {
        Platform::X
    } else {
        return None;
    };
    if !is_username(platform, name) {
        return None;
    }
    Some(AccountLink { platform, username: name.to_string(), url: url.to_string() })
}

fn is_username(platform: Platform, name: &str) -> bool {
    let ok = |max: usize, extra: &[char]| {
        (1..=max).contains(&name.len()) && name.chars().all(|c| c.is_ascii_alphanumeric() || extra.contains(&c))
    };
    match platform {
        Platform::Instagram => ok(30, &['.', '_']) && !name.starts_with('.') && !name.ends_with('.'),
        Platform::X => ok(15, &['_']),
        _ => false,
    }
}

fn parse_http(text: &str) -> Option<Url> {
    let url = Url::parse(text).ok()?;
    matches!(url.scheme(), "http" | "https").then_some(url)
}

/// The path's non-empty segments, still percent-encoded, like Java's `URI.rawPath`.
fn segments(url: &Url) -> Vec<&str> {
    url.path().split('/').filter(|s| !s.is_empty()).collect()
}

/// The first non-empty value of `name` in the query, still percent-encoded.
fn query_param<'a>(url: &'a Url, name: &str) -> Option<&'a str> {
    url.query()?
        .split('&')
        .map(|pair| pair.split_once('=').unwrap_or((pair, "")))
        .find(|(key, value)| *key == name && !value.is_empty())
        .map(|(_, value)| value)
}

#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use super::*;

    const FIXTURE: &str = include_str!("../tests/fixtures/links.json");
    const PARITY_FIXTURE: &str = include_str!("../tests/fixtures/links-parity.json");

    #[derive(Deserialize)]
    struct Fixture {
        media: Vec<MediaCase>,
        not_media: Vec<String>,
        match_any_other: Vec<OtherCase>,
        not_match_any: Vec<String>,
    }

    #[derive(Deserialize)]
    struct ParityFixture {
        media: Vec<MediaCase>,
        not_media: Vec<String>,
        match_any_other: Vec<OtherCase>,
        not_match_any: Vec<String>,
        accounts: Vec<AccountCase>,
        not_accounts: Vec<String>,
        recognise_web: Vec<WebCase>,
        recognise_text: Vec<TextCase>,
        playlists: Vec<PlaylistCase>,
        not_playlists: Vec<String>,
    }

    #[derive(Deserialize)]
    struct PlaylistCase {
        url: String,
        platform: String,
        kind: String,
        id: String,
        video_id: Option<String>,
        expected_url: Option<String>,
    }

    #[derive(Deserialize)]
    struct MediaCase {
        url: String,
        platform: String,
        id: String,
        expected_url: Option<String>,
        looking_for: Option<String>,
    }

    #[derive(Deserialize)]
    struct OtherCase {
        url: String,
        host: String,
        expected_url: Option<String>,
    }

    #[derive(Deserialize)]
    struct AccountCase {
        url: String,
        platform: String,
        username: String,
        expected_url: Option<String>,
    }

    #[derive(Deserialize)]
    struct WebCase {
        url: String,
        expected_url: String,
    }

    #[derive(Deserialize)]
    struct TextCase {
        input: String,
        expected_text: String,
    }

    fn parse_platform(name: &str) -> Platform {
        match name {
            "youtube" => Platform::YouTube,
            "instagram" => Platform::Instagram,
            "tiktok" => Platform::TikTok,
            "x" => Platform::X,
            "pinterest" => Platform::Pinterest,
            other => panic!("unknown platform in links.json: {other}"),
        }
    }

    #[test]
    fn shared_fixture_links_match() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();

        for case in &fixture.media {
            let link = match_media(&case.url).unwrap_or_else(|| panic!("{} did not match", case.url));
            assert_eq!(link.platform, parse_platform(&case.platform), "platform of {}", case.url);
            assert_eq!(link.id, case.id, "id of {}", case.url);
            if let Some(expected_url) = &case.expected_url {
                assert_eq!(&link.url, expected_url, "url of {}", case.url);
            }
            if let Some(looking_for) = &case.looking_for {
                assert_eq!(link.looking_for(), looking_for, "looking_for of {}", case.url);
            }
            assert_eq!(match_any_media(&case.url), Some(link), "match_any_media of {}", case.url);
        }

        for url in &fixture.not_media {
            assert_eq!(match_media(url), None, "match_media({url})");
        }

        for case in &fixture.match_any_other {
            let link = match_any_media(&case.url).unwrap_or_else(|| panic!("{} did not match_any", case.url));
            assert_eq!(link.platform, Platform::Other, "platform of {}", case.url);
            assert_eq!(link.host.as_deref(), Some(case.host.as_str()), "host of {}", case.url);
            assert_eq!(link.site_name(), case.host, "site_name of {}", case.url);
            assert_eq!(link.url, case.url, "url of {}", case.url);
            assert_eq!(match_media(&case.url), None, "match_media({}) should be None", case.url);
        }

        for url in &fixture.not_match_any {
            assert_eq!(match_any_media(url), None, "match_any_media({url})");
        }
    }

    #[test]
    fn pinterest_profile_is_not_an_account() {
        // A board or a profile on Pinterest is a web page, not an account Chaya saves.
        assert_eq!(match_account("https://www.pinterest.com/someone/"), None);
    }

    #[test]
    fn account_pages_on_instagram_and_x_are_recognised() {
        assert_eq!(
            match_account("https://www.instagram.com/some.one_1/"),
            Some(AccountLink {
                platform: Platform::Instagram,
                username: "some.one_1".into(),
                url: "https://www.instagram.com/some.one_1/".into(),
            })
        );
        assert_eq!(match_account("https://instagram.com/someone/posts").unwrap().username, "someone");
        assert_eq!(match_account("https://x.com/Some_One").unwrap().platform, Platform::X);
        assert_eq!(match_account("https://twitter.com/Some_One/media").unwrap().username, "Some_One");
        assert_eq!(match_account("https://mobile.x.com/someone").unwrap().platform, Platform::X);
        assert_eq!(match_account("https://mobile.x.com/someone").unwrap().username, "someone");
        assert_eq!(match_account("https://www.instagram.com/someone/").unwrap().platform, Platform::Instagram);
        assert_eq!(match_account("https://www.instagram.com/someone/reels/").unwrap().username, "someone");
    }

    #[test]
    fn posts_reels_and_the_sites_own_pages_are_not_accounts() {
        for url in [
            "https://www.instagram.com/p/Cabc123/",
            "https://www.instagram.com/reel/Cabc/",
            "https://www.instagram.com/explore/",
            "https://www.instagram.com/accounts/login/",
            "https://x.com/someone/status/123",
            "https://x.com/home",
            "https://x.com/i/flow/login",
            "https://x.com/",
            "https://www.youtube.com/@someone",
            "https://x.com/name_that_is_far_too_long",
            "ftp://x.com/someone",
            "https://www.instagram.com/.dotted/",
        ] {
            assert_eq!(match_account(url), None, "{url}");
        }
    }

    #[test]
    fn the_address_bar_tells_media_accounts_pages_and_words_apart() {
        assert!(matches!(recognise("https://youtu.be/abc"), Link::Media { site: "YouTube", .. }));
        assert!(matches!(recognise("https://x.com/someone"), Link::Account { site: "X", .. }));
        assert!(matches!(recognise("https://mobile.x.com/someone"), Link::Account { site: "X", .. }));
        assert!(matches!(
            recognise("https://www.instagram.com/someone/reels/"),
            Link::Account { site: "Instagram", .. }
        ));
        assert!(matches!(
            recognise("https://mobile.x.com/user/status/987654321?s=20"),
            Link::Media { site: "X", looking_for: "post", .. }
        ));
        assert!(matches!(
            recognise("https://www.instagram.com/some.one_1/p/Cabc123/"),
            Link::Media { site: "Instagram", looking_for: "post", .. }
        ));
        assert!(matches!(
            recognise("https://www.instagram.com/some.one_1/reel/Cdef456/"),
            Link::Media { site: "Instagram", looking_for: "video", .. }
        ));
        assert_eq!(recognise(" https://example.com/page "), Link::Web { url: "https://example.com/page".into() });
        assert_eq!(recognise("monsoon timelapse"), Link::Text { text: "monsoon timelapse".into() });
        assert_eq!(recognise("ftp://example.com"), Link::Text { text: "ftp://example.com".into() });
    }

    #[test]
    fn the_window_receives_a_flat_object_with_a_kind() {
        let json = serde_json::to_value(recognise("https://www.instagram.com/p/Cabc123/")).unwrap();
        assert_eq!(
            json,
            serde_json::json!({
                "kind": "media",
                "platform": "instagram",
                "id": "p/Cabc123",
                "url": "https://www.instagram.com/p/Cabc123/",
                "site": "Instagram",
                "lookingFor": "post",
            })
        );
        let json = serde_json::to_value(recognise("https://x.com/someone")).unwrap();
        assert_eq!(json["kind"], "account");
        assert_eq!(json["username"], "someone");
        assert_eq!(json["platform"], "x");
    }

    #[test]
    fn shared_parity_fixture_matches() {
        let fixture: ParityFixture = serde_json::from_str(PARITY_FIXTURE).unwrap();

        for case in &fixture.media {
            let expected_platform = parse_platform(&case.platform);
            let expected_url = case.expected_url.as_deref().unwrap_or(&case.url);
            let link = match_media(&case.url).unwrap_or_else(|| panic!("{} did not match", case.url));
            assert_eq!(link.platform, expected_platform, "platform of {}", case.url);
            assert_eq!(link.id, case.id, "id of {}", case.url);
            assert_eq!(link.url, expected_url, "url of {}", case.url);
            if let Some(looking_for) = &case.looking_for {
                assert_eq!(link.looking_for(), looking_for, "looking_for of {}", case.url);
            }
            assert_eq!(match_any_media(&case.url), Some(link.clone()), "match_any_media of {}", case.url);
            assert_eq!(
                recognise(&case.url),
                Link::Media { site: link.platform.display_name(), looking_for: link.looking_for(), link },
                "recognise of {}",
                case.url
            );
        }

        for url in &fixture.not_media {
            assert_eq!(match_media(url), None, "match_media({url})");
        }

        for case in &fixture.match_any_other {
            let expected_url = case.expected_url.as_deref().unwrap_or(&case.url);
            let link = match_any_media(&case.url).unwrap_or_else(|| panic!("{} did not match_any", case.url));
            assert_eq!(link.platform, Platform::Other, "platform of {}", case.url);
            assert_eq!(link.host.as_deref(), Some(case.host.as_str()), "host of {}", case.url);
            assert_eq!(link.site_name(), case.host, "site_name of {}", case.url);
            assert_eq!(link.url, expected_url, "url of {}", case.url);
            assert_eq!(match_media(&case.url), None, "match_media({}) should be None", case.url);
            assert_eq!(recognise(&case.url), Link::Web { url: expected_url.to_string() }, "recognise of {}", case.url);
        }

        for url in &fixture.not_match_any {
            assert_eq!(match_any_media(url), None, "match_any_media({url})");
        }

        for case in &fixture.accounts {
            let expected_platform = parse_platform(&case.platform);
            let expected_url = case.expected_url.as_deref().unwrap_or(&case.url);
            let account = match_account(&case.url).unwrap_or_else(|| panic!("{} did not match account", case.url));
            assert_eq!(account.platform, expected_platform, "platform of {}", case.url);
            assert_eq!(account.username, case.username, "username of {}", case.url);
            assert_eq!(account.url, expected_url, "url of {}", case.url);
            assert_eq!(
                recognise(&case.url),
                Link::Account { site: account.platform.display_name(), link: account },
                "recognise of {}",
                case.url
            );
        }

        for url in &fixture.not_accounts {
            assert_eq!(match_account(url), None, "match_account({url})");
        }

        for case in &fixture.recognise_web {
            assert_eq!(recognise(&case.url), Link::Web { url: case.expected_url.clone() }, "recognise({})", case.url);
        }

        for case in &fixture.recognise_text {
            assert_eq!(
                recognise(&case.input),
                Link::Text { text: case.expected_text.clone() },
                "recognise({})",
                case.input
            );
        }

        for case in &fixture.playlists {
            let expected_platform = parse_platform(&case.platform);
            let expected_kind = match case.kind.as_str() {
                "playlist" => PlaylistKind::Playlist,
                "channel" => PlaylistKind::Channel,
                "watch_playlist" => PlaylistKind::WatchPlaylist,
                other => panic!("unknown playlist kind in links-parity.json: {other}"),
            };
            let expected_url = case.expected_url.as_deref().unwrap_or(&case.url);
            let link = match_playlist(&case.url).unwrap_or_else(|| panic!("{} did not match playlist", case.url));
            assert_eq!(link.platform, expected_platform, "platform of {}", case.url);
            assert_eq!(link.kind, expected_kind, "kind of {}", case.url);
            assert_eq!(link.id, case.id, "id of {}", case.url);
            assert_eq!(link.video_id, case.video_id, "video_id of {}", case.url);
            assert_eq!(link.url, expected_url, "url of {}", case.url);

            match expected_kind {
                PlaylistKind::Playlist | PlaylistKind::Channel => {
                    assert_eq!(match_media(&case.url), None, "match_media({}) must stay None", case.url);
                    assert_eq!(match_any_media(&case.url), None, "match_any_media({}) must stay None", case.url);
                    assert_eq!(
                        recognise(&case.url),
                        Link::Web { url: expected_url.to_string() },
                        "recognise({}) must stay Web",
                        case.url
                    );
                }
                PlaylistKind::WatchPlaylist => {
                    let single =
                        match_media(&case.url).unwrap_or_else(|| panic!("match_media({}) must stay Some", case.url));
                    assert_eq!(Some(single.id.as_str()), case.video_id.as_deref(), "single video id of {}", case.url);
                    assert_eq!(match_any_media(&case.url), Some(single.clone()), "match_any_media({})", case.url);
                    assert_eq!(
                        recognise(&case.url),
                        Link::Media {
                            site: single.platform.display_name(),
                            looking_for: single.looking_for(),
                            link: single
                        },
                        "recognise({}) must stay Media",
                        case.url
                    );
                }
            }
        }

        for url in &fixture.not_playlists {
            assert_eq!(match_playlist(url), None, "match_playlist({url})");
        }
    }
}

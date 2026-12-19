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

/// pinterest.com, its country sites (pinterest.co.uk, de.pinterest.com, pinterest.com.au...), and pin.it short
/// links: the phone's `(?:[a-z0-9-]+\.)*pinterest\.(?:com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})|pin\.it`.
pub(crate) fn is_pinterest_host(host: &str) -> bool {
    if host == "pin.it" {
        return true;
    }
    let labels: Vec<&str> = host.split('.').collect();
    let Some(at) = labels.iter().position(|l| *l == "pinterest") else { return false };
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
    use super::*;

    fn assert_media(url: &str, platform: Platform, id: &str) {
        let link = match_media(url).unwrap_or_else(|| panic!("{url} did not match"));
        assert_eq!(link.platform, platform, "platform of {url}");
        assert_eq!(link.id, id, "id of {url}");
    }

    #[test]
    fn links_from_the_android_table_match() {
        assert_media("https://www.youtube.com/watch?v=dQw4w9WgXcQ", Platform::YouTube, "dQw4w9WgXcQ");
        assert_media("https://youtu.be/dQw4w9WgXcQ", Platform::YouTube, "dQw4w9WgXcQ");
        assert_media("https://youtube.com/shorts/abc123", Platform::YouTube, "abc123");
        assert_media("https://music.youtube.com/watch?v=music123", Platform::YouTube, "music123");
        assert_media(
            "https://www.tiktok.com/@creator/video/7390123456789012345",
            Platform::TikTok,
            "7390123456789012345",
        );
        assert_media("https://vm.tiktok.com/ZMabc123/", Platform::TikTok, "ZMabc123");
        assert_media("https://www.tiktok.com/t/ZPabc123/", Platform::TikTok, "ZPabc123");
        assert_media("https://www.instagram.com/p/Cabc123/", Platform::Instagram, "p/Cabc123");
        assert_media("https://www.instagram.com/reel/Cdef456/", Platform::Instagram, "reel/Cdef456");
        assert_media(
            "https://www.instagram.com/stories/account/123456789/",
            Platform::Instagram,
            "stories/account/123456789",
        );
        assert_media("https://twitter.com/user/status/1234567890", Platform::X, "1234567890");
        assert_media("https://x.com/user/status/1234567890", Platform::X, "1234567890");
        assert_media("https://t.co/abc123", Platform::X, "abc123");
    }

    #[test]
    fn pins_match_on_every_pinterest_site_and_as_short_links() {
        assert_media("https://www.pinterest.com/pin/664281013778109217/", Platform::Pinterest, "664281013778109217");
        assert_media("https://pinterest.com/pin/1084663891475263837", Platform::Pinterest, "1084663891475263837");
        assert_media("https://www.pinterest.co.uk/pin/123/sent/?invite_code=abc", Platform::Pinterest, "123");
        assert_media("https://de.pinterest.com/pin/456/", Platform::Pinterest, "456");
        assert_media("https://www.pinterest.com.au/pin/789/", Platform::Pinterest, "789");
        assert_media("https://www.pinterest.fr/pin/42/", Platform::Pinterest, "42");
        assert_media(
            "https://pinterest.com/pin/blue-lagoon-nails-video--2885187256207927",
            Platform::Pinterest,
            "2885187256207927",
        );
        assert_media("https://pin.it/4aBcDeF", Platform::Pinterest, "4aBcDeF");
        assert_eq!(match_media("https://www.pinterest.com/pin/123/").unwrap().looking_for(), "pin");
    }

    #[test]
    fn pinterests_other_pages_and_look_alike_sites_do_not_match() {
        for url in [
            "https://www.pinterest.com/",
            "https://www.pinterest.com/someone/recipes/",
            "https://www.pinterest.com/search/pins/?q=cats",
            "https://notpinterest.com/pin/123/",
            "https://pinterest.com.evil.example/pin/123/",
            "https://pinterest.example/pin/123/",
            "https://pin.it/",
        ] {
            assert_eq!(match_media(url), None, "{url}");
        }
        // A board or a profile on Pinterest is a web page, not an account Chaya saves.
        assert_eq!(match_account("https://www.pinterest.com/someone/"), None);
    }

    #[test]
    fn other_link_shapes_people_share_also_match() {
        assert_media("https://m.youtube.com/watch?v=abc123&t=42s", Platform::YouTube, "abc123");
        assert_media("https://www.youtube.com/live/liveid99", Platform::YouTube, "liveid99");
        assert_media("https://www.youtube.com/embed/embedid1", Platform::YouTube, "embedid1");
        assert_media("https://www.youtube.com/watch?feature=share&v=late123", Platform::YouTube, "late123");
        assert_media("https://www.instagram.com/reels/Creel789/", Platform::Instagram, "reels/Creel789");
        assert_media("https://mobile.twitter.com/user/status/987654321?s=20", Platform::X, "987654321");
        assert_media("https://vt.tiktok.com/ZSabc/", Platform::TikTok, "ZSabc");
    }

    #[test]
    fn hosts_are_matched_ignoring_case_and_surrounding_spaces() {
        assert_media("  HTTPS://WWW.YOUTUBE.COM/watch?v=Case1  ", Platform::YouTube, "Case1");
    }

    #[test]
    fn the_link_is_kept_as_given_apart_from_trimming() {
        let link = match_media("  https://youtu.be/abc123?si=xyz  ").unwrap();
        assert_eq!(link.url, "https://youtu.be/abc123?si=xyz");
    }

    #[test]
    fn pages_that_are_not_a_single_video_do_not_match() {
        for url in [
            "https://www.youtube.com/",
            "https://www.youtube.com/@creator",
            "https://www.youtube.com/results?search_query=cats",
            "https://www.instagram.com/someone/",
            "https://www.tiktok.com/@creator",
            "https://x.com/home",
        ] {
            assert_eq!(match_media(url), None, "{url}");
        }
    }

    #[test]
    fn unsupported_and_malformed_links_do_not_match() {
        for url in [
            "https://example.com/watch?v=123",
            "not-a-url",
            "",
            "ftp://youtube.com/watch?v=abc",
            "https://notyoutube.com/watch?v=abc",
            "https://youtube.com.evil.example/watch?v=abc",
        ] {
            assert_eq!(match_media(url), None, "{url}");
        }
    }

    #[test]
    fn a_post_may_hold_only_pictures_so_its_lookup_is_for_the_post() {
        let looking_for = |url| match_media(url).unwrap().looking_for();
        assert_eq!(looking_for("https://www.instagram.com/p/DAbc123/"), "post");
        assert_eq!(looking_for("https://x.com/someone/status/123"), "post");
        assert_eq!(looking_for("https://www.instagram.com/reel/DAbc123/"), "video");
        assert_eq!(looking_for("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), "video");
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
    fn match_any_media_recognises_other_yt_dlp_sites_with_normalized_host() {
        for (url, expected_host) in [
            ("https://vimeo.com/123456789", "vimeo.com"),
            ("https://www.twitch.tv/videos/123456789", "twitch.tv"),
            ("https://www.reddit.com/r/videos/comments/abc/title/", "reddit.com"),
            ("https://soundcloud.com/artist/track", "soundcloud.com"),
            ("https://www.bilibili.com/video/BV1xx411c7mD", "bilibili.com"),
        ] {
            let link = match_any_media(url).unwrap_or_else(|| panic!("{url} did not match"));
            assert_eq!(link.platform, Platform::Other);
            assert_eq!(link.host.as_deref(), Some(expected_host));
            assert_eq!(link.site_name(), expected_host);
            assert_eq!(link.url, url);
            // Passive five-site matcher stays None for non-five-site URLs.
            assert_eq!(match_media(url), None);
        }
        // Known-site non-media pages still return None.
        assert_eq!(match_any_media("https://www.youtube.com/@creator"), None);
        assert_eq!(match_any_media("https://x.com/home"), None);
        assert_eq!(match_any_media("https://mobile.x.com/home"), None);
        assert_eq!(match_any_media("https://mobile.x.com/someone"), None);
        assert_eq!(match_any_media("https://www.instagram.com/someone/"), None);
        assert_eq!(match_any_media("https://www.instagram.com/someone/reels/"), None);
        assert_eq!(match_any_media("not-a-url"), None);
        assert_eq!(match_any_media("ftp://vimeo.com/123"), None);
    }

    #[test]
    fn mobile_x_status_and_username_prefixed_instagram_links_match() {
        let mobile_x = "https://mobile.x.com/user/status/987654321?s=20";
        assert_media(mobile_x, Platform::X, "987654321");
        assert_eq!(match_any_media(mobile_x), match_media(mobile_x));
        assert_eq!(match_media(mobile_x).unwrap().looking_for(), "post");
        assert!(matches!(recognise(mobile_x), Link::Media { site: "X", looking_for: "post", .. }));

        let ig_post = "https://www.instagram.com/some.one_1/p/Cabc123/";
        let ig_reel = "https://www.instagram.com/some.one_1/reel/Cdef456/";
        let ig_reels = "https://m.instagram.com/some.one_1/reels/Creel789/";
        let ig_tv = "https://instagram.com/some.one_1/tv/Ctv012/";
        assert_media(ig_post, Platform::Instagram, "p/Cabc123");
        assert_media(ig_reel, Platform::Instagram, "reel/Cdef456");
        assert_media(ig_reels, Platform::Instagram, "reels/Creel789");
        assert_media(ig_tv, Platform::Instagram, "tv/Ctv012");
        assert_eq!(match_any_media(ig_post), match_media(ig_post));
        assert_eq!(match_any_media(ig_reel), match_media(ig_reel));
        assert_eq!(match_media(ig_post).unwrap().looking_for(), "post");
        assert_eq!(match_media(ig_reel).unwrap().looking_for(), "video");
        assert_eq!(match_media(ig_reels).unwrap().looking_for(), "video");
        assert_eq!(match_media(ig_tv).unwrap().looking_for(), "video");
        assert!(matches!(recognise(ig_post), Link::Media { site: "Instagram", looking_for: "post", .. }));
        assert!(matches!(recognise(ig_reel), Link::Media { site: "Instagram", looking_for: "video", .. }));
        // Stories paths still keep their three-segment id even when the account name is a media keyword.
        assert_media("https://www.instagram.com/stories/p/123456789/", Platform::Instagram, "stories/p/123456789");
    }

    #[test]
    fn mobile_x_and_instagram_profile_pages_stay_out_of_media_matching() {
        for url in [
            "https://mobile.x.com/home",
            "https://mobile.x.com/someone",
            "https://www.instagram.com/someone/",
            "https://www.instagram.com/someone/reels/",
            "https://www.instagram.com/someone/posts/",
        ] {
            assert_eq!(match_media(url), None, "match_media({url})");
            assert_eq!(match_any_media(url), None, "match_any_media({url})");
        }
        assert_eq!(match_account("https://mobile.x.com/someone").unwrap().platform, Platform::X);
        assert_eq!(match_account("https://mobile.x.com/someone").unwrap().username, "someone");
        assert_eq!(match_account("https://www.instagram.com/someone/").unwrap().platform, Platform::Instagram);
        assert_eq!(match_account("https://www.instagram.com/someone/reels/").unwrap().username, "someone");
        assert!(matches!(recognise("https://mobile.x.com/someone"), Link::Account { site: "X", .. }));
        assert!(matches!(
            recognise("https://www.instagram.com/someone/reels/"),
            Link::Account { site: "Instagram", .. }
        ));
    }
}

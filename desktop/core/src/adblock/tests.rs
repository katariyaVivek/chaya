//! The phone's ad-blocking tests (`app/src/test/java/com/chaya/app/adblock`), ported: the rule syntax rule by
//! rule, the real lists, their weekly fetch against a local server, and the blocker the page asks.

use std::path::PathBuf;

use super::kind::{IMAGE, MEDIA, SCRIPT, STYLESHEET, SUBDOCUMENT, UNKNOWN};
use super::lists::{Lists, Source, MIN_RULES, RETRY_AFTER_SECS, UPDATE_EVERY_SECS};
use super::settings::Settings;
use super::*;
use crate::download::testserver::{Behaviour, TestServer};

/// Enough of the public suffix list for these tests: two labels, or three under co.uk.
fn sites(host: &str) -> String {
    let labels: Vec<&str> = host.split('.').collect();
    let keep = if host.ends_with(".co.uk") { 3 } else { 2 };
    labels[labels.len().saturating_sub(keep)..].join(".")
}

fn engine(rules: &[&str]) -> FilterEngine {
    let mut builder = Builder::new(sites);
    rules.iter().for_each(|r| builder.add(r));
    builder.build()
}

fn blocks(e: &FilterEngine, url: &str) -> bool {
    blocks_on(e, url, "https://news.example/article", UNKNOWN)
}

fn blocks_on(e: &FilterEngine, url: &str, page: &str, kind: u16) -> bool {
    e.should_block(url, kind, &e.page(page))
}

// ── Addresses ────────────────────────────────────────────────────────────────────────────────

#[test]
fn a_bare_host_rule_blocks_that_host_and_every_host_under_it_and_nothing_else() {
    let e = engine(&["||ads.example.com^"]);
    assert!(blocks(&e, "https://ads.example.com/banner.png"));
    assert!(blocks(&e, "https://cdn.ads.example.com/x.js?y=1"));
    assert!(blocks(&e, "http://ads.example.com:8080/"));
    assert!(blocks(&e, "https://ads.example.com"));
    assert!(!blocks(&e, "https://badads.example.com/"));
    assert!(!blocks(&e, "https://example.com/ads.example.com/"));
    assert!(!blocks(&e, "https://ads.example.com.evil.net/"));
}

#[test]
fn a_host_rule_with_a_path_matches_from_the_start_of_a_host_label() {
    let e = engine(&["||tracker.net/collect^"]);
    assert!(blocks(&e, "https://tracker.net/collect?id=1"));
    assert!(blocks(&e, "https://eu.tracker.net/collect"));
    assert!(!blocks(&e, "https://tracker.net/collector"));
    assert!(!blocks(&e, "https://mytracker.net/collect"));
}

#[test]
fn wildcards_separators_and_anchors() {
    let e = engine(&["/banner/*/ad_", "|https://pop.", "swf|", "&ad_type=^"]);
    assert!(blocks(&e, "https://site.example/banner/300x250/ad_1.png"));
    assert!(!blocks(&e, "https://site.example/banner/ad_1.png"));
    assert!(blocks(&e, "https://pop.example/"));
    assert!(!blocks(&e, "https://x.example/?u=https://pop.example/"));
    assert!(blocks(&e, "https://x.example/movie.swf"));
    assert!(!blocks(&e, "https://x.example/movie.swf?x"));
    assert!(blocks(&e, "https://x.example/?a=1&ad_type=&b"));
    assert!(blocks(&e, "https://x.example/?a=1&ad_type="), "a separator also matches the end");
}

#[test]
fn separators_and_wildcards_handle_non_ascii_punctuation_and_letters_consistently() {
    let e = engine(&["||example.com/ad^", "||example.com/ad^1", "||example.com/p*z^", "^ad^", "café^"]);

    assert!(blocks(&e, "https://example.com/ad§1"), "section sign is a separator");
    assert!(blocks(&e, "https://example.com/ad€1"), "euro sign is a separator");
    assert!(!blocks(&e, "https://example.com/adé1"), "accented letter is not a separator");
    assert!(blocks(&e, "https://example.com/p§é€z§"), "wildcard backtracks cleanly across multi-byte characters");
    assert!(!blocks(&e, "https://example.com/p§zée"), "wildcard does not treat accented letter as trailing separator");
    assert!(blocks(&e, "https://site.example/§ad€"), "leading separator matches non-ASCII punctuation");
    assert!(!blocks(&e, "https://site.example/éad§"), "leading separator does not match non-ASCII letter");
    assert!(blocks(&e, "https://site.example/café§1"), "non-ASCII literal followed by separator");
    assert!(!blocks(&e, "https://site.example/caféé"), "non-ASCII literal not followed by separator");
}

#[test]
fn rules_match_whatever_the_case_of_the_address_unless_they_ask_not_to() {
    let e = engine(&["/AdServer/*", "/TrackMe$match-case"]);
    assert!(blocks(&e, "https://x.example/adserver/a.js"));
    assert!(blocks(&e, "https://x.example/ADSERVER/a.js"));
    assert!(blocks(&e, "https://x.example/TrackMe"));
    assert!(!blocks(&e, "https://x.example/trackme"));
}

// ── Options ──────────────────────────────────────────────────────────────────────────────────

#[test]
fn third_party_rules_block_only_what_other_sites_send() {
    let e = engine(&["||cdn.widgets.example^$third-party", "||stats.example^$~third-party"]);
    assert!(blocks_on(&e, "https://cdn.widgets.example/w.js", "https://news.example/", UNKNOWN));
    assert!(!blocks_on(&e, "https://cdn.widgets.example/w.js", "https://www.widgets.example/", UNKNOWN));
    assert!(blocks_on(&e, "https://stats.example/p", "https://www.stats.example/", UNKNOWN));
    assert!(!blocks_on(&e, "https://stats.example/p", "https://news.example/", UNKNOWN));
}

#[test]
fn third_party_compares_registered_names_so_a_sites_own_subdomains_are_first_party() {
    let e = engine(&["||img.shop.co.uk^$third-party"]);
    assert!(!blocks_on(&e, "https://img.shop.co.uk/a.png", "https://www.shop.co.uk/", UNKNOWN));
    assert!(blocks_on(&e, "https://img.shop.co.uk/a.png", "https://www.other.co.uk/", UNKNOWN));
}

#[test]
fn domain_rules_apply_only_on_the_pages_they_name() {
    let e = engine(&["/sponsor.js$domain=news.example|~sport.news.example", "/promo.$domain=shop.*"]);
    assert!(blocks_on(&e, "https://cdn.example/sponsor.js", "https://www.news.example/", UNKNOWN));
    assert!(!blocks_on(&e, "https://cdn.example/sponsor.js", "https://sport.news.example/", UNKNOWN));
    assert!(!blocks_on(&e, "https://cdn.example/sponsor.js", "https://blog.example/", UNKNOWN));
    assert!(blocks_on(&e, "https://cdn.example/promo.png", "https://www.shop.co.uk/", UNKNOWN));
    assert!(blocks_on(&e, "https://cdn.example/promo.png", "https://shop.de/", UNKNOWN));
    assert!(!blocks_on(&e, "https://cdn.example/promo.png", "https://workshop.de/", UNKNOWN));
}

#[test]
fn a_rule_naming_kinds_of_request_never_matches_a_request_whose_kind_is_unknown() {
    let e = engine(&["/adframe.$subdocument", "/pixel.$~image", "/plain-ad."]);
    let page = "https://news.example/article";
    assert!(blocks_on(&e, "https://x.example/adframe.html", page, SUBDOCUMENT));
    assert!(!blocks_on(&e, "https://x.example/adframe.html", page, SCRIPT));
    assert!(!blocks_on(&e, "https://x.example/adframe.html", page, UNKNOWN));
    assert!(blocks_on(&e, "https://x.example/pixel.js", page, SCRIPT));
    assert!(!blocks_on(&e, "https://x.example/pixel.gif", page, IMAGE));
    assert!(!blocks_on(&e, "https://x.example/pixel.gif", page, UNKNOWN));
    assert!(blocks_on(&e, "https://x.example/plain-ad.css", page, STYLESHEET));
    assert!(blocks_on(&e, "https://x.example/plain-ad.css", page, UNKNOWN));
}

#[test]
fn exceptions_win_over_blocks_and_important_blocks_win_over_exceptions() {
    let e =
        engine(&["||ads.example^", "@@||ads.example/needed.js", "||track.example^$important", "@@||track.example^"]);
    assert!(blocks(&e, "https://ads.example/banner.js"));
    assert!(!blocks(&e, "https://ads.example/needed.js"));
    assert!(blocks(&e, "https://track.example/t.gif"));
}

#[test]
fn a_page_wide_exception_turns_everything_off_on_that_page_only() {
    let e = engine(&["||ads.example^", "##.ad-box", "@@||friendly.example^$document"]);
    assert!(!blocks_on(&e, "https://ads.example/a.js", "https://friendly.example/home", UNKNOWN));
    assert_eq!(e.page_css(&e.page("https://friendly.example/home")), "");
    assert!(blocks_on(&e, "https://ads.example/a.js", "https://other.example/", UNKNOWN));
}

#[test]
fn pop_up_rules_apply_to_new_windows_only() {
    let e = engine(&["||popads.example^$popup", "||both.example^$popup,third-party"]);
    let page = e.page("https://news.example/");
    assert!(!blocks(&e, "https://popads.example/go"));
    assert!(e.should_block_popup("https://popads.example/go", &page));
    assert!(e.should_block_popup("https://both.example/go", &page));
    assert!(!e.should_block_popup("https://other.example/", &page));
}

#[test]
fn rules_this_engine_cannot_apply_faithfully_are_skipped() {
    let e = engine(&[
        r"/^https?:\/\/[a-z]+\./", // a regular expression with no word to find it by, for every request
        "/adserver/",              // also read as one, as Adblock Plus reads it
        "||x.example^$csp=script-src 'none'", // rewrites a header
        "||y.example^$removeparam=utm", // rewrites the address
        "||z.example^$redirect-rule=noop.js", // only redirects when something else blocks
        "$third-party",            // would block every third-party request
        "news.example##+js(trusted-set, ads, {})", // only uBlock Origin's own lists may use it
        "news.example##+js(no-such-scriptlet)", // a scriptlet Chaya does not carry
        "##.ad:has-text(Sponsored)", // procedural, for every site (uBlock Origin applies those only where named)
        "news.example##.ad:shadow(.x)", // procedural, with an operator the page script does not run
    ]);
    assert!(!blocks(&e, "https://ads.example/"));
    assert!(!blocks(&e, "https://adserver.example/"));
    assert!(!blocks(&e, "https://x.example/"));
    assert!(!blocks(&e, "https://y.example/?utm=1"));
    assert!(!blocks(&e, "https://z.example/a.js"));
    assert!(!blocks(&e, "https://cdn.other/a.js"));
    assert_eq!(e.page_css(&e.page("https://news.example/")), "");
    assert!(e.scriptlets(&e.page("https://news.example/"), None).is_empty());
    assert!(e.procedural(&e.page("https://news.example/")).is_empty());
    assert_eq!(e.rule_count(), 0);
}

#[test]
fn a_redirect_rule_still_blocks() {
    let e = engine(&["||ads.example/gpt.js$script,redirect=googletagservices_gpt.js"]);
    assert!(blocks_on(&e, "https://ads.example/gpt.js", "https://news.example/", SCRIPT));
}

#[test]
fn priority_tier_precedence_for_bare_host_redirect_important_and_exception() {
    let page_url = "https://news.example/story";
    // Bare-host + non-important redirect: redirect wins when not excepted.
    let e1 = engine(&["||ads.example^", "||ads.example/player.js$script,redirect=noop.js"]);
    let p1 = e1.page(page_url);
    assert_eq!(
        e1.block("https://ads.example/player.js", SCRIPT, &p1),
        Some(Block { redirect: Some("noop.js".into()) }),
    );
    assert_eq!(e1.block("https://ads.example/other.js", SCRIPT, &p1), Some(Block { redirect: None }));

    // Bare-host + non-important redirect + exception: exception wins over both.
    let e2 = engine(&[
        "||ads.example^",
        "||ads.example/player.js$script,redirect=noop.js",
        "@@||ads.example/player.js$script",
    ]);
    let p2 = e2.page(page_url);
    assert_eq!(e2.block("https://ads.example/player.js", SCRIPT, &p2), None);

    // Bare-host + redirect + exception + plain important: important beats exception.
    let e3 = engine(&[
        "||ads.example^",
        "||ads.example/player.js$script,redirect=noop.js",
        "@@||ads.example/player.js$script",
        "||ads.example/player.js$script,important",
    ]);
    let p3 = e3.page(page_url);
    assert_eq!(e3.block("https://ads.example/player.js", SCRIPT, &p3), Some(Block { redirect: None }));

    // Important with redirect beats both exceptions and non-important redirects.
    let e4 = engine(&[
        "||ads.example^",
        "||ads.example/player.js$script,redirect=other.js",
        "@@||ads.example/player.js$script",
        "||ads.example/player.js$script,important,redirect=google-ima.js",
    ]);
    let p4 = e4.page(page_url);
    assert_eq!(
        e4.block("https://ads.example/player.js", SCRIPT, &p4),
        Some(Block { redirect: Some("google-ima.js".into()) }),
    );
}

#[test]
fn iterative_wildcards_handle_multi_star_end_separator_and_end_anchor() {
    let e = engine(&["/a/*/b/*/c^", "|https://track.example/*foo|", "||cdn.example/x**y^|", "||end.example/path*^"]);
    // Multi-`*` with `^` matching both separator and end-of-URL.
    assert!(blocks(&e, "https://site.example/a/1/b/2/c?k=v"));
    assert!(blocks(&e, "https://site.example/a/1/2/b/3/4/c"));
    assert!(!blocks(&e, "https://site.example/a/1/b/2/cat"));
    assert!(!blocks(&e, "https://site.example/a/1/b/2/d"));

    // `end_anchored` with `*` requiring backtracking past an earlier match of `foo`.
    assert!(blocks(&e, "https://track.example/barfoobazfoo"));
    assert!(!blocks(&e, "https://track.example/barfoobaz"));

    // Consecutive `*` with `^` at end of URL and `end_anchored`.
    assert!(blocks(&e, "https://cdn.example/x123y"));
    assert!(blocks(&e, "https://cdn.example/x123y/"));
    assert!(!blocks(&e, "https://cdn.example/x123y/extra"));

    // `*` followed by `^` at end of URL.
    assert!(blocks(&e, "https://end.example/path"));
    assert!(blocks(&e, "https://end.example/path/sub"));

    // Pathological multi-`*` non-match finishes cleanly without exponential backtracking.
    let nasty = engine(&["a*a*a*a*a*a*a*a*b"]);
    let long = format!("https://x.example/{}", "a".repeat(60));
    assert!(!blocks(&nasty, &long));
}

#[test]
fn bundled_lists_parity_across_1000_mixed_requests() {
    use super::kind::XHR;
    let engine = real_engine();
    let templates: [(&str, &str, u16); 25] = [
        ("https://www.theguardian.com/story", "https://securepubads.g.doubleclick.net/tag/js/gpt.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://www.googletagmanager.com/gtm.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://www.google-analytics.com/g/collect", XHR),
        ("https://www.theguardian.com/story", "https://c.amazon-adsystem.com/aax2/apstag.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://cdn.taboola.com/libtrc/x/loader.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://pixel.quantserve.com/pixel/p-123.gif", IMAGE),
        ("https://www.theguardian.com/story", "https://sb.scorecardresearch.com/beacon.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://connect.facebook.net/en_US/fbevents.js", SCRIPT),
        ("https://www.theguardian.com/story", "https://bat.bing.com/bat.js", SCRIPT),
        ("https://news.example/article", "https://cdn.example.org/ads/banner/300x250.js", SCRIPT),
        ("https://news.example/article", "https://assets.example.org/prebid/adserver.js", SCRIPT),
        ("https://news.example/article", "https://static.example.org/js/popunder.js", SCRIPT),
        ("https://news.example/article", "https://img.example.org/advert/leaderboard.png", IMAGE),
        ("https://news.example/article", "https://static.chartbeat.com/js/chartbeat.js", SCRIPT),
        ("https://news.example/article", "https://static.chartbeat.com/js/chartbeat_mab.js", SCRIPT),
        ("https://news.example/article", "https://d21y75miwcfqoq.cloudfront.net/436f3341", IMAGE),
        (
            "https://news.example/article",
            "https://pcoptimizedsettings.com/wp-content/plugins/koko-analytics/a.js",
            SCRIPT,
        ),
        ("https://phileweb.com/news/1", "https://clarity.ms/tag/abc123", SCRIPT),
        ("https://abema.tv/video/1", "https://bam.nr-data.net/1/abc", XHR),
        ("https://abema.tv/video/1", "https://js-agent.newrelic.com/nr-1.js", SCRIPT),
        ("https://news.example/article", "https://code.jquery.com/jquery-3.7.1.min.js", SCRIPT),
        ("https://news.example/article", "https://fonts.googleapis.com/css2?family=Inter", STYLESHEET),
        ("https://www.youtube.com/watch?v=1", "https://www.youtube.com/s/player/abc/base.js", SCRIPT),
        ("https://www.youtube.com/watch?v=1", "https://i.ytimg.com/vi/abc/hqdefault.jpg", IMAGE),
    ];
    let pages: Vec<PageContext> = templates.iter().map(|(p, _, _)| engine.page(p)).collect();
    let (mut plain_blocks, mut redirects, mut allowed) = (0usize, 0usize, 0usize);
    for i in 0..40 {
        for (idx, (_, base_url, k)) in templates.iter().enumerate() {
            let sep = if base_url.contains('?') { '&' } else { '?' };
            let url = format!("{base_url}{sep}id={i}&src=cdn&ref=cdn&tag=js&ext=js");
            match engine.block(&url, *k, &pages[idx]) {
                None => allowed += 1,
                Some(Block { redirect: None }) => plain_blocks += 1,
                Some(Block { redirect: Some(_) }) => redirects += 1,
            }
        }
    }
    assert_eq!(plain_blocks + redirects + allowed, 1000);
    assert_eq!(plain_blocks, 520);
    assert_eq!(redirects, 160);
    assert_eq!(allowed, 320);
}

#[test]
fn only_http_and_https_requests_are_ever_blocked() {
    let e = engine(&["/ad."]);
    assert!(!blocks(&e, "data:text/plain,/ad.x"));
    assert!(!blocks(&e, "blob:https://x.example/ad.1"));
}

// ── Hiding page elements ─────────────────────────────────────────────────────────────────────

#[test]
fn site_rules_are_hidden_on_that_site_and_its_subdomains_minus_exceptions() {
    let e = engine(&[
        "news.example,~live.news.example##.sponsor",
        "news.example##div[data-ad]",
        "www.news.example#@#.sponsor",
    ]);
    let css = e.page_css(&e.page("https://m.news.example/a"));
    assert!(css.contains(".sponsor{display:none!important}"));
    assert!(css.contains("div[data-ad]{display:none!important}"));
    assert!(!e.page_css(&e.page("https://live.news.example/")).contains(".sponsor"));
    assert!(!e.page_css(&e.page("https://www.news.example/")).contains(".sponsor"));
    assert_eq!(e.page_css(&e.page("https://other.example/")), "");
}

#[test]
fn rules_for_every_site_are_handed_out_by_the_classes_and_ids_a_page_has() {
    let e = engine(&[
        "##.ad-banner",
        "##.ad-banner > .inner",
        "###top-ad",
        "##a[href^=\"https://ads.\"]",
        "~safe.example##.promo",
    ]);
    let page = e.page("https://news.example/");
    let generic = e.generic_css(&page, [".ad-banner", ".article", "#top-ad"]);
    assert!(generic.contains(".ad-banner{display:none!important}"));
    assert!(generic.contains(".ad-banner > .inner{display:none!important}"));
    assert!(generic.contains("#top-ad{display:none!important}"));
    assert_eq!(e.generic_css(&page, [".article"]), "");
    let always = e.page_css(&page);
    assert!(always.contains("a[href^=\"https://ads.\"]"), "selectors without a class or id are always included");
    assert!(always.contains(".promo"));
    assert!(!e.page_css(&e.page("https://safe.example/")).contains(".promo"));
}

#[test]
fn generichide_keeps_only_a_sites_own_rules_and_a_generic_exception_removes_a_rule_everywhere() {
    let e = engine(&[
        "##.ad-banner",
        "##div[id^=\"ad-\"]",
        "shop.example##.deal-ad",
        "@@||shop.example^$generichide",
        "#@#.ad-banner",
    ]);
    let shop = e.page("https://shop.example/");
    assert_eq!(e.generic_css(&shop, [".ad-banner"]), "");
    assert_eq!(e.page_css(&shop), ".deal-ad{display:none!important}\n");
    assert!(!e.hides_generically(&shop));
    assert_eq!(e.generic_css(&e.page("https://news.example/"), [".ad-banner"]), "");
}

#[test]
fn selectors_that_could_break_out_of_their_css_rule_are_refused() {
    let e = engine(&["##.a{}body{display:none", "##.b</style>", "news.example##.c\\{"]);
    assert_eq!(e.page_css(&e.page("https://news.example/")), "");
    assert_eq!(e.generic_css(&e.page("https://news.example/"), [".a", ".b"]), "");
}

#[test]
fn leading_name_scans_unicode_tokens_and_stops_at_combinators_or_punctuation() {
    use super::cosmetic::leading_name;

    assert_eq!(leading_name(".ad-café"), Some(".ad-café"));
    assert_eq!(leading_name("#ad-café > span"), Some("#ad-café"));
    assert_eq!(leading_name(".реклама"), Some(".реклама"));
    assert_eq!(leading_name("#广告"), Some("#广告"));
    assert_eq!(leading_name(".реклама>div"), Some(".реклама"));
    assert_eq!(leading_name(".ad-café.wide"), Some(".ad-café"));
    assert_eq!(leading_name("#广告[data-ad]"), Some("#广告"));
    assert_eq!(leading_name(".реклама:hover"), Some(".реклама"));

    assert_eq!(leading_name(""), None);
    assert_eq!(leading_name("."), None);
    assert_eq!(leading_name("#"), None);
    assert_eq!(leading_name(".[data-ad]"), None);
    assert_eq!(leading_name("# > div"), None);
    assert_eq!(leading_name("div.ad-café"), None);
}

#[test]
fn generic_rules_with_unicode_classes_and_ids_match_by_full_name_and_stay_out_of_page_css() {
    let e = engine(&[
        "##.ad-café",
        "###ad-café > span",
        "##.реклама",
        "###广告",
        "##.реклама:hover",
        "#@#.реклама:hover",
        "safe.example#@##广告",
    ]);
    let news = e.page("https://news.example/");
    let safe = e.page("https://safe.example/");

    // Non-ASCII-leading rules must be indexed by token rather than emitted unconditionally in page_css.
    assert_eq!(e.page_css(&news), "");

    // Truncated ASCII prefixes must not match mixed Unicode selectors.
    assert_eq!(e.generic_css(&news, [".ad-caf", "#ad-caf"]), "");

    // Full Unicode names match in generic_css, while generic exceptions stay suppressed.
    let css = e.generic_css(&news, [".ad-café", "#ad-café", ".реклама", "#广告"]);
    assert!(css.contains(".ad-café{display:none!important}"));
    assert!(css.contains("#ad-café > span{display:none!important}"));
    assert!(css.contains(".реклама{display:none!important}"));
    assert!(css.contains("#广告{display:none!important}"));
    assert!(!css.contains(".реклама:hover"), "generic exception suppresses non-ASCII selector");

    // Site-specific exceptions suppress non-ASCII selectors on that site only.
    let safe_css = e.generic_css(&safe, [".реклама", "#广告"]);
    assert!(safe_css.contains(".реклама{display:none!important}"));
    assert!(!safe_css.contains("#广告"), "site exception suppresses non-ASCII selector on safe.example");

    // Runtime entry point: Blocker::hiding_css combines page_css and generic_css.
    let b = AdBlocker::new(Settings::in_memory(), sites);
    b.use_engine(e);
    assert_eq!(b.hiding_css("https://news.example/article", true, []), "");
    let hidden = b.hiding_css("https://news.example/article", true, [".ad-café", "#ad-café", ".реклама", "#广告"]);
    assert!(hidden.contains(".ad-café{display:none!important}"));
    assert!(hidden.contains("#ad-café > span{display:none!important}"));
    assert!(hidden.contains(".реклама{display:none!important}"));
    assert!(hidden.contains("#广告{display:none!important}"));
    assert!(!hidden.contains(".реклама:hover"));
    assert_eq!(b.hiding_css("https://safe.example/article", true, ["#广告"]), "");
}

// ── What uBlock Origin's lists use ──────────────────────────────────────────────────────────

#[test]
fn a_regular_expression_rule_applies_when_it_has_a_word_to_find_it_by_or_options_that_narrow_it() {
    let e = engine(&[
        r"/^https?:\/\/ads\.[a-z]+\/pop/",
        r"/[0-9a-f]{32}\.js$/$script,3p",
        r"/^https:\/\/[a-z]{8}\.(?:com|net)\/[a-z0-9]{12}$/$document",
    ]);
    assert!(blocks(&e, "https://ads.example/pop?id=1"));
    assert!(blocks(&e, "https://ADS.example/Pop"), "as written, whatever the case");
    assert!(!blocks(&e, "https://ads.example/video"));
    let script = "https://cdn.other/0123456789abcdef0123456789abcdef.js";
    assert!(blocks_on(&e, script, "https://news.example/", SCRIPT));
    assert!(!blocks_on(&e, script, "https://news.example/", IMAGE), "only scripts");
    let own = "https://news.example/0123456789abcdef0123456789abcdef.js";
    assert!(!blocks_on(&e, own, "https://news.example/", SCRIPT), "only from other sites");
    let page = e.page("https://news.example/");
    assert!(e.is_blocked_page("https://qwertyui.com/abcdef123456", &page));
    assert!(!e.is_blocked_page("https://news.example/abcdef123456", &page));
}

#[test]
fn a_regular_expressions_word_is_one_the_address_must_hold() {
    use super::engine::regex_token;
    assert_eq!(regex_token(r"^https?:\/\/ads\.[a-z]+\/").as_deref(), Some("ads"));
    assert_eq!(regex_token(r"\/banner\/[0-9]+\.gif").as_deref(), Some("banner"));
    assert_eq!(regex_token(r"\/(?:ads|banner)\/"), None, "an alternative may not hold it");
    assert_eq!(regex_token(r"\/ads\/|\/banner\/"), None, "the whole rule is a choice");
    assert_eq!(regex_token(r"\/(?:ads)?\/x"), None, "an optional word may be missing");
    assert_eq!(regex_token("adserver"), None, "a word that may go on");
    // JavaScript's look-arounds, which Rust's expressions refuse: rejected during ingestion, never counted.
    let e = engine(&[r"/\/ads\/(?!keep)/"]);
    assert!(!blocks(&e, "https://x.example/ads/banner"));
    assert_eq!(e.rule_count(), 0);
}

#[test]
fn regex_dialect_guards_validation_and_unicode_case_folding() {
    // Rejected patterns: unclosed, lookarounds, backreferences, named groups, [^], class intersections.
    let rejected = engine(&[
        r"/[unclosed/$domain=news.example",
        r"/\/ads\/(?=foo)/",
        r"/\/ads\/(?!bar)/",
        r"/(?<=\/)ads\//",
        r"/(?<!\/)ads\//",
        r"/\/(ads)\/\1/",
        r"/\/(a)(b)(c)(d)(e)(f)(g)(h)(i)\9/$domain=news.example",
        r"/\/(?<name>ads)\/\k<name>/",
        r"/\/(?<name>ads)\//",
        r"/\/(?P<name>ads)\//",
        r"/\/ads\/[^]/",
        r"/\/ads\/[a-z&&[^bc]]/",
        r"//",
    ]);
    assert_eq!(rejected.rule_count(), 0);
    assert!(!blocks(&rejected, "https://x.example/ads/foo"));
    assert!(!blocks(&rejected, "https://x.example/ads/ads"));
    assert!(!blocks(&rejected, "https://x.example/ads/a"));

    // Accepted patterns: escaped literals, && outside [...], syntax literals inside [...], Unicode case folding, and $match-case.
    let accepted = engine(&[
        r"/\/ads\/\\1/",
        r"/\/ads\/a&&b/",
        r"/\/ads\/[(?=a)]/",
        r"/\/ads\/[\&&]/",
        r"/\/Ü\//$domain=news.example",
        r"/\/Ö\//$match-case,domain=news.example",
    ]);
    assert_eq!(accepted.rule_count(), 6);
    assert!(blocks(&accepted, r"https://x.example/ads/\1"));
    assert!(blocks(&accepted, "https://x.example/ads/a&&b"));
    assert!(blocks(&accepted, "https://x.example/ads/?"));
    assert!(blocks(&accepted, "https://x.example/ads/&"));
    assert!(blocks(&accepted, "https://x.example/ü/"));
    assert!(blocks(&accepted, "https://x.example/Ü/"));
    assert!(blocks(&accepted, "https://x.example/Ö/"));
    assert!(!blocks(&accepted, "https://x.example/ö/"));
}

#[test]
fn denyallow_blocks_what_a_page_loads_from_anywhere_but_the_sites_it_names() {
    let e = engine(&["*$script,3p,denyallow=cdn.example|jsdelivr.net,domain=pirate.example"]);
    let page = "https://www.pirate.example/watch";
    assert!(blocks_on(&e, "https://ads.other/x.js", page, SCRIPT));
    assert!(!blocks_on(&e, "https://cdn.example/lib.js", page, SCRIPT));
    assert!(!blocks_on(&e, "https://fast.jsdelivr.net/npm/lib.js", page, SCRIPT));
    assert!(!blocks_on(&e, "https://ads.other/x.js", "https://news.example/", SCRIPT), "other pages");
}

#[test]
fn to_names_the_hosts_a_rule_blocks_requests_to() {
    let e = engine(&["/pop.js$script,to=adnet.example|~safe.adnet.example"]);
    let page = "https://news.example/";
    assert!(blocks_on(&e, "https://x.adnet.example/pop.js", page, SCRIPT));
    assert!(!blocks_on(&e, "https://safe.adnet.example/pop.js", page, SCRIPT));
    assert!(!blocks_on(&e, "https://other.example/pop.js", page, SCRIPT));
}

#[test]
fn badfilter_takes_back_a_rule_another_list_wrote_whatever_the_order_of_its_options() {
    let e = engine(&[
        "||ads.example^",
        "||ads.example^$badfilter",
        "||t.example^$script,3p",
        "||t.example^$3p,script,badfilter",
        "||kept.example^",
    ]);
    assert!(!blocks(&e, "https://ads.example/a.js"));
    assert!(!blocks_on(&e, "https://t.example/a.js", "https://news.example/", SCRIPT));
    assert!(blocks(&e, "https://kept.example/a.js"));
}

#[test]
fn a_document_rule_keeps_the_person_from_a_page_and_blocks_nothing_it_loads() {
    let e = engine(&["||scam.example^$document", "@@||scam.example/help^$document"]);
    let page = e.page("https://news.example/");
    assert!(e.is_blocked_page("https://win.scam.example/prize", &page));
    assert!(e.should_block_navigation("https://win.scam.example/prize", &page));
    assert!(!blocks_on(&e, "https://scam.example/a.js", "https://news.example/", SCRIPT));
    assert!(!e.is_blocked_page("https://scam.example/help", &page), "its own exception");
}

#[test]
fn all_blocks_requests_pop_ups_and_pages() {
    let e = engine(&["||malware.example^$all"]);
    let page = e.page("https://news.example/");
    assert!(blocks_on(&e, "https://malware.example/a.js", "https://news.example/", SCRIPT));
    assert!(e.should_block_popup("https://malware.example/", &page));
    assert!(e.is_blocked_page("https://malware.example/", &page));
}

#[test]
fn a_lists_if_sections_apply_as_they_would_in_ublock_origin_on_a_desktop_chromium() {
    let mut builder = Builder::new(sites);
    builder.add_list([
        "!#if env_mobile",
        "||mobile-ads.example^",
        "!#else",
        "||desktop-ads.example^",
        "!#endif",
        "!#if cap_html_filtering",
        "||html.example^",
        "!#endif",
        "!#if !ext_ubol && (env_chromium || env_firefox)",
        "||full.example^",
        "!#endif",
        "!#if env_safari",
        "||never.example^",
    ]);
    builder.add_list(["||next-list.example^"]);
    let e = builder.build();
    assert!(!blocks(&e, "https://mobile-ads.example/"));
    assert!(blocks(&e, "https://desktop-ads.example/"));
    assert!(!blocks(&e, "https://html.example/"));
    assert!(blocks(&e, "https://full.example/"));
    assert!(!blocks(&e, "https://never.example/"));
    assert!(blocks(&e, "https://next-list.example/"), "a section left open ends with its list");
}

#[test]
fn a_blocked_request_gets_the_stand_in_a_rule_names_even_when_a_plain_rule_matches_too() {
    let e = engine(&[
        "||imasdk.example^",
        "||imasdk.example/ima3.js$script,redirect=google-ima.js",
        "||vast.example^$xhr,empty",
        "||video-ads.example^$media,mp4",
    ]);
    let page = e.page("https://news.example/");
    let redirect = |url: &str, kind: u16| e.block(url, kind, &page).and_then(|b| b.redirect);
    assert_eq!(redirect("https://imasdk.example/ima3.js", SCRIPT).as_deref(), Some("google-ima.js"));
    assert_eq!(redirect("https://imasdk.example/other.js", SCRIPT), None);
    assert!(e.block("https://imasdk.example/other.js", SCRIPT, &page).is_some());
    assert_eq!(redirect("https://vast.example/ad", kind::XHR).as_deref(), Some("empty"));
    assert_eq!(redirect("https://video-ads.example/ad.mp4", MEDIA).as_deref(), Some("noopmp4-1s"));
}

#[test]
fn scriptlets_kept_for_ublock_origins_own_lists_come_only_from_them() {
    let rule = "news.example##+js(trusted-set-constant, ads.config, json:{})";
    let scriptlets = |e: &FilterEngine| e.scriptlets(&e.page("https://news.example/"), None);
    assert!(scriptlets(&engine(&[rule])).is_empty());
    let mut builder = Builder::new(sites);
    builder.set_trusted(true);
    builder.add(rule);
    assert_eq!(scriptlets(&builder.build()), vec![vec!["trusted-set-constant", "ads.config", "json:{}"]]);
}

#[test]
fn scriptlets_by_their_full_names_with_their_arguments_once_each_and_their_exceptions() {
    let e = engine(&[
        "news.example##+js(aopr, ads.init)",
        "##+js(nowoif)",
        r"news.example##+js(set, config.ads, false, 'a\, b')",
        "news.example##+js(aopr, ads.init)",
        "live.news.example#@#+js(aopr, ads.init)",
        "safe.example#@#+js()",
    ]);
    let calls = e.scriptlets(&e.page("https://www.news.example/"), None);
    assert_eq!(
        calls,
        vec![
            vec!["no-window-open-if"],
            vec!["abort-on-property-read", "ads.init"],
            vec!["set-constant", "config.ads", "false", "a, b"],
        ]
    );
    let live = e.scriptlets(&e.page("https://live.news.example/"), None);
    assert!(!live.iter().any(|c| c[0] == "abort-on-property-read"), "an exception turns one off: {live:?}");
    assert!(e.scriptlets(&e.page("https://safe.example/"), None).is_empty(), "or all of them");
}

#[test]
fn a_sites_scriptlets_marked_for_its_frames_run_in_every_frame_of_its_pages() {
    let e = engine(&["news.example>>##+js(nowoif)"]);
    let top = e.page("https://news.example/");
    let frame = e.page("https://player.other/embed");
    assert_eq!(e.scriptlets(&top, None), vec![vec!["no-window-open-if"]]);
    assert_eq!(e.scriptlets(&frame, Some(&top)), vec![vec!["no-window-open-if"]]);
    assert!(e.scriptlets(&frame, Some(&e.page("https://shop.example/"))).is_empty());
}

#[test]
fn styled_and_removed_elements_as_ublock_origin_writes_them() {
    let e = engine(&[
        "news.example##.sticky-ad:style(position: static !important)",
        "news.example##.pop-ad:remove()",
        "news.example##.x:style(background: url(https://evil.example/))",
        "news.example##.y:style(color: red} body{display:none)",
    ]);
    assert_eq!(
        e.page_css(&e.page("https://news.example/")),
        ".sticky-ad{position: static !important}\n.pop-ad{display:none!important}\n"
    );
}

#[test]
fn a_sites_procedural_rules_are_handed_to_its_pages_minus_exceptions_and_never_applied_everywhere() {
    let e = engine(&[
        "news.example##.post:has-text(Sponsored)",
        "news.example,~live.news.example##.label:upward(2)",
        "news.example#?#div:-abp-has(> .adv)",
        "shop.*##.tile:has-text(/^Ad$/)",
        "news.example#@#.label:upward(2)",
        "other.example##.x:has-text(y)",
        "##.everywhere:has-text(Ad)",
        "news.example##.z:has-text(y):style(background: url(https://evil.example/))",
        "news.example##.plain-ad",
    ]);
    let page = e.page("https://www.news.example/story");
    assert_eq!(e.procedural(&page), vec![".post:has-text(Sponsored)", "div:-abp-has(> .adv)"]);
    assert_eq!(e.page_css(&page), ".plain-ad{display:none!important}\n", "plain CSS still goes the CSS way");
    assert_eq!(e.procedural(&e.page("https://shop.co.uk/")), vec![".tile:has-text(/^Ad$/)"]);
    assert!(e.procedural(&e.page("https://elsewhere.example/")).is_empty());

    let hidden = engine(&["news.example##.post:has-text(Sponsored)", "@@||news.example^$elemhide"]);
    assert!(hidden.procedural(&hidden.page("https://news.example/")).is_empty(), "a page where nothing is hidden");
}

#[test]
fn every_scriptlet_a_list_may_name_is_one_the_shared_script_carries_and_the_phone_knows() {
    const SCRIPT: &str = include_str!("../../../../app/src/main/assets/adblock/chaya_scriptlets.js");
    const PHONE: &str = include_str!("../../../../app/src/main/java/com/chaya/app/adblock/engine/ScriptletRules.kt");
    for names in scriptlets::NAMES {
        assert!(SCRIPT.contains(&format!("S['{}']", names[0])), "{} is not in chaya_scriptlets.js", names[0]);
        let phone = format!("names({})", names.iter().map(|n| format!("\"{n}\"")).collect::<Vec<_>>().join(", "));
        assert!(PHONE.contains(&phone), "the phone names {} otherwise", names[0]);
    }
    assert_eq!(PHONE.matches("        names(\"").count(), scriptlets::NAMES.len(), "the phone carries others");
    for name in scriptlets::BUILT_IN {
        assert!(SCRIPT.contains(&format!("S['{name}']")), "{name}");
    }
}

// ── Helpers ──────────────────────────────────────────────────────────────────────────────────

#[test]
fn rules_are_indexed_by_a_whole_word_of_their_pattern() {
    use super::engine::best_token;
    assert_eq!(best_token("/adserver/", false, false).as_deref(), Some("adserver"));
    assert_eq!(best_token("ad*", false, false), None, "a word next to a wildcard may be part of a longer word");
    assert_eq!(best_token("com/banner^", true, false).as_deref(), Some("banner"));
    assert_eq!(best_token("tracker", false, false), None, "a word at an unanchored end may continue in the address");
}

#[test]
fn the_host_of_an_address() {
    assert_eq!(host_of("https://user:pw@ADS.example.com:8443/x?y#z"), "ads.example.com");
    assert_eq!(host_of("http://a.example"), "a.example");
    assert_eq!(host_of("http://a.example./x"), "a.example");
    assert_eq!(host_of("http://[::1]:8080/x"), "[::1]");
    assert_eq!(host_of("about:blank"), "");
}

#[test]
fn sites_follow_the_public_suffix_list() {
    assert_eq!(public_suffix_site("www.bbc.co.uk"), "bbc.co.uk");
    assert_eq!(public_suffix_site("a.b.example.com"), "example.com");
    assert_eq!(public_suffix_site("someone.github.io"), "someone.github.io");
    assert_eq!(public_suffix_site("127.0.0.1"), "127.0.0.1");
    assert_eq!(public_suffix_site("localhost"), "localhost");
}

#[test]
fn a_request_the_browser_does_not_name_is_judged_by_its_file_name() {
    assert_eq!(kind::by_extension("https://x.example/a/b.JS?v=1"), SCRIPT);
    assert_eq!(kind::by_extension("https://x.example/p.png#x"), IMAGE);
    assert_eq!(kind::by_extension("https://x.example/v/master.m3u8"), MEDIA);
    assert_eq!(kind::by_extension("https://x.example/api/data"), UNKNOWN);
    assert_eq!(kind::by_extension("https://x.example"), UNKNOWN);
    assert_eq!(kind::by_extension("https://x.example/?file=a.js"), UNKNOWN);
}

// ── The lists the app carries ────────────────────────────────────────────────────────────────

fn bundled_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../app/src/main/assets/adblock")
}

fn real_engine() -> &'static FilterEngine {
    static ENGINE: std::sync::LazyLock<FilterEngine> = std::sync::LazyLock::new(|| {
        Lists::new(bundled_dir(), PathBuf::from("/nonexistent"), lists::default_sources())
            .build_engine(public_suffix_site)
            .expect("the lists the app carries")
    });
    &ENGINE
}

#[test]
fn the_lists_are_whole() {
    assert!(real_engine().rule_count() > 100_000, "rules: {}", real_engine().rule_count());
}

#[test]
fn common_ads_and_trackers_are_blocked() {
    let page = "https://www.theguardian.com/world/2026/oct/10/story";
    for url in [
        "https://securepubads.g.doubleclick.net/tag/js/gpt.js",
        "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js?client=ca-pub-1",
        "https://www.googletagmanager.com/gtm.js?id=GTM-1",
        "https://www.google-analytics.com/g/collect?v=2",
        "https://c.amazon-adsystem.com/aax2/apstag.js",
        "https://cdn.taboola.com/libtrc/x/loader.js",
    ] {
        assert!(blocks_on(real_engine(), url, page, SCRIPT), "{url}");
    }
}

#[test]
fn nothing_chaya_downloads_from_or_the_video_sites_need_to_play_is_blocked() {
    let youtube = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";
    let instagram = "https://www.instagram.com/p/Cabc123/";
    let x = "https://x.com/someone/status/1";
    let tiktok = "https://www.tiktok.com/@someone/video/1";
    let news = "https://news.example/";
    for (page, url, kind) in [
        (youtube, "https://rr3---sn-4g5e6nzz.googlevideo.com/videoplayback?expire=1&itag=18", MEDIA),
        (youtube, "https://rr3---sn-4g5e6nzz.googlevideo.com/videoplayback?expire=1&itag=18", UNKNOWN),
        (youtube, "https://www.youtube.com/s/player/abc/player_ias.vflset/en_US/base.js", SCRIPT),
        (youtube, "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", IMAGE),
        (youtube, "https://www.youtube.com/youtubei/v1/player?key=x", UNKNOWN),
        (instagram, "https://scontent-lhr8-1.cdninstagram.com/v/t51.29350-15/1_n.jpg?stp=dst-jpg", IMAGE),
        (instagram, "https://instagram.flhr8-1.fna.fbcdn.net/o1/v/t16/f2/m86/a.mp4?efg=x", MEDIA),
        (instagram, "https://www.instagram.com/graphql/query", UNKNOWN),
        (instagram, "https://static.cdninstagram.com/rsrc.php/v3/yR/r/a.js", SCRIPT),
        (x, "https://video.twimg.com/ext_tw_video/1/pu/vid/avc1/720x1280/a.mp4?tag=12", MEDIA),
        (x, "https://pbs.twimg.com/media/Fabc?format=jpg&name=small", IMAGE),
        (x, "https://abs.twimg.com/responsive-web/client-web/main.a.js", SCRIPT),
        (x, "https://api.x.com/graphql/abc/TweetDetail?variables=x", UNKNOWN),
        (tiktok, "https://v16-webapp-prime.tiktok.com/video/tos/a/?mime_type=video_mp4", MEDIA),
        (news, "https://code.jquery.com/jquery-3.7.1.min.js", SCRIPT),
        (news, "https://fonts.googleapis.com/css2?family=Inter", STYLESHEET),
    ] {
        assert!(!blocks_on(real_engine(), url, page, kind), "{url}");
    }
}

#[test]
fn the_video_sites_keep_their_own_pages() {
    for page in
        ["https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://www.instagram.com/someone/", "https://x.com/home"]
    {
        assert!(!real_engine().page(page).allow_all, "{page}");
    }
}

// ── Fetching fresh lists ─────────────────────────────────────────────────────────────────────

const DAY: u64 = 24 * 60 * 60;
const NOW: u64 = 1_800_000_000;

/// A list as the sites serve it: the header, then enough rules to be believed.
fn list(rules: &[&str]) -> Vec<u8> {
    let mut text = String::from("[Adblock Plus 2.0]\n! Title: Test\n");
    for rule in rules {
        text.push_str(rule);
        text.push('\n');
    }
    for i in 0..MIN_RULES {
        text.push_str(&format!("||filler-{i}.example^\n"));
    }
    text.into_bytes()
}

struct Fixture {
    _temp: tempfile::TempDir,
    bundled: PathBuf,
    fetched: PathBuf,
}

fn fixture() -> Fixture {
    let temp = tempfile::tempdir().unwrap();
    let bundled = temp.path().join("bundled");
    std::fs::create_dir_all(&bundled).unwrap();
    std::fs::write(bundled.join("ads.txt"), list(&["||bundled-ads.example^"])).unwrap();
    std::fs::write(bundled.join("trackers.txt"), list(&["||bundled-trackers.example^"])).unwrap();
    let fetched = temp.path().join("fetched");
    Fixture { _temp: temp, bundled, fetched }
}

fn lists(f: &Fixture, server: &TestServer) -> Lists {
    let source = |file_name: &str, path: &str| Source {
        file_name: file_name.into(),
        url: server.url(path),
        bundled: true,
        min_rules: MIN_RULES,
        trusted: false,
    };
    let sources = vec![source("ads.txt", "/ads.txt"), source("trackers.txt", "/trackers.txt")];
    Lists::new(f.bundled.clone(), f.fetched.clone(), sources).allow_http_for_tests()
}

fn lists_block(lists: &Lists, url: &str) -> bool {
    let engine = lists.build_engine(public_suffix_site).unwrap();
    engine.should_block(url, SCRIPT, &engine.page("https://news.example/"))
}

fn client() -> reqwest::Client {
    lists::http_client().unwrap()
}

#[test]
fn the_copies_in_the_app_are_used_until_fresh_ones_are_fetched() {
    let f = fixture();
    let server = TestServer::start(Vec::new(), Behaviour::default());
    let lists = lists(&f, &server);
    assert!(lists_block(&lists, "https://bundled-ads.example/a.js"));
    assert!(lists_block(&lists, "https://bundled-trackers.example/t.js"));
    assert_eq!(lists.last_updated(), None);
}

#[tokio::test]
async fn when_a_week_has_passed_every_list_is_fetched_and_the_fresh_copies_replace_the_apps() {
    let f = fixture();
    let server = TestServer::with_files(
        vec![
            ("/ads.txt".into(), list(&["||fresh-ads.example^"])),
            ("/trackers.txt".into(), list(&["||fresh-trackers.example^"])),
        ],
        Behaviour::default(),
    );
    let lists = lists(&f, &server);

    assert!(lists.update_if_due(&client(), NOW).await);

    let asked = server.requests();
    assert_eq!(asked.len(), 2);
    assert!(asked.iter().any(|r| r.starts_with("get /ads.txt ")));
    assert!(asked.iter().any(|r| r.starts_with("get /trackers.txt ")));
    assert!(asked.iter().all(|r| !r.contains("\ncookie:")), "nothing about the person is sent");
    assert!(asked.iter().all(|r| r.contains("\ncache-control: no-cache")), "fresh copies bypass caches");
    assert!(lists_block(&lists, "https://fresh-ads.example/a.js"));
    assert!(!lists_block(&lists, "https://bundled-ads.example/a.js"));
    assert_eq!(lists.last_updated(), Some(NOW));
    let names: Vec<_> = std::fs::read_dir(&f.fetched).unwrap().map(|e| e.unwrap().file_name()).collect();
    assert!(
        names.iter().all(|n| !n.to_string_lossy().ends_with(".download") && !n.to_string_lossy().ends_with(".joined")),
        "{names:?}"
    );

    // Within the week nothing is fetched.
    assert!(!lists.update_if_due(&client(), NOW + 6 * DAY).await);
    assert_eq!(server.requests().len(), 2);
    assert!(lists.is_update_due(NOW + UPDATE_EVERY_SECS));
}

#[tokio::test]
async fn something_that_is_not_a_list_is_thrown_away_the_lists_in_use_stay_and_the_next_try_waits_hours() {
    let f = fixture();
    let server = TestServer::with_files(
        vec![
            ("/ads.txt".into(), list(&["||fresh-ads.example^"])),
            ("/trackers.txt".into(), b"<html>Captive portal: please log in</html>".to_vec()),
        ],
        Behaviour::default(),
    );
    let lists = lists(&f, &server);

    assert!(!lists.update_if_due(&client(), NOW).await);

    assert!(lists_block(&lists, "https://bundled-ads.example/a.js"), "neither list is replaced when one fails");
    assert!(!lists_block(&lists, "https://fresh-ads.example/a.js"));
    assert_eq!(lists.last_updated(), None);
    assert!(!lists.is_update_due(NOW + 2 * 60 * 60), "not again within six hours");
    assert!(lists.is_update_due(NOW + RETRY_AFTER_SECS));
}

#[tokio::test]
async fn a_server_error_or_a_cut_off_list_keeps_the_lists_in_use() {
    let f = fixture();
    let refusing = TestServer::start(Vec::new(), Behaviour { status: Some(503), ..Behaviour::default() });
    assert!(!lists(&f, &refusing).update_if_due(&client(), NOW).await);

    let cut_off = TestServer::start(b"[Adblock Plus 2.0]\n||fresh-ads.example^\n".to_vec(), Behaviour::default());
    let lists = lists(&f, &cut_off);
    assert!(!lists.update_if_due(&client(), NOW + 7 * 60 * 60).await);
    assert!(lists_block(&lists, "https://bundled-ads.example/a.js"));
}

// ── The blocker the page asks ────────────────────────────────────────────────────────────────

fn blocker() -> AdBlocker {
    let blocker = AdBlocker::new(Settings::in_memory(), sites);
    blocker.use_engine(engine(&[
        "||ads.example^",
        "/banner.$image",
        "||popads.example^$popup",
        "news.example##.sponsor",
        "##.ad-banner",
        "@@||friendly.example^$document",
    ]));
    blocker
}

#[test]
fn requests_are_judged_by_the_page_shown_and_each_one_blocked_is_counted() {
    let b = blocker();
    b.begin_page("https://www.news.example/story");
    assert!(b.should_block("https://ads.example/a.js", SCRIPT));
    assert!(b.should_block("https://cdn.example/banner.gif", IMAGE));
    assert!(!b.should_block("https://cdn.example/photo.jpg", IMAGE));
    let shield = b.shield();
    assert_eq!((shield.blocked, shield.site.as_str(), shield.blocking), (2, "news.example", true));

    b.begin_page("https://www.news.example/next");
    assert_eq!(b.shield().blocked, 0, "a new page counts afresh");
}

#[test]
fn nothing_is_blocked_or_hidden_when_the_person_turns_blocking_off_or_allows_the_site() {
    let b = blocker();
    b.begin_page("https://www.news.example/story");

    b.settings().set_enabled(false).unwrap();
    assert!(!b.should_block("https://ads.example/a.js", SCRIPT));
    assert!(!b.hides());
    assert_eq!(b.hiding_css("https://www.news.example/story", true, [".ad-banner"]), "");
    assert!(!b.shield().enabled && !b.shield().blocking);

    b.settings().set_enabled(true).unwrap();
    b.settings().set_allowed("news.example", true).unwrap();
    assert!(!b.should_block("https://ads.example/a.js", SCRIPT));
    assert_eq!(b.hiding_css("https://www.news.example/story", true, [".ad-banner"]), "");
    assert!(b.shield().enabled && !b.shield().blocking);

    b.settings().set_allowed("news.example", false).unwrap();
    assert!(b.should_block("https://ads.example/a.js", SCRIPT));
}

#[test]
fn the_page_itself_is_never_blocked_only_what_it_loads() {
    let b = blocker();
    b.begin_page("https://ads.example/landing");
    assert!(!b.should_block("https://ads.example/landing", kind::DOCUMENT));
    assert!(b.should_block("https://ads.example/frame.html", kind::DOCUMENT), "another document is a frame");
    assert!(b.should_block("https://ads.example/a.js", SCRIPT));
}

#[test]
fn a_page_the_lists_exempt_a_page_before_any_is_shown_or_before_the_lists_are_read_blocks_nothing() {
    let b = blocker();
    assert!(!b.should_block("https://ads.example/a.js", SCRIPT));

    b.begin_page("https://friendly.example/");
    assert!(!b.should_block("https://ads.example/a.js", SCRIPT));
    assert_eq!(b.hiding_css("https://friendly.example/", true, [".ad-banner"]), "");

    let reading = AdBlocker::new(Settings::in_memory(), sites);
    reading.begin_page("https://www.news.example/");
    assert!(!reading.should_block("https://ads.example/a.js", SCRIPT));
    assert!(!reading.hides());
    assert_eq!(reading.shield().site, "news.example", "the site is known without the lists");
    assert_eq!(reading.shield().rules, None);
}

#[test]
fn asking_whether_something_on_the_page_is_an_ad_counts_nothing() {
    let b = blocker();
    b.begin_page("https://www.news.example/");
    assert!(b.blocks("https://ads.example/promo.mp4", MEDIA));
    assert!(!b.blocks("https://cdn.example/story.mp4", MEDIA));
    assert_eq!(b.shield().blocked, 0);
}

#[test]
fn ad_pop_ups_are_refused_and_counted() {
    let b = blocker();
    b.begin_page("https://www.news.example/");
    assert!(b.should_block_popup("https://popads.example/go"));
    assert!(!b.should_block_popup("https://shop.example/"));
    assert_eq!(b.shield().blocked, 1);
}

#[test]
fn a_new_document_gets_its_sites_rules_and_every_document_the_rules_for_the_names_it_holds() {
    let b = blocker();
    b.begin_page("https://www.news.example/");
    assert!(b.hides());
    let first = b.hiding_css("https://www.news.example/", true, [".ad-banner", ".article"]);
    assert_eq!(first, ".sponsor{display:none!important}\n.ad-banner{display:none!important}\n");
    assert_eq!(b.hiding_css("https://www.news.example/", false, [".article"]), "");
    assert_eq!(
        b.hiding_css("https://www.news.example/", false, [".ad-banner"]),
        ".ad-banner{display:none!important}\n"
    );
}

#[test]
fn about_blank_has_no_site() {
    let b = blocker();
    b.begin_page("about:blank");
    assert_eq!(b.shield().site, "");
    assert!(!b.hides());
}

#[test]
fn settings_are_kept_and_read_back_and_a_broken_file_blocks_everywhere() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("adblock.json");
    let settings = Settings::open(path.clone());
    assert!(settings.enabled() && settings.blocks_on("news.example"));
    settings.set_allowed("news.example", true).unwrap();
    settings.set_allowed("", true).unwrap();

    let again = Settings::open(path.clone());
    assert!(!again.blocks_on("news.example") && again.blocks_on("other.example"));
    assert_eq!(again.allowed_sites(), vec!["news.example".to_string()]);
    again.set_enabled(false).unwrap();
    assert!(!Settings::open(path.clone()).enabled());

    std::fs::write(&path, b"{ not json").unwrap();
    assert!(Settings::open(path).blocks_on("news.example"));
}
#[test]
fn each_tab_has_its_own_page_and_count_and_shares_the_rules_and_the_persons_choices() {
    let first = AdBlocker::new(Settings::in_memory(), sites);
    let second = first.for_another_page();
    // The lists are read once, after the tabs were opened, and both use them.
    first.use_engine(engine(&["||ads.example^"]));
    first.begin_page("https://www.news.example/story");
    second.begin_page("https://www.shop.example/");
    assert!(first.should_block("https://ads.example/a.js", SCRIPT));
    assert!(second.should_block("https://ads.example/b.js", SCRIPT));
    assert!(second.should_block("https://ads.example/c.js", SCRIPT));
    assert_eq!((first.shield().site.as_str(), first.shield().blocked), ("news.example", 1));
    assert_eq!((second.shield().site.as_str(), second.shield().blocked), ("shop.example", 2));

    // Ads shown on one site, in either tab, are shown in both.
    second.settings().set_allowed("news.example", true).unwrap();
    assert!(!first.should_block("https://ads.example/d.js", SCRIPT));
}

// ── The guard against pop-ups and redirects nobody asked for ─────────────────────────────────

mod guard_tests {
    use super::sites;
    use crate::adblock::guard::{
        leads_to, Guard, Verdict, OFFER_QUIET_MILLIS, REDIRECT_CHAIN_MILLIS, SCRIPT_CHAIN_MILLIS, SCRIPT_START_MILLIS,
        TAP_MATCH_MILLIS,
    };

    const PAGE: &str = "https://www.movies.example/watch/1";

    struct Tab {
        guard: Guard,
        now: u64,
    }

    impl Tab {
        /// A tab showing [`PAGE`], whose document reports clicks.
        fn new() -> Tab {
            let mut guard = Guard::new(sites);
            guard.shown(PAGE);
            guard.set_reporting(true);
            Tab { guard, now: 1_000_000 }
        }

        /// The person clicks a link to `target` (or anything else, for an empty one) in the page itself.
        fn click(&mut self, target: &str) {
            self.now += 80;
            self.guard.tapped(target, PAGE, true, self.now);
        }

        fn go(&mut self, target: &str, has_gesture: bool, is_redirect: bool, listed: bool) -> Verdict {
            self.guard.navigation(target, PAGE, has_gesture, is_redirect, listed, self.now)
        }

        fn clicked_to(&mut self, target: &str) -> Verdict {
            self.go(target, true, false, false)
        }

        fn sent_to(&mut self, target: &str) -> Verdict {
            self.go(target, false, false, false)
        }

        fn window(&mut self, target: &str, user_gesture: bool, listed: bool) -> Verdict {
            self.guard.window(target, PAGE, user_gesture, listed, self.now)
        }
    }

    #[test]
    fn a_link_the_person_clicked_goes_and_so_do_the_redirects_that_follow_it() {
        let mut tab = Tab::new();
        tab.click("https://news.example/story");
        assert_eq!(tab.clicked_to("https://news.example/story"), Verdict::Allow);
        tab.now += 2_000;
        assert_eq!(tab.go("https://www.news.example/story", false, true, false), Verdict::Allow, "the server's");
        tab.now += 1_000;
        assert_eq!(tab.sent_to("https://cdn.news.example/story"), Verdict::Allow, "a redirect page sending it on");
    }

    #[test]
    fn a_click_on_the_player_that_sends_the_page_to_another_site_is_stopped_and_offered() {
        let mut tab = Tab::new();
        tab.click("");
        assert_eq!(tab.clicked_to("https://win-a-prize.example/lp?id=9"), Verdict::BlockAndOffer);
    }

    #[test]
    fn a_download_buttons_script_may_go_to_a_video_or_sound_file_on_another_site() {
        let mut tab = Tab::new();
        for ext in
            ["mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac"]
        {
            tab.click("");
            let url = format!("https://cdn-files.example/media/file.{ext}");
            assert_eq!(tab.clicked_to(&url), Verdict::Allow, "navigation for .{ext}");
            tab.click("");
            assert_eq!(tab.window(&url, true, false), Verdict::Allow, "window for .{ext}");
        }
        tab.click("");
        assert_eq!(
            tab.clicked_to("https://cdn-files.example/v/Clip.MP4?token=1"),
            Verdict::Allow,
            "uppercase extension with query"
        );
        tab.click("");
        assert_eq!(
            tab.window("https://cdn-files.example/v/Clip.MP4?token=1", true, false),
            Verdict::Allow,
            "window uppercase extension with query"
        );
        tab.click("");
        assert_eq!(
            tab.clicked_to("https://cdn-files.example/audio/song.mp3#t=10"),
            Verdict::Allow,
            "extension before fragment"
        );
        tab.click("");
        assert_eq!(
            tab.window("https://cdn-files.example/audio/song.mp3#t=10", true, false),
            Verdict::Allow,
            "window extension before fragment"
        );
    }

    #[test]
    fn a_media_extension_never_lets_through_a_page_without_a_click_a_listed_host_or_a_non_media_path() {
        // Without a click: navigation is offered, window is quietly stopped.
        let mut tab = Tab::new();
        assert_eq!(tab.sent_to("https://other-files.example/clip.mp4"), Verdict::BlockAndOffer, "no click navigation");
        assert_eq!(
            tab.window("https://other-files.example/clip.mp4", false, false),
            Verdict::BlockQuietly,
            "no click window"
        );

        // Listed address: blocked even on a click for a media file.
        let mut tab = Tab::new();
        tab.click("");
        assert_eq!(tab.go("https://ads.example/clip.mp4", true, false, true), Verdict::BlockAndOffer, "listed nav");
        let mut tab = Tab::new();
        tab.click("");
        assert_eq!(tab.window("https://ads.example/clip.mp4", true, true), Verdict::BlockQuietly, "listed window");

        // Non-media extension, query-only extension, fragment-only extension, trailing slash, and host-only URL.
        for (label, url) in [
            ("non-media extension", "https://win-a-prize.example/get.apk"),
            ("extension only in query", "https://query-ad.example/go?file=clip.mp4"),
            ("extension only in query without path", "https://query-host.example?next=https://cdn.example/clip.mp4"),
            ("extension only in fragment", "https://frag-ad.example/page#clip.mp4"),
            ("trailing slash directory", "https://dir-ad.example/clip.mp4/"),
            ("host-only url", "https://cdn.mp4"),
        ] {
            let mut nav_tab = Tab::new();
            nav_tab.click("");
            assert_eq!(nav_tab.clicked_to(url), Verdict::BlockAndOffer, "navigation: {label}");

            let mut win_tab = Tab::new();
            win_tab.click("");
            assert_eq!(win_tab.window(url, true, false), Verdict::BlockAndOffer, "window: {label}");
        }
    }

    #[test]
    fn a_page_sending_itself_to_another_site_long_after_anything_was_asked_for_is_stopped() {
        let mut tab = Tab::new();
        assert_eq!(tab.sent_to("https://redirect-ad.example/"), Verdict::BlockAndOffer);
        assert_eq!(
            tab.go("https://other-ad.example/", false, true, false),
            Verdict::BlockAndOffer,
            "a server's redirect of nothing asked for"
        );
    }

    #[test]
    fn a_page_sending_itself_on_after_the_person_clicked_it_again_is_stopped() {
        let mut tab = Tab::new();
        tab.guard.person_navigated(PAGE, tab.now);
        tab.now += 1_000;
        tab.click("");
        tab.now += 1_000;
        assert_eq!(tab.sent_to("https://redirect-ad.example/"), Verdict::BlockAndOffer);
    }

    #[test]
    fn an_address_the_person_opened_may_send_them_on_at_once_but_not_much_later() {
        let mut tab = Tab::new();
        tab.guard.person_navigated("https://short.example/x", tab.now);
        tab.now += 500;
        assert_eq!(
            tab.guard.navigation("https://t.example/abc", "https://short.example/x", false, false, false, tab.now),
            Verdict::Allow
        );
        tab.now += SCRIPT_CHAIN_MILLIS + 1;
        assert_eq!(tab.sent_to("https://later-ad.example/"), Verdict::BlockAndOffer);
    }

    #[test]
    fn an_address_the_person_opened_goes_though_windows_calls_it_a_click_with_none_in_the_page_to_match() {
        // WebView2 counts a navigation the app starts (the address bar, a bookmark, Open) as the person's gesture. On a
        // page that reports its clicks, the guard looked for one leading there, found none, and stopped the person's
        // own address on another site as a redirect (the tour: w3schools, then theguardian.com typed).
        let mut tab = Tab::new();
        tab.now += 60_000;
        tab.guard.person_navigated("https://www.news.example/international", tab.now);
        tab.now += 40;
        assert_eq!(tab.clicked_to("https://www.news.example/international"), Verdict::Allow, "what was opened");
        assert_eq!(
            tab.go("https://www.news.example/international/", false, true, false),
            Verdict::Allow,
            "its server's redirect"
        );

        // Only that address: the page going somewhere else on a click on nothing is still the page's.
        tab.guard.shown(PAGE);
        tab.now += 60_000;
        tab.guard.person_navigated("https://docs.example/guide", tab.now);
        tab.click("");
        assert_eq!(tab.clicked_to("https://win-a-prize.example/lp"), Verdict::BlockAndOffer);
        // And not long after: the address opened a while ago, then gone to again by the page, needs a click of its own.
        tab.now += TAP_MATCH_MILLIS + REDIRECT_CHAIN_MILLIS;
        assert_eq!(tab.clicked_to("https://docs.example/guide"), Verdict::BlockAndOffer);
    }

    #[test]
    fn a_redirect_page_goes_on_as_its_document_starts_however_slow_its_server_but_an_ads_timer_is_stopped() {
        let mut tab = Tab::new();
        tab.guard.person_navigated("https://short.example/x", tab.now);
        tab.now += 4_000;
        tab.guard.document_started(tab.now);
        tab.now += 200;
        assert_eq!(
            tab.guard.navigation("https://t.example/abc", "https://short.example/x", false, false, false, tab.now),
            Verdict::Allow
        );

        tab.guard.shown(PAGE);
        tab.guard.person_navigated(PAGE, tab.now);
        tab.now += 300;
        tab.guard.document_started(tab.now);
        tab.now += SCRIPT_START_MILLIS + 500;
        assert_eq!(tab.sent_to("https://timed-ad.example/"), Verdict::BlockAndOffer, "a page's timer, moments later");
        tab.guard.document_started(tab.now);
        tab.now += 100;
        assert_eq!(
            tab.sent_to("https://refresh-ad.example/"),
            Verdict::BlockAndOffer,
            "asking for its scriptlets again does not start the page again"
        );
    }

    #[test]
    fn an_app_sending_the_person_to_its_sign_in_page_once_it_has_loaded_goes() {
        let mut tab = Tab::new();
        tab.guard.person_navigated(PAGE, tab.now);
        tab.now += 300;
        tab.guard.document_started(tab.now);
        tab.now += 2_500;
        assert_eq!(tab.sent_to("https://login.microsoftonline.com/common/oauth2/authorize"), Verdict::Allow);
        tab.now += REDIRECT_CHAIN_MILLIS + 1;
        assert_eq!(tab.sent_to("https://accounts.google.com/signin"), Verdict::BlockAndOffer, "not long after");
    }

    #[test]
    fn the_same_site_the_sites_this_tab_came_from_and_sign_in_pages_always_go() {
        let mut tab = Tab::new();
        assert_eq!(tab.sent_to("https://m.movies.example/watch/2"), Verdict::Allow);
        tab.guard.shown("https://shop.example/cart");
        tab.guard.shown(PAGE);
        assert_eq!(tab.sent_to("https://shop.example/cart"), Verdict::Allow);
        assert_eq!(tab.sent_to("https://accounts.google.com/signin"), Verdict::BlockAndOffer, "not without a click");
        tab.click("");
        assert_eq!(tab.clicked_to("https://accounts.google.com/o/oauth2/auth?client=1"), Verdict::Allow);
    }

    #[test]
    fn a_link_that_carries_the_address_it_leads_to_counts_as_a_click_on_it() {
        let mut tab = Tab::new();
        tab.click("https://www.movies.example/out?url=https%3A%2F%2Fdocs.example.org%2Fpage");
        assert_eq!(tab.clicked_to("https://docs.example.org/page"), Verdict::Allow);
        tab.click("https://shop.example/item/42?ref=a");
        assert_eq!(tab.clicked_to("https://shop.example/item/42?ref=b&utm=1"), Verdict::Allow, "other parameters");
    }

    #[test]
    fn a_click_counts_for_a_moment_only() {
        let mut tab = Tab::new();
        tab.click("https://news.example/story");
        tab.now += TAP_MATCH_MILLIS + 1;
        assert_eq!(tab.clicked_to("https://news.example/story"), Verdict::BlockAndOffer);
    }

    #[test]
    fn a_link_clicked_in_an_ads_frame_does_not_count_for_the_page() {
        let mut tab = Tab::new();
        tab.guard.tapped("https://landing.example/", "https://ads.adnet.example/frame", false, tab.now);
        assert_eq!(tab.clicked_to("https://landing.example/"), Verdict::BlockAndOffer);
        tab.guard.tapped("https://player.video.example/full", "https://player.video.example/embed", false, tab.now);
        assert_eq!(tab.clicked_to("https://player.video.example/full"), Verdict::Allow, "a frame's own site");
    }

    #[test]
    fn what_the_lists_name_is_offered_only_when_the_person_clicked_for_it_and_quietly_stopped_otherwise() {
        let mut tab = Tab::new();
        assert_eq!(tab.go("https://ads.example/", false, false, true), Verdict::BlockQuietly);
        tab.click("https://ads.example/");
        assert_eq!(tab.go("https://ads.example/", true, false, true), Verdict::BlockAndOffer);
    }

    #[test]
    fn a_host_is_offered_once_a_minute_so_a_page_that_keeps_trying_does_not_keep_asking() {
        let mut tab = Tab::new();
        tab.click("");
        assert_eq!(tab.clicked_to("https://redirect-ad.example/a"), Verdict::BlockAndOffer);
        tab.click("");
        assert_eq!(tab.clicked_to("https://redirect-ad.example/b"), Verdict::BlockQuietly);
        tab.now += OFFER_QUIET_MILLIS;
        tab.click("");
        assert_eq!(tab.clicked_to("https://redirect-ad.example/c"), Verdict::BlockAndOffer);
    }

    #[test]
    fn an_address_with_no_host_is_left_to_the_browser() {
        assert_eq!(Tab::new().sent_to("about:blank"), Verdict::Allow);
    }

    #[test]
    fn a_page_that_cannot_report_clicks_goes_where_a_click_sends_it_but_not_where_it_sends_itself() {
        let mut tab = Tab::new();
        tab.guard.set_reporting(false);
        assert_eq!(tab.clicked_to("https://docs.example.org/"), Verdict::Allow);
        assert_eq!(tab.window("https://docs.example.org/", true, false), Verdict::Allow);
        tab.now += REDIRECT_CHAIN_MILLIS + 1;
        assert_eq!(tab.sent_to("https://redirect-ad.example/"), Verdict::BlockAndOffer);
        assert_eq!(tab.window("https://popunder.example/", false, false), Verdict::BlockQuietly);
    }

    #[test]
    fn a_window_a_page_opens_without_a_click_never_opens() {
        assert_eq!(Tab::new().window("https://news.example/", false, false), Verdict::BlockQuietly);
    }

    #[test]
    fn a_window_opens_for_a_link_the_person_clicked_or_for_the_pages_own_site() {
        let mut tab = Tab::new();
        tab.click("https://news.example/story");
        assert_eq!(tab.window("https://news.example/story", true, false), Verdict::Allow);
        assert_eq!(tab.window("https://help.movies.example/", true, false), Verdict::Allow);
    }

    #[test]
    fn a_pop_under_opened_on_a_click_on_something_else_is_stopped_and_offered() {
        let mut tab = Tab::new();
        tab.click("https://www.movies.example/watch/2");
        assert_eq!(tab.window("https://popunder.example/", true, false), Verdict::BlockAndOffer);
        tab.click("https://www.movies.example/watch/3");
        assert_eq!(tab.window("https://ads.example/", true, true), Verdict::BlockQuietly);
    }

    #[test]
    fn leads_to_its_address_its_page_or_an_address_carrying_it() {
        assert!(leads_to("https://a.example/x#top", "https://a.example/x", "a.example"));
        assert!(leads_to("https://a.example/x/?q=1", "https://a.example/x?q=2", "a.example"));
        assert!(!leads_to("https://a.example/x", "https://a.example/y", "a.example"));
        assert!(leads_to("https://r.example/go?to=b.example%2Fp", "https://b.example/p", "b.example"));
        assert!(
            !leads_to("https://r.example/go?to=notb.example", "https://b.example/", "b.example"),
            "inside a longer"
        );
        assert!(!leads_to("https://r.example/go?to=%E2%82%ac%", "https://b.example/", "b.example"), "odd escapes");
        assert!(
            leads_to(
                "https://r.example/go?q=100%&url=https%3A%2F%2Fdest.example%2Fpage",
                "https://dest.example/page",
                "dest.example",
            ),
            "malformed percent before valid escape still decodes redirect target",
        );
        assert!(
            leads_to(
                "https://r.example/go?url=https%3A%2F%2Fdest.example%2Fpage&trail=%",
                "https://dest.example/page",
                "dest.example",
            ),
            "trailing percent does not abort earlier escapes",
        );
        assert!(
            leads_to(
                "https://r.example/go?q=%%2F&url=https%3A%2F%2Fdest.example%2Fpage",
                "https://dest.example/page",
                "dest.example",
            ),
            "double percent preserves first and decodes following escape",
        );
        assert!(
            !leads_to(
                "https://r.example/go?bad=%FF%FE&url=https%3A%2F%2Fdest.example%2Fpage",
                "https://dest.example/page",
                "dest.example",
            ),
            "invalid UTF-8 bytes fall back to raw query",
        );
        assert!(
            leads_to(
                "https://r.example/go?bad=%FF%FE&url=https://dest.example/page",
                "https://dest.example/page",
                "dest.example",
            ),
            "invalid UTF-8 bytes still match unencoded host in raw query fallback",
        );
    }
}

// ── The blocker's guard, stand-ins and scriptlets ────────────────────────────────────────────

fn clocked_blocker(now: std::sync::Arc<std::sync::atomic::AtomicU64>) -> AdBlocker {
    use std::sync::atomic::Ordering;
    let clock: Clock = std::sync::Arc::new(move || now.load(Ordering::SeqCst));
    let blocker = AdBlocker::with_clock(Settings::in_memory(), sites, clock);
    blocker.use_engine(engine(&[
        "||ads.example^",
        "||popads.example^$popup",
        "||imasdk.example/ima3.js$script,redirect=google-ima.js",
        "news.example##+js(aopr, ads.init)",
        "news.example>>##+js(nowoif)",
        "news.example##.post:has-text(Sponsored)",
    ]));
    blocker
}

#[test]
fn the_tab_judges_navigations_and_windows_by_the_lists_and_the_guard_and_counts_what_it_stops() {
    let now = std::sync::Arc::new(std::sync::atomic::AtomicU64::new(1_000_000));
    let b = clocked_blocker(now.clone());
    b.begin_page("https://www.news.example/story");
    b.scriptlets_for("https://www.news.example/story", true);
    b.tapped("https://shop.example/item", "https://www.news.example/story", true);
    assert_eq!(b.judge_navigation("https://shop.example/item", true, false), Verdict::Allow);
    b.begin_page("https://shop.example/item");
    b.scriptlets_for("https://shop.example/item", true);
    // Long after the click, the page sends itself to an ad, then tries a window without one.
    now.fetch_add(20_000, std::sync::atomic::Ordering::SeqCst);
    assert_eq!(b.judge_navigation("https://ads.example/landing", false, false), Verdict::BlockQuietly);
    assert_eq!(b.judge_window("https://popads.example/", false), Verdict::BlockQuietly);
    b.tapped("", "https://shop.example/item", true);
    assert_eq!(b.judge_window("https://popunder.example/", true), Verdict::BlockAndOffer);
    assert_eq!(b.shield().blocked, 3);
    // The person said where to go themselves: a page sending them on at once is part of it.
    b.person_navigated("https://shop.example/item");
    now.fetch_add(500, std::sync::atomic::Ordering::SeqCst);
    assert_eq!(b.judge_navigation("https://t.example/next", false, false), Verdict::Allow);

    b.settings().set_allowed("shop.example", true).unwrap();
    assert_eq!(b.judge_navigation("https://redirect-ad.example/", false, false), Verdict::Allow);
    assert_eq!(b.judge_window("https://popunder.example/", true), Verdict::Allow);
}

#[test]
fn a_blocked_request_says_what_stands_in_for_it() {
    let b = clocked_blocker(Default::default());
    b.begin_page("https://www.news.example/");
    let ima = b.block("https://imasdk.example/ima3.js", SCRIPT).expect("blocked");
    assert_eq!(ima.redirect.as_deref(), Some("google-ima.js"));
    assert_eq!(b.block("https://ads.example/a.js", SCRIPT), Some(Block { redirect: None }));
    assert_eq!(b.block("https://cdn.example/a.js", SCRIPT), None);
}

#[test]
fn each_document_gets_chayas_own_scriptlets_then_the_lists_and_none_where_ads_are_shown() {
    let b = clocked_blocker(Default::default());
    b.begin_page("https://www.news.example/");
    let own = |calls: &[Vec<String>]| calls.iter().take(3).map(|c| c[0].clone()).collect::<Vec<_>>();
    let page = b.scriptlets_for("https://www.news.example/", true);
    assert_eq!(own(&page), scriptlets::BUILT_IN);
    assert!(page.contains(&vec!["abort-on-property-read".to_string(), "ads.init".to_string()]));
    let frame = b.scriptlets_for("https://player.other/embed", false);
    assert_eq!(own(&frame), scriptlets::BUILT_IN);
    assert!(frame.contains(&vec!["no-window-open-if".to_string()]), "the page's rules for its frames: {frame:?}");
    assert!(!frame.iter().any(|c| c[0] == "abort-on-property-read"), "not the page's own");
    assert_eq!(page.last(), Some(&vec!["chaya-hide".to_string(), ".post:has-text(Sponsored)".to_string()]));
    assert!(!frame.iter().any(|c| c[0] == "chaya-hide"), "a frame from elsewhere hides by its own site's rules");
    assert!(b.scriptlets_for("about:blank", false).is_empty());

    b.settings().set_allowed("news.example", true).unwrap();
    assert!(b.scriptlets_for("https://www.news.example/", true).is_empty());
}

#[tokio::test]
async fn ublock_origins_sub_lists_are_fetched_beside_the_list_and_put_where_it_names_them() {
    let f = fixture();
    let mut main = list(&[]);
    main.extend_from_slice(b"!#include filters-2026.txt\n||main.example^\n!#include ../elsewhere.txt\n");
    let mut part = b"! Title: part\n!#include deeper.txt\n".to_vec();
    part.extend_from_slice(b"||part.example^\n");
    let server = TestServer::with_files(
        vec![("/ublock/filters.txt".into(), main), ("/ublock/filters-2026.txt".into(), part)],
        Behaviour::default(),
    );
    let lists = Lists::new(
        f.bundled.clone(),
        f.fetched.clone(),
        vec![Source {
            file_name: "ublock.txt".into(),
            url: server.url("/ublock/filters.txt"),
            bundled: false,
            min_rules: MIN_RULES,
            trusted: true,
        }],
    )
    .allow_http_for_tests();
    assert!(lists.is_update_due(NOW), "a list the app does not carry is fetched at once");
    assert!(lists.update_if_due(&client(), NOW).await);
    assert!(lists_block(&lists, "https://part.example/a.js"));
    assert!(lists_block(&lists, "https://main.example/a.js"));
    let asked = server.requests();
    assert_eq!(asked.len(), 2, "one level, and only from the list's own folder: {asked:?}");
    assert!(!lists.is_update_due(NOW + DAY));
}

#[test]
fn a_list_is_known_by_its_header_and_its_length() {
    use super::lists::looks_like_list;
    assert!(looks_like_list(&list(&[]), MIN_RULES));
    assert!(looks_like_list(b"! Title: uBlock filters\n||a.example^\n", 1));
    assert!(looks_like_list(b"\xef\xbb\xbf![Adblock Plus 2.0]\n||a.example^\n", 1));
    assert!(!looks_like_list(b"<html>Captive portal</html>\n||a.example^\n", 1));
    assert!(!looks_like_list(b"[Adblock Plus 2.0]\n", 1));
    assert!(
        !looks_like_list(b"[Adblock Plus 2.0]\n\n   \n\t\n||a.example^\n\n", 2),
        "blank LF lines do not count toward min_rules",
    );
    assert!(looks_like_list(b"[Adblock Plus 2.0]\n\n   \n\t\n||a.example^\n\n", 1));
    assert!(
        !looks_like_list(b"[Adblock Plus 2.0]\r\n\r\n   \r\n\t\r\n||a.example^\r\n\r\n", 2),
        "blank CRLF lines do not count toward min_rules",
    );
    assert!(looks_like_list(b"[Adblock Plus 2.0]\r\n\r\n   \r\n\t\r\n||a.example^\r\n\r\n", 1));
    assert!(looks_like_list(b"! Title: Test\r\n\r\n||a.example^\r\n  \r\n||b.example^\r\n", 2));
}

#[test]
fn only_a_plain_name_beside_the_list_is_included() {
    use super::lists::include_of;
    assert_eq!(include_of("!#include filters-2024.txt"), Some("filters-2024.txt"));
    assert_eq!(include_of("  !#include ubo-link-shorteners.txt  "), Some("ubo-link-shorteners.txt"));
    assert_eq!(include_of("!#include ../badware.txt"), None);
    assert_eq!(include_of("!#include https://evil.example/list.txt"), None);
    assert_eq!(include_of("!#include sub/list.txt"), None);
    assert_eq!(include_of("! #include filters.txt"), None);
}

#[tokio::test]
async fn a_sub_list_that_cannot_be_fetched_keeps_the_lists_in_use_and_leaves_no_temp_files() {
    let f = fixture();
    let server = TestServer::with_files(
        vec![
            ("/ads.txt".into(), list(&["||fresh-ads.example^"])),
            ("/trackers.txt".into(), list(&["||fresh-trackers.example^"])),
            (
                "/ublock/filters.txt".into(),
                b"! Title: uBlock filters\n||main.example^\n!#include missing.txt\n||after.example^\n".to_vec(),
            ),
        ],
        Behaviour::default(),
    );
    let lists = Lists::new(
        f.bundled.clone(),
        f.fetched.clone(),
        vec![
            Source {
                file_name: "ads.txt".into(),
                url: server.url("/ads.txt"),
                bundled: true,
                min_rules: MIN_RULES,
                trusted: false,
            },
            Source {
                file_name: "trackers.txt".into(),
                url: server.url("/trackers.txt"),
                bundled: true,
                min_rules: MIN_RULES,
                trusted: false,
            },
            Source {
                file_name: "ublock.txt".into(),
                url: server.url("/ublock/filters.txt"),
                bundled: false,
                min_rules: 2,
                trusted: true,
            },
        ],
    )
    .allow_http_for_tests();

    assert!(!lists.update_if_due(&client(), NOW).await);
    assert!(lists_block(&lists, "https://bundled-ads.example/a.js"));
    assert!(!lists_block(&lists, "https://fresh-ads.example/a.js"));
    assert!(!lists_block(&lists, "https://main.example/a.js"));
    assert_eq!(lists.last_updated(), None);
    let names: Vec<_> =
        std::fs::read_dir(&f.fetched).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect();
    assert!(names.iter().all(|n| !n.ends_with(".download") && !n.ends_with(".joined")), "{names:?}");
}

#[tokio::test]
async fn ten_sources_and_their_sub_lists_are_fetched_concurrently_within_the_concurrency_cap() {
    let f = fixture();
    let mut files = Vec::new();
    for i in 0..10 {
        let body = if i < 6 {
            format!("! Title: Source {i}\n||source-{i}.example^\n!#include sub-{i}.txt\n||after-{i}.example^\n")
        } else {
            format!("! Title: Source {i}\n||source-{i}.example^\n||extra-{i}.example^\n")
        };
        files.push((format!("/lists/source-{i}.txt"), body.into_bytes()));
        if i < 6 {
            let sub = format!("! Title: Sub {i}\n||sub-{i}.example^\n!#include nested-{i}.txt\n");
            files.push((format!("/lists/sub-{i}.txt"), sub.into_bytes()));
        }
    }
    let server = TestServer::with_files(
        files,
        Behaviour { response_delay: std::time::Duration::from_millis(100), ..Behaviour::default() },
    );
    let sources: Vec<Source> = (0..10)
        .map(|i| Source {
            file_name: format!("source-{i}.txt"),
            url: server.url(&format!("/lists/source-{i}.txt")),
            bundled: false,
            min_rules: 2,
            trusted: false,
        })
        .collect();
    let lists = Lists::new(f.bundled.clone(), f.fetched.clone(), sources).allow_http_for_tests();

    assert!(lists.update_if_due(&client(), NOW).await);

    let peak = server.max_in_flight();
    assert!(peak >= 4, "expected concurrent in-flight requests (>= 4), saw max {peak}");
    assert!(
        peak <= lists::MAX_CONCURRENCY,
        "in-flight requests ({peak}) must not exceed MAX_CONCURRENCY ({})",
        lists::MAX_CONCURRENCY
    );
    let asked = server.requests();
    assert_eq!(asked.len(), 16);
    assert!(asked.iter().all(|r| !r.contains("\ncookie:")), "no Cookie header sent");
    assert!(asked.iter().all(|r| r.contains("\ncache-control: no-cache")), "Cache-Control: no-cache preserved");

    let engine = lists.build_engine(public_suffix_site).unwrap();
    let page = engine.page("https://news.example/");
    for i in 0..10 {
        assert!(engine.should_block(&format!("https://source-{i}.example/a.js"), SCRIPT, &page), "source-{i}");
        if i < 6 {
            assert!(engine.should_block(&format!("https://sub-{i}.example/a.js"), SCRIPT, &page), "sub-{i}");
            assert!(engine.should_block(&format!("https://after-{i}.example/a.js"), SCRIPT, &page), "after-{i}");
        }
    }
    let names: Vec<_> =
        std::fs::read_dir(&f.fetched).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().into_owned()).collect();
    assert!(names.iter().all(|n| !n.ends_with(".download") && !n.ends_with(".joined")), "{names:?}");
}

/// Minimal local HTTP server that answers each path with a configured status, optional `Location` header, and body.
struct RedirectServer {
    port: u16,
    requests: std::sync::Arc<std::sync::Mutex<Vec<String>>>,
}

impl RedirectServer {
    fn start(routes: Vec<(String, u16, Option<String>, Vec<u8>)>) -> RedirectServer {
        use std::io::{BufRead, BufReader, Write};
        use std::net::TcpListener;
        use std::sync::{Arc, Mutex};

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        type Route = (u16, Option<String>, Vec<u8>);
        let routes: Arc<std::collections::HashMap<String, Route>> =
            Arc::new(routes.into_iter().map(|(p, s, loc, b)| (p, (s, loc, b))).collect());
        let requests = Arc::new(Mutex::new(Vec::new()));
        let seen = requests.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let (routes, seen) = (routes.clone(), seen.clone());
                std::thread::spawn(move || {
                    let mut reader = BufReader::new(stream.try_clone().unwrap());
                    let mut line = String::new();
                    if reader.read_line(&mut line).is_err() {
                        return;
                    }
                    let path = line.split_whitespace().nth(1).unwrap_or("/").to_string();
                    loop {
                        let mut header = String::new();
                        if reader.read_line(&mut header).is_ok_and(|n| n == 0) || header == "\r\n" {
                            break;
                        }
                    }
                    seen.lock().unwrap().push(path.clone());
                    let mut stream = stream;
                    match routes.get(&path) {
                        Some((status, location, body)) => {
                            let loc_header =
                                location.as_deref().map_or(String::new(), |l| format!("Location: {l}\r\n"));
                            let head = format!(
                                "HTTP/1.1 {status} OK\r\n{loc_header}Content-Length: {}\r\nConnection: close\r\n\r\n",
                                body.len()
                            );
                            let _ = stream.write_all(head.as_bytes());
                            let _ = stream.write_all(body);
                        }
                        None => {
                            let _ = stream
                                .write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                        }
                    }
                    let _ = stream.flush();
                });
            }
        });
        RedirectServer { port, requests }
    }

    fn url(&self, path: &str) -> String {
        format!("http://127.0.0.1:{}{path}", self.port)
    }

    fn requests(&self) -> Vec<String> {
        self.requests.lock().unwrap().clone()
    }
}

#[tokio::test]
async fn cleartext_urls_are_refused_by_default_and_keep_active_lists() {
    let f = fixture();
    let server = TestServer::with_files(
        vec![
            ("/ads.txt".into(), list(&["||fresh-ads.example^"])),
            ("/trackers.txt".into(), list(&["||fresh-trackers.example^"])),
        ],
        Behaviour::default(),
    );
    let sources = vec![
        Source {
            file_name: "ads.txt".into(),
            url: server.url("/ads.txt"),
            bundled: true,
            min_rules: MIN_RULES,
            trusted: false,
        },
        Source {
            file_name: "trackers.txt".into(),
            url: server.url("/trackers.txt"),
            bundled: true,
            min_rules: MIN_RULES,
            trusted: false,
        },
    ];
    let lists = Lists::new(f.bundled.clone(), f.fetched.clone(), sources);

    assert!(!lists.update_if_due(&client(), NOW).await);
    assert!(server.requests().is_empty(), "cleartext URLs must be rejected before connecting");
    assert!(lists_block(&lists, "https://bundled-ads.example/a.js"));
    assert!(!lists_block(&lists, "https://fresh-ads.example/a.js"));
    assert_eq!(lists.last_updated(), None);
}

#[test]
fn resolve_redirect_refuses_https_to_http_downgrade_and_allows_https_cross_host() {
    let origin = reqwest::Url::parse("https://ublockorigin.github.io/uAssets/filters/filters.txt").unwrap();
    assert_eq!(
        lists::resolve_redirect(&origin, "http://evil.example/filters.txt", true),
        None,
        "HTTPS-to-HTTP downgrade refused with require_https = true",
    );
    assert_eq!(
        lists::resolve_redirect(&origin, "http://evil.example/filters.txt", false),
        None,
        "HTTPS-to-HTTP downgrade refused even with require_https = false",
    );
    assert_eq!(
        lists::resolve_redirect(&origin, "https://cdn.example/uAssets/filters.txt", true).map(String::from),
        Some("https://cdn.example/uAssets/filters.txt".to_string()),
    );
    assert_eq!(
        lists::resolve_redirect(&origin, "/other/filters.txt", true).map(String::from),
        Some("https://ublockorigin.github.io/other/filters.txt".to_string()),
    );
    assert_eq!(lists::resolve_redirect(&origin, "file:///etc/passwd", true), None);
    assert_eq!(lists::resolve_redirect(&origin, "   ", true), None);
}

#[tokio::test]
async fn redirect_chains_up_to_five_hops_succeed_and_over_five_hops_fail_on_primary_and_sublist() {
    let f = fixture();
    let mut main_ok = list(&["||redirected-main.example^"]);
    main_ok.extend_from_slice(b"!#include sub.txt\n");
    let sub_ok = b"! Title: Sub\n||redirected-sub.example^\n".to_vec();

    // 5 hops for primary list + 5 hops for sub-list: must succeed.
    let ok_server = RedirectServer::start(vec![
        ("/ublock/filters.txt".into(), 301, Some("/hop-1".into()), Vec::new()),
        ("/hop-1".into(), 302, Some("/hop-2".into()), Vec::new()),
        ("/hop-2".into(), 303, Some("/hop-3".into()), Vec::new()),
        ("/hop-3".into(), 307, Some("/hop-4".into()), Vec::new()),
        ("/hop-4".into(), 308, Some("/final-main.txt".into()), Vec::new()),
        ("/final-main.txt".into(), 200, None, main_ok.clone()),
        ("/ublock/sub.txt".into(), 302, Some("/sub-1".into()), Vec::new()),
        ("/sub-1".into(), 302, Some("/sub-2".into()), Vec::new()),
        ("/sub-2".into(), 302, Some("/sub-3".into()), Vec::new()),
        ("/sub-3".into(), 302, Some("/sub-4".into()), Vec::new()),
        ("/sub-4".into(), 302, Some("/final-sub.txt".into()), Vec::new()),
        ("/final-sub.txt".into(), 200, None, sub_ok.clone()),
    ]);
    let ok_lists = Lists::new(
        f.bundled.clone(),
        f.fetched.clone(),
        vec![Source {
            file_name: "ublock.txt".into(),
            url: ok_server.url("/ublock/filters.txt"),
            bundled: false,
            min_rules: MIN_RULES,
            trusted: true,
        }],
    )
    .allow_http_for_tests();
    assert!(ok_lists.update_if_due(&client(), NOW).await);
    assert!(lists_block(&ok_lists, "https://redirected-main.example/a.js"));
    assert!(lists_block(&ok_lists, "https://redirected-sub.example/a.js"));

    // 6 hops (> MAX_REDIRECTS) on primary list: must fail without replacing active lists.
    let f_primary = fixture();
    let too_many_primary = RedirectServer::start(vec![
        ("/ads.txt".into(), 302, Some("/h1".into()), Vec::new()),
        ("/h1".into(), 302, Some("/h2".into()), Vec::new()),
        ("/h2".into(), 302, Some("/h3".into()), Vec::new()),
        ("/h3".into(), 302, Some("/h4".into()), Vec::new()),
        ("/h4".into(), 302, Some("/h5".into()), Vec::new()),
        ("/h5".into(), 302, Some("/h6".into()), Vec::new()),
        ("/h6".into(), 200, None, list(&["||too-many-hops.example^"])),
    ]);
    let primary_lists = Lists::new(
        f_primary.bundled.clone(),
        f_primary.fetched.clone(),
        vec![Source {
            file_name: "ads.txt".into(),
            url: too_many_primary.url("/ads.txt"),
            bundled: true,
            min_rules: MIN_RULES,
            trusted: false,
        }],
    )
    .allow_http_for_tests();
    assert!(!primary_lists.update_if_due(&client(), NOW).await);
    assert!(lists_block(&primary_lists, "https://bundled-ads.example/a.js"));
    assert!(!lists_block(&primary_lists, "https://too-many-hops.example/a.js"));
    assert_eq!(primary_lists.last_updated(), None);
    assert!(!too_many_primary.requests().contains(&"/h6".to_string()));

    // 6 hops (> MAX_REDIRECTS) on !#include sub-list: must fail without replacing active lists.
    let f_sub = fixture();
    let too_many_sub = RedirectServer::start(vec![
        ("/ads.txt".into(), 200, None, list(&["||fresh-ads.example^"])),
        ("/ublock/filters.txt".into(), 200, None, main_ok),
        ("/ublock/sub.txt".into(), 302, Some("/s1".into()), Vec::new()),
        ("/s1".into(), 302, Some("/s2".into()), Vec::new()),
        ("/s2".into(), 302, Some("/s3".into()), Vec::new()),
        ("/s3".into(), 302, Some("/s4".into()), Vec::new()),
        ("/s4".into(), 302, Some("/s5".into()), Vec::new()),
        ("/s5".into(), 302, Some("/s6".into()), Vec::new()),
        ("/s6".into(), 200, None, sub_ok),
    ]);
    let sub_lists = Lists::new(
        f_sub.bundled.clone(),
        f_sub.fetched.clone(),
        vec![
            Source {
                file_name: "ads.txt".into(),
                url: too_many_sub.url("/ads.txt"),
                bundled: true,
                min_rules: MIN_RULES,
                trusted: false,
            },
            Source {
                file_name: "ublock.txt".into(),
                url: too_many_sub.url("/ublock/filters.txt"),
                bundled: false,
                min_rules: MIN_RULES,
                trusted: true,
            },
        ],
    )
    .allow_http_for_tests();
    assert!(!sub_lists.update_if_due(&client(), NOW).await);
    assert!(lists_block(&sub_lists, "https://bundled-ads.example/a.js"));
    assert!(!lists_block(&sub_lists, "https://fresh-ads.example/a.js"));
    assert!(!lists_block(&sub_lists, "https://redirected-sub.example/a.js"));
    assert_eq!(sub_lists.last_updated(), None);
    assert!(!too_many_sub.requests().contains(&"/s6".to_string()));
}

#[tokio::test]
async fn http_client_disables_automatic_redirects_and_rejects_bad_redirect_targets() {
    let server = RedirectServer::start(vec![
        ("/ads.txt".into(), 302, Some("ftp://evil.example/ads.txt".into()), Vec::new()),
        ("/ublock/filters.txt".into(), 200, None, b"! Title: uBlock\n||main.example^\n!#include sub.txt\n".to_vec()),
        ("/ublock/sub.txt".into(), 302, Some("ftp://evil.example/sub.txt".into()), Vec::new()),
    ]);
    let client = lists::http_client().unwrap();
    let raw = client.get(server.url("/ads.txt")).send().await.unwrap();
    assert_eq!(raw.status().as_u16(), 302, "dedicated adblock client must not follow redirects automatically");

    let f = fixture();
    let lists = Lists::new(
        f.bundled.clone(),
        f.fetched.clone(),
        vec![Source {
            file_name: "ads.txt".into(),
            url: server.url("/ads.txt"),
            bundled: true,
            min_rules: MIN_RULES,
            trusted: false,
        }],
    )
    .allow_http_for_tests();
    assert!(!lists.update_if_due(&client, NOW).await);
    assert!(lists_block(&lists, "https://bundled-ads.example/a.js"));

    let f_sub = fixture();
    let sub_lists = Lists::new(
        f_sub.bundled.clone(),
        f_sub.fetched.clone(),
        vec![Source {
            file_name: "ublock.txt".into(),
            url: server.url("/ublock/filters.txt"),
            bundled: false,
            min_rules: 1,
            trusted: true,
        }],
    )
    .allow_http_for_tests();
    assert!(!sub_lists.update_if_due(&client, NOW).await);
    assert!(!lists_block(&sub_lists, "https://main.example/a.js"));
}

#[test]
fn retain_unblocked_filters_batch_without_counting_and_preserves_own_document() {
    let b = blocker();
    b.begin_page("https://ads.example/landing");
    let mut items = vec![
        "https://ads.example/landing".to_string(),
        "https://ads.example/frame.html".to_string(),
        "https://cdn.example/frame.html".to_string(),
    ];
    b.retain_unblocked(&mut items, kind::DOCUMENT, |u| u.as_str());
    assert_eq!(items, vec!["https://ads.example/landing", "https://cdn.example/frame.html"]);
    assert_eq!(b.shield().blocked, 0);

    b.begin_page("https://www.news.example/");
    let mut media = vec![
        "https://ads.example/promo.mp4".to_string(),
        "https://cdn.example/story.mp4".to_string(),
        "https://ads.example/bumper.mp4".to_string(),
    ];
    b.retain_unblocked(&mut media, MEDIA, |u| u.as_str());
    assert_eq!(media, vec!["https://cdn.example/story.mp4"]);
    assert_eq!(b.shield().blocked, 0);

    // When ads are allowed on the site, nothing is removed.
    b.settings().set_allowed("news.example", true).unwrap();
    let mut all = vec!["https://ads.example/promo.mp4".to_string(), "https://cdn.example/story.mp4".to_string()];
    b.retain_unblocked(&mut all, MEDIA, |u| u.as_str());
    assert_eq!(all.len(), 2);
}

#[test]
fn begin_page_discards_late_increments_and_stale_page_context_writes() {
    use std::sync::atomic::Ordering;

    let b = blocker();
    // Page A is exempted by `@@||friendly.example^$document`, so its PageContext has `allow_all = true`.
    b.begin_page("https://friendly.example/");
    let eng = b.engine().expect("engine installed");
    let stale_snapshot = b.snapshot_page(&eng).expect("snapshot for friendly.example");
    assert!(stale_snapshot.cached.is_none());
    let stale_context = eng.page(&stale_snapshot.url);
    assert!(stale_context.allow_all);

    // Navigate to Page B where ads are blocked and blocked count resets to 0.
    b.begin_page("https://www.news.example/story");
    assert_eq!(b.shield().blocked, 0);

    // Simulate Page A's in-flight match finishing after `begin_page`:
    // 1. Stale PageContext cache write must be ignored because generation advanced.
    b.cache_page_context(stale_snapshot.generation, &eng, &stale_context);
    // 2. Late increment on Page A's Arc<AtomicU32> must not leak into Page B's count.
    stale_snapshot.blocked.fetch_add(1, Ordering::Relaxed);

    assert_eq!(b.shield().blocked, 0, "late increment from previous page must not affect new page");
    assert!(
        b.should_block("https://ads.example/a.js", SCRIPT),
        "stale allow_all PageContext from previous page must not overwrite new page"
    );
    assert_eq!(b.shield().blocked, 1);
}

#[test]
fn use_engine_refreshes_cached_page_and_hiding_contexts() {
    let b = AdBlocker::new(Settings::in_memory(), sites);
    b.use_engine(engine(&["||old-ad.example^", "news.example##.old-ad"]));
    b.begin_page("https://www.news.example/story");

    // Populate both `page.judged` and `hiding` caches.
    assert!(b.should_block("https://old-ad.example/a.js", SCRIPT));
    assert!(!b.should_block("https://new-ad.example/a.js", SCRIPT));
    assert_eq!(b.hiding_css("https://www.news.example/story", true, []), ".old-ad{display:none!important}\n");

    // Swapping in a new engine invalidates both caches via Arc::ptr_eq.
    b.use_engine(engine(&["||new-ad.example^", "news.example##.new-ad"]));
    assert!(!b.should_block("https://old-ad.example/a.js", SCRIPT));
    assert!(b.should_block("https://new-ad.example/a.js", SCRIPT));
    assert_eq!(b.hiding_css("https://www.news.example/story", true, []), ".new-ad{display:none!important}\n");
}

#[test]
fn scriptlets_for_still_reports_document_started_when_top_and_site_is_allowed() {
    let now = std::sync::Arc::new(std::sync::atomic::AtomicU64::new(1_000_000));
    let b = clocked_blocker(now.clone());
    b.begin_page("https://www.news.example/story");
    b.settings().set_allowed("news.example", true).unwrap();

    // Even when ads are allowed on the site, `top: true` must still notify the guard.
    assert!(b.scriptlets_for("https://www.news.example/story", true).is_empty());

    // Re-enable blocking and verify the guard knows the document is reporting clicks:
    // a click on nothing followed by a cross-site navigation must be blocked and offered.
    b.settings().set_allowed("news.example", false).unwrap();
    b.tapped("", "https://www.news.example/story", true);
    assert_eq!(b.judge_navigation("https://win-a-prize.example/lp", true, false), Verdict::BlockAndOffer);
}

#[test]
fn concurrent_blocker_operations_remain_consistent_without_deadlock() {
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::sync::{Arc, Barrier};

    struct AbortOnPanic(Arc<AtomicBool>);
    impl Drop for AbortOnPanic {
        fn drop(&mut self) {
            if std::thread::panicking() {
                self.0.store(true, Ordering::Release);
            }
        }
    }

    const MIN_ITERS: usize = 64;

    let blocker = Arc::new(AdBlocker::new(Settings::in_memory(), sites));
    blocker.use_engine(engine(&[
        "||ads.example^",
        "||popads.example^$popup",
        "news.example##.sponsor",
        "##.ad-banner",
        "news.example##+js(aopr, ads.init)",
        "@@||friendly.example^$document",
    ]));
    blocker.begin_page("https://www.news.example/story");

    let start = Arc::new(Barrier::new(3));
    let reached = Arc::new(AtomicUsize::new(0));
    let aborted = Arc::new(AtomicBool::new(false));
    let mut handles = Vec::new();

    // Thread 1: cycles begin_page and use_engine.
    {
        let b = blocker.clone();
        let start = start.clone();
        let reached = reached.clone();
        let aborted = aborted.clone();
        handles.push(std::thread::spawn(move || {
            let _guard = AbortOnPanic(aborted.clone());
            let pages = ["https://www.news.example/story", "https://friendly.example/", "https://www.shop.example/"];
            start.wait();
            let mut i = 0usize;
            let mut counted = false;
            while !aborted.load(Ordering::Acquire) && reached.load(Ordering::Acquire) < 3 {
                b.begin_page(pages[i % pages.len()]);
                if i.is_multiple_of(5) {
                    b.use_engine(engine(&[
                        "||ads.example^",
                        "||popads.example^$popup",
                        "news.example##.sponsor",
                        "##.ad-banner",
                        "news.example##+js(aopr, ads.init)",
                        "@@||friendly.example^$document",
                    ]));
                }
                i += 1;
                if !counted && i >= MIN_ITERS {
                    counted = true;
                    reached.fetch_add(1, Ordering::AcqRel);
                }
            }
            i
        }));
    }

    // Thread 2: block + blocks + retain_unblocked.
    {
        let b = blocker.clone();
        let start = start.clone();
        let reached = reached.clone();
        let aborted = aborted.clone();
        handles.push(std::thread::spawn(move || {
            let _guard = AbortOnPanic(aborted.clone());
            start.wait();
            let mut i = 0usize;
            let mut counted = false;
            while !aborted.load(Ordering::Acquire) && reached.load(Ordering::Acquire) < 3 {
                let _ = b.block("https://ads.example/a.js", SCRIPT);
                let _ = b.blocks("https://ads.example/b.mp4", MEDIA);
                let mut batch = vec!["https://ads.example/c.mp4", "https://cdn.example/video.mp4"];
                b.retain_unblocked(&mut batch, MEDIA, |u| u);
                assert!(batch.contains(&"https://cdn.example/video.mp4"));
                i += 1;
                if !counted && i >= MIN_ITERS {
                    counted = true;
                    reached.fetch_add(1, Ordering::AcqRel);
                }
            }
            i
        }));
    }

    // Thread 3: judge_navigation + scriptlets_for + hiding_css.
    {
        let b = blocker.clone();
        let start = start.clone();
        let reached = reached.clone();
        let aborted = aborted.clone();
        handles.push(std::thread::spawn(move || {
            let _guard = AbortOnPanic(aborted.clone());
            start.wait();
            let mut i = 0usize;
            let mut counted = false;
            while !aborted.load(Ordering::Acquire) && reached.load(Ordering::Acquire) < 3 {
                let _ = b.judge_navigation("https://ads.example/landing", false, false);
                let _ = b.scriptlets_for("https://www.news.example/story", true);
                let _ = b.hiding_css("https://www.news.example/story", true, [".ad-banner", ".article"]);
                let _ = b.shield();
                i += 1;
                if !counted && i >= MIN_ITERS {
                    counted = true;
                    reached.fetch_add(1, Ordering::AcqRel);
                }
            }
            i
        }));
    }

    for h in handles {
        let iters = h.join().unwrap();
        assert!(iters >= MIN_ITERS, "worker completed only {iters} iterations (expected at least {MIN_ITERS})");
    }

    // After contention stops, a fresh page starts cleanly with count 0 and accurate matching.
    blocker.begin_page("https://www.news.example/clean");
    assert_eq!(blocker.shield().blocked, 0);
    assert!(blocker.should_block("https://ads.example/final.js", SCRIPT));
    assert_eq!(blocker.shield().blocked, 1);
}

#[test]
fn block_latency_under_concurrent_media_polling_and_hiding_css() {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Barrier};
    use std::time::Instant;

    let real = Lists::new(bundled_dir(), PathBuf::from("/nonexistent"), lists::default_sources())
        .build_engine(public_suffix_site)
        .expect("the lists the app carries");
    let blocker = Arc::new(AdBlocker::new(Settings::in_memory(), public_suffix_site));
    blocker.use_engine(real);
    let page_url = "https://www.theguardian.com/world/2026/oct/10/story";
    blocker.begin_page(page_url);
    // Warm PageContext.
    let _ = blocker.blocks("https://cdn.example/warmup.mp4", MEDIA);

    let media_urls: Vec<String> = (0..200)
        .map(|i| {
            if i % 10 == 0 {
                format!("https://securepubads.g.doubleclick.net/video/ad_{i}.mp4")
            } else {
                format!("https://cdn.theguardian.com/media/segment_{i}.m4s?token=abc{i}")
            }
        })
        .collect();
    let css_names: Vec<String> =
        (0..200).map(|i| if i % 20 == 0 { format!(".ad-slot-{i}") } else { format!(".article-block-{i}") }).collect();

    let ready = Arc::new(Barrier::new(3));
    let stop = Arc::new(AtomicBool::new(false));
    let media_handle = {
        let blocker = blocker.clone();
        let ready = ready.clone();
        let stop = stop.clone();
        let urls = media_urls.clone();
        std::thread::spawn(move || {
            let mut polls = 0usize;
            let mut signaled = false;
            while !signaled || !stop.load(Ordering::Relaxed) {
                let mut batch = urls.clone();
                blocker.retain_unblocked(&mut batch, MEDIA, |u| u.as_str());
                polls += 1;
                if !signaled {
                    signaled = true;
                    ready.wait();
                }
                assert_eq!(batch.len(), 180);
            }
            polls
        })
    };
    let hiding_handle = {
        let blocker = blocker.clone();
        let ready = ready.clone();
        let stop = stop.clone();
        let names = css_names.clone();
        std::thread::spawn(move || {
            let mut polls = 0usize;
            let mut signaled = false;
            while !signaled || !stop.load(Ordering::Relaxed) {
                let _ = blocker.hiding_css(page_url, false, names.iter().map(String::as_str));
                polls += 1;
                if !signaled {
                    signaled = true;
                    ready.wait();
                }
            }
            polls
        })
    };

    // Wait until both background threads have completed an initial poll and are actively contending.
    ready.wait();

    let request_urls = [
        "https://securepubads.g.doubleclick.net/tag/js/gpt.js",
        "https://cdn.theguardian.com/static/app.js",
        "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js?client=ca-pub-1",
        "https://assets.guim.co.uk/javascripts/boot.js",
    ];
    let mut samples_us = Vec::with_capacity(400);
    for i in 0..400 {
        let url = request_urls[i % request_urls.len()];
        let start = Instant::now();
        let _ = blocker.block(url, SCRIPT);
        samples_us.push(start.elapsed().as_micros() as u64);
    }

    stop.store(true, Ordering::Relaxed);
    let media_polls = media_handle.join().unwrap();
    let hiding_polls = hiding_handle.join().unwrap();
    assert!(media_polls >= 1, "media polling thread must have run");
    assert!(hiding_polls >= 1, "hiding CSS polling thread must have run");

    samples_us.sort_unstable();
    let p50 = samples_us[samples_us.len() / 2];
    let p99 = samples_us[(samples_us.len() * 99) / 100];
    let max = *samples_us.last().unwrap();
    eprintln!(
        "block() under contention: p50={p50}us p99={p99}us max={max}us (media_polls={media_polls}, hiding_polls={hiding_polls})"
    );
    assert_eq!(blocker.shield().blocked, 200);
}

//! What a blocked request gets instead of the real file, when a list's rule names a stand-in (`$redirect=noopjs`) or
//! the kind of request calls for one: an empty script that runs, an empty video-ad answer (VAST, VMAP) that a player
//! reads as "no ads" and starts the video at once, a transparent picture, and small scripts of Chaya's own that stand
//! in for ad libraries (Google's IMA video ads, AdSense, its tag manager and Analytics) so a page waiting for them
//! goes on. Those libraries get their stand-ins wherever they are blocked, rule or not ([`stand_in_for`]): a player
//! whose IMA comes back empty can wait for it forever. Everything else blocked gets an empty answer.
//!
//! The phone's `RedirectResources`, ported; a test keeps the two apps' scripts the same.

use super::kind;

/// A stand-in: what kind of file it is, and its bytes.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Resource {
    pub mime: &'static str,
    pub body: &'static [u8],
}

const fn text(mime: &'static str, body: &'static str) -> Resource {
    Resource { mime, body: body.as_bytes() }
}

const NOOP_JS: Resource = text("application/javascript", "(function(){})();");
const NOOP_TEXT: Resource = text("text/plain", "");
const NOOP_HTML: Resource = text("text/html", "<!DOCTYPE html><html><head></head><body></body></html>");
const NOOP_CSS: Resource = text("text/css", "");
const GIF: Resource = Resource {
    mime: "image/gif",
    body: &[
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, 0x80, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff, 0xff,
        0xff, 0x21, 0xf9, 0x04, 0x01, 0x00, 0x00, 0x00, 0x00, 0x2c, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00,
        0x00, 0x02, 0x01, 0x44, 0x00, 0x3b,
    ],
};
const PNG: Resource = Resource {
    mime: "image/png",
    body: &[
        0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52, 0x00, 0x00,
        0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1f, 0x15, 0xc4, 0x89, 0x00, 0x00, 0x00,
        0x0b, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9c, 0x63, 0x60, 0x00, 0x02, 0x00, 0x00, 0x05, 0x00, 0x01, 0x7a, 0x5e,
        0xab, 0x3f, 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82,
    ],
};

/// VAST with no ads in it: the player has nothing to play before the video.
const VAST_2: Resource =
    text("application/xml", r#"<?xml version="1.0" encoding="UTF-8"?><VAST version="2.0"></VAST>"#);
const VAST_3: Resource =
    text("application/xml", r#"<?xml version="1.0" encoding="UTF-8"?><VAST version="3.0"></VAST>"#);
const VAST_4: Resource =
    text("application/xml", r#"<?xml version="1.0" encoding="UTF-8"?><VAST version="4.0"></VAST>"#);
const VMAP: Resource = text(
    "application/xml",
    r#"<?xml version="1.0" encoding="UTF-8"?><vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"></vmap:VMAP>"#,
);

/// Google's IMA video ads, standing in: a player builds its ad loader as usual, and every request for ads answers at
/// once with an ad error, which players take as "no ads" and play the video.
const GOOGLE_IMA: Resource = text(
    "application/javascript",
    r#"(function () {
  'use strict';
  if (window.google && window.google.ima && window.google.ima.AdsLoader) return;
  function Target() { this.l = {}; }
  Target.prototype.addEventListener = function (t, f, c, s) { (this.l[t] = this.l[t] || []).push({ f: f, s: s }); };
  Target.prototype.removeEventListener = function (t, f) { this.l[t] = (this.l[t] || []).filter(function (e) { return e.f !== f; }); };
  Target.prototype.emit = function (t, e) { (this.l[t] || []).slice().forEach(function (x) { try { x.f.call(x.s, e); } catch (err) {} }); };
  function AdError(m) { this.m = m; }
  AdError.prototype.getErrorCode = function () { return 1009; };
  AdError.prototype.getVastErrorCode = function () { return 303; };
  AdError.prototype.getMessage = function () { return this.m; };
  AdError.prototype.getType = function () { return 'adLoadError'; };
  AdError.prototype.getInnerError = function () { return null; };
  AdError.prototype.toString = function () { return 'AdError 1009: ' + this.m; };
  AdError.ErrorCode = {
    VAST_EMPTY_RESPONSE: 1009, UNKNOWN_ERROR: 900, VAST_LOAD_TIMEOUT: 301, VAST_NO_ADS_AFTER_WRAPPER: 303,
    VIDEO_PLAY_ERROR: 400, FAILED_TO_REQUEST_ADS: 1005, ADS_REQUEST_NETWORK_ERROR: 1012, AUTOPLAY_DISALLOWED: 1205,
  };
  AdError.Type = { AD_LOAD: 'adLoadError', AD_PLAY: 'adPlayError' };
  function AdErrorEvent(e, ctx) { this.e = e; this.c = ctx; this.type = 'adError'; }
  AdErrorEvent.prototype.getError = function () { return this.e; };
  AdErrorEvent.prototype.getUserRequestContext = function () { return this.c || {}; };
  AdErrorEvent.Type = { AD_ERROR: 'adError' };
  function Settings() {}
  ['setAutoPlayAdBreaks', 'setCookiesEnabled', 'setDisableCustomPlaybackForIOS10Plus', 'setFeatureFlags',
   'setLocale', 'setNumRedirects', 'setPlayerType', 'setPlayerVersion', 'setPpid', 'setVpaidAllowed',
   'setVpaidMode', 'setSessionId', 'setDisableFlashAds', 'setCompanionBackfill'].forEach(function (n) {
    Settings.prototype[n] = function () {};
  });
  Settings.prototype.getLocale = function () { return 'en'; };
  Settings.prototype.getNumRedirects = function () { return 4; };
  Settings.prototype.getPlayerType = Settings.prototype.getPlayerVersion = Settings.prototype.getPpid = function () { return ''; };
  Settings.prototype.isCookiesEnabled = Settings.prototype.isVpaidAllowed = function () { return false; };
  Settings.prototype.getFeatureFlags = function () { return {}; };
  Settings.VpaidMode = { DISABLED: 0, ENABLED: 1, INSECURE: 2 };
  // Players read these settings' names as they set up: a missing one stops a player before its video.
  Settings.CompanionBackfillMode = { ALWAYS: 'always', ON_MASTER_AD: 'on_master_ad' };
  var settings = new Settings();
  function AdsLoader() { Target.call(this); }
  AdsLoader.prototype = Object.create(Target.prototype);
  AdsLoader.prototype.getSettings = function () { return settings; };
  AdsLoader.prototype.requestAds = function (request, ctx) {
    var self = this;
    setTimeout(function () { self.emit('adError', new AdErrorEvent(new AdError('No ads'), ctx)); }, 0);
  };
  AdsLoader.prototype.contentComplete = function () {};
  AdsLoader.prototype.destroy = function () {};
  AdsLoader.prototype.getVersion = function () { return '3.0'; };
  function AdDisplayContainer() {}
  AdDisplayContainer.prototype.initialize = function () {};
  AdDisplayContainer.prototype.destroy = function () {};
  function AdsRequest() {}
  AdsRequest.prototype.setAdWillAutoPlay = function () {};
  AdsRequest.prototype.setAdWillPlayMuted = function () {};
  AdsRequest.prototype.setContinuousPlayback = function () {};
  function AdsRenderingSettings() {}
  AdsRenderingSettings.AUTO_SCALE = -1;
  function CompanionAdSelectionSettings() {}
  CompanionAdSelectionSettings.CreativeType = { ALL: 'All', FLASH: 'Flash', IMAGE: 'Image' };
  CompanionAdSelectionSettings.ResourceType = { ALL: 'All', HTML: 'Html', IFRAME: 'IFrame', STATIC: 'Static' };
  CompanionAdSelectionSettings.SizeCriteria = {
    IGNORE: 'IgnoreSize', SELECT_EXACT_MATCH: 'SelectExactMatch', SELECT_NEAR_MATCH: 'SelectNearMatch',
  };
  var AdEvent = { Type: {} };
  ['AD_BREAK_FETCH_ERROR', 'AD_BREAK_READY', 'AD_BUFFERING', 'AD_CAN_PLAY', 'AD_METADATA', 'AD_PERIOD_ENDED',
   'AD_PERIOD_STARTED', 'AD_PROGRESS', 'ALL_ADS_COMPLETED', 'CLICK', 'COMPLETE',
   'CONTENT_PAUSE_REQUESTED', 'CONTENT_RESUME_REQUESTED', 'DURATION_CHANGE', 'FIRST_QUARTILE', 'IMPRESSION',
   'INTERACTION', 'LINEAR_CHANGED', 'LOADED', 'LOG', 'MIDPOINT', 'PAUSED', 'RESUMED', 'SKIPPABLE_STATE_CHANGED',
   'SKIPPED', 'STARTED', 'THIRD_QUARTILE', 'USER_CLOSE', 'VIDEO_CLICKED', 'VIDEO_ICON_CLICKED',
   'VIEWABLE_IMPRESSION', 'VOLUME_CHANGED', 'VOLUME_MUTED'].forEach(function (n) {
    AdEvent.Type[n] = n.toLowerCase();
  });
  window.google = window.google || {};
  window.google.ima = {
    AdDisplayContainer: AdDisplayContainer, AdError: AdError, AdErrorEvent: AdErrorEvent, AdEvent: AdEvent,
    AdsLoader: AdsLoader, AdsManagerLoadedEvent: { Type: { ADS_MANAGER_LOADED: 'adsManagerLoaded' } },
    AdsRenderingSettings: AdsRenderingSettings, AdsRequest: AdsRequest, ImaSdkSettings: Settings,
    UiElements: { AD_ATTRIBUTION: 'adAttribution', COUNTDOWN: 'countdown' },
    ViewMode: { NORMAL: 'normal', FULLSCREEN: 'fullscreen' }, settings: settings, VERSION: '3.0',
    OmidVerificationVendor: {}, OmidAccessMode: { DOMAIN: 'domain', FULL: 'full', LIMITED: 'limited' },
    CompanionAdSelectionSettings: CompanionAdSelectionSettings,
  };
})();"#,
);

/// Google AdSense: pages push their ad slots, and nothing is shown.
const ADS_BY_GOOGLE: Resource = text(
    "application/javascript",
    r#"(function () {
  window.adsbygoogle = { loaded: true, push: function () {} };
})();"#,
);

/// Google Publisher Tag and anything else a page calls in a chain (`googletag.pubads().setTargeting(...)`): every
/// call answers with something that takes any further call, and queued work (`googletag.cmd.push(fn)`) runs.
const GOOGLE_TAG: Resource = text(
    "application/javascript",
    r#"(function () {
  var any = new Proxy(function () {}, {
    get: function (t, k) { return k === 'then' ? undefined : k === Symbol.toPrimitive ? function () { return ''; } : any; },
    apply: function () { return any; },
  });
  var run = function (f) { try { if (typeof f === 'function') f(); } catch (e) {} };
  var queue = (window.googletag && window.googletag.cmd) || [];
  var tag = new Proxy({ apiReady: true, pubadsReady: true, cmd: { push: function () { Array.prototype.forEach.call(arguments, run); return 0; } } }, {
    get: function (t, k) { return k in t ? t[k] : any; },
  });
  window.googletag = tag;
  if (Array.isArray(queue)) queue.forEach(run);
})();"#,
);

/// Google Analytics and Tag Manager: their calls do nothing, but a page waiting on their callback goes on.
const ANALYTICS: Resource = text(
    "application/javascript",
    r#"(function () {
  function callback(args) {
    for (var i = 0; i < args.length; i++) {
      var a = args[i];
      if (a && typeof a === 'object') {
        var f = a.hitCallback || a.eventCallback || a.event_callback;
        if (typeof f === 'function') setTimeout(f, 1);
      }
    }
  }
  var ga = function () { callback(arguments); };
  ga.create = function () { return { get: function () {}, set: function () {}, send: function () {} }; };
  ga.getByName = function () { return null; };
  ga.getAll = function () { return []; };
  ga.loaded = true;
  window.ga = window.ga || ga;
  window.gtag = window.gtag || function () { callback(arguments); };
  var layer = window.dataLayer = window.dataLayer || [];
  var push = layer.push;
  layer.push = function () { callback(arguments); return push.apply(layer, arguments); };
  layer.forEach(function (a) { callback([a]); });
})();"#,
);

/// Every stand-in, by each name the lists use for it.
const BY_NAME: &[(&[&str], Resource)] = &[
    (
        &[
            "noopjs",
            "noop.js",
            "noop-0.1s.js",
            "fingerprint2.js",
            "prebid-ads.js",
            "amazon_apstag.js",
            "amazon_ads.js",
            "nobab.js",
            "nofab.js",
            "popads.js",
            "popads-dummy.js",
        ],
        NOOP_JS,
    ),
    (&["nooptext", "noop.txt", "empty", "noop.json"], NOOP_TEXT),
    (&["noopframe", "noop.html"], NOOP_HTML),
    (&["noop.css", "noopcss"], NOOP_CSS),
    (&["1x1.gif", "1x1-transparent.gif"], GIF),
    (&["2x2.png", "2x2-transparent.png", "3x2.png", "3x2-transparent.png", "32x32.png", "32x32-transparent.png"], PNG),
    (&["noop-vast2.xml", "noopvast-2.0"], VAST_2),
    (&["noop-vast3.xml", "noopvast-3.0"], VAST_3),
    (&["noop-vast4.xml", "noopvast-4.0"], VAST_4),
    (&["noop-vmap1.0.xml", "noop-vmap1.xml", "noopvmap-1.0"], VMAP),
    (&["google-ima.js", "google-ima3"], GOOGLE_IMA),
    (
        &["googlesyndication_adsbygoogle.js", "googlesyndication.com/adsbygoogle.js", "googlesyndication-adsbygoogle"],
        ADS_BY_GOOGLE,
    ),
    (&["googletagservices_gpt.js", "googletagservices.com/gpt.js", "googletagservices-gpt"], GOOGLE_TAG),
    (
        &[
            "google-analytics_analytics.js",
            "google-analytics.com/analytics.js",
            "google-analytics_ga.js",
            "google-analytics.com/ga.js",
            "googletagmanager_gtm.js",
            "googletagmanager.com/gtm.js",
            "google-analytics-ga",
        ],
        ANALYTICS,
    ),
];

/// The ad libraries pages wait for, by host and path, and the stand-in each gets when blocked.
const STAND_INS: [(&str, &str); 9] = [
    ("imasdk.googleapis.com/js/sdkloader/ima3.js", "google-ima.js"),
    ("imasdk.googleapis.com/js/sdkloader/ima3_debug.js", "google-ima.js"),
    ("pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "googlesyndication_adsbygoogle.js"),
    ("securepubads.g.doubleclick.net/tag/js/gpt.js", "googletagservices_gpt.js"),
    ("www.googletagservices.com/tag/js/gpt.js", "googletagservices_gpt.js"),
    ("www.google-analytics.com/analytics.js", "google-analytics_analytics.js"),
    ("www.google-analytics.com/ga.js", "google-analytics_analytics.js"),
    ("www.googletagmanager.com/gtm.js", "googletagmanager_gtm.js"),
    ("www.googletagmanager.com/gtag/js", "googletagmanager_gtm.js"),
];

/// The stand-in named `name`, when Chaya has one.
pub fn named(name: &str) -> Option<Resource> {
    BY_NAME.iter().find(|(names, _)| names.contains(&name)).map(|(_, resource)| *resource)
}

/// The stand-in a blocked script at `url` gets without a rule naming one: one of the ad libraries, or None.
pub fn stand_in_for(url: &str) -> Option<&'static str> {
    let address = url.split_once("://").map_or(url, |(_, rest)| rest);
    let address = address.split(['#', '?']).next().unwrap_or("").to_lowercase();
    STAND_INS.iter().find(|(at, _)| *at == address).map(|(_, name)| *name)
}

/// What a blocked request for `url`, of kind `kind`, gets: the stand-in `redirect` names when Chaya has it (or an
/// empty script that runs, for a script), the stand-in for an ad library ([`stand_in_for`]), or None for an empty
/// answer.
pub fn answer(redirect: Option<&str>, kind: u16, url: &str) -> Option<Resource> {
    if let Some(resource) = redirect.and_then(named) {
        return Some(resource);
    }
    if kind == kind::SCRIPT && redirect.is_some() {
        return Some(NOOP_JS);
    }
    if kind == kind::SCRIPT || kind == kind::UNKNOWN {
        return stand_in_for(url).and_then(named);
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The phone's stand-ins, which these are a copy of.
    const PHONE: &str = include_str!("../../../../app/src/main/java/com/chaya/app/adblock/RedirectResources.kt");

    fn squeezed(text: &str) -> String {
        text.chars().filter(|c| !c.is_whitespace()).collect()
    }

    #[test]
    fn the_stand_ins_are_the_phones() {
        let phone = squeezed(PHONE);
        for (names, resource) in BY_NAME {
            for name in *names {
                assert!(phone.contains(&format!("\"{name}\"")), "{name} is not one of the phone's stand-ins");
            }
            if resource.mime == "application/javascript" {
                let body = squeezed(std::str::from_utf8(resource.body).unwrap());
                assert!(phone.contains(&body), "{} differs from the phone's", names[0]);
            }
        }
        for (address, name) in STAND_INS {
            assert!(phone.contains(&format!("\"{address}\"to\"{name}\"")), "{address} is not the phone's");
        }
    }

    #[test]
    fn a_rule_names_its_stand_in_and_ad_libraries_get_theirs() {
        assert_eq!(answer(Some("noopjs"), kind::SCRIPT, "https://ads.example/a.js"), Some(NOOP_JS));
        assert_eq!(answer(Some("noop-vast4.xml"), kind::XHR, "https://ads.example/vast"), Some(VAST_4));
        // A stand-in Chaya does not have: a script still gets one that runs, anything else nothing.
        assert_eq!(answer(Some("unknown.js"), kind::SCRIPT, "https://ads.example/a.js"), Some(NOOP_JS));
        assert_eq!(answer(Some("unknown.js"), kind::IMAGE, "https://ads.example/a.png"), None);
        // IMA blocked by a rule naming nothing: the player still gets an IMA that says "no ads".
        let ima = "https://imasdk.googleapis.com/js/sdkloader/ima3.js?v=1";
        assert_eq!(answer(None, kind::SCRIPT, ima), Some(GOOGLE_IMA));
        assert_eq!(answer(None, kind::IMAGE, ima), None);
        assert_eq!(answer(None, kind::SCRIPT, "https://ads.example/a.js"), None);
    }
}

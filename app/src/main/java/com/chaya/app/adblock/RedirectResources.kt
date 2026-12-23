package com.chaya.app.adblock

import android.util.Base64
import android.webkit.WebResourceResponse
import com.chaya.app.adblock.engine.RequestType
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * What a blocked request gets instead of the real file, when a list's rule names a stand-in (`$redirect=noopjs`) or
 * the kind of request calls for one: an empty script that runs, an empty video-ad answer (VAST, VMAP) that a player
 * reads as "no ads" and starts the video at once, a transparent picture, and small scripts of Chaya's own that stand
 * in for ad libraries (Google's IMA video ads, AdSense, its tag manager and Analytics) so a page waiting for them goes
 * on. Those libraries get their stand-ins wherever they are blocked, rule or not ([STAND_INS]): a player whose IMA
 * comes back empty can wait for it forever. Everything else blocked gets an empty answer.
 */
internal object RedirectResources {

    class Resource(val mime: String, val body: ByteArray)

    private fun text(mime: String, body: String) = Resource(mime, body.toByteArray())

    private val noopJs = text("application/javascript", "(function(){})();")
    private val noopText = text("text/plain", "")
    private val noopHtml = text("text/html", "<!DOCTYPE html><html><head></head><body></body></html>")
    private val gif = Resource("image/gif", Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", Base64.DEFAULT))
    private val png = Resource(
        "image/png",
        Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGNgAAIAAAUAAXpeqz8AAAAASUVORK5CYII=", Base64.DEFAULT),
    )

    /** VAST with no ads in it: the player has nothing to play before the video. */
    fun emptyVast(version: String) = text("application/xml", """<?xml version="1.0" encoding="UTF-8"?><VAST version="$version"></VAST>""")

    private val emptyVmap = text(
        "application/xml",
        """<?xml version="1.0" encoding="UTF-8"?><vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"></vmap:VMAP>""",
    )

    /**
     * Google's IMA video ads, standing in: a player builds its ad loader as usual, and every request for ads answers
     * at once with an ad error, which players take as "no ads" and play the video.
     */
    private val googleIma = text(
        "application/javascript",
        """
        (function () {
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
        })();
        """.trimIndent(),
    )

    /** Google AdSense: pages push their ad slots, and nothing is shown. */
    private val adsByGoogle = text(
        "application/javascript",
        """
        (function () {
          window.adsbygoogle = { loaded: true, push: function () {} };
        })();
        """.trimIndent(),
    )

    /**
     * Google Publisher Tag and anything else a page calls in a chain (`googletag.pubads().setTargeting(...)`): every
     * call answers with something that takes any further call, and queued work (`googletag.cmd.push(fn)`) runs.
     */
    private val googleTag = text(
        "application/javascript",
        """
        (function () {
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
        })();
        """.trimIndent(),
    )

    /** Google Analytics and Tag Manager: their calls do nothing, but a page waiting on their callback goes on. */
    private val analytics = text(
        "application/javascript",
        """
        (function () {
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
        })();
        """.trimIndent(),
    )

    private val byName: Map<String, Resource> = buildMap {
        fun put(resource: Resource, vararg names: String) = names.forEach { put(it, resource) }
        put(noopJs, "noopjs", "noop.js", "noop-0.1s.js", "fingerprint2.js", "prebid-ads.js", "amazon_apstag.js", "amazon_ads.js",
            "nobab.js", "nofab.js", "popads.js", "popads-dummy.js")
        put(noopText, "nooptext", "noop.txt", "empty", "noop.json")
        put(noopHtml, "noopframe", "noop.html")
        put(text("text/css", ""), "noop.css", "noopcss")
        put(gif, "1x1.gif", "1x1-transparent.gif")
        put(png, "2x2.png", "2x2-transparent.png", "3x2.png", "3x2-transparent.png", "32x32.png", "32x32-transparent.png")
        put(emptyVast("2.0"), "noop-vast2.xml", "noopvast-2.0")
        put(emptyVast("3.0"), "noop-vast3.xml", "noopvast-3.0")
        put(emptyVast("4.0"), "noop-vast4.xml", "noopvast-4.0")
        put(emptyVmap, "noop-vmap1.0.xml", "noop-vmap1.xml", "noopvmap-1.0")
        put(googleIma, "google-ima.js", "google-ima3")
        put(adsByGoogle, "googlesyndication_adsbygoogle.js", "googlesyndication.com/adsbygoogle.js", "googlesyndication-adsbygoogle")
        put(googleTag, "googletagservices_gpt.js", "googletagservices.com/gpt.js", "googletagservices-gpt")
        put(
            analytics,
            "google-analytics_analytics.js", "google-analytics.com/analytics.js", "google-analytics_ga.js",
            "google-analytics.com/ga.js", "googletagmanager_gtm.js", "googletagmanager.com/gtm.js", "google-analytics-ga",
        )
    }

    /** The stand-in named [name], when Chaya has one. */
    fun named(name: String): Resource? = byName[name]

    /** The ad libraries pages wait for, by host and path, and the stand-in each gets when blocked. */
    private val STAND_INS = mapOf(
        "imasdk.googleapis.com/js/sdkloader/ima3.js" to "google-ima.js",
        "imasdk.googleapis.com/js/sdkloader/ima3_debug.js" to "google-ima.js",
        "pagead2.googlesyndication.com/pagead/js/adsbygoogle.js" to "googlesyndication_adsbygoogle.js",
        "securepubads.g.doubleclick.net/tag/js/gpt.js" to "googletagservices_gpt.js",
        "www.googletagservices.com/tag/js/gpt.js" to "googletagservices_gpt.js",
        "www.google-analytics.com/analytics.js" to "google-analytics_analytics.js",
        "www.google-analytics.com/ga.js" to "google-analytics_analytics.js",
        "www.googletagmanager.com/gtm.js" to "googletagmanager_gtm.js",
        "www.googletagmanager.com/gtag/js" to "googletagmanager_gtm.js",
    )

    /** The stand-in a blocked script at [url] gets without a rule naming one: one of [STAND_INS], or null. */
    fun standInFor(url: String): String? {
        val address = url.substringAfter("://").substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
        return STAND_INS[address]
    }

    /**
     * The answer to a blocked request for [url] of kind [type]: the stand-in [redirect] names when Chaya has it (or
     * an empty script that runs, for a script), the stand-in for an ad library ([standInFor]), else an empty answer.
     * [origin] is the page's (the request's Origin header), so a page's own request (fetch, XMLHttpRequest) may read
     * the stand-in.
     */
    fun answer(redirect: String?, type: Int, origin: String?, url: String): WebResourceResponse {
        val library = if (type == RequestType.SCRIPT || type == RequestType.UNKNOWN) standInFor(url) else null
        val resource = redirect?.let(byName::get)
            ?: if (type == RequestType.SCRIPT && redirect != null) noopJs else library?.let(byName::get)
        if (resource == null) {
            return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        val headers = buildMap {
            put("Cache-Control", "no-store")
            if (!origin.isNullOrEmpty() && origin != "null") {
                put("Access-Control-Allow-Origin", origin)
                put("Access-Control-Allow-Credentials", "true")
            } else {
                put("Access-Control-Allow-Origin", "*")
            }
        }
        return WebResourceResponse(resource.mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(resource.body))
    }
}

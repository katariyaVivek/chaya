(function () {
  if (window.__chayaInjected) return;
  window.__chayaInjected = true;

  var reported = {};
  var scanTimer = null;

  // sends a direct media report only when the main document received its native capability
  function postMedia(url, tagName, typeAttr) {
    var capability = window.__chayaBridgeCapability;
    var bridge = window.ChayaBridge;
    if (!capability || !bridge || !bridge.onMediaDetectedWithType) return false;
    try {
      bridge.onMediaDetectedWithType(capability, url, tagName, typeAttr);
      return true;
    } catch (_e) {
      return false;
    }
  }

  // sends an opt-in unknown endpoint only when the main document received its native capability
  function postMediaCandidate(url, tagName) {
    var capability = window.__chayaBridgeCapability;
    var bridge = window.ChayaBridge;
    if (!capability || !bridge || !bridge.onMediaCandidate) return false;
    try {
      bridge.onMediaCandidate(capability, url, tagName);
      return true;
    } catch (_e) {
      return false;
    }
  }

  function isHttp(u) {
    return typeof u === 'string' && (u.indexOf('http://') === 0 || u.indexOf('https://') === 0);
  }

  function absolute(u) {
    try { return new URL(u, location.href).href; } catch (_e) { return null; }
  }

  function looksLikeMedia(u) {
    try {
      var p = new URL(u, location.href).pathname.toLowerCase();
      return /\.(m3u8|mpd|mp4|m4v|webm|mov|mkv|avi|wmv|3gp|mp3|m4a|aac|ogg|oga|opus|wav|flac|mka|ts)$/.test(p);
    } catch (_e) { return false; }
  }

  // stream pieces are never whole files; mirrors MediaUrlClassifier.isSegment on the native side
  function isSegment(u) {
    try {
      var path = new URL(u, location.href).pathname;
      var name = path.substring(path.lastIndexOf('/') + 1).toLowerCase();
      if (/\.(ts|m4s|cmfv|cmfa|m4f)$/.test(name)) return true;
      return /(^|[-_.])(seg|segment|chunk|frag|fragment)[-_]?\d+/.test(name) ||
        /(^|[-_.])init([-_.]|$)/.test(name);
    } catch (_e) { return false; }
  }

  function sendMedia(rawUrl, tagName, typeAttr) {
    if (!rawUrl) return;
    var url = absolute(rawUrl);
    if (!isHttp(url)) return;              // skip blob:, data:, about:, ...
    if (reported[url] || isSegment(url)) return;
    if (postMedia(url, tagName || '', typeAttr || '')) {
      reported[url] = true;
    }
  }

  // ---- page and player hints for ranking and naming (read-only DOM, no network) ----

  var watchedPlayers = [];
  var pageMetaTimer = null;
  var lastPageMetaJson = '';
  var AD_TOKEN = /(^|[\s_-])(ad|ads|advert|advertisement|adunit|adslot|adcontainer|preroll|midroll|postroll|sponsor|sponsored|promo|ima|vast|vpaid|outstream|dfp|gpt)([\s_-]|$)/i;

  function clip(value, max) {
    return typeof value === 'string' ? value.replace(/\s+/g, ' ').trim().slice(0, max) : '';
  }

  function httpUrlOrNull(value) {
    if (typeof value !== 'string' || !value) return null;
    var url = absolute(value);
    return isHttp(url) ? url : null;
  }

  // remembers each media element once and re-reports hints when its playback state changes
  function watchPlayer(el) {
    if (watchedPlayers.indexOf(el) < 0) watchedPlayers.push(el);
    if (el.__chayaWatched) return;
    el.__chayaWatched = true;
    ['loadedmetadata', 'durationchange', 'play', 'playing', 'pause', 'emptied'].forEach(function (type) {
      el.addEventListener(type, schedulePageMeta);
    });
  }

  // walks out through shadow roots so ad slots wrapping custom players are still recognized
  function inAdContainer(el) {
    var node = el;
    for (var depth = 0; node && depth < 10; depth++) {
      if (node.nodeType === 1) {
        var cls = typeof node.className === 'string' ? node.className : (node.getAttribute('class') || '');
        if (AD_TOKEN.test(node.id || '') || AD_TOKEN.test(cls)) return true;
        if (node.hasAttribute('data-ad') || node.hasAttribute('data-ad-slot')) return true;
      }
      node = node.parentNode || node.host || null;
    }
    return false;
  }

  function titleHint(el) {
    var title = el.getAttribute('title') || el.getAttribute('aria-label') || el.getAttribute('data-title') || '';
    if (!title && el.closest) {
      var figure = el.closest('figure');
      var caption = figure && figure.querySelector('figcaption');
      if (caption) title = caption.textContent || '';
    }
    return clip(title, 200) || null;
  }

  function playerMeta(el) {
    var rect = el.getBoundingClientRect();
    var style = window.getComputedStyle ? window.getComputedStyle(el) : null;
    var visible = rect.width > 0 && rect.height > 0 && (!style ||
      (style.display !== 'none' && style.visibility !== 'hidden' && parseFloat(style.opacity || '1') > 0.05));
    var src = el.currentSrc || el.src || '';
    var duration = el.duration;
    return {
      src: httpUrlOrNull(src),
      blob: src.indexOf('blob:') === 0,
      audio: el.tagName === 'AUDIO',
      w: Math.round(rect.width),
      h: Math.round(rect.height),
      visible: visible,
      duration: (typeof duration === 'number' && isFinite(duration) && duration > 0) ? duration : null,
      vw: el.videoWidth || null,
      vh: el.videoHeight || null,
      playing: !el.paused && !el.ended,
      played: !!(el.played && el.played.length > 0),
      muted: !!el.muted,
      autoplay: !!el.autoplay,
      loop: !!el.loop,
      controls: !!el.controls,
      poster: httpUrlOrNull(el.getAttribute('poster') || ''),
      title: titleHint(el),
      ad: inAdContainer(el)
    };
  }

  function findVideoObject(node, depth) {
    if (!node || typeof node !== 'object' || depth > 5) return null;
    if (Array.isArray(node)) {
      for (var i = 0; i < node.length && i < 50; i++) {
        var found = findVideoObject(node[i], depth + 1);
        if (found) return found;
      }
      return null;
    }
    var type = node['@type'];
    if (type === 'VideoObject' || (Array.isArray(type) && type.indexOf('VideoObject') >= 0)) return node;
    return findVideoObject(node['@graph'], depth + 1) ||
      findVideoObject(node.video, depth + 1) ||
      findVideoObject(node.mainEntity, depth + 1);
  }

  var jsonLdDirty = true;
  var jsonLdUrl = '';
  var jsonLdResult = null;
  var jsonLdEntries = typeof WeakMap === 'function' ? new WeakMap() : null;

  function jsonLdVideo() {
    var href = location.href;
    if (!jsonLdDirty && jsonLdUrl === href) return jsonLdResult;
    jsonLdDirty = false;
    jsonLdUrl = href;
    jsonLdResult = null;
    var scripts = document.querySelectorAll('script[type="application/ld+json"]');
    for (var i = 0; i < scripts.length && i < 10; i++) {
      var script = scripts[i];
      var text = script.textContent || '';
      var len = text.length;
      var cached = jsonLdEntries ? jsonLdEntries.get(script) : null;
      var found;
      if (cached && cached.len === len) {
        found = cached.video;
      } else {
        found = null;
        try {
          found = findVideoObject(JSON.parse(text || 'null'), 0);
        } catch (_e) {}
        if (jsonLdEntries) jsonLdEntries.set(script, { len: len, video: found });
      }
      if (found) {
        jsonLdResult = found;
        return found;
      }
    }
    return null;
  }

  // What the page is headed with ("The Incomer"), for a page whose title is the site's slogan: its one shown h1,
  // or else the biggest text near the top of the screen, which is how a show's page names it above the player
  // whatever its markup (many sites style a plain div rather than use a heading).
  function mainHeading() {
    var shown = [];
    var h1s = document.querySelectorAll('h1');
    for (var i = 0; i < h1s.length; i++) if (isShown(h1s[i])) shown.push(h1s[i]);
    if (shown.length === 1) return { value: clip(shown[0].textContent || '', 200), el: shown[0] };
    if (!document.body || !document.createTreeWalker) return { value: '', el: null };

    var top = (window.innerHeight || 800) * 0.4;
    var best = '', bestEl = null, bestSize = 0, looked = 0, node;
    var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    for (node = walker.nextNode(); node && looked < 1500; node = walker.nextNode()) {
      looked++;
      if (!node.nodeValue || node.nodeValue.trim().length < 2) continue;
      var el = node.parentElement;
      if (!el || el.closest('script, style, noscript, button, select, option, label, input, textarea')) continue;
      var text = clip(el.textContent || '', 200);
      if (text.length < 2 || text.length > 120) continue;
      var box = el.getBoundingClientRect();
      if (box.width === 0 || box.height === 0 || box.top < 0 || box.top > top) continue;
      var style = window.getComputedStyle(el);
      if (style.visibility === 'hidden' || style.display === 'none') continue;
      var size = parseFloat(style.fontSize) || 0;
      if (size > bestSize) { best = text; bestEl = el; bestSize = size; }
    }
    // Ordinary body text is not a name.
    return bestSize >= 18 ? { value: best, el: bestEl } : { value: '', el: null };
  }

  // Recomputes the main heading only on navigation, heading/top-level mutations, or one bounded post-load check
  // when no heading was found yet.
  var headingCache = { url: '', value: '', el: null };
  var headingDirty = true;
  var headingPostLoadChecked = false;
  var headingPostLoadTimer = null;
  // A page goes on drawing its name for a while after it loads or changes route: a bigger name can appear deeper
  // in the page than the rules above see. While it settles, the page changing looks again, at most every 3 seconds;
  // once settled (a chat or a ticker still changing it), only a change to the name already found does.
  var HEADING_SETTLE_MS = 10000;
  var HEADING_RELOOK_MS = 3000;
  var headingSettleUntil = Date.now() + HEADING_SETTLE_MS;
  var headingLookedAt = 0;
  var headingRelookTimer = null;

  function scheduleHeadingRelook() {
    if (headingRelookTimer || Date.now() > headingSettleUntil) return;
    headingRelookTimer = setTimeout(function () {
      headingRelookTimer = null;
      headingDirty = true;
      schedulePageMeta();
    }, Math.max(0, headingLookedAt + HEADING_RELOOK_MS - Date.now()));
  }

  // The name found was rewritten where it stands ("Loading…", then the show's name).
  function headingTextChanged() {
    var el = headingCache.el;
    return !!el && el.isConnected !== false && clip(el.textContent || '', 200) !== headingCache.value;
  }

  function cancelHeadingPostLoadCheck() {
    if (headingPostLoadTimer) {
      clearTimeout(headingPostLoadTimer);
      headingPostLoadTimer = null;
    }
  }

  function invalidateHeading(resetPostLoad) {
    headingDirty = true;
    if (resetPostLoad) {
      headingPostLoadChecked = false;
      cancelHeadingPostLoadCheck();
      headingSettleUntil = Date.now() + HEADING_SETTLE_MS;
    }
  }

  function cachedMainHeading() {
    var href = location.href;
    if (headingCache.url !== href) {
      invalidateHeading(true);
    } else if (headingCache.el && headingCache.el.isConnected === false) {
      headingDirty = true;
    }
    if (headingDirty) {
      headingDirty = false;
      headingLookedAt = Date.now();
      var found = mainHeading();
      headingCache = { url: href, value: found.value, el: found.el };
      if (headingCache.value) {
        cancelHeadingPostLoadCheck();
      } else if (!headingPostLoadChecked) {
        headingPostLoadChecked = true;
        headingPostLoadTimer = setTimeout(function () {
          headingPostLoadTimer = null;
          if (!headingCache.value) {
            headingDirty = true;
            schedulePageMeta();
          }
        }, 1500);
      }
    }
    return headingCache.value;
  }

  function isShown(el) {
    if (!el.getClientRects || !el.getClientRects().length) return false;
    var style = window.getComputedStyle(el);
    return style.visibility !== 'hidden' && style.display !== 'none' && (el.textContent || '').trim() !== '';
  }

  function metaContent(selector) {
    var node = document.querySelector(selector);
    return node ? (node.getAttribute('content') || '') : '';
  }

  function firstString(value) {
    if (typeof value === 'string') return value;
    if (Array.isArray(value)) {
      for (var i = 0; i < value.length; i++) {
        if (typeof value[i] === 'string') return value[i];
      }
    }
    if (value && typeof value === 'object' && typeof value.url === 'string') return value.url;
    return '';
  }

  function collectPageMeta() {
    var ld = jsonLdVideo();
    var videoUrls = [];
    ['meta[property="og:video:secure_url"]', 'meta[property="og:video:url"]',
      'meta[property="og:video"]', 'meta[name="twitter:player:stream"]'].forEach(function (selector) {
      var url = httpUrlOrNull(metaContent(selector));
      if (url && videoUrls.indexOf(url) < 0) videoUrls.push(url);
    });
    var ldUrl = ld && httpUrlOrNull(firstString(ld.contentUrl));
    if (ldUrl && videoUrls.indexOf(ldUrl) < 0) videoUrls.push(ldUrl);

    var players = [];
    var connectedPlayers = [];
    for (var i = 0; i < watchedPlayers.length; i++) {
      var player = watchedPlayers[i];
      if (player.isConnected === false) continue;
      connectedPlayers.push(player);
      try { players.push(playerMeta(player)); } catch (_e) {}
    }
    watchedPlayers = connectedPlayers;
    players.sort(function (a, b) { return (b.w * b.h) - (a.w * a.h); });

    return {
      title: clip(document.title, 300),
      ogTitle: clip(metaContent('meta[property="og:title"]'), 300),
      siteName: clip(metaContent('meta[property="og:site_name"]'), 120),
      heading: cachedMainHeading(),
      ogImage: httpUrlOrNull(metaContent('meta[property="og:image"]')),
      videoUrls: videoUrls.slice(0, 8),
      ldName: ld ? clip(firstString(ld.name), 300) : '',
      ldThumbnail: ld ? httpUrlOrNull(firstString(ld.thumbnailUrl)) : null,
      ldDuration: ld ? clip(firstString(ld.duration), 40) : '',
      players: players.slice(0, 8)
    };
  }

  // reports only from the capability-holding main document, and only when something changed
  function postPageMeta() {
    pageMetaTimer = null;
    var capability = window.__chayaBridgeCapability;
    var bridge = window.ChayaBridge;
    if (!capability || !bridge || !bridge.onPageMeta) return;
    try {
      var meta = collectPageMeta();
      var json = JSON.stringify(meta);
      if (json.length > 30000) {
        meta.players = meta.players.slice(0, 2);
        json = JSON.stringify(meta);
        if (json.length > 30000) return;
      }
      if (json === lastPageMetaJson) return;
      lastPageMetaJson = json;
      bridge.onPageMeta(capability, json);
    } catch (_e) {}
  }

  // coalesces bursts of media events and DOM mutations into one report
  function schedulePageMeta() {
    if (pageMetaTimer) return;
    pageMetaTimer = setTimeout(postPageMeta, 750);
  }

  var observedShadowRoots = typeof WeakSet === 'function' ? new WeakSet() : null;
  var observedDocuments = typeof WeakSet === 'function' ? new WeakSet() : null;
  var watchedIframes = typeof WeakSet === 'function' ? new WeakSet() : null;
  var pendingRoots = typeof Set === 'function' ? new Set() : [];
  var lastSeenHref = location.href;

  function hasTracked(set, key, flag) {
    return set ? set.has(key) : !!key[flag];
  }

  function markTracked(set, key, flag) {
    if (set) set.add(key);
    else key[flag] = true;
  }

  function queueRoot(node) {
    if (!node) return;
    if (node.nodeType !== 1 && node.nodeType !== 9 && node.nodeType !== 11) return;
    if (typeof Set === 'function') {
      pendingRoots.add(node);
    } else if (pendingRoots.indexOf(node) < 0) {
      pendingRoots.push(node);
    }
    scheduleScan();
  }

  function drainPendingRoots() {
    var list;
    if (typeof Set === 'function') {
      list = Array.from(pendingRoots);
      pendingRoots.clear();
    } else {
      list = pendingRoots;
      pendingRoots = [];
    }
    return list;
  }

  function inspectMediaElement(el) {
    watchPlayer(el);
    var src = el.currentSrc || el.src;
    if (src) {
      sendMedia(src, el.tagName, '');
    } else {
      var sources = el.querySelectorAll('source');
      for (var j = 0; j < sources.length; j++) {
        if (sources[j].getAttribute('src')) {
          sendMedia(sources[j].getAttribute('src'), 'source', sources[j].getAttribute('type'));
        }
      }
    }
    if (el.shadowRoot) {
      observeShadowRoot(el.shadowRoot);
      scanSubtree(el.shadowRoot);
    }
  }

  function inspectSourceElement(s) {
    var parent = s.parentElement;
    if (parent && (parent.tagName === 'VIDEO' || parent.tagName === 'AUDIO')) {
      inspectMediaElement(parent);
    } else if (s.getAttribute('src')) {
      sendMedia(s.getAttribute('src'), 'source', s.getAttribute('type'));
    }
    if (s.shadowRoot) {
      observeShadowRoot(s.shadowRoot);
      scanSubtree(s.shadowRoot);
    }
  }

  function watchIframe(frame) {
    if (!frame) return;
    if (!hasTracked(watchedIframes, frame, '__chayaIframeWatched')) {
      markTracked(watchedIframes, frame, '__chayaIframeWatched');
      try {
        frame.addEventListener('load', function () {
          try {
            var doc = frame.contentDocument;
            if (doc) {
              initialWalk(doc);
              observeDocument(doc);
            }
          } catch (_e) {}
        });
      } catch (_e) {}
    }
    try {
      var doc = frame.contentDocument;
      if (doc) {
        initialWalk(doc);
        observeDocument(doc);
      }
    } catch (_e) { /* cross-origin */ }
  }

  function scanSubtree(root) {
    if (!root) return;
    if (root.nodeType === 1) {
      if (root.isConnected === false) return;
      var tag = root.tagName;
      if (tag === 'VIDEO' || tag === 'AUDIO') {
        inspectMediaElement(root);
      } else if (tag === 'SOURCE') {
        inspectSourceElement(root);
      } else if (tag === 'IFRAME') {
        watchIframe(root);
      }
      if (root.shadowRoot) {
        observeShadowRoot(root.shadowRoot);
        scanSubtree(root.shadowRoot);
      }
    }

    if (!root.querySelectorAll) return;

    var mediaEls = root.querySelectorAll('video, audio');
    for (var i = 0; i < mediaEls.length; i++) {
      inspectMediaElement(mediaEls[i]);
    }

    var allSources = root.querySelectorAll('source[src]');
    for (var k = 0; k < allSources.length; k++) {
      var s = allSources[k];
      var parent = s.parentElement;
      if (!parent || (parent.tagName !== 'VIDEO' && parent.tagName !== 'AUDIO')) {
        sendMedia(s.getAttribute('src'), 'source', s.getAttribute('type'));
      }
      if (s.shadowRoot) {
        observeShadowRoot(s.shadowRoot);
        scanSubtree(s.shadowRoot);
      }
    }

    var frames = root.querySelectorAll('iframe');
    for (var f = 0; f < frames.length; f++) {
      watchIframe(frames[f]);
    }
  }

  function observeShadowRoot(root) {
    if (!root || hasTracked(observedShadowRoots, root, '__chayaShadowObserved')) return;
    markTracked(observedShadowRoots, root, '__chayaShadowObserved');
    if (window.MutationObserver) {
      try {
        new MutationObserver(handleMutations).observe(root, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeFilter: ['src']
        });
      } catch (_e) {}
    }
  }

  if (window.Element && Element.prototype && typeof Element.prototype.attachShadow === 'function') {
    var originalAttachShadow = Element.prototype.attachShadow;
    Element.prototype.attachShadow = function (init) {
      var root = originalAttachShadow.apply(this, arguments);
      if (root && (root.mode === 'open' || (init && init.mode === 'open'))) {
        observeShadowRoot(root);
        queueRoot(root);
      }
      return root;
    };
  }

  function initialWalk(root) {
    if (!root) return;
    scanSubtree(root);
    if (root.querySelectorAll) {
      var all = root.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) {
        var sr = all[i].shadowRoot;
        if (sr && !hasTracked(observedShadowRoots, sr, '__chayaShadowObserved')) {
          observeShadowRoot(sr);
          initialWalk(sr);
        }
      }
    }
    if (root === document) {
      jsonLdDirty = true;
      schedulePageMeta();
    }
  }

  function flushPendingScan() {
    var roots = drainPendingRoots();
    for (var i = 0; i < roots.length; i++) {
      try { scanSubtree(roots[i]); } catch (_e) {}
    }
  }

  function scheduleScan() {
    if (scanTimer) return;
    scanTimer = setTimeout(function () {
      scanTimer = null;
      flushPendingScan();
    }, 200);
  }

  function isJsonLdScript(node) {
    return !!(node && node.nodeType === 1 && node.tagName === 'SCRIPT' &&
      String(node.getAttribute('type') || '').toLowerCase() === 'application/ld+json');
  }

  function isTopLevelContainer(node) {
    if (!node || node.nodeType !== 1 || !document.body) return false;
    return node === document.body || node.parentElement === document.body;
  }

  function hasElementChildren(node) {
    return !!(node && ((typeof node.childElementCount === 'number' && node.childElementCount > 0) ||
      (node.children && node.children.length > 0)));
  }

  function checkNodeForPageMeta(node) {
    if (!node || node.nodeType !== 1) return false;
    var tag = node.tagName;
    var relevant = false;
    if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE' || tag === 'IFRAME' ||
        tag === 'TITLE' || tag === 'META' || tag === 'HEAD') {
      relevant = true;
    }
    if (tag === 'H1') {
      headingDirty = true;
      relevant = true;
    }
    if (isJsonLdScript(node)) {
      jsonLdDirty = true;
      relevant = true;
    }
    if (hasElementChildren(node) && node.querySelector) {
      if (node.querySelector('h1')) {
        headingDirty = true;
        relevant = true;
      }
      if (node.querySelector('script[type="application/ld+json"]')) {
        jsonLdDirty = true;
        relevant = true;
      }
      if (!relevant && node.querySelector('video, audio, source, iframe, meta, title')) {
        relevant = true;
      }
    }
    return relevant;
  }

  function handleMutations(records) {
    var metaChanged = false;
    var drew = false;
    if (location.href !== lastSeenHref) {
      lastSeenHref = location.href;
      jsonLdDirty = true;
      invalidateHeading(true);
      metaChanged = true;
    }

    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (!rec) continue;
      var target = rec.target;
      if (rec.type === 'attributes') {
        if (target && target.nodeType === 1) {
          queueRoot(target);
          var attrTag = target.tagName;
          if (attrTag === 'VIDEO' || attrTag === 'AUDIO' || attrTag === 'SOURCE' || attrTag === 'IFRAME') {
            metaChanged = true;
          }
        }
        continue;
      }

      if (rec.type === 'childList') {
        drew = true;
        if (target && target.nodeType === 1) {
          var targetTag = target.tagName;
          if (targetTag === 'TITLE' || targetTag === 'HEAD') {
            metaChanged = true;
          } else if (targetTag === 'H1') {
            headingDirty = true;
            metaChanged = true;
          } else if (isJsonLdScript(target)) {
            jsonLdDirty = true;
            metaChanged = true;
          }
          if (!headingCache.value && rec.addedNodes && rec.addedNodes.length > 0 && isTopLevelContainer(target)) {
            headingDirty = true;
            metaChanged = true;
          }
        }

        var added = rec.addedNodes;
        if (added) {
          for (var a = 0; a < added.length; a++) {
            var an = added[a];
            if (an && an.nodeType === 1) {
              queueRoot(an);
              if (checkNodeForPageMeta(an)) metaChanged = true;
            }
          }
        }

        var removed = rec.removedNodes;
        if (removed) {
          for (var r = 0; r < removed.length; r++) {
            var rn = removed[r];
            if (rn && rn.nodeType === 1) {
              if (checkNodeForPageMeta(rn)) metaChanged = true;
            }
          }
        }
      }
    }

    if ((headingCache.el && headingCache.el.isConnected === false) || headingTextChanged()) {
      headingDirty = true;
      metaChanged = true;
    }
    if (drew && !headingDirty) scheduleHeadingRelook();
    if (metaChanged) schedulePageMeta();
  }

  // waits for a document root before registering exactly one dynamic-media observer
  function observeDocument(doc) {
    if (!doc || !doc.documentElement || !window.MutationObserver) return;
    if (hasTracked(observedDocuments, doc, '__chayaDocObserved')) return;
    markTracked(observedDocuments, doc, '__chayaDocObserved');
    try {
      new MutationObserver(handleMutations).observe(doc.documentElement, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ['src']
      });
    } catch (_e) {}
  }

  function observeMutations() {
    observeDocument(document);
  }

  // A player embedded from another server reports through chaya_frame_agent.js. Only this document holds the
  // capability, and the app takes a frame's address only if the browser itself requested it.
  window.addEventListener('message', function (event) {
    var d = event.data;
    if (!d || d.chayaFrameMedia !== 1 || event.source === window) return;
    var capability = window.__chayaBridgeCapability;
    var bridge = window.ChayaBridge;
    if (!capability || !bridge || !bridge.onFrameMedia) return;
    if (typeof d.url !== 'string' || d.url.length > 4096 || !isHttp(d.url)) return;
    var frame = (typeof d.frame === 'string' && d.frame.length <= 4096 && isHttp(d.frame)) ? d.frame : '';
    // the frame's word for where it is must agree with where the browser says the message came from
    try { if (frame && new URL(frame).origin !== event.origin) frame = ''; } catch (_e) { frame = ''; }
    try {
      bridge.onFrameMedia(capability, d.url, String(d.tag || '').slice(0, 20), String(d.kind || '').slice(0, 10),
        String(d.type || '').slice(0, 100), frame);
    } catch (_e) {}
  });

  // Frames may have found their media before this detector was listening: ask them to tell it again, now and
  // once the page has loaded.
  function askFrames() {
    for (var f = 0; f < window.frames.length; f++) {
      try { window.frames[f].postMessage({ chayaFrameAsk: 1 }, '*'); } catch (_e) {}
    }
  }
  askFrames();
  window.addEventListener('load', askFrames);

  initialWalk(document);
  observeMutations();
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () {
      try { initialWalk(document); } catch (_e) {}
      observeMutations();
    }, { once: true });
  }

  // keeps native verification requests within the active document origin
  function isSameOrigin(u) {
    try { return new URL(u, location.href).origin === location.origin; } catch (_e) { return false; }
  }

  // filters response metadata so JSON and document fetches never trigger native media checks
  function isMediaContentType(contentType) {
    var type = String(contentType || '').split(';')[0].trim().toLowerCase();
    return type.indexOf('video/') === 0 ||
      type.indexOf('audio/') === 0 ||
      type === 'application/vnd.apple.mpegurl' ||
      type === 'application/x-mpegurl' ||
      type === 'application/dash+xml' ||
      type === 'application/ogg' ||
      type === 'application/x-ogg';
  }

  // bounds queued and active verification traffic when a page makes many media-like requests
  var unknownCandidateCount = 0;
  var maxUnknownCandidates = 10;
  var queuedUnknownCandidates = [];
  var queuedUnknownUrls = {};
  var thoroughScanEnabled = false;

  // forwards a browser-confirmed unknown endpoint after the user has enabled deeper inspection
  function sendMediaCandidate(rawUrl, tagName) {
    if (!rawUrl) return;
    var url = absolute(rawUrl);
    if (!isHttp(url) || !isSameOrigin(url)) return;
    if (reported[url] || unknownCandidateCount >= maxUnknownCandidates) return;
    if (postMediaCandidate(url, tagName || '')) {
      reported[url] = true;
      unknownCandidateCount += 1;
    }
  }

  // remembers browser-confirmed endpoints until the user explicitly asks to inspect them
  function captureMediaCandidate(rawUrl, tagName) {
    if (!rawUrl) return;
    var url = absolute(rawUrl);
    if (!isHttp(url) || !isSameOrigin(url) || reported[url]) return;

    if (thoroughScanEnabled) {
      sendMediaCandidate(url, tagName || '');
      return;
    }

    if (queuedUnknownUrls[url] || queuedUnknownCandidates.length >= maxUnknownCandidates) return;
    queuedUnknownUrls[url] = true;
    queuedUnknownCandidates.push({ url: url, tagName: tagName || '' });
  }

  // turns the native opt-in into one bounded flush plus ongoing response inspection for this page
  window.__chayaScanMoreThoroughly = function () {
    thoroughScanEnabled = true;
    var candidates = queuedUnknownCandidates;
    queuedUnknownCandidates = [];
    queuedUnknownUrls = {};
    for (var i = 0; i < candidates.length; i++) {
      sendMediaCandidate(candidates[i].url, candidates[i].tagName);
    }
  }

  // observes fetch responses without replacing the caller's original promise
  if (window.fetch && !window.__chayaFetchHooked) {
    window.__chayaFetchHooked = true;
    var originalFetch = window.fetch;
    window.fetch = function (input, init) {
      var requestUrl = null;
      var shouldVerify = false;
      try {
        requestUrl = (input && input.url) ? input.url : String(input);
        if (looksLikeMedia(requestUrl)) {
          sendMedia(requestUrl, 'fetch', '');
        } else {
          var method = (init && init.method) || (input && input.method) || 'GET';
          shouldVerify = isSameOrigin(requestUrl) && String(method).toUpperCase() === 'GET';
        }
      } catch (_e) {}

      var result = originalFetch.apply(this, arguments);
      if (shouldVerify && result && result.then) {
        result.then(function (response) {
          try {
            var responseUrl = response.url || requestUrl;
            if (isSameOrigin(responseUrl) &&
                isMediaContentType(response.headers && response.headers.get('Content-Type'))) {
              captureMediaCandidate(responseUrl, 'fetch');
            }
          } catch (_e) {}
        }, function () {});
      }
      return result;
    };
  }

  // retains immediate extension detection and records unknown same-origin XHR response metadata
  if (window.XMLHttpRequest && !window.__chayaXhrHooked) {
    window.__chayaXhrHooked = true;
    var originalOpen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url) {
      try {
        var requestUrl = absolute(url);
        this.__chayaRequestUrl = requestUrl;
        if (looksLikeMedia(requestUrl)) {
          sendMedia(requestUrl, 'xhr', '');
          this.__chayaVerifyCandidate = false;
        } else {
          this.__chayaVerifyCandidate = isSameOrigin(requestUrl) &&
            String(method).toUpperCase() === 'GET';
        }
      } catch (_e) {}
      return originalOpen.apply(this, arguments);
    };

    // waits for XHR headers so unknown endpoints are verified only after browser evidence says media
    var originalSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.send = function () {
      var xhr = this;
      if (xhr.__chayaVerifyCandidate) {
        var onLoadEnd = function () {
          xhr.removeEventListener('loadend', onLoadEnd);
          try {
            var responseUrl = xhr.responseURL || xhr.__chayaRequestUrl;
            if (xhr.status >= 200 && xhr.status < 300 &&
                isSameOrigin(responseUrl) &&
                isMediaContentType(xhr.getResponseHeader('Content-Type'))) {
              captureMediaCandidate(responseUrl, 'xhr');
            }
          } catch (_e) {}
        };
        xhr.addEventListener('loadend', onLoadEnd);
      }
      return originalSend.apply(this, arguments);
    };
  }
})();

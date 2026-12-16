/*
 * Chaya's scriptlets: small scripts the ad lists ask to run at the start of a page (`example.com##+js(name, args)`),
 * before the page's own scripts. They turn off an ad's property, stop a pop-under's window.open, and take the ads out
 * of a video player's data before the player reads it. Chaya's own code, written for the behaviour each scriptlet's
 * name stands for in uBlock Origin's lists.
 *
 * Runs in every frame at document start. It asks the app which scriptlets this document's address gets, as
 * [[name, arg, ...], ...], and runs each; one that fails leaves the others and the page alone. On the phone the app is
 * ChayaScriptlets (a JavaScript interface); Chaya for Windows wraps this script in one that defines CHAYA_BRIDGE.
 *
 * Also loaded by Node for its tests (app/src/test/js): there it only exports the scriptlets.
 */
(function (root, given) {
  'use strict';

  /** The app: Android's ChayaScriptlets, or the one Chaya for Windows hands in (CHAYA_BRIDGE). */
  function bridgeOf() { return given || root.ChayaScriptlets; }

  // ---- Shared helpers -------------------------------------------------------------------------------------------

  /** A pattern from a list: /regex/flags, else plain text to look for; empty matches everything. */
  function patternOf(text) {
    text = text == null ? '' : String(text);
    if (text === '' || text === '*') return /^/;
    var m = /^\/(.+)\/([gimsu]*)$/.exec(text);
    if (m) {
      try { return new RegExp(m[1], m[2].replace('g', '')); } catch (_e) { return null; }
    }
    return new RegExp(text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  }

  /** A pattern that may start with `!`: matching is then reversed. */
  function needleOf(text) {
    text = text == null ? '' : String(text);
    var not = text.charAt(0) === '!';
    var pattern = patternOf(not ? text.slice(1) : text);
    return {
      matches: function (s) {
        if (pattern === null) return false;
        var hit = pattern.test(String(s));
        return not ? !hit : hit;
      },
    };
  }

  var NOT_A_VALUE = {};
  function noop() {}
  // Taken before the page's own scripts run, and before any rule wraps them: what the rules use to copy data.
  var nativeParse = JSON.parse;
  var nativeStringify = JSON.stringify;

  /** The value a list names for set-constant: undefined, true, noopFunc, a small number... */
  function constantValueOf(text) {
    switch (text) {
      case 'undefined': return undefined;
      case 'null': return null;
      case 'true': return true;
      case 'false': return false;
      case 'noopFunc': return function () {};
      case 'trueFunc': return function () { return true; };
      case 'falseFunc': return function () { return false; };
      case 'throwFunc': return function () { throw new TypeError(); };
      case 'emptyArr': return [];
      case 'emptyObj': return {};
      case "''": case '""': case 'emptyStr': case '': return '';
      case 'noopPromiseResolve': return function () { return Promise.resolve(); };
      case 'noopPromiseReject': return function () { return Promise.reject(); };
      case 'yes': return 'yes';
      case 'no': return 'no';
    }
    if (/^-?\d+(\.\d+)?$/.test(text)) {
      var n = Number(text);
      if (Math.abs(n) <= 0x7fff) return n;
    }
    return NOT_A_VALUE;
  }

  function isObject(v) { return v !== null && (typeof v === 'object' || typeof v === 'function'); }

  /**
   * Puts [leaf] on the property at the end of [path] (a.b.c) under [owner], now and whenever a link of the path is
   * replaced later (`window.a = {...}` after this ran), so the page cannot step around it by assigning afresh.
   */
  function onPath(owner, path, leaf) {
    var dot = path.indexOf('.');
    if (dot < 0) { leaf(owner, path); return; }
    var prop = path.slice(0, dot);
    var rest = path.slice(dot + 1);
    var held;
    try { held = owner[prop]; } catch (_e) { return; }
    if (isObject(held)) onPath(held, rest, leaf);
    var desc = Object.getOwnPropertyDescriptor(owner, prop);
    if (desc && !desc.configurable) return;
    // Another rule may already watch this link (two rules on ytInitialPlayerResponse): it keeps watching, through ours.
    var before = desc && (desc.get || desc.set) ? desc : null;
    try {
      Object.defineProperty(owner, prop, {
        configurable: true,
        enumerable: desc ? desc.enumerable : true,
        get: function () { return before && before.get ? before.get.call(this) : held; },
        set: function (v) {
          if (before && before.set) before.set.call(this, v);
          held = v;
          if (isObject(v)) onPath(v, rest, leaf);
        },
      });
    } catch (_e) { /* not ours to change */ }
  }

  function abortError() { return new ReferenceError('Blocked by Chaya'); }

  /** The script running now, its text for an inline one, its address for one from a file. */
  function runningScriptText() {
    var s = typeof document !== 'undefined' ? document.currentScript : null;
    if (!s) return null;
    return s.src ? String(s.src) : String(s.textContent || '');
  }

  function fnText(fn) {
    try { return typeof fn === 'function' ? Function.prototype.toString.call(fn) : String(fn); } catch (_e) { return ''; }
  }

  /** Runs [work] now and again whenever the page adds elements, until the page is long done. */
  function whilePageGrows(work) {
    if (typeof document === 'undefined') return;
    var run = function () { try { work(); } catch (_e) {} };
    var observe = function () {
      run();
      if (typeof MutationObserver === 'undefined' || !document.documentElement) return;
      var timer = 0;
      var mo = new MutationObserver(function () {
        if (timer) return;
        timer = setTimeout(function () { timer = 0; run(); }, 50);
      });
      mo.observe(document.documentElement, { childList: true, subtree: true });
      setTimeout(function () { mo.disconnect(); }, 20000);
    };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', observe, { once: true });
    else observe();
  }

  /**
   * Deletes [paths] (a.b.c, `[]` for each item of an array, `*` for each key, `[-]` for the items of an array that
   * hold the rest of the path) from [obj], when every one of [needed] is there. Returns obj.
   */
  function prune(obj, paths, needed) {
    if (!isObject(obj)) return obj;
    if (needed.length && !needed.every(function (p) { return has(obj, p.split('.')); })) return obj;
    paths.forEach(function (p) { remove(obj, p.split('.')); });
    return obj;
  }

  function has(obj, parts) {
    if (!parts.length) return true;
    if (!isObject(obj)) return false;
    var head = parts[0], rest = parts.slice(1);
    if (head === '[]' || head === '*' || head === '[-]') {
      var keys = Array.isArray(obj) ? obj.map(function (_, i) { return i; }) : Object.keys(obj);
      return keys.some(function (k) { return has(obj[k], rest); });
    }
    return Object.prototype.hasOwnProperty.call(obj, head) && has(obj[head], rest);
  }

  function remove(obj, parts) {
    if (!isObject(obj) || !parts.length) return;
    var head = parts[0], rest = parts.slice(1);
    if (head === '[-]') {
      if (!Array.isArray(obj)) return;
      for (var i = obj.length - 1; i >= 0; i--) if (has(obj[i], rest)) obj.splice(i, 1);
      return;
    }
    if (head === '[]' || head === '*') {
      var keys = Array.isArray(obj) ? obj.map(function (_, i) { return i; }) : Object.keys(obj);
      keys.forEach(function (k) {
        if (rest.length) remove(obj[k], rest);
        else delete obj[k];
      });
      return;
    }
    if (!Object.prototype.hasOwnProperty.call(obj, head)) return;
    if (rest.length) remove(obj[head], rest);
    else delete obj[head];
  }

  function wordsOf(text) { return String(text || '').split(/\s+/).filter(Boolean); }

  /**
   * Which requests a rule means: `url:/pattern/ method:POST`, or bare text for the address. Every key named must
   * match. [request] has url, method and anything else the page gave.
   */
  function requestMatcher(text) {
    var wanted = [];
    var re = /(\w+):((?:\/(?:[^\/\\]|\\.)*\/[gimsu]*)|\S+)|(\S+)/g;
    var m;
    var rawText = String(text || '');
    for (m = re.exec(rawText); m !== null; m = re.exec(rawText)) {
      if (m[3] !== undefined) wanted.push(['url', needleOf(m[3])]);
      else wanted.push([m[1], needleOf(m[2])]);
    }
    return function (request) {
      return wanted.every(function (w) {
        var v = request[w[0]];
        return v !== undefined && w[1].matches(v);
      });
    };
  }

  /** The `propsToMatch` value among a scriptlet's extra `name, value` arguments. */
  function extraArg(args, name) {
    for (var i = 0; i + 1 < args.length; i += 1) if (args[i] === name) return args[i + 1];
    return '';
  }

  function requestOf(input, init) {
    var url = '', method = 'GET';
    try {
      if (typeof input === 'string') url = input;
      else if (input && input.url) { url = input.url; method = input.method || method; }
      else url = String(input);
      if (init && init.method) method = init.method;
    } catch (_e) {}
    return { url: url, method: String(method).toUpperCase() };
  }

  // ---- The scriptlets -------------------------------------------------------------------------------------------

  var S = {};

  /** set-constant: the property at [path] reads as [value], whatever the page assigns. */
  S['set-constant'] = function (path, raw) {
    if (!path) return;
    var value = constantValueOf(raw);
    if (value === NOT_A_VALUE) return;
    onPath(root, String(path), function (owner, prop) {
      var desc = Object.getOwnPropertyDescriptor(owner, prop);
      if (desc && !desc.configurable) return;
      try {
        Object.defineProperty(owner, prop, {
          configurable: true,
          enumerable: desc ? desc.enumerable : true,
          get: function () { return value; },
          set: noop,
        });
      } catch (_e) {}
    });
  };

  /** abort-on-property-read: reading the property at [path] stops the script that reads it. */
  S['abort-on-property-read'] = function (path) {
    if (!path) return;
    onPath(root, String(path), function (owner, prop) {
      try {
        Object.defineProperty(owner, prop, {
          configurable: true,
          get: function () { throw abortError(); },
          set: noop,
        });
      } catch (_e) {}
    });
  };

  /** abort-on-property-write: assigning the property at [path] stops the script that assigns it. */
  S['abort-on-property-write'] = function (path) {
    if (!path) return;
    onPath(root, String(path), function (owner, prop) {
      var held;
      try { held = owner[prop]; } catch (_e) {}
      try {
        Object.defineProperty(owner, prop, {
          configurable: true,
          get: function () { return held; },
          set: function () { throw abortError(); },
        });
      } catch (_e) {}
    });
  };

  /** abort-current-script: touching the property at [path] stops the running script when its text matches [needle]. */
  S['abort-current-script'] = function (path, needle) {
    if (!path) return;
    var wanted = needleOf(needle);
    onPath(root, String(path), function (owner, prop) {
      var desc = Object.getOwnPropertyDescriptor(owner, prop);
      if (desc && !desc.configurable) return;
      var held;
      try { held = owner[prop]; } catch (_e) {}
      var check = function () {
        var text = runningScriptText();
        if (text !== null && wanted.matches(text)) throw abortError();
      };
      try {
        Object.defineProperty(owner, prop, {
          configurable: true,
          get: function () { check(); return desc && desc.get ? desc.get.call(this) : held; },
          set: function (v) { check(); if (desc && desc.set) desc.set.call(this, v); else held = v; },
        });
      } catch (_e) {}
    });
  };

  /** addEventListener-defuser: listeners for [type] whose code matches [pattern] are never added. */
  S['addEventListener-defuser'] = function (type, pattern) {
    if (typeof EventTarget === 'undefined') return;
    var wantType = needleOf(type), wantCode = needleOf(pattern);
    var original = EventTarget.prototype.addEventListener;
    EventTarget.prototype.addEventListener = function (t, listener) {
      var code = listener && typeof listener === 'object' ? fnText(listener.handleEvent) : fnText(listener);
      if (wantType.matches(t) && wantCode.matches(code)) return undefined;
      return original.apply(this, arguments);
    };
  };

  function timerDefuser(name) {
    return function (pattern, delay) {
      var original = root[name];
      if (typeof original !== 'function') return;
      var wantCode = needleOf(pattern);
      var wantDelay = delay === undefined || delay === '' ? null : needleOf('/^' + String(delay).replace(/^!/, '') + '$/');
      var delayNot = String(delay || '').charAt(0) === '!';
      root[name] = function (handler, ms) {
        var delayHit = wantDelay === null || (wantDelay.matches(String(ms === undefined ? 0 : ms)) !== delayNot);
        if (delayHit && wantCode.matches(fnText(handler))) return original.call(this, noop, ms);
        return original.apply(this, arguments);
      };
    };
  }
  /** no-setTimeout-if: a timer whose code matches [pattern] (and whose delay is [delay]) does nothing. */
  S['no-setTimeout-if'] = timerDefuser('setTimeout');
  /** no-setInterval-if: the same for repeating timers. */
  S['no-setInterval-if'] = timerDefuser('setInterval');

  function timerBooster(name) {
    return function (pattern, delay, boost) {
      var original = root[name];
      if (typeof original !== 'function') return;
      var wantCode = needleOf(pattern);
      var wantDelay = delay === undefined || delay === '' || delay === '*' ? null : Number(delay || 1000);
      var factor = Number(boost);
      if (!(factor > 0 && factor < 50)) factor = 0.05;
      root[name] = function (handler, ms) {
        if (wantCode.matches(fnText(handler)) && (wantDelay === null || Number(ms) === wantDelay)) {
          var args = Array.prototype.slice.call(arguments);
          args[1] = Number(ms || 0) * factor;
          return original.apply(this, args);
        }
        return original.apply(this, arguments);
      };
    };
  }
  /** nano-setTimeout-booster: a countdown whose code matches runs [boost] times as long (fast by default). */
  S['nano-setTimeout-booster'] = timerBooster('setTimeout');
  S['nano-setInterval-booster'] = timerBooster('setInterval');

  /** no-window-open-if: window.open for an address matching [pattern] opens nothing (pop-ups, pop-unders). */
  S['no-window-open-if'] = function (pattern) {
    var original = root.open;
    if (typeof original !== 'function') return;
    var wanted = needleOf(pattern);
    root.open = function (url) {
      if (wanted.matches(url === undefined ? '' : String(url))) return null;
      return original.apply(this, arguments);
    };
  };

  /** json-prune: data the page reads with JSON.parse or Response.json loses [paths] (when [needed] are there). */
  S['json-prune'] = function (paths, needed) {
    var drop = wordsOf(paths), need = wordsOf(needed);
    if (!drop.length) return;
    var parse = JSON.parse;
    JSON.parse = function () {
      return prune(parse.apply(this, arguments), drop, need);
    };
    if (typeof Response !== 'undefined' && Response.prototype.json) {
      var json = Response.prototype.json;
      Response.prototype.json = function () {
        return json.apply(this, arguments).then(function (o) { return prune(o, drop, need); });
      };
    }
  };

  /** json-prune-fetch-response: answers to fetch() for requests matching propsToMatch lose [paths]. */
  S['json-prune-fetch-response'] = function (paths, needed) {
    var drop = wordsOf(paths), need = wordsOf(needed);
    if (!drop.length || typeof root.fetch !== 'function' || typeof Response === 'undefined') return;
    var matches = requestMatcher(extraArg(Array.prototype.slice.call(arguments, 2), 'propsToMatch'));
    var original = root.fetch;
    root.fetch = function (input, init) {
      var request = requestOf(input, init);
      var answer = original.apply(this, arguments);
      if (!matches(request)) return answer;
      return answer.then(function (response) {
        return response.clone().text().then(function (text) {
          var data;
          try { data = JSON.parse(text); } catch (_e) { return response; }
          var pruned = new Response(JSON.stringify(prune(data, drop, need)), {
            status: response.status, statusText: response.statusText, headers: response.headers,
          });
          try {
            Object.defineProperty(pruned, 'url', { value: response.url });
            Object.defineProperty(pruned, 'type', { value: response.type });
          } catch (_e) {}
          return pruned;
        }, function () { return response; });
      });
    };
  };

  /** json-prune-xhr-response: answers to XMLHttpRequest for requests matching propsToMatch lose [paths]. */
  S['json-prune-xhr-response'] = function (paths, needed) {
    var drop = wordsOf(paths), need = wordsOf(needed);
    var X = root.XMLHttpRequest;
    if (!drop.length || typeof X !== 'function') return;
    var matches = requestMatcher(extraArg(Array.prototype.slice.call(arguments, 2), 'propsToMatch'));
    var open = X.prototype.open;
    X.prototype.open = function (method, url) {
      var xhr = this;
      if (matches({ url: String(url), method: String(method).toUpperCase() })) {
        var cache = null;
        var pruned = function (raw) {
          if (cache !== null) return cache;
          var data = typeof raw === 'string' ? (function () { try { return JSON.parse(raw); } catch (_e) { return null; } })() : raw;
          if (data === null) return raw;
          prune(data, drop, need);
          cache = typeof raw === 'string' ? JSON.stringify(data) : data;
          return cache;
        };
        var proto = X.prototype;
        ['response', 'responseText'].forEach(function (name) {
          var desc = Object.getOwnPropertyDescriptor(proto, name);
          if (!desc || !desc.get) return;
          try {
            Object.defineProperty(xhr, name, {
              configurable: true,
              get: function () {
                var raw = desc.get.call(xhr);
                if (xhr.readyState !== 4) return raw;
                if (name === 'response' && xhr.responseType !== '' && xhr.responseType !== 'text' && xhr.responseType !== 'json') return raw;
                return pruned(raw);
              },
            });
          } catch (_e) {}
        });
      }
      return open.apply(this, arguments);
    };
  };

  /** no-fetch-if: fetch() for a request matching [props] gets an empty answer, without reaching the network. */
  S['no-fetch-if'] = function (props) {
    if (typeof root.fetch !== 'function' || typeof Response === 'undefined') return;
    var matches = requestMatcher(props);
    var original = root.fetch;
    root.fetch = function (input, init) {
      if (matches(requestOf(input, init))) return Promise.resolve(new Response('', { status: 200, statusText: 'OK' }));
      return original.apply(this, arguments);
    };
  };

  /** no-xhr-if: XMLHttpRequest for a request matching [props] gets an empty answer, without reaching the network. */
  S['no-xhr-if'] = function (props) {
    var X = root.XMLHttpRequest;
    if (typeof X !== 'function') return;
    var matches = requestMatcher(props);
    var open = X.prototype.open, send = X.prototype.send;
    var blocked = typeof WeakSet === 'function' ? new WeakSet() : null;
    X.prototype.open = function (method, url) {
      if (blocked && matches({ url: String(url), method: String(method).toUpperCase() })) blocked.add(this);
      return open.apply(this, arguments);
    };
    X.prototype.send = function () {
      if (!blocked || !blocked.has(this)) return send.apply(this, arguments);
      var xhr = this;
      var fake = { readyState: 4, status: 200, statusText: 'OK', response: '', responseText: '' };
      Object.keys(fake).forEach(function (k) {
        try { Object.defineProperty(xhr, k, { configurable: true, value: fake[k] }); } catch (_e) {}
      });
      setTimeout(function () {
        ['readystatechange', 'load', 'loadend'].forEach(function (type) {
          try { xhr.dispatchEvent(new Event(type)); } catch (_e) {}
        });
      }, 1);
      return undefined;
    };
  };

  /** remove-attr: the attributes in [attrs] (a|b) are taken off what [selector] finds, as the page grows. */
  S['remove-attr'] = function (attrs, selector) {
    var names = String(attrs || '').split('|').filter(Boolean);
    if (!names.length) return;
    var sel = selector || names.map(function (n) { return '[' + n + ']'; }).join(',');
    whilePageGrows(function () {
      var found = document.querySelectorAll(sel);
      for (var i = 0; i < found.length; i++) names.forEach(function (n) { found[i].removeAttribute(n); });
    });
  };

  /** remove-class: the classes in [classes] (a|b) are taken off what [selector] finds, as the page grows. */
  S['remove-class'] = function (classes, selector) {
    var names = String(classes || '').split('|').filter(Boolean);
    if (!names.length) return;
    var sel = selector || names.map(function (n) { return '.' + n; }).join(',');
    whilePageGrows(function () {
      var found = document.querySelectorAll(sel);
      for (var i = 0; i < found.length; i++) names.forEach(function (n) { found[i].classList.remove(n); });
    });
  };

  /** remove-node-text: elements named [nodeName] (script, #text...) whose text matches [pattern] are emptied as they arrive. */
  S['remove-node-text'] = function (nodeName, pattern) {
    if (typeof MutationObserver === 'undefined' || typeof document === 'undefined') return;
    var wantName = needleOf('/^' + String(nodeName || '').replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '$/i');
    var wantText = needleOf(pattern);
    var check = function (node) {
      if (wantName.matches(node.nodeName) && wantText.matches(node.textContent || '')) node.textContent = '';
    };
    new MutationObserver(function (mutations) {
      for (var i = 0; i < mutations.length; i++) {
        var added = mutations[i].addedNodes;
        for (var j = 0; j < added.length; j++) check(added[j]);
      }
    }).observe(document, { childList: true, subtree: true });
  };

  /** noeval-if: eval() of code matching [pattern] does nothing (everything for plain noeval). */
  S['noeval-if'] = function (pattern) {
    var original = root.eval;
    if (typeof original !== 'function') return;
    var wanted = needleOf(pattern);
    root.eval = function (code) {
      if (wanted.matches(String(code))) return undefined;
      return original.apply(this, arguments);
    };
  };

  // ---- Rewriting what the page reads ----------------------------------------------------------------------------

  /**
   * [replacement] dressed as [original]: a page that checks whether fetch or XMLHttpRequest are still the browser's
   * own (anti-bot and sign-in scripts do) finds they are. For what Chaya changes on every page.
   */
  function asNative(original, replacement) {
    if (typeof Proxy !== 'function' || typeof Reflect === 'undefined') return replacement;
    return new Proxy(original, {
      apply: function (_target, self, args) { return Reflect.apply(replacement, self, args); },
    });
  }

  /** The address each XMLHttpRequest was opened for, for the rewriters below. */
  var xhrUrls = typeof WeakMap === 'function' ? new WeakMap() : null;
  var xhrOpenHooked = false;
  function hookXhrOpen() {
    var X = root.XMLHttpRequest;
    if (xhrOpenHooked || typeof X !== 'function' || !xhrUrls) return;
    xhrOpenHooked = true;
    var open = X.prototype.open;
    X.prototype.open = asNative(open, function (method, url) {
      try { xhrUrls.set(this, { url: String(url), method: String(method).toUpperCase() }); } catch (_e) {}
      return open.apply(this, arguments);
    });
  }

  /**
   * Answers to XMLHttpRequest for which [wanted] says yes (given {url, method}) are read through [rewrite] (text in,
   * text out): responseText, response for text, and responseXML parsed from the rewritten text. Each answer is
   * rewritten once. Rewriters stack: each reads what the one before it gave.
   */
  function rewriteXhr(wanted, rewrite) {
    var X = root.XMLHttpRequest;
    if (typeof X !== 'function' || !xhrUrls) return;
    hookXhrOpen();
    var proto = X.prototype;
    var text = Object.getOwnPropertyDescriptor(proto, 'responseText');
    var resp = Object.getOwnPropertyDescriptor(proto, 'response');
    var xml = Object.getOwnPropertyDescriptor(proto, 'responseXML');
    if (!text || !text.get || !resp || !resp.get) return;
    var done = new WeakMap();
    function rewritten(xhr) {
      if (xhr.readyState !== 4) return null;
      if (done.has(xhr)) return done.get(xhr);
      var out = null;
      try {
        var request = xhrUrls.get(xhr);
        var type = xhr.responseType;
        if (request && wanted(request) && (type === '' || type === 'text' || type === 'document')) {
          var raw;
          if (type === 'document') {
            var doc = xml && xml.get ? xml.get.call(xhr) : null;
            raw = doc && typeof XMLSerializer === 'function' ? new XMLSerializer().serializeToString(doc) : null;
          } else {
            raw = text.get.call(xhr);
          }
          if (typeof raw === 'string') {
            var changed = rewrite(raw);
            if (typeof changed === 'string' && changed !== raw) out = changed;
          }
        }
      } catch (_e) { out = null; }
      done.set(xhr, out);
      return out;
    }
    function parsed(t) {
      try { return new DOMParser().parseFromString(t, 'text/xml'); } catch (_e) { return null; }
    }
    try {
      Object.defineProperty(proto, 'responseText', {
        configurable: true, enumerable: text.enumerable,
        get: asNative(text.get, function () {
          if (this.responseType === 'document') return text.get.call(this);
          var r = rewritten(this);
          return r !== null ? r : text.get.call(this);
        }),
      });
      Object.defineProperty(proto, 'response', {
        configurable: true, enumerable: resp.enumerable,
        get: asNative(resp.get, function () {
          var type = this.responseType;
          if (type !== '' && type !== 'text' && type !== 'document') return resp.get.call(this);
          var r = rewritten(this);
          if (r === null) return resp.get.call(this);
          return type === 'document' ? parsed(r) : r;
        }),
      });
      if (xml && xml.get) {
        Object.defineProperty(proto, 'responseXML', {
          configurable: true, enumerable: xml.enumerable,
          get: asNative(xml.get, function () {
            var r = rewritten(this);
            return r !== null ? parsed(r) : xml.get.call(this);
          }),
        });
      }
    } catch (_e) {}
  }

  /**
   * Answers to fetch() for which [wanted] says yes (given {url, method} and, once it is known, the answer's
   * content type) are read through [rewrite] (text in, text out).
   */
  function rewriteFetch(wanted, rewrite) {
    if (typeof root.fetch !== 'function' || typeof Response === 'undefined') return;
    var original = root.fetch;
    root.fetch = asNative(original, function (input, init) {
      var request = requestOf(input, init);
      var answer = original.apply(this, arguments);
      return answer.then(function (response) {
        var type = '';
        try { type = response.headers.get('content-type') || ''; } catch (_e) {}
        if (!response || !wanted(request, type, response.url || request.url)) return response;
        return response.clone().text().then(function (body) {
          var changed;
          try { changed = rewrite(body); } catch (_e) { return response; }
          if (typeof changed !== 'string' || changed === body) return response;
          var out = new Response(changed, { status: response.status, statusText: response.statusText, headers: response.headers });
          try {
            Object.defineProperty(out, 'url', { value: response.url });
            Object.defineProperty(out, 'type', { value: response.type });
          } catch (_e) {}
          return out;
        }, function () { return response; });
      });
    });
  }

  /** A list's pattern argument for a replacement: /regex/flags as written, plain text as every place it appears. */
  function replacerOf(text) {
    text = text == null ? '' : String(text);
    var m = /^\/(.+)\/([gimsu]*)$/.exec(text);
    if (m) {
      try { return new RegExp(m[1], m[2]); } catch (_e) { return null; }
    }
    if (text === '') return null;
    return new RegExp(text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'g');
  }

  // ---- JSONPath, as uBlock Origin's json-edit rules write it ---------------------------------------------------

  var JP_ROOT = 1, JP_CURRENT = 2, JP_CHILDREN = 3, JP_DESCENDANTS = 4;
  var JP_NAME = /^[A-Za-z_][\w]*|^\*/;
  var JP_TEST = /^(==|!=|\^=|\$=|\*=|<=|>=|<|>|=)(.+?)\]/;
  /** Most places a query looks at in one piece of data, so a deep query on a huge answer cannot hang the page. */
  var JP_BUDGET = 200000;

  /**
   * A query on JSON data in uBlock Origin's dialect: `a.b`, `..b` (at any depth), `*` and `[*]` (every child), `[0]`,
   * `[-1]`, `['a','b']`, and filters `[?.a.b]` (has it), `[?!.a]` (has not), `[?.a=="x"]`, `!=`, `*=` (contains), `^=`,
   * `$=`, `<`, `<=`, `>`, `>=`, `=/regex/`. Then what to do with what it finds: nothing written (take it out),
   * `=value` (JSON), `+={...}` (add these keys to it), or `=repl({"regex": ..., "replacement": ...})`.
   * Null when the query cannot be read.
   */
  function jsonPath(query) {
    query = String(query == null ? '' : query);
    var compiled = jpCompile(query, 0, false);
    if (!compiled) return null;
    var rest = query.slice(compiled.i), modify = null, raw = null;
    if (rest !== '') {
      var repl = /^=repl\((.+)\)$/.exec(rest);
      if (repl) { modify = 'repl'; raw = repl[1]; }
      else if (rest.charAt(0) === '=') { modify = 'set'; raw = rest.slice(1); }
      else if (rest.slice(0, 2) === '+=') { modify = 'merge'; raw = rest.slice(2); }
      else return null;
      try { nativeParse(raw); } catch (_e) { return null; }
    }
    var steps = compiled.steps;
    var replacer;
    function modifyAt(obj, key) {
      var value = nativeParse(raw);
      if (modify === 'set') { obj[key] = value; return; }
      var old = obj[key];
      if (modify === 'merge') {
        if (!isObject(value) || !isObject(old) || Array.isArray(old)) return;
        Object.keys(value).forEach(function (k) { old[k] = value[k]; });
        return;
      }
      if (typeof old !== 'string' || !isObject(value)) return;
      if (replacer === undefined) {
        replacer = null;
        try {
          if (typeof value.regex === 'string') {
            var wrapped = /^\/(.*)\/([a-z]*)$/.exec(value.regex);
            replacer = wrapped ? new RegExp(wrapped[1], wrapped[2]) : new RegExp(value.regex, value.flags || '');
          } else if (typeof value.pattern === 'string') {
            replacer = new RegExp(value.pattern.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
          }
        } catch (_e) { replacer = null; }
      }
      if (replacer === null) return;
      replacer.lastIndex = 0;
      obj[key] = old.replace(replacer, value.replacement == null ? '' : String(value.replacement));
    }
    return {
      /** Whether the query writes a value into the data (only uBlock Origin's own lists may). */
      assigns: modify !== null,
      /** Whether the query finds anything in [data], changing nothing. */
      matches: function (data) {
        return jpRun(steps, { $: data }, [], { left: JP_BUDGET }).length > 0;
      },
      /** Changes [data] as the query says; {value} is the data after, or null when the query found nothing. */
      apply: function (data) {
        var holder = { $: data };
        var paths = jpRun(steps, holder, [], { left: JP_BUDGET });
        if (!paths.length) return null;
        for (var i = paths.length - 1; i >= 0; i--) {
          var at = jpResolve(holder, paths[i]);
          if (!isObject(at.obj)) continue;
          if (modify) modifyAt(at.obj, at.key);
          else if (Array.isArray(at.obj) && typeof at.key === 'number') at.obj.splice(at.key, 1);
          else delete at.obj[at.key];
        }
        return { value: holder.$ === undefined ? null : holder.$ };
      },
    };
  }

  function jpCompile(q, i, inFilter) {
    if (q.length === 0) return null;
    var steps = [];
    var c = q.charAt(i);
    if (c === '$') { steps.push({ mv: JP_ROOT }); i++; }
    else if (c === '@') { steps.push({ mv: JP_CURRENT }); i++; }
    else steps.push({ mv: inFilter ? JP_CURRENT : JP_ROOT });
    // A query may start with a name, as `a.b` for `.a.b`.
    var mv = JP_NAME.test(q.slice(i)) && q.charAt(i) !== '*' ? JP_CHILDREN : 0;
    while (i < q.length) {
      c = q.charAt(i);
      if (c === ' ') { i++; continue; }
      if (c === '.') {
        if (mv) return null;
        if (q.charAt(i + 1) === '.') { mv = JP_DESCENDANTS; i += 2; } else { mv = JP_CHILDREN; i++; }
        continue;
      }
      if (c !== '[') {
        if (!mv) {
          // In a filter, a comparison ends the path; outside one, what follows is what to do.
          if (inFilter) i = jpTestOf(q, steps[steps.length - 1], i);
          break;
        }
        var name = JP_NAME.exec(q.slice(i));
        if (!name) return null;
        steps.push({ mv: mv, k: name[0] });
        i += name[0].length;
        mv = 0;
        continue;
      }
      if (q.slice(i, i + 2) === '[?') {
        var not = q.charAt(i + 2) === '!';
        var inner = jpCompile(q, i + 2 + (not ? 1 : 0), true);
        if (!inner || q.charAt(inner.i) !== ']') return null;
        if (not) inner.steps[inner.steps.length - 1].not = true;
        steps.push({ mv: mv || JP_CHILDREN, steps: inner.steps });
        i = inner.i + 1;
        mv = 0;
        continue;
      }
      if (q.slice(i, i + 3) === '[*]') {
        steps.push({ mv: mv || JP_CHILDREN, k: '*' });
        i += 3;
        mv = 0;
        continue;
      }
      var keys = jpKeys(q, i + 1);
      if (!keys) return null;
      steps.push({ mv: mv || JP_CHILDREN, k: keys.k });
      i = keys.i + 1;
      mv = 0;
    }
    if (mv) return null;
    return { steps: steps, i: i };
  }

  /** The keys of a bracket, `['a', "b", 0, -1, c]`, from just after its `[` to its `]`. */
  function jpKeys(q, i) {
    var keys = [];
    for (;;) {
      if (i >= q.length) return null;
      var c = q.charAt(i);
      if (c === ']') break;
      if (c === ',' || c === ' ') { i++; continue; }
      if (c === "'" || c === '"') {
        var end = i + 1, s = '';
        for (;;) {
          if (end >= q.length) return null;
          var d = q.charAt(end);
          if (d === '\\' && q.charAt(end + 1) === c) { s += c; end += 2; continue; }
          if (d === c) break;
          s += d;
          end++;
        }
        keys.push(s);
        i = end + 1;
        continue;
      }
      var n = /^-?\d+/.exec(q.slice(i));
      if (n) { keys.push(parseInt(n[0], 10)); i += n[0].length; continue; }
      var name = JP_NAME.exec(q.slice(i));
      if (!name) return null;
      keys.push(name[0]);
      i += name[0].length;
    }
    return { k: keys.length === 1 ? keys[0] : keys, i: i };
  }

  /** A filter's comparison (`=="x"]`) onto its last step; where the path goes on from. */
  function jpTestOf(q, step, i) {
    var m = JP_TEST.exec(q.slice(i));
    if (!m) return i;
    var value = m[2];
    var re = m[1] === '=' ? /^\/(.+)\/([a-z]*)$/.exec(value) : null;
    if (re) {
      try { step.re = new RegExp(re[1], re[2].replace('g', '')); step.op = '='; } catch (_e) {}
    } else {
      try { step.rval = nativeParse(value); step.op = m[1] === '=' ? '==' : m[1]; } catch (_e) {}
    }
    return i + m[1].length + value.length;
  }

  function jpResolve(holder, path) {
    var obj = holder;
    for (var i = 0; i < path.length - 1; i++) obj = isObject(obj) ? obj[path[i]] : undefined;
    var key = path[path.length - 1];
    return { obj: obj, key: key, value: isObject(obj) ? obj[key] : undefined };
  }

  function jpRun(steps, holder, pathIn, budget) {
    var found = [];
    for (var s = 0; s < steps.length; s++) {
      var step = steps[s];
      if (step.mv === JP_ROOT) found = [['$']];
      else if (step.mv === JP_CURRENT) found = [pathIn];
      else found = jpMatches(found, step, holder, budget);
    }
    return found;
  }

  /** Each child (and, [deep], each descendant) of [value], parents first: visit(owner, key, path from value). */
  function jpEach(value, deep, budget, visit) {
    var seen = typeof WeakSet === 'function' ? new WeakSet() : null;
    (function walk(obj, path) {
      if (obj === null || typeof obj !== 'object') return;
      if (seen) { if (seen.has(obj)) return; seen.add(obj); }
      var keys = Array.isArray(obj) ? obj.map(function (_, n) { return n; }) : Object.keys(obj);
      for (var k = 0; k < keys.length; k++) {
        if (--budget.left < 0) return;
        var p = path.concat([keys[k]]);
        visit(obj, keys[k], p);
        if (deep) walk(obj[keys[k]], p);
      }
    })(value, []);
  }

  function jpMatches(listIn, step, holder, budget) {
    var out = [];
    listIn.forEach(function (pathIn) {
      var owner = jpResolve(holder, pathIn).value;
      var deep = step.mv === JP_DESCENDANTS;
      if (step.k === '*') {
        jpEach(owner, deep, budget, function (_obj, _key, path) { out.push(pathIn.concat(path)); });
      } else if (step.k !== undefined) {
        var keys = Array.isArray(step.k) ? step.k : [step.k];
        keys.forEach(function (k) {
          var key = jpTest(step, owner, k);
          if (key !== undefined) out.push(pathIn.concat([key]));
        });
        if (deep) {
          jpEach(owner, true, budget, function (obj, key, path) {
            keys.forEach(function (k) {
              var inner = jpTest(step, obj[key], k);
              if (inner !== undefined) out.push(pathIn.concat(path, [inner]));
            });
          });
        }
      } else if (step.steps) {
        // A filter on an object tests the object; on an array, each of its items.
        if (!Array.isArray(owner)) {
          if (jpRun(step.steps, holder, pathIn, budget).length) out.push(pathIn);
          if (!deep) return;
        }
        jpEach(owner, deep, budget, function (obj, key, path) {
          if (Array.isArray(obj[key])) return;
          var at = pathIn.concat(path);
          if (jpRun(step.steps, holder, at, budget).length) out.push(at);
        });
      }
    });
    return out;
  }

  /** The key [key] of [owner] when it is there and passes the step's comparison; undefined when not. */
  function jpTest(step, owner, key) {
    if (owner === null || typeof owner !== 'object') return undefined;
    if (typeof key === 'number') {
      if (!Array.isArray(owner)) return undefined;
      if (key < 0) key += owner.length;
    }
    var own = Object.prototype.hasOwnProperty.call(owner, key);
    if (step.op !== undefined && !own) return undefined;
    var v = own ? owner[key] : undefined;
    var ok;
    switch (step.op) {
      case '==': ok = v === step.rval; break;
      case '!=': ok = v !== step.rval; break;
      case '<': ok = v < step.rval; break;
      case '<=': ok = v <= step.rval; break;
      case '>': ok = v > step.rval; break;
      case '>=': ok = v >= step.rval; break;
      case '^=': ok = String(v).indexOf(String(step.rval)) === 0; break;
      case '$=': ok = String(v).slice(-String(step.rval).length) === String(step.rval); break;
      case '*=': ok = String(v).indexOf(String(step.rval)) !== -1; break;
      case '=': ok = step.re.test(String(v)); break;
      default: ok = own;
    }
    return ok === (step.not !== true) ? key : undefined;
  }

  /** A copy of [obj] changed by [path], or undefined when the path finds nothing in it (obj is left as it was). */
  function editedCopy(path, obj) {
    if (!isObject(obj)) return undefined;
    try { if (!path.matches(obj)) return undefined; } catch (_e) { return undefined; }
    var copy;
    try { copy = nativeParse(nativeStringify(obj)); } catch (_e) { return undefined; }
    if (!isObject(copy)) return undefined;
    var out = path.apply(copy);
    return out ? out.value : undefined;
  }

  /** JSON text changed by [path]; the text as it was when it is not JSON or the path finds nothing. */
  function jsonTextEditor(path) {
    return function (text) {
      var data;
      try { data = nativeParse(text); } catch (_e) { return text; }
      if (!isObject(data)) return text;
      var out = path.apply(data);
      return out ? nativeStringify(out.value) : text;
    };
  }

  /** The function at [chain] (JSON.stringify, Node.prototype.appendChild...) now runs as run(original, self, args). */
  function wrapFunctionAt(chain, run) {
    var parts = String(chain || '').split('.');
    var owner = root;
    for (var i = 0; i < parts.length - 1; i++) {
      if (!isObject(owner)) return;
      try { owner = owner[parts[i]]; } catch (_e) { return; }
    }
    var name = parts[parts.length - 1];
    if (!name || !isObject(owner)) return;
    var original;
    try { original = owner[name]; } catch (_e) { return; }
    if (typeof original !== 'function') return;
    try {
      owner[name] = asNative(original, function () {
        return run(original, this, Array.prototype.slice.call(arguments));
      });
    } catch (_e) {}
  }

  /** A query a list may use: one that writes values only from uBlock Origin's own lists ([trusted]). */
  function queryFor(text, trusted) {
    var path = jsonPath(text);
    return path && (!path.assigns || trusted) ? path : null;
  }

  /**
   * edit-inbound-object: the object handed to the function at [chain] as its [argPos]th argument (from the end when
   * negative) is changed by the [query] before the function sees it: JSON.stringify's, for what a page sends.
   */
  function editInboundObject(trusted) {
    return function (chain, argPos, query) {
      var path = queryFor(query, trusted);
      var pos = parseInt(argPos, 10);
      if (!path || !chain || isNaN(pos)) return;
      wrapFunctionAt(chain, function (original, self, args) {
        var at = pos >= 0 ? pos : args.length + pos;
        if (at >= 0 && at < args.length) {
          var edited = editedCopy(path, args[at]);
          if (edited !== undefined) args[at] = edited;
        }
        return original.apply(self, args);
      });
    };
  }
  S['edit-inbound-object'] = editInboundObject(false);
  S['trusted-edit-inbound-object'] = editInboundObject(true);

  /** edit-outbound-object: what the function at [chain] returns is changed by the [query]. */
  function editOutboundObject(trusted) {
    return function (chain, query) {
      var path = queryFor(query, trusted);
      if (!path || !chain) return;
      wrapFunctionAt(chain, function (original, self, args) {
        var result = original.apply(self, args);
        var edited = editedCopy(path, result);
        return edited === undefined ? result : edited;
      });
    };
  }
  S['edit-outbound-object'] = editOutboundObject(false);
  S['trusted-edit-outbound-object'] = editOutboundObject(true);

  /** json-edit: data the page reads with JSON.parse or Response.json is changed by the [query]. */
  function jsonEdit(trusted) {
    return function (query) {
      var path = queryFor(query, trusted);
      if (!path) return;
      var edit = function (data) {
        if (!isObject(data)) return data;
        var out = path.apply(data);
        return out ? out.value : data;
      };
      var parse = JSON.parse;
      JSON.parse = asNative(parse, function () { return edit(parse.apply(this, arguments)); });
      if (typeof Response !== 'undefined' && Response.prototype.json) {
        var json = Response.prototype.json;
        Response.prototype.json = asNative(json, function () { return json.apply(this, arguments).then(edit); });
      }
    };
  }
  S['json-edit'] = jsonEdit(false);
  S['trusted-json-edit'] = jsonEdit(true);

  /** json-edit-fetch-response: fetch() answers for requests matching propsToMatch are changed by the [query]. */
  function jsonEditFetchResponse(trusted) {
    return function (query) {
      var path = queryFor(query, trusted);
      if (!path) return;
      var matches = requestMatcher(extraArg(Array.prototype.slice.call(arguments, 1), 'propsToMatch'));
      rewriteFetch(function (request) { return matches(request); }, jsonTextEditor(path));
    };
  }
  S['json-edit-fetch-response'] = jsonEditFetchResponse(false);
  S['trusted-json-edit-fetch-response'] = jsonEditFetchResponse(true);

  /** json-edit-xhr-response: XMLHttpRequest answers for requests matching propsToMatch are changed by the [query]. */
  function jsonEditXhrResponse(trusted) {
    return function (query) {
      var path = queryFor(query, trusted);
      if (!path) return;
      var matches = requestMatcher(extraArg(Array.prototype.slice.call(arguments, 1), 'propsToMatch'));
      rewriteXhr(function (request) { return matches(request); }, jsonTextEditor(path));
    };
  }
  S['json-edit-xhr-response'] = jsonEditXhrResponse(false);
  S['trusted-json-edit-xhr-response'] = jsonEditXhrResponse(true);

  /** json-edit-fetch-request: the JSON a page sends with fetch() to matching requests is changed by the [query]. */
  function jsonEditFetchRequest(trusted) {
    return function (query) {
      var path = queryFor(query, trusted);
      if (!path || typeof root.fetch !== 'function') return;
      var matches = requestMatcher(extraArg(Array.prototype.slice.call(arguments, 1), 'propsToMatch'));
      var edit = jsonTextEditor(path);
      var original = root.fetch;
      root.fetch = asNative(original, function (input, init) {
        try {
          if (init && typeof init.body === 'string' && matches(requestOf(input, init))) {
            var body = edit(init.body);
            if (body !== init.body) {
              var copy = {};
              Object.keys(init).forEach(function (k) { copy[k] = init[k]; });
              copy.body = body;
              return original.call(this, input, copy);
            }
          }
        } catch (_e) {}
        return original.apply(this, arguments);
      });
    };
  }
  S['json-edit-fetch-request'] = jsonEditFetchRequest(false);
  S['trusted-json-edit-fetch-request'] = jsonEditFetchRequest(true);

  /** json-edit-xhr-request: the JSON a page sends with XMLHttpRequest to matching requests is changed by the [query]. */
  function jsonEditXhrRequest(trusted) {
    return function (query) {
      var path = queryFor(query, trusted);
      var X = root.XMLHttpRequest;
      if (!path || typeof X !== 'function' || !xhrUrls) return;
      hookXhrOpen();
      var matches = requestMatcher(extraArg(Array.prototype.slice.call(arguments, 1), 'propsToMatch'));
      var edit = jsonTextEditor(path);
      var send = X.prototype.send;
      X.prototype.send = asNative(send, function (body) {
        try {
          var request = xhrUrls.get(this);
          if (typeof body === 'string' && request && matches(request)) return send.call(this, edit(body));
        } catch (_e) {}
        return send.apply(this, arguments);
      });
    };
  }
  S['json-edit-xhr-request'] = jsonEditXhrRequest(false);
  S['trusted-json-edit-xhr-request'] = jsonEditXhrRequest(true);

  // ---- Chaya's own: the guard and video ads, on every site where ads are blocked --------------------------------

  /**
   * chaya-guard: tells the app which link or form the person tapped (ChayaScriptlets.tap), so a page sending them, or a
   * window, somewhere else on that tap is known not to be what they asked for. A tap on an invisible link laid over
   * the page (an ad's click-catcher over a player) counts as a tap on nothing, so the app stops where it leads and
   * offers it, and the next tap goes through to what is under it. A link whose address a page swaps as the finger
   * goes down (to send the tap to an ad) is reported as it was.
   */
  S['chaya-guard'] = function () {
    var bridge = bridgeOf();
    if (!bridge || typeof bridge.tap !== 'function' || typeof root.addEventListener !== 'function') return;
    var top = false;
    try { top = root.top === root; } catch (_e) {}
    var down = null;

    function targetOf(e) {
      var path = typeof e.composedPath === 'function' ? e.composedPath() : null;
      return path && path.length ? path[0] : e.target;
    }
    function linkOf(node) {
      for (var el = node; el && el.nodeType === 1; el = el.parentElement || (el.parentNode && el.parentNode.host)) {
        var name = String(el.localName || el.tagName || '').toLowerCase();
        if ((name === 'a' || name === 'area') && el.href) return el;
      }
      return null;
    }
    function hrefOf(a) {
      var h = a.href;
      if (h && typeof h === 'object' && 'baseVal' in h) h = h.baseVal; // an SVG link
      try { return new URL(String(h), root.location.href).href; } catch (_e) { return String(h || ''); }
    }
    function hostOf(url) {
      try { return new URL(url, root.location.href).hostname; } catch (_e) { return ''; }
    }
    function transparent(color) {
      if (!color || color === 'transparent') return true;
      var m = /rgba?\(([^)]*)\)/.exec(color);
      if (!m) return false;
      var parts = m[1].split(/[\s,\/]+/).filter(Boolean);
      return parts.length > 3 && parseFloat(parts[3]) < 0.1;
    }
    /** Shows something: text, a picture, a background. */
    function visible(_el, style) {
      if (!style) return true;
      if (style.backgroundImage && style.backgroundImage !== 'none') return true;
      if (!transparent(style.backgroundColor)) return true;
      if (parseFloat(style.borderTopWidth) > 0 && !transparent(style.borderTopColor)) return true;
      return false;
    }
    /**
     * An invisible link over much of the page: it covers a fifth of the screen or more (a player, on a phone), goes
     * to another site, and shows nothing (see-through, hidden, or empty with no background), as click-catchers are.
     */
    function overlay(a, href) {
      if (typeof root.getComputedStyle !== 'function' || typeof a.getBoundingClientRect !== 'function') return false;
      var host = hostOf(href);
      if (!host || host === root.location.hostname) return false;
      var r = a.getBoundingClientRect();
      var area = (root.innerWidth || 0) * (root.innerHeight || 0);
      if (!area || r.width * r.height < area / 5) return false;
      var opacity = 1;
      for (var el = a; el && el.nodeType === 1; el = el.parentElement) {
        var s = root.getComputedStyle(el);
        if (!s) break;
        if (s.visibility === 'hidden') return true;
        var o = parseFloat(s.opacity);
        if (!isNaN(o)) opacity *= o;
      }
      if (opacity < 0.1) return true;
      if (String(a.textContent || '').trim()) return false;
      if (a.querySelector && a.querySelector('img,video,picture,canvas,svg,iframe,object,embed,input,button')) return false;
      if (visible(a, root.getComputedStyle(a))) return false;
      var inside = a.querySelectorAll ? a.querySelectorAll('*') : [];
      for (var i = 0; i < inside.length && i < 50; i++) if (visible(inside[i], root.getComputedStyle(inside[i]))) return false;
      return true;
    }
    function report(target) {
      try { bridge.tap(String(target || ''), String(root.location.href), top); } catch (_e) {}
    }

    root.addEventListener('pointerdown', function (e) {
      if (!e.isTrusted) return;
      var a = linkOf(targetOf(e));
      down = a ? { link: a, href: hrefOf(a) } : null;
    }, true);
    // A middle click (`auxclick`) opens a link in a new tab without a `click`: it is a click on that link too.
    function clicked(e) {
      if (!e.isTrusted) return;
      var a = linkOf(targetOf(e));
      if (!a) { report(''); return; }
      var href = hrefOf(a);
      if (overlay(a, href)) {
        try { a.style.setProperty('pointer-events', 'none', 'important'); } catch (_x) {}
        report('');
        return;
      }
      // Swapped since the finger went down, to another site: the page's doing, not the link the person saw.
      if (down && down.link === a && down.href !== href) {
        var now = hostOf(href);
        if (now !== hostOf(down.href) && now !== root.location.hostname) href = down.href;
      }
      report(href);
    }
    root.addEventListener('click', clicked, true);
    root.addEventListener('auxclick', clicked, true);
    root.addEventListener('submit', function (e) {
      if (!e.isTrusted) return;
      var form = e.target;
      // The attribute, not form.action, which a field named "action" stands in for.
      var action = form && typeof form.getAttribute === 'function' ? form.getAttribute('action') : null;
      try { report(new URL(action || '', root.location.href).href); } catch (_x) { report(String(root.location.href)); }
    }, true);
  };

  /** A VAST or VMAP answer (a video ad server's) emptied of its ads; null when [text] is not one or holds none. */
  function emptiedVideoAd(text) {
    if (typeof text !== 'string' || text.length < 16) return null;
    var head = /^\s*(?:<\?xml[^>]*\?>\s*)?(?:<!--[\s\S]*?-->\s*)*<((?:[\w-]+:)?(?:VAST|VMAP))\b([^>]*)>/i.exec(text.slice(0, 2000));
    if (!head) return null;
    if (/VMAP$/i.test(head[1])) {
      if (!/<(?:[\w-]+:)?AdBreak\b/i.test(text)) return null;
      return '<?xml version="1.0" encoding="UTF-8"?><vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"></vmap:VMAP>';
    }
    if (!/<Ad\b/.test(text)) return null;
    var version = /version\s*=\s*["']([\d.]+)["']/i.exec(head[2]);
    return '<?xml version="1.0" encoding="UTF-8"?><VAST version="' + (version ? version[1] : '3.0') + '"></VAST>';
  }

  /** Calls [wrap] with a global function (a video player's) when the page defines it, and uses what wrap gives. */
  function onGlobalFunction(name, wrap) {
    var held = root[name];
    if (typeof held === 'function') {
      try { root[name] = wrap(held); } catch (_e) {}
      return;
    }
    var desc = Object.getOwnPropertyDescriptor(root, name);
    if (desc && !desc.configurable) return;
    try {
      Object.defineProperty(root, name, {
        configurable: true, enumerable: true,
        get: function () { return held; },
        set: function (v) {
          try { held = typeof v === 'function' ? wrap(v) : v; } catch (_e) { held = v; }
        },
      });
    } catch (_e) {}
  }

  function stripKeys(obj, keys) {
    if (!isObject(obj)) return;
    for (var i = 0; i < keys.length; i++) delete obj[keys[i]];
  }

  /**
   * chaya-video-ads: video ads on every site, whoever serves them. An ad server's answer (VAST or VMAP) read with
   * XMLHttpRequest or fetch arrives empty, which a player takes as "no ads" and starts the video; and the players most
   * used on video sites (JW Player, Fluid Player, Playerjs, Plyr) are set up without their ad settings.
   */
  S['chaya-video-ads'] = function () {
    rewriteXhr(function () { return true; }, function (t) { var e = emptiedVideoAd(t); return e === null ? t : e; });
    rewriteFetch(function (_request, type, url) {
      return /xml/i.test(type) || /vast|vmap|\.xml(\?|$)/i.test(String(url || ''));
    }, function (t) { var e = emptiedVideoAd(t); return e === null ? t : e; });
    if (typeof Proxy !== 'function' || typeof Reflect === 'undefined') return;

    onGlobalFunction('jwplayer', function (jw) {
      return new Proxy(jw, {
        apply: function (target, self, args) {
          var api = Reflect.apply(target, self, args);
          try {
            if (isObject(target.defaults)) delete target.defaults.advertising;
            if (api && typeof api.setup === 'function' && !api.__chayaSetup) {
              var setup = api.setup;
              Object.defineProperty(api, '__chayaSetup', { value: true });
              api.setup = function (config) {
                if (isObject(config)) {
                  delete config.advertising;
                  if (Array.isArray(config.playlist)) config.playlist.forEach(function (item) { stripKeys(item, ['adschedule']); });
                }
                return setup.apply(this, arguments);
              };
            }
          } catch (_e) {}
          return api;
        },
      });
    });
    onGlobalFunction('fluidPlayer', function (fluid) {
      return new Proxy(fluid, {
        apply: function (target, self, args) {
          try {
            var options = args[1];
            if (isObject(options) && isObject(options.vastOptions)) {
              options.vastOptions.adList = [];
              delete options.vastOptions.vastAdvanced;
            }
          } catch (_e) {}
          return Reflect.apply(target, self, args);
        },
      });
    });
    onGlobalFunction('Playerjs', function (playerjs) {
      return new Proxy(playerjs, {
        construct: function (target, args, newTarget) {
          stripKeys(args[0], ['preroll', 'midroll', 'postroll', 'pauseroll', 'prerolls', 'vast', 'vastp']);
          return Reflect.construct(target, args, newTarget);
        },
      });
    });
    onGlobalFunction('Plyr', function (plyr) {
      return new Proxy(plyr, {
        construct: function (target, args, newTarget) {
          try { if (isObject(args[1]) && isObject(args[1].ads)) args[1].ads.enabled = false; } catch (_e) {}
          return Reflect.construct(target, args, newTarget);
        },
      });
    });
  };

  /**
   * chaya-youtube: on YouTube, what the lists leave. uBlock Origin's own YouTube rules (in the lists Chaya fetches each
   * week) take the ads out of the player's data; when an ad still starts, this runs it to its end at once (seeks past
   * it, presses its Skip button), and hides the boxes ads leave in the feeds, the search results and beside the video.
   * Nothing changes while no ad plays.
   */
  S['chaya-youtube'] = function () {
    if (typeof document === 'undefined') return;
    var host = '';
    try { host = String(root.location.hostname); } catch (_e) { return; }
    if (!/(^|\.)(youtube\.com|youtube-nocookie\.com|youtubekids\.com)$/.test(host)) return;

    var AD_PLAYER = '.html5-video-player.ad-showing, .html5-video-player.ad-interrupting';
    var SKIP = '.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, .ytp-ad-skip-button-slot button, ' +
      '.ytp-ad-skip-button-container button';
    var BOXES = [
      '#masthead-ad', '#player-ads', 'ytd-ad-slot-renderer', 'ytd-in-feed-ad-layout-renderer', 'ytd-banner-promo-renderer',
      'ytd-statement-banner-renderer', 'ytd-promoted-sparkles-web-renderer', 'ytd-promoted-video-renderer',
      'ytd-compact-promoted-video-renderer', 'ytd-display-ad-renderer', 'ytd-action-companion-ad-renderer',
      'ytd-companion-slot-renderer', 'ytd-search-pyv-renderer', 'ytd-player-legacy-desktop-watch-ads-renderer',
      '.ytp-ad-overlay-container', '.ytp-ad-overlay-slot', '.ytp-ad-image-overlay', '.ytp-ad-text-overlay',
      'ytm-promoted-sparkles-web-renderer', 'ytm-promoted-sparkles-text-search-renderer', 'ytm-promoted-video-renderer',
      'ytm-companion-ad-renderer', 'ytm-companion-slot', 'ytm-ad-slot-renderer', 'ad-slot-renderer',
    ];
    // Apart: a browser that cannot read :has() drops the whole rule it is in.
    var EMPTIED = [
      'ytd-rich-item-renderer:has(> #content > ytd-ad-slot-renderer)',
      'ytd-rich-section-renderer:has(ytd-statement-banner-renderer)',
      'ytm-rich-item-renderer:has(ad-slot-renderer)', 'ytm-item-section-renderer:has(> lazy-list > ad-slot-renderer:only-child)',
    ];

    function hideBoxes() {
      var parent = document.head || document.documentElement;
      if (!parent) return false;
      var style = document.createElement('style');
      style.textContent = BOXES.join(',\n') + ' { display: none !important; }\n' +
        EMPTIED.map(function (s) { return s + ' { display: none !important; }'; }).join('\n');
      parent.appendChild(style);
      return true;
    }
    if (!hideBoxes()) document.addEventListener('DOMContentLoaded', hideBoxes, { once: true });

    function skipAd() {
      var player = document.querySelector(AD_PLAYER);
      if (!player) return;
      var button = player.querySelector(SKIP);
      if (button) { try { button.click(); } catch (_e) {} }
      var video = player.querySelector('video');
      if (!video) return;
      var length = video.duration;
      if (isFinite(length) && length > 0 && video.currentTime < length - 0.25) {
        try { video.currentTime = length; } catch (_e) {}
      }
    }
    // An ad's video starts (its length known) or plays; and now and then, for one that slipped past both.
    ['loadedmetadata', 'playing', 'durationchange'].forEach(function (name) {
      document.addEventListener(name, function () { try { skipAd(); } catch (_e) {} }, true);
    });
    setInterval(function () { try { skipAd(); } catch (_e) {} }, 500);
  };

  // ---- More of the lists' scriptlets -----------------------------------------------------------------------------

  /**
   * The calls that led here, written as uBlock Origin writes them for the lists' stack needles: one frame a line,
   * joined by tabs, each `name url:line:1`, the page's own address as `inlineScript` and a script with no address
   * (one injected, as Chaya's are) as `injectedScript`; the first frame, this one, gives way to `stackDepth:N`. A
   * needle such as `/(?=^(?!.*\.js))/` (no script file anywhere in the calls) then means what its rule meant.
   */
  function stackTrace() {
    var raw = '';
    try { raw = String(new Error().stack); } catch (_e) {}
    var page = String(root.location && root.location.href || '').split('#')[0];
    var frames = [];
    raw.split(/[\n\r]+/).forEach(function (line) {
      line = line.trim();
      var m = /(.*?@)?(\S+)(:\d+):\d+\)?$/.exec(line);
      if (!m) return;
      var url = m[2];
      if (url.charAt(0) === '(') url = url.slice(1);
      if (url === page) url = 'inlineScript';
      else if (url.indexOf('<anonymous>') === 0) url = 'injectedScript';
      var name = m[1] !== undefined ? m[1].slice(0, -1) : line.slice(0, m.index).trim();
      if (name.indexOf('at') === 0) name = name.slice(2).trim();
      frames.push(' ' + (name + ' ' + url + m[3] + ':1').trim());
    });
    frames[0] = 'stackDepth:' + (frames.length - 1);
    return frames.join('\t');
  }

  /** abort-on-stack-trace: touching the property at [path] stops the script when the calls that led there match [needle]. */
  S['abort-on-stack-trace'] = function (path, needle) {
    if (!path) return;
    var wanted = needleOf(needle);
    onPath(root, String(path), function (owner, prop) {
      var desc = Object.getOwnPropertyDescriptor(owner, prop);
      if (desc && !desc.configurable) return;
      var held;
      try { held = owner[prop]; } catch (_e) {}
      var check = function () {
        if (wanted.matches(stackTrace())) throw abortError();
      };
      try {
        Object.defineProperty(owner, prop, {
          configurable: true,
          get: function () { check(); return desc && desc.get ? desc.get.call(this) : held; },
          set: function (v) { check(); if (desc && desc.set) desc.set.call(this, v); else held = v; },
        });
      } catch (_e) {}
    });
  };

  /** nowebrtc: no WebRTC connections (pop-under scripts use them to reach ad servers no list can see). */
  S['nowebrtc'] = function () {
    ['RTCPeerConnection', 'webkitRTCPeerConnection'].forEach(function (name) {
      if (typeof root[name] !== 'function') return;
      var Fake = function () {};
      ['close', 'addIceCandidate', 'setLocalDescription', 'setRemoteDescription', 'addTrack', 'removeTrack'].forEach(function (m) {
        Fake.prototype[m] = function () { return Promise.resolve(); };
      });
      Fake.prototype.createOffer = Fake.prototype.createAnswer = function () {
        return Promise.reject(new Error('WebRTC is off'));
      };
      Fake.prototype.createDataChannel = function () { return { close: noop, send: noop, addEventListener: noop }; };
      Fake.prototype.addEventListener = Fake.prototype.removeEventListener = noop;
      try { Object.defineProperty(root, name, { configurable: true, writable: true, value: Fake }); } catch (_e) {}
    });
  };

  /** The values set-cookie and set-*-storage-item may write: words a site uses for "seen" and "off", small numbers. */
  function safeValue(text) {
    var v = text == null ? '' : String(text);
    if (/^-?\d{1,5}$/.test(v)) return Math.abs(Number(v)) <= 32767 ? v : null;
    var words = ['', 'true', 'false', 'yes', 'no', 'y', 'n', 'on', 'off', 'ok', 'accept', 'accepted', 'reject',
      'rejected', 'allow', 'allowed', 'deny', 'denied', 'approve', 'approved', 'hide', 'hidden', 'checked',
      'unchecked', 'necessary', 'required', 'essential', 'nonessential', 'forever', 'done', 'dismiss', 'dismissed',
      'closed', 'seen', 'visible', 'none', 'null', 'undefined', 'emptyObj', 'emptyArr', '$remove$'];
    return words.indexOf(v) >= 0 ? v : null;
  }

  /** The value a trusted rule writes: `$now$`, `$currentDate$`, `$currentISODate$`, else as written. */
  function trustedValue(text) {
    var v = text == null ? '' : String(text);
    if (v === '$now$') return String(Date.now());
    if (v === '$currentDate$') return new Date().toUTCString();
    if (v === '$currentISODate$') return new Date().toISOString();
    return v;
  }

  function writeCookie(name, value, path, maxAgeSeconds) {
    if (typeof document === 'undefined' || !name) return;
    var cookie = encodeURIComponent(name) + '=' + encodeURIComponent(value);
    if (path !== 'none') cookie += '; path=' + (path || '/');
    if (maxAgeSeconds) cookie += '; max-age=' + maxAgeSeconds;
    try { document.cookie = cookie; } catch (_e) {}
  }

  /** set-cookie: the cookie [name] holds [value] (one of the safe values), as a site that thinks its pop-up was seen. */
  S['set-cookie'] = function (name, value, path) {
    var v = safeValue(value);
    if (v === null || v === '$remove$') return;
    writeCookie(name, v, path);
  };

  /** trusted-set-cookie: the cookie [name] holds [value], whatever it is, for [offset] seconds when given. */
  S['trusted-set-cookie'] = function (name, value, offset, path) {
    var seconds = Number(offset);
    writeCookie(name, trustedValue(value), path, seconds > 0 ? Math.floor(seconds) : 0);
  };

  /** remove-cookie: cookies whose names match [needle] are taken away, now and as the page is left. */
  S['remove-cookie'] = function (needle) {
    if (typeof document === 'undefined') return;
    var wanted = needleOf(needle);
    var remove = function () {
      String(document.cookie || '').split(';').forEach(function (part) {
        var name = part.split('=')[0].trim();
        if (!name || !wanted.matches(name)) return;
        var host = root.location.hostname;
        ['', '; domain=' + host, '; domain=.' + host.split('.').slice(-2).join('.')].forEach(function (domain) {
          try { document.cookie = name + '=; max-age=0; path=/' + domain; } catch (_e) {}
        });
      });
    };
    remove();
    if (typeof root.addEventListener === 'function') root.addEventListener('beforeunload', remove);
  };

  function setStorageItem(kind, key, value, trusted) {
    var storage;
    try { storage = root[kind]; } catch (_e) { return; }
    if (!storage || !key) return;
    var v = trusted ? trustedValue(value) : safeValue(value);
    if (v === null) return;
    try {
      if (v === '$remove$') {
        var pattern = /^\/(.+)\/([gimsu]*)$/.test(key) ? patternOf(key) : null;
        if (pattern === null) { storage.removeItem(key); return; }
        for (var i = storage.length - 1; i >= 0; i--) {
          var k = storage.key(i);
          if (k !== null && pattern.test(k)) storage.removeItem(k);
        }
        return;
      }
      var stored = v === 'emptyObj' ? '{}' : v === 'emptyArr' ? '[]' : v === 'undefined' ? 'undefined' : v;
      storage.setItem(key, stored);
    } catch (_e) {}
  }
  S['set-local-storage-item'] = function (key, value) { setStorageItem('localStorage', key, value, false); };
  S['set-session-storage-item'] = function (key, value) { setStorageItem('sessionStorage', key, value, false); };
  S['trusted-set-local-storage-item'] = function (key, value) { setStorageItem('localStorage', key, value, true); };
  S['trusted-set-session-storage-item'] = function (key, value) { setStorageItem('sessionStorage', key, value, true); };

  /**
   * href-sanitizer: links [selector] finds go straight to where they lead: the address in their own `?param`
   * (`?url`), an attribute (`[data-href]`) or their text, instead of through an ad or tracking page.
   */
  S['href-sanitizer'] = function (selector, source) {
    if (!selector) return;
    var from = source || 'text';
    var valid = function (u) { return /^https?:\/\//.test(u) ? u : null; };
    whilePageGrows(function () {
      var links = document.querySelectorAll(selector);
      for (var i = 0; i < links.length; i++) {
        var a = links[i], target = null;
        if (from === 'text') target = valid(String(a.textContent || '').trim());
        else if (from.charAt(0) === '[' && from.charAt(from.length - 1) === ']') target = valid(String(a.getAttribute(from.slice(1, -1)) || ''));
        else if (from.charAt(0) === '?') {
          try { target = valid(new URL(a.href, root.location.href).searchParams.get(from.slice(1)) || ''); } catch (_e) {}
        }
        if (target && a.getAttribute('href') !== target) a.setAttribute('href', target);
      }
    });
  };

  /** XML [doc] without what [selector] picks: `xpath(...)` or a CSS selector. Returns whether anything was taken out. */
  function pruneXml(doc, selector) {
    var nodes = [];
    var xp = /^xpath\((.+)\)$/.exec(selector);
    if (xp) {
      var found = doc.evaluate(xp[1], doc, null, 7 /* ORDERED_NODE_SNAPSHOT_TYPE */, null);
      for (var i = 0; i < found.snapshotLength; i++) nodes.push(found.snapshotItem(i));
    } else {
      nodes = Array.prototype.slice.call(doc.querySelectorAll(selector));
    }
    nodes.forEach(function (node) {
      if (node.nodeType === 2 && node.ownerElement) node.ownerElement.removeAttribute(node.name);
      else if (node.parentNode) node.parentNode.removeChild(node);
    });
    return nodes.length > 0;
  }

  /**
   * xml-prune: an XML answer (a video ad server's VAST or VMAP) for addresses matching [url] loses what [selector]
   * picks, when [check] (a selector too) finds something or is not given.
   */
  S['xml-prune'] = function (selector, check, url) {
    if (!selector || typeof DOMParser !== 'function' || typeof XMLSerializer !== 'function') return;
    var wantUrl = needleOf(url);
    var rewrite = function (text) {
      if (!/^\s*</.test(text)) return text;
      var doc = new DOMParser().parseFromString(text, 'text/xml');
      if (!doc || doc.getElementsByTagName('parsererror').length) return text;
      if (check && !doc.querySelector(check)) return text;
      return pruneXml(doc, selector) ? new XMLSerializer().serializeToString(doc) : text;
    };
    rewriteXhr(function (request) { return wantUrl.matches(request.url); }, rewrite);
    rewriteFetch(function (_request, _type, address) { return wantUrl.matches(address); }, rewrite);
  };

  /**
   * m3u-prune: a stream's playlist (.m3u8) for addresses matching [url] loses the lines matching [pattern], with the
   * line describing each one, so the ad pieces in the stream are never fetched or played.
   */
  S['m3u-prune'] = function (pattern, url) {
    if (!pattern) return;
    var wantUrl = needleOf(url);
    var regex = /^\/(.+)\/([gimsu]*)$/.exec(String(pattern));
    var rewrite = function (text) {
      if (!/^\s*#EXTM3U/.test(text)) return text;
      if (regex && /s/.test(regex[2])) {
        try { return text.replace(new RegExp(regex[1], regex[2].indexOf('g') >= 0 ? regex[2] : regex[2] + 'g'), ''); } catch (_e) { return text; }
      }
      var wanted = needleOf(pattern);
      var lines = text.split('\n');
      var drop = [];
      for (var i = 0; i < lines.length; i++) {
        if (!wanted.matches(lines[i])) continue;
        drop[i] = true;
        if (/^#EXTINF/.test(lines[i]) && i + 1 < lines.length) drop[i + 1] = true;
        else if (i > 0 && /^#EXTINF/.test(lines[i - 1])) drop[i - 1] = true;
      }
      return lines.filter(function (_, k) { return !drop[k]; }).join('\n');
    };
    rewriteXhr(function (request) { return wantUrl.matches(request.url); }, rewrite);
    rewriteFetch(function (_request, _type, address) { return wantUrl.matches(address); }, rewrite);
  };

  /** trusted-replace-xhr-response: XMLHttpRequest answers matching [props] have [pattern] replaced by [replacement]. */
  S['trusted-replace-xhr-response'] = function (pattern, replacement, props) {
    var re = replacerOf(pattern);
    if (re === null) return;
    var matches = requestMatcher(props);
    rewriteXhr(matches, function (text) { return text.replace(re, replacement == null ? '' : String(replacement)); });
  };

  /** trusted-replace-fetch-response: fetch() answers matching [props] have [pattern] replaced by [replacement]. */
  S['trusted-replace-fetch-response'] = function (pattern, replacement, props) {
    var re = replacerOf(pattern);
    if (re === null) return;
    var matches = requestMatcher(props);
    rewriteFetch(function (request) { return matches(request); }, function (text) {
      return text.replace(re, replacement == null ? '' : String(replacement));
    });
  };

  /** trusted-set-constant: as set-constant, with any value (`json:{...}` for data). */
  S['trusted-set-constant'] = function (path, raw) {
    if (!path) return;
    var text = raw == null ? '' : String(raw);
    var value = constantValueOf(text);
    if (value === NOT_A_VALUE) {
      if (/^json:/.test(text)) {
        try { value = JSON.parse(text.slice(5)); } catch (_e) { return; }
      } else if (/^'.*'$/.test(text)) {
        value = text.slice(1, -1);
      } else {
        try { value = JSON.parse(text); } catch (_e) { value = text; }
      }
    }
    onPath(root, String(path), function (owner, prop) {
      var desc = Object.getOwnPropertyDescriptor(owner, prop);
      if (desc && !desc.configurable) return;
      try {
        Object.defineProperty(owner, prop, {
          configurable: true, enumerable: desc ? desc.enumerable : true,
          get: function () { return value; }, set: noop,
        });
      } catch (_e) {}
    });
  };

  /**
   * trusted-replace-node-text: elements named [nodeName] (script...) whose text matches [pattern] have it replaced by
   * [replacement] as they arrive, before a script runs. Extra arguments: `condition, /regex/` or `includes, /regex/`
   * (only text that also matches it), `excludes, /regex/` (never text that matches it), `sedCount, n` (at most n
   * elements).
   */
  S['trusted-replace-node-text'] = function (nodeName, pattern, replacement) {
    if (typeof MutationObserver === 'undefined' || typeof document === 'undefined') return;
    var re = replacerOf(pattern);
    if (re === null) return;
    var extra = Array.prototype.slice.call(arguments, 3);
    var condition = extraArg(extra, 'condition') || extraArg(extra, 'includes');
    var wantCondition = condition ? needleOf(condition) : null;
    var excludes = extraArg(extra, 'excludes');
    var unwanted = excludes ? needleOf(excludes) : null;
    var limit = Number(extraArg(extra, 'sedCount')) || Infinity;
    var wantName = needleOf('/^' + String(nodeName || '').replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '$/i');
    var count = 0;
    var observer = new MutationObserver(function (mutations) {
      for (var i = 0; i < mutations.length; i++) {
        var added = mutations[i].addedNodes;
        for (var j = 0; j < added.length; j++) {
          var node = added[j];
          if (!wantName.matches(node.nodeName)) continue;
          var text = node.textContent || '';
          re.lastIndex = 0;
          if (!re.test(text) || (wantCondition && !wantCondition.matches(text))) continue;
          if (unwanted && unwanted.matches(text)) continue;
          re.lastIndex = 0;
          node.textContent = text.replace(re, replacement == null ? '' : String(replacement));
          if (++count >= limit) { observer.disconnect(); return; }
        }
      }
    });
    observer.observe(document, { childList: true, subtree: true });
  };

  /** refresh-defuser: a page's `<meta http-equiv=refresh>` (a redirect after a delay) is stopped just as it would go. */
  S['refresh-defuser'] = function (delay) {
    if (typeof document === 'undefined') return;
    var defuse = function () {
      var meta = document.querySelector('meta[http-equiv="refresh" i][content]');
      if (!meta) return;
      var seconds = parseFloat(delay === undefined || delay === '' ? meta.getAttribute('content') : delay) || 0;
      setTimeout(function () { try { root.stop(); } catch (_e) {} }, Math.max(seconds * 1000 - 100, 0));
    };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', defuse, { once: true });
    else defuse();
  };

  /** no-requestAnimationFrame-if: a frame callback whose code matches [pattern] does nothing. */
  S['no-requestAnimationFrame-if'] = function (pattern) {
    var original = root.requestAnimationFrame;
    if (typeof original !== 'function') return;
    var wanted = needleOf(pattern);
    root.requestAnimationFrame = function (callback) {
      if (wanted.matches(fnText(callback))) return original.call(this, noop);
      return original.apply(this, arguments);
    };
  };

  /** disable-newtab-links: links that would open a new tab do nothing. */
  S['disable-newtab-links'] = function () {
    if (typeof document === 'undefined') return;
    document.addEventListener('click', function (e) {
      for (var el = e.target; el && el.nodeType === 1; el = el.parentElement) {
        if (String(el.localName) === 'a' && el.hasAttribute('target')) {
          e.stopPropagation();
          e.preventDefault();
          return;
        }
      }
    }, true);
  };

  function fixed(name, value) {
    try { delete root[name]; } catch (_e) {}
    try { Object.defineProperty(root, name, { configurable: false, value: value }); } catch (_e) {}
  }

  /** popads-dummy: PopAds' script finds its pop-under already there and starts no other. */
  S['popads-dummy'] = function () {
    fixed('PopAds', {});
    fixed('popns', {});
  };

  /** A detector of ad blockers (BlockAdBlock, FuckAdBlock) that always finds none. */
  function NoAdBlockFound() {}
  NoAdBlockFound.prototype.onDetected = function () { return this; };
  NoAdBlockFound.prototype.onNotDetected = function (fn) { if (typeof fn === 'function') setTimeout(fn, 1); return this; };
  NoAdBlockFound.prototype.on = function (detected, fn) { return detected ? this : this.onNotDetected(fn); };
  NoAdBlockFound.prototype.check = function () { return true; };
  NoAdBlockFound.prototype.emitEvent = NoAdBlockFound.prototype.clearEvent = NoAdBlockFound.prototype.setOption = function () { return this; };

  /** nobab: BlockAdBlock finds no ad blocker. */
  S['nobab'] = function () {
    fixed('BlockAdBlock', NoAdBlockFound);
    fixed('blockAdBlock', new NoAdBlockFound());
  };

  /** nofab: FuckAdBlock and SniffAdBlock find no ad blocker. */
  S['nofab'] = function () {
    fixed('FuckAdBlock', NoAdBlockFound);
    fixed('fuckAdBlock', new NoAdBlockFound());
    fixed('SniffAdBlock', NoAdBlockFound);
    fixed('sniffAdBlock', new NoAdBlockFound());
  };

  /** The text a trusted no-xhr/no-fetch rule answers with: as written, or `length:n` characters. */
  function answerText(text) {
    var v = text == null ? '' : String(text);
    var m = /^length:(\d+)(?:-(\d+))?$/.exec(v);
    if (!m) return v;
    return new Array(Math.min(Number(m[2] || m[1]), 100000) + 1).join(' ');
  }

  /** trusted-prevent-xhr: XMLHttpRequest for a request matching [props] gets [body], without reaching the network. */
  S['trusted-prevent-xhr'] = function (props, body) {
    var X = root.XMLHttpRequest;
    if (typeof X !== 'function') return;
    var matches = requestMatcher(props);
    var text = answerText(body);
    var open = X.prototype.open, send = X.prototype.send;
    var blocked = typeof WeakSet === 'function' ? new WeakSet() : null;
    X.prototype.open = function (method, url) {
      if (blocked && matches({ url: String(url), method: String(method).toUpperCase() })) blocked.add(this);
      return open.apply(this, arguments);
    };
    X.prototype.send = function () {
      if (!blocked || !blocked.has(this)) return send.apply(this, arguments);
      var xhr = this;
      var fake = { readyState: 4, status: 200, statusText: 'OK', response: text, responseText: text };
      if (typeof DOMParser === 'function' && /^\s*</.test(text)) {
        try { fake.responseXML = new DOMParser().parseFromString(text, 'text/xml'); } catch (_e) {}
      }
      Object.keys(fake).forEach(function (k) {
        try { Object.defineProperty(xhr, k, { configurable: true, value: fake[k] }); } catch (_e) {}
      });
      setTimeout(function () {
        ['readystatechange', 'load', 'loadend'].forEach(function (type) {
          try { xhr.dispatchEvent(new Event(type)); } catch (_e) {}
        });
      }, 1);
      return undefined;
    };
  };

  /** trusted-prevent-fetch: fetch() for a request matching [props] gets [body], without reaching the network. */
  S['trusted-prevent-fetch'] = function (props, body) {
    if (typeof root.fetch !== 'function' || typeof Response === 'undefined') return;
    var matches = requestMatcher(props);
    var text = answerText(body);
    var original = root.fetch;
    root.fetch = function (input, init) {
      if (matches(requestOf(input, init))) return Promise.resolve(new Response(text, { status: 200, statusText: 'OK' }));
      return original.apply(this, arguments);
    };
  };

  /**
   * trusted-prevent-dom-bypass: a frame the page adds with [method] (Node.prototype.appendChild...) gets the page's
   * own [prop] (fetch...), so a page cannot take a clean copy from a fresh frame and step around the other rules.
   */
  S['trusted-prevent-dom-bypass'] = function (method, prop) {
    if (!method || !prop) return;
    var dot = String(method).lastIndexOf('.');
    if (dot < 0) return;
    var owner;
    try { owner = String(method).slice(0, dot).split('.').reduce(function (o, k) { return o[k]; }, root); } catch (_e) { return; }
    var name = String(method).slice(dot + 1);
    if (!owner || typeof owner[name] !== 'function') return;
    var original = owner[name];
    var mend = function (node) {
      if (!node || node.nodeType !== 1) return;
      var frames = String(node.localName) === 'iframe' ? [node] : (node.querySelectorAll ? node.querySelectorAll('iframe') : []);
      for (var i = 0; i < frames.length; i++) {
        try {
          var w = frames[i].contentWindow;
          if (w && w[prop] !== root[prop]) Object.defineProperty(w, prop, { configurable: true, writable: true, value: root[prop] });
        } catch (_e) {}
      }
    };
    owner[name] = function () {
      var result = original.apply(this, arguments);
      for (var i = 0; i < arguments.length; i++) mend(arguments[i]);
      return result;
    };
  };

  // ---- uBlock Origin's procedural element hiding ------------------------------------------------------------------

  /*
   * The lists' element-hiding rules that CSS alone cannot apply (`example.com##.post:has-text(Sponsored)`,
   * `##.ad-label:upward(2)`, `#?#div:-abp-has(> .adv)`): the app hands this document's ones over as one call,
   * `chaya-hide` with each selector, and this runs them as uBlock Origin's procedural filters do: when the page is
   * read, then again as it changes. What they select is hidden, unless the rule ends in an action: `:remove()` takes
   * it out, `:style(...)` sets that style, `:remove-attr(...)` and `:remove-class(...)` take those away.
   */
  var PROCEDURAL_OPS = {
    'has-text': 1, 'contains': 1, '-abp-contains': 1, 'upward': 1, 'nth-ancestor': 1, 'xpath': 1,
    'matches-css': 1, 'matches-css-before': 1, 'matches-css-after': 1, 'matches-attr': 1, 'matches-path': 1,
    'matches-prop': 1, 'matches-media': 1, 'min-text-length': 1, 'others': 1, 'watch-attr': 1, '-abp-has': 1,
    'if': 1, 'if-not': 1, 'has': 1, 'not': 1, 'remove': 1, 'style': 1, 'remove-attr': 1, 'remove-class': 1,
  };
  var PROCEDURAL_ACTIONS = { 'remove': 1, 'style': 1, 'remove-attr': 1, 'remove-class': 1 };

  /** Where the `(` opened at [open] in [s] closes, minding quotes, brackets, escapes and /regex/; -1 when it does not. */
  function closingParen(s, open) {
    var depth = 0, quote = '';
    for (var i = open; i < s.length; i++) {
      var c = s.charAt(i);
      if (c === '\\') { i++; continue; }
      if (quote) { if (c === quote) quote = ''; continue; }
      if (c === '"' || c === '\'') { quote = c; continue; }
      if (c === '(' || c === '[') depth++;
      else if (c === ')' || c === ']') { depth--; if (depth === 0) return c === ')' ? i : -1; }
    }
    return -1;
  }

  /** Whether [s] names any of uBlock Origin's procedural operators, where CSS would not read it. */
  function hasProceduralOp(s) {
    return /:(?:has-text|contains|-abp-contains|-abp-has|upward|nth-ancestor|xpath|matches-css(?:-before|-after)?|matches-attr|matches-path|matches-prop|matches-media|min-text-length|others|watch-attr|if|if-not|remove|style|remove-attr|remove-class)\(/.test(s);
  }

  /**
   * A procedural selector as steps: `{css}` (CSS to select, or a combinator and CSS to go on from what was found) and
   * `{op, arg}`, with the action that ends it, if any. Null for one this cannot read; that rule alone is left out.
   */
  function compileProcedural(selector) {
    var s = String(selector).trim();
    var steps = [];
    var action = null;
    var css = '';
    var i = 0;
    var depth = 0, quote = '';
    while (i < s.length) {
      var c = s.charAt(i);
      if (c === '\\') { css += s.substr(i, 2); i += 2; continue; }
      if (quote) { if (c === quote) quote = ''; css += c; i++; continue; }
      if (c === '"' || c === '\'') { quote = c; css += c; i++; continue; }
      if (c === '[') { depth++; css += c; i++; continue; }
      if (c === ']') { depth--; css += c; i++; continue; }
      if (c === ':' && depth === 0) {
        var m = /^:([a-z-]+)\(/.exec(s.slice(i));
        if (m && PROCEDURAL_OPS[m[1]] === 1) {
          var open = i + m[0].length - 1;
          var close = closingParen(s, open);
          if (close < 0) return null;
          var op = m[1];
          var arg = s.slice(open + 1, close);
          // Plain :has() and :not() are CSS this browser reads, unless what they hold is procedural.
          if ((op === 'has' || op === 'not') && !hasProceduralOp(arg)) { css += s.slice(i, close + 1); i = close + 1; continue; }
          if (action) return null; // an action ends the rule
          if (css.trim()) steps.push({ css: css });
          css = '';
          if (PROCEDURAL_ACTIONS[op] === 1) { action = { op: op, arg: arg }; i = close + 1; continue; }
          if (op === 'contains' || op === '-abp-contains') op = 'has-text';
          if (op === '-abp-has' || op === 'if') op = 'has';
          if (op === 'if-not') op = 'not';
          if (op === 'nth-ancestor') op = 'upward';
          var step = { op: op, arg: arg };
          if (op === 'has' || op === 'not') {
            step.sub = compileProcedural(arg);
            if (!step.sub || step.sub.action) return null;
          }
          steps.push(step);
          i = close + 1;
          continue;
        }
      }
      if (action && !/\s/.test(c)) return null; // nothing may follow an action
      css += c;
      i++;
    }
    if (css.trim()) steps.push({ css: css });
    if (!steps.length && !action) return null;
    if (action && action.op === 'style' && /url\(|image-set\(|@import|expression\(|[{}<\\]|\/\*/i.test(action.arg)) return null;
    return { steps: steps, action: action };
  }

  /** The elements [compiled] selects in [doc], or among those under [from] (for :has). */
  function selectProcedural(compiled, doc, from) {
    var set = null;
    var steps = compiled.steps;
    for (var k = 0; k < steps.length; k++) {
      var step = steps[k];
      if (step.css !== undefined) set = cssStep(step.css, set, doc, from);
      else if (set === null && step.op === 'xpath') set = opStep(step, [from || doc], doc);
      else set = opStep(step, set === null ? startSet(doc, from) : set, doc);
      if (!set || !set.length) return [];
    }
    return set || [];
  }

  function startSet(doc, from) {
    return toArray((from || doc).querySelectorAll('*'));
  }

  function toArray(list) {
    var out = [];
    for (var i = 0; i < list.length; i++) out.push(list[i]);
    return out;
  }

  function uniqueElements(list) {
    var out = [], seen = new Set();
    for (var i = 0; i < list.length; i++) if (list[i] && !seen.has(list[i])) { seen.add(list[i]); out.push(list[i]); }
    return out;
  }

  /** A CSS step: the first selects in the document (or under [from]); a later one goes on from [set]. */
  function cssStep(css, set, doc, from) {
    var lead = css.replace(/^\s+/, '');
    var combinator = /^[>+~]/.test(lead) ? lead.charAt(0) : (/^\s/.test(css) ? ' ' : '');
    var rest = combinator && combinator !== ' ' ? lead.slice(1).trim() : lead.trim();
    if (set === null) {
      if (from) {
        if (combinator === '>' || combinator === ' ' || combinator === '') return toArray(from.querySelectorAll(':scope ' + (combinator === '>' ? '> ' : '') + rest));
        return siblings(from, combinator, rest);
      }
      return toArray(doc.querySelectorAll(rest));
    }
    var out = [];
    for (var i = 0; i < set.length; i++) {
      var el = set[i];
      if (combinator === '') { if (el.matches(rest)) out.push(el); continue; }
      if (combinator === '>' || combinator === ' ') {
        var found = el.querySelectorAll(':scope ' + (combinator === '>' ? '> ' : '') + rest);
        for (var j = 0; j < found.length; j++) out.push(found[j]);
        continue;
      }
      out = out.concat(siblings(el, combinator, rest));
    }
    return uniqueElements(out);
  }

  function siblings(el, combinator, rest) {
    var out = [];
    for (var sib = el.nextElementSibling; sib; sib = sib.nextElementSibling) {
      if (sib.matches(rest)) out.push(sib);
      if (combinator === '+') break;
    }
    return out;
  }

  function textNeedle(arg) {
    var m = /^\/(.*)\/([imsu]*)$/.exec(arg);
    if (m) { try { return new RegExp(m[1], m[2]); } catch (_e) { return null; } }
    return { test: function (s) { return String(s).indexOf(arg) !== -1; } };
  }

  function valueNeedle(arg) {
    arg = arg.trim();
    var quoted = /^"([\s\S]*)"$/.exec(arg) || /^'([\s\S]*)'$/.exec(arg);
    if (quoted) arg = quoted[1];
    var m = /^\/(.*)\/([imsu]*)$/.exec(arg);
    if (m) { try { return new RegExp(m[1], m[2]); } catch (_e) { return null; } }
    return { test: function (s) { return String(s) === arg; } };
  }

  function opStep(step, set, doc) {
    var op = step.op, arg = step.arg, out = [], i, el;
    var win = doc.defaultView || root;
    switch (op) {
      case 'has-text': {
        var needle = textNeedle(arg);
        if (!needle) return [];
        for (i = 0; i < set.length; i++) if (needle.test(set[i].textContent || '')) out.push(set[i]);
        return out;
      }
      case 'min-text-length': {
        var n = parseInt(arg, 10);
        for (i = 0; i < set.length; i++) if ((set[i].textContent || '').length >= n) out.push(set[i]);
        return out;
      }
      case 'upward': {
        var count = /^\s*\d+\s*$/.test(arg) ? parseInt(arg, 10) : 0;
        if (count && (count < 1 || count > 256)) return [];
        for (i = 0; i < set.length; i++) {
          el = set[i];
          if (count) {
            for (var up = 0; up < count && el; up++) el = el.parentElement;
            if (el) out.push(el);
          } else {
            var parent = el.parentElement;
            var hit = parent && parent.closest ? parent.closest(arg) : null;
            if (hit) out.push(hit);
          }
        }
        return uniqueElements(out);
      }
      case 'xpath': {
        if (typeof doc.evaluate !== 'function') return [];
        var contexts = set;
        for (i = 0; i < contexts.length; i++) {
          var found;
          try { found = doc.evaluate(arg, contexts[i], null, 7, null); } catch (_e) { return []; } // ORDERED_NODE_SNAPSHOT_TYPE
          for (var j = 0; j < found.snapshotLength; j++) {
            var node = found.snapshotItem(j);
            if (node && node.nodeType === 1) out.push(node);
          }
        }
        return uniqueElements(out);
      }
      case 'matches-css': case 'matches-css-before': case 'matches-css-after': {
        var colon = arg.indexOf(':');
        if (colon < 0 || typeof win.getComputedStyle !== 'function') return [];
        var prop = arg.slice(0, colon).trim();
        var want = valueNeedle(arg.slice(colon + 1));
        if (!want) return [];
        var pseudo = op === 'matches-css-before' ? '::before' : op === 'matches-css-after' ? '::after' : null;
        for (i = 0; i < set.length; i++) {
          var style = win.getComputedStyle(set[i], pseudo);
          if (style && want.test(style.getPropertyValue(prop))) out.push(set[i]);
        }
        return out;
      }
      case 'matches-attr': {
        var eq = arg.indexOf('=');
        var nameNeedle = valueNeedle(eq < 0 ? arg : arg.slice(0, eq));
        var attrNeedle = eq < 0 ? null : valueNeedle(arg.slice(eq + 1));
        if (!nameNeedle || (eq >= 0 && !attrNeedle)) return [];
        for (i = 0; i < set.length; i++) {
          var attrs = set[i].attributes || [];
          for (var a = 0; a < attrs.length; a++) {
            if (nameNeedle.test(attrs[a].name) && (!attrNeedle || attrNeedle.test(attrs[a].value))) { out.push(set[i]); break; }
          }
        }
        return out;
      }
      case 'matches-prop': {
        var at = arg.indexOf('=');
        var chain = (at < 0 ? arg : arg.slice(0, at)).trim().split('.');
        var propNeedle = at < 0 ? null : valueNeedle(arg.slice(at + 1));
        for (i = 0; i < set.length; i++) {
          var v = set[i];
          for (var c = 0; c < chain.length && v != null; c++) v = v[chain[c]];
          if (v === undefined) continue;
          if (!propNeedle || propNeedle.test(String(v))) out.push(set[i]);
        }
        return out;
      }
      case 'matches-path': {
        var loc = win.location || root.location;
        var path = loc ? String(loc.pathname || '') + String(loc.search || '') : '';
        var pathNeedle = textNeedle(arg);
        return pathNeedle && pathNeedle.test(path) ? set : [];
      }
      case 'matches-media': {
        return typeof win.matchMedia === 'function' && win.matchMedia(arg).matches ? set : [];
      }
      case 'watch-attr':
        return set;
      case 'has': case 'not': {
        for (i = 0; i < set.length; i++) {
          var any = selectProcedural(step.sub, doc, set[i]).length > 0;
          if (any === (op === 'has')) out.push(set[i]);
        }
        return out;
      }
      case 'others': {
        var keep = new Set();
        for (i = 0; i < set.length; i++) for (el = set[i]; el; el = el.parentElement) keep.add(el);
        var all = doc.body ? doc.body.querySelectorAll('*') : [];
        for (i = 0; i < all.length; i++) {
          el = all[i];
          if (keep.has(el)) continue;
          var inside = false;
          for (var p = el.parentElement; p; p = p.parentElement) if (set.indexOf(p) !== -1) { inside = true; break; }
          if (!inside) out.push(el);
        }
        return out;
      }
    }
    return [];
  }

  /** Applies [compiled]'s action (hiding, when it names none) to [elements]. */
  function applyProcedural(compiled, elements) {
    var action = compiled.action;
    for (var i = 0; i < elements.length; i++) {
      var el = elements[i];
      if (!action) { el.style.setProperty('display', 'none', 'important'); continue; }
      if (action.op === 'remove') { if (el.parentNode) el.parentNode.removeChild(el); continue; }
      if (action.op === 'style') {
        var declarations = action.arg.split(';');
        for (var d = 0; d < declarations.length; d++) {
          var colon = declarations[d].indexOf(':');
          if (colon < 0) continue;
          var value = declarations[d].slice(colon + 1).trim();
          var important = /!\s*important$/i.test(value);
          el.style.setProperty(declarations[d].slice(0, colon).trim(), value.replace(/!\s*important$/i, '').trim(), important ? 'important' : '');
        }
        continue;
      }
      var names = textNeedle(action.arg.replace(/^\s+|\s+$/g, ''));
      var list = action.arg.split('|');
      if (action.op === 'remove-attr') {
        var attrs = toArray(el.attributes || []);
        for (var a = 0; a < attrs.length; a++) {
          var name = attrs[a].name;
          if (/^\//.test(action.arg) ? names && names.test(name) : list.indexOf(name) !== -1) el.removeAttribute(name);
        }
      } else if (action.op === 'remove-class' && el.classList) {
        for (var c = 0; c < list.length; c++) el.classList.remove(list[c].trim());
      }
    }
  }

  S['chaya-hide'] = function () {
    if (typeof document === 'undefined') return;
    var rules = [];
    var attributes = [];
    for (var i = 0; i < arguments.length; i++) {
      var compiled = compileProcedural(arguments[i]);
      if (!compiled) continue;
      rules.push(compiled);
      var watch = /:watch-attr\(([^)]*)\)/.exec(arguments[i]);
      if (watch) attributes = attributes.concat(watch[1].split(',').map(function (a) { return a.trim(); }).filter(Boolean));
    }
    if (!rules.length) return;
    var pending = false;
    var run = function () {
      pending = false;
      for (var r = 0; r < rules.length; r++) {
        try { applyProcedural(rules[r], selectProcedural(rules[r], document, null)); } catch (_e) { /* one rule failing leaves the rest */ }
      }
    };
    var later = function () {
      if (pending) return;
      pending = true;
      setTimeout(run, 100);
    };
    var start = function () {
      run();
      if (typeof MutationObserver !== 'function') return;
      var options = { childList: true, subtree: true, characterData: true };
      if (attributes.length) { options.attributes = true; options.attributeFilter = attributes; }
      new MutationObserver(later).observe(document.documentElement, options);
    };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
    else start();
  };

  // ---- Start ----------------------------------------------------------------------------------------------------

  // Node, for the tests: no window. (A page may define a global `module` of its own, so that cannot tell.)
  if (typeof window === 'undefined' && typeof module !== 'undefined' && module.exports) {
    module.exports = {
      scriptlets: S, prune: prune, requestMatcher: requestMatcher, valueOf: valueOf, emptiedVideoAd: emptiedVideoAd,
      jsonPath: jsonPath, compileProcedural: compileProcedural, selectProcedural: selectProcedural,
      applyProcedural: applyProcedural,
    };
    return;
  }
  if (root.__chayaScriptlets) return;
  try { Object.defineProperty(root, '__chayaScriptlets', { value: true }); } catch (_e) { return; }
  var bridge = bridgeOf();
  if (!bridge || typeof bridge.forPage !== 'function') return;
  var calls;
  try { calls = JSON.parse(bridge.forPage(String(root.location && root.location.href))); } catch (_e) { return; }
  if (!Array.isArray(calls)) return;
  for (var i = 0; i < calls.length; i++) {
    var call = calls[i];
    if (!Array.isArray(call)) continue;
    var run = S[call[0]];
    if (typeof run !== 'function') continue;
    try { run.apply(null, call.slice(1)); } catch (_e) { /* one rule failing leaves the rest */ }
  }
})(typeof window !== 'undefined' ? window : globalThis, typeof CHAYA_BRIDGE !== 'undefined' ? CHAYA_BRIDGE : null);

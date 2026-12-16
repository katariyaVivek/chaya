/*
 * Chaya's scriptlets on Windows: the phone's script (app/src/main/assets/adblock/chaya_scriptlets.js, put in below as
 * the app builds this), run at the start of every document of a tab, before the page's own scripts, with the way to
 * ask the app what the phone asks its JavaScript interface: which scriptlets this document runs (forPage), and which
 * link the person clicked (tap).
 *
 * It asks with a request to https://chaya.invalid/, a name no one can register, that the tab's webview answers itself
 * (ads.rs): nothing leaves the PC. The request carries the tab's key in its body, where the page cannot see it (a
 * request's address shows in the page's timings; its body does not), and is sent with XMLHttpRequest as it was before
 * the page's scripts ran, so a page that replaces it later never sees a request. Only Chaya's script knows the key, so
 * a page cannot report a click it made up. A page whose rules forbid such requests (its Content-Security-Policy's
 * connect-src) runs no scriptlets, and the guard does not count on its clicks (see guard.rs).
 */
(function () {
  'use strict';
  var CHAYA_BRIDGE = (function () {
    var KEY = '__CHAYA_ASK_KEY__';
    var Request = typeof XMLHttpRequest === 'function' ? XMLHttpRequest : null;
    var apply = typeof Reflect === 'object' ? Reflect.apply : null;
    if (!Request || !apply) return null;
    var proto = Request.prototype;
    var open = proto.open;
    var send = proto.send;
    var status = Object.getOwnPropertyDescriptor(proto, 'status');
    var text = Object.getOwnPropertyDescriptor(proto, 'responseText');
    if (!status || !text || typeof status.get !== 'function' || typeof text.get !== 'function') return null;

    /** The app's answer to `what`, or null when it could not be asked. */
    function ask(what, body) {
      try {
        var request = new Request();
        apply(open, request, ['POST', 'https://chaya.invalid/' + what, false]);
        apply(send, request, [KEY + '\n' + body]);
        return apply(status.get, request, []) === 200 ? apply(text.get, request, []) : null;
      } catch (_e) {
        return null;
      }
    }

    function isTop() {
      try { return window.top === window; } catch (_e) { return false; }
    }

    return {
      forPage: function (url) {
        var answer = ask('scriptlets', (isTop() ? '1' : '0') + '\n' + url);
        return answer === null ? '[]' : answer;
      },
      tap: function (target, frameUrl, top) {
        // Joined with +, not String(): by the time of a click the page may have replaced String.
        ask('tap', (top ? '1' : '0') + '\n' + frameUrl + '\n' + target);
      },
    };
  })();

  void CHAYA_BRIDGE;
  /*__CHAYA_SCRIPTLETS__*/
})();

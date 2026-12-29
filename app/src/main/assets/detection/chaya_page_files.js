// Chaya's page files: what Android's WebView does not say about a file a page saves. It names the file only by its
// address, so the name on the button (<a download="Clip.mp4">) is lost, and a file the page made itself (a blob:
// address) lives in the page alone, often for a moment only: many pages take the address back right after the click.
//
// This runs at the start of every document, before the page's scripts. When a link to such a file is clicked, by the
// person or by the page, it offers the file's name to the app and keeps hold of the file. The app takes it, a piece at
// a time, only when WebView says that a download really began (PageFiles.kt). Nothing is sent unless it asks.
(function () {
  'use strict';
  // A frame from another site has no say in the page's files (PageFiles.kt checks too); the page's own frames do
  function fromAnotherSite() {
    try { return !window.top.document; } catch (e) { return true; }
  }
  if (window.top && window !== window.top && fromAnotherSite()) return;
  var app = window.ChayaFiles;
  if (!app || typeof app.postMessage !== 'function') return;

  var HOLD_MILLIS = 10 * 60 * 1000; // How long a file waits for the app, and between two pieces
  var MOST_HELD = 4;
  var LONG_ADDRESS = 1000;

  var Reader = window.FileReader;
  var later = window.setTimeout.bind(window);
  var forget = window.clearTimeout.bind(window);
  var create = URL.createObjectURL;
  var revoke = URL.revokeObjectURL;
  var made = new Map(); // address -> Blob, for as long as the page keeps the address
  var held = new Map(); // id -> { blob, timer }, files offered
  var last = 0;

  URL.createObjectURL = function (object) {
    var address = create.apply(URL, arguments);
    if (object instanceof Blob) made.set(address, object);
    return address;
  };
  URL.revokeObjectURL = function (address) {
    made.delete(String(address));
    return revoke.apply(URL, arguments);
  };

  function drop(id) {
    var one = held.get(id);
    if (one) forget(one.timer);
    held.delete(id);
  }

  function hold(id, blob) {
    drop(id);
    held.set(id, { blob: blob, timer: later(function () { held.delete(id); }, HOLD_MILLIS) });
    while (held.size > MOST_HELD) drop(held.keys().next().value);
  }

  // A data: address can be megabytes long; PageFiles.keyOf shortens it the same way
  function keyOf(address) {
    return address.length > LONG_ADDRESS ? address.slice(0, LONG_ADDRESS) + '#' + address.length : address;
  }

  function offer(link) {
    try {
      var address = link.href;
      if (typeof address !== 'string' || !address) return;
      var name = link.getAttribute('download') || '';
      var blob = made.get(address);
      if (!blob && !name) return;
      var id = ++last;
      if (blob) hold(id, blob);
      app.postMessage(JSON.stringify({ t: 'offer', id: id, url: keyOf(address), name: name.slice(0, 300), size: blob ? blob.size : -1 }));
    } catch (e) { /* the page's own click goes on */ }
  }

  function linkOf(event) {
    var path = event.composedPath ? event.composedPath() : [event.target];
    for (var i = 0; i < path.length; i++) {
      if (path[i] instanceof HTMLAnchorElement) return path[i];
    }
    return null;
  }

  window.addEventListener('click', function (event) {
    var link = linkOf(event);
    if (link) offer(link);
  }, true);

  // A link that was never put in the page is clicked by its script, and window never hears of it
  var click = HTMLElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (!this.isConnected) offer(this);
    return click.apply(this, arguments);
  };
  var dispatch = EventTarget.prototype.dispatchEvent;
  HTMLAnchorElement.prototype.dispatchEvent = function (event) {
    if (!this.isConnected && event && event.type === 'click') offer(this);
    return dispatch.apply(this, arguments);
  };

  app.onmessage = function (message) {
    var ask;
    try { ask = JSON.parse(message.data); } catch (e) { return; }
    if (ask.done) return drop(ask.id);
    var one = held.get(ask.id);
    function gone() { app.postMessage(JSON.stringify({ t: 'gone', ask: ask.ask })); }
    if (!one) return gone();
    hold(ask.id, one.blob);
    var reader = new Reader();
    reader.onload = function () {
      var text = String(reader.result);
      app.postMessage(JSON.stringify({ t: 'piece', ask: ask.ask, data: text.slice(text.indexOf(',') + 1) }));
    };
    reader.onerror = gone;
    reader.readAsDataURL(one.blob.slice(ask.at, ask.at + ask.length));
  };
})();

// YouTube: the scriptlets uBlock Origin's own YouTube rules use (JSONPath edits of what the page sends and reads, the
// node-text rewrite with its options) and Chaya's own chaya-youtube, run as a page runs them.
// node --test app/src/test/js/*.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../../main/assets/adblock/chaya_scriptlets.js', import.meta.url), 'utf8');

/** A page at [href] with [rules]; its JSON is its own, so a rule that wraps JSON.stringify changes only this page's. */
function page(rules, extra = {}, href = 'https://www.youtube.com/watch?v=abc') {
  const context = vm.createContext({
    JSON: { parse: JSON.parse, stringify: JSON.stringify },
    Promise, Response, Headers, EventTarget, Event, URL, WeakMap, WeakSet, Proxy, Reflect, RegExp,
    setTimeout, clearTimeout, setInterval: () => 0, clearInterval,
    location: { href, hostname: new URL(href).hostname },
    ChayaScriptlets: { forPage: () => JSON.stringify(rules), tap: () => {} },
    ...extra,
  });
  context.window = context;
  vm.runInContext(source, context);
  return { run: (code) => vm.runInContext(code, context), context };
}

function loadExports() {
  const module = { exports: {} };
  vm.runInNewContext(source, { module, JSON, Promise, URL, WeakMap, WeakSet, Proxy, Reflect });
  return module.exports;
}

const { jsonPath } = loadExports();

/** [data] after [query]: a copy, changed; null when the query found nothing. */
function edited(query, data) {
  const path = jsonPath(query);
  assert.ok(path, `the query reads: ${query}`);
  const out = path.apply(structuredClone(data));
  return out && JSON.parse(JSON.stringify(out.value));
}

// What YouTube's web player sends to /youtubei/v1/player, cut down.
const playerRequest = (userAgent, clientName = 'WEB') => ({
  context: { client: { clientName, clientVersion: '2.2026', userAgent } },
  playbackContext: { contentPlaybackContext: { referer: 'https://www.youtube.com/watch?v=abc' } },
  attestationRequest: { omitBotguardData: true },
  videoId: 'abc',
});

// ---- JSONPath ---------------------------------------------------------------------------------------------------

test('JSONPath: uBlock Origin\'s YouTube query adds to the client only where every filter holds', () => {
  const query = '[?.attestationRequest][?.context.client.userAgent*="channel"].context.client[?.clientName=="WEB"]' +
    '+={"clientScreen":"CHANNEL"}';
  const out = edited(query, playerRequest('Mozilla/5.0 (Windows NT 10.0; Win64; x64; channel)'));
  assert.equal(out.context.client.clientScreen, 'CHANNEL');
  assert.equal(out.context.client.clientName, 'WEB', 'the rest is kept');
  assert.equal(edited(query, playerRequest('Mozilla/5.0 (Windows NT 10.0; Win64; x64)')), null, 'no "channel"');
  assert.equal(edited(query, playerRequest('Mozilla/5.0 (Linux; channel)', 'MWEB')), null, 'another client');
  const { attestationRequest, ...withoutAttestation } = playerRequest('Mozilla/5.0 (X; channel)');
  assert.ok(attestationRequest);
  assert.equal(edited(query, withoutAttestation), null, 'not a player request');
});

test('JSONPath: repl() rewrites text where a filter\'s regular expression matches, once', () => {
  const query = '[?.attestationRequest][?.context.client.userAgent=/channel|oaeb|eafg|yaf4/]' +
    '.playbackContext.contentPlaybackContext.referer=repl({"regex":"(?:#reloadxhr)?$","replacement":"#reloadxhr"})';
  const once = edited(query, playerRequest('Mozilla/5.0 (X; oaeb)'));
  assert.equal(once.playbackContext.contentPlaybackContext.referer, 'https://www.youtube.com/watch?v=abc#reloadxhr');
  const twice = edited(query, once);
  assert.equal(twice.playbackContext.contentPlaybackContext.referer, 'https://www.youtube.com/watch?v=abc#reloadxhr');
  assert.equal(edited(query, playerRequest('Mozilla/5.0 (X)')), null);
});

test('JSONPath: items holding an ad are taken out of lists at any depth', () => {
  const watch = { contents: { a: { itemSectionRenderer: { contents: [
    { videoRenderer: { id: 1 } }, { adSlotRenderer: { ad: 1 } }, { videoRenderer: { id: 2 } }, { adSlotRenderer: { ad: 2 } },
  ] } } } };
  const out = edited('..itemSectionRenderer.contents.*[?.adSlotRenderer]', watch);
  assert.deepEqual(out.contents.a.itemSectionRenderer.contents, [{ videoRenderer: { id: 1 } }, { videoRenderer: { id: 2 } }]);
});

test('JSONPath: paths, brackets, negative indexes, negated filters and comparisons', () => {
  assert.deepEqual(edited('a.b', { a: { b: 1, c: 2 } }), { a: { c: 2 } });
  assert.deepEqual(edited('a[-1]', { a: [1, 2, 3] }), { a: [1, 2] });
  assert.deepEqual(edited("a['x','y']", { a: { x: 1, y: 2, z: 3 } }), { a: { z: 3 } });
  assert.deepEqual(edited('$..ads', { ads: 1, k: { ads: 2, v: [{ ads: 3, w: 4 }] } }), { k: { v: [{ w: 4 }] } });
  assert.deepEqual(edited('items[?!.keep]', { items: [{ keep: 1 }, { drop: 1 }] }), { items: [{ keep: 1 }] });
  assert.deepEqual(edited('items[?.n>1]', { items: [{ n: 1 }, { n: 2 }, { n: 3 }] }), { items: [{ n: 1 }] });
  assert.deepEqual(edited('items[?.id^="ad-"]', { items: [{ id: 'ad-1' }, { id: 'v-1' }] }), { items: [{ id: 'v-1' }] });
  assert.deepEqual(edited('a.b=false', { a: { b: true } }), { a: { b: false } });
  assert.equal(edited('a.c=false', { a: { b: true } }), null, 'as in uBlock Origin, = changes only what is there');
  assert.deepEqual(edited('a.*', { a: { x: 1, y: 2 } }), { a: {} });
  assert.equal(edited('a.missing', { a: {} }), null, 'nothing found, nothing changed');
});

test('JSONPath: a query that cannot be read is refused', () => {
  for (const bad of ['', 'a.', 'a..', 'a[', "a['x", 'a=notjson', 'a+=', '[?.a']) assert.equal(jsonPath(bad), null, bad);
  assert.equal(jsonPath('a.b').assigns, false);
  assert.equal(jsonPath('a.b=1').assigns, true);
});

test('JSONPath: a deep query on data that refers to itself ends', () => {
  const loop = { a: { ads: 1 } };
  loop.a.self = loop;
  assert.equal(jsonPath('..ads').matches(loop), true);
});

// ---- The scriptlets YouTube's rules use -------------------------------------------------------------------------

test('trusted-edit-inbound-object: what the page sends through JSON.stringify is edited, its own object is not', () => {
  const p = page([['trusted-edit-inbound-object', 'JSON.stringify', '0',
    '[?.attestationRequest][?.context.client.userAgent*="channel"].context.client[?.clientName=="WEB"]+={"clientScreen":"CHANNEL"}']]);
  p.context.body = playerRequest('Mozilla/5.0 (Windows; channel)');
  const sent = JSON.parse(p.run('JSON.stringify(body)'));
  assert.equal(sent.context.client.clientScreen, 'CHANNEL');
  assert.equal(p.run('body.context.client.clientScreen'), undefined, 'the page\'s object is left as it was');
  assert.equal(p.run('JSON.stringify({ a: 1 })'), '{"a":1}', 'anything else is sent as it is');
  assert.equal(p.run('JSON.stringify("text")'), '"text"');
  assert.match(p.run('Function.prototype.toString.call(JSON.stringify)'), /\[native code\]/);
});

test('edit-inbound-object from a list that is not uBlock Origin\'s own may only take things out', () => {
  const p = page([['edit-inbound-object', 'JSON.stringify', '0', 'a.b=1'], ['edit-inbound-object', 'JSON.stringify', '-1', 'ad']]);
  assert.equal(p.run('JSON.stringify({ a: { b: 0 }, ad: 1 })'), '{"a":{"b":0}}');
});

test('edit-outbound-object: what a function returns is edited', () => {
  // As in uBlock Origin, the function must be there when the rule runs.
  const player = { config: () => ({ ads: [1], video: 'v' }) };
  const p = page([['edit-outbound-object', 'player.config', 'ads']], { player });
  assert.equal(p.run('JSON.stringify(player.config())'), '{"video":"v"}');
});

test('json-edit: what the page parses loses what the query finds; values are written only by trusted-json-edit', () => {
  const p = page([['json-edit', 'playerAds'], ['json-edit', 'x=1'], ['trusted-json-edit', 'flag=true']]);
  assert.equal(p.run('JSON.stringify(JSON.parse(\'{"playerAds":[1],"x":0,"flag":false}\'))'), '{"x":0,"flag":true}');
});

test('json-edit-fetch-response: the answers of the requests named are edited (YouTube\'s mobile watch page)', async () => {
  const answer = JSON.stringify({ contents: [{ itemSectionRenderer: { contents: [{ v: 1 }, { adSlotRenderer: {} }] } }] });
  const fetch = async () => new Response(answer, { headers: { 'content-type': 'application/json' } });
  const p = page([['json-edit-fetch-response', '..itemSectionRenderer.contents.*[?.adSlotRenderer]', 'propsToMatch', '/get_watch']],
    { fetch }, 'https://m.youtube.com/watch?v=abc');
  const watch = await p.run('fetch("https://m.youtube.com/youtubei/v1/get_watch?prettyPrint=false").then(r => r.json())');
  assert.deepEqual(JSON.parse(JSON.stringify(watch)), { contents: [{ itemSectionRenderer: { contents: [{ v: 1 }] } }] });
  assert.equal(await p.run('fetch("https://m.youtube.com/youtubei/v1/next").then(r => r.text())'), answer);
});

test('json-edit-xhr-response: XMLHttpRequest answers of the requests named are edited', () => {
  class XMLHttpRequest extends EventTarget {
    open(_method, url) { this.url = url; this.readyState = 1; }
    send() { this.readyState = 4; this.body = this.url.includes('player') ? '{"adSlots":[1],"v":2}' : '{"adSlots":[3]}'; }
    get responseText() { return this.body; }
    get response() { return this.body; }
  }
  XMLHttpRequest.prototype.responseType = '';
  const p = page([['json-edit-xhr-response', 'adSlots', 'propsToMatch', 'url:/\\/player/']], { XMLHttpRequest });
  const read = (url) => p.run(`(() => { const x = new XMLHttpRequest(); x.open('POST', '${url}'); x.send(); return x.responseText; })()`);
  assert.equal(read('https://www.youtube.com/youtubei/v1/player'), '{"v":2}');
  assert.equal(read('https://www.youtube.com/youtubei/v1/next'), '{"adSlots":[3]}');
});

test('json-edit-fetch-request: the JSON a page sends to the requests named is edited', async () => {
  const sent = [];
  const fetch = async (_url, init) => { sent.push(init.body); return new Response('{}'); };
  const p = page([['trusted-json-edit-fetch-request', 'context.client+={"clientScreen":"CHANNEL"}', 'propsToMatch', '/player']], { fetch });
  await p.run('fetch("https://www.youtube.com/youtubei/v1/player", { method: "POST", body: \'{"context":{"client":{}}}\' })');
  await p.run('fetch("https://www.youtube.com/youtubei/v1/next", { method: "POST", body: \'{"context":{"client":{}}}\' })');
  assert.deepEqual(sent, ['{"context":{"client":{"clientScreen":"CHANNEL"}}}', '{"context":{"client":{}}}']);
});

test('replace-node-text: includes and excludes choose which scripts are rewritten', () => {
  let observed = null;
  class MutationObserver { constructor(fn) { observed = fn; } observe() {} disconnect() {} }
  const p = page([['trusted-replace-node-text', 'script', '/^if \\(window\\.ytcsi/', 'patched();$&',
    'excludes', 'MutationObserver', 'includes', '/ytcsi/']], { MutationObserver, document: {} });
  const script = (text) => ({ nodeName: 'SCRIPT', textContent: text });
  const plain = script('if (window.ytcsi) start();');
  const excluded = script('if (window.ytcsi) new MutationObserver(f);');
  p.run('0');
  observed([{ addedNodes: [plain, excluded] }]);
  assert.equal(plain.textContent, 'patched();if (window.ytcsi) start();');
  assert.equal(excluded.textContent, 'if (window.ytcsi) new MutationObserver(f);');
});

// ---- chaya-youtube ----------------------------------------------------------------------------------------------

/** A YouTube page's document as chaya-youtube reads it: a player that may be showing an ad, and its video. */
function youtubeDocument({ ad }) {
  const styles = [];
  const listeners = {};
  const skip = { clicked: 0, click() { this.clicked++; } };
  const video = { duration: 15, currentTime: 2 };
  const player = {
    querySelector: (selector) => (selector === 'video' ? video : (selector.includes('skip') ? skip : null)),
  };
  const document = {
    readyState: 'loading',
    head: { appendChild: (el) => styles.push(el.textContent) },
    documentElement: {},
    createElement: () => ({ textContent: '' }),
    addEventListener: (type, fn) => {
      if (!listeners[type]) listeners[type] = [];
      listeners[type].push(fn);
    },
    querySelector: (selector) => (ad.showing && selector.includes('ad-showing') ? player : null),
  };
  return {
    document,
    styles,
    skip,
    video,
    fire: (type) => {
      for (const fn of listeners[type] || []) fn({});
    },
  };
}

test('chaya-youtube: an ad that still plays is run to its end and its Skip button pressed; the video is left alone', () => {
  const ad = { showing: false };
  const page_ = youtubeDocument({ ad });
  page([['chaya-youtube']], { document: page_.document });
  page_.fire('playing');
  assert.equal(page_.video.currentTime, 2, 'no ad: the video plays on');
  ad.showing = true;
  page_.fire('loadedmetadata');
  assert.equal(page_.video.currentTime, 15);
  assert.equal(page_.skip.clicked, 1);
});

test('chaya-youtube: the boxes ads leave in the feeds and beside the video are hidden', () => {
  const page_ = youtubeDocument({ ad: { showing: false } });
  page([['chaya-youtube']], { document: page_.document }, 'https://m.youtube.com/');
  assert.equal(page_.styles.length, 1);
  assert.match(page_.styles[0], /ytd-ad-slot-renderer/);
  assert.match(page_.styles[0], /ad-slot-renderer:only-child\) \{ display: none !important; \}/);
});

test('chaya-youtube does nothing on other sites', () => {
  const page_ = youtubeDocument({ ad: { showing: true } });
  page([['chaya-youtube']], { document: page_.document }, 'https://www.example.com/youtube.com');
  page_.fire('loadedmetadata');
  assert.deepEqual(page_.styles, []);
  assert.equal(page_.video.currentTime, 2);
});

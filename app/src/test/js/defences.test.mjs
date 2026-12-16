// Chaya's own defences in chaya_scriptlets.js (the tap guard, video ads) and the list scriptlets added with them, run
// as a page runs them: loaded into a fresh context that asks ChayaScriptlets for its rules.
// node --test app/src/test/js/*.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../../main/assets/adblock/chaya_scriptlets.js', import.meta.url), 'utf8');
const registry = readFileSync(new URL('../../main/java/com/chaya/app/adblock/engine/ScriptletRules.kt', import.meta.url), 'utf8');

/** A page at [href] with [rules], whose bridge records the taps the guard reports; [extra] adds globals. */
function page(rules, extra = {}, href = 'https://www.example.com/watch?v=1') {
  const taps = [];
  const listeners = {};
  const context = vm.createContext({
    JSON, Promise, Response, Headers, EventTarget, Event, setTimeout, clearTimeout, URL, WeakMap, WeakSet, Proxy, Reflect,
    location: { href, hostname: new URL(href).hostname },
    innerWidth: 400, innerHeight: 800,
    addEventListener: (type, fn) => {
      if (!listeners[type]) listeners[type] = [];
      listeners[type].push(fn);
    },
    ChayaScriptlets: {
      forPage: () => JSON.stringify(rules),
      tap: (target, frameUrl, top) => taps.push({ target, frameUrl, top }),
    },
    ...extra,
  });
  context.window = context;
  context.top = context;
  vm.runInContext(source, context);
  const fire = (type, node, trusted = true) => {
    const event = { isTrusted: trusted, target: node, composedPath: () => [node], prevented: false,
      preventDefault() { this.prevented = true; }, stopImmediatePropagation() {} };
    for (const fn of listeners[type] || []) fn(event);
    return event;
  };
  return { run: (code) => vm.runInContext(code, context), context, taps, fire };
}

/** An element as the guard reads one: a link when [href] is given, with a box and a look. */
function element({ name = 'a', href, text = '', box = { width: 100, height: 40 }, style = {}, children = [], parent = null } = {}) {
  const el = {
    nodeType: 1, localName: name, href, textContent: text, parentElement: parent, children,
    computed: { opacity: '1', visibility: 'visible', backgroundImage: 'none', backgroundColor: 'rgba(0, 0, 0, 0)',
      borderTopWidth: '0px', borderTopColor: 'rgb(0, 0, 0)', ...style },
    inline: {},
    style: { setProperty(name, value) { el.inline[name] = value; } },
    getBoundingClientRect: () => box,
    querySelector: (selector) => (selector.includes('img') ? children.find((c) => c.localName === 'img') || null : null),
    querySelectorAll: () => children,
  };
  children.forEach((c) => { c.parentElement = el; });
  return el;
}

const computedStyle = { getComputedStyle: (el) => el.computed };

test('every scriptlet the app hands out is in the script', () => {
  const S = loadExports().scriptlets;
  const names = [...registry.matchAll(/names\("([^"]+)"/g)].map((m) => m[1]);
  assert.ok(names.length > 40);
  assert.deepEqual(names.filter((n) => typeof S[n] !== 'function'), []);
});

function loadExports() {
  const module = { exports: {} };
  vm.runInNewContext(source, { module, JSON, Promise, URL, WeakMap, Proxy, Reflect });
  return module.exports;
}

// ---- The guard ------------------------------------------------------------------------------------------------

test('the guard reports the link the person tapped, and a tap on anything else as no link', () => {
  const p = page([['chaya-guard']], computedStyle);
  const link = element({ href: 'https://news.example.org/story', text: 'Story' });
  p.fire('pointerdown', link);
  p.fire('click', link);
  p.fire('click', element({ name: 'div' }));
  assert.deepEqual(p.taps, [
    { target: 'https://news.example.org/story', frameUrl: 'https://www.example.com/watch?v=1', top: true },
    { target: '', frameUrl: 'https://www.example.com/watch?v=1', top: true },
  ]);
});

test('a middle click on a link, which opens it in a new tab, is reported as a click on it', () => {
  const p = page([['chaya-guard']], computedStyle);
  p.fire('auxclick', element({ href: 'https://docs.example.org/page', text: 'Docs' }));
  assert.deepEqual(p.taps.map((t) => t.target), ['https://docs.example.org/page']);
});

test('the guard finds the link a tap on something inside it is in', () => {
  const p = page([['chaya-guard']], computedStyle);
  const inner = element({ name: 'span', text: 'Read' });
  element({ href: 'https://www.example.com/next', children: [inner] });
  p.fire('click', inner);
  assert.equal(p.taps[0].target, 'https://www.example.com/next');
});

test('the guard does not report clicks the page makes itself', () => {
  const p = page([['chaya-guard']], computedStyle);
  p.fire('click', element({ href: 'https://ads.example.net/go' }), false);
  assert.deepEqual(p.taps, []);
});

test('a link swapped to another site as the finger went down is reported as the person saw it', () => {
  const p = page([['chaya-guard']], computedStyle);
  const link = element({ href: 'https://www.example.com/video/2', text: 'Next video' });
  p.fire('pointerdown', link);
  link.href = 'https://pop.ads.example.net/click?id=9';
  p.fire('click', link);
  assert.equal(p.taps[0].target, 'https://www.example.com/video/2');
});

test('a link changed on the same site as the finger went down is reported as it is now', () => {
  const p = page([['chaya-guard']], computedStyle);
  const link = element({ href: 'https://www.example.com/a', text: 'A' });
  p.fire('pointerdown', link);
  link.href = 'https://www.example.com/a?ref=tap';
  p.fire('click', link);
  assert.equal(p.taps[0].target, 'https://www.example.com/a?ref=tap');
});

test('an invisible link laid over the player counts as no link, and lets the next tap through', () => {
  const p = page([['chaya-guard']], computedStyle);
  const overlay = element({ href: 'https://landing.ads.example.net/', box: { width: 400, height: 225 } });
  const event = p.fire('click', overlay);
  assert.equal(p.taps[0].target, '');
  assert.equal(overlay.inline['pointer-events'], 'none');
  assert.equal(event.prevented, false, 'the app decides; the page is not changed');
});

test('a see-through link over the page counts as no link, even with words in it', () => {
  const p = page([['chaya-guard']], computedStyle);
  const overlay = element({ href: 'https://ads.example.net/', text: 'x', box: { width: 400, height: 800 }, style: { opacity: '0.01' } });
  p.fire('click', overlay);
  assert.equal(p.taps[0].target, '');
});

test('a large link that shows something, or stays on the site, is a link', () => {
  const p = page([['chaya-guard']], computedStyle);
  const big = { width: 400, height: 400 };
  p.fire('click', element({ href: 'https://other.example.org/a', text: 'Read the story', box: big }));
  p.fire('click', element({ href: 'https://other.example.org/b', box: big, style: { backgroundImage: 'url(x.jpg)' } }));
  p.fire('click', element({ href: 'https://other.example.org/c', box: big, children: [element({ name: 'img' })] }));
  p.fire('click', element({ href: 'https://www.example.com/d', box: big }));
  p.fire('click', element({ href: 'https://other.example.org/e', box: { width: 100, height: 40 } }));
  assert.deepEqual(p.taps.map((t) => t.target), ['https://other.example.org/a', 'https://other.example.org/b',
    'https://other.example.org/c', 'https://www.example.com/d', 'https://other.example.org/e']);
});

test('a form sent by the person is reported as its address, even with a field named "action"', () => {
  const p = page([['chaya-guard']], computedStyle);
  const form = (action) => ({ action: { name: 'action' }, getAttribute: (n) => (n === 'action' ? action : null) });
  p.fire('submit', form('https://search.example.org/q'));
  p.fire('submit', form('/search'));
  p.fire('submit', form(null));
  assert.deepEqual(p.taps.map((t) => t.target), ['https://search.example.org/q', 'https://www.example.com/search',
    'https://www.example.com/watch?v=1']);
});

// ---- Video ads ------------------------------------------------------------------------------------------------

const vast = '<?xml version="1.0"?><VAST version="4.1"><Ad id="1"><InLine><Creatives/></InLine></Ad></VAST>';

test('a video ad server\'s answer is emptied of its ads, and anything else is left alone', () => {
  const { emptiedVideoAd } = loadExports();
  assert.equal(emptiedVideoAd(vast), '<?xml version="1.0" encoding="UTF-8"?><VAST version="4.1"></VAST>');
  assert.equal(emptiedVideoAd('<!-- served --><VAST version="2.0"><Ad></Ad></VAST>'),
    '<?xml version="1.0" encoding="UTF-8"?><VAST version="2.0"></VAST>');
  assert.match(emptiedVideoAd('<vmap:VMAP xmlns:vmap="x"><vmap:AdBreak/></vmap:VMAP>'), /<vmap:VMAP [^>]*><\/vmap:VMAP>$/);
  assert.equal(emptiedVideoAd('<VAST version="3.0"></VAST>'), null, 'already empty');
  assert.equal(emptiedVideoAd('<rss><item>VAST</item></rss>'), null);
  assert.equal(emptiedVideoAd('{"ads":[]}'), null);
});

test('video ads: an ad fetched with fetch() arrives empty; other answers are untouched', async () => {
  const bodies = {
    'https://ads.example.net/vast?id=1': [vast, 'application/xml'],
    'https://www.example.com/api/list': ['{"ok":true}', 'application/json'],
  };
  const fetch = async (url) => new Response(bodies[url][0], { headers: { 'content-type': bodies[url][1] } });
  const p = page([['chaya-video-ads']], { fetch });
  assert.equal(await p.run('fetch("https://ads.example.net/vast?id=1").then(r => r.text())'),
    '<?xml version="1.0" encoding="UTF-8"?><VAST version="4.1"></VAST>');
  assert.equal(await p.run('fetch("https://www.example.com/api/list").then(r => r.text())'), '{"ok":true}');
  assert.match(p.run('Function.prototype.toString.call(fetch)'), /\[native code\]/, 'still looks like the browser\'s');
});

/** An XMLHttpRequest stand-in that answers [bodies] by address, with the getters a browser's has on its prototype. */
function fakeXhr(bodies) {
  return class XMLHttpRequest extends EventTarget {
    constructor() { super(); this.readyState = 0; this.responseType = ''; }
    open(_method, url) { this.url = url; this.readyState = 1; }
    send() { this.readyState = 4; this.body = bodies[this.url] ?? ''; }
    get responseText() { return this.body; }
    get response() { return this.body; }
  };
}

test('video ads: an ad read with XMLHttpRequest arrives empty; other answers are untouched', () => {
  const XMLHttpRequest = fakeXhr({ 'https://ads.example.net/vast': vast, 'https://www.example.com/a.json': '[1]' });
  const p = page([['chaya-video-ads']], { XMLHttpRequest });
  const read = (url) => p.run(`(() => { const x = new XMLHttpRequest(); x.open('GET', '${url}'); x.send();
    return [x.responseText, x.response]; })()`);
  const empty = '<?xml version="1.0" encoding="UTF-8"?><VAST version="4.1"></VAST>';
  assert.deepEqual([...read('https://ads.example.net/vast')], [empty, empty]);
  assert.deepEqual([...read('https://www.example.com/a.json')], ['[1]', '[1]']);
});

test('video ads: JW Player is set up without its ads, however the page loads it', () => {
  const p = page([['chaya-video-ads']]);
  p.run(`var seen = null;
    function jw() { return { setup: function (c) { seen = c; return this; } }; }
    jw.defaults = { advertising: { client: 'vast' }, width: 1 };
    window.jwplayer = jw;
    jwplayer('player').setup({ file: 'a.mp4', advertising: { schedule: [] }, playlist: [{ file: 'b.mp4', adschedule: [1] }] });`);
  assert.deepEqual(JSON.parse(p.run('JSON.stringify(seen)')), { file: 'a.mp4', playlist: [{ file: 'b.mp4' }] });
  assert.equal(p.run('jwplayer.defaults.advertising'), undefined);
});

test('video ads: Fluid Player, Playerjs and Plyr start without their ads', () => {
  const p = page([['chaya-video-ads']]);
  p.run(`var fluidSeen, pjSeen, plyrSeen;
    window.fluidPlayer = function (id, o) { fluidSeen = o; };
    window.Playerjs = function (o) { pjSeen = o; };
    window.Plyr = function (el, o) { plyrSeen = o; };
    fluidPlayer('v', { vastOptions: { adList: [{ roll: 'preRoll' }], vastAdvanced: {} }, layout: 1 });
    new Playerjs({ file: 'a.mp4', preroll: 'x', midroll: [1], vast: 1 });
    new Plyr('#p', { ads: { enabled: true, tagUrl: 'x' } });`);
  assert.deepEqual(JSON.parse(p.run('JSON.stringify(fluidSeen)')), { vastOptions: { adList: [] }, layout: 1 });
  assert.deepEqual(JSON.parse(p.run('JSON.stringify(pjSeen)')), { file: 'a.mp4' });
  assert.equal(p.run('plyrSeen.ads.enabled'), false);
});

// ---- List scriptlets ------------------------------------------------------------------------------------------

test('trusted-replace-fetch-response changes the answers of the requests it names', async () => {
  const fetch = async (url) => new Response(url.includes('player') ? '{"adPlacements":[1],"x":2}' : '{"adPlacements":[3]}');
  const p = page([['trusted-replace-fetch-response', '/"adPlacements"/', '"no_ads"', '/player']], { fetch });
  assert.equal(await p.run('fetch("https://www.example.com/v1/player").then(r => r.text())'), '{"no_ads":[1],"x":2}');
  assert.equal(await p.run('fetch("https://www.example.com/v1/next").then(r => r.text())'), '{"adPlacements":[3]}');
});

test('trusted-replace-xhr-response changes the answers of the requests it names', () => {
  const XMLHttpRequest = fakeXhr({ 'https://www.example.com/v1/player': 'a "adSlots" b', 'https://www.example.com/x': '"adSlots"' });
  const p = page([['trusted-replace-xhr-response', '"adSlots"', '"none"', 'url:/player/']], { XMLHttpRequest });
  const read = (url) => p.run(`(() => { const x = new XMLHttpRequest(); x.open('GET', '${url}'); x.send(); return x.responseText; })()`);
  assert.equal(read('https://www.example.com/v1/player'), 'a "none" b');
  assert.equal(read('https://www.example.com/x'), '"adSlots"');
});

test('m3u-prune takes the ad pieces out of a stream\'s playlist', async () => {
  const playlist = ['#EXTM3U', '#EXTINF:5.0,', 'https://cdn.example.com/v/1.ts', '#EXTINF:10.0,',
    'https://ads.example.net/ad/1.ts', '#EXTINF:5.0,', 'https://cdn.example.com/v/2.ts'].join('\n');
  const fetch = async () => new Response(playlist);
  const p = page([['m3u-prune', '/ads\\.example\\.net/', '.m3u8']], { fetch });
  const out = await p.run('fetch("https://cdn.example.com/v/index.m3u8").then(r => r.text())');
  assert.equal(out, ['#EXTM3U', '#EXTINF:5.0,', 'https://cdn.example.com/v/1.ts', '#EXTINF:5.0,',
    'https://cdn.example.com/v/2.ts'].join('\n'));
  const other = await p.run('fetch("https://cdn.example.com/v/index.mpd").then(r => r.text())');
  assert.equal(other, playlist);
});

test('abort-on-stack-trace stops only the scripts that reach the property through the named code', () => {
  const p = page([['abort-on-stack-trace', 'adConfig', 'loadPopunder']]);
  p.run('window.adConfig = { zone: 1 }; function loadPopunder() { return adConfig.zone; } function render() { return adConfig.zone; }');
  assert.throws(() => p.run('loadPopunder()'), /Blocked by Chaya/);
  assert.equal(p.run('render()'), 1);
});

test("abort-on-stack-trace reads the calls as uBlock writes them: a needle for inline code spares a script file's", () => {
  // The Times of India's rule: decodeURI is stopped only when no script file is among the calls that reach it.
  const p = page([['abort-on-stack-trace', 'decodeURI', '/(?=^(?!.*\\.js))/']]);
  const from = (filename, code) => vm.runInContext(code, p.context, { filename });
  from('https://cdn.example.com/player.js', 'function play(u) { return decodeURI(u); }');
  assert.equal(from('https://www.example.com/watch?v=1', 'play("a%20b")'), 'a b', "the player's own script goes on");
  assert.throws(() => from('https://www.example.com/watch?v=1', 'decodeURI("a%20b")'), /Blocked by Chaya/);
});

test('nowebrtc: a page cannot open a WebRTC connection', async () => {
  let made = 0;
  const p = page([['nowebrtc']], { RTCPeerConnection: class { constructor() { made++; } } });
  p.run('var pc = new RTCPeerConnection({}); pc.createDataChannel("x"); pc.close();');
  await assert.rejects(p.run('pc.createOffer()'));
  assert.equal(made, 0);
});

test('set-cookie writes the safe values the lists use, and nothing else', () => {
  const written = [];
  const document = { set cookie(v) { written.push(v); }, get cookie() { return ''; } };
  page([['set-cookie', 'consent', 'true'], ['set-cookie', 'tracker', 'abc123'], ['set-cookie', 'n', '1']], { document });
  assert.deepEqual(written, ['consent=true; path=/', 'n=1; path=/']);
});

test('trusted-set-cookie writes any value, and $now$ as the time', () => {
  const written = [];
  const document = { set cookie(v) { written.push(v); }, get cookie() { return ''; } };
  page([['trusted-set-cookie', 'pop', 'shown-{"a":1}', '3600'], ['trusted-set-cookie', 'at', '$now$']], { document });
  assert.equal(written[0], 'pop=' + encodeURIComponent('shown-{"a":1}') + '; path=/; max-age=3600');
  assert.match(written[1], /^at=\d{13}; path=\/$/);
});

test('remove-cookie removes the cookies it names', () => {
  const jar = 'popunder=1; session=abc; _pop_seen=2';
  const removed = [];
  const document = {
    get cookie() { return jar; },
    set cookie(v) { removed.push(v.split('=')[0]); },
  };
  page([['remove-cookie', '/pop/']], { document });
  assert.deepEqual([...new Set(removed)], ['popunder', '_pop_seen']);
});

function storage() {
  const map = new Map();
  return {
    map,
    get length() { return map.size; },
    key: (i) => [...map.keys()][i] ?? null,
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
  };
}

test('set-local-storage-item writes safe values and removes what $remove$ names', () => {
  const localStorage = storage();
  localStorage.setItem('ad_shown_1', 'x');
  localStorage.setItem('ad_shown_2', 'x');
  localStorage.setItem('keep', 'x');
  page([['set-local-storage-item', 'popClosed', 'true'], ['set-local-storage-item', 'bad', 'javascript:1'],
    ['set-local-storage-item', '/^ad_shown_/', '$remove$']], { localStorage });
  assert.deepEqual(Object.fromEntries(localStorage.map), { keep: 'x', popClosed: 'true' });
});

test('trusted-set-session-storage-item writes any value', () => {
  const sessionStorage = storage();
  page([['trusted-set-session-storage-item', 'cfg', '{"ads":false}']], { sessionStorage });
  assert.equal(sessionStorage.getItem('cfg'), '{"ads":false}');
});

test('trusted-set-constant sets data from json:, and quoted text', () => {
  const p = page([['trusted-set-constant', 'cfg.ads', 'json:{"enabled":false}'], ['trusted-set-constant', 'cfg.mode', "'off'"]]);
  p.run('var cfg = { ads: { enabled: true }, mode: "on" };');
  assert.equal(p.run('cfg.ads.enabled'), false);
  assert.equal(p.run('cfg.mode'), 'off');
});

test('trusted-prevent-fetch answers with the rule\'s text without reaching the network', async () => {
  let reached = 0;
  const fetch = async () => { reached++; return new Response('real'); };
  const p = page([['trusted-prevent-fetch', 'url:/ads\\.js/', '{"ok":1}']], { fetch });
  assert.equal(await p.run('fetch("https://www.example.com/ads.js").then(r => r.text())'), '{"ok":1}');
  assert.equal(await p.run('fetch("https://www.example.com/app.js").then(r => r.text())'), 'real');
  assert.equal(reached, 1);
});

test('trusted-prevent-xhr answers with the rule\'s text without reaching the network', async () => {
  let sent = 0;
  const Base = fakeXhr({});
  const XMLHttpRequest = class extends Base { send() { sent++; super.send(); } };
  const p = page([['trusted-prevent-xhr', 'adserver', 'length:3']], { XMLHttpRequest });
  const loaded = await p.run(`new Promise((done) => { const x = new XMLHttpRequest(); x.open('GET', 'https://adserver.example.net/a');
    x.addEventListener('load', () => done([x.status, x.responseText])); x.send(); })`);
  assert.deepEqual([...loaded], [200, '   ']);
  assert.equal(sent, 0);
});

test('no-requestAnimationFrame-if: the frame callbacks it names do nothing', () => {
  const ran = [];
  const requestAnimationFrame = (fn) => { fn(); return 1; };
  const p = page([['no-requestAnimationFrame-if', 'popunder']], { requestAnimationFrame });
  p.context.ran = ran;
  p.run('requestAnimationFrame(function popunder() { ran.push("ad"); }); requestAnimationFrame(function draw() { ran.push("draw"); });');
  assert.deepEqual(ran, ['draw']);
});

test('popads-dummy, nobab and nofab: the pop-under and the ad-blocker detectors find what they need', async () => {
  const p = page([['popads-dummy'], ['nobab'], ['nofab']]);
  p.run('window.PopAds = null;');
  assert.equal(p.run('typeof PopAds'), 'object');
  const found = await p.run('new Promise((done) => { fuckAdBlock.onDetected(() => done("found")); blockAdBlock.onNotDetected(() => done("none")); })');
  assert.equal(found, 'none');
});

test('href-sanitizer sends links straight to where they lead', () => {
  const link = {
    href: 'https://out.example.net/r?url=https%3A%2F%2Fshop.example.org%2Fitem&ad=1',
    attrs: {},
    getAttribute(n) { return n === 'href' ? this.href : this.attrs[n]; },
    setAttribute(n, v) { if (n === 'href') this.href = v; else this.attrs[n] = v; },
  };
  const document = { readyState: 'complete', documentElement: null, querySelectorAll: () => [link] };
  page([['href-sanitizer', 'a[href*="/r?url="]', '?url']], { document });
  assert.equal(link.href, 'https://shop.example.org/item');
});

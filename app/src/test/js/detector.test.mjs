// Regression tests for Android's injected media detectors:
//   - app/src/main/assets/detection/chaya_media_detector.js
//   - app/src/main/assets/detection/chaya_frame_agent.js
// node --test app/src/test/js/detector.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import vm from 'node:vm';

const detectorSrc = readFileSync(
  new URL('../../main/assets/detection/chaya_media_detector.js', import.meta.url),
  'utf8',
);
const frameAgentSrc = readFileSync(
  new URL('../../main/assets/detection/chaya_frame_agent.js', import.meta.url),
  'utf8',
);

function createFakeDom({ href = 'https://stream.example/watch/1', title = 'Watch Page' } = {}) {
  const stats = {
    qsaStarCalls: 0,
    getBcrCalls: 0,
    jsonParseCalls: 0,
  };

  class FakeNode {
    constructor(nodeType) {
      this.nodeType = nodeType;
      this.parentNode = null;
      this.childNodes = [];
      this.isConnected = false;
    }
    get parentElement() {
      return this.parentNode && this.parentNode.nodeType === 1 ? this.parentNode : null;
    }
  }

  class FakeText extends FakeNode {
    constructor(text) {
      super(3);
      this.nodeValue = String(text);
    }
    get textContent() { return this.nodeValue; }
  }

  class FakeElement extends FakeNode {
    constructor(tag, attrs = {}) {
      super(1);
      this.tagName = tag.toUpperCase();
      this.localName = tag.toLowerCase();
      this.attrs = { ...attrs };
      this.children = [];
      this.shadowRoot = null;
      this._listeners = new Map();
      this._rect = { width: 320, height: 180, top: 20 };
      this._style = { display: 'block', visibility: 'visible', opacity: '1', fontSize: '14px' };
      this.paused = true;
      this.ended = false;
      this.muted = false;
      this.autoplay = false;
      this.loop = false;
      this.controls = true;
      this.duration = 120;
      this.videoWidth = 1280;
      this.videoHeight = 720;
    }
    get id() { return this.attrs.id || ''; }
    get className() { return this.attrs.class || ''; }
    get childElementCount() { return this.children.length; }
    get src() { return this.attrs.src || ''; }
    set src(v) { this.attrs.src = v; }
    get currentSrc() { return this.attrs.src || ''; }
    getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; }
    setAttribute(k, v) { this.attrs[k] = String(v); }
    hasAttribute(k) { return k in this.attrs; }
    get textContent() {
      return this.childNodes.map((c) => c.textContent || '').join('');
    }
    set textContent(v) {
      const t = new FakeText(v);
      t.parentNode = this;
      t.isConnected = this.isConnected;
      this.childNodes = [t];
      this.children = [];
    }
    appendChild(child) {
      child.parentNode = this;
      this.childNodes.push(child);
      if (child.nodeType === 1) this.children.push(child);
      if (this.isConnected) setConnected(child, true);
      return child;
    }
    removeChild(child) {
      const ci = this.childNodes.indexOf(child);
      if (ci >= 0) this.childNodes.splice(ci, 1);
      const ei = this.children.indexOf(child);
      if (ei >= 0) this.children.splice(ei, 1);
      child.parentNode = null;
      setConnected(child, false);
      return child;
    }
    addEventListener(type, fn) {
      if (!this._listeners.has(type)) this._listeners.set(type, []);
      this._listeners.get(type).push(fn);
    }
    dispatchEvent(type) {
      for (const fn of this._listeners.get(type) || []) fn({ type, target: this });
    }
    getBoundingClientRect() {
      stats.getBcrCalls++;
      return this._rect;
    }
    getClientRects() {
      return this._rect.width > 0 && this._rect.height > 0 ? [this._rect] : [];
    }
    closest(sel) {
      const tags = sel.split(',').map((s) => s.trim().toUpperCase());
      for (let el = this; el; el = el.parentElement) {
        if (tags.includes(el.tagName)) return el;
      }
      return null;
    }
    querySelectorAll(sel) { return qsa(this, sel); }
    querySelector(sel) { return qsa(this, sel)[0] || null; }
    attachShadow(init) {
      const sr = new FakeElement('#shadow-root');
      sr.nodeType = 11;
      sr.mode = init && init.mode ? init.mode : 'open';
      sr.host = this;
      sr.isConnected = this.isConnected;
      if (sr.mode === 'open') this.shadowRoot = sr;
      return sr;
    }
  }

  function setConnected(node, val) {
    node.isConnected = val;
    if (node.shadowRoot) setConnected(node.shadowRoot, val);
    if (node.childNodes) for (const c of node.childNodes) setConnected(c, val);
  }

  function matchesSelector(el, sel) {
    const parts = sel.split(',').map((s) => s.trim());
    for (const p of parts) {
      if (p === '*') return true;
      if (p === 'video' && el.tagName === 'VIDEO') return true;
      if (p === 'audio' && el.tagName === 'AUDIO') return true;
      if (p === 'iframe' && el.tagName === 'IFRAME') return true;
      if (p === 'h1' && el.tagName === 'H1') return true;
      if (p === 'title' && el.tagName === 'TITLE') return true;
      if (p === 'meta' && el.tagName === 'META') return true;
      if (p === 'source' && el.tagName === 'SOURCE') return true;
      if (p === 'source[src]' && el.tagName === 'SOURCE' && el.hasAttribute('src')) return true;
      if (p === 'script[type="application/ld+json"]' &&
          el.tagName === 'SCRIPT' && el.getAttribute('type') === 'application/ld+json') return true;
      const metaMatch = p.match(/^meta\[(property|name)="([^"]+)"\]$/);
      if (metaMatch && el.tagName === 'META' && el.getAttribute(metaMatch[1]) === metaMatch[2]) return true;
    }
    return false;
  }

  function qsa(root, sel) {
    if (sel.trim() === '*') stats.qsaStarCalls++;
    const out = [];
    const stack = [...(root.children || [])];
    while (stack.length) {
      const el = stack.pop();
      if (matchesSelector(el, sel)) out.push(el);
      for (let i = el.children.length - 1; i >= 0; i--) stack.push(el.children[i]);
    }
    return out;
  }

  function makeDocument(docTitle) {
    const html = new FakeElement('html');
    html.isConnected = true;
    const head = new FakeElement('head');
    const titleEl = new FakeElement('title');
    titleEl.textContent = docTitle;
    head.appendChild(titleEl);
    const body = new FakeElement('body');
    html.appendChild(head);
    html.appendChild(body);
    return {
      nodeType: 9,
      readyState: 'complete',
      title: docTitle,
      documentElement: html,
      head,
      body,
      children: [html],
      querySelectorAll: (sel) => qsa(html, sel),
      querySelector: (sel) => qsa(html, sel)[0] || null,
      addEventListener: () => {},
      createTreeWalker(root) {
        const texts = [];
        const walk = (n) => {
          if (n.nodeType === 3) texts.push(n);
          if (n.childNodes) for (const c of n.childNodes) walk(c);
        };
        walk(root);
        let idx = 0;
        return { nextNode: () => (idx < texts.length ? texts[idx++] : null) };
      },
    };
  }

  const document = makeDocument(title);
  const observers = [];
  class FakeMutationObserver {
    constructor(cb) { this.cb = cb; this.target = null; }
    observe(target, opts) { this.target = target; this.opts = opts; observers.push(this); }
    disconnect() {}
  }

  function emitMutation(rootTarget, record) {
    for (const obs of observers) {
      if (obs.target === rootTarget) obs.cb([record]);
    }
  }

  const timers = [];
  let nextTimerId = 1;
  let nowMs = 1000;
  function fakeSetTimeout(fn, delay = 0) {
    const id = nextTimerId++;
    timers.push({ id, fn, runAt: nowMs + delay, cancelled: false });
    return id;
  }
  function fakeClearTimeout(id) {
    const t = timers.find((x) => x.id === id);
    if (t) t.cancelled = true;
  }
  function advanceTime(ms) {
    const target = nowMs + ms;
    while (true) {
      let next = null;
      for (const t of timers) {
        if (!t.cancelled && t.runAt <= target && (!next || t.runAt < next.runAt)) next = t;
      }
      if (!next) break;
      next.cancelled = true;
      nowMs = next.runAt;
      next.fn();
    }
    nowMs = target;
  }

  const realJsonParse = JSON.parse;
  const wrappedJSON = {
    stringify: JSON.stringify,
    parse: (...args) => { stats.jsonParseCalls++; return realJsonParse(...args); },
  };

  const mediaReports = [];
  const mediaCandidates = [];
  const pageMetas = [];
  const locationObj = { href, origin: new URL(href).origin };

  function evalDetector(ctx, capability = 'cap-1') {
    const wrapped = `(${detectorSrc.trimEnd().replace(/;$/, '')})(${JSON.stringify(capability)});`;
    vm.runInContext(wrapped, ctx);
  }

  function loadDetector({ capability = 'cap-1', fetchImpl = null, beforeRun = null } = {}) {
    const contextObj = {
      document,
      Element: FakeElement,
      MutationObserver: FakeMutationObserver,
      NodeFilter: { SHOW_TEXT: 4 },
      URL,
      JSON: wrappedJSON,
      Date: { now: () => nowMs },
      setTimeout: fakeSetTimeout,
      clearTimeout: fakeClearTimeout,
      location: locationObj,
      frames: [],
      innerHeight: 800,
      getComputedStyle: (el) => el._style || { display: 'block', visibility: 'visible', opacity: '1', fontSize: '14px' },
      addEventListener: () => {},
      ChayaBridge: {
        onMediaDetectedWithType: (cap, url, tag, type) => mediaReports.push({ cap, url, tag, type }),
        onPageMeta: (cap, json) => pageMetas.push({ ...JSON.parse(json), _cap: cap }),
        onFrameMedia: () => {},
        onMediaCandidate: (cap, url, source) => mediaCandidates.push({ cap, url, source }),
      },
    };
    if (fetchImpl) contextObj.fetch = fetchImpl;
    const ctx = vm.createContext(contextObj);
    ctx.window = ctx;
    ctx.top = ctx;
    if (beforeRun) beforeRun(ctx);
    evalDetector(ctx, capability);
    return ctx;
  }

  return {
    stats,
    document,
    FakeElement,
    makeDocument,
    observers,
    emitMutation,
    advanceTime,
    mediaReports,
    mediaCandidates,
    pageMetas,
    locationObj,
    evalDetector,
    loadDetector,
  };
}

test('Android detector incrementally scans video, audio, source, open shadow DOM, and same-origin iframes without querySelectorAll("*") on mutations', () => {
  const dom = createFakeDom();
  const { FakeElement, document } = dom;

  // Pre-existing open shadow root before script startup
  const preHost = new FakeElement('div', { id: 'pre-host' });
  const preShadow = preHost.attachShadow({ mode: 'open' });
  preShadow.appendChild(new FakeElement('video', { src: 'https://cdn.example/pre-shadow.mp4' }));
  document.body.appendChild(preHost);

  dom.loadDetector();
  dom.advanceTime(1000);
  assert.ok(dom.mediaReports.some((r) => r.url === 'https://cdn.example/pre-shadow.mp4'));

  // Reset qsa('*') counter after initial walk
  dom.stats.qsaStarCalls = 0;

  // 1. Dynamically added <video>
  const video = new FakeElement('video', { src: 'https://cdn.example/dynamic.mp4' });
  document.body.appendChild(video);
  dom.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [video], removedNodes: [] });

  // 2. Dynamically added <audio> with <source>
  const audio = new FakeElement('audio');
  const srcEl = new FakeElement('source', { src: 'https://cdn.example/track.mp3', type: 'audio/mpeg' });
  audio.appendChild(srcEl);
  document.body.appendChild(audio);
  dom.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [audio], removedNodes: [] });
  dom.advanceTime(300);

  // 3. src attribute mutation on existing <video>
  video.src = 'https://cdn.example/updated.mp4';
  dom.emitMutation(document.documentElement, { type: 'attributes', target: video, attributeName: 'src' });

  // 4. Newly attached open Shadow DOM via patched Element.prototype.attachShadow
  const dynHost = new FakeElement('div', { id: 'dyn-host' });
  document.body.appendChild(dynHost);
  const dynShadow = dynHost.attachShadow({ mode: 'open' });
  const shadowVideo = new FakeElement('video', { src: 'https://cdn.example/dyn-shadow.mp4' });
  dynShadow.appendChild(shadowVideo);
  dom.emitMutation(dynShadow, { type: 'childList', target: dynShadow, addedNodes: [shadowVideo], removedNodes: [] });

  dom.advanceTime(300);

  // Must NEVER call querySelectorAll('*') during MutationObserver callbacks
  assert.equal(dom.stats.qsaStarCalls, 0, 'MutationObserver callbacks must not call querySelectorAll("*")');

  const urls = dom.mediaReports.map((r) => r.url);
  assert.ok(urls.includes('https://cdn.example/dynamic.mp4'));
  assert.ok(urls.includes('https://cdn.example/track.mp3'));
  assert.ok(urls.includes('https://cdn.example/updated.mp4'));
  assert.ok(urls.includes('https://cdn.example/dyn-shadow.mp4'));

  // 5. Newly added same-origin iframe whose media loads on 'load'
  const iframe = new FakeElement('iframe');
  const frameDoc = dom.makeDocument('Inner Frame');
  iframe.contentDocument = null;
  document.body.appendChild(iframe);
  dom.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [iframe], removedNodes: [] });
  dom.advanceTime(300);

  frameDoc.body.appendChild(new FakeElement('video', { src: 'https://cdn.example/iframe-video.mp4' }));
  iframe.contentDocument = frameDoc;
  iframe.dispatchEvent('load');
  dom.advanceTime(300);
  assert.ok(dom.mediaReports.some((r) => r.url === 'https://cdn.example/iframe-video.mp4'));
});

test('Android detector prunes disconnected players during collectPageMeta()', () => {
  const dom = createFakeDom();
  const { FakeElement, document } = dom;
  dom.loadDetector();
  dom.advanceTime(1000);

  // Mount and unmount 30 players across SPA route updates
  for (let i = 0; i < 30; i++) {
    const v = new FakeElement('video', { src: `https://cdn.example/v${i}.mp4` });
    document.body.appendChild(v);
    dom.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [v], removedNodes: [] });
    dom.advanceTime(800);
    document.body.removeChild(v);
    dom.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [], removedNodes: [v] });
    dom.advanceTime(800);
  }

  // Final PageMeta should have 0 connected players
  const lastMeta = dom.pageMetas[dom.pageMetas.length - 1];
  assert.equal(lastMeta.players.length, 0);

  // Mount one connected player and verify only that player is reported
  const live = new FakeElement('video', { src: 'https://cdn.example/live.mp4' });
  document.body.appendChild(live);
  dom.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [live], removedNodes: [] });
  dom.advanceTime(1000);
  const finalMeta = dom.pageMetas[dom.pageMetas.length - 1];
  assert.equal(finalMeta.players.length, 1);
  assert.equal(finalMeta.players[0].src, 'https://cdn.example/live.mp4');
});

test('Android detector caches JSON-LD, skips unrelated chat mutations, and avoids repeating 3s layout scans', () => {
  const dom = createFakeDom();
  const { FakeElement, document } = dom;

  const ld = new FakeElement('script', { type: 'application/ld+json' });
  ld.textContent = JSON.stringify({ '@type': 'VideoObject', name: 'Episode One', duration: 'PT42M' });
  document.head.appendChild(ld);

  const heading = new FakeElement('div');
  heading._style.fontSize = '30px';
  heading.textContent = 'Episode One Heading';
  document.body.appendChild(heading);

  const chat = new FakeElement('div', { id: 'chat' });
  const list = new FakeElement('div', { class: 'messages' });
  chat.appendChild(list);
  document.body.appendChild(chat);

  // Add 5,000 filler nodes to verify < 2ms/tick performance
  const filler = new FakeElement('div', { id: 'filler' });
  for (let i = 0; i < 5000; i++) {
    const row = new FakeElement('div');
    row.textContent = 'row ' + i;
    filler.appendChild(row);
  }
  document.body.appendChild(filler);

  dom.loadDetector();
  dom.advanceTime(1000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].ldName, 'Episode One');
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'Episode One Heading');

  // Once the page has settled (its name has had time to draw), a chat changing it looks at no layout
  dom.advanceTime(10000);
  const metasBefore = dom.pageMetas.length;
  dom.stats.qsaStarCalls = 0;
  dom.stats.getBcrCalls = 0;
  dom.stats.jsonParseCalls = 0;

  // Simulate 10 seconds of active chat at 5 mutations/sec (50 ticks)
  const t0 = performance.now();
  for (let i = 0; i < 50; i++) {
    const msg = new FakeElement('div', { class: 'msg' });
    msg.textContent = 'chat message ' + i;
    list.appendChild(msg);
    dom.emitMutation(document.documentElement, { type: 'childList', target: list, addedNodes: [msg], removedNodes: [] });
    dom.advanceTime(200);
  }
  const msPerTick = (performance.now() - t0) / 50;

  assert.equal(dom.stats.qsaStarCalls, 0);
  assert.equal(dom.stats.getBcrCalls, 0, 'chat mutations must not trigger layout scans');
  assert.equal(dom.stats.jsonParseCalls, 0, 'unchanged JSON-LD must not be reparsed');
  assert.equal(dom.pageMetas.length, metasBefore, 'unrelated chat mutations must not post PageMeta');
  assert.ok(msPerTick < 2, `expected < 2 ms/tick on 5,000-node DOM, got ${msPerTick.toFixed(3)} ms`);

  // Updating JSON-LD script triggers exactly one reparse
  ld.textContent = JSON.stringify({ '@type': 'VideoObject', name: 'Episode Two Updated', duration: 'PT45M' });
  dom.emitMutation(document.documentElement, { type: 'childList', target: ld, addedNodes: [], removedNodes: [] });
  dom.advanceTime(1000);
  assert.equal(dom.stats.jsonParseCalls, 1);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].ldName, 'Episode Two Updated');
});

test('Android detector detects late-drawn styled-div heading (900ms after load) and route changes', () => {
  const dom = createFakeDom();
  const { FakeElement, document } = dom;
  const appRoot = new FakeElement('div', { id: 'app' });
  document.body.appendChild(appRoot);

  dom.loadDetector();
  dom.advanceTime(800);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, '');

  // Draw styled heading at t=900ms (like PageNameOnDeviceTest.kt)
  dom.advanceTime(100);
  const titleDiv = new FakeElement('div');
  titleDiv._style.fontSize = '30px';
  titleDiv.textContent = 'The Mentalist';
  appRoot.appendChild(titleDiv);
  dom.emitMutation(document.documentElement, { type: 'childList', target: appRoot, addedNodes: [titleDiv], removedNodes: [] });

  dom.advanceTime(1000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'The Mentalist');

  // SPA navigation to a new route invalidates cached heading
  dom.locationObj.href = 'https://stream.example/watch/2';
  titleDiv.textContent = 'Episode Two';
  dom.emitMutation(document.documentElement, { type: 'childList', target: appRoot, addedNodes: [], removedNodes: [] });
  dom.advanceTime(1000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'Episode Two');
});

test('Android detector sees a page name rewritten where it stands, even after the page has settled', () => {
  const dom = createFakeDom();
  const { FakeElement, document } = dom;
  const appRoot = new FakeElement('div', { id: 'app' });
  const header = new FakeElement('div', { class: 'header' });
  appRoot.appendChild(header);
  document.body.appendChild(appRoot);
  const titleDiv = new FakeElement('div');
  titleDiv._style.fontSize = '30px';
  titleDiv.textContent = 'Loading…';
  header.appendChild(titleDiv);

  dom.loadDetector();
  dom.advanceTime(1000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'Loading…');

  dom.advanceTime(20000);
  titleDiv.textContent = 'The Incomer';
  dom.emitMutation(document.documentElement, { type: 'childList', target: titleDiv, addedNodes: [], removedNodes: [] });
  dom.advanceTime(1000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'The Incomer');
});

test('Android detector finds a bigger page name drawn deep in the page while it settles', () => {
  const dom = createFakeDom();
  const { FakeElement, document } = dom;
  const appRoot = new FakeElement('div', { id: 'app' });
  const logo = new FakeElement('div', { class: 'logo' });
  logo._style.fontSize = '20px';
  logo.textContent = 'StreamSite';
  appRoot.appendChild(logo);
  const content = new FakeElement('main');
  const section = new FakeElement('section');
  content.appendChild(section);
  appRoot.appendChild(content);
  document.body.appendChild(appRoot);

  dom.loadDetector();
  dom.advanceTime(1000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'StreamSite');

  dom.advanceTime(1000);
  const show = new FakeElement('div');
  show._style.fontSize = '32px';
  show.textContent = 'The Mentalist';
  section.appendChild(show);
  dom.emitMutation(document.documentElement, { type: 'childList', target: section, addedNodes: [show], removedNodes: [] });
  dom.advanceTime(4000);
  assert.equal(dom.pageMetas[dom.pageMetas.length - 1].heading, 'The Mentalist');
});

function createFrameAgentEnv(fakeFetch) {
  const posted = [];
  const ctx = vm.createContext({
    document: { documentElement: null, readyState: 'complete', addEventListener: () => {}, querySelectorAll: () => [] },
    URL,
    Headers,
    Response,
    TextDecoder,
    ReadableStream,
    Promise,
    JSON,
    setTimeout,
    clearTimeout,
    location: { href: 'https://embed.example/player', origin: 'https://embed.example' },
    frames: [],
    addEventListener: () => {},
    fetch: fakeFetch,
  });
  ctx.window = ctx;
  ctx.top = { postMessage: (msg) => posted.push(msg) };
  ctx.parent = ctx.top;
  vm.runInContext(frameAgentSrc, ctx);
  return { ctx, posted };
}

test('Android frame agent detects #EXTM3U and <MPD> without Content-Length and filters image playlists', async () => {
  const responses = {
    'https://embed.example/stream/hls': new Response('#EXTM3U\n#EXT-X-VERSION:3\nseg1.ts\n', {
      status: 200, headers: { 'Content-Type': 'text/plain' },
    }),
    'https://embed.example/stream/dash': new Response('<?xml version="1.0"?><MPD type="static"></MPD>', {
      status: 200, headers: { 'Content-Type': 'text/plain' },
    }),
    'https://embed.example/stream/thumbs': new Response('#EXTM3U\n#EXTINF:10,\nt1.jpg\n#EXTINF:10,\nt2.jpg\n', {
      status: 200, headers: { 'Content-Type': 'text/plain' },
    }),
  };

  const { ctx, posted } = createFrameAgentEnv(async (url) => {
    const r = responses[url];
    Object.defineProperty(r, 'url', { value: url });
    return r;
  });

  await ctx.window.fetch('https://embed.example/stream/hls');
  await ctx.window.fetch('https://embed.example/stream/dash');
  await ctx.window.fetch('https://embed.example/stream/thumbs');
  await new Promise((r) => setTimeout(r, 30));

  assert.deepEqual(
    posted.map((m) => ({ url: m.url, kind: m.kind })),
    [
      { url: 'https://embed.example/stream/hls', kind: 'hls' },
      { url: 'https://embed.example/stream/dash', kind: 'dash' },
    ],
  );
});

test('Android frame agent cancels a 20 MB chunked non-manifest stream at the 4 KB prefix cap', async () => {
  const CHUNK_SIZE = 1024;
  const TOTAL_CHUNKS = (20 * 1024 * 1024) / CHUNK_SIZE;
  const chunk = new Uint8Array(CHUNK_SIZE).fill(88); // 'X'
  let bytesRead = 0;
  let cancelled = false;

  function makeStreamResponse() {
    let sent = 0;
    const stream = new ReadableStream({
      pull(controller) {
        if (sent >= TOTAL_CHUNKS) { controller.close(); return; }
        sent++;
        bytesRead += chunk.byteLength;
        controller.enqueue(chunk);
      },
      cancel() { cancelled = true; },
    });
    return new Response(stream, { status: 200, headers: { 'Content-Type': 'application/octet-stream' } });
  }

  const { ctx, posted } = createFrameAgentEnv(async () => ({
    ok: true,
    status: 200,
    url: 'https://embed.example/large.bin',
    headers: new Headers({ 'Content-Type': 'application/octet-stream' }),
    clone: () => makeStreamResponse(),
  }));

  await ctx.window.fetch('https://embed.example/large.bin');
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(cancelled, true, 'non-manifest stream reader must be cancelled');
  assert.ok(bytesRead <= 4096, `expected <= 4096 bytes read, got ${bytesRead}`);
  assert.equal(posted.length, 0);
});

test('Android frame agent skips response.clone().text() when body is unavailable and Content-Length is absent or > 2 MB', async () => {
  let unboundedTextCalls = 0;
  let boundedTextCalls = 0;

  const { ctx, posted } = createFrameAgentEnv(async (url) => {
    if (url.endsWith('/no-length')) {
      return {
        ok: true,
        status: 200,
        url,
        headers: new Headers({ 'Content-Type': 'text/plain' }),
        clone: () => ({ body: null, text: async () => { unboundedTextCalls++; return '#EXTM3U\nseg.ts'; } }),
      };
    }
    return {
      ok: true,
      status: 200,
      url,
      headers: new Headers({ 'Content-Type': 'text/plain', 'Content-Length': '20' }),
      clone: () => ({ body: null, text: async () => { boundedTextCalls++; return '#EXTM3U\nseg.ts\n'; } }),
    };
  });

  await ctx.window.fetch('https://embed.example/no-length');
  await ctx.window.fetch('https://embed.example/with-length');
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(unboundedTextCalls, 0);
  assert.equal(boundedTextCalls, 1);
  assert.equal(posted.length, 1);
  assert.equal(posted[0].url, 'https://embed.example/with-length');
});

test('Android detector scopes capability to its closure, never writes window.__chayaBridgeCapability, stays idempotent, and keeps thorough scan working', async () => {
  const dom = createFakeDom({ href: 'https://stream.example/watch/1', title: 'Closure Test' });
  const { FakeElement, document } = dom;
  document.body.appendChild(new FakeElement('video', { src: 'https://cdn.example/video.mp4' }));

  let globalSetterCalled = false;
  const ctx = dom.loadDetector({
    capability: 'closure-cap-42',
    fetchImpl: async (url) => ({
      url,
      headers: { get: (name) => (name.toLowerCase() === 'content-type' ? 'video/mp4' : null) },
    }),
    beforeRun: (win) => {
      Object.defineProperty(win, '__chayaBridgeCapability', {
        configurable: true,
        get() { return undefined; },
        set() { globalSetterCalled = true; },
      });
    },
  });

  // Repeated post-commit evaluation with a different token must be a no-op via window.__chayaInjected.
  dom.evalDetector(ctx, 'second-cap-ignored');
  dom.advanceTime(1000);

  assert.equal(globalSetterCalled, false, 'window.__chayaBridgeCapability setter must never be invoked');
  assert.equal(ctx.__chayaBridgeCapability, undefined);
  assert.equal(dom.mediaReports.length, 1);
  assert.equal(dom.mediaReports[0].cap, 'closure-cap-42');
  assert.equal(dom.mediaReports[0].url, 'https://cdn.example/video.mp4');
  assert.ok(dom.pageMetas.length >= 1);
  assert.equal(dom.pageMetas[0]._cap, 'closure-cap-42');

  // Thorough scan must flush queued same-origin fetch candidates using the closure-scoped capability.
  await ctx.window.fetch('https://stream.example/api/opaque-stream');
  assert.equal(dom.mediaCandidates.length, 0, 'candidate must stay queued before thorough scan opt-in');
  ctx.window.__chayaScanMoreThoroughly();
  assert.equal(dom.mediaCandidates.length, 1);
  assert.equal(dom.mediaCandidates[0].cap, 'closure-cap-42');
  assert.equal(dom.mediaCandidates[0].url, 'https://stream.example/api/opaque-stream');
  assert.equal(globalSetterCalled, false);
});


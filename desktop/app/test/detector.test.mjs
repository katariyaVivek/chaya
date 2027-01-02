// Regression tests for Windows' injected media detector (desktop/app/src-tauri/src/detector.js).
// node --test desktop/app/test/detector.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import vm from 'node:vm';

const KEY = '__chaya_test_key__';
const NONCE = 'test_nonce';
const detectorSrc = readFileSync(
  new URL('../src-tauri/src/detector.js', import.meta.url),
  'utf8',
)
  .replace('__CHAYA_KEY__', KEY)
  .replace('__CHAYA_NONCE__', NONCE);

function createDesktopEnv({ href = 'https://stream.example/watch/1', title = 'Desktop Show', fakeFetch } = {}) {
  const stats = { qsaStarCalls: 0 };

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
    constructor(text) { super(3); this.nodeValue = String(text); }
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
      this._rect = { width: 640, height: 360, top: 40 };
      this._style = { display: 'block', visibility: 'visible' };
      this.paused = false;
      this.ended = false;
    }
    get src() { return this.attrs.src || ''; }
    set src(v) { this.attrs.src = v; }
    get currentSrc() { return this.attrs.src || ''; }
    getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; }
    hasAttribute(k) { return k in this.attrs; }
    get textContent() { return this.childNodes.map((c) => c.textContent || '').join(''); }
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
    getBoundingClientRect() { return this._rect; }
    getClientRects() { return this._rect.width > 0 ? [this._rect] : []; }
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
      if (p === 'h1' && el.tagName === 'H1') return true;
      if (p === 'source[src]' && el.tagName === 'SOURCE' && el.hasAttribute('src')) return true;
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

  const html = new FakeElement('html');
  html.isConnected = true;
  const head = new FakeElement('head');
  const body = new FakeElement('body');
  html.appendChild(head);
  html.appendChild(body);

  const document = {
    nodeType: 9,
    readyState: 'complete',
    title,
    documentElement: html,
    head,
    body,
    children: [html],
    querySelectorAll: (sel) => qsa(html, sel),
    querySelector: (sel) => qsa(html, sel)[0] || null,
    addEventListener: () => {},
  };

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

  function load() {
    const ctx = vm.createContext({
      document,
      Element: FakeElement,
      MutationObserver: FakeMutationObserver,
      URL,
      Headers,
      Response,
      TextDecoder,
      ReadableStream,
      Promise,
      JSON,
      setTimeout: fakeSetTimeout,
      clearTimeout: fakeClearTimeout,
      location: { href, origin: new URL(href).origin },
      frames: [],
      getComputedStyle: (el) => el._style || { display: 'block', visibility: 'visible' },
      addEventListener: () => {},
      ...(fakeFetch ? { fetch: fakeFetch } : {}),
    });
    ctx.window = ctx;
    ctx.top = ctx;
    vm.runInContext(detectorSrc, ctx);
    return ctx;
  }

  return { stats, FakeElement, document, emitMutation, advanceTime, load };
}

test('Desktop detector incrementally scans media and open shadow DOM without querySelectorAll("*") on mutations', () => {
  const env = createDesktopEnv();
  const { FakeElement, document } = env;

  const h1 = new FakeElement('h1');
  h1.textContent = 'Main Show';
  document.body.appendChild(h1);

  const preHost = new FakeElement('div');
  const preShadow = preHost.attachShadow({ mode: 'open' });
  preShadow.appendChild(new FakeElement('video', { src: 'https://cdn.example/pre.mp4' }));
  document.body.appendChild(preHost);

  // Add 5,000 filler nodes to verify < 2ms/tick on rapid mutations
  const filler = new FakeElement('div');
  for (let i = 0; i < 5000; i++) filler.appendChild(new FakeElement('div'));
  document.body.appendChild(filler);

  const ctx = env.load();
  env.advanceTime(500);
  env.stats.qsaStarCalls = 0;

  // Dynamic video, audio, source, and attachShadow player
  const video = new FakeElement('video', { src: 'https://cdn.example/dyn.mp4' });
  document.body.appendChild(video);
  env.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [video], removedNodes: [] });

  const host = new FakeElement('div');
  document.body.appendChild(host);
  const sr = host.attachShadow({ mode: 'open' });
  const sv = new FakeElement('audio', { src: 'https://cdn.example/shadow.mp3' });
  sr.appendChild(sv);
  env.emitMutation(sr, { type: 'childList', target: sr, addedNodes: [sv], removedNodes: [] });

  // 50 rapid chat mutations
  const chat = new FakeElement('div');
  document.body.appendChild(chat);
  const t0 = process.env.CHAYA_BENCHMARKS === '1' ? performance.now() : 0;
  for (let i = 0; i < 50; i++) {
    const msg = new FakeElement('div');
    chat.appendChild(msg);
    env.emitMutation(document.documentElement, { type: 'childList', target: chat, addedNodes: [msg], removedNodes: [] });
    env.advanceTime(200);
  }

  assert.equal(env.stats.qsaStarCalls, 0, 'MutationObserver callbacks must not call querySelectorAll("*")');
  if (process.env.CHAYA_BENCHMARKS === '1') {
    const msPerTick = (performance.now() - t0) / 50;
    assert.ok(msPerTick < 2, `expected < 2 ms/tick on 5,000-node DOM, got ${msPerTick.toFixed(3)} ms`);
  }

  const report = JSON.parse(ctx.window[KEY]());
  const urls = report.items.map((it) => it.url);
  assert.ok(urls.includes('https://cdn.example/pre.mp4'));
  assert.ok(urls.includes('https://cdn.example/dyn.mp4'));
  assert.ok(urls.includes('https://cdn.example/shadow.mp3'));
  assert.equal(report.meta.title, 'Desktop Show');
  assert.equal(report.meta.heading, 'Main Show');
});

test('Desktop detector prunes disconnected players in window[KEY]()', () => {
  const env = createDesktopEnv();
  const { FakeElement, document } = env;
  const ctx = env.load();
  env.advanceTime(500);

  for (let i = 0; i < 25; i++) {
    const v = new FakeElement('video', { src: `https://cdn.example/clip${i}.mp4` });
    document.body.appendChild(v);
    env.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [v], removedNodes: [] });
    env.advanceTime(400);
    document.body.removeChild(v);
    const r = JSON.parse(ctx.window[KEY]());
    assert.equal(r.meta.players.length, 0);
  }

  const active = new FakeElement('video', { src: 'https://cdn.example/active.mp4' });
  document.body.appendChild(active);
  env.emitMutation(document.documentElement, { type: 'childList', target: document.body, addedNodes: [active], removedNodes: [] });
  env.advanceTime(400);
  const report = JSON.parse(ctx.window[KEY]());
  assert.equal(report.meta.players.length, 1);
  assert.equal(report.meta.players[0].src, 'https://cdn.example/active.mp4');
});

test('Desktop detector sniffs #EXTM3U and <MPD> without Content-Length, filters image playlists, and cancels 20 MB non-manifest streams at 4 KB', async () => {
  const CHUNK_SIZE = 1024;
  const TOTAL_CHUNKS = (20 * 1024 * 1024) / CHUNK_SIZE;
  const binChunk = new Uint8Array(CHUNK_SIZE).fill(90);
  let binBytesRead = 0;
  let binCancelled = false;

  const encoder = new TextEncoder();
  const streamDone = [];
  function trackedTextResponse(url, text) {
    let done;
    streamDone.push(new Promise((r) => { done = r; }));
    const bytes = encoder.encode(text);
    return {
      ok: true,
      status: 200,
      url,
      headers: new Headers({ 'Content-Type': 'text/plain' }),
      clone: () => {
        let sent = false;
        const stream = new ReadableStream({
          pull(controller) {
            if (sent) {
              controller.close();
              done();
              return;
            }
            sent = true;
            controller.enqueue(bytes);
          },
          cancel() { done(); },
        });
        return new Response(stream, { status: 200, headers: { 'Content-Type': 'text/plain' } });
      },
    };
  }

  const responses = {
    'https://stream.example/hls': () => trackedTextResponse(
      'https://stream.example/hls',
      '#EXTM3U\n#EXT-X-VERSION:3\nchunk1.ts\n',
    ),
    'https://stream.example/dash': () => trackedTextResponse(
      'https://stream.example/dash',
      '<MPD type="static"></MPD>',
    ),
    'https://stream.example/thumbs': () => trackedTextResponse(
      'https://stream.example/thumbs',
      '#EXTM3U\n#EXT-X-IMAGES-ONLY\nt1.jpg\n',
    ),
  };

  const env = createDesktopEnv({
    fakeFetch: async (url) => {
      if (url === 'https://stream.example/huge.bin') {
        let done;
        streamDone.push(new Promise((r) => { done = r; }));
        return {
          ok: true,
          status: 200,
          url,
          headers: new Headers({ 'Content-Type': 'application/octet-stream' }),
          clone: () => {
            let sent = 0;
            const stream = new ReadableStream({
              pull(controller) {
                if (sent >= TOTAL_CHUNKS) { controller.close(); done(); return; }
                sent++;
                binBytesRead += binChunk.byteLength;
                controller.enqueue(binChunk);
              },
              cancel() { binCancelled = true; done(); },
            });
            return new Response(stream, { status: 200, headers: { 'Content-Type': 'application/octet-stream' } });
          },
        };
      }
      return responses[url]();
    },
  });

  const ctx = env.load();
  await ctx.window.fetch('https://stream.example/hls');
  await ctx.window.fetch('https://stream.example/dash');
  await ctx.window.fetch('https://stream.example/thumbs');
  await ctx.window.fetch('https://stream.example/huge.bin');
  await Promise.all(streamDone);
  for (let i = 0; i < 8; i++) await Promise.resolve();

  assert.equal(binCancelled, true, '20 MB non-manifest stream must be cancelled');
  assert.ok(binBytesRead <= 4096, `expected <= 4096 bytes read, got ${binBytesRead}`);

  const report = JSON.parse(ctx.window[KEY]());
  assert.deepEqual(
    report.items.map((it) => ({ url: it.url, kind: it.kind })),
    [
      { url: 'https://stream.example/hls', kind: 'hls' },
      { url: 'https://stream.example/dash', kind: 'dash' },
    ],
  );
});

test('live HLS media playlists report exact buffered duration on every refresh and never mark VOD or loading playlists live', async () => {
  let fetchCalls = 0;
  let liveBody = [
    '#EXTM3U',
    '#EXT-X-VERSION:3',
    '#EXT-X-TARGETDURATION:6',
    '#EXT-X-MEDIA-SEQUENCE:10',
    '#EXTINF:6.0,',
    'seg10.ts',
    '#EXTINF:6.0,',
    'seg11.ts',
    '#EXTINF:6.0,',
    'seg12.ts',
  ].join('\n');

  const vodBody = [
    '#EXTM3U',
    '#EXT-X-PLAYLIST-TYPE:VOD',
    '#EXTINF:10.0,',
    'v1.ts',
    '#EXT-X-ENDLIST',
  ].join('\n');

  const masterBody = [
    '#EXTM3U',
    '#EXT-X-STREAM-INF:BANDWIDTH=1200000',
    'live.m3u8',
  ].join('\n');

  let releaseInFlightVod;
  const inFlightVodGate = new Promise((r) => { releaseInFlightVod = r; });

  const env = createDesktopEnv({
    fakeFetch: async (url) => {
      fetchCalls++;
      if (url === 'https://stream.example/loading-vod.m3u8') {
        return {
          ok: true,
          status: 200,
          url,
          headers: new Headers({ 'Content-Type': 'application/vnd.apple.mpegurl' }),
          clone: () => {
            const encoder = new TextEncoder();
            let sent = 0;
            const stream = new ReadableStream({
              async pull(controller) {
                if (sent === 0) {
                  sent++;
                  controller.enqueue(encoder.encode('#EXTM3U\n#EXTINF:10.0,\nv1.ts\n'));
                } else {
                  await inFlightVodGate;
                  controller.enqueue(encoder.encode('#EXT-X-ENDLIST\n'));
                  controller.close();
                }
              },
            });
            return new Response(stream, { status: 200, headers: { 'Content-Type': 'application/vnd.apple.mpegurl' } });
          },
        };
      }
      const body = url.endsWith('/live.m3u8')
        ? liveBody
        : url.endsWith('/vod.m3u8')
          ? vodBody
          : masterBody;
      return {
        ok: true,
        status: 200,
        url,
        headers: new Headers({ 'Content-Type': 'application/vnd.apple.mpegurl' }),
        clone: () => new Response(body, { status: 200, headers: { 'Content-Type': 'application/vnd.apple.mpegurl' } }),
      };
    },
  });

  const ctx = env.load();
  await ctx.window.fetch('https://stream.example/master.m3u8');
  await ctx.window.fetch('https://stream.example/vod.m3u8');
  await ctx.window.fetch('https://stream.example/loading-vod.m3u8');
  for (let i = 0; i < 8; i++) await Promise.resolve();

  // Neither master, VOD, nor an in-flight VOD playlist (without #EXT-X-ENDLIST yet) may appear as live.
  let report = JSON.parse(ctx.window[KEY]());
  assert.deepEqual(report.live, []);

  // Finish loading the VOD playlist — still not live.
  releaseInFlightVod();
  for (let i = 0; i < 8; i++) await Promise.resolve();
  report = JSON.parse(ctx.window[KEY]());
  assert.deepEqual(report.live, []);

  // Now the player loads a live media playlist (18s buffered).
  await ctx.window.fetch('https://stream.example/live.m3u8');
  for (let i = 0; i < 8; i++) await Promise.resolve();
  report = JSON.parse(ctx.window[KEY]());
  assert.equal(report.live.length, 1);
  assert.equal(report.live[0].url, 'https://stream.example/live.m3u8');
  assert.equal(report.live[0].availableSecs, 18);
  assert.equal(report.live[0].segmentCount, 3);
  assert.equal(report.live[0].mediaSequence, 10);

  // On refresh, buffered duration grows to 24s (4 segments) and detector makes no fetches of its own.
  liveBody += '\n#EXTINF:6.0,\nseg13.ts';
  await ctx.window.fetch('https://stream.example/live.m3u8');
  for (let i = 0; i < 8; i++) await Promise.resolve();
  report = JSON.parse(ctx.window[KEY]());
  assert.equal(report.live.length, 1);
  assert.equal(report.live[0].availableSecs, 24);
  assert.equal(report.live[0].segmentCount, 4);
  assert.equal(fetchCalls, 5, 'detector must make zero requests of its own');

  // If the stream later ends (#EXT-X-ENDLIST), it leaves report.live.
  liveBody += '\n#EXT-X-ENDLIST';
  await ctx.window.fetch('https://stream.example/live.m3u8');
  for (let i = 0; i < 8; i++) await Promise.resolve();
  report = JSON.parse(ctx.window[KEY]());
  assert.deepEqual(report.live, []);
});


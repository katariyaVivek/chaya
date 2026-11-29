import { W, H, App, Words, keys, seg, easeOut, easeOut5, easeIn, easeInOut, expoOut, smooth, lerp, clamp, el } from './engine.js';
import { Glow, Ribbons } from './fx.js';
import { markMarkup, attributesOf, target, lineEnd, REST, MARK } from '/app/design/chaya-mark.js';

const MB = 1024 * 1024;
const CDN = 'https://cdn.promo.test/';
const NOW = () => Math.floor(Date.now() / 1000);
const TOS = window.__TOS__ ?? null;

// ── Helpers ───────────────────────────────────────────────────────────────────────────────────

/** A cursor that travels between app points: track = [[t, () => [x, y]], ...]; clicks = [t, ...]. */
function cursorTrack(app, lt, track, clicks = []) {
  let p;
  if (lt <= track[0][0]) p = track[0][1]();
  else if (lt >= track[track.length - 1][0]) p = track[track.length - 1][1]();
  else {
    for (let i = 1; i < track.length; i++) {
      if (lt <= track[i][0]) {
        const a = track[i - 1][1](), b = track[i][1]();
        const k = easeInOut(seg(lt, track[i - 1][0], track[i][0]));
        const d = Math.hypot(b[0] - a[0], b[1] - a[1]);
        const bend = Math.sin(Math.PI * k) * Math.min(d, 400) * 0.1;
        const nx = -(b[1] - a[1]) / (d || 1), ny = (b[0] - a[0]) / (d || 1);
        p = [lerp(a[0], b[0], k) + nx * bend, lerp(a[1], b[1], k) + ny * bend];
        break;
      }
    }
  }
  let press = 0;
  for (const c of clicks) if (lt >= c && lt < c + 0.35) press = (lt - c) / 0.35;
  return { p: app.toStage(p), press };
}

/** Big words bottom-left over a soft scrim, with an amber eyebrow. lines: [[text, t0, t1], ...]. */
class Caption {
  constructor(layer, eyebrow, lines, { x = 120, y = 948, size = 76 } = {}) {
    this.scrim = el('div', 'scrim', layer);
    Object.assign(this.scrim.style, { position: 'absolute', left: 0, right: 0, bottom: 0, height: '520px', zIndex: 38,
      background: 'linear-gradient(to top, rgb(5 5 6 / 0.92) 0%, rgb(5 5 6 / 0.72) 34%, rgb(5 5 6 / 0) 100%)' });
    this.eyebrow = eyebrow ? new Words(eyebrow, { parent: layer, x: x + 2, y: y - size * 0.95, align: 'left', size: 20, weight: 500, font: 'mono', cls: 'words eyebrow' }) : null;
    this.lines = lines.map(([text, t0, t1]) => ({ w: new Words(text, { parent: layer, x, y, align: 'left', size }), t0, t1 }));
  }
  draw(lt) {
    const first = this.lines[0].t0, last = this.lines[this.lines.length - 1].t1;
    const o = Math.min(easeOut(seg(lt, first - 0.4, first + 0.2)), 1 - easeIn(seg(lt, last, last + 0.5)));
    this.scrim.style.opacity = o;
    this.eyebrow?.draw(lt, first - 0.15, last, { gap: 0.03, dur: 0.5, rise: 8, blur: 6 });
    for (const l of this.lines) l.w.draw(lt, l.t0, l.t1);
  }
}

/** Fades a scene in from black and out to black. */
function edges(ctx, lt, dur, inn = 0.35, out = 0.35) {
  ctx.fade(Math.max(1 - smooth(seg(lt, 0, inn)), smooth(seg(lt, dur - out, dur))));
}

/** The player's video, driven by the stage: never really playing, seeked to each frame's moment. */
function rigVideo(app) {
  const v = app.$('#player-video');
  if (!v || v.__rigged) return v;
  v.__rigged = true;
  let paused = true;
  Object.defineProperty(v, 'paused', { configurable: true, get: () => paused });
  v.play = () => { paused = false; v.dispatchEvent(new Event('play')); v.dispatchEvent(new Event('playing')); return Promise.resolve(); };
  v.pause = () => { if (!paused) { paused = true; v.dispatchEvent(new Event('pause')); } };
  v.muted = true;
  return v;
}
function seekVideo(app, sec) {
  const v = app.$('#player-video');
  if (!v) return null;
  if (Math.abs(v.currentTime - sec) > 0.004) v.currentTime = sec;
  return () => v.seeking || v.readyState < 2;
}

/** A mark of Chaya's, drawn from its own geometry, posed by setting attributes. */
class Mark {
  constructor(parent, size, id) {
    this.box = el('div', 'bigmark', parent, markMarkup(id, { size, label: '', paint: 'inline' }));
    Object.assign(this.box.style, { position: 'absolute', width: size + 'px', height: size + 'px', zIndex: 35 });
    this.size = size;
    this.gaps = [...this.box.querySelectorAll('.mark__gap')];
    this.twin = this.box.querySelector('.mark__twin');
    this.svg = this.box.querySelector('svg');
    this.svg.style.overflow = 'visible';
  }
  pose(p) { const a = attributesOf(p); for (const g of this.gaps) g.setAttribute('d', a.d); this.twin.setAttribute('cx', a.cx); this.twin.setAttribute('cy', a.cy); }
  place(cx, cy, scale = 1, opacity = 1, blur = 0) {
    Object.assign(this.box.style, { left: cx - this.size / 2 + 'px', top: cy - this.size / 2 + 'px', opacity,
      transform: `scale(${scale})`, filter: `blur(${blur}px) drop-shadow(0 0 ${this.size * 0.18}px rgb(242 178 90 / ${0.35 * opacity}))` });
  }
  /** Stage y of the mark's line, and the x of its ends. */
  lineY(cy, scale = 1) { return cy + (MARK.line.y - MARK.box / 2) * (this.size / MARK.box) * scale; }
}

// ── Scene: intro ──────────────────────────────────────────────────────────────────────────────
const intro = {
  name: 'intro', dur: 6.5,
  setup(layer) {
    this.glow = new Glow(layer, 30);
    this.mark = new Mark(layer, 250, 'intro');
    this.word = new Words('Chaya', { parent: layer, x: 1000, y: 540, align: 'left', size: 168, weight: 600 });
    this.sub = new Words('for Windows', { parent: layer, x: 1006, y: 650, align: 'left', size: 46, weight: 400, font: 'ui', cls: 'words muted' });
  },
  frame(lt, ctx) {
    const g = this.glow; g.clear();
    const slide = easeInOut(seg(lt, 3.0, 3.9));
    const cx = lerp(960, 780, slide), cy = 540;
    const zoom = 1 + easeIn(seg(lt, 5.5, 6.5)) * 5;
    const ly = this.mark.lineY(cy, 1);
    // The streak of light
    const head = lerp(-200, W + 400, expoOut(seg(lt, 0.25, 1.9)));
    const bright = easeOut(seg(lt, 0.2, 0.6)) * (1 - 0.55 * easeOut(seg(lt, 1.6, 3.0)));
    const fadeAll = 1 - easeIn(seg(lt, 5.6, 6.3));
    g.line(-50, Math.min(head, W + 50), ly, bright * fadeAll, { core: 2.4, halo: 60 });
    g.flare(head, ly, 140, easeOut(seg(lt, 0.2, 0.5)) * (1 - seg(lt, 1.3, 1.9)));
    g.pool(cx, cy, 520, (0.55 * easeOut(seg(lt, 1.2, 2.6)) - 0.2 * slide) * fadeAll);
    // The mark: the line draws across, and the twin comes out, as a download does
    const appear = easeOut(seg(lt, 1.1, 2.1));
    const p = easeInOut(seg(lt, 1.4, 3.1));
    const pose = lt < 3.1 ? target('saving', p, lt) : REST;
    this.mark.pose(pose);
    this.mark.place(cx, cy, (0.9 + 0.1 * appear) * zoom, appear * fadeAll, (1 - appear) * 14 + easeIn(seg(lt, 5.6, 6.4)) * 10);
    this.word.box.style.transformOrigin = 'left center';
    this.word.draw(lt, 3.3, 5.5, { gap: 0.0, dur: 0.8, rise: 10, blur: 16, out: 0.5 });
    this.sub.draw(lt, 3.8, 5.5, { gap: 0.08, dur: 0.7, out: 0.5 });
    ctx.fade(easeIn(seg(lt, 6.1, 6.5)));
  },
};

// ── Scene: paste a link ───────────────────────────────────────────────────────────────────────
const LINK = 'https://youtu.be/eRsGyueVLvQ';
const paste = {
  name: 'paste', dur: 9,
  setup(layer) {
    this.app = new App('paste', {
      hideTasks: [2],
      lookupDelay: 900,
      lookup: {
        kind: 'found', title: 'Sintel', author: 'Blender Studio', duration: '14:48', thumbnail: CDN + 'sintel_09.jpg',
        choices: [
          { label: '2160p', detail: '4K · MP4 · 2.4 GB', audioOnly: false },
          { label: '1080p', detail: 'MP4 · 690 MB', audioOnly: false },
          { label: '720p', detail: 'MP4 · 302 MB', audioOnly: false },
          { label: 'Sound only', detail: 'M4A · 14 MB', audioOnly: true },
        ], post: null, moreLater: false,
      },
      onDownload: (a, M) => {
        const t = { id: 40, title: 'Sintel', choice: '1080p', kind: 'video', site: 'youtube', added: NOW(), ended: null,
          fileName: 'Sintel (1080p).mp4', folder: 'C:\\Users\\You\\Downloads', thumbnail: CDN + 'sintel_09.jpg', group: null,
          state: 'downloading', error: null, retryable: false, done: 0, total: 690 * MB, step: null, archive: null, own: false };
        M.tasks.push(t);
        return [t];
      },
    });
    this.cap = new Caption(layer, 'SAVE', [['Paste a link.', 0.5, 2.5], ['Pick a quality.', 3.0, 5.0], ['It’s *yours.*', 5.6, 8.4]]);
    this.glow = new Glow(layer, 30);
  },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    const field = a.pt('#address', 0.5, 0.5);
    const cardEl = a.$('#result .card');
    const card = cardEl ? a.pt(cardEl, 0.45, 0.5) : [field[0], field[1] + 140];
    const saveEl = a.$$('#result .dl').find((e) => e.offsetParent);
    const save = () => (saveEl ? a.pt(saveEl, 0.5, 0.5) : card);
    const sv = save();
    a.camera({
      x: keys(lt, [[0, field[0] - 40], [2.0, field[0] - 40], [3.0, card[0] + 60], [4.4, card[0] + 40], [5.0, sv[0] + 260], [8.0, sv[0] + 230], [9, sv[0] + 230]]),
      y: keys(lt, [[0, field[1] + 40], [2.0, field[1] + 70], [3.0, card[1] - 10], [4.4, card[1] - 10], [5.0, sv[1] - 60], [8.0, sv[1] - 70], [9, sv[1] - 70]]),
      z: keys(lt, [[0, 3.2], [1.2, 2.5], [2.0, 2.3], [3.0, 1.55], [4.4, 1.5], [5.0, 2.6], [8.0, 2.75], [9, 2.8]]),
      rx: keys(lt, [[0, 14], [2.0, 6], [3.0, 3], [9, 2]]),
      ry: keys(lt, [[0, -10], [3.0, -3], [9, 4]]),
    });
    const choice = () => a.pt(a.$$('#result .choice')[1], 0.1, 0.5);
    const c = cursorTrack(a, lt, [
      [0.0, () => [field[0] + 300, field[1] + 150]],
      [0.7, () => [field[0] - 200, field[1] + 4]],
      [2.6, () => [field[0] - 200, field[1] + 4]],
      [3.3, choice], [3.9, choice], [4.5, save], [4.9, save],
      [5.7, () => { const s = save(); return [s[0] + 150, s[1] + 70]; }],
    ], [0.8, 3.45, 4.6]);
    ctx.cursor(c.p[0], c.p[1], 1 - seg(lt, 7.8, 8.4), c.press);
    if (ctx.at(0.8)) ctx.cmd({ click: true });
    if (ctx.at(1.1)) ctx.cmd({ insert: LINK });
    if (ctx.at(1.35)) ctx.cmd({ press: 'Enter' });
    if (ctx.at(3.45)) ctx.cmd({ click: true });
    if (ctx.at(4.6)) ctx.cmd({ click: true });
    const M = a.win.MOCK;
    if (lt > 4.8 && M.byId(40)) {
      const k = clamp((lt - 4.8) / 2.3);
      if (k < 1) M.progress(40, Math.round(690 * MB * (1 - Math.pow(1 - k, 1.5))), 690 * MB, 38 * MB);
      else if (M.byId(40).state !== 'completed') M.set(40, { state: 'completed', done: 690 * MB, ended: NOW() });
    }
    // A pulse of light when it is saved
    this.glow.clear();
    const s = a.toStage(sv);
    this.glow.pool(s[0], s[1], 380, 0.9 * Math.sin(Math.PI * seg(lt, 7.1, 8.3)));
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.5, 0.3);
  },
};

// ── Scene: the sites ──────────────────────────────────────────────────────────────────────────
const sites = {
  name: 'sites', dur: 5.5,
  setup(layer) {
    this.glow = new Glow(layer, 2);
    this.lead = new Words('Works with', { parent: layer, x: 905, y: 500, align: 'right', size: 124, weight: 500, cls: 'words muted2' });
    this.names = ['YouTube', 'Instagram', 'TikTok', 'X', 'Pinterest'].map((n) => {
      const w = new Words(n, { parent: layer, x: 945, y: 500, align: 'left', size: 124, weight: 600 });
      return w;
    });
    this.after = new Words('Videos. Posts. Pins. *Whole accounts.*', { parent: layer, x: 960, y: 640, size: 56, weight: 500 });
  },
  frame(lt, ctx) {
    this.glow.clear();
    this.glow.pool(960 + 300 * Math.sin(lt * 0.6), 520, 700, 0.35);
    this.glow.line(-50, W + 50, 590, 0.22 * easeOut(seg(lt, 0, 1)), { halo: 30, core: 1 });
    this.lead.draw(lt, 0.1, 4.9);
    const step = 0.62;
    this.names.forEach((w, i) => {
      const t0 = 0.25 + i * step;
      const last = i === this.names.length - 1;
      w.draw(lt, t0, last ? 4.9 : t0 + step - 0.12, { gap: 0, dur: 0.35, out: 0.16, rise: 40, blur: 12 });
    });
    this.after.draw(lt, 3.6, 4.95, { gap: 0.09 });
    edges(ctx, lt, this.dur, 0.25, 0.3);
  },
};

// ── Scene: a whole account ────────────────────────────────────────────────────────────────────
const account = {
  name: 'account', dur: 5,
  setup(layer) {
    this.app = new App('account', {
      onSaveAccount: true,
    });
    this.cap = new Caption(layer, 'ACCOUNTS', [['A whole account, *one ZIP.*', 1.2, 4.5]]);
  },
  init() {
    const M = this.app.win.MOCK;
    M.handlers.save_account = () => {
      const t = { id: 41, title: '@wander.north', choice: 'All posts', kind: 'archive', site: 'instagram', added: NOW(), ended: null,
        fileName: 'wander.north (Instagram).zip', folder: 'C:\\Users\\You\\Downloads', thumbnail: null, group: null, state: 'downloading',
        error: null, retryable: false, done: 0, total: 342, step: null, archive: { found: 342, saved: 0, listing: false }, own: false };
      M.tasks.push(t);
      return [t];
    };
  },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    const field = a.pt('#address');
    const cardEl = a.$('#result .card');
    const card = cardEl ? a.pt(cardEl, 0.35, 0.5) : field;
    const btn = a.$$('#result .dl').find((e) => e.offsetParent);
    const bp = () => (btn ? a.pt(btn, 0.5, 0.5) : card);
    a.camera({ x: keys(lt, [[0, field[0]], [0.9, card[0] + 40], [5, card[0] + 80]]), y: keys(lt, [[0, field[1] + 60], [0.9, card[1] - 10], [5, card[1] - 10]]),
      z: keys(lt, [[0, 2.4], [0.9, 2.05], [5, 2.2]]), rx: 4, ry: keys(lt, [[0, -6], [5, 5]]) });
    const c = cursorTrack(a, lt, [[0, () => [field[0] - 260, field[1] + 4]], [0.3, () => [field[0] - 260, field[1] + 4]], [1.6, bp], [5, bp]], [0.1, 1.8]);
    ctx.cursor(c.p[0], c.p[1], 1, c.press);
    if (ctx.at(0.1)) ctx.cmd({ click: true });
    if (ctx.at(0.2)) ctx.cmd({ insert: 'https://www.instagram.com/wander.north/' });
    if (ctx.at(0.3)) ctx.cmd({ press: 'Enter' });
    if (ctx.at(1.8)) ctx.cmd({ click: true });
    const M = a.win.MOCK;
    if (lt > 2.0 && M.byId(41)) {
      const k = clamp((lt - 2.0) / 4);
      const saved = Math.round(342 * k * 0.55);
      M.byId(41).archive = { found: 342, saved, listing: false };
      M.progress(41, saved, 342);
    }
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
  },
};

// ── Scene: browse ─────────────────────────────────────────────────────────────────────────────
const browse = {
  name: 'browse', dur: 8,
  setup(layer) {
    this.app = new App('browse', {
      pageUrl: 'https://lumen.video/watch/sintel',
      pageTitle: 'Sintel — Lumen',
      shield: { site: 'lumen.video', enabled: true, blocking: true, blocked: 23, rules: 84213 },
      pageMedia: { url: 'https://lumen.video/watch/sintel', items: [
        { url: 'https://cdn.lumen.video/v/sintel-1080.mp4', kind: 'video', name: 'Sintel', host: 'lumen.video', main: true, ad: false, savable: true, qualities: false, referer: '' },
        { url: 'https://cdn.lumen.video/live/harbour.m3u8', kind: 'stream', name: 'Up next: Tears of Steel', host: 'lumen.video', main: false, ad: false, savable: true, qualities: true, referer: '' },
        { url: 'https://cdn.lumen.video/a/theme.mp3', kind: 'audio', name: 'Main theme', host: 'lumen.video', main: false, ad: false, savable: true, qualities: false, referer: '' },
      ], ads: { site: 'lumen.video', enabled: true, blocking: true, blocked: 23, rules: 84213 } },
      onSaveFound: (M) => {
        const t = { id: 60, title: 'Sintel', choice: 'Video', kind: 'video', site: 'other', added: NOW(), ended: null, fileName: 'Sintel.mp4',
          folder: 'C:\\Users\\You\\Downloads', thumbnail: null, group: null, state: 'downloading', error: null, retryable: false,
          done: 0, total: 512 * MB, step: null, archive: null, own: false };
        M.tasks.push(t);
        return [t];
      },
    });
    this.cap = new Caption(layer, 'BROWSE', [['Or just browse.', 0.4, 2.4], ['Chaya finds what’s *playing.*', 2.9, 5.4], ['Ads? *Blocked.*', 5.9, 7.7]]);
  },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    const browsing = !!a.$('#fakepage');
    const pill = a.pt('#page-media');
    const dl = a.$$('#found .dl, #media-panel .dl').find((e) => e.offsetParent);
    const dp = () => (dl ? a.pt(dl) : pill);
    const shield = a.pt('#page-shield');
    a.camera({
      x: keys(lt, [[0, 800], [1.4, 800], [2.6, 860], [3.4, pill[0] - 180], [5.4, pill[0] - 160], [6.0, shield[0] - 120], [8, shield[0] - 110]]),
      y: keys(lt, [[0, 300], [1.4, 470], [2.6, 500], [3.4, pill[1] + 130], [5.4, pill[1] + 140], [6.0, shield[1] + 40], [8, shield[1] + 40]]),
      z: keys(lt, [[0, 1.6], [1.4, 1.1], [2.6, 1.08], [3.4, 1.9], [5.4, 1.95], [6.0, 3.2], [8, 3.4]]),
      rx: keys(lt, [[0, 6], [2.6, 3], [8, 2]]), ry: keys(lt, [[0, -4], [2.6, 3], [5.4, -3], [8, 4]]),
    });
    const field = a.pt('#address', 0.3, 0.5);
    const c = cursorTrack(a, lt, [[0, () => [field[0] + 200, field[1] + 200]], [0.5, () => field], [1.2, () => field], [2.2, () => [1000, 600]], [3.6, dp], [4.4, dp], [5.6, () => [shield[0] + 30, shield[1] + 60]]], [0.6, 4.5]);
    ctx.cursor(c.p[0], c.p[1], 1 - seg(lt, 7.2, 7.8), c.press);
    if (ctx.at(0.6)) ctx.cmd({ click: true });
    if (ctx.at(0.8)) ctx.cmd({ insert: 'lumen.video' });
    if (ctx.at(1.0)) ctx.cmd({ press: 'Enter' });
    if (ctx.at(4.5)) ctx.cmd({ click: true });
    const M = a.win.MOCK;
    if (lt > 4.6 && M.byId(60)) {
      const k = clamp((lt - 4.6) / 3);
      M.progress(60, Math.round(512 * MB * k * 0.8), 512 * MB, 24 * MB);
    }
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
  },
};

// ── Scene: downloads ──────────────────────────────────────────────────────────────────────────
const RUN = [
  { id: 50, title: 'Sintel', choice: '2160p', site: 'youtube', thumbnail: CDN + 'sintel_09.jpg', total: 2400 * MB, from: 0.18, rate: 0.12, step: 'picture', speed: 42 },
  { id: 51, title: 'Live from the harbour', choice: '1080p', site: 'other', thumbnail: CDN + 'tos_118.jpg', total: 880 * MB, from: 0.52, rate: 0.09, step: null, speed: 18 },
  { id: 52, title: '@wander.north', choice: 'All posts', kind: 'archive', site: 'instagram', thumbnail: null, total: 1240 * MB, from: 0.3, rate: 0.06, speed: 0, archive: true },
  { id: 53, title: 'Tears of Steel', choice: '4K', site: 'youtube', thumbnail: CDN + 'tos_131.jpg', total: 3100 * MB, from: 0, rate: 0, speed: 0, state: 'queued' },
];
const downloads = {
  name: 'downloads', dur: 6.5,
  setup(layer) {
    this.app = new App('downloads', {
      extraTasks: RUN.map((r) => ({ id: r.id, title: r.title, choice: r.choice, site: r.site, kind: r.kind ?? 'video', thumbnail: r.thumbnail,
        added: NOW() - 60 + r.id, ended: null, state: r.state ?? 'downloading', done: Math.round(r.total * r.from), total: r.total, step: r.step ?? null,
        fileName: r.title + (r.archive ? '.zip' : '.mp4'), archive: r.archive ? { found: 342, saved: Math.round(342 * r.from), listing: false } : null })),
    });
    this.cap = new Caption(layer, 'DOWNLOADS', [['Three at a time.', 0.5, 2.7], ['Pause. Resume. *Nothing lost.*', 3.1, 6.1]]);
    this.paused = false;
  },
  init() { this.app.$('#place-library').click(); },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    const M = a.win.MOCK;
    for (const r of RUN) {
      if (!r.rate) continue;
      if (r.id === 51 && lt > 2.75 && lt < 4.6) continue;
      const k = Math.min(0.99, r.from + r.rate * lt - (r.id === 51 && lt >= 4.6 ? r.rate * 1.85 : 0));
      if (r.archive) { M.byId(52).archive = { found: 342, saved: Math.round(342 * k), listing: false }; M.progress(52, Math.round(1240 * MB * k), 1240 * MB, 0); continue; }
      M.progress(r.id, Math.round(r.total * k), r.total, r.speed * MB * (0.92 + 0.08 * Math.sin(lt * 5 + r.id)));
    }
    if (ctx.at(2.75)) M.set(51, { state: 'paused' });
    if (ctx.at(4.6)) M.set(51, { state: 'downloading' });
    const row = (id) => a.$(`.row[data-id="${id}"]`);
    const rs = [50, 51, 52, 53].map(row).filter(Boolean).map((e) => e.getBoundingClientRect());
    const r1 = rs.length ? [(Math.min(...rs.map((r) => r.left)) + Math.max(...rs.map((r) => r.right))) / 2, (Math.min(...rs.map((r) => r.top)) + Math.max(...rs.map((r) => r.bottom))) / 2] : [900, 300];
    const btn = () => { const b = row(51)?.querySelector('.row__main'); return b ? a.pt(b) : r1; };
    a.camera({ x: keys(lt, [[0, r1[0] - 40], [6.5, r1[0] + 60]]), y: keys(lt, [[0, r1[1] + 40], [6.5, r1[1] + 70]]),
      z: keys(lt, [[0, 1.22], [2.2, 1.28], [3.0, 1.38], [6.5, 1.36]]), rx: keys(lt, [[0, 8], [6.5, 3]]), ry: keys(lt, [[0, -8], [6.5, 6]]) });
    const c = cursorTrack(a, lt, [[0, () => [r1[0] + 100, r1[1] + 420]], [2.4, btn], [4.8, btn], [5.6, () => { const b = btn(); return [b[0] - 220, b[1] + 160]; }]], [2.65, 4.5]);
    ctx.cursor(c.p[0], c.p[1], 1, c.press);
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
  },
};

// ── Scene: the library grid ───────────────────────────────────────────────────────────────────
const grid = {
  name: 'grid', dur: 4.5,
  setup(layer) {
    this.app = new App('grid', { storage: { 'chaya.downloads.view': 'list' } });
    this.cap = new Caption(layer, 'LIBRARY', [['Everything you save, *kept beautifully.*', 0.9, 4.0]]);
  },
  init() { this.app.$('#place-library').click(); },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    if (ctx.at(0.25)) a.$('#downloads-view [data-view="grid"], #downloads-view button:last-child')?.click();
    a.camera({ x: keys(lt, [[0, 640], [4.5, 1000]], (t) => t), y: keys(lt, [[0, 420], [4.5, 720]], (t) => t), z: keys(lt, [[0, 1.7], [4.5, 1.4]]),
      rx: keys(lt, [[0, 14], [4.5, 6]]), ry: keys(lt, [[0, -12], [4.5, 10]]), rz: keys(lt, [[0, -2], [4.5, 1]]) });
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
  },
};

// ── Scene: the player (subtitles, translation, highlights, clips, export) ─────────────────────
const player = {
  name: 'player', dur: 31,
  setup(layer) {
    this.app = new App('player', { tracks: [], clips: [], made: null, speechJobs: [] });
    this.caps = [
      new Caption(layer, 'SUBTITLES', [['Subtitles, made *on your PC.*', 0.6, 3.9], ['Nothing is uploaded.', 4.4, 7.6]]),
      new Caption(layer, 'TRANSLATE', [['Translated by *your own AI.*', 8.4, 11.6], ['Two languages *at once.*', 12.2, 13.9]]),
      new Caption(layer, 'HIGHLIGHTS', [['The best moments, *found for you.*', 14.6, 18.6]]),
      new Caption(layer, 'CLIPS', [['Cut clips *on the words.*', 19.6, 25.0]]),
      new Caption(layer, 'EXPORT', [['Export *anywhere.*', 25.9, 28.0], ['MP4 · GIF · SRT · Final Cut · Premiere', 28.3, 30.6]], {}),
    ];
    this.caps[4].lines[1].w.box.style.fontSize = '54px';
  },
  init() {
    const a = this.app;
    rigVideo(a);
    a.$('#hero-play').click();
    const M = a.win.MOCK;
    M.cfg.onMake = () => { this.making = true; };
    M.cfg.onTranslate = () => { this.translating = true; };
  },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    rigVideo(a);
    const M = a.win.MOCK;
    const cfg = M.cfg;
    const L = TOS.en.lines;
    // The video's moment: from 0:25.8; the chosen highlight from 16.6; the clip from 21.0
    let vt = lt + 25.8;
    if (lt >= 16.6) vt = L[44].start / 1000 - 0.3 + (lt - 16.6);
    if (lt >= 21.0) vt = 23.0 + (lt - 21.0);
    const busy = seekVideo(a, vt);
    if (ctx.at(0.05)) a.$('#player-video').play();
    const tap = (el) => el && el.click();
    const byText = (sel, text) => a.$$(sel).find((e) => e.textContent.trim() === text);

    // Subtitles, heard on the PC
    if (ctx.at(1.6)) tap(a.$('#player-make-first'));
    if (this.making && lt < 4.3) {
      const k = seg(lt, 1.9, 4.2);
      M.emit('speech', { id: 1, state: k <= 0 ? 'sound' : 'listening', done: 0, total: 0, percent: Math.round(k * 100), message: null, on: 'card', language: 'en' });
    }
    if (ctx.at(4.3)) {
      cfg.tracks = [TOS.en];
      cfg.made = { language: 'en', model: 'Small', on: 'card' };
      M.emit('speech', { id: 1, state: 'done', done: 0, total: 0, percent: 100, message: null, on: 'card', language: 'en' });
      this.making = false;
    }
    // Translation
    if (ctx.at(8.5)) tap(a.$('#tab-subtitles'));
    if (ctx.at(9.3)) { const s = a.$('#player-translate-to'); s.value = 'es'; s.dispatchEvent(new Event('change', { bubbles: true })); }
    if (ctx.at(9.95)) tap(a.$('#player-translate'));
    if (this.translating && lt < 11.6) {
      const k = seg(lt, 10.0, 11.5);
      M.emit('translate', { id: 1, state: 'translating', done: Math.round(76 * k), total: 76, language: 'es', model: 'Claude' });
    }
    if (ctx.at(11.6)) {
      cfg.spanish = true; cfg.tracks = [TOS.en, TOS.es];
      M.emit('translate', { id: 1, state: 'done', done: 76, total: 76, language: 'es', model: 'Claude' });
      this.translating = false;
    }
    if (ctx.at(11.75)) tap(byText('#player-subtitles button', 'English'));
    if (ctx.at(11.85)) tap(byText('#player-second button', 'Spanish'));
    // Highlights
    if (ctx.at(14.3)) tap(a.$('#tab-highlights'));
    const hlEl = () => a.$$('#player-highlights .highlight')[3] ?? a.$$('#player-highlights > *')[3];
    const hl = () => { const h = hlEl(); return h ? a.pt(h, 0.3, 0.45) : [1360, 500]; };
    if (ctx.at(16.5)) tap(hlEl());
    // Clips
    const all = () => a.pt('#player-highlights-all');
    if (ctx.at(19.2)) tap(a.$('#player-highlights-all'));
    if (ctx.at(19.9)) tap(a.$('#tab-clips'));
    const clipEl = () => a.$('#player-clips li:first-child .highlight') ?? a.$('#player-clips > *:first-child');
    const firstClip = () => { const c = clipEl(); return c ? a.pt(c, 0.4, 0.5) : [1360, 300]; };
    if (ctx.at(21.0)) tap(clipEl());
    const endHandle = () => { const e = a.$('#cut-end'); return e ? a.pt(e, 0.5, 0.5) : [1300, 870]; };
    if (lt < 22.6 || !this.dragFrom) this.dragFrom = endHandle();
    const dragTo = () => [this.dragFrom[0] - 150, this.dragFrom[1]];
    if (ctx.at(22.6)) ctx.cmd({ down: true });
    if (ctx.at(23.9)) ctx.cmd({ up: true });
    // Export
    const expBtn = () => a.pt('#player-export-top');
    if (ctx.at(25.7)) tap(a.$('#player-export-top'));
    const lookEl = () => a.$$('#export-look > *')[4];
    const look = () => (lookEl() ? a.pt(lookEl()) : [870, 540]);
    const fitEl = () => byText('#export button', '10 MB');
    const fit = () => (fitEl() ? a.pt(fitEl()) : [800, 770]);
    if (ctx.at(27.0)) tap(lookEl());
    if (ctx.at(28.4)) tap(fitEl());

    // The camera
    const tr = a.pt('#player-panel', 0.5, 0.35);
    const vid = a.pt('#player-stage', 0.5, 0.5);
    const mk = [a.$('#player-making'), a.$('#player-make-first')].find((e) => e && e.offsetParent);
    const make = () => (mk ? a.pt(mk) : tr);
    const m = make();
    const sb = a.pt('#player-translate', 0.5, 0.5);
    const sub = () => a.pt('#player-translate', 0.5, 0.5);
    const al = all();
    const cut = a.pt('#cut', 0.5, 0.45);
    a.camera({
      x: keys(lt, [[0, 820], [1.2, m[0] - 220], [4.0, m[0] - 200], [5.0, 760], [7.8, 760], [8.6, sb[0] + 60], [11.4, sb[0] + 60], [12.2, vid[0] + 40], [14.0, vid[0] + 40], [14.6, al[0] - 330], [18.6, al[0] - 330], [20.0, 800], [21.4, cut[0]], [25.0, cut[0] + 40], [25.9, 560], [31, 590]]),
      y: keys(lt, [[0, 520], [1.2, m[1] + 200], [4.0, m[1] + 220], [5.0, 470], [7.8, 470], [8.6, sb[1] - 150], [11.4, sb[1] - 150], [12.2, vid[1] + 40], [14.0, vid[1] + 40], [14.6, al[1] + 300], [18.6, al[1] + 320], [20.0, 560], [21.4, cut[1] - 60], [25.0, cut[1] - 60], [25.9, 420], [27.4, 470], [28.6, 650], [31, 680]]),
      z: keys(lt, [[0, 1.0], [1.2, 1.7], [4.0, 1.75], [5.0, 1.12], [7.8, 1.14], [8.6, 1.8], [11.4, 1.85], [12.2, 1.45], [14.0, 1.5], [14.6, 1.75], [18.6, 1.8], [20.0, 1.05], [21.4, 1.35], [25.0, 1.42], [25.9, 1.16], [31, 1.22]]),
      rx: keys(lt, [[0, 6], [8, 3], [21.4, 6], [31, 2]]),
      ry: keys(lt, [[0, -5], [4, 4], [8, -3], [14, 3], [20, -4], [26, 2], [31, 4]]),
    });
    const c = cursorTrack(a, lt, [
      [0, () => [tr[0] + 120, tr[1] + 300]], [1.3, make], [1.9, make], [3.4, () => [tr[0] + 80, tr[1] + 420]],
      [8.2, () => [tr[0] + 80, tr[1] + 420]], [9.5, sub], [10.1, sub], [11.2, () => [sub()[0] + 140, sub()[1] + 110]],
      [15.6, hl], [16.5, hl], [17.6, () => { const h = all(); return [h[0] - 60, h[1] + 120]; }], [18.8, all], [19.3, all],
      [20.4, firstClip], [21.0, firstClip], [22.3, () => this.dragFrom], [22.6, () => this.dragFrom],
      [23.9, dragTo], [24.8, () => { const e = dragTo(); return [e[0] + 80, e[1] - 160]; }], [25.4, expBtn], [25.8, expBtn],
      [26.6, look], [27.0, look], [28.0, fit], [28.4, fit], [29.4, () => { const f = fit(); return [f[0] + 200, f[1] + 130]; }],
    ], [1.6, 9.95, 16.5, 19.2, 21.0, 22.6, 25.7, 27.0, 28.4]);
    ctx.cursor(c.p[0], c.p[1], 1, c.press);
    // Clicks heard (the score reads these); the elements above were pressed directly
    for (const t of [1.6, 9.95, 16.5, 19.2, 21.0, 25.7, 27.0, 28.4]) if (ctx.at(t)) ctx.cmd({ tick: true });
    for (const cap of this.caps) cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
    return busy;
  },
};
// The drag along the timeline: the end handle travels while held
const dragOffset = (lt) => (lt < 22.6 ? 0 : lt > 23.9 ? 1 : easeInOut(seg(lt, 22.6, 23.9)));

// ── Scene: search ─────────────────────────────────────────────────────────────────────────────
function searchHits() {
  if (!TOS) return { hits: [], total: 0 };
  const hits = [];
  TOS.en.lines.forEach((l, i) => {
    const j = l.text.toLowerCase().indexOf('robot');
    if (j >= 0) hits.push({ id: 1, title: 'Tears of Steel', language: 'en', start: l.start, end: l.end, text: l.text.replace(/\n/g, ' '), marks: [[j, j + 5]] });
  });
  const extra = [
    [16, 'Lab notes', 64000, 'The robot hand runs on the same code as the drone.'],
    [16, 'Lab notes', 132000, 'If the robot loses power, it keeps the last pose.'],
    [9, 'The city, from above', 18000, 'Every robot in the city answers to one tower.'],
    [12, 'The dragon’s cave', 402000, 'It moved like a robot, all joints and no grace.'],
  ];
  for (const [id, title, start, text] of extra) { const j = text.indexOf('robot'); hits.push({ id, title, language: 'en', start, end: start + 3000, text, marks: [[j, j + 5]] }); }
  return { hits, total: hits.length };
}
const search = {
  name: 'search', dur: 4.5,
  setup(layer) {
    this.app = new App('search', { search: searchHits() });
    this.cap = new Caption(layer, 'SEARCH', [['Find any line, *in any video.*', 1.0, 4.0]]);
  },
  init() { this.app.$('#place-library').click(); },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    const f = a.pt('#downloads-find-field', 0.3, 0.5);
    if (ctx.at(0.3)) ctx.cmd({ click: true });
    'robot'.split('').forEach((ch, i) => { if (ctx.at(0.45 + i * 0.09)) ctx.cmd({ type: ch }); });
    const res = a.pt('#downloads-lines', 0.4, 0.3);
    a.camera({ x: keys(lt, [[0, f[0]], [1.3, f[0]], [2.2, res[0] + 60], [4.5, res[0] + 80]]), y: keys(lt, [[0, f[1] + 40], [1.3, f[1] + 60], [2.2, res[1] + 60], [4.5, res[1] + 90]]),
      z: keys(lt, [[0, 2.6], [1.3, 2.3], [2.2, 1.6], [4.5, 1.55]]), rx: 4, ry: keys(lt, [[0, -5], [4.5, 5]]) });
    const c = cursorTrack(a, lt, [[0, () => [f[0] + 120, f[1] + 160]], [0.3, () => f], [1.4, () => f], [2.6, () => [res[0] + 300, res[1] + 260]]], [0.3]);
    ctx.cursor(c.p[0], c.p[1], 1, c.press);
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
  },
};

// ── Scene: copied link, from anywhere ─────────────────────────────────────────────────────────
const copied = {
  name: 'copied', dur: 4.8,
  setup(layer) {
    this.app = new App('copied', {});
    this.dim = el('div', 'dim', layer);
    Object.assign(this.dim.style, { position: 'absolute', inset: 0, zIndex: 34, background: 'radial-gradient(ellipse at 50% 45%, rgb(5 5 6 / 0.78), rgb(5 5 6 / 0.95))' });
    const KEYS = [['Ctrl', 230], ['Alt', 200], ['D', 140]];
    const gap = 90, total = KEYS.reduce((s, [, w]) => s + w, 0) + gap * 2;
    let x = 960 - total / 2;
    this.keys = KEYS.map(([k, w], i) => {
      const e = el('div', 'keycap', layer, `<span>${k}</span>`);
      e.dataset.x = x; e.dataset.w = w;
      x += w + gap;
      return e;
    });
    this.plus = [0, 1].map((i) => {
      const p = el('div', 'keyplus', layer, '+');
      const a = this.keys[i], b = this.keys[i + 1];
      p.dataset.x = (+a.dataset.x + +a.dataset.w + +b.dataset.x) / 2;
      return p;
    });
    this.cap = new Caption(layer, 'ANYWHERE IN WINDOWS', [['Copy a link anywhere.', 0.3, 2.0], ['Chaya *saves it.*', 2.5, 4.4]]);
    this.glow = new Glow(layer, 30);
  },
  frame(lt, ctx) {
    const a = this.app;
    a.show(1);
    const toastEl = a.$('.toast');
    const toast = toastEl ? a.pt(toastEl, 0.5, 0.5) : [1300, 900];
    a.camera({ x: keys(lt, [[0, 800], [2.0, 860], [2.9, toast[0] - 120], [4.8, toast[0] - 100]]), y: keys(lt, [[0, 420], [2.0, 460], [2.9, toast[1] - 70], [4.8, toast[1] - 60]]),
      z: keys(lt, [[0, 1.1], [2.0, 1.15], [2.9, 2.15], [4.8, 2.25]]), rx: keys(lt, [[0, 8], [4.8, 4]]), ry: keys(lt, [[0, -6], [4.8, 6]]) });
    if (ctx.at(1.55)) a.win.MOCK.emit('copied-link', { kind: 'saving', url: 'https://youtu.be/aqz-KE-bpKQ', title: 'Big Buck Bunny', choice: 'Best' });
    const inK = easeOut(seg(lt, 0.15, 0.75));
    const outK = 1 - easeIn(seg(lt, 1.9, 2.5));
    const press = seg(lt, 1.15, 1.3) - seg(lt, 1.65, 1.85);
    this.dim.style.opacity = Math.min(inK, outK) * 0.95 + 0;
    this.glow.clear();
    const y = 470;
    this.keys.forEach((k, i) => {
      const x = +k.dataset.x, w = +k.dataset.w;
      const o = inK * outK;
      const pk = clamp(press * 1.0 - i * 0.0);
      Object.assign(k.style, { left: x + 'px', top: y - 70 + 'px', width: w + 'px', opacity: o,
        transform: `translateY(${(1 - inK) * 30 + pk * 8 - (1 - outK) * 20}px)`, boxShadow: `0 ${14 - pk * 10}px 0 #1d1c1a, 0 0 ${70 * pk}px rgb(242 178 90 / ${0.7 * pk})`,
        borderColor: `rgb(242 178 90 / ${0.25 + 0.65 * pk})` });
      if (pk > 0) this.glow.pool(x + w / 2, y, 260, pk * 0.55 * o);
    });
    this.plus.forEach((p) => Object.assign(p.style, { left: +p.dataset.x - 20 + 'px', top: y - 40 + 'px', opacity: inK * outK }));
    const tp = a.toStage(toast);
    this.glow.pool(tp[0], tp[1], 420, 0.5 * Math.sin(Math.PI * seg(lt, 1.6, 3.4)));
    this.cap.draw(lt);
    edges(ctx, lt, this.dur, 0.3, 0.3);
  },
};

// ── Scene: the wall ───────────────────────────────────────────────────────────────────────────
const PLATES = ['home', 'card', 'browse', 'list', 'grid', 'transcript', 'subtitles', 'highlights', 'timeline', 'export', 'search', 'copied', 'account', 'twolang', 'clip', 'found'];
const wall = {
  name: 'wall', dur: 5,
  setup(layer) {
    this.box = el('div', 'wall', layer);
    this.imgs = [];
    for (let r = 0; r < 4; r++) for (let c = 0; c < 6; c++) {
      const im = el('img', 'plate', this.box);
      im.src = `/plates/${PLATES[(r * 6 + c + r * 3) % PLATES.length]}.png`;
      Object.assign(im.style, { left: c * 860 + (r % 2) * 300 + 'px', top: r * 560 + 'px' });
      this.imgs.push(im);
    }
    this.glow = new Glow(layer, 30);
  },
  frame(lt, ctx) {
    const k = lt / this.dur;
    this.box.style.transform = `translate(${960}px, ${540}px) perspective(2200px) rotateX(${lerp(28, 18, k)}deg) rotateZ(${lerp(-14, -9, k)}deg) scale(${lerp(0.62, 0.38, easeInOut(k))}) translate(${lerp(-2300, -2700, k)}px, ${lerp(-1250, -1150, k)}px)`;
    this.glow.clear();
    this.glow.pool(960, 540, 900, 0.25);
    ctx.fade(Math.max(1 - smooth(seg(lt, 0, 0.3)), easeIn(seg(lt, 4.3, 5))));
    return () => this.imgs.some((i) => !i.complete);
  },
};

// ── Scene: the title cards ────────────────────────────────────────────────────────────────────
const titles = {
  name: 'titles', dur: 7,
  setup(layer) {
    this.rib = new Ribbons(layer, 1);
    this.lines = [
      new Words('Save it.', { parent: layer, size: 124, weight: 600 }),
      new Words('Watch it.', { parent: layer, size: 124, weight: 600 }),
      new Words('Make it *yours.*', { parent: layer, size: 124, weight: 600 }),
    ];
  },
  frame(lt, ctx) {
    this.rib.draw(lt * 0.9 + 3, { k: easeOut(seg(lt, 0, 1.0)) * (1 - easeIn(seg(lt, 6.2, 7))), seed: 1.3, angle: lerp(-0.42, -0.3, lt / 7) });
    this.lines[0].draw(lt, 0.4, 2.0, { gap: 0.12 });
    this.lines[1].draw(lt, 2.4, 4.0, { gap: 0.12 });
    this.lines[2].draw(lt, 4.4, 6.4, { gap: 0.12 });
    ctx.fade(1 - smooth(seg(lt, 0, 0.3)));
  },
};

// ── Scene: the outro ──────────────────────────────────────────────────────────────────────────
const outro = {
  name: 'outro', dur: 6.5,
  setup(layer) {
    this.glow = new Glow(layer, 30);
    this.mark = new Mark(layer, 180, 'outro');
    this.word = new Words('Chaya', { parent: layer, x: 960, y: 640, size: 120, weight: 600 });
    this.sub = new Words('Save anything you watch. Keep it on your PC.', { parent: layer, x: 960, y: 742, size: 36, weight: 400, font: 'ui', cls: 'words muted' });
    this.tag = new Words('FOR WINDOWS', { parent: layer, x: 960, y: 812, size: 18, weight: 500, font: 'mono', cls: 'words eyebrow' });
    this.credit = new Words('Films: Tears of Steel, Sintel © Blender Foundation, CC BY 3.0', { parent: layer, x: 960, y: 1030, size: 15, weight: 400, font: 'ui', cls: 'words muted' });
  },
  frame(lt, ctx) {
    const g = this.glow; g.clear();
    const cx = 960, cy = 420;
    const ly = this.mark.lineY(cy);
    const p = easeInOut(seg(lt, 0.4, 2.0));
    this.mark.pose(lt < 2.0 ? target('saving', p, lt) : REST);
    const appear = easeOut(seg(lt, 0.0, 0.9));
    const out = 1 - easeIn(seg(lt, 5.6, 6.4));
    this.mark.place(cx, cy, 0.94 + 0.06 * appear, appear * out, (1 - appear) * 10);
    const reach = easeOut5(seg(lt, 1.6, 3.2));
    g.line(cx - 900 * reach, cx + 900 * reach, ly, 0.5 * reach * out, { halo: 40, core: 1.6 });
    g.pool(cx, cy, 420, 0.45 * appear * out);
    this.word.draw(lt, 1.2, 5.6, { dur: 0.9, out: 0.6 });
    this.sub.draw(lt, 1.9, 5.6, { gap: 0.05, out: 0.6 });
    this.tag.draw(lt, 2.6, 5.6, { out: 0.6 });
    this.credit.draw(lt, 2.8, 5.6, { gap: 0.01, out: 0.6, blur: 4, rise: 4 });
    ctx.fade(Math.max(1 - smooth(seg(lt, 0, 0.4)), easeIn(seg(lt, 6.0, 6.5))));
  },
};

export const scenes = [intro, paste, sites, account, browse, downloads, grid, player, search, copied, wall, titles, outro];
export { dragOffset };

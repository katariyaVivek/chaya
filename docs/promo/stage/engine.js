// The stage's machinery: time helpers, app iframes with a camera, the cursor, kinetic type.
export const W = 1920, H = 1080, FPS = 30;
export const clamp = (x, a = 0, b = 1) => Math.min(b, Math.max(a, x));
export const lerp = (a, b, t) => a + (b - a) * t;
export const seg = (t, a, b) => clamp((t - a) / (b - a));
export const easeOut = (t) => 1 - Math.pow(1 - clamp(t), 3);
export const easeOut5 = (t) => 1 - Math.pow(1 - clamp(t), 5);
export const easeIn = (t) => Math.pow(clamp(t), 3);
export const easeInOut = (t) => { t = clamp(t); return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2; };
export const expoOut = (t) => (t >= 1 ? 1 : 1 - Math.pow(2, -10 * clamp(t)));
export const smooth = (t) => { t = clamp(t); return t * t * (3 - 2 * t); };

/** Keyframes [[t, value(s)], ...] eased between with `ease` (per segment ease may be given as 3rd item). */
export function keys(t, frames, ease = easeInOut) {
  if (t <= frames[0][0]) return frames[0][1];
  for (let i = 1; i < frames.length; i++) {
    const [t1, v1, e] = frames[i];
    const [t0, v0] = frames[i - 1];
    if (t <= t1) {
      const k = (e || ease)((t - t0) / (t1 - t0));
      return Array.isArray(v0) ? v0.map((x, j) => lerp(x, v1[j], k)) : lerp(v0, v1, k);
    }
  }
  return frames[frames.length - 1][1];
}

export const root = document.getElementById('stage');
export function el(tag, cls, parent = root, html) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (html != null) e.innerHTML = html;
  parent.append(e);
  return e;
}

// ── Apps ──────────────────────────────────────────────────────────────────────────────────────
window.__SCENES__ = {};
export const apps = [];

export class App {
  constructor(name, cfg = {}, { w = 1600, h = 1000, radius = 18 } = {}) {
    window.__SCENES__[name] = cfg;
    this.name = name; this.w = w; this.h = h;
    this.wrap = el('div', 'app-wrap');
    Object.assign(this.wrap.style, { width: w + 'px', height: h + 'px', borderRadius: radius + 'px' });
    this.frame = el('iframe', 'app-frame', this.wrap);
    this.frame.width = w; this.frame.height = h;
    this.frame.src = `/app/index.html?scene=${name}`;
    this.ready = new Promise((r) => this.frame.addEventListener('load', r, { once: true }));
    this.m = new DOMMatrix();
    this.hide();
    apps.push(this);
  }
  get win() { return this.frame.contentWindow; }
  get doc() { return this.frame.contentDocument; }
  $(sel) { return this.doc.querySelector(sel); }
  $$(sel) { return [...this.doc.querySelectorAll(sel)]; }
  /** A point of element `sel` in the app's own coordinates (ax, ay: where across it, 0..1). */
  pt(sel, ax = 0.5, ay = 0.5) {
    const e = typeof sel === 'string' ? this.$(sel) : sel;
    if (!e) return [this.w / 2, this.h / 2];
    const r = e.getBoundingClientRect();
    return [r.left + r.width * ax, r.top + r.height * ay];
  }
  rect(sel) { const e = typeof sel === 'string' ? this.$(sel) : sel; return e ? e.getBoundingClientRect() : null; }
  /** Looks at app point (x, y) from the stage's middle (plus ox, oy), zoomed z, tilted rx/ry degrees. */
  camera({ x = this.w / 2, y = this.h / 2, z = 1, rx = 0, ry = 0, rz = 0, ox = 0, oy = 0, persp = 2400 } = {}) {
    if (window.FLAT) { x = this.w / 2; y = this.h / 2; z = H / this.h; rx = ry = rz = ox = oy = 0; }
    let m = new DOMMatrix().translate(W / 2 + ox, H / 2 + oy);
    const p = new DOMMatrix(); p.m34 = -1 / persp;
    m = m.multiply(p).rotate(rx, ry, rz).scale(z, z).translate(-x, -y);
    this.m = m;
    this.wrap.style.transform = m.toString();
  }
  /** App point to stage point. */
  toStage([x, y]) { const q = this.m.transformPoint(new DOMPoint(x, y, 0, 1)); return [q.x / q.w, q.y / q.w]; }
  show(o = 1) { this.wrap.style.display = o > 0 ? 'block' : 'none'; this.wrap.style.opacity = o; }
  hide() { this.wrap.style.display = 'none'; }
}

/** Steps every CSS and Web animation in `doc` by dt ms, so the app's own motion follows the stage's clock. */
export function stepAnimations(doc, dt) {
  for (const a of doc.getAnimations()) {
    if (a.__v === undefined) { a.__v = 0; try { a.pause(); } catch {} }
    a.__v += dt;
    const end = a.effect?.getComputedTiming().endTime;
    if (Number.isFinite(end) && a.__v >= end) { if (!a.__done) { a.__done = true; try { a.finish(); } catch {} } }
    else try { a.currentTime = a.__v; } catch {}
  }
}

// ── Cursor ────────────────────────────────────────────────────────────────────────────────────
export const cursor = el('div', 'cursor', root,
  `<svg width="34" height="34" viewBox="0 0 24 24"><path d="M5.5 3.2 L5.5 19.6 L9.6 15.6 L12.4 21.6 L15.2 20.4 L12.5 14.5 L18.3 14.5 Z" fill="#fff" stroke="#111" stroke-width="1.3" stroke-linejoin="round"/></svg><div class="cursor-ring"></div>`);
export function drawCursor(x, y, visible = 1, press = 0) {
  cursor.style.display = visible > 0 ? 'block' : 'none';
  cursor.style.opacity = visible;
  cursor.style.transform = `translate(${x - 8}px, ${y - 4}px) scale(${1 - 0.12 * press})`;
  const ring = cursor.querySelector('.cursor-ring');
  ring.style.opacity = press > 0 ? (1 - press) * 0.9 : 0;
  ring.style.transform = `translate(-50%,-50%) scale(${0.4 + press * 1.4})`;
}

// ── Kinetic type ─────────────────────────────────────────────────────────────────────────────
/** A line of words that rise out of a blur one after another. */
export class Words {
  constructor(text, { cls = 'words', parent = root, x = W / 2, y = H / 2, align = 'center', size = 64, weight = 600, font = 'display' } = {}) {
    this.box = el('div', cls + ' font-' + font, parent);
    Object.assign(this.box.style, { left: x + 'px', top: y + 'px', fontSize: size + 'px', fontWeight: weight, textAlign: align });
    this.box.style.transform = align === 'center' ? 'translate(-50%,-50%)' : align === 'right' ? 'translate(-100%,-50%)' : 'translate(0,-50%)';
    this.words = [];
    let em = false;
    text.split(/( +|\n)/).forEach((w) => {
      if (w === '\n') {
        this.box.append(document.createElement('br'));
        return;
      }
      if (/^ +$/.test(w) || w === '') {
        if (w) this.box.append(document.createTextNode(' '));
        return;
      }
      const s = document.createElement('span');
      const starts = w.startsWith('*'), ends = w.endsWith('*');
      const word = w.replace(/\*/g, '');
      if (starts) em = true;
      s.innerHTML = em ? `<em>${word}</em>` : word;
      if (ends) em = false;
      this.box.append(s); this.words.push(s);
    });
    this.box.style.display = 'none';
  }
  /** In from t0 a word every `gap` s, each over `dur`; out from t1 over `out`. */
  draw(t, t0, t1, { gap = 0.07, dur = 0.6, out = 0.4, rise = 18, blur = 14 } = {}) {
    if (t < t0 - 0.01 || t > t1 + out) { this.box.style.display = 'none'; return; }
    this.box.style.display = 'block';
    const o = 1 - easeIn(seg(t, t1, t1 + out));
    this.words.forEach((s, i) => {
      const k = easeOut(seg(t, t0 + i * gap, t0 + i * gap + dur));
      s.style.opacity = k * o;
      s.style.filter = `blur(${(1 - k) * blur + (1 - o) * 8}px)`;
      s.style.transform = `translateY(${(1 - k) * rise - (1 - o) * 6}px)`;
    });
  }
}

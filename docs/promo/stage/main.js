import { apps, stepAnimations, drawCursor, el } from './engine.js';
import { scenes as all } from './scenes.js';

const params = new URLSearchParams(location.search);
const only = params.get('only')?.split(',');
window.FLAT = params.has('flat');
if (window.FLAT) document.getElementById('stage').classList.add('flat');
const scenes = only ? all.filter((s) => only.includes(s.name)) : all;
let t0 = 0;
for (const s of scenes) { s.start = t0; t0 += s.dur; }
for (const s of scenes) { s.layer = el('div', 'layer'); s.layer.style.display = 'none'; s.setup?.(s.layer); }

let last = 0;
let busy = [];
const fade = el('div', 'fade');
window.stage = {
  ready: (async () => {
    await document.fonts.ready;
    await Promise.all(apps.map((a) => a.ready));
    await Promise.all(scenes.map((s) => s.init?.()));
  })(),
  duration: t0,
  pending: () => busy.some((f) => { try { return f(); } catch { return false; } }),
  scenes: scenes.map((s) => ({ name: s.name, start: s.start, dur: s.dur })),
  /** Draws time t (seconds); answers the native input the renderer should send. */
  async frame(t) {
    const dt = Math.max(0, (t - last) * 1000);
    last = t;
    const cmds = [];
    let cursorDrawn = false;
    const ctx = {
      cursor(x, y, vis = 1, press = 0) { drawCursor(x, y, vis, press); cursorDrawn = vis > 0; cmds.push({ move: [x, y] }); },
      cmd(c) { cmds.push(c); },
      fade(o) { if (!window.FLAT) fade.style.opacity = Math.max(+fade.style.opacity || 0, o); },
    };
    fade.style.opacity = 0;
    for (const a of apps) a.hide();
    const waits = [];
    for (const s of scenes) {
      const lt = t - s.start;
      const on = lt >= -(s.pre ?? 0) && lt < s.dur + (s.post ?? 0);
      s.layer.style.display = on ? 'block' : 'none';
      if (on) {
        const prev = s.__prev ?? -Infinity;
        ctx.at = (x) => prev < x && lt >= x;
        const w = s.frame(lt, ctx);
        if (w) waits.push(w);
        s.__prev = lt;
      }
    }
    if (!cursorDrawn) drawCursor(-100, -100, 0);
    for (const a of apps) { try { stepAnimations(a.doc, dt); const f = a.doc.getElementById('fakepage'); if (f?.contentDocument) stepAnimations(f.contentDocument, dt); } catch {} }
    stepAnimations(document, dt);
    busy = waits;
    return cmds;
  },
};

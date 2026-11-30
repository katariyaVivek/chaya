/*
 * Chaya's website: the newest release of each app, the button for the visitor's own system, and the stage's demo.
 *
 * The page works with no script at all: its links name the newest releases when the page was last published, and
 * Android's always fetches the newest APK. With a script, the versions, sizes and Windows installer come from GitHub's
 * list of releases, and the mark in the stage follows the demo download as it does in the app.
 */

import { mountMark } from './chaya-mark.js';
import { newest, readableSize } from './releases.js';

const REPO = 'katariyaVivek/chaya';
const CACHE_KEY = 'chaya-releases';
const CACHE_FOR = 10 * 60 * 1000;

const reduced = () => matchMedia('(prefers-reduced-motion: reduce)').matches;
const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];

/* ---------- The newest release of each app ---------- */

function readCache() {
  try {
    const saved = JSON.parse(sessionStorage.getItem(CACHE_KEY) || 'null');
    return saved && Date.now() - saved.at < CACHE_FOR ? saved.data : null;
  } catch {
    return null;
  }
}

function writeCache(data) {
  try {
    sessionStorage.setItem(CACHE_KEY, JSON.stringify({ at: Date.now(), data }));
  } catch {
    /* private windows may refuse; the page works without it */
  }
}

async function releases() {
  const cached = readCache();
  if (cached) return cached;
  const response = await fetch(`https://api.github.com/repos/${REPO}/releases?per_page=40`, {
    headers: { Accept: 'application/vnd.github+json' },
  });
  if (!response.ok) throw new Error(`GitHub answered ${response.status}`);
  const data = newest(await response.json());
  writeCache(data);
  return data;
}

function show(os, release) {
  if (!release) return;
  for (const el of $$(`[data-ver="${os}"]`)) el.textContent = release.version;
  for (const el of $$(`[data-get="${os}"]`)) el.href = release.url;
  for (const el of $$(`[data-notes="${os}"]`)) el.href = release.notes;
  for (const el of $$(`[data-size="${os}"]`)) el.textContent = readableSize(release.size);
}

/* ---------- The hero's button: the visitor's own system first ---------- */

function system() {
  const ua = navigator.userAgent || '';
  if (/Android/i.test(ua)) return 'android';
  if (/Windows NT/i.test(ua)) return 'windows';
  return null;
}

function heroFor(os) {
  const primary = document.querySelector('[data-hero="primary"]');
  const secondary = document.querySelector('[data-hero="secondary"]');
  const get = document.querySelector(`[data-get="${os}"]`);
  if (!primary || !get) return;
  const other = os === 'android' ? 'windows' : 'android';
  const sync = () => {
    primary.href = get.href;
    const version = document.querySelector(`[data-ver="${os}"]`)?.textContent;
    primary.querySelector('[data-hero="label"]').textContent = `Download for ${os === 'android' ? 'Android' : 'Windows'}`;
    let small = primary.querySelector('small');
    if (!small) primary.append((small = document.createElement('small')));
    small.textContent = version || '';
  };
  sync();
  secondary.href = `#${other}`;
  secondary.textContent = `Also on ${other === 'android' ? 'Android' : 'Windows'}`;
  return sync;
}

/* ---------- Reveal on scroll ---------- */

function reveal() {
  const items = $$('[data-reveal]');
  if (!('IntersectionObserver' in window)) return items.forEach((el) => el.classList.add('is-in'));
  const seen = new IntersectionObserver(
    (entries) => {
      for (const e of entries) {
        if (!e.isIntersecting) continue;
        e.target.classList.add('is-in');
        seen.unobserve(e.target);
      }
    },
    { rootMargin: '0px 0px -8% 0px', threshold: 0.08 },
  );
  items.forEach((el) => seen.observe(el));
}

/* ---------- The stage: a download from Save to Saved, and the mark following it ---------- */

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const easeInOut = (k) => (k < 0.5 ? 2 * k * k : 1 - Math.pow(-2 * k + 2, 2) / 2);

function stageDemo() {
  const stage = document.querySelector('.stage');
  const button = stage?.querySelector('[data-demo="button"]');
  if (!stage || !button) return;
  const label = button.querySelector('[data-demo="label"]');
  const arc = button.querySelector('[data-demo="arc"]');
  const pct = button.querySelector('[data-demo="pct"]');
  const rows = stage.querySelector('[data-demo="rows"]');
  const other = rows.querySelector('.row .row__bar i');
  const otherPct = rows.querySelector('.row .row__state');
  const sun = stage.querySelector(':scope > .mark');
  const mark = sun ? mountMark(sun, { blink: true }) : null;
  let saved = 0;
  let visible = false;
  let wakeUp = null;

  new IntersectionObserver(([e]) => {
    visible = e.isIntersecting;
    if (visible && wakeUp) wakeUp();
  }).observe(stage);

  const whenVisible = () => (visible && !document.hidden ? Promise.resolve() : new Promise((r) => (wakeUp = r)));
  document.addEventListener('visibilitychange', () => !document.hidden && visible && wakeUp?.());

  const state = (s) => (button.dataset.state = s);
  const progress = (p) => {
    arc.style.strokeDashoffset = String(100 - 100 * p);
    pct.textContent = `${Math.min(99, Math.floor(p * 100))}%`;
  };

  function tween(ms, step) {
    return new Promise((done) => {
      const t0 = performance.now();
      const frame = (t) => {
        const k = Math.min(1, (t - t0) / ms);
        step(k);
        if (k < 1) requestAnimationFrame(frame);
        else done();
      };
      requestAnimationFrame(frame);
    });
  }

  async function once() {
    state('idle');
    label.textContent = 'Save';
    progress(0);
    await sleep(1400);
    await whenVisible();

    state('progress');
    const start = parseFloat(other.style.width) || 64;
    await tween(3800, (k) => {
      const p = easeInOut(k);
      progress(p);
      mark?.set({ mode: 'saving', p, saved });
      const o = Math.min(100, start + k * 18);
      other.style.width = `${o}%`;
      otherPct.textContent = `${Math.floor(o)}%`;
    });
    state('done');
    saved += 1;
    mark?.set({ mode: 'idle', p: 1, saved });
    await sleep(900);

    state('saved');
    label.textContent = 'Saved';
    const row = document.createElement('div');
    row.className = 'row row--new';
    row.innerHTML =
      '<span class="row__pic pic-a"></span><div><div class="row__name">Golden hour in Lisbon, a slow walk by the river</div>' +
      '<div class="row__meta">Saved · 1080p · 412 MB</div></div><span class="row__state">Open</span>';
    rows.querySelector('.rows__head').after(row);
    await sleep(3200);
    row.remove();
    other.style.width = `${start}%`;
    otherPct.textContent = `${Math.floor(start)}%`;
  }

  (async () => {
    // With reduced motion the stage stands still, as the app's mark does: nothing here is information
    while (!reduced()) {
      await whenVisible();
      await once();
    }
  })();
}

/* ---------- Start ---------- */

const os = system();
const syncHero = os ? heroFor(os) : null;

releases()
  .then((latest) => {
    show('android', latest.android);
    show('windows', latest.windows);
    syncHero?.();
  })
  .catch(() => {
    /* GitHub unreachable or rate-limited: the links already on the page name the newest release when it was published */
  });

reveal();

const heroMark = document.querySelector('h1 .mark');
if (heroMark) mountMark(heroMark, { blink: true });

stageDemo();

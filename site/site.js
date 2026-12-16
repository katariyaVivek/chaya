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
    if (!small) {
      small = document.createElement('small');
      primary.append(small);
    }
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
  if (!('IntersectionObserver' in window)) {
    for (const el of items) el.classList.add('is-in');
    return;
  }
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
  for (const el of items) seen.observe(el);
}

/* ---------- The stage: the window saves a video, then the phone does, and the mark follows each ---------- */

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const easeInOut = (k) => (k < 0.5 ? 2 * k * k : 1 - Math.pow(-2 * k + 2, 2) / 2);
const CHECK = '<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.8" stroke-linecap="round" stroke-linejoin="round"><path d="m5 12.5 4.5 4.5L19 7.5"/></svg>';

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

/** The window's Save: a pill, a ring counting up, a check, Saved, and the new row in Downloads. */
function windowDemo(stage) {
  const win = stage.querySelector('.win');
  const button = win?.querySelector('[data-demo="button"]');
  if (!button) return null;
  const label = button.querySelector('[data-demo="label"]');
  const arc = button.querySelector('[data-demo="arc"]');
  const pct = button.querySelector('[data-demo="pct"]');
  const rows = win.querySelector('[data-demo="rows"]');
  const other = rows.querySelector('.row .row__bar i');
  const otherPct = rows.querySelector('.row .row__state');
  const start = parseFloat(other.style.width) || 64;
  let added = null;

  const state = (s) => (button.dataset.state = s);
  const progress = (p) => {
    arc.style.strokeDashoffset = String(100 - 100 * p);
    pct.textContent = `${Math.min(99, Math.floor(p * 100))}%`;
  };

  return {
    // Hidden at a phone's width, where the stage shows the phone alone
    get shown() {
      return getComputedStyle(win).display !== 'none';
    },
    async save(onProgress) {
      state('progress');
      await tween(3800, (k) => {
        const p = easeInOut(k);
        progress(p);
        onProgress(p);
        const o = Math.min(100, start + k * 18);
        other.style.width = `${o}%`;
        otherPct.textContent = `${Math.floor(o)}%`;
      });
      state('done');
    },
    saved() {
      state('saved');
      label.textContent = 'Saved';
      added = document.createElement('div');
      added.className = 'row row--new';
      added.innerHTML =
        '<span class="row__pic pic-a"></span><div><div class="row__name">Golden hour in Lisbon, a slow walk by the river</div>' +
        '<div class="row__meta">Saved · 1080p · 412 MB</div></div><span class="row__state">Open</span>';
      rows.querySelector('.rows__head').after(added);
    },
    reset() {
      added?.remove();
      added = null;
      state('idle');
      label.textContent = 'Save';
      progress(0);
      other.style.width = `${start}%`;
      otherPct.textContent = `${Math.floor(start)}%`;
    },
  };
}

/** The phone's: the sheet of what the page holds comes up, Download is tapped, the line fills, Saved, the sheet goes. */
function phoneDemo(stage) {
  const sheet = stage.querySelector('[data-phone="sheet"]');
  const button = sheet?.querySelector('[data-phone="button"]');
  if (!button) return null;
  const label = button.querySelector('[data-phone="label"]');
  const line = button.querySelector('[data-phone="line"]');
  const meta = sheet.querySelector('[data-phone="meta"]');
  const size = 38;

  const state = (s) => (button.dataset.state = s);
  return {
    async open() {
      sheet.dataset.open = 'true';
      await sleep(900);
    },
    async save(onProgress) {
      button.classList.add('is-pressed');
      await sleep(160);
      button.classList.remove('is-pressed');
      state('progress');
      await tween(3400, (k) => {
        const p = easeInOut(k);
        const shown = Math.min(99, Math.floor(p * 100));
        line.style.width = `${p * 100}%`;
        label.textContent = `${shown}%`;
        meta.textContent = `${Math.round(p * size)} / ${size} MB`;
        onProgress(p);
      });
      state('saved');
      label.innerHTML = `${CHECK}Saved to Movies`;
      meta.textContent = `1080p · ${size} MB`;
    },
    async close() {
      sheet.dataset.open = 'false';
      await sleep(450);
    },
    reset() {
      state('idle');
      label.textContent = 'Download';
      line.style.width = '0';
      meta.textContent = `1080p · ${size} MB`;
    },
  };
}

function stageDemo() {
  const stage = document.querySelector('.stage');
  if (!stage) return;
  const win = windowDemo(stage);
  const phone = phoneDemo(stage);
  const sun = stage.querySelector(':scope > .mark');
  const mark = sun ? mountMark(sun, { blink: true }) : null;
  let saved = 0;
  let visible = false;
  let wakeUp = null;

  new IntersectionObserver(([e]) => {
    visible = e.isIntersecting;
    if (visible && wakeUp) wakeUp();
  }).observe(stage);
  document.addEventListener('visibilitychange', () => !document.hidden && visible && wakeUp?.());
  const whenVisible = () => (visible && !document.hidden ? Promise.resolve() : new Promise((r) => (wakeUp = r)));

  // The mark follows whichever download is going, and settles when it is saved
  const follow = (p) => mark?.set({ mode: 'saving', p, saved });
  const settle = () => mark?.set({ mode: 'idle', p: 1, saved: ++saved });

  async function once() {
    if (win?.shown) {
      await sleep(1200);
      await whenVisible();
      await win.save(follow);
      settle();
      await sleep(900);
      win.saved();
      await sleep(1200);
    }
    if (phone) {
      await whenVisible();
      await phone.open();
      await phone.save(follow);
      settle();
      await sleep(2200);
      await phone.close();
      phone.reset();
    }
    await sleep(win?.shown ? 1600 : 900);
    win?.reset();
  }

  (async () => {
    // With reduced motion the stage stands still, as the app's mark does: nothing here is information
    if (reduced()) return;
    phone?.reset();
    if (phone) await phone.close();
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

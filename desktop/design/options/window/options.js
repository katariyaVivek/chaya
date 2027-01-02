/*
 * Chaya for Windows — Interactive Window Frame Options Explorer
 * Uses desktop/design/chaya-mark.js and desktop/design/chaya-motion.js directly.
 */
import { markMarkup, mountMark } from '../../chaya-mark.js';
import { setTheme, setMotion } from '../../chaya-motion.js';

const TABS = [
  {
    id: 'yt',
    title: 'Monsoon Over the Western Ghats | 4K',
    shortTitle: 'Monsoon Over the Western Ghats',
    url: 'youtube.com/watch?v=wg-monsoon-4k',
    host: 'youtube.com',
    isLive: false,
    foundLabel: '3 videos',
    blocked: 14,
    kind: 'youtube',
  },
  {
    id: 'nhk',
    title: 'NHK World — Tokyo Live Camera',
    shortTitle: 'NHK World — Tokyo Live',
    url: 'nhk.or.jp/nhkworld/live',
    host: 'nhk.or.jp',
    isLive: true,
    foundLabel: 'Live stream',
    blocked: 3,
    kind: 'live',
  },
  {
    id: 'bc',
    title: 'Monsoon Tapes — Pune Rooftop Sessions',
    shortTitle: 'Monsoon Tapes (Bandcamp)',
    url: 'punesessions.bandcamp.com/album/monsoon-tapes',
    host: 'punesessions.bandcamp.com',
    isLive: false,
    foundLabel: '7 tracks',
    blocked: 1,
    kind: 'bandcamp',
  },
  {
    id: 'vimeo',
    title: 'Making Clay Lamps in Kumhar Gram',
    shortTitle: 'Making Clay Lamps',
    url: 'vimeo.com/918472610',
    host: 'vimeo.com',
    isLive: false,
    foundLabel: '1 video',
    blocked: 4,
    kind: 'vimeo',
  },
];

const OPTION_META = {
  a: {
    name: 'Option A · Single Horizon',
    tag: '1 PR · Evolutionary',
    feel: 'The sidebar and top bar dissolve into one continuous warm-glass L-frame around a recessed page, with draggable seams so nothing feels bolted shut.',
    motionStats: 'Home → Browse: sidebar slides 232px → 56px (220ms, ~13 rAF WebView2 steps unless pinned; 0ms in reduced motion).',
  },
  b: {
    name: 'Option B · One Ribbon',
    tag: '2 PRs · Recommended',
    feel: 'Sidebar, tabs, and address bar fuse into a single 48px top ribbon that reshapes itself for Home, Browsing, and Library—zero left rail and zero double header.',
    motionStats: 'Home → Browse: 0 WebView2 reflows (mounts once at y=48px). Panel open/close: 220ms glide (~13 rAF steps; 0ms in reduced motion).',
  },
  c: {
    name: 'Option C · Quiet Stage',
    tag: '2–3 PRs · Bold',
    feel: 'The frame recedes into a 40px whisper bar where the active tab is the address field—giving 96% of the window to the page—while Home and Library float a bottom Place Dock.',
    motionStats: 'Home → Browse: 0 WebView2 reflows (bottom dock glides out in HTML; WebView2 mounts once at y=40px). Panel open/close: 220ms glide.',
  },
};

const state = {
  option: 'a',
  screen: 'browsing', // home | browsing | panel | library | motion
  panel: 'media',     // media | live | shield | settings
  theme: 'day',       // day | night
  size: '1920',       // 1920 | 1100
  motion: 'full',     // full | reduce
  text: '100',        // 100 | 200
  activeTabId: 'yt',
  sidePinned: false,
  sideWidthA: 232,
  sheetWidthA: 360,
  motionPhase: 'home', // home | browsing (for motion screen)
  motionLoop: false,
  capture: false,
};

let motionTimer = null;
let mountedMarks = [];

function parseQuery() {
  const q = new URLSearchParams(location.search);
  if (['a', 'b', 'c'].includes(q.get('option'))) state.option = q.get('option');
  if (['home', 'browsing', 'panel', 'library', 'motion'].includes(q.get('screen'))) state.screen = q.get('screen');
  if (['media', 'live', 'shield', 'settings'].includes(q.get('panel'))) state.panel = q.get('panel');
  if (['day', 'night'].includes(q.get('theme'))) state.theme = q.get('theme');
  if (['1920', '1100'].includes(q.get('size'))) state.size = q.get('size');
  if (['full', 'reduce'].includes(q.get('motion'))) state.motion = q.get('motion');
  if (['100', '200'].includes(q.get('text'))) state.text = q.get('text');
  if (q.get('tab') && TABS.some((t) => t.id === q.get('tab'))) state.activeTabId = q.get('tab');
  if (q.get('capture') === '1') state.capture = true;
}

function syncQuery() {
  if (state.capture) return;
  const q = new URLSearchParams();
  q.set('option', state.option);
  q.set('screen', state.screen);
  if (state.screen === 'panel') q.set('panel', state.panel);
  q.set('theme', state.theme);
  q.set('size', state.size);
  if (state.motion === 'reduce') q.set('motion', 'reduce');
  if (state.text === '200') q.set('text', '200');
  history.replaceState(null, '', `?${q.toString()}`);
}

function currentTab() {
  return TABS.find((t) => t.id === state.activeTabId) || TABS[0];
}

function effectiveView() {
  if (state.screen === 'motion') return state.motionPhase;
  if (state.screen === 'panel') return 'browsing';
  return state.screen;
}

function isPanelVisible() {
  return state.screen === 'panel';
}

/* ── Rich SVG Artwork Helpers (No external URLs, realistic visual warmth) ─────────────── */

function landscapeArt(variant = 'ghats') {
  if (variant === 'live') {
    return `<svg class="web-player__art" viewBox="0 0 800 450" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <defs>
        <linearGradient id="sky-live" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#111927"/><stop offset="65%" stop-color="#223047"/><stop offset="100%" stop-color="#38323e"/></linearGradient>
        <radialGradient id="glow-live" cx="68%" cy="62%" r="40%"><stop offset="0%" stop-color="#f2b25a" stop-opacity="0.55"/><stop offset="100%" stop-color="#f2b25a" stop-opacity="0"/></radialGradient>
      </defs>
      <rect width="800" height="450" fill="url(#sky-live)"/>
      <rect width="800" height="450" fill="url(#glow-live)"/>
      <g fill="#0e141f">
        <rect x="40" y="190" width="70" height="260"/><rect x="130" y="150" width="90" height="300"/>
        <rect x="240" y="210" width="60" height="240"/><rect x="330" y="120" width="110" height="330"/>
        <rect x="470" y="170" width="85" height="280"/><rect x="590" y="140" width="105" height="310"/>
        <rect x="710" y="200" width="70" height="250"/>
      </g>
      <g fill="#f2b25a" opacity="0.65">
        <rect x="150" y="175" width="14" height="8"/><rect x="176" y="175" width="14" height="8"/><rect x="150" y="200" width="14" height="8"/>
        <rect x="355" y="150" width="18" height="8"/><rect x="385" y="150" width="18" height="8"/><rect x="355" y="178" width="18" height="8"/>
        <rect x="612" y="168" width="16" height="8"/><rect x="640" y="192" width="16" height="8"/>
      </g>
      <text x="24" y="38" fill="#ffffff" font-family="Geist Mono, monospace" font-size="14" opacity="0.88">LIVE · TOKYO SHIBUYA CAM 02 · 21:08 JST</text>
    </svg>`;
  }
  if (variant === 'clay') {
    return `<svg class="web-player__art" viewBox="0 0 800 450" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <defs>
        <radialGradient id="kiln" cx="52%" cy="46%" r="55%"><stop offset="0%" stop-color="#f2b25a" stop-opacity="0.72"/><stop offset="55%" stop-color="#8f5b1e" stop-opacity="0.45"/><stop offset="100%" stop-color="#19130f"/></radialGradient>
      </defs>
      <rect width="800" height="450" fill="#181310"/>
      <rect width="800" height="450" fill="url(#kiln)"/>
      <ellipse cx="400" cy="315" rx="220" ry="42" fill="#2c211a"/>
      <path d="M295 295 C305 230 345 190 400 190 C455 190 495 230 505 295 Z" fill="#b9792f" opacity="0.88"/>
      <ellipse cx="400" cy="212" rx="54" ry="14" fill="#5e3a16"/>
    </svg>`;
  }
  return `<svg class="web-player__art" viewBox="0 0 800 450" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
    <defs>
      <linearGradient id="sky-g" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#1a2630"/><stop offset="55%" stop-color="#3a4c52"/><stop offset="100%" stop-color="#6b685a"/></linearGradient>
      <radialGradient id="sun-g" cx="70%" cy="32%" r="36%"><stop offset="0%" stop-color="#f2b25a" stop-opacity="0.78"/><stop offset="100%" stop-color="#f2b25a" stop-opacity="0"/></radialGradient>
    </defs>
    <rect width="800" height="450" fill="url(#sky-g)"/>
    <rect width="800" height="450" fill="url(#sun-g)"/>
    <path d="M0 320 Q160 220 330 275 T660 235 L800 260 L800 450 L0 450 Z" fill="#233136" opacity="0.85"/>
    <path d="M0 365 Q220 275 430 330 T800 300 L800 450 L0 450 Z" fill="#141c1f"/>
    <path d="M0 400 Q260 355 520 390 T800 375 L800 450 L0 450 Z" fill="#0d1113"/>
  </svg>`;
}

function tileArt(hue) {
  const palettes = {
    amber: ['#2c251c', '#b9792f', '#f2b25a'],
    slate: ['#18222c', '#3d5866', '#8db1bd'],
    moss: ['#19251e', '#3c614c', '#8ab397'],
    dusk: ['#231d29', '#614a5c', '#d49a73'],
  };
  const [a, b, c] = palettes[hue] || palettes.amber;
  return `<svg width="100%" height="100%" viewBox="0 0 320 180" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
    <defs><linearGradient id="t-${hue}" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="${a}"/><stop offset="65%" stop-color="${b}"/><stop offset="100%" stop-color="${c}"/></linearGradient></defs>
    <rect width="320" height="180" fill="url(#t-${hue})"/>
    <circle cx="240" cy="54" r="34" fill="${c}" opacity="0.28"/>
    <path d="M0 140 Q95 96 190 128 T320 110 L320 180 L0 180 Z" fill="${a}" opacity="0.65"/>
  </svg>`;
}

/* ── Shared Content Renderers ─────────────────────────────────────────────────────────── */

function renderCaptions() {
  return `<div class="caption" aria-label="Window controls">
    <button class="caption__btn" type="button" aria-label="Minimize" title="Minimize"><svg viewBox="0 0 10 10" aria-hidden="true"><path d="M0 5.5h10"/></svg></button>
    <button class="caption__btn" type="button" aria-label="Maximize" title="Maximize"><svg viewBox="0 0 10 10" aria-hidden="true"><rect x="0.5" y="0.5" width="9" height="9"/></svg></button>
    <button class="caption__btn caption__btn--close" type="button" aria-label="Close" title="Close"><svg viewBox="0 0 10 10" aria-hidden="true"><path d="M0.5 0.5l9 9M9.5 0.5l-9 9"/></svg></button>
  </div>`;
}

function renderPageTools(tab) {
  const panelOpen = isPanelVisible();
  const livePart = tab.isLive
    ? `<button class="win-pill win-pill--accent" type="button" data-open-panel="live" aria-expanded="${panelOpen && state.panel === 'live'}" title="Save a live clip">
         <span class="live-dot" aria-hidden="true"></span><span>Save last 2 min</span>
       </button>`
    : '';
  const mediaPart = `<button class="win-pill ${!tab.isLive ? 'win-pill--accent' : ''}" type="button" data-open-panel="media" aria-expanded="${panelOpen && state.panel === 'media'}" title="Found on this page">
      <svg aria-hidden="true"><use href="#i-video"/></svg><span>${tab.foundLabel}</span>
    </button>`;
  const shieldPart = `<button class="win-btn shield-btn" type="button" data-open-panel="shield" aria-label="Ad blocker (${tab.blocked} blocked)" title="Ad blocker (${tab.blocked} blocked)" aria-expanded="${panelOpen && state.panel === 'shield'}">
      <svg aria-hidden="true"><use href="#i-shield"/></svg><span class="shield-badge">${tab.blocked}</span>
    </button>`;
  return `${livePart}${mediaPart}${shieldPart}`;
}

function renderSettingsButton() {
  const active = isPanelVisible() && state.panel === 'settings';
  return `<button class="win-btn" type="button" data-open-panel="settings" aria-label="Settings" title="Settings" aria-expanded="${active}">
    <svg aria-hidden="true"><use href="#i-settings"/></svg>
  </button>`;
}

function renderWebPage(tab) {
  if (tab.kind === 'bandcamp') {
    return `<div class="web-page">
      <div class="web-bandcamp">
        <div>
          <div class="web-bc-cover">${tileArt('dusk')}</div>
          <p class="web-desc">Recorded live on a terrace in Shivajinagar during the July rains. 24-bit / 48 kHz lossless masters available.</p>
        </div>
        <div>
          <h1 class="web-title" style="margin-top:0">Monsoon Tapes — Pune Rooftop Sessions</h1>
          <p class="muted text-sm" style="margin:0">by <strong>Kaveri &amp; Friends</strong> · Released August 2026</p>
          <ol class="web-bc-tracks">
            <li><span>1. Dusk Over Vetal Tekdi</span><span class="num muted">04:18</span></li>
            <li><span>2. Tin Roof Percussion</span><span class="num muted">05:42</span></li>
            <li><span>3. Streetlamp Reflections</span><span class="num muted">03:56</span></li>
            <li><span>4. Late Local to Lonavala</span><span class="num muted">06:11</span></li>
            <li><span>5. Chai at Midnight (Outro)</span><span class="num muted">03:24</span></li>
          </ol>
        </div>
      </div>
    </div>`;
  }
  const art = tab.kind === 'live' ? landscapeArt('live') : tab.kind === 'vimeo' ? landscapeArt('clay') : landscapeArt('ghats');
  const channel = tab.kind === 'live' ? 'NHK WORLD-JAPAN' : tab.kind === 'vimeo' ? 'Studio Kiln Films' : 'Sahyadri Field Notes';
  const subline = tab.kind === 'live' ? 'Live broadcast · 14.2K watching now' : tab.kind === 'vimeo' ? 'Staff Pick · 4K HDR · 09:42' : '184K subscribers · 4K 60fps · 12:48';
  const desc = tab.kind === 'live'
    ? 'Continuous live street-level camera overlooking Shibuya Crossing and the Sumida skyline. Chaya keeps a rolling 10-minute clip buffer locally while you watch.'
    : tab.kind === 'vimeo'
    ? 'An observational short following three generations of potters shaping earthen diyas before Diwali in west Delhi.'
    : 'Filmed over four weeks between Mahabaleshwar and Amboli Pass. Chapters: 00:00 First Squall · 03:40 Valley Mist · 07:15 Waterfall Ridge · 10:20 Clearing.';

  return `<div class="web-page">
    <div class="web-yt">
      <div>
        <div class="web-player">
          ${art}
          <div class="web-player__bar">
            <div class="web-player__track"><span></span></div>
            <div class="web-player__row">
              <span>${tab.kind === 'live' ? '● LIVE' : '04:51 / 12:48'}</span>
              <span>${tab.kind === 'live' ? '1080p60 · Low latency' : '2160p · CC · 1×'}</span>
            </div>
          </div>
        </div>
        <h1 class="web-title">${tab.title}</h1>
        <div class="web-channel">
          <div class="web-avatar">${channel.slice(0, 2).toUpperCase()}</div>
          <div>
            <div style="font-weight:600">${channel}</div>
            <div class="muted text-sm">${subline}</div>
          </div>
        </div>
        <p class="web-desc">${desc}</p>
      </div>
      <aside class="web-upnext" aria-label="Up next">
        <div class="web-upnext__item">
          <div class="web-upnext__thumb">${tileArt('slate')}</div>
          <div><p class="web-upnext__t">Night Train Through Konkan</p><p class="web-upnext__m">Sahyadri Field Notes · 18:22</p></div>
        </div>
        <div class="web-upnext__item">
          <div class="web-upnext__thumb">${tileArt('moss')}</div>
          <div><p class="web-upnext__t">Cloud Forests of Agumbe</p><p class="web-upnext__m">Deccan Naturalist · 14:05</p></div>
        </div>
        <div class="web-upnext__item">
          <div class="web-upnext__thumb">${tileArt('amber')}</div>
          <div><p class="web-upnext__t">Hand-Looms of Maheshwar</p><p class="web-upnext__m">Craft Archive · 11:36</p></div>
        </div>
        <div class="web-upnext__item">
          <div class="web-upnext__thumb">${tileArt('dusk')}</div>
          <div><p class="web-upnext__t">Dawn Ferry Across the Hooghly</p><p class="web-upnext__m">River Studies · 08:49</p></div>
        </div>
      </aside>
    </div>
  </div>`;
}

function renderDockPanel(tab) {
  const show = isPanelVisible();
  const titles = {
    media: 'Found on this page',
    live: 'Live clip',
    shield: 'Ad blocker',
    settings: 'Settings',
  };
  let body = '';
  if (state.panel === 'media') {
    body = `
      <div class="panel-poster">${tab.kind === 'live' ? landscapeArt('live') : tileArt('amber')}</div>
      <div>
        <h3 style="margin:0; font:700 1.25rem/1.45rem var(--font-display)">${tab.title}</h3>
        <p class="muted text-sm num" style="margin:4px 0 0">${tab.host} · 12:48 · Subtitles ready</p>
      </div>
      <div class="panel-choices" role="radiogroup" aria-label="Quality">
        <button class="panel-choice" type="button" role="radio" aria-checked="true"><span class="panel-choice__ring"></span><span>Up to 1080p · MP4</span><span class="muted num" style="margin-left:auto">1.21 GB</span></button>
        <button class="panel-choice" type="button" role="radio" aria-checked="false"><span class="panel-choice__ring"></span><span>4K (2160p) · MKV</span><span class="muted num" style="margin-left:auto">2.84 GB</span></button>
        <button class="panel-choice" type="button" role="radio" aria-checked="false"><span class="panel-choice__ring"></span><span>Sound only · M4A</span><span class="muted num" style="margin-left:auto">46.2 MB</span></button>
      </div>
      <button class="panel-save-btn" type="button">Save video</button>
      <p class="muted text-sm" style="margin:0">Also on this page: 2 embedded preview clips (720p, 14.8 MB).</p>
    `;
  } else if (state.panel === 'live') {
    body = `
      <div>
        <p style="margin:0; font-weight:600">NHK World — Tokyo Live Camera</p>
        <p class="muted text-sm" style="margin:4px 0 0; display:flex; align-items:center; gap:6px"><span class="live-dot"></span>Live · 8 min 40 s buffered on this PC</p>
      </div>
      <div style="display:grid; gap:8px">
        <button class="win-pill" type="button" style="justify-content:space-between; width:100%"><span>Save last 30 seconds</span><span class="muted num">~18 MB</span></button>
        <button class="win-pill win-pill--accent" type="button" style="justify-content:space-between; width:100%; font-weight:600"><span>Save last 2 minutes</span><span class="muted num">~72 MB</span></button>
        <button class="win-pill" type="button" style="justify-content:space-between; width:100%"><span>Save last 5 minutes</span><span class="muted num">~180 MB</span></button>
      </div>
      <p class="muted text-sm" style="margin:0">Saves to Library without interrupting the live broadcast.</p>
    `;
  } else if (state.panel === 'shield') {
    body = `
      <p style="margin:0; font-weight:500">Blocked <span class="num">${tab.blocked}</span> ad and tracker requests on <strong>${tab.host}</strong>.</p>
      <div>
        <p class="muted text-sm" style="margin:0 0 6px">On this site</p>
        <div class="panel-seg" role="group" aria-label="On this site">
          <button type="button" aria-pressed="true">Block ads</button>
          <button type="button" aria-pressed="false">Show ads</button>
        </div>
      </div>
      <div>
        <p class="muted text-sm" style="margin:0 0 6px">Everywhere</p>
        <div class="panel-seg" role="group" aria-label="Everywhere">
          <button type="button" aria-pressed="true">Block ads</button>
          <button type="button" aria-pressed="false">Show ads</button>
        </div>
      </div>
      <p class="muted text-sm" style="margin:0">EasyList &amp; EasyPrivacy updated locally 2 hours ago.</p>
    `;
  } else {
    body = `
      <div class="lib-chips">
        <button class="chip-btn" type="button" aria-pressed="true">Look</button>
        <button class="chip-btn" type="button">Subtitles</button>
        <button class="chip-btn" type="button">Copied links</button>
        <button class="chip-btn" type="button">AI model</button>
      </div>
      <div>
        <p class="muted text-sm" style="margin:0 0 6px">Theme</p>
        <div class="panel-seg" role="group" aria-label="Theme">
          <button type="button" aria-pressed="${state.theme === 'day'}" data-set-theme="day">Day</button>
          <button type="button" aria-pressed="${state.theme === 'night'}" data-set-theme="night">Night</button>
          <button type="button" aria-pressed="false">Windows</button>
        </div>
      </div>
      <div>
        <p class="muted text-sm" style="margin:0 0 6px">Motion</p>
        <div class="panel-seg" role="group" aria-label="Motion">
          <button type="button" aria-pressed="${state.motion === 'full'}" data-set-motion="full">Full</button>
          <button type="button" aria-pressed="${state.motion === 'reduce'}" data-set-motion="reduce">Reduced</button>
        </div>
      </div>
      <div>
        <p class="muted text-sm" style="margin:0 0 6px">Copied links</p>
        <div class="panel-seg" role="group" aria-label="Copied links">
          <button type="button" aria-pressed="false">Off</button>
          <button type="button" aria-pressed="true"><span class="num">Ctrl+Alt+D</span> saves</button>
        </div>
      </div>
      <p class="muted text-sm" style="margin:0">Chaya 1.4.0 · Titles set in Cabinet Grotesk by Indian Type Foundry.</p>
    `;
  }

  const dragHandle = state.option === 'a' ? '<div class="seam-handle seam-handle--left" data-drag="sheet" title="Drag to resize panel" tabindex="0" role="separator" aria-orientation="vertical" aria-label="Resize panel"></div>' : '';

  return `<aside class="dock-panel" id="active-dock-panel" ${show ? '' : 'hidden'} style="${state.option === 'a' ? `--panel-w:${state.sheetWidthA}px` : ''}" aria-label="${titles[state.panel]}">
    ${dragHandle}
    <div class="dock-panel__head">
      <h2 class="dock-panel__title">${titles[state.panel]}</h2>
      <button class="win-btn" type="button" data-close-panel aria-label="Close panel" title="Close (Esc)"><svg aria-hidden="true"><use href="#i-close"/></svg></button>
    </div>
    <div class="dock-panel__body">${body}</div>
  </aside>`;
}

function renderHomeContent() {
  return `<div class="home-scroll">
    <div class="home-inner">
      <div class="urlbar">
        <label class="urlbar__field glass" for="home-address">
          <svg class="urlbar__icon" aria-hidden="true"><use href="#i-link"/></svg>
          <input class="urlbar__input" id="home-address" type="text" spellcheck="false" autocomplete="off" placeholder="Paste a link, or search">
          <span class="kbd">Ctrl L</span>
        </label>
      </div>

      <section class="hero-card" aria-label="Continue watching">
        ${landscapeArt('ghats')}
        <div class="hero-card__copy">
          <p class="hero-card__eyebrow">Continue watching · 7:54 of 12:48</p>
          <h2 class="hero-card__title">Monsoon Over the Western Ghats</h2>
          <p class="hero-card__meta">YouTube · 1080p · English subtitles · Chapter 3 of 4</p>
          <div class="hero-card__actions">
            <button class="hero-card__btn hero-card__btn--play" type="button"><svg aria-hidden="true"><use href="#i-play"/></svg><span>Play</span></button>
            <button class="hero-card__btn" type="button">Make a clip</button>
            <button class="hero-card__btn" type="button">Transcript</button>
          </div>
        </div>
        <div class="hero-card__bar" aria-hidden="true"><span></span></div>
      </section>

      <section style="display:grid; gap:var(--space-1)">
        <div class="section-row-head">
          <h2>Under way</h2>
          <span class="muted text-sm num">2 active</span>
        </div>
        <ul class="lib-list">
          <li class="row glass" data-state="downloading">
            <div class="row__thumb"><svg aria-hidden="true"><use href="#i-video"/></svg></div>
            <div class="row__body">
              <div class="row__title">Sahyadri Ridge — Rain at Dawn (4K).mp4</div>
              <div class="row__meta num">412.6 MB of 1.21 GB · 8.4 MB/s · 1 min 35 s left</div>
              <div class="row__bar"><span style="--p: 34"></span></div>
            </div>
            <span class="row__pct num">34%</span>
            <button class="icon-btn pressable" type="button" aria-label="Pause"><svg aria-hidden="true"><use href="#i-pause"/></svg></button>
          </li>
          <li class="row glass" data-state="paused">
            <div class="row__thumb"><svg aria-hidden="true"><use href="#i-audio"/></svg></div>
            <div class="row__body">
              <div class="row__title">Monsoon Tapes — Pune Rooftop Sessions.m4a</div>
              <div class="row__meta num">Paused · 38.2 MB of 96.0 MB</div>
              <div class="row__bar"><span style="--p: 39"></span></div>
            </div>
            <span class="row__pct num">39%</span>
            <button class="icon-btn pressable" type="button" aria-label="Resume"><svg aria-hidden="true"><use href="#i-play"/></svg></button>
          </li>
        </ul>
      </section>

      <section style="display:grid; gap:var(--space-2)">
        <div class="section-row-head">
          <h2>Recently saved</h2>
          <button class="win-btn" type="button" data-go="library">See all</button>
        </div>
        <ul class="shelf-grid">
          <li class="media-tile"><div class="media-tile__thumb">${tileArt('slate')}<span class="media-tile__dur">18:22</span></div><p class="media-tile__title">Night Train Through Konkan</p><p class="media-tile__meta">YouTube · 1080p</p></li>
          <li class="media-tile"><div class="media-tile__thumb">${tileArt('amber')}<span class="media-tile__dur">09:42</span></div><p class="media-tile__title">Making Clay Lamps in Kumhar Gram</p><p class="media-tile__meta">Vimeo · 4K</p></li>
          <li class="media-tile"><div class="media-tile__thumb">${tileArt('moss')}<span class="media-tile__dur">14:05</span></div><p class="media-tile__title">Cloud Forests of Agumbe</p><p class="media-tile__meta">YouTube · 1080p</p></li>
          <li class="media-tile"><div class="media-tile__thumb">${tileArt('dusk')}<span class="media-tile__dur">23:31</span></div><p class="media-tile__title">Monsoon Tapes (Full Album)</p><p class="media-tile__meta">Bandcamp · FLAC</p></li>
        </ul>
      </section>
    </div>
  </div>`;
}

function renderLibraryContent(withInlineSources = false) {
  const core = `<div class="lib-scroll">
    <div class="lib-inner">
      <div class="lib-head">
        <div class="lib-titles">
          <h1>Library</h1>
          <p class="num">18 saved · 9.42 GB</p>
        </div>
        <div class="panel-seg" role="group" aria-label="View mode" style="width:auto">
          <button type="button" aria-pressed="true">List</button>
          <button type="button" aria-pressed="false">Grid</button>
        </div>
        <label class="lib-find">
          <svg aria-hidden="true"><use href="#i-search"/></svg>
          <input type="search" placeholder="Find in names and subtitles" aria-label="Find in names and subtitles">
        </label>
        <button class="win-pill" type="button"><svg aria-hidden="true"><use href="#i-plus"/></svg><span>Add from this PC</span></button>
      </div>
      <div class="lib-chips" role="group" aria-label="Filter by kind">
        <button class="chip-btn" type="button" aria-pressed="true">All</button>
        <button class="chip-btn" type="button" aria-pressed="false">Videos</button>
        <button class="chip-btn" type="button" aria-pressed="false">Audio</button>
        <button class="chip-btn" type="button" aria-pressed="false">Posts</button>
      </div>
      <ul class="lib-list">
        <li class="row glass" data-state="downloading">
          <div class="row__thumb"><svg aria-hidden="true"><use href="#i-video"/></svg></div>
          <div class="row__body">
            <div class="row__title">Sahyadri Ridge — Rain at Dawn (4K).mp4</div>
            <div class="row__meta num">412.6 MB of 1.21 GB · 8.4 MB/s · 1 min 35 s left</div>
            <div class="row__bar"><span style="--p: 34"></span></div>
          </div>
          <span class="row__pct num">34%</span>
          <button class="icon-btn pressable" type="button" aria-label="Pause"><svg aria-hidden="true"><use href="#i-pause"/></svg></button>
        </li>
        <li class="row glass">
          <div class="row__thumb"><svg aria-hidden="true"><use href="#i-video"/></svg></div>
          <div class="row__body">
            <div class="row__title">Monsoon Over the Western Ghats (1080p).mp4</div>
            <div class="row__meta num">Saved · 1.21 GB · YouTube · English subtitles</div>
          </div>
          <span class="row__pct num">12:48</span>
          <button class="icon-btn pressable" type="button" aria-label="Show in folder"><svg aria-hidden="true"><use href="#i-folder"/></svg></button>
        </li>
        <li class="row glass">
          <div class="row__thumb"><svg aria-hidden="true"><use href="#i-video"/></svg></div>
          <div class="row__body">
            <div class="row__title">Making Clay Lamps in Kumhar Gram (4K).mp4</div>
            <div class="row__meta num">Saved · 842.0 MB · Vimeo · Hindi &amp; English subtitles</div>
          </div>
          <span class="row__pct num">09:42</span>
          <button class="icon-btn pressable" type="button" aria-label="Show in folder"><svg aria-hidden="true"><use href="#i-folder"/></svg></button>
        </li>
        <li class="row glass">
          <div class="row__thumb"><svg aria-hidden="true"><use href="#i-audio"/></svg></div>
          <div class="row__body">
            <div class="row__title">Monsoon Tapes — Pune Rooftop Sessions.m4a</div>
            <div class="row__meta num">Saved · 96.0 MB · Bandcamp</div>
          </div>
          <span class="row__pct num">23:31</span>
          <button class="icon-btn pressable" type="button" aria-label="Show in folder"><svg aria-hidden="true"><use href="#i-folder"/></svg></button>
        </li>
        <li class="row glass">
          <div class="row__thumb"><svg aria-hidden="true"><use href="#i-zip"/></svg></div>
          <div class="row__body">
            <div class="row__title">@studio.kiln — 14 workshop photos.zip</div>
            <div class="row__meta num">Saved · 212.4 MB · Instagram</div>
          </div>
          <span class="row__pct num">14 files</span>
          <button class="icon-btn pressable" type="button" aria-label="Show in folder"><svg aria-hidden="true"><use href="#i-folder"/></svg></button>
        </li>
      </ul>
    </div>
  </div>`;

  if (!withInlineSources) return core;
  return `<div class="b-lib-layout">
    <aside class="b-lib-sources" aria-label="Library sources">
      <p class="a-side__group">Sources</p>
      <button class="a-side__source" type="button" aria-pressed="true"><span>All sources</span><span class="muted num">18</span></button>
      <button class="a-side__source" type="button" aria-pressed="false"><span>YouTube</span><span class="muted num">9</span></button>
      <button class="a-side__source" type="button" aria-pressed="false"><span>Vimeo</span><span class="muted num">4</span></button>
      <button class="a-side__source" type="button" aria-pressed="false"><span>Bandcamp</span><span class="muted num">3</span></button>
      <button class="a-side__source" type="button" aria-pressed="false"><span>From this PC</span><span class="muted num">2</span></button>
      <div class="a-side__foot" style="margin-top:auto"><span>18 saved</span><span class="muted num">9.42 GB</span></div>
    </aside>
    ${core}
  </div>`;
}

function renderWorkspace(tab, view, withInlineSources = false) {
  let content = '';
  let wvPill = '';
  if (view === 'home') {
    content = renderHomeContent();
  } else if (view === 'library') {
    content = renderLibraryContent(withInlineSources);
  } else {
    content = renderWebPage(tab);
    if (state.screen === 'motion') {
      const x = state.option === 'a' ? (state.sidePinned ? state.sideWidthA : 56) : 0;
      const y = state.option === 'a' ? 84 : state.option === 'b' ? 48 : 40;
      const totalW = Number(state.size);
      const totalH = state.size === '1920' ? 1080 : 700;
      wvPill = `<span class="wv-bounds-pill">WebView2 rect · x:${x} y:${y} w:${totalW - x} h:${totalH - y}</span>`;
    }
  }
  return `<div class="workspace">
    <div class="webview-area">${content}${wvPill}</div>
    ${renderDockPanel(tab)}
  </div>`;
}

/* ── Option A: Single Horizon ─────────────────────────────────────────────────────────── */

function renderOptionA(tab, view) {
  const browsing = view === 'browsing';
  const showSources = view === 'library';
  const sideStyle = browsing && !state.sidePinned ? '' : `--a-side:${state.sideWidthA}px`;
  const tabsHtml = browsing
    ? `<div class="a-tabs" role="tablist" aria-label="Open tabs">
        ${TABS.map(
          (t) => `<div class="a-tab ${t.id === tab.id ? 'a-tab--active' : ''}" role="presentation">
            <button class="a-tab__btn" type="button" role="tab" aria-selected="${t.id === tab.id}" data-tab="${t.id}" title="${t.title}\n${t.url}">${t.shortTitle}</button>
            <button class="a-tab__close" type="button" aria-label="Close ${t.shortTitle}" title="Close tab"><svg aria-hidden="true"><use href="#i-close"/></svg></button>
          </div>`,
        ).join('')}
        <button class="win-btn" type="button" data-go="home" aria-label="New tab" title="New tab (Ctrl+T)" style="min-width:30px; min-height:30px; margin-bottom:2px"><svg aria-hidden="true"><use href="#i-plus"/></svg></button>
      </div>`
    : '';

  const barHtml = browsing
    ? `<div class="a-bar">
        <div style="display:flex; gap:2px">
          <button class="win-btn" type="button" aria-label="Back" title="Back"><svg aria-hidden="true"><use href="#i-back"/></svg></button>
          <button class="win-btn" type="button" aria-label="Forward" title="Forward"><svg aria-hidden="true"><use href="#i-forward"/></svg></button>
          <button class="win-btn" type="button" aria-label="Reload" title="Reload"><svg aria-hidden="true"><use href="#i-retry"/></svg></button>
        </div>
        <label class="a-url">
          <input type="text" value="${tab.url}" spellcheck="false" aria-label="Address" data-address-input>
        </label>
        <div style="display:flex; align-items:center; gap:var(--space-1)">
          ${renderPageTools(tab)}
        </div>
      </div>`
    : '';

  return `<div class="win win--a ${browsing ? 'is-browsing' : ''} ${state.sidePinned ? 'is-pinned' : ''}" style="${sideStyle}">
    <nav class="a-side" aria-label="Chaya">
      <div class="seam-handle seam-handle--right" data-drag="sidebar" title="Drag to resize sidebar" tabindex="0" role="separator" aria-orientation="vertical" aria-label="Resize sidebar"></div>
      <div class="a-side__brand">
        ${markMarkup('opt-a-mark', { size: 24, label: 'Chaya' })}
        <span class="wordmark a-side__label" style="font-size:1.125rem">Chaya</span>
        <button class="win-btn a-side__pin" type="button" data-toggle-pin aria-pressed="${state.sidePinned}" title="${state.sidePinned ? 'Unpin sidebar while browsing' : 'Pin sidebar open while browsing'}">
          <svg aria-hidden="true"><use href="#i-expand"/></svg>
        </button>
      </div>
      <ul class="a-side__list">
        <li><button class="a-side__item" type="button" data-go="home" aria-current="${view === 'home' ? 'page' : 'false'}" title="Home"><svg aria-hidden="true"><use href="#i-home"/></svg><span class="a-side__label">Home</span></button></li>
        <li><button class="a-side__item" type="button" data-go="browsing" aria-current="${view === 'browsing' ? 'page' : 'false'}" title="Browse (4 open tabs)"><svg aria-hidden="true"><use href="#i-page"/></svg><span class="a-side__label">Browse</span><span class="nav-badge a-side__label">4</span></button></li>
        <li><button class="a-side__item" type="button" data-go="library" aria-current="${view === 'library' ? 'page' : 'false'}" title="Library (2 downloads under way)"><svg aria-hidden="true"><use href="#i-library"/></svg><span class="a-side__label">Library</span><span class="nav-badge">2</span></button></li>
      </ul>
      <div class="a-side__sources" ${showSources ? '' : 'hidden'}>
        <p class="a-side__group">Sources</p>
        <button class="a-side__source" type="button" aria-pressed="true"><span>All sources</span><span class="muted num">18</span></button>
        <button class="a-side__source" type="button" aria-pressed="false"><span>YouTube</span><span class="muted num">9</span></button>
        <button class="a-side__source" type="button" aria-pressed="false"><span>Vimeo</span><span class="muted num">4</span></button>
        <button class="a-side__source" type="button" aria-pressed="false"><span>Bandcamp</span><span class="muted num">3</span></button>
      </div>
      <div class="a-side__foot"><span>18 saved</span><span class="muted num">9.42 GB</span></div>
    </nav>
    <header class="a-top">
      ${tabsHtml}
      <div class="drag-spacer" title="Window drag region"></div>
      <div style="display:flex; align-items:center; gap:2px; align-self:center">
        ${renderSettingsButton()}
      </div>
      ${renderCaptions()}
    </header>
    <main class="a-main">
      ${barHtml}
      ${renderWorkspace(tab, view, false)}
    </main>
  </div>`;
}

/* ── Option B: One Ribbon ─────────────────────────────────────────────────────────────── */

function renderOptionB(tab, view) {
  const browsing = view === 'browsing';

  const centerHtml = browsing
    ? `<div class="b-browse-group">
        <div style="display:flex; gap:2px; flex:none">
          <button class="win-btn" type="button" aria-label="Back" title="Back"><svg aria-hidden="true"><use href="#i-back"/></svg></button>
          <button class="win-btn" type="button" aria-label="Forward" title="Forward"><svg aria-hidden="true"><use href="#i-forward"/></svg></button>
          <button class="win-btn" type="button" aria-label="Reload" title="Reload"><svg aria-hidden="true"><use href="#i-retry"/></svg></button>
        </div>
        <label class="b-url" title="Focus to expand address bar (Ctrl+L)">
          <svg aria-hidden="true"><use href="#i-link"/></svg>
          <input type="text" value="${tab.url}" spellcheck="false" aria-label="Address" data-address-input>
        </label>
        <div class="b-tabs" role="tablist" aria-label="Open tabs">
          ${TABS.map(
            (t) => `<div class="b-tab ${t.id === tab.id ? 'b-tab--active' : ''}" role="presentation">
              <button class="b-tab__btn" type="button" role="tab" aria-selected="${t.id === tab.id}" data-tab="${t.id}" title="${t.title}\n${t.url}">${t.shortTitle}</button>
              <button class="b-tab__close" type="button" aria-label="Close ${t.shortTitle}" title="Close tab"><svg aria-hidden="true"><use href="#i-close"/></svg></button>
            </div>`,
          ).join('')}
          <button class="win-btn" type="button" data-go="home" aria-label="New tab" title="New tab (Ctrl+T)" style="min-width:30px; min-height:30px"><svg aria-hidden="true"><use href="#i-plus"/></svg></button>
        </div>
      </div>`
    : '';

  const placesHtml = browsing
    ? `<nav class="b-places" aria-label="Places">
        <button class="b-place" type="button" data-go="home" aria-current="false" aria-label="Home" title="Home" style="padding:0 10px"><svg aria-hidden="true"><use href="#i-home"/></svg></button>
        <button class="b-place" type="button" data-go="browsing" aria-current="page" title="Browse (4 open tabs)" style="padding:0 10px"><svg aria-hidden="true"><use href="#i-page"/></svg><span class="muted num">4</span></button>
        <button class="b-place" type="button" data-go="library" aria-current="false" aria-label="Library (2 downloads under way)" title="Library (2 downloads under way)" style="padding:0 10px"><svg aria-hidden="true"><use href="#i-library"/></svg><span class="nav-badge" style="margin-left:2px">2</span></button>
      </nav>`
    : `<nav class="b-places" aria-label="Places">
        <button class="b-place" type="button" data-go="home" aria-current="${view === 'home' ? 'page' : 'false'}" title="Home"><svg aria-hidden="true"><use href="#i-home"/></svg><span>Home</span></button>
        <button class="b-place" type="button" data-go="browsing" aria-current="false" title="Browse (4 open tabs)"><svg aria-hidden="true"><use href="#i-page"/></svg><span>Browse</span><span class="muted num">4</span></button>
        <button class="b-place" type="button" data-go="library" aria-current="${view === 'library' ? 'page' : 'false'}" title="Library (2 downloads under way)"><svg aria-hidden="true"><use href="#i-library"/></svg><span>Library</span><span class="nav-badge" style="margin-left:2px">2</span></button>
      </nav>`;

  return `<div class="win win--b ${browsing ? 'is-browsing' : ''}">
    <header class="b-ribbon">
      <button class="b-brand" type="button" data-go="home" title="Chaya · Home">
        ${markMarkup('opt-b-mark', { size: 22, label: 'Chaya' })}
        ${browsing ? '' : '<span class="wordmark" style="font-size:1.1rem">Chaya</span>'}
      </button>
      ${placesHtml}
      ${centerHtml}
      <div class="drag-spacer" title="Window drag region"></div>
      <div style="display:flex; align-items:center; gap:var(--space-1); flex:none">
        ${browsing ? renderPageTools(tab) : ''}
        ${renderSettingsButton()}
      </div>
      ${renderCaptions()}
    </header>
    <main class="b-main">
      ${renderWorkspace(tab, view, true)}
    </main>
  </div>`;
}

/* ── Option C: Quiet Stage ────────────────────────────────────────────────────────────── */

function renderOptionC(tab, view) {
  const browsing = view === 'browsing';

  const barLeft = browsing
    ? `<button class="win-btn" type="button" data-go="home" aria-label="Home and places" title="Back to Home &amp; Place Dock">
        ${markMarkup('opt-c-mark-top', { size: 20, label: 'Chaya' })}
      </button>
      <div style="display:flex; gap:1px; flex:none">
        <button class="win-btn" type="button" aria-label="Back" title="Back" style="min-width:32px; min-height:32px"><svg aria-hidden="true"><use href="#i-back"/></svg></button>
        <button class="win-btn" type="button" aria-label="Forward" title="Forward" style="min-width:32px; min-height:32px"><svg aria-hidden="true"><use href="#i-forward"/></svg></button>
        <button class="win-btn" type="button" aria-label="Reload" title="Reload" style="min-width:32px; min-height:32px"><svg aria-hidden="true"><use href="#i-retry"/></svg></button>
      </div>
      <div class="c-tabs" role="tablist" aria-label="Open tabs and address">
        ${TABS.map((t) => {
          if (t.id === tab.id) {
            return `<div class="c-tab c-tab--active" role="presentation" title="Active tab &amp; address bar (click or Ctrl+L to edit)">
              <input type="text" value="${t.url}" spellcheck="false" aria-label="Active tab address: ${t.title}" data-address-input>
              <button class="c-tab__close" type="button" aria-label="Close ${t.shortTitle}" title="Close tab"><svg aria-hidden="true"><use href="#i-close"/></svg></button>
            </div>`;
          }
          return `<div class="c-tab" role="presentation">
            <button class="c-tab__btn" type="button" role="tab" aria-selected="false" data-tab="${t.id}" title="${t.title}\n${t.url}">${t.shortTitle}</button>
            <button class="c-tab__close" type="button" aria-label="Close ${t.shortTitle}" title="Close tab"><svg aria-hidden="true"><use href="#i-close"/></svg></button>
          </div>`;
        }).join('')}
        <button class="win-btn" type="button" data-go="home" aria-label="New tab" title="New tab (Ctrl+T)" style="min-width:28px; min-height:28px"><svg aria-hidden="true"><use href="#i-plus"/></svg></button>
      </div>`
    : `<div style="display:flex; align-items:center; gap:var(--space-1); padding-left:var(--space-1)">
        <span class="muted text-sm">${view === 'library' ? 'Library · 18 saved' : 'Chaya'}</span>
      </div>`;

  return `<div class="win win--c ${browsing ? 'is-browsing' : ''}">
    <header class="c-bar">
      ${barLeft}
      <div class="drag-spacer" title="Window drag region"></div>
      <div style="display:flex; align-items:center; gap:var(--space-half); flex:none">
        ${browsing ? renderPageTools(tab) : ''}
        ${browsing ? `<button class="win-btn" type="button" data-go="library" aria-label="Library (2 under way)" title="Library (2 downloads under way)" style="position:relative"><svg aria-hidden="true"><use href="#i-library"/></svg><span class="shield-badge">2</span></button>` : ''}
        ${renderSettingsButton()}
      </div>
      ${renderCaptions()}
    </header>
    <main class="c-main">
      ${renderWorkspace(tab, view, true)}
      <nav class="c-dock" aria-label="Places">
        <span class="c-dock__mark">${markMarkup('opt-c-mark-dock', { size: 22, label: 'Chaya' })}</span>
        <button class="c-dock__btn" type="button" data-go="home" aria-current="${view === 'home' ? 'page' : 'false'}"><svg aria-hidden="true"><use href="#i-home"/></svg><span>Home</span></button>
        <button class="c-dock__btn" type="button" data-go="browsing" aria-current="${view === 'browsing' ? 'page' : 'false'}"><svg aria-hidden="true"><use href="#i-page"/></svg><span>Browse</span><span class="muted num">4</span></button>
        <button class="c-dock__btn" type="button" data-go="library" aria-current="${view === 'library' ? 'page' : 'false'}"><svg aria-hidden="true"><use href="#i-library"/></svg><span>Library</span><span class="nav-badge" style="margin-left:2px">2</span></button>
      </nav>
    </main>
  </div>`;
}

/* ── Main Render & Scale ──────────────────────────────────────────────────────────────── */

function unmountMarks() {
  for (const m of mountedMarks) m.stop?.();
  mountedMarks = [];
}

function updateScale() {
  const vp = document.getElementById('stage-viewport');
  const scaler = document.getElementById('stage-scaler');
  if (!vp || !scaler) return;
  if (state.capture) {
    vp.style.transform = '';
    scaler.style.height = '';
    return;
  }
  const targetW = state.size === '1920' ? 1920 : 1100;
  const targetH = state.size === '1920' ? 1080 : 700;
  const availW = scaler.clientWidth || 1200;
  const scale = Math.min(1, availW / targetW);
  vp.style.transform = `scale(${scale})`;
  scaler.style.height = `${Math.ceil(targetH * scale)}px`;
}

function render() {
  unmountMarks();

  document.body.classList.toggle('is-capture', state.capture);
  setTheme(state.theme);
  setMotion(state.motion === 'reduce' ? 'reduce' : 'system');

  const vp = document.getElementById('stage-viewport');
  vp.dataset.size = state.size;
  vp.dataset.text = state.text;

  const tab = currentTab();
  const view = effectiveView();
  if (state.option === 'a') vp.innerHTML = renderOptionA(tab, view);
  else if (state.option === 'b') vp.innerHTML = renderOptionB(tab, view);
  else vp.innerHTML = renderOptionC(tab, view);

  // Mount live Chaya marks (animated with subtle saving state to demonstrate living mark)
  vp.querySelectorAll('.mark').forEach((el) => {
    const ctrl = mountMark(el, { blink: true });
    ctrl.set({ mode: 'saving', p: 0.34 });
    mountedMarks.push(ctrl);
  });

  // Update outer controls
  document.querySelectorAll('[data-option]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.option === state.option)));
  document.querySelectorAll('[data-screen]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.screen === state.screen)));
  document.querySelectorAll('[data-panel-pick]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.panelPick === state.panel)));
  document.querySelectorAll('[data-theme]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.theme === state.theme)));
  document.querySelectorAll('[data-size]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.size === state.size)));
  document.querySelectorAll('[data-motion]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.motion === state.motion)));
  document.querySelectorAll('[data-text]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.text === state.text)));

  // Show/hide panel sub-picker & motion HUD
  document.getElementById('panel-subpicker').hidden = state.screen !== 'panel';
  const hud = document.getElementById('motion-hud');
  hud.hidden = state.screen !== 'motion';
  if (!hud.hidden) {
    document.getElementById('motion-phase-label').textContent = state.motionPhase === 'home' ? 'Showing: Home → click to enter Browse' : 'Showing: Browsing → click to return Home';
    document.getElementById('motion-stats').textContent = OPTION_META[state.option].motionStats;
    document.getElementById('motion-loop-btn').setAttribute('aria-pressed', String(state.motionLoop));
  }

  // Stage meta header
  const meta = OPTION_META[state.option];
  document.getElementById('meta-name').textContent = meta.name;
  document.getElementById('meta-tag').textContent = meta.tag;
  document.getElementById('meta-feel').textContent = meta.feel;

  // Highlight active comparison card below
  document.querySelectorAll('.opt-spec').forEach((c) => c.classList.toggle('opt-spec--active', c.dataset.spec === state.option));

  bindStageEvents(vp);
  updateScale();
  syncQuery();
}

function bindStageEvents(vp) {
  vp.querySelectorAll('[data-tab]').forEach((btn) =>
    btn.addEventListener('click', () => {
      state.activeTabId = btn.dataset.tab;
      if (state.screen === 'home' || state.screen === 'library') state.screen = 'browsing';
      render();
    }),
  );

  vp.querySelectorAll('[data-go]').forEach((btn) =>
    btn.addEventListener('click', () => {
      const dest = btn.dataset.go;
      if (state.screen === 'motion') {
        state.motionPhase = dest === 'home' ? 'home' : 'browsing';
      } else {
        state.screen = dest;
      }
      render();
    }),
  );

  vp.querySelectorAll('[data-open-panel]').forEach((btn) =>
    btn.addEventListener('click', () => {
      const p = btn.dataset.openPanel;
      if (state.screen === 'panel' && state.panel === p) {
        state.screen = 'browsing';
      } else {
        state.panel = p;
        state.screen = 'panel';
      }
      render();
    }),
  );

  vp.querySelector('[data-close-panel]')?.addEventListener('click', () => {
    state.screen = 'browsing';
    render();
  });

  vp.querySelector('[data-toggle-pin]')?.addEventListener('click', () => {
    state.sidePinned = !state.sidePinned;
    render();
  });

  vp.querySelectorAll('[data-set-theme]').forEach((btn) =>
    btn.addEventListener('click', () => {
      state.theme = btn.dataset.setTheme;
      render();
    }),
  );
  vp.querySelectorAll('[data-set-motion]').forEach((btn) =>
    btn.addEventListener('click', () => {
      state.motion = btn.dataset.setMotion;
      render();
    }),
  );

  // Interactive quality radio buttons in Found panel
  vp.querySelectorAll('.panel-choice').forEach((btn) =>
    btn.addEventListener('click', () => {
      vp.querySelectorAll('.panel-choice').forEach((c) => c.setAttribute('aria-checked', String(c === btn)));
    }),
  );

  // Option A live draggable seams (sidebar & right sheet)
  vp.querySelectorAll('[data-drag]').forEach((handle) => {
    handle.addEventListener('pointerdown', (e) => {
      e.preventDefault();
      const kind = handle.dataset.drag;
      const win = vp.querySelector('.win--a');
      if (!win) return;
      win.classList.add('is-dragging');
      const rect = vp.getBoundingClientRect();
      const scale = rect.width / (state.size === '1920' ? 1920 : 1100);
      const startX = e.clientX;
      const startVal = kind === 'sidebar' ? (state.sidePinned || effectiveView() !== 'browsing' ? state.sideWidthA : 56) : state.sheetWidthA;

      const onMove = (ev) => {
        const dx = (ev.clientX - startX) / scale;
        if (kind === 'sidebar') {
          const next = Math.round(Math.max(56, Math.min(300, startVal + dx)));
          state.sideWidthA = next;
          state.sidePinned = next > 96;
          win.classList.toggle('is-pinned', state.sidePinned);
          win.style.setProperty('--a-side', `${next}px`);
        } else {
          const next = Math.round(Math.max(300, Math.min(500, startVal - dx)));
          state.sheetWidthA = next;
          const panel = vp.querySelector('#active-dock-panel');
          if (panel) panel.style.setProperty('--panel-w', `${next}px`);
        }
      };
      const onUp = () => {
        win.classList.remove('is-dragging');
        window.removeEventListener('pointermove', onMove);
        window.removeEventListener('pointerup', onUp);
      };
      window.addEventListener('pointermove', onMove);
      window.addEventListener('pointerup', onUp);
    });
  });
}

function toggleMotionPhase() {
  state.motionPhase = state.motionPhase === 'home' ? 'browsing' : 'home';
  render();
}

function setMotionLoop(on) {
  state.motionLoop = on;
  clearInterval(motionTimer);
  if (on && state.screen === 'motion') {
    motionTimer = setInterval(toggleMotionPhase, 2200);
  }
  render();
}

/* ── Wire Up Explorer Controls ────────────────────────────────────────────────────────── */

function init() {
  parseQuery();

  // Mount header mark
  const headerMarkSlot = document.getElementById('explorer-mark');
  if (headerMarkSlot) {
    headerMarkSlot.innerHTML = markMarkup('explorer-brand-mark', { size: 22, label: 'Chaya' });
  }

  document.querySelectorAll('[data-option]').forEach((b) =>
    b.addEventListener('click', () => {
      state.option = b.dataset.option;
      render();
    }),
  );
  document.querySelectorAll('[data-screen]').forEach((b) =>
    b.addEventListener('click', () => {
      state.screen = b.dataset.screen;
      if (state.screen !== 'motion') setMotionLoop(false);
      else render();
    }),
  );
  document.querySelectorAll('[data-panel-pick]').forEach((b) =>
    b.addEventListener('click', () => {
      state.panel = b.dataset.panelPick;
      state.screen = 'panel';
      render();
    }),
  );
  document.querySelectorAll('[data-theme]').forEach((b) =>
    b.addEventListener('click', () => {
      state.theme = b.dataset.theme;
      render();
    }),
  );
  document.querySelectorAll('[data-size]').forEach((b) =>
    b.addEventListener('click', () => {
      state.size = b.dataset.size;
      render();
    }),
  );
  document.querySelectorAll('[data-motion]').forEach((b) =>
    b.addEventListener('click', () => {
      state.motion = b.dataset.motion;
      render();
    }),
  );
  document.querySelectorAll('[data-text]').forEach((b) =>
    b.addEventListener('click', () => {
      state.text = b.dataset.text;
      render();
    }),
  );

  document.getElementById('motion-toggle-btn')?.addEventListener('click', toggleMotionPhase);
  document.getElementById('motion-loop-btn')?.addEventListener('click', () => setMotionLoop(!state.motionLoop));

  // Keyboard shortcuts inside the explorer
  window.addEventListener('keydown', (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'l') {
      const addr = document.querySelector('[data-address-input], #home-address');
      if (addr) {
        e.preventDefault();
        addr.focus();
        addr.select();
      }
    } else if (e.key === 'Escape' && state.screen === 'panel') {
      state.screen = 'browsing';
      render();
    }
  });

  window.addEventListener('resize', updateScale);
  render();
}

init();

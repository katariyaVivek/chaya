// The Chaya window: the address bar, what it recognises, the built-in browser, downloads, and the appearance
// settings.
import { DownloadButton, setTheme, setMotion, stagger, leave, scrollBehavior } from './design/chaya-motion.js';
import { selection, snap, moveEdge, edgeKey, rows, clipOf, nameFrom, view as clipView, exact } from './clips.js';
import { chapterAt, stepChapter, snapEdges, dividers } from './chapters.js';
import {
  LOOK_NAMES,
  firstChoice,
  changed,
  toggledSrt,
  clipIds,
  optionsOf,
  keptOf,
  exportLabel,
  whereNote,
  sampleWords,
  isRunning,
  progressWords,
  noticeOf,
  savedWith,
  keyOf,
  gifTooLong,
  looksFor,
  wordLooksNote,
  lookWords,
  accentOf,
  WORD_LOOKS,
  isProject,
} from './export.js';
import { lineSearch } from './search.js';
import { fileSearch } from './files.js';
import { nameSearch } from './find.js';
import { ownVideos } from './own.js';
import { enhanceSelects } from './design/chaya-picker.js';
import { buildSubtitlePlan, isAudioChoice, pipelineCaption, rowSubtitleStage } from './pipeline.js';
import { secondsLeft, listeningWords } from './pace.js';
import { onePanel, restorePopoverFocus } from './panels.js';
import { deleteWords } from './subtitle-files.js';
import { modalStack, focusableIn } from './modals.js';
import { noticeSlot, keyedNoticeSlot, afterUndo } from './notices.js';
import { markMarkup, mountMark, easeOut } from './design/chaya-mark.js';
import { markState, nextRun, shareOf } from './mark-state.js';
import { placeOf, tabToBrowse, libraryTotals, sourcesOf, underWay, heroOf, clockOf, shelfColumns, backLabel, playerFacts, linesIn, clipSpan, glideAt, samePlace, stripShown, stripFocus, runningBadgeSuffix, tabsBadgeSuffix } from './shell.js';
import { firstPick, offerFound } from './found.js';
import { formatDuration, primaryPillLabel, primaryClipSeconds, clipPresets, savedClipMessage } from './live.js';
import { DEFAULT_APPEARANCE, SPEEDS, nextSpeed, normalizeShortcuts, parseAppearance, allowSingleKeyShortcut, playerShortcutLabels } from './shortcuts.js';
import { seekKey, tabKey as playerTabKey, applyRovingTabIndex, moveRovingFocus } from './player-keys.js';
import {
  PLAYLIST_QUALITIES,
  createPlaylistState,
  appendPlaylistEntries,
  isVideoSelected,
  toggleVideo,
  selectAllVideos,
  clearSelectedVideos,
  selectedVideos,
  playlistHeaderTitle,
  playlistCountText,
  playlistSaveLabel,
  playlistSaveCaption,
} from './playlist.js';

// Every drop-down drawn as Chaya's own, not Windows' list (unreadable in Night, in Windows' font). The <select>s stay
// underneath, so what follows reads and sets them as before.
enhanceSelects();

const tauri = window.__TAURI__;

// ── Appearance ───────────────────────────────────────────────────────────────────────────────

const SETTINGS_KEY = 'chaya.appearance';

function loadAppearance() {
  try {
    return parseAppearance(localStorage.getItem(SETTINGS_KEY));
  } catch {
    return { ...DEFAULT_APPEARANCE };
  }
}

function saveAppearance(appearance) {
  try {
    localStorage.setItem(SETTINGS_KEY, JSON.stringify(appearance));
  } catch {
    // Not saved; the choice still applies until the window closes.
  }
}

function syncShortcutHints(shortcuts) {
  const muted = Boolean(document.getElementById('player-video')?.muted);
  const labels = playerShortcutLabels(shortcuts, muted);
  for (const [id, text] of [
    ['player-mute', labels.mute],
    ['player-cc', labels.cc],
    ['player-full', labels.full],
    ['cut-start', labels.cutStart],
    ['cut-end', labels.cutEnd],
  ]) {
    const el = document.getElementById(id);
    if (!el) continue;
    el.setAttribute('aria-label', text.label);
    el.title = text.title;
  }
  const speedButton = document.getElementById('player-speed-button');
  if (speedButton) speedButton.title = labels.speed.title;
}

function applyAppearance({ theme, motion, shortcuts }) {
  const shortcutsMode = normalizeShortcuts(shortcuts);
  setTheme(theme);
  setMotion(motion);
  // The window's frame and its menu are Windows' own; tell them which theme to draw. null follows Windows.
  tauri?.window
    .getCurrentWindow()
    .setTheme({ day: 'light', night: 'dark' }[theme] ?? null)
    .catch(() => {});
  document.querySelectorAll('[data-theme-choice]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.themeChoice === theme)));
  document.querySelectorAll('[data-motion-choice]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.motionChoice === motion)));
  document.querySelectorAll('[data-shortcuts-choice]').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.shortcutsChoice === shortcutsMode)));
  syncShortcutHints(shortcutsMode);
}

const appearance = loadAppearance();
applyAppearance(appearance);

// ── Updates ─────────────────────────────────────────────────────────────────────────────────
//
// The app checks at most once a day (`update.rs`); one found is offered here, and installed only when clicked.

const updateBox = document.getElementById('settings-update');
const updateText = document.getElementById('update-text');
const updateInstall = document.getElementById('update-install');

function showUpdate(update) {
  if (!update) return;
  updateBox.hidden = false;
  drawJumps();
  updateText.textContent = `Chaya ${update.version} is ready. It installs in a few seconds, and Chaya opens again.`;
  updateInstall.hidden = false;
  updateInstall.disabled = false;
  updateInstall.textContent = 'Update and restart';
  document.getElementById('settings-button').classList.add('has-update');
}

tauri?.event.listen('update', ({ payload }) => showUpdate(payload));
tauri?.core.invoke('update_waiting').then(showUpdate).catch(() => {});
tauri?.app.getVersion().then((v) => {
  document.getElementById('app-version').textContent = `Chaya for Windows ${v}.`;
});
updateInstall.addEventListener('click', () => {
  updateInstall.disabled = true;
  updateInstall.textContent = 'Updating…';
  tauri.core.invoke('install_update').catch((message) => {
    updateText.textContent = String(message);
    updateInstall.hidden = false;
    updateInstall.disabled = false;
    updateInstall.textContent = 'Try again';
  });
});

// ── The title bar's buttons ────────────────────────────────────────────────────────────────────────────────────
//
// Chaya draws the window's title bar (`decorations: false`); these are Windows' three, doing what Windows' do.

const appWindow = tauri?.window.getCurrentWindow();
const captionMax = document.getElementById('caption-max');

async function showMaximized() {
  const maximized = await appWindow.isMaximized().catch(() => false);
  document.body.classList.toggle('maximized', maximized);
  captionMax.setAttribute('aria-label', maximized ? 'Restore' : 'Maximize');
}

if (appWindow) {
  document.getElementById('caption-min').addEventListener('click', () => appWindow.minimize());
  captionMax.addEventListener('click', () => appWindow.toggleMaximize());
  document.getElementById('caption-close').addEventListener('click', () => appWindow.close());
  appWindow.onResized(showMaximized);
  showMaximized();

  // Windows 11 offers its snap layouts when the pointer rests on a window's maximize button. It can't tell that this
  // button is one, so the app asks Windows for them (Win+Z) after the same short rest, and only while Chaya is the
  // window in front: Win+Z offers them for whichever window that is.
  let resting = 0;
  captionMax.addEventListener('mouseenter', () => {
    clearTimeout(resting);
    resting = setTimeout(() => {
      if (document.hasFocus()) tauri.core.invoke('snap_layouts').catch(() => {});
    }, 500);
  });
  captionMax.addEventListener('mouseleave', () => clearTimeout(resting));
  captionMax.addEventListener('click', () => clearTimeout(resting));
}

for (const [attr, key] of [['themeChoice', 'theme'], ['motionChoice', 'motion'], ['shortcutsChoice', 'shortcuts']]) {
  document.querySelectorAll(`[data-${key}-choice]`).forEach((button) =>
    button.addEventListener('click', () => {
      appearance[key] = button.dataset[attr];
      applyAppearance(appearance);
      saveAppearance(appearance);
    }),
  );
}

// Settings, the ad blocker's shield and what the page holds: one panel open at a time (panels.js). Each panel's
// open function asks for it here; its draw function only draws it.
const panels = onePanel(
  (name, open) => {
    if (name === 'settings') drawSettings(open);
    else if (name === 'shield') drawShield(open);
    else if (name === 'live') drawLive(open);
    else drawMedia(open);
  },
  {
    panels: (name) => ({ settings: settingsPanel, shield: shieldPanel, media: mediaPanel, live: livePanel }[name] ?? null),
    fallback: () => {
      if (modals.size > 0) modals.focusTop();
    },
    alwaysRestore: () => modals.size > 0,
  },
);

const settingsButton = document.getElementById('settings-button');
const settingsPanel = document.getElementById('settings-panel');
const mainLandmark = document.querySelector('main.main');
const topHeader = document.querySelector('header.top');
const toasts = document.getElementById('toasts');
const modals = modalStack({
  background: [mainLandmark],
  header: topHeader,
  auxRegions: [toasts, topHeader],
  fallback: () => {
    for (const el of [address, document.getElementById('downloads-find'), document.getElementById('downloads-add')]) {
      if (el && el.isConnected && el.offsetParent !== null && !el.disabled) return el;
    }
    return focusableIn(mainLandmark)[0] ?? document.getElementById('place-home');
  },
  suspended: () => panels.open === 'settings',
});
document.addEventListener('keydown', (e) => modals.handleKeydown(e), true);

function showSettings(open, options) {
  panels.set('settings', open, options);
}
function drawSettings(open) {
  drawPanel(settingsPanel, open);
  drawJumps();
  settingsButton.setAttribute('aria-expanded', String(open));
  // Whether Ollama or LM Studio has started since, and the services a key was saved for since, which can listen.
  if (open) {
    loadAi();
    loadSpeech();
  }
  // The page's webview is drawn over the window's content, so it makes way for the panel.
  showPageView({ glide: true });
}
/** A group the panel isn't showing (Subtitles before the engine has started, Update with nothing to update) isn't
 * offered at its head. */
function drawJumps() {
  for (const jump of settingsPanel.querySelectorAll('[data-jump]')) {
    jump.hidden = document.getElementById(jump.dataset.jump)?.hidden ?? true;
  }
}
settingsButton.addEventListener('click', () => panels.toggle('settings'));
document.getElementById('settings-close').addEventListener('click', () => showSettings(false));
settingsPanel.querySelector('.settings__jump').addEventListener('click', (e) => {
  const to = e.target.closest('[data-jump]');
  if (to) document.getElementById(to.dataset.jump)?.scrollIntoView({ block: 'start', behavior: scrollBehavior() });
});
document.addEventListener('click', (e) => {
  // A choice in the panel can draw the panel again, taking the button clicked out of the page: still inside.
  if (panels.open === 'settings' && e.target.isConnected && !e.target.closest('.settings')) showSettings(false);
});

// ── The address bar ─────────────────────────────────────────────────────────────────────────

const address = document.getElementById('address');
const addressField = document.querySelector('.urlbar__field');
const result = document.getElementById('result');

function setAddressEditing(editing) {
  addressField.toggleAttribute('data-editing', editing);
}
const template = document.getElementById('result-template');
const lookupTemplate = document.getElementById('lookup-template');

function hostOf(url) {
  try {
    return new URL(url).hostname.replace(/^www\./, '');
  } catch {
    return url;
  }
}

/** A web page as a link to look up. */
function pageLink(url) {
  return { kind: 'media', platform: 'other', id: url, url, site: hostOf(url), lookingFor: 'video' };
}

const rowTokens = new WeakMap();

function syncRowExpanded(place, expanded) {
  const toggle = place?.id ? place.closest('.found__item')?.querySelector('.found__action button[aria-controls]') : null;
  if (toggle && toggle.getAttribute('aria-controls') === place.id) {
    toggle.setAttribute('aria-expanded', String(expanded));
  }
}

function cancelRowLookup(place = null) {
  if (place) {
    rowTokens.set(place, (rowTokens.get(place) ?? 0) + 1);
    if (waitingRow === place) {
      looking++;
      waitingRow = null;
    }
  } else if (waitingRow) {
    rowTokens.set(waitingRow, (rowTokens.get(waitingRow) ?? 0) + 1);
    looking++;
    waitingRow = null;
  }
}

/** What a file search found at `url`, looked up inside `place`, its row: an ordinary page is read for what it has. */
async function lookUpResult(url, place) {
  const token = (rowTokens.get(place) ?? 0) + 1;
  rowTokens.set(place, token);
  const link = await tauri.core.invoke('recognise_link', { text: url }).catch(() => null);
  if (rowTokens.get(place) !== token || !place.isConnected) return;
  if (link?.kind === 'media' || link?.kind === 'web') {
    lookUp(link.kind === 'media' ? link : { ...pageLink(link.url), lookingFor: 'files' }, false, { place });
  } else {
    syncRowExpanded(place, false);
    openPage(url, true);
  }
}

/** A video or post is looked up; playlists open the picker card; other http(s) links are checked for media with automatic webpage fallback; words open in the page. */
function show(link, text, { fallbackToPage = true } = {}) {
  if (link.kind === 'media' || link.kind === 'account' || link.kind === 'playlist') {
    if (link.kind === 'media') lookUp(link);
    else if (link.kind === 'playlist') showPlaylist(link);
    else showAccount(link);
    // While a page is open the card is in the panel beside it, opened since the person asked for it.
    if (browsing) openMedia(true);
  } else if (link.kind === 'web') {
    lookUp(pageLink(link.url), false, { fallbackToPage });
    // When triggered explicitly without fallback (e.g. Ctrl+Alt+D Show), open the panel right away;
    // otherwise wait until media is found so pasting a normal webpage while browsing doesn't flash the panel.
    if (browsing && !fallbackToPage) openMedia(true);
  } else openPage(text);
}

/**
 * An Instagram or X account: everything it has posted can be saved as one ZIP, as on the phone. With the person's
 * sign-in only when they choose it; without one, the sites show a visitor little or nothing.
 */
async function showAccount(link) {
  stopPlaylistListing();
  const ask = ++looking;
  resultNoun = 'account';
  const card = template.content.firstElementChild.cloneNode(true);
  card.classList.add('card--account');
  card.querySelector('use').setAttribute('href', '#i-zip');
  card.querySelector('.card__title').textContent = `@${link.username}`;
  card.querySelector('.card__url').textContent = `${link.site} account`;
  card.querySelector('.card__note').textContent =
    `Save every photo and video @${link.username} has posted, as one ZIP in your Downloads.`;
  const state = document.createElement('div');
  state.className = 'card__state';
  card.querySelector('.card__body').append(state);
  result.replaceChildren(card);

  const signedIn = await tauri.core.invoke('account_signed_in', { url: link.url }).catch(() => false);
  if (ask !== looking) return;
  const save = (useSignIn) => tauri.core.invoke('save_account', { url: link.url, useSignIn });
  const actions = document.createElement('div');
  actions.className = 'card__actions';
  let note;
  if (signedIn) {
    actions.append(downloadButton(() => save(true), 'Save all posts with my sign-in', state));
    actions.append(pill('Try without signing in', () => save(false)));
    note = `Your sign-in lets ${link.site} show everything you can see there. Sites can limit accounts that download ` +
      "a lot, so Chaya goes at the site's own pace; a big account takes a while.";
  } else {
    actions.append(downloadButton(() => save(false), 'Try without signing in', state));
    actions.append(pill(`Sign in to ${link.site} first`, () => openPage(link.url, true)));
    note = link.site === 'X'
      ? "X shows an account's posts only to signed-in people, so without a sign-in this usually finds nothing. Sign in, then come back to this account."
      : `Without a sign-in, ${link.site} shows a visitor a few recent posts at most. Sign in, then come back to this account to save all of them.`;
  }
  if (!browsing) actions.append(pill('Open the page', () => openPage(link.url)));
  state.replaceChildren(actions, paragraph(note, 'card__note'));
}

/** A card saying why `text` could not be opened. */
function showProblem(text, note) {
  forget();
  const card = template.content.firstElementChild.cloneNode(true);
  card.querySelector('use').setAttribute('href', '#i-page');
  card.querySelector('.card__title').textContent = "This can't be opened";
  card.querySelector('.card__url').textContent = text;
  card.querySelector('.card__note').textContent = note;
  result.replaceChildren(card);
}

// ── Looking a link up ──────────────────────────────────────────────────────────────────────

/** Bumped whenever the link on show changes, so a late answer for a link already left is dropped. */
let looking = 0;
/** Bumped for each playlist flat-listing run; late events from an earlier run are ignored. */
let playlistRun = 0;
/** Active playlist picker controller, or null when no playlist card is open. */
let activePlaylist = null;
/** The row of a found file whose lookup has not answered; another lookup takes its card away. */
let waitingRow = null;

function stopPlaylistListing() {
  if (!activePlaylist) return;
  // Its card may stay on show (the panel beside a page closed, and opened again): it says it stopped, not that it
  // is still listing.
  activePlaylist.onStopped();
  activePlaylist = null;
  tauri?.core.invoke('stop_playlist').catch(() => {});
}

function leaveRow(next = null) {
  if (waitingRow && waitingRow !== next) {
    const prev = waitingRow;
    waitingRow = null;
    prev.replaceChildren();
    syncRowExpanded(prev, false);
  }
  waitingRow = next;
}

function forget() {
  stopPlaylistListing();
  looking++;
  leaveRow();
  result.replaceChildren();
}

/**
 * YouTube playlist or channel picker card: streams flat entries signed out and queues the chosen
 * videos for lazy per-video extraction in the download queue.
 */
function showPlaylist(link) {
  stopPlaylistListing();
  const ask = ++looking;
  const run = ++playlistRun;
  leaveRow();
  resultNoun = link.playlistKind === 'channel' ? 'channel' : 'playlist';

  const state = createPlaylistState(link, { makeSubtitles: Boolean(speech.settings?.everyDownload) });
  const card = document.createElement('section');
  card.className = 'card card--playlist glass';
  card.setAttribute('aria-label', playlistHeaderTitle(state));

  // Header: title, streaming/done count, and close button
  const head = document.createElement('div');
  head.className = 'playlist__head';
  const headText = document.createElement('div');
  headText.className = 'playlist__head-text';
  const titleEl = document.createElement('h2');
  titleEl.className = 'card__title playlist__title';
  titleEl.textContent = playlistHeaderTitle(state);
  const metaEl = document.createElement('p');
  metaEl.className = 'card__meta playlist__meta num';
  metaEl.setAttribute('role', 'status');
  metaEl.setAttribute('aria-live', 'polite');
  metaEl.textContent = playlistCountText(state);
  headText.append(titleEl, metaEl);

  const closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'icon-btn playlist__close pressable';
  closeBtn.setAttribute('aria-label', 'Close playlist');
  closeBtn.title = 'Close';
  closeBtn.innerHTML = iconMarkup('i-close');
  closeBtn.addEventListener('click', () => {
    stopPlaylistListing();
    forget();
  });
  head.append(headText, closeBtn);

  // Selection toolbar
  const toolbar = document.createElement('div');
  toolbar.className = 'playlist__toolbar';
  const chosenEl = span('playlist__chosen num', '0 chosen');
  const bulk = document.createElement('div');
  bulk.className = 'playlist__bulk';
  const selectAllBtn = document.createElement('button');
  selectAllBtn.type = 'button';
  selectAllBtn.className = 'playlist__link';
  selectAllBtn.textContent = 'Select all';
  const clearBtn = document.createElement('button');
  clearBtn.type = 'button';
  clearBtn.className = 'playlist__link';
  clearBtn.textContent = 'Clear';
  bulk.append(selectAllBtn, clearBtn);
  toolbar.append(chosenEl, bulk);

  // Scrollable video list
  const listEl = document.createElement('div');
  listEl.className = 'playlist__list';
  listEl.setAttribute('role', 'list');
  const loadingRow = document.createElement('div');
  loadingRow.className = 'playlist__loading';
  loadingRow.append(finding('Listing videos…'));
  listEl.append(loadingRow);

  // Footer: Quality chips + compact Make subtitles + Save button + caption
  const footer = document.createElement('div');
  footer.className = 'playlist__footer';

  const qualLabel = span('playlist__section-label', 'Quality');
  const qualGroup = document.createElement('div');
  qualGroup.className = 'playlist__qualities';
  qualGroup.setAttribute('role', 'radiogroup');
  qualGroup.setAttribute('aria-label', 'Quality');

  const qualButtons = PLAYLIST_QUALITIES.map((q) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'playlist__chip pressable';
    btn.setAttribute('role', 'radio');
    btn.dataset.wanted = q.id;
    btn.textContent = q.label;
    btn.addEventListener('click', () => pickQuality(q.id));
    qualGroup.append(btn);
    return btn;
  });

  qualGroup.addEventListener('keydown', (e) => {
    const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[e.key];
    if (!step) return;
    e.preventDefault();
    const at = PLAYLIST_QUALITIES.findIndex((q) => q.id === state.wanted);
    const next = PLAYLIST_QUALITIES[(at + step + PLAYLIST_QUALITIES.length) % PLAYLIST_QUALITIES.length];
    pickQuality(next.id, true);
  });

  const subsWrap = document.createElement('label');
  subsWrap.className = 'paste-subs__toggle playlist__subs';
  const subsCheck = document.createElement('input');
  subsCheck.type = 'checkbox';
  subsCheck.className = 'paste-subs__check';
  subsCheck.checked = state.makeSubtitles;
  subsWrap.append(subsCheck, span('paste-subs__label', 'Make subtitles'));
  subsCheck.addEventListener('change', () => {
    state.makeSubtitles = subsCheck.checked;
    syncFooter();
  });

  const actions = document.createElement('div');
  actions.className = 'card__actions playlist__actions';
  const saveBtn = document.createElement('button');
  saveBtn.type = 'button';
  saveBtn.className = 'pill pill--primary glass pressable playlist__save';
  saveBtn.disabled = true;
  actions.append(saveBtn);
  if (!browsing) {
    actions.append(pill('Open webpage', () => openPage(link.url, true)));
  }

  const captionEl = paragraph('', 'paste-subs__caption playlist__caption');
  const errorSlot = document.createElement('div');
  errorSlot.className = 'playlist__error-slot';

  footer.append(qualLabel, qualGroup, subsWrap, actions, captionEl, errorSlot);
  card.append(head, toolbar, listEl, footer);
  result.replaceChildren(card);

  const rowChecks = new Map();
  let saving = false;

  function syncSelectionUi() {
    const picked = selectedVideos(state);
    chosenEl.textContent = `${picked.length} chosen`;
    for (const [id, input] of rowChecks) {
      input.checked = isVideoSelected(state, id);
    }
    selectAllBtn.disabled = state.entries.length === 0 || picked.length === state.entries.length;
    clearBtn.disabled = picked.length === 0;
    syncFooter();
  }

  function syncFooter() {
    const pickedCount = selectedVideos(state).length;
    const isAudio = state.wanted === 'sound';
    subsWrap.hidden = isAudio;
    if (!saving) {
      saveBtn.textContent = playlistSaveLabel(pickedCount);
      saveBtn.disabled = pickedCount === 0;
    }
    captionEl.textContent = playlistSaveCaption(state.wanted, state.makeSubtitles);
  }

  function pickQuality(wanted, focus = false) {
    state.wanted = wanted;
    qualButtons.forEach((btn) => {
      const checked = btn.dataset.wanted === wanted;
      btn.setAttribute('aria-checked', String(checked));
      btn.tabIndex = checked ? 0 : -1;
      if (checked && focus) btn.focus();
    });
    syncFooter();
  }

  function appendRows(entries) {
    if (loadingRow.isConnected && entries.length > 0) loadingRow.remove();
    const nodes = [];
    for (const entry of entries) {
      const row = document.createElement('div');
      row.className = 'playlist__row';
      row.setAttribute('role', 'listitem');

      const label = document.createElement('label');
      label.className = 'playlist__item';

      const check = document.createElement('input');
      check.type = 'checkbox';
      check.className = 'playlist__check';
      check.checked = isVideoSelected(state, entry.id);
      check.addEventListener('change', () => {
        toggleVideo(state, entry.id);
        syncSelectionUi();
      });
      rowChecks.set(entry.id, check);

      const thumb = document.createElement('div');
      thumb.className = 'playlist__thumb';
      if (entry.thumbnail?.startsWith('https://')) {
        const img = document.createElement('img');
        img.alt = '';
        img.loading = 'lazy';
        img.addEventListener('error', () => img.remove(), { once: true });
        img.src = entry.thumbnail;
        thumb.append(img);
      }

      const info = document.createElement('div');
      info.className = 'playlist__info';
      const name = span('playlist__item-title', entry.title || entry.id);
      info.append(name);
      if (entry.durationText) {
        info.append(span('playlist__duration num', entry.durationText));
      }

      label.append(check, thumb, info);
      row.append(label);
      nodes.push(row);
    }
    listEl.append(...nodes);
  }

  selectAllBtn.addEventListener('click', () => {
    selectAllVideos(state);
    syncSelectionUi();
  });
  clearBtn.addEventListener('click', () => {
    clearSelectedVideos(state);
    syncSelectionUi();
  });

  saveBtn.addEventListener('click', async () => {
    const picked = selectedVideos(state);
    if (!picked.length || saving) return;
    saving = true;
    saveBtn.disabled = true;
    errorSlot.replaceChildren();
    const subtitlePlan = state.wanted !== 'sound' && state.makeSubtitles
      ? { makeSubtitles: true, targetLanguage: null }
      : null;
    try {
      const started = await tauri.core.invoke('save_playlist', {
        videos: picked.map((v) => ({ id: v.id, title: v.title, url: v.url, thumbnail: v.thumbnail ?? null })),
        wanted: state.wanted,
        subtitlePlan,
      });
      started.filter((t) => !tasks.has(t.id)).forEach(taskChanged);
      saveBtn.textContent = `Queued ${started.length} ${started.length === 1 ? 'video' : 'videos'}`;
    } catch (message) {
      saving = false;
      errorSlot.replaceChildren(paragraph(String(message), 'card__error'));
      syncFooter();
    }
  });

  pickQuality(state.wanted);
  syncSelectionUi();

  activePlaylist = {
    run,
    onEntries(incoming) {
      if (ask !== looking) return;
      const before = state.entries.length;
      const added = appendPlaylistEntries(state, incoming);
      if (added > 0) {
        appendRows(state.entries.slice(before));
        metaEl.textContent = playlistCountText(state);
        syncSelectionUi();
      }
    },
    onDone({ skipped = 0, title = null, stopped = false }) {
      if (ask !== looking) return;
      state.loading = false;
      state.skipped = skipped;
      state.stopped = stopped;
      if (title) state.title = title;
      if (loadingRow.isConnected) loadingRow.remove();
      titleEl.textContent = playlistHeaderTitle(state);
      card.setAttribute('aria-label', playlistHeaderTitle(state));
      metaEl.textContent = playlistCountText(state);
      if (state.entries.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'playlist__empty';
        empty.append(paragraph(stopped ? 'Stopped before any videos were found.' : 'No videos were found here.', 'card__note'));
        const retryRow = document.createElement('div');
        retryRow.className = 'card__actions';
        retryRow.append(pill('Try again', () => showPlaylist(link)));
        if (!browsing) retryRow.append(pill('Open webpage', () => openPage(link.url, true)));
        empty.append(retryRow);
        listEl.replaceChildren(empty);
      } else if (stopped) {
        const again = document.createElement('div');
        again.className = 'card__actions';
        again.append(pill('List again', () => showPlaylist(link)));
        listEl.append(again);
      }
      syncSelectionUi();
    },
    onStopped() {
      if (state.loading) this.onDone({ stopped: true });
    },
    onFailed(message) {
      if (ask !== looking) return;
      state.loading = false;
      state.error = message;
      if (loadingRow.isConnected) loadingRow.remove();
      card.classList.add('card--failed');
      metaEl.textContent = message;
      if (state.entries.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'playlist__empty';
        const retryRow = document.createElement('div');
        retryRow.className = 'card__actions';
        retryRow.append(pill('Try again', () => showPlaylist(link)));
        if (!browsing) retryRow.append(pill('Open webpage', () => openPage(link.url, true)));
        empty.append(retryRow);
        listEl.replaceChildren(empty);
      }
      syncSelectionUi();
    },
  };

  tauri?.core.invoke('list_playlist', { run, url: link.url }).catch((error) => {
    if (activePlaylist?.run !== run) return;
    activePlaylist.onFailed(String(error || "Chaya couldn't list this playlist. Try again in a moment."));
  });
}

function handlePlaylistEvent(payload) {
  if (!activePlaylist || payload?.run !== activePlaylist.run) return;
  if (payload.kind === 'entries') activePlaylist.onEntries(payload.entries);
  else if (payload.kind === 'done') activePlaylist.onDone(payload);
  else if (payload.kind === 'failed') activePlaylist.onFailed(payload.message);
}

/** Failures worth another try as they are; the others need something about the link to change. */
const RETRYABLE = new Set(['network', 'rate_limited', 'engine', 'unknown', 'bot_check']);

/** Looks a link to a video or post up, and shows what it can be saved as: under the address bar, or in a result's row, `place`. */
function lookUp(link, useSignIn = false, { fallbackToPage = false, place = null } = {}) {
  const page = place ? { page: true } : {};
  return showLookup({
    place,
    title: `${link.site} ${link.lookingFor}`,
    meta: link.url,
    url: link.url,
    finding: useSignIn ? `Finding the ${link.lookingFor} with your sign-in…` : `Finding the ${link.lookingFor}…`,
    noun: link.lookingFor,
    ask: () => tauri.core.invoke('look_up', { url: link.url, useSignIn, ...page }),
    save: (choice, subtitlePlan = null) => tauri.core.invoke('download', { url: link.url, choice, subtitlePlan, useSignIn, ...page }),
    again: () => lookUp(link, useSignIn, { fallbackToPage, place }),
    site: link.site,
    fallbackToPage,
    // A result's row has Open page beside it
    openWebpage: place ? null : () => openPage(link.url, true),
    // Only when the person taps it: some sites limit accounts that download a lot.
    withSignIn: () => lookUp(link, true, { place }),
    // The site asks for its sign-in on its own page; once signed in there, that page is looked up again.
    signInFirst: () => openPage(link.url, true),
    playlist: link.playlist ?? null,
  });
}

/**
 * A card for something being looked up: `ask` answers with what was found, `save(choice)` starts saving one of
 * its choices, and `again` looks it up again.
 */
async function showLookup(lookup) {
  if (!lookup.place) stopPlaylistListing();
  const ask = ++looking;
  leaveRow(lookup.place);
  if (!lookup.place) resultNoun = lookup.noun ?? '';
  const container = lookup.place ?? result;
  const shouldFocus = Boolean(lookup.place) || container.contains(document.activeElement);
  const card = lookupTemplate.content.firstElementChild.cloneNode(true);
  card.querySelector('.card__title').textContent = lookup.title;
  card.querySelector('.card__meta').textContent = lookup.meta;
  card.querySelector('.card__state').replaceChildren(finding(lookup.finding));
  if (shouldFocus) card.setAttribute('tabindex', '-1');
  if (lookup.place) syncRowExpanded(lookup.place, true);
  container.replaceChildren(card);
  if (shouldFocus) card.focus();

  let answer;
  try {
    answer = await lookup.ask();
  } catch (error) {
    console.error('lookup failed', error);
    answer = { kind: 'failed', reason: 'engine', message: "The video finder couldn't start. Try again in a moment." };
  }
  if (ask !== looking) return;
  waitingRow = null;
  if (answer.kind === 'found') {
    showFound(card, lookup, answer);
    if (browsing && lookup.fallbackToPage) openMedia(true);
  } else if (answer.reason === 'unsupported' && lookup.fallbackToPage && lookup.url) {
    forget();
    openPage(lookup.url);
  } else {
    showFailed(card, lookup, answer);
    if (browsing && lookup.fallbackToPage) openMedia(true);
  }
}

function showFound(card, lookup, found) {
  card.querySelector('.card__title').textContent = found.title;
  card.querySelector('.card__meta').textContent = [found.author, lookup.site].filter(Boolean).join(' · ');
  const length = card.querySelector('.poster__length');
  length.textContent = found.duration ?? '';
  length.hidden = !found.duration;
  const poster = card.querySelector('.poster img');
  if (found.thumbnail?.startsWith('https://')) {
    poster.addEventListener('error', () => poster.removeAttribute('src'), { once: true });
    poster.src = found.thumbnail;
  }

  const state = card.querySelector('.card__state');
  const parts = [];
  if (found.post) {
    const { pictures, videos, sounds = 0 } = found.post;
    const counts = [count(pictures, 'picture'), count(videos, 'video'), count(sounds, 'sound')].filter(Boolean);
    const counted = counts.length > 2 ? `${counts[0]}, ${counts[1]} and ${counts[2]}` : counts.join(' and ');
    const row = document.createElement('div');
    row.className = 'choice';
    row.append(span('choice__label', counted), span('choice__detail', 'each saved as it is'));
    row.append(downloadButton(() => lookup.save('post'), 'Save all', state));
    parts.push(row);
  } else {
    parts.push(...qualityPicker(found.choices, (choice, subtitlePlan) => lookup.save(choice.label, subtitlePlan), state));
    if (found.moreLater) {
      parts.push(paragraph("Some of this video's qualities come in a form Chaya for Windows can't save yet.", 'card__note'));
    }
  }
  if (lookup.playlist && !lookup.place) {
    const playlistActions = document.createElement('div');
    playlistActions.className = 'card__actions';
    playlistActions.append(
      pill('View whole playlist', () =>
        showPlaylist({
          kind: 'playlist',
          playlistKind: 'playlist',
          id: lookup.playlist.id,
          url: `https://www.youtube.com/playlist?list=${lookup.playlist.id}`,
          site: 'YouTube',
        }),
      ),
    );
    parts.push(playlistActions);
  }
  state.replaceChildren(...parts);
  enhanceSelects(state);
}

/**
 * The qualities as one choice, an inline Subtitles row for videos, then one Save for the one picked (Stage).
 * Each quality keeps its own Save, so one already saving or saved shows that again when it is picked again;
 * only the picked one's is shown.
 */
function qualityPicker(choices, save, state) {
  const list = document.createElement('div');
  list.className = 'choices stagger';
  list.setAttribute('role', 'radiogroup');
  list.setAttribute('aria-label', 'Quality');

  // Inline Subtitles row below quality radios and above the Save button (hidden for Audio only).
  let makeSubtitles = Boolean(speech.settings?.everyDownload);
  let targetLanguage = remembered('chaya.paste.translateTo', '');

  const subtitlesBox = document.createElement('div');
  subtitlesBox.className = 'paste-subs';

  const topRow = document.createElement('div');
  topRow.className = 'paste-subs__row';

  const makeWrap = document.createElement('label');
  makeWrap.className = 'paste-subs__toggle';
  const makeInput = document.createElement('input');
  makeInput.type = 'checkbox';
  makeInput.className = 'paste-subs__check';
  makeInput.checked = makeSubtitles;
  const makeLabel = span('paste-subs__label', 'Make subtitles');
  makeWrap.append(makeInput, makeLabel);

  const translateWrap = document.createElement('div');
  translateWrap.className = 'paste-subs__translate';
  const translateId = `paste-translate-${Math.random().toString(36).slice(2, 8)}`;
  const translateLabel = document.createElement('label');
  translateLabel.className = 'paste-subs__translate-label';
  translateLabel.htmlFor = translateId;
  translateLabel.textContent = 'Translate into';
  const translateSelect = document.createElement('select');
  translateSelect.className = 'select paste-subs__select';
  translateSelect.id = translateId;
  const offOption = new Option('Off', '');
  const own = (navigator.language || 'en').split('-')[0];
  const ordered = [...new Set([own, ...LANGUAGES].filter((c) => LANGUAGES.includes(c)))];
  const rest = ordered.slice(1).map((code) => [code, languageName(code)]).sort((a, b) => a[1].localeCompare(b[1]));
  const options = ordered.length ? [[ordered[0], languageName(ordered[0])], ...rest] : [];
  translateSelect.replaceChildren(offOption, ...options.map(([code, name]) => new Option(name, code)));
  translateSelect.value = options.some(([code]) => code === targetLanguage) ? targetLanguage : '';
  targetLanguage = translateSelect.value;
  translateWrap.append(translateLabel, translateSelect);

  topRow.append(makeWrap, translateWrap);

  const aiNote = document.createElement('div');
  aiNote.className = 'paste-subs__note';
  const aiNoteText = span('', 'Translation needs an AI model. ');
  const aiSettingsLink = document.createElement('button');
  aiSettingsLink.type = 'button';
  aiSettingsLink.className = 'paste-subs__link';
  aiSettingsLink.textContent = 'Settings';
  aiSettingsLink.addEventListener('click', () => {
    showSettings(true);
    document.getElementById('settings-ai').scrollIntoView({ block: 'start' });
  });
  aiNote.append(aiNoteText, aiSettingsLink);

  subtitlesBox.append(topRow, aiNote);

  const saves = document.createElement('div');
  saves.className = 'card__save';
  const caption = document.createElement('p');
  caption.className = 'paste-subs__caption';

  let pickedChoice = choices[0];
  function syncSubtitlesUi() {
    const audioOnly = isAudioChoice(pickedChoice);
    subtitlesBox.hidden = audioOnly;
    aiNote.hidden = audioOnly || !targetLanguage || Boolean(translator);
    const text = audioOnly ? '' : pipelineCaption({ makeSubtitles, targetLanguage, languageName });
    caption.textContent = text;
    caption.hidden = !text;
  }

  makeInput.addEventListener('change', () => {
    makeSubtitles = makeInput.checked;
    syncSubtitlesUi();
  });
  translateSelect.addEventListener('change', () => {
    targetLanguage = translateSelect.value;
    remember('chaya.paste.translateTo', targetLanguage);
    syncSubtitlesUi();
  });

  const radios = choices.map((choice, i) => {
    const radio = document.createElement('button');
    radio.type = 'button';
    radio.className = 'choice pressable';
    radio.setAttribute('role', 'radio');
    radio.append(span('choice__ring', ''), span('choice__label', choice.label), span('choice__detail num', choice.detail));
    radio.addEventListener('click', () => pick(i));
    list.append(radio);
    const button = downloadButton(
      () => save(choice, buildSubtitlePlan({ choice, makeSubtitles, targetLanguage })),
      `Save ${choice.label}`,
      state,
    );
    saves.append(button);
    return { radio, button };
  });
  function pick(at, focus = false) {
    pickedChoice = choices[at];
    radios.forEach(({ radio, button }, i) => {
      radio.setAttribute('aria-checked', String(i === at));
      radio.tabIndex = i === at ? 0 : -1;
      button.hidden = i !== at;
    });
    syncSubtitlesUi();
    if (focus) radios[at].radio.focus();
  }
  // A radio group's keys: the arrows move the choice, as Windows' own do
  list.addEventListener('keydown', (e) => {
    const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[e.key];
    if (!step) return;
    e.preventDefault();
    const at = radios.findIndex(({ radio }) => radio.getAttribute('aria-checked') === 'true');
    pick((at + step + radios.length) % radios.length, true);
  });
  pick(Math.max(0, firstPick(choices)));
  return [list, subtitlesBox, saves, caption];
}

function showFailed(card, lookup, failed) {
  card.classList.add('card--failed');
  const meta = card.querySelector('.card__meta');
  if (lookup.place) {
    meta.setAttribute('role', 'status');
    meta.setAttribute('aria-live', 'polite');
  }
  meta.textContent = failed.message;
  const state = card.querySelector('.card__state');
  state.replaceChildren();
  const actions = document.createElement('div');
  actions.className = 'card__actions';
  const viewWholePlaylist = () =>
    pill('View whole playlist', () =>
      showPlaylist({
        kind: 'playlist',
        playlistKind: 'playlist',
        id: lookup.playlist.id,
        url: `https://www.youtube.com/playlist?list=${lookup.playlist.id}`,
        site: 'YouTube',
      }),
    );
  if (RETRYABLE.has(failed.reason)) actions.append(pill('Try again', () => lookup.again()));
  if (failed.signIn === 'use' && lookup.withSignIn) {
    actions.append(pill('Use my sign-in', () => lookup.withSignIn(), true));
    if (lookup.playlist && !lookup.place) actions.append(viewWholePlaylist());
    if (lookup.openWebpage) actions.append(pill('Open webpage', () => lookup.openWebpage()));
    state.append(actions, paragraph(
      `This uses the ${lookup.site} account you're signed in to in Chaya's browser. Some sites limit accounts ` +
        'that download a lot, so it is only done when you ask.',
      'card__note',
    ));
    return;
  }
  if (failed.signIn === 'signInFirst' && lookup.signInFirst) {
    actions.append(pill(`Sign in to ${lookup.site}`, () => lookup.signInFirst(), true));
    if (lookup.playlist && !lookup.place) actions.append(viewWholePlaylist());
    if (lookup.openWebpage) actions.append(pill('Open webpage', () => lookup.openWebpage()));
    state.append(actions, paragraph(
      `Sign in to ${lookup.site} in Chaya's browser. Once you're signed in, this link is looked up there again.`,
      'card__note',
    ));
    return;
  }
  if (lookup.playlist && !lookup.place) actions.append(viewWholePlaylist());
  if (lookup.openWebpage) actions.append(pill('Open webpage', () => lookup.openWebpage()));
  if (actions.childElementCount) state.append(actions);
}

function pill(text, onClick, primary = false) {
  const button = document.createElement('button');
  button.type = 'button';
  button.className = primary ? 'pill pill--primary glass pressable' : 'pill glass pressable';
  button.textContent = text;
  button.addEventListener('click', onClick);
  return button;
}

let findings = 0;

/** "Finding…": the mark, its stream light crossing the sun, beside the words. It stops itself once removed. */
function finding(text) {
  const pill = span('finding glass', '');
  pill.setAttribute('role', 'status');
  pill.insertAdjacentHTML('beforeend', markMarkup(`finding-${++findings}`, { size: 16, label: '' }));
  pill.append(span('finding__text', text));
  // Started once the pill is on the page, which its caller does next; not at all if it has gone again by then
  requestAnimationFrame(() => {
    if (pill.isConnected) mountMark(pill.querySelector('.mark'), { blink: false }).set({ mode: 'unknown', p: 0 });
  });
  return pill;
}

function span(className, text) {
  const el = document.createElement('span');
  el.className = className;
  el.textContent = text;
  return el;
}

function paragraph(text, className = '') {
  const el = document.createElement('p');
  el.className = className;
  el.textContent = text;
  return el;
}

function count(n, word) {
  return n === 0 ? '' : `${n} ${word}${n === 1 ? '' : 's'}`;
}

/** Markup for a decorative sprite icon, hidden from assistive technology. */
function iconMarkup(id) {
  return `<svg aria-hidden="true"><use href="#${id}"/></svg>`;
}

// ── Downloading ─────────────────────────────────────────────────────────────────────────────

const dlTemplate = document.getElementById('dl-template');
const rowTemplate = document.getElementById('row-template');
const downloadList = document.getElementById('download-list');
const downloadsEmpty = document.getElementById('downloads-empty');
const downloadsSection = document.querySelector('.downloads');

/** Every download the window knows, by id, as the app last described it. */
const tasks = new Map();

// Chaya's mark in the title bar: the line draws as the downloads go, and the twin, the copy, comes out as they arrive
const topMark = mountMark(document.querySelector('.top__brand .mark'));
/** The downloads in this run (mark-state.js): its progress counts the ones finished in it, so it never steps back */
let markRun = new Set();
function showMark() {
  markRun = nextRun(markRun, tasks.values());
  topMark.set(markState(tasks.values(), navigator.onLine, markRun));
}
addEventListener('online', showMark);
addEventListener('offline', showMark);
showMark();

/** How making each video's subtitles is getting on (`speech.rs`'s JobView), by download. */
const speechJobs = new Map();
const pipelineStates = new Map();
/** The Download buttons on show, each with the downloads it started (a post's "Save all" starts several). */
const buttons = new Set();
/** Set while a button follows the app's events, so it does not send them back as clicks. */
let following = false;

/**
 * A Download button: `start` starts what it saves (resolving to the downloads it started), and the button pauses
 * and resumes them and follows them as they run: the pill becomes a ring with the percentage, then a check. A
 * failure to start is written into `state`.
 */
function downloadButton(start, label, state, { accessibleSubject } = {}) {
  const el = dlTemplate.content.firstElementChild.cloneNode(true);
  const entry = { ids: [], button: null };
  entry.button = new DownloadButton(el, {
    label,
    accessibleSubject,
    onEvent: async (event) => {
      if (following) return;
      if (event === 'start') {
        state.querySelector('.card__error')?.remove();
        try {
          const started = await start();
          entry.ids = started.map((t) => t.id);
          // Events about these downloads may have come before this answer, and are newer than it.
          started.filter((t) => !tasks.has(t.id)).forEach(taskChanged);
          follow(entry);
        } catch (message) {
          entry.button.send('fail');
          state.append(paragraph(String(message), 'card__error'));
        }
      } else if (event === 'pause') {
        entry.ids.forEach((id) => tauri.core.invoke('pause_download', { id }));
      } else if (event === 'resume') {
        entry.ids.forEach((id) => tauri.core.invoke('resume_download', { id }));
      } else if (event === 'reset') {
        entry.ids = [];
      }
    },
  });
  buttons.add(entry);
  return el;
}

/** Brings a button in line with its downloads: their total progress, paused, failed or all saved. */
function follow(entry) {
  const mine = entry.ids.map((id) => tasks.get(id)).filter(Boolean);
  if (!mine.length) return;
  following = true;
  const { button } = entry;
  const states = new Set(mine.map((t) => t.state));
  if (states.has('failed')) button.send('fail');
  else if (mine.every((t) => t.state === 'completed')) button.send('complete');
  else if (mine.every((t) => t.state === 'paused')) button.send('pause');
  else {
    // Started again from the list (Try again) while the button had gone back to its pill.
    if (button.state === 'idle') button.send('start');
    button.send('resume');
    const archive = mine.length === 1 ? mine[0].archive : null;
    const total = mine.reduce((sum, t) => sum + (t.total ?? 0), 0);
    const done = mine.reduce((sum, t) => sum + t.done, 0);
    // An account's ZIP counts in files: its size is not known until the end.
    if (archive) button.setProgress(archive.found ? archive.saved / archive.found : 0);
    else if (total > 0) button.setProgress(done / total);
  }
  following = false;
}

function taskChanged(task) {
  const known = tasks.get(task.id);
  tasks.set(task.id, { ...task, speed: known?.speed ?? 0 });
  renderRow(task.id);
  if (known?.state !== task.state) arrange();
  if (known?.title !== task.title || known?.fileName !== task.fileName || known?.state !== task.state) findAgain();
  showNarrowing();
  countRunning();
  for (const entry of buttons) {
    if (!entry.button.el.isConnected) buttons.delete(entry);
    else if (entry.ids.includes(task.id)) follow(entry);
  }
}

function taskProgress({ id, done, total, bytesPerSecond }) {
  const task = tasks.get(id);
  if (!task) return;
  Object.assign(task, { done, total, speed: bytesPerSecond });
  renderRow(id);
  showMark();
  for (const entry of buttons) if (entry.ids.includes(id)) follow(entry);
}

function taskRemoved(id) {
  fileActionNotices.clear(id);
  tasks.delete(id);
  downloadList.querySelector(`[data-id="${id}"]`)?.remove();
  findAgain();
  arrange();
  showNarrowing();
  showEmpty();
  countRunning();
  // A button whose downloads were all cancelled goes back to its pill; a saved one stays saved, as the file does.
  for (const entry of buttons) {
    if (!entry.ids.includes(id)) continue;
    entry.ids = entry.ids.filter((other) => other !== id);
    if (entry.ids.length) {
      follow(entry);
    } else {
      following = true;
      entry.button.send('cancel');
      following = false;
    }
  }
}

/** The top row's Library button says how many downloads are under way. */
function countRunning() {
  const running = [...tasks.values()].filter((t) => t.state === 'downloading' || t.state === 'queued').length;
  const libraryPlace = document.getElementById('place-library');
  const badge = libraryPlace.querySelector('.place__badge');
  badge.hidden = running === 0;
  if (running === 0) {
    badge.replaceChildren();
    libraryPlace.title = 'Library: everything you have saved';
  } else {
    badge.replaceChildren(String(running), span('sr-only', runningBadgeSuffix(running)));
    libraryPlace.title = `Library: ${running}${runningBadgeSuffix(running)}`;
  }
  showMark();
  showLibrary();
}

/** The section's title: "Library" in the Library, with what it holds; on Home, "Under way", and nothing at all when
 * nothing is. */
function showTitles() {
  const library = inLibrary();
  const { saved, bytes } = libraryTotals(tasks.values());
  document.getElementById('downloads-title').textContent = library ? 'Library' : 'Under way';
  const sub = document.getElementById('downloads-sub');
  sub.textContent = library && saved ? `${count(saved, 'download')} saved${bytes ? ` · ${fileSize(bytes)}` : ''} · everything stays on this PC` : '';
  sub.hidden = !sub.textContent;
  downloadsSection.classList.toggle('downloads--quiet', !library && ![...tasks.values()].some(underWay));
}

function syncLibraryRail() {
  const rail = document.getElementById('library-rail');
  const sources = document.getElementById('library-sources');
  const totals = document.getElementById('library-totals');
  rail.hidden = !inLibrary() || (sources.hidden && totals.hidden);
}

/** The Library's sources column inside the Library: where its downloads came from; one chosen narrows it to those. */
function showSources() {
  const box = document.getElementById('library-sources');
  const activeEl = box.contains(document.activeElement) ? document.activeElement : null;
  const activeSite = activeEl?.dataset.site ?? null;
  const list = sourcesOf(tasks.values(), SITES, narrowing.site);
  box.hidden = !inLibrary() || list.length < 2;
  syncLibraryRail();
  const key = list.map((s) => `${s.site}:${s.count}${s.chosen ? '*' : ''}`).join(' ');
  if (box.dataset.key === key) {
    if (activeEl && box.hidden) {
      const libraryPlace = document.getElementById('place-library');
      if (libraryPlace && libraryPlace.offsetParent !== null) libraryPlace.focus();
    }
    return;
  }
  box.dataset.key = key;
  box.querySelector('ul').replaceChildren(
    ...list.map(({ site, name, count: n, chosen }) => {
      const li = document.createElement('li');
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'library__source pressable';
      button.dataset.site = site;
      button.setAttribute('aria-pressed', String(chosen));
      button.append(span('', name), span('library__count num', String(n)));
      // Pressed again, it lets go
      button.addEventListener('click', () => narrow({ site: chosen ? null : site }));
      li.append(button);
      return li;
    }),
  );
  if (activeEl) {
    const again = activeSite != null ? box.querySelector(`[data-site="${CSS.escape(activeSite)}"]`) : null;
    const first = !box.hidden ? [...box.querySelectorAll('button')].find((b) => b.offsetParent !== null) : null;
    const target = [again, first, document.getElementById('place-library')].find((el) => el && el.offsetParent !== null);
    target?.focus();
  }
}

/** The Library column's foot: how many downloads are saved, and the room they take. */
function showLibrary() {
  const { saved, bytes } = libraryTotals(tasks.values());
  const foot = document.getElementById('library-totals');
  foot.hidden = !inLibrary() || saved === 0;
  foot.querySelector('.library__saved').textContent = `${saved} saved`;
  foot.querySelector('.library__bytes').textContent = bytes ? fileSize(bytes) : '';
  syncLibraryRail();
  showTitles();
}

const ROW_ICON = { video: 'i-video', audio: 'i-audio', picture: 'i-post', archive: 'i-zip', file: 'i-file' };

/** Rows taken off the list, or downloads cancelled, waiting out their Undo (notices.js, afterUndo): hidden till then. */
const leaving = new Map();
/** How long Undo can take a ✕ back: less than a notice stays up, so it is there to press. */
const UNDO_MS = 6000;

/** The row's ✕, with a notice saying what it did and Undo; done once the notice's moment is over. */
function removeLater(id) {
  const task = tasks.get(id);
  if (!task || leaving.has(id)) return;
  fileActionNotices.clear(id);
  const completed = task.state === 'completed';
  let toast = null;
  const pending = afterUndo(() => {
    leaving.delete(id);
    if (toast) dismiss(toast);
    tauri.core.invoke(completed ? 'remove_download' : 'cancel_download', { id }).catch(() => renderRow(id));
  }, UNDO_MS);
  leaving.set(id, pending);
  renderRow(id);
  toast = noticeFor(null, {
    text: completed ? `Took “${task.fileName}” off the list` : `Cancelled “${task.fileName}”`,
    detail: completed ? 'The file stays where it is.' : 'What arrived is deleted.',
    action: 'Undo',
    onAction: () => {
      if (!pending.undo()) return;
      leaving.delete(id);
      renderRow(id);
    },
  });
}

function renderRow(id) {
  const task = tasks.get(id);
  let row = downloadList.querySelector(`[data-id="${id}"]`);
  if (!row) {
    row = rowTemplate.content.firstElementChild.cloneNode(true);
    row.dataset.id = id;
    row.querySelector('.row__thumb use').setAttribute('href', `#${ROW_ICON[task.kind] ?? 'i-video'}`);
    row.querySelector('.row__title').addEventListener('click', () => {
      if (tasks.get(id)?.state === 'completed') openSaved(id);
    });
    row.querySelector('.row__main').addEventListener('click', () => mainAction(id));
    row.querySelector('.row__close').addEventListener('click', () => removeLater(id));
    // Newest first, as the app lists them.
    const newer = [...downloadList.children].find((r) => Number(r.dataset.id) < id);
    downloadList.insertBefore(row, newer ?? null);
  }

  // Its picture once, and again once it is saved: a saved video's poster is made from the file.
  const covered = task.state === 'completed' ? 'saved' : 'site';
  if (row.dataset.covered !== covered) {
    row.dataset.covered = covered;
    const img = row.querySelector('.row__thumb img');
    showCover(img, task, () => img.removeAttribute('src'));
  }
  const subStage = rowSubtitleStage({
    task,
    speechJob: speechJobs.get(task.id),
    translateJob: translateJobs.get(task.id),
    pipeline: pipelineStates.get(task.id),
    speechText,
    translatingText,
    languageName,
  });
  row.dataset.state = subStage?.active ? 'downloading' : subStage?.failed ? 'failed' : task.state;
  const titleButton = row.querySelector('.row__title');
  titleButton.textContent = task.fileName;
  titleButton.disabled = task.state !== 'completed';
  row.querySelector('.row__meta').textContent = subStage ? subStage.text : metaOf(task);
  const share = shareOf(task);
  const percent = subStage
    ? subStage.percent
    : share === null
      ? null
      : Math.min(99, Math.floor(share * 100));
  row.querySelector('.row__pct').textContent =
    (subStage?.active || task.state === 'downloading' || task.state === 'paused') && percent !== null
      ? `${percent}%`
      : '';
  row.querySelector('.row__bar > span').style.setProperty('--p', String(percent ?? 0));

  const main = row.querySelector('.row__main');
  const action = subStage?.action
    ? [subStage.action[0], subStage.action[1]]
    : {
        downloading: ['i-pause', 'Pause'],
        queued: ['i-pause', 'Pause'],
        paused: ['i-play', 'Resume'],
        completed: ['i-folder', 'Show in folder'],
        failed: task.retryable ? ['i-retry', 'Try again'] : null,
      }[task.state];
  main.hidden = !action;
  if (action) {
    main.querySelector('use').setAttribute('href', `#${action[0]}`);
    main.setAttribute('aria-label', action[1]);
    main.title = action[1];
  }
  const close = row.querySelector('.row__close');
  const closeLabel = task.state === 'completed' ? 'Remove from the list (the file stays)' : 'Cancel and delete what arrived';
  close.setAttribute('aria-label', closeLabel);
  close.title = closeLabel;
  row.hidden = !keeps(task);
  showEmpty();
}

const fileActionNotices = keyedNoticeSlot(dismiss);

function fileActionDetail(id) {
  const task = tasks.get(id);
  return task?.fileName || task?.title || '';
}

function fileActionFailed(id, message) {
  const prev = fileActionNotices.get(id);
  const refocus = Boolean(prev?.isConnected && !prev.classList.contains('is-leaving') && prev.contains(document.activeElement));
  fileActionNotices.clear(id);
  const toast = noticeFor(null, { text: String(message), detail: fileActionDetail(id), failed: true });
  fileActionNotices.put(id, toast);
  if (refocus) toast.querySelector('button')?.focus();
}

function openDownloadFile(id) {
  return tauri.core.invoke('open_download', { id }).then(
    () => fileActionNotices.clear(id),
    (message) => fileActionFailed(id, message),
  );
}

function showDownloadFile(id) {
  return tauri.core.invoke('show_download', { id }).then(
    () => fileActionNotices.clear(id),
    (message) => fileActionFailed(id, message),
  );
}

function mainAction(id) {
  const task = tasks.get(id);
  const subStage = rowSubtitleStage({
    task,
    speechJob: speechJobs.get(id),
    translateJob: translateJobs.get(id),
    pipeline: pipelineStates.get(id),
    speechText,
    translatingText,
    languageName,
  });
  if (subStage?.action?.[2]) {
    tauri.core.invoke(subStage.action[2], { id });
    return;
  }
  const command = {
    downloading: 'pause_download',
    queued: 'pause_download',
    paused: 'resume_download',
    completed: 'show_download',
    failed: 'retry_download',
  }[task?.state];
  if (command === 'show_download') showDownloadFile(id);
  else if (command) tauri.core.invoke(command, { id });
}

function metaOf(task) {
  const sizes = task.total ? `${fileSize(task.done)} of ${fileSize(task.total)}` : fileSize(task.done);
  switch (task.state) {
    case 'queued':
      return 'Waiting for another download to finish';
    case 'downloading': {
      // An account's ZIP: first its posts are found, then saved one by one, then packed.
      if (task.archive?.listing) {
        return task.archive.found ? `Finding posts · ${count(task.archive.found, 'file')} so far` : 'Finding posts';
      }
      if (task.archive) {
        const { found, saved } = task.archive;
        if (saved >= found) return 'Making the ZIP';
        const parts = [`${saved} of ${count(found, 'file')}`, fileSize(task.done)];
        if (task.speed > 0) parts.push(`${fileSize(task.speed)}/s`);
        return parts.join(' · ');
      }
      if (task.step === 'finding') return 'Finding video…';
      if (task.step === 'joining') return 'Joining picture and sound';
      // A stream arrives as pieces, then becomes one file.
      if (task.step === 'saving') {
        if (task.kind === 'audio') return 'Saving as M4A';
        return task.fileName.toLowerCase().endsWith('.webm') ? 'Saving as WebM' : 'Saving as MP4';
      }
      const parts = [sizes];
      // A quality whose picture and sound come apart: which of the two is on its way.
      if (task.step === 'picture') parts.unshift('Picture');
      if (task.step === 'sound') parts.unshift('Sound');
      if (task.speed > 0) {
        parts.push(`${fileSize(task.speed)}/s`);
        if (task.total) parts.push(`${timeLeft((task.total - task.done) / task.speed)} left`);
      }
      return parts.join(' · ');
    }
    case 'paused':
      return `Paused · ${sizes}`;
    case 'completed': {
      const job = speechJobs.get(task.id);
      if (job && !['done', 'failed'].includes(job.state)) return speechText(job);
      // The person's own file is listed where it is, not saved by Chaya.
      return `${task.own ? 'On this PC' : 'Saved'} · ${fileSize(task.total ?? task.done)} · ${task.folder.split(/[\\/]/).pop()}`;
    }
    case 'failed':
      return task.error ?? 'The download failed.';
    default:
      return '';
  }
}

/** "48.0 MB", as the app writes sizes everywhere. */
function fileSize(bytes) {
  const units = [['GB', 1024 ** 3], ['MB', 1024 ** 2], ['KB', 1024]];
  for (const [unit, size] of units) if (bytes >= size) return `${(bytes / size).toFixed(1)} ${unit}`;
  return `${Math.round(bytes)} B`;
}

function timeLeft(seconds) {
  const s = Math.max(1, Math.round(seconds));
  if (s < 60) return `${s} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min ${s % 60} s`;
  return `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min`;
}

function showEmpty() {
  downloadsEmpty.hidden = tasks.size > 0;
}

// ── Narrowing the list ──────────────────────────────────────────────────────────────────────
//
// As the phone's library: a kind, a site (`core::library`) and words in the name, each optional, all together.

const KINDS = [['video', 'Videos'], ['picture', 'Pictures'], ['audio', 'Audio'], ['archive', 'ZIPs'], ['file', 'Files']];
const SITES = [['youtube', 'YouTube'], ['instagram', 'Instagram'], ['tiktok', 'TikTok'], ['x', 'X'], ['pinterest', 'Pinterest'], ['other', 'Other'], ['pc', 'This PC']];
const narrowing = { kind: null, site: null, words: '' };
const narrowEl = document.getElementById('downloads-narrow');
const findField = document.getElementById('downloads-find-field');
const findInput = document.getElementById('downloads-find');
const downloadsNone = document.getElementById('downloads-none');
const downloadsClosest = document.getElementById('downloads-closest');

// ── Searching what is said, and your own videos ──
//
// The find box also searches every saved video's lines (search.js); a line found opens the player there. Videos and
// sounds dropped on the window, or picked with *Add from this PC*, are listed where they are (own.js).

/** The downloads the chips' kind and site keep, whose names and lines are what is searched; null for all. */
const chosen = () =>
  narrowing.kind || narrowing.site
    ? [...tasks.values()]
        .filter((t) => (!narrowing.kind || t.kind === narrowing.kind) && (!narrowing.site || t.site === narrowing.site))
        .map((t) => t.id)
    : null;

/** Of those, the ones the view shows (the grid, only what is saved), so nothing out of sight is a match in its place. */
const inView = () => {
  const saved = [...tasks.values()].filter((t) => t.state === 'completed').map((t) => t.id);
  if (view !== 'grid' || !saved.length) return chosen();
  const among = chosen() && new Set(chosen());
  return among ? saved.filter((id) => among.has(id)) : saved;
};

const names = nameSearch({
  invoke: (command, args) => tauri.core.invoke(command, args),
  among: inView,
  changed: () => showKept(),
});

const said = lineSearch({
  invoke: (command, args) => tauri.core.invoke(command, args),
  box: document.getElementById('downloads-lines'),
  among: inView,
  open: (id, from) => openPlayer(id, from),
  clock,
  languageName,
  changed: () => showNarrowing(),
});

/** Finds the find box's words again, as the downloads or the view changed. The names and the lines go together: the lines
 * nearest to the words are looked for only while no name holds the words as typed. */
function findAgain() {
  names.again();
  said.again();
}

ownVideos({
  tauri,
  drop: document.getElementById('drop'),
  button: document.getElementById('downloads-add'),
  note: document.getElementById('own-note'),
  added: (list) => list.filter((t) => !tasks.has(t.id)).forEach(taskChanged),
  open: (id) => openSaved(id),
  // What was just added is in the Library, from Home or from a page
  shown: () => showDownloads(true),
});

/** Whether the Library is shown (over Home or over a page): its narrowing applies there only. */
function inLibrary() {
  return document.body.classList.contains('showing-downloads');
}

function keeps(task) {
  if (leaving.has(task.id)) return false;
  if (!inLibrary()) return underWay(task);
  if (narrowing.kind && task.kind !== narrowing.kind) return false;
  if (narrowing.site && task.site !== narrowing.site) return false;
  return names.keeps(task.id);
}

/** One group of chips: only the values the downloads have (and the one chosen), and only when that is two or more. */
function chips(group, field, options) {
  const activeEl = group.contains(document.activeElement) ? document.activeElement : null;
  const activeValue = activeEl?.dataset.value ?? null;
  const present = new Set([...tasks.values()].map((t) => t[field]));
  const shown = options.filter(([value]) => present.has(value) || narrowing[field] === value);
  group.hidden = shown.length < 2;
  const key = shown.map(([value]) => value + (narrowing[field] === value ? '*' : '')).join(' ');
  if (group.dataset.key === key) {
    if (activeEl && group.hidden) {
      const target = [document.getElementById('downloads-find'), document.getElementById('place-library')].find(
        (el) => el && el.offsetParent !== null,
      );
      target?.focus();
    }
    return;
  }
  group.dataset.key = key;
  group.replaceChildren(
    ...shown.map(([value, label]) => {
      const chip = document.createElement('button');
      chip.type = 'button';
      chip.className = 'chip pressable';
      chip.dataset.value = value;
      chip.textContent = label;
      chip.setAttribute('aria-pressed', String(narrowing[field] === value));
      // Pressed again, it lets go.
      chip.addEventListener('click', () => narrow({ [field]: narrowing[field] === value ? null : value }));
      return chip;
    }),
  );
  if (activeEl) {
    const again = activeValue != null ? group.querySelector(`[data-value="${CSS.escape(activeValue)}"]`) : null;
    const first = !group.hidden ? [...group.querySelectorAll('button')].find((b) => b.offsetParent !== null) : null;
    const target = [again, first, document.getElementById('downloads-find'), document.getElementById('place-library')].find(
      (el) => el && el.offsetParent !== null,
    );
    target?.focus();
  }
}

function showNarrowing() {
  const kinds = document.getElementById('narrow-kind');
  chips(kinds, 'kind', KINDS);
  narrowEl.hidden = kinds.hidden;
  showSources();
  showTitles();
  // With one saved video, the box still finds what is said in it.
  const saidIn = [...tasks.values()].some((t) => t.state === 'completed' && (t.kind === 'video' || t.kind === 'audio'));
  findField.hidden = tasks.size < 2 && !narrowing.words && !saidIn;
  const kept = [...tasks.values()].filter(keeps).length;
  downloadsNone.hidden = !inLibrary() || tasks.size === 0 || kept > 0 || said.shown > 0 || said.failed;
  downloadsClosest.hidden = !inLibrary() || kept === 0 || !names.closest;
  // The grid holds what was saved: offered once something has been.
  viewSwitch.hidden = ![...tasks.values()].some((t) => t.state === 'completed');
  showView(viewSwitch.hidden ? 'list' : view, false);
}

function narrow(change) {
  Object.assign(narrowing, change);
  names.run(narrowing.words);
  said.run(narrowing.words);
  showKept();
}

/** Shows the downloads the narrowing keeps, and puts the rest away. */
function showKept() {
  for (const row of downloadList.querySelectorAll('.row')) {
    const task = tasks.get(Number(row.dataset.id));
    row.hidden = !task || !keeps(task);
  }
  hideEmptySections();
  showNarrowing();
  renderGrid();
}

// ── Sections ────────────────────────────────────────────────────────────────────────────────
//
// As the phone's list: what runs, what needs attention, then the days things were saved on (`core::library`), in
// this PC's time zone. Asked for again when a download changes state, and as the day turns.

let arranging = 0;
let arrangedDay = new Date().toDateString();

function arrange() {
  cancelAnimationFrame(arranging);
  arranging = requestAnimationFrame(async () => {
    arrangedDay = new Date().toDateString();
    const sections = await tauri.core.invoke('download_sections', { offset: -new Date().getTimezoneOffset() }).catch(() => null);
    if (!sections) return;
    const heads = new Map([...downloadList.querySelectorAll('.list__head')].map((h) => [h.textContent, h]));
    const order = [];
    for (const section of sections) {
      let head = heads.get(section.title);
      if (!head) {
        head = document.createElement('li');
        head.className = 'list__head';
        head.textContent = section.title;
      }
      // A day of saved downloads, which Home leaves to the Library
      head.toggleAttribute('data-saved', section.ids.every((id) => tasks.get(id)?.state === 'completed'));
      order.push(head, ...section.ids.map((id) => downloadList.querySelector(`.row[data-id="${id}"]`)).filter(Boolean));
    }
    // Moved only when the order changed, so a row being pointed at stays where it is.
    const now = [...downloadList.children];
    if (order.length !== now.length || order.some((node, i) => node !== now[i])) downloadList.replaceChildren(...order);
    hideEmptySections();
    renderGrid();
    showHome();
  });
}

// ── The grid ────────────────────────────────────────────────────────────────────────────────
//
// As the phone's library: what was saved, as square tiles. A picture shows itself (served to this window only, by
// the download's number: `saved_picture` in lib.rs), a video the poster its site gave, a post's files one tile with
// their count (`core::library::tiles`). A picture or a post opens in the viewer; anything else in its own program.

const viewSwitch = document.getElementById('downloads-view');
const gridWrap = document.getElementById('download-grid-wrap');
const grid = document.getElementById('download-grid');
const gridRunning = document.getElementById('grid-running');
const SVG = 'http://www.w3.org/2000/svg';
let view = 'list';
try {
  if (localStorage.getItem('chaya.downloads.view') === 'grid') view = 'grid';
} catch {}

/** The address of saved picture `id`, which only this window can open. */
function savedPicture(id) {
  return tauri.core.convertFileSrc(String(id), 'chaya-file');
}

function icon(id) {
  const svg = document.createElementNS(SVG, 'svg');
  const use = document.createElementNS(SVG, 'use');
  use.setAttribute('href', `#${id}`);
  svg.append(use);
  return svg;
}

/** A tile or a page without a picture: its kind's icon over its name. */
function named(task) {
  const el = document.createElement('span');
  el.className = 'tile__name';
  el.append(icon(ROW_ICON[task.kind] ?? 'i-video'), span('', task.title || task.fileName));
  return el;
}

/** What may show a download, best first: the picture itself; for a saved video, the poster made from it; the
 * site's thumbnail (which may have stopped working). */
function coversOf(task) {
  if (task.kind === 'picture') return task.state === 'completed' ? [savedPicture(task.id)] : [];
  const covers = task.kind === 'video' && task.state === 'completed' ? [posterOf(task.id)] : [];
  if (task.thumbnail?.startsWith('https://')) covers.push(task.thumbnail);
  return covers;
}

/** Shows in `img` the first of `task`'s covers that loads, or calls `onNone`. A saved video whose poster isn't made
 * yet has it made, and every picture of it shows the poster once it is. */
function showCover(img, task, onNone) {
  const covers = coversOf(task);
  let at = 0;
  img.dataset.cover = String(task.id);
  img.alt = '';
  img.referrerPolicy = 'no-referrer';
  img.onerror = () => {
    if (covers[at] === posterOf(task.id)) makePoster(task.id);
    at += 1;
    if (at < covers.length) img.src = covers[at];
    else {
      img.onerror = null;
      onNone();
    }
  };
  if (covers.length) img.src = covers[0];
  else onNone();
}

function image(task, onNone) {
  const img = new Image();
  // Chaya's own pictures are served readable to this window (for the card's glow); a site's thumbnail is not asked
  // to be, as it would not load at all from a site that does not allow it
  if (coversOf(task)[0]?.includes('chaya-file')) img.crossOrigin = 'anonymous';
  img.loading = 'lazy';
  img.decoding = 'async';
  // A picture missing now may come later (a video's poster, made once it is first asked for, after which every
  // picture of it is shown again): so the picture is kept, hidden, where it goes, and shows when it loads, in place of
  // whatever stood in for it.
  img.addEventListener('load', () => {
    img.hidden = false;
    const standIn = img.nextElementSibling;
    if (standIn?.dataset.standsIn === String(task.id)) standIn.remove();
  });
  showCover(img, task, () => onNone(img));
  return img;
}

// ── Posters ──
//
// A saved video's poster is a frame of it, taken here (WebView2 plays what Chaya saves) and kept by the app beside the
// video's other data (`keep_poster`): a site's thumbnail address may stop working, and a video from a page has none.

/** Where saved video `id`'s poster is served (`chaya-file`, which answers 404 until it is made). */
function posterOf(id) {
  return tauri.core.convertFileSrc(`poster-${id}`, 'chaya-file');
}

/** The videos whose poster was tried this run, made or not (a file WebView2 can't play isn't tried again). */
const postersTried = new Set();
let posterLine = Promise.resolve();

function makePoster(id) {
  if (postersTried.has(id)) return;
  postersTried.add(id);
  // One at a time: each is a video opened to its middle.
  posterLine = posterLine.then(() => takePoster(id)).catch(() => {});
}

async function takePoster(id) {
  const video = document.createElement('video');
  video.muted = true;
  video.preload = 'auto';
  video.crossOrigin = 'anonymous';
  const ready = (event) =>
    new Promise((resolve, reject) => {
      video.addEventListener(event, resolve, { once: true });
      video.addEventListener('error', reject, { once: true });
      setTimeout(reject, 20000);
    });
  try {
    video.src = tauri.core.convertFileSrc(String(id), 'chaya-file');
    await ready('loadedmetadata');
    if (!video.videoWidth) return;
    // A tenth of the way in, past a title card, and no further than half a minute.
    video.currentTime = Math.min(30, (video.duration || 10) / 10);
    await ready('seeked');
    const scale = Math.min(1, 480 / video.videoWidth);
    const canvas = document.createElement('canvas');
    canvas.width = Math.round(video.videoWidth * scale);
    canvas.height = Math.round(video.videoHeight * scale);
    canvas.getContext('2d').drawImage(video, 0, 0, canvas.width, canvas.height);
    const jpeg = canvas.toDataURL('image/jpeg', 0.82).split(',')[1];
    await tauri.core.invoke('keep_poster', { id, jpeg });
    // Every picture of it, again: with the poster first, that is what loads now.
    const task = tasks.get(id);
    if (!task) return;
    for (const img of document.querySelectorAll(`img[data-cover="${id}"]`)) {
      showCover(img, task, () => {});
    }
  } finally {
    video.removeAttribute('src');
    video.load();
  }
}

/** A day's heading in the Library's grid, across the whole row. */
function dayHead(key, title) {
  const li = document.createElement('li');
  li.className = 'grid__day';
  li.dataset.key = key;
  li.setAttribute('role', 'heading');
  li.setAttribute('aria-level', '2');
  li.textContent = title;
  return li;
}

/** What a card says under its picture: the site, then how many files a post has, or the size. */
function cardMeta(task, files) {
  const site = SITES.find(([value]) => value === task.site)?.[1];
  const what = files > 1 ? count(files, task.kind === 'picture' ? 'picture' : 'file') : task.total ? fileSize(task.total) : '';
  return [site, what].filter(Boolean).join(' · ');
}

// ── The glow under a card ──
//
// Stage casts each card's shadow in its own picture's colour. Read from the pictures Chaya serves itself (a saved
// picture, a video's poster), which the window may read; a site's thumbnail can't be read, so its card keeps the
// plain shadow. One colour a download, kept for the run.

const glows = new Map();

function glowFrom(img, id, card) {
  if (glows.has(id)) return card.style.setProperty('--glow', glows.get(id));
  if (!img.src.includes('chaya-file')) return;
  try {
    const canvas = document.createElement('canvas');
    canvas.width = 8;
    canvas.height = 8;
    const g = canvas.getContext('2d', { willReadFrequently: true });
    g.drawImage(img, 0, 0, 8, 8);
    const px = g.getImageData(0, 0, 8, 8).data;
    let r = 0;
    let gr = 0;
    let b = 0;
    for (let i = 0; i < px.length; i += 4) {
      r += px[i];
      gr += px[i + 1];
      b += px[i + 2];
    }
    const n = px.length / 4;
    const rgb = `${Math.round(r / n)} ${Math.round(gr / n)} ${Math.round(b / n)}`;
    glows.set(id, rgb);
    card.style.setProperty('--glow', rgb);
  } catch {
    // Unreadable after all: the plain shadow stays.
  }
}

function tileFor({ key, ids }) {
  const li = document.createElement('li');
  li.className = 'grid__card';
  li.dataset.key = key;
  li.dataset.ids = ids.join(',');
  const cover = tasks.get(ids[0]);
  const name = cover.title || cover.fileName;
  const tile = document.createElement('button');
  tile.type = 'button';
  tile.className = 'tile pressable';
  tile.title = name;
  tile.setAttribute('aria-label', ids.length > 1 ? `${name}, ${ids.length} files` : name);
  if (coversOf(cover).length) {
    const img = image(cover, (missing) => {
      missing.hidden = true;
      const standIn = named(cover);
      standIn.dataset.standsIn = String(cover.id);
      missing.after(standIn);
    });
    img.addEventListener('load', () => glowFrom(img, cover.id, li));
    tile.append(img);
  } else tile.append(named(cover));
  if (cover.kind === 'video') {
    const play = span('tile__badge tile__badge--play', '');
    play.append(icon('i-play'));
    tile.append(play);
  }
  if (ids.length > 1) {
    const count = span('tile__badge tile__badge--count num', '');
    count.append(icon('i-post'), String(ids.length));
    tile.append(count);
  }
  tile.addEventListener('click', () => {
    const only = tasks.get(ids[0]);
    if (ids.length === 1 && only?.kind !== 'picture') openSaved(ids[0]);
    else openViewer(ids);
  });
  const caption = document.createElement('p');
  caption.className = 'card__caption';
  caption.append(span('card__name', name), span('card__meta', cardMeta(cover, ids.length)));
  li.append(tile, caption);
  return li;
}

let gridding = 0;
function renderGrid() {
  if (view !== 'grid') return;
  cancelAnimationFrame(gridding);
  gridding = requestAnimationFrame(async () => {
    const kept = [...tasks.values()].filter(keeps).map((t) => t.id);
    const days = await tauri.core
      .invoke('library_tiles', { kept, offset: -new Date().getTimezoneOffset() })
      .catch(() => null);
    if (!days) return;
    // A tile that holds the same files stays as it is, so its picture is not loaded again; so does a day's heading.
    const shown = new Map([...grid.children].map((li) => [li.dataset.key, li]));
    const next = days.flatMap((day) => {
      const key = `day:${day.title}`;
      const head = shown.get(key) ?? dayHead(key, day.title);
      return [
        head,
        ...day.tiles.map((tile) => {
          const old = shown.get(tile.key);
          return old && old.dataset.ids === tile.ids.join(',') ? old : tileFor(tile);
        }),
      ];
    });
    const now = [...grid.children];
    if (next.length !== now.length || next.some((li, i) => li !== now[i])) grid.replaceChildren(...next);
    // The grid shows what was saved; what is still on its way is followed in the list.
    const running = [...tasks.values()].filter((t) => ['queued', 'downloading', 'paused'].includes(t.state)).length;
    gridRunning.hidden = running === 0;
    gridRunning.textContent = `${count(running, 'download')} still on the way · Show the list`;
  });
}

function showView(next, remember = true) {
  if (remember) {
    view = next;
    try {
      localStorage.setItem('chaya.downloads.view', next);
    } catch {}
  }
  for (const b of viewSwitch.querySelectorAll('button')) b.setAttribute('aria-pressed', String(b.dataset.view === next));
  // Home lists what is under way, as rows; the grid is the Library's
  const shown = inLibrary() ? next : 'list';
  downloadList.hidden = shown === 'grid';
  gridWrap.hidden = shown !== 'grid';
  if (shown === 'grid') renderGrid();
}

viewSwitch.addEventListener('click', (e) => {
  const choice = e.target.closest('[data-view]')?.dataset.view;
  if (choice) chooseView(choice);
});
gridRunning.addEventListener('click', () => chooseView('list'));

/** Shows the view chosen, and finds the find box's words again: the grid holds only what is saved. */
function chooseView(choice) {
  showView(choice);
  findAgain();
}

// ── Home (Stage) ────────────────────────────────────────────────────────────────────────────
//
// Under the address bar: the video to carry on with (`continue_watching`: the one stopped part way most recently), or,
// with none, the newest saved video, filling the top; what is under way; then the newest saved, as the Library's
// cards. Asked for again as the downloads change and as the player closes.

const hero = document.getElementById('home-hero');
const recent = document.getElementById('home-recent');
const recentCards = document.getElementById('recent-cards');
const RECENT_CARDS = 5;
let heroId = null;
let shelfFits = RECENT_CARDS;

// The shelf is one row: as many cards as its width holds, counted again as the window is resized
function fitsOnShelf() {
  const style = getComputedStyle(recentCards);
  return shelfColumns(
    recentCards.clientWidth,
    parseFloat(style.getPropertyValue('--shelf-card')),
    parseFloat(style.columnGap) || 0,
    RECENT_CARDS,
  );
}
new ResizeObserver(() => {
  const fits = fitsOnShelf();
  if (fits !== shelfFits) showHome();
}).observe(recent);
let homing = 0;

function showHome() {
  cancelAnimationFrame(homing);
  homing = requestAnimationFrame(async () => {
    const saved = [...tasks.values()].filter((t) => t.state === 'completed');
    const videos = saved.filter((t) => t.kind === 'video');
    const watching = videos.length ? await tauri.core.invoke('continue_watching').catch(() => null) : null;
    const days = saved.length
      ? await tauri.core
          .invoke('library_tiles', { kept: saved.map((t) => t.id), offset: -new Date().getTimezoneOffset() })
          .catch(() => null)
      : [];
    const chosen = heroOf(tasks.values(), watching);
    const task = chosen && tasks.get(chosen.id);
    showHero(task, chosen?.watching ?? null);
    // The shelf: the newest few, leaving out the one the hero shows
    const tiles = (days ?? []).flatMap((d) => d.tiles).filter((t) => !(t.ids.length === 1 && t.ids[0] === task?.id));
    const shown = new Map([...recentCards.children].map((li) => [li.dataset.key, li]));
    recent.hidden = tiles.length === 0;
    shelfFits = fitsOnShelf();
    const next = tiles.slice(0, shelfFits).map((tile) => {
      const old = shown.get(tile.key);
      return old && old.dataset.ids === tile.ids.join(',') ? old : tileFor(tile);
    });
    const now = [...recentCards.children];
    if (next.length !== now.length || next.some((li, i) => li !== now[i])) recentCards.replaceChildren(...next);
    recent.hidden = next.length === 0;
  });
}

function showHero(task, watching) {
  hero.hidden = !task;
  if (!task) return;
  const site = SITES.find(([value]) => value === task.site)?.[1];
  document.getElementById('hero-eyebrow').textContent = watching
    ? `Continue watching · ${clockOf(watching.at)}${watching.duration ? ` of ${clockOf(watching.duration)}` : ''}`
    : 'Newest in your Library';
  document.getElementById('hero-title').textContent = task.title || task.fileName;
  document.getElementById('hero-meta').textContent = [site, task.choice, task.total ? fileSize(task.total) : ''].filter(Boolean).join(' · ');
  const bar = document.getElementById('hero-watched');
  const share = watching?.duration ? Math.min(100, (100 * watching.at) / watching.duration) : null;
  bar.hidden = share === null;
  if (share !== null) {
    bar.setAttribute('aria-valuenow', String(Math.round(share)));
    bar.firstElementChild.style.width = `${share}%`;
  }
  if (heroId === task.id) return;
  heroId = task.id;
  const picture = hero.querySelector('.hero__picture');
  picture.replaceChildren();
  if (coversOf(task).length) {
    // Missing (a poster not made yet), kept hidden: it shows, with its glow, once the poster is made
    const img = image(task, (missing) => (missing.hidden = true));
    img.loading = 'eager';
    img.addEventListener('load', () => glowFrom(img, task.id, hero));
    picture.append(img);
  }
}

document.getElementById('hero-play').addEventListener('click', () => heroId !== null && openPlayer(heroId));
document.getElementById('hero-transcript').addEventListener('click', async () => {
  if (heroId === null) return;
  await openPlayer(heroId);
  showTab('transcript', true);
});
document.getElementById('hero-clip').addEventListener('click', async () => {
  if (heroId === null) return;
  await openPlayer(heroId);
  showTab('clips', true);
});
document.getElementById('recent-all').addEventListener('click', () => showDownloads(true));

// ── The viewer ──────────────────────────────────────────────────────────────────────────────

const viewer = document.getElementById('viewer');
const viewerFrame = document.getElementById('viewer-frame');
const viewerPrev = document.getElementById('viewer-prev');
const viewerNext = document.getElementById('viewer-next');
let viewing = { ids: [], at: 0 };

function openViewer(ids, at = 0) {
  const opener = document.activeElement;
  viewing = { ids, at };
  viewer.hidden = false;
  // Over a page, the page would be drawn over the viewer: it hides while the viewer is open.
  showPageView();
  showViewerPage();
  if (viewer.hidden) return;
  modals.push({
    id: 'viewer',
    container: viewer,
    initialFocus: () => document.getElementById('viewer-close'),
    opener,
  });
}

function closeViewer({ restore = true } = {}) {
  if (viewer.hidden) return null;
  viewer.hidden = true;
  viewerFrame.replaceChildren();
  showPageView();
  return modals.pop('viewer', { restore });
}

function showViewerPage() {
  const { ids, at } = viewing;
  const task = tasks.get(ids[at]);
  if (!task) return closeViewer();
  document.getElementById('viewer-title').textContent = task.title || task.fileName || 'Pictures';
  document.getElementById('viewer-count').textContent = ids.length > 1 ? `${at + 1} of ${ids.length}` : '';
  const prevDisabled = at === 0;
  const nextDisabled = at === ids.length - 1;
  const active = document.activeElement;
  if (prevDisabled && active === viewerPrev) {
    viewerNext.disabled = nextDisabled;
    (nextDisabled ? document.getElementById('viewer-close') : viewerNext)?.focus();
  } else if (nextDisabled && active === viewerNext) {
    viewerPrev.disabled = prevDisabled;
    (prevDisabled ? document.getElementById('viewer-close') : viewerPrev)?.focus();
  }
  viewerPrev.disabled = prevDisabled;
  viewerNext.disabled = nextDisabled;
  if (task.kind === 'picture') {
    const img = image(task, (missing) => missing.replaceWith(named(task)));
    img.loading = 'eager';
    viewerFrame.replaceChildren(img);
    return;
  }
  // A video in a post plays in Chaya's player; anything else in its own program.
  const play = document.createElement('div');
  play.className = 'viewer__play';
  play.append(coversOf(task).length ? image(task, (img) => img.remove()) : named(task));
  play.append(pill(task.kind === 'video' ? 'Play' : 'Open', () => openSaved(task.id), true));
  viewerFrame.replaceChildren(play);
}

function stepViewer(by) {
  const at = viewing.at + by;
  if (at < 0 || at >= viewing.ids.length) return;
  viewing.at = at;
  showViewerPage();
}

viewerPrev.addEventListener('click', () => stepViewer(-1));
viewerNext.addEventListener('click', () => stepViewer(1));
document.getElementById('viewer-close').addEventListener('click', () => closeViewer());
document.getElementById('viewer-folder').addEventListener('click', () => {
  const id = viewing?.ids[viewing.at];
  if (id !== undefined) showDownloadFile(id);
});
viewer.addEventListener('keydown', (e) => {
  // The viewer's own keys; the window's (Ctrl+L, the tab keys) wait until it is closed.
  e.stopPropagation();
  if (e.key === 'Escape') closeViewer();
  else if (e.key === 'ArrowLeft') stepViewer(-1);
  else if (e.key === 'ArrowRight') stepViewer(1);
});

// ── The player ──────────────────────────────────────────────────────────────────────────────
//
// A saved video or sound plays here rather than in another program: from the list, the grid or a post's viewer. The
// file comes through `chaya-file`, a part at a time so it seeks (`saved_file` in lib.rs). The player draws its own
// controls over the picture, and they fade while it plays. Beside it, two tabs: the transcript, the lines of the
// subtitles kept next to the video ("name.en.srt"), to read and jump through; and the subtitles, to choose a language
// or make them on this PC. Chaya draws the line on show itself rather than with `<track>`, so a later step can stack
// two languages. Where playback stopped is kept (`core::video`), and the next time it starts there.

const player = document.getElementById('player');
const playerVideo = document.getElementById('player-video');
const playerCaption = document.getElementById('player-caption');
const playerCaptionTop = document.getElementById('player-caption-top');
const playerCaptionUnder = document.getElementById('player-caption-under');
const playerLines = document.getElementById('player-lines');
const playerLinesHead = document.getElementById('player-lines-head');
const playerSubtitles = document.getElementById('player-subtitles');
const playerSpeed = document.getElementById('player-speed');
const playerSpeedBox = playerSpeed.closest('.player__speed');
const playerSpeedButton = document.getElementById('player-speed-button');
const playerSpeedPanel = document.getElementById('player-speed-panel');
const playerResumed = document.getElementById('player-resumed');
const playerProblem = document.getElementById('player-problem');
const playerPlay = document.getElementById('player-play');
const playerMute = document.getElementById('player-mute');
const playerCc = document.getElementById('player-cc');
const playerClipButton = document.getElementById('player-clip-button');
const playerControlsRow = document.querySelector('#player-controls .controls__row');
const clipTransportExtras = document.getElementById('clip-transport-extras');
const playerTime = document.getElementById('player-time');
const playerSeek = document.getElementById('player-seek');
const playerHover = document.getElementById('player-hover');
const playerTabs = document.getElementById('player-tabs');
const playerNone = document.getElementById('player-none');
const playerMakeBox = document.getElementById('player-make-box');
const playerMaking = document.getElementById('player-making');
const TABS = {
  transcript: ['tab-transcript', 'panel-transcript'],
  highlights: ['tab-highlights', 'panel-highlights'],
  clips: ['tab-clips', 'panel-clips'],
  subtitles: ['tab-subtitles', 'panel-subtitles'],
};
const languageNames = (() => {
  try {
    return new Intl.DisplayNames(['en'], { type: 'language' });
  } catch {
    return null;
  }
})();

/** What plays: the download, its subtitles by language, the one chosen (or null), and its line on show. */
let playing = null;

function remembered(key, fallback) {
  try {
    return localStorage.getItem(key) ?? fallback;
  } catch {
    return fallback;
  }
}

function remember(key, value) {
  try {
    localStorage.setItem(key, value);
  } catch {}
}

/** Whether the line on show is drawn over the picture (C, or the CC button). */
let captionsOn = remembered('chaya.player.captions', 'on') === 'on';

/** A finished download: a video or sound plays in the player, anything else opens in its own program. */
function openSaved(id) {
  const task = tasks.get(id);
  if (task?.kind === 'video' || task?.kind === 'audio') openPlayer(id);
  else openDownloadFile(id);
}

/** "1:05", or "1:02:05" past an hour. */
function clock(seconds) {
  const s = Math.max(0, Math.floor(seconds || 0));
  const mm = String(Math.floor(s / 60) % 60);
  const ss = String(s % 60).padStart(2, '0');
  return s >= 3600 ? `${Math.floor(s / 3600)}:${mm.padStart(2, '0')}:${ss}` : `${mm}:${ss}`;
}

function languageName(code) {
  if (!code) return 'Subtitles';
  try {
    return languageNames?.of(code) ?? code;
  } catch {
    return code;
  }
}

/** Plays saved video `id` from where it stopped, or, with `from` (a line found by the search), from `from.at`
 * seconds with the subtitles in `from.language` shown. */
async function openPlayer(id, from = null) {
  const task = tasks.get(id);
  if (!task) return;
  const inheritedOpener = !viewer.hidden ? closeViewer({ restore: false }) : undefined;
  playing = { id, tracks: [], shown: null, line: null, savedAt: 0, clips: [], anchor: null, pick: null, cut: null, until: null, view: null, peaks: null, synced: null, chapters: [] };
  document.getElementById('player-title').textContent = task.title || task.fileName || 'Player';
  // Back to the place it was opened over (the player is a layer, not a place)
  const back = backLabel(placeOf({ browsing, library: document.body.classList.contains('showing-downloads') }));
  playing.back = back;
  showBack();
  playerGlow(id);
  showFacts();
  playerProblem.hidden = true;
  playerResumed.hidden = true;
  playerCaption.hidden = true;
  // Nothing of the video before shows while this one's subtitles are read.
  playerLines.replaceChildren();
  playerLinesHead.hidden = true;
  playerNone.hidden = true;
  playerMakeBox.hidden = true;
  playerMaking.hidden = true;
  playerTranslating.hidden = true;
  document.getElementById('player-translate-box').hidden = true;
  document.getElementById('player-pick').hidden = true;
  document.getElementById('player-fixed').hidden = true;
  // Nor the video before's highlights; and Find is offered only once this one's subtitles are read (showSubtitles),
  // since it finds them in the subtitles shown: pressed before, it would do nothing.
  playerHighlights.replaceChildren();
  document.getElementById('player-marks').replaceChildren();
  document.getElementById('player-highlights-top').hidden = true;
  document.getElementById('player-find-row').hidden = true;
  document.getElementById('player-find-setup').hidden = true;
  document.getElementById('player-find-note').textContent = '';
  cut.hidden = true;
  playerCc.hidden = true;
  player.hidden = false;
  showPageView();
  showTab(remembered('chaya.player.tab', 'transcript'));
  showSpeeds();
  loadExports();
  playerVideo.poster = posterOf(id);
  playerVideo.src = tauri.core.convertFileSrc(String(id), 'chaya-file');
  playerVideo.playbackRate = Number(remembered('chaya.player.speed', '1')) || 1;
  playerVideo.muted = remembered('chaya.player.muted', 'no') === 'yes';
  showControls();
  showPosition();
  modals.push({
    id: 'player',
    container: player,
    initialFocus: () => playerVideo,
    coversHeader: () => player.classList.contains('player--full'),
    opener: inheritedOpener,
  });

  markChapters();
  const [tracks, state] = await Promise.all([
    tauri.core.invoke('video_subtitles', { id }).catch(() => []),
    tauri.core.invoke('video_player_state', { id }).catch(() => null),
  ]);
  if (playing?.id !== id) return;
  const start = state?.start ?? 0;
  playing.chapters = state?.chapters ?? [];
  markChapters();
  playing.tracks = tracks;
  playing.made = state?.made ?? null;
  playing.highlights = state?.highlights ?? null;
  playing.clips = state?.clips ?? [];
  const wanted = from ? from.language : remembered('chaya.player.subtitles', '');
  showSubtitles(tracks.find((t) => t.language === wanted) ?? tracks[0] ?? null);
  whenReady(() => {
    if (from) {
      playerVideo.currentTime = from.at;
    } else if (start > 0) {
      playerVideo.currentTime = start;
      showResumed(start);
    }
    playerVideo.play().catch(() => {});
  });
}

/** Runs `then` once the video knows its length (now, if it already does). */
function whenReady(then) {
  if (playerVideo.readyState >= HTMLMediaElement.HAVE_METADATA) then();
  else playerVideo.addEventListener('loadedmetadata', then, { once: true });
}

function showResumed(at) {
  playerResumed.querySelector('span').textContent = `Playing from ${clock(at)}`;
  playerResumed.hidden = false;
  clearTimeout(showResumed.timer);
  showResumed.timer = setTimeout(() => {
    if (playerResumed.contains(document.activeElement)) {
      (playerVideo && !playerVideo.hidden ? playerVideo : document.getElementById('player-close'))?.focus();
    }
    playerResumed.hidden = true;
  }, 6000);
}

/** The back button: to the clip's video while a clip is edited, else to the place the player was opened over. */
function showBack() {
  const to = playing?.cut != null ? 'Player' : playing?.back ?? 'Home';
  document.getElementById('player-back-label').textContent = to;
  document.getElementById('player-close').setAttribute('aria-label', `Back to ${to} (Esc)`);
}

/** Stage: the picture's shadow in its own colour, from the poster Chaya keeps (as the Library's cards). */
function playerGlow(id) {
  player.style.removeProperty('--glow');
  const img = new Image();
  img.addEventListener('load', () => playing?.id === id && glowFrom(img, id, player), { once: true });
  img.src = posterOf(id);
}

/** The line under the title: where it came from, its quality, the subtitles on the picture, the chapter playing. */
function showFacts() {
  if (!playing) return;
  const task = tasks.get(playing.id);
  const chapter = Number(playerChapter.dataset.index ?? -1);
  document.getElementById('player-facts').textContent = playerFacts({
    site: SITES.find(([value]) => value === task?.site)?.[1],
    choice: task?.choice,
    subtitles: captionsOn && playing.shown ? languageName(playing.shown.language) : null,
    chapter,
    chapters: playing.chapters,
  });
}

function closePlayer() {
  if (!playing) return;
  closeExport({ restore: false });
  // Home's hero follows: the video just closed is the one to carry on with now
  keepPosition(true)?.then(showHome);
  playing = null;
  dragging = null;
  sweeping = null;
  dropFrames();
  player.classList.remove('player--full', 'player--idle');
  document.getElementById('player-full').setAttribute('aria-pressed', 'false');
  openSpeeds(false);
  syncClipControls();
  player.hidden = true;
  playerVideo.pause();
  playerVideo.removeAttribute('src');
  playerVideo.load();
  playerLines.replaceChildren();
  showPageView();
  showExports();
  modals.pop('player');
}

/** Tells the app where playback is, at most every few seconds unless `now`. */
function keepPosition(now = false) {
  if (!playing || !Number.isFinite(playerVideo.currentTime)) return;
  const moment = performance.now();
  if (!now && moment - playing.savedAt < 5000) return;
  playing.savedAt = moment;
  const duration = Number.isFinite(playerVideo.duration) ? playerVideo.duration : null;
  return tauri.core.invoke('playback_stopped', { id: playing.id, at: playerVideo.currentTime, duration }).catch(() => {});
}

// ── The player's tabs ──

function showTab(name, focus = false) {
  if (!TABS[name]) name = 'transcript';
  for (const [key, [tabId, panelId]] of Object.entries(TABS)) {
    const tab = document.getElementById(tabId);
    const on = key === name;
    tab.setAttribute('aria-selected', String(on));
    tab.tabIndex = on ? 0 : -1;
    document.getElementById(panelId).hidden = !on;
    if (on && focus) tab.focus();
  }
  remember('chaya.player.tab', name);
  placeTabLight();
  if (playing) showCut();
  showExports();
}

/** The chosen tab's ground, under it; it slides there (`--dur-morph`, nothing under reduced motion). */
function placeTabLight() {
  const tab = playerTabs.querySelector('[aria-selected="true"]');
  if (!tab || !tab.offsetWidth) return;
  playerTabs.style.setProperty('--tab-x', `${tab.offsetLeft}px`);
  playerTabs.style.setProperty('--tab-width', `${tab.offsetWidth}px`);
}

new ResizeObserver(placeTabLight).observe(playerTabs);
for (const [name, [tabId]] of Object.entries(TABS)) {
  document.getElementById(tabId).addEventListener('click', () => showTab(name));
}
/** Moves selection and focus in the player's tabs (`ArrowLeft`, `ArrowRight`, `Home`, `End`). */
function moveTab(key) {
  const names = Object.keys(TABS);
  const at = names.findIndex((n) => document.getElementById(TABS[n][0]).getAttribute('aria-selected') === 'true');
  const next = playerTabKey(names, at, key);
  if (!next) return false;
  showTab(next, true);
  return true;
}

// ── The player's controls ──

/** Shows the controls, and hides them again after a while if it is playing and nothing is being done with them. */
function showControls() {
  player.classList.remove('player--idle');
  clearTimeout(showControls.timer);
  showControls.timer = setTimeout(() => {
    const busy = playerVideo.paused || !playerSpeedPanel.hidden || playerSeek.classList.contains('is-dragging');
    if (playing && !busy) player.classList.add('player--idle');
  }, 2500);
}

/** The time, the seek bar and how much has loaded, as they are now. */
function showPosition() {
  const duration = Number.isFinite(playerVideo.duration) ? playerVideo.duration : 0;
  const at = playerVideo.currentTime || 0;
  playerTime.textContent = `${clock(at)} / ${clock(duration)}`;
  playerSeek.style.setProperty('--played', String(duration ? at / duration : 0));
  playerSeek.setAttribute('aria-valuemax', String(Math.round(duration)));
  playerSeek.setAttribute('aria-valuenow', String(Math.round(at)));
  playerSeek.setAttribute('aria-valuetext', `${clock(at)} of ${clock(duration)}`);
  showChapter(at * 1000);
  const { buffered } = playerVideo;
  let loaded = 0;
  for (let i = 0; i < buffered.length; i++) if (buffered.start(i) <= at + 0.5) loaded = buffered.end(i);
  playerSeek.style.setProperty('--buffered', String(duration ? Math.min(1, loaded / duration) : 0));
  followCut();
}

// ── Chapters ──
//
// A video's chapters, as its maker named them on the site (`chapters.js`): the seek bar broken where each begins, the
// one playing named after the time and under the pointer on the seek bar, Ctrl+← and Ctrl+→ to go between them, and a
// lane of them on the timeline, where a clip's edges snap to them.

const playerChapter = document.getElementById('player-chapter');

/** Where each chapter begins on the seek bar, and the one playing. */
function markChapters() {
  const chapters = playing?.chapters ?? [];
  document.getElementById('player-chapters').replaceChildren(
    ...dividers(chapters, lengthMs()).map((at) => {
      const divider = span('controls__divider', '');
      divider.style.left = `${at * 100}%`;
      return divider;
    }),
  );
  delete playerChapter.dataset.index;
  showChapter((playerVideo.currentTime || 0) * 1000);
}
playerVideo.addEventListener('loadedmetadata', markChapters);

/** The chapter playing at `ms`, named after the time; nothing for a video without chapters. */
function showChapter(ms) {
  const chapters = playing?.chapters ?? [];
  const index = chapterAt(chapters, ms);
  if (playerChapter.dataset.index === String(index)) return;
  playerChapter.dataset.index = String(index);
  playerChapter.hidden = index < 0;
  playerChapter.textContent = index < 0 ? '' : chapters[index].title;
  showFacts();
  const chapterLane = document.getElementById('cut-chapters');
  const chapterButtons = [...chapterLane.querySelectorAll('.cut__chapter')];
  for (const el of chapterButtons) {
    el.setAttribute('aria-current', String(el.dataset.chapter === String(index)));
  }
  if (chapterButtons.length && !chapterLane.contains(document.activeElement)) {
    const activeIndex = chapterButtons.findIndex((el) => el.dataset.chapter === String(index));
    applyRovingTabIndex(chapterButtons, activeIndex);
  }
}

/** Ctrl+→ to the next chapter, Ctrl+← back to the start of this one or the one before. */
function goChapter(by) {
  const to = stepChapter(playing?.chapters ?? [], (playerVideo.currentTime || 0) * 1000, by);
  if (to === null) return;
  playing.until = null;
  playerVideo.currentTime = to / 1000;
  showPosition();
}

/** The chapters on their lane of the timeline, each a block with its title; a click plays from its start. */
function drawChapters() {
  const chapters = playing?.chapters ?? [];
  for (const el of cut.querySelectorAll('[data-lane="chapters"]')) el.hidden = chapters.length === 0;
  const lane = document.getElementById('cut-chapters');
  if (!chapters.length) {
    lane.replaceChildren();
    return;
  }
  const focusedChapter = lane.contains(document.activeElement) ? document.activeElement.dataset.chapter : null;
  const { from, to, at } = scale();
  const playingNow = chapterAt(chapters, (playerVideo.currentTime || 0) * 1000);
  const buttons = chapters.flatMap((c, i) => {
    if (c.end <= from || c.start >= to) return [];
    const el = document.createElement('button');
    el.type = 'button';
    el.className = 'cut__chapter';
    el.dataset.chapter = String(i);
    el.textContent = c.title;
    el.title = `${c.title} · ${clock(c.start / 1000)} – ${clock(c.end / 1000)}`;
    el.setAttribute('aria-current', String(i === playingNow));
    el.style.left = `${at(Math.max(c.start, from)) * 100}%`;
    el.style.width = `${(at(Math.min(c.end, to)) - at(Math.max(c.start, from))) * 100}%`;
    el.addEventListener('pointerdown', (e) => e.stopPropagation());
    el.addEventListener('click', () => {
      const currentButtons = [...lane.querySelectorAll('.cut__chapter')];
      applyRovingTabIndex(currentButtons, currentButtons.indexOf(el));
      playing.until = null;
      playerVideo.currentTime = c.start / 1000;
    });
    return [el];
  });
  const focusedIdx = focusedChapter != null ? buttons.findIndex((el) => el.dataset.chapter === focusedChapter) : -1;
  const currentIdx = buttons.findIndex((el) => el.dataset.chapter === String(playingNow));
  const activeIdx = applyRovingTabIndex(buttons, focusedIdx !== -1 ? focusedIdx : currentIdx);
  lane.replaceChildren(...buttons);
  if (focusedIdx !== -1 && activeIdx !== -1) buttons[activeIdx]?.focus();
}

/** The Clips tab's Add chapters to clips, while some chapter is not a clip yet. */
function showChapterClips() {
  const chapters = playing?.chapters ?? [];
  const button = document.getElementById('player-chapter-clips');
  button.hidden = !chapters.length || chapters.every((c) => clipOf(playing.clips, c.start, c.end));
}
document.getElementById('player-chapter-clips').addEventListener('click', () => {
  const wanted = (playing?.chapters ?? []).filter((c) => !clipOf(playing.clips, c.start, c.end));
  addClips(wanted.map((c) => ({ name: c.title, start: c.start, end: c.end })));
});

function showPlaying() {
  const paused = playerVideo.paused;
  playerPlay.querySelector('use').setAttribute('href', paused ? '#i-play' : '#i-pause');
  const label = paused ? 'Play (Space)' : 'Pause (Space)';
  playerPlay.setAttribute('aria-label', label);
  playerPlay.title = label;
  showControls();
}

function togglePlay() {
  if (playerVideo.paused) playerVideo.play().catch(() => {});
  else playerVideo.pause();
}

function showMuted() {
  const muted = playerVideo.muted;
  playerMute.querySelector('use').setAttribute('href', muted ? '#i-muted' : '#i-sound');
  const { label, title } = playerShortcutLabels(appearance.shortcuts, muted).mute;
  playerMute.setAttribute('aria-label', label);
  playerMute.title = title;
}

/** The fraction of the video at the pointer's place on the seek bar. */
function seekFraction(e) {
  const r = playerSeek.getBoundingClientRect();
  return Math.min(1, Math.max(0, (e.clientX - r.left) / r.width));
}

function seekTo(fraction) {
  if (playing) playing.until = null;
  if (Number.isFinite(playerVideo.duration)) playerVideo.currentTime = fraction * playerVideo.duration;
  showPosition();
}

playerSeek.addEventListener('pointerdown', (e) => {
  playerSeek.setPointerCapture(e.pointerId);
  playerSeek.classList.add('is-dragging');
  seekTo(seekFraction(e));
});
playerSeek.addEventListener('pointermove', (e) => {
  const fraction = seekFraction(e);
  if (playerSeek.classList.contains('is-dragging')) seekTo(fraction);
  if (!Number.isFinite(playerVideo.duration)) return;
  playerHover.hidden = false;
  const at = fraction * playerVideo.duration;
  const highlight = playing?.highlights?.items.find((h) => h.start <= at * 1000 && at * 1000 < h.end);
  const chapter = playing?.chapters?.[chapterAt(playing.chapters, at * 1000)];
  const named = highlight?.title ?? chapter?.title;
  playerHover.textContent = named ? `${clock(at)} · ${named}` : clock(at);
  playerHover.style.left = `${fraction * 100}%`;
});
playerSeek.addEventListener('pointerleave', () => (playerHover.hidden = true));
for (const end of ['pointerup', 'pointercancel']) {
  playerSeek.addEventListener(end, () => {
    playerSeek.classList.remove('is-dragging');
    showControls();
  });
}

playerPlay.addEventListener('click', togglePlay);
playerVideo.addEventListener('click', togglePlay);
playerMute.addEventListener('click', () => {
  playerVideo.muted = !playerVideo.muted;
  remember('chaya.player.muted', playerVideo.muted ? 'yes' : 'no');
});
playerCc.addEventListener('click', () => setCaptions(!captionsOn));
document.getElementById('player-stage').addEventListener('pointermove', showControls);
playerVideo.addEventListener('volumechange', showMuted);
playerVideo.addEventListener('play', showPlaying);
playerVideo.addEventListener('pause', showPlaying);
playerVideo.addEventListener('loadedmetadata', showPosition);
playerVideo.addEventListener('progress', showPosition);
playerVideo.addEventListener('durationchange', showPosition);

function setCaptions(on) {
  captionsOn = on;
  remember('chaya.player.captions', on ? 'on' : 'off');
  playerCc.setAttribute('aria-pressed', String(on));
  if (playing) playing.line = null;
  followLine();
  showFacts();
}

function showSpeeds() {
  const rate = Number(remembered('chaya.player.speed', '1')) || 1;
  const buttons = SPEEDS.map((speed) => {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = `${speed}×`;
    button.setAttribute('aria-pressed', String(speed === rate));
    button.addEventListener('click', () => {
      playerVideo.playbackRate = speed;
      remember('chaya.player.speed', String(speed));
      showSpeeds();
      openSpeeds(false);
    });
    return button;
  });
  refill(playerSpeed, buttons);
  playerSpeedButton.textContent = `${rate}×`;
  playerSpeedButton.setAttribute('aria-label', `Speed, ${rate}×`);
}

function stepSpeed(delta) {
  const current = playerVideo.playbackRate || Number(remembered('chaya.player.speed', '1')) || 1;
  const next = nextSpeed(current, delta);
  playerVideo.playbackRate = next;
  remember('chaya.player.speed', String(next));
  showSpeeds();
}

/** Fills a group of choices again, the focus staying on the chosen one if it was in the group. */
function refill(group, buttons) {
  const focused = group.contains(document.activeElement);
  group.replaceChildren(...buttons);
  if (focused) group.querySelector('[aria-pressed="true"]')?.focus();
}

/** The speeds, in a small panel over the speed button. */
function openSpeeds(open) {
  const wasOpen = !playerSpeedPanel.hidden;
  const active = document.activeElement;
  playerSpeedPanel.hidden = !open;
  playerSpeedButton.setAttribute('aria-expanded', String(open));
  if (open) {
    playerSpeed.querySelector('[aria-pressed="true"]')?.focus();
  } else {
    restorePopoverFocus({ panel: playerSpeedPanel, trigger: playerSpeedButton, wasOpen, active });
    showControls();
  }
}

playerSpeedButton.addEventListener('click', () => openSpeeds(playerSpeedPanel.hidden));
document.addEventListener('click', (e) => {
  if (!playerSpeedPanel.hidden && e.target.isConnected && !e.target.closest('.player__speed')) openSpeeds(false);
});

// ── The transcript and the subtitles ──

/** Shows `track`'s subtitles: its lines in the transcript, the line on show over the video; null shows none. */
function showSubtitles(track, { inPlace = false } = {}) {
  const prevTrack = playing.shown;
  const lines = track?.lines ?? [];
  const canPatch =
    inPlace &&
    Boolean(track) &&
    Boolean(prevTrack) &&
    (prevTrack.language ?? null) === (track.language ?? null) &&
    lines.length > 0 &&
    playerLines.children.length === lines.length;
  playing.shown = track;
  if (!canPatch) {
    // Lines chosen are those of the track shown before.
    playing.anchor = null;
    playing.pick = null;
  } else if (playing.pick) {
    playing.pick = selection(lines, playing.pick.first, playing.pick.last);
  }
  // Drawn again from nothing, whatever was on show.
  playing.line = null;
  const { tracks } = playing;
  // The second language, shown with the first: the one chosen before, when this video has it.
  const wantedSecond = remembered('chaya.player.second', '');
  playing.second = (wantedSecond && tracks.find((t) => t !== track && (t.language ?? '') === wantedSecond)) || null;
  playerCc.hidden = tracks.length === 0;
  playerCc.setAttribute('aria-pressed', String(captionsOn));
  showFacts();
  refill(
    playerSubtitles,
    tracks.map((t) => {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = languageName(t.language);
      button.setAttribute('aria-pressed', String(t === track));
      button.addEventListener('click', () => {
        remember('chaya.player.subtitles', t.language ?? '');
        showSubtitles(t);
        if (!captionsOn) setCaptions(true);
      });
      return button;
    }),
  );
  playerSubtitles.hidden = tracks.length === 0;
  document.getElementById('player-subtitles-label').textContent = tracks.length ? 'Show' : 'No subtitles next to this video yet.';
  playerLinesHead.hidden = !track;
  // Subtitles Chaya made name the model that heard them, and where; a site's say nothing more.
  const made = playing?.made?.language === track?.language ? playing.made : null;
  const by = made ? ` · Made by ${made.model}${made.on === 'graphicsCard' ? ', on the graphics card' : ''}` : '';
  playerLinesHead.textContent = track ? `${languageName(track.language)} · ${count(lines.length, 'line')}${by}` : '';
  if (canPatch) {
    lines.forEach((line, i) => {
      const button = playerLines.children[i]?.querySelector('.player__line');
      if (!button) return;
      const num = button.querySelector('.num');
      if (num) num.textContent = clock(line.start / 1000);
      const text = num?.nextElementSibling;
      if (text) {
        text.textContent = line.text;
        const second = playing.second ? lineAt(playing.second.spans, line.start + 1) : -1;
        if (second >= 0) text.append(span('player__second', playing.second.lines[second].text));
      }
    });
  } else {
    const active = document.activeElement;
    let focusedLine = null;
    if (active && playerLines.contains(active)) {
      const rowLine = active.closest('li')?.querySelector('.player__line');
      const idx = rowLine?.dataset.line !== undefined ? Number(rowLine.dataset.line) : 0;
      focusedLine = Number.isInteger(idx) && idx >= 0 ? idx : 0;
    }
    playerLines.replaceChildren(
      ...lines.map((line, i) => {
        const li = document.createElement('li');
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'player__line';
        button.dataset.line = String(i);
        button.setAttribute('aria-pressed', 'false');
        const text = span('', line.text);
        // The second language's line at the same moment, under it.
        const second = playing.second ? lineAt(playing.second.spans, line.start + 1) : -1;
        if (second >= 0) text.append(span('player__second', playing.second.lines[second].text));
        button.append(span('num', clock(line.start / 1000)), text);
        // Shift-click or Shift+Enter / Shift+Space: the lines from the anchor to this one, chosen for a clip.
        button.addEventListener('mousedown', (e) => e.shiftKey && e.preventDefault());
        button.addEventListener('keydown', (e) => {
          if (!e.shiftKey || e.ctrlKey || e.altKey || e.metaKey) return;
          if (e.key !== 'Enter' && e.key !== ' ') return;
          e.stopPropagation();
          if (playing?.anchor !== null && playing?.anchor !== undefined) {
            e.preventDefault();
            pickLines(playing.anchor, i);
          }
        });
        button.addEventListener('click', (e) => {
          if (e.shiftKey && playing.anchor !== null) {
            pickLines(playing.anchor, i);
            return;
          }
          playing.anchor = i;
          if (playing.pick) pickLines(null);
          playing.until = null;
          const current = playing?.shown?.lines[i];
          if (current) playerVideo.currentTime = current.start / 1000;
          playerVideo.play().catch(() => {});
        });
        li.append(button, lineActions(i));
        return li;
      }),
    );
    if (focusedLine !== null) {
      if (lines.length > 0) {
        const targetIdx = Math.min(focusedLine, lines.length - 1);
        playerLines.querySelector(`[data-line="${targetIdx}"]`)?.focus();
      } else {
        document.getElementById('player-close')?.focus();
      }
    }
  }
  showTiming();
  showPick();
  showSecond();
  showDelete();
  showMaking();
  showTranslate();
  showHighlights();
  showClips();
  followLine();
}

// ── Deleting a language ──
//
// The language shown, deleted from next to the video (a Spanish original no longer wanted once it is translated into
// English); asked first. A file the person made next to their own video stays (`delete_subtitles` says so).

const playerDelete = document.getElementById('player-delete');
const playerDeleteAsk = document.getElementById('player-delete-ask');

function showDelete() {
  const { tracks, shown } = playing;
  document.getElementById('player-delete-box').hidden = !shown;
  playerDeleteAsk.hidden = true;
  playerDelete.hidden = false;
  if (!shown) return;
  const words = deleteWords(
    shown.language,
    tracks.filter((t) => t !== shown).map((t) => t.language),
    languageName,
  );
  playerDelete.textContent = words.button;
  document.getElementById('player-delete-note').textContent = words.ask;
}

playerDelete.addEventListener('click', () => {
  playerDelete.hidden = true;
  playerDeleteAsk.hidden = false;
  document.getElementById('player-delete-no').focus();
});

document.getElementById('player-delete-no').addEventListener('click', () => {
  playerDeleteAsk.hidden = true;
  playerDelete.hidden = false;
  playerDelete.focus();
});

document.getElementById('player-delete-yes').addEventListener('click', async () => {
  const id = playing?.id;
  const language = playing?.shown?.language ?? null;
  if (id == null) return;
  let refused = null;
  const tracks = await tauri.core.invoke('delete_subtitles', { id, language }).catch((e) => {
    refused = String(e);
    return null;
  });
  if (playing?.id !== id) return;
  if (refused) {
    document.getElementById('player-delete-note').textContent = refused;
    return;
  }
  // What was shown second is shown on its own now, when there is one
  const next = playing.second?.language;
  playing.tracks = tracks;
  showSubtitles(tracks.find((t) => t.language === next) ?? tracks[0] ?? null);
  if (playing.shown) remember('chaya.player.subtitles', playing.shown.language ?? '');
});

// ── Two languages at once ──
//
// A second language drawn with the first (the original and its translation), either on top; and each language's own
// colour, font and size, kept by language for every video.

const SWATCHES = { white: '--subtitle-text', yellow: '--subtitle-yellow', cyan: '--subtitle-cyan', green: '--subtitle-green', pink: '--subtitle-pink' };
const SIZES = { S: 0.8, M: 1, L: 1.2, XL: 1.45 };
const FONTS = { Sans: '--font-ui', Serif: '--font-serif', Display: '--font-display', Mono: '--font-mono' };

/** `language`'s subtitle style: its colour, size and font, as chosen in the Subtitles tab. */
function styleOf(language) {
  let kept = {};
  try {
    kept = JSON.parse(remembered(`chaya.style.${language ?? 'und'}`, '{}'));
  } catch {
    kept = {};
  }
  return { color: 'white', size: 'M', font: 'Sans', ...kept };
}

function setStyle(language, change) {
  remember(`chaya.style.${language ?? 'und'}`, JSON.stringify({ ...styleOf(language), ...change }));
  showSecond();
  if (playing) playing.line = null;
  followLine();
}

/** Gives a caption line `language`'s style. */
function styleLine(el, language) {
  const style = styleOf(language);
  el.style.setProperty('--line-color', `var(${SWATCHES[style.color] ?? SWATCHES.white})`);
  el.style.setProperty('--line-font', `var(${FONTS[style.font] ?? FONTS.Sans})`);
  el.style.setProperty('--line-size', String(SIZES[style.size] ?? 1));
}

/** The Subtitles tab's second language, which goes on top, versions, and each shown language's style. */
function showSecond() {
  const { tracks, shown, second } = playing;
  const others = tracks.filter((t) => t !== shown);
  document.getElementById('player-second-box').hidden = !shown || others.length === 0;
  const choose = (t) => {
    remember('chaya.player.second', t ? t.language ?? '' : '');
    showSubtitles(shown);
  };
  const none = document.createElement('button');
  none.type = 'button';
  none.textContent = 'None';
  none.setAttribute('aria-pressed', String(!second));
  none.addEventListener('click', () => choose(null));
  refill(document.getElementById('player-second'), [
    none,
    ...others.map((t) => {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = languageName(t.language);
      button.setAttribute('aria-pressed', String(t === second));
      button.addEventListener('click', () => choose(t));
      return button;
    }),
  ]);

  document.getElementById('player-top-box').hidden = !second;
  const top = remembered('chaya.player.top', 'second');
  if (second) {
    refill(
      document.getElementById('player-top'),
      [
        ['first', shown],
        ['second', second],
      ].map(([which, t]) => {
        const button = document.createElement('button');
        button.type = 'button';
        button.textContent = languageName(t.language);
        button.setAttribute('aria-pressed', String(which === top));
        button.addEventListener('click', () => {
          remember('chaya.player.top', which);
          showSecond();
          playing.line = null;
          followLine();
        });
        return button;
      }),
    );
  }

  const styles = document.getElementById('player-styles');
  const activeStyle = styles.contains(document.activeElement) ? document.activeElement.dataset.styleKey ?? null : null;
  const languages = [shown, second].filter(Boolean);
  styles.hidden = languages.length === 0;
  styles.replaceChildren(
    ...(languages.length ? [span('settings__label', 'Style')] : []),
    ...languages.map((t) => {
      const langKey = t.language ?? 'und';
      const style = styleOf(t.language);
      const box = document.createElement('div');
      box.className = 'styles__lang';
      const swatches = document.createElement('div');
      swatches.className = 'styles__row';
      swatches.append(
        ...Object.entries(SWATCHES).map(([name, token]) => {
          const swatch = document.createElement('button');
          swatch.type = 'button';
          swatch.className = 'swatch';
          swatch.dataset.styleKey = `${langKey}:color:${name}`;
          swatch.style.setProperty('--swatch', `var(${token})`);
          swatch.setAttribute('aria-label', `${languageName(t.language)} in ${name}`);
          swatch.title = name;
          swatch.setAttribute('aria-pressed', String(style.color === name));
          swatch.addEventListener('click', () => setStyle(t.language, { color: name }));
          return swatch;
        }),
      );
      const choice = (label, options, key) => {
        const seg = document.createElement('div');
        // Wraps: Sans, Serif, Display and Mono on one row are wider than the panel in the narrowest window.
        seg.className = 'seg seg--wrap';
        seg.setAttribute('role', 'group');
        seg.setAttribute('aria-label', `${languageName(t.language)}: ${label}`);
        seg.append(
          ...options.map((option) => {
            const button = document.createElement('button');
            button.type = 'button';
            button.dataset.styleKey = `${langKey}:${key}:${option}`;
            button.textContent = option;
            button.setAttribute('aria-pressed', String(style[key] === option));
            button.addEventListener('click', () => setStyle(t.language, { [key]: option }));
            return button;
          }),
        );
        return seg;
      };
      box.append(
        span('styles__name', languageName(t.language)),
        swatches,
        choice('size', Object.keys(SIZES), 'size'),
        choice('font', Object.keys(FONTS), 'font'),
      );
      return box;
    }),
  );
  if (activeStyle != null && !styles.hidden) {
    const again = styles.querySelector(`[data-style-key="${CSS.escape(activeStyle)}"]`);
    const target =
      (again && again.offsetParent !== null ? again : null) ||
      [...styles.querySelectorAll('button')].find((b) => b.offsetParent !== null);
    target?.focus();
  }
  showVersions();
}

/** A language's translations by more than one model: which is the one next to the video, and the others to use. */
async function showVersions() {
  const box = document.getElementById('player-versions');
  const id = playing?.id;
  const versions = id == null ? [] : await tauri.core.invoke('video_translations', { id }).catch(() => []);
  if (playing?.id !== id) return;
  const shownLanguages = [playing.shown, playing.second].filter(Boolean).map((t) => t.language);
  const groups = shownLanguages
    .map((language) => [language, versions.filter((v) => v.to === language && v.whole)])
    .filter(([, list]) => list.length > 1);
  const hadFocus = box.contains(document.activeElement);
  const activeVersion = hadFocus ? document.activeElement.dataset.version ?? null : null;
  box.hidden = groups.length === 0;
  box.replaceChildren(
    ...groups.flatMap(([language, list]) => {
      const seg = document.createElement('div');
      seg.className = 'seg seg--wrap';
      seg.setAttribute('role', 'group');
      seg.setAttribute('aria-label', `Version of ${languageName(language)}`);
      seg.append(
        ...list.map((v) => {
          const button = document.createElement('button');
          button.type = 'button';
          button.dataset.version = `${language ?? 'und'}:${v.model}`;
          button.textContent = v.model;
          button.title = `Translated ${new Date(v.made * 1000).toLocaleDateString()}`;
          button.setAttribute('aria-pressed', String(v.inFile));
          button.addEventListener('click', async () => {
            if (v.inFile) return;
            await tauri.core.invoke('use_translation', { id, to: v.to, model: v.model }).catch(() => {});
            reloadSubtitles(id, playing.shown?.language);
          });
          return button;
        }),
      );
      return [span('settings__label', `${languageName(language)} translated by`), seg];
    }),
  );
  if (hadFocus && !box.hidden) {
    const again = activeVersion != null ? box.querySelector(`[data-version="${CSS.escape(activeVersion)}"]`) : null;
    const pressed = box.querySelector('[aria-pressed="true"]');
    const target = [again, pressed, box.querySelector('button')].find((el) => el && el.offsetParent !== null);
    target?.focus();
  }
}

/** The line shown at `ms`, from the track's timeline (`core::subtitles::timeline`), or -1. */
function lineAt(spans, ms) {
  let lo = 0;
  let hi = spans.length;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (spans[mid].start <= ms) lo = mid + 1;
    else hi = mid;
  }
  const span = spans[lo - 1];
  return span && ms < span.end ? span.line : -1;
}

/** When the person last scrolled the transcript: it follows the video again a little after. */
let linesScrolled = 0;
['wheel', 'pointerdown', 'keydown'].forEach((kind) =>
  document.getElementById('panel-transcript').addEventListener(kind, () => (linesScrolled = performance.now())),
);

function followLine() {
  if (!playing) return;
  const track = playing.shown;
  const ms = playerVideo.currentTime * 1000;
  const line = track ? lineAt(track.spans, ms) : -1;
  const second = playing.second ? lineAt(playing.second.spans, ms) : -1;
  if (playing.line === `${line}:${second}`) return;
  playing.line = `${line}:${second}`;
  playerCaption.hidden = (line < 0 && second < 0) || !captionsOn;
  // The second language on top, or under the first, each in its own style.
  const first = [line < 0 ? '' : track.lines[line].text, track?.language];
  const other = [second < 0 ? '' : playing.second.lines[second].text, playing.second?.language];
  const [top, under] = remembered('chaya.player.top', 'second') === 'second' && playing.second ? [other, first] : [first, other];
  for (const [el, [text, language]] of [[playerCaptionTop, top], [playerCaptionUnder, under]]) {
    el.textContent = text;
    styleLine(el, language);
  }
  playerLines.querySelector('[aria-current="true"]')?.removeAttribute('aria-current');
  const current = line < 0 ? null : playerLines.querySelector(`[data-line="${line}"]`);
  if (!current) return;
  current.setAttribute('aria-current', 'true');
  if (performance.now() - linesScrolled > 4000) current.scrollIntoView({ block: 'center', behavior: scrollBehavior() });
}

/** The player's subtitles again, as they are next to the video now, showing those in `language`. */
async function reloadSubtitles(id, language) {
  const [tracks, made] = await Promise.all([
    tauri.core.invoke('video_subtitles', { id }).catch(() => null),
    tauri.core.invoke('made_subtitles', { id }).catch(() => null),
  ]);
  if (!tracks || playing?.id !== id) return;
  playing.tracks = tracks;
  playing.made = made;
  showSubtitles(tracks.find((t) => t.language === language) ?? tracks[0] ?? null);
}

// While it plays, the line and the seek bar follow every frame; the video's own events cover seeking while paused.
function followFrames() {
  stopAtClipEnd();
  followLine();
  showPosition();
  if (playing && !playerVideo.paused) requestAnimationFrame(followFrames);
}
playerVideo.addEventListener('play', () => requestAnimationFrame(followFrames));
playerVideo.addEventListener('seeked', () => {
  followLine();
  showPosition();
});
playerVideo.addEventListener('timeupdate', () => {
  stopAtClipEnd();
  if (playerVideo.paused) {
    followLine();
    showPosition();
  }
  keepPosition();
});
playerVideo.addEventListener('pause', () => {
  keepPosition(true);
  if (playing) playing.until = null;
  showCutPlaying();
});
playerVideo.addEventListener('play', showCutPlaying);
playerVideo.addEventListener('ended', () => keepPosition(true));
playerVideo.addEventListener('error', () => {
  if (playing && playerVideo.getAttribute('src')) playerProblem.hidden = false;
});
playerVideo.addEventListener('dblclick', (e) => {
  e.preventDefault();
  fullWindow();
});

function fullWindow(on = !player.classList.contains('player--full')) {
  const active = Boolean(on);
  player.classList.toggle('player--full', active);
  document.getElementById('player-full').setAttribute('aria-pressed', String(active));
  openSpeeds(false);
  syncClipControls();
  if (active && panels.open === 'settings') showSettings(false);
  modals.sync();
  showControls();
  showExports();
}

// ── Making subtitles, from the player ──

/** How making the playing video's subtitles is going, over the tabs; and Make subtitles where it applies. */
function showMaking() {
  if (!playing) return;
  const job = speechJobs.get(playing.id);
  const active = job && !['done', 'failed'].includes(job.state);
  const model = speech.models.find((m) => m.id === speech.settings?.model);
  const offered = speech.available && !active;
  const empty = playing.tracks.length === 0;
  const pending = !serviceInUse() && model && !model.fetched;
  const pendingSize = pending
    ? (model.arrived ? `${fileSize(model.arrived)} of ${fileSize(model.size)}` : fileSize(model.size))
    : '';
  const pendingNote = pending
    ? (model.arrived ? 'the rest downloads when you next use it' : 'downloads when you first use it')
    : '';
  playerNone.hidden = !empty;
  document.getElementById('player-make-first').hidden = !offered;
  document.getElementById('player-none-note').textContent = speech.available
    ? pending
      ? `Chaya can listen to this video on this PC and write them. Nothing is uploaded. ${model.name} (${pendingSize})${model.arrived ? ': ' : ' '}${pendingNote}.`
      : 'Chaya can listen to this video on this PC and write them. Nothing is uploaded.'
    : 'This video came without subtitles.';
  playerMakeBox.hidden = !speech.available || empty;
  document.getElementById('player-make').hidden = !offered;
  const modelLabel = model
    ? (pending ? `${model.name} (${pendingSize}, ${pendingNote})` : model.name)
    : 'the model picked in the settings';
  document.getElementById('player-make-note').textContent =
    `Listens with ${modelLabel}, in the language it hears, and replaces that language's file.`;
  clearTimeout(showMaking.timer);
  playerMaking.hidden = !job;
  if (!job) return;
  document.getElementById('player-making-text').textContent = speechText(job);
  const share = { model: job.total ? (100 * job.done) / job.total : 0, listening: job.percent, done: 100 }[job.state] ?? 0;
  playerMaking.style.setProperty('--p', String(share));
  const action = document.getElementById('player-making-action');
  action.hidden = job.state === 'done';
  action.textContent = job.state === 'failed' ? 'Try again' : 'Stop';
  if (job.state === 'done') showMaking.timer = setTimeout(() => (playerMaking.hidden = true), 5000);
}

function makeSubtitles() {
  if (playing) tauri.core.invoke('make_subtitles', { id: playing.id });
}

document.getElementById('player-make').addEventListener('click', makeSubtitles);
document.getElementById('player-make-first').addEventListener('click', makeSubtitles);
document.getElementById('player-making-action').addEventListener('click', () => {
  if (!playing) return;
  const failed = speechJobs.get(playing.id)?.state === 'failed';
  tauri.core.invoke(failed ? 'make_subtitles' : 'stop_subtitles', { id: playing.id });
});

/** A `speech` event about the video playing. */
function playerHeard(job) {
  if (playing?.id !== job.id) return;
  showMaking();
  if (job.state === 'done') reloadSubtitles(job.id, job.language);
}

// ── The player's keys ──

// Back: from a clip to its video, as Esc does; from the video to the place under it
document.getElementById('player-close').addEventListener('click', () => (playing?.cut != null ? closeCut() : closePlayer()));
document.getElementById('player-full').addEventListener('click', () => fullWindow());
document.getElementById('player-restart').addEventListener('click', () => {
  playerVideo.currentTime = 0;
  if (playerResumed.contains(document.activeElement)) {
    (playerVideo && !playerVideo.hidden ? playerVideo : document.getElementById('player-close'))?.focus();
  }
  playerResumed.hidden = true;
});
for (const open of ['player-open', 'player-problem-open']) {
  document.getElementById(open).addEventListener('click', () => {
    const id = playing?.id;
    playerVideo.pause();
    if (id !== undefined) openDownloadFile(id);
  });
}
document.getElementById('player-folder').addEventListener('click', () => {
  if (playing) showDownloadFile(playing.id);
});
// The player's own keys, wherever the focus is while it is open; the window's (Ctrl+L, the tab keys) wait until it is
// closed. Taken before anything else hears them.
document.addEventListener(
  'keydown',
  (e) => {
    if (player.hidden) return;
    // While Settings is open over the player, let Settings handle navigation and let Escape close Settings first.
    if (panels.open === 'settings') {
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        showSettings(false);
      }
      return;
    }
    if (
      e.shiftKey &&
      !e.ctrlKey &&
      !e.altKey &&
      !e.metaKey &&
      (e.key === 'Enter' || e.key === ' ') &&
      e.target instanceof Element &&
      e.target.closest('.player__line')
    ) {
      return;
    }
    e.stopPropagation();
    // The Export dialog, while it is open, has the keys to itself.
    if (!exportBox.hidden) {
      exportKey(e);
      return;
    }
    showControls();
    const onButton = e.target instanceof Element && e.target.closest('button, [role="tab"]');
    const typing = e.target instanceof Element && e.target.closest('input, textarea, select');
    const edge = e.target instanceof Element && e.target.closest('.cut__edge');
    const key = e.key.toLowerCase();
    if (e.key === 'Escape') {
      if (typing && e.target.closest('.line__edit')) stopEditing(false);
      else if (typing) e.target.blur();
      else if (!playerSpeedPanel.hidden) openSpeeds(false);
      else if (player.classList.contains('player--full')) fullWindow(false);
      else if (playing?.pick) pickLines(null);
      else if (playing?.cut !== null && playing?.cut !== undefined) closeCut();
      else closePlayer();
    } else if (e.ctrlKey && key === 'b' && !e.shiftKey && !e.altKey) {
      e.preventDefault();
      makeClip();
    } else if (e.ctrlKey && key === 'e' && !e.shiftKey && !e.altKey) {
      e.preventDefault();
      openExport();
    } else if (typing) {
      // The field's own: a name typed, Enter to keep it.
      if (e.key === 'Enter' && e.target === cutName) cutName.blur();
      // A line being corrected: Enter keeps it, Shift+Enter breaks it in two.
      if (e.key === 'Enter' && !e.shiftKey && e.target.closest('.line__edit')) {
        e.preventDefault();
        stopEditing(true);
      }
    } else if (edge && !e.ctrlKey && !e.metaKey && nudgeEdge(edge === cutStart ? 'start' : 'end', e.key, e.altKey)) {
      e.preventDefault();
    } else if (e.ctrlKey && !e.altKey && !e.shiftKey && (e.key === 'ArrowLeft' || e.key === 'ArrowRight') && playing?.chapters.length) {
      e.preventDefault();
      goChapter(e.key === 'ArrowRight' ? 1 : -1);
    } else if (e.ctrlKey || e.altKey || e.metaKey) {
      // Not the player's.
    } else if (allowSingleKeyShortcut(e, appearance.shortcuts)) {
      if (key === 'f') {
        fullWindow();
      } else if (key === 'm') {
        playerMute.click();
      } else if (key === 'c' && playing?.tracks.length) {
        setCaptions(!captionsOn);
      } else if ((key === 'i' || key === 'o') && cutClip()) {
        edgeAtPlayhead(key === 'i' ? 'start' : 'end', e.shiftKey);
      } else if (e.key === '<' || e.key === '>') {
        e.preventDefault();
        stepSpeed(e.key === '>' ? 1 : -1);
      }
    } else if (e.key === ' ' && !onButton) {
      e.preventDefault();
      togglePlay();
    } else if (e.target instanceof Element && e.target.closest('#player-tabs [role="tab"]')) {
      if (moveTab(e.key)) e.preventDefault();
    } else if (e.target instanceof Element && e.target.closest('#cut-chapters .cut__chapter')) {
      const lane = document.getElementById('cut-chapters');
      if (moveRovingFocus(lane.querySelectorAll('.cut__chapter'), e.target.closest('.cut__chapter'), e.key)) e.preventDefault();
    } else if (e.target instanceof Element && e.target.closest('#cut-clips .cut__other')) {
      const lane = document.getElementById('cut-clips');
      if (moveRovingFocus(lane.querySelectorAll('.cut__other'), e.target.closest('.cut__other'), e.key)) e.preventDefault();
    } else if (e.target instanceof Element && e.target.closest('#player-seek')) {
      const next = seekKey(playerVideo.currentTime, playerVideo.duration, e.key);
      if (next !== null) {
        e.preventDefault();
        if (playing) playing.until = null;
        playerVideo.currentTime = next;
        showPosition();
      }
    } else if ((e.key === 'ArrowLeft' || e.key === 'ArrowRight') && !onButton) {
      const next = seekKey(playerVideo.currentTime, playerVideo.duration, e.key);
      if (next !== null) {
        e.preventDefault();
        if (playing) playing.until = null;
        playerVideo.currentTime = next;
        showPosition();
      }
    }
  },
  true,
);
// A removed download takes its player with it.
tauri?.event.listen('download', ({ payload }) => {
  if (payload.type === 'removed' && playing?.id === payload.id) closePlayer();
});

// ── Subtitles made on the PC ────────────────────────────────────────────────────────────────
//
// A speech model listens to a saved video on this PC and its subtitles are saved next to it (`speech.rs`). Make subtitles
// is in the player's bar; Settings › Speech recognition picks the model, the language spoken, and whether every
// download gets subtitles. A service can listen instead (`cloud`): Groq, OpenAI or Gemini once their key is saved under
// AI model, or the person's own at an address they give; it is sent the sound. How each is getting on is in its row
// and over the player.

const speechBox = document.getElementById('settings-speech');
const speechModels = document.getElementById('speech-models');
const speechLanguage = document.getElementById('speech-language');
const speechLanguageNote = document.getElementById('speech-language-note');
const speechEvery = document.getElementById('speech-every');
const speechCard = document.getElementById('speech-card');
const speechUsed = document.getElementById('speech-used');
const speechSent = document.getElementById('speech-sent');
const speechOwnAddress = document.getElementById('speech-own-address');
const speechOwnModel = document.getElementById('speech-own-model');
const speechOwnKey = document.getElementById('speech-own-key');
const speechOwnNote = document.getElementById('speech-own-note');
// Whisper's languages most people here will want, named in English by the window; the rest are detected.
const LANGUAGES = ['ar', 'bn', 'cs', 'da', 'de', 'el', 'en', 'es', 'fa', 'fi', 'fr', 'gu', 'he', 'hi', 'hu', 'id', 'it',
  'ja', 'ko', 'mr', 'ms', 'nl', 'no', 'pa', 'pl', 'pt', 'ro', 'ru', 'sv', 'ta', 'te', 'th', 'tr', 'uk', 'ur', 'vi', 'zh'];

/** What the app says of speech recognition: whether it is here, and on a graphics card, the person's choices, the
 * models. */
let speech = { available: false, card: false, settings: null, models: [], clouds: [], ownKey: false };

async function loadSpeech() {
  const status = await tauri.core.invoke('speech_status').catch(() => null);
  if (!status) return;
  speech = status;
  for (const job of status.jobs) speechJobs.set(job.id, job);
  showSpeechSettings();
  showMaking();
}

/** Where the model is listening, as the making card says it; a service, by its name and model. */
const LISTENING_ON = {
  graphicsCard: ' on the graphics card',
  processorAfterCard: ' on the processor (the graphics card couldn’t run this model)',
};

function listeningOn(job) {
  return job.on === 'service' ? (job.model ? ` with ${job.model}` : '') : LISTENING_ON[job.on] ?? '';
}

function speechText(job) {
  switch (job.state) {
    case 'waiting':
      return 'Waiting to make subtitles';
    case 'model':
      return `Fetching the speech model · ${fileSize(job.done)} of ${fileSize(job.total)}`;
    case 'sound':
      return 'Making subtitles · Reading the sound';
    case 'listening': {
      const left = secondsLeft(speechPace.get(job.id), Date.now(), job.percent);
      return `Making subtitles${listeningOn(job)} · ${listeningWords(job.percent, left, timeLeft)}`;
    }
    case 'done': {
      // Where it listened and how long it took, so the graphics card and the processor can be compared.
      const where = { graphicsCard: ' on the graphics card', service: '' }[job.on] ?? ' on the processor';
      const by = job.model ? ` with ${job.model}` : '';
      const made = job.seconds == null ? `Subtitles made${by}` : `Subtitles made${by}${where} in ${timeLeft(job.seconds)}`;
      return job.on === 'processorAfterCard' ? `${made}. The graphics card couldn’t run this model.` : made;
    }
    default:
      return job.message ?? 'Subtitles couldn’t be made.';
  }
}

function showSpeechSettings() {
  const activeEl = speechModels.contains(document.activeElement) ? document.activeElement : null;
  const activePick = activeEl?.dataset.speechPick ?? null;
  const activeDelete = activeEl?.dataset.speechDelete ?? null;
  speechBox.hidden = !speech.available;
  drawJumps();
  if (!speech.available) return;
  const { settings } = speech;
  speechUsed.textContent = speech.used ? `Models on this PC: ${fileSize(speech.used)}` : 'No models on this PC yet';
  speechModels.replaceChildren(
    ...speech.models.map((model) => {
      const li = document.createElement('li');
      li.className = 'model';
      // A model no longer offered is only here to be deleted, so there is nothing to pick.
      const pick = document.createElement(model.retired ? 'div' : 'button');
      pick.className = model.retired ? 'model__gone' : 'model__pick';
      if (!model.retired) {
        pick.type = 'button';
        pick.dataset.speechPick = `local:${model.id}`;
      }
      const inUse = model.id === settings.model && !serviceInUse();
      if (!model.retired) pick.setAttribute('aria-pressed', String(inUse));
      const name = span('model__name', '');
      name.append(span('', model.name));
      if (inUse) name.append(span('model__tag model__tag--use', model.fetched ? 'In use' : 'Chosen'));
      if (model.fetched) name.append(span('model__tag model__tag--ready', 'Downloaded'));
      else if (model.arrived) name.append(span('model__tag model__tag--part', 'Partly downloaded'));
      else if (!model.retired) name.append(span('model__tag model__tag--absent', 'Not downloaded'));
      const meta = span('model__meta', '');
      const size = model.fetched || !model.arrived ? fileSize(model.size) : `${fileSize(model.arrived)} of ${fileSize(model.size)}`;
      const where = model.retired
        ? 'no longer used'
        : model.fetched
          ? ''
          : model.arrived
            ? 'the rest downloads when you next use it'
            : 'downloads when you first use it';
      meta.append(span('num', size), ...[where, model.note].filter(Boolean).map((part) => ` · ${part}`));
      pick.append(name, meta);
      if (!model.retired) pick.addEventListener('click', () => saveSpeech({ model: model.id, service: null }));
      li.append(pick);
      if (model.fetched || model.arrived) {
        const room = fileSize(model.fetched ? model.size : model.arrived);
        const remove = pill('Delete', async () => {
          const refused = await tauri.core.invoke('delete_speech_model', { id: model.id }).then(() => null, String);
          await loadSpeech();
          if (refused) speechUsed.textContent = refused;
        });
        remove.classList.add('model__delete');
        remove.dataset.speechDelete = model.id;
        remove.setAttribute('aria-label', `Delete ${model.name} from this PC, freeing ${room}`);
        remove.title = model.retired ? `Free ${room}` : `Free ${room}; downloads again when you next use it`;
        li.append(remove);
      }
      return li;
    }),
  );
  // The services that can listen instead: each one a key is saved for, and the person's own once it is set up
  const clouds = speech.clouds.filter((cloud) => cloud.ready);
  speechModels.append(
    ...clouds.map((cloud) => {
      const li = document.createElement('li');
      li.className = 'model';
      const pick = document.createElement('button');
      pick.type = 'button';
      pick.className = 'model__pick';
      pick.dataset.speechPick = `cloud:${cloud.id}`;
      const inUse = cloud.id === serviceInUse()?.id;
      pick.setAttribute('aria-pressed', String(inUse));
      const name = span('model__name', '');
      name.append(span('', cloud.id === 'own' ? ownHost() ?? cloud.name : cloud.name));
      if (inUse) name.append(span('model__tag model__tag--use', 'In use'));
      name.append(span('model__tag', 'Sent the sound'));
      const meta = span('model__meta', '');
      meta.append(span('', [cloud.model, cloud.price].filter(Boolean).join(' · ')));
      pick.append(name, meta);
      pick.addEventListener('click', () => saveSpeech({ service: cloud.id }));
      li.append(pick);
      return li;
    }),
  );
  if (activeEl) {
    let target = null;
    if (activePick != null) {
      target = speechModels.querySelector(`[data-speech-pick="${CSS.escape(activePick)}"]`);
    } else if (activeDelete != null) {
      target =
        speechModels.querySelector(`[data-speech-delete="${CSS.escape(activeDelete)}"]`) ||
        speechModels.querySelector(`[data-speech-pick="${CSS.escape(`local:${activeDelete}`)}"]`);
    }
    if (!target || target.offsetParent === null) {
      target = [...speechModels.querySelectorAll('.model__pick')].find((el) => el.offsetParent !== null) ?? null;
    }
    if (target && target.offsetParent !== null) target.focus();
  }
  const chosen = serviceInUse();
  speechSent.textContent = chosen
    ? `The video’s sound is sent to ${chosen.id === 'own' ? ownHost() ?? 'your service' : chosen.name}${chosen.id === 'own' ? '' : ' with your key'} (${[chosen.model, chosen.price].filter(Boolean).join(', ')}).`
    : clouds.length ? '' : 'Save a Groq, OpenAI or Gemini key under AI model to have them listen instead: far more accurate, in seconds, for a few cents.';
  if (document.activeElement !== speechOwnAddress) speechOwnAddress.value = settings.ownAddress ?? '';
  if (document.activeElement !== speechOwnModel) speechOwnModel.value = settings.ownModel ?? '';
  speechOwnKey.placeholder = speech.ownKey ? 'Saved in Windows Credential Manager' : 'None';
  if (!speechLanguage.options.length) {
    const named = LANGUAGES.map((code) => [code, languageName(code)]).sort((a, b) => a[1].localeCompare(b[1]));
    speechLanguage.replaceChildren(
      new Option('Detected', ''),
      ...named.map(([code, name]) => new Option(name, code)),
    );
  }
  speechLanguage.value = settings.language ?? '';
  speechLanguageNote.textContent = serviceInUse() ? '' : languageNote();
  for (const b of speechEvery.querySelectorAll('button')) {
    b.setAttribute('aria-pressed', String(b.dataset.every === String(settings.everyDownload)));
  }
  document.getElementById('speech-card-box').hidden = !speech.card;
  for (const b of speechCard.querySelectorAll('button')) {
    b.setAttribute('aria-pressed', String(b.dataset.card === String(settings.graphicsCard)));
  }
}

/** What the person should know of the picked model's languages: all it knows while the language is detected, and, when the
 * one chosen is none of them, that the model for any language listens instead (`Settings::listening_model`). */
function languageNote() {
  const model = speech.models.find((m) => m.id === speech.settings.model);
  const any = speech.models.find((m) => m.default);
  if (!model?.languages?.length || !any) return '';
  const { language } = speech.settings;
  if (language && model.languages.includes(language)) return '';
  if (language) return `${model.name} doesn’t know ${languageName(language)}, so ${any.name} listens instead.`;
  const known = model.languages.map(languageName).sort((a, b) => a.localeCompare(b));
  return `${model.name} knows ${new Intl.ListFormat('en').format(known)}. For any other, choose the language here or ${any.name} above.`;
}

function saveSpeech(change) {
  speech.settings = { ...speech.settings, ...change };
  showSpeechSettings();
  showMaking();
  return tauri.core.invoke('set_speech', { settings: speech.settings }).catch(() => loadSpeech());
}

/** The service chosen to listen, while it can (a key saved for it, or the person's own set up); else this PC listens. */
function serviceInUse() {
  return speech.clouds.find((cloud) => cloud.id === speech.settings.service && cloud.ready) ?? null;
}

/** The person's own service, named by its host ("192.168.1.10"), or null while its address is not one. */
function ownHost() {
  try {
    return new URL(speech.settings.ownAddress ?? '').hostname || null;
  } catch {
    return null;
  }
}

// The person's own service: its address and model saved as typed (then offered once both are there), its key kept in
// Credential Manager, and *Test*, which sends it a second of silence.
speechOwnAddress.addEventListener('change', async () => {
  speechOwnNote.textContent = '';
  await saveSpeech({ ownAddress: speechOwnAddress.value.trim() || null });
  loadSpeech();
});
speechOwnModel.addEventListener('change', async () => {
  speechOwnNote.textContent = '';
  await saveSpeech({ ownModel: speechOwnModel.value.trim() || null });
  loadSpeech();
});
document.getElementById('speech-own-key-save').addEventListener('click', async () => {
  try {
    if (speechOwnKey.value.trim()) await tauri.core.invoke('set_speech_key', { key: speechOwnKey.value });
    else await tauri.core.invoke('forget_speech_key');
    speechOwnKey.value = '';
    speechOwnNote.textContent = '';
    await loadSpeech();
  } catch (message) {
    speechOwnNote.textContent = String(message);
  }
});
speechOwnKey.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') document.getElementById('speech-own-key-save').click();
});
document.getElementById('speech-own-test').addEventListener('click', async () => {
  const settings = { ...speech.settings, ownAddress: speechOwnAddress.value.trim() || null, ownModel: speechOwnModel.value.trim() || null };
  speechOwnNote.textContent = 'Sending a second of silence…';
  try {
    const seconds = await tauri.core.invoke('test_speech_service', { settings });
    speechOwnNote.textContent = `It answered in ${seconds < 10 ? seconds.toFixed(1) : Math.round(seconds)} s. It’s ready.`;
  } catch (message) {
    speechOwnNote.textContent = String(message);
  }
});

// ── Copied links ──
//
// Ctrl+Alt+D from anywhere in Windows saves the link just copied, when the person turns it on (`copied.rs`): off or
// on, and the quality it saves. The app says how each press went as `copied-link` events: nothing to save, looking
// it up, saving it, or a link to show as if pasted (a sign-in, or a choice the setting can't make).

const copiedOn = document.getElementById('copied-on');
const copiedQuality = document.getElementById('copied-quality');
/** The setting as the app has it: on, the quality, the key, and why the key couldn't be had. */
let copied = null;

function showCopied() {
  if (!copied) return;
  document.getElementById('copied-key').textContent = copied.key;
  for (const b of copiedOn.querySelectorAll('[data-copied]')) b.setAttribute('aria-pressed', String(b.dataset.copied === String(copied.on)));
  for (const b of copiedQuality.querySelectorAll('[data-wanted]')) b.setAttribute('aria-pressed', String(b.dataset.wanted === copied.quality));
  document.getElementById('copied-quality-box').hidden = !copied.on;
  const note = document.getElementById('copied-note');
  note.hidden = !copied.problem;
  note.textContent = copied.problem ?? '';
}

async function setCopied(change) {
  if (!copied) return;
  const wanted = { on: copied.on, quality: copied.quality, ...change };
  copied = { ...copied, ...wanted };
  showCopied();
  try {
    copied = await tauri.core.invoke('set_copied_link', wanted);
  } catch (message) {
    copied = { ...copied, problem: String(message) };
  }
  showCopied();
}

copiedOn.addEventListener('click', (e) => {
  const on = e.target.closest('[data-copied]')?.dataset.copied;
  if (on) setCopied({ on: on === 'true' });
});
copiedQuality.addEventListener('click', (e) => {
  const quality = e.target.closest('[data-wanted]')?.dataset.wanted;
  if (quality) setCopied({ quality });
});
tauri?.core.invoke('copied_link').then((view) => {
  copied = view;
  showCopied();
}).catch(() => (document.getElementById('settings-copied').hidden = true));

/** The notice for the last press of the key, in place of the one before: what came of that press, or the next one. */
const copiedNotice = noticeSlot((toast) => toast.remove());
tauri?.event.listen('copied-link', ({ payload }) => {
  copiedNotice(null);
  switch (payload.kind) {
    case 'nothing':
      copiedNotice(noticeFor(null, { text: 'Nothing to save', detail: 'Copy a link to a video or post, then press ' + (copied?.key ?? 'the key') + '.' }));
      break;
    case 'looking':
      copiedNotice(noticeFor(null, { text: 'Looking up the copied link…', detail: payload.url }));
      break;
    case 'saving':
      copiedNotice(noticeFor(null, {
        text: `Saving “${payload.title}”`,
        detail: payload.choice === 'post' ? 'Every picture and video in it, to Downloads' : `${payload.choice}, to Downloads`,
      }));
      break;
    case 'show':
      // As if pasted: the card says what the site wants, or offers the choices.
      address.value = payload.url;
      recognise({ fallbackToPage: false });
      break;
  }
});

speechLanguage.addEventListener('change', () => saveSpeech({ language: speechLanguage.value || null }));
speechEvery.addEventListener('click', (e) => {
  const every = e.target.closest('[data-every]')?.dataset.every;
  if (every) saveSpeech({ everyDownload: every === 'true' });
});
speechCard.addEventListener('click', (e) => {
  const card = e.target.closest('[data-card]')?.dataset.card;
  if (card) saveSpeech({ graphicsCard: card === 'true' });
});

/** When each video's listening was first seen moving, and how far it was then: the pace its time left comes from.
 * Begun again when it starts over (the processor after the graphics card). */
const speechPace = new Map();
function notePace(job) {
  const pace = speechPace.get(job.id);
  if (job.state !== 'listening' || job.percent <= 0 || (pace && (pace.on !== job.on || job.percent < pace.percent))) {
    speechPace.delete(job.id);
  }
  if (job.state === 'listening' && job.percent > 0 && !speechPace.has(job.id)) {
    speechPace.set(job.id, { at: Date.now(), percent: job.percent, on: job.on });
  }
}

tauri?.event.listen('speech', ({ payload: job }) => {
  notePace(job);
  if (job.state === 'stopped') speechJobs.delete(job.id);
  else speechJobs.set(job.id, job);
  if (tasks.has(job.id)) renderRow(job.id);
  playerHeard(job);
  // A model fetched, or failed to be: the settings say which are on this PC.
  if (['done', 'failed', 'stopped'].includes(job.state)) loadSpeech();
});
loadSpeech();

/** A section whose downloads are all narrowed away keeps no heading. */
function hideEmptySections() {
  let head = null;
  let shown = false;
  for (const node of [...downloadList.children, null]) {
    if (!node || node.classList.contains('list__head')) {
      if (head) head.hidden = !shown;
      head = node;
      shown = false;
    } else if (!node.hidden) {
      shown = true;
    }
  }
}

// "Today" becomes "Yesterday" at midnight, with the window left open.
setInterval(() => {
  if (new Date().toDateString() !== arrangedDay) arrange();
}, 60_000);

findInput.addEventListener('input', () => narrow({ words: findInput.value }));
findInput.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && findInput.value) {
    e.stopPropagation();
    findInput.value = '';
    narrow({ words: '' });
  }
});
function focusLibraryControl() {
  if (!findField.hidden) {
    findInput.focus();
    return;
  }
  const library = downloadsNone.closest('.downloads');
  const first = library ? focusableIn(library).find((el) => !downloadsNone.contains(el)) : null;
  (first ?? document.getElementById('downloads-add'))?.focus();
}

document.getElementById('narrow-clear').addEventListener('click', () => {
  const shouldFocus = downloadsNone.contains(document.activeElement);
  findInput.value = '';
  if (shouldFocus) focusLibraryControl();
  narrow({ kind: null, site: null, words: '' });
  if (shouldFocus && (document.activeElement === document.body || (findField.hidden && document.activeElement === findInput))) {
    focusLibraryControl();
  }
});

tauri?.event.listen('download', ({ payload }) => {
  if (payload.type === 'changed') taskChanged(payload.task);
  else if (payload.type === 'progress') taskProgress(payload);
  else if (payload.type === 'removed') taskRemoved(payload.id);
});

tauri?.core.invoke('list_downloads').then((list) => {
  list.forEach(taskChanged);
  // With nothing saved yet, nothing above ran: Home's section and the Library's titles still need saying
  showNarrowing();
  arrange();
  stagger(downloadList);
  downloadList.classList.add('stagger');
});

// ── The built-in browser ────────────────────────────────────────────────────────────────────
//
// The page is a webview of its own, drawn over the window where .page is: the window tells the app where that
// is whenever it moves, and hides the page while it shows something in its place (the downloads, the
// settings).

const pageEl = document.getElementById('page');
const pageLoad = document.getElementById('page-load');
const pageReload = document.getElementById('page-reload');
const notice = document.getElementById('page-notice');

let browsing = false;
/** The address the page is at, for the address bar to show again after it was edited. */
let pageUrl = '';

function boundsOf(el) {
  const r = el.getBoundingClientRect();
  return { x: r.left, y: r.top, width: r.width, height: r.height };
}

function mountAddressHome() {
  if (addressForm.parentElement !== mainLandmark) mainLandmark.prepend(addressForm);
  address.setAttribute('aria-label', 'Address');
  address.removeAttribute('title');
}

function setBrowsing(on) {
  // What was looked up belongs where it was looked up: a page's video stays with the page (looked up again when it is
  // shown again), and isn't left on Home with its qualities, as if still to be saved, after it was.
  if (on !== browsing) forget();
  browsing = on;
  document.body.classList.toggle('browsing', on);
  showPlace();
  document.querySelectorAll('[data-browsing]').forEach((el) => (el.hidden = !on));
  // Over a page, what is looked up and what the page holds are in the panel beside it, which the page steps aside for.
  if (on) {
    mediaBody.append(result, foundBox);
    foundBox.classList.add('found--open');
  } else {
    openMedia(false);
    mountAddressHome();
    addressForm.after(result);
    result.after(foundBox);
    foundBox.classList.remove('found--open');
  }
  if (!on) {
    openShield(false);
    openLive(false);
    showDownloads(false);
    hideNotice();
    forgetFound();
    pageLookedAt = '';
    foundOfferedFor = '';
    setLoading(false);
    pageUrl = '';
    hidePageStill();
  }
  if (tabsNow.tabs.length > 0) drawTabs();
}

/**
 * Opens what `text` names in the page: an address, a site, an account, or a search. In the tab shown; from the home,
 * in a new tab.
 */
async function openPage(text, signIn = false) {
  forget();
  const first = !browsing;
  if (first) setBrowsing(true);
  foundFiles.hideOffer();
  showDownloads(false);
  // Laid out first, so the page opens where .page is.
  await new Promise(requestAnimationFrame);
  try {
    const url = await tauri.core.invoke('open_page', { text, bounds: boundsOf(pageEl), signIn, newTab: first });
    pageUrl = url;
    address.value = url;
    address.blur();
  } catch (message) {
    if (first) setBrowsing(false);
    // Over a page, a line above it rather than a card: the page is still the one shown.
    if (browsing) showNotice(String(message));
    else showProblem(text, String(message));
  }
}

/** The window's own home, which is also where a new tab starts: every tab stays open behind it. */
function goHome() {
  if (playing) closePlayer();
  tauri.core.invoke('go_home');
  setBrowsing(false);
  address.value = '';
  foundFiles.hideOffer();
  address.focus();
}

// ── Tabs ────────────────────────────────────────────────────────────────────────────────────
//
// The app keeps the tabs (`browser.rs`) and says how they are after every change; the window draws them, in the title
// bar's row, whenever any is open.

const tabstrip = document.getElementById('tabstrip');
const tabList = tabstrip.querySelector('.tabstrip__tabs');
const tabTemplate = document.getElementById('tab-template');
/** The tabs as last heard, and the one the window shows. */
let tabsNow = { tabs: [], active: null };
let activeTab = null;

function tabName(tab) {
  if (tab.title) return tab.title;
  return tab.url ? hostOf(tab.url) : 'New tab';
}

function showTabs(view) {
  tabsNow = view;
  drawTabs();
  if (view.active === null && browsing) {
    // The last tab shown was closed: the home again.
    setBrowsing(false);
    address.value = '';
    activeTab = null;
  } else if (view.active !== null && (view.active !== activeTab || !pageUrl)) {
    // Another tab, or the same one again after Home, which forgot where its page was
    tabShown(view.tabs.find((t) => t.id === view.active));
  }
}

function buildInactiveTab(tab) {
  const el = tabTemplate.content.firstElementChild.cloneNode(true);
  const name = tabName(tab);
  el.dataset.id = tab.id;
  el.classList.toggle('tab--loading', tab.loading);
  const title = el.querySelector('.tab__title');
  title.textContent = name;
  title.title = tab.url ? `${name}\n${tab.url}` : name;
  title.removeAttribute('aria-current');
  title.addEventListener('click', () => switchTab(tab.id));
  // A middle click closes a tab, as in any browser.
  el.addEventListener('auxclick', (e) => {
    if (e.button === 1) closeTab(tab.id);
  });
  const close = el.querySelector('.tab__close');
  close.setAttribute('aria-label', `Close ${name}`);
  close.addEventListener('click', () => closeTab(tab.id));
  return el;
}

function updateActiveTab(el, tab) {
  const name = tabName(tab);
  el.dataset.id = tab.id;
  el.classList.add('tab--active');
  el.classList.toggle('tab--loading', tab.loading);
  address.setAttribute('aria-label', name);
  address.title = tab.url ? `${name}\n${tab.url}` : name;
  const close = el.querySelector('.tab__close');
  close.setAttribute('aria-label', `Close ${name}`);
}

/** The strip: open pages in the top row. While browsing, the shown tab holds the editable address field (with its
 *  page title as its accessible name and tooltip); on Home, open tabs stay visible with none shown. */
function drawTabs() {
  const view = tabsNow;
  const focused = stripFocus(document, tabList);
  placeBrowse.hidden = view.tabs.length === 0;
  const browseCount = document.getElementById('browse-count');
  browseCount.hidden = view.tabs.length === 0;
  if (view.tabs.length === 0) {
    browseCount.replaceChildren();
    placeBrowse.title = 'Browse: the pages you have open';
  } else {
    browseCount.replaceChildren(String(view.tabs.length), span('sr-only', tabsBadgeSuffix(view.tabs.length)));
    placeBrowse.title = `Browse: ${count(view.tabs.length, 'open tab')}`;
  }
  showStrip();
  // On Home no tab is shown; Home keeps its own large address field in <main>.
  const activeId = browsing ? view.active : null;
  const activeIndex = activeId === null ? -1 : view.tabs.findIndex((t) => t.id === activeId);
  const existingActive =
    activeIndex >= 0
      ? tabList.querySelector(`.tab--active[data-id="${CSS.escape(String(activeId))}"]`)
      : null;

  let activeLi = null;
  if (existingActive && existingActive.contains(addressForm)) {
    // Keep the shown tab and its address input in place so loading or title updates never blur typing.
    activeLi = existingActive;
    updateActiveTab(activeLi, view.tabs[activeIndex]);
    const before = view.tabs.slice(0, activeIndex).map(buildInactiveTab);
    const after = view.tabs.slice(activeIndex + 1).map(buildInactiveTab);
    for (const child of [...tabList.children]) {
      if (child !== activeLi) child.remove();
    }
    activeLi.before(...before);
    activeLi.after(...after);
  } else {
    if (activeIndex < 0) mountAddressHome();
    const tabs = view.tabs.map((tab) => {
      if (tab.id !== activeId) return buildInactiveTab(tab);
      const el = tabTemplate.content.firstElementChild.cloneNode(true);
      el.querySelector('.tab__title').remove();
      const close = el.querySelector('.tab__close');
      el.insertBefore(addressForm, close);
      el.addEventListener('auxclick', (e) => {
        if (e.button === 1) closeTab(tab.id);
      });
      close.addEventListener('click', () => closeTab(tab.id));
      updateActiveTab(el, tab);
      activeLi = el;
      return el;
    });
    tabList.replaceChildren(...tabs);
  }

  if (focused && !tabstrip.hidden) {
    if (focused.address) {
      if (document.activeElement !== address && address.isConnected) address.focus();
    } else {
      const same = focused.id ? tabList.querySelector(`.tab[data-id="${CSS.escape(focused.id)}"]`) : null;
      const target =
        (same && same.querySelector(focused.close ? '.tab__close' : '.tab__title')) ||
        (activeLi && address) ||
        tabList.querySelector('.tab__title') ||
        document.getElementById('tab-new');
      target?.focus();
    }
  }
  if (activeLi && tabList.scrollWidth > tabList.clientWidth) {
    activeLi.scrollIntoView?.({ block: 'nearest', inline: 'nearest' });
  }
  showTabsBeyond();
}

/** Which sides of the strip have tabs out of sight, for it to fade there. */
function showTabsBeyond() {
  const { scrollLeft, scrollWidth, clientWidth } = tabList;
  const beyond = [scrollLeft > 1 && 'before', scrollLeft + clientWidth < scrollWidth - 1 && 'after'].filter(Boolean);
  if (beyond.length) tabList.dataset.beyond = beyond.join(' ');
  else delete tabList.dataset.beyond;
}
tabList.addEventListener('scroll', showTabsBeyond, { passive: true });
// A mouse's wheel goes up and down; the strip goes along
tabList.addEventListener('wheel', (e) => {
  if (e.deltaX || tabList.scrollWidth <= tabList.clientWidth) return;
  e.preventDefault();
  tabList.scrollLeft += e.deltaY;
}, { passive: false });
new ResizeObserver(showTabsBeyond).observe(tabList);

/** The strip shows on Home and while browsing whenever any tab is open (shell.js, stripShown); hidden in the Library
 *  and while the player or viewer covers the window. */
function showStrip() {
  tabstrip.hidden = !stripShown({ tabs: tabsNow.tabs.length, browsing, library: inLibrary(), covered: !player.hidden || !viewer.hidden });
}

function openLibrary() {
  if (playing) closePlayer();
  showDownloads(true);
}

/** Another tab is shown: the bar, the shield and what the page holds are that tab's now. */
function tabShown(tab) {
  activeTab = tab?.id ?? null;
  if (!tab) return;
  if (!browsing) setBrowsing(true);
  setAddressEditing(false);
  forget();
  forgetFound();
  hideNotice();
  pageLookedAt = '';
  // Its address, even with the keys in the field (Home starts with them there): nothing typed there was for this tab
  pageUrl = tab.url;
  address.value = tab.url;
  setLoading(tab.loading);
  tauri.core.invoke('ad_blocking').then((view) => showShield(view.shield)).catch(() => {});
}

async function switchTab(id) {
  // A tab is a place of its own: the player gives way to it.
  if (playing) closePlayer();
  if (id === activeTab && browsing) {
    // The tab under the Library: back to it.
    showDownloads(false);
    return;
  }
  if (!browsing) setBrowsing(true);
  showDownloads(false);
  await new Promise(requestAnimationFrame);
  tauri.core.invoke('switch_tab', { id, bounds: boundsOf(pageEl) }).catch((message) => showNotice(String(message)));
}

function closeTab(id) {
  tauri.core.invoke('close_tab', { id });
}

// ── Places in the top row ───────────────────────────────────────────────────────────────────
//
// Home, Browse (while any tab is open) and Library live at the left of the single top row. Which is shown follows
// from the views themselves (shell.js); the buttons only say so and go there.

const placeHome = document.getElementById('place-home');
const placeBrowse = document.getElementById('place-browse');

/** The place shown last, so a new one comes in as the window's own things do. */
let placeShown = null;

function showPlace() {
  const views = { browsing, library: document.body.classList.contains('showing-downloads') };
  const place = placeOf(views);
  // Home and the Library rise in; a page is drawn over the window and comes in as it loads.
  if (placeShown && place !== placeShown && place !== 'browse') enterPlace();
  placeShown = place;
  for (const el of document.querySelectorAll('.places .place')) {
    if (el.dataset.place === place) el.setAttribute('aria-current', 'page');
    else el.removeAttribute('aria-current');
  }
}

/** The window's place rising in (`--anim-enter`, `--dur-enter`: a fade alone under reduced motion). */
function enterPlace() {
  const main = document.querySelector('.main');
  main.style.animation = 'none';
  void main.offsetWidth;
  main.style.animation = 'var(--anim-enter) var(--dur-enter) var(--ease-out) both';
  main.addEventListener('animationend', () => (main.style.animation = ''), { once: true });
}

placeHome.addEventListener('click', () => {
  if (playing) closePlayer();
  if (browsing) goHome();
  else showDownloads(false);
});
document.getElementById('place-library').addEventListener('click', openLibrary);
placeBrowse.addEventListener('click', () => {
  const id = tabToBrowse(tabsNow, activeTab);
  if (id !== null) switchTab(id);
});
showPlace();

/** The tab `step` places along from the one shown (or the first or last from the home), as Ctrl+Tab goes. */
function cycleTabs(step) {
  const { tabs } = tabsNow;
  if (!tabs.length) return;
  const at = tabs.findIndex((t) => t.id === activeTab);
  const next = at < 0 ? (step > 0 ? 0 : tabs.length - 1) : (at + step + tabs.length) % tabs.length;
  switchTab(tabs[next].id);
}

/** The tab key `e` is (with Ctrl held), named as `tab_key` in `browser.rs` names one pressed in a page. */
function tabKeyOf(e) {
  const key = e.key.toLowerCase();
  if (key === 't' && !e.shiftKey) return 'new-tab';
  if (key === 'w' && !e.shiftKey) return 'close-tab';
  if (key === 'tab') return e.shiftKey ? 'previous-tab' : 'next-tab';
  if (/^[1-9]$/.test(key) && !e.shiftKey) return `tab-${key}`;
  return null;
}

function tabKey(name) {
  if (name === 'new-tab') {
    goHome();
  } else if (name === 'close-tab') {
    // The tab shown, never Chaya's own window.
    if (inLibrary()) showDownloads(false);
    else if (browsing && activeTab !== null) closeTab(activeTab);
  } else if (name === 'next-tab' || name === 'previous-tab') {
    cycleTabs(name === 'next-tab' ? 1 : -1);
  } else if (name === 'address') {
    if (inLibrary()) showDownloads(false);
    address.focus();
    address.select();
  } else if (name.startsWith('tab-')) {
    // Ctrl+9 is the last tab, as in any browser.
    const { tabs } = tabsNow;
    const n = Number(name.slice(4));
    const tab = n === 9 ? tabs[tabs.length - 1] : tabs[n - 1];
    if (tab) switchTab(tab.id);
  }
}

tauri?.event.listen('tabs', ({ payload }) => showTabs(payload));
// Pressed with the focus in a page (Windows): WebView2 hands them here.
tauri?.event.listen('tab-key', ({ payload }) => tabKey(payload));
tauri?.core.invoke('list_tabs').then(showTabs).catch(() => {});
document.getElementById('tab-new').addEventListener('click', goHome);

const pageStill = document.getElementById('page-still');
/** Counts the calls to showPageView, so a slow picture of the page is not shown after the panel has closed. */
let pageViews = 0;

/** The narrowest a page is made to stand beside an open panel; narrower, a still picture of it stands in. */
const NARROWEST_PAGE = 360;
/** The room between the page and the sheet beside it: none, the sheet's hairline edge meets the page. */
const PANEL_GAP = 0;

/** The panel open over the page, if one is. */
function openPanel() {
  return { settings: settingsPanel, shield: shieldPanel, media: mediaPanel, live: livePanel }[panels.open] ?? null;
}

/** Where the page goes: its place in the window, narrowed to what an open panel leaves beside it; null when that is
 * too narrow to be of use. */
function pageBounds() {
  const bounds = aboveToasts(boundsOf(pageEl));
  const panel = openPanel();
  if (!panel) return bounds;
  // Whole pixels, short of the sheet: a page a fraction wider covered its hairline edge.
  const width = Math.min(bounds.width, Math.floor(panel.getBoundingClientRect().left - PANEL_GAP - bounds.x));
  return width >= NARROWEST_PAGE ? { ...bounds, width } : null;
}

/** `bounds` made shorter, where notices are shown, to end above them: the page is drawn over the window, so a
 *  notice can't lie over it. */
function aboveToasts(bounds) {
  if (!toasts.childElementCount) return bounds;
  const top = toasts.getBoundingClientRect().top - 8;
  if (top >= bounds.y + bounds.height) return bounds;
  return { ...bounds, height: Math.max(NARROWEST_PAGE / 2, top - bounds.y) };
}

/**
 * Shows the page unless something is shown in its place. The page is drawn over the window, so a panel can't lie
 * over it: while one is open the page steps aside for it and keeps playing; where the window is too narrow for both,
 * the page is hidden and a still picture of it stands in its place.
 */
async function showPageView({ glide = false } = {}) {
  showStrip();
  if (!browsing) return;
  const view = ++pageViews;
  const panel = openPanel();
  // The window's own views over the page's place: the Library, the player and the viewer.
  const covered = document.body.classList.contains('showing-downloads') || !player.hidden || !viewer.hidden;
  if (covered) {
    // It keeps its place and size underneath. Its place is laid out at nothing while covered, so it used to be put
    // there, and a page such as YouTube's then had to build itself again, in grey, as it came back.
    stopGlide();
    pageShown = false;
    tauri.core.invoke('show_page', { visible: false });
    return;
  }
  const bounds = pageBounds();
  if (panel && !bounds && pageStill.hidden) {
    const picture = await tauri.core.invoke('page_picture').catch(() => null);
    if (view !== pageViews) return;
    if (picture) {
      pageStill.src = picture;
      pageStill.hidden = false;
    }
  }
  if (bounds) {
    hidePageStill();
    putPage(bounds, glide && pageShown);
  }
  pageShown = !!bounds;
  tauri.core.invoke('show_page', { visible: !!bounds });
}

/** Where the page was last put, and whether it is shown: only a page in view glides. */
let pagePlaced = null;
let pageShown = false;
let gliding = 0;

/** How long the window's own things take to move into place (`--dur-morph`): none under reduced motion. */
function motionMs() {
  return parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--dur-morph')) || 0;
}

/** Puts the page at `to`: gliding there from where it is, eased out as a panel comes in, or at once. */
function putPage(to, glide) {
  stopGlide();
  const from = pagePlaced;
  const ms = glide && from && !samePlace(from, to) ? motionMs() : 0;
  // Where the page is going, for the tour to check that it leaves an open panel uncovered.
  pageEl.dataset.placed = [to.x, to.y, to.width, to.height].map(Math.round).join(' ');
  if (!ms) {
    pagePlaced = to;
    tauri.core.invoke('place_page', { bounds: to });
    return;
  }
  const start = performance.now();
  const step = (now) => {
    const k = (now - start) / ms;
    pagePlaced = glideAt(from, to, easeOut(k));
    tauri.core.invoke('place_page', { bounds: pagePlaced });
    if (k < 1) gliding = requestAnimationFrame(step);
  };
  gliding = requestAnimationFrame(step);
}

function stopGlide() {
  cancelAnimationFrame(gliding);
}

/**
 * Shows a panel the page steps aside for, or closes it. Closed over a page, it stays until the page has glided back
 * over it, so the page covers it as it uncovered it, instead of it vanishing and leaving a gap for the page to fill.
 */
function drawPanel(el, open) {
  clearTimeout(el.leaving);
  if (open) el.hidden = false;
  else if (!el.hidden) {
    const ms = browsing && pageShown ? motionMs() : 0;
    if (!ms) el.hidden = true;
    else el.leaving = setTimeout(() => (el.hidden = openPanel() !== el), ms);
  }
}

function hidePageStill() {
  pageStill.hidden = true;
  pageStill.removeAttribute('src');
}

/** The Library, a place: shown over Home or over a page, which it leaves as it was. Its narrowing applies only while
 *  it is shown, so rows are narrowed again. */
function showDownloads(on) {
  if (on) {
    openMedia(false);
    openLive(false);
  }
  document.body.classList.toggle('showing-downloads', on);
  showStrip();
  showPlace();
  showLibrary();
  narrow({});
  showPageView();
}

function setLoading(loading) {
  pageLoad.toggleAttribute('data-loading', loading);
  pageReload.querySelector('use').setAttribute('href', loading ? '#i-close' : '#i-retry');
  const label = loading ? 'Stop' : 'Reload';
  pageReload.setAttribute('aria-label', label);
  pageReload.title = label;
}

function showNotice(text, action, onAction) {
  setAddressEditing(false);
  notice.querySelector('.notice__text').textContent = text;
  // In the address field it can be cut short: the whole of it under the pointer
  notice.title = text;
  const button = notice.querySelector('.notice__action');
  button.hidden = !action;
  button.textContent = action ?? '';
  button.onclick = () => {
    hideNotice();
    onAction?.();
  };
  notice.hidden = false;
}

function hideNotice() {
  notice.hidden = true;
}

addressField.addEventListener('click', (e) => {
  if (e.target === address || notice.contains(e.target)) return;
  address.focus();
  if (browsing) address.select();
});
address.addEventListener('mousedown', () => {
  if (!browsing || document.activeElement === address) return;
  // Heard wherever the button is let go: a press dragged out of the field must not wait for the next click in it
  document.addEventListener('mouseup', (e) => {
    if (e.target !== address) return;
    e.preventDefault();
    address.select();
  }, { once: true });
});
address.addEventListener('focus', () => {
  if (browsing && !addressField.hasAttribute('data-editing')) address.select();
});

/** The page's address, in the address bar unless the person is typing there. */
function pageAt(url) {
  pageUrl = url;
  if (document.activeElement !== address && !addressField.hasAttribute('data-editing')) address.value = url;
}

// The page follows .page as the window lays out: resized, or moved by a card or a notice above it.
const placePage = () => {
  if (browsing) showPageView();
};
new ResizeObserver(placePage).observe(pageEl);
new ResizeObserver(placePage).observe(document.querySelector('.main'));
new ResizeObserver(() => {
  const h = Math.round(topHeader.getBoundingClientRect().height);
  if (h > 0) document.documentElement.style.setProperty('--sheet-top', `${h}px`);
  placePage();
}).observe(topHeader);

/** Back from the Downloads list is back to the page it covers; from the page, the page's own history. */
function goBack() {
  if (document.body.classList.contains('showing-downloads')) showDownloads(false);
  else tauri.core.invoke('page_action', { action: 'back' });
}
document.getElementById('page-back').addEventListener('click', goBack);
document.getElementById('page-forward').addEventListener('click', () => tauri.core.invoke('page_action', { action: 'forward' }));
pageReload.addEventListener('click', () =>
  tauri.core.invoke('page_action', { action: pageLoad.hasAttribute('data-loading') ? 'stop' : 'reload' }),
);

tauri?.event.listen('page', ({ payload }) => {
  // Only the tab shown speaks to the bar; the others' titles and loading show in the strip.
  if (!browsing || payload.tab !== activeTab) return;
  switch (payload.type) {
    case 'loading':
      setLoading(true);
      pageAt(payload.url);
      forgetFound();
      break;
    case 'loaded':
      setLoading(false);
      pageAt(payload.url);
      break;
    case 'popup':
      // Only once the tabs are full; otherwise it opens in a new tab.
      showNotice(`This page tried to open ${hostOf(payload.url)} in a new tab, but ten are open.`, 'Open it here', () => openPage(payload.url));
      break;
    case 'blocked': {
      // Chaya's guard stopped the page going, or opening a window, somewhere the person may not have meant.
      const what = payload.popup ? 'a pop-up' : 'a redirect';
      showNotice(`Blocked ${what} to ${hostOf(payload.url)}.`, 'Open', () =>
        tauri.core
          .invoke('open_blocked', { tab: payload.tab, url: payload.url, popup: payload.popup })
          .catch((message) => showNotice(String(message))),
      );
      break;
    }
    case 'saving':
      showNotice(`Saving ${payload.name} in Downloads.`, 'Show', () => showDownloads(true));
      break;
  }
});

// ── What the page holds ─────────────────────────────────────────────────────────────────────
//
// While a page is shown, the window asks every so often what its players have loaded. The main video gets a line
// of its own, with its Download button; the rest open under it.

const foundBox = document.getElementById('found');
const foundTemplate = document.getElementById('found-template');
/** The list on show, by address, so a new answer only adds what is new and keeps each button as it is. */
let shownFound = new Map();
let asking = false;

const FOUND_ICON = { video: 'i-video', audio: 'i-audio', stream: 'i-video', dash: 'i-video' };
const FOUND_NOUN = { video: 'Video', audio: 'Audio', stream: 'Stream', dash: 'Stream' };

function forgetFound() {
  shownFound = new Map();
  foundBox.querySelector('.found__list').replaceChildren();
  foundBox.hidden = true;
  clearPageLive();
}

/** Looks a stream found on the page up for its qualities. */
function lookUpFound(item) {
  return showLookup({
    title: item.name,
    meta: item.host,
    finding: 'Finding its qualities…',
    noun: FOUND_NOUN[item.kind],
    ask: () => tauri.core.invoke('look_up_found', { url: item.url }),
    save: (choice, subtitlePlan = null) => tauri.core.invoke('download_found', { url: item.url, choice, subtitlePlan }),
    again: () => lookUpFound(item),
  });
}

/** The page's address last looked at, so a video site's page is looked up once, when it is reached. */
let pageLookedAt = '';

/**
 * A page that is a video or post on YouTube, Instagram, TikTok or X, or a Pinterest pin, is looked up as its link is. Such sites
 * change their address without loading a new page, so the address is followed as the window asks the page.
 */
async function followPage(url) {
  if (url === pageLookedAt) return;
  pageLookedAt = url;
  try {
    const link = await tauri.core.invoke('recognise_link', { text: url });
    if (url !== pageLookedAt || !browsing) return;
    if (link.kind === 'media') lookUp(link);
    else if (link.kind === 'playlist') showPlaylist(link);
    else if (link.kind === 'account') showAccount(link);
    else forget();
  } catch {
    // Not recognised this time; the next address is.
  }
}

async function askPage() {
  if (!browsing || asking || document.body.classList.contains('showing-downloads')) return;
  asking = true;
  try {
    const page = await tauri.core.invoke('page_media');
    followPage(page.url);
    showPageMedia(page.items);
    showPageLive(page.live);
    showShield(page.ads);
    // The address may have changed with nothing new found: what is there is offered again at the new one.
    offerMedia();
  } catch {
    // No page, or it did not answer this time.
  } finally {
    asking = false;
  }
}

function showPageMedia(list) {
  if (!browsing) return;
  const listEl = foundBox.querySelector('.found__list');
  for (const item of list) {
    if (shownFound.has(item.url)) continue;
    const el = foundTemplate.content.firstElementChild.cloneNode(true);
    el.querySelector('use').setAttribute('href', `#${FOUND_ICON[item.kind]}`);
    el.querySelector('.found__name').textContent = item.name;
    const facts = [item.ad ? 'Ad' : null, FOUND_NOUN[item.kind], item.host].filter(Boolean);
    el.querySelector('.found__meta').textContent = facts.join(' · ');
    const state = el.querySelector('.found__state');
    if (item.qualities) {
      // A stream's qualities are looked up, and chosen from as a link's are.
      const choose = document.createElement('button');
      choose.type = 'button';
      choose.className = 'pill glass pressable';
      choose.textContent = 'Choose quality';
      choose.addEventListener('click', () => lookUpFound(item));
      el.querySelector('.found__action').append(choose);
    } else if (item.savable) {
      el.querySelector('.found__action').append(
        downloadButton(() => tauri.core.invoke('save_found', { url: item.url }), 'Download', state, { accessibleSubject: item.name }),
      );
    } else {
      state.append(paragraph(item.kind === 'dash' ? "Chaya can't save this kind of stream from a page yet." : "Saving streams needs Chaya's ffmpeg.", 'found__why'));
    }
    shownFound.set(item.url, el);
  }
  // The page's order: the main video first, ads last.
  const order = list.map((item) => shownFound.get(item.url));
  order.forEach((el, i) => el.classList.toggle('found__item--main', i === 0 && list[0].main));
  // Only when the list changed: putting an item back in starts its entrance again, so an unchanged list,
  // asked for every 1.5 s, would fade in over and over.
  const unchanged = order.length === listEl.children.length && order.every((el, i) => listEl.children[i] === el);
  if (!unchanged) listEl.replaceChildren(...order);
  const others = order.length - 1;
  const more = foundBox.querySelector('.found__more');
  more.hidden = others < 1;
  more.textContent = foundBox.classList.contains('found--open') ? 'Show less' : `${others} more on this page`;
  foundBox.hidden = order.length === 0;
}

foundBox.querySelector('.found__more').addEventListener('click', () => {
  foundBox.classList.toggle('found--open');
  const others = shownFound.size - 1;
  foundBox.querySelector('.found__more').textContent = foundBox.classList.contains('found--open') ? 'Show less' : `${others} more on this page`;
});

setInterval(askPage, 1500);

// ── What the page holds, from the bar ───────────────────────────────────────────────────────
//
// A pill in the bar names what was found on the page (or the video the page is, on YouTube and the other sites);
// it opens Stage's "Found on this page" beside the page, which also opens itself once for each address that has
// something to save (found.js, offerFound).

const addressForm = document.getElementById('address-form');
const mediaButton = document.getElementById('page-media');
const mediaPanel = document.getElementById('media-panel');
const mediaBody = document.getElementById('found-panel-body');
/** The address the panel last opened itself for, or was kept closed at: its only memory (found.js). */
let foundOfferedFor = '';
/** What the pill counted last, so it lights up only when something new is found. */
let mediaCount = 0;
/** What the card on show is a lookup of ("video", "post"), for the pill to name it. */
let resultNoun = '';

function openMedia(open, options) {
  panels.set('media', open, options);
}
function drawMedia(open) {
  drawPanel(mediaPanel, open);
  mediaButton.setAttribute('aria-expanded', String(open));
  if (open) mediaButton.classList.remove('page-media--new');
  else if (activePlaylist) stopPlaylistListing();
  showPageView({ glide: true });
}

function capitalised(word) {
  return word ? word[0].toUpperCase() + word.slice(1) : '';
}

/** The pill: hidden while the page holds nothing; otherwise what it holds, lit when there is something new. */
function showMediaButton() {
  if (!browsing) return;
  const card = result.childElementCount > 0;
  const items = foundBox.querySelectorAll('.found__item');
  const count = (card ? 1 : 0) + items.length;
  let label = `${count} found`;
  if (count === 1) label = card ? capitalised(resultNoun) || 'Video' : items[0].querySelector('.found__meta').textContent.split(' · ').find((f) => f !== 'Ad');
  mediaButton.querySelector('.page-media__label').textContent = label;
  mediaButton.setAttribute('aria-label', `On this page: ${label}`);
  mediaButton.hidden = count === 0;
  if (count > mediaCount && panels.open !== 'media') mediaButton.classList.add('page-media--new');
  if (count === 0) {
    mediaButton.classList.remove('page-media--new');
    openMedia(false);
  }
  mediaCount = count;
  offerMedia();
}

/** Opens the panel by itself, once for each address, when the page has a video or something to save on it. */
function offerMedia() {
  if (!browsing) return;
  const card = !!result.querySelector('.card:not(.card--failed)');
  const items = foundBox.querySelectorAll('.found__item');
  const something = card || !!foundBox.querySelector('.found__item--main');
  const liveOnly = Boolean(currentLive) && !card && items.length <= 1;
  const offer = offerFound({ address: pageLookedAt, offeredFor: foundOfferedFor, something, open: panels.open, fits: roomForPanel(), liveOnly });
  foundOfferedFor = offer.offeredFor;
  if (offer.open) openMedia(true, { focus: false });
}

/** Whether the page keeps NARROWEST_PAGE beside the panel, as pageBounds would place it. */
function roomForPanel() {
  const page = boundsOf(pageEl);
  const width = parseFloat(getComputedStyle(mediaPanel).getPropertyValue('--sheet-width')) || 360;
  return page.width - width - 2 * PANEL_GAP >= NARROWEST_PAGE;
}

new MutationObserver(showMediaButton).observe(result, { childList: true });
new MutationObserver(showMediaButton).observe(foundBox.querySelector('.found__list'), { childList: true });

mediaButton.addEventListener('click', () => panels.toggle('media'));
// Beside the page it covers nothing, so it stays open until closed: here, by its pill, or by Esc.
document.getElementById('found-panel-close').addEventListener('click', () => openMedia(false));

// ── Live stream clipping, from the bar ──────────────────────────────────────────────────────
//
// When the page is playing a live HLS stream, the browser bar shows a compact Live badge and a one-press pill
// ("Save the last 2 minutes", or the actual retained window if shorter). Pressing the pill saves immediately;
// the chevron beside it opens the docked Live clip side sheet with the other clip lengths.

const liveControls = document.getElementById('live-controls');
const liveSaveNow = document.getElementById('live-save-now');
const liveSheetToggle = document.getElementById('live-sheet-toggle');
const livePanel = document.getElementById('live-panel');
const livePanelStream = document.getElementById('live-panel-stream');
const livePanelAvail = document.getElementById('live-panel-avail');
const livePanelPresets = document.getElementById('live-panel-presets');
const livePanelStatus = document.getElementById('live-panel-status');

/** The active live stream on the current page, or null when no live stream is playing. */
let currentLive = null;
/** Whether a live clip save is currently in flight. */
let liveSaving = false;
/** Bumped on each on-demand probe so late answers for an old stream are dropped. */
let liveProbeRun = 0;

function openLive(open, options) {
  panels.set('live', open, options);
}

function clearPageLive() {
  liveProbeRun++;
  currentLive = null;
  liveSaving = false;
  liveControls.hidden = true;
  livePanelStatus.textContent = '';
  if (panels.open === 'live') openLive(false);
}

function syncLivePill() {
  if (!browsing || !currentLive) {
    liveControls.hidden = true;
    return;
  }
  liveControls.hidden = false;
  const label = liveSaving ? 'Saving clip…' : primaryPillLabel(currentLive.availableSecs);
  liveSaveNow.textContent = label;
  liveSaveNow.disabled = liveSaving || !currentLive.savable;
  liveSaveNow.title = currentLive.savable ? label : "Saving live clips needs Chaya's ffmpeg.";
}

function renderLiveSheet() {
  if (!currentLive) {
    livePanelStream.textContent = '';
    livePanelAvail.textContent = 'No live stream on this page';
    livePanelPresets.replaceChildren();
    return;
  }
  livePanelStream.textContent = currentLive.title || hostOf(currentLive.url);
  const avail = Number(currentLive.availableSecs) || 0;
  livePanelAvail.textContent = '';
  if (avail > 0) {
    livePanelAvail.append(document.createTextNode('Live · '), span('num', formatDuration(avail)), document.createTextNode(' available'));
  } else {
    livePanelAvail.textContent = 'Live · Checking window…';
  }
  const presets = clipPresets(avail);
  const buttons = presets.map((preset) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'pill glass pressable live-preset';
    if (preset.primary) btn.classList.add('live-preset--primary');
    btn.disabled = liveSaving || !currentLive.savable || preset.disabled;
    const labelEl = span('live-preset__label', preset.label);
    const durEl = span('live-preset__dur num', preset.clock);
    btn.append(labelEl, durEl);
    btn.addEventListener('click', () => saveLiveClip(preset.seconds));
    return btn;
  });
  livePanelPresets.replaceChildren(...buttons);
  if (!currentLive.savable && !liveSaving) {
    livePanelStatus.textContent = "Saving live clips needs Chaya's ffmpeg.";
  }
}

async function probeCurrentLive() {
  if (!currentLive) return;
  const url = currentLive.url;
  const run = ++liveProbeRun;
  try {
    const probe = await tauri.core.invoke('probe_live', { url });
    if (run !== liveProbeRun || !currentLive || currentLive.url !== url) return;
    if (!probe.isLive) {
      livePanelStatus.textContent = 'This stream has ended.';
      currentLive = null;
      syncLivePill();
      renderLiveSheet();
      return;
    }
    currentLive = {
      ...currentLive,
      availableSecs: probe.availableSecs,
      segmentCount: probe.segmentCount,
    };
    syncLivePill();
    renderLiveSheet();
  } catch {
    // Keep the last known window from the page's own playlist load.
  }
}

function drawLive(open) {
  drawPanel(livePanel, open);
  liveSheetToggle.setAttribute('aria-expanded', String(open));
  if (open) {
    livePanelStatus.textContent = '';
    renderLiveSheet();
    probeCurrentLive();
  }
  showPageView({ glide: true });
}

function showPageLive(list) {
  if (!browsing) return;
  const next = Array.isArray(list) && list.length > 0 ? list[0] : null;
  if (!next) {
    if (currentLive && !liveSaving) clearPageLive();
    return;
  }
  const sameUrl = currentLive && currentLive.url === next.url;
  const availableSecs = next.availableSecs > 0 ? next.availableSecs : sameUrl ? currentLive.availableSecs : 0;
  currentLive = { ...next, availableSecs };
  syncLivePill();
  if (panels.open === 'live') renderLiveSheet();
}

async function saveLiveClip(seconds) {
  if (!currentLive || !currentLive.savable || liveSaving) return;
  const url = currentLive.url;
  liveSaving = true;
  livePanelStatus.textContent = 'Saving clip…';
  syncLivePill();
  if (panels.open === 'live') renderLiveSheet();
  try {
    const saved = await tauri.core.invoke('save_live_past', { url, seconds });
    const message = savedClipMessage(saved);
    livePanelStatus.textContent = message;
    showNotice(message, 'Show', () => showDownloads(true));
  } catch (err) {
    const message = String(err);
    livePanelStatus.textContent = message;
    showNotice(message);
  } finally {
    liveSaving = false;
    syncLivePill();
    if (panels.open === 'live') renderLiveSheet();
  }
}

liveSaveNow.addEventListener('click', () => {
  if (!currentLive) return;
  saveLiveClip(primaryClipSeconds(currentLive.availableSecs));
});
liveSheetToggle.addEventListener('click', () => panels.toggle('live'));
document.getElementById('live-panel-close').addEventListener('click', () => openLive(false));

// ── The ad blocker ──────────────────────────────────────────────────────────────────────────
//
// The shield says how many ads and trackers were blocked on the page; its panel lets the person show a site's ads,
// or every site's, as the phone's ad blocker sheet does.

const shieldButton = document.getElementById('page-shield');
const shieldPanel = document.getElementById('shield-panel');
const shieldSite = document.getElementById('shield-site');
// A panel can grow after the page has stepped aside for it: the ad blocker's widens when its count and lists arrive,
// a moment after it opens, and the page then covered the panel's left edge and its Block ads buttons. The page steps
// aside again whenever the open panel's size changes.
const panelResized = () => {
  if (browsing && openPanel()) showPageView({ glide: true });
};
for (const panel of [settingsPanel, shieldPanel, mediaPanel, livePanel]) new ResizeObserver(panelResized).observe(panel);
/** The ad blocker as last heard, for the panel's buttons. */
let ads = null;

function openShield(open, options) {
  panels.set('shield', open, options);
}
function drawShield(open) {
  drawPanel(shieldPanel, open);
  shieldButton.setAttribute('aria-expanded', String(open));
  if (open) {
    tauri.core
      .invoke('ad_blocking')
      .then((view) => {
        showAds(view);
        showShield(view.shield);
      })
      .catch(() => {});
  }
  showPageView({ glide: true });
}

function adStatus({ site, enabled, blocking, blocked }) {
  if (!enabled) return 'Off: pages show their ads.';
  if (!site) return 'Nothing to block on this page.';
  if (!blocking) return `Ads are shown on ${site}.`;
  return blocked === 1 ? '1 ad or tracker blocked on this page.' : `${blocked} ads and trackers blocked on this page.`;
}

function listsNote(rules, updated) {
  const lists = 'Uses EasyList and EasyPrivacy, the lists uBlock Origin uses';
  if (rules == null) return `${lists}. Reading them…`;
  let when = 'the copies that came with Chaya';
  if (updated != null) {
    const days = Math.floor((Date.now() / 1000 - updated) / 86400);
    when = days <= 0 ? 'updated today' : days === 1 ? 'updated yesterday' : `updated ${days} days ago`;
  }
  return `${lists} (${rules.toLocaleString()} rules, ${when}). Chaya fetches fresh copies about once a week.`;
}

/** The shield's count, and the panel when it is open. */
function showShield(shield) {
  if (!shield) return;
  const badge = shieldButton.querySelector('.page-count');
  const counting = shield.enabled && shield.blocking && shield.blocked > 0;
  badge.textContent = shield.blocked > 99 ? '99+' : String(shield.blocked);
  badge.hidden = !counting;
  shieldButton.classList.toggle('page-shield--off', !(shield.enabled && shield.blocking));
  const label = `Ad blocker: ${adStatus(shield)}`;
  shieldButton.setAttribute('aria-label', label);
  shieldButton.title = label;
  if (panels.open === 'shield') showAds({ ...(ads ?? {}), shield });
}

function showAds(view) {
  ads = view;
  const { shield, updated } = view;
  document.getElementById('shield-status').textContent = adStatus(shield);
  document.getElementById('shield-lists').textContent = listsNote(shield.rules, updated);
  const siteShown = shield.enabled && Boolean(shield.site);
  shieldSite.hidden = !siteShown;
  document.getElementById('shield-site-label').hidden = !siteShown;
  document.getElementById('shield-site-label').textContent = `On ${shield.site}`;
  shieldSite.querySelectorAll('[data-site-ads]').forEach((b) =>
    b.setAttribute('aria-pressed', String((b.dataset.siteAds === 'block') === shield.blocking)),
  );
  shieldPanel.querySelectorAll('[data-all-ads]').forEach((b) =>
    b.setAttribute('aria-pressed', String((b.dataset.allAds === 'block') === shield.enabled)),
  );
}

/** A choice changes what the page loads, so the page loads again under it. */
async function chooseAds(command, args) {
  try {
    const view = await tauri.core.invoke(command, args);
    showAds(view);
    showShield(view.shield);
    tauri.core.invoke('page_action', { action: 'reload' });
  } catch (message) {
    showNotice(String(message));
  }
}

shieldButton.addEventListener('click', () => panels.toggle('shield'));
shieldSite.querySelectorAll('[data-site-ads]').forEach((button) =>
  button.addEventListener('click', () => {
    if (ads?.shield.site) chooseAds('allow_ads_on', { site: ads.shield.site, allowed: button.dataset.siteAds === 'show' });
  }),
);
shieldPanel.querySelectorAll('[data-all-ads]').forEach((button) =>
  button.addEventListener('click', () => chooseAds('block_ads', { on: button.dataset.allAds === 'block' })),
);
document.addEventListener('click', (e) => {
  if (panels.open === 'shield' && e.target.isConnected && !e.target.closest('.shield')) openShield(false);
});
document.getElementById('shield-close').addEventListener('click', () => openShield(false));

// ── Reading the address bar ─────────────────────────────────────────────────────────────────

let asked = 0;
async function recognise({ fallbackToPage = true } = {}) {
  const text = address.value.trim();
  if (!text) {
    forget();
    return;
  }
  const ask = ++asked;
  try {
    const link = await tauri.core.invoke('recognise_link', { text });
    if (ask === asked) show(link, text, { fallbackToPage });
  } catch (error) {
    console.error('recognise_link failed', error);
    if (ask === asked) showProblem(text, "Chaya couldn't check this link. Try again.");
  }
}

const foundFiles = fileSearch({
  box: document.getElementById('files'),
  offer: document.getElementById('find-files'),
  address,
  invoke: (command, args) => tauri.core.invoke(command, args),
  saveButton: downloadButton,
  pill,
  finding,
  openFolder: (url) => openPage(url, true),
  lookUp: lookUpResult,
  cancelLookUp: cancelRowLookup,
  // Over a page the search goes to Home, where its tabs stay open behind it
  home: () => (browsing ? goHome() : forget()),
  size: fileSize,
  clock: clockOf,
  shown: (on) => document.body.classList.toggle('finding-files', on),
  remembered,
  remember,
});

document.getElementById('address-form').addEventListener('submit', (e) => {
  e.preventDefault();
  setAddressEditing(false);
  recognise();
});
// A pasted link is recognised straight away, without waiting for Enter
address.addEventListener('paste', () => setTimeout(recognise));
address.addEventListener('input', () => {
  setAddressEditing(true);
  if (!address.value.trim()) forget();
});
address.addEventListener('blur', () => setAddressEditing(false));

document.addEventListener('keydown', (e) => {
  if (e.ctrlKey && e.key.toLowerCase() === 'l') {
    e.preventDefault();
    // The address is Home's and the page's, not the Library's: Ctrl+L goes back to it, as Ctrl+F goes to the Library.
    if (inLibrary()) showDownloads(false);
    address.focus();
    address.select();
  } else if (e.ctrlKey && !e.altKey && e.key.toLowerCase() === 'f' && viewer.hidden && (!browsing || inLibrary())) {
    // The Library's find box, which also finds what is said in the videos: Ctrl+F goes to the Library for it.
    if (!inLibrary()) showDownloads(true);
    if (findField.hidden) return;
    e.preventDefault();
    findInput.focus();
    findInput.select();
  } else if (e.ctrlKey && !e.altKey && tabKeyOf(e)) {
    e.preventDefault();
    tabKey(tabKeyOf(e));
  } else if (browsing && e.altKey && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) {
    // A browser's history keys, which WebView2 would otherwise spend on Chaya's own window.
    e.preventDefault();
    if (e.key === 'ArrowLeft') goBack();
    else tauri.core.invoke('page_action', { action: 'forward' });
  } else if (e.key === 'F5' || (e.ctrlKey && e.key.toLowerCase() === 'r')) {
    // A browser's reload keys reload the page. Left to WebView2 they would reload Chaya's own window instead.
    e.preventDefault();
    if (browsing) tauri.core.invoke('page_action', { action: 'reload' });
  } else if (e.key === 'Escape') {
    if (panels.open) panels.set(panels.open, false);
    else if (document.body.classList.contains('showing-downloads')) showDownloads(false);
    // Find files is Home's: over a page it waits out of sight, and Escape leaves it as it was.
    else if (!browsing && foundFiles.isSitesOpen()) foundFiles.closeSites();
    else if (!browsing && foundFiles.collapseInline()) ;
    else if (!browsing && foundFiles.isOpen()) foundFiles.close();
    else if (document.activeElement === address && browsing) {
      // Back to the page's own address.
      setAddressEditing(false);
      address.value = pageUrl;
      foundFiles.hideOffer();
      address.blur();
    } else if (document.activeElement === address) {
      setAddressEditing(false);
      address.value = '';
      foundFiles.hideOffer();
      forget();
    }
  }
});

address.focus();

// ── AI model ──
//
// Settings › AI model (`ai.rs`): a service, its key (kept in Windows Credential Manager by the app, never here once
// saved), its address for one the person names or a program on the PC, and a model from its list. *Test* asks it
// something small. Nothing else uses it yet.

const aiService = document.getElementById('ai-service');
const aiAddress = document.getElementById('ai-address');
const aiKey = document.getElementById('ai-key');
const aiModel = document.getElementById('ai-model');
const aiModels = document.getElementById('ai-models');
const aiNote = document.getElementById('ai-note');
const aiKeyNote = document.getElementById('ai-key-note');
/** What the app says of it: the services, the person's choices, which services have a key saved, which run here. */
let ai = { services: [], settings: {}, keys: [], running: [] };
/** Counts the person's changes, so an answer asked for before one does not undo it. */
let aiChanges = 0;

async function loadAi() {
  const asked = aiChanges;
  const status = await tauri.core.invoke('ai_status').catch(() => null);
  if (!status) return;
  // Chosen while the app was looking (Ollama or LM Studio can take a moment): the window's choice stands.
  if (asked !== aiChanges) status.settings = ai.settings;
  const changed = status.settings.service !== ai.settings.service || status.keys.join() !== ai.keys.join();
  ai = status;
  showAi();
  if (changed) listAiModels();
}

function aiChosen() {
  return ai.services.find((s) => s.id === ai.settings.service) ?? null;
}

function showAi() {
  const running = ai.running.join();
  if (!aiService.options.length || aiService.dataset.running !== running) {
    aiService.dataset.running = running;
    aiService.replaceChildren(
      new Option('None', ''),
      ...ai.services.map((s) => new Option(ai.running.includes(s.id) ? `${s.name} · running on this PC` : s.name, s.id)),
    );
  }
  const service = aiChosen();
  aiService.value = service?.id ?? '';
  document.getElementById('ai-address-box').hidden = !service || !(service.local || service.id === 'custom');
  aiAddress.placeholder = service?.address || 'https://…/v1';
  if (document.activeElement !== aiAddress) aiAddress.value = ai.settings.address ?? '';

  const aiKeyBox = document.getElementById('ai-key-box');
  const activeNoteEl = aiKeyNote.contains(document.activeElement) ? document.activeElement : null;
  const activeNoteAction = activeNoteEl?.dataset.aiNote ?? null;
  aiKeyBox.hidden = !service?.key;
  const saved = !!service && ai.keys.includes(service.id);
  aiKey.value = '';
  aiKey.placeholder = saved ? 'Saved · paste a new one to replace it' : 'Paste your key';
  aiKeyNote.replaceChildren();
  if (saved) {
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'ai__link';
    remove.dataset.aiNote = 'remove';
    remove.textContent = 'Remove it';
    remove.addEventListener('click', forgetAiKey);
    aiKeyNote.append('Kept in Windows Credential Manager. ', remove);
  } else if (service?.keysAt) {
    const link = document.createElement('button');
    link.type = 'button';
    link.className = 'ai__link';
    link.dataset.aiNote = 'keys';
    link.textContent = new URL(service.keysAt).host;
    link.addEventListener('click', () => {
      showSettings(false);
      openPage(service.keysAt);
    });
    aiKeyNote.append(`Make one at `, link, '.');
  }
  if (activeNoteEl) {
    const again = activeNoteAction ? aiKeyNote.querySelector(`[data-ai-note="${CSS.escape(activeNoteAction)}"]`) : null;
    const serviceControl = document.getElementById('ai-service-picker') ?? aiService;
    const fallback = !aiKeyBox.hidden && aiKey.offsetParent !== null ? aiKey : serviceControl;
    const target = again && again.offsetParent !== null ? again : fallback;
    if (target && target.offsetParent !== null) target.focus();
  }

  document.getElementById('ai-model-box').hidden = !service;
  if (document.activeElement !== aiModel) aiModel.value = ai.settings.model ?? '';
}

function sayAi(text) {
  aiNote.textContent = text;
}

function saveAi(change) {
  aiChanges += 1;
  ai.settings = { ...ai.settings, ...change };
  return tauri.core
    .invoke('set_ai', { settings: ai.settings })
    .then(() => loadTranslator())
    .catch((message) => sayAi(String(message)));
}

/** The chosen service's models, offered as the model field is typed in; a service that lists none is typed in full. */
async function listAiModels() {
  aiModels.replaceChildren();
  const service = aiChosen();
  if (!service || (service.key && !ai.keys.includes(service.id))) return;
  try {
    const names = await tauri.core.invoke('ai_models', { settings: ai.settings });
    if (ai.settings.service !== service.id) return;
    aiModels.replaceChildren(...names.map((name) => new Option(name)));
    aiModel.placeholder = names.length ? `Pick one of ${count(names.length, 'model')}, or type one` : 'Type the model’s name';
  } catch (message) {
    sayAi(String(message));
  }
}

async function forgetAiKey() {
  const service = aiChosen();
  if (!service) return;
  await tauri.core.invoke('forget_ai_key', { service: service.id }).catch((message) => sayAi(String(message)));
  sayAi('');
  await loadAi();
}

aiService.addEventListener('change', async () => {
  sayAi('');
  await saveAi({ service: aiService.value || null, address: null, model: null });
  showAi();
  listAiModels();
});
aiAddress.addEventListener('change', async () => {
  sayAi('');
  await saveAi({ address: aiAddress.value.trim() || null });
  listAiModels();
});
aiModel.addEventListener('change', () => {
  sayAi('');
  saveAi({ model: aiModel.value.trim() || null });
});
document.getElementById('ai-key-save').addEventListener('click', async () => {
  const service = aiChosen();
  if (!service) return;
  try {
    await tauri.core.invoke('set_ai_key', { service: service.id, key: aiKey.value });
    sayAi('');
    await loadAi();
    // Groq, OpenAI and Gemini can make subtitles with it now
    loadSpeech();
  } catch (message) {
    sayAi(String(message));
  }
});
aiKey.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') document.getElementById('ai-key-save').click();
});
document.getElementById('ai-test').addEventListener('click', async () => {
  if (aiModel.value.trim() !== (ai.settings.model ?? '')) await saveAi({ model: aiModel.value.trim() || null });
  sayAi('Asking…');
  try {
    const seconds = await tauri.core.invoke('test_ai', { settings: ai.settings });
    sayAi(`It answered in ${seconds < 10 ? seconds.toFixed(1) : Math.round(seconds)} s. It’s ready.`);
  } catch (message) {
    sayAi(String(message));
  }
});
loadAi();

// ── Translating, from the player ──
//
// The subtitles shown, translated by the person's AI model (`translate.rs`): into a language picked in the Subtitles
// tab, the whole transcript going with every batch so names and terms come out right. A whole translation is saved
// next to the video ("name.es.srt") and listed with its other subtitles.

const translateJobs = new Map();
const translateTo = document.getElementById('player-translate-to');
const playerTranslating = document.getElementById('player-translating');
/** The person's model as *Translate* names it ("Gemini · gemini-3.5-flash-lite"), or null when not set up. */
let translator = null;

async function loadTranslator() {
  translator = await tauri.core.invoke('translator').catch(() => null);
  showTranslate();
  showHighlights();
}

/** The Subtitles tab's *Translate*: the subtitles shown, into the language picked, with the person's model. */
function showTranslate() {
  if (!playing) return;
  const shown = playing.shown;
  document.getElementById('player-translate-box').hidden = !shown;
  if (!shown) return;
  if (!translateTo.options.length) {
    const named = LANGUAGES.map((code) => [code, languageName(code)]).sort((a, b) => a[1].localeCompare(b[1]));
    const choose = new Option('Choose a language', '');
    choose.disabled = true;
    translateTo.replaceChildren(choose, ...named.map(([code, name]) => new Option(name, code)));
    const own = (navigator.language || 'en').split('-')[0];
    translateTo.value = remembered('chaya.translate.to', LANGUAGES.includes(own) ? own : 'en');
  }
  for (const option of [...translateTo.options].slice(1)) option.disabled = option.value === shown.language;
  // Never into the language the subtitles are already in.
  if (translateTo.value === shown.language) translateTo.value = '';
  const job = translateJobs.get(playing.id);
  const busy = job && ['waiting', 'translating'].includes(job.state);
  document.getElementById('player-translate-row').hidden = !translator;
  document.getElementById('player-translate-setup').hidden = !!translator;
  document.getElementById('player-translate').disabled = busy || !translateTo.value;
  document.getElementById('player-translate-note').textContent = translator
    ? `${languageName(shown.language)} subtitles, with ${translator}. Only their text and the video’s title are sent.`
    : 'Translating uses your own AI model: a service you have a key for, or one on this PC.';
  showTranslating();
}

function translatingText(job) {
  const into = languageName(job.language);
  switch (job.state) {
    case 'waiting':
      return `Waiting to translate into ${into}`;
    case 'translating':
      return `Translating into ${into} · ${job.done} of ${count(job.total, 'line')}`;
    case 'done':
      return `Translated into ${into} with ${job.model}`;
    default:
      return job.message ?? 'The translation couldn’t be finished.';
  }
}

/** How translating the playing video is going, over the tabs. */
function showTranslating() {
  if (!playing) return;
  const job = translateJobs.get(playing.id);
  clearTimeout(showTranslating.timer);
  playerTranslating.hidden = !job;
  if (!job) return;
  document.getElementById('player-translating-text').textContent = translatingText(job);
  const share = job.state === 'done' ? 100 : job.total ? (100 * job.done) / job.total : 0;
  playerTranslating.style.setProperty('--p', String(share));
  const action = document.getElementById('player-translating-action');
  action.hidden = job.state === 'done';
  action.textContent = job.state === 'failed' ? 'Try again' : 'Stop';
  if (job.state === 'done') showTranslating.timer = setTimeout(() => (playerTranslating.hidden = true), 6000);
}

function translate(to = translateTo.value) {
  if (!playing?.shown || !to) return;
  remember('chaya.translate.to', to);
  const from = playing.shown.language ?? null;
  translateJobs.set(playing.id, { id: playing.id, state: 'waiting', done: 0, total: 0, language: to, from });
  showTranslate();
  tauri.core.invoke('translate_video', { id: playing.id, from, to, into: languageName(to) }).catch((message) => {
    translateJobs.set(playing.id, { id: playing.id, state: 'failed', language: to, message: String(message) });
    showTranslate();
  });
}

document.getElementById('player-translate').addEventListener('click', () => translate());
translateTo.addEventListener('change', showTranslate);
document.getElementById('player-translate-setup').addEventListener('click', (e) => {
  e.stopPropagation();
  showSettings(true);
  document.getElementById('settings-ai').scrollIntoView({ block: 'start' });
  const target = focusableIn(document.getElementById('settings-ai'))[0] ?? document.getElementById('settings-close');
  target?.focus();
});
document.getElementById('player-translating-action').addEventListener('click', () => {
  const job = playing && translateJobs.get(playing.id);
  if (!job) return;
  if (job.state === 'failed') translate(job.language);
  else tauri.core.invoke('stop_translation', { id: playing.id });
});

tauri?.event.listen('translate', ({ payload: job }) => {
  const from = translateJobs.get(job.id)?.from;
  if (job.state === 'stopped') translateJobs.delete(job.id);
  else translateJobs.set(job.id, { ...job, from });
  if (tasks.has(job.id)) renderRow(job.id);
  if (playing?.id !== job.id) return;
  showTranslate();
  // Done: listed with the video's other subtitles, and shown.
  if (job.state === 'done') {
    remember('chaya.player.subtitles', job.language);
    reloadSubtitles(job.id, job.language);
  }
});
tauri?.event.listen('pipeline', ({ payload: view }) => {
  pipelineStates.set(view.id, view);
  if (tasks.has(view.id)) renderRow(view.id);
});
tauri?.core
  .invoke('pipeline_status')
  .then((views) => {
    for (const view of views) {
      pipelineStates.set(view.id, view);
      if (tasks.has(view.id)) renderRow(view.id);
    }
  })
  .catch(() => {});
tauri?.core.invoke('translations_status').then((jobs) => jobs.forEach((job) => translateJobs.set(job.id, job))).catch(() => {});
loadTranslator();

// ── Highlights ──
//
// The moments worth watching on their own, found by the person's AI model in the subtitles shown (`highlights.rs`):
// listed in the Highlights tab with their time, title and reason, marked on the seek bar, the one playing marked in
// the list. Clicking one plays it from its start.

const playerHighlights = document.getElementById('player-highlights');
const findCount = document.getElementById('player-find-count');
const findButton = document.getElementById('player-find');
/** The video whose highlights are being found now, if any. */
let findingFor = null;

function showHighlights() {
  if (!playing) return;
  const found = playing.highlights?.items ?? [];
  const head = document.getElementById('player-highlights-head');
  document.getElementById('player-highlights-top').hidden = found.length === 0;
  head.textContent = found.length ? `${count(found.length, 'highlight')} · found by ${playing.highlights.model}` : '';
  playerHighlights.replaceChildren(
    ...found.map((h, i) => {
      const li = document.createElement('li');
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'highlight';
      button.dataset.highlight = String(i);
      button.append(
        span('highlight__time num', `${clock(h.start / 1000)} – ${clock(h.end / 1000)}`),
        span('highlight__title', h.title),
      );
      if (h.reason) button.append(span('highlight__reason', h.reason));
      button.addEventListener('click', () => {
        playing.until = null;
        playerVideo.currentTime = h.start / 1000;
        playerVideo.play().catch(() => {});
      });
      const add = document.createElement('button');
      add.type = 'button';
      add.className = 'card__act';
      add.dataset.add = String(i);
      add.addEventListener('click', () => addClips([{ name: h.title, start: h.start, end: h.end }]));
      // One the person doesn't want is taken out, so Add all to clips makes clips of the rest
      const remove = document.createElement('button');
      remove.type = 'button';
      remove.className = 'icon-btn pressable highlight__remove';
      remove.setAttribute('aria-label', `Remove the highlight “${h.title}”`);
      remove.title = 'Remove this highlight';
      remove.innerHTML = iconMarkup('i-close');
      remove.addEventListener('click', () => removeHighlight(h, i));
      const acts = document.createElement('div');
      acts.className = 'highlight__acts';
      acts.append(add, remove);
      li.append(button, acts);
      return li;
    }),
  );
  markHighlightClips();
  markHighlights();

  // Find: in the subtitles shown, with the person's model; again, in place of those found before.
  const shown = playing.shown;
  findCount.value = remembered('chaya.highlights.count', '5');
  const busy = findingFor === playing.id;
  document.getElementById('player-find-label').textContent = found.length ? 'Find them again' : 'Find highlights';
  document.getElementById('player-find-row').hidden = !translator || !shown;
  document.getElementById('player-find-setup').hidden = !!translator || !shown;
  findButton.textContent = busy ? 'Stop' : 'Find';
  findCount.disabled = busy;
  const note = document.getElementById('player-find-note');
  if (busy) note.textContent = `Finding highlights with ${translator}…`;
  else if (!shown) note.textContent = 'Highlights are found in a video’s subtitles: make or translate them first.';
  else if (!translator) note.textContent = 'Highlights are found by your own AI model: a service you have a key for, or one on this PC.';
  else if (!note.dataset.kept) note.textContent = `In the ${languageName(shown.language)} subtitles, with ${translator}. Only their text and the video’s title are sent.`;
  delete note.dataset.kept;
}

/** Takes highlight `h` (the `i`th) out of the video's, kept so, and moves focus to the one in its place. */
async function removeHighlight(h, i) {
  const id = playing?.id;
  if (id == null) return;
  const left = await tauri.core.invoke('remove_highlight', { id, highlight: h }).catch(() => undefined);
  if (left === undefined || playing?.id !== id) return;
  playing.highlights = left;
  showHighlights();
  const next = playerHighlights.querySelectorAll('.highlight__remove');
  (next[Math.min(i, next.length - 1)] ?? findButton).focus();
}

/** The highlights on the seek bar, each where it is in the video. */
function markHighlights() {
  const marks = document.getElementById('player-marks');
  const duration = playerVideo.duration;
  const found = Number.isFinite(duration) && duration > 0 ? playing?.highlights?.items ?? [] : [];
  marks.replaceChildren(
    ...found.map((h) => {
      const mark = span('controls__mark', '');
      mark.style.left = `${Math.min(100, (h.start / 1000 / duration) * 100)}%`;
      mark.style.width = `${Math.max(0.4, ((h.end - h.start) / 1000 / duration) * 100)}%`;
      return mark;
    }),
  );
}
playerVideo.addEventListener('loadedmetadata', markHighlights);

/** The highlight playing now, marked in the list. */
function followHighlight() {
  const at = playerVideo.currentTime * 1000;
  const index = (playing?.highlights?.items ?? []).findIndex((h) => h.start <= at && at < h.end);
  const current = playerHighlights.querySelector('[aria-current="true"]');
  if (current && current.dataset.highlight === String(index)) return;
  current?.removeAttribute('aria-current');
  if (index >= 0) playerHighlights.querySelector(`[data-highlight="${index}"]`)?.setAttribute('aria-current', 'true');
}
playerVideo.addEventListener('timeupdate', followHighlight);

findCount.addEventListener('change', () => remember('chaya.highlights.count', findCount.value));
findButton.addEventListener('click', async () => {
  if (!playing?.shown) return;
  const id = playing.id;
  if (findingFor === id) {
    tauri.core.invoke('stop_highlights', { id });
    return;
  }
  findingFor = id;
  showHighlights();
  const note = document.getElementById('player-find-note');
  try {
    const found = await tauri.core.invoke('find_highlights', {
      id,
      from: playing.shown.language ?? null,
      language: languageName(playing.shown.language),
      count: Number(findCount.value),
    });
    if (playing?.id === id) playing.highlights = found;
  } catch (message) {
    if (playing?.id === id) {
      note.textContent = String(message);
      note.dataset.kept = 'yes';
    }
  } finally {
    findingFor = null;
    if (playing?.id === id) showHighlights();
  }
});
document.getElementById('player-find-setup').addEventListener('click', (e) => {
  e.stopPropagation();
  showSettings(true);
  document.getElementById('settings-ai').scrollIntoView({ block: 'start' });
  const target = focusableIn(document.getElementById('settings-ai'))[0] ?? document.getElementById('settings-close');
  target?.focus();
});

document.getElementById('player-highlights-all').addEventListener('click', () => {
  const found = playing?.highlights?.items ?? [];
  addClips(found.map((h) => ({ name: h.title, start: h.start, end: h.end })));
});

/** Each highlight's Add to clips, or that it is in them already. */
function markHighlightClips() {
  const found = playing?.highlights?.items ?? [];
  let all = true;
  for (const add of playerHighlights.querySelectorAll('[data-add]')) {
    const h = found[Number(add.dataset.add)];
    const there = h && clipOf(playing.clips, h.start, h.end);
    all &&= !!there;
    add.textContent = there ? 'In clips' : 'Add to clips';
    add.disabled = !!there;
  }
  document.getElementById('player-highlights-all').hidden = all;
}

// ── Clips ───────────────────────────────────────────────────────────────────────────────────
//
// Parts of the video cut out: lines chosen in the transcript (a click, then a Shift-click) made into a clip with
// Ctrl+B, or a highlight added. The Clips tab lists them; the one chosen is trimmed on the timeline under the picture,
// where its edges snap to the lines (`clips.js`). The app keeps them, put right, in the video's file.

const cut = document.getElementById('cut');
const cutName = document.getElementById('cut-name');
const cutStart = document.getElementById('cut-start');
const cutEnd = document.getElementById('cut-end');
const cutPlay = document.getElementById('cut-play');
const playerClips = document.getElementById('player-clips');

/** The video's length in milliseconds, or NaN before it is known. */
const lengthMs = () => (Number.isFinite(playerVideo.duration) ? playerVideo.duration * 1000 : NaN);
/** The lines shown. */
const shownLines = () => playing?.shown?.lines ?? [];
/** What a clip's edges snap to: the lines shown, and the chapters' edges. */
const edges = () => snapEdges(shownLines(), playing?.chapters ?? []);

/** Chooses lines `a` to `b` of those shown for a clip; `a` null chooses none. */
function pickLines(a, b = a) {
  if (!playing) return;
  playing.pick = a === null ? null : selection(shownLines(), a, b);
  showPick();
}

function showPick() {
  const pick = playing?.pick;
  for (const el of playerLines.querySelectorAll('.is-picked')) {
    el.classList.remove('is-picked');
    el.setAttribute('aria-pressed', 'false');
  }
  document.getElementById('player-pick').hidden = !pick;
  if (!pick) return;
  for (let i = pick.first; i <= pick.last; i++) {
    const el = playerLines.querySelector(`[data-line="${i}"]`);
    if (!el) continue;
    el.classList.add('is-picked');
    el.setAttribute('aria-pressed', 'true');
  }
  const length = clock(Math.round((pick.end - pick.start) / 1000));
  document.getElementById('player-pick-text').textContent =
    `${count(pick.count, 'line')} · ${clock(pick.start / 1000)}–${clock(pick.end / 1000)} · ${length}`;
}
document.getElementById('player-pick-make').addEventListener('click', () => makeClip());
document.getElementById('player-pick-clear').addEventListener('click', () => {
  const pickBox = document.getElementById('player-pick');
  if (pickBox.contains(document.activeElement)) {
    const anchor = playing?.anchor;
    const target =
      (anchor !== null && anchor !== undefined ? playerLines.querySelector(`[data-line="${anchor}"]`) : null) ??
      playerLines.querySelector('.player__line') ??
      document.getElementById('player-close');
    target?.focus();
  }
  pickLines(null);
});

/** Ctrl+B: a clip of the lines chosen; with none, of the line on show; in a video without subtitles, ten seconds
 *  from the playhead. It opens on the timeline. */
function makeClip() {
  if (!playing) return;
  const lines = shownLines();
  const at = playerVideo.currentTime * 1000;
  let range = playing.pick;
  if (!range && playing.shown) {
    const line = lineAt(playing.shown.spans, at);
    if (line >= 0) range = selection(lines, line, line);
  }
  const wanted = range
    ? { name: nameFrom(lines[range.first]?.text), start: range.start, end: range.end }
    : { name: '', start: Math.round(at), end: Math.round(at) + 10_000 };
  pickLines(null);
  addClips([wanted], true);
}

/** Adds `wanted` to the video's clips; with `open`, the first opens on the timeline (shown whole there, unless
 *  `reframe` is false and it is in sight already). */
async function addClips(wanted, open = false, reframe = true) {
  if (!playing || wanted.length === 0) return;
  const id = playing.id;
  try {
    const duration = Number.isFinite(playerVideo.duration) ? playerVideo.duration : null;
    const added = await tauri.core.invoke('add_clips', { id, clips: wanted, duration });
    if (playing?.id !== id) return;
    playing.clips = added.clips;
    const first = added.ids.find((clip) => clip !== null);
    if (open && first !== undefined) openCut(first, reframe);
    else showClips();
  } catch (message) {
    if (playing?.id === id) sayClips(String(message));
  }
}

/** Keeps `clip`'s name and times. */
async function saveClip(clip) {
  if (!playing) return;
  const id = playing.id;
  try {
    const clips = await tauri.core.invoke('change_clip', { id, clip });
    if (playing?.id === id) playing.clips = clips;
  } catch (message) {
    if (playing?.id === id) sayClips(String(message));
  }
  if (playing?.id === id) showClips();
}

async function removeClip(clipId) {
  if (!playing) return;
  const id = playing.id;
  try {
    const clips = await tauri.core.invoke('remove_clip', { id, clip: clipId });
    if (playing?.id !== id) return;
    playing.clips = clips;
    if (playing.cut === clipId) playing.cut = null;
  } catch (message) {
    if (playing?.id === id) sayClips(String(message));
  }
  if (playing?.id === id) showClips();
}

function sayClips(text) {
  const head = document.getElementById('player-clips-head');
  head.hidden = false;
  head.textContent = text;
  head.dataset.kept = 'yes';
}

/** The Clips tab's list, each highlight's Add to clips, and the timeline. */
function showClips() {
  if (!playing) return;
  const clips = playing.clips;
  const head = document.getElementById('player-clips-head');
  if (!head.dataset.kept) {
    const total = clips.reduce((sum, c) => sum + (c.end - c.start), 0);
    head.hidden = clips.length === 0;
    head.textContent = `${count(clips.length, 'clip')} · ${clock(Math.round(total / 1000))} in all`;
  }
  delete head.dataset.kept;
  document.getElementById('player-clips-none').hidden = clips.length > 0;
  playerExport.hidden = clips.length === 0;
  document.getElementById('player-export-top').hidden = clips.length === 0;
  if (exporting) {
    if (clips.length) showExport();
    else closeExport();
  }
  const activeClipEl = playerClips.contains(document.activeElement) ? document.activeElement : null;
  const activeClip = activeClipEl
    ? {
        id: activeClipEl.dataset.clip ?? activeClipEl.dataset.clipPlay ?? null,
        isPlay: activeClipEl.dataset.clipPlay !== undefined,
        index: [...playerClips.children].indexOf(activeClipEl.closest('li')),
      }
    : null;
  playerClips.replaceChildren(
    ...clips.map((clip) => {
      const li = document.createElement('li');
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'highlight';
      button.dataset.clip = String(clip.id);
      button.setAttribute('aria-pressed', String(playing.cut === clip.id));
      const length = exact(clip.end - clip.start);
      button.append(
        span('highlight__time num', `${clock(clip.start / 1000)} – ${clock(clip.end / 1000)} · ${length}`),
        span('highlight__title', clip.name),
      );
      button.addEventListener('click', () => openCut(clip.id));
      const play = document.createElement('button');
      play.type = 'button';
      play.className = 'card__act';
      play.dataset.clipPlay = String(clip.id);
      play.textContent = 'Play';
      const clipName = clip.name?.trim();
      play.setAttribute(
        'aria-label',
        clipName ? `Play clip “${clipName}”` : `Play clip ${clock(clip.start / 1000)} to ${clock(clip.end / 1000)}`,
      );
      play.addEventListener('click', () => playClip(clip));
      li.append(button, play);
      return li;
    }),
  );
  if (activeClip) {
    let target = null;
    if (activeClip.id != null) {
      const attr = activeClip.isPlay ? 'data-clip-play' : 'data-clip';
      target = playerClips.querySelector(`[${attr}="${CSS.escape(activeClip.id)}"]`);
    }
    if (!target && clips.length > 0) {
      const clamped = Math.min(Math.max(0, activeClip.index), clips.length - 1);
      const row = playerClips.children[clamped];
      target = row?.querySelector(activeClip.isPlay ? '[data-clip-play]' : '[data-clip]') ?? row?.querySelector('button');
    }
    if (target && target.offsetParent !== null) target.focus();
  }
  markHighlightClips();
  showChapterClips();
  showCut();
}

/** The clip on the timeline, if one is. */
function cutClip() {
  return playing?.clips.find((c) => c.id === playing.cut) ?? null;
}

/** Opens clip `clipId` on the timeline, at its start; shown whole there unless `reframe` is false and it is in sight. */
function openCut(clipId, reframe = true) {
  if (!playing) return;
  playing.cut = clipId;
  playing.until = null;
  const clip = cutClip();
  if (clip) {
    playerVideo.currentTime = clip.start / 1000;
    const inSight = playing.view && clip.start >= playing.view.from && clip.end <= playing.view.to;
    if (reframe || !inSight) playing.view = null;
  }
  showClips();
}

function closeCut() {
  if (!playing) return;
  playing.cut = null;
  playing.until = null;
  showClips();
}

/** Plays `clip` from its start, and stops at its end. */
function playClip(clip) {
  playerVideo.currentTime = clip.start / 1000;
  playerVideo.play().catch(() => {});
  playing.until = clip.end;
  showCutPlaying();
}

function stopAtClipEnd() {
  if (playing?.until != null && playerVideo.currentTime * 1000 >= playing.until) {
    playerVideo.pause();
    playerVideo.currentTime = playing.until / 1000;
    playing.until = null;
  }
}

function showCutPlaying() {
  const on = !!playing && playing.until != null && !playerVideo.paused;
  cutPlay.querySelector('use').setAttribute('href', on ? '#i-pause' : '#i-play');
  cutPlay.lastChild.textContent = on ? 'Pause' : 'Play clip';
  cutPlay.title = on ? 'Pause' : 'Play clip';
  clipPlay.querySelector('use').setAttribute('href', on ? '#i-pause' : '#i-play');
  clipPlay.setAttribute('aria-label', on ? 'Pause' : 'Play clip');
  clipPlay.title = on ? 'Pause' : 'Play clip';
}

// ── The timeline ──
//
// Under the picture, as an editor has it: a ruler, the picture (frames taken from the video), the lines of the
// subtitles shown, the sound, and the clips. It shows while the Clips tab is open or a clip is chosen. The wheel moves
// along it and Ctrl+wheel (or − and +) zooms; it follows the playhead while the video plays. A clip chosen is lit
// across every track between two handles; dragging across the timeline makes a new one.

const cutEditor = document.getElementById('cut-editor');
const cutRuler = document.getElementById('cut-ruler');
const cutPictures = document.getElementById('cut-pictures');
const cutSound = document.getElementById('cut-sound');
const cutSweep = document.getElementById('cut-sweep');
const cutHover = document.getElementById('cut-hover');
const cutNote = document.getElementById('cut-sound-note');

/** The shortest and longest parts of the video the timeline shows, in milliseconds. */
const NARROWEST_VIEW = 2_000;
/** An edge being dragged (which, and the clip as it is), or a sweep across the timeline (where it began). */
let dragging = null;
let sweeping = null;
/** When the person last moved along the timeline themselves: it doesn't follow the playhead for a while after. */
let viewMoved = 0;

/** Whether the timeline shows: the Clips tab open, or a clip chosen. */
function cutWanted() {
  if (!playing) return false;
  const clipsTab = document.getElementById('tab-clips').getAttribute('aria-selected') === 'true';
  return clipsTab || cutClip() !== null;
}

/** The part of the video shown: kept in `playing.view`, inside the video. */
function setView(from, to) {
  const length = lengthMs();
  const longest = Number.isFinite(length) ? Math.max(NARROWEST_VIEW, length) : Math.max(to, NARROWEST_VIEW);
  let span = Math.min(longest, Math.max(NARROWEST_VIEW, to - from));
  from = Math.max(0, Math.min(from, longest - span));
  playing.view = { from, to: from + span };
  drawView();
}

/** The part shown when there is none yet: around the clip chosen, or half a minute around the playhead. */
function viewFor(clip) {
  if (clip) return clipView(clip, lengthMs());
  const at = playerVideo.currentTime * 1000;
  return { from: at - 10_000, to: at + 20_000 };
}

// ── Editing a clip (Stage) ──
//
// While a clip is chosen the player is its editor: the bar names the clip and goes back to the video, the clip's own
// controls take the player's place under the picture, the timeline runs the window's width, and beside the picture
// its name and what is said in it take the tabs' place. It is still the player: Esc, or back, leaves the clip.

const cutBar = document.querySelector('.cut__bar');
const cutClipEl = document.getElementById('cut-clip');
const clipCardName = document.getElementById('clip-card-name');
const clipPlay = document.getElementById('clip-play');

/** Lends mute, speed and CC to `#clip-transport` while editing outside full window, and returns them otherwise. */
function syncClipControls(clip = playing ? dragging?.clip ?? cutClip() : null) {
  const lend = Boolean(clip) && !player.classList.contains('player--full');
  const isLent = playerSpeedBox.parentElement === clipTransportExtras;
  if (lend === isLent) return;
  openSpeeds(false);
  if (lend) {
    clipTransportExtras.append(playerMute, playerSpeedBox, playerCc);
  } else {
    playerControlsRow.insertBefore(playerMute, playerTime);
    playerControlsRow.insertBefore(playerSpeedBox, playerClipButton);
    playerControlsRow.insertBefore(playerCc, playerClipButton);
  }
}

function showEditing() {
  const clip = playing ? dragging?.clip ?? cutClip() : null;
  player.classList.toggle('player--editing', !!clip);
  for (const id of ['clip-transport', 'clip-card', 'player-clip-title']) document.getElementById(id).hidden = !clip;
  document.getElementById('player-export-top').textContent = clip ? 'Export clip' : 'Export';
  showBack();
  syncClipControls(clip);
  // The name field is the timeline's own, lent to the card while a clip is edited
  if (!clip) {
    if (cutClipEl.parentElement !== cutBar) cutBar.prepend(cutClipEl);
    return;
  }
  if (cutClipEl.parentElement !== clipCardName) clipCardName.append(cutClipEl);
  const task = tasks.get(playing.id);
  document.getElementById('player-clip-name').textContent = clip.name;
  document.getElementById('player-clip-from').textContent = ` · from ${task?.title || task?.fileName || 'this video'}`;
  const span = clipSpan(clip);
  const length = span.slice(0, span.indexOf(' '));
  document.getElementById('clip-length').textContent = length;
  document.getElementById('clip-where').textContent = span.slice(length.length);
  const said = linesIn(playing.shown?.lines, clip);
  const list = document.getElementById('clip-card-lines');
  const key = said.map((l) => `${l.start}`).join(',') + (playing.shown?.language ?? '');
  if (list.dataset.key !== key) {
    list.dataset.key = key;
    list.replaceChildren(...said.map((l) => Object.assign(document.createElement('li'), { textContent: l.text })));
  }
  document.getElementById('clip-card-said').hidden = said.length === 0;
}

document.getElementById('clip-start').addEventListener('click', () => {
  const clip = cutClip();
  if (clip) playerVideo.currentTime = clip.start / 1000;
});
clipPlay.addEventListener('click', () => cutPlay.click());

function showCut() {
  showEditing();
  const shown = cutWanted();
  cut.hidden = !shown;
  if (!shown) return;
  const clip = dragging?.clip ?? cutClip();
  document.getElementById('cut-clip').hidden = !clip;
  document.getElementById('cut-title').hidden = !!clip;
  for (const id of ['cut-play', 'cut-remove', 'cut-close']) document.getElementById(id).hidden = !clip;
  if (clip && document.activeElement !== cutName) cutName.value = clip.name;
  const audioOnly = tasks.get(playing.id)?.kind === 'audio';
  for (const el of cut.querySelectorAll('[data-lane="picture"]')) el.hidden = audioOnly;
  document.getElementById('cut-label-lines').textContent = playing.shown ? languageName(playing.shown.language) : 'Lines';
  if (!playing.view) {
    const { from, to } = viewFor(clip);
    setView(from, to);
  } else {
    drawView();
  }
  loadPeaks();
  showCutPlaying();
}

/** Milliseconds a CSS pixel, and where on the timeline a time is (0 to 1). */
function scale() {
  const { from, to } = playing.view;
  const width = Math.max(1, cutRuler.clientWidth);
  return { from, to, width, perPx: (to - from) / width, at: (ms) => (ms - from) / (to - from) };
}

/** The time at the pointer's place on the timeline. */
function timeAt(e) {
  const r = cutRuler.getBoundingClientRect();
  const { from, to } = playing.view;
  return from + Math.min(1, Math.max(0, (e.clientX - r.left) / Math.max(1, r.width))) * (to - from);
}

/** Every track for the part shown, then the clip and the playhead over them. */
function drawView() {
  if (!playing?.view || cut.hidden) return;
  drawRuler();
  drawChapters();
  drawLines();
  drawClipsLane();
  drawPictures();
  drawRegion();
}

/** The ruler: a time every so often, at least 80 pixels apart, with small ticks between. */
function drawRuler() {
  const { from, to, perPx, at } = scale();
  const steps = [100, 200, 500, 1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000];
  const step = steps.find((s) => s / perPx >= 80) ?? steps[steps.length - 1];
  const marks = [];
  for (let t = Math.ceil(from / step) * step; t <= to; t += step) {
    const mark = span('cut__tick num', step < 1_000 ? exact(t) : clock(t / 1000));
    mark.style.left = `${at(t) * 100}%`;
    marks.push(mark);
  }
  cutRuler.replaceChildren(...marks);
  // Five small ticks to a step, drawn as a pattern lined up with the times.
  const px = step / perPx / 5;
  cutRuler.style.setProperty('--minor', `${px}px`);
  cutRuler.style.setProperty('--minor-at', `${(-(from % (step / 5)) / perPx).toFixed(2)}px`);
}

/** The subtitles' lines, each a block with its text. */
function drawLines() {
  const { from, to, at } = scale();
  const place = (el, start, end) => {
    el.style.left = `${at(Math.max(start, from)) * 100}%`;
    el.style.width = `${(at(Math.min(end, to)) - at(Math.max(start, from))) * 100}%`;
  };
  const lines = shownLines().filter((l) => l.end > from && l.start < to);
  document.getElementById('cut-lines').replaceChildren(
    ...lines.map((line) => {
      const el = span('cut__line', line.text.replace(/\n/g, ' '));
      el.title = line.text;
      place(el, line.start, line.end);
      return el;
    }),
  );
}

/** Every clip, on rows of their own where they overlap; the one chosen lit. Clicking one chooses it. */
function drawClipsLane() {
  const { from, to, at } = scale();
  const chosen = playing.cut;
  const placed = rows(playing.clips);
  const shown = playing.clips.filter((c) => c.end > from && c.start < to);
  const lane = document.getElementById('cut-clips');
  const focusedClip = lane.contains(document.activeElement) ? document.activeElement.dataset.clip : null;
  lane.style.setProperty('--rows', String(Math.max(1, ...[...placed.values()].map((r) => r + 1))));
  const buttons = shown.map((c) => {
    const el = document.createElement('button');
    el.type = 'button';
    el.className = 'cut__other';
    el.dataset.clip = String(c.id);
    el.title = `${c.name} · ${exact(c.start)} – ${exact(c.end)}`;
    el.textContent = c.name;
    el.setAttribute('aria-pressed', String(c.id === chosen));
    el.style.setProperty('--row', String(placed.get(c.id)));
    el.style.left = `${at(Math.max(c.start, from)) * 100}%`;
    el.style.width = `${(at(Math.min(c.end, to)) - at(Math.max(c.start, from))) * 100}%`;
    el.addEventListener('pointerdown', (e) => e.stopPropagation());
    el.addEventListener('click', () => openCut(c.id, false));
    return el;
  });
  const focusedIdx = focusedClip != null ? buttons.findIndex((el) => el.dataset.clip === focusedClip) : -1;
  const chosenIdx = chosen != null ? buttons.findIndex((el) => el.dataset.clip === String(chosen)) : -1;
  const activeIdx = applyRovingTabIndex(buttons, focusedIdx !== -1 ? focusedIdx : chosenIdx);
  lane.replaceChildren(...buttons);
  if (focusedIdx !== -1 && activeIdx !== -1) buttons[activeIdx]?.focus();
}

/** The clip chosen, or the one being swept, between its handles; its times; and the sound, lit inside it. */
function drawRegion() {
  const clip = dragging?.clip ?? cutClip();
  const { from, to, at } = scale();
  const region = document.getElementById('cut-region');
  region.hidden = !clip || clip.end <= from || clip.start >= to;
  if (clip) {
    region.style.left = `${at(clip.start) * 100}%`;
    region.style.width = `${(at(clip.end) - at(clip.start)) * 100}%`;
    document.getElementById('cut-times').textContent =
      `${exact(clip.start)} – ${exact(clip.end)} · ${exact(clip.end - clip.start)}`;
    showEditing();
    for (const [el, ms] of [[cutStart, clip.start], [cutEnd, clip.end]]) {
      el.setAttribute('aria-valuemin', '0');
      el.setAttribute('aria-valuemax', String(Math.round(lengthMs() || clip.end)));
      el.setAttribute('aria-valuenow', String(Math.round(ms)));
      el.setAttribute('aria-valuetext', exact(ms));
    }
  }
  drawSound();
  followCut();
}

/** A canvas drawn sharp at the screen's pixel density; its 2D context in CSS pixels, and its size. */
function sharp(canvas) {
  const ratio = window.devicePixelRatio || 1;
  const width = canvas.clientWidth;
  const height = canvas.clientHeight;
  if (canvas.width !== Math.round(width * ratio) || canvas.height !== Math.round(height * ratio)) {
    canvas.width = Math.round(width * ratio);
    canvas.height = Math.round(height * ratio);
  }
  const g = canvas.getContext('2d');
  g.setTransform(ratio, 0, 0, ratio, 0, 0);
  g.clearRect(0, 0, width, height);
  return { g, width, height, ratio };
}

const cssColor = (name) => getComputedStyle(cut).getPropertyValue(name).trim();

// ── The sound, as bars ──

/** Reads the video's sound once (`sound_peaks`), and draws it. */
async function loadPeaks() {
  if (!playing || playing.peaks) return;
  const id = playing.id;
  playing.peaks = { loading: true };
  cutNote.textContent = 'Reading the sound…';
  cutNote.hidden = false;
  try {
    const { perSecond, peaks } = await tauri.core.invoke('sound_peaks', { id });
    if (playing?.id !== id) return;
    const bytes = Uint8Array.from(atob(peaks), (c) => c.charCodeAt(0));
    let loudest = 1;
    for (const b of bytes) loudest = Math.max(loudest, b);
    playing.peaks = { perSecond, bytes, loudest };
    cutNote.hidden = true;
  } catch (message) {
    if (playing?.id !== id) return;
    playing.peaks = { failed: true };
    cutNote.textContent = String(message);
  }
  drawSound();
}

function drawSound() {
  if (!playing?.view || cut.hidden) return;
  const { g, width, height } = sharp(cutSound);
  const peaks = playing.peaks;
  const middle = height / 2;
  if (!peaks?.bytes) {
    // Before it is read: a dashed line where it will be.
    g.strokeStyle = cssColor('--editor-rule');
    g.setLineDash([3, 3]);
    g.beginPath();
    g.moveTo(0, middle);
    g.lineTo(width, middle);
    g.stroke();
    return;
  }
  const { from, perPx } = scale();
  const clip = dragging?.clip ?? cutClip();
  const wave = cssColor('--editor-wave');
  const lit = cssColor('--accent');
  const BAR = 3;
  const perPeak = 1000 / peaks.perSecond;
  for (let x = 0; x < width; x += BAR) {
    const start = from + x * perPx;
    const end = start + BAR * perPx;
    let loudest = 0;
    const last = Math.min(peaks.bytes.length, Math.ceil(end / perPeak));
    for (let i = Math.max(0, Math.floor(start / perPeak)); i < last; i++) loudest = Math.max(loudest, peaks.bytes[i]);
    // Quiet sound still shows: the square root of how loud, against the loudest in the video.
    const size = Math.max(1, Math.sqrt(loudest / peaks.loudest) * (middle - 1));
    g.fillStyle = clip && start >= clip.start && start < clip.end ? lit : wave;
    g.fillRect(x, middle - size, BAR - 1, size * 2);
  }
}

// ── The picture, as frames ──
//
// Frames are taken by a second, silent copy of the video that seeks to each in turn, drawn small and kept for the
// video (the newest 300). Each frame stands for its own stretch of time, lined up so that moving along reuses them.

const frames = { id: null, video: null, ready: false, aspect: 16 / 9, kept: new Map(), wanted: [], busy: false };

/** Lets go of the frames' video, and the frames: the player is closed. */
function dropFrames() {
  if (frames.video) {
    frames.video.removeAttribute('src');
    frames.video.load();
  }
  Object.assign(frames, { id: null, video: null, ready: false, kept: new Map(), wanted: [], busy: false });
}

function framesFor(id) {
  if (frames.id === id) return;
  dropFrames();
  const video = document.createElement('video');
  video.muted = true;
  video.preload = 'auto';
  video.crossOrigin = 'anonymous';
  Object.assign(frames, { id, video, ready: false, kept: new Map(), wanted: [], busy: false });
  video.addEventListener('loadedmetadata', () => {
    if (frames.video !== video) return;
    frames.ready = video.videoWidth > 0;
    if (frames.ready) frames.aspect = video.videoWidth / video.videoHeight;
    drawPictures();
  });
  video.src = tauri.core.convertFileSrc(String(id), 'chaya-file');
}

/** The frame kept nearest `ms`, within `within` milliseconds. */
function frameNear(ms, within) {
  let best = null;
  let gap = within;
  for (const [t, canvas] of frames.kept) {
    if (Math.abs(t - ms) <= gap) {
      gap = Math.abs(t - ms);
      best = canvas;
    }
  }
  return best;
}

function drawPictures() {
  if (!playing?.view || cut.hidden || tasks.get(playing.id)?.kind === 'audio') return;
  framesFor(playing.id);
  const { g, width, height } = sharp(cutPictures);
  if (!frames.ready) return;
  const { from, to, perPx } = scale();
  const slotPx = Math.max(24, Math.round(height * frames.aspect));
  const slotMs = slotPx * perPx;
  const wanted = [];
  g.fillStyle = cssColor('--editor-lane');
  for (let k = Math.floor(from / slotMs); k * slotMs < to; k++) {
    const t = Math.round((k + 0.5) * slotMs);
    const x = (k * slotMs - from) / perPx;
    const frame = frameNear(t, slotMs / 2);
    if (frame) g.drawImage(frame, x, 0, slotPx, height);
    else {
      g.fillRect(x, 0, slotPx - 1, height);
      wanted.push(Math.min(t, (lengthMs() || t) - 50));
    }
  }
  // Those nearest the playhead first.
  const now = playerVideo.currentTime * 1000;
  frames.wanted = wanted.sort((a, b) => Math.abs(a - now) - Math.abs(b - now));
  takeFrames();
}

async function takeFrames() {
  if (frames.busy) return;
  frames.busy = true;
  const { video } = frames;
  try {
    while (frames.video === video && frames.ready && frames.wanted.length) {
      const t = frames.wanted.shift();
      video.currentTime = t / 1000;
      const seeked = await new Promise((resolve) => {
        const done = (ok) => {
          clearTimeout(timer);
          video.removeEventListener('seeked', onSeeked);
          resolve(ok);
        };
        const onSeeked = () => done(true);
        const timer = setTimeout(() => done(false), 4000);
        video.addEventListener('seeked', onSeeked);
      });
      if (!seeked || frames.video !== video) continue;
      const height = Math.max(1, Math.round(cutPictures.clientHeight * (window.devicePixelRatio || 1)));
      const canvas = document.createElement('canvas');
      canvas.height = height;
      canvas.width = Math.round(height * frames.aspect);
      try {
        canvas.getContext('2d').drawImage(video, 0, 0, canvas.width, canvas.height);
      } catch {
        continue;
      }
      frames.kept.set(t, canvas);
      if (frames.kept.size > 300) frames.kept.delete(frames.kept.keys().next().value);
      drawPicturesSoon();
    }
  } finally {
    if (frames.video === video) frames.busy = false;
  }
}

/** Draws the picture track at the next frame, once however many arrive before it. */
function drawPicturesSoon() {
  if (drawPicturesSoon.asked) return;
  drawPicturesSoon.asked = true;
  requestAnimationFrame(() => {
    drawPicturesSoon.asked = false;
    drawPictures();
  });
}

/** The playhead across the tracks, and the timeline following it while the video plays. */
function followCut() {
  if (!playing?.view || cut.hidden) return;
  const at = playerVideo.currentTime * 1000;
  const { from, to } = playing.view;
  const span = to - from;
  const free = !dragging && !sweeping && performance.now() - viewMoved > 3000;
  if (free && !playerVideo.paused && (at > to || at < from)) {
    // A page on, as an editor turns the page, with a little of the last one kept.
    setView(at - span * 0.1, at + span * 0.9);
    return;
  }
  const head = document.getElementById('cut-head');
  head.hidden = at < from || at > to;
  head.style.left = `${((at - from) / span) * 100}%`;
}

// Handles: dragged, they snap to the lines (Alt: anywhere) and show the frame there.
for (const [el, kind] of [[cutStart, 'start'], [cutEnd, 'end']]) {
  el.addEventListener('pointerdown', (e) => {
    const clip = cutClip();
    if (!clip) return;
    e.preventDefault();
    e.stopPropagation();
    try {
      el.setPointerCapture(e.pointerId);
    } catch {}
    playerVideo.pause();
    dragging = { kind, el, clip };
    el.focus();
  });
  el.addEventListener('pointermove', (e) => {
    if (dragging?.el !== el) return;
    dragging.clip = moveEdge(dragging.clip, kind, timeAt(e), edges(), lengthMs(), e.altKey);
    playerVideo.currentTime = dragging.clip[kind] / 1000;
    drawRegion();
  });
  for (const end of ['pointerup', 'pointercancel']) {
    el.addEventListener(end, () => {
      if (dragging?.el !== el) return;
      const { clip } = dragging;
      dragging = null;
      saveClip(clip);
    });
  }
}

// Across the tracks: a click plays from there; a drag sweeps out a new clip, its edges snapped to the lines.
cutEditor.addEventListener('pointerdown', (e) => {
  if (!playing?.view || e.button !== 0 || e.target.closest('.cut__edge, .cut__other')) return;
  try {
    cutEditor.setPointerCapture(e.pointerId);
  } catch {}
  sweeping = { x: e.clientX, at: timeAt(e), moved: false };
});
cutEditor.addEventListener('pointermove', (e) => {
  if (!playing?.view) return;
  const at = timeAt(e);
  const r = cutRuler.getBoundingClientRect();
  cutHover.hidden = e.clientX < r.left || e.clientX > r.right;
  cutHover.style.left = `${((at - playing.view.from) / (playing.view.to - playing.view.from)) * 100}%`;
  cutHover.dataset.time = exact(at);
  if (!sweeping) return;
  if (Math.abs(e.clientX - sweeping.x) > 4) sweeping.moved = true;
  if (!sweeping.moved) return;
  const [a, b] = [Math.min(sweeping.at, at), Math.max(sweeping.at, at)];
  const lines = edges();
  sweeping.range = { start: snap(lines, a, 'start', e.altKey), end: snap(lines, b, 'end', e.altKey) };
  const { from, to } = playing.view;
  cutSweep.hidden = false;
  cutSweep.style.left = `${((sweeping.range.start - from) / (to - from)) * 100}%`;
  cutSweep.style.width = `${(Math.max(0, sweeping.range.end - sweeping.range.start) / (to - from)) * 100}%`;
});
cutEditor.addEventListener('pointerleave', () => (cutHover.hidden = true));
for (const end of ['pointerup', 'pointercancel']) {
  cutEditor.addEventListener(end, (e) => {
    if (!sweeping) return;
    const done = sweeping;
    sweeping = null;
    cutSweep.hidden = true;
    if (end === 'pointercancel') return;
    if (!done.moved) {
      playing.until = null;
      playerVideo.currentTime = timeAt(e) / 1000;
      return;
    }
    const range = done.range;
    if (!range || range.end - range.start < 500) return;
    const first = shownLines().find((l) => l.end > range.start);
    addClips([{ name: first && first.start < range.end ? nameFrom(first.text) : '', ...range }], true, false);
  });
}

// The wheel moves along the timeline; Ctrl+wheel zooms around the pointer.
cutEditor.addEventListener(
  'wheel',
  (e) => {
    if (!playing?.view) return;
    e.preventDefault();
    viewMoved = performance.now();
    const { from, to, perPx } = scale();
    if (e.ctrlKey) {
      const anchor = timeAt(e);
      const factor = Math.exp(e.deltaY * 0.002);
      setView(anchor - (anchor - from) * factor, anchor + (to - anchor) * factor);
    } else {
      const by = (Math.abs(e.deltaX) > Math.abs(e.deltaY) ? e.deltaX : e.deltaY) * perPx;
      setView(from + by, to + by);
    }
  },
  { passive: false },
);

/** − and +: zooms out or in around the playhead, or the middle when it is out of sight. */
function zoom(factor) {
  if (!playing?.view) return;
  viewMoved = performance.now();
  const { from, to } = playing.view;
  const at = playerVideo.currentTime * 1000;
  const anchor = at >= from && at <= to ? at : (from + to) / 2;
  setView(anchor - (anchor - from) * factor, anchor + (to - anchor) * factor);
}
document.getElementById('cut-zoom-out').addEventListener('click', () => zoom(2));
document.getElementById('cut-zoom-in').addEventListener('click', () => zoom(0.5));

/** Slider keys on a handle: arrow keys step a line at a time (or 0.1 s with Alt), PageUp/PageDown step 5 s (1 s with Alt), Home/End jump to bounds. */
function nudgeEdge(kind, key, free) {
  const clip = cutClip();
  if (!clip) return false;
  const moved = edgeKey(clip, kind, key, edges(), lengthMs(), free);
  if (!moved) return false;
  playerVideo.currentTime = moved[kind] / 1000;
  playing.clips = playing.clips.map((c) => (c.id === moved.id ? moved : c));
  showCut();
  saveClip(moved);
  return true;
}

/** I and O: the clip's start or end at the playhead, snapped to a line unless Shift is held. */
function edgeAtPlayhead(kind, free) {
  const clip = cutClip();
  if (!clip) return;
  const at = playerVideo.currentTime * 1000;
  const length = clip.end - clip.start;
  // An edge put past the other takes the clip with it, as long as it was, so I and O work in either order.
  let from = clip;
  if (kind === 'start' && at >= clip.end) from = { ...clip, end: at + length };
  if (kind === 'end' && at <= clip.start) from = { ...clip, start: Math.max(0, at - length) };
  saveClip(moveEdge(from, kind, at, edges(), lengthMs(), free));
}

cutName.addEventListener('change', () => {
  const clip = cutClip();
  if (clip && cutName.value.trim() && cutName.value.trim() !== clip.name) saveClip({ ...clip, name: cutName.value });
  else if (clip) cutName.value = clip.name;
});
cutPlay.addEventListener('click', () => {
  const clip = cutClip();
  if (!clip) return;
  if (playing.until != null && !playerVideo.paused) playerVideo.pause();
  else playClip(clip);
});
document.getElementById('cut-remove').addEventListener('click', () => {
  if (playing?.cut != null) removeClip(playing.cut);
});
document.getElementById('cut-close').addEventListener('click', closeCut);
new ResizeObserver(() => drawView()).observe(cutEditor);
// The timeline may show before the video's length is known: once it is, it frames the video again (a clip chosen
// keeps its own framing).
playerVideo.addEventListener('loadedmetadata', () => {
  if (!playing || cut.hidden || cutClip()) return;
  playing.view = null;
  showCut();
});

// ── Export ──────────────────────────────────────────────────────────────────────────────────
//
// The Clips tab's Export (Ctrl+E): the clip chosen, or all of them, saved next to the video as videos with their
// subtitles burned in (one language or two, in the look chosen, at the quality chosen), as SRT files timed from
// 0:00 for each clip, or as one editor project for Final Cut Pro or DaVinci Resolve with the subtitles as titles. The app does the work, a job at a time (`export_clips`), and tells of each change with an
// `export` event. The jobs still going are listed under the clips; when one ends, a notice says so, whatever is shown.
// The rules are in `export.js`.

const exportBox = document.getElementById('export');
const exportSheet = exportBox.querySelector('.export__sheet');
const exportGo = document.getElementById('export-go');
const exportError = document.getElementById('export-error');
const playerExport = document.getElementById('player-export');
const playerExports = document.getElementById('player-exports');
/** Every export this run, by job number, as the app last told of it. */
const exportJobs = new Map();
/** While the dialog is open: what is chosen in it, and what had the focus before it opened. */
let exporting = null;

/** The playing video's subtitles, by key (export.js). */
const exportTracks = () => playing.tracks.map(keyOf);
/** A key's track, its player style, and its name. */
const trackOf = (key) => playing.tracks.find((t) => keyOf(t) === key) ?? null;
const keyStyle = (key) => styleOf(key === '' ? null : key);
const keyName = (key) => languageName(key === '' ? null : key);

function openExport() {
  if (!playing || !exportBox.hidden) return;
  if (playing.clips.length === 0) {
    showTab('clips');
    sayClips('Make a clip first, then export it.');
    return;
  }
  let kept = {};
  try {
    kept = JSON.parse(remembered('chaya.export', '{}')) ?? {};
  } catch {
    kept = {};
  }
  const opener = document.activeElement;
  exporting = {
    choice: firstChoice({
      clips: playing.clips,
      cut: playing.cut,
      tracks: exportTracks(),
      shown: playing.shown ? keyOf(playing.shown) : null,
      second: playing.second ? keyOf(playing.second) : null,
      top: remembered('chaya.player.top', 'second'),
      captions: captionsOn,
      // The subtitles Chaya made, whose words it has with their times, for the looks that follow them.
      words: playing.made?.language ?? null,
      kept,
    }),
  };
  openSpeeds(false);
  fullWindow(false);
  exportError.hidden = true;
  exportGo.disabled = false;
  exportBox.hidden = false;
  showExport();
  modals.push({
    id: 'export',
    root: exportBox,
    container: exportSheet,
    initialFocus: () => exportGo,
    opener,
  });
}

function closeExport({ restore = true } = {}) {
  if (exportBox.hidden) return;
  exportBox.hidden = true;
  exporting = null;
  modals.pop('export', { restore });
}

/** Makes a change to what is chosen, and shows it. */
function chooseExport(change) {
  if (!exporting) return;
  exporting.choice = changed(exporting.choice, change, exportTracks());
  showExport();
}

/** A group of buttons, one pressed: `options` are [value, words]; `pick` is called with the value clicked. */
function exportSeg(group, labelledBy, options, current, pick) {
  const seg = document.createElement('div');
  seg.className = 'seg seg--wrap';
  seg.setAttribute('role', 'group');
  seg.setAttribute('aria-labelledby', labelledBy);
  seg.append(...options.map(([value, words]) => exportButton(group, value, words, value === current, () => pick(value))));
  return seg;
}

/** One of the dialog's buttons, named `group:value` so the focus finds it again once the dialog is drawn anew. */
function exportButton(group, value, words, pressed, onClick) {
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = words;
  button.dataset.pick = `${group}:${value}`;
  button.setAttribute('aria-pressed', String(pressed));
  button.addEventListener('click', onClick);
  return button;
}

/** Shows or hides one of the dialog's rows: its label and what it holds. */
function exportRow(id, on) {
  document.getElementById(id).hidden = !on;
  document.getElementById(`${id}-label`).hidden = !on;
}

/** Draws the dialog for what is chosen. */
function showExport() {
  if (!exporting || !playing) return;
  const focused = exportSheet.contains(document.activeElement) ? document.activeElement.dataset.pick : undefined;
  const { choice } = exporting;
  const tracks = exportTracks();
  const ids = clipIds(choice, playing.clips, playing.cut);
  const chosen = cutClip();
  const video = choice.saveAs === 'video';
  // A GIF has a picture, and so subtitles drawn on it and a look, but no sound, size or quality to choose. An editor
  // project has the subtitles as titles, which are the editor's own to style, so no look either.
  const picture = choice.saveAs !== 'srt';
  const project = isProject(choice);
  const length = (list) => clock(Math.round(list.reduce((sum, c) => sum + (c.end - c.start), 0) / 1000));

  // Clips: the one chosen on the timeline, or all of them.
  const clipsBox = document.getElementById('export-clips');
  const all = `All ${playing.clips.length} clips`;
  if (chosen && playing.clips.length > 1) {
    const seg = exportSeg('clips', 'export-clips-label', [['chosen', `“${chosen.name}”`], ['all', all]], choice.which, (which) =>
      chooseExport({ which }),
    );
    clipsBox.replaceChildren(seg, span('export__meta num', length(playing.clips.filter((c) => ids.includes(c.id)))));
  } else {
    const only = playing.clips.length === 1 ? `“${playing.clips[0].name}”` : all;
    clipsBox.replaceChildren(span('export__value', only), span('export__meta num', length(playing.clips)));
  }

  // Save as: a video, or subtitle files, which need subtitles.
  for (const button of document.querySelectorAll('#export-as [data-save-as]')) {
    // Editor project stands for both editors' files.
    const pressed = button.dataset.saveAs === choice.saveAs || (button.dataset.saveAs === 'fcpxml' && project);
    button.setAttribute('aria-pressed', String(pressed));
    const offered = button.dataset.saveAs !== 'srt' || tracks.length > 0;
    button.disabled = !offered;
    button.title = offered ? '' : 'This video has no subtitles yet';
  }

  // A video's subtitles: none, one language or two; which, and which goes on top.
  const subtitlesBox = document.getElementById('export-subtitles');
  if (tracks.length === 0) {
    subtitlesBox.replaceChildren(span('export__value muted', 'None: this video has no subtitles yet'));
  } else {
    const options = [
      ['none', 'None'],
      ['one', tracks.length === 1 ? keyName(tracks[0]) : 'One language'],
      ...(tracks.length > 1 ? [['two', 'Two languages']] : []),
    ];
    subtitlesBox.replaceChildren(
      exportSeg('subtitles', 'export-subtitles-label', options, choice.subtitles, (subtitles) => chooseExport({ subtitles })),
    );
  }
  const burned = picture && choice.subtitles !== 'none';
  exportRow('export-subtitles', picture);
  exportRow('export-first', burned && tracks.length > 1);
  exportRow('export-second', picture && choice.subtitles === 'two' && tracks.length > 2);
  exportRow('export-top', picture && choice.subtitles === 'two');
  exportRow('export-look', burned && !project);
  document.getElementById('export-subtitles-label').textContent = !project
    ? 'Subtitles'
    : choice.saveAs === 'xmeml'
      ? 'Subtitles as captions'
      : 'Subtitles as titles';
  exportRow('export-editor', project);
  for (const button of document.querySelectorAll('#export-editor [data-editor]')) {
    button.setAttribute('aria-pressed', String(button.dataset.editor === choice.saveAs));
  }
  exportRow('export-quality', video);
  exportRow('export-fit', video);
  exportRow('export-sound', video);
  exportRow('export-srt', choice.saveAs === 'srt' && tracks.length > 1);
  exportRow('export-together', choice.saveAs === 'srt' && choice.srt.length === 2);
  for (const button of document.querySelectorAll('#export-fit [data-fit]')) {
    button.setAttribute('aria-pressed', String(button.dataset.fit === String(choice.fit ?? '')));
  }
  for (const button of document.querySelectorAll('#export-sound [data-even]')) {
    button.setAttribute('aria-pressed', String((button.dataset.even === 'yes') === choice.even));
  }
  for (const button of document.querySelectorAll('#export-together [data-together]')) {
    button.setAttribute('aria-pressed', String((button.dataset.together === 'yes') === choice.together));
  }
  document.getElementById('export-first-label').textContent = choice.subtitles === 'two' ? 'Main language' : 'Language';
  refill(
    document.getElementById('export-first'),
    tracks.map((key) => exportButton('first', key, keyName(key), key === choice.first, () => chooseExport({ first: key }))),
  );
  refill(
    document.getElementById('export-second'),
    tracks
      .filter((key) => key !== choice.first)
      .map((key) => exportButton('second', key, keyName(key), key === choice.second, () => chooseExport({ second: key }))),
  );
  refill(
    document.getElementById('export-top'),
    choice.second === null
      ? []
      : [
          exportButton('top', 'first', keyName(choice.first), !choice.secondOnTop, () => chooseExport({ secondOnTop: false })),
          exportButton('top', 'second', keyName(choice.second), choice.secondOnTop, () => chooseExport({ secondOnTop: true })),
        ],
  );
  const lookNote = wordLooksNote(choice);
  document
    .getElementById('export-look')
    .replaceChildren(
      ...looksFor(choice).map((look) => lookTile(look, choice)),
      ...(lookNote ? [span('export__meta looks__note', lookNote)] : []),
    );
  for (const button of document.querySelectorAll('#export-quality [data-quality]')) {
    button.setAttribute('aria-pressed', String(button.dataset.quality === choice.quality));
  }

  // Subtitle files: one for each language turned on.
  refill(
    document.getElementById('export-srt'),
    tracks.map((key) =>
      exportButton('srt', key, keyName(key), choice.srt.includes(key), () => {
        exporting.choice = toggledSrt(exporting.choice, key, exportTracks());
        showExport();
      }),
    ),
  );

  const task = tasks.get(playing.id);
  const title = task?.title || (task?.fileName ?? '').replace(/\.[^.]+$/, '');
  const first = playing.clips.find((c) => c.id === ids[0]);
  document.getElementById('export-where').textContent = whereNote(choice, title, first?.name ?? '', ids.length);
  exportGo.textContent = exportLabel(choice, ids.length);
  // A GIF of a clip longer than a minute is refused here, before the app would.
  const tooLong = choice.saveAs === 'gif' ? gifTooLong(playing.clips.filter((c) => ids.includes(c.id))) : null;
  if (tooLong) {
    exportError.textContent = tooLong;
    exportError.hidden = false;
    exportError.dataset.gif = 'yes';
  } else if (exportError.dataset.gif) {
    exportError.hidden = true;
    delete exportError.dataset.gif;
  }
  exportGo.disabled = !!tooLong;

  // The focus back on the button it was on, drawn anew; on the sheet, if that button has gone.
  if (focused !== undefined) {
    const again = focused && exportSheet.querySelector(`[data-pick="${CSS.escape(focused)}"]`);
    if (again && again.offsetParent !== null) again.focus();
    else if (!exportSheet.contains(document.activeElement) || document.activeElement.offsetParent === null) exportSheet.focus();
  }
}

/** A look to choose, with a small picture of the main language's first words drawn in it (both languages, for two). */
function lookTile(look, choice) {
  const button = exportButton('look', look, '', choice.look === look, () => chooseExport({ look }));
  button.className = 'look';
  button.setAttribute('aria-label', LOOK_NAMES[look]);
  const picture = span('look__picture', '');
  picture.setAttribute('aria-hidden', 'true');
  const keys = choice.subtitles === 'two' && choice.second !== null ? [choice.first, choice.second] : [choice.first];
  if (keys.length === 2 && choice.secondOnTop) keys.reverse();
  const words = span(`look__words look__words--${look}`, '');
  for (const key of keys) {
    const sample = sampleWords(trackOf(key)?.lines[0]?.text);
    const line = span('look__line', '');
    if (WORD_LOOKS.includes(look) && key === choice.first) {
      // The main language's words, the one being said lit in its accent colour, as the app draws it.
      const accent = accentOf(keyStyle(key).color);
      lookWords(look, sample).forEach(({ word, lit }, i) => {
        if (i > 0) line.append(' ');
        const piece = span(lit ? 'look__now' : '', word);
        if (lit) piece.style.setProperty('--now-color', `var(${SWATCHES[accent] ?? SWATCHES.yellow})`);
        line.append(piece);
      });
    } else {
      line.textContent = sample;
    }
    styleLine(line, key === '' ? null : key);
    words.append(line);
  }
  picture.append(words);
  button.append(picture, span('look__name', LOOK_NAMES[look]));
  return button;
}

async function startExport() {
  if (!exporting || !playing || exportGo.disabled) return;
  const { choice } = exporting;
  const id = playing.id;
  exportGo.disabled = true;
  exportError.hidden = true;
  try {
    await tauri.core.invoke('export_clips', {
      id,
      clips: clipIds(choice, playing.clips, playing.cut),
      options: optionsOf(choice, keyStyle),
    });
    remember('chaya.export', JSON.stringify(keptOf(choice)));
    closeExport();
  } catch (message) {
    exportError.textContent = String(message);
    exportError.hidden = false;
    exportGo.disabled = false;
  }
}

/** The dialog's keys: Esc closes it; Tab wrapping is handled by the shared modal focus manager. */
function exportKey(e) {
  if (e.key === 'Escape') {
    e.preventDefault();
    closeExport();
  } else if (e.ctrlKey && e.key.toLowerCase() === 'e') {
    e.preventDefault();
  }
}

playerExport.addEventListener('click', openExport);
// Stage's bar over the player: Export, for the video as a whole; Clip, under the picture. Translate is the Subtitles
// tab's own, where the translations it makes are chosen.
document.getElementById('player-export-top').addEventListener('click', openExport);
document.getElementById('player-clip-button').addEventListener('click', () => showTab('clips', true));
exportGo.addEventListener('click', startExport);
document.getElementById('export-close').addEventListener('click', () => closeExport());
document.getElementById('export-cancel').addEventListener('click', () => closeExport());
// A click beside the sheet closes it, as Esc does.
exportBox.addEventListener('click', (e) => {
  if (e.target === exportBox) closeExport();
});
document.getElementById('export-as').addEventListener('click', (e) => {
  const button = e.target.closest('[data-save-as]');
  if (!button || button.disabled) return;
  // Editor project opens on the editor chosen last.
  const saveAs = button.dataset.saveAs === 'fcpxml' ? exporting?.choice.editor ?? 'fcpxml' : button.dataset.saveAs;
  chooseExport({ saveAs });
});
document.getElementById('export-editor').addEventListener('click', (e) => {
  const button = e.target.closest('[data-editor]');
  if (button) chooseExport({ saveAs: button.dataset.editor, editor: button.dataset.editor });
});
document.getElementById('export-quality').addEventListener('click', (e) => {
  const button = e.target.closest('[data-quality]');
  if (button) chooseExport({ quality: button.dataset.quality });
});
document.getElementById('export-fit').addEventListener('click', (e) => {
  const button = e.target.closest('[data-fit]');
  if (button) chooseExport({ fit: button.dataset.fit ? Number(button.dataset.fit) : null });
});
document.getElementById('export-sound').addEventListener('click', (e) => {
  const button = e.target.closest('[data-even]');
  if (button) chooseExport({ even: button.dataset.even === 'yes' });
});
document.getElementById('export-together').addEventListener('click', (e) => {
  const button = e.target.closest('[data-together]');
  if (button) chooseExport({ together: button.dataset.together === 'yes' });
});

// ── Exports going, and the notices when they end ──

/** The jobs the app has from this run (the window may have been opened again since they began). */
function loadExports() {
  tauri?.core
    .invoke('exports_status')
    .then((list) => {
      for (const job of list ?? []) exportJobs.set(job.job, job);
      showExports();
    })
    .catch(() => {});
}

/** An `export` event: how one job is now. */
function exportChanged(job) {
  const before = exportJobs.get(job.job);
  exportJobs.set(job.job, job);
  if (before?.state !== job.state) {
    const notice = noticeOf(job);
    if (notice && job.state === 'done') {
      // One notice for the exports saved while it is up (savedWith): four used to stack over the transcript.
      const earlier = [...toasts.querySelectorAll('.toast[data-saved]:not(.is-leaving)')];
      const count = earlier.reduce((n, toast) => n + Number(toast.dataset.saved), 0);
      for (const toast of earlier) toast.remove();
      noticeFor(job, savedWith(notice, count)).dataset.saved = String(count + 1);
    } else if (notice) noticeFor(job, notice);
  }
  showExports();
}

/** The jobs still going: those of the video playing under its clips; the rest, and all of them while that list is
 *  out of sight, in a small card with the notices. */
function showExports() {
  const running = [...exportJobs.values()].filter(isRunning).sort((a, b) => a.job - b.job);
  const here = (job) => !!playing && !player.hidden && job.id === playing.id;
  const listed = running.filter(here);
  document.getElementById('player-exports-box').hidden = listed.length === 0;
  fillJobs(playerExports, listed);
  const inSight = !player.hidden && !document.getElementById('panel-clips').hidden && !player.classList.contains('player--full');
  showExportsCard(running.filter((job) => !(here(job) && inSight)));
}

/** Fills `list` with a row for each of `jobs`, keeping the rows already there (and the focus on their Stop). */
function fillJobs(list, jobs) {
  const wanted = new Set(jobs.map((job) => String(job.job)));
  for (const row of [...list.children]) if (!wanted.has(row.dataset.job)) row.remove();
  for (const job of jobs) {
    let row = list.querySelector(`[data-job="${job.job}"]`);
    if (!row) {
      row = jobRow(job.job);
      list.append(row);
    }
    row.dataset.state = job.state;
    row.style.setProperty('--p', String(job.state === 'waiting' ? 0 : job.percent ?? 0));
    row.querySelector('.export-job__name').textContent = job.name;
    row.querySelector('.export-job__pct').textContent = progressWords(job);
    row.querySelector('.export-job__stop').setAttribute('aria-label', `Stop exporting “${job.name}”`);
  }
}

function jobRow(job) {
  const row = document.createElement('li');
  row.className = 'making export-job';
  row.dataset.job = String(job);
  const text = document.createElement('div');
  text.className = 'making__text';
  const stop = document.createElement('button');
  stop.type = 'button';
  stop.className = 'downloads__all export-job__stop';
  stop.textContent = 'Stop';
  stop.addEventListener('click', () =>
    tauri.core.invoke('stop_export', { job }).catch((message) => noticeFor(null, { text: String(message), detail: '', failed: true })),
  );
  text.append(span('export-job__name', ''), span('export-job__pct num', ''), stop);
  const bar = span('making__bar', '');
  bar.append(document.createElement('span'));
  row.append(text, bar);
  return row;
}

/** At most this many jobs in the card; it counts the rest. */
const CARD_JOBS = 3;

function showExportsCard(jobs) {
  let card = document.getElementById('toast-exports');
  if (jobs.length === 0) {
    card?.remove();
    return;
  }
  if (!card) {
    card = document.createElement('div');
    card.id = 'toast-exports';
    card.className = 'toast toast--exports';
    // Each percent is not read out; the notice when each ends is.
    card.setAttribute('aria-live', 'off');
    const list = document.createElement('ul');
    list.className = 'exports';
    list.setAttribute('aria-label', 'Exporting');
    card.append(paragraph('Exporting', 'toast__text'), list, paragraph('', 'toast__detail'));
    toasts.append(card);
  }
  fillJobs(card.querySelector('.exports'), jobs.slice(0, CARD_JOBS));
  const more = jobs.length - CARD_JOBS;
  const rest = card.querySelector('.toast__detail');
  rest.hidden = more <= 0;
  rest.textContent = more > 0 ? `and ${more} more` : '';
}

/** How long a notice stays, unless it says something failed, or the pointer or the focus is on it. */
const NOTICE_MS = 8000;
/** At most this many notices at once; the oldest goes. */
const NOTICES = 4;

/** A notice, for `job` (or for no job, with no action): its words, the small words under them, and its action. */
function noticeFor(job, notice) {
  if (job) toasts.querySelector(`.toast[data-job="${job.job}"]`)?.remove();
  const toast = document.createElement('div');
  toast.className = 'toast';
  toast.setAttribute('role', notice.failed ? 'alert' : 'status');
  if (job) {
    toast.dataset.job = String(job.job);
    toast.dataset.state = job.state;
  }
  const body = document.createElement('div');
  body.className = 'toast__body';
  const detail = paragraph(notice.detail, 'toast__detail');
  detail.hidden = !notice.detail;
  body.append(paragraph(notice.text, 'toast__text'), detail);
  toast.append(body);
  if (notice.action && (job || notice.onAction)) {
    const action = document.createElement('button');
    action.type = 'button';
    action.className = 'toast__action';
    action.textContent = notice.action;
    action.addEventListener('click', () => {
      if (notice.onAction) {
        notice.onAction();
        dismiss(toast);
      } else if (notice.failed) retryExport(job.job, toast);
      else showExported(job.job, toast);
    });
    toast.append(action);
  }
  const close = document.createElement('button');
  close.type = 'button';
  close.className = 'icon-btn pressable toast__close';
  close.setAttribute('aria-label', 'Dismiss');
  close.title = 'Dismiss';
  close.innerHTML = iconMarkup('i-close');
  close.addEventListener('click', () => dismiss(toast));
  toast.append(close);
  toasts.insertBefore(toast, document.getElementById('toast-exports'));
  const shown = toasts.querySelectorAll('.toast:not(.toast--exports):not(.is-leaving)');
  if (shown.length > NOTICES) dismiss(shown[0]);
  if (!notice.failed) dismissLater(toast, NOTICE_MS);
  return toast;
}

function dismissLater(toast, ms) {
  setTimeout(() => {
    if (!toast.isConnected) return;
    if (toast.matches(':hover, :focus-within')) dismissLater(toast, 2000);
    else dismiss(toast);
  }, ms);
}

/** Takes a notice away; the focus, if it was in it, goes to the next one, or back to the window. */
function dismiss(toast) {
  if (!toast.isConnected || toast.classList.contains('is-leaving')) return;
  if (toast.contains(document.activeElement)) {
    const next = [...toasts.querySelectorAll('.toast:not(.is-leaving)')].find((t) => t !== toast);
    const button = next?.querySelector('button');
    if (button) button.focus();
    else if (modals.size > 0) modals.focusTop();
    else document.activeElement.blur();
  }
  toast.inert = true;
  leave(toast);
}

/** Says, in place of a notice's small words, why its action did not work. */
function sayInNotice(toast, message) {
  const detail = toast.querySelector('.toast__detail');
  detail.textContent = String(message);
  detail.hidden = false;
}

function showExported(job, toast) {
  tauri.core.invoke('show_export', { job }).catch((message) => sayInNotice(toast, message));
}

async function retryExport(job, toast) {
  try {
    await tauri.core.invoke('retry_export', { job });
    dismiss(toast);
  } catch (message) {
    sayInNotice(toast, message);
  }
}

// The page is made shorter for the notices while they show (`aboveToasts`), and longer again after.
new ResizeObserver(placePage).observe(toasts);
tauri?.event.listen('export', ({ payload }) => exportChanged(payload));
tauri?.event.listen('playlist', ({ payload }) => handlePlaylistEvent(payload));
loadExports();

// ── Subtitles put right ─────────────────────────────────────────────────────────────────────
//
// A line's words corrected in the transcript (its pencil, or a double-click), or taken out by leaving it empty; and the
// timing moved, in one language or every one: "said now" on a line moves the lines so it starts at the playhead, and
// on a second line further on stretches them between the two, for subtitles that drift; or a little at a time from
// the Subtitles tab. The app writes the file next to the video and keeps what was there for Undo (`fix.rs`).

const playerFixed = document.getElementById('player-fixed');

/** A line's own buttons: correct it, and "said now". */
function lineActions(index) {
  const acts = span('line__acts', '');
  const make = (icon, label, action) => {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'line__act';
    button.setAttribute('aria-label', label);
    button.title = label;
    button.innerHTML = iconMarkup(icon);
    button.addEventListener('click', (e) => {
      e.stopPropagation();
      action();
    });
    return button;
  };
  acts.append(
    make('i-pencil', 'Correct this line', () => startEditing(index)),
    make('i-sync', 'This line is said now: move the lines to the playhead', () => sayNow(index)),
  );
  return acts;
}

playerLines.addEventListener('dblclick', (e) => {
  const line = e.target.closest('.player__line');
  if (line) startEditing(Number(line.dataset.line));
});

/** The line being corrected: its index and its field. */
let editing = null;

function startEditing(index) {
  if (!playing?.shown) return;
  if (editing) stopEditing(false);
  const li = playerLines.querySelector(`[data-line="${index}"]`)?.closest('li');
  if (!li) return;
  playerVideo.pause();
  const field = document.createElement('textarea');
  field.className = 'field line__edit';
  field.value = playing.shown.lines[index].text;
  field.rows = Math.min(4, field.value.split('\n').length + 1);
  field.setAttribute('aria-label', `Line at ${clock(playing.shown.lines[index].start / 1000)}`);
  field.addEventListener('blur', () => editing?.field === field && stopEditing(true));
  const hint = span('line__hint', 'Enter keeps it · Shift+Enter for a new line · Esc leaves it · empty takes it out');
  li.classList.add('is-editing');
  li.append(field, hint);
  editing = { index, field, li };
  field.focus();
  field.setSelectionRange(field.value.length, field.value.length);
}

/** Ends correcting a line: kept (`keep`) when its words changed, or left as it was. */
async function stopEditing(keep) {
  if (!editing) return;
  const { index, field, li } = editing;
  editing = null;
  const hadFocus = document.activeElement === field;
  const before = playing?.shown?.lines[index]?.text ?? '';
  const text = field.value;
  li.classList.remove('is-editing');
  field.remove();
  li.querySelector('.line__hint')?.remove();
  if (hadFocus) li.querySelector('.player__line')?.focus();
  if (!keep || !playing || text.trim() === before.trim()) return;
  const taken = text.trim() === '';
  await changeSubtitles('edit_line', { index, text }, taken ? 'Line taken out.' : 'Line corrected.');
}

/** "Said now": the line starts at the playhead; after another line was put right further away, the lines stretch. */
function sayNow(index) {
  const line = playing?.shown?.lines[index];
  if (!line) return;
  const at = Math.round(playerVideo.currentTime * 1000);
  const fixed = playing.synced;
  const ask = fixed != null && Math.abs(line.start - fixed) >= 5000
    ? { kind: 'through', fixed, from: line.start, to: at }
    : { kind: 'shift', by: at - line.start };
  const said =
    ask.kind === 'through'
      ? `Lines stretched to fit between ${clock(fixed / 1000)} and ${clock(at / 1000)}.`
      : moved(ask.by);
  changeSubtitles('retime_subtitles', { ask, every: timingEvery() }, said).then((ok) => {
    if (ok) playing.synced = at;
  });
}

function moved(by) {
  const seconds = (Math.abs(by) / 1000).toFixed(by % 1000 === 0 ? 0 : 1);
  return by === 0 ? 'Lines left where they were.' : `Lines moved ${seconds} s ${by > 0 ? 'later' : 'earlier'}.`;
}

/** Whether timing moves every language next to the video, or only the one shown. */
function timingEvery() {
  return remembered('chaya.timing.every', 'yes') === 'yes';
}

/** The Subtitles tab's Timing, while subtitles are shown. */
function showTiming() {
  document.getElementById('player-timing').hidden = !playing?.shown;
  const every = timingEvery();
  // With one language there is nothing to choose.
  document.getElementById('player-timing-which').hidden = (playing?.tracks.length ?? 0) < 2;
  for (const button of document.querySelectorAll('#player-timing-which button')) {
    button.setAttribute('aria-pressed', String((button.dataset.every === 'yes') === every));
  }
}
for (const button of document.querySelectorAll('#player-timing-which button')) {
  button.addEventListener('click', () => {
    remember('chaya.timing.every', button.dataset.every);
    showTiming();
  });
}
for (const button of document.querySelectorAll('#player-timing-nudge button')) {
  button.addEventListener('click', () => {
    const by = Number(button.dataset.by);
    changeSubtitles('retime_subtitles', { ask: { kind: 'shift', by }, every: timingEvery() }, moved(by));
  });
}

/** Asks the app to change the subtitles shown with `command`; shows them as they are now, and what changed. */
async function changeSubtitles(command, args, said) {
  if (!playing?.shown) return false;
  const id = playing.id;
  const language = playing.shown.language ?? null;
  try {
    const tracks = await tauri.core.invoke(command, { id, language, ...args });
    if (playing?.id !== id) return false;
    showChangedTracks(tracks, language);
    showFixed(said);
    return true;
  } catch (message) {
    if (playing?.id === id) showFixed(String(message), false);
    return false;
  }
}

function showChangedTracks(tracks, language) {
  playing.tracks = tracks;
  playing.line = null;
  showSubtitles(tracks.find((t) => (t.language ?? null) === language) ?? tracks[0] ?? null, { inPlace: true });
}

function showFixed(text, undo = true) {
  const undoButton = document.getElementById('player-fixed-undo');
  if (!undo && document.activeElement === undoButton) {
    document.getElementById('player-fixed-close')?.focus();
  }
  playerFixed.hidden = false;
  document.getElementById('player-fixed-text').textContent = text;
  undoButton.hidden = !undo;
}

document.getElementById('player-fixed-undo').addEventListener('click', async () => {
  if (!playing) return;
  const id = playing.id;
  const language = playing.shown?.language ?? null;
  try {
    const tracks = await tauri.core.invoke('undo_subtitles', { id });
    if (playing?.id !== id) return;
    playing.synced = null;
    showChangedTracks(tracks, language);
    const left = await tauri.core.invoke('subtitle_undos', { id }).catch(() => 0);
    showFixed('Put back as it was.', left > 0);
  } catch (message) {
    showFixed(String(message), false);
  }
});
document.getElementById('player-fixed-close').addEventListener('click', () => {
  if (playerFixed.contains(document.activeElement)) {
    const transcriptVisible = !document.getElementById('panel-transcript')?.hidden;
    const target =
      (transcriptVisible && (playerLines.querySelector('[aria-current="true"]') ?? playerLines.querySelector('.player__line'))) ||
      document.getElementById('player-close');
    target?.focus();
  }
  playerFixed.hidden = true;
});

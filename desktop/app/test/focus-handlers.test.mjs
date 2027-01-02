// Behavioral focus and keyboard tests for desktop/app/ui/main.js and desktop/app/ui/index.html.
// Run with: node --test test/focus-handlers.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  htmlSource,
  tick,
  until,
  openFromHome,
  assertSameEl,
  bootApp,
  makeTask,
  makeTrack,
} from './helpers/tauri-harness.mjs';

// ── Static HTML checks ──────────────────────────────────────────────────────────────────────

test('#viewer-title and #viewer-count have polite atomic live-region attributes', () => {
  for (const id of ['viewer-title', 'viewer-count']) {
    const match = htmlSource.match(new RegExp(`<[^>]+\\bid="${id}"[^>]*>`));
    assert.ok(match, `expected #${id} in index.html`);
    assert.match(match[0], /\baria-live="polite"/, `#${id} must set aria-live="polite"`);
    assert.match(match[0], /\baria-atomic="true"/, `#${id} must set aria-atomic="true"`);
  }
});

test('#player-clips-none documents Shift+Enter and Shift+Space keyboard selection', () => {
  const match = htmlSource.match(/<div[^>]*\bid="player-clips-none"[^>]*>[\s\S]*?<\/div>/);
  assert.ok(match, 'expected #player-clips-none in index.html');
  assert.match(match[0], /Shift\+Enter/, '#player-clips-none should document Shift+Enter');
  assert.match(match[0], /Shift\+Space/, '#player-clips-none should document Shift+Space');
});

// ── Behavioral tests against desktop/app/ui/main.js ─────────────────────────────────────────

test('in-place transcript edit and sayNow() retiming keep DOM nodes, focus, secondary language, and .is-picked intact', async () => {
  let currentTracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'First line.' },
      { start: 5000, end: 8000, text: 'Second line.' },
      { start: 9000, end: 12000, text: 'Third line.' },
    ]),
    makeTrack('es', [
      { start: 1000, end: 4000, text: 'Primera linea.' },
      { start: 5000, end: 8000, text: 'Segunda linea.' },
      { start: 9000, end: 12000, text: 'Tercera linea.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks: currentTracks,
    invokeOverrides: {
      video_subtitles: () => currentTracks,
      edit_line: ({ index, text }) => {
        const nextEn = currentTracks[0].lines.map((l, i) => (i === index ? { ...l, text } : l));
        currentTracks = [makeTrack('en', nextEn), currentTracks[1]];
        return currentTracks;
      },
      retime_subtitles: ({ ask }) => {
        const by = ask.by ?? 0;
        const shift = (t) => makeTrack(t.language, t.lines.map((l) => ({ ...l, start: l.start + by, end: l.end + by })));
        currentTracks = currentTracks.map(shift);
        return currentTracks;
      },
    },
  });

  try {
    app.storage.set('chaya.player.second', 'es');
    // Open player via hero play button
    await openFromHome(app, 3);

    const playerLines = app.doc.getElementById('player-lines');
    assert.equal(playerLines.children.length, 3);
    const line0Btn = playerLines.children[0].querySelector('.player__line');
    const line1Btn = playerLines.children[1].querySelector('.player__line');
    const line1Sync = playerLines.children[1].querySelectorAll('.line__act')[1];

    // Pick lines 0..2 so .is-picked is active before patching
    line0Btn.click();
    playerLines.children[2].querySelector('.player__line').dispatchEvent(
      app.makeEvent('click', { shiftKey: true }),
    );
    assert.equal(line1Btn.classList.contains('is-picked'), true);

    // 1. Edit line 1 via pencil button, change text, press Enter
    const line1Edit = playerLines.children[1].querySelectorAll('.line__act')[0];
    line1Edit.click();
    const textarea = playerLines.children[1].querySelector('.line__edit');
    assert.equal(app.doc.activeElement, textarea);
    textarea.value = 'Second line corrected.';
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    await tick();

    // DOM node must be the exact same button, still focused, with updated text and secondary span
    assertSameEl(playerLines.children[1].querySelector('.player__line'), line1Btn, 'edit_line should patch row in place');
    assertSameEl(app.doc.activeElement, line1Btn, 'focus should stay on .player__line after in-place edit');
    assert.match(line1Btn.textContent, /Second line corrected\./);
    assert.equal(line1Btn.querySelector('.player__second')?.textContent, 'Segunda linea.');
    assert.equal(line1Btn.classList.contains('is-picked'), true, '.is-picked should survive in-place edit');

    // 2. Retime with sayNow() while focus is on the sync button
    const video = app.doc.getElementById('player-video');
    video.currentTime = 10; // shift line 1 (5s -> 10s, +5000ms)
    line1Sync.focus();
    assertSameEl(app.doc.activeElement, line1Sync, 'sync button should be focused before sayNow');
    line1Sync.click();
    await tick();

    assertSameEl(playerLines.children[1].querySelectorAll('.line__act')[1], line1Sync, 'retime_subtitles should keep .line__act mounted');
    assertSameEl(app.doc.activeElement, line1Sync, 'focus should stay on sync button after sayNow()');
    assert.equal(line1Btn.querySelector('.num').textContent, '0:10', 'timestamp should update in place');
    assert.equal(line1Btn.classList.contains('is-picked'), true, '.is-picked should survive in-place retiming');

    // Clicking the kept button after retiming should seek to the NEW timestamp (10s), not the old 5s
    video.currentTime = 0;
    line1Btn.click();
    assert.equal(video.currentTime, 10, 'click handler should use updated line start time after in-place patch');
  } finally {
    app.restore();
  }
});

test('stopEditing restores focus on Escape and unchanged Enter, does not hijack blur, and line deletion falls back cleanly', async () => {
  let currentTracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'Only two lines.' },
      { start: 5000, end: 8000, text: 'Second one.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks: currentTracks,
    invokeOverrides: {
      video_subtitles: () => currentTracks,
      edit_line: ({ index, text }) => {
        const next = text.trim() === ''
          ? currentTracks[0].lines.filter((_, i) => i !== index)
          : currentTracks[0].lines.map((l, i) => (i === index ? { ...l, text } : l));
        currentTracks = [makeTrack('en', next)];
        return currentTracks;
      },
    },
  });

  try {
    await openFromHome(app, 2);

    const playerLines = app.doc.getElementById('player-lines');
    const line1Btn = playerLines.children[1].querySelector('.player__line');

    // Escape cancel restores focus to parent .player__line
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    let textarea = playerLines.children[1].querySelector('.line__edit');
    assert.equal(app.doc.activeElement, textarea);
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(app.doc.activeElement, line1Btn, 'Escape should return focus to .player__line');

    // Unchanged Enter restores focus to parent .player__line
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[1].querySelector('.line__edit');
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    assert.equal(app.doc.activeElement, line1Btn, 'unchanged Enter should return focus to .player__line');

    // Blur after tabbing/clicking elsewhere must NOT hijack focus back to .player__line
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[1].querySelector('.line__edit');
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus(); // fires blur on textarea after activeElement becomes closeBtn
    assert.equal(app.doc.activeElement, closeBtn, 'blur should leave focus on the newly focused control');

    // Deleting line 1 (saving empty) rebuilds with 1 line and clamps focus to line 0
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[1].querySelector('.line__edit');
    textarea.value = '   ';
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    await tick();
    assert.equal(playerLines.children.length, 1);
    assert.equal(app.doc.activeElement, playerLines.children[0].querySelector('.player__line'), 'deleting last line clamps focus to previous line');

    // Deleting the remaining line 0 falls back to #player-close
    playerLines.children[0].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[0].querySelector('.line__edit');
    textarea.value = '';
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    await tick();
    assert.equal(playerLines.children.length, 0);
    assert.equal(app.doc.activeElement, closeBtn, 'deleting final remaining line falls back to #player-close');
  } finally {
    app.restore();
  }
});

test('#viewer boundary focus handoff moves focus from disabled prev/next to opposite enabled button or #viewer-close', async () => {
  const pics = [
    makeTask(10, { kind: 'picture', fileName: 'a.jpg', title: 'Pic A', group: 'post-1' }),
    makeTask(11, { kind: 'picture', fileName: 'b.jpg', title: 'Pic B', group: 'post-1' }),
  ];

  const app = await bootApp({
    tasks: pics,
    invokeOverrides: {
      library_tiles: () => [{ title: 'Today', tiles: [{ key: 'post-1', name: 'Post 1', ids: [10, 11] }] }],
    },
  });
  try {
    // Open Library in Grid view and click the 2-picture post tile to open #viewer
    app.doc.getElementById('place-library').click();
    app.doc.querySelector('#downloads-view [data-view="grid"]').click();
    const grid = app.doc.getElementById('download-grid');
    await until(() => grid.querySelector('.tile'), 'the grid tile for the 2-picture post');
    const tile = grid.querySelector('.tile');
    tile.click();

    const prev = app.doc.getElementById('viewer-prev');
    const next = app.doc.getElementById('viewer-next');
    assert.equal(prev.disabled, true);
    assert.equal(next.disabled, false);

    // Focus #viewer-next and click to reach the last item (index 1 of 2):
    // #viewer-next becomes disabled, focus must move to #viewer-prev (which becomes enabled).
    next.focus();
    next.click();
    assert.equal(next.disabled, true);
    assert.equal(prev.disabled, false);
    assert.equal(app.doc.activeElement, prev, 'reaching end should hand focus from #viewer-next to #viewer-prev');

    // Click #viewer-prev to return to index 0:
    // #viewer-prev becomes disabled, focus must move to #viewer-next (which becomes enabled).
    prev.click();
    assert.equal(prev.disabled, true);
    assert.equal(next.disabled, false);
    assert.equal(app.doc.activeElement, next, 'reaching start should hand focus from #viewer-prev to #viewer-next');
  } finally {
    app.restore();
  }
});

test('all five self-hiding inline buttons transfer focus before hiding', async () => {
  let undoLeft = 1;
  const tracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'Alpha.' },
      { start: 5000, end: 8000, text: 'Beta.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [
      makeTask(1, { watchedSeconds: 20, duration: 120 }),
      makeTask(2, { kind: 'picture', fileName: 'pic.jpg', title: 'Sunset' }),
    ],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      retime_subtitles: () => tracks,
      undo_subtitles: () => tracks,
      subtitle_undos: () => undoLeft,
    },
  });

  try {
    // Open player (video 1 has watchedSeconds: 20 so #player-resumed appears)
    await openFromHome(app, 2);
    const video = app.doc.getElementById('player-video');
    video.dispatchEvent(app.makeEvent('loadedmetadata', { bubbles: false }));

    // 1. #player-restart
    const restartBtn = app.doc.getElementById('player-restart');
    app.doc.getElementById('player-resumed').hidden = false;
    restartBtn.focus();
    assert.equal(app.doc.activeElement, restartBtn);
    restartBtn.click();
    assert.equal(app.doc.getElementById('player-resumed').hidden, true);
    assert.equal(app.doc.activeElement, video, '#player-restart should hand focus to #player-video');

    // 2. #player-pick-clear
    const playerLines = app.doc.getElementById('player-lines');
    const line0 = playerLines.children[0].querySelector('.player__line');
    const line1 = playerLines.children[1].querySelector('.player__line');
    line0.click();
    line1.dispatchEvent(app.makeEvent('click', { shiftKey: true }));
    const pickClear = app.doc.getElementById('player-pick-clear');
    pickClear.focus();
    assert.equal(app.doc.activeElement, pickClear);
    pickClear.click();
    assert.equal(app.doc.getElementById('player-pick').hidden, true);
    assert.equal(app.doc.activeElement, line0, '#player-pick-clear should hand focus to anchored .player__line');

    // 3. #player-fixed-undo when left > 0 (stays) and when left === 0 (moves to #player-fixed-close)
    playerLines.children[0].querySelectorAll('.line__act')[1].click(); // sayNow -> shows #player-fixed
    await tick();
    const fixedUndo = app.doc.getElementById('player-fixed-undo');
    const fixedClose = app.doc.getElementById('player-fixed-close');
    fixedUndo.focus();
    assert.equal(app.doc.activeElement, fixedUndo);
    undoLeft = 1;
    fixedUndo.click();
    await tick();
    assert.equal(fixedUndo.hidden, false);
    assert.equal(app.doc.activeElement, fixedUndo, '#player-fixed-undo keeps focus while undos remain');

    undoLeft = 0;
    fixedUndo.click();
    await tick();
    assert.equal(fixedUndo.hidden, true);
    assert.equal(app.doc.activeElement, fixedClose, '#player-fixed-undo hands focus to #player-fixed-close when left === 0');

    // 4. #player-fixed-close -> active .player__line (or #player-close)
    fixedClose.focus();
    fixedClose.click();
    assert.equal(app.doc.getElementById('player-fixed').hidden, true);
    assert.ok(
      app.doc.activeElement === line0 || app.doc.activeElement === line1 || app.doc.activeElement === app.doc.getElementById('player-close'),
      '#player-fixed-close should hand focus to active .player__line or #player-close',
    );
    assert.notEqual(app.doc.activeElement, app.doc.body);

    // 5. #narrow-clear in Library (when #downloads-find is visible)
    app.doc.getElementById('player-close').click();
    app.doc.getElementById('place-library').click();
    const findInput = app.doc.getElementById('downloads-find');
    findInput.value = 'zzznomatch';
    findInput.dispatchEvent(app.makeEvent('input'));
    const narrowClear = app.doc.getElementById('narrow-clear');
    await until(() => !app.doc.getElementById('downloads-none').hidden, 'nothing matches');
    narrowClear.focus();
    assertSameEl(app.doc.activeElement, narrowClear, '#narrow-clear should be focused');
    narrowClear.click();
    assert.equal(app.doc.getElementById('downloads-none').hidden, true);
    assertSameEl(app.doc.activeElement, findInput, '#narrow-clear should hand focus to #downloads-find when visible');

    // Also verify #narrow-clear fallback when #downloads-find-field is hidden
    app.doc.getElementById('downloads-find-field').hidden = true;
    app.doc.getElementById('downloads-none').hidden = false;
    narrowClear.focus();
    narrowClear.click();
    assert.notEqual(app.doc.activeElement, app.doc.body, '#narrow-clear should focus a visible library control when find field is hidden');
    assert.ok(
      app.doc.querySelector('.downloads').contains(app.doc.activeElement),
      '#narrow-clear fallback should stay inside .downloads library section',
    );
    await tick();
  } finally {
    app.restore();
  }
});

test('Shift+Enter and Shift+Space on .player__line select transcript clip ranges from playing.anchor', async () => {
  const tracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'One.' },
      { start: 5000, end: 8000, text: 'Two.' },
      { start: 9000, end: 12000, text: 'Three.' },
      { start: 13000, end: 16000, text: 'Four.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: { video_subtitles: () => tracks },
  });

  try {
    await openFromHome(app, 4);

    const playerLines = app.doc.getElementById('player-lines');
    const lines = [...playerLines.children].map((li) => li.querySelector('.player__line'));

    // Set anchor on line 1 via click
    lines[1].click();

    // Shift+Enter on line 3 selects lines 1..3
    const evEnter = app.makeEvent('keydown', { key: 'Enter', shiftKey: true });
    lines[3].dispatchEvent(evEnter);
    assert.equal(evEnter.defaultPrevented, true, 'Shift+Enter should call preventDefault()');
    assert.equal(app.doc.getElementById('player-pick').hidden, false);
    assert.equal(lines[0].classList.contains('is-picked'), false);
    assert.equal(lines[1].classList.contains('is-picked'), true);
    assert.equal(lines[2].classList.contains('is-picked'), true);
    assert.equal(lines[3].classList.contains('is-picked'), true);

    // Shift+Space on line 0 selects reverse range 0..1
    const evSpace = app.makeEvent('keydown', { key: ' ', shiftKey: true });
    lines[0].dispatchEvent(evSpace);
    assert.equal(evSpace.defaultPrevented, true, 'Shift+Space should call preventDefault()');
    assert.equal(lines[0].classList.contains('is-picked'), true);
    assert.equal(lines[1].classList.contains('is-picked'), true);
    assert.equal(lines[2].classList.contains('is-picked'), false);
  } finally {
    app.restore();
  }
});

test('showSecond() preserves keyboard focus on swatch, size, and font toggles without stealing focus', async () => {
  const tracks = [
    makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello.' }]),
    makeTrack('es', [{ start: 1000, end: 4000, text: 'Hola.' }]),
  ];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: { video_subtitles: () => tracks },
  });

  try {
    app.storage.set('chaya.player.second', 'es');
    await openFromHome(app, 1);
    app.doc.getElementById('tab-subtitles').click();

    const styles = app.doc.getElementById('player-styles');
    assert.equal(styles.hidden, false);

    // 1. Color swatch toggle
    const yellowSwatch = [...styles.querySelectorAll('.swatch')].find((b) => b.title === 'yellow');
    assert.ok(yellowSwatch, 'expected yellow swatch in #player-styles');
    const swatchKey = yellowSwatch.dataset.styleKey;
    assert.ok(swatchKey, 'swatch should carry data-style-key');
    yellowSwatch.focus();
    yellowSwatch.click();
    const rebuiltSwatch = styles.querySelector(`[data-style-key="${swatchKey}"]`);
    assert.ok(rebuiltSwatch && rebuiltSwatch !== yellowSwatch, 'swatch should be rebuilt');
    assert.equal(rebuiltSwatch.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltSwatch, 'focus should remain on rebuilt color swatch');

    // 2. Size button toggle
    const largeBtn = [...styles.querySelectorAll('button')].find((b) => b.textContent === 'L');
    assert.ok(largeBtn, 'expected L size button in #player-styles');
    const sizeKey = largeBtn.dataset.styleKey;
    assert.ok(sizeKey, 'size button should carry data-style-key');
    largeBtn.focus();
    largeBtn.click();
    const rebuiltSize = styles.querySelector(`[data-style-key="${sizeKey}"]`);
    assert.equal(rebuiltSize.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltSize, 'focus should remain on rebuilt size button');

    // 3. Font button toggle
    const monoBtn = [...styles.querySelectorAll('button')].find((b) => b.textContent === 'Mono');
    assert.ok(monoBtn, 'expected Mono font button in #player-styles');
    const fontKey = monoBtn.dataset.styleKey;
    assert.ok(fontKey, 'font button should carry data-style-key');
    monoBtn.focus();
    monoBtn.click();
    const rebuiltFont = styles.querySelector(`[data-style-key="${fontKey}"]`);
    assert.equal(rebuiltFont.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltFont, 'focus should remain on rebuilt font button');

    // 4. Re-render while focus is elsewhere must NOT steal focus
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus();
    const smallBtn = [...styles.querySelectorAll('button')].find((b) => b.textContent === 'S');
    smallBtn.click();
    assertSameEl(app.doc.activeElement, closeBtn, 'showSecond() must not steal focus from outside #player-styles');
    await tick();
  } finally {
    app.restore();
  }
});

test('showVersions() preserves keyboard focus across async translation version switches and never steals focus', async () => {
  const tracks = [
    makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello.' }]),
    makeTrack('es', [{ start: 1000, end: 4000, text: 'Hola.' }]),
  ];
  let versions = [
    { to: 'es', model: 'gpt-4o', made: 1700000000, whole: true, inFile: true },
    { to: 'es', model: 'claude-3.5', made: 1700001000, whole: true, inFile: false },
  ];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      video_translations: () => versions.map((v) => ({ ...v })),
      use_translation: ({ model }) => {
        versions = versions.map((v) => ({ ...v, inFile: v.model === model }));
      },
    },
  });

  try {
    app.storage.set('chaya.player.second', 'es');
    await openFromHome(app, 1);
    app.doc.getElementById('tab-subtitles').click();

    const box = app.doc.getElementById('player-versions');
    await until(() => !box.hidden && box.querySelectorAll('button').length === 2, 'translation version buttons');

    const claudeBtn = [...box.querySelectorAll('button')].find((b) => b.textContent === 'claude-3.5');
    assert.ok(claudeBtn, 'expected claude-3.5 version button');
    const versionKey = claudeBtn.dataset.version;
    assert.ok(versionKey, 'version button should carry data-version');

    claudeBtn.focus();
    claudeBtn.click();
    await until(
      () => box.querySelector(`[data-version="${versionKey}"]`)?.getAttribute('aria-pressed') === 'true',
      'rebuilt pressed claude-3.5 version button',
    );
    const rebuiltClaude = box.querySelector(`[data-version="${versionKey}"]`);
    assertSameEl(app.doc.activeElement, rebuiltClaude, 'focus should stay on rebuilt translation version button');

    // If the focused version disappears during reload, fall back to [aria-pressed="true"]
    versions = [
      { to: 'es', model: 'gpt-4o', made: 1700000000, whole: true, inFile: true },
      { to: 'es', model: 'gemini-2.5', made: 1700002000, whole: true, inFile: false },
    ];
    // Trigger showSecond() -> showVersions() via a style button click without moving focus away from box
    const styles = app.doc.getElementById('player-styles');
    styles.querySelector('.swatch').click();
    await until(
      () => [...box.querySelectorAll('button')].some((b) => b.textContent === 'gemini-2.5'),
      'updated version list without claude-3.5',
    );
    const pressedBtn = box.querySelector('[aria-pressed="true"]');
    assertSameEl(app.doc.activeElement, pressedBtn, 'focus should fall back to [aria-pressed="true"] when focused version disappears');

    // Background re-render when focus is outside #player-versions must not steal focus
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus();
    const geminiBtn = [...box.querySelectorAll('button')].find((b) => b.textContent === 'gemini-2.5');
    geminiBtn.click();
    await until(
      () => [...box.querySelectorAll('button')].find((b) => b.textContent === 'gemini-2.5')?.getAttribute('aria-pressed') === 'true',
      'gemini-2.5 becomes pressed',
    );
    assertSameEl(app.doc.activeElement, closeBtn, 'showVersions() must not steal focus from outside #player-versions');
  } finally {
    app.restore();
  }
});

test('Speech recognition says which languages a model knows, and offers a retired one only to be deleted', async () => {
  const settings = { model: 'cohere', service: null, language: null, everyDownload: false, graphicsCard: true };
  const models = [
    { id: 'turbo', name: 'Large v3 Turbo', size: 574_000_000, fetched: false, arrived: 0, note: 'Any of 99 languages', default: true, languages: [], retired: false },
    { id: 'cohere', name: 'Cohere Transcribe', size: 1_660_000_000, fetched: true, arrived: 0, note: 'Most accurate', default: false, languages: ['en', 'ja', 'de'], retired: false },
    { id: 'small', name: 'Small', size: 488_000_000, fetched: true, arrived: 0, note: '', default: false, languages: [], retired: true },
  ];
  const deleted = [];
  const app = await bootApp({
    invokeOverrides: {
      speech_status: () => ({
        available: true, card: false, used: 2_148_000_000, ownKey: false, jobs: [], clouds: [],
        settings: { ...settings }, models: models.filter((m) => !deleted.includes(m.id)),
      }),
      set_speech: ({ settings: chosen }) => void Object.assign(settings, chosen),
      delete_speech_model: ({ id }) => void deleted.push(id),
    },
  });
  try {
    app.doc.getElementById('settings-button').click();
    const list = app.doc.getElementById('speech-models');
    await until(() => list.querySelectorAll('.model').length === 3, 'speech models');
    const note = app.doc.getElementById('speech-language-note');
    // Opening Settings asks the app again: once that is answered, nothing overwrites what is chosen below.
    for (let turn = 0; turn < 50; turn++) await Promise.resolve();
    assert.equal(note.textContent, 'Cohere Transcribe knows English, German, and Japanese. For any other, choose the language here or Large v3 Turbo above.');

    const choose = async (language) => {
      const select = app.doc.getElementById('speech-language');
      select.value = language;
      select.dispatchEvent(app.makeEvent('change'));
    };
    await choose('ja');
    assert.equal(note.textContent, '', 'a language it knows');
    await choose('ru');
    assert.equal(note.textContent, 'Cohere Transcribe doesn’t know Russian, so Large v3 Turbo listens instead.');
    list.querySelector('[data-speech-pick="local:turbo"]').click();
    assert.equal(note.textContent, '', 'a model that hears any language');

    assert.equal(list.querySelector('[data-speech-pick="local:small"]'), null, 'a retired model cannot be picked');
    assert.match(list.querySelector('.model__gone').textContent, /Small.*no longer used/);
    list.querySelector('[data-speech-delete="small"]').click();
    await until(() => !list.querySelector('.model__gone'), 'the retired model gone once deleted');
    assert.deepEqual(deleted, ['small']);
  } finally {
    app.restore();
  }
});

test('Speech recognition distinguishes Downloaded, Partly downloaded, and Not downloaded states, and labels an unfetched picked model Chosen', async () => {
  const settings = { model: 'cohere', service: null, language: null, everyDownload: false, graphicsCard: true };
  const models = [
    { id: 'nano', name: 'Cohere Transcribe Nano', size: 334_728_224, fetched: true, arrived: 0, note: 'Fastest', default: false, languages: ['en'], retired: false },
    { id: 'turbo', name: 'Large v3 Turbo', size: 574_041_195, fetched: false, arrived: 209_715_200, note: 'Any of 99 languages', default: true, languages: [], retired: false },
    { id: 'cohere', name: 'Cohere Transcribe', size: 1_660_023_168, fetched: false, arrived: 0, note: 'Most accurate', default: false, languages: ['en'], retired: false },
  ];
  const app = await bootApp({
    invokeOverrides: {
      speech_status: () => ({
        available: true, card: false, used: 544_443_424, ownKey: false, jobs: [], clouds: [],
        settings: { ...settings }, models: models.map((m) => ({ ...m })),
      }),
      set_speech: ({ settings: chosen }) => void Object.assign(settings, chosen),
    },
  });
  try {
    app.doc.getElementById('settings-button').click();
    const list = app.doc.getElementById('speech-models');
    await until(() => list.querySelectorAll('.model').length === 3, 'three speech models');
    for (let turn = 0; turn < 50; turn++) await Promise.resolve();

    const tagsOf = (id) => [...list.querySelectorAll(`[data-speech-pick="local:${id}"] .model__tag`)];
    const metaElOf = (id) => list.querySelector(`[data-speech-pick="local:${id}"] .model__meta`);
    const metaTextOf = (id) => {
      const meta = metaElOf(id);
      const sizeText = meta.querySelector('.num').textContent;
      // The minimal DOM harness stores appended strings separately from element children in textContent.
      const rest = meta.textContent.replace(sizeText, '');
      return `${sizeText}${rest}`;
    };

    // Not downloaded and picked: "Chosen" (not "In use") + "Not downloaded"
    const cohereTags = tagsOf('cohere');
    assert.deepEqual(cohereTags.map((el) => el.textContent), ['Chosen', 'Not downloaded']);
    assert.ok(cohereTags[0].classList.contains('model__tag--use'));
    assert.ok(cohereTags[1].classList.contains('model__tag--absent'));
    assert.equal(metaTextOf('cohere'), '1.5 GB · downloads when you first use it · Most accurate');
    assert.equal(list.querySelector('[data-speech-delete="cohere"]'), null);

    // Partly downloaded and not picked
    const turboTags = tagsOf('turbo');
    assert.deepEqual(turboTags.map((el) => el.textContent), ['Partly downloaded']);
    assert.ok(turboTags[0].classList.contains('model__tag--part'));
    assert.equal(metaTextOf('turbo'), '200.0 MB of 547.4 MB · the rest downloads when you next use it · Any of 99 languages');
    assert.equal(
      list.querySelector('[data-speech-delete="turbo"]').title,
      'Free 200.0 MB; downloads again when you next use it',
    );

    // Downloaded and not picked
    const nanoTags = tagsOf('nano');
    assert.deepEqual(nanoTags.map((el) => el.textContent), ['Downloaded']);
    assert.ok(nanoTags[0].classList.contains('model__tag--ready'));
    assert.equal(metaTextOf('nano'), '319.2 MB · Fastest');
    assert.equal(
      list.querySelector('[data-speech-delete="nano"]').title,
      'Free 319.2 MB; downloads again when you next use it',
    );

    // Picking the partly downloaded model shows "Chosen" + "Partly downloaded"
    list.querySelector('[data-speech-pick="local:turbo"]').click();
    assert.deepEqual(tagsOf('turbo').map((el) => el.textContent), ['Chosen', 'Partly downloaded']);
    assert.deepEqual(tagsOf('cohere').map((el) => el.textContent), ['Not downloaded']);

    // Picking the downloaded model shows "In use" + "Downloaded"
    list.querySelector('[data-speech-pick="local:nano"]').click();
    assert.deepEqual(tagsOf('nano').map((el) => el.textContent), ['In use', 'Downloaded']);
    await tick();
  } finally {
    app.restore();
  }
});

test('Player Make subtitles card uses the same download-state wording for models not yet on this PC', async () => {
  const settings = { model: 'cohere', service: null, language: null, everyDownload: false, graphicsCard: true };
  const models = [
    { id: 'nano', name: 'Cohere Transcribe Nano', size: 334_728_224, fetched: true, arrived: 0, note: 'Fastest', default: false, languages: ['en'], retired: false },
    { id: 'turbo', name: 'Large v3 Turbo', size: 574_041_195, fetched: false, arrived: 209_715_200, note: 'Any of 99 languages', default: true, languages: [], retired: false },
    { id: 'cohere', name: 'Cohere Transcribe', size: 1_660_023_168, fetched: false, arrived: 0, note: 'Most accurate', default: false, languages: ['en'], retired: false },
  ];
  const tracks = [makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello.' }])];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      speech_status: () => ({
        available: true, card: false, used: 544_443_424, ownKey: false, jobs: [], clouds: [],
        settings: { ...settings }, models: models.map((m) => ({ ...m })),
      }),
      set_speech: ({ settings: chosen }) => void Object.assign(settings, chosen),
    },
  });
  try {
    await openFromHome(app, 1);
    const makeNote = app.doc.getElementById('player-make-note');
    const noneNote = app.doc.getElementById('player-none-note');

    // Default picked model is not downloaded yet
    assert.match(makeNote.textContent, /Cohere Transcribe \(1\.5 GB, downloads when you first use it\)/);
    assert.match(noneNote.textContent, /Cohere Transcribe \(1\.5 GB\) downloads when you first use it\./);

    // Switch to partly downloaded model via Settings
    app.doc.getElementById('settings-button').click();
    const list = app.doc.getElementById('speech-models');
    await until(() => list.querySelector('[data-speech-pick="local:turbo"]'), 'turbo option');
    list.querySelector('[data-speech-pick="local:turbo"]').click();
    assert.match(makeNote.textContent, /Large v3 Turbo \(200\.0 MB of 547\.4 MB, the rest downloads when you next use it\)/);
    assert.match(noneNote.textContent, /Large v3 Turbo \(200\.0 MB of 547\.4 MB\): the rest downloads when you next use it\./);

    // Switch to downloaded model: no download wording needed
    list.querySelector('[data-speech-pick="local:nano"]').click();
    assert.equal(
      makeNote.textContent,
      "Listens with Cohere Transcribe Nano, in the language it hears, and replaces that language's file.",
    );
    assert.equal(noneNote.textContent, 'Chaya can listen to this video on this PC and write them. Nothing is uploaded.');
    await tick();
  } finally {
    app.restore();
  }
});

test('showSpeechSettings() preserves focus on local pick, cloud pick, model deletion, and deletion refusal', async () => {
  let speechState = {
    available: true,
    card: true,
    used: 500_000_000,
    ownKey: false,
    jobs: [],
    settings: { model: 'small', service: null, language: null, everyDownload: false, graphicsCard: true },
    models: [
      { id: 'tiny', name: 'Tiny', size: 75_000_000, fetched: true, arrived: 0, note: 'Fast' },
      { id: 'small', name: 'Small', size: 425_000_000, fetched: true, arrived: 0, note: 'Balanced' },
    ],
    clouds: [
      { id: 'groq', name: 'Groq', model: 'whisper-large-v3', price: '$0.04/hr', ready: true },
    ],
  };
  let refuseDelete = false;

  const app = await bootApp({
    invokeOverrides: {
      speech_status: () => ({
        ...speechState,
        settings: { ...speechState.settings },
        models: speechState.models.map((m) => ({ ...m })),
        clouds: speechState.clouds.map((c) => ({ ...c })),
      }),
      set_speech: ({ settings }) => {
        speechState.settings = { ...settings };
      },
      delete_speech_model: ({ id }) => {
        if (refuseDelete) return Promise.reject('Model is in use');
        speechState.models = speechState.models.map((m) => (m.id === id ? { ...m, fetched: false, arrived: 0 } : m));
        speechState.used = 425_000_000;
        return null;
      },
    },
  });

  try {
    app.doc.getElementById('settings-button').click();
    const list = app.doc.getElementById('speech-models');
    await until(() => list.querySelectorAll('.model__pick').length === 3, 'speech model buttons');

    // 1. Select local model
    const tinyPick = list.querySelector('[data-speech-pick="local:tiny"]');
    assert.ok(tinyPick, 'expected local:tiny pick button');
    tinyPick.focus();
    tinyPick.click();
    const rebuiltTiny = list.querySelector('[data-speech-pick="local:tiny"]');
    assert.equal(rebuiltTiny.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltTiny, 'focus should stay on rebuilt local model pick button');

    // 2. Select cloud service
    const groqPick = list.querySelector('[data-speech-pick="cloud:groq"]');
    assert.ok(groqPick, 'expected cloud:groq pick button');
    groqPick.focus();
    groqPick.click();
    const rebuiltGroq = list.querySelector('[data-speech-pick="cloud:groq"]');
    assert.equal(rebuiltGroq.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltGroq, 'focus should stay on rebuilt cloud service pick button');

    // 3. Delete model refused -> focus remains on the delete button
    refuseDelete = true;
    const tinyDelete = list.querySelector('[data-speech-delete="tiny"]');
    assert.ok(tinyDelete, 'expected tiny delete button');
    tinyDelete.focus();
    tinyDelete.click();
    await until(() => app.doc.getElementById('speech-used').textContent === 'Model is in use', 'refusal message');
    const rebuiltDelete = list.querySelector('[data-speech-delete="tiny"]');
    assertSameEl(app.doc.activeElement, rebuiltDelete, 'focus should stay on .model__delete when deletion is refused');

    // 4. Delete model succeeds -> .model__delete disappears, focus moves to that model's .model__pick
    refuseDelete = false;
    rebuiltDelete.click();
    await until(() => !list.querySelector('[data-speech-delete="tiny"]'), 'tiny delete button removed');
    const tinyPickAfterDelete = list.querySelector('[data-speech-pick="local:tiny"]');
    assertSameEl(app.doc.activeElement, tinyPickAfterDelete, 'focus should move to local:tiny .model__pick after deletion');

    // 5. Re-render when focus is outside #speech-models must not steal focus
    const settingsClose = app.doc.getElementById('settings-close');
    settingsClose.focus();
    list.querySelector('[data-speech-pick="local:small"]').click();
    assertSameEl(app.doc.activeElement, settingsClose, 'showSpeechSettings() must not steal focus from outside #speech-models');
    await tick();
  } finally {
    app.restore();
  }
});

test('showClips() preserves focus across clip selection, closeCut(), Play button, and clip deletion', async () => {
  const tracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'First line.' },
      { start: 5000, end: 8000, text: 'Second line.' },
    ]),
  ];
  let clips = [
    { id: 101, name: 'Opening', start: 1000, end: 4000 },
    { id: 102, name: 'Finale', start: 5000, end: 8000 },
  ];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      video_clips: () => clips.map((c) => ({ ...c })),
      video_player_state: () => ({ start: 0, chapters: [], made: null, highlights: null, clips: clips.map((c) => ({ ...c })) }),
      remove_clip: ({ clip }) => {
        clips = clips.filter((c) => c.id !== clip);
        return clips.map((c) => ({ ...c }));
      },
    },
  });

  try {
    await openFromHome(app, 2);
    app.doc.getElementById('tab-clips').click();
    const list = app.doc.getElementById('player-clips');
    await until(() => list.children.length === 2, 'two clip rows');

    // 1. Clicking a clip button calls openCut() -> showClips() and keeps focus on rebuilt clip button
    const clip101 = list.querySelector('[data-clip="101"]');
    assert.ok(clip101, 'expected clip 101 button');
    clip101.focus();
    clip101.click();
    const rebuilt101 = list.querySelector('[data-clip="101"]');
    assert.ok(rebuilt101 && rebuilt101 !== clip101, 'clip 101 button should be rebuilt');
    assert.equal(rebuilt101.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuilt101, 'focus should remain on rebuilt clip button after openCut()');

    // 2. Pressing Escape while focused on the clip button calls closeCut() -> showClips() and keeps focus
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    const afterClose = list.querySelector('[data-clip="101"]');
    assert.equal(afterClose.getAttribute('aria-pressed'), 'false');
    assertSameEl(app.doc.activeElement, afterClose, 'focus should remain on clip button after closeCut()');

    // 3. Focus on clip Play button survives showClips() re-render
    const play102 = list.querySelector('[data-clip-play="102"]');
    assert.ok(play102, 'expected clip 102 Play button with data-clip-play');
    play102.focus();
    app.doc.getElementById('player-clips').querySelector('[data-clip="101"]').click(); // triggers showClips() without moving focus
    const rebuiltPlay102 = list.querySelector('[data-clip-play="102"]');
    assertSameEl(app.doc.activeElement, rebuiltPlay102, 'focus should remain on rebuilt clip Play button');

    // 4. Background showClips() must not steal focus when focus is outside #player-clips
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus();
    list.querySelector('[data-clip="102"]').click();
    assertSameEl(app.doc.activeElement, closeBtn, 'showClips() must not steal focus from outside #player-clips');

    // 5. Removing the focused last clip clamps focus to the previous sibling
    const clip102 = list.querySelector('[data-clip="102"]');
    clip102.focus();
    app.doc.getElementById('cut-remove').click();
    await until(() => list.children.length === 1, 'clip 102 removed');
    const remaining101 = list.querySelector('[data-clip="101"]');
    assertSameEl(app.doc.activeElement, remaining101, 'removing focused last clip should clamp focus to sibling');
    await tick();
  } finally {
    app.restore();
  }
});

test('chips() and showSources() preserve focus on toggle-on, toggle-off, and fallback when group hides', async () => {
  const tasks = [
    makeTask(1, { kind: 'video', site: 'youtube', title: 'YT Video' }),
    makeTask(2, { kind: 'picture', site: 'instagram', title: 'IG Photo' }),
  ];
  const app = await bootApp({ tasks });

  try {
    app.doc.getElementById('place-library').click();
    const kinds = app.doc.getElementById('narrow-kind');
    const sources = app.doc.getElementById('library-sources');
    await until(() => kinds.querySelectorAll('button').length === 2, 'two kind chips');
    await until(() => sources.querySelectorAll('button').length === 2, 'two source buttons');

    // 1. Kind chip toggle-on and toggle-off
    const videoChip = kinds.querySelector('[data-value="video"]');
    assert.ok(videoChip, 'expected video kind chip with data-value');
    videoChip.focus();
    videoChip.click();
    const videoPressed = kinds.querySelector('[data-value="video"]');
    assert.equal(videoPressed.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, videoPressed, 'focus should stay on video chip when toggled on');

    videoPressed.click();
    const videoUnpressed = kinds.querySelector('[data-value="video"]');
    assert.equal(videoUnpressed.getAttribute('aria-pressed'), 'false');
    assertSameEl(app.doc.activeElement, videoUnpressed, 'focus should stay on video chip when toggled off');

    // 2. Source filter toggle-on and toggle-off
    const ytBtn = sources.querySelector('[data-site="youtube"]');
    assert.ok(ytBtn, 'expected youtube source button with data-site');
    ytBtn.focus();
    ytBtn.click();
    const ytPressed = sources.querySelector('[data-site="youtube"]');
    assert.equal(ytPressed.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, ytPressed, 'focus should stay on youtube source button when toggled on');

    ytPressed.click();
    const ytUnpressed = sources.querySelector('[data-site="youtube"]');
    assert.equal(ytUnpressed.getAttribute('aria-pressed'), 'false');
    assertSameEl(app.doc.activeElement, ytUnpressed, 'focus should stay on youtube source button when toggled off');

    // 3. Re-render when focus is elsewhere must not steal focus
    const findInput = app.doc.getElementById('downloads-find');
    findInput.focus();
    kinds.querySelector('[data-value="picture"]').click();
    assertSameEl(app.doc.activeElement, findInput, 'chips() must not steal focus from #downloads-find');
    sources.querySelector('[data-site="instagram"]').click();
    assertSameEl(app.doc.activeElement, findInput, 'showSources() must not steal focus from #downloads-find');

    // 4. Unpressing a filter whose only item was removed hides the group and falls back predictably
    app.emit('download', { type: 'removed', id: 2 });
    await until(() => !kinds.hidden && !sources.hidden, 'selected filters stay shown while pressed');
    // Unpress kind filter -> only video remains -> #narrow-kind hides -> focus falls back to #downloads-find
    const picChip = kinds.querySelector('[data-value="picture"]');
    picChip.focus();
    picChip.click();
    assert.equal(kinds.hidden, true, '#narrow-kind should hide when fewer than two kinds remain');
    assertSameEl(app.doc.activeElement, findInput, 'chips() should fall back to #downloads-find when group hides');

    // Unpress source filter -> only youtube remains -> #side-sources hides -> focus falls back to #place-library
    const igBtn = sources.querySelector('[data-site="instagram"]');
    igBtn.focus();
    igBtn.click();
    assert.equal(sources.hidden, true, '#side-sources should hide when fewer than two sources remain');
    assertSameEl(app.doc.activeElement, app.doc.getElementById('place-library'), 'showSources() should fall back to #place-library when group hides');
    await tick();
  } finally {
    app.restore();
  }
});

test('the find box asks only about the downloads the view shows, again when the view changes', async () => {
  const tasks = [
    makeTask(1, { kind: 'video', site: 'youtube', title: 'Madison' }),
    makeTask(2, { kind: 'video', site: 'youtube', title: 'Medison', state: 'downloading' }),
  ];
  const app = await bootApp({ tasks });
  const asked = (cmd = 'find_downloads') => app.invokeCalls.filter((c) => c.cmd === cmd).map((c) => c.args.among);

  try {
    app.doc.getElementById('place-library').click();
    const box = app.doc.getElementById('downloads-find');
    box.value = 'medison';
    box.dispatchEvent(app.makeEvent('input'));
    await until(() => asked().length === 1, 'the names asked for');
    assert.equal(asked()[0], null, 'the list shows every download');
    await until(() => asked('search_lines').length === 1, 'the lines asked for');

    const views = app.doc.getElementById('downloads-view');
    views.querySelector('[data-view="grid"]').click();
    await until(() => asked().length === 2, 'the names asked for again in the grid');
    assert.deepEqual(asked()[1], [1], 'the grid holds only what is saved');
    assert.deepEqual(asked('search_lines'), [null, [1]], 'and so do the lines, by whose names they may be guessed at');

    // One saved meanwhile joins it
    app.emit('download', { type: 'changed', task: { ...tasks[1], state: 'completed' } });
    await until(() => asked().length === 3, 'the names asked for again once saved');
    assert.deepEqual([...asked()[2]].sort(), [1, 2]);
    await tick();
  } finally {
    app.restore();
  }
});

test('the lines are searched again when a download leaves the list or is renamed, keeping the focus on a line', async () => {
  const tasks = [makeTask(1, { title: 'Medison' }), makeTask(2, { title: 'Madison' })];
  const line = (start, text) => ({ id: 2, title: 'Madison', start, language: 'en', text, marks: [] });
  let hits = [line(1000, 'Madison one'), line(2000, 'Madison two')];
  const app = await bootApp({ tasks, invokeOverrides: { search_lines: () => ({ hits, total: hits.length, closest: true }) } });
  const asked = () => app.invokeCalls.filter((c) => c.cmd === 'search_lines').length;

  try {
    app.doc.getElementById('place-library').click();
    const box = app.doc.getElementById('downloads-find');
    box.value = 'medison';
    box.dispatchEvent(app.makeEvent('input'));
    const shown = () => app.doc.getElementById('downloads-lines').querySelectorAll('.lines__line');
    await until(() => shown().length === 2, 'the lines');
    const second = shown()[1];
    second.focus();

    // The lines nearest to the words depend on the names, so a name that changes asks for them again
    app.emit('download', { type: 'changed', task: { ...tasks[0], title: 'Another' } });
    await until(() => asked() === 2, 'the lines asked for again once renamed');
    await tick();
    assertSameEl(app.doc.activeElement, second, 'the same answer leaves the lines as they are');

    hits = [line(500, 'Madison before'), ...hits];
    app.emit('download', { type: 'removed', id: 1 });
    await until(() => shown().length === 3, 'the lines asked for again once removed');
    assertSameEl(app.doc.activeElement, shown()[2], 'the focus stays on its line');
  } finally {
    app.restore();
  }
});

test('showAi() moves focus to #ai-key (or #ai-service when hidden) after Remove it, and never steals focus', async () => {
  let aiState = {
    services: [
      { id: 'openai', name: 'OpenAI', key: true, local: false, keysAt: 'https://platform.openai.com/api-keys' },
      { id: 'ollama', name: 'Ollama', key: false, local: true, address: 'http://localhost:11434/v1' },
    ],
    settings: { service: 'openai', address: null, model: 'gpt-4o' },
    keys: ['openai'],
    running: [],
  };
  let refuseForget = false;
  let switchToLocalOnForget = false;

  const app = await bootApp({
    invokeOverrides: {
      ai_status: () => ({
        services: aiState.services.map((s) => ({ ...s })),
        settings: { ...aiState.settings },
        keys: [...aiState.keys],
        running: [...aiState.running],
      }),
      forget_ai_key: ({ service }) => {
        if (refuseForget) return Promise.reject('Could not remove key');
        aiState.keys = aiState.keys.filter((k) => k !== service);
        if (switchToLocalOnForget) aiState.settings.service = 'ollama';
        return null;
      },
      ai_models: () => [],
    },
  });

  try {
    app.doc.getElementById('settings-button').click();
    const aiKeyNote = app.doc.getElementById('ai-key-note');
    await until(() => aiKeyNote.querySelector('button')?.textContent === 'Remove it', 'Remove it button');

    // 1. Refused removal keeps focus on rebuilt Remove it button
    refuseForget = true;
    const removeBtn = aiKeyNote.querySelector('button');
    removeBtn.focus();
    removeBtn.click();
    await tick();
    const rebuiltRemove = aiKeyNote.querySelector('button');
    assert.equal(rebuiltRemove?.textContent, 'Remove it');
    assertSameEl(app.doc.activeElement, rebuiltRemove, 'focus should stay on Remove it when removal fails');

    // 2. Successful removal moves focus to #ai-key when #ai-key-box is visible
    refuseForget = false;
    rebuiltRemove.click();
    await until(() => aiKeyNote.querySelector('button')?.textContent !== 'Remove it', 'Remove it disappears');
    assertSameEl(app.doc.activeElement, app.doc.getElementById('ai-key'), 'focus should move to #ai-key after Remove it');

    // 3. When #ai-key-box becomes hidden on reload, focus falls back to #ai-service
    aiState.keys = ['openai'];
    // Re-open settings to trigger loadAi() with key present
    app.doc.getElementById('settings-close').click();
    app.doc.getElementById('settings-button').click();
    await until(() => aiKeyNote.querySelector('button')?.textContent === 'Remove it', 'Remove it restored');
    switchToLocalOnForget = true;
    const removeBtn2 = aiKeyNote.querySelector('button');
    removeBtn2.focus();
    assertSameEl(app.doc.activeElement, removeBtn2, 'removeBtn2 should be focused before click');
    removeBtn2.click();
    await until(() => app.doc.getElementById('ai-key-box').hidden === true, '#ai-key-box hides for local service');
    const aiServiceControl = app.doc.getElementById('ai-service-picker') ?? app.doc.getElementById('ai-service');
    assertSameEl(app.doc.activeElement, aiServiceControl, 'focus should fall back to #ai-service-picker when #ai-key-box hides');

    // 4. Background loadAi() while focus is elsewhere must not steal focus
    aiState.settings.service = 'openai';
    aiState.keys = ['openai'];
    const settingsClose = app.doc.getElementById('settings-close');
    settingsClose.focus();
    app.doc.getElementById('settings-close').click();
    app.doc.getElementById('settings-button').click();
    await until(() => aiKeyNote.querySelector('button')?.textContent === 'Remove it', 'Remove it re-rendered');
    assert.notEqual(app.doc.activeElement, app.doc.getElementById('ai-key'), 'showAi() must not steal focus when focus was outside #ai-key-note');
    await tick();
  } finally {
    app.restore();
  }
});

test('viewer and player dialogs reference active titles via aria-labelledby with Pictures/Player fallbacks', async () => {
  const app = await bootApp({
    tasks: [
      makeTask(1, { kind: 'picture', title: 'Sunset over bay', fileName: 'sunset.jpg', site: 'instagram', group: 'post-1' }),
      makeTask(2, { kind: 'picture', title: '', fileName: '', site: 'instagram', group: 'post-1' }),
      makeTask(3, { kind: 'video', title: 'Demo talk', fileName: 'demo.mp4', site: 'youtube' }),
      makeTask(4, { kind: 'video', title: '', fileName: '', site: 'youtube' }),
    ],
    invokeOverrides: {
      library_tiles: () => [{ title: 'Today', tiles: [{ key: 'post-1', name: 'Post 1', ids: [1, 2] }] }],
      download_sections: () => [{ title: 'Today', ids: [1, 2, 3, 4] }],
    },
  });

  try {
    assert.equal(app.doc.getElementById('viewer').getAttribute('aria-labelledby'), 'viewer-title');
    assert.equal(app.doc.getElementById('viewer').getAttribute('aria-label'), null);
    assert.equal(app.doc.getElementById('player').getAttribute('aria-labelledby'), 'player-title');
    assert.equal(app.doc.getElementById('player').getAttribute('aria-label'), null);

    // Open Library in Grid view and click the 2-picture post tile to open #viewer
    app.doc.getElementById('place-library').click();
    app.doc.querySelector('#downloads-view [data-view="grid"]').click();
    const grid = app.doc.getElementById('download-grid');
    await until(() => grid.querySelector('.tile'), 'the grid tile for the 2-picture post');
    grid.querySelector('.tile').click();
    assert.equal(app.doc.getElementById('viewer').hidden, false);
    assert.equal(app.doc.getElementById('viewer-title').textContent, 'Sunset over bay');

    // Step to unnamed picture -> falls back to 'Pictures'
    app.doc.getElementById('viewer-next').click();
    assert.equal(app.doc.getElementById('viewer-title').textContent, 'Pictures');
    app.doc.getElementById('viewer-close').click();
    assert.equal(app.doc.getElementById('viewer').hidden, true);

    // Switch to List view and open named/unnamed videos in player
    app.doc.querySelector('#downloads-view [data-view="list"]').click();
    const list = app.doc.getElementById('download-list');
    await until(() => list.querySelectorAll('.row').length === 4, 'library rows');

    const row3 = list.querySelector('[data-id="3"] .row__title');
    row3.click();
    assert.equal(app.doc.getElementById('player').hidden, false);
    assert.equal(app.doc.getElementById('player-title').textContent, 'Demo talk');
    app.doc.getElementById('player-close').click();

    const row4 = list.querySelector('[data-id="4"] .row__title');
    row4.click();
    assert.equal(app.doc.getElementById('player').hidden, false);
    assert.equal(app.doc.getElementById('player-title').textContent, 'Player');
    app.doc.getElementById('player-close').click();
    await tick();
  } finally {
    app.restore();
  }
});

test('#player-full syncs aria-pressed across click, F key, Escape, export, and closePlayer()', async () => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Clip demo', fileName: 'clip.mp4' })],
    invokeOverrides: {
      video_player_state: () => ({
        start: 0,
        chapters: [],
        made: null,
        highlights: null,
        clips: [{ id: 10, name: 'Intro', start: 0, end: 5000 }],
      }),
    },
  });

  try {
    await until(() => !app.doc.getElementById('home-hero').hidden, 'home hero');
    app.doc.getElementById('hero-play').click();
    await until(() => !app.doc.getElementById('player').hidden, 'player open');

    const fullBtn = app.doc.getElementById('player-full');
    const playerEl = app.doc.getElementById('player');
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');

    // 1. Button click toggles on and off
    fullBtn.click();
    assert.equal(playerEl.classList.contains('player--full'), true);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');
    fullBtn.click();
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');

    // 2. F key toggles on, Escape exits full window
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'f', target: app.doc.getElementById('player-video') }));
    assert.equal(playerEl.classList.contains('player--full'), true);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');

    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape', target: app.doc.getElementById('player-video') }));
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');

    // 3. Opening export exits full window and resets aria-pressed
    fullBtn.click();
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');
    await until(() => !app.doc.getElementById('player-export').hidden, 'export button visible');
    app.doc.getElementById('player-export').click();
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');
    app.doc.getElementById('export-close').click();

    // 4. Closing player while in full window resets aria-pressed to 'false'
    fullBtn.click();
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');
    app.doc.getElementById('player-close').click();
    assert.equal(playerEl.hidden, true);
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');
    await tick();
  } finally {
    app.restore();
  }
});

test('.player__line exposes aria-pressed across Shift+Click, Shift+Enter, Shift+Space, Clear, and single-line click', async () => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Lines demo', fileName: 'lines.mp4' })],
    tracks: [
      makeTrack('en', [
        { start: 0, end: 2000, text: 'First line' },
        { start: 2000, end: 4000, text: 'Second line' },
        { start: 4000, end: 6000, text: 'Third line' },
      ]),
    ],
  });

  try {
    await openFromHome(app, 3);
    const lines = () => [...app.doc.getElementById('player-lines').querySelectorAll('.player__line')];
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Single click sets anchor (no range picked yet)
    lines()[0].click();
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Shift+Click picks range 0..2
    lines()[2].dispatchEvent(app.makeEvent('click', { shiftKey: true }));
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['true', 'true', 'true']);

    // Clear resets all aria-pressed to 'false'
    app.doc.getElementById('player-pick-clear').click();
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Shift+Enter picks range 0..1
    lines()[0].click();
    lines()[1].dispatchEvent(app.makeEvent('keydown', { key: 'Enter', shiftKey: true }));
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['true', 'true', 'false']);

    // Single-line click clears range and resets aria-pressed
    lines()[2].click();
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Shift+Space picks range 1..2 (anchor is 2)
    lines()[1].dispatchEvent(app.makeEvent('keydown', { key: ' ', shiftKey: true }));
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'true', 'true']);
    await tick();
  } finally {
    app.restore();
  }
});

test('.row__title is disabled for non-completed downloads and stays enabled for completed downloads (including active subtitle generation)', async () => {
  const app = await bootApp({
    tasks: [
      makeTask(1, { state: 'queued', fileName: 'queued.mp4' }),
      makeTask(2, { state: 'downloading', fileName: 'downloading.mp4' }),
      makeTask(3, { state: 'paused', fileName: 'paused.mp4' }),
      makeTask(4, { state: 'failed', fileName: 'failed.mp4' }),
      makeTask(5, { state: 'completed', fileName: 'completed.mp4' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [1, 2, 3, 4, 5] }],
    },
  });

  try {
    const list = app.doc.getElementById('download-list');
    await until(() => list.querySelectorAll('.row').length === 5, 'five download rows');

    const titleBtn = (id) => list.querySelector(`[data-id="${id}"] .row__title`);
    assert.equal(titleBtn(1).disabled, true, 'queued row title should be disabled');
    assert.equal(titleBtn(2).disabled, true, 'downloading row title should be disabled');
    assert.equal(titleBtn(3).disabled, true, 'paused row title should be disabled');
    assert.equal(titleBtn(4).disabled, true, 'failed row title should be disabled');
    assert.equal(titleBtn(5).disabled, false, 'completed row title should be enabled');

    // Completed download running background subtitle generation sets row.dataset.state = 'downloading'
    // while task.state stays 'completed': .row__title must remain enabled.
    app.emit('speech', { id: 5, state: 'listening', percent: 40 });
    await until(() => list.querySelector('[data-id="5"]').dataset.state === 'downloading', 'subtitle stage active');
    assert.equal(titleBtn(5).disabled, false, 'completed row title must stay enabled during subtitle generation');

    // Transitioning a downloading row to completed enables its title button.
    app.emit('download', {
      type: 'changed',
      task: makeTask(2, { state: 'completed', fileName: 'downloading.mp4' }),
    });
    await until(() => list.querySelector('[data-id="2"]').dataset.state === 'completed', 'row 2 completed');
    assert.equal(titleBtn(2).disabled, false, 'row title should enable when download completes');
    await tick();
  } finally {
    app.restore();
  }
});

test('clip Play buttons expose per-clip aria-label for named and unnamed clips', async () => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Clips demo', fileName: 'clips.mp4' })],
    invokeOverrides: {
      video_player_state: () => ({
        start: 0,
        chapters: [],
        made: null,
        highlights: null,
        clips: [
          { id: 11, name: 'Best moment', start: 5000, end: 15000 },
          { id: 12, name: '', start: 20000, end: 35000 },
        ],
      }),
    },
  });

  try {
    await until(() => !app.doc.getElementById('home-hero').hidden, 'home hero');
    app.doc.getElementById('hero-clip').click();
    const clipsList = app.doc.getElementById('player-clips');
    await until(() => clipsList.children.length === 2, 'two clips rendered');

    const play1 = clipsList.querySelector('[data-clip-play="11"]');
    const play2 = clipsList.querySelector('[data-clip-play="12"]');
    assert.equal(play1.textContent, 'Play');
    assert.equal(play1.getAttribute('aria-label'), 'Play clip “Best moment”');
    assert.equal(play2.textContent, 'Play');
    assert.equal(play2.getAttribute('aria-label'), 'Play clip 0:20 to 0:35');
    await tick();
  } finally {
    app.restore();
  }
});

test('#find-files keeps focus on #address from Home and browsing, and ignores stale empty queries', async () => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      recognise_link: ({ text }) => ({ kind: 'search', query: text }),
      open_page: ({ text }) => `https://${text}`,
      go_home: () => null,
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app.doc.getElementById('address');
    const offer = app.doc.getElementById('find-files');
    const filesBox = app.doc.getElementById('files');

    // 1. Entry path: Home -> type words -> focus & click #find-files
    address.value = 'moon landing';
    address.dispatchEvent(app.makeEvent('input'));
    assert.equal(offer.hidden, false, '#find-files should appear for words on Home');
    offer.focus();
    assertSameEl(app.doc.activeElement, offer, '#find-files should be focused before activation');
    offer.click();
    assert.equal(offer.hidden, true, '#find-files should hide after activation');
    assert.equal(filesBox.hidden, false, '#files should open on Home');
    assertSameEl(app.doc.activeElement, address, 'activating #find-files on Home must keep focus on #address');
    assert.ok(
      app.invokeCalls.some((c) => c.cmd === 'find_files' && c.args.query.words === 'moon landing'),
      'find_files should be invoked for "moon landing"',
    );

    // Close #files before testing browsing mode
    filesBox.querySelector('.files__close').click();
    assert.equal(filesBox.hidden, true);

    // 2. Entry path: Browsing -> type words -> focus & click #find-files
    address.value = 'example.com';
    app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
    await until(() => app.doc.body.classList.contains('browsing'), 'browsing mode');

    address.focus();
    address.value = 'apollo 11';
    address.dispatchEvent(app.makeEvent('input'));
    assert.equal(offer.hidden, false, '#find-files should appear while browsing');
    offer.focus();
    offer.click();
    assert.equal(offer.hidden, true, '#find-files should hide after activation from browsing');
    assert.equal(filesBox.hidden, false, '#files should open after leaving browsing');
    assertSameEl(app.doc.activeElement, address, 'activating #find-files while browsing must keep focus on #address');
    assert.ok(
      app.invokeCalls.some((c) => c.cmd === 'find_files' && c.args.query.words === 'apollo 11'),
      'find_files should be invoked for "apollo 11"',
    );

    // 3. Stale activation with empty query must not call find_files('') and must keep focus on #address
    filesBox.querySelector('.files__close').click();
    const callsBefore = app.invokeCalls.filter((c) => c.cmd === 'find_files').length;
    offer.hidden = false;
    address.value = '   ';
    offer.focus();
    offer.click();
    assert.equal(offer.hidden, true, 'stale #find-files chip should hide when query is empty');
    assertSameEl(app.doc.activeElement, address, 'stale #find-files activation must return focus to #address');
    assert.equal(
      app.invokeCalls.filter((c) => c.cmd === 'find_files').length,
      callsBefore,
      'stale empty activation must not invoke find_files',
    );
    await tick();
  } finally {
    app.restore();
  }
});

test('Try again transfers focus to first result action when partial results exist, or .files__close when none do', async () => {
  let mode = 'partial';
  const app = await bootApp({
    invokeOverrides: {
      find_files: ({ place }) => {
        if (mode === 'partial') {
          if (place === 'archive') {
            return [{ name: 'moon.mp4', url: 'https://archive.org/moon.mp4', score: 100, link: false, host: 'archive.org', kind: 'video' }];
          }
          if (place === 'eyedex') return Promise.reject('network');
          return [];
        }
        return Promise.reject('network');
      },
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app.doc.getElementById('address');
    const offer = app.doc.getElementById('find-files');
    const filesBox = app.doc.getElementById('files');
    const failed = filesBox.querySelector('.files__failed');
    const foundList = filesBox.querySelector('.files__found');
    const closeBtn = filesBox.querySelector('.files__close');

    // 1. With partial results: Try again moves focus to first action in .files__found before .files__failed hides
    address.value = 'moon';
    address.dispatchEvent(app.makeEvent('input'));
    offer.click();
    await until(() => !failed.hidden && foundList.querySelectorAll('li').length === 1, 'partial results and failed notice');

    const tryAgainBtn = failed.querySelector('button');
    assert.ok(tryAgainBtn, 'expected Try again button inside .files__failed');
    const firstResultAction = foundList.querySelector('.found__action button');
    assert.ok(firstResultAction, 'expected action button in .files__found');

    tryAgainBtn.focus();
    assertSameEl(app.doc.activeElement, tryAgainBtn, 'Try again should be focused');
    tryAgainBtn.click();
    assert.equal(failed.hidden, true, '.files__failed should hide on Try again');
    assertSameEl(app.doc.activeElement, firstResultAction, 'Try again with partial results must focus first result action');

    // 2. Without any results: Try again moves focus to .files__close before .files__failed hides
    closeBtn.click();
    mode = 'all-failed';
    address.value = 'nothing';
    address.dispatchEvent(app.makeEvent('input'));
    offer.click();
    await until(() => !failed.hidden && foundList.children.length === 0, 'all-failed state with empty results');

    tryAgainBtn.focus();
    assertSameEl(app.doc.activeElement, tryAgainBtn, 'Try again should be focused before empty retry');
    tryAgainBtn.click();
    assert.equal(failed.hidden, true, '.files__failed should hide on empty Try again');
    assertSameEl(app.doc.activeElement, closeBtn, 'Try again without results must fall back to .files__close');
    await tick();
  } finally {
    app.restore();
  }
});

test('drawSites() preserves focus across async read_sites on suggested plugin and Remove buttons without stealing focus', async () => {
  const siteA = 'https://alpha.example/';
  const siteB = 'https://beta.example/';
  const reads = [];
  const app2 = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: ({ sites }) => new Promise((resolve) => {
        reads.push({ sites, resolve });
      }),
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app2.doc.getElementById('address');
    const offer = app2.doc.getElementById('find-files');
    const filesBox = app2.doc.getElementById('files');
    const manage = filesBox.querySelector('.files__manage');
    const sitesPanel = app2.doc.getElementById('files-sites');
    const mineField = sitesPanel.querySelector('input');
    const mineAdd = sitesPanel.querySelector('button[type="submit"]');
    const suggestedBox = sitesPanel.querySelector('.files__suggested');
    const mineList = sitesPanel.querySelector('ul');
    const closeBtn = filesBox.querySelector('.files__close');

    // Open Find files and Your sites, add two normal sites
    address.value = 'archive';
    address.dispatchEvent(app2.makeEvent('input'));
    offer.click();
    manage.click();
    assert.equal(reads.length, 1);
    reads.shift().resolve([]);
    await tick();

    for (const s of [siteA, siteB]) {
      mineField.value = s;
      mineAdd.click();
    }
    while (reads.length) reads.shift().resolve([]);
    await tick();
    assert.equal(mineList.querySelectorAll('button[data-remove-site]').length, 2, 'two site Remove buttons with data-remove-site');

    // 1. Async read_sites completion while focused on Suggested plugin button restores focus to rebuilt button
    manage.click(); // close
    manage.click(); // reopen -> triggers read_sites
    assert.equal(reads.length, 1);
    const suggestedBefore = suggestedBox.querySelector('button[data-suggested-site]');
    assert.ok(suggestedBefore, 'expected suggested plugin button with data-suggested-site');
    const suggestedAddr = suggestedBefore.dataset.suggestedSite;
    suggestedBefore.focus();
    assertSameEl(app2.doc.activeElement, suggestedBefore, 'suggested plugin button should be focused');

    reads.shift().resolve([
      { address: siteA, count: 12, whole: true, plugin: false, problem: null },
      { address: siteB, count: 34, whole: true, plugin: false, problem: null },
    ]);
    await tick();

    const suggestedAfter = [...suggestedBox.querySelectorAll('button[data-suggested-site]')].find(
      (b) => b.dataset.suggestedSite === suggestedAddr,
    );
    assert.ok(suggestedAfter && suggestedAfter !== suggestedBefore, 'suggested plugin button should be rebuilt');
    assertSameEl(app2.doc.activeElement, suggestedAfter, 'focus must stay on rebuilt suggested plugin button');

    // 2. Async read_sites completion while focused on a site Remove button restores focus to rebuilt Remove button
    manage.click(); // close
    manage.click(); // reopen -> triggers read_sites
    assert.equal(reads.length, 1);
    const removeBefore = [...mineList.querySelectorAll('button[data-remove-site]')].find(
      (b) => b.dataset.removeSite === siteB,
    );
    assert.ok(removeBefore, 'expected Remove button for siteB');
    removeBefore.focus();
    assertSameEl(app2.doc.activeElement, removeBefore, 'siteB Remove button should be focused');

    reads.shift().resolve([
      { address: siteA, count: 15, whole: true, plugin: false, problem: null },
      { address: siteB, count: 40, whole: true, plugin: false, problem: null },
    ]);
    await tick();

    const removeAfter = [...mineList.querySelectorAll('button[data-remove-site]')].find(
      (b) => b.dataset.removeSite === siteB,
    );
    assert.ok(removeAfter && removeAfter !== removeBefore, 'siteB Remove button should be rebuilt');
    assertSameEl(app2.doc.activeElement, removeAfter, 'focus must stay on rebuilt siteB Remove button');

    // 3. Async read_sites completion while focused on mineField must NOT steal focus
    manage.click(); // close
    manage.click(); // reopen -> focuses mineField and triggers read_sites
    assert.equal(reads.length, 1);
    assertSameEl(app2.doc.activeElement, mineField, 'mineField should be focused');
    reads.shift().resolve([]);
    await tick();
    assertSameEl(app2.doc.activeElement, mineField, 'drawSites() must not steal focus from mineField');

    // 4. Async read_sites completion while focused outside #files-sites must NOT steal focus
    manage.click(); // close
    manage.click(); // reopen -> triggers read_sites
    assert.equal(reads.length, 1);
    closeBtn.focus();
    assertSameEl(app2.doc.activeElement, closeBtn, '.files__close should be focused');
    reads.shift().resolve([]);
    await tick();
    assertSameEl(app2.doc.activeElement, closeBtn, 'drawSites() must not steal focus from outside #files-sites');
  } finally {
    app2.restore();
  }
});

test('suggested plugin shows warning, moves focus to Add, confirms via Add or re-activation, and clears pending state on edit', async () => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: ({ sites }) => sites.map((address) => ({ address, count: 0, whole: true, plugin: true, problem: null })),
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app.doc.getElementById('address');
    const offer = app.doc.getElementById('find-files');
    const filesBox = app.doc.getElementById('files');
    const manage = filesBox.querySelector('.files__manage');
    const sitesPanel = app.doc.getElementById('files-sites');
    const mineField = sitesPanel.querySelector('input');
    const mineAdd = sitesPanel.querySelector('button[type="submit"]');
    const mineWrong = sitesPanel.querySelector('.files__site-wrong');
    const suggestedBox = sitesPanel.querySelector('.files__suggested');
    const mineList = sitesPanel.querySelector('ul');

    address.value = 'ubuntu';
    address.dispatchEvent(app.makeEvent('input'));
    offer.click();
    manage.click();
    await tick();

    // 1. Confirm via Add button (keyboard two-step flow)
    const suggestedBtn = suggestedBox.querySelector('button[data-suggested-site]');
    assert.ok(suggestedBtn, 'expected suggested plugin button');
    const pluginUrl = suggestedBtn.dataset.suggestedSite;

    suggestedBtn.focus();
    suggestedBtn.click();
    assert.match(mineWrong.textContent, /search plugin/i, 'first activation must show PLUGIN_WARNING');
    assert.equal(mineList.children.length, 0, 'plugin must not be added before confirmation');
    assertSameEl(app.doc.activeElement, mineAdd, 'PLUGIN_WARNING must move focus to the Add button');

    mineAdd.click();
    await tick();
    assert.equal(mineWrong.textContent, '', 'warning should clear after confirmation');
    assert.equal(mineList.querySelectorAll('button[data-remove-site]').length, 1, 'plugin should be added on second submit via Add');
    assert.equal(suggestedBox.children.length, 0, 'added suggested plugin should leave .files__suggested');

    // 2. Confirm via re-activating the same suggested plugin button (no reset loop)
    mineList.querySelector('button[data-remove-site]').click();
    await tick();
    assert.equal(mineList.children.length, 0);

    const suggestedBtn2 = suggestedBox.querySelector('button[data-suggested-site]');
    assert.ok(suggestedBtn2, 'suggested plugin should reappear after removal');
    suggestedBtn2.focus();
    suggestedBtn2.click();
    assert.match(mineWrong.textContent, /search plugin/i, 'warning must show on first activation');
    assert.equal(mineList.children.length, 0, 'plugin must not be added on first activation');
    assertSameEl(app.doc.activeElement, mineAdd, 'focus should move to Add');

    // Re-activating the same suggested plugin button directly confirms instead of resetting into a loop
    suggestedBtn2.focus();
    suggestedBtn2.click();
    await tick();
    assert.equal(mineList.querySelectorAll('button[data-remove-site]').length, 1, 're-activating same suggested plugin must confirm and add');
    assert.notEqual(app.doc.activeElement, app.doc.body, 'focus must not drop to document.body when suggested button disappears');

    // 3. Editing mineField clears pending confirmation so warning must be shown again before adding
    mineList.querySelector('button[data-remove-site]').click();
    await tick();
    suggestedBox.querySelector('button[data-suggested-site]').click();
    assert.match(mineWrong.textContent, /search plugin/i);
    assert.equal(mineList.children.length, 0);

    // Edit mineField -> clears warning & pending state
    mineField.value = `${pluginUrl} `;
    mineField.dispatchEvent(app.makeEvent('input'));
    assert.equal(mineWrong.textContent, '', 'editing mineField must clear warning');

    // Submitting again must show warning again rather than silently adding
    mineField.value = pluginUrl;
    mineAdd.click();
    assert.match(mineWrong.textContent, /search plugin/i, 'warning must be shown again after mineField was edited');
    assert.equal(mineList.children.length, 0, 'plugin must not be added without fresh confirmation after edit');
    assertSameEl(app.doc.activeElement, mineAdd, 'focus should move to Add on re-warn');
    await tick();
  } finally {
    app.restore();
  }
});

test('a double-click or a held Enter on a suggested plugin only shows the warning', async () => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: ({ sites }) => sites.map((address) => ({ address, count: 0, whole: true, plugin: true, problem: null })),
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app.doc.getElementById('address');
    const sitesPanel = app.doc.getElementById('files-sites');
    const suggestedBox = sitesPanel.querySelector('.files__suggested');
    const mineAdd = sitesPanel.querySelector('button[type="submit"]');
    const mineList = sitesPanel.querySelector('ul');

    address.value = 'ubuntu';
    address.dispatchEvent(app.makeEvent('input'));
    app.doc.getElementById('find-files').click();
    app.doc.getElementById('files').querySelector('.files__manage').click();
    await tick();

    const suggested = suggestedBox.querySelector('button[data-suggested-site]');
    suggested.dispatchEvent(app.makeEvent('click', { detail: 1 }));
    suggested.dispatchEvent(app.makeEvent('click', { detail: 2 }));
    await tick();
    assert.match(sitesPanel.querySelector('.files__site-wrong').textContent, /search plugin/i, 'the warning stays');
    assert.equal(mineList.children.length, 0, 'a double-click must not add the plugin');

    // The browser presses the focused button on each Enter it is not told to leave alone
    assertSameEl(app.doc.activeElement, mineAdd, 'the warning moves focus to Add');
    const held = app.makeEvent('keydown', { key: 'Enter', repeat: true });
    mineAdd.dispatchEvent(held);
    assert.ok(held.defaultPrevented, 'a held Enter must not press Add');
    const fresh = app.makeEvent('keydown', { key: 'Enter', repeat: false });
    mineAdd.dispatchEvent(fresh);
    assert.ok(!fresh.defaultPrevented, 'a fresh Enter still presses Add');

    // A separate click afterwards is an answer
    suggested.dispatchEvent(app.makeEvent('click', { detail: 1 }));
    await tick();
    assert.equal(mineList.children.length, 1, 'a second, separate press adds the plugin');
  } finally {
    app.restore();
  }
});

test('Escape follows inner-to-outer order: Library, #files-sites, #files, then #address reset hiding #find-files', async () => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: () => [],
      recognise_link: ({ text }) => ({ kind: 'search', query: text }),
      open_page: ({ text }) => `https://${text}`,
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app.doc.getElementById('address');
    const offer = app.doc.getElementById('find-files');
    const filesBox = app.doc.getElementById('files');
    const manage = filesBox.querySelector('.files__manage');
    const sitesPanel = app.doc.getElementById('files-sites');
    const mineField = sitesPanel.querySelector('input');

    // Open Find files and Your sites on Home
    address.value = 'moon landing';
    address.dispatchEvent(app.makeEvent('input'));
    offer.click();
    manage.click();
    await tick();
    assert.equal(filesBox.hidden, false);
    assert.equal(sitesPanel.hidden, false);
    assert.equal(manage.getAttribute('aria-expanded'), 'true');
    assertSameEl(app.doc.activeElement, mineField);

    // 0. If Library is open over Find files, Escape closes Library first
    app.doc.getElementById('place-library').click();
    assert.equal(app.doc.body.classList.contains('showing-downloads'), true);
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(app.doc.body.classList.contains('showing-downloads'), false, 'Escape should close Library first');
    assert.equal(sitesPanel.hidden, false, '#files-sites should remain open after closing Library');
    assert.equal(filesBox.hidden, false, '#files should remain open after closing Library');

    // 1. Next Escape closes #files-sites and returns focus to .files__manage
    mineField.focus();
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(sitesPanel.hidden, true, 'Escape should close #files-sites before #files');
    assert.equal(manage.getAttribute('aria-expanded'), 'false', 'closing #files-sites should set aria-expanded="false"');
    assert.equal(filesBox.hidden, false, '#files should stay open when #files-sites closes');
    assertSameEl(app.doc.activeElement, manage, 'closing #files-sites must return focus to .files__manage');

    // 2. Next Escape closes #files and returns focus to #address
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(filesBox.hidden, true, 'second Escape should close #files');
    assertSameEl(app.doc.activeElement, address, 'closing #files must return focus to #address');
    assert.ok(app.invokeCalls.some((c) => c.cmd === 'stop_finding_files'), 'closing #files should invoke stop_finding_files');

    // 3. Escape in #address on Home clears value and hides #find-files
    address.focus();
    address.value = 'stale words';
    address.dispatchEvent(app.makeEvent('input'));
    assert.equal(offer.hidden, false, '#find-files should show for typed words');
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(address.value, '', 'Escape in #address on Home should clear value');
    assert.equal(offer.hidden, true, 'Escape in #address on Home must hide #find-files');

    // 4. Escape in #address while browsing restores pageUrl, hides #find-files, and blurs #address
    address.value = 'example.com/article';
    app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
    await until(() => app.doc.body.classList.contains('browsing'), 'browsing mode active');

    address.focus();
    address.value = 'browsing words';
    address.dispatchEvent(app.makeEvent('input'));
    assert.equal(offer.hidden, false, '#find-files should show while editing address in browsing mode');
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(address.value, 'https://example.com/article', 'Escape while browsing should restore pageUrl');
    assert.equal(offer.hidden, true, 'Escape while browsing must hide #find-files');
    assert.notEqual(app.doc.activeElement, address, 'Escape while browsing should blur #address');
    await tick();
  } finally {
    app.restore();
  }
});

test('Escape in #address over a page opened from Find files restores its address and keeps the hidden search', async () => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: () => [],
      recognise_link: ({ text }) => ({ kind: 'search', query: text }),
      open_page: ({ text }) => `https://${text}`,
      stop_finding_files: () => null,
    },
  });

  try {
    const address = app.doc.getElementById('address');
    const filesBox = app.doc.getElementById('files');
    const sitesPanel = app.doc.getElementById('files-sites');

    for (const sitesOpen of [false, true]) {
      address.value = 'moon landing';
      address.dispatchEvent(app.makeEvent('input'));
      app.doc.getElementById('find-files').click();
      if (sitesOpen) filesBox.querySelector('.files__manage').click();
      await tick();

      address.value = 'example.com/article';
      app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
      await until(() => app.doc.body.classList.contains('browsing'), 'browsing mode active');
      const stops = app.invokeCalls.filter((c) => c.cmd === 'stop_finding_files').length;

      address.focus();
      address.value = 'other words';
      address.dispatchEvent(app.makeEvent('input'));
      app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));

      assert.equal(address.value, 'https://example.com/article', "Escape should put the page's address back");
      assert.notEqual(app.doc.activeElement, address, 'Escape should leave #address');
      assert.equal(filesBox.hidden, false, 'the search waiting on Home should be kept');
      assert.equal(sitesPanel.hidden, !sitesOpen, 'Your sites should be left as it was');
      assert.equal(app.invokeCalls.filter((c) => c.cmd === 'stop_finding_files').length, stops, 'the search should not be stopped');
    }
    await tick();
  } finally {
    app.restore();
  }
});

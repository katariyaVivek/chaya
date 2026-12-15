// Single-key player shortcuts preference and gating (ui/shortcuts.js). Run with: node --test test/shortcuts.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  DEFAULT_APPEARANCE,
  normalizeShortcuts,
  parseAppearance,
  allowSingleKeyShortcut,
  playerShortcutLabels,
} from '../ui/shortcuts.js';

const html = readFileSync(new URL('../ui/index.html', import.meta.url), 'utf8');

test('shortcuts default to on when storage is missing, partial, or malformed', () => {
  assert.deepEqual(parseAppearance(null), DEFAULT_APPEARANCE);
  assert.deepEqual(parseAppearance(''), DEFAULT_APPEARANCE);
  assert.deepEqual(parseAppearance('{not valid json'), DEFAULT_APPEARANCE);
  assert.deepEqual(parseAppearance('null'), DEFAULT_APPEARANCE);
  assert.deepEqual(parseAppearance('["off"]'), DEFAULT_APPEARANCE);
  assert.deepEqual(parseAppearance('{"theme":"night","motion":"reduce"}'), {
    theme: 'night',
    motion: 'reduce',
    shortcuts: 'on',
  });
  assert.deepEqual(parseAppearance('{"theme":"day","shortcuts":"disabled"}'), {
    theme: 'day',
    motion: 'system',
    shortcuts: 'on',
  });
  assert.equal(normalizeShortcuts(undefined), 'on');
  assert.equal(normalizeShortcuts(false), 'on');
  assert.equal(normalizeShortcuts('off'), 'off');
  assert.equal(normalizeShortcuts('on'), 'on');
});

test('stored shortcuts off and on preferences are preserved', () => {
  assert.deepEqual(parseAppearance('{"theme":"night","motion":"system","shortcuts":"off"}'), {
    theme: 'night',
    motion: 'system',
    shortcuts: 'off',
  });
  assert.deepEqual(parseAppearance('{"theme":"day","shortcuts":"on"}'), {
    theme: 'day',
    motion: 'system',
    shortcuts: 'on',
  });
});

test('single-key player shortcuts are allowed when on and suppressed when off', () => {
  for (const key of ['f', 'F', 'm', 'M', 'c', 'C', 'i', 'I', 'o', 'O', '<', '>']) {
    assert.equal(allowSingleKeyShortcut({ key }, 'on'), true, `${key} should work when shortcuts are on`);
    assert.equal(allowSingleKeyShortcut({ key }, 'off'), false, `${key} should be suppressed when shortcuts are off`);
  }
  // Shift+I / Shift+O set exact clip edges and Shift+< / Shift+> step speed when single-key shortcuts are on.
  assert.equal(allowSingleKeyShortcut({ key: 'I', shiftKey: true }, 'on'), true);
  assert.equal(allowSingleKeyShortcut({ key: 'O', shiftKey: true }, 'off'), false);
  assert.equal(allowSingleKeyShortcut({ key: '<', shiftKey: true }, 'on'), true);
  assert.equal(allowSingleKeyShortcut({ key: '>', shiftKey: true }, 'off'), false);
});

test('modified shortcuts and non-character keys are not treated as single-key shortcuts', () => {
  const preserved = [
    { key: 'b', ctrlKey: true },
    { key: 'e', ctrlKey: true },
    { key: 'f', ctrlKey: true },
    { key: 'm', altKey: true },
    { key: 'c', metaKey: true },
    { key: 'Escape' },
    { key: 'Enter' },
    { key: ' ' },
    { key: 'ArrowLeft' },
    { key: 'ArrowRight' },
    { key: 'ArrowLeft', ctrlKey: true },
    { key: 'ArrowRight', ctrlKey: true },
  ];
  for (const event of preserved) {
    assert.equal(allowSingleKeyShortcut(event, 'on'), false);
    assert.equal(allowSingleKeyShortcut(event, 'off'), false);
  }
});

test('player control labels include key hints when shortcuts are on and omit them when off', () => {
  const onUnmuted = playerShortcutLabels('on', false);
  assert.deepEqual(onUnmuted.mute, { label: 'Mute (M)', title: 'Mute (M)' });
  assert.deepEqual(onUnmuted.cc, { label: 'CC: Subtitles on the picture (C)', title: 'Subtitles on the picture (C)' });
  assert.deepEqual(onUnmuted.full, { label: 'Full window (F)', title: 'Full window (F)' });
  assert.deepEqual(onUnmuted.speed, { title: 'Speed (< / >)' });
  assert.deepEqual(onUnmuted.cutStart, {
    label: 'Clip start (I)',
    title: 'Clip start: drag, or press I at the playhead',
  });
  assert.deepEqual(onUnmuted.cutEnd, {
    label: 'Clip end (O)',
    title: 'Clip end: drag, or press O at the playhead',
  });

  const onMuted = playerShortcutLabels('on', true);
  assert.deepEqual(onMuted.mute, { label: 'Sound on (M)', title: 'Sound on (M)' });

  const offUnmuted = playerShortcutLabels('off', false);
  assert.deepEqual(offUnmuted.mute, { label: 'Mute', title: 'Mute' });
  assert.deepEqual(offUnmuted.cc, { label: 'CC: Subtitles on the picture', title: 'Subtitles on the picture' });
  assert.deepEqual(offUnmuted.full, { label: 'Full window', title: 'Full window' });
  assert.deepEqual(offUnmuted.speed, { title: 'Speed' });
  assert.deepEqual(offUnmuted.cutStart, { label: 'Clip start', title: 'Clip start: drag' });
  assert.deepEqual(offUnmuted.cutEnd, { label: 'Clip end', title: 'Clip end: drag' });

  const offMuted = playerShortcutLabels('off', true);
  assert.deepEqual(offMuted.mute, { label: 'Sound on', title: 'Sound on' });
});

test('Settings panel includes Single-key shortcuts toggle under Look with On and Off choices', () => {
  const lookStart = html.indexOf('id="settings-look"');
  const speechStart = html.indexOf('id="settings-speech"');
  assert.ok(lookStart !== -1 && speechStart > lookStart);
  const lookSection = html.slice(lookStart, speechStart);
  assert.match(lookSection, /id="settings-shortcuts-label">Single-key shortcuts</);
  assert.match(lookSection, /class="seg" role="group" aria-labelledby="settings-shortcuts-label"/);
  assert.match(lookSection, /data-shortcuts-choice="on">On</);
  assert.match(lookSection, /data-shortcuts-choice="off">Off</);
});

test('the names the window starts with are the ones the setting gives with shortcuts on, so neither undoes the other', () => {
  const on = playerShortcutLabels('on', false);
  for (const [id, key] of [['player-mute', 'mute'], ['player-cc', 'cc'], ['player-full', 'full'], ['cut-start', 'cutStart'], ['cut-end', 'cutEnd']]) {
    const tag = html.match(new RegExp(`<[a-z]+[^>]*id="${id}"[^>]*>`))[0];
    assert.equal(tag.match(/aria-label="([^"]*)"/)[1], on[key].label, `${id} aria-label`);
    assert.equal(tag.match(/title="([^"]*)"/)[1], on[key].title, `${id} title`);
  }
});

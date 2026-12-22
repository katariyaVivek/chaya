// Live-region semantics in ui/index.html and pure Player keyboard helpers (ui/player-keys.js).
// Run with: node --test test/player-keys.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { SEEK_STEP, SEEK_PAGE_STEP, seekKey, tabKey } from '../ui/player-keys.js';

const html = readFileSync(new URL('../ui/index.html', import.meta.url), 'utf8');
const mainJsPath = fileURLToPath(new URL('../ui/main.js', import.meta.url));
const mainJs = readFileSync(mainJsPath, 'utf8');

function tagById(id) {
  const match = html.match(new RegExp(`<([a-z0-9-]+)[^>]*\\bid="${id}"[^>]*>`, 'i'));
  assert.ok(match, `expected element #${id} in ui/index.html`);
  return match[0];
}

test('the seven dynamic status and error elements carry live-region attributes', () => {
  const problem = tagById('player-problem');
  assert.match(problem, /\brole="alert"/, '#player-problem should announce playback failures assertively');

  for (const id of ['cut-sound-note', 'player-find-note', 'player-clips-head', 'player-delete-note', 'downloads-none']) {
    const tag = tagById(id);
    assert.match(
      tag,
      /\b(role="status"|aria-live="polite")/,
      `#${id} should carry role="status" or aria-live="polite"`,
    );
  }

  const linesHead = html.match(/<h2[^>]*\bid="lines-head"[^>]*>[\s\S]*?<\/h2>/);
  assert.ok(linesHead, 'expected #lines-head in ui/index.html');
  const summaryTag = linesHead[0].match(/<span[^>]*class="lines__summary"[^>]*>/);
  assert.ok(summaryTag, 'expected .lines__summary inside #lines-head');
  assert.match(summaryTag[0], /\b(role="status"|aria-live="polite")/, '.lines__summary should be a polite live region');
  assert.match(summaryTag[0], /\baria-atomic="true"/, '.lines__summary should set aria-atomic="true"');
});

test('seekKey maps arrow, page, Home, and End keys to clamped target times', () => {
  // 2-minute video: 10% is 12 s, so PageUp / PageDown use the 30 s floor.
  assert.equal(seekKey(40, 120, 'ArrowLeft'), 40 - SEEK_STEP);
  assert.equal(seekKey(40, 120, 'ArrowDown'), 40 - SEEK_STEP);
  assert.equal(seekKey(40, 120, 'ArrowRight'), 40 + SEEK_STEP);
  assert.equal(seekKey(40, 120, 'ArrowUp'), 40 + SEEK_STEP);
  assert.equal(seekKey(40, 120, 'PageDown'), 40 - SEEK_PAGE_STEP);
  assert.equal(seekKey(40, 120, 'PageUp'), 40 + SEEK_PAGE_STEP);
  assert.equal(seekKey(40, 120, 'Home'), 0);
  assert.equal(seekKey(40, 120, 'End'), 120);

  // 10-minute video: 10% is 60 s (> 30 s), so PageUp / PageDown step by 60 s.
  assert.equal(seekKey(200, 600, 'PageDown'), 140);
  assert.equal(seekKey(200, 600, 'PageUp'), 260);
});

test('seekKey clamps at boundaries and handles unknown or zero duration safely', () => {
  assert.equal(seekKey(2, 120, 'ArrowLeft'), 0);
  assert.equal(seekKey(10, 120, 'PageDown'), 0);
  assert.equal(seekKey(118, 120, 'ArrowRight'), 120);
  assert.equal(seekKey(100, 120, 'PageUp'), 120);

  // Zero duration
  assert.equal(seekKey(0, 0, 'Home'), 0);
  assert.equal(seekKey(0, 0, 'End'), 0);

  // Unknown (NaN) duration
  assert.equal(seekKey(15, Number.NaN, 'ArrowRight'), 20);
  assert.equal(seekKey(15, Number.NaN, 'PageUp'), 45);
  assert.equal(seekKey(15, Number.NaN, 'Home'), 0);
  assert.equal(seekKey(15, Number.NaN, 'End'), 15);
  assert.equal(seekKey(Number.NaN, 120, 'ArrowRight'), 5);

  // Unrecognized keys return null
  assert.equal(seekKey(40, 120, 'Enter'), null);
  assert.equal(seekKey(40, 120, 'Tab'), null);
  assert.equal(seekKey(40, 120, ' '), null);
});

test('tabKey handles ArrowLeft, ArrowRight with wrapping, Home, and End', () => {
  const tabs = ['transcript', 'highlights', 'clips', 'subtitles'];

  assert.equal(tabKey(tabs, 0, 'ArrowRight'), 'highlights');
  assert.equal(tabKey(tabs, 3, 'ArrowRight'), 'transcript', 'wraps from last to first');
  assert.equal(tabKey(tabs, 2, 'ArrowLeft'), 'highlights');
  assert.equal(tabKey(tabs, 0, 'ArrowLeft'), 'subtitles', 'wraps from first to last');
  assert.equal(tabKey(tabs, 2, 'Home'), 'transcript');
  assert.equal(tabKey(tabs, 0, 'Home'), 'transcript');
  assert.equal(tabKey(tabs, 0, 'End'), 'subtitles');
  assert.equal(tabKey(tabs, 1, 'End'), 'subtitles');

  // Out-of-range index falls back to 0; empty list and unknown keys return null.
  assert.equal(tabKey(tabs, -1, 'ArrowRight'), 'highlights');
  assert.equal(tabKey(tabs, 99, 'ArrowLeft'), 'subtitles');
  assert.equal(tabKey([], 0, 'Home'), null);
  assert.equal(tabKey(tabs, 0, 'ArrowUp'), null);
  assert.equal(tabKey(tabs, 0, 'Enter'), null);
});

test('main.js parses cleanly as an ES module without duplicate declarations', () => {
  execFileSync(process.execPath, ['--check', mainJsPath], { stdio: 'pipe' });
});

test('main.js wires edgeKey, seekKey, and tabKey into the Player keydown listener', () => {
  assert.match(mainJs, /import\s+\{[^}]*\bedgeKey\b[^}]*\}\s+from\s+'\.\/clips\.js'/);
  assert.match(mainJs, /import\s+\{[^}]*\bseekKey\b[^}]*\btabKey\s+as\s+playerTabKey\b[^}]*\}\s+from\s+'\.\/player-keys\.js'/);
  assert.match(mainJs, /edgeKey\(clip,\s*kind,\s*key,/);
  assert.match(mainJs, /playerTabKey\(names,\s*at,\s*key\)/);
  assert.match(mainJs, /e\.target\.closest\('#player-seek'\)/);
  assert.match(mainJs, /seekKey\(playerVideo\.currentTime,\s*playerVideo\.duration,\s*e\.key\)/);
});

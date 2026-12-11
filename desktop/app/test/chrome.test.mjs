// The window's own controls, read from ui/index.html and ui/app.css: what the settings button is called and how its
// panel is laid out, and what stays with the page. Run with: node --test test/chrome.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const read = (name) => readFileSync(new URL(`../ui/${name}`, import.meta.url), 'utf8');
const html = read('index.html');
const css = read('app.css').replace(/\/\*[\s\S]*?\*\//g, '');

/** The declarations of the rule whose selector is exactly `selector`, or null. */
function rule(selector) {
  const at = css.indexOf(`\n${selector} {`);
  if (at === -1) return null;
  return css.slice(css.indexOf('{', at) + 1, css.indexOf('}', at)).trim();
}

test('the settings button is called Settings: it holds subtitles, copied links and the AI model, not only the look', () => {
  const button = html.match(/<button[^>]*id="settings-button"[^>]*>/)[0];
  assert.match(button, /aria-label="Settings"/);
  assert.match(button, /title="Settings"/);
});

test('the settings panel falls into named groups, in order', () => {
  const panel = html.slice(html.indexOf('id="settings-panel"'), html.indexOf('id="caption"'));
  const heads = [...panel.matchAll(/<h2 class="settings__section"[^>]*>([^<]+)<\/h2>/g)].map((m) => m[1]);
  assert.deepEqual(heads, ['Look', 'Subtitles', 'Copied links', 'AI model', 'Update']);
});

test('the settings panel is the ground, not glass, so a picture behind it cannot run through its words', () => {
  assert.match(rule('.settings__panel.glass') ?? '', /background:\s*var\(--bg\)/);
});

test("what a page did stays with the page: the Library opened while browsing doesn't show it", () => {
  assert.match(rule('body.showing-downloads .notice') ?? '', /display:\s*none/);
});

test('each group of the settings is in reach at the panel\'s head, going to that group, in the same order', () => {
  const panel = html.slice(html.indexOf('id="settings-panel"'), html.indexOf('id="caption"'));
  const jumps = [...panel.matchAll(/data-jump="([^"]+)">([^<]+)</g)].map((m) => [m[1], m[2]]);
  const heads = [...panel.matchAll(/<h2 class="settings__section"[^>]*>([^<]+)<\/h2>/g)].map((m) => m[1]);
  assert.deepEqual(jumps.map(([, name]) => name), heads);
  for (const [id] of jumps) assert.match(html, new RegExp(`id="${id}"`), `a group with id ${id}`);
});

test('one Home: the sidebar\'s; the bar over a page has no second one beside Back and Forward', () => {
  assert.match(html, /id="place-home"/);
  assert.doesNotMatch(html, /id="page-home"/);
});

test('Translate is the Subtitles tab\'s own, not also a button over the player', () => {
  assert.doesNotMatch(html, /id="player-translate-top"/);
  assert.match(html, /id="player-translate"/);
});

test('the button for subtitles on the picture is not called Subtitles, as the tab beside the video is', () => {
  const cc = html.match(/<button[^>]*id="player-cc"[^>]*>([^<]*)</);
  assert.equal(cc[1], 'CC');
  assert.match(cc[0], /aria-label="Subtitles on the picture \(C\)"/);
});

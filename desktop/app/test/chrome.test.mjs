// The window's own controls, read from ui/index.html and ui/app.css: what the settings button is called and how its
// panel is laid out, and what stays with the page. Run with: node --test test/chrome.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { SPEEDS, nextSpeed } from '../ui/shortcuts.js';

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

test('the side sheet is the ground, not glass, so a picture behind it cannot run through its words', () => {
  assert.match(rule('.sheet') ?? '', /background:\s*var\(--bg\)/);
});

test("what a page did stays with the page: the Library hides the page's bar, and the notice is in it", () => {
  assert.match(rule('body.showing-downloads :is(.urlbar, .result, .found)') ?? '', /display:\s*none/);
  const field = html.slice(html.indexOf('<label class="urlbar__field'), html.indexOf('</label>', html.indexOf('<label class="urlbar__field')));
  assert.match(field, /id="page-notice"/);
});

test('no rule shows the bar again in the Library: one that lays it out over a page leaves the Library out', () => {
  // `body.browsing .urlbar { display: flex }` came after the Library's `display: none`, as specific, and won: the
  // Library over a page showed the page's address and its notice.
  // A rule's selectors, split at its own commas, not those inside :is() or :not()
  const each = (list) => {
    const out = [];
    let depth = 0;
    let at = 0;
    [...list].forEach((c, i) => {
      if (c === '(') depth++;
      else if (c === ')') depth--;
      else if (c === ',' && depth === 0) {
        out.push(list.slice(at, i));
        at = i + 1;
      }
    });
    return [...out, list.slice(at)].map((s) => s.trim());
  };
  for (const [, selectors, body] of css.matchAll(/([^{}]+)\{([^}]*)\}/g)) {
    if (!/display:\s*(?!none\b)[a-z]/.test(body)) continue;
    for (const selector of each(selectors)) {
      if (!/\.urlbar$/.test(selector)) continue;
      assert.match(selector, /:not\(\.showing-downloads\)/, `${selector} would show the bar in the Library`);
    }
  }
});

test('nothing sits between the bar and the page: the page\'s notice is not a line of its own', () => {
  const main = html.slice(html.indexOf('<main class="main">'), html.indexOf('class="page-frame"'));
  const outsideField = main.slice(0, main.indexOf('<label class="urlbar__field')) + main.slice(main.indexOf('</label>'));
  assert.doesNotMatch(outsideField, /class="notice"/);
});

test('Settings has one place, the title bar, on every screen: nothing moves it into the bar over a page', () => {
  const top = html.slice(html.indexOf('<header class="top"'), html.indexOf('</header>'));
  assert.match(top, /id="settings-button"/);
  assert.doesNotMatch(css, /body\.browsing[^{,]*\.settings\s*\{/);
  assert.doesNotMatch(rule('body.browsing:not(.showing-downloads) .urlbar') ?? '', /margin-right/);
});

test('Settings, the ad blocker and what the page holds open as the one side sheet, each with its name and a close', () => {
  for (const [id, name] of [['settings-panel', 'Settings'], ['shield-panel', 'Ad blocker'], ['media-panel', 'Found on this page']]) {
    const open = html.match(new RegExp(`<[a-z]+ class="([^"]*)" id="${id}"[^>]*>`));
    assert.ok(open, id);
    assert.ok(open[1].split(' ').includes('sheet'), `${id} is a sheet`);
    const head = html.slice(open.index, html.indexOf('</div>', open.index));
    assert.match(head, new RegExp(`class="sheet__title"[^>]*>${name}<`), `${id} is named ${name}`);
    assert.match(head, /aria-label="Close"/, `${id} has a close`);
  }
  const sheet = rule('.sheet') ?? '';
  assert.match(sheet, /position:\s*fixed/);
  assert.match(sheet, /right:\s*0/);
  assert.match(sheet, /bottom:\s*0/);
  assert.match(sheet, /top:\s*var\(--sheet-top\)/);
  assert.match(sheet, /var\(--sheet-width\)/);
});

test('over a page the sheet starts under the bar, where the page does, so the hairline runs on along its top', () => {
  assert.match(rule('body.browsing:not(.showing-downloads)') ?? '', /--sheet-top:\s*calc\(var\(--titlebar-height\) \+ var\(--bar-row\)\)/);
  assert.match(css, /--bar-row:\s*calc\(var\(--control-height\) \+ var\(--space-1\) \* 2\)/);
  const page = rule('body.browsing:not(.showing-downloads) .main') ?? '';
  assert.match(page, /gap:\s*var\(--space-1\)/);
  assert.match(page, /padding:\s*var\(--space-1\)/);
});

test('Home\'s address runs the column\'s width, as the picture under it does, and its key hint is not shown over a page', () => {
  assert.doesNotMatch(rule('body:not(.browsing):not(.showing-downloads) .urlbar') ?? '', /max-width/);
  assert.match(rule('body.browsing .urlbar__field .kbd') ?? '', /display:\s*none/);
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
  assert.match(cc[0], /aria-label="CC: Subtitles on the picture \(C\)"/);
});

test('the timeline trim handles expose initial slider ARIA values and meet the 24px minimum target size', () => {
  for (const id of ['cut-start', 'cut-end']) {
    const handle = html.match(new RegExp(`<span[^>]*id="${id}"[^>]*>`));
    assert.ok(handle, id);
    assert.match(handle[0], /role="slider"/);
    assert.match(handle[0], /aria-valuemin="0"/);
    assert.match(handle[0], /aria-valuemax="0"/);
    assert.match(handle[0], /aria-valuenow="0"/);
    assert.match(handle[0], /aria-valuetext="0:00\.0"/);
  }
  const edge = rule('.cut__edge') ?? '';
  assert.match(edge, /width:\s*24px/);
  assert.match(edge, /min-width:\s*24px/);
  assert.match(edge, /min-height:\s*24px/);
  assert.match(rule('.cut__edge--start') ?? '', /left:\s*-13px/);
  assert.match(rule('.cut__edge--end') ?? '', /right:\s*-13px/);
});

test('the tab strip is a semantic navigation list, not nested ARIA tabs', () => {
  const strip = html.slice(html.indexOf('id="tabstrip"'), html.indexOf('</nav>', html.indexOf('id="tabstrip"')));
  assert.match(strip, /<ul class="tabstrip__tabs">/);
  assert.doesNotMatch(strip, /role="tablist"/);

  const tpl = html.slice(html.indexOf('id="tab-template"'), html.indexOf('</template>', html.indexOf('id="tab-template"')));
  assert.match(tpl, /<li class="tab">/);
  assert.doesNotMatch(tpl, /role="tab"/);
  assert.doesNotMatch(tpl, /aria-selected=/);
  assert.match(tpl, /class="tab__close"[^>]*><svg aria-hidden="true">/);

  const tabListRule = rule('.tabstrip__tabs') ?? '';
  assert.match(tabListRule, /list-style:\s*none/);
  assert.match(tabListRule, /margin:\s*0/);
  assert.match(tabListRule, /padding:\s*0/);

  assert.match(rule('.tab--active') ?? '', /background:\s*var\(--surface\)/);
  assert.equal(rule('.tab[aria-selected="true"]'), null);
});

test('Settings update text announces changes politely and #downloads-lines has an inline error slot', () => {
  const updateText = html.match(/<p[^>]*id="update-text"[^>]*>/)[0];
  assert.match(updateText, /aria-live="polite"/);

  const lines = html.slice(html.indexOf('id="downloads-lines"'), html.indexOf('</section>', html.indexOf('id="downloads-lines"')));
  assert.match(lines, /class="lines__error"/);
  assert.match(rule('.lines__error') ?? '', /color:\s*var\(--muted\)/);
});

test('main.js handles IPC rejections for file actions, recognise_link, update retry, and line search failure', () => {
  const main = read('main.js');
  // Update retry keeps #update-install visible, re-enables it, and relabels it Try again
  const updateBlock = main.slice(main.indexOf("updateInstall.addEventListener('click'"), main.indexOf('// ── The title bar'));
  assert.match(updateBlock, /updateInstall\.hidden\s*=\s*false/);
  assert.match(updateBlock, /updateInstall\.disabled\s*=\s*false/);
  assert.match(updateBlock, /updateInstall\.textContent\s*=\s*'Try again'/);

  // Every open_download and show_download invoke in main.js has a catch handler
  const fileInvokes = [...main.matchAll(/tauri\.core\.invoke\('(?:open_download|show_download)',\s*\{[^}]*\}\)[^\n;]*/g)].map((m) => m[0]);
  assert.equal(fileInvokes.length, 4, 'expected viewer-folder, openSaved, player-open/player-problem-open, and player-folder');
  for (const call of fileInvokes) {
    assert.match(call, /\.catch\(fileActionFailed\)/, `missing catch handler on: ${call}`);
  }
  const mainActionBlock = main.slice(main.indexOf('function mainAction(id)'), main.indexOf('function metaOf(task)'));
  assert.match(mainActionBlock, /if \(command === 'show_download'\) tauri\.core\.invoke\(command, \{ id \}\)\.catch\(fileActionFailed\)/);

  // showNarrowing hides #downloads-none when lineSearch failed
  assert.match(main, /downloadsNone\.hidden\s*=[^;\n]*\|\|\s*said\.failed/);

  // recognise() shows a problem card when recognise_link rejects for the latest query
  const recogniseStart = main.indexOf('async function recognise(');
  const recogniseBlock = main.slice(recogniseStart, main.indexOf("document.getElementById('address-form')", recogniseStart));
  assert.match(recogniseBlock, /if \(ask === asked\) showProblem\(text,\s*"Chaya couldn't check this link\. Try again\."\)/);
});

test('clip editing lends mute, speed, and CC into #clip-transport-extras without clipping the upward speed panel', () => {
  const transportStart = html.indexOf('id="clip-transport"');
  assert.notEqual(transportStart, -1);
  const transportEnd = html.indexOf('<div class="player__about">', transportStart);
  const transport = html.slice(transportStart, transportEnd);
  assert.match(transport, /<div class="clip-transport__extras" id="clip-transport-extras"><\/div>/);
  assert.ok(transport.indexOf('class="clip-transport__span"') < transport.indexOf('id="clip-transport-extras"'));

  const speedButton = html.match(/<button[^>]*id="player-speed-button"[\s\S]*?<\/button>/)[0];
  assert.match(speedButton, /title="Speed \(< \/ >\)"/);

  const transportRule = rule('.clip-transport') ?? '';
  assert.match(transportRule, /display:\s*flex/);
  assert.doesNotMatch(transportRule, /overflow:\s*hidden/);

  const extrasRule = rule('.clip-transport__extras') ?? '';
  assert.match(extrasRule, /display:\s*flex/);
  assert.doesNotMatch(extrasRule, /overflow:\s*hidden/);

  const extrasBtnRule = rule('.clip-transport__extras .controls__btn') ?? '';
  assert.match(extrasBtnRule, /height:\s*36px/);

  const speedPanelRule = rule('.player__speed-panel') ?? '';
  assert.match(speedPanelRule, /position:\s*absolute/);
  assert.match(speedPanelRule, /bottom:\s*calc\(100% \+ var\(--space-1\)\)/);
  assert.doesNotMatch(speedPanelRule, /display:\s*none/);
});

test('playback speed stepping walks SPEEDS and clamps cleanly at 0.5x and 2x', () => {
  assert.deepEqual([...SPEEDS], [0.5, 0.75, 1, 1.25, 1.5, 2]);
  assert.equal(nextSpeed(1, 1), 1.25);
  assert.equal(nextSpeed(1.25, 1), 1.5);
  assert.equal(nextSpeed(1.5, 1), 2);
  assert.equal(nextSpeed(2, 1), 2);
  assert.equal(nextSpeed(1, -1), 0.75);
  assert.equal(nextSpeed(0.75, -1), 0.5);
  assert.equal(nextSpeed(0.5, -1), 0.5);
  assert.equal(nextSpeed(NaN, 1), 1.25);
});

// A grid with no columns given has one auto column, which grows to fit its widest row that will not wrap: one such
// row ("Sound only" in Copied links) made the settings sheet's column 380px in a 328px sheet, and every group ran past
// its right edge, cut off ("Same as Windows", "Delete"). The player's panel, its tabs' contents and the video's column
// did the same in the narrowest window.
test('the side sheets, the player panel, its tabs and the video column never grow past the width they are given', () => {
  for (const selector of ['.sheet', '.player__panel', '.tabpanel', '.player__main', '.styles__lang']) {
    const body = rule(selector);
    assert.ok(body, `${selector} has a rule`);
    assert.match(body, /grid-template-columns:\s*minmax\(0,\s*1fr\)/, `${selector} has one column, capped at its width`);
  }
});

test('a row of four or more choices in a side sheet wraps rather than widening the sheet', () => {
  const between = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
  const sheets = between('id="settings-panel"', 'id="caption"') + between('id="shield-panel"', 'id="media-panel"');
  const rows = [...sheets.matchAll(/<div class="(seg[^"]*)"[^>]*>([\s\S]*?)<\/div>/g)];
  assert.ok(rows.length > 0);
  for (const [, classes, inner] of rows) {
    const choices = (inner.match(/<button/g) ?? []).length;
    if (choices >= 4) assert.match(classes, /\bseg--wrap\b/, `a row of ${choices} choices: ${inner.trim().slice(0, 60)}`);
  }
  // The subtitles' look, drawn by main.js: Sans, Serif, Display and Mono
  assert.match(read('main.js'), /seg\.className = 'seg seg--wrap';\s*seg\.setAttribute\('role', 'group'\);\s*seg\.setAttribute\('aria-label', `\$\{languageName/);
});

test('the player panel holds its four tabs at its narrowest, 280px', () => {
  assert.match(rule('.player__body'), /clamp\(280px,/);
  // The button's own padding (6px each side) made the four names 287px
  assert.match(rule('.tabs__tab'), /padding:\s*0 var\(--space-half\)/);
});

test('in a narrow window the player bar puts the time and seek bar on a row of their own, so nothing passes its end', () => {
  const narrow = css.slice(css.indexOf('@media (max-width: 900px) {\n  .player:not(.player--full) .controls'));
  const block = narrow.slice(0, narrow.indexOf('\n}\n'));
  assert.match(block, /\.controls \{ flex-wrap: wrap;/);
  assert.match(block, /\.controls__time \{ order: -2;/);
  assert.match(block, /\.controls__seek \{ order: -1; \}/);
  assert.match(block, /\.controls::after \{ content: ''; order: 0; flex-basis: 100%; \}/);
});

test('Copied links spaces its rows as the other settings groups do', () => {
  assert.match(css, /\.settings__copied,[^{]*#copied-quality-box[^{]*\{ display: grid; gap: var\(--space-1\); \}/);
});

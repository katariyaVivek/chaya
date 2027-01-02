// The window's own controls, read from ui/index.html and ui/app.css: what the settings button is called and how its
// panel is laid out, and what stays with the page. Run with: node --test test/chrome.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { SPEEDS, nextSpeed } from '../ui/shortcuts.js';
import { rovingIndex, applyRovingTabIndex, moveRovingFocus } from '../ui/player-keys.js';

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
  const fieldStart = html.indexOf('<div class="urlbar__field');
  assert.notEqual(fieldStart, -1);
  const field = html.slice(fieldStart, html.indexOf('</div>', fieldStart));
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
  const fieldStart = main.indexOf('<div class="urlbar__field');
  assert.notEqual(fieldStart, -1);
  const outsideField = main.slice(0, fieldStart) + main.slice(main.indexOf('</div>', fieldStart));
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

  // Every open_download and show_download invoke in main.js goes through openDownloadFile/showDownloadFile
  // which dismiss the keyed notice on success and call fileActionFailed(id, message) on rejection
  const fileInvokes = [...main.matchAll(/tauri\.core\.invoke\('(?:open_download|show_download)',\s*\{[^}]*\}\)/g)].map((m) => m[0]);
  assert.equal(fileInvokes.length, 2, 'expected only openDownloadFile and showDownloadFile to invoke open_download/show_download');
  const openHelper = main.slice(main.indexOf('function openDownloadFile(id)'), main.indexOf('function showDownloadFile(id)'));
  const showHelper = main.slice(main.indexOf('function showDownloadFile(id)'), main.indexOf('function mainAction(id)'));
  for (const helper of [openHelper, showHelper]) {
    assert.match(helper, /fileActionNotices\.clear\(id\)/, 'file-action helper must clear keyed notice on success');
    assert.match(helper, /fileActionFailed\(id,\s*message\)/, 'file-action helper must report rejection with download id');
  }
  const mainActionBlock = main.slice(main.indexOf('function mainAction(id)'), main.indexOf('function metaOf(task)'));
  assert.match(mainActionBlock, /if \(command === 'show_download'\) showDownloadFile\(id\)/);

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

test('always-dark surfaces (.cut, .player--full) and Library Search (.find) keep 3:1+ focus contrast in every theme', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');

  const parseDecls = (body) => {
    const out = new Map();
    const clean = body.replace(/\/\*[\s\S]*?\*\//g, '');
    for (const m of clean.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
    return out;
  };
  const extractBlock = (src, selector) => {
    const start = src.indexOf(`${selector} {`);
    assert.notEqual(start, -1, `no block for ${selector}`);
    let depth = 0;
    let open = -1;
    for (let i = start; i < src.length; i++) {
      if (src[i] === '{') {
        if (depth++ === 0) open = i;
      } else if (src[i] === '}' && --depth === 0) {
        return parseDecls(src.slice(open + 1, i));
      }
    }
    throw new Error(`unclosed block for ${selector}`);
  };
  const extractNested = (src, atRule, selector) => {
    const at = src.indexOf(atRule);
    assert.notEqual(at, -1, `no ${atRule}`);
    return extractBlock(src.slice(at), selector);
  };

  const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const rgbAlpha = (v) => {
    const m = v.match(/rgb\((\d+) (\d+) (\d+) \/ ([\d.]+)\)/);
    return { rgb: [m[1], m[2], m[3]].map(Number), alpha: Number(m[4]) };
  };
  const over = ({ rgb, alpha }, ground) => rgb.map((c, i) => c * alpha + ground[i] * (1 - alpha));
  const luminance = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrast = (a, b) => {
    const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };
  const resolveToken = (theme, token, overrides = new Map()) => {
    let value = overrides.get(token) ?? theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = overrides.get(ref) ?? theme.get(ref);
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };

  // Parse all CSS rules from app.css so we can check which selectors rebind --focus
  const rules = [];
  for (const [, selectors, body] of css.matchAll(/([^{}@]+)\{([^{}]*)\}/g)) {
    rules.push({
      selectors: selectors.split(',').map((s) => s.trim()).filter(Boolean),
      body: body.trim(),
    });
  }
  const focusRebindFor = (selector) => {
    let value = null;
    for (const r of rules) {
      if (r.selectors.includes(selector)) {
        const m = r.body.match(/--focus\s*:\s*([^;]+);/);
        if (m) value = m[1].trim();
      }
    }
    return value;
  };

  // 1. .cut rebinds --focus to var(--focus-on-dark)
  const cutFocus = focusRebindFor('.cut');
  assert.equal(cutFocus, 'var(--focus-on-dark)', '.cut must rebind --focus to var(--focus-on-dark)');

  // 2. .player__video, .player__note, and .player--full controls rebind --focus to var(--focus-on-dark),
  //    without clobbering light floating panels (.player__speed-panel)
  for (const selector of [
    '.player__video',
    '.player__note',
    '.player--full .controls__seek',
    '.player--full .controls__play',
    '.player--full .controls__btn',
  ]) {
    assert.equal(focusRebindFor(selector), 'var(--focus-on-dark)', `${selector} must rebind --focus to var(--focus-on-dark)`);
  }
  for (const unsafeContainer of ['.player--full', '.player__stage', '.player--full .controls']) {
    assert.equal(
      focusRebindFor(unsafeContainer),
      null,
      `${unsafeContainer} must not rebind --focus directly or light panels (.player__speed-panel) would inherit it`,
    );
  }

  // 3. .find:focus-within draws a 2px --focus outline with 2px offset while .find__input stays borderless
  const findFocus = rule('.find:focus-within') ?? '';
  assert.match(findFocus, /outline:\s*2px solid var\(--focus\)/);
  assert.match(findFocus, /outline-offset:\s*2px/);
  const findInput = rule('.find__input') ?? '';
  assert.match(findInput, /border:\s*0/);
  assert.match(findInput, /outline:\s*0/);

  // 4. Verify >= 3.0:1 focus contrast across all four theme entry points
  const day = extractBlock(tokensCss, ':root');
  const nightSystem = extractNested(tokensCss, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="day"])');
  const nightPicked = extractBlock(tokensCss, ':root[data-theme="night"]');

  const themes = [
    ['Day default', new Map(day), true],
    ['data-theme="day"', new Map(day), true],
    ['data-theme="night"', new Map([...day, ...nightPicked]), false],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem]), false],
  ];

  const mediaBackdrops = [
    ['#FFFFFF', hex('#FFFFFF')],
    ['#808080', hex('#808080')],
    ['#000000', hex('#000000')],
  ];

  for (const [name, theme, isDay] of themes) {
    const bg = hex(resolveToken(theme, '--bg'));
    const washStrongOnBg = over(rgbAlpha(resolveToken(theme, '--wash-strong')), bg);
    const editor = hex(resolveToken(theme, '--editor'));
    const screen = hex(resolveToken(theme, '--screen'));
    const screenShade = rgbAlpha(resolveToken(theme, '--screen-shade'));

    // .cut over --editor
    const cutRing = hex(resolveToken(theme, '--focus', new Map([['--focus', cutFocus]])));
    assert.ok(contrast(cutRing, editor) >= 3, `${name}: .cut focus on --editor is ${contrast(cutRing, editor).toFixed(2)}:1`);

    // .player--full controls and .player__video over --screen
    const fullRing = hex(resolveToken(theme, '--focus', new Map([['--focus', 'var(--focus-on-dark)']])));
    assert.ok(contrast(fullRing, screen) >= 3, `${name}: .player--full focus on --screen is ${contrast(fullRing, screen).toFixed(2)}:1`);

    // .player__note over --screen-shade on any video frame (#FFFFFF, #808080, #000000)
    const noteFocus = focusRebindFor('.player__note');
    const noteRing = hex(resolveToken(theme, '--focus', new Map([['--focus', noteFocus]])));
    for (const [frameName, frameRgb] of mediaBackdrops) {
      const noteBg = over(screenShade, frameRgb);
      assert.ok(
        contrast(noteRing, noteBg) >= 3,
        `${name}: .player__note focus on --screen-shade over ${frameName} is ${contrast(noteRing, noteBg).toFixed(2)}:1`,
      );
    }

    // .player__speed-panel (over --bg) keeps theme's normal --focus
    const panelFocusHex = resolveToken(theme, '--focus');
    if (isDay) assert.equal(panelFocusHex, '#1A1917', `${name}: light popovers keep dark ink focus`);
    const panelRing = hex(panelFocusHex);
    assert.ok(contrast(panelRing, bg) >= 3, `${name}: .player__speed-panel focus on --bg is ${contrast(panelRing, bg).toFixed(2)}:1`);

    // .find:focus-within outline over --bg and --wash-strong
    const findRing = hex(resolveToken(theme, '--focus'));
    assert.ok(contrast(findRing, bg) >= 3, `${name}: .find focus on --bg is ${contrast(findRing, bg).toFixed(2)}:1`);
    assert.ok(contrast(findRing, washStrongOnBg) >= 3, `${name}: .find focus on --wash-strong is ${contrast(findRing, washStrongOnBg).toFixed(2)}:1`);
  }
});

test('video resume banner (.player__note) uses dark scrim and picture viewer toasts use opaque ground with WCAG AA contrast', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');

  const parseDecls = (body) => {
    const out = new Map();
    const clean = body.replace(/\/\*[\s\S]*?\*\//g, '');
    for (const m of clean.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
    return out;
  };
  const extractBlock = (src, selector) => {
    const start = src.indexOf(`${selector} {`);
    assert.notEqual(start, -1, `no block for ${selector}`);
    let depth = 0;
    let open = -1;
    for (let i = start; i < src.length; i++) {
      if (src[i] === '{') {
        if (depth++ === 0) open = i;
      } else if (src[i] === '}' && --depth === 0) {
        return parseDecls(src.slice(open + 1, i));
      }
    }
    throw new Error(`unclosed block for ${selector}`);
  };
  const extractNested = (src, atRule, selector) => {
    const at = src.indexOf(atRule);
    assert.notEqual(at, -1, `no ${atRule}`);
    return extractBlock(src.slice(at), selector);
  };

  const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const parseColor = (v) => {
    if (v.startsWith('#')) return { rgb: hex(v), alpha: 1 };
    const m = v.match(/rgb\((\d+) (\d+) (\d+) \/ ([\d.]+)\)/);
    assert.ok(m, `unexpected color value: ${v}`);
    return { rgb: [m[1], m[2], m[3]].map(Number), alpha: Number(m[4]) };
  };
  const over = ({ rgb, alpha }, ground) => rgb.map((c, i) => c * alpha + ground[i] * (1 - alpha));
  const luminance = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrast = (a, b) => {
    const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };
  const resolveToken = (theme, tokenOrVar, overrides = new Map()) => {
    let value = tokenOrVar.startsWith('var(') ? tokenOrVar : (overrides.get(tokenOrVar) ?? theme.get(tokenOrVar));
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = overrides.get(ref) ?? theme.get(ref);
    }
    assert.ok(value, `unresolved token ${tokenOrVar}`);
    return value;
  };

  // 1. #player-resumed must not carry the translucent .glass class
  const resumedTag = html.match(/<p[^>]*id="player-resumed"[^>]*>/)?.[0];
  assert.ok(resumedTag, 'expected #player-resumed element in index.html');
  const resumedClasses = (resumedTag.match(/class="([^"]+)"/)?.[1] ?? '').split(/\s+/).filter(Boolean);
  assert.ok(resumedClasses.includes('player__note'), '#player-resumed must carry .player__note');
  assert.ok(!resumedClasses.includes('glass'), '#player-resumed must not carry translucent .glass over video');

  // 2. .player__note uses --screen-shade dark scrim, --scrim-text, blur, border, shadow, and --focus-on-dark
  const playerNote = rule('.player__note') ?? '';
  assert.match(playerNote, /background:\s*var\(--screen-shade\)/, '.player__note must use var(--screen-shade)');
  assert.match(playerNote, /color:\s*var\(--scrim-text\)/, '.player__note must use var(--scrim-text)');
  assert.match(playerNote, /-webkit-backdrop-filter:\s*blur\(var\(--surface-blur\)\)/);
  assert.match(playerNote, /backdrop-filter:\s*blur\(var\(--surface-blur\)\)/);
  assert.match(playerNote, /border:\s*1px solid var\(--border\)/);
  assert.match(playerNote, /box-shadow:\s*var\(--shadow\)/);
  assert.match(playerNote, /--focus:\s*var\(--focus-on-dark\)/);

  // 3. .player__note .downloads__all inherits --scrim-text so #player-restart stays white on the dark scrim
  const noteRestart = rule('.player__note .downloads__all') ?? '';
  assert.match(noteRestart, /color:\s*inherit/, '.player__note .downloads__all must inherit color from .player__note');

  // 4. Opaque .toast rule covers browser pages, video player, and #viewer picture modal
  const rules = [];
  for (const [, selectors, body] of css.matchAll(/([^{}@]+)\{([^{}]*)\}/g)) {
    rules.push({
      selectors: selectors.split(',').map((s) => s.trim()).filter(Boolean),
      body: body.trim(),
    });
  }
  const backgroundFor = (selector) => {
    let bg = null;
    for (const r of rules) {
      if (r.selectors.includes(selector)) {
        const m = r.body.match(/background\s*:\s*([^;]+);/);
        if (m) bg = m[1].trim();
      }
    }
    return bg;
  };
  for (const toastSelector of [
    'body.browsing .toast',
    'body:has(.player:not([hidden])) .toast',
    'body:has(#viewer:not([hidden])) .toast',
  ]) {
    assert.equal(backgroundFor(toastSelector), 'var(--bg)', `${toastSelector} must use opaque var(--bg)`);
  }

  // 5. Verify WCAG contrast across all four theme entry paths and #FFFFFF / #808080 / #000000 media backdrops
  const day = extractBlock(tokensCss, ':root');
  const nightSystem = extractNested(tokensCss, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="day"])');
  const nightPicked = extractBlock(tokensCss, ':root[data-theme="night"]');
  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];
  const mediaBackdrops = [
    ['#FFFFFF', hex('#FFFFFF')],
    ['#808080', hex('#808080')],
    ['#000000', hex('#000000')],
  ];

  const noteBgToken = playerNote.match(/background\s*:\s*([^;]+);/)?.[1]?.trim() ?? 'var(--surface)';
  const noteColorToken = playerNote.match(/(?:^|[;\s])color\s*:\s*([^;]+);/)?.[1]?.trim() ?? 'var(--text)';
  const noteFocusToken = playerNote.match(/--focus\s*:\s*([^;]+);/)?.[1]?.trim() ?? 'var(--focus)';
  const restartColorToken = /color\s*:\s*inherit/.test(noteRestart) ? noteColorToken : 'var(--text)';
  const viewerToastBgToken = backgroundFor('body:has(#viewer:not([hidden])) .toast') ?? backgroundFor('.toast') ?? 'var(--surface)';

  for (const [name, theme] of themes) {
    const noteBgColor = parseColor(resolveToken(theme, noteBgToken));
    const noteTextRgb = parseColor(resolveToken(theme, noteColorToken)).rgb;
    const restartTextRgb = parseColor(resolveToken(theme, restartColorToken)).rgb;
    const noteFocusRgb = parseColor(resolveToken(theme, noteFocusToken)).rgb;

    const toastBgColor = parseColor(resolveToken(theme, viewerToastBgToken));
    const toastTextRgb = parseColor(resolveToken(theme, '--text')).rgb;
    const toastDetailRgb = parseColor(resolveToken(theme, '--muted')).rgb;
    const toastActionWash = parseColor(resolveToken(theme, '--wash'));
    const toastActionHoverWash = parseColor(resolveToken(theme, '--wash-strong'));

    for (const [frameName, frameRgb] of mediaBackdrops) {
      // .player__note and #player-restart over video frame
      const compositedNoteBg = over(noteBgColor, frameRgb);
      const noteTextRatio = contrast(noteTextRgb, compositedNoteBg);
      const restartTextRatio = contrast(restartTextRgb, compositedNoteBg);
      const noteFocusRatio = contrast(noteFocusRgb, compositedNoteBg);
      assert.ok(
        noteTextRatio >= 9.23,
        `${name}: .player__note text over ${frameName} is ${noteTextRatio.toFixed(2)}:1 (expected >= 9.23:1)`,
      );
      assert.ok(
        restartTextRatio >= 9.23,
        `${name}: #player-restart text over ${frameName} is ${restartTextRatio.toFixed(2)}:1 (expected >= 9.23:1)`,
      );
      assert.ok(
        noteFocusRatio >= 3,
        `${name}: .player__note focus ring over ${frameName} is ${noteFocusRatio.toFixed(2)}:1 (expected >= 3:1)`,
      );

      // #viewer .toast text, detail, and action over picture
      const compositedToastBg = over(toastBgColor, frameRgb);
      const toastTextRatio = contrast(toastTextRgb, compositedToastBg);
      const toastDetailRatio = contrast(toastDetailRgb, compositedToastBg);
      const toastActionRatio = contrast(toastTextRgb, over(toastActionWash, compositedToastBg));
      const toastActionHoverRatio = contrast(toastTextRgb, over(toastActionHoverWash, compositedToastBg));
      assert.ok(
        toastTextRatio >= 4.5,
        `${name}: #viewer .toast__text over ${frameName} is ${toastTextRatio.toFixed(2)}:1`,
      );
      assert.ok(
        toastDetailRatio >= 4.5,
        `${name}: #viewer .toast__detail over ${frameName} is ${toastDetailRatio.toFixed(2)}:1`,
      );
      assert.ok(
        toastActionRatio >= 4.5,
        `${name}: #viewer .toast__action over ${frameName} is ${toastActionRatio.toFixed(2)}:1`,
      );
      assert.ok(
        toastActionHoverRatio >= 4.5,
        `${name}: #viewer .toast__action:hover over ${frameName} is ${toastActionHoverRatio.toFixed(2)}:1`,
      );
    }
  }
});

test('selected timeline chips, hero hover buttons, and full-window player controls keep 4.5:1+ WCAG AA contrast', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  const cleanTokens = tokensCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const rootStart = cleanTokens.indexOf(':root {');
  assert.notEqual(rootStart, -1);
  let depth = 0;
  let open = -1;
  let rootBody = '';
  for (let i = rootStart; i < cleanTokens.length; i++) {
    if (cleanTokens[i] === '{') {
      if (depth++ === 0) open = i;
    } else if (cleanTokens[i] === '}' && --depth === 0) {
      rootBody = cleanTokens.slice(open + 1, i);
      break;
    }
  }
  const tokens = new Map();
  for (const m of rootBody.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) tokens.set(m[1], m[2].trim());

  const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const rgbAlpha = (v) => {
    const m = v.match(/rgb\((\d+) (\d+) (\d+) \/ ([\d.]+)\)/);
    assert.ok(m, `expected rgb(... / alpha), got ${v}`);
    return { rgb: [m[1], m[2], m[3]].map(Number), alpha: Number(m[4]) };
  };
  const over = ({ rgb, alpha }, ground) => rgb.map((c, i) => c * alpha + ground[i] * (1 - alpha));
  const luminance = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrast = (a, b) => {
    const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };

  // 1. Selected clip timeline chip: accent outline, no --accent background fill, >= 4.5:1 over --editor
  const cutSelected = rule('.cut__other[aria-pressed="true"]') ?? '';
  assert.doesNotMatch(cutSelected, /background:\s*var\(--accent\)/, 'selected clip chip must not fill with --accent');
  assert.match(cutSelected, /background:\s*var\(--editor-block-hover\)/);
  assert.match(cutSelected, /box-shadow:\s*inset 0 0 0 1px var\(--accent\)/);
  assert.match(cutSelected, /color:\s*var\(--scrim-text\)/);
  const editor = hex(tokens.get('--editor'));
  const chipBg = over(rgbAlpha(tokens.get('--editor-block-hover')), editor);
  const chipFg = hex(tokens.get('--scrim-text'));
  const chipRatio = contrast(chipFg, chipBg);
  assert.ok(chipRatio >= 4.5, `.cut__other[aria-pressed="true"] contrast over --editor is ${chipRatio.toFixed(2)}:1`);

  // 1b. Unselected clip timeline chip: neutral --editor-block fill, 1px --editor-muted inset border, no --accent/--accent-edge fill,
  //     >= 3:1 border contrast over --editor-lane and >= 4.5:1 label text contrast across all four theme entry paths
  const extractThemeBlock = (src, selector) => {
    const start = src.indexOf(`${selector} {`);
    assert.notEqual(start, -1, `no block for ${selector}`);
    let d = 0;
    let o = -1;
    for (let i = start; i < src.length; i++) {
      if (src[i] === '{') {
        if (d++ === 0) o = i;
      } else if (src[i] === '}' && --d === 0) {
        const out = new Map();
        for (const m of src.slice(o + 1, i).matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
        return out;
      }
    }
    throw new Error(`unclosed block for ${selector}`);
  };
  const extractNestedBlock = (src, atRule, selector) => {
    const at = src.indexOf(atRule);
    assert.notEqual(at, -1, `no ${atRule}`);
    return extractThemeBlock(src.slice(at), selector);
  };
  const resolveToken = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      value = theme.get(value.slice(4, -1).trim());
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };
  const nightPickedTokens = extractThemeBlock(cleanTokens, ':root[data-theme="night"]');
  const nightSystemTokens = extractNestedBlock(cleanTokens, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="day"])');
  const allThemes = [
    ['Day default', new Map(tokens)],
    ['data-theme="day"', new Map(tokens)],
    ['data-theme="night"', new Map([...tokens, ...nightPickedTokens])],
    ['prefers-color-scheme: dark', new Map([...tokens, ...nightSystemTokens])],
  ];

  const cutOther = rule('.cut__other') ?? '';
  assert.doesNotMatch(
    cutOther,
    /background(?:-color)?:\s*var\(--accent(?:-edge)?\)/,
    'unselected .cut__other must not fill with --accent or --accent-edge',
  );
  assert.match(cutOther, /background:\s*var\(--editor-block\)/, 'unselected .cut__other uses --editor-block fill');
  assert.match(
    cutOther,
    /box-shadow:\s*inset 0 0 0 1px var\(--editor-muted\)/,
    'unselected .cut__other uses a 1px --editor-muted inset border',
  );
  assert.match(cutOther, /color:\s*var\(--editor-text\)/, 'unselected .cut__other uses --editor-text label color');
  assert.match(
    rule('.cut__other:hover') ?? '',
    /background:\s*var\(--editor-block-hover\)/,
    '.cut__other:hover uses --editor-block-hover to match .cut__chapter:hover',
  );

  for (const [name, theme] of allThemes) {
    const editorBg = hex(resolveToken(theme, '--editor'));
    const laneBg = over(rgbAlpha(resolveToken(theme, '--editor-lane')), editorBg);
    const chipFill = over(rgbAlpha(resolveToken(theme, '--editor-block')), laneBg);
    const borderOnLane = over(rgbAlpha(resolveToken(theme, '--editor-muted')), laneBg);
    const borderOnChip = over(rgbAlpha(resolveToken(theme, '--editor-muted')), chipFill);
    const borderLaneRatio = contrast(borderOnLane, laneBg);
    const borderChipRatio = contrast(borderOnChip, laneBg);
    assert.ok(borderLaneRatio >= 3, `${name}: .cut__other border (--editor-muted) over --editor-lane is ${borderLaneRatio.toFixed(2)}:1`);
    assert.ok(borderChipRatio >= 3, `${name}: .cut__other inset border over --editor-block vs --editor-lane is ${borderChipRatio.toFixed(2)}:1`);

    const labelColor = over(rgbAlpha(resolveToken(theme, '--editor-text')), chipFill);
    const labelRatio = contrast(labelColor, chipFill);
    assert.ok(labelRatio >= 4.5, `${name}: .cut__other label (--editor-text) over --editor-block is ${labelRatio.toFixed(2)}:1`);
  }

  // 2. Home hero secondary button on hover: layers --screen-hover over --subtitle, >= 4.5:1 over pure white
  const heroBtn = rule('.hero__btn') ?? '';
  assert.match(heroBtn, /color:\s*var\(--subtitle-text\)/);
  const heroHover = rule('.hero__btn:hover') ?? '';
  assert.match(
    heroHover,
    /background:\s*linear-gradient\(var\(--screen-hover\),\s*var\(--screen-hover\)\),\s*var\(--subtitle\)/,
  );
  const white = [255, 255, 255];
  const subtitleOverWhite = over(rgbAlpha(tokens.get('--subtitle')), white);
  const heroHoverBg = over(rgbAlpha(tokens.get('--screen-hover')), subtitleOverWhite);
  const heroRatio = contrast(hex(tokens.get('--subtitle-text')), heroHoverBg);
  assert.ok(heroRatio >= 4.5, `.hero__btn:hover contrast over pure white is ${heroRatio.toFixed(2)}:1`);

  // 3. Full-window player off-state toggles and chapter title over --screen-shade on pure white
  const offToggle = rule('.controls__btn[aria-pressed="false"]') ?? '';
  assert.doesNotMatch(offToggle, /opacity:\s*0\.55/);
  assert.match(offToggle, /opacity:\s*1\b/);
  assert.match(offToggle, /color:\s*var\(--screen-text-muted\)/);
  const chapter = rule('.controls__chapter') ?? '';
  assert.match(chapter, /color:\s*var\(--screen-text-muted\)/);

  const shadeOverWhite = over(rgbAlpha(tokens.get('--screen-shade')), white);
  const mutedOnShade = over(rgbAlpha(tokens.get('--screen-text-muted')), shadeOverWhite);
  const playerRatio = contrast(mutedOnShade, shadeOverWhite);
  assert.ok(playerRatio >= 4.5, `player off-state toggle and chapter contrast over --screen-shade on white is ${playerRatio.toFixed(2)}:1`);
});

test('home hero copy paints a --screen-shade dark-glass backdrop so eyebrow, title, and details keep 4.5:1+ contrast over a white poster', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  const cleanTokens = tokensCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const rootStart = cleanTokens.indexOf(':root {');
  assert.notEqual(rootStart, -1);
  let depth = 0;
  let open = -1;
  let rootBody = '';
  for (let i = rootStart; i < cleanTokens.length; i++) {
    if (cleanTokens[i] === '{') {
      if (depth++ === 0) open = i;
    } else if (cleanTokens[i] === '}' && --depth === 0) {
      rootBody = cleanTokens.slice(open + 1, i);
      break;
    }
  }
  const tokens = new Map();
  for (const m of rootBody.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) tokens.set(m[1], m[2].trim());

  const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const rgbAlpha = (v) => {
    const m = v.match(/rgb\((\d+) (\d+) (\d+) \/ ([\d.]+)\)/);
    assert.ok(m, `expected rgb(... / alpha), got ${v}`);
    return { rgb: [m[1], m[2], m[3]].map(Number), alpha: Number(m[4]) };
  };
  const over = ({ rgb, alpha }, ground) => rgb.map((c, i) => c * alpha + ground[i] * (1 - alpha));
  const luminance = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrast = (a, b) => {
    const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };

  const hero = rule('.hero') ?? '';
  const heroCopy = rule('.hero__copy') ?? '';
  const heroEyebrow = rule('.hero__eyebrow') ?? '';
  const heroTitle = rule('.hero__title') ?? '';
  const heroMeta = rule('.hero__meta') ?? '';

  assert.match(hero, /color:\s*var\(--subtitle-text\)/, '.hero must set white text via --subtitle-text');
  assert.match(hero, /height:\s*max-content/, '.hero must expand to max-content so wrapped copy never clips at 200% zoom');
  assert.doesNotMatch(heroTitle, /(?:^|;)\s*color\s*:/, '.hero__title inherits --subtitle-text from .hero');
  assert.match(heroEyebrow, /color:\s*var\(--screen-text-muted\)/);
  assert.match(heroMeta, /color:\s*var\(--screen-text-muted\)/);

  const bgMatch = heroCopy.match(/background:\s*var\((--[\w-]+)\)/);
  assert.ok(bgMatch, '.hero__copy must paint a dark-glass backdrop token');
  assert.equal(bgMatch[1], '--screen-shade');
  assert.match(heroCopy, /backdrop-filter:\s*blur\(var\(--surface-blur\)\)/);
  assert.match(heroCopy, /box-sizing:\s*border-box/);

  const white = [255, 255, 255];
  const backdropOverWhite = over(rgbAlpha(tokens.get(bgMatch[1])), white);
  const mutedOnBackdrop = over(rgbAlpha(tokens.get('--screen-text-muted')), backdropOverWhite);
  const titleColor = hex(tokens.get('--subtitle-text'));

  const mutedRatio = contrast(mutedOnBackdrop, backdropOverWhite);
  const titleRatio = contrast(titleColor, backdropOverWhite);
  assert.ok(mutedRatio >= 4.5, `.hero__eyebrow and .hero__meta contrast over ${bgMatch[1]} on white is ${mutedRatio.toFixed(2)}:1`);
  assert.ok(titleRatio >= 4.5, `.hero__title contrast over ${bgMatch[1]} on white is ${titleRatio.toFixed(2)}:1`);
});

test('Browse page notices stay reachable on Tab/Ctrl+L focus, hide only while editing #address, and are not wrapped in <label>', () => {
  const main = read('main.js');

  // 1. .urlbar__field is a <div> (not <label>), keeping #page-notice and .notice__action as direct descendants.
  assert.doesNotMatch(html, /<label[^>]*class="urlbar__field/);
  const fieldStart = html.indexOf('<div class="urlbar__field glass">');
  assert.notEqual(fieldStart, -1, 'expected <div class="urlbar__field glass">');
  const field = html.slice(fieldStart, html.indexOf('</div>', fieldStart));
  assert.match(field, /id="address"/);
  assert.match(field, /id="page-notice"/);
  assert.match(field, /class="notice__action"/);

  // 2. CSS hides .notice only when .urlbar__field has [data-editing], not whenever .urlbar__input has :focus.
  assert.equal(rule('.urlbar__input:focus ~ .notice'), null);
  assert.match(rule('.urlbar__field[data-editing] .notice') ?? '', /display:\s*none/);

  // 3. main.js forwards clicks on .urlbar__field outside #page-notice to #address, without the label preventDefault workaround.
  assert.doesNotMatch(main, /notice\.addEventListener\('click',\s*\(e\)\s*=>\s*e\.preventDefault\(\)\)/);
  assert.match(main, /addressField\.addEventListener\('click',\s*\(e\)\s*=>\s*\{[\s\S]*?if \(e\.target === address \|\| notice\.contains\(e\.target\)\) return;[\s\S]*?address\.focus\(\);/);

  // 4. data-editing is set on #address input, and cleared on blur, Escape (browsing & home), submit, and showNotice().
  assert.match(main, /function setAddressEditing\(editing\)\s*\{\s*addressField\.toggleAttribute\('data-editing',\s*editing\);/);
  const showNoticeBlock = main.slice(main.indexOf('function showNotice('), main.indexOf('function hideNotice('));
  assert.match(showNoticeBlock, /setAddressEditing\(false\)/);

  const submitStart = main.indexOf("document.getElementById('address-form').addEventListener('submit'");
  const keydownStart = main.indexOf("document.addEventListener('keydown'", submitStart);
  const addressEventsBlock = main.slice(submitStart, keydownStart);
  assert.match(addressEventsBlock, /addEventListener\('submit'[\s\S]*?setAddressEditing\(false\)/);
  assert.match(addressEventsBlock, /address\.addEventListener\('input'[\s\S]*?setAddressEditing\(true\)/);
  assert.match(addressEventsBlock, /address\.addEventListener\('blur',\s*\(\)\s*=>\s*setAddressEditing\(false\)\)/);

  const keydownBlock = main.slice(keydownStart, main.indexOf('\naddress.focus();', keydownStart));
  // Ctrl+L focuses and selects #address without setting data-editing
  const ctrlLBlock = keydownBlock.slice(0, keydownBlock.indexOf("e.key.toLowerCase() === 'f'"));
  assert.match(ctrlLBlock, /address\.focus\(\)/);
  assert.doesNotMatch(ctrlLBlock, /setAddressEditing\(true\)/);
  // Escape clears data-editing on both browsing and home paths
  const escBlock = keydownBlock.slice(keydownBlock.indexOf("e.key === 'Escape'"));
  assert.equal((escBlock.match(/setAddressEditing\(false\)/g) ?? []).length, 2);

  // 5. modalStack includes [toasts, topHeader] in auxRegions and dismiss(toast) restores focus via modals.focusTop().
  const modalConfig = main.slice(main.indexOf('const modals = modalStack('), main.indexOf("document.addEventListener('keydown', (e) => modals.handleKeydown(e), true)"));
  assert.match(modalConfig, /auxRegions:\s*\[toasts,\s*topHeader\]/);

  const dismissBlock = main.slice(main.indexOf('function dismiss(toast)'), main.indexOf('function sayInNotice('));
  assert.match(dismissBlock, /else if \(modals\.size > 0\) modals\.focusTop\(\)/);
  assert.doesNotMatch(dismissBlock, /else if \(!player\.hidden\) playerVideo\.focus\(\)/);
});

test('subtitle swatches, off-state ad-blocker shield, and unchecked Make subtitles switch meet 3:1+ contrast across all themes', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  const extractBlock = (src, selector) => {
    const start = src.indexOf(`${selector} {`);
    assert.notEqual(start, -1, `no block for ${selector}`);
    let depth = 0;
    let open = -1;
    for (let i = start; i < src.length; i++) {
      if (src[i] === '{') {
        if (depth++ === 0) open = i;
      } else if (src[i] === '}' && --depth === 0) {
        const out = new Map();
        const clean = src.slice(open + 1, i).replace(/\/\*[\s\S]*?\*\//g, '');
        for (const m of clean.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
        return out;
      }
    }
    throw new Error(`unclosed block for ${selector}`);
  };
  const extractNested = (src, atRule, selector) => {
    const at = src.indexOf(atRule);
    assert.notEqual(at, -1, `no ${atRule}`);
    return extractBlock(src.slice(at), selector);
  };
  const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const rgbAlpha = (v) => {
    const m = v.match(/rgb\((\d+) (\d+) (\d+) \/ ([\d.]+)\)/);
    return { rgb: [m[1], m[2], m[3]].map(Number), alpha: Number(m[4]) };
  };
  const over = ({ rgb, alpha }, ground) => rgb.map((c, i) => c * alpha + ground[i] * (1 - alpha));
  const luminance = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrast = (a, b) => {
    const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };
  const resolveToken = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      value = theme.get(value.slice(4, -1).trim());
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };
  const compositeColor = (raw, ground, opacity = 1) => {
    const base = raw.startsWith('#') ? { rgb: hex(raw), alpha: 1 } : rgbAlpha(raw);
    return over({ rgb: base.rgb, alpha: base.alpha * opacity }, ground);
  };

  // 1. Subtitle swatches: muted border + inset --subtitle-outline hairline
  const swatchRule = rule('.swatch') ?? '';
  const swatchBorderToken = swatchRule.match(/border\s*:\s*[\d.]+px\s+solid\s+var\((--[\w-]+)\)/)?.[1];
  assert.equal(swatchBorderToken, '--muted', '.swatch unselected border must use var(--muted)');
  assert.match(swatchRule, /box-shadow\s*:\s*inset\s+0\s+0\s+0\s+1px\s+var\(--subtitle-outline\)/);

  // 2. Off-state Browse ad-blocker shield: no svg opacity dimming + ::after diagonal slash in var(--muted)
  const shieldOffSvgRule = rule('.page-shield--off svg');
  const shieldSvgOpacity = Number(shieldOffSvgRule?.match(/opacity\s*:\s*([\d.]+)/)?.[1] ?? 1);
  assert.equal(shieldSvgOpacity, 1, '.page-shield--off svg must not dim opacity below 1');
  const shieldSlashRule = rule('.page-shield--off::after') ?? '';
  const shieldSlashToken = shieldSlashRule.match(/background\s*:\s*var\((--[\w-]+)\)/)?.[1];
  assert.equal(shieldSlashToken, '--muted', '.page-shield--off::after must use var(--muted)');
  assert.match(shieldSlashRule, /content\s*:\s*""/);
  assert.match(shieldSlashRule, /rotate\(/);
  assert.match(shieldSlashRule, /pointer-events\s*:\s*none/);
  assert.match(html, /id="page-shield"[^>]*>.*<span class="page-count num" hidden><\/span>/);

  // 3. Unchecked Make subtitles switch: 1.5px solid var(--muted) border
  const checkRule = rule('.paste-subs__check') ?? '';
  const checkBorderMatch = checkRule.match(/border\s*:\s*([\d.]+)px\s+solid\s+var\((--[\w-]+)\)/);
  assert.ok(checkBorderMatch, '.paste-subs__check must declare a tokenized solid border');
  assert.ok(Number(checkBorderMatch[1]) >= 1.5);
  assert.equal(checkBorderMatch[2], '--muted', '.paste-subs__check unchecked border must use var(--muted)');

  // 4. Verify >= 3:1 non-text contrast across all four theme entry paths
  const day = extractBlock(tokensCss, ':root');
  const nightSystem = extractNested(tokensCss, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="day"])');
  const nightPicked = extractBlock(tokensCss, ':root[data-theme="night"]');
  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    const bg = hex(resolveToken(theme, '--bg'));
    const surface = over(rgbAlpha(resolveToken(theme, '--surface')), bg);
    const wash = rgbAlpha(resolveToken(theme, '--wash'));
    const washOverBg = over(wash, bg);
    const washOverSurface = over(wash, surface);

    const swatchRatio = contrast(compositeColor(resolveToken(theme, swatchBorderToken), washOverBg), washOverBg);
    assert.ok(swatchRatio >= 3, `${name}: .swatch border on .styles__lang is ${swatchRatio.toFixed(2)}:1`);

    const shieldIconRatio = contrast(compositeColor(resolveToken(theme, '--muted'), bg, shieldSvgOpacity), bg);
    assert.ok(shieldIconRatio >= 3, `${name}: .page-shield--off svg on --bg is ${shieldIconRatio.toFixed(2)}:1`);

    const shieldSlashRatio = contrast(compositeColor(resolveToken(theme, shieldSlashToken), bg), bg);
    assert.ok(shieldSlashRatio >= 3, `${name}: .page-shield--off::after on --bg is ${shieldSlashRatio.toFixed(2)}:1`);

    const checkRatio = contrast(compositeColor(resolveToken(theme, checkBorderMatch[2]), washOverSurface), washOverSurface);
    assert.ok(checkRatio >= 3, `${name}: .paste-subs__check border on .paste-subs is ${checkRatio.toFixed(2)}:1`);
  }
});

test('railed sidebar place labels stay in the accessibility tree and #place-library badge adds screen-reader context', () => {
  const main = read('main.js');
  const rules = [];
  for (const [, selectors, body] of css.matchAll(/([^{}@]+)\{([^{}]*)\}/g)) {
    rules.push({
      selectors: selectors.split(',').map((s) => s.trim()).filter(Boolean),
      body: body.trim(),
    });
  }

  // 1. body.railed .side__place > span:not(.side__badge) never hides via visibility: hidden or display: none,
  //    and uses visually-hidden clipping instead.
  const railedLabelRules = rules.filter((r) => r.selectors.includes('body.railed .side__place > span:not(.side__badge)'));
  assert.ok(railedLabelRules.length > 0, 'expected a rule for body.railed .side__place > span:not(.side__badge)');
  const combinedLabelBody = railedLabelRules.map((r) => r.body).join('\n');
  assert.doesNotMatch(combinedLabelBody, /visibility\s*:\s*hidden/);
  assert.doesNotMatch(combinedLabelBody, /display\s*:\s*none/);
  for (const decl of [
    /position\s*:\s*absolute/,
    /width\s*:\s*1px/,
    /height\s*:\s*1px/,
    /overflow\s*:\s*hidden/,
    /clip-path\s*:\s*inset\(50%\)/,
    /white-space\s*:\s*nowrap/,
  ]) {
    assert.match(combinedLabelBody, decl, `body.railed .side__place > span:not(.side__badge) must declare ${decl}`);
  }

  // 2. .side__name, .side__sources, and .side__library continue hiding cleanly under body.railed.
  for (const selector of ['body.railed .side__name', 'body.railed .side__sources', 'body.railed .side__library']) {
    const matched = rules.filter((r) => r.selectors.includes(selector)).map((r) => r.body).join('\n');
    assert.match(matched, /opacity\s*:\s*0/, `${selector} should fade out`);
    assert.match(matched, /visibility\s*:\s*hidden/, `${selector} should hide with visibility: hidden`);
  }

  // 3. .sr-only utility class exists and visually clips without removing from the accessibility tree.
  const srOnly = rule('.sr-only') ?? '';
  assert.doesNotMatch(srOnly, /visibility\s*:\s*hidden/);
  assert.doesNotMatch(srOnly, /display\s*:\s*none/);
  for (const decl of [
    /position\s*:\s*absolute/,
    /width\s*:\s*1px/,
    /height\s*:\s*1px/,
    /overflow\s*:\s*hidden/,
    /clip-path\s*:\s*inset\(50%\)/,
    /white-space\s*:\s*nowrap/,
  ]) {
    assert.match(srOnly, decl, `.sr-only must declare ${decl}`);
  }

  // 4. #place-library separates "Library" from .side__badge and countRunning() appends .sr-only context.
  assert.match(html, /id="place-library"[^>]*><svg aria-hidden="true"><use href="#i-library"\/><\/svg><span>Library<\/span> <span class="side__badge num" hidden><\/span><\/button>/);
  const countRunningBlock = main.slice(main.indexOf('function countRunning()'), main.indexOf('function showTitles()'));
  assert.match(countRunningBlock, /span\('sr-only',\s*runningBadgeSuffix\(running\)\)/);
});

test('inline-icon carries role="img" and all static and dynamic decorative SVGs carry aria-hidden="true"', () => {
  const main = read('main.js');

  // 1. Inline sync icon in Player Subtitles Timing instructions has role="img" and aria-label="Said now".
  const inlineIcons = [...html.matchAll(/<svg\b[^>]*class="[^"]*\binline-icon\b[^"]*"[^>]*>/g)].map((m) => m[0]);
  assert.equal(inlineIcons.length, 1, 'expected one .inline-icon SVG in index.html');
  assert.match(inlineIcons[0], /\brole="img"/);
  assert.match(inlineIcons[0], /\baria-label="Said now"/);

  // 2. Every exposed decorative <svg> in index.html carries aria-hidden="true".
  const cleanHtml = html.replace(/<!--[\s\S]*?-->/g, '');
  const voidTags = new Set(['area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'param', 'source', 'track', 'wbr']);
  const stack = [];
  const exposedMissing = [];
  for (const match of cleanHtml.matchAll(/<(\/?)([a-zA-Z][\w-]*)([^>]*)>/g)) {
    const [, closing, rawTag, attrs] = match;
    const tag = rawTag.toLowerCase();
    const selfClosing = /\/\s*$/.test(attrs) || voidTags.has(tag);
    if (closing) {
      for (let i = stack.length - 1; i >= 0; i--) {
        if (stack[i].tag === tag) {
          stack.length = i;
          break;
        }
      }
      continue;
    }
    const ancestorHidden = stack.some((entry) => entry.hidden);
    const hasAriaHidden = /\baria-hidden="true"/.test(attrs);
    if (tag === 'svg') {
      const isMeaningfulImg = /\brole="img"/.test(attrs) && /\baria-label="[^"]+"/.test(attrs);
      if (!isMeaningfulImg && !ancestorHidden && !hasAriaHidden) {
        exposedMissing.push(match[0]);
      }
    }
    if (!selfClosing) {
      stack.push({ tag, hidden: hasAriaHidden });
    }
  }
  assert.deepEqual(exposedMissing, [], `decorative <svg> elements missing aria-hidden="true": ${exposedMissing.join(', ')}`);

  // 3. main.js routes dynamic decorative icons through iconMarkup(id) with aria-hidden="true".
  assert.match(main, /function iconMarkup\(id\)\s*\{\s*return `<svg aria-hidden="true"><use href="#\$\{id\}"\/><\/svg>`;\s*\}/);
  assert.match(main, /remove\.innerHTML = iconMarkup\('i-close'\);/);
  assert.match(main, /close\.innerHTML = iconMarkup\('i-close'\);/);
  assert.match(main, /button\.innerHTML = iconMarkup\(icon\);/);
  const rawSvgLiterals = [...main.matchAll(/<svg\b[^>]*>/g)].map((m) => m[0]);
  assert.deepEqual(rawSvgLiterals, ['<svg aria-hidden="true">'], 'all dynamic SVGs in main.js must come from iconMarkup()');
});

test('desktop chrome, controls, and timeline lanes use scalable min-heights, rem tracks, and non-clipping vertical overflow', () => {
  // 1. Body grid rows and titlebar/bar/sheet offsets scale with --control-height
  const bodyRule = rule('body') ?? '';
  assert.match(bodyRule, /grid-template-rows:\s*minmax\(var\(--titlebar-height\),\s*auto\)\s+minmax\(0,\s*1fr\)/);
  assert.match(css, /--titlebar-height:\s*max\(var\(--space-5\),\s*var\(--control-height\)\)/);
  assert.match(css, /--bar-row:\s*calc\(var\(--control-height\) \+ var\(--space-1\) \* 2\)/);
  assert.match(rule('body.browsing:not(.showing-downloads)') ?? '', /--sheet-top:\s*calc\(var\(--titlebar-height\) \+ var\(--bar-row\)\)/);

  // 2. Text-bearing chrome, control, tab, and timeline containers use min-height (no fixed height)
  const rulesBySelector = new Map();
  for (const [, rawSelectors, body] of css.matchAll(/([^{}@]+)\{([^{}]*)\}/g)) {
    const key = rawSelectors.replace(/\s+/g, ' ').trim();
    rulesBySelector.set(key, `${rulesBySelector.get(key) ?? ''}\n${body}`);
  }

  const scalableContainers = [
    '.top',
    '.side__brand',
    '.side__place',
    '.side__source',
    '.side__badge',
    'body.railed .side__badge',
    '.hero__btn',
    '.sheet__head',
    '.select',
    '.field',
    '.seg button',
    '.find',
    '.chip',
    '.viewer__top',
    '.controls__play, .controls__btn',
    '.tabs__tab',
    '.player__back, .player__action',
    '.player:not(.player--full) :is(.controls__text, .controls__speed)',
    'body.browsing .urlbar__field',
    '.page-count',
    '.notice',
    '.tab',
    '.cut__name',
    '.cut__btn',
    '.cut__ruler',
    '.cut__chapters',
    '.cut__lines',
    '.cut__clips',
    '.clips__export',
    '.look__picture',
    '.downloads__add',
    '.clip-transport__extras .controls__btn',
    '.clip-card .cut__name',
  ];

  for (const selector of scalableContainers) {
    const body = rulesBySelector.get(selector);
    assert.ok(body, `expected CSS rule for ${selector}`);
    assert.match(body, /(?<![\w-])min-height\s*:/, `${selector} must declare min-height`);
    assert.doesNotMatch(body, /(?<![\w-])height\s*:/, `${selector} must not lock a fixed height`);
  }

  // The lanes drawn on a canvas keep a fixed height: with only a min-height, a canvas as wide as the timeline takes
  // its bitmap's shape and the timeline grows over the window.
  assert.match(html, /<canvas[^>]*\bclass="cut__lane cut__pictures"/);
  assert.match(rulesBySelector.get('.cut__pictures') ?? '', /(?<![\w-])height\s*:\s*var\(--picture\)/);
  assert.match(rulesBySelector.get('.cut__soundlane') ?? '', /(?<![\w-])height\s*:\s*var\(--sound\)/);

  // 3. Timeline text lane height tokens scale in rem
  const cutRule = rule('.cut') ?? '';
  for (const laneVar of ['--ruler', '--chapters', '--lines', '--clips']) {
    const m = cutRule.match(new RegExp(`${laneVar}\\s*:\\s*([^;]+);`));
    assert.ok(m, `.cut must declare ${laneVar}`);
    assert.match(m[1].trim(), /rem\b/, `.cut ${laneVar} must use rem units, got "${m[1].trim()}"`);
  }

  // 4. Text-bearing wrappers relax vertical overflow: hidden clipping
  assert.doesNotMatch(rule('.side') ?? '', /(?<![\w-])overflow\s*:\s*hidden\b/);
  assert.match(rule('.side') ?? '', /overflow-y\s*:\s*auto\b/);
  assert.doesNotMatch(rule('.tabstrip__tabs') ?? '', /(?<![\w-])overflow\s*:\s*hidden\b/);
  assert.doesNotMatch(rule('.cut__lane') ?? '', /(?<![\w-])overflow\s*:\s*hidden\b/);
  assert.doesNotMatch(rulesBySelector.get('.cut__ruler') ?? '', /(?<![\w-])overflow\s*:\s*hidden\b/);
});

test('player seek bar, timeline chapters, and clip pills meet 24px minimum target sizes including multi-row lanes', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  const space3 = Number(tokensCss.match(/--space-3\s*:\s*(\d+)px/)?.[1]);
  assert.ok(space3 >= 24, `expected --space-3 >= 24px, got ${space3}`);

  // 1. .controls__seek uses var(--space-3) (24px) while keeping its 4px visual track centered
  const seekRule = rule('.controls__seek') ?? '';
  assert.match(seekRule, /height:\s*var\(--space-3\)/);
  const trackRule = rule('.controls__seek::before, .controls__buffered, .controls__played') ?? '';
  assert.match(trackRule, /top:\s*50%/);
  assert.match(trackRule, /height:\s*4px/);
  assert.match(trackRule, /margin-top:\s*-2px/);

  // 2. .cut lane tokens give >= 24px per chapter and per clip row (at 16px root)
  const cutRule = rule('.cut') ?? '';
  const chaptersRem = Number(cutRule.match(/--chapters\s*:\s*([\d.]+)rem/)?.[1]);
  const clipsRem = Number(cutRule.match(/--clips\s*:\s*([\d.]+)rem/)?.[1]);
  assert.ok(chaptersRem * 16 - 4 >= 24, `expected chapter button height >= 24px, got ${chaptersRem * 16 - 4}px`);
  assert.ok(clipsRem * 16 - 1 >= 24, `expected clip row height >= 24px, got ${clipsRem * 16 - 1}px`);

  // 3. .cut__clips scales its min-height by var(--rows, 1) so multi-row overlapping clips stay >= 24px tall
  assert.match(rule('.cut__clips') ?? '', /min-height:\s*calc\(var\(--clips\)\s*\*\s*var\(--rows,\s*1\)\)/);

  // 4. .cut__chapter and .cut__other enforce >= 24px min-width/min-height and visible :focus-visible outlines
  const chapterRule = rule('.cut__chapter') ?? '';
  assert.match(chapterRule, /min-width:\s*24px/);
  assert.match(chapterRule, /min-height:\s*24px/);
  const chapterFocus = rule('.cut__chapter:focus-visible') ?? '';
  assert.match(chapterFocus, /outline:\s*2px solid var\(--focus\)/);

  const otherRule = rule('.cut__other') ?? '';
  assert.match(otherRule, /min-width:\s*24px/);
  assert.match(otherRule, /min-height:\s*24px/);
  const otherFocus = rule('.cut__other:focus-visible') ?? '';
  assert.match(otherFocus, /outline:\s*2px solid var\(--focus\)/);
});

test('timeline chapters and clips expose roving tabindex and ArrowLeft/ArrowRight/Home/End keyboard navigation', () => {
  const main = read('main.js');

  // 1. #cut-chapters is not aria-hidden so its buttons are reachable and exposed to assistive technology
  const chaptersLane = html.match(/<div[^>]*id="cut-chapters"[^>]*>/)?.[0] ?? '';
  assert.ok(chaptersLane, 'expected #cut-chapters in index.html');
  assert.doesNotMatch(chaptersLane, /\baria-hidden="true"/);

  // 2. drawChapters() and drawClipsLane() do not hardcode el.tabIndex = -1 and use applyRovingTabIndex
  const drawChaptersBlock = main.slice(main.indexOf('function drawChapters()'), main.indexOf('function showChapterClips()'));
  assert.doesNotMatch(drawChaptersBlock, /el\.tabIndex\s*=\s*-1/);
  assert.match(drawChaptersBlock, /applyRovingTabIndex\(/);

  const drawClipsBlock = main.slice(main.indexOf('function drawClipsLane()'), main.indexOf('function drawRegion()'));
  assert.doesNotMatch(drawClipsBlock, /el\.tabIndex\s*=\s*-1/);
  assert.match(drawClipsBlock, /applyRovingTabIndex\(/);

  // 3. Player capture-phase keydown wires moveRovingFocus for both #cut-chapters and #cut-clips
  assert.match(main, /e\.target\.closest\('#cut-chapters \.cut__chapter'\)[\s\S]*?moveRovingFocus\(/);
  assert.match(main, /e\.target\.closest\('#cut-clips \.cut__other'\)[\s\S]*?moveRovingFocus\(/);

  // 4. Behavioral check of rovingIndex, applyRovingTabIndex, and moveRovingFocus
  assert.equal(rovingIndex(3, 0, 'ArrowRight'), 1);
  assert.equal(rovingIndex(3, 2, 'ArrowRight'), 0);
  assert.equal(rovingIndex(3, 0, 'ArrowLeft'), 2);
  assert.equal(rovingIndex(3, 1, 'Home'), 0);
  assert.equal(rovingIndex(3, 0, 'End'), 2);
  assert.equal(rovingIndex(3, 0, 'Enter'), null);
  assert.equal(rovingIndex(0, 0, 'ArrowRight'), null);

  let focused = null;
  const items = [0, 1, 2].map((i) => ({
    id: `item-${i}`,
    tabIndex: -1,
    focus() {
      focused = this;
    },
  }));
  assert.equal(applyRovingTabIndex(items, 1), 1);
  assert.deepEqual(items.map((el) => el.tabIndex), [-1, 0, -1]);

  assert.equal(moveRovingFocus(items, items[1], 'ArrowRight'), true);
  assert.equal(focused, items[2]);
  assert.deepEqual(items.map((el) => el.tabIndex), [-1, -1, 0]);

  assert.equal(moveRovingFocus(items, items[2], 'Home'), true);
  assert.equal(focused, items[0]);
  assert.deepEqual(items.map((el) => el.tabIndex), [0, -1, -1]);

  assert.equal(moveRovingFocus(items, items[0], 'End'), true);
  assert.equal(focused, items[2]);
  assert.deepEqual(items.map((el) => el.tabIndex), [-1, -1, 0]);

  assert.equal(moveRovingFocus(items, items[2], 'ArrowLeft'), true);
  assert.equal(focused, items[1]);
  assert.deepEqual(items.map((el) => el.tabIndex), [-1, 0, -1]);
});

test('main.js wires shared side-sheet focus lifecycle, passive offerMedia, and speed popover focus restoration', () => {
  const main = read('main.js');

  // 1. onePanel is configured with panel resolver, modal fallback, and alwaysRestore
  const panelsBlock = main.slice(main.indexOf('const panels = onePanel('), main.indexOf('const settingsButton ='));
  assert.match(panelsBlock, /panels:\s*\(name\)\s*=>/);
  assert.match(panelsBlock, /modals\.focusTop\(\)/);
  assert.match(panelsBlock, /alwaysRestore:\s*\(\)\s*=>\s*modals\.size\s*>\s*0/);

  // 2. drawSettings no longer duplicates focus restoration with settingsOpener
  assert.doesNotMatch(main, /\blet settingsOpener\b/);

  // 3. offerMedia() opens #media-panel passively without stealing focus
  const offerBlock = main.slice(main.indexOf('function offerMedia()'), main.indexOf('function roomForPanel()'));
  assert.match(offerBlock, /openMedia\(true,\s*\{\s*focus:\s*false\s*\}\)/);

  // 4. openSpeeds(false) delegates focus restoration to restorePopoverFocus
  const speedBlock = main.slice(main.indexOf('function openSpeeds('), main.indexOf("playerSpeedButton.addEventListener('click'"));
  assert.match(speedBlock, /restorePopoverFocus\(\{\s*panel:\s*playerSpeedPanel,\s*trigger:\s*playerSpeedButton,\s*wasOpen,\s*active\s*\}\)/);
});

test('viewer, player, full-window toggle, and download row template expose expected ARIA semantics', () => {
  const viewerTag = html.match(/<div[^>]*id="viewer"[^>]*>/)?.[0] ?? '';
  assert.ok(viewerTag, 'expected #viewer in index.html');
  assert.match(viewerTag, /aria-labelledby="viewer-title"/);
  assert.doesNotMatch(viewerTag, /\baria-label=/);

  const playerTag = html.match(/<div[^>]*id="player"[^>]*>/)?.[0] ?? '';
  assert.ok(playerTag, 'expected #player in index.html');
  assert.match(playerTag, /aria-labelledby="player-title"/);
  assert.doesNotMatch(playerTag, /\baria-label=/);

  const fullBtn = html.match(/<button[^>]*id="player-full"[^>]*>/)?.[0] ?? '';
  assert.ok(fullBtn, 'expected #player-full in index.html');
  assert.match(fullBtn, /aria-pressed="false"/);
  assert.match(fullBtn, /aria-label="Full window \(F\)"/);

  const rowTpl = html.slice(html.indexOf('id="row-template"'), html.indexOf('</template>', html.indexOf('id="row-template"')));
  const rowTitleBtn = rowTpl.match(/<button[^>]*class="row__title"[^>]*>/)?.[0] ?? '';
  assert.ok(rowTitleBtn, 'expected .row__title button in #row-template');
  assert.match(rowTitleBtn, /\bdisabled\b/);
});

test('Library header wraps cleanly and lets .find shrink to fit narrow or 200%-scaled columns', () => {
  const head = rule('.downloads__head') ?? '';
  assert.match(head, /flex-wrap:\s*wrap\b/, '.downloads__head must wrap controls onto multiple lines');
  assert.match(head, /gap:\s*var\(--space-/, '.downloads__head must keep consistent spacing when wrapped');

  const find = rule('.find') ?? '';
  assert.doesNotMatch(find, /width:\s*min\(\s*240px,\s*50%\s*\)/, '.find must not cap width at a rigid 50%');

  const headFind = rule('.downloads__head .find') ?? '';
  assert.doesNotMatch(headFind, /flex:\s*none\b/, '.downloads__head .find must not lock flex: none');
  assert.match(headFind, /flex:\s*1\s+1\b/, '.downloads__head .find must flex to fit available space');
  assert.match(headFind, /min-width:\s*0\b/, '.downloads__head .find must allow shrinking to min-width: 0');
});

test('narrow rem media query stacks standard and clip-editing player layouts and wraps tabs without ellipsis clipping', () => {
  const remMediaBlocks = [...css.matchAll(/@media\s*\(\s*max-width:\s*\d+(?:\.\d+)?rem\s*\)\s*\{([\s\S]*?)\n\}/g)].map((m) => m[1]);
  assert.ok(remMediaBlocks.length > 0, 'expected at least one rem-based max-width media query');
  const combined = remMediaBlocks.join('\n');

  // 1. Standard player body stacks into a single column with vertical scrolling
  assert.match(
    combined,
    /\.player:not\(\.player--full\)\s+\.player__body\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/,
    'standard player body must stack to one column at narrow rem breakpoint'
  );
  assert.match(
    combined,
    /\.player:not\(\.player--full\)\s+\.player__body\s*\{[^}]*overflow-y:\s*auto\b/,
    'stacked player body must scroll vertically'
  );

  // 2. Clip-editing player body stacks into a single column and resets explicit two-column placements
  assert.match(
    combined,
    /\.player--editing:not\(\.player--full\)\s+\.player__body\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/,
    'clip-editing player body must stack to one column at narrow rem breakpoint'
  );
  assert.match(
    combined,
    /\.player--editing:not\(\.player--full\)\s+:is\(\.player__stage,\s*\.clip-transport,\s*\.cut,\s*\.player__panel\)\s*\{[^}]*grid-column:\s*auto;[^}]*grid-row:\s*auto;/,
    'stacked clip editor must reset explicit grid-column and grid-row placements'
  );

  // 3. Player tabs wrap cleanly, hide horizontal-only .tabs__light, and style selected tab directly
  assert.match(
    combined,
    /\.player\s+\.tabs\s*\{[^}]*flex-wrap:\s*wrap\b/,
    'player tabs must wrap in narrow/scaled layouts'
  );
  assert.match(
    combined,
    /\.player\s+\.tabs__light\s*\{[^}]*display:\s*none\b/,
    'horizontal-only .tabs__light must be hidden when tabs wrap'
  );
  assert.match(
    combined,
    /\.player\s+\.tabs__tab\s*\{[^}]*white-space:\s*normal\b/,
    'wrapped tabs must allow labels to display without nowrap clipping'
  );
  assert.match(
    combined,
    /\.player\s+\.tabs__tab\s*\{[^}]*text-overflow:\s*clip\b/,
    'wrapped tabs must not clip labels with ellipsis'
  );
  assert.match(
    combined,
    /\.player\s+\.tabs__tab\[aria-selected="true"\]\s*\{[^}]*background:\s*var\(--text\)[^}]*color:\s*var\(--bg\)/,
    'selected wrapped tab must be styled directly with --text background and --bg color'
  );
});

test('Export dialog stacks to one column at narrow rem widths and wraps every segmented control without truncation', () => {
  const remMediaBlocks = [...css.matchAll(/@media\s*\(\s*max-width:\s*\d+(?:\.\d+)?rem\s*\)\s*\{([\s\S]*?)\n\}/g)].map((m) => m[1]);
  const combined = remMediaBlocks.join('\n');

  assert.match(
    combined,
    /\.export__form\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/,
    '.export__form must collapse to a single column at narrow rem widths'
  );
  assert.match(
    combined,
    /\.export\s+\.seg\s+button\s*\{[^}]*white-space:\s*normal\b/,
    '.export .seg button must allow label text to wrap at narrow rem widths'
  );
  assert.match(
    combined,
    /\.export\s+\.seg\s+button\s*\{[^}]*text-overflow:\s*clip\b/,
    '.export .seg button must not truncate labels with ellipsis at narrow rem widths'
  );

  // Every segmented group inside .export__form carries seg--wrap, including quality, sound, and together
  const exportForm = html.slice(html.indexOf('<div class="export__form">'), html.indexOf('<p class="export__where"'));
  const segGroups = [...exportForm.matchAll(/<div\b([^>]*\bclass="[^"]*\bseg\b[^"]*"[^>]*)>/g)].map((m) => m[1]);
  assert.ok(segGroups.length >= 10, `expected all export segmented groups, found ${segGroups.length}`);
  for (const attrs of segGroups) {
    assert.match(attrs, /\bclass="[^"]*\bseg--wrap\b/, `export segmented group must include seg--wrap: ${attrs}`);
  }
  for (const id of ['export-quality', 'export-sound', 'export-together']) {
    const tag = exportForm.match(new RegExp(`<div[^>]*id="${id}"[^>]*>`))?.[0] ?? '';
    assert.match(tag, /\bclass="[^"]*\bseg--wrap\b/, `#${id} must include seg--wrap`);
  }
});

test('standalone desktop controls meet 24px minimum target size while inline .ai__link stays unchanged', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  const space3 = Number(tokensCss.match(/--space-3\s*:\s*(\d+)px/)?.[1]);
  assert.ok(space3 >= 24, `expected --space-3 >= 24px, got ${space3}`);

  // 1. Standalone text actions use inline-flex vertical centering and var(--space-3) (24px) min-height
  for (const selector of ['.shelf__all', '.downloads__all', '.notice__action', '.found__more', '#player-delete']) {
    const decls = rule(selector) ?? '';
    assert.ok(decls, `expected ${selector} rule in app.css`);
    assert.match(decls, /display:\s*inline-flex\b/, `${selector} must use display: inline-flex`);
    assert.match(decls, /align-items:\s*center\b/, `${selector} must vertically center its label`);
    assert.match(decls, /min-height:\s*var\(--space-3\)/, `${selector} must enforce min-height: var(--space-3)`);
  }

  // .downloads__all also enforces 24px min-width for short labels like OK, and .tabpanel__headrow inherits it
  const downloadsAll = rule('.downloads__all') ?? '';
  assert.match(downloadsAll, /min-width:\s*var\(--space-3\)/, '.downloads__all must enforce min-width: var(--space-3)');
  const tabpanelAction = rule('.tabpanel__headrow .downloads__all') ?? '';
  assert.doesNotMatch(tabpanelAction, /\bmin-height\s*:/, '.tabpanel__headrow .downloads__all must inherit min-height');
  assert.doesNotMatch(tabpanelAction, /\bmin-width\s*:/, '.tabpanel__headrow .downloads__all must inherit min-width');

  // 2. Inline .ai__link stays untouched so sentence links in Settings remain within line height
  const aiLink = rule('.ai__link') ?? '';
  assert.ok(aiLink, 'expected .ai__link rule in app.css');
  assert.doesNotMatch(aiLink, /\bmin-height\s*:/, '.ai__link must not set a standalone min-height');

  // 3. .row__title meets 24px min-height without flex display so single-line ellipsis truncation keeps working
  const rowTitle = rule('.row__title') ?? '';
  assert.ok(rowTitle, 'expected .row__title rule in app.css');
  assert.match(rowTitle, /min-height:\s*var\(--space-3\)/, '.row__title must enforce min-height: var(--space-3)');
  assert.doesNotMatch(rowTitle, /display:\s*(?:inline-)?flex\b/, '.row__title must not use flex display');
  assert.match(rowTitle, /line-height:\s*max\(var\(--space-3\),\s*var\(--leading-md\)\)/, '.row__title must vertically center text at >= 24px');

  // 4. .paste-subs__toggle and .paste-subs__check meet 24px target height while keeping thumb centered and border intact
  const pasteToggle = rule('.paste-subs__toggle') ?? '';
  assert.match(pasteToggle, /min-height:\s*var\(--space-3\)/, '.paste-subs__toggle must enforce min-height: var(--space-3)');
  const pasteCheck = rule('.paste-subs__check') ?? '';
  assert.match(pasteCheck, /(?<![\w-])height:\s*var\(--space-3\)/, '.paste-subs__check must set height: var(--space-3)');
  assert.match(pasteCheck, /border:\s*1\.5px solid var\(--muted\)/, '.paste-subs__check must keep its 1.5px solid var(--muted) border');
  const pasteThumb = rule('.paste-subs__check::after') ?? '';
  assert.match(pasteThumb, /top:\s*50%/, '.paste-subs__check::after thumb must stay vertically centered');

  // 5. Static HTML placements across Home, Library, browser, and player views
  assert.match(html, /id="page-notice"[^>]*>.*class="notice__action"/);
  assert.match(html, /<button class="found__more"[^>]*>/);
  assert.match(html, /id="own-note"[^>]*>.*<button class="downloads__all"[^>]*>OK<\/button>/);
  assert.match(html, /id="downloads-none"[^>]*>.*<button class="downloads__all"[^>]*id="narrow-clear"/);
  assert.match(html, /<button class="shelf__all\b[^"]*"[^>]*id="recent-all"/);
  assert.match(html, /<button class="row__title"[^>]*>/);
  for (const id of [
    'player-restart',
    'player-making-action',
    'player-fixed-undo',
    'player-translating-action',
    'player-pick-clear',
    'player-highlights-all',
    'player-chapter-clips',
  ]) {
    assert.match(html, new RegExp(`<button class="downloads__all"[^>]*id="${id}"`), `expected .downloads__all on #${id}`);
  }
  assert.match(html, /<button class="ai__link"[^>]*id="player-delete"/);

  // 6. Dynamic standalone placements and preserved inline .ai__link placements in main.js and search.js
  const main = read('main.js');
  const search = read('search.js');
  assert.match(main, /className\s*=\s*'paste-subs__toggle'/);
  assert.match(main, /className\s*=\s*'paste-subs__check'/);
  assert.match(main, /className\s*=\s*'downloads__all export-job__stop'/);
  assert.match(main, /remove\.className\s*=\s*'ai__link'/);
  assert.match(main, /link\.className\s*=\s*'ai__link'/);
  assert.match(search, /className\s*=\s*'downloads__all lines__retry'/);
});

test('windowed seek tracks and fullscreen plateau scrim keep 3:1+ non-text and 4.5:1+ text contrast across all four theme entry paths', () => {
  const tokensCss = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  const extractBlock = (src, selector) => {
    const start = src.indexOf(`${selector} {`);
    assert.notEqual(start, -1, `no block for ${selector}`);
    let depth = 0;
    let open = -1;
    for (let i = start; i < src.length; i++) {
      if (src[i] === '{') {
        if (depth++ === 0) open = i;
      } else if (src[i] === '}' && --depth === 0) {
        const out = new Map();
        const clean = src.slice(open + 1, i).replace(/\/\*[\s\S]*?\*\//g, '');
        for (const m of clean.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
        return out;
      }
    }
    throw new Error(`unclosed block for ${selector}`);
  };
  const extractNested = (src, atRule, selector) => {
    const at = src.indexOf(atRule);
    assert.notEqual(at, -1, `no ${atRule}`);
    return extractBlock(src.slice(at), selector);
  };
  const hex = (h) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const rgbAlpha = (v) => {
    const m = v.match(/rgb\((\d+) (\d+) (\d+) \/ ([\d.]+)\)/);
    assert.ok(m, `expected rgb(... / alpha), got ${v}`);
    return { rgb: [m[1], m[2], m[3]].map(Number), alpha: Number(m[4]) };
  };
  const over = ({ rgb, alpha }, ground) => rgb.map((c, i) => c * alpha + ground[i] * (1 - alpha));
  const luminance = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const contrast = (a, b) => {
    const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };
  const resolveToken = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      value = theme.get(value.slice(4, -1).trim());
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };
  const compositeColor = (raw, ground) => {
    const base = raw.startsWith('#') ? { rgb: hex(raw), alpha: 1 } : rgbAlpha(raw);
    return over(base, ground);
  };
  const pxValue = (theme, expr) => {
    const m = expr.trim().match(/^var\((--[\w-]+)\)$/);
    const raw = m ? resolveToken(theme, m[1]) : expr.trim();
    const px = raw.match(/^([\d.]+)px$/);
    assert.ok(px, `expected px value for ${expr}, got ${raw}`);
    return Number(px[1]);
  };

  // Split top-level comma-separated arguments (respecting parentheses)
  const splitTopLevel = (str) => {
    const out = [];
    let depth = 0;
    let start = 0;
    for (let i = 0; i < str.length; i++) {
      if (str[i] === '(') depth++;
      else if (str[i] === ')') depth--;
      else if (str[i] === ',' && depth === 0) {
        out.push(str.slice(start, i).trim());
        start = i + 1;
      }
    }
    out.push(str.slice(start).trim());
    return out.filter(Boolean);
  };

  // Evaluate a linear-gradient stop position (%, px, or calc(...) with --space-* tokens) into pixels along `heightPx`
  const evalStopPx = (theme, posExpr, heightPx) => {
    const trimmed = posExpr.trim();
    const inner = trimmed.startsWith('calc(') && trimmed.endsWith(')')
      ? trimmed.slice(5, -1).trim()
      : trimmed;
    const expanded = inner.replace(/var\((--[\w-]+)\)/g, (_, tok) => resolveToken(theme, tok));
    const tokens = expanded.match(/[+-]|[\d.]+(?:%|px)/g);
    assert.ok(tokens && tokens.length > 0, `could not parse gradient stop position: ${posExpr}`);
    let total = 0;
    let sign = 1;
    for (const part of tokens) {
      if (part === '+') sign = 1;
      else if (part === '-') sign = -1;
      else if (part.endsWith('%')) total += sign * (parseFloat(part) / 100) * heightPx;
      else if (part.endsWith('px')) total += sign * parseFloat(part);
    }
    return total;
  };

  // Parse a `linear-gradient(to top, ...)` into [{ posPx, color: { rgb, alpha } }, ...] and sample at yPx from bottom
  const sampleGradientColor = (theme, gradientValue, heightPx, yPx) => {
    const m = gradientValue.match(/linear-gradient\(([\s\S]+)\)$/);
    assert.ok(m, `expected linear-gradient(...), got ${gradientValue}`);
    const parts = splitTopLevel(m[1]);
    assert.equal(parts[0], 'to top', `expected "to top" gradient direction, got ${parts[0]}`);
    const rawStops = parts.slice(1);
    assert.ok(rawStops.length >= 2, `expected at least 2 gradient stops, got ${rawStops.length}`);

    const parsed = rawStops.map((stop, idx) => {
      const colorMatch = stop.match(/^(transparent|var\(--[\w-]+\)|#[0-9a-fA-F]{6}|rgb\([^)]+\))(?:\s+([\s\S]+))?$/);
      assert.ok(colorMatch, `could not parse gradient stop: ${stop}`);
      const colorRaw = colorMatch[1];
      const posRaw = colorMatch[2]?.trim();
      const color = colorRaw === 'transparent'
        ? { rgb: [0, 0, 0], alpha: 0 }
        : colorRaw.startsWith('var(')
          ? rgbAlpha(resolveToken(theme, colorRaw.slice(4, -1).trim()))
          : colorRaw.startsWith('#')
            ? { rgb: hex(colorRaw), alpha: 1 }
            : rgbAlpha(colorRaw);
      const posPx = posRaw
        ? evalStopPx(theme, posRaw, heightPx)
        : (idx / (rawStops.length - 1)) * heightPx;
      return { posPx, color };
    });

    if (yPx <= parsed[0].posPx) return parsed[0].color;
    if (yPx >= parsed.at(-1).posPx) return parsed.at(-1).color;
    for (let i = 0; i < parsed.length - 1; i++) {
      const a = parsed[i];
      const b = parsed[i + 1];
      if (yPx >= a.posPx && yPx <= b.posPx) {
        const span = b.posPx - a.posPx;
        const t = span === 0 ? 0 : (yPx - a.posPx) / span;
        return {
          rgb: a.color.rgb.map((c, ch) => c + (b.color.rgb[ch] - c) * t),
          alpha: a.color.alpha + (b.color.alpha - a.color.alpha) * t,
        };
      }
    }
    return parsed.at(-1).color;
  };

  // 1. Windowed seek bar bindings (wide and narrow @media (max-width: 900px) layouts)
  const windowedTrackRule = rule('.player:not(.player--full) .controls__seek::before') ?? '';
  const windowedBufferedRule = rule('.player:not(.player--full) .controls__buffered') ?? '';
  const windowedPlayedRule = rule('.player:not(.player--full) .controls__played') ?? '';
  const trackToken = windowedTrackRule.match(/background:\s*var\((--[\w-]+)\)/)?.[1];
  const bufferedToken = windowedBufferedRule.match(/background:\s*var\((--[\w-]+)\)/)?.[1];
  const playedToken = windowedPlayedRule.match(/background:\s*var\((--[\w-]+)\)/)?.[1];
  assert.equal(trackToken, '--track', 'windowed .controls__seek::before must use var(--track)');
  assert.equal(bufferedToken, '--track-loaded', 'windowed .controls__buffered must use var(--track-loaded)');
  assert.equal(playedToken, '--text', 'windowed .controls__played must use var(--text)');

  // Narrow layout keeps the same windowed controls surface and track tokens
  const narrowStart = css.indexOf('@media (max-width: 900px) {\n  .player:not(.player--full) .controls');
  assert.notEqual(narrowStart, -1, 'expected narrow @media (max-width: 900px) block for windowed controls');
  const narrowBlock = css.slice(narrowStart, css.indexOf('\n}\n', narrowStart));
  assert.doesNotMatch(narrowBlock, /background\s*:/, 'narrow windowed controls must inherit the same --surface and track backgrounds');

  // 2. Fullscreen .controls gradient and track bindings
  const controlsRule = rule('.controls') ?? '';
  const controlsBg = controlsRule.match(/background:\s*([^;]+);/)?.[1]?.trim();
  assert.ok(controlsBg, 'expected background gradient on .controls');
  const fullTrackToken = (rule('.controls__seek::before') ?? '').match(/background:\s*var\((--[\w-]+)\)/)?.[1];
  const fullBufferedToken = (rule('.controls__buffered') ?? '').match(/background:\s*var\((--[\w-]+)\)/)?.[1];
  const fullPlayedToken = (rule('.controls__played') ?? '').match(/background:\s*var\((--[\w-]+)\)/)?.[1];
  assert.equal(fullTrackToken, '--screen-track');
  assert.equal(fullBufferedToken, '--screen-loaded');
  assert.equal(fullPlayedToken, '--accent');

  // 3. Verify WCAG 2.2 contrast across all four theme entry paths
  const day = extractBlock(tokensCss, ':root');
  const nightSystem = extractNested(tokensCss, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="day"])');
  const nightPicked = extractBlock(tokensCss, ':root[data-theme="night"]');
  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    // Windowed mode (wide & narrow): track, buffered, and played over --surface and --bg
    const bg = hex(resolveToken(theme, '--bg'));
    const surface = over(rgbAlpha(resolveToken(theme, '--surface')), bg);
    const playedRgb = hex(resolveToken(theme, playedToken));

    for (const [surfaceName, ground] of [['--surface', surface], ['--bg', bg]]) {
      const trackRgb = compositeColor(resolveToken(theme, trackToken), ground);
      const bufferedRgb = compositeColor(resolveToken(theme, bufferedToken), ground);
      assert.ok(contrast(trackRgb, ground) >= 3, `${name}: windowed ${trackToken} on ${surfaceName} is ${contrast(trackRgb, ground).toFixed(2)}:1`);
      assert.ok(contrast(bufferedRgb, ground) >= 3, `${name}: windowed ${bufferedToken} on ${surfaceName} is ${contrast(bufferedRgb, ground).toFixed(2)}:1`);
      assert.ok(contrast(playedRgb, ground) >= 3, `${name}: windowed ${playedToken} on ${surfaceName} is ${contrast(playedRgb, ground).toFixed(2)}:1`);
      assert.ok(contrast(playedRgb, trackRgb) >= 3, `${name}: windowed ${playedToken} vs ${trackToken} on ${surfaceName} is ${contrast(playedRgb, trackRgb).toFixed(2)}:1`);
      assert.ok(contrast(playedRgb, bufferedRgb) >= 3, `${name}: windowed ${playedToken} vs ${bufferedToken} on ${surfaceName} is ${contrast(playedRgb, bufferedRgb).toFixed(2)}:1`);
    }

    // Fullscreen mode: derive .controls height from CSS tokens (padding-top + seek + gap + row + padding-bottom = 124px)
    const padTop = pxValue(theme, 'var(--space-6)');
    const padBottom = pxValue(theme, 'var(--space-1)');
    const gap = pxValue(theme, 'var(--space-half)');
    const seekHeight = pxValue(theme, 'var(--space-3)');
    const rowHeight = pxValue(theme, 'var(--space-5)');
    const controlsHeight = padTop + seekHeight + gap + rowHeight + padBottom;
    assert.equal(controlsHeight, 124, 'expected 124px fullscreen .controls height');

    // Sample at .controls__row center (28px), .controls__seek center (64px), and .controls__seek:focus-visible top edge (80px)
    const samplePoints = [
      ['.controls__row center (28px)', padBottom + rowHeight / 2],
      ['.controls__seek center (64px)', padBottom + rowHeight + gap + seekHeight / 2],
      ['.controls__seek:focus-visible top edge (80px)', padBottom + rowHeight + gap + seekHeight + 4],
    ];

    for (const [pointLabel, yPx] of samplePoints) {
      const scrimAtY = sampleGradientColor(theme, controlsBg, controlsHeight, yPx);
      for (const [frameName, frameRgb] of [['#000000', [0, 0, 0]], ['#FFFFFF', [255, 255, 255]]]) {
        const effectiveBg = over(scrimAtY, frameRgb);

        for (const token of [fullTrackToken, fullBufferedToken, fullPlayedToken, '--focus-on-dark']) {
          const fg = compositeColor(resolveToken(theme, token), effectiveBg);
          const ratio = contrast(fg, effectiveBg);
          assert.ok(
            ratio >= 3,
            `${name}: fullscreen ${token} at ${pointLabel} over ${frameName} is ${ratio.toFixed(2)}:1 (scrim alpha ${scrimAtY.alpha.toFixed(3)})`,
          );
        }
        for (const token of ['--scrim-text', '--screen-text-muted']) {
          const fg = compositeColor(resolveToken(theme, token), effectiveBg);
          const ratio = contrast(fg, effectiveBg);
          assert.ok(
            ratio >= 4.5,
            `${name}: fullscreen ${token} at ${pointLabel} over ${frameName} is ${ratio.toFixed(2)}:1 (scrim alpha ${scrimAtY.alpha.toFixed(3)})`,
          );
        }
      }
    }
  }
});

test("Home's hero keeps its own track, so a stronger seek bar on the video leaves it as it was", () => {
  assert.match(rule('.hero__btn') ?? '', /border:\s*1px solid var\(--hero-track\)/);
  assert.match(rule('.hero__watched') ?? '', /background:\s*var\(--hero-track\)/);
  const css = readFileSync(new URL('../../design/tokens.css', import.meta.url), 'utf8');
  assert.match(css, /--hero-track:\s*rgb\(255 255 255 \/ 0\.25\);/);
});

test('Find files and Your sites reflow inside @media (max-width: 56rem) without altering wide or page-level Found layouts', () => {
  const remMediaBlocks = [...css.matchAll(/@media\s*\(\s*max-width:\s*56rem\s*\)\s*\{([\s\S]*?)\n\}/g)].map((m) => m[1]);
  assert.ok(remMediaBlocks.length > 0, 'expected @media (max-width: 56rem) blocks in app.css');
  const combined = remMediaBlocks.join('\n');

  // 1. Narrow/200%-scaled Find files header, result rows, PR #429 inline lookup cards, actions, and Your sites
  assert.match(
    combined,
    /body\.finding-files\s+\.main\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/,
    'body.finding-files .main must constrain its grid track to minmax(0, 1fr) at 56rem',
  );
  assert.match(
    combined,
    /\.files__head\s*\{[^}]*flex-wrap:\s*wrap\b/,
    '.files__head must wrap at 56rem',
  );
  assert.match(
    combined,
    /\.files__found\s+\.found__item\s*\{[^}]*flex-wrap:\s*wrap\b[^}]*align-items:\s*flex-start\b/,
    '.files__found .found__item must wrap and align-items: flex-start at 56rem',
  );
  assert.match(
    combined,
    /\.files__found\s+\.found__body\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/,
    '.files__found .found__body must constrain its grid track to minmax(0, 1fr) at 56rem',
  );
  assert.match(
    combined,
    /\.files__found\s+\.found__meta\s*\{[^}]*white-space:\s*normal\b[^}]*overflow-wrap:\s*anywhere\b/,
    '.files__found .found__meta must wrap with overflow-wrap: anywhere at 56rem',
  );
  assert.match(
    combined,
    /\.files__found\s+\.found__state\s*\{[^}]*min-width:\s*0\b/,
    '.files__found .found__state must allow shrinking (min-width: 0) for inline lookup cards at 56rem',
  );
  assert.match(
    combined,
    /\.files__found\s+\.found__state\s+\.card__meta\s*\{[^}]*overflow-wrap:\s*anywhere\b/,
    '.files__found .found__state .card__meta must wrap long URLs at 56rem',
  );
  assert.match(
    combined,
    /\.files__found\s+\.found__state\s+\.choice\s*\{[^}]*box-sizing:\s*border-box\b[^}]*flex-wrap:\s*wrap\b/,
    '.files__found .found__state .choice must wrap cleanly without padding overflow at 56rem',
  );
  assert.match(
    combined,
    /\.files__list\s+\.found__action\s*\{[^}]*flex:\s*1\s+0\s+100%[^}]*justify-content:\s*flex-start\b/,
    '.files__list .found__action must wrap onto a full-width trailing row at 56rem',
  );
  assert.match(
    combined,
    /\.files__site-add\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/,
    '.files__site-add must stack into a single column at 56rem',
  );
  assert.match(
    combined,
    /\.files__site\s*\{[^}]*flex-wrap:\s*wrap\b/,
    '.files__site must wrap at 56rem',
  );
  assert.match(
    combined,
    /\.files__site\s+\.found__name\s*,\s*\.files__site\s+\.found__meta\s*\{[^}]*white-space:\s*normal\b[^}]*overflow-wrap:\s*anywhere\b[^}]*text-overflow:\s*clip\b/,
    '.files__site .found__name and .found__meta must wrap without ellipsis clipping at 56rem',
  );

  // 2. Keep page-level .found__item untouched and preserve wide desktop layout above 56rem
  assert.doesNotMatch(
    combined,
    /(?:^|\n)\s*\.found__item\s*\{/,
    'narrow reflow must stay scoped to .files__found .found__item, not bare .found__item',
  );
  assert.doesNotMatch(rule('.files__head') ?? '', /flex-wrap:\s*wrap\b/, 'wide .files__head must stay single-row');
  assert.match(rule('.files__found .found__icon') ?? '', /width:\s*104px\b/, 'wide thumbnail stays 104px');
  assert.match(rule('.files__found .found__icon') ?? '', /aspect-ratio:\s*16\s*\/\s*9\b/, 'wide thumbnail stays 16:9');
  assert.match(rule('.files__site-add') ?? '', /grid-template-columns:\s*minmax\(0,\s*1fr\)\s+auto\b/, 'wide Your sites form stays two-column');

  // 3. Cover all current Find files row entry paths in files.js (including PR #427 and PR #429)
  const filesJs = read('files.js');
  assert.match(filesJs, /Open in torrent app/);
  assert.match(filesJs, /Open page/);
  assert.match(filesJs, /Save…/);
  assert.match(filesJs, /Open folder/);
  assert.match(filesJs, /files__suggested/);
  assert.match(filesJs, /files__site/);
});

function isCiEnv(env) {
  const raw = env.CI;
  if (raw == null) return false;
  const trimmed = String(raw).trim();
  return trimmed !== '' && trimmed !== '0' && trimmed.toLowerCase() !== 'false';
}

function requireTestToolsEnv(env) {
  const raw = env.CHAYA_REQUIRE_TEST_TOOLS;
  if (raw == null) return false;
  const trimmed = String(raw).trim();
  return trimmed === '1' || trimmed.toLowerCase() === 'true';
}

function resolveChromeBin(env = process.env, existsFn = existsSync) {
  if (Object.prototype.hasOwnProperty.call(env, 'CHROME_PATH') && env.CHROME_PATH !== undefined) {
    const configured = String(env.CHROME_PATH);
    if (configured.trim() === '') {
      throw new Error('CHROME_PATH is set to an empty value; unset it to skip locally or point it to a Chromium binary.');
    }
    if (!existsFn(configured)) {
      throw new Error(`CHROME_PATH points to ${configured}, which does not exist.`);
    }
    return configured;
  }

  const candidates = ['/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser'];
  const found = candidates.find((p) => existsFn(p));
  if (found) return found;

  if (isCiEnv(env) || requireTestToolsEnv(env)) {
    const reason = isCiEnv(env) ? 'CI is set' : 'CHAYA_REQUIRE_TEST_TOOLS=1 is set';
    throw new Error(
      `Headless Chromium binary is required because ${reason}, but CHROME_PATH is unset and none of ${candidates.join(', ')} exist.`,
    );
  }

  return null;
}

test('resolveChromeBin enforces strict CI / CHAYA_REQUIRE_TEST_TOOLS and validates CHROME_PATH while allowing plain local skips', () => {
  const none = () => false;
  const only = (...paths) => (p) => paths.includes(p);

  // Configured CHROME_PATH: valid passes; empty or missing throws even locally and even if default Chrome exists.
  assert.equal(resolveChromeBin({ CHROME_PATH: '/custom/chrome' }, only('/custom/chrome')), '/custom/chrome');
  assert.throws(() => resolveChromeBin({ CHROME_PATH: '' }, only('/usr/bin/google-chrome')), /empty value/);
  assert.throws(() => resolveChromeBin({ CHROME_PATH: '   ' }, only('/usr/bin/google-chrome')), /empty value/);
  assert.throws(
    () => resolveChromeBin({ CHROME_PATH: '/missing/chrome' }, only('/usr/bin/google-chrome')),
    /CHROME_PATH points to \/missing\/chrome, which does not exist/,
  );

  // Default Linux candidate fallback when CHROME_PATH is unset.
  assert.equal(resolveChromeBin({}, only('/usr/bin/google-chrome')), '/usr/bin/google-chrome');
  assert.equal(resolveChromeBin({ CI: 'true' }, only('/usr/bin/chromium')), '/usr/bin/chromium');
  assert.equal(resolveChromeBin({ CHAYA_REQUIRE_TEST_TOOLS: '1' }, only('/usr/bin/chromium-browser')), '/usr/bin/chromium-browser');

  // Strict mode throws when no binary is available.
  assert.throws(() => resolveChromeBin({ CI: 'true' }, none), /required because CI is set/);
  assert.throws(() => resolveChromeBin({ CI: '1' }, none), /required because CI is set/);
  assert.throws(
    () => resolveChromeBin({ CHAYA_REQUIRE_TEST_TOOLS: '1' }, none),
    /required because CHAYA_REQUIRE_TEST_TOOLS=1 is set/,
  );
  assert.throws(
    () => resolveChromeBin({ CHAYA_REQUIRE_TEST_TOOLS: 'true' }, none),
    /required because CHAYA_REQUIRE_TEST_TOOLS=1 is set/,
  );

  // Non-strict CI / CHAYA_REQUIRE_TEST_TOOLS values and plain local runs skip cleanly (return null).
  assert.equal(resolveChromeBin({}, none), null);
  assert.equal(resolveChromeBin({ CHROME_PATH: undefined }, none), null);
  for (const value of ['', '0', 'false', 'FALSE', ' false ']) {
    assert.equal(resolveChromeBin({ CI: value }, none), null);
  }
  for (const value of ['', '0', 'false', 'FALSE']) {
    assert.equal(resolveChromeBin({ CHAYA_REQUIRE_TEST_TOOLS: value }, none), null);
  }
});

test('Find files and Your sites render with zero horizontal overflow at 720px, 640px, and 200% text scaling while keeping wide layout unchanged', async (t) => {
  const chromeBin = resolveChromeBin();
  if (!chromeBin) {
    t.skip('headless Chromium binary not installed');
    return;
  }

  const uiDir = fileURLToPath(new URL('../ui', import.meta.url));
  const designDir = fileURLToPath(new URL('../../design', import.meta.url));
  const mime = {
    '.html': 'text/html; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.mjs': 'text/javascript; charset=utf-8',
    '.svg': 'image/svg+xml',
  };

  const server = http.createServer((req, res) => {
    const urlPath = decodeURIComponent((req.url || '/').split('?')[0]);
    const filePath =
      urlPath === '/' || urlPath === '/index.html'
        ? path.join(uiDir, 'index.html')
        : urlPath.startsWith('/design/')
          ? path.join(designDir, urlPath.slice('/design/'.length))
          : path.join(uiDir, urlPath.slice(1));
    if (!existsSync(filePath) || statSync(filePath).isDirectory()) {
      res.writeHead(404);
      res.end();
      return;
    }
    res.writeHead(200, { 'Content-Type': mime[path.extname(filePath)] || 'application/octet-stream' });
    res.end(readFileSync(filePath));
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  async function measureWithFont(fontSize, viewports) {
    const userDataDir = mkdtempSync(path.join(os.tmpdir(), 'chaya-files-layout-'));
    const defaultDir = path.join(userDataDir, 'Default');
    mkdirSync(defaultDir, { recursive: true });
    writeFileSync(
      path.join(defaultDir, 'Preferences'),
      JSON.stringify({ webkit: { webprefs: { default_font_size: fontSize, default_fixed_font_size: fontSize } } }),
    );

    const chrome = spawn(chromeBin, [
      '--headless=new',
      '--no-sandbox',
      '--disable-gpu',
      '--disable-dev-shm-usage',
      '--remote-debugging-port=0',
      `--user-data-dir=${userDataDir}`,
      '--window-size=720,520',
      'about:blank',
    ]);

    let ws = null;
    try {
      const wsUrl = await new Promise((resolve, reject) => {
        chrome.stderr.on('data', (chunk) => {
          const m = chunk.toString().match(/DevTools listening on (ws:\/\/[^\s]+)/);
          if (m) resolve(m[1]);
        });
        chrome.once('exit', (code) => reject(new Error(`Chrome exited early: ${code}`)));
      });

      const debugPort = new URL(wsUrl).port;
      const targets = await (await fetch(`http://127.0.0.1:${debugPort}/json`)).json();
      const pageTarget = targets.find((entry) => entry.type === 'page');
      ws = new WebSocket(pageTarget.webSocketDebuggerUrl);
      await new Promise((resolve, reject) => {
        ws.addEventListener('open', resolve, { once: true });
        ws.addEventListener('error', reject, { once: true });
      });

      let nextId = 1;
      const pending = new Map();
      const waiters = new Map();
      ws.addEventListener('message', (ev) => {
        const msg = JSON.parse(ev.data);
        if (msg.id && pending.has(msg.id)) {
          const { resolve, reject } = pending.get(msg.id);
          pending.delete(msg.id);
          if (msg.error) reject(new Error(msg.error.message));
          else resolve(msg.result);
        } else if (msg.method && waiters.has(msg.method)) {
          const list = waiters.get(msg.method);
          waiters.delete(msg.method);
          for (const resolve of list) resolve(msg.params);
        }
      });
      const send = (method, params = {}) =>
        new Promise((resolve, reject) => {
          const id = nextId++;
          pending.set(id, { resolve, reject });
          ws.send(JSON.stringify({ id, method, params }));
        });
      const onceEvent = (method) =>
        new Promise((resolve) => {
          const list = waiters.get(method) ?? [];
          list.push(resolve);
          waiters.set(method, list);
        });

      await send('Page.enable');
      await send('Runtime.enable');
      await send('Page.addScriptToEvaluateOnNewDocument', {
        source: `
          window.__TAURI__ = {
            core: {
              invoke: async (cmd) => {
                if (cmd === 'list_downloads' || cmd === 'list_own' || cmd === 'read_sites') return [];
                if (cmd === 'get_settings') return { theme: 'day', saveDir: '/tmp', clipboard: false, shield: true };
                if (cmd === 'app_info') return { version: '1.0.0', engine: 'ready' };
                return null;
              },
              convertFileSrc: (p) => p,
            },
            event: { listen: async () => () => {} },
            window: {
              getCurrentWindow: () => ({
                setTheme: async () => {},
                isFullscreen: async () => false,
                setFullscreen: async () => {},
                onResized: async () => () => {},
              }),
            },
            app: { getVersion: async () => '1.0.0' },
          };
        `,
      });

      const loaded = onceEvent('Page.loadEventFired');
      await send('Page.navigate', { url: `${baseUrl}/index.html` });
      await loaded;

      // Populate Find files and Your sites once with all current row variants (incl. PR #427 & #429)
      await send('Runtime.evaluate', {
        expression: `(() => {
          document.body.classList.remove('browsing', 'showing-downloads');
          document.body.classList.add('finding-files');
          const box = document.getElementById('files');
          box.hidden = false;
          box.querySelector('.files__title').textContent = 'Files named “big buck bunny documentary”';

          const sitesBox = document.getElementById('files-sites');
          sitesBox.hidden = false;
          const sugBtn = document.createElement('button');
          sugBtn.type = 'button';
          sugBtn.className = 'pill glass pressable';
          sugBtn.textContent = 'Suggested plugin: Internet Archive torrents';
          sitesBox.querySelector('.files__suggested').replaceChildren(sugBtn);

          const sitesList = sitesBox.querySelector('ul.files__list');
          const siteData = [
            ['archive.example.org/collections/public-domain-cinema/restored-1960s-films/index', '1,248 files and pages'],
            ['videos.community-media-archive.example.net/channels/nature-documentaries/2026', 'Does not let Chaya read it'],
          ];
          sitesList.replaceChildren(...siteData.map(([name, meta]) => {
            const li = document.createElement('li');
            li.className = 'files__site';
            const body = document.createElement('div');
            body.className = 'found__body';
            const p1 = document.createElement('p');
            p1.className = 'found__name';
            p1.textContent = name;
            const p2 = document.createElement('p');
            p2.className = 'found__meta num';
            p2.textContent = meta;
            body.append(p1, p2);
            const btn = document.createElement('button');
            btn.type = 'button';
            btn.className = 'pill glass pressable';
            btn.textContent = 'Remove';
            li.append(body, btn);
            return li;
          }));

          const foundList = box.querySelector('.files__found');
          const tpl = document.getElementById('found-template');
          const lookupTpl = document.getElementById('lookup-template');
          const mkPill = (label, primary = false) => {
            const b = document.createElement('button');
            b.type = 'button';
            b.className = primary ? 'pill pill--primary glass pressable' : 'pill glass pressable';
            b.textContent = label;
            return b;
          };

          const rows = [
            {
              name: 'Big Buck Bunny 2008 1080p Restored Director Cut.mp4',
              meta: 'Video · 412 MB · 9:56 · archive.org/details/BigBuckBunny',
              actions: [mkPill('Open folder'), mkPill('Save', true)],
            },
            {
              name: 'Nature Photography Gallery — Alpine Meadows and Glaciers (24 high-res photos)',
              meta: 'Page · commons.wikimedia.org/wiki/Category:Alpine_Meadows',
              actions: [mkPill('Open page'), mkPill('Save…', true)],
              expandedCard: true,
            },
            {
              name: 'Open Source Documentary Collection Complete Archive Torrent',
              meta: 'Archive · 4.2 GB · Torrents',
              actions: [mkPill('Open in torrent app')],
            },
          ];

          foundList.replaceChildren(...rows.map((r) => {
            const li = tpl.content.firstElementChild.cloneNode(true);
            li.querySelector('.found__name').textContent = r.name;
            li.querySelector('.found__meta').textContent = r.meta;
            li.querySelector('.found__action').append(...r.actions);
            if (r.expandedCard) {
              const card = lookupTpl.content.firstElementChild.cloneNode(true);
              card.querySelector('.card__title').textContent = 'commons.wikimedia.org files';
              card.querySelector('.card__meta').textContent = 'https://commons.wikimedia.org/wiki/Category:Alpine_Meadows_and_Glaciers_High_Resolution_2026';
              const choice = document.createElement('div');
              choice.className = 'choice';
              const lbl = document.createElement('span');
              lbl.className = 'choice__label';
              lbl.textContent = '24 pictures and 2 videos';
              const det = document.createElement('span');
              det.className = 'choice__detail';
              det.textContent = 'each saved as it is';
              choice.append(lbl, det);
              const saveWrap = document.createElement('div');
              saveWrap.className = 'card__save';
              saveWrap.append(mkPill('Save', true));
              card.querySelector('.card__state').append(choice, saveWrap);
              li.querySelector('.found__state').append(card);
            }
            return li;
          }));
        })()`,
      });

      const results = [];
      for (const vp of viewports) {
        await send('Emulation.setDeviceMetricsOverride', {
          width: vp.width,
          height: vp.height,
          deviceScaleFactor: 1,
          mobile: false,
        });
        const { result } = await send('Runtime.evaluate', {
          returnByValue: true,
          expression: `(() => {
            const box = document.getElementById('files');
            void box.offsetHeight;
            const mainRect = document.querySelector('.main').getBoundingClientRect();
            const boxRect = box.getBoundingClientRect();
            const m = (el) => {
              const r = el.getBoundingClientRect();
              return {
                w: r.width,
                top: r.top,
                bottom: r.bottom,
                left: r.left,
                right: r.right,
                overflowX: Math.max(0, el.scrollWidth - el.clientWidth),
                rightOverflow: Math.max(0, r.right - boxRect.right),
              };
            };
            const siteAdd = box.querySelector('.files__site-add');
            const items = [...box.querySelectorAll('.files__found .found__item')].map((li) => {
              const cardMeta = li.querySelector('.found__state .card__meta');
              return {
                item: m(li),
                icon: m(li.querySelector('.found__icon')),
                body: m(li.querySelector('.found__body')),
                state: m(li.querySelector('.found__state')),
                name: m(li.querySelector('.found__name')),
                meta: m(li.querySelector('.found__meta')),
                action: m(li.querySelector('.found__action')),
                cardMeta: cardMeta ? m(cardMeta) : null,
              };
            });
            const sites = [...box.querySelectorAll('.files__site')].map((li) => ({
              row: m(li),
              body: m(li.querySelector('.found__body')),
              name: m(li.querySelector('.found__name')),
              meta: m(li.querySelector('.found__meta')),
            }));
            return {
              media56: window.matchMedia('(max-width: 56rem)').matches,
              rootFontSize: parseFloat(getComputedStyle(document.documentElement).fontSize),
              filesRightOverflowMain: Math.max(0, boxRect.right - mainRect.right),
              files: m(box),
              head: m(box.querySelector('.files__head')),
              siteAdd: m(siteAdd),
              siteInput: m(siteAdd.querySelector('input')),
              siteAddBtn: m(siteAdd.querySelector('button')),
              suggested: m(box.querySelector('.files__suggested')),
              items,
              sites,
            };
          })()`,
        });
        results.push({ ...vp, ...result.value });
      }
      return results;
    } finally {
      ws?.close();
      const exited = new Promise((resolve) => chrome.once('exit', resolve));
      chrome.kill();
      await exited;
      try {
        rmSync(userDataDir, { recursive: true, force: true });
      } catch {}
    }
  }

  try {
    const standard = await measureWithFont(16, [
      { label: '720x520 @ 100%', width: 720, height: 520, narrow: true },
      { label: '640x520 @ 100%', width: 640, height: 520, narrow: true },
      { label: '960x800 @ 100%', width: 960, height: 800, narrow: false },
      { label: '1100x760 @ 100%', width: 1100, height: 760, narrow: false },
    ]);
    const scaled = await measureWithFont(32, [
      { label: '720x520 @ 200% text scaling', width: 720, height: 520, narrow: true },
    ]);

    for (const r of [...standard, ...scaled]) {
      assert.equal(r.media56, r.narrow, `${r.label}: expected max-width:56rem=${r.narrow}`);
      assert.ok(r.filesRightOverflowMain <= 1, `${r.label}: .files ran past .main by ${r.filesRightOverflowMain}px`);
      if (r.narrow) {
        assert.equal(r.files.overflowX, 0, `${r.label}: .files overflowed by ${r.files.overflowX}px`);
        assert.equal(r.head.overflowX, 0, `${r.label}: .files__head overflowed by ${r.head.overflowX}px`);
        assert.equal(r.siteAdd.overflowX, 0, `${r.label}: .files__site-add overflowed by ${r.siteAdd.overflowX}px`);
        assert.equal(r.suggested.overflowX, 0, `${r.label}: .files__suggested overflowed by ${r.suggested.overflowX}px`);
        assert.ok(r.siteAddBtn.top >= r.siteInput.bottom - 1, `${r.label}: Add button must stack below URL input`);

        for (const [i, it] of r.items.entries()) {
          assert.equal(it.item.overflowX, 0, `${r.label}: found__item[${i}] overflowed by ${it.item.overflowX}px`);
          assert.ok(it.item.rightOverflow <= 1, `${r.label}: found__item[${i}] ran past .files by ${it.item.rightOverflow}px`);
          assert.ok(it.icon.w >= 103 && it.icon.w <= 105, `${r.label}: found__icon[${i}] must stay 104px, got ${it.icon.w}`);
          assert.ok(it.body.w >= 200, `${r.label}: found__body[${i}] collapsed to ${it.body.w}px`);
          assert.equal(it.body.overflowX, 0, `${r.label}: found__body[${i}] overflowed by ${it.body.overflowX}px`);
          assert.equal(it.name.overflowX, 0, `${r.label}: found__name[${i}] overflowed by ${it.name.overflowX}px`);
          assert.equal(it.meta.overflowX, 0, `${r.label}: found__meta[${i}] overflowed by ${it.meta.overflowX}px`);
          assert.ok(it.action.top >= it.body.bottom - 1, `${r.label}: found__action[${i}] must wrap below .found__body`);
        }

        for (const [i, s] of r.sites.entries()) {
          assert.equal(s.row.overflowX, 0, `${r.label}: files__site[${i}] overflowed by ${s.row.overflowX}px`);
          assert.ok(s.row.rightOverflow <= 1, `${r.label}: files__site[${i}] ran past .files by ${s.row.rightOverflow}px`);
          assert.equal(s.name.overflowX, 0, `${r.label}: files__site[${i}] name clipped by ${s.name.overflowX}px`);
          assert.equal(s.meta.overflowX, 0, `${r.label}: files__site[${i}] meta clipped by ${s.meta.overflowX}px`);
        }
      } else {
        // Wide desktop layout above 56rem stays side-by-side and wraps inline lookup URLs inside .found__body
        assert.ok(r.siteAddBtn.left >= r.siteInput.right - 1, `${r.label}: wide Your sites Add button stays beside input`);
        for (const [i, it] of r.items.entries()) {
          assert.equal(it.item.overflowX, 0, `${r.label}: wide found__item[${i}] overflowed by ${it.item.overflowX}px`);
          assert.equal(it.body.overflowX, 0, `${r.label}: wide found__body[${i}] overflowed by ${it.body.overflowX}px`);
          assert.equal(it.state.overflowX, 0, `${r.label}: wide found__state[${i}] overflowed by ${it.state.overflowX}px`);
          assert.ok(it.action.left >= it.body.right - 1, `${r.label}: wide found__action[${i}] stays beside .found__body`);
          if (it.cardMeta) {
            assert.equal(it.cardMeta.overflowX, 0, `${r.label}: wide card__meta[${i}] overflowed by ${it.cardMeta.overflowX}px`);
            assert.ok(
              it.cardMeta.right <= it.body.right + 1,
              `${r.label}: wide card__meta[${i}] overflowed .found__body by ${it.cardMeta.right - it.body.right}px`,
            );
            assert.ok(
              it.cardMeta.right <= it.action.left + 1,
              `${r.label}: wide card__meta[${i}] overlapped .found__action by ${it.cardMeta.right - it.action.left}px`,
            );
          }
        }
      }
    }
  } finally {
    server.close();
  }
});

test('Speech model download-state tags distinguish Downloaded, Partly downloaded, and Not downloaded not by colour alone', () => {
  const blockOf = (selector) => {
    const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const match = css.match(new RegExp(`(?:^|\\n)\\s*${escaped}\\s*\\{([^}]*)\\}`));
    return match ? match[1] : '';
  };
  const ready = blockOf('.model__tag--ready');
  const part = blockOf('.model__tag--part');
  const absent = blockOf('.model__tag--absent');
  assert.ok(ready, 'expected .model__tag--ready rule in app.css');
  assert.ok(part, 'expected .model__tag--part rule in app.css');
  assert.ok(absent, 'expected .model__tag--absent rule in app.css');
  assert.match(ready, /color\s*:\s*var\(--text\)/, 'Downloaded tag uses primary text contrast');
  assert.match(part, /background\s*:\s*var\(--wash\)/, 'Partly downloaded tag uses subtle wash fill');
  assert.match(part, /border-color\s*:\s*var\(--scroll-thumb\)/, 'Partly downloaded tag has a hairline border');
  assert.match(absent, /background\s*:\s*none/, 'Not downloaded tag is unfilled/hollow');
  assert.match(absent, /border\s*:\s*1px\s+dashed\s+var\(--scroll-thumb\)|border-style\s*:\s*dashed/, 'Not downloaded tag uses a dashed border');
  assert.match(absent, /font-weight\s*:\s*400/, 'Not downloaded tag uses lighter regular font weight');
  assert.match(absent, /color\s*:\s*var\(--muted\)/, 'Not downloaded tag uses muted text color');
});


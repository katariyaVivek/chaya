// Checks that keep the desktop design system honest: the CSS spring matches the physics, both
// themes define the same tokens and stay readable, reduced motion really is opacity-only, and
// the download button's state machine does what the README says.
// Run with: npm test, in desktop/design

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { nextEnabled, edgeEnabled, typeAhead, Picker } from '../chaya-picker.js';
import {
  springEasing,
  PRESS_SPRING,
  nextDownloadState,
  clickEvent,
  ringPercent,
  DownloadButton,
} from '../chaya-motion.js';

const read = (name) => readFileSync(fileURLToPath(new URL(`../${name}`, import.meta.url)), 'utf8');
const tokensCss = read('tokens.css');
const componentsCss = read('components.css');
const appCss = read('../app/ui/app.css');
const siteCss = read('../../site/site.css');

/** The declarations inside the first block whose selector is exactly `selector`. */
function block(css, selector) {
  const start = css.indexOf(`${selector} {`);
  assert.notEqual(start, -1, `no block for ${selector}`);
  let depth = 0;
  let open = -1;
  for (let i = start; i < css.length; i++) {
    if (css[i] === '{') {
      if (depth++ === 0) open = i;
    } else if (css[i] === '}' && --depth === 0) {
      return declarations(css.slice(open + 1, i));
    }
  }
  throw new Error(`unclosed block for ${selector}`);
}

function declarations(body) {
  const out = new Map();
  const clean = body.replace(/\/\*[\s\S]*?\*\//g, '');
  for (const m of clean.matchAll(/(--[\w-]+|color-scheme)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
  return out;
}

/** The block nested inside an at-rule, e.g. the :root inside @media (prefers-color-scheme: dark). */
function nested(css, atRule, selector) {
  const at = css.indexOf(atRule);
  assert.notEqual(at, -1, `no ${atRule}`);
  return block(css.slice(at), selector);
}

const day = block(tokensCss, ':root');
const nightSystem = nested(tokensCss, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="day"])');
const nightPicked = block(tokensCss, ':root[data-theme="night"]');
const reducedSystem = nested(tokensCss, '@media (prefers-reduced-motion: reduce)', ':root');
const reducedPicked = block(tokensCss, ':root[data-motion="reduce"]');

// ── The spring ────────────────────────────────────────────────────────────────────────────

test('the press spring rises from 0 to 1 and settles with almost no overshoot', () => {
  const { easing, duration, overshoot } = springEasing(PRESS_SPRING);
  const stops = easing.slice('linear('.length, -1).split(',').map(Number);
  assert.equal(stops[0], 0);
  assert.equal(stops.at(-1), 1);
  assert.ok(overshoot > 0 && overshoot < 0.03, `overshoot ${overshoot}`);
  assert.ok(duration > 350 && duration < 550, `duration ${duration}`);
});

test('tokens.css carries the spring springEasing() computes', () => {
  const { easing, duration } = springEasing(PRESS_SPRING);
  assert.equal(day.get('--spring-press'), easing);
  assert.equal(day.get('--dur-spring'), `${duration}ms`);
});

test('a stiffer spring settles sooner', () => {
  const soft = springEasing({ stiffness: 200, damping: 30 });
  const stiff = springEasing({ stiffness: 600, damping: 40 });
  assert.ok(stiff.duration < soft.duration);
});

// ── Themes ────────────────────────────────────────────────────────────────────────────────

test('Night picked and Night from Windows are the same values', () => {
  assert.deepEqual([...nightPicked], [...nightSystem]);
});

test('every Night token is a Day token, so nothing exists in one theme only', () => {
  for (const name of nightPicked.keys()) assert.ok(day.has(name), `${name} has no Day value`);
});

test('the brief\'s colors are what the tokens say', () => {
  assert.equal(day.get('--bg'), '#F6F4F0');
  assert.equal(day.get('--surface'), 'rgb(255 255 255 / 0.8)');
  assert.equal(day.get('--surface-blur'), '20px');
  assert.equal(day.get('--text'), '#1A1917');
  assert.equal(day.get('--muted'), '#615E58');
  assert.equal(nightPicked.get('--bg'), '#0B0B0D');
  assert.equal(nightPicked.get('--surface'), 'rgb(255 255 255 / 0.06)');
  assert.equal(nightPicked.get('--surface-blur'), '24px');
  assert.equal(nightPicked.get('--border'), 'rgb(255 255 255 / 0.08)');
  assert.equal(nightPicked.get('--text'), '#F2F1EE');
  assert.equal(nightPicked.get('--muted'), '#9A9893');
  assert.equal(day.get('--accent'), '#F2B25A');
  assert.ok(!nightPicked.has('--accent'), 'the accent is shared, not redefined for Night');
});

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

for (const [name, theme] of [['Day', day], ['Night', nightPicked]]) {
  test(`${name}: text and muted text read at 4.5:1 on the ground, glass, and washes`, () => {
    const bg = hex(theme.get('--bg'));
    const glass = over(rgbAlpha(theme.get('--surface')), bg);
    const wash = rgbAlpha(theme.get('--wash'));
    const washStrong = rgbAlpha(theme.get('--wash-strong'));
    const grounds = [
      ['background', bg],
      ['glass', glass],
      ['wash over background', over(wash, bg)],
      ['wash over glass', over(wash, glass)],
      ['wash-strong over background', over(washStrong, bg)],
      ['wash-strong over glass', over(washStrong, glass)],
    ];
    for (const token of ['--text', '--muted']) {
      const fg = hex(theme.get(token));
      for (const [ground, rgb] of grounds) {
        const ratio = contrast(fg, rgb);
        assert.ok(ratio >= 4.5, `${token} on ${ground}: ${ratio.toFixed(2)}`);
      }
    }
  });
}

const siteLight = block(siteCss, ':root');
const siteDarkSystem = nested(siteCss, '@media (prefers-color-scheme: dark)', ':root:not([data-theme="light"])');
const siteDarkPicked = block(siteCss, ':root[data-theme="dark"]');

test('site dark picked and dark from system are the same values', () => {
  assert.deepEqual([...siteDarkPicked], [...siteDarkSystem]);
});

for (const [name, theme] of [['site light', siteLight], ['site dark', siteDarkPicked]]) {
  test(`${name}: ink, danger, and muted tokens read at 4.5:1 across surfaces`, () => {
    const grounds = [
      ['--bg', hex(theme.get('--bg'))],
      ['--raised', hex(theme.get('--raised'))],
      ['--wash', hex(theme.get('--wash'))],
      ['--wash-strong', hex(theme.get('--wash-strong'))],
    ];
    for (const token of ['--ink', '--ink-2', '--ink-3']) {
      const fg = hex(theme.get(token));
      for (const [ground, rgb] of grounds) {
        const ratio = contrast(fg, rgb);
        assert.ok(ratio >= 4.5, `${name} ${token} on ${ground}: ${ratio.toFixed(2)}`);
      }
    }
    const danger = hex(theme.get('--danger'));
    for (const ground of ['--wash', '--wash-strong']) {
      const ratio = contrast(danger, hex(theme.get(ground)));
      assert.ok(ratio >= 4.5, `${name} --danger on ${ground}: ${ratio.toFixed(2)}`);
    }
  });
}

test('site footer muted text reads at 4.5:1 over #1A120D and site styles use semantic tokens', () => {
  const footBg = hex('#1A120D');
  const footMuted = over(rgbAlpha(siteLight.get('--foot-muted')), footBg);
  const ratio = contrast(footMuted, footBg);
  assert.ok(ratio >= 4.5, `--foot-muted on #1A120D: ${ratio.toFixed(2)}`);
  assert.match(siteCss, /\.states \.failed \.item__meta\s*\{[^}]*color:\s*var\(--danger\)/);
  assert.match(siteCss, /\.foot h4\s*\{[^}]*color:\s*var\(--foot-muted\)/);
  assert.match(siteCss, /\.foot__small\s*\{[^}]*color:\s*var\(--foot-muted\)/);
});

test("the window's close button is Windows' red under the pointer, its cross readable on it, in both themes", () => {
  assert.equal(day.get('--caption-close'), '#C42B1C');
  assert.ok(!nightPicked.has('--caption-close'), 'shared, as Windows draws it in both');
  const ratio = contrast(hex(day.get('--caption-close-text')), hex(day.get('--caption-close')));
  assert.ok(ratio >= 4.5, `close cross on red: ${ratio.toFixed(2)}`);
});

test('subtitles read at 4.5:1 over the brightest picture, in both themes', () => {
  assert.ok(!nightPicked.has('--subtitle'), 'shared: a video is the same picture in either theme');
  const behind = over(rgbAlpha(day.get('--subtitle')), [255, 255, 255]);
  const ratio = contrast(hex(day.get('--subtitle-text')), behind);
  assert.ok(ratio >= 4.5, `subtitle on white: ${ratio.toFixed(2)}`);
});

test('muted player overlay text reads at 4.5:1 over --screen-shade on a pure white video frame', () => {
  assert.ok(!nightPicked.has('--screen-shade'), 'shared: a video is the same picture in either theme');
  assert.ok(!nightPicked.has('--screen-text-muted'), 'shared across themes');
  const shadeOverWhite = over(rgbAlpha(day.get('--screen-shade')), [255, 255, 255]);
  const mutedOverShade = over(rgbAlpha(day.get('--screen-text-muted')), shadeOverWhite);
  const ratio = contrast(mutedOverShade, shadeOverWhite);
  assert.ok(ratio >= 4.5, `--screen-text-muted over --screen-shade on white: ${ratio.toFixed(2)}`);
});

test('windowed and fullscreen seek track tokens meet 3:1+ non-text and 4.5:1+ text contrast across all four theme entry paths', () => {
  const resolve = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = theme.get(ref);
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };
  const compositeColor = (raw, ground) => {
    const base = raw.startsWith('#') ? { rgb: hex(raw), alpha: 1 } : rgbAlpha(raw);
    return over(base, ground);
  };

  // Shared fullscreen tokens stay defined once in :root
  for (const shared of ['--screen-shade', '--screen-track', '--screen-loaded', '--screen-text-muted']) {
    assert.ok(day.has(shared), `${shared} must be defined in :root`);
    assert.ok(!nightPicked.has(shared), `${shared} is shared across themes`);
    assert.ok(!nightSystem.has(shared), `${shared} is shared across themes`);
  }

  // Dedicated windowed track tokens exist in Day and both Night blocks without altering --wash-strong
  assert.equal(day.get('--wash-strong'), 'rgb(26 25 23 / 0.07)');
  assert.equal(nightPicked.get('--wash-strong'), 'rgb(255 255 255 / 0.09)');
  assert.equal(nightSystem.get('--wash-strong'), 'rgb(255 255 255 / 0.09)');
  for (const token of ['--track', '--track-loaded']) {
    assert.ok(day.has(token), `Day must define ${token}`);
    assert.ok(nightPicked.has(token), `Night picked must define ${token}`);
    assert.ok(nightSystem.has(token), `Night system must define ${token}`);
  }

  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    const bg = hex(resolve(theme, '--bg'));
    const surface = over(rgbAlpha(resolve(theme, '--surface')), bg);
    const text = hex(resolve(theme, '--text'));

    for (const [surfaceName, ground] of [['--surface', surface], ['--bg', bg]]) {
      const track = compositeColor(resolve(theme, '--track'), ground);
      const loaded = compositeColor(resolve(theme, '--track-loaded'), ground);
      assert.ok(contrast(track, ground) >= 3, `${name}: --track on ${surfaceName} is ${contrast(track, ground).toFixed(2)}:1`);
      assert.ok(contrast(loaded, ground) >= 3, `${name}: --track-loaded on ${surfaceName} is ${contrast(loaded, ground).toFixed(2)}:1`);
      assert.ok(contrast(text, ground) >= 3, `${name}: --text on ${surfaceName} is ${contrast(text, ground).toFixed(2)}:1`);
      assert.ok(contrast(text, track) >= 3, `${name}: --text vs --track on ${surfaceName} is ${contrast(text, track).toFixed(2)}:1`);
      assert.ok(contrast(text, loaded) >= 3, `${name}: --text vs --track-loaded on ${surfaceName} is ${contrast(text, loaded).toFixed(2)}:1`);
    }

    const screenShade = rgbAlpha(resolve(theme, '--screen-shade'));
    for (const [frameName, frameRgb] of [['#000000', [0, 0, 0]], ['#FFFFFF', [255, 255, 255]]]) {
      const scrimBg = over(screenShade, frameRgb);
      for (const token of ['--screen-track', '--screen-loaded', '--accent', '--focus-on-dark']) {
        const fg = compositeColor(resolve(theme, token), scrimBg);
        const ratio = contrast(fg, scrimBg);
        assert.ok(ratio >= 3, `${name}: ${token} over --screen-shade on ${frameName} is ${ratio.toFixed(2)}:1`);
      }
      for (const token of ['--scrim-text', '--screen-text-muted']) {
        const fg = compositeColor(resolve(theme, token), scrimBg);
        const ratio = contrast(fg, scrimBg);
        assert.ok(ratio >= 4.5, `${name}: ${token} over --screen-shade on ${frameName} is ${ratio.toFixed(2)}:1`);
      }
    }
  }
});

test('paused download indicators use opaque --muted and keep 3:1+ contrast (and 4.5:1+ for .dl__pct) in every theme entry path', () => {
  const cleanComponents = componentsCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const cssRule = (selector) => {
    const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const m = cleanComponents.match(new RegExp(`(?:^|[}\\s])${escaped}\\s*\\{([^}]*)\\}`));
    return m ? m[1] : null;
  };
  const resolve = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = theme.get(ref);
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };
  const compositeColor = (raw, ground, opacity = 1) => {
    const base = raw.startsWith('#') ? { rgb: hex(raw), alpha: 1 } : rgbAlpha(raw);
    return over({ rgb: base.rgb, alpha: base.alpha * opacity }, ground);
  };

  assert.doesNotMatch(
    cleanComponents,
    /\.dl\[data-state="paused"\]\s+\.dl__ring\s*\{[^}]*opacity\s*:/,
    'paused state must not dim .dl__ring (which dims .dl__pct too)',
  );
  assert.doesNotMatch(
    cleanComponents,
    /\.dl\[data-state="paused"\]\s+\.dl__svg\s*\{[^}]*opacity\s*:/,
    'paused state must not dim .dl__svg with opacity',
  );
  assert.doesNotMatch(
    cleanComponents,
    /\.dl\[data-state="paused"\]\s+\.dl__arc\s*\{[^}]*opacity\s*:/,
    'paused state must not dim .dl__arc with opacity',
  );
  assert.doesNotMatch(
    cleanComponents,
    /\.row\[data-state="paused"\]\s+\.row__bar\s*>\s*span\s*\{[^}]*opacity\s*:/,
    'paused state must not dim .row__bar > span with opacity',
  );

  const pausedArcRule = cssRule('.dl[data-state="paused"] .dl__arc');
  assert.ok(pausedArcRule, 'expected .dl[data-state="paused"] .dl__arc rule in components.css');
  assert.match(pausedArcRule, /stroke:\s*var\(--muted\)/, 'paused .dl__arc uses opaque var(--muted)');
  assert.match(pausedArcRule, /animation:\s*[^;]*\bpaused\b/, 'paused .dl__arc keeps glow animation paused');

  assert.match(
    cleanComponents,
    /\.dl\[data-state="paused"\]\s+\.dl__pct\s*\{[^}]*color:\s*var\(--muted\)/,
    'paused percentage uses var(--muted)',
  );

  const pausedBarRule = cssRule('.row[data-state="paused"] .row__bar > span');
  assert.ok(pausedBarRule, 'expected .row[data-state="paused"] .row__bar > span rule in components.css');
  assert.match(pausedBarRule, /background:\s*var\(--muted\)/, 'paused .row__bar > span uses opaque var(--muted)');
  assert.match(pausedBarRule, /box-shadow:\s*none/, 'paused .row__bar > span disables active glow');

  const pausedSvgOpacity = Number(cssRule('.dl[data-state="paused"] .dl__svg')?.match(/opacity\s*:\s*([\d.]+)/)?.[1] ?? 1);
  const pausedArcToken = pausedArcRule.match(/stroke\s*:\s*var\((--[\w-]+)\)/)?.[1] ?? '--signal';
  const pausedBarOpacity = Number(pausedBarRule.match(/opacity\s*:\s*([\d.]+)/)?.[1] ?? 1);
  const pausedBarToken = pausedBarRule.match(/background\s*:\s*var\((--[\w-]+)\)/)?.[1] ?? '--signal';

  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    const bg = hex(resolve(theme, '--bg'));
    const glass = over(rgbAlpha(resolve(theme, '--surface')), bg);
    const washStrong = rgbAlpha(resolve(theme, '--wash-strong'));
    const surfaces = [
      ['--bg', bg],
      ['--surface', glass],
      ['--wash-strong over --bg', over(washStrong, bg)],
      ['--wash-strong over --surface', over(washStrong, glass)],
    ];

    const arcRaw = resolve(theme, pausedArcToken);
    const barRaw = resolve(theme, pausedBarToken);
    for (const [surfaceName, rgb] of surfaces) {
      const arcRatio = contrast(compositeColor(arcRaw, rgb, pausedSvgOpacity), rgb);
      assert.ok(
        arcRatio >= 3,
        `${name}: paused .dl__arc (${pausedArcToken}, opacity ${pausedSvgOpacity}) on ${surfaceName} is ${arcRatio.toFixed(2)}:1`,
      );
      const barRatio = contrast(compositeColor(barRaw, rgb, pausedBarOpacity), rgb);
      assert.ok(
        barRatio >= 3,
        `${name}: paused .row__bar > span (${pausedBarToken}, opacity ${pausedBarOpacity}) on ${surfaceName} is ${barRatio.toFixed(2)}:1`,
      );
    }

    const pct = hex(resolve(theme, '--muted'));
    const pctRatio = contrast(pct, glass);
    assert.ok(pctRatio >= 4.5, `${name}: paused .dl__pct on glass is ${pctRatio.toFixed(2)}:1`);
  }
});

test('the accent is too pale for text on Day, so Day focuses with the text color', () => {
  assert.ok(contrast(hex(day.get('--accent')), hex(day.get('--bg'))) < 3);
  assert.equal(day.get('--focus'), 'var(--text)');
  assert.ok(contrast(hex(day.get('--accent')), hex(nightPicked.get('--bg'))) >= 3);
  assert.equal(nightPicked.get('--focus'), 'var(--accent)');
});

test('--focus-on-dark is shared and reads at 3:1+ over --editor and --screen in every theme entry point', () => {
  assert.equal(day.get('--focus-on-dark'), 'var(--accent)');
  assert.ok(!nightPicked.has('--focus-on-dark'), 'shared across themes, like --accent, --editor, and --screen');
  assert.ok(!nightSystem.has('--focus-on-dark'), 'shared across themes, like --accent, --editor, and --screen');

  const resolve = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = theme.get(ref);
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };

  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    const focusOnDark = hex(resolve(theme, '--focus-on-dark'));
    for (const surface of ['--editor', '--screen']) {
      const ratio = contrast(focusOnDark, hex(resolve(theme, surface)));
      assert.ok(ratio >= 3, `${name}: --focus-on-dark on ${surface} is ${ratio.toFixed(2)}:1`);
    }
  }
});

test('--signal meets 3:1+ non-text contrast across all four theme entry paths and light-surface indicators', () => {
  const resolve = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = theme.get(ref);
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };

  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    const signal = hex(resolve(theme, '--signal'));
    const bg = hex(resolve(theme, '--bg'));
    const glass = over(rgbAlpha(resolve(theme, '--surface')), bg);
    const washStrong = rgbAlpha(resolve(theme, '--wash-strong'));
    const surfaces = [
      ['--bg', bg],
      ['--surface', glass],
      ['--wash-strong over --bg', over(washStrong, bg)],
      ['--wash-strong over --surface', over(washStrong, glass)],
    ];
    for (const [surfaceName, rgb] of surfaces) {
      const ratio = contrast(signal, rgb);
      assert.ok(ratio >= 3, `${name}: --signal on ${surfaceName} is ${ratio.toFixed(2)}:1`);
    }
  }

  assert.equal(day.get('--signal'), '#8F5B1E');
  assert.equal(nightPicked.get('--signal'), 'var(--accent)');
  assert.equal(nightSystem.get('--signal'), 'var(--accent)');

  const cleanComponents = componentsCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const cleanApp = appCss.replace(/\/\*[\s\S]*?\*\//g, '');
  assert.match(cleanComponents, /\.dl__arc\s*\{[^}]*stroke:\s*var\(--signal\)/, '.dl__arc uses var(--signal)');
  assert.match(cleanComponents, /\.row__bar\s*>\s*span\s*\{[^}]*background:\s*var\(--signal\)/, '.row__bar > span uses var(--signal)');
  assert.match(cleanApp, /#settings-button\.has-update::after\s*\{[^}]*background:\s*var\(--signal\)/, '#settings-button.has-update::after uses var(--signal)');
  assert.match(cleanApp, /\.making__bar\s*>\s*span\s*\{[^}]*background:\s*var\(--signal\)/, '.making__bar > span uses var(--signal)');
  assert.match(cleanApp, /\.player:not\(\.player--full\)\s+\.controls__mark\s*\{[^}]*background:\s*var\(--signal\)/, '.player:not(.player--full) .controls__mark uses var(--signal)');
  assert.match(cleanApp, /\.page-load\s*\{[^}]*var\(--signal\)/, '.page-load uses var(--signal)');
});

test('desktop controls (.swatch, .page-shield--off, .paste-subs__check) meet 3:1+ non-text contrast across all four theme entry paths', () => {
  const resolve = (theme, token) => {
    let value = theme.get(token);
    for (let depth = 0; depth < 8 && value?.startsWith('var('); depth++) {
      const ref = value.slice(4, -1).trim();
      value = theme.get(ref);
    }
    assert.ok(value, `unresolved token ${token}`);
    return value;
  };
  const compositeColor = (raw, ground, opacity = 1) => {
    const base = raw.startsWith('#') ? { rgb: hex(raw), alpha: 1 } : rgbAlpha(raw);
    return over({ rgb: base.rgb, alpha: base.alpha * opacity }, ground);
  };
  const cleanApp = appCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const cssRule = (selector) => {
    const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const m = cleanApp.match(new RegExp(`(?:^|[}\\s])${escaped}\\s*\\{([^}]*)\\}`));
    return m ? m[1] : null;
  };

  const swatchRule = cssRule('.swatch');
  assert.ok(swatchRule, 'expected .swatch rule in app.css');
  const swatchBorderToken = swatchRule.match(/border\s*:\s*[\d.]+px\s+solid\s+var\((--[\w-]+)\)/)?.[1];
  assert.ok(swatchBorderToken, '.swatch border must use a design token');
  assert.match(swatchRule, /box-shadow\s*:\s*inset\s+0\s+0\s+0\s+1px\s+var\(--subtitle-outline\)/, '.swatch must include inset --subtitle-outline hairline');

  const shieldOffSvgRule = cssRule('.page-shield--off svg');
  const shieldSvgOpacity = Number(shieldOffSvgRule?.match(/opacity\s*:\s*([\d.]+)/)?.[1] ?? 1);
  const shieldOffAfterRule = cssRule('.page-shield--off::after');
  assert.ok(shieldOffAfterRule, 'expected .page-shield--off::after diagonal slash rule in app.css');
  const shieldSlashToken = shieldOffAfterRule.match(/background\s*:\s*var\((--[\w-]+)\)/)?.[1];
  assert.ok(shieldSlashToken, '.page-shield--off::after must use a design token for background');
  assert.match(shieldOffAfterRule, /content\s*:\s*""/, '.page-shield--off::after must render content');
  assert.match(shieldOffAfterRule, /rotate\(/, '.page-shield--off::after must draw a diagonal slash');
  assert.match(shieldOffAfterRule, /pointer-events\s*:\s*none/, '.page-shield--off::after must not intercept clicks');

  const checkRule = cssRule('.paste-subs__check');
  assert.ok(checkRule, 'expected .paste-subs__check rule in app.css');
  const checkBorderMatch = checkRule.match(/border\s*:\s*([\d.]+)px\s+solid\s+var\((--[\w-]+)\)/);
  assert.ok(checkBorderMatch, '.paste-subs__check border must use a design token');
  assert.ok(Number(checkBorderMatch[1]) >= 1.5, `.paste-subs__check border width should be >= 1.5px, got ${checkBorderMatch[1]}px`);
  const checkBorderToken = checkBorderMatch[2];

  const themes = [
    ['Day default', new Map(day)],
    ['data-theme="day"', new Map(day)],
    ['data-theme="night"', new Map([...day, ...nightPicked])],
    ['prefers-color-scheme: dark', new Map([...day, ...nightSystem])],
  ];

  for (const [name, theme] of themes) {
    const bg = hex(resolve(theme, '--bg'));
    const surface = over(rgbAlpha(resolve(theme, '--surface')), bg);
    const wash = rgbAlpha(resolve(theme, '--wash'));
    const washOverBg = over(wash, bg);
    const washOverSurface = over(wash, surface);

    // 1. .swatch border over .styles__lang (--wash over --bg and --surface)
    const swatchRaw = resolve(theme, swatchBorderToken);
    for (const [label, ground] of [['--wash over --bg', washOverBg], ['--wash over --surface', washOverSurface]]) {
      const ratio = contrast(compositeColor(swatchRaw, ground), ground);
      assert.ok(ratio >= 3, `${name}: .swatch border (${swatchBorderToken}) on ${label} is ${ratio.toFixed(2)}:1`);
    }

    // 2. .page-shield--off svg (inherits --muted from .icon-btn) and ::after slash over --bg and --surface
    const shieldIconRaw = resolve(theme, '--muted');
    const shieldSlashRaw = resolve(theme, shieldSlashToken);
    for (const [label, ground] of [['--bg', bg], ['--surface', surface]]) {
      const iconRatio = contrast(compositeColor(shieldIconRaw, ground, shieldSvgOpacity), ground);
      assert.ok(iconRatio >= 3, `${name}: .page-shield--off svg (opacity ${shieldSvgOpacity}) on ${label} is ${iconRatio.toFixed(2)}:1`);
      const slashRatio = contrast(compositeColor(shieldSlashRaw, ground), ground);
      assert.ok(slashRatio >= 3, `${name}: .page-shield--off::after (${shieldSlashToken}) on ${label} is ${slashRatio.toFixed(2)}:1`);
    }

    // 3. Unchecked .paste-subs__check border over .paste-subs (--wash over --surface) and --bg
    const checkRaw = resolve(theme, checkBorderToken);
    for (const [label, ground] of [['.paste-subs (--wash over --surface)', washOverSurface], ['--bg', bg]]) {
      const ratio = contrast(compositeColor(checkRaw, ground), ground);
      assert.ok(ratio >= 3, `${name}: .paste-subs__check border (${checkBorderToken}) on ${label} is ${ratio.toFixed(2)}:1`);
    }
  }
});

test('components use tokens, not literal colors', () => {
  const code = componentsCss.replace(/\/\*[\s\S]*?\*\//g, '').replace(/linear-gradient\(#000 0 0\)/g, '');
  assert.deepEqual(code.match(/#[0-9a-fA-F]{3,8}\b/g) ?? [], []);
});

// ── Motion ────────────────────────────────────────────────────────────────────────────────

test('reduced motion is the same whether Windows or Chaya asks for it', () => {
  assert.deepEqual([...reducedPicked], [...reducedSystem]);
});

test('reduced motion leaves nothing that moves, scales or rotates', () => {
  assert.equal(day.get('--dur-motion-fast'), 'var(--dur-hover)');
  assert.equal(day.get('--anim-glow'), 'chaya-glow');
  assert.equal(reducedPicked.get('--press-scale'), '1');
  assert.equal(reducedPicked.get('--rise'), '0px');
  assert.equal(reducedPicked.get('--stagger'), '0ms');
  assert.equal(reducedPicked.get('--dur-morph'), '0ms');
  assert.equal(reducedPicked.get('--dur-motion-fast'), '0ms');
  assert.equal(reducedPicked.get('--anim-orbit'), 'none');
  assert.equal(reducedPicked.get('--anim-glow'), 'none');
  assert.equal(reducedPicked.get('--anim-shimmer'), 'chaya-breathe');
  // Every animation still running under reduced motion changes opacity and nothing else
  for (const [name, value] of reducedPicked) {
    if (!name.startsWith('--anim-') || value === 'none') continue;
    const frames = componentsCss.match(new RegExp(`@keyframes ${value} \\{(.*)\\}`))?.[1];
    assert.ok(frames, `${value} has no keyframes`);
    const properties = [...frames.matchAll(/([\w-]+)\s*:/g)].map((m) => m[1]);
    assert.deepEqual([...new Set(properties)], ['opacity'], `${value} animates ${properties}`);
  }
});

test('every animation and transition in components.css is opacity-only or instant under both reduced-motion modes', () => {
  const splitComma = (value) => {
    const out = [];
    let depth = 0;
    let start = 0;
    for (let i = 0; i < value.length; i++) {
      if (value[i] === '(') depth++;
      else if (value[i] === ')') depth--;
      else if (value[i] === ',' && depth === 0) {
        out.push(value.slice(start, i).trim());
        start = i + 1;
      }
    }
    out.push(value.slice(start).trim());
    return out.filter(Boolean);
  };

  const resolveToken = (tokens, value) => {
    let current = value.trim();
    for (let depth = 0; depth < 8 && /^var\(--[\w-]+\)$/.test(current); depth++) {
      const ref = current.slice(4, -1).trim();
      const next = tokens.get(ref);
      assert.ok(next !== undefined, `unresolved token ${ref}`);
      current = next.trim();
    }
    return current;
  };

  const stripKeyframes = (css) => {
    let out = '';
    let i = 0;
    while (i < css.length) {
      const at = css.indexOf('@keyframes', i);
      if (at === -1) {
        out += css.slice(i);
        break;
      }
      out += css.slice(i, at);
      const open = css.indexOf('{', at);
      if (open === -1) break;
      let depth = 0;
      let j = open;
      for (; j < css.length; j++) {
        if (css[j] === '{') depth++;
        else if (css[j] === '}' && --depth === 0) {
          j++;
          break;
        }
      }
      i = j;
    }
    return out;
  };

  const reducedModes = [
    ['prefers-reduced-motion: reduce', new Map([...day, ...reducedSystem])],
    ['data-motion="reduce"', new Map([...day, ...reducedPicked])],
  ];
  const safeProps = new Set(['opacity', 'color', 'background-color', 'border-color', 'box-shadow']);
  // Progress indicators stay functional under reduced motion because progress is information (README.md).
  const progressExceptions = new Set(['.dl__arc|stroke-dashoffset', '.row__bar > span|width']);
  const isZeroTime = (tokens, val) => /^0(?:m?s)?$/.test(resolveToken(tokens, val));

  const clean = stripKeyframes(componentsCss.replace(/\/\*[\s\S]*?\*\//g, ''));
  let animCount = 0;
  let transCount = 0;

  for (const [, rawSelector, body] of clean.matchAll(/([^{}@]+)\{([^{}]*)\}/g)) {
    const selector = rawSelector.replace(/\s+/g, ' ').trim();

    for (const [, rawAnim] of body.matchAll(/(?<![\w-])animation(?:-name)?\s*:\s*([^;]+);/g)) {
      for (const item of splitComma(rawAnim)) {
        animCount++;
        if (item === 'none') continue;
        const m = item.match(/^var\((--anim-[\w-]+)\)(?:\s|$)/);
        assert.ok(m, `${selector}: animation "${item}" must use a --anim-* token`);
        for (const [mode, tokens] of reducedModes) {
          const resolved = resolveToken(tokens, `var(${m[1]})`);
          if (resolved === 'none') continue;
          const frames = componentsCss.match(new RegExp(`@keyframes ${resolved} \\{(.*)\\}`))?.[1];
          assert.ok(frames, `${selector} (${mode}): ${m[1]} -> ${resolved} has no keyframes`);
          const props = [...frames.matchAll(/([\w-]+)\s*:/g)].map((p) => p[1]);
          assert.deepEqual([...new Set(props)], ['opacity'], `${selector} (${mode}): ${resolved} animates ${props}`);
        }
      }
    }

    for (const [, rawTrans] of body.matchAll(/(?<![\w-])transition\s*:\s*([^;]+);/g)) {
      for (const item of splitComma(rawTrans)) {
        transCount++;
        if (item === 'none') continue;
        const [prop, duration = '', ...rest] = item.split(/\s+/);
        if (safeProps.has(prop)) continue;
        if (progressExceptions.has(`${selector}|${prop}`)) continue;
        if (prop === 'transform' && duration === 'var(--dur-spring)' && rest.includes('var(--spring-press)')) {
          for (const [mode, tokens] of reducedModes) {
            assert.equal(resolveToken(tokens, 'var(--press-scale)'), '1', `${selector} (${mode}): press spring must be a no-op`);
          }
          continue;
        }
        for (const [mode, tokens] of reducedModes) {
          assert.ok(
            duration && isZeroTime(tokens, duration),
            `${selector} (${mode}): transition "${item}" must resolve to 0ms under reduced motion`,
          );
          for (const part of rest) {
            if (/^var\(--dur-[\w-]+\)$/.test(part) || /^\d+(?:\.\d+)?m?s$/.test(part)) {
              assert.ok(
                isZeroTime(tokens, part),
                `${selector} (${mode}): transition delay "${part}" in "${item}" must resolve to 0ms`,
              );
            }
          }
        }
      }
    }
  }

  assert.ok(animCount >= 7, `expected to audit components.css animations, found ${animCount}`);
  assert.ok(transCount >= 15, `expected to audit components.css transitions, found ${transCount}`);
});

test('every animation a token names has keyframes', () => {
  const names = [...day, ...reducedPicked].filter(([k, v]) => k.startsWith('--anim-') && v !== 'none').map(([, v]) => v);
  for (const name of new Set(names)) assert.match(componentsCss, new RegExp(`@keyframes ${name} \\{`), name);
});

test('the brief\'s timings are what the tokens say', () => {
  assert.equal(day.get('--ease-out'), 'cubic-bezier(0.22, 1, 0.36, 1)');
  assert.equal(day.get('--dur-enter'), '220ms');
  assert.equal(day.get('--dur-exit'), '160ms');
  assert.equal(day.get('--dur-hover'), '120ms');
  assert.equal(day.get('--press-scale'), '0.97');
  assert.equal(day.get('--stagger'), '30ms');
  assert.equal(day.get('--rise'), '6px');
  assert.equal(day.get('--shimmer-period'), '1.6s');
  assert.equal(day.get('--orbit-period'), '8s');
});

// ── Download button ───────────────────────────────────────────────────────────────────────

test('a download goes pill, ring, check, pill', () => {
  let state = 'idle';
  for (const [event, expected] of [
    ['start', 'progress'],
    ['pause', 'paused'],
    ['resume', 'progress'],
    ['complete', 'done'],
    ['settle', 'saved'],
    ['reset', 'idle'],
  ]) {
    state = nextDownloadState(state, event);
    assert.equal(state, expected, `after ${event}`);
  }
});

test('a download that fails goes back to the pill, from running or paused', () => {
  assert.equal(nextDownloadState('progress', 'fail'), 'idle');
  assert.equal(nextDownloadState('paused', 'fail'), 'idle');
  // Cancelled, from the button's ring or from the list: back to a pill to start again.
  assert.equal(nextDownloadState('progress', 'cancel'), 'idle');
  assert.equal(nextDownloadState('paused', 'cancel'), 'idle');
  assert.equal(nextDownloadState('saved', 'cancel'), 'saved', 'a saved file stays saved');
});

test('events that do not apply leave the button as it is', () => {
  assert.equal(nextDownloadState('idle', 'pause'), 'idle');
  assert.equal(nextDownloadState('done', 'pause'), 'done');
  assert.equal(nextDownloadState('saved', 'complete'), 'saved');
  assert.equal(nextDownloadState('idle', 'complete'), 'idle');
});

test('a click starts, pauses and resumes, and waits while the check shows', () => {
  assert.equal(clickEvent('idle'), 'start');
  assert.equal(clickEvent('progress'), 'pause');
  assert.equal(clickEvent('paused'), 'resume');
  assert.equal(clickEvent('done'), null);
  assert.equal(clickEvent('saved'), 'reset');
});

test('the ring never shows 100% before the download completes', () => {
  assert.equal(ringPercent(0), 0);
  assert.equal(ringPercent(0.426), 42);
  assert.equal(ringPercent(0.999), 99);
  assert.equal(ringPercent(1), 99);
  assert.equal(ringPercent(1.4), 99);
  assert.equal(ringPercent(-0.2), 0);
  assert.equal(ringPercent(Number.NaN), 0);
});

/**
 * Just enough of a `.dl` button for DownloadButton: its label measures by its text (8px a letter) when the
 * button is on screen, and as nothing at all when it is hidden, as a browser's does.
 */
function fakeButton() {
  const listeners = {};
  const attrs = {};
  const button = {
    shown: true,
    isConnected: true,
    dataset: {},
    style: { width: '', setProperty() {} },
    get offsetWidth() { return this.shown ? 120 : 0; },
    getClientRects() { return this.shown ? [{}] : []; },
    setAttribute(name, value) { attrs[name] = String(value); },
    getAttribute(name) { return attrs[name] ?? null; },
    addEventListener(type, fn) { listeners[type] = fn; },
    append() {},
    querySelector(selector) { return selector === '.dl__label' ? label : null; },
  };
  const label = {
    textContent: 'Download',
    style: {},
    cloneNode() {
      return {
        textContent: '',
        style: {},
        getBoundingClientRect() { return { width: button.shown ? this.textContent.length * 8 : 0 }; },
        remove() {},
      };
    },
  };
  return button;
}

test('a download cancelled while its button is hidden gets its whole pill back, not a sliver', () => {
  globalThis.getComputedStyle = () => ({ getPropertyValue: () => '16px' });
  const el = fakeButton();
  const button = new DownloadButton(el);
  assert.equal(el.style.width, '96px', '8 letters of label and 16px each side');
  button.send('start');
  assert.equal(el.style.width, '40px', 'the ring');
  // The owner cancelled from the Downloads list, with the card's button out of sight.
  el.shown = false;
  button.send('cancel');
  assert.equal(button.state, 'idle');
  assert.notEqual(el.style.width, '32px', 'measured hidden, the label was nothing wide');
  assert.equal(el.style.width, '', 'the pill takes the width of its label');
  // Shown again, it measures as usual from then on.
  el.shown = true;
  button.send('start');
  assert.equal(el.style.width, '40px');
});

test('DownloadButton accessibleSubject names the file across every state without widening the pill or ring', () => {
  globalThis.getComputedStyle = () => ({ getPropertyValue: () => '16px' });
  const el = fakeButton();
  const labelEl = el.querySelector('.dl__label');
  const button = new DownloadButton(el, { label: 'Save', accessibleSubject: 'Apollo 11 Documentary.mp4' });

  // idle: aria-label includes subject, visible label and measured width stay short ("Save" = 4 * 8 + 32 = 64px)
  assert.equal(el.getAttribute('aria-label'), 'Save Apollo 11 Documentary.mp4');
  assert.equal(labelEl.textContent, 'Save');
  assert.equal(button.widthFor('idle'), 64);
  assert.equal(el.style.width, '64px');

  // progress: ring stays 40px, aria-label names subject and percentage
  button.send('start');
  button.setProgress(0.42);
  assert.equal(el.getAttribute('aria-label'), 'Downloading Apollo 11 Documentary.mp4, 42%. Press to pause.');
  assert.equal(button.widthFor('progress'), 40);
  assert.equal(el.style.width, '40px');

  // paused: ring stays 40px, aria-label names subject and frozen percentage
  button.send('pause');
  assert.equal(el.getAttribute('aria-label'), 'Paused Apollo 11 Documentary.mp4 at 42%. Press to resume.');
  assert.equal(button.widthFor('paused'), 40);
  assert.equal(el.style.width, '40px');

  // done: ring stays 40px, aria-label names subject
  button.send('complete');
  clearTimeout(button.settleTimer);
  assert.equal(el.getAttribute('aria-label'), 'Downloaded Apollo 11 Documentary.mp4');
  assert.equal(button.widthFor('done'), 40);
  assert.equal(el.style.width, '40px');

  // saved: aria-label includes subject, visible label and measured width stay short ("Saved" = 5 * 8 + 32 = 72px)
  button.send('settle');
  assert.equal(el.getAttribute('aria-label'), 'Saved Apollo 11 Documentary.mp4');
  assert.equal(labelEl.textContent, 'Saved');
  assert.equal(button.widthFor('saved'), 72);
  assert.equal(el.style.width, '72px');

  // Without accessibleSubject (or whitespace-only), existing generic labels remain unchanged
  for (const opts of [{}, { accessibleSubject: '   ' }]) {
    const plainEl = fakeButton();
    const plain = new DownloadButton(plainEl, opts);
    assert.equal(plainEl.getAttribute('aria-label'), 'Download');
    plain.send('start');
    plain.setProgress(0.42);
    assert.equal(plainEl.getAttribute('aria-label'), 'Downloading, 42%. Press to pause.');
    plain.send('pause');
    assert.equal(plainEl.getAttribute('aria-label'), 'Paused at 42%. Press to resume.');
    plain.send('complete');
    clearTimeout(plain.settleTimer);
    assert.equal(plainEl.getAttribute('aria-label'), 'Downloaded');
    plain.send('settle');
    assert.equal(plainEl.getAttribute('aria-label'), 'Saved');
  }
});

// ── The drop-down ───────────────────────────────────────────────────────────────────────────

const choices = (...labels) => labels.map((l) => ({ label: l.replace(/^-/, ''), disabled: l.startsWith('-') }));

test('the arrow keys skip what cannot be chosen and stop at the ends', () => {
  const list = choices('None', '-OpenAI', 'Anthropic', '-Gemini');
  assert.equal(nextEnabled(list, 0, 1), 2, 'over the one that cannot be chosen');
  assert.equal(nextEnabled(list, 2, 1), 2, 'nothing below that can be: it stays');
  assert.equal(nextEnabled(list, 2, -1), 0);
  assert.equal(nextEnabled(list, -1, 1), 0, 'from nothing chosen, the first');
  assert.equal(edgeEnabled(list), 0);
  assert.equal(edgeEnabled(list, true), 2, 'End: the last that can be chosen');
  assert.equal(edgeEnabled(choices('-a', '-b')), -1);
});

test('typing jumps to the choice that starts with it, a letter again to the next', () => {
  const list = choices('None', 'OpenAI', 'OpenRouter', 'Ollama', '-Groq', 'Gemini', 'Écrire');
  assert.equal(typeAhead(list, 'o', 0), 1);
  assert.equal(typeAhead(list, 'o', 1), 2, 'the same letter again: the next with it');
  assert.equal(typeAhead(list, 'oo', 1), 2, 'typed twice quickly: still the next');
  assert.equal(typeAhead(list, 'oll', 0), 3, 'a word');
  assert.equal(typeAhead(list, 'open', 2), 2, 'a word still matching the one on keeps it');
  assert.equal(typeAhead(list, 'g', 0), 5, 'not one that cannot be chosen');
  assert.equal(typeAhead(list, 'e', 0), 6, 'accents ignored');
  assert.equal(typeAhead(list, 'o', 3), 1, 'round from the end');
  assert.equal(typeAhead(list, 'z', 0), -1);
});

test('scrollbars and the drop-down are drawn from tokens in both themes', () => {
  for (const theme of [day, nightSystem, nightPicked]) {
    assert.ok(theme.get('--scroll-thumb') && theme.get('--scroll-thumb-hover'), 'a thumb in each theme');
  }
  assert.match(componentsCss, /::-webkit-scrollbar-thumb \{[^}]*var\(--scroll-thumb\)/);
  assert.match(componentsCss, /::-webkit-scrollbar-button \{ display: none/);
  assert.match(componentsCss, /\.picker__list \{[^}]*background: linear-gradient\(var\(--surface\), var\(--surface\)\), var\(--bg\)/,
    'the list is solid: glass alone is unreadable over the page in Night');
});

/**
 * Minimal DOM stand-in for testing Picker in plain Node: elements, attributes, classList,
 * popover open/close with toggle events, <select> value/selectedIndex, and MutationObserver.
 */
function withFakeDom(fn) {
  const saved = {
    document: globalThis.document,
    window: globalThis.window,
    HTMLSelectElement: globalThis.HTMLSelectElement,
    MutationObserver: globalThis.MutationObserver,
    CSS: globalThis.CSS,
  };

  class FakeClassList {
    constructor(el) { this.el = el; this.set = new Set(); }
    add(...names) { for (const n of names) if (n) this.set.add(n); }
    toggle(name, force) {
      if (force === undefined) force = !this.set.has(name);
      if (force) this.set.add(name); else this.set.delete(name);
      return force;
    }
    contains(name) { return this.set.has(name); }
    [Symbol.iterator]() { return this.set[Symbol.iterator](); }
  }

  class FakeElement {
    constructor(tag) {
      this.tagName = tag.toUpperCase();
      this.attrs = new Map();
      this.children = [];
      this.parent = null;
      this.dataset = {};
      this.style = {};
      this.classList = new FakeClassList(this);
      this.listeners = new Map();
      this.textContent = '';
      this.disabled = false;
      this.hidden = false;
      this.popoverOpen = false;
      this.scrollTop = 0;
      this.scrollHeight = 160;
      this.clientHeight = 160;
      this.offsetTop = 0;
      this.offsetHeight = 32;
      this.offsetWidth = 180;
    }
    get id() { return this.attrs.get('id') ?? ''; }
    set id(v) { this.attrs.set('id', String(v)); }
    get className() { return [...this.classList].join(' '); }
    set className(v) {
      this.classList.set.clear();
      for (const c of String(v).split(/\s+/).filter(Boolean)) this.classList.set.add(c);
    }
    setAttribute(k, v) { this.attrs.set(k, String(v)); }
    getAttribute(k) { return this.attrs.has(k) ? this.attrs.get(k) : null; }
    hasAttribute(k) { return this.attrs.has(k); }
    removeAttribute(k) { this.attrs.delete(k); }
    append(...nodes) {
      for (const n of nodes) {
        if (typeof n === 'string') this.textContent += n;
        else if (n) { n.parent = this; this.children.push(n); }
      }
    }
    replaceChildren(...nodes) {
      this.children = [];
      this.append(...nodes);
    }
    replaceWith(node) {
      if (this.parent) {
        const i = this.parent.children.indexOf(this);
        if (i >= 0) this.parent.children[i] = node;
        node.parent = this.parent;
      }
    }
    insertAdjacentHTML() {}
    getBoundingClientRect() { return { left: 20, top: 80, bottom: 116, width: 180, height: 36 }; }
    matches(sel) { return sel === ':popover-open' ? this.popoverOpen : false; }
    showPopover() {
      if (this.popoverOpen) return;
      this.popoverOpen = true;
      this.dispatchEvent({ type: 'toggle', newState: 'open' });
    }
    hidePopover() {
      if (!this.popoverOpen) return;
      this.popoverOpen = false;
      this.dispatchEvent({ type: 'toggle', newState: 'closed' });
    }
    addEventListener(type, listener) {
      if (!this.listeners.has(type)) this.listeners.set(type, new Set());
      this.listeners.get(type).add(listener);
    }
    removeEventListener(type, listener) {
      this.listeners.get(type)?.delete(listener);
    }
    // As a browser does: the window's capture listeners first, then the element's own, then the window's
    // bubbling ones, stopping wherever a listener stops the event.
    dispatchEvent(event) {
      if (event.target === undefined) event.target = this;
      const phases = [windowListeners(event.type, true), [...(this.listeners.get(event.type) ?? [])],
        windowListeners(event.type, false)];
      for (const listener of phases.flat()) {
        if (event.stopped) break;
        listener(event);
      }
      return true;
    }
  }

  class FakeHTMLSelectElement extends FakeElement {
    constructor() {
      super('select');
      this._options = [];
      this._selectedIndex = 0;
    }
    get options() { return this._options; }
    get selectedIndex() { return this._selectedIndex; }
    set selectedIndex(v) { this._selectedIndex = Number(v); }
    get value() { return this._options[this._selectedIndex]?.value ?? ''; }
    set value(v) {
      const i = this._options.findIndex((o) => o.value === v);
      if (i >= 0) this._selectedIndex = i;
    }
  }

  const observers = [];
  class FakeMutationObserver {
    constructor(cb) { this.cb = cb; observers.push(this); }
    observe(target) { this.target = target; }
    trigger() { this.cb([]); }
  }

  // listener -> whether it listens in the capture phase, per event type
  const winListeners = new Map();
  const windowListeners = (type, capture) =>
    [...(winListeners.get(type) ?? new Map())].filter(([, c]) => c === capture).map(([listener]) => listener);
  const labels = new Map();
  const fakeWindow = {
    innerHeight: 800,
    innerWidth: 1200,
    addEventListener(type, listener, capture = false) {
      if (!winListeners.has(type)) winListeners.set(type, new Map());
      winListeners.get(type).set(listener, Boolean(capture));
    },
    removeEventListener(type, listener) {
      winListeners.get(type)?.delete(listener);
    },
    dispatchEvent(event) {
      if (event.target === undefined) event.target = fakeWindow;
      for (const listener of [...(winListeners.get(event.type) ?? new Map()).keys()]) listener(event);
    },
  };

  globalThis.window = fakeWindow;
  globalThis.HTMLSelectElement = FakeHTMLSelectElement;
  globalThis.MutationObserver = FakeMutationObserver;
  globalThis.CSS = { escape: (s) => s };
  globalThis.document = {
    createElement: (tag) => (tag === 'select' ? new FakeHTMLSelectElement() : new FakeElement(tag)),
    querySelector: (sel) => {
      const m = sel.match(/^label\[for="(.+)"\]$/);
      return m ? labels.get(m[1]) ?? null : null;
    },
    addEventListener() {},
  };

  const makeSelect = ({ id, options = [], selectedIndex = 0, labelText, ariaLabel, ariaLabelledby } = {}) => {
    const select = new FakeHTMLSelectElement();
    if (id) select.id = id;
    select.className = 'select';
    select._options = options.map((o) => ({
      value: o.value ?? o.label,
      label: o.label,
      text: o.label,
      disabled: Boolean(o.disabled),
      hidden: Boolean(o.hidden),
    }));
    select._selectedIndex = selectedIndex;
    if (labelText && id) {
      const label = new FakeElement('label');
      label.htmlFor = id;
      label.textContent = labelText;
      labels.set(id, label);
    }
    if (ariaLabel) select.setAttribute('aria-label', ariaLabel);
    if (ariaLabelledby) select.setAttribute('aria-labelledby', ariaLabelledby);
    return select;
  };

  const key = (k, mods = {}) => {
    const ev = {
      type: 'keydown',
      target: undefined,
      key: k,
      altKey: Boolean(mods.altKey),
      ctrlKey: Boolean(mods.ctrlKey),
      metaKey: Boolean(mods.metaKey),
      defaultPrevented: false,
      stopped: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() { this.stopped = true; },
    };
    return ev;
  };

  try {
    fn({ makeSelect, key, window: fakeWindow, labels, observers });
  } finally {
    for (const [k, v] of Object.entries(saved)) {
      if (v === undefined) delete globalThis[k];
      else globalThis[k] = v;
    }
  }
}

test('Picker sets WAI-ARIA combobox role, controls, expanded state, and preserves all three naming patterns', () => {
  withFakeDom(({ makeSelect, labels }) => {
    // Pattern 1: <label for="..."> (ARIA16)
    const s1 = makeSelect({
      id: 'ai-service',
      labelText: 'Service',
      options: [{ label: 'None' }, { label: 'OpenAI' }],
    });
    const p1 = new Picker(s1);
    assert.equal(p1.button.getAttribute('role'), 'combobox');
    assert.equal(p1.button.getAttribute('aria-haspopup'), 'listbox');
    assert.equal(p1.button.getAttribute('aria-expanded'), 'false');
    assert.equal(p1.button.getAttribute('aria-controls'), 'ai-service-list');
    assert.equal(p1.button.getAttribute('aria-activedescendant'), null);
    assert.equal(labels.get('ai-service').htmlFor, 'ai-service-picker');
    assert.equal(p1.button.getAttribute('aria-labelledby'), 'ai-service-label ai-service-value');
    assert.equal(p1.list.getAttribute('aria-labelledby'), 'ai-service-label');

    // Pattern 2: aria-labelledby on <select> (ARIA16)
    const s2 = makeSelect({
      id: 'player-translate-to',
      ariaLabelledby: 'player-translate-label',
      options: [{ label: 'Spanish' }, { label: 'French' }],
    });
    const p2 = new Picker(s2);
    assert.equal(p2.button.getAttribute('role'), 'combobox');
    assert.equal(p2.button.getAttribute('aria-labelledby'), 'player-translate-label player-translate-to-value');
    assert.equal(p2.list.getAttribute('aria-labelledby'), 'player-translate-label');
    assert.equal(p2.button.getAttribute('aria-label'), null);

    // Pattern 3: aria-label on <select> (ARIA14 -> combined via hidden label + aria-labelledby)
    const s3 = makeSelect({
      id: 'player-find-count',
      ariaLabel: 'How many',
      options: [{ label: '3 highlights' }, { label: '5 highlights' }],
    });
    const p3 = new Picker(s3);
    assert.equal(p3.button.getAttribute('role'), 'combobox');
    assert.equal(p3.button.getAttribute('aria-label'), null);
    assert.equal(p3.list.getAttribute('aria-label'), null);
    assert.equal(p3.button.getAttribute('aria-labelledby'), 'player-find-count-label player-find-count-value');
    assert.equal(p3.list.getAttribute('aria-labelledby'), 'player-find-count-label');
    const hiddenLabel = p3.root.children.find((el) => el.id === 'player-find-count-label');
    assert.ok(hiddenLabel, 'expected hidden label span inside picker root');
    assert.equal(hiddenLabel.tagName, 'SPAN');
    assert.equal(hiddenLabel.hidden, true);
    assert.equal(hiddenLabel.textContent, 'How many');
  });
});

test('Picker manages aria-activedescendant across open, keyboard navigation, Alt+Arrow keys, and close', () => {
  withFakeDom(({ makeSelect, key, window }) => {
    const select = makeSelect({
      id: 'ai-service',
      labelText: 'Service',
      options: [
        { label: 'None' },
        { label: 'OpenAI', disabled: true },
        { label: 'Anthropic' },
        { label: 'Gemini' },
      ],
      selectedIndex: 0,
    });
    const picker = new Picker(select);

    // Calling light() while closed never sets aria-activedescendant.
    picker.light(2, false);
    assert.equal(picker.button.getAttribute('aria-activedescendant'), null);

    // Alt+ArrowDown opens the combobox and sets aria-expanded + aria-activedescendant.
    const altDown = key('ArrowDown', { altKey: true });
    picker.button.dispatchEvent(altDown);
    assert.equal(altDown.defaultPrevented, true);
    assert.equal(picker.isOpen(), true);
    assert.equal(picker.button.getAttribute('aria-expanded'), 'true');
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'ai-service-list-0');

    // ArrowDown skips disabled OpenAI (index 1) and lands on Anthropic (index 2).
    window.dispatchEvent(key('ArrowDown'));
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'ai-service-list-2');

    // End / PageDown jump to last enabled option (Gemini, index 3).
    window.dispatchEvent(key('End'));
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'ai-service-list-3');

    // Home / PageUp jump back to first enabled option (None, index 0).
    window.dispatchEvent(key('Home'));
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'ai-service-list-0');

    // ArrowDown to Anthropic (index 2), then Alt+ArrowUp selects it and closes.
    window.dispatchEvent(key('ArrowDown'));
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'ai-service-list-2');
    const changes = [];
    select.addEventListener('change', () => changes.push(select.selectedIndex));
    const altUp = key('ArrowUp', { altKey: true });
    window.dispatchEvent(altUp);
    assert.equal(altUp.defaultPrevented, true);
    assert.equal(picker.isOpen(), false);
    assert.equal(picker.button.getAttribute('aria-expanded'), 'false');
    assert.equal(picker.button.getAttribute('aria-activedescendant'), null);
    assert.equal(select.selectedIndex, 2);
    assert.deepEqual(changes, [2]);

    // Escape closes and clears aria-activedescendant.
    picker.open();
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'ai-service-list-2');
    window.dispatchEvent(key('Escape'));
    assert.equal(picker.isOpen(), false);
    assert.equal(picker.button.getAttribute('aria-expanded'), 'false');
    assert.equal(picker.button.getAttribute('aria-activedescendant'), null);

    // Tab closes without preventing default and clears aria-activedescendant.
    picker.open();
    const tab = key('Tab');
    window.dispatchEvent(tab);
    assert.equal(tab.defaultPrevented, false);
    assert.equal(picker.isOpen(), false);
    assert.equal(picker.button.getAttribute('aria-activedescendant'), null);

    // Alt+ArrowUp when closed is ignored.
    const closedAltUp = key('ArrowUp', { altKey: true });
    picker.button.dispatchEvent(closedAltUp);
    assert.equal(closedAltUp.defaultPrevented, false);
    assert.equal(picker.isOpen(), false);
  });
});

test('Picker handles each key on its closed button once', () => {
  withFakeDom(({ makeSelect, key }) => {
    const select = makeSelect({
      id: 'ai-service',
      labelText: 'Service',
      options: [{ label: 'None' }, { label: 'Anthropic' }, { label: 'Gemini' }],
    });
    const picker = new Picker(select);
    let handled = 0;
    const keyClosed = picker.keyClosed.bind(picker);
    picker.keyClosed = (e) => {
      handled += 1;
      keyClosed(e);
    };

    // A key the picker does not take goes on to the page, and is seen once on the way.
    const unclaimed = key('x');
    picker.button.dispatchEvent(unclaimed);
    assert.equal(handled, 1);
    assert.equal(unclaimed.stopped, false);
    assert.equal(picker.isOpen(), false);

    const down = key('ArrowDown');
    picker.button.dispatchEvent(down);
    assert.equal(handled, 2);
    assert.equal(picker.isOpen(), true);
  });
});

test('Picker clamps or clears aria-activedescendant when options change while open', () => {
  withFakeDom(({ makeSelect, observers }) => {
    const select = makeSelect({
      id: 'speech-language',
      labelText: 'Language spoken',
      options: [
        { label: 'Auto' },
        { label: 'English' },
        { label: 'Spanish' },
      ],
      selectedIndex: 0,
    });
    const picker = new Picker(select);
    picker.open();
    picker.light(2, false);
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'speech-language-list-2');

    // Active option becomes disabled while open -> clamps to enabled option, never points to disabled node.
    select._options[2].disabled = true;
    observers.at(-1).trigger();
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'speech-language-list-1');

    // List shrinks past active index -> clamps to remaining enabled option.
    select._options = [{ label: 'Auto' }];
    observers.at(-1).trigger();
    assert.equal(picker.button.getAttribute('aria-activedescendant'), 'speech-language-list-0');

    // All options become disabled -> clears aria-activedescendant.
    select._options[0].disabled = true;
    observers.at(-1).trigger();
    assert.equal(picker.active, -1);
    assert.equal(picker.button.getAttribute('aria-activedescendant'), null);
  });
});

// ── Text scaling (rem typography & scalable primitives) ──────────────────────────────────

test('all desktop typography tokens use rem units, match 16px baseline pixels, and hold across Day, Night, and reduced-motion', () => {
  const expectedPx = {
    '--text-sm': 13,
    '--leading-sm': 18,
    '--text-md': 14,
    '--leading-md': 20,
    '--text-lg': 16,
    '--leading-lg': 24,
    '--title-size': 24,
    '--title-leading': 32,
    '--wordmark-size': 20,
  };

  const entryPaths = [
    ['Day default', new Map(day)],
    ['Night picked', new Map([...day, ...nightPicked])],
    ['Night system', new Map([...day, ...nightSystem])],
    ['Reduced motion picked', new Map([...day, ...reducedPicked])],
    ['Reduced motion system', new Map([...day, ...reducedSystem])],
  ];

  for (const [mode, tokens] of entryPaths) {
    for (const [name, px] of Object.entries(expectedPx)) {
      const value = tokens.get(name);
      assert.ok(value, `${mode}: missing ${name}`);
      const m = value.match(/^(\d+(?:\.\d+)?)rem$/);
      assert.ok(m, `${mode}: ${name} must use rem units, got "${value}"`);
      assert.equal(Number(m[1]) * 16, px, `${mode}: ${name} (${value}) must equal ${px}px at 16px root`);
    }
    const controlHeight = tokens.get('--control-height');
    assert.ok(controlHeight, `${mode}: missing --control-height`);
    assert.doesNotMatch(controlHeight, /^\d+(?:\.\d+)?px$/, `${mode}: --control-height must scale, got "${controlHeight}"`);
  }
});

test('desktop stylesheets contain zero px font-size, font shorthand size, or line-height declarations', () => {
  const sheets = [
    ['desktop/design/tokens.css', tokensCss],
    ['desktop/design/components.css', componentsCss],
    ['desktop/app/ui/app.css', appCss],
  ];

  for (const [file, src] of sheets) {
    const clean = src.replace(/\/\*[\s\S]*?\*\//g, '');
    const offenders = [];
    for (const m of clean.matchAll(/(?<![\w-])(font-size|line-height|font)\s*:\s*([^;{}]+);/g)) {
      const [, prop, val] = m;
      if (/\b\d+(?:\.\d+)?px\b/.test(val)) {
        offenders.push(`${prop}: ${val.trim()}`);
      }
    }
    assert.deepEqual(offenders, [], `${file} contains px typography declarations: ${offenders.join(', ')}`);
  }
});

test('text-bearing design primitives use min-height while DownloadButton ring states keep 40px geometry', () => {
  const clean = componentsCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const ruleBody = (selector) => {
    const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const matches = [...clean.matchAll(new RegExp(`(?:^|[}\\n])\\s*${escaped}\\s*\\{([^}]*)\\}`, 'g'))];
    assert.ok(matches.length > 0, `expected rule for ${selector}`);
    return matches.map((m) => m[1]).join('\n');
  };

  for (const selector of ['.pill', '.finding', '.urlbar__field', '.picker__button']) {
    const body = ruleBody(selector);
    assert.match(body, /(?<![\w-])min-height\s*:/, `${selector} must declare min-height`);
    assert.doesNotMatch(body, /(?<![\w-])height\s*:/, `${selector} must not lock a fixed height`);
  }

  assert.match(ruleBody('.urlbar__input'), /align-self\s*:\s*stretch\b/, 'the address input must fill its field, so a click anywhere in it types');

  const ringStates = ruleBody('.dl:is([data-state="progress"], [data-state="paused"], [data-state="done"])');
  assert.match(ringStates, /(?<![\w-])height\s*:\s*40px\b/, 'DownloadButton ring states must preserve 40px ring height');
});


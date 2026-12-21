// Reduced-motion checks for the desktop window: every animation and transition in ui/app.css respects
// both prefers-reduced-motion: reduce and html[data-motion="reduce"], ui/main.js never hardcodes
// behavior: 'smooth' in scrollIntoView(), and chaya-motion.js's isReducedMotion() / scrollBehavior()
// helpers respond to both OS and app settings.
// Run with: node --test test/motion.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { isReducedMotion, scrollBehavior, setMotion } from '../../design/chaya-motion.js';

const read = (rel) => readFileSync(new URL(rel, import.meta.url), 'utf8');
const tokensCss = read('../../design/tokens.css');
const componentsCss = read('../../design/components.css');
const appCss = read('../ui/app.css');
const mainJs = read('../ui/main.js');
const markJs = read('../../design/chaya-mark.js');

function parseDecls(body) {
  const out = new Map();
  const clean = body.replace(/\/\*[\s\S]*?\*\//g, '');
  for (const m of clean.matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) out.set(m[1], m[2].trim());
  return out;
}

function extractBlock(css, selector) {
  const start = css.indexOf(`${selector} {`);
  assert.notEqual(start, -1, `no block for ${selector}`);
  let depth = 0;
  let open = -1;
  for (let i = start; i < css.length; i++) {
    if (css[i] === '{') {
      if (depth++ === 0) open = i;
    } else if (css[i] === '}' && --depth === 0) {
      return parseDecls(css.slice(open + 1, i));
    }
  }
  throw new Error(`unclosed block for ${selector}`);
}

function extractNested(css, atRule, selector) {
  const at = css.indexOf(atRule);
  assert.notEqual(at, -1, `no ${atRule}`);
  return extractBlock(css.slice(at), selector);
}

function splitComma(value) {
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
}

function resolveToken(tokens, value) {
  let current = value.trim();
  for (let depth = 0; depth < 8 && /^var\(--[\w-]+\)$/.test(current); depth++) {
    const ref = current.slice(4, -1).trim();
    const next = tokens.get(ref);
    assert.ok(next !== undefined, `unresolved token ${ref}`);
    current = next.trim();
  }
  return current;
}

function stripKeyframes(css) {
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
}

test('every animation and transition in app.css is opacity-only or instant under both reduced-motion modes', () => {
  const day = extractBlock(tokensCss, ':root');
  const reducedSystem = extractNested(tokensCss, '@media (prefers-reduced-motion: reduce)', ':root');
  const reducedPicked = extractBlock(tokensCss, ':root[data-motion="reduce"]');

  const reducedModes = [
    ['prefers-reduced-motion: reduce', new Map([...day, ...reducedSystem])],
    ['data-motion="reduce"', new Map([...day, ...reducedPicked])],
  ];
  const safeProps = new Set(['opacity', 'color', 'background-color', 'border-color', 'box-shadow']);
  // Progress bars keep filling smoothly under reduced motion because progress is information.
  const progressExceptions = new Set(['.making__bar > span|width']);
  const isZeroTime = (tokens, val) => /^0(?:m?s)?$/.test(resolveToken(tokens, val));

  const clean = stripKeyframes(appCss.replace(/\/\*[\s\S]*?\*\//g, ''));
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

  assert.ok(animCount >= 20, `expected to audit app.css animations, found ${animCount}`);
  assert.ok(transCount >= 30, `expected to audit app.css transitions, found ${transCount}`);
});

test('main.js routes scrollIntoView behavior through scrollBehavior() and never hardcodes smooth', () => {
  const scrollCalls = [...mainJs.matchAll(/\.scrollIntoView\(([^)]*)\)/g)].map((m) => m[0]);
  assert.ok(scrollCalls.length >= 2, `expected scrollIntoView calls in main.js, found ${scrollCalls.length}`);
  for (const call of scrollCalls) {
    assert.doesNotMatch(call, /behavior\s*:\s*['"]smooth['"]/, `hardcoded smooth scroll in: ${call}`);
  }
  const helperCalls = scrollCalls.filter((call) => /behavior\s*:\s*scrollBehavior\(\)/.test(call));
  assert.equal(helperCalls.length, 2, 'expected Settings jump chips and Transcript followLine() to use scrollBehavior()');
});

test('chaya-mark.js reuses isReducedMotion() from chaya-motion.js instead of duplicating it', () => {
  assert.match(markJs, /import\s*\{[^}]*\bisReducedMotion\b[^}]*\}\s*from\s*'\.\/chaya-motion\.js'/);
  assert.doesNotMatch(markJs, /function\s+reducedMotion\s*\(/);
});

test('isReducedMotion() and scrollBehavior() respond to both OS prefers-reduced-motion and app data-motion', () => {
  const savedDocument = globalThis.document;
  const savedMatchMedia = globalThis.matchMedia;
  let osReduced = false;

  const root = {
    dataset: {},
    removeAttribute(name) {
      if (name === 'data-motion') delete this.dataset.motion;
    },
  };

  globalThis.document = { documentElement: root };
  globalThis.matchMedia = (query) => ({
    matches: query === '(prefers-reduced-motion: reduce)' && osReduced,
  });

  try {
    // Full motion: neither OS nor app setting reduces motion
    osReduced = false;
    setMotion('system', root);
    assert.equal(isReducedMotion(), false);
    assert.equal(scrollBehavior(), 'smooth');

    // App-level reduced motion only (html[data-motion="reduce"])
    setMotion('reduce', root);
    assert.equal(root.dataset.motion, 'reduce');
    assert.equal(isReducedMotion(), true);
    assert.equal(scrollBehavior(), 'auto');

    // OS-level reduced motion only (prefers-reduced-motion: reduce)
    setMotion('system', root);
    osReduced = true;
    assert.equal(isReducedMotion(), true);
    assert.equal(scrollBehavior(), 'auto');

    // Both active simultaneously
    setMotion('reduce', root);
    assert.equal(isReducedMotion(), true);
    assert.equal(scrollBehavior(), 'auto');

    // Back to full motion
    setMotion('system', root);
    osReduced = false;
    assert.equal(isReducedMotion(), false);
    assert.equal(scrollBehavior(), 'smooth');
  } finally {
    if (savedDocument === undefined) delete globalThis.document;
    else globalThis.document = savedDocument;
    if (savedMatchMedia === undefined) delete globalThis.matchMedia;
    else globalThis.matchMedia = savedMatchMedia;
  }
});

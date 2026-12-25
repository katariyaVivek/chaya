// The window's rules for the search across every video's lines (ui/search.js): the words marked, the lines by video,
// and what the heading says. Run with: node --test test/search.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { pieces, groups, summary, worthSearching, lineSearch, PAUSE } from '../ui/search.js';

const hit = (id, start, language = 'en', text = 'a walk in the park', marks = [[2, 6]]) =>
  ({ id, title: `Video ${id}`, language, start, end: start + 2000, text, marks });

test('a line is cut into the words marked and the rest, as the app counts them', () => {
  assert.deepEqual(pieces('a walk in the park', [[2, 6], [14, 18]]), [
    { text: 'a ', marked: false },
    { text: 'walk', marked: true },
    { text: ' in the ', marked: false },
    { text: 'park', marked: true },
  ]);
  assert.deepEqual(pieces('walk', [[0, 4]]), [{ text: 'walk', marked: true }]);
  assert.deepEqual(pieces('no marks', []), [{ text: 'no marks', marked: false }]);
});

test('marks out of order, overlapping or past the end are put right', () => {
  assert.deepEqual(pieces('abcdef', [[4, 9], [0, 2], [1, 3]]), [
    { text: 'ab', marked: true },
    { text: 'c', marked: true },
    { text: 'd', marked: false },
    { text: 'ef', marked: true },
  ]);
  assert.deepEqual(pieces('abc', [[5, 7]]), [{ text: 'abc', marked: false }]);
});

test('marks count UTF-16 units, so a face before a word does not move them', () => {
  // "😀 café": the face is two units, as the app counts it.
  assert.deepEqual(pieces('😀 café', [[3, 7]]), [{ text: '😀 ', marked: false }, { text: 'café', marked: true }]);
});

test('lines are grouped by video in the order they came, each saying how many languages it has', () => {
  const found = groups([hit(2, 1000), hit(1, 1000), hit(1, 5000, 'fr'), hit(1, 9000)]);
  assert.deepEqual(found.map((g) => [g.id, g.title, g.hits.map((h) => h.start), g.languages]), [
    [2, 'Video 2', [1000], 1],
    [1, 'Video 1', [1000, 5000, 9000], 2],
  ]);
  assert.deepEqual(groups([]), []);
});

test('the heading counts the lines and videos, or says only the first came back', () => {
  assert.equal(summary({ hits: [hit(1, 0)], total: 1 }), '1 line in 1 video');
  assert.equal(summary({ hits: [hit(1, 0), hit(2, 0), hit(2, 9)], total: 3 }), '3 lines in 2 videos');
  const many = Array.from({ length: 200 }, (_, i) => hit(1, i));
  assert.equal(summary({ hits: many, total: 312 }), 'The first 200 of 312 lines');
});

test('the heading says when the lines are only the nearest to the words', () => {
  assert.equal(summary({ hits: [hit(1, 0)], total: 1, closest: true }), 'No exact match. The closest: 1 line in 1 video');
  const many = Array.from({ length: 200 }, (_, i) => hit(1, i));
  assert.equal(summary({ hits: many, total: 312, closest: true }), 'No exact match. The closest: the first 200 of 312 lines');
});

test('a single letter is not searched for', () => {
  assert.equal(worthSearching('w'), false);
  assert.equal(worthSearching('  w  '), false);
  assert.equal(worthSearching('wa'), true);
  assert.equal(worthSearching('你好'), true);
});

/** Minimal DOM element stub for testing lineSearch in Node without a browser. */
function fakeElement(tag) {
  const listeners = new Map();
  const attrs = new Map();
  const el = {
    tagName: tag.toUpperCase(),
    className: '',
    type: '',
    hidden: false,
    dataset: {},
    children: [],
    _text: '',
    get textContent() {
      if (this.children.length === 0) return this._text;
      return this.children.map((c) => (typeof c === 'string' ? c : c.textContent)).join('');
    },
    set textContent(v) {
      this.children = [];
      this._text = String(v);
    },
    append(...nodes) {
      this.children.push(...nodes);
    },
    replaceChildren(...nodes) {
      this._text = '';
      this.children = [...nodes];
    },
    insertBefore(node, ref) {
      const idx = this.children.indexOf(ref);
      if (idx === -1) this.children.push(node);
      else this.children.splice(idx, 0, node);
    },
    setAttribute(name, value) {
      attrs.set(name, String(value));
    },
    getAttribute(name) {
      return attrs.get(name) ?? null;
    },
    addEventListener(type, fn) {
      listeners.set(type, [...(listeners.get(type) ?? []), fn]);
    },
    click() {
      for (const fn of listeners.get('click') ?? []) fn();
    },
    contains: () => false,
    querySelector(sel) {
      const match = (node) => {
        if (!node || typeof node === 'string') return false;
        if (sel.startsWith('.')) return node.className.split(/\s+/).includes(sel.slice(1));
        return node.tagName.toLowerCase() === sel.toLowerCase();
      };
      const walk = (nodes) => {
        for (const n of nodes) {
          if (match(n)) return n;
          if (n && typeof n !== 'string' && n.children?.length) {
            const found = walk(n.children);
            if (found) return found;
          }
        }
        return null;
      };
      return walk(this.children);
    },
  };
  return el;
}

function makeSearchBox() {
  const box = fakeElement('section');
  box.hidden = true;
  const head = fakeElement('span');
  head.className = 'lines__summary';
  const errorEl = fakeElement('p');
  errorEl.className = 'lines__error';
  errorEl.hidden = true;
  const list = fakeElement('ul');
  list.className = 'lines__list';
  box.append(head, errorEl, list);
  return { box, head, errorEl, list };
}

const flush = async () => {
  for (let i = 0; i < 4; i++) await Promise.resolve();
};

test('a rejected search_lines clears stale hits, exposes failed, and lets Try again recover', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const prevDocument = globalThis.document;
  globalThis.document = { createElement: (tag) => fakeElement(tag) };
  try {
    const { box, head, errorEl, list } = makeSearchBox();
    let changes = 0;
    const calls = [];
    let nextResult = () => Promise.resolve({ hits: [hit(1, 1000, 'en', 'climate report', [[0, 7]])], total: 1 });
    const search = lineSearch({
      invoke: (cmd, args) => {
        calls.push([cmd, args]);
        return nextResult(args);
      },
      box,
      among: () => null,
      open: () => {},
      clock: (s) => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, '0')}`,
      languageName: (code) => code,
      changed: () => { changes++; },
    });

    // First query succeeds and shows hits
    search.run('climate');
    t.mock.timers.tick(PAUSE);
    await flush();
    assert.equal(search.shown, 1);
    assert.equal(search.failed, false);
    assert.equal(box.hidden, false);
    assert.equal(list.children.length, 1);
    assert.equal(errorEl.hidden, true);

    // Second query fails: stale hits must be cleared and inline error + Try again shown
    nextResult = () => Promise.reject("Couldn't search your subtitles right now.");
    const changesBeforeFail = changes;
    search.run('report');
    t.mock.timers.tick(PAUSE);
    await flush();
    assert.equal(search.shown, 0);
    assert.equal(search.failed, true);
    assert.equal(box.hidden, false);
    assert.equal(head.textContent, '');
    assert.equal(list.children.length, 0, 'stale hits from previous query are cleared');
    assert.equal(errorEl.hidden, false);
    assert.match(errorEl.textContent, /Couldn't search your subtitles right now\./);
    assert.ok(changes > changesBeforeFail, 'changed() notified so #downloads-none stays hidden');

    // Clicking Try again re-runs the active query and recovers when backend succeeds
    const retryBtn = errorEl.querySelector('button');
    assert.ok(retryBtn, 'Try again button is rendered');
    assert.equal(retryBtn.textContent, 'Try again');
    nextResult = () => Promise.resolve({ hits: [hit(2, 2000, 'en', 'annual report', [[7, 13]])], total: 1 });
    retryBtn.click();
    await flush();
    assert.equal(calls.at(-1)[1].query, 'report');
    assert.equal(search.failed, false);
    assert.equal(search.shown, 1);
    assert.equal(errorEl.hidden, true);
    assert.equal(list.children.length, 1);

    // Clearing the query clears error state too
    nextResult = () => Promise.reject('transient error');
    search.run('again');
    t.mock.timers.tick(PAUSE);
    await flush();
    assert.equal(search.failed, true);
    search.run('');
    await flush();
    assert.equal(search.failed, false);
    assert.equal(search.shown, 0);
    assert.equal(box.hidden, true);
    assert.equal(errorEl.hidden, true);
  } finally {
    globalThis.document = prevDocument;
  }
});

test('a stale search_lines rejection does not overwrite a newer successful query', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const prevDocument = globalThis.document;
  globalThis.document = { createElement: (tag) => fakeElement(tag) };
  try {
    const { box, errorEl, list } = makeSearchBox();
    let rejectFirst;
    let callCount = 0;
    const search = lineSearch({
      invoke: () => {
        callCount++;
        if (callCount === 1) {
          return new Promise((_, reject) => { rejectFirst = reject; });
        }
        return Promise.resolve({ hits: [hit(3, 3000, 'en', 'fresh hit', [[0, 5]])], total: 1 });
      },
      box,
      among: () => null,
      open: () => {},
      clock: () => '0:03',
      languageName: (code) => code,
      changed: () => {},
    });

    search.run('first');
    t.mock.timers.tick(PAUSE);
    search.run('second');
    t.mock.timers.tick(PAUSE);
    await flush();
    assert.equal(search.shown, 1);
    assert.equal(search.failed, false);

    // First query rejects late: must be ignored
    rejectFirst("Couldn't search your subtitles right now.");
    await flush();
    assert.equal(search.shown, 1);
    assert.equal(search.failed, false);
    assert.equal(errorEl.hidden, true);
    assert.equal(list.children.length, 1);
  } finally {
    globalThis.document = prevDocument;
  }
});

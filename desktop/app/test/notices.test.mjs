// A notice that answers one thing takes the place of the last one (ui/notices.js).
// Run with: node --test test/notices.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { noticeSlot } from '../ui/notices.js';

test('each press of the copied-link key leaves one notice: "Nothing to save" goes when "Saving" comes', () => {
  const removed = [];
  const put = noticeSlot((notice) => removed.push(notice));
  put('Nothing to save');
  put(null); // the next press: the last notice goes before anything is known
  put('Saving “Origami”');
  assert.deepEqual(removed, ['Nothing to save']);
  put('Looking up the copied link…');
  assert.deepEqual(removed, ['Nothing to save', 'Saving “Origami”']);
});

test('a notice put again stays, and an empty slot has nothing to take away', () => {
  const removed = [];
  const put = noticeSlot((notice) => removed.push(notice));
  put(null);
  put('Saving “Origami”');
  put('Saving “Origami”');
  assert.deepEqual(removed, []);
});

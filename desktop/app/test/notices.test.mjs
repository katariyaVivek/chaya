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

/** A clock the test turns by hand. */
function handClock() {
  let now = 0;
  const timers = new Map();
  let next = 1;
  return {
    setTimeout(fn, ms) {
      timers.set(next, { at: now + ms, fn });
      return next++;
    },
    clearTimeout(id) {
      timers.delete(id);
    },
    pass(ms) {
      now += ms;
      for (const [id, t] of [...timers]) {
        if (t.at <= now) {
          timers.delete(id);
          t.fn();
        }
      }
    },
  };
}

test("a row's ✕ is done only once its Undo has had its moment, and Undo in time takes it back", async () => {
  const { afterUndo } = await import('../ui/notices.js');
  const clock = handClock();
  const done = [];
  const removal = afterUndo(() => done.push('removed'), 6000, clock);
  clock.pass(5999);
  assert.deepEqual(done, [], 'not before its moment is over');
  clock.pass(1);
  assert.deepEqual(done, ['removed']);
  assert.equal(removal.undo(), false, 'too late: it was done');

  const taken = afterUndo(() => done.push('cancelled'), 6000, clock);
  assert.equal(taken.undo(), true);
  clock.pass(10000);
  assert.deepEqual(done, ['removed'], 'Undo in time: nothing was done');
});

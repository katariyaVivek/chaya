// The window's side of finding downloads by name (ui/find.js): which answer is shown, and when it is asked for again.
// What a name is found by is the core's (`desktop/core/src/find.rs`). Run with: node --test test/find.test.mjs, in
// desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { nameSearch } from '../ui/find.js';

/** A name search whose answers are given by hand: `asked[i].answer({ ids, closest })`, or `.fail()`. */
function searching(among = () => null) {
  const asked = [];
  let changes = 0;
  const names = nameSearch({
    invoke: (command, args) =>
      new Promise((answer, fail) => asked.push({ command, args, answer, fail: () => fail(new Error('no')) })),
    among,
    changed: () => (changes += 1),
  });
  return { names, asked, changes: () => changes, kept: () => [1, 2, 3].filter((id) => names.keeps(id)) };
}

const settled = () => new Promise((done) => setTimeout(done, 0));

test('the names found are kept, among those the chips keep, and it is said when they are only the closest', async () => {
  const s = searching(() => [1, 2]);
  assert.deepEqual(s.kept(), [1, 2, 3]);

  s.names.run('medison');
  assert.deepEqual([s.asked[0].command, s.asked[0].args], ['find_downloads', { query: 'medison', among: [1, 2] }]);
  assert.deepEqual(s.kept(), [1, 2, 3], 'everything stays until the answer comes');
  s.asked[0].answer({ ids: [2], closest: true });
  await settled();
  assert.deepEqual([s.kept(), s.names.closest, s.changes()], [[2], true, 1]);

  // Cleared: everything at once, without asking.
  s.names.run('  ');
  assert.deepEqual([s.kept(), s.names.closest, s.asked.length], [[1, 2, 3], false, 1]);
});

test('an answer to words since changed is let go', async () => {
  const s = searching();
  s.names.run('gui');
  s.names.run('guitar');
  s.asked[1].answer({ ids: [1], closest: false });
  await settled();
  s.asked[0].answer({ ids: [3], closest: true });
  await settled();
  assert.deepEqual([s.kept(), s.names.closest], [[1], false]);

  // Nor does an answer come back after the box is cleared.
  s.names.run('x');
  s.names.run('');
  s.asked[2].answer({ ids: [], closest: false });
  await settled();
  assert.deepEqual(s.kept(), [1, 2, 3]);
});

test('the same words are asked for again when the list changes, and only when there are any', async () => {
  const s = searching();
  s.names.again();
  assert.equal(s.asked.length, 0);

  s.names.run('guitar');
  s.asked[0].answer({ ids: [1], closest: false });
  await settled();
  s.names.again();
  assert.deepEqual(s.kept(), [1], 'what was kept stays until the answer comes');
  s.asked[1].answer({ ids: [1, 3], closest: false });
  await settled();
  assert.deepEqual(s.kept(), [1, 3]);
});

test('a search that fails leaves the list as it was', async () => {
  const s = searching();
  s.names.run('guitar');
  s.asked[0].answer({ ids: [1], closest: false });
  await settled();
  s.names.run('guitars');
  s.asked[1].fail();
  await settled();
  assert.deepEqual(s.kept(), [1]);
});

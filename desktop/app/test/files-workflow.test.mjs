// The search for files in the window: the person's own sites' remembered files show before the sites answer.
// Run with: node --test test/files-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, tick } from './helpers/tauri-harness.mjs';

const found = (name, more = {}) => ({ name, url: `https://a.example/${name}`, score: 90, link: false, page: false, host: 'a.example', kind: 'video', ...more });

test('a remembered file shows while the sites are asked, and its row takes up what their answer adds', async (t) => {
  let answer;
  const asked = [];
  const app = await bootApp({
    invokeOverrides: {
      read_sites: () => [],
      find_files: ({ place, query }) => {
        asked.push([place, query.sites]);
        if (place === 'known') return [found('moon.mp4'), found('gone.mp4')];
        return place === 'mine' ? new Promise((resolve) => (answer = resolve)) : [];
      },
    },
  });
  t.after(() => app.restore());
  const { doc } = app;
  const box = doc.querySelector('#files');
  doc.querySelector('.files__site-add input').value = 'a.example';
  doc.querySelector('.files__site-add').dispatchEvent(app.makeEvent('submit'));
  await tick();
  const field = doc.getElementById('address');
  field.value = 'moon';
  field.dispatchEvent(app.makeEvent('input'));
  await tick();
  doc.getElementById('find-files').click();
  await tick();

  const rows = () => [...box.querySelectorAll('.files__found .found__name')].map((el) => el.textContent);
  assert.deepEqual(rows(), ['moon.mp4', 'gone.mp4']);
  assert.deepEqual(asked.filter(([place]) => place === 'known' || place === 'mine').map(([, sites]) => sites), [['https://a.example/'], ['https://a.example/']]);
  const row = box.querySelector('.files__found').children[0];

  answer([found('moon.mp4', { size: 2048, thumbnail: 'https://i.example/moon.jpg' })]);
  await tick();
  assert.deepEqual(rows(), ['moon.mp4']);
  assert.equal(box.querySelector('.files__found').children[0], row, 'the same row, so its Save goes on');
  assert.match(row.querySelector('.found__meta').textContent, /2/);
  assert.ok(row.querySelector('.found__icon img'));
});

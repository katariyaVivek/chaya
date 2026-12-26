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

/** Finds `files` by name in a window whose engine answers `look_up` with `lookUp`, and gives its rows. */
async function searchFor(t, files, invokeOverrides) {
  const app = await bootApp({
    invokeOverrides: {
      find_files: ({ place }) => (place === 'odcrawler' ? files : []),
      recognise_link: ({ text }) => ({ kind: 'web', url: text }),
      ...invokeOverrides,
    },
  });
  t.after(() => app.restore());
  const field = app.doc.getElementById('address');
  field.value = 'moon';
  field.dispatchEvent(app.makeEvent('input'));
  await tick();
  app.doc.getElementById('find-files').click();
  await tick();
  const press = async (row, label) => {
    const button = [...row.querySelectorAll('button')].find((el) => el.textContent.trim() === label);
    assert.ok(button, `${label} in the row`);
    button.click();
    await tick();
  };
  return { app, press, rows: [...app.doc.querySelectorAll('.files__found .found__item')] };
}

test('a page found is read and saved in its own row, without opening it', async (t) => {
  const asked = [];
  const { app, press, rows: [row] } = await searchFor(t, [found('story', { page: true })], {
    look_up: (args) => {
      asked.push(args);
      return {
        kind: 'found', title: 'Moon walk', author: null, duration: null, thumbnail: null, live: false, signIn: null,
        choices: [{ label: '720p', detail: 'MP4', audioOnly: false }],
      };
    },
    download: (args) => {
      asked.push(args);
      return [];
    },
  });
  await press(row, 'Save…');
  assert.ok(row.querySelector('.found__state .card'), 'the qualities are in the row');
  assert.equal(app.doc.getElementById('result').children.length, 0);
  row.querySelector('.card__save .dl').click();
  await tick();
  assert.deepEqual(asked, [
    { url: 'https://a.example/story', useSignIn: false, page: true },
    { url: 'https://a.example/story', choice: '720p', subtitlePlan: { makeSubtitles: false, targetLanguage: null }, page: true },
  ]);
});

test('a page with nothing says so in its row, and another lookup takes away only one still going', async (t) => {
  const { app, press, rows: [first, second, third] } = await searchFor(
    t, [found('a', { page: true }), found('b', { page: true }), found('c', { link: true })],
    {
      look_up: ({ url }) => (url.endsWith('/b')
        ? new Promise(() => {})
        : { kind: 'failed', reason: 'nothing_here', message: 'Nothing to save was found in this page.', signIn: null }),
    },
  );
  await press(first, 'Save…');
  assert.match(first.querySelector('.found__state').textContent, /Nothing to save was found/);
  await press(second, 'Save…');
  assert.ok(second.querySelector('.found__state .card'));
  await press(third, 'Save…');
  assert.equal(second.querySelector('.found__state').children.length, 0, 'its answer would come too late');
  assert.ok(first.querySelector('.found__state .card') && third.querySelector('.found__state .card'));
  const opened = app.waitForInvoke('open_page');
  assert.ok(![...first.querySelectorAll('button')].some((el) => el.textContent === 'Open webpage'), 'said once');
  await press(first, 'Open page');
  assert.equal((await opened).args.text, 'https://a.example/a');
});

test("an album's songs and cover are counted and saved together", async (t) => {
  const saved = [];
  const { press, rows: [row] } = await searchFor(t, [found('album', { page: true })], {
    look_up: () => ({
      kind: 'found', title: 'Moon songs', author: null, duration: null, thumbnail: null, signIn: null, choices: [],
      post: { pictures: 1, videos: 0, sounds: 9 },
    }),
    download: ({ choice, page }) => {
      saved.push([choice, page]);
      return [];
    },
  });
  await press(row, 'Save…');
  assert.match(row.querySelector('.found__state').textContent, /1 picture and 9 sounds/);
  row.querySelector('.found__state .dl').click();
  await tick();
  assert.deepEqual(saved, [['post', true]]);
});

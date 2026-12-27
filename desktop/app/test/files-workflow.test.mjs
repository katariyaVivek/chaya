// The search for files in the window: the person's own sites' remembered files show before the sites answer.
// Run with: node --test test/files-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, htmlSource, tick, until, assertSameEl, makeTask } from './helpers/tauri-harness.mjs';
import { PLACES, SUGGESTED } from '../ui/files.js';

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

test('index.html exposes persistent polite atomic live regions on .files__looking and .found__state and replaces #find-files title with aria-describedby', () => {
  const lookingTag = htmlSource.match(/<div[^>]*\bclass="files__looking"[^>]*>/);
  assert.ok(lookingTag, 'expected .files__looking in index.html');
  assert.match(lookingTag[0], /\brole="status"/);
  assert.match(lookingTag[0], /\baria-live="polite"/);
  assert.match(lookingTag[0], /\baria-atomic="true"/);

  const foundStateTag = htmlSource.match(/<div[^>]*\bclass="found__state"[^>]*>/);
  assert.ok(foundStateTag, 'expected .found__state in index.html');
  assert.match(foundStateTag[0], /\brole="status"/);
  assert.match(foundStateTag[0], /\baria-live="polite"/);
  assert.match(foundStateTag[0], /\baria-atomic="true"/);

  const findFilesTag = htmlSource.match(/<button[^>]*\bid="find-files"[^>]*>/);
  assert.ok(findFilesTag, 'expected #find-files in index.html');
  assert.doesNotMatch(findFilesTag[0], /\btitle="/, '#find-files must not carry a fixed list of places: files.js writes it');
  assert.match(findFilesTag[0], /\baria-describedby="find-files-hint"/);
  assert.match(htmlSource, /<span[^>]*\bclass="sr-only"[^>]*\bid="find-files-hint"[^>]*>/);
});

test('.files__looking reuses a single .finding node across progress updates, clears on completion, and recreates on Try again', async (t) => {
  const resolvers = new Map();
  const rejecters = new Map();
  const app = await bootApp({
    invokeOverrides: {
      find_files: ({ place }) => new Promise((resolve, reject) => {
        resolvers.set(place, resolve);
        rejecters.set(place, reject);
      }),
    },
  });
  t.after(() => app.restore());

  const { doc } = app;
  const looking = doc.querySelector('.files__looking');
  assert.equal(looking.getAttribute('role'), 'status');
  assert.equal(looking.getAttribute('aria-live'), 'polite');
  assert.equal(looking.getAttribute('aria-atomic'), 'true');

  const address = doc.getElementById('address');
  address.value = 'moon';
  address.dispatchEvent(app.makeEvent('input'));
  doc.getElementById('find-files').click();
  await tick();

  // Initial search creates one .finding badge without nested role="status"
  assert.equal(looking.children.length, 1);
  const badge = looking.querySelector('.finding');
  assert.ok(badge, 'expected .finding badge while searching');
  assert.equal(badge.getAttribute('role'), null, 'nested .finding should not duplicate role="status" inside .files__looking');
  assert.equal(badge.querySelector('.finding__text').textContent, 'Looking in 11 places…');

  // Resolve places one by one: the exact same .finding node is reused while text updates in place
  const places = [...resolvers.keys()];
  resolvers.get(places[0])([]);
  await tick();
  assertSameEl(looking.querySelector('.finding'), badge, '.finding node must be reused on progress update');
  assert.equal(badge.querySelector('.finding__text').textContent, 'Looking in 10 places…');

  for (const place of places.slice(1, -2)) {
    resolvers.get(place)([]);
  }
  await tick();
  assertSameEl(looking.querySelector('.finding'), badge, '.finding node must stay mounted as places narrow to named sources');
  assert.match(badge.querySelector('.finding__text').textContent, /^Looking in .+ and .+\u2026$/);

  // Fail one remaining place and resolve the other -> search finishes and .files__looking empties
  rejecters.get(places.at(-2))('network');
  resolvers.get(places.at(-1))([]);
  await tick();
  assert.equal(looking.children.length, 0, '.files__looking must empty when all places finish');

  // Try again asks only the failed place -> creates a fresh .finding, then empties when it finishes
  const failedPlace = places.at(-2);
  const tryAgain = doc.querySelector('.files__failed button');
  tryAgain.click();
  await tick();
  assert.equal(looking.children.length, 1);
  const retryBadge = looking.querySelector('.finding');
  assert.ok(retryBadge);
  assert.match(retryBadge.querySelector('.finding__text').textContent, /^Looking in .+\u2026$/);

  resolvers.get(failedPlace)([]);
  await tick();
  assert.equal(looking.children.length, 0, '.files__looking must empty after retry completes');
});

test('every row button in .files__found names the file in aria-label, DownloadButton keeps it across all 5 states, and save/torrent errors render inside persistent .found__state', async (t) => {
  const realSetTimeout = globalThis.setTimeout;
  const settleCallbacks = [];
  globalThis.setTimeout = (fn, ms, ...args) => {
    if (ms === 900) {
      settleCallbacks.push(() => fn(...args));
      return 0;
    }
    return realSetTimeout(fn, ms, ...args);
  };
  t.after(() => {
    globalThis.setTimeout = realSetTimeout;
  });

  let saveShouldFail = true;
  const files = [
    found('ubuntu.iso', { url: 'magnet:?xt=urn:btih:abc123', link: true, seeds: 42 }),
    found('moon-page', { url: 'https://a.example/moon-page', page: true }),
    found('apollo.mp4', { url: 'https://a.example/apollo.mp4', folder: 'https://a.example/dir/' }),
  ];

  const { app, rows } = await searchFor(t, files, {
    open_torrent: () => Promise.reject('No torrent app is installed.'),
    save_found_file: () => {
      if (saveShouldFail) return Promise.reject('Disk is full.');
      return [makeTask(77, { state: 'downloading', done: 420, total: 1000, fileName: 'apollo.mp4', title: 'apollo.mp4' })];
    },
    pause_download: () => null,
    resume_download: () => null,
  });

  const [torrentRow, pageRow, fileRow] = rows;

  // 1. Torrent row button aria-label + error inside persistent .found__state without redundant role="status"
  const torrentBtn = torrentRow.querySelector('.found__action button');
  assert.equal(torrentBtn.textContent, 'Open in torrent app');
  assert.equal(torrentBtn.getAttribute('aria-label'), 'Open in torrent app: ubuntu.iso');
  const torrentState = torrentRow.querySelector('.found__state');
  assert.equal(torrentState.getAttribute('role'), 'status');
  assert.equal(torrentState.getAttribute('aria-live'), 'polite');
  torrentBtn.click();
  await tick();
  assertSameEl(torrentRow.querySelector('.found__state'), torrentState, '.found__state must not be recreated on torrent error');
  const torrentWhy = torrentState.querySelector('.found__why');
  assert.ok(torrentWhy);
  assert.equal(torrentWhy.textContent, 'No torrent app is installed.');
  assert.equal(torrentWhy.getAttribute('role'), null, '.found__why must not carry redundant role="status"');

  // 2. Page row buttons aria-labels
  const pageButtons = [...pageRow.querySelectorAll('.found__action button')];
  assert.equal(pageButtons[0].textContent, 'Open page');
  assert.equal(pageButtons[0].getAttribute('aria-label'), 'Open page for moon-page');
  assert.equal(pageButtons[1].textContent, 'Save…');
  assert.equal(pageButtons[1].getAttribute('aria-label'), 'Save moon-page…');

  // 3. Direct file row: folder pill + DownloadButton across idle, error, progress, paused, done, saved
  const fileButtons = [...fileRow.querySelectorAll('.found__action button')];
  assert.equal(fileButtons[0].textContent, 'Open folder');
  assert.equal(fileButtons[0].getAttribute('aria-label'), 'Open folder for apollo.mp4');
  const saveBtn = fileButtons[1];
  assert.equal(saveBtn.querySelector('.dl__label').textContent, 'Save');
  assert.equal(saveBtn.getAttribute('aria-label'), 'Save apollo.mp4');

  // Save failure renders inside persistent .found__state live region
  const fileState = fileRow.querySelector('.found__state');
  assert.equal(fileState.getAttribute('role'), 'status');
  assert.equal(fileState.getAttribute('aria-live'), 'polite');
  saveBtn.click();
  await tick();
  assertSameEl(fileRow.querySelector('.found__state'), fileState, '.found__state must stay persistent on save failure');
  assert.equal(fileState.querySelector('.card__error')?.textContent, 'Disk is full.');
  assert.equal(saveBtn.getAttribute('aria-label'), 'Save apollo.mp4');

  // Retry save succeeds -> progress -> paused -> done -> saved all preserve file.name in aria-label
  saveShouldFail = false;
  saveBtn.click();
  await tick();
  assert.equal(saveBtn.dataset.state, 'progress');
  assert.equal(saveBtn.getAttribute('aria-label'), 'Downloading apollo.mp4, 42%. Press to pause.');

  app.emit('download', { type: 'changed', task: makeTask(77, { state: 'paused', done: 420, total: 1000, fileName: 'apollo.mp4', title: 'apollo.mp4' }) });
  await tick();
  assert.equal(saveBtn.dataset.state, 'paused');
  assert.equal(saveBtn.getAttribute('aria-label'), 'Paused apollo.mp4 at 42%. Press to resume.');

  app.emit('download', { type: 'changed', task: makeTask(77, { state: 'completed', done: 1000, total: 1000, fileName: 'apollo.mp4', title: 'apollo.mp4' }) });
  await tick();
  assert.equal(saveBtn.dataset.state, 'done');
  assert.equal(saveBtn.getAttribute('aria-label'), 'Downloaded apollo.mp4');

  assert.equal(settleCallbacks.length, 1, 'complete should schedule settle');
  settleCallbacks[0]();
  assert.equal(saveBtn.dataset.state, 'saved');
  assert.equal(saveBtn.querySelector('.dl__label').textContent, 'Saved');
  assert.equal(saveBtn.getAttribute('aria-label'), 'Saved apollo.mp4');
});

test('showPageMedia() gives DownloadButton the item name and renders save_found failures inside persistent .found__state', async (t) => {
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({ kind: 'search', query: text }),
      open_page: ({ text }) => `https://${text}`,
      page_media: () => ({
        url: 'https://video.example/watch',
        items: [{ url: 'https://video.example/stream.mp4', name: 'Launch Clip.mp4', kind: 'video', host: 'video.example', savable: true, main: true }],
        ads: { blocked: 0, siteOn: true, allOn: true },
      }),
      save_found: () => Promise.reject('Stream expired.'),
    },
  });
  t.after(() => app.restore());

  const { doc } = app;
  doc.getElementById('address').value = 'video.example/watch';
  doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
  await until(() => doc.querySelector('#found .found__item'), 'page media item rendered');

  const row = doc.querySelector('#found .found__item');
  const state = row.querySelector('.found__state');
  const dlBtn = row.querySelector('.found__action .dl');
  assert.equal(state.getAttribute('role'), 'status');
  assert.equal(state.getAttribute('aria-live'), 'polite');
  assert.equal(dlBtn.getAttribute('aria-label'), 'Download Launch Clip.mp4');

  dlBtn.click();
  await tick();
  assertSameEl(row.querySelector('.found__state'), state, '.found__state must stay persistent on page media save error');
  assert.equal(state.querySelector('.card__error')?.textContent, 'Stream expired.');
});

test('mineField sets aria-invalid="true" only on refused addresses and clears it on input, plugin warning, suggested plugin click, valid submit, and close', async (t) => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: ({ sites }) => sites.map((address) => ({ address, count: 1, whole: true, plugin: false, problem: null })),
      stop_finding_files: () => null,
    },
  });
  t.after(() => app.restore());

  const { doc } = app;
  const address = doc.getElementById('address');
  address.value = 'moon';
  address.dispatchEvent(app.makeEvent('input'));
  doc.getElementById('find-files').click();
  doc.querySelector('.files__manage').click();
  await tick();

  const form = doc.querySelector('.files__site-add');
  const mineField = form.querySelector('input');
  const mineWrong = doc.querySelector('.files__site-wrong');

  assert.equal(mineField.getAttribute('aria-invalid'), null, 'starts without aria-invalid');

  // 1. Invalid address -> aria-invalid="true"
  mineField.value = 'not a url';
  form.dispatchEvent(app.makeEvent('submit'));
  assert.equal(mineField.getAttribute('aria-invalid'), 'true');
  assert.match(mineWrong.textContent, /not a site's address/i);

  // 2. Typing clears aria-invalid
  mineField.dispatchEvent(app.makeEvent('input'));
  assert.equal(mineField.getAttribute('aria-invalid'), null);

  // 3. Valid submission leaves aria-invalid unset
  mineField.value = 'a.example';
  form.dispatchEvent(app.makeEvent('submit'));
  await tick();
  assert.equal(mineField.getAttribute('aria-invalid'), null);

  // 4. Duplicate address -> aria-invalid="true"
  mineField.value = 'a.example';
  form.dispatchEvent(app.makeEvent('submit'));
  assert.equal(mineField.getAttribute('aria-invalid'), 'true');
  assert.match(mineWrong.textContent, /listed already/i);

  // 5. Clicking suggested plugin clears aria-invalid and shows PLUGIN_WARNING without setting aria-invalid
  const suggestedBtn = doc.querySelector('.files__suggested button[data-suggested-site]');
  suggestedBtn.dispatchEvent(app.makeEvent('click', { detail: 1 }));
  await tick();
  assert.equal(mineField.getAttribute('aria-invalid'), null, 'PLUGIN_WARNING must not set aria-invalid');
  assert.match(mineWrong.textContent, /search plugin/i);

  // 6. Manual plugin URL submission after an invalid error also clears aria-invalid for PLUGIN_WARNING
  mineField.value = 'bad';
  form.dispatchEvent(app.makeEvent('submit'));
  assert.equal(mineField.getAttribute('aria-invalid'), 'true');
  mineField.value = 'https://github.com/someone/repo/blob/main/search.py';
  form.dispatchEvent(app.makeEvent('submit'));
  assert.equal(mineField.getAttribute('aria-invalid'), null, 'manual plugin warning must clear aria-invalid');
  assert.match(mineWrong.textContent, /search plugin/i);

  // 7. Over-limit (20 sites) -> aria-invalid="true", then closing Your sites clears it
  for (let i = 2; i <= 20; i++) {
    mineField.value = `site${i}.example`;
    form.dispatchEvent(app.makeEvent('submit'));
  }
  await tick();
  mineField.value = 'site21.example';
  form.dispatchEvent(app.makeEvent('submit'));
  assert.equal(mineField.getAttribute('aria-invalid'), 'true');
  assert.match(mineWrong.textContent, /20 sites at most/i);

  doc.querySelector('.files__manage').click();
  assert.equal(mineField.getAttribute('aria-invalid'), null, 'closing Your sites clears aria-invalid');
});

test('#find-files says who receives the words, in its tooltip and its description, as user sites change', async (t) => {
  const app = await bootApp({
    invokeOverrides: {
      find_files: () => [],
      read_sites: ({ sites }) => sites.map((address) => ({ address, count: 1, whole: true, plugin: false, problem: null })),
    },
  });
  t.after(() => app.restore());

  const { doc } = app;
  const offer = doc.getElementById('find-files');
  const hintId = offer.getAttribute('aria-describedby');
  assert.equal(hintId, 'find-files-hint');
  const hint = doc.getElementById(hintId);
  assert.ok(hint);
  const bothSay = () => {
    assert.match(hint.textContent, /receive the words\.$/);
    assert.equal(offer.title, hint.textContent, 'the tooltip must say what the description says');
  };
  bothSay();

  // Initially lists all 11 built-in sources in PLACES, not "your sites"
  for (const [place, name] of PLACES) {
    if (place === 'mine') assert.ok(!hint.textContent.includes(name));
    else assert.ok(hint.textContent.includes(name), `initial hint missing ${name}`);
  }

  // Adding a user site updates #find-files-hint to include "your sites"
  const address = doc.getElementById('address');
  address.value = 'moon';
  address.dispatchEvent(app.makeEvent('input'));
  offer.click();
  doc.querySelector('.files__manage').click();
  await tick();

  const form = doc.querySelector('.files__site-add');
  form.querySelector('input').value = 'a.example';
  form.dispatchEvent(app.makeEvent('submit'));
  await tick();
  assert.ok(hint.textContent.includes('your sites'), 'hint must include your sites after adding one');
  bothSay();

  // Removing the last user site removes "your sites" from #find-files-hint
  doc.querySelector('.files__sites button[data-remove-site]').click();
  await tick();
  assert.ok(!hint.textContent.includes('your sites'), 'hint must omit your sites after removing the last one');
  bothSay();
  assert.ok(SUGGESTED['Internet Archive torrents'], 'SUGGESTED remains available');
});

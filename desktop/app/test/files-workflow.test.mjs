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
    { url: 'https://a.example/story', choice: '720p', subtitlePlan: { makeSubtitles: false, targetLanguage: null }, useSignIn: false, page: true },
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

test("a result's row preserves useSignIn across Try again and download, while unsigned rows stay unsigned", async (t) => {
  const url = 'https://www.youtube.com/watch?v=rowmember1';
  const lookupCalls = [];
  const downloadCalls = [];
  let signedInAttempt = 0;

  const { press, rows: [row] } = await searchFor(t, [found('rowmember', { url, link: true })], {
    recognise_link: ({ text }) => ({
      kind: 'media',
      platform: 'youtube',
      id: 'rowmember1',
      url: text,
      site: 'YouTube',
      lookingFor: 'video',
    }),
    look_up: (args) => {
      lookupCalls.push(args);
      if (!args.useSignIn) {
        return { kind: 'failed', reason: 'needs_login', message: 'This needs a signed-in account.', signIn: 'use' };
      }
      signedInAttempt += 1;
      if (signedInAttempt === 1) {
        return { kind: 'failed', reason: 'network', message: 'Check your connection.' };
      }
      return {
        kind: 'found',
        title: 'Row Members Video',
        author: 'Creator',
        duration: null,
        thumbnail: null,
        choices: [{ label: '720p', detail: 'MP4', audioOnly: false }],
      };
    },
    download: (args) => {
      downloadCalls.push(args);
      return [];
    },
  });

  await press(row, 'Save…');
  assert.deepEqual(lookupCalls[0], { url, useSignIn: false, page: true });

  await press(row, 'Use my sign-in');
  assert.deepEqual(lookupCalls[1], { url, useSignIn: true, page: true });

  await press(row, 'Try again');
  assert.deepEqual(lookupCalls[2], { url, useSignIn: true, page: true });

  row.querySelector('.card__save .dl').click();
  await tick();
  assert.deepEqual(downloadCalls, [
    {
      url,
      choice: '720p',
      subtitlePlan: { makeSubtitles: false, targetLanguage: null },
      useSignIn: true,
      page: true,
    },
  ]);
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

test('inline Save… sets disclosure attributes, hands focus to the card, routes Tab/Shift+Tab, toggles collapse, and resets aria-expanded on leaveRow', async (t) => {
  let pendingResolve;
  const { app, rows: [pageRow, linkRow, fileRow] } = await searchFor(
    t,
    [
      found('first-page', { page: true }),
      found('second-link', { link: true }),
      found('third-file.mp4'),
    ],
    {
      look_up: ({ url }) => {
        if (url.endsWith('/first-page')) {
          return {
            kind: 'found',
            title: 'First Page Video',
            author: 'Channel',
            duration: null,
            thumbnail: null,
            live: false,
            signIn: null,
            choices: [
              { label: '720p', detail: 'MP4', audioOnly: false },
              { label: 'Audio only', detail: 'M4A', audioOnly: true },
            ],
          };
        }
        return new Promise((resolve) => (pendingResolve = resolve));
      },
    },
  );

  const { doc } = app;
  const pageState = pageRow.querySelector('.found__state');
  const linkState = linkRow.querySelector('.found__state');
  const pageButtons = [...pageRow.querySelectorAll('.found__action button')];
  const [pageOpenBtn, pageSaveBtn] = pageButtons;
  const linkSaveBtn = [...linkRow.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');
  const fileSaveBtn = fileRow.querySelector('.found__action button');

  // Unique IDs and initial disclosure attributes on both page and link rows
  assert.ok(pageState.id, 'page row .found__state must have an id');
  assert.ok(linkState.id, 'link row .found__state must have an id');
  assert.notEqual(pageState.id, linkState.id, 'each inline row .found__state must have a unique id');
  assert.equal(pageSaveBtn.getAttribute('aria-controls'), pageState.id);
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'false');
  assert.equal(linkSaveBtn.getAttribute('aria-controls'), linkState.id);
  assert.equal(linkSaveBtn.getAttribute('aria-expanded'), 'false');

  // Activating Save… expands the card, sets aria-expanded="true", and focuses the mounted card (tabindex="-1")
  pageSaveBtn.focus();
  pageSaveBtn.click();
  await tick();
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'true');
  const card = pageState.querySelector('.card');
  assert.ok(card, 'expected inline lookup card');
  assert.equal(card.getAttribute('tabindex'), '-1');
  assertSameEl(doc.activeElement, card, 'opening inline lookup must move focus to mounted card');

  // Shift+Tab from mounted card returns focus to Save…
  const shiftFromCard = app.makeEvent('keydown', { key: 'Tab', shiftKey: true });
  card.dispatchEvent(shiftFromCard);
  assert.equal(shiftFromCard.defaultPrevented, true);
  assertSameEl(doc.activeElement, pageSaveBtn, 'Shift+Tab from inline card must return to Save…');

  // Tab from expanded Save… moves into the first tabbable control inside .found__state
  const tabFromSave = app.makeEvent('keydown', { key: 'Tab' });
  pageSaveBtn.dispatchEvent(tabFromSave);
  assert.equal(tabFromSave.defaultPrevented, true);
  const firstRadio = pageState.querySelector('[role="radio"][aria-checked="true"]');
  assert.ok(firstRadio);
  assertSameEl(doc.activeElement, firstRadio, 'Tab from expanded Save… must enter .found__state');

  // Shift+Tab from first focusable control inside .found__state returns to Save…
  const shiftFromFirst = app.makeEvent('keydown', { key: 'Tab', shiftKey: true });
  firstRadio.dispatchEvent(shiftFromFirst);
  assert.equal(shiftFromFirst.defaultPrevented, true);
  assertSameEl(doc.activeElement, pageSaveBtn, 'Shift+Tab from first control in .found__state must return to Save…');

  // Tab from last focusable control inside .found__state exits to next row (not looping back to Open page / Save…)
  const inlineSaveBtn = [...pageState.querySelectorAll('.card__save .dl')].find((b) => !b.hidden);
  assert.ok(inlineSaveBtn, 'expected visible Save button in inline card');
  inlineSaveBtn.focus();
  const tabFromLast = app.makeEvent('keydown', { key: 'Tab' });
  inlineSaveBtn.dispatchEvent(tabFromLast);
  assert.equal(tabFromLast.defaultPrevented, true);
  const linkOpenBtn = [...linkRow.querySelectorAll('.found__action button')][0];
  assertSameEl(doc.activeElement, linkOpenBtn, 'Tab past last inline card control must move to next row');
  assert.notEqual(doc.activeElement, pageOpenBtn, 'Tab must not loop back to Open page');
  assert.notEqual(doc.activeElement, pageSaveBtn, 'Tab must not loop back to Save…');

  // Shift+Tab from Open page of an expanded row must leave the row instead of entering its own .found__state
  pageOpenBtn.focus();
  const shiftFromOpenPage = app.makeEvent('keydown', { key: 'Tab', shiftKey: true });
  pageOpenBtn.dispatchEvent(shiftFromOpenPage);
  assert.equal(shiftFromOpenPage.defaultPrevented, true);
  assert.ok(!pageRow.contains(doc.activeElement), 'Shift+Tab from Open page must not jump into its own .found__state');

  // Activating Save… again while open collapses the card and resets aria-expanded="false"
  pageSaveBtn.focus();
  pageSaveBtn.click();
  await tick();
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'false');
  assert.equal(pageState.children.length, 0, 'toggling Save… while open must collapse inline card');
  assertSameEl(doc.activeElement, pageSaveBtn, 'collapsing via Save… must keep focus on Save…');

  // Opening a waiting lookup on linkRow, then starting a lookup on pageRow triggers leaveRow() and resets linkRow aria-expanded="false"
  linkSaveBtn.focus();
  linkSaveBtn.click();
  await tick();
  assert.equal(linkSaveBtn.getAttribute('aria-expanded'), 'true');
  const linkCard = linkState.querySelector('.card');
  assert.ok(linkCard);
  assertSameEl(doc.activeElement, linkCard, 'link row inline lookup must also focus mounted card');

  // While loading (no focusable children in card), Tab from card exits to fileRow instead of looping back to row actions
  const tabFromLoadingCard = app.makeEvent('keydown', { key: 'Tab' });
  linkCard.dispatchEvent(tabFromLoadingCard);
  assert.equal(tabFromLoadingCard.defaultPrevented, true);
  assertSameEl(doc.activeElement, fileSaveBtn, 'Tab from empty/loading inline card must move to next row');

  // Now open pageRow while linkRow is still waiting -> leaveRow clears linkRow and resets its aria-expanded
  pageSaveBtn.click();
  await tick();
  assert.equal(linkState.children.length, 0, 'leaveRow must clear waiting linkRow');
  assert.equal(linkSaveBtn.getAttribute('aria-expanded'), 'false', 'leaveRow must reset aria-expanded="false" on cleared waiting row');
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'true');
  pendingResolve?.({ kind: 'failed', reason: 'nothing_here', message: 'Late answer', signIn: null });
  await tick();
  assert.equal(linkState.children.length, 0, 'late answer for cleared waiting row must not remount');
});

test('Escape collapses an open inline lookup card and restores focus to Save… before a second Escape closes #files', async (t) => {
  let pendingResolve;
  const { app, rows: [pageRow, waitingRow] } = await searchFor(
    t,
    [found('story', { page: true }), found('slow', { link: true })],
    {
      look_up: ({ url }) => {
        if (url.endsWith('/slow')) return new Promise((resolve) => (pendingResolve = resolve));
        return {
          kind: 'found',
          title: 'Moon walk',
          author: null,
          duration: null,
          thumbnail: null,
          live: false,
          signIn: null,
          choices: [{ label: '720p', detail: 'MP4', audioOnly: false }],
        };
      },
      read_sites: () => [],
      stop_finding_files: () => null,
    },
  );

  const { doc } = app;
  const filesBox = doc.getElementById('files');
  const address = doc.getElementById('address');
  const pageState = pageRow.querySelector('.found__state');
  const pageSaveBtn = [...pageRow.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');
  const waitingState = waitingRow.querySelector('.found__state');
  const waitingSaveBtn = [...waitingRow.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');

  // Open inline card on pageRow, then also open Your sites (#files-sites)
  pageSaveBtn.focus();
  pageSaveBtn.click();
  await tick();
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'true');
  assert.ok(pageState.querySelector('.card'));

  const manageBtn = filesBox.querySelector('.files__manage');
  const sitesPanel = doc.getElementById('files-sites');
  manageBtn.click();
  await tick();
  assert.equal(sitesPanel.hidden, false, '#files-sites should open');

  // Escape #1 closes #files-sites first (preserving #417 order) while leaving inline card open
  doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  assert.equal(sitesPanel.hidden, true, 'Escape must close #files-sites before inline card');
  assertSameEl(doc.activeElement, manageBtn, 'closing #files-sites must restore focus to .files__manage');
  assert.ok(pageState.querySelector('.card'), 'inline card must remain open after closing #files-sites');
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'true');

  // Escape #2 collapses the inline card, restores focus to Save…, and keeps #files visible
  doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  assert.equal(pageState.children.length, 0, 'Escape must collapse open inline card');
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'false', 'Escape collapse must set aria-expanded="false"');
  assert.equal(filesBox.hidden, false, '#files must stay visible when collapsing inline card');
  assertSameEl(doc.activeElement, pageSaveBtn, 'Escape collapse must restore focus to Save…');

  // Also test Escape collapsing an in-flight inline lookup before it resolves
  waitingSaveBtn.focus();
  waitingSaveBtn.click();
  await tick();
  assert.equal(waitingSaveBtn.getAttribute('aria-expanded'), 'true');
  doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  assert.equal(waitingState.children.length, 0);
  assert.equal(waitingSaveBtn.getAttribute('aria-expanded'), 'false');
  assert.equal(filesBox.hidden, false);
  assertSameEl(doc.activeElement, waitingSaveBtn, 'Escape on in-flight inline card must restore focus to Save…');
  pendingResolve?.({ kind: 'found', title: 'Late', choices: [{ label: '720p', detail: 'MP4' }] });
  await tick();
  assert.equal(waitingState.children.length, 0, 'cancelled in-flight lookup must not reappear');

  // Next Escape closes #files and restores focus to #address
  doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  assert.equal(filesBox.hidden, true, 'second Escape must close #files');
  assertSameEl(doc.activeElement, address, 'closing #files must return focus to #address');
});

test('Try again and Use my sign-in keep focus inside the lookup container in both inline rows and #result', async (t) => {
  let inlineAttempts = 0;
  const { app, rows: [row] } = await searchFor(t, [found('protected', { page: true })], {
    recognise_link: ({ text }) => ({
      kind: 'media',
      platform: 'youtube',
      id: 'abc',
      url: text,
      site: 'YouTube',
      lookingFor: 'video',
    }),
    look_up: ({ useSignIn }) => {
      inlineAttempts += 1;
      if (useSignIn) {
        return {
          kind: 'found',
          title: 'Signed-in Video',
          author: 'Creator',
          choices: [{ label: '720p', detail: 'MP4', audioOnly: false }],
        };
      }
      return {
        kind: 'failed',
        reason: 'network',
        signIn: 'use',
        message: 'Temporary failure, try again or use sign-in.',
      };
    },
  });

  const { doc } = app;
  const place = row.querySelector('.found__state');
  const saveBtn = [...row.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');

  // 1. Inline row: Try again keeps focus on the replacement card inside .found__state (never document.body)
  saveBtn.focus();
  saveBtn.click();
  await tick();
  const inlineTryAgain = [...place.querySelectorAll('.card__actions button')].find((b) => b.textContent === 'Try again');
  assert.ok(inlineTryAgain, 'expected Try again button in inline row');
  inlineTryAgain.focus();
  assertSameEl(doc.activeElement, inlineTryAgain);
  inlineTryAgain.click();
  assert.notEqual(doc.activeElement, doc.body, 'inline Try again must never drop focus to document.body');
  assert.ok(place.contains(doc.activeElement), 'inline Try again must keep focus inside .found__state');
  assertSameEl(doc.activeElement, place.querySelector('.card'), 'inline Try again must focus replacement card');
  await tick();
  assert.ok(place.contains(doc.activeElement), 'focus stays inside .found__state after retry settles');

  // 2. Inline row: Use my sign-in keeps focus on the replacement card inside .found__state
  const inlineSignIn = [...place.querySelectorAll('.card__actions button')].find((b) => b.textContent === 'Use my sign-in');
  assert.ok(inlineSignIn, 'expected Use my sign-in button in inline row');
  inlineSignIn.focus();
  inlineSignIn.click();
  assert.notEqual(doc.activeElement, doc.body, 'inline Use my sign-in must never drop focus to document.body');
  assert.ok(place.contains(doc.activeElement), 'inline Use my sign-in must keep focus inside .found__state');
  assertSameEl(doc.activeElement, place.querySelector('.card'), 'inline Use my sign-in must focus replacement card');
  await tick();
  assert.equal(place.querySelector('.card__title').textContent, 'Signed-in Video');
  assert.ok(place.contains(doc.activeElement));

  // 3. Top-level #result: Try again and Use my sign-in keep focus inside #result (never document.body)
  doc.querySelector('.files__close').click();
  await tick();
  const result = doc.getElementById('result');
  const address = doc.getElementById('address');
  address.value = 'https://www.youtube.com/watch?v=abc';
  doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
  await until(() => result.querySelector('.card--failed') !== null, 'top-level failed lookup card');

  const topTryAgain = [...result.querySelectorAll('.card__actions button')].find((b) => b.textContent === 'Try again');
  assert.ok(topTryAgain, 'expected Try again button in #result');
  topTryAgain.focus();
  assertSameEl(doc.activeElement, topTryAgain);
  topTryAgain.click();
  assert.notEqual(doc.activeElement, doc.body, '#result Try again must never drop focus to document.body');
  assert.ok(result.contains(doc.activeElement), '#result Try again must keep focus inside #result');
  assertSameEl(doc.activeElement, result.querySelector('.card'), '#result Try again must focus replacement card');
  await tick();

  const topSignIn = [...result.querySelectorAll('.card__actions button')].find((b) => b.textContent === 'Use my sign-in');
  assert.ok(topSignIn, 'expected Use my sign-in button in #result');
  topSignIn.focus();
  topSignIn.click();
  assert.notEqual(doc.activeElement, doc.body, '#result Use my sign-in must never drop focus to document.body');
  assert.ok(result.contains(doc.activeElement), '#result Use my sign-in must keep focus inside #result');
  assertSameEl(doc.activeElement, result.querySelector('.card'), '#result Use my sign-in must focus replacement card');
  await tick();
  assert.equal(result.querySelector('.card__title').textContent, 'Signed-in Video');
  assert.ok(result.contains(doc.activeElement));
  assert.ok(inlineAttempts >= 4);
});

test('inline lookup rows clear live-region attributes on .found__state while direct-file, torrent, and page-media rows keep them', async (t) => {
  let pendingResolve;
  const files = [
    found('video-page', { url: 'https://a.example/video-page', page: true }),
    found('video-link', { url: 'https://a.example/video-link', link: true }),
    found('ubuntu.iso', { url: 'magnet:?xt=urn:btih:def456', link: true, seeds: 12 }),
    found('direct.mp4', { url: 'https://a.example/direct.mp4' }),
  ];

  const { app, rows } = await searchFor(t, files, {
    look_up: ({ url }) => {
      if (url.endsWith('/video-page')) {
        return new Promise((resolve) => (pendingResolve = resolve));
      }
      return {
        kind: 'found',
        title: 'Linked Video',
        author: 'Author',
        duration: '2:10',
        thumbnail: null,
        live: false,
        signIn: null,
        choices: [
          { label: '1080p', detail: 'MP4', audioOnly: false },
          { label: '720p', detail: 'MP4', audioOnly: false },
        ],
      };
    },
    recognise_link: ({ text }) => (text.startsWith('http')
      ? { kind: 'web', url: text }
      : { kind: 'search', query: text }),
    open_page: ({ text }) => `https://${text}`,
    page_media: () => ({
      url: 'https://video.example/watch',
      items: [{ url: 'https://video.example/stream.mp4', name: 'Clip.mp4', kind: 'video', host: 'video.example', savable: true, main: true }],
      ads: { blocked: 0, siteOn: true, allOn: true },
    }),
  });

  const [pageRow, linkRow, torrentRow, directRow] = rows;
  const pageState = pageRow.querySelector('.found__state');
  const linkState = linkRow.querySelector('.found__state');
  const torrentState = torrentRow.querySelector('.found__state');
  const directState = directRow.querySelector('.found__state');

  const assertNoLiveRegion = (el, label) => {
    assert.equal(el.getAttribute('role'), null, `${label} must not have role`);
    assert.equal(el.getAttribute('aria-live'), null, `${label} must not have aria-live`);
    assert.equal(el.getAttribute('aria-atomic'), null, `${label} must not have aria-atomic`);
  };
  const assertPersistentLiveRegion = (el, label) => {
    assert.equal(el.getAttribute('role'), 'status', `${label} must keep role="status"`);
    assert.equal(el.getAttribute('aria-live'), 'polite', `${label} must keep aria-live="polite"`);
    assert.equal(el.getAttribute('aria-atomic'), 'true', `${label} must keep aria-atomic="true"`);
  };

  // 1. Initial attributes by row type
  assertNoLiveRegion(pageState, 'page row .found__state');
  assertNoLiveRegion(linkState, 'link row .found__state');
  assertPersistentLiveRegion(torrentState, 'torrent row .found__state');
  assertPersistentLiveRegion(directState, 'direct-file row .found__state');

  // 2. Inline loading on pageRow: single role="status" on .finding, none on .found__state
  const pageSaveBtn = [...pageRow.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');
  const linkSaveBtn = [...linkRow.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');
  pageSaveBtn.click();
  await tick();

  assertNoLiveRegion(pageState, 'loading page row .found__state');
  const statusElsWhileLoading = [...pageState.querySelectorAll('[role="status"]')];
  assert.equal(statusElsWhileLoading.length, 1, 'inline loading must expose a single role="status"');
  assert.ok(statusElsWhileLoading[0].classList.contains('finding'), 'the single role="status" during loading must be .finding');
  assert.equal(pageState.querySelector('.card__meta').getAttribute('role'), null);

  // 3. Resolved quality picker + subtitle controls on pageRow: updates keep .found__state free of live-region attributes
  pendingResolve({
    kind: 'found',
    title: 'Page Video',
    author: 'Creator',
    duration: '1:05',
    thumbnail: null,
    live: false,
    signIn: null,
    choices: [
      { label: '1080p', detail: 'MP4', audioOnly: false },
      { label: '720p', detail: 'MP4', audioOnly: false },
      { label: 'Audio only', detail: 'M4A', audioOnly: true },
    ],
  });
  await tick();

  assertNoLiveRegion(pageState, 'resolved page row .found__state');
  assert.equal(pageState.querySelectorAll('[role="status"]').length, 0, 'resolved quality picker must have no role="status"');
  const radios = [...pageState.querySelectorAll('[role="radio"]')];
  assert.equal(radios.length, 3);
  radios[1].click();
  assert.equal(radios[1].getAttribute('aria-checked'), 'true');
  const subsCheck = pageState.querySelector('.paste-subs__check');
  subsCheck.checked = true;
  subsCheck.dispatchEvent(app.makeEvent('change'));
  const translateSelect = pageState.querySelector('.paste-subs__select');
  if (translateSelect.options.length > 1) {
    translateSelect.value = translateSelect.options[1].value;
    translateSelect.dispatchEvent(app.makeEvent('change'));
  }
  assertNoLiveRegion(pageState, 'page row .found__state after quality and subtitle control updates');

  // 4. Switching to linkRow and collapsing via Escape preserves disclosure attributes and never restores live-region attributes
  linkSaveBtn.click();
  await tick();
  assert.equal(linkSaveBtn.getAttribute('aria-controls'), linkState.id);
  assert.equal(linkSaveBtn.getAttribute('aria-expanded'), 'true');
  assertNoLiveRegion(linkState, 'open link row .found__state');

  app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  assert.equal(linkSaveBtn.getAttribute('aria-expanded'), 'false');
  assert.equal(linkSaveBtn.getAttribute('aria-controls'), linkState.id);
  assertNoLiveRegion(linkState, 'collapsed link row .found__state');
  assertNoLiveRegion(pageState, 'page row .found__state after collapsing active link row');

  app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  assert.equal(pageSaveBtn.getAttribute('aria-expanded'), 'false');
  assert.equal(pageSaveBtn.getAttribute('aria-controls'), pageState.id);
  assertNoLiveRegion(pageState, 'collapsed page row .found__state');

  // 5. showPageMedia() rows still keep their persistent polite atomic live region
  app.doc.getElementById('address').value = 'video.example/watch';
  app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
  await until(() => app.doc.querySelector('#found .found__item'), 'page media row rendered');
  const mediaState = app.doc.querySelector('#found .found__item .found__state');
  assertPersistentLiveRegion(mediaState, 'showPageMedia() .found__state');
});

test('inline failed lookups announce errors on .card__meta across Try again and Use my sign-in without live-region attributes on .found__state or .card__actions', async (t) => {
  let pendingRetry;
  let attempts = 0;
  const { app, rows: [row] } = await searchFor(t, [found('protected', { page: true })], {
    recognise_link: ({ text }) => ({
      kind: 'media',
      platform: 'youtube',
      id: 'xyz',
      url: text,
      site: 'YouTube',
      lookingFor: 'video',
    }),
    look_up: ({ useSignIn }) => {
      attempts += 1;
      if (attempts === 1) {
        return {
          kind: 'failed',
          reason: 'network',
          signIn: 'use',
          message: 'Temporary failure, try again or use sign-in.',
        };
      }
      if (attempts === 2) {
        return new Promise((resolve) => (pendingRetry = resolve));
      }
      if (useSignIn) {
        return new Promise((resolve) => (pendingRetry = resolve));
      }
      return {
        kind: 'failed',
        reason: 'network',
        signIn: 'use',
        message: 'Top-level failure.',
      };
    },
  });

  const { doc } = app;
  const place = row.querySelector('.found__state');
  const saveBtn = [...row.querySelectorAll('.found__action button')].find((b) => b.textContent.trim() === 'Save…');

  // 1. Initial inline failure: .card__meta has role="status" and aria-live="polite"; .found__state and .card__actions do not
  saveBtn.click();
  await tick();
  assert.equal(place.getAttribute('role'), null);
  assert.equal(place.getAttribute('aria-live'), null);
  assert.equal(place.getAttribute('aria-atomic'), null);
  const firstMeta = place.querySelector('.card__meta');
  assert.equal(firstMeta.textContent, 'Temporary failure, try again or use sign-in.');
  assert.equal(firstMeta.getAttribute('role'), 'status');
  assert.equal(firstMeta.getAttribute('aria-live'), 'polite');
  const firstActions = place.querySelector('.card__actions');
  assert.equal(firstActions.getAttribute('role'), null);
  assert.equal(firstActions.getAttribute('aria-live'), null);

  // 2. Try again: replacement card's .card__meta starts without role="status" while loading, then gains it if retry fails again
  const tryAgainBtn = [...firstActions.querySelectorAll('button')].find((b) => b.textContent === 'Try again');
  tryAgainBtn.click();
  const loadingMeta = place.querySelector('.card__meta');
  assert.equal(loadingMeta.getAttribute('role'), null, 'replacement card .card__meta must not have role="status" while loading');
  assert.equal(loadingMeta.getAttribute('aria-live'), null);
  assert.equal(place.querySelectorAll('[role="status"]').length, 1, 'loading retry must only have role="status" on .finding');
  assert.ok(place.querySelector('.finding[role="status"]'));

  pendingRetry({
    kind: 'failed',
    reason: 'network',
    signIn: 'use',
    message: 'Still unavailable. Try with sign-in.',
  });
  await tick();
  const retryFailedMeta = place.querySelector('.card__meta');
  assert.equal(retryFailedMeta.textContent, 'Still unavailable. Try with sign-in.');
  assert.equal(retryFailedMeta.getAttribute('role'), 'status');
  assert.equal(retryFailedMeta.getAttribute('aria-live'), 'polite');
  assert.equal(place.querySelector('.card__actions').getAttribute('role'), null);

  // 3. Use my sign-in: replacement card's .card__meta starts without role="status" while loading, and stays without it when lookup succeeds
  const signInBtn = [...place.querySelectorAll('.card__actions button')].find((b) => b.textContent === 'Use my sign-in');
  signInBtn.click();
  const signInLoadingMeta = place.querySelector('.card__meta');
  assert.equal(signInLoadingMeta.getAttribute('role'), null);
  assert.equal(signInLoadingMeta.getAttribute('aria-live'), null);
  assert.equal(place.querySelectorAll('[role="status"]').length, 1);

  pendingRetry({
    kind: 'found',
    title: 'Signed-in Video',
    author: 'Creator',
    choices: [{ label: '720p', detail: 'MP4', audioOnly: false }],
  });
  await tick();
  const foundMeta = place.querySelector('.card__meta');
  assert.equal(foundMeta.getAttribute('role'), null, 'succeeded inline lookup .card__meta must not have role="status"');
  assert.equal(foundMeta.getAttribute('aria-live'), null);
  assert.equal(place.getAttribute('role'), null);

  // 4. Top-level #result failed lookup leaves .card__meta without role="status" because #result itself has aria-live="polite"
  doc.querySelector('.files__close').click();
  await tick();
  const result = doc.getElementById('result');
  assert.equal(result.getAttribute('aria-live'), 'polite');
  doc.getElementById('address').value = 'https://www.youtube.com/watch?v=xyz';
  doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
  await until(() => result.querySelector('.card--failed') !== null, 'top-level failed card rendered');
  const topMeta = result.querySelector('.card__meta');
  assert.equal(topMeta.textContent, 'Top-level failure.');
  assert.equal(topMeta.getAttribute('role'), null, '#result .card__meta must not duplicate status role');
  assert.equal(topMeta.getAttribute('aria-live'), null, '#result .card__meta must not duplicate aria-live');
});



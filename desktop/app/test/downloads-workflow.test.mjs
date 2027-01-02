// Behavioral tests for download lifecycle events, pause/resume/retry commands,
// open_download/show_download rejection notices, and subtitle pipeline row transitions.
// Run with: node --test test/downloads-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, makeTask, makeTrack, openFromHome, tick, until } from './helpers/tauri-harness.mjs';

test('download lifecycle events update row state, progress bar, running badge, and removal', async (t) => {
  let activeIds = [];
  const app = await bootApp({
    invokeOverrides: {
      download_sections: () => (activeIds.length ? [{ title: 'Today', ids: activeIds }] : []),
    },
  });
  t.after(() => app.restore());

  const empty = app.doc.getElementById('downloads-empty');
  const badge = app.doc.querySelector('#place-library .place__badge');
  assert.equal(empty.hidden, false);
  assert.equal(badge.hidden, true);

  activeIds = [10];
  app.emit('download', {
    type: 'changed',
    task: makeTask(10, { state: 'queued', done: 0, total: 1000, fileName: 'clip.mp4' }),
  });
  await tick();

  const row = app.doc.querySelector('#download-list [data-id="10"]');
  assert.ok(row, 'expected download row for id 10');
  assert.equal(empty.hidden, true);
  assert.equal(row.dataset.state, 'queued');
  assert.equal(row.querySelector('.row__meta').textContent, 'Waiting for another download to finish');
  assert.equal(badge.hidden, false);
  assert.match(badge.textContent, /^1/);

  app.emit('download', {
    type: 'changed',
    task: makeTask(10, { state: 'downloading', done: 0, total: 1000, fileName: 'clip.mp4' }),
  });
  app.emit('download', {
    type: 'progress',
    id: 10,
    done: 500,
    total: 1000,
    bytesPerSecond: 250,
  });
  await tick();

  assert.equal(row.dataset.state, 'downloading');
  assert.equal(row.querySelector('.row__pct').textContent, '50%');
  assert.equal(row.querySelector('.row__bar > span').style.getPropertyValue('--p'), '50');
  assert.equal(row.querySelector('.row__title').disabled, true);

  app.emit('download', {
    type: 'changed',
    task: makeTask(10, { state: 'completed', done: 1000, total: 1000, fileName: 'clip.mp4' }),
  });
  await tick();

  assert.equal(row.dataset.state, 'completed');
  assert.equal(row.querySelector('.row__title').disabled, false);
  assert.equal(row.querySelector('.row__main').getAttribute('aria-label'), 'Show in folder');
  assert.equal(badge.hidden, true);

  activeIds = [];
  app.emit('download', { type: 'removed', id: 10 });
  await tick();

  assert.equal(app.doc.querySelector('#download-list [data-id="10"]'), null);
  assert.equal(empty.hidden, false);
});

test('row main action invokes pause_download, resume_download, and retry_download', async (t) => {
  const app = await bootApp({
    tasks: [
      makeTask(1, { state: 'downloading', done: 200, total: 1000, fileName: 'active.mp4' }),
      makeTask(2, { state: 'paused', done: 400, total: 1000, fileName: 'paused.mp4' }),
      makeTask(3, { state: 'failed', retryable: true, error: 'Timed out', fileName: 'failed.mp4' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [1, 2, 3] }],
    },
  });
  t.after(() => app.restore());

  const pauseCall = app.waitForInvoke('pause_download');
  app.doc.querySelector('#download-list [data-id="1"] .row__main').click();
  assert.deepEqual((await pauseCall).args, { id: 1 });

  const resumeCall = app.waitForInvoke('resume_download');
  app.doc.querySelector('#download-list [data-id="2"] .row__main').click();
  assert.deepEqual((await resumeCall).args, { id: 2 });

  const retryCall = app.waitForInvoke('retry_download');
  app.doc.querySelector('#download-list [data-id="3"] .row__main').click();
  assert.deepEqual((await retryCall).args, { id: 3 });
});

test('rejected show_download and open_download surface alert notices from Library rows and Player', async (t) => {
  const app = await bootApp({
    tasks: [
      makeTask(1, { kind: 'file', fileName: 'report.pdf', title: 'Report' }),
      makeTask(2, { kind: 'video', fileName: 'movie.mp4', title: 'Movie' }),
    ],
    tracks: [makeTrack('en', [{ start: 1000, end: 3000, text: 'Hello world.' }])],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [1, 2] }],
    },
  });
  t.after(() => app.restore());

  app.rejectInvoke('show_download', 'Folder was moved');
  app.rejectInvoke('open_download', 'No default app registered');

  // Switch to Library so completed rows are shown
  app.doc.getElementById('place-library').click();
  await tick();

  const row1 = app.doc.querySelector('#download-list [data-id="1"]');
  const showCall = app.waitForInvoke('show_download', (a) => a.id === 1);
  row1.querySelector('.row__main').click();
  await showCall;
  await tick();

  let alerts = app.doc.querySelectorAll('#toasts .toast[role="alert"]');
  assert.ok(alerts.some((el) => el.textContent.includes('Folder was moved')), 'expected alert notice for show_download failure');

  const openCall = app.waitForInvoke('open_download', (a) => a.id === 1);
  row1.querySelector('.row__title').click();
  await openCall;
  await tick();

  alerts = app.doc.querySelectorAll('#toasts .toast[role="alert"]');
  assert.ok(alerts.some((el) => el.textContent.includes('No default app registered')), 'expected alert notice for open_download failure');

  // Also test Player's #player-folder and #player-open buttons
  app.doc.getElementById('place-home').click();
  await openFromHome(app, 1);

  const playerShowCall = app.waitForInvoke('show_download', (a) => a.id === 2);
  app.doc.getElementById('player-folder').click();
  await playerShowCall;
  await tick();

  const playerOpenCall = app.waitForInvoke('open_download', (a) => a.id === 2);
  app.doc.getElementById('player-open').click();
  await playerOpenCall;
  await tick();

  alerts = app.doc.querySelectorAll('#toasts .toast[role="alert"]');
  assert.ok(alerts.length >= 2, 'expected alert notices from rejected player file actions');
});

test('subtitle pipeline, speech, and translate events transition a completed row and wire stop/retry commands', async (t) => {
  const app = await bootApp({
    tasks: [makeTask(5, { state: 'completed', fileName: 'talk.mp4', title: 'Talk' })],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [5] }],
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  const row = app.doc.querySelector('#download-list [data-id="5"]');
  assert.equal(row.dataset.state, 'completed');

  // 1. Pipeline enters transcribing
  app.emit('pipeline', { id: 5, stage: 'transcribing' });
  await tick();
  assert.equal(row.dataset.state, 'downloading');
  assert.equal(row.querySelector('.row__meta').textContent, 'Making subtitles…');
  assert.equal(row.querySelector('.row__main').getAttribute('aria-label'), 'Stop');

  const stopCall = app.waitForInvoke('stop_pipeline');
  row.querySelector('.row__main').click();
  assert.deepEqual((await stopCall).args, { id: 5 });

  // 2. Speech progress updates percentage
  app.emit('speech', { id: 5, state: 'listening', percent: 42 });
  await tick();
  assert.equal(row.querySelector('.row__pct').textContent, '42%');
  assert.equal(row.querySelector('.row__bar > span').style.getPropertyValue('--p'), '42');

  // 3. Speech stops and pipeline enters translating
  app.emit('speech', { id: 5, state: 'stopped' });
  app.emit('pipeline', { id: 5, stage: 'translating', targetLanguage: 'es' });
  await tick();
  assert.equal(row.dataset.state, 'downloading');
  assert.match(row.querySelector('.row__meta').textContent, /Translating into /);
  assert.equal(row.querySelector('.row__main').getAttribute('aria-label'), 'Stop');

  // 4. Pipeline fails -> shows error and wires retry_pipeline
  app.emit('pipeline', { id: 5, stage: 'failed', error: 'Model missing' });
  await tick();
  assert.equal(row.dataset.state, 'failed');
  assert.equal(row.querySelector('.row__meta').textContent, 'Failed · Model missing');
  assert.equal(row.querySelector('.row__main').getAttribute('aria-label'), 'Try again');

  const retryCall = app.waitForInvoke('retry_pipeline');
  row.querySelector('.row__main').click();
  assert.deepEqual((await retryCall).args, { id: 5 });

  // 5. Pipeline returns to idle -> row returns to completed
  app.emit('pipeline', { id: 5, stage: 'idle' });
  await tick();
  assert.equal(row.dataset.state, 'completed');
  assert.equal(row.querySelector('.row__main').getAttribute('aria-label'), 'Show in folder');
});

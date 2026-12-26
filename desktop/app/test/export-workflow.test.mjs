// Behavioral tests for export dialog submission, GIF validation, rejection recovery,
// and export progress/completion/failure events in desktop/app/ui/main.js.
// Run with: node --test test/export-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, makeTask, makeTrack, openFromHome, tick, until } from './helpers/tauri-harness.mjs';

test('openExport refuses when a video has no clips and switches to the Clips tab', async (t) => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'No Clips Video' })],
    tracks: [makeTrack('en', [{ start: 1000, end: 3000, text: 'First line.' }])],
    clips: [],
  });
  t.after(() => app.restore());

  await openFromHome(app, 1);
  app.doc.getElementById('player-export').click();
  await tick();

  assert.equal(app.doc.getElementById('export').hidden, true);
  assert.equal(app.doc.getElementById('panel-clips').hidden, false);
});

test('export dialog validates long GIFs, recovers from rejected export_clips, and submits chosen options', async (t) => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Demo Talk' })],
    tracks: [
      makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello there.' }]),
      makeTrack('es', [{ start: 1000, end: 4000, text: 'Hola.' }]),
    ],
    clips: [
      { id: 101, name: 'Intro', start: 0, end: 15_000 },
      { id: 102, name: 'Deep dive', start: 15_000, end: 90_000 },
    ],
  });
  t.after(() => app.restore());

  await openFromHome(app, 1);
  app.doc.getElementById('player-export').click();
  await tick();

  const exportBox = app.doc.getElementById('export');
  const exportGo = app.doc.getElementById('export-go');
  const exportError = app.doc.getElementById('export-error');

  assert.equal(exportBox.hidden, false);
  assert.equal(exportGo.textContent, 'Export 2 clips');
  assert.equal(exportGo.disabled, false);

  // Choosing GIF with a 75s clip disables Export and shows validation error
  app.doc.querySelector('#export-as [data-save-as="gif"]').click();
  await tick();
  assert.equal(exportError.hidden, false);
  assert.match(exportError.textContent, /longer than a minute/);
  assert.equal(exportGo.disabled, true);

  // Switching back to Video clears the GIF error and re-enables Export
  app.doc.querySelector('#export-as [data-save-as="video"]').click();
  app.doc.querySelector('#export-quality [data-quality="p720"]').click();
  app.doc.querySelector('#export-sound [data-even="yes"]').click();
  await tick();
  assert.equal(exportError.hidden, true);
  assert.equal(exportGo.disabled, false);

  // Rejected export_clips keeps dialog open, shows error, and re-enables Export
  app.rejectInvoke('export_clips', 'ffmpeg could not open output', { once: true });
  const failedExport = app.waitForInvoke('export_clips');
  exportGo.click();
  await failedExport;
  await tick();

  assert.equal(exportBox.hidden, false);
  assert.equal(exportError.hidden, false);
  assert.equal(exportError.textContent, 'ffmpeg could not open output');
  assert.equal(exportGo.disabled, false);

  // Retrying succeeds, persists choice, and closes the dialog
  const okExport = app.waitForInvoke('export_clips');
  exportGo.click();
  const submitted = await okExport;
  await until(() => exportBox.hidden, 'export dialog closes after submit');

  assert.equal(submitted.args.id, 1);
  assert.deepEqual(submitted.args.clips, [101, 102]);
  assert.equal(submitted.args.options.saveAs, 'video');
  assert.equal(submitted.args.options.quality, 'p720');
  assert.equal(submitted.args.options.evenLoudness, true);
  assert.equal(JSON.parse(app.storage.get('chaya.export')).quality, 'p720');
});

test('export events drive progress rows, stop_export, done/failed notices, and show_export/retry_export', async (t) => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Demo Talk' })],
    tracks: [makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello there.' }])],
    clips: [{ id: 101, name: 'Intro', start: 0, end: 15_000 }],
  });
  t.after(() => app.restore());

  await openFromHome(app, 1);
  app.doc.getElementById('player-clip-button').click();
  await tick();

  // 1. Waiting -> Exporting updates #player-exports row
  app.emit('export', { job: 7, id: 1, name: 'Intro', state: 'waiting', percent: 0, saveAs: 'video' });
  await tick();

  const exportsBox = app.doc.getElementById('player-exports-box');
  assert.equal(exportsBox.hidden, false);
  let row = app.doc.querySelector('#player-exports [data-job="7"]');
  assert.ok(row, 'expected export row for job 7');
  assert.equal(row.querySelector('.export-job__pct').textContent, 'Waiting');

  app.emit('export', { job: 7, id: 1, name: 'Intro', state: 'exporting', percent: 65, saveAs: 'video' });
  await tick();
  assert.equal(row.querySelector('.export-job__pct').textContent, '65%');
  assert.equal(row.style.getPropertyValue('--p'), '65');

  const stopCall = app.waitForInvoke('stop_export');
  row.querySelector('.export-job__stop').click();
  assert.deepEqual((await stopCall).args, { job: 7 });

  // 2. Done removes running row and shows completion notice with Show in folder
  app.emit('export', {
    job: 7,
    id: 1,
    name: 'Intro',
    state: 'done',
    percent: 100,
    saveAs: 'video',
    encoder: 'windows',
    path: '/tmp/Intro.mp4',
  });
  await tick();

  assert.equal(exportsBox.hidden, true);
  const doneToast = app.doc.querySelector('#toasts .toast[data-job="7"]');
  assert.ok(doneToast, 'expected completion toast for job 7');
  assert.match(doneToast.querySelector('.toast__text').textContent, /Saved “Intro”/);
  assert.equal(doneToast.querySelector('.toast__detail').textContent, 'H.264 (Windows)');

  // Rejected show_export reports the error inline in the toast detail
  app.rejectInvoke('show_export', 'Exported file was deleted', { once: true });
  const showCall = app.waitForInvoke('show_export');
  doneToast.querySelector('.toast__action').click();
  assert.deepEqual((await showCall).args, { job: 7 });
  await tick();
  assert.equal(doneToast.querySelector('.toast__detail').textContent, 'Exported file was deleted');

  // 3. Failed export shows alert toast with Retry button invoking retry_export
  app.emit('export', {
    job: 8,
    id: 1,
    name: 'Intro',
    state: 'failed',
    message: 'Disk full',
    saveAs: 'video',
  });
  await tick();

  const failToast = app.doc.querySelector('#toasts .toast[data-job="8"]');
  assert.ok(failToast, 'expected failure toast for job 8');
  assert.equal(failToast.getAttribute('role'), 'alert');
  assert.match(failToast.querySelector('.toast__text').textContent, /Couldn't export “Intro”: Disk full/);

  const retryCall = app.waitForInvoke('retry_export');
  failToast.querySelector('.toast__action').click();
  assert.deepEqual((await retryCall).args, { job: 8 });
});

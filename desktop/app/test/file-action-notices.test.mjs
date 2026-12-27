// Behavioral tests for per-download file-action notices (open_download, show_download,
// removal cleanup, multi-download independence, and keyboard focus handoff).
// Run with: node --test test/file-action-notices.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  assertSameEl,
  bootApp,
  makeTask,
  makeTrack,
  openFromHome,
  tick,
  until,
} from './helpers/tauri-harness.mjs';

const activeAlerts = (app) =>
  app.doc.querySelectorAll('#toasts .toast[role="alert"]:not(.is-leaving)');

test('Library list row open_download deduplicates alerts, names the file, and clears on confirmed open', async (t) => {
  let rejectOpen = true;
  const app = await bootApp({
    tasks: [
      makeTask(10, { kind: 'file', fileName: 'installer.exe', title: 'Installer' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [10] }],
      open_download: () =>
        rejectOpen
          ? Promise.reject('installer.exe is a program. Open it again to run it.')
          : Promise.resolve(),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  const titleBtn = app.doc.querySelector('#download-list [data-id="10"] .row__title');
  assert.ok(titleBtn, 'expected Library row title button');

  // Repeated activations (e.g., double-click within 1s) must never stack duplicate alerts
  titleBtn.click();
  await tick();
  titleBtn.click();
  await tick();
  titleBtn.click();
  await tick();

  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated open_download warnings for one download must keep one alert');
  assert.equal(alerts[0].dataset.job, undefined, 'file-action alerts must not overload toast.dataset.job');
  const detail = alerts[0].querySelector('.toast__detail');
  assert.equal(detail.hidden, false, '.toast__detail must be visible');
  assert.equal(detail.textContent, 'installer.exe', '.toast__detail must show the download fileName');

  // Confirmed retry resolves open_download and dismisses the sticky alert immediately
  rejectOpen = false;
  titleBtn.click();
  await tick();

  alerts = activeAlerts(app);
  assert.equal(alerts.length, 0, 'resolved open_download must dismiss the matching alert');
});

test('fileActionDetail falls back to task title when fileName is missing, and hides detail when both are empty', async (t) => {
  const app = await bootApp({
    tasks: [
      makeTask(20, { kind: 'file', fileName: '', title: 'Fallback Title' }),
      makeTask(21, { kind: 'file', fileName: '', title: '' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [20, 21] }],
      open_download: () => Promise.reject('Cannot open file'),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  app.doc.querySelector('#download-list [data-id="20"] .row__title').click();
  await tick();
  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 1);
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'Fallback Title');

  app.doc.querySelector('#download-list [data-id="21"] .row__title').click();
  await tick();
  alerts = activeAlerts(app);
  assert.equal(alerts.length, 2);
  const secondDetail = alerts[1].querySelector('.toast__detail');
  assert.equal(secondDetail.textContent, '');
  assert.equal(secondDetail.hidden, true);
});

test('Library grid tile open_download deduplicates, names the file, and clears on success', async (t) => {
  let rejectOpen = true;
  const app = await bootApp({
    tasks: [
      makeTask(30, { kind: 'file', fileName: 'tool.bat', title: 'Tool' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [30] }],
      library_tiles: () => [{ title: 'Today', tiles: [{ key: 'tile-30', ids: [30] }] }],
      open_download: () =>
        rejectOpen
          ? Promise.reject('tool.bat is a program. Open it again to run it.')
          : Promise.resolve(),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();
  app.doc.querySelector('#downloads-view [data-view="grid"]').click();
  await until(() => app.doc.querySelector('#download-grid .tile'), 'Library grid tile');

  const tile = app.doc.querySelector('#download-grid .tile');
  tile.click();
  await tick();
  tile.click();
  await tick();

  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated grid tile clicks must keep one alert');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'tool.bat');

  rejectOpen = false;
  tile.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, 'grid tile open_download success must dismiss the alert');
});

test('ownVideos open callback deduplicates, names the file, and clears on success', async (t) => {
  let rejectOpen = true;
  const addedTask = makeTask(40, { kind: 'file', fileName: 'script.cmd', title: 'Script' });
  const app = await bootApp({
    invokeOverrides: {
      choose_own_videos: () => ({ tasks: [addedTask], already: [], refused: [] }),
      open_download: () =>
        rejectOpen
          ? Promise.reject('script.cmd is a program. Open it again to run it.')
          : Promise.resolve(),
    },
  });
  t.after(() => app.restore());

  const addBtn = app.doc.getElementById('downloads-add');
  addBtn.click();
  await tick();
  addBtn.click();
  await tick();

  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated ownVideos open triggers must keep one alert');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'script.cmd');

  rejectOpen = false;
  addBtn.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, 'ownVideos open_download success must dismiss the alert');
});

test('post viewer Open button and #viewer-folder deduplicate, name the file, and clear on success', async (t) => {
  let rejectOpen = true;
  let rejectShow = true;
  const app = await bootApp({
    tasks: [
      makeTask(50, { kind: 'picture', fileName: 'photo.jpg', title: 'Post', group: 'g1' }),
      makeTask(51, { kind: 'file', fileName: 'attachment.exe', title: 'Post', group: 'g1' }),
    ],
    invokeOverrides: {
      library_tiles: () => [{ title: 'Today', tiles: [{ key: 'tile-50', ids: [50, 51] }] }],
      open_download: () =>
        rejectOpen
          ? Promise.reject('attachment.exe is a program. Open it again to run it.')
          : Promise.resolve(),
      show_download: () =>
        rejectShow ? Promise.reject('Folder unavailable') : Promise.resolve(),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();
  app.doc.querySelector('#downloads-view [data-view="grid"]').click();
  await until(() => app.doc.querySelector('#download-grid .tile'), 'multi-item post tile');

  // Open viewer on item 0 (photo.jpg), then step to item 1 (attachment.exe)
  app.doc.querySelector('#download-grid .tile').click();
  await tick();
  app.doc.getElementById('viewer-next').click();
  await tick();

  const openBtn = app.doc.querySelector('#viewer-frame .viewer__play button');
  assert.ok(openBtn, 'expected Open button in post viewer for non-picture attachment');

  openBtn.click();
  await tick();
  openBtn.click();
  await tick();

  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated viewer Open clicks must keep one alert');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'attachment.exe');

  rejectOpen = false;
  openBtn.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, 'viewer open_download success must dismiss the alert');

  // Viewer Show in folder (#viewer-folder)
  const folderBtn = app.doc.getElementById('viewer-folder');
  folderBtn.click();
  await tick();
  folderBtn.click();
  await tick();

  alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated #viewer-folder failures must keep one alert');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'attachment.exe');

  rejectShow = false;
  folderBtn.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, '#viewer-folder success must dismiss the alert');
});

test('player #player-open, #player-problem-open, and #player-folder deduplicate, name the file, and clear on success', async (t) => {
  let rejectOpen = true;
  let rejectShow = true;
  const app = await bootApp({
    tasks: [
      makeTask(60, { kind: 'video', fileName: 'clip.mp4', title: 'Clip' }),
    ],
    tracks: [makeTrack('en', [{ start: 1000, end: 3000, text: 'Hello.' }])],
    invokeOverrides: {
      open_download: () =>
        rejectOpen ? Promise.reject('Open warning for clip.mp4') : Promise.resolve(),
      show_download: () =>
        rejectShow ? Promise.reject('Folder missing') : Promise.resolve(),
    },
  });
  t.after(() => app.restore());

  await openFromHome(app, 1);

  // #player-open repeated failures -> single alert naming clip.mp4
  const playerOpen = app.doc.getElementById('player-open');
  const problemOpen = app.doc.getElementById('player-problem-open');
  const playerFolder = app.doc.getElementById('player-folder');

  playerOpen.click();
  await tick();
  problemOpen.click();
  await tick();

  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, '#player-open and #player-problem-open share the same download alert slot');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'clip.mp4');

  // Confirmed #player-problem-open clears the alert
  rejectOpen = false;
  problemOpen.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, '#player-problem-open success must dismiss the alert');

  // #player-open failure followed by #player-open success
  rejectOpen = true;
  playerOpen.click();
  await tick();
  assert.equal(activeAlerts(app).length, 1);
  rejectOpen = false;
  playerOpen.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, '#player-open success must dismiss the alert');

  // #player-folder failure deduplicates, names clip.mp4, and clears on success
  playerFolder.click();
  await tick();
  playerFolder.click();
  await tick();

  alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated #player-folder failures must keep one alert');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'clip.mp4');

  rejectShow = false;
  playerFolder.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, '#player-folder success must dismiss the alert');
});

test('Library row Show in folder (mainAction) deduplicates, names the file, and clears on success', async (t) => {
  let rejectShow = true;
  const app = await bootApp({
    tasks: [
      makeTask(70, { kind: 'file', fileName: 'notes.pdf', title: 'Notes' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [70] }],
      show_download: () =>
        rejectShow ? Promise.reject('Folder was moved') : Promise.resolve(),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  const mainBtn = app.doc.querySelector('#download-list [data-id="70"] .row__main');
  mainBtn.click();
  await tick();
  mainBtn.click();
  await tick();

  const alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'repeated mainAction show_download failures must keep one alert');
  assert.equal(alerts[0].querySelector('.toast__detail').hidden, false);
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'notes.pdf');

  rejectShow = false;
  mainBtn.click();
  await tick();
  assert.equal(activeAlerts(app).length, 0, 'mainAction show_download success must dismiss the alert');
});

test('removeLater and taskRemoved dismiss the matching download alert without disturbing other downloads', async (t) => {
  const app = await bootApp({
    tasks: [
      makeTask(80, { kind: 'file', fileName: 'first.exe', title: 'First' }),
      makeTask(81, { kind: 'file', fileName: 'second.exe', title: 'Second' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [80, 81] }],
      open_download: ({ id }) => Promise.reject(`Warning for ${id}`),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  // Trigger alerts on two distinct downloads
  app.doc.querySelector('#download-list [data-id="80"] .row__title').click();
  app.doc.querySelector('#download-list [data-id="81"] .row__title').click();
  await tick();

  let alerts = activeAlerts(app);
  assert.equal(alerts.length, 2, 'two different downloads must display distinct alerts simultaneously');
  assert.deepEqual(
    alerts.map((a) => a.querySelector('.toast__detail').textContent),
    ['first.exe', 'second.exe'],
  );

  // Removing download 80 via row close button (removeLater) clears only download 80's alert
  app.doc.querySelector('#download-list [data-id="80"] .row__close').click();
  await tick();

  alerts = activeAlerts(app);
  assert.equal(alerts.length, 1, 'removeLater must dismiss the removed download alert while keeping the other');
  assert.equal(alerts[0].querySelector('.toast__detail').textContent, 'second.exe');

  // Removing download 81 via backend removed event (taskRemoved) clears download 81's alert
  app.emit('download', { type: 'removed', id: 81 });
  await tick();

  assert.equal(activeAlerts(app).length, 0, 'taskRemoved must dismiss the removed download alert');
});

test('replacing a focused file-action alert hands keyboard focus to the replacement toast and does not evict other alerts at cap', async (t) => {
  let attempt = 0;
  const app = await bootApp({
    tasks: [
      makeTask(91, { kind: 'file', fileName: 'a.exe', title: 'A' }),
      makeTask(92, { kind: 'file', fileName: 'b.exe', title: 'B' }),
      makeTask(93, { kind: 'file', fileName: 'c.exe', title: 'C' }),
      makeTask(94, { kind: 'file', fileName: 'd.exe', title: 'D' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [91, 92, 93, 94] }],
      open_download: ({ id }) => Promise.reject(`Warning #${++attempt} for ${id}`),
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  // Fill all 4 notice slots with 4 distinct downloads
  for (const id of [91, 92, 93, 94]) {
    app.doc.querySelector(`#download-list [data-id="${id}"] .row__title`).click();
    await tick();
  }
  assert.equal(activeAlerts(app).length, 4);

  // Focus the Dismiss button inside download 92's alert
  const oldAlert92 = activeAlerts(app).find((el) => el.querySelector('.toast__detail').textContent === 'b.exe');
  assert.ok(oldAlert92, 'expected alert for b.exe');
  const oldClose = oldAlert92.querySelector('.toast__close');
  oldClose.focus();
  assertSameEl(app.doc.activeElement, oldClose, 'focus should start on b.exe alert Dismiss button');

  // Re-trigger download 92: old toast is dismissed (inert + is-leaving), new toast gets focus, and all 4 downloads remain
  app.doc.querySelector('#download-list [data-id="92"] .row__title').click();
  await tick();

  assert.equal(oldAlert92.inert, true, 'replaced alert must be dismissed (inert)');
  assert.equal(oldAlert92.classList.contains('is-leaving'), true, 'replaced alert must leave via dismiss(toast)');

  const alerts = activeAlerts(app);
  assert.equal(alerts.length, 4, 'replacing one alert at NOTICES=4 must not evict another download alert');
  const newAlert92 = alerts.find((el) => el.querySelector('.toast__detail').textContent === 'b.exe');
  assert.ok(newAlert92 && newAlert92 !== oldAlert92, 'expected replacement alert for b.exe');
  assertSameEl(
    app.doc.activeElement,
    newAlert92.querySelector('.toast__close'),
    'keyboard focus must hand off to the replacement toast Dismiss button',
  );
});

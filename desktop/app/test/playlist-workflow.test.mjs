// Behavioral tests for the YouTube playlist/channel picker card, watch-with-list flow,
// side-sheet browse flow, stop_playlist cleanup, and deferred "Finding video…" queue row.
// Run with: node --test test/playlist-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, makeTask, tick, until } from './helpers/tauri-harness.mjs';
import {
  createPlaylistState,
  appendPlaylistEntries,
  isVideoSelected,
  toggleVideo,
  selectAllVideos,
  clearSelectedVideos,
  selectedVideos,
  playlistHeaderTitle,
  playlistCountText,
  playlistSaveLabel,
  playlistSaveCaption,
} from '../ui/playlist.js';

function submitAddress(app, value) {
  const address = app.doc.getElementById('address');
  address.value = value;
  app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
}

test('playlist state helpers deduplicate entries and preserve manual toggles across streaming', () => {
  const state = createPlaylistState({ playlistKind: 'playlist' });
  assert.equal(playlistHeaderTitle(state), 'YouTube playlist');
  assert.equal(playlistCountText(state), 'Listing videos…');

  const added1 = appendPlaylistEntries(state, [
    { id: 'v1', title: 'One', url: 'https://www.youtube.com/watch?v=v1', durationText: '4:10' },
    { id: 'v2', title: 'Two', url: 'https://www.youtube.com/watch?v=v2', durationText: '8:20' },
    { id: 'v1', title: 'One dup', url: 'https://www.youtube.com/watch?v=v1' },
  ]);
  assert.equal(added1, 2);
  assert.equal(selectedVideos(state).length, 2);
  assert.equal(playlistCountText(state), '2 videos found so far…');

  // Unchecking v1 stays unchecked when v3 streams in, while v3 defaults to selected.
  toggleVideo(state, 'v1');
  assert.equal(isVideoSelected(state, 'v1'), false);
  appendPlaylistEntries(state, [
    { id: 'v3', title: 'Three', url: 'https://www.youtube.com/watch?v=v3' },
  ]);
  assert.equal(isVideoSelected(state, 'v1'), false);
  assert.equal(isVideoSelected(state, 'v2'), true);
  assert.equal(isVideoSelected(state, 'v3'), true);

  // Clear keeps future streamed entries unselected unless toggled on.
  clearSelectedVideos(state);
  assert.equal(selectedVideos(state).length, 0);
  assert.equal(playlistSaveLabel(0), 'Save videos');
  appendPlaylistEntries(state, [
    { id: 'v4', title: 'Four', url: 'https://www.youtube.com/watch?v=v4' },
  ]);
  assert.equal(isVideoSelected(state, 'v4'), false);
  toggleVideo(state, 'v4');
  assert.equal(selectedVideos(state).map((v) => v.id).join(','), 'v4');
  assert.equal(playlistSaveLabel(1), 'Save 1 video');

  selectAllVideos(state);
  assert.equal(selectedVideos(state).length, 4);
  assert.equal(playlistSaveLabel(4), 'Save 4 videos');

  state.loading = false;
  state.skipped = 2;
  state.title = 'Talks 2026';
  assert.equal(playlistHeaderTitle(state), 'Talks 2026');
  assert.equal(playlistCountText(state), '4 videos · 2 skipped');
  assert.equal(playlistSaveCaption('upTo1080', false), 'Saved as Up to 1080p · YouTube');
  assert.equal(playlistSaveCaption('upTo720', true), 'Saved as Up to 720p · Make subtitles · YouTube');
  assert.equal(playlistSaveCaption('sound', true), 'Saved as Audio only · YouTube');
});

test('Home playlist paste streams entries, deduplicates, picks quality and subtitles, and invokes save_playlist', async (t) => {
  const url = 'https://www.youtube.com/playlist?list=PLhome123';
  let listedRun = 0;
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'playlist',
        playlistKind: 'playlist',
        id: 'PLhome123',
        url: text,
        site: 'YouTube',
      }),
      list_playlist: ({ run }) => {
        listedRun = run;
        return null;
      },
      save_playlist: ({ videos, wanted }) =>
        videos.map((v, i) =>
          makeTask(100 + i, {
            state: 'downloading',
            step: 'finding',
            title: v.title,
            choice: wanted === 'upTo720' ? 'Up to 720p' : 'Up to 1080p',
          }),
        ),
    },
  });
  t.after(() => app.restore());

  const listCalled = app.waitForInvoke('list_playlist');
  submitAddress(app, url);
  const call = await listCalled;
  assert.equal(call.args.url, url);
  assert.ok(app.doc.querySelector('#result .card--playlist'), 'playlist card rendered');

  // Stream entries including a duplicate id.
  app.emit('playlist', {
    kind: 'entries',
    run: listedRun,
    entries: [
      { id: 'a1', title: 'Opening Keynote', url: 'https://www.youtube.com/watch?v=a1', durationText: '12:34' },
      { id: 'a2', title: 'Deep Dive', url: 'https://www.youtube.com/watch?v=a2', durationText: '25:00' },
      { id: 'a1', title: 'Opening Keynote dup', url: 'https://www.youtube.com/watch?v=a1' },
    ],
  });
  app.emit('playlist', {
    kind: 'done',
    run: listedRun,
    count: 2,
    skipped: 1,
    title: 'Conference Talks',
    stopped: false,
  });
  await tick();

  assert.equal(app.doc.querySelector('#result .playlist__title').textContent, 'Conference Talks');
  assert.equal(app.doc.querySelector('#result .playlist__meta').textContent, '2 videos · 1 skipped');
  const checks = app.doc.querySelectorAll('#result .playlist__check');
  assert.equal(checks.length, 2);
  assert.equal(app.doc.querySelector('#result .playlist__chosen').textContent, '2 chosen');

  // Uncheck the second video.
  checks[1].checked = false;
  checks[1].dispatchEvent(app.makeEvent('change'));
  assert.equal(app.doc.querySelector('#result .playlist__chosen').textContent, '1 chosen');
  assert.equal(app.doc.querySelector('#result .playlist__save').textContent, 'Save 1 video');

  // Pick Up to 720p and enable Make subtitles.
  const chips = app.doc.querySelectorAll('#result .playlist__chip');
  const chip720 = chips.find((c) => c.dataset.wanted === 'upTo720');
  const chipAudio = chips.find((c) => c.dataset.wanted === 'sound');
  chip720.click();
  assert.equal(chip720.getAttribute('aria-checked'), 'true');

  const subsWrap = app.doc.querySelector('#result .playlist__subs');
  assert.equal(subsWrap.hidden, false);
  const subsCheck = subsWrap.querySelector('input');
  subsCheck.checked = true;
  subsCheck.dispatchEvent(app.makeEvent('change'));

  // Briefly test Audio only hides Make subtitles, then switch back to Up to 720p.
  chipAudio.click();
  assert.equal(subsWrap.hidden, true);
  chip720.click();
  assert.equal(subsWrap.hidden, false);

  const saveCalled = app.waitForInvoke('save_playlist');
  app.doc.querySelector('#result .playlist__save').click();
  const saved = await saveCalled;
  assert.equal(saved.args.wanted, 'upTo720');
  assert.deepEqual(saved.args.subtitlePlan, { makeSubtitles: true, targetLanguage: null });
  assert.deepEqual(
    saved.args.videos.map((v) => v.id),
    ['a1'],
  );

  // Download row for the queued deferred task shows "Finding video…".
  await until(
    () => app.doc.querySelector('#download-list [data-id="100"] .row__meta')?.textContent === 'Finding video…',
    'deferred row shows Finding video…',
  );
});

test('watch link with list= looks up single video first and offers View whole playlist', async (t) => {
  const watchUrl = 'https://www.youtube.com/watch?v=vid1&list=PLwatch99';
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'media',
        platform: 'youtube',
        id: 'vid1',
        url: text,
        site: 'YouTube',
        lookingFor: 'video',
        playlist: {
          platform: 'youtube',
          kind: 'watch_playlist',
          id: 'PLwatch99',
          url: text,
          video_id: 'vid1',
        },
      }),
      look_up: () => ({
        kind: 'found',
        title: 'Episode 1',
        author: 'Channel',
        duration: '5:00',
        choices: [{ label: '1080p', detail: 'MP4 · 20 MB' }],
      }),
      list_playlist: () => null,
    },
  });
  t.after(() => app.restore());

  const lookupCalled = app.waitForInvoke('look_up');
  submitAddress(app, watchUrl);
  await lookupCalled;
  await until(() => app.doc.querySelector('#result .card__title')?.textContent === 'Episode 1', 'single video card');

  const buttons = app.doc.querySelectorAll('#result button');
  const viewWhole = buttons.find((b) => b.textContent === 'View whole playlist');
  assert.ok(viewWhole, 'expected View whole playlist pill button on watch?v=...&list= card');

  const listCalled = app.waitForInvoke('list_playlist');
  viewWhole.click();
  const listCall = await listCalled;
  assert.equal(listCall.args.url, 'https://www.youtube.com/playlist?list=PLwatch99');
  assert.ok(app.doc.querySelector('#result .card--playlist'), 'switched to playlist picker card');
});

test('closing playlist card or side sheet invokes stop_playlist', async (t) => {
  const playlistUrl = 'https://www.youtube.com/playlist?list=PLstop77';
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'playlist',
        playlistKind: 'playlist',
        id: 'PLstop77',
        url: text,
        site: 'YouTube',
      }),
      list_playlist: () => null,
      stop_playlist: () => null,
    },
  });
  t.after(() => app.restore());

  const listCalled = app.waitForInvoke('list_playlist');
  submitAddress(app, playlistUrl);
  await listCalled;

  const stopCalled = app.waitForInvoke('stop_playlist');
  app.doc.querySelector('#result .playlist__close').click();
  await stopCalled;
  assert.equal(app.doc.querySelector('#result .card--playlist'), null);
});

test('side sheet opens playlist picker while browsing and stops listing when closed', async (t) => {
  const playlistUrl = 'https://www.youtube.com/playlist?list=PLbrowse55';
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) =>
        text === playlistUrl
          ? {
              kind: 'playlist',
              playlistKind: 'playlist',
              id: 'PLbrowse55',
              url: text,
              site: 'YouTube',
            }
          : { kind: 'search', query: text },
      open_page: () => null,
      list_playlist: () => null,
      stop_playlist: () => null,
    },
  });
  t.after(() => app.restore());

  // Enter browsing mode by opening a page through the address bar (`setBrowsing(true)` runs before RAF).
  submitAddress(app, 'youtube');
  await tick();

  const listCalled = app.waitForInvoke('list_playlist');
  submitAddress(app, playlistUrl);
  await listCalled;
  await tick();

  const mediaPanel = app.doc.getElementById('media-panel');
  assert.ok(!mediaPanel.hidden, 'media side sheet opened for playlist while browsing');
  assert.ok(app.doc.querySelector('#result .card--playlist'), 'playlist card rendered inside side sheet');

  // Closing the side sheet stops the active playlist listing.
  const stopCalled = app.waitForInvoke('stop_playlist');
  app.doc.getElementById('found-panel-close').click();
  await stopCalled;

  // Opened again, the card says it stopped and offers to list again, rather than listing for ever.
  app.doc.getElementById('page-media').click();
  assert.equal(app.doc.querySelector('#result .playlist__meta').textContent, '0 videos · stopped early');
  assert.equal(app.doc.querySelector('#result .playlist__loading'), null);
  const again = app.doc.querySelectorAll('#result .playlist__empty button').find((b) => b.textContent === 'Try again');
  const listedAgain = app.waitForInvoke('list_playlist');
  again.click();
  const second = await listedAgain;

  // Stopped part way, what was found stays to choose from.
  app.emit('playlist', {
    kind: 'entries',
    run: second.args.run,
    entries: [{ id: 'b1', title: 'One', url: 'https://www.youtube.com/watch?v=b1' }],
  });
  await tick();
  app.doc.getElementById('found-panel-close').click();
  assert.equal(app.doc.querySelector('#result .playlist__meta').textContent, '1 video · stopped early');
  assert.equal(app.doc.querySelector('#result .playlist__save').textContent, 'Save 1 video');
  assert.ok(app.doc.querySelectorAll('#result .playlist__list button').some((b) => b.textContent === 'List again'));
});

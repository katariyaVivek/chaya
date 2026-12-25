// Behavioral tests for link lookup, stale-response cancellation, retryable failure buttons,
// recognise_link rejection handling, and update install retry in desktop/app/ui/main.js.
// Run with: node --test test/lookup-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, makeTask, tick, until } from './helpers/tauri-harness.mjs';

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function submitAddress(app, value) {
  const address = app.doc.getElementById('address');
  address.value = value;
  app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
}

test('lookUp and showLookup render found qualities, toggle subtitles, and invoke download', async (t) => {
  const url = 'https://www.youtube.com/watch?v=demo123';
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'media',
        platform: 'youtube',
        id: 'demo123',
        url: text,
        site: 'YouTube',
        lookingFor: 'video',
      }),
      look_up: () => ({
        kind: 'found',
        title: 'Demo Video',
        author: 'Chaya Channel',
        duration: '3:14',
        choices: [
          { label: '1080p', detail: 'MP4 · 24 MB' },
          { label: 'Audio only', detail: 'M4A · 3 MB', audioOnly: true },
        ],
      }),
      download: ({ choice }) => [makeTask(42, { state: 'downloading', title: `Demo ${choice}`, done: 0, total: 1000 })],
    },
  });
  t.after(() => app.restore());

  const lookupCalled = app.waitForInvoke('look_up');
  submitAddress(app, url);
  const lookupCall = await lookupCalled;
  assert.deepEqual(lookupCall.args, { url, useSignIn: false });

  await until(() => app.doc.querySelector('#result .card__title')?.textContent === 'Demo Video', 'lookup result card');
  assert.equal(app.doc.querySelector('#result .card__meta').textContent, 'Chaya Channel · YouTube');
  assert.equal(app.doc.querySelector('#result .poster__length').textContent, '3:14');

  const radios = app.doc.querySelectorAll('#result [role="radio"]');
  assert.equal(radios.length, 2);
  assert.equal(radios[0].getAttribute('aria-checked'), 'true');

  const subsBox = app.doc.querySelector('#result .paste-subs');
  assert.equal(subsBox.hidden, false);
  const makeCheck = app.doc.querySelector('#result .paste-subs__check');
  makeCheck.checked = true;
  makeCheck.dispatchEvent(app.makeEvent('change'));
  assert.equal(app.doc.querySelector('#result .paste-subs__caption').textContent, 'Download · Transcribe');

  const downloadCalled = app.waitForInvoke('download');
  const saveButtons = app.doc.querySelectorAll('#result .card__save .dl');
  const activeSave = saveButtons.find((b) => !b.hidden);
  assert.ok(activeSave, 'expected visible Save button for picked quality');
  activeSave.click();
  const dlCall = await downloadCalled;
  assert.deepEqual(dlCall.args, {
    url,
    choice: '1080p',
    subtitlePlan: { makeSubtitles: true, targetLanguage: null },
  });

  // Switching to Audio only hides the inline subtitle controls
  radios[1].click();
  assert.equal(radios[1].getAttribute('aria-checked'), 'true');
  assert.equal(subsBox.hidden, true);
});

test('stale look_up response is ignored after a newer lookup starts', async (t) => {
  const firstUrl = 'https://www.youtube.com/watch?v=first';
  const secondUrl = 'https://www.youtube.com/watch?v=second';
  const firstLookup = deferred();
  const secondLookup = deferred();

  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'media',
        platform: 'youtube',
        id: text,
        url: text,
        site: 'YouTube',
        lookingFor: 'video',
      }),
      look_up: ({ url }) => (url === firstUrl ? firstLookup.promise : secondLookup.promise),
    },
  });
  t.after(() => app.restore());

  const firstCall = app.waitForInvoke('look_up', (a) => a.url === firstUrl);
  submitAddress(app, firstUrl);
  await firstCall;
  assert.match(app.doc.querySelector('#result .finding__text').textContent, /Finding the video/);

  const secondCall = app.waitForInvoke('look_up', (a) => a.url === secondUrl);
  submitAddress(app, secondUrl);
  await secondCall;

  secondLookup.resolve({
    kind: 'found',
    title: 'Second Video',
    author: 'Channel B',
    choices: [{ label: '720p', detail: 'MP4' }],
  });
  await until(() => app.doc.querySelector('#result .card__title')?.textContent === 'Second Video', 'second lookup card');

  // Resolving the stale first lookup must not overwrite the newer card
  firstLookup.resolve({
    kind: 'found',
    title: 'Stale First Video',
    author: 'Channel A',
    choices: [{ label: '1080p', detail: 'MP4' }],
  });
  await tick();
  assert.equal(app.doc.querySelector('#result .card__title').textContent, 'Second Video');
  assert.equal(app.doc.querySelector('#result .card__meta').textContent, 'Channel B · YouTube');
});

test('retryable look_up failure renders Try again and recovers; non-retryable omits Try again', async (t) => {
  const url = 'https://www.youtube.com/watch?v=flaky';
  let attempts = 0;
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'media',
        platform: 'youtube',
        id: 'flaky',
        url: text,
        site: 'YouTube',
        lookingFor: 'video',
      }),
      look_up: () => {
        attempts += 1;
        if (attempts === 1) {
          return { kind: 'failed', reason: 'network', message: 'Check your connection.' };
        }
        return {
          kind: 'found',
          title: 'Recovered Video',
          author: 'Chaya',
          choices: [{ label: '720p', detail: 'MP4' }],
        };
      },
    },
  });
  t.after(() => app.restore());

  submitAddress(app, url);
  await until(() => app.doc.querySelector('#result .card--failed') !== null, 'retryable failure card');
  assert.equal(app.doc.querySelector('#result .card__meta').textContent, 'Check your connection.');

  const actionLabels = app.doc.querySelectorAll('#result .card__actions button').map((b) => b.textContent);
  assert.deepEqual(actionLabels, ['Try again', 'Open webpage']);

  const retryBtn = app.doc.querySelectorAll('#result .card__actions button')[0];
  const retryCall = app.waitForInvoke('look_up');
  retryBtn.click();
  await retryCall;
  await until(() => app.doc.querySelector('#result .card__title')?.textContent === 'Recovered Video', 'recovered card');

  // Non-retryable failure should not offer Try again
  app.setInvokeHandler('look_up', () => ({
    kind: 'failed',
    reason: 'private',
    message: 'This video is private.',
  }));
  submitAddress(app, 'https://www.youtube.com/watch?v=private');
  await until(() => app.doc.querySelector('#result .card__meta')?.textContent === 'This video is private.', 'private failure card');
  const nonRetryLabels = app.doc.querySelectorAll('#result .card__actions button').map((b) => b.textContent);
  assert.deepEqual(nonRetryLabels, ['Open webpage']);
});

test('rejected look_up IPC promise falls back to retryable engine failure card', async (t) => {
  const url = 'https://www.youtube.com/watch?v=crash';
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'media',
        platform: 'youtube',
        id: 'crash',
        url: text,
        site: 'YouTube',
        lookingFor: 'video',
      }),
      look_up: () => ({
        kind: 'found',
        title: 'After Restart',
        author: 'Chaya',
        choices: [{ label: '720p', detail: 'MP4' }],
      }),
    },
  });
  t.after(() => app.restore());

  app.rejectInvoke('look_up', new Error('engine crashed'), { once: true });
  submitAddress(app, url);
  await until(() => app.doc.querySelector('#result .card--failed') !== null, 'engine failure card');
  assert.equal(
    app.doc.querySelector('#result .card__meta').textContent,
    "The video finder couldn't start. Try again in a moment.",
  );

  const tryAgain = app.doc.querySelectorAll('#result .card__actions button').find((b) => b.textContent === 'Try again');
  assert.ok(tryAgain, 'expected Try again button after rejected look_up');
  tryAgain.click();
  await until(() => app.doc.querySelector('#result .card__title')?.textContent === 'After Restart', 'recovered after rejected look_up');
});

test('rejected recognise_link shows problem card and stale rejection does not overwrite a newer lookup', async (t) => {
  const brokenUrl = 'https://example.com/broken';
  const freshUrl = 'https://www.youtube.com/watch?v=fresh';
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({
        kind: 'media',
        platform: 'youtube',
        id: 'fresh',
        url: text,
        site: 'YouTube',
        lookingFor: 'video',
      }),
      look_up: () => ({
        kind: 'found',
        title: 'Fresh Video',
        author: 'Chaya',
        choices: [{ label: '1080p', detail: 'MP4' }],
      }),
    },
  });
  t.after(() => app.restore());

  app.rejectInvoke('recognise_link', new Error('IPC error'), { once: true });
  submitAddress(app, brokenUrl);
  await until(() => app.doc.querySelector('#result .card__title')?.textContent === "This can't be opened", 'recognise_link problem card');
  assert.equal(app.doc.querySelector('#result .card__url').textContent, brokenUrl);
  assert.equal(app.doc.querySelector('#result .card__note').textContent, "Chaya couldn't check this link. Try again.");

  // Stale recognise_link rejection must not replace a newer successful lookup
  const stale = deferred();
  app.setInvokeHandler('recognise_link', ({ text }) => {
    if (text === brokenUrl) return stale.promise;
    return {
      kind: 'media',
      platform: 'youtube',
      id: 'fresh',
      url: text,
      site: 'YouTube',
      lookingFor: 'video',
    };
  });

  submitAddress(app, brokenUrl);
  await tick();
  submitAddress(app, freshUrl);
  await until(() => app.doc.querySelector('#result .card__title')?.textContent === 'Fresh Video', 'fresh video card');

  stale.reject(new Error('stale failure'));
  await tick();
  assert.equal(app.doc.querySelector('#result .card__title').textContent, 'Fresh Video');
});

test('rejected install_update keeps #update-install visible, re-enables it as Try again, and recovers on retry', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());

  app.emit('update', { version: '0.2.0' });
  const updateBox = app.doc.getElementById('settings-update');
  const updateText = app.doc.getElementById('update-text');
  const updateInstall = app.doc.getElementById('update-install');

  assert.equal(updateBox.hidden, false);
  assert.equal(updateInstall.hidden, false);
  assert.equal(updateInstall.disabled, false);
  assert.equal(updateInstall.textContent, 'Update and restart');

  app.rejectInvoke('install_update', 'Signature check failed', { once: true });
  const firstInstall = app.waitForInvoke('install_update');
  updateInstall.click();
  await firstInstall;
  await tick();

  assert.equal(updateText.textContent, 'Signature check failed');
  assert.equal(updateInstall.hidden, false);
  assert.equal(updateInstall.disabled, false);
  assert.equal(updateInstall.textContent, 'Try again');

  const retryInstall = app.waitForInvoke('install_update');
  updateInstall.click();
  await retryInstall;
  assert.equal(updateInstall.disabled, true);
  assert.equal(updateInstall.textContent, 'Updating…');
});

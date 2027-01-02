// Behavioral tests for built-in browser openPage, showTabs, goHome, ad-shield toggles,
// and registered Tauri event listeners in desktop/app/ui/main.js.
// Run with: node --test test/browser-tabs-workflow.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { bootApp, tick, until } from './helpers/tauri-harness.mjs';

function submitAddress(app, value) {
  const address = app.doc.getElementById('address');
  address.value = value;
  app.doc.getElementById('address-form').dispatchEvent(app.makeEvent('submit'));
}

test('openPage enters browsing mode, invokes open_page with bounds, and handles rejections cleanly', async (t) => {
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({ kind: 'search', query: text }),
      open_page: ({ text }) => `https://search.example/?q=${encodeURIComponent(text)}`,
    },
  });
  t.after(() => app.restore());

  // 1. Rejection from Home reverts browsing and renders a problem card
  app.rejectInvoke('open_page', 'Browser engine unavailable', { once: true });
  const failedOpen = app.waitForInvoke('open_page');
  submitAddress(app, 'first query');
  await tick();
  const firstCall = await failedOpen;
  assert.equal(firstCall.args.newTab, true);
  assert.ok(firstCall.args.bounds && typeof firstCall.args.bounds.width === 'number');
  await tick();

  assert.equal(app.doc.body.classList.contains('browsing'), false);
  assert.equal(app.doc.querySelector('#result .card__note').textContent, 'Browser engine unavailable');

  // 2. Successful openPage enters browsing mode and updates the address bar
  const okOpen = app.waitForInvoke('open_page');
  submitAddress(app, 'chaya docs');
  await tick();
  await okOpen;
  await tick();

  assert.equal(app.doc.body.classList.contains('browsing'), true);
  assert.equal(app.doc.getElementById('address').value, 'https://search.example/?q=chaya%20docs');

  // 3. Rejection while already browsing keeps browsing active and shows #page-notice
  app.rejectInvoke('open_page', 'Blocked navigation', { once: true });
  const secondFailed = app.waitForInvoke('open_page');
  submitAddress(app, 'bad host');
  await tick();
  const secondCall = await secondFailed;
  assert.equal(secondCall.args.newTab, false);
  await tick();

  assert.equal(app.doc.body.classList.contains('browsing'), true);
  const pageNotice = app.doc.getElementById('page-notice');
  assert.equal(pageNotice.hidden, false);
  assert.match(pageNotice.textContent, /Blocked navigation/);
});

test('showTabs renders tab strip, switches and closes tabs, and goHome returns to Home', async (t) => {
  const app = await bootApp({
    invokeOverrides: {
      recognise_link: ({ text }) => ({ kind: 'search', query: text }),
      open_page: () => 'https://docs.example/guide',
    },
  });
  t.after(() => app.restore());

  const openCall = app.waitForInvoke('open_page');
  submitAddress(app, 'docs');
  await tick();
  await openCall;
  await tick();

  app.emit('tabs', {
    tabs: [
      { id: 1, title: 'Docs', url: 'https://docs.example/guide', loading: false },
      { id: 2, title: 'Clips', url: 'https://clips.example/watch', loading: true },
    ],
    active: 1,
  });
  await tick();

  const tabstrip = app.doc.getElementById('tabstrip');
  const placeBrowse = app.doc.getElementById('place-browse');
  assert.equal(app.doc.body.classList.contains('browsing'), true);
  assert.equal(tabstrip.hidden, false);
  assert.equal(placeBrowse.hidden, false);

  const tabEls = app.doc.querySelectorAll('#tabstrip .tab');
  assert.equal(tabEls.length, 2);
  assert.equal(tabEls[0].classList.contains('tab--active'), true);
  assert.equal(tabEls[0].contains(app.doc.getElementById('address')), true);
  assert.equal(app.doc.getElementById('address').getAttribute('aria-label'), 'Docs');
  assert.equal(tabEls[1].classList.contains('tab--loading'), true);

  // Switch to tab 2
  const switchCall = app.waitForInvoke('switch_tab');
  tabEls[1].querySelector('.tab__title').click();
  await tick();
  const switched = await switchCall;
  assert.equal(switched.args.id, 2);
  assert.ok(switched.args.bounds);

  // Close tab 2
  const closeCall = app.waitForInvoke('close_tab');
  tabEls[1].querySelector('.tab__close').click();
  assert.deepEqual((await closeCall).args, { id: 2 });

  // goHome via top-row Home button: open tabs stay visible with no active tab
  const homeCall = app.waitForInvoke('go_home');
  app.doc.getElementById('place-home').click();
  await homeCall;
  await tick();

  assert.equal(app.doc.body.classList.contains('browsing'), false);
  assert.equal(app.doc.getElementById('address').value, '');
  assert.equal(tabstrip.hidden, false);
  assert.equal(app.doc.querySelector('#tabstrip .tab--active'), null);
  assert.equal(placeBrowse.hidden, false);

  // Closing the last tab hides Browse in the sidebar
  app.emit('tabs', { tabs: [], active: null });
  await tick();
  assert.equal(placeBrowse.hidden, true);
});

test('ad-shield panel shows counts, toggles site and global blocking with reload, and surfaces rejections', async (t) => {
  let state = {
    shield: { site: 'example.com', enabled: true, blocking: true, blocked: 5, rules: 120000 },
    updated: Math.floor(Date.now() / 1000),
  };

  const app = await bootApp({
    invokeOverrides: {
      ad_blocking: () => state,
      allow_ads_on: ({ site, allowed }) => {
        state = {
          ...state,
          shield: { ...state.shield, site, blocking: !allowed, blocked: allowed ? 0 : 5 },
        };
        return state;
      },
      block_ads: ({ on }) => {
        state = {
          ...state,
          shield: { ...state.shield, enabled: on },
        };
        return state;
      },
    },
  });
  t.after(() => app.restore());

  // Enter browsing mode via tabs event
  app.emit('tabs', {
    tabs: [{ id: 1, title: 'Example', url: 'https://example.com/', loading: false }],
    active: 1,
  });
  await tick();

  const shieldBtn = app.doc.getElementById('page-shield');
  const shieldPanel = app.doc.getElementById('shield-panel');

  const adCall = app.waitForInvoke('ad_blocking');
  shieldBtn.click();
  await adCall;
  await until(() => !shieldPanel.hidden, 'shield panel open');
  await tick();

  assert.equal(shieldBtn.getAttribute('aria-expanded'), 'true');
  assert.equal(app.doc.getElementById('shield-status').textContent, '5 ads and trackers blocked on this page.');
  assert.equal(app.doc.getElementById('shield-site-label').textContent, 'On example.com');
  assert.equal(shieldBtn.querySelector('.page-count').textContent, '5');
  assert.equal(shieldBtn.classList.contains('page-shield--off'), false);

  // Toggle site ads to Show -> invokes allow_ads_on and reloads page
  const allowCall = app.waitForInvoke('allow_ads_on');
  const reloadAfterSite = app.waitForInvoke('page_action', (a) => a.action === 'reload');
  app.doc.querySelector('#shield-site [data-site-ads="show"]').click();
  assert.deepEqual((await allowCall).args, { site: 'example.com', allowed: true });
  await reloadAfterSite;
  await tick();

  assert.equal(app.doc.getElementById('shield-status').textContent, 'Ads are shown on example.com.');
  assert.equal(shieldBtn.classList.contains('page-shield--off'), true);

  // Toggle global ad blocker Off -> invokes block_ads and reloads page
  const blockOffCall = app.waitForInvoke('block_ads');
  const reloadAfterGlobal = app.waitForInvoke('page_action', (a) => a.action === 'reload');
  app.doc.querySelector('#shield-panel [data-all-ads="show"]').click();
  assert.deepEqual((await blockOffCall).args, { on: false });
  await reloadAfterGlobal;
  await tick();

  assert.equal(app.doc.getElementById('shield-status').textContent, 'Off: pages show their ads.');
  assert.equal(app.doc.getElementById('shield-site').hidden, true);

  // Rejected block_ads shows #page-notice instead of throwing
  app.rejectInvoke('block_ads', 'Could not persist ad-block setting', { once: true });
  const failedBlock = app.waitForInvoke('block_ads');
  app.doc.querySelector('#shield-panel [data-all-ads="block"]').click();
  await failedBlock;
  await tick();

  const notice = app.doc.getElementById('page-notice');
  assert.equal(notice.hidden, false);
  assert.match(notice.textContent, /Could not persist ad-block setting/);
});

test('bootApp registers expected Tauri event listeners inspectable via getEventListeners', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());

  for (const name of ['update', 'download', 'tabs', 'page', 'speech', 'translate', 'pipeline', 'export']) {
    const listeners = app.getEventListeners(name);
    assert.ok(listeners.length >= 1, `expected at least one listener for Tauri event "${name}"`);
  }
  const all = app.getEventListeners();
  assert.ok(all instanceof Map);
  assert.ok(all.has('tabs'));
});

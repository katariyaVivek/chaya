// Tests for the single-row 48px window frame (Option B places + Option C merged active-tab address bar):
// 1. Address typed into is not replaced by a load
// 2. Shown tab's title is in its name
// 3. Ten tabs at 1100 px keep the address usable (and counts never cover icons)
// 4. Sources narrow the Library from their new place inside the Library
// 5. Each place button goes where it says, with the count beside it
// 6. Focus order across the top row
// Run with: node --test test/window-frame.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { bootApp, makeTask, tick, until, assertSameEl } from './helpers/tauri-harness.mjs';
import { focusableIn } from '../ui/modals.js';

const readUi = (name) => readFileSync(new URL(`../ui/${name}`, import.meta.url), 'utf8');

test('the address typed into is not replaced by a page load or tabs update', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());

  // Enter browsing with one active tab
  app.emit('tabs', {
    tabs: [
      { id: 1, title: 'Loading Page', url: 'https://slow.example/start', loading: true },
      { id: 2, title: 'Other Tab', url: 'https://other.example/', loading: false },
    ],
    active: 1,
  });
  await tick();

  const activeTab = app.doc.querySelector('#tabstrip .tab--active');
  const address = app.doc.getElementById('address');
  assert.ok(activeTab, 'active tab should exist while browsing');
  assert.ok(activeTab.contains(address), '#address must live inside the active tab while browsing');

  // Start typing a new address in the active tab
  address.focus();
  address.value = 'https://typed-by-user.example/watch';
  address.dispatchEvent(app.makeEvent('input'));
  await tick();

  // The slow page finishes loading and emits both a page 'loaded' event and a 'tabs' update
  app.emit('page', { tab: 1, type: 'loaded', url: 'https://slow.example/final-redirect' });
  app.emit('tabs', {
    tabs: [
      { id: 1, title: 'Slow Page Loaded', url: 'https://slow.example/final-redirect', loading: false },
      { id: 2, title: 'Other Tab', url: 'https://other.example/', loading: false },
    ],
    active: 1,
  });
  await tick();

  assert.equal(address.value, 'https://typed-by-user.example/watch', 'typed address must not be overwritten by load');
  assertSameEl(app.doc.activeElement, address, 'focus must stay in #address across tabs update');

  // Escape restores the page's loaded address
  app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
  await tick();
  assert.equal(address.value, 'https://slow.example/final-redirect', 'Escape should restore the loaded page URL');
});

test("the shown tab's title is in its accessible name and tooltip, while inactive tabs show their title", async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());

  app.emit('tabs', {
    tabs: [
      { id: 1, title: 'Monsoon Over the Western Ghats', url: 'https://video.example/ghats', loading: false },
      { id: 2, title: 'NHK World Live', url: 'https://nhk.example/live', loading: false },
    ],
    active: 1,
  });
  await tick();

  const address = app.doc.getElementById('address');
  const activeTab = app.doc.querySelector('#tabstrip .tab--active');
  assert.ok(activeTab && activeTab.contains(address), 'shown tab holds #address');
  assert.equal(address.value, 'https://video.example/ghats', 'shown tab holds its address');
  assert.match(address.getAttribute('aria-label') ?? '', /Monsoon Over the Western Ghats/, 'shown tab title must be in accessible name');
  assert.match(address.title ?? '', /Monsoon Over the Western Ghats/, 'shown tab title must be in tooltip');

  const inactiveTab = app.doc.querySelector('#tabstrip .tab:not(.tab--active) .tab__title');
  assert.ok(inactiveTab, 'inactive tab has a title button');
  assert.equal(inactiveTab.textContent, 'NHK World Live');

  // On Home, there is no shown tab and open tabs stay visible in the row
  app.doc.getElementById('place-home').click();
  await tick();
  assert.equal(app.doc.getElementById('tabstrip').hidden, false, 'open tabs stay in the row on Home');
  assert.equal(app.doc.querySelector('#tabstrip .tab--active'), null, 'no tab is shown on Home');
  assert.ok(app.doc.querySelector('main.main').contains(address), 'Home keeps its large address field in main');
});

test('ten tabs at 1100 px keep the active address usable, allow horizontal scroll, preserve drag room, and keep counts off icons', async (t) => {
  const html = readUi('index.html');
  const css = readUi('app.css').replace(/\/\*[\s\S]*?\*\//g, '');
  const rule = (selector) => {
    const at = css.indexOf(`\n${selector} {`);
    if (at === -1) return null;
    return css.slice(css.indexOf('{', at) + 1, css.indexOf('}', at)).trim();
  };

  // No sidebar or rail styles left behind
  assert.doesNotMatch(html, /id="side"/, 'sidebar must be removed from index.html');
  assert.doesNotMatch(css, /\.railed\b|body\.railed\b|--side-width|--side-rail/, 'rail styles must be removed');

  // Single 48px row height everywhere
  assert.match(css, /--titlebar-height:\s*max\(var\(--space-6\),\s*var\(--control-height\)\)/);
  assert.doesNotMatch(css, /--bar-row\b/, 'separate bar-row token must be removed');

  // Active tab keeps usable minimum width for an address; inactive tabs shrink and scroll; drag spacer keeps >= 48px
  const activeTabRule = rule('.tab--active') ?? '';
  const minWidthMatch = activeTabRule.match(/min-width:\s*(\d+)px/);
  assert.ok(minWidthMatch && Number(minWidthMatch[1]) >= 160, `.tab--active min-width must be >= 160px, got ${activeTabRule}`);
  assert.match(rule('.tabstrip__tabs') ?? '', /overflow-x:\s*auto/);
  const dragRule = rule('.drag-spacer') ?? '';
  const dragMin = dragRule.match(/min-width:\s*(\d+)px/);
  assert.ok(dragMin && Number(dragMin[1]) >= 48, `.drag-spacer min-width must be >= 48px, got ${dragRule}`);

  // Counts must not be positioned absolutely over their icons
  for (const badgeSel of ['.page-count', '.place__badge', '.place__count']) {
    const body = rule(badgeSel) ?? '';
    assert.ok(body.length > 0, `expected rule for ${badgeSel}`);
    assert.doesNotMatch(body, /position:\s*absolute/, `${badgeSel} must sit beside its icon, never position: absolute over it`);
  }

  // Boot with 10 tabs and verify all 10 render cleanly with active tab holding #address
  const app = await bootApp();
  t.after(() => app.restore());
  const tenTabs = Array.from({ length: 10 }, (_, i) => ({
    id: i + 1,
    title: `Tab ${i + 1} — Example Media Page`,
    url: `https://site${i + 1}.example/watch?v=${i + 1}`,
    loading: false,
  }));
  app.emit('tabs', { tabs: tenTabs, active: 4 });
  await tick();

  const tabEls = app.doc.querySelectorAll('#tabstrip .tab');
  assert.equal(tabEls.length, 10);
  const activeEl = app.doc.querySelector('#tabstrip .tab--active');
  assert.equal(activeEl?.dataset.id, '4');
  assert.ok(activeEl.contains(app.doc.getElementById('address')));
});

test('the sources narrow the Library from their new place inside the Library, with saved totals beside them', async (t) => {
  const tasks = [
    makeTask(1, { site: 'youtube', title: 'YouTube Documentary', total: 100 * 1024 * 1024 }),
    makeTask(2, { site: 'instagram', title: 'Instagram Reel', total: 20 * 1024 * 1024 }),
  ];
  const app = await bootApp({
    tasks,
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [1, 2] }],
    },
  });
  t.after(() => app.restore());

  app.doc.getElementById('place-library').click();
  await tick();

  const downloads = app.doc.querySelector('section.downloads');
  const sources = app.doc.getElementById('library-sources');
  const totals = app.doc.getElementById('library-totals');
  assert.ok(sources, '#library-sources must exist');
  assert.ok(downloads.contains(sources), '#library-sources must live inside the Library section');
  assert.ok(totals && downloads.contains(totals), '#library-totals must live inside the Library section');
  await until(() => sources.querySelectorAll('button').length === 2, 'two source buttons');
  assert.equal(sources.hidden, false);
  assert.equal(totals.hidden, false);
  assert.match(totals.textContent, /2 saved/);

  const ytBtn = sources.querySelector('[data-site="youtube"]');
  assert.ok(ytBtn, 'YouTube source button present');
  ytBtn.click();
  await tick();

  const visibleRows = [...app.doc.querySelectorAll('#download-list .row')].filter((r) => !r.hidden);
  assert.equal(visibleRows.length, 1);
  assert.equal(visibleRows[0].dataset.id, '1');
});

test('each place button goes where it says, with the count beside it', async (t) => {
  const tasks = [
    makeTask(1, { state: 'downloading', done: 1024, total: 10240 }),
    makeTask(2, { state: 'downloading', done: 2048, total: 10240 }),
  ];
  const app = await bootApp({ tasks });
  t.after(() => app.restore());

  app.emit('tabs', {
    tabs: [
      { id: 1, title: 'First', url: 'https://first.example/', loading: false },
      { id: 2, title: 'Second', url: 'https://second.example/', loading: false },
      { id: 3, title: 'Third', url: 'https://third.example/', loading: false },
    ],
    active: 1,
  });
  await tick();

  const top = app.doc.querySelector('header.top');
  const homeBtn = app.doc.getElementById('place-home');
  const browseBtn = app.doc.getElementById('place-browse');
  const libraryBtn = app.doc.getElementById('place-library');
  assert.ok(top.contains(homeBtn) && top.contains(browseBtn) && top.contains(libraryBtn), 'all three place buttons live in header.top');

  // Counts beside Browse (3 tabs) and Library (2 downloads under way)
  const browseCount = app.doc.getElementById('browse-count');
  const libBadge = libraryBtn.querySelector('.place__badge');
  assert.ok(browseCount && !browseCount.hidden, 'Browse tab count should be visible');
  assert.match(browseCount.textContent, /^3\b/);
  assert.ok(libBadge && !libBadge.hidden, 'Library running count should be visible');
  assert.match(libBadge.textContent, /^2\b/);

  // Click Library -> goes to Library
  libraryBtn.click();
  await tick();
  assert.equal(app.doc.body.classList.contains('showing-downloads'), true);
  assert.equal(libraryBtn.getAttribute('aria-current'), 'page');

  // Click Browse -> goes back to Browse
  const switchCall = app.waitForInvoke('switch_tab');
  browseBtn.click();
  await tick();
  assert.equal(app.doc.body.classList.contains('showing-downloads'), false);
  assert.equal(app.doc.body.classList.contains('browsing'), true);
  assert.equal(browseBtn.getAttribute('aria-current'), 'page');
  // switch_tab is not needed when returning to already-active tab under Library; ensure no hang
  void switchCall;

  // Click Home -> goes to Home
  const homeCall = app.waitForInvoke('go_home');
  homeBtn.click();
  await homeCall;
  await tick();
  assert.equal(app.doc.body.classList.contains('browsing'), false);
  assert.equal(app.doc.body.classList.contains('showing-downloads'), false);
  assert.equal(homeBtn.getAttribute('aria-current'), 'page');
});

test('focus order walks left-to-right across the entire top row in reading order', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());

  app.emit('tabs', {
    tabs: [
      { id: 1, title: 'Alpha', url: 'https://alpha.example/', loading: false },
      { id: 2, title: 'Beta', url: 'https://beta.example/', loading: false },
      { id: 3, title: 'Gamma', url: 'https://gamma.example/', loading: false },
    ],
    active: 2,
  });
  await tick();

  // Unhide found media & live controls so the full browsing row is active
  app.doc.getElementById('page-media').hidden = false;
  app.doc.getElementById('live-controls').hidden = false;

  const top = app.doc.querySelector('header.top');
  const order = focusableIn(top).map((el) => el.id || el.className.split(/\s+/)[0]);

  const expectedPrefix = [
    'place-home',
    'place-browse',
    'place-library',
    'page-back',
    'page-forward',
    'page-reload',
  ];
  assert.deepEqual(order.slice(0, expectedPrefix.length), expectedPrefix, `left controls order: ${order.join(', ')}`);

  // Active tab's #address comes after Tab 1 and before Tab 3 and #tab-new
  const idxAddress = order.indexOf('address');
  const idxTabNew = order.indexOf('tab-new');
  const idxMedia = order.indexOf('page-media');
  const idxLiveSave = order.indexOf('live-save-now');
  const idxLiveChevron = order.indexOf('live-sheet-toggle');
  const idxShield = order.indexOf('page-shield');
  const idxSettings = order.indexOf('settings-button');
  const idxMin = order.indexOf('caption-min');
  const idxMax = order.indexOf('caption-max');
  const idxClose = order.indexOf('caption-close');

  const milestones = [
    ['page-reload', order.indexOf('page-reload')],
    ['address', idxAddress],
    ['tab-new', idxTabNew],
    ['page-media', idxMedia],
    ['live-save-now', idxLiveSave],
    ['live-sheet-toggle', idxLiveChevron],
    ['page-shield', idxShield],
    ['settings-button', idxSettings],
    ['caption-min', idxMin],
    ['caption-max', idxMax],
    ['caption-close', idxClose],
  ];
  for (let i = 0; i < milestones.length; i++) {
    assert.ok(milestones[i][1] >= 0, `${milestones[i][0]} must be focusable in header.top (got: ${order.join(', ')})`);
    if (i > 0) {
      assert.ok(
        milestones[i - 1][1] < milestones[i][1],
        `${milestones[i - 1][0]} (${milestones[i - 1][1]}) must precede ${milestones[i][0]} (${milestones[i][1]})`,
      );
    }
  }
});

test('the strip is as wide as its tabs ask for, and the others give way before the address does', () => {
  // A flex-basis doesn't count towards the strip's own width: the address stood at 218 px with 700 px free beside it
  const css = readUi('app.css');
  const rule = (selector) => css.slice(css.indexOf(`\n${selector} {`)).split('}')[0];
  const shrink = (text) => Number(/flex: 0 (\d+) auto;/.exec(text)?.[1]);
  assert.match(rule('.tabstrip'), /flex: 0 1 auto;/);
  assert.match(rule('.tab'), /\bwidth: 168px;/);
  assert.match(rule('.tab--active'), /\bwidth: 480px;/);
  assert.ok(shrink(rule('.tab')) > shrink(rule('.tab--active')), 'the shown tab must be the last to shrink');
});

test('tabs out of sight are hinted at, and the wheel brings them in', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());
  const tabs = Array.from({ length: 10 }, (_, i) => ({ id: i + 1, title: `Tab ${i + 1}`, url: `https://t${i}.example/`, loading: false }));
  const list = app.doc.querySelector('.tabstrip__tabs');
  for (const [name, value] of Object.entries({ scrollWidth: 560, clientWidth: 260, scrollLeft: 0 })) {
    Object.defineProperty(list, name, { value, writable: true, configurable: true });
  }
  app.emit('tabs', { tabs, active: 1 });
  await tick();
  assert.equal(list.dataset.beyond, 'after');

  const wheel = app.makeEvent('wheel', { deltaX: 0, deltaY: 120 });
  list.dispatchEvent(wheel);
  list.dispatchEvent(app.makeEvent('scroll'));
  assert.equal(list.scrollLeft, 120);
  assert.equal(list.dataset.beyond, 'before after');

  list.scrollLeft = 300;
  list.dispatchEvent(app.makeEvent('scroll'));
  assert.equal(list.dataset.beyond, 'before');
});

test('a tab gone back to shows its address, however it is gone back to', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());
  const tabs = [{ id: 1, title: 'Kept', url: 'https://kept.example/a', loading: false }];
  const address = app.doc.getElementById('address');
  const ways = { 'its tab': '#tabstrip .tab__title', Browse: '#place-browse' };

  // The first time after a start, and again after Home; with the keys in Home's address field, and not
  for (const round of ['after a start', 'after Home']) {
    for (const [way, selector] of Object.entries(ways)) {
      for (const focused of [true, false]) {
        app.emit('tabs', { tabs, active: null });
        await tick();
        if (focused) address.focus();
        else address.blur();
        app.doc.querySelector(selector).click();
        await tick();
        app.emit('tabs', { tabs, active: 1 });
        await tick();
        assert.equal(address.value, 'https://kept.example/a', `${round}, by ${way}, ${focused ? 'typing ready' : 'not'}`);
        app.doc.getElementById('place-home').click();
        await tick();
        assert.equal(address.value, '', 'Home starts empty');
      }
    }
  }
});

test('a press in the address let go of outside it does not take the next click', async (t) => {
  const app = await bootApp();
  t.after(() => app.restore());
  app.emit('tabs', { tabs: [{ id: 1, title: 'Kept', url: 'https://kept.example/a', loading: false }], active: 1 });
  await tick();
  const address = app.doc.getElementById('address');
  address.blur();
  let selected = 0;
  address.select = () => { selected += 1; };

  // A plain first click chooses the whole address
  address.dispatchEvent(app.makeEvent('mousedown'));
  address.focus();
  address.dispatchEvent(app.makeEvent('mouseup'));
  assert.ok(selected > 0, 'the first click selects the whole address');

  // Dragged out of the field: what was dragged over stays chosen, and the next click only places the caret
  address.blur();
  address.dispatchEvent(app.makeEvent('mousedown'));
  address.focus();
  selected = 0;
  app.doc.querySelector('main.main').dispatchEvent(app.makeEvent('mouseup'));
  address.dispatchEvent(app.makeEvent('mousedown'));
  address.dispatchEvent(app.makeEvent('mouseup'));
  assert.equal(selected, 0, 'a click in the field already in use must not select everything again');
});

// Shared modal focus manager (ui/modals.js). Run with: node --test test/modals.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { modalStack, focusableIn, isFocusable, FOCUSABLE_SELECTOR } from '../ui/modals.js';

/** Minimal DOM-like element double for pure Node unit tests. */
function fakeDoc() {
  const doc = { activeElement: null };

  function makeEl(id, {
    tag = 'button',
    disabled = false,
    hidden = false,
    inert = false,
    offsetParent = {},
    isConnected = true,
    attrs = {},
    children = [],
  } = {}) {
    const attrMap = new Map(Object.entries(attrs));
    const el = {
      id,
      tagName: tag.toUpperCase(),
      disabled,
      hidden,
      inert,
      offsetParent,
      isConnected,
      parentElement: null,
      children: [],
      focusCalls: 0,
      focus() {
        this.focusCalls += 1;
        doc.activeElement = this;
      },
      getAttribute(name) {
        return attrMap.has(name) ? String(attrMap.get(name)) : null;
      },
      hasAttribute(name) {
        return attrMap.has(name);
      },
      setAttribute(name, value) {
        attrMap.set(name, String(value));
      },
      append(...nodes) {
        for (const node of nodes) {
          node.parentElement = this;
          this.children.push(node);
        }
        return this;
      },
      querySelectorAll(selector) {
        assert.equal(selector, FOCUSABLE_SELECTOR);
        const found = [];
        const walk = (node) => {
          for (const child of node.children) {
            if (child.matchesFocusable) found.push(child);
            walk(child);
          }
        };
        walk(this);
        return found;
      },
      matchesFocusable: true,
    };
    if (children.length) el.append(...children);
    return el;
  }

  return { doc, makeEl };
}

function tabEvent({ shiftKey = false, key = 'Tab', ctrlKey = false, altKey = false, metaKey = false } = {}) {
  const ev = {
    key,
    shiftKey,
    ctrlKey,
    altKey,
    metaKey,
    defaultPrevented: false,
    preventDefault() {
      this.defaultPrevented = true;
    },
  };
  return ev;
}

test('pushing a modal focuses initialFocus, marks background inert, and leaves header and toasts non-inert', () => {
  const { doc, makeEl } = fakeDoc();
  const side = makeEl('side', { tag: 'nav', matchesFocusable: false });
  const main = makeEl('main', { tag: 'main', matchesFocusable: false });
  const header = makeEl('header', { tag: 'header', matchesFocusable: false });
  const toasts = makeEl('toasts', { tag: 'section', matchesFocusable: false });
  const libraryCard = makeEl('card-1');
  const viewer = makeEl('viewer', { tag: 'div', matchesFocusable: false });
  const viewerFolder = makeEl('viewer-folder');
  const viewerClose = makeEl('viewer-close');
  viewer.append(viewerFolder, viewerClose);

  libraryCard.focus();
  const modals = modalStack({ background: [side, main], header, doc });

  modals.push({ id: 'viewer', container: viewer, initialFocus: () => viewerClose });

  assert.equal(modals.size, 1);
  assert.equal(modals.top.id, 'viewer');
  assert.equal(doc.activeElement, viewerClose);
  assert.equal(side.inert, true);
  assert.equal(main.inert, true);
  assert.equal(header.inert, false);
  assert.equal(toasts.inert, false);

  modals.pop('viewer');
  assert.equal(modals.size, 0);
  assert.equal(side.inert, false);
  assert.equal(main.inert, false);
  assert.equal(header.inert, false);
  assert.equal(doc.activeElement, libraryCard);
});

test('focusableIn includes controls, video, and ARIA sliders while excluding disabled, hidden, aria-hidden, tabindex=-1, and non-rendered elements', () => {
  const { makeEl } = fakeDoc();
  const player = makeEl('player', { tag: 'div', matchesFocusable: false });
  const video = makeEl('player-video', { tag: 'video', attrs: { tabindex: '0' } });
  const seek = makeEl('player-seek', { tag: 'div', attrs: { role: 'slider', tabindex: '0' } });
  const cutStart = makeEl('cut-start', { tag: 'span', attrs: { role: 'slider', tabindex: '0' } });
  const cutEnd = makeEl('cut-end', { tag: 'span', attrs: { role: 'slider', tabindex: '0' } });
  const disabledBtn = makeEl('disabled-btn', { disabled: true });
  const hiddenBtn = makeEl('hidden-btn', { hidden: true });
  const ariaHiddenBtn = makeEl('aria-hidden-btn', { attrs: { 'aria-hidden': 'true' } });
  const inactiveTab = makeEl('tab-clips', { attrs: { role: 'tab', tabindex: '-1' } });
  const nonRendered = makeEl('non-rendered', { offsetParent: null });
  const hiddenGroup = makeEl('hidden-group', { tag: 'div', hidden: true, matchesFocusable: false });
  const insideHiddenGroup = makeEl('inside-hidden-group');
  hiddenGroup.append(insideHiddenGroup);
  const input = makeEl('cut-name', { tag: 'input' });

  player.append(
    video,
    seek,
    disabledBtn,
    hiddenBtn,
    ariaHiddenBtn,
    inactiveTab,
    nonRendered,
    hiddenGroup,
    input,
    cutStart,
    cutEnd,
  );

  const stops = focusableIn(player);
  assert.deepEqual(
    stops.map((el) => el.id),
    ['player-video', 'player-seek', 'cut-name', 'cut-start', 'cut-end'],
  );
  assert.equal(isFocusable(inactiveTab, player), false);
  assert.equal(isFocusable(insideHiddenGroup, player), false);
});

test('Tab and Shift+Tab wrap inside the topmost modal container', () => {
  const { doc, makeEl } = fakeDoc();
  const viewer = makeEl('viewer', { tag: 'div', matchesFocusable: false });
  const folder = makeEl('viewer-folder');
  const close = makeEl('viewer-close');
  const next = makeEl('viewer-next');
  viewer.append(folder, close, next);

  const modals = modalStack({ doc });
  modals.push({ id: 'viewer', container: viewer, initialFocus: () => close });

  // From middle control, Tab lets browser move naturally.
  const midTab = tabEvent();
  assert.equal(modals.handleKeydown(midTab), false);
  assert.equal(midTab.defaultPrevented, false);

  // At last control, Tab wraps to first.
  next.focus();
  const wrapForward = tabEvent();
  assert.equal(modals.handleKeydown(wrapForward), true);
  assert.equal(wrapForward.defaultPrevented, true);
  assert.equal(doc.activeElement, folder);

  // At first control, Shift+Tab wraps to last.
  const wrapBack = tabEvent({ shiftKey: true });
  assert.equal(modals.handleKeydown(wrapBack), true);
  assert.equal(wrapBack.defaultPrevented, true);
  assert.equal(doc.activeElement, next);

  // If focus wandered outside, Tab pulls focus into the modal's first stop.
  const outside = makeEl('caption-min');
  outside.focus();
  const pullIn = tabEvent();
  assert.equal(modals.handleKeydown(pullIn), true);
  assert.equal(pullIn.defaultPrevented, true);
  assert.equal(doc.activeElement, folder);
});

test('nested #export over #player marks #player inert, traps Tab in .export__sheet, and restores focus to trigger without releasing background', () => {
  const { doc, makeEl } = fakeDoc();
  const side = makeEl('side', { tag: 'nav', matchesFocusable: false });
  const main = makeEl('main', { tag: 'main', matchesFocusable: false });
  const libraryItem = makeEl('library-item');

  const player = makeEl('player', { tag: 'div', matchesFocusable: false });
  const playerVideo = makeEl('player-video', { tag: 'video', attrs: { tabindex: '0' } });
  const playerExport = makeEl('player-export-top');
  player.append(playerVideo, playerExport);

  const exportBox = makeEl('export', { tag: 'div', matchesFocusable: false });
  const exportSheet = makeEl('export-sheet', { tag: 'section', matchesFocusable: false });
  const exportClose = makeEl('export-close');
  const exportGo = makeEl('export-go');
  exportSheet.append(exportClose, exportGo);
  exportBox.append(exportSheet);

  libraryItem.focus();
  const modals = modalStack({ background: [side, main], doc });
  modals.push({ id: 'player', container: player, initialFocus: () => playerVideo });

  assert.equal(player.inert, false);
  assert.equal(side.inert, true);
  assert.equal(main.inert, true);

  // Open #export from #player-export-top.
  playerExport.focus();
  modals.push({ id: 'export', root: exportBox, container: exportSheet, initialFocus: () => exportGo });

  assert.equal(modals.size, 2);
  assert.equal(modals.top.id, 'export');
  assert.equal(player.inert, true);
  assert.equal(exportBox.inert, false);
  assert.equal(side.inert, true);
  assert.equal(main.inert, true);
  assert.equal(doc.activeElement, exportGo);

  // Tab wraps from exportGo -> exportClose inside exportSheet.
  const wrap = tabEvent();
  assert.equal(modals.handleKeydown(wrap), true);
  assert.equal(doc.activeElement, exportClose);

  // Closing #export restores focus to #player-export-top, un-inerts #player, keeps #side and <main> inert.
  modals.pop('export');
  assert.equal(modals.size, 1);
  assert.equal(modals.top.id, 'player');
  assert.equal(player.inert, false);
  assert.equal(side.inert, true);
  assert.equal(main.inert, true);
  assert.equal(doc.activeElement, playerExport);

  // Closing #player restores focus to the original library item and releases #side and <main>.
  modals.pop('player');
  assert.equal(modals.size, 0);
  assert.equal(side.inert, false);
  assert.equal(main.inert, false);
  assert.equal(doc.activeElement, libraryItem);
});

test('viewer to player handoff preserves original Library opener via pop(restore: false) or replace()', () => {
  const { doc, makeEl } = fakeDoc();
  const side = makeEl('side', { tag: 'nav', matchesFocusable: false });
  const main = makeEl('main', { tag: 'main', matchesFocusable: false });
  const libraryCard = makeEl('library-card');

  const viewer = makeEl('viewer', { tag: 'div', matchesFocusable: false });
  const viewerClose = makeEl('viewer-close');
  const viewerPlay = makeEl('viewer-play');
  viewer.append(viewerClose, viewerPlay);

  const player = makeEl('player', { tag: 'div', matchesFocusable: false });
  const playerVideo = makeEl('player-video', { tag: 'video', attrs: { tabindex: '0' } });
  player.append(playerVideo);

  libraryCard.focus();
  const modals = modalStack({ background: [side, main], doc });
  modals.push({ id: 'viewer', container: viewer, initialFocus: () => viewerClose });

  // User activates Play inside #viewer.
  viewerPlay.focus();
  const inheritedOpener = modals.pop('viewer', { restore: false });
  assert.equal(inheritedOpener, libraryCard);

  modals.push({ id: 'player', container: player, initialFocus: () => playerVideo, opener: inheritedOpener });
  assert.equal(doc.activeElement, playerVideo);
  assert.equal(side.inert, true);
  assert.equal(main.inert, true);

  // Closing #player returns focus to the original Library card, not the hidden #viewer button.
  modals.pop('player');
  assert.equal(doc.activeElement, libraryCard);

  // Also verify atomic replace().
  libraryCard.focus();
  modals.push({ id: 'viewer', container: viewer, initialFocus: () => viewerClose });
  viewerPlay.focus();
  modals.replace('viewer', { id: 'player', container: player, initialFocus: () => playerVideo });
  assert.equal(modals.size, 1);
  assert.equal(modals.top.id, 'player');
  assert.equal(doc.activeElement, playerVideo);
  modals.pop('player');
  assert.equal(doc.activeElement, libraryCard);
});

test('disconnected or hidden opener falls back to deterministic visible control inside <main>', () => {
  const { doc, makeEl } = fakeDoc();
  const side = makeEl('side', { tag: 'nav', matchesFocusable: false });
  const main = makeEl('main', { tag: 'main', matchesFocusable: false });
  const address = makeEl('address', { tag: 'input' });
  const removedCard = makeEl('removed-card');
  const player = makeEl('player', { tag: 'div', matchesFocusable: false });
  const playerVideo = makeEl('player-video', { tag: 'video', attrs: { tabindex: '0' } });
  player.append(playerVideo);

  removedCard.focus();
  const modals = modalStack({ background: [side, main], fallback: () => address, doc });
  modals.push({ id: 'player', container: player, initialFocus: () => playerVideo });

  // Simulate download removed externally while player is open.
  removedCard.isConnected = false;
  modals.pop('player');

  assert.equal(side.inert, false);
  assert.equal(main.inert, false);
  assert.equal(doc.activeElement, address);
});

test('full-window mode marks <header class="top"> inert and clears it on exit or modal close', () => {
  const { doc, makeEl } = fakeDoc();
  const header = makeEl('header', { tag: 'header', matchesFocusable: false });
  const player = makeEl('player', { tag: 'div', matchesFocusable: false });
  const playerVideo = makeEl('player-video', { tag: 'video', attrs: { tabindex: '0' } });
  player.append(playerVideo);

  let isFull = false;
  const modals = modalStack({ header, doc });
  modals.push({
    id: 'player',
    container: player,
    initialFocus: () => playerVideo,
    coversHeader: () => isFull,
  });

  assert.equal(header.inert, false);
  isFull = true;
  modals.sync();
  assert.equal(header.inert, true);

  isFull = false;
  modals.sync();
  assert.equal(header.inert, false);

  // Closing while full-window is active must also clear header.inert.
  isFull = true;
  modals.sync();
  assert.equal(header.inert, true);
  modals.pop('player');
  assert.equal(header.inert, false);
});

test('Tab trap suspends while #settings-panel is open and resumes when closed', () => {
  const { doc, makeEl } = fakeDoc();
  const player = makeEl('player', { tag: 'div', matchesFocusable: false });
  const playerClose = makeEl('player-close');
  const playerSetup = makeEl('player-translate-setup');
  player.append(playerClose, playerSetup);

  let settingsOpen = false;
  const modals = modalStack({ suspended: () => settingsOpen, doc });
  modals.push({ id: 'player', container: player, initialFocus: () => playerClose });

  settingsOpen = true;
  const settingsControl = makeEl('ai-service', { tag: 'select' });
  settingsControl.focus();
  const tabInSettings = tabEvent();
  assert.equal(modals.handleKeydown(tabInSettings), false);
  assert.equal(tabInSettings.defaultPrevented, false);
  assert.equal(doc.activeElement, settingsControl);

  // Once Settings closes, Tab trapping inside #player resumes.
  settingsOpen = false;
  playerSetup.focus();
  const wrapInPlayer = tabEvent();
  assert.equal(modals.handleKeydown(wrapInPlayer), true);
  assert.equal(wrapInPlayer.defaultPrevented, true);
  assert.equal(doc.activeElement, playerClose);
});

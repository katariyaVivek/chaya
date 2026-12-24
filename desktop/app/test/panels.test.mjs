// One panel open at a time (ui/panels.js). Run with: node --test test/panels.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { onePanel, restorePopoverFocus } from '../ui/panels.js';
import { FOCUSABLE_SELECTOR } from '../ui/modals.js';

function recorded() {
  const drawn = [];
  const panels = onePanel((name, open) => drawn.push(`${open ? 'open' : 'close'} ${name}`));
  return { panels, drawn };
}

/** Minimal DOM-like element double for focus lifecycle tests. */
function fakeDoc() {
  const body = { id: 'body', tagName: 'BODY', isConnected: true, offsetParent: null, contains: () => false };
  const doc = { body, documentElement: { id: 'html' }, activeElement: body };

  function makeEl(id, {
    tag = 'button',
    disabled = false,
    hidden = false,
    inert = false,
    offsetParent = {},
    isConnected = true,
    attrs = {},
    matchesFocusable = true,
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
      matchesFocusable,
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
      contains(target) {
        for (let cur = target; cur; cur = cur.parentElement) {
          if (cur === this) return true;
        }
        return false;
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
    };
    return el;
  }

  return { doc, makeEl };
}

function sheetFixture({ modalOpen = false } = {}) {
  const { doc, makeEl } = fakeDoc();
  const address = makeEl('address', { tag: 'input' });
  const settingsBtn = makeEl('settings-button');
  const mediaBtn = makeEl('page-media');
  const shieldBtn = makeEl('page-shield');
  const otherBtn = makeEl('place-library');
  const modalFallback = makeEl('player-video', { tag: 'video' });

  const settingsPanel = makeEl('settings-panel', { tag: 'div', hidden: true, matchesFocusable: false });
  const settingsClose = makeEl('settings-close');
  settingsPanel.append(settingsClose, makeEl('settings-theme-day'));

  const mediaPanel = makeEl('media-panel', { tag: 'aside', hidden: true, matchesFocusable: false });
  const mediaClose = makeEl('found-panel-close');
  mediaPanel.append(mediaClose, makeEl('found-download'));

  const shieldPanel = makeEl('shield-panel', { tag: 'div', hidden: true, matchesFocusable: false });
  const shieldClose = makeEl('shield-close');
  shieldPanel.append(shieldClose, makeEl('shield-block-all'));

  const panelMap = { settings: settingsPanel, media: mediaPanel, shield: shieldPanel };
  let isModalOpen = modalOpen;
  let fallbackCalls = 0;

  const panels = onePanel(
    (name, open) => {
      // Mirrors drawPanel: clears hidden immediately on open, and may leave hidden=false during glide on close.
      const el = panelMap[name];
      if (open) el.hidden = false;
      else el.hidden = true;
    },
    {
      panels: (name) => panelMap[name] ?? null,
      fallback: () => {
        fallbackCalls += 1;
        if (isModalOpen) modalFallback.focus();
      },
      alwaysRestore: () => isModalOpen,
      doc,
    },
  );

  return {
    doc,
    address,
    settingsBtn,
    mediaBtn,
    shieldBtn,
    otherBtn,
    modalFallback,
    settingsPanel,
    settingsClose,
    mediaPanel,
    mediaClose,
    shieldPanel,
    shieldClose,
    panels,
    setModalOpen: (v) => {
      isModalOpen = v;
    },
    get fallbackCalls() {
      return fallbackCalls;
    },
  };
}

test('opening a panel closes the one open, first', () => {
  const { panels, drawn } = recorded();
  panels.set('settings', true);
  panels.set('media', true);
  assert.equal(panels.open, 'media');
  assert.deepEqual(drawn, ['open settings', 'close settings', 'open media']);
});

test('closing a panel that is not the one open leaves the open one alone', () => {
  const { panels, drawn } = recorded();
  panels.set('shield', true);
  panels.set('settings', false);
  assert.equal(panels.open, 'shield');
  assert.deepEqual(drawn, ['open shield']);
});

test('a panel already open or already closed is not drawn again', () => {
  const { panels, drawn } = recorded();
  panels.set('settings', true);
  panels.set('settings', true);
  panels.set('settings', false);
  panels.set('settings', false);
  assert.equal(panels.open, null);
  assert.deepEqual(drawn, ['open settings', 'close settings']);
});

test("a panel's button opens it, closes it, and takes the place of another", () => {
  const { panels } = recorded();
  panels.toggle('media');
  assert.equal(panels.open, 'media');
  panels.toggle('shield');
  assert.equal(panels.open, 'shield');
  panels.toggle('shield');
  assert.equal(panels.open, null);
});

test('user-initiated open moves focus into settings, media, and shield sheets and close button restores focus to opener', () => {
  const f = sheetFixture();
  for (const [name, trigger, closeBtn] of [
    ['settings', f.settingsBtn, f.settingsClose],
    ['media', f.mediaBtn, f.mediaClose],
    ['shield', f.shieldBtn, f.shieldClose],
  ]) {
    trigger.focus();
    f.panels.toggle(name);
    assert.equal(f.doc.activeElement, closeBtn, `${name}: opening moves focus to first focusable control`);

    // Close via close button click
    f.panels.set(name, false);
    assert.equal(f.panels.open, null);
    assert.equal(f.doc.activeElement, trigger, `${name}: closing restores focus to trigger`);
  }
});

test('closing a side sheet via trigger toggle, Escape, or outside non-interactive click restores focus synchronously', () => {
  const f = sheetFixture();

  // Trigger toggle
  f.shieldBtn.focus();
  f.panels.toggle('shield');
  assert.equal(f.doc.activeElement, f.shieldClose);
  f.panels.toggle('shield');
  assert.equal(f.doc.activeElement, f.shieldBtn);

  // Escape while focus is inside the sheet
  f.mediaBtn.focus();
  f.panels.set('media', true);
  assert.equal(f.doc.activeElement, f.mediaClose);
  f.panels.set('media', false);
  assert.equal(f.doc.activeElement, f.mediaBtn);

  // Outside click on non-interactive space (browser blurs activeElement to document.body before click)
  f.settingsBtn.focus();
  f.panels.set('settings', true);
  assert.equal(f.doc.activeElement, f.settingsClose);
  f.doc.activeElement = f.doc.body;
  f.panels.set('settings', false);
  assert.equal(f.doc.activeElement, f.settingsBtn);

  // Outside click on another interactive control does not steal focus from that control
  f.settingsBtn.focus();
  f.panels.set('settings', true);
  f.otherBtn.focus();
  f.panels.set('settings', false);
  assert.equal(f.doc.activeElement, f.otherBtn);
});

test('switching from one side sheet to another moves focus into the new sheet without restoring to the first opener', () => {
  const f = sheetFixture();
  f.mediaBtn.focus();
  const initialMediaFocusCalls = f.mediaBtn.focusCalls;
  f.panels.toggle('media');
  assert.equal(f.doc.activeElement, f.mediaClose);

  // User clicks shield trigger while media sheet is open
  f.shieldBtn.focus();
  f.panels.toggle('shield');
  assert.equal(f.panels.open, 'shield');
  assert.equal(f.doc.activeElement, f.shieldClose);
  assert.equal(f.mediaBtn.focusCalls, initialMediaFocusCalls, 'first opener must not receive focus during sheet switch');

  // Closing the replacement sheet restores focus to the replacement sheet opener
  f.panels.set('shield', false);
  assert.equal(f.doc.activeElement, f.shieldBtn);
});

test('passive offerMedia open ({ focus: false }) leaves document.activeElement unchanged on #address', () => {
  const f = sheetFixture();
  f.address.focus();
  f.panels.set('media', true, { focus: false });
  assert.equal(f.panels.open, 'media');
  assert.equal(f.mediaPanel.hidden, false);
  assert.equal(f.doc.activeElement, f.address);
  assert.equal(f.mediaClose.focusCalls, 0);
});

test('closing a side sheet falls back to modals.focusTop() when the recorded opener is disconnected, hidden, or inert', () => {
  const f = sheetFixture({ modalOpen: true });
  const transientOpener = f.otherBtn;
  transientOpener.focus();
  f.panels.set('settings', true);
  assert.equal(f.doc.activeElement, f.settingsClose);

  // Simulate opener disappearing (e.g. disconnected from DOM)
  transientOpener.isConnected = false;
  f.panels.set('settings', false);
  assert.equal(f.fallbackCalls, 1);
  assert.equal(f.doc.activeElement, f.modalFallback);
});

test('restorePopoverFocus restores focus to #player-speed-button on Escape, option selection, toggle, and outside blank click without stealing from another control', () => {
  const { doc, makeEl } = fakeDoc();
  const speedButton = makeEl('player-speed-button');
  const speedPanel = makeEl('player-speed-panel', { tag: 'div', matchesFocusable: false });
  const speed1x = makeEl('speed-1');
  const speed15x = makeEl('speed-15');
  speedPanel.append(speed1x, speed15x);
  const playButton = makeEl('player-play');

  // 1. Speed option selection (focus inside popover)
  speed15x.focus();
  assert.equal(restorePopoverFocus({ panel: speedPanel, trigger: speedButton, wasOpen: true, doc }), true);
  assert.equal(doc.activeElement, speedButton);

  // 2. Escape while focus inside popover
  speed1x.focus();
  assert.equal(restorePopoverFocus({ panel: speedPanel, trigger: speedButton, wasOpen: true, doc }), true);
  assert.equal(doc.activeElement, speedButton);

  // 3. Outside click on non-interactive space (activeElement blurred to document.body)
  doc.activeElement = doc.body;
  assert.equal(restorePopoverFocus({ panel: speedPanel, trigger: speedButton, wasOpen: true, doc }), true);
  assert.equal(doc.activeElement, speedButton);

  // 4. Outside click on another interactive control does not steal focus
  playButton.focus();
  assert.equal(restorePopoverFocus({ panel: speedPanel, trigger: speedButton, wasOpen: true, doc }), false);
  assert.equal(doc.activeElement, playButton);

  // 5. Closing when already closed is a no-op
  doc.activeElement = doc.body;
  assert.equal(restorePopoverFocus({ panel: speedPanel, trigger: speedButton, wasOpen: false, doc }), false);
  assert.equal(doc.activeElement, doc.body);
});

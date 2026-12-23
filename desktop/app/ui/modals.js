// Shared modal focus manager (`main.js`): one LIFO stack for `#viewer`, `#player`, and `#export`.
// Keeps background landmarks (`#side`, `<main>`) and underlying modals `inert` while a dialog is open,
// traps Tab/Shift+Tab inside the topmost dialog (unless suspended, e.g. while `#settings-panel` is open),
// marks `<header class="top">` inert only when a modal covers it (`.player--full`), and restores focus
// to the opener (or a visible fallback) on close.

/** Selector matching natively focusable controls, `<video tabindex="0">`, and custom ARIA widgets. */
export const FOCUSABLE_SELECTOR = [
  'a[href]',
  'area[href]',
  'button',
  'input:not([type="hidden"])',
  'select',
  'textarea',
  '[tabindex]:not([tabindex="-1"])',
].join(', ');

/** Whether `el` is currently visible, enabled, non-inert, and eligible to receive Tab focus inside `container`. */
export function isFocusable(el, container = null) {
  if (!el) return false;
  if (el.disabled || el.hasAttribute?.('disabled')) return false;
  if (el.hidden || el.hasAttribute?.('hidden')) return false;
  if (el.inert || el.hasAttribute?.('inert')) return false;
  if (el.getAttribute?.('aria-hidden') === 'true') return false;
  const tab = el.getAttribute?.('tabindex');
  if (tab !== null && tab !== undefined && tab !== '' && Number(tab) < 0) return false;
  if (el.offsetParent === null) return false;
  for (let cur = el.parentElement; cur && cur !== container; cur = cur.parentElement) {
    if (cur.hidden || cur.inert || cur.hasAttribute?.('hidden') || cur.hasAttribute?.('inert')) return false;
    if (cur.getAttribute?.('aria-hidden') === 'true') return false;
  }
  if (typeof getComputedStyle === 'function' && typeof Element !== 'undefined' && el instanceof Element) {
    const style = getComputedStyle(el);
    if (style.display === 'none' || style.visibility === 'hidden') return false;
  }
  return true;
}

/** Returns all currently tab-focusable descendants of `container` in DOM order. */
export function focusableIn(container) {
  if (!container?.querySelectorAll) return [];
  return [...container.querySelectorAll(FOCUSABLE_SELECTOR)].filter((el) => isFocusable(el, container));
}

/** Whether `el` is attached to the document, rendered, enabled, and not inside an inert subtree. */
export function canRestoreFocus(el) {
  if (!el || typeof el.focus !== 'function') return false;
  if (!el.isConnected) return false;
  if (el.disabled || el.hasAttribute?.('disabled')) return false;
  if (el.hidden || el.hasAttribute?.('hidden')) return false;
  if (el.inert || el.hasAttribute?.('inert')) return false;
  if (el.offsetParent === null) return false;
  for (let cur = el.parentElement; cur; cur = cur.parentElement) {
    if (cur.hidden || cur.inert || cur.hasAttribute?.('hidden') || cur.hasAttribute?.('inert')) return false;
  }
  return true;
}

/** Whether `region` and its ancestors are visible and non-inert, so its controls can participate in Tab order. */
function isRegionActive(region) {
  if (!region) return false;
  for (let cur = region; cur; cur = cur.parentElement) {
    if (cur.hidden || cur.inert || cur.hasAttribute?.('hidden') || cur.hasAttribute?.('inert')) return false;
    if (cur.getAttribute?.('aria-hidden') === 'true') return false;
  }
  return true;
}

/**
 * Coordinates a LIFO stack of modal dialogs.
 *
 * @param {object} [options]
 * @param {Array<Element|null|undefined>} [options.background] Landmarks marked `inert` whenever any modal is open.
 * @param {Element|null} [options.header] Titlebar/header kept non-inert unless an active modal's `coversHeader()` is true.
 * @param {Array<Element|null|undefined>} [options.auxRegions] Non-inert auxiliary regions included in the modal Tab cycle after `top.container`.
 * @param {() => Element|null|undefined} [options.fallback] Deterministic visible fallback control when the opener is gone.
 * @param {() => boolean} [options.suspended] Returns true to suspend Tab trapping (e.g. while `#settings-panel` is open).
 * @param {Document|null} [options.doc] Document whose `activeElement` is inspected (defaults to global `document`).
 */
export function modalStack({
  background = [],
  header = null,
  auxRegions = [],
  fallback = () => null,
  suspended = () => false,
  doc = typeof document !== 'undefined' ? document : null,
} = {}) {
  const stack = [];
  const bg = background.filter(Boolean);
  const aux = auxRegions.filter(Boolean);

  function rootOf(entry) {
    return entry.root ?? entry.container;
  }

  function syncInert() {
    const active = stack.length > 0;
    for (const el of bg) el.inert = active;
    const top = stack[stack.length - 1] ?? null;
    for (const entry of stack) {
      const root = rootOf(entry);
      if (root) root.inert = entry !== top;
    }
    if (header) {
      header.inert = stack.some((entry) => Boolean(entry.coversHeader?.()));
    }
  }

  function focusEntry(entry) {
    if (!entry) return false;
    const preferred = typeof entry.initialFocus === 'function' ? entry.initialFocus() : entry.initialFocus;
    if (preferred && typeof preferred.focus === 'function' && !preferred.disabled && !preferred.hidden && preferred.offsetParent !== null) {
      preferred.focus();
      return true;
    }
    const first = focusableIn(entry.container)[0];
    if (first) {
      first.focus();
      return true;
    }
    if (typeof entry.container?.focus === 'function') {
      entry.container.focus();
      return true;
    }
    return false;
  }

  function restoreAfterClose(opener) {
    if (canRestoreFocus(opener)) {
      opener.focus();
      return opener;
    }
    if (stack.length > 0) {
      const top = stack[stack.length - 1];
      focusEntry(top);
      return doc?.activeElement ?? null;
    }
    const fb = fallback?.();
    if (canRestoreFocus(fb)) {
      fb.focus();
      return fb;
    }
    return null;
  }

  return {
    /** The topmost open modal entry, or null. */
    get top() {
      return stack[stack.length - 1] ?? null;
    },
    /** Number of open modals on the stack. */
    get size() {
      return stack.length;
    },
    /** Whether a modal with `id` is currently on the stack. */
    has(id) {
      return stack.some((entry) => entry.id === id);
    },
    /** Recomputes `inert` across background landmarks, stacked modals, and header. */
    sync() {
      syncInert();
    },
    /** Moves focus to the topmost modal's initial or first focusable control. */
    focusTop() {
      return focusEntry(stack[stack.length - 1] ?? null);
    },
    /**
     * Pushes a modal onto the stack, marks background and lower modals `inert`, and moves focus into it.
     * If `id` is already on the stack, moves it to the top while preserving its original opener.
     */
    push({ id, container, root = null, initialFocus = null, coversHeader = null, opener } = {}) {
      const existingIndex = stack.findIndex((entry) => entry.id === id);
      let resolvedOpener = opener;
      if (existingIndex !== -1) {
        const [existing] = stack.splice(existingIndex, 1);
        if (resolvedOpener === undefined) resolvedOpener = existing.opener;
      } else if (resolvedOpener === undefined) {
        resolvedOpener = doc?.activeElement ?? null;
      }
      const entry = { id, container, root, initialFocus, coversHeader, opener: resolvedOpener };
      stack.push(entry);
      syncInert();
      focusEntry(entry);
      return entry;
    },
    /**
     * Replaces an open modal (`oldId`) with `nextEntry`, inheriting `oldId`'s original opener
     * without restoring focus to the background.
     */
    replace(oldId, nextEntry) {
      const index = stack.findIndex((entry) => entry.id === oldId);
      let inheritedOpener;
      if (index !== -1) {
        const [removed] = stack.splice(index, 1);
        const root = rootOf(removed);
        if (root) root.inert = false;
        inheritedOpener = removed.opener;
      }
      return this.push({
        ...nextEntry,
        opener: nextEntry.opener !== undefined ? nextEntry.opener : inheritedOpener,
      });
    },
    /**
     * Pops `id` (or the topmost modal when `id` is omitted), updates `inert`, and restores focus
     * unless `restore` is false. Returns the popped entry's saved opener (or null).
     */
    pop(id = null, { restore = true } = {}) {
      const index = id == null ? stack.length - 1 : stack.findIndex((entry) => entry.id === id);
      if (index === -1) return null;
      const [removed] = stack.splice(index, 1);
      const root = rootOf(removed);
      if (root) root.inert = false;
      syncInert();
      if (restore) restoreAfterClose(removed.opener);
      return removed.opener ?? null;
    },
    /**
     * Traps Tab and Shift+Tab inside the topmost modal container and any active non-inert
     * auxiliary regions while the stack is non-empty and not suspended.
     * Returns true when the key event was handled.
     */
    handleKeydown(e) {
      if (e.key !== 'Tab' || e.ctrlKey || e.altKey || e.metaKey) return false;
      if (stack.length === 0 || suspended()) return false;
      const top = stack[stack.length - 1];
      const regions = [top.container];
      for (const region of aux) {
        if (!regions.includes(region) && isRegionActive(region)) regions.push(region);
      }
      const entries = [];
      for (const region of regions) {
        for (const el of focusableIn(region)) entries.push({ el, region });
      }
      if (entries.length === 0) {
        e.preventDefault();
        if (typeof top.container?.focus === 'function') top.container.focus();
        return true;
      }
      const active = doc?.activeElement ?? null;
      const at = entries.findIndex((item) => item.el === active);
      if (e.shiftKey) {
        if (at <= 0) {
          e.preventDefault();
          entries[entries.length - 1].el.focus();
          return true;
        }
        if (entries[at - 1].region !== entries[at].region) {
          e.preventDefault();
          entries[at - 1].el.focus();
          return true;
        }
      } else {
        if (at === -1 || at === entries.length - 1) {
          e.preventDefault();
          entries[0].el.focus();
          return true;
        }
        if (entries[at + 1].region !== entries[at].region) {
          e.preventDefault();
          entries[at + 1].el.focus();
          return true;
        }
      }
      return false;
    },
  };
}

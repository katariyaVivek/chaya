// Which of the window's panels is open (`main.js`): Settings, the ad blocker's shield, or what the page holds. One at
// a time. Each panel used to keep its own `hidden` flag, so a panel opened by the app itself (the page's media from
// the address bar, Settings from the player) could open over another one, and Escape and the page's place each worked
// out again from the page which one was open.

import { canRestoreFocus, focusableIn } from './modals.js';

function isFocusLost(active, doc) {
  return !active || active === doc?.body || active === doc?.documentElement;
}

/**
 * Restores focus to `trigger` when a popover (`panel`, e.g. `#player-speed-panel`) closes while focus was inside the
 * popover or lost to `document.body`. Does not steal focus if an outside click moved focus to another interactive
 * control. Returns true when focus was restored.
 */
export function restorePopoverFocus({
  panel,
  trigger,
  wasOpen = true,
  active = undefined,
  doc = typeof document !== 'undefined' ? document : null,
} = {}) {
  if (!wasOpen) return false;
  const current = active !== undefined ? active : (doc?.activeElement ?? null);
  const inPanel = Boolean(panel && current && panel.contains?.(current));
  if (!inPanel && !isFocusLost(current, doc)) return false;
  if (!canRestoreFocus(trigger)) return false;
  trigger.focus();
  return true;
}

/**
 * One open panel at a time. `show(name, open)` draws a panel opened or closed; it is called only when that changes,
 * the panel being closed first when another opens in its place.
 *
 * When `options.panels` is supplied, also manages side-sheet focus entry on user-initiated open and synchronous focus
 * restoration on close to `null`.
 *
 * @param {(name: string, open: boolean) => void} show
 * @param {object} [options]
 * @param {Record<string, Element|null>|((name: string) => Element|null|undefined)} [options.panels]
 * @param {Record<string, Element|null|(() => Element|null)>|((name: string, panel: Element|null) => Element|null|undefined)} [options.initialFocus]
 * @param {(name: string) => void} [options.fallback]
 * @param {() => boolean} [options.alwaysRestore]
 * @param {Document|null} [options.doc]
 */
export function onePanel(
  show,
  {
    panels = null,
    initialFocus = null,
    fallback = null,
    alwaysRestore = () => false,
    doc = typeof document !== 'undefined' ? document : null,
  } = {},
) {
  let open = null;
  let savedOpener = null;

  function resolvePanel(name) {
    if (!panels || !name) return null;
    return typeof panels === 'function' ? panels(name) : (panels[name] ?? null);
  }

  function focusPanel(name) {
    const panel = resolvePanel(name);
    if (!panel) return false;
    let preferred = null;
    if (typeof initialFocus === 'function') preferred = initialFocus(name, panel);
    else if (initialFocus && name in initialFocus) {
      const entry = initialFocus[name];
      preferred = typeof entry === 'function' ? entry(panel) : entry;
    }
    if (preferred && typeof preferred.focus === 'function' && !preferred.disabled && !preferred.hidden && preferred.offsetParent !== null) {
      preferred.focus();
      return true;
    }
    const first = focusableIn(panel)[0];
    if (first) {
      first.focus();
      return true;
    }
    return false;
  }

  return {
    /** The panel open, or null. */
    get open() {
      return open;
    },
    /** Opens `name` in place of the panel open; closing `name` closes it only if it is the one open. */
    set(name, on, { focus = true, opener } = {}) {
      if (on) {
        if (open === name) return;
        const before = open;
        const beforePanel = resolvePanel(before);
        const active = doc?.activeElement ?? null;
        if (opener !== undefined) {
          savedOpener = opener;
        } else if (!before || !beforePanel?.contains?.(active)) {
          savedOpener = active;
        }
        open = name;
        if (before) show(before, false);
        show(name, true);
        if (focus) focusPanel(name);
      } else if (open === name) {
        const panel = resolvePanel(name);
        const activeBefore = doc?.activeElement ?? null;
        const focusWasInPanel = Boolean(panel && activeBefore && panel.contains?.(activeBefore));
        const focusWasLost = isFocusLost(activeBefore, doc);
        const back = savedOpener;
        savedOpener = null;
        open = null;
        show(name, false);
        if (panel && (focusWasInPanel || focusWasLost || Boolean(alwaysRestore?.()))) {
          if (canRestoreFocus(back)) back.focus();
          else fallback?.(name);
        }
      }
    },
    /** What a panel's button does: opens it, or closes it when it is the one open. */
    toggle(name, options) {
      this.set(name, open !== name, options);
    },
  };
}

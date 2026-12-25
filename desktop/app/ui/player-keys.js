// Pure keyboard navigation helpers for the Player's custom ARIA widgets (`main.js`): `#player-seek` (slider) and
// `#player-tabs` (tablist).

/** Small seek step for ArrowLeft / ArrowDown / ArrowRight / ArrowUp, in seconds. */
export const SEEK_STEP = 5;
/** Minimum large seek step for PageDown / PageUp, in seconds. */
export const SEEK_PAGE_STEP = 30;
/** Fraction of duration used for PageDown / PageUp on longer videos. */
export const SEEK_PAGE_FRACTION = 0.1;

/**
 * Target playback time in seconds for a `#player-seek` slider key (`ArrowLeft`, `ArrowRight`, `ArrowUp`, `ArrowDown`,
 * `PageUp`, `PageDown`, `Home`, `End`), clamped to `[0, duration]`; returns `null` for any other key.
 */
export function seekKey(current, duration, key) {
  const now = Number.isFinite(current) && current > 0 ? current : 0;
  const hasDuration = Number.isFinite(duration) && duration > 0;
  const clamp = (t) => (hasDuration ? Math.max(0, Math.min(duration, t)) : Math.max(0, t));
  const page = hasDuration ? Math.max(SEEK_PAGE_STEP, duration * SEEK_PAGE_FRACTION) : SEEK_PAGE_STEP;
  switch (key) {
    case 'ArrowLeft':
    case 'ArrowDown':
      return clamp(now - SEEK_STEP);
    case 'ArrowRight':
    case 'ArrowUp':
      return clamp(now + SEEK_STEP);
    case 'PageDown':
      return clamp(now - page);
    case 'PageUp':
      return clamp(now + page);
    case 'Home':
      return 0;
    case 'End':
      return hasDuration ? duration : duration === 0 ? 0 : now;
    default:
      return null;
  }
}

/**
 * Target tab name in `#player-tabs` for `ArrowLeft`, `ArrowRight` (wrapping), `Home`, and `End`;
 * returns `null` for any other key or an empty tab list.
 */
export function tabKey(names, currentIndex, key) {
  if (!Array.isArray(names) || names.length === 0) return null;
  const at = Number.isInteger(currentIndex) && currentIndex >= 0 && currentIndex < names.length ? currentIndex : 0;
  switch (key) {
    case 'ArrowLeft':
      return names[(at - 1 + names.length) % names.length];
    case 'ArrowRight':
      return names[(at + 1) % names.length];
    case 'Home':
      return names[0];
    case 'End':
      return names[names.length - 1];
    default:
      return null;
  }
}

/**
 * Next index in a horizontal roving-tabindex group (`#cut-chapters`, `#cut-clips`) for `ArrowLeft`, `ArrowRight`
 * (wrapping), `Home`, and `End`; returns `null` for any other key or an empty group.
 */
export function rovingIndex(count, currentIndex, key) {
  if (!Number.isInteger(count) || count <= 0) return null;
  const at = Number.isInteger(currentIndex) && currentIndex >= 0 && currentIndex < count ? currentIndex : 0;
  switch (key) {
    case 'ArrowLeft':
      return (at - 1 + count) % count;
    case 'ArrowRight':
      return (at + 1) % count;
    case 'Home':
      return 0;
    case 'End':
      return count - 1;
    default:
      return null;
  }
}

/**
 * Sets `tabIndex = 0` on the active item (or first item if `activeIndex` is out of range) and `-1` on all siblings.
 * Returns the resolved active index, or `-1` when `items` is empty.
 */
export function applyRovingTabIndex(items, activeIndex = 0) {
  const list = [...items];
  if (list.length === 0) return -1;
  const idx = Number.isInteger(activeIndex) && activeIndex >= 0 && activeIndex < list.length ? activeIndex : 0;
  list.forEach((el, i) => {
    el.tabIndex = i === idx ? 0 : -1;
  });
  return idx;
}

/**
 * Moves roving `tabIndex` and keyboard focus within `items` from `currentEl` on `ArrowLeft`, `ArrowRight`, `Home`,
 * or `End`. Returns `true` when the key was handled.
 */
export function moveRovingFocus(items, currentEl, key) {
  const list = [...items];
  const at = list.indexOf(currentEl);
  if (at === -1) return false;
  const next = rovingIndex(list.length, at, key);
  if (next === null) return false;
  applyRovingTabIndex(list, next);
  list[next]?.focus?.();
  return true;
}

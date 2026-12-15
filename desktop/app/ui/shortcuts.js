// Single-key player shortcuts preference and gating (`main.js`). Keeps character-key shortcuts (`f`, `m`, `c`, `i`, `o`)
// optional (WCAG 2.2 SC 2.1.4 / G217) while leaving modified shortcuts (`Ctrl+B`, `Ctrl+E`, `Ctrl+Arrow*`) and
// non-character keys (`Escape`, `Enter`, `Space`, arrow keys) active.

export const DEFAULT_APPEARANCE = Object.freeze({
  theme: 'system',
  motion: 'system',
  shortcuts: 'on',
});

const SINGLE_KEY_SHORTCUTS = new Set(['f', 'm', 'c', 'i', 'o']);

/** Normalizes the single-key shortcuts preference to `'on'` or `'off'`, defaulting to `'on'`. */
export function normalizeShortcuts(value) {
  return value === 'off' ? 'off' : 'on';
}

/** Parses stored `chaya.appearance` JSON with defaults and malformed-input fallback. */
export function parseAppearance(raw) {
  if (typeof raw !== 'string' || !raw.trim()) return { ...DEFAULT_APPEARANCE };
  try {
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { ...DEFAULT_APPEARANCE };
    }
    return {
      ...DEFAULT_APPEARANCE,
      ...parsed,
      shortcuts: normalizeShortcuts(parsed.shortcuts),
    };
  } catch {
    return { ...DEFAULT_APPEARANCE };
  }
}

/**
 * Returns true when `event` is an unmodified single-character player shortcut (`f`, `m`, `c`, `i`, `o`) and
 * single-key shortcuts are enabled.
 */
export function allowSingleKeyShortcut(event, shortcuts) {
  if (normalizeShortcuts(shortcuts) !== 'on') return false;
  if (!event || event.ctrlKey || event.altKey || event.metaKey) return false;
  const key = typeof event.key === 'string' ? event.key.toLowerCase() : '';
  return SINGLE_KEY_SHORTCUTS.has(key);
}

/** Labels and tooltips for player controls whose single-key hints appear only when single-key shortcuts are on. */
export function playerShortcutLabels(shortcuts, muted = false) {
  const on = normalizeShortcuts(shortcuts) === 'on';
  const mute = muted ? (on ? 'Sound on (M)' : 'Sound on') : (on ? 'Mute (M)' : 'Mute');
  const cc = on ? 'Subtitles on the picture (C)' : 'Subtitles on the picture';
  const full = on ? 'Full window (F)' : 'Full window';
  return {
    mute: { label: mute, title: mute },
    // Its name starts with the CC it shows (#184), so speaking what is on the button reaches it.
    cc: { label: `CC: ${cc}`, title: cc },
    full: { label: full, title: full },
    cutStart: {
      label: on ? 'Clip start (I)' : 'Clip start',
      title: on ? 'Clip start: drag, or press I at the playhead' : 'Clip start: drag',
    },
    cutEnd: {
      label: on ? 'Clip end (O)' : 'Clip end',
      title: on ? 'Clip end: drag, or press O at the playhead' : 'Clip end: drag',
    },
  };
}

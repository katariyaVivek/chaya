// Pure helpers for the Windows browser bar live pill and docked Live clip side sheet.
// Kept dependency-free so node --test can verify every duration, label, and preset state without a window.

/** Default one-press clip length in seconds (2 minutes). */
export const DEFAULT_CLIP_SECONDS = 120;

/**
 * Formats a duration in seconds for human-readable labels ("48 seconds", "2 minutes", "3 min 12 s", "1 hr 1 min").
 * @param {number} seconds
 * @returns {string}
 */
export function formatDuration(seconds) {
  const total = Math.max(0, Math.round(Number(seconds) || 0));
  if (total < 60) {
    return `${total} ${total === 1 ? 'second' : 'seconds'}`;
  }
  const hours = Math.floor(total / 3600);
  const mins = Math.floor((total % 3600) / 60);
  const secs = total % 60;
  if (hours > 0) {
    return mins > 0 ? `${hours} hr ${mins} min` : `${hours} ${hours === 1 ? 'hour' : 'hours'}`;
  }
  if (secs === 0) {
    return `${mins} ${mins === 1 ? 'minute' : 'minutes'}`;
  }
  return `${mins} min ${secs} s`;
}

/**
 * Formats a duration in seconds as a tabular clock ("00:30", "02:00", "03:12", "1:01:05").
 * @param {number} seconds
 * @returns {string}
 */
export function formatClock(seconds) {
  const total = Math.max(0, Math.round(Number(seconds) || 0));
  const hours = Math.floor(total / 3600);
  const mins = Math.floor((total % 3600) / 60);
  const secs = total % 60;
  const pad = (n) => String(n).padStart(2, '0');
  if (hours > 0) return `${hours}:${pad(mins)}:${pad(secs)}`;
  return `${pad(mins)}:${pad(secs)}`;
}

/**
 * Label for the one-press browser bar pill: "Save the last 2 minutes" when at least 2 minutes are available,
 * otherwise "Save the last <duration>" (e.g. "Save the last 48 seconds") so Chaya never promises more than the
 * stream retains.
 * @param {number} availableSecs
 * @returns {string}
 */
export function primaryPillLabel(availableSecs) {
  const avail = Math.max(0, Math.floor(Number(availableSecs) || 0));
  if (avail >= DEFAULT_CLIP_SECONDS) {
    return 'Save the last 2 minutes';
  }
  return `Save the last ${formatDuration(avail)}`;
}

/**
 * Seconds to request on a one-press save: 120 when at least 2 minutes are available, else null (all available).
 * @param {number} availableSecs
 * @returns {number | null}
 */
export function primaryClipSeconds(availableSecs) {
  const avail = Math.max(0, Math.floor(Number(availableSecs) || 0));
  return avail >= DEFAULT_CLIP_SECONDS ? DEFAULT_CLIP_SECONDS : null;
}

/**
 * Computes the three side-sheet clip presets from the exact available past seconds in the playlist.
 * Any preset longer than `availableSecs` is disabled so Chaya never promises more than the stream holds.
 * @param {number} availableSecs
 * @returns {{ id: string, label: string, clock: string, seconds: number | null, disabled: boolean, primary: boolean }[]}
 */
export function clipPresets(availableSecs) {
  const avail = Math.max(0, Math.floor(Number(availableSecs) || 0));
  const has30 = avail >= 30;
  const has120 = avail >= DEFAULT_CLIP_SECONDS;
  return [
    {
      id: '30s',
      label: 'Last 30 seconds',
      clock: formatClock(30),
      seconds: 30,
      disabled: !has30,
      primary: false,
    },
    {
      id: '2m',
      label: 'Last 2 minutes',
      clock: formatClock(DEFAULT_CLIP_SECONDS),
      seconds: DEFAULT_CLIP_SECONDS,
      disabled: !has120,
      primary: has120,
    },
    {
      id: 'all',
      label: `All available (${formatDuration(avail)})`,
      clock: formatClock(avail),
      seconds: null,
      disabled: avail <= 0,
      primary: !has120 && avail > 0,
    },
  ];
}

/**
 * Human-readable completion message after saving a live clip, always stating the actual duration saved.
 * @param {{ actualSecs: number, segmentsMissed?: number }} result
 * @returns {string}
 */
export function savedClipMessage(result) {
  const dur = formatDuration(result?.actualSecs ?? 0);
  if ((result?.segmentsMissed ?? 0) > 0) {
    return `Saved ${dur} to Library (older pieces had already rolled off).`;
  }
  return `Saved ${dur} to Library.`;
}

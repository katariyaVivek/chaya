// Pure formatting and preset state helpers for live HLS clipping (ui/live.js).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  formatDuration,
  formatClock,
  primaryPillLabel,
  primaryClipSeconds,
  clipPresets,
  savedClipMessage,
} from '../ui/live.js';

test('formatDuration formats seconds, whole minutes, mixed minutes+seconds, and hours cleanly', () => {
  assert.equal(formatDuration(0), '0 seconds');
  assert.equal(formatDuration(1), '1 second');
  assert.equal(formatDuration(48), '48 seconds');
  assert.equal(formatDuration(60), '1 minute');
  assert.equal(formatDuration(120), '2 minutes');
  assert.equal(formatDuration(192), '3 min 12 s');
  assert.equal(formatDuration(3665), '1 hr 1 min');
});

test('formatClock formats tabular mm:ss and h:mm:ss strings', () => {
  assert.equal(formatClock(30), '00:30');
  assert.equal(formatClock(120), '02:00');
  assert.equal(formatClock(192), '03:12');
  assert.equal(formatClock(3665), '1:01:05');
});

test('primaryPillLabel and primaryClipSeconds reflect one-press 2 min default or shorter available window', () => {
  assert.equal(primaryPillLabel(192), 'Save the last 2 minutes');
  assert.equal(primaryClipSeconds(192), 120);

  assert.equal(primaryPillLabel(120), 'Save the last 2 minutes');
  assert.equal(primaryClipSeconds(120), 120);

  assert.equal(primaryPillLabel(48), 'Save the last 48 seconds');
  assert.equal(primaryClipSeconds(48), null);

  assert.equal(primaryPillLabel(75), 'Save the last 1 min 15 s');
  assert.equal(primaryClipSeconds(75), null);
});

test('clipPresets disables any preset longer than the stream retains and never promises more', () => {
  const full = clipPresets(192);
  assert.equal(full.length, 3);
  assert.deepEqual(
    full.map((p) => ({ id: p.id, disabled: p.disabled, primary: p.primary, clock: p.clock })),
    [
      { id: '30s', disabled: false, primary: false, clock: '00:30' },
      { id: '2m', disabled: false, primary: true, clock: '02:00' },
      { id: 'all', disabled: false, primary: false, clock: '03:12' },
    ],
  );
  assert.equal(full[2].label, 'All available (3 min 12 s)');

  const short45 = clipPresets(45);
  assert.equal(short45[0].disabled, false, '30s enabled when 45s available');
  assert.equal(short45[1].disabled, true, '2 min disabled when only 45s available');
  assert.equal(short45[2].disabled, false, 'All available enabled');
  assert.equal(short45[2].primary, true, 'All available becomes primary when < 2 min');
  assert.equal(short45[2].label, 'All available (45 seconds)');

  const veryShort18 = clipPresets(18);
  assert.equal(veryShort18[0].disabled, true, '30s disabled when only 18s available');
  assert.equal(veryShort18[1].disabled, true, '2 min disabled when only 18s available');
  assert.equal(veryShort18[2].disabled, false, 'All available still enabled');
  assert.equal(veryShort18[2].primary, true);
});

test('savedClipMessage states actual saved length and notes when older pieces had already rolled off', () => {
  assert.equal(
    savedClipMessage({ actualSecs: 120, segmentsMissed: 0 }),
    'Saved 2 minutes to Library.',
  );
  assert.equal(
    savedClipMessage({ actualSecs: 42, segmentsMissed: 2 }),
    'Saved 42 seconds to Library (older pieces had already rolled off).',
  );
});

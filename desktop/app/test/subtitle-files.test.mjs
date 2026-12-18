// Deleting one language's subtitles (ui/subtitle-files.js). Run with: node --test test/subtitle-files.test.mjs, in
// desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { deleteWords } from '../ui/subtitle-files.js';

const names = { es: 'Spanish', en: 'English', fr: 'French' };
const name = (code) => (code ? names[code] ?? code : 'Subtitles');

test('deleting the Spanish says the English stays', () => {
  const words = deleteWords('es', ['en'], name);
  assert.equal(words.button, 'Delete Spanish subtitles');
  assert.equal(
    words.ask,
    'Delete the Spanish subtitles file next to the video? English stays, so pick it to show. Translations made from it are kept.',
  );
});

test('it says when nothing is left, and lists several that stay', () => {
  assert.match(deleteWords('es', [], name).ask, /The video will have no subtitles; you can make new ones\./);
  assert.match(deleteWords('es', ['en', 'fr', 'de'], name).ask, /English, French and de stay, so pick one to show\./);
  const unnamed = deleteWords(null, ['en'], name);
  assert.equal(unnamed.button, 'Delete these subtitles', 'a file that names no language');
  assert.match(unnamed.ask, /^Delete the subtitles file next to the video\? English stays/);
});

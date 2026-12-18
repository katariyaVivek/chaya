// The window's export rules (ui/export.js): what the Export dialog offers first, its choices kept consistent, the
// options the app is asked with, and the words for how an export went.
// Run with: node --test test/export.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  firstChoice,
  changed,
  toggledSrt,
  clipIds,
  optionsOf,
  keptOf,
  contractStyle,
  exportLabel,
  whereNote,
  sampleWords,
  encoderWords,
  progressWords,
  noticeOf,
  savedWith,
  baseName,
  keyOf,
  isRunning,
  gifTooLong,
  fileCount,
  looksFor,
  wordLooksNote,
  lookWords,
  accentOf,
  LOOKS,
  WORD_LOOKS,
  LOOK_NAMES,
  isProject,
} from '../ui/export.js';

const clips = [
  { id: 1, name: 'Counting the walk', start: 5000, end: 20000 },
  { id: 2, name: 'Into the park', start: 1000, end: 8000 },
  { id: 3, name: 'The end of the walk', start: 25000, end: 29000 },
];
const styles = {
  en: { color: 'yellow', size: 'L', font: 'Serif' },
  fr: { color: 'white', size: 'M', font: 'Sans' },
  '': { color: 'pink', size: 'XL', font: 'Mono' },
};
const styleOf = (key) => styles[key] ?? { color: 'white', size: 'M', font: 'Sans' };

test('with a clip chosen on the timeline, the dialog offers that clip; with none, all of them', () => {
  assert.equal(firstChoice({ clips, cut: 2 }).which, 'chosen');
  assert.equal(firstChoice({ clips, cut: null }).which, 'all');
  assert.equal(firstChoice({ clips, cut: 9 }).which, 'all', 'a clip since removed');
  assert.deepEqual(clipIds({ which: 'chosen' }, clips, 2), [2]);
  assert.deepEqual(clipIds({ which: 'all' }, clips, 2), [1, 2, 3]);
  assert.deepEqual(clipIds({ which: 'chosen' }, clips, 9), [1, 2, 3], 'nothing left chosen: all');
});

test('the subtitles offered first are those the player shows', () => {
  const one = firstChoice({ clips, tracks: ['en', 'fr'], shown: 'en' });
  assert.equal(one.subtitles, 'one');
  assert.equal(one.first, 'en');
  assert.equal(one.second, 'fr', 'ready for Two languages');

  const two = firstChoice({ clips, tracks: ['en', 'fr'], shown: 'fr', second: 'en', top: 'second' });
  assert.deepEqual([two.subtitles, two.first, two.second, two.secondOnTop], ['two', 'fr', 'en', true]);
  assert.equal(firstChoice({ clips, tracks: ['en', 'fr'], shown: 'fr', second: 'en', top: 'first' }).secondOnTop, false);

  assert.equal(firstChoice({ clips, tracks: ['en'], shown: 'en', captions: false }).subtitles, 'none', 'the line hidden');
  assert.equal(firstChoice({ clips, tracks: [], shown: null }).subtitles, 'none', 'a video without subtitles');
  assert.equal(firstChoice({ clips, tracks: ['en'], shown: 'en', kept: { subtitles: 'none' } }).subtitles, 'none', 'None, chosen last time');
  assert.equal(firstChoice({ clips, tracks: ['en'], shown: 'en', kept: { subtitles: 'some' } }).subtitles, 'one');
});

test('the save, look and quality chosen last time come back; anything else is the default', () => {
  const kept = { saveAs: 'srt', look: 'large', quality: 'p720' };
  const choice = firstChoice({ clips, tracks: ['en'], shown: 'en', kept });
  assert.deepEqual([choice.saveAs, choice.look, choice.quality], ['srt', 'large', 'p720']);
  const plain = firstChoice({ clips, tracks: ['en'], shown: 'en', kept: { look: 'neon', quality: '4k' } });
  assert.deepEqual([plain.saveAs, plain.look, plain.quality], ['video', 'outline', 'p1080']);
  assert.equal(firstChoice({ clips, tracks: [], kept }).saveAs, 'video', 'no subtitles to save as SRT');
  assert.deepEqual(keptOf({ ...choice, subtitles: 'two' }), {
    saveAs: 'srt',
    editor: 'fcpxml',
    subtitles: 'some',
    look: 'large',
    quality: 'p720',
    fit: null,
    even: false,
    together: false,
  });
});

test('a size to fit and even loudness go with a video, and are remembered', () => {
  const choice = firstChoice({ clips, tracks: ['en'], shown: 'en', kept: { fit: 25, even: true } });
  assert.deepEqual([choice.fit, choice.even], [25, true]);
  assert.deepEqual([optionsOf(choice, styleOf).fit, optionsOf(choice, styleOf).evenLoudness], [25, true]);
  assert.equal(firstChoice({ clips, kept: { fit: 13 } }).fit, null, 'only the sizes offered');
  const gif = changed(choice, { saveAs: 'gif' }, ['en']);
  assert.deepEqual([optionsOf(gif, styleOf).fit, optionsOf(gif, styleOf).evenLoudness], [null, false], 'a GIF has neither');
  assert.deepEqual([keptOf(choice).fit, keptOf(choice).even], [25, true]);
});

test('a GIF keeps its subtitles, says so, and is refused for a clip longer than a minute', () => {
  const choice = changed(firstChoice({ clips, tracks: ['en'], shown: 'en' }), { saveAs: 'gif' }, ['en']);
  assert.equal(optionsOf(choice, styleOf).subtitles[0].language, 'en');
  assert.equal(exportLabel(choice, 1), 'Export GIF');
  assert.equal(exportLabel(choice, 3), 'Export 3 GIFs');
  assert.match(whereNote(choice, 'A walk', 'Into the park'), /“A walk - Into the park\.gif”/);
  assert.equal(firstChoice({ clips, tracks: [], kept: { saveAs: 'gif' } }).saveAs, 'gif', 'no subtitles needed');
  assert.equal(gifTooLong(clips), null);
  assert.match(gifTooLong([{ name: 'Whole talk', start: 0, end: 61_000 }]), /Whole talk/);
  assert.equal(encoderWords('gif'), 'GIF');
});

test('two languages as subtitle files go in one file when asked, both named', () => {
  let choice = firstChoice({ clips, tracks: ['en', 'fr'], shown: 'en', second: 'fr', kept: { saveAs: 'srt' } });
  assert.deepEqual(choice.srt, ['en', 'fr']);
  assert.equal(exportLabel(choice, 2), 'Export 4 subtitle files');
  choice = changed(choice, { together: true }, ['en', 'fr']);
  assert.equal(optionsOf(choice, styleOf).together, true);
  assert.equal(exportLabel(choice, 2), 'Export 2 subtitle files', 'one for each clip');
  assert.match(whereNote(choice, 'A walk', 'Into the park'), /“A walk - Into the park \(en \+ fr\)\.srt”/);
  choice = toggledSrt(choice, 'fr', ['en', 'fr']);
  assert.equal(optionsOf(choice, styleOf).together, false, 'one language is one file anyway');
});

test('SRT offers the languages shown, and keeps one at least', () => {
  const tracks = ['en', 'fr', 'de'];
  let choice = firstChoice({ clips, tracks, shown: 'fr', second: 'en' });
  assert.deepEqual(choice.srt, ['fr', 'en']);
  choice = toggledSrt(choice, 'de', tracks);
  assert.deepEqual(choice.srt, ['en', 'fr', 'de'], 'in the video’s order');
  choice = toggledSrt(toggledSrt(choice, 'en', tracks), 'fr', tracks);
  assert.deepEqual(choice.srt, ['de']);
  assert.deepEqual(toggledSrt(choice, 'de', tracks).srt, ['de'], 'the last one stays');
  assert.deepEqual(firstChoice({ clips, tracks, shown: null }).srt, ['en'], 'none shown: the first');
});

test('choosing languages keeps two different ones, and Two languages needs two', () => {
  const tracks = ['en', 'fr', 'de'];
  let choice = firstChoice({ clips, tracks, shown: 'en', second: 'fr' });
  choice = changed(choice, { first: 'fr' }, tracks);
  assert.deepEqual([choice.first, choice.second], ['fr', 'en'], 'the main one taken from the second: they swap');
  choice = changed(choice, { second: 'de' }, tracks);
  assert.deepEqual([choice.first, choice.second], ['fr', 'de']);
  choice = changed(choice, { second: 'fr' }, tracks);
  assert.notEqual(choice.second, choice.first);
  const single = firstChoice({ clips, tracks: ['en'], shown: 'en' });
  assert.equal(changed(single, { subtitles: 'two' }, ['en']).subtitles, 'one');
});

test('the options for a video name its languages and their styles as the app takes them', () => {
  const tracks = ['en', 'fr'];
  let choice = firstChoice({ clips, tracks, shown: 'en', second: 'fr', top: 'second', kept: { look: 'boxed', quality: 'original' } });
  assert.deepEqual(optionsOf(choice, styleOf), {
    saveAs: 'video',
    quality: 'original',
    look: 'boxed',
    subtitles: [
      { language: 'en', style: { color: 'yellow', font: 'serif', size: 'L' } },
      { language: 'fr', style: { color: 'white', font: 'sans', size: 'M' } },
    ],
    secondOnTop: true,
    fit: null,
    evenLoudness: false,
    together: false,
  });
  choice = changed(choice, { subtitles: 'one' }, tracks);
  assert.deepEqual(optionsOf(choice, styleOf).subtitles.map((s) => s.language), ['en']);
  assert.equal(optionsOf(choice, styleOf).secondOnTop, false, 'one language has no top');
  choice = changed(choice, { subtitles: 'none' }, tracks);
  assert.deepEqual(optionsOf(choice, styleOf).subtitles, []);
});

test('a track without a language goes as an empty one, and SRT asks for each language chosen', () => {
  const tracks = ['', 'fr'];
  let choice = firstChoice({ clips, tracks, shown: '' });
  assert.deepEqual(optionsOf(choice, styleOf).subtitles, [{ language: '', style: { color: 'pink', font: 'mono', size: 'XL' } }]);
  choice = toggledSrt(changed(choice, { saveAs: 'srt' }, tracks), 'fr', tracks);
  const options = optionsOf(choice, styleOf);
  assert.equal(options.saveAs, 'srt');
  assert.deepEqual(options.subtitles.map((s) => s.language), ['', 'fr']);
  assert.equal(options.secondOnTop, false);
  assert.equal(keyOf({ language: null }), '');
  assert.equal(keyOf({ language: 'de' }), 'de');
});

test('a style the app does not know becomes the default', () => {
  assert.deepEqual(contractStyle({ color: 'purple', font: 'Comic', size: 'XXL' }), { color: 'white', font: 'sans', size: 'M' });
  assert.deepEqual(contractStyle({ color: 'cyan', font: 'Display', size: 'S' }), { color: 'cyan', font: 'display', size: 'S' });
  assert.deepEqual(contractStyle(), { color: 'white', font: 'sans', size: 'M' });
});

test('the Export button and the note say what will be made and where', () => {
  const video = { saveAs: 'video', srt: ['en'] };
  assert.equal(exportLabel(video, 1), 'Export clip');
  assert.equal(exportLabel(video, 3), 'Export 3 clips');
  assert.equal(exportLabel({ saveAs: 'srt', srt: ['en', 'fr'] }, 3), 'Export 6 subtitle files');
  assert.equal(exportLabel({ saveAs: 'srt', srt: ['en'] }, 1), 'Export 1 subtitle file');
  assert.equal(whereNote(video, 'A walk in the park', 'Counting the walk'),
    'Saved next to the video, named for the video and the clip: “A walk in the park - Counting the walk.mp4”.');
  assert.match(whereNote({ saveAs: 'srt', srt: ['en'] }, 'A walk', 'Counting'), /“A walk - Counting\.en\.srt”/);
  assert.match(whereNote({ saveAs: 'srt', srt: [''] }, 'A walk', 'Counting'), /“A walk - Counting\.srt”/);
});

test('a look’s small picture shows the first few words of a line', () => {
  assert.equal(sampleWords('This is a walk in the park.'), 'This is a');
  assert.equal(sampleWords('Chaya draws these lines itself,'), 'Chaya draws these');
  assert.equal(sampleWords('Extraordinarily long words here'), 'Extraordinarily');
  assert.equal(sampleWords('  '), 'Subtitles here');
  assert.equal(sampleWords('Well, then'), 'Well, then');
  assert.equal(sampleWords('Hello,'), 'Hello');
});

test('how a job is going, and the notice it gives when it ends', () => {
  const job = { job: 4, id: 1, clip: 2, name: 'Into the park', saveAs: 'video', state: 'exporting', percent: 41.7, path: null, encoder: null, message: null };
  assert.equal(progressWords(job), '41%');
  assert.equal(progressWords({ ...job, state: 'waiting' }), 'Waiting');
  assert.ok(isRunning(job) && isRunning({ ...job, state: 'waiting' }));
  assert.ok(!isRunning({ ...job, state: 'done' }) && !isRunning({ ...job, state: 'stopped' }));
  assert.equal(noticeOf(job), null);
  assert.equal(noticeOf({ ...job, state: 'stopped' }), null, 'stopped by the person: nothing to say');

  const done = { ...job, state: 'done', percent: 100, path: 'C:\\Users\\me\\Downloads\\A walk - Into the park.mp4', encoder: 'graphicsCard' };
  assert.deepEqual(noticeOf(done), { text: 'Saved “Into the park”', detail: 'H.264 on the graphics card', action: 'Show in folder', failed: false });
  assert.equal(noticeOf({ ...done, encoder: 'windows' }).detail, 'H.264 (Windows)');
  assert.equal(noticeOf({ ...done, encoder: 'mpeg4' }).detail, 'MPEG-4, as Windows has no H.264 encoder');
  assert.equal(noticeOf({ ...done, saveAs: 'srt', encoder: null, path: '/home/me/Downloads/A walk - Into the park.en.srt' }).detail,
    'A walk - Into the park.en.srt');

  const failed = { ...job, state: 'failed', message: 'The disk is full.' };
  assert.deepEqual(noticeOf(failed), { text: 'Couldn\'t export “Into the park”: The disk is full.', detail: '', action: 'Retry', failed: true });
  assert.match(noticeOf({ ...failed, message: null }).text, /: something went wrong\.$/);
  assert.equal(encoderWords(null), null);
  assert.equal(baseName('C:\\a\\b.mp4'), 'b.mp4');
});

test('an editor project is one file for all the clips chosen, with the subtitles as titles and nothing to encode', () => {
  const tracks = ['en', 'fr'];
  const base = firstChoice({ clips, cut: null, tracks, shown: 'en', second: 'fr', kept: { saveAs: 'fcpxml', fit: 25, even: true } });
  assert.equal(base.saveAs, 'fcpxml', 'remembered from last time');
  assert.equal(base.subtitles, 'two');
  assert.equal(fileCount(base, 3), 1);
  assert.equal(exportLabel(base, 3), 'Export project of 3 clips');
  assert.equal(exportLabel(base, 1), 'Export project');

  // The subtitles shown go as the titles, both languages with their styles; a size or loudness chosen for a video
  // means nothing to a project, and is not sent.
  const options = optionsOf(base, styleOf);
  assert.equal(options.saveAs, 'fcpxml');
  assert.deepEqual(
    options.subtitles.map((s) => s.language),
    ['en', 'fr'],
  );
  assert.deepEqual(options.subtitles[0].style, { color: 'yellow', font: 'serif', size: 'L' });
  assert.equal(options.fit, null);
  assert.equal(options.evenLoudness, false);
  assert.equal(options.together, false);
  assert.deepEqual(optionsOf(changed(base, { subtitles: 'none' }, tracks), styleOf).subtitles, []);

  // Without subtitles a project is still offered.
  const bare = firstChoice({ clips, tracks: [], kept: { saveAs: 'fcpxml' } });
  assert.equal(bare.saveAs, 'fcpxml');
  assert.deepEqual(optionsOf(bare, styleOf).subtitles, []);

  // The note names the file, the programs it is for and the one it is not, and that the video must stay with it.
  assert.equal(
    whereNote(base, 'A walk', 'Counting the walk', 3),
    'Saved next to the video for Final Cut Pro or DaVinci Resolve: “A walk - Clips.fcpxml”. It uses the video where it is, so keep the two together.',
  );
  assert.match(whereNote(base, 'A walk', 'Counting the walk', 1), /“A walk - Counting the walk\.fcpxml”/);
  assert.equal(keptOf(base).saveAs, 'fcpxml');

  // When it is saved, the notice names the file, as for subtitle files.
  const done = { job: 4, state: 'done', saveAs: 'fcpxml', name: '3 clips', path: 'C:\\Videos\\A walk - Clips.fcpxml', encoder: null };
  assert.deepEqual(noticeOf(done), { text: 'Saved “3 clips”', detail: 'A walk - Clips.fcpxml', action: 'Show in folder', failed: false });
});

test('the word looks are offered for the subtitles Chaya made, and say why when they are not', () => {
  const tracks = ['en', 'fr'];
  // Chaya made the English: all seven looks, a word look remembered from last time comes back.
  const made = firstChoice({ clips, tracks, shown: 'en', words: 'en', kept: { look: 'karaoke' } });
  assert.deepEqual(looksFor(made), [...LOOKS, ...WORD_LOOKS]);
  assert.equal(made.look, 'karaoke');
  assert.equal(wordLooksNote(made), null);
  assert.equal(optionsOf(made, styleOf).look, 'karaoke');
  // French as the main language: not the one with words. The look falls back to Outline, and the note says why.
  const french = changed(made, { first: 'fr' }, tracks);
  assert.deepEqual(looksFor(french), LOOKS);
  assert.equal(french.look, 'outline');
  assert.equal(wordLooksNote(french), 'Words light up only for the subtitles Chaya made: choose them as the main language.');
  // A site's subtitles only.
  const site = firstChoice({ clips, tracks, shown: 'en', kept: { look: 'pop' } });
  assert.equal(site.look, 'outline');
  assert.equal(wordLooksNote(site), 'Words light up only for subtitles Chaya made: Make subtitles first.');
  // No subtitles drawn: nothing to say.
  assert.equal(wordLooksNote(changed(site, { subtitles: 'none' }, tracks)), null);
  for (const look of WORD_LOOKS) assert.ok(LOOK_NAMES[look], look);
});

test('a word look’s small picture lights the word being said, in the accent the app draws', () => {
  assert.deepEqual(
    lookWords('highlight', 'We walked to').map((w) => w.lit),
    [false, true, false],
  );
  assert.deepEqual(
    lookWords('karaoke', 'We walked to').map((w) => w.lit),
    [true, false, false],
  );
  assert.deepEqual(lookWords('oneAtATime', 'We walked to'), [
    { word: 'We', lit: true },
    { word: 'walked', lit: false },
  ]);
  assert.deepEqual(
    lookWords('outline', 'We walked').map((w) => w.lit),
    [false, false],
  );
  // The same pairs as core::export::Color::accent.
  assert.equal(accentOf('white'), 'yellow');
  for (const color of ['yellow', 'cyan', 'green', 'pink']) assert.equal(accentOf(color), 'white');
});

test('an editor project for Premiere Pro is the same cuts, with the subtitles as captions beside it', () => {
  const tracks = ['en', 'fr'];
  const premiere = firstChoice({ clips, tracks, shown: 'en', kept: { saveAs: 'xmeml' } });
  assert.equal(premiere.saveAs, 'xmeml');
  assert.equal(premiere.editor, 'xmeml', 'the editor is remembered with it');
  assert.ok(isProject(premiere));
  assert.equal(fileCount(premiere, 3), 1);
  assert.equal(exportLabel(premiere, 3), 'Export project of 3 clips');
  const options = optionsOf(premiere, styleOf);
  assert.equal(options.saveAs, 'xmeml');
  assert.deepEqual(
    options.subtitles.map((s) => s.language),
    ['en'],
  );
  assert.equal(
    whereNote(premiere, 'A walk', 'One', 3),
    'Saved next to the video for Premiere Pro: “A walk - Clips.xml”, with the subtitles as “A walk - Clips.srt” to import as captions. It uses the video where it is, so keep them together.',
  );
  assert.equal(
    whereNote(changed(premiere, { subtitles: 'none' }, tracks), 'A walk', 'One', 1),
    'Saved next to the video for Premiere Pro: “A walk - One.xml”. It uses the video where it is, so keep them together.',
  );
  // A video chosen after keeps Premiere as the editor for next time.
  const video = changed(premiere, { saveAs: 'video' }, tracks);
  assert.deepEqual([keptOf(video).saveAs, keptOf(video).editor], ['video', 'xmeml']);
  assert.equal(firstChoice({ clips, tracks, kept: keptOf(video) }).editor, 'xmeml');
  // With nothing kept, a project is for Final Cut Pro or Resolve.
  assert.equal(firstChoice({ clips, tracks }).editor, 'fcpxml');
  const done = { job: 5, state: 'done', saveAs: 'xmeml', name: '3 clips', path: '/v/A walk - Clips.xml', encoder: null };
  assert.equal(noticeOf(done).detail, 'A walk - Clips.xml');
});

test('exports saved one after another share one notice, naming the newest, so they do not stack over the transcript', () => {
  const done = { job: 7, id: 1, clip: 3, name: 'Under the trees', saveAs: 'video', state: 'done', percent: 100, path: 'C:\\Users\\me\\Downloads\\A walk - Under the trees.mp4', encoder: 'windows', message: null };
  const notice = noticeOf(done);
  assert.deepEqual(savedWith(notice, 0), notice, 'the first export saved: its own notice, as before');
  assert.deepEqual(savedWith(notice, 3), { ...notice, text: 'Saved “Under the trees” and 3 more' });
  assert.equal(savedWith(notice, 3).action, 'Show in folder', 'its folder is the newest export\'s, where the others are too');
});

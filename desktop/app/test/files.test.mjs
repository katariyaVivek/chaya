// The window's search for files on the internet (ui/files.js): what is offered as a search, and how the places'
// answers become one list. Run with: node --test test/files.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { again, answered, begin, detailOf, filesOf, lookingWords, looksLikeWords, placesIn, PLACES, problems, summary } from '../ui/files.js';

const file = (name, score, more = {}) => ({ name, url: `https://files.example/${name}`, score, link: false, host: 'files.example', kind: 'other', ...more });
const everyPlace = (run, answer) => PLACES.reduce((now, [place]) => answered(now, place, answer), run);

test('words and file names are offered; links, sites and accounts are not', () => {
  for (const words of ['moon landing', 'metropolis', 'ubuntu.iso', 'annual report 3.1', ' नमस्ते ']) assert.ok(looksLikeWords(words), words);
  for (const other of ['', '  ', 'example.com', 'https://example.com/a b', 'example.com/file.pdf', '@someone']) assert.ok(!looksLikeWords(other), other);
});

test('a search is numbered after the last, and after any from before the window was loaded again', () => {
  assert.equal(begin(' moon ', null, 0, 1000).number, 1000);
  assert.equal(begin('moon', null, 1000, 1000).number, 1001);
  assert.equal(begin(' moon ', null).words, 'moon');
  assert.deepEqual(placesIn(begin('moon', null), 'looking'), ['odcrawler', 'archive', 'eyedex', 'sites']);
});

test('files show as they come, the closest names first, one that two places list once', () => {
  let run = answered(begin('moon', null), 'eyedex', { files: [file('moon.mp4', 100), file('moon 2.mp4', 80)] });
  assert.deepEqual(filesOf(run).map((f) => f.name), ['moon.mp4', 'moon 2.mp4']);
  run = answered(run, 'odcrawler', { files: [file('moon.mp4', 100), file('moons.mp4', 90)] });
  assert.deepEqual(filesOf(run).map((f) => [f.name, f.place]), [['moon.mp4', 'odcrawler'], ['moons.mp4', 'odcrawler'], ['moon 2.mp4', 'eyedex']]);
  assert.equal(lookingWords(run), 'Looking in Internet Archive and YouTube…');
  assert.equal(summary(run), '3 found, the closest names first');
});

test('the places still looking are named, and nothing found is said only once every place has answered', () => {
  const run = begin('moon', null);
  assert.equal(lookingWords(run), 'Looking in ODCrawler, Internet Archive, Eyedex and YouTube…');
  assert.equal(summary(run), null);
  assert.equal(summary(answered(run, 'archive', { files: [] })), null);
  const done = everyPlace(run, { files: [] });
  assert.equal(lookingWords(done), null);
  assert.equal(summary(done), 'Nothing found. Try fewer words, or another spelling.');
  assert.equal(summary(everyPlace(begin('moon', 'audio'), { files: [] })), 'Nothing found. Try fewer words, or Everything.');
});

test('a place without an answer says why, and Try again asks only those', () => {
  let run = everyPlace(begin('moon', null), { files: [file('moon.mp4', 100)] });
  run = answered(answered(run, 'eyedex', { problem: 'network' }), 'odcrawler', { problem: 'something new' });
  assert.deepEqual(problems(run), ['ODCrawler is not answering searches now.', 'Eyedex could not be reached.']);
  const next = again(run);
  assert.deepEqual(placesIn(next, 'looking'), ['odcrawler', 'eyedex']);
  assert.equal(filesOf(next).length, 1);
  assert.equal(next.number, run.number);
  assert.equal(summary(everyPlace(run, { problem: 'network' })), null, 'no answer is not "nothing found"');
});

test('a file says its size, where it is and who listed it; a video its length and channel', () => {
  const write = { size: (n) => `${n} B`, clock: (s) => `${s} s` };
  assert.equal(detailOf({ ...file('a.pdf', 90, { size: 12 }), place: 'eyedex' }, write), '12 B · files.example · Eyedex');
  assert.equal(detailOf({ ...file('a.pdf', 90, { host: 'archive.org', title: 'Moon papers' }), place: 'archive' }, write), 'Moon papers · Internet Archive');
  const video = { link: true, duration: 60, title: 'NASA' };
  assert.equal(detailOf({ ...file('Moon', 90, { ...video, host: 'www.youtube.com' }), place: 'sites' }, write), '60 s · NASA · YouTube');
  assert.equal(detailOf({ ...file('Moon', 90, { ...video, host: 'soundcloud.com' }), place: 'sites' }, write), '60 s · NASA · SoundCloud');
});

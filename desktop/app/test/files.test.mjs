// The window's search for files on the internet (ui/files.js): what is offered as a search, and how the places'
// answers become one list. Run with: node --test test/files.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  PLACES, again, answered, begin, dateLabel, detailOf, filesOf, knownAlready, lookingWords, looksLikeWords, offerDescription,
  placesFor, placesIn, problems, siteAddress, isPlugin, SUGGESTED, siteName, siteRefused, siteWords, summary,
} from '../ui/files.js';

const file = (name, score, more = {}) => ({ name, url: `https://files.example/${name}`, score, link: false, host: 'files.example', kind: 'other', ...more });
const everyPlace = (run, answer) => Object.keys(run.answers).reduce((now, place) => answered(now, place, answer), run);

test('words and file names are offered; links, sites and accounts are not', () => {
  for (const words of ['moon landing', 'metropolis', 'ubuntu.iso', 'annual report 3.1', ' नमस्ते ']) assert.ok(looksLikeWords(words), words);
  for (const other of ['', '  ', 'example.com', 'https://example.com/a b', 'example.com/file.pdf', '@someone']) assert.ok(!looksLikeWords(other), other);
});

test('a search is numbered after the last, and after any from before the window was loaded again', () => {
  assert.equal(begin(' moon ', {}, 0, 1000).number, 1000);
  assert.equal(begin('moon', {}, 1000, 1000).number, 1001);
  assert.equal(begin(' moon ').query.words, 'moon');
});

test('only the places that hold a kind are asked, and the person\'s sites when there are any', () => {
  const sites = ['https://a.example/'];
  assert.ok(!placesFor({}).includes('mine') && placesFor({ sites }).includes('mine'));
  assert.equal(placesFor({ sites }).length, 12);
  assert.deepEqual(placesFor({ sites, onlyMine: true }), ['mine']);
  assert.deepEqual(placesFor({ kind: 'document' }), ['odcrawler', 'archive', 'eyedex', 'arxiv', 'torrents']);
  assert.deepEqual(begin('moon', { newest: true, sites }).query, { words: 'moon', kind: null, newest: true, sites });
});

test('the newest come first when asked for, and undated ones last', () => {
  const files = [file('undated', 90), file('old', 90, { date: 100 }), file('close', 99, { date: 100 }), file('new', 70, { date: 900 })];
  const run = answered(begin('moon', { newest: true }), 'archive', { files });
  assert.deepEqual(filesOf(run).map((f) => f.name), ['new', 'close', 'old', 'undated']);
  assert.equal(summary(run), '4 found, the newest first');
});

test('files show as they come, the closest names first, one that two places list once', () => {
  let run = answered(begin('moon'), 'eyedex', { files: [file('moon.mp4', 100), file('moon 2.mp4', 80)] });
  assert.deepEqual(filesOf(run).map((f) => f.name), ['moon.mp4', 'moon 2.mp4']);
  run = answered(run, 'odcrawler', { files: [file('moon.mp4', 100), file('moons.mp4', 90)] });
  assert.deepEqual(filesOf(run).map((f) => [f.name, f.place]), [['moon.mp4', 'odcrawler'], ['moons.mp4', 'odcrawler'], ['moon 2.mp4', 'eyedex']]);
  assert.equal(lookingWords(run), 'Looking in 9 places…');
  assert.equal(summary(run), '3 found, the closest names first');
});

test('what is remembered of the person\'s sites shows while they are asked, and their full answer takes its place', () => {
  const start = begin('moon', { onlyMine: true, sites: ['https://a.example/'] });
  let run = knownAlready(start, [file('moon.mp4', 100), file('gone moon.mp4', 90)]);
  assert.deepEqual(filesOf(run).map((f) => [f.name, f.place]), [['moon.mp4', 'mine'], ['gone moon.mp4', 'mine']]);
  assert.equal(lookingWords(run), 'Looking in your sites…');
  assert.equal(summary(run), '2 found, the closest names first');
  run = answered(run, 'mine', { files: [file('moon.mp4', 100, { size: 5 })] });
  assert.deepEqual(filesOf(run).map((f) => [f.name, f.size]), [['moon.mp4', 5]]);
  assert.equal(lookingWords(run), null);

  assert.equal(knownAlready(run, [file('late.mp4', 100)]), run, 'told after the full answer');
  assert.equal(knownAlready(start, []), start, 'nothing remembered: still only looking');
  const failed = answered(start, 'mine', { problem: 'network' });
  assert.equal(knownAlready(failed, [file('late.mp4', 100)]), failed);
});

test('a torrent two places list shows once, as the one more people share', () => {
  const magnet = (url, seeds) => file('moon', 90, { url: `magnet:?${url}`, link: true, seeds });
  let run = answered(begin('moon', { sites: ['https://a.example/'] }), 'mine', { files: [magnet('dn=x&xt=urn:btih:AB12', 3), magnet('xt=urn:btih:cd', 1)] });
  run = answered(run, 'torrents', { files: [magnet('xt=urn:btih:ab12&dn=moon', 9), magnet('xt=urn:btih:cd&dn=y', null)] });
  assert.deepEqual(filesOf(run).map((f) => [f.place, f.seeds]), [['torrents', 9], ['mine', 1]]);
});

test('only a Python file on GitHub is a search plugin', () => {
  assert.ok(isPlugin(siteAddress('GitHub.com/a/b/blob/main/c.py')) && isPlugin('https://raw.githubusercontent.com/a/b/main/c.py'));
  for (const other of ['https://github.com/a/b', 'https://a.example/github.com/c.py', 'https://github.com.a.example/a/b/blob/main/c.py']) assert.ok(!isPlugin(other), other);
  assert.equal(siteWords({ count: 0, whole: true, plugin: true, problem: null }), 'Search plugin');
  assert.equal(siteName('https://github.com/a/b/blob/main/c.py'), 'c, by a');
  for (const [name, address] of Object.entries(SUGGESTED)) {
    assert.ok(isPlugin(address) && siteAddress(address) === address && /\/[0-9a-f]{40}\//.test(address), 'a fixed version');
    assert.equal(siteName(address), name);
  }
  assert.match(siteWords({ count: 0, whole: true, plugin: true, problem: 'not_a_plugin' }), /not a search plugin/);
});

test('the places still looking are named, and nothing found is said only once every place has answered', () => {
  const run = begin('moon');
  assert.equal(lookingWords(run), 'Looking in 11 places…');
  assert.equal(lookingWords(begin('moon', { onlyMine: true, sites: ['https://a.example/'] })), 'Looking in your sites…');
  const three = ['odcrawler', 'eyedex', 'torrents'].reduce((now, place) => answered(now, place, { files: [] }), begin('moon', { kind: 'picture' }));
  assert.equal(lookingWords(three), 'Looking in Internet Archive and NASA…');
  assert.equal(summary(run), null);
  assert.equal(summary(answered(run, 'archive', { files: [] })), null);
  const done = everyPlace(run, { files: [] });
  assert.equal(lookingWords(done), null);
  assert.equal(summary(done), 'Nothing found. Try fewer words, or another spelling.');
  assert.equal(summary(everyPlace(begin('moon', { kind: 'audio' }), { files: [] })), 'Nothing found. Try fewer words, or Everything.');
});

test('a place without an answer says why, and Try again asks only those', () => {
  let run = everyPlace(begin('moon'), { files: [file('moon.mp4', 100)] });
  run = answered(answered(run, 'eyedex', { problem: 'network' }), 'odcrawler', { problem: 'something new' });
  assert.deepEqual(problems(run), ['ODCrawler is not answering searches now.', 'Eyedex could not be reached.']);
  const next = again(run);
  assert.deepEqual(placesIn(next, 'looking'), ['odcrawler', 'eyedex']);
  const away = everyPlace(begin('moon', { sites: ['https://a.example/'] }), { problem: 'network' });
  assert.deepEqual(problems(away), ['12 places could not be reached.']);
  const two = answered(answered(everyPlace(away, { files: [] }), 'eyedex', { problem: 'rate_limited' }), 'nasa', { problem: 'rate_limited' });
  assert.deepEqual(problems(two), ['Eyedex and NASA are busy, try again in a few minutes.']);
  assert.deepEqual(problems(answered(two, 'eyedex', { files: [] })), ['NASA is busy, try again in a few minutes.']);
  assert.deepEqual(problems(answered(everyPlace(away, { files: [] }), 'mine', { problem: 'network' })), ['Your sites could not be reached.']);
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
  assert.equal(detailOf({ ...file('Ubuntu', 90, { link: true, host: '', size: 5, seeds: 1, date: 7 }), place: 'torrents' }, { ...write, date: (s) => `day ${s}` }), '5 B · 1 seed · day 7 · Torrents');
  assert.equal(detailOf({ ...file('Story', 90, { link: true, page: true, host: 'a.example' }), place: 'mine' }, write), 'a.example');
});

test('a date is a day while it is recent, then a month', () => {
  const now = new Date('2026-12-25T12:00:00Z');
  const said = (day) => dateLabel(Date.parse(`${day}T12:00:00Z`) / 1000, now);
  assert.deepEqual(['2026-12-24', '2026-03-03', '2026-01-03', '2020-12-25'].map(said), ['24 Dec', '3 Mar', 'Jan 2026', 'Dec 2020']);
});

test('a site is taken as it is typed, listed once, and said to be known or why not', () => {
  assert.equal(siteAddress(' example.org/films '), 'https://example.org/films');
  assert.equal(siteAddress('example.org#top'), 'https://example.org/');
  assert.equal(siteAddress('example.org?album=7'), 'https://example.org/?album=7');
  for (const other of ['', 'films', 'two words.org', 'ftp://example.org', 'javascript:1', 'https://']) assert.equal(siteAddress(other), null, other);
  assert.equal(siteRefused(null, []), "That is not a site's address.");
  assert.equal(siteRefused('https://a.example/', ['https://a.example/']), 'That site is listed already.');
  assert.match(siteRefused('https://a.example/', Array(20).fill('x')), /20 sites at most/);
  assert.equal(siteRefused('https://a.example/', []), null);
  assert.equal(siteName('https://www.example.org/films/'), 'example.org/films');
  assert.equal(siteWords(null), 'Reading it…');
  assert.equal(siteWords({ count: 1, whole: true, problem: null }), '1 file or page');
  assert.equal(siteWords({ count: 40, whole: false, problem: null }), '40 files and pages so far');
  assert.match(siteWords({ count: 0, whole: true, problem: 'empty' }), /signing in/);
});

test('offerDescription lists every built-in source in PLACES and includes user sites only when present', () => {
  const withoutMine = offerDescription([]);
  const withMine = offerDescription(['https://a.example/']);
  for (const [place, name] of PLACES) {
    if (place === 'mine') {
      assert.ok(!withoutMine.includes(name), 'should not mention your sites when none are configured');
      assert.ok(withMine.includes(name), 'should mention your sites when configured');
    } else {
      assert.ok(withoutMine.includes(name), `missing built-in source ${name} without user sites`);
      assert.ok(withMine.includes(name), `missing built-in source ${name} with user sites`);
    }
  }
});

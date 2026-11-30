// Chaya's website: its marks are the resting mark the constants draw, its links name the newest releases, and the
// newest release is read rightly from GitHub's list. Run with: node --test site/test

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { markMarkup } from '../../desktop/design/chaya-mark.js';
import { newest, readableSize } from '../releases.js';

const at = (path) => fileURLToPath(new URL(path, import.meta.url));
const html = readFileSync(at('../index.html'), 'utf8');

test("every mark on the page is the resting mark, as chaya-mark.js draws it", () => {
  const marks = [...html.matchAll(/<svg class="mark"[^>]*width="(\d+)"[^>]*><defs><mask id="([\w-]+)-sun"/g)];
  assert.deepEqual(
    marks.map((m) => m[2]),
    ['nav-mark', 'hero-mark', 'stage-sun', 'win-mark', 'end-mark', 'foot-mark'],
  );
  for (const [, size, id] of marks) {
    assert.ok(html.includes(markMarkup(id, { size: Number(size), label: '' })), `${id} no longer matches markMarkup("${id}", { size: ${size}, label: '' })`);
  }
});

/** The newest version that has release notes in docs/releases, for 'android' or 'windows'. */
function newestNotes(app) {
  const versions = readdirSync(at('../../docs/releases'))
    .map((f) => f.match(new RegExp(`^${app}-(\\d+)\\.(\\d+)\\.(\\d+)\\.md$`)))
    .filter(Boolean)
    .map((m) => m.slice(1).map(Number))
    .sort((a, b) => a[0] - b[0] || a[1] - b[1] || a[2] - b[2]);
  return versions.at(-1).join('.');
}

test("without a script, the page names the newest release of each app", () => {
  const android = newestNotes('android');
  const windows = newestNotes('windows');
  for (const [, app, version] of html.matchAll(/data-ver="(\w+)">([^<]*)</g)) {
    assert.equal(version, app === 'android' ? android : windows, `a data-ver="${app}" says ${version}`);
  }
  assert.ok(html.includes(`releases/tag/v${android}" data-notes="android"`));
  assert.ok(html.includes(`releases/download/windows-v${windows}/Chaya-Windows-${windows}-setup.exe" data-get="windows"`));
  assert.ok(html.includes(`releases/tag/windows-v${windows}" data-notes="windows"`));
  // Android's button always fetches the newest APK, whatever the page says
  assert.ok(html.includes('releases/latest/download/app-release.apk" data-get="android"'));
});

test('the files the build copies are there', () => {
  for (const file of [
    '../../desktop/design/chaya-mark.js',
    '../../desktop/design/fonts/Geist-Variable.woff2',
    '../../desktop/design/fonts/GeistMono-Variable.woff2',
    '../../docs/brand/chaya-icon.svg',
    '../../docs/media/chaya-for-windows.jpg',
    '../../docs/media/chaya-for-windows.mp4',
  ]) {
    assert.ok(existsSync(at(file)), `${file} is missing`);
  }
});

const asset = (name, size = 1) => ({ name, size, browser_download_url: `https://example.test/${name}` });
const release = (tag_name, assets, extra = {}) => ({ tag_name, assets, html_url: `https://example.test/${tag_name}`, draft: false, prerelease: false, ...extra });

test("the newest release of each app: never a preview, a test build, a draft or the update's own release", () => {
  const list = [
    release('windows-latest', [asset('latest.json')], { prerelease: true }),
    release('v0.6.0', [asset('app-release.apk')], { draft: true }),
    release('android-preview', [asset('Chaya-Android-preview.apk')], { prerelease: true }),
    release('windows-test', [asset('Chaya-Windows-test-setup.exe')], { prerelease: true }),
    release('v0.5.0', [asset('app-release-x86_64.apk'), asset('app-release.apk', 61_000_000)]),
    release('windows-v0.3.0', [asset('Chaya-Windows-0.3.0-setup.exe', 230_000_000)]),
    release('windows-v0.2.0', [asset('Chaya-Windows-0.2.0-setup.exe')]),
    release('v0.4.0', [asset('app-release.apk')]),
  ];
  const got = newest(list);
  assert.deepEqual(got.android, { version: '0.5.0', url: 'https://example.test/app-release.apk', size: 61_000_000, notes: 'https://example.test/v0.5.0' });
  assert.equal(got.windows.version, '0.3.0');
  assert.equal(got.windows.url, 'https://example.test/Chaya-Windows-0.3.0-setup.exe');
});

test('a release whose file is not up yet is passed over for the one before', () => {
  const got = newest([release('windows-v0.4.0', []), release('windows-v0.3.0', [asset('Chaya-Windows-0.3.0-setup.exe')])]);
  assert.equal(got.windows.version, '0.3.0');
  assert.equal(got.android, null);
});

test('sizes read as a person reads them', () => {
  assert.equal(readableSize(0), '');
  assert.equal(readableSize(undefined), '');
  assert.equal(readableSize(61 * 1024 * 1024), '61 MB');
  assert.equal(readableSize(1.25 * 1024 * 1024 * 1024), '1.3 GB');
});

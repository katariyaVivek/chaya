// Chaya's website: its marks are the resting mark the constants draw, the newest release is read rightly from
// GitHub's list, and publishing writes it into the page. Run with: node --test site/test

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { markMarkup } from '../../desktop/design/chaya-mark.js';
import { newest, readableSize, stamp } from '../releases.js';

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

test("without a script, the page's links still lead somewhere real", () => {
  // Android's button always fetches the newest APK, whatever the page says
  assert.ok(html.includes('releases/latest/download/app-release.apk" data-get="android"'));
  // Windows' names one installer, its version the same as the page says
  const [, written] = html.match(/data-ver="windows">([^<]*)</);
  assert.ok(html.includes(`releases/download/windows-v${written}/Chaya-Windows-${written}-setup.exe" data-get="windows"`));
  assert.ok(html.includes(`releases/tag/windows-v${written}" data-notes="windows"`));
});

test("publishing writes each app's newest release into the page: versions, files, notes and sizes", () => {
  const latest = {
    android: { version: '0.9.1', url: 'https://example.test/v0.9.1/app-release.apk', size: 97 * 1024 * 1024, notes: 'https://example.test/v0.9.1' },
    windows: { version: '1.2.0', url: 'https://example.test/windows-v1.2.0/Chaya-Windows-1.2.0-setup.exe', size: 30 * 1024 * 1024, notes: 'https://example.test/windows-v1.2.0' },
  };
  const out = stamp(html, latest);
  const versions = (os, page) => [...page.matchAll(new RegExp(`data-ver="${os}">([^<]*)<`, 'g'))].map((m) => m[1]);
  assert.ok(versions('android', html).length >= 3 && versions('windows', html).length >= 3);
  assert.deepEqual(new Set(versions('android', out)), new Set(['0.9.1']));
  assert.deepEqual(new Set(versions('windows', out)), new Set(['1.2.0']));
  assert.ok(out.includes(`href="${latest.android.url}" data-get="android"`));
  assert.ok(out.includes(`href="${latest.windows.url}" data-get="windows"`));
  assert.ok(out.includes(`href="${latest.android.notes}" data-notes="android"`));
  assert.ok(out.includes(`href="${latest.windows.notes}" data-notes="windows"`));
  assert.ok(out.includes('data-size="android">97 MB<'));
  assert.ok(out.includes('data-size="windows">30 MB<'));
  // Nothing else moves: the marks and the rest of the page are as written
  assert.equal(out.replace(/data-(ver|size)="\w+">[^<]*/g, '').replace(/href="[^"]*"(\s+data-(get|notes))/g, '$1'),
    html.replace(/data-(ver|size)="\w+">[^<]*/g, '').replace(/href="[^"]*"(\s+data-(get|notes))/g, '$1'));
});

test('an app with no release found keeps what the page says', () => {
  assert.equal(stamp(html, { android: null, windows: null }), html);
});

test('a release field cannot break out of its attribute', () => {
  const out = stamp('<a href="x" data-get="android">', { android: { version: '1', url: 'https://e.test/a"b<c', size: 1, notes: '' } });
  assert.equal(out, '<a href="https://e.test/a&quot;b&lt;c" data-get="android">');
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

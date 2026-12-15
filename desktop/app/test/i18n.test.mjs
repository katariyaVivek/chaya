import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';
import { execFileSync } from 'node:child_process';

import {
  createI18n,
  normalizeLocale,
  detectSystemLocale,
  resolveLocalePreference,
} from '../ui/i18n.js';
import { exportLabel } from '../ui/export.js';
import { summary } from '../ui/search.js';

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '../../..');
const loadCatalog = (locale) => JSON.parse(readFileSync(resolve(repoRoot, `i18n/${locale}.json`), 'utf8'));

const catalogs = {
  en: loadCatalog('en'),
  es: loadCatalog('es'),
  ar: loadCatalog('ar'),
};

test('normalizeLocale and resolveLocalePreference map regional tags and fall back to English', () => {
  assert.equal(normalizeLocale('en-US'), 'en');
  assert.equal(normalizeLocale('es-ES'), 'es');
  assert.equal(normalizeLocale('es_MX'), 'es');
  assert.equal(normalizeLocale('ar-EG'), 'ar');
  assert.equal(normalizeLocale('fr-FR'), 'en');
  assert.equal(normalizeLocale(''), 'en');

  assert.equal(detectSystemLocale(['en', 'es', 'ar'], { languages: ['fr-FR', 'es-ES'] }), 'es');
  assert.equal(detectSystemLocale(['en', 'es', 'ar'], { language: 'ar-SA' }), 'ar');
  assert.equal(detectSystemLocale(['en', 'es', 'ar'], { language: 'ja-JP' }), 'en');

  assert.equal(resolveLocalePreference('system', ['en', 'es', 'ar'], { language: 'es-ES' }), 'es');
  assert.equal(resolveLocalePreference('ar', ['en', 'es', 'ar'], { language: 'en-US' }), 'ar');
});

test('i18n falls back to English when a key is missing in the active locale or when locale fetch fails', async () => {
  const partialEs = {
    locale: 'es',
    name: 'Español',
    dir: 'ltr',
    strings: { 'nav.home': 'Inicio' },
    plurals: {},
  };
  const tr = createI18n({ en: catalogs.en, es: partialEs }, 'es');
  assert.equal(tr.t('nav.home'), 'Inicio');
  // Missing in partialEs -> falls back to English catalog
  assert.equal(tr.t('nav.library'), 'Library');
  assert.equal(tr.tn('clip_count', 3), '3 clips');

  // Unsupported locale or failing fetch falls back cleanly to English
  const remote = createI18n();
  const failingFetch = async () => {
    throw new Error('offline');
  };
  const active = await remote.loadLocale('ar', failingFetch);
  assert.equal(active, 'en');
  assert.equal(remote.getDirection(), 'ltr');
});

test('hydrateDocument updates <html lang dir> and data-i18n* attributes across en, es, and ar', () => {
  const tr = createI18n(catalogs, 'en');
  const makeEl = (attrs = {}) => {
    const store = new Map(Object.entries(attrs));
    return {
      textContent: '',
      dataset: {
        i18n: attrs['data-i18n'],
        i18nPlaceholder: attrs['data-i18n-placeholder'],
        i18nTitle: attrs['data-i18n-title'],
        i18nAriaLabel: attrs['data-i18n-aria-label'],
      },
      setAttribute(name, value) {
        store.set(name, value);
      },
      getAttribute(name) {
        return store.get(name);
      },
    };
  };

  const titleEl = makeEl({ 'data-i18n': 'settings.title' });
  const inputEl = makeEl({ 'data-i18n-placeholder': 'browser.address_placeholder' });
  const btnEl = makeEl({ 'data-i18n-title': 'nav.library_title', 'data-i18n-aria-label': 'nav.library' });

  const doc = {
    documentElement: { lang: 'en', dir: 'ltr' },
    querySelectorAll(selector) {
      if (selector === '[data-i18n]') return [titleEl];
      if (selector === '[data-i18n-placeholder]') return [inputEl];
      if (selector === '[data-i18n-title]') return [btnEl];
      if (selector === '[data-i18n-aria-label]') return [btnEl];
      return [];
    },
  };

  tr.setLocale('es');
  tr.hydrateDocument(doc);
  assert.equal(doc.documentElement.lang, 'es');
  assert.equal(doc.documentElement.dir, 'ltr');
  assert.equal(titleEl.textContent, 'Ajustes');
  assert.equal(inputEl.getAttribute('placeholder'), 'Pega un enlace o busca');
  assert.equal(btnEl.getAttribute('aria-label'), 'Biblioteca');

  tr.setLocale('ar');
  tr.hydrateDocument(doc);
  assert.equal(doc.documentElement.lang, 'ar');
  assert.equal(doc.documentElement.dir, 'rtl');
  assert.equal(titleEl.textContent, 'الإعدادات');
  assert.equal(btnEl.getAttribute('aria-label'), 'المكتبة');
});

test('CLDR plurals work across en, es, and all 6 Arabic plural categories in export.js and search.js', () => {
  const tr = createI18n(catalogs, 'en');

  // English
  assert.equal(exportLabel({ saveAs: 'video' }, 1, tr), 'Export clip');
  assert.equal(exportLabel({ saveAs: 'video' }, 4, tr), 'Export 4 clips');
  assert.equal(exportLabel({ saveAs: 'gif' }, 1, tr), 'Export GIF');
  assert.equal(exportLabel({ saveAs: 'gif' }, 3, tr), 'Export 3 GIFs');
  assert.equal(exportLabel({ saveAs: 'srt', srt: ['en'] }, 2, tr), 'Export 2 subtitle files');
  assert.equal(summary({ hits: [{ id: 'a' }, { id: 'a' }], total: 2 }, tr), '2 lines in 1 video');

  // Spanish
  tr.setLocale('es');
  assert.equal(exportLabel({ saveAs: 'video' }, 1, tr), 'Exportar clip');
  assert.equal(exportLabel({ saveAs: 'video' }, 4, tr), 'Exportar 4 clips');
  assert.equal(exportLabel({ saveAs: 'fcpxml' }, 2, tr), 'Exportar proyecto de 2 clips');
  assert.equal(summary({ hits: [{ id: 'a' }], total: 1 }, tr), '1 línea en 1 video');
  assert.equal(summary({ hits: [{ id: 'a' }, { id: 'b' }, { id: 'b' }], total: 3 }, tr), '3 líneas en 2 videos');

  // Arabic: verify zero (0), one (1), two (2), few (3), many (11), other (100)
  tr.setLocale('ar');
  assert.equal(tr.tn('clip_count', 0), 'لا مقاطع');
  assert.equal(tr.tn('clip_count', 1), 'مقطع واحد');
  assert.equal(tr.tn('clip_count', 2), 'مقطعان');
  assert.equal(tr.tn('clip_count', 3), '3 مقاطع');
  assert.equal(tr.tn('clip_count', 11), '11 مقطعاً');
  assert.equal(tr.tn('clip_count', 100), '100 مقطع');

  assert.equal(exportLabel({ saveAs: 'video' }, 2, tr), 'تصدير مقطعين');
  assert.equal(exportLabel({ saveAs: 'video' }, 3, tr), 'تصدير 3 مقاطع');
  assert.equal(exportLabel({ saveAs: 'video' }, 11, tr), 'تصدير 11 مقطعاً');
  assert.equal(summary({ hits: [{ id: 'a' }, { id: 'b' }], total: 2 }, tr), 'سطران في فيديوهان');
});

test('Intl.DisplayNames reflects the active UI locale for subtitle language names', () => {
  const tr = createI18n(catalogs, 'en');
  assert.equal(tr.languageName('es').toLowerCase(), 'spanish');
  assert.equal(tr.languageName(''), 'Subtitles');

  tr.setLocale('es');
  assert.equal(tr.languageName('en').toLowerCase(), 'inglés');
  assert.equal(tr.languageName(''), 'Subtítulos');

  tr.setLocale('ar');
  assert.notEqual(tr.languageName('en'), 'English');
  assert.equal(tr.languageName(''), 'الترجمة');
});

test('structured DownloadError, FailureKind, and SpeechError payloads localize in en, es, and ar', () => {
  const tr = createI18n(catalogs, 'en');

  const downloadCases = [
    { code: 'network' },
    { code: 'http_expired' },
    { code: 'refused_again' },
    { code: 'old_address_refused' },
    { code: 'http_not_found' },
    { code: 'http_rate_limited' },
    { code: 'http_server' },
    { code: 'http_other', status: 418 },
    { code: 'storage_full' },
    { code: 'cant_write' },
    { code: 'incomplete' },
    { code: 'could_not_join' },
    { code: 'could_not_convert' },
    { code: 'unreadable_stream' },
    { code: 'protected' },
    { code: 'sign_in_needed', site: 'Instagram' },
    { code: 'sign_in_again', site: 'Instagram' },
    { code: 'private_account' },
    { code: 'no_such_account' },
    { code: 'nothing_to_save' },
    { code: 'could_not_list' },
  ];

  const lookupReasons = [
    'bot_check',
    'private',
    'needs_login',
    'geo',
    'unsupported',
    'unavailable',
    'live',
    'no_format',
    'network',
    'engine',
    'unknown',
  ];

  const speechCases = [
    { code: 'no_program' },
    { code: 'model_fetch', downloadError: { code: 'network' } },
    { code: 'wrong_sum' },
    { code: 'no_sound' },
    { code: 'could_not_listen' },
    { code: 'unreadable' },
    { code: 'nothing_heard' },
    { code: 'cant_write' },
    { code: 'taken' },
    { code: 'stopped' },
    { code: 'service', detail: 'Custom server error' },
  ];

  for (const locale of ['en', 'es', 'ar']) {
    tr.setLocale(locale);
    for (const payload of downloadCases) {
      const msg = tr.formatDownloadError(payload);
      assert.ok(msg.length > 0 && !msg.includes('{'), `${locale} download ${payload.code}: ${msg}`);
    }
    assert.ok(tr.formatDownloadError({ code: 'http_other', status: 418 }).includes('418'));
    assert.ok(tr.formatDownloadError({ code: 'sign_in_needed', site: 'Instagram' }).includes('Instagram'));

    for (const reason of lookupReasons) {
      const msg = tr.formatLookupError(reason);
      assert.ok(msg.length > 0 && !msg.includes('{'), `${locale} lookup ${reason}: ${msg}`);
    }

    for (const payload of speechCases) {
      const msg = tr.formatSpeechError(payload);
      assert.ok(msg.length > 0 && !msg.includes('{'), `${locale} speech ${payload.code}: ${msg}`);
    }
    assert.equal(tr.formatSpeechError({ code: 'service', detail: 'Custom server error' }), 'Custom server error');
  }
});

test('Settings panel includes Language selector with System, English, Spanish, and Arabic options', () => {
  const html = readFileSync(resolve(repoRoot, 'desktop/app/ui/index.html'), 'utf8');
  assert.match(html, /id="settings-language"/);
  assert.match(html, /value="system"[^>]*data-i18n="settings\.language_system_windows"/);
  assert.match(html, /<option value="en">English<\/option>/);
  assert.match(html, /<option value="es">Español<\/option>/);
  assert.match(html, /<option value="ar">العربية<\/option>/);
});

test('i18n generator --check passes with zero parity drift', () => {
  execFileSync(process.execPath, [resolve(repoRoot, 'scripts/i18n.mjs'), '--check'], {
    cwd: repoRoot,
    stdio: 'pipe',
  });
});

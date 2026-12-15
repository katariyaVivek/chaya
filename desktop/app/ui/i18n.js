// Zero-dependency localization runtime for Chaya for Windows.
// Loads canonical locale catalogs from ./i18n/<locale>.json, formats CLDR plurals via Intl.PluralRules,
// formats language names via Intl.DisplayNames, resolves structured Rust/Tauri error payloads,
// and hydrates data-i18n* attributes and <html lang dir>.

export const DEFAULT_LOCALE = 'en';
export const LANGUAGE_KEY = 'chaya.language';
export const SUPPORTED_LOCALES = Object.freeze(['en', 'es', 'ar']);

// Minimal built-in English fallback for pure-function helpers (export.js, search.js, error formatters)
// before async catalog fetch completes or when imported directly in Node unit tests.
const FALLBACK_EN = Object.freeze({
  locale: 'en',
  name: 'English',
  dir: 'ltr',
  strings: Object.freeze({
    'search.first_of_lines': 'The first {shown} of {lines}',
    'search.lines_in_videos': '{lines} in {videos}',
    'errors.download.network': 'The connection was lost. Check your network and try again.',
    'errors.download.http_expired': 'The site refused the download. Its address may have expired.',
    'errors.download.refused_again': 'The site refused the download again.',
    'errors.download.old_address_refused': "Chaya couldn't look up the link again. The site refused the old address.",
    'errors.download.http_not_found': 'The site no longer has this file.',
    'errors.download.http_rate_limited': 'The site is asking for fewer downloads. Try again in a while.',
    'errors.download.http_server': 'The site had a problem. Try again in a while.',
    'errors.download.http_other': 'The download failed (HTTP {status}).',
    'errors.download.storage_full': "There isn't enough space on the disk.",
    'errors.download.cant_write': "Chaya couldn't write the file to its folder.",
    'errors.download.incomplete': 'The download ended before the whole file arrived.',
    'errors.download.could_not_join': "Chaya couldn't join the picture and sound into one file.",
    'errors.download.could_not_convert': "Chaya couldn't save the stream as a file.",
    'errors.download.unreadable_stream': "Chaya couldn't read this stream.",
    'errors.download.protected': "This stream is protected, so it can't be saved.",
    'errors.download.sign_in_needed':
      "{site} shows this account only to signed-in people. Sign in to {site} in Chaya's browser, then save it with your sign-in.",
    'errors.download.sign_in_again': "{site} wants you to sign in again in Chaya's browser.",
    'errors.download.private_account': "This account is private, and you don't follow it.",
    'errors.download.no_such_account': "This account doesn't exist, or was removed.",
    'errors.download.nothing_to_save': 'There was nothing to save.',
    'errors.download.could_not_list': "Chaya couldn't list this account.",
    'errors.download.generic': 'The download failed.',
    'errors.lookup.bot_check':
      "YouTube wants to check that you're not a bot. Signing in to YouTube in Chaya's browser can help.",
    'errors.lookup.private': 'This video is private.',
    'errors.lookup.needs_login': 'This needs a signed-in account.',
    'errors.lookup.geo': "This video isn't available in your country.",
    'errors.lookup.unsupported': "This link isn't supported.",
    'errors.lookup.unavailable': 'This video is unavailable or has been removed.',
    'errors.lookup.live': "This is a live broadcast. Live videos can't be saved yet.",
    'errors.lookup.no_format': "Chaya can't save any of this video's formats yet.",
    'errors.lookup.network': "Couldn't reach the site. Check your connection and try again.",
    'errors.lookup.engine': "The video finder couldn't start. Try again in a moment.",
    'errors.lookup.unknown': "Couldn't find a video to download at this link.",
    'errors.speech.no_program':
      "Chaya couldn't start its speech recognition. Installing Chaya again puts it back.",
    'errors.speech.model_fetch': "The speech model couldn't be fetched. {reason}",
    'errors.speech.wrong_sum':
      "The speech model that arrived isn't the one Chaya expects, so it wasn't kept. Try again.",
    'errors.speech.no_sound': 'This file has no sound Chaya can read.',
    'errors.speech.could_not_listen': 'Speech recognition stopped with an error.',
    'errors.speech.unreadable': 'Speech recognition stopped with an error.',
    'errors.speech.nothing_heard': 'No speech was heard in this video.',
    'errors.speech.cant_write': "Chaya couldn't write the subtitles next to the video.",
    'errors.speech.taken':
      "There's already a subtitle file in that language next to this video that Chaya didn't make, so Chaya left it as it is. Rename or move it, then make subtitles again.",
    'errors.speech.stopped': 'Stopped.',
    'errors.speech.generic': 'Subtitles couldn’t be made.',
  }),
  plurals: Object.freeze({
    picture_count: Object.freeze({ one: '{count} picture', other: '{count} pictures' }),
    video_count: Object.freeze({ one: '{count} video', other: '{count} videos' }),
    item_count: Object.freeze({ one: '{count} item', other: '{count} items' }),
    download_count: Object.freeze({ one: '{count} download', other: '{count} downloads' }),
    file_count: Object.freeze({ one: '{count} file', other: '{count} files' }),
    line_count: Object.freeze({ one: '{count} line', other: '{count} lines' }),
    model_count: Object.freeze({ one: '{count} model', other: '{count} models' }),
    highlight_count: Object.freeze({ one: '{count} highlight', other: '{count} highlights' }),
    clip_count: Object.freeze({ one: '{count} clip', other: '{count} clips' }),
    export_srt: Object.freeze({ one: 'Export {count} subtitle file', other: 'Export {count} subtitle files' }),
    export_gif: Object.freeze({ one: 'Export GIF', other: 'Export {count} GIFs' }),
    export_project: Object.freeze({ one: 'Export project', other: 'Export project of {count} clips' }),
    export_clip: Object.freeze({ one: 'Export clip', other: 'Export {count} clips' }),
  }),
});

/** Normalizes a BCP-47 tag (e.g. "es-MX", "ar_EG") to a supported locale, falling back to English. */
export function normalizeLocale(tag, supported = SUPPORTED_LOCALES) {
  if (typeof tag !== 'string' || !tag.trim()) return DEFAULT_LOCALE;
  const cleaned = tag.trim().replace(/_/g, '-').toLowerCase();
  if (supported.includes(cleaned)) return cleaned;
  const base = cleaned.split('-')[0];
  if (supported.includes(base)) return base;
  return DEFAULT_LOCALE;
}

/** Detects the best supported locale from browser/OS navigator preferences. */
export function detectSystemLocale(supported = SUPPORTED_LOCALES, nav = globalThis.navigator) {
  const candidates = [];
  if (Array.isArray(nav?.languages)) candidates.push(...nav.languages);
  if (typeof nav?.language === 'string') candidates.push(nav.language);
  for (const tag of candidates) {
    const cleaned = String(tag).trim().replace(/_/g, '-').toLowerCase();
    if (supported.includes(cleaned)) return cleaned;
    const base = cleaned.split('-')[0];
    if (supported.includes(base)) return base;
  }
  return DEFAULT_LOCALE;
}

/** Resolves a stored preference ("system" or locale tag) into an active supported locale. */
export function resolveLocalePreference(preference, supported = SUPPORTED_LOCALES, nav = globalThis.navigator) {
  if (!preference || preference === 'system') return detectSystemLocale(supported, nav);
  return normalizeLocale(preference, supported);
}

function interpolate(template, params) {
  if (!params || typeof template !== 'string') return template;
  return template.replace(/\{([a-zA-Z0-9_]+)\}/g, (match, name) =>
    Object.prototype.hasOwnProperty.call(params, name) && params[name] !== undefined && params[name] !== null
      ? String(params[name])
      : match,
  );
}

/** Creates an isolated i18n instance backed by loaded catalogs (map or plain object of locale -> catalog). */
export function createI18n(initialCatalogs = {}, initialLocale = DEFAULT_LOCALE) {
  const catalogs = new Map();
  catalogs.set(DEFAULT_LOCALE, FALLBACK_EN);

  function registerCatalog(catalog) {
    if (!catalog || typeof catalog.locale !== 'string') return;
    catalogs.set(catalog.locale, catalog);
  }

  if (initialCatalogs instanceof Map) {
    for (const catalog of initialCatalogs.values()) registerCatalog(catalog);
  } else if (initialCatalogs && typeof initialCatalogs === 'object') {
    for (const catalog of Object.values(initialCatalogs)) registerCatalog(catalog);
  }

  let activeLocale = DEFAULT_LOCALE;
  let pluralRules = new Intl.PluralRules(DEFAULT_LOCALE);
  let displayNames = null;

  function rebuildIntl(locale) {
    try {
      pluralRules = new Intl.PluralRules(locale);
    } catch {
      pluralRules = new Intl.PluralRules(DEFAULT_LOCALE);
    }
    try {
      displayNames = new Intl.DisplayNames([locale], { type: 'language' });
    } catch {
      displayNames = null;
    }
  }

  function setLocale(locale) {
    const supported = [...catalogs.keys()];
    activeLocale = normalizeLocale(locale, supported.length ? supported : SUPPORTED_LOCALES);
    rebuildIntl(activeLocale);
    return activeLocale;
  }

  function activeCatalog() {
    return catalogs.get(activeLocale) ?? catalogs.get(DEFAULT_LOCALE) ?? FALLBACK_EN;
  }

  function baseCatalog() {
    return catalogs.get(DEFAULT_LOCALE) ?? FALLBACK_EN;
  }

  function getLocale() {
    return activeLocale;
  }

  function getDirection() {
    return activeCatalog().dir === 'rtl' ? 'rtl' : 'ltr';
  }

  function t(key, params) {
    const current = activeCatalog().strings?.[key];
    const fallback = baseCatalog().strings?.[key] ?? FALLBACK_EN.strings[key];
    const template = typeof current === 'string' ? current : typeof fallback === 'string' ? fallback : key;
    return interpolate(template, params);
  }

  function tn(key, count, params) {
    const n = Number(count);
    const category = pluralRules.select(Number.isFinite(n) ? n : 0);
    const activeForms = activeCatalog().plurals?.[key];
    const fallbackForms = baseCatalog().plurals?.[key] ?? FALLBACK_EN.plurals[key];
    let template = activeForms?.[category] ?? activeForms?.other;
    if (typeof template !== 'string') {
      const enCategory = new Intl.PluralRules(DEFAULT_LOCALE).select(Number.isFinite(n) ? n : 0);
      template = fallbackForms?.[enCategory] ?? fallbackForms?.other ?? `${count}`;
    }
    return interpolate(template, { count, ...params });
  }

  function languageName(code) {
    if (!code) return t('player.tab_subtitles');
    try {
      return displayNames?.of(code) ?? code;
    } catch {
      return code;
    }
  }

  function formatDownloadError(errorInfo, fallback) {
    if (errorInfo && typeof errorInfo === 'object' && typeof errorInfo.code === 'string') {
      const key = `errors.download.${errorInfo.code}`;
      const hasKey =
        typeof activeCatalog().strings?.[key] === 'string' ||
        typeof baseCatalog().strings?.[key] === 'string' ||
        typeof FALLBACK_EN.strings[key] === 'string';
      if (hasKey) {
        return t(key, { status: errorInfo.status, site: errorInfo.site });
      }
    }
    return fallback || t('errors.download.generic');
  }

  function formatLookupError(reason, fallback) {
    if (typeof reason === 'string' && reason.trim()) {
      const key = `errors.lookup.${reason}`;
      const hasKey =
        typeof activeCatalog().strings?.[key] === 'string' ||
        typeof baseCatalog().strings?.[key] === 'string' ||
        typeof FALLBACK_EN.strings[key] === 'string';
      if (hasKey) return t(key);
    }
    return fallback || t('errors.lookup.unknown');
  }

  function formatSpeechError(errorInfo, fallback) {
    if (errorInfo && typeof errorInfo === 'object' && typeof errorInfo.code === 'string') {
      if (errorInfo.code === 'service') {
        return errorInfo.detail || fallback || t('errors.speech.generic');
      }
      if (errorInfo.code === 'model_fetch') {
        const reason = formatDownloadError(errorInfo.downloadError);
        return t('errors.speech.model_fetch', { reason });
      }
      const key = `errors.speech.${errorInfo.code}`;
      const hasKey =
        typeof activeCatalog().strings?.[key] === 'string' ||
        typeof baseCatalog().strings?.[key] === 'string' ||
        typeof FALLBACK_EN.strings[key] === 'string';
      if (hasKey) return t(key);
    }
    return fallback || t('errors.speech.generic');
  }

  function hydrateDocument(doc = globalThis.document) {
    if (!doc) return;
    if (doc.documentElement) {
      doc.documentElement.lang = activeLocale;
      doc.documentElement.dir = getDirection();
    }
    if (typeof doc.querySelectorAll !== 'function') return;
    for (const el of doc.querySelectorAll('[data-i18n]')) {
      el.textContent = t(el.dataset.i18n);
    }
    for (const el of doc.querySelectorAll('[data-i18n-placeholder]')) {
      el.setAttribute('placeholder', t(el.dataset.i18nPlaceholder));
    }
    for (const el of doc.querySelectorAll('[data-i18n-title]')) {
      el.setAttribute('title', t(el.dataset.i18nTitle));
    }
    for (const el of doc.querySelectorAll('[data-i18n-aria-label]')) {
      el.setAttribute('aria-label', t(el.dataset.i18nAriaLabel));
    }
  }

  async function loadLocale(locale, fetcher = globalThis.fetch, basePath = './i18n') {
    const target = normalizeLocale(locale, SUPPORTED_LOCALES);
    if (typeof fetcher === 'function') {
      // Ensure English base catalog is loaded for complete fallback coverage.
      if (catalogs.get(DEFAULT_LOCALE) === FALLBACK_EN) {
        try {
          const enResp = await fetcher(`${basePath}/${DEFAULT_LOCALE}.json`);
          if (enResp?.ok) registerCatalog(await enResp.json());
        } catch {
          // Keep built-in English fallback.
        }
      }
      if (target !== DEFAULT_LOCALE && !catalogs.has(target)) {
        try {
          const resp = await fetcher(`${basePath}/${target}.json`);
          if (resp?.ok) registerCatalog(await resp.json());
        } catch {
          // Fall back to English if catalog cannot be fetched.
        }
      }
    }
    return setLocale(catalogs.has(target) ? target : DEFAULT_LOCALE);
  }

  setLocale(initialLocale);

  return {
    registerCatalog,
    setLocale,
    loadLocale,
    getLocale,
    getDirection,
    t,
    tn,
    languageName,
    formatDownloadError,
    formatLookupError,
    formatSpeechError,
    hydrateDocument,
  };
}

/** Shared singleton instance used by the desktop window modules. */
export const i18n = createI18n();

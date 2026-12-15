#!/usr/bin/env node
// Compiles canonical i18n/<locale>.json catalogs into Android res/values*/strings.xml and
// res/xml/locales_config.xml, and validates key/placeholder/plural parity across locales.
//
// Usage:
//   node scripts/i18n.mjs          # validate catalogs and generate Android XML resources
//   node scripts/i18n.mjs --check  # validate catalogs and verify generated Android XML is up to date

import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const I18N_DIR = join(ROOT, 'i18n');
const ANDROID_RES = join(ROOT, 'app', 'src', 'main', 'res');
const CLDR_CATEGORIES = ['zero', 'one', 'two', 'few', 'many', 'other'];
const NUMERIC_PARAMS = new Set(['code', 'count', 'index', 'total', 'status', 'shown']);

export function toAndroidName(key) {
  return key.replace(/\./g, '_');
}

export function extractPlaceholders(template) {
  const names = [];
  const seen = new Set();
  for (const match of template.matchAll(/\{([a-zA-Z0-9_]+)\}/g)) {
    const name = match[1];
    if (!seen.has(name)) {
      seen.add(name);
      names.push(name);
    }
  }
  return names;
}

export function escapeAndroidXml(text) {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '\\"')
    .replace(/'/g, "\\'");
}

export function formatAndroidTemplate(template, paramOrder) {
  let out = escapeAndroidXml(template);
  // Escape literal percent signs before inserting positional specifiers.
  out = out.replace(/%/g, '%%');
  for (let i = 0; i < paramOrder.length; i += 1) {
    const name = paramOrder[i];
    const spec = NUMERIC_PARAMS.has(name) ? `%${i + 1}$d` : `%${i + 1}$s`;
    out = out.replaceAll(`{${name}}`, spec);
  }
  return out;
}

export function loadCatalogs(i18nDir = I18N_DIR) {
  const files = readdirSync(i18nDir)
    .filter((f) => f.endsWith('.json'))
    .sort();
  if (!files.includes('en.json')) {
    throw new Error('i18n/en.json is required as the canonical base catalog.');
  }
  const catalogs = new Map();
  for (const file of files) {
    const full = join(i18nDir, file);
    const data = JSON.parse(readFileSync(full, 'utf8'));
    const expectedLocale = file.replace(/\.json$/, '');
    if (data.locale !== expectedLocale) {
      throw new Error(`${file}: locale "${data.locale}" does not match filename "${expectedLocale}".`);
    }
    if (!data.name || typeof data.name !== 'string') {
      throw new Error(`${file}: missing string "name".`);
    }
    if (data.dir !== 'ltr' && data.dir !== 'rtl') {
      throw new Error(`${file}: "dir" must be "ltr" or "rtl".`);
    }
    if (!data.strings || typeof data.strings !== 'object') {
      throw new Error(`${file}: missing "strings" object.`);
    }
    if (!data.plurals || typeof data.plurals !== 'object') {
      throw new Error(`${file}: missing "plurals" object.`);
    }
    catalogs.set(expectedLocale, data);
  }
  return catalogs;
}

export function validateCatalogs(catalogs) {
  const base = catalogs.get('en');
  if (!base) throw new Error('Missing canonical "en" catalog.');
  const errors = [];

  const baseStringKeys = Object.keys(base.strings);
  const basePluralKeys = Object.keys(base.plurals);
  const androidStrings = base.android?.strings ?? [];
  const androidPlurals = base.android?.plurals ?? [];

  for (const key of androidStrings) {
    if (!(key in base.strings)) errors.push(`en.json: android.strings references unknown key "${key}".`);
  }
  for (const key of androidPlurals) {
    if (!(key in base.plurals)) errors.push(`en.json: android.plurals references unknown key "${key}".`);
  }

  for (const [locale, catalog] of catalogs) {
    const stringKeys = new Set(Object.keys(catalog.strings));
    const pluralKeys = new Set(Object.keys(catalog.plurals));

    for (const key of baseStringKeys) {
      if (!stringKeys.has(key)) {
        errors.push(`${locale}.json: missing string key "${key}".`);
        continue;
      }
      const value = catalog.strings[key];
      if (typeof value !== 'string' || value.length === 0) {
        errors.push(`${locale}.json: string "${key}" must be a non-empty string.`);
        continue;
      }
      const expectedParams = new Set(extractPlaceholders(base.strings[key]));
      const actualParams = new Set(extractPlaceholders(value));
      for (const p of expectedParams) {
        if (!actualParams.has(p)) {
          errors.push(`${locale}.json: string "${key}" is missing placeholder {${p}}.`);
        }
      }
      for (const p of actualParams) {
        if (!expectedParams.has(p)) {
          errors.push(`${locale}.json: string "${key}" has unexpected placeholder {${p}}.`);
        }
      }
    }

    for (const key of stringKeys) {
      if (!(key in base.strings)) {
        errors.push(`${locale}.json: extra string key "${key}" not present in en.json.`);
      }
    }

    for (const key of basePluralKeys) {
      if (!pluralKeys.has(key)) {
        errors.push(`${locale}.json: missing plural key "${key}".`);
        continue;
      }
      const forms = catalog.plurals[key];
      if (!forms || typeof forms !== 'object') {
        errors.push(`${locale}.json: plural "${key}" must be an object.`);
        continue;
      }
      const requiredCategories = new Intl.PluralRules(locale).resolvedOptions().pluralCategories;
      for (const req of requiredCategories) {
        if (typeof forms[req] !== 'string' || forms[req].length === 0) {
          errors.push(`${locale}.json: plural "${key}" must define a non-empty "${req}" form.`);
        }
      }
      for (const [cat, value] of Object.entries(forms)) {
        if (!CLDR_CATEGORIES.includes(cat)) {
          errors.push(`${locale}.json: plural "${key}" has invalid CLDR category "${cat}".`);
        }
        if (typeof value !== 'string' || value.length === 0) {
          errors.push(`${locale}.json: plural "${key}.${cat}" must be a non-empty string.`);
        }
      }
    }

    for (const key of pluralKeys) {
      if (!(key in base.plurals)) {
        errors.push(`${locale}.json: extra plural key "${key}" not present in en.json.`);
      }
    }
  }

  if (errors.length > 0) {
    throw new Error(`Localization catalog validation failed:\n  - ${errors.join('\n  - ')}`);
  }
}

export function renderAndroidStringsXml(baseCatalog, catalog) {
  const androidStrings = baseCatalog.android?.strings ?? [];
  const androidPlurals = baseCatalog.android?.plurals ?? [];
  const lines = [
    '<?xml version="1.0" encoding="utf-8"?>',
    '<!-- Generated by scripts/i18n.mjs from i18n/*.json. Do not edit by hand. -->',
    '<resources>',
  ];

  for (const key of androidStrings) {
    const name = toAndroidName(key);
    const paramOrder = extractPlaceholders(baseCatalog.strings[key]);
    const formatted = formatAndroidTemplate(catalog.strings[key], paramOrder);
    const attrs = key === 'app_name' ? ` name="${name}"` : ` name="${name}"`;
    lines.push(`    <string${attrs}>${formatted}</string>`);
  }

  for (const key of androidPlurals) {
    const name = toAndroidName(key);
    const baseForms = baseCatalog.plurals[key];
    const forms = catalog.plurals[key];
    const paramOrder = extractPlaceholders(baseForms.other);
    lines.push(`    <plurals name="${name}">`);
    for (const cat of CLDR_CATEGORIES) {
      if (forms[cat] === undefined) continue;
      const formatted = formatAndroidTemplate(forms[cat], paramOrder);
      lines.push(`        <item quantity="${cat}">${formatted}</item>`);
    }
    lines.push('    </plurals>');
  }

  lines.push('</resources>', '');
  return lines.join('\n');
}

export function renderLocalesConfigXml(locales) {
  const lines = [
    '<?xml version="1.0" encoding="utf-8"?>',
    '<!-- Generated by scripts/i18n.mjs from i18n/*.json. Do not edit by hand. -->',
    '<locale-config xmlns:android="http://schemas.android.com/apk/res/android">',
  ];
  for (const locale of locales) {
    lines.push(`    <locale android:name="${locale}" />`);
  }
  lines.push('</locale-config>', '');
  return lines.join('\n');
}

export function buildAndroidOutputs(catalogs, androidResDir = ANDROID_RES) {
  const base = catalogs.get('en');
  const outputs = new Map();
  const locales = [...catalogs.keys()].sort((a, b) => (a === 'en' ? -1 : b === 'en' ? 1 : a.localeCompare(b)));

  for (const locale of locales) {
    const dirName = locale === 'en' ? 'values' : `values-${locale}`;
    const target = join(androidResDir, dirName, 'strings.xml');
    outputs.set(target, renderAndroidStringsXml(base, catalogs.get(locale)));
  }

  outputs.set(join(androidResDir, 'xml', 'locales_config.xml'), renderLocalesConfigXml(locales));
  return outputs;
}

function main() {
  const check = process.argv.includes('--check');
  const catalogs = loadCatalogs();
  validateCatalogs(catalogs);
  const outputs = buildAndroidOutputs(catalogs);

  if (check) {
    const stale = [];
    for (const [file, expected] of outputs) {
      if (!existsSync(file) || readFileSync(file, 'utf8') !== expected) {
        stale.push(file.replace(`${ROOT}/`, ''));
      }
    }
    if (stale.length > 0) {
      console.error(`Generated Android localization files are out of date:\n  - ${stale.join('\n  - ')}`);
      console.error('Run: node scripts/i18n.mjs');
      process.exit(1);
    }
    console.log(`i18n check passed (${catalogs.size} locales, ${outputs.size} Android resource files in sync).`);
    return;
  }

  for (const [file, content] of outputs) {
    mkdirSync(dirname(file), { recursive: true });
    writeFileSync(file, content, 'utf8');
  }
  console.log(`Generated ${outputs.size} Android resource files from ${catalogs.size} locales.`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main();
}

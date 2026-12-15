// Puts the window's files together in dist/: the app's own (ui/) and the design system's
// (../design/), which the window loads from dist/design/. Tauri runs this before dev and build.
import { cpSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const app = join(dirname(fileURLToPath(import.meta.url)), '..');
const repoRoot = join(app, '..', '..');
const design = join(app, '..', 'design');
const i18nSrc = join(repoRoot, 'i18n');
const dist = join(app, 'dist');

rmSync(dist, { recursive: true, force: true });
cpSync(join(app, 'ui'), dist, { recursive: true });

mkdirSync(join(dist, 'i18n'), { recursive: true });
const localeFiles = readdirSync(i18nSrc).filter((f) => f.endsWith('.json')).sort();
const localesManifest = [];
for (const file of localeFiles) {
  const src = join(i18nSrc, file);
  const parsed = JSON.parse(readFileSync(src, 'utf8'));
  const desktopCatalog = {
    locale: parsed.locale,
    name: parsed.name,
    dir: parsed.dir,
    strings: parsed.strings,
    plurals: parsed.plurals,
  };
  writeFileSync(join(dist, 'i18n', file), JSON.stringify(desktopCatalog), 'utf8');
  localesManifest.push({ locale: parsed.locale, name: parsed.name, dir: parsed.dir });
}
localesManifest.sort((a, b) => (a.locale === 'en' ? -1 : b.locale === 'en' ? 1 : a.locale.localeCompare(b.locale)));
writeFileSync(join(dist, 'i18n', 'locales.json'), JSON.stringify(localesManifest), 'utf8');

mkdirSync(join(dist, 'design', 'fonts'), { recursive: true });
for (const file of ['tokens.css', 'fonts.css', 'components.css', 'chaya-motion.js', 'chaya-picker.js', 'chaya-mark.js']) {
  cpSync(join(design, file), join(dist, 'design', file));
}
const fonts = readdirSync(join(design, 'fonts')).filter((f) => /\.(woff2|ttf)$/.test(f));
for (const font of fonts) cpSync(join(design, 'fonts', font), join(dist, 'design', 'fonts', font));

const cabinet = existsSync(join(design, 'fonts', 'CabinetGrotesk-Variable.ttf'));
console.log(`Window assembled in dist/ with ${fonts.join(', ')} and ${localesManifest.length} locales.`);
if (!cabinet) console.log('Cabinet Grotesk is not in desktop/design/fonts, so titles use Geist (see its README).');

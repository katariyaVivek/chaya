// Writes each app's newest release into the built page, from GitHub's list of releases saved as JSON.
// Usage: node site/stamp.mjs releases.json _site/index.html (site/build.sh runs it when RELEASES_JSON is set)

import { readFileSync, writeFileSync } from 'node:fs';
import { newest, stamp } from './releases.js';

const [releasesFile, page] = process.argv.slice(2);
if (!releasesFile || !page) {
  console.error('Usage: node stamp.mjs releases.json index.html');
  process.exit(2);
}
const latest = newest(JSON.parse(readFileSync(releasesFile, 'utf8')));
writeFileSync(page, stamp(readFileSync(page, 'utf8'), latest));
for (const os of ['android', 'windows']) {
  console.log(`${os}: ${latest[os] ? `${latest[os].version} (${latest[os].url})` : 'no release found; the page keeps what it says'}`);
}

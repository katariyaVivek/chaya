#!/usr/bin/env bash
# Puts Chaya's website together in one folder (site/_site, or the folder given): the page, and the files it shares
# with the rest of the repository, copied rather than kept twice. The Website workflow publishes that folder to
# GitHub Pages; to look at it on your computer: site/build.sh && python3 -m http.server -d site/_site
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(dirname "$here")"
out="${1:-$here/_site}"

rm -rf "$out"
mkdir -p "$out/fonts" "$out/media"
cp "$here/index.html" "$here/site.css" "$here/site.js" "$here/releases.js" "$out/"
# The mark's geometry and motion: one source, desktop/design
cp "$root/desktop/design/chaya-mark.js" "$out/"
cp "$root/desktop/design/fonts/Geist-Variable.woff2" "$root/desktop/design/fonts/GeistMono-Variable.woff2" \
  "$root/desktop/design/fonts/OFL-Geist.txt" "$out/fonts/"
cp "$root/docs/brand/chaya-icon.svg" "$out/"
cp "$root/docs/media/chaya-for-windows.jpg" "$root/docs/media/chaya-for-windows.mp4" "$out/media/"
# The newest releases, written into the page, when the caller fetched GitHub's list of them (the Website workflow does)
if [ -n "${RELEASES_JSON:-}" ]; then
  node "$here/stamp.mjs" "$RELEASES_JSON" "$out/index.html"
fi
# Served as it is: no Jekyll
touch "$out/.nojekyll"
echo "Built $out"

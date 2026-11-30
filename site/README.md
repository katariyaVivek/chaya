# Chaya's website

One page for downloading Chaya for Android and Windows: what Chaya does, a download card for each app with its
install steps, the privacy promises, the Windows film and common questions.

| File | What it is |
|---|---|
| `index.html` | The page. It works with no script: publishing writes the newest releases into its links, and Android's button always fetches `releases/latest/download/app-release.apk` |
| `site.css` | Its styles. Colours follow Chaya for Windows' Day and Night (`desktop/design/tokens.css`), Night when the visitor's system is dark |
| `site.js` | Reads GitHub's list of releases for the newest versions, sizes and Windows installer; puts the visitor's own system on the hero's button; plays the stage: the window saves a video, then the phone does, and the mark follows each (at a phone's width, the phone alone) |
| `releases.js` | Picks the newest release of each app from GitHub's list (never a preview, test build or draft), and writes it into the page (`stamp`). No DOM |
| `stamp.mjs` | `build.sh` runs it when `RELEASES_JSON` names a saved copy of GitHub's list: the built page then names the newest releases |
| `build.sh` | Puts the site together with the files it shares: `chaya-mark.js`, the Geist fonts, the icon and the film |
| `test/` | `npm test`: every mark is the one `markMarkup()` draws, the release picking, and writing the releases into the page |

Look at it on your computer:

```sh
site/build.sh && python3 -m http.server -d site/_site
```

The **Website** workflow (`.github/workflows/site.yml`) tests it on pull requests and publishes it to GitHub Pages
from `main`. Pages has to be set to deploy from GitHub Actions once (Settings › Pages › Source).

**Releases need nothing done here.** The workflow publishes again when a release goes out (a `v*` or `windows-v*`
build finishing, or a release published on github.com), and as it publishes it writes each app's newest version,
file, notes and size into the page. Visitors with a script see a new release straight away; the versions written in
`index.html` are only what a local build shows.

**The marks** are the resting markup `markMarkup()` writes (`desktop/design/chaya-mark.js`), as in the Windows app;
the test names each one. Change the mark there, then paste the new markup here.

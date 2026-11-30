# Chaya's website

One page for downloading Chaya for Android and Windows: what Chaya does, a download card for each app with its
install steps, the privacy promises, the Windows film and common questions.

| File | What it is |
|---|---|
| `index.html` | The page. It works with no script: its links name the newest releases when it was last changed, and Android's button always fetches `releases/latest/download/app-release.apk` |
| `site.css` | Its styles. Colours follow Chaya for Windows' Day and Night (`desktop/design/tokens.css`), Night when the visitor's system is dark |
| `site.js` | Reads GitHub's list of releases for the newest versions, sizes and Windows installer; puts the visitor's own system on the hero's button; plays the stage's download, which the mark follows |
| `releases.js` | Picks the newest release of each app from GitHub's list (never a preview, test build or draft). No DOM |
| `build.sh` | Puts the site together with the files it shares: `chaya-mark.js`, the Geist fonts, the icon and the film |
| `test/` | `npm test`: every mark is the one `markMarkup()` draws, the page names the newest `docs/releases` notes, and the release picking |

Look at it on your computer:

```sh
site/build.sh && python3 -m http.server -d site/_site
```

The **Website** workflow (`.github/workflows/site.yml`) tests it on pull requests and publishes it to GitHub Pages
from `main`. Pages has to be set to deploy from GitHub Actions once (Settings › Pages › Source).

**On a release**, add its notes to `docs/releases/` as usual and change the version on the page (the `data-ver`,
`data-get` and `data-notes` links); the test fails until the two agree. Visitors with a script see the new release
straight away either way.

**The marks** are the resting markup `markMarkup()` writes (`desktop/design/chaya-mark.js`), as in the Windows app;
the test names each one. Change the mark there, then paste the new markup here.

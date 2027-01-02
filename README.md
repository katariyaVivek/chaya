<img src="docs/brand/chaya-icon.svg" width="96" alt="Chaya's icon: an amber sun and its shadow-twin, one line of light through both">

# Chaya

**Save the videos, posts and pictures you watch, on Android and Windows.**

Paste a link, or just browse: Chaya finds the media on the page and saves it under its real name. It handles direct
files, HLS/DASH streams with a quality picker, and links from YouTube, Instagram, TikTok, X and Pinterest, with pause,
resume and retry throughout. On Windows it goes further with what you saved: subtitles made on your PC, translation
with your own AI model, highlights, clips cut on the words, and export for any editor.

> Chaya (Sanskrit): light and shadow, speed. The interface follows: **fluid, assured, soft**: calm
> surfaces, confident motion, zero clutter.

[![Build APK](https://github.com/katariyaVivek/chaya/actions/workflows/build.yml/badge.svg)](https://github.com/katariyaVivek/chaya/actions/workflows/build.yml)
[![Chaya for Windows](https://github.com/katariyaVivek/chaya/actions/workflows/desktop.yml/badge.svg)](https://github.com/katariyaVivek/chaya/actions/workflows/desktop.yml)
![Latest release](https://img.shields.io/github/v/release/katariyaVivek/chaya)

[![Chaya for Windows: watch the film (1:44)](docs/media/chaya-for-windows.jpg)](docs/media/chaya-for-windows.mp4)

## Download

The easiest way is [Chaya's website](https://katariyavivek.github.io/chaya/) (`site/`, published from `main`): it picks the right file for
your computer or phone. Or straight from the releases:

- **Windows:** `Chaya-Windows-VERSION-setup.exe` from the newest `windows-v*` release on
  [Releases](https://github.com/katariyaVivek/chaya/releases). It installs for you alone (no administrator), and
  Chaya then offers its own updates in its settings. The installer is not code-signed yet, so the first time
  Windows SmartScreen asks before running it: choose *More info*, then *Run anyway*.
- **Android:** `app-release.apk` from the newest `v*` release on
  [Releases](https://github.com/katariyaVivek/chaya/releases/latest); allow installs from unknown apps when asked.
  (`app-release-x86_64.apk` beside it is for emulators and Intel Chromebooks.)

Every release includes a `SHA256SUMS.txt` file and a GitHub build provenance attestation so you can verify a download
before installing:

- **Windows (PowerShell):** compare `Get-FileHash Chaya-Windows-VERSION-setup.exe -Algorithm SHA256` against
  `SHA256SUMS.txt`, or run `gh attestation verify Chaya-Windows-VERSION-setup.exe --repo katariyaVivek/chaya`.
- **Android:** run `sha256sum -c --ignore-missing SHA256SUMS.txt`, or
  `gh attestation verify app-release.apk --repo katariyaVivek/chaya`.

---

## Chaya for Windows

| | |
|---|---|
| **Save from a link** | Paste a YouTube, Instagram, TikTok, X or Pinterest link and pick a quality, up to 4K, or the sound alone. Picture and sound that arrive apart are joined into one MP4. A whole Instagram or X account saves as one ZIP |
| **Find files by name** | Type a file's name, misspelled or not, and Chaya looks in eleven free places at once (open directories, the Internet Archive, YouTube, NASA, arXiv, F-Droid, torrents and more) and in the sites you list, the closest names or the newest first, then saves what you pick |
| **Browse** | A built-in browser with tabs. What a page's players load is found and named, the main video first, each with its own Download; HLS and DASH streams are saved as MP4. Ads and trackers are blocked on the PC |
| **Downloads** | Up to three at once, with pause, resume and retry; one that is interrupted carries on where it stopped |
| **Library** | Everything saved, as a list or a grid, by day: videos, pictures, posts, sounds and ZIPs. Your own videos on the PC can join it, left where they are |
| **Subtitles** | Made on your PC with Cohere Transcribe or Whisper, on the graphics card where there is one, and nothing is uploaded; or, if you choose, by Groq, OpenAI or Gemini Transcribe with your key, or by your own Whisper server. Correct a line's words, or move the lines to where they are said |
| **Translate** | With your own AI model (OpenAI, Anthropic, Gemini, Mistral, Groq, OpenRouter, or Ollama and LM Studio on the PC). Two languages on screen at once, each with its own colour, size and font |
| **Highlights** | Your AI model finds the moments that stand on their own; they are marked on the seek bar and become clips in one click |
| **Clips** | Pick lines in the transcript or drag across a timeline of picture, words, sound and chapters. A clip's edges snap to the words |
| **Export** | MP4 with the subtitles burned in (Outline, Box, Large, Highlight, Karaoke, Pop, One at a time), fitted into 10, 25 or 50 MB, with even loudness if you like; a GIF; subtitle files; or a project for Final Cut Pro, DaVinci Resolve or Premiere Pro |
| **Search** | Find any line said in any saved video, and play it from there. Words in any order; a misspelling still finds the closest |
| **Anywhere** | Copy a link anywhere in Windows and press Ctrl+Alt+D: Chaya saves it |

It is a Tauri 2 app: the window is web content drawn with its own design system
([`desktop/design`](desktop/design/README.md)), and the work is done in Rust. More in
[`desktop/README.md`](desktop/README.md).

## Chaya for Android

| | |
|---|---|
| **Browse** | A full browser: tabs, address bar, back/forward, fullscreen video, a session that survives leaving the page; a site's own Download button saves into the Library |
| **Find** | Network sniffing and an injected page scanner (Shadow DOM, iframes, fetch/XHR) run together; extensionless media is checked only when you ask |
| **Make sense of it** | The page's main video comes first with its title; likely ads are folded away; stream pieces are hidden; one entry per quality |
| **Video sites** | Paste, share or browse a YouTube, Instagram, TikTok, X or Pinterest link: yt-dlp, running on the phone, finds the qualities; picture and sound are joined into one MP4. Instagram and X posts with pictures and Pinterest pins (gallery-dl) save every photo, GIF and video |
| **Find files by name** | Type a file's name, misspelled or not, and Chaya looks in eleven free places at once (open directories, the Internet Archive, YouTube, NASA, arXiv, F-Droid, torrents and more) and in the sites you list, the closest names or the newest first, then saves what you pick |
| **Block ads** | EasyList, EasyPrivacy, uBlock Origin's, Peter Lowe's and AdGuard's lists block ad and tracker requests, hide ad boxes and run uBlock's scriptlets; Chaya's own guard stops pop-ups and redirects you did not tap for, and video ads are emptied before a player reads them; off for any site with one switch |
| **Download** | Files over OkHttp with `Range` resume; HLS/DASH through Media3; a foreground service with progress, pause and cancel |
| **Torrents** | On Android 9 and newer, from *Find files* or a magnet link, with pause and resume; shared only while downloading |
| **Watch** | A player of Chaya's own: a video's sound goes on with the screen off or in another app, with lock-screen controls, and picture-in-picture |
| **Keep** | Download history in Room with explicit migrations; finished files appear in your Movies, Music, Pictures or Downloads |

### Privacy by construction

- The page-to-app bridge needs a **256-bit capability issued per navigation**, given only to the top
  document; cross-origin iframes cannot call native code.
- Media-type checks are **same-origin, redirect-free and opt-in**, so your cookies cannot be sent
  elsewhere.
- Diagnostics stay on the device (addresses scrubbed before logging); your sign-in on a video site is
  used **only when you tap to allow it**, and the temporary copy is deleted right after.
- The ad blocker's lists are fetched weekly (easylist.to, easylist-downloads.adblockplus.org,
  ublockorigin.github.io, pgl.yoyo.org, filters.adtidy.org) with nothing about you attached; blocked requests never leave the device.
- No analytics, no ads, no account, no server. Details in [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md).

On its own, Chaya only checks for newer versions (Chaya for Windows of itself, on GitHub; the phone of its download
engine, on PyPI; each about once a day) and fetches fresh ad lists (about once a week, from the hosts above), sending
nothing about you. Everything else it sends, it sends because you asked: a
link you look up, to the site it belongs to; a speech model, from Hugging Face, the first time you make subtitles;
and, only if you set one up, a video's title and subtitles to the AI service you chose. The privacy policy says what
each sends, and to whom.

---

## Engineering highlights

- **A tested state machine.** `QUEUED → DOWNLOADING ⇄ PAUSED → COMPLETED | FAILED | CANCELLED`, with
  task IDs shared by memory, Room and the downloaders, so a download killed mid-way resumes instead
  of starting over.
- **Failures are classified.** Network, HTTP status, storage full, unsupported, could-not-combine:
  each has a plain message and decides whether *Retry* is offered.
- **Two-file downloads that survive anything.** Picture, then sound, then a lossless join. What is left to do is
  worked out from the files present, so pause, a killed app and a failed join all recover without downloading again.
- **One engine, two apps.** The same pinned yt-dlp and gallery-dl look links up on both: inside the phone through
  Chaquopy, and as a program the Windows installer carries.
- **Tests at every level.** JVM and Robolectric tests, MockWebServer transfers over real HTTP, a
  Media3 stream pipeline served locally, pytest for the Python engine, on-device tests for yt-dlp,
  QuickJS and the join, `cargo test` for the Windows core, and walkthroughs on an emulator and on Windows that
  upload screenshots.
- **A design system in code.** On Android, an OKLCH-derived palette with spring-only motion tokens
  ([`DESIGN.md`](DESIGN.md)); on Windows, warm amber light under frosted glass
  ([`desktop/design`](desktop/design/README.md)).

How it fits together: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

---

## What it doesn't do

No DRM-protected services, no `MediaSource`-only players outside the supported sites, no live
broadcasts. Chaya is for media you own or have permission to download. See
[`LIMITATIONS.md`](LIMITATIONS.md).

---

## Project map

```
app/src/main/java/com/chaya/app/
├── adblock/       ad blocker: filter engine (plain Kotlin), lists and weekly update, per-page sessions
├── browser/       WebView shell, address bar, view model
├── detection/     interceptor, JS bridge, ranking, naming, ad hosts, content-type checks
├── platform/      video-site links: matcher, yt-dlp engine, JS solver, format selection, sign-in
├── download/      DownloadManager, OkHttp downloader, MP4 join, errors, foreground service
├── streaming/     Media3 HLS/DASH downloads and manifest tracks
├── database/      Room (explicit migrations)
├── diagnostics/   event log, crash reports, local insights
├── downloads/     Downloads screen
└── ui/            theme, sheets, player, navigation
app/src/main/python/chaya_engine/   yt-dlp wrapper, shared by both apps
app/src/main/assets/detection/      the injected page scanner
app/src/main/assets/adblock/        EasyList and EasyPrivacy as shipped
desktop/
├── core/          Chaya for Windows' work in plain Rust: links, downloads, streams, subtitles, clips, export
├── app/           the Tauri app: the window (ui/) and its commands (src-tauri/)
├── design/        the Windows design system: tokens, components, motion, the mark
└── engine/        puts together the engine, ffmpeg and the speech programs the installer carries
docs/promo/        the source of the film above, rendered from the real window
```

## Licence

Chaya's own code is released under the [MIT License](LICENSE): use it, change it and share it, keeping the
copyright notice.

What Chaya carries from others keeps its own licence, and its licence travels with it:

- The Android app's typeface, [Onest](https://github.com/googlefonts/onest) (SIL Open Font License 1.1, its text in
  `app/src/main/assets/licenses/`), and its icons, [Material Symbols](https://github.com/google/material-design-icons)
  (Apache 2.0).
- [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense) and [gallery-dl](https://github.com/mikf/gallery-dl)
  (GPL-2.0), which Chaya's engine runs. They are shipped unmodified, each with its licence inside its package, and
  their source is at those addresses. Chaya's code is MIT, which the GPL-2.0 allows alongside it; an app or
  installer that includes gallery-dl is shared on the GPL-2.0's terms for that part.
- On Windows, [FFmpeg](https://ffmpeg.org/) (LGPL-2.1) with FreeType, FriBidi, HarfBuzz and libass,
  [whisper.cpp](https://github.com/ggml-org/whisper.cpp) (MIT),
  [transcribe.cpp](https://github.com/handy-computer/transcribe.cpp) (MIT) and [QuickJS-ng](https://github.com/quickjs-ng/quickjs)
  (MIT), each built from its pinned release by the scripts in `desktop/engine/`, with its licence and the way to its
  source in the installer's `engine/licenses/`; and [Python](https://www.python.org/) (PSF) as WebAssembly with
  [Wasmtime](https://wasmtime.dev/) (Apache 2.0), which search plugins run in.
- On Android, transcribe.cpp from the same commit, with the patch in `app/src/main/cpp/patches/`, and [TinyASR](https://github.com/dkaraush/tinyasr) (Apache 2.0), built unmodified from its pinned commit,
  which makes subtitles with models the app fetches when they are first used (Apache 2.0; its voice detector is
  [Silero VAD](https://github.com/snakers4/silero-vad), MIT); [libtorrent](https://libtorrent.org/) (BSD) through
  [libtorrent4j](https://github.com/aldenml/libtorrent4j) (MIT), which downloads torrents, and
  [Pyodide](https://github.com/pyodide/pyodide) (MPL-2.0), shipped unmodified, which search plugins run in.
- The speech models are not in the apps; each is fetched, unmodified, when it is first used:
  [Cohere Transcribe 2.0 and its Nano](https://huggingface.co/CohereLabs/cohere-transcribe-2.0) (Apache 2.0),
  [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) by Moondream, trained further from NVIDIA's Parakeet
  TDT 0.6B v3 (both [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)), each as
  [handy-computer](https://huggingface.co/handy-computer) packs it smaller, and OpenAI's Whisper large-v3-turbo (MIT).
- The ad lists in `app/src/main/assets/adblock/` are [EasyList and EasyPrivacy](https://easylist.to/), by The
  EasyList authors, used under the
  [Creative Commons Attribution-ShareAlike 3.0](https://creativecommons.org/licenses/by-sa/3.0/) licence.
- The Geist fonts the Windows app uses are under the SIL Open Font License (`desktop/design/fonts/OFL-Geist.txt`).
- The film in [`docs/media/`](docs/media/) shows *Tears of Steel* and *Sintel*, © Blender Foundation, under
  [Creative Commons Attribution 3.0](https://creativecommons.org/licenses/by/3.0/), and photos from Unsplash.

## Docs

| | |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | How the app works, and where its tests live |
| [`docs/BUILD_AND_TEST.md`](docs/BUILD_AND_TEST.md) | Toolchain, commands, CI, releases, a manual check |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | What is merged, released and next |
| [`docs/FIND.md`](docs/FIND.md) | How search forgives a misspelling, and what that was chosen from |
| [`desktop/README.md`](desktop/README.md) | Chaya for Windows: building it, and everything it does in detail |
| [`PRODUCT.md`](PRODUCT.md) · [`DESIGN.md`](DESIGN.md) · [`desktop/design`](desktop/design/README.md) | Product register and the two design systems |
| [`LIMITATIONS.md`](LIMITATIONS.md) · [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) | Scope and privacy |
| [`docs/promo/`](docs/promo/README.md) | How the film is made |
| [`CLAUDE.md`](CLAUDE.md) | Guide for coding agents |
| [`docs/history/`](docs/history/README.md) | Finished plans and research |

## Build from source

- **Android:** JDK 17, Android SDK 36, Gradle 8.14.3 and Python 3.13, then
  `gradle testDebugUnitTest assembleDebug`. There is no checked-in wrapper; see
  [`docs/BUILD_AND_TEST.md`](docs/BUILD_AND_TEST.md).
- **Windows:** Rust, Node 22 and Python 3.13, then `npm ci` and `npm run build` in `desktop/app`; see
  [`desktop/README.md`](desktop/README.md#building-on-windows).

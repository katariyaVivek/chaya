# Build and test

## What you need

- JDK 17
- Android SDK platform 36 and build-tools 35.0.0
- Gradle 8.14.3. **The wrapper jar is not checked in**: either install Gradle and call `gradle`
  directly (what CI does), run `gradle wrapper --gradle-version 8.14.3` once to get `./gradlew`, or
  open the project in Android Studio, which generates it.
- Python 3.13 on the `PATH`. Chaquopy uses it at build time to install yt-dlp into the app.
- The Android NDK and CMake 3.22.1 (`sdkmanager "ndk;27.0.12077973" "cmake;3.22.1"`; GitHub's runners have them, and
  the Android Gradle plugin fetches what is missing), and `git`: the build fetches transcribe.cpp at the commit
  `app/src/main/cpp/CMakeLists.txt` pins and applies the patch in `app/src/main/cpp/patches/`, for *Make subtitles*. The first build compiles it (a few minutes).
- Rust (1.85 or newer) with its Android targets (`rustup target add aarch64-linux-android x86_64-linux-android`), for
  TinyASR: the build fetches its source at the commit `app/src/main/cpp/tinyasr.cmake` pins, and stops with that
  command when a target is missing. Only an APK needs it; the unit tests and Lint don't.
- Access to registry.npmjs.org at build time: `fetchPyodide` fetches the Python that search plugins run in, pinned by
  SHA-256, once into Gradle's home.

Library versions are in `gradle/libs.versions.toml`.
They are fetched from Google's copy of Maven Central first (`settings.gradle.kts`), because Maven Central answers CI's
shared runners with HTTP 429 at busy times; Maven Central itself is asked for what the copy does not have yet.

## Build

```sh
gradle assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Tests

One command runs, for what a change touches, the checks CI runs, setting up first what they need (the Android SDK,
the engine's pinned Python packages, the Linux libraries Chaya for Windows compiles against) and giving one answer:

```sh
python3 scripts/verify.py            # the areas changed since origin/main: android, engine, desktop, site, kit
python3 scripts/verify.py --list     # which areas, and why; runs nothing
python3 scripts/verify.py --all      # every area
python3 scripts/verify.py --setup    # only set up (a cloud environment's setup script runs this)
```

It picks the areas with CI's own path rules (a test checks they still match the workflows), retries a failing Android
test class once and names it flaky if it then passes (a flaky check still fails the run), keeps each check's output in
`build/verify/<check>.log`, and the summary in `build/verify/summary.json`. On Linux it also compiles the Windows app
(`cargo clippy --workspace`) with empty stand-ins for the `engine/` and `dist/` folders CI assembles on Windows; it
removes them afterwards. Exit 0 is all passed, 1 a check failed or was flaky, 2 a check could not run here.

The suites one at a time:

```sh
gradle testDebugUnitTest                      # JVM + Robolectric (no device)
gradle testDebugUnitTest --tests 'com.chaya.app.download.*'
python -m pytest app/src/test/python          # the yt-dlp engine; needs the pinned yt-dlp (see engine.yml)
gradle connectedDebugAndroidTest              # on a connected device or emulator
```

### Pictures of the screens

A change to how the Android app looks can be looked at without a phone. This draws Home, the Library, the save sheets,
Settings, History and a new tab to PNGs, by day, by night, and at 360dp wide with text at twice its size:

```sh
CHAYA_SCREENS=/tmp/screens gradle testDebugUnitTest --tests '*ScreenPicturesTest'
```

They are for looking at, not a check: nothing compares them, and the test is skipped without `CHAYA_SCREENS`. It
also draws a video's picture going back from the player to its card, and Home's cards turning and landing, a frame at a time (`back-*.png`, `deck-*.png`). The player
itself, the browser's pages and how smooth anything feels still need a phone or CI's emulator (`ui-check`).

### Baseline profile

`app/src/main/baseline-prof.txt` names the code of Chaya's first screens for Android to compile when the app is
installed, beside what Compose and Media3 bring of their own. It is written by hand with wildcards; a package added to
the first screens is added there.

What each suite covers is in [`ARCHITECTURE.md`](ARCHITECTURE.md#tests).

The ad lists shipped in the app (`app/src/main/assets/adblock/`) are refreshed by hand now and then;
installed apps fetch fresh copies weekly anyway. `BundledListsTest` then checks that the new copies
still block common ads and still let the video sites through.

```sh
curl -o app/src/main/assets/adblock/easylist.txt https://easylist.to/easylist/easylist.txt
curl -o app/src/main/assets/adblock/easyprivacy.txt https://easylist.to/easylist/easyprivacy.txt
```

## CI

| Workflow | When | What |
|---|---|---|
| `build.yml` | every PR and push to `main` | unit tests, then the debug APK and Android Lint (`lintDebug`). Kotlin warnings fail the build, and so does any Lint finding, warnings included, not listed in `app/lint-baseline.xml` (the report is uploaded as `lint-report`). Lint's checks for newer library and SDK versions are off: they would fail on the day of a release, not because of the change. Test-only changes skip the APK and Lint; a PR that changes only `desktop/`, its workflows, `site/`, `site.yml`, `docs/` or the root's Markdown skips the job altogether (skipped, so it never holds up a merge). A failing test prints its message, and the reports are uploaded. |
| `build.yml` (manual) | *Run workflow* | also runs the instrumented tests on an emulator |
| `build.yml` (push to `main`) | a merge that changes the phone's app, or *Run workflow* on `main` | once the build passes, the release APKs signed with the release key, published on the `android-preview` pre-release as `Chaya-Android-preview.apk` for phones (`releases/download/android-preview/Chaya-Android-preview.apk`) and `Chaya-Android-preview-x86_64.apk` for emulators, replaced each time. It installs as an update over a release; a pre-release is never the repository's latest |
| `build.yml` (tag `v*`) | pushing a version tag | waits for `build` (unit tests, scriptlet tests, and Android Lint, even on doc-only tag commits) to pass, then builds signed release APKs (`app-release.apk` for phones, `app-release-x86_64.apk` for emulators and Intel Chromebooks) and publishes the GitHub Release |
| `engine.yml` | PRs touching the Python engine | pytest with the versions pinned in `app/build.gradle.kts` (`enginePackages`) |
| `device-tests.yml` | `ui-check` label on a PR, or manual | `connectedDebugAndroidTest` in a cloud emulator |
| `emulator-check.yml` | `ui-check` label on a PR, or manual | `walkthrough.py` drives the debug build and, beside it, the release build (R8-shrunk, debug-signed), including a link looked up by the engine; screenshots, screen text and logs are uploaded as `emulator-evidence-debug` and `-release`. If the emulator itself stops answering (adb refused, no app crash), the walkthrough leaves `evidence/emulator-gone` and the job walks through once more on a fresh emulator, keeping the first walk's evidence as `evidence-first-walk/`; any other failure fails at once |
| `speech-arm.yml` | PRs touching `app/src/main/cpp/`, or manual | on an ARM machine: the patched matrix products against plain sums, and Cohere Transcribe Nano hearing the same words with the ARM weight layout as without, with how long each took |
| `desktop.yml` | PRs touching `desktop/`, pushes to `main`, or `windows-v*` tags | Chaya for Windows: `chaya-core` tests, packaging tests, format/clippy checks, and window tests (`node --test`) on Linux, plus lint, tests and the NSIS installer on Windows (`chaya-windows-installer`) and the Windows tour. Publishing (`windows-test` on PRs, `windows-preview` on `main`, and `windows-v*` releases) waits for all three (`core`, `windows`, and `tour`) to pass |
| `desktop-design.yml` | PRs touching `desktop/design/` | the desktop design system's tests (`npm test`) |
| `verify.yml` | PRs touching `scripts/` or a workflow | the verification kit's own tests (`scripts/tests`), including that its path rules still match the workflows' |
| `site.yml` | PRs and pushes to `main` touching `site/`, `docs/media/`, `docs/releases/`, `docs/brand/chaya-icon.svg` or `desktop/design/` marks/fonts, plus releases | runs `npm test` and `site/build.sh` (locally: `cd site && npm test && npm run build`), then on `main` and releases stamps the newest releases and publishes to GitHub Pages |

## Chaya for Windows

The desktop app is in `desktop/`, built with Tauri 2 (Rust, Node 22). How to build it, its tests,
and what Windows needs are in [`../desktop/README.md`](../desktop/README.md).

## Releases

1. **Create a keystore once**, and back it up: losing it means a new app identity.
   ```sh
   keytool -genkeypair -keystore chaya-release.keystore -alias chaya \
     -keyalg RSA -keysize 2048 -validity 10000
   ```
2. **Local release builds:** copy `keystore.properties.example` to `keystore.properties`
   (gitignored) and fill it in. Without it, release builds fall back to debug signing, for
   checking only; never distribute that APK.
   A release APK is built for one processor type (`gradle assembleRelease -Pchaya.abis=arm64-v8a`; `x86_64`
   for emulators and Intel Chromebooks): each type adds about 43 MB of native code, and a phone needs only its own.
   Without `-Pchaya.abis`, as for debug builds, tests and the emulator checks, an APK carries both.
3. **CI releases:** set the repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`
   and `KEY_PASSWORD`, then push a tag (`git tag v0.4.0 && git push origin v0.4.0`). The tag must name
   `versionName` (raise `versionCode` with it). What changed goes in `docs/releases/android-VERSION.md`, which
   becomes the release's notes. Without git, publish a release on GitHub's website with the new tag on `main`;
   the workflow waits for the full `build` job (unit tests, scriptlet tests, and Android Lint) to pass before
   building and adding the two signed APKs, `SHA256SUMS.txt`, build provenance attestations and the notes to the
   release, and keeps it the repository's latest.

### Chaya for Windows

Releases are `windows-v*` tags; the phone's stay `v*`, and stay the repository's "latest" release.

1. **The update key, once** (done for 0.1.0). Chaya for Windows installs only updates signed with the key whose
   public half is `plugins.updater.pubkey` in `desktop/app/src-tauri/tauri.conf.json`
   (`desktop/app/src-tauri/src/update.rs` checks that the two belong together). Its private half and password
   are the repository secrets `TAURI_SIGNING_PRIVATE_KEY` (the key file's text) and
   `TAURI_SIGNING_PRIVATE_KEY_PASSWORD`. **Keep a copy of both somewhere safe, away from GitHub:** GitHub never
   shows a secret again, and without the key no copy of Chaya already installed can be updated from inside the
   app (each person would have to download the installer again). A new key is made with
   `npx tauri signer generate -w chaya-windows-updater.key` (in `desktop/app`), and its `.pub` goes into
   `tauri.conf.json`.
2. **A release:** set the version in `desktop/app/src-tauri/tauri.conf.json` and `desktop/Cargo.toml`, write what
   changed in `docs/releases/windows-VERSION.md`, merge, then tag main:
   `git tag windows-v0.1.0 origin/main && git push origin windows-v0.1.0`. Without git, publish a release on
   GitHub's website with the new tag `windows-v0.1.0` on `main` (leave *Set as the latest release* off; the
   workflow puts it back on the phone's release if it was left on). The Desktop workflow runs the full `core`
   test and lint suite alongside the Windows build and tour, and once all three pass publishes the installer,
   `SHA256SUMS.txt` and build provenance attestations on the tag's release page and refreshes `latest.json` on the
   `windows-latest` release, which every copy of Chaya for Windows reads at most once a day.
3. **Signing with a certificate** (SignPath Foundation's free certificate for open-source projects). It is off
   until the repository variable `SIGNPATH_ORGANIZATION_ID` is set; until then the installer is unsigned and
   Windows SmartScreen asks before it runs, which the release page explains. Once on, a release (a `windows-v*`
   tag) is signed with no other change. `desktop.yml` builds the program alone, hands it to SignPath through its
   GitHub Action (which checks it was built by this repository's workflow on GitHub's own runners), makes the
   installer from the signed program, hands that over too (SignPath cannot open NSIS installers, so these are two
   signing requests, each approved in SignPath if the policy asks), and then makes the update's own signature
   (`.exe.sig`) again from the signed installer, since signing changes its bytes. The uninstaller inside the
   installer stays unsigned. To set it up:
   - **In SignPath:** a project (slug `chaya`) linked to this repository with GitHub as its trusted build system;
     two artifact configurations, `program` and `installer`, each the file of that name in `.github/signpath/`;
     signing policies `test-signing` and `release-signing`, the release policy allowing the `windows-v*` tags and
     the test policy `main`; and the maintainer as approver. Make an API token for a user who may submit.
   - **In GitHub** (Settings › Secrets and variables › Actions): the secret `SIGNPATH_API_TOKEN`, and the
     variable `SIGNPATH_ORGANIZATION_ID`. Other names than the ones above go in the variables
     `SIGNPATH_PROJECT_SLUG`, `SIGNPATH_POLICY_SLUG`, `SIGNPATH_TEST_POLICY_SLUG`,
     `SIGNPATH_PROGRAM_CONFIGURATION_SLUG` and `SIGNPATH_INSTALLER_CONFIGURATION_SLUG`. A request waits up to an
     hour for its approval (`SIGNPATH_WAIT_SECONDS` to change it), then the run fails and can be run again.
   - **Try it without a release:** Actions › Desktop app › Run workflow on `main` with *test_signing* ticked. The
     run signs with the test policy's certificate (not trusted by Windows, but present: the step *Check the
     signatures* lists both files and their signer), tours the signed installer, and publishes nothing (the
     `windows-preview` build is left as it was). If SignPath refuses a request, the signing request's page in
     SignPath, linked from the step's log, says why.

### Verifying a release

Every `v*` (Android) and `windows-v*` (Windows) release publishes `SHA256SUMS.txt` and OIDC-backed GitHub build
provenance attestations (`actions/attest-build-provenance`).

```sh
# Android (in the folder containing the APK and SHA256SUMS.txt)
sha256sum -c --ignore-missing SHA256SUMS.txt
gh attestation verify app-release.apk --repo katariyaVivek/chaya

# Windows (PowerShell for checksum, or GitHub CLI for provenance)
Get-FileHash Chaya-Windows-VERSION-setup.exe -Algorithm SHA256
gh attestation verify Chaya-Windows-VERSION-setup.exe --repo katariyaVivek/chaya
```

Chaya ships as a direct APK through GitHub Releases. The Play Store is deferred: a media downloader
is close to its copyrighted-content policy, and the diagnostics assume no Play Services.

## Manual check on a phone

1. **Browse:** enter an address; back, forward and refresh work, and the keyboard closes after Go.
2. **A page with a video file:** the bar's round button turns into Save, with an amber dot; tap it. The page's main video is first,
   with the page title, and likely ads are folded away. Tap *Download*.
3. **A stream (`.m3u8`/`.mpd`):** the sheet shows *Stream* and a stream-pieces-hidden note.
   *Download* starts at the best quality; *Quality* lists one entry per rendition.
4. **Extensionless media:** on a page with nothing detected, *Scan more thoroughly* appears after a
   moment. Only after you tap it does Chaya check same-origin candidates (at most ten).
5. **A video-site link:** paste a YouTube, Instagram, TikTok, X or Pinterest link with the Paste chip, or
   share it to Chaya. The sheet finds the video and lists qualities. A YouTube download fetches
   three 10 MB pieces at a time: on a fast connection it should run well above the video's own
   bitrate. Pause it half way and resume: it carries on from where it was, not from the start.
6. **Background:** start a download and go Home. The notification shows progress, Pause and
   Cancel.
7. **Downloads:** filters, pause/resume/retry, swipe to delete with Undo, open a file. A finished
   stream shows *Saving as MP4* with a percentage, then opens as a file and appears in the
   gallery's Movies. A stream downloaded with an older build plays in the in-app player and has
   *Save as MP4* in its ⋮ menu. A finished file's ⋮ has *Share*. The grid switch in the top bar
   shows finished downloads as tiles: a post's pictures are one tile with a count, opening the
   viewer, where pinch zoom and swiping work. Kind and site chips and search narrow both views. A
   long press chooses tiles to share or delete together. An account's ZIP opens to its files, and
   a long press on one shares it or saves it to the phone. The walkthrough takes a screenshot of
   the grid.
8. **Appearance:** Home › Settings › Appearance switches between Same as phone, Light and Dark at
   once, status bar included, and the choice survives a restart.
9. **Ad blocker:** open a news site. The shield in the address bar fills in and counts what it
   blocked; ad boxes are gone. Tap it: turning blocking off for the site, or everywhere, reloads the
   page with its ads, and turning it back on blocks them again.
10. **Tabs:** the Tabs button shows how many are open and opens the tab grid: a card per tab with
   its icon, title and a picture of the page, the tab shown filled in the accent colour. Open a new
   tab with **+**, browse, switch back: the first tab is where it was, with its back button and its
   media pill. Search filters the cards; swipe a card sideways or tap its × to close it, and Undo
   brings it back; ⋮ › *Close all tabs* asks first. Force-stop the app and reopen it: every tab
   comes back, the one shown first, and the others load when shown.
11. **Bookmarks and history:** on a page, tap the star on the site pill: it fills and a snackbar
   says *Added to bookmarks*; the page leads the start screen's quick sites. Type part of a page's
   title or address: bookmarks (star) then history (clock) show under the field; tap one to open it.
   The start screen's *History* chip lists pages under Today and Yesterday; search, × and ⋮ ›
   *Clear history* work, and with *Save history* off a newly opened page is not added. The emulator
   walkthrough checks the star, the start screen tile, the History list and a suggestion.
12. **Persistence:** finish a download, force-stop the app, reopen: it is still listed. A download
   that was running comes back paused.

13. **Engine updates:** Home › Settings › Diagnostics shows the yt-dlp, yt-dlp-ejs and gallery-dl in
   use and when PyPI was last asked. When a newer yt-dlp is out, it is fetched within a day of opening
   the app and shows as waiting; force-stop and reopen, look a video up, and Diagnostics shows it in
   use. Turning *Keep it up to date* off goes back to the app's copy from the next start.

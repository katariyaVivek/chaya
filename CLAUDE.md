# CLAUDE.md

Guidance for coding agents working in this repository. `AGENTS.md` points here; keep this the one
copy.

## What this is

Chaya is a native Android app (Kotlin, Jetpack Compose, one `:app` module): a WebView browser that
detects the media on a page and downloads it, plus links from YouTube, Instagram, TikTok, X and Pinterest
looked up by yt-dlp running inside the app. It is a working app with releases, not a plan. A
Windows version (Tauri 2, in `desktop/`) has started.

## Read first

| Doc | For |
|---|---|
| [`docs/AGENT_WORKFLOW.md`](docs/AGENT_WORKFLOW.md) | How agents work here: verify first, who does what, design and review, using Codex; read before delegating |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | How the app is put together, package by package, and where each kind of test lives |
| [`docs/BUILD_AND_TEST.md`](docs/BUILD_AND_TEST.md) | Toolchain, commands, CI workflows, releases |
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | What is released, merged, and next; start here when resuming |
| [`docs/PLAN.md`](docs/PLAN.md) | The working plan for what is being built now, step by step, with [`docs/vimpo-reference.md`](docs/vimpo-reference.md) |
| [`DESIGN.md`](DESIGN.md), [`PRODUCT.md`](PRODUCT.md) | Design tokens and product register; UI work must follow them |
| [`desktop/design/README.md`](desktop/design/README.md) | The Windows app's own design system (tokens, components, motion); desktop UI work follows it |
| [`site/README.md`](site/README.md) | The download website, published to GitHub Pages; it writes in each new release itself when one goes out |
| [`LIMITATIONS.md`](LIMITATIONS.md), [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) | Scope and privacy promises; a change that affects either must update it |

`docs/history/` is background only; do not treat it as current. `aloha-core-study/` is a gitignored
local checkout of Aloha Browser's source, used for that research; it is not in the repository.

## Commands

```sh
python3 scripts/verify.py     # sets up, then CI's checks for what changed, one answer; run before every push
gradle testDebugUnitTest      # all JVM/Robolectric tests
gradle assembleDebug
gradle lintDebug              # Android Lint; a finding not in app/lint-baseline.xml fails
python -m pytest app/src/test/python
cd desktop && cargo test --workspace   # Chaya for Windows (desktop/README.md)
```

There is no checked-in wrapper jar; CI calls `gradle` directly. Building needs JDK 17, Android SDK
platform 36, Gradle 8.14.3 and Python 3.13 (Chaquopy). Versions are in `gradle/libs.versions.toml`.

## Working rules

- **Tests come with the change.** Bug fixes get a test that fails without the fix: run it once with the fix taken
  out and see it fail, rather than reasoning that it would. Test every way in to the behaviour (a first start, a
  resume, Try again, tasks restored after a restart), not only the one the bug was found through. Network code is
  tested against MockWebServer, not the internet. Work that only a device can check (Python,
  QuickJS, `MediaMuxer`) gets an `androidTest` and runs on the `ui-check` label.
- **Work that waits re-checks before it acts.** A lookup, a callback or a coroutine that resumes after waiting (on the
  network, Python, the disk) acts only if the download is still in the run it started in: the person may have paused,
  cancelled or started it again meanwhile, and their choice stands. What a restart would need (a fresh address and its
  identity) is stored before anything depends on it.
- **A state is one value.** Something that is in one of several states gets an enum or sealed type, not
  another flag beside the others; ask its properties (`DownloadState.isActive`) instead of listing states
  again. [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md#state-machines) lists every state machine and the
  layers kept apart on purpose.
- **Room migrations are explicit.** Bump the version, add a `Migration` and a migration test; never
  destructive migration.
- **Privacy boundaries are features.** Keep: the per-navigation bridge capability, redirect-free
  same-origin content-type checks only after the person opts in, URLs scrubbed before logging,
  nothing uploaded, sign-in cookies used only when the person chooses and deleted afterwards.
- **Stacked PRs.** Larger work goes up as a stack, merged in order. To update a PR, merge its base
  branch into it; do not rebase or force-push shared branches. A fix that belongs low in the stack
  goes into the lowest PR that needs it and is then merged upward, one branch at a time.
- **Commit messages** say what changed for the person using the app and why, in plain sentences,
  and name what verified it.
- **One PR per piece of work**, merged once every check is green. Add the `ui-check` label to any PR
  that touches the browser, downloads or anything only a device can show: it runs the instrumented
  tests and the emulator walkthrough, which have caught real bugs (#28, #32).
- **Warnings fail the build.** Kotlin warnings are errors (`allWarningsAsErrors`), and so is any Android Lint
  finding not in `app/lint-baseline.xml`. Fix a warning rather than suppress it; fixing a baselined finding means
  taking it out of the baseline too, so the list only shrinks.
- **CI is the Android build.** Some cloud containers' proxies block `dl.google.com`, so the Android Gradle plugin
  cannot be fetched and Lint cannot run; check with `curl -sI https://dl.google.com/android/maven2/`. Where it answers,
  `python3 scripts/verify.py --setup` installs the SDK (and writes `sdk.dir` in the gitignored `local.properties`), and
  `gradle --max-workers=2` keeps Maven Central from answering 429. Where it does
  not, pure-Kotlin code can still be compiled and tested with a scratch Kotlin/JVM Gradle project whose source set
  points at the repo's files; keep such code free of Android imports so this stays possible.
- **Chaya for Windows** (`desktop/`) is Tauri 2. Code that does not need the window goes in
  `desktop/core`, plain Rust, tested with `cargo test`. Its UI follows `desktop/design`.
- **`chaya_engine` is shared.** The phone runs it through Chaquopy; Windows runs it as a program
  (`chaya_engine/cli.py`, `desktop/engine/`). A change to it must keep both working.
- **pytest rewrites tracked `.pyc` files** under `__pycache__/`; run
  `git checkout -- '*__pycache__*'` before committing.

## Chaya's mark

The two suns: an amber sun, its shadow-twin, one line of light through both. Its rules, in full in
[`desktop/design/README.md`](desktop/design/README.md) (Mark):

- **One source.** Its geometry is the named constants in `desktop/design/chaya-mark.js`; no stored path strings.
  The sidebar's resting markup in `desktop/app/ui/index.html` is what `markMarkup()` writes (a test checks), and
  the icon files come from `desktop/app/scripts/icons.mjs`. Change the constants, then regenerate both.
- **The silhouette stays.** Every state shows two suns. A state may tuck the twin, draw or flatten the line, but
  never hides the twin, merges the two, or changes a sun's size.
- **At rest it is complete**, with no script: the line across, the twin out. Motion is eased out with no overshoot,
  a pure function of time, drawn by setting attributes, not rebuilding markup; none at all with reduced motion.
- **Its motion means something:** progress draws the line and brings the twin out; a stream is a light crossing
  the sun; paused holds; offline is calm; finishing settles it. Its state comes from `ui/mark-state.js`, one value.
- **Its colours are its own** (`--mark-light`, `--mark-shadow`, the same in both themes), the twin always the
  darker, as a shadow is. It is the one filled amber shape; the interface's accent stays light, never paint.
- **Not Claude's mark.** A single disc with a line through its middle reads as Claude's; keep the twin in view.
- The phone's launcher icon is this mark too, written from the same constants by `docs/brand/android-icon.mjs`.

## Things that have bitten us

- Passing tests are not proof that a race is gone: 1,021 tests passed on a download that, refused at its first
  request, then waited forever (#169), because every test of the refresh reached it through Try again. Test each way in.
- A test that writes a partial file before a download starts must use the name Chaya gives that download: a file
  already there makes Chaya pick "Clip (2).mp4", so the test's bytes are never read and the check it meant to exercise
  never runs (four Windows tests in #168 failed for that reason, not the code's).

- Media3's `DownloadManager.currentDownloads` leaves out completed and failed downloads; look those
  up in `downloadIndex`. Used without a `DownloadService`, the manager also starts paused.
- Media3 recognises HLS only by the exact type `application/x-mpegURL`; given
  `application/vnd.apple.mpegurl` it treats the address as one plain file. Pass every stream type
  through `StreamMime.forMedia3` before it reaches Media3.
- `HttpDownloader` must keep a call registered until its body is read, or pause/cancel during the
  transfer do nothing.
- Every WebView must handle `onRenderProcessGone`, including the throwaway one a page's popup gets.
  Otherwise one renderer crash ends the whole app, with no Java crash report.
- LeakCanary's root view watcher reads its own resources through every dialog, and WebView's dialogs (a
  `<select>` list, a date picker) carry WebView's resources, so debug builds closed on any drop-down. Debug
  builds install LeakCanary without it (`app/src/debug/.../LeakWatching.kt`).
- `minSdk` is 26 and core library desugaring is off, so a newer `java.time` call (`LocalDate.ofInstant` is API 34)
  crashes older phones while every test passes: Robolectric runs on the desktop JVM, the emulators on API 34.
  Lint's `NewApi` check is what catches it.
- The phone compiles regexes with ICU, not the JVM the unit tests run on, and ICU refuses some of Java's syntax:
  `Regex("(?U)\\s+")` passed every test and closed the app on the first download that touched subtitles.
  `AndroidRegexTest` reads the sources for it; for Unicode white space use `Subtitles.isSpace`, not `(?U)`.
- Kotlin's inlined functions report line numbers beyond the end of the file in stack traces;
  find the real call site, not the reported line.
- The cloud emulator's legacy SwiftShader GL translator (`-gpu guest` falls back to it on our system image, and
  `swiftshader_indirect` is the action's default) segfaults on a RenderThread while Android draws video, and the
  emulator vanishes with no app crash. CI's emulators use `-gpu lavapipe` (ANGLE); a vanished emulator's cause is
  in the kernel log (`fatal signal`), which the emulator check prints.
- Gradle parallel project execution stays off (Chaquopy + KSP fail on a project lock).
- quickjs-kt requires compileSdk 36 and a Kotlin compiler that reads 2.4 metadata; KSP 2.3 needs
  AGP 8.13 or newer. Upgrade these together.

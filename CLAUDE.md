# CLAUDE.md

Guidance for coding agents in this repository (`AGENTS.md` points here; keep this the one copy).

## What this is

Chaya downloads the media on a page and from links (YouTube, Instagram, TikTok, X, Pinterest, looked up by yt-dlp
running inside the app). Two apps, both released: Android (Kotlin, Jetpack Compose, one `:app` module, a WebView
browser) and Windows (Tauri 2, in `desktop/`). They share the Python engine, `chaya_engine`.

## Read first

| Doc | For |
|---|---|
| [`docs/ROADMAP.md`](docs/ROADMAP.md) | What is released, merged and next; start here when resuming |
| [`docs/AGENT_WORKFLOW.md`](docs/AGENT_WORKFLOW.md) | How agents work here: verify first, who does what, review, using Codex |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | How each app is put together, its state machines, and where each kind of test lives |
| [`docs/BUILD_AND_TEST.md`](docs/BUILD_AND_TEST.md) | Toolchain, commands, CI workflows, releases |
| [`DESIGN.md`](DESIGN.md), [`PRODUCT.md`](PRODUCT.md), [`desktop/design/README.md`](desktop/design/README.md) | Design and product rules; UI work follows them (the last for Windows) |
| [`LIMITATIONS.md`](LIMITATIONS.md), [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) | Scope and privacy promises; a change that affects either updates it |

`docs/history/` is background, not current.

## Commands

```sh
python3 scripts/verify.py                 # sets itself up (including .githooks), runs CI's checks for what changed
python3 scripts/verify.py --setup         # sets up tools and activates .githooks locally (runs no checks)
python3 scripts/verify.py --no-setup      # runs checks without setup (what .githooks/pre-push runs)
gradle testDebugUnitTest --tests 'com.chaya.app.download.*'   # one part, while working
cd desktop && cargo test -p chaya-core    # Chaya for Windows' core
```

There is no Gradle wrapper; call `gradle`. `scripts/verify.py` (and `--setup`) configures local Git `core.hooksPath`
to `.githooks`: `pre-commit` runs fast checks on staged files (such as `cargo fmt --check` for Rust edits), and
`pre-push` runs `python3 scripts/verify.py --no-setup`. If a required check cannot reach `dl.google.com` (some cloud
proxies block it), the hook exits non-zero and points to the log in `build/verify/`: say so, and let CI run the
Android checks.

## Working rules

- **Tests come with the change.** A bug fix gets a test that fails without it: run the test once with the fix taken
  out and see it fail. Test every way in (first start, resume, Try again, restored after a restart), not only the one
  the bug came through. Network code is tested against a local server (MockWebServer, `testserver.rs`), never the
  internet. What only a device can check (Python, QuickJS, `MediaMuxer`) gets an `androidTest`.
- **A state is one value.** An enum or sealed type, not another flag beside the others; ask its properties
  (`DownloadState.isActive`) rather than listing states.
- **Work that waits re-checks before it acts.** A lookup or callback that resumes after waiting acts only if the
  download is still in the run it started in; the person's pause or cancel stands. Store what a restart would need
  before anything depends on it.
- **Room migrations are explicit:** bump the version, add a `Migration` and a migration test; never destructive.
- **Privacy boundaries are features.** Keep: the per-navigation bridge capability, same-origin content-type checks
  only after the person opts in, URLs scrubbed before logging, nothing uploaded, sign-in cookies used only when the
  person chooses and deleted afterwards.
- **Warnings fail the build:** Kotlin warnings, clippy, and any Lint finding not in `app/lint-baseline.xml`. Fix
  rather than suppress; a fixed baselined finding leaves the baseline too.
- **`chaya_engine` is shared:** the phone runs it through Chaquopy, Windows as a program (`chaya_engine/cli.py`). A
  change keeps both working. On Windows, code that needs no window goes in `desktop/core` (plain Rust).
- **PRs:** one per piece of work, merged when every check is green. Larger work goes up as a stack, merged in order;
  update a PR by merging its base into it, never by rebasing or force-pushing a shared branch. Add `ui-check` to a PR
  that touches the browser, downloads or anything only a device shows (it runs the emulator walkthrough).
- **Commit messages** say what changed for the person using the app and why, in plain sentences, and what verified it.
- **Chaya's mark** (the two suns) has its own rules in [`desktop/design/README.md`](desktop/design/README.md#mark). Its
  geometry lives only in `desktop/design/chaya-mark.js`: change the constants, then regenerate the markup and icons.
  Every state shows both suns; never one disc with a line through it, which reads as Claude's mark.

## Things that have bitten us

- 1,021 passing tests missed a download that waited forever after its first refusal (#169): every test reached it
  through Try again. Test each way in.
- A test that writes a partial file before a download starts must use the name Chaya gives it; a file already there
  makes Chaya pick "Clip (2).mp4" and the test checks nothing (#168).
- `minSdk` is 26 with no desugaring: a newer `java.time` call (`LocalDate.ofInstant`, API 34) passes every test and
  crashes older phones. Lint's `NewApi` catches it.
- The phone compiles regexes with ICU, which refuses some Java syntax: `Regex("(?U)\\s+")` passed every test and
  closed the app. `AndroidRegexTest` checks the sources; use `Subtitles.isSpace` for Unicode white space.
- Every WebView handles `onRenderProcessGone`, the throwaway popup one too, or one renderer crash ends the app.
- Media3: `currentDownloads` leaves out completed and failed downloads (read `downloadIndex`); without a
  `DownloadService` the manager starts paused; HLS is recognised only as `application/x-mpegURL`, so pass stream types
  through `StreamMime.forMedia3`.
- `HttpDownloader` keeps a call registered until its body is read, or pause and cancel do nothing.
- Debug builds install LeakCanary without its root view watcher, which closed the app on any WebView drop-down
  (`LeakWatching.kt`).
- Gradle's parallel project execution stays off (Chaquopy and KSP fail on a project lock). quickjs-kt, compileSdk 36,
  Kotlin 2.4, KSP 2.3 and AGP 8.13+ are upgraded together.
- CI's emulators use `-gpu lavapipe`: SwiftShader segfaults while Android draws video and the emulator vanishes with
  no app crash; the cause is in the kernel log the emulator check prints.

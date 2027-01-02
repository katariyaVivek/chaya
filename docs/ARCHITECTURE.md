# Architecture

How Chaya is put together. One Gradle module (`:app`), package `com.chaya.app`, Kotlin and Jetpack
Compose, with a small Python engine for video sites. Library versions live in
`gradle/libs.versions.toml`; this document avoids repeating them.

## The ways media gets in

```
 Browsing a page ──► detection/ ──► ranked media sheet ──┐
 A YouTube/Instagram/TikTok/X link ──► platform/ ──► platform sheet ──┼──► download/ ──► Downloads screen
 "Share › Chaya" from another app ──► (same as a link) ──┘
 A file's name ──► filesearch/ ──► found files ──► download/ (a video's page ──► platform/)
```

1. **A page you browse.** Media flowing through the WebView is detected, ranked and named, and shown
   in one sheet with the page's main video first.
2. **A link to a supported site** (YouTube, Instagram, TikTok, X, Pinterest), from the page you are on, the Paste
   chip, or Share. The on-device engine looks it up and offers one choice per quality.
3. **A file's name.** The engine asks free indexes for files called something like it (`filesearch/`).
4. Whichever way, the choice becomes a download task owned by `DownloadManager`.

## Detection (`detection/`)

Two layers run in parallel and merge by normalized URL:

- **Network:** `MediaInterceptor` watches `shouldInterceptRequest` and returns `null`, so the page
  loads untouched. It recognizes media by extension and manifest MIME type.
- **DOM:** `assets/detection/chaya_media_detector.js` is injected into each page. It scans
  `<video>`/`<audio>`/`<source>`, Shadow DOM and same-origin iframes, hooks fetch/XHR, and watches
  mutations. It also reports page and player hints (title, `og:video`, JSON-LD, player size,
  duration, play state, ad containers) as `PageMeta`.
- **The bridge:** `MediaBridge` is the `@JavascriptInterface`. Every call must carry a 256-bit
  capability issued per navigation and given only to the top-level document, so cross-origin
  iframes cannot call native code. Detection state is scoped to a navigation generation, so a
  late callback from an old page cannot touch the new one.
- **Files a page saves** (its own Download button): WebView's `DownloadListener`, set in `createChayaWebView` and on the
  throwaway popup, reports a `PageDownload` (`browser/PageFiles.kt`). `BrowserScreen` queues them, offers rather than
  saves one that came without a recent touch or typed address (`AdBlockSession.personActedWithin`), and closes a tab
  that was opened only for the file. A file on a server becomes a `DetectedMedia` with a `fileName` and goes through
  `DownloadManager` like any other. WebView does not say a link's `download` name, and a `blob:` file is only in the
  page, so `assets/detection/chaya_page_files.js` runs at every document's start: it offers the name of a clicked link
  and holds the file behind it (the page may revoke its address at once), over a `WebMessageListener`. `PageFiles`
  takes such a file 1 MB at a time, only for an address WebView reported, and `DownloadManager.saveReceived` lists it
  once whole. `HttpDownloader` refuses a web page that comes in place of a file (`DownloadError.WebPageInstead`).
- **Frames from other servers:** `assets/detection/chaya_frame_agent.js` runs at the start of every
  embedded frame's document (`WebViewCompat.addDocumentStartJavaScript`, origin rule `*`), never in
  the page itself. It reports video/audio elements and its player's fetch/XHR answers that are media
  by extension, by `Content-Type`, or by a body starting with `#EXTM3U` or `<MPD`. It reports them to
  the page's detector by `postMessage`, and resends them when the detector asks. The detector relays
  them to `MediaBridge.onFrameMedia` with its capability. The bridge accepts an address only if
  `MediaInterceptor.wasRequested` saw the browser ask for it on this page. The frame's address
  becomes `DetectedMedia.refererUrl`, then the download task's page, so its requests name the player
  as their referrer.
- **Opt-in check:** `ContentTypeSniffer` verifies extensionless endpoints (`/media/abc123`) only after
  the person taps *Scan more thoroughly*. It sends at most ten same-origin `HEAD` requests and
  never follows a redirect, so session cookies cannot leak to another origin.

What the sheet shows:

- `MediaUrlClassifier` hides stream pieces (`.ts`, `.m4s`, `seg-N`, `init`) and merges byte-range
  requests of one file.
- `MediaRanker` picks the main item, using `AdHosts` and the ad-container hints to fold likely ads
  away.
- `MediaNamer` gives items real names (the page title for the main video), so saved files are
  called `Title (720p).mp4`.

## Ad blocking (`adblock/`)

Android's WebView cannot run extensions, so Chaya blocks with uBlock Origin's lists itself: EasyList and EasyPrivacy,
shipped in the app, and, fetched, uBlock Origin's own lists (filters, badware, privacy, quick fixes, unbreak, with the
sub-lists they `!#include`), Peter Lowe's list, IndianList, and AdGuard's Mobile Ads and Popups (their uBlock Origin
builds). Beside the lists,
which know ad hosts by name, Chaya has defences of its own that need no name: a guard against pop-ups and redirects,
and video ads emptied on every site.

- `adblock/engine/` is plain Kotlin with no Android in it. `FilterEngine` reads the Adblock Plus
  format of the lists, with uBlock Origin's additions (about 200,000 rules). Bare `||host^` rules go in a set,
  looked up by the request's host and its parents. The other rules are indexed by one whole word of their
  pattern and tried only on addresses containing it; a rule with no such word, by the sites its `$domain` names;
  the hundred or so left are tried on every request. Exceptions, `$important`, `$third-party`
  (by registered name: OkHttp's public suffix list), `$domain`, `$denyallow`, `$to`, `$badfilter`, `$all`, kinds of
  request, `$redirect` (Chaya's stand-ins, `RedirectResources`) and page-wide exceptions (`$document`, `$elemhide`,
  `$generichide`) are honoured, and `$document` blocking rules keep the person from scam pages. A regular
  expression rule applies when it has a word to index it by, or options that narrow it; one this phone's engine
  reads differently from a browser's is skipped. uBlock's `!#if` sections are read as uBlock Origin on a phone reads
  them (`ListConditions`). Rewriting options (`csp`, `removeparam`...) are skipped, never half-applied. Procedural
  hiding (uBlock's `:has-text`, `:upward`, `:xpath`, `:matches-css`... and `#?#` rules) is kept by site
  (`CosmeticRules.procedural`) and run in the page by the `chaya-hide` scriptlet, which looks again as the page
  changes; a procedural rule for every site is not applied, as uBlock does not apply one, and a `:style` that could
  load something is refused. A request whose kind cannot be told only meets rules that name no kind.
  `shouldBlockNavigation` is uBlock's strict blocking: a page may not go to a host the lists block for every kind
  of request, to an ad pop-up, or to a page a `$document` rule blocks.
- `ScriptletRules` keeps the lists' scriptlets (`##+js(...)`), by site (and for a `site>>` rule, the frames of
  that site's pages), with their exceptions. The `trusted-` ones are taken only from uBlock Origin's own lists, as
  uBlock does. `assets/adblock/chaya_scriptlets.js` is Chaya's own implementation of the ones it carries (every
  name in `ScriptletRules.NAMES`; a Node test checks none is missing): property traps, timer, event and
  `window.open` defusers, JSON, XHR, fetch, XML (VAST) and stream playlist (`m3u-prune`) rewriting, JSONPath edits
  in uBlock's dialect (`json-edit*`, `edit-inbound-object`, which uBlock's YouTube rules use on what the player
  sends), cookie and storage values, link cleaning, and the ad-blocker-detector stand-ins. WebView runs it at the start of every
  document (`addDocumentStartJavaScript`), before the page's scripts, and it asks `ChayaScriptlets` (a
  `@JavascriptInterface` handing out only rules from the public lists) what the document's address gets. This is
  what takes the ads out of YouTube's player data and stops pop-unders. Its tests run in Node (`app/src/test/js`).
- Chaya's own three scriptlets run first in every document where ads are blocked (`AdBlockSession.BUILT_IN`).
  `chaya-youtube` acts only on YouTube's sites: an ad that still starts in the player is run to its end and its
  Skip button pressed, and the boxes ads leave in feeds and beside the video are hidden.
  `chaya-video-ads` empties VAST and VMAP answers (a video ad server's) read through XMLHttpRequest or fetch, and
  sets JW Player, Fluid Player, Playerjs and Plyr up without their ad settings; what it changes on every page keeps
  looking like the browser's own to a page that checks. `chaya-guard` reports the link or form the person tapped
  (`ChayaScriptlets.tap`): the link as it was when the finger went down, if the page swapped it, and no link for
  an invisible one laid over the page (an ad's click-catcher), which then lets the next tap through.
- `NavigationGuard` (one per WebView) decides from those taps what the person asked for. A page, or a new window,
  may go to another site only on a tap on a link leading there (its address, the same page, or a link carrying
  it, as `/out?url=` links do), or as a redirect within moments of a navigation the person asked for (a typed
  address, a bookmark, a tapped link). The same site, the sites in the tab's history and well-known sign-in pages
  always go. Anything else is stopped: quietly when no tap set it off, or with *Open* offered (`BlockedPage`, a
  snackbar, once a minute per host) when one did. A tap report is believed only just after a real touch on the
  view (`fingerOnPage`), so a page cannot vouch for its own pop-ups; an app's link (`intent:`, `market:`) opens
  only when the tapped link was exactly it or redirected to it. A page sending itself to another site with no tap
  counts as a redirect page (t.co's) only within a second of its document starting (`documentStarted`, from
  `onPageStarted`); an ad's timer, or a meta refresh, that fires later is stopped. A sign-in page is let through
  while the page is still on its way from what the person asked for.
  A video or sound file on another site (by its extension) may be gone to on any tap, unless the lists name its host:
  a Download button's script does that, and it is no ad's page.
- `CosmeticRules` turns element-hiding rules into CSS. Rules for the site, and the few rules for
  every site that have no class or id to look up, go in the page script. The rest (about 13,000
  `.ad-banner`-style rules) are handed out by the classes and ids the page actually has: the script
  collects them as elements appear and asks `ChayaCosmetic` (a `@JavascriptInterface` that hands
  out only selectors from the public lists, so it needs no capability).
- `AdBlocker` (one per app) holds the engine and `AdBlockSettings` (on/off, allowed sites).
  `AdBlockSession` (one per WebView) knows the page shown, answers `shouldInterceptRequest` for a blocked request
  (before `MediaInterceptor`, so an ad is never offered for download) with the stand-in its rule names, the
  stand-in for Google's ad libraries (IMA, AdSense, GPT, Analytics) wherever they are blocked, or an empty 204,
  judges navigations and windows with the lists and its `NavigationGuard`, and counts what it blocked. A page
  the person typed or opened from a bookmark is never blocked. What sites' service workers fetch reaches no
  WebViewClient, so `AdBlocker.watchServiceWorkers` registers a `ServiceWorkerClientCompat` when the browser
  opens; `interceptForWorker` judges each request by the site the worker belongs to (its referrer).
- `FilterLists` reads the lists shipped in `assets/adblock/`, or fresher copies fetched once a week (EasyList's
  from easylist.to, IndianList from easylist-downloads.adblockplus.org, uBlock Origin's from
  ublockorigin.github.io, Peter Lowe's from pgl.yoyo.org, AdGuard's from filters.adtidy.org). uBlock Origin's are
  not shipped (they are GPLv3; Chaya is MIT), nor the others, so they
  are fetched the first time the browser opens. A uBlock Origin list's `!#include` lines are fetched from beside it
  (only a plain name, on the same server) and joined in, one level deep, as uBlock does; copies saved by a Chaya
  that did not (`FORMAT` 1) are fetched again at once. All lists are fetched before any is replaced, and a copy, or
  a sub-list, that does not look like a list keeps the old ones. The lists are read in the background when
  the browser first shows (a second or two); pages load unblocked until then.

## Video sites (`platform/` and `src/main/python/chaya_engine`)

- `PlatformMatcher` recognizes a link to a single video on a supported site.
- `PlatformEngine` runs **yt-dlp inside the app** through Chaquopy (Python 3.13). It only looks a
  link up and returns the title, poster and formats; Chaya's own downloader fetches the files.
  `chaya_engine.extract` wraps yt-dlp and classifies its errors.
- **Pictures in posts.** yt-dlp only sees videos: it fails on a post of photos and keeps only the
  videos of a carousel. On Instagram it still reads the whole post without a sign-in, so the engine
  runs it with `_KeepingInstagramIE`, which keeps that post, and `posts.instagram_post` turns its
  pictures and videos into items. gallery-dl (`chaya_engine.posts`) lists the rest: X posts, and an
  Instagram post yt-dlp could not read (gallery-dl needs a sign-in there). Both are asked only when
  a post holds pictures, so a single video still gets yt-dlp's quality choices. The answer is
  `LinkState.FoundPost`: every item in the post, each saved as it is.
- **A whole account as one ZIP.** `ProfileMatcher` recognises account pages (instagram.com/name,
  x.com/name). `ProfileLister` asks `chaya_engine.profiles` (gallery-dl) to list the account's
  posts, with the person's sign-in only when they chose it on the sheet; the choice is part of the
  archive's address, `chaya-archive:<site>:<name>[?signin]`. One gallery-dl lookup runs at a time,
  because its settings (including the sign-in) are global.
- `JsSolver` runs yt-dlp's YouTube challenge-solver scripts in QuickJS (quickjs-kt), because a phone
  has no Deno or Node.
- `FormatSelector` turns yt-dlp's format list into one choice per quality. YouTube serves picture
  and sound separately, so a choice is often a picture plus a sound to join. It prefers the
  original-language, plain (non-DRC) audio and SDR video.
- `PlatformLinks` owns lookups: one at a time, late answers for a link already left are dropped,
  answers are kept for 20 minutes (the addresses expire), and failures are explained, not
  retried silently.
- `WebViewSignIn` offers, never applies by itself, the browser's existing sign-in for a site. The
  cookies are written to a temporary file for yt-dlp and deleted right after the lookup.

### Finding files by name (`filesearch/`, `chaya_engine/search.py`)

- `search.search(source, words, kind, cache, newest, sites)` asks one place: `odcrawler` (ODCrawler's Elasticsearch, its own fuzzy query on
  names and addresses), `archive` (the Internet Archive's search with `~`, then the files inside each item), `eyedex`
  (its results page; it forgives no typo, so words it does not know are asked again as ODCrawler's names spell them) or
  `sites` (yt-dlp's `ytsearch` and `scsearch`), one of `catalogs.py` (Dailymotion, PeerTube, Audius, NASA, F-Droid,
  arXiv), `torrents` (`torrents.py`), `mine`, the person's own, or `known`, what is remembered of those. It answers JSON: results, or why there are none.
- `own_sites.py` reads the sites the person lists: front page, feeds, sitemap, then the pages these lead to, a few
  seconds at every search, remembered as one JSON file a site in the cache folder. `status` reads them when the list
  changes, and forgets any site no longer in it: the app's list is the only list. Pages come over six connections a
  site, each used again for the next page, and are taken in in the order they were met.
  Both apps ask `known` beside `mine`: it asks nobody, so its files show at once (`SourceAnswer.Known`, `knownAlready`)
  until the full answer takes their place. `names.py` keeps the words of a site's names by length and picks the few worth
  scoring; it may pick too many, never too few (`test_names.py` compares it with scoring every name).
  It stays in the listed site or folder but for one step, to the pages an album shows by their pictures.
- `page_media.py` reads an ordinary page for what it plays (yt-dlp's generic reader) or links to (`own_sites`' parser),
  when `extract` is asked with `page` (`--page`): only for a result the person saves from the list, and when such a
  download's address is looked up again. A pasted address without it is still `unsupported` at once and opens as a page.
  Every connection yt-dlp makes for a page goes through `_PublicRH`, to the public internet alone and without cookies.
  The phone shows the answer in `LinkSheet` over the results, with a `PlatformLinks` of the search's own; Windows in the
  row (`lookUpResult`). `LinkSaving.kt` starts the download for both the browser and the search.
- `plugins.py` runs qBittorrent's search plugins, listed among the sites by their address on GitHub. The file is parsed
  before it is kept, and never run in the engine on the phone but in `PluginBox` (`plugins/PluginBox.kt`,
  `assets/plugins/`): Python compiled to WebAssembly (Pyodide, fetched by `fetchPyodide`, pinned by SHA-256), in a worker
  of a hidden WebView, so in the process without permissions that Android gives web pages. Three walls, each enough by
  itself: WebAssembly has no way out but what `worker.js` gives it, the page's Content-Security-Policy refuses scripts and
  connections that are not its own, and `answerTo` answers nothing but the box's own files and `ask/<run>`. That is how a
  plugin gets a page: a synchronous request, which `Pages` in `plugins.py` fetches from the public internet alone, without
  cookies, 60 pages of 8 MB at most. What it tells is a stranger's words: rows are capped, and one that leads to a private
  address is dropped. After 20 seconds its worker is ended. `runner.py` makes the `helpers` and `novaprinter` modules a
  plugin expects, and `urllib`, ask that way.
  On Windows the same runner is held by `box.py`: a process of the engine's own that runs CPython compiled to WASI in
  Wasmtime, given its library to read and two pipes to ask and tell through, and nothing else; no window is needed. The first plugin takes some seconds,
  while that Python is made ready for the processor, and it is kept in the cache folder. The apps' `isPlugin` must cover every address `is_plugin` takes.
  `PluginBoxOnDeviceTest` sends plugins at the walls in a real WebView, `desktop/engine/test_box.py` at Windows' own.
- Every name is scored by the engine itself (`score`, 0 to 100: each word's edit distance, longer words weighing more,
  a number as a longer word), so results of different places sort together.
- `_still_there` asks each file's server for one byte before it is listed, each server once first, so a dead one is
  waited for once. `_is_public` refuses addresses on the person's own network, redirects included, and the connection goes to the very
  address that was judged (`_PublicOnly`), so a name cannot answer differently the second time: anyone can put an
  address in an index.
- `FileSearch` asks all the places at once and shows each answer as it comes. Python cannot be stopped halfway, so an
  answer to a search already left is dropped by its number. Each *Find files* on the back stack has its own search
  (`FileSearchViewModel`); the five minutes' memory below and the last search asked are shared (`SearchMemory`). Answers serve the same search again for five minutes (on
  Windows, in `files.rs`), all but those of the person's sites, of which every search knows more. A file is saved by `DownloadManager` as any link is; a
  video's page is handed to `SharedLinks`, as a shared link is.
- Tested in Python against a local server (typos, dead links, redirects, private addresses, each place's failures), in
  Kotlin (parsing, late answers, *Try again*, the screen), and on a device through Chaquopy (`EngineOnDeviceTest`).

### How the engine stays current

The app carries pinned copies of yt-dlp, yt-dlp-ejs and gallery-dl (`enginePackages` in
`app/build.gradle.kts`, also passed to the app as `BuildConfig.ENGINE_PACKAGES`). Sites change
faster than APKs ship, so the app fetches newer releases itself.

- **Checking.** `EngineUpdater` asks PyPI's JSON API (`/pypi/<name>/json`, with `If-None-Match`, so
  an unchanged answer is a 304) about once a day, shortly after the app is opened
  (`ChayaApplication.checkEngineSoon`, from `MainActivity`). A
  newer yt-dlp brings the yt-dlp-ejs its metadata names (`Requires-Dist: yt-dlp-ejs==…`), because
  yt-dlp checks its solver scripts against that release. `PyPackaging.kt` reads versions,
  requirements and markers: a release whose requirements the bundled libraries do not meet (asked
  of Python through `chaya_engine.paths.installed_version`), or that needs another Python, is
  refused and remembered.
- **Fetching.** Only the `py3-none-any` wheel, only from files.pythonhosted.org, checked against
  PyPI's SHA-256, opened to see that it holds the package, the version it should and no native code.
  `chaya_engine.paths.compile_wheel` then compiles it into a zip of `.pyc` files
  (`filesDir/engine/<name>-<version>.zip`), because a wheel's sources would be compiled again at
  every start (about a second on a desktop, several on a phone).
- **Choosing.** `EngineSets` keeps the sets and their state in `filesDir/engine/state.json`.
  When Python starts (`PlatformEngine.python()`), before anything imports yt-dlp, it puts the
  newest trusted set at the front of `sys.path` (`chaya_engine.paths.use`). Imported modules are
  never swapped under a running engine, so a set fetched today is used from the next start.
- **Trust.** A new set is checked on the first start that uses it: `selftest.status` must report its
  versions, the solver registered, and gallery-dl's post links. If it does not, `paths.drop` takes
  it off `sys.path` and forgets its modules, the set is skipped from then on, and the last good set
  or the app's copy is used instead. A check the app died during counts as failed. A set whose
  engine fails twice in a row (an error escaping `chaya_engine`, not a link that cannot be used) is
  skipped from the next start. The two newest good sets are kept, so there is a fallback besides
  the app's copy.
- **Diagnostics** shows the versions in use, a set waiting for the next start, when PyPI was last
  asked and what came of it, and the switch that turns updates off (the app's copy is then used
  from the next start).

## Downloads (`download/`)

- `DownloadManager` owns every task and its state machine:
  `QUEUED → DOWNLOADING ⇄ PAUSED → COMPLETED | FAILED | CANCELLED`. Task IDs are shared by memory,
  Room rows and downloader callbacks.
- Files go through the `MediaDownloader` seam; production uses `HttpDownloader` (OkHttp) with
  `Range` resume, forwarded cookie/User-Agent/Referer, `Content-Disposition` names and silent
  cancel. Cancel, pause and delete stop a transfer at any point; `onComplete` never fires after a
  cancel.
- YouTube's files (`googlevideo.com`) are fetched in 10 MB pieces, three at a time
  (`HttpDownloader.PIECES_AT_ONCE`), because one request goes at about the speed of playback. Each
  piece is written at its place in the file, and `PieceLog` keeps `<file>.pieces` listing the whole
  ones, written before the first byte. A resume asks only for the missing pieces; a file from
  before, fetched one piece after another, keeps the whole pieces at its start. A piece answered
  with anything but its range makes the rest go one at a time. A piece that fails then (a second
  403, say) fails the download, and the record stays for the retry. Every piece's call is
  registered, so cancel reaches them all.
- A `DownloadRequest` from the engine carries its own headers and optionally a separate sound. Such
  a task fetches the picture, then the sound (each into `<name>.part`, renamed when whole), then
  `MediaMerger` (`Mp4Merger`, using Media3's `Mp4Muxer` for MP4 and Android's `MediaMuxer` for
  WebM) joins them losslessly. What is left to do is decided
  from which files exist, so pause, resume, a killed app and a retried join all work. A join cannot
  be stopped halfway, so a pause or cancel during it takes effect when it ends: the joined file is
  thrown away and both tracks kept, and a resume while it still runs lets it finish instead of
  starting a second. The card says which half is on its way (*Picture*, *Sound*), then *Joining
  picture and sound*. H.264, HEVC, and AV1 pictures with AAC sound are joined into MP4; VP8 and
  VP9 pictures with Opus or Vorbis sound are joined into WebM.
- A download looked up from a link keeps a `LookupSource` (the link, whether the lookup used the sign-in, the choice
  made, and per track a `TrackIdentity`: yt-dlp's `format_id`, exact `filesize`, and a googlevideo address's `lmt`;
  an invented id or an estimated size is absent). After a first 401/403 (or on *Try again*) `DownloadManager`
  asks `Relookup` (`LinkRelookup`) for the same format by id, and a track's saved bytes are kept only when old and
  fresh identity are both whole and equal and `MediaDownloader.holdsSameBytes` (the last 64 KiB held, asked of the
  fresh address, compared byte for byte) agrees; otherwise the track's file and piece log are deleted. A 416 counts
  as "already whole" only without a piece log. A second denial ends in `DownloadError.RefusedAgain`;
  `DownloadTask.canTryAgain` is what the screen asks. Tests: `DownloadManagerRefreshTest`,
  `HttpDownloaderResumeTest`, `LinkRelookupTest`, `ChayaDatabaseMigrationTest` (7 to 8).
- Failures are classified by `DownloadError` (network, HTTP status, storage full, unsupported,
  could not combine, …), which decides the message and whether *Retry* is offered. A 50 MB
  free-space check runs before starting.
- **ZIP archives** (`startArchive`) are the fourth kind of task. Like the two-file join, what is
  left is worked out from files in `<name>.items/`: the list (written whole, or not at all), then each
  file not yet fetched, then the ZIP. Pause stops the listing through a stop file and the transfer
  through the downloader; a file the site no longer has (404/410) is skipped and named in
  `not-saved.txt`. When a file request is denied (401/403), the archive switches back to
  `FindingPosts` and relists once per run into a staged list, merging fresh URLs with already-saved
  and already-gone entries in `list.jsonl` so downloaded media is never re-fetched or dropped if its
  post disappears. Post-refresh 401/403 refusals are deferred until the fetch pass ends so a pause,
  cancel, delete, or network drop never leaks `.gone` markers; if zero media files were saved after
  refresh, the archive keeps `.items/`, fails with `DownloadError.RefusedAgain`, and offers *Try
  again* (which forces a fresh relist before fetching). A file that fails on the way is asked for
  again after 3 s, 15 s and a minute; a connection or server still failing after that fails the
  archive for a later retry, and any other file still failing is skipped like a gone one, so one bad
  file never holds up the rest. The card counts files ("40 of 120 files"); those counts are not
  stored.
- **Torrents** (`startTorrent`, `torrent/`) are the fifth kind, on Android 9 and newer. `LibtorrentDownloader` runs
  libtorrent through libtorrent4j. Its session, which others can reach, exists only while a torrent downloads, and the
  native library is first loaded then, never as the app starts. Files arrive in `<name>.items/files/`, with what is needed
  to go on in `<name>.items/resume`; they stay there when whole, since moving them could be cut short: the task becomes
  the first file and the others are inserted as finished tasks, in one transaction. More than 100 files are packed by
  the archives' packer. The one session has each torrent once, so a second tap goes on with the one that is there. Alerts of
  the library are freed when their handler returns: read them inside it. The library also replaces the handler of
  SIGSEGV; Android's runtime keeps its own first, and the unit tests load Java's `libjsig` for the same. Tests:
  `LibtorrentDownloaderTest` (a real torrent from a second session on the same computer, `Sharer`),
  `DownloadManagerTorrentTest`, `BrowserPageDownloadTest`, and `TorrentOnDeviceTest` on a device.
- `DownloadService` is the foreground service with progress and Pause/Cancel actions.
- Finished files are copied to public storage (Movies/Music/Pictures/Downloads) through MediaStore.

## Streams (`streaming/`)

- HLS/DASH go through Media3's `DownloadManager`, wrapped by `StreamDownloader`. Content IDs derive
  from task IDs (`chaya_task_<id>`), so pause/resume/delete still work after the process dies.
  Each start or resume tags Media3's `DownloadRequest.data` with the task's current run token (while
  preserving chosen `streamKeys`), so late asynchronous `STATE_FAILED` and `STATE_STOPPED` callbacks
  are guarded under `lockOf(id)` and dropped if a newer run, pause, or cancellation owns the task.
  Pausing is per download (`setStopReason`); the manager itself is resumed at start-up only after
  `restore()` reconciles persisted entries—removing orphans and pausing active Media3 entries whose
  Room row is `PAUSED`, `CANCELLED`, or `FAILED`—because without a `DownloadService` Media3 starts
  paused.
- A stream's requests (playlists, pieces, keys, and the manifest the quality picker reads) go through
  `BrowserCookieHttpDataSource`, which follows redirects itself and asks the WebView's cookie store at every
  hop for that address's own cookies, as the page would send them: a redirect or a piece on another site
  gets that site's cookies, never the first one's, a Secure cookie goes only over HTTPS, and two streams at
  once each send their own. User-Agent, Referer and Origin are scoped per stream download (keyed by task ID
  and seeded from Room on restart before Media3 resumes) and per playback session rather than by manifest
  origin.
- `ManifestHelper` lists renditions for the quality picker: one entry per rendition, best
  preselected, sizes estimated when the duration is known.
- **Streams are saved as MP4 files.** Media3 downloads a stream's pieces into its cache. When the
  last piece is in, `DownloadManager` keeps the task downloading for one more phase: *Saving as
  MP4*. `Media3StreamExporter` runs Media3 Transformer over the stream's own download request (so
  the downloaded renditions are the ones read), through a data source that reads only the cache,
  and only once Media3's index reports the download complete: a missing piece fails the export
  instead of being fetched. Transformer copies the samples as
  they are when the MP4 container can take them, and re-encodes only otherwise
  (`ExportResult`'s conversion process says which). It writes with Media3's `InAppMuxer`, not
  Android's `MediaMuxer`, which aborted the whole app (a native `SIGABRT` in `MPEG4Writer`) on
  a real HLS stream; a bad stream now fails its export instead. The file is written beside its final name
  (`.mp4.saving`), checked (the tracks Transformer reported are there, the duration matches),
  renamed, and only then is the cached copy removed; the task then completes like any file and
  goes to Movies (Music for sound only). Free space for both copies is checked first.
- **Whatever goes wrong, the cached copy stays.** A failed or stopped export (pause, cancel) leaves
  the task completed in the cache, where it plays in the in-app player (`ui/player/`), with the
  reason on its card and *Save as MP4* in its menu; streams downloaded before this have the same.
  The saving phase is kept in memory, like an archive's counts: an app killed mid-export brings the
  task back paused, and resuming finds every piece cached and saves it again.
- **Saved videos play in Chaya** (`ui/player/PlayerScreen.kt`, `ui/player/PlaybackService.kt`, Stage's phone player):
  `PlaybackService` (a Media3 `MediaSessionService` with `foregroundServiceType="mediaPlayback"`) owns the single
  `ExoPlayer` and `MediaSession`, configured with decoder fallback, `USAGE_MEDIA` / `AUDIO_CONTENT_TYPE_MOVIE` audio
  focus, becoming-noisy pause (unplugging headphones), and `C.WAKE_MODE_LOCAL` so audio continues with the screen off
  and lock-screen / notification controls stay live. `PlayerScreen` connects through `MediaController` and does not
  pause on `ON_PAUSE`; explicitly leaving the player with Back or Close stops `PlaybackService` so sound never plays
  with no way to stop it, and `onTaskRemoved` stops the service when paused or idle while keeping active playback alive.
  `onConnect` refuses an app Android does not trust with media (no media control permission, no notification access).
  Trusted external controllers (SystemUI, Bluetooth) can only control transport on the active session: `onConnect`
  strips `COMMAND_SET_MEDIA_ITEM` / `COMMAND_CHANGE_MEDIA_ITEMS` and custom commands, `onAddMediaItems` and
  `onSetMediaItems` reject arbitrary URIs, and `PlaybackService` only loads saved downloads by task id from
  `DownloadManager` (a file from the file, a stream still only in Media3's cache through `DefaultMediaSourceFactory`,
  waiting for `restored` after a process restart), attaching local-only poster artwork and a `sessionActivity`
  `PendingIntent` targeting `MainActivity` with `OpenedDownloads.EXTRA_DOWNLOAD_ID` (which deduplicates an already-open
  player screen). Pictures, sound and ZIPs open as before (`playsInChaya`). Where playback stopped is kept per download
  (`PlaybackPositions`, `Watched`) by `PlaybackService` on pause, playback end, task switch, stop, `onTaskRemoved`, and
  destroy: the player starts there unless it was in the first 5 seconds or the last 10, Home's deck leads with the
  video left part-way (*You stopped at 4:12*), and deleting a download forgets it. The layout is one value
  (`PlayerLayout`: `UPRIGHT`, `ACROSS`, `TALL`, `PIP`), from the screen's shape, whether a tall video was put full screen,
  and whether `MainActivity` is in picture-in-picture mode; `PlayerTurn` says what full screen and Back do to the phone.
  Picture-in-picture (`PlayerPip.kt`, `MainActivity` with `supportsPictureInPicture="true"`) renders only the video
  surface in `PlayerLayout.PIP`, clamps video aspect ratios to `[100/239, 239/100]` with `sourceRectHint`, auto-enters
  on going home while a video plays on Android 12+ (`setAutoEnterEnabled`) and via `onUserLeaveHint` on Android 8–11
  (never for sound-only files or outside the player), offers manual entry in `PlayerSettingsSheet`, and pauses playback
  while persisting `PlaybackPositions` if the floating window is dismissed so audio never continues with no way to stop
  it. The rules behind the gestures and settings are pure and
  tested (`PlayerModes.kt`: a video's shape, the double taps' streak, the speeds, the sleep timer); the sleep timer
  (`PlaybackSleepTimer`) runs inside `PlaybackService` so both timed countdowns and *End of video* pause playback and
  persist `PlaybackPositions` even with the screen off, syncing state to `PlayerScreen` via session extras.
- **Subtitles and the transcript** (`subtitles/`, a port of `chaya-core`'s `subtitles` with its tests): the engine
  lists a link's subtitles (`subtitles=True`), `Subtitles.pick` takes the language spoken as Windows does, and
  `DownloadManager` fetches them as the download starts, beside it and never in its way (`SubtitleStore`, by
  download id, as SRT in app-private files; a cookie goes only to the video's own site). The player reads them off
  the main thread and draws them itself (`SubtitleOverlay`), and lists them as the transcript (`Transcript`), the
  line being said in ink and kept in view; a line tapped plays from it. Deleting the download deletes them.
- **Chapters** (`subtitles/Chapters.kt`, a port of `chaya-core`'s `chapters`): the engine lists a video's chapters with
  every answer; `Chapters.read` puts them right (in order, none overlapping or past the end, fewer than two are none),
  and `SubtitleStore` keeps them beside the subtitles as "12.chapters". The player draws the seek bar in pieces, one a
  chapter (`ChapterTrack`), names the chapter playing, and lists them in a sheet (`ChapterSheet`).
- **Finding by words** (`find/Find.kt`, a port of `chaya-core`'s `find`, both held to
  `desktop/core/tests/fixtures/find.json`): every word typed in any order, case and accents aside; the nearest spellings
  only when nothing holds them, and then `Kept.closest` is set and the screen shows `ClosestNote`. The Library, history,
  bookmarks, tabs, the address bar's suggestions and `LineSearch` all ask `FindQuery`. [`FIND.md`](FIND.md) has the rules
  and what they were chosen from.
- **Search across every line said** (`subtitles/LineSearch.kt`, a port of `chaya-core`'s `search`): every finished
  video's subtitle lines in memory (`ChayaApplication.lineSearch`), folded for case and accents, a file read again only
  when its size or time changed. The Library's search box asks it as the typing pauses (`DownloadsViewModel.searchLines`)
  for the videos the kind and site chips leave in view; `SaidRow` says how often the words are said and `SaidSheet`
  lists the lines, a tap playing from that time (`Screen.playerRoute(id, atMs)`).
- **Files that are programs** (`library/FileRisk.kt`): `rememberCarefulOpener` stands before every place that opens a saved
  file in another app, and asks first when the file's name or first bytes say it is an app. A new such place goes through it.
  On Windows `open_download` does it with `core/src/risk.rs`, and opens the file when it is asked for again (`Warned`).
- **The person's own videos** (`download/OwnVideo.kt`): The Library header's *Import from this phone* opens the picker
  (`OpenDocument`); `DownloadsViewModel.addOwnVideo` keeps the read permission and `DownloadManager.addOwnVideo` lists
  the file as a finished download whose address is `chaya-own:` plus the document's (`isOwn`, `ownUri`), playing
  through `exportedUri`. `deleteTask` only takes it out of Chaya and releases the permission; `CachedLibraryFiles`
  takes its tile's frame from the document.
- **Subtitles put right** (`subtitles/SubtitleFixes.kt`, a port of `chaya-core`'s `fix`; `SubtitleEdits.kt`): a line's
  words corrected or taken out, the track shifted, or stretched between two lines put right (`Retime.of`). `SubtitleEdits`
  writes the SRT through `SubtitleStore.write` and keeps each file as it was for Undo (the last 20 per video, in memory).
  The player opens `FixSheet` from the transcript (a long press, or its pencil) and shows `FixedBar` with Undo.

- **Translation** (`subtitles/Translate.kt`, a port of `chaya-core`'s `translate`; `Translations.kt`,
  `TranslationJobs.kt`): `Translator` asks the person's model in batches, each with the title and the transcript, and
  keeps every line in step by its number. `TranslationJobs` runs one per video in the app's scope and reports
  `Translating` (one value: `Idle`, `Running`, `Failed`); `TranslationStore` keeps a version for each language and
  model in `12.translations.json`, written after every batch, and which is shown. The player's `TranslateSheet` starts,
  stops and chooses; `Transcript` draws the version shown under the original, and `VideoTranslations.captions` puts it
  under the original or in its place (`TranslationPlace`) for `SubtitleOverlay` and a clip's export.
  `keepOnlyTranslation` makes a whole version the subtitles (`SubtitleStore.replace`), deleting the original and its
  word timings.

- **Highlights** (`subtitles/Highlights.kt`, a port of `chaya-core`'s `highlights`; `HighlightJobs.kt`): ranges of
  lines the model picks, checked and timed by their lines, kept in `12.highlights.json`. The player's `HighlightsSheet`
  lists and finds them; `HighlightMarks` draws them in amber under the seek bar.

- **Clips** (`subtitles/Clips.kt`, a port of `chaya-core`'s `clips` and the snapping in Windows' `clips.js`):
  clips put right and kept in `12.clips.json`. The transcript chooses lines (`chosen`, `onChoose`); the player's
  `ChosenBar`, `ClipsSheet` and `ClipEditor` make, list and trim them on `ClipTimeline`, drawn from frames and the
  sound's loudness (`ui/player/ClipMedia.kt`: `MediaCodec` into `PeakMeter`, `MediaMetadataRetriever`).

- **Export** (`subtitles/ClipExport.kt`, a port of `chaya-core`'s `export` without ffmpeg; `ui/player/ClipExporter.kt`):
  Media3 Transformer cuts the clip (`ClippingConfiguration`), draws its lines with `SubtitleBurn` (a `BitmapOverlay`,
  one bitmap per line), and with a size to fit scales it (`Presentation`) and sets the encoders' bit rates. The file
  is made in the cache (`clips/`, shared through the FileProvider) and saved to Movies on request. `ExportPanel` sits
  under the clip's timeline (`Exporting`: `Idle`, `Running`, `Done`, `Failed`).

## Subtitles made on the phone (`speech/`, `src/main/cpp`)

transcribe.cpp, built by CMake from the commit Windows uses, with `chaya_transcribe.c` as its bridge, twice for arm64: a
baseline (`chaya_transcribe`) and one for ARMv8.2 cores with half precision and dot products (`chaya_transcribe_fp16`,
several times faster), chosen by `/proc/cpuinfo` and run on the fast cores (`CpuChoice`). One patch
(`patches/transcribe-fast-weights.patch`) lays the weights out for ggml's ARM matrix code, which transcribe.cpp doesn't
ask for, and lets lengths and row counts that aren't a multiple of four use the quick code: on four Neoverse N2 cores 28 s
of speech went from 2.5 to 1.4 s with Cohere Nano and from 3.2 to 1.8 s with Parakeet. `speech-arm.yml` checks it on ARM. `Transcriber` runs Cohere
Transcribe Nano (`SpeechModel.NANO`, fourteen languages, the first choice) and Parakeet Ultra (`SpeechModel.PARAKEET`, 25
European languages) with it: each piece is cut into windows of 20 to 30 s at their quietest moment; one the model got
stuck on, saying the same thing until it ran out of room, is heard again in halves; the words come with their times and
get back the spaces of the text; and the language, which neither model says, is told from the words (`LanguageGuess`).
`SpeechLines`, Windows' `speech::lines` ported with its tests and fixtures (read from `desktop/core/tests/fixtures`),
cuts them into lines. `SpeechModels` fetches a model once, resumably, kept only when its SHA-256 is the pinned one, and
deletes the ones Chaya used to use (`deleteRetired`, at start). Every piece is evened out first (`Leveler`: soft speech lifted up to +20 dB, silence left alone, nothing clipped), so
a quiet voice is heard.
TinyASR (`speech/TinyAsr.kt`) is a Rust library built by `src/main/cpp/tinyasr.cmake` from a pinned commit, behind the
small bridge `chaya_tinyasr.c`, which Kotlin feeds a second of sound at a time, so nothing calls back. Its models are
the `SpeechModel.TINYASR_…` entries, one for each few languages (`SpeechModel.languages`), each in a folder of its own
with its voice detector, kept gzipped as they come and unpacked only while they load. It must be told the language, so
its `Engine.OnPhone` carries one, which is part of the engine's key: a making carries on only in the same language.
`SpokenLanguage` remembers the last chosen. On long speech that mixes two languages it goes silent for up to 17 s, so
`SecondLook` finds every stretch of 2.5 s or more with sound but no words and has it heard again, in windows of 4 to
8 s, leaving out a neighbouring word heard twice at the edges; on 25 minutes of Hindi tutorials with English in them,
that took the words wrong from 24% to 10%. Thai, Lao and Burmese, which come a phrase at a time, are cut into words.
`SubtitleStore.forgetSubtitles` deletes a video's subtitles with what was made from their lines (translations,
highlights), keeping chapters and clips, so new ones can be made; `TranslationStore.remove` deletes one version;
`SpeechModels.delete` frees a model. Translation asks for a sentence over several lines as a whole (`Translator.sentences`)
and ends a full batch where a sentence does. An `Engine` is chosen per video: `OnPhone` (Cohere Nano, Parakeet or TinyASR) or `Cloud` (`CloudSpeech`: Groq's
`whisper-large-v3`, OpenAI's `whisper-1` or Google's `gemini-transcribe-1` with the key saved under AI model, or
`OWN`, the person's own address and model (`OwnSpeech`, kept by `AiKeys` with its key under `speech`), through
`CloudListener`. Its `Wire` says how: `WHISPER` sends each piece as WAV to `/audio/transcriptions` and reads back
`verbose_json` with word times; `GEMINI` puts the WAV, base64, in a request to Google's Interactions API
(`/v1beta/interactions`, verbatim, word timestamps, `store: false`) and reads the `word_info` annotations, each word
shown up to where the next starts so it keeps its punctuation, a segment to each sentence. Either way it becomes a
`Transcript`, so the same `SpeechLines` cut it). `SpeechJobs` runs in the app's scope in two lanes (`Lane`): one video on the phone and one sent
to a service at the same time, others waiting their turn (`Making`: `Idle`, `Waiting`, `Fetching`, `Listening`,
`Failed`; `isWorking`). While any works, `SpeechService` (a data-sync foreground service with a partial wake lock) keeps
the app running with a notification (`SpeechNotice`) and *Stop*. After each piece, and after each window of Cohere
Transcribe's or Parakeet's, what was heard is kept as a `Partial` (`SpeechProgress`, `<id>.partial.json` beside the
subtitles), so making that was stopped, refused, or ended with the app carries on from there with the same engine. What was
asked for is kept in `SpeechWanted` until it is made, fails or is stopped by the person. When Android closes the app in the
middle, or ends its background work (`pauseAll`), `SpeechJobs.resume` starts it again: when Chaya comes to the front
(`MainActivity.onStart`), or when Android restarts the service, which is sticky. One started again three times with nothing
more heard is given up, so a model the phone has no room for can't close the app for ever. Why Android closed it goes to
Diagnostics. *Stop* says `Idle` at once and ends the engine under way:
`Transcriber.stop`, TinyASR between seconds, `CloudListener.cancel`. The sound decoded by `ClipMedia.decodePcm` into `Sound16k`'s five-minute pieces, each heard
and shifted to its place, and the lines written as the video's SRT through `SubtitleStore.write`.

## The person's own AI model (`ai/`)

A port of `chaya-core`'s `ai`, for translation and highlights. `AiModel.kt` lists the services (`AiService.ALL`), what
the person chose (`AiSettings`), why a request failed (`AiError`, one sealed type, each with a sentence) and where a
service is reached (`Endpoint.of`: plain `http://` only on the home network, so a key never crosses the internet
unencrypted). `AiClient` speaks the two protocols over OkHttp (OpenAI's chat completions, Anthropic's Messages), lists
models and runs *Test*; it is tested against MockWebServer. `AiKeys` keeps the choice and each service's key in the
`chaya_ai` preferences, the key sealed with AES-GCM by a key made in the Android Keystore (`KeystoreLock`, checked on a
device by `KeystoreLockTest`); `backup_rules.xml` and `data_extraction_rules.xml` leave that file out of backups and
transfers. On the phone a model on a PC (Ollama, LM Studio) has no address of its own: the person gives the PC's.
Settings › AI model is `AiModelScreen`, from Home's Settings; messages give the way there as
`Directions.AI_MODEL`, and the player's subtitle card links to it.

## Storage (`database/`)

Room, currently schema version 10. Every version change has an explicit migration (most recently
`MIGRATION_8_9` for history and bookmark timestamp indexes and `MIGRATION_9_10` for the
post-download subtitle pipeline columns on `downloads`); destructive migration is never used.
Progress is kept in memory and only state changes are written.

- `downloads`: one row per download. Since v7, `group_key` (the post's address and title) ties the
  files saved from one post together, so the library shows them as one tile; older rows stay
  ungrouped.
- `history` and `bookmarks` (v6, `BrowsingEntities.kt`): one row per address. A page that finishes
  loading in any tab updates its history row (title, time, visit count) in one transaction
  (`HistoryDao.recordVisit`). `history/BrowsingRecord` wraps both: it records only http(s) pages
  and only while the *Save history* switch is on (SharedPreferences), stars and unstars, clears a
  span, and builds the address bar's suggestions from every bookmark and the 5,000 pages visited last (`FindQuery`):
  bookmarks first, then pages with a word beginning with what was typed, then by visits divided by one plus the days
  since the last one.

## Diagnostics (`diagnostics/`)

All on the device: an event log (500-entry ring plus rotating files, URLs stripped of query and
fragment before they are logged), a crash reporter that writes a file and chains to the default
handler, and opt-in local insights. Nothing is uploaded; a report leaves the phone only through
Share. Reached from Settings (Settings › Diagnostics), which opens from Home and from the Library's menu.

## UI (`ui/`, `browser/`, `downloads/`)

- `browser/`: tabs, each a WebView kept alive across navigation with its own interceptor, bridge
  and ad-block session (`BrowserTabs`, `BrowserTab`). Only the tab shown reports to the browser's
  state (`RetainedWebViewCallbacks` rebinds callbacks atomically); a tab not shown keeps its own page
  state as it loads (`backgroundCallbacks`), and `BrowserViewModel.switchTab` swaps that state in
  and out. A link a page opens in a new window, on a tap, opens in a new tab.
- **Tabs come back.** `TabStore` keeps them in `filesDir/tabs/`: an index (order, address, title, the
  tab shown) and per tab its WebView history (`WebView.saveState`, marshalled by `WebViewStates`),
  a picture of the page (`TabPictures`: a third of its size, WebP at about 70%) and the site's icon.
  It is written, one file at a time off the main thread, when a tab is left, when its page
  finishes, and when the app goes to the background. At start every saved tab comes back
  *discarded*, address and history only; the tab shown gets a WebView with its history restored,
  the others get one when first shown. At most four WebViews live at once
  (`BrowserTabs.toDiscard`): the one shown least recently is discarded, its history kept on disk,
  so up to 50 tabs can be open.
- **A page's renderer can stop** (it crashes, or Android takes its memory back). Every WebView,
  including a popup's, handles `onRenderProcessGone`, so only that page goes. The tab shown gets a
  new WebView and its page again, unless it stopped within the last ten seconds
  (`RendererLoss`); then it waits for Reload. Other live tabs become discarded and load again when
  shown.
- `ui/components/TabGrid` is the full-screen tab switcher: the header (*3 tabs*, ⋮ for *Close all tabs*),
  search by title and address, two columns of cards (swiping or × closes with Undo), and Chaya's bar with Tabs
  lit, whose + is New tab.
- `ui/components/ScreenHeader` is the header every screen has, its actions `HeaderButton` circles; `settings/` is
  the Settings screen it leads to from Home (Appearance, AI model, Speech models, Diagnostics).
- `ChayaWebView` is every tab's WebView: a long press on a link or picture reads its hit test into `PressedOn` (one
  value) for `PageMenu`, *Web search* is added to WebView's bar for chosen words when WebView leaves it out (no app on
  the phone takes web searches; `MainActivity` turns either search into a new tab), and pulling the page down at its top reloads it (`PullGesture`, fed only once WebView over-scrolls at the top, so a list scrolled inside the
  page scrolls first). All of it goes through `RetainedWebViewCallbacks` to the screen shown.
- `BrowserChrome` is the address bar, which collapses to the site name on a
  page, with the ad blocker's shield and count. Under the page is Chaya's bar (`home/ChayaBar`), whose ink circle
  `PageFind` sets: Save for what the page has (a site's video, an account's posts, what it plays), else a new
  tab. The sheets (`ui/components/`) sit on top.
- `downloads/`: the list (cards per state, All/Active/Done filters, swipe to delete with Undo, Share
  in a finished file's ⋮) or the grid, switched from the header and remembered. `DownloadsContent`
  is the screen without its view model, so tests drive it directly.
- `library/`: the grid of finished downloads. `libraryItems` puts a post's files (same `groupKey`)
  on one tile, and `LibraryFilter` narrows by kind, site and title in both the list and the grid.
  `PictureViewer` shows pictures full screen with pinch and double-tap zoom and a pager. A post
  swipes inside itself; a lone picture swipes among the other lone pictures. Videos still open as
  before. A long press chooses several to share or delete. `ZipContents` lists an account's ZIP with
  `java.util.zip` and takes out one file at a time into `cache/library/zip/<id>/`, guarding against
  names that climb out of that folder. `CachedLibraryFiles` keeps video frames (from
  `MediaMetadataRetriever`, a second in, 480 px wide) in `cache/library/frames/`. Both are deleted
  with their download. `LibraryIntents` builds the share sheet and *Save to phone* (MediaStore,
  Android 10+).
- `ui/theme/`: the design tokens from [`../DESIGN.md`](../DESIGN.md), and `ThemeSettings`, the
  person's choice of light, dark or the same as the phone (kept in SharedPreferences).
- `SharedLinks` holds a link shared from another app until the browser picks it up;
  `history/PagesToOpen` does the same for a page picked on the History or Bookmarks screen
  (`history/HistoryScreen`, `history/BookmarksScreen`), which the navigation host answers by going
  back to the browser.

## State machines

Much of the app is something that is in one of a few states and moves between them. Where those states are
one value, impossible combinations cannot be written; where they are spread over flags and nullable fields,
every change has to keep them consistent by hand. This is where each one lives. Add a state to the type,
not another flag beside it.

| What | States | Where | Kind |
|---|---|---|---|
| A download's life | `QUEUED → DOWNLOADING ⇄ PAUSED → COMPLETED \| FAILED \| CANCELLED` | `download/DownloadState` (its diagram and `isActive`, `isUnfinished`, `canResume`) | One enum, stored |
| What a running download is doing | picture → sound → join; list → files → ZIP; Media3 pieces → *Saving as MP4* | `DownloadManager.runTracks`, `runArchive`, `startSavingAsFile` | Worked out from files on disk, so a killed app resumes |
| What its card says it is doing | `FetchingPicture`, `FetchingSound`, `Joining`; `FindingPosts`, `FetchingFiles` (then *Making the ZIP*); `FindingPeople`, `FromPeople`; `SavingAsMp4` | `download/DownloadStep`, `DownloadTask.step`; the card's text from `progressOf` | Sealed type, in memory only; dropped whenever the task stops running |
| The sheet over the page | none, media, link, account, a stream's qualities, the ad blocker, the notification question (with its `AskedDownload`) | `browser/BrowserSheet`, `BrowserUiState.sheet` | One value: one sheet at a time, closed together on home or a tab switch, and on a new page except the ad blocker's (`forNewDocument`) |
| Android's notification question | asked (the sentence), then waiting for Android's answer | `BrowserSheet.Notifications`, then `BrowserScreen`'s `awaitingPermission` | One value at each step; the answer is taken once (`answerNotifications`) |
| A page | start screen, loading, loaded | `BrowserUiState.startedPage` / `finishedPage`, keyed by `navigationGeneration` | Pure functions; a late callback from an older document changes nothing |
| *Scan more thoroughly* | not offered → offered → asked (`ThoroughScanRequest`) → done | `BrowserViewModel.offerThoroughScanAfterDelay`, `requestThoroughScan`, `completeThoroughScanRequest` | Two fields, one at a time |
| A link's lookup | `Idle`, `Looking`, `Found`, `FoundPost`, `Failed` | `platform/LinkState`, `PlatformLinks` (a ticket drops late answers) | Sealed type |
| A stream's qualities | `Loading`, `Ready`, `Error` | `ui/components/QualityPickerState`, inside `BrowserSheet.Quality` | Sealed type; an answer fills only the picker still waiting for it |
| A tab | shown, live in the background, discarded; renderer lost | `BrowserTab`: `saved == null` is shown, `webView == null` is discarded; `RendererLoss` | Nullable fields, used from the main thread only |
| An engine set | `NEW → TRUSTED \| BAD`, `checking` while its first start runs | `platform/EngineSets` (`state.json`) | Enum, stored; a check the app died during counts as failed |
| *Test* or the model list in Settings › AI model | `Idle`, `Asking`, `Said` (its words, worked or not) | `ai/AiModelScreen.kt` (`Checking`) | Sealed type |
| A video's translation | `Idle`, `Running` (lines done of all), `Failed` (its words) | `subtitles/TranslationJobs.kt` (`Translating`) | Sealed type, one per video in a `StateFlow`; what is translated is on disk, so a stop loses nothing |
| Finding a video's highlights | `Idle`, `Running`, `Failed` (its words) | `subtitles/HighlightJobs.kt` (`Finding`) | Sealed type, one per video in a `StateFlow` |
| Saving a clip | `Idle`, `Running` (how far), `Done` (the file), `Failed` (its words) | `ui/player/ExportViews.kt` (`Exporting`) | Sealed type, in the player only |
| Making a video's subtitles | `Idle`, `Waiting`, `Fetching` (the model, bytes of all), `Listening` (percent), `Failed` (its words) | `speech/SpeechJobs.kt` (`Making`) | Sealed type, one per video in a `StateFlow`; one video at a time on the phone and one at a service; how far each got kept on disk as a `Partial` |
| An engine update check | `NOT_DUE`, `UP_TO_DATE`, `DOWNLOADED`, `REFUSED`, `FAILED` | `EngineUpdater.Outcome` | Enum |
| Windows: a download | `Queued → Downloading ⇄ Paused → Completed \| Failed`, steps `Picture`, `Sound`, `Joining`, `Saving` | `desktop/core/src/download/manager.rs` | Rust enums, stored |
| Windows: the panel open | none, Settings, the ad blocker's shield, what the page holds | `desktop/app/ui/panels.js` (`onePanel`), used by `main.js` | One value: opening a panel closes the one open; Escape or its ✕ closes it. Each is the one side sheet (`app.css`, `.sheet`), in one place at the window's right edge, which the page steps aside for |
| Windows: "Found on this page" offered | the one address it last opened itself for, or was kept closed at (`''` with none) | `desktop/app/ui/found.js` (`offerFound`), kept in `main.js` as `foundOfferedFor` | It opens itself once per address with something to save on it, only with no other panel open and room for the page beside it (else the pill lights); closed, it stays closed there; leaving the page forgets it. Beside the page, which steps aside for it (`pageBounds`), never over it |
| Windows: the player editing a clip | the clip chosen (`playing.cut`), or none | `desktop/app/ui/main.js` (`showEditing`, from `cutClip()`) | Not a state of its own: the player is the clip's editor while a clip is chosen (`player--editing`), and back or Esc lets the clip go first, then the player |
| Phone: the place shown | `Home` (first), `Browse` (the browser), `Library` (Downloads), each over Home | `ui/navigation/ChayaNavHost.kt` (`go`), `home/Place.kt` (`Place`, `PlaceStep`), `home/ChayaBar.kt` (`ChayaBar`) | The back stack's top, never a flag; Back in Browse is `browser/BackStep.kt`'s one answer, for the phone's Back and the bar's arrow: the page's history, then the tab it was opened from (`TabFrom`, saved with the tab), the tab's own start page, or the file search's results, and only then Home; *Find files* stays under the browser opened from it, so its results are as they were. From the Library it is the browser's page when the Library was opened from the browser (`Place.opensOver`), else Home. A shared link, a page from History or Bookmarks, or Home's "+" brings Browse forward (`PlaceStep`: kept if shown, so the browser handling a link is not swapped for a new one; gone back to if behind; opened if not there); its pages live in `WebViewHolder`, and the page state of the tab shown in a `BrowserViewModel` scoped to the activity, not the browser's screen, so they are as they were left even after the screen leaves the back stack. The browser's bar has Home (Chaya's, not its start page, which is a new tab's) and the Library, which opens over the page; out of sight its pages are paused (`WebView.onPause`) |
| Phone: Home's deck | the cards dealt for the day, the one in hand, and the one just laid on it (`Deck`) | `home/Deck.kt` (pure, `DeckTest`), shown by `home/DeckView.kt` | Dealt once a day from what is saved and where videos were left (`Deck.deal`), then only kept up (`keepUp`): deleted cards go, newly saved ones land on the card in hand. Saved with the screen, so the card in hand survives the player and the app being closed; never while a finger is on it |
| Phone: Chaya's mark on Home | `IDLE`, `SAVING` (with progress), `UNKNOWN` (a stream), `PAUSED` | `home/Saving.kt` (`SavingNow.mark`, from all the downloads), drawn by `ui/components/ChayaMark.kt` | One value, worked out each time the downloads change, as on Windows; its numbers are written from `chaya-mark.js` (`MarkGeometry.kt`), and `ChayaMarkTest` holds its motion to that file's frames |
| Phone: the player's layout | `UPRIGHT` (picture, name, lines, controls under), `ACROSS` (phone turned, picture filling the screen), `TALL` (a tall video filling the upright screen; in both full-screen layouts, a slim row of controls over the picture steps aside while playing), `PIP` (floating video-only window without controls, gestures, transcript or sheets) | `ui/player/PlayerLayout.kt`, `ui/player/PlayerPip.kt`, used by `PlayerScreen` and `MainActivity` | From the screen's shape, whether a tall video was put full screen, and `MainActivity.isInPictureInPictureMode`, never stored; `PIP` takes precedence over orientation. Its full-screen button turns the phone (`turnTo`) or toggles `TALL`, and leaving the player lets it turn freely again. The activity handles rotation and PiP transitions itself (`configChanges`), so neither restarts the video |
| Windows: the sidebar's place | `home`, `browse` (offered while any tab is open), `library` | `desktop/app/ui/shell.js` (`placeOf`, from `browsing` and `showing-downloads`; `railed` only for `browse`) | Worked out from the views, never stored; the Library comes first, over Home or a page; the player and viewer are layers over a place, not places. The sidebar is the one way between places: only pages are tabs, and the strip shows only for `browse` (`stripShown`) |
| Windows: Chaya's mark | `idle`, `saving` (with progress), `unknown` (a stream), `paused`, `offline`; a rise in `saved` settles it | `desktop/app/ui/mark-state.js` (`markState`, from all the downloads), drawn by `desktop/design/chaya-mark.js` | One value, worked out from the downloads each time they change; the drawing eases between states as a pure function of time |

Kept apart on purpose, because they are layers rather than one state:

- The phone's tab grid is `BrowserScreen`'s own flag. It is about the tabs, not the page, so it stays open
  through the tab switches and new documents that close a sheet. It hides when a sheet opens.
- On Windows, the Library (`showing-downloads`, the sidebar's Library place), the player and the viewer each
  cover the page's place and stack: the player opens from the Library and closes back to it. `showPageView` asks
  whether any of them is shown, and while one is, the page keeps its place and size underneath. Without a page, the Library takes Home's place. Home shows the video to carry on
  with (`continue_watching` in `desktop/core/src/video.rs`: the one stopped part way most recently, else the newest
  saved video, as `heroOf` picks), what is under way, and one row of the newest saved (`shelfColumns`).
  `browsing` is whether a page is open at all, and `playing` is the video in the player, not a mode.

## Tests

| Where | What | Runs |
|---|---|---|
| `app/src/test/java` | JVM and Robolectric tests: state machine, MockWebServer transfers, Room migrations, Media3 stream pipeline, Compose UI | every PR (`build.yml`) |
| `app/src/test/python` | pytest for `chaya_engine`, against the pinned yt-dlp | PRs touching the engine (`engine.yml`) |
| `app/src/androidTest` | On a device: Python/yt-dlp and QuickJS, an engine update compiled and imported (and a broken one falling back), the real `MediaMuxer` join, the whole two-file save, ad blocking in a real WebView | `ui-check` label or manual (`device-tests.yml`); also *Run workflow* on `build.yml` |
| `.github/scripts/walkthrough.py` | Drives the debug and release apps in an emulator and saves screenshots, screen text and logs. An emulator that stops answering is told apart from the app dying, and gets one fresh emulator for a second walk | `ui-check` label or manual (`emulator-check.yml`) |

## Chaya for Windows (`desktop/`)

A released Tauri 2 app: the window, its themes, recognising links, looking them up, downloading (plain
files, qualities whose picture and sound are joined by a cut-down ffmpeg, and HLS and DASH streams), a
built-in browser with ad blocking, and the player with subtitles, translation, highlights, clips, chapters
and search. [`../desktop/README.md`](../desktop/README.md) has the layout.

- `desktop/core` (`chaya-core`) is plain Rust with no window in it, the desktop's equivalent of the
  phone's Android-free Kotlin. `links` recognises links with the phone's rules and test table.
- **Looking up a link is the phone's engine.** `chaya_engine` runs as a program (`chaya_engine/cli.py`)
  in a Python the installer carries, with the same pinned packages, and QuickJS-ng (`qjs.exe`) for
  YouTube's challenges: off the phone, `jsc_provider` stands aside and yt-dlp's own QuickJS provider
  runs. `desktop/engine/prepare.py` puts the engine together from pinned, checksummed downloads.
  `chaya-core` reads its answer (`media`, ported from `PlatformMedia`) and picks one choice per quality
  (`formats`, ported from `FormatSelector`, with its tests and the same saved YouTube answer).
- **Downloads** (`chaya-core`'s `download`) follow the phone's design in Rust: `http` fetches into a
  `.part` file with `Range` resume and the site's headers (reqwest, with Windows' own TLS); `manager`
  owns every task, `Queued → Downloading ⇄ Paused → Completed | Failed`, three at once, kept in
  `downloads.json`; `error` sorts failures as `DownloadError` does. Retry looks the link up again for
  a fresh address. Both are tested against a local test server (`download/testserver.rs`). What is saved
  from a page carries the browser's sign-in as the phone's `sessionHeaders` does: a `session` source gets
  the cookies the WebView2 store holds for its address (and the browser's user agent) at each start,
  never stored; `chaya-core`'s `session` also writes them as a cookie file for yt-dlp's stream lookups, and
  for a link's lookup when the person taps *Use my sign-in* (the phone's `WebViewSignIn`). The engine runs
  with yt-dlp's plugins off.
- **Joining** (`download/join.rs`) runs the ffmpeg in the engine folder, built by
  `desktop/engine/build_ffmpeg.sh` (it copies tracks as they are when joining), where the phone uses Media3's
  `Mp4Muxer` for H.264, HEVC, and AV1 into MP4 and Android's `MediaMuxer` for VP8 or VP9 into WebM. The same ffmpeg exports clips (`export.rs`: libass, the scaler, Windows' `h264_mf`, MPEG-4 and
  AAC; see below). **Pieces** (`download/pieces.rs`) port the phone's 10 MB, three-at-a-time fetching of
  YouTube's files and its log of whole pieces.
- **Streams** (`download/stream.rs`) are fetched by the app itself, not by Media3 as on the phone nor by
  ffmpeg. An HLS playlist is read (RFC 8216: byte ranges, initialization sections, AES-128 keys;
  SAMPLE-AES and DRM key systems refused); a DASH stream's pieces are the ones yt-dlp listed from its
  manifest, which the engine passes on when asked (`--fragments`; yt-dlp leaves DRM formats out). The
  pieces come three at a time through the same reqwest
  client (the PC's proxy, the site's headers), and are written in order into one file, with a count of
  the pieces written so a resume asks only for the rest. ffmpeg then copies that file into an MP4, so it
  needs no network of its own. `formats` offers a stream when no file reaches its quality, and pairs a
  picture-only stream with sound as it pairs files.
- **The built-in browser** (`desktop/app/src-tauri/src/browser.rs`, rules in `chaya-core`'s `browse`)
  shows one page in a webview of its own over the window, where the window leaves room for it. Where
  the phone gives the page's detector a capability per navigation, the desktop gives a page nothing:
  the app's commands are granted to the window's own webview only (`webviews: ["main"]`), and a page is
  never local. Pages go only to http(s); windows they open are held back; a media file a page downloads
  goes to Chaya's list. A page's media is found by `detector.js` in every frame (the phone's detector
  and frame agent in one), which the app reads by evaluating a call under a random name instead of
  handing the page a bridge; `chaya-core`'s `found` ports the classifier, the ad hosts and the core of
  the ranker and namer. A stream found on a page is looked up by the engine for its qualities, with the
  page as referrer (`--referer`); a video site's page is looked up as its link is.
- **Ad blocking** (`chaya-core`'s `adblock`, `desktop/app/src-tauri/src/ads.rs`) is the phone's
  `adblock/` ported to Rust, with its tests and the same lists (but AdGuard's Mobile Ads): `engine`
  (`FilterEngine`), `scriptlets` (`ScriptletRules`, its `NAMES` checked against the Kotlin and the JS),
  `resources` (`RedirectResources`, checked against the Kotlin) and `guard` (`NavigationGuard`). On Windows
  the page's WebView2 hands each request to the app (`WebResourceRequested`), where the phone uses
  `shouldInterceptRequest`; each top-level navigation (`NavigationStarting`) and new window
  (`NewWindowRequested`) goes to the guard. WebView2 runs Chaya's handlers before wry's, which sets a navigation's
  fate from Tauri's `on_navigation` alone, so `ads::Told` tells that callback what the guard stopped, and Tauri's
  `on_new_window` whether a click started the window, which neither is told.
  The phone's `chaya_scriptlets.js` runs in every frame at document start, wrapped in `bridge.js`, which
  stands in for `ChayaScriptlets`: it asks with a synchronous request to `https://chaya.invalid/`, which
  the webview answers itself, the tab's random key in the body (never the address, which the page's
  timings show), through `XMLHttpRequest` as it was before the page's scripts ran. A page whose CSP
  `connect-src` refuses it runs no scriptlets, and the guard, seeing no report from its top document,
  lets a click's navigation through. Where the phone's page script asks `ChayaCosmetic` for the CSS of
  the classes and ids it found, the desktop's `hider.js` keeps them until the app asks, under a random
  name, and the app evaluates the CSS back into the document.
- **The player** plays a saved video in the window, from `chaya-file://localhost/ID` with HTTP ranges
  (`chaya-core`'s `serve`). `subtitles` reads the SRT and VTT files next to a video into lines and a timeline
  of which line shows when, which the window draws over the video itself (not `<track>`, so two languages can
  stack later); it also picks which of a site's subtitles a video's download saves beside it as
  "name.en.srt" (the engine lists them with `--subtitles`). Once site subtitle handling finishes (or at once when a
  download has no site subtitles), `DownloadManager` emits `Event::SubtitlesSettled` to drive the subtitle pipeline and
  `every_download` transcription without blocking `State::Completed` or the download slot; chapters and pipeline plans
  are persisted before a download starts. `video` keeps what only Chaya needs about a saved
  video in `videos/`: compact metadata per download in `videos/ID.json` (where playback stopped, speech
  metadata, highlights, clips, chapters, written subtitle names, and any subtitle pipeline plan), with
  sidecars beside it for the full transcript (`videos/ID.transcript.json`), translations
  (`videos/ID.translations.json`), poster (`videos/ID.jpg`), sound peaks (`videos/ID.peaks`), and a compact
  playback index (`videos/playback.json`).
- **Subtitles made on the PC** (`chaya-core`'s `speech`, `desktop/app/src-tauri/src/speech.rs`): whisper.cpp's
  command-line program for Whisper, or `chaya-listen` (`desktop/engine/listen`, Chaya's own small program on
  transcribe.cpp, which answers in the same JSON) for Cohere Transcribe, each model saying which (`models::Engine`);
  built by `desktop/engine/build_whisper.sh` and `build_listen.sh` as ffmpeg is (cross-compiled with mingw-w64,
  static; a second build with Vulkan runs on the graphics card, tried first where Windows has Vulkan, the
  processor's after it if it fails), listens to the WAV ffmpeg makes of a video's sound, with a model `speech::models` fetches once from
  Hugging Face and checks against its pinned SHA-256. Its full JSON is read into segments and words, each word timed
  by whisper.cpp's DTW (`-dtw`, with flash attention off) or by Cohere Transcribe itself, which doesn't say the
  language it heard, so `speech::language` tells it from the words; `speech::lines` cuts them into short lines by Vimpo's rules
  (sentence ends, pauses, then the best-scoring gap, with word lists per language), saved as "name.LANG.srt", and
  the words are kept in the video's file. The app runs one video at a time from a queue
  and tells the window how each goes (`speech` events). A service the person chose (`speech::cloud`, the phone's
  `CloudSpeech` ported: `Cloud::{Groq, OpenAi, Gemini, Own}`, kept as `Settings::service`, with `own_address` and
  `own_model`) listens instead: ffmpeg writes raw 16 kHz samples, sent five minutes at a time as WAV, to
  `/audio/transcriptions` (`verbose_json`, word times) or to Gemini's `/v1beta/interactions` (verbatim, word
  timestamps, `store: false`, the WAV as base64), each piece's words moved to its place and the first piece's language
  asked for after. The app reads the key from Credential Manager (the AI model's for Groq, OpenAI and Gemini;
  `speech` for the person's own) and hands `make` an `Ask`; a service whose key is gone is not offered and the PC
  listens. `Device::Service` marks what a service heard.
- **The person's own AI model** (`chaya-core`'s `ai`, `desktop/app/src-tauri/src/ai.rs`): the services offered, the
  two protocols (OpenAI's chat completions, Anthropic's Messages) with streaming off, the model's JSON checked
  against what was asked, and its failures in words; tested against a local stand-in service. The app keeps the key
  in Windows Credential Manager (`keyring`) and the choice in `ai.json`.
- **Translation** (`chaya-core`'s `translate`, `desktop/app/src-tauri/src/translate.rs`): a video's subtitles in
  numbered batches, each with the title and the whole transcript, read back by number, missing lines asked for alone;
  kept in `videos/ID.json` as it goes (`video::Translation`, a version per language and model) and saved as
  `name.LANG.srt` when whole. The app translates one video at a time and tells the window with `translate` events.
- **Highlights** (`chaya-core`'s `highlights`, `desktop/app/src-tauri/src/highlights.rs`): the subtitles' lines,
  numbered with their times, to the person's model, which answers with ranges of lines; checked and timed by lines,
  kept in `videos/ID.json` (`video::Highlights`).
- **Clips** (`chaya-core`'s `clips`, `desktop/app/src-tauri/src/clips.rs`): parts of a video, each a name and its
  times, kept in `videos/ID.json` (`video::VideoData::clips`) after being put right (order, length, inside the video,
  no duplicates). The window's live rules (lines chosen as a range, edges snapped to lines, overlapping clips on rows)
  are in `desktop/app/ui/clips.js`, tested with Node (`desktop/app/test`). `video::Videos` writes a video's file under
  a lock, so changes from two places at once all stay.
- **Subtitles put right** (`chaya-core`'s `fix`, `desktop/app/src-tauri/src/fix.rs`): a line's words changed or the line
  taken out, a track shifted or stretched between two lines (`fix::Retime`, `t × scale + offset`), written back to
  the file next to the video in its own format; the app keeps each change's files for Undo.
- **The timeline's sound** (`chaya-core`'s `sound`, `sound_peaks` in `desktop/app/src-tauri/src/clips.rs`): the
  engine's ffmpeg decodes a video's sound to WAV on a pipe, read as it comes into peaks (50 a second, a byte each),
  kept as `videos/ID.peaks`. The picture track's frames are taken in the window, by a second `<video>` that seeks.
- **Export** (`chaya-core`'s `export`, `desktop/app/src-tauri/src/export.rs`): a clip cut exactly by ffmpeg, scaled,
  its subtitles drawn on by libass from an ASS file written for it (`export::ass`, a style per language and look),
  encoded with Windows' `h264_mf` (graphics card, then processor) or MPEG-4; or an SRT timed from 0:00. The app
  runs one job at a time and reports each as `export` events.
- **Your own videos** (`chaya-core`'s `own`, `Manager::add_own`, `desktop/app/src-tauri/src/own.rs`,
  `desktop/app/ui/own.js`): a file dropped on the window (Tauri's drag-and-drop events; over a page, the page's
  webview's, handed on by `browser.rs` as `page-drop`) or picked in Windows' file picker (`tauri-plugin-dialog`,
  opened from Rust, so the window has no dialog permission) is checked (there, a file, a video or sound by its
  extension, not listed already) and listed as a finished task pointing at it, its source the file's own `file:///`
  address. Everything that works from a download's number then works on it; removing it keeps the file.
- **Finding by words** (`chaya-core`'s `find`, `library::named`, the `find_downloads` command, `desktop/app/ui/find.js`):
  the Library's find box keeps the downloads whose title or file name holds every word typed, or, when none does, the
  nearest, and says so. The window asks the core, so one set of rules serves the names, the lines and the phone
  ([`FIND.md`](FIND.md)).
- **Search across every line** (`chaya-core`'s `search`, `desktop/app/src-tauri/src/search.rs`,
  `desktop/app/ui/search.js`): an in-memory index of every finished video's subtitle files (`subtitles::belongs_to`
  names them), each track folded once (case, accents; `unicode-normalization`) into one string with its lines'
  offsets. Before a search the app looks again only when the list changed or a second has passed, listing each folder
  once and re-reading a file only when its size or time changed. A search finds the longest word across a track at
  once, split words too ("spiderman" in "Spider-Man"), and checks the others in each line found; when no line holds them (and no name does, `Reach`), the nearest lines
  are found instead; at most 200 lines come back with the ranges matched, in UTF-16
  units. Tested in the core (folding, words, marks, order, the cap, the refresh) and with Node (marks into pieces,
  grouping, the heading).
- **Finding files by name** (`chaya-core`'s `files`, `desktop/app/src-tauri/src/files.rs`, `desktop/app/ui/files.js`):
  the phone's search (`chaya_engine/search.py`), one engine process for each place. `find_files` stops the processes of
  a search left for another (`Engine::search_files`'s `CancelFlag`), and `save_found_file` saves only a file the search on
  show listed. A document, ZIP or app is `Kind::File`, and is marked as from the internet (`Zone.Identifier`) before it
  is listed as saved. The window lists the answers on Home in place of the hero and the shelf. Tested in the core
  (answers, names, stopping) and with Node (what counts as words, merging, what is said).
- **Chapters** (`chaya-core`'s `chapters`, `desktop/app/ui/chapters.js`): the engine lists a video's chapters with its
  subtitles (`--subtitles`, which both apps use); `chapters::read` puts them in order and inside the video,
  `Videos::keep_chapters` keeps them in `videos/ID.json` when a link's video is saved, and the window draws them on the
  seek bar and the timeline, where clip edges snap to them (`snapEdges`). Tested in the core, the engine and with Node.
- **Copied links** (`chaya-core`'s `copied`, `desktop/app/src-tauri/src/copied.rs`): an opt-in Ctrl+Alt+D, Windows'
  own global key through `tauri-plugin-global-shortcut`, registered from Rust only while it is on (the window has none
  of the plugin's commands). Pressed, the clipboard's text is read with Windows' clipboard calls, `copied::link_in`
  finds the link, `copied::choose` the quality, and `save_media` (shared with the Download button) saves it; the
  window hears `copied-link` events. Tested in the core (links in text, the quality chosen, the setting), with the
  window in Chromium, and on the Windows runner, where the tour presses the key itself.
- `desktop/app/src-tauri` hands `chaya-core` to the window as commands (`recognise_link`, `look_up`,
  `download` and the download controls) and sends it `download` events. The window
  may call only those and set its title bar's theme (`capabilities/default.json`). Its content
  security policy loads nothing from outside the app except a looked-up video's poster.
- `desktop/app/ui` is the window, drawn with [`desktop/design`](../desktop/design/README.md).
  `assemble-ui.mjs` copies both into `desktop/app/dist`, which Tauri packs into the app.

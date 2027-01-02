# Roadmap

Where Chaya stands and what comes next. Update this file in the PR that changes it. Finished
planning documents live in [`history/`](history/README.md).

## Released

**v0.3.0** (September 2026): browser with network and DOM detection, file and HLS/DASH downloads
with pause/resume/retry, classified errors, on-device diagnostics, signed APK on GitHub Releases.
The PR-by-PR record is [`history/engineering-roadmap-v0.3.md`](history/engineering-roadmap-v0.3.md).

**v0.4.0** (October 2026, with everything below through #49; notes in
[`releases/android-0.4.0.md`](releases/android-0.4.0.md)): a smarter media list (main video first,
real names, ads folded away, one entry per quality), the redesigned UI, and links from YouTube,
Instagram, TikTok and X looked up by yt-dlp on the phone, with picture and sound joined into one
MP4. Merged as a stack:

| PR | What it adds |
|---|---|
| [#17](https://github.com/katariyaVivek/chaya/pull/17) | Main video first with real names, ads folded away, stream pieces hidden, one quality-picker entry per rendition; the `ui-check` emulator walkthrough; fixes that let stream downloads start at all |
| [#18](https://github.com/katariyaVivek/chaya/pull/18) | Redesigned Downloads screen, address bar, start screen, download pill, one-tap download |
| [#19](https://github.com/katariyaVivek/chaya/pull/19) | yt-dlp inside the app (Chaquopy, QuickJS solver) and the format selector. Also the toolchain moves: Kotlin 2.4, AGP 8.13, Gradle 8.14, compileSdk 36 |
| [#20](https://github.com/katariyaVivek/chaya/pull/20) | Picture plus sound saved as one MP4 (`MediaMuxer`), engine-supplied headers, Room v5 |
| [#21](https://github.com/katariyaVivek/chaya/pull/21) | On-device tests for the engine, the solver and the join |
| [#22](https://github.com/katariyaVivek/chaya/pull/22) | Paste or share a YouTube, Instagram, TikTok or X link and pick a quality; optional use of the browser's sign-in |
| [#23](https://github.com/katariyaVivek/chaya/pull/23) | Follow-up from review: a video-site answer is looked up again once its addresses may have expired; DASH told apart by protocol |

Also in v0.4.0, merged after that stack:

| PR | What it adds |
|---|---|
| [#25](https://github.com/katariyaVivek/chaya/pull/25) | The new icon (an original and its shadow-copy) and a Light / Dark / Same as phone setting |
| [#26](https://github.com/katariyaVivek/chaya/pull/26) | YouTube downloads fetched in 10 MB ranges, as yt-dlp does, so they are not held to playback speed |
| [#27](https://github.com/katariyaVivek/chaya/pull/27) | Every picture and video in an Instagram or X post (gallery-dl), saved together or one at a time |
| [#28](https://github.com/katariyaVivek/chaya/pull/28) | Everything an Instagram or X account has posted, as one ZIP; with the person's sign-in only when they choose it |
| [#29](https://github.com/katariyaVivek/chaya/pull/29) | An account ZIP asks again for a file that fails on the way, and leaves out one that never comes instead of stopping |
| [#30](https://github.com/katariyaVivek/chaya/pull/30) | EasyList and EasyPrivacy built in: ad and tracker requests blocked, ad boxes hidden, ad pop-ups refused; on/off and per site from the address bar's shield; lists refreshed weekly |
| [#31](https://github.com/katariyaVivek/chaya/pull/31) | A finished download's notification comes once, not again with every later download |
| [#32](https://github.com/katariyaVivek/chaya/pull/32) | Up to ten tabs, each with its own page and history; links that open a new window open a new tab. Also: a page's first ads are blocked too |
| [#34](https://github.com/katariyaVivek/chaya/pull/34) | yt-dlp, its solver scripts and gallery-dl keep themselves current: newer releases fetched from PyPI about once a day, verified, compiled, checked and used from the next start, with a fallback to the last good copy; shown and switchable in Diagnostics |
| [#35](https://github.com/katariyaVivek/chaya/pull/35) | A finished stream is saved as a real MP4 file (M4A for sound only), copied without re-encoding when MP4 can hold it; if that can't be done it stays in the cache, still plays, and offers Save as MP4. Older stream downloads get Save as MP4 too |
| [#36](https://github.com/katariyaVivek/chaya/pull/36) | Tabs come back after Android closes the app, with their history; up to 50 open, the four shown last kept in memory; a full-screen tab grid with pictures of the pages, search, swipe to close with Undo, and Close all tabs |
| [#37](https://github.com/katariyaVivek/chaya/pull/37) | Bookmarks and history: a star on the address, a History screen by day with search, delete, Clear history and a switch to stop saving it, a Bookmarks screen, bookmarks first among the quick sites, and suggestions under the address bar while typing; all kept on the phone only |
| [#38](https://github.com/katariyaVivek/chaya/pull/38) | YouTube downloads fetch three 10 MB pieces at a time, each written at its place in the file; a resume fetches only the pieces still missing, and a server that refuses a range gets the rest one at a time |
| [#39](https://github.com/katariyaVivek/chaya/pull/39) | Downloads as a library: a grid of what is done (videos by a frame, a post's pictures as one tile), a full-screen picture viewer with zoom, an account's ZIP opened to its files (view, share, save one), filters by kind and site, search by title, Share on every finished file, and several chosen at once to share or delete |
| [#40](https://github.com/katariyaVivek/chaya/pull/40) | A page whose renderer crashes no longer takes the whole app down: the page is opened again (once), other tabs load again when shown, and a page's popup window survives it too |
| [#41](https://github.com/katariyaVivek/chaya/pull/41) | Video in players embedded from another server is found: a small script inside the frame reports what its player loaded (even a stream whose address and type say nothing), the page's detector passes it on, and only addresses the browser really loaded are kept |
| [#43](https://github.com/katariyaVivek/chaya/pull/43) | A page's drop-down (7movies' season list) no longer closes debug builds: LeakCanary is installed without the watcher that threw on WebView's dialogs. Swipe sideways along the bottom bar to switch to the tab beside this one |
| [#44](https://github.com/katariyaVivek/chaya/pull/44) | A player in a frame no longer lists its stream's pieces as videos, one more with every piece played, nor its playlist of seek thumbnails; a page titled with the site's slogan names its video after the page's heading. Also: a public Instagram post of pictures is saved without a sign-in (it showed "unavailable") |
| [#45](https://github.com/katariyaVivek/chaya/pull/45) | A page's name is found when its heading is not a lone h1 (the biggest title near the top); a lookup of an Instagram post or a tweet says "Finding the post…", since it may hold only pictures; stream requests carry the player's Origin, and why a stream could not be saved as MP4 is in Diagnostics; Quality on a stream with no qualities to read says so instead of downloading another copy |
| [#46](https://github.com/katariyaVivek/chaya/pull/46) | A stream found by its `.m3u8` address downloads, plays and lists its qualities: Media3 is handed the type spelling it recognises (it took `application/vnd.apple.mpegurl` for a plain file and saved the playlist) |
| [#47](https://github.com/katariyaVivek/chaya/pull/47) | A page whose name is styled text rather than a heading still names its media (the biggest text near the top), and a stream download shows an estimated total size and a real progress bar |
| [#48](https://github.com/katariyaVivek/chaya/pull/48) | A page that draws its name after loading is named (#47 kept the first, empty look), and the quality sheet estimates each quality's size from the stream's own length when the page's player is embedded from another server |
| [#49](https://github.com/katariyaVivek/chaya/pull/49) | Pinterest pins, pasted, shared or browsed (any country site, `pin.it` links): a picture or GIF saves the original, a video offers its qualities, a story pin saves each page's pictures and videos; a Pinterest filter in the library |

**Chaya for Windows 0.1.0** (28 October 2026, notes in [`releases/windows-0.1.0.md`](releases/windows-0.1.0.md)):
the phone's downloader on the PC, #50 to #78, described under *Next* below.

**Chaya for Windows 0.2.0** (November 2026, notes in [`releases/windows-0.2.0.md`](releases/windows-0.2.0.md); the
`windows-v0.2.0` tag is made on `main` once the PR that adds those notes is merged): watch, understand and clip, the
plan in [`history/plan-watch-understand-clip.md`](history/plan-watch-understand-clip.md) and the ideas after it:

| PR | What it adds |
|---|---|
| [#81](https://github.com/katariyaVivek/chaya/pull/81) | A saved video plays in Chaya with its subtitles, a line clicked plays from there, and it starts where it stopped |
| [#82](https://github.com/katariyaVivek/chaya/pull/82), [#84](https://github.com/katariyaVivek/chaya/pull/84), [#85](https://github.com/katariyaVivek/chaya/pull/85), [#86](https://github.com/katariyaVivek/chaya/pull/86), [#90](https://github.com/katariyaVivek/chaya/pull/90) | Subtitles made on the PC by whisper.cpp, in short lines that follow the speech, on the graphics card where it can; the models in Settings |
| [#83](https://github.com/katariyaVivek/chaya/pull/83), [#89](https://github.com/katariyaVivek/chaya/pull/89), [#91](https://github.com/katariyaVivek/chaya/pull/91) | The player organised as Vimpo's is, and fixes from testing it |
| [#87](https://github.com/katariyaVivek/chaya/pull/87) | A tab kept from the last run no longer freezes the app when clicked |
| [#92](https://github.com/katariyaVivek/chaya/pull/92) | The person's own AI model (a service with their key, or Ollama or LM Studio), the key in Windows Credential Manager |
| [#93](https://github.com/katariyaVivek/chaya/pull/93), [#95](https://github.com/katariyaVivek/chaya/pull/95) | A video's subtitles translated with that model, the original and the translation shown together |
| [#96](https://github.com/katariyaVivek/chaya/pull/96) | Highlights found by that model, listed and marked on the seek bar |
| [#97](https://github.com/katariyaVivek/chaya/pull/97), [#98](https://github.com/katariyaVivek/chaya/pull/98) | Clips, from the transcript or highlights, trimmed on an editor's timeline with the picture and the sound |
| [#99](https://github.com/katariyaVivek/chaya/pull/99), [#100](https://github.com/katariyaVivek/chaya/pull/100), [#104](https://github.com/katariyaVivek/chaya/pull/104) | Export: videos with subtitles drawn on (Windows' H.264), GIFs, SRT; a size to fit, even loudness, two languages in one SRT |
| [#101](https://github.com/katariyaVivek/chaya/pull/101) | The person's own videos, and a search across every line said |
| [#102](https://github.com/katariyaVivek/chaya/pull/102) | Chaya's code under the MIT License |
| [#103](https://github.com/katariyaVivek/chaya/pull/103) | Subtitles put right in the player: a line's words, a track's timing, with Undo |
| [#105](https://github.com/katariyaVivek/chaya/pull/105) | A video's chapters on the seek bar and the timeline |
| [#106](https://github.com/katariyaVivek/chaya/pull/106) | An opt-in Ctrl+Alt+D that saves the link just copied |

Also in that time: [#80](https://github.com/katariyaVivek/chaya/pull/80) the plan, [#88](https://github.com/katariyaVivek/chaya/pull/88) a core test fix, and
[#94](https://github.com/katariyaVivek/chaya/pull/94) a test installer from every pull request.

**Chaya 0.5.0 for Android** (November 2026, notes in [`releases/android-0.5.0.md`](releases/android-0.5.0.md); the `v0.5.0`
tag is made on `main` once the PR that adds those notes is merged): the Stage look, and the phone catching up with
Windows, step by step in [`PLAN.md`](PLAN.md) (steps 1 to 10):

| PR | What it adds |
|---|---|
| [#110](https://github.com/katariyaVivek/chaya/pull/110), [#112](https://github.com/katariyaVivek/chaya/pull/112), [#113](https://github.com/katariyaVivek/chaya/pull/113) | Each state kept as one value; a pause during a join kept; warnings fail the build, Android Lint in CI, and a crash on Android 8 to 13 fixed |
| [#121](https://github.com/katariyaVivek/chaya/pull/121) to [#125](https://github.com/katariyaVivek/chaya/pull/125) | Stage: the two-suns icon and its colours, Home, the Library, *Found on this page*, and a player of Chaya's own that resumes |
| [#127](https://github.com/katariyaVivek/chaya/pull/127), [#129](https://github.com/katariyaVivek/chaya/pull/129) | A link's subtitles saved with its video, on the picture and as a transcript; the player full screen held sideways; no crash on saving a link |
| [#130](https://github.com/katariyaVivek/chaya/pull/130) to [#133](https://github.com/katariyaVivek/chaya/pull/133) | Chapters on the seek bar; the Library's search through every line said; the person's own videos; subtitles put right |
| [#134](https://github.com/katariyaVivek/chaya/pull/134) to [#139](https://github.com/katariyaVivek/chaya/pull/139) | The person's own AI model; translation; highlights; clips; export with subtitles drawn on, or SRT; the browser's menus for links and pictures |
| [#140](https://github.com/katariyaVivek/chaya/pull/140) to [#146](https://github.com/katariyaVivek/chaya/pull/146) | Subtitles made on the phone: whisper.cpp, faster and hearing soft voices, then Parakeet, or Groq or OpenAI with the person's key |
| [#147](https://github.com/katariyaVivek/chaya/pull/147) to [#153](https://github.com/katariyaVivek/chaya/pull/153) | Deleting subtitles, translations and models; making them in the background with Stop; one header, one bar and one card on every screen; a Settings screen |

Also in that time: [#128](https://github.com/katariyaVivek/chaya/pull/128), the newest build of `main` at one fixed link (`android-preview`).

**Chaya for Windows 0.3.0** (November 2026, notes in [`releases/windows-0.3.0.md`](releases/windows-0.3.0.md); the
`windows-v0.3.0` tag is made on `main` once the PR that adds those notes is merged): Stage, and clips that go on to an
editor (steps 11 to 13 of [`PLAN.md`](PLAN.md)):

| PR | What it adds |
|---|---|
| [#108](https://github.com/katariyaVivek/chaya/pull/108) | Drop-downs and scrollbars of Chaya's own; subtitles made on a laptop's own graphics card, faster, with honest progress |
| [#111](https://github.com/katariyaVivek/chaya/pull/111) | One panel open at a time |
| [#114](https://github.com/katariyaVivek/chaya/pull/114) | The two-suns mark, which shows how the downloads are going |
| [#115](https://github.com/katariyaVivek/chaya/pull/115) to [#120](https://github.com/katariyaVivek/chaya/pull/120) | Stage: the sidebar and its places, the Library, Home with *Continue watching*, *Found on this page* beside the page, the player, and the clip editor |
| [#126](https://github.com/katariyaVivek/chaya/pull/126) | The Library as a tab of its own, smoother movement, no console windows flashing up |
| [#154](https://github.com/katariyaVivek/chaya/pull/154), [#156](https://github.com/katariyaVivek/chaya/pull/156) | *Editor project*: the clips chosen as one file for Final Cut Pro or DaVinci Resolve (FCPXML), or for Premiere Pro (xmeml, with its captions as an SRT), nothing re-encoded |
| [#155](https://github.com/katariyaVivek/chaya/pull/155) | Burned-in subtitles that follow the words: Highlight, Karaoke, Pop and One at a time |

**Chaya 0.6.0 for Android and Chaya for Windows 0.4.0** (December 2026, notes in
[`releases/android-0.6.0.md`](releases/android-0.6.0.md) and [`releases/windows-0.4.0.md`](releases/windows-0.4.0.md); the
`v0.6.0` and `windows-v0.4.0` tags are made on `main` once the PR that adds those notes is merged):

| PR | What it adds |
|---|---|
| [#390](https://github.com/katariyaVivek/chaya/pull/390), [#394](https://github.com/katariyaVivek/chaya/pull/394), [#427](https://github.com/katariyaVivek/chaya/pull/427), [#429](https://github.com/katariyaVivek/chaya/pull/429) | *Find files*, on both apps |
| [#409](https://github.com/katariyaVivek/chaya/pull/409), [#421](https://github.com/katariyaVivek/chaya/pull/421), [#426](https://github.com/katariyaVivek/chaya/pull/426) | Search plugins sealed off; a saved file that is a program is named as one before it opens |
| [#405](https://github.com/katariyaVivek/chaya/pull/405), [#465](https://github.com/katariyaVivek/chaya/pull/465) | Torrents on the phone (Android 9 and newer) |
| [#162](https://github.com/katariyaVivek/chaya/pull/162), [#175](https://github.com/katariyaVivek/chaya/pull/175), [#176](https://github.com/katariyaVivek/chaya/pull/176), [#177](https://github.com/katariyaVivek/chaya/pull/177), [#180](https://github.com/katariyaVivek/chaya/pull/180) | uBlock Origin's lists and scriptlets, YouTube's rules, and pop-ups and redirect ads stopped, on both apps |
| [#212](https://github.com/katariyaVivek/chaya/pull/212) | Links from any site yt-dlp has an extractor for |
| [#168](https://github.com/katariyaVivek/chaya/pull/168), [#169](https://github.com/katariyaVivek/chaya/pull/169), [#213](https://github.com/katariyaVivek/chaya/pull/213), [#469](https://github.com/katariyaVivek/chaya/pull/469) | Expired addresses fetched afresh, and on the phone downloads that go on when the connection returns |
| [#178](https://github.com/katariyaVivek/chaya/pull/178), [#179](https://github.com/katariyaVivek/chaya/pull/179), [#201](https://github.com/katariyaVivek/chaya/pull/201), [#210](https://github.com/katariyaVivek/chaya/pull/210), [#244](https://github.com/katariyaVivek/chaya/pull/244), [#245](https://github.com/katariyaVivek/chaya/pull/245) | Subtitles by Gemini or a named service, asked for as a link is pasted; word-by-word looks on the phone; translations on their own; highlights removed one by one |
| [#207](https://github.com/katariyaVivek/chaya/pull/207), [#209](https://github.com/katariyaVivek/chaya/pull/209) | 1440p and 4K joined on the phone; speed and time left |
| [#161](https://github.com/katariyaVivek/chaya/pull/161), [#164](https://github.com/katariyaVivek/chaya/pull/164), [#249](https://github.com/katariyaVivek/chaya/pull/249), [#382](https://github.com/katariyaVivek/chaya/pull/382), [#387](https://github.com/katariyaVivek/chaya/pull/387), [#400](https://github.com/katariyaVivek/chaya/pull/400), [#401](https://github.com/katariyaVivek/chaya/pull/401) | The phone's player, bars, calmer look, Home as a deck, Back, and sites' own Download buttons |
| [#486](https://github.com/katariyaVivek/chaya/pull/486), [#499](https://github.com/katariyaVivek/chaya/pull/499) | On the phone, a saved video's sound goes on in the background with lock-screen controls, and picture-in-picture |
| [#495](https://github.com/katariyaVivek/chaya/pull/495), [#497](https://github.com/katariyaVivek/chaya/pull/497), [#498](https://github.com/katariyaVivek/chaya/pull/498) | A sign-in chosen for a link is kept when the link is looked up again, on both apps; the phone asks before a page saves a file nobody tapped for |
| [#389](https://github.com/katariyaVivek/chaya/pull/389) | Search that forgives (both apps): words in any order and across a hyphen, and when nothing holds them, the nearest spelling, said to be a guess. The rules, how they were measured and what was turned down: [`FIND.md`](FIND.md) |

## Merged since 0.6.0

- **Ask the Library a question, on the phone.** Done: a question typed in the Library's search box finds up to five
  moments in the saved videos' subtitles, on the phone and with no key, each playing from just before the line that
  answers it. *Answer with AI* under them asks the person's own AI model for a short answer, every sentence pointing to a
  moment; it says what it sends, and nothing else sends anything.
- **Saying when a newer Chaya is out, on the phone.** Done: once a day after opening, Chaya asks GitHub Releases
  ([#500](https://github.com/katariyaVivek/chaya/pull/500)), shows a signal dot on Home's Settings button and a plain
  row in Settings that opens the release page in the phone's browser, and documents it in the privacy policy.
- **Play all supercut reel from Library subtitle search, on the phone.** Done: tapping *Play all N* in the Library's
  *Said in videos* sheet opens a full-screen Stage Night clipped playlist reel in one Media3 `ExoPlayer`, interleaved
  across videos, trimmed to per-word timestamps (with 200 ms padding) when saved or subtitle line bounds otherwise,
  with swipe navigation and tap-to-open-full-video. Exporting the reel as an MP4 supercut is not yet supported.
- **Smaller Android APK with on-demand torrent engine.** Done: native libraries are compressed in the APK and
  `libtorrent4j`'s native library is fetched once (~6 MB, verified by pinned SHA-256) through a shared `parts/`
  module the first time a torrent is saved or resumed, cutting the `arm64-v8a` APK under 40 MB with a CI size cap.
- **TinyASR for subtitles, on the phone** ([#512](https://github.com/katariyaVivek/chaya/pull/512)). Done: *Make
  subtitles* hears 78 languages with small models (32 to 42 MB), in the language chosen on the card, Hindi with
  English in it among them. Next: try it on real phones (speed, battery), and on Windows.
- **Fewer, better speech models, in both apps.** Done: Cohere Transcribe 2.0's Nano is the phone's first choice and the
  full one is offered on Windows; Parakeet Ultra replaces Parakeet v3 on the phone. Whisper's Tiny and Base (the phone)
  and Tiny, Small, Medium and Large v3 (Windows) are gone; Large v3 Turbo stays for every other language. Next: try Nano
  and Parakeet Ultra on real phones (speed, memory, battery).
- **A short version of a long talk, on the phone.** Done: *Short version* in the player plays the most important spoken
  parts of a video with subtitles, for as long as the person chooses, and skips the rest, in full screen, in
  picture-in-picture and with the screen off. What stays shows on the seek bar, and a tap puts a part back.
- **Live HLS past-window clipping, on Windows.** Done: when a browsed page plays a live HLS stream, the browser bar
  shows a *Live* badge and a one-press pill (*Save the last 2 minutes*, or the stream's actual retained window when
  shorter) that saves the past window immediately to the Library, with a chevron beside it opening the docked *Live
  clip* side sheet for *Last 30 seconds*, *Last 2 minutes*, and *All available*. Segments are fetched oldest-first
  so fast-moving sliding windows drop as little as possible, and any already-evicted segments are skipped honestly.
- **Faster subtitles on the phone, that carry on.** Done: Cohere Nano and Parakeet Ultra use ggml's ARM matrix code,
  nearly twice as fast on an ARM server's cores (not yet timed on a phone). Making keeps what it heard every 20 to 30
  seconds, and when Android closes Chaya it starts again by itself, or when Chaya is next opened; Diagnostics says why it
  was closed.
- **Single-row window frame, on Windows.** Done: replaced the sliding left sidebar and two-row browsing bar with one
  constant 48px top row across Home, Browse, and Library (mark, *Home* / *Browse* with tab count / *Library* with
  active downloads count, browsing history buttons, tabs where the shown tab is the editable address field, guaranteed
  drag room, page tools, *Settings*, and Windows caption buttons). Open tabs stay visible in the top row on Home with
  none active; Library's *Sources* and saved totals move into a contextual left column inside the Library; counts sit
  beside their icons rather than covering them.

## Next

Both apps are level again (Android 0.6.0, Windows 0.4.0), but for torrents. New in both: *Find files*, which finds files on the
internet by name, misspelled or not, in eleven free places and in the person's own sites and search plugins, the closest
names or the newest first, with pictures, and saves them, a web page's video or pictures too without opening it; no key and no server of Chaya's. On the phone, Back in the
browser goes back the way the person came and reaches Home last, and a file saved by a site's own Download button is in the
Library with the rest. Search plugins run sealed off on both (`PluginBox`, `box.py`). Both say when a saved file is a program before opening it
(`FileRisk.kt`, `risk.rs`). The phone downloads torrents itself (Android 9 and newer), from *Find files* or a `magnet:` link;
choosing among a torrent's files, `.torrent` files and torrents on Windows could follow. ODCrawler's list has not grown since 2023 and its database dump is offline, so if its search goes
too, Eyedex is the only index of open directories left and another is worth looking for. What could come next:

- **Caption styles on the phone.** The phone makes subtitles with each word's time, as Windows does, and exports clips
  with subtitles drawn on, so Highlight, Karaoke, Pop and One at a time can follow (#155).
- **Opening an editor project in the editors themselves.** The files are checked as XML and by the Windows tour, but
  not yet imported into Final Cut Pro, Resolve or Premiere Pro.
- **Signing the Windows installer.** The SignPath application is in; `desktop.yml` is ready to sign the program and
  the installer once `SIGNPATH_ORGANIZATION_ID` and `SIGNPATH_API_TOKEN` are set (docs/BUILD_AND_TEST.md), tried
  first with a test-signing run.
- From the Windows plan's *Later, perhaps*: who is speaking, and listening without downloading.

The six-part plan after v0.4.0 has shipped (#34 to #39); it is in
[`history/plan-after-v0.4.md`](history/plan-after-v0.4.md). What is left:

- **Chaya for Windows.** Started: its design system is in
  [`desktop/design/`](../desktop/design/README.md) (Day and Night themes, Geist, the download button,
  the address bar, the download row, motion with an opacity-only reduced mode). The app is Tauri 2
  on WebView2 ([`desktop/`](../desktop/README.md)): its window follows Windows' theme or the
  person's, and recognises a pasted link with the phone's rules (#50). A video or post is looked up
  with the phone's engine, which the installer carries with its own Python and QuickJS, and its
  qualities are shown (#51). What can be saved as plain files downloads, with pause, resume, cancel,
  and a Retry that looks the link up again, into a Downloads list kept across restarts (#52).
  Qualities whose picture and sound come apart are joined by a cut-down ffmpeg the app carries, and
  YouTube's files come in pieces, three at a time (#53). HLS streams (#54) and DASH streams are fetched
  piece by piece and saved as MP4s (#55). A built-in browser opens pages, searches and accounts in
  the window, and takes over a page's media downloads (#56). It finds what a page's players load and
  lists it, the main video first (#57). A stream found on a page (HLS or DASH) offers its qualities,
  and a video site's own page is looked up as its link is (#58). Ads are blocked in the browser as on
  the phone: the phone's engine and lists, ported, block a page's requests, its ad pop-ups and its ad
  boxes, with a shield that counts them and lets the person show a site's ads (#59). What is saved
  from a page carries the browser's sign-in, as on the phone, so content behind the person's own login
  saves (#60). A link that needs a sign-in offers *Sign in to* the site, then *Use my sign-in*, as on the
  phone (#61). The first test on a Windows PC brought fixes: a cancelled download's button resets, and
  the browser's page runs edge to edge under the bar (#62). CI tours the installed app on Windows and keeps
  pictures of each step (#64); panels lie over a picture of the page, and F5 reloads it (#65); the page never
  moves, the bar is one row, and the window opens big and where it was left (#66); ads inside frames from
  other sites are blocked, and Home replaces the bar's close (#67). An Instagram or X account saves as one
  ZIP, as on the phone (#68). The browser has tabs, up to ten, kept for the next start (#69); Pinterest
  pins are looked up as on the phone (#70); Chaya draws its own title bar (#71), and a video's fullscreen
  fills the screen (#72). The Downloads list narrows by kind, site and name (#73), is in sections by day
  (#74), and shows as a grid of tiles with a picture viewer (#76), as the phone's library does. Qualities
  only in VP8 or VP9 (YouTube's 4K for many videos) save as WebM (#75). The owner has used the preview
  build on a Windows PC (after #75) and found it working; CI installs and tours the app on Windows at every
  change, and the newest build is always at the `windows-preview` release.

  Releases are `windows-v*` tags (#77): a release page each, and Chaya offers its own updates in its settings,
  checked once a day and signed. The installer is not signed with a certificate yet, so SmartScreen asks before
  it runs; a certificate can be added later without other changes (docs/BUILD_AND_TEST.md). The first release,
  `windows-v0.1.0`, went out on 28 October 2026, started from GitHub's website (#78). Watch, understand and clip
  followed, step by step in [`history/plan-watch-understand-clip.md`](history/plan-watch-understand-clip.md), and is Chaya for Windows 0.2.0 (#80 to #106, under *Released*);
  Stage and the editor projects are 0.3.0. Next for Windows: signing the installer (SignPath's free certificate for open-source projects, once the owner's
  application is approved), then perhaps *Later, perhaps* in that plan. The phone's last library pieces (choosing
  several in the grid, looking inside a saved ZIP) can come in between.

0. **First: check #48 on the phone.** #47's name search kept its first look for 3 seconds, so a page
   that drew its name late and then went quiet (7movies) kept no name; #48 looks again when the kept
   result runs out. #48 also reads a stream's length from its playlist, so the quality sheet
   estimates sizes for players embedded from another server.
1. **Check the video-site path end to end on a phone.** The engine, the join and the UI have each
   been tested, but a real lookup followed by a real download has not run in one piece. A
   walkthrough scenario for it would make that repeatable.
2. **Decide whether YouTube is practical on a phone.** `device-tests.yml` logs how long and how much
   memory the solver needs on YouTube's current player (`ChayaDevice` in `device-numbers.txt`, a
   run artifact). The first full run (all 17 device tests passing) has those numbers; read them
   before deciding.
3. **More picture formats for joining.** Done. Android now joins H.264, HEVC, and AV1 tracks with AAC into MP4 via
   Media3's `Mp4Muxer` (uniform across API 26–36) and VP8/VP9 tracks with Opus or Vorbis into WebM via Android's
   `MediaMuxer`, unlocking 1440p and 4K qualities.
4. **Time YouTube's three pieces at once on a phone** (#38). Compare a long YouTube download with
   one piece at a time. If YouTube limits speed by address rather than by connection, change
   `HttpDownloader.PIECES_AT_ONCE`.
5. **A fresh address after a 403.** Done, on both apps. A download from a link remembers the link and each
   track's identity (yt-dlp's format id, its exact size, YouTube's `lmt`); Try again, and the first refusal while it
   runs, look the link up again. Saved bytes are kept only when the identity matches and the last 64 KiB saved are
   served again byte for byte, so two files are never joined into one. A second refusal ends it with its own message.
   (#168 for Windows, #169 for Android.) Then the races around it on Android, each found with the TLA+ model in
   [`models/download-refresh/`](models/download-refresh/README.md) and replayed as a test before it was fixed: a
   pause, removal or Try again now stands through a new download's first store, a finished picture and a join
   ([#172](https://github.com/katariyaVivek/chaya/pull/172)); a second tap of Resume waits until fresh addresses are
   stored, and Room's writes of a download land one at a time, each storing it as it is then, so a late write never
   puts an expired address back over fresh bytes ([#173](https://github.com/katariyaVivek/chaya/pull/173)).
   Left: a device walkthrough of an expired YouTube download (the lookup itself has not run on a phone in a test), and
   what the model's README lists as still simplified (a pause that stops a transfer at once, finishing as one step).
6. **Downloads on Wi-Fi only**, as an opt-in setting, **off by default**. The owner mostly downloads
   on mobile data, so nothing may ever wait for Wi-Fi unless the person turns this on.
7. Ads inside YouTube's own videos: the phone runs uBlock Origin's scriptlets now (most of them, the `trusted-`
   ones from its own lists included), with its full lists and Chaya's own pop-up guard and video-ad emptying, and a
   site's procedural hiding (`:has-text`, `:upward`, `:xpath`...). Sites' service workers are judged on the phone too,
   and a page that sends itself to an ad on a timer is stopped. Left: `trusted-edit-inbound-object`. Chaya for Windows
   has the same now (`chaya-core`'s
   `adblock`, the phone's scriptlets through `bridge.js`); left there: a frame's own navigations, and pages whose
   CSP refuses the scriptlets' requests to the app.
8. **More services for Make subtitles.** The phone sends the sound to Google's Gemini Transcribe 1 with the Gemini
   key, and to any address that answers OpenAI's `/audio/transcriptions` (a Whisper server on a PC, or a host the
   person chooses). Chaya for Windows offers the same in Settings › Speech recognition, with Groq and OpenAI too
   (`core::speech::cloud`). Left: a run with a real Gemini key on each.

## Done: watch, understand and clip (Chaya for Windows 0.2.0)

Chaya for Windows learns what [Vimpo](https://vimpo.app/) does on a Mac: a player for what was saved,
subtitles made on the PC, translation beside the original with the person's own model, highlights, and clips
with the subtitles burned in. The steps are in [`history/plan-watch-understand-clip.md`](history/plan-watch-understand-clip.md), and what Vimpo does in
[`vimpo-reference.md`](vimpo-reference.md).

Step 1 is merged: a saved video or sound plays in Chaya, with the site's subtitles (saved beside it as
"name.en.srt" at download) drawn over it and listed beside it, a line clicked to play from there, speed, full
window, and playback starting where it stopped.

Step 2 is merged: *Make subtitles* on any saved video (or for every download), listened to on the PC by whisper.cpp
with a model fetched once from Hugging Face and checked against its pinned SHA-256; Settings › Speech recognition
picks the model and the language. Then the player was organised as Vimpo's is (step 1b): its own controls over
the picture, and tabs beside it, Transcript and Subtitles. Step 3 is merged in two parts: subtitles made on the PC
come in lines of 1 to 5 seconds that follow the speech, cut by each word's time; and they are made on the graphics
card where the PC has one (whisper.cpp's Vulkan build), on the processor where not. Step 4 is merged: Settings ›
AI model sets up the person's own AI service or a model on their PC (the key in Windows Credential Manager), with
*Test*. Step 5 is merged: the player's Subtitles tab translates a video's subtitles with the person's model (the
whole transcript going with every batch) and shows the original and the translation together, each language in its
own style, a version for each model. Step 6 is merged: the Highlights tab finds the moments worth watching with
the person's model, lists them and marks them on the seek bar. Step 7 is merged: clips, made from lines chosen in
the transcript (Ctrl+B) or from highlights, listed in a Clips tab and trimmed on a timeline whose edges snap to the
lines. Step 8 is merged: clips saved as videos with their subtitles drawn on (Windows' own H.264 encoder) or as
SRT files, from an Export dialog. Step 9 is merged: a video from the PC dropped on the window (or added from
Windows' file picker) is listed where it is and works as a download does, and the Downloads find box finds every
line said in every video and opens the player there. After the plan came subtitles put right (#103), more export
options (#104), chapters (#105) and the copied-link key (#106).

## Known rough edges

- The emulator walkthrough sometimes loses the emulator itself: the app is reported as not running,
  then `adb` goes silent. It happened twice after a stream download that pulled in an extra 720p
  variant (fixed since), once each on #35 and #37, and twice running on #39. Each time it was
  loading the local test page, whose ad and looping background play by themselves in every tab that
  shows it, decoded on the host. Since #39 those two clips are 160×90 at 2 frames a second. After it
  happened once more on #40, the main clip stopped autoplaying too, and since #41 the emulator has
  6 GB instead of 4. It happened twice more on #43, once at the very first screen, so it is likely the
  runner's memory: since #43 the build's Gradle and Kotlin daemons are stopped before the emulator
  starts, and a failed run prints any out-of-memory kill. If it still happens, split the walkthrough
  across two emulator runs.
- Gradle's parallel project execution is off: with Chaquopy it made `kspDebugKotlin` fail on a
  project lock. The app is a single module, so nothing is lost.

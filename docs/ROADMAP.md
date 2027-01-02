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

- **Saying when a newer Chaya is out, on the phone.** Done: once a day after opening, Chaya asks GitHub Releases
  ([#500](https://github.com/katariyaVivek/chaya/pull/500)), shows a signal dot on Home's Settings button and a plain
  row in Settings that opens the release page in the phone's browser, and documents it in the privacy policy.
- **TinyASR for subtitles, on the phone** ([#512](https://github.com/katariyaVivek/chaya/pull/512)). Done: *Make
  subtitles* hears 78 languages with small models (32 to 42 MB), in the language chosen on the card, Hindi with
  English in it among them. Parakeet stays the first choice for the languages it knows. Next: try it on real phones
  (speed, battery), and on Windows.
- **Time-fitted video cuts on the phone.** Done: pick an available duration in the player (*I have…*) to build an
  on-device cut from the video's subtitles and chapters, preview kept vs. skipped segments live on the seek bar,
  restore any dimmed gap with a tap, and jump across skipped passages through `PlaybackService` in full screen,
  picture-in-picture, and with the screen off.

# Chaya for Windows

**Try the newest build:** [Chaya-Windows-preview-setup.exe](https://github.com/katariyaVivek/chaya/releases/download/windows-preview/Chaya-Windows-preview-setup.exe),
replaced after every merge to main that changes the app. Run it to install, or to update the Chaya you have;
downloads, settings and sign-ins stay. A pull request's own build is its CI run's `chaya-windows-installer`.

The desktop version of Chaya, built with [Tauri 2](https://v2.tauri.app/). The window is web content
drawn with the design system in [`design/`](design/README.md), shown by Windows' own WebView2
(Chromium). The work is done in Rust.

It is early. This build opens the window, follows Windows' light or dark setting (or the person's
choice), and tells what a pasted link is: a video or post on YouTube, Instagram, TikTok or X, a
Pinterest pin, an account, another page, or words. A video or post is looked up with yt-dlp, as on the phone, and the
window shows its title, poster and the qualities it can be saved in (or what a post holds, or why it
can't be). Each choice downloads into the Downloads folder, with pause, resume, cancel and retry, and
the Downloads list keeps track across restarts. Qualities whose picture and sound come apart (most of
YouTube's) are fetched as two files and joined into one MP4 by a cut-down ffmpeg the app carries, and
YouTube's files come in pieces, three at a time. Qualities that come as streams, HLS (X's, a plain `.m3u8`
link) or DASH (Vimeo's, Reddit's), are fetched piece by piece and saved as an MP4. An Instagram or X account
is saved whole, as one ZIP of everything it has posted, as on the phone. Anything else typed in
the address bar (a page, a site, words to search for) opens in the built-in browser, and a
video, sound or picture a page downloads is saved in the Downloads list. What a page's players load is
found and named in a pill in the bar; its panel lists them, the main video first, each with a Download button
([`../docs/ROADMAP.md`](../docs/ROADMAP.md)).

## Layout

| Path | What it is |
|---|---|
| `design/` | The design system: tokens, fonts, components, motion. Plain CSS and an ES module |
| `core/` | `chaya-core`, plain Rust with no window or web view in it, so it builds and tests anywhere. `links` recognises links (the phone's `PlatformMatcher` and `ProfileMatcher`); `engine` runs the engine; `media` reads its answer (`PlatformMedia`); `formats` picks one choice per quality (`FormatSelector`); `lookup` is what the window is sent. Each is ported with the phone's tests. `download` saves files: `http` fetches one with resume (`HttpDownloader`), `manager` keeps every download and its state (`DownloadManager`), `plan` turns a choice into downloads, `names` makes Windows-safe names, `error` explains failures (`DownloadError`), `join` joins picture and sound, and turns a stream into an MP4, with ffmpeg, `pieces` fetches YouTube's files in pieces (`PieceLog`), `stream` fetches a stream's pieces (HLS, DASH). `browse` holds the browser's rules: what typed text opens, where a page may go, and which page downloads Chaya keeps. `found` turns what a page's detector saw into the list the window shows (`MediaUrlClassifier`, `AdHosts`, and the core of `MediaRanker` and `MediaNamer`). `adblock` is the phone's ad blocker (`FilterEngine`, `CosmeticRules`, `FilterLists`, `AdBlockSettings`) with its tests. `own` checks the person's own videos and sounds before they are listed where they are; `search` finds words in every saved video's lines; `files` reads what the engine found on the internet by name |
| `engine/` | `prepare.py` puts together the engine the installer carries, in `app/src-tauri/engine/` (not in git); `run.py` starts it; `build_ffmpeg.sh` builds the cut-down ffmpeg |
| `app/ui/` | The window: `index.html`, `app.css`, `main.js` |
| `app/scripts/assemble-ui.mjs` | Puts `ui/` and the design system together in `app/dist/`, which Tauri serves. Runs before every dev run and build |
| `app/src-tauri/` | The Tauri app: window settings (`tauri.conf.json`), what the window may call (`capabilities/`), the commands that hand `chaya-core` to the window (`src/lib.rs`), the browser's page (`src/browser.rs`), and its ad blocking (`src/ads.rs`) |

Keep anything that does not need the window in `core/`, so it stays testable without one.

## Building on Windows

You need:

- Rust (stable) from <https://rustup.rs>, with the MSVC toolchain.
- Visual Studio Build Tools with *Desktop development with C++*.
- Node 22.
- Python 3.13, to put the engine together (the app carries its own Python; this one is only for building).
- WebView2, which Windows 11 already has. The installer fetches it from Microsoft on a PC without it.

Put the engine together once, and again when `app/src/main/python` or the pins in
`app/build.gradle.kts` change:

```sh
python desktop/engine/prepare.py --ffmpeg path/to/ffmpeg.exe
```

`ffmpeg.exe` is the cut-down build that joins picture and sound, saves streams, reads sound and exports clips. `desktop/engine/build_ffmpeg.sh windows
OUT_DIR` makes it on Linux or in WSL (it cross-compiles with mingw-w64); or take it from the `ffmpeg`
artifact of any `desktop.yml` run. Without `--ffmpeg` the app works, but offers no quality that needs
joining and no stream.

Then, in `desktop/app`:

```sh
npm ci           # the Tauri CLI
npm run dev      # the app, rebuilt as you change it
npm run build    # the installer, in desktop/target/release/bundle/nsis/
```

For titles in Cabinet Grotesk, download it once into `design/fonts/` first
([`design/fonts/README.md`](design/fonts/README.md)). Its licence keeps it out of git, so installers
built by CI use Geist for titles.

## The engine

Looking a link up is the phone's engine, `chaya_engine` (`app/src/main/python`), with the same pinned
yt-dlp, yt-dlp-ejs and gallery-dl. The phone runs it inside the app through Chaquopy; Windows has no
Python inside the app, so the installer carries one:

- `engine/python/`: Python 3.13's Windows embeddable package (3.13.17, the last 3.13 with Windows
  downloads), checked against python.org's SHA-256.
- `engine/packages/`: the pinned packages from PyPI (Windows wheels, compiled ahead of time), and
  `chaya_engine`.
- `engine/qjs.exe`: QuickJS-ng 0.17.0, checked against its release's SHA-256. yt-dlp runs YouTube's
  challenge scripts in it, where the phone uses its embedded QuickJS through `jsc_provider`.
- `engine/run.py`: what the app starts, `python -I run.py extract URL --cache DIR --fragments --js-runtime
  qjs.exe` (`chaya_engine/cli.py`). It prints one line of JSON, the same answer the phone reads;
  `--fragments` adds each DASH format's pieces as yt-dlp listed them, which the phone, handing the manifest
  to Media3, never asks for.
- `engine/ffmpeg.exe`: FFmpeg 8.1.3, built by `build_ffmpeg.sh` from the release's commit with
  everything left out but what Chaya asks of it: copying tracks into an MP4 (from MP4, M4A and WebM files, and
  from a stream's pieces: MPEG-TS, fragmented MP4, bare AAC or MP3); turning sound into WAV for subtitles and the
  clip timeline; and exporting clips: decoding H.264, HEVC, VP8 and VP9, scaling, drawing subtitles with libass,
  and encoding H.264 with Windows' own encoder (`h264_mf`, Media Foundation, on the graphics card where it can),
  MPEG-4 where Windows has none, and AAC. libass and the libraries it needs (FreeType, FriBidi, HarfBuzz) are
  built from their pinned releases and linked in; fonts come from Windows (DirectWrite, with its fallback for
  scripts a font lacks). No network, no x264. About 9 MB, under the LGPL; its licence, its libraries' licences and
  the way to the source are in `engine/licenses/`. Building it needs mingw-w64, meson, ninja, nasm and
  pkg-config.

`chaya-core`'s `engine` starts it with no console window and without yt-dlp's plugins
(`YTDLP_NO_PLUGINS`: an add-on in the person's own yt-dlp folders would otherwise run inside it and see what
it is given, a sign-in included), one lookup at a time, stops it after two minutes, and keeps answers for
twenty minutes. Only two kinds of address are ever passed to it: links
`links` recognises as a video or post, and a stream's own address that the browser found on a page, when
the person asks for its qualities (`--referer` names the page, as its player would). A change to
`chaya_engine` must keep both apps working: pytest covers it for both.

Off Windows, `python desktop/engine/prepare.py --host` makes an engine for the computer's own Python (set
`CHAYA_ENGINE_PYTHON` to it, or `python3` is used), without QuickJS, for running the app in development.

## Downloads

- A choice becomes one download; a post's "Save all" becomes one per picture and video, numbered.
- **Pinterest pins** (any of its country sites, and `pin.it` links) are recognised as on the phone (`links`), and the
  shared engine looks them up: a picture or GIF saves the original, a video offers its qualities, a story pin is a
  post of its pages' pictures and videos. As on the phone, a pin is never looked up with a sign-in, and none is
  offered (`SignIn::after`).
  Files are named "Title (720p).mp4" ("Title.m4a" for the sound), with what Windows forbids replaced,
  and get "(2)" when the name is taken. They go to the person's Downloads folder.
- Each is fetched into "name.part" with the site's own headers and renamed when whole. A paused or
  interrupted download continues with a `Range` request; a server that ignores it starts the file
  again; a dropped connection is tried twice more before the download fails.
- Up to three run at once. The list is `downloads.json` in the app's data folder, written on every
  change of state; downloads running when the app closed come back paused. A list that is damaged or can't be
  read is kept beside it as `downloads.json.corrupt.<time>`, never saved over.
- **Retry** looks the link up again first, because the sites' addresses expire, and carries on from
  what arrived. Cancel deletes what arrived; removing a finished download from the list keeps the file.
- **The list is in sections**, as the phone's: *In progress* (newest started first), *Needs attention* (what
  failed), then what was saved, by day: *Today*, *Yesterday*, *26 Oct* (`core::library::sections`, the phone's
  `groupDownloads`). A download keeps when it was saved or failed (`ended` in `downloads.json`; those kept before
  count from when they were added); the window passes its time zone, so a day is the person's own, and asks
  again as the day turns.
- **The grid**, as the phone's library: *List* and *Grid* beside the Downloads heading (the choice is kept in the
  window). The grid shows what was saved as square tiles, newest first, narrowed as the list is: a picture shows
  itself, a video its poster with a play badge, a post's files one tile with their count
  (`core::library::tiles`, the phone's `libraryItems`), a ZIP or a sound its icon and name. A picture or a post
  opens in the viewer under the title bar (← and →, Esc, *Show in folder*; a video in a post plays in the player);
  a video or a sound plays in the player; anything else opens in its own program. What is still on its way is
  counted above the grid, which goes to the list. Pictures, videos and sounds reach the window by
  `chaya-file://localhost/ID` (`saved_file`): only Chaya's own window may ask, never a page in the browser (whose
  webviews share the scheme), only by a download's number, never a path, and only for a saved picture, video or
  sound. Tauri's asset protocol is not used: it would let any webview, pages included, read from the folders it
  allows. A saved video's poster is a frame of it: the window opens the file in a video of its own, a tenth of
  the way in (at most 30 s), draws it on a canvas 480 pixels wide at most, and the app keeps the JPEG as
  `videos/ID.jpg` (`keep_poster`, only a JPEG under 1 MB), served as `poster-ID` and deleted with the download.
  Until it is made, or where WebView2 can't play the file, the site's thumbnail shows, then the kind's icon: a
  site's thumbnail address may stop working (Instagram's and TikTok's do within hours), and a video found on a
  page has none. A title without a picture is kept to three lines.
- **Your own AI model** (`core::ai`, `app/src-tauri/src/ai.rs`), for translation and highlights (steps 5 and 6;
  nothing uses it yet). Settings › AI model: a service (OpenAI, Anthropic, Gemini, DeepSeek, OpenRouter, Mistral,
  Groq, xAI, another at an address the person gives, or Ollama or LM Studio on the PC, marked when running at their
  usual address), its key, its model (picked from its own list, or typed), and *Test*, which asks for a small JSON
  object and says how long the answer took. Two protocols: OpenAI's chat completions and Anthropic's Messages,
  streaming off, the reply's JSON read out of a fenced block or words around it and checked against what was asked.
  A refused key, a rate limit (with its Retry-After), a model of no such name, a service that doesn't answer and a
  model that answers in prose are each said in words. The key is kept in Windows Credential Manager ("Chaya AI
  model" › SERVICE, `keyring`), read each time it is used, never written to a file or sent to the window once
  saved; `ai.json` in the app's data folder holds the service, address and model. Plain `http://` is accepted only
  on the PC or the local network, and a program there is reached without the PC's proxy.
- **Translation** (`core::translate`, `app/src-tauri/src/translate.rs`). The player's Subtitles tab translates the
  subtitles shown into a language picked there, with the person's AI model; the making card above the tabs counts
  the lines, with *Stop*. As Vimpo's Smart Translation: every request carries the title and the whole transcript (or,
  past 60,000 characters, the lines around), so a misheard name is put right and a term translated the same way each
  time; lines go out numbered, at most 40 (and 3,000 characters) a request, and must come back with the same
  numbers. A line left out, or merged into another, is asked for on its own (twice). A rate limit is waited out (its
  Retry-After, at most 90 s, four times). What is translated is kept in `videos/ID.json` after every batch (a version
  for each language and model), so a translation stopped or failed carries on from there and nothing is paid for
  twice. A whole one is saved next to the video as "name.fr.srt", timed as the original, and shown. One video at a
  time; the rest wait their turn.
- **Two languages at once.** The Subtitles tab's *Also show* draws a second language with the first (the original
  and its translation), *On top* says which goes above, and the transcript lists the second under each line. Each
  language has its own colour (white, yellow, cyan, green or pink), size (S to XL) and font (Sans, Serif, Display,
  Mono), kept in the window by language for every video. A language translated by more than one model lists them
  (*French translated by*); picking one writes that version to "name.fr.srt" (`use_translation`), and
  `videos/ID.json` marks which is there.
- **Highlights** (`core::highlights`, `app/src-tauri/src/highlights.rs`). The player's Highlights tab finds, with the
  person's AI model, the moments that stand on their own (3, 5, 8 or 12 of them, as picked) in the subtitles shown:
  the model gets the title and the lines numbered with their times, and answers with ranges of lines, each with a
  title, a reason and a score. Each range is checked (inside the video, turned round if given backwards, not
  overlapping a better one, with a title) and timed by its lines, so a highlight starts with a line, never mid-word;
  a video past 60,000 characters of subtitles goes in parts, each asked for its share, and the best are kept. They
  are listed with their times, titles and reasons (the one playing marked), marked on the seek bar (its hover label
  names the one under the pointer), and kept in `videos/ID.json`; clicking one plays it from its start.
- **Clips** (`core::clips`, `app/src-tauri/src/clips.rs`, `app/ui/clips.js`). In the transcript, a line clicked and
  another Shift-clicked are chosen ("3 lines · 0:05–0:16 · 0:11"), and *Make clip* or Ctrl+B makes them a clip
  named by its first words (with nothing chosen, the line on show; in a video with no subtitles, ten seconds from
  the playhead). A highlight's *Add to clips*, or *Add all to clips*, makes clips of highlights; one already there is
  marked *In clips*, never added twice. The Clips tab lists them with their times, length and *Play* (which stops at
  the clip's end).
- **The timeline**, under the picture while the Clips tab is open or a clip is chosen, dark as an editor's: a ruler,
  then tracks named at the left. *Picture* is frames of the video, taken by a second, silent copy of it in the window
  that seeks to each (the newest 300 kept while the player is open); *English* (the language shown) is the lines;
  *Sound* is how loud it is, read once by the engine's ffmpeg (`core::sound`: the sound decoded to 8 kHz WAV on a
  pipe, its loudest moment every fiftieth of a second kept as a byte in `videos/ID.peaks`, about 180 KB an hour) and
  drawn as bars, lit inside the clip; *Clips* is every clip, on rows where they overlap, the one chosen lit (a click
  chooses another). The wheel moves along it, Ctrl+wheel or − and + zoom (2 s to the whole video), and it turns the
  page as the playhead passes while the video plays. A click plays from there; dragging across the tracks sweeps out
  a new clip, its edges snapped to the lines. The clip chosen is lit across every track between two handles: a
  handle dragged snaps to a line's start or end within 1.5 s (Alt places it anywhere, to a tenth of a second) and
  shows the frame there; ← and → on a handle move it a line (Alt: a tenth); I and O set the start and end at the
  playhead (Shift: unsnapped). The name is edited above the tracks, and *Remove clip* deletes it. The app puts every clip right before keeping it in
  `videos/ID.json` (the right way round, at least half a second, inside the video, named, the same range kept
  once; overlapping clips are both kept), and writes that file under a lock, so a translation's batch and a clip
  changed at the same moment both stay.
- **Copied links** (`core::copied`, `app/src-tauri/src/copied.rs`). Settings › Copied links, off until the person
  turns it on: then Ctrl+Alt+D, from anywhere in Windows (`tauri-plugin-global-shortcut`, registered only while it is
  on), reads the text on the clipboard (Windows' own clipboard calls, at that moment only), finds the first link to a
  video or post in it, even in a sentence or brackets, and saves it at the quality chosen: *Best*, *Up to 1080p*, *Up
  to 720p* (the smallest there is when every quality is larger) or *Sound only*; a post with pictures is saved whole.
  A notice says what is being saved, and Chaya's taskbar button lights up when it is not in front. With nothing to
  save the notice says so; a link the setting can't save on its own (a sign-in, a video without its sound alone) comes
  forward as if pasted, its card offering what it can. When another app holds Ctrl+Alt+D, Settings says so. The
  Windows tour presses the key itself (with words, the pin's link, and the YouTube link copied).
- **Chapters** (`core::chapters`, `app/ui/chapters.js`). A video's chapters as its maker named them on the site
  (YouTube's, from the times in its description), which the engine lists with the video's subtitles, are kept with the
  saved video (`videos/ID.json`) when a link's video is saved; the sound alone has none, and a video saved from a page,
  one of the person's own, or one saved before this has none either. In the player the seek bar is broken where each
  begins, the one playing is named after the time and under the pointer on the seek bar, and Ctrl+→ and Ctrl+← go to
  the next chapter and back (to the start of the one playing, or the one before when that start was only just passed,
  as YouTube does). The timeline has a Chapters lane above the picture, a click on one plays from its start, and a
  clip's edges snap to a chapter's as to a line's. *Add chapters to clips* in the Clips tab makes a clip of each, named
  for it. Chapters are put right as they are read: in order, none past the next one's start or the video's end, and
  fewer than two is none.
- **Export options** (`core::export::fit`, `srt_together`, the GIF path). *Fit in* 10, 25 or 50 MB makes a video fit:
  the bit rate from the clip's length (a twentieth kept for the file's own parts; 64, 96 or 128 kb/s of sound, less
  for a small file), the picture made smaller (1080, 720, 540, 480, 360, 240 on its narrow side) until each pixel has
  enough, and a file still too big made again with as much less as it was over (three tries). It is a ceiling: with
  room to spare the usual bit rate is kept. A clip too long for the size says so. *Even loudness* brings the sound to
  -16 LUFS (EBU R128, `loudnorm`), as podcasts and streaming services have it. *GIF* saves a clip up to a minute long
  as an animated GIF at 12 frames a second, 480 (720p) or 640 (1080p) pixels wide, its subtitles drawn on, with a
  palette made for that clip so it isn't muddy, and no sound. *Subtitle files* in two languages may be *One with
  both*: each line with the other language's under it, "Video - Clip (en + fr).srt".
- **Export, the engine** (`core::export`, `app/src-tauri/src/export.rs`). A clip saved as a video is cut exactly from
  the clip's first moment (`-ss` before the input, decoded from the keyframe before and dropped up to it), scaled to
  720p or 1080p (never larger than it was; a standing phone video is 720 wide) or left as it is, with its subtitles
  drawn on by libass from an ASS file Chaya writes for the clip: timed from 0:00, in the look chosen (Outline: white
  words outlined in black with a soft shadow; Box: the words on a box three quarters dark; Large: Outline, half as
  big again), each language in the colour, font (Segoe UI, Georgia, Segoe UI Black or Consolas) and size it has in
  the player, two languages drawn as one block so neither covers the other. The picture is encoded as H.264 by
  Windows' own encoder, on the graphics card first, then on the processor, then as MPEG-4 when Windows has neither
  (Windows N without its Media Feature Pack); an encoder that fails on this PC is not tried again this run. The
  sound is AAC. Saved as an SRT, a clip's lines are timed from 0:00 and cut at its edges. Files go next to the video
  as "Video title - Clip name.mp4" (or ".en.srt"), never over another. The app exports one clip at a time and tells
  the window with `export` events (waiting, exporting with its percent, done with the file and the encoder, failed
  with why, stopped).
- **Export** (`app/ui/export.js`). *Export* by the Clips tab's head, or Ctrl+E in the player, opens a dialog over
  it: the clip chosen on the timeline or all of them; saved as a video or as subtitle files (SRT, timed from 0:00
  for each clip, one file for each language turned on); for a video, its subtitles (none, one language or two, which
  and which on top), its look (Outline, Box or Large, each shown in a small dark picture with the language's own
  colour and font) and its quality (720p, 1080p or the original size). It opens on what the player shows; the save,
  look and quality chosen last are kept in the window. Files go next to the video, named "Video title - Clip
  name". Esc closes the dialog before anything else, and Tab stays inside it. Exports still going are listed
  under the clips with how far each is, *Waiting* for those in line, and *Stop*; while that list is out of sight
  (another tab, the player closed), a small card at the window's lower right shows them. When one ends, a notice
  there says *Saved "Clip name"* with *Show in folder* and how it was encoded, or *Couldn't export "Clip name"*
  with why and *Retry*; saved ones go after 8 s (not while the pointer or the focus is on them), failed ones stay.
  Over a page, the page is made shorter so the notices sit below it.
- **Editor project** (`core::fcpxml`, step 11 of `docs/PLAN.md`). *Export* › *Editor project* saves the clips chosen
  as one FCPXML 1.10 file next to the video, "Video title - Clips.fcpxml" (or the clip's name, for one), for Final Cut
  Pro and DaVinci Resolve (Premiere Pro has its own, below). Nothing is encoded: the video is one asset, named by its
  `file:///` address (Windows' `C:\`, `\\?\` and network-share paths alike), and each clip is a cut of it on the
  spine, one after the other. Times are on the picture's own frames, read by ffmpeg (29.97 is 30000/1001; a measured
  23.98 or 59.94 is taken as the standard rate it means, anything else as the whole number nearest, 30 when unknown),
  each edge on its nearest frame, a clip at least a frame long and inside the video. The subtitles chosen go over each
  clip as Final Cut's Basic Title, in Helvetica, the language's colour and size, two languages in one title as they
  are burned in. The idea is OpenFilm's (MIT); the writer is Chaya's own.
- **Caption styles** (`core::export::Look`, step 12 of `docs/PLAN.md`). Besides Outline, Box and Large, burned-in
  subtitles Chaya made can follow their words: *Highlight* (the word being said in the accent colour), *Karaoke*
  (words fill as they are said, libass's `\kf`), *Pop* (the word lit, a little larger, settling) and *One at a time*
  (up to three words, large, in the lower third). They use the word times whisper.cpp gave, kept in the video's file;
  a line is followed word by word only when its words are still the ones heard, otherwise it is drawn whole. Subtitles
  from a site have no word times, so the dialog offers these looks only for the language Chaya made, and says so. The
  accent is yellow for white words and white for any other colour. The idea is from OpenFilm's word-by-word captions;
  the ASS is Chaya's own.
- **Premiere Pro project** (`core::xmeml`, step 13 of `docs/PLAN.md`). *Editor project* › *For* › *Premiere Pro* saves
  the same cuts as Final Cut 7's XML (xmeml 5), "Video title - Clips.xml": one file element named by its
  `file://localhost/C:/…` address, a linked video and audio clipitem for each clip, on the same frames as the FCPXML
  (`fcpxml::plan`), the rate as a timebase and an NTSC flag. The subtitles chosen go beside it as "Video title -
  Clips.srt", each clip's lines moved to where the clip sits in the sequence, for Premiere to import as captions;
  xmeml's text generators look different in every editor, so they are not used.
- **Your own videos** (`core::own`, `app/src-tauri/src/own.rs`, `app/ui/own.js`). A video or sound already on the PC
  (a meeting, an interview) dragged from Explorer onto any part of the window, or picked with *Add from this PC*
  beside the Downloads heading (Windows' own file picker, through `tauri-plugin-dialog`, opened by the app so the
  window is granted none of the plugin's commands), is listed where it is: a finished entry (`Manager::add_own`)
  whose source is the file itself (`file:///…`), so nothing ever fetches it and an older Chaya keeps it as it is. It
  opens in the player like any download, where making subtitles, translating, highlights, clips and export work on
  it; what those write for others to find (subtitles as "name.en.srt", exported clips) goes next to it, as for a
  download, and what only Chaya needs (its poster, where playback stopped) in Chaya's own folder. The file is never
  copied, moved or changed, and *Remove from the list (the file stays)* leaves it where it is. Each file is checked:
  it is there, it is a file, and it is a video (MP4, M4V, MOV, MKV, WebM, AVI, WMV) or a sound (MP3, M4A, AAC, WAV,
  FLAC, OGG, Opus) by its extension; one already listed, as the person's own or as a download, keeps its entry; the
  rest are named with why. While files are over the window it says what a drop does; one file dropped opens in the
  player, several are listed with a note. Over a page in the built-in browser, Tauri's drop handler takes the drop from
  WebView2, so the page neither opens the file nor learns its name; the app hands it to the window (`page-drop`).
  The list's site chips name them *This PC*, and their row says *On this PC* and the folder. *For every download*
  (making subtitles) leaves them be: their subtitles are made when the person asks.
- **Putting subtitles right** (`core::fix`, `app/src-tauri/src/fix.rs`). In the transcript each line has a pencil
  (or a double-click) to correct its words: Enter keeps them, Shift+Enter breaks the line, Esc leaves it as it was,
  and an empty line is taken out. Its other button, *said now*, moves the lines so that one starts at the playhead;
  used again on a line at least 5 s away, it stretches them between the two (each line where it is said), for
  subtitles that drift (made for another cut, or another frame rate; at most 25% faster or slower, else it shifts).
  The Subtitles tab's *Timing* moves them 0.1 or 0.5 s at a time, in the language shown or every language (the
  default, so a translation keeps step with its original). Lines that would end before the video starts are left
  out. Each change is written to the subtitle file next to the video, in its own format (SRT or WebVTT), so other
  players see it too; the app keeps the files as they were before each of the last 20 changes of a video while it
  runs, and *Undo* puts them back exactly.
- **Finding what was said** (`core::search`, `app/src-tauri/src/search.rs`, `app/ui/search.js`). The Downloads list's
  find box (Ctrl+F) narrows the list by name, and below the downloads it matches lists the lines of
  every saved video and sound (in every language next to it) that hold all its words, in any order: by video,
  newest first, then by time, each with its time and the words found marked; a click opens the video in the player
  at that line, with that language's subtitles. Case and accents do not count ("ecole" finds "École", "strasse"
  "Straße"). When nothing holds the words, the nearest names and lines are shown and said to be so
  ([`docs/FIND.md`](../docs/FIND.md)). At most 200 lines come back, and the rest are counted. The lines are kept in memory by the app, folded
  once as they are read; before a search it looks again at the subtitle files only when the list changed or a
  second has passed, listing each folder once and reading again only a file whose size or time changed, so making
  or translating subtitles shows up in the next search. The chips' kind and site narrow the lines too.
- **The player.** A saved video or sound opens in Chaya, from the list (its name), the grid or a post's viewer,
  instead of another program (*Open in another app* is in its bar, and offered when WebView2 can't play the file).
  The file comes a part at a time, at most 4 MB per answer, by the HTTP ranges the player asks for
  (`core::serve`), so it seeks without being read whole. Subtitles are the SRT and VTT files next to the video
  ("name.en.srt", `core::subtitles::files_for`), read into lines (`parse`: SRT and WebVTT, styling taken off,
  YouTube's rolling machine captions made one line after another) with a timeline of which line shows when
  (`timeline`: where lines overlap, the later one). Chaya draws the line over the video itself, not with
  `<track>`, so a later step can stack two languages: white words outlined in black, above the controls.
  - **Laid out as Vimpo's player is**: the bar over it holds only the title, *Open in another app*, *Show in
    folder* and close; everything else has one place. The player draws its own controls over the picture (play,
    sound, the time, a seek bar that shows what has loaded and the time under the pointer, speed 0.5× to 2× in a
    small panel, CC, full window); they fade while it plays and the pointer rests, and the line moves down.
  - **Beside it, tabs** (a ground that slides to the one chosen; ← and → move between them): *Transcript*,
    every line with its time, the one on show a card lit with the accent and kept in view, a click playing from
    there; with no subtitles yet, its one action is *Make subtitles*. *Subtitles*: which language is shown, and
    making them again on this PC. How making them goes shows over the tabs, with a thin line of light and *Stop*.
    *Highlights*, *Clips* and subtitle styles are described above.
  - Keys: Space plays and pauses, ← and → go back and on 5 s, M mutes, C shows or hides the line, F or a
    double-click fills the window, Ctrl+B makes a clip, I and O set a clip's edges, Esc leaves full window, then
    lets go of chosen lines, then closes the timeline, then closes the player. Keys typed in a field (a clip's
    name) are the field's. Speed, sound, subtitles on or off, the
    language and the tab are kept in the window. Where playback stopped is kept in `videos/ID.json` in the app's data
  folder (`core::video`, one file per download, which later steps add to), and the video starts there next time,
  saying so with *Start over*; one barely started, or stopped in its last 10 s (its last twentieth if shorter),
  starts at the start. Removing or cancelling a download deletes its file there, since its number can be given
  again.
- **Subtitles made on the PC** (`core::speech`). *Make subtitles* in the player (the transcript's one action when
  there are none, and in its *Subtitles* tab);
  and, in Settings › Speech recognition, *For every download*, which makes them for each video downloaded that came
  without any. The first time, the speech model is fetched (the player and the row say how far), then the row and
  the player say how far listening has got, with *Stop*; the subtitles appear in the player when done, and are
  saved next to the video as "Title (720p).en.srt" in the language heard (or the one picked), replacing a file of
  that name. One video at a time; the rest wait their turn.
  - **The models**, in Settings › Speech recognition with their sizes: the one *In use*, those *Downloaded* or
    *Partly downloaded* (a fetch stopped part-way), *Delete* beside each of those (freeing its room; it is fetched
    again when next used), and how much room the models take on this PC. The transcript of subtitles Chaya made
    names the model that heard them and whether on the graphics card ("English · 42 lines · Made by Large v3
    Turbo, on the graphics card", from `videos/ID.json`), as does the note when they are made. They are
    Cohere Transcribe Nano (335 MB) and Cohere Transcribe (1.7 GB), which mishear least in the fourteen languages they
    know, and Large v3 Turbo quantized (574 MB, the default), for any language. With a language chosen that the model
    doesn't know, the default listens, and the settings say so. Models Chaya used to offer (Whisper's Tiny, Small, Medium
    and Large v3: `retired` in `models.json`) are listed only while they take room, with *Delete*.
    Each is fetched when first needed from Hugging Face, at the commit `models.json` names, into `speech/models/` in the app's
    data folder, as "name.part" until whole (a fetch stopped part-way carries on from what arrived), and kept only
    if its SHA-256 is the one `core/src/speech/models.json` pins; CI checks those pins against Hugging Face's own
    list (`engine/check_models.py`). The language spoken is *Detected*, or picked from the list.
  - **A service instead** (`core::speech::cloud`): Groq's `whisper-large-v3`, OpenAI's `whisper-1` or Google's
    `gemini-transcribe-1`, offered in the models list once their key is saved under AI model, or *Your own subtitle
    service* (an address that answers OpenAI's `/audio/transcriptions`, a model, a key if it takes one, and *Test*,
    which sends it a second of silence). Each says what it is asked for and costs; the one chosen says where the sound
    goes. It is sent five minutes at a time; the job names it while it listens ("Making subtitles with Gemini
    (gemini-transcribe-1) · 40%").
  - **The sound**: ffmpeg turns it into 16 kHz mono WAV in `speech/work/ID/` (gone when done). The cut-down ffmpeg
    decodes AAC, MP3, Opus, Vorbis, FLAC and PCM for this, resamples, and writes WAV; nothing else is encoded.
  - **Listening**: whisper.cpp's `whisper-cli` (`engine/build_whisper.sh`, v1.9.5, static, AVX2), with full JSON output (each word with its times) and progress. It reads its arguments in the PC's code page, so
    it runs from the speech folder with short relative paths only. How far it has got is read from each stretch of
    speech it writes, as it writes it (its own progress comes only every 5% of the sound, minutes apart with a large
    model on the processor), and both of its output streams are read to the end, whatever bytes they carry. Each 30
    seconds is heard afresh (`-mc 0`), not led by the text before, which kept whisper saying one line over and over
    through music or noise; a segment that only repeats the one before is left out. What it heard, word by word, is kept in the
    video's file (`videos/ID.json`, `core::video`) for the steps that follow. Silences it marks are left out.
    Each word's time comes from the model's attention heads (`-dtw`, which needs flash attention off).
  - **Cohere Transcribe** is heard by `chaya-listen.exe` instead (`engine/listen`, built by `engine/build_listen.sh` from
    transcribe.cpp v0.6.0): Chaya's own small program, which takes whisper-cli's arguments it needs and writes the same
    JSON, so what follows is the same. It hears 20 to 30 seconds at a time, cut at the quietest moment, and hears a
    stretch the model got stuck on again in halves. The model doesn't say which language it heard, so
    `core::speech::language` tells it from the words. It has a Vulkan build too, run and fallen back from as below.
  - **The graphics card**: a second build, `whisper-cli-vulkan.exe` (`build_whisper.sh windows-vulkan`, with Khronos'
    Vulkan and SPIR-V headers), runs on NVIDIA, AMD and Intel cards through the Vulkan driver that comes with them.
    Chaya runs it first when Windows has Vulkan (`vulkan-1.dll`) and *Listen on* in Settings › Speech recognition is
    *Graphics card* (the default; the choice is shown only where it applies). It uses the processor itself on a PC
    with Vulkan but no card, and if it fails (a card without the memory a large model needs, a driver that stops
    it), the processor build listens again and the player says so; what the Vulkan build said, without what it
    heard, is kept in `speech/graphics-card.log` in the app's data folder (`%APPDATA%\com.chaya.desktop`). When the subtitles are made the
    player says where and how long it took ("Subtitles made on the graphics card in 1 min 12 s"), so the two can be
    compared by switching *Listen on* to *Processor*. CI runs the JFK sample through it on Lavapipe, Mesa's Vulkan
    driver for the processor.
  - **Which card, and how fast** (`core::speech::card`): whisper.cpp's Vulkan build listens on the first GPU Vulkan
    lists, and on a laptop with both that is often the processor's own graphics, not the card beside it. Chaya reads
    Vulkan's list itself (Windows' `vulkan-1.dll`, through `ash`, once, when first needed), and on a PC with integrated
    graphics and a card of its own hands whisper.cpp the card alone (`GGML_VK_VISIBLE_DEVICES`); a value the person
    set is left as it is. It decodes greedily (`-bs 1`), not with a beam of five: on a two-minute test the words came
    out the same but one, a third faster on the processor and more on a card, where decoding is most of the time.
  - **How far it has got**: *Getting ready* while the model loads (on a card the first time also prepares it), then
    the share of the sound heard, with about how long is left from the pace since it first moved, then *Finishing*
    (`app/ui/pace.js`).
  - **Short lines** (`core::speech::lines`): what was said is cut where a sentence ends and at pauses of 0.7 s or
    more (1.4 s after "the" or "of"); a line still longer than 5 s or 44 characters is cut at its best gap,
    one scoring higher after a comma, at a longer pause, before "and", "but" or "because" and when it leaves the
    halves alike, and lower after "the", "of" or "to", between an adjective and its noun, or leaving a half too
    short. A piece too small to read joins a neighbour. Each line shows 0.2 s before its first word and stays 0.3 s
    after its last (at least a second, where the next leaves room). Word lists for English, Spanish, Portuguese,
    French, Italian, German and Hindi; Chinese, Japanese and Thai keep whisper.cpp's segments for now.
- **A video's subtitles from the site.** A video's lookup also lists its language and the site's subtitles
  (`chaya_engine` with `--subtitles`; the phone never asks). Its download picks the subtitles in the video's own
  language, those a person made before the machine's captions in that language, and never a machine translation
  (`core::subtitles::pick`); a video whose language the site doesn't say gets its first subtitles. Once the video
  is whole they are fetched from the site with the video's own headers, and saved next to it as SRT,
  "Title (720p).en.srt", where VLC and other players find them too. Subtitles that can't be fetched or read are
  left out; the video is saved all the same. A quality saved as sound alone takes none.
- **The list narrows** as the phone's library does: by kind (Videos, Pictures, Audio, ZIPs), by the site it came
  from (`core::library::site_of`, the phone's `siteOf`, from the page it was found on or the file's own address),
  and by words in its name or title, in any order and with a slip forgiven when nothing matches (`core::find`), all
  three together. A group of chips shows only once the downloads span two or more
  of its values, and the search once there are two downloads.
- **Picture and sound apart** (most of YouTube's qualities): the picture is fetched into
  "name.picture", then the sound into "name.sound", then ffmpeg copies both into one MP4 (nothing is
  re-encoded, so it takes seconds and loses nothing) with its index at the front, and the halves are
  deleted. What is left to do is worked out from which halves exist, so pause, a closed app and Retry
  carry on from the right step. The row says which half is on its way, then "Joining picture and
  sound". Any MP4 picture joins: H.264, and the AV1 and HEVC of YouTube's higher qualities.
- **YouTube's files** (`googlevideo.com`) come in 10 MB pieces, three at a time, each written at its
  place, as on the phone: one request goes at about the speed of playback. "name.part.pieces" lists
  the whole pieces, so a resume asks only for the rest. A server that answers a piece with anything but
  that piece, or a file of another length than yt-dlp said, gets the rest the ordinary way.
- **Streams** (`stream`): for HLS, the playlist is read (for a playlist of qualities, the best one's); for
  DASH, the pieces are those yt-dlp listed from the manifest, its initialization section first. They are
  fetched in order, three at a time, with the site's headers, into "name.stream". Pieces
  encrypted with AES-128 are decrypted with their key; a stream with DRM (SAMPLE-AES, or a key only a
  DRM system opens) is refused, as on the phone. "name.stream.part.segments" counts the pieces written,
  so a resume asks only for the rest. Once whole, ffmpeg copies the stream into an MP4 ("Saving as
  MP4"), or an M4A for sound only. A picture-only stream is joined to its sound like a picture file.
  The size shown is yt-dlp's estimate until a few pieces have arrived, then worked out from them.
- What is chosen for a quality: a ready-made file, then picture and sound files joined, then a stream with
  both, then a picture-only stream joined to sound, each as an MP4. A quality whose picture is only VP8 or
  VP9 (YouTube's 1440p and 2160p for many videos, and many players' DASH streams) is saved the same ways as a
  **WebM** instead (`Choice::saved_as`): its VP9 picture with Opus or Vorbis sound, copied as they are. MP4 would
  need that picture's settings, which only a decoder could read, and the app's ffmpeg has none for pictures;
  WebM takes them as they are, with the matroska and webm muxers and the VP9 parser the build already has. Such a
  quality is offered only with WebM sound to pair (AAC cannot go in a WebM). The card names it "WebM", and the
  row "Saving as WebM". Windows 10 and 11 play WebM in Media Player and every browser. The card says some
  qualities can't be saved yet when a link has some the app cannot save.
- **An account as one ZIP** (`download::archive`), as on the phone: an Instagram or X account's card offers
  *Save all posts with my sign-in* when the browser holds one, and *Try without signing in*. The bundled
  engine lists the account (`chaya_engine profile`, gallery-dl, at the site's pace) into
  "name.zip.files/list.jsonl", one file a line; the row counts what it has found so far. Each file is then
  fetched with the headers gallery-dl names for it (never the browser's cookies) into that folder, then
  everything is packed as it is (stored, ZIP64 for the very large) into the ZIP, with `not-saved.txt` naming
  any file the site no longer had or would not send. A file is asked for again after 3 s, 15 s and a
  minute; a connection or site still failing after that stops the ZIP for Retry, and a file that keeps
  failing on its own is left out. What is done is read from the folder, so a pause (which asks the listing
  to stop at its next file), a closed app and Retry carry on from there. A private account the person does
  not follow, an account that is gone, or one a site shows only to signed-in people fails saying so.

## The built-in browser

- Typing a page's address, a bare site (`example.com`), or words opens the page inside the window; words
  search Google, as on the phone. A link to a video or post on the four sites is looked up instead, and an
  account's shows its card (*Open the page* opens it). On an account's page, its card is in the bar's panel.
- The page is a WebView2 webview of its own (Tauri's multiwebview, the `unstable` feature), drawn over
  the window where the window's `.page` leaves room for it. The window draws the bar around it (back,
  forward, reload or stop, Downloads, close), tells the app where the page goes whenever its layout
  changes, and hides the page while it shows the downloads, the player or the viewer in its place. A panel
  (the settings, the ad blocker's, a page's downloads) opens beside the page: the page narrows to what the
  panel leaves and keeps playing. In a window too narrow for both (under 360 pixels of page left), a still
  picture of the page stands in for it (`page_picture`: WebView2's `CapturePreview`, held only in the window
  while the panel is open). The title bar stays over the player and the viewer: a tab, + or Home closes the
  player and goes there, and the settings open over it.
- The window opens where it was left, maximized if it was (`window.json` in the app's data folder,
  `core::placement`), or, the first time, at 85% of the screen (at most 1600×1000) in its middle. It starts
  hidden, so it is never seen jumping there; a window left on a screen that is gone opens as the first time.
- **The title bar is Chaya's own row** (`decorations: false`), as in Edge and Chrome: the tabs, the settings on
  Home, and Windows' three buttons, drawn as Windows draws them. Its empty space is marked `app-region: drag`,
  which WebView2 hands to Windows (wry turns that on), so it drags, snaps to a screen's edges, maximizes on a
  double click and shows the window's menu on a right click as Windows' own does; on Linux, Tauri's
  `data-tauri-drag-region` drags it. Windows resizes the window from its edges, outside it, in the shadow it keeps.
  Windows can't tell Chaya's maximize button is one, so resting the pointer on it asks for Windows 11's snap
  layouts (`window::snap_layouts` presses Win+Z, only while Chaya is the window in front). A page's own
  `app-region` is turned off (`IsNonClientRegionSupportEnabled`), so no page can drag the window.
- F5 and Ctrl+R reload the page wherever the focus is, and Alt+Left and Alt+Right go back and forward.
  Back (the button, Alt+Left or Escape) from the Downloads list goes back to the page it covers. Home, in
  the bar beside Reload, closes the page for Chaya's own start. Left to WebView2, pressed outside the page they
  reloaded Chaya's own window instead.
- **Fullscreen video.** A page showing something fullscreen (a video's own fullscreen button) takes the whole
  screen, as in any browser: the page's `ContainsFullScreenElementChanged` makes the window fullscreen and the
  page cover all of it, where WebView2 alone would fill only the page's place under the bar. Esc or the video's
  own button gives the window back as it was; showing another tab or Home leaves fullscreen too.
- **Updates** (`update.rs`, `tauri-plugin-updater`): at most once a day (`update.json` in the app's data
  folder) Chaya asks for `latest.json` on the `windows-latest` release; a newer version is offered in the
  settings (a dot on their button), and fetched and installed only on *Update and restart*, checked against the
  key in `tauri.conf.json` first. Releases are `windows-v*` tags (docs/BUILD_AND_TEST.md).
- **Tabs**, up to ten, each its own webview (`page-1`, `page-2`, …) with its own history, made when the tab is
  first shown. Home is a new tab's start: an address typed there opens a new tab beside the one that was
  shown, and the strip's + goes there. A link that opens a new window opens a new tab. The strip is the title
  bar's row whenever a tab is open; Ctrl+T, Ctrl+W, Ctrl+Tab and Ctrl+1–9 work
  as in any browser, with the focus in a page too (WebView2 keeps a page's keys for the page, so the page's
  `AcceleratorKeyPressed` hands these, and Ctrl+L, to the window). Each tab counts its own blocked ads (`AdBlocker::for_another_page`, sharing the rules
  and the person's choices). The tabs' addresses and titles are kept in `tabs.json` in the app's data folder,
  and come back on the strip at the next start, each loaded only when the person opens it.
- **A page gets nothing of the app.** The app's commands are granted to the window's own webview only
  (`capabilities/default.json`: `webviews: ["main"]`, not the whole window), and a page from the web is
  never local, so a page asking for a command is refused. A page can go only to the web (`http`, `https`,
  `about:blank`; never a file on the PC or another program's link). A page opening another window is held
  back, and the window says so with *Open it here*.
- A download a page starts of a video, a sound, a picture or an HLS playlist goes to the Downloads list,
  named after the file (a playlist after the page), with the page as referrer. Other files (a PDF, an
  installer) are saved as any browser saves them.
- **The browser's sign-in goes with what a page downloads**, as on the phone, so a video behind the
  person's own login saves. Whatever is saved from a page (a download it starts, a file or stream found on
  it) is marked `Source::session`; each time the download starts or resumes, the manager asks the browser's
  cookie store (`cookies_for_url`) for the cookies it holds for that address and adds them, with the
  browser's user agent, to that run's requests only. They are never written into `downloads.json`. A
  stream's pieces and keys from another server than its own get no cookies, and a redirect to another server
  drops them (reqwest). A stream's qualities are read by yt-dlp with the cookies for the stream's address in
  a cookie file (`session::CookieFile`), deleted as soon as the lookup ends.
- **What a page holds.** `src-tauri/src/detector.js` runs at the start of every document of the page,
  frames from other servers included, as the phone's detector and frame agent do between them. It
  watches what the page's players show and load: video and audio elements and their sources, what the
  browser loaded for the page (its resource timings), and the page's fetch and XHR answers that are media
  by their name, their type, or a playlist's first characters (`#EXTM3U`, `<MPD`). A frame tells the
  page's document by `postMessage`, with a nonce only the script knows. The app reads the list every
  1.5 s, while the page shows, by evaluating a call to it under a random name (`page_media`); the page is
  never given a way into the app. `found` checks all of it (http(s) only, bounded), leaves out stream
  pieces and the thumbnails a player shows while seeking, makes byte ranges of one file one item, folds
  likely ads to the end, and names the main video (the biggest visible player's, or the page's stream)
  after the page, as is any other stream on it. A file saves from there (`save_found`), with the page or
  the player's frame as referrer. A stream (HLS or DASH) offers *Choose quality*: the bundled yt-dlp
  reads its playlist or manifest with the page as referrer (`look_up_found`), and its qualities show in
  the same card as a link's, saved by `download_found`.
- **A video site's page.** When the page is a video or post on YouTube, Instagram, TikTok or X, or a pin, it is
  looked up as its link is, and its card is in the same panel, from the bar's pill. Nothing is ever shown
  between the bar and the page, so the page does not move once it shows. Those sites change their address without
  loading a new page, so the window follows the address the page reports each time it asks.
- **Ads are blocked**, as on the phone, with the phone's lists: EasyList and EasyPrivacy (the installer
  carries the phone's copies from `app/src/main/assets/adblock`), and uBlock Origin's own (filters, badware,
  privacy, quick fixes, unbreak, with the parts they `!#include`), Peter Lowe's, IndianList and AdGuard's Popups,
  fetched the first time the browser opens. `chaya-core`'s `adblock` is the phone's engine ported: bare `||host^` rules in a set, the
  rest indexed by a word of their pattern (a regular expression's by a word it must contain); exceptions,
  `$important`, `$third-party` (by the public suffix list), `$domain`, `$to`, `$denyallow`, `$badfilter`,
  `$document`, `$all`, `$popup`, `$redirect`, kinds of request, page-wide exceptions and `!#if` (as Chromium
  on a PC) honoured; options that rewrite a request skipped, never half-applied. A site's procedural hiding
  (`:has-text`, `:upward`, `:xpath`...) is run in its pages by the phone's `chaya-hide` scriptlet.
  The lists are read in the background when the browser first opens (pages load unblocked until then), and
  fresh copies are fetched about once a week; all are fetched before any is replaced, and a copy that does
  not look like a list is thrown away.
  - *Requests* (Windows): the page's WebView2 hands the app every request it makes
    (`WebResourceRequested`), and an ad's or a tracker's gets an empty 204, or the stand-in its rule names
    (`resources`: an empty VAST answer, a Google IMA that says "no ads"), so a player waiting for it goes
    on. That includes the requests of
    its frames and workers, which WebView2 raises only when asked for by source
    (`AddWebResourceRequestedFilterWithRequestSourceKinds`): ads come in frames from their networks' sites,
    and with the plain filter everything those frames loaded got through. The page's own document is
    never blocked. The page opens on `about:blank` and is sent on once this is in place, so its first
    files are judged too.
  - *Scriptlets* (Windows): the phone's `chaya_scriptlets.js` runs in every frame before the page's own
    scripts (`initialization_script_for_all_frames`), wrapped in `src-tauri/src/bridge.js`. It asks which
    scriptlets the document runs, and reports the link the person clicked, with a synchronous request to
    `https://chaya.invalid/`, which the webview answers itself (`ads::answer_asked`): nothing leaves the PC.
    The tab's random key goes in the request's body, where the page cannot see it, through
    `XMLHttpRequest` as it was before the page's scripts ran. Chaya's own three run first everywhere: the
    guard's click report, video-ad emptying (VAST and VMAP, JW Player, Fluid Player, Playerjs, Plyr), and
    YouTube's.
  - *Pop-ups and redirects* (Windows): each navigation of the page (`NavigationStarting`) and each new
    window (`NewWindowRequested`) goes to the guard (`adblock::guard`, the phone's `NavigationGuard`): a
    page goes to another site only on a click on a link to it, its redirects, or what follows moments after
    the person opened an address; a window opens only on a click, and to another site only on a click on
    a link to it. What it stops on a click is offered (*Open*, `open_blocked`); back, forward and reload
    always go. A page whose CSP refuses the scriptlets'
    request cannot report its clicks, so there any click's navigation or window goes through. Elsewhere
    (WebKitGTK), a window the lists name as an ad is refused.
  - *Ad boxes*: `src-tauri/src/hider.js`, in the page's top document, notes the classes and ids the
    document holds once the app asks. The app asks four times a second, under a random name, and
    evaluates the CSS for what was reported (the site's rules, and the rules for every site that start
    with one of those names) back into the same document. Like the detector it hands the page nothing.
  - What the page was found to hold is not offered when it is an ad the lists block.
  - The shield beside the address bar counts what was blocked on the page; its panel shows a site's ads,
    or every site's (`ad_blocking`, `allow_ads_on`, `block_ads`), and reloads the page. The choice is kept
    in `adblock.json` in the app's folder.
- **Using the person's sign-in for a link**, as the phone's *Use my sign-in*: a lookup that fails because
  the site wants a sign-in (or YouTube's bot check) says what the person's sign-in could do (`lookup::SignIn`).
  When the browser holds that site's sign-in cookies (`session::is_signed_in`, the phone's markers), the card
  offers *Use my sign-in*: the site's cookies go to the engine in a `CookieFile`, deleted when the lookup
  ends, and the answer is kept for the download that follows. When it does not, *Sign in to {site}* opens
  the link's own page in the browser (`browse::sign_in_page`), where the site asks for a sign-in; once
  given, the page is looked up again as a video site's page is. Never without the person's tap.
- Under Linux (development only), Tauri stacks a window's webviews instead of placing them, so the page
  shows below the window's content rather than in it, and WebKitGTK saves a page's downloads itself
  without asking the app. WebKitGTK also has no way to answer a page's requests, so there ad boxes are
  hidden and ad pop-ups refused, but requests are not blocked. Windows places the page where it is told,
  asks before every download, and blocks requests.

## Tests

```sh
cd desktop && cargo test --workspace     # chaya-core
python -m pytest desktop/engine          # putting the engine together
python -m pytest app/src/test/python     # chaya_engine, shared with the phone
cd desktop/design && npm test            # the design system
cd desktop/app && node --test test/*.test.mjs   # the window's rules (ui/clips.js, export.js, search.js, own.js, panels.js)
```

`CHAYA_ENGINE_DIR=<an engine folder> cargo test` also runs the prepared engine for real
(`core/tests/bundled_engine.rs`), without the network; CI does this on Windows, where the engine's ffmpeg
joins the test tracks in `core/tests/fixtures` and saves the test stream (`stream.ts`) as an MP4. The
ffmpeg tests use `CHAYA_FFMPEG`, or an `ffmpeg` on the PATH, and say they were skipped when there is none.
The stream tests serve playlists and pieces from a local server, encrypted ones included. The ad
blocker's tests read the phone's lists from `app/src/main/assets/adblock`, and fetch fresh ones from a
local server. On Windows, `ads::webview_tests` opens a real WebView2 page served from the PC and checks
that its ads are never fetched and the rest of it is, that its scriptlets run, and that the page sending
itself to another site unasked never gets there. `app/test/bridge.test.mjs` runs `bridge.js` as the app
builds it, against a stand-in for the PC.

On Linux, building `app/src-tauri` needs WebKitGTK (`libwebkit2gtk-4.1-dev`), the same as Tauri
there. `core` needs nothing beyond Rust.

**The Windows tour** (`app/tour/tour.py`, CI job `tour`) installs the installer on a Windows machine and
starts the app with WebView2's DevTools port open, driving the window through it. CI runs elevated, where
WebView2 ignores `WEBVIEW2_*` variables (and so msedgedriver never attaches), so the job opens the port with
the machine's WebView2 policy for `chaya-desktop.exe`. It takes a real link looked up and a download cancelled, a real Pinterest pin looked up, three pages in the built-in browser, two tabs switched and one closed, a page fullscreen and back, the window maximized and restored by its own button, the Downloads list narrowed by a chip and by a name, the ad blocker's panel,
Night. With `--seed` it also drops a video of its own from `~/Videos/Chaya tour/` on the window, plays it and takes it
off the list (the file must stay as it was), and finds "walk" in the clip's lines and opens the clip at the line. At each step it photographs the whole screen, so the page's place in the window, Windows' fonts and
frame are seen; the pictures and `steps.json` (what each step found) are the run's `chaya-windows-tour`
artifact. A site that refuses the machine is noted, not failed on. Off Windows it runs with `--via webdriver`:
`tauri-driver` and WebKitWebDriver (`webkit2gtk-driver`) on a virtual display, and `--sites` pointing at
local pages.

CI: `desktop.yml` builds the cut-down ffmpeg for Windows and Linux (once per version of
`build_ffmpeg.sh`, kept in the Actions cache); tests `core` and the packaging on Linux with it; and on
Windows puts the engine together, checks it, lints, tests and builds the installer, kept as the run's
`chaya-windows-installer` artifact. After a merge to main that changes the app, once the tour has seen it
start, the installer replaces the one on the `windows-preview` pre-release, so the newest build is always at
[one address](https://github.com/katariyaVivek/chaya/releases/download/windows-preview/Chaya-Windows-preview-setup.exe).
`desktop-design.yml` runs the design system's tests.

## Privacy

The window's own files, fonts included, are packed into the app; nothing is fetched to draw it. The
network is used only for what the person asks: a pasted link to a video or post is looked up with
yt-dlp, which asks that site about it; its poster is shown from the site's image server, without
saying which page asked (`referrerpolicy="no-referrer"`); and a download fetches the file from the
site's server with the headers yt-dlp names for it, and a video's subtitles, when the site has any, from the
address yt-dlp names for them, with the same headers. No sign-in is used for a link and nothing is sent
anywhere else. The list of downloads stays on the PC, and so does where playback of each video stopped
(`videos/` in the app's data folder). The person's own videos are read where they are, never copied, moved,
changed or uploaded, and the search across every video's lines reads the subtitle files on the PC into memory
only. Subtitles made on the PC are listened to on the PC; the speech model is the
only thing fetched for them, once, from Hugging Face, and checked against its pinned
SHA-256. Only if the person chooses a service in Settings › Speech recognition (Groq, OpenAI or Gemini Transcribe
with their AI model key, or their own Whisper server at an address they give) is the video's sound sent, to that
service only, five minutes at a time (`core::speech::cloud`). Pages the person opens in the built-in browser load
as in any browser, and keep their cookies in the app's own WebView2 folder on the PC; they cannot reach
the app. What is saved from a page is fetched with the browser's cookies for that file's own address, read
from that folder each time the download starts and never kept elsewhere; a stream's lookup gets them in a
file that is deleted as soon as it ends. An account's ZIP is listed with the person's sign-in only when they
choose *Save all posts with my sign-in*: the site's cookies are written to a file for the engine, deleted as soon
as the listing ends, and its files are fetched without them. The ad blocker decides on the PC; about once a
week it fetches fresh lists from easylist.to, easylist-downloads.adblockplus.org, ublockorigin.github.io,
pgl.yoyo.org and filters.adtidy.org, sending nothing about
the person, and its settings (on or off, the sites allowed ads) stay on the PC. Its scriptlets ask the app at
`chaya.invalid`, answered on the PC, never sent.

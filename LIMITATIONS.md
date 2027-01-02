# What Chaya does and does not do

These are deliberate scope decisions, not open bugs.

## What Chaya covers

- **Media on the pages you browse:** direct audio and video files (MP4, WebM, MP3, …) and HLS/DASH
  streams (`.m3u8`, `.mpd`), found from network traffic and from the page itself. A finished
  stream is saved as an MP4 file (an M4A for sound only), copied as it is without re-encoding
  when the MP4 container can take it, which covers nearly every stream; otherwise it is
  re-encoded and the download says so. A stream that cannot be saved, or there is no room to
  save, stays in Chaya's cache, where it still plays, with *Save as MP4* to try again.
- **A site's own Download button** (the phone): what the browser itself would save, Chaya saves, of any kind, a file the
  page makes included, and lists it with the other downloads. A file a page saves without a tap is offered first. Chaya
  asks for the file again by its address, as Android's browsers do, so a button that works only once, or that sends a
  form to get the file, can answer with a web page: the download then says so and nothing is saved. A file the page
  made is listed when it is whole, cannot be paused, and needs its page open until then.
- **Extensionless endpoints** whose server reports a media `Content-Type`, after you tap *Scan more
  thoroughly* (same-origin only, at most ten checks, no redirects followed).
- **Links to a single video on YouTube, Instagram, TikTok, X and Pinterest**, looked up by yt-dlp running on
  the phone, with one choice per quality. Where a site serves picture and sound separately, Chaya
  downloads both and joins them into one MP4 or WebM.
- **YouTube playlists and channels**: pasting, sharing, or opening a YouTube playlist
  (`/playlist?list=...`) or channel (`/@handle`, `/channel/...`, `/c/...`, `/user/...`) lists its videos
  flat as they arrive so you can pick which ones to save and one quality ceiling (`Best`, `Up to 1080p`,
  `Up to 720p`, or `Audio only`), with optional subtitles. A `watch?v=...&list=...` link looks up that
  single video right away and offers *View whole playlist* to switch to the playlist picker. Each chosen
  video's media address is looked up only when its turn in the download queue comes, a few at a time,
  always signed out — private, deleted, live, upcoming, or sign-in-only videos are skipped or fail
  individually without stopping the rest.
- **A link to a video on another site**, pasted, shared or typed into the address bar, is looked up by yt-dlp
  too. It works where yt-dlp knows the site; where it does not, a typed or pasted address opens as a page
  instead, and a shared one says no video was found. Only the five sites above are recognised while
  browsing, and only they have the extras below (photos, accounts, sign-in).
- **Pictures in Instagram and X posts**, carousels and tweets of several photos included: every
  picture and video in the post, saved together or one at a time. A public Instagram post needs no
  sign-in. A tweet with one video and some photos offers only the video.
- **Pinterest pins** (`pinterest.com/pin/...` on any of Pinterest's country sites, and `pin.it` short
  links): a picture or GIF pin saves the original file, a video pin offers its qualities, and a
  story pin saves each of its pages' pictures and videos, as found by gallery-dl. A pin that shows a
  video from another site (YouTube, Vimeo) saves that video. The text and background music of a story
  pin are not saved. Boards, profiles and searches are not supported, and Chaya does not use a
  Pinterest sign-in: a pin only signed-in people can see cannot be saved.
- **Everything an Instagram or X account has posted, as one ZIP** (posts only: not stories,
  highlights or reels tabs). Without a sign-in a site shows a visitor little or nothing (Instagram a
  few recent posts at most, X no timeline), so the person can choose to use their sign-in. Listing
  goes at the site's own pace; a big account takes minutes. Files the site no longer has, or keeps
  refusing to send after a few tries, are named in a `not-saved.txt` inside the ZIP.
- **The engine keeps itself current.** About once a day Chaya asks PyPI for newer releases of
  yt-dlp, its YouTube solver scripts (yt-dlp-ejs) and gallery-dl, and uses them from the next start
  once they pass a check, so a site's change is usually handled within days of yt-dlp's fix, without
  a new APK. It can be turned off under Home › Settings › Diagnostics.
- **Files on the internet by name** (*Find files*: on the new tab page and above the address bar's suggestions; on
  Windows, in the address bar while it holds words). A name spelled roughly is enough. Chaya asks eleven places at once
  and shows what each finds as it comes, with a picture where there is one: ODCrawler's index of open directories (28
  million files), the Internet Archive, Eyedex (another index of open directories, 3 million files), YouTube (SoundCloud
  too, for *Audio*), Dailymotion, PeerTube, Audius (music), NASA, F-Droid (apps), arXiv (papers) and two indexes of
  torrents (Torrents.csv and Academic Torrents). All are free and need no key. *Newest first* puts the latest on top. Any
  kind of file can be found and saved: videos, sounds, pictures, documents, ZIPs, disc images and apps. A torrent
  is downloaded by Chaya itself on Android 9 and newer; on Android 8 and on Windows it opens in the torrent app you have.
  A result that is a web page is saved from the results too: *Save* reads the page and offers the video or sound it
  plays, or the pictures, videos and songs it links to (up to 60). What a page adds only by its scripts, or shows only to
  somebody signed in, is not found that way; opened in the browser and played, Chaya sees it as on any page.
- **Torrents** (Android 9 and newer): found by *Find files*, or a `magnet:` link tapped on a page, pasted or shared.
  The first time, Chaya fetches its torrent engine (about 6 MB) once over HTTPS, verifies its checksum, and keeps it in
  private app storage (so people who never use torrents do not download it with the APK).
  Pause, resume and a lost connection work as for any download. How fast one comes, and whether it comes at all, depends
  on who is sharing it at that moment. Each file is saved in the Library by itself, an album of pictures together, and
  one with more than 100 files as a ZIP. All of its files are fetched; choosing some is not possible yet, and neither is
  opening a `.torrent` file. The finished files are in the app's storage and copied to the phone's folders, so a large one
  needs its size twice.
- **Your own sites, searched too** (*Your sites* in *Find files*): up to 20 addresses, each a whole site, an album or
  folder, a channel or account, or a qBittorrent search plugin's `.py` file on GitHub. Chaya reads a site from your
  device, a little more at every search (up to 2,000 pages), and remembers its titles, addresses, dates and pictures'
  addresses. What it remembers shows at once, before the sites are asked: a file taken off a site since is listed until
  they have answered. An album's files are found by the album's title too, and the photo or video pages it shows by their
  pictures are read wherever they are on the same site. A link that has moved is read where it leads.
- Pause, resume and retry, with a reason shown when something fails.
- **A saved link's address expires, and Chaya looks it up again.** A video from YouTube, Instagram, TikTok, X or
  Pinterest is fetched from an address the site stops accepting after some hours. When a download is refused (401/403),
  Chaya looks the link up once more by itself and carries on from the same format; a second refusal fails it with a
  message, and *Try again* looks the link up again too. What was already saved is kept only when the new address is
  shown to be the same file (the site's format id, exact size and, for YouTube, encode time all match, and a sample
  of the saved bytes reads the same); otherwise that file starts over, so two different files are never joined. A
  download saved from a page, not from a link, has no link to look up, so a refusal there is final. The lookup uses
  your sign-in only if the first one did.
- **A short version of a video with subtitles** (the phone): *Short version* in the player plays only the spoken parts
  Chaya finds most important, for as long as you choose, and skips the rest; the saved video stays as it is. The parts
  are chosen on the phone from the words of the subtitles and the chapters, with no server or AI model, so it can choose
  wrong; a tap on a dimmed part of the seek bar puts it back. It goes on in full screen, in picture-in-picture and with
  the screen off. It is offered only for a video with more than two and a half minutes of speech.
- **Blocking ads, trackers, pop-ups and redirects** in the browser, with EasyList, EasyPrivacy, uBlock Origin's
  own lists (with the parts they include), Peter Lowe's list, IndianList, and AdGuard's Mobile Ads and Popups (the
  sign-up and notification boxes pages lay over themselves): requests to ad and tracking
  servers are stopped (Google's ad libraries get harmless stand-ins, so a player waiting for them goes on to the
  video), pages the lists know as scams are refused, ad boxes are hidden, and the lists' scriptlets run at the start
  of each page (most of uBlock Origin's, by Chaya's own code, its JSONPath edits included), which takes the ads out
  of YouTube's player; an ad that still starts there is run to its end at once. On every site, Chaya also empties video-ad answers (VAST, VMAP) before a player reads them, sets JW Player, Fluid Player,
  Playerjs and Plyr up without their ads, and stops pop-ups and redirects the person did not ask for: a page or a
  new window goes to another site only on a tap on a link to it (and that link's redirects), not on a tap on a
  play button whose page sends it to an ad instead, nor on an invisible link laid over the page, nor a second or
  more after the page opened with no tap (an ad's timer); an app, or the Play Store, opens only from a link to it. What it stops on
  a tap is offered (*Open*) in case the guess was wrong; sign-in pages, the same site and the sites a tab came
  from always go through. A site whose button (not a link) takes the person to another site needs *Open* once, as
  does a page that counts down before sending the person to another site's download. uBlock Origin's, Peter Lowe's,
  IndianList and AdGuard's lists are fetched the first time the browser opens, so until then, or offline the first
  time, only EasyList and EasyPrivacy apply. HTML filtering, a few scriptlets (`spoof-css` among them) and procedural
  hiding meant for every site (which uBlock does not apply either) are not supported, so some sites' ads, YouTube's
  among them when it changes how it serves them, can get through until a list catches up with a rule Chaya can run.
  On the phone, WebView shows Chaya neither a page's WebSocket connections nor the kind of each request (a script,
  an image), which Chaya tells from its headers and address, so a rule for one kind can miss; and a tracker hidden
  behind the site's own name (CNAME cloaking) is judged by that name, on both apps. It can be turned off everywhere or for one site. Chaya for Windows does all of this too: the same lists but
  AdGuard's Mobile Ads (made for phones), the same scriptlets, video-ad emptying and guard, a click (a middle click
  included) standing in for a tap. On Windows, a page whose own rules forbid requests to addresses it does not name
  (its Content-Security-Policy's `connect-src`) runs no scriptlets, as they cannot ask Chaya which apply; there a new
  window or a navigation that follows any click goes through, since Chaya cannot see what was clicked, while one
  with no click is still stopped. A frame's own navigations are not judged on Windows, only the page's and the new
  windows any frame opens; what a frame loads is still blocked by the lists.
- **Asking questions across your saved videos** (the phone's Library search box): only what ends in a question mark or
  starts with a question word in English (who, what, where, when, why, how, which) is taken for a question; anything else
  is an ordinary search. It needs subtitles, and finds up to five moments on the phone, by their words and not their
  meaning. *Answer with AI* needs your own AI model; sentences that point to no moment are left out of its answer, and
  it says so when nothing is left.

- **Play all supercut reel from Library subtitle search** (the phone): tapping *Play all N* in the *Said in videos*
  sheet plays every kept match back to back in one full-screen Media3 `ExoPlayer` clipped playlist, interleaved across
  videos and trimmed to saved word timestamps (with 200 ms padding) or subtitle line bounds. Exporting the reel as an
  MP4 supercut is not supported yet.

## What Chaya does not do

- **Vouching for the files it finds.** *Find files* lists what strangers' servers offer under a name. Chaya checks that
  a file is still there, not what is in it: it can be mislabelled, broken or harmful. Before it opens a saved file in
  another app, Chaya says when that file is a program, above all one under the name of something else ("Film.mp4.exe", or
  a "Film.mp4" that is a program inside). It is no virus scanner: it does not know a harmful program from a good one, or a
  document or video made to attack the app that opens it, and it says nothing when you open the file outside Chaya. On Windows such a file is marked as coming from the internet, so Windows checks an app
  before it runs. Whether you may save and use a file is for you to judge, as with any link.
- **Downloading torrents on Windows and Android 8.** There Chaya finds them and hands their links to your torrent app.
- **Going on sharing a torrent.** Chaya gives others the parts it has only while the torrent downloads, at most 100 KB a
  second, and stops when it is done. It does not hide your IP address from them, which no torrent app can by itself.
- **Vouching for a search plugin.** A plugin is a program somebody else wrote. It runs
  sealed off, as a web page does: it cannot reach your files, sign-ins or network, and is stopped after 20 seconds. It can
  still list results that are not what they say, and send your words to any site. On the phone it needs Android System
  WebView 112 or newer; with an older one no plugin is run. Chaya comes
  with none, and suggests one (*Internet Archive torrents*), at the fixed version whose code was read. It keeps the copy it fetched when you added it; remove it and add it again for a newer one. Android may
  clear an app's cache when the phone is short of space, and then Chaya fetches the plugin again.
- **Following links to other sites.** Of what a listed site links to elsewhere, only files are listed (many sites keep
  theirs on another server); list the other site too to search it.
- **Reading every site.** One that shows nothing without a sign-in or its scripts, or that refuses automated reading,
  gives nothing to search, and *Your sites* says so. What a site's `robots.txt` asks programs to leave alone
  is left, except the very page you listed and the site's own search box, which are asked as your browser would.
- **Finding every file.** ODCrawler has listed nothing new since 2023, and about two in three of its links no longer
  answer; Chaya leaves those out, so a search can find less than the index holds, or nothing. Misspellings are forgiven
  a letter or two at a time, not a different word. Each place is somebody else's free service: one that changes, is
  busy or goes away is named under the results, and the others still answer.
- **DRM-protected content** (Netflix and other services using Encrypted Media Extensions /
  Widevine). It cannot and must not be captured.
- **Players fed only through `MediaSource`** on other sites, where no file or manifest ever
  crosses the network. Supporting them would need a custom media pipeline or Chromium-level hooks.
- **Live broadcasts**, and videos with nothing saveable; Chaya says so instead of trying.

  On Windows, when a web page plays an unencrypted or AES-128 live HLS stream with a retained sliding window, the browser bar offers a one-press pill to save the recent past window (with a *Live clip* side sheet for other lengths) as an MP4 in the Library. Continuous live recording, DRM-protected live streams, live DASH streams, and live clipping on Android are not supported.
- **Players embedded from another server, on an old WebView.** Video in such a frame is found by a
  script that runs inside it, which needs Android System WebView with document-start scripts (any
  recent version). A frame's player that gets its stream some other way than its own requests (a
  service worker, say) is not seen.
- **Content behind a sign-in, unless you choose it.** When a site needs one and the browser is
  signed in, Chaya offers to use that sign-in for the lookup. Sites can limit accounts used for
  automated downloads, so this is always your call.
- **Updating anything but those three Python packages.** Only pure-Python releases of yt-dlp,
  yt-dlp-ejs and gallery-dl are fetched. Python itself, the libraries bundled beside them
  (`requests`, `urllib3` and the rest) and Chaya's own code change only with a new APK, so a release
  that needs a newer library than the APK carries, or another Python, is skipped until then.
- **The phone's two accurate models for every language.** *Make subtitles* hears fourteen languages with Cohere Nano
  (Arabic, Chinese, Dutch, English, French, German, Greek, Italian, Japanese, Korean, Polish, Portuguese, Spanish and
  Vietnamese) and 25 European ones with Parakeet Ultra, Russian and Ukrainian among them. Speech in any other comes out
  as nonsense in one of those, and neither says so: choose TinyASR in that language, or a service with your key.
  Subtitles made by themselves after a download use the first of the two that is on the phone, whatever is spoken. Nano
  is a 335 MB download and needs about 700 MB of free memory while it listens; Parakeet Ultra 486 MB and about 1 GB.
- **Whisper on the phone.** Its two small models misheard too much to keep: read sentences came out with 27% of words
  wrong in Catalan, 43% in Tagalog and more than half in Galician and Welsh. Languages that only they
  tried to hear now need a service with your key, or Chaya for Windows' Large v3 Turbo: Basque, Breton, Catalan, Faroese,
  Galician, Haitian Creole, Hausa, Hawaiian, Javanese, Latin, Lingala, Luxembourgish, Malagasy, Maori, Nepali, Occitan,
  Pashto, Sanskrit, Shona, Sindhi, Somali, Sundanese, Swahili, Tagalog, Tibetan, Welsh, Yiddish and Yoruba.
- **Cohere Transcribe on Windows in other languages.** Both of its models hear the same fourteen languages. With another
  one chosen in Settings › Speech recognition, Large v3 Turbo listens instead; with *Detected*, speech in another
  language comes out wrong, so choose Large v3 Turbo for videos in many languages.
- **TinyASR guessing the language, or hearing two at once.** It listens in the one language you choose on the card, so
  it is not used for subtitles made by themselves after a download, where nobody has chosen one. English words in
  Hindi are heard, in English letters; other mixtures are untried. A stretch of speech it says nothing of is heard a
  second time, which finds most of what was missed, not all. It is a 32 to 42 MB download for each few languages.
  Chaya's tests listened to ten short read sentences in each of 68 of its 78 languages, and to longer talks only in
  Hindi and English; Chinese in Traditional characters, Serbian in Latin letters, Uzbek in Cyrillic, Sinhala,
  Albanian, Turkmen, Tatar, Bashkir, Nynorsk and Kurmanji were not listened to. Only Standard Arabic is
  offered, not its dialects.
- **Gemini Transcribe and your own service, untried with a real key in tests.** On both apps, Chaya's tests check
  what is sent to Gemini Transcribe and read back answers in the form Google documents, against a local server; no
  test reaches Google. Your own service must answer OpenAI's `/audio/transcriptions` with `verbose_json`; one that gives only text,
  with no times to place the lines by, is said to have answered in the wrong form. Who is speaking is not asked for.
- **Carrying on from the very second, and more than one video per lane.** Making subtitles on the phone with Cohere Nano
  or Parakeet carries on from the last 20 to 30 seconds heard; with TinyASR, a service, or on Windows, from the last whole
  five-minute piece. If Android closes Chaya while it listens, it carries on when Android lets it start again or when
  Chaya is next opened; some phones close apps in the background whatever they are doing, unless their battery setting
  for Chaya allows it. The phone listens to one video at a time
  and the services to one between them; others wait their turn. Android 15 stops background work of this kind after
  six hours a day; what was heard is kept, and it carries on when Chaya is next opened.
- **Subtitles as good as Windows' (the phone).** A video saved from a link keeps the site's own subtitles in the
  language spoken, when the site has them. One without can have them made on the phone with Cohere
  Transcribe's Nano model (Windows also has the full one, which mishears less), with Parakeet Ultra, with TinyASR in a language you choose, or through a configured cloud speech service (Groq,
  OpenAI, Gemini Transcribe, or your own); a long video is listened to five minutes at a time, so a word said
  across the cut can be lost. A stream kept only in the cache is saved as an MP4 first. The phone keeps one
  language of subtitles per video; translations sit beside them.
- **Joining split tracks beyond MP4 and WebM.** On the phone, Chaya joins H.264, HEVC, and AV1 pictures with AAC sound
  into MP4 (via Media3's `Mp4Muxer`), and VP8/VP9 pictures with Opus or Vorbis sound into WebM (via Android's
  `MediaMuxer`). Picture-only HLS or DASH manifests are not joined on the phone yet.
- **More than 50 tabs, or more than four in memory.** Up to 50 tabs can be open. Only the four shown
  most recently keep their page in memory; the others keep their address and history and load
  again when shown, as Chrome's do. Tabs come back after Android closes the app, but a page's own
  state (a form half filled in, how far a video had played) does not.
- **Saving a file out of an account's ZIP on Android 8 or 9.** *Save to phone* needs Android 10 or
  newer; on older phones a file can still be opened or shared. Videos inside a ZIP show an icon
  rather than a frame, since a frame would mean taking the whole video out.
- **Bookmark folders, import, export or sync.** Bookmarks are one list, kept on this phone; there is
  no way yet to bring them in from another browser or take them out, and nothing is synced.
- **Browser extensions.** Android's WebView, which Chaya's browser is built on, cannot run them, so
  uBlock Origin itself cannot be added; the built-in blocker uses its lists instead.
- **Following your own videos when they move (Chaya for Windows).** A video or sound added from the PC is
  listed where it was, and Chaya keeps no copy: moved, renamed or deleted, it can no longer be played from
  Chaya's list; add it again from where it is now. Subtitles made or translated for it are written next to it,
  as for a download ("name.en.srt"), but never over a subtitle file Chaya didn't write: when one of that name is
  already there, Chaya leaves it and says so, and the person renames or moves it to have Chaya make its own. A
  folder Windows does not let Chaya write to can't hold them.
- **What uBlock Origin does beyond what Chaya runs.** Its HTML filtering, a few of its scriptlets and the procedural
  filters lists write for every site (which uBlock does not apply either) are not applied, so some ads a site serves from its own servers
  inside the video can still play, and some pages keep an empty space where an ad was.

## Your responsibility

Chaya is for media you own or have permission to download. A site's terms of service may restrict
downloading; following them is up to you.

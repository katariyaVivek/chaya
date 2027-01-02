# Chaya Privacy Policy

**Last updated:** December 2026. Chaya is distributed as a direct APK through GitHub Releases: no Play
Store account, no third-party SDKs.

## What Chaya accesses

- **Your browsing session (WebView cookies, User-Agent, Referer).** Used for one purpose: downloading
  media you are already viewing, including content behind your own login. Cookies are sent with the
  download request for that file and are not stored anywhere except Android's own WebView cookie
  jar. A stream's requests, redirects included, each carry only the cookies the browser holds for
  that request's own address, as the page itself would send them.
- **Your sign-in on YouTube, Instagram, TikTok or X, only if you choose it.** When a video needs a
  sign-in and the browser is signed in, Chaya offers *Use my sign-in*. If you tap it, that site's
  cookies are written to a temporary file in the app's private storage for yt-dlp (or gallery-dl,
  for a post's pictures) to use, and the
  file is deleted as soon as the lookup ends, whether it worked or not. Chaya never uses your
  sign-in without that tap.
- **Saving a whole Instagram or X account.** The account sheet asks whether to use your sign-in
  (*Save all posts with my sign-in*) or not (*Try without signing in*). That choice is stored with the
  download, so resuming it later never switches to your sign-in by itself. The cookies are used only
  while the account's posts are listed, then deleted; the files themselves are fetched without them.
- **Players embedded from other servers.** Many pages play their video in a frame from another
  server. A small script of Chaya's runs inside such frames. It only looks at what the frame's own
  player has already loaded, and tells the page's media list about video and audio. It sends nothing
  anywhere and makes no request of its own. It cannot reach the app; the page's detector passes its
  findings on, and Chaya keeps only addresses the browser really loaded. A file from such a player
  is downloaded naming the player's page as the referrer, as the player's own requests do.
- **Files a page saves.** A small script of Chaya's runs in the page you are viewing (not in frames from other
  sites) and tells Chaya the name on a Download link that is tapped, and keeps hold of a file the page made itself
  until it is saved; anything it noted is cleared when you leave the page. Chaya takes such a file only when the
  browser says the page is saving it, and if you did not just tap for it — for instance, after opening or scrolling a
  page — Chaya asks before saving it. A file the page made itself goes from the page to your phone's storage and
  nowhere else.
- **Storage.** Downloads are saved to app-private storage; on Android 10 and newer, each finished
  download is also copied to your phone's public media folders (Movies, Music, Pictures, Downloads), where
  other apps can see it. Download history (addresses, file names, progress) is kept in
  a database on your phone.
- **Your own videos, only the ones you pick.** Library › *Import from this phone* opens Android's file picker; Chaya
  can read only the video or sound you choose there, and keeps that permission so it still plays after a
  restart. It keeps the file's address, name and size in its database, on your phone only. The file stays where
  it is: Chaya never copies, changes, uploads or deletes it. Deleting it in Chaya only takes it out of the
  Library and gives the permission back.
- **What you copied, only when you tap Paste.** The browser's *Paste* and the bar's *Paste a link* (on Home and in
  the Library) read the text you last copied, once, and open it as if you had typed it. Chaya never reads the
  clipboard otherwise.
- **Notifications.** Download progress and media playback controls while a saved video plays in the
  background (on-device only, with no network requests), only after you grant the system permission,
  and only after an in-app explanation on first use.

## What Chaya stores, and where

All Chaya data on Android — databases, files, preferences, external app storage, and WebView data — is excluded from
Android cloud backups and device-to-device transfers, so none of it leaves your phone that way or moves to a new
phone. The copies of finished downloads in your phone's public media folders (see *Storage* above) are not Chaya's
data: like any file there, they go wherever you or your phone send those folders, such as a photo backup or a move to
a new phone.

- Download history: **on your phone only**.
- Frames taken from your videos for the downloads grid, and files taken out of an account's ZIP
  to view or share: **on your phone only**, in the app's cache. They are deleted with their
  download, and Android may clear them sooner. *Share* hands a file only to the app you pick, and
  *Save to phone* puts a copy in your phone's own folders.
- Browsing history (each page's address, title, when you last opened it and how often) and
  bookmarks: **on your phone only**, in the app's database. They are used only to show the History
  and Bookmarks screens and the suggestions under the address bar. History → ⋮ → *Clear history*
  deletes the last hour, the last day or everything; × beside a page deletes just that page; the
  *Save history* switch on the History screen stops pages being kept at all. × beside a bookmark,
  or the star beside the address, removes it.
- Ad blocker settings (whether it is on, and the sites you let show ads): **on your phone only**.
- The subtitles saved with a video from a link, as an SRT file, and its chapters (their times and titles, as the
  site lists them): **on your phone only**, in app-private files, shown on the picture, as the transcript and on the
  seek bar in Chaya's player. They are deleted with their download. When you put the subtitles right in the
  player (a line's words, or their timing), Chaya writes the change to that same file; what it said before each
  change is kept in memory for *Undo* while the app runs, and nowhere else. A translation of them made by your own AI
  model (*Translate* in the player), a version for each language and model: **on your phone only**, beside them, and
  deleted with the download. The highlights your model found in them (*Highlights* in the player), and the clips you cut (their names and times):
  the same. Subtitles made on the phone are kept as the video's own subtitles, above, and the speech model in the app's files.
  How loud a video's sound is, measured on the phone for the clip timeline, and a clip saved as a video or SRT: in
  the app's cache, until Android clears it. *Share* hands a clip only to the app you pick; *Save to phone* puts a
  copy in your phone's Movies (or Downloads, for SRT).
- Where you stopped each saved video in Chaya's player (the time, the video's length and when you stopped), so
  it starts there again and Home says where you stopped: **on your phone only**, in the app's preferences. It is
  deleted with its download.
- Settings › AI model (the service you chose, its address and model, and its key): **on your phone only**, in the
  app's preferences. The key is encrypted with a key kept in the Android Keystore, which never leaves the phone and
  which Chaya itself cannot read out; it is never stored as you typed it. Like all other Chaya data on Android, these
  settings stay out of cloud backups and device transfers. *Forget* deletes the key.
- Open tabs (their addresses, titles, back and forward history, a small picture of each page and
  the site's icon), so they come back after Android closes the app: **on your phone only**, in
  app-private files. Closing a tab deletes its files; *Close all tabs* in the tab grid's ⋮ menu
  deletes them all.
- Newer copies of yt-dlp, yt-dlp-ejs and gallery-dl fetched from PyPI, and when they were checked:
  **on your phone only**, in app-private files.
- The torrent engine (`libtorrent4j.so`), fetched once the first time you save or resume a torrent on Android 9 and
  newer: **on your phone only**, in app-private files (marked read-only and verified by SHA-256 before every load).
- When Chaya last checked GitHub for a newer Android release, the ETag from that response, and the
  newest version seen with its release page link: **on your phone only**, in an app-private file.
- Diagnostics (crash reports and an event log, with addresses stripped of any embedded credentials,
  query strings and fragments): **on your phone only**, in app-private files. Nothing is uploaded
  automatically; a report leaves the phone only when you tap Share.

## Network traffic

Chaya talks only to the sites involved in what you do:

- the pages you open, and the media you download from them;
- same-origin checks of a page's media types, only after you tap *Scan more thoroughly*;
- for a YouTube, Instagram, TikTok, X or Pinterest video, that site, which yt-dlp (running on your phone)
  contacts to find the video's files (for an Instagram post, its pictures too), and for an X post with
  pictures, a Pinterest pin, or an Instagram post yt-dlp could not read, that site again, which gallery-dl (also running
  on your phone) contacts to list the post's pictures, both when you paste or share a link and when the page you
  are viewing is a single video on one of those sites;
- for a YouTube playlist or channel, YouTube, which yt-dlp (running on your device) contacts **without
  cookies** to list the playlist's or channel's videos when you open the playlist picker, and then
  contacts **without cookies** for each video you chose when its turn to download comes; closing the
  picker stops the listing;
- when you save a video from such a link and the site has subtitles in the language spoken, that site's server
  again, for those subtitles, at the address yt-dlp found for them and with the video's own headers (your
  sign-in cookie only when the subtitles are on the same site as the video);
- for *Find files*, only when you search there: the words you typed go to search.odcrawler.xyz, archive.org,
  www.eyedex.org, www.youtube.com (and soundcloud.com for *Audio*), api.dailymotion.com, sepiasearch.org (PeerTube),
  api.audius.co, images-api.nasa.gov, search.f-droid.org, export.arxiv.org and torrents-csv.com, with no cookies and
  nothing else about you. Academic Torrents' list (academictorrents.com) is fetched whole, without your words, and
  f-droid.org is asked about the apps its search names. The pictures beside the results are loaded from the places and sites that
  list them, which see your IP address. To leave out files that are gone, Chaya then asks the server of each file found in ODCrawler's and Eyedex's lists for
  the file's first byte, so those servers see your IP address, as they would if you opened the link. Chaya never asks
  an address on your own network this way. Chaya keeps no list of what you searched for; what a
  search found is held in memory for five minutes, so the same search does not ask again. When you press *Save* on a
  result that is a web page, Chaya reads that page from your device, and the players and files it names, without cookies
  and never on your own network;
- for a torrent, only when you download one: the first time on Android 9 and newer, Chaya contacts Maven Central
  (`repo1.maven.org`) once over HTTPS with no cookies to fetch the pinned ~6 MB torrent engine (`libtorrent4j`),
  verifies its exact size and SHA-256 before unpacking or loading it, and keeps it in app-private storage so later
  torrents (and updates with the same pin) do not fetch it again. Then, the people who share the torrent, and the servers that bring them together (the
  trackers its link names, and the public directory of torrents called DHT, reached first through dht.libtorrent.org and
  the like). All of them can see your IP address and which torrent it is, and while it downloads Chaya gives the people
  sharing it the parts of its files that you already have. It ends as soon as the download is done, paused or removed.
  Chaya explains this before your first torrent, does not tell them which app you use, and gives them none of your
  other files;
- for the sites you list under *Your sites*, only when you list them, open that list or search: Chaya asks each site for
  its pages from your phone, with no cookies, and for sites with a search box of their own sends it the words you typed. The list, and
  what Chaya remembers of each site (titles, addresses, dates, the addresses of pictures), stay on your phone, and what
  is remembered of a site goes when you remove it;
- a search plugin you add there is fetched from GitHub (raw.githubusercontent.com) once and kept on your phone. It is
  somebody else's program, so Chaya runs it sealed off: it cannot reach your files, your downloads, your sign-ins or the
  devices on your network. It is given the words you search for, and Chaya fetches the web pages it asks for, without
  cookies, from any site it names; so it can pass your words, and with them your IP address, to that site. Chaya comes
  with none, suggests one, and says this before any is added;
- for the ad blocker, about once a week (and the first time the browser opens, for the lists not
  shipped in the app), easylist.to, to fetch fresh copies of the EasyList and EasyPrivacy lists;
  easylist-downloads.adblockplus.org, for IndianList; ublockorigin.github.io, for uBlock Origin's lists and the
  parts they include; pgl.yoyo.org, for Peter Lowe's list; and filters.adtidy.org, for AdGuard's Mobile Ads and
  Popups lists (and any server they redirect to over HTTPS to serve the list file). The requests carry no cookies and nothing about you
  or the pages you visit; the lists are then used on your phone. Blocked requests never leave the phone at all, and
  neither does the link you tapped, which the blocker keeps in memory for a few seconds to tell a link you chose
  from a pop-up or redirect a page made on its own.
- to keep the video-site engine current, about once a day, pypi.org, to ask whether yt-dlp,
  yt-dlp-ejs or gallery-dl have a newer release, and files.pythonhosted.org (where PyPI keeps its
  files) to fetch one when they do. The requests carry no cookies and nothing about you, the links
  you look up or the pages you visit. Turn this off under Home › Settings › Diagnostics ›
  *Keep it up to date*.
- to check for a newer Android release of Chaya, at most once a day a little after opening the app,
  GitHub (`api.github.com`, where Chaya's releases are published) over HTTPS for the newest release.
  Nothing else about you or your phone is sent beyond what any web request carries (your IP address,
  to GitHub, with a minimal `Chaya` user agent and no cookies). Chaya keeps only when it last
  checked, the ETag, and the newest version and release page link on your phone in an app-private
  file. Chaya downloads and installs nothing by itself: when a newer version is out, Settings shows
  a row that opens its release page in your browser if you tap it.
- for *Make subtitles*, the first time a model is used, huggingface.co (and the server it sends the file from), to
  fetch the Cohere Transcribe Nano or Parakeet Ultra model (as transcribe.cpp's author publishes them), or TinyASR's
  model for the language you chose, which is then kept in the app's files. The request carries nothing
  about you or the video; for TinyASR, the name of the file says which few languages it is for. With the phone's own models, the video's sound is listened to on the phone and never sent
  anywhere.
- for *Make subtitles* with Groq, OpenAI or Gemini, only when you choose that service on the card (it is never the
  default, and is offered only once you have saved that service's key under *AI model*): the video's sound, as
  five-minute pieces of 16 kHz WAV, with your key, to that service only (api.groq.com, api.openai.com, or
  generativelanguage.googleapis.com for Gemini Transcribe). The card says so before you send it. Nothing else about the
  video is sent. What the service does with it is up to its own privacy policy. Chaya asks Gemini not to store the
  request (`store: false`); on Google's free tier Google says it may use what is sent to improve its products, and the
  card says that too.
- for *Make subtitles* with your own service, only once you give its address and model under *AI model* and choose it
  on the card: the same pieces of sound, to that address only, with its key if you saved one. Like the AI model's own
  address, a plain `http://` address is accepted only on your own network, so a key never crosses the internet
  unencrypted. *Test subtitle service* there sends it one second of silence.
  While subtitles are made, a notification says so (with *Stop*), and what has been heard so far is kept in the app's
  files beside the video's subtitles, so making can carry on after it stops; it is deleted when the subtitles are made
  or the video is deleted.
- your own AI model, only once you set one up under Home › Settings › *AI model*, and only when you ask for something
  that needs it: *List models* and *Test* there, *Translate* and *Highlights* in the player. Chaya sends the service you chose what that needs (for translation and highlights, the video's
  subtitles and its title) with your key, to that service only: OpenAI, Anthropic, Gemini, DeepSeek, OpenRouter,
  Mistral, Groq, xAI, an address you give, or a program such as Ollama or LM Studio on a PC on your own network. What
  the service does with it is up to its own privacy policy. A key is sent only over `https://`, or over `http://` to an
  address on your own network.
- for a question asked in the Library: the moments that answer it are found on your phone, and typing or pressing
  *Search* sends nothing. Only when you press *Answer with AI* under them, which is there once you have set up an AI
  model and says what it sends and to whom, does Chaya send your question and the words spoken around those moments (at
  most five, up to a minute each) with your key to the AI service you chose. The videos' titles, addresses and times
  are not sent, and nothing else from your Library is.

## Chaya for Windows

Chaya for Windows keeps the same promises, with these differences:

- **Pages you open** in its built-in browser load as in any browser (Microsoft Edge WebView2), and keep
  their cookies in Chaya's own WebView2 folder on your PC. A page cannot reach the app.
- **Open tabs** are kept on your PC (each one's address and title, in Chaya's own folder), so they are
  back the next time you open Chaya. Closing a tab removes it from that file; nothing about them leaves
  your PC.
- **A picture of the page.** While one of Chaya's panels is open over a page, a still picture of the page
  stands in for it. The picture is held only in Chaya's window while the panel is open and is never saved.
- **Finding media on a page.** A small script of Chaya's runs in the pages you open, frames included. It
  only looks at what the page's players already loaded, makes no request of its own and sends nothing
  anywhere; Chaya reads its list to show you what can be saved.
- **Your browsing session goes with what you save from a page**, as on the phone, so content behind
  your own login can be saved. A video, sound, picture or stream saved from a page is fetched with the
  cookies the built-in browser holds for that file's own address, and its user agent. They are read from
  the browser's cookie store each time the download starts or resumes, are sent only to that file's
  server, and are never written into Chaya's list of downloads.
- **Links to YouTube, Instagram, TikTok, X and Pinterest** are looked up with yt-dlp on your PC, without any
  sign-in, unless you choose it (never on Pinterest). When a link needs a sign-in, Chaya offers *Sign in to* the site, which
  opens the link's page in its browser for you to sign in there, and once you are signed in, *Use my
  sign-in*. Only if you tap that are the site's cookies (never your password) written to a temporary file in
  Chaya's own folder for yt-dlp, which sends them only to that site; the file is deleted as soon as the
  lookup ends. Sites can limit accounts used for downloading, so Chaya never uses your sign-in without that
  tap. The yt-dlp Chaya carries runs without plugins, so no add-on installed for another copy of yt-dlp
  on your PC ever sees what it is given. A stream found on a page is looked up the same way when you ask for its qualities: yt-dlp
  reads that stream's playlist from its server, naming the page as the referrer, as its player would.
  If the browser holds cookies for the stream's address, they are written to a temporary file for
  yt-dlp in Chaya's own folder, and the file is deleted as soon as the lookup ends, whether it worked or
  not.
- **Saving an Instagram or X account** as one ZIP works as on the phone: Chaya's engine lists the account
  from the site, without any sign-in unless you choose *Save all posts with my sign-in*. Only then are the
  site's cookies (never your password) written to a temporary file in Chaya's own folder for the listing,
  which sends them only to that site; the file is deleted as soon as the listing ends. The account's files
  are then fetched from the site's servers without your cookies. A private account you don't follow can't
  be saved: Chaya sees only what your account can see.
- **A video's subtitles.** When a site has subtitles for a video you save from a link, Chaya fetches the ones in
  the video's language from the address yt-dlp found for them (the site's own server), with the same headers as
  the video, and saves them next to the video as an SRT file. Nothing else is sent.
- **Subtitles made on your PC.** When you ask Chaya to make subtitles for a video (or turn that on for every
  download), it listens to the video's sound on your PC with the speech model you picked; the sound and what was said never leave
  your PC. The first time, Chaya fetches the speech model you picked from Hugging Face (huggingface.co, where
  the models are published), sending nothing about you beyond what any web request carries (your IP
  address, to Hugging Face), and checks it against the checksum Chaya expects before using it. The model stays in
  Chaya's own folder until you delete it in the settings. What was said, word by word with its times, is kept in
  the video's small file in Chaya's own folder, for later features, and the subtitles are saved next to the video.
- **Subtitles made by a service you choose.** Only if you choose one in Settings › Speech recognition (it is never
  the default, and Groq, OpenAI and Gemini are offered only once you saved their key under AI model): the video's
  sound, as five-minute pieces of 16 kHz WAV, with your key, to that service only (api.groq.com, api.openai.com, or
  generativelanguage.googleapis.com for Gemini Transcribe, which Chaya asks not to store the request; on Google's
  free tier Google says it may use what is sent to improve its products), or to the address you gave for your own
  service, with its key if you saved one (kept in Windows Credential Manager). A plain `http://` address is accepted
  only on your PC or your own network. *Test* there sends your own service one second of silence. Nothing else about
  the video is sent; what the service does with it is up to its own privacy policy. The settings say where the sound
  goes before you make subtitles. If making them stops or the service refuses partway, what the pieces already sent
  were heard to say is kept in Chaya's own folder (never your key), so trying again sends only the rest; it is deleted
  once the subtitles are made, or with the download.
- **Your own AI model.** In Settings › AI model you may choose an AI service you have an account with (OpenAI,
  Anthropic, Gemini, DeepSeek, OpenRouter, Mistral, Groq, xAI, or another service at an address you give) and paste
  your key, or choose a program on your own PC (Ollama or LM Studio). Your key is kept by Windows Credential Manager,
  never in a file of Chaya's, and is sent only to the service it belongs to, over an encrypted connection (plain
  `http://` is accepted only on your PC or your local network). Chaya keeps which service, address and model you chose
  in a small file in its own folder. Contact with the service happens only when you act: listing its models when you
  choose it or save a key, and *Test*, which sends a fixed question ("Reply with exactly this JSON object…") and
  nothing about you or your videos. When you press *Translate* in the player, Chaya sends that service the video's
  title and the text of the subtitles shown (in batches, each with the whole transcript, so names and terms come out
  right), and nothing else: not the video, its sound, its address or anything about you. The translation is kept in
  the video's small file in Chaya's folder and saved next to the video. When you press *Find* in the player's
  Highlights tab, Chaya sends that service the same: the video's title and the subtitles shown, line by line with
  their times, and nothing else. The highlights it finds are kept in the video's small file in Chaya's folder. When Chaya opens Settings, it checks whether
  Ollama or LM Studio is running at its usual address on your PC (127.0.0.1); that request never leaves your PC.
  What the service does with what it receives is up to its own privacy policy.
- **The player.** Chaya plays what you saved on your PC, and remembers where each video stopped, in a small file
  per video in Chaya's own folder, so it starts there next time. The clips you cut from a video (their names and
  times) are kept in the same file; making them sends nothing anywhere. To draw a video's sound on the clip
  timeline, Chaya reads it once on your PC and keeps how loud it is, moment by moment, in a small file beside it;
  that file is deleted with the others when the download leaves the list. Exporting a clip makes a new video or
  subtitle file next to the original, on your PC, with Windows' own video encoder; nothing is sent anywhere. An
  editor project (for Final Cut Pro, DaVinci Resolve or Premiere Pro) is a small file next to the video that names
  where the video is on your PC, the clips' times and, if you choose, their subtitles (for Premiere, in a subtitle file
  beside it); it too stays on your PC. The file is deleted when the download leaves
  Chaya's list. Nothing about what you watch leaves your PC.
- **Your own videos.** A video or sound you drop on Chaya, or add with *Add from this PC*, is read where it is on your
  PC. Chaya never copies, moves, changes or uploads it, and removing it from Chaya's list leaves it where it is.
  Subtitles, translations and clips you make from it are saved next to it, as they are for a download, and what only
  Chaya needs (where playback stopped, its poster, its clips) is kept in Chaya's own folder. Where the file is (its
  folder and name) is kept in Chaya's list of downloads on your PC. A file dropped on a page in Chaya's browser goes
  to Chaya, never to the page.
- **Copied links.** Off until you turn it on in Settings › Copied links. While it is on, Chaya asks Windows for
  Ctrl+Alt+D, and reads the text you copied only at the moment you press it, never before or after; it looks for a
  link to a video or post in that text and looks up that link alone, as if you had pasted it. Nothing else you copied
  is kept or sent anywhere. Whether it is on, and the quality it saves, are kept in a small file in Chaya's own folder.
- **Finding files by name** works as on the phone, only when you press *Find files*: the words go to the same places,
  the sites and search plugins you list under *Your sites* are read and asked in the same way, from your PC, and the
  servers of the files found are asked for each file's first byte. The list of your sites is kept in Chaya's own window
  storage, and what is remembered of them in Chaya's own folder. A search plugin runs sealed off, as on the phone: Chaya fetches the pages it asks for, and it reaches nothing else of yours. A file saved this way is fetched without the
  browser's cookies.
- **Searching what was said.** The find box over your downloads searches the subtitle files next to your saved
  videos, on your PC. Their lines are held in Chaya's memory while it runs, never written anywhere else and never
  sent anywhere.
- **The ad blocker** works as the phone's: it decides on your PC, and its settings (whether it is on, and
  the sites you let show ads) stay on your PC. About once a week (and the first time the browser opens, for the lists
  not shipped in the app) it fetches fresh lists: EasyList and EasyPrivacy from easylist.to, IndianList from
  easylist-downloads.adblockplus.org, uBlock Origin's lists and the parts they include from ublockorigin.github.io,
  Peter Lowe's list from pgl.yoyo.org, and AdGuard's Popups list from filters.adtidy.org (and any server they
  redirect to over HTTPS to serve the list file), with no cookies
  and nothing about you or the pages you visit. Blocked requests never leave your PC. To hide a page's ad boxes, a
  script of Chaya's in the page notes the names of the page's elements for Chaya to read; they go nowhere else.
  Chaya's scriptlets in each page ask Chaya which of them apply, and report the link you clicked, with a request to
  `chaya.invalid`, a name that cannot exist on the internet: Chaya answers it on your PC, and it never reaches the
  network. The link you clicked is kept in memory for a few seconds, to tell a link you chose from a pop-up or
  redirect a page made on its own. A page whose own rules forbid such requests refuses it, and the page's browser
  may then send that page's site its usual report of a refused request, naming `chaya.invalid` and the page's
  address (which that site already has), and nothing else.
- **Updates.** At most once a day Chaya for Windows asks GitHub (github.com, where Chaya's releases are
  published) for a small file naming the newest Windows version. Nothing about you is sent beyond what any
  web request carries (your IP address, to GitHub). When there is a newer version, Chaya says so in its
  settings, and fetches and installs it only when you click *Update and restart*. Every update is checked
  against Chaya's own signing key before it runs, so only Chaya's releases install.

## What Chaya never does

- No analytics, no tracking, no ads, no third-party SDKs.
- No account and no Chaya server: there is nowhere for your data to go.

## Contact

Open an issue on the GitHub repository for privacy questions.

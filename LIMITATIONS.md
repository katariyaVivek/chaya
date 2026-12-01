# What Chaya does and does not do

These are deliberate scope decisions, not open bugs.

## What Chaya covers

- **Media on the pages you browse:** direct audio and video files (MP4, WebM, MP3, …) and HLS/DASH
  streams (`.m3u8`, `.mpd`), found from network traffic and from the page itself. A finished
  stream is saved as an MP4 file (an M4A for sound only), copied as it is without re-encoding
  when the MP4 container can take it, which covers nearly every stream; otherwise it is
  re-encoded and the download says so. A stream that cannot be saved, or there is no room to
  save, stays in Chaya's cache, where it still plays, with *Save as MP4* to try again.
- **Extensionless endpoints** whose server reports a media `Content-Type`, after you tap *Scan more
  thoroughly* (same-origin only, at most ten checks, no redirects followed).
- **Links to a single video on YouTube, Instagram, TikTok, X and Pinterest**, looked up by yt-dlp running on
  the phone, with one choice per quality. Where a site serves picture and sound separately, Chaya
  downloads both and joins them into one MP4.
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
  a new APK. It can be turned off under Downloads › ⋮ › Diagnostics.
- Pause, resume and retry, with a reason shown when something fails.
- **A saved link's address expires, and Chaya looks it up again.** A video from YouTube, Instagram, TikTok, X or
  Pinterest is fetched from an address the site stops accepting after some hours. When a download is refused (401/403),
  Chaya looks the link up once more by itself and carries on from the same format; a second refusal fails it with a
  message, and *Try again* looks the link up again too. What was already saved is kept only when the new address is
  shown to be the same file (the site's format id, exact size and, for YouTube, encode time all match, and a sample
  of the saved bytes reads the same); otherwise that file starts over, so two different files are never joined. A
  download saved from a page, not from a link, has no link to look up, so a refusal there is final. The lookup uses
  your sign-in only if the first one did.
- **Blocking ads and trackers** in the browser with EasyList, EasyPrivacy and uBlock Origin's own
  lists: requests to ad and tracking servers are stopped, ad boxes are hidden, pop-ups and pages sending
  themselves to ad sites or app stores are refused, and the lists' scriptlets run at the start of each page (most
  of uBlock Origin's, by Chaya's own code), which takes the ads out of YouTube's player. uBlock Origin's lists are
  fetched the first time the browser opens, so until then, or offline the first time, only EasyList and
  EasyPrivacy apply. Its `trusted-` scriptlets and procedural hiding (`:has-text`...) are not supported, so some
  sites' ads, YouTube's among them when it changes how it serves them, can get through until a list catches up
  with a rule Chaya can run. It can be turned off everywhere or for one site.

## What Chaya does not do

- **DRM-protected content** (Netflix and other services using Encrypted Media Extensions /
  Widevine). It cannot and must not be captured.
- **Players fed only through `MediaSource`** on other sites, where no file or manifest ever
  crosses the network. Supporting them would need a custom media pipeline or Chromium-level hooks.
- **Live broadcasts**, and videos with nothing saveable; Chaya says so instead of trying.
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
- **Parakeet for every language.** *Make subtitles* on the phone with Parakeet hears English, Russian, Ukrainian and
  22 more European languages only; for others (Hindi, Chinese, Japanese, Arabic…) choose Tiny or Base, or a service
  with your key. Parakeet is a 671 MB download, needs about 1 GB of free memory while it listens, and adds about
  20 MB to the app (sherpa-onnx's ONNX Runtime).
- **Carrying on mid-piece, and more than one video per lane.** Making subtitles carries on from the last whole
  five-minute piece heard, so a stop loses up to five minutes of listening. The phone listens to one video at a time
  and the services to one between them; others wait their turn. Android 15 stops background work of this kind after
  six hours a day; what was heard is kept, and *Resume* picks it up.
- **Subtitles as good as Windows' (the phone).** A video saved from a link keeps the site's own subtitles in the
  language spoken, when the site has them. One without can have them made on the phone, but only with whisper.cpp's
  Tiny or Base model (a phone's memory and battery), which mishear more than Windows' larger ones, and a long video
  is listened to five minutes at a time, so a word said across the cut can be lost. A stream kept only in the cache
  is saved as an MP4 first. The phone keeps one language of subtitles per video; translations sit beside them.
- **Joining HEVC or AV1 pictures.** Only H.264 is joined for now, so those qualities are not offered.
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
- **What uBlock Origin does beyond its lists.** Its scriptlets and procedural filters are not
  applied, so ads a site serves from its own servers inside the video (YouTube's, for one) still
  play, and some pages keep an empty space where an ad was.

## Your responsibility

Chaya is for media you own or have permission to download. A site's terms of service may restrict
downloading; following them is up to you.

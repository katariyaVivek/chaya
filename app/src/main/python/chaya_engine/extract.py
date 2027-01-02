"""Finds out what a YouTube, Instagram, TikTok, X or Pinterest link points to, using yt-dlp.

Called from Kotlin (`PlatformEngine`) through Chaquopy. Only text crosses the language boundary: the
result is a JSON string, either {"media": {...}} or {"error": {"kind": ..., "detail": ...}}.

A post with pictures (an Instagram carousel, a tweet of photos, a Pinterest picture or story pin) comes back with
"items", every picture and video in it, found by gallery-dl (see `posts`), and no "formats".
"""
import json
import re
from urllib.parse import urljoin, urlparse, urlunparse

from gallery_dl import exception as gdl_exception
from yt_dlp import YoutubeDL
from yt_dlp.extractor.common import InfoExtractor
from yt_dlp.extractor.instagram import InstagramIE
from yt_dlp.extractor.twitter import TwitterIE
from yt_dlp.utils import GeoRestrictedError

from . import jsc_provider  # noqa: F401  (importing registers the embedded JavaScript challenge solver)
from . import posts

_ytdlp_extract_subtitles = InfoExtractor.extract_subtitles


def _soft_extract_subtitles(self, *args, **kwargs):
    if not self.get_param('_chaya_soft_subtitles', False):
        return _ytdlp_extract_subtitles(self, *args, **kwargs)
    try:
        return _ytdlp_extract_subtitles(self, *args, **kwargs)
    except Exception:  # noqa: BLE001 - a failing or login-gated subtitle request must not fail the video lookup
        return {}


_soft_extract_subtitles._chaya_soft_subtitles = True
if not getattr(InfoExtractor.extract_subtitles, '_chaya_soft_subtitles', False):
    InfoExtractor.extract_subtitles = _soft_extract_subtitles

# What the app needs to choose a quality and download it; everything else yt-dlp knows is left behind.
_FORMAT_FIELDS = (
    'format_id', 'url', 'ext', 'protocol', 'width', 'height', 'fps', 'vcodec', 'acodec',
    'tbr', 'abr', 'filesize', 'filesize_approx', 'format_note', 'language', 'language_preference',
    'preference', 'dynamic_range', 'http_headers',
)
_INFO_FIELDS = (
    'id', 'title', 'uploader', 'channel', 'duration', 'webpage_url', 'extractor_key', 'is_live',
    'live_status',
)

# Mobile and apex hostnames that Android/Windows accept, rewritten to the hostnames yt-dlp and gallery-dl match.
_CANONICAL_HOSTS = {
    'm.instagram.com': 'www.instagram.com',
    'tiktok.com': 'www.tiktok.com',
    'm.tiktok.com': 'www.tiktok.com',
}


def canonicalize_url(url):
    """Rewrites mobile Instagram and non-www TikTok hostnames to their canonical www hosts."""
    parsed = urlparse(url)
    scheme = parsed.scheme.lower()
    if scheme not in ('http', 'https'):
        return url
    host = (parsed.hostname or '').lower()
    canonical_host = _CANONICAL_HOSTS.get(host)
    if not canonical_host:
        return url
    try:
        port = parsed.port
    except ValueError:
        return url
    userinfo = parsed.netloc.rsplit('@', 1)[0] + '@' if '@' in parsed.netloc else ''
    default_port = 443 if scheme == 'https' else 80
    netloc = f'{userinfo}{canonical_host}' if port is None or port == default_port else f'{userinfo}{canonical_host}:{port}'
    return urlunparse((parsed.scheme, netloc, parsed.path, parsed.params, parsed.query, parsed.fragment))


def extract(url, cache_dir, cookie_file=None, js_runtime=None, fragments=False, referer=None, subtitles=False,
            page=False):
    """Returns a JSON string describing [url]: its title, poster, and the formats it can be saved in.

    [js_runtime] is the path of a QuickJS program for YouTube's challenges. Chaya for Windows ships one; the
    phone has none and solves them through `jsc_provider` instead.

    With [fragments], a DASH format also lists its pieces' addresses, as yt-dlp found them in the manifest:
    Chaya for Windows fetches those itself. The phone hands the manifest to Media3 and never asks for them.

    [referer] is the page a stream was found on, for a stream's address looked up directly (Chaya for Windows,
    listing a stream's qualities): its server may answer only the page's player.

    With [subtitles], the video's language and the subtitles the site has for it are listed too (`_subtitle_tracks`):
    Chaya for Windows saves them next to the video, and the phone keeps them with its download. So are its chapters
    (`_chapters`), which Windows marks on the seek bar and the clip timeline.

    With [page], a page of a site yt-dlp has no reader for is itself read for what it plays or shows (`page_media`);
    "nothing_here" is the error when that is nothing. Without, such a link is "unsupported" at once, asking nobody.
    """
    url = canonicalize_url(url)
    if _is_pin_short_link(url):
        try:
            resolved = (posts.resolve_pin(url, cache_dir, cookie_file, public=True)
                        if page else posts.resolve_pin(url, cache_dir, cookie_file))
        except Exception as error:  # noqa: BLE001 - every failure becomes something the app can explain
            return json.dumps(_error(error))
        if not resolved:
            return json.dumps({'error': {'kind': 'unsupported', 'detail': f'Unsupported URL: {url}'}})
        url = resolved
    elif _is_instagram_share_link(url):
        try:
            resolved = (posts.resolve_instagram_share(url, cache_dir, cookie_file, public=True)
                        if page else posts.resolve_instagram_share(url, cache_dir, cookie_file))
        except (gdl_exception.AuthRequired, gdl_exception.AuthenticationError) as error:
            return json.dumps(_error_of('needs_login', error))
        except Exception as error:  # noqa: BLE001 - every failure becomes something the app can explain
            return json.dumps(_error(error))
        if not resolved:
            return json.dumps({'error': {'kind': 'unsupported', 'detail': f'Unsupported URL: {url}'}})
        url = canonicalize_url(resolved)
    options = {
        'quiet': True,
        'no_warnings': True,
        'skip_download': True,
        'noplaylist': True,
        'socket_timeout': 20,
        'retries': 2,
        'extractor_retries': 2,
        'cachedir': cache_dir,
        'color': 'no_color',
    }
    if cookie_file:
        options['cookiefile'] = cookie_file
    if js_runtime:
        options['js_runtimes'] = {'quickjs': {'path': js_runtime}}
    if referer:
        options['http_headers'] = {'Referer': referer}
    if subtitles:
        options['writesubtitles'] = True
        options['_chaya_soft_subtitles'] = True
    instagram = _KeepingInstagramIE() if _is_instagram(url) else None
    twitter = _KeepingTwitterIE() if _is_x(url) else None

    try:
        with _ytdlp(options, page) as ydl:
            if instagram:
                ydl.add_info_extractor(instagram)
            if twitter:
                ydl.add_info_extractor(twitter)
            if not referer and not _is_pinterest(url) and not _is_direct_media(url) and not _has_dedicated_extractor(ydl, url):
                if page:
                    return _on_page(url, options, fragments, subtitles)
                return json.dumps({'error': {'kind': 'unsupported', 'detail': f'Unsupported URL: {url}'}})
            info = ydl.sanitize_info(ydl.extract_info(url, download=False))
    except Exception as error:  # noqa: BLE001 - every failure becomes something the app can explain
        # yt-dlp fails on a post of photos ("There is no video in this post"), though it read the post: the
        # pictures are in what it kept. Elsewhere (X), gallery-dl can list it.
        post = _instagram_post_or_none(instagram)
        fallback_error = None
        if not post and _may_hold_pictures(url, error):
            post, fallback_error = _post_or_none(url, cache_dir, cookie_file, public=page)
        if post:
            return _media_json(post, page)
        if fallback_error and fallback_error['error']['kind'] in _ACTIONABLE_FALLBACK_KINDS:
            return json.dumps(fallback_error)
        return json.dumps(_error(error))

    try:
        # A multi-item post or one with pictures in it is offered whole, pictures and videos in its order.
        post = _instagram_post_or_none(instagram)
        if post:
            return _media_json(post, page)
        # Some extractors (e.g. InstagramStoryIE for a single photo story with noplaylist=True) return None
        # without raising. Give gallery-dl a chance on post sites; otherwise report unavailable cleanly.
        if not isinstance(info, dict):
            if _is_post_site(url):
                post, fallback_error = _post_or_none(url, cache_dir, cookie_file, public=page)
                if post:
                    return _media_json(post, page)
                if fallback_error and fallback_error['error']['kind'] in _ACTIONABLE_FALLBACK_KINDS:
                    return json.dumps(fallback_error)
            return json.dumps(_error_of('unavailable', 'This link has nothing to download.'))
        # A carousel arrives as a playlist of its videos only; when it holds pictures too, the whole post is wanted.
        if info.get('_type') == 'playlist':
            entries = [entry for entry in info.get('entries') or [] if entry]
            fallback_error = None
            if _is_post_site(url):
                post, fallback_error = _post_or_none(url, cache_dir, cookie_file, public=page)
                if post:
                    return _media_json(post, page)
            if not entries:
                if fallback_error and fallback_error['error']['kind'] in _ACTIONABLE_FALLBACK_KINDS:
                    return json.dumps(fallback_error)
                return json.dumps(_error_of('unavailable', 'This link has nothing to download.'))
        # yt-dlp pulls a quoted tweet's single video into the result even when the outer tweet holds only photos.
        if info.get('extractor_key') == 'Twitter' and _is_x_photo_only(twitter, url, info.get('webpage_url')):
            post, fallback_error = _post_or_none(url, cache_dir, cookie_file, public=page)
            if post:
                return _media_json(post, page)
            if fallback_error and fallback_error['error']['kind'] in _ACTIONABLE_FALLBACK_KINDS:
                return json.dumps(fallback_error)
        # yt-dlp sees only the first video of a Pinterest story pin. A pin that only shows a video from elsewhere
        # (YouTube, Vimeo) is that site's video, and is left as yt-dlp found it.
        if _is_pinterest(url) and info.get('extractor_key') == 'Pinterest':
            post, _ = _post_or_none(url, cache_dir, cookie_file, public=page)
            if post and (len(post['items']) > 1 or any(item['kind'] == 'image' for item in post['items'])):
                return _media_json(post, page)
        return _media_json(_shape(info, fragments, subtitles), page)
    except Exception as error:  # noqa: BLE001
        return json.dumps(_error(error))


def _ytdlp(options, page):
    if not page:
        return YoutubeDL(options)
    from . import page_media

    return page_media.reader(options)


def _media_json(media, page):
    if page:
        from . import page_media

        try:
            media = page_media.public_media(media)
        except page_media.Nothing as nothing:
            return json.dumps(_error_of('nothing_here', nothing))
    return json.dumps({'media': media})


def _on_page(url, options, fragments, subtitles):
    from . import page_media

    try:
        # A sign-in is for the site it was made at, which a page like this is not
        options = {name: value for name, value in options.items() if name != 'cookiefile'}
        return json.dumps({'media': page_media.media_on(url, options, lambda info: _shape(info, fragments, subtitles))})
    except page_media.Nothing as nothing:
        return json.dumps(_error_of('nothing_here', nothing))
    except Exception as error:  # noqa: BLE001 - every failure becomes something the app can explain
        return json.dumps(_error(error))


def _has_dedicated_extractor(ydl, url):
    """Whether a site-specific (non-Generic) yt-dlp extractor claims [url], avoiding slow generic HTML scraping."""
    url = canonicalize_url(url)
    ies = getattr(ydl, '_ies', None)
    if ies is None:
        return True
    extractors = ies.values() if isinstance(ies, dict) else ies
    return any(ie.ie_key() != 'Generic' and ie.suitable(url) for ie in extractors)


_DIRECT_MEDIA_EXTENSIONS = (
    '.mp4', '.m4v', '.webm', '.mkv', '.mov', '.avi', '.flv', '.ts', '.m4s',
    '.mp3', '.m4a', '.aac', '.ogg', '.opus', '.wav', '.flac',
    '.m3u8', '.mpd', '.ism',
)


def _is_direct_media(url):
    """Whether [url]'s path ends with a direct media or stream manifest extension handled by yt-dlp's GenericIE."""
    path = (urlparse(url).path or '').lower()
    return path.endswith(_DIRECT_MEDIA_EXTENSIONS)


def _error_of(kind, error):
    return {'error': {'kind': kind, 'detail': str(error)[:400]}}


def _error(error):
    return _error_of(_kind_of(error), error)


_POST_HOSTS = ('instagram.com', 'x.com', 'twitter.com')


class _KeepingInstagramIE(InstagramIE):
    """yt-dlp's Instagram extractor, keeping the post it read. yt-dlp reads a public post whole without a sign-in
    (gallery-dl cannot) but keeps only its videos; [post] keeps the rest for `posts.instagram_post`."""

    post = None

    @classmethod
    def ie_key(cls):
        # Stands in for yt-dlp's own, under its name.
        return 'Instagram'

    def _extract_product(self, product_info, *args, **kwargs):
        self.post = product_info[0] if isinstance(product_info, list) and product_info else product_info
        return super()._extract_product(product_info, *args, **kwargs)


def _instagram_post_or_none(instagram):
    """The Instagram post yt-dlp read, as the app's media with every item, when it has more than one item or
    holds a picture; else None, so a single-video post keeps yt-dlp's formats and the quality choice."""
    if instagram is None or instagram.post is None:
        return None
    meta, items = posts.instagram_post(instagram.post)
    if not (len(items) > 1 or any(item['kind'] == 'image' for item in items)):
        return None
    media = {key: None for key in _INFO_FIELDS}
    media.update(posts.describe(meta, items))
    media.update({'is_live': False, 'formats': [], 'items': items})
    return media


class _KeepingTwitterIE(TwitterIE):
    """yt-dlp's Twitter extractor, keeping the outer tweet it read. yt-dlp pulls a quoted tweet's video into a
    single-video result even when the outer tweet holds only photos; [status] lets `extract` tell them apart."""

    status = None

    @classmethod
    def ie_key(cls):
        # Stands in for yt-dlp's own, under its name.
        return 'Twitter'

    def _extract_status(self, twid, *args, **kwargs):
        status = super()._extract_status(twid, *args, **kwargs)
        self.status = status
        return status


_X_VIDEO_INDEX_RE = re.compile(r'/video/\d+/?$', re.IGNORECASE)


def _is_x_video_index(url):
    return isinstance(url, str) and bool(_X_VIDEO_INDEX_RE.search(urlparse(url).path or ''))


def _is_x_photo_only(twitter, url, webpage_url=None):
    """Whether the outer tweet read by [twitter] holds only photos (no video or animated_gif of its own) and
    the request does not ask for an explicit `/video/<index>` suffix. Returns False on unrecognized shapes."""
    if twitter is None or not isinstance(twitter.status, dict):
        return False
    if _is_x_video_index(url) or _is_x_video_index(webpage_url):
        return False
    status = twitter.status
    if 'mediaDetails' in status or 'quoted_tweet' in status:
        # Syndication payloads merge quoted_tweet media into extended_entities.media; mediaDetails is outer-only.
        media = status.get('mediaDetails')
    else:
        extended = status.get('extended_entities')
        media = extended.get('media') if isinstance(extended, dict) else None
    if not isinstance(media, list) or not media:
        return False
    if any(not isinstance(item, dict) for item in media):
        return False
    types = [item.get('type') for item in media]
    return all(isinstance(kind, str) and kind == 'photo' for kind in types)


def _is_instagram(url):
    host = (urlparse(url).hostname or '').lower()
    return host == 'instagram.com' or host.endswith('.instagram.com')


# pinterest.com, its country sites (pinterest.co.uk, de.pinterest.com...), and its short links.
_PINTEREST_HOST = re.compile(r'(?:[a-z0-9-]+\.)*pinterest\.(?:com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})|pin\.it')


def _is_pinterest(url):
    return bool(_PINTEREST_HOST.fullmatch((urlparse(url).hostname or '').lower()))


def _is_x(url):
    host = (urlparse(url).hostname or '').lower()
    return host == 't.co' or any(host == site or host.endswith('.' + site) for site in posts._X_HOSTS)


def _is_pin_short_link(url):
    return (urlparse(url).hostname or '').lower() == 'pin.it'


def _is_instagram_share_link(url):
    parts = posts._instagram_parts(url)
    return bool(parts and parts[0] == 'share')


def _is_post_site(url):
    host = (urlparse(url).hostname or '').lower()
    return host == 't.co' or any(host == site or host.endswith('.' + site) for site in _POST_HOSTS) or _is_pinterest(url)


def _may_hold_pictures(url, error):
    # yt-dlp has no pin.it short links of its own, fails on a pin of pictures ("No video formats found"), and follows
    # external links or summary cards on X photo tweets into GenericIE ("Unsupported URL").
    kinds = ('unavailable', 'unknown', 'unsupported') if (_is_pinterest(url) or _is_x(url)) else ('unavailable', 'unknown')
    return _is_post_site(url) and _kind_of(error) in kinds


_ACTIONABLE_FALLBACK_KINDS = ('needs_login', 'bot_check', 'private', 'rate_limited', 'network')


def _post_or_none(url, cache_dir, cookie_file, public=False):
    """Returns (media, error) for the post at [url]: media when gallery-dl listed it, a classified
    error dict when gallery-dl failed, or (None, None) when gallery-dl found nothing."""
    try:
        found = (posts.items_of(url, cache_dir, cookie_file, public=True)
                 if public else posts.items_of(url, cache_dir, cookie_file))
    except (gdl_exception.AuthRequired, gdl_exception.AuthenticationError) as error:
        return None, _error_of('needs_login', error)
    except gdl_exception.AuthorizationError as error:
        return None, _error_of('private' if cookie_file else 'needs_login', error)
    except Exception as error:  # noqa: BLE001
        return None, _error(error)
    if not found or not found[1]:
        return None, None
    meta, items = found
    media = {key: None for key in _INFO_FIELDS}
    media.update(posts.describe(meta, items))
    media.update({'is_live': False, 'formats': [], 'items': items})
    return media, None


def _shape(info, fragments=False, subtitles=False):
    # A carousel post (several photos or videos) arrives as a playlist; the first item is the one shown.
    if info.get('_type') == 'playlist':
        entries = [entry for entry in info.get('entries') or [] if entry]
        if not entries:
            raise ValueError('This link has nothing to download.')
        info = entries[0]

    formats = [_format(f, fragments) for f in info.get('formats') or [] if f.get('url')]
    if not formats and info.get('url'):
        # Some sites answer with one ready-to-use file and no format list.
        formats.append({key: info.get(key) for key in _FORMAT_FIELDS})

    shaped = {key: info.get(key) for key in _INFO_FIELDS}
    shaped['thumbnail'] = _best_thumbnail(info)
    shaped['formats'] = formats
    if subtitles:
        shaped['language'] = info.get('language')
        shaped['subtitles'] = _subtitle_tracks(info)
        shaped['chapters'] = _chapters(info)
    return shaped


def _chapters(info):
    """The video's chapters, as its maker named them (YouTube's, from the description's times), in order: each with its
    start and end in seconds and its title. Chapters without a time, or ending before they start, are left out."""
    chapters = []
    for chapter in info.get('chapters') or []:
        if not isinstance(chapter, dict):
            continue
        start, end = chapter.get('start_time'), chapter.get('end_time')
        if not isinstance(start, (int, float)) or not isinstance(end, (int, float)) or end <= start:
            continue
        title = chapter.get('title')
        chapters.append({'start': float(start), 'end': float(end), 'title': title.strip() if isinstance(title, str) else ''})
    return chapters


# The kinds of subtitle file Chaya reads, best first.
_SUBTITLE_EXTS = ('vtt', 'srt')


def _subtitle_tracks(info):
    """The site's subtitles for the video, one address each, in a kind Chaya reads: every language a person made,
    and of the machine's captions only those in the language spoken (YouTube's "-orig", or the video's language);
    the machine's translations into every other language are left behind."""
    language = info.get('language')
    tracks = []
    for key, automatic in (('subtitles', False), ('automatic_captions', True)):
        for lang, offers in (info.get(key) or {}).items():
            if not lang or lang == 'live_chat' or not isinstance(offers, list):
                continue
            if automatic and not (lang.endswith('-orig') or lang == language):
                continue
            best = next((offer for ext in _SUBTITLE_EXTS for offer in offers
                         if isinstance(offer, dict) and offer.get('ext') == ext and offer.get('url')), None)
            if best:
                tracks.append({'language': lang, 'url': best['url'], 'automatic': automatic})
    return tracks


def _format(f, fragments):
    shaped = {key: f.get(key) for key in _FORMAT_FIELDS}
    urls = _fragment_urls(f) if fragments else None
    if urls:
        shaped['fragments'] = urls
    return shaped


def _fragment_urls(f):
    """A DASH format's pieces in order, each as an address (its initialization section first), or None when
    yt-dlp listed none it could name."""
    pieces = f.get('fragments')
    if 'dash' not in (f.get('protocol') or '') or not isinstance(pieces, list) or not pieces:
        return None
    base = f.get('fragment_base_url')
    urls = []
    for piece in pieces:
        url = piece.get('url') if isinstance(piece, dict) else None
        if not url and isinstance(piece, dict) and piece.get('path') and base:
            url = urljoin(base, piece['path'])
        if not url:
            return None
        urls.append(url)
    return urls


def _best_thumbnail(info):
    if info.get('thumbnail'):
        return info['thumbnail']
    candidates = [t for t in info.get('thumbnails') or [] if t.get('url')]
    if not candidates:
        return None
    candidates.sort(key=lambda t: (t.get('preference') or 0, (t.get('width') or 0) * (t.get('height') or 0)))
    return candidates[-1]['url']


_URL_RE = re.compile(r'https?://\S+')
_HTTP_429_RE = re.compile(r'\b429\b')
_HTTP_503_RE = re.compile(
    r'\b(?:http(?:\s+error|\s+status(?:\s+code)?)?\s+503|503\s+(?:service\s+unavailable|server\s+error))\b'
)


def _unwrapped_errors(error):
    yield error
    exc_info = getattr(error, 'exc_info', None)
    if isinstance(exc_info, tuple) and len(exc_info) >= 2 and isinstance(exc_info[1], BaseException):
        yield exc_info[1]
    cause = getattr(error, '__cause__', None)
    if isinstance(cause, BaseException):
        yield cause


def _kind_of(error):
    for candidate in _unwrapped_errors(error):
        if isinstance(candidate, GeoRestrictedError):
            return 'geo'
        if isinstance(candidate, gdl_exception.NotFoundError):
            return 'unavailable'
    text = _URL_RE.sub('', str(error).lower())
    if 'unsupported url' in text:
        return 'unsupported'
    if "confirm you" in text and 'bot' in text:
        return 'bot_check'
    if any(phrase in text for phrase in ('private video', 'private account', 'is private', 'private post')):
        return 'private'
    if any(word in text for word in (
            'log in', 'login', 'sign in', 'cookies', 'authentication', 'members-only', 'members only',
            'join this channel')):
        return 'needs_login'
    if any(phrase in text for phrase in (
            'live event will begin', 'premieres in', 'is a live stream', 'live broadcast', 'currently live')):
        return 'live'
    if any(phrase in text for phrase in (
            'not available in your country', 'not made this video available in your country', 'due to geo restriction',
            'geo-restricted', 'geo-blocked', 'not available in your region',
            'blocked in your country', 'blocked in your region')):
        return 'geo'
    if _HTTP_429_RE.search(text) or any(phrase in text for phrase in (
            'too many requests', 'rate limit', 'rate-limit', 'rate limited', 'ip address is blocked')):
        return 'rate_limited'
    if 'service unavailable' in text or _HTTP_503_RE.search(text):
        return 'network'
    if any(word in text for word in (
            'not available', 'unavailable', 'removed', 'not found', 'could not be found', 'does not exist', '404',
            'no video', 'nothing to download')):
        return 'unavailable'
    if any(word in text for word in (
            'timed out', 'timeout', 'unable to download', 'name or service', 'connection')):
        return 'network'
    return 'unknown'

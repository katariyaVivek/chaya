"""Every picture and video in an Instagram or X post or a Pinterest pin, found with gallery-dl.

yt-dlp only sees videos: it fails on a post of photos ("There is no video in this post") and keeps only the
videos of a carousel. When a post has pictures, gallery-dl lists all of it, in the post's order.
"""
import os
import re
import threading
from urllib.parse import urljoin, urlparse

from gallery_dl import config as gdl_config
from gallery_dl import exception as gdl_exception
from gallery_dl import extractor as gdl_extractor
from gallery_dl.extractor.message import Message
from requests.adapters import HTTPAdapter

from . import search as s

# gallery-dl keeps its settings in one global place, including which sign-in to use. Only one lookup may use it
# at a time, or a post looked up while an account is being listed could reset the listing's settings or borrow
# its sign-in.
LOCK = threading.Lock()


class _PublicRequestsAdapter(HTTPAdapter):
    """Fresh HTTPAdapter preserving gallery-dl's TLS/source settings while pinning direct connections to public IPs."""

    def __init__(self, ssl_context=None, source_address=None):
        self.ssl_context = ssl_context
        self.source_address = source_address
        super().__init__()

    def init_poolmanager(self, *args, **kwargs):
        if self.ssl_context is not None:
            kwargs['ssl_context'] = self.ssl_context
        if self.source_address is not None:
            kwargs['source_address'] = self.source_address
        super().init_poolmanager(*args, **kwargs)
        self.poolmanager.pool_classes_by_scheme = {'http': s._PublicHTTPPool, 'https': s._PublicHTTPSPool}

    def proxy_manager_for(self, *args, **kwargs):
        if self.ssl_context is not None:
            kwargs['ssl_context'] = self.ssl_context
        if self.source_address is not None:
            kwargs['source_address'] = self.source_address
        return super().proxy_manager_for(*args, **kwargs)


def _pin_public_session(session):
    if session is None or not hasattr(session, 'mount') or not hasattr(session, 'adapters'):
        return
    session.trust_env = False
    for prefix in ('http://', 'https://'):
        existing = session.adapters.get(prefix)
        adapter = _PublicRequestsAdapter(
            ssl_context=getattr(existing, 'ssl_context', None),
            source_address=getattr(existing, 'source_address', None),
        )
        session.mount(prefix, adapter)


def _pin_public(extractor):
    if getattr(extractor, 'session', None) is not None:
        _pin_public_session(extractor.session)
    init_session = getattr(extractor, '_init_session', None)
    if callable(init_session):
        def _public_init_session(*args, **kwargs):
            result = init_session(*args, **kwargs)
            _pin_public_session(getattr(extractor, 'session', None))
            return result

        extractor._init_session = _public_init_session


# gallery-dl's names for the sites whose posts can hold pictures.
POST_SITES = ('instagram', 'twitter', 'pinterest')

# pinterest.com and its country sites (pinterest.co.uk, de.pinterest.com...), excluding pin.it short links.
_PINTEREST_DOMAIN = re.compile(r'(?:[a-z0-9-]+\.)*pinterest\.(?:com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})')

_INSTAGRAM_HOSTS = ('instagram.com', 'www.instagram.com', 'm.instagram.com')
_INSTAGRAM_MEDIA_KINDS = ('p', 'reel', 'reels', 'tv')
_INSTAGRAM_SHARE_HEADERS = {
    'Sec-Fetch-Dest': 'empty',
    'Sec-Fetch-Mode': 'navigate',
    'Sec-Fetch-Site': 'same-origin',
}

_VIDEO_EXTENSIONS = ('mp4', 'mov', 'm4v', 'webm')
# A Pinterest story pin can carry background music; the pictures and videos are what is saved.
_AUDIO_EXTENSIONS = ('mp3', 'm4a', 'aac', 'ogg', 'opus', 'wav')


def items_of(url, cache_dir, cookie_file=None, find=None, public=False):
    """Returns (meta, items) for the post at [url], or None when gallery-dl has nothing for the link.

    [meta] is gallery-dl's description of the post (caption, author); each item is a dict the app reads
    (url, kind, ext, width, height, http_headers). [find] stands in for gallery-dl's lookup in tests.
    When [public] is true, outbound HTTP(S) connections are pinned to public IP addresses.
    """
    from .extract import canonicalize_url

    url = canonicalize_url(url)
    with LOCK:
        _configure(cache_dir, cookie_file)
        return _list(url, find or gdl_extractor.find, hops=1, public=public)


def resolve_pin(url, cache_dir, cookie_file=None, find=None, public=False):
    """Expands a pin.it short link to its verified Pinterest /pin/ URL, or None when it leads elsewhere.

    [find] stands in for gallery-dl's lookup in tests.
    """
    with LOCK:
        _configure(cache_dir, cookie_file)
        extractor = (find or gdl_extractor.find)(url)
        if extractor is None or extractor.category != 'pinterest':
            return None
        if public:
            _pin_public(extractor)
        for message in extractor:
            if message[0] == Message.Queue:
                return message[1] if _is_pin(message[1]) else None
        return None


def resolve_instagram_share(url, cache_dir, cookie_file=None, find=None, public=False):
    """Expands an Instagram /share/ link to its verified canonical media URL, or None when it leads elsewhere.

    Raises gallery_dl.exception.AuthRequired when Instagram redirects to a login or challenge page.
    [find] stands in for gallery-dl's lookup in tests.
    """
    from .extract import canonicalize_url

    url = canonicalize_url(url)
    if not _is_instagram_share(url):
        return None
    with LOCK:
        _configure(cache_dir, cookie_file)
        extractor = (find or gdl_extractor.find)(url)
        if extractor is None or extractor.category != 'instagram' or not callable(getattr(extractor, 'request_location', None)):
            return None
        if public:
            _pin_public(extractor)
        initialize = getattr(extractor, 'initialize', None)
        if callable(initialize):
            initialize()
        current = url
        for _ in range(3):
            location = extractor.request_location(current, headers=_INSTAGRAM_SHARE_HEADERS)
            if not location:
                return None
            target = urljoin(current, location)
            if _is_instagram_login(target):
                raise gdl_exception.AuthRequired('cookies', 'Instagram requires login to open this share link')
            if _is_instagram_media(target):
                return canonicalize_url(target)
            if not _is_instagram_share(target):
                return None
            current = canonicalize_url(target)
        return None


_X_HOSTS = ('x.com', 'twitter.com')


def _list(url, find, hops, public=False):
    extractor = find(url)
    if extractor is None or (extractor.category not in POST_SITES and not (hops and extractor.category == 'tco')):
        return None
    if public:
        _pin_public(extractor)
    if extractor.category == 'pinterest':
        _prefer_plain_videos(extractor)

    meta, items = None, []
    for message in extractor:
        if message[0] == Message.Queue and hops and not items and _can_follow(extractor.category, message[1]):
            # A pin.it or t.co short link stands for the post it leads to; other targets are ignored.
            return _list(message[1], find, hops - 1, public=public)
        if message[0] != Message.Url or extractor.category == 'tco':
            continue
        file_url = plain_address(message[1], message[2])
        item = _item(file_url, message[2]) if file_url else None
        if item:
            if meta is None:
                meta = dict(message[2])
                if not meta.get('category'):
                    meta['category'] = extractor.category
            items.append(item)
    return (meta or {}), items


def _can_follow(category, url):
    if category == 'pinterest':
        return _is_pin(url)
    if category == 'tco':
        return _is_x_status(url)
    return False


def _is_pin(url):
    if not isinstance(url, str):
        return False
    parsed = urlparse(url)
    return (parsed.scheme.lower() in ('http', 'https')
            and bool(_PINTEREST_DOMAIN.fullmatch((parsed.hostname or '').lower()))
            and '/pin/' in parsed.path)


def _is_x_status(url):
    if not isinstance(url, str):
        return False
    parsed = urlparse(url)
    host = (parsed.hostname or '').lower()
    return (parsed.scheme.lower() in ('http', 'https')
            and any(host == site or host.endswith('.' + site) for site in _X_HOSTS)
            and '/status/' in parsed.path)


def _instagram_parts(url):
    if not isinstance(url, str):
        return None
    parsed = urlparse(url)
    if parsed.scheme.lower() not in ('http', 'https'):
        return None
    if (parsed.hostname or '').lower() not in _INSTAGRAM_HOSTS:
        return None
    return [part for part in parsed.path.split('/') if part]


def _is_instagram_share(url):
    parts = _instagram_parts(url)
    if not parts or parts[0] != 'share':
        return False
    if len(parts) == 2:
        return parts[1] not in _INSTAGRAM_MEDIA_KINDS
    return len(parts) >= 3 and parts[1] in _INSTAGRAM_MEDIA_KINDS


def _is_instagram_media(url):
    parts = _instagram_parts(url)
    if not parts:
        return False
    if len(parts) >= 2 and parts[0] in _INSTAGRAM_MEDIA_KINDS:
        return not (parts[0] in ('reel', 'reels') and parts[1] == 'audio')
    if len(parts) >= 3 and parts[0] != 'share' and parts[1] in _INSTAGRAM_MEDIA_KINDS:
        return not (parts[1] in ('reel', 'reels') and parts[2] == 'audio')
    if len(parts) >= 3 and parts[0] == 'stories':
        return parts[2].isdigit()
    return False


def _is_instagram_login(url):
    parts = _instagram_parts(url)
    if not parts:
        return False
    head = parts[0].lower()
    if head == 'challenge':
        return True
    return len(parts) >= 2 and head == 'accounts' and parts[1].lower() == 'login'


def _prefer_plain_videos(extractor):
    """gallery-dl takes a Pinterest video's HLS stream, which it would hand to yt-dlp to join, and offers a plain MP4
    only when the pin has a 720p one, which story pins rarely do. The pin's largest MP4 is taken instead."""
    choose = getattr(extractor, '_extract_video', None)
    if choose is None:
        return

    def largest_mp4(video):
        files = [f for f in (video.get('video_list') or {}).values()
                 if isinstance(f, dict) and urlparse(f.get('url') or '').path.endswith('.mp4')]
        return dict(_largest(files)) if files else choose(video)

    extractor._extract_video = largest_mp4


def instagram_post(product):
    """(meta, items) for an Instagram post as yt-dlp read it without a sign-in, pictures included.

    [product] is the post's media record (Instagram's own JSON, which yt-dlp reads and then keeps only the videos
    of). A carousel lists its pieces in "carousel_media"; a single picture or video is the record itself. [meta] has
    the keys `describe` reads.
    """
    if not isinstance(product, dict):
        return {}, []
    pieces = [piece for piece in product.get('carousel_media') or [] if isinstance(piece, dict)] or [product]
    items = [item for item in (_instagram_item(piece) for piece in pieces) if item]
    user = product.get('user') if isinstance(product.get('user'), dict) else {}
    caption = product.get('caption') if isinstance(product.get('caption'), dict) else {}
    code = product.get('code')
    meta = {
        'category': 'instagram',
        'description': caption.get('text') or '',
        'username': user.get('username'),
        'post_shortcode': code,
        'post_url': f'https://www.instagram.com/p/{code}/' if code else None,
    }
    return meta, items


def _instagram_item(piece):
    videos = [v for v in piece.get('video_versions') or [] if isinstance(v, dict) and v.get('url')]
    if videos:
        best, kind, ext = _largest(videos), 'video', 'mp4'
    else:
        images = (piece.get('image_versions2') or {}).get('candidates') or []
        images = [i for i in images if isinstance(i, dict) and i.get('url')]
        if not images:
            return None
        best, kind = _largest(images), 'image'
        ext = _extension_of(best['url']) or 'jpg'
    return {
        'url': best['url'],
        'kind': kind,
        'ext': ext,
        'width': best.get('width') or None,
        'height': best.get('height') or None,
        'http_headers': {'Referer': 'https://www.instagram.com/'},
    }


def _largest(versions):
    return max(versions, key=lambda v: (v.get('width') or 0) * (v.get('height') or 0))


def _extension_of(url):
    name = urlparse(url).path.rsplit('/', 1)[-1]
    ext = name.rsplit('.', 1)[-1].lower() if '.' in name else ''
    return ext if ext in ('jpg', 'jpeg', 'png', 'webp', 'heic') else None


def plain_address(file_url, info):
    """[file_url], or for a video gallery-dl would hand to yt-dlp ("ytdl:..."), its plain fallback address."""
    if not file_url.startswith('ytdl:'):
        return file_url
    return next((u for u in info.get('_fallback') or () if not u.startswith('ytdl:')), None)


def describe(meta, items):
    """The fields the app shows for a post: a title from its caption, its author, and a poster."""
    author = _author(meta)
    post_id = str(meta.get('post_shortcode') or meta.get('tweet_id') or meta.get('post_id') or _pin_id(meta) or '')
    return {
        'id': post_id or None,
        'title': _caption(meta) or (f'Post by {author}' if author else 'Post'),
        'uploader': author,
        'thumbnail': next((item['url'] for item in items if item['kind'] == 'image'), None),
        'webpage_url': meta.get('post_url') or (f'https://www.pinterest.com/pin/{post_id}/' if _pin_id(meta) else None),
        'extractor_key': {'instagram': 'Instagram', 'twitter': 'Twitter', 'pinterest': 'Pinterest'}.get(
            meta.get('category')),
    }


def _pin_id(meta):
    return meta.get('id') if meta.get('category') == 'pinterest' else None


def _item(url, info):
    """The app's item for one file, or None for what is not a picture or video (a story pin's text or music)."""
    ext = (info.get('extension') or 'jpg').lower()
    if not url.startswith(('https://', 'http://')) or ext in _AUDIO_EXTENSIONS:
        return None
    return {
        'url': url,
        'kind': 'video' if ext in _VIDEO_EXTENSIONS else 'image',
        'ext': ext,
        'width': info.get('width') or None,
        'height': info.get('height') or None,
        'http_headers': dict(info.get('_http_headers') or {}),
    }


def _caption(meta):
    # On X a file's "description" is the picture's alt text, so the tweet's own text comes first. A pin has a title
    # of its own, often empty, and then a description.
    pin_title = (meta.get('title') or meta.get('grid_title')) if meta.get('category') == 'pinterest' else None
    text = (pin_title or meta.get('content') or meta.get('description') or '').strip()
    first = text.splitlines()[0].strip() if text else ''
    return (first[:79].rstrip() + '…') if len(first) > 80 else (first or None)


def _author(meta):
    author = meta.get('author') if isinstance(meta.get('author'), dict) else {}
    # A pin is credited to whoever made it, else to whoever saved it.
    pinner = next((meta[key] for key in ('native_creator', 'pinner') if isinstance(meta.get(key), dict)), {})
    return meta.get('username') or author.get('name') or pinner.get('username') or None


def _configure(cache_dir, cookie_file):
    gdl_config.clear()
    gdl_config.set(('extractor',), 'timeout', 20)
    gdl_config.set(('extractor',), 'retries', 2)
    # Abort HTTP 429 immediately rather than sleeping inside posts.LOCK or past the lookup timeout.
    gdl_config.set(('extractor',), 'sleep-429', 0)
    gdl_config.set(('extractor', 'twitter'), 'ratelimit', 'abort')
    # Plain MP4 addresses rather than DASH manifests, which gallery-dl would need yt-dlp to join.
    gdl_config.set(('extractor', 'instagram'), 'videos', 'merged')
    gdl_config.set(('cache',), 'file', os.path.join(cache_dir, 'gallery-dl.sqlite3'))
    if cookie_file:
        gdl_config.set(('extractor',), 'cookies', cookie_file)

"""What an ordinary web page has to save: the video or sound it plays, else the pictures and files it links to.

For a page of a site yt-dlp has no reader for, when the person asks to save it without opening it (a result of *Find
files*). yt-dlp reads what most players leave in a page, and the players of other sites placed in it. What only a script
finds is not found: Chaya's browser, where the page runs, sees that.

Anyone can write a page, so everything asked for on its account goes to the internet only, never to the person's own
network, and without cookies.
"""
from urllib.parse import urlsplit

import yt_dlp
from yt_dlp.networking import _requests
from yt_dlp.utils import DownloadError

from . import own_sites
from . import search as s

MOST_ITEMS = 60


class Nothing(Exception):
    """The page has nothing Chaya can save."""


class _PublicRH(_requests.RequestsRH):
    """yt-dlp's requests, redirects included, over connections to the internet alone (`search._PublicOnly`)."""

    RH_KEY = 'ChayaPublic'

    def __init__(self, *args, **kwargs):
        kwargs['proxies'] = {}
        super().__init__(*args, **kwargs)

    def _get_proxies(self, request):
        return {}

    def _create_instance(self, *args, **kwargs):
        session = super()._create_instance(*args, **kwargs)
        session.trust_env = False
        for adapter in session.adapters.values():
            adapter.poolmanager.pool_classes_by_scheme = {'http': s._PublicHTTPPool, 'https': s._PublicHTTPSPool}
        return session


def reader(options):
    """A yt-dlp that asks only servers on the internet."""
    ydl = yt_dlp.YoutubeDL(options)
    if hasattr(ydl, 'build_request_director'):
        ydl.__dict__['_request_director'] = ydl.build_request_director([_PublicRH])
    return ydl


def media_on(url, options, shape):
    """What the page at [url] has (`_read`), without what lies on the person's own network: the app fetches and shows
    each address it is given, a stream's pieces and the subtitles among them."""
    return public_media(_read(url, options, shape))


def public_media(media):
    """[media] without what lies on the person's own network or outside http(s): the app fetches and shows each
    address it is given, a stream's pieces and the subtitles among them. Raises `Nothing` when nothing public remains."""
    listed = 'items' if media.get('items') else 'formats'
    media.setdefault(listed, [])
    fetched = [one for name in (listed, 'subtitles') for one in media.get(name) or []]
    public = _on_the_internet([address for one in fetched for address in _addresses_of(one)] + [media.get('thumbnail')])
    for name in (listed, 'subtitles'):
        if media.get(name):
            media[name] = [one for one in media[name] if public.issuperset(_addresses_of(one))]
    if not media[listed]:
        raise Nothing('Nothing on the internet')
    if media.get('thumbnail') not in public:
        media['thumbnail'] = None
    return media


def _addresses_of(one):
    return [one.get('url'), *(one.get('fragments') or [])]


def _http_host(address):
    if not isinstance(address, str) or not address:
        return None
    try:
        parts = urlsplit(address)
    except ValueError:
        return None
    if parts.scheme not in ('http', 'https') or not parts.hostname:
        return None
    return parts.hostname


def _on_the_internet(addresses):
    """Those of [addresses] that are http(s) URLs on the internet, each server looked up once."""
    candidates = []
    servers = {}
    for address in addresses:
        host = _http_host(address)
        if host:
            candidates.append((address, host))
            servers.setdefault(host, address)
    public = {host for host, address in servers.items() if s._is_public(address)}
    return {address for address, host in candidates if host in public}


def _read(url, options, shape):
    """What the page at [url] has: a video or a sound as [shape] (`extract._shape`) has it, or its several files as a
    post's items. Raises `Nothing` when there is none."""
    try:
        with reader(options) as ydl:
            info = ydl.sanitize_info(ydl.extract_info(url, download=False))
    except DownloadError as error:
        if 'unsupported url' not in str(error).lower():
            raise
        return _linked(url)
    entries = [entry for entry in info.get('entries') or [] if entry] if info.get('_type') == 'playlist' else [info]
    if not entries:
        return _linked(url)
    title = info.get('title') or entries[0].get('title')
    files = [file for file in map(_plain_file, entries) if file]
    if len(files) > 1:
        # A stream among them cannot be one of a post's files, and is there when the page is opened
        return _post(url, title, files, info.get('thumbnail') or entries[0].get('thumbnail'))
    shaped = shape(entries[0])
    if len(entries) == 1:
        # yt-dlp numbers a page's videos in their names, an only one too
        shaped['title'] = (title or '').removesuffix(' (1)') or None
    return {**shaped, 'webpage_url': url}


def _plain_file(entry):
    """The best file of [entry] at one address, with picture and sound or a sound alone, as a post's item; None without
    one."""
    formats = entry.get('formats') or ([entry] if entry.get('url') else [])
    whole = [f for f in formats if f.get('url') and (f.get('protocol') or 'https') in ('http', 'https')
             and f.get('acodec') != 'none' and s._KIND_OF.get(f.get('ext') or '') in ('video', 'audio')]
    kind = 'video' if any(f.get('vcodec') != 'none' and s._KIND_OF[f['ext']] == 'video' for f in whole) else 'audio'
    whole = [f for f in whole if kind == 'audio' or (f.get('vcodec') != 'none' and s._KIND_OF[f['ext']] == 'video')]
    if not whole:
        return None
    best = whole[-1]  # yt-dlp lists the best last
    return {'url': best['url'], 'kind': kind, 'ext': best['ext'], 'width': best.get('width'), 'height': best.get('height'),
            'http_headers': best.get('http_headers') or {}}


def _linked(url):
    """The files the page itself links to or shows, read as the person's own sites are."""
    page = own_sites._fetch(url)
    if page is None or 'html' not in page.mime:
        raise Nothing('Not a page')
    parsed = own_sites._parsed(page)
    itself = parsed.entry() or {}
    title = itself.get('name') or urlsplit(page.url).hostname
    found, _ = own_sites._found_on(parsed, page.url)
    public = _on_the_internet([address for address, entry in found.items() if entry['what'] == 'file'])
    files = {kind: [(address, entry) for address, entry in found.items() if address in public and entry['kind'] == kind]
             for kind in ('video', 'audio', 'picture')}
    headers = {**s._HEADERS, 'Referer': page.url}
    headers.pop('Accept-Encoding')
    if len(files['video'] + files['audio']) == 1:
        address, entry = (files['video'] or files['audio'])[0]
        sound = not files['video']
        return {
            'id': None, 'title': title, 'webpage_url': url, 'thumbnail': itself.get('picture') or entry.get('picture'),
            'formats': [{'url': address, 'ext': s._extension(urlsplit(address).path), 'protocol': 'https', 'format_id': None,
                         'vcodec': 'none' if sound else None, 'http_headers': headers}]}
    items = [{'url': address, 'kind': 'image' if kind == 'picture' else kind, 'ext': s._extension(urlsplit(address).path),
              'width': None, 'height': None, 'http_headers': headers}
             for kind in ('video', 'audio', 'picture') for address, _ in files[kind]]
    if not items and itself.get('picture') and itself['kind'] != 'video':
        # A photo's page names it for whoever shares the page; a video's names only its poster
        extension = s._extension(urlsplit(itself['picture']).path)
        items = [{'url': itself['picture'], 'kind': 'image', 'ext': extension if s._KIND_OF.get(extension) == 'picture' else 'jpg',
                  'width': None, 'height': None, 'http_headers': headers}]
    if not items:
        raise Nothing('Nothing to save on the page')
    return _post(url, title, items, itself.get('picture'))


def _post(url, title, items, picture):
    return {
        'id': None, 'title': title or 'Page', 'webpage_url': url, 'extractor_key': 'Generic', 'items': items[:MOST_ITEMS],
        'thumbnail': picture or next((item['url'] for item in items if item['kind'] == 'image'), None)}

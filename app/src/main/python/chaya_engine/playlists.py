"""Flat listing of YouTube playlists and channels with yt-dlp, signed out.

Called from Kotlin (`PlatformEngine`) through Chaquopy or from Windows via `chaya_engine/cli.py`. Entries are
written to "<out_path>.partial" as JSONL as they arrive so callers can show progress and stop early by creating
`stop_path`; the partial file is renamed to `out_path` only when the listing finishes completely.
"""
import json
import os
import re
from urllib.parse import urlsplit, urlunsplit

from . import extract, page_media, plugins

_BARE_CHANNEL = re.compile(r'^/(?:@[^/]+|(?:channel|c|user)/[^/]+)$')
_MOST_REDIRECTS = 5
_ALLOWED_EXTRACTORS = ('youtube:tab', 'youtube:playlist', 'youtubeytbe', 'youtube')
_ALLOWED_REDIRECT_IES = frozenset(('YoutubeTab', 'YoutubePlaylist', 'YoutubeYtBe'))
_SKIPPED_LIVE_STATUSES = frozenset(('is_live', 'is_upcoming', 'post_live'))
_SKIPPED_TITLES = frozenset(('[private video]', '[deleted video]', '[unavailable video]'))
_SKIPPED_AVAILABILITIES = frozenset(('private', 'needs_auth', 'subscriber_only', 'premium_only'))


def is_youtube_url(url):
    """Whether [url] is an http(s) address on youtube.com (including subdomains) or youtu.be."""
    if not isinstance(url, str):
        return False
    try:
        parts = urlsplit(url.strip())
    except ValueError:
        return False
    if parts.scheme.lower() not in ('http', 'https'):
        return False
    host = (parts.hostname or '').lower()
    return host == 'youtube.com' or host.endswith('.youtube.com') or host == 'youtu.be'


def _scrub_url(url):
    """Strips embedded credentials, query strings, and fragments from [url] for error messages."""
    try:
        parts = urlsplit(url)
    except ValueError:
        return ''
    if not parts.scheme or not parts.netloc:
        return ''
    host = parts.netloc.rsplit('@', 1)[-1]
    return urlunsplit((parts.scheme, host, parts.path, '', ''))


def normalize_url(url):
    """Sends a bare YouTube channel address to its /videos page, matching `own_sites.py`."""
    cleaned = url.strip()
    parts = urlsplit(cleaned)
    host = (parts.hostname or '').lower()
    if host == 'youtube.com' or host.endswith('.youtube.com'):
        path = parts.path.rstrip('/')
        if _BARE_CHANNEL.match(path):
            return urlunsplit((parts.scheme, parts.netloc, path + '/videos', parts.query, parts.fragment))
    return cleaned


def list_playlist(url, cache_dir, out_path, stop_path, ydl_factory=None):
    """Lists a YouTube playlist or channel flat into [out_path]; returns a JSON summary.

    Runs signed out with `noplaylist=False`, never extracting individual video formats (see [_open]).
    Each line of [out_path] is one JSON object with `id`, `title`, `duration`, `thumbnail`, and `url` (the watch
    address). Live, upcoming, private, deleted, unavailable, and nested tab entries are skipped. Creating
    [stop_path] halts iteration and leaves no finished [out_path]. Failures use `extract._error`.
    """
    if os.path.exists(stop_path):
        return json.dumps({'stopped': True, 'count': 0, 'skipped': 0, 'title': None})

    cleaned = (url or '').strip()
    if not is_youtube_url(cleaned):
        safe = _scrub_url(cleaned)
        detail = f'Unsupported URL: {safe}' if safe else 'Unsupported URL'
        return json.dumps(extract._error_of('unsupported', detail))

    target_url = normalize_url(cleaned)
    options = {
        'quiet': True,
        'no_warnings': True,
        'skip_download': True,
        'extract_flat': True,
        'noplaylist': False,
        'allowed_extractors': list(_ALLOWED_EXTRACTORS),
        'socket_timeout': 20,
        'retries': 2,
        'extractor_retries': 2,
        'cachedir': cache_dir or False,
        'color': 'no_color',
    }

    partial = out_path + '.partial'
    count = 0
    skipped = 0
    title = None
    try:
        with (ydl_factory or page_media.reader)(options) as ydl:
            info = _open(ydl, target_url)
            if os.path.exists(stop_path):
                return json.dumps({'stopped': True, 'count': 0, 'skipped': 0, 'title': None})
            if not isinstance(info, dict):
                return json.dumps(extract._error_of('unavailable', 'This playlist has no videos to list.'))
            raw_title = info.get('title') or info.get('channel') or info.get('uploader')
            title = raw_title.strip() if isinstance(raw_title, str) and raw_title.strip() else None
            entries = info.get('entries')
            if entries is None:
                return json.dumps(extract._error_of('unavailable', 'This playlist has no videos to list.'))
            with open(partial, 'w', encoding='utf-8') as out:
                for entry in entries:
                    if os.path.exists(stop_path):
                        return json.dumps({'stopped': True, 'count': count, 'skipped': skipped, 'title': title})
                    item = _shape_entry(entry)
                    if item is None:
                        skipped += 1
                        continue
                    out.write(json.dumps(item) + '\n')
                    out.flush()
                    count += 1
        os.replace(partial, out_path)
        return json.dumps({'count': count, 'skipped': skipped, 'title': title})
    except Exception as error:  # noqa: BLE001 - every failure becomes something the app can explain
        return json.dumps(extract._error(error))


def _open(ydl, url):
    """What yt-dlp reads at [url], its entries not read yet; None when it leads to no list.

    `process=False`, because yt-dlp otherwise reads a playlist to its end before it returns, and a channel of
    thousands of videos could neither show progress nor be stopped. It also leaves following an address that stands
    for another (youtu.be with `list=`) to us. A single video is not followed: that would look up its formats.
    """
    info = ydl.extract_info(url, download=False, process=False)
    for _ in range(_MOST_REDIRECTS):
        if not isinstance(info, dict) or info.get('_type') not in ('url', 'url_transparent'):
            return info
        next_url = info.get('url')
        ie_key = info.get('ie_key')
        if not is_youtube_url(next_url) or ie_key not in _ALLOWED_REDIRECT_IES:
            return None
        info = ydl.extract_info(next_url, download=False, ie_key=ie_key, process=False)
    return None


def _public_https(url):
    """[url] when it is an https:// address on a public host (without DNS per video); else None."""
    if not isinstance(url, str) or not url.startswith('https://'):
        return None
    try:
        return url if plugins._is_web(url) else None
    except ValueError:
        return None


def _shape_entry(entry):
    """Shapes one flat YouTube entry into {id, title, duration, thumbnail, url}, or None if skipped."""
    if not isinstance(entry, dict):
        return None
    if entry.get('ie_key') == 'YoutubeTab' or entry.get('_type') == 'playlist':
        return None
    if entry.get('is_live') is True or entry.get('live_status') in _SKIPPED_LIVE_STATUSES:
        return None
    if entry.get('availability') in _SKIPPED_AVAILABILITIES:
        return None
    video_id = entry.get('id')
    if not isinstance(video_id, str) or not video_id.strip():
        return None
    video_id = video_id.strip()
    title = entry.get('title')
    if not isinstance(title, str) or not title.strip() or title.strip().lower() in _SKIPPED_TITLES:
        return None
    duration = entry.get('duration')
    if not isinstance(duration, (int, float)) or isinstance(duration, bool) or duration < 0:
        duration = None
    return {
        'id': video_id,
        'title': title.strip(),
        'duration': duration,
        'thumbnail': _public_https(extract._best_thumbnail(entry)),
        'url': f'https://www.youtube.com/watch?v={video_id}',
    }

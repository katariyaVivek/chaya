"""Finds files on the internet by name, forgiving misspellings, from sources that are free and need no key.

Each source is asked on its own, so an app shows what one found while the others are still looking:

- `odcrawler`: ODCrawler's index of open directories (about 28 million files). Its crawler stopped in 2023, so every
  address is checked before it is offered.
- `archive`: the Internet Archive's items, opened to the files inside them.
- `eyedex`: Eyedex, a smaller index of open directories that is still crawled.
- `sites`: YouTube, and SoundCloud for sound, through yt-dlp's own search.
- `dailymotion`, `peertube`, `audius`, `nasa`, `fdroid` and `arxiv`: `catalogs`.
- `torrents`: `torrents`, as magnet links with their `seeds`, for the person's torrent app.
- `mine`: the sites the person listed themselves, read and remembered by `own_sites`.
- `known`: what is remembered of those sites already, at once and without asking them; `mine` is asked beside it.

`search` returns a JSON string: {"results": [...]} with the closest names first, or the newest when they are asked for,
or {"error": {"kind": ..., "detail": ...}} with a kind of "network", "rate_limited" or "unavailable". A result has
`name`, `url`, `kind`, `source`, `host`, `score` (0 to 100), and where known `size` (bytes), `mime`, `duration`
(seconds), `date` (seconds since 1970: published, or last changed), `thumbnail` (a picture's address, only over https),
`folder` (the page listing the file) and `title` (the Archive item or the video's channel). `link` is true for a page to
look up as a pasted link is, false for a file to download as it is; `page` is true for a link that is only a page to
read, with nothing known to look up.
"""
import html
import ipaddress
import json
import mimetypes
import re
import socket
import time
import unicodedata
from concurrent.futures import ThreadPoolExecutor, wait
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from functools import lru_cache
from urllib.parse import quote, quote_plus, unquote, urljoin, urlsplit

import requests
from requests.adapters import HTTPAdapter
from urllib3.connection import HTTPConnection, HTTPSConnection
from urllib3.connectionpool import HTTPConnectionPool, HTTPSConnectionPool
from urllib3.exceptions import HTTPError

CATALOGS = ('dailymotion', 'peertube', 'audius', 'nasa', 'fdroid', 'arxiv')
SOURCES = ('odcrawler', 'archive', 'eyedex', 'sites', *CATALOGS, 'torrents', 'mine', 'known')

ODCRAWLER = 'https://search.odcrawler.xyz/elastic/links/_search'
ARCHIVE = 'https://archive.org'
EYEDEX = 'https://www.eyedex.org/search/'
YOUTUBE_SEARCH = 'https://www.youtube.com/results'

EXTENSIONS = {
    'video': ('mp4', 'mkv', 'avi', 'webm', 'mov', 'm4v', 'wmv', 'flv', 'mpg', 'mpeg', 'ogv', '3gp', 'ts'),
    'audio': ('mp3', 'flac', 'm4a', 'ogg', 'opus', 'wav', 'aac', 'wma', 'aiff'),
    'picture': ('jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'tif', 'tiff', 'svg'),
    'document': ('pdf', 'epub', 'mobi', 'azw3', 'djvu', 'cbr', 'cbz', 'txt', 'doc', 'docx', 'odt', 'ppt', 'pptx',
                 'xls', 'xlsx', 'csv'),
    'archive': ('zip', 'rar', '7z', 'tar', 'gz', 'xz', 'bz2', 'tgz', 'iso', 'img', 'apk', 'exe', 'msi', 'dmg', 'deb'),
}
_KIND_OF = {extension: kind for kind, extensions in EXTENSIONS.items() for extension in extensions}
_ARCHIVE_MEDIA = {'video': 'movies', 'audio': '(audio OR etree)', 'picture': 'image', 'document': 'texts',
                  'archive': 'software'}
_EYEDEX_GROUP = {'video': 'video', 'audio': 'audio', 'picture': 'pictures', 'document': 'documents',
                 'archive': 'archives'}

MOST_RESULTS = 30
MOST_CHECKED = 48
MOST_ITEMS = 10
FILES_PER_ITEM = 3
LOWEST_SCORE = 60
_TIMEOUT = (6, 15)
_CHECK_TIMEOUT = (4, 5)
_MOST_BYTES = 8 * 1024 * 1024
# What is known shows at once: a picture whose server's address is not found by then comes with the full answer
_PATIENCE = 0.3
_HEADERS = {'User-Agent': 'Mozilla/5.0', 'Accept-Encoding': 'gzip, deflate'}


class _Refused(Exception):
    def __init__(self, status):
        super().__init__(f'HTTP {status}')
        self.status = status


def search(source, query, kind=None, cache_dir=None, newest=False, sites=(), box=None):
    """Asks [source] for files named like [query], only of [kind] (a key of `EXTENSIONS`) when one is given, the closest
    names first or the [newest]. [sites] are the person's own, for `mine` and `known`: addresses, or a string of one on each line;
    search plugins among them are run in [box] (`plugins`), and not at all without one."""
    if source not in SOURCES:
        raise ValueError(f'No such source: {source}')
    if kind and kind not in EXTENSIONS:
        raise ValueError(f'No such kind: {kind}')
    words = words_of(query)
    if not words:
        return json.dumps({'results': []})
    try:
        if source == 'odcrawler':
            found = _odcrawler(words, kind)
        elif source == 'archive':
            found = _archive(words, kind, newest)
        elif source == 'eyedex':
            found = _eyedex(words, kind)
        elif source == 'sites':
            found = _sites(query, kind, cache_dir, newest)
        elif source == 'torrents':
            from .torrents import torrents

            found = torrents(query, kind, cache_dir)
        elif source == 'mine':
            from . import own_sites

            found = own_sites.find(query, kind, cache_dir, newest, sites, box)
        elif source == 'known':
            from . import own_sites

            found = own_sites.known(query, kind, cache_dir, newest, sites)
        else:
            from . import catalogs

            found = getattr(catalogs, source)(query, kind, newest)
    except _Refused as refusal:
        return _failure('rate_limited' if refusal.status == 429 else 'unavailable', refusal)
    except (requests.ConnectionError, requests.Timeout) as error:
        return _failure('network', error)
    except (requests.RequestException, ValueError, KeyError, TypeError, AttributeError) as error:
        # The source answered, but not as it used to: a page in place of JSON, a field gone.
        return _failure('unavailable', error)
    found = [result for result in found if result['link'] or not _is_playlist(result)]
    found.sort(key=lambda result: order(result['score'], result['date'], newest))
    return json.dumps({'results': _with_public_pictures(found[:MOST_RESULTS], _PATIENCE if source == 'known' else None)})


def _with_public_pictures(found, patience=None):
    """[found] without the pictures on the person's own network: the apps load each picture as its result shows, and a
    page anyone wrote must not be able to make them call the person's router. Those not told within [patience] seconds
    are left out too."""
    servers = {}
    for result in found:
        if result['thumbnail']:
            servers.setdefault(urlsplit(result['thumbnail']).netloc, result['thumbnail'])
    pool = ThreadPoolExecutor(8)
    asked = {pool.submit(_is_public, picture): server for server, picture in servers.items()}
    told, _ = wait(asked, patience)
    pool.shutdown(wait=False, cancel_futures=True)
    public = {asked[answer] for answer in told if answer.result()}
    return [result if not result['thumbnail'] or urlsplit(result['thumbnail']).netloc in public
            else {**result, 'thumbnail': None} for result in found]


def order(points, date, newest):
    """What to sort by: the closest name first or, for the [newest], the latest date, those without one last."""
    return (-(date or 0), -points) if newest else (-points,)


def _failure(kind, error):
    return json.dumps({'error': {'kind': kind, 'detail': str(error)[:300]}})


# --- How close a name is to what was typed ---------------------------------------------------------------------------


_CAMEL = re.compile(r'(?<=[a-z])(?=[A-Z])')
_PLAIN = re.compile('[a-z0-9]+')


def words_of(text):
    """[text]'s words: lower case, without accents, split wherever a letter or digit ends, and at "camelCase"."""
    text = _CAMEL.sub(' ', text)
    if text.isascii():
        return _PLAIN.findall(text.lower())
    letters = []
    for c in unicodedata.normalize('NFKD', text.casefold()):
        if unicodedata.combining(c) >= 200:
            continue  # an accent; the marks below 200 (and vowel signs, 0) are part of a word in Hindi or Tamil
        letters.append(c if c.isalnum() or unicodedata.category(c).startswith('M') else ' ')
    return ''.join(letters).split()


def typos_allowed(word):
    """How many letters of [word] may be wrong; what Elasticsearch calls AUTO, so all sources forgive alike."""
    return 0 if len(word) < 3 or word.isdigit() else 1 if len(word) < 6 else 2


def typos_between(a, b, most):
    """Letters to change, add, drop or swap with the next to turn [a] into [b]; most + 1 when it takes more."""
    if abs(len(a) - len(b)) > most:
        return most + 1
    before, row = None, list(range(len(b) + 1))
    for i, letter in enumerate(a, 1):
        before_that, before, row = before, row, [i]
        for j, other in enumerate(b, 1):
            cost = min(before[j] + 1, row[j - 1] + 1, before[j - 1] + (letter != other))
            if i > 1 and j > 1 and letter == b[j - 2] and a[i - 2] == other:
                cost = min(cost, before_that[j - 2] + 1)
            row.append(cost)
        if min(row) > most:
            return most + 1
    return row[-1] if row[-1] <= most else most + 1


@lru_cache(maxsize=65536)
def likeness(word, other):
    if word == other:
        return 1.0
    if len(word) >= 3 and other.startswith(word):
        return 0.9
    most = typos_allowed(word)
    typos = typos_between(word, other, most) if most else 1
    return 1 - typos / len(word) if typos <= most else 0.0


def weights_of(words):
    """How much each word counts. A number is short but says which one ("apollo 11" is not "apollo 13"), so it weighs as
    a word does."""
    return [max(len(word), 4) if word.isdigit() else len(word) for word in words]


def score(words, name):
    """How well [name] answers [words], 0 to 100: every word counts by its length, however it is spelled there, and
    of two names holding them all, the one with the words together and little else comes first."""
    named = words_of(name)
    if not words or not named:
        return 0
    weights = weights_of(words)
    run_together = ''.join(words)
    if len(words) > 1 and len(run_together) >= 6 and any(run_together in word for word in named):
        matched, together = 1.0, True  # "BigBuckBunny" and "bigbuckbunny" for "big buck bunny"
    else:
        # Two words of the name may be typed as one: "newpipe" for "NewPipe", "linuxmint" for "Linux Mint"
        pairs = [(place, a + b) for place, (a, b) in enumerate(zip(named, named[1:])) if len(a + b) >= 5]
        parts = [*enumerate(named), *pairs]
        best = [max((likeness(word, other), -place) for place, other in parts) for word in words]
        matched = sum(like * weight for (like, _), weight in zip(best, weights)) / sum(weights)
        places = [-place for _, place in best]
        together = all(b - a == 1 for a, b in zip(places, places[1:]))
    focus = min(1.0, len(words) / len(named))
    return round(100 * matched * (0.85 + (0.08 if together else 0) + 0.07 * focus))


# --- Sources ---------------------------------------------------------------------------------------------------------


def _odcrawler_query(words, kind, size):
    text = ' '.join(words)
    # Up to three words must all be there; of more, three in four, so one word the file lacks does not hide it.
    fuzzy = {'query': text, 'fuzziness': 'AUTO', 'minimum_should_match': '3<75%'}
    ways = [{'match': {'filename': {**fuzzy, 'boost': 3}}}, {'match': {'url': fuzzy}}]
    if len(words) > 1:
        ways.append({'match': {'filename': {'query': ''.join(words), 'boost': 3}}})
    query = {'bool': {'must': [{'dis_max': {'queries': ways}}]}}
    if kind:
        # The index keeps extensions as they are written.
        spelled = [spelling for e in EXTENSIONS[kind] for spelling in (e, e.upper())]
        query['bool']['filter'] = [{'terms': {'extension': spelled}}]
    else:
        query['bool']['must_not'] = [{'terms': {'extension': ['html', 'htm', 'php', 'HTML']}}]
    return {'size': size, 'query': query, '_source': ['url', 'filename']}


def _ask_odcrawler(words, kind, size):
    answer = _fetch(ODCRAWLER, body=_odcrawler_query(words, kind, size))
    return [hit['_source']['url'] for hit in json.loads(answer)['hits']['hits']]


def _odcrawler(words, kind):
    return _still_there(_files(words, _ask_odcrawler(words, kind, 100), 'odcrawler'))


def _files(words, addresses, source):
    """The files at [addresses], closest names first, one for each name on a server. The folders count for less than the
    name, but they count: "Beethoven/Symphony 9/01.mp3" answers "beethoven symphony"."""
    found, seen = [], set()
    for address in addresses:
        parts = urlsplit(address)
        path = unquote(parts.path)
        name = path.rsplit('/', 1)[-1]
        if parts.scheme not in ('http', 'https') or not parts.hostname or not name:
            continue
        if (parts.hostname, name.casefold()) in seen:
            continue
        points = max(score(words, _without_extension(name)), round(0.85 * score(words, path)))
        if points < LOWEST_SCORE:
            continue
        seen.add((parts.hostname, name.casefold()))
        url = _escaped(address)
        found.append(_result(name, url, source, points, folder=urljoin(url, '.')))
    found.sort(key=lambda result: -result['score'])
    return found


def _archive(words, kind, newest):
    # Of many words, a year or number may be told only in an item's description; of one or two, it is what is asked for
    named = ' AND '.join(
        f'(title:({word}~{typos_allowed(word)}) OR identifier:({word}))' if typos_allowed(word)
        else f'({word})' if len(words) > 2 else f'(title:({word}) OR identifier:({word}))' for word in words)
    media = f'mediatype:{_ARCHIVE_MEDIA[kind]}' if kind else 'NOT mediatype:(collection OR account OR web)'
    # Lent books and items for members only are listed too, but their files are refused.
    query = f'({named}) AND {media} AND NOT access-restricted-item:true'
    answer = json.loads(_fetch(f'{ARCHIVE}/advancedsearch.php', params={
        'q': query, 'fl[]': ['identifier', 'title', 'publicdate'], 'sort[]': 'publicdate desc' if newest else 'downloads desc',
        'rows': 50, 'output': 'json'}))
    items = []
    for item in answer['response']['docs']:
        title = item.get('title') or item['identifier']
        title = ' '.join(title) if isinstance(title, list) else str(title)
        items.append((score(words, title), item['identifier'], title, date_of(item.get('publicdate'))))
    items = sorted((item for item in items if item[0] >= LOWEST_SCORE),
                   key=lambda item: order(item[0], item[3], newest))[:MOST_ITEMS]
    with ThreadPoolExecutor(5) as pool:
        listed = list(pool.map(lambda item: _files_of_item(words, kind, *item), items))
    if items and all(files is None for files in listed):
        raise requests.ConnectionError("None of the Archive's items could be opened")
    return [file for files in listed for file in files or []]


# What the Archive makes beside an item's files for its own pages: thumbnails, a book's scanned text, a second MP4.
_ARCHIVES_OWN = re.compile(r'\.thumbs/|_djvu\.txt$|\.ia\.mp4$|_thumb\.jpg$|(?:^|/)__ia_thumb\.jpg$')


def _files_of_item(words, kind, points, identifier, title, date):
    """The best few files in an Archive item; None when it could not be opened."""
    try:
        files = json.loads(_fetch(f'{ARCHIVE}/metadata/{quote(identifier)}/files')).get('result') or []
    except (requests.RequestException, _Refused, ValueError):
        return None
    chosen = []
    for file in files:
        name = file.get('name') or ''
        extension = _extension(name)
        if file.get('private') == 'true' or file.get('source') == 'metadata' or _ARCHIVES_OWN.search(name):
            continue
        if _KIND_OF.get(extension) != kind if kind else extension not in _KIND_OF:
            continue
        size = int(file['size']) if str(file.get('size', '')).isdigit() else None
        chosen.append((score(words, _without_extension(name)), file.get('source') == 'original', size or 0, name, size))
    # The file named most like it, then what was uploaded over what the Archive made of it, then the bigger.
    chosen.sort(key=lambda file: file[:3], reverse=True)
    page = f'{ARCHIVE}/details/{quote(identifier)}'
    return [_result(name.rsplit('/', 1)[-1], f'{ARCHIVE}/download/{quote(identifier)}/{quote(name)}', 'archive',
                    max(points, closeness), size=size, title=title, folder=page, date=date,
                    thumbnail=f'{ARCHIVE}/services/img/{quote(identifier)}')
            for closeness, _, _, name, size in chosen[:FILES_PER_ITEM]]


def _eyedex(words, kind):
    found = _ask_eyedex(words, kind)
    if not found:
        # Eyedex finds only what is spelled as its files are, so ask again as the names in the big index spell it.
        spelled = _spelled_as_found(words, kind)
        if spelled != words:
            found = _ask_eyedex(spelled, kind)
    return _still_there(_files(words, found, 'eyedex'))


_EYEDEX_CELL = re.compile(r"<td[^>]*>\s*(?:<nobr>\s*)?<a href='(https?://[^']+)'>")


def _ask_eyedex(words, kind):
    page = _fetch(EYEDEX, params={'q': ' '.join(words), 't': _EYEDEX_GROUP.get(kind, '')})
    if '<table' not in page:
        raise ValueError('Eyedex answered with a page without results')
    found = []
    for row in page.split('<tr>')[1:]:
        # The folder's address, then the file's.
        links = _EYEDEX_CELL.findall(row)
        if len(links) > 1 and _extension(links[1]):
            found.append(html.unescape(links[1]))
    return found


def _spelled_as_found(words, kind):
    try:
        names = [words_of(unquote(address)) for address in _ask_odcrawler(words, kind, 30)]
    except (requests.RequestException, _Refused, ValueError, KeyError, TypeError):
        return words
    spelled = []
    for word in words:
        counts = {}
        for name in names:
            for other in set(name):
                if typos_allowed(word) and typos_between(word, other, typos_allowed(word)) <= typos_allowed(word):
                    counts[other] = counts.get(other, 0) + 1
        spelled.append(word if word in counts or not counts else max(sorted(counts), key=counts.get))
    return spelled


def _sites(query, kind, cache_dir, newest):
    if kind not in (None, 'video', 'audio'):
        return []
    most = 20 if kind == 'video' or newest else 15 if kind is None else 10
    if newest:
        # YouTube sorts by date no longer, but still shows only this month's videos, or, when they are few, this year's
        searches = [f'{YOUTUBE_SEARCH}?search_query={quote_plus(query)}&sp={within}' for within in ('EgQIBBAB', 'EgQIBRAB')]
    else:
        searches = [f'ytsearch{most}:{query}']
    found, failure = [], None
    with _ytdlp(cache_dir, playlistend=most) as ydl:
        for address in searches:
            if len(found) < 5:
                videos, wrong = _entries(ydl, address, query, 'video')
                known = {video['url'] for video in found}
                found += [video for video in videos if video['url'] not in known]
                failure = failure or wrong
        if kind == 'audio':
            sounds, wrong = _entries(ydl, f'scsearch10:{query}', query, 'audio')
            found += sounds
            failure = failure or wrong
    if not found and failure:
        raise requests.ConnectionError(str(failure))
    # By date, what the site thought least like the words would come among the first
    return [video for video in found if video['score'] >= LOWEST_SCORE] if newest else found


def _ytdlp(cache_dir, **more):
    from . import page_media

    return page_media.reader({
        'quiet': True, 'no_warnings': True, 'skip_download': True, 'extract_flat': True, 'socket_timeout': 15, 'retries': 1,
        'extractor_retries': 1, 'cachedir': cache_dir or False, 'color': 'no_color',
        # "3 weeks ago", as YouTube's lists have it, made a date
        'extractor_args': {'youtubetab': {'approximate_date': ['']}}, **more})


def _entries(ydl, address, query, kind, source='sites'):
    """The videos or sounds yt-dlp lists at [address], a site's answer to [query]; and what went wrong, if it did."""
    from yt_dlp.utils import YoutubeDLError

    words, found = words_of(query), []
    try:
        answer = ydl.extract_info(address, download=False)
        entries = list(answer.get('entries') or ([answer] if answer.get('title') and 'entries' not in answer else []))
    except (YoutubeDLError, ValueError, LookupError, TypeError, AttributeError) as error:
        return [], error  # an extractor whose site has changed fails in its own way
    for place, entry in enumerate(entry for entry in entries if entry):
        url = entry.get('webpage_url') or entry.get('url')
        if not url or not entry.get('title') or entry.get('live_status') in ('is_live', 'is_upcoming') \
                or entry.get('ie_key') == 'YoutubeTab':
            continue
        # The site already read the words its own way (it knows a film by its actors), so its order counts too.
        points = max(score(words, entry['title']), 80 - 2 * place)
        pictures = entry.get('thumbnails') or []
        found.append(_result(
            entry['title'], url, source, points, link=True, kind=kind, duration=entry.get('duration'),
            title=entry.get('channel') or entry.get('uploader'), date=date_of(entry.get('timestamp')),
            thumbnail=pictures[-1].get('url') if pictures else entry.get('thumbnail')))
    return found, None


# --- Is it still there -----------------------------------------------------------------------------------------------


def _still_there(found):
    """Those of [found] whose server still has the file, with the size and type it says. One file of each server is
    asked for first: a server that is gone is waited for once, not once for every file it had."""
    found = found[:MOST_CHECKED]
    first, rest, servers = [], [], set()
    for result in found:
        (rest if result['host'] in servers else first).append(result)
        servers.add(result['host'])
    if not found:
        return []
    with ThreadPoolExecutor(16) as pool:
        answers = list(pool.map(_check, first))
        gone = {result['host'] for result, answer in zip(first, answers) if answer is None}
        rest = [result for result in rest if result['host'] not in gone]
        answers += pool.map(_check, rest)
    return [result for result, answer in zip(first + rest, answers) if answer]


def _check(result):
    """Asks for a file's first byte. True when it is there; False when it is not; None when its server is silent."""
    try:
        with _public_session() as session:
            answer = _get_public(session, result['url'], {'Range': 'bytes=0-0', 'Accept-Encoding': 'identity'}, _CHECK_TIMEOUT)
            if answer is None:
                return False
            with answer:
                if answer.status_code not in (200, 206):
                    return False
                mime = answer.headers.get('Content-Type', '').split(';')[0].strip().lower()
                if mime in ('text/html', 'application/xhtml+xml'):
                    return False  # a "not found" or sign-in page in the file's place
                length = answer.headers.get('Content-Range', '').rpartition('/')[2] if answer.status_code == 206 \
                    else answer.headers.get('Content-Length', '')
                if length == '0':
                    return False
                result['size'] = int(length) if length.isdigit() else result['size']
                result['date'] = result['date'] or date_of(answer.headers.get('Last-Modified'))
                if mime and mime not in ('application/octet-stream', 'binary/octet-stream'):
                    result['mime'] = mime
                if _is_small_picture(result):
                    result['thumbnail'] = result['url']
                return True
    except (requests.ConnectionError, requests.Timeout):
        return None
    except (requests.RequestException, ValueError):
        return False


def _is_small_picture(result):
    """Whether a file can stand for itself in a list: every phone and window draws it, and it costs little to fetch."""
    return not result['thumbnail'] and result['url'].startswith('https://') \
        and _extension(result['name']) in ('jpg', 'jpeg', 'png', 'gif', 'webp') and 0 < (result['size'] or 0) <= 2_000_000


def _get_public(session, url, headers, timeout):
    """The answer at [url], to be closed by whoever asked, following up to three redirects; None when one of them leads
    off the internet or they never end."""
    for _ in range(4):
        if not _is_public(url):
            return None
        answer = session.get(url, headers={**_HEADERS, **headers}, timeout=timeout, stream=True, allow_redirects=False)
        if not answer.is_redirect:
            return answer
        url = urljoin(url, answer.headers['Location'])
        answer.close()
    return None


def _is_public(url):
    """Whether [url] is on the internet, not on this device or its network: an index anyone can add to must not be able
    to make Chaya call the person's router."""
    try:
        parts = urlsplit(url)
    except ValueError:
        return False
    if parts.scheme not in ('http', 'https') or not parts.hostname:
        return False
    try:
        addresses = _addresses(parts.hostname)
        return bool(addresses) and all(_on_the_internet(address) for address in addresses)
    except (OSError, UnicodeError, ValueError):
        return False


def _on_the_internet(address):
    return address.is_global


def _addresses(host):
    host = host.strip('[]')
    try:
        return [ipaddress.ip_address(host)]
    except ValueError:
        found = socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)
        return list(dict.fromkeys(ipaddress.ip_address(info[4][0].split('%')[0]) for info in found))


class _PublicOnly:
    """A connection to the very addresses that were found to be on the internet. A name looked up once to be judged and
    again to connect could answer differently the second time, and lead onto the person's network."""

    def _new_conn(self):
        name = self.host
        addresses = _addresses(name)
        if not addresses or not all(_on_the_internet(address) for address in addresses):
            raise OSError(f'{name} is not on the internet')
        for address in addresses:
            # The name itself is put back for the request and for TLS, which come after
            self.host = str(address)
            try:
                return super()._new_conn()
            except HTTPError:
                if address == addresses[-1]:
                    raise
            finally:
                self.host = name


class _PublicHTTPConnection(_PublicOnly, HTTPConnection):
    pass


class _PublicHTTPSConnection(_PublicOnly, HTTPSConnection):
    pass


class _PublicHTTPPool(HTTPConnectionPool):
    ConnectionCls = _PublicHTTPConnection


class _PublicHTTPSPool(HTTPSConnectionPool):
    ConnectionCls = _PublicHTTPSConnection


class _PublicAdapter(HTTPAdapter):
    """Only for direct connections: through a proxy, it is the proxy that looks the name up."""

    def init_poolmanager(self, *args, **kwargs):
        super().init_poolmanager(*args, **kwargs)
        self.poolmanager.pool_classes_by_scheme = {'http': _PublicHTTPPool, 'https': _PublicHTTPSPool}


def _public_session():
    session = requests.Session()
    session.trust_env = False
    session.mount('http://', _PublicAdapter())
    session.mount('https://', _PublicAdapter())
    return session


# --- Small things ----------------------------------------------------------------------------------------------------


def _fetch(url, params=None, body=None):
    with _public_session() as session:
        with session.request('POST' if body else 'GET', url, params=params, json=body, headers=_HEADERS,
                             timeout=_TIMEOUT, stream=True) as answer:
            if answer.status_code != 200:
                raise _Refused(answer.status_code)
            return _body(answer).decode('utf-8', 'replace')


def _body(answer):
    data = bytearray()
    for piece in answer.iter_content(64 * 1024):
        data += piece
        if len(data) > _MOST_BYTES:
            raise ValueError('The answer is too long')
    return bytes(data)


def blocks(text, tag):
    """What is inside each <[tag]> of an XML [text]. Read so, one entry that is not well formed does not hide the rest."""
    return re.findall(rf'<{tag}(?:\s[^>]*)?>(.*?)</{tag}>', text, re.S)


def said(block, tag):
    """The words of the first <[tag]> in [block]; None without any."""
    words = re.search(rf'<{tag}(?:\s[^>]*)?>\s*(?:<!\[CDATA\[)?(.*?)(?:\]\]>)?\s*</{tag}>', block, re.S)
    return ' '.join(html.unescape(re.sub(r'<[^>]+>', ' ', words[1])).split()) or None if words else None


def fetch_json(url, params=None):
    return json.loads(_fetch(url, params))


def date_of(value):
    """[value] in seconds since 1970, None when it says no date: seconds, "2026-12-25T10:00:00Z" or a header's
    "Fri, 25 Dec 2026 10:00:00 GMT". A date still to come is a mistake of whoever wrote it."""
    if not value:
        return None
    try:
        if isinstance(value, (int, float)):
            seconds = int(value)
        else:
            text = str(value).strip()
            when = datetime.fromisoformat(re.sub(r'\.\d+', '', text).replace('Z', '+00:00')) if text[:4].isdigit() \
                else parsedate_to_datetime(text)
            seconds = int((when if when.tzinfo else when.replace(tzinfo=timezone.utc)).timestamp())
    except (ValueError, TypeError, OverflowError, OSError):
        return None
    return seconds if 0 < seconds <= time.time() + 86400 else None


def this_year():
    return datetime.now(timezone.utc).year


def _result(name, url, source, points, kind=None, link=False, size=None, duration=None, title=None, thumbnail=None,
            folder=None, date=None, page=False):
    return {
        'name': name, 'url': url, 'source': source, 'score': points, 'link': link,
        'kind': kind or _KIND_OF.get(_extension(name), 'other'),
        'host': (urlsplit(url).hostname or '').removeprefix('www.'),
        'mime': None if link else mimetypes.guess_type(name)[0],
        'size': size, 'duration': duration, 'title': title, 'folder': folder, 'date': date, 'page': page,
        'thumbnail': thumbnail if (thumbnail or '').startswith('https://') else None,
    }


def _extension(name):
    extension = name.rsplit('/', 1)[-1].rpartition('.')
    return extension[2].lower() if extension[0] and extension[2].isalnum() and len(extension[2]) <= 5 else ''


def _is_playlist(result):
    """A list of where a stream's pieces are, not a file to keep; the phone would take it for a stream of the browser's."""
    mime = (result['mime'] or '').lower()
    return _extension(urlsplit(result['url']).path) in ('m3u', 'm3u8', 'mpd') or 'mpegurl' in mime or 'dash+xml' in mime


def _without_extension(name):
    extension = _extension(name)
    return name[:-len(extension) - 1] if extension else name


def _escaped(address):
    """[address] as a request needs it: the indexes keep some with spaces and letters as they are, some escaped."""
    parts = urlsplit(address)
    path = quote(parts.path, safe="/%:@!$&'()*+,;=~[]")
    path = re.sub(r'%(?![0-9A-Fa-f]{2})', '%25', path)
    return f'{parts.scheme}://{parts.netloc}{path}' + (f'?{quote(parts.query, safe="%=&+/:,;@!~")}' if parts.query else '')

"""The person's own sites: the ones they listed, read a little at a time and remembered, so a search goes through them.

A site is an address as it is typed: a whole site, a folder of files, or an account or playlist yt-dlp knows (a YouTube
channel, a Vimeo user). The address of a Python file on GitHub is a search plugin instead, which `plugins` asks.

`known` answers a search at once from what is remembered of each site, asking nobody. `find` answers it beside that,
reading more of each site first for a few seconds, and from the site's own search box when it has one. `status` reads the sites when they are listed, and says how much of each is known.
What is remembered is one JSON file a site, in the engine's cache folder; without it a site is simply read again.

Reading a site: its front page (or folder), its feeds and its sitemap, then the pages these lead to, nearest first,
never leaving the site or the folder listed, but for one step: the pages an album shows by their pictures are often kept
elsewhere on its site ("/albums/5" leads to "/photo/123"), so those are read for themselves and lead no further. What is
kept of a page is its title, address, date and picture, and the files it links to, which are found by the page's title
too; the page itself is not. Pages its robots.txt keeps from everyone are not read, but for the one the person listed and
the site's search box, which they ask for as they would in a browser.
"""
import hashlib
import json
import re
import tempfile
import threading
import time
import zlib
from collections import OrderedDict, deque
from concurrent.futures import ThreadPoolExecutor
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import parse_qsl, quote, quote_plus, unquote, urldefrag, urljoin, urlsplit
from urllib.robotparser import RobotFileParser

import requests

from . import plugins
from . import search as s
from .names import Names

MOST_SITES = 20
# A search waits this long for more of each site; listing one, a little longer
SEARCH_SECONDS = 4
LISTING_SECONDS = 25
# As many connections as a browser keeps to one site, each used again for the next page
PAGES_AT_ONCE = 6
MOST_PAGES = 2000
MOST_ENTRIES = 20_000
MOST_SITEMAPS = 12
# Kept in memory between searches, over all sites
MOST_AT_HAND = 30_000
# What is new is on the front page and in the feeds, which cost little to read again; the rest changes less
FRONT_AGAIN = 15 * 60
ALL_AGAIN = 3 * 24 * 3600
_PAGE_TIMEOUT = (5, 10)
_FORMAT = 1
# What yt-dlp knows of these is sound alone; of a list it does not say so itself
_SOUNDS = re.compile(r'(?:^|\.)(?:soundcloud|bandcamp|mixcloud|audiomack|audius|hearthis|spreaker|podomatic|podcasts\.apple)\.\w+$')
_INFOHASH = re.compile(r'magnet:\?(?:.*&)?xt=urn:btih:(\w+)', re.I)


def find(query, kind, cache_dir, newest, sites, box=None):
    sites = addresses(sites)
    if not sites:
        return []
    with ThreadPoolExecutor(MOST_SITES) as pool:  # all at once: Windows waits a minute for the lot
        answers = list(pool.map(lambda site: _find_in(site, query, kind, cache_dir, newest, box), sites))
    found = _each_once(results for results, _ in answers)
    problems = [problem for _, problem in answers if problem]
    if not found and len(problems) == len(sites):
        # None could be read, now or before
        if 'network' in problems:
            raise requests.ConnectionError('None of the sites could be reached')
        raise s._Refused(429 if 'rate_limited' in problems else 403)
    found.sort(key=lambda result: s.order(result['score'], result['date'], newest))
    # A plugin's site listed its files this moment, all under one name: one slow answer would lose every one of them
    listed_now = [result for result in found if result['link'] or 'seeds' in result]
    return listed_now + s._still_there([result for result in found if not result['link'] and 'seeds' not in result])


def known(query, kind, cache_dir, newest, sites):
    """What is remembered of [sites] that is named like [query], without asking them: not whether a file is still there,
    and nothing of a search plugin, which remembers nothing."""
    words, found = s.words_of(query), []
    for site in addresses(sites):
        if not plugins.is_plugin(site):
            index, names = _at_hand(site, cache_dir)
            found.append(_named_like(words, kind, newest, index['entries'], names))
    return _each_once(found)


def _each_once(answers):
    listed = {}
    for results in answers:
        for result in results:
            # Of two listings of one torrent, the one more people share
            torrent = _INFOHASH.match(result['url'])
            same = torrent[1].lower() if torrent else result['url']
            if same not in listed or (result.get('seeds') or 0) > (listed[same].get('seeds') or 0):
                listed[same] = result
    return list(listed.values())


def status(sites, cache_dir):
    """Reads [sites], forgetting any other, and says as JSON how far it came: for each its `address`, how many files and
    pages are known (`count`), whether that is all of it (`whole`), whether it is a search `plugin`, and the `problem` if
    nothing could be read: "network", "rate_limited", "unavailable", "empty" (a site that shows nothing without a script
    or a sign-in) or "not_a_plugin"."""
    sites = addresses(sites)
    _forget_others(sites, cache_dir)
    if not sites:
        return json.dumps({'sites': []})
    with ThreadPoolExecutor(MOST_SITES) as pool:  # all at once: Windows waits a minute for the lot
        return json.dumps({'sites': list(pool.map(lambda site: _status_of(site, cache_dir), sites))})


def _status_of(site, cache_dir):
    if plugins.is_plugin(site):
        try:
            plugins.load(site, cache_dir)
            problem = None
        except (plugins.NotAPlugin, requests.RequestException, s._Refused) as error:
            problem = _problem_of(error)
        return {'address': site, 'count': 0, 'whole': True, 'plugin': True, 'problem': problem}
    index = _read(site, cache_dir, LISTING_SECONDS)
    return {'address': site, 'count': len(index['entries']), 'whole': not index['queue'], 'plugin': False,
            'problem': None if index['entries'] or index['account'] else index['problem'] or 'empty'}


def _problem_of(error):
    if isinstance(error, plugins.NotAPlugin):
        return 'not_a_plugin'
    if isinstance(error, (requests.ConnectionError, requests.Timeout)):
        return 'network'
    return 'rate_limited' if getattr(error, 'status', None) == 429 else 'unavailable'


def addresses(sites):
    """[sites], a list or one on each line, as full addresses: "example.org/films" is https://example.org/films."""
    if isinstance(sites, str):
        sites = sites.splitlines()
    full = []
    for site in sites or ():
        site = urldefrag(str(site).strip())[0]
        if site and '://' not in site:
            site = f'https://{site}'
        try:
            parts = urlsplit(site)
            named = parts.scheme in ('http', 'https') and '.' in (parts.hostname or '')
        except ValueError:
            named = False
        if named:
            site = s._escaped((parts if parts.path else parts._replace(path='/')).geturl())
            if site not in full:
                full.append(site)
    return full[:MOST_SITES]


# --- Answering a search ----------------------------------------------------------------------------------------------


def _find_in(site, query, kind, cache_dir, newest, box):
    """What one site has named like [query], and its problem when nothing of it is known."""
    if plugins.is_plugin(site):
        try:
            found = plugins.find(site, query, kind, cache_dir, box)
        except (requests.RequestException, s._Refused, ValueError) as error:
            return [], _problem_of(error)
        return sorted(found, key=lambda result: s.order(result['score'], result['date'], newest))[:s.MOST_RESULTS], None
    with ThreadPoolExecutor(2) as pool:
        reading = pool.submit(_read, site, cache_dir, SEARCH_SECONDS)
        before = _load(site, cache_dir)
        asking = pool.submit(_ask, before, query, cache_dir)
        index, asked = reading.result(), asking.result()
    if not before['round'] and (index['account'] or index['form']):
        asked = _ask(index, query, cache_dir)  # the first look at it only now told how it is asked
    asked = {url: _known_too(index['entries'].get(url), entry) for url, entry in asked.items()}
    # Read just now, so at hand for the next search too
    names = _hold(site, cache_dir, index)
    found = _named_like(s.words_of(query), kind, newest, {**index['entries'], **asked}, names, asked)
    return found, None if index['entries'] or asked or index['account'] else index['problem']


def _known_too(known, entry):
    """[entry], found by the site's own search, with what was read of it before: a list of results says little of each."""
    before = {name: value for name, value in (known or {}).items() if value is not None}
    return {**entry, **before, 'points': entry.get('points')}


def _named_like(words, kind, newest, entries, names, asked=()):
    """The best of [entries] for [words]. [names] has the words of the first of them, all but those [asked] for now."""
    listed, found = list(entries.items()), []
    places = names.like(words, s.LOWEST_SCORE)
    if asked:
        places.update(place for place, (url, _) in enumerate(listed) if url in asked)
    for place in places:
        result = _matching(words, kind, *listed[place])
        if result:
            found.append((place, result))
    # Of two as good, the one met first, as the site has them
    found.sort(key=lambda one: (s.order(one[1]['score'], one[1]['date'], newest), one[0]))
    return [result for _, result in found[:s.MOST_CHECKED]]


def _names_of(entries):
    return Names([text for _, text in _texts(url, entry)] for url, entry in entries.items())


def _texts(url, entry):
    """What may answer a search for [entry], each with how much it counts."""
    is_file = entry['what'] == 'file'
    named = s._without_extension(entry['name']) if is_file else entry['name']
    # A file is as often named for where it is; a page's own words are its title and what its address says
    texts = [(1, named), (0.85, unquote(urlsplit(url).path)) if is_file else (0.95, _slug(url))]
    if entry.get('on'):
        texts.append((0.9, f"{entry['on']} {named}"))
    return texts


def _matching(words, kind, url, entry):
    is_file = entry['what'] == 'file'
    if kind and entry['kind'] != kind:
        return None
    points = max(entry.get('points') or 0, *(round(part * s.score(words, text)) for part, text in _texts(url, entry)))
    if points < s.LOWEST_SCORE:
        return None
    return s._result(entry['name'], url, 'mine', points, kind=entry['kind'], link=not is_file, page=entry['what'] == 'page',
                     size=entry.get('size'), duration=entry.get('duration'), title=entry.get('on'), date=entry.get('date') or _date_in(url),
                     thumbnail=entry.get('picture'), folder=entry.get('from') or (urljoin(url, '.') if is_file else None))


def _ask(index, query, cache_dir):
    """What the site itself finds for [query], as entries: through yt-dlp for a YouTube channel, else its search box."""
    if index['account']:
        channel = re.match(r'https?://(?:www\.|m\.)?youtube\.com/(?:@[^/?]+|(?:channel|c|user)/[^/?]+)', index['site'])
        if not channel:
            return {}
        with s._ytdlp(cache_dir, playlistend=30) as ydl:
            videos, _ = s._entries(ydl, f'{channel[0]}/search?query={quote_plus(query)}', query, 'video')
        return {video['url']: _entry_of(video) for video in videos}
    if not index['form']:
        return {}
    address = index['form'].replace('%s', quote_plus(query))
    try:
        page = _fetch(address)
    except (requests.RequestException, s._Refused, ValueError):
        return {}
    if not page or 'html' not in page.mime:
        return {}
    entries, _ = _found_on(_parsed(page), index['at'])
    return entries


def _entry_of(video):
    return {'what': 'video', 'kind': video['kind'], 'name': video['name'], 'date': video['date'], 'picture': video['thumbnail'],
            'duration': video['duration'], 'points': video['score']}


# --- Reading a site --------------------------------------------------------------------------------------------------


def _read(site, cache_dir, seconds):
    """What is known of [site], after reading more of it for up to [seconds]."""
    index, now = _load(site, cache_dir), time.time()
    until = time.monotonic() + seconds
    if not index['round']:
        index['account'] = _is_account(site)
    if index['account']:
        if now - index['front'] > FRONT_AGAIN:
            _read_account(index, cache_dir)
            index['front'] = now
            _save(index, cache_dir)
        if index['entries'] or index['problem'] == 'network':
            return index
        index['account'] = False  # yt-dlp knows the address but not what is there: read as any other site
    if not index['round'] or (not index['queue'] and now - index['began'] > ALL_AGAIN):
        # From the start: what is no longer met by the end of this round is gone from the site
        index.update(round=index['round'] + 1, began=now, front=now, seen=[], queue=[site], missed=[], problem=None)
        index['queue'] += _sitemaps(index)
    elif now - index['front'] > FRONT_AGAIN:
        index['front'] = now
        index['queue'] = [site, *index['feeds'], *index['queue']]
    if index['queue']:
        _read_pages(index, until)
        _save(index, cache_dir)
    return index


def _read_account(index, cache_dir):
    with s._ytdlp(cache_dir, playlistend=300) as ydl:
        address = index['site'].rstrip('/')
        if re.search(r'youtube\.com/(?:@[^/?]+|(?:channel|c|user)/[^/?]+)$', address):
            address += '/videos'
        videos, wrong = s._entries(ydl, address, '', 'audio' if _SOUNDS.search(urlsplit(address).hostname or '') else 'video')
    if videos:
        index['entries'] = {video['url']: {**_entry_of(video), 'points': 0} for video in videos}
    index['problem'] = 'network' if wrong and 'nable to download' in str(wrong) else 'unavailable' if wrong else None


def _is_account(site):
    from yt_dlp.extractor import gen_extractor_classes

    return any(ie.IE_NAME != 'generic' and ie.suitable(site) for ie in gen_extractor_classes())


def _read_pages(index, until):
    """Reads on in the pages queued, several at once, and takes them in as they were queued: which page is met first says
    how a file is called."""
    robots, seen = _robots(index), set(index['seen'])
    line = _Line(index['site'])
    # Pages that were not there, to be asked for once more after all the others; and how many in a row were not
    again, lost, any_there, tried = [], 0, False, 0
    try:
        while True:
            in_time = time.monotonic() < until
            # A few pages at least, however short the time, so every search comes further; no more, were none of them there
            few = PAGES_AT_ONCE if in_time else PAGES_AT_ONCE - tried
            if in_time or (few > 0 and not any_there):
                # None are added after one that is lost, until it shows whether the connection is
                while index['queue'] and len(line) < (2 * PAGES_AT_ONCE if in_time and not lost else few):
                    line.ask(index['queue'].pop(0), robots)
            else:
                index['queue'][:0] = line.leave_unasked()
            if not line:
                if not (in_time and any_there and again):
                    return
                index['queue'], again, any_there = again, [], False
                continue
            url, page = line.next()
            tried += 1
            first = url == index['site']
            if isinstance(page, str):
                if first or page == 'rate_limited':
                    index['problem'] = page
                if page == 'rate_limited' or (first and page == 'network'):
                    # Asked to wait, or not there now: go on from here the next time, keeping what is known
                    index['queue'][:0] = [url, *line.leave()]
                    index['front'] = 0
                    return
                if page == 'network':
                    lost += 1
                    if url not in index['missed']:
                        index['missed'].append(url)
                        again.append(url)
                    if lost >= PAGES_AT_ONCE:
                        index['queue'][:0] = line.leave()  # none of them there: the connection may be lost
                        return
                continue
            index['problem'], lost, any_there = None, 0, True
            if url in index['missed']:
                index['missed'].remove(url)
            if page is None:
                continue
            if first:
                # One that has moved, to another folder or another site, is read where it is now
                within = _same_site(page.url, url) and urlsplit(page.url).path.startswith(_folder(url))
                at, index['at'] = index['at'], url if within else page.url
                if urljoin(at, '/') != urljoin(index['at'], '/'):
                    index['robots'] = _robots_txt(index)
                    robots = _robots(index)
            entries, pages = _entries_of(page, index, first)
            for address, entry in entries.items():
                known = index['entries'].get(address)
                if known or len(index['entries']) < MOST_ENTRIES:
                    index['entries'][address] = _merged(known, entry, index['round'])
            for address in pages:
                key = _key(address)
                if key not in seen and len(seen) < MOST_PAGES:
                    seen.add(key)
                    index['queue'].append(address)
    finally:
        line.close()
        index['queue'] = list(dict.fromkeys(index['queue'] + again))
        index['seen'] = sorted(seen)
        if not index['queue']:
            # What only a page that could not be read may lead to is kept, for as long as one reading more
            oldest = index['round'] - (1 if index['missed'] else 0)
            index['entries'] = {url: entry for url, entry in index['entries'].items() if entry['round'] >= oldest}


class _Line:
    """The pages of [site] being fetched, `PAGES_AT_ONCE` at a time, handed out in the order they were asked for."""

    def __init__(self, site):
        self._site = site
        self._pool = ThreadPoolExecutor(PAGES_AT_ONCE)
        self._waiting = deque()
        self._own = threading.local()
        self._sessions = []

    def __len__(self):
        return len(self._waiting)

    def ask(self, url, robots):
        self._waiting.append((url, self._pool.submit(self._fetched, url, robots)))

    def _fetched(self, url, robots):
        if not hasattr(self._own, 'session'):
            # Each thread's own: its connection is used again, and no page is asked for with another's cookies
            self._own.session = s._public_session()
            self._sessions.append(self._own.session)
        return _attempt(url, self._site, robots, self._own.session)

    def next(self):
        url, page = self._waiting.popleft()
        return url, page.result()

    def leave_unasked(self):
        """The addresses no thread has come to yet, which are not asked for any more."""
        left = [(url, page.cancel()) for url, page in reversed(self._waiting)]
        unasked = [url for url, is_left in reversed(left) if is_left]
        self._waiting = deque(one for one in self._waiting if not one[1].cancelled())
        return unasked

    def leave(self):
        """Every address not handed out yet."""
        left = [url for url, page in self._waiting]
        for _, page in self._waiting:
            page.cancel()
        self._waiting.clear()
        return left

    def close(self):
        self._pool.shutdown()
        for session in self._sessions:
            session.close()


def _merged(known, entry, now):
    """An entry met again keeps what this page does not say; a page's own title is better than a link's words to it."""
    if not known:
        return {**entry, 'round': now}
    merged = {**known, **{name: value for name, value in entry.items() if value is not None}, 'round': now}
    if known.get('on') and known['round'] == now:
        merged.update({'on': known['on'], 'from': known['from']})  # the page nearest what was listed says best what it is
    if known.get('titled') and not entry.get('titled'):
        merged.update(name=known['name'], picture=known.get('picture') or entry.get('picture'))
    if entry['kind'] == 'other':
        merged['kind'] = known['kind']  # a link or a feed does not say that a page is a video
    return merged


def _attempt(url, site, robots, session):
    """The page at [url]; None when it is not to be read or is none; or why it could not be: a problem's name."""
    if url != site and not robots.can_fetch('*', url):
        return None
    try:
        return _fetch(url, session)
    except (requests.ConnectionError, requests.Timeout):
        return 'network'
    except s._Refused as refusal:
        if refusal.status in (429, 503):
            return 'rate_limited'
        return 'network' if refusal.status >= 500 and url != site else 'unavailable'
    except (requests.RequestException, ValueError):
        return 'unavailable'


class _Page:
    def __init__(self, url, mime, data):
        self.url, self.mime, self.data = url, mime, data

    @property
    def text(self):
        spelled = re.search(rb'charset=["\']?([\w-]+)', self.data[:2048])
        try:
            return self.data.decode(spelled[1].decode() if spelled else 'utf-8', 'replace')
        except LookupError:
            return self.data.decode('utf-8', 'replace')


_TO_READ = ('html', 'xml', 'rss', 'atom', 'text/plain', 'gzip')


def _fetch(url, session=None):
    """The page at [url], None when it is something else than a page, or leads off the internet; over the connection
    [session] has to its server, when it has one."""
    if session is None:
        with s._public_session() as session:
            return _fetch(url, session)
    session.cookies.clear()
    try:
        answer = s._get_public(session, url, {}, _PAGE_TIMEOUT)
    except requests.ConnectionError as error:
        if isinstance(error, requests.Timeout):
            raise
        answer = s._get_public(session, url, {}, _PAGE_TIMEOUT)  # a server may close a connection just as it is used again
    if answer is None:
        return None
    with answer:
        if answer.status_code != 200:
            raise s._Refused(answer.status_code)
        mime = answer.headers.get('Content-Type', 'text/html').split(';')[0].strip().lower()
        if not any(kind in mime for kind in _TO_READ):
            return None
        data = s._body(answer)
        if data[:2] == b'\x1f\x8b':
            try:
                data = zlib.decompressobj(zlib.MAX_WBITS | 16).decompress(data, s._MOST_BYTES)
            except zlib.error as error:
                raise ValueError('Not a gzip file') from error
        return _Page(answer.url, mime, data)


def _robots(index):
    robots = RobotFileParser()
    robots.parse(index['robots'].splitlines())
    return robots


def _robots_txt(index):
    try:
        page = _fetch(urljoin(index['at'], '/robots.txt'))
        return page.text[:200_000] if page and 'html' not in page.mime else ''
    except (s._Refused, ValueError):
        return ''
    except requests.RequestException:
        return index['robots']  # not there now: what it said before


def _sitemaps(index):
    """Where the site lists its own pages, also keeping its robots.txt."""
    root = urljoin(index['at'], '/')
    index['robots'] = _robots_txt(index)
    if index['at'] != root:
        return []  # a part of the site was listed; the sitemap is of all of it
    listed = [urljoin(root, address) for address in re.findall(r'(?im)^\s*sitemap:\s*(\S+)', index['robots'])]
    return listed[:MOST_SITEMAPS] or [urljoin(root, 'sitemap.xml')]


# --- What a page holds -----------------------------------------------------------------------------------------------


def _entries_of(page, index, first):
    """The entries on [page], by address, and the addresses to read after it. [first] is the page listed."""
    start = page.data[:600].lstrip().lower()
    if b'<urlset' in start or b'<sitemapindex' in start:
        return _in_sitemap(page, index)
    if b'<rss' in start or b'<feed' in start or b'<rdf' in start:
        return _in_feed(page, index['at']), []
    if 'html' not in page.mime and b'<html' not in start:
        return {}, []
    parsed = _parsed(page)
    own = None if parsed.is_listing or _A_LIST.search(page.url) else parsed.entry()
    entries, pages = _found_on(parsed, index['at'])
    if urlsplit(page.url).path != '/' or urlsplit(page.url).query:
        if own:
            for entry in entries.values():
                if entry['what'] == 'file':
                    entry['on'] = own['name']
            entries[page.url] = own
        if not first and not _is_to_read(page.url, index['at']):
            # A step outside the folder: what it holds itself, not the rest of the site it links to
            return {url: entry for url, entry in entries.items() if entry is own or entry['what'] == 'file'}, []
    if _key(page.url) == _key(index['at']) or not index['form']:
        index['form'] = parsed.search_box() or index['form']
    for feed in parsed.feeds[:2]:
        if _same_site(feed, index['at']) and feed not in index['feeds'] and len(index['feeds']) < 3:
            index['feeds'].append(feed)
            pages.insert(0, feed)
    return entries, pages


def _found_on(parsed, site):
    """The files and pages [parsed] links to, and which of them are to be read too."""
    entries, pages = {}, []
    here = parsed.url
    for link in parsed.links:
        url = _address(here, link.href)
        if not url or _key(url) == _key(here):
            continue
        path = urlsplit(url).path
        extension = s._extension(path)
        # A card is one link around everything it says; its heading is its name
        said = ' '.join((link.heading or link.text).split())
        if extension in s._KIND_OF:
            size, date = _facts(link.after) if parsed.is_listing else (None, None)
            picture = _address(here, link.picture) if link.picture else None
            entries.setdefault(url, {
                'what': 'file', 'kind': s._KIND_OF[extension], 'name': unquote(path.rsplit('/', 1)[-1]), 'size': size,
                'date': date, 'picture': picture, 'from': here})
        elif _same_site(url, site) and extension in ('', 'html', 'htm', 'php', 'asp', 'aspx', 'jsp', 'shtml'):
            if _is_to_read(url, site) or (link.picture and _is_content(url) and not _is_sorted(url)):
                pages.append(url)
            name = said if 0 < len(said) <= 140 and not _MORE.match(said) else link.alt or _slug(url)
            if parsed.is_listing or not _is_a_title(name, url):
                continue
            entry = {'what': 'page', 'kind': 'other', 'name': name[:200], 'from': None,
                     'picture': _address(here, link.picture) if link.picture else None}
            known = entries.get(url)
            # A card links twice, its picture and its title
            if known:
                known['picture'] = known['picture'] or entry['picture']
                known['name'] = max(known['name'], entry['name'], key=len)
            else:
                entries[url] = entry
    for address in parsed.media:
        url = _address(here, address)
        extension = s._extension(urlsplit(url).path) if url else ''
        if extension in s._KIND_OF:
            name = unquote(urlsplit(url).path.rsplit('/', 1)[-1])
            entries.setdefault(url, {
                'what': 'file', 'kind': s._KIND_OF[extension], 'name': name, 'from': here,
                'picture': _address(here, parsed.picture) if parsed.picture else None, 'date': parsed.date})
    return entries, list(dict.fromkeys(pages))


def _in_sitemap(page, index):
    entries, pages = {}, []
    text = page.text
    if '<sitemapindex' in text[:2000]:
        maps = [(s.said(block, 'lastmod') or '', s.said(block, 'loc')) for block in s.blocks(text, 'sitemap')]
        # The latest first: what is new is what a remembered site lacks
        return {}, [address for _, address in sorted(maps, reverse=True) if address and _same_site(address, index['at'])
                    ][:MOST_SITEMAPS]
    for block in s.blocks(text, 'url'):
        url = _address(page.url, s.said(block, 'loc') or '')
        if not url or not _same_site(url, index['at']):
            continue
        date = s.date_of(s.said(block, 'lastmod') or s.said(block, 'news:publication_date') or s.said(block, 'video:publication_date'))
        extension = s._extension(urlsplit(url).path)
        if extension in s._KIND_OF:
            entries[url] = {'what': 'file', 'kind': s._KIND_OF[extension], 'name': unquote(url.rsplit('/', 1)[-1]), 'date': date,
                            'from': None}
            continue
        title = s.said(block, 'video:title') or s.said(block, 'news:title') or _slug(url)
        if _is_a_title(title, url):
            entries[url] = {'what': 'page', 'kind': 'video' if '<video:video' in block else 'other', 'name': title[:200],
                            'date': date, 'picture': s.said(block, 'video:thumbnail_loc') or s.said(block, 'image:loc'), 'from': None}
        if _is_to_read(url, index['at']):
            pages.append((date or 0, url))
    return entries, [url for _, url in sorted(pages, key=lambda page: -page[0])]


def _in_feed(page, site):
    entries, text = {}, page.text
    for block in s.blocks(text, 'item') or s.blocks(text, 'entry'):
        title = s.said(block, 'title')
        linked = re.search(r'<link[^>]*\bhref="([^"]+)"', block)
        url = _address(page.url, s.said(block, 'link') or (linked and linked[1]) or '')
        if not title or not url:
            continue
        date = s.date_of(s.said(block, 'pubDate') or s.said(block, 'published') or s.said(block, 'updated') or s.said(block, 'dc:date'))
        picture = re.search(r'<(?:media:thumbnail|media:content|itunes:image)[^>]*\b(?:url|href)="([^"]+)"', block) \
            or re.search(r'(?:<|&lt;)img[^>]*?\bsrc=(?:"|&quot;|\')([^"\'&]+)', block)
        picture = _address(page.url, s.html.unescape(picture[1])) if picture else None
        if picture and s._KIND_OF.get(s._extension(urlsplit(picture).path)) not in (None, 'picture'):
            picture = None
        if _same_site(url, site):
            entries[url] = {'what': 'page', 'kind': 'other', 'name': title[:200], 'date': date, 'picture': picture, 'from': None,
                            'titled': True}
        enclosed = re.search(r'<enclosure[^>]*\burl="([^"]+)"', block)
        address = _address(page.url, s.html.unescape(enclosed[1])) if enclosed else None
        extension = s._extension(urlsplit(address).path) if address else ''
        if s._KIND_OF.get(extension) in ('audio', 'video', 'document'):
            # A podcast's episodes are named for the episode, not "episode-0412-final.mp3"
            name = ' '.join(re.sub(r'[\\/:*?"<>|]', ' ', title).split())[:120]
            entries[address] = {'what': 'file', 'kind': s._KIND_OF[extension], 'name': f'{name}.{extension}', 'date': date,
                                'picture': picture, 'from': url}
    return entries


class _Link:
    def __init__(self, href):
        self.href, self.text, self.heading, self.after, self.picture, self.alt = href, '', '', '', None, ''


class _Parser(HTMLParser):
    """What Chaya wants of a page: its links with their words and pictures, its name and picture, its search box."""

    def __init__(self, url):
        super().__init__(convert_charrefs=True)
        self.url = url
        self.links, self.media, self.feeds, self.meta = [], [], [], {}
        self.title = ''
        self._link = self._form = None
        self._forms = []
        self._inside = None

    def handle_starttag(self, tag, attributes):
        at = {name: value or '' for name, value in attributes}
        if tag == 'a':
            self._link = _Link(at['href']) if at.get('href') else None
            if self._link:
                self._link.alt = at.get('title', '')
                self.links.append(self._link)
        elif tag == 'img' and self._link:
            # Many pages fill `src` by script and keep the address beside it until then
            source = next((at[name] for name in ('data-src', 'data-lazy-src', 'data-original', 'src')
                           if at.get(name) and not at[name].startswith('data:')), None)
            self._link.picture = self._link.picture or source
            self._link.alt = self._link.alt or at.get('alt', '')
        elif tag in ('video', 'audio', 'source') and at.get('src'):
            self.media.append(at['src'])
        elif tag == 'meta':
            name = (at.get('property') or at.get('name') or '').lower()
            if name and at.get('content'):
                self.meta.setdefault(name, at['content'])
        elif tag == 'base' and at.get('href'):
            self.url = urljoin(self.url, at['href'])
        elif tag == 'link' and 'alternate' in at.get('rel', '') and ('rss' in at.get('type', '') or 'atom' in at.get('type', '')):
            feed = _address(self.url, at.get('href', ''))
            if feed and 'comments' not in feed:
                self.feeds.append(feed)
        elif tag == 'form':
            self._form = {'action': at.get('action', ''), 'fields': [], 'more': []} \
                if at.get('method', 'get').lower() == 'get' else None
            if self._form:
                self._forms.append(self._form)
        elif tag == 'input' and self._form and at.get('name'):
            kind = at.get('type', 'text').lower()
            if kind in ('text', 'search'):
                self._form['fields'].append((at['name'], kind))
            elif kind == 'hidden':
                self._form['more'].append((at['name'], at.get('value', '')))
        elif tag in ('title', 'script', 'style') or (self._link and tag in ('h1', 'h2', 'h3', 'h4', 'h5', 'h6')):
            self._inside = tag

    def handle_endtag(self, tag):
        if tag == 'a':
            self._link = None
            self._inside = None
        elif tag == 'form':
            self._form = None
        elif tag == self._inside:
            self._inside = None

    def handle_data(self, data):
        if self._inside == 'title':
            self.title += data
        elif self._inside in ('script', 'style'):
            return
        elif self._link:
            self._link.text += data
            if self._inside:
                self._link.heading += data
        elif self.links and len(self.links[-1].after) < 200:
            self.links[-1].after += data

    @property
    def is_listing(self):
        """Whether this is a server's own list of a folder's files, not a page somebody made."""
        return bool(re.match(r'\s*(index of|directory listing)\b', self.title, re.I))

    @property
    def picture(self):
        return self.meta.get('og:image') or self.meta.get('twitter:image')

    @property
    def date(self):
        return s.date_of(self.meta.get('article:published_time') or self.meta.get('og:updated_time'))

    def entry(self):
        """The page itself."""
        name = ' '.join((self.meta.get('og:title') or self.title).split())
        if not name:
            return None
        video = self.meta.get('og:type', '').startswith('video') or 'og:video' in self.meta or 'og:video:url' in self.meta
        return {'what': 'page', 'kind': 'video' if video else 'other', 'name': name[:200], 'date': self.date, 'titled': True,
                'picture': _address(self.url, self.picture) if self.picture else None, 'from': None}

    def search_box(self):
        """The address of the site's own search with %s for the words, None when it has none that can be asked so."""
        for form in self._forms:
            name = next((name for name, kind in form['fields']
                         if kind == 'search' or name.lower() in ('s', 'q', 'query', 'search', 'keyword', 'keywords', 'k')), None)
            address = _address(self.url, form['action'] or self.url)
            if name and address and _same_site(address, self.url):
                more = ''.join(f'&{quote(key)}={quote_plus(value)}' for key, value in form['more'])
                return f"{address.split('?')[0].replace('%s', '%25s')}?{quote(name)}=%s{more.replace('%s', '')}"
        return None


def _parsed(page):
    parser = _Parser(page.url)
    parser.feed(page.text)
    parser.close()
    return parser


_DATE = re.compile(r'(\d{4})-(\d\d)-(\d\d)|(\d\d?)-([A-Z][a-z]{2})-(\d{4})')
_MONTHS = ('Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec')
_SIZE = re.compile(r'(?<![\d.:-])(\d+(?:\.\d+)?)\s*([KMGT]?)i?B?\s*$', re.I)


def _facts(after):
    """The size and date a server writes beside a file: "22-Jul-2026 17:36   220617636", "2026-07-22 17:36  1.2G"."""
    line = after.strip().split('\n')[0].strip()
    date, when = _DATE.search(line), None
    if date:
        year, month, day, day_first, named, year_last = date.groups()
        if year:
            when = s.date_of(f'{year}-{month}-{day}')
        elif named in _MONTHS:
            when = s.date_of(f'{year_last}-{_MONTHS.index(named) + 1:02}-{int(day_first):02}')
    size = _SIZE.search(line)
    return round(float(size[1]) * 1024 ** ' KMGT'.index(size[2].upper() or ' ')) if size else None, when


# --- Addresses -------------------------------------------------------------------------------------------------------


def _address(here, there):
    """[there], as a page at [here] links to it, in full; None when it is not a web address."""
    try:
        url = urldefrag(urljoin(here, there.strip()))[0]
        parts = urlsplit(url)
        if parts.scheme not in ('http', 'https') or not parts.hostname or len(url) > 500:
            return None
        return s._escaped(url if parts.path else url + '/')
    except ValueError:
        return None


def _key(url):
    """The same for two spellings of one page's address."""
    parts = urlsplit(url)
    return f"{(parts.hostname or '').removeprefix('www.')}{parts.path.rstrip('/')}?{parts.query}"


def _same_site(url, site):
    host, own = ((urlsplit(address).hostname or '').removeprefix('www.') for address in (url, site))
    return host == own or host.endswith('.' + own)


_NOT_CONTENT = re.compile(r'/(?:log-?in|sign-?in|sign-?up|register|account|cart|checkout|wp-admin|wp-login|wp-json|feed|comments?|'
                          r'privacy|terms|contact|about|share|print|cdn-cgi)(?:[/.?-]|$)', re.I)
_MORE = re.compile(r'(?:continue reading|read (?:more|the)|learn more|see more|view )', re.I)
# Pages that only list others: read for what they lead to, not offered themselves
_A_LIST = re.compile(r'/(?:tags?|category|categories|topics?|authors?|archives?|page/\d+)(?:/|$)', re.I)
_PAGE_NUMBER = {'page', 'p', 'paged', 'pg', 'start', 'offset', 'id'}


def _is_to_read(url, site):
    """Whether [url] is within what was listed, the folder when it was one, and no endless sorting of the same list."""
    if not _same_site(url, site) or _NOT_CONTENT.search(url):
        return False
    if _is_sorted(url):
        return False
    path, folder = urlsplit(url).path, _folder(site)
    # "/albums/5/2" is in "/albums/5", as "/albums/5-summer" is; "/albums/51" is another album
    return path.startswith(folder) and not (folder[-1:].isalnum() and path[len(folder):][:1].isalnum())


def _is_sorted(url):
    """Whether [url] asks for a list in some order or selection, of which there is no end."""
    query = urlsplit(url).query
    return bool(query) and not {name.lower() for name, _ in parse_qsl(query, keep_blank_values=True)} <= _PAGE_NUMBER


def _folder(site):
    path = urlsplit(site).path
    return path.rsplit('/', 1)[0] + '/' if s._extension(path) else path


def _is_a_title(name, url):
    return len(name) >= 4 and any(c.isalpha() for c in name) and _is_content(url)


def _is_content(url):
    return urlsplit(url).path != '/' and not _NOT_CONTENT.search(url) and not _A_LIST.search(url)


def _date_in(url):
    """The day a blog's address says: "/2026/12/24/a-title/"."""
    day = re.search(r'/((?:19|20)\d\d)/(\d\d?)/(\d\d?)/', urlsplit(url).path)
    return s.date_of(f'{day[1]}-{int(day[2]):02}-{int(day[3]):02}') if day else None


def _slug(url):
    """A page's name by its address: "/2026/how-to-prune-roses.html" is "how to prune roses"."""
    path = unquote(urlsplit(url).path).rstrip('/')
    words = ' '.join(re.split(r'[-_+\s]+', s._without_extension(path.rsplit('/', 1)[-1]))).strip()
    return words[:1].upper() + words[1:]


# --- Remembering -----------------------------------------------------------------------------------------------------


def _new(site):
    # `at` is where the site is: its own address, or where that one leads
    return {'format': _FORMAT, 'site': site, 'at': site, 'account': False, 'round': 0, 'began': 0, 'front': 0, 'queue': [], 'seen': [],
            'feeds': [], 'missed': [], 'form': None, 'robots': '', 'entries': {}, 'problem': None}


def _place(site, cache_dir):
    return Path(cache_dir or tempfile.gettempdir()) / 'sites' / f'{hashlib.sha256(site.encode()).hexdigest()[:32]}.json'


def _load(site, cache_dir):
    try:
        index = json.loads(_place(site, cache_dir).read_text('utf-8'))
        if index['format'] == _FORMAT and index['site'] == site:
            return index
    except (OSError, ValueError, KeyError, TypeError):
        pass
    return _new(site)


# Each site's index as it was last read from its file, with its words: which file that was, the index, the words
_hand, _hand_lock = OrderedDict(), threading.Lock()


def _at_hand(site, cache_dir):
    """What is remembered of [site], only to be looked at, and the words of its entries (`Names`)."""
    file = _which_file(site, cache_dir)
    with _hand_lock:
        held = _hand.get(_place(site, cache_dir))
    if file and held and held[0] == file:
        return held[1:]
    index = _load(site, cache_dir)
    return index, _hold(site, cache_dir, index, file)


def _hold(site, cache_dir, index, file=None):
    """The words of [index]'s entries, which it keeps at hand with them; [index] is not to be changed any more."""
    place, file, entries = _place(site, cache_dir), file or _which_file(site, cache_dir), index['entries']
    with _hand_lock:
        held = _hand.get(place)
    # Another search may have read on in the site meanwhile; the words are by their entry's place, so all must be the same
    same = held and list(held[1]['entries']) == list(entries) and held[1]['entries'] == entries
    names = held[2] if same else _names_of(entries)
    if file:
        with _hand_lock:
            _hand[place] = (file, index, names)
            _hand.move_to_end(place)
            while len(_hand) > 1 and sum(len(index['entries']) for _, index, _ in _hand.values()) > MOST_AT_HAND:
                _hand.popitem(last=False)
    return names


def _which_file(site, cache_dir):
    try:
        about = _place(site, cache_dir).stat()
        return about.st_ino, about.st_mtime_ns, about.st_size
    except OSError:
        return None


def _save(index, cache_dir):
    plugins.keep(_place(index['site'], cache_dir), json.dumps(index, ensure_ascii=False).encode())


def _forget_others(sites, cache_dir):
    names = {(plugins.place if plugins.is_plugin(site) else _place)(site, cache_dir).name for site in sites}
    plugins.list_only(names, _place('', cache_dir).parent)

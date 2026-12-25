"""Search plugins the person adds: qBittorrent's kind, one Python file on GitHub that searches one site.

A plugin is listed among the person's own sites by its file's address (`own_sites`), and asked with them. It is fetched
once, checked to be what it says (`_checked`), and kept in the engine's cache folder, so its author changing the file
changes nothing here: removing the plugin and adding it again is how the person takes a newer one.

A plugin is a program somebody else wrote, so it is not run here but in a box the app gives (on the phone,
`plugins/PluginBox.kt`): a place with no files, no network and nothing of the person's. All it can do is ask for pages,
which `Pages` fetches or refuses, and tell rows, which are read as a stranger's words. Chaya for Windows has no box yet
and passes `UNBOXED`: there a plugin runs inside the engine, with the two modules qBittorrent gives it as `_modules` makes
them, one pair a search, and can reach what the engine can. Without either, no plugin is run.
"""
import ast
import base64
import builtins
import gzip
import hashlib
import html
import http.cookiejar
import importlib.util
import ipaddress
import json
import os
import re
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from types import ModuleType
from urllib.parse import quote, urljoin, urlsplit

import requests

from . import search as s
from . import torrents

# A plugin often reads several pages, one after the other
SECONDS = 20
MOST_ROWS = 500
# The files of the sites listed now, by name
LIST = 'listed.json'
_REQUEST_SECONDS = 10
_RAW = 'https://raw.githubusercontent.com'
_MOST_BYTES = 1_000_000
_FILE_NAME = re.compile(r'([A-Za-z0-9_]+)\.py')
# Longer than any name or address there is
_LONGEST_NAME, _LONGEST_ADDRESS = 500, 8000
_SIZE = re.compile(r'\s*(\d+(?:[.,]\d+)*)\s*([KMGT]?)', re.I)


class NotAPlugin(ValueError):
    """The file at the address is not a search plugin."""


class NoBox(ValueError):
    """There is nowhere safe to run a plugin."""


class _Over(BaseException):
    """The search has its answer: a plugin still going is stopped where it next asks for or tells something."""


def is_plugin(address):
    """Whether [address] is a Python file on GitHub, the only place plugins are taken from."""
    return _raw(address) is not None


def find(address, query, kind, cache_dir, box=None):
    """What the plugin at [address] finds when run in [box], as `search` lists results. Raises when it finds nothing for a
    reason."""
    if box is None:
        raise NoBox('No plugin runs without a box')
    name, source = load(address, cache_dir)
    run = _Run(name, source, query) if box is UNBOXED else _Boxed(box, name, source, query)
    run.wait()
    words = s.words_of(query)
    found = []
    for row in list(run.rows):
        try:
            result = _result(row, words)
        except (ValueError, TypeError, ArithmeticError, AttributeError):
            continue  # a row made to be unreadable costs only itself
        if result and (not kind or result['kind'] == kind):
            found.append(result if result['link'] else {**result, 'kind': 'other'})  # a .torrent is no video
    if not found and run.failure:
        raise run.failure
    return found


def load(address, cache_dir):
    """The plugin's name and source, as bytes: the one kept, or fetched and kept when there is none."""
    raw = _raw(address)
    name = _FILE_NAME.fullmatch(raw.rsplit('/', 1)[-1])
    if not name or name[1] == '__init__':
        raise NotAPlugin('Not the name of a plugin')
    kept = place(address, cache_dir)
    try:
        return name[1], _checked(name[1], kept.read_bytes())
    except (OSError, NotAPlugin):
        pass
    source = _fetch(raw)
    checked = _checked(name[1], source)
    keep(kept, source)
    return name[1], checked


def keep(place, data):
    """Writes [data] to [place], unless its site was removed while it was being read. The list is looked at after the
    writing, and is written before what is not on it is deleted, so a removed site's file never outlives both."""
    try:
        place.parent.mkdir(parents=True, exist_ok=True)
        written, part = tempfile.mkstemp(dir=place.parent, suffix='.part')
        with os.fdopen(written, 'wb') as file:
            file.write(data)
        os.replace(part, place)
        if place.name not in _listed(place.parent, place.name):
            place.unlink(missing_ok=True)
    except OSError:
        pass  # a full disk: it is read again the next time


def list_only(names, folder):
    """Forgets every file in [folder] but those called [names], and keeps any other from being written again."""
    try:
        folder.mkdir(parents=True, exist_ok=True)
        written, part = tempfile.mkstemp(dir=folder, prefix='listed-', suffix='.part')
        with os.fdopen(written, 'w', encoding='utf-8') as file:
            json.dump(sorted(names), file)
        os.replace(part, folder / LIST)
    except OSError:
        pass
    for file in folder.glob('*'):
        if not file.name.startswith('listed') and file.name not in names:
            file.unlink(missing_ok=True)


def _listed(folder, name):
    try:
        return json.loads((folder / LIST).read_text('utf-8'))
    except (OSError, ValueError):
        return [name]  # no list was made yet, or the cache was cleared


def place(address, cache_dir):
    """Where the plugin at [address] is kept: with what is remembered of the person's sites."""
    return Path(cache_dir or tempfile.gettempdir()) / 'sites' / f'{hashlib.sha256(address.encode()).hexdigest()[:32]}.py'


def _raw(address):
    """The file itself, for its page on GitHub or its own address; None for any other address."""
    parts = urlsplit(address)
    steps = parts.path.strip('/').split('/')
    if parts.scheme != 'https' or not parts.path.endswith('.py'):
        return None
    host = parts.netloc.lower()
    if host == 'raw.githubusercontent.com' and len(steps) >= 4:
        return f'{_RAW}/{"/".join(steps)}'
    if host in ('github.com', 'www.github.com') and len(steps) >= 5 and steps[2] in ('blob', 'raw'):
        return f'{_RAW}/{"/".join(steps[:2] + steps[3:])}'
    return None


def _fetch(address):
    with requests.get(address, headers=s._HEADERS, timeout=(5, 15), stream=True, allow_redirects=False) as answer:
        if answer.status_code == 404:
            raise NotAPlugin('There is no such file')
        if answer.status_code != 200:
            raise s._Refused(answer.status_code)
        source = b''
        for piece in answer.iter_content(65536):
            source += piece
            if len(source) > _MOST_BYTES:
                raise NotAPlugin('Too long for a plugin')
    return source


def _checked(name, source):
    """[source], if it is Python with a class called [name] that can `search`. Nothing of it is run."""
    try:
        tree = ast.parse(source)
        fits = any(isinstance(part, ast.ClassDef) and part.name == name
                   and any(isinstance(does, ast.FunctionDef) and does.name == 'search' for does in part.body)
                   for part in tree.body)
        if fits:
            compile(tree, f'{name}.py', 'exec')
            return source
    except (SyntaxError, ValueError, RecursionError, MemoryError) as error:
        raise NotAPlugin('Not Python this engine can run') from error
    raise NotAPlugin(f'No class {name} with a search')


# --- Running one in a box --------------------------------------------------------------------------------------------


class Pages:
    """The pages one search by one plugin asks for: its only way out of the box. They are fetched from the internet alone,
    never the person's own network, with nothing of the person's; so many, so large and for so long."""
    MOST = 60
    MOST_BYTES = 8_000_000
    MOST_SENT = 100_000

    def __init__(self, seconds):
        self.failure = None
        self._seconds = seconds
        self._until = None
        self._left = Pages.MOST
        # Refuses any server that is not on the internet, wherever it was sent on from; its cookies go with the search
        self._session = s._public_session()
        self._session.trust_env = False  # nor a password or a proxy this computer keeps

    def answer(self, asked):
        """What the plugin is told for [asked], JSON as `runner.py` writes it: how long the next part is (4 bytes), that
        part (JSON: `status`, `reason`, `headers` and `url`, or an `error`), then the page. Never raises."""
        try:
            about, body = self._fetch(json.loads(asked))
        except requests.RequestException as error:
            self.failure = requests.ConnectionError(str(error)[:200])
            about, body = {'error': 'It could not be reached'}, b''
        except Exception as error:  # what is asked is a stranger's: anything may be in it
            about, body = {'error': str(error)[:200]}, b''
        about = json.dumps(about).encode()
        return len(about).to_bytes(4, 'big') + about + body

    def _fetch(self, asked):
        if self._until is None:
            self._until = time.monotonic() + self._seconds
        if self._left <= 0 or time.monotonic() > self._until:
            raise ValueError('It asks for too much')
        self._left -= 1
        url, method = str(asked['url']), asked.get('method')
        sent = base64.b64decode(asked['data']) if asked.get('data') is not None else None
        if method not in ('GET', 'POST') or len(sent or b'') > Pages.MOST_SENT:
            raise ValueError('Pages can only be read')
        headers = {**s._HEADERS, **{str(name): str(value) for name, value in dict(asked.get('headers') or {}).items()
                                    if str(name).lower() not in _OURS}}
        for _ in range(6):
            with self._session.request(method, url, data=sent, headers=headers, timeout=_REQUEST_SECONDS, stream=True,
                                       allow_redirects=False) as page:
                if not page.is_redirect:
                    return self._read(page, url)
                url = urljoin(url, page.headers['Location'])
                if page.status_code not in (307, 308):
                    method, sent = 'GET', None
        raise ValueError('It is sent on for ever')

    def _read(self, page, url):
        if page.status_code >= 400:
            self.failure = s._Refused(page.status_code)
        body = b''
        for piece in page.iter_content(65536):
            body += piece
            if len(body) > Pages.MOST_BYTES or time.monotonic() > self._until + _REQUEST_SECONDS:
                raise ValueError('Too long a page')
        # It is unpacked already, and whole
        headers = {name: value for name, value in page.headers.items()
                   if name.lower() not in ('content-encoding', 'content-length', 'transfer-encoding')}
        return {'status': page.status_code, 'reason': page.reason or '', 'headers': headers, 'url': url}, body


# What a request says of itself, which is not the plugin's to say
_OURS = ('host', 'connection', 'content-length', 'transfer-encoding', 'accept-encoding', 'proxy-authorization')


class _Boxed:
    """One search by one plugin in [box], whose `run` gives JSON: the `rows` told, and `over`, null when the plugin came to
    its end or else what became of it ("late" when it had to be stopped)."""

    def __init__(self, box, name, source, query):
        self.rows = []
        self.failure = None
        self._asked = (box, name, importlib.util.decode_source(source), query)

    def wait(self):
        box, name, source, query = self._asked
        pages = Pages(SECONDS)
        answer = json.loads(str(box.run(name, source, query, pages)))
        self.rows = [row for row in answer.get('rows') or () if isinstance(row, dict)][:MOST_ROWS]
        over = answer.get('over')
        if over == 'late':
            self.failure = pages.failure or requests.Timeout('The plugin took too long')
        else:
            self.failure = pages.failure or (ValueError(str(over)[:300]) if over else None)


# --- Running one without ----------------------------------------------------------------------------------------------


# For Chaya for Windows, until it has a box too: the plugin runs in the engine, and the window says so before one is added
UNBOXED = 'unboxed'


class _Run:
    """One search by one plugin, on a thread of its own: whatever it does or raises, the engine goes on."""

    def __init__(self, name, source, query):
        self.rows = []
        self.failure = None
        self.until = time.monotonic() + SECONDS
        self._over = False
        self._thread = threading.Thread(target=self._search, args=(name, source, query), daemon=True)
        self._thread.start()

    def wait(self):
        self._thread.join(max(0, self.until - time.monotonic()))
        self._over = True
        if self._thread.is_alive() and not self.rows:
            self.failure = self.failure or requests.Timeout('The plugin took too long')

    def _search(self, name, source, query):
        try:
            modules = _modules(self)

            def find_module(wanted, *rest, **more):
                return modules.get(wanted) or builtins.__import__(wanted, *rest, **more)

            # What it prints would end up among the program's own answer
            known = {**vars(builtins), '__import__': find_module, 'print': lambda *said, **how: None}
            space = {'__name__': name, '__builtins__': known, '__file__': f'{name}.py'}
            exec(compile(source, f'{name}.py', 'exec'), space)
            engine = space[name]()
            # As qBittorrent calls it: the words escaped, and a category only for one that has them
            if hasattr(engine, 'supported_categories'):
                engine.search(quote(query), 'all')
            else:
                engine.search(quote(query))
        except _Over:
            pass
        except BaseException as error:  # a stranger's program: even its exit() must not be the engine's
            self.failure = self.failure or ValueError(f'{type(error).__name__} in the plugin')

    def going(self):
        if self._over:
            raise _Over

    def tell(self, row):
        self.going()
        if len(self.rows) >= MOST_ROWS:
            raise _Over
        self.rows.append(dict(row))

    def retrieve(self, url, custom_headers=None, request_data=None, ssl_context=None, unescape_html_entities=True):
        """`helpers.retrieve_url`: the page as text, or "" when it cannot be had, which is kept as the reason."""
        self.going()
        request = urllib.request.Request(url, request_data, {**s._HEADERS, **(custom_headers or {})})
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
                                             urllib.request.HTTPSHandler(context=ssl_context))
        try:
            with opener.open(request, timeout=_REQUEST_SECONDS) as answer:
                body, charset = answer.read(), answer.headers.get_content_charset() or 'utf-8'
            if body[:2] == b'\x1f\x8b':
                body = gzip.decompress(body)
        except urllib.error.HTTPError as error:
            self.failure = s._Refused(error.code)
            return ''
        except OSError as error:
            self.failure = requests.ConnectionError(str(error))
            return ''
        self.going()
        try:
            text = body.decode(charset, 'replace')
        except LookupError:
            text = body.decode('utf-8', 'replace')
        return html.unescape(text) if unescape_html_entities else text


def _modules(run):
    """The modules qBittorrent's plugins expect beside them, for [run] alone."""
    helpers, printer = ModuleType('helpers'), ModuleType('novaprinter')
    helpers.retrieve_url = run.retrieve
    helpers.htmlentitydecode = html.unescape
    helpers.headers = dict(s._HEADERS)
    helpers.download_file = _downloads_nothing
    printer.prettyPrinter = run.tell
    printer.anySizeToBytes = _size
    return {'helpers': helpers, 'novaprinter': printer}


def _downloads_nothing(*_):
    raise NotImplementedError('Chaya downloads no torrents')


# --- What it found ---------------------------------------------------------------------------------------------------


def _result(row, words):
    """[row], as a plugin tells it, as a result; None when it is not like [words] or leads nowhere."""
    name = ' '.join(html.unescape(str(row.get('name') or '')[:_LONGEST_NAME]).split())
    link, about = str(row.get('link') or '').strip(), str(row.get('desc_link') or '').strip()
    points = s.score(words, name)
    if points < s.LOWEST_SCORE:
        return None
    kind = torrents._kind_of(name)
    facts = {'size': _size(row.get('size')), 'date': s.date_of(_count(row.get('pub_date')) or row.get('pub_date'))}
    if link.startswith('magnet:?'):
        result = s._result(name, link, 'mine', points, kind=kind, link=True, folder=about if _is_web(about) else None, **facts)
    elif _is_web(link) and urlsplit(link).path.endswith('.torrent'):
        # The small file a torrent app opens, which Chaya can save; its size is not the torrent's
        result = s._result(f'{name}.torrent', link, 'mine', points, kind=kind, folder=about if _is_web(about) else None,
                           date=facts['date'])
    else:
        page = next((address for address in (about, link) if _is_web(address)), None)
        if not page:
            return None
        result = s._result(name, page, 'mine', points, kind=kind, link=True, page=True, **facts)
    site = urlsplit(str(row.get('engine_url') or '')).hostname or urlsplit(about).hostname or ''
    return {**result, 'host': site.removeprefix('www.') or result['host'], 'seeds': _count(row.get('seeds')),
            'leeches': _count(row.get('leech'))}


def _is_web(address):
    """Whether [address] is a page on the internet, as far as it says itself: a row must not name the person's router. The
    name's own address is looked up only as it is opened: hundreds of rows would take too long."""
    if not address.startswith(('https://', 'http://')) or len(address) > _LONGEST_ADDRESS:
        return False
    host = (urlsplit(address).hostname or '').rstrip('.')
    try:
        return s._on_the_internet(ipaddress.ip_address(host))
    except ValueError:
        return '.' in host and not host.endswith(('.localhost', '.local', '.internal', '.home.arpa'))


def _size(said):
    """`novaprinter.anySizeToBytes`: "1.5 GB" as bytes; None when it is not known."""
    if isinstance(said, (int, float)):
        return round(said) if said > 0 else None
    fits = _SIZE.match(str(said or ''))
    if not fits:
        return None
    return round(float(fits[1].replace(',', '')) * 1024 ** ' KMGT'.index(fits[2].upper() or ' ')) or None


def _count(said):
    try:
        return max(0, int(said)) if int(said) >= 0 else None
    except (TypeError, ValueError):
        return None

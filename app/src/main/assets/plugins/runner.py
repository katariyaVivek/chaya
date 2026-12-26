"""Runs one search plugin of qBittorrent's kind inside the box (worker.js; on Windows, `chaya_engine/box.py`): Python in WebAssembly, with no files, no
network and no threads. Gives the plugin the two modules qBittorrent does, `helpers` and `novaprinter`, and has every
way it may ask for a page (`retrieve_url`, `urllib`) ask Chaya instead.

Nothing here keeps the plugin in: the box does. This only makes the plugin work.
"""
import sys
from types import ModuleType


class _Nothing:
    """Whatever is asked of a module that is not here."""

    def __call__(self, *_, **__):
        return self

    def __getattr__(self, name):
        if name.startswith('__'):
            raise AttributeError(name)
        return self


# Windows' box has Python without these. Plugins import them for connections and packed pages, both of which are Chaya's
# to see to; put here before `urllib`, which looks for them too.
for missing in ('ssl', 'zlib'):
    try:
        __import__(missing)
    except ImportError:
        sys.modules[missing] = module = ModuleType(missing)
        module.__getattr__ = _Nothing().__getattr__
        module.SSLError = module.error = OSError

import base64
import concurrent.futures
import email.message
import html
import io
import json
import re
import threading
import urllib.error
import urllib.request
import urllib.response
from urllib.parse import quote

import _chaya

_SIZE = re.compile(r'\s*(\d+(?:[.,]\d+)*)\s*([KMGT]?)', re.I)


# --- Pages -----------------------------------------------------------------------------------------------------------


def page(url, data=None, headers=None, method=None):
    """The answer at [url], as `urlopen` gives one; raises as `urlopen` does."""
    if isinstance(data, str):
        data = data.encode()
    elif data is not None and not isinstance(data, (bytes, bytearray)):
        data = b''.join(data)
    answer = _chaya.ask(json.dumps({
        'url': str(url), 'headers': {str(k): str(v) for k, v in (headers or {}).items()},
        'method': method or ('GET' if data is None else 'POST'),
        'data': None if data is None else base64.b64encode(data).decode(),
    }))
    about = json.loads(answer.about)
    if about.get('error') or 'status' not in about:
        raise urllib.error.URLError(about.get('error') or 'No answer')
    said = email.message.Message()
    for name, value in about['headers'].items():
        said[name] = value
    body = io.BytesIO(answer.body.to_bytes())
    if about['status'] >= 400:
        raise urllib.error.HTTPError(about['url'], about['status'], about['reason'], said, body)
    reply = urllib.response.addinfourl(body, said, about['url'], about['status'])
    reply.msg = reply.reason = about['reason']
    return reply


def _open(_opener, wanted, data=None, timeout=None):
    if isinstance(wanted, str):
        wanted = urllib.request.Request(wanted, data)
    elif data is not None:
        wanted.data = data
    headers = {**dict(getattr(_opener, 'addheaders', ())), **wanted.headers, **wanted.unredirected_hdrs}
    return page(wanted.full_url, wanted.data, headers, wanted.get_method())


def retrieve_url(url, custom_headers=None, request_data=None, ssl_context=None, unescape_html_entities=True):
    """`helpers.retrieve_url`: the page as text, or "" when it cannot be had."""
    try:
        reply = page(url, request_data, custom_headers)
    except OSError:
        return ''
    body = reply.read()
    try:
        text = body.decode(reply.headers.get_content_charset() or 'utf-8', 'replace')
    except LookupError:
        text = body.decode('utf-8', 'replace')
    return html.unescape(text) if unescape_html_entities else text


def download_file(*_, **__):
    raise NotImplementedError('A plugin only searches here')


# --- Threads: there are none, so what one would do is done at once -----------------------------------------------------


def _start(thread):
    thread._started.set()
    try:
        thread.run()
    except Exception:  # as in a thread: whoever started it goes on
        pass


class _Pool(concurrent.futures.Executor):
    def __init__(self, *_, **__):
        pass

    def submit(self, what, /, *args, **more):
        done = concurrent.futures.Future()
        try:
            done.set_result(what(*args, **more))
        except Exception as error:
            done.set_exception(error)
        return done


# --- The plugin's own modules ------------------------------------------------------------------------------------------


def size(said):
    """`novaprinter.anySizeToBytes`: "1.5 GB" as bytes; -1 when it is not known, as qBittorrent says it."""
    if isinstance(said, (int, float)):
        return round(said)
    fits = _SIZE.match(str(said or ''))
    return round(float(fits[1].replace(',', '')) * 1024 ** ' KMGT'.index(fits[2].upper() or ' ')) if fits else -1


def tell(row):
    _chaya.tell(json.dumps({'row': {str(name): value if isinstance(value, (int, float)) else str(value)
                                    for name, value in dict(row).items() if value is not None}}))


def _give(name, **what):
    module = ModuleType(name)
    vars(module).update(what)
    sys.modules[name] = module


def run(name, source, query):
    urllib.request.OpenerDirector.open = _open
    urllib.request.urlopen = lambda wanted, data=None, timeout=None, **_: _open(None, wanted, data)
    threading.Thread.start = _start
    threading.Thread.join = lambda thread, timeout=None: None
    threading.Thread.is_alive = lambda thread: False
    concurrent.futures.ThreadPoolExecutor = concurrent.futures.ProcessPoolExecutor = _Pool
    _give('helpers', retrieve_url=retrieve_url, htmlentitydecode=html.unescape, download_file=download_file,
          headers={'User-Agent': 'Mozilla/5.0'})
    _give('novaprinter', prettyPrinter=tell, anySizeToBytes=size)
    over = None
    try:
        _give(name)
        space = vars(sys.modules[name])
        space['__file__'] = f'{name}.py'
        exec(compile(source, f'{name}.py', 'exec'), space)
        engine = space[name]()
        # As qBittorrent calls it: the words escaped, and a category only for one that has them
        if hasattr(engine, 'supported_categories'):
            engine.search(quote(query), 'all')
        else:
            engine.search(quote(query))
    except BaseException as error:
        over = f'{type(error).__name__} in the plugin'
    _chaya.tell(json.dumps({'over': over}))


run(plugin['name'], plugin['source'], plugin['query'])  # noqa: F821 (given by the box)

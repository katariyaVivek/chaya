"""Search plugins of qBittorrent's kind, added by their address on GitHub: which are taken, how one is asked, and that
nothing one does can stop the engine. A local server stands in for GitHub and for the sites they search."""
import importlib
import json
import subprocess
import sys
import time
from pathlib import Path

import pytest

from test_search import Web, names

FILE = 'https://github.com/someone/plugins/blob/main/engines/moonsite.py'
HASH = 'AB' * 20

# As qBittorrent's own are written: `helpers` and `novaprinter` at the top, a threaded detail or two
PLUGIN = '''# VERSION: 1.2
from concurrent.futures import ThreadPoolExecutor
from html.parser import HTMLParser
from helpers import download_file, retrieve_url
from novaprinter import prettyPrinter
import json

class moonsite(object):
    url = 'WEB'
    name = 'Moon site'
    supported_categories = {'all': '0', 'movies': '1'}

    def download_torrent(self, info):
        print(download_file(info))

    def search(self, what, cat='all'):
        print('looking')
        for row in json.loads(retrieve_url(f'{self.url}/api?q={what}&cat={self.supported_categories[cat]}')):
            with ThreadPoolExecutor() as pool:
                pool.submit(prettyPrinter, {'engine_url': self.url, 'leech': '2', **row})
'''


@pytest.fixture
def web(monkeypatch, tmp_path):
    web = Web()
    web.search = importlib.import_module('chaya_engine.search')
    web.own = importlib.import_module('chaya_engine.own_sites')
    web.plugins = importlib.import_module('chaya_engine.plugins')
    web.cache = str(tmp_path)
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: True)
    monkeypatch.setattr(web.plugins, '_RAW', web.address)
    monkeypatch.setenv('NO_PROXY', '127.0.0.1')
    monkeypatch.setenv('no_proxy', '127.0.0.1')
    yield web
    web.server.shutdown()
    web.server.server_close()


def publish(web, source=PLUGIN, name='moonsite'):
    web.pages[f'/someone/plugins/main/engines/{name}.py'] = (200, {}, source.replace('WEB', web.address).encode())
    return FILE.replace('moonsite', name)


def ask(web, *sites, words='moon', kind=None, newest=False):
    return json.loads(web.search.search('mine', words, kind, web.cache, newest, list(sites)))


def status(web, *sites):
    return [(site['plugin'], site['problem']) for site in json.loads(web.own.status(list(sites), web.cache))['sites']]


def test_a_plugin_is_asked_as_qbittorrent_asks_it_and_its_rows_are_results(web, capfd):
    web.json('/api', [
        {'name': 'Moon &amp; stars 1080p', 'link': f'magnet:?xt=urn:btih:{HASH}', 'size': '1.5 GB', 'seeds': '7', 'pub_date': '1700000000',
         'desc_link': 'https://moon.example/1'},
        {'name': 'Moon talk', 'link': f'{web.address}/get/1.torrent', 'size': '3 MB', 'seeds': 1, 'pub_date': -1},
        {'name': 'Moon page', 'link': 'https://moon.example/download.php?id=3', 'desc_link': 'https://moon.example/3', 'size': -1, 'seeds': -1},
        {'name': 'Something else', 'link': 'magnet:?xt=urn:btih:cc', 'size': 1, 'seeds': 1},
        {'name': 'Moon with nowhere to go', 'link': 'javascript:1', 'size': 1, 'seeds': 1},
    ])
    results = {result['name']: result for result in ask(web, publish(web), words='moon')['results']}
    assert sorted(results) == ['Moon & stars 1080p', 'Moon page', 'Moon talk.torrent']
    film, file, page = results['Moon & stars 1080p'], results['Moon talk.torrent'], results['Moon page']
    assert (film['link'], film['page'], film['size'], film['seeds'], film['leeches'], film['date'], film['kind'], film['host']) == \
        (True, False, 1610612736, 7, 2, 1700000000, 'video', '127.0.0.1')
    assert (file['link'], file['size'], file['date'], file['kind']) == (False, None, None, 'other')
    assert (page['url'], page['page'], page['size'], page['seeds']) == ('https://moon.example/3', True, None, None)
    assert [request['query'] for request in web.asked_for('/api')] == [{'q': ['moon'], 'cat': ['0']}]
    assert capfd.readouterr().out == ''  # what it prints is not the engine's answer

    assert names(ask(web, FILE, words='moon', kind='video')['results']) == ['Moon & stars 1080p']


def test_the_words_reach_it_escaped(web):
    web.json('/api', [])
    assert ask(web, publish(web), words='the moon & me')['results'] == []
    assert web.asked_for('/api')[0]['query']['q'] == ['the moon & me']


def test_a_torrent_two_plugins_list_shows_once_with_the_most_seeds(web):
    rows = [{'name': 'Moon', 'link': f'magnet:?xt=urn:btih:{HASH}&dn=a', 'size': 1, 'seeds': 3}]
    web.json('/api', rows)
    web.json('/other', [{**rows[0], 'link': f'magnet:?dn=b&xt=urn:btih:{HASH.lower()}', 'seeds': 9}])
    other = publish(web, PLUGIN.replace('moonsite', 'othersite').replace('/api', '/other'), 'othersite')
    assert [result['seeds'] for result in ask(web, publish(web), other)['results']] == [9]


def test_a_slow_file_does_not_lose_the_others_of_its_plugin(web):
    rows = [{'name': f'Moon {n}', 'link': f'http://127.0.0.1:1/{n}.torrent', 'size': 1, 'seeds': 1} for n in range(3)]
    web.json('/api', rows)
    assert sorted(names(ask(web, publish(web))['results'])) == ['Moon 0.torrent', 'Moon 1.torrent', 'Moon 2.torrent']


def test_a_plugin_is_fetched_once_and_forgotten_with_its_address(web):
    web.json('/api', [])
    address = publish(web)
    path = '/someone/plugins/main/engines/moonsite.py'
    assert status(web, address) == [(True, None)]
    web.pages[path] = (200, {}, b'raise SystemExit')  # what its author does later changes nothing here
    assert ask(web, address)['results'] == []
    assert len(web.asked_for(path)) == 1
    assert status(web) == []
    assert not list(Path(web.cache, 'sites').glob('*.py'))
    assert status(web, address) == [(True, 'not_a_plugin')]


@pytest.mark.parametrize('source', [
    'class moonsite:\n    def search(self, what):', 'class another:\n    def search(self, what): pass',
    'class moonsite:\n    pass', '<html>Not found</html>', 'x = "' + 'a' * 1_000_001 + '"', '\0'])
def test_what_is_no_plugin_is_neither_run_nor_kept(web, source):
    address = publish(web, "open('ran', 'w')\n" + source)
    assert status(web, address) == [(True, 'not_a_plugin')]
    assert ask(web, address)['error']['kind'] == 'unavailable'
    assert not list(Path(web.cache).rglob('*.py'))


def test_only_a_python_file_on_github_is_a_plugin(web):
    is_plugin = web.plugins.is_plugin
    assert is_plugin(FILE) and is_plugin(FILE.replace('github', 'GitHub')) and is_plugin('https://raw.githubusercontent.com/a/b/main/c.py')
    assert is_plugin('https://raw.githubusercontent.com/a/b/refs/heads/main/c.py')
    for other in ('https://raw.githubusercontent.com.evil.example/a/b/main/c.py', 'https://evil.example/a/b/blob/main/c.py',
                  'https://github.com@evil.example/a/b/blob/main/c.py', 'http://github.com/a/b/blob/main/c.py',
                  'https://github.com/a/b', 'https://github.com/a/b/blob/main/c.txt', 'https://github.com/a/b/issues/c.py'):
        assert not is_plugin(other), other
    assert status(web, 'https://github.com/a/b/blob/main/not-a-name.py', 'https://github.com/a/b/blob/main/__init__.py') == \
        [(True, 'not_a_plugin')] * 2


def test_github_out_of_reach_is_told_from_a_file_that_is_not_there(web, monkeypatch):
    assert status(web, FILE) == [(True, 'not_a_plugin')]
    web.pages['/someone/plugins/main/engines/moonsite.py'] = (429, {}, b'')
    assert status(web, FILE) == [(True, 'rate_limited')]
    monkeypatch.setattr(web.plugins, '_RAW', 'http://127.0.0.1:1')
    assert status(web, FILE) == [(True, 'network')]
    assert ask(web, FILE)['error']['kind'] == 'network'


@pytest.mark.parametrize('body, kind', [
    ('raise RuntimeError("no")', 'unavailable'), ('import sys; sys.exit(3)', 'unavailable'), ('exit()', 'unavailable'),
    ('retrieve_url("WEB/gone")', 'unavailable'), ('retrieve_url("http://127.0.0.1:1/")', 'network'),
    ('prettyPrinter(None)', 'unavailable'), ('import a_module_nobody_has', 'unavailable')])
def test_whatever_a_plugin_does_the_engine_answers(web, body, kind):
    source = f'''from helpers import retrieve_url
from novaprinter import prettyPrinter
class moonsite:
    def search(self, what):
        {body}
'''
    assert ask(web, publish(web, source))['error']['kind'] == kind


def test_a_plugin_that_never_ends_is_left_behind_with_what_it_found(web, monkeypatch):
    monkeypatch.setattr(web.plugins, 'SECONDS', 0.3)
    source = '''from novaprinter import prettyPrinter
import time, threading
ended = threading.Event()
class moonsite:
    def search(self, what):
        try:
            n = 0
            while True:
                n += 1
                prettyPrinter({'name': f'Moon {n}', 'link': f'magnet:?xt=urn:btih:{n}', 'size': 1, 'seeds': 1})
                time.sleep(0.05)
        finally:
            open(FILE, 'w').close()
'''.replace('FILE', repr(str(Path(web.cache, 'ended'))))
    started = time.monotonic()
    assert 'Moon 1' in names(ask(web, publish(web, source))['results'])
    assert time.monotonic() - started < 5
    until = time.monotonic() + 5
    while not Path(web.cache, 'ended').exists() and time.monotonic() < until:
        time.sleep(0.02)
    assert Path(web.cache, 'ended').exists()  # and it stopped when it next told something


def test_the_program_ends_with_its_answer_though_a_plugin_goes_on(web, tmp_path):
    """The engine as Windows runs it (`desktop/engine/run.py`): a plugin's own threads must not hold it open."""
    source = '''import time
from concurrent.futures import ThreadPoolExecutor
class moonsite:
    def search(self, what):
        ThreadPoolExecutor(1).submit(time.sleep, 60)
'''
    kept = web.plugins.place(FILE, web.cache)
    kept.parent.mkdir(parents=True)
    kept.write_text(source)
    root = Path(__file__).parents[4]
    engine = tmp_path / 'engine'
    engine.mkdir()
    (engine / 'run.py').write_bytes((root / 'desktop/engine/run.py').read_bytes())
    code = f'import sys, runpy; sys.path[:0] = {sys.path!r}; sys.argv = sys.argv[1:]; runpy.run_path(sys.argv[0], run_name="__main__")'
    ran = subprocess.run([sys.executable, '-c', code, str(engine / 'run.py'), 'search', 'mine', '--cache', web.cache,
                          '--site', FILE, '--', 'moon'], capture_output=True, text=True, timeout=30)
    assert (ran.returncode, json.loads(ran.stdout.splitlines()[-1])) == (0, {'results': []}), ran.stderr

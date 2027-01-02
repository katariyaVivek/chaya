"""Search plugins of qBittorrent's kind, added by their address on GitHub: which are taken, how one is asked, and that
nothing one does can stop the engine. A local server stands in for GitHub and for the sites they search."""
import gzip
import importlib
import json
import sys
import time
from pathlib import Path

import pytest

from chaya_engine import box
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


RUNNER = Path(__file__).parents[2] / 'main/assets/plugins/runner.py'


@pytest.fixture
def web(monkeypatch, tmp_path):
    web = Web()
    web.search = importlib.import_module('chaya_engine.search')
    web.own = importlib.import_module('chaya_engine.own_sites')
    web.plugins = importlib.import_module('chaya_engine.plugins')
    web.cache = str(tmp_path)
    # Windows' box but for its walls, which `desktop/engine/test_box.py` and `PluginBoxOnDeviceTest` test: this Python runs it
    web.box = box.Box([sys.executable, '-c', box.INSIDE], RUNNER.read_text(encoding='utf-8'))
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
    return json.loads(web.search.search('mine', words, kind, web.cache, newest, list(sites), web.box))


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


@pytest.mark.parametrize('ending, over', [('sys.exit(3)', 'late'), ('sys.exit(1)', 'Its process ended'), ('print("[]")', 'TypeError'),
                                          ('print("moon")', 'JSONDecodeError'), ('print("9" * 400_000)', 'ValueError')])
def test_what_a_plugin_told_is_kept_however_its_process_ends(web, ending, over):
    program = f'''import json, sys
sys.stdin.buffer.read(int.from_bytes(sys.stdin.buffer.read(4), 'big'))
print(json.dumps({{'row': {GOOD!r}}}), flush=True)
{ending}'''
    answer = json.loads(box.Box([sys.executable, '-c', program], '').run('moonsite', '', 'moon', None))
    assert answer['rows'] == [GOOD] and over in answer['over']


@pytest.mark.parametrize('said', ['{"row": {"name": ' + '[' * 100_000 + ']' * 100_000 + '}}', '{"row": ' + '[' * 900 + ']' * 900 + '}', '{"row": {"name": {"a": 1}}}',
                                  '{"over": ' + '[' * 100_000 + ']' * 100_000 + '}', '{"over": [[1]]}', '{"ask": ' + '[' * 900 + ']' * 900 + '}', '{"row": 7}'],
                         ids=['deep row', 'less deep row', 'nested row', 'deep over', 'nested over', 'nested ask', 'no row'])
def test_what_no_plugin_says_costs_only_that_plugin(web, said, tmp_path):
    (tmp_path / 'said').write_text(json.dumps({'row': GOOD}) + '\n' + said + '\n')
    program = f"print(open({str(tmp_path / 'said')!r}).read(), end='', flush=True)"
    pages = web.plugins.Pages(20)
    answer = json.loads(box.Box([sys.executable, '-c', program], '').run('moonsite', '', 'moon', pages))
    assert answer['rows'] == [GOOD] and 'It said what no plugin says' in answer['over']


def test_one_that_floods_is_ended_with_as_many_rows_as_are_taken(web):
    program = 'while True: print(\'{"row": {}}\', flush=True)'
    answer = json.loads(box.Box([sys.executable, '-c', program], '').run('moonsite', '', 'moon', None))
    assert (len(answer['rows']), answer['over']) == (box.MOST_ROWS, None)


def test_a_process_that_cannot_end_is_ended(web, monkeypatch):
    monkeypatch.setattr(box, 'START_SECONDS', 0.5)
    monkeypatch.setattr(box, 'SECONDS', 0)
    started = time.monotonic()
    answer = json.loads(box.Box([sys.executable, '-c', 'import time; time.sleep(60)'], '').run('moonsite', '', 'moon', None))
    assert answer == {'rows': [], 'over': 'Its process ended'} and time.monotonic() - started < 20


def test_a_plugin_stopped_with_nothing_found_took_too_long(web):
    address = publish(web)
    web.box = Says('{"rows": [], "over": "late"}')
    assert ask(web, address)['error']['kind'] == 'network'


def test_an_engine_that_carries_no_box_runs_no_plugin(web):
    assert box.here(web.cache) is None


# --- In the box ------------------------------------------------------------------------------------------------------


def test_without_a_box_no_plugin_is_run(web):
    web.json('/api', [{'name': 'Moon', 'link': f'magnet:?xt=urn:btih:{HASH}', 'size': 1, 'seeds': 1}])
    address = publish(web)
    assert ask(web, address)['results']
    web.box = None
    assert ask(web, address)['error']['kind'] == 'unavailable'


def test_a_plugin_that_asks_for_pages_in_its_own_way_is_answered(web):
    """As the suggested plugin does, with `urllib` rather than qBittorrent's helper."""
    web.pages['/form'] = lambda request: (200, {}, json.dumps([request['method'], request['raw'].decode()]).encode())
    web.pages['/moved'] = (302, {'Location': '/api'}, b'')
    web.json('/api', ['Moon', 'and stars'])
    source = '''import json, threading, urllib.error, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from novaprinter import prettyPrinter
class moonsite:
    def tell(self, name):
        prettyPrinter({'name': f'Moon {name}', 'link': 'magnet:?xt=urn:btih:' + str(name), 'size': 1, 'seeds': 1})
    def search(self, what):
        request = urllib.request.Request('WEB/moved', headers={'Accept': 'application/json'})
        with urllib.request.urlopen(request, timeout=30) as answer:
            self.tell(json.loads(answer.read().decode('utf-8'))[1])
        self.tell(json.loads(urllib.request.urlopen('WEB/form', urllib.parse.urlencode({'q': what}).encode()).read()))
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor())
        opener.addheaders = [('User-agent', 'moon')]
        self.tell(opener.open('WEB/api').status)
        try:
            urllib.request.urlopen('WEB/gone')
        except urllib.error.HTTPError as error:
            self.tell(error.code)
        with ThreadPoolExecutor(4) as pool:
            for done in as_completed([pool.submit(str.upper, word) for word in ('a', 'b')]):
                self.tell(done.result())
        thread = threading.Thread(target=self.tell, args=('thread',))
        thread.start()
        thread.join()
'''
    found = sorted(names(ask(web, publish(web, source))['results']))
    assert found == sorted(['Moon and stars', "Moon ['POST', 'q=moon']", 'Moon 200', 'Moon 404', 'Moon A', 'Moon B', 'Moon thread'])


@pytest.fixture
def pages(web):
    def answer(url, method='GET', pages=web.plugins.Pages(20), **more):
        said = pages.answer(json.dumps({'url': url, 'method': method, **more}))
        start = 4 + int.from_bytes(said[:4], 'big')
        return json.loads(said[4:start]), said[start:]
    return answer


def test_a_plugin_is_given_pages_of_the_internet_alone(web, pages, monkeypatch):
    web.pages['/api'] = (200, {'Content-Type': 'text/plain'}, b'moon')
    about, page = pages(f'{web.address}/api')
    assert (about['status'], about['headers']['Content-Type'], page) == (200, 'text/plain', b'moon')
    # As it is outside this test, where the server is on this computer
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: address.is_global)
    seen = len(web.asked_for('/api'))
    for address in (f'{web.address}/api', 'http://localhost/api', 'http://192.168.1.1/', 'http://169.254.169.254/', 'http://[::1]/',
                    'http://2130706433/', 'file:///etc/passwd', 'ftp://example.org/', 'data:,moon', 'content://com.chaya.app/', ''):
        about, page = pages(address)
        assert ('error' in about, page) == (True, b''), address
    assert len(web.asked_for('/api')) == seen


def test_a_page_that_leads_onto_the_persons_network_is_not_followed(web, pages, monkeypatch):
    web.pages['/router'] = (200, {}, b'secret')
    web.pages['/away'] = (302, {'Location': web.address.replace('127.0.0.1', '127.0.0.2') + '/router'}, b'')
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: str(address) == '127.0.0.1')
    about, page = pages(f'{web.address}/away')
    assert ('error' in about, page, web.asked_for('/router')) == (True, b'', [])


def test_a_plugin_is_not_given_pages_without_end(web, pages, monkeypatch):
    web.pages['/api'] = (200, {}, b'moon')
    web.pages['/long'] = (200, {}, b'x' * 3000)
    web.pages['/round'] = (302, {'Location': '/round'}, b'')
    monkeypatch.setattr(web.plugins.Pages, 'MOST_BYTES', 2000)
    monkeypatch.setattr(web.plugins.Pages, 'MOST', 4)
    one = web.plugins.Pages(20)
    assert pages(f'{web.address}/long', pages=one) == ({'error': 'Too long a page'}, b'')
    assert 'error' in pages(f'{web.address}/round', pages=one)[0]
    assert [pages(f'{web.address}/api', pages=one)[1] for _ in range(3)] == [b'moon', b'moon', b'']
    late = web.plugins.Pages(-1)
    assert 'error' in pages(f'{web.address}/api', pages=late)[0]


def test_a_page_is_asked_for_with_nothing_the_computer_keeps(web, tmp_path, monkeypatch):
    kept = tmp_path / 'netrc'
    kept.write_text('machine 127.0.0.1 login me password secret')
    monkeypatch.setenv('NETRC', str(kept))
    web.pages['/api'] = (200, {}, b'moon')
    web.plugins.Pages(20).answer(json.dumps({'url': f'{web.address}/api', 'method': 'GET'}))
    assert 'Authorization' not in web.asked_for('/api')[0]['headers']


def test_a_page_packed_once_more_than_it_says_is_unpacked_but_not_without_end(web, pages, monkeypatch):
    web.pages['/api'] = (200, {}, gzip.compress(b'moon' * 1000))
    assert pages(f'{web.address}/api')[1] == b'moon' * 1000
    monkeypatch.setattr(web.plugins.Pages, 'MOST_BYTES', 2000)
    assert pages(f'{web.address}/api')[1] == b'moon' * 500


def test_a_plugin_can_only_read(web, pages):
    web.pages['/api'] = lambda request: (200, {}, json.dumps(request['headers']).encode())
    assert 'error' in pages(f'{web.address}/api', method='DELETE')[0]
    assert 'error' in pages(f'{web.address}/api', method='POST', data='A' * 200_000)[0]
    assert web.asked_for('/api') == []
    said = {name.lower(): value for name, value in json.loads(pages(f'{web.address}/api', headers={'Host': 'router', 'X-Moon': '1'})[1]).items()}
    assert (said['host'], said['x-moon']) == (web.address.removeprefix('http://'), '1')


@pytest.mark.parametrize('asked', ['', '[]', 'null', '{"url": 1}', '{"url": "http://[", "method": "GET"}', '{"url": {}, "method": []}',
                                   '{"url": "https://example.org", "method": "GET", "headers": 3}'])
def test_whatever_is_asked_there_is_an_answer(web, asked):
    said = web.plugins.Pages(20).answer(asked)
    assert 'error' in json.loads(said[4:])


class Says:
    """A plugin that has taken its box over: it says what it likes."""

    def __init__(self, said):
        self.said = said

    def run(self, *_):
        return self.said


GOOD = {'name': 'Moon', 'link': f'magnet:?xt=urn:btih:{HASH}', 'size': 1, 'seeds': 1}


@pytest.mark.parametrize('row', [
    {'name': 'Moon', 'link': {}}, {'name': ['Moon'], 'link': 'magnet:?x', 'seeds': [1], 'pub_date': {}}, 7, None, {},
    {'name': 'Moon', 'link': 'magnet:?x', 'seeds': float('inf'), 'size': float('nan')}, {'name': 'Moon ' * 300_000, 'link': 1},
    {'name': 'Moon', 'link': 'http://192.168.1.1/reboot'}, {'name': 'Moon', 'link': 'http://router.local/x.torrent'},
    {'name': 'Moon', 'link': 'http://localhost/'}, {'name': 'Moon', 'link': 'http://10.0.0.1/'}, {'name': 'Moon', 'link': 'http://['},
    {'name': 'Moon', 'link': 'http://127.1/x.torrent'}, {'name': 'Moon', 'link': 'http://127.1./reboot'},
    {'name': 'Moon', 'link': 'http://0177.0.0.1/reboot'}, {'name': 'Moon', 'link': 'http://0x7f.0.0.1/reboot'},
    {'name': 'Moon', 'link': 'http://08.0.0.1/reboot'}, {'name': 'Moon', 'link': 'http://example.123/reboot'},
    {'name': 'Moon', 'link': 'http://.127.1/reboot'}, {'name': 'Moon', 'link': 'http://example..com/reboot'},
    {'name': 'Moon', 'link': 'file:///etc/passwd'}, {'name': 'Moon', 'link': 'intent://x#Intent;end'}])
def test_a_row_no_honest_plugin_tells_leads_nowhere_and_costs_only_itself(web, monkeypatch, row):
    address = publish(web)
    web.plugins.load(address, web.cache)
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: address.is_global)
    web.box = Says(json.dumps({'rows': [row, GOOD], 'over': None}))
    links = {result['url'] for result in ask(web, address)['results']}
    assert GOOD['link'] in links and links <= {GOOD['link'], 'magnet:?x'}


@pytest.mark.parametrize('host', [
    '127.1', '127.1.', '192.168.1', '10.1', '169.254.43518',
    '0177.0.0.1', '0x7f.0.0.1', '0x7f.1',
    '08.0.0.1', '127.0.0.256', 'example.123', 'example.0x7f',
    '.127.1', 'example..com', 'a b.example',
])
def test_non_canonical_private_and_numeric_tld_hosts_are_dropped_every_way_in(web, monkeypatch, host):
    address = publish(web)
    web.plugins.load(address, web.cache)
    monkeypatch.setattr(web.search, '_on_the_internet', lambda addr: addr.is_global)
    bad_torrent = f'http://{host}/moon.torrent'
    bad_page = f'http://{host}/moon'
    bad_desc = f'http://{host}/about'
    rows = [
        {'name': 'Moon torrent', 'link': bad_torrent, 'size': 1, 'seeds': 1},
        {'name': 'Moon page', 'link': bad_page, 'size': 1, 'seeds': 1},
        {'name': 'Moon desc fallback', 'link': '', 'desc_link': bad_desc, 'size': 1, 'seeds': 1},
        {'name': 'Moon magnet', 'link': f'magnet:?xt=urn:btih:{HASH}', 'desc_link': bad_desc, 'size': 1, 'seeds': 1},
        {'name': 'Moon good torrent', 'link': 'https://moon.example/good.torrent', 'desc_link': bad_desc, 'size': 1, 'seeds': 1},
    ]
    web.box = Says(json.dumps({'rows': rows, 'over': None}))
    results = {result['name']: result for result in ask(web, address)['results']}
    assert sorted(results) == ['Moon good torrent.torrent', 'Moon magnet']
    assert results['Moon magnet']['folder'] is None
    assert results['Moon good torrent.torrent']['folder'] is None


@pytest.mark.parametrize('host', [
    'moon.example', '123.example.org', '1.1.1.1', '8.8.8.8', '[2606:4700:4700::1111]',
])
def test_public_domains_and_ips_pass_every_way_in(web, monkeypatch, host):
    address = publish(web)
    web.plugins.load(address, web.cache)
    monkeypatch.setattr(web.search, '_on_the_internet', lambda addr: addr.is_global)
    torrent_url = f'https://{host}/moon.torrent'
    page_url = f'https://{host}/moon'
    desc_url = f'https://{host}/about'
    rows = [
        {'name': 'Moon torrent', 'link': torrent_url, 'desc_link': desc_url, 'size': 1, 'seeds': 1},
        {'name': 'Moon page', 'link': page_url, 'size': 1, 'seeds': 1},
        {'name': 'Moon desc fallback', 'link': '', 'desc_link': desc_url, 'size': 1, 'seeds': 1},
        {'name': 'Moon magnet', 'link': f'magnet:?xt=urn:btih:{HASH}', 'desc_link': desc_url, 'size': 1, 'seeds': 1},
    ]
    web.box = Says(json.dumps({'rows': rows, 'over': None}))
    results = {result['name']: result for result in ask(web, address)['results']}
    assert sorted(results) == ['Moon desc fallback', 'Moon magnet', 'Moon page', 'Moon torrent.torrent']
    assert (results['Moon torrent.torrent']['url'], results['Moon torrent.torrent']['folder']) == (torrent_url, desc_url)
    assert (results['Moon page']['url'], results['Moon page']['page']) == (page_url, True)
    assert (results['Moon desc fallback']['url'], results['Moon desc fallback']['page']) == (desc_url, True)
    assert (results['Moon magnet']['url'], results['Moon magnet']['folder']) == (f'magnet:?xt=urn:btih:{HASH}', desc_url)


@pytest.mark.parametrize('said', ['', 'null', '[]', '{"rows": 3}', '{"rows": {"a": 1}}', '{"over": {"a": 1}}'])
def test_a_box_that_says_nonsense_is_a_plugin_without_an_answer(web, said):
    web.box = Says(said)
    answer = ask(web, publish(web))
    assert answer.get('results') == [] or answer['error']['kind'] == 'unavailable'


def test_plugin_download_blocks_local_refuses_redirects_and_ignores_proxy_and_netrc(web, monkeypatch, tmp_path, capsys):
    import requests
    from chaya_engine import cli
    from test_search import _start_local_server

    proxy, proxy_asked = _start_local_server('127.0.0.1', status_code=200, body=b'proxied')
    local, local_asked = _start_local_server('127.0.0.2', status_code=200, body=PLUGIN.encode())
    netrc = tmp_path / 'netrc'
    netrc.write_text('machine 127.0.0.1 login alice password secret\nmachine 127.0.0.2 login bob password secret\n')
    netrc.chmod(0o600)

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.delenv(name, raising=False)
        proxy_url = f'http://127.0.0.1:{proxy.server_port}'
        for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy'):
            monkeypatch.setenv(name, proxy_url)
        monkeypatch.setenv('NETRC', str(netrc))
        monkeypatch.setattr(web.search, '_on_the_internet', lambda address: str(address) == '127.0.0.1')

        # 1. Public download succeeds without proxy or netrc Authorization header, via both Chaquopy and CLI.
        address = publish(web)
        assert status(web, address) == [(True, None)]
        assert cli.main(['sites', '--cache', str(tmp_path / 'cli_ok'), '--site', address]) == 0
        cli_ok = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
        assert [(site['plugin'], site['problem']) for site in cli_ok['sites']] == [(True, None)]

        # 2. Redirect from public (127.0.0.1) to local (127.0.0.2) is refused (allow_redirects=False preserved).
        web.pages['/someone/plugins/main/engines/redirected.py'] = (
            302, {'Location': f'http://127.0.0.2:{local.server_port}/someone/plugins/main/engines/redirected.py'}, b'')
        with pytest.raises(web.search._Refused) as refused:
            web.plugins._fetch(f'{web.address}/someone/plugins/main/engines/redirected.py')
        assert refused.value.status == 302

        # 3. Direct local address is blocked by _PublicAdapter via _fetch, Chaquopy (own_sites.status), and CLI.
        with pytest.raises(requests.RequestException):
            web.plugins._fetch(f'http://127.0.0.2:{local.server_port}/someone/plugins/main/engines/localonly.py')
        monkeypatch.setattr(web.plugins, '_RAW', f'http://127.0.0.2:{local.server_port}')
        local_plugin = FILE.replace('moonsite', 'localonly')
        assert status(web, local_plugin) == [(True, 'network')]
        assert cli.main(['sites', '--cache', str(tmp_path / 'cli_local'), '--site', local_plugin]) == 0
        cli_local = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
        assert [(site['plugin'], site['problem']) for site in cli_local['sites']] == [(True, 'network')]

        # 4. Size limit (_MOST_BYTES) is still enforced.
        monkeypatch.setattr(web.plugins, '_RAW', web.address)
        web.pages['/someone/plugins/main/engines/huge.py'] = (200, {}, b'x' * (web.plugins._MOST_BYTES + 1))
        with pytest.raises(web.plugins.NotAPlugin):
            web.plugins._fetch(f'{web.address}/someone/plugins/main/engines/huge.py')

        assert proxy_asked == []
        assert local_asked == []
        assert web.asked and all('Authorization' not in req['headers'] for req in web.asked)
    finally:
        proxy.shutdown()
        proxy.server_close()
        local.shutdown()
        local.server_close()


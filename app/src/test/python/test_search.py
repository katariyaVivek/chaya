"""Finding files by name, against a local server standing in for every source: nothing here uses the internet."""
import importlib
import json
import socket
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlsplit

import pytest

from chaya_engine import cli, search


class Web:
    """The internet, as these tests have it: `pages[path]` is (status, headers, body) or a function of the request."""

    def __init__(self):
        self.pages = {}
        self.asked = []
        web = self

        class Handler(BaseHTTPRequestHandler):
            def answer(self):
                parts = urlsplit(self.path)
                body = self.rfile.read(int(self.headers.get('Content-Length') or 0))
                request = {'path': unquote(parts.path), 'query': parse_qs(parts.query), 'headers': dict(self.headers),
                           'method': self.command, 'raw': body,
                           'body': json.loads(body) if body.startswith((b'{', b'[')) else None}
                web.asked.append(request)
                page = web.pages.get(request['path'], (404, {}, b''))
                status, headers, content = page(request) if callable(page) else page
                self.send_response(status)
                for name, value in {'Content-Length': str(len(content)), **headers}.items():
                    self.send_header(name, value)
                self.end_headers()
                try:
                    self.wfile.write(content)
                except OSError:
                    pass  # the engine reads only a file's first byte

            do_GET = do_POST = answer

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.address = f'http://127.0.0.1:{self.server.server_port}'
        threading.Thread(target=self.server.serve_forever, args=(0.02,), daemon=True).start()

    def json(self, path, value):
        self.pages[path] = (200, {'Content-Type': 'application/json'}, json.dumps(value).encode())

    def file(self, path, size=1000, mime='video/mp4'):
        self.pages[path] = (206, {'Content-Type': mime, 'Content-Range': f'bytes 0-0/{size}'}, b'x')

    def asked_for(self, path):
        return [request for request in self.asked if request['path'] == path]


@pytest.fixture
def web(monkeypatch):
    web = Web()
    monkeypatch.setattr(search, 'ODCRAWLER', web.address + '/links')
    monkeypatch.setattr(search, 'ARCHIVE', web.address + '/ia')
    monkeypatch.setattr(search, 'EYEDEX', web.address + '/eyedex')
    monkeypatch.setattr(search, '_on_the_internet', lambda address: True)
    # Both stand-ins on this computer; one of the two spellings may be set where the tests run
    for name in ('NO_PROXY', 'no_proxy'):
        monkeypatch.setenv(name, '127.0.0.1,films.example')
    yield web
    web.server.shutdown()
    web.server.server_close()


def index_of(web, *paths):
    web.json('/links', {'hits': {'hits': [{'_source': {'url': web.address + path}} for path in paths]}})


def found(source, query, kind=None):
    answer = json.loads(search.search(source, query, kind))
    assert 'error' not in answer, answer
    return answer['results']


def names(results):
    return [result['name'] for result in results]


# --- Matching ---


@pytest.mark.parametrize('typed, name', [
    ('big buck buny', 'Big.Buck.Bunny.4K.mkv'),
    ('nigth of the livng dead', 'Night_of_the_Living_Dead_1968.mp4'),
    ('big buck bunny', 'bigbuckbunny512kb.mp4'),
    ('big buck bunny', 'BigBuckBunny.avi'),
    ('amelie', 'Le Fabuleux Destin d\'Amélie Poulain.mkv'),
    ('beethovn', 'Beethoven - Symphony 9.flac'),
    ('हिन्दी गाने', 'पुराने हिन्दी गाने.mp3'),
])
def test_a_misspelled_or_oddly_written_name_is_still_a_match(typed, name):
    assert search.score(search.words_of(typed), name) >= search.LOWEST_SCORE


@pytest.mark.parametrize('typed, name', [
    ('big buck bunny', 'Big Bang Theory.mkv'),
    ('ubuntu server', 'windows.server.iso'),
    ('hindi', 'windows'),
    ('apollo 11', 'apollo 13'),
    ('', 'anything'),
    ('something', ''),
])
def test_another_name_is_not_a_match(typed, name):
    assert search.score(search.words_of(typed), name) < search.LOWEST_SCORE


def test_the_closest_name_comes_first():
    words = search.words_of('big buck bunny')
    ranked = ['Big Buck Bunny.mp4', 'Big Buck Bunny trailer with a long name.mp4', 'Big Buk Buny.mp4']
    points = [search.score(words, name) for name in ranked]
    assert points == sorted(points, reverse=True)
    assert len(set(points)) == 3


@pytest.mark.parametrize('typed, name', [('newpipe', 'NewPipe'), ('linuxmint', 'Linux Mint 22.iso'), ('big buckbunny', 'Big Buck Bunny')])
def test_two_words_typed_as_one_are_found_apart(typed, name):
    assert search.score(search.words_of(typed), name) >= 85


# --- The newest, and pictures ---


@pytest.mark.parametrize('said, seconds', [
    ('2026-12-25T10:00:00Z', 1798192800), ('2026-12-25T10:00:00.123456Z', 1798192800), ('2026-12-25', 1798156800),
    ('Fri, 25 Dec 2026 10:00:00 GMT', 1798192800), (1798192800, 1798192800), ('yesterday', None), (None, None), ('', None),
    ('2099-01-01', None), ('1969-07-20', None)])
def test_a_date_is_read_however_a_source_writes_it(said, seconds, monkeypatch):
    monkeypatch.setattr(search.time, 'time', lambda: 1798200000)
    assert search.date_of(said) == seconds


def test_the_newest_files_come_first_and_undated_ones_last(web):
    index_of(web, '/a/moon.mp4', '/b/moon.old.mp4', '/c/moon.new.mp4')
    for path, day in (('/a/moon.mp4', None), ('/b/moon.old.mp4', 'Tue, 05 Mar 2019 10:00:00 GMT'),
                      ('/c/moon.new.mp4', 'Wed, 01 Jul 2026 10:00:00 GMT')):
        web.file(path)
        if day:
            web.pages[path][1]['Last-Modified'] = day
    newest = json.loads(search.search('odcrawler', 'moon', newest=True))['results']
    assert names(newest) == ['moon.new.mp4', 'moon.old.mp4', 'moon.mp4']
    assert names(found('odcrawler', 'moon'))[0] == 'moon.mp4'


def test_the_archive_is_asked_for_its_latest_items_when_the_newest_are_wanted(web):
    web.json('/ia/advancedsearch.php', {'response': {'docs': [
        {'identifier': 'old', 'title': 'Moon', 'publicdate': '2010-01-01T00:00:00Z'},
        {'identifier': 'new', 'title': 'Moon again', 'publicdate': '2026-01-01T00:00:00Z'}]}})
    for item in ('old', 'new'):
        web.json(f'/ia/metadata/{item}/files', {'result': [{'name': f'{item}.mp4', 'source': 'original', 'size': '9'}]})
    assert names(json.loads(search.search('archive', 'moon', newest=True))['results']) == ['new.mp4', 'old.mp4']
    assert names(found('archive', 'moon')) == ['old.mp4', 'new.mp4']
    assert [asked['query']['sort[]'] for asked in web.asked_for('/ia/advancedsearch.php')] == [['publicdate desc'], ['downloads desc']]


def test_a_number_alone_must_be_in_an_items_name(web):
    web.json('/ia/advancedsearch.php', {'response': {'docs': []}})
    found('archive', '2026')
    assert '(title:(2026) OR identifier:(2026))' in web.asked[-1]['query']['q'][0]


def test_a_small_picture_stands_for_itself_and_only_https_is_shown(monkeypatch):
    def result(url, size):
        return search._result('a.jpg', url, 'eyedex', 90, size=size)

    assert search._is_small_picture(result('https://x.example/a.jpg', 5000))
    assert not search._is_small_picture(result('https://x.example/a.jpg', 50_000_000))
    assert not search._is_small_picture(result('https://x.example/a.jpg', None))
    assert not search._is_small_picture(result('http://x.example/a.jpg', 5000))
    assert search._result('a', 'https://x.example/', 'mine', 1, thumbnail='http://x.example/p.jpg')['thumbnail'] is None


@pytest.mark.parametrize('a, b, typos', [('night', 'nigth', 1), ('bunny', 'buny', 1), ('cat', 'cat', 0),
                                         ('kitten', 'sitting', 3), ('short', 'muchlonger', 3)])
def test_letters_swapped_count_as_one_typo(a, b, typos):
    assert search.typos_between(a, b, 2) == typos


# --- ODCrawler ---


def test_odcrawler_is_asked_to_forgive_typos_and_only_files_still_there_are_offered(web):
    index_of(web, '/films/Big.Buck.Bunny.mkv', '/films/Big Buck Bunny trailer.mp4', '/gone/big_buck_bunny.mp4',
             '/moved/Big-Buck-Bunny.mp4', '/other/Something Else.mp4')
    web.file('/films/Big.Buck.Bunny.mkv', size=892862006, mime='video/x-matroska')
    web.file('/films/Big Buck Bunny trailer.mp4', size=5000)
    web.pages['/moved/Big-Buck-Bunny.mp4'] = (200, {'Content-Type': 'text/html'}, b'<h1>Not here any more</h1>')

    results = found('odcrawler', 'big buck buny', 'video')

    assert names(results) == ['Big.Buck.Bunny.mkv', 'Big Buck Bunny trailer.mp4']
    first = results[0]
    assert (first['size'], first['mime'], first['kind'], first['link']) == (892862006, 'video/x-matroska', 'video', False)
    assert first['folder'] == web.address + '/films/'
    assert results[1]['url'] == web.address + '/films/Big%20Buck%20Bunny%20trailer.mp4'
    query = json.dumps(web.asked_for('/links')[0]['body'])
    assert '"fuzziness": "AUTO"' in query and '"MKV"' in query and 'bigbuckbuny' in query
    assert web.asked_for('/films/Big.Buck.Bunny.mkv')[0]['headers']['Range'] == 'bytes=0-0'
    assert not web.asked_for('/other/Something Else.mp4')


def test_a_streams_playlist_is_not_offered_as_a_file(web):
    index_of(web, '/tv/big buck bunny.m3u8', '/tv/big buck bunny.mpd', '/tv/big buck bunny.txt', '/tv/big buck bunny.mp4')
    for name in ('m3u8', 'mpd', 'mp4'):
        web.file(f'/tv/big buck bunny.{name}')
    web.file('/tv/big buck bunny.txt', mime='application/x-mpegURL')

    assert names(found('odcrawler', 'big buck bunny')) == ['big buck bunny.mp4']


def test_a_folders_name_counts_when_the_files_does_not_say_it(web):
    index_of(web, '/music/Beethoven/Symphony 9/01.mp3')
    web.file('/music/Beethoven/Symphony 9/01.mp3', mime='audio/mpeg')
    assert names(found('odcrawler', 'beethoven symphony')) == ['01.mp3']


def test_a_server_that_is_gone_is_asked_once_not_for_every_file(monkeypatch):
    asked = []

    def check(result):
        asked.append(result['url'])
        return None if 'gone' in result['host'] else True

    monkeypatch.setattr(search, '_check', check)
    files = [search._result(f'{n}.mp4', f'http://{host}/{n}.mp4', 'odcrawler', 90)
             for host in ('gone.example', 'here.example') for n in range(3)]

    kept = search._still_there(files)

    assert [result['host'] for result in kept] == ['here.example'] * 3
    assert sum('gone' in url for url in asked) == 1


def test_a_file_that_moved_is_followed_but_never_onto_the_persons_own_network(web, monkeypatch):
    index_of(web, '/a/clip.mp4', '/b/clip two.mp4')
    web.pages['/a/clip.mp4'] = (302, {'Location': '/new/clip.mp4'}, b'')
    web.pages['/b/clip two.mp4'] = (302, {'Location': '/router/admin.mp4'}, b'')
    web.file('/new/clip.mp4')
    web.file('/router/admin.mp4')
    monkeypatch.setattr(search, '_is_public', lambda url: '/router/' not in url)

    assert names(found('odcrawler', 'clip')) == ['clip.mp4']
    assert not web.asked_for('/router/admin.mp4')


@pytest.mark.parametrize('url, public', [
    ('http://192.168.1.1/a.mp4', False), ('http://127.0.0.1/a.mp4', False), ('http://localhost/a.mp4', False),
    ('http://[::1]/a.mp4', False), ('http://169.254.169.254/a', False), ('http://100.64.0.1/a.mp4', False),
    ('http://[fd00::1]/a.mp4', False), ('ftp://1.1.1.1/a.mp4', False), ('https://[::1/a.jpg', False),
    ('http://1.1.1.1/a.mp4', True),
])
def test_only_addresses_on_the_internet_are_called(url, public):
    assert search._is_public(url) is public


def test_is_public_fails_closed_on_dns_and_encoding_errors(monkeypatch):
    def fail_oserror(host, *args, **kwargs):
        raise socket.gaierror('name or service not known')

    def fail_unicode(host, *args, **kwargs):
        raise UnicodeError('label too long')

    monkeypatch.setattr(socket, 'getaddrinfo', fail_oserror)
    assert search._is_public('https://missing.example/thumb.jpg') is False

    monkeypatch.setattr(socket, 'getaddrinfo', fail_unicode)
    assert search._is_public('https://bad.example/thumb.jpg') is False

    # Empty DNS result or mixed public + private addresses also fail closed.
    monkeypatch.setattr(socket, 'getaddrinfo', lambda *args, **kwargs: [])
    assert search._is_public('https://empty.example/thumb.jpg') is False

    monkeypatch.setattr(
        socket, 'getaddrinfo',
        lambda host, port, *args, **kwargs: [
            (socket.AF_INET, socket.SOCK_STREAM, 6, '', ('93.184.216.34', port or 0)),
            (socket.AF_INET, socket.SOCK_STREAM, 6, '', ('192.168.1.1', port or 0)),
        ],
    )
    assert search._is_public('https://mixed.example/thumb.jpg') is False


def test_with_public_pictures_strips_unresolved_malformed_and_local_thumbnails(monkeypatch):
    really = socket.getaddrinfo

    def look_up(host, port, *args, **kwargs):
        if host == 'public.example':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('93.184.216.34', port or 0))]
        if host == 'loopback.example':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('127.0.0.1', port or 0))]
        if host == 'private.example':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('10.0.0.5', port or 0))]
        if host == 'missing.example':
            raise socket.gaierror('not found')
        if host == 'bad-idna.example':
            raise UnicodeError('invalid label')
        return really(host, port, *args, **kwargs)

    monkeypatch.setattr(socket, 'getaddrinfo', look_up)
    items = [
        search._result('ok', 'https://public.example/v', 'sites', 90, thumbnail='https://public.example/ok.jpg'),
        search._result('loopback', 'https://public.example/v', 'sites', 90, thumbnail='https://loopback.example/a.jpg'),
        search._result('private', 'https://public.example/v', 'sites', 90, thumbnail='https://private.example/a.jpg'),
        search._result('missing', 'https://public.example/v', 'sites', 90, thumbnail='https://missing.example/a.jpg'),
        search._result('unicode', 'https://public.example/v', 'sites', 90, thumbnail='https://bad-idna.example/a.jpg'),
    ]

    filtered = search._with_public_pictures(items)
    assert {item['name']: item['thumbnail'] for item in filtered} == {
        'ok': 'https://public.example/ok.jpg',
        'loopback': None,
        'private': None,
        'missing': None,
        'unicode': None,
    }


def test_search_strips_thumbnails_that_fail_dns_or_resolve_locally(monkeypatch):
    really = socket.getaddrinfo

    def look_up(host, port, *args, **kwargs):
        if host == 'cdn.example':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('93.184.216.34', port or 0))]
        if host == 'router.example':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('192.168.1.1', port or 0))]
        if host == 'gone.example':
            raise socket.gaierror('nxdomain')
        if host == 'bad.example':
            raise UnicodeError('label too long')
        return really(host, port, *args, **kwargs)

    monkeypatch.setattr(socket, 'getaddrinfo', look_up)
    fake_yt_dlp(monkeypatch, {'ytsearch20': [
        {'url': 'https://www.youtube.com/watch?v=1', 'title': 'Big Buck Bunny Public',
         'thumbnail': 'https://cdn.example/1.jpg'},
        {'url': 'https://www.youtube.com/watch?v=2', 'title': 'Big Buck Bunny Router',
         'thumbnail': 'https://router.example/2.jpg'},
        {'url': 'https://www.youtube.com/watch?v=3', 'title': 'Big Buck Bunny Missing',
         'thumbnail': 'https://gone.example/3.jpg'},
        {'url': 'https://www.youtube.com/watch?v=4', 'title': 'Big Buck Bunny Bad',
         'thumbnail': 'https://bad.example/4.jpg'},
    ]})

    results = found('sites', 'big buck bunny', 'video')
    assert {r['name']: r['thumbnail'] for r in results} == {
        'Big Buck Bunny Public': 'https://cdn.example/1.jpg',
        'Big Buck Bunny Router': None,
        'Big Buck Bunny Missing': None,
        'Big Buck Bunny Bad': None,
    }


def names_lead_to(monkeypatch, *answers):
    """films.example is at each of [answers] in turn, then stays at the last."""
    really, left = socket.getaddrinfo, list(answers)

    def look_up(host, port, *args, **kwargs):
        if host != 'films.example':
            return really(host, port, *args, **kwargs)
        address = left.pop(0) if len(left) > 1 else left[0]
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', (address, port or 0))]
    monkeypatch.setattr(socket, 'getaddrinfo', look_up)


def list_on_films_example(web):
    url = f'http://films.example:{web.server.server_port}/clip.mp4'
    web.json('/links', {'hits': {'hits': [{'_source': {'url': url}}]}})
    web.file('/clip.mp4')


def test_a_server_is_asked_at_the_address_its_name_leads_to(web, monkeypatch):
    names_lead_to(monkeypatch, '127.0.0.1')
    list_on_films_example(web)

    assert names(found('odcrawler', 'clip')) == ['clip.mp4']


def test_a_name_that_leads_home_once_it_was_judged_is_not_followed(web, monkeypatch):
    local, local_asked = _start_local_server('127.0.0.2', status_code=206, body=b'x')
    try:
        monkeypatch.setattr(search, '_on_the_internet', lambda address: address.is_global or str(address) == '127.0.0.1')
        names_lead_to(monkeypatch, '1.1.1.1', '127.0.0.2')
        url = f'http://films.example:{local.server_port}/clip.mp4'
        web.json('/links', {'hits': {'hits': [{'_source': {'url': url}}]}})

        assert found('odcrawler', 'clip') == []
        assert local_asked == []
    finally:
        local.shutdown()
        local.server_close()


# --- The Internet Archive ---


def test_the_archives_items_are_opened_to_their_files(web):
    web.json('/ia/advancedsearch.php', {'response': {'docs': [
        {'identifier': 'BigBuckBunny_124', 'title': 'Big Buck Bunny'}, {'identifier': 'x', 'title': 'Unrelated'}]}})
    web.json('/ia/metadata/BigBuckBunny_124/files', {'result': [
        {'name': 'BigBuckBunny_124.thumbs/big_001.jpg', 'source': 'derivative', 'size': '10'},
        {'name': 'BigBuckBunny_124_meta.xml', 'source': 'metadata', 'size': '10'},
        {'name': 'Content/big buck bunny.mp4', 'source': 'original', 'size': '61878609'},
        {'name': 'Content/big buck bunny.ogv', 'source': 'derivative', 'size': '46935223'},
        {'name': 'Content/members only.mp4', 'source': 'original', 'size': '5', 'private': 'true'},
        {'name': 'Content/big buck bunny.mp3', 'source': 'original', 'size': '7'}]})

    results = found('archive', 'big buck buny', 'video')

    assert names(results) == ['big buck bunny.mp4', 'big buck bunny.ogv']
    assert results[0]['url'] == web.address + '/ia/download/BigBuckBunny_124/Content/big%20buck%20bunny.mp4'
    assert (results[0]['size'], results[0]['title']) == (61878609, 'Big Buck Bunny')
    asked = web.asked_for('/ia/advancedsearch.php')[0]['query']['q'][0]
    assert 'buny~1' in asked and 'mediatype:movies' in asked
    assert not web.asked_for('/ia/metadata/x/files')


def test_an_archive_item_that_does_not_open_leaves_the_others(web):
    web.json('/ia/advancedsearch.php', {'response': {'docs': [
        {'identifier': 'a', 'title': 'Metropolis'}, {'identifier': 'b', 'title': ['Metropolis', '1927']}]}})
    web.pages['/ia/metadata/a/files'] = (500, {}, b'')
    web.json('/ia/metadata/b/files', {'result': [{'name': 'film.mp4', 'source': 'original', 'size': '9'}]})
    assert names(found('archive', 'metropolis')) == ['film.mp4']


# --- Eyedex ---


def eyedex_page(*addresses):
    rows = ''.join(f"<tr> <td><img src=x></td><th scope=\"row\"><nobr>\n<a href='/groups/1'>server</a></nobr></th>"
                   f"<td>\n<nobr>\n<a href='{a.rsplit('/', 1)[0]}'>folder</a>\n</nobr>\n</td>"
                   f"<td>\n<nobr>\n<a href='{a}'>file</a>\n</nobr>\n</td><td>1 MB</td></tr>" for a in addresses)
    return 200, {'Content-Type': 'text/html'}, f'<table><tr><th>File</th></tr>{rows}</table>'.encode()


def test_eyedex_which_forgives_no_typo_is_asked_again_as_the_big_index_spells_it(web):
    index_of(web, '/x/Beethoven symphony.mp3', '/y/beethoven.mp3')
    file = '/music/Beethoven &amp; friends.mp3'
    web.pages['/eyedex'] = lambda request: \
        eyedex_page(web.address + file) if request['query']['q'] == ['beethoven'] else eyedex_page()
    web.file('/music/Beethoven & friends.mp3', mime='audio/mpeg')

    assert names(found('eyedex', 'beethovn', 'audio')) == ['Beethoven & friends.mp3']
    assert [request['query']['q'] for request in web.asked_for('/eyedex')] == [['beethovn'], ['beethoven']]


def test_eyedex_changing_its_page_is_said_not_shown_as_nothing_found(web):
    web.pages['/eyedex'] = (200, {'Content-Type': 'text/html'}, b'<p>A new site</p>')
    assert json.loads(search.search('eyedex', 'beethoven'))['error']['kind'] == 'unavailable'


# --- Video sites ---


def fake_yt_dlp(monkeypatch, answers):
    class FakeYoutubeDL:
        def __init__(self, options):
            assert options['extract_flat'] is True

        def build_request_director(self, handlers):
            assert [handler.RH_KEY for handler in handlers] == ['ChayaPublic']

        def __enter__(self):
            return self

        def __exit__(self, *args):
            pass

        def extract_info(self, asked, download):
            assert download is False
            answer = answers.get(asked, answers.get(asked.partition(':')[0], []))
            if isinstance(answer, Exception):
                raise answer
            return {'entries': answer}

    monkeypatch.setattr('yt_dlp.YoutubeDL', FakeYoutubeDL)


def test_videos_are_offered_as_links_to_look_up_and_live_ones_left_out(monkeypatch):
    really = socket.getaddrinfo
    monkeypatch.setattr(
        socket, 'getaddrinfo',
        lambda host, port, *args, **kwargs:
            [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('93.184.216.34', port or 0))]
            if host == 'i.example' else really(host, port, *args, **kwargs),
    )
    fake_yt_dlp(monkeypatch, {'ytsearch20': [
        {'url': 'https://www.youtube.com/watch?v=1', 'title': 'Big Buck Bunny', 'channel': 'Blender', 'duration': 634.0,
         'thumbnails': [{'url': 'https://i.example/small'}, {'url': 'https://i.example/large'}], 'timestamp': 1212537600},
        {'url': 'https://www.youtube.com/watch?v=2', 'title': 'Big Buck Bunny now', 'live_status': 'is_live'}]})

    results = found('sites', 'big buck buny', 'video')

    assert len(results) == 1
    assert results[0]['link'] is True
    assert (results[0]['host'], results[0]['duration'], results[0]['title'], results[0]['thumbnail'],
            results[0]['date'], results[0]['page']) == \
        ('youtube.com', 634.0, 'Blender', 'https://i.example/large', 1212537600, False)


def test_soundcloud_failing_leaves_youtubes_songs(monkeypatch):
    from yt_dlp.utils import DownloadError
    song = [{'url': 'https://www.youtube.com/watch?v=1', 'title': 'Fur Elise'}]
    fake_yt_dlp(monkeypatch, {'ytsearch10': song, 'scsearch10': DownloadError('no client id')})
    assert names(found('sites', 'fur elise', 'audio')) == ['Fur Elise']


def test_the_newest_videos_are_this_months_or_when_those_are_few_this_years(monkeypatch):
    def video(n, title, day):
        return {'url': f'https://www.youtube.com/watch?v={n}', 'title': title, 'timestamp': 1790000000 + day * 86400}

    month, year = (f'https://www.youtube.com/results?search_query=moon+landing&sp={within}' for within in ('EgQIBBAB', 'EgQIBRAB'))
    few = [video(1, 'Moon landing', 3), video(2, 'Moon landing again', 5)]
    fake_yt_dlp(monkeypatch, {month: few, year: [few[0], video(3, 'The moon landing', 1)], 'ytsearch15': [video(9, 'Moon landing', 9)]})
    monkeypatch.setattr(search.time, 'time', lambda: 1800000000)
    results = json.loads(search.search('sites', 'moon landing', newest=True))['results']
    assert names(results) == ['Moon landing again', 'Moon landing', 'The moon landing']

    # What the site itself put low and is not named so would come first by its date
    fake_yt_dlp(monkeypatch, {month: [video(n, 'Moon landing', 1) for n in range(12)] + [video(20, 'Cooking', 9)]})
    assert 'Cooking' not in names(json.loads(search.search('sites', 'moon landing', newest=True))['results'])


def test_an_extractor_that_breaks_is_a_source_without_an_answer(monkeypatch):
    fake_yt_dlp(monkeypatch, {'ytsearch15': ValueError('opening tag not found')})
    assert json.loads(search.search('sites', 'moon'))['error']['kind'] == 'network'


def test_no_video_site_is_asked_for_documents(monkeypatch):
    fake_yt_dlp(monkeypatch, {})
    assert found('sites', 'python', 'document') == []


# --- What goes wrong ---


@pytest.mark.parametrize('status, kind', [(429, 'rate_limited'), (401, 'unavailable'), (503, 'unavailable')])
def test_a_source_that_refuses_is_explained(web, status, kind):
    web.pages['/links'] = (status, {}, b'')
    assert json.loads(search.search('odcrawler', 'anything'))['error']['kind'] == kind


def test_a_source_that_answers_something_else_or_not_at_all_is_explained(web, monkeypatch):
    web.pages['/links'] = (200, {}, b'<html>')
    assert json.loads(search.search('odcrawler', 'anything'))['error']['kind'] == 'unavailable'
    web.json('/links', {'hits': None})
    assert json.loads(search.search('odcrawler', 'anything'))['error']['kind'] == 'unavailable'
    monkeypatch.setattr(search, 'ODCRAWLER', 'http://127.0.0.1:9/links')
    assert json.loads(search.search('odcrawler', 'anything'))['error']['kind'] == 'network'


def test_nothing_is_asked_without_words(web):
    assert found('odcrawler', ' ... ') == []
    assert web.asked == []


def test_the_program_searches_one_source_and_takes_words_that_look_like_options(monkeypatch, capsys):
    seen = []
    # The module as the program will import it: another test loads the package again
    monkeypatch.setattr(importlib.import_module('chaya_engine.search'), 'search',
                        lambda *asked: seen.append(asked) or '{"results": []}')
    assert cli.main(['search', 'archive', '--cache', '/c', '--kind', 'video', '--', '--big buck']) == 0
    assert cli.main(['search', 'mine', '--cache', '/c', '--newest', '--site', 'a.example', '--site', 'b.example', '--', 'x']) == 0
    assert seen == [('archive', '--big buck', 'video', '/c', False, [], None),
                    ('mine', 'x', None, '/c', True, ['a.example', 'b.example'], None)]
    assert json.loads(capsys.readouterr().out.strip().splitlines()[-1]) == {'results': []}


# --- Public-only isolation ---


def _start_local_server(host='127.0.0.1', status_code=200, body=b'ok', headers=None):
    recorded = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            recorded.append({'method': self.command, 'path': self.path, 'headers': dict(self.headers)})
            self.send_response(status_code)
            for name, value in (headers or {}).items():
                self.send_header(name, value)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_HEAD = do_CONNECT = do_GET

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer((host, 0), Handler)
    threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True).start()
    return server, recorded


def test_public_session_ignores_proxy_netrc_and_blocks_redirect_to_local(web, monkeypatch, tmp_path):
    proxy, proxy_asked = _start_local_server('127.0.0.1', status_code=200, body=b'proxied')
    local, local_asked = _start_local_server('127.0.0.2', status_code=200, body=b'secret')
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
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) == '127.0.0.1')

        web.pages['/ok'] = (200, {'Content-Type': 'text/plain'}, b'hello')
        web.pages['/hop'] = (302, {'Location': f'http://127.0.0.2:{local.server_port}/admin'}, b'')

        with search._public_session() as session:
            assert session.trust_env is False
            answer = search._get_public(session, web.address + '/ok', {}, (5, 5))
            assert answer is not None and answer.status_code == 200
            answer.close()
            assert search._get_public(session, web.address + '/hop', {}, (5, 5)) is None
            assert search._get_public(session, f'http://127.0.0.2:{local.server_port}/admin', {}, (5, 5)) is None

        assert proxy_asked == []
        assert local_asked == []
        assert web.asked and all('Authorization' not in req['headers'] for req in web.asked)
    finally:
        proxy.shutdown()
        proxy.server_close()
        local.shutdown()
        local.server_close()


def test_search_ytdlp_uses_public_rh_and_ignores_proxy(monkeypatch):
    proxy, proxy_asked = _start_local_server('127.0.0.1', status_code=200, body=b'proxied')
    local_asked = []
    real_create_connection = socket.create_connection
    real_getaddrinfo = socket.getaddrinfo

    def spy_create_connection(address, *args, **kwargs):
        if address[0] in ('127.0.0.1', '127.0.0.2', '::1'):
            local_asked.append(address)
        return real_create_connection(address, *args, **kwargs)

    def fake_getaddrinfo(host, port, *args, **kwargs):
        if host == 'www.youtube.com':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('127.0.0.2', port or 0))]
        return real_getaddrinfo(host, port, *args, **kwargs)

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.delenv(name, raising=False)
        proxy_url = f'http://127.0.0.1:{proxy.server_port}'
        for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy'):
            monkeypatch.setenv(name, proxy_url)
        monkeypatch.setattr(search, '_on_the_internet', lambda address: address.is_global)
        monkeypatch.setattr(socket, 'getaddrinfo', fake_getaddrinfo)
        monkeypatch.setattr(socket, 'create_connection', spy_create_connection)

        with search._ytdlp(None, retries=0, extractor_retries=0) as ydl:
            videos, wrong = search._entries(ydl, 'https://www.youtube.com/results?search_query=moon', 'moon', 'video')

        assert videos == []
        assert wrong is not None
        assert proxy_asked == []
        assert local_asked == []
    finally:
        proxy.shutdown()
        proxy.server_close()


def test_search_fetch_blocks_local_and_redirect_and_ignores_proxy_and_netrc(web, monkeypatch, tmp_path, capsys):
    import requests
    from chaya_engine import catalogs

    proxy, proxy_asked = _start_local_server('127.0.0.1', status_code=200, body=b'proxied')
    local, local_asked = _start_local_server('127.0.0.2', status_code=200, body=b'["secret"]')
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
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) == '127.0.0.1')

        web.pages['/ok'] = (200, {'Content-Type': 'text/plain'}, b'hello')
        web.pages['/hop'] = (302, {'Location': f'http://127.0.0.2:{local.server_port}/admin'}, b'')

        assert search._fetch(web.address + '/ok') == 'hello'
        with pytest.raises(requests.RequestException):
            search._fetch(f'http://127.0.0.2:{local.server_port}/admin')
        with pytest.raises(requests.RequestException):
            search._fetch(web.address + '/hop')

        # End-to-end NASA search (catalogs._nasas_file) through both Chaquopy (search.search) and CLI (cli.main).
        monkeypatch.setattr(catalogs, 'NASA', web.address + '/nasa')
        monkeypatch.setattr(catalogs, '_https', search._escaped)
        web.json('/nasa', {'collection': {'items': [
            {'href': f'http://127.0.0.2:{local.server_port}/asset.json',
             'data': [{'title': 'Moon direct', 'nasa_id': 'd1', 'media_type': 'video', 'date_created': '2024-01-01T00:00:00Z'}]},
            {'href': web.address + '/hop',
             'data': [{'title': 'Moon hop', 'nasa_id': 'h1', 'media_type': 'video', 'date_created': '2024-01-01T00:00:00Z'}]},
        ]}})

        direct_answer = json.loads(search.search('nasa', 'moon', 'video', str(tmp_path)))
        assert direct_answer['error']['kind'] == 'network'

        assert cli.main(['search', 'nasa', '--cache', str(tmp_path), '--kind', 'video', '--', 'moon']) == 0
        cli_answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
        assert cli_answer['error']['kind'] == 'network'

        assert proxy_asked == []
        assert local_asked == []
        assert web.asked and all('Authorization' not in req['headers'] for req in web.asked)
    finally:
        proxy.shutdown()
        proxy.server_close()
        local.shutdown()
        local.server_close()



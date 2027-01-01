"""An ordinary page asked to be saved without opening it: what it plays, its files, its pictures, or that it has none."""
import importlib
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from test_search import Web

HTML = {'Content-Type': 'text/html; charset=utf-8'}


@pytest.fixture
def web(monkeypatch, tmp_path):
    web = Web()
    web.search = importlib.import_module('chaya_engine.search')
    web.extract = importlib.import_module('chaya_engine.extract')
    web.cache = str(tmp_path)
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: True)
    for name in ('NO_PROXY', 'no_proxy'):
        monkeypatch.setenv(name, '127.0.0.1')
    yield web
    web.server.shutdown()
    web.server.server_close()


def page(web, path, body, head=''):
    web.pages[path] = (200, HTML, f'<html><head><title>Moon walk</title>{head}</head><body>{body}</body></html>'.encode())


def media(web, path='/moon', **more):
    answer = json.loads(web.extract.extract(web.address + path, web.cache, page=True, **more))
    assert 'error' not in answer, answer
    return answer['media']


def problem(web, path='/moon', **more):
    return json.loads(web.extract.extract(web.address + path, web.cache, **{'page': True, **more}))['error']['kind']


def test_the_video_a_page_plays_is_found_with_its_name(web):
    page(web, '/moon', '<video src="/files/moon.mp4" poster="/moon.jpg"></video>')
    web.file('/files/moon.mp4')
    found = media(web)
    assert (found['title'], found['webpage_url']) == ('Moon walk', web.address + '/moon')
    assert [f['url'] for f in found['formats']] == [web.address + '/files/moon.mp4']


def test_a_players_qualities_are_all_offered(web):
    page(web, '/moon', '''<video><source src="/moon-360.mp4" type="video/mp4" label="360p" res="360">
        <source src="/moon-720.mp4" type="video/mp4" label="720p" res="720"></video>''')
    assert {f['url'].rsplit('/', 1)[1] for f in media(web)['formats']} == {'moon-360.mp4', 'moon-720.mp4'}


def test_a_stream_is_offered_in_its_qualities(web):
    page(web, '/moon', '<video><source src="/moon.m3u8" type="application/x-mpegURL"></video>')
    web.pages['/moon.m3u8'] = (200, {'Content-Type': 'application/x-mpegURL'}, b'''#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
360.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720
720.m3u8
''')
    assert [(f['height'], f['protocol']) for f in media(web)['formats']] == [(360, 'm3u8_native'), (720, 'm3u8_native')]


def test_several_videos_are_all_offered(web):
    page(web, '/moon', '<video src="/one.mp4"></video><video src="/two.mp4"></video>')
    found = media(web)
    assert [(item['kind'], item['url'].rsplit('/', 1)[1]) for item in found['items']] == [('video', 'one.mp4'), ('video', 'two.mp4')]
    assert found['title'] == 'Moon walk'


def test_a_stream_beside_several_videos_does_not_hide_them(web):
    page(web, '/moon', '''<video><source src="/moon.m3u8" type="application/x-mpegURL"></video>
        <video src="/one.mp4"></video><video src="/two.mp4"></video>''')
    web.pages['/moon.m3u8'] = (200, {'Content-Type': 'application/x-mpegURL'},
                               b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n360.m3u8\n')
    assert [item['url'].rsplit('/', 1)[1] for item in media(web)['items']] == ['one.mp4', 'two.mp4']


@pytest.mark.parametrize('name, sound', [('moon.mp4', False), ('moon.mp3', True)])
def test_a_file_a_page_only_links_to_is_found(web, name, sound):
    page(web, '/moon', f'<a href="/files/{name}">Download</a> <a href="/login">Sign in</a>')
    one, = media(web)['formats']
    assert (one['url'], one['ext'], one['vcodec'] == 'none') == (f'{web.address}/files/{name}', name[-3:], sound)
    assert one['http_headers']['Referer'] == web.address + '/moon'


def test_an_albums_songs_are_all_found_with_its_cover(web):
    page(web, '/moon', ''.join(f'<a href="/{n}.mp3">Track {n}</a>' for n in range(2)) + '<a href="/cover.jpg"><img src="/small.jpg"></a>')
    assert [(item['kind'], item['url'].rsplit('/', 1)[1]) for item in media(web)['items']] == [
        ('audio', '0.mp3'), ('audio', '1.mp3'), ('image', 'cover.jpg')]
    page(web, '/moon', '<audio src="/one.mp3"></audio><audio src="/two.mp3"></audio>')
    assert [(item['kind'], item['ext']) for item in media(web)['items']] == [('audio', 'mp3')] * 2


def test_an_albums_pictures_are_found(web):
    page(web, '/moon', ''.join(f'<a href="/full/{n}.jpg"><img src="/small/{n}.jpg"></a>' for n in range(3)))
    assert [(item['kind'], item['url']) for item in media(web)['items']] == [('image', f'{web.address}/full/{n}.jpg') for n in range(3)]


def test_a_photos_page_gives_the_photo_and_a_videos_never_its_poster(web):
    page(web, '/moon', '<p>A photo</p>', '<meta property="og:image" content="/moon-large.jpg">')
    item, = media(web)['items']
    assert (item['kind'], item['url']) == ('image', web.address + '/moon-large.jpg')
    page(web, '/moon', '<div id="player"></div>',
         '<meta property="og:type" content="video.other"><meta property="og:image" content="/poster.jpg">')
    assert problem(web) == 'nothing_here'


def test_a_page_with_nothing_says_so_and_one_that_is_gone_says_that(web):
    page(web, '/moon', '<p>Only words</p>')
    assert problem(web) == 'nothing_here'
    assert problem(web, '/gone') == 'unavailable'


def test_a_page_is_read_only_when_asked(web):
    page(web, '/moon', '<video src="/moon.mp4"></video>')
    assert problem(web, page=False) == 'unsupported'
    assert not web.asked


def test_a_sign_in_is_not_told_to_a_page(web, tmp_path):
    page(web, '/moon', '<video src="/moon.mp4"></video>')
    cookies = tmp_path / 'cookies.txt'
    cookies.write_text('# Netscape HTTP Cookie File\n127.0.0.1\tFALSE\t/\tFALSE\t0\tsession\tsecret\n')
    media(web, cookie_file=str(cookies))
    assert web.asked and not [request for request in web.asked if 'Cookie' in request['headers']]


@pytest.mark.parametrize('body', [
    '<video><source src="{router}/live.m3u8" type="application/x-mpegURL"></video>',
    '<video><source src="{site}/hop.m3u8" type="application/x-mpegURL"></video>',
], ids=['named', 'redirected to'])
def test_a_page_cannot_make_chaya_call_the_persons_network(web, monkeypatch, body):
    asked = []

    class Router(BaseHTTPRequestHandler):
        def do_GET(self):
            asked.append(self.path)
            self.send_error(404)

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    router = ThreadingHTTPServer(('127.0.0.2', 0), Router)
    threading.Thread(target=router.serve_forever, args=(0.02,), daemon=True).start()
    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.setenv(name, '127.0.0.1,127.0.0.2')
        monkeypatch.setattr(web.search, '_on_the_internet', lambda address: str(address) != '127.0.0.2')
        at = f'http://127.0.0.2:{router.server_port}'
        page(web, '/moon', body.format(router=at, site=web.address))
        web.pages['/hop.m3u8'] = (302, {'Location': at + '/live.m3u8'}, b'')
        web.extract.extract(web.address + '/moon', web.cache, page=True)
        assert web.asked_for('/moon') and not asked
        web.extract.extract(at + '/admin', web.cache, page=True)
        assert not asked
        # Nor is the app told to: it shows and fetches what it is given
        page(web, '/moon', f'<a href="{at}/1.jpg"><img src="/a.jpg"></a><a href="{at}/off.mp4">Film</a><a href="/2.jpg"><img src="/b.jpg"></a>')
        assert [item['url'] for item in media(web)['items']] == [web.address + '/2.jpg']
        page(web, '/moon', f'<a href="{at}/off.mp4">Film</a>')
        assert problem(web) == 'nothing_here'
        page(web, '/moon', f'''<video src="/moon.mp4"><track kind="subtitles" srclang="en" src="{at}/en.vtt">
            <track kind="subtitles" srclang="fr" src="/fr.vtt"></video>''')
        assert [track['language'] for track in media(web, subtitles=True)['subtitles']] == ['fr']
        # A stream's pieces, which Windows fetches one by one
        page(web, '/moon', '<video><source src="/moon.mpd" type="application/dash+xml"></video>')
        web.pages['/moon.mpd'] = (200, {'Content-Type': 'application/dash+xml'}, f'''<?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S"><Period>
            <AdaptationSet mimeType="video/mp4">
            <Representation id="near" bandwidth="900000" width="1280" height="720" codecs="avc1.4d401f"><SegmentList duration="2">
            <SegmentURL media="{at}/1.m4s"/><SegmentURL media="{at}/2.m4s"/></SegmentList></Representation>
            <Representation id="far" bandwidth="500000" width="640" height="360" codecs="avc1.4d401f"><SegmentList duration="2">
            <SegmentURL media="{web.address}/1.m4s"/><SegmentURL media="{web.address}/2.m4s"/></SegmentList></Representation>
            </AdaptationSet></Period></MPD>'''.strip().encode())
        assert [f['format_id'] for f in media(web, fragments=True)['formats']] == ['far']
        assert not asked
    finally:
        router.shutdown()
        router.server_close()


def test_on_the_internet_requires_http_or_https_and_hostname_per_url(monkeypatch):
    import ipaddress
    from chaya_engine import page_media, search

    looked_up = []

    def fake_addresses(host):
        looked_up.append(host)
        if host == 'example.com':
            return [ipaddress.ip_address('93.184.216.34')]
        if host == 'local.test':
            return [ipaddress.ip_address('127.0.0.1')]
        return [ipaddress.ip_address(host.strip('[]'))]

    monkeypatch.setattr(search, '_addresses', fake_addresses)

    assert page_media._on_the_internet([
        'file://example.com/etc/passwd',
        'https://example.com/video.mp4',
    ]) == {'https://example.com/video.mp4'}

    assert page_media._on_the_internet([
        'https://example.com/video.mp4',
        'ftp://example.com/file',
    ]) == {'https://example.com/video.mp4'}

    assert page_media._on_the_internet([
        'http:///no-host/video.mp4',
        'https:///no-host/video.mp4',
        'javascript:alert(1)',
        'data:image/png;base64,abc',
        'http://[::1',
        '',
        None,
    ]) == set()

    looked_up.clear()
    assert page_media._on_the_internet([
        'https://local.test/private.mp4',
        'https://example.com/a.mp4',
        'http://example.com:8080/b.mp4',
        'file://example.com/secret',
    ]) == {'https://example.com/a.mp4', 'http://example.com:8080/b.mp4'}
    assert looked_up.count('example.com') == 1


def test_public_media_filters_formats_fragments_items_subtitles_and_thumbnail(monkeypatch):
    import ipaddress
    from chaya_engine import page_media, search

    def fake_addresses(host):
        if host == 'public.example':
            return [ipaddress.ip_address('93.184.216.34')]
        return [ipaddress.ip_address(host.strip('[]'))]

    monkeypatch.setattr(search, '_addresses', fake_addresses)

    screened = page_media.public_media({
        'title': 'Clip',
        'thumbnail': 'http://127.0.0.1/thumb.jpg',
        'formats': [
            {'format_id': 'good', 'url': 'https://public.example/video.mp4'},
            {'format_id': 'private', 'url': 'http://127.0.0.1/private.mp4'},
            {'format_id': 'file', 'url': 'file://public.example/etc/passwd'},
            {
                'format_id': 'dash_bad_frag',
                'url': 'https://public.example/manifest.mpd',
                'fragments': ['https://public.example/init.mp4', 'http://192.168.1.1/seg1.m4s'],
            },
        ],
        'subtitles': [
            {'language': 'en', 'url': 'https://public.example/en.vtt', 'automatic': False},
            {'language': 'de', 'url': 'http://127.0.0.1/de.vtt', 'automatic': False},
            {'language': 'fr', 'url': 'ftp://public.example/fr.vtt', 'automatic': False},
        ],
    })
    assert [f['format_id'] for f in screened['formats']] == ['good']
    assert [s['language'] for s in screened['subtitles']] == ['en']
    assert screened['thumbnail'] is None

    with pytest.raises(page_media.Nothing):
        page_media.public_media({
            'title': 'Private post',
            'thumbnail': 'http://127.0.0.1/thumb.jpg',
            'formats': [],
            'items': [
                {'url': 'http://127.0.0.1/1.jpg', 'kind': 'image', 'ext': 'jpg'},
                {'url': 'file://public.example/2.jpg', 'kind': 'image', 'ext': 'jpg'},
            ],
        })


def test_page_save_ignores_proxy_and_netrc_and_blocks_local_redirects(web, monkeypatch, tmp_path):
    proxy_asked = []
    local_asked = []

    class Proxy(BaseHTTPRequestHandler):
        def do_GET(self):
            proxy_asked.append({'path': self.path, 'headers': dict(self.headers)})
            self.send_response(200)
            body = b'<html><head><title>Proxied</title></head><body><video src="http://127.0.0.1/p.mp4"></video></body></html>'
            self.send_header('Content-Type', 'text/html')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_HEAD = do_CONNECT = do_GET

        def log_message(self, *args):
            pass

    class Local(BaseHTTPRequestHandler):
        def do_GET(self):
            local_asked.append({'path': self.path, 'headers': dict(self.headers)})
            self.send_error(404)

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    proxy = ThreadingHTTPServer(('127.0.0.1', 0), Proxy)
    local = ThreadingHTTPServer(('127.0.0.2', 0), Local)
    threading.Thread(target=proxy.serve_forever, args=(0.02,), daemon=True).start()
    threading.Thread(target=local.serve_forever, args=(0.02,), daemon=True).start()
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

        local_url = f'http://127.0.0.2:{local.server_port}/admin'
        page(web, '/moon', '<video src="/files/moon.mp4"></video>')
        web.file('/files/moon.mp4')
        web.pages['/hop'] = (302, {'Location': local_url}, b'')

        # Direct local URL and public->local redirect are both refused without contacting proxy or local host.
        assert 'error' in json.loads(web.extract.extract(local_url, web.cache, page=True))
        assert 'error' in json.loads(web.extract.extract(web.address + '/hop', web.cache, page=True))
        # Public page save still works directly without proxy or .netrc Authorization headers.
        found = media(web, '/moon')
        assert [f['url'] for f in found['formats']] == [web.address + '/files/moon.mp4']

        assert proxy_asked == []
        assert local_asked == []
        assert web.asked and all('Authorization' not in req['headers'] for req in web.asked)

        # Ordinary downloads (page=False) keep plain YoutubeDL with environment proxy support intact.
        with web.extract._ytdlp({'quiet': True, 'cachedir': False}, page=False) as plain_ydl:
            assert plain_ydl.proxies.get('http') == proxy_url
    finally:
        proxy.shutdown()
        proxy.server_close()
        local.shutdown()
        local.server_close()



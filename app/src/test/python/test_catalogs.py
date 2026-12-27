"""The sources that hold one kind of thing, and torrents, against a local server standing in for each."""
import importlib
import ipaddress
import json
import time

import pytest

from test_search import Web, names


@pytest.fixture
def web(monkeypatch):
    web = Web()
    web.engine = {name: importlib.import_module(f'chaya_engine.{name}') for name in ('search', 'catalogs', 'torrents')}
    places = {'catalogs': {'DAILYMOTION': '/dm', 'PEERTUBE': '/pt', 'AUDIUS': '/audius', 'NASA': '/nasa',
                           'FDROID_SEARCH': '/fdroid-search', 'FDROID': '/fdroid', 'ARXIV': '/arxiv'},
              'torrents': {'TORRENTS_CSV': '/csv', 'ACADEMIC': '/academic'}, 'search': {'ODCRAWLER': '/links'}}
    for module, names_of in places.items():
        for name, path in names_of.items():
            monkeypatch.setattr(web.engine[module], name, web.address + path)
    monkeypatch.setattr(web.engine['search'], '_on_the_internet', lambda address: True)
    real_addresses = web.engine['search']._addresses
    monkeypatch.setattr(
        web.engine['search'], '_addresses',
        lambda host: [ipaddress.ip_address('93.184.216.34')] if host.endswith('.example') else real_addresses(host),
    )
    # The stand-in has no https
    monkeypatch.setattr(web.engine['catalogs'], '_https', web.engine['search']._escaped)
    for name in ('NO_PROXY', 'no_proxy'):
        monkeypatch.setenv(name, '127.0.0.1')
    yield web
    web.server.shutdown()
    web.server.server_close()


def ask(web, source, words, kind=None, newest=False, cache=None):
    return json.loads(web.engine['search'].search(source, words, kind, cache, newest))


def found(web, *args, **more):
    answer = ask(web, *args, **more)
    assert 'error' not in answer, answer
    return answer['results']


@pytest.mark.parametrize('source, kind', [
    ('dailymotion', 'audio'), ('peertube', 'document'), ('audius', 'video'), ('nasa', 'document'), ('fdroid', 'video'),
    ('arxiv', 'picture')])
def test_a_source_without_the_kind_is_not_asked(web, source, kind):
    assert found(web, source, 'moon', kind) == []
    assert web.asked == []


@pytest.mark.parametrize('source', ['dailymotion', 'peertube', 'audius', 'nasa', 'fdroid', 'arxiv', 'torrents'])
def test_a_source_that_refuses_or_changed_is_explained(web, source, tmp_path):
    assert ask(web, source, 'moon', cache=str(tmp_path))['error']['kind'] == 'unavailable'
    for path in ('/dm', '/pt', '/audius/search', '/nasa', '/fdroid-search', '/arxiv', '/csv', '/academic/database.xml'):
        web.pages[path] = (200, {}, b'<p>Something new</p>')
    assert ask(web, source, 'moon', cache=str(tmp_path))['error']['kind'] == 'unavailable'


def test_dailymotions_videos_are_links_with_their_picture_and_only_those_named_so(web):
    web.json('/dm', {'list': [
        {'id': 'x1', 'title': 'Moon landing', 'url': 'https://www.dailymotion.com/video/x1', 'duration': 60, 'created_time': 1700000000,
         'thumbnail_360_url': 'https://s1.example/x1', 'owner.screenname': 'Space'},
        {'id': 'x2', 'title': 'Something else', 'url': 'https://www.dailymotion.com/video/x2'}]})
    video, = found(web, 'dailymotion', 'moon landng', newest=True)
    assert (video['link'], video['page'], video['title'], video['date'], video['thumbnail'], video['duration']) == \
        (True, False, 'Space', 1700000000, 'https://s1.example/x1', 60)
    assert web.asked[-1]['query']['sort'] == ['recent']


def test_peertube_offers_only_videos_that_can_be_looked_up(web):
    known = 'https://video.blender.org/videos/watch/ce608bcf-7efe-4cea-b79c-60302f84d869'
    web.json('/pt', {'data': [
        {'name': 'Blender today', 'url': known, 'duration': 748, 'publishedAt': '2023-12-21T17:44:26.580Z',
         'thumbnailUrl': 'https://sepia.example/p', 'channel': {'displayName': 'Developers'}},
        {'name': 'Blender elsewhere', 'url': 'https://unknown.example/videos/watch/ce608bcf-7efe-4cea-b79c-60302f84d869'}]})
    video, = found(web, 'peertube', 'blender', 'video')
    assert (video['url'], video['title'], video['date']) == (known, 'Developers', 1703180666)


def test_audius_songs_are_files_named_for_their_artist(web):
    song = {'id': 'gWd2p', 'title': 'Lofi: beat', 'duration': 191, 'release_date': '2022-04-07T07:03:00Z', 'permalink': '/b/lofi',
            'artwork': {'150x150': 'https://a.example/150.jpg'}, 'is_streamable': True, 'user': {'name': 'Bo'}}
    web.json('/audius/search', {'data': [song, {**song, 'id': 'paid', 'is_stream_gated': True}, {**song, 'id': 'n', 'is_streamable': False}]})
    file, = found(web, 'audius', 'lofi beat', 'audio')
    assert (file['name'], file['link'], file['mime'], file['folder']) == \
        ('Bo - Lofi beat.mp3', False, 'audio/mpeg', 'https://audius.co/b/lofi')
    assert file['url'].endswith('/audius/gWd2p/stream')


def test_nasas_pictures_and_videos_are_opened_to_their_best_file(web):
    listing = web.address + '/listing'
    web.json('/nasa', {'collection': {'items': [
        {'href': 'x', 'data': [{'title': 'Moon rocket', 'nasa_id': 'm 1', 'media_type': 'image', 'date_created': '2023-01-29T00:00:00Z'}],
         'links': [{'href': 'https://n.example/m 1~thumb.jpg', 'rel': 'preview'},
                   {'href': 'https://n.example/m 1~orig.jpg', 'rel': 'canonical', 'size': 5138022}]},
        {'href': listing, 'data': [{'title': 'Moon film', 'nasa_id': 'f', 'media_type': 'video', 'date_created': '2024-01-01T00:00:00Z'}]},
        {'href': 'x', 'data': [{'title': 'Mars', 'nasa_id': 'mars', 'media_type': 'image'}]}]}})
    web.json('/listing', ['https://n.example/f~orig.mp4', 'https://n.example/f~large.mp4', 'https://n.example/f.srt'])
    film, picture = found(web, 'nasa', 'moon', newest=True)
    assert (film['name'], film['url'], film['kind']) == ('Moon film.mp4', 'https://n.example/f~large.mp4', 'video')
    assert (picture['url'], picture['size'], picture['thumbnail']) == \
        ('https://n.example/m%201~orig.jpg', 5138022, 'https://n.example/m%201~thumb.jpg')
    assert 'year_start' in web.asked_for('/nasa')[0]['query']


PACKAGE = '''<a class="package-header" href="https://f-droid.org/en/packages/{0}"> <img class="package-icon" src="{3}" />
 <h4 class="package-name"> {1} </h4> <span class="package-summary">{2}</span><span class="package-license">MIT</span> </a>'''


def test_fdroids_apps_are_their_latest_apk(web):
    icon = 'https://f.example/icon.png'
    web.pages['/fdroid-search'] = (200, {}, '<title>F-Droid</title>'.encode() + ''.join([
        PACKAGE.format('org.a', 'NewPipe', 'A YouTube &amp; more frontend', icon),
        PACKAGE.format('org.gone', 'NewPipe old', 'Gone', icon), PACKAGE.format('org.b', 'Calculator', 'Sums', icon)]).encode())
    for package in ('org.a', 'org.gone'):
        web.json(f'/fdroid/api/v1/packages/{package}', {'suggestedVersionCode': 2, 'packages': [
            {'versionName': '1.1', 'versionCode': 2}, {'versionName': '1.0', 'versionCode': 1}]})
    web.file('/fdroid/repo/org.a_2.apk', size=777, mime='application/vnd.android.package-archive')
    app, = found(web, 'fdroid', 'newpipe')
    assert (app['name'], app['size'], app['kind'], app['title'], app['thumbnail']) == \
        ('NewPipe 1.1.apk', 777, 'archive', 'A YouTube & more frontend', icon)


def test_an_app_whose_server_is_slow_to_answer_is_still_offered(web, monkeypatch):
    web.pages['/fdroid-search'] = (200, {}, b'F-Droid' + PACKAGE.format('org.a', 'NewPipe', 'x', '').encode())
    web.json('/fdroid/api/v1/packages/org.a', {'suggestedVersionCode': 2, 'packages': [{'versionName': '1.1', 'versionCode': 2}]})
    monkeypatch.setattr(web.engine['search'], '_check', lambda result: None)
    assert names(found(web, 'fdroid', 'newpipe')) == ['NewPipe 1.1.apk']


def test_arxivs_papers_are_pdfs_with_their_authors(web):
    web.pages['/arxiv'] = (200, {}, '''<?xml version='1.0'?><feed xmlns="http://www.w3.org/2005/Atom"><entry>
        <id>https://arxiv.org/abs/2612.1v1</id><title>Motion World
          Models</title><published>2023-12-24T18:59:23Z</published>
        <link href="https://arxiv.org/abs/2612.1v1"/><link title="pdf" href="https://arxiv.org/pdf/2612.1v1"/>
        <author><name>X Li</name></author><author><name>Y Z</name></author><author><name>Z</name></author></entry></feed>'''.encode())
    paper, = found(web, 'arxiv', 'world models', 'document', newest=True)
    assert (paper['name'], paper['title'], paper['kind'], paper['url']) == \
        ('Motion World Models.pdf', 'X Li, Y Z and others', 'document', 'https://arxiv.org/pdf/2612.1v1')
    assert web.asked[-1]['query']['sortBy'] == ['submittedDate']


# --- Torrents ---

ONE, TWO, THREE = '1' * 40, '2' * 40, 'a' * 40


def torrent(name, infohash, seeds, **more):
    return {'name': name, 'infohash': infohash, 'size_bytes': 5, 'seeders': seeds, 'leechers': 1, 'created_unix': 1700000000, **more}


def catalogue(*items):
    return (200, {}, ('<rss>' + ''.join(f'<item><title>{name}</title><infohash>{infohash}</infohash><size>9</size></item>'
                                        for name, infohash in items) + '</rss>').encode())


def test_one_torrent_listed_twice_is_one_result_with_the_most_seeds(web, tmp_path):
    web.json('/csv', {'torrents': [torrent('Ubuntu 26.04', THREE.upper(), 3), torrent('Ubuntu 26.04 LTS', THREE, 40),
                                   torrent('Ubuntu 24.04', ONE, 0), torrent('Ubuntu', 'not a hash', 5), torrent('Debian', TWO, 9)]})
    web.pages['/academic/database.xml'] = catalogue(('Ubuntu dialogue corpus &amp; more', TWO))
    results = found(web, 'torrents', 'ubuntu 26.04', cache=str(tmp_path))
    assert [(r['name'], r['seeds']) for r in results] == [('Ubuntu 26.04 LTS', 40)]
    assert results[0]['url'].startswith(f'magnet:?xt=urn:btih:{THREE}&dn=Ubuntu%2026.04%20LTS&tr=')
    assert results[0]['link'] is True and results[0]['page'] is False
    assert web.asked_for('/csv')[0]['query']['q'] == ['ubuntu 26.04'], 'the version as it is typed'

    papers = found(web, 'torrents', 'dialogue corpus', cache=str(tmp_path))
    assert [(r['name'], r['seeds'], r['size']) for r in papers] == [('Ubuntu dialogue corpus & more', None, 9)]


def test_academic_torrents_catalogue_is_fetched_once_a_day_and_kept_when_it_cannot_be(web, tmp_path, monkeypatch):
    web.json('/csv', {'torrents': []})
    web.json('/links', {'hits': {'hits': []}})
    web.pages['/academic/database.xml'] = catalogue(('ImageNet', ONE))
    for _ in range(2):
        assert names(found(web, 'torrents', 'imagenet', cache=str(tmp_path))) == ['ImageNet']
    assert len(web.asked_for('/academic/database.xml')) == 1
    web.pages['/academic/database.xml'] = (503, {}, b'')
    later = time.time() + 2 * 86400
    monkeypatch.setattr(web.engine['torrents'].time, 'time', lambda: later)
    assert names(found(web, 'torrents', 'imagenet', cache=str(tmp_path))) == ['ImageNet']
    assert len(web.asked_for('/academic/database.xml')) == 2


def test_one_index_failing_leaves_the_others_torrents(web, tmp_path):
    web.json('/csv', {'torrents': [torrent('Ubuntu', ONE, 4)]})
    assert names(found(web, 'torrents', 'ubuntu', cache=str(tmp_path))) == ['Ubuntu']


def test_a_torrent_misspelled_is_asked_for_again_as_the_big_index_spells_it(web, tmp_path):
    web.pages['/csv'] = lambda request: (200, {}, json.dumps(
        {'torrents': [torrent('Big Buck Bunny', ONE, 4)] if request['query']['q'] == ['big buck bunny'] else []}).encode())
    web.pages['/academic/database.xml'] = catalogue(('Other', TWO))
    web.json('/links', {'hits': {'hits': [{'_source': {'url': 'http://a.example/Big.Buck.Bunny.mkv'}}]}})
    assert names(found(web, 'torrents', 'big buck buny', cache=str(tmp_path))) == ['Big Buck Bunny']


@pytest.mark.parametrize('name, kind', [
    ('Film (2024) 1080p x265', 'video'), ('Show S01E02', 'video'), ('Band - Album FLAC', 'audio'), ('Novel epub', 'document'),
    ('ubuntu-26.04-desktop-amd64.iso', 'archive'), ('Something', 'other')])
def test_a_torrents_kind_is_told_by_its_name(web, name, kind):
    assert web.engine['torrents']._kind_of(name) == kind

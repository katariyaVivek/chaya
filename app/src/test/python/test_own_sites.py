"""The person's own sites, read from a local server: what is found on them, what is remembered, and what is left alone."""
import importlib
import ipaddress
import json
import threading
import time

import pytest

from test_search import Web, fake_yt_dlp, names

HTML = {'Content-Type': 'text/html; charset=utf-8'}


@pytest.fixture
def web(monkeypatch, tmp_path):
    web = Web()
    web.search = importlib.import_module('chaya_engine.search')
    web.own = importlib.import_module('chaya_engine.own_sites')
    web.cache = str(tmp_path)
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: True)
    real_addresses = web.search._addresses
    monkeypatch.setattr(
        web.search, '_addresses',
        lambda host: [ipaddress.ip_address('93.184.216.34')] if host.endswith('.example') else real_addresses(host),
    )
    for name in ('NO_PROXY', 'no_proxy'):
        monkeypatch.setenv(name, '127.0.0.1,films.example')
    yield web
    web.server.shutdown()
    web.server.server_close()


def page(web, path, body, title='A page', head=''):
    web.pages[path] = (200, HTML, f'<html><head><title>{title}</title>{head}</head><body>{body}</body></html>'.encode())


def ask(web, words, kind=None, newest=False, site=None):
    return json.loads(web.search.search('mine', words, kind, web.cache, newest, [site or web.address]))


def found(web, *args, **more):
    answer = ask(web, *args, **more)
    assert 'error' not in answer, answer
    return answer['results']


def status(web, *sites):
    return json.loads(web.own.status(list(sites) or [web.address], web.cache))['sites']


def kept(web):
    return [file.name for file in web.own._place('', web.cache).parent.iterdir() if file.name != 'listed.json']


def later(web, monkeypatch, seconds):
    now = time.time() + seconds
    monkeypatch.setattr(web.own.time, 'time', lambda: now)


def test_a_sites_pages_and_files_are_found_misspelled_with_their_pictures(web):
    page(web, '/', '''<a href="/posts/raspberry-pi-cluster"><img src="/small.jpg" alt=""><h2>A Raspberry Pi cluster</h2> 3 min read</a>
        <a href="/files/moon.mp4">Get it</a> <a href="https://elsewhere.example/raspberry">Raspberry elsewhere</a>
        <a href="/login">Raspberry login</a>''')
    page(web, '/posts/raspberry-pi-cluster', '<a href="https://cdn.example/raspberry-notes.pdf">Notes</a>', 'Raspberry Pi cluster, built',
         '<meta property="og:image" content="https://i.example/big.jpg"><meta property="article:published_time" content="2023-05-01T10:00:00Z">')
    web.file('/files/moon.mp4', size=55)

    post, = found(web, 'raspbery pi')
    assert (post['name'], post['link'], post['page'], post['thumbnail'], post['date']) == \
        ('Raspberry Pi cluster, built', True, True, 'https://i.example/big.jpg', 1682935200)
    film, = found(web, 'moon')
    assert (film['name'], film['link'], film['page'], film['kind'], film['size'], film['folder']) == \
        ('moon.mp4', False, False, 'video', 55, web.address + '/')
    assert names(found(web, 'raspberry notes', 'document')) == []  # its server is not there
    assert not web.asked_for('/login')


def test_a_folder_of_files_is_read_with_its_sizes_and_dates_and_nothing_above_it(web):
    listing = '''<h1>Index of /pub/films</h1><pre><a href="../">../</a>
<a href="?C=M;O=A">Last modified</a>
<a href="old/">old/</a>                    01-Jan-2020 10:00       -
<a href="Big%20Buck%20Bunny.mkv">Big Buck Bu..&gt;</a>  22-Jul-2023 17:36    220617636
<a href="Bunny.mp4">Bunny.mp4</a>  2024-07-22 17:36  1.5M
</pre>'''
    page(web, '/pub/films/', listing, 'Index of /pub/films')
    page(web, '/pub/films/old/', '<a href="bunny.avi">bunny.avi</a>  01-Jan-2019 10:00  7', 'Index of /pub/films/old')
    page(web, '/pub/', '<a href="secret-bunny.mp4">x</a>', 'Index of /pub')
    index = web.own._read(web.address + '/pub/films/', web.cache, 5)
    assert {entry['name']: (entry['size'], entry['date']) for entry in index['entries'].values()} == {
        'Big Buck Bunny.mkv': (220617636, 1689984000), 'Bunny.mp4': (1572864, 1721606400), 'bunny.avi': (7, 1546300800)}
    assert not web.asked_for('/pub/')
    assert not [asked for asked in web.asked if asked['query']]


def test_the_newest_come_first(web):
    page(web, '/', '<a href="/2021/05/06/moon-one/">Moon one</a> <a href="/2023/01/02/moon-two/">The moon two again</a>'
                   '<a href="/moon">Moon</a>')
    assert names(found(web, 'moon', newest=True)) == ['The moon two again', 'Moon one', 'Moon']
    assert names(found(web, 'moon'))[0] == 'Moon'


def test_sitemaps_and_feeds_tell_of_pages_no_link_leads_to(web):
    page(web, '/', '', head='<link rel="alternate" type="application/rss+xml" href="/feed.xml">')
    web.pages['/robots.txt'] = (200, {'Content-Type': 'text/plain'}, f'Sitemap: {web.address}/maps.xml'.encode())
    web.pages['/maps.xml'] = (200, {'Content-Type': 'application/xml'}, f'''<?xml version="1.0"?><sitemapindex>
        <sitemap><loc>{web.address}/posts.xml</loc></sitemap></sitemapindex>'''.encode())
    web.pages['/posts.xml'] = (200, {'Content-Type': 'application/xml'}, f'''<?xml version="1.0"?><urlset><url>
        <loc>{web.address}/how-to-prune-roses.html</loc><lastmod>2023-02-03</lastmod>
        <image:image><image:loc>https://i.example/rose.jpg</image:loc></image:image></url></urlset>'''.encode())
    web.pages['/feed.xml'] = (200, {'Content-Type': 'application/rss+xml'}, f'''<?xml version="1.0"?><rss><channel><item>
        <title><![CDATA[Gardens & sheds, part 4]]></title><link>{web.address}/ep4</link><pubDate>Mon, 06 Feb 2023 10:00:00 GMT</pubDate>
        <enclosure url="{web.address}/audio/0412-final.mp3" type="audio/mpeg"/></item></channel></rss>'''.encode())
    web.file('/audio/0412-final.mp3', mime='audio/mpeg')

    rose, = found(web, 'prune roses')
    assert (rose['name'], rose['date'], rose['thumbnail']) == ('How to prune roses', 1675382400, 'https://i.example/rose.jpg')
    episode, = found(web, 'gardens sheds', 'audio')
    assert (episode['name'], episode['date'], episode['folder']) == ('Gardens & sheds, part 4.mp3', 1675677600, web.address + '/ep4')


def test_the_sites_own_search_is_asked_too(web):
    page(web, '/', '<form action="/find"><input type="hidden" name="in" value="all"><input type="search" name="s"></form>')
    web.pages['/find'] = lambda request: (200, HTML, b'<a href="/deep/rare-orchid">A rare orchid</a>')
    for _ in range(2):  # the first look at a site, and any after
        assert names(found(web, 'rare orchid')) == ['A rare orchid']
    assert web.asked_for('/find')[0]['query'] == {'s': ['rare orchid'], 'in': ['all']}


def test_what_is_known_of_a_page_stays_when_the_sites_search_finds_it_too(web, monkeypatch):
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: address.is_global or address.is_loopback)
    form = '<form action="/find"><input type="search" name="s"></form>'
    page(web, '/', form + '<a href="/moon-walk">Moon walk</a>')
    page(web, '/moon-walk', '<a href="/files/moon-map.pdf">Map</a>', 'Moon walk', '<meta property="og:type" content="video.other">'
         '<meta property="article:published_time" content="2026-05-04"><meta property="og:image" content="https://93.184.216.34/moon.jpg">')
    web.pages['/files/moon-map.pdf'] = (200, {'Content-Type': 'application/pdf'}, b'%PDF')
    web.pages['/find'] = (200, HTML, b'<a href="/moon-walk">Moon walk</a> <a href="/files/moon-map.pdf">Map</a>')
    status(web)
    walk, = found(web, 'moon walk', kind='video')
    assert walk['date'] and walk['thumbnail'] == 'https://93.184.216.34/moon.jpg'
    walk_map, = found(web, 'moon map', kind='document')
    assert (walk_map['title'], walk_map['folder']) == ('Moon walk', web.address + '/moon-walk')
    assert web.asked_for('/find')


def test_what_robots_txt_keeps_from_everyone_is_not_read(web):
    web.pages['/robots.txt'] = (200, {'Content-Type': 'text/plain'}, b'User-agent: *\nDisallow: /private/')
    page(web, '/', '<a href="/private/diary">My diary</a><a href="/open/letter">Open letter</a>')
    page(web, '/private/diary', '', 'The whole diary')
    page(web, '/open/letter', '', 'An open letter')
    status(web)
    assert web.asked_for('/open/letter') and not web.asked_for('/private/diary')


def test_a_big_site_is_read_on_from_where_it_was_left(web):
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(12)))
    for n in range(12):
        page(web, f'/p{n}', f'<a href="/file{n}.pdf">x</a>', f'Page number {n}')
    first = web.own._read(web.address + '/', web.cache, 0)
    assert first['queue'] and first['entries']
    while web.own._read(web.address + '/', web.cache, 0)['queue']:
        pass
    assert all(len(web.asked_for(f'/p{n}')) == 1 for n in range(12)), 'each page once'
    assert len(web.own._load(web.address + '/', web.cache)['entries']) == 24


def test_a_site_that_asks_to_wait_is_read_on_later_without_losing_a_page(web, monkeypatch):
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(4)))
    for n in range(4):
        page(web, f'/p{n}', '', f'Whole title {n}')
    web.pages['/p0'] = (429, {}, b'')
    assert status(web)[0]['whole'] is False
    page(web, '/p0', '', 'Whole title 0')
    later(web, monkeypatch, 60)
    assert status(web)[0]['whole'] is True
    assert len(web.asked_for('/p0')) == 2
    assert sorted(names(found(web, 'whole title'))) == [f'Whole title {n}' for n in range(4)]


def failing(web, monkeypatch, paths, times=10**6):
    """The connection to [paths] is lost the next [times] they are asked for; what was asked is in the list returned."""
    fetch, lost = web.own._fetch, []

    def fetched(url, *session):
        path = url.removeprefix(web.address)
        if (paths is None or path in paths) and len(lost) < times:
            lost.append(path)
            raise web.own.requests.ConnectionError()
        return fetch(url, *session)

    monkeypatch.setattr(web.own, '_fetch', fetched)
    return lost


def test_a_page_that_is_not_there_for_a_moment_is_asked_again_before_anything_is_forgotten(web, monkeypatch):
    page(web, '/', '<a href="/the-album">The album</a>')
    page(web, '/the-album', '<a href="/deep/moon-garden">Moon garden</a>', 'The album')
    page(web, '/deep/moon-garden', '', 'Moon garden')
    status(web)
    later(web, monkeypatch, 4 * 86400)
    lost = failing(web, monkeypatch, ['/the-album'], times=1)
    status(web)
    assert status(web)[0]['whole'] and lost == ['/the-album']
    assert len(web.asked_for('/the-album')) == 2
    assert names(found(web, 'moon garden')) == ['Moon garden']

    later(web, monkeypatch, 8 * 86400)
    lost = failing(web, monkeypatch, ['/the-album'])
    for _ in range(3):
        status(web)
    assert status(web)[0]['whole'] and lost == ['/the-album'] * 2, 'not asked for ever'
    assert names(found(web, 'moon garden')) == ['Moon garden'], 'known from the reading before'
    later(web, monkeypatch, 12 * 86400)
    for _ in range(3):
        status(web)
    assert found(web, 'moon garden') == [], 'gone for two readings'


def test_a_lost_connection_does_not_use_up_the_pages_still_to_read(web, monkeypatch):
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(20)))
    for n in range(20):
        page(web, f'/p{n}', '', f'Whole title {n}')
    monkeypatch.setattr(web.own, 'LISTING_SECONDS', 0)
    status(web)
    monkeypatch.setattr(web.own, 'LISTING_SECONDS', 25)
    with monkeypatch.context() as offline:
        lost = failing(web, offline, None)
        status(web)
    assert 0 < len(lost) <= 2 * web.own.PAGES_AT_ONCE, 'those already asked for, and no more'
    assert status(web)[0]['whole']
    assert all(len(web.asked_for(f'/p{n}')) == 1 for n in range(20))


def test_a_page_its_server_fails_to_make_is_asked_again(web):
    page(web, '/', '<a href="/moon-garden">A garden</a>')
    page(web, '/moon-garden', '', 'Moon garden, whole')
    whole, answers = web.pages['/moon-garden'], [(500, {}, b'')]
    web.pages['/moon-garden'] = lambda request: answers.pop() if answers else whole
    status(web)
    status(web)
    assert names(found(web, 'moon garden whole')) == ['Moon garden, whole']


def test_a_feed_does_not_make_a_video_a_page_again(web, monkeypatch):
    page(web, '/', '<a href="/moon-walk">Moon walk</a>', head='<link rel="alternate" type="application/rss+xml" href="/feed">')
    page(web, '/moon-walk', '', 'Moon walk', '<meta property="og:type" content="video.other">')
    web.pages['/feed'] = (200, {'Content-Type': 'application/rss+xml'},
                          b'<rss><channel><item><title>Moon walk</title><link>/moon-walk</link></item></channel></rss>')
    status(web)
    later(web, monkeypatch, 20 * 60)
    status(web)
    assert len(web.asked_for('/feed')) == 2
    assert names(found(web, 'moon walk', kind='video')) == ['Moon walk']


def test_what_is_new_is_seen_soon_and_what_is_gone_is_forgotten_at_the_next_reading(web, monkeypatch):
    page(web, '/', '<a href="/old-story">The old story</a>')
    assert status(web) == [{'address': web.address + '/', 'count': 1, 'whole': True, 'plugin': False, 'problem': None}]
    page(web, '/', '<a href="/new-story">The new story</a>')
    assert names(found(web, 'new story')) == [], 'read a moment ago'
    later(web, monkeypatch, 20 * 60)
    assert names(found(web, 'new story')) == ['The new story']
    assert names(found(web, 'old story')) == ['The old story']
    later(web, monkeypatch, 4 * 86400)
    assert names(found(web, 'old story')) == []


def test_a_site_that_is_away_answers_from_what_is_remembered(web, monkeypatch):
    page(web, '/', '<a href="/old-story">The old story</a>')
    status(web)
    web.pages['/'] = (503, {}, b'')
    later(web, monkeypatch, 4 * 86400)
    assert names(found(web, 'old story')) == ['The old story']


@pytest.mark.parametrize('answer, problem, kind', [
    ((429, {}, b''), 'rate_limited', 'rate_limited'), ((403, {}, b''), 'unavailable', 'unavailable')])
def test_a_site_that_cannot_be_read_says_why(web, answer, problem, kind):
    web.pages['/'] = answer
    assert status(web)[0]['problem'] == problem
    assert ask(web, 'story')['error']['kind'] == kind


def test_a_site_not_there_and_one_that_shows_nothing_are_told_apart(web):
    page(web, '/', '<script>draw()</script>')
    empty, gone = status(web, web.address, 'http://127.0.0.1:9/')
    assert (empty['problem'], gone['problem']) == ('empty', 'network')
    assert ask(web, 'story', site='http://127.0.0.1:9/')['error']['kind'] == 'network'
    assert found(web, 'story') == []


def test_a_site_never_leads_onto_the_persons_own_network(web, monkeypatch):
    port = web.server.server_port
    addresses = web.search._addresses
    monkeypatch.setattr(web.search, '_addresses', lambda host: addresses('93.184.216.34' if host == 'films.example' else host))
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: str(address) != '127.0.0.1')
    page(web, '/', '<a href="/a">A router page</a>')
    assert web.own._fetch(f'http://127.0.0.1:{port}/') is None
    assert web.asked == []


def test_only_sites_still_listed_are_remembered(web):
    page(web, '/', '<a href="/a-story">A story</a>')
    page(web, '/b/', '<a href="/b/c-story">C story</a>')
    status(web, web.address, web.address + '/b/')
    assert len(kept(web)) == 2
    status(web, web.address)
    assert len(kept(web)) == 1
    assert json.loads(web.own.status('', web.cache)) == {'sites': []}
    assert kept(web) == []


def test_a_site_removed_while_it_is_read_does_not_come_back(web):
    asked, answer = threading.Event(), threading.Event()

    def slow(request):
        asked.set()
        answer.wait(10)
        return 200, HTML, b'<title>Front</title><a href="/a-story">A story</a>'

    web.pages['/'] = slow
    reading = threading.Thread(target=status, args=(web,))
    reading.start()
    assert asked.wait(10)
    assert status(web, web.address + '/b/')  # another list, without it
    answer.set()
    reading.join(10)
    assert kept(web) == [web.own._place(web.address + '/b/', web.cache).name]


def test_a_picture_on_the_persons_own_network_is_not_shown(web, monkeypatch):
    monkeypatch.setattr(web.search, '_on_the_internet', lambda address: address.is_global or address.is_loopback)
    pictures = {'router': 'https://192.168.1.1/admin.png', 'site': 'https://93.184.216.34/moon.jpg'}
    for name, picture in pictures.items():
        page(web, f'/moon-{name}', '', f'Moon by {name}', f'<meta property="og:image" content="{picture}">')
    page(web, '/', '<a href="/moon-router">Moon by router</a> <a href="/moon-site">Moon by site</a>')
    assert {result['name']: result['thumbnail'] for result in found(web, 'moon by')} == \
        {'Moon by router': None, 'Moon by site': pictures['site']}


def test_an_address_is_taken_as_it_is_typed(web):
    typed = 'example.org/films\n  https://a.example/#top\n\nftp://a.example\nnot a site\nexample.org/films'
    assert web.own.addresses(typed) == ['https://example.org/films', 'https://a.example/']
    assert web.own.addresses('example.org?album=7') == ['https://example.org/?album=7']


def test_an_album_named_after_the_question_mark_is_one_too(web):
    web.pages['/'] = lambda request: (200, HTML, b'<title>Summer trip</title><a href="/files/001.pdf">1</a>'
                                      if 'album' in request['query'] else b'<title>Front</title>')
    web.pages['/files/001.pdf'] = (200, {'Content-Type': 'application/pdf'}, b'%PDF')
    assert sorted(names(found(web, 'summer trip', site=web.address + '?album=7'))) == ['001.pdf', 'Summer trip']


def test_a_channel_is_listed_and_searched_through_yt_dlp(web, monkeypatch):
    def video(n, title):
        return {'url': f'https://www.youtube.com/watch?v={n}', 'title': title, 'timestamp': 1700000000 + n}

    channel = 'https://www.youtube.com/@NASA'
    fake_yt_dlp(monkeypatch, {f'{channel}/videos': [video(1, 'Artemis launch'), video(2, 'Mars')],
                              f'{channel}/search?query=artemis': [video(3, 'Artemis splashdown')]})
    results = found(web, 'artemis', site='www.youtube.com/@NASA', newest=True)
    assert names(results) == ['Artemis splashdown', 'Artemis launch']
    assert all(result['link'] and not result['page'] for result in results)
    assert web.asked == []


def test_an_album_is_read_with_the_photos_it_leads_to_and_not_the_rest_of_its_site(web):
    picture = '<a href="{0}"><img src="/thumbs/x.jpg" alt=""></a>'.format
    page(web, '/albums/539450', f'''<a href="/popular">Popular albums</a> <a href="/"><img src="/logo.png"></a>
        {picture('/photo/123')} {picture('https://cdn.example/files/002.jpg')} {picture('/login')} <a href="/albums/5394501">Another album</a>
        <a href="/albums/539450/part-2">Second day</a> <a href="https://elsewhere.example/more">Elsewhere</a>''', 'Summer trip to Norway')
    page(web, '/albums/539450/part-2', '<a href="/files/clip.mp4">Get</a>', 'Second day in Bergen')
    page(web, '/photo/123', f'''<video src="/files/fjord.mp4"></video> {picture('/photo/999')} <a href="/deeper">A deeper page</a>''', 'By the water')
    page(web, '/albums/5394501', '', 'Another album altogether')
    for path in ('/files/002.jpg', '/files/clip.mp4', '/files/fjord.mp4'):
        web.file(path)
    site = web.address + '/albums/539450'
    state, = status(web, site)
    assert state['whole'] is True
    for path in ('/popular', '/login', '/photo/999', '/deeper', '/', '/albums/5394501'):
        assert not web.asked_for(path), path

    entries = web.own._load(site, web.cache)['entries']
    assert {url.rsplit('/', 1)[-1]: entry['on'] for url, entry in entries.items() if entry['what'] == 'file'} == {
        '002.jpg': 'Summer trip to Norway', 'clip.mp4': 'Second day in Bergen', 'fjord.mp4': 'By the water'}
    album, = found(web, 'summer trip norway', site=site)
    assert (album['url'], album['page']) == (site, True)  # the CDN is not there, or its picture would be here too
    film, = [result for result in found(web, 'second day bergen', site=site) if not result['link']]
    assert (film['name'], film['title'], film['folder']) == ('clip.mp4', 'Second day in Bergen', site + '/part-2')
    assert 'fjord.mp4' in names(found(web, 'by the water', 'video', site=site))


def test_a_file_is_found_by_the_album_it_is_in_and_its_own_name_together(web):
    page(web, '/albums/7', '<a href="/files/001.jpg">1</a> <a href="/files/002.jpg">2</a>', 'Summer trip')
    for path in ('/files/001.jpg', '/files/002.jpg'):
        web.file(path, mime='image/jpeg')
    site = web.address + '/albums/7'
    assert names(found(web, 'sumer trip', 'picture', site=site)) == ['001.jpg', '002.jpg']
    assert names(found(web, 'summer trip 002', 'picture', site=site))[0] == '002.jpg'


def test_a_single_video_page_listed_is_found_itself(web, monkeypatch):
    page(web, '/videos/2829033', '', 'Walking the ridge', '<meta property="og:type" content="video.other"><meta property="og:image" content="https://i.example/r.jpg">')
    video, = found(web, 'walking ridge', 'video', site=web.address + '/videos/2829033')
    assert (video['name'], video['page'], video['thumbnail']) == ('Walking the ridge', True, 'https://i.example/r.jpg')

    # And one yt-dlp knows, which it tells of by itself and not as a list
    def not_asked(url):
        raise AssertionError(f'{url} was read as a page')

    monkeypatch.setattr(web.own, '_fetch', not_asked)
    address = 'https://vimeo.com/76979871'
    known = {'title': 'The new player', 'webpage_url': address, 'url': 'https://cdn.example/x.mp4'}
    monkeypatch.setattr('yt_dlp.YoutubeDL', type('Fake', (), {
        'build_request_director': lambda self, handlers: None,
        '__init__': lambda self, options: None, '__enter__': lambda self: self, '__exit__': lambda self, *args: None,
        'extract_info': lambda self, asked, download: known}))
    assert [result['url'] for result in found(web, 'new player', site=address)] == [address]


def test_an_address_that_leads_elsewhere_is_read_where_it_ends(web, monkeypatch):
    # The same server under another name stands for another site
    monkeypatch.setattr(web.search, '_addresses', lambda host: [web.search.ipaddress.ip_address('127.0.0.1')])
    moved = web.address.replace('127.0.0.1', 'films.example') + '/new/album/'
    web.pages['/albums/8'] = (301, {'Location': moved}, b'')
    page(web, '/new/album/', '<a href="/new/album/fjords">Fjords by boat</a> <a href="/other">Another thing here</a>'
         '<a href="/new/album/private">A private one</a>', 'Moved album')
    # What the site it is on now asks programs to leave alone
    web.pages['/robots.txt'] = lambda request: (200, {'Content-Type': 'text/plain'},
                                                b'User-agent: *\nDisallow: /new/album/private'
                                                if 'films.example' in request['headers']['Host'] else b'')
    page(web, '/new/album/fjords', '', 'Fjords by boat, whole')
    web.pages['/other'] = (200, HTML, b'')
    site = web.address + '/albums/8'
    assert sorted(names(found(web, 'moved album', site=site))) == ['Moved album']
    assert names(found(web, 'fjords by boat', site=site)) == ['Fjords by boat, whole']
    assert not web.asked_for('/other') and not web.asked_for('/new/album/private')


def test_a_page_that_says_it_is_a_video_stays_one_when_only_its_link_is_met_again(web, monkeypatch):
    page(web, '/', '<a href="/moon-walk">Moon walk</a>')
    page(web, '/moon-walk', '', 'Moon walk', '<meta property="og:type" content="video.other">')
    assert names(found(web, 'moon walk', kind='video')) == ['Moon walk']
    later(web, monkeypatch, 20 * 60)  # the front page alone is read again
    status(web)
    assert names(found(web, 'moon walk', kind='video')) == ['Moon walk']


def test_a_search_box_whose_address_has_escapes_is_asked_at_it(web):
    page(web, '/', '<form action="/my%20search/%s"><input type="search" name="q"></form>')
    parsed = web.own._parsed(web.own._Page(web.address + '/', 'text/html', web.pages['/'][2]))
    assert parsed.search_box().replace('%s', 'moon') == web.address + '/my%20search/%25s?q=moon'


def test_a_site_that_moved_is_read_though_its_robots_txt_cannot_be_had(web, monkeypatch):
    monkeypatch.setattr(web.search, '_addresses', lambda host: [web.search.ipaddress.ip_address('127.0.0.1')])
    moved = web.address.replace('127.0.0.1', 'films.example')
    web.pages['/albums/8'] = (301, {'Location': moved + '/new/album/'}, b'')
    page(web, '/new/album/', '', 'Moved album')
    lost = failing(web, monkeypatch, [moved + '/robots.txt'])
    assert names(found(web, 'moved album', site=web.address + '/albums/8')) == ['Moved album'] and lost


def test_the_tracks_of_a_sound_site_are_sounds(web, monkeypatch):
    for account, kind in (('https://soundcloud.com/someone', 'audio'), ('https://someone.bandcamp.com/music', 'audio'),
                          ('https://vimeo.com/channels/staffpicks', 'video')):
        fake_yt_dlp(monkeypatch, {account: [{'url': account + '/moonlight', 'title': 'Moonlight'}]})
        assert [result['kind'] for result in found(web, 'moonlight', kind, site=account)] == [kind], account


def test_every_site_of_a_full_list_is_read_at_once(web, monkeypatch):
    sites = [f'https://{n}.example/' for n in range(web.own.MOST_SITES)]
    together = threading.Barrier(len(sites), timeout=5)

    def read(site, cache_dir, seconds):
        together.wait()  # breaks unless all of them are here
        return {**web.own._new(site), 'entries': {site + 'moon': {'what': 'page', 'kind': 'other', 'name': 'Moon'}}, 'round': 1}

    monkeypatch.setattr(web.own, '_read', read)
    assert [site['count'] for site in json.loads(web.own.status(sites, web.cache))['sites']] == [1] * len(sites)
    assert len(json.loads(web.search.search('mine', 'moon', None, web.cache, False, sites))['results']) == len(sites)


def test_the_program_reads_the_sites_it_is_given(web, capsys):
    cli = importlib.import_module('chaya_engine.cli')
    page(web, '/', '<a href="/a-story">A story</a>')
    assert cli.main(['sites', '--cache', web.cache, '--site', web.address]) == 0
    assert json.loads(capsys.readouterr().out.strip().splitlines()[-1])['sites'][0]['count'] == 1


# --- What is known, at once ---


def known(web, words, kind=None, newest=False, site=None):
    answer = json.loads(web.search.search('known', words, kind, web.cache, newest, [site or web.address]))
    assert 'error' not in answer, answer
    return answer['results']


def test_what_is_remembered_is_told_without_asking_the_site(web):
    page(web, '/', '<a href="/files/moon.mp4">Get it</a> <a href="/moon-garden">Moon garden</a>')
    page(web, '/moon-garden', '', 'Moon garden')
    web.file('/files/moon.mp4')
    assert known(web, 'moon') == [], 'nothing is known yet'
    assert not web.asked
    status(web)
    web.asked.clear()
    assert sorted(names(known(web, 'moon'))) == ['Moon garden', 'moon.mp4']
    assert names(known(web, 'moon', kind='video')) == ['moon.mp4']
    assert names(known(web, 'mon gardn')) == ['Moon garden']
    assert not web.asked, 'nobody is asked'


def test_what_a_search_reads_is_known_to_the_next_and_what_is_removed_is_not(web, monkeypatch):
    page(web, '/', '<a href="/old-story">The old story</a>')
    status(web)
    assert names(known(web, 'story')) == ['The old story']
    page(web, '/', '<a href="/new-story">The new story</a>')
    later(web, monkeypatch, 20 * 60)
    found(web, 'story')
    assert sorted(names(known(web, 'story'))) == ['The new story', 'The old story']
    web.own.status([], web.cache)
    assert known(web, 'story') == []


def test_what_another_program_remembered_since_is_known_too(web):
    page(web, '/', '<a href="/old-story">The old story</a>')
    status(web)
    assert names(known(web, 'story')) == ['The old story']
    index = web.own._load(web.address + '/', web.cache)
    index['entries'] = {web.address + '/other-story': {**next(iter(index['entries'].values())), 'name': 'Another story'}}
    web.own._save(index, web.cache)  # Windows asks a new program each time
    assert names(known(web, 'story')) == ['Another story']


def test_only_so_much_is_kept_at_hand(web, monkeypatch):
    monkeypatch.setattr(web.own, 'MOST_AT_HAND', 2)
    for site in ('/a/', '/b/', '/c/'):
        page(web, site, f'<a href="{site}story">The story</a>')
    status(web, *[web.address + site for site in ('/a/', '/b/', '/c/')])
    web.own._hand.clear()
    for site in ('/a/', '/b/', '/c/', '/a/'):
        assert names(known(web, 'story', site=web.address + site)) == ['The story']
        assert sum(len(index['entries']) for _, index, _ in web.own._hand.values()) <= 2


def test_a_picture_whose_server_is_slow_to_be_found_does_not_hold_up_what_is_known(web, monkeypatch):
    page(web, '/', '<a href="/moon">The moon</a>')
    page(web, '/moon', '', 'The moon', '<meta property="og:image" content="https://i.example/moon.jpg">')
    status(web)
    assert known(web, 'moon')[0]['thumbnail'] == 'https://i.example/moon.jpg'
    told = threading.Event()
    is_public = web.search._is_public
    monkeypatch.setattr(web.search, '_is_public', lambda url: told.wait(20) if 'i.example' in url else is_public(url))
    try:
        assert known(web, 'moon')[0]['thumbnail'] is None
    finally:
        told.set()


# --- Reading fast ---


def test_pages_that_are_gone_do_not_keep_a_search_beyond_its_time(web, monkeypatch):
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(60)))
    monkeypatch.setattr(web.own, 'LISTING_SECONDS', 0)
    status(web)  # the front page and little more; none of the others is there
    web.asked.clear()
    status(web)
    asked = [request for request in web.asked if request['path'].startswith('/p')]
    assert 0 < len(asked) <= web.own.PAGES_AT_ONCE
    monkeypatch.setattr(web.own, 'LISTING_SECONDS', 25)
    assert status(web)[0]['whole']


def test_a_sites_pages_come_over_a_few_connections_used_again(web, monkeypatch):
    web.server.RequestHandlerClass.protocol_version = 'HTTP/1.1'
    connections, connected = [], web.server.process_request
    monkeypatch.setattr(web.server, 'process_request', lambda *request: (connections.append(1), connected(*request)))
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(40)))
    for n in range(40):
        page(web, f'/p{n}', '', f'Whole title {n}')
        web.pages[f'/p{n}'][1]['Set-Cookie'] = 'who=me'
    assert status(web)[0]['whole']
    assert all(len(web.asked_for(f'/p{n}')) == 1 for n in range(40))
    assert len(connections) <= web.own.PAGES_AT_ONCE + 3, 'one a page would be 40'
    assert not [request for request in web.asked if 'Cookie' in request['headers']], 'no page is told of another'


def test_a_connection_closed_as_it_is_used_again_loses_no_page(web):
    # The server says that it keeps the connection, and closes it: what one that waited too long meets
    handler = web.server.RequestHandlerClass
    handler.protocol_version = 'HTTP/1.1'
    sends = handler.end_headers

    def closing(self):
        sends(self)
        self.close_connection = True

    handler.end_headers = closing
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(30)))
    for n in range(30):
        page(web, f'/p{n}', '', f'Whole title {n}')
    assert status(web)[0]['whole']
    assert web.own._load(web.address + '/', web.cache)['missed'] == []
    assert len(found(web, 'whole title')) == 30


def test_a_slow_page_does_not_hold_up_the_others(web, monkeypatch):
    page(web, '/', ''.join(f'<a href="/p{n}">Page number {n}</a>' for n in range(8)))
    for n in range(8):
        page(web, f'/p{n}', '', f'Whole title {n}')
    others, slow = threading.Event(), web.pages['/p0']

    def answer(request):
        others.wait(20)  # longer than a page is waited for
        return slow
    last = web.pages['/p7']
    web.pages['/p0'] = answer
    web.pages['/p7'] = lambda request: (others.set(), last)[1]
    assert status(web)[0]['whole']
    assert len(web.asked_for('/p0')) == 1, 'it was not given up'
    assert len(found(web, 'whole title')) == 8


# --- Public-only isolation ---


def _start_recorder_server(host='127.0.0.1', status_code=200, body=b'<html></html>', headers=None):
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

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


def test_listing_an_account_site_refuses_loopback_and_ignores_proxy(web, monkeypatch, tmp_path):
    import socket

    proxy, proxy_asked = _start_recorder_server('127.0.0.1', status_code=200, body=b'<html>proxied</html>')
    local_asked = []
    real_create_connection = socket.create_connection
    real_getaddrinfo = socket.getaddrinfo

    def spy_create_connection(address, *args, **kwargs):
        if address[0] in ('127.0.0.1', '127.0.0.2', '::1'):
            local_asked.append(address)
        return real_create_connection(address, *args, **kwargs)

    def fake_getaddrinfo(host, port, *args, **kwargs):
        if host == 'vimeo.com':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('127.0.0.2', port or 0))]
        return real_getaddrinfo(host, port, *args, **kwargs)

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.delenv(name, raising=False)
        proxy_url = f'http://127.0.0.1:{proxy.server_port}'
        for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy'):
            monkeypatch.setenv(name, proxy_url)
        monkeypatch.setattr(web.search, '_on_the_internet', lambda address: address.is_global)
        monkeypatch.setattr(socket, 'getaddrinfo', fake_getaddrinfo)
        monkeypatch.setattr(socket, 'create_connection', spy_create_connection)

        site, = status(web, 'http://vimeo.com/76979871')
        assert site['count'] == 0
        assert web.own._load('http://vimeo.com/76979871', web.cache)['problem'] == 'network'
        assert proxy_asked == []
        assert local_asked == []
    finally:
        proxy.shutdown()
        proxy.server_close()


def test_youtube_channel_search_refuses_loopback_and_ignores_proxy(web, monkeypatch):
    import socket

    proxy, proxy_asked = _start_recorder_server('127.0.0.1', status_code=200, body=b'<html>proxied</html>')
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
        monkeypatch.setattr(web.search, '_on_the_internet', lambda address: address.is_global)
        monkeypatch.setattr(socket, 'getaddrinfo', fake_getaddrinfo)
        monkeypatch.setattr(socket, 'create_connection', spy_create_connection)

        index = {'account': True, 'site': 'https://www.youtube.com/@NASA', 'form': None, 'at': 'https://www.youtube.com/@NASA'}
        assert web.own._ask(index, 'artemis', web.cache) == {}
        assert proxy_asked == []
        assert local_asked == []
    finally:
        proxy.shutdown()
        proxy.server_close()


def test_your_sites_search_ignores_proxy_netrc_and_blocks_redirect_to_local(web, monkeypatch, tmp_path):
    proxy, proxy_asked = _start_recorder_server('127.0.0.1', status_code=200, body=b'<html>proxied</html>')
    local, local_asked = _start_recorder_server('127.0.0.2', status_code=200, body=b'<title>Router</title>')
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

        page(web, '/', '<a href="/moon-walk">Moon walk</a><a href="/hop">Hop</a>')
        web.pages['/hop'] = (302, {'Location': f'http://127.0.0.2:{local.server_port}/admin'}, b'')

        assert names(found(web, 'moon walk')) == ['Moon walk']
        assert proxy_asked == []
        assert local_asked == []
        assert web.asked and all('Authorization' not in req['headers'] for req in web.asked)
    finally:
        proxy.shutdown()
        proxy.server_close()
        local.shutdown()
        local.server_close()


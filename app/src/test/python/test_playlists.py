"""Flat listing of YouTube playlists and channels, with a stand-in for yt-dlp (no network)."""
import json
import socket

import pytest
from yt_dlp.utils import DownloadError, GeoRestrictedError

from chaya_engine import cli, playlists, search
from test_search import _start_local_server


class FakeYdl:
    """Stand-in for yt_dlp.YoutubeDL that records options and URLs and yields saved entries lazily."""

    def __init__(self, options, result=None, error=None, seen=None):
        self.options = options
        self._result = result
        self._error = error
        if seen is not None:
            seen['options'] = dict(options)
            seen['urls'] = []
        self._seen = seen

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False

    def extract_info(self, url, download=False, ie_key=None, process=True):
        if self._seen is not None:
            self._seen['urls'].append((url, download))
        if self._error is not None:
            raise self._error
        return self._result


def _factory(result=None, error=None, seen=None):
    return lambda options: FakeYdl(options, result=result, error=error, seen=seen)


def _list(tmp_path, url, result=None, error=None, seen=None):
    out = tmp_path / 'playlist.jsonl'
    stop = tmp_path / 'stop'
    raw = playlists.list_playlist(url, str(tmp_path), str(out), str(stop),
                                  ydl_factory=_factory(result=result, error=error, seen=seen))
    return json.loads(raw), out, stop


def test_playlist_is_listed_flat_with_watch_addresses_and_no_cookies(tmp_path):
    seen = {}
    info = {
        '_type': 'playlist',
        'id': 'PL123',
        'title': 'Field recordings',
        'entries': iter([
            {
                'id': 'abc12345678',
                'title': 'Morning rain',
                'duration': 185,
                'thumbnails': [
                    {'url': 'https://i.ytimg.com/vi/abc12345678/default.jpg', 'width': 120, 'height': 90},
                    {'url': 'https://i.ytimg.com/vi/abc12345678/hqdefault.jpg', 'width': 480, 'height': 360},
                ],
                'url': 'abc12345678',
            },
            {
                'id': 'def87654321',
                'title': 'Evening wind',
                'duration': 42.5,
                'thumbnail': 'https://i.ytimg.com/vi/def87654321/hqdefault.jpg',
                'url': 'https://www.youtube.com/watch?v=def87654321',
            },
        ]),
    }

    summary, out, _ = _list(tmp_path, 'https://www.youtube.com/playlist?list=PL123', result=info, seen=seen)

    assert summary == {'count': 2, 'skipped': 0, 'title': 'Field recordings'}
    assert seen['urls'] == [('https://www.youtube.com/playlist?list=PL123', False)]
    assert seen['options']['extract_flat'] is True
    assert seen['options']['noplaylist'] is False
    assert seen['options']['skip_download'] is True
    assert 'cookiefile' not in seen['options']

    assert out.exists()
    assert not (tmp_path / 'playlist.jsonl.partial').exists()
    entries = [json.loads(line) for line in out.read_text(encoding='utf-8').splitlines()]
    assert entries == [
        {
            'id': 'abc12345678',
            'title': 'Morning rain',
            'duration': 185,
            'thumbnail': 'https://i.ytimg.com/vi/abc12345678/hqdefault.jpg',
            'url': 'https://www.youtube.com/watch?v=abc12345678',
        },
        {
            'id': 'def87654321',
            'title': 'Evening wind',
            'duration': 42.5,
            'thumbnail': 'https://i.ytimg.com/vi/def87654321/hqdefault.jpg',
            'url': 'https://www.youtube.com/watch?v=def87654321',
        },
    ]


def test_bare_channel_addresses_are_sent_to_their_videos_page():
    assert playlists.normalize_url('https://www.youtube.com/@creator') == 'https://www.youtube.com/@creator/videos'
    assert playlists.normalize_url('https://www.youtube.com/@creator/') == 'https://www.youtube.com/@creator/videos'
    assert playlists.normalize_url('https://m.youtube.com/channel/UC12345') == 'https://m.youtube.com/channel/UC12345/videos'
    assert playlists.normalize_url('https://youtube.com/c/SomeChannel/') == 'https://youtube.com/c/SomeChannel/videos'
    assert playlists.normalize_url('https://www.youtube.com/user/OldUser') == 'https://www.youtube.com/user/OldUser/videos'
    assert playlists.normalize_url('https://www.youtube.com/@creator?si=xyz') == 'https://www.youtube.com/@creator/videos?si=xyz'
    # Already tabbed or playlist URLs stay as given.
    assert playlists.normalize_url('https://www.youtube.com/@creator/videos') == 'https://www.youtube.com/@creator/videos'
    assert playlists.normalize_url('https://www.youtube.com/@creator/shorts') == 'https://www.youtube.com/@creator/shorts'
    assert playlists.normalize_url('https://www.youtube.com/playlist?list=PL123') == 'https://www.youtube.com/playlist?list=PL123'
    assert playlists.normalize_url('https://www.youtube.com/watch?v=abc&list=PL123') == 'https://www.youtube.com/watch?v=abc&list=PL123'


def test_listing_a_bare_channel_normalizes_url_before_calling_yt_dlp(tmp_path):
    seen = {}
    info = {
        '_type': 'playlist',
        'title': 'Creator - Videos',
        'entries': [{'id': 'vid001', 'title': 'First upload', 'duration': 60}],
    }

    summary, out, _ = _list(tmp_path, 'https://www.youtube.com/@creator', result=info, seen=seen)

    assert summary == {'count': 1, 'skipped': 0, 'title': 'Creator - Videos'}
    assert seen['urls'] == [('https://www.youtube.com/@creator/videos', False)]
    entries = [json.loads(line) for line in out.read_text(encoding='utf-8').splitlines()]
    assert [e['id'] for e in entries] == ['vid001']


def test_live_upcoming_private_deleted_and_tab_entries_are_skipped(tmp_path):
    info = {
        '_type': 'playlist',
        'title': 'Mixed list',
        'entries': [
            {'id': 'good1', 'title': 'Saved video', 'duration': 120},
            {'id': 'live1', 'title': 'Live now', 'live_status': 'is_live'},
            {'id': 'live2', 'title': 'Live flag', 'is_live': True},
            {'id': 'up1', 'title': 'Premiere soon', 'live_status': 'is_upcoming'},
            {'id': 'post1', 'title': 'Just ended', 'live_status': 'post_live'},
            {'id': 'priv1', 'title': '[Private video]'},
            {'id': 'del1', 'title': '[Deleted video]'},
            {'id': 'unav1', 'title': '[Unavailable video]'},
            {'id': 'mem1', 'title': 'Members talk', 'availability': 'subscriber_only'},
            {'id': 'priv2', 'title': 'Secret', 'availability': 'private'},
            {'id': 'tab1', 'title': 'Shorts', 'ie_key': 'YoutubeTab'},
            {'id': 'subpl1', 'title': 'Nested', '_type': 'playlist'},
            {'id': '', 'title': 'No id'},
            {'id': 'notitle', 'title': '   '},
            None,
            {'id': 'vod1', 'title': 'Past stream VOD', 'live_status': 'was_live', 'duration': 3600},
        ],
    }

    summary, out, _ = _list(tmp_path, 'https://www.youtube.com/playlist?list=PLmixed', result=info)

    assert summary == {'count': 2, 'skipped': 14, 'title': 'Mixed list'}
    entries = [json.loads(line) for line in out.read_text(encoding='utf-8').splitlines()]
    assert [e['id'] for e in entries] == ['good1', 'vod1']
    assert [e['url'] for e in entries] == [
        'https://www.youtube.com/watch?v=good1',
        'https://www.youtube.com/watch?v=vod1',
    ]


def test_entries_are_written_as_they_arrive_and_stop_path_halts_iteration(tmp_path):
    out = tmp_path / 'playlist.jsonl'
    stop = tmp_path / 'stop'
    partial = tmp_path / 'playlist.jsonl.partial'
    yielded = []
    seen_in_partial = []

    def lazy_entries():
        yielded.append('v1')
        yield {'id': 'v1', 'title': 'First', 'duration': 10}
        # First entry must already be flushed to .partial before the second is yielded.
        seen_in_partial.append(partial.read_text(encoding='utf-8'))
        stop.write_text('', encoding='utf-8')
        yielded.append('v2')
        yield {'id': 'v2', 'title': 'Second', 'duration': 20}
        yielded.append('v3')
        yield {'id': 'v3', 'title': 'Third', 'duration': 30}

    info = {'_type': 'playlist', 'title': 'Long list', 'entries': lazy_entries()}
    raw = playlists.list_playlist(
        'https://www.youtube.com/playlist?list=PLlong',
        str(tmp_path),
        str(out),
        str(stop),
        ydl_factory=_factory(result=info),
    )
    summary = json.loads(raw)

    assert summary == {'stopped': True, 'count': 1, 'skipped': 0, 'title': 'Long list'}
    assert len(seen_in_partial) == 1
    assert json.loads(seen_in_partial[0].strip())['id'] == 'v1'
    assert yielded == ['v1', 'v2'], 'iteration must stop once stop_path appears without pulling v3'
    assert not out.exists(), 'a stopped list must not be renamed to the finished path'


def test_stop_already_present_returns_immediately_without_calling_yt_dlp(tmp_path):
    out = tmp_path / 'playlist.jsonl'
    stop = tmp_path / 'stop'
    stop.write_text('', encoding='utf-8')
    seen = {}

    raw = playlists.list_playlist(
        'https://www.youtube.com/playlist?list=PL123',
        str(tmp_path),
        str(out),
        str(stop),
        ydl_factory=_factory(result={'entries': [{'id': 'v1', 'title': 'One'}]}, seen=seen),
    )

    assert json.loads(raw) == {'stopped': True, 'count': 0, 'skipped': 0, 'title': None}
    assert seen == {}, 'yt-dlp must not be started when stop_path already exists'
    assert not out.exists()
    assert not (tmp_path / 'playlist.jsonl.partial').exists()


def test_empty_playlist_finishes_with_zero_entries(tmp_path):
    info = {'_type': 'playlist', 'title': 'Empty list', 'entries': []}

    summary, out, _ = _list(tmp_path, 'https://www.youtube.com/playlist?list=PLempty', result=info)

    assert summary == {'count': 0, 'skipped': 0, 'title': 'Empty list'}
    assert out.exists()
    assert out.read_text(encoding='utf-8') == ''
    assert not (tmp_path / 'playlist.jsonl.partial').exists()


def test_private_and_other_failures_use_engine_error_classes(tmp_path):
    private, out_priv, _ = _list(
        tmp_path,
        'https://www.youtube.com/playlist?list=PLpriv',
        error=DownloadError('ERROR: [youtube:tab] PLpriv: This playlist is private.'),
    )
    assert private['error']['kind'] == 'private'
    assert not out_priv.exists()

    missing, _, _ = _list(
        tmp_path,
        'https://www.youtube.com/playlist?list=PLgone',
        error=DownloadError('ERROR: [youtube:tab] PLgone: The playlist does not exist.'),
    )
    assert missing['error']['kind'] == 'unavailable'

    geo, _, _ = _list(
        tmp_path,
        'https://www.youtube.com/playlist?list=PLgeo',
        error=GeoRestrictedError('Video unavailable in your country'),
    )
    assert geo['error']['kind'] == 'geo'

    net, _, _ = _list(
        tmp_path,
        'https://www.youtube.com/playlist?list=PLnet',
        error=DownloadError('ERROR: Unable to download webpage: timed out'),
    )
    assert net['error']['kind'] == 'network'


def test_non_youtube_url_is_rejected_as_unsupported_without_calling_yt_dlp(tmp_path):
    seen = {}

    summary, out, _ = _list(tmp_path, 'https://vimeo.com/channels/staffpicks', result={}, seen=seen)

    assert summary['error']['kind'] == 'unsupported'
    assert seen == {}
    assert not out.exists()


def _list_with_yt_dlp(tmp_path, monkeypatch, url, read):
    """Lists [url] with yt-dlp itself; [read] stands in for its reading of a playlist page, so nothing is fetched."""
    from yt_dlp.extractor.youtube import YoutubeIE, YoutubeTabIE

    def no_video(self, url):
        raise AssertionError(f'a single video was looked up: {url}')

    monkeypatch.setattr(YoutubeTabIE, '_real_extract', lambda self, address: read(self, address))
    monkeypatch.setattr(YoutubeIE, '_real_extract', no_video)
    out, stop = tmp_path / 'playlist.jsonl', tmp_path / 'stop'
    return json.loads(playlists.list_playlist(url, str(tmp_path), str(out), str(stop))), out


def test_yt_dlp_hands_over_entries_one_at_a_time_so_a_long_list_can_be_stopped(tmp_path, monkeypatch):
    partial, read_so_far, pulled = tmp_path / 'playlist.jsonl.partial', [], []

    def read(ie, _url):
        def entries():
            for number in range(1, 6):
                pulled.append(number)
                if number == 2:
                    read_so_far.append(partial.read_text(encoding='utf-8') if partial.exists() else None)
                    (tmp_path / 'stop').write_text('', encoding='utf-8')
                yield ie.url_result(f'https://www.youtube.com/watch?v=video00000{number}', 'Youtube',
                                    f'video00000{number}', f'Video {number}')
        return ie.playlist_result(entries(), 'PLlong', 'Long list')

    summary, out = _list_with_yt_dlp(tmp_path, monkeypatch, 'https://www.youtube.com/playlist?list=PLlong', read)

    assert summary == {'stopped': True, 'count': 1, 'skipped': 0, 'title': 'Long list'}
    assert pulled == [1, 2]
    assert json.loads(read_so_far[0])['id'] == 'video000001'
    assert not out.exists()


def test_a_short_link_with_a_playlist_lists_the_playlist(tmp_path, monkeypatch):
    asked = []

    def read(ie, url):
        asked.append(url)
        video = ie.url_result('https://www.youtube.com/watch?v=uWyaPkt-VOI', 'Youtube', 'uWyaPkt-VOI', 'One')
        return ie.playlist_result([video], 'PL9D9FC436B881BA21', 'Shared list')

    summary, out = _list_with_yt_dlp(
        tmp_path, monkeypatch, 'https://youtu.be/uWyaPkt-VOI?list=PL9D9FC436B881BA21', read)

    assert summary == {'count': 1, 'skipped': 0, 'title': 'Shared list'}
    assert len(asked) == 1 and 'list=PL9D9FC436B881BA21' in asked[0]
    assert json.loads(out.read_text(encoding='utf-8'))['id'] == 'uWyaPkt-VOI'


def test_a_playlist_yt_dlp_gives_up_for_its_video_is_unavailable_and_the_video_is_not_looked_up(tmp_path, monkeypatch):
    summary, out = _list_with_yt_dlp(
        tmp_path, monkeypatch, 'https://www.youtube.com/watch?v=uWyaPkt-VOI&list=PLgone',
        lambda ie, _url: ie.url_result('https://www.youtube.com/watch?v=uWyaPkt-VOI', 'Youtube', 'uWyaPkt-VOI'))

    assert summary['error']['kind'] == 'unavailable'
    assert not out.exists()


@pytest.mark.parametrize('bad_url', ['https://[::1', 'https://[::1/playlist?list=PL123', 'https://user:pw@[::1?k=1#f'])
def test_malformed_url_is_unsupported_never_a_crash(tmp_path, capsys, bad_url):
    assert playlists.is_youtube_url(bad_url) is False

    out, stop = tmp_path / 'playlist.jsonl', tmp_path / 'stop'
    direct = json.loads(playlists.list_playlist(bad_url, str(tmp_path), str(out), str(stop)))
    assert direct['error']['kind'] == 'unsupported'
    assert 'user' not in direct['error']['detail'] and 'pw' not in direct['error']['detail']

    assert cli.main(['playlist', bad_url, '--cache', str(tmp_path), '--out', str(out), '--stop', str(stop)]) == 0
    via_cli = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert via_cli['error']['kind'] == 'unsupported'


def test_unsupported_url_error_scrubs_credentials_query_and_fragment(tmp_path, capsys):
    raw_url = 'https://alice:s3cr3t@vimeo.com/channels/staffpicks?token=xyz#section'
    out, stop = tmp_path / 'playlist.jsonl', tmp_path / 'stop'

    direct = json.loads(playlists.list_playlist(raw_url, str(tmp_path), str(out), str(stop)))
    assert direct['error']['kind'] == 'unsupported'
    detail = direct['error']['detail']
    assert 'https://vimeo.com/channels/staffpicks' in detail
    for secret in ('alice', 's3cr3t', 'token=xyz', '#section'):
        assert secret not in detail

    assert cli.main(['playlist', raw_url, '--cache', str(tmp_path), '--out', str(out), '--stop', str(stop)]) == 0
    via_cli = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert via_cli['error']['kind'] == 'unsupported'
    for secret in ('alice', 's3cr3t', 'token=xyz', '#section'):
        assert secret not in via_cli['error']['detail']


def test_thumbnails_drop_non_https_and_local_hosts_without_dns_per_video(tmp_path, monkeypatch):
    def no_dns(*args, **kwargs):
        raise AssertionError('playlist thumbnail validation must not run DNS per video')

    monkeypatch.setattr(socket, 'getaddrinfo', no_dns)
    info = {
        '_type': 'playlist',
        'title': 'Thumbnails',
        'entries': [
            {'id': 'v1', 'title': 'Good', 'thumbnail': 'https://i.ytimg.com/vi/v1/hqdefault.jpg'},
            {'id': 'v2', 'title': 'Plain HTTP', 'thumbnail': 'http://i.ytimg.com/vi/v2/hqdefault.jpg'},
            {'id': 'v3', 'title': 'Loopback IP', 'thumbnail': 'https://127.0.0.1/t.jpg'},
            {'id': 'v4', 'title': 'Private IP', 'thumbnail': 'https://192.168.1.1/t.jpg'},
            {'id': 'v5', 'title': 'Link local', 'thumbnail': 'https://169.254.169.254/t.jpg'},
            {'id': 'v6', 'title': 'IPv6 loopback', 'thumbnail': 'https://[::1]/t.jpg'},
            {'id': 'v7', 'title': 'Localhost name', 'thumbnail': 'https://localhost/t.jpg'},
            {'id': 'v8', 'title': 'Dot local', 'thumbnail': 'https://router.local/t.jpg'},
            {'id': 'v9', 'title': 'Short IPv4', 'thumbnail': 'https://127.1/t.jpg'},
            {'id': 'v10', 'title': 'Malformed IPv6', 'thumbnail': 'https://[::1/t.jpg'},
            {'id': 'v11', 'title': 'File scheme', 'thumbnail': 'file:///etc/passwd'},
        ],
    }

    summary, out, _ = _list(tmp_path, 'https://www.youtube.com/playlist?list=PLthumb', result=info)
    assert summary == {'count': 11, 'skipped': 0, 'title': 'Thumbnails'}
    thumbs = {e['id']: e['thumbnail'] for e in (json.loads(line) for line in out.read_text(encoding='utf-8').splitlines())}
    assert thumbs == {
        'v1': 'https://i.ytimg.com/vi/v1/hqdefault.jpg',
        **{f'v{n}': None for n in range(2, 12)},
    }


def test_list_playlist_restricts_allowed_extractors_and_open_rejects_bad_redirects(tmp_path):
    seen = {}
    info = {'_type': 'playlist', 'title': 'Allowed', 'entries': [{'id': 'a1', 'title': 'One'}]}
    summary, _, _ = _list(tmp_path, 'https://www.youtube.com/playlist?list=PL123', result=info, seen=seen)
    assert summary['count'] == 1
    allowed = seen['options'].get('allowed_extractors')
    assert allowed is not None
    assert 'generic' not in [name.lower() for name in allowed]
    assert set(name.lower() for name in allowed) >= {'youtube:tab', 'youtube:playlist', 'youtubeytbe'}

    # _open must refuse redirects to non-YouTube URLs or disallowed ie_keys without following them.
    bad_redirects = [
        {'_type': 'url', 'url': 'http://127.0.0.1:8080/admin', 'ie_key': 'YoutubeTab'},
        {'_type': 'url_transparent', 'url': 'https://evil.example/playlist?list=PL1', 'ie_key': 'YoutubeTab'},
        {'_type': 'url', 'url': 'https://www.youtube.com/playlist?list=PL1', 'ie_key': 'Generic'},
        {'_type': 'url', 'url': 'https://www.youtube.com/playlist?list=PL1', 'ie_key': None},
        {'_type': 'url', 'url': 'https://www.youtube.com/playlist?list=PL1', 'ie_key': 'Vimeo'},
        {'_type': 'url', 'url': 'https://www.youtube.com/watch?v=abc', 'ie_key': 'Youtube'},
    ]
    for idx, bad in enumerate(bad_redirects):
        sub = tmp_path / f'bad_{idx}'
        sub.mkdir()
        redirect_seen = {}
        res, out, _ = _list(sub, 'https://www.youtube.com/playlist?list=PL123', result=bad, seen=redirect_seen)
        assert res['error']['kind'] == 'unavailable', bad
        assert len(redirect_seen['urls']) == 1, f'redirect must not be followed: {bad}'
        assert not out.exists()


@pytest.mark.parametrize('address', [
    'https://www.youtube.com/@creator',
    'https://www.youtube.com/channel/UC1234567890',
    'https://www.youtube.com/c/SomeChannel',
    'https://www.youtube.com/user/OldUser',
])
def test_channel_address_forms_still_list_with_restricted_extractors(tmp_path, monkeypatch, address):
    asked = []

    def read(ie, url):
        asked.append(url)
        video = ie.url_result('https://www.youtube.com/watch?v=vid00000001', 'Youtube', 'vid00000001', 'Upload')
        return ie.playlist_result([video], 'UC1234567890', 'Channel')

    summary, out = _list_with_yt_dlp(tmp_path, monkeypatch, address, read)
    assert summary == {'count': 1, 'skipped': 0, 'title': 'Channel'}
    assert len(asked) == 1 and asked[0].endswith('/videos')
    assert json.loads(out.read_text(encoding='utf-8'))['id'] == 'vid00000001'


def test_list_playlist_uses_public_reader_blocks_local_and_redirect_and_ignores_proxy_and_netrc(
    tmp_path, monkeypatch, capsys
):
    from yt_dlp.extractor.youtube import YoutubeTabIE

    proxy, proxy_asked = _start_local_server('127.0.0.1', status_code=200, body=b'proxied')
    local, local_asked = _start_local_server('127.0.0.2', status_code=200, body=b'secret')
    hop, hop_asked = _start_local_server(
        '127.0.0.1', status_code=302, body=b'',
        headers={'Location': f'http://127.0.0.2:{local.server_port}/secret'},
    )
    netrc = tmp_path / 'netrc'
    netrc.write_text(
        'machine 127.0.0.1 login alice password secret\n'
        'machine 127.0.0.2 login bob password secret\n'
        'machine www.youtube.com login carol password secret\n'
    )
    netrc.chmod(0o600)

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.delenv(name, raising=False)
        proxy_url = f'http://127.0.0.1:{proxy.server_port}'
        for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy'):
            monkeypatch.setenv(name, proxy_url)
        monkeypatch.setenv('NETRC', str(netrc))
        # Treat 127.0.0.1 (our stand-in public hop) as public, 127.0.0.2 as local.
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) == '127.0.0.1')

        # 1. Direct local address: yt-dlp tries to fetch http://127.0.0.2:<port>/direct through its request director.
        def fetch_direct(ie, _url):
            ie._download_webpage(f'http://127.0.0.2:{local.server_port}/direct', 'PLdirect')
            return ie.playlist_result([], 'PLdirect', 'Direct')

        monkeypatch.setattr(YoutubeTabIE, '_real_extract', fetch_direct)
        out, stop = tmp_path / 'direct.jsonl', tmp_path / 'stop'
        direct_res = json.loads(playlists.list_playlist(
            'https://www.youtube.com/playlist?list=PLdirect', str(tmp_path), str(out), str(stop)))
        assert 'error' in direct_res
        assert cli.main(['playlist', 'https://www.youtube.com/playlist?list=PLdirect',
                         '--cache', str(tmp_path), '--out', str(out), '--stop', str(stop)]) == 0
        cli_direct = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
        assert 'error' in cli_direct
        assert proxy_asked == []
        assert local_asked == []

        # 2. Redirect from public (127.0.0.1) to local (127.0.0.2), with NETRC set for both hosts.
        def fetch_redirect(ie, _url):
            ie._download_webpage(f'http://127.0.0.1:{hop.server_port}/hop', 'PLhop')
            return ie.playlist_result([], 'PLhop', 'Hop')

        monkeypatch.setattr(YoutubeTabIE, '_real_extract', fetch_redirect)
        hop_out = tmp_path / 'hop.jsonl'
        hop_res = json.loads(playlists.list_playlist(
            'https://www.youtube.com/playlist?list=PLhop', str(tmp_path), str(hop_out), str(stop)))
        assert 'error' in hop_res
        assert cli.main(['playlist', 'https://www.youtube.com/playlist?list=PLhop',
                         '--cache', str(tmp_path), '--out', str(hop_out), '--stop', str(stop)]) == 0
        cli_hop = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
        assert 'error' in cli_hop
        assert hop_asked, 'the public hop server must have been reached directly'
        assert all('Authorization' not in req['headers'] for req in hop_asked)
        assert proxy_asked == []
        assert local_asked == []
    finally:
        proxy.shutdown()
        proxy.server_close()
        local.shutdown()
        local.server_close()
        hop.shutdown()
        hop.server_close()


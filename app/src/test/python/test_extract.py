import json

from gallery_dl import exception as gdl_exception
import pytest
from yt_dlp.utils import DownloadError, GeoRestrictedError

from chaya_engine import extract as engine


# region error kinds


@pytest.mark.parametrize('message, kind', [
    ("Sign in to confirm you’re not a bot. Use --cookies-from-browser or --cookies for the authentication.", 'bot_check'),
    ("Private video. Sign in if you've been granted access to this video", 'private'),
    ("Instagram sent an empty media response. Check if this post is accessible in your browser without being "
     "logged-in. If it is not, then use --cookies-from-browser", 'needs_login'),
    ('Video unavailable. This video is not available in your country', 'geo'),
    ('Video unavailable. The uploader has not made this video available in your country', 'geo'),
    ('This video is not available from your location due to geo restriction', 'geo'),
    ('Unsupported URL: https://example.com/x', 'unsupported'),
    ('Video unavailable', 'unavailable'),
    ('This video has been removed by the uploader', 'unavailable'),
    ('Requested pin could not be found', 'unavailable'),
    ('Unable to download webpage: HTTP Error 404: Not Found', 'unavailable'),
    ('Video 503 is unavailable', 'unavailable'),
    ('<urlopen error [Errno -2] Name or service not known>', 'network'),
    ('Unable to download webpage: HTTP Error 503', 'network'),
    ('Unable to download webpage: HTTP Error 503: Service Unavailable', 'network'),
    ('503 Service Unavailable', 'network'),
    ('503 Server Error: Service Unavailable for url: https://example.com/v', 'network'),
    ('The read operation timed out', 'network'),
    ('HTTP Error 429: Too Many Requests', 'rate_limited'),
    ('Unable to download webpage: HTTP Error 429: Too Many Requests', 'rate_limited'),
    ('Error 429 from upstream', 'rate_limited'),
    ('Rate limit exceeded, try again later', 'rate_limited'),
    ('API rate-limit reached', 'rate_limited'),
    ('You are currently rate limited', 'rate_limited'),
    ('Your IP address is blocked from accessing this post', 'rate_limited'),
    ('Join this channel to get access to members-only content like this video', 'needs_login'),
    ('No video could be found in this tweet', 'unavailable'),
    ('This link has nothing to download.', 'unavailable'),
    ('Unsupported URL: https://example.com/geography/regional/private', 'unsupported'),
    ('Video unavailable at https://example.com/geography/regional/private', 'unavailable'),
    ('Please log in to view https://example.com/private/post', 'needs_login'),
    ('Authentication required: private cookies are missing', 'needs_login'),
    ('This account is private', 'private'),
    ('This video is geo-restricted', 'geo'),
    ('This video is geo-blocked', 'geo'),
    ('This video is not available in your region', 'geo'),
    ('This live event will begin in 2 hours', 'live'),
    ('Premieres in 30 minutes', 'live'),
    ('This is a live stream and cannot be downloaded', 'live'),
    ('Live broadcast is currently live', 'live'),
    ('something nobody has seen before', 'unknown'),
    ('Unexpected ID 503', 'unknown'),
])
def test_failures_are_sorted_into_kinds_the_app_can_explain(message, kind):
    assert engine._kind_of(Exception(message)) == kind


def test_structured_extractor_exceptions_are_classified_by_type():
    geo = GeoRestrictedError('Restricted in this territory', countries=['US'])
    wrapped_geo = DownloadError('ERROR: [Test] 1: Video unavailable', exc_info=(type(geo), geo, None))
    caused_geo = DownloadError('ERROR: [Test] 1: Video unavailable')
    caused_geo.__cause__ = geo

    assert engine._kind_of(geo) == 'geo'
    assert engine._kind_of(wrapped_geo) == 'geo'
    assert engine._kind_of(caused_geo) == 'geo'
    assert engine._kind_of(gdl_exception.NotFoundError('pin')) == 'unavailable'
    assert engine._kind_of(gdl_exception.HttpError('503 Service Unavailable')) == 'network'
    # Guard against DownloadError with missing or short exc_info tuples.
    assert engine._kind_of(DownloadError('Video unavailable', exc_info=None)) == 'unavailable'
    short_exc = DownloadError('Video unavailable')
    short_exc.exc_info = (RuntimeError,)
    assert engine._kind_of(short_exc) == 'unavailable'


# endregion

# region shaping what yt-dlp found


def test_only_what_the_app_needs_is_kept():
    shaped = engine._shape({
        'id': 'abc',
        'title': 'A video',
        'uploader': 'Someone',
        'duration': 12.5,
        'webpage_url': 'https://example.com/v',
        'extractor_key': 'Youtube',
        'is_live': False,
        'thumbnail': 'https://example.com/t.jpg',
        'automatic_captions': {'en': [{'url': 'x' * 10_000}]},
        'formats': [
            {'format_id': '18', 'url': 'https://example.com/18', 'ext': 'mp4', 'width': 640, 'height': 360,
             'vcodec': 'avc1', 'acodec': 'mp4a', 'fragments': [{'url': 'piece'}] * 5,
             'language_preference': 10, 'dynamic_range': 'SDR',
             'http_headers': {'User-Agent': 'UA'}},
            {'format_id': 'sb0', 'ext': 'mhtml'},  # a placeholder without an address
        ],
    })

    assert shaped['id'] == 'abc'
    assert shaped['title'] == 'A video'
    assert shaped['thumbnail'] == 'https://example.com/t.jpg'
    assert 'automatic_captions' not in shaped
    assert [f['format_id'] for f in shaped['formats']] == ['18']
    assert 'fragments' not in shaped['formats'][0]
    assert shaped['formats'][0]['http_headers'] == {'User-Agent': 'UA'}
    # which audio track is the original, and whether a picture is HDR, decide what the app picks
    assert shaped['formats'][0]['language_preference'] == 10
    assert shaped['formats'][0]['dynamic_range'] == 'SDR'
    json.dumps(shaped)  # must be plain data all the way down


def test_format_preference_is_forwarded_preserving_negative_values_and_none():
    shaped = engine._shape({
        'id': 'pref-1',
        'title': 'Preference test',
        'formats': [
            {'format_id': 'bytevc2', 'url': 'https://cdn.example/b2.mp4', 'ext': 'mp4',
             'vcodec': 'bytevc2', 'format_note': 'UNPLAYABLE', 'preference': -100},
            {'format_id': 'damaged', 'url': 'https://cdn.example/d.mp4', 'ext': 'mp4',
             'vcodec': 'avc1.64001f', 'format_note': '720p, DAMAGED', 'preference': -10},
            {'format_id': 'watermarked', 'url': 'https://cdn.example/wm.mp4', 'ext': 'mp4',
             'vcodec': 'avc1.64001f', 'preference': -2},
            {'format_id': 'clean', 'url': 'https://cdn.example/clean.mp4', 'ext': 'mp4',
             'vcodec': 'avc1.64001f', 'preference': 0},
            {'format_id': 'unset', 'url': 'https://cdn.example/unset.mp4', 'ext': 'mp4',
             'vcodec': 'avc1.64001f'},
        ],
    })

    by_id = {f['format_id']: f for f in shaped['formats']}
    assert by_id['bytevc2']['preference'] == -100
    assert by_id['damaged']['preference'] == -10
    assert by_id['watermarked']['preference'] == -2
    assert by_id['clean']['preference'] == 0
    assert 'preference' in by_id['unset'] and by_id['unset']['preference'] is None

    single_with_pref = engine._shape({
        'id': 'single-1', 'title': 'Single', 'url': 'https://cdn.example/single.mp4', 'ext': 'mp4', 'preference': -2,
    })
    assert single_with_pref['formats'][0]['preference'] == -2

    single_without_pref = engine._shape({
        'id': 'single-2', 'title': 'Single', 'url': 'https://cdn.example/single2.mp4', 'ext': 'mp4',
    })
    assert 'preference' in single_without_pref['formats'][0] and single_without_pref['formats'][0]['preference'] is None
    json.dumps(shaped)


def test_a_dash_formats_pieces_are_listed_only_when_asked_for():
    info = {
        'title': 'A video',
        'formats': [
            {'format_id': 'v720', 'url': 'https://cdn.example/clip/manifest.mpd', 'protocol': 'http_dash_segments',
             'fragment_base_url': 'https://cdn.example/clip/',
             'fragments': [{'path': 'v720/init.mp4'}, {'path': 'v720/seg-1.m4s', 'duration': 4.0},
                           {'url': 'https://other.example/seg-2.m4s', 'duration': 4.0}]},
            {'format_id': 'hls-1', 'url': 'https://cdn.example/1.m3u8', 'protocol': 'm3u8_native',
             'fragments': [{'url': 'piece'}]},
            {'format_id': 'live', 'url': 'https://cdn.example/live.mpd', 'protocol': 'http_dash_segments',
             'fragments': '<function>'},
        ],
    }

    asked = engine._shape(info, fragments=True)['formats']
    assert asked[0]['fragments'] == [
        'https://cdn.example/clip/v720/init.mp4',
        'https://cdn.example/clip/v720/seg-1.m4s',
        'https://other.example/seg-2.m4s',
    ]
    # HLS lists its pieces in its playlist; a list yt-dlp makes as the stream plays is no list.
    assert 'fragments' not in asked[1] and 'fragments' not in asked[2]
    assert all('fragments' not in f for f in engine._shape(info)['formats']), 'the phone never asks'
    json.dumps(asked)


def test_subtitles_are_listed_only_when_asked_for_one_readable_address_a_language():
    info = {
        'title': 'A video',
        'language': 'en',
        'subtitles': {
            'en': [{'ext': 'json3', 'url': 'https://s.example/en.json3'}, {'ext': 'srt', 'url': 'https://s.example/en.srt'},
                   {'ext': 'vtt', 'url': 'https://s.example/en.vtt'}],
            'de': [{'ext': 'srt', 'url': 'https://s.example/de.srt'}],
            'live_chat': [{'ext': 'json', 'url': 'https://s.example/chat'}],
            'ja': [{'ext': 'ttml', 'url': 'https://s.example/ja.ttml'}],
        },
        'automatic_captions': {
            'en-orig': [{'ext': 'vtt', 'url': 'https://s.example/asr-orig.vtt'}],
            'en': [{'ext': 'vtt', 'url': 'https://s.example/asr.vtt'}],
            'fr': [{'ext': 'vtt', 'url': 'https://s.example/asr-fr.vtt'}],
        },
        'formats': [{'format_id': '18', 'url': 'https://example.com/18'}],
    }

    shaped = engine._shape(info, subtitles=True)
    assert shaped['language'] == 'en'
    assert shaped['subtitles'] == [
        {'language': 'en', 'url': 'https://s.example/en.vtt', 'automatic': False},
        {'language': 'de', 'url': 'https://s.example/de.srt', 'automatic': False},
        {'language': 'en-orig', 'url': 'https://s.example/asr-orig.vtt', 'automatic': True},
        {'language': 'en', 'url': 'https://s.example/asr.vtt', 'automatic': True},
    ]
    assert 'subtitles' not in engine._shape(info) and 'language' not in engine._shape(info), 'the phone never asks'
    assert engine._shape({'title': 't', 'url': 'https://example.com/x.mp4'}, subtitles=True)['subtitles'] == []
    json.dumps(shaped)


def test_chapters_are_listed_with_the_subtitles_in_seconds_and_named():
    info = {
        'title': 'A long video',
        'url': 'https://example.com/x.mp4',
        'chapters': [
            {'start_time': 0.0, 'end_time': 42.0, 'title': ' Intro '},
            {'start_time': 42.0, 'end_time': 300.5, 'title': 'The walk'},
            {'start_time': 300.5, 'end_time': 300.5, 'title': 'Nothing long'},
            {'start_time': None, 'end_time': 400, 'title': 'No start'},
            {'start_time': 300.5, 'end_time': 420, 'title': None},
            'not a chapter',
        ],
    }
    assert engine._shape(info, subtitles=True)['chapters'] == [
        {'start': 0.0, 'end': 42.0, 'title': 'Intro'},
        {'start': 42.0, 'end': 300.5, 'title': 'The walk'},
        {'start': 300.5, 'end': 420.0, 'title': ''},
    ]
    assert 'chapters' not in engine._shape(info), 'the phone never asks'
    assert engine._shape({'title': 't', 'url': 'https://example.com/x.mp4', 'chapters': None}, subtitles=True)['chapters'] == []


def test_a_carousel_shows_its_first_item():
    carousel = {
        '_type': 'playlist',
        'entries': [
            None,
            {'id': 'one', 'title': 'First', 'formats': [{'format_id': 'v', 'url': 'https://example.com/1.mp4'}]},
            {'id': 'two', 'title': 'Second'},
        ],
    }

    assert engine._shape(carousel)['id'] == 'one'


def test_an_empty_carousel_is_an_error():
    with pytest.raises(ValueError):
        engine._shape({'_type': 'playlist', 'entries': [None]})


def test_a_site_that_answers_with_one_ready_file_and_no_format_list():
    shaped = engine._shape({'id': 'x', 'title': 't', 'url': 'https://example.com/x.mp4', 'ext': 'mp4'})

    assert [f['url'] for f in shaped['formats']] == ['https://example.com/x.mp4']
    assert shaped['formats'][0]['ext'] == 'mp4'


def test_the_poster_is_the_named_thumbnail_or_else_the_largest():
    assert engine._best_thumbnail({'thumbnail': 'named', 'thumbnails': [{'url': 'other'}]}) == 'named'
    assert engine._best_thumbnail({'thumbnails': [
        {'url': 'small', 'width': 10, 'height': 10},
        {'url': 'big', 'width': 100, 'height': 100},
        {'url': 'broken'},
    ]}) == 'big'
    assert engine._best_thumbnail({'thumbnails': [{'url': 'low', 'preference': -2}, {'url': 'high', 'preference': 1}]}) == 'high'
    assert engine._best_thumbnail({}) is None


# endregion

# region the envelope handed back to Kotlin


class _FakeYoutubeDL:
    options = None
    result = None

    def __init__(self, options):
        type(self).options = options

    def __enter__(self):
        return self

    def __exit__(self, *exc_info):
        return False

    def add_info_extractor(self, ie):
        pass

    def extract_info(self, url, download):
        assert download is False
        return type(self).result

    def sanitize_info(self, info):
        return info


def test_a_found_video_comes_back_as_media(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T', 'formats': [{'format_id': 'a', 'url': 'https://example.com/a'}]}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    answer = json.loads(engine.extract('https://example.com/v', '/cache'))

    assert answer['media']['title'] == 'T'
    assert answer['media']['formats'][0]['url'] == 'https://example.com/a'
    assert 'error' not in answer


def test_extraction_only_looks_and_uses_the_given_cache(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T'}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    engine.extract('https://example.com/v', '/cache')

    assert _FakeYoutubeDL.options['skip_download'] is True
    assert _FakeYoutubeDL.options['noplaylist'] is True
    assert _FakeYoutubeDL.options['cachedir'] == '/cache'
    assert 'cookiefile' not in _FakeYoutubeDL.options


def test_the_browsers_cookies_are_handed_over_when_given(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T'}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    engine.extract('https://example.com/v', '/cache', '/cookies.txt')

    assert _FakeYoutubeDL.options['cookiefile'] == '/cookies.txt'


def test_without_a_javascript_program_yt_dlp_keeps_its_defaults(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T'}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    engine.extract('https://youtu.be/x', '/cache')

    assert 'js_runtimes' not in _FakeYoutubeDL.options


def test_the_desktops_quickjs_program_is_handed_to_yt_dlp(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T'}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    engine.extract('https://youtu.be/x', '/cache', js_runtime='C:/Chaya/engine/qjs.exe')

    assert _FakeYoutubeDL.options['js_runtimes'] == {'quickjs': {'path': 'C:/Chaya/engine/qjs.exe'}}


def test_a_streams_page_is_sent_as_its_referrer_only_when_given(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T'}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    engine.extract('https://cdn.example/v/manifest.mpd', '/cache', referer='https://example.com/watch')
    assert _FakeYoutubeDL.options['http_headers'] == {'Referer': 'https://example.com/watch'}

    engine.extract('https://youtu.be/x', '/cache')
    assert 'http_headers' not in _FakeYoutubeDL.options


def test_a_failure_comes_back_as_an_error_with_its_kind(monkeypatch):
    class Failing(_FakeYoutubeDL):
        def extract_info(self, url, download):
            raise RuntimeError('Private video. Sign in if you\'ve been granted access to this video')

    monkeypatch.setattr(engine, 'YoutubeDL', Failing)

    answer = json.loads(engine.extract('https://example.com/v', '/cache'))

    assert answer['error']['kind'] == 'private'
    assert 'Private video' in answer['error']['detail']
    assert 'media' not in answer


def test_a_very_long_failure_message_is_cut(monkeypatch):
    class Failing(_FakeYoutubeDL):
        def extract_info(self, url, download):
            raise RuntimeError('x' * 5_000)

    monkeypatch.setattr(engine, 'YoutubeDL', Failing)

    answer = json.loads(engine.extract('https://example.com/v', '/cache'))

    assert len(answer['error']['detail']) <= 400


@pytest.mark.parametrize('gdl_error, cookie_file, expected_kind', [
    (gdl_exception.AuthRequired('cookies', 'login required'), None, 'needs_login'),
    (gdl_exception.AuthenticationError('Invalid credentials'), None, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), None, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), '/cookies.txt', 'private'),
    (RuntimeError('HTTP Error 429: Too Many Requests'), None, 'rate_limited'),
    (RuntimeError('Connection timed out'), None, 'network'),
    (gdl_exception.HttpError('503 Service Unavailable'), None, 'network'),
])
def test_gallery_dl_fallback_surfaces_actionable_errors(monkeypatch, gdl_error, cookie_file, expected_kind):
    class Failing(_FakeYoutubeDL):
        def extract_info(self, url, download):
            raise RuntimeError('ERROR: [twitter] 123: No video could be found in this tweet')

    def fail_items(*args, **kwargs):
        raise gdl_error

    monkeypatch.setattr(engine, 'YoutubeDL', Failing)
    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    answer = json.loads(engine.extract('https://x.com/someone/status/123', '/cache', cookie_file=cookie_file))

    assert answer['error']['kind'] == expected_kind
    assert 'media' not in answer


def test_gallery_dl_fallback_keeps_ytdlp_error_when_fallback_is_not_actionable(monkeypatch):
    class Failing(_FakeYoutubeDL):
        def extract_info(self, url, download):
            raise RuntimeError('ERROR: [twitter] 123: No video could be found in this tweet')

    def fail_items(*args, **kwargs):
        raise RuntimeError('something completely opaque')

    monkeypatch.setattr(engine, 'YoutubeDL', Failing)
    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    answer = json.loads(engine.extract('https://x.com/someone/status/123', '/cache'))

    assert answer['error']['kind'] == 'unavailable'


def test_gallery_dl_errors_are_ignored_when_ytdlp_succeeds_on_carousel_or_pinterest(monkeypatch):
    def fail_items(*args, **kwargs):
        raise gdl_exception.AuthRequired('cookies', 'login required')

    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)
    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    _FakeYoutubeDL.result = {
        '_type': 'playlist',
        'entries': [{'id': 'v1', 'title': 'Carousel video', 'formats': [{'format_id': 'a', 'url': 'https://x/1.mp4'}]}],
    }
    carousel = json.loads(engine.extract('https://x.com/someone/status/123', '/cache'))
    assert carousel['media']['title'] == 'Carousel video'

    _FakeYoutubeDL.result = {
        'id': 'p1',
        'title': 'Pin video',
        'extractor_key': 'Pinterest',
        'formats': [{'format_id': 'a', 'url': 'https://pin/1.mp4'}],
    }
    pin = json.loads(engine.extract('https://www.pinterest.com/pin/12345/', '/cache'))
    assert pin['media']['title'] == 'Pin video'


# endregion


# region an Instagram post of pictures, read without a sign-in

PHOTO_POST = {
    'code': 'DPhoto1',
    'caption': {'text': 'Two pictures'},
    'user': {'username': 'someone'},
    'carousel_media': [
        {'image_versions2': {'candidates': [{'url': 'https://scontent.cdninstagram.com/1.jpg', 'width': 1080, 'height': 1080}]}},
        {'image_versions2': {'candidates': [{'url': 'https://scontent.cdninstagram.com/2.jpg', 'width': 1080, 'height': 1080}]}},
    ],
}


class _InstagramYoutubeDL(_FakeYoutubeDL):
    """Runs the extractor the engine hands over the way yt-dlp does: it reads the post, then gives up on it
    as yt-dlp does on a post without a video."""
    post = None
    added = None

    def add_info_extractor(self, ie):
        type(self).added = ie

    def extract_info(self, url, download):
        type(self).added._extract_product(type(self).post, video_id='DPhoto1', get_comments=False)
        if type(self).result is None:
            raise Exception('ERROR: [Instagram] DPhoto1: There is no video in this post')
        return type(self).result


def test_an_instagram_post_of_pictures_comes_back_whole_without_a_sign_in(monkeypatch):
    _InstagramYoutubeDL.post = PHOTO_POST
    _InstagramYoutubeDL.result = None
    monkeypatch.setattr(engine, 'YoutubeDL', _InstagramYoutubeDL)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl needs a sign-in here'))

    media = json.loads(engine.extract('https://www.instagram.com/p/DPhoto1/', '/cache'))['media']

    assert [i['url'] for i in media['items']] == ['https://scontent.cdninstagram.com/1.jpg',
                                                 'https://scontent.cdninstagram.com/2.jpg']
    assert media['title'] == 'Two pictures'
    assert media['formats'] == []


VIDEO_CAROUSEL_POST = {
    'code': 'DVideo1',
    'caption': {'text': 'Two clips'},
    'user': {'username': 'someone'},
    'carousel_media': [
        {'video_versions': [
            {'url': 'https://scontent.cdninstagram.com/1_480.mp4', 'width': 480, 'height': 600},
            {'url': 'https://scontent.cdninstagram.com/1_720.mp4', 'width': 720, 'height': 900},
        ]},
        {'video_versions': [
            {'url': 'https://scontent.cdninstagram.com/2_720.mp4', 'width': 720, 'height': 900},
        ]},
    ],
}


def test_an_instagram_carousel_of_videos_only_comes_back_whole_without_a_sign_in(monkeypatch):
    _InstagramYoutubeDL.post = VIDEO_CAROUSEL_POST
    _InstagramYoutubeDL.result = {
        '_type': 'playlist',
        'entries': [
            {'id': 'DVideo1_1', 'title': 'First clip', 'formats': [{'format_id': 'a', 'url': 'https://x/1.mp4'}]},
            {'id': 'DVideo1_2', 'title': 'Second clip', 'formats': [{'format_id': 'b', 'url': 'https://x/2.mp4'}]},
        ],
    }
    monkeypatch.setattr(engine, 'YoutubeDL', _InstagramYoutubeDL)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl needs a sign-in here'))

    media = json.loads(engine.extract('https://www.instagram.com/p/DVideo1/', '/cache'))['media']

    assert [i['url'] for i in media['items']] == ['https://scontent.cdninstagram.com/1_720.mp4',
                                                 'https://scontent.cdninstagram.com/2_720.mp4']
    assert [i['kind'] for i in media['items']] == ['video', 'video']
    assert media['title'] == 'Two clips'
    assert media['formats'] == []
    assert media['thumbnail'] is None


def test_an_instagram_post_of_videos_only_keeps_the_quality_choice(monkeypatch):
    _InstagramYoutubeDL.post = {'code': 'V', 'video_versions': [{'url': 'https://scontent.cdninstagram.com/v.mp4'}]}
    _InstagramYoutubeDL.result = {'id': 'V', 'title': 'Reel', 'formats': [{'format_id': 'a', 'url': 'https://x/a.mp4'}]}
    monkeypatch.setattr(engine, 'YoutubeDL', _InstagramYoutubeDL)

    media = json.loads(engine.extract('https://www.instagram.com/reel/V/', '/cache'))['media']

    assert 'items' not in media
    assert media['formats'][0]['format_id'] == 'a'


def test_a_single_video_instagram_carousel_keeps_the_quality_choice(monkeypatch):
    _InstagramYoutubeDL.post = {
        'code': 'V1',
        'carousel_media': [{'video_versions': [{'url': 'https://scontent.cdninstagram.com/v1.mp4'}]}],
    }
    _InstagramYoutubeDL.result = {'id': 'V1', 'title': 'Clip', 'formats': [{'format_id': 'a', 'url': 'https://x/a.mp4'}]}
    monkeypatch.setattr(engine, 'YoutubeDL', _InstagramYoutubeDL)

    media = json.loads(engine.extract('https://www.instagram.com/p/V1/', '/cache'))['media']

    assert 'items' not in media
    assert media['formats'][0]['format_id'] == 'a'


def test_the_keeping_extractor_takes_the_place_of_yt_dlps_own():
    from yt_dlp import YoutubeDL

    keeping = engine._KeepingInstagramIE()
    with YoutubeDL({'quiet': True}) as ydl:
        ydl.add_info_extractor(keeping)
        assert ydl.get_info_extractor('Instagram') is keeping
    assert keeping.suitable('https://www.instagram.com/p/DPhoto1/')


@pytest.mark.parametrize('url', [
    'https://vimeo.com/123456789',
    'https://www.twitch.tv/videos/123456789',
    'https://www.reddit.com/r/videos/comments/abc123/some_title/',
    'https://soundcloud.com/artist/track-name',
    'https://www.bilibili.com/video/BV1xx411c7mD',
])
def test_supported_yt_dlp_sites_pass_the_dedicated_extractor_guard(url):
    from yt_dlp import YoutubeDL

    with YoutubeDL({'quiet': True}) as ydl:
        assert engine._has_dedicated_extractor(ydl, url) is True


def test_non_media_webpage_fails_fast_as_unsupported_without_network(monkeypatch):
    from yt_dlp import YoutubeDL

    def fail_extract(*args, **kwargs):
        pytest.fail('extract_info should not run for a URL with no dedicated extractor')

    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract)

    answer = json.loads(engine.extract('https://example.com/article', '/cache'))

    assert answer['error']['kind'] == 'unsupported'


def test_referer_stream_lookup_bypasses_the_dedicated_extractor_guard(monkeypatch):
    class _GenericOnlyYoutubeDL(_FakeYoutubeDL):
        class _Generic:
            @staticmethod
            def ie_key():
                return 'Generic'

            @staticmethod
            def suitable(url):
                return True

        _ies = {'Generic': _Generic()}

    _GenericOnlyYoutubeDL.result = {'id': 's', 'title': 'Stream', 'formats': [{'format_id': '0', 'url': 'https://cdn.example/live/manifest?id=1'}]}
    monkeypatch.setattr(engine, 'YoutubeDL', _GenericOnlyYoutubeDL)

    answer = json.loads(engine.extract('https://cdn.example/live/manifest?id=1', '/cache', referer='https://example.com/watch'))

    assert answer['media']['title'] == 'Stream'


def test_direct_video_link_is_found_over_local_socket(tmp_path):
    import http.server
    import threading

    class _VideoHandler(http.server.BaseHTTPRequestHandler):
        def do_HEAD(self):
            self.send_response(200)
            self.send_header('Content-Type', 'video/mp4')
            self.send_header('Content-Length', '2048')
            self.end_headers()

        def do_GET(self):
            self.send_response(200)
            self.send_header('Content-Type', 'video/mp4')
            self.send_header('Content-Length', '2048')
            self.end_headers()
            self.wfile.write(b'\x00' * 2048)

        def log_message(self, *args):
            pass

    server = http.server.HTTPServer(('127.0.0.1', 0), _VideoHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        url = f'http://127.0.0.1:{port}/clips/zoo.mp4'
        answer = json.loads(engine.extract(url, str(tmp_path)))
    finally:
        server.shutdown()
        server.server_close()

    assert 'media' in answer, answer
    formats = answer['media']['formats']
    assert len(formats) == 1
    assert formats[0]['url'] == url
    assert formats[0]['ext'] == 'mp4'


@pytest.mark.parametrize('raw, expected', [
    ('https://m.instagram.com/p/Cabc123/', 'https://www.instagram.com/p/Cabc123/'),
    ('http://m.instagram.com/reel/Creel123/?igsh=abc#top', 'http://www.instagram.com/reel/Creel123/?igsh=abc#top'),
    ('https://M.Instagram.COM/some.one_1/reels/Creel789/;p=1?a=2#frag',
     'https://www.instagram.com/some.one_1/reels/Creel789/;p=1?a=2#frag'),
    ('https://m.instagram.com:443/p/Cabc123/', 'https://www.instagram.com/p/Cabc123/'),
    ('http://m.instagram.com:80/p/Cabc123/', 'http://www.instagram.com/p/Cabc123/'),
    ('https://m.instagram.com:8443/p/Cabc123/', 'https://www.instagram.com:8443/p/Cabc123/'),
    ('https://tiktok.com/@someone/video/7123456789012345678',
     'https://www.tiktok.com/@someone/video/7123456789012345678'),
    ('https://TikTok.com/t/ZT8abc123/?is_from_webapp=1', 'https://www.tiktok.com/t/ZT8abc123/?is_from_webapp=1'),
    ('https://m.tiktok.com/@someone/video/7123456789012345678',
     'https://www.tiktok.com/@someone/video/7123456789012345678'),
    ('https://M.TIKTOK.COM:443/t/ZT8abc123/', 'https://www.tiktok.com/t/ZT8abc123/'),
    ('http://m.tiktok.com:8080/t/ZT8abc123/', 'http://www.tiktok.com:8080/t/ZT8abc123/'),
])
def test_canonicalize_url_rewrites_mobile_instagram_and_non_www_tiktok_hosts(raw, expected):
    assert engine.canonicalize_url(raw) == expected


@pytest.mark.parametrize('url', [
    'https://www.instagram.com/p/Cabc123/',
    'https://instagram.com/p/Cabc123/',
    'https://www.tiktok.com/@someone/video/7123456789012345678',
    'https://vm.tiktok.com/ZM8abc123/',
    'https://vt.tiktok.com/ZS8abc123/',
    'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
    'https://x.com/someone/status/123456',
    'https://m.instagram.com.evil.example/p/Cabc123/',
    'https://not-tiktok.com/@someone/video/7123456789012345678',
    'ftp://m.instagram.com/p/Cabc123/',
    'https://m.instagram.com:notaport/p/Cabc123/',
])
def test_canonicalize_url_leaves_unrelated_hosts_lookalikes_and_malformed_ports_unchanged(url):
    assert engine.canonicalize_url(url) == url


@pytest.mark.parametrize('url', [
    'https://m.instagram.com/p/Cabc123/',
    'https://m.instagram.com/reel/Creel123/',
    'https://m.instagram.com/reels/Creel123/',
    'https://m.instagram.com/tv/Ctv123/',
    'https://m.instagram.com/stories/someone/1234567890/',
    'https://m.instagram.com/some.one_1/p/Cabc123/',
    'https://m.instagram.com/some.one_1/reel/Creel123/',
    'https://m.instagram.com/some.one_1/reels/Creel789/',
    'https://m.instagram.com/some.one_1/tv/Ctv123/',
    'https://tiktok.com/@someone/video/7123456789012345678',
    'https://tiktok.com/t/ZT8abc123/',
    'https://m.tiktok.com/@someone/video/7123456789012345678',
    'https://m.tiktok.com/t/ZT8abc123/',
])
def test_mobile_instagram_and_non_www_tiktok_shapes_pass_the_dedicated_extractor_guard(url):
    from yt_dlp import YoutubeDL

    with YoutubeDL({'quiet': True}) as ydl:
        assert engine._has_dedicated_extractor(ydl, url) is True


@pytest.mark.parametrize('raw, canonical', [
    ('https://m.instagram.com/some.one_1/reels/Creel789/?igsh=abc',
     'https://www.instagram.com/some.one_1/reels/Creel789/?igsh=abc'),
    ('https://tiktok.com/@someone/video/7123456789012345678',
     'https://www.tiktok.com/@someone/video/7123456789012345678'),
    ('https://m.tiktok.com/t/ZT8abc123/',
     'https://www.tiktok.com/t/ZT8abc123/'),
])
def test_extract_canonicalizes_host_before_dedicated_extractor_check_and_lookup(monkeypatch, raw, canonical):
    from yt_dlp import YoutubeDL

    seen = []

    def fake_extract_info(self, url, download=True, **kwargs):
        seen.append(url)
        return {'id': 'x', 'title': 'Clip', 'formats': [{'format_id': 'a', 'url': 'https://cdn.example/a.mp4'}]}

    monkeypatch.setattr(YoutubeDL, 'extract_info', fake_extract_info)

    answer = json.loads(engine.extract(raw, '/cache'))

    assert seen == [canonical]
    assert answer['media']['title'] == 'Clip'


def test_mobile_instagram_photo_post_works_with_keeping_extractor_offline(monkeypatch):
    from yt_dlp import YoutubeDL

    seen = []

    def fake_extract_info(self, url, download=True, **kwargs):
        seen.append(url)
        self.get_info_extractor('Instagram')._extract_product(PHOTO_POST, video_id='DPhoto1', get_comments=False)
        raise Exception('ERROR: [Instagram] DPhoto1: There is no video in this post')

    monkeypatch.setattr(YoutubeDL, 'extract_info', fake_extract_info)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl should not run here'))

    media = json.loads(engine.extract('https://m.instagram.com/p/DPhoto1/', '/cache'))['media']

    assert seen == ['https://www.instagram.com/p/DPhoto1/']
    assert [i['url'] for i in media['items']] == ['https://scontent.cdninstagram.com/1.jpg',
                                                 'https://scontent.cdninstagram.com/2.jpg']


@pytest.mark.parametrize('url', [
    'https://m.instagram.com/accounts/login/',
    'https://tiktok.com/discover',
    'https://m.tiktok.com/discover',
])
def test_unsupported_path_on_canonicalized_host_still_fails_fast_without_network(monkeypatch, url):
    from yt_dlp import YoutubeDL

    def fail_extract(*args, **kwargs):
        pytest.fail('extract_info should not run for an unsupported path on a canonicalized host')

    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract)

    answer = json.loads(engine.extract(url, '/cache'))

    assert answer['error']['kind'] == 'unsupported'


# region Instagram share links in extract()


def test_instagram_share_video_reel_resolves_and_keeps_yt_dlp_formats(monkeypatch):
    from yt_dlp import YoutubeDL

    seen = []

    def fake_resolve(url, cache_dir, cookie_file=None):
        assert url == 'https://www.instagram.com/share/BA123abc/'
        return 'https://m.instagram.com/reel/Creel123/'

    def fake_extract_info(self, url, download=True, **kwargs):
        seen.append(url)
        return {'id': 'Creel123', 'title': 'Shared reel',
                'formats': [{'format_id': 'hd', 'url': 'https://cdn.example/reel.mp4'}]}

    monkeypatch.setattr(engine.posts, 'resolve_instagram_share', fake_resolve)
    monkeypatch.setattr(YoutubeDL, 'extract_info', fake_extract_info)

    answer = json.loads(engine.extract('https://m.instagram.com/share/BA123abc/', '/cache'))

    assert seen == ['https://www.instagram.com/reel/Creel123/']
    assert 'items' not in answer['media']
    assert answer['media']['formats'][0]['format_id'] == 'hd'


def test_instagram_share_photo_carousel_uses_keeping_extractor_offline(monkeypatch):
    from yt_dlp import YoutubeDL

    seen = []

    def fake_resolve(url, cache_dir, cookie_file=None):
        return 'https://www.instagram.com/p/DPhoto1/'

    def fake_extract_info(self, url, download=True, **kwargs):
        seen.append(url)
        self.get_info_extractor('Instagram')._extract_product(PHOTO_POST, video_id='DPhoto1', get_comments=False)
        raise Exception('ERROR: [Instagram] DPhoto1: There is no video in this post')

    monkeypatch.setattr(engine.posts, 'resolve_instagram_share', fake_resolve)
    monkeypatch.setattr(YoutubeDL, 'extract_info', fake_extract_info)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl should not run here'))

    media = json.loads(engine.extract('https://www.instagram.com/share/p/BA123abc/', '/cache'))['media']

    assert seen == ['https://www.instagram.com/p/DPhoto1/']
    assert [i['url'] for i in media['items']] == ['https://scontent.cdninstagram.com/1.jpg',
                                                 'https://scontent.cdninstagram.com/2.jpg']
    assert media['title'] == 'Two pictures'
    assert media['formats'] == []


def test_instagram_share_login_redirect_surfaces_needs_login_without_running_yt_dlp(monkeypatch):
    from yt_dlp import YoutubeDL

    def fake_resolve(url, cache_dir, cookie_file=None):
        raise gdl_exception.AuthRequired('cookies', 'Instagram requires login to open this share link')

    monkeypatch.setattr(engine.posts, 'resolve_instagram_share', fake_resolve)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda *a, **k: pytest.fail('yt-dlp should not run'))

    answer = json.loads(engine.extract('https://www.instagram.com/share/BA123abc/', '/cache'))

    assert answer['error']['kind'] == 'needs_login'


def test_instagram_share_network_error_is_classified_not_masked_as_unsupported(monkeypatch):
    from yt_dlp import YoutubeDL

    def fake_resolve(url, cache_dir, cookie_file=None):
        raise RuntimeError('The read operation timed out')

    monkeypatch.setattr(engine.posts, 'resolve_instagram_share', fake_resolve)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda *a, **k: pytest.fail('yt-dlp should not run'))

    answer = json.loads(engine.extract('https://www.instagram.com/share/reel/BA123abc/', '/cache'))

    assert answer['error']['kind'] == 'network'


def test_instagram_share_external_or_non_media_target_fails_fast_as_unsupported(monkeypatch):
    from yt_dlp import YoutubeDL

    monkeypatch.setattr(engine.posts, 'resolve_instagram_share', lambda *a, **k: None)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda *a, **k: pytest.fail('yt-dlp should not run'))

    answer = json.loads(engine.extract('https://www.instagram.com/share/BA123abc/', '/cache'))

    assert answer['error']['kind'] == 'unsupported'


@pytest.mark.parametrize('url', [
    'https://www.instagram.com/share/',
    'https://www.instagram.com/share/reel/',
    'https://www.instagram.com/share/p/',
    'https://www.instagram.com/share/unknown/BA123abc/',
])
def test_incomplete_instagram_share_paths_fail_fast_without_network(monkeypatch, url):
    from yt_dlp import YoutubeDL

    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda *a, **k: pytest.fail('gallery-dl should not run'))
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda *a, **k: pytest.fail('yt-dlp should not run'))

    answer = json.loads(engine.extract(url, '/cache'))

    assert answer['error']['kind'] == 'unsupported'

# endregion


# region X photo tweets with external links


class _FakeGalleryExtractor:
    def __init__(self, category, messages):
        self.category = category
        self._messages = messages

    def __iter__(self):
        return iter(self._messages)


def _tweet_photo_extractor(tweet_id='1234567890'):
    from gallery_dl.extractor.message import Message

    meta = {
        'category': 'twitter',
        'tweet_id': int(tweet_id),
        'content': 'Check out these photos https://t.co/extlink',
        'author': {'name': 'alice'},
    }
    return _FakeGalleryExtractor('twitter', [
        (Message.Directory, '', dict(meta)),
        (Message.Url, 'https://pbs.twimg.com/media/photo1.jpg?name=orig', {**meta, 'extension': 'jpg', 'width': 1200, 'height': 900}),
        (Message.Url, 'https://pbs.twimg.com/media/photo2.jpg?name=orig', {**meta, 'extension': 'jpg', 'width': 1200, 'height': 900}),
    ])


def _block_network(monkeypatch):
    import socket

    def fail_socket(*args, **kwargs):
        pytest.fail('offline test must not open a network socket')

    monkeypatch.setattr(socket, 'create_connection', fail_socket)
    monkeypatch.setattr(socket.socket, 'connect', fail_socket)


@pytest.mark.parametrize('url', [
    'https://x.com/alice/status/123',
    'https://www.x.com/alice/status/123',
    'https://mobile.x.com/alice/status/123',
    'https://twitter.com/alice/status/123',
    'https://mobile.twitter.com/alice/status/123',
    'https://t.co/abc123',
])
def test_is_x_matches_x_twitter_subdomains_and_tco(url):
    assert engine._is_x(url) is True
    assert engine._may_hold_pictures(url, Exception('Unsupported URL: https://example.com/article')) is True


@pytest.mark.parametrize('url', [
    'https://sub.t.co/abc123',
    'https://notx.com/alice/status/123',
    'https://x.com.evil.example/alice/status/123',
    'https://twitter.com.evil.example/alice/status/123',
    'https://www.instagram.com/p/DPhoto1/',
])
def test_is_x_rejects_lookalikes_and_instagram_keeps_unsupported_closed(url):
    assert engine._is_x(url) is False
    assert engine._may_hold_pictures(url, Exception('Unsupported URL: https://example.com/article')) is False


@pytest.mark.parametrize('extra_status', [
    {'entities': {'urls': [{'expanded_url': 'https://example.com/article'}]}},
    {'card': {'name': 'summary', 'binding_values': {'card_url': {'type': 'STRING', 'string_value': 'https://example.com/article'}}}},
])
def test_x_photo_tweet_with_external_link_or_summary_card_falls_back_to_gallery_dl(tmp_path, monkeypatch, extra_status):
    from yt_dlp.extractor.generic import GenericIE
    from yt_dlp.extractor.twitter import TwitterIE
    from yt_dlp.utils import UnsupportedError

    _block_network(monkeypatch)
    status = {
        'id_str': '1234567890',
        'full_text': 'Check out these photos https://t.co/extlink',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'extended_entities': {
            'media': [
                {'type': 'photo', 'media_url_https': 'https://pbs.twimg.com/media/photo1.jpg'},
                {'type': 'photo', 'media_url_https': 'https://pbs.twimg.com/media/photo2.jpg'},
            ],
        },
        **extra_status,
    }
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: status)
    monkeypatch.setattr(GenericIE, '_real_extract', lambda self, url: (_ for _ in ()).throw(UnsupportedError(url)))
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda url: _tweet_photo_extractor('1234567890'))

    answer = json.loads(engine.extract('https://x.com/alice/status/1234567890', str(tmp_path)))

    assert 'media' in answer, answer
    media = answer['media']
    assert [item['url'] for item in media['items']] == [
        'https://pbs.twimg.com/media/photo1.jpg?name=orig',
        'https://pbs.twimg.com/media/photo2.jpg?name=orig',
    ]
    assert media['formats'] == []
    assert media['uploader'] == 'alice'


def test_tco_short_link_to_photo_tweet_falls_back_to_gallery_dl_on_unsupported(tmp_path, monkeypatch):
    from gallery_dl.extractor.message import Message
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    tweet_url = 'https://x.com/alice/status/1234567890'
    tco_url = 'https://t.co/phototweet'

    def fail_extract_info(self, url, download=True, **kwargs):
        raise DownloadError('ERROR: Unsupported URL: https://example.com/article')

    extractors = {
        tco_url: _FakeGalleryExtractor('tco', [(Message.Queue, tweet_url, {})]),
        tweet_url: _tweet_photo_extractor('1234567890'),
    }
    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract_info)
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', extractors.get)

    answer = json.loads(engine.extract(tco_url, str(tmp_path)))

    assert 'media' in answer, answer
    assert [item['url'] for item in answer['media']['items']] == [
        'https://pbs.twimg.com/media/photo1.jpg?name=orig',
        'https://pbs.twimg.com/media/photo2.jpg?name=orig',
    ]


def test_text_only_tweet_with_external_link_returns_unsupported(tmp_path, monkeypatch):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)

    def fail_extract_info(self, url, download=True, **kwargs):
        raise DownloadError('ERROR: Unsupported URL: https://example.com/article')

    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract_info)
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda url: _FakeGalleryExtractor('twitter', []))

    answer = json.loads(engine.extract('https://x.com/alice/status/1234567890', str(tmp_path)))

    assert answer['error']['kind'] == 'unsupported'
    assert 'media' not in answer


def test_tco_link_to_non_x_page_returns_unsupported_without_following(tmp_path, monkeypatch):
    from gallery_dl.extractor.message import Message
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    asked = []
    tco_url = 'https://t.co/nonxpage'

    def fail_extract_info(self, url, download=True, **kwargs):
        raise DownloadError('ERROR: Unsupported URL: https://example.com/article')

    def fake_find(url):
        asked.append(url)
        if url == tco_url:
            return _FakeGalleryExtractor('tco', [(Message.Queue, 'https://example.com/article', {})])
        pytest.fail(f'non-X target must not be followed: {url}')

    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract_info)
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', fake_find)

    answer = json.loads(engine.extract(tco_url, str(tmp_path)))

    assert answer['error']['kind'] == 'unsupported'
    assert asked == [tco_url]


@pytest.mark.parametrize('gdl_error, with_cookies, expected_kind', [
    (gdl_exception.AuthRequired('cookies', 'login required'), False, 'needs_login'),
    (RuntimeError("Sign in to confirm you're not a bot"), False, 'bot_check'),
    (gdl_exception.AuthorizationError('Forbidden'), True, 'private'),
    (RuntimeError('HTTP Error 429: Too Many Requests'), False, 'rate_limited'),
    (RuntimeError('Connection timed out'), False, 'network'),
])
def test_x_unsupported_fallback_preserves_actionable_gallery_dl_errors(tmp_path, monkeypatch, gdl_error, with_cookies, expected_kind):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    cookie_file = None
    if with_cookies:
        cookie_path = tmp_path / 'cookies.txt'
        cookie_path.write_text('# Netscape HTTP Cookie File\n')
        cookie_file = str(cookie_path)

    def fail_extract_info(self, url, download=True, **kwargs):
        raise DownloadError('ERROR: Unsupported URL: https://example.com/article')

    def fail_items(*args, **kwargs):
        raise gdl_error

    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract_info)
    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    answer = json.loads(engine.extract('https://x.com/alice/status/1234567890', str(tmp_path), cookie_file=cookie_file))

    assert answer['error']['kind'] == expected_kind
    assert 'media' not in answer


@pytest.mark.parametrize('url', [
    'https://x.com/alice',
    'https://x.com/explore',
])
def test_non_tweet_x_urls_still_fail_fast_without_ytdlp_or_gallery_dl(tmp_path, monkeypatch, url):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda *a, **k: pytest.fail('yt-dlp should not run'))
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl should not run'))

    answer = json.loads(engine.extract(url, str(tmp_path)))

    assert answer['error']['kind'] == 'unsupported'

# endregion


# region None yt-dlp info fallback (Instagram photo stories and non-post sites)


def _instagram_story_photo_extractor(story_id='3570766765028588805'):
    from gallery_dl.extractor.message import Message

    meta = {
        'category': 'instagram',
        'media_id': story_id,
        'username': 'alice',
        'description': 'Morning coffee',
    }
    return _FakeGalleryExtractor('instagram', [
        (Message.Directory, '', dict(meta)),
        (Message.Url, 'https://scontent.cdninstagram.com/story_photo.jpg',
         {**meta, 'extension': 'jpg', 'width': 1080, 'height': 1920}),
    ])


def _mock_instagram_photo_story_ytdlp(monkeypatch, story_id='3570766765028588805'):
    from yt_dlp.extractor.instagram import InstagramStoryIE

    monkeypatch.setattr(InstagramStoryIE, '_download_webpage', lambda self, *a, **k: '{"user": {"pk": "42"}}')
    monkeypatch.setattr(InstagramStoryIE, '_download_json', lambda self, *a, **k: {
        'reels': {
            '42': {
                'user': {'username': 'alice', 'full_name': 'Alice'},
                'items': [{
                    'pk': story_id,
                    'code': 'story1',
                    'media_type': 1,
                    'image_versions2': {
                        'candidates': [{'url': 'https://scontent.cdninstagram.com/story_photo.jpg', 'width': 1080, 'height': 1920}],
                    },
                }],
            },
        },
    })


@pytest.mark.parametrize('url', [
    'https://www.instagram.com/stories/alice/3570766765028588805/',
    'https://m.instagram.com/stories/alice/3570766765028588805/',
])
def test_instagram_photo_story_none_info_falls_back_to_gallery_dl(tmp_path, monkeypatch, url):
    _block_network(monkeypatch)
    _mock_instagram_photo_story_ytdlp(monkeypatch)
    seen_urls = []

    def fake_find(gdl_url):
        seen_urls.append(gdl_url)
        return _instagram_story_photo_extractor()

    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', fake_find)

    answer = json.loads(engine.extract(url, str(tmp_path)))

    assert 'media' in answer, answer
    media = answer['media']
    assert [item['url'] for item in media['items']] == ['https://scontent.cdninstagram.com/story_photo.jpg']
    assert media['items'][0]['kind'] == 'image'
    assert media['formats'] == []
    assert media['uploader'] == 'alice'
    assert seen_urls == ['https://www.instagram.com/stories/alice/3570766765028588805/']


def test_instagram_photo_story_none_info_works_through_cli(tmp_path, monkeypatch, capsys):
    from chaya_engine import cli

    _block_network(monkeypatch)
    _mock_instagram_photo_story_ytdlp(monkeypatch)
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda url: _instagram_story_photo_extractor())

    code = cli.main(['extract', 'https://www.instagram.com/stories/alice/3570766765028588805/', '--cache', str(tmp_path)])

    assert code == 0
    answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert 'media' in answer, answer
    assert [item['url'] for item in answer['media']['items']] == ['https://scontent.cdninstagram.com/story_photo.jpg']


@pytest.mark.parametrize('gdl_error, with_cookies, expected_kind', [
    (gdl_exception.AuthRequired('cookies', 'login required'), False, 'needs_login'),
    (gdl_exception.AuthenticationError('Invalid credentials'), False, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), False, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), True, 'private'),
    (RuntimeError("Sign in to confirm you're not a bot"), False, 'bot_check'),
    (RuntimeError('HTTP Error 429: Too Many Requests'), False, 'rate_limited'),
    (RuntimeError('Connection timed out'), False, 'network'),
    (gdl_exception.HttpError('503 Service Unavailable'), False, 'network'),
])
def test_none_info_on_post_site_surfaces_actionable_gallery_dl_errors(tmp_path, monkeypatch, gdl_error, with_cookies, expected_kind):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    cookie_file = None
    if with_cookies:
        cookie_path = tmp_path / 'cookies.txt'
        cookie_path.write_text('# Netscape HTTP Cookie File\n')
        cookie_file = str(cookie_path)

    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda self, url, download=True, **kwargs: None)

    def fail_items(*args, **kwargs):
        raise gdl_error

    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    answer = json.loads(
        engine.extract('https://www.instagram.com/stories/alice/3570766765028588805/', str(tmp_path), cookie_file=cookie_file),
    )

    assert answer['error']['kind'] == expected_kind
    assert 'media' not in answer


@pytest.mark.parametrize('items_behavior', [
    lambda *a, **k: None,
    lambda *a, **k: ({}, []),
    lambda *a, **k: (_ for _ in ()).throw(RuntimeError('something completely opaque')),
])
def test_none_info_on_post_site_returns_unavailable_when_fallback_empty_or_opaque(tmp_path, monkeypatch, items_behavior):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda self, url, download=True, **kwargs: None)
    monkeypatch.setattr(engine.posts, 'items_of', items_behavior)

    answer = json.loads(engine.extract('https://www.instagram.com/stories/alice/3570766765028588805/', str(tmp_path)))

    assert answer['error']['kind'] == 'unavailable'
    assert 'media' not in answer


def test_none_info_on_non_post_site_returns_unavailable_without_gallery_dl(tmp_path, monkeypatch):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda self, url, download=True, **kwargs: None)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run on non-post site'))

    answer = json.loads(engine.extract('https://www.youtube.com/watch?v=dQw4w9WgXcQ', str(tmp_path)))

    assert answer['error']['kind'] == 'unavailable'
    assert 'media' not in answer

# endregion


# region page=True public network isolation across direct media, dedicated extractors, and post sites


def _start_local_server(host, handler_cls):
    import http.server
    import threading

    server = http.server.ThreadingHTTPServer((host, 0), handler_cls)
    thread = threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True)
    thread.start()
    return server


@pytest.mark.parametrize('path', ['/clip.m3u8', '/clip.mpd', '/clip.mp4'])
def test_page_direct_media_on_loopback_makes_zero_requests(tmp_path, monkeypatch, path):
    import http.server

    asked = []

    class _Recorder(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            asked.append(self.path)
            self.send_response(200)
            self.send_header('Content-Type', 'video/mp4')
            self.end_headers()

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    for name in ('NO_PROXY', 'no_proxy'):
        monkeypatch.setenv(name, '127.0.0.1')

    server = _start_local_server('127.0.0.1', _Recorder)
    try:
        url = f'http://127.0.0.1:{server.server_port}{path}'
        answer = json.loads(engine.extract(url, str(tmp_path), page=True))
    finally:
        server.shutdown()
        server.server_close()

    assert 'error' in answer, answer
    assert 'media' not in answer
    assert asked == []


@pytest.mark.parametrize('path', ['/hop.m3u8', '/hop.mp4'])
def test_page_direct_media_redirect_to_loopback_makes_zero_requests(tmp_path, monkeypatch, path):
    import http.server
    from chaya_engine import search

    asked_private = []

    class _Private(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            asked_private.append(self.path)
            self.send_response(200)
            self.send_header('Content-Type', 'video/mp4')
            self.end_headers()

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    private_server = _start_local_server('127.0.0.2', _Private)
    private_target = f'http://127.0.0.2:{private_server.server_port}/secret{path[path.rfind("."):]}'

    class _PublicHop(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(302)
            self.send_header('Location', private_target)
            self.end_headers()

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    public_server = _start_local_server('127.0.0.1', _PublicHop)
    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.setenv(name, '127.0.0.1,127.0.0.2')
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) != '127.0.0.2')
        url = f'http://127.0.0.1:{public_server.server_port}{path}'
        answer = json.loads(engine.extract(url, str(tmp_path), page=True))
    finally:
        public_server.shutdown()
        public_server.server_close()
        private_server.shutdown()
        private_server.server_close()

    assert 'error' in answer, answer
    assert 'media' not in answer
    assert asked_private == []


def test_page_direct_manifest_filters_private_formats_and_fragments(tmp_path, monkeypatch):
    import http.server
    from chaya_engine import search

    asked_private = []

    class _Private(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            asked_private.append(self.path)
            self.send_error(404)

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    private_server = _start_local_server('127.0.0.2', _Private)
    private_base = f'http://127.0.0.2:{private_server.server_port}'
    pages = {}

    class _Public(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            status, content_type, body = pages.get(self.path, (404, 'text/plain', b''))
            self.send_response(status)
            self.send_header('Content-Type', content_type)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_HEAD(self):
            status, content_type, body = pages.get(self.path, (404, 'text/plain', b''))
            self.send_response(status)
            self.send_header('Content-Type', content_type)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()

        def log_message(self, *args):
            pass

    public_server = _start_local_server('127.0.0.1', _Public)
    public_base = f'http://127.0.0.1:{public_server.server_port}'
    pages['/mix.mpd'] = (
        200,
        'application/dash+xml',
        f'''<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S"><Period>
<AdaptationSet mimeType="video/mp4">
<Representation id="near" bandwidth="900000" width="1280" height="720" codecs="avc1.4d401f"><SegmentList duration="2">
<SegmentURL media="{private_base}/1.m4s"/><SegmentURL media="{private_base}/2.m4s"/></SegmentList></Representation>
<Representation id="far" bandwidth="500000" width="640" height="360" codecs="avc1.4d401f"><SegmentList duration="2">
<SegmentURL media="{public_base}/1.m4s"/><SegmentURL media="{public_base}/2.m4s"/></SegmentList></Representation>
</AdaptationSet></Period></MPD>'''.strip().encode(),
    )
    pages['/private-only.m3u8'] = (
        200,
        'application/x-mpegURL',
        f'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n{private_base}/360.m3u8\n'.encode(),
    )

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.setenv(name, '127.0.0.1,127.0.0.2')
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) != '127.0.0.2')

        mixed = json.loads(engine.extract(f'{public_base}/mix.mpd', str(tmp_path), fragments=True, page=True))
        assert 'media' in mixed, mixed
        assert [f['format_id'] for f in mixed['media']['formats']] == ['far']

        private_only = json.loads(engine.extract(f'{public_base}/private-only.m3u8', str(tmp_path), page=True))
        assert private_only['error']['kind'] == 'nothing_here'
        assert asked_private == []
    finally:
        public_server.shutdown()
        public_server.server_close()
        private_server.shutdown()
        private_server.server_close()


def test_page_dedicated_extractor_peertube_on_loopback_makes_zero_requests(tmp_path, monkeypatch):
    import socket
    from yt_dlp import YoutubeDL

    attempted = []
    url = 'http://peertube.cpy.re/w/12345678-1234-1234-1234-1234567890ab'
    with YoutubeDL({'quiet': True}) as ydl:
        assert engine._has_dedicated_extractor(ydl, url) is True

    real_getaddrinfo = socket.getaddrinfo

    def fake_getaddrinfo(host, port, *args, **kwargs):
        if host == 'peertube.cpy.re':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('127.0.0.2', port or 0))]
        return real_getaddrinfo(host, port, *args, **kwargs)

    def fail_connect(*args, **kwargs):
        attempted.append(args)
        raise AssertionError(f'must not connect to loopback: {args}')

    for name in ('NO_PROXY', 'no_proxy'):
        monkeypatch.setenv(name, 'peertube.cpy.re,127.0.0.2')
    monkeypatch.setattr(socket, 'getaddrinfo', fake_getaddrinfo)
    monkeypatch.setattr(socket, 'create_connection', fail_connect)

    answer = json.loads(engine.extract(url, str(tmp_path), page=True))

    assert 'error' in answer, answer
    assert 'media' not in answer
    assert attempted == []


def test_page_dedicated_extractor_filters_private_and_non_http_outputs(tmp_path, monkeypatch):
    import ipaddress
    from yt_dlp import YoutubeDL
    from chaya_engine import search

    _block_network(monkeypatch)
    url = 'https://peertube.cpy.re/w/12345678-1234-1234-1234-1234567890ab'

    def fake_addresses(host):
        if host == 'public.example':
            return [ipaddress.ip_address('93.184.216.34')]
        return [ipaddress.ip_address(host.strip('[]'))]

    monkeypatch.setattr(search, '_addresses', fake_addresses)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda self, target, download=True, **kwargs: {
        'id': 'pt1',
        'title': 'Federated clip',
        'extractor_key': 'PeerTube',
        'language': 'en',
        'thumbnail': 'http://127.0.0.1/poster.jpg',
        'formats': [
            {'format_id': 'public', 'url': 'https://public.example/video.mp4', 'ext': 'mp4'},
            {'format_id': 'private', 'url': 'http://127.0.0.1/internal.mp4', 'ext': 'mp4'},
            {'format_id': 'file', 'url': 'file://public.example/etc/passwd', 'ext': 'mp4'},
            {
                'format_id': 'dash_private_frag',
                'url': 'https://public.example/manifest.mpd',
                'protocol': 'http_dash_segments',
                'fragments': [
                    {'url': 'https://public.example/init.mp4'},
                    {'url': 'http://10.0.0.1/seg1.m4s'},
                ],
            },
        ],
        'subtitles': {
            'en': [{'ext': 'vtt', 'url': 'https://public.example/en.vtt'}],
            'de': [{'ext': 'vtt', 'url': 'http://127.0.0.1/de.vtt'}],
            'fr': [{'ext': 'vtt', 'url': 'ftp://public.example/fr.vtt'}],
        },
    })

    answer = json.loads(engine.extract(url, str(tmp_path), fragments=True, subtitles=True, page=True))
    assert 'media' in answer, answer
    media = answer['media']
    assert [f['format_id'] for f in media['formats']] == ['public']
    assert [s['language'] for s in media['subtitles']] == ['en']
    assert media['thumbnail'] is None

    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda self, target, download=True, **kwargs: {
        'id': 'pt2',
        'title': 'Only private',
        'extractor_key': 'PeerTube',
        'formats': [{'format_id': 'private', 'url': 'http://127.0.0.1/internal.mp4', 'ext': 'mp4'}],
    })
    empty = json.loads(engine.extract(url, str(tmp_path), page=True))
    assert empty['error']['kind'] == 'nothing_here'


def test_page_post_sites_pass_public_flag_and_screen_items(tmp_path, monkeypatch):
    import ipaddress
    from yt_dlp import YoutubeDL
    from chaya_engine import search

    _block_network(monkeypatch)

    def fake_addresses(host):
        if host in ('i.pinimg.com', 'scontent.cdninstagram.com'):
            return [ipaddress.ip_address('93.184.216.34')]
        return [ipaddress.ip_address(host.strip('[]'))]

    monkeypatch.setattr(search, '_addresses', fake_addresses)

    seen_flags = {}

    def fake_resolve_pin(url, cache_dir, cookie_file=None, public=False):
        seen_flags['resolve_pin'] = public
        return 'https://www.pinterest.com/pin/1084663891475263837/'

    def fake_items_of(url, cache_dir, cookie_file=None, public=False):
        seen_flags['items_of'] = public
        return (
            {'category': 'pinterest', 'id': '1084663891475263837', 'title': 'Pin'},
            [
                {'url': 'http://127.0.0.1/private.jpg', 'kind': 'image', 'ext': 'jpg', 'width': None, 'height': None, 'http_headers': {}},
                {'url': 'https://i.pinimg.com/originals/ok.jpg', 'kind': 'image', 'ext': 'jpg', 'width': None, 'height': None, 'http_headers': {}},
            ],
        )

    monkeypatch.setattr(engine.posts, 'resolve_pin', fake_resolve_pin)
    monkeypatch.setattr(engine.posts, 'items_of', fake_items_of)
    monkeypatch.setattr(YoutubeDL, 'extract_info', lambda self, target, download=True, **kwargs: (_ for _ in ()).throw(
        RuntimeError('ERROR: [Pinterest] 1084663891475263837: No video formats found!'),
    ))

    pin_answer = json.loads(engine.extract('https://pin.it/abc', str(tmp_path), page=True))
    assert seen_flags == {'resolve_pin': True, 'items_of': True}
    assert [item['url'] for item in pin_answer['media']['items']] == ['https://i.pinimg.com/originals/ok.jpg']
    assert pin_answer['media']['thumbnail'] is None

    def fake_resolve_ig(url, cache_dir, cookie_file=None, public=False):
        seen_flags['resolve_instagram_share'] = public
        return 'https://www.instagram.com/p/DPhoto1/'

    private_photo_post = {
        'code': 'DPhoto1',
        'caption': {'text': 'Private items'},
        'user': {'username': 'someone'},
        'carousel_media': [
            {'image_versions2': {'candidates': [{'url': 'http://127.0.0.1/1.jpg', 'width': 1080, 'height': 1080}]}},
        ],
    }

    def fake_ig_extract(self, target, download=True, **kwargs):
        self.get_info_extractor('Instagram')._extract_product(private_photo_post, video_id='DPhoto1', get_comments=False)
        raise RuntimeError('ERROR: [Instagram] DPhoto1: There is no video in this post')

    monkeypatch.setattr(engine.posts, 'resolve_instagram_share', fake_resolve_ig)
    monkeypatch.setattr(YoutubeDL, 'extract_info', fake_ig_extract)

    ig_answer = json.loads(engine.extract('https://www.instagram.com/share/p/BA123abc/', str(tmp_path), page=True))
    assert seen_flags['resolve_instagram_share'] is True
    assert ig_answer['error']['kind'] == 'nothing_here'


def test_page_dedicated_extractor_preserves_cookie_file_for_signed_in_relookup(tmp_path, monkeypatch):
    import ipaddress
    from yt_dlp import YoutubeDL
    from chaya_engine import search

    _block_network(monkeypatch)
    seen_cookiefile = []

    def fake_extract_info(self, url, download=True, **kwargs):
        seen_cookiefile.append(self.params.get('cookiefile'))
        return {'id': 'v1', 'title': 'Signed in', 'formats': [{'format_id': '18', 'url': 'https://public.example/v.mp4'}]}

    monkeypatch.setattr(search, '_addresses', lambda host: [ipaddress.ip_address('93.184.216.34')])
    monkeypatch.setattr(YoutubeDL, 'extract_info', fake_extract_info)

    cookies = tmp_path / 'cookies.txt'
    cookies.write_text('# Netscape HTTP Cookie File\n')
    answer = json.loads(engine.extract('https://www.youtube.com/watch?v=dQw4w9WgXcQ', str(tmp_path),
                                       cookie_file=str(cookies), page=True))
    assert 'media' in answer, answer
    assert seen_cookiefile == [str(cookies)]

# endregion


# region photo-only X quote tweets


def _x_video_media(media_id='9990001', url='https://video.twimg.com/ext_tw_video/9990001/pu/vid/720x1280/clip.mp4'):
    return {
        'id_str': media_id,
        'type': 'video',
        'media_url_https': f'https://pbs.twimg.com/ext_tw_video_thumb/{media_id}/pu/img/thumb.jpg',
        'video_info': {
            'duration_millis': 12000,
            'variants': [
                {'bitrate': 832000, 'content_type': 'video/mp4', 'url': url},
            ],
        },
    }


def _x_photo_media(media_id, filename):
    return {
        'id_str': media_id,
        'type': 'photo',
        'media_url_https': f'https://pbs.twimg.com/media/{filename}',
    }


def _x_photo_quote_status(tweet_id='2000000001'):
    return {
        'id_str': tweet_id,
        'full_text': 'Two photos quoting a video',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'extended_entities': {
            'media': [
                _x_photo_media('2001', 'photo1.jpg'),
                _x_photo_media('2002', 'photo2.jpg'),
            ],
        },
        'quoted_status': {
            'id_str': '1000000001',
            'full_text': 'Original video tweet',
            'user': {'name': 'Bob', 'screen_name': 'bob'},
            'extended_entities': {
                'media': [_x_video_media()],
            },
        },
    }


def _x_syndication_photo_quote_payload(tweet_id='2000000001'):
    return {
        'id_str': tweet_id,
        'text': 'Two photos quoting a video',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'mediaDetails': [
            _x_photo_media('2001', 'photo1.jpg'),
            _x_photo_media('2002', 'photo2.jpg'),
        ],
        'quoted_tweet': {
            'id_str': '1000000001',
            'text': 'Original video tweet',
            'user': {'name': 'Bob', 'screen_name': 'bob'},
            'mediaDetails': [_x_video_media()],
        },
    }


def test_keeping_twitter_extractor_replaces_yt_dlps_own():
    from yt_dlp import YoutubeDL

    keeping = engine._KeepingTwitterIE()
    with YoutubeDL({'quiet': True}) as ydl:
        ydl.add_info_extractor(keeping)
        assert ydl.get_info_extractor('Twitter') is keeping
    assert keeping.suitable('https://x.com/alice/status/2000000001')
    assert keeping.suitable('https://twitter.com/alice/status/2000000001')
    assert keeping.suitable('https://mobile.x.com/alice/status/2000000001')


@pytest.mark.parametrize('url', [
    'https://x.com/alice/status/2000000001',
    'https://twitter.com/alice/status/2000000001',
    'https://mobile.x.com/alice/status/2000000001',
    'https://x.com/alice/status/2000000001/photo/1',
])
def test_photo_only_x_quote_tweet_routes_to_gallery_dl(tmp_path, monkeypatch, url):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: _x_photo_quote_status('2000000001'))
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda u: _tweet_photo_extractor('2000000001'))

    answer = json.loads(engine.extract(url, str(tmp_path)))

    assert 'media' in answer, answer
    media = answer['media']
    assert [item['url'] for item in media['items']] == [
        'https://pbs.twimg.com/media/photo1.jpg?name=orig',
        'https://pbs.twimg.com/media/photo2.jpg?name=orig',
    ]
    assert media['formats'] == []
    assert media['uploader'] == 'alice'


def test_photo_only_x_quote_tweet_works_through_cli(tmp_path, monkeypatch, capsys):
    from yt_dlp.extractor.twitter import TwitterIE
    from chaya_engine import cli

    _block_network(monkeypatch)
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: _x_photo_quote_status('2000000001'))
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda u: _tweet_photo_extractor('2000000001'))

    code = cli.main(['extract', 'https://x.com/alice/status/2000000001', '--cache', str(tmp_path)])

    assert code == 0
    answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert 'media' in answer, answer
    assert [item['url'] for item in answer['media']['items']] == [
        'https://pbs.twimg.com/media/photo1.jpg?name=orig',
        'https://pbs.twimg.com/media/photo2.jpg?name=orig',
    ]
    assert answer['media']['formats'] == []


def test_tco_short_link_to_photo_only_x_quote_tweet_routes_to_gallery_dl(tmp_path, monkeypatch):
    from gallery_dl.extractor.message import Message
    from yt_dlp.extractor.twitter import TwitterIE, TwitterShortenerIE

    _block_network(monkeypatch)
    tweet_url = 'https://x.com/alice/status/2000000001'
    tco_url = 'https://t.co/photoquote'

    class _FakeResp:
        url = tweet_url

    monkeypatch.setattr(TwitterShortenerIE, '_request_webpage', lambda self, *a, **k: _FakeResp())
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: _x_photo_quote_status('2000000001'))
    extractors = {
        tco_url: _FakeGalleryExtractor('tco', [(Message.Queue, tweet_url, {})]),
        tweet_url: _tweet_photo_extractor('2000000001'),
    }
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', extractors.get)

    answer = json.loads(engine.extract(tco_url, str(tmp_path)))

    assert 'media' in answer, answer
    assert [item['url'] for item in answer['media']['items']] == [
        'https://pbs.twimg.com/media/photo1.jpg?name=orig',
        'https://pbs.twimg.com/media/photo2.jpg?name=orig',
    ]
    assert answer['media']['formats'] == []


def test_photo_only_x_quote_tweet_via_syndication_api_routes_to_gallery_dl(tmp_path, monkeypatch):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    monkeypatch.setattr(
        TwitterIE,
        '_extract_status',
        lambda self, twid: self._call_syndication_api(twid),
    )
    monkeypatch.setattr(
        TwitterIE,
        '_download_json',
        lambda self, *a, **k: _x_syndication_photo_quote_payload('2000000001'),
    )
    monkeypatch.setattr(engine.posts.gdl_extractor, 'find', lambda u: _tweet_photo_extractor('2000000001'))

    answer = json.loads(engine.extract('https://x.com/alice/status/2000000001', str(tmp_path)))

    assert 'media' in answer, answer
    assert [item['url'] for item in answer['media']['items']] == [
        'https://pbs.twimg.com/media/photo1.jpg?name=orig',
        'https://pbs.twimg.com/media/photo2.jpg?name=orig',
    ]
    assert answer['media']['formats'] == []


def test_photo_only_x_quote_tweet_page_mode_pins_public_and_screens_items(tmp_path, monkeypatch):
    import ipaddress
    from yt_dlp.extractor.twitter import TwitterIE
    from chaya_engine import search

    _block_network(monkeypatch)
    seen_public = []

    def fake_addresses(host):
        if host == 'pbs.twimg.com':
            return [ipaddress.ip_address('93.184.216.34')]
        return [ipaddress.ip_address(host.strip('[]'))]

    def fake_items_of(url, cache_dir, cookie_file=None, public=False):
        seen_public.append(public)
        return (
            {'category': 'twitter', 'tweet_id': 2000000001, 'content': 'Photos', 'author': {'name': 'alice'}},
            [
                {'url': 'http://127.0.0.1/private.jpg', 'kind': 'image', 'ext': 'jpg', 'width': 800, 'height': 600, 'http_headers': {}},
                {'url': 'https://pbs.twimg.com/media/photo1.jpg?name=orig', 'kind': 'image', 'ext': 'jpg', 'width': 1200, 'height': 900, 'http_headers': {}},
            ],
        )

    monkeypatch.setattr(search, '_addresses', fake_addresses)
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: _x_photo_quote_status('2000000001'))
    monkeypatch.setattr(engine.posts, 'items_of', fake_items_of)

    answer = json.loads(engine.extract('https://x.com/alice/status/2000000001', str(tmp_path), page=True))

    assert seen_public == [True]
    assert 'media' in answer, answer
    assert [item['url'] for item in answer['media']['items']] == ['https://pbs.twimg.com/media/photo1.jpg?name=orig']
    assert answer['media']['formats'] == []


@pytest.mark.parametrize('status', [
    # Single-video tweet of its own
    {
        'id_str': '3001',
        'full_text': 'Own video',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'extended_entities': {'media': [_x_video_media('300101')]},
    },
    # Mixed outer tweet (1 video + photos)
    {
        'id_str': '3002',
        'full_text': 'Video and photo',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'extended_entities': {'media': [_x_video_media('300201'), _x_photo_media('300202', 'p.jpg')]},
    },
    # Mixed outer tweet (1 animated_gif + photo)
    {
        'id_str': '3003',
        'full_text': 'GIF and photo',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'extended_entities': {
            'media': [
                {**_x_video_media('300301'), 'type': 'animated_gif'},
                _x_photo_media('300302', 'p.jpg'),
            ],
        },
    },
    # Text-only tweet quoting a video (GraphQL/legacy)
    {
        'id_str': '3004',
        'full_text': 'Look at this video',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'quoted_status': {
            'id_str': '1000000001',
            'full_text': 'Original video',
            'user': {'name': 'Bob', 'screen_name': 'bob'},
            'extended_entities': {'media': [_x_video_media('300401')]},
        },
    },
])
def test_non_photo_only_x_tweets_keep_yt_dlp_formats_without_gallery_dl(tmp_path, monkeypatch, status):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: status)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run'))

    answer = json.loads(engine.extract(f'https://x.com/alice/status/{status["id_str"]}', str(tmp_path)))

    assert 'media' in answer, answer
    assert 'items' not in answer['media']
    assert len(answer['media']['formats']) == 1


@pytest.mark.parametrize('syndication_payload', [
    # Text-only quote tweet via syndication API (quoted video merged into extended_entities.media)
    {
        'id_str': '3010',
        'text': 'Look at this video',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'quoted_tweet': {
            'id_str': '1000000001',
            'text': 'Original video',
            'user': {'name': 'Bob', 'screen_name': 'bob'},
            'mediaDetails': [_x_video_media('301001')],
        },
    },
    # Mixed outer tweet (1 video + photo) via syndication API
    {
        'id_str': '3011',
        'text': 'Video and photo',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'mediaDetails': [_x_video_media('301101'), _x_photo_media('301102', 'p.jpg')],
    },
])
def test_syndication_text_only_quote_and_mixed_tweets_skip_gallery_dl(tmp_path, monkeypatch, syndication_payload):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: self._call_syndication_api(twid))
    monkeypatch.setattr(TwitterIE, '_download_json', lambda self, *a, **k: syndication_payload)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run'))

    answer = json.loads(engine.extract(f'https://x.com/alice/status/{syndication_payload["id_str"]}', str(tmp_path)))

    assert 'media' in answer, answer
    assert 'items' not in answer['media']
    assert len(answer['media']['formats']) == 1


def test_explicit_video_index_x_url_skips_photo_only_override(tmp_path, monkeypatch):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    # Outer tweet has 1 photo and quotes a tweet with 1 video; /video/1 succeeds if TwitterIE returns the video.
    status = {
        'id_str': '2000000001',
        'full_text': 'Photo quoting video',
        'user': {'name': 'Alice', 'screen_name': 'alice'},
        'extended_entities': {'media': [_x_photo_media('2001', 'photo1.jpg')]},
        'quoted_status': {
            'id_str': '1000000001',
            'full_text': 'Quoted video',
            'user': {'name': 'Bob', 'screen_name': 'bob'},
            'extended_entities': {'media': [_x_video_media('9990001')]},
        },
    }

    def fake_real_extract(self, url):
        self._extract_status('2000000001')
        return {
            'id': '9990001',
            'title': 'Alice - Photo quoting video',
            'webpage_url': url,
            'formats': [{'format_id': 'http-832', 'url': 'https://video.twimg.com/clip.mp4', 'ext': 'mp4'}],
        }

    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: status)
    monkeypatch.setattr(TwitterIE, '_real_extract', fake_real_extract)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run on /video/1'))

    answer = json.loads(engine.extract('https://x.com/alice/status/2000000001/video/1', str(tmp_path)))

    assert 'media' in answer, answer
    assert 'items' not in answer['media']
    assert [f['format_id'] for f in answer['media']['formats']] == ['http-832']


@pytest.mark.parametrize('gdl_error, with_cookies, expected_kind', [
    (gdl_exception.AuthRequired('cookies', 'login required'), False, 'needs_login'),
    (gdl_exception.AuthenticationError('Invalid credentials'), False, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), False, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), True, 'private'),
    (RuntimeError("Sign in to confirm you're not a bot"), False, 'bot_check'),
    (RuntimeError('HTTP Error 429: Too Many Requests'), False, 'rate_limited'),
    (RuntimeError('Connection timed out'), False, 'network'),
    (gdl_exception.HttpError('503 Service Unavailable'), False, 'network'),
])
def test_photo_only_x_quote_tweet_surfaces_actionable_gallery_dl_errors(
    tmp_path, monkeypatch, gdl_error, with_cookies, expected_kind,
):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    cookie_file = None
    if with_cookies:
        cookie_path = tmp_path / 'cookies.txt'
        cookie_path.write_text('# Netscape HTTP Cookie File\n')
        cookie_file = str(cookie_path)

    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: _x_photo_quote_status('2000000001'))

    def fail_items(*args, **kwargs):
        raise gdl_error

    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    answer = json.loads(engine.extract('https://x.com/alice/status/2000000001', str(tmp_path), cookie_file=cookie_file))

    assert answer['error']['kind'] == expected_kind
    assert 'media' not in answer


@pytest.mark.parametrize('items_behavior', [
    lambda *a, **k: None,
    lambda *a, **k: ({}, []),
    lambda *a, **k: (_ for _ in ()).throw(RuntimeError('something completely opaque')),
])
def test_photo_only_x_quote_tweet_falls_through_when_gallery_dl_empty_or_non_actionable(
    tmp_path, monkeypatch, items_behavior,
):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)
    called = []

    def fake_items(*args, **kwargs):
        called.append(True)
        return items_behavior(*args, **kwargs)

    monkeypatch.setattr(TwitterIE, '_extract_status', lambda self, twid: _x_photo_quote_status('2000000001'))
    monkeypatch.setattr(engine.posts, 'items_of', fake_items)

    answer = json.loads(engine.extract('https://x.com/alice/status/2000000001', str(tmp_path)))

    assert called == [True]
    assert 'media' in answer, answer
    assert 'items' not in answer['media']
    assert len(answer['media']['formats']) == 1


@pytest.mark.parametrize('weird_status', [
    None,
    ['not', 'a', 'dict'],
    {'id_str': '4001', 'attachments': [{'kind': 'image'}]},
    {'id_str': '4002', 'extended_entities': 'not-a-dict'},
    {'id_str': '4003', 'extended_entities': {'media': 'not-a-list'}},
    {'id_str': '4004', 'extended_entities': {'media': ['not-a-dict']}},
    {'id_str': '4005', 'extended_entities': {'media': [{'type': None}]}},
    {'id_str': '4006', 'mediaDetails': 'not-a-list'},
])
def test_x_photo_only_falls_back_to_yt_dlp_when_yt_dlp_internals_change_shape(tmp_path, monkeypatch, weird_status):
    from yt_dlp.extractor.twitter import TwitterIE

    _block_network(monkeypatch)

    def fake_real_extract(self, url):
        if weird_status is not None:
            self.status = weird_status
        return {
            'id': '9990001',
            'title': 'Alice - Tweet',
            'webpage_url': url,
            'formats': [{'format_id': 'http-832', 'url': 'https://video.twimg.com/clip.mp4', 'ext': 'mp4'}],
        }

    monkeypatch.setattr(TwitterIE, '_real_extract', fake_real_extract)
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run on unknown shape'))

    answer = json.loads(engine.extract('https://x.com/alice/status/4001', str(tmp_path)))

    assert 'media' in answer, answer
    assert 'items' not in answer['media']
    assert [f['format_id'] for f in answer['media']['formats']] == ['http-832']

# endregion


# region empty playlist fallback errors and unavailable classification


@pytest.mark.parametrize('url', [
    'https://www.instagram.com/stories/alice/3570766765028588805/',
    'https://www.instagram.com/stories/highlights/17890000000000001/',
])
@pytest.mark.parametrize('entries', [[], [None]])
@pytest.mark.parametrize('gdl_error, with_cookies, expected_kind', [
    (gdl_exception.AuthRequired('cookies', 'login required'), False, 'needs_login'),
    (gdl_exception.AuthenticationError('Invalid credentials'), False, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), False, 'needs_login'),
    (gdl_exception.AuthorizationError('Forbidden'), True, 'private'),
    (RuntimeError("Sign in to confirm you're not a bot"), False, 'bot_check'),
    (RuntimeError('HTTP Error 429: Too Many Requests'), False, 'rate_limited'),
    (RuntimeError('Connection timed out'), False, 'network'),
    (gdl_exception.HttpError('503 Service Unavailable'), False, 'network'),
])
def test_empty_playlist_on_post_site_surfaces_actionable_gallery_dl_errors(
    tmp_path, monkeypatch, url, entries, gdl_error, with_cookies, expected_kind,
):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    cookie_file = None
    if with_cookies:
        cookie_path = tmp_path / 'cookies.txt'
        cookie_path.write_text('# Netscape HTTP Cookie File\n')
        cookie_file = str(cookie_path)

    monkeypatch.setattr(
        YoutubeDL,
        'extract_info',
        lambda self, target_url, download=True, **kwargs: {'_type': 'playlist', 'entries': list(entries)},
    )

    def fail_items(*args, **kwargs):
        raise gdl_error

    monkeypatch.setattr(engine.posts, 'items_of', fail_items)

    answer = json.loads(engine.extract(url, str(tmp_path), cookie_file=cookie_file))

    assert answer['error']['kind'] == expected_kind
    assert 'media' not in answer


@pytest.mark.parametrize('entries', [[], [None], None])
@pytest.mark.parametrize('items_behavior', [
    lambda *a, **k: None,
    lambda *a, **k: ({}, []),
    lambda *a, **k: (_ for _ in ()).throw(RuntimeError('something completely opaque')),
])
def test_empty_playlist_on_post_site_returns_unavailable_when_fallback_empty_or_opaque(
    tmp_path, monkeypatch, entries, items_behavior,
):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    monkeypatch.setattr(
        YoutubeDL,
        'extract_info',
        lambda self, url, download=True, **kwargs: {'_type': 'playlist', 'entries': entries},
    )
    monkeypatch.setattr(engine.posts, 'items_of', items_behavior)

    answer = json.loads(engine.extract('https://www.instagram.com/stories/alice/3570766765028588805/', str(tmp_path)))

    assert answer['error']['kind'] == 'unavailable'
    assert 'media' not in answer


@pytest.mark.parametrize('entries', [[], [None]])
def test_empty_playlist_on_non_post_site_returns_unavailable_without_gallery_dl(tmp_path, monkeypatch, entries):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    monkeypatch.setattr(
        YoutubeDL,
        'extract_info',
        lambda self, url, download=True, **kwargs: {'_type': 'playlist', 'entries': list(entries)},
    )
    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run on non-post site'))

    answer = json.loads(engine.extract('https://www.youtube.com/playlist?list=PL1234567890', str(tmp_path)))

    assert answer['error']['kind'] == 'unavailable'
    assert 'media' not in answer


def test_empty_playlist_page_mode_pins_public_screens_items_and_preserves_actionable_errors(tmp_path, monkeypatch):
    import ipaddress
    from yt_dlp import YoutubeDL
    from chaya_engine import search

    _block_network(monkeypatch)
    seen_public = []

    def fake_addresses(host):
        if host == 'scontent.cdninstagram.com':
            return [ipaddress.ip_address('93.184.216.34')]
        return [ipaddress.ip_address(host.strip('[]'))]

    monkeypatch.setattr(search, '_addresses', fake_addresses)
    monkeypatch.setattr(
        YoutubeDL,
        'extract_info',
        lambda self, url, download=True, **kwargs: {'_type': 'playlist', 'entries': [None]},
    )

    def return_mixed_items(url, cache_dir, cookie_file=None, public=False):
        seen_public.append(public)
        return (
            {'category': 'instagram', 'media_id': '1', 'username': 'alice', 'description': 'Highlight'},
            [
                {'url': 'http://127.0.0.1/private.jpg', 'kind': 'image', 'ext': 'jpg', 'width': 800, 'height': 600, 'http_headers': {}},
                {'url': 'https://scontent.cdninstagram.com/highlight.jpg', 'kind': 'image', 'ext': 'jpg', 'width': 1080, 'height': 1920, 'http_headers': {}},
            ],
        )

    monkeypatch.setattr(engine.posts, 'items_of', return_mixed_items)
    media_answer = json.loads(
        engine.extract('https://www.instagram.com/stories/highlights/17890000000000001/', str(tmp_path), page=True),
    )
    assert seen_public == [True]
    assert 'media' in media_answer, media_answer
    assert [item['url'] for item in media_answer['media']['items']] == ['https://scontent.cdninstagram.com/highlight.jpg']

    def raise_auth_required(url, cache_dir, cookie_file=None, public=False):
        seen_public.append(public)
        raise gdl_exception.AuthRequired('cookies', 'login required')

    monkeypatch.setattr(engine.posts, 'items_of', raise_auth_required)
    error_answer = json.loads(
        engine.extract('https://www.instagram.com/stories/alice/3570766765028588805/', str(tmp_path), page=True),
    )
    assert seen_public == [True, True]
    assert error_answer['error']['kind'] == 'needs_login'
    assert 'media' not in error_answer

    monkeypatch.setattr(engine.posts, 'items_of', lambda url, cache_dir, cookie_file=None, public=False: None)
    empty_answer = json.loads(
        engine.extract('https://www.instagram.com/stories/alice/3570766765028588805/', str(tmp_path), page=True),
    )
    assert empty_answer['error']['kind'] == 'unavailable'
    assert 'media' not in empty_answer


def test_empty_playlist_fallback_and_unavailable_work_through_cli(tmp_path, monkeypatch, capsys):
    from yt_dlp import YoutubeDL
    from chaya_engine import cli

    _block_network(monkeypatch)
    monkeypatch.setattr(
        YoutubeDL,
        'extract_info',
        lambda self, url, download=True, **kwargs: {'_type': 'playlist', 'entries': [None]},
    )

    def raise_auth_required(*args, **kwargs):
        raise gdl_exception.AuthRequired('cookies', 'login required')

    monkeypatch.setattr(engine.posts, 'items_of', raise_auth_required)
    code = cli.main([
        'extract', 'https://www.instagram.com/stories/highlights/17890000000000001/', '--cache', str(tmp_path),
    ])
    assert code == 0
    answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert answer['error']['kind'] == 'needs_login'
    assert 'media' not in answer

    def raise_forbidden(*args, **kwargs):
        raise gdl_exception.AuthorizationError('Forbidden')

    monkeypatch.setattr(engine.posts, 'items_of', raise_forbidden)
    code = cli.main([
        'extract', 'https://www.instagram.com/stories/alice/3570766765028588805/', '--cache', str(tmp_path), '--page',
    ])
    assert code == 0
    answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert answer['error']['kind'] == 'needs_login'
    assert 'media' not in answer

    monkeypatch.setattr(engine.posts, 'items_of', lambda *a, **k: pytest.fail('gallery-dl must not run on non-post site'))
    code = cli.main(['extract', 'https://www.youtube.com/playlist?list=PL1234567890', '--cache', str(tmp_path)])
    assert code == 0
    answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert answer['error']['kind'] == 'unavailable'
    assert 'media' not in answer


def test_non_empty_playlist_on_post_site_keeps_yt_dlp_video_when_gallery_dl_fails(tmp_path, monkeypatch):
    from yt_dlp import YoutubeDL

    _block_network(monkeypatch)
    monkeypatch.setattr(
        YoutubeDL,
        'extract_info',
        lambda self, url, download=True, **kwargs: {
            '_type': 'playlist',
            'entries': [
                None,
                {'id': 'v1', 'title': 'Story video', 'formats': [{'format_id': 'a', 'url': 'https://cdn.example/1.mp4'}]},
            ],
        },
    )

    def raise_auth_required(*args, **kwargs):
        raise gdl_exception.AuthRequired('cookies', 'login required')

    monkeypatch.setattr(engine.posts, 'items_of', raise_auth_required)

    answer = json.loads(engine.extract('https://www.instagram.com/stories/alice/3570766765028588805/', str(tmp_path)))

    assert 'media' in answer, answer
    assert answer['media']['title'] == 'Story video'
    assert answer['media']['formats'][0]['url'] == 'https://cdn.example/1.mp4'

# endregion


# region writesubtitles in extract()


def _tiktok_aweme_detail(subtitles):
    return {
        'id': '7123456789012345678',
        'desc': 'Captioned clip',
        'author': {'uniqueId': 'alice', 'nickname': 'Alice'},
        'video': {
            'duration': 15,
            'playAddr': 'https://v16m.tiktokcdn.com/video/clip.mp4',
            'cover': 'https://p16.tiktokcdn.com/cover.jpg',
            'subtitleInfos': subtitles,
        },
    }


def _patch_tiktok_web(monkeypatch, aweme_detail):
    from yt_dlp.extractor.tiktok import TikTokIE

    monkeypatch.setattr(TikTokIE, '_KNOWN_APP_INFO', ())
    monkeypatch.setattr(
        TikTokIE,
        '_extract_web_data_and_status',
        lambda self, url, video_id, fatal=True: (aweme_detail, 0),
    )


def test_writesubtitles_option_is_set_only_when_subtitles_is_true(monkeypatch):
    _FakeYoutubeDL.result = {'id': 'x', 'title': 'T'}
    monkeypatch.setattr(engine, 'YoutubeDL', _FakeYoutubeDL)

    engine.extract('https://example.com/v', '/cache', subtitles=True)
    assert _FakeYoutubeDL.options.get('writesubtitles') is True
    assert 'writeautomaticsub' not in _FakeYoutubeDL.options

    engine.extract('https://example.com/v', '/cache', subtitles=False)
    assert 'writesubtitles' not in _FakeYoutubeDL.options
    assert 'writeautomaticsub' not in _FakeYoutubeDL.options


def test_tiktok_subtitles_are_returned_when_subtitles_is_true_and_no_files_are_written(tmp_path, monkeypatch):
    _block_network(monkeypatch)
    work_dir = tmp_path / 'work'
    cache_dir = tmp_path / 'cache'
    work_dir.mkdir()
    cache_dir.mkdir()
    monkeypatch.chdir(work_dir)

    _patch_tiktok_web(monkeypatch, _tiktok_aweme_detail([
        {'LanguageCodeName': 'eng-US', 'Url': 'https://v16m.tiktokcdn.com/subs/en.vtt', 'Format': 'webvtt'},
    ]))
    url = 'https://www.tiktok.com/@alice/video/7123456789012345678'

    with_subs = json.loads(engine.extract(url, str(cache_dir), subtitles=True))
    assert 'media' in with_subs, with_subs
    assert with_subs['media']['subtitles'] == [
        {'language': 'eng-US', 'url': 'https://v16m.tiktokcdn.com/subs/en.vtt', 'automatic': False},
    ]
    assert with_subs['media']['formats']
    assert list(work_dir.iterdir()) == []
    assert list(cache_dir.rglob('*')) == []

    without_subs = json.loads(engine.extract(url, str(cache_dir), subtitles=False))
    assert 'media' in without_subs, without_subs
    assert 'subtitles' not in without_subs['media']
    assert without_subs['media']['formats']
    assert list(work_dir.iterdir()) == []
    assert list(cache_dir.rglob('*')) == []


def test_tiktok_subtitles_work_through_windows_cli_and_page_mode(tmp_path, monkeypatch, capsys):
    import ipaddress
    from chaya_engine import cli, search

    _block_network(monkeypatch)
    work_dir = tmp_path / 'work'
    cache_dir = tmp_path / 'cache'
    work_dir.mkdir()
    cache_dir.mkdir()
    monkeypatch.chdir(work_dir)

    def fake_addresses(host):
        if host.endswith('tiktokcdn.com'):
            return [ipaddress.ip_address('93.184.216.34')]
        return [ipaddress.ip_address(host.strip('[]'))]

    monkeypatch.setattr(search, '_addresses', fake_addresses)
    _patch_tiktok_web(monkeypatch, _tiktok_aweme_detail([
        {'LanguageCodeName': 'eng-US', 'Url': 'https://v16m.tiktokcdn.com/subs/en.vtt', 'Format': 'webvtt'},
        {'LanguageCodeName': 'deu-DE', 'Url': 'http://127.0.0.1/private.vtt', 'Format': 'webvtt'},
    ]))
    url = 'https://www.tiktok.com/@alice/video/7123456789012345678'

    code = cli.main(['extract', url, '--cache', str(cache_dir), '--subtitles'])
    assert code == 0
    cli_answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert 'media' in cli_answer, cli_answer
    assert [s['language'] for s in cli_answer['media']['subtitles']] == ['eng-US', 'deu-DE']
    assert list(work_dir.iterdir()) == []
    assert list(cache_dir.rglob('*')) == []

    code = cli.main(['extract', url, '--cache', str(cache_dir), '--subtitles', '--page'])
    assert code == 0
    page_answer = json.loads(capsys.readouterr().out.strip().splitlines()[-1])
    assert 'media' in page_answer, page_answer
    assert page_answer['media']['subtitles'] == [
        {'language': 'eng-US', 'url': 'https://v16m.tiktokcdn.com/subs/en.vtt', 'automatic': False},
    ]
    assert list(work_dir.iterdir()) == []
    assert list(cache_dir.rglob('*')) == []


def test_on_page_fallback_passes_writesubtitles_and_strips_cookies(tmp_path, monkeypatch):
    from chaya_engine import page_media

    _block_network(monkeypatch)
    cookie_path = tmp_path / 'cookies.txt'
    cookie_path.write_text('# Netscape HTTP Cookie File\n')
    seen = []

    def fake_media_on(url, options, shape):
        seen.append(dict(options))
        return shape({
            'id': 'p1',
            'title': 'Page video',
            'formats': [{'format_id': 'mp4', 'url': 'https://cdn.example/p1.mp4', 'ext': 'mp4'}],
            'subtitles': {'en': [{'ext': 'vtt', 'url': 'https://cdn.example/p1.vtt'}]},
        })

    monkeypatch.setattr(page_media, 'media_on', fake_media_on)

    with_subs = json.loads(
        engine.extract(
            'https://example.com/article', str(tmp_path), cookie_file=str(cookie_path), subtitles=True, page=True,
        ),
    )
    assert 'media' in with_subs, with_subs
    assert with_subs['media']['subtitles'] == [
        {'language': 'en', 'url': 'https://cdn.example/p1.vtt', 'automatic': False},
    ]
    assert seen[0].get('writesubtitles') is True
    assert 'writeautomaticsub' not in seen[0]
    assert 'cookiefile' not in seen[0]

    without_subs = json.loads(
        engine.extract(
            'https://example.com/article', str(tmp_path), cookie_file=str(cookie_path), subtitles=False, page=True,
        ),
    )
    assert 'media' in without_subs, without_subs
    assert 'subtitles' not in without_subs['media']
    assert 'writesubtitles' not in seen[1]
    assert 'writeautomaticsub' not in seen[1]
    assert 'cookiefile' not in seen[1]


@pytest.mark.parametrize('subtitle_error', [
    'HTTP Error 500: Internal Server Error',
    'Sign in required to access subtitles',
])
def test_failing_or_login_gated_subtitle_request_does_not_fail_video_lookup(tmp_path, monkeypatch, subtitle_error):
    import ipaddress
    from yt_dlp.extractor.rtve import RTVEALaCartaIE
    from yt_dlp.utils import ExtractorError
    from chaya_engine import search

    _block_network(monkeypatch)
    subtitle_requests = []

    def fake_download_json(self, url, video_id, *args, **kwargs):
        if 'subtitulos.json' in url:
            subtitle_requests.append(video_id)
            raise ExtractorError(subtitle_error, expected=True)
        return {
            'page': {
                'items': [{
                    'state': 'PUBLIC',
                    'title': 'RTVE Clip',
                    'thumbnail': 'https://cdn.rtve.example/thumb.jpg',
                }],
            },
        }

    monkeypatch.setattr(RTVEALaCartaIE, '_download_json', fake_download_json)
    monkeypatch.setattr(
        RTVEALaCartaIE,
        '_extract_png_formats_and_subtitles',
        lambda self, video_id: ([{'format_id': 'mp4', 'url': 'https://cdn.rtve.example/video.mp4', 'ext': 'mp4'}], {}),
    )
    monkeypatch.setattr(
        search,
        '_addresses',
        lambda host: [ipaddress.ip_address('93.184.216.34')] if host == 'cdn.rtve.example'
        else [ipaddress.ip_address(host.strip('[]'))],
    )

    url = 'https://www.rtve.es/play/videos/telediario/clip/1234567/'

    direct = json.loads(engine.extract(url, str(tmp_path), subtitles=True))
    assert 'media' in direct, direct
    assert direct['media']['title'] == 'RTVE Clip'
    assert [f['url'] for f in direct['media']['formats']] == ['https://cdn.rtve.example/video.mp4']
    assert direct['media']['subtitles'] == []

    page_answer = json.loads(engine.extract(url, str(tmp_path), subtitles=True, page=True))
    assert 'media' in page_answer, page_answer
    assert [f['url'] for f in page_answer['media']['formats']] == ['https://cdn.rtve.example/video.mp4']
    assert page_answer['media']['subtitles'] == []

    assert subtitle_requests == ['1234567', '1234567']


def test_youtube_results_are_unchanged_with_writesubtitles_enabled(tmp_path, monkeypatch):
    from yt_dlp import YoutubeDL
    from yt_dlp.extractor.youtube._video import (
        STREAMING_DATA_AVAILABLE_AT_TIMESTAMP,
        STREAMING_DATA_CLIENT_NAME,
        STREAMING_DATA_FETCH_GVS_PO_TOKEN,
        STREAMING_DATA_FETCH_SUBS_PO_TOKEN,
        STREAMING_DATA_INNERTUBE_CONTEXT,
        STREAMING_DATA_IS_PREMIUM_SUBSCRIBER,
        STREAMING_DATA_PLAYER_TOKEN_PROVIDED,
        YoutubeIE,
    )

    _block_network(monkeypatch)
    work_dir = tmp_path / 'work'
    cache_dir = tmp_path / 'cache'
    work_dir.mkdir()
    cache_dir.mkdir()
    monkeypatch.chdir(work_dir)

    def make_player_responses():
        return [{
            'playabilityStatus': {'status': 'OK'},
            'videoDetails': {
                'videoId': 'dQw4w9WgXcQ',
                'title': 'YouTube Clip',
                'author': 'Channel',
                'lengthSeconds': '212',
                'channelId': 'UCuAXFkgsw1L7xaCfnd5JJOw',
            },
            'streamingData': {
                STREAMING_DATA_AVAILABLE_AT_TIMESTAMP: 0,
                STREAMING_DATA_CLIENT_NAME: 'android',
                STREAMING_DATA_INNERTUBE_CONTEXT: {'client': {'clientName': 'ANDROID'}},
                STREAMING_DATA_FETCH_GVS_PO_TOKEN: lambda *a, **k: None,
                STREAMING_DATA_FETCH_SUBS_PO_TOKEN: lambda required=False: None,
                STREAMING_DATA_IS_PREMIUM_SUBSCRIBER: False,
                STREAMING_DATA_PLAYER_TOKEN_PROVIDED: False,
                'formats': [{
                    'itag': 18,
                    'url': 'https://rr1.googlevideo.com/videoplayback?itag=18',
                    'mimeType': 'video/mp4; codecs="avc1.42001E, mp4a.40.2"',
                    'width': 640,
                    'height': 360,
                }],
            },
            'captions': {
                'playerCaptionsTracklistRenderer': {
                    'captionTracks': [
                        {
                            'baseUrl': 'https://www.youtube.com/api/timedtext?v=dQw4w9WgXcQ&lang=en',
                            'name': {'simpleText': 'English'},
                            'vssId': '.en',
                            'languageCode': 'en',
                            'isTranslatable': True,
                        },
                        {
                            'baseUrl': 'https://www.youtube.com/api/timedtext?v=dQw4w9WgXcQ&lang=en&kind=asr',
                            'name': {'simpleText': 'English (auto-generated)'},
                            'vssId': 'a.en',
                            'languageCode': 'en',
                            'kind': 'asr',
                            'isTranslatable': True,
                        },
                    ],
                    'translationLanguages': [
                        {'languageCode': 'en', 'languageName': {'simpleText': 'English'}},
                        {'languageCode': 'fr', 'languageName': {'simpleText': 'French'}},
                    ],
                },
            },
        }]

    seen_params = []

    def fake_initial_extract(self, *args, **kwargs):
        seen_params.append({
            'writesubtitles': self.get_param('writesubtitles'),
            'writeautomaticsub': self.get_param('writeautomaticsub'),
        })
        return ('', {}, {}, False, make_player_responses(), {})

    monkeypatch.setattr(YoutubeIE, '_initial_extract', fake_initial_extract)

    url = 'https://www.youtube.com/watch?v=dQw4w9WgXcQ'
    with YoutubeDL({'quiet': True, 'no_warnings': True, 'skip_download': True, 'noplaylist': True}) as baseline_ydl:
        baseline_info = baseline_ydl.sanitize_info(baseline_ydl.extract_info(url, download=False))
    baseline = engine._shape(baseline_info, subtitles=True)
    seen_params.clear()

    answer = json.loads(engine.extract(url, str(cache_dir), subtitles=True))

    assert seen_params == [{'writesubtitles': True, 'writeautomaticsub': None}]
    assert 'media' in answer, answer
    assert answer['media']['subtitles'] == baseline['subtitles']
    assert answer['media']['language'] == baseline['language']
    assert [f['format_id'] for f in answer['media']['formats']] == [f['format_id'] for f in baseline['formats']]
    assert [s['language'] for s in answer['media']['subtitles']] == ['en', 'en-orig', 'en']
    assert list(work_dir.iterdir()) == []
    assert list(cache_dir.rglob('*')) == []

# endregion

# endregion

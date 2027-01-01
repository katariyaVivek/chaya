"""Posts with pictures: what gallery-dl lists, and when the engine asks it instead of yt-dlp.

gallery-dl's lookup is replaced by a stand-in extractor, so nothing here touches the network.
"""
import json

import pytest
from gallery_dl import exception as gdl_exception
from gallery_dl.extractor.message import Message

from chaya_engine import extract as engine
from chaya_engine import posts


class FakeExtractor:
    """Yields the messages gallery-dl's real extractor would, for one post."""

    def __init__(self, category, files, meta=None):
        self.category = category
        self._files = files
        self._meta = meta or {}

    def __iter__(self):
        yield Message.Directory, '', dict(self._meta)
        for url, extra in self._files:
            yield Message.Url, url, {**self._meta, **extra}


CAROUSEL = FakeExtractor('instagram', [
    ('https://scontent.cdninstagram.com/one.jpg', {'extension': 'jpg', 'width': 1080, 'height': 1350}),
    ('https://scontent.cdninstagram.com/two.mp4', {'extension': 'mp4', 'width': 720, 'height': 1280,
                                                   '_http_headers': {'Referer': 'https://www.instagram.com/'}}),
    ('https://scontent.cdninstagram.com/three.webp', {'extension': 'webp'}),
], meta={'category': 'instagram', 'post_shortcode': 'Cabc123', 'username': 'someone',
         'description': 'Sunset at the lake\nsecond line #tags', 'post_url': 'https://www.instagram.com/p/Cabc123/'})


def test_every_item_of_a_post_is_listed_in_order(tmp_path):
    meta, items = posts.items_of('https://www.instagram.com/p/Cabc123/', str(tmp_path), find=lambda url: CAROUSEL)

    assert [item['url'].rsplit('/', 1)[1] for item in items] == ['one.jpg', 'two.mp4', 'three.webp']
    assert [item['kind'] for item in items] == ['image', 'video', 'image']
    assert items[0]['width'] == 1080 and items[0]['height'] == 1350
    assert items[1]['http_headers'] == {'Referer': 'https://www.instagram.com/'}
    assert meta['username'] == 'someone'


def test_a_post_is_described_by_its_caption_author_and_first_picture(tmp_path):
    meta, items = posts.items_of('https://www.instagram.com/p/Cabc123/', str(tmp_path), find=lambda url: CAROUSEL)

    described = posts.describe(meta, items)

    assert described['title'] == 'Sunset at the lake'
    assert described['uploader'] == 'someone'
    assert described['thumbnail'] == 'https://scontent.cdninstagram.com/one.jpg'
    assert described['id'] == 'Cabc123'
    assert described['extractor_key'] == 'Instagram'


def test_a_tweet_is_titled_by_its_text_not_a_picture_alt_text(tmp_path):
    tweet = FakeExtractor('twitter', [('https://pbs.twimg.com/media/a.jpg?name=orig', {
        'extension': 'jpg', 'description': 'alt text for the picture'})],
        meta={'category': 'twitter', 'tweet_id': 42, 'content': 'Look at this', 'author': {'name': 'handle'}})
    meta, items = posts.items_of('https://x.com/handle/status/42', str(tmp_path), find=lambda url: tweet)

    described = posts.describe(meta, items)

    assert described['title'] == 'Look at this'
    assert described['uploader'] == 'handle'
    assert described['id'] == '42'


def test_a_post_without_a_caption_is_named_after_its_author():
    assert posts.describe({'username': 'someone'}, [])['title'] == 'Post by someone'
    assert posts.describe({}, [])['title'] == 'Post'


def test_a_long_caption_is_cut_to_one_short_line():
    assert posts._caption({'description': 'x' * 200}) == 'x' * 79 + '…'
    assert posts._caption({'description': ''}) is None


def test_a_video_only_handed_to_yt_dlp_falls_back_to_its_plain_address(tmp_path):
    post = FakeExtractor('instagram', [
        ('ytdl:https://www.instagram.com/p/X/1.mp4', {'extension': 'mp4', '_fallback': ('https://cdn/x.mp4',)}),
        ('ytdl:https://www.instagram.com/p/X/2.mp4', {'extension': 'mp4'}),
    ])
    _, items = posts.items_of('https://www.instagram.com/p/X/', str(tmp_path), find=lambda url: post)

    assert [item['url'] for item in items] == ['https://cdn/x.mp4']


def test_other_sites_are_left_to_yt_dlp(tmp_path):
    assert posts.items_of('https://example.com/a', str(tmp_path), find=lambda url: None) is None
    other = FakeExtractor('reddit', [('https://i.redd.it/a.jpg', {'extension': 'jpg'})])
    assert posts.items_of('https://reddit.com/r/a', str(tmp_path), find=lambda url: other) is None


def test_the_sign_in_reaches_gallery_dl_and_its_cache_stays_in_the_app(tmp_path):
    from gallery_dl import config

    posts.items_of('https://example.com/a', str(tmp_path), cookie_file='/tmp/cookies.txt', find=lambda url: None)

    assert config.get(('extractor',), 'cookies') == '/tmp/cookies.txt'
    assert config.get(('cache',), 'file') == str(tmp_path / 'gallery-dl.sqlite3')
    assert config.get(('extractor', 'instagram'), 'videos') == 'merged'
    assert config.get(('extractor',), 'sleep-429') == 0
    assert config.get(('extractor', 'twitter'), 'ratelimit') == 'abort'


# region when the engine asks gallery-dl


class FailingYoutubeDL:
    """Stands in for yt-dlp failing the way it does on a post of photos."""

    message = 'There is no video in this post'

    def __init__(self, options):
        pass

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def add_info_extractor(self, ie):
        pass

    def extract_info(self, url, download):
        raise Exception(self.message)

    def sanitize_info(self, info):
        return info


@pytest.fixture
def ytdlp_fails(monkeypatch):
    # A class of its own per test, so a test that changes the message leaves the others alone.
    failing = type('Failing', (FailingYoutubeDL,), {})
    monkeypatch.setattr(engine, 'YoutubeDL', failing)
    return failing


def test_a_post_of_photos_that_yt_dlp_refuses_comes_back_as_items(tmp_path, monkeypatch, ytdlp_fails):
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: CAROUSEL)

    result = json.loads(engine.extract('https://www.instagram.com/p/Cabc123/', str(tmp_path)))

    media = result['media']
    assert len(media['items']) == 3
    assert media['formats'] == []
    assert media['title'] == 'Sunset at the lake'
    assert media['is_live'] is False


def test_when_gallery_dl_finds_nothing_yt_dlp_s_error_is_kept(tmp_path, monkeypatch, ytdlp_fails):
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: FakeExtractor('instagram', []))

    result = json.loads(engine.extract('https://www.instagram.com/p/gone/', str(tmp_path)))

    assert result['error']['kind'] == 'unavailable'


def test_gallery_dl_503_in_post_fallback_surfaces_as_network_error(tmp_path, monkeypatch, ytdlp_fails):
    class ServiceUnavailableExtractor:
        category = 'instagram'

        def __iter__(self):
            raise gdl_exception.HttpError('503 Service Unavailable')

    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: ServiceUnavailableExtractor())

    post, fallback_error = engine._post_or_none('https://www.instagram.com/p/Cabc123/', str(tmp_path), None)
    assert post is None
    assert fallback_error['error']['kind'] == 'network'

    result = json.loads(engine.extract('https://www.instagram.com/p/Cabc123/', str(tmp_path)))
    assert result['error']['kind'] == 'network'


def test_a_sign_in_wall_is_not_handed_to_gallery_dl(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'This content is only available for registered users who log in'
    asked = []
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: asked.append(url))

    result = json.loads(engine.extract('https://www.instagram.com/p/private/', str(tmp_path)))

    assert result['error']['kind'] == 'needs_login'
    assert asked == []


def test_youtube_never_asks_gallery_dl(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'Video unavailable'
    asked = []
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: asked.append(url))

    engine.extract('https://www.youtube.com/watch?v=x', str(tmp_path))

    assert asked == []


def test_a_carousel_yt_dlp_saw_as_videos_is_listed_whole(tmp_path, monkeypatch):
    class CarouselYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            return {'_type': 'playlist', 'entries': [{'id': 'v', 'title': 'clip', 'url': 'https://cdn/v.mp4'}]}

    monkeypatch.setattr(engine, 'YoutubeDL', CarouselYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: CAROUSEL)

    media = json.loads(engine.extract('https://www.instagram.com/p/Cabc123/', str(tmp_path)))['media']

    assert [item['kind'] for item in media['items']] == ['image', 'video', 'image']


# endregion


# region an Instagram post as yt-dlp read it without a sign-in

def _image(url, width, height):
    return {'url': url, 'width': width, 'height': height}


INSTAGRAM_CAROUSEL = {
    'code': 'DAbc123',
    'caption': {'text': 'Sunset at the pier\nsecond line'},
    'user': {'username': 'pier_photos'},
    'carousel_media': [
        {'image_versions2': {'candidates': [
            _image('https://scontent.cdninstagram.com/v/t51/1_n.jpg?stp=dst-jpg_s320x320', 320, 400),
            _image('https://scontent.cdninstagram.com/v/t51/1_n.jpg?stp=dst-jpg_e35', 1080, 1350),
        ]}},
        {'video_versions': [
            {'url': 'https://scontent.cdninstagram.com/o1/v/t16/clip_480.mp4', 'width': 480, 'height': 600},
            {'url': 'https://scontent.cdninstagram.com/o1/v/t16/clip_720.mp4', 'width': 720, 'height': 900},
        ], 'image_versions2': {'candidates': [_image('https://scontent.cdninstagram.com/cover.jpg', 720, 900)]}},
        {'image_versions2': {'candidates': [_image('https://scontent.cdninstagram.com/v/t51/3_n.webp', 1080, 1080)]}},
    ],
}


def test_an_instagram_carousel_gives_every_picture_and_video_in_order_at_full_size():
    meta, items = posts.instagram_post(INSTAGRAM_CAROUSEL)

    assert [(i['kind'], i['ext'], i['width']) for i in items] == [('image', 'jpg', 1080), ('video', 'mp4', 720),
                                                                 ('image', 'webp', 1080)]
    assert items[0]['url'].endswith('dst-jpg_e35')
    assert items[1]['url'].endswith('clip_720.mp4')
    described = posts.describe(meta, items)
    assert described['title'] == 'Sunset at the pier'
    assert described['uploader'] == 'pier_photos'
    assert described['id'] == 'DAbc123'
    assert described['webpage_url'] == 'https://www.instagram.com/p/DAbc123/'
    assert described['thumbnail'] == items[0]['url']
    assert described['extractor_key'] == 'Instagram'


def test_a_single_instagram_picture_is_one_item():
    _, items = posts.instagram_post({'code': 'X', 'image_versions2': {'candidates': [
        _image('https://scontent.cdninstagram.com/a.jpg', 640, 640)]}})

    assert [(i['kind'], i['url']) for i in items] == [('image', 'https://scontent.cdninstagram.com/a.jpg')]


def test_something_that_is_not_a_post_gives_nothing():
    assert posts.instagram_post(None) == ({}, [])

# endregion


# region a Pinterest pin


class FakePinExtractor(FakeExtractor):
    """gallery-dl's Pinterest extractor as far as the engine touches it: it turns each video of the pin into one
    file with `_extract_video`, as the real one does."""

    def __init__(self, files, meta=None, videos=()):
        super().__init__('pinterest', files, meta)
        self._videos = videos

    def _extract_video(self, video):
        return video['video_list']['V_HLSV4']

    def __iter__(self):
        yield Message.Directory, '', dict(self._meta)
        for url, extra in self._files:
            yield Message.Url, url, {**self._meta, **extra}
        for video in self._videos:
            chosen = self._extract_video(video)
            url, ext = chosen['url'], chosen['url'].rsplit('.', 1)[1]
            if ext == 'm3u8':
                # gallery-dl hands a stream to yt-dlp
                url, ext = 'ytdl:' + url, 'mp4'
            yield Message.Url, url, {**self._meta, 'extension': ext, 'width': chosen.get('width'),
                                     'height': chosen.get('height')}


PIN = {'category': 'pinterest', 'id': '1084663891475263837', 'title': '', 'grid_title': 'Kitchen gadgets',
       'description': 'A longer description', 'pinner': {'username': 'saver'},
       'native_creator': {'username': 'maker'}}

STORY_VIDEO = {'video_list': {
    'V_HLSV4': {'url': 'https://v1.pinimg.com/videos/hls/ab.m3u8', 'width': 720, 'height': 1280},
    'V_EXP4': {'url': 'https://v1.pinimg.com/videos/expMp4/ab_t4.mp4', 'width': 540, 'height': 960},
    'V_EXP7': {'url': 'https://v1.pinimg.com/videos/expMp4/ab_t7.mp4', 'width': 1080, 'height': 1920},
}}


def test_a_story_pin_gives_its_pictures_and_videos_but_not_its_text_or_music(tmp_path):
    story = FakePinExtractor([
        ('https://i.pinimg.com/originals/aa/bb/cc/page1.jpg', {'extension': 'jpg', 'width': 1000, 'height': 1500}),
        ('text:Step two: stir', {'extension': 'txt'}),
        ('https://v1.pinimg.com/audio/song.m4a', {'extension': 'm4a'}),
        ('https://i.pinimg.com/originals/aa/bb/cc/page3.gif', {'extension': 'gif'}),
    ], meta=PIN, videos=[STORY_VIDEO])

    _, items = posts.items_of('https://www.pinterest.com/pin/1084663891475263837/', str(tmp_path),
                              find=lambda url: story)

    assert [(item['kind'], item['ext']) for item in items] == [('image', 'jpg'), ('image', 'gif'), ('video', 'mp4')]


def test_a_pin_video_is_its_largest_plain_mp4_not_the_stream(tmp_path):
    pin = FakePinExtractor([], meta=PIN, videos=[STORY_VIDEO])

    _, items = posts.items_of('https://www.pinterest.com/pin/1/', str(tmp_path), find=lambda url: pin)

    assert [item['url'] for item in items] == ['https://v1.pinimg.com/videos/expMp4/ab_t7.mp4']
    assert items[0]['width'] == 1080


def test_a_pin_video_without_an_mp4_keeps_gallery_dls_choice(tmp_path):
    hls_only = {'video_list': {'V_HLSV4': {'url': 'https://v1.pinimg.com/videos/hls/ab.m3u8'}}}
    pin = FakePinExtractor([], meta=PIN, videos=[hls_only])

    chosen = pin._extract_video(hls_only)
    posts.items_of('https://www.pinterest.com/pin/1/', str(tmp_path), find=lambda url: pin)

    assert pin._extract_video(hls_only) == chosen


def test_a_pin_is_described_by_its_title_and_maker(tmp_path):
    pin = FakePinExtractor([('https://i.pinimg.com/originals/a.jpg', {'extension': 'jpg'})], meta=PIN)
    meta, items = posts.items_of('https://www.pinterest.com/pin/1084663891475263837/', str(tmp_path),
                                 find=lambda url: pin)

    described = posts.describe(meta, items)

    assert described['title'] == 'Kitchen gadgets'
    assert described['uploader'] == 'maker'
    assert described['id'] == '1084663891475263837'
    assert described['webpage_url'] == 'https://www.pinterest.com/pin/1084663891475263837/'
    assert described['extractor_key'] == 'Pinterest'
    assert described['thumbnail'] == 'https://i.pinimg.com/originals/a.jpg'


def test_a_pin_without_a_title_is_named_by_its_description():
    assert posts.describe({**PIN, 'grid_title': ''}, [])['title'] == 'A longer description'


class FakeShortLink:
    """gallery-dl's pin.it extractor: it only names the address the short link leads to."""
    category = 'pinterest'

    def __init__(self, target):
        self.target = target

    def __iter__(self):
        yield Message.Queue, self.target, {}


def test_a_pin_it_short_link_is_followed_to_its_pin(tmp_path):
    pin = FakePinExtractor([('https://i.pinimg.com/originals/a.jpg', {'extension': 'jpg'})], meta=PIN)
    found = {'https://pin.it/abc': FakeShortLink('https://www.pinterest.com/pin/1084663891475263837/'),
             'https://www.pinterest.com/pin/1084663891475263837/': pin}

    _, items = posts.items_of('https://pin.it/abc', str(tmp_path), find=found.get)

    assert [item['url'] for item in items] == ['https://i.pinimg.com/originals/a.jpg']


def test_a_short_link_to_a_whole_board_is_not_a_post(tmp_path):
    asked = []
    links = {'https://pin.it/board': FakeShortLink('https://www.pinterest.com/someone/recipes/')}

    def find(url):
        asked.append(url)
        return links.get(url)

    assert posts.items_of('https://pin.it/board', str(tmp_path), find=find) == ({}, [])
    assert asked == ['https://pin.it/board']


def test_gallery_dls_own_pinterest_extractor_lists_a_story_pin_the_way_the_engine_expects(tmp_path):
    """The real extractor at the pinned version, with only its request to Pinterest stood in for."""
    from gallery_dl import extractor as gdl_extractor

    def image(name):
        return {'type': 'story_pin_image_block', 'image_signature': name,
                'image': {'images': {'originals': {'url': f'https://i.pinimg.com/originals/{name}.jpg',
                                                   'width': 1000, 'height': 1500}}}}

    story_pin = {
        **{k: v for k, v in PIN.items() if k != 'category'},
        'story_pin_data': {'id': 's', 'pages': [
            {'id': 'p1', 'blocks': [image('one')]},
            {'id': 'p2', 'blocks': [{'type': 'story_pin_video_block', 'video': {'id': 'v', **STORY_VIDEO}}]},
            {'id': 'p3', 'blocks': [{'type': 'story_pin_paragraph_block', 'text': 'Step three', 'id': 't'}]},
            {'id': 'p4', 'blocks': [image('four'), {'type': 'story_pin_music_block',
                                                    'audio': {'id': 'm', 'audio_url': 'https://v1.pinimg.com/a.m4a'}}]},
        ]},
    }

    def find(url):
        found = gdl_extractor.find(url)
        found.initialize()
        found.api.pin = lambda pin_id: story_pin
        return found

    meta, items = posts.items_of('https://www.pinterest.com/pin/1084663891475263837/', str(tmp_path), find=find)

    assert [item['url'].rsplit('/', 1)[1] for item in items] == ['one.jpg', 'ab_t7.mp4', 'four.jpg']
    assert [item['kind'] for item in items] == ['image', 'video', 'image']
    described = posts.describe(meta, items)
    assert described['title'] == 'Kitchen gadgets'
    assert described['id'] == '1084663891475263837'
    assert described['webpage_url'] == 'https://www.pinterest.com/pin/1084663891475263837/'
    assert described['extractor_key'] == 'Pinterest'


@pytest.mark.parametrize('url', [
    'https://www.pinterest.com/pin/1/', 'https://pinterest.co.uk/pin/1/', 'https://de.pinterest.com/pin/1/',
    'https://www.pinterest.com.au/pin/1/', 'https://pin.it/abc',
])
def test_pinterest_addresses_are_recognised(url):
    assert engine._is_pinterest(url)
    assert engine._is_post_site(url)


@pytest.mark.parametrize('url', ['https://notpinterest.com/pin/1/', 'https://pinterest.com.evil.example/pin/1/',
                                 'https://pin.it.example/abc'])
def test_lookalikes_are_not_pinterest(url):
    assert not engine._is_pinterest(url)


def test_a_pin_of_a_picture_that_yt_dlp_refuses_comes_back_as_items(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = ('ERROR: [Pinterest] 1: No video formats found!; please report this issue on '
                           'https://github.com/yt-dlp/yt-dlp/issues?q= , filling out the appropriate issue template. '
                           'Confirm you are on the latest version using  yt-dlp -U')
    pin = FakePinExtractor([('https://i.pinimg.com/originals/a.jpg', {'extension': 'jpg'})], meta=PIN)
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: pin)

    media = json.loads(engine.extract('https://www.pinterest.com/pin/1/', str(tmp_path)))['media']

    assert [item['url'] for item in media['items']] == ['https://i.pinimg.com/originals/a.jpg']
    assert media['title'] == 'Kitchen gadgets'


def test_a_short_link_yt_dlp_does_not_know_goes_to_gallery_dl(tmp_path, monkeypatch):
    pin_url = 'https://www.pinterest.com/pin/1084663891475263837/'
    seen = []

    class PicturePinYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            seen.append(url)
            raise Exception('ERROR: [Pinterest] 1084663891475263837: No video formats found!')

    pin = FakePinExtractor([('https://i.pinimg.com/originals/a.jpg', {'extension': 'jpg'})], meta=PIN)
    links = {'https://pin.it/abc': FakeShortLink(pin_url), pin_url: pin}
    monkeypatch.setattr(engine, 'YoutubeDL', PicturePinYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)

    media = json.loads(engine.extract('https://pin.it/abc', str(tmp_path)))['media']

    assert seen == [pin_url]
    assert [item['url'] for item in media['items']] == ['https://i.pinimg.com/originals/a.jpg']


def _found_by_yt_dlp(monkeypatch, info):
    class Found(FailingYoutubeDL):
        def extract_info(self, url, download):
            return info

    monkeypatch.setattr(engine, 'YoutubeDL', Found)


PIN_VIDEO = {'id': '1', 'title': 'Origami', 'extractor_key': 'Pinterest',
             'formats': [{'format_id': 'V_720P', 'url': 'https://v1.pinimg.com/videos/mc/720p/a.mp4'}]}


def test_a_video_pin_keeps_the_quality_choice(tmp_path, monkeypatch):
    _found_by_yt_dlp(monkeypatch, PIN_VIDEO)
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: FakePinExtractor([], meta=PIN, videos=[STORY_VIDEO]))

    media = json.loads(engine.extract('https://www.pinterest.com/pin/1/', str(tmp_path)))['media']

    assert 'items' not in media
    assert media['formats'][0]['format_id'] == 'V_720P'


def test_a_story_pin_yt_dlp_saw_as_one_video_is_listed_whole(tmp_path, monkeypatch):
    _found_by_yt_dlp(monkeypatch, PIN_VIDEO)
    story = FakePinExtractor([('https://i.pinimg.com/originals/page1.jpg', {'extension': 'jpg'})], meta=PIN,
                             videos=[STORY_VIDEO])
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: story)

    media = json.loads(engine.extract('https://www.pinterest.com/pin/1/', str(tmp_path)))['media']

    assert [item['kind'] for item in media['items']] == ['image', 'video']


def test_a_pin_showing_a_video_from_elsewhere_is_that_video(tmp_path, monkeypatch):
    _found_by_yt_dlp(monkeypatch, {**PIN_VIDEO, 'extractor_key': 'Vimeo'})
    asked = []
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: asked.append(url))

    media = json.loads(engine.extract('https://www.pinterest.com/pin/1/', str(tmp_path)))['media']

    assert media['extractor_key'] == 'Vimeo'
    assert asked == []


@pytest.mark.parametrize('target', [
    'https://www.pinterest.com/pin/1084663891475263837/',
    'https://pinterest.co.uk/pin/1084663891475263837/',
    'https://de.pinterest.com/pin/1084663891475263837/',
    'https://www.pinterest.com.au/pin/1084663891475263837/',
])
def test_resolve_pin_returns_verified_pinterest_pin_url(tmp_path, target):
    links = {'https://pin.it/abc': FakeShortLink(target)}
    assert posts.resolve_pin('https://pin.it/abc', str(tmp_path), find=links.get) == target


@pytest.mark.parametrize('target', [
    'https://www.pinterest.com/someone/recipes/',
    'https://www.pinterest.com/someone/',
    'https://www.pinterest.com/search/pins/?q=origami',
    'https://pin.it/pin/1084663891475263837/',
    'https://evil.example/pin/1084663891475263837/',
    'https://pinterest.com.evil.example/pin/1084663891475263837/',
    'ftp://www.pinterest.com/pin/1084663891475263837/',
])
def test_resolve_pin_rejects_non_pin_and_external_targets(tmp_path, target):
    links = {'https://pin.it/bad': FakeShortLink(target)}
    assert posts.resolve_pin('https://pin.it/bad', str(tmp_path), find=links.get) is None
    assert posts.items_of('https://pin.it/bad', str(tmp_path), find=links.get) == ({}, [])


def test_a_pin_it_video_pin_keeps_yt_dlp_quality_choices(tmp_path, monkeypatch):
    pin_url = 'https://www.pinterest.com/pin/1084663891475263837/'
    seen = []

    class PinOnlyYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            seen.append(url)
            if url != pin_url:
                raise Exception(f'Unsupported URL: {url}')
            return PIN_VIDEO

    links = {
        'https://pin.it/vid': FakeShortLink(pin_url),
        pin_url: FakePinExtractor([], meta=PIN, videos=[STORY_VIDEO]),
    }
    monkeypatch.setattr(engine, 'YoutubeDL', PinOnlyYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)

    media = json.loads(engine.extract('https://pin.it/vid', str(tmp_path)))['media']

    assert seen == [pin_url]
    assert 'items' not in media
    assert media['formats'][0]['format_id'] == 'V_720P'


@pytest.mark.parametrize('extractor_key', ['Vimeo', 'Youtube'])
def test_a_pin_it_external_video_pin_returns_the_external_extractor_result(tmp_path, monkeypatch, extractor_key):
    pin_url = 'https://www.pinterest.com/pin/1084663891475263837/'
    seen_ytdlp = []
    asked_gdl = []

    class ExternalYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            seen_ytdlp.append(url)
            if url != pin_url:
                raise Exception(f'Unsupported URL: {url}')
            return {**PIN_VIDEO, 'extractor_key': extractor_key}

    def fake_find(url):
        asked_gdl.append(url)
        return FakeShortLink(pin_url) if url == 'https://pin.it/ext' else None

    monkeypatch.setattr(engine, 'YoutubeDL', ExternalYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', fake_find)

    media = json.loads(engine.extract('https://pin.it/ext', str(tmp_path)))['media']

    assert seen_ytdlp == [pin_url]
    assert asked_gdl == ['https://pin.it/ext']
    assert media['extractor_key'] == extractor_key
    assert 'items' not in media


def test_a_pin_it_story_pin_returns_all_items(tmp_path, monkeypatch):
    pin_url = 'https://www.pinterest.com/pin/1084663891475263837/'
    seen = []

    class StoryYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            seen.append(url)
            if url != pin_url:
                raise Exception(f'Unsupported URL: {url}')
            return PIN_VIDEO

    story = FakePinExtractor([('https://i.pinimg.com/originals/page1.jpg', {'extension': 'jpg'})], meta=PIN,
                             videos=[STORY_VIDEO])
    links = {'https://pin.it/story': FakeShortLink(pin_url), pin_url: story}
    monkeypatch.setattr(engine, 'YoutubeDL', StoryYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)

    media = json.loads(engine.extract('https://pin.it/story', str(tmp_path)))['media']

    assert seen == [pin_url]
    assert [item['kind'] for item in media['items']] == ['image', 'video']


@pytest.mark.parametrize('target', [
    'https://www.pinterest.com/someone/recipes/',
    'https://www.pinterest.com/someone/',
    'https://www.pinterest.com/search/pins/?q=origami',
    'https://pin.it/pin/1084663891475263837/',
    'https://evil.example/pin/1084663891475263837/',
])
def test_a_pin_it_redirect_to_unsupported_target_fails_fast_without_following(tmp_path, monkeypatch, target):
    asked_gdl = []

    class ForbiddenYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            pytest.fail(f'yt-dlp should not run for unsupported pin.it target: {url}')

    def fake_find(url):
        asked_gdl.append(url)
        return FakeShortLink(target) if url == 'https://pin.it/bad' else pytest.fail(f'unexpected second lookup: {url}')

    monkeypatch.setattr(engine, 'YoutubeDL', ForbiddenYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', fake_find)

    result = json.loads(engine.extract('https://pin.it/bad', str(tmp_path)))

    assert result['error']['kind'] == 'unsupported'
    assert asked_gdl == ['https://pin.it/bad']


def test_a_pin_it_resolution_network_error_is_classified_not_masked_as_unsupported(tmp_path, monkeypatch):
    class FailingShortLink:
        category = 'pinterest'

        def __iter__(self):
            raise RuntimeError('The read operation timed out')

    class ForbiddenYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            pytest.fail(f'yt-dlp should not run after pin.it resolution failure: {url}')

    monkeypatch.setattr(engine, 'YoutubeDL', ForbiddenYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: FailingShortLink())

    result = json.loads(engine.extract('https://pin.it/timeout', str(tmp_path)))

    assert result['error']['kind'] == 'network'


def test_a_dead_pin_it_short_link_is_classified_as_unavailable(tmp_path, monkeypatch):
    class MissingShortLink:
        category = 'pinterest'

        def __iter__(self):
            raise gdl_exception.NotFoundError('pin')

    class ForbiddenYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            pytest.fail(f'yt-dlp should not run after dead pin.it resolution failure: {url}')

    monkeypatch.setattr(engine, 'YoutubeDL', ForbiddenYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: MissingShortLink())

    result = json.loads(engine.extract('https://pin.it/deadpin', str(tmp_path)))

    assert result['error']['kind'] == 'unavailable'


@pytest.mark.parametrize('url', [
    'https://m.instagram.com/p/Cabc123/',
    'https://m.instagram.com/reel/Creel123/',
    'https://m.instagram.com/some.one_1/p/Cabc123/',
])
def test_posts_items_of_resolves_pinned_gallery_dl_extractor_for_mobile_instagram(tmp_path, url):
    from gallery_dl import extractor as gdl_extractor

    seen = []

    def find(candidate):
        seen.append(candidate)
        found = gdl_extractor.find(candidate)
        assert found is not None and found.category == 'instagram'
        return CAROUSEL

    _, items = posts.items_of(url, str(tmp_path), find=find)

    assert seen == [engine.canonicalize_url(url)]
    assert [item['kind'] for item in items] == ['image', 'video', 'image']


def test_extract_passes_canonical_url_to_gallery_dl_fallback_for_mobile_instagram(tmp_path, monkeypatch):
    from yt_dlp import YoutubeDL

    def fail_extract_info(self, url, download=True, **kwargs):
        raise RuntimeError('ERROR: [Instagram] Cabc123: There is no video in this post')

    asked = []

    def fake_find(url):
        asked.append(url)
        return CAROUSEL

    monkeypatch.setattr(YoutubeDL, 'extract_info', fail_extract_info)
    monkeypatch.setattr(posts.gdl_extractor, 'find', fake_find)

    media = json.loads(engine.extract('https://m.instagram.com/p/Cabc123/', str(tmp_path)))['media']

    assert asked == ['https://www.instagram.com/p/Cabc123/']
    assert [item['kind'] for item in media['items']] == ['image', 'video', 'image']


# region Instagram share link resolution


class FakeInstagramShareExtractor:
    """Stands in for gallery-dl's InstagramPostExtractor for offline redirect tests."""
    category = 'instagram'

    def __init__(self, redirects):
        self._redirects = redirects
        self.initialized = False
        self.calls = []

    def initialize(self):
        self.initialized = True

    def request_location(self, url, headers=None):
        self.calls.append((url, headers))
        result = self._redirects.get(url, '')
        if isinstance(result, Exception):
            raise result
        return result


@pytest.mark.parametrize('share_url, location, expected', [
    ('https://www.instagram.com/share/BA123abc/',
     'https://www.instagram.com/reel/Creel123/',
     'https://www.instagram.com/reel/Creel123/'),
    ('https://www.instagram.com/share/p/BA123abc/',
     '/p/Cabc123/?igsh=xyz',
     'https://www.instagram.com/p/Cabc123/?igsh=xyz'),
    ('https://m.instagram.com/share/reel/BA123abc/',
     'https://m.instagram.com/some.one_1/reel/Creel123/',
     'https://www.instagram.com/some.one_1/reel/Creel123/'),
    ('https://instagram.com/share/tv/BA123abc/',
     'https://instagram.com/tv/Ctv123/',
     'https://instagram.com/tv/Ctv123/'),
    ('https://www.instagram.com/share/BA123abc/',
     'https://www.instagram.com/stories/some.one_1/1234567890/',
     'https://www.instagram.com/stories/some.one_1/1234567890/'),
])
def test_resolve_instagram_share_returns_verified_canonical_media_url(tmp_path, share_url, location, expected):
    canonical_input = engine.canonicalize_url(share_url)
    fake = FakeInstagramShareExtractor({canonical_input: location})

    resolved = posts.resolve_instagram_share(share_url, str(tmp_path), find=lambda url: fake)

    assert resolved == expected
    assert fake.initialized is True
    assert fake.calls == [(canonical_input, posts._INSTAGRAM_SHARE_HEADERS)]


def test_resolve_instagram_share_follows_up_to_three_share_redirects(tmp_path):
    hop1 = 'https://www.instagram.com/share/BA123abc/'
    hop2 = 'https://www.instagram.com/share/reel/BA123abc/'
    hop3 = 'https://www.instagram.com/share/reels/BA123abc/'
    target = 'https://www.instagram.com/reel/Creel123/'
    fake = FakeInstagramShareExtractor({hop1: hop2, hop2: hop3, hop3: target})

    assert posts.resolve_instagram_share(hop1, str(tmp_path), find=lambda url: fake) == target
    assert [url for url, _ in fake.calls] == [hop1, hop2, hop3]


def test_resolve_instagram_share_stops_after_three_hops(tmp_path):
    hop1 = 'https://www.instagram.com/share/hop1/'
    hop2 = 'https://www.instagram.com/share/hop2/'
    hop3 = 'https://www.instagram.com/share/hop3/'
    hop4 = 'https://www.instagram.com/share/hop4/'
    fake = FakeInstagramShareExtractor({
        hop1: hop2,
        hop2: hop3,
        hop3: hop4,
        hop4: 'https://www.instagram.com/reel/Creel123/',
    })

    assert posts.resolve_instagram_share(hop1, str(tmp_path), find=lambda url: fake) is None
    assert [url for url, _ in fake.calls] == [hop1, hop2, hop3]


@pytest.mark.parametrize('login_location', [
    'https://www.instagram.com/accounts/login/?next=%2Freel%2FCreel123%2F',
    '/accounts/login/',
    'https://www.instagram.com/challenge/',
    '/challenge/action/123/',
])
def test_resolve_instagram_share_raises_auth_required_on_login_or_challenge_redirect(tmp_path, login_location):
    from gallery_dl import exception as gdl_exception

    share_url = 'https://www.instagram.com/share/BA123abc/'
    fake = FakeInstagramShareExtractor({share_url: login_location})

    with pytest.raises(gdl_exception.AuthRequired):
        posts.resolve_instagram_share(share_url, str(tmp_path), find=lambda url: fake)


@pytest.mark.parametrize('bad_location', [
    '',
    'https://www.instagram.com/someone/',
    'https://www.instagram.com/explore/',
    'https://www.instagram.com/reels/audio/123456/',
    'https://evil.example/reel/Creel123/',
    'https://instagram.com.evil.example/reel/Creel123/',
    '//evil.example/p/Cabc123/',
    'ftp://www.instagram.com/p/Cabc123/',
])
def test_resolve_instagram_share_rejects_non_media_and_external_targets(tmp_path, bad_location):
    share_url = 'https://www.instagram.com/share/BA123abc/'
    fake = FakeInstagramShareExtractor({share_url: bad_location})

    assert posts.resolve_instagram_share(share_url, str(tmp_path), find=lambda url: fake) is None


@pytest.mark.parametrize('bad_share_url', [
    'https://www.instagram.com/share/',
    'https://www.instagram.com/share/reel/',
    'https://www.instagram.com/share/p/',
    'https://www.instagram.com/share/unknown/BA123abc/',
    'https://instagram.com.evil.example/share/BA123abc/',
])
def test_resolve_instagram_share_rejects_invalid_share_urls_without_lookup(tmp_path, bad_share_url):
    asked = []
    assert posts.resolve_instagram_share(bad_share_url, str(tmp_path), find=lambda url: asked.append(url)) is None
    assert asked == []


def test_resolve_instagram_share_works_with_pinned_gallery_dl_extractor(tmp_path):
    from gallery_dl import extractor as gdl_extractor

    share_url = 'https://www.instagram.com/share/BA123abc/'
    seen_headers = []

    def find(url):
        found = gdl_extractor.find(url)
        assert found is not None and found.category == 'instagram'

        def fake_request_location(target, headers=None, **kwargs):
            seen_headers.append((target, headers))
            return 'https://www.instagram.com/reel/Creel123/'

        found.request_location = fake_request_location
        return found

    resolved = posts.resolve_instagram_share(share_url, str(tmp_path), find=find)

    assert resolved == 'https://www.instagram.com/reel/Creel123/'
    assert seen_headers == [(share_url, posts._INSTAGRAM_SHARE_HEADERS)]

# endregion


# region t.co short links


class FakeTcoShortLink:
    """gallery-dl's t.co extractor: yields Message.Queue with the resolved target URL."""
    category = 'tco'

    def __init__(self, target):
        self.target = target

    def __iter__(self):
        yield Message.Queue, self.target, {}


TWEET_PHOTOS = FakeExtractor('twitter', [
    ('https://pbs.twimg.com/media/a.jpg?name=orig', {'extension': 'jpg', 'width': 1200, 'height': 900}),
    ('https://pbs.twimg.com/media/b.jpg?name=orig', {'extension': 'jpg', 'width': 1200, 'height': 900}),
], meta={'category': 'twitter', 'tweet_id': 42, 'content': 'Photos from the trip', 'author': {'name': 'traveler'}})

TWEET_CAROUSEL = FakeExtractor('twitter', [
    ('https://pbs.twimg.com/media/a.jpg?name=orig', {'extension': 'jpg', 'width': 1200, 'height': 900}),
    ('https://video.twimg.com/ext_tw_video/42/pu/vid/720x1280/clip.mp4', {'extension': 'mp4', 'width': 720,
                                                                         'height': 1280}),
], meta={'category': 'twitter', 'tweet_id': 42, 'content': 'Mixed tweet', 'author': {'name': 'traveler'}})


@pytest.mark.parametrize('url', [
    'https://t.co/abc1234567',
    'http://t.co/abc1234567',
    'https://T.CO/abc1234567',
])
def test_tco_host_is_recognised_as_post_site(url):
    assert engine._is_post_site(url)


@pytest.mark.parametrize('url', [
    'https://sub.t.co/abc1234567',
    'https://t.co.example/abc1234567',
    'https://not.co/abc1234567',
    'https://myt.co/abc1234567',
])
def test_tco_subdomains_and_lookalikes_are_not_post_sites(url):
    assert not engine._is_post_site(url)


@pytest.mark.parametrize('target', [
    'https://x.com/traveler/status/42',
    'https://twitter.com/traveler/status/42',
    'https://mobile.x.com/traveler/status/42?s=20',
    'https://mobile.twitter.com/i/web/status/42',
])
def test_tco_short_link_to_x_status_is_followed(tmp_path, target):
    found = {'https://t.co/abc1234567': FakeTcoShortLink(target), target: TWEET_PHOTOS}

    meta, items = posts.items_of('https://t.co/abc1234567', str(tmp_path), find=found.get)

    assert [item['url'] for item in items] == [
        'https://pbs.twimg.com/media/a.jpg?name=orig',
        'https://pbs.twimg.com/media/b.jpg?name=orig',
    ]
    assert posts.describe(meta, items)['extractor_key'] == 'Twitter'


@pytest.mark.parametrize('target', [
    'https://x.com/traveler',
    'https://twitter.com/traveler/likes',
    'https://example.com/article',
    'https://example.com/user/status/42',
    'https://x.com.evil.example/traveler/status/42',
    'https://notx.com/traveler/status/42',
    'https://www.pinterest.com/pin/1084663891475263837/',
    'https://t.co/chained123',
    'https://t.co/user/status/42',
    'ftp://x.com/traveler/status/42',
])
def test_tco_short_link_to_non_x_status_is_ignored_without_following(tmp_path, target):
    asked = []
    links = {'https://t.co/bad': FakeTcoShortLink(target)}

    def find(url):
        asked.append(url)
        return links.get(url)

    assert posts.items_of('https://t.co/bad', str(tmp_path), find=find) == ({}, [])
    assert asked == ['https://t.co/bad']


def test_tco_extractor_is_rejected_when_no_hops_remain():
    assert posts._list('https://t.co/abc1234567', lambda url: FakeTcoShortLink('https://x.com/u/status/42'), hops=0) is None


def test_tco_works_with_pinned_gallery_dl_extractor(tmp_path):
    from gallery_dl import extractor as gdl_extractor

    target = 'https://x.com/traveler/status/42'
    seen = []

    def find(url):
        seen.append(url)
        if url == 'https://t.co/abc1234567':
            found = gdl_extractor.find(url)
            assert found is not None and found.category == 'tco'
            found.request_location = lambda target_url, **kwargs: target
            return found
        if url == target:
            return TWEET_PHOTOS
        return None

    _, items = posts.items_of('https://t.co/abc1234567', str(tmp_path), find=find)

    assert seen == ['https://t.co/abc1234567', target]
    assert len(items) == 2


def test_photo_only_tco_tweet_falls_back_to_gallery_dl(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'ERROR: [twitter] 42: No video could be found in this tweet'
    target = 'https://x.com/traveler/status/42'
    links = {'https://t.co/photo1': FakeTcoShortLink(target), target: TWEET_PHOTOS}
    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)

    media = json.loads(engine.extract('https://t.co/photo1', str(tmp_path)))['media']

    assert [item['kind'] for item in media['items']] == ['image', 'image']
    assert media['formats'] == []
    assert media['title'] == 'Photos from the trip'
    assert media['extractor_key'] == 'Twitter'


def test_carousel_tco_tweet_falls_back_to_gallery_dl(tmp_path, monkeypatch):
    class TweetCarouselYoutubeDL(FailingYoutubeDL):
        def extract_info(self, url, download):
            return {'_type': 'playlist', 'entries': [{'id': '42', 'title': 'Mixed tweet', 'url': 'https://cdn/v.mp4'}]}

    target = 'https://x.com/traveler/status/42'
    links = {'https://t.co/mix1': FakeTcoShortLink(target), target: TWEET_CAROUSEL}
    monkeypatch.setattr(engine, 'YoutubeDL', TweetCarouselYoutubeDL)
    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)

    media = json.loads(engine.extract('https://t.co/mix1', str(tmp_path)))['media']

    assert [item['kind'] for item in media['items']] == ['image', 'video']
    assert media['formats'] == []


def test_single_video_tco_tweet_keeps_yt_dlp_formats_without_calling_gallery_dl(tmp_path, monkeypatch):
    tweet_video = {
        'id': '42',
        'title': 'Clip',
        'extractor_key': 'Twitter',
        'formats': [{'format_id': 'http-720', 'url': 'https://video.twimg.com/clip.mp4'}],
    }
    _found_by_yt_dlp(monkeypatch, tweet_video)
    asked = []
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: asked.append(url))

    media = json.loads(engine.extract('https://t.co/vid1', str(tmp_path)))['media']

    assert 'items' not in media
    assert media['formats'][0]['format_id'] == 'http-720'
    assert asked == []


def test_non_x_tco_failure_preserves_yt_dlp_error(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found'
    asked = []
    links = {'https://t.co/ext1': FakeTcoShortLink('https://example.com/missing')}

    def fake_find(url):
        asked.append(url)
        return links.get(url)

    monkeypatch.setattr(posts.gdl_extractor, 'find', fake_find)

    result = json.loads(engine.extract('https://t.co/ext1', str(tmp_path)))

    assert result['error']['kind'] == 'unavailable'
    assert 'HTTP Error 404' in result['error']['detail']
    assert asked == ['https://t.co/ext1']


def test_tco_sign_in_wall_skips_gallery_dl(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'ERROR: [twitter] 42: NSFW tweet requires authentication; use --cookies to log in'
    asked = []
    monkeypatch.setattr(posts.gdl_extractor, 'find', lambda url: asked.append(url))

    result = json.loads(engine.extract('https://t.co/nsfw1', str(tmp_path)))

    assert result['error']['kind'] == 'needs_login'
    assert asked == []


# region extractor category propagation


def test_gallery_dls_own_pinterest_pin_extractor_populates_category_and_metadata(tmp_path, monkeypatch, ytdlp_fails):
    """Real PinterestPinExtractor yields kwdicts without 'category'; _list must populate it."""
    from gallery_dl import extractor as gdl_extractor

    pin_url = 'https://www.pinterest.com/pin/1084663891475263837/'
    ytdlp_fails.message = 'ERROR: [Pinterest] 1084663891475263837: No video formats found!'

    def saved_pin_payload():
        return {
            'id': '1084663891475263837',
            'title': 'Sourdough bread recipe',
            'grid_title': 'Sourdough',
            'description': '',
            'pinner': {'username': 'chef'},
            'images': {
                'orig': {
                    'url': 'https://i.pinimg.com/originals/aa/bb/cc/bread.jpg',
                    'width': 1200,
                    'height': 1600,
                },
            },
        }

    real_find = gdl_extractor.find

    def find(url):
        found = real_find(url)
        found.initialize()
        found.api.pin = lambda pin_id: saved_pin_payload()
        return found

    meta, items = posts.items_of(pin_url, str(tmp_path), find=find)
    described = posts.describe(meta, items)

    assert meta['category'] == 'pinterest'
    assert described['title'] == 'Sourdough bread recipe'
    assert described['id'] == '1084663891475263837'
    assert described['webpage_url'] == pin_url
    assert described['extractor_key'] == 'Pinterest'
    assert described['uploader'] == 'chef'

    monkeypatch.setattr(posts.gdl_extractor, 'find', find)
    media = json.loads(engine.extract(pin_url, str(tmp_path)))['media']
    assert media['title'] == 'Sourdough bread recipe'
    assert media['id'] == '1084663891475263837'
    assert media['webpage_url'] == pin_url
    assert media['extractor_key'] == 'Pinterest'


def test_gallery_dls_own_twitter_tweet_extractor_populates_category_and_extractor_key(
    tmp_path, monkeypatch, ytdlp_fails
):
    """Real TwitterTweetExtractor yields kwdicts without 'category'; _list must populate it."""
    from gallery_dl import extractor as gdl_extractor

    tweet_url = 'https://x.com/traveler/status/1800000000000000042'
    ytdlp_fails.message = 'ERROR: [twitter] 1800000000000000042: No video could be found in this tweet'

    def saved_tweet_payload():
        return {
            'rest_id': '1800000000000000042',
            'core': {
                'user_results': {
                    'result': {
                        'rest_id': '99',
                        'screen_name': 'traveler',
                        'name': 'Traveler',
                        'created_at': 'Mon Jan 01 00:00:00 +0000 2020',
                        'description': '',
                    },
                },
            },
            'legacy': {
                'id_str': '1800000000000000042',
                'created_at': 'Mon Jan 01 00:00:00 +0000 2024',
                'full_text': 'Views from the summit https://t.co/abc123',
                'lang': 'en',
                'entities': {'urls': []},
            },
            'media_entities2': [
                {
                    'type': 'photo',
                    'media_url_https': 'https://pbs.twimg.com/media/summit.jpg',
                    'original_info': {'width': 1200, 'height': 900},
                },
            ],
        }

    real_find = gdl_extractor.find

    def find(url):
        found = real_find(url)
        found.initialize()
        found.api.tweet_result_by_rest_id = lambda tweet_id: saved_tweet_payload()
        return found

    meta, items = posts.items_of(tweet_url, str(tmp_path), find=find)
    described = posts.describe(meta, items)

    assert meta['category'] == 'twitter'
    assert len(items) == 1
    assert described['title'] == 'Views from the summit'
    assert described['id'] == '1800000000000000042'
    assert described['uploader'] == 'traveler'
    assert described['extractor_key'] == 'Twitter'

    monkeypatch.setattr(posts.gdl_extractor, 'find', find)
    media = json.loads(engine.extract(tweet_url, str(tmp_path)))['media']
    assert media['title'] == 'Views from the summit'
    assert media['id'] == '1800000000000000042'
    assert media['extractor_key'] == 'Twitter'


@pytest.mark.parametrize('initial_meta', [
    {'post_shortcode': 'Cabc123', 'username': 'someone', 'description': 'Lake'},
    {'category': '', 'post_shortcode': 'Cabc123', 'username': 'someone', 'description': 'Lake'},
])
def test_posts_list_populates_missing_or_empty_category_without_mutating_extractor_meta(tmp_path, initial_meta):
    yielded_meta = dict(initial_meta, extension='jpg')

    class SharedMetaExtractor:
        category = 'instagram'

        def __iter__(self):
            yield Message.Url, 'https://scontent.cdninstagram.com/one.jpg', yielded_meta

    meta, items = posts.items_of(
        'https://www.instagram.com/p/Cabc123/', str(tmp_path), find=lambda url: SharedMetaExtractor()
    )

    assert len(items) == 1
    assert meta['category'] == 'instagram'
    assert posts.describe(meta, items)['extractor_key'] == 'Instagram'
    assert yielded_meta.get('category') == initial_meta.get('category')


def test_posts_list_keeps_empty_meta_when_no_items_are_collected(tmp_path):
    empty = FakeExtractor('pinterest', [('text:Only a note', {'extension': 'txt'})], meta={'id': '1'})

    assert posts.items_of('https://www.pinterest.com/pin/1/', str(tmp_path), find=lambda url: empty) == ({}, [])


def test_tco_short_link_hop_populates_category_from_final_twitter_extractor(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'ERROR: [twitter] 42: No video could be found in this tweet'
    target = 'https://x.com/traveler/status/42'
    tweet_without_category = FakeExtractor(
        'twitter',
        [('https://pbs.twimg.com/media/a.jpg?name=orig', {'extension': 'jpg', 'width': 1200, 'height': 900})],
        meta={'tweet_id': 42, 'content': 'No category in payload', 'author': {'name': 'traveler'}},
    )
    links = {'https://t.co/hop123': FakeTcoShortLink(target), target: tweet_without_category}

    meta, items = posts.items_of('https://t.co/hop123', str(tmp_path), find=links.get)

    assert meta['category'] == 'twitter'
    assert posts.describe(meta, items)['extractor_key'] == 'Twitter'

    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)
    media = json.loads(engine.extract('https://t.co/hop123', str(tmp_path)))['media']
    assert media['extractor_key'] == 'Twitter'
    assert media['title'] == 'No category in payload'


def test_pin_it_short_link_hop_populates_category_from_final_pinterest_extractor(tmp_path, monkeypatch, ytdlp_fails):
    ytdlp_fails.message = 'ERROR: [Pinterest] 1084663891475263837: No video formats found!'
    pin_url = 'https://www.pinterest.com/pin/1084663891475263837/'
    pin_without_category = FakePinExtractor(
        [('https://i.pinimg.com/originals/a.jpg', {'extension': 'jpg'})],
        meta={k: v for k, v in PIN.items() if k != 'category'},
    )
    links = {'https://pin.it/hop123': FakeShortLink(pin_url), pin_url: pin_without_category}

    meta, items = posts.items_of('https://pin.it/hop123', str(tmp_path), find=links.get)
    described = posts.describe(meta, items)

    assert meta['category'] == 'pinterest'
    assert described['title'] == 'Kitchen gadgets'
    assert described['id'] == '1084663891475263837'
    assert described['webpage_url'] == pin_url
    assert described['extractor_key'] == 'Pinterest'

    monkeypatch.setattr(posts.gdl_extractor, 'find', links.get)
    media = json.loads(engine.extract('https://pin.it/hop123', str(tmp_path)))['media']
    assert media['title'] == 'Kitchen gadgets'
    assert media['id'] == '1084663891475263837'
    assert media['webpage_url'] == pin_url
    assert media['extractor_key'] == 'Pinterest'

# endregion


# region public network isolation for gallery-dl extractors


def _start_local_http_server(host, handler_cls):
    import http.server
    import threading

    server = http.server.ThreadingHTTPServer((host, 0), handler_cls)
    thread = threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True)
    thread.start()
    return server


def test_public_resolve_pin_blocks_loopback_without_mutating_default_adapter(tmp_path, monkeypatch):
    import http.server
    import socket
    from gallery_dl import extractor as gdl_extractor

    asked = []

    class _Recorder(http.server.BaseHTTPRequestHandler):
        def do_HEAD(self):
            asked.append(self.path)
            self.send_response(302)
            self.send_header('Location', 'https://www.pinterest.com/pin/1084663891475263837/')
            self.end_headers()

        do_GET = do_HEAD

        def log_message(self, *args):
            pass

    server = _start_local_http_server('127.0.0.2', _Recorder)
    real_getaddrinfo = socket.getaddrinfo

    def fake_getaddrinfo(host, port, *args, **kwargs):
        if host == 'pin.it':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('127.0.0.2', port or 0))]
        return real_getaddrinfo(host, port, *args, **kwargs)

    def local_pin_find(url):
        found = gdl_extractor.find(url)
        orig_request_location = found.request_location

        def request_to_local(target, **kwargs):
            return orig_request_location(f'http://pin.it:{server.server_port}/abc', **kwargs)

        found.request_location = request_to_local
        return found

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.setenv(name, 'pin.it,127.0.0.2')
        monkeypatch.setattr(socket, 'getaddrinfo', fake_getaddrinfo)

        with pytest.raises((gdl_exception.HttpError, OSError)):
            posts.resolve_pin('https://pin.it/abc', str(tmp_path), find=local_pin_find, public=True)
        assert asked == []

        # Default (public=False) must remain unaffected: gallery-dl's cached adapter was not mutated.
        resolved = posts.resolve_pin('https://pin.it/abc', str(tmp_path), find=local_pin_find, public=False)
        assert resolved == 'https://www.pinterest.com/pin/1084663891475263837/'
        assert asked == ['/abc']
    finally:
        server.shutdown()
        server.server_close()


def test_public_resolve_instagram_share_blocks_loopback_and_redirects(tmp_path, monkeypatch):
    import http.server
    from gallery_dl import extractor as gdl_extractor
    from chaya_engine import search

    asked_private = []

    class _Private(http.server.BaseHTTPRequestHandler):
        def do_HEAD(self):
            asked_private.append(self.path)
            self.send_response(302)
            self.send_header('Location', 'https://www.instagram.com/reel/Creel123/')
            self.end_headers()

        do_GET = do_HEAD

        def log_message(self, *args):
            pass

    private_server = _start_local_http_server('127.0.0.2', _Private)
    private_url = f'http://127.0.0.2:{private_server.server_port}/share/BA123abc/'

    class _PublicHop(http.server.BaseHTTPRequestHandler):
        def do_HEAD(self):
            self.send_response(302)
            self.send_header('Location', private_url)
            self.end_headers()

        do_GET = do_HEAD

        def log_message(self, *args):
            pass

    public_server = _start_local_http_server('127.0.0.1', _PublicHop)
    public_url = f'http://127.0.0.1:{public_server.server_port}/share/BA123abc/'

    def redirected_find(url):
        found = gdl_extractor.find(url)
        orig_request_location = found.request_location

        def request_to_public(target, headers=None):
            return orig_request_location(public_url, headers=headers, allow_redirects=True)

        found.request_location = request_to_public
        return found

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.setenv(name, '127.0.0.1,127.0.0.2')
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) != '127.0.0.2')

        with pytest.raises((gdl_exception.HttpError, OSError)):
            posts.resolve_instagram_share('https://www.instagram.com/share/BA123abc/', str(tmp_path),
                                          find=redirected_find, public=True)
        assert asked_private == []
    finally:
        public_server.shutdown()
        public_server.server_close()
        private_server.shutdown()
        private_server.server_close()


def test_public_items_of_pins_extractor_and_blocks_loopback(tmp_path, monkeypatch):
    import http.server
    import socket
    from gallery_dl import extractor as gdl_extractor
    from chaya_engine import search

    asked = []
    seen_pools = []

    class _Recorder(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            asked.append(self.path)
            self.send_error(404)

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    server = _start_local_http_server('127.0.0.2', _Recorder)
    real_getaddrinfo = socket.getaddrinfo

    def fake_getaddrinfo(host, port, *args, **kwargs):
        if host == 't.co':
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', ('127.0.0.2', port or 0))]
        return real_getaddrinfo(host, port, *args, **kwargs)

    def local_tco_find(url):
        found = gdl_extractor.find(url)
        found.url = f'http://t.co:{server.server_port}/abc1234567'
        orig_items = found.items

        def wrapped_items():
            seen_pools.append(found.session.adapters['http://'].poolmanager.pool_classes_by_scheme)
            return orig_items()

        found.items = wrapped_items
        return found

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.setenv(name, 't.co,127.0.0.2')
        monkeypatch.setattr(socket, 'getaddrinfo', fake_getaddrinfo)

        with pytest.raises((gdl_exception.HttpError, OSError)):
            posts.items_of('https://t.co/abc1234567', str(tmp_path), find=local_tco_find, public=True)
        assert asked == []
        assert seen_pools == [{'http': search._PublicHTTPPool, 'https': search._PublicHTTPSPool}]
    finally:
        server.shutdown()
        server.server_close()

# endregion


# region HTTP 429 rate-limit aborts


def _http_response(status_code, reason, url, body=b'{}', headers=None):
    import requests

    response = requests.Response()
    response.status_code = status_code
    response.reason = reason
    response.url = url
    response._content = body
    if headers:
        response.headers.update(headers)
    return response


def test_gallery_dl_rate_limit_exceptions_are_classified_as_rate_limited():
    assert engine._kind_of(gdl_exception.AbortExtraction('Rate limit exceeded')) == 'rate_limited'
    assert engine._kind_of(gdl_exception.HttpError('429 Too Many Requests')) == 'rate_limited'


def test_x_post_429_aborts_without_sleeping(tmp_path, monkeypatch, ytdlp_fails):
    import time
    from gallery_dl import extractor as gdl_extractor

    ytdlp_fails.message = 'No video could be found in this tweet'
    real_find = gdl_extractor.find
    sleeps = []
    requests_made = []

    def fail_sleep(seconds):
        sleeps.append(seconds)
        raise AssertionError(f'unexpected sleep({seconds})')

    def mock_find(url):
        found = real_find(url)
        assert found is not None and found.category == 'twitter'
        found.initialize()
        found.api._authenticate_guest = lambda: None
        found.api._transaction_id = lambda req_url, method: None

        def fake_request(method, req_url, **kwargs):
            requests_made.append((method, req_url))
            return _http_response(
                429,
                'Too Many Requests',
                req_url,
                body=b'{"errors":[{"message":"Rate limit exceeded"}]}',
                headers={'x-rate-limit-remaining': '0', 'x-rate-limit-reset': '9999999999'},
            )

        monkeypatch.setattr(found.session, 'request', fake_request)
        return found

    monkeypatch.setattr(time, 'sleep', fail_sleep)
    monkeypatch.setattr(posts.gdl_extractor, 'find', mock_find)

    result = json.loads(engine.extract('https://x.com/someone/status/42', str(tmp_path)))

    assert result['error']['kind'] == 'rate_limited'
    assert len(requests_made) == 1
    assert sleeps == []


def test_instagram_post_429_aborts_without_sleeping(tmp_path, monkeypatch, ytdlp_fails):
    import time
    from gallery_dl import extractor as gdl_extractor
    from gallery_dl.extractor import common as gdl_common

    real_find = gdl_extractor.find
    sleeps = []
    requests_made = []

    def fail_sleep(seconds):
        sleeps.append(seconds)
        raise AssertionError(f'unexpected sleep({seconds})')

    def mock_find(url):
        found = real_find(url)
        assert found is not None and found.category == 'instagram'
        found.initialize()

        def fake_request(method, req_url, **kwargs):
            requests_made.append((method, req_url))
            return _http_response(429, 'Too Many Requests', req_url)

        monkeypatch.setattr(found.session, 'request', fake_request)
        return found

    monkeypatch.setattr(gdl_common.Extractor, 'request_timestamp', 0.0)
    monkeypatch.setattr(time, 'sleep', fail_sleep)
    monkeypatch.setattr(posts.gdl_extractor, 'find', mock_find)

    result = json.loads(engine.extract('https://www.instagram.com/p/Cabc123/', str(tmp_path)))

    assert result['error']['kind'] == 'rate_limited'
    assert len(requests_made) == 1
    assert sleeps == []


def test_pinterest_429_aborts_without_sleeping(tmp_path, monkeypatch, ytdlp_fails):
    import time
    from gallery_dl import extractor as gdl_extractor
    from gallery_dl.extractor import common as gdl_common

    real_find = gdl_extractor.find
    sleeps = []
    requests_made = []

    def fail_sleep(seconds):
        sleeps.append(seconds)
        raise AssertionError(f'unexpected sleep({seconds})')

    def mock_find(url):
        found = real_find(url)
        assert found is not None and found.category == 'pinterest'
        found.initialize()

        def fake_request(method, req_url, **kwargs):
            requests_made.append((method, req_url))
            return _http_response(429, 'Too Many Requests', req_url)

        monkeypatch.setattr(found.session, 'request', fake_request)
        return found

    monkeypatch.setattr(gdl_common.Extractor, 'request_timestamp', 0.0)
    monkeypatch.setattr(time, 'sleep', fail_sleep)
    monkeypatch.setattr(posts.gdl_extractor, 'find', mock_find)

    short_result = json.loads(engine.extract('https://pin.it/abc', str(tmp_path)))
    assert short_result['error']['kind'] == 'rate_limited'
    assert len(requests_made) == 1
    assert sleeps == []

    requests_made.clear()
    with pytest.raises(gdl_exception.AbortExtraction):
        posts.items_of('https://www.pinterest.com/pin/1084663891475263837/', str(tmp_path))
    assert len(requests_made) == 1
    assert sleeps == []


def test_non_429_errors_keep_gallery_dl_retries(tmp_path, monkeypatch):
    import time
    from gallery_dl import extractor as gdl_extractor
    from gallery_dl.extractor import common as gdl_common

    sleeps = []
    requests_made = []

    monkeypatch.setattr(gdl_common.Extractor, 'request_timestamp', 0.0)
    monkeypatch.setattr(time, 'sleep', sleeps.append)

    posts._configure(str(tmp_path), None)
    found = gdl_extractor.find('https://www.pinterest.com/pin/1084663891475263837/')
    assert found is not None
    found.initialize()

    def fake_request(method, req_url, **kwargs):
        requests_made.append((method, req_url))
        return _http_response(503, 'Service Unavailable', req_url)

    monkeypatch.setattr(found.session, 'request', fake_request)

    with pytest.raises(gdl_exception.HttpError, match='503 Service Unavailable'):
        found.request('https://www.pinterest.com/pin/1084663891475263837/')

    assert len(requests_made) == 3
    assert len(sleeps) == 2


def test_public_posts_ignore_proxy_and_netrc_while_ordinary_downloads_keep_proxy(tmp_path, monkeypatch):
    import http.server
    from gallery_dl import config as gdl_config
    from gallery_dl import extractor as gdl_extractor
    from chaya_engine import search

    proxy_asked = []
    local_asked = []
    public_asked = []

    class _Proxy(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            proxy_asked.append({'path': self.path, 'headers': dict(self.headers)})
            self.send_response(302)
            self.send_header('Location', 'https://www.pinterest.com/pin/1084663891475263837/')
            self.end_headers()

        do_HEAD = do_CONNECT = do_GET

        def log_message(self, *args):
            pass

    class _Local(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            local_asked.append({'path': self.path, 'headers': dict(self.headers)})
            self.send_error(404)

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    local_server = _start_local_http_server('127.0.0.2', _Local)
    local_url = f'http://127.0.0.2:{local_server.server_port}/secret'

    class _PublicHop(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            public_asked.append({'path': self.path, 'headers': dict(self.headers)})
            self.send_response(302)
            self.send_header('Location', local_url)
            self.end_headers()

        do_HEAD = do_GET

        def log_message(self, *args):
            pass

    proxy_server = _start_local_http_server('127.0.0.1', _Proxy)
    public_server = _start_local_http_server('127.0.0.1', _PublicHop)
    public_url = f'http://127.0.0.1:{public_server.server_port}/hop'

    netrc = tmp_path / 'netrc'
    netrc.write_text('machine 127.0.0.1 login alice password secret\nmachine 127.0.0.2 login bob password secret\n')
    netrc.chmod(0o600)

    seen_trust_env = []

    def make_tco_find(target_url):
        def _find(url):
            gdl_config.set(('extractor',), 'retries', 0)
            found = gdl_extractor.find(url)
            orig_items = found.items
            orig_request_location = found.request_location

            def request_target(target, **kwargs):
                return orig_request_location(target_url, headers=kwargs.get('headers'), allow_redirects=True)

            def wrapped_items():
                seen_trust_env.append(found.session.trust_env)
                return orig_items()

            found.request_location = request_target
            found.items = wrapped_items
            return found

        return _find

    def make_pin_find(target_url):
        def _find(url):
            gdl_config.set(('extractor',), 'retries', 0)
            found = gdl_extractor.find(url)
            orig_request_location = found.request_location

            def request_target(target, **kwargs):
                return orig_request_location(target_url, **kwargs)

            found.request_location = request_target
            return found

        return _find

    try:
        for name in ('NO_PROXY', 'no_proxy'):
            monkeypatch.delenv(name, raising=False)
        proxy_url = f'http://127.0.0.1:{proxy_server.server_port}'
        for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy'):
            monkeypatch.setenv(name, proxy_url)
        monkeypatch.setenv('NETRC', str(netrc))
        monkeypatch.setattr(search, '_on_the_internet', lambda address: str(address) == '127.0.0.1')

        # Public post lookup: refuses direct local target and public->local redirect, ignoring proxy and .netrc.
        with pytest.raises((gdl_exception.HttpError, OSError)):
            posts.items_of('https://t.co/abc1234567', str(tmp_path), find=make_tco_find(local_url), public=True)
        with pytest.raises((gdl_exception.HttpError, OSError)):
            posts.items_of('https://t.co/abc1234567', str(tmp_path), find=make_tco_find(public_url), public=True)
        assert seen_trust_env == [False, False]
        assert proxy_asked == []
        assert local_asked == []
        assert public_asked and all('Authorization' not in req['headers'] for req in public_asked)

        # Ordinary post lookup (public=False): keeps trust_env=True and routes through HTTP_PROXY as before.
        resolved = posts.resolve_pin('https://pin.it/abc', str(tmp_path), find=make_pin_find(local_url), public=False)
        assert resolved == 'https://www.pinterest.com/pin/1084663891475263837/'
        assert len(proxy_asked) == 1
        assert local_asked == []
    finally:
        proxy_server.shutdown()
        proxy_server.server_close()
        public_server.shutdown()
        public_server.server_close()
        local_server.shutdown()
        local_server.server_close()


# endregion

# endregion

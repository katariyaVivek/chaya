"""The sources of `search` that hold one kind of thing and answer in their own words: Dailymotion and PeerTube (videos),
Audius (music), NASA (pictures and videos), F-Droid (apps) and arXiv (papers). All are free and need no key.

Each takes the words typed, the kind wanted and whether the newest are, and returns results as `search._result` makes
them. A source that has nothing of the kind asked for answers with nothing, without being asked.
"""
import json
import re
import xml.etree.ElementTree as ElementTree
from concurrent.futures import ThreadPoolExecutor
from html import unescape
from urllib.parse import quote

import requests

from . import search as s

DAILYMOTION = 'https://api.dailymotion.com/videos'
PEERTUBE = 'https://sepiasearch.org/api/v1/search/videos'
AUDIUS = 'https://api.audius.co/v1/tracks'
NASA = 'https://images-api.nasa.gov/search'
FDROID_SEARCH = 'https://search.f-droid.org/'
FDROID = 'https://f-droid.org'
ARXIV = 'https://export.arxiv.org/api/query'

MOST_OPENED = 12


def dailymotion(query, kind, newest):
    if kind not in (None, 'video'):
        return []
    answer = s.fetch_json(DAILYMOTION, params={
        'search': query, 'sort': 'recent' if newest else 'relevance', 'limit': 50, 'no_live': 1,
        'fields': 'id,title,url,duration,created_time,thumbnail_360_url,owner.screenname'})
    return _close(query, [
        s._result(video['title'], video['url'], 'dailymotion', 0, link=True, kind='video', duration=video.get('duration'),
                  title=video.get('owner.screenname'), thumbnail=video.get('thumbnail_360_url'),
                  date=s.date_of(video.get('created_time')))
        for video in answer['list'] if video.get('title') and video.get('url')])


def peertube(query, kind, newest):
    if kind not in (None, 'video'):
        return []
    # Sepia Search, PeerTube's own index of the servers people run
    answer = s.fetch_json(PEERTUBE, params={
        'search': query, 'count': 50, 'sort': '-publishedAt' if newest else '-match', 'nsfw': 'false', 'isLive': 'false'})
    from yt_dlp.extractor.peertube import PeerTubeIE

    # Only from servers yt-dlp knows for PeerTube: the video could not be looked up on another
    return _close(query, [
        s._result(video['name'], video['url'], 'peertube', 0, link=True, kind='video', duration=video.get('duration'),
                  title=(video.get('channel') or {}).get('displayName'), thumbnail=video.get('thumbnailUrl'),
                  date=s.date_of(video.get('publishedAt')))
        for video in answer['data'] if video.get('name') and PeerTubeIE.suitable(video.get('url') or '')])


def audius(query, kind, newest):
    if kind not in (None, 'audio'):
        return []
    answer = s.fetch_json(f'{AUDIUS}/search', params={'query': query, 'sort_method': 'recent' if newest else 'relevant'})
    found = []
    for track in answer['data']:
        if not track.get('title') or not track.get('is_streamable') or track.get('is_stream_gated'):
            continue
        artist = (track.get('user') or {}).get('name')
        name = f"{artist} - {track['title']}" if artist and artist.casefold() not in track['title'].casefold() \
            else track['title']
        found.append(s._result(
            f'{_as_file_name(name)}.mp3', f"{AUDIUS}/{quote(track['id'])}/stream", 'audius', 0, duration=track.get('duration'),
            title=track.get('genre'), thumbnail=(track.get('artwork') or {}).get('150x150'),
            folder=f"https://audius.co{track['permalink']}" if track.get('permalink') else None,
            date=s.date_of(track.get('release_date') or track.get('created_at'))))
    return _close(query, found)


def nasa(query, kind, newest):
    media = {None: 'image,video', 'picture': 'image', 'video': 'video', 'audio': 'audio'}.get(kind)
    if not media:
        return []
    params = {'q': query, 'media_type': media, 'page_size': 100}
    if newest:
        # It cannot sort by date, so ask for what is from the last two years and sort that here
        params['year_start'] = s.this_year() - 1
    items = []
    for item in s.fetch_json(NASA, params=params)['collection']['items']:
        about = item['data'][0]
        if about.get('title'):
            links = item.get('links') or []
            picture = next((link['href'] for link in links if link.get('rel') == 'preview'), None)
            whole = next((link for link in links if link.get('rel') == 'canonical'), None)
            items.append((s.score(s.words_of(query), about['title']), s.date_of(about.get('date_created')), about,
                          picture, whole, item['href']))
    items = [item for item in items if item[0] >= s.LOWEST_SCORE]
    items.sort(key=lambda item: s.order(item[0], item[1], newest))
    items = items[:MOST_OPENED]
    with ThreadPoolExecutor(6) as pool:
        opened = list(pool.map(lambda item: _nasas_file(*item), items))
    if items and all(file is None for file in opened):
        raise requests.ConnectionError("None of NASA's items could be opened")
    return [file for file in opened if file]


def _nasas_file(points, date, about, picture, whole, listing):
    """An item's file: a picture as it was uploaded, a video or sound at the best size NASA prepared for the web."""
    try:
        if about['media_type'] == 'image' and whole:
            address, size = whole['href'], whole.get('size')
        else:
            files = s.fetch_json(_https(listing))
            wanted = {'image': ('orig.jpg', 'orig.png', 'orig.tif', 'large.jpg'),
                      'video': ('large.mp4', 'orig.mp4', 'medium.mp4'), 'audio': ('orig.mp3', '128k.mp3')}
            address = next(file for ending in wanted[about['media_type']] for file in files if file.endswith('~' + ending))
            size = None
    except (requests.RequestException, s._Refused, ValueError, KeyError, StopIteration):
        return None
    address = _https(address)
    name = f"{_as_file_name(about['title'])}.{s._extension(address)}"
    return s._result(name, address, 'nasa', points, size=size, thumbnail=picture and _https(picture), date=date,
                     folder=f"https://images.nasa.gov/details/{quote(about['nasa_id'])}")


_PACKAGE = re.compile(r'<a class="package-header" href="[^"]*/packages/([\w.]+)/?">(.*?)</a>', re.S)


def fdroid(query, kind, newest):
    if kind not in (None, 'archive'):
        return []
    page = s._fetch(FDROID_SEARCH, params={'q': query})
    if 'F-Droid' not in page:
        raise ValueError('F-Droid answered with something else')
    words, apps = s.words_of(query), []
    for place, (package, about) in enumerate(_PACKAGE.findall(page)):
        name = _inside(about, 'h4', 'package-name')
        summary = _inside(about, 'span', 'package-summary')
        # F-Droid read the summary too ("a browser that…"), so an app it puts first counts though its name differs
        points = max(s.score(words, name), 78 - 2 * place if s.score(words, summary) >= s.LOWEST_SCORE else 0)
        if name and points >= s.LOWEST_SCORE:
            icon = re.search(r'<img[^>]*src="([^"]+)"', about)
            apps.append((points, package, name, summary, unescape(icon[1]) if icon else None))
    apps.sort(key=lambda app: -app[0])
    with ThreadPoolExecutor(6) as pool:
        found = [app for app in pool.map(lambda app: _app(*app), apps[:MOST_OPENED]) if app]
    if apps and not found:
        raise requests.ConnectionError("None of F-Droid's apps could be opened")
    with ThreadPoolExecutor(6) as pool:
        there = list(pool.map(s._check, found))
    # Its own list names them, so an app is left out only when its file is known to be gone, not when it is slow to say
    return [app for app, answer in zip(found, there) if answer is not False]


def _app(points, package, name, summary, icon):
    try:
        version = s.fetch_json(f'{FDROID}/api/v1/packages/{package}')
        code = version['suggestedVersionCode']
        named = next((v['versionName'] for v in version['packages'] if v['versionCode'] == code), '')
    except (requests.RequestException, s._Refused, ValueError, KeyError):
        return None
    return s._result(f'{_as_file_name(f"{name} {named}".strip())}.apk', f'{FDROID}/repo/{package}_{code}.apk', 'fdroid', points,
                     title=summary, folder=f'{FDROID}/packages/{package}/',
                     thumbnail=icon if icon and not icon.endswith('ic_repo_app_default.png') else None)


_ATOM = '{http://www.w3.org/2005/Atom}'


def arxiv(query, kind, newest):
    if kind not in (None, 'document'):
        return []
    words = s.words_of(query)
    answer = s._fetch(ARXIV, params={
        'search_query': ' AND '.join(f'ti:{word}' for word in words), 'max_results': 30, 'sortOrder': 'descending',
        'sortBy': 'submittedDate' if newest else 'relevance'})
    try:
        feed = ElementTree.fromstring(answer)
    except ElementTree.ParseError as error:
        raise ValueError('arXiv answered with something else') from error
    if feed.tag != f'{_ATOM}feed':
        raise ValueError('arXiv answered with something else')
    found = []
    for entry in feed.findall(f'{_ATOM}entry'):
        title = ' '.join(entry.findtext(f'{_ATOM}title', '').split())
        address = next((link.get('href') for link in entry.findall(f'{_ATOM}link') if link.get('title') == 'pdf'), None)
        if title and address:
            authors = [author.findtext(f'{_ATOM}name', '') for author in entry.findall(f'{_ATOM}author')]
            found.append(s._result(
                f'{_as_file_name(title)}.pdf', _https(address), 'arxiv', 0, kind='document',
                title=', '.join(authors[:2]) + (' and others' if len(authors) > 2 else ''), folder=_https(entry.findtext(f'{_ATOM}id')),
                date=s.date_of(entry.findtext(f'{_ATOM}published'))))
    return _close(query, found)


def _close(query, found):
    """Those of [found] named like [query]; these sources answer with anything when they have nothing better."""
    words = s.words_of(query)
    for result in found:
        name = result['name'] if result['link'] else s._without_extension(result['name'])
        result['score'] = s.score(words, name)
    return [result for result in found if result['score'] >= s.LOWEST_SCORE]


def _inside(page, tag, name):
    inside = re.search(rf'<{tag} class="{name}">(.*?)</{tag}>', page, re.S)
    return ' '.join(unescape(re.sub(r'<[^>]+>', '', inside[1])).split()) if inside else ''


def _as_file_name(title):
    """[title] without what a file's name cannot hold, and not too long for one."""
    return ' '.join(re.sub(r'[\\/:*?"<>|\x00-\x1f]', ' ', title).split())[:120].rstrip(' .') or 'File'


def _https(address):
    return s._escaped(address.replace('http://', 'https://', 1) if address.startswith('http://') else address)

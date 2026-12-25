"""Torrents, for `search`: Torrents.csv's open index, and Academic Torrents' catalogue of papers and data sets.

Chaya asks the two itself, with no other service between, and downloads no torrent: a result is a magnet link, which the
person's torrent app opens. Two listings of one torrent (the same infohash) are one result, the one with more seeds.
"""
import json
import os
import re
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import quote

import requests

from . import search as s

TORRENTS_CSV = 'https://torrents-csv.com/service/search'
# Academic Torrents asks programs not to read its search pages, and offers all of it as this file, new once a day
ACADEMIC = 'https://academictorrents.com'
CATALOGUE_AGAIN = 24 * 3600

_TRACKERS = ('udp://tracker.opentrackr.org:1337/announce', 'udp://open.stealth.si:80/announce',
             'udp://tracker.torrent.eu.org:451/announce')
_INFOHASH = re.compile(r'[0-9a-f]{40}|[2-7a-z]{32}')

# A torrent is named for what is in it more often than with an extension
_SAYS = {
    'video': r'(?:2160|1080|720|480)p|4k|x26[45]|h ?26[45]|hevc|blu ?ray|web ?(?:dl|rip)|hdtv|dvdrip|bdrip|s\d\de\d\d',
    'audio': r'flac|mp3|320 ?kbps|discography|audiobook|m4b|ost',
    'document': r'epub|pdf|mobi|ebook|cbr|cbz',
    'archive': r'iso|x64|amd64|x86|arm64|apk|exe|portable|setup|repack|linux',
    'picture': r'wallpapers?|jpe?g|png',
}


def torrents(query, kind, cache_dir):
    words = s.words_of(query)
    with ThreadPoolExecutor(2) as pool:
        asked = [pool.submit(_torrents_csv, query, words, kind), pool.submit(_academic, words, cache_dir)]
        answers, failure = [], None
        for source in asked:
            try:
                answers += source.result()
            except (requests.RequestException, s._Refused, ValueError, KeyError, TypeError) as error:
                failure = failure or error
    found = {}
    for name, infohash, size, seeds, leeches, date, page in answers:
        infohash = str(infohash).lower()
        points = s.score(words, name)
        if points < s.LOWEST_SCORE or seeds == 0 or not _INFOHASH.fullmatch(infohash) \
                or (kind and _kind_of(name) != kind):
            continue  # one without seeds has nobody left to send it
        known = found.get(infohash)
        if not known or (seeds or -1) > (known['seeds'] or -1):
            result = s._result(name, _magnet(infohash, name), 'torrents', points, kind=_kind_of(name), link=True, size=size,
                               date=date, folder=page)
            found[infohash] = {**result, 'host': '', 'seeds': seeds, 'leeches': leeches}
    if not found and failure:
        raise failure
    return sorted(found.values(), key=lambda result: -(result['seeds'] or 0))


def _torrents_csv(query, words, kind):
    answer = _ask(query)
    if not answer:
        # It forgives no typo, so ask again as the names in the big index spell the words
        spelled = s._spelled_as_found(words, kind)
        answer = _ask(' '.join(spelled)) if spelled != words else []
    return [(t['name'], t['infohash'], _number(t.get('size_bytes')), _number(t.get('seeders')), _number(t.get('leechers')),
             s.date_of(t.get('created_unix')), None) for t in answer if t.get('name') and t.get('infohash')]


def _ask(query):
    return s.fetch_json(TORRENTS_CSV, params={'q': query, 'size': 50})['torrents']


def _academic(words, cache_dir):
    return [(name, infohash, size, None, None, None, f'{ACADEMIC}/details/{infohash}')
            for name, infohash, size in _catalogue(cache_dir) if s.score(words, name) >= s.LOWEST_SCORE]


def _catalogue(cache_dir):
    """Academic Torrents' whole list, kept for a day; an older one serves while a new one cannot be had."""
    place = Path(cache_dir or tempfile.gettempdir()) / 'academic-torrents.json'
    kept, age = None, None
    try:
        kept, age = json.loads(place.read_text('utf-8')), time.time() - place.stat().st_mtime
    except (OSError, ValueError):
        pass
    if kept and 0 <= age < CATALOGUE_AGAIN:
        return kept
    try:
        text = s._fetch(f'{ACADEMIC}/database.xml')
        listed = [[s.said(item, 'title'), s.said(item, 'infohash'), _number(s.said(item, 'size'))] for item in s.blocks(text, 'item')]
        listed = [entry for entry in listed if entry[0] and entry[1]]
        if not listed:
            raise ValueError("Academic Torrents' catalogue is empty")
    except (requests.RequestException, s._Refused, ValueError):
        if kept:
            return kept
        raise
    try:
        place.parent.mkdir(parents=True, exist_ok=True)
        written, name = tempfile.mkstemp(dir=place.parent, suffix='.part')
        with os.fdopen(written, 'w', encoding='utf-8') as file:
            json.dump(listed, file, ensure_ascii=False)
        os.replace(name, place)
    except OSError:
        pass
    return listed


def _magnet(infohash, name):
    trackers = ''.join(f'&tr={quote(tracker, safe="")}' for tracker in _TRACKERS)
    return f'magnet:?xt=urn:btih:{infohash}&dn={quote(name[:200], safe="")}{trackers}'


def _kind_of(name):
    known = s._KIND_OF.get(s._extension(name))
    if known:
        return known
    text = ' '.join(re.split(r'[^0-9a-z]+', name.lower()))
    return next((kind for kind, says in _SAYS.items() if re.search(rf'\b(?:{says})\b', text)), 'other')


def _number(value):
    return int(value) if str(value if value is not None else '').isdigit() else None

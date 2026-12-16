"""data.js: what the stand-in serves for the film in the player: its English and Spanish subtitles (as the app's
`Track`), the highlights, clips and chapters, and how loud its sound is (as `sound_peaks` gives it)."""

import base64
import itertools
import json
import re
from pathlib import Path

import numpy as np


def parse(fn):
    txt = Path(fn).read_text(encoding='utf-8-sig').replace('\r', '')
    out = []
    for block in txt.strip().split('\n\n'):
        ls = [line for line in block.split('\n') if line.strip()]
        for i, line in enumerate(ls):
            m = re.match(r'(\d+):(\d+):(\d+)[,.](\d+) --> (\d+):(\d+):(\d+)[,.](\d+)', line)
            if m:
                g = list(map(int, m.groups()))
                s = ((g[0] * 60 + g[1]) * 60 + g[2]) * 1000 + g[3]
                e = ((g[4] * 60 + g[5]) * 60 + g[6]) * 1000 + g[7]
                text = re.sub(r'<[^>]+>', '', '\n'.join(ls[i + 1 :]).strip())
                # The film's on-screen caption ("Forty years later") is not a line anyone says
                text = '\n'.join(x for x in text.split('\n') if 'years later' not in x and 'años' not in x.lower())
                if text:
                    out.append({'start': s, 'end': e, 'text': text})
                break
    out.sort(key=lambda x: x['start'])
    return out


def spans(lines):
    edges = sorted(set([line['start'] for line in lines] + [line['end'] for line in lines]))
    sp = []
    for a, b in itertools.pairwise(edges):
        live = [i for i, line in enumerate(lines) if line['start'] <= a and line['end'] >= b]
        if live:
            i = max(live, key=lambda i: lines[i]['start'])
            if sp and sp[-1]['line'] == i and sp[-1]['end'] == a:
                sp[-1]['end'] = b
            else:
                sp.append({'start': a, 'end': b, 'line': i})
    return sp


en = parse('media/TOS-en.srt')
es = parse('media/TOS-es.srt')
d = {
    'en': {'language': 'en', 'lines': en, 'spans': spans(en)},
    'es': {'language': 'es', 'lines': es, 'spans': spans(es)},
}
L = en


def H(title, reason, a, b):
    return {'title': title, 'reason': reason, 'first': a, 'last': b, 'start': L[a]['start'], 'end': L[b]['end']}


d['highlights'] = {
    'from': 'en',
    'model': 'Claude',
    'made': 1764300000,
    'items': [
        H('The break-up on the bridge', 'Sets up the whole story in twenty seconds, and stands on its own.', 0, 8),
        H('All systems go', 'The countdown builds fast; a natural short.', 14, 21),
        H('Remind her what love is', 'A quiet, tender beat between the action.', 25, 31),
        H('“I was young… and a dick”', 'Funny and honest; the most quotable line.', 44, 46),
        H('Memory overwrite complete', 'The climax lands with one line.', 68, 72),
    ],
}
d['clips'] = [
    {'id': 1, 'name': 'The break-up on the bridge', 'start': L[0]['start'], 'end': L[8]['end']},
    {'id': 2, 'name': 'All systems go', 'start': L[14]['start'], 'end': L[21]['end']},
    {'id': 3, 'name': 'I was young', 'start': L[44]['start'], 'end': L[46]['end']},
]
d['chapters'] = [
    {'start': 0, 'end': 22000, 'title': 'Opening'},
    {'start': 22000, 'end': 116000, 'title': 'The bridge'},
    {'start': 116000, 'end': 190000, 'title': 'Oude Kerk'},
    {'start': 190000, 'end': 290000, 'title': 'The plan'},
    {'start': 290000, 'end': 490000, 'title': 'Rehearsal'},
    {'start': 490000, 'end': 734000, 'title': 'The end of the world'},
]
# Loudest moment of every fiftieth of a second, a byte each, from 8 kHz sound (audio_8k.raw, made by setup.sh)
a = np.frombuffer(Path('audio_8k.raw').read_bytes(), dtype=np.int16).astype(np.float32) / 32768
n = len(a) // 160
pk = np.clip(np.sqrt(np.abs(a[: n * 160]).reshape(n, 160).max(1)) * 255 * 1.1, 0, 255).astype(np.uint8)
d['peaks'] = {'perSecond': 50, 'peaks': base64.b64encode(pk.tobytes()).decode()}
Path('data.js').write_text('window.__TOS__ = ' + json.dumps(d) + ';', encoding='utf-8')
print(len(en), 'English lines,', len(es), 'Spanish lines')

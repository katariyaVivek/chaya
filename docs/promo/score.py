"""The promo's soundtrack: synthesised music laid to the scene cuts, with UI sounds on the logged clicks and keys.

python3 score.py events.json out.wav
"""

import json
import sys
from pathlib import Path

import numpy as np
import pedalboard as pb
import soundfile as sf
from scipy.signal import butter, sawtooth, sosfilt

SR = 48000
with Path(sys.argv[1]).open(encoding='utf-8') as f:
    ev = json.load(f)
OUT = sys.argv[2]
scenes = {s['name']: s for s in ev['scenes']}
DUR = max(s['start'] + s['dur'] for s in ev['scenes']) + 0.2
N = int(DUR * SR)
rng = np.random.default_rng(7)


def at(name, dt=0.0):
    return scenes[name]['start'] + dt


def mtof(m):
    return 440.0 * 2 ** ((m - 69) / 12)


def env_adsr(n, a, d, s, r, sr=SR):
    a, d, r = int(a * sr), int(d * sr), int(r * sr)
    e = np.full(n, s, dtype=np.float64)
    if a:
        e[: min(a, n)] = np.linspace(0, 1, a)[: min(a, n)]
    if d and a < n:
        k = min(d, n - a)
        e[a : a + k] = np.linspace(1, s, d)[:k]
    if r and n > r:
        e[n - r :] *= np.linspace(1, 0, r)
    return e


def lp(x, f, order=2):
    return sosfilt(butter(order, min(f, SR / 2 - 100) / (SR / 2), 'low', output='sos'), x)


def hp(x, f, order=2):
    return sosfilt(butter(order, f / (SR / 2), 'high', output='sos'), x)


def bp(x, lo, hi, order=2):
    return sosfilt(butter(order, [lo / (SR / 2), min(hi, SR / 2 - 100) / (SR / 2)], 'band', output='sos'), x)


class Bus:
    def __init__(self):
        self.l = np.zeros(N)
        self.r = np.zeros(N)

    def add(self, t, x, gain=1.0, pan=0.0):
        i = int(t * SR)
        if i >= N or i + len(x) <= 0:
            return
        if i < 0:
            x = x[-i:]
            i = 0
        x = x[: N - i] * gain
        self.l[i : i + len(x)] += x * np.sqrt(0.5 * (1 - pan))
        self.r[i : i + len(x)] += x * np.sqrt(0.5 * (1 + pan))

    def st(self):
        return np.vstack([self.l, self.r])


pads, bass, arp, drums, fx, ui, bells = Bus(), Bus(), Bus(), Bus(), Bus(), Bus(), Bus()


# ── Instruments ───────────────────────────────────────────────────────────────────────────────
def pad_note(m, dur, bright=1800):
    n = int(dur * SR)
    t = np.arange(n) / SR
    f = mtof(m)
    x = np.zeros(n)
    for d in (-0.11, -0.05, 0.0, 0.06, 0.12):
        ph = rng.uniform(0, 2 * np.pi)
        x += sawtooth(2 * np.pi * f * (1 + d / 100 * 6) * t + ph)
    x /= 5
    x = lp(x, bright, 4)
    x *= 0.85 + 0.15 * np.sin(2 * np.pi * 0.3 * t + rng.uniform(0, 6))
    return x


def pluck(m, dur=0.55, decay=3.2, harm=10):
    n = int(dur * SR)
    t = np.arange(n) / SR
    f = mtof(m)
    x = np.zeros(n)
    for k in range(1, harm + 1):
        if f * k > 14000:
            break
        x += np.sin(2 * np.pi * f * k * t) / k * np.exp(-t * decay * (1 + 0.55 * k))
    x *= np.minimum(1, t / 0.003)
    return x * 0.6


def bell(m, dur=3.0, idx=2.2, ratio=3.5):
    n = int(dur * SR)
    t = np.arange(n) / SR
    f = mtof(m)
    mod_idx = idx * np.exp(-t * 2.2)
    x = np.sin(2 * np.pi * f * t + mod_idx * np.sin(2 * np.pi * f * ratio * t))
    x += 0.3 * np.sin(2 * np.pi * f * 2.0 * t) * np.exp(-t * 3)
    return x * np.exp(-t * 1.6) * np.minimum(1, t / 0.002) * 0.5


def bass_note(m, dur):
    n = int(dur * SR)
    t = np.arange(n) / SR
    f = mtof(m)
    x = 0.8 * np.sin(2 * np.pi * f * t) + 0.35 * lp(sawtooth(2 * np.pi * f * t), 420, 2)
    e = np.minimum(1, t / 0.006) * np.exp(-t * 2.4)
    return x * e


def kick():
    n = int(0.45 * SR)
    t = np.arange(n) / SR
    f = 46 + 110 * np.exp(-t * 28)
    ph = 2 * np.pi * np.cumsum(f) / SR
    x = np.sin(ph) * np.exp(-t * 7.5)
    x[:240] += lp(rng.normal(0, 0.12, 240), 5000) * np.linspace(1, 0, 240)
    return x


def hat(open_=False):
    n = int((0.22 if open_ else 0.05) * SR)
    t = np.arange(n) / SR
    x = lp(hp(rng.normal(0, 1, n), 7000, 2), 12500, 2) * np.exp(-t * (16 if open_ else 80))
    return x * 0.22


def snare():
    n = int(0.35 * SR)
    t = np.arange(n) / SR
    body = np.sin(2 * np.pi * 190 * t) * np.exp(-t * 22)
    noise = bp(rng.normal(0, 1, n), 1200, 7000) * np.exp(-t * 13)
    return 0.45 * body + 0.5 * noise


def boom(dur=3.0, f0=62, f1=34):
    n = int(dur * SR)
    t = np.arange(n) / SR
    f = f1 + (f0 - f1) * np.exp(-t * 3)
    x = np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-t * 1.5)
    nz = lp(rng.normal(0, 1, n), 900) * np.exp(-t * 6) * 0.6
    return x + nz


def riser(dur, f_lo=300, f_hi=6000, tone=True):
    n = int(dur * SR)
    t = np.arange(n) / SR
    noise = rng.normal(0, 1, n)
    out = np.zeros(n)
    chunk = int(0.03 * SR)
    for i in range(0, n, chunk):
        k = (i / n) ** 2
        fc = f_lo * (f_hi / f_lo) ** k
        seg = noise[max(0, i - 2048) : i + chunk]
        y = bp(seg, fc * 0.6, fc * 1.6)
        out[i : i + chunk] = y[-len(noise[i : i + chunk]) :]
    out *= (t / dur) ** 2.2
    if tone:
        f = 180 * (8 ** (t / dur) ** 1.5)
        out += 0.25 * np.sin(2 * np.pi * np.cumsum(f) / SR) * (t / dur) ** 2 * (0.7 + 0.3 * np.sin(2 * np.pi * 9 * t))
    return out * np.minimum(1, (dur - t) / 0.02)


def whoosh(dur=0.7, f0=500, f1=4000):
    n = int(dur * SR)
    t = np.arange(n) / SR
    noise = rng.normal(0, 1, n)
    out = np.zeros(n)
    chunk = int(0.02 * SR)
    for i in range(0, n, chunk):
        fc = f0 * (f1 / f0) ** (i / n)
        seg = noise[max(0, i - 2048) : i + chunk]
        out[i : i + chunk] = bp(seg, fc * 0.5, fc * 1.5)[-len(noise[i : i + chunk]) :]
    return out * np.sin(np.pi * t / dur) ** 2


def click(f=2400, soft=1.0):
    n = int(0.05 * SR)
    t = np.arange(n) / SR
    x = np.sin(2 * np.pi * f * t) * np.exp(-t * 160) * 0.6 + hp(rng.normal(0, 1, n), 3000) * np.exp(-t * 400) * 0.35
    body = np.sin(2 * np.pi * 900 * t) * np.exp(-t * 90) * 0.4
    return (x + body) * soft


def thock():
    n = int(0.18 * SR)
    t = np.arange(n) / SR
    x = np.sin(2 * np.pi * 140 * t) * np.exp(-t * 30) + bp(rng.normal(0, 1, n), 800, 3500) * np.exp(-t * 60) * 0.5
    return x


# ── Harmony and the grid ──────────────────────────────────────────────────────────────────────
G0 = at('paste')  # the groove starts with the first app scene
G1 = at('titles')  # and lands on the title cards
BARS = 34
BAR = (G1 - G0) / BARS
BEAT = BAR / 4
print(f'bar {BAR:.4f}s, bpm {240 / BAR:.2f}')
CHORDS = [  # (bass, voicing)
    (43, [59, 62, 66, 69]),  # Gmaj9
    (42, [57, 61, 64, 66]),  # Dmaj9 / F#
    (35, [57, 62, 66, 73]),  # Bm9
    (45, [57, 62, 64, 69]),  # Asus
]
ARP = [0, 1, 2, 3, 2, 1, 3, 2]


def bar_t(b):
    return G0 + b * BAR


# Intro: a held, opening chord that swells with the streak of light
for m in [50, 57, 62, 66, 69]:
    pads.add(
        0.2,
        pad_note(m, G0 - 0.2 + 1.0, 1100) * env_adsr(int((G0 + 0.8) * SR), 2.6, 0.1, 1.0, 1.4),
        0.10,
        rng.uniform(-0.4, 0.4),
    )
bass.add(
    0.2, np.sin(2 * np.pi * mtof(38) * np.arange(int(6.6 * SR)) / SR) * env_adsr(int(6.6 * SR), 3.0, 0.1, 1, 1.5), 0.20
)
fx.add(0.2, whoosh(1.8, 300, 6000), 0.35, -0.3)
fx.add(at('intro', 2.9), boom(3.5), 0.5)
bells.add(at('intro', 3.05), bell(74, 4.0), 0.22, -0.2)
bells.add(at('intro', 3.3), bell(81, 4.0), 0.14, 0.25)
bells.add(at('intro', 3.8), bell(78, 4.0), 0.10, 0.1)
fx.add(at('intro', 4.4), riser(2.1, 400, 8000), 0.22)


# The groove
def intensity(b):
    if b < 4:
        return 1
    if b < 8:
        return 2
    if b < 28:
        return 3
    if b < 32:
        return 4
    return 5  # the wall: a build


for b in range(BARS):
    t = bar_t(b)
    root, voicing = CHORDS[b % 4]
    lvl = intensity(b)
    gv = {1: 0.55, 2: 0.7, 3: 0.85, 4: 1.0, 5: 1.0}[lvl]
    bright = 1500 if lvl < 3 else 2200
    if lvl < 5:
        for m in voicing:
            pads.add(
                t - 0.05,
                pad_note(m, BAR + 0.6, bright) * env_adsr(int((BAR + 0.6) * SR), 0.35, 0.2, 0.9, 0.6),
                0.075 * (0.7 + 0.3 * gv),
                rng.uniform(-0.5, 0.5),
            )
    else:
        for m in [*voicing, voicing[-1] + 12]:
            pads.add(
                t - 0.05,
                pad_note(m, BAR + 0.6, 1200 + 2400 * (b - 31) / 2)
                * env_adsr(int((BAR + 0.6) * SR), 0.2, 0.2, 0.9, 0.5),
                0.07,
                rng.uniform(-0.6, 0.6),
            )
    # Bass in eighths, ducked by the kick
    if lvl >= 2 and lvl < 5:
        for i in range(8):
            bass.add(
                t + i * BEAT / 2,
                bass_note(root + (12 if i % 4 == 3 else 0), BEAT / 2 + 0.05),
                (0.30 if i % 2 == 0 else 0.22) * gv,
            )
    elif lvl == 1:
        bass.add(t, bass_note(root, BAR) * env_adsr(int(BAR * SR), 0.02, 0.4, 0.5, 0.4), 0.28)
    # The arp in sixteenths
    if lvl < 5 or b == 32:
        notes = [n + 12 for n in voicing]
        for i in range(16):
            m = notes[ARP[i % 8]] + (12 if (i // 8) % 2 and lvl >= 3 else 0)
            vel = (0.9 if i % 4 == 0 else 0.6) * (0.6 if lvl == 1 else 1)
            arp.add(t + i * BEAT / 4, pluck(m, 0.5), 0.10 * vel * gv, 0.35 * np.sin(i * 0.9))
    # Drums
    if lvl >= 1 and lvl < 5:
        for i in range(4):
            if lvl == 1 and i % 2:
                continue
            drums.add(t + i * BEAT, kick(), 0.55 * gv)
    if lvl >= 2 and lvl < 5:
        for i in range(8):
            drums.add(
                t + i * BEAT / 2 + (BEAT / 2 if False else 0),
                hat(open_=(i % 4 == 2)),
                (0.5 if i % 2 else 0.3) * gv,
                0.3,
            )
    if lvl >= 3 and lvl < 5:
        drums.add(t + BEAT, snare(), 0.26 * gv, -0.1)
        drums.add(t + 3 * BEAT, snare(), 0.26 * gv, -0.1)
    if lvl == 4:
        for i in range(16):
            drums.add(t + i * BEAT / 4, hat(), 0.18, -0.3)
    if lvl == 5:
        # a roll that tightens into the title cards
        k = b - 32
        steps = 8 if k == 0 else 16
        for i in range(steps):
            drums.add(t + i * BAR / steps, snare(), 0.10 + 0.22 * ((k * steps + i) / 32), 0.0)
    # A bell melody over the player
    if 16 <= b < 28:
        mel = [[74, None, 78, None], [73, None, 76, 78], [74, None, 71, None], [76, None, 73, None]][b % 4]
        for i, m in enumerate(mel):
            if m:
                bells.add(t + i * BEAT, bell(m, 2.4, 1.6), 0.07, 0.2)

# The wall: a riser into the title cards
fx.add(G1 - BAR * 2, riser(BAR * 2, 300, 9000), 0.32)
fx.add(G1 - 0.6, whoosh(0.7, 800, 8000), 0.25)

# Titles: wide, half-time, a bell on each line
fx.add(G1, boom(4.0, 70, 32), 1.1)
for m in [43, 50, 59, 62, 66, 69, 74]:
    pads.add(G1, pad_note(m, 7.6, 2600) * env_adsr(int(7.6 * SR), 0.05, 1.5, 0.75, 2.0), 0.11, rng.uniform(-0.6, 0.6))
bass.add(
    G1, np.sin(2 * np.pi * mtof(31) * np.arange(int(7 * SR)) / SR) * env_adsr(int(7 * SR), 0.01, 2.0, 0.6, 2.0), 0.35
)
for dt, m in [(0.4, 79), (2.4, 81), (4.4, 83), (4.9, 86)]:
    bells.add(at('titles', dt), bell(m, 3.5), 0.16, 0.15)
for i in range(6):
    drums.add(G1 + i * 1.18, kick(), 0.6)
fx.add(at('titles', 5.6), riser(1.4, 500, 9000, tone=False), 0.18)

# Outro: settles
fx.add(at('outro'), boom(4.5, 58, 30), 0.55)
for m in [50, 57, 62, 66, 69, 76]:
    pads.add(
        at('outro'), pad_note(m, 7.0, 1600) * env_adsr(int(7.0 * SR), 0.6, 1.0, 0.8, 3.5), 0.085, rng.uniform(-0.5, 0.5)
    )
bass.add(
    at('outro'),
    np.sin(2 * np.pi * mtof(38) * np.arange(int(6.5 * SR)) / SR) * env_adsr(int(6.5 * SR), 0.3, 1.0, 0.7, 3.0),
    0.3,
)
for dt, m in [(0.5, 74), (1.2, 78), (2.0, 81), (2.1, 86)]:
    bells.add(at('outro', dt), bell(m, 4.5, 1.8), 0.14, 0.2 * np.sin(dt * 3))

# ── Scene changes and the interface ───────────────────────────────────────────────────────────
for s in ev['scenes']:
    if s['name'] in ('intro', 'titles', 'outro'):
        continue
    fx.add(s['start'] - 0.35, whoosh(0.6, 400, 5000), 0.14, rng.uniform(-0.5, 0.5))
for e in ev['events']:
    t = e['t']
    if e.get('click') or e.get('down') or e.get('tick'):
        ui.add(t, click(2300), 0.33, 0.1)
    elif e.get('up'):
        ui.add(t, click(1900, 0.6), 0.25, 0.1)
    elif e.get('insert'):
        ui.add(t, click(3000, 0.7), 0.3)
        ui.add(t + 0.03, whoosh(0.25, 2000, 7000), 0.08)
    elif e.get('type'):
        ui.add(t, click(3400, 0.5), 0.28, rng.uniform(-0.2, 0.2))
    elif e.get('press'):
        ui.add(t, click(1600), 0.3)
# Saved: a small chime when a download lands
for name, dt in [('paste', 7.1), ('copied', 1.55)]:
    if name in scenes:
        bells.add(at(name, dt), bell(86, 1.8, 1.2, 2.0), 0.12, 0.2)
        bells.add(at(name, dt + 0.09), bell(93, 1.8, 1.2, 2.0), 0.08, -0.2)
if 'copied' in scenes:
    ui.add(at('copied', 1.2), thock(), 0.5)
if 'player' in scenes:
    for dt in (4.3, 11.9):  # subtitles heard, translation done
        bells.add(at('player', dt), bell(81, 1.6, 1.0, 2.0), 0.08, 0.3)


# ── Mix ───────────────────────────────────────────────────────────────────────────────────────
def board(*plugins):
    return pb.Pedalboard(list(plugins))


def run(bus, chain):
    return chain(bus.st().astype(np.float32), SR)


music_rev = board(pb.Reverb(room_size=0.82, damping=0.5, wet_level=0.32, dry_level=0.8, width=1.0))
pads_o = run(
    pads, board(pb.HighpassFilter(90), pb.Reverb(room_size=0.9, damping=0.6, wet_level=0.45, dry_level=0.7, width=1.0))
)
arp_o = run(
    arp,
    board(
        pb.HighpassFilter(200),
        pb.Delay(delay_seconds=BEAT * 0.75, feedback=0.32, mix=0.28),
        pb.Reverb(room_size=0.7, wet_level=0.3, dry_level=0.8),
    ),
)
bell_o = run(
    bells,
    board(
        pb.Delay(delay_seconds=BEAT * 1.5, feedback=0.25, mix=0.2),
        pb.Reverb(room_size=0.9, damping=0.4, wet_level=0.5, dry_level=0.7, width=1.0),
    ),
)
drums_o = run(
    drums,
    board(
        pb.Compressor(threshold_db=-14, ratio=3, attack_ms=5, release_ms=80),
        pb.Reverb(room_size=0.35, wet_level=0.12, dry_level=0.95),
    ),
)
fx_o = run(fx, board(pb.Reverb(room_size=0.85, wet_level=0.35, dry_level=0.8, width=1.0)))
ui_o = run(ui, board(pb.Reverb(room_size=0.25, wet_level=0.12, dry_level=0.95)))
bass_o = run(bass, board(pb.LowpassFilter(900)))

# Sidechain: everything musical ducks a little under each kick
duck = np.ones(N)
klen = int(0.3 * SR)
shape = 1 - 0.45 * np.exp(-np.arange(klen) / SR * 12)
for b in range(BARS):
    if intensity(b) >= 5:
        continue
    for i in range(4):
        if intensity(b) == 1 and i % 2:
            continue
        j = int((bar_t(b) + i * BEAT) * SR)
        if j < N:
            duck[j : j + klen] = np.minimum(duck[j : j + klen], shape[: max(0, min(klen, N - j))])
duck = duck.astype(np.float32)

music = (pads_o * 1.0 + arp_o * 0.9 + bell_o * 1.0 + bass_o * 1.0) * duck + drums_o * 0.9 + fx_o * 1.0
mix = music + ui_o * 0.9
# The fade at the very end
fade = np.ones(N, dtype=np.float32)
fl = int(2.5 * SR)
fade[-fl:] = np.linspace(1, 0, fl) ** 1.5
mix *= fade
master = board(
    pb.HighpassFilter(28),
    pb.LowpassFilter(16000),
    pb.Compressor(threshold_db=-18, ratio=2.0, attack_ms=15, release_ms=200),
)
# Level: aim the loud part near -14 LUFS (approximated by RMS)
rms = np.sqrt(np.mean(mix[:, int(G0 * SR) : int(G1 * SR)] ** 2))
mix *= (10 ** (-19 / 20)) / max(rms, 1e-6)
out = master(mix.astype(np.float32), SR)
out = np.tanh(out * 1.3) / 1.3
out *= 0.84 / np.abs(out).max()

sf.write(OUT, out.T, SR, subtype='PCM_24')
print('wrote', OUT, out.shape[1] / SR, 's, peak', float(np.abs(out).max()))

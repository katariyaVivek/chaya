"""A tour of Chaya for Windows, with a screenshot of the whole screen at each step.

CI installs the app from its installer and runs this on a Windows machine (`desktop.yml`, job `tour`), so what
the app looks like there can be seen rather than guessed: where the page sits, fonts, the title bar, a real
lookup. It drives the window's own content by running script in it, and photographs the screen, the browser's
page and Windows' own frame included.

Two ways in:
- `--via devtools` (Windows): starts the app with WebView2's DevTools port (9333) open and speaks the DevTools
  protocol to the window. The port is opened by `WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS`, or, for an app run
  elevated as on CI, where WebView2 ignores that variable, by the machine's WebView2 policy (`desktop.yml`).
  msedgedriver cannot be used: it opens the port through those variables.
- `--via webdriver` (Linux): `tauri-driver` with WebKitWebDriver starts the app, for trying the tour here.

A step that cannot be done (a site that refuses a data centre, a lookup that times out) is noted and the tour
goes on; local step failures and an app that cannot start fail the tour. What each step saw goes into `steps.json`
beside the pictures.

    python tour.py --app PATH --out FOLDER [--via devtools|webdriver] [--sites sites.json] [--seed]

`--sites` swaps the internet's addresses for others (a local test site, when trying the tour off Windows). `--seed`
puts two saved videos in place before the app starts (`fixtures/`: a 30-second clip with its English subtitles, and
the JFK sample whisper.cpp ships, with none but with three chapters, as a site would have named them; and their
entries in the Downloads list), for the player's step, for making subtitles on the PC, and for the chapters. It writes into the person's own Downloads folder and Chaya's own
data folder, so only on a machine kept for the tour (CI's).
"""

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

FIXTURES = Path(__file__).parent / 'fixtures'
CLIP = 'A walk in the park'
# 11 seconds of a speech, with no subtitles: Chaya makes them.
SPEECH = 'Ask not'

SITES = {
    # A short, old, public video: the first one uploaded to YouTube.
    'youtube': 'https://www.youtube.com/watch?v=jNQXAC9IVRw',
    # A public Pinterest pin, as the phone's link tests have it.
    'pin': 'https://www.pinterest.com/pin/664281013778109217/',
    'page': 'https://en.wikipedia.org/wiki/Cat',
    # A page with a video in a <video> element, and ads.
    'video_page': 'https://www.w3schools.com/html/html5_video.asp',
    'news': 'https://www.theguardian.com/international',
}

# Local steps that do not depend on the live internet; any `failed` record for one fails the tour.
LOCAL_STEPS = frozenset({
    'player',
    'chapters',
    'restored-tab',
    'ai-model',
    'translated',
    'highlights',
    'clips',
    'exported',
    'export-options',
    'subtitles-fixed',
    'own-video',
    'search-lines',
    'back-from-downloads',
    'night',
    'maximize',
    'closed',
    'downloads-narrowed',
    'downloads-grid',
})

# Where the window's chrome is, in CSS pixels ([left, top, right, bottom]): the first tab and Back start at one edge;
# the open side sheet's top is the page frame's, and the page ends at its edge (page_to_sheet 0, never below); a page's
# notice is inside the address field; Settings is in the title bar.
LAYOUT = (
    "const r = (s) => { const e = document.querySelector(s); if (!e || e.hidden || !e.getClientRects().length) return null;"
    " const b = e.getBoundingClientRect(); return [b.left, b.top, b.right, b.bottom].map(Math.round); };"
    " const sheet = ['settings-panel', 'shield-panel', 'media-panel'].map((id) => document.getElementById(id)).find((e) => !e.hidden);"
    " const placed = (document.getElementById('page').dataset.placed ?? '').split(' ').map(Number);"
    " return { tab: r('#tabstrip .tab'), back: r('#page-back'), bar: r('header.top'), frame: r('.page-frame'),"
    " settings: r('#settings-button'), sheet: sheet ? r('#' + sheet.id) : null,"
    " notice_in_field: !!document.querySelector('.urlbar__field > #page-notice:not([hidden])'),"
    " page_to_sheet: sheet && placed.length === 4 ? Math.round(sheet.getBoundingClientRect().left - placed[0] - placed[2]) : null }"
)


def screenshot(path):
    """The whole screen, as the person would see it."""
    try:
        from PIL import ImageGrab
        ImageGrab.grab(all_screens=True).save(path)
        return
    except Exception:
        pass
    # Off Windows, without Pillow's screen grab.
    subprocess.run(['import', '-window', 'root', str(path)], check=True)


class WebDriverWindow:
    """The window's content through WebDriver (`tauri-driver`, which starts the app)."""

    def __init__(self, app, address='http://127.0.0.1:4444'):
        from selenium import webdriver
        from selenium.common.exceptions import WebDriverException
        from selenium.webdriver.common.options import ArgOptions

        options = ArgOptions()
        options.set_capability('browserName', 'wry')
        options.set_capability('tauri:options', {'application': os.path.abspath(app)})
        self.driver = None
        last = None
        for _ in range(10):
            try:
                self.driver = webdriver.Remote(command_executor=address, options=options)
                break
            except WebDriverException as e:
                last = e
                time.sleep(3)
        if self.driver is None:
            raise RuntimeError(f'The app could not be started: {last}')

    def run(self, script):
        return self.driver.execute_script(script)

    def close(self):
        self.driver.quit()


class DevToolsWindow:
    """The window's content through WebView2's DevTools port, opened by starting the app with it."""

    PORT = 9333

    def __init__(self, app, out):
        import websocket  # websocket-client

        if os.name == 'nt':
            # The runner's own console stays open on the desktop; out of the pictures with it.
            subprocess.run(['powershell', '-NoProfile', '-Command', '(New-Object -ComObject Shell.Application).MinimizeAll()'])
            time.sleep(1)
        env = dict(os.environ, WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS=f'--remote-debugging-port={self.PORT}')
        self.log = open(out / 'app.log', 'w', encoding='utf-8')
        self.process = subprocess.Popen([app], env=env, stdout=self.log, stderr=subprocess.STDOUT)
        target, targets = None, []
        for _ in range(45):
            if self.process.poll() is not None:
                break
            try:
                with urllib.request.urlopen(f'http://127.0.0.1:{self.PORT}/json/list', timeout=2) as answer:
                    targets = json.load(answer)
                # The window's own content; the browser's page, when one is open, is another target.
                target = next((t for t in targets if t.get('type') == 'page' and 'tauri.localhost' in t.get('url', '')), None)
                if target:
                    break
            except OSError:
                pass
            time.sleep(1)
        if not target:
            self.why_not(out, targets)
            self.process.kill()
            raise RuntimeError('The app never opened its DevTools port; see app.log, processes.txt and no-port.png.')
        self.socket = websocket.create_connection(target['webSocketDebuggerUrl'], timeout=30, suppress_origin=True)
        self.next_id = 0

    def why_not(self, out, targets):
        """What there is to see when the port never opens: the app, the browser processes it started and their
        command lines, the screen."""
        lines = [f'app: {"still running" if self.process.poll() is None else f"ended with {self.process.returncode}"}',
                 f'targets: {json.dumps(targets)}']
        if os.name == 'nt':
            query = ("Get-CimInstance Win32_Process | Where-Object { $_.Name -match 'chaya|msedgewebview2' } | "
                     "ForEach-Object { \"$($_.ProcessId) $($_.Name) $($_.CommandLine)\" }")
            done = subprocess.run(['powershell', '-NoProfile', '-Command', query], capture_output=True, text=True)
            lines.append(done.stdout + done.stderr)
        (out / 'processes.txt').write_text('\n'.join(lines), encoding='utf-8')
        print('\n'.join(lines)[:4000], flush=True)
        try:
            screenshot(out / 'no-port.png')
        except Exception:
            pass

    def send(self, method, params, socket=None):
        """Sends one DevTools command (to the window, unless another target's `socket` is given); its result."""
        socket = socket or self.socket
        self.next_id += 1
        socket.send(json.dumps({'id': self.next_id, 'method': method, 'params': params}))
        while True:
            answer = json.loads(socket.recv())
            if answer.get('id') == self.next_id:
                return answer.get('result', {})

    def run(self, script, socket=None, gesture=False):
        expression = f'(function () {{ {script} }})()'
        params = {'expression': expression, 'returnByValue': True, 'userGesture': gesture}
        result = self.send('Runtime.evaluate', params, socket)
        if 'exceptionDetails' in result:
            raise RuntimeError(result['exceptionDetails'].get('exception', {}).get('description', 'script failed'))
        return result.get('result', {}).get('value')

    def run_in_page(self, script, gesture=False):
        """Runs `script` in the browser's page, which is a DevTools target of its own; None with no page open.
        `gesture`: as if the person had just clicked, which fullscreen asks for."""
        import websocket

        with urllib.request.urlopen(f'http://127.0.0.1:{self.PORT}/json/list', timeout=2) as answer:
            targets = json.load(answer)
        target = next((t for t in targets if t.get('type') == 'page' and 'tauri.localhost' not in t.get('url', '')), None)
        if not target:
            return None
        socket = websocket.create_connection(target['webSocketDebuggerUrl'], timeout=10, suppress_origin=True)
        try:
            return self.run(script, socket, gesture)
        finally:
            socket.close()

    def press(self, key, code):
        """Presses `key` in the window as the keyboard would, so WebView2's own keys see it too."""
        for kind in ('rawKeyDown', 'keyUp'):
            self.send('Input.dispatchKeyEvent', {'type': kind, 'key': key, 'code': key, 'windowsVirtualKeyCode': code})

    def close(self):
        try:
            self.socket.close()
        finally:
            self.process.kill()
            self.log.close()


class Tour:
    def __init__(self, window, out):
        self.window = window
        self.out = out
        self.steps = []

    def settle(self, seconds=2):
        """Waits for finite running CSS animations/transitions and two animation frames to commit."""
        if self.window is None:
            return
        try:
            self.js(
                "window.__tourSettled = false;"
                " const done = () => requestAnimationFrame(() => requestAnimationFrame(() => (window.__tourSettled = true)));"
                " const anims = typeof document.getAnimations === 'function'"
                "   ? document.getAnimations().filter((a) => a.playState === 'running'"
                "       && Number.isFinite(a.effect?.getComputedTiming?.().duration))"
                "   : [];"
                " Promise.allSettled(anims.map((a) => a.finished)).then(done);"
                " return 1"
            )
        except Exception:
            return
        self.wait(lambda: self.js("return window.__tourSettled"), seconds, every=0.05)

    def shot(self, name, **seen):
        path = self.out / f'{len(self.steps) + 1:02d}-{name}.png'
        self.settle()
        screenshot(path)
        self.steps.append({'step': name, 'picture': path.name, **seen})
        print(f'{path.name}: {json.dumps(seen, ensure_ascii=False)}', flush=True)

    def failed(self, name, error):
        self.steps.append({'step': name, 'failed': str(error).splitlines()[0][:300]})
        print(f'{name}: failed: {error}', flush=True)
        try:
            self.shot(f'{name}-failed')
        except Exception:
            pass

    def js(self, script, gesture=False):
        if gesture and isinstance(self.window, DevToolsWindow):
            return self.window.run(script, gesture=True)
        return self.window.run(script)

    def press_in_player(self, key):
        """A key pressed in the player, as the keyboard sends it there."""
        self.js("document.getElementById('player-video').dispatchEvent(new KeyboardEvent('keydown',"
                f" {{key: {json.dumps(key)}, bubbles: true, cancelable: true}})); return 1")

    def click(self, selector, index=0):
        """Clicks what `selector` finds (the `index`th); false when there is nothing there."""
        return self.js(f"const e = document.querySelectorAll({json.dumps(selector)})[{index}]; if (!e) return false; e.click(); return true;")

    def wait(self, condition, seconds, every=0.5):
        """Waits until `condition()` is truthy; returns its last value."""
        end = time.monotonic() + seconds
        value = None
        while time.monotonic() < end:
            try:
                value = condition()
            except Exception:
                value = None
            if value:
                return value
            time.sleep(every)
        return value

    def type_address(self, text):
        """What typing an address and pressing Enter does: the bar's form is submitted with it."""
        self.js(
            "const field = document.getElementById('address'); field.focus(); "
            f"field.value = {json.dumps(text)}; field.dispatchEvent(new Event('input')); "
            "document.getElementById('address-form').requestSubmit(); return true;"
        )

    def card_text(self):
        return self.js("const c = document.querySelector('#result .card'); return c ? c.innerText : '';")


def seed_saved_videos():
    """The tour's clips in Downloads, the first with its subtitles, each listed as a finished download in Chaya's data
    folder (as the app keeps them: `downloads.json` in %APPDATA%\\com.chaya.desktop). Their numbers."""
    clip = seed_saved_video(CLIP, [f'{CLIP}.en.srt'])
    speech = seed_saved_video(SPEECH, [])
    seed_chapters(speech)
    return clip, speech


# The JFK sample's chapters, as YouTube would list them from times in its description (milliseconds).
CHAPTERS = [
    {'start': 0, 'end': 3_000, 'title': 'And so'},
    {'start': 3_000, 'end': 7_500, 'title': 'Ask not'},
    {'start': 7_500, 'end': 11_000, 'title': 'Ask what you can do'},
]


def seed_chapters(id):
    """Chapters kept for download `id`, as the app keeps them when it saves a video that has some (`videos/ID.json`)."""
    folder = data_folder() / 'videos'
    folder.mkdir(parents=True, exist_ok=True)
    (folder / f'{id}.json').write_text(json.dumps({'chapters': CHAPTERS}), encoding='utf-8')


def data_folder():
    """Chaya's data folder, made if it is not there yet."""
    if os.name == 'nt':
        data = Path(os.environ['APPDATA']) / 'com.chaya.desktop'
    else:
        data = Path(os.environ.get('XDG_DATA_HOME', Path.home() / '.local' / 'share')) / 'com.chaya.desktop'
    data.mkdir(parents=True, exist_ok=True)
    return data


def seed_tabs(url):
    """A tab kept from a last run, as the app keeps them (`tabs.json`): shown in the strip, its page not made until it
    is clicked."""
    (data_folder() / 'tabs.json').write_text(json.dumps([{'url': url, 'title': 'Kept from the last run'}]),
                                             encoding='utf-8')


def seed_saved_video(clip, beside):
    """`clip`.mp4 and the files `beside` it in Downloads, and listed as a finished download; its number."""
    downloads = Path.home() / 'Downloads'
    data = data_folder()
    downloads.mkdir(parents=True, exist_ok=True)
    video = downloads / f'{clip}.mp4'
    for name in (f'{clip}.mp4', *beside):
        (downloads / name).write_bytes((FIXTURES / name).read_bytes())
    store = data / 'downloads.json'
    listed = json.loads(store.read_text(encoding='utf-8')) if store.exists() else []
    task = json.loads((FIXTURES / 'saved-video.json').read_text(encoding='utf-8'))
    size = video.stat().st_size
    task.update(id=max([t['id'] for t in listed] + [0]) + 1, title=clip, path=str(video), done=size, total=size,
                added=int(time.time()) - 60, ended=int(time.time()) - 60)
    store.write_text(json.dumps(listed + [task]), encoding='utf-8')
    return task['id']


def watch(tour, id):
    """A saved video opens in Chaya's player and plays with its subtitles, drawn over it and listed beside it;
    clicking a line plays from there; F fills the window; closed and opened again, it starts where it stopped."""
    row = f'#download-list .row[data-id="{id}"] .row__title'
    video = "document.getElementById('player-video')"
    # As a click: a video starts playing on its own only after one.
    tour.js(f"document.querySelector('{row}').click(); return 1", gesture=True)
    tour.wait(lambda: not tour.js("return document.getElementById('player').hidden"), 10)
    playing = tour.wait(lambda: tour.js(f"return {video}.currentTime > 1.5"), 20)
    caption = tour.wait(lambda: tour.js("const c = document.getElementById('player-caption');"
                                        " return c.hidden ? '' : c.textContent"), 10)
    lines = tour.js("return [...document.querySelectorAll('#player-lines .player__line')].map(l => l.innerText)")
    tour.shot('player', playing=bool(playing), caption=caption, lines=len(lines or []),
              subtitles=tour.js("return document.getElementById('player-subtitles').innerText"),
              error=tour.js(f"return {video}.error ? {video}.error.message || String({video}.error.code) : ''"))

    # The line at 9 seconds, clicked: the video plays from there, the line marked as the one on show.
    tour.js("document.querySelectorAll('#player-lines .player__line')[2].click(); return 1", gesture=True)
    sought = tour.wait(lambda: tour.js(f"const t = {video}.currentTime; return t >= 9 && t < 13 ? t : 0"), 10)
    tour.wait(lambda: tour.js(
        "return !!document.querySelector('#player-lines [aria-current=\"true\"]')"
        " && !!document.getElementById('player-caption').textContent"), 10)
    tour.shot('player-line-clicked', at=sought, current=tour.js(
        "return document.querySelector('#player-lines [aria-current=\"true\"]')?.innerText ?? ''"),
        caption=tour.js("return document.getElementById('player-caption').textContent"))

    tour.press_in_player('f')
    tour.wait(lambda: tour.js("return document.getElementById('player').classList.contains('player--full')"), 5)
    tour.shot('player-full-window', full=tour.js("return document.getElementById('player').classList.contains('player--full')"))
    tour.press_in_player('Escape')
    tour.press_in_player('Escape')
    closed = tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)

    # Opened again, it starts where it stopped, and says so.
    saved = data_folder() / 'videos' / f'{id}.json'
    tour.wait(lambda: saved.exists() and (json.loads(saved.read_text(encoding='utf-8')).get('start') or 0) > 0, 5)
    tour.js(f"document.querySelector('{row}').click(); return 1", gesture=True)
    resumed = tour.wait(lambda: tour.js("const r = document.getElementById('player-resumed');"
                                        " return r.hidden ? '' : r.innerText"), 15)
    at = tour.js(f"return {video}.currentTime")
    tour.shot('player-resumed', closed=bool(closed), resumed=resumed, at=at)
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def make_subtitles(tour, id):
    """Subtitles made on the PC: Cohere Transcribe Nano picked in Settings › Speech recognition (fetched from Hugging
    Face the first time), then Make subtitles on a saved speech with none. What it heard is listed beside the video."""
    tour.click('#settings-button')
    available = tour.wait(lambda: not tour.js("return document.getElementById('settings-speech').hidden"), 10)
    tour.js("[...document.querySelectorAll('#speech-models .model__pick')]"
            ".find(b => b.innerText.startsWith('Cohere Transcribe Nano'))?.click(); return 1")
    tour.wait(lambda: tour.js(
        "return [...document.querySelectorAll('#speech-models .model__pick')]"
        ".some(b => b.innerText.startsWith('Cohere Transcribe Nano') && b.getAttribute('aria-pressed') === 'true')"), 5)
    tour.shot('speech-settings', available=bool(available), models=tour.js(
        "return [...document.querySelectorAll('#speech-models .model')].map(m => m.innerText.replace(/\\n/g, ' | '))"))
    tour.click('#settings-button')

    tour.js(f"document.querySelector('#download-list .row[data-id=\"{id}\"] .row__title').click(); return 1", gesture=True)
    # No subtitles yet: the transcript's one action is to make them.
    tour.wait(lambda: tour.js("return !document.getElementById('player-none').hidden"
                              " && !document.getElementById('player-make-first').hidden"), 15)
    tour.shot('no-subtitles-yet', transcript=tour.js("return document.getElementById('panel-transcript').innerText"))
    tour.click('#player-make-first')
    making = "const m = document.getElementById('player-making'); return m.hidden ? '' : m.innerText"
    tour.wait(lambda: 'Fetching' in (tour.js(making) or '') or 'Making' in (tour.js(making) or ''), 30)
    tour.shot('making-subtitles', making=tour.js(making))
    # Made (its lines listed; the note goes after a few seconds), or failed (the note offers Try again).
    finished = "return document.querySelectorAll('#player-lines .player__line').length > 0" \
               " || (document.getElementById('player-making').innerText || '').includes('Try again')"
    tour.wait(lambda: tour.js(finished), 300, every=2)
    lines = tour.js("return [...document.querySelectorAll('#player-lines .player__line')].map(l => l.innerText)")
    heard = ' '.join(lines or []).lower()
    tour.shot('subtitles-made', making=tour.js(making), lines=lines,
              ask_not='ask not what your country can do for you' in heard,
              head=tour.js("return document.getElementById('player-lines-head').textContent"),
              subtitles=tour.js("return document.getElementById('player-subtitles').innerText"))
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def restored_tab(tour):
    """The tab kept from the last run (`seed_tabs`), clicked: its page is made then, and the app still answers. Made in
    a synchronous command, WebView2 waited for the window's thread, which was waiting for it: Chaya froze. Once settled,
    the page is as wide as the window last placed it (made while the sidebar slid, it kept its first, narrower place)."""
    tour.wait(lambda: tour.js("return document.querySelectorAll('#tabstrip .tab').length") >= 1, 10)
    tabs = tour.js("return [...document.querySelectorAll('#tabstrip .tab')].map(t => t.innerText.trim())")
    tour.click('#tabstrip .tab .tab__title', 0)
    tour.wait(lambda: tour.js("return document.body.classList.contains('browsing') && !!document.getElementById('address').value"), 15)
    tour.js("window.__answered = null; window.__TAURI__.core.invoke('list_tabs')"
            ".then(v => (window.__answered = v)); return 1")
    answered = tour.wait(lambda: tour.js("return window.__answered"), 20)
    page_width = placed_width = page_gap = None
    if hasattr(tour.window, 'run_in_page'):
        # Against where the window last asked for the page, not the room beside the sidebar: the panel of what was
        # found may open over part of that. Waited for, as the page glides aside for it.
        def gap():
            nonlocal page_width, placed_width
            page_width = tour.window.run_in_page("return innerWidth")
            placed_width = tour.js("return Number((document.getElementById('page').dataset.placed ?? '').split(' ')[2])")
            both = all(isinstance(w, (int, float)) and w for w in (page_width, placed_width))
            return round(placed_width - page_width) if both else None

        tour.settle()
        tour.wait(lambda: (found := gap()) is not None and abs(found) <= 2, 10)
        page_gap = gap()
    tour.shot('restored-tab', tabs=tabs, answers=bool(answered), shown=(answered or {}).get('active'),
              address=tour.js("return document.getElementById('address').value"),
              page_width=page_width, placed_width=placed_width, page_gap=page_gap)
    tour.click('#place-home')
    tour.wait(lambda: tour.js("return !document.body.classList.contains('browsing')"), 10)


def poster_steps(tour):
    """For each saved video: whether the app serves its poster, and if not, how far a frame of it gets in the window
    (the video loads, seeks, is drawn, and the canvas can be read), as the window makes posters."""
    tour.js("""
      window.__posterSteps = null;
      const file = (name) => window.__TAURI__.core.convertFileSrc(name, 'chaya-file');
      const ids = [...document.querySelectorAll('#download-list .row')].map((r) => r.dataset.id);
      Promise.all(ids.map(async (id) => {
        const served = await new Promise((ok) => {
          const img = new Image();
          img.onload = () => ok('served');
          img.onerror = () => ok('not served');
          img.src = file(`poster-${id}`);
        });
        if (served === 'served') return [id, served];
        const video = document.createElement('video');
        video.muted = true; video.preload = 'auto'; video.crossOrigin = 'anonymous';
        const step = (event) => new Promise((ok, no) => {
          video.addEventListener(event, ok, { once: true });
          video.addEventListener('error', () => no(`error ${video.error?.code}: ${video.error?.message}`), { once: true });
          setTimeout(() => no(`no ${event} in 15 s`), 15000);
        });
        try {
          video.src = file(String(id));
          await step('loadedmetadata');
          if (!video.videoWidth) return [id, served, 'no picture in it'];
          video.currentTime = Math.min(30, (video.duration || 10) / 10);
          await step('seeked');
          const canvas = document.createElement('canvas');
          canvas.width = 64; canvas.height = 36;
          canvas.getContext('2d').drawImage(video, 0, 0, 64, 36);
          canvas.toDataURL('image/jpeg');
          return [id, served, 'a frame can be taken'];
        } catch (e) {
          return [id, served, String(e)];
        }
      })).then((steps) => (window.__posterSteps = steps));
      return 1""")
    return tour.wait(lambda: tour.js("return window.__posterSteps"), 40)


class StandInService:
    """An OpenAI-compatible service on this machine, for Settings › AI model's Test: it lists one model, answers
    every question with the JSON Test asks for, and keeps the keys it was sent."""

    def __init__(self):
        import http.server
        import threading

        keys = self.keys = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def answer(self, body):
                data = json.dumps(body).encode()
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                keys.append(self.headers.get('Authorization'))
                self.answer({'data': [{'id': 'stand-in-model'}, {'id': 'text-embedding-stand-in'}]})

            def do_POST(self):
                keys.append(self.headers.get('Authorization'))
                asked = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))) or b'{}')
                question = (asked.get('messages') or [{}])[-1].get('content', '')
                if 'best highlights' in question:
                    reply = json.dumps({'highlights': [
                        {'from': 1, 'to': 2, 'title': 'Into the park', 'reason': 'Where the walk begins.', 'score': 8},
                        {'from': 6, 'to': 7, 'title': 'The end of the walk', 'reason': 'A quiet close.', 'score': 7},
                    ]})
                elif 'Translate these lines' in question:
                    # Each line asked for, by its number: "12: text" becomes {"n": 12, "text": "FR text"}.
                    # The list ends at a blank line; a note on which lines are one sentence can follow it.
                    wanted = question.split('and no others:\n', 1)[1].split('\n\n', 1)[0].splitlines()
                    lines = [{'n': int(l.split(':', 1)[0]), 'text': 'FR ' + l.split(':', 1)[1].strip()} for l in wanted if ':' in l]
                    reply = json.dumps({'lines': lines})
                else:
                    reply = '{"ok": true, "word": "Chaya"}'
                self.answer({'choices': [{'message': {'role': 'assistant', 'content': reply}}]})

        self.server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.address = f'http://127.0.0.1:{self.server.server_address[1]}/v1'
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


def ai_model(tour, clip):
    """Settings › AI model with a service on this machine: its address, a key (kept by Windows Credential Manager),
    a model from its list, and Test. The service must get the key; ai.json must not hold it. The key is removed after."""
    key = 'chaya-tour-key-123'
    set_field = "const e = document.getElementById({}); e.value = {}; e.dispatchEvent(new Event('change')); return 1"
    settings_open = False
    popover_open = False
    with StandInService() as service:
        try:
            tour.click('#settings-button')
            settings_open = True
            tour.wait(lambda: tour.js("return document.getElementById('ai-service').options.length > 1"), 10)
            tour.js(set_field.format(json.dumps('ai-service'), json.dumps('custom')))
            tour.wait(lambda: (tour.js("return document.getElementById('ai-service-picker')?.innerText ?? ''") or 'None') != 'None', 10)
            tour.js(set_field.format(json.dumps('ai-address'), json.dumps(service.address)))
            tour.js(f"document.getElementById('ai-key').value = {json.dumps(key)}; document.getElementById('ai-key-save').click(); return 1")
            tour.wait(lambda: 'Credential Manager' in (tour.js("return document.getElementById('ai-key-note').innerText") or ''), 10)
            listed = tour.wait(lambda: tour.js("return [...document.getElementById('ai-models').options].map(o => o.value)"), 10)
            tour.js(set_field.format(json.dumps('ai-model'), json.dumps('stand-in-model')))
            tour.click('#ai-test')
            # Its answer, or why there is none: anything but "Asking…".
            answered = "const n = document.getElementById('ai-note').textContent; return n.startsWith('Asking') ? '' : n"
            note = tour.wait(lambda: tour.js(answered), 20)
            tour.js("document.getElementById('settings-ai').scrollIntoView(); return 1")
            kept = (Path(os.environ['APPDATA']) / 'com.chaya.desktop' / 'ai.json') if os.name == 'nt' else None
            in_file = kept.read_text(encoding='utf-8') if kept and kept.exists() else ''
            tour.shot('ai-model', note=note, models=listed, key_note=tour.js("return document.getElementById('ai-key-note').innerText"),
                      key_sent=service.keys.count(f'Bearer {key}'), asked=len(service.keys),
                      key_in_ai_json=key in in_file, ai_json=in_file.replace('\n', ' '))
            # The service's drop-down is Chaya's own (chaya-picker.js): its button shows the choice, and its list opens over
            # the panel, solid and in the theme's colours, the choice checked.
            tour.click('#ai-service-picker')
            popover_open = True
            tour.wait(lambda: tour.js("return document.getElementById('ai-service-list')?.matches(':popover-open') ?? false"), 5)
            tour.shot('ai-service-list', button=tour.js("return document.getElementById('ai-service-picker')?.innerText ?? ''"),
                      open=tour.js("return document.getElementById('ai-service-list')?.matches(':popover-open') ?? false"),
                      choices=tour.js("return [...document.querySelectorAll('#ai-service-list .picker__option')].map(o => o.textContent)"),
                      checked=tour.js("return document.querySelector('#ai-service-list [aria-selected=\"true\"]')?.textContent ?? ''"),
                      colours=tour.js("const l = document.getElementById('ai-service-list'); const c = getComputedStyle(l);"
                                      " return c ? [c.backgroundColor, getComputedStyle(l.firstElementChild ?? l).color] : []"))
            tour.js("document.getElementById('ai-service-list')?.hidePopover(); return 1")
            popover_open = False
            tour.click('#settings-button')
            settings_open = False
            try:
                translate(tour, clip)
            except Exception as e:
                tour.failed('translated', e)
            try:
                find_highlights(tour, clip)
            except Exception as e:
                tour.failed('highlights', e)
            try:
                make_clips(tour, clip)
            except Exception as e:
                tour.failed('clips', e)
            try:
                export_clips(tour, clip)
            except Exception as e:
                tour.failed('exported', e)
                tour.press_in_player('Escape')
                tour.press_in_player('Escape')
                tour.press_in_player('Escape')
            try:
                export_options(tour, clip)
            except Exception as e:
                tour.failed('export-options', e)
            try:
                fix_subtitles(tour, clip)
            except Exception as e:
                tour.failed('subtitles-fixed', e)
                tour.press_in_player('Escape')
                tour.press_in_player('Escape')
        finally:
            removed = False
            try:
                if popover_open:
                    tour.js("document.getElementById('ai-service-list')?.hidePopover(); return 1")
                    popover_open = False
                if not settings_open:
                    tour.click('#settings-button')
                    settings_open = True
                    tour.wait(
                        lambda: 'Credential Manager' in (tour.js("return document.getElementById('ai-key-note').innerText") or ''),
                        10,
                    )
                # The key out of Credential Manager again, and no service chosen.
                tour.js("document.querySelector('#ai-key-note .ai__link')?.click(); return 1")
                removed = bool(tour.wait(
                    lambda: 'Credential Manager' not in (tour.js("return document.getElementById('ai-key-note').innerText") or ''),
                    10,
                ))
                tour.js(set_field.format(json.dumps('ai-service'), json.dumps('')))
            finally:
                tour.steps.append({'step': 'ai-key-removed', 'removed': removed})
                print(f'ai: key removed {removed}', flush=True)
                if settings_open:
                    try:
                        tour.click('#settings-button')
                    except Exception:
                        pass


def translate(tour, clip):
    """The clip's English subtitles translated into French by the stand-in service: listed beside the English, shown,
    and saved next to the video."""
    tour.js(f"document.querySelector('#download-list .row[data-id=\"{clip}\"] .row__title').click(); return 1", gesture=True)
    tour.wait(lambda: tour.js("return !document.getElementById('player').hidden"), 10)
    tour.click('#tab-subtitles')
    tour.wait(lambda: not tour.js("return document.getElementById('player-translate-box').hidden"), 15)
    tour.js("const s = document.getElementById('player-translate-to'); s.value = 'fr'; s.dispatchEvent(new Event('change')); return 1")
    tour.click('#player-translate')
    shown = "return document.getElementById('player-subtitles').innerText"
    tour.wait(lambda: 'French' in (tour.js(shown) or ''), 60)
    srt = Path.home() / 'Downloads' / f'{CLIP}.fr.srt'
    tour.wait(lambda: srt.exists() and bool(tour.js("return document.querySelector('#player-lines .player__line')?.innerText")), 15)
    tour.shot('translated', card=tour.js("return document.getElementById('player-translating-text').textContent"),
              subtitles=tour.js(shown), head=tour.js("return document.getElementById('player-lines-head').textContent"),
              first=tour.js("return document.querySelector('#player-lines .player__line')?.innerText"),
              file=srt.exists(), file_start=srt.read_text(encoding='utf-8')[:80] if srt.exists() else '')
    # Both at once: the original with its translation, at a moment with a line.
    tour.js("[...document.querySelectorAll('#player-second button')].find(b => b.textContent === 'English')?.click(); return 1")
    tour.js("const v = document.getElementById('player-video'); v.pause(); v.currentTime = 2; return 1")
    tour.wait(lambda: tour.js(
        "return !!document.getElementById('player-caption-top').textContent"
        " && !!document.getElementById('player-caption-under').textContent"), 10)
    tour.shot('two-languages', top=tour.js("return document.getElementById('player-caption-top').textContent"),
              under=tour.js("return document.getElementById('player-caption-under').textContent"),
              versions=tour.js("return document.getElementById('player-versions').innerText"),
              styles=tour.js("return document.querySelectorAll('#player-styles .styles__lang').length"))
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def find_highlights(tour, clip):
    """The clip's highlights found by the stand-in service: listed with their times, marked on the seek bar, and the
    second played from its start when clicked."""
    tour.js(f"document.querySelector('#download-list .row[data-id=\"{clip}\"] .row__title').click(); return 1", gesture=True)
    tour.wait(lambda: tour.js("return !document.getElementById('player').hidden"), 10)
    tour.click('#tab-highlights')
    tour.wait(lambda: not tour.js("return document.getElementById('player-find-row').hidden"), 15)
    tour.click('#player-find')
    found = "return [...document.querySelectorAll('#player-highlights .highlight')].map(h => h.innerText.replace(/\\n/g, ' | '))"
    tour.wait(lambda: tour.js(found), 30)
    tour.js("document.querySelectorAll('#player-highlights .highlight')[1]?.click(); return 1")
    tour.wait(lambda: tour.js(
        "return document.getElementById('player-video').currentTime >= 15"
        " && document.querySelectorAll('#player-marks .controls__mark').length > 0"), 10)
    tour.shot('highlights', found=tour.js(found),
              head=tour.js("return document.getElementById('player-highlights-head').textContent"),
              marks=tour.js("return document.querySelectorAll('#player-marks .controls__mark').length"),
              playing_from=tour.js("return Math.round(document.getElementById('player-video').currentTime)"))
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def make_clips(tour, clip):
    """Lines 2 to 4 chosen in the transcript (a click, then a Shift-click) and made into a clip with Ctrl+B; its end
    dragged on the timeline near line 5's end, where it snaps; its start moved a line with the arrow key; renamed; the
    timeline's picture track filled with frames and its sound read by the engine's ffmpeg (kept as videos/ID.peaks);
    the highlights added to the clips; all kept in the video's file."""
    tour.js(f"document.querySelector('#download-list .row[data-id=\"{clip}\"] .row__title').click(); return 1", gesture=True)
    tour.wait(lambda: tour.js("return !document.getElementById('player').hidden"), 10)
    tour.click('#tab-transcript')
    tour.wait(lambda: tour.js("return document.querySelectorAll('#player-lines .player__line').length"), 15)
    tour.click('#player-lines .player__line', 1)
    tour.js("document.querySelectorAll('#player-lines .player__line')[3].dispatchEvent("
            "new MouseEvent('click', {bubbles: true, cancelable: true, shiftKey: true})); return 1")
    chosen = tour.js("return document.getElementById('player-pick-text').textContent")
    tour.js("document.getElementById('player-video').dispatchEvent(new KeyboardEvent('keydown',"
            " {key: 'b', ctrlKey: true, bubbles: true, cancelable: true})); return 1")
    tour.wait(lambda: not tour.js("return document.getElementById('cut').hidden"), 10)
    made = tour.js("return document.getElementById('cut-times').textContent")
    # The end edge dragged to 19.3 s, 0.7 s short of line 5's end: it lets go at 20 s.
    tour.js("""
        const edge = document.getElementById('cut-end'), region = document.getElementById('cut-region').getBoundingClientRect();
        const [start, end] = [5000, 16000], x = region.right + (19300 - end) * region.width / (end - start);
        const r = edge.getBoundingClientRect(), y = r.top + r.height / 2;
        const send = (type, clientX) => edge.dispatchEvent(new PointerEvent(type, {bubbles: true, cancelable: true, pointerId: 7, clientX, clientY: y}));
        send('pointerdown', r.left + r.width / 2); send('pointermove', (r.left + x) / 2); send('pointermove', x); send('pointerup', x);
        return 1""")
    tour.wait(lambda: (t := tour.js("return document.getElementById('cut-times').textContent")) and t != made, 10)
    dragged = tour.js("return document.getElementById('cut-times').textContent")
    tour.js("const e = document.getElementById('cut-start'); e.focus(); e.dispatchEvent(new KeyboardEvent('keydown',"
            " {key: 'ArrowLeft', bubbles: true, cancelable: true})); return 1")
    tour.wait(lambda: (t := tour.js("return document.getElementById('cut-times').textContent")) and t != dragged, 10)
    nudged = tour.js("return document.getElementById('cut-times').textContent")
    tour.js("const n = document.getElementById('cut-name'); n.value = 'Counting the walk'; n.dispatchEvent(new Event('change')); return 1")
    kept = data_folder() / 'videos' / f'{clip}.json'
    tour.wait(lambda: kept.exists() and any(
        c.get('name') == 'Counting the walk' for c in json.loads(kept.read_text(encoding='utf-8')).get('clips', [])), 10)
    # The timeline's picture track: the share of it covered by frames (opaque), not the empty slots' tint.
    framed = ("const c = document.getElementById('cut-pictures'); if (!c.width) return 0;"
              " const d = c.getContext('2d').getImageData(0, 0, c.width, c.height).data; let n = 0;"
              " for (let i = 3; i < d.length; i += 4) if (d[i] === 255) n++; return Math.round(100 * n / (d.length / 4))")
    tour.wait(lambda: (tour.js(framed) or 0) > 60, 20)
    peaks = data_folder() / 'videos' / f'{clip}.peaks'
    tour.wait(peaks.exists, 20)
    tour.shot('clip-made', chosen=chosen, made=made, dragged=dragged, nudged=nudged,
              lines_on_timeline=tour.js("return document.querySelectorAll('#cut-lines .cut__line').length"),
              picture_framed_percent=tour.js(framed), peaks=peaks.stat().st_size if peaks.exists() else 0,
              sound_note=tour.js("const n = document.getElementById('cut-sound-note'); return n.hidden ? '' : n.textContent"),
              ruler=tour.js("return [...document.querySelectorAll('#cut-ruler .cut__tick')].map(t => t.textContent)"))
    tour.click('#tab-highlights')
    tour.wait(lambda: tour.js("return !document.getElementById('panel-highlights').hidden"), 5)
    tour.click('#player-highlights-all')
    tour.wait(lambda: tour.js("return document.getElementById('player-highlights-all').hidden"), 10)
    tour.click('#tab-clips')
    tour.wait(lambda: tour.js("return !document.getElementById('panel-clips').hidden && document.querySelectorAll('#player-clips .highlight').length > 0"), 10)
    listed = tour.js("return [...document.querySelectorAll('#player-clips .highlight')].map(h => h.innerText.replace(/\\n/g, ' | '))")
    in_file = json.loads(kept.read_text(encoding='utf-8')).get('clips', []) if kept.exists() else []
    tour.shot('clips', listed=listed, head=tour.js("return document.getElementById('player-clips-head').textContent"),
              kept=[f"{c['name']} {c['start']}-{c['end']}" for c in in_file])
    tour.press_in_player('Escape')
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def exports_now(tour):
    """Every export of this run, as the app has them (`exports_status`)."""
    tour.js("window.__tourExports = null; window.__TAURI__.core.invoke('exports_status')"
            ".then(jobs => window.__tourExports = {jobs}, e => window.__tourExports = {jobs: [], error: String(e)}); return 1")
    answer = tour.wait(lambda: tour.js("return window.__tourExports"), 10, every=0.2)
    return (answer or {}).get('jobs', [])


def export_from_dialog(tour, choose, seconds=120):
    """Ctrl+E in the player, `choose` (selectors clicked in turn, those not there passed by), Export, and the jobs it
    made once each has ended (or `seconds` have gone): the dialog's words, any error it gave, and those jobs."""
    before = {job['job'] for job in exports_now(tour)}
    tour.js("document.getElementById('player-video').dispatchEvent(new KeyboardEvent('keydown',"
            " {key: 'e', ctrlKey: true, bubbles: true, cancelable: true})); return 1")
    tour.wait(lambda: tour.js("return !document.getElementById('export').hidden"), 10)
    for selector in choose:
        if tour.click(selector):
            tour.wait(
                lambda sel=selector: tour.js(
                    f"const e = document.querySelector({json.dumps(sel)});"
                    " return !e || e.getAttribute('aria-pressed') === 'true' || e.getAttribute('aria-checked') === 'true'"
                ),
                5,
                every=0.1,
            )
    dialog = tour.js("return [...document.querySelectorAll('#export .export__form > :not([hidden]), #export-where, #export-go')]"
                     ".map(e => e.innerText.replace(/\\n/g, ' ')).join(' / ')")
    tour.click('#export-go')
    tour.wait(lambda: tour.js("return document.getElementById('export').hidden"
                              " || !document.getElementById('export-error').hidden"), 15)
    error = tour.js("const e = document.getElementById('export-error'); return e.hidden ? '' : e.textContent")
    if error:
        tour.press_in_player('Escape')
        return dialog, error, []

    def ended():
        jobs = [job for job in exports_now(tour) if job['job'] not in before]
        return jobs if jobs and all(job['state'] in ('done', 'failed', 'stopped') for job in jobs) else None

    jobs = tour.wait(ended, seconds, every=1) or [job for job in exports_now(tour) if job['job'] not in before]
    return dialog, error, jobs


def export_clips(tour, clip):
    """The clips exported from the Clips tab (Ctrl+E): all of them as videos with one language burned in, Outline, at
    720p, each saved next to the video in Downloads and told of by a notice, with the encoder used; then one clip's
    subtitles as an SRT file timed from 0:00; then all of them as one editor project, for Final Cut Pro (FCPXML) and
    for Premiere Pro (xmeml, with its captions)."""
    downloads = Path.home() / 'Downloads'
    tour.js(f"document.querySelector('#download-list .row[data-id=\"{clip}\"] .row__title').click(); return 1", gesture=True)
    tour.wait(lambda: tour.js("return !document.getElementById('player').hidden"), 10)
    tour.click('#tab-clips')
    tour.wait(lambda: tour.js("return !document.getElementById('player-export').hidden"), 15)
    tour.js("document.getElementById('player-video').pause(); return 1")

    def files(jobs, read=0):
        """Each job's file: whether it is in Downloads, next to the video, its size, and its first `read` characters."""
        seen = []
        for job in jobs:
            path = Path(job['path']) if job.get('path') else None
            there = bool(path and path.exists())
            seen.append({'name': path.name if path else None, 'next_to_video': bool(path and path.parent == downloads),
                         'exists': there, 'bytes': path.stat().st_size if there else 0,
                         **({'start': path.read_text(encoding='utf-8-sig')[:read]} if read and there else {})})
        return seen

    toasts = "return [...document.querySelectorAll('#toasts .toast')].map(t => t.innerText.replace(/\\n+/g, ' | '))"
    dialog, error, jobs = export_from_dialog(tour, [
        '[data-pick="clips:all"]', '#export-as [data-save-as="video"]', '[data-pick="subtitles:one"]',
        '[data-pick="look:outline"]', '#export-quality [data-quality="p720"]'])
    tour.shot('exported', dialog=dialog, error=error, notices=tour.js(toasts),
              jobs=[{k: job.get(k) for k in ('job', 'name', 'state', 'encoder', 'message', 'percent')} for job in jobs],
              files=files([job for job in jobs if job['state'] == 'done']))

    # One clip's subtitles: the first clip chosen on the timeline, and SRT.
    tour.click('#player-clips .highlight')
    tour.wait(lambda: tour.js("return !document.getElementById('cut').hidden"), 5)
    dialog, error, jobs = export_from_dialog(tour, ['[data-pick="clips:chosen"]', '#export-as [data-save-as="srt"]'], 60)
    tour.shot('exported-srt', dialog=dialog, error=error, notices=tour.js(toasts),
              jobs=[{k: job.get(k) for k in ('job', 'name', 'state', 'message')} for job in jobs],
              files=files([job for job in jobs if job['state'] == 'done'], read=120))

    # All the clips as one editor project for Final Cut Pro or DaVinci Resolve, the subtitles shown as titles: one
    # FCPXML file next to the video, which it names by its file:/// address.
    dialog, error, jobs = export_from_dialog(tour, [
        '[data-pick="clips:all"]', '#export-as [data-save-as="fcpxml"]', '#export-editor [data-editor="fcpxml"]',
        '[data-pick="subtitles:one"]'], 60)
    tour.shot('exported-project', dialog=dialog, error=error, notices=tour.js(toasts),
              jobs=[{k: job.get(k) for k in ('job', 'name', 'state', 'message')} for job in jobs],
              files=files([job for job in jobs if job['state'] == 'done'], read=600))

    # The same for Premiere Pro: Final Cut 7's XML, and the subtitles beside it as an SRT timed to the sequence.
    dialog, error, jobs = export_from_dialog(tour, [
        '[data-pick="clips:all"]', '#export-as [data-save-as="fcpxml"]', '#export-editor [data-editor="xmeml"]',
        '[data-pick="subtitles:one"]'], 60)
    done = [job for job in jobs if job['state'] == 'done']
    captions = [Path(job['path']).with_suffix('.srt') for job in done if job.get('path')]
    tour.shot('exported-premiere', dialog=dialog, error=error, notices=tour.js(toasts),
              jobs=[{k: job.get(k) for k in ('job', 'name', 'state', 'message')} for job in jobs],
              files=files(done, read=600),
              captions=[{'name': c.name, 'exists': c.exists(),
                         'start': c.read_text(encoding='utf-8-sig')[:160] if c.exists() else ''} for c in captions])
    tour.press_in_player('Escape')
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def own_video(tour):
    """A video of the person's own, in a folder outside Downloads, dropped on the window: Tauri's drop event is sent
    from the window's content as Windows would send it (or, if that cannot be sent, `add_own_videos` is asked as a drop
    asks it). It is listed where it is, opens in the player, and taken off the list again leaves the file as it was."""
    folder = Path.home() / 'Videos' / 'Chaya tour'
    folder.mkdir(parents=True, exist_ok=True)
    video = folder / 'Our meeting.mp4'
    video.write_bytes((FIXTURES / f'{SPEECH}.mp4').read_bytes())
    before = (video.stat().st_size, video.stat().st_mtime)
    row = "[...document.querySelectorAll('#download-list .row')].find(r => r.querySelector('.row__title').textContent === 'Our meeting.mp4')"
    tour.js("window.__TAURI__.event.emit('tauri://drag-drop', { paths: [" + json.dumps(str(video)) + "], position: { x: 400, y: 400 } });"
            " return 1", gesture=True)
    via = 'drop event'
    if not tour.wait(lambda: tour.js(f"return !!{row}"), 8):
        via = 'add_own_videos'
        tour.js("window.__TAURI__.core.invoke('add_own_videos', { paths: [" + json.dumps(str(video)) + "] }); return 1")
    listed = tour.wait(lambda: tour.js(f"const r = {row}; return r ? r.dataset.id + ' ' + r.querySelector('.row__meta').textContent : ''"), 10)
    # One file dropped opens in the player; added by the command alone, it is opened from the list.
    if tour.js("return document.getElementById('player').hidden") and listed:
        tour.js(f"{row}.querySelector('.row__title').click(); return 1", gesture=True)
    opened = tour.wait(lambda: not tour.js("return document.getElementById('player').hidden"), 10)
    playing = tour.wait(lambda: tour.js("return document.getElementById('player-video').currentTime > 1"), 15)
    tour.shot('own-video', via=via, listed=listed, opened=bool(opened), playing=bool(playing),
              title=tour.js("return document.getElementById('player-title').textContent"),
              note=tour.js("return document.querySelector('#own-note span')?.textContent ?? ''"))
    tour.js("document.getElementById('player-close').click(); return 1")
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)

    # Off the list: the row goes, the file stays as it was. A notice says so with Undo, and it is done once that is over.
    label = tour.js(f"return {row}?.querySelector('.row__close').title ?? ''")
    tour.js(f"{row}?.querySelector('.row__close').click(); return 1")
    undo = tour.wait(lambda: tour.js("return [...document.querySelectorAll('.toast')].map(t => t.innerText.replace(/\\n/g, ' '))"
                                     ".find(t => t.includes('Undo')) ?? ''"), 3)
    gone = tour.wait(lambda: tour.js(f"return !{row}"), 12)
    after = (video.stat().st_size, video.stat().st_mtime) if video.exists() else None
    tour.steps.append({'step': 'own-video-removed', 'remove_label': label, 'undo_notice': undo, 'row_gone': bool(gone),
                       'file_kept': after == before, 'others_in_folder': sorted(p.name for p in folder.iterdir())})
    print(f'own video removed: row gone {bool(gone)}, file kept {after == before}', flush=True)


def chapters(tour, id):
    """A saved video's chapters (seeded on the JFK sample): the seek bar broken where each begins, the one playing named
    after the time, Ctrl+→ to the next and Ctrl+← back, their lane on the timeline in the Clips tab, and Add chapters to
    clips making a clip of each."""
    tour.js(f"document.querySelector('#download-list .row[data-id=\"{id}\"] .row__title').click(); return 1", gesture=True)
    tour.wait(lambda: not tour.js("return document.getElementById('player').hidden"), 10)
    tour.wait(lambda: tour.js("return document.querySelectorAll('#player-chapters .controls__divider').length"), 10)
    tour.js("const v = document.getElementById('player-video'); v.pause(); v.currentTime = 1; return 1")
    label = "return document.getElementById('player-chapter').hidden ? '' : document.getElementById('player-chapter').textContent"
    first = tour.wait(lambda: tour.js(label), 10) or ''
    ctrl = ("document.getElementById('player-video').dispatchEvent(new KeyboardEvent('keydown',"
            " {{key: '{}', ctrlKey: true, bubbles: true, cancelable: true}})); return 1")
    tour.js(ctrl.format('ArrowRight'))
    tour.wait(lambda: tour.js("return document.getElementById('player-video').currentTime >= 3") and tour.js(label) != first, 10)
    after_next = (tour.js("return document.getElementById('player-video').currentTime"), tour.js(label))
    tour.js(ctrl.format('ArrowRight'))
    tour.wait(lambda: tour.js("return document.getElementById('player-video').currentTime >= 7"), 10)
    tour.js(ctrl.format('ArrowLeft'))
    tour.wait(lambda: tour.js("return document.getElementById('player-video').currentTime < 7"), 10)
    after_back = tour.js("return document.getElementById('player-video').currentTime")
    tour.click('#tab-clips')
    tour.wait(lambda: tour.js("return !document.getElementById('cut-chapters').hidden"), 10)
    lane = tour.js("return [...document.querySelectorAll('#cut-chapters .cut__chapter')].map(b => b.textContent)")
    tour.shot('chapters', dividers=tour.js("return [...document.querySelectorAll('#player-chapters .controls__divider')]"
                                           ".map(d => d.style.left)"),
              first=first, next=after_next, back=after_back, lane=lane)
    tour.click('#player-chapter-clips')
    tour.wait(lambda: tour.js("return document.querySelectorAll('#player-clips .highlight').length >= 3"), 10)
    clips = tour.js("return [...document.querySelectorAll('#player-clips .highlight')].map(b => b.innerText.replace(/\\n/g, ' | '))")
    kept = json.loads((data_folder() / 'videos' / f'{id}.json').read_text(encoding='utf-8'))
    tour.steps.append({'step': 'chapters-to-clips', 'clips': clips, 'chapters_kept': len(kept.get('chapters', []))})
    print(f'chapters to clips: {json.dumps(clips, ensure_ascii=False)}, chapters kept {len(kept.get("chapters", []))}', flush=True)
    tour.click('#tab-transcript')
    tour.press_in_player('Escape')
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def copy_text(text):
    """Puts `text` on Windows' clipboard, as copying it would."""
    subprocess.run(['powershell', '-NoProfile', '-Command', 'Set-Clipboard -Value $env:CHAYA_COPIED'],
                   env={**os.environ, 'CHAYA_COPIED': text}, check=True, timeout=30)


def press_copied_key():
    """Ctrl+Alt+D, pressed on the keyboard: Windows hands it to whichever app registered it."""
    import ctypes
    user32 = ctypes.windll.user32
    for key in (0x11, 0x12, 0x44):  # Ctrl, Alt, D
        user32.keybd_event(key, 0, 0, 0)
    for key in (0x44, 0x12, 0x11):
        user32.keybd_event(key, 0, 2, 0)  # KEYEVENTF_KEYUP


def copied_links(tour, sites):
    """Settings › Copied links turned on, at 720p at most; then the key pressed three times: with words copied (nothing
    to save), with the pin's link (saved: a row in the list, the notice says so) and with the YouTube video's (the
    runner's lookup meets YouTube's bot check, so the link is shown as if pasted, its card offering the sign-in). The
    pin's download is cancelled, and the setting turned off, so the steps after see the list as it was."""
    tour.click('#settings-button')
    tour.wait(lambda: tour.js("return !document.getElementById('settings-panel').hidden"), 5)
    tour.click('#settings-copied [data-copied="true"]')
    tour.wait(lambda: tour.js("return !document.getElementById('copied-quality-box').hidden"), 5)
    tour.click('#settings-copied [data-wanted="upTo720"]')
    tour.wait(lambda: tour.js("return document.querySelector('#settings-copied [data-wanted=\"upTo720\"]')?.getAttribute('aria-pressed') === 'true'"), 5)
    setting = tour.js("return [...document.querySelectorAll('#settings-copied [aria-pressed=\"true\"]')].map(b => b.textContent)")
    problem = tour.js("const n = document.getElementById('copied-note'); return n.hidden ? '' : n.textContent")
    tour.js("document.getElementById('settings-copied').scrollIntoView(); return 1")
    tour.shot('copied-links-setting', setting=setting, problem=problem)
    tour.click('#settings-button')
    toasts = "return [...document.querySelectorAll('#toasts .toast')].map(t => t.innerText.replace(/\\n+/g, ' / '))"
    before = download_row_ids(tour)

    copy_text('Nothing to save in these words')
    press_copied_key()
    nothing = tour.wait(lambda: [t for t in tour.js(toasts) or [] if t.startswith('Nothing to save')], 15)

    copy_text(f"Look at this pin: {sites['pin']}")
    press_copied_key()
    saving = tour.wait(lambda: [t for t in tour.js(toasts) or [] if t.startswith('Saving')], 120)
    added = tour.wait(lambda: [r for r in download_row_ids(tour) if r not in before], 20) or []
    row = tour.js(f"return document.querySelector('#download-list .row[data-id=\"{added[0]}\"]')?.innerText ?? ''") if added else ''
    # Each press's notice takes the place of the last one's (notices.js): `shown` holds only the Saving one.
    tour.shot('copied-link-saved', nothing=nothing, saving=saving, row=row, shown=tour.js(toasts))
    for id in added:
        tour.js(f"window.__TAURI__.core.invoke('cancel_download', {{ id: {id} }}); return 1")

    copy_text(sites['youtube'])
    press_copied_key()
    shown = tour.wait(lambda: tour.js("return document.getElementById('address').value") == sites['youtube'], 120)
    card = tour.wait(lambda: looked_up(tour) and tour.card_text(), 120) or ''
    tour.shot('copied-link-shown', address=bool(shown), card=card[:300])

    tour.click('#settings-button')
    tour.click('#settings-copied [data-copied="false"]')
    tour.click('#settings-button')
    tour.js("document.getElementById('result').replaceChildren(); document.getElementById('address').value = ''; return 1")


def search_lines(tour, clip):
    """Ctrl+F (which opens the Library), then "walk": the tour clip's lines that say it, marked, below the titles; the
    last ("The end of the walk.", at 25 s) clicked opens the clip in the player there."""
    tour.js("if (document.body.classList.contains('browsing')) document.getElementById('place-home').click();"
            " document.getElementById('address').blur(); return 1")
    tour.wait(lambda: tour.js("return !document.body.classList.contains('browsing') && document.activeElement !== document.getElementById('address')"), 5)
    tour.js("document.dispatchEvent(new KeyboardEvent('keydown', {key: 'f', ctrlKey: true, bubbles: true})); return 1")
    focused = tour.js("return document.activeElement?.id")
    tour.js("const f = document.getElementById('downloads-find'); f.value = 'walk'; f.dispatchEvent(new Event('input')); return 1")
    group = f".lines__video[data-id=\"{clip}\"]"
    found = tour.wait(lambda: tour.js(f"return document.querySelectorAll('{group} .lines__line').length"), 10)
    lines = tour.js(f"return [...document.querySelectorAll('{group} .lines__line')].map(l => l.dataset.start + ' ' +"
                    " [...l.querySelectorAll('mark')].map(m => m.textContent).join(','))")
    tour.shot('search-lines', ctrl_f_focus=focused, found=found, lines=lines,
              summary=tour.js("return document.querySelector('.lines__summary').textContent"))
    tour.js(f"document.querySelector('{group} .lines__line[data-start=\"25000\"]').click(); return 1", gesture=True)
    tour.wait(lambda: not tour.js("return document.getElementById('player').hidden"), 10)
    at = tour.wait(lambda: tour.js("const t = document.getElementById('player-video').currentTime; return t >= 25 && t < 30 ? t : 0"), 15)
    tour.shot('search-line-opened', at=at, title=tour.js("return document.getElementById('player-title').textContent"),
              current=tour.js("return document.querySelector('#player-lines [aria-current=\"true\"]')?.innerText ?? ''"))
    tour.js("document.getElementById('player-close').click(); return 1")
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)
    tour.js("const f = document.getElementById('downloads-find'); f.value = ''; f.dispatchEvent(new Event('input')); return 1")


def export_options(tour, clip):
    """The export options, asked of the app for the clip "Counting the walk": a GIF with its English subtitles drawn
    on; a video made to fit in 10 MB with its loudness evened; and one SRT with English and French together. Each
    file is looked at next to the video: the GIF is one, the video fits, the SRT has both languages."""
    tour.js(
        "window.__options = []; window.__optionsError = null; (async () => {"
        " const tauri = window.__TAURI__;"
        " await tauri.event.listen('export', (e) => window.__options.push(e.payload));"
        f" const clips = await tauri.core.invoke('video_clips', {{ id: {clip} }});"
        " const one = clips.find((c) => c.name === 'Counting the walk') ?? clips[0];"
        " const style = { color: 'white', font: 'sans', size: 'M' };"
        " const base = { quality: 'p720', look: 'outline', subtitles: [{ language: 'en', style }], secondOnTop: false };"
        f" await tauri.core.invoke('export_clips', {{ id: {clip}, clips: [one.id], options: {{ ...base, saveAs: 'gif' }} }});"
        f" await tauri.core.invoke('export_clips', {{ id: {clip}, clips: [one.id], options: {{ ...base, saveAs: 'video', fit: 10, evenLoudness: true }} }});"
        f" await tauri.core.invoke('export_clips', {{ id: {clip}, clips: [one.id], options: {{ ...base, saveAs: 'srt', together: true,"
        " subtitles: [{ language: 'en', style }, { language: 'fr', style }] } });"
        " })().catch((e) => (window.__optionsError = String(e))); return 1"
    )
    ended = ("const last = new Map(); for (const v of window.__options) last.set(v.job, v);"
             " const views = [...last.values()]; if (window.__optionsError) return [{state: 'failed', message: window.__optionsError}];"
             " return views.length === 3 && views.every((v) => ['done', 'failed', 'stopped'].includes(v.state)) ? views : null")
    views = tour.wait(lambda: tour.js(ended), 180) or tour.js("return window.__options") or []
    files = []
    for view in views:
        path = Path(view['path']) if view.get('path') else None
        there = path is not None and path.exists()
        head = path.read_bytes()[:6] if there else b''
        files.append({'state': view.get('state'), 'encoder': view.get('encoder'), 'message': view.get('message'),
                      'file': path.name if path else None, 'bytes': path.stat().st_size if there else 0,
                      'gif': head == b'GIF89a' if path and path.suffix == '.gif' else None,
                      'srt': path.read_text(encoding='utf-8')[:140] if there and path.suffix == '.srt' else None})
    tour.steps.append({'step': 'export-options', 'files': files})
    print(f'export options: {json.dumps(files, ensure_ascii=False)}', flush=True)


def fix_subtitles(tour, clip):
    """The clip's English subtitles put right in the transcript: line 2's words corrected (a double-click, new words,
    Enter), then "said now" on line 2 with the playhead at 6.2 s, which moves every line 1.2 s later; each change is
    in the file next to the video. Undo twice puts the file back exactly as it was, for the steps after."""
    srt = Path.home() / 'Downloads' / f'{CLIP}.en.srt'
    original = srt.read_bytes()
    tour.js(f"document.querySelector('#download-list .row[data-id=\"{clip}\"] .row__title').click(); return 1", gesture=True)
    tour.wait(lambda: tour.js("return !document.getElementById('player').hidden"), 10)
    tour.click('#tab-transcript')
    tour.js("[...document.querySelectorAll('#player-subtitles button')].find(b => b.textContent === 'English')?.click(); return 1")
    tour.wait(lambda: tour.js("return document.querySelectorAll('#player-lines .player__line').length"), 15)
    tour.js("const v = document.getElementById('player-video'); v.pause(); return 1")
    tour.js("document.querySelectorAll('#player-lines .player__line')[1].dispatchEvent(new MouseEvent('dblclick', {bubbles: true})); return 1")
    tour.wait(lambda: tour.js("return !!document.querySelector('#player-lines .line__edit')"), 5)
    tour.js("const f = document.querySelector('#player-lines .line__edit'); f.value = 'The numbers count every second.';"
            " f.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true, cancelable: true})); return 1")
    tour.wait(lambda: 'every second' in srt.read_text(encoding='utf-8'), 10)
    edited = srt.read_text(encoding='utf-8')
    tour.js("document.getElementById('player-video').currentTime = 6.2; return 1")
    tour.wait(lambda: tour.js("return Math.abs(document.getElementById('player-video').currentTime - 6.2) < 0.2"), 5)
    tour.js("document.querySelectorAll('#player-lines li')[1].querySelectorAll('.line__act')[1].click(); return 1")
    tour.wait(lambda: '00:00:06,200' in srt.read_text(encoding='utf-8'), 10)
    moved = srt.read_text(encoding='utf-8')
    bar = tour.js("const f = document.getElementById('player-fixed'); return f.hidden ? '' : f.innerText")
    tour.shot('subtitles-fixed', edited='every second' in edited, moved_start=moved.split('\n')[1] if moved else '',
              line_2=moved.split('\n\n')[1].replace('\n', ' | ') if moved.count('\n\n') > 1 else '', bar=bar,
              transcript=tour.js("return [...document.querySelectorAll('#player-lines .player__line')].slice(0, 2).map(b => b.innerText.replace(/\\n/g, ' '))"))
    tour.click('#player-fixed-undo')
    tour.wait(lambda: '00:00:06,200' not in srt.read_text(encoding='utf-8'), 10)
    tour.click('#player-fixed-undo')
    tour.wait(lambda: srt.read_bytes() == original, 10)
    restored = srt.read_bytes() == original
    tour.steps.append({'step': 'subtitles-undone', 'restored': restored})
    print(f'subtitles undone: file as it was {restored}', flush=True)
    tour.press_in_player('Escape')
    tour.press_in_player('Escape')
    tour.wait(lambda: tour.js("return document.getElementById('player').hidden"), 5)


def download_row_ids(tour):
    """The `data-id` of every row currently in `#download-list`."""
    return tour.js("return [...document.querySelectorAll('#download-list .row')].map(r => r.dataset.id)") or []


def download_and_cancel(tour):
    """Picks the smallest choice on the looked-up card, saves it, screenshots the new row, then cancels only that row
    and waits for it to be removed after Undo (`UNDO_MS` in `main.js`)."""
    save = '#result .card__save .dl:not([hidden])'
    choices = tour.js("return document.querySelectorAll('#result .choice').length")
    if not choices:
        return None
    before = set(download_row_ids(tour))
    tour.click('#result .choice', choices - 1)
    tour.click(save)
    added = tour.wait(lambda: [r for r in download_row_ids(tour) if r is not None and r not in before], 20) or []
    if not added:
        tour.shot('downloading', row='')
        return None
    new_id = added[0]
    row_sel = f'#download-list .row[data-id="{new_id}"]'
    tour.shot('downloading', row=tour.js(f"return document.querySelector('{row_sel}')?.innerText ?? ''"))
    state = tour.js(f"return document.querySelector('{row_sel}')?.dataset.state ?? null")
    if state not in ('completed', None):
        tour.click(f'{row_sel} .row__close')
        # Cancelled once its Undo has had its moment (UNDO_MS in main.js)
        tour.wait(lambda: tour.js(f"return !document.querySelector('{row_sel}')"), 15)
        button = tour.js(f"return document.querySelector('{save}')?.dataset.state ?? null")
        tour.shot('cancelled', button=button)
    return new_id


def wait_for_time_origin_change(tour, baseline, seconds=15):
    """Waits until the active page reports a non-null `performance.timeOrigin` different from `baseline`."""
    if baseline is None:
        return None

    def changed():
        origin = tour.window.run_in_page('return performance.timeOrigin')
        return origin if origin is not None and origin != baseline else None

    return tour.wait(changed, seconds)


def reload_page(tour):
    """Reloads the active page by its button and by F5, checking that each gives a new `performance.timeOrigin`."""
    first = tour.window.run_in_page('return performance.timeOrigin')
    tour.click('#page-reload')
    by_button = wait_for_time_origin_change(tour, first, 15)
    baseline = by_button if by_button else first
    tour.window.press('F5', 116)
    by_key = wait_for_time_origin_change(tour, baseline, 15)
    still_browsing = tour.js("return document.body.classList.contains('browsing')")
    step = {'step': 'reload', 'button': bool(by_button), 'f5': bool(by_key), 'window kept': still_browsing}
    tour.steps.append(step)
    print(f"reload: button {bool(by_button)}, F5 {bool(by_key)}, window kept {still_browsing}", flush=True)
    return step


def maximize_and_restore(tour):
    """The title bar is Chaya's: its maximize button maximizes the window, and restores it."""
    tour.click('#caption-max')
    tour.wait(lambda: tour.js("return document.body.classList.contains('maximized')"), 10)
    tour.wait(lambda: tour.js("return document.getElementById('caption-max').getAttribute('aria-label')") == 'Restore', 10)
    tour.shot('maximized', label=tour.js("return document.getElementById('caption-max').getAttribute('aria-label')"),
              page_top=tour.js("return Math.round(document.getElementById('page').getBoundingClientRect().top)"))
    tour.click('#caption-max')
    restored = bool(tour.wait(lambda: not tour.js("return document.body.classList.contains('maximized')"), 10))
    tour.steps.append({'step': 'restored', 'restored': restored})
    return restored


def _check_export_step(entry):
    """Invariants shared by exported, exported-srt, exported-project, and exported-premiere."""
    problems = []
    if entry.get('error'):
        problems.append(f"error={entry['error']!r}")
    jobs = entry.get('jobs') or []
    if not jobs:
        problems.append('no export jobs recorded')
    else:
        not_done = [j.get('state') for j in jobs if j.get('state') != 'done']
        if not_done:
            problems.append(f'jobs not done: {not_done}')
    files = entry.get('files') or []
    if not files or len(files) < len(jobs) or any(not f.get('exists') for f in files):
        problems.append('missing output file')
    return problems


def _check_export_options(entry):
    """Invariants for export-options: 3 done non-empty files, with valid GIF header for .gif."""
    problems = []
    files = entry.get('files') or []
    if len(files) < 3:
        problems.append(f'expected at least 3 files, got {len(files)}')
    not_done = [f.get('state') for f in files if f.get('state') != 'done']
    if not_done:
        problems.append(f'files not done: {not_done}')
    if any((f.get('bytes') or 0) <= 0 for f in files):
        problems.append('output file has 0 bytes')
    if any(str(f.get('file') or '').lower().endswith('.gif') and f.get('gif') is not True for f in files):
        problems.append('.gif output missing gif=True')
    return problems


def _is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def _check_tab_switch_and_close(entry):
    """Invariants for tab-switch-and-close: non-empty first tab, count drops by 1, strip matches remaining tabs."""
    problems = []
    first = entry.get('first tab')
    if not isinstance(first, str) or not first.strip():
        problems.append('first tab address is empty')
    before = entry.get('tabs before')
    left = entry.get('tabs left')
    if not _is_int(before) or before < 1 or not _is_int(left) or left != before - 1:
        problems.append(f'tab count did not decrease by one (before={before!r}, left={left!r})')
    strip_shown = entry.get('strip shown')
    if _is_int(left) and left >= 0:
        expected_strip = left > 0
        if strip_shown is not expected_strip:
            problems.append(f'tab strip shown={strip_shown!r}, expected {expected_strip!r} for {left} tabs left')
    elif not isinstance(strip_shown, bool):
        problems.append(f'tab strip shown is not a boolean ({strip_shown!r})')
    return problems


def _check_downloads_filter(entry):
    """Invariants shared by downloads-narrowed and downloads-found: 0 < shown <= of."""
    problems = []
    shown = entry.get('shown')
    total = entry.get('of')
    if not _is_int(shown) or shown <= 0:
        problems.append(f'no downloads shown (shown={shown!r})')
    if not _is_int(total) or total <= 0:
        problems.append(f'invalid total downloads count (of={total!r})')
    elif _is_int(shown) and shown > total:
        problems.append(f'shown ({shown}) exceeds total ({total})')
    return problems


# Declarative invariants for mandatory local steps recorded in steps.json.
# Each entry maps a step name to either a callable(entry) -> list[str] of failure reasons,
# or a sequence of (predicate, reason) pairs where predicate(entry) returning False records a failure.
STEP_INVARIANTS = {
    'restored': (
        (lambda e: e.get('restored') is not False, 'window did not restore'),
    ),
    'ai-key-removed': (
        (lambda e: e.get('removed') is not False, 'AI key was not removed from Credential Manager'),
    ),
    'ai-model': (
        (lambda e: e.get('key_in_ai_json') is not True, 'AI key leaked into ai.json'),
        (lambda e: bool(e.get('key_sent')), 'AI key was not sent to stand-in service'),
        (lambda e: bool(e.get('models')), 'no AI models listed'),
    ),
    'restored-tab': (
        (lambda e: bool(e.get('answers')), 'app did not answer after clicking restored tab'),
        (lambda e: e.get('page_gap') is None or abs(e['page_gap']) <= 2,
         'restored tab page is not where the window last placed it (strip between sidebar and page)'),
    ),
    'translated': (
        (lambda e: bool(e.get('file')), 'translated subtitle file missing'),
        (lambda e: 'French' in (e.get('subtitles') or ''), "'French' missing from subtitles"),
    ),
    'highlights': (
        (lambda e: bool(e.get('found')), 'no highlights found'),
        (lambda e: (e.get('marks') or 0) > 0, 'no highlight marks on seek bar'),
    ),
    'clips': (
        (lambda e: bool(e.get('listed')), 'no clips listed'),
        (lambda e: bool(e.get('kept')), 'no clips kept in video metadata'),
    ),
    'exported': _check_export_step,
    'exported-srt': _check_export_step,
    'exported-project': _check_export_step,
    'exported-premiere': _check_export_step,
    'export-options': _check_export_options,
    'subtitles-fixed': (
        (lambda e: bool(e.get('edited')), 'subtitles were not edited'),
    ),
    'subtitles-undone': (
        (lambda e: bool(e.get('restored')), 'subtitles were not restored after undo'),
    ),
    'own-video': (
        (lambda e: bool(e.get('opened')), 'own video did not open'),
        (lambda e: bool(e.get('playing')), 'own video did not play'),
    ),
    'own-video-removed': (
        (lambda e: bool(e.get('row_gone')), 'own video row was not removed'),
        (lambda e: bool(e.get('file_kept')), 'own video file was modified or deleted'),
    ),
    'player': (
        (lambda e: bool(e.get('playing')), 'player did not play'),
        (lambda e: (e.get('lines') or 0) > 0, 'no subtitle lines shown in player'),
        (lambda e: not e.get('error'), 'player reported a video error'),
    ),
    'chapters': (
        (lambda e: bool(e.get('dividers')), 'no chapter dividers on seek bar'),
        (lambda e: bool(e.get('lane')), 'no chapter lane on timeline'),
    ),
    'chapters-to-clips': (
        (lambda e: len(e.get('clips') or []) >= 3, 'fewer than 3 clips created from chapters'),
    ),
    'search-lines': (
        (lambda e: bool(e.get('found')), 'no matching transcript lines found'),
    ),
    'ctrl-l-from-downloads': (
        (lambda e: e.get('library') is False, 'Ctrl+L did not leave Library'),
        (lambda e: e.get('address') is True, 'Ctrl+L did not focus address field'),
    ),
    'back-from-downloads': (
        (lambda e: e.get('to the page') is True, 'Browse did not return from Library to page'),
    ),
    'tab-switch-and-close': _check_tab_switch_and_close,
    'closed': (
        (lambda e: e.get('no_active_tab') is True, 'a tab remained active on Home'),
        (lambda e: e.get('browse_offered') is True, 'Browse place was not offered in top row'),
    ),
    'downloads-narrowed': _check_downloads_filter,
    'downloads-found': _check_downloads_filter,
    'downloads-grid': (
        (lambda e: isinstance(e.get('tiles'), list) and len(e.get('tiles')) > 0, 'no tiles shown in downloads grid'),
        (lambda e: _is_int(e.get('pictures_shown')) and e.get('pictures_shown') > 0, 'no pictures rendered in downloads grid'),
        (lambda e: _is_int(e.get('posters')) and e.get('posters') > 0, 'no video posters rendered in downloads grid'),
    ),
    'viewer-closed': (
        (lambda e: e.get('closed') is True, 'viewer did not close on Escape'),
    ),
}


def step_failures(steps):
    """Returns a concise list of failure strings for every broken mandatory local step invariant."""
    failures = []
    for entry in steps:
        name = entry.get('step')
        if name in LOCAL_STEPS and 'failed' in entry:
            failures.append(f"{name}: failed ({entry['failed']})")
            continue
        validator = STEP_INVARIANTS.get(name)
        if validator is None:
            continue
        if callable(validator):
            for reason in validator(entry):
                failures.append(f'{name}: {reason}')
        else:
            for check, reason in validator:
                if not check(entry):
                    failures.append(f'{name}: {reason}')
    return failures


def exit_code(steps):
    """Exit status for a finished tour: 1 if any mandatory local step failed or broke an invariant, else 0."""
    return 1 if step_failures(steps) else 0


def looked_up(tour):
    """Whether the card's lookup has ended: its state holds an answer, not the "Finding…" pill, and is not still empty
    from the moment before the lookup began."""
    return tour.js(
        "const s = document.querySelector('#result .card__state');"
        " return !!s && s.children.length > 0 && !s.querySelector('.finding')"
    )


def run(tour, sites, seeded=None):
    tour.wait(lambda: tour.js("return !!document.getElementById('address')?.offsetParent"), 30)
    tour.shot('home', title=tour.js('return document.title'))

    if seeded is not None:
        clip, speech = seeded
        try:
            watch(tour, clip)
        except Exception as e:
            tour.failed('player', e)
            tour.js("document.getElementById('player-close').click(); return 1")
        try:
            make_subtitles(tour, speech)
        except Exception as e:
            tour.failed('make-subtitles', e)
            tour.js("document.getElementById('player-close').click(); return 1")
        try:
            chapters(tour, speech)
        except Exception as e:
            tour.failed('chapters', e)
            tour.js("document.getElementById('player-close').click(); return 1")
        try:
            restored_tab(tour)
        except Exception as e:
            tour.failed('restored-tab', e)
        try:
            ai_model(tour, clip)
        except Exception as e:
            tour.failed('ai-model', e)
        # Step 9: a video of the person's own, and the search across every video's lines.
        try:
            own_video(tour)
        except Exception as e:
            tour.failed('own-video', e)
            tour.js("document.getElementById('player-close').click(); return 1")
        try:
            search_lines(tour, clip)
        except Exception as e:
            tour.failed('search-lines', e)
            tour.js("document.getElementById('player-close').click(); return 1")

    # A link: looked up by the bundled engine, its qualities offered.
    try:
        tour.type_address(sites['youtube'])
        answer = tour.wait(lambda: looked_up(tour), 120)
        tour.shot('link-looked-up', card=tour.card_text()[:400], choices=answer)
    except Exception as e:
        tour.failed('link-looked-up', e)

    # Pick its smallest choice and Save it, then cancel it from the list: the card's button goes back to its pill.
    try:
        download_and_cancel(tour)
    except Exception as e:
        tour.failed('download', e)

    # A Pinterest pin: looked up by the same engine, a picture or GIF as a post, a video with its qualities.
    try:
        # The link's card is still there; cleared, the only card is the pin's own.
        tour.js("document.getElementById('result').replaceChildren(); return 1")
        tour.type_address(sites['pin'])
        found = tour.wait(lambda: looked_up(tour), 120)
        tour.shot('pin-looked-up', card=tour.card_text()[:400], found=found)
    except Exception as e:
        tour.failed('pin-looked-up', e)

    # Ctrl+Alt+D, turned on in Settings, saves the link just copied, from anywhere in Windows.
    if os.name == 'nt':
        try:
            copied_links(tour, sites)
        except Exception as e:
            tour.failed('copied-links', e)

    # A page in the built-in browser: where it sits in the window.
    for name, key, wait in (('page', 'page', 8), ('page-with-video', 'video_page', 12), ('news', 'news', 12)):
        try:
            tour.type_address(sites[key])
            tour.wait(lambda: tour.js("return document.body.classList.contains('browsing')"), 20)

            def page_ready(page_key=key):
                if hasattr(tour.window, 'run_in_page'):
                    if tour.window.run_in_page("return document.readyState") != 'complete':
                        return False
                if page_key == 'video_page':
                    return bool(tour.js("return !document.getElementById('page-media').hidden"))
                return bool(tour.js("return !!document.getElementById('address').value"))

            tour.wait(page_ready, wait)
            found = tour.js("return [...document.querySelectorAll('.found__item')].map(e => e.textContent.replace(/\\s+/g, ' ').trim())")
            shield = tour.js("return document.querySelector('#page-shield')?.getAttribute('aria-label') ?? ''")
            address = tour.js("return document.getElementById('address').value")
            page_top = tour.js("return Math.round(document.getElementById('page').getBoundingClientRect().top)")
            pill = tour.js("const b = document.getElementById('page-media'); return b.hidden ? '' : b.textContent")
            panel_open = "return !document.getElementById('media-panel').hidden"
            tour.shot(name, address=address, found=found, shield=shield, page_top=page_top, pill=pill, panel=tour.js(panel_open),
                      layout=tour.js(LAYOUT))
            # What the page holds, in "Found on this page" beside it: opened by itself when there was room, else by
            # the bar's pill; then closed.
            if pill:
                if not tour.js(panel_open):
                    tour.click('#page-media')
                tour.wait(lambda: tour.js(panel_open), 5)
                panel_left = tour.js("return Math.round(document.getElementById('media-panel').getBoundingClientRect().left)")
                tour.shot(f'{name}-found', panel=tour.js("return document.getElementById('media-panel').innerText"), panel_left=panel_left,
                          layout=tour.js(LAYOUT))
                tour.click('#found-panel-close')
        except Exception as e:
            tour.failed(name, e)

    # Reload, by its button and by F5: the page loads again (a new time origin), and the window stays as it was.
    if hasattr(tour.window, 'run_in_page'):
        try:
            reload_page(tour)
            tour.wait(lambda: tour.window.run_in_page("return document.readyState") == 'complete', 10)
        except Exception as e:
            tour.failed('reload', e)

        # A page's fullscreen (as a video's own button asks for it) takes the whole screen, and leaving gives the
        # window back as it was, the page under the bar again.
        try:
            covers = "return innerWidth >= screen.width - 1 && innerHeight >= screen.height - 1"
            tour.window.run_in_page("document.documentElement.requestFullscreen(); return 1", gesture=True)
            full = tour.wait(lambda: tour.window.run_in_page(covers), 10)
            tour.shot('page-fullscreen', covers_the_screen=bool(full))
            tour.window.run_in_page("document.exitFullscreen(); return 1")
            left = tour.wait(lambda: tour.window.run_in_page(covers) is False, 10)
            tour.wait(lambda: (tour.js("return Math.round(document.getElementById('page').getBoundingClientRect().top)") or 0) > 0, 10)
            page_top = tour.js("return Math.round(document.getElementById('page').getBoundingClientRect().top)")
            tour.shot('fullscreen-left', left=bool(left), page_top=page_top)
        except Exception as e:
            tour.failed('page-fullscreen', e)

    # The Library in the page's place: a place, lit in the sidebar, not a tab (the strip and the bar, Browse's, aren't
    # shown), and the sidebar's Browse back from it to the page.
    try:
        tour.click('#place-library')
        tour.wait(lambda: tour.js("return document.body.classList.contains('showing-downloads')"), 5)
        # The Library is the same over a page as over Home: the page's bar is Browse's, not shown here.
        tour.shot('downloads-over-page',
                  strip_hidden=tour.js("return document.getElementById('tabstrip').hidden"),
                  bar_hidden=tour.js("return !document.querySelector('.urlbar').getClientRects().length"),
                  place=tour.js("return document.querySelector('.places .place[aria-current]')?.dataset.place ?? ''"))
        # Ctrl+L goes to the address, leaving the Library for the page it was over.
        tour.js("document.dispatchEvent(new KeyboardEvent('keydown', {key: 'l', ctrlKey: true, bubbles: true, cancelable: true})); return 1")
        tour.wait(lambda: tour.js(
            "return !document.body.classList.contains('showing-downloads')"
            " && document.activeElement === document.getElementById('address')"), 5)
        ctrl_l = tour.js("return { library: document.body.classList.contains('showing-downloads'),"
                         " address: document.activeElement === document.getElementById('address') }")
        tour.js("document.activeElement?.blur(); return 1")
        tour.steps.append({'step': 'ctrl-l-from-downloads', **ctrl_l})
        print(f'ctrl+l from downloads: {ctrl_l}', flush=True)
        # Back to the page by the sidebar's Browse, the way between places.
        tour.click('#place-library')
        tour.wait(lambda: tour.js("return document.body.classList.contains('showing-downloads')"), 5)
        tour.click('#place-browse')
        tour.wait(lambda: tour.js("return !document.body.classList.contains('showing-downloads')"), 5)
        back = not tour.js("return document.body.classList.contains('showing-downloads')")
        tour.steps.append({'step': 'back-from-downloads', 'to the page': back})
        print(f'back from downloads: to the page {back}', flush=True)
    except Exception as e:
        tour.failed('back-from-downloads', e)

    # The ad blocker's panel, on the news page.
    try:
        tour.click('#page-shield')
        tour.wait(lambda: tour.js(
            "return !document.getElementById('shield-panel').hidden"
            " && (document.getElementById('page').dataset.placed ?? '').split(' ').length === 4"), 5)
        # How far the page reaches over the panel's left edge, in CSS pixels: 0, as the page steps aside again when
        # the panel widens with its count and lists. It covered the panel's Block ads buttons once.
        covered = tour.js(
            "const p = (document.getElementById('page').dataset.placed ?? '').split(' ').map(Number);"
            " const r = document.getElementById('shield-panel').getBoundingClientRect();"
            " return p.length === 4 ? Math.max(0, Math.round(p[0] + p[2] - r.left)) : null")
        tour.shot('shield', panel=tour.js("return document.getElementById('shield-panel').innerText"), page_over_panel=covered,
                  layout=tour.js(LAYOUT))
        tour.click('#page-shield')
    except Exception as e:
        tour.failed('shield', e)

    # Night, then back to the theme Windows has.
    try:
        tour.click('#settings-button')
        tour.wait(lambda: tour.js("return !document.getElementById('settings-panel').hidden"), 5)
        tour.click('[data-theme-choice="night"]')
        tour.shot('night', layout=tour.js(LAYOUT))
        tour.click('[data-theme-choice="system"]')
        tour.click('#settings-button')
    except Exception as e:
        tour.failed('night', e)

    # Tabs: Home is a new tab's start, an address typed there opens a second tab, and the strip switches between them.
    try:
        tour.click('#place-home')
        tour.wait(lambda: tour.js("return !document.body.classList.contains('browsing')"), 5)
        tour.type_address(sites['page'])
        tour.wait(lambda: tour.js("return document.querySelectorAll('#tabstrip .tab').length") >= 2, 20)
        tour.wait(lambda: (not hasattr(tour.window, 'run_in_page')
                           or tour.window.run_in_page("return document.readyState") == 'complete')
                  and bool(tour.js("return document.getElementById('address').value")), 10)
        tabs = tour.js("return [...document.querySelectorAll('#tabstrip .tab')].map(t => t.innerText.trim())")
        second_addr = tour.js("return document.getElementById('address').value")
        tour.shot('tabs', tabs=tabs, address=second_addr,
                  page_top=tour.js("return Math.round(document.getElementById('page').getBoundingClientRect().top)"))
        tour.click('#tabstrip .tab .tab__title', 0)
        tour.wait(lambda: (addr := tour.js("return document.getElementById('address').value")) and addr != second_addr, 10)
        first = tour.js("return document.getElementById('address').value")
        before_close = tour.js("return document.querySelectorAll('#tabstrip .tab').length")
        tour.js("document.dispatchEvent(new KeyboardEvent('keydown', {key: 'w', ctrlKey: true, bubbles: true, cancelable: true})); return 1")
        tour.wait(lambda: tour.js("return document.querySelectorAll('#tabstrip .tab').length") < before_close, 10)
        left = tour.js("return document.querySelectorAll('#tabstrip .tab').length")
        tour.steps.append({'step': 'tab-switch-and-close', 'first tab': first, 'tabs before': before_close,
                           'tabs left': left,
                           'strip shown': not tour.js("return document.getElementById('tabstrip').hidden")})
        print(f'tabs: switched to {first}, {left} left', flush=True)
    except Exception as e:
        tour.failed('tabs', e)

    # The title bar is Chaya's: its maximize button maximizes the window, and restores it.
    try:
        maximize_and_restore(tour)
    except Exception as e:
        tour.failed('maximize', e)

    # Home, from the top row's Home place: the window's own content again, open tabs still visible in the top row
    # with none active, and Browse offered beside Home.
    try:
        tour.click('#place-home')
        tour.wait(lambda: tour.js("return !document.body.classList.contains('browsing') && !document.querySelector('#tabstrip .tab--active')"), 5)
        tour.shot('closed', downloads=tour.js("return document.getElementById('download-list').innerText"),
                  no_active_tab=tour.js("return !document.querySelector('#tabstrip .tab--active')"),
                  strip_shown=not tour.js("return document.getElementById('tabstrip').hidden"),
                  browse_offered=not tour.js("return document.getElementById('place-browse').hidden"))
    except Exception as e:
        tour.failed('closed', e)

    # The Library: everything saved, with its Sources column inside the Library; Home lists only what is under way.
    # Then narrowed, as the phone's library is: by a kind chip, then by words in the name.
    try:
        home_rows = tour.js("return [...document.querySelectorAll('#download-list .row')].filter(r => !r.hidden).length")
        tour.click('#place-library')
        tour.wait(lambda: tour.js("return document.body.classList.contains('showing-downloads')"), 5)
        tour.shot('library', home_rows=home_rows,
                  title=tour.js("return document.getElementById('downloads-title').textContent"),
                  sources=tour.js("return [...document.querySelectorAll('#library-sources .library__source')].map(b => b.innerText.replace(/\\n/g, ' '))"))
        shown = "return [...document.querySelectorAll('#download-list .row')].filter(r => !r.hidden).length"
        chips = tour.js("return [...document.querySelectorAll('#downloads-narrow .chip')].map(c => c.textContent)")
        everything = tour.js(shown)
        if chips:
            tour.click('#downloads-narrow .chip')
            tour.wait(lambda: tour.js("return !!document.querySelector('#downloads-narrow .chip[aria-pressed=\"true\"]')"), 5)
            tour.shot('downloads-narrowed', chips=chips, chosen=chips[0], shown=tour.js(shown), of=everything)
            tour.click('#downloads-narrow .chip[aria-pressed="true"]')
        words = tour.js("return document.querySelector('#download-list .row__title')?.textContent.split(/[ .]/)[0] ?? ''")
        if words and not tour.js("return document.getElementById('downloads-find-field').hidden"):
            tour.js(f"const f = document.getElementById('downloads-find'); f.value = {json.dumps(words)};"
                    " f.dispatchEvent(new Event('input')); return 1")
            tour.wait(lambda: (everything > 1 and (tour.js(shown) or 0) < everything)
                      or (everything <= 1 and tour.js("return document.getElementById('downloads-find').value") == words), 5)
            tour.steps.append({'step': 'downloads-found', 'words': words, 'shown': tour.js(shown), 'of': everything})
            print(f'downloads found by "{words}": {tour.js(shown)} of {everything}', flush=True)
            tour.click('#narrow-clear')
    except Exception as e:
        tour.failed('downloads-narrowed', e)

    # The grid, as the phone's library: what was saved as tiles, a picture or a post opening in the viewer.
    try:
        if not tour.js("return document.getElementById('downloads-view').hidden"):
            tour.click('#downloads-view [data-view="grid"]')
            tour.wait(lambda: tour.js("return document.querySelectorAll('#download-grid .tile').length"), 10)
            tour.wait(lambda: tour.js(
                "const imgs = [...document.querySelectorAll('#download-grid .tile img')];"
                " return imgs.length === 0 || imgs.every(i => i.complete)"), 10)
            tiles = tour.js("return [...document.querySelectorAll('#download-grid .tile')].map(t => t.getAttribute('aria-label'))")
            pictures = tour.js("return [...document.querySelectorAll('#download-grid .tile img')].filter(i => i.naturalWidth > 0).length")
            # The saved videos' posters, which the window makes from them (a canvas over a chaya-file video).
            posters = tour.js("return [...document.querySelectorAll('#download-grid .tile img')]"
                              ".filter(i => i.src.includes('poster-') && i.naturalWidth > 0).length")
            tour.shot('downloads-grid', tiles=tiles, pictures_shown=pictures, posters=posters,
                      poster_steps=poster_steps(tour))
            opens = tour.js("const t = [...document.querySelectorAll('#download-grid .tile')]"
                            ".find(t => t.querySelector('img[src*=\"chaya-file\"]') || t.querySelector('.tile__badge--count'));"
                            " if (!t) return false; t.click(); return true;")
            if opens:
                tour.wait(lambda: not tour.js("return document.getElementById('viewer').hidden"), 5)
                tour.wait(lambda: tour.js(
                    "const img = document.querySelector('#viewer img');"
                    " return !!document.getElementById('viewer-title').textContent && (!img || img.complete)"), 5)
                tour.shot('viewer', title=tour.js("return document.getElementById('viewer-title').textContent"),
                          count=tour.js("return document.getElementById('viewer-count').textContent"))
                tour.js("document.getElementById('viewer').dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true})); return 1")
                tour.wait(lambda: tour.js("return document.getElementById('viewer').hidden"), 5)
                tour.steps.append({'step': 'viewer-closed', 'closed': tour.js("return document.getElementById('viewer').hidden")})
            tour.click('#downloads-view [data-view="list"]')
    except Exception as e:
        tour.failed('downloads-grid', e)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--app', required=True, help='the installed Chaya program')
    parser.add_argument('--out', required=True, help='where the pictures go')
    parser.add_argument('--via', choices=('devtools', 'webdriver'), default='devtools' if os.name == 'nt' else 'webdriver')
    parser.add_argument('--driver', default='http://127.0.0.1:4444', help='tauri-driver, for --via webdriver')
    parser.add_argument('--sites', help='a JSON file of addresses to use instead of the internet\'s')
    parser.add_argument('--seed', action='store_true',
                        help='put saved videos, and a tab kept from a last run, in place first')
    args = parser.parse_args()

    # Windows' console and files default to its code page, which has no room for a page's '·' or 'é'.
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    sys.stderr.reconfigure(encoding='utf-8', errors='replace')
    sites = dict(SITES)
    if args.sites:
        sites.update(json.loads(Path(args.sites).read_text()))
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    seeded = seed_saved_videos() if args.seed else None
    if args.seed:
        seed_tabs(sites['page'])
    try:
        window = DevToolsWindow(args.app, out) if args.via == 'devtools' else WebDriverWindow(args.app, args.driver)
    except Exception as e:
        print(f'The app could not be started: {e}', file=sys.stderr)
        return 1

    tour = Tour(window, out)
    try:
        run(tour, sites, seeded)
    finally:
        (out / 'steps.json').write_text(json.dumps(tour.steps, indent=2, ensure_ascii=False), encoding='utf-8')
        try:
            window.close()
        except Exception:
            pass
    failures = step_failures(tour.steps)
    if failures:
        for failure in failures:
            print(f'tour invariant failed: {failure}', file=sys.stderr)
    return exit_code(tour.steps)


if __name__ == '__main__':
    sys.exit(main())

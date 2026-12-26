#!/usr/bin/env python3
"""Cloud-emulator walkthrough for Chaya.

Drives a build of the app (the debug one, or the release one when BUILD=release) through these scenarios
and saves evidence to ./evidence:

  hls    A page served from this runner with an HLS stream in three renditions
         (184p, 360p, 720p). The media sheet should list ONE main stream, the
         quality picker one entry per rendition, and only the chosen rendition
         should download.
  local  A page served from this runner with a pre-roll ad, a decorative
         background loop and the real video. The real video should be the main
         item and the ad should be folded away.
  tabs, back, history  Tabs, where the phone's Back goes, and the History screen.
  engine A local fixture stream URL shared to the app is looked up by yt-dlp on the phone (Python through Chaquopy)
         and offers a download. Run on the release build, it shows R8 left what the engine needs.

Every step is best effort: a failed tap is recorded and the run continues, so
one broken step never hides what happened after it. The visible UI text of each
state is printed to the job log, so results can be read without screenshots.
"""
import os
import re
import signal
import shlex
import subprocess
import sys
import time
import traceback
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "com.chaya.app"
BUILD = os.environ.get("BUILD", "debug")
APK = f"app/build/outputs/apk/{BUILD}/app-{BUILD}.apk"
EVIDENCE = Path("evidence")
FIXTURE = Path("build/fixture")
PORT = 8000
HOST_URL = f"http://10.0.2.2:{PORT}"  # the emulator's alias for this runner
# The stream's renditions, smallest first; make_fixture() records each one's size on disk, in KB
HLS_RENDITIONS = (("184p", "328x184", "300k"), ("360p", "640x360", "900k"), ("720p", "1280x720", "2500k"))
hls_kb = {}
ENGINE_URL = f"{HOST_URL}/media/hls/master.m3u8"  # local fixture stream routed through Chaquopy + yt-dlp GenericIE

# How long Android may still kill a new Chaya for the task that was just cleared: a second, and room for a slow emulator.
OLD_TASK_SECONDS = 4

# Positions as fractions of the screen, used only when a node cannot be found by text.
FALLBACK = {
    "url_bar": (0.44, 0.065),
    "downloads_button": (0.70, 0.92),    # the bar's Library slot, at the right end of its pill
    "fab": (0.89, 0.92),                 # the bar's ink circle, Save when the page has something
}

PAGE = """<!doctype html>
<html lang="en"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Launch Event 2026 | Example News</title>
<meta property="og:title" content="Launch Event 2026">
<meta property="og:site_name" content="Example News">
<meta property="og:video" content="{BASE}/media/launch-event.mp4">
<meta property="og:image" content="{BASE}/media/poster.jpg">
<script type="application/ld+json">
{"@context":"https://schema.org","@type":"VideoObject","name":"Launch Event 2026",
 "contentUrl":"{BASE}/media/launch-event.mp4","duration":"PT1M30S",
 "thumbnailUrl":"{BASE}/media/poster.jpg"}
</script>
<style>body{font-family:sans-serif;margin:12px}video{width:100%;background:#000;display:block;margin:8px 0}</style>
</head><body>
<h1>Launch Event 2026</h1>
<div id="ad-slot" class="preroll-container">
  <video src="/media/vast/preroll-15s.mp4" muted autoplay playsinline></video>
</div>
<video src="/media/launch-event.mp4" poster="/media/poster.jpg" controls playsinline preload="auto"></video>
<video src="/media/hero-loop.mp4" muted autoplay loop playsinline style="height:80px;object-fit:cover"></video>
<p>Test page for the Chaya media sheet.</p>
</body></html>
"""

# The stream's player, as a site with native HLS playback has it. Nothing plays until tapped: the stream is found
# from the player's source, and decoding video in software only slows the emulator.
STREAM_PAGE = """<!doctype html>
<html lang="en"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Stream Test | Example News</title>
<style>body{font-family:sans-serif;margin:12px}video{width:100%;background:#000;display:block;margin:8px 0}</style>
</head><body>
<h1>Stream Test</h1>
<video src="/media/hls/master.m3u8" poster="/media/poster.jpg" controls playsinline preload="none"></video>
<p>An HLS stream in three renditions.</p>
</body></html>
"""

# Pages that lead to one another, for where Back goes
LINK_PAGE = """<!doctype html>
<html lang="en"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Page {HERE} | Example News</title>
<style>body{font-family:sans-serif;margin:12px}a{display:block;padding:24px 0;font-size:20px}</style>
</head><body>
<h1>The {HERE} page</h1>
{LINK}
</body></html>
"""


# A site with Download buttons of its own: a file on the server, and one the page makes
SAVE_PAGE = """<!doctype html>
<html lang="en"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Get the talk | Example Site</title>
<style>body{font-family:sans-serif;margin:12px}a,button{display:block;padding:24px 0;font-size:20px;width:100%}</style>
</head><body>
<h1>Get the talk</h1>
<a href="/media/hero-loop.mp4" download="Site talk.mp4">Download the talk</a>
<button id="make">Make my copy</button>
<script>
document.getElementById('make').onclick = async function () {
  var file = await (await fetch('/media/hero-loop.mp4')).blob();
  var address = URL.createObjectURL(file);
  var link = document.createElement('a');
  link.href = address; link.download = 'Made here.mp4'; link.click();
  URL.revokeObjectURL(address);
};
</script>
</body></html>
"""


class AppDied(Exception):
    """The app's process disappeared mid-scenario (e.g. the emulator's system apps restarted)."""


class EmulatorGone(Exception):
    """The emulator itself stopped answering adb: nothing on it can be checked until a fresh one boots."""


# Left in the evidence folder when the emulator vanished, so the workflow walks through again on a fresh one.
EMULATOR_GONE = "emulator-gone"


results = []  # (step, ok, detail)
shot_count = 0
screen_w, screen_h = 1080, 2400
fixture_error = None


def log(message):
    print(f"[walkthrough {time.strftime('%H:%M:%S')}] {message}", flush=True)


def record(step, ok, detail=""):
    results.append((step, ok, detail))
    log(f"{'ok  ' if ok else 'FAIL'} {step} {detail}".rstrip())


def run(cmd, timeout=120, text=True):
    return subprocess.run(cmd, capture_output=True, text=text, timeout=timeout)


def adb(*args, timeout=120):
    return run(["adb", *args], timeout=timeout).stdout


def sh(command, timeout=120):
    return adb("shell", command, timeout=timeout)


def app_alive():
    return bool(sh(f"pidof {PKG}").strip())


def emulator_answers():
    """Whether the emulator is still there. Asked of adb's own server, which drops a vanished emulator at once
    (its port refused) and still lists one that is only slow: a page playing three videos can keep the emulator's
    shell busy for a minute, which is not the emulator gone. A timeout here proves nothing, so it counts as there."""
    try:
        state = run(["adb", "get-state"], timeout=30)
    except subprocess.TimeoutExpired:
        return True
    return state.returncode == 0 and state.stdout.strip() == "device"


def require_app():
    if not app_alive():
        if not emulator_answers():
            raise EmulatorGone("the emulator stopped answering")
        raise AppDied(f"{PKG} is not running")


# --------------------------------------------------------------------------- #
# Screen reading and tapping
# --------------------------------------------------------------------------- #

def ui_dump():
    """Returns (nodes, raw_xml) for the active window; ([], b"") when it cannot be read."""
    for _ in range(4):
        out = run(["adb", "shell", "uiautomator", "dump", "/sdcard/ui.xml"], timeout=60)
        if "dumped" in (out.stdout + out.stderr).lower():
            raw = run(["adb", "exec-out", "cat", "/sdcard/ui.xml"], timeout=30, text=False).stdout
            try:
                return [n.attrib for n in ET.fromstring(raw).iter("node")], raw
            except ET.ParseError:
                pass
        time.sleep(2)
    return [], b""


def center(node):
    nums = [int(v) for v in re.findall(r"-?\d+", node.get("bounds", ""))]
    if len(nums) != 4:
        return None
    return (nums[0] + nums[2]) // 2, (nums[1] + nums[3]) // 2


def visible_texts(nodes):
    seen = []
    for node in nodes:
        for key in ("text", "content-desc"):
            value = (node.get(key) or "").strip()
            if value and value not in seen:
                seen.append(value)
    return seen


def find(nodes, text=None, text_prefix=None, text_contains=None, desc_contains=None, cls=None):
    for node in nodes:
        node_text = (node.get("text") or "").strip()
        node_desc = node.get("content-desc") or ""
        if text is not None and node_text != text:
            continue
        if text_prefix is not None and not node_text.startswith(text_prefix):
            continue
        if text_contains is not None and text_contains not in node_text:
            continue
        if desc_contains is not None and desc_contains not in node_desc:
            continue
        if cls is not None and node.get("class") != cls:
            continue
        if center(node) is not None:
            return node
    return None


def tap_node(node):
    x, y = center(node)
    adb("shell", "input", "tap", str(x), str(y))


def tap_fraction(fx, fy):
    adb("shell", "input", "tap", str(int(screen_w * fx)), str(int(screen_h * fy)))


def dismiss_not_responding(nodes):
    """An emulator that is still settling can show an 'isn't responding' dialog; wait it out."""
    if any("responding" in (n.get("text") or "") for n in nodes):
        wait_button = find(nodes, text="Wait")
        if wait_button:
            tap_node(wait_button)
            record("dismissed an 'isn't responding' dialog", True)


def wait_for(label, timeout=40, **criteria):
    """Polls the screen until a node matches; returns (nodes, node-or-None)."""
    deadline = time.time() + timeout
    while True:
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        node = find(nodes, **criteria)
        if node:
            record(label, True)
            return nodes, node
        if time.time() > deadline:
            record(label, False, f"not found: {criteria}")
            return nodes, None
        time.sleep(2)


def wait_for_gone(label, timeout=40, **criteria):
    """Polls the screen until no node matches; returns (nodes, gone_bool)."""
    deadline = time.time() + timeout
    while True:
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        if nodes and find(nodes, **criteria) is None:
            record(label, True)
            return nodes, True
        if time.time() > deadline:
            detail = f"empty UI dump while waiting for gone: {criteria}" if not nodes else f"still present: {criteria}"
            record(label, False, detail)
            return nodes, False
        time.sleep(2)


def _transition_done(nodes, expect=None, expect_gone=None):
    if not nodes:
        return False
    if expect and not find(nodes, **expect):
        return False
    if expect_gone and find(nodes, **expect_gone):
        return False
    return bool(expect or expect_gone)


def tap_when(label, timeout=40, fallback=None, expect=None, expect_gone=None, **criteria):
    """Taps the node matching criteria once it shows. With expect or expect_gone, retries the tap if the expected
    transition does not happen: a busy emulator sometimes drops a tap, and then every later step of the scenario
    failed for want of the screen it opens."""
    _, node = wait_for(label, timeout, **criteria)
    if node:
        tap_node(node)
        if expect or expect_gone:
            if not retap_until(criteria, expect=expect, expect_gone=expect_gone):
                expected = ", ".join(
                    f"{k}={v}" for k, v in (("expect", expect), ("expect_gone", expect_gone)) if v
                )
                record(f"{label}: transition", False, f"expected state not reached: {expected}")
                return False
        return True
    if fallback:
        tap_fraction(*fallback)
    return False


def retap_until(criteria, expect=None, expect_gone=None, tries=2, wait=10):
    """Taps again (at most tries times) while the expected transition has not happened and the tapped node is still
    there. Returns True once the expected transition is observed, or False if it never completes."""
    for _ in range(tries):
        deadline = time.time() + wait
        while time.time() < deadline:
            require_app()
            nodes, _ = ui_dump()
            dismiss_not_responding(nodes)
            if _transition_done(nodes, expect=expect, expect_gone=expect_gone):
                return True
            time.sleep(1.5)
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        if _transition_done(nodes, expect=expect, expect_gone=expect_gone):
            return True
        if not nodes:
            continue
        node = find(nodes, **criteria)
        if node is None:
            return False
        log(f"the tap on {criteria} did nothing, tapping again")
        tap_node(node)
    return False


def snapshot(name):
    """Saves a screenshot, the raw UI tree and the visible texts; prints the texts to the log."""
    global shot_count
    shot_count += 1
    base = f"{shot_count:02d}-{name}"
    png = run(["adb", "exec-out", "screencap", "-p"], timeout=60, text=False).stdout
    (EVIDENCE / f"{base}.png").write_bytes(png)
    nodes, raw = ui_dump()
    if raw:
        (EVIDENCE / f"{base}.xml").write_bytes(raw)
    texts = visible_texts(nodes)
    (EVIDENCE / f"{base}.txt").write_text("\n".join(texts), encoding="utf-8")
    shown = " | ".join(t.replace("\n", " / ")[:90] for t in texts[:40])
    log(f"{base}: {shown}")
    return nodes


def type_text(value, chunk=8):
    """Types in small pieces; one big burst can drop characters on a busy emulator."""
    for i in range(0, len(value), chunk):
        adb("shell", f"input text {shlex.quote(value[i:i + chunk])}")
        time.sleep(0.4)


def keyboard_shown():
    shown = sh("dumpsys input_method | grep -E 'mInputShown|isInputViewShown'")
    return "mInputShown=true" in shown or "isInputViewShown=true" in shown, " ".join(shown.split())[:120]


def check_keyboard_closed():
    """The app must close the keyboard itself after Go; it covered the page and download button before.

    Closing it is asynchronous, and a busy emulator can take a few seconds, so it gets until a deadline. If it is
    still open then, that fails here once, and Back closes it: left open, it covered the bar and every later step of
    the scenario failed with it (Tabs tapped the keyboard, so the grid never opened, and so on)."""
    require_app()
    start = time.time()
    open_now, detail = keyboard_shown()
    while open_now and time.time() - start < 8:
        time.sleep(1)
        open_now, detail = keyboard_shown()
    snapshot("after-go")
    waited = int(time.time() - start)
    record("keyboard closes after Go", not open_now, detail if open_now else (f"after {waited}s" if waited else ""))
    if open_now:
        adb("shell", "input", "keyevent", "4")  # Back, with the keyboard up, closes only the keyboard
        time.sleep(1)


# --------------------------------------------------------------------------- #
# App control
# --------------------------------------------------------------------------- #

def launch_fresh():
    sh(f"am force-stop {PKG}")
    sh(f"pm clear {PKG}")
    # Clearing takes Chaya's task away, and a second later Android kills whatever process the task's app then has ("Destroy
    # timeout of remove-task"): a Chaya started within that second could die at birth, and `am start -W` wait for it.
    time.sleep(OLD_TASK_SECONDS)
    sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    adb("logcat", "-c")
    adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", timeout=180)
    # Chaya opens on Home (Stage); the browser is Browse, from Chaya's bar at its foot
    _, browse = wait_for("Home shows its places", 90, text="Browse")
    if browse is None:
        return False
    snapshot("home")
    tap_node(browse)
    retap_until({"text": "Browse"}, expect={"cls": "android.widget.EditText"})
    _, field = wait_for("Browse shows the address field", 60, cls="android.widget.EditText")
    return field is not None


def focus_address_bar(label, field=None):
    """Taps the address bar and verifies focus or soft keyboard, retrying a dropped tap once."""
    if field is None:
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        field = find(nodes, cls="android.widget.EditText")
    if field:
        tap_node(field)
    else:
        tap_fraction(*FALLBACK["url_bar"])
    time.sleep(1.5)
    require_app()
    nodes, _ = ui_dump()
    dismiss_not_responding(nodes)
    active_field = find(nodes, cls="android.widget.EditText")
    if active_field is None:
        record(label, False, "address bar not found")
        return False
    if active_field.get("focused") == "false" and not keyboard_shown()[0]:
        tap_node(active_field)
        time.sleep(1.5)
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        active_field = find(nodes, cls="android.widget.EditText")
        if active_field is None or (active_field.get("focused") == "false" and not keyboard_shown()[0]):
            record(label, False, "address bar not focused")
            return False
    return True


def open_url(url):
    if not focus_address_bar(f"opened {url}"):
        return False
    type_text(url)
    time.sleep(1)
    adb("shell", "input", "keyevent", "66")  # Enter -> Go
    time.sleep(3)
    check_keyboard_closed()
    record(f"opened {url}", True)
    return True


# run-as reads the app's own files only in a debuggable build; a release build's are read from the screen instead.
READS_FILES = BUILD == "debug"


def cache_kb():
    if not READS_FILES:
        return "not readable in a release build"
    out = sh(f"run-as {PKG} du -sk cache/media3-cache 2>&1")
    match = re.match(r"\s*(\d+)", out)
    return int(match.group(1)) if match else out.strip()[:60]


def saved_line():
    """The Library's line for the saved download as a screen reader is told it, "Saved · 10.0.2.2 · 184p · 1.4 MB",
    with "re-encoded to fit MP4" after it when the stream could not be copied as it was."""
    nodes, _ = ui_dump()
    return next((text for text in visible_texts(nodes) if text.startswith("Saved · ")), None)


def saved_kb():
    if not READS_FILES:
        match = re.search(r"Saved · .*?([\d.]+) (KB|MB|GB)", saved_line() or "")
        if match:
            return int(float(match.group(1)) * {"KB": 1, "MB": 1024, "GB": 1024 * 1024}[match.group(2)])
        return "no saved size on the screen"
    out = sh(f"run-as {PKG} du -sk files/downloads 2>&1")
    match = re.match(r"\s*(\d+)", out)
    return int(match.group(1)) if match else out.strip()[:60]


def monitor_download(tag, seconds, expected_saved=1, required_titles=(), poll=15):
    """Watches the Downloads screen and the on-disk stream cache until expected_saved downloads (and any
    required_titles) are saved, a download fails, or time runs out."""
    start = time.time()
    last_shot = 0.0
    done = False
    failure_detail = None
    saved_count = 0
    missing_titles = list(required_titles)
    while time.time() - start < seconds:
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        texts = visible_texts(nodes)
        interesting = [t.replace("\n", " / ") for t in texts if re.search(r"\d+%|Saved|Failed|Paused|\bMB\b|\bKB\b| B /", t)]
        log(f"[{tag}] t={int(time.time() - start)}s cache={cache_kb()}KB ui={interesting[:6]}")
        if any("Failed" in t for t in texts):
            failed_texts = [t.replace("\n", " / ") for t in texts if "Failed" in t]
            failure_detail = f"download failed after {int(time.time() - start)}s: {' | '.join(failed_texts[:3])}"
            break
        saved_count = sum(
            1 for node in nodes
            if "Saved" in (node.get("text") or "") or "Saved" in (node.get("content-desc") or "")
        )
        missing_titles = [title for title in required_titles if find(nodes, text_contains=title) is None]
        if saved_count >= expected_saved and not missing_titles:
            done = True
            break
        if time.time() - last_shot > 60:
            snapshot(f"{tag}-downloads-{int(time.time() - start)}s")
            last_shot = time.time()
        time.sleep(poll)
    snapshot(f"{tag}-downloads-final")
    if failure_detail is not None:
        detail = failure_detail
    elif done:
        detail = f"after {int(time.time() - start)}s"
    else:
        parts = [f"after {int(time.time() - start)}s"]
        if expected_saved > 1:
            parts.append(f"{saved_count}/{expected_saved} saved")
        if missing_titles:
            parts.append(f"missing titles: {', '.join(missing_titles)}")
        detail = "; ".join(parts)
    record(f"{tag}: download finishes", done, detail)
    return done


def detect_crash(text, pkg=PKG):
    """Returns a short description if logcat shows a Java or native crash for pkg, else None."""
    lines = text.splitlines()
    proc_re = re.compile(rf"Process:\s*{re.escape(pkg)}(?:[^A-Za-z0-9_.]|$)")
    pkg_re = re.compile(rf"(?<![A-Za-z0-9_.]){re.escape(pkg)}(?![A-Za-z0-9_.])")
    for i, line in enumerate(lines):
        if "FATAL EXCEPTION" in line:
            window = "\n".join(lines[i:i + 6])
            if proc_re.search(window):
                return "Java FATAL EXCEPTION"
        if re.search(r"Fatal signal\b", line, re.I):
            if pkg_re.search(line):
                return "native Fatal signal"
            for next_line in lines[i + 1:i + 16]:
                if re.search(r"Fatal signal\b", next_line, re.I):
                    break
                if ">>>" in next_line:
                    if pkg_re.search(next_line):
                        return "native Fatal signal"
                    break
                if proc_re.search(next_line):
                    return "native Fatal signal"
    return None


def save_logcat(tag):
    try:
        text = adb("logcat", "-d", "-v", "threadtime", timeout=180)
    except subprocess.TimeoutExpired:
        # A vanished emulator never answers; the walkthrough goes on to say so instead of ending here.
        log(f"logcat {tag}: not read, adb did not answer")
        return
    (EVIDENCE / f"logcat-{tag}.txt").write_text(text, encoding="utf-8", errors="replace")
    keep = re.compile(r"chaya|DownloadManager|ExoPlayer|HlsMediaSource|HlsDownloader|StreamDownloader|"
                      r"StreamExporter|Transformer|AndroidRuntime|FATAL|StrictMode|media3", re.I)
    lines = [line for line in text.splitlines() if keep.search(line)]
    (EVIDENCE / f"logcat-{tag}-app.txt").write_text("\n".join(lines[-3000:]), encoding="utf-8")
    # Why the app's process ended, in the job log itself: a native crash, the low-memory killer, or the system.
    death = re.compile(r"Fatal signal|backtrace:|lowmemorykiller|lmkd|am_kill|Killing \d+:com\.chaya|"
                       r"Process com\.chaya\.app .*(died|has died)|FATAL EXCEPTION|StreamExporter|Transformer", re.I)
    for line in [line for line in text.splitlines() if death.search(line)][-40:]:
        log(f"logcat {tag}: {line[:300]}")
    crash = detect_crash(text)
    if crash:
        record(f"{tag}: the app crashed", False, f"{crash}; see logcat")


# --------------------------------------------------------------------------- #
# Scenarios
# --------------------------------------------------------------------------- #

def scenario_hls():
    """A stream served from this runner: a public demo page was used before, and its 720p video starved the
    emulator and its site going slow failed the walkthrough, neither of which said anything about Chaya."""
    if fixture_error:
        record("hls: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    snapshot("hls-home")
    open_url(f"{HOST_URL}/stream.html")
    wait_for("hls: the bar offers Save", 120, desc_contains="Save ")
    time.sleep(3)
    snapshot("hls-page")
    tap_when("hls: open the media sheet", 20, FALLBACK["fab"], expect={"text": "Found on this page"},
             desc_contains="Save ")
    wait_for("hls: media sheet shows", 30, text="Found on this page")
    snapshot("hls-sheet")
    # Download on a stream starts the best quality straight away; Quality opens the picker.
    if not tap_when("hls: tap Quality", 20, expect={"text": "Choose quality"}, text="Quality"):
        return
    wait_for("hls: quality picker shows", 60, text="Choose quality")
    snapshot("hls-picker")
    tap_when("hls: pick 184p", 20, expect={"text_prefix": "Save 184p"}, text_prefix="184p")
    time.sleep(1)
    snapshot("hls-picker-184p")
    tap_when("hls: start the download", 20, expect_gone={"text": "Choose quality"}, text_prefix="Save 184p")
    time.sleep(3)
    # The download does not need the page, and leaving the browser pauses it
    tap_when("hls: go Home, which pauses the page", 20, expect={"text": "Browse"}, desc_contains="Home")
    time.sleep(2)
    tap_when("hls: open the Library", 20, expect={"desc_contains": "Search downloads"}, text="Library")
    monitor_download("hls", 300)
    # A wrong stream key once pulled in the 720p rendition as well, and the download still "finished", so check
    # the size too: under halfway to the next rendition up, which is well over twice the 184p pieces. Copied into
    # an MP4 without the pieces' packaging, it comes out a little under them (1,596 KB of 1,687 by ffmpeg); half of
    # them rules out an empty or cut-off file. The cache is emptied once saved.
    line = saved_line() or ""
    record("hls: H.264 and AAC are copied into the MP4, not re-encoded", bool(line) and "re-encoded" not in line,
           line[:120] or "no saved line on the screen")
    saved = saved_kb()
    low, next_up = hls_kb["184p"], hls_kb["360p"]
    record("hls: saved as an MP4 of only the chosen rendition",
           isinstance(saved, int) and low // 2 < saved < (low + next_up) // 2,
           f"{saved} KB saved; the 184p pieces are {low} KB, 360p {next_up} KB")
    if READS_FILES:
        size = cache_kb()
        record("hls: the stream cache is emptied once it is saved", isinstance(size, int) and size < low // 4,
               f"{size} KB left in the stream cache")


def scenario_engine():
    """A local fixture stream URL shared from another app is looked up by the engine and offers a download."""
    if fixture_error:
        record("engine: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", "-a", "android.intent.action.SEND",
        "-t", "text/plain", "--es", "android.intent.extra.TEXT", ENGINE_URL, timeout=60)
    time.sleep(3)
    snapshot("engine-finding")
    deadline = time.time() + 150
    while True:
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        # Stage's sheet: the qualities as tiles and one "Save 1080p" (or "Save audio", or "Save") for the one picked
        button = find(nodes, text="Save") or find(nodes, text_prefix="Save ")
        if button or time.time() > deadline:
            break
        time.sleep(2)
    snapshot("engine-found")
    record("engine: yt-dlp found the shared stream and offers a download", button is not None,
           " · ".join(visible_texts(nodes))[:200])


def make_fixture():
    media = FIXTURE / "media"
    (media / "vast").mkdir(parents=True, exist_ok=True)

    def video(out, source, seconds, size, audio=True, rate=10):
        cmd = ["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i",
               f"{source}=duration={seconds}:size={size}:rate={rate}"]
        if audio:
            cmd += ["-f", "lavfi", "-i", f"sine=frequency=440:duration={seconds}"]
        cmd += ["-c:v", "libx264", "-preset", "ultrafast", "-crf", "36", "-pix_fmt", "yuv420p"]
        if audio:
            cmd += ["-c:a", "aac", "-b:a", "32k", "-shortest"]
        cmd += ["-movflags", "+faststart", str(out)]
        subprocess.run(cmd, check=True, timeout=300)

    video(media / "launch-event.mp4", "testsrc", 90, "640x360")
    # The ad and the looping background play by themselves, as on a real page; kept tiny, as the emulator decodes
    # in software. The main video waits for a tap; its size and length come from its metadata.
    video(media / "vast" / "preroll-15s.mp4", "testsrc2", 15, "160x90", rate=2)
    video(media / "hero-loop.mp4", "smptebars", 8, "160x90", audio=False, rate=2)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=1",
                    "-frames:v", "1", str(media / "poster.jpg")], check=True, timeout=60)
    (FIXTURE / "index.html").write_text(PAGE.replace("{BASE}", HOST_URL), encoding="utf-8")
    for name, link in (("first", '<a href="/second.html">On to the second</a>'),
                       ("second", '<a href="/third.html" target="_blank">On to the third</a>'),
                       ("third", "")):
        (FIXTURE / f"{name}.html").write_text(LINK_PAGE.replace("{HERE}", name).replace("{LINK}", link), encoding="utf-8")
    make_stream(media / "hls")
    (FIXTURE / "stream.html").write_text(STREAM_PAGE, encoding="utf-8")
    (FIXTURE / "save.html").write_text(SAVE_PAGE, encoding="utf-8")


def make_stream(out):
    """An HLS stream in HLS_RENDITIONS, with a master playlist, as a streaming site serves one. Noise keeps each
    rendition near its bitrate, so their sizes differ as a real stream's do and the saved size tells them apart.

    Every rendition has square pixels, as web streams do. Scaled to 328x184 without setsar, ffmpeg gave the 184p one
    pixels of 368:369 to keep 16:9 exact, and Media3's Transformer re-encodes any video whose pixels are not square
    (its MP4 writer records only square ones), so the step tested a slow re-encode instead of the copy almost every
    stream gets."""
    out.mkdir(parents=True, exist_ok=True)
    seconds = 40
    count = len(HLS_RENDITIONS)
    split = f"[0:v]split={count}" + "".join(f"[s{i}]" for i in range(count)) + ";" + ";".join(
        f"[s{i}]scale={size.replace('x', ':')},setsar=1[v{i}]" for i, (_, size, _) in enumerate(HLS_RENDITIONS))
    cmd = ["ffmpeg", "-y", "-loglevel", "error",
           "-f", "lavfi", "-i", f"testsrc2=duration={seconds}:size=1280x720:rate=10,noise=alls=30:allf=t",
           "-f", "lavfi", "-i", f"sine=frequency=440:duration={seconds}", "-filter_complex", split]
    for i in range(count):
        cmd += ["-map", f"[v{i}]", "-map", "1:a"]
    cmd += ["-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "20", "-sc_threshold", "0"]
    for i, (_, _, rate) in enumerate(HLS_RENDITIONS):
        cmd += [f"-b:v:{i}", rate, f"-maxrate:v:{i}", rate, f"-bufsize:v:{i}", rate]
    stream_map = " ".join(f"v:{i},a:{i},name:{name}" for i, (name, _, _) in enumerate(HLS_RENDITIONS))
    cmd += ["-c:a", "aac", "-b:a", "32k", "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "vod",
            "-hls_segment_filename", str(out / "%v" / "seg%03d.ts"), "-master_pl_name", "master.m3u8",
            "-var_stream_map", stream_map, str(out / "%v" / "index.m3u8")]
    subprocess.run(cmd, check=True, timeout=300)
    for name, _, _ in HLS_RENDITIONS:
        hls_kb[name] = sum(f.stat().st_size for f in (out / name).glob("*.ts")) // 1024
    log(f"stream renditions, KB: {hls_kb}")


def stop_fixture_server(proc):
    """Stops the server and what it started: npx runs http-server as a child, which outlives npx alone and keeps the
    port, so a second walk-through (after the emulator went away) found it taken and its own server could not start."""
    try:
        os.killpg(proc.pid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError):
        pass
    try:
        proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass


def start_fixture_server():
    # Anything still on the port (a server from an earlier walk-through on this runner) would answer from a folder
    # since rebuilt; it goes first.
    run(["fuser", "-k", f"{PORT}/tcp"])
    time.sleep(1)
    servers = (
        ["npx", "--yes", "http-server", str(FIXTURE), "-p", str(PORT), "-c-1", "--silent"],  # supports Range
        [sys.executable, "-m", "http.server", str(PORT), "--directory", str(FIXTURE)],
    )
    for cmd in servers:
        # Its own process group, so stopping it stops what it started too
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
        for _ in range(40):
            time.sleep(1)
            if proc.poll() is not None:
                break
            if run(["curl", "-sfI", f"http://127.0.0.1:{PORT}/index.html"]).returncode == 0:
                log(f"fixture server up ({cmd[0]} {cmd[1]})")
                return proc
        stop_fixture_server(proc)
    raise RuntimeError("could not start the fixture server")


def scenario_local():
    if fixture_error:
        record("local: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    open_url(f"{HOST_URL}/index.html")
    wait_for("local: the bar offers Save", 90, desc_contains="Save ")
    time.sleep(15)
    snapshot("local-page")
    tap_when("local: open the media sheet", 20, FALLBACK["fab"], expect={"text": "Found on this page"},
             desc_contains="Save ")
    wait_for("local: media sheet shows", 30, text="Found on this page")
    snapshot("local-sheet")
    if tap_when("local: show likely ads", 10, desc_contains="likely ads"):
        time.sleep(1)
        snapshot("local-sheet-ads")
    if not tap_when("local: tap Save", 20, expect_gone={"text": "Found on this page"}, text="Save"):
        return
    time.sleep(5)
    tap_when("local: open the Library", 20, FALLBACK["downloads_button"],
             expect={"desc_contains": "Search downloads"}, desc_contains="Library")
    monitor_download("local", 90)
    if READS_FILES:
        log("saved files: " + sh(f"run-as {PKG} ls -la files/downloads 2>&1").strip())
    # The same downloads as a library grid: the finished video as a tile, its frame taken from the file.
    # The list or the grid is in the header's menu, which closes once one is chosen.
    if tap_when("local: open the Library's menu", 20, expect={"text": "Show as grid"}, desc_contains="More in the Library") and \
            tap_when("local: show the downloads as a grid", 20, expect_gone={"text": "Show as grid"}, text="Show as grid"):
        time.sleep(3)
        snapshot("downloads-grid")
        tap_when("local: open the Library's menu again", 20, expect={"text": "Show as list"}, desc_contains="More in the Library")
        tap_when("local: back to the list", 20, expect_gone={"text": "Show as list"}, text="Show as list")
    # Home, opened again: the video just saved is the card in hand
    sh(f"am force-stop {PKG}")
    adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", timeout=180)
    _, card = wait_for("local: Home leads with the video just saved", 60, desc_contains="New today. 1 of ")
    if card is None:
        return
    time.sleep(2)
    snapshot("home-saved")
    # A tap plays it in Chaya's player; left part-way, its card says where
    tap_node(card)
    retap_until({"desc_contains": "New today. 1 of "}, expect={"desc_contains": "Close player"})
    if wait_for("local: the video plays in Chaya's player", 30, desc_contains="Close player")[1] is None:
        return
    # The clock past ten seconds: the video really plays, and far enough in for Home to say where it was left
    # (the length reads 1:30, so it cannot match)
    wait_for("local: the player is playing", 60, text_prefix="0:1")
    snapshot("player")
    tap_when("local: close the player", 20, expect_gone={"desc_contains": "Close player"},
             desc_contains="Close player")
    wait_for("local: Home says where the video was left", 30, desc_contains="You stopped at ")
    snapshot("home-continue")
    # The two suns: what was saved today, and nothing saving
    if tap_when("local: open the suns", 20, expect={"text": "Saved today"}, desc_contains="Nothing is saving"):
        snapshot("home-suns")


def scenario_tabs():
    """Two tabs, the app killed outright, and both come back: Android closes apps in the background all the time."""
    if fixture_error:
        record("tabs: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    open_url(f"{HOST_URL}/index.html")
    wait_for("tabs: the first page loads", 60, text_contains="Launch Event")
    time.sleep(3)
    tap_when("tabs: open the tab grid", 20, expect={"desc_contains": "New tab"}, desc_contains="Tabs (1)")
    wait_for("tabs: the grid shows", 20, desc_contains="More tab actions")
    snapshot("tabs-grid-one")
    tap_when("tabs: new tab", 20, expect={"cls": "android.widget.EditText"}, desc_contains="New tab")
    wait_for("tabs: the new tab is on the start screen", 30, cls="android.widget.EditText")
    open_url(f"{HOST_URL}/media/poster.jpg")
    time.sleep(5)
    wait_for("tabs: two tabs open", 20, desc_contains="Tabs (2)")
    snapshot("tabs-two")
    # Killed outright, as Android does to an app in the background; nothing gets a chance to save on the way out.
    sh(f"am force-stop {PKG}")
    time.sleep(2)
    adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", timeout=180)
    # Chaya opens on Home again; the tabs are in Browse
    tap_when("tabs: back to Browse", 60, expect={"desc_contains": "Tabs (2)"}, text="Browse")
    wait_for("tabs: both tabs came back", 60, desc_contains="Tabs (2)")
    tap_when("tabs: open the tab grid again", 20, expect={"desc_contains": "More tab actions"},
             desc_contains="Tabs (2)")
    wait_for("tabs: the first tab's card", 20, text_contains="Launch Event")
    wait_for("tabs: the second tab's card", 20, text_contains="poster.jpg")
    snapshot("tabs-restored")
    tap_when("tabs: open the first tab", 20, expect_gone={"desc_contains": "More tab actions"},
             text_contains="Launch Event")
    wait_for_gone("tabs: the tab grid closes", 20, desc_contains="More tab actions")
    wait_for("tabs: its page is back", 60, text_contains="Test page for the Chaya media sheet.")
    snapshot("tabs-first-shown")


def press_back(label, timeout=20, tries=2, retry_wait=8, **criteria):
    """The phone's Back, then what must be on screen. Resends Back (at most tries times) only when
    the screen stays unchanged after retry_wait seconds, so a dropped key event recovers without
    masking a wrong-screen navigation."""
    deadline = time.time() + timeout
    require_app()
    before_nodes, _ = ui_dump()
    if any("responding" in (n.get("text") or "") for n in before_nodes):
        dismiss_not_responding(before_nodes)
        before_nodes, _ = ui_dump()
    before_texts = visible_texts(before_nodes)

    adb("shell", "input", "keyevent", "4")
    retries_left = tries
    retry_at = time.time() + retry_wait

    while True:
        require_app()
        nodes, _ = ui_dump()
        dismiss_not_responding(nodes)
        node = find(nodes, **criteria)
        if node:
            record(label, True)
            return node
        now = time.time()
        if now > deadline:
            record(label, False, f"not found: {criteria}")
            return None
        if retries_left > 0 and now >= retry_at:
            if before_texts and nodes and visible_texts(nodes) == before_texts:
                log(f"Back for {label!r} did not change the screen, pressing Back again")
                adb("shell", "input", "keyevent", "4")
                retries_left -= 1
                retry_at = now + retry_wait
        time.sleep(2)


def scenario_back():
    """The phone's Back goes back the way the person came: a tab's page, the tab it was opened from (also after Android
    closed the app), the tab's start page, and only then Home."""
    if fixture_error:
        record("back: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    open_url(f"{HOST_URL}/first.html")
    # A link in the same tab, then one that opens a tab of its own
    tap_when("back: follow a link", 60, expect={"text_contains": "The second page"}, text_contains="On to the second")
    tap_when("back: a link opens a tab", 60, expect={"desc_contains": "Tabs (2)"}, text_contains="On to the third")
    wait_for("back: the third page, in a tab of its own", 60, text_contains="The third page")
    time.sleep(3)
    sh(f"am force-stop {PKG}")
    time.sleep(2)
    adb("shell", "am", "start", "-W", "-n", f"{PKG}/.MainActivity", timeout=180)
    tap_when("back: Browse after Android closed Chaya", 60, expect={"desc_contains": "Tabs (2)"}, text="Browse")
    wait_for("back: the third page came back", 60, text_contains="The third page")
    press_back("back: from the third page, the second", 60, text_contains="The second page")
    wait_for("back: the third page's tab closed", 20, desc_contains="Tabs (1)")
    press_back("back: from the second page, the first", 60, text_contains="The first page")
    press_back("back: from the first page, the tab's start page", 20, cls="android.widget.EditText")
    snapshot("back-start-page")
    press_back("back: from the start page, Home", 20, text="Browse")


def scenario_site_downloads():
    """A site's own Download buttons: the file is saved under the site's name for it, and is in the Library."""
    if fixture_error:
        record("site downloads: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    open_url(f"{HOST_URL}/save.html")
    tap_when("site downloads: the site's Download button", 60, expect={"text_contains": "Downloading Site talk"},
             text_contains="Download the talk")
    tap_when("site downloads: a file the page makes", 30, expect={"text_contains": "Made here.mp4"}, text_contains="Make my copy")
    snapshot("site-downloads-page")
    tap_when("site downloads: open the Library", 20, FALLBACK["downloads_button"],
             expect={"desc_contains": "Search downloads"}, desc_contains="Library")
    monitor_download("site downloads", 90, expected_saved=2, required_titles=("Site talk", "Made here"), poll=5)
    if READS_FILES:
        listing = sh(f"run-as {PKG} ls -la files/downloads 2>&1").strip()
        log("saved files: " + listing)
        has_files = "Site talk" in listing and "Made here" in listing
        saved = saved_kb()
        record(
            "site downloads: saved files are on disk",
            has_files and isinstance(saved, int) and saved > 0,
            f"{saved} KB; {listing[:160]}",
        )
    snapshot("site-downloads-library")


def scenario_history():
    """A page opened is in History, the star makes it a bookmark on the start screen, and typing suggests it."""
    if fixture_error:
        record("history: test page", False, fixture_error)
        return
    if not launch_fresh():
        return
    open_url(f"{HOST_URL}/index.html")
    wait_for("history: the page loads", 60, text_contains="Launch Event")
    time.sleep(3)
    tap_when("history: star the page", 20, expect={"desc_contains": "Remove bookmark"}, desc_contains="Add bookmark")
    wait_for("history: the star is filled", 20, desc_contains="Remove bookmark")
    snapshot("history-starred")
    # The start screen is a new tab's: the bar's Home is Chaya's Home
    tap_when("history: open the tab grid", 20, expect={"desc_contains": "New tab"}, desc_contains="Tabs (1)")
    tap_when("history: a new tab, on the start screen", 20, expect={"cls": "android.widget.EditText"},
             desc_contains="New tab")
    wait_for("history: the bookmark leads the quick sites", 30, text_contains="Launch Event")
    snapshot("history-start-screen")
    tap_when("history: open History", 20, expect={"text": "Today"}, text="History")
    wait_for("history: today's pages", 30, text="Today")
    wait_for("history: the page is listed", 20, text_contains="Launch Event")
    snapshot("history-screen")
    field = press_back("history: back on the start screen", 20, cls="android.widget.EditText")
    if field and focus_address_bar("history: focus address bar", field=field):
        type_text("Launch")
        wait_for("history: typing suggests the bookmark", 20, desc_contains="Bookmark")
        snapshot("history-suggestions")


SCENARIOS = (
    ("hls", "scenario_hls"),
    ("engine", "scenario_engine"),
    ("local", "scenario_local"),
    ("tabs", "scenario_tabs"),
    ("back", "scenario_back"),
    ("site-downloads", "scenario_site_downloads"),
    ("history", "scenario_history"),
)


def main():
    global screen_w, screen_h, fixture_error
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    adb("wait-for-device")
    adb("logcat", "-G", "16M")
    install = run(["adb", "install", "-r", "-t", "-g", APK], timeout=300)
    record(f"install the {BUILD} build", "Success" in install.stdout, install.stdout.strip()[-80:])
    size = re.search(r"(\d+)x(\d+)", sh("wm size").strip().splitlines()[-1])
    if size:
        screen_w, screen_h = int(size.group(1)), int(size.group(2))
    log(f"screen {screen_w}x{screen_h}")
    # Show the soft keyboard even with the emulator's hardware keyboard, so the keyboard check means something.
    sh("settings put secure show_ime_with_hard_keyboard 1")
    time.sleep(20)  # let the freshly booted system finish its own start-up work

    server = None
    try:
        make_fixture()
        server = start_fixture_server()
    except Exception:
        fixture_error = traceback.format_exc(limit=2).strip().splitlines()[-1]
        record("build the local test page", False, fixture_error)

    # The engine runs early: on the release build it is the check that matters most.
    gone = None
    for name, fn_name in SCENARIOS:
        try:
            globals()[fn_name]()
        except EmulatorGone as vanished:
            gone = (name, str(vanished))
        except AppDied as died:
            record(f"{name}: the app died mid-run", False, str(died))
        except Exception:
            # A step that timed out on adb may be the emulator gone, not the app or the step.
            if not emulator_answers():
                gone = (name, "the emulator stopped answering")
            else:
                record(f"{name}: scenario raised", False, traceback.format_exc(limit=3).strip().splitlines()[-1])
        if gone:
            break
        save_logcat(name)

    if gone:
        # Not a verdict on the app: the workflow starts a fresh emulator and walks through again once.
        name, why = gone
        record(f"{name}: {why}", False, "the workflow walks through again on a fresh emulator")
        (EVIDENCE / EMULATOR_GONE).write_text(f"{name}: {why}\n", encoding="utf-8")

    if server:
        stop_fixture_server(server)

    lines = ["# Emulator walkthrough", "", "| Step | Result | Detail |", "|---|---|---|"]
    for step, ok, detail in results:
        lines.append(f"| {step} | {'ok' if ok else 'FAIL'} | {detail.replace('|', '/')} |")
    summary = "\n".join(lines)
    (EVIDENCE / "summary.md").write_text(summary, encoding="utf-8")
    print("\n" + summary, flush=True)
    sys.exit(1 if any(not ok for _, ok, _ in results) else 0)


if __name__ == "__main__":
    main()

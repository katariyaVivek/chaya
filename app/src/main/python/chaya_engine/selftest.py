"""Quick checks that the engine's pieces fit together on this phone.

Used by the on-device tests, and available to a diagnostics screen. Each function returns a JSON string,
so only text crosses to Kotlin, like the engine's own calls.
"""
import json
import time


def _error_summary(exc):
    lines = str(exc).splitlines()
    first = next((line.strip() for line in lines if line.strip()), '')
    name = type(exc).__name__
    return f'{name}: {first}' if first else name


def status():
    """Versions of what the engine runs on, whether its YouTube challenge solver is registered, and whether
    gallery-dl (pictures in posts) recognises Instagram and X post links. Nothing here uses the network.
    A set of packages fetched from PyPI is trusted only once this reports its versions (EngineSets)."""
    from . import paths

    result = {}
    try:
        from yt_dlp.extractor.youtube.jsc._registry import _jsc_providers
        from yt_dlp.version import __version__ as yt_dlp_version
        import yt_dlp_ejs

        from . import jsc_provider  # noqa: F401  (importing registers the provider)

        result['yt_dlp'] = yt_dlp_version
        result['yt_dlp_ejs'] = yt_dlp_ejs.version
        result['provider_registered'] = 'ChayaQuickJS' in _jsc_providers.value
    except Exception as exc:
        result['yt_dlp'] = None
        result['yt_dlp_ejs'] = None
        result['provider_registered'] = False
        result['yt_dlp_error'] = _error_summary(exc)

    try:
        from gallery_dl import extractor as gdl_extractor
        from gallery_dl.version import __version__ as gallery_dl_version

        post_links = ('https://www.instagram.com/p/C0abcDEFghi/', 'https://x.com/someone/status/1234567890')
        result['gallery_dl'] = gallery_dl_version
        result['post_links_known'] = all(gdl_extractor.find(link) is not None for link in post_links)
    except Exception as exc:
        result['gallery_dl'] = None
        result['post_links_known'] = False
        result['gallery_dl_error'] = _error_summary(exc)

    # The updated copies in use (EngineSets), or nothing while the app's own copy is.
    result['files'] = paths.active()
    return json.dumps(result)


def _solver_script(player):
    """Builds the solver script through ChayaQuickJSJCP._construct_stdin so it matches live extraction."""
    from types import SimpleNamespace
    import yt_dlp_ejs.yt.solver as solver

    from .jsc_provider import ChayaQuickJSJCP

    # Built without __init__ so _construct_stdin never touches an extractor, logger, or the network.
    provider = ChayaQuickJSJCP.__new__(ChayaQuickJSJCP)
    provider._lib_script = SimpleNamespace(code=solver.lib())
    provider._core_script = SimpleNamespace(code=solver.core())
    raw = provider._construct_stdin(player, False, [])
    lines = raw.rstrip().splitlines()
    if not lines or not lines[-1].lstrip().startswith('console.log('):
        raise RuntimeError('Unexpected solver script tail from ChayaQuickJSJCP._construct_stdin; expected console.log(')
    call = lines[-1].strip()
    prefix = '\n'.join(lines[:-1])
    head = f'{prefix}\n' if prefix else ''
    return (
        f'{head}'
        f'try {{ {call} }}\n'
        "catch (e) { console.log(JSON.stringify({ type: 'error', error: String(e && e.message || e) })); }\n"
    )


def solver_check(player='var player = { value: 1 };'):
    """Runs yt-dlp's real challenge-solver scripts in the embedded QuickJS, on a made-up [player].

    A made-up player has nothing to solve, so the solver rejects it with an error of its own; that still proves
    the whole bundle loads and runs on this phone, and how long that takes. The solver throws rather than
    answers when a player is not shaped like YouTube's ("unexpected structure"), so a throw is reported as an
    "error" answer carrying its message. Returns the answer's type ("result" or "error"), the time in
    milliseconds, and the script's size.
    """
    from java import jclass  # Chaquopy's bridge; only importable inside the app

    script = _solver_script(player)
    started = time.monotonic()
    printed = str(jclass('com.chaya.app.platform.JsSolver').run(script))
    answer = json.loads(printed)
    return json.dumps({
        'type': answer.get('type'),
        'millis': round((time.monotonic() - started) * 1000),
        'script_bytes': len(script),
        'error': answer.get('error'),
    })


def player_benchmark():
    """Has the solver preprocess YouTube's current player script, to learn what that costs on this phone.

    The player is a multi-megabyte script, and parsing it in an interpreter is the heaviest thing the engine
    does, so this is the number that decides whether YouTube is practical. Only public script files are
    fetched. Needs the network. A "result" answer also means the pinned solver still understands today's
    player; an "error" says it does not. Returns [solver_check]'s fields plus the player's id and size.
    """
    import re
    import urllib.request

    with urllib.request.urlopen('https://www.youtube.com/iframe_api', timeout=30) as response:
        iframe_api = response.read().decode('utf-8', 'replace')
    # The page writes the address with escaped slashes (https:\/\/www.youtube.com\/s\/player\/…); this is the
    # pattern yt-dlp itself uses on it.
    found = re.search(r'player\\?/([0-9a-fA-F]{8})\\?/', iframe_api)
    if not found:
        raise RuntimeError('No player id in the iframe API')
    player_id = found.group(1)
    url = f'https://www.youtube.com/s/player/{player_id}/player_ias.vflset/en_US/base.js'
    with urllib.request.urlopen(url, timeout=60) as response:
        player = response.read().decode('utf-8', 'replace')

    result = json.loads(solver_check(player))
    result['player_id'] = player_id
    result['player_bytes'] = len(player)
    return json.dumps(result)

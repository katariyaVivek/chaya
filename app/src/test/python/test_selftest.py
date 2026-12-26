import io
import json
import os
import shutil
import subprocess
import urllib.request

import pytest

from chaya_engine import jsc_provider, selftest


def _is_ci() -> bool:
    """Mirrors is_ci() in desktop/core/src/test_tools.rs."""
    value = os.environ.get('CI')
    if value is None:
        return False
    trimmed = value.strip()
    return bool(trimmed) and trimmed != '0' and trimmed.lower() != 'false'


def _require_test_tools() -> bool:
    """Mirrors require_test_tools() in desktop/core/src/test_tools.rs."""
    value = os.environ.get('CHAYA_REQUIRE_TEST_TOOLS')
    if value is None:
        return False
    trimmed = value.strip()
    return trimmed == '1' or trimmed.lower() == 'true'


def _strict_tool_reason() -> str | None:
    if _is_ci():
        return 'CI is set'
    if _require_test_tools():
        return 'CHAYA_REQUIRE_TEST_TOOLS=1 is set'
    return None


def _run_in_bare_js(script):
    """Runs [script] in a bare Node vm context matching JsSolver.kt (only console bound)."""
    node = shutil.which('node')
    if node is None:
        reason = _strict_tool_reason()
        if reason is not None:
            pytest.fail(f'node is required for bare-JS solver tests because {reason}, but it is not installed')
        pytest.skip('node is not installed')
    runner = (
        "const fs = require('fs');\n"
        "const vm = require('vm');\n"
        "const script = fs.readFileSync(0, 'utf8');\n"
        "let printed = '';\n"
        "const console = {\n"
        "  log: (...args) => { printed += args.join(' ') + '\\n'; },\n"
        "  info: () => {},\n"
        "  warn: () => {},\n"
        "  error: () => {},\n"
        "  debug: () => {},\n"
        "};\n"
        "vm.runInContext(script, vm.createContext({ console }));\n"
        "process.stdout.write(printed);\n"
    )
    completed = subprocess.run(
        [node, '-e', runner],
        input=script,
        text=True,
        capture_output=True,
    )
    if completed.returncode != 0:
        raise AssertionError(f'Bare JS execution failed (exit {completed.returncode}):\n{completed.stderr}')
    return completed.stdout


def test_status_reports_what_the_engine_runs_on_and_that_the_solver_is_registered():
    status = json.loads(selftest.status())

    assert status['provider_registered'] is True
    assert status['yt_dlp'].startswith('20')
    assert status['yt_dlp_ejs'].count('.') == 2
    assert status['gallery_dl'].count('.') == 2
    assert status['post_links_known'] is True
    assert 'yt_dlp_error' not in status
    assert 'gallery_dl_error' not in status


def test_status_isolates_gallery_dl_import_error_while_reporting_healthy_yt_dlp(monkeypatch):
    import builtins
    import sys

    real_import = builtins.__import__
    for name in [k for k in sys.modules if k == 'gallery_dl' or k.startswith('gallery_dl.')]:
        monkeypatch.delitem(sys.modules, name, raising=False)

    def failing_import(name, globals=None, locals=None, fromlist=(), level=0):
        if name == 'gallery_dl' or name.startswith('gallery_dl.'):
            raise ImportError('gallery_dl broken on purpose')
        return real_import(name, globals, locals, fromlist, level)

    monkeypatch.setattr(builtins, '__import__', failing_import)

    status = json.loads(selftest.status())

    assert status['yt_dlp'].startswith('20')
    assert status['yt_dlp_ejs'].count('.') == 2
    assert status['provider_registered'] is True
    assert 'yt_dlp_error' not in status
    assert status['gallery_dl'] is None
    assert status['post_links_known'] is False
    assert 'ImportError: gallery_dl broken on purpose' in status['gallery_dl_error']
    assert isinstance(status['files'], list)


def test_status_isolates_gallery_dl_runtime_failure_while_reporting_healthy_yt_dlp(monkeypatch):
    from gallery_dl import extractor as gdl_extractor

    def broken_find(link):
        raise RuntimeError('extractor crashed on purpose')

    monkeypatch.setattr(gdl_extractor, 'find', broken_find)

    status = json.loads(selftest.status())

    assert status['yt_dlp'].startswith('20')
    assert status['yt_dlp_ejs'].count('.') == 2
    assert status['provider_registered'] is True
    assert 'yt_dlp_error' not in status
    assert status['gallery_dl'] is None
    assert status['post_links_known'] is False
    assert 'RuntimeError: extractor crashed on purpose' in status['gallery_dl_error']


def test_status_isolates_yt_dlp_import_error_while_reporting_healthy_gallery_dl(monkeypatch):
    import builtins
    import sys

    real_import = builtins.__import__
    for name in [
        k for k in sys.modules
        if k == 'yt_dlp' or k.startswith('yt_dlp.') or k == 'chaya_engine.jsc_provider'
    ]:
        monkeypatch.delitem(sys.modules, name, raising=False)

    def failing_import(name, globals=None, locals=None, fromlist=(), level=0):
        if name == 'yt_dlp' or name.startswith('yt_dlp.'):
            raise ImportError('yt_dlp broken on purpose')
        return real_import(name, globals, locals, fromlist, level)

    monkeypatch.setattr(builtins, '__import__', failing_import)

    status = json.loads(selftest.status())

    assert status['gallery_dl'].count('.') == 2
    assert status['post_links_known'] is True
    assert 'gallery_dl_error' not in status
    assert status['yt_dlp'] is None
    assert status['yt_dlp_ejs'] is None
    assert status['provider_registered'] is False
    assert 'ImportError: yt_dlp broken on purpose' in status['yt_dlp_error']


def test_status_isolates_yt_dlp_ejs_import_error_while_reporting_healthy_gallery_dl(monkeypatch):
    import builtins
    import sys

    real_import = builtins.__import__
    for name in [k for k in sys.modules if k == 'yt_dlp_ejs' or k.startswith('yt_dlp_ejs.')]:
        monkeypatch.delitem(sys.modules, name, raising=False)

    def failing_import(name, globals=None, locals=None, fromlist=(), level=0):
        if name == 'yt_dlp_ejs' or name.startswith('yt_dlp_ejs.'):
            raise ImportError('yt_dlp_ejs broken on purpose')
        return real_import(name, globals, locals, fromlist, level)

    monkeypatch.setattr(builtins, '__import__', failing_import)

    status = json.loads(selftest.status())

    assert status['gallery_dl'].count('.') == 2
    assert status['post_links_known'] is True
    assert 'gallery_dl_error' not in status
    assert status['yt_dlp'] is None
    assert status['yt_dlp_ejs'] is None
    assert status['provider_registered'] is False
    assert 'ImportError: yt_dlp_ejs broken on purpose' in status['yt_dlp_error']


def test_the_solver_check_hands_yt_dlps_real_scripts_to_kotlin(fake_java, monkeypatch):
    received = []
    delegated = []
    original_construct = jsc_provider.ChayaQuickJSJCP._construct_stdin

    def spy_construct(self, player, preprocessed, requests):
        delegated.append((player, preprocessed, requests))
        return original_construct(self, player, preprocessed, requests)

    class FakeSolver:
        @staticmethod
        def run(script):
            received.append(script)
            return '{"type": "error", "error": "nothing to solve"}\n'

    monkeypatch.setattr(jsc_provider.ChayaQuickJSJCP, '_construct_stdin', spy_construct)
    fake_java({'com.chaya.app.platform.JsSolver': FakeSolver})

    result = json.loads(selftest.solver_check())

    script = received[0]
    assert delegated == [('var player = { value: 1 };', False, [])]
    assert 'try { console.log(' in script
    assert 'catch (e) {' in script
    assert len(script) > 100_000  # the real bundle, not a stub
    assert result['type'] == 'error'
    assert result['script_bytes'] == len(script)
    assert result['millis'] >= 0


def test_the_solver_check_passes_the_player_it_is_given(fake_java):
    received = []

    class FakeSolver:
        @staticmethod
        def run(script):
            received.append(script)
            return '{"type": "result", "responses": []}\n'

    fake_java({'com.chaya.app.platform.JsSolver': FakeSolver})

    selftest.solver_check(player='var marker_from_the_test = 42;')

    assert 'marker_from_the_test' in received[0]


def test_the_player_benchmark_fetches_the_current_player_and_times_the_solver_on_it(fake_java, monkeypatch):
    import io
    import urllib.request

    fetched = []

    def fake_urlopen(url, timeout=None):
        fetched.append(url)
        if url.endswith('iframe_api'):
            return io.BytesIO(b'var url = "https://www.youtube.com/s/player/a1b2c3d4/www-widgetapi.vflset/www-widgetapi.js";')
        return io.BytesIO(b'var player_marker = 7;')

    received = []

    class FakeSolver:
        @staticmethod
        def run(script):
            received.append(script)
            return '{"type": "result", "responses": [], "preprocessed_player": "..."}\n'

    monkeypatch.setattr(urllib.request, 'urlopen', fake_urlopen)
    fake_java({'com.chaya.app.platform.JsSolver': FakeSolver})

    result = json.loads(selftest.player_benchmark())

    assert fetched == [
        'https://www.youtube.com/iframe_api',
        'https://www.youtube.com/s/player/a1b2c3d4/player_ias.vflset/en_US/base.js',
    ]
    assert result['player_id'] == 'a1b2c3d4'
    assert result['player_bytes'] == len('var player_marker = 7;')
    assert result['type'] == 'result'
    assert 'player_marker' in received[0]


def test_the_player_id_is_found_in_the_escaped_address_the_page_really_writes(fake_java, monkeypatch):
    import io
    import urllib.request

    fetched = []

    def fake_urlopen(url, timeout=None):
        fetched.append(url)
        if url.endswith('iframe_api'):
            return io.BytesIO(
                b"var scriptUrl = 'https:\\/\\/www.youtube.com\\/s\\/player\\/0f1e2d3c\\/www-widgetapi.vflset\\/www-widgetapi.js';")
        return io.BytesIO(b'var player_marker = 7;')

    class FakeSolver:
        @staticmethod
        def run(script):
            return '{"type": "result", "responses": []}\n'

    monkeypatch.setattr(urllib.request, 'urlopen', fake_urlopen)
    fake_java({'com.chaya.app.platform.JsSolver': FakeSolver})

    result = json.loads(selftest.player_benchmark())

    assert result['player_id'] == '0f1e2d3c'
    assert fetched[1] == 'https://www.youtube.com/s/player/0f1e2d3c/player_ias.vflset/en_US/base.js'


def test_the_player_benchmark_says_so_when_the_page_has_no_player(monkeypatch):
    monkeypatch.setattr(urllib.request, 'urlopen', lambda url, timeout=None: io.BytesIO(b'nothing useful'))

    with pytest.raises(RuntimeError, match='No player id'):
        selftest.player_benchmark()


def test_solver_check_runs_cleanly_in_bare_js_sandbox(fake_java):
    class BareJsSolver:
        run = staticmethod(_run_in_bare_js)

    fake_java({'com.chaya.app.platform.JsSolver': BareJsSolver})

    result = json.loads(selftest.solver_check())

    assert result['type'] == 'error'
    assert result['error'] == 'unexpected structure'
    assert result['script_bytes'] > 100_000
    assert result['millis'] >= 0


def test_player_benchmark_runs_cleanly_in_bare_js_sandbox(fake_java, monkeypatch):
    def fake_urlopen(url, timeout=None):
        if url.endswith('iframe_api'):
            return io.BytesIO(
                b'var url = "https://www.youtube.com/s/player/a1b2c3d4/www-widgetapi.vflset/www-widgetapi.js";'
            )
        return io.BytesIO(b'var player_marker = 7;')

    class BareJsSolver:
        run = staticmethod(_run_in_bare_js)

    monkeypatch.setattr(urllib.request, 'urlopen', fake_urlopen)
    fake_java({'com.chaya.app.platform.JsSolver': BareJsSolver})

    result = json.loads(selftest.player_benchmark())

    assert result['type'] == 'error'
    assert result['error'] == 'unexpected structure'
    assert result['player_id'] == 'a1b2c3d4'
    assert result['player_bytes'] == len('var player_marker = 7;')
    assert result['script_bytes'] > 100_000


def _assert_bare_js_outcome(call, expected_exc, expected_match):
    try:
        call()
    except expected_exc as exc:
        assert expected_match in str(exc)
    except pytest.skip.Exception as exc:
        raise AssertionError(f'expected {expected_exc.__name__}, got pytest.skip({exc!r})') from None
    except pytest.fail.Exception as exc:
        raise AssertionError(f'expected {expected_exc.__name__}, got pytest.fail({exc!r})') from None
    else:
        raise AssertionError(f'expected {expected_exc.__name__}, but call succeeded')


@pytest.mark.parametrize('env_var, value, expected_reason', [
    ('CI', 'true', 'CI is set'),
    ('CI', '1', 'CI is set'),
    ('CHAYA_REQUIRE_TEST_TOOLS', '1', 'CHAYA_REQUIRE_TEST_TOOLS=1 is set'),
    ('CHAYA_REQUIRE_TEST_TOOLS', 'true', 'CHAYA_REQUIRE_TEST_TOOLS=1 is set'),
])
def test_bare_js_runner_fails_in_strict_mode_when_node_is_missing(monkeypatch, env_var, value, expected_reason):
    monkeypatch.delenv('CI', raising=False)
    monkeypatch.delenv('CHAYA_REQUIRE_TEST_TOOLS', raising=False)
    monkeypatch.setenv(env_var, value)
    monkeypatch.setattr(shutil, 'which', lambda name: None)

    _assert_bare_js_outcome(lambda: _run_in_bare_js('console.log(1);'), pytest.fail.Exception, expected_reason)


@pytest.mark.parametrize('env_updates', [
    {},
    {'CI': '0'},
    {'CI': 'false'},
    {'CI': 'FALSE'},
    {'CI': '   '},
    {'CI': ''},
    {'CHAYA_REQUIRE_TEST_TOOLS': '0'},
    {'CHAYA_REQUIRE_TEST_TOOLS': 'false'},
    {'CHAYA_REQUIRE_TEST_TOOLS': '   '},
])
def test_bare_js_runner_skips_in_local_mode_when_node_is_missing(monkeypatch, env_updates):
    monkeypatch.delenv('CI', raising=False)
    monkeypatch.delenv('CHAYA_REQUIRE_TEST_TOOLS', raising=False)
    for key, value in env_updates.items():
        monkeypatch.setenv(key, value)
    monkeypatch.setattr(shutil, 'which', lambda name: None)

    _assert_bare_js_outcome(lambda: _run_in_bare_js('console.log(1);'), pytest.skip.Exception, 'node is not installed')


@pytest.mark.parametrize('env_updates, expected_exc, expected_match', [
    ({'CI': 'true'}, pytest.fail.Exception, 'CI is set'),
    ({'CHAYA_REQUIRE_TEST_TOOLS': '1'}, pytest.fail.Exception, 'CHAYA_REQUIRE_TEST_TOOLS=1 is set'),
    ({}, pytest.skip.Exception, 'node is not installed'),
    ({'CI': '0'}, pytest.skip.Exception, 'node is not installed'),
])
def test_both_bare_js_solver_tests_enforce_node_policy_when_node_is_missing(
    fake_java, monkeypatch, env_updates, expected_exc, expected_match
):
    monkeypatch.delenv('CI', raising=False)
    monkeypatch.delenv('CHAYA_REQUIRE_TEST_TOOLS', raising=False)
    for key, value in env_updates.items():
        monkeypatch.setenv(key, value)
    monkeypatch.setattr(shutil, 'which', lambda name: None)

    _assert_bare_js_outcome(
        lambda: test_solver_check_runs_cleanly_in_bare_js_sandbox(fake_java),
        expected_exc,
        expected_match,
    )
    _assert_bare_js_outcome(
        lambda: test_player_benchmark_runs_cleanly_in_bare_js_sandbox(fake_java, monkeypatch),
        expected_exc,
        expected_match,
    )


def test_solver_check_rejects_malformed_construct_stdin_tail(fake_java, monkeypatch):
    monkeypatch.setattr(
        jsc_provider.ChayaQuickJSJCP,
        '_construct_stdin',
        lambda self, player, preprocessed, requests: 'var x = 1;\n',
    )
    fake_java({'com.chaya.app.platform.JsSolver': object()})

    with pytest.raises(RuntimeError, match='console\\.log'):
        selftest.solver_check()


def test_instagram_share_links_resolve_to_instagram_share_extractor_without_network():
    from gallery_dl import extractor as gdl_extractor

    status = json.loads(selftest.status())
    assert status['post_links_known'] is True

    extractor = gdl_extractor.find('https://www.instagram.com/share/abcdefg/')

    assert extractor is not None
    assert type(extractor).__name__ == 'InstagramShareExtractor'
    assert extractor.category == 'instagram'
    assert callable(getattr(extractor, 'request_location', None))
    assert callable(getattr(extractor, 'initialize', None))


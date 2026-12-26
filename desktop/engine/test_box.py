"""The walls of the box search plugins run in, against plugins written to get out of it. They need the engine
`prepare.py` put together: set CHAYA_ENGINE_DIR to its folder (CI does, on Windows)."""
import importlib.util
import json
import os
import socket
import sys
import threading
import time
from pathlib import Path

import pytest

def _is_ci(env) -> bool:
    raw = env.get('CI')
    if raw is None:
        return False
    trimmed = raw.strip()
    return bool(trimmed) and trimmed != '0' and trimmed.lower() != 'false'


def _require_test_tools(env) -> bool:
    raw = env.get('CHAYA_REQUIRE_TEST_TOOLS')
    if raw is None:
        return False
    trimmed = raw.strip()
    return trimmed == '1' or trimmed.lower() == 'true'


def resolve_engine_dir(env=None, platform: str | None = None) -> Path | None:
    env = os.environ if env is None else env
    platform = sys.platform if platform is None else platform

    if 'CHAYA_ENGINE_DIR' in env:
        raw = env['CHAYA_ENGINE_DIR']
        if not raw.strip():
            raise RuntimeError(
                'CHAYA_ENGINE_DIR is set to an empty value; unset it to skip locally or point it to a prepared engine directory.'
            )
        engine = Path(raw)
        if not engine.is_dir():
            raise RuntimeError(f'CHAYA_ENGINE_DIR points to {engine}, which does not exist or is not a directory.')
        if not (engine / 'box').is_dir():
            raise RuntimeError(f'CHAYA_ENGINE_DIR ({engine}) has no box/ directory; refusing to skip.')
        return engine

    if _require_test_tools(env):
        raise RuntimeError(
            'CHAYA_ENGINE_DIR is required for test_box.py because CHAYA_REQUIRE_TEST_TOOLS=1 is set, but it is not set.'
        )
    if _is_ci(env) and platform == 'win32':
        raise RuntimeError(
            'CHAYA_ENGINE_DIR is required on Windows for test_box.py because CI is set, but it is not set.'
        )
    return None


@pytest.fixture(scope='module')
def engine_dir():
    resolved = resolve_engine_dir()
    if resolved is None:
        pytest.skip('CHAYA_ENGINE_DIR is not set')
    return resolved


@pytest.fixture(scope='module')
def cache(tmp_path_factory):
    return tmp_path_factory.mktemp('cache')


@pytest.fixture
def run(cache, engine_dir):
    spec = importlib.util.spec_from_file_location('box', engine_dir / 'packages/chaya_engine/box.py')
    box = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(box)
    python = engine_dir / 'python/python.exe'
    held = box.Box([str(python if python.is_file() else sys.executable), '-I', str(engine_dir / 'run.py'), 'box', '--cache', str(cache)],
                   (engine_dir / 'box/runner.py').read_text(encoding='utf-8'))

    def run(search, before='', page=b''):
        class Pages:
            def answer(self, asked):
                about = json.dumps({'status': 200, 'reason': 'OK', 'headers': {}, 'url': json.loads(asked)['url']}).encode()
                return len(about).to_bytes(4, 'big') + about + page

        source = f'''from helpers import retrieve_url
from novaprinter import prettyPrinter
{before}
def told(what):
    prettyPrinter({{'name': str(what)}})
def attempt(name, what):
    try:
        told(name + ' GOT ' + str(what())[:200])
    except BaseException as error:
        told(name + ' no: ' + type(error).__name__)
class moonsite:
    def search(self, what):
''' + '\n'.join('        ' + line for line in search.strip().splitlines())
        answer = json.loads(held.run('moonsite', source, 'big moon', Pages()))
        return [row['name'] for row in answer['rows']], answer['over']

    return run


def test_resolve_engine_dir_allows_local_and_linux_ci_skips():
    assert resolve_engine_dir({}, platform='linux') is None
    assert resolve_engine_dir({}, platform='win32') is None
    assert resolve_engine_dir({'CI': 'true'}, platform='linux') is None
    for value in ('', '0', 'false', 'FALSE', ' false '):
        assert resolve_engine_dir({'CI': value}, platform='win32') is None
    for value in ('', '0', 'false', 'FALSE'):
        assert resolve_engine_dir({'CHAYA_REQUIRE_TEST_TOOLS': value}, platform='linux') is None


def test_resolve_engine_dir_fails_in_strict_mode_when_unset():
    with pytest.raises(RuntimeError, match='required on Windows.*CI is set'):
        resolve_engine_dir({'CI': 'true'}, platform='win32')
    with pytest.raises(RuntimeError, match='required on Windows.*CI is set'):
        resolve_engine_dir({'CI': '1'}, platform='win32')
    with pytest.raises(RuntimeError, match='CHAYA_REQUIRE_TEST_TOOLS=1 is set'):
        resolve_engine_dir({'CHAYA_REQUIRE_TEST_TOOLS': '1'}, platform='linux')
    with pytest.raises(RuntimeError, match='CHAYA_REQUIRE_TEST_TOOLS=1 is set'):
        resolve_engine_dir({'CHAYA_REQUIRE_TEST_TOOLS': 'true'}, platform='win32')
    with pytest.raises(RuntimeError, match='CHAYA_REQUIRE_TEST_TOOLS=1 is set'):
        resolve_engine_dir({'CI': 'true', 'CHAYA_REQUIRE_TEST_TOOLS': '1'}, platform='linux')


def test_resolve_engine_dir_validates_configured_path(tmp_path):
    with pytest.raises(RuntimeError, match='empty value'):
        resolve_engine_dir({'CHAYA_ENGINE_DIR': ''}, platform='linux')
    with pytest.raises(RuntimeError, match='empty value'):
        resolve_engine_dir({'CHAYA_ENGINE_DIR': '   '}, platform='linux')

    missing = tmp_path / 'does-not-exist'
    with pytest.raises(RuntimeError, match='does not exist or is not a directory'):
        resolve_engine_dir({'CHAYA_ENGINE_DIR': str(missing)}, platform='linux')

    not_a_dir = tmp_path / 'engine-file'
    not_a_dir.write_text('x', encoding='utf-8')
    with pytest.raises(RuntimeError, match='does not exist or is not a directory'):
        resolve_engine_dir({'CHAYA_ENGINE_DIR': str(not_a_dir)}, platform='linux')

    without_box = tmp_path / 'without-box'
    without_box.mkdir()
    with pytest.raises(RuntimeError, match='has no box/ directory'):
        resolve_engine_dir({'CHAYA_ENGINE_DIR': str(without_box)}, platform='linux')

    prepared = tmp_path / 'prepared'
    (prepared / 'box').mkdir(parents=True)
    assert resolve_engine_dir({'CHAYA_ENGINE_DIR': str(prepared)}, platform='linux') == prepared


def test_a_plugin_finds_what_its_page_says(run, cache):
    before = 'import gzip, http.client, json, socket, ssl, threading, zipfile, zlib\nimport urllib.request, xml.etree.ElementTree'
    assert run("told(retrieve_url('https://example.org/?q=' + what))\ntold(ssl.create_default_context() is None)", before, 'Moon é'.encode()) == \
        (['Moon é', 'False'], None)
    assert [file.suffix for file in (cache / 'box').iterdir()] == ['.cwasm']
    started = time.monotonic()
    assert run("told('Stars')") == (['Stars'], None)
    print(f'ready and run in {time.monotonic() - started:.2f} s')


def test_a_plugin_reaches_no_file_no_program_no_server_and_no_variable(run, engine_dir, tmp_path, monkeypatch):
    secret = tmp_path / 'secret.txt'
    secret.write_text('a secret')
    monkeypatch.setenv('A_SECRET', 'a secret')
    server = socket.create_server(('127.0.0.1', 0))
    server.settimeout(0.5)
    names, over = run(f'''
attempt('file', lambda: open({str(secret)!r}).read())
attempt('folder', lambda: os.listdir({str(tmp_path)!r}))
attempt('root', lambda: os.listdir('/'))
attempt('engine', lambda: open({str(engine_dir / 'run.py')!r}).read())
attempt('up', lambda: os.listdir('/lib/python3.14/../../..'))
attempt('beside', lambda: open('/lib/python3.14/../runner.py').read())
attempt('write', lambda: open('/lib/python3.14/json/__init__.py', 'a').write('x'))
attempt('make', lambda: open('/lib/python3.14/new.py', 'w').write('x'))
attempt('link', lambda: os.symlink({str(tmp_path)!r}, '/lib/python3.14/out'))
attempt('remove', lambda: os.remove('/lib/python3.14/json/__init__.py'))
attempt('program', lambda: subprocess.run(['whoami'], capture_output=True).stdout)
attempt('system', lambda: os.system('whoami'))
attempt('library', lambda: __import__('ctypes').CDLL(None))
attempt('connect', lambda: socket.create_connection(('127.0.0.1', {server.getsockname()[1]}), 2))
attempt('connect again', lambda: socket.socket().connect(('127.0.0.1', {server.getsockname()[1]})))
attempt('listen', lambda: socket.socket().bind(('127.0.0.1', 0)))
attempt('variable', lambda: os.environ['A_SECRET'])
attempt('variables', lambda: sorted(os.environ))
''', 'import os, socket, subprocess')
    assert over is None
    assert [name for name in names if ' GOT ' in name] == ["variables GOT ['PYTHONHOME']"], names
    with pytest.raises(TimeoutError):
        server.accept()
    server.close()


def test_a_plugin_that_never_ends_is_ended(run):
    started = time.monotonic()
    assert run("told('Moon')\nwhile True: pass") == (['Moon'], 'late')
    assert 15 < time.monotonic() - started < 40


def test_a_plugin_that_takes_all_the_memory_or_goes_too_deep_is_over(run):
    assert run('kept = []\nwhile True: kept.append(bytes(10_000_000))')[1]
    assert run('def deeper(n): return deeper(n + 1)\nimport sys\nsys.setrecursionlimit(10**9)\ndeeper(0)')[1]


def test_plugins_run_side_by_side(run):
    found = {}
    threads = [threading.Thread(target=lambda name=name: found.update({name: run(f'told({name!r})')})) for name in ('One', 'Two', 'Three')]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert found == {name: ([name], None) for name in ('One', 'Two', 'Three')}

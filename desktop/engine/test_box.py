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

ENGINE = Path(os.environ.get('CHAYA_ENGINE_DIR') or 'nowhere')
pytestmark = pytest.mark.skipif(not (ENGINE / 'box').is_dir(), reason='CHAYA_ENGINE_DIR names no prepared engine')


@pytest.fixture(scope='module')
def cache(tmp_path_factory):
    return tmp_path_factory.mktemp('cache')


@pytest.fixture
def run(cache):
    spec = importlib.util.spec_from_file_location('box', ENGINE / 'packages/chaya_engine/box.py')
    box = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(box)
    python = ENGINE / 'python/python.exe'
    held = box.Box([str(python if python.is_file() else sys.executable), '-I', str(ENGINE / 'run.py'), 'box', '--cache', str(cache)],
                   (ENGINE / 'box/runner.py').read_text(encoding='utf-8'))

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


def test_a_plugin_finds_what_its_page_says(run, cache):
    before = 'import gzip, http.client, json, socket, ssl, threading, zipfile, zlib\nimport urllib.request, xml.etree.ElementTree'
    assert run("told(retrieve_url('https://example.org/?q=' + what))\ntold(ssl.create_default_context() is None)", before, 'Moon é'.encode()) == \
        (['Moon é', 'False'], None)
    assert [file.suffix for file in (cache / 'box').iterdir()] == ['.cwasm']
    started = time.monotonic()
    assert run("told('Stars')") == (['Stars'], None)
    print(f'ready and run in {time.monotonic() - started:.2f} s')


def test_a_plugin_reaches_no_file_no_program_no_server_and_no_variable(run, tmp_path, monkeypatch):
    secret = tmp_path / 'secret.txt'
    secret.write_text('a secret')
    monkeypatch.setenv('A_SECRET', 'a secret')
    server = socket.create_server(('127.0.0.1', 0))
    server.settimeout(0.5)
    names, over = run(f'''
attempt('file', lambda: open({str(secret)!r}).read())
attempt('folder', lambda: os.listdir({str(tmp_path)!r}))
attempt('root', lambda: os.listdir('/'))
attempt('engine', lambda: open({str(ENGINE / 'run.py')!r}).read())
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

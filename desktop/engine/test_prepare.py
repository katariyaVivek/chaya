"""The script that puts the Windows engine together: what it reads, what it refuses, and the folder it leaves."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
import zipfile

import pytest

import prepare


@pytest.fixture(autouse=True)
def box_zip(tmp_path_factory, monkeypatch):
    """Stands in for the plugins' Python, which is fetched otherwise."""
    archive = tmp_path_factory.mktemp('box') / 'python-wasi.zip'
    with zipfile.ZipFile(archive, 'w') as zipped:
        for name in ('python.wasm', 'lib/json/__init__.py', 'lib/pydoc_data/topics.py', 'elsewhere.txt'):
            zipped.writestr(name, name)
    monkeypatch.setitem(prepare.BOX, 'sha256', prepare.hashlib.sha256(archive.read_bytes()).hexdigest())
    fetch = prepare.download
    monkeypatch.setattr(prepare, 'download', lambda item: archive if item is prepare.BOX else fetch(item))


def test_the_engine_uses_the_versions_the_phone_pins():
    pins = prepare.pins()

    assert any(pin.startswith('yt-dlp==') for pin in pins)
    assert any(pin.startswith('yt-dlp-ejs==') for pin in pins)
    assert any(pin.startswith('gallery-dl==') for pin in pins)
    assert all('==' in pin for pin in pins)


def test_a_download_that_does_not_match_its_checksum_is_refused(tmp_path):
    file = tmp_path / 'python.zip'
    file.write_bytes(b'not the file python.org published')

    with pytest.raises(SystemExit, match='Not using it'):
        prepare.unpack_python(file, tmp_path / 'python')
    assert not (tmp_path / 'python').exists()

    with pytest.raises(SystemExit, match='Not using it'):
        prepare.place_quickjs(file, tmp_path / 'qjs.exe')
    with pytest.raises(SystemExit, match='Not using it'):
        prepare.place_box(file, tmp_path / 'box')
    assert not (tmp_path / 'box').exists()
    assert not (tmp_path / 'qjs.exe').exists()


def test_a_file_that_matches_its_checksum_is_used(tmp_path, monkeypatch):
    archive = tmp_path / 'python.zip'
    with zipfile.ZipFile(archive, 'w') as zipped:
        zipped.writestr('python.exe', 'MZ')
    monkeypatch.setitem(prepare.PYTHON, 'sha256', prepare.hashlib.sha256(archive.read_bytes()).hexdigest())

    prepare.unpack_python(archive, tmp_path / 'python')

    assert (tmp_path / 'python' / 'python.exe').read_text() == 'MZ'


def test_the_engine_folder_holds_the_launcher_the_engine_and_what_is_in_it(tmp_path, monkeypatch):
    def fake_install(target, for_windows):
        assert for_windows is False
        target.mkdir(parents=True)
        return {'yt-dlp': '2026.8.19'}

    monkeypatch.setattr(prepare, 'install_packages', fake_install)
    out = tmp_path / 'engine'

    prepare.main(['--host', '--out', str(out)])

    assert (out / 'run.py').is_file()
    assert (out / 'licenses' / 'quickjs-ng.txt').is_file()
    box = out / 'box'
    assert sorted(file.relative_to(box).as_posix() for file in box.rglob('*') if file.is_file()) == \
        ['lib/json/__init__.py', 'python.wasm', 'runner.py']
    engine = out / 'packages' / 'chaya_engine'
    assert (engine / 'cli.py').is_file() and (engine / 'extract.py').is_file()
    assert not list(engine.rglob('__pycache__'))
    assert json.loads((out / 'engine.json').read_text()) == {
        'packages': {'yt-dlp': '2026.8.19'}, 'python': None, 'quickjs': None, 'ffmpeg': None, 'whisper': None,
        'whisper_vulkan': None, 'listen': None, 'listen_vulkan': None, 'box': '3.14.2'}


def test_an_engine_prepared_again_starts_from_an_empty_folder(tmp_path, monkeypatch):
    monkeypatch.setattr(prepare, 'install_packages', lambda target, for_windows: target.mkdir(parents=True) or {})
    out = tmp_path / 'engine'
    out.mkdir()
    (out / 'left-over.txt').write_text('from an older engine')

    prepare.main(['--host', '--out', str(out)])

    assert not (out / 'left-over.txt').exists()


def test_the_ffmpeg_given_goes_in_with_its_licence(tmp_path, monkeypatch):
    monkeypatch.setattr(prepare, 'install_packages', lambda target, for_windows: target.mkdir(parents=True) or {})
    built = tmp_path / 'built'
    built.mkdir()
    (built / 'ffmpeg.exe').write_bytes(b'MZ')
    (built / 'ffmpeg-LICENSE.txt').write_text('ffmpeg (ffmpeg.exe), shipped with Chaya for Windows.\n'
                                              'FFmpeg n8.1.3, built from https://github.com/FFmpeg/FFmpeg\n')
    out = tmp_path / 'engine'

    prepare.main(['--host', '--out', str(out), '--ffmpeg', str(built / 'ffmpeg.exe')])

    assert (out / 'ffmpeg.exe').read_bytes() == b'MZ'
    assert 'n8.1.3' in (out / 'licenses' / 'ffmpeg.txt').read_text()
    assert json.loads((out / 'engine.json').read_text())['ffmpeg'] == 'n8.1.3'


def test_the_whisper_given_goes_in_with_its_licence(tmp_path, monkeypatch):
    monkeypatch.setattr(prepare, 'install_packages', lambda target, for_windows: target.mkdir(parents=True) or {})
    built = tmp_path / 'built'
    built.mkdir()
    (built / 'whisper-cli.exe').write_bytes(b'MZ')
    (built / 'whisper-LICENSE.txt').write_text('whisper-cli (whisper-cli.exe), shipped with Chaya for Windows.\n'
                                               'whisper.cpp v1.9.5, built from https://github.com/ggml-org/whisper.cpp\n')
    out = tmp_path / 'engine'

    prepare.main(['--host', '--out', str(out), '--whisper', str(built / 'whisper-cli.exe')])

    assert (out / 'whisper-cli.exe').read_bytes() == b'MZ'
    assert 'v1.9.5' in (out / 'licenses' / 'whisper.txt').read_text()
    assert json.loads((out / 'engine.json').read_text())['whisper'] == 'v1.9.5'


def test_the_vulkan_whisper_goes_in_beside_it_with_its_own_licence(tmp_path, monkeypatch):
    monkeypatch.setattr(prepare, 'install_packages', lambda target, for_windows: target.mkdir(parents=True) or {})
    built = tmp_path / 'built'
    built.mkdir()
    (built / 'whisper-cli.exe').write_bytes(b'MZ')
    (built / 'whisper-LICENSE.txt').write_text('whisper.cpp v1.9.5, built from https://github.com/ggml-org/whisper.cpp\n')
    (built / 'whisper-cli-vulkan.exe').write_bytes(b'MZ vulkan')
    (built / 'whisper-vulkan-LICENSE.txt').write_text('whisper-cli (whisper-cli-vulkan.exe)\n'
                                                      'whisper.cpp v1.9.5, built from https://github.com/ggml-org/whisper.cpp\n'
                                                      'With the headers of Khronos\' Vulkan-Headers v1.4.309\n')
    out = tmp_path / 'engine'

    prepare.main(['--host', '--out', str(out), '--whisper', str(built / 'whisper-cli.exe'),
                  '--whisper-vulkan', str(built / 'whisper-cli-vulkan.exe')])

    assert (out / 'whisper-cli-vulkan.exe').read_bytes() == b'MZ vulkan'
    assert (out / 'whisper-cli.exe').read_bytes() == b'MZ'
    assert 'Vulkan-Headers' in (out / 'licenses' / 'whisper-vulkan.txt').read_text()
    manifest = json.loads((out / 'engine.json').read_text())
    assert (manifest['whisper'], manifest['whisper_vulkan']) == ('v1.9.5', 'v1.9.5')


def test_coheres_listener_goes_in_for_the_processor_and_the_graphics_card(tmp_path, monkeypatch):
    monkeypatch.setattr(prepare, 'install_packages', lambda target, for_windows: {})
    built = tmp_path / 'built'
    built.mkdir()
    for program, licence in (('chaya-listen.exe', 'listen'), ('chaya-listen-vulkan.exe', 'listen-vulkan')):
        (built / program).write_bytes(program.encode())
        (built / f'{licence}-LICENSE.txt').write_text(
            'transcribe.cpp v0.6.0, built from https://github.com/handy-computer/transcribe.cpp\n')
    out = tmp_path / 'engine'

    prepare.main(['--host', '--out', str(out), '--listen', str(built / 'chaya-listen.exe'),
                  '--listen-vulkan', str(built / 'chaya-listen-vulkan.exe')])

    assert (out / 'chaya-listen.exe').read_bytes() == b'chaya-listen.exe'
    assert (out / 'chaya-listen-vulkan.exe').read_bytes() == b'chaya-listen-vulkan.exe'
    assert (out / 'licenses' / 'listen.txt').is_file() and (out / 'licenses' / 'listen-vulkan.txt').is_file()
    manifest = json.loads((out / 'engine.json').read_text())
    assert (manifest['listen'], manifest['listen_vulkan']) == ('v0.6.0', 'v0.6.0')


def test_a_whisper_without_its_licence_is_refused(tmp_path):
    (tmp_path / 'whisper-cli.exe').write_bytes(b'MZ')

    with pytest.raises(SystemExit, match='whisper-LICENSE'):
        prepare.place_program(tmp_path / 'whisper-cli.exe', tmp_path, 'whisper', 'x')


def test_an_ffmpeg_without_its_licence_is_refused(tmp_path):
    (tmp_path / 'ffmpeg.exe').write_bytes(b'MZ')

    with pytest.raises(SystemExit, match='LICENSE'):
        prepare.place_ffmpeg(tmp_path / 'ffmpeg.exe', tmp_path)


def test_a_model_pinned_unlike_hugging_faces_list_is_named():
    import check_models

    pins = [{'file': 'ggml-tiny.bin', 'size': 10, 'sha256': 'a' * 64},
            {'file': 'ggml-small.bin', 'size': 20, 'sha256': 'b' * 64},
            {'file': 'ggml-gone.bin', 'size': 30, 'sha256': 'c' * 64}]
    found = {'ggml-tiny.bin': (10, 'a' * 64), 'ggml-small.bin': (21, 'd' * 64)}

    assert check_models.problems(pins, found) == [
        'ggml-small.bin: size 21, pinned 20',
        f"ggml-small.bin: SHA-256 {'d' * 64}, pinned {'b' * 64}",
        'ggml-gone.bin: not listed on Hugging Face',
    ]
    assert check_models.problems(pins[:1], found) == []


def test_each_model_is_looked_for_in_the_repository_and_commit_it_is_fetched_from(tmp_path, monkeypatch, capsys):
    import check_models

    cohere = {**_valid_pin(model_id='cohere', file_name='cohere.gguf', default=False), 'engine': 'cohere',
              'repo': 'someone/cohere-gguf', 'commit': 'c' * 40}
    del cohere['dtw']
    tiny = _valid_pin(model_id='tiny', file_name='ggml-tiny.bin', default=True)
    asked = []

    def listed(url):
        asked.append(url)
        pin = cohere if 'cohere' in url else tiny
        return {pin['file']: (pin['size'], pin['sha256'])}

    pins_file = tmp_path / 'models.json'
    pins_file.write_text(json.dumps([tiny, cohere]), encoding='utf-8')
    monkeypatch.setattr(check_models, 'PINS', pins_file)
    monkeypatch.setattr(check_models, 'listed', listed)

    assert check_models.main([]) == 0, capsys.readouterr()
    assert asked == ['https://huggingface.co/api/models/ggerganov/whisper.cpp/tree/main',
                     f"https://huggingface.co/api/models/someone/cohere-gguf/tree/{'c' * 40}"]


@contextmanager
def _local_hf_server(responses):
    """Serve scripted (status, headers, body) responses over 127.0.0.1 and record received headers."""
    queue = list(responses)
    received_headers = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            received_headers.append(dict(self.headers.items()))
            status, headers, body = queue.pop(0) if len(queue) > 1 else queue[0]
            payload = body if isinstance(body, bytes) else json.dumps(body).encode('utf-8')
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(payload)))
            for key, value in headers.items():
                self.send_header(key, value)
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, format, *args):
            pass

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        host, port = server.server_address
        yield f'http://{host}:{port}/api/models/ggerganov/whisper.cpp/tree/main', received_headers
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def _valid_pin(model_id='tiny', file_name='ggml-tiny.bin', size=10, sha256='a' * 64, default=True):
    entry = {
        'id': model_id,
        'dtw': model_id,
        'name': model_id.title(),
        'file': file_name,
        'size': size,
        'sha256': sha256,
        'note': '',
    }
    if default:
        entry['default'] = True
    return entry


def test_listed_sends_user_agent_and_optional_hf_token(monkeypatch):
    import check_models

    listing_body = [{'path': 'ggml-tiny.bin', 'lfs': {'size': 10, 'oid': 'a' * 64}}]

    monkeypatch.delenv('HF_TOKEN', raising=False)
    with _local_hf_server([(200, {}, listing_body)]) as (url, headers):
        found = check_models.listed(url=url)
    assert found == {'ggml-tiny.bin': (10, 'a' * 64)}
    assert len(headers) == 1
    assert 'chaya' in headers[0].get('User-Agent', '').lower()
    assert 'Authorization' not in headers[0]

    monkeypatch.setenv('HF_TOKEN', 'hf_secret_token_value')
    with _local_hf_server([(200, {}, listing_body)]) as (url, headers):
        found = check_models.listed(url=url)
    assert found == {'ggml-tiny.bin': (10, 'a' * 64)}
    assert len(headers) == 1
    assert 'chaya' in headers[0].get('User-Agent', '').lower()
    assert headers[0].get('Authorization') == 'Bearer hf_secret_token_value'


def test_listed_retries_http_429_honoring_retry_after(monkeypatch):
    import check_models

    monkeypatch.delenv('HF_TOKEN', raising=False)
    listing_body = [{'path': 'ggml-tiny.bin', 'lfs': {'size': 10, 'oid': 'a' * 64}}]
    responses = [
        (429, {'Retry-After': '3'}, {'error': 'rate limited'}),
        (200, {}, listing_body),
    ]
    waits = []
    with _local_hf_server(responses) as (url, headers):
        found = check_models.listed(url=url, sleep=waits.append)

    assert found == {'ggml-tiny.bin': (10, 'a' * 64)}
    assert len(headers) == 2
    assert waits == [3.0]


def test_listed_retries_http_503_with_bounded_backoff(monkeypatch):
    import check_models

    monkeypatch.delenv('HF_TOKEN', raising=False)
    listing_body = [{'path': 'ggml-tiny.bin', 'lfs': {'size': 10, 'oid': 'a' * 64}}]
    responses = [
        (503, {}, {'error': 'service unavailable'}),
        (503, {}, {'error': 'still unavailable'}),
        (200, {}, listing_body),
    ]
    waits = []
    with _local_hf_server(responses) as (url, headers):
        found = check_models.listed(url=url, base_delay=1.5, sleep=waits.append)

    assert found == {'ggml-tiny.bin': (10, 'a' * 64)}
    assert len(headers) == 3
    assert waits == [1.5, 3.0]


def test_listed_caps_large_retry_after_by_per_attempt_and_total_wait(monkeypatch):
    import check_models

    monkeypatch.delenv('HF_TOKEN', raising=False)
    responses = [
        (429, {'Retry-After': '9999'}, {'error': 'rate limited'}),
    ]
    waits = []
    with _local_hf_server(responses) as (url, headers):
        with pytest.raises(check_models.ListingError, match='429'):
            check_models.listed(
                url=url,
                max_attempts=5,
                max_attempt_wait=10.0,
                max_total_wait=25.0,
                sleep=waits.append,
            )

    assert all(w <= 10.0 for w in waits)
    assert sum(waits) <= 25.0
    assert waits == [10.0, 10.0, 5.0]
    assert len(headers) == 4


def test_cli_retry_exhaustion_prints_diagnostic_without_leaking_hf_token(tmp_path, monkeypatch, capsys):
    import check_models

    pins_file = tmp_path / 'models.json'
    pins_file.write_text(json.dumps([_valid_pin()]), encoding='utf-8')
    secret = 'hf_super_secret_do_not_log_12345'
    monkeypatch.setenv('HF_TOKEN', secret)
    monkeypatch.setattr(check_models, 'PINS', pins_file)
    monkeypatch.setattr(check_models.time, 'sleep', lambda _s: None)

    responses = [(429, {'Retry-After': '1'}, {'error': 'too many requests'})]
    with _local_hf_server(responses) as (url, headers):
        monkeypatch.setattr(check_models, 'LISTING', url)
        code = check_models.main([])

    captured = capsys.readouterr()
    combined = captured.out + captured.err
    assert code == 1
    assert '429' in combined
    assert str(len(headers)) in combined
    assert 'HF_TOKEN' in combined
    assert secret not in combined


def test_cli_offline_validates_pins_without_making_network_requests(tmp_path, monkeypatch, capsys):
    import check_models

    pins_file = tmp_path / 'models.json'
    pins_file.write_text(json.dumps([_valid_pin()]), encoding='utf-8')
    monkeypatch.setattr(check_models, 'PINS', pins_file)

    with _local_hf_server([(500, {}, {'error': 'should not be called'})]) as (url, headers):
        monkeypatch.setattr(check_models, 'LISTING', url)
        code = check_models.main(['--offline'])

    assert code == 0
    assert headers == []
    assert '1' in capsys.readouterr().out


@pytest.mark.parametrize('payload, expected_fragment', [
    ('{not valid json', 'invalid JSON'),
    (json.dumps([]), 'non-empty'),
    (json.dumps([{'id': 'tiny'}]), 'missing'),
    (json.dumps([_valid_pin(size=0)]), 'size'),
    (json.dumps([_valid_pin(size=-5)]), 'size'),
    (json.dumps([_valid_pin(size=True)]), 'size'),
    (json.dumps([_valid_pin(sha256='A' * 64)]), 'sha256'),
    (json.dumps([_valid_pin(sha256='abc123')]), 'sha256'),
    (json.dumps([_valid_pin(model_id='tiny', file_name='a.bin', default=True),
                 _valid_pin(model_id='tiny', file_name='b.bin', default=False)]), 'duplicate id'),
    (json.dumps([_valid_pin(model_id='tiny', file_name='a.bin', default=True),
                 _valid_pin(model_id='small', file_name='a.bin', default=False)]), 'duplicate file'),
    (json.dumps([_valid_pin(default=False)]), 'default'),
    (json.dumps([{**_valid_pin(), 'retired': True}]), 'retired'),
    (json.dumps([{**_valid_pin(), 'engine': 'other'}]), 'engine'),
    (json.dumps([{**_valid_pin(), 'repo': 'someone/models', 'commit': 'main'}]), 'commit'),
    (json.dumps([_valid_pin(model_id='tiny', file_name='a.bin', default=True),
                 _valid_pin(model_id='small', file_name='b.bin', default=True)]), 'default'),
])
def test_cli_offline_and_live_reject_malformed_pins_before_network(
    tmp_path, monkeypatch, capsys, payload, expected_fragment
):
    import check_models

    pins_file = tmp_path / 'models.json'
    pins_file.write_text(payload, encoding='utf-8')
    monkeypatch.setattr(check_models, 'PINS', pins_file)

    with _local_hf_server([(200, {}, [])]) as (url, headers):
        monkeypatch.setattr(check_models, 'LISTING', url)
        assert check_models.main(['--offline']) == 1
        captured = capsys.readouterr()
        out_offline = (captured.out + captured.err).lower()
        assert expected_fragment.lower() in out_offline
        assert check_models.main([]) == 1
        assert headers == []


def test_listed_falls_back_to_backoff_on_non_numeric_retry_after_and_does_not_retry_404(monkeypatch):
    import check_models

    monkeypatch.delenv('HF_TOKEN', raising=False)
    listing_body = [{'path': 'ggml-tiny.bin', 'lfs': {'size': 10, 'oid': 'a' * 64}}]
    waits = []
    with _local_hf_server([
        (429, {'Retry-After': 'Wed, 21 Oct 2026 07:28:00 GMT'}, {'error': 'rate limited'}),
        (200, {}, listing_body),
    ]) as (url, headers):
        found = check_models.listed(url=url, base_delay=2.0, sleep=waits.append)
    assert found == {'ggml-tiny.bin': (10, 'a' * 64)}
    assert len(headers) == 2
    assert waits == [2.0]

    waits.clear()
    with _local_hf_server([(404, {}, {'error': 'not found'})]) as (url, headers):
        with pytest.raises(check_models.ListingError, match='HTTP 404 after 1 attempt'):
            check_models.listed(url=url, sleep=waits.append)
    assert len(headers) == 1
    assert waits == []


def test_cli_live_mode_succeeds_after_429_and_reports_pin_mismatch(tmp_path, monkeypatch, capsys):
    import check_models

    pins_file = tmp_path / 'models.json'
    pins_file.write_text(json.dumps([_valid_pin()]), encoding='utf-8')
    monkeypatch.delenv('HF_TOKEN', raising=False)
    monkeypatch.setattr(check_models, 'PINS', pins_file)
    monkeypatch.setattr(check_models.time, 'sleep', lambda _s: None)

    matching = [{'path': 'ggml-tiny.bin', 'lfs': {'size': 10, 'oid': 'a' * 64}}]
    with _local_hf_server([(429, {'Retry-After': '1'}, {'error': 'slow down'}), (200, {}, matching)]) as (url, headers):
        monkeypatch.setattr(check_models, 'LISTING', url)
        assert check_models.main([]) == 0
    assert len(headers) == 2
    assert 'All 1 speech models are pinned as Hugging Face lists them.' in capsys.readouterr().out

    mismatched = [{'path': 'ggml-tiny.bin', 'lfs': {'size': 99, 'oid': 'b' * 64}}]
    with _local_hf_server([(200, {}, mismatched)]) as (url, _headers):
        monkeypatch.setattr(check_models, 'LISTING', url)
        assert check_models.main([]) == 1
    out = capsys.readouterr().out
    assert 'ggml-tiny.bin: size 99, pinned 10' in out
    assert '1' in out


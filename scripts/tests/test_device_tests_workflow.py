"""Contract tests for device-tests.yml, build.yml (instrumented-tests), and .github/scripts/speech_models.py."""
from __future__ import annotations

import hashlib
import http.server
import importlib.util
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import urllib.error
import urllib.request
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / '.github' / 'workflows'
DEVICE_TESTS_YML = WORKFLOWS / 'device-tests.yml'
BUILD_YML = WORKFLOWS / 'build.yml'
SPEECH_MODELS_SCRIPT = ROOT / '.github' / 'scripts' / 'speech_models.py'

spec = importlib.util.spec_from_file_location('speech_models', SPEECH_MODELS_SCRIPT)
speech_models = importlib.util.module_from_spec(spec)
sys.modules['speech_models'] = speech_models
spec.loader.exec_module(speech_models)


def _job_block(workflow_text: str, job_name: str) -> str:
    """Return the YAML slice for a single top-level job under `jobs:`."""
    match = re.search(rf'^  {re.escape(job_name)}:\s*$', workflow_text, re.M)
    assert match, f'Job {job_name!r} not found'
    rest = workflow_text[match.start():]
    next_job = re.search(r'\n  [A-Za-z0-9_-]+:\s*\n', rest[1:])
    return rest[:next_job.start() + 1] if next_job else rest


@pytest.mark.parametrize('workflow_path, job_name', [
    (DEVICE_TESTS_YML, 'device'),
    (BUILD_YML, 'instrumented-tests'),
])
def test_emulator_job_isolates_memory_preresolves_utp_and_runs_offline(workflow_path: Path, job_name: str):
    block = _job_block(workflow_path.read_text(encoding='utf-8'), job_name)

    # Pre-build APKs and resolve UTP configurations before booting the emulator.
    build_pos = block.find('assembleDebug assembleDebugAndroidTest resolveUtpDependencies')
    emulator_pos = block.find('reactivecircus/android-emulator-runner@v2')
    assert build_pos != -1, f'{workflow_path.name}:{job_name} must pre-resolve UTP with assembleDebug & assembleDebugAndroidTest'
    assert emulator_pos != -1, f'{workflow_path.name}:{job_name} must run android-emulator-runner'
    assert build_pos < emulator_pos, f'{workflow_path.name}:{job_name} must build APKs and resolve UTP before booting emulator'

    # Stop Gradle and KotlinCompileDaemon and enable kernel fatal signal logging before booting the emulator.
    stop_pos = block.find('gradle --stop')
    kotlin_daemon_pos = block.find('KotlinCompileDaemon')
    fatal_signals_pos = block.find('kernel.print-fatal-signals=1')
    assert stop_pos != -1 and stop_pos < emulator_pos, f'{workflow_path.name}:{job_name} must stop Gradle daemons before emulator boot'
    assert kotlin_daemon_pos != -1 and kotlin_daemon_pos < emulator_pos, (
        f'{workflow_path.name}:{job_name} must stop KotlinCompileDaemon before emulator boot'
    )
    assert fatal_signals_pos != -1 and fatal_signals_pos < emulator_pos, (
        f'{workflow_path.name}:{job_name} must enable kernel.print-fatal-signals=1 before emulator boot'
    )

    # Emulator configuration mirrors emulator-check.yml.
    assert re.search(r'^\s+target:\s*default\s*$', block, re.M), f'{workflow_path.name}:{job_name} must use target: default'
    assert re.search(r'^\s+ram-size:\s*6144M\s*$', block, re.M), f'{workflow_path.name}:{job_name} must use ram-size: 6144M'
    assert re.search(r'^\s+cores:\s*3\s*$', block, re.M), f'{workflow_path.name}:{job_name} must use cores: 3'
    assert re.search(r'^\s+disable-animations:\s*true\s*$', block, re.M), (
        f'{workflow_path.name}:{job_name} must set disable-animations: true'
    )
    assert '-gpu lavapipe' in block, f'{workflow_path.name}:{job_name} must use -gpu lavapipe'
    assert '-feature -HardwareDecoder' in block, f'{workflow_path.name}:{job_name} must disable HardwareDecoder'

    # Offline, daemon-free instrumented test execution with local speech model mirror and @LiveNetwork exclusion.
    assert 'gradle connectedDebugAndroidTest --no-daemon --offline' in block, (
        f'{workflow_path.name}:{job_name} must run connectedDebugAndroidTest with --no-daemon --offline'
    )
    assert 'actions/cache@v4' in block and 'chaya-speech-models' in block, (
        f'{workflow_path.name}:{job_name} must cache speech models with actions/cache@v4'
    )
    assert 'chaya.speechModelBaseUrl' in block, (
        f'{workflow_path.name}:{job_name} must pass chaya.speechModelBaseUrl to instrumentation runner'
    )
    assert 'notAnnotation=com.chaya.app.LiveNetwork' in block, (
        f'{workflow_path.name}:{job_name} must exclude @LiveNetwork by default'
    )

    # Failure diagnostics capture free -m and dmesg OOM / fatal signal logs.
    assert 'free -m' in block and 'dmesg' in block and 'oom-kill' in block and 'fatal signal' in block, (
        f'{workflow_path.name}:{job_name} must capture free -m and dmesg OOM/signal logs on failure'
    )


def _emulator_script_lines(block: str) -> list[str]:
    """The lines of the android-emulator-runner step's `script: |` block, as the action receives them."""
    match = re.search(r'^(\s+)script:\s*\|\s*$', block, re.M)
    assert match, 'emulator step has no script: | block'
    indent = len(match.group(1))
    lines = []
    for line in block[match.end():].splitlines()[1:]:
        if line.strip() and len(line) - len(line.lstrip()) <= indent:
            break
        if line.strip():
            lines.append(line.strip())
    return lines


@pytest.mark.parametrize('workflow_path, job_name', [
    (DEVICE_TESTS_YML, 'device'),
    (BUILD_YML, 'instrumented-tests'),
])
def test_every_emulator_script_line_runs_whole_on_its_own(workflow_path: Path, job_name: str):
    # android-emulator-runner runs each line of `script` in its own `sh -c` (the job logs show
    # "/usr/bin/sh -c <line>"): a variable, trap, array, multi-line `if` or `\` continuation never reaches the
    # next line, and bash syntax does not parse at all.
    sh = shutil.which('sh')
    if sh is None:
        pytest.skip('sh is not installed')
    lines = _emulator_script_lines(_job_block(workflow_path.read_text(encoding='utf-8'), job_name))
    assert lines, f'{workflow_path.name}:{job_name} has an empty emulator script'
    for line in lines:
        assert not line.endswith('\\'), f'{workflow_path.name}:{job_name}: continued line: {line}'
        assert not re.match(r'^[A-Za-z_][A-Za-z0-9_]*(\+)?=', line), (
            f'{workflow_path.name}:{job_name}: an assignment is lost before the next line: {line}'
        )
        assert not line.startswith('trap '), f'{workflow_path.name}:{job_name}: a trap ends with its own line: {line}'
        parsed = subprocess.run([sh, '-n', '-c', line], capture_output=True, text=True)
        assert parsed.returncode == 0, f'{workflow_path.name}:{job_name}: sh cannot parse {line!r}: {parsed.stderr}'


def test_device_tests_workflow_exposes_live_network_dispatch_input_and_accurate_header():
    text = DEVICE_TESTS_YML.read_text(encoding='utf-8')
    assert re.search(r'^\s+live_network:\s*$', text, re.M), 'device-tests.yml must declare workflow_dispatch input live_network'
    assert re.search(r'^\s+type:\s*boolean\s*$', text, re.M)
    assert re.search(r'^\s+default:\s*false\s*$', text, re.M)
    assert 'LIVE_NETWORK: ${{ inputs.live_network == true }}' in text
    assert 'apart from one test that needs the internet' not in text
    assert '@LiveNetwork' in text.splitlines()[6] or '@LiveNetwork' in '\n'.join(text.splitlines()[:12])


def test_speech_models_script_parses_tiny_parakeet_and_tinyasr_pins_from_kotlin():
    pinned = speech_models.parse_speech_models()
    by_rel = {item.rel_path: item for item in pinned}

    assert 'ggml-tiny.bin' in by_rel
    assert 'parakeet-tdt-0.6b-v3/encoder.int8.onnx' in by_rel
    assert 'parakeet-tdt-0.6b-v3/decoder.int8.onnx' in by_rel
    assert 'parakeet-tdt-0.6b-v3/joiner.int8.onnx' in by_rel
    assert 'parakeet-tdt-0.6b-v3/tokens.txt' in by_rel
    assert len(pinned) == 7
    hindi = by_rel['tinyasr-hi-mr-ur/hi-mr-ur.tzf.gz']
    assert hindi.url.endswith('/models/hi-mr-ur.tzf.gz') and 'TelegramMessenger/TinyASR/resolve/' in hindi.url
    assert by_rel['tinyasr-hi-mr-ur/silero_vad.onnx.gz'].size == 1_936_861

    for item in pinned:
        assert item.size > 0
        assert len(item.sha256) == 64
        assert item.url.startswith('https://huggingface.co/')

    key_a = speech_models.cache_key(pinned)
    key_b = speech_models.cache_key(list(reversed(pinned)))
    assert len(key_a) == 16
    assert key_a == key_b


class _DaemonThreadingHTTPServer(http.server.ThreadingHTTPServer):
    daemon_threads = True


class _LocalModelServer:
    """In-process HTTP server bound to 127.0.0.1:0 for testing speech_models.verify_or_fetch."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._routes: dict[str, tuple[int, bytes]] = {}
        self.requests: list[str] = []

        owner = self

        class _Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args) -> None:  # noqa: A002 - stdlib signature
                return

            def do_GET(self) -> None:
                with owner._lock:
                    owner.requests.append(self.path)
                    status, body = owner._routes.get(self.path, (404, b'not found'))
                self.send_response(status)
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                if body:
                    self.wfile.write(body)

        self._httpd = _DaemonThreadingHTTPServer(('127.0.0.1', 0), _Handler)
        self.port = self._httpd.server_address[1]
        self._thread = threading.Thread(
            target=self._httpd.serve_forever,
            kwargs={'poll_interval': 0.01},
            daemon=True,
        )
        self._thread.start()

    def set_route(self, path: str, body: bytes = b'', status: int = 200) -> None:
        normalized = path if path.startswith('/') else f'/{path}'
        with self._lock:
            self._routes[normalized] = (status, body)

    def url(self, path: str) -> str:
        normalized = path if path.startswith('/') else f'/{path}'
        return f'http://127.0.0.1:{self.port}{normalized}'

    def close(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()
        self._thread.join(timeout=5)


@pytest.fixture
def model_http_server():
    server = _LocalModelServer()
    try:
        yield server
    finally:
        server.close()


def _pinned_file(
    rel_path: str,
    url: str,
    payload: bytes,
    model: str = 'TINY',
) -> speech_models.PinnedModelFile:
    return speech_models.PinnedModelFile(
        model=model,
        rel_path=rel_path,
        url=url,
        size=len(payload),
        sha256=hashlib.sha256(payload).hexdigest(),
    )


def test_speech_models_verify_or_fetch_skips_http_for_valid_cached_file(
    tmp_path: Path,
    model_http_server: _LocalModelServer,
):
    payload = b'verified-model-bytes'
    cache_dir = tmp_path / 'cache'
    cached_file = cache_dir / 'ggml-tiny.bin'
    cached_file.parent.mkdir(parents=True)
    cached_file.write_bytes(payload)

    model_http_server.set_route('/ggml-tiny.bin', payload)
    item = _pinned_file('ggml-tiny.bin', model_http_server.url('/ggml-tiny.bin'), payload)

    speech_models.verify_or_fetch(cache_dir, [item])

    assert model_http_server.requests == []
    assert cached_file.read_bytes() == payload
    assert list(cache_dir.rglob('*.part')) == []


def test_speech_models_verify_or_fetch_downloads_missing_and_nested_files(
    tmp_path: Path,
    model_http_server: _LocalModelServer,
):
    # Exceed the 256 KiB read chunk size in verify_or_fetch to exercise multi-chunk streaming.
    tiny_payload = bytes(range(256)) * 1200
    tokens_payload = b'blank 0\nhello 1\n'
    cache_dir = tmp_path / 'cache'

    model_http_server.set_route('/ggml-tiny.bin', tiny_payload)
    model_http_server.set_route('/parakeet-tdt-0.6b-v3/tokens.txt', tokens_payload)

    items = [
        _pinned_file('ggml-tiny.bin', model_http_server.url('/ggml-tiny.bin'), tiny_payload),
        _pinned_file(
            'parakeet-tdt-0.6b-v3/tokens.txt',
            model_http_server.url('/parakeet-tdt-0.6b-v3/tokens.txt'),
            tokens_payload,
            model='PARAKEET',
        ),
    ]

    speech_models.verify_or_fetch(cache_dir, items)

    assert model_http_server.requests == ['/ggml-tiny.bin', '/parakeet-tdt-0.6b-v3/tokens.txt']
    assert (cache_dir / 'ggml-tiny.bin').read_bytes() == tiny_payload
    assert (cache_dir / 'parakeet-tdt-0.6b-v3' / 'tokens.txt').read_bytes() == tokens_payload
    assert list(cache_dir.rglob('*.part')) == []


@pytest.mark.parametrize(
    'corrupt_cached_bytes',
    [
        pytest.param(b'short', id='wrong-size'),
        pytest.param(b'X' * len(b'verified-model-bytes'), id='wrong-sha256'),
    ],
)
def test_speech_models_verify_or_fetch_recovers_from_corrupt_cached_file(
    tmp_path: Path,
    model_http_server: _LocalModelServer,
    corrupt_cached_bytes: bytes,
):
    payload = b'verified-model-bytes'
    cache_dir = tmp_path / 'cache'
    cached_file = cache_dir / 'ggml-tiny.bin'
    cached_file.parent.mkdir(parents=True)
    cached_file.write_bytes(corrupt_cached_bytes)

    model_http_server.set_route('/ggml-tiny.bin', payload)
    item = _pinned_file('ggml-tiny.bin', model_http_server.url('/ggml-tiny.bin'), payload)

    speech_models.verify_or_fetch(cache_dir, [item])

    assert model_http_server.requests == ['/ggml-tiny.bin']
    assert cached_file.read_bytes() == payload
    assert list(cache_dir.rglob('*.part')) == []


@pytest.mark.parametrize(
    ('status', 'served_bytes', 'expected_exc'),
    [
        pytest.param(200, b'verified-model', RuntimeError, id='truncated-download'),
        pytest.param(200, b'Y' * len(b'verified-model-bytes'), RuntimeError, id='wrong-sha256-download'),
        pytest.param(500, b'internal server error', urllib.error.HTTPError, id='http-500'),
    ],
)
@pytest.mark.parametrize(
    'existing_bytes',
    [
        pytest.param(None, id='missing-target'),
        pytest.param(b'stale-corrupt-cache', id='existing-target'),
    ],
)
def test_speech_models_verify_or_fetch_rejects_bad_downloads_and_cleans_up_part(
    tmp_path: Path,
    model_http_server: _LocalModelServer,
    status: int,
    served_bytes: bytes,
    expected_exc: type[Exception],
    existing_bytes: bytes | None,
):
    payload = b'verified-model-bytes'
    cache_dir = tmp_path / 'cache'
    target = cache_dir / 'ggml-tiny.bin'
    if existing_bytes is not None:
        target.parent.mkdir(parents=True)
        target.write_bytes(existing_bytes)

    model_http_server.set_route('/ggml-tiny.bin', served_bytes, status=status)
    item = _pinned_file('ggml-tiny.bin', model_http_server.url('/ggml-tiny.bin'), payload)

    with pytest.raises(expected_exc) as exc_info:
        speech_models.verify_or_fetch(cache_dir, [item])

    if isinstance(exc_info.value, urllib.error.HTTPError):
        assert exc_info.value.code == status
    else:
        assert 'Model verification failed' in str(exc_info.value)

    assert model_http_server.requests == ['/ggml-tiny.bin']
    assert list(cache_dir.rglob('*.part')) == []
    if existing_bytes is None:
        assert not target.exists()
    else:
        assert target.read_bytes() == existing_bytes


def test_speech_models_serve_background_serves_files_immediately_and_cleans_up(tmp_path: Path):
    cache_dir = tmp_path / 'models'
    (cache_dir / 'parakeet-tdt-0.6b-v3').mkdir(parents=True)
    (cache_dir / 'ggml-tiny.bin').write_bytes(b'tiny-data')
    (cache_dir / 'parakeet-tdt-0.6b-v3' / 'tokens.txt').write_bytes(b'tokens-data')
    pid_file = tmp_path / 'server.pid'

    # Pick an ephemeral free port by binding then closing a socket.
    import socket
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]

    speech_models.serve_background(cache_dir, port, pid_file)
    pid = int(pid_file.read_text(encoding='utf-8').strip())
    try:
        with urllib.request.urlopen(f'http://127.0.0.1:{port}/ggml-tiny.bin', timeout=5) as resp:
            assert resp.read() == b'tiny-data'
        with urllib.request.urlopen(f'http://127.0.0.1:{port}/parakeet-tdt-0.6b-v3/tokens.txt', timeout=5) as resp:
            assert resp.read() == b'tokens-data'
    finally:
        os.kill(pid, signal.SIGTERM)

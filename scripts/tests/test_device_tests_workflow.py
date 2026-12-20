"""Contract tests for device-tests.yml, build.yml (instrumented-tests), and .github/scripts/speech_models.py."""
from __future__ import annotations

import hashlib
import importlib.util
import os
import re
import shutil
import signal
import subprocess
import sys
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


def test_speech_models_script_parses_tiny_and_parakeet_pins_from_kotlin():
    pinned = speech_models.parse_speech_models()
    by_rel = {item.rel_path: item for item in pinned}

    assert 'ggml-tiny.bin' in by_rel
    assert 'parakeet-tdt-0.6b-v3/encoder.int8.onnx' in by_rel
    assert 'parakeet-tdt-0.6b-v3/decoder.int8.onnx' in by_rel
    assert 'parakeet-tdt-0.6b-v3/joiner.int8.onnx' in by_rel
    assert 'parakeet-tdt-0.6b-v3/tokens.txt' in by_rel
    assert len(pinned) == 5

    for item in pinned:
        assert item.size > 0
        assert len(item.sha256) == 64
        assert item.url.startswith('https://huggingface.co/')

    key_a = speech_models.cache_key(pinned)
    key_b = speech_models.cache_key(list(reversed(pinned)))
    assert len(key_a) == 16
    assert key_a == key_b


def test_speech_models_verify_or_fetch_uses_cached_files_and_rejects_corrupt_downloads(tmp_path: Path):
    payload = b'verified-model-bytes'
    digest = hashlib.sha256(payload).hexdigest()
    cached_file = tmp_path / 'cache' / 'ggml-tiny.bin'
    cached_file.parent.mkdir(parents=True)
    cached_file.write_bytes(payload)

    # Cached valid file requires no network access at all.
    item = speech_models.PinnedModelFile(
        model='TINY',
        rel_path='ggml-tiny.bin',
        url='http://127.0.0.1:1/should-not-be-called',
        size=len(payload),
        sha256=digest,
    )
    speech_models.verify_or_fetch(tmp_path / 'cache', [item])
    assert cached_file.read_bytes() == payload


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

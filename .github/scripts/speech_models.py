#!/usr/bin/env python3
"""Caches, verifies, and locally serves pinned Android speech models for CI device tests.

Reads the pinned model definitions directly from app/src/main/java/com/chaya/app/speech/SpeechModels.kt
so CI never duplicates URLs, byte sizes, or SHA-256 sums.
"""
from __future__ import annotations

import argparse
import functools
import hashlib
import http.server
import os
import re
import sys
import urllib.request
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SPEECH_MODELS_KT = ROOT / 'app' / 'src' / 'main' / 'java' / 'com' / 'chaya' / 'app' / 'speech' / 'SpeechModels.kt'
MODELS_FOR_DEVICE_TESTS = ('TINY', 'PARAKEET', 'TINYASR_HI_MR_UR')


@dataclass(frozen=True)
class PinnedModelFile:
    model: str
    rel_path: str
    url: str
    size: int
    sha256: str


def _extract_enum_block(source_text: str, name: str) -> str:
    match = re.search(rf'^\s*{re.escape(name)}\s*\(', source_text, re.M)
    if not match:
        raise ValueError(f'Could not find SpeechModel.{name} in SpeechModels.kt')
    start = match.end() - 1
    depth = 0
    for idx in range(start, len(source_text)):
        ch = source_text[idx]
        if ch == '(':
            depth += 1
        elif ch == ')':
            depth -= 1
            if depth == 0:
                return source_text[start:idx + 1]
    raise ValueError(f'Unterminated SpeechModel.{name} entry in SpeechModels.kt')


def parse_speech_models(kt_path: Path = SPEECH_MODELS_KT, models: tuple[str, ...] = MODELS_FOR_DEVICE_TESTS) -> list[PinnedModelFile]:
    """Extracts pinned model files (URL, size, SHA-256, relative path) from SpeechModels.kt."""
    text = kt_path.read_text(encoding='utf-8')
    default_source_match = re.search(r'const\s+val\s+SOURCE\s*=\s*"([^"]+)"', text)
    if not default_source_match:
        raise ValueError('Could not find SpeechModels.SOURCE in SpeechModels.kt')
    default_source = default_source_match.group(1).rstrip('/')
    model_file = r'ModelFile\(\s*"([^"]+)"\s*,\s*([0-9_]+)\s*,\s*"([0-9a-fA-F]{64})"\s*\)'

    pinned: list[PinnedModelFile] = []
    for model_name in models:
        block = _extract_enum_block(text, model_name)
        source_match = re.search(r'source\s*=\s*"([^"]+)"', block)
        folder_match = re.search(r'folder\s*=\s*"([^"]*)"', block)
        base_url = (source_match.group(1) if source_match else default_source).rstrip('/')
        folder = folder_match.group(1).strip('/') if folder_match else ''

        files = re.findall(model_file, block)
        if not files:
            raise ValueError(f'No ModelFile entries found for SpeechModel.{model_name}')
        if model_name.startswith('TINYASR_'):
            # TinyASR's entries name only their own file: where they come from and the voice detector each also has are
            # constants, and the folder is named after the file, as SpeechModel's constructor for them does.
            source_match = re.search(r'TINYASR_SOURCE\s*=\s*"([^"]+)"', text)
            voice_match = re.search(r'TINYASR_VOICE\s*=\s*' + model_file, text)
            if not source_match or not voice_match:
                raise ValueError('Could not find TINYASR_SOURCE and TINYASR_VOICE in SpeechModels.kt')
            base_url = source_match.group(1).rstrip('/')
            folder = f"tinyasr-{files[0][0].removesuffix('.tzf.gz')}"
            files.append(voice_match.groups())
        for filename, raw_size, digest in files:
            size = int(raw_size.replace('_', ''))
            rel_path = f'{folder}/{filename}' if folder else filename
            pinned.append(PinnedModelFile(
                model=model_name,
                rel_path=rel_path,
                url=f'{base_url}/{filename}',
                size=size,
                sha256=digest.lower(),
            ))
    return pinned


def cache_key(files: list[PinnedModelFile]) -> str:
    """Deterministic cache key derived from the pinned paths, sizes, and SHA-256 sums."""
    digest = hashlib.sha256()
    for item in sorted(files, key=lambda f: f.rel_path):
        digest.update(f'{item.rel_path}:{item.size}:{item.sha256}\n'.encode('utf-8'))
    return digest.hexdigest()[:16]


def file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open('rb') as handle:
        while True:
            chunk = handle.read(256 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def verify_or_fetch(cache_dir: Path, files: list[PinnedModelFile]) -> None:
    """Ensures every pinned model file exists in cache_dir with its exact size and SHA-256."""
    cache_dir.mkdir(parents=True, exist_ok=True)
    for item in files:
        target = cache_dir / item.rel_path
        if target.is_file() and target.stat().st_size == item.size and file_sha256(target) == item.sha256:
            print(f'cached: {item.rel_path} ({item.size} bytes)', flush=True)
            continue

        target.parent.mkdir(parents=True, exist_ok=True)
        part = target.with_name(target.name + '.part')
        print(f'fetching: {item.rel_path} from {item.url}', flush=True)
        digest = hashlib.sha256()
        total = 0
        try:
            with urllib.request.urlopen(item.url, timeout=120) as response, part.open('wb') as out:
                while True:
                    chunk = response.read(256 * 1024)
                    if not chunk:
                        break
                    out.write(chunk)
                    digest.update(chunk)
                    total += len(chunk)
            got = digest.hexdigest()
            if total != item.size or got != item.sha256:
                raise RuntimeError(
                    f'Model verification failed for {item.rel_path}: '
                    f'expected {item.size} bytes / {item.sha256}, got {total} bytes / {got}'
                )
            os.replace(part, target)
        except Exception:
            part.unlink(missing_ok=True)
            raise


class _QuietHandler(http.server.SimpleHTTPRequestHandler):
    def log_message(self, format: str, *args) -> None:  # noqa: A002 - stdlib signature
        return


def serve_background(directory: Path, port: int, pid_file: Path) -> None:
    """Starts a local HTTP server bound to 127.0.0.1:<port> in the background, returning only once listening."""
    if not directory.is_dir():
        raise RuntimeError(f'Speech model cache directory does not exist: {directory}')

    read_fd, write_fd = os.pipe()
    pid = os.fork()
    if pid > 0:
        os.close(write_fd)
        with os.fdopen(read_fd, 'r', encoding='utf-8') as pipe:
            status = pipe.read().strip()
        if status != 'READY':
            raise RuntimeError(f'Failed to start local speech model server: {status or "unknown error"}')
        return

    os.close(read_fd)
    try:
        os.setsid()
        handler = functools.partial(_QuietHandler, directory=str(directory))
        server = http.server.ThreadingHTTPServer(('127.0.0.1', port), handler)
        pid_file.parent.mkdir(parents=True, exist_ok=True)
        pid_file.write_text(f'{os.getpid()}\n', encoding='utf-8')
        with os.fdopen(write_fd, 'w', encoding='utf-8') as pipe:
            pipe.write('READY\n')
            pipe.flush()
    except Exception as exc:  # noqa: BLE001
        try:
            with os.fdopen(write_fd, 'w', encoding='utf-8') as pipe:
                pipe.write(f'ERROR: {exc}\n')
                pipe.flush()
        except OSError:
            pass
        os._exit(1)

    with open(os.devnull, 'rb') as devnull_in, open(os.devnull, 'wb') as devnull_out:
        os.dup2(devnull_in.fileno(), 0)
        os.dup2(devnull_out.fileno(), 1)
        os.dup2(devnull_out.fileno(), 2)
    try:
        server.serve_forever()
    finally:
        server.server_close()
    os._exit(0)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest='command', required=True)

    sub.add_parser('cache-key', help='Print a cache key derived from pinned SpeechModels.kt SHA-256 sums')

    fetch_cmd = sub.add_parser('fetch', help='Verify cached speech models and download any missing files')
    fetch_cmd.add_argument('--dir', type=Path, required=True, help='Cache directory')

    serve_cmd = sub.add_parser('serve', help='Serve cached speech models on 127.0.0.1 in the background')
    serve_cmd.add_argument('--dir', type=Path, required=True, help='Cache directory')
    serve_cmd.add_argument('--port', type=int, default=18080, help='Local port to bind')
    serve_cmd.add_argument('--pid-file', type=Path, required=True, help='File to record server PID')

    args = parser.parse_args(argv)
    if args.command == 'cache-key':
        print(cache_key(parse_speech_models()))
        return 0
    if args.command == 'fetch':
        verify_or_fetch(args.dir.expanduser(), parse_speech_models())
        return 0
    if args.command == 'serve':
        serve_background(args.dir.expanduser(), args.port, args.pid_file)
        return 0
    raise AssertionError(f'Unhandled command: {args.command}')


if __name__ == '__main__':
    sys.exit(main())

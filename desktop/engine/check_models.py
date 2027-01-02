"""Checks the speech models Chaya pins (desktop/core/src/speech/models.json) against Hugging Face's own lists
of the repositories they come from: each file's size, and the SHA-256 its storage names it by. CI runs it, so a pin that is wrong
fails the build rather than every person's first fetch.

    python desktop/engine/check_models.py
    python desktop/engine/check_models.py --offline
"""
import argparse
import json
import math
import os
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

PINS = Path(__file__).resolve().parents[1] / 'core' / 'src' / 'speech' / 'models.json'
LISTING = 'https://huggingface.co/api/models/{repo}/tree/{commit}'
# Where a model is that names no repository of its own, as models.rs has it.
WHISPER = ('ggerganov/whisper.cpp', 'main')
ENGINES = ('whisper', 'cohere')
USER_AGENT = 'chaya-check-models/1.0 (+https://github.com/katariyaVivek/chaya)'
REQUIRED_FIELDS = ('id', 'name', 'file', 'size', 'sha256')
SHA256_RE = re.compile(r'^[0-9a-f]{64}$')
COMMIT_RE = re.compile(r'^[0-9a-f]{40}$')

DEFAULT_MAX_ATTEMPTS = 5
DEFAULT_BASE_DELAY = 2.0
DEFAULT_MAX_ATTEMPT_WAIT = 30.0
DEFAULT_MAX_TOTAL_WAIT = 60.0


class ListingError(RuntimeError):
    """Raised when the Hugging Face model listing cannot be fetched."""


def _parse_retry_after(value):
    """Parse a numeric Retry-After header value in seconds, or return None if absent/invalid."""
    if value is None:
        return None
    try:
        seconds = float(value.strip())
    except ValueError:
        return None
    if not math.isfinite(seconds) or seconds < 0:
        return None
    return seconds


def _request_headers():
    """HTTP headers for Hugging Face API requests, attaching HF_TOKEN when configured."""
    headers = {
        'User-Agent': USER_AGENT,
        'Accept': 'application/json',
    }
    token = os.environ.get('HF_TOKEN', '').strip()
    if token:
        headers['Authorization'] = f'Bearer {token}'
    return headers


def validate_pins(pins):
    """Validate local models.json structure, types, uniqueness, and default selection."""
    if not isinstance(pins, list) or not pins:
        return ['models.json must be a non-empty JSON array']

    errors = []
    seen_ids = set()
    seen_files = set()
    default_count = 0

    for index, model in enumerate(pins):
        if not isinstance(model, dict):
            errors.append(f'entry {index}: must be a JSON object')
            continue

        raw_id = model.get('id')
        label = raw_id if isinstance(raw_id, str) and raw_id.strip() else f'entry {index}'

        missing = [field for field in REQUIRED_FIELDS if field not in model]
        if missing:
            errors.append(f"{label}: missing required field(s): {', '.join(missing)}")

        engine = model.get('engine', 'whisper')
        if engine not in ENGINES:
            errors.append(f'{label}: engine must be one of {", ".join(ENGINES)}')
        if engine == 'whisper' and 'dtw' not in model:
            errors.append(f'{label}: missing required field(s): dtw')
        if 'repo' in model and not COMMIT_RE.match(str(model.get('commit', ''))):
            errors.append(f'{label}: commit must name the commit of {model["repo"]} that is pinned')

        for field in ('id', 'dtw', 'name', 'file'):
            if field in model and (not isinstance(model[field], str) or not model[field].strip()):
                errors.append(f'{label}: {field} must be a non-empty string')

        if 'size' in model:
            size = model['size']
            if isinstance(size, bool) or not isinstance(size, int) or size <= 0:
                errors.append(f'{label}: size must be a positive integer')

        if 'sha256' in model:
            sha256 = model['sha256']
            if not isinstance(sha256, str) or not SHA256_RE.match(sha256):
                errors.append(f'{label}: sha256 must be a 64-character lowercase hex string')

        if 'default' in model:
            if not isinstance(model['default'], bool):
                errors.append(f'{label}: default must be a boolean')
            elif model['default'] is True:
                default_count += 1
                if model.get('retired'):
                    errors.append(f'{label}: a retired model cannot be the default')

        if isinstance(raw_id, str) and raw_id.strip():
            if raw_id in seen_ids:
                errors.append(f'{label}: duplicate id {raw_id!r}')
            else:
                seen_ids.add(raw_id)

        raw_file = model.get('file')
        if isinstance(raw_file, str) and raw_file.strip():
            if raw_file in seen_files:
                errors.append(f'{label}: duplicate file {raw_file!r}')
            else:
                seen_files.add(raw_file)

    if default_count != 1:
        errors.append(f'expected exactly 1 default model, found {default_count}')

    return errors


def load_pins(path=None):
    """Read and validate the local pins JSON file, returning (pins, errors)."""
    target = PINS if path is None else Path(path)
    try:
        raw = target.read_text(encoding='utf-8')
    except OSError as err:
        return None, [f'{target.name}: could not read file ({err})']
    try:
        pins = json.loads(raw)
    except json.JSONDecodeError as err:
        return None, [f'{target.name}: invalid JSON ({err})']
    return pins, validate_pins(pins)


def source(model):
    """(repository, commit) a model is fetched from."""
    return model.get('repo', WHISPER[0]), model.get('commit', WHISPER[1])


def listed(
    url=None,
    *,
    timeout=60,
    max_attempts=DEFAULT_MAX_ATTEMPTS,
    base_delay=DEFAULT_BASE_DELAY,
    max_attempt_wait=DEFAULT_MAX_ATTEMPT_WAIT,
    max_total_wait=DEFAULT_MAX_TOTAL_WAIT,
    sleep=None,
):
    """{file: (size, sha256)} for every file Hugging Face lists at url, by default whisper.cpp's models."""
    target = LISTING.format(repo=WHISPER[0], commit=WHISPER[1]) if url is None else url
    sleep_fn = time.sleep if sleep is None else sleep
    headers = _request_headers()
    attempts = max(1, int(max_attempts))
    total_waited = 0.0

    for attempt in range(1, attempts + 1):
        request = urllib.request.Request(target, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as answer:
                entries = json.load(answer)
            return {
                e['path']: (e.get('lfs', {}).get('size', e.get('size')), e.get('lfs', {}).get('oid'))
                for e in entries
            }
        except urllib.error.HTTPError as err:
            status = err.code
            retry_after = _parse_retry_after(err.headers.get('Retry-After') if err.headers else None)
            err.close()

            retryable = status == 429 or 500 <= status < 600
            if not retryable:
                raise ListingError(
                    f'Hugging Face listing failed with HTTP {status} after {attempt} attempt(s). '
                    'Set HF_TOKEN in the environment if authentication is required.'
                ) from None

            if attempt >= attempts:
                raise ListingError(
                    f'Hugging Face listing failed with HTTP {status} after {attempt} attempt(s). '
                    'Set HF_TOKEN in the environment to authenticate requests and raise rate limits.'
                ) from None

            raw_delay = retry_after if retry_after is not None else base_delay * (2 ** (attempt - 1))
            capped_delay = min(raw_delay, max_attempt_wait)
            remaining = max_total_wait - total_waited
            if capped_delay > 0 and remaining <= 0:
                raise ListingError(
                    f'Hugging Face listing failed with HTTP {status} after {attempt} attempt(s) '
                    '(retry wait cap reached). '
                    'Set HF_TOKEN in the environment to authenticate requests and raise rate limits.'
                ) from None

            wait = min(capped_delay, max(0.0, remaining))
            sleep_fn(wait)
            total_waited += wait
        except (urllib.error.URLError, TimeoutError) as err:
            raise ListingError(
                f'Hugging Face listing failed after {attempt} attempt(s): {err.reason if hasattr(err, "reason") else err}'
            ) from None


def problems(pins, found):
    """What differs between the pins and what Hugging Face lists, one line each."""
    out = []
    for model in pins:
        size, sha256 = found.get(model['file'], (None, None))
        if size is None:
            out.append(f"{model['file']}: not listed on Hugging Face")
            continue
        if size != model['size']:
            out.append(f"{model['file']}: size {size}, pinned {model['size']}")
        if sha256 != model['sha256']:
            out.append(f"{model['file']}: SHA-256 {sha256}, pinned {model['sha256']}")
    return out


def main(argv=None):
    parser = argparse.ArgumentParser(description='Verify pinned speech models.')
    parser.add_argument(
        '--offline',
        action='store_true',
        help='Validate local models.json integrity without querying Hugging Face.',
    )
    args = parser.parse_args(argv)

    pins, local_errors = load_pins(PINS)
    if local_errors:
        for line in local_errors:
            print(line, file=sys.stderr)
        print(f'{len(local_errors)} local validation error(s) in {PINS.name}.', file=sys.stderr)
        return 1

    if args.offline:
        print(f'All {len(pins)} speech model pins in {PINS.name} are valid (offline).')
        return 0

    wrong = []
    for repo, commit in dict.fromkeys(source(model) for model in pins):
        try:
            found = listed(LISTING.format(repo=repo, commit=commit))
        except ListingError as err:
            print(f'{repo}: {err}', file=sys.stderr)
            return 1
        wrong += problems([model for model in pins if source(model) == (repo, commit)], found)
    for line in wrong:
        print(line)
    if wrong:
        print(f'{len(wrong)} pin(s) in {PINS.name} differ from Hugging Face.')
        return 1
    print(f'All {len(pins)} speech models are pinned as Hugging Face lists them.')
    return 0


if __name__ == '__main__':
    sys.exit(main())

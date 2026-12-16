#!/usr/bin/env python3
"""Chaya's verification kit: one command that sets up what the checks need, runs the checks CI runs for the areas a
change touches, and gives one answer.

    python3 scripts/verify.py                # what changed since origin/main: commits, staged and unstaged edits
    python3 scripts/verify.py --all          # every area
    python3 scripts/verify.py --only android,desktop
    python3 scripts/verify.py --list         # what would run, and why; runs nothing
    python3 scripts/verify.py --setup        # only set up (the cloud environment's setup script runs this)

It exits 0 when every check passed (a flaky one, which failed and then passed on its own, counts as passed and is
named), 1 when any failed, 2 when a check could not run here. Each check's full output is in build/verify/<check>.log,
and the summary in build/verify/summary.json, for people and for agents.

The areas follow CI's own path rules (.github/workflows/build.yml, engine.yml, desktop.yml, lint.yml), so a change
that passes here runs the same checks there. Standard library only, so it runs before anything is installed.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import xml.etree.ElementTree as ElementTree
import zipfile
from dataclasses import asdict, dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'build' / 'verify'
CACHE = Path(os.environ.get('CHAYA_VERIFY_CACHE', Path.home() / '.cache' / 'chaya-verify'))
VENV = CACHE / 'venv'
LINT_BIN = CACHE / 'bin'
RUFF_VERSION = '0.17.7'
BIOME_VERSION = '2.6.11'
SHELLCHECK_VERSION = '0.12.0'
ACTIONLINT_VERSION = '1.7.12'
GRADLE = ['gradle', '--max-workers=2', '--console=plain']
SDK_PACKAGES = ['platform-tools', 'platforms;android-36', 'build-tools;36.0.0']
# What the Windows app's build needs on Linux to compile (Tauri on WebKitGTK).
LINUX_APP_PACKAGES = [
    'libwebkit2gtk-4.1-dev',
    'libgtk-3-dev',
    'librsvg2-dev',
    'libayatana-appindicator3-dev',
    'libsoup-3.0-dev',
    'pkg-config',
]

# ---------------------------------------------------------------------------------------------------------------- #
# Which areas a change touches: CI's path rules, written once here
# ---------------------------------------------------------------------------------------------------------------- #

# build.yml: everything but Chaya for Windows, the docs and top-level Markdown builds the phone.
NOT_ANDROID = re.compile(r'^(desktop/|docs/|\.github/workflows/desktop[^/]*\.yml$|[^/]+\.md$)')
# build.yml: only these make the build run Android Lint.
ANDROID_MAIN_CODE = (
    'app/src/main/',
    'app/build.gradle.kts',
    'gradle/',
    'build.gradle.kts',
    'settings.gradle.kts',
    'gradle.properties',
)
ENGINE = ('app/src/main/python/', 'app/src/test/python/', 'app/build.gradle.kts', '.github/workflows/engine.yml')
DESKTOP = (
    'desktop/',
    'app/src/main/python/',
    'app/src/main/assets/adblock/',
    'app/build.gradle.kts',
    '.github/workflows/desktop.yml',
    '.github/workflows/desktop-design.yml',
)
KIT = ('scripts/', '.github/workflows/verify.yml')
LINT = ('**.py', '**.js', '**.mjs', '**.cjs', '**.sh', '.github/workflows/*.yml', 'ruff.toml', 'biome.json')
AREAS = ('android', 'engine', 'desktop', 'kit', 'lint')


def matches_lint(path: str) -> bool:
    """Whether [path] matches any of CI's lint.yml path patterns."""
    for pattern in LINT:
        if pattern.startswith('**.'):
            if path.endswith(pattern[2:]):
                return True
        elif pattern.endswith('/*.yml'):
            prefix = pattern[: -len('*.yml')]
            if path.startswith(prefix) and path.endswith('.yml') and '/' not in path[len(prefix) :]:
                return True
        elif path == pattern:
            return True
    return False


def areas_for(paths: list[str]) -> dict[str, str]:
    """{area: why} for the areas the changed [paths] touch, in CI's terms."""
    found: dict[str, str] = {}

    def note(area: str, path: str) -> None:
        found.setdefault(area, path)

    for path in paths:
        if not NOT_ANDROID.match(path):
            note('android', path)
        if path.startswith(ENGINE):
            note('engine', path)
        if path.startswith(DESKTOP):
            note('desktop', path)
        if path.startswith(KIT):
            note('kit', path)
        if matches_lint(path):
            note('lint', path)
    return {area: f'changed: {found[area]}' for area in AREAS if area in found}


def lints_android(paths: list[str]) -> bool:
    """Whether CI runs Android Lint for these paths."""
    return any(path.startswith(ANDROID_MAIN_CODE) for path in paths)


def changed_paths(base: str) -> list[str]:
    """Paths changed since [base]: what is committed on this branch, staged, unstaged, and new files git does not
    ignore."""

    def lines(*args: str) -> list[str]:
        answer = subprocess.run(['git', *args], cwd=ROOT, capture_output=True, text=True)
        return answer.stdout.split() if answer.returncode == 0 else []

    merge_base = subprocess.run(['git', 'merge-base', base, 'HEAD'], cwd=ROOT, capture_output=True, text=True)
    since = merge_base.stdout.strip() if merge_base.returncode == 0 else base
    paths = lines('diff', '--name-only', since) + lines('ls-files', '--others', '--exclude-standard')
    return sorted(set(paths))


# ---------------------------------------------------------------------------------------------------------------- #
# Reading results
# ---------------------------------------------------------------------------------------------------------------- #


@dataclass
class Counts:
    passed: int = 0
    failed: int = 0
    skipped: int = 0
    failing: list[str] = field(default_factory=list)

    def __str__(self) -> str:
        text = f'{self.passed} passed, {self.failed} failed'
        return text + (f', {self.skipped} skipped' if self.skipped else '')


def junit_counts(folder: Path) -> Counts:
    """Counts from the JUnit XML reports in [folder]; [Counts.failing] names each failing test's class."""
    counts = Counts()
    for report in sorted(folder.glob('TEST-*.xml')):
        try:
            suite = ElementTree.parse(report).getroot()
        except ElementTree.ParseError:
            continue
        for case in suite.iter('testcase'):
            if case.find('failure') is not None or case.find('error') is not None:
                counts.failed += 1
                name = case.get('classname', suite.get('name', '?'))
                if name not in counts.failing:
                    counts.failing.append(name)
            elif case.find('skipped') is not None:
                counts.skipped += 1
            else:
                counts.passed += 1
    return counts


CARGO_RESULT = re.compile(r'^test result: \w+\. (\d+) passed; (\d+) failed; (\d+) ignored', re.M)
CARGO_FAILING = re.compile(r'^test (\S+) \.\.\. FAILED$', re.M)


def cargo_counts(output: str) -> Counts:
    """Counts summed over every "test result" line cargo printed."""
    counts = Counts()
    for passed, failed, ignored in CARGO_RESULT.findall(output):
        counts.passed += int(passed)
        counts.failed += int(failed)
        counts.skipped += int(ignored)
    counts.failing = sorted(set(CARGO_FAILING.findall(output)))
    return counts


PYTEST_RESULT = re.compile(r'(\d+) (passed|failed|skipped|error|errors)\b')
NODE_RESULT = re.compile(r'^# (pass|fail|skipped) (\d+)$', re.M)


def pytest_counts(output: str) -> Counts:
    counts = Counts()
    for number, kind in PYTEST_RESULT.findall(output.strip().splitlines()[-1] if output.strip() else ''):
        if kind == 'passed':
            counts.passed += int(number)
        elif kind == 'skipped':
            counts.skipped += int(number)
        else:
            counts.failed += int(number)
    return counts


def node_counts(output: str) -> Counts:
    counts = Counts()
    for kind, number in NODE_RESULT.findall(output):
        setattr(counts, {'pass': 'passed', 'fail': 'failed', 'skipped': 'skipped'}[kind], int(number))
    return counts


def engine_pins() -> list[str]:
    """The Python packages the app ships, at the versions app/build.gradle.kts pins (as engine.yml reads them)."""
    return re.findall(r'"([A-Za-z0-9._-]+==[^"]+)"', (ROOT / 'app' / 'build.gradle.kts').read_text())


# ---------------------------------------------------------------------------------------------------------------- #
# Setting up: each step looks first and does only what is missing, so running it again costs nothing
# ---------------------------------------------------------------------------------------------------------------- #


def say(text: str) -> None:
    print(text, flush=True)


def run_quiet(command: list[str], **kwargs) -> subprocess.CompletedProcess:
    return subprocess.run(command, capture_output=True, text=True, **kwargs)


def android_sdk() -> Path | None:
    """Where the Android SDK is: local.properties' sdk.dir, then ANDROID_HOME / ANDROID_SDK_ROOT, then /opt."""
    properties = ROOT / 'local.properties'
    if properties.exists():
        for line in properties.read_text().splitlines():
            if line.startswith('sdk.dir='):
                return Path(line.split('=', 1)[1].strip())
    for name in ('ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        if os.environ.get(name):
            return Path(os.environ[name])
    return Path('/opt/android-sdk') if Path('/opt/android-sdk').exists() else None


def newest_command_line_tools(listing: str) -> str:
    """The newest Linux command-line tools archive Google's repository listing names. The listing keeps old builds
    too, in no particular order, so the highest build number wins."""
    names = re.findall(r'<url>(commandlinetools-linux-(\d+)_latest\.zip)</url>', listing)
    if not names:
        raise RuntimeError("Google's repository listing names no command-line tools for Linux")
    return max(names, key=lambda found: int(found[1]))[0]


def setup_android() -> str:
    sdk = android_sdk() or Path(os.environ.get('CHAYA_ANDROID_SDK', '/opt/android-sdk'))
    if (sdk / 'platforms' / 'android-36').exists() and (sdk / 'build-tools' / '36.0.0').exists():
        result = f'Android SDK ready at {sdk}'
    else:
        manager = sdk / 'cmdline-tools' / 'latest' / 'bin' / 'sdkmanager'
        if not manager.exists():
            say('  fetching the Android command-line tools')
            listing = urllib.request.urlopen(
                'https://dl.google.com/android/repository/repository2-3.xml', timeout=60
            ).read()
            name = newest_command_line_tools(listing.decode('utf-8', 'replace'))
            archive = CACHE / name
            CACHE.mkdir(parents=True, exist_ok=True)
            urllib.request.urlretrieve(f'https://dl.google.com/android/repository/{name}', archive)
            unpacked = CACHE / 'cmdline-tools-unpacked'
            shutil.rmtree(unpacked, ignore_errors=True)
            with zipfile.ZipFile(archive) as tools:
                tools.extractall(unpacked)
            # The archive holds one folder ("cmdline-tools" today, "tools" in older builds): it becomes "latest".
            (top,) = list(unpacked.iterdir())
            (sdk / 'cmdline-tools').mkdir(parents=True, exist_ok=True)
            shutil.rmtree(sdk / 'cmdline-tools' / 'latest', ignore_errors=True)
            shutil.move(str(top), sdk / 'cmdline-tools' / 'latest')
            for tool in (sdk / 'cmdline-tools' / 'latest' / 'bin').iterdir():
                tool.chmod(0o755)
            shutil.rmtree(unpacked, ignore_errors=True)
            archive.unlink()
        say('  installing ' + ', '.join(SDK_PACKAGES))
        subprocess.run(
            [str(manager), f'--sdk_root={sdk}', '--licenses'], input='y\n' * 20, text=True, capture_output=True
        )
        installed = run_quiet([str(manager), f'--sdk_root={sdk}', *SDK_PACKAGES])
        if installed.returncode != 0:
            raise RuntimeError('sdkmanager failed: ' + installed.stderr[-500:])
        result = f'Android SDK installed at {sdk}'
    properties = ROOT / 'local.properties'
    if not properties.exists() or 'sdk.dir=' not in properties.read_text():
        with properties.open('a') as out:
            out.write(f'sdk.dir={sdk}\n')
    return result


def venv_python() -> Path:
    return VENV / ('Scripts/python.exe' if os.name == 'nt' else 'bin/python')


def venv_tool(name: str) -> Path:
    return VENV / (f'Scripts/{name}.exe' if os.name == 'nt' else f'bin/{name}')


def cached_lint_tool(name: str) -> Path:
    return LINT_BIN / (f'{name}.exe' if os.name == 'nt' else name)


def resolve_lint_tool(name: str) -> str:
    """Path to a pinned lint binary (venv for ruff, CACHE/bin for native tools), falling back to PATH."""
    if name == 'ruff':
        candidate = venv_tool('ruff')
        if candidate.exists():
            return str(candidate)
    else:
        candidate = cached_lint_tool(name)
        if candidate.exists():
            return str(candidate)
    return shutil.which(name) or name


def _host_arch() -> str:
    machine = platform.machine().lower()
    if machine in ('x86_64', 'amd64'):
        return 'x86_64'
    if machine in ('aarch64', 'arm64'):
        return 'arm64'
    return machine


def _download_lint_binary(name: str, version: str) -> str:
    target = cached_lint_tool(name)
    stamp = LINT_BIN / f'{name}.version'
    if target.exists() and stamp.exists() and stamp.read_text().strip() == version:
        return f'{name} {version} ready'

    arch = _host_arch()
    system = sys.platform
    LINT_BIN.mkdir(parents=True, exist_ok=True)
    archive = LINT_BIN / f'.{name}.download'
    try:
        if name == 'biome':
            asset = {
                ('linux', 'x86_64'): 'biome-linux-x64',
                ('linux', 'arm64'): 'biome-linux-arm64',
                ('darwin', 'x86_64'): 'biome-darwin-x64',
                ('darwin', 'arm64'): 'biome-darwin-arm64',
                ('win32', 'x86_64'): 'biome-win32-x64.exe',
            }.get((system, arch))
            if not asset:
                return f'{name}: no prebuilt binary for {system}/{arch}'
            url = f'https://github.com/biomejs/biome/releases/download/%40biomejs%2Fbiome%40{version}/{asset}'
            urllib.request.urlretrieve(url, archive)
            archive.chmod(0o755)
            archive.replace(target)
        elif name == 'shellcheck':
            asset = {
                ('linux', 'x86_64'): f'shellcheck-v{version}.linux.x86_64.tar.xz',
                ('linux', 'arm64'): f'shellcheck-v{version}.linux.aarch64.tar.xz',
                ('darwin', 'x86_64'): f'shellcheck-v{version}.darwin.x86_64.tar.xz',
                ('darwin', 'arm64'): f'shellcheck-v{version}.darwin.aarch64.tar.xz',
                ('win32', 'x86_64'): f'shellcheck-v{version}.zip',
            }.get((system, arch))
            if not asset:
                return f'{name}: no prebuilt binary for {system}/{arch}'
            url = f'https://github.com/koalaman/shellcheck/releases/download/v{version}/{asset}'
            urllib.request.urlretrieve(url, archive)
            if asset.endswith('.zip'):
                with zipfile.ZipFile(archive) as zf, zf.open('shellcheck.exe') as src:
                    target.write_bytes(src.read())
            else:
                with tarfile.open(archive, 'r:xz') as tf:
                    member = tf.extractfile(f'shellcheck-v{version}/shellcheck')
                    if member is None:
                        raise RuntimeError(f'shellcheck binary missing from {asset}')
                    target.write_bytes(member.read())
                target.chmod(0o755)
        elif name == 'actionlint':
            asset = {
                ('linux', 'x86_64'): f'actionlint_{version}_linux_amd64.tar.gz',
                ('linux', 'arm64'): f'actionlint_{version}_linux_arm64.tar.gz',
                ('darwin', 'x86_64'): f'actionlint_{version}_darwin_amd64.tar.gz',
                ('darwin', 'arm64'): f'actionlint_{version}_darwin_arm64.tar.gz',
                ('win32', 'x86_64'): f'actionlint_{version}_windows_amd64.zip',
            }.get((system, arch))
            if not asset:
                return f'{name}: no prebuilt binary for {system}/{arch}'
            url = f'https://github.com/rhysd/actionlint/releases/download/v{version}/{asset}'
            urllib.request.urlretrieve(url, archive)
            if asset.endswith('.zip'):
                with zipfile.ZipFile(archive) as zf, zf.open('actionlint.exe') as src:
                    target.write_bytes(src.read())
            else:
                with tarfile.open(archive, 'r:gz') as tf:
                    member = tf.extractfile('actionlint')
                    if member is None:
                        raise RuntimeError(f'actionlint binary missing from {asset}')
                    target.write_bytes(member.read())
                target.chmod(0o755)
        else:
            raise ValueError(name)
        stamp.write_text(version)
        return f'{name} {version} installed'
    finally:
        archive.unlink(missing_ok=True)


def setup_lint() -> str:
    """Installs pinned ruff in VENV and pinned biome, shellcheck and actionlint in CACHE/bin."""
    notes = []
    ruff_stamp = VENV / 'ruff.version'
    if venv_tool('ruff').exists() and ruff_stamp.exists() and ruff_stamp.read_text().strip() == RUFF_VERSION:
        notes.append(f'ruff {RUFF_VERSION} ready')
    else:
        try:
            if not venv_python().exists():
                subprocess.run([sys.executable, '-m', 'venv', str(VENV)], check=True)
            say(f'  installing ruff=={RUFF_VERSION}')
            installed = run_quiet([str(venv_python()), '-m', 'pip', 'install', '--quiet', f'ruff=={RUFF_VERSION}'])
            if installed.returncode != 0:
                raise RuntimeError('pip failed: ' + installed.stderr[-300:])
            ruff_stamp.write_text(RUFF_VERSION)
            notes.append(f'ruff {RUFF_VERSION} installed')
        except Exception as error:  # noqa: BLE001 - report offline/setup failure and let the check try PATH
            notes.append(f'ruff setup failed ({error})')
    for tool, version in (
        ('biome', BIOME_VERSION),
        ('shellcheck', SHELLCHECK_VERSION),
        ('actionlint', ACTIONLINT_VERSION),
    ):
        try:
            notes.append(_download_lint_binary(tool, version))
        except Exception as error:  # noqa: BLE001 - report offline/setup failure and let the check try PATH
            notes.append(f'{tool} setup failed ({error})')
    return '; '.join(notes)


def setup_python() -> str:
    """A virtual environment with pytest and the engine's pinned packages, made again when the pins change."""
    pins = engine_pins()
    stamp = VENV / 'pins.sha256'
    wanted = hashlib.sha256('\n'.join(['pytest', *pins]).encode()).hexdigest()
    if venv_python().exists() and stamp.exists() and stamp.read_text() == wanted:
        return 'Python packages ready'
    say('  installing pytest and ' + ', '.join(pins))
    if not venv_python().exists():
        subprocess.run([sys.executable, '-m', 'venv', str(VENV)], check=True)
    installed = run_quiet([str(venv_python()), '-m', 'pip', 'install', '--quiet', 'pytest', *pins])
    if installed.returncode != 0:
        raise RuntimeError('pip failed: ' + installed.stderr[-500:])
    stamp.write_text(wanted)
    return 'Python packages installed'


def setup_desktop() -> str:
    notes = []
    if shutil.which('cargo'):
        fetched = run_quiet(['cargo', 'fetch', '--locked'], cwd=ROOT / 'desktop')
        notes.append('Rust crates fetched' if fetched.returncode == 0 else 'cargo fetch failed (offline?)')
    else:
        notes.append('no cargo here: the Rust checks will not run')
    if sys.platform.startswith('linux'):
        if linux_app_libraries():
            notes.append('Linux libraries for the app ready')
        elif os.geteuid() == 0 and shutil.which('apt-get'):
            say('  installing the Linux libraries the app compiles against')
            run_quiet(['apt-get', 'update', '-qq'])
            installed = run_quiet(
                ['apt-get', 'install', '-y', '-qq', *LINUX_APP_PACKAGES],
                env={**os.environ, 'DEBIAN_FRONTEND': 'noninteractive'},
            )
            notes.append(
                'Linux libraries for the app installed'
                if installed.returncode == 0
                else 'apt-get could not install the Linux libraries'
            )
        else:
            notes.append('Linux libraries for the app missing (needs root and apt-get)')
    return '; '.join(notes)


def linux_app_libraries() -> bool:
    return (
        bool(shutil.which('pkg-config'))
        and run_quiet(['pkg-config', '--exists', 'webkit2gtk-4.1', 'gtk+-3.0']).returncode == 0
    )


SETUP = {
    'android': setup_android,
    'engine': setup_python,
    'desktop': setup_desktop,
    'kit': setup_python,
    'lint': setup_lint,
}


# ---------------------------------------------------------------------------------------------------------------- #
# The checks
# ---------------------------------------------------------------------------------------------------------------- #


@dataclass
class Result:
    name: str
    status: str  # passed | flaky | failed | could not run | skipped
    seconds: float = 0.0
    counts: str = ''
    note: str = ''
    log: str = ''


def execute(name: str, command: list[str], cwd: Path = ROOT, env: dict | None = None) -> tuple[int, str, float]:
    """Runs [command], keeps its output in build/verify/<name>.log, and returns (exit code, output, seconds)."""
    started = time.monotonic()
    try:
        answer = subprocess.run(command, cwd=cwd, env={**os.environ, **(env or {})}, capture_output=True, text=True)
        code, output = answer.returncode, answer.stdout + answer.stderr
    except FileNotFoundError as missing:
        code, output = 127, f'not found: {missing.filename}'
    (OUT / f'{name}.log').write_text(f'$ {" ".join(command)}\n(in {cwd})\n\n{output}')
    return code, output, time.monotonic() - started


def plain_check(name: str, command: list[str], cwd: Path = ROOT, reader=None, env: dict | None = None) -> Result:
    code, output, seconds = execute(name, command, cwd, env)
    counts = reader(output) if reader else None
    if code == 127:
        return Result(name, 'could not run', seconds, note=output, log=f'build/verify/{name}.log')
    status = 'passed' if code == 0 else 'failed'
    note = ''
    if counts and counts.failing:
        note = 'failing: ' + ', '.join(counts.failing[:8])
    return Result(name, status, seconds, str(counts) if counts else '', note, f'build/verify/{name}.log')


def android_unit_tests() -> Result:
    """The JVM and Robolectric tests. Classes that fail are run once more on their own: a class that then passes
    is named as flaky rather than failing the run."""
    reports = ROOT / 'app' / 'build' / 'test-results' / 'testDebugUnitTest'
    shutil.rmtree(reports, ignore_errors=True)
    code, _, seconds = execute('android-unit-tests', [*GRADLE, 'testDebugUnitTest'])
    counts = junit_counts(reports)
    log = 'build/verify/android-unit-tests.log'
    if code == 0:
        return Result('android-unit-tests', 'passed', seconds, str(counts), log=log)
    if not counts.failing:
        return Result('android-unit-tests', 'failed', seconds, str(counts), 'the build failed before any test did', log)
    again = [arg for name in counts.failing for arg in ('--tests', name)]
    code_again, _, more = execute('android-unit-tests-again', [*GRADLE, 'testDebugUnitTest', *again])
    if code_again == 0:
        return Result(
            'android-unit-tests',
            'flaky',
            seconds + more,
            str(counts),
            'failed, then passed when run again: ' + ', '.join(counts.failing),
            log,
        )
    still = junit_counts(reports).failing or counts.failing
    return Result('android-unit-tests', 'failed', seconds + more, str(counts), 'failing: ' + ', '.join(still), log)


def with_app_placeholders(run):
    """The app's build reads its engine/ and dist/ folders, which CI assembles from Windows-only parts. Empty ones
    stand in while it compiles on Linux, and go again whatever happens."""
    made = []
    for folder in (ROOT / 'desktop' / 'app' / 'src-tauri' / 'engine', ROOT / 'desktop' / 'app' / 'dist'):
        if not folder.exists():
            folder.mkdir(parents=True)
            made.append(folder)
    try:
        return run()
    finally:
        for folder in made:
            shutil.rmtree(folder, ignore_errors=True)


def checks_for(area: str, paths: list[str], everything: bool) -> list:
    """The checks of [area], each a function returning a Result, in CI's order."""
    py = str(venv_python())
    if area == 'android':
        checks = [
            android_unit_tests,
            lambda: plain_check(
                'android-scriptlets',
                ['node', '--test', *sorted(str(p) for p in (ROOT / 'app/src/test/js').glob('*.test.mjs'))],
                reader=node_counts,
            ),
        ]
        if everything or lints_android(paths):
            checks.append(lambda: plain_check('android-lint', [*GRADLE, 'lintDebug']))
        return checks
    if area == 'engine':
        return [
            lambda: plain_check('engine-tests', [py, '-m', 'pytest', 'app/src/test/python', '-q'], reader=pytest_counts)
        ]
    if area == 'desktop':
        desktop = ROOT / 'desktop'
        checks = [
            lambda: plain_check(
                'desktop-packaging',
                [py, '-m', 'pytest', '-q', '-p', 'no:cacheprovider', 'desktop/engine'],
                reader=pytest_counts,
            ),
            lambda: plain_check('desktop-model-pins', [py, 'desktop/engine/check_models.py']),
            lambda: plain_check('desktop-format', ['cargo', 'fmt', '-p', 'chaya-core', '--check'], desktop),
            lambda: plain_check(
                'desktop-lint',
                ['cargo', 'clippy', '-p', 'chaya-core', '--all-targets', '--', '-D', 'warnings'],
                desktop,
            ),
            lambda: plain_check('desktop-tests', ['cargo', 'test', '-p', 'chaya-core'], desktop, cargo_counts),
            lambda: plain_check(
                'desktop-window-tests',
                ['node', '--test', *sorted(str(p) for p in (desktop / 'app/test').glob('*.test.mjs'))],
                desktop / 'app',
                node_counts,
            ),
            lambda: plain_check(
                'desktop-design-tests',
                ['node', '--test', *sorted(str(p) for p in (desktop / 'design/test').glob('*.test.mjs'))],
                desktop / 'design',
                node_counts,
            ),
        ]

        def app_compiles() -> Result:
            # Not a CI step: CI builds the app on Windows. On Linux this is the nearest check that lib.rs compiles.
            if not sys.platform.startswith('linux'):
                return Result('desktop-app-compiles', 'skipped', note='Linux only; CI builds it on Windows')
            if not linux_app_libraries():
                return Result(
                    'desktop-app-compiles', 'could not run', note='the Linux libraries are missing; run with --setup'
                )
            return with_app_placeholders(
                lambda: plain_check(
                    'desktop-app-compiles',
                    ['cargo', 'clippy', '--workspace', '--all-targets', '--', '-D', 'warnings'],
                    desktop,
                )
            )

        checks.append(app_compiles)
        return checks
    if area == 'kit':
        return [
            lambda: plain_check(
                'kit-tests', [py, '-m', 'pytest', '-q', '-p', 'no:cacheprovider', 'scripts/tests'], reader=pytest_counts
            )
        ]
    if area == 'lint':
        ruff = resolve_lint_tool('ruff')
        biome = resolve_lint_tool('biome')
        shellcheck = resolve_lint_tool('shellcheck')
        actionlint = resolve_lint_tool('actionlint')
        lint_env = {'PATH': f'{LINT_BIN}{os.pathsep}{os.environ.get("PATH", "")}'} if LINT_BIN.exists() else None
        return [
            lambda: plain_check('lint-ruff-check', [ruff, 'check', '.']),
            lambda: plain_check('lint-ruff-format', [ruff, 'format', '--check', '.']),
            lambda: plain_check('lint-biome', [biome, 'lint', '--error-on-warnings', '--diagnostic-level=warn', '.']),
            lambda: plain_check('lint-shellcheck', [shellcheck, '--severity=warning', *shell_scripts()]),
            lambda: plain_check('lint-actionlint', [actionlint], env=lint_env),
        ]
    raise ValueError(area)


def shell_scripts() -> list[str]:
    """All tracked (and new non-ignored) shell scripts in the repository."""
    listed = run_quiet(['git', 'ls-files', '--cached', '--others', '--exclude-standard', '*.sh'], cwd=ROOT)
    if listed.returncode == 0:
        return sorted({line for line in listed.stdout.splitlines() if line})
    return sorted(str(p.relative_to(ROOT)) for p in ROOT.rglob('*.sh'))


# ---------------------------------------------------------------------------------------------------------------- #

MARK = {'passed': 'PASS ', 'flaky': 'FLAKY', 'failed': 'FAIL ', 'could not run': 'CAN\'T', 'skipped': 'SKIP '}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--base', default='origin/main', help='what the change is compared with (origin/main)')
    parser.add_argument('--all', action='store_true', help='every area, whatever changed')
    parser.add_argument('--only', help='these areas: ' + ', '.join(AREAS))
    parser.add_argument('--list', action='store_true', help='say what would run and why; run nothing')
    parser.add_argument('--setup', action='store_true', help='only set up what the checks need')
    parser.add_argument('--no-setup', action='store_true', help='run the checks without setting anything up')
    args = parser.parse_args(argv)

    paths = changed_paths(args.base)
    if args.only:
        wanted = [a.strip() for a in args.only.split(',') if a.strip()]
        unknown = [a for a in wanted if a not in AREAS]
        if unknown:
            parser.error('unknown area: ' + ', '.join(unknown))
        areas = {a: 'asked for' for a in wanted}
    elif args.all or args.setup:
        areas = {a: 'asked for' for a in AREAS}
    else:
        areas = areas_for(paths)
    everything = args.all or bool(args.only)

    if args.list or not areas:
        say(f'{len(paths)} paths changed since {args.base}.')
        for area, why in areas.items():
            say(f'  {area}: {why}')
        if not areas:
            say('Nothing to check.')
        return 0

    OUT.mkdir(parents=True, exist_ok=True)
    if not args.no_setup:
        say('Setting up')
        for step in dict.fromkeys(SETUP[a] for a in areas):
            try:
                say('  ' + step())
            except Exception as error:  # noqa: BLE001 - a setup that fails is reported, and its checks still try
                say(f'  {step.__name__} failed: {error}')
    if args.setup:
        return 0

    results: list[Result] = []
    for area, why in areas.items():
        say(f'\n{area} ({why})')
        for check in checks_for(area, paths, everything):
            result = check()
            results.append(result)
            line = f'  {MARK[result.status]} {result.name:24} {result.seconds:6.0f}s  {result.counts}'
            say(line.rstrip() + (f'\n         {result.note}' if result.note else ''))

    (OUT / 'summary.json').write_text(
        json.dumps({'base': args.base, 'areas': areas, 'results': [asdict(r) for r in results]}, indent=2)
    )
    failed = [r.name for r in results if r.status == 'failed']
    unable = [r.name for r in results if r.status == 'could not run']
    flaky = [r.name for r in results if r.status == 'flaky']
    say('')
    if failed:
        say('FAILED: ' + ', '.join(failed) + '  (logs in build/verify/)')
    elif unable:
        say('Could not run: ' + ', '.join(unable))
    else:
        say('All checks passed' + (f' (flaky: {", ".join(flaky)})' if flaky else '') + '.')
    return 1 if failed else 2 if unable else 0


if __name__ == '__main__':
    sys.exit(main())

#!/usr/bin/env python3
"""Chaya's verification kit: one command that sets up what the checks need, runs the checks CI runs for the areas a
change touches, and gives one answer.

    python3 scripts/verify.py                # what changed since origin/main: commits, staged and unstaged edits
    python3 scripts/verify.py --all          # every area
    python3 scripts/verify.py --only android,desktop
    python3 scripts/verify.py --list         # what would run, and why; runs nothing
    python3 scripts/verify.py --setup        # only set up (the cloud environment's setup script runs this)

It exits 0 when every check passed, 1 when any failed (including flaky checks, which failed and then passed when rerun
on their own), 2 when a check could not run here. Each check's full output is in build/verify/<check>.log, and the
summary in build/verify/summary.json, for people and for agents.

The areas follow CI's own path rules (.github/workflows/build.yml, engine.yml, desktop.yml, site.yml), so a change that
passes here runs the same checks there. Standard library only, so it runs before anything is installed.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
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
GRADLE = ['gradle', '--max-workers=2', '--console=plain']
SDK_PACKAGES = ['platform-tools', 'platforms;android-36', 'build-tools;36.0.0']
# What the Windows app's build needs on Linux to compile (Tauri on WebKitGTK).
LINUX_APP_PACKAGES = ['libwebkit2gtk-4.1-dev', 'libgtk-3-dev', 'librsvg2-dev', 'libayatana-appindicator3-dev',
                      'libsoup-3.0-dev', 'pkg-config']

# ---------------------------------------------------------------------------------------------------------------- #
# Which areas a change touches: CI's path rules, written once here
# ---------------------------------------------------------------------------------------------------------------- #

# build.yml: everything but Chaya for Windows, the website, the docs and top-level Markdown builds the phone,
# except shared JSON fixtures under desktop/core/tests/fixtures/ which Android unit tests also read.
NOT_ANDROID = re.compile(r'^(desktop/|docs/|site/|\.github/workflows/(desktop[^/]*|site)\.yml$|[^/]+\.md$)')
ANDROID_SHARED_FIXTURES = 'desktop/core/tests/fixtures/'
# build.yml: only these make the build run Android Lint.
ANDROID_MAIN_CODE = ('app/src/main/', 'app/build.gradle.kts', 'gradle/', 'build.gradle.kts', 'settings.gradle.kts',
                     'gradle.properties')
ENGINE = ('app/src/main/python/', 'app/src/test/python/', 'app/build.gradle.kts', '.github/workflows/engine.yml')
DESKTOP = ('desktop/', 'app/src/main/python/', 'app/src/main/assets/adblock/', 'app/build.gradle.kts',
           '.github/workflows/desktop.yml', '.github/workflows/desktop-design.yml')
DESKTOP_MODEL_PINS = ('desktop/core/src/speech/models.json', 'desktop/engine/check_models.py')
SITE = ('site/', 'desktop/design/chaya-mark.js', 'desktop/design/fonts/', 'docs/releases/',
        'docs/brand/chaya-icon.svg', 'docs/media/', '.github/workflows/site.yml')
KIT = ('scripts/', '.github/scripts/', '.github/workflows/')
AREAS = ('android', 'engine', 'desktop', 'site', 'kit')


def areas_for(paths: list[str]) -> dict[str, str]:
    """{area: why} for the areas the changed [paths] touch, in CI's terms."""
    found: dict[str, str] = {}

    def note(area: str, path: str) -> None:
        found.setdefault(area, path)

    for path in paths:
        if path.startswith(ANDROID_SHARED_FIXTURES) or not NOT_ANDROID.match(path):
            note('android', path)
        if path.startswith(ENGINE):
            note('engine', path)
        if path.startswith(DESKTOP):
            note('desktop', path)
        if path.startswith(SITE):
            note('site', path)
        if path.startswith(KIT):
            note('kit', path)
    return {area: f'changed: {found[area]}' for area in AREAS if area in found}


def lints_android(paths: list[str]) -> bool:
    """Whether CI runs Android Lint for these paths."""
    return any(path.startswith(ANDROID_MAIN_CODE) for path in paths)


def checks_model_pins_live(paths: list[str]) -> bool:
    """Whether desktop-model-pins queries Hugging Face live instead of validating pins offline."""
    return any(path in DESKTOP_MODEL_PINS for path in paths)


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
            listing = urllib.request.urlopen('https://dl.google.com/android/repository/repository2-3.xml', timeout=60).read()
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
        subprocess.run([str(manager), f'--sdk_root={sdk}', '--licenses'], input='y\n' * 20, text=True,
                       capture_output=True)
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


def setup_python() -> str:
    """A virtual environment with pytest and the engine's pinned packages, made again when the pins change."""
    pins = engine_pins()
    stamp = VENV / 'pins.sha256'
    wanted = hashlib.sha256('\n'.join(['pytest', *pins]).encode()).hexdigest()
    if venv_python().exists() and stamp.exists() and stamp.read_text() == wanted:
        return 'Python packages ready'
    say('  installing pytest and ' + ', '.join(pins))
    shutil.rmtree(VENV, ignore_errors=True)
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
            installed = run_quiet(['apt-get', 'install', '-y', '-qq', *LINUX_APP_PACKAGES],
                                  env={**os.environ, 'DEBIAN_FRONTEND': 'noninteractive'})
            notes.append('Linux libraries for the app installed' if installed.returncode == 0
                         else 'apt-get could not install the Linux libraries')
        else:
            notes.append('Linux libraries for the app missing (needs root and apt-get)')
    return '; '.join(notes)


def linux_app_libraries() -> bool:
    return bool(shutil.which('pkg-config')) and run_quiet(
        ['pkg-config', '--exists', 'webkit2gtk-4.1', 'gtk+-3.0']).returncode == 0


def setup_node() -> str:
    return 'Node ready' if shutil.which('node') else 'no node here: checks that need Node will fail or not run'


SETUP = {
    'android': (setup_android,),
    'engine': (setup_python, setup_node),
    'desktop': (setup_python, setup_desktop),
    'site': (setup_node,),
    'kit': (setup_python,),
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
    """The JVM and Robolectric tests. Classes that fail are run once more on their own for diagnosis: a class that
    then passes is labelled flaky and still fails the run."""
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
        return Result('android-unit-tests', 'flaky', seconds + more, str(counts),
                      'failed, then passed when run again: ' + ', '.join(counts.failing), log)
    still = junit_counts(reports).failing or counts.failing
    return Result('android-unit-tests', 'failed', seconds + more, str(counts), 'failing: ' + ', '.join(still), log)


def with_app_placeholders(run, name: str = 'desktop-ui-assemble') -> Result:
    """Assembles the app's UI into dist/ and provides a temporary engine/ folder while cargo compiles or tests the
    workspace, removing any folders this helper created afterwards."""
    engine = ROOT / 'desktop' / 'app' / 'src-tauri' / 'engine'
    dist = ROOT / 'desktop' / 'app' / 'dist'
    made = []
    if not engine.exists():
        engine.mkdir(parents=True)
        made.append(engine)
    if not dist.exists():
        made.append(dist)
    try:
        code, output, seconds = execute(name, ['node', 'desktop/app/scripts/assemble-ui.mjs'], ROOT)
        if code == 127:
            return Result(name, 'could not run', seconds, note=output, log=f'build/verify/{name}.log')
        if code != 0:
            return Result(name, 'failed', seconds, note='assemble-ui.mjs failed', log=f'build/verify/{name}.log')
        return run()
    finally:
        for folder in made:
            shutil.rmtree(folder, ignore_errors=True)


def checks_for(area: str, paths: list[str], everything: bool) -> list:
    """The checks of [area], each a function returning a Result, in CI's order."""
    py = str(venv_python())
    if area == 'android':
        checks = [android_unit_tests,
                  lambda: plain_check('android-scriptlets', ['node', '--test', *sorted(
                      str(p) for p in (ROOT / 'app/src/test/js').glob('*.test.mjs'))], reader=node_counts)]
        if everything or lints_android(paths):
            checks.append(lambda: plain_check('android-lint', [*GRADLE, 'lintDebug']))
        return checks
    if area == 'engine':
        return [lambda: plain_check(
            'engine-tests',
            [py, '-m', 'pytest', 'app/src/test/python', '-q'],
            reader=pytest_counts,
            env={'CHAYA_REQUIRE_TEST_TOOLS': '1'},
        )]
    if area == 'desktop':
        desktop = ROOT / 'desktop'
        model_pins = [py, 'desktop/engine/check_models.py']
        if not (everything or checks_model_pins_live(paths)):
            model_pins.append('--offline')
        def desktop_tests() -> Result:
            if not sys.platform.startswith('linux') or linux_app_libraries():
                return with_app_placeholders(
                    lambda: plain_check('desktop-tests', ['cargo', 'test', '--workspace'], desktop, cargo_counts),
                    name='desktop-tests',
                )
            return plain_check('desktop-tests', ['cargo', 'test', '-p', 'chaya-core'], desktop, cargo_counts)

        checks = [
            lambda: plain_check('desktop-packaging', [py, '-m', 'pytest', '-q', '-p', 'no:cacheprovider',
                                                      'desktop/engine', 'desktop/app/tour'], reader=pytest_counts),
            lambda: plain_check('desktop-model-pins', model_pins),
            lambda: plain_check('desktop-format', ['cargo', 'fmt', '--all', '--check'], desktop),
            lambda: plain_check('desktop-lint', ['cargo', 'clippy', '-p', 'chaya-core', '--all-targets', '--',
                                                 '-D', 'warnings'], desktop),
            desktop_tests,
            lambda: plain_check('desktop-window-tests', ['node', '--test', *sorted(
                str(p) for p in (desktop / 'app/test').glob('*.test.mjs'))], desktop / 'app', node_counts),
            lambda: plain_check('desktop-design-tests', ['node', '--test', *sorted(
                str(p) for p in (desktop / 'design/test').glob('*.test.mjs'))], desktop / 'design', node_counts),
        ]

        def app_compiles() -> Result:
            # Not a CI step: CI builds the app on Windows. On Linux this is the nearest check that lib.rs compiles.
            if not sys.platform.startswith('linux'):
                return Result('desktop-app-compiles', 'skipped', note='Linux only; CI builds it on Windows')
            if not linux_app_libraries():
                return Result('desktop-app-compiles', 'could not run',
                              note='the Linux libraries are missing; run with --setup')
            return with_app_placeholders(
                lambda: plain_check(
                    'desktop-app-compiles',
                    ['cargo', 'clippy', '--workspace', '--all-targets', '--', '-D', 'warnings'],
                    desktop,
                ),
                name='desktop-app-compiles',
            )
        checks.append(app_compiles)
        return checks
    if area == 'site':
        site = ROOT / 'site'
        return [
            lambda: plain_check('site-tests', ['node', '--test', *sorted(
                str(p) for p in (site / 'test').glob('*.test.mjs'))], site, node_counts),
            lambda: plain_check('site-build', ['bash', str(site / 'build.sh'), str(OUT / 'site')]),
        ]
    if area == 'kit':
        return [lambda: plain_check('kit-tests', [py, '-m', 'pytest', '-q', '-p', 'no:cacheprovider',
                                                  'scripts/tests'], reader=pytest_counts)]
    raise ValueError(area)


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
    setup_failed = False
    if not args.no_setup:
        say('Setting up')
        for step in dict.fromkeys(step for a in areas for step in SETUP[a]):
            try:
                say('  ' + step())
            except Exception as error:  # noqa: BLE001 - a setup that fails is reported, and its checks still try
                setup_failed = True
                say(f'  {step.__name__} failed: {error}')
    if args.setup:
        return 1 if setup_failed else 0

    results: list[Result] = []
    for area, why in areas.items():
        say(f'\n{area} ({why})')
        for check in checks_for(area, paths, everything):
            result = check()
            results.append(result)
            line = f'  {MARK[result.status]} {result.name:24} {result.seconds:6.0f}s  {result.counts}'
            say(line.rstrip() + (f'\n         {result.note}' if result.note else ''))

    (OUT / 'summary.json').write_text(json.dumps(
        {'base': args.base, 'areas': areas, 'results': [asdict(r) for r in results]}, indent=2))
    failed = [r.name for r in results if r.status == 'failed']
    unable = [r.name for r in results if r.status == 'could not run']
    flaky = [r.name for r in results if r.status == 'flaky']
    say('')
    if failed or flaky:
        parts = []
        if failed:
            parts.append('FAILED: ' + ', '.join(failed))
        if flaky:
            parts.append('FAILED (flaky): ' + ', '.join(flaky))
        say('; '.join(parts) + '  (logs in build/verify/)')
    elif unable:
        say('Could not run: ' + ', '.join(unable))
    else:
        say('All checks passed.')
    return 1 if (failed or flaky) else 2 if unable else 0


if __name__ == '__main__':
    sys.exit(main())

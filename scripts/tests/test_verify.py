"""Tests for scripts/verify.py: which areas a change touches (CI's path rules), and how results are read."""
import importlib.util
import os
import re
import subprocess
import sys
import textwrap
import tomllib
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('verify', ROOT / 'scripts' / 'verify.py')
verify = importlib.util.module_from_spec(spec)
sys.modules['verify'] = verify  # dataclasses look their module up by name
spec.loader.exec_module(verify)


@pytest.mark.parametrize('path, areas', [
    ('app/src/main/java/com/chaya/app/download/DownloadManager.kt', {'android'}),
    ('app/src/test/java/com/chaya/app/download/DownloadManagerTest.kt', {'android'}),
    ('app/src/main/python/chaya_engine/cli.py', {'android', 'engine', 'desktop'}),
    ('app/src/test/python/test_engine.py', {'android', 'engine'}),
    ('app/build.gradle.kts', {'android', 'engine', 'desktop'}),
    ('app/src/main/assets/adblock/easylist.txt', {'android', 'desktop'}),
    ('desktop/core/src/download/manager.rs', {'desktop'}),
    ('desktop/core/tests/fixtures/links.json', {'android', 'desktop'}),
    ('desktop/design/chaya-mark.js', {'desktop', 'site'}),
    ('desktop/design/fonts/Geist-Variable.woff2', {'desktop', 'site'}),
    ('docs/ROADMAP.md', set()),
    ('docs/releases/android-1.0.md', {'site'}),
    ('docs/brand/chaya-icon.svg', {'site'}),
    ('docs/media/chaya-for-windows.jpg', {'site'}),
    ('README.md', set()),
    ('.github/workflows/build.yml', {'android', 'kit'}),
    ('.github/workflows/desktop.yml', {'desktop', 'kit'}),
    ('.github/workflows/engine.yml', {'android', 'engine', 'kit'}),
    ('.github/workflows/site.yml', {'site', 'kit'}),
    ('.github/scripts/walkthrough.py', {'android', 'kit'}),
    ('scripts/verify.py', {'android', 'kit'}),
    ('site/index.html', {'site'}),
])
def test_a_path_touches_the_areas_ci_runs_for_it(path, areas):
    assert set(verify.areas_for([path])) == areas


def test_nothing_changed_touches_nothing():
    assert verify.areas_for([]) == {}


def test_lint_runs_only_for_the_paths_ci_lints():
    assert verify.lints_android(['app/src/main/java/A.kt'])
    assert verify.lints_android(['gradle/libs.versions.toml'])
    assert not verify.lints_android(['app/src/test/java/ATest.kt'])
    assert not verify.lints_android(['scripts/verify.py'])


def _workflow_event_paths(workflow: Path, event: str) -> list[str]:
    """Return the paths list under on.<event>.paths in a GitHub Actions workflow file."""
    in_on = False
    in_event = False
    in_paths = False
    paths: list[str] = []
    for line in workflow.read_text().splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith('#'):
            continue
        indent = len(line) - len(line.lstrip())
        if indent == 0:
            in_on = stripped == 'on:'
            in_event = False
            in_paths = False
            continue
        if not in_on:
            continue
        if indent == 2:
            in_event = stripped == f'{event}:'
            in_paths = False
            continue
        if not in_event:
            continue
        if indent == 4:
            in_paths = stripped == 'paths:'
            continue
        if in_paths and indent >= 6:
            match = re.match(r"-\s+'([^']+)'|-\s+\"([^\"]+)\"|-\s+(\S+)", stripped)
            if match:
                paths.append(next(group for group in match.groups() if group is not None))
    return paths


def test_the_rules_match_the_ones_written_in_ci():
    """The path lists here are copies of CI's: a change to either that the other misses fails this test."""
    workflows = ROOT / '.github' / 'workflows'
    build = (workflows / 'build.yml').read_text()
    assert verify.NOT_ANDROID.pattern.strip('^') in build.replace("'", '').replace('\\\\', '\\')
    assert verify.ANDROID_SHARED_FIXTURES in build
    for path in verify.ANDROID_MAIN_CODE:
        assert path.rstrip('/') in build
    for name, paths in (('engine.yml', verify.ENGINE), ('desktop.yml', verify.DESKTOP)):
        listed = re.findall(r"^\s+- '([^']+)'", (workflows / name).read_text(), re.M)
        for path in paths:
            if path.startswith('.github/workflows/') and not path.endswith(name):
                continue
            assert any(item.rstrip('*').rstrip('/') == path.rstrip('/') for item in listed), f'{path} not in {name}'
    desktop_pr_paths = _workflow_event_paths(workflows / 'desktop.yml', 'pull_request')
    desktop_push_paths = _workflow_event_paths(workflows / 'desktop.yml', 'push')
    assert 'app/build.gradle.kts' in desktop_pr_paths
    assert 'app/build.gradle.kts' in desktop_push_paths

    site_pr_paths = _workflow_event_paths(workflows / 'site.yml', 'pull_request')
    site_push_paths = _workflow_event_paths(workflows / 'site.yml', 'push')
    assert site_pr_paths and site_pr_paths == site_push_paths
    expected_site_paths = {item[:-2] if item.endswith('/**') else item for item in site_pr_paths}
    assert set(verify.SITE) == expected_site_paths


def test_junit_reports_are_counted_and_failing_classes_named(tmp_path):
    (tmp_path / 'TEST-a.xml').write_text(
        '<testsuite name="a.ATest"><testcase classname="a.ATest" name="one"/>'
        '<testcase classname="a.ATest" name="two"><failure message="x"/></testcase>'
        '<testcase classname="a.ATest" name="three"><skipped/></testcase></testsuite>')
    (tmp_path / 'TEST-b.xml').write_text(
        '<testsuite name="b.BTest"><testcase classname="b.BTest" name="one"><error/></testcase></testsuite>')
    (tmp_path / 'TEST-broken.xml').write_text('<testsuite')
    counts = verify.junit_counts(tmp_path)
    assert (counts.passed, counts.failed, counts.skipped) == (1, 2, 1)
    assert counts.failing == ['a.ATest', 'b.BTest']


def test_cargo_results_are_summed_over_every_test_binary():
    output = (
        'test download::a ... ok\n'
        'test download::b ... FAILED\n'
        'test result: FAILED. 441 passed; 1 failed; 2 ignored; 0 measured; 0 filtered out; finished in 10.1s\n'
        'test result: ok. 2 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.0s\n')
    counts = verify.cargo_counts(output)
    assert (counts.passed, counts.failed, counts.skipped) == (443, 1, 2)
    assert counts.failing == ['download::b']


def test_pytest_and_node_results_are_read():
    pytest_counts = verify.pytest_counts('....\n3 failed, 40 passed, 2 skipped in 1.2s')
    assert (pytest_counts.passed, pytest_counts.failed, pytest_counts.skipped) == (40, 3, 2)
    node = verify.node_counts('# tests 12\n# pass 11\n# fail 1\n# skipped 0\n')
    assert (node.passed, node.failed) == (11, 1)


def test_the_engine_pins_are_read_from_the_app_build():
    pins = verify.engine_pins()
    assert pins and all('==' in pin for pin in pins)
    assert any(pin.startswith('yt-dlp==') for pin in pins)


def _write_fake_assemble_ui(root: Path, body: str) -> Path:
    script = root / 'desktop' / 'app' / 'scripts' / 'assemble-ui.mjs'
    script.parent.mkdir(parents=True, exist_ok=True)
    script.write_text(body, encoding='utf-8')
    return script


def test_the_app_placeholders_go_again_even_when_the_check_fails(tmp_path, monkeypatch):
    out = tmp_path / 'out'
    out.mkdir()
    monkeypatch.setattr(verify, 'ROOT', tmp_path)
    monkeypatch.setattr(verify, 'OUT', out)
    (tmp_path / 'desktop' / 'app' / 'src-tauri').mkdir(parents=True)
    _write_fake_assemble_ui(
        tmp_path,
        "import { mkdirSync, writeFileSync } from 'node:fs';\n"
        "mkdirSync('desktop/app/dist', { recursive: true });\n"
        "writeFileSync('desktop/app/dist/index.html', '<html>assembled</html>');\n",
    )

    def check():
        assert (tmp_path / 'desktop' / 'app' / 'dist' / 'index.html').read_text() == '<html>assembled</html>'
        assert (tmp_path / 'desktop' / 'app' / 'src-tauri' / 'engine').is_dir()
        raise RuntimeError('the build broke')

    with pytest.raises(RuntimeError):
        verify.with_app_placeholders(check, name='desktop-tests')
    assert not (tmp_path / 'desktop' / 'app' / 'dist').exists()
    assert not (tmp_path / 'desktop' / 'app' / 'src-tauri' / 'engine').exists()


def test_with_app_placeholders_propagates_assemble_ui_failure_and_cleans_up(tmp_path, monkeypatch):
    out = tmp_path / 'out'
    out.mkdir()
    monkeypatch.setattr(verify, 'ROOT', tmp_path)
    monkeypatch.setattr(verify, 'OUT', out)
    (tmp_path / 'desktop' / 'app' / 'src-tauri').mkdir(parents=True)
    _write_fake_assemble_ui(
        tmp_path,
        "import { mkdirSync } from 'node:fs';\n"
        "mkdirSync('desktop/app/dist', { recursive: true });\n"
        "console.error('missing design asset');\n"
        "process.exit(1);\n",
    )
    called = False

    def check():
        nonlocal called
        called = True
        return verify.Result('desktop-tests', 'passed')

    result = verify.with_app_placeholders(check, name='desktop-tests')
    assert not called
    assert result.name == 'desktop-tests'
    assert result.status == 'failed'
    assert result.log == 'build/verify/desktop-tests.log'
    assert 'missing design asset' in (out / 'desktop-tests.log').read_text()
    assert not (tmp_path / 'desktop' / 'app' / 'dist').exists()
    assert not (tmp_path / 'desktop' / 'app' / 'src-tauri' / 'engine').exists()


def test_with_app_placeholders_reports_could_not_run_when_node_is_missing(tmp_path, monkeypatch):
    out = tmp_path / 'out'
    out.mkdir()
    monkeypatch.setattr(verify, 'ROOT', tmp_path)
    monkeypatch.setattr(verify, 'OUT', out)
    (tmp_path / 'desktop' / 'app' / 'src-tauri').mkdir(parents=True)

    def missing_node(name, command, cwd=verify.ROOT, env=None):
        assert command == ['node', 'desktop/app/scripts/assemble-ui.mjs']
        (out / f'{name}.log').write_text('not found: node')
        return 127, 'not found: node', 0.0

    monkeypatch.setattr(verify, 'execute', missing_node)
    called = False

    def check():
        nonlocal called
        called = True
        return verify.Result('desktop-app-compiles', 'passed')

    result = verify.with_app_placeholders(check, name='desktop-app-compiles')
    assert not called
    assert result.name == 'desktop-app-compiles'
    assert result.status == 'could not run'
    assert 'not found: node' in result.note
    assert result.log == 'build/verify/desktop-app-compiles.log'
    assert not (tmp_path / 'desktop' / 'app' / 'src-tauri' / 'engine').exists()


def test_with_app_placeholders_preserves_preexisting_dist_directory(tmp_path, monkeypatch):
    out = tmp_path / 'out'
    out.mkdir()
    monkeypatch.setattr(verify, 'ROOT', tmp_path)
    monkeypatch.setattr(verify, 'OUT', out)
    (tmp_path / 'desktop' / 'app' / 'src-tauri').mkdir(parents=True)
    dist = tmp_path / 'desktop' / 'app' / 'dist'
    dist.mkdir(parents=True)
    (dist / 'stale.txt').write_text('old')
    _write_fake_assemble_ui(
        tmp_path,
        "import { mkdirSync, rmSync, writeFileSync } from 'node:fs';\n"
        "rmSync('desktop/app/dist', { recursive: true, force: true });\n"
        "mkdirSync('desktop/app/dist', { recursive: true });\n"
        "writeFileSync('desktop/app/dist/fresh.txt', 'new');\n",
    )

    result = verify.with_app_placeholders(lambda: verify.Result('desktop-tests', 'passed'), name='desktop-tests')
    assert result.status == 'passed'
    assert (dist / 'fresh.txt').read_text() == 'new'
    assert not (dist / 'stale.txt').exists()
    assert not (tmp_path / 'desktop' / 'app' / 'src-tauri' / 'engine').exists()


def test_the_newest_command_line_tools_are_picked_whatever_order_the_listing_keeps():
    listing = ('<url>commandlinetools-linux-11076708_latest.zip</url>'
               '<url>commandlinetools-mac-13114758_latest.zip</url>'
               '<url>commandlinetools-linux-13114758_latest.zip</url>'
               '<url>commandlinetools-linux-6200805_latest.zip</url>')
    assert verify.newest_command_line_tools(listing) == 'commandlinetools-linux-13114758_latest.zip'
    with pytest.raises(RuntimeError):
        verify.newest_command_line_tools('<url>commandlinetools-win-1_latest.zip</url>')


def _strip_yaml_comment(line: str) -> str:
    in_single = False
    in_double = False
    for index, char in enumerate(line):
        if char == "'" and not in_double:
            in_single = not in_single
        elif char == '"' and not in_single:
            in_double = not in_double
        elif char == '#' and not in_single and not in_double:
            return line[:index]
    return line


def _unquote(value: str) -> str:
    value = value.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ('"', "'"):
        return value[1:-1].strip()
    return value


def parse_top_level_permissions(text: str) -> dict[str, str] | None:
    """Reads the top-level YAML `permissions` block from a workflow file using the standard library only.

    Returns a `{scope: level}` mapping (empty dict for `permissions: {}`), or None if no top-level `permissions`
    block is declared. Scalar shorthands such as `read-all` or `write-all` are returned under the key `'*'`.
    """
    lines = text.splitlines()
    found: dict[str, str] | None = None
    index = 0
    while index < len(lines):
        raw = lines[index]
        stripped = _strip_yaml_comment(raw).rstrip()
        if re.match(r'^permissions\s*:', stripped):
            rest = stripped.split(':', 1)[1].strip()
            if rest:
                if rest.startswith('{') and rest.endswith('}'):
                    found = {}
                    inner = rest[1:-1].strip()
                    if inner:
                        for entry in inner.split(','):
                            if ':' not in entry:
                                raise ValueError(f'malformed inline permissions entry: {entry!r}')
                            scope, level = entry.split(':', 1)
                            found[_unquote(scope)] = _unquote(level)
                else:
                    found = {'*': _unquote(rest)}
                index += 1
                continue

            entries: dict[str, str] = {}
            index += 1
            while index < len(lines):
                body_raw = lines[index]
                body = _strip_yaml_comment(body_raw).rstrip()
                if not body.strip():
                    index += 1
                    continue
                if not body_raw[0].isspace():
                    break
                if ':' not in body:
                    raise ValueError(f'malformed permissions line: {body_raw!r}')
                scope, level = body.split(':', 1)
                entries[_unquote(scope)] = _unquote(level)
                index += 1
            found = entries if entries else None
            continue
        index += 1
    return found


def assert_read_only_top_level_permissions(text: str, name: str = 'workflow') -> None:
    permissions = parse_top_level_permissions(text)
    assert permissions is not None, f'{name} must declare a top-level permissions block'
    write_scopes = [
        f'{scope}: {level}'
        for scope, level in permissions.items()
        if level.lower() in ('write', 'write-all')
    ]
    assert not write_scopes, f'{name} grants top-level write permissions: {", ".join(write_scopes)}'


def test_every_workflow_declares_read_only_top_level_permissions():
    workflows = sorted((ROOT / '.github' / 'workflows').glob('*.yml'))
    assert workflows, 'no GitHub Actions workflow files found'
    for workflow in workflows:
        assert_read_only_top_level_permissions(workflow.read_text(encoding='utf-8'), workflow.name)


def test_workflow_permissions_guard_rejects_missing_or_write_top_level_permissions():
    missing_top_level = (
        'name: Example\n'
        'on: [push]\n'
        'jobs:\n'
        '  release:\n'
        '    runs-on: ubuntu-latest\n'
        '    permissions:\n'
        '      contents: write\n'
        '    steps: []\n'
    )
    with pytest.raises(AssertionError, match='top-level permissions'):
        assert_read_only_top_level_permissions(missing_top_level, 'missing.yml')

    block_write = (
        'name: Example\n'
        'on: [push]\n'
        'permissions:\n'
        '  contents: write\n'
        'jobs:\n'
        '  build:\n'
        '    runs-on: ubuntu-latest\n'
    )
    with pytest.raises(AssertionError, match='contents: write'):
        assert_read_only_top_level_permissions(block_write, 'block-write.yml')

    inline_write = (
        'name: Example\n'
        'on: [push]\n'
        'permissions: { contents: read, packages: write }\n'
        'jobs: {}\n'
    )
    with pytest.raises(AssertionError, match='packages: write'):
        assert_read_only_top_level_permissions(inline_write, 'inline-write.yml')

    write_all = (
        'name: Example\n'
        'on: [push]\n'
        'permissions: write-all\n'
        'jobs: {}\n'
    )
    with pytest.raises(AssertionError, match='write-all'):
        assert_read_only_top_level_permissions(write_all, 'write-all.yml')

    valid_with_job_write = (
        'name: Example\n'
        'on: [push]\n'
        'permissions:\n'
        '  contents: read # never grant write at top level\n'
        'jobs:\n'
        '  release:\n'
        '    runs-on: ubuntu-latest\n'
        '    permissions:\n'
        '      contents: write\n'
    )
    assert_read_only_top_level_permissions(valid_with_job_write, 'valid.yml')
    assert_read_only_top_level_permissions('permissions: { contents: read }\njobs: {}\n', 'inline-valid.yml')
    assert_read_only_top_level_permissions('permissions: {}\njobs: {}\n', 'empty-valid.yml')


def test_desktop_format_checks_all_workspace_crates(monkeypatch):
    recorded = {}

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = (command, cwd)
        return verify.Result(name, 'passed')

    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    monkeypatch.setattr(verify, 'linux_app_libraries', lambda: False)
    for check in verify.checks_for('desktop', [], False):
        check()

    assert recorded['desktop-format'] == (['cargo', 'fmt', '--all', '--check'], verify.ROOT / 'desktop')
    desktop_workflow = (ROOT / '.github' / 'workflows' / 'desktop.yml').read_text()
    assert 'cargo fmt --all --check' in desktop_workflow


@pytest.mark.parametrize('platform, has_linux_libs', [
    ('linux', True),
    ('win32', False),
])
def test_desktop_tests_runs_workspace_with_ui_assembly_when_app_libraries_exist(
    monkeypatch, platform, has_linux_libs
):
    recorded = {}
    wrapped = []

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = (command, cwd, reader)
        return verify.Result(name, 'passed')

    def fake_with_app_placeholders(run, name='desktop-ui-assemble'):
        wrapped.append(name)
        return run()

    monkeypatch.setattr(verify.sys, 'platform', platform)
    monkeypatch.setattr(verify, 'linux_app_libraries', lambda: has_linux_libs)
    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    monkeypatch.setattr(verify, 'with_app_placeholders', fake_with_app_placeholders)

    for check in verify.checks_for('desktop', [], False):
        check()

    assert recorded['desktop-tests'] == (
        ['cargo', 'test', '--workspace'],
        verify.ROOT / 'desktop',
        verify.cargo_counts,
    )
    assert 'desktop-tests' in wrapped


def test_desktop_tests_falls_back_to_chaya_core_when_linux_libraries_missing(monkeypatch):
    recorded = {}
    wrapped = []

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = (command, cwd, reader)
        return verify.Result(name, 'passed')

    def fake_with_app_placeholders(run, name='desktop-ui-assemble'):
        wrapped.append(name)
        return run()

    monkeypatch.setattr(verify.sys, 'platform', 'linux')
    monkeypatch.setattr(verify, 'linux_app_libraries', lambda: False)
    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    monkeypatch.setattr(verify, 'with_app_placeholders', fake_with_app_placeholders)

    for check in verify.checks_for('desktop', [], False):
        check()

    assert recorded['desktop-tests'] == (
        ['cargo', 'test', '-p', 'chaya-core'],
        verify.ROOT / 'desktop',
        verify.cargo_counts,
    )
    assert 'desktop-tests' not in wrapped


def test_desktop_packaging_runs_engine_and_tour_tests(monkeypatch):
    recorded = {}

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = (command, cwd, reader)
        return verify.Result(name, 'passed')

    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    monkeypatch.setattr(verify, 'linux_app_libraries', lambda: False)
    for check in verify.checks_for('desktop', [], False):
        check()

    expected_args = ['-m', 'pytest', '-q', '-p', 'no:cacheprovider', 'desktop/engine', 'desktop/app/tour']
    assert recorded['desktop-packaging'] == (
        [str(verify.venv_python()), *expected_args],
        verify.ROOT,
        verify.pytest_counts,
    )
    desktop_workflow = (ROOT / '.github' / 'workflows' / 'desktop.yml').read_text()
    assert 'python ' + ' '.join(expected_args) in desktop_workflow


def test_desktop_setup_provisions_python_and_deduplicates_across_areas(tmp_path, monkeypatch, capsys):
    assert verify.SETUP['desktop'] == (verify.setup_python, verify.setup_desktop)
    assert verify.SETUP['engine'] == (verify.setup_python, verify.setup_node)
    assert verify.SETUP['site'] == (verify.setup_node,)
    calls = []

    def fake_python():
        calls.append('python')
        return 'Python packages ready'

    def fake_desktop():
        calls.append('desktop')
        return 'Rust crates fetched'

    def fake_node():
        calls.append('node')
        return 'Node ready'

    replacements = {
        verify.setup_python: fake_python,
        verify.setup_desktop: fake_desktop,
        verify.setup_node: fake_node,
    }
    monkeypatch.setattr(verify, 'OUT', tmp_path)
    monkeypatch.setattr(verify, 'changed_paths', lambda base: [])
    monkeypatch.setattr(
        verify,
        'SETUP',
        {area: tuple(replacements.get(step, step) for step in steps) for area, steps in verify.SETUP.items()},
    )

    assert verify.main(['--only', 'desktop', '--setup']) == 0
    assert calls == ['python', 'desktop']

    calls.clear()
    assert verify.main(['--only', 'engine,desktop', '--setup']) == 0
    assert calls == ['python', 'node', 'desktop']

    calls.clear()
    assert verify.main(['--only', 'engine,site', '--setup']) == 0
    assert calls == ['python', 'node']

    calls.clear()
    capsys.readouterr()

    def failing_python():
        calls.append('python')
        raise RuntimeError('offline')

    monkeypatch.setattr(
        verify,
        'SETUP',
        {
            **verify.SETUP,
            'desktop': (failing_python, fake_desktop),
        },
    )
    assert verify.main(['--only', 'desktop', '--setup']) == 1
    assert calls == ['python', 'desktop']
    output = capsys.readouterr().out
    assert 'failing_python failed: offline' in output
    assert 'Rust crates fetched' in output

    calls.clear()
    monkeypatch.setattr(verify, 'checks_for', lambda area, paths, everything: [
        lambda: verify.Result('desktop-tests', 'passed'),
    ])
    assert verify.main(['--only', 'desktop']) == 0
    assert calls == ['python', 'desktop']


@pytest.mark.parametrize('paths, everything, expect_offline', [
    ([], False, True),
    (['desktop/core/src/download/manager.rs'], False, True),
    (['desktop/core/src/speech/models.json'], False, False),
    (['desktop/engine/check_models.py'], False, False),
    (['desktop/core/src/download/manager.rs'], True, False),
])
def test_desktop_model_pins_runs_offline_unless_pins_or_checker_changed_or_all(
    monkeypatch, paths, everything, expect_offline
):
    recorded = {}

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = command
        return verify.Result(name, 'passed')

    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    monkeypatch.setattr(verify, 'linux_app_libraries', lambda: False)
    for check in verify.checks_for('desktop', paths, everything):
        check()

    expected = [str(verify.venv_python()), 'desktop/engine/check_models.py']
    if expect_offline:
        expected.append('--offline')
    assert recorded['desktop-model-pins'] == expected


def _build_workflow_filter_step() -> tuple[dict[str, str], str]:
    """Extract the env mapping and bash script of the 'Check changed paths' step in build.yml."""
    text = (ROOT / '.github' / 'workflows' / 'build.yml').read_text()
    match = re.search(
        r'^\s*- name: Check changed paths\n(?P<body>(?:^[ \t]+.*\n|\n)*?)(?=^\s*- name:|\n  \S|\Z)',
        text,
        re.M,
    )
    assert match, 'Check changed paths step not found in build.yml'
    body = match.group('body')
    env_match = re.search(r'^\s+env:\n(?P<env>(?:^[ \t]{10,}\S.*\n)+)', body, re.M)
    env_map: dict[str, str] = {}
    if env_match:
        for line in env_match.group('env').splitlines():
            key, value = line.strip().split(':', 1)
            env_map[key.strip()] = value.strip()
    run_match = re.search(r'^\s+run: \|\n(?P<script>(?:^[ \t]{10,}.*\n|\n)+)', body, re.M)
    assert run_match, 'run block not found in Check changed paths step'
    return env_map, textwrap.dedent(run_match.group('script'))


def _git(repo: Path, *args: str) -> str:
    result = subprocess.run(
        ['git', '-c', 'user.name=Test', '-c', 'user.email=test@example.com', *args],
        cwd=repo,
        capture_output=True,
        text=True,
        check=True,
    )
    return result.stdout.strip()


def _commit_file(repo: Path, rel_path: str, content: str, message: str) -> str:
    target = repo / rel_path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content)
    _git(repo, 'add', rel_path)
    _git(repo, 'commit', '-m', message)
    return _git(repo, 'rev-parse', 'HEAD')


def _run_filter_step(repo: Path, tmp_path: Path, *, event_name: str, pr_base_sha: str = '',
                     push_before_sha: str = '') -> dict[str, str]:
    env_map, script = _build_workflow_filter_step()
    assert env_map == {
        'EVENT_NAME': '${{ github.event_name }}',
        'PR_BASE_SHA': '${{ github.event.pull_request.base.sha }}',
        'PUSH_BEFORE_SHA': '${{ github.event.before }}',
    }
    output_file = tmp_path / 'github_output.txt'
    output_file.write_text('')
    env = os.environ.copy()
    env.update({
        'EVENT_NAME': event_name,
        'PR_BASE_SHA': pr_base_sha,
        'PUSH_BEFORE_SHA': push_before_sha,
        'GITHUB_OUTPUT': str(output_file),
    })
    result = subprocess.run(
        ['bash', '-eo', 'pipefail', '-c', script],
        cwd=repo,
        env=env,
        capture_output=True,
        text=True,
    )
    assert result.returncode == 0, f'Filter step failed:\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}'
    outputs: dict[str, str] = {}
    for line in output_file.read_text().splitlines():
        if '=' in line:
            k, v = line.split('=', 1)
            outputs[k] = v
    return outputs


def test_build_workflow_uses_push_before_sha_for_multi_commit_pushes(tmp_path):
    repo = tmp_path / 'repo'
    repo.mkdir()
    _git(repo, 'init')
    base = _commit_file(repo, 'README.md', 'initial\n', 'initial')
    _commit_file(repo, 'app/src/main/java/com/chaya/app/Main.kt', 'class Main\n', 'touch main code')
    _commit_file(repo, 'README.md', 'updated docs\n', 'docs only final commit')

    outputs = _run_filter_step(repo, tmp_path, event_name='push', push_before_sha=base)
    assert outputs == {'main_code': 'true', 'android': 'true'}


def test_build_workflow_skips_main_code_and_android_for_docs_only_push(tmp_path):
    repo = tmp_path / 'repo'
    repo.mkdir()
    _git(repo, 'init')
    base = _commit_file(repo, 'README.md', 'initial\n', 'initial')
    _commit_file(repo, 'docs/ROADMAP.md', 'roadmap\n', 'docs only')

    outputs = _run_filter_step(repo, tmp_path, event_name='push', push_before_sha=base)
    assert outputs == {'main_code': 'false', 'android': 'false'}


@pytest.mark.parametrize('changed_file', [
    'site/index.html',
    '.github/workflows/site.yml',
])
def test_build_workflow_skips_android_for_site_only_changes(tmp_path, changed_file):
    repo = tmp_path / 'repo'
    repo.mkdir()
    _git(repo, 'init')
    base = _commit_file(repo, 'README.md', 'initial\n', 'initial')
    _commit_file(repo, changed_file, 'updated\n', f'touch {changed_file}')

    outputs = _run_filter_step(repo, tmp_path, event_name='pull_request', pr_base_sha=base)
    assert outputs == {'main_code': 'false', 'android': 'false'}


def test_site_checks_run_node_tests_and_build_into_verify_dir(monkeypatch):
    recorded = {}

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = (command, cwd, reader)
        return verify.Result(name, 'passed')

    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    for check in verify.checks_for('site', [], False):
        check()

    assert list(recorded) == ['site-tests', 'site-build']
    site_dir = verify.ROOT / 'site'
    expected_tests = sorted(str(p) for p in (site_dir / 'test').glob('*.test.mjs'))
    assert expected_tests, 'expected at least one site test file'
    assert recorded['site-tests'] == (['node', '--test', *expected_tests], site_dir, verify.node_counts)
    assert recorded['site-build'] == (['bash', str(site_dir / 'build.sh'), str(verify.OUT / 'site')], verify.ROOT, None)


@pytest.mark.parametrize('results', [
    [verify.Result('android-unit-tests', 'flaky', note='failed, then passed when run again: ATest')],
    [
        verify.Result('android-unit-tests', 'flaky', note='failed, then passed when run again: ATest'),
        verify.Result('desktop-app-compiles', 'could not run', note='missing libs'),
    ],
])
def test_main_exits_nonzero_on_flaky_results(tmp_path, monkeypatch, capsys, results):
    monkeypatch.setattr(verify, 'OUT', tmp_path)
    monkeypatch.setattr(verify, 'changed_paths', lambda base: ['app/src/test/java/ATest.kt'])
    monkeypatch.setattr(verify, 'checks_for', lambda area, paths, everything: [lambda r=r: r for r in results])

    code = verify.main(['--only', 'android', '--no-setup'])
    output = capsys.readouterr().out

    assert code == 1
    assert 'FAILED (flaky): android-unit-tests' in output
    assert 'All checks passed' not in output


def test_build_workflow_uses_pr_base_sha_for_pull_requests(tmp_path):
    repo = tmp_path / 'repo'
    repo.mkdir()
    _git(repo, 'init')
    base = _commit_file(repo, 'README.md', 'initial\n', 'initial')
    _commit_file(repo, 'app/src/test/java/com/chaya/app/MainTest.kt', 'class MainTest\n', 'test only')
    _commit_file(repo, 'README.md', 'docs\n', 'docs only')

    outputs = _run_filter_step(repo, tmp_path, event_name='pull_request', pr_base_sha=base)
    assert outputs == {'main_code': 'false', 'android': 'true'}


def test_build_workflow_triggers_android_for_shared_fixture_only_pr(tmp_path):
    repo = tmp_path / 'repo'
    repo.mkdir()
    _git(repo, 'init')
    base = _commit_file(repo, 'README.md', 'initial\n', 'initial')
    _commit_file(repo, 'desktop/core/tests/fixtures/links.json', '{}\n', 'shared fixture only')

    outputs = _run_filter_step(repo, tmp_path, event_name='pull_request', pr_base_sha=base)
    assert outputs == {'main_code': 'false', 'android': 'true'}


@pytest.mark.parametrize('event_name, pr_base_sha, push_before_sha', [
    ('push', '', '0000000000000000000000000000000000000000'),
    ('push', '', 'deadbeefdeadbeefdeadbeefdeadbeefdeadbeef'),
    ('push', '', ''),
    ('workflow_dispatch', '', ''),
    ('pull_request', '', ''),
])
def test_build_workflow_fails_open_when_diff_base_is_unresolvable(
    tmp_path, event_name, pr_base_sha, push_before_sha
):
    repo = tmp_path / 'repo'
    repo.mkdir()
    _git(repo, 'init')
    _commit_file(repo, 'README.md', 'initial\n', 'initial')
    _commit_file(repo, 'README.md', 'docs only\n', 'docs only')

    outputs = _run_filter_step(
        repo,
        tmp_path,
        event_name=event_name,
        pr_base_sha=pr_base_sha,
        push_before_sha=push_before_sha,
    )
    assert outputs == {'main_code': 'true', 'android': 'true'}


def _robolectric_test_sdks() -> set[int]:
    """Return every Android API level declared in @Config(sdk = [...]) under app/src/test/."""
    sdks: set[int] = set()
    test_root = ROOT / 'app' / 'src' / 'test'
    config_sdk_re = re.compile(r'@Config\s*\([^)]*\bsdk\s*=\s*\[([^\]]+)\]', re.DOTALL)
    for source in (*test_root.rglob('*.kt'), *test_root.rglob('*.java')):
        for match in config_sdk_re.finditer(source.read_text(encoding='utf-8')):
            for level in re.findall(r'\b(\d+)\b', match.group(1)):
                sdks.add(int(level))
    return sdks


def _workflow_job_block(workflow_text: str, job_name: str) -> str:
    """Return the indented YAML block for a single job under jobs: in a workflow file."""
    match = re.search(
        rf'^  {re.escape(job_name)}:\n(?P<body>(?:^(?:    .*|[ \t]*)\n)*)',
        workflow_text,
        re.M,
    )
    assert match, f'job {job_name!r} not found in workflow'
    return match.group('body')


def test_robolectric_sdks_are_pinned_offline_and_preview_writes_gradle_cache():
    used_sdks = _robolectric_test_sdks()
    assert used_sdks, 'expected at least one @Config(sdk = [...]) annotation in app/src/test/'

    catalog = tomllib.loads((ROOT / 'gradle' / 'libs.versions.toml').read_text(encoding='utf-8'))
    versions = catalog.get('versions', {})
    libraries = catalog.get('libraries', {})

    pinned_sdks: dict[int, tuple[str, str]] = {}
    for alias, entry in libraries.items():
        if not isinstance(entry, dict):
            continue
        if entry.get('group') == 'org.robolectric' and entry.get('name') == 'android-all-instrumented':
            api_match = re.search(r'api(\d+)$', alias)
            assert api_match, f'Robolectric SDK alias {alias!r} should end with api<level>'
            version = entry.get('version')
            if isinstance(version, dict) and 'ref' in version:
                version = versions.get(version['ref'])
            assert isinstance(version, str) and version, f'{alias!r} must resolve to a pinned version string'
            pinned_sdks[int(api_match.group(1))] = (alias, version)

    missing_pins = sorted(used_sdks - set(pinned_sdks))
    assert not missing_pins, (
        f'Robolectric @Config SDKs missing from gradle/libs.versions.toml: {missing_pins}. '
        'Pin org.robolectric:android-all-instrumented for each SDK level.'
    )

    app_gradle = (ROOT / 'app' / 'build.gradle.kts').read_text(encoding='utf-8')
    for sdk in sorted(used_sdks):
        alias, _ = pinned_sdks[sdk]
        accessor = 'libs.' + alias.replace('-', '.')
        assert accessor in app_gradle, f'app/build.gradle.kts must resolve {accessor} for API {sdk}'

    assert re.search(r'systemProperty\(\s*"robolectric\.offline"\s*,\s*"true"\s*\)', app_gradle), (
        'app/build.gradle.kts must pass robolectric.offline=true to unit test JVMs'
    )
    assert re.search(r'systemProperty\(\s*"robolectric\.dependency\.dir"\s*,', app_gradle), (
        'app/build.gradle.kts must pass robolectric.dependency.dir to unit test JVMs'
    )

    build_yml = (ROOT / '.github' / 'workflows' / 'build.yml').read_text(encoding='utf-8')
    preview_job = _workflow_job_block(build_yml, 'preview')
    assert "refs/heads/main" in preview_job, 'preview job must stay restricted to refs/heads/main'
    assert 'gradle/actions/setup-gradle@v4' in preview_job
    assert not re.search(r'^\s*cache-read-only:\s*true\b', preview_job, re.M), (
        'preview job must not set cache-read-only: true on setup-gradle'
    )
    assert re.search(r'^\s*cache-read-only:\s*false\b', preview_job, re.M), (
        'preview job must set cache-read-only: false on setup-gradle'
    )


def test_engine_tests_require_test_tools_and_engine_workflow_provisions_node(monkeypatch):
    recorded = {}

    def fake_plain_check(name, command, cwd=verify.ROOT, reader=None, env=None):
        recorded[name] = (command, cwd, reader, env)
        return verify.Result(name, 'passed')

    monkeypatch.setattr(verify, 'plain_check', fake_plain_check)
    for check in verify.checks_for('engine', [], False):
        check()

    assert recorded['engine-tests'] == (
        [str(verify.venv_python()), '-m', 'pytest', 'app/src/test/python', '-q'],
        verify.ROOT,
        verify.pytest_counts,
        {'CHAYA_REQUIRE_TEST_TOOLS': '1'},
    )

    monkeypatch.setattr(verify.shutil, 'which', lambda name: '/usr/bin/node' if name == 'node' else None)
    assert verify.setup_node() == 'Node ready'
    monkeypatch.setattr(verify.shutil, 'which', lambda name: None)
    assert 'no node here' in verify.setup_node()

    engine_yml = (ROOT / '.github' / 'workflows' / 'engine.yml').read_text(encoding='utf-8')
    pytest_job = _workflow_job_block(engine_yml, 'pytest')
    setup_node_match = re.search(
        r"uses:\s*actions/setup-node@v4\s*\n\s*with:\s*\n\s*node-version:\s*'22'",
        pytest_job,
    )
    assert setup_node_match, 'engine.yml pytest job must set up Node 22 via actions/setup-node@v4'
    pytest_run_match = re.search(r'run:\s*pytest app/src/test/python -q', pytest_job)
    assert pytest_run_match, 'engine.yml pytest job must run pytest app/src/test/python -q'
    assert setup_node_match.start() < pytest_run_match.start(), (
        'engine.yml must provision Node before running pytest'
    )

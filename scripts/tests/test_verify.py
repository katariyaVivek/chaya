"""Tests for scripts/verify.py: which areas a change touches (CI's path rules), and how results are read."""
import importlib.util
import re
import sys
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
    ('desktop/design/chaya-mark.js', {'desktop'}),
    ('docs/ROADMAP.md', set()),
    ('README.md', set()),
    ('.github/workflows/build.yml', {'android', 'kit'}),
    ('.github/workflows/desktop.yml', {'desktop', 'kit'}),
    ('.github/workflows/engine.yml', {'android', 'engine', 'kit'}),
    ('scripts/verify.py', {'android', 'kit'}),
    ('site/index.html', {'android'}),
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


def test_the_rules_match_the_ones_written_in_ci():
    """The path lists here are copies of CI's: a change to either that the other misses fails this test."""
    workflows = ROOT / '.github' / 'workflows'
    build = (workflows / 'build.yml').read_text()
    assert verify.NOT_ANDROID.pattern.strip('^') in build.replace("'", '').replace('\\\\', '\\')
    for path in verify.ANDROID_MAIN_CODE:
        assert path.rstrip('/') in build
    for name, paths in (('engine.yml', verify.ENGINE), ('desktop.yml', verify.DESKTOP)):
        listed = re.findall(r"^\s+- '([^']+)'", (workflows / name).read_text(), re.M)
        for path in paths:
            if path.startswith('.github/workflows/') and not path.endswith(name):
                continue
            assert any(item.rstrip('*').rstrip('/') == path.rstrip('/') for item in listed), f'{path} not in {name}'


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


def test_the_app_placeholders_go_again_even_when_the_check_fails(tmp_path, monkeypatch):
    monkeypatch.setattr(verify, 'ROOT', tmp_path)
    (tmp_path / 'desktop' / 'app' / 'src-tauri').mkdir(parents=True)

    def check():
        assert (tmp_path / 'desktop' / 'app' / 'dist').is_dir()
        raise RuntimeError('the build broke')

    with pytest.raises(RuntimeError):
        verify.with_app_placeholders(check)
    assert not (tmp_path / 'desktop' / 'app' / 'dist').exists()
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


"""Tests for scripts/verify.py: which areas a change touches (CI's path rules), and how results are read."""
import importlib.util
import re
import stat
import subprocess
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
    ('.github/workflows/desktop.yml', {'desktop'}),
    ('.github/workflows/engine.yml', {'android', 'engine'}),
    ('scripts/verify.py', {'android', 'kit'}),
    ('.githooks/pre-commit', {'android', 'kit'}),
    ('.githooks/pre-push', {'android', 'kit'}),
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


def test_setup_git_hooks_configures_local_hooks_path_and_is_idempotent(tmp_path, monkeypatch):
    subprocess.run(['git', 'init'], cwd=tmp_path, check=True, capture_output=True)
    monkeypatch.setattr(verify, 'ROOT', tmp_path)

    first = verify.setup_git_hooks()
    assert 'configured' in first.lower()
    hooks_path = subprocess.run(
        ['git', 'config', '--local', '--get', 'core.hooksPath'],
        cwd=tmp_path, check=True, capture_output=True, text=True,
    ).stdout.strip()
    assert hooks_path == '.githooks'

    calls: list[list[str]] = []
    real_run_quiet = verify.run_quiet

    def spy_run_quiet(command: list[str], **kwargs):
        calls.append(command)
        return real_run_quiet(command, **kwargs)

    monkeypatch.setattr(verify, 'run_quiet', spy_run_quiet)
    second = verify.setup_git_hooks()
    assert 'ready' in second.lower()
    assert not any(cmd[:3] == ['git', 'config', '--local'] and '--get' not in cmd for cmd in calls)


def test_setup_git_hooks_skips_cleanly_outside_a_git_working_tree(tmp_path, monkeypatch):
    monkeypatch.setattr(verify, 'ROOT', tmp_path)
    result = verify.setup_git_hooks()
    assert 'skipped' in result.lower()


def test_githooks_are_executable_and_valid_posix_shell():
    for name in ('pre-commit', 'pre-push'):
        hook = ROOT / '.githooks' / name
        assert hook.is_file(), f'missing {hook}'
        mode = stat.S_IMODE(hook.stat().st_mode)
        assert mode == 0o755, f'{hook} has mode {oct(mode)}, expected 0o755'
        syntax = subprocess.run(['sh', '-n', str(hook)], capture_output=True, text=True)
        assert syntax.returncode == 0, syntax.stderr


def test_main_runs_setup_git_hooks_unless_no_setup(tmp_path, monkeypatch):
    monkeypatch.setattr(verify, 'OUT', tmp_path / 'out')
    calls: list[str] = []
    monkeypatch.setattr(verify, 'setup_git_hooks', lambda: calls.append('hooks') or 'Git hooks ready (.githooks)')
    monkeypatch.setitem(verify.SETUP, 'kit', lambda: calls.append('kit') or 'Python packages ready')
    monkeypatch.setattr(verify, 'checks_for', lambda area, paths, everything: [lambda: verify.Result('kit-tests', 'passed')])

    assert verify.main(['--setup', '--only', 'kit']) == 0
    assert calls == ['hooks', 'kit']

    calls.clear()
    assert verify.main(['--no-setup', '--only', 'kit']) == 0
    assert calls == []


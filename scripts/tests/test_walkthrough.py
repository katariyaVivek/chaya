"""Unit tests for .github/scripts/walkthrough.py."""
from __future__ import annotations

import importlib.util
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[2]
WALKTHROUGH_PATH = ROOT / ".github" / "scripts" / "walkthrough.py"
spec = importlib.util.spec_from_file_location("walkthrough", WALKTHROUGH_PATH)
walkthrough = importlib.util.module_from_spec(spec)
sys.modules["walkthrough"] = walkthrough
spec.loader.exec_module(walkthrough)


def _node(*, text="", desc="", cls="", bounds="[0,0][100,100]", focused=None):
    node = {
        "text": text,
        "content-desc": desc,
        "class": cls,
        "bounds": bounds,
    }
    if focused is not None:
        node["focused"] = focused
    return node


@pytest.fixture(autouse=True)
def _reset_walkthrough_state(tmp_path, monkeypatch):
    monkeypatch.setattr(walkthrough, "results", [])
    monkeypatch.setattr(walkthrough, "shot_count", 0)
    monkeypatch.setattr(walkthrough, "fixture_error", None)
    monkeypatch.setattr(walkthrough, "EVIDENCE", tmp_path)
    monkeypatch.setattr(walkthrough.time, "sleep", lambda _s: None)


# --------------------------------------------------------------------------- #
# Crash detection in save_logcat() / detect_crash()
# --------------------------------------------------------------------------- #


def test_save_logcat_records_failure_for_java_fatal_exception(monkeypatch):
    logcat = (
        "04-12 10:00:00.100  1234  1234 E AndroidRuntime: FATAL EXCEPTION: main\n"
        "04-12 10:00:00.101  1234  1234 E AndroidRuntime: Process: com.chaya.app, PID: 1234\n"
        "04-12 10:00:00.102  1234  1234 E AndroidRuntime: java.lang.IllegalStateException: boom\n"
    )
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: logcat)

    walkthrough.save_logcat("hls")

    assert any(not ok and "crashed" in step for step, ok, _ in walkthrough.results)


def test_save_logcat_records_failure_for_native_fatal_signal_same_line(monkeypatch):
    logcat = (
        "04-12 10:00:00.123  4321  4355 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), "
        "fault addr 0x0 in tid 4355 (RenderThread), pid 4321 (com.chaya.app)\n"
    )
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: logcat)

    walkthrough.save_logcat("local")

    assert any(not ok and "crashed" in step for step, ok, _ in walkthrough.results)


def test_save_logcat_records_failure_for_native_fatal_signal_tombstone(monkeypatch):
    logcat = (
        "04-12 10:00:00.123  4321  4355 F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) "
        "in tid 4355 (Thread-2), pid 4321 (pool-1-thread)\n"
        "04-12 10:00:00.200  4400  4400 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** ***\n"
        "04-12 10:00:00.201  4400  4400 F DEBUG   : Build fingerprint: 'google/sdk/generic:14'\n"
        "04-12 10:00:00.202  4400  4400 F DEBUG   : pid: 4321, tid: 4355, name: Thread-2  >>> com.chaya.app <<<\n"
    )
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: logcat)

    walkthrough.save_logcat("engine")

    assert any(not ok and "crashed" in step for step, ok, _ in walkthrough.results)


def test_save_logcat_ignores_crashes_from_other_processes(monkeypatch):
    logcat = (
        "04-12 09:59:00.000  1000  1000 I Chaya   : started com.chaya.app\n"
        + ("04-12 09:59:10.000  1000  1000 I Chaya   : normal log line\n" * 20)
        + "04-12 10:00:00.100  2222  2222 E AndroidRuntime: FATAL EXCEPTION: main\n"
        + "04-12 10:00:00.101  2222  2222 E AndroidRuntime: Process: com.android.systemui, PID: 2222\n"
        + "04-12 10:00:01.100  3333  3333 F libc    : Fatal signal 11 (SIGSEGV), pid 3333 (surfaceflinger)\n"
        + "04-12 10:00:01.200  3400  3400 F DEBUG   : pid: 3333, tid: 3333 >>> /system/bin/surfaceflinger <<<\n"
    )
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: logcat)

    walkthrough.save_logcat("tabs")

    assert not any(not ok for _, ok, _ in walkthrough.results)


# --------------------------------------------------------------------------- #
# AppDied failure retention vs EmulatorGone handling in main()
# --------------------------------------------------------------------------- #


def _stub_main_env(monkeypatch, *, hls_fn, logcat_text=""):
    logcat_pending = [logcat_text]

    def fake_adb(*args, **kw):
        if args[:2] == ("logcat", "-d"):
            text = logcat_pending[0]
            logcat_pending[0] = ""
            return text
        return ""

    monkeypatch.setattr(walkthrough, "adb", fake_adb)
    monkeypatch.setattr(walkthrough, "sh", lambda cmd, **kw: "Physical size: 1080x2400\n" if cmd == "wm size" else "")
    monkeypatch.setattr(
        walkthrough,
        "run",
        lambda cmd, **kw: subprocess.CompletedProcess(cmd, 0, stdout="Success\n", stderr=""),
    )
    monkeypatch.setattr(walkthrough, "make_fixture", lambda: None)
    monkeypatch.setattr(walkthrough, "start_fixture_server", lambda: SimpleNamespace(pid=99999))
    monkeypatch.setattr(walkthrough, "stop_fixture_server", lambda _proc: None)
    monkeypatch.setattr(walkthrough, "emulator_answers", lambda: True)

    for name, fn_name in walkthrough.SCENARIOS:
        monkeypatch.setattr(walkthrough, fn_name, hls_fn if name == "hls" else (lambda: None))


def test_main_preserves_crash_failures_and_exits_1_on_app_died(monkeypatch):
    calls = 0
    crash_logcat = (
        "04-12 10:00:00.100  1234  1234 E AndroidRuntime: FATAL EXCEPTION: main\n"
        "04-12 10:00:00.101  1234  1234 E AndroidRuntime: Process: com.chaya.app, PID: 1234\n"
    )

    def crashing_hls():
        nonlocal calls
        calls += 1
        walkthrough.record("hls: pre-crash failure", False, "something broke")
        if calls == 1:
            raise walkthrough.AppDied("com.chaya.app is not running")

    _stub_main_env(monkeypatch, hls_fn=crashing_hls, logcat_text=crash_logcat)

    with pytest.raises(SystemExit) as exc:
        walkthrough.main()

    assert exc.value.code == 1
    assert calls == 1, "AppDied must not silently retry the scenario"
    failed_steps = [step for step, ok, _ in walkthrough.results if not ok]
    assert all(step.startswith("hls:") for step in failed_steps), f"Unexpected non-hls failures: {failed_steps}"
    assert len(failed_steps) == 3, f"Expected only the 3 hls failures, got: {failed_steps}"
    assert any("pre-crash failure" in step for step in failed_steps)
    assert any("crashed" in step for step in failed_steps)
    assert any("hls" in step and ("died" in step or "killed" in step) for step in failed_steps)
    assert not (walkthrough.EVIDENCE / walkthrough.EMULATOR_GONE).exists()


def test_main_marks_emulator_gone_for_fresh_emulator_rerun(monkeypatch):
    def vanished_hls():
        raise walkthrough.EmulatorGone("the emulator stopped answering")

    _stub_main_env(monkeypatch, hls_fn=vanished_hls)

    with pytest.raises(SystemExit) as exc:
        walkthrough.main()

    assert exc.value.code == 1
    assert (walkthrough.EVIDENCE / walkthrough.EMULATOR_GONE).exists()


# --------------------------------------------------------------------------- #
# retap_until(): app health, ANR dismissal, expect & expect_gone
# --------------------------------------------------------------------------- #


def test_retap_until_checks_app_health_and_propagates_app_died(monkeypatch):
    health_checks = 0

    def failing_require_app():
        nonlocal health_checks
        health_checks += 1
        raise walkthrough.AppDied("com.chaya.app is not running")

    monkeypatch.setattr(walkthrough, "require_app", failing_require_app)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([_node(text="Quality")], b""))
    monkeypatch.setattr(walkthrough, "tap_node", lambda _n: None)

    with pytest.raises(walkthrough.AppDied):
        walkthrough.retap_until({"text": "Quality"}, {"text": "Choose quality"}, tries=1, wait=1)

    assert health_checks >= 1


def test_retap_until_dismisses_anr_dialog_while_waiting(monkeypatch):
    tapped = []
    dumps = iter([
        (
            [
                _node(text="Chaya isn't responding"),
                _node(text="Wait", bounds="[10,10][90,90]"),
            ],
            b"",
        ),
        ([_node(text="Choose quality")], b""),
    ])

    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: next(dumps))
    monkeypatch.setattr(walkthrough, "tap_node", lambda n: tapped.append(n.get("text")))

    walkthrough.retap_until({"text": "Quality"}, {"text": "Choose quality"}, tries=1, wait=5)

    assert "Wait" in tapped
    assert any("isn't responding" in step and ok for step, ok, _ in walkthrough.results)


def test_retap_until_supports_expect_gone(monkeypatch):
    tapped = []
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])

    def fake_sleep(seconds):
        now[0] += seconds

    monkeypatch.setattr(walkthrough.time, "sleep", fake_sleep)
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "tap_node", lambda n: tapped.append(n.get("text")))

    # Grid stays open until after one retry tap, then closes.
    retapped = [False]

    def fake_dump():
        if retapped[0]:
            return ([_node(text="Test page for the Chaya media sheet.")], b"")
        return (
            [
                _node(desc="More tab actions"),
                _node(text="Launch Event 2026"),
            ],
            b"",
        )

    def fake_tap(node):
        tapped.append(node.get("text"))
        retapped[0] = True

    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)
    monkeypatch.setattr(walkthrough, "tap_node", fake_tap)

    walkthrough.retap_until(
        {"text_contains": "Launch Event"},
        expect_gone={"desc_contains": "More tab actions"},
        tries=2,
        wait=2,
    )

    assert tapped == ["Launch Event 2026"]


# --------------------------------------------------------------------------- #
# scenario_tabs(): non-vacuous tab-grid dismissal and page content check
# --------------------------------------------------------------------------- #


def _run_scenario_tabs_with_post_tap_screen(monkeypatch, post_tap_nodes):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + max(s, 1.0)))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "launch_fresh", lambda: True)
    monkeypatch.setattr(walkthrough, "open_url", lambda _url: True)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(walkthrough, "sh", lambda _cmd, **kw: "")
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: "")

    stage = ["initial_page"]

    def fake_tap_node(node):
        text = node.get("text") or ""
        desc = node.get("content-desc") or ""
        if "Tabs (1)" in desc:
            stage[0] = "grid_one"
        elif "New tab" in desc:
            stage[0] = "new_tab"
        elif text == "Browse":
            stage[0] = "browse_restored"
        elif "Tabs (2)" in desc:
            stage[0] = "grid_two"
        elif "Launch Event" in text:
            stage[0] = "after_tap_first_tab"

    def fake_ui_dump():
        if stage[0] == "initial_page":
            return ([_node(text="Launch Event 2026"), _node(desc="Tabs (1)")], b"")
        if stage[0] == "grid_one":
            return ([_node(desc="More tab actions"), _node(desc="New tab")], b"")
        if stage[0] == "new_tab":
            return ([_node(cls="android.widget.EditText"), _node(desc="Tabs (2)"), _node(text="Browse")], b"")
        if stage[0] == "browse_restored":
            return ([_node(desc="Tabs (2)")], b"")
        if stage[0] == "grid_two":
            return (
                [
                    _node(desc="More tab actions"),
                    _node(text="Launch Event 2026"),
                    _node(text="poster.jpg"),
                ],
                b"",
            )
        return (post_tap_nodes, b"")

    monkeypatch.setattr(walkthrough, "tap_node", fake_tap_node)
    monkeypatch.setattr(walkthrough, "ui_dump", fake_ui_dump)

    walkthrough.scenario_tabs()


def test_scenario_tabs_fails_if_tab_grid_stays_open_after_tap(monkeypatch):
    # Tab grid stays open: "More tab actions" and the card title "Launch Event 2026" are still visible.
    stuck_grid = [
        _node(desc="More tab actions"),
        _node(text="Launch Event 2026"),
        _node(text="poster.jpg"),
    ]
    _run_scenario_tabs_with_post_tap_screen(monkeypatch, stuck_grid)

    assert any(not ok for _, ok, _ in walkthrough.results), (
        "scenario_tabs() must fail when the tab grid stays open after tapping Launch Event"
    )


def test_scenario_tabs_passes_when_grid_closes_and_page_content_loads(monkeypatch):
    restored_page = [
        _node(text="Launch Event 2026"),
        _node(text="Test page for the Chaya media sheet."),
    ]
    _run_scenario_tabs_with_post_tap_screen(monkeypatch, restored_page)

    assert walkthrough.results
    assert all(ok for _, ok, _ in walkthrough.results), f"Unexpected failures: {walkthrough.results}"


# --------------------------------------------------------------------------- #
# open_url(): non-vacuous address bar verification
# --------------------------------------------------------------------------- #


def test_open_url_records_failure_when_address_bar_is_absent(monkeypatch):
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([_node(text="Home")], b""))
    monkeypatch.setattr(walkthrough, "tap_fraction", lambda _x, _y: None)
    monkeypatch.setattr(walkthrough, "type_text", lambda _v: (_ for _ in ()).throw(AssertionError("should not type")))
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: "")
    monkeypatch.setattr(walkthrough, "check_keyboard_closed", lambda: None)

    walkthrough.open_url("http://10.0.2.2:8000/index.html")

    assert any(not ok and "opened http://10.0.2.2:8000/index.html" in step for step, ok, _ in walkthrough.results)


def test_open_url_records_success_when_address_bar_is_present_and_focused(monkeypatch):
    typed = []
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(
        walkthrough,
        "ui_dump",
        lambda: ([_node(cls="android.widget.EditText", focused="true")], b""),
    )
    monkeypatch.setattr(walkthrough, "tap_node", lambda _n: None)
    monkeypatch.setattr(walkthrough, "type_text", lambda v: typed.append(v))
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: "")
    monkeypatch.setattr(walkthrough, "check_keyboard_closed", lambda: None)

    walkthrough.open_url("http://10.0.2.2:8000/index.html")

    assert typed == ["http://10.0.2.2:8000/index.html"]
    assert ("opened http://10.0.2.2:8000/index.html", True, "") in walkthrough.results


def test_open_url_records_failure_when_address_bar_never_focuses(monkeypatch):
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(
        walkthrough,
        "ui_dump",
        lambda: ([_node(cls="android.widget.EditText", focused="false")], b""),
    )
    monkeypatch.setattr(walkthrough, "tap_node", lambda _n: None)
    monkeypatch.setattr(walkthrough, "keyboard_shown", lambda: (False, ""))
    monkeypatch.setattr(walkthrough, "type_text", lambda _v: (_ for _ in ()).throw(AssertionError("should not type")))

    assert walkthrough.open_url("http://10.0.2.2:8000/index.html") is False
    assert any(not ok and "opened http://10.0.2.2:8000/index.html" in step for step, ok, _ in walkthrough.results)


def test_walkthrough_uses_standard_library_only():
    import ast

    tree = ast.parse(WALKTHROUGH_PATH.read_text(encoding="utf-8"))
    imported = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            imported.update(alias.name.split(".")[0] for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.module:
            imported.add(node.module.split(".")[0])
    assert imported <= sys.stdlib_module_names, f"Non-stdlib imports: {imported - sys.stdlib_module_names}"


# --------------------------------------------------------------------------- #
# scenario_engine(): local fixture URL, zero external hosts
# --------------------------------------------------------------------------- #


def test_scenario_engine_shares_local_fixture_url_and_no_pinterest(monkeypatch):
    source = WALKTHROUGH_PATH.read_text(encoding="utf-8")
    assert "pinterest.com" not in source.lower()

    adb_calls = []
    monkeypatch.setattr(walkthrough, "launch_fresh", lambda: True)
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: adb_calls.append(args) or "")
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([_node(text="Save 720p")], b""))

    walkthrough.scenario_engine()

    send_calls = [args for args in adb_calls if "android.intent.action.SEND" in args]
    assert len(send_calls) == 1
    shared_url = send_calls[0][-1]
    assert shared_url.startswith(walkthrough.HOST_URL + "/media/")
    assert any(ok and step.startswith("engine:") for step, ok, _ in walkthrough.results)


# --------------------------------------------------------------------------- #
# Empty ui_dump() handling in wait_for_gone(), _transition_done(), retap_until()
# --------------------------------------------------------------------------- #


def test_wait_for_gone_ignores_empty_ui_dump_and_waits_for_real_absence(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    dumps = iter([
        ([], b""),
        ([_node(desc="More tab actions")], b""),
        ([_node(text="Launch Event 2026")], b""),
    ])
    calls = 0

    def fake_dump():
        nonlocal calls
        calls += 1
        return next(dumps)

    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    nodes, gone = walkthrough.wait_for_gone("tab grid closes", timeout=20, desc_contains="More tab actions")

    assert gone is True
    assert calls == 3, "wait_for_gone() must not pass on an initial empty ui_dump()"
    assert nodes == [_node(text="Launch Event 2026")]
    assert ("tab grid closes", True, "") in walkthrough.results


def test_wait_for_gone_times_out_when_ui_dump_stays_empty(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([], b""))

    nodes, gone = walkthrough.wait_for_gone("tab grid closes", timeout=4, desc_contains="More tab actions")

    assert gone is False
    assert nodes == []
    assert any(
        step == "tab grid closes" and not ok and "empty" in detail.lower()
        for step, ok, detail in walkthrough.results
    )


def test_transition_done_returns_false_on_empty_nodes():
    assert walkthrough._transition_done([], expect_gone={"text": "Choose quality"}) is False
    assert walkthrough._transition_done([], expect={"text": "Choose quality"}) is False


def test_retap_until_expect_gone_ignores_empty_dumps_and_still_retaps(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    tapped = []
    # Try 1: polling loop gets empty dump, post-deadline check gets empty dump -> must NOT abort early.
    # Try 2: polling loop gets still-open sheet, post-deadline check gets still-open sheet -> retaps!
    dumps = iter([
        ([], b""),  # try 1 poll
        ([], b""),  # try 1 post-deadline check
        ([_node(text="Choose quality"), _node(text="Save 184p")], b""),  # try 2 poll
        ([_node(text="Choose quality"), _node(text="Save 184p")], b""),  # try 2 post-deadline check
    ])

    monkeypatch.setattr(walkthrough, "ui_dump", lambda: next(dumps))
    monkeypatch.setattr(walkthrough, "tap_node", lambda n: tapped.append(n.get("text")))

    walkthrough.retap_until(
        {"text_prefix": "Save 184p"},
        expect_gone={"text": "Choose quality"},
        tries=2,
        wait=1,
    )

    assert tapped == ["Save 184p"]


# --------------------------------------------------------------------------- #
# monitor_download(): ANR dismissal, fail-fast on "Failed", empty-dump safety
# --------------------------------------------------------------------------- #


def test_monitor_download_dismisses_anr_dialog(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])

    tapped = []
    dumps = iter([
        (
            [
                _node(text="Chaya isn't responding"),
                _node(text="Wait", bounds="[10,10][90,90]"),
            ],
            b"",
        ),
        ([_node(text="10.0.2.2 · 184p · 1.4 MB", desc="Saved · 10.0.2.2 · 184p · 1.4 MB")], b""),
    ])

    monkeypatch.setattr(walkthrough, "ui_dump", lambda: next(dumps))
    monkeypatch.setattr(walkthrough, "tap_node", lambda n: tapped.append(n.get("text")))

    walkthrough.monitor_download("hls", 120)

    assert "Wait" in tapped
    assert any("isn't responding" in step and ok for step, ok, _ in walkthrough.results)
    assert any(step == "hls: download finishes" and ok for step, ok, _ in walkthrough.results)


def test_monitor_download_aborts_immediately_on_failed(monkeypatch):
    now = [0.0]
    sleeps = []
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: (sleeps.append(s), now.__setitem__(0, now[0] + s)))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])

    dumps_called = 0

    def fake_dump():
        nonlocal dumps_called
        dumps_called += 1
        return ([_node(text="Launch Event 2026"), _node(text="Failed · Network error")], b"")

    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    walkthrough.monitor_download("hls", 300)

    assert dumps_called == 1, "monitor_download() must break immediately when 'Failed' appears"
    assert sleeps == [], "monitor_download() must not keep sleeping after 'Failed' appears"
    assert any(
        step == "hls: download finishes" and not ok and "failed" in detail.lower()
        for step, ok, detail in walkthrough.results
    )


def test_monitor_download_ignores_transient_empty_ui_dumps(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])

    dumps = iter([
        ([], b""),
        ([], b""),
        ([_node(text="10.0.2.2 · 184p · 1.4 MB", desc="Saved · 10.0.2.2 · 184p · 1.4 MB")], b""),
    ])
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: next(dumps))

    walkthrough.monitor_download("hls", 120)

    assert any(step == "hls: download finishes" and ok for step, ok, _ in walkthrough.results)


# --------------------------------------------------------------------------- #
# scenario_history(): address bar focus verification before typing
# --------------------------------------------------------------------------- #


def _stub_scenario_history_until_address_bar(monkeypatch, *, focus_dumps, keyboard_states):
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "launch_fresh", lambda: True)
    monkeypatch.setattr(walkthrough, "open_url", lambda _url: True)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: "")
    monkeypatch.setattr(walkthrough, "tap_when", lambda *args, **kw: True)

    edit_field = _node(cls="android.widget.EditText", focused="false", bounds="[0,0][500,100]")

    def fake_wait_for(label, timeout=40, **criteria):
        if label == "history: back on the start screen":
            walkthrough.record(label, True)
            return [edit_field], edit_field
        if label == "history: typing suggests the bookmark":
            bookmark = _node(desc="Bookmark Launch Event 2026")
            walkthrough.record(label, True)
            return [bookmark], bookmark
        walkthrough.record(label, True)
        return [_node(text="ok")], _node(text="ok")

    tapped = []
    typed = []
    dumps_iter = iter(focus_dumps)
    kb_iter = iter(keyboard_states)

    monkeypatch.setattr(walkthrough, "wait_for", fake_wait_for)
    monkeypatch.setattr(walkthrough, "press_back", lambda label, timeout=20, **criteria: fake_wait_for(label, timeout, **criteria)[1])
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: next(dumps_iter))
    monkeypatch.setattr(walkthrough, "keyboard_shown", lambda: next(kb_iter))
    monkeypatch.setattr(walkthrough, "tap_node", lambda n: tapped.append(n))
    monkeypatch.setattr(walkthrough, "type_text", lambda v: typed.append(v))

    return tapped, typed


def test_scenario_history_retries_dropped_address_bar_tap_before_typing(monkeypatch):
    tapped, typed = _stub_scenario_history_until_address_bar(
        monkeypatch,
        focus_dumps=[
            ([_node(cls="android.widget.EditText", focused="false")], b""),
            ([_node(cls="android.widget.EditText", focused="true")], b""),
        ],
        keyboard_states=[(False, "")],
    )

    walkthrough.scenario_history()

    assert len(tapped) == 2, "scenario_history() must retry tapping the address bar once when first tap drops"
    assert typed == ["Launch"]
    assert any(step == "history: typing suggests the bookmark" and ok for step, ok, _ in walkthrough.results)


def test_scenario_history_records_focus_failure_and_skips_typing_when_unfocused(monkeypatch):
    tapped, typed = _stub_scenario_history_until_address_bar(
        monkeypatch,
        focus_dumps=[
            ([_node(cls="android.widget.EditText", focused="false")], b""),
            ([_node(cls="android.widget.EditText", focused="false")], b""),
        ],
        keyboard_states=[(False, ""), (False, "")],
    )

    walkthrough.scenario_history()

    assert len(tapped) == 2
    assert typed == [], "scenario_history() must not type 'Launch' into an unfocused address bar"
    assert any(
        not ok and "not focused" in detail.lower()
        for _step, ok, detail in walkthrough.results
    )


def test_saved_size_is_read_past_the_address_it_came_from(monkeypatch):
    monkeypatch.setattr(walkthrough, "READS_FILES", False)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([_node(desc="Saved · 10.0.2.2 · 184p · 1.5 MB")], b""))

    assert walkthrough.saved_kb() == 1536


def test_launch_fresh_waits_out_androids_kill_of_the_cleared_task(monkeypatch):
    """Android kills the processes of a task `pm clear` took away a second later, a Chaya just started among them."""
    clock = SimpleNamespace(now=0.0, cleared=None, started=None)

    def sleep(seconds):
        clock.now += seconds

    def sh(command, **_kw):
        if command.startswith("pm clear"):
            clock.cleared = clock.now
        return ""

    def adb(*args, **_kw):
        if args[:3] == ("shell", "am", "start"):
            clock.started = clock.now
        return ""

    monkeypatch.setattr(walkthrough.time, "sleep", sleep)
    monkeypatch.setattr(walkthrough, "sh", sh)
    monkeypatch.setattr(walkthrough, "adb", adb)
    monkeypatch.setattr(walkthrough, "wait_for", lambda *_a, **_kw: ([], None))

    walkthrough.launch_fresh()

    assert clock.started - clock.cleared > 2


# --------------------------------------------------------------------------- #
# monitor_download(): multi-download saved count & required titles
# --------------------------------------------------------------------------- #


def test_monitor_download_counts_duplicate_saved_nodes_and_required_titles(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])

    # Both files have identical size text ("10.0.2.2 · 14 KB" / "Saved · 10.0.2.2 · 14 KB"),
    # which visible_texts() would deduplicate to a single entry.
    dumps = iter([
        (
            [
                _node(text="Site talk"),
                _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
                _node(text="Made here"),
                _node(text="Waiting to start"),
            ],
            b"",
        ),
        (
            [
                _node(text="Site talk"),
                _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
                _node(text="Made here"),
                _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
            ],
            b"",
        ),
    ])
    calls = 0

    def fake_dump():
        nonlocal calls
        calls += 1
        return next(dumps)

    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    done = walkthrough.monitor_download(
        "site downloads",
        90,
        expected_saved=2,
        required_titles=("Site talk", "Made here"),
        poll=5,
    )

    assert done is True
    assert calls == 2
    assert any(step == "site downloads: download finishes" and ok for step, ok, _ in walkthrough.results)


def test_monitor_download_fails_fast_when_second_download_fails_while_first_saved(monkeypatch):
    now = [0.0]
    sleeps = []
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: (sleeps.append(s), now.__setitem__(0, now[0] + s)))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(
        walkthrough,
        "ui_dump",
        lambda: (
            [
                _node(text="Site talk"),
                _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
                _node(text="Made here"),
                _node(text="Failed · Network error"),
            ],
            b"",
        ),
    )

    done = walkthrough.monitor_download(
        "site downloads",
        90,
        expected_saved=2,
        required_titles=("Site talk", "Made here"),
        poll=5,
    )

    assert done is False
    assert sleeps == []
    assert any(
        step == "site downloads: download finishes" and not ok and "failed" in detail.lower()
        for step, ok, detail in walkthrough.results
    )


def test_monitor_download_fails_on_timeout_when_only_one_of_two_saves(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(
        walkthrough,
        "ui_dump",
        lambda: (
            [
                _node(text="Site talk"),
                _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
                _node(text="Made here"),
                _node(text="Waiting to start"),
            ],
            b"",
        ),
    )

    done = walkthrough.monitor_download(
        "site downloads",
        10,
        expected_saved=2,
        required_titles=("Site talk", "Made here"),
        poll=5,
    )

    assert done is False
    assert any(step == "site downloads: download finishes" and not ok for step, ok, _ in walkthrough.results)


# --------------------------------------------------------------------------- #
# scenario_site_downloads(): completion states, disk check, no blind sleeps
# --------------------------------------------------------------------------- #


def _run_scenario_site_downloads(monkeypatch, *, library_nodes, reads_files=False, ls_output="", saved_size=28):
    now = [0.0]
    sleeps = []
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: (sleeps.append(s), now.__setitem__(0, now[0] + max(s, 1.0))))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "launch_fresh", lambda: True)
    monkeypatch.setattr(walkthrough, "open_url", lambda _url: True)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(walkthrough, "cache_kb", lambda: 0)
    monkeypatch.setattr(walkthrough, "READS_FILES", reads_files)
    monkeypatch.setattr(walkthrough, "saved_kb", lambda: saved_size)
    monkeypatch.setattr(walkthrough, "sh", lambda cmd, **kw: ls_output if "ls -la" in cmd else "")
    monkeypatch.setattr(walkthrough, "tap_when", lambda *args, **kw: True)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: (library_nodes, b""))

    walkthrough.scenario_site_downloads()
    return sleeps


def test_scenario_site_downloads_fails_when_item_shows_failed_even_if_both_titles_visible(monkeypatch):
    library_nodes = [
        _node(text="Site talk"),
        _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
        _node(text="Made here"),
        _node(text="Failed · Couldn't save file"),
    ]
    _run_scenario_site_downloads(monkeypatch, library_nodes=library_nodes, reads_files=False)

    assert any(
        step == "site downloads: download finishes" and not ok and "failed" in detail.lower()
        for step, ok, detail in walkthrough.results
    )


def test_scenario_site_downloads_fails_when_items_stall_without_saved(monkeypatch):
    library_nodes = [
        _node(text="Site talk"),
        _node(text="Waiting to start"),
        _node(text="Made here"),
        _node(text="Waiting to start"),
    ]
    _run_scenario_site_downloads(monkeypatch, library_nodes=library_nodes, reads_files=False)

    assert any(
        step == "site downloads: download finishes" and not ok
        for step, ok, _ in walkthrough.results
    )


def test_scenario_site_downloads_passes_without_blind_sleeps_and_verifies_disk_files(monkeypatch):
    library_nodes = [
        _node(text="Site talk"),
        _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
        _node(text="Made here"),
        _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
    ]
    ls_output = "-rw------- 1 u0_a1 u0_a1 14336 Site talk.mp4\n-rw------- 1 u0_a1 u0_a1 14336 Made here.mp4\n"
    sleeps = _run_scenario_site_downloads(
        monkeypatch,
        library_nodes=library_nodes,
        reads_files=True,
        ls_output=ls_output,
        saved_size=28,
    )

    assert sleeps == [], f"scenario_site_downloads() must not use blind sleeps, saw: {sleeps}"
    assert walkthrough.results
    assert all(ok for _, ok, _ in walkthrough.results), f"Unexpected failures: {walkthrough.results}"
    assert any(step == "site downloads: saved files are on disk" and ok for step, ok, _ in walkthrough.results)


def test_scenario_site_downloads_fails_when_disk_files_missing(monkeypatch):
    library_nodes = [
        _node(text="Site talk"),
        _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
        _node(text="Made here"),
        _node(text="10.0.2.2 · 14 KB", desc="Saved · 10.0.2.2 · 14 KB"),
    ]
    _run_scenario_site_downloads(
        monkeypatch,
        library_nodes=library_nodes,
        reads_files=True,
        ls_output="-rw------- 1 u0_a1 u0_a1 14336 Site talk.mp4\n",
        saved_size=14,
    )

    assert any(step == "site downloads: saved files are on disk" and not ok for step, ok, _ in walkthrough.results)


# --------------------------------------------------------------------------- #
# tap_when() / retap_until(): unmet expect and expect_gone record failures
# --------------------------------------------------------------------------- #


def test_tap_when_records_failure_when_expect_never_appears(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "tap_node", lambda _n: None)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([_node(text="Download the talk")], b""))

    ok = walkthrough.tap_when(
        "site downloads: the site's Download button",
        timeout=5,
        expect={"text_contains": "Downloading Site talk"},
        text_contains="Download the talk",
    )

    assert ok is False
    assert any(not passed and "Download button" in step for step, passed, _ in walkthrough.results)


def test_tap_when_records_failure_when_expect_gone_never_disappears(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "tap_node", lambda _n: None)
    monkeypatch.setattr(
        walkthrough,
        "ui_dump",
        lambda: ([_node(text="Choose quality"), _node(text="Save 184p")], b""),
    )

    ok = walkthrough.tap_when(
        "hls: start the download",
        timeout=5,
        expect_gone={"text": "Choose quality"},
        text_prefix="Save 184p",
    )

    assert ok is False
    assert any(not passed and "start the download" in step for step, passed, _ in walkthrough.results)


def test_tap_when_records_failure_when_source_node_vanishes_without_expect(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "tap_node", lambda _n: None)

    tapped = [False]

    def fake_tap(_node):
        tapped[0] = True

    def fake_dump():
        if not tapped[0]:
            return ([_node(text="Make my copy")], b"")
        return ([_node(text="Something else")], b"")

    monkeypatch.setattr(walkthrough, "tap_node", fake_tap)
    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    ok = walkthrough.tap_when(
        "site downloads: a file the page makes",
        timeout=5,
        expect={"text_contains": "Made here.mp4"},
        text_contains="Make my copy",
    )

    assert ok is False
    assert any(not passed and "a file the page makes" in step for step, passed, _ in walkthrough.results)


def test_tap_when_succeeds_when_expect_appears_on_retry(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    tap_count = [0]

    def fake_tap(_node):
        tap_count[0] += 1

    def fake_dump():
        if tap_count[0] >= 2:
            return ([_node(text="Downloading Site talk.mp4")], b"")
        return ([_node(text="Download the talk")], b"")

    monkeypatch.setattr(walkthrough, "tap_node", fake_tap)
    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    ok = walkthrough.tap_when(
        "site downloads: the site's Download button",
        timeout=5,
        expect={"text_contains": "Downloading Site talk"},
        text_contains="Download the talk",
    )

    assert ok is True
    assert tap_count[0] == 2
    assert all(passed for _, passed, _ in walkthrough.results)


# --------------------------------------------------------------------------- #
# press_back(): state-based retries, no retry on wrong screen, ANR & AppDied
# --------------------------------------------------------------------------- #


def test_press_back_retries_dropped_key_when_screen_unchanged_and_succeeds(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    back_presses = [0]

    def fake_adb(*args, **kw):
        if args == ("shell", "input", "keyevent", "4"):
            back_presses[0] += 1
        return ""

    def fake_dump():
        if back_presses[0] >= 2:
            return ([_node(text="The second page")], b"")
        return ([_node(text="The third page")], b"")

    monkeypatch.setattr(walkthrough, "adb", fake_adb)
    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    node = walkthrough.press_back("back: third to second", timeout=30, text_contains="The second page")

    assert node is not None
    assert back_presses[0] == 2, "press_back() must resend keyevent 4 once when screen stays unchanged"
    assert ("back: third to second", True, "") in walkthrough.results


def test_press_back_does_not_retry_when_screen_changes_to_wrong_destination(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    back_presses = [0]

    def fake_adb(*args, **kw):
        if args == ("shell", "input", "keyevent", "4"):
            back_presses[0] += 1
        return ""

    def fake_dump():
        if back_presses[0] == 0:
            return ([_node(text="The third page")], b"")
        # Back was received, but navigated to the wrong screen (Home) instead of the second page.
        return ([_node(text="Browse"), _node(text="Library")], b"")

    monkeypatch.setattr(walkthrough, "adb", fake_adb)
    monkeypatch.setattr(walkthrough, "ui_dump", fake_dump)

    node = walkthrough.press_back("back: third to second", timeout=20, text_contains="The second page")

    assert node is None
    assert back_presses[0] == 1, "press_back() must not resend Back when the screen already changed"
    assert any(step == "back: third to second" and not ok for step, ok, _ in walkthrough.results)


def test_press_back_records_failure_when_timeout_expires_with_screen_unchanged(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    back_presses = [0]

    def fake_adb(*args, **kw):
        if args == ("shell", "input", "keyevent", "4"):
            back_presses[0] += 1
        return ""

    monkeypatch.setattr(walkthrough, "adb", fake_adb)
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: ([_node(text="The third page")], b""))

    node = walkthrough.press_back("back: third to second", timeout=20, text_contains="The second page")

    assert node is None
    assert back_presses[0] == 3, "press_back() should send initial Back plus tries=2 retries before timing out"
    assert any(step == "back: third to second" and not ok for step, ok, _ in walkthrough.results)


def test_press_back_dismisses_anr_and_propagates_app_died(monkeypatch):
    now = [0.0]
    monkeypatch.setattr(walkthrough.time, "time", lambda: now[0])
    monkeypatch.setattr(walkthrough.time, "sleep", lambda s: now.__setitem__(0, now[0] + s))
    monkeypatch.setattr(walkthrough, "adb", lambda *args, **kw: "")

    tapped = []
    monkeypatch.setattr(walkthrough, "tap_node", lambda n: tapped.append(n.get("text")))
    monkeypatch.setattr(walkthrough, "require_app", lambda: None)

    dumps = iter([
        ([_node(text="History")], b""),
        ([_node(text="Chaya isn't responding"), _node(text="Wait")], b""),
        ([_node(cls="android.widget.EditText")], b""),
    ])
    monkeypatch.setattr(walkthrough, "ui_dump", lambda: next(dumps))

    node = walkthrough.press_back("history: back on the start screen", timeout=20, cls="android.widget.EditText")

    assert node is not None
    assert "Wait" in tapped
    assert any("isn't responding" in step and ok for step, ok, _ in walkthrough.results)

    # Also verify AppDied propagates immediately.
    monkeypatch.setattr(
        walkthrough,
        "require_app",
        lambda: (_ for _ in ()).throw(walkthrough.AppDied("com.chaya.app is not running")),
    )
    with pytest.raises(walkthrough.AppDied):
        walkthrough.press_back("history: back on the start screen", timeout=20, cls="android.widget.EditText")


def test_scenario_history_uses_press_back_to_return_to_start_screen(monkeypatch):
    press_back_calls = []

    monkeypatch.setattr(walkthrough, "require_app", lambda: None)
    monkeypatch.setattr(walkthrough, "launch_fresh", lambda: True)
    monkeypatch.setattr(walkthrough, "open_url", lambda _url: True)
    monkeypatch.setattr(walkthrough, "snapshot", lambda _name: [])
    monkeypatch.setattr(walkthrough, "tap_when", lambda *args, **kw: True)
    monkeypatch.setattr(walkthrough, "wait_for", lambda label, timeout=40, **kw: ([_node(text="ok")], _node(text="ok")))
    monkeypatch.setattr(walkthrough, "focus_address_bar", lambda *args, **kw: False)
    monkeypatch.setattr(
        walkthrough,
        "adb",
        lambda *args, **kw: (_ for _ in ()).throw(AssertionError(f"unexpected raw adb call: {args}")),
    )

    def fake_press_back(label, timeout=20, **criteria):
        press_back_calls.append((label, criteria))
        return _node(cls="android.widget.EditText")

    monkeypatch.setattr(walkthrough, "press_back", fake_press_back)

    walkthrough.scenario_history()

    assert press_back_calls == [("history: back on the start screen", {"cls": "android.widget.EditText"})]


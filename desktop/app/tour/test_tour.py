"""Unit tests for the Windows UI tour wait helpers in `tour.py`."""
import json
import re

import pytest

import tour


class FakeClock:
    """Controllable monotonic and wall clocks with zero real sleeps."""

    def __init__(self, monotonic=100.0, wall=1_700_000_000.0):
        self.monotonic_now = monotonic
        self.wall_now = wall
        self.sleeps = []

    def monotonic(self):
        return self.monotonic_now

    def time(self):
        return self.wall_now

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.monotonic_now += seconds
        self.wall_now += seconds


@pytest.fixture
def fake_clock(monkeypatch):
    clock = FakeClock()
    monkeypatch.setattr(tour.time, 'monotonic', clock.monotonic)
    monkeypatch.setattr(tour.time, 'time', clock.time)
    monkeypatch.setattr(tour.time, 'sleep', clock.sleep)
    monkeypatch.setattr(tour, 'screenshot', lambda path: None)
    return clock


class FakeDownloadWindow:
    """Fake tour window simulating `#result` choices and `#download-list` rows."""

    def __init__(self, seeded_rows, new_row=None, appear_after_polls=2, remove_after_polls=3,
                 choices=2, button_after_cancel='idle'):
        self.rows = [dict(r) for r in seeded_rows]
        self.new_row = dict(new_row) if new_row is not None else None
        self.appear_after_polls = appear_after_polls
        self.remove_after_polls = remove_after_polls
        self.choices = choices
        self.button_state = 'idle'
        self.button_after_cancel = button_after_cancel
        self.save_clicked = False
        self.row_list_polls_after_save = 0
        self.cancel_clicked_ids = []
        self.cancel_polls = {}
        self.clicked_selectors = []

    def run(self, script):
        if "document.querySelectorAll('#result .choice').length" in script:
            return self.choices

        if "document.querySelectorAll('#download-list .row').length" in script:
            return len(self.rows)

        if "document.querySelectorAll('#download-list .row')].map(r => r.dataset.id)" in script:
            if self.save_clicked and self.new_row is not None:
                self.row_list_polls_after_save += 1
                if self.row_list_polls_after_save >= self.appear_after_polls:
                    if not any(r['id'] == self.new_row['id'] for r in self.rows):
                        self.rows.append(dict(self.new_row))
            return [r['id'] for r in self.rows]

        click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
        if click_match:
            selector = json.loads(click_match.group(1))
            index = int(click_match.group(2))
            self.clicked_selectors.append((selector, index))
            if selector == '#result .card__save .dl:not([hidden])':
                self.save_clicked = True
                self.button_state = 'downloading'
                return True
            if selector == '#result .choice':
                return index < self.choices
            close_match = re.fullmatch(r'#download-list \.row\[data-id="([^"]+)"\] \.row__close', selector)
            if close_match:
                row_id = close_match.group(1)
                self.cancel_clicked_ids.append(row_id)
                self.cancel_polls[row_id] = 0
                return True
            if selector == '#download-list .row .row__close':
                if not self.rows:
                    return False
                row_id = self.rows[0]['id']
                self.cancel_clicked_ids.append(row_id)
                self.cancel_polls[row_id] = 0
                return True
            return False

        text_match = re.search(r"document\.querySelector\('#download-list \.row\[data-id=\"([^\"]+)\"\]'\)\?\.innerText", script)
        if text_match:
            row = self._find_row(text_match.group(1))
            return row['text'] if row else ''

        state_match = re.search(r"document\.querySelector\('#download-list \.row\[data-id=\"([^\"]+)\"\]'\)\?\.dataset\.state", script)
        if state_match:
            row = self._find_row(state_match.group(1))
            return row['state'] if row else None

        gone_match = re.search(r"return !document\.querySelector\('#download-list \.row\[data-id=\"([^\"]+)\"\]'\)", script)
        if gone_match:
            row_id = gone_match.group(1)
            if row_id in self.cancel_polls:
                self.cancel_polls[row_id] += 1
                if self.cancel_polls[row_id] >= self.remove_after_polls:
                    self.rows = [r for r in self.rows if r['id'] != row_id]
                    self.button_state = self.button_after_cancel
            return self._find_row(row_id) is None

        if "document.querySelector('#download-list .row')?.innerText" in script:
            return self.rows[0]['text'] if self.rows else ''

        if "document.querySelector('#download-list .row')?.dataset.state" in script:
            return self.rows[0]['state'] if self.rows else None

        if "document.querySelector('#result .card__save .dl:not([hidden])')?.dataset.state" in script:
            return self.button_state

        raise AssertionError(f'Unexpected script in FakeDownloadWindow: {script}')

    def _find_row(self, row_id):
        return next((r for r in self.rows if r['id'] == row_id), None)


class FakeReloadWindow:
    """Fake tour window simulating `performance.timeOrigin` across button reload and F5."""

    def __init__(self, origins, browsing=True):
        self.origins = list(origins)
        self.browsing = browsing
        self.actions = []

    def run(self, script):
        click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
        if click_match:
            selector = json.loads(click_match.group(1))
            self.actions.append(('click', selector))
            return True
        if "document.body.classList.contains('browsing')" in script:
            return self.browsing
        raise AssertionError(f'Unexpected script in FakeReloadWindow: {script}')

    def run_in_page(self, script):
        assert script == 'return performance.timeOrigin'
        if len(self.origins) > 1:
            return self.origins.pop(0)
        return self.origins[0] if self.origins else None

    def press(self, key, code):
        self.actions.append(('press', key, code))


def test_wait_ignores_forward_wall_clock_jump(fake_clock, tmp_path):
    t = tour.Tour(window=None, out=tmp_path)
    calls = 0

    def condition():
        nonlocal calls
        calls += 1
        if calls == 1:
            # Wall clock jumps 1 hour forward, while monotonic clock only moves via sleep().
            fake_clock.wall_now += 3600.0
            return False
        return calls >= 3

    assert t.wait(condition, seconds=5.0, every=1.0) is True
    assert calls == 3


def test_wait_ignores_backward_wall_clock_jump(fake_clock, tmp_path):
    t = tour.Tour(window=None, out=tmp_path)
    calls = 0

    def condition():
        nonlocal calls
        calls += 1
        assert calls <= 20, 'wait did not enforce monotonic deadline'
        # Wall clock jumps backward on every poll; monotonic deadline must still stop the loop.
        fake_clock.wall_now -= 3600.0
        return False

    assert t.wait(condition, seconds=2.0, every=0.5) is False
    assert calls == 4
    assert fake_clock.sleeps == [0.5, 0.5, 0.5, 0.5]


def test_seed_saved_video_uses_wall_clock_unix_timestamps(fake_clock, tmp_path, monkeypatch):
    fake_clock.wall_now = 1_700_000_500.0
    fake_clock.monotonic_now = 42.0
    monkeypatch.setattr(tour.Path, 'home', classmethod(lambda cls: tmp_path))
    monkeypatch.setattr(tour, 'data_folder', lambda: tmp_path / 'data')
    (tmp_path / 'data').mkdir()

    video_id = tour.seed_saved_video(tour.CLIP, [])

    stored = json.loads((tmp_path / 'data' / 'downloads.json').read_text(encoding='utf-8'))
    assert video_id == 1
    assert stored[0]['added'] == 1_700_000_440
    assert stored[0]['ended'] == 1_700_000_440


def test_download_and_cancel_waits_for_new_row_and_cancels_only_new_id(fake_clock, tmp_path):
    seeded = [
        {'id': '1', 'text': 'Seeded clip', 'state': 'completed'},
        {'id': '2', 'text': 'Seeded speech', 'state': 'downloading'},
    ]
    new_row = {'id': '3', 'text': 'Me at the zoo 144p', 'state': 'downloading'}
    window = FakeDownloadWindow(seeded, new_row=new_row, appear_after_polls=3, remove_after_polls=4)
    t = tour.Tour(window, tmp_path)

    new_id = tour.download_and_cancel(t)

    assert new_id == '3'
    assert window.cancel_clicked_ids == ['3']
    assert [r['id'] for r in window.rows] == ['1', '2']
    assert [s['step'] for s in t.steps] == ['downloading', 'cancelled']
    assert t.steps[0]['row'] == 'Me at the zoo 144p'
    assert t.steps[1]['button'] == 'idle'
    # Verify no blind 3s or 7.5s sleeps were used.
    assert 3 not in fake_clock.sleeps
    assert 7.5 not in fake_clock.sleeps


def test_download_and_cancel_never_clicks_seeded_row_when_new_row_never_appears(fake_clock, tmp_path):
    seeded = [
        {'id': '1', 'text': 'Seeded clip', 'state': 'completed'},
        {'id': '2', 'text': 'Seeded speech', 'state': 'downloading'},
    ]
    window = FakeDownloadWindow(seeded, new_row=None)
    t = tour.Tour(window, tmp_path)

    new_id = tour.download_and_cancel(t)

    assert new_id is None
    assert window.cancel_clicked_ids == []
    assert [r['id'] for r in window.rows] == ['1', '2']
    assert [s['step'] for s in t.steps] == ['downloading']
    assert t.steps[0]['row'] == ''


def test_download_and_cancel_skips_cancel_when_new_row_already_completed(fake_clock, tmp_path):
    seeded = [{'id': '1', 'text': 'Seeded clip', 'state': 'completed'}]
    new_row = {'id': '2', 'text': 'Tiny clip', 'state': 'completed'}
    window = FakeDownloadWindow(seeded, new_row=new_row, appear_after_polls=1)
    t = tour.Tour(window, tmp_path)

    new_id = tour.download_and_cancel(t)

    assert new_id == '2'
    assert window.cancel_clicked_ids == []
    assert [s['step'] for s in t.steps] == ['downloading']
    assert t.steps[0]['row'] == 'Tiny clip'


def test_reload_page_reports_f5_false_when_button_times_out_and_origin_unchanged(fake_clock, tmp_path):
    window = FakeReloadWindow(origins=[1000.0])
    t = tour.Tour(window, tmp_path)

    step = tour.reload_page(t)

    assert step == {'step': 'reload', 'button': False, 'f5': False, 'window kept': True}
    assert t.steps == [step]
    assert window.actions == [('click', '#page-reload'), ('press', 'F5', 116)]


def test_reload_page_reports_f5_true_when_button_times_out_and_f5_changes_origin(fake_clock, tmp_path):
    # 1 initial read + 30 polls (15s / 0.5s) returning 1000.0 for button reload, then 2000.0 after F5.
    origins = [1000.0] * 31 + [None, 2000.0]
    window = FakeReloadWindow(origins=origins)
    t = tour.Tour(window, tmp_path)

    step = tour.reload_page(t)

    assert step == {'step': 'reload', 'button': False, 'f5': True, 'window kept': True}
    assert t.steps == [step]


def test_reload_page_reports_both_true_when_button_and_f5_change_origin(fake_clock, tmp_path):
    origins = [1000.0, None, 2000.0, 2000.0, 3000.0]
    window = FakeReloadWindow(origins=origins)
    t = tour.Tour(window, tmp_path)

    step = tour.reload_page(t)

    assert step == {'step': 'reload', 'button': True, 'f5': True, 'window kept': True}


def test_reload_page_returns_falsy_when_initial_origin_is_none(fake_clock, tmp_path):
    # Even if a later poll returns a number, without a valid baseline neither reload can be confirmed.
    window = FakeReloadWindow(origins=[None, 2000.0, 3000.0])
    t = tour.Tour(window, tmp_path)

    step = tour.reload_page(t)

    assert step == {'step': 'reload', 'button': False, 'f5': False, 'window kept': True}
    assert fake_clock.sleeps == []


class FakeMaximizeWindow:
    """Fake tour window simulating maximize and restore class toggles."""

    def __init__(self, restore_after_polls=None):
        self.maximized = False
        self.restore_clicked = False
        self.restore_polls = 0
        self.restore_after_polls = restore_after_polls

    def run(self, script):
        click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
        if click_match:
            selector = json.loads(click_match.group(1))
            if selector == '#caption-max':
                if not self.maximized:
                    self.maximized = True
                else:
                    self.restore_clicked = True
                    if self.restore_after_polls == 0:
                        self.maximized = False
                return True
            return False

        if "document.body.classList.contains('maximized')" in script:
            if self.restore_clicked and self.restore_after_polls is not None:
                self.restore_polls += 1
                if self.restore_polls >= self.restore_after_polls:
                    self.maximized = False
            return self.maximized

        if "document.getElementById('caption-max').getAttribute('aria-label')" in script:
            return 'Restore' if self.maximized else 'Maximize'

        if "document.getElementById('page').getBoundingClientRect().top" in script:
            return 72

        raise AssertionError(f'Unexpected script in FakeMaximizeWindow: {script}')


class FakeAiWindow:
    """Fake tour window simulating Settings › AI model and Credential Manager key removal."""

    def __init__(self, clock, remove_after_polls=None):
        self.clock = clock
        self.remove_after_polls = remove_after_polls
        self.key_saved = False
        self.remove_clicked = False
        self.remove_polls = 0
        self.sleeps_before_remove = None
        self.sleeps_after_remove = None

    def run(self, script):
        click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
        if click_match:
            return True

        if "document.getElementById('ai-service').options.length > 1" in script:
            return True

        if "document.getElementById('ai-key-save').click()" in script:
            self.key_saved = True
            return 1

        if "document.querySelector('#ai-key-note .ai__link')?.click()" in script:
            self.remove_clicked = True
            self.sleeps_before_remove = len(self.clock.sleeps)
            if self.remove_after_polls == 0:
                self.key_saved = False
            return 1

        if "document.getElementById('ai-key-note').innerText" in script:
            if self.remove_clicked:
                self.remove_polls += 1
                if self.remove_after_polls is not None and self.remove_polls >= self.remove_after_polls:
                    self.key_saved = False
            return 'Saved in Windows Credential Manager · Remove' if self.key_saved else ''

        if "document.getElementById('ai-models').options" in script:
            return ['stand-in-model']

        if "document.getElementById('ai-note').textContent" in script:
            return 'Connected'

        if "document.getElementById('settings-ai').scrollIntoView()" in script:
            return 1

        if "document.getElementById('ai-service-picker')?.innerText" in script:
            return 'Custom'

        if "document.getElementById('ai-service-list')?.matches(':popover-open')" in script:
            return True

        if "#ai-service-list .picker__option" in script:
            return ['Custom']

        if "#ai-service-list [aria-selected=\"true\"]" in script:
            return 'Custom'

        if "getComputedStyle(l)" in script:
            return ['rgb(255, 255, 255)', 'rgb(0, 0, 0)']

        if "hidePopover()" in script:
            return 1

        if "dispatchEvent(new Event('change'))" in script:
            if self.remove_clicked and self.sleeps_after_remove is None:
                self.sleeps_after_remove = self.clock.sleeps[self.sleeps_before_remove:]
            return 1

        raise AssertionError(f'Unexpected script in FakeAiWindow: {script}')


class FakeStandInService:
    """No-socket replacement for StandInService in unit tests."""

    instances = []

    def __init__(self):
        self.address = 'http://127.0.0.1:0/v1'
        self.keys = ['Bearer chaya-tour-key-123']
        self.shutdown_called = False
        self.server_close_called = False
        FakeStandInService.instances.append(self)

        class _Server:
            def __init__(self, outer):
                self._outer = outer

            def shutdown(self):
                self._outer.shutdown_called = True

            def server_close(self):
                self._outer.server_close_called = True

        self.server = _Server(self)

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


def _patch_ai_substeps(monkeypatch):
    FakeStandInService.instances.clear()
    monkeypatch.setattr(tour, 'StandInService', FakeStandInService)
    for name in ('translate', 'find_highlights', 'make_clips', 'export_clips', 'export_options', 'fix_subtitles'):
        monkeypatch.setattr(tour, name, lambda t, clip: None)


EXPECTED_LOCAL_STEPS = {
    'player',
    'chapters',
    'restored-tab',
    'ai-model',
    'translated',
    'highlights',
    'clips',
    'exported',
    'export-options',
    'subtitles-fixed',
    'own-video',
    'search-lines',
    'back-from-downloads',
    'night',
    'maximize',
    'closed',
    'downloads-narrowed',
    'downloads-grid',
}


SCREENSHOT_ONLY_LOCAL_STEPS = frozenset({
    'night',
    'maximize',
})


def _unguarded_local_steps():
    return tour.LOCAL_STEPS - set(tour.STEP_INVARIANTS) - SCREENSHOT_ONLY_LOCAL_STEPS


def test_local_steps_constant_matches_required_set():
    assert tour.LOCAL_STEPS == EXPECTED_LOCAL_STEPS


def test_every_local_step_has_invariant_or_explicit_screenshot_exemption():
    unguarded = _unguarded_local_steps()
    assert not unguarded, f'LOCAL_STEPS missing STEP_INVARIANTS validator or screenshot-only exemption: {sorted(unguarded)}'
    assert SCREENSHOT_ONLY_LOCAL_STEPS <= tour.LOCAL_STEPS
    assert SCREENSHOT_ONLY_LOCAL_STEPS.isdisjoint(tour.STEP_INVARIANTS)


def test_local_step_drift_guard_catches_new_unguarded_step(monkeypatch):
    monkeypatch.setattr(tour, 'LOCAL_STEPS', tour.LOCAL_STEPS | {'unverified-local-step'})
    assert _unguarded_local_steps() == {'unverified-local-step'}


@pytest.mark.parametrize('step_name', sorted(EXPECTED_LOCAL_STEPS))
def test_exit_code_returns_one_for_any_mandatory_local_failure(step_name):
    steps = [
        {'step': 'home', 'picture': '01-home.png', 'title': 'Chaya'},
        {'step': step_name, 'failed': 'boom'},
    ]
    assert tour.exit_code(steps) == 1


def test_exit_code_returns_zero_when_only_live_network_steps_fail():
    steps = [
        {'step': 'home', 'picture': '01-home.png', 'title': 'Chaya'},
        {'step': 'link-looked-up', 'failed': 'timeout'},
        {'step': 'download', 'failed': 'network error'},
        {'step': 'pin-looked-up', 'failed': 'blocked'},
        {'step': 'page', 'failed': 'dns error'},
        {'step': 'news', 'failed': '503'},
        {'step': 'reload', 'failed': 'timeout'},
        {'step': 'shield', 'failed': 'timeout'},
        {'step': 'tabs', 'failed': 'timeout'},
        {'step': 'restored', 'restored': True},
        {'step': 'ai-key-removed', 'removed': True},
    ]
    assert tour.exit_code(steps) == 0


def test_exit_code_checks_restored_and_ai_key_removed_booleans():
    assert tour.exit_code([{'step': 'restored', 'restored': False}]) == 1
    assert tour.exit_code([{'step': 'restored', 'restored': True}]) == 0
    assert tour.exit_code([{'step': 'ai-key-removed', 'removed': False}]) == 1
    assert tour.exit_code([{'step': 'ai-key-removed', 'removed': True}]) == 0


def test_exit_code_ignores_other_soft_boolean_fields():
    steps = [
        {'step': 'reload', 'button': False, 'f5': False, 'window kept': False},
        {'step': 'link-looked-up', 'choices': False},
        {'step': 'pin-looked-up', 'found': False},
    ]
    assert tour.exit_code(steps) == 0


@pytest.mark.parametrize('failing_step', [
    {'step': 'player', 'failed': 'video missing'},
    {'step': 'restored', 'restored': False},
    {'step': 'ai-key-removed', 'removed': False},
])
def test_main_returns_exit_code_from_recorded_steps_and_writes_steps_json(monkeypatch, tmp_path, failing_step):
    closed = []

    class DummyWindow:
        def __init__(self, app, driver):
            self.app = app
            self.driver = driver

        def close(self):
            closed.append(True)

    recorded_steps = [
        {'step': 'home', 'picture': '01-home.png', 'title': 'Chaya'},
        failing_step,
    ]

    def fake_run(t, sites, seeded):
        t.steps.extend(recorded_steps)

    monkeypatch.setattr(tour, 'WebDriverWindow', DummyWindow)
    monkeypatch.setattr(tour, 'run', fake_run)
    monkeypatch.setattr(tour.sys, 'argv', ['tour.py', '--app', 'chaya.exe', '--out', str(tmp_path), '--via', 'webdriver'])

    rc = tour.main()

    assert rc == 1
    assert closed == [True]
    written = json.loads((tmp_path / 'steps.json').read_text(encoding='utf-8'))
    assert written == recorded_steps


def test_main_returns_zero_when_only_network_step_fails(monkeypatch, tmp_path):
    class DummyWindow:
        def __init__(self, app, driver):
            pass

        def close(self):
            pass

    recorded_steps = [
        {'step': 'home', 'picture': '01-home.png', 'title': 'Chaya'},
        {'step': 'link-looked-up', 'failed': 'youtube blocked'},
        {'step': 'restored', 'restored': True},
        {'step': 'ai-key-removed', 'removed': True},
    ]

    def fake_run(t, sites, seeded):
        t.steps.extend(recorded_steps)

    monkeypatch.setattr(tour, 'WebDriverWindow', DummyWindow)
    monkeypatch.setattr(tour, 'run', fake_run)
    monkeypatch.setattr(tour.sys, 'argv', ['tour.py', '--app', 'chaya.exe', '--out', str(tmp_path), '--via', 'webdriver'])

    assert tour.main() == 0
    written = json.loads((tmp_path / 'steps.json').read_text(encoding='utf-8'))
    assert written == recorded_steps


def test_maximize_and_restore_records_false_on_restore_timeout(fake_clock, tmp_path):
    window = FakeMaximizeWindow(restore_after_polls=None)
    t = tour.Tour(window, tmp_path)

    restored = tour.maximize_and_restore(t)

    assert restored is False
    assert t.steps[-1] == {'step': 'restored', 'restored': False}


def test_maximize_and_restore_records_true_when_restored_within_timeout(fake_clock, tmp_path):
    window = FakeMaximizeWindow(restore_after_polls=3)
    t = tour.Tour(window, tmp_path)

    restored = tour.maximize_and_restore(t)

    assert restored is True
    assert t.steps[-1] == {'step': 'restored', 'restored': True}


def test_ai_model_polls_until_key_removed_without_fixed_one_second_sleep(fake_clock, tmp_path, monkeypatch):
    _patch_ai_substeps(monkeypatch)
    # Disappears on the 4th poll (after 3 * 0.5s = 1.5s, which a fixed 1s sleep would miss or blindly wait through).
    window = FakeAiWindow(fake_clock, remove_after_polls=4)
    t = tour.Tour(window, tmp_path)

    tour.ai_model(t, '1')

    assert t.steps[-1] == {'step': 'ai-key-removed', 'removed': True}
    assert window.remove_polls == 4
    assert window.sleeps_after_remove == [0.5, 0.5, 0.5]
    assert 1 not in (window.sleeps_after_remove or [])


def test_ai_model_records_removed_false_when_credential_manager_persists(fake_clock, tmp_path, monkeypatch):
    _patch_ai_substeps(monkeypatch)
    window = FakeAiWindow(fake_clock, remove_after_polls=None)
    t = tour.Tour(window, tmp_path)

    tour.ai_model(t, '1')

    assert t.steps[-1] == {'step': 'ai-key-removed', 'removed': False}
    assert window.remove_polls == 20
    assert window.sleeps_after_remove == [0.5] * 20
    assert FakeStandInService.instances[-1].shutdown_called is True
    assert FakeStandInService.instances[-1].server_close_called is True


def _valid_local_steps():
    """A full set of passing mandatory local step records matching tour.py's steps.json schema."""
    export_ok = {
        'error': '',
        'jobs': [{'job': 1, 'name': 'clip', 'state': 'done'}],
        'files': [{'name': 'clip.mp4', 'next_to_video': True, 'exists': True, 'bytes': 1024}],
    }
    return [
        {'step': 'player', 'playing': True, 'lines': 6, 'error': ''},
        {'step': 'chapters', 'dividers': ['27%', '68%'], 'lane': ['And so', 'Ask not', 'Ask what you can do']},
        {'step': 'chapters-to-clips', 'clips': ['c1', 'c2', 'c3'], 'chapters_kept': 3},
        {'step': 'restored-tab', 'tabs': ['Kept'], 'answers': True},
        {'step': 'ai-model', 'key_in_ai_json': False, 'key_sent': 2, 'models': ['stand-in-model']},
        {'step': 'translated', 'file': True, 'subtitles': 'English\nFrench'},
        {'step': 'highlights', 'found': ['Into the park'], 'marks': 2},
        {'step': 'clips', 'listed': ['Counting the walk'], 'kept': ['Counting the walk 5000-20000']},
        {'step': 'exported', **export_ok},
        {'step': 'exported-srt', **export_ok},
        {'step': 'exported-project', **export_ok},
        {'step': 'exported-premiere', **export_ok},
        {
            'step': 'export-options',
            'files': [
                {'state': 'done', 'file': 'clip.gif', 'bytes': 2048, 'gif': True},
                {'state': 'done', 'file': 'clip.mp4', 'bytes': 4096, 'gif': None},
                {'state': 'done', 'file': 'clip.srt', 'bytes': 512, 'gif': None},
            ],
        },
        {'step': 'subtitles-fixed', 'edited': True},
        {'step': 'subtitles-undone', 'restored': True},
        {'step': 'ai-key-removed', 'removed': True},
        {'step': 'own-video', 'opened': True, 'playing': True},
        {'step': 'own-video-removed', 'row_gone': True, 'file_kept': True},
        {'step': 'search-lines', 'found': 3},
        {'step': 'restored', 'restored': True},
        {'step': 'ctrl-l-from-downloads', 'library': False, 'address': True},
        {'step': 'back-from-downloads', 'to the page': True},
        {
            'step': 'tab-switch-and-close',
            'first tab': 'https://en.wikipedia.org/wiki/Cat',
            'tabs before': 2,
            'tabs left': 1,
            'strip shown': True,
        },
        {'step': 'closed', 'no_active_tab': True, 'browse_offered': True},
        {'step': 'downloads-narrowed', 'chips': ['Videos'], 'chosen': 'Videos', 'shown': 1, 'of': 2},
        {'step': 'downloads-found', 'words': 'A', 'shown': 2, 'of': 2},
        {'step': 'downloads-grid', 'tiles': ['A walk in the park'], 'pictures_shown': 2, 'posters': 2},
        {'step': 'viewer-closed', 'closed': True},
    ]


def test_exit_code_returns_zero_when_all_local_invariants_pass():
    assert tour.step_failures(_valid_local_steps()) == []
    assert tour.exit_code(_valid_local_steps()) == 0


def test_exit_code_allows_closing_last_tab_and_full_match_filter_counts():
    steps = [
        {
            'step': 'tab-switch-and-close',
            'first tab': 'https://en.wikipedia.org/wiki/Cat',
            'tabs before': 1,
            'tabs left': 0,
            'strip shown': False,
        },
        {'step': 'downloads-narrowed', 'chips': ['Videos'], 'chosen': 'Videos', 'shown': 2, 'of': 2},
        {'step': 'downloads-found', 'words': 'A', 'shown': 2, 'of': 2},
    ]
    assert tour.step_failures(steps) == []
    assert tour.exit_code(steps) == 0


def test_exit_code_returns_zero_when_all_local_invariants_pass_and_live_network_steps_fail():
    steps = _valid_local_steps() + [
        {'step': 'link-looked-up', 'failed': 'youtube blocked'},
        {'step': 'download', 'failed': 'network error'},
        {'step': 'pin-looked-up', 'failed': 'blocked'},
        {'step': 'page', 'failed': 'timeout'},
        {'step': 'news', 'failed': '503'},
        {'step': 'reload', 'failed': 'timeout'},
        {'step': 'shield', 'failed': 'timeout'},
        {'step': 'tabs', 'failed': 'timeout'},
    ]
    assert tour.step_failures(steps) == []
    assert tour.exit_code(steps) == 0


@pytest.mark.parametrize('broken_entry', [
    # ai-model
    {'step': 'ai-model', 'key_in_ai_json': True, 'key_sent': 2, 'models': ['stand-in-model']},
    {'step': 'ai-model', 'key_in_ai_json': False, 'key_sent': 0, 'models': ['stand-in-model']},
    {'step': 'ai-model', 'key_in_ai_json': False, 'key_sent': 2, 'models': []},
    # restored-tab
    {'step': 'restored-tab', 'answers': False},
    {'step': 'restored-tab', 'answers': None},
    {'step': 'restored-tab', 'answers': True, 'page_gap': 168},
    # translated
    {'step': 'translated', 'file': False, 'subtitles': 'English\nFrench'},
    {'step': 'translated', 'file': True, 'subtitles': 'English'},
    {'step': 'translated', 'file': True, 'subtitles': None},
    # highlights
    {'step': 'highlights', 'found': [], 'marks': 2},
    {'step': 'highlights', 'found': ['Into the park'], 'marks': 0},
    # clips
    {'step': 'clips', 'listed': [], 'kept': ['c1 0-1000']},
    {'step': 'clips', 'listed': ['c1'], 'kept': []},
    # exported, exported-srt, exported-project, exported-premiere
    {'step': 'exported', 'error': 'ffmpeg crashed', 'jobs': [{'state': 'done'}], 'files': [{'exists': True}]},
    {'step': 'exported', 'error': '', 'jobs': [], 'files': [{'exists': True}]},
    {'step': 'exported', 'error': '', 'jobs': [{'state': 'failed'}], 'files': [{'exists': True}]},
    {'step': 'exported', 'error': '', 'jobs': [{'state': 'done'}], 'files': []},
    {'step': 'exported', 'error': '', 'jobs': [{'state': 'done'}], 'files': [{'exists': False}]},
    {'step': 'exported-srt', 'error': 'bad srt', 'jobs': [{'state': 'done'}], 'files': [{'exists': True}]},
    {'step': 'exported-srt', 'error': '', 'jobs': [], 'files': []},
    {'step': 'exported-srt', 'error': '', 'jobs': [{'state': 'stopped'}], 'files': [{'exists': True}]},
    {'step': 'exported-srt', 'error': '', 'jobs': [{'state': 'done'}], 'files': [{'exists': False}]},
    {'step': 'exported-project', 'error': 'xml error', 'jobs': [{'state': 'done'}], 'files': [{'exists': True}]},
    {'step': 'exported-project', 'error': '', 'jobs': [], 'files': []},
    {'step': 'exported-project', 'error': '', 'jobs': [{'state': 'running'}], 'files': [{'exists': True}]},
    {'step': 'exported-project', 'error': '', 'jobs': [{'state': 'done'}], 'files': [{'exists': False}]},
    {'step': 'exported-premiere', 'error': 'xmeml error', 'jobs': [{'state': 'done'}], 'files': [{'exists': True}]},
    {'step': 'exported-premiere', 'error': '', 'jobs': [], 'files': []},
    {'step': 'exported-premiere', 'error': '', 'jobs': [{'state': 'failed'}], 'files': [{'exists': True}]},
    {'step': 'exported-premiere', 'error': '', 'jobs': [{'state': 'done'}], 'files': [{'exists': False}]},
    # export-options
    {
        'step': 'export-options',
        'files': [
            {'state': 'done', 'file': 'clip.gif', 'bytes': 2048, 'gif': True},
            {'state': 'done', 'file': 'clip.mp4', 'bytes': 4096, 'gif': None},
        ],
    },
    {
        'step': 'export-options',
        'files': [
            {'state': 'done', 'file': 'clip.gif', 'bytes': 2048, 'gif': True},
            {'state': 'failed', 'file': 'clip.mp4', 'bytes': 4096, 'gif': None},
            {'state': 'done', 'file': 'clip.srt', 'bytes': 512, 'gif': None},
        ],
    },
    {
        'step': 'export-options',
        'files': [
            {'state': 'done', 'file': 'clip.gif', 'bytes': 2048, 'gif': True},
            {'state': 'done', 'file': 'clip.mp4', 'bytes': 0, 'gif': None},
            {'state': 'done', 'file': 'clip.srt', 'bytes': 512, 'gif': None},
        ],
    },
    {
        'step': 'export-options',
        'files': [
            {'state': 'done', 'file': 'clip.gif', 'bytes': 2048, 'gif': False},
            {'state': 'done', 'file': 'clip.mp4', 'bytes': 4096, 'gif': None},
            {'state': 'done', 'file': 'clip.srt', 'bytes': 512, 'gif': None},
        ],
    },
    {
        'step': 'export-options',
        'files': [
            {'state': 'done', 'file': 'clip.gif', 'bytes': 2048, 'gif': None},
            {'state': 'done', 'file': 'clip.mp4', 'bytes': 4096, 'gif': None},
            {'state': 'done', 'file': 'clip.srt', 'bytes': 512, 'gif': None},
        ],
    },
    # subtitles-fixed & subtitles-undone
    {'step': 'subtitles-fixed', 'edited': False},
    {'step': 'subtitles-undone', 'restored': False},
    # own-video & own-video-removed
    {'step': 'own-video', 'opened': False, 'playing': True},
    {'step': 'own-video', 'opened': True, 'playing': False},
    {'step': 'own-video-removed', 'row_gone': False, 'file_kept': True},
    {'step': 'own-video-removed', 'row_gone': True, 'file_kept': False},
    # player
    {'step': 'player', 'playing': False, 'lines': 6, 'error': ''},
    {'step': 'player', 'playing': True, 'lines': 0, 'error': ''},
    {'step': 'player', 'playing': True, 'lines': 6, 'error': 'MEDIA_ERR_DECODE'},
    # chapters & chapters-to-clips
    {'step': 'chapters', 'dividers': [], 'lane': ['And so']},
    {'step': 'chapters', 'dividers': ['27%'], 'lane': []},
    {'step': 'chapters-to-clips', 'clips': ['c1', 'c2']},
    # search-lines
    {'step': 'search-lines', 'found': 0},
    {'step': 'search-lines', 'found': None},
    # ctrl-l-from-downloads
    {'step': 'ctrl-l-from-downloads', 'library': True, 'address': True},
    {'step': 'ctrl-l-from-downloads', 'library': None, 'address': True},
    {'step': 'ctrl-l-from-downloads', 'library': False, 'address': False},
    {'step': 'ctrl-l-from-downloads', 'library': False, 'address': None},
    # back-from-downloads
    {'step': 'back-from-downloads', 'to the page': False},
    {'step': 'back-from-downloads', 'to the page': None},
    # tab-switch-and-close
    {'step': 'tab-switch-and-close', 'first tab': '', 'tabs before': 2, 'tabs left': 1, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': '   ', 'tabs before': 2, 'tabs left': 1, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': None, 'tabs before': 2, 'tabs left': 1, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 2, 'tabs left': 2, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 2, 'tabs left': 0, 'strip shown': False},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 0, 'tabs left': -1, 'strip shown': False},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs left': 1, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 2, 'tabs left': None, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 2, 'tabs left': 1, 'strip shown': False},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 1, 'tabs left': 0, 'strip shown': True},
    {'step': 'tab-switch-and-close', 'first tab': 'https://example.com', 'tabs before': 2, 'tabs left': 1, 'strip shown': None},
    # closed
    {'step': 'closed', 'no_active_tab': False, 'browse_offered': True},
    {'step': 'closed', 'no_active_tab': None, 'browse_offered': True},
    {'step': 'closed', 'no_active_tab': True, 'browse_offered': False},
    {'step': 'closed', 'no_active_tab': True, 'browse_offered': None},
    # downloads-narrowed
    {'step': 'downloads-narrowed', 'shown': 0, 'of': 2},
    {'step': 'downloads-narrowed', 'shown': None, 'of': 2},
    {'step': 'downloads-narrowed', 'shown': 3, 'of': 2},
    {'step': 'downloads-narrowed', 'shown': 1, 'of': 0},
    {'step': 'downloads-narrowed', 'shown': 1, 'of': None},
    {'step': 'downloads-narrowed', 'shown': True, 'of': 1},
    # downloads-found
    {'step': 'downloads-found', 'shown': 0, 'of': 2},
    {'step': 'downloads-found', 'shown': None, 'of': 2},
    {'step': 'downloads-found', 'shown': 3, 'of': 2},
    {'step': 'downloads-found', 'shown': 1, 'of': 0},
    {'step': 'downloads-found', 'shown': 1, 'of': None},
    # downloads-grid
    {'step': 'downloads-grid', 'tiles': [], 'pictures_shown': 2, 'posters': 2},
    {'step': 'downloads-grid', 'tiles': None, 'pictures_shown': 2, 'posters': 2},
    {'step': 'downloads-grid', 'tiles': ['A walk in the park'], 'pictures_shown': 0, 'posters': 2},
    {'step': 'downloads-grid', 'tiles': ['A walk in the park'], 'pictures_shown': None, 'posters': 2},
    {'step': 'downloads-grid', 'tiles': ['A walk in the park'], 'pictures_shown': 2, 'posters': 0},
    {'step': 'downloads-grid', 'tiles': ['A walk in the park'], 'pictures_shown': 2, 'posters': None},
    # viewer-closed
    {'step': 'viewer-closed', 'closed': False},
    {'step': 'viewer-closed', 'closed': None},
])
def test_exit_code_fails_on_broken_local_step_invariant(broken_entry):
    failures = tour.step_failures([broken_entry])
    assert failures, f'Expected invariant failure for {broken_entry}'
    assert any(f.startswith(f"{broken_entry['step']}:") for f in failures)
    assert tour.exit_code([broken_entry]) == 1


@pytest.mark.parametrize('close_succeeds,expected_rc', [
    (True, 0),
    (False, 1),
])
def test_run_records_tabs_before_and_finishes_all_screenshots(fake_clock, tmp_path, monkeypatch, close_succeeds, expected_rc):
    shots = []
    monkeypatch.setattr(tour, 'screenshot', lambda path: shots.append(path.name))
    monkeypatch.setattr(tour, 'download_and_cancel', lambda t: None)
    monkeypatch.setattr(tour, 'maximize_and_restore', lambda t: t.steps.append({'step': 'restored', 'restored': True}))
    monkeypatch.setattr(tour, 'poster_steps', lambda t: [])

    class FakeRunWindow:
        def __init__(self):
            self.showing_downloads = False
            self.address_focused = False
            self.browsing = False
            self.address = ''
            self.tabs = []
            self.active_tab = -1
            self.settings_open = False
            self.shield_open = False
            self.chip_pressed = False
            self.find_value = ''
            self.viewer_hidden = True

        def run(self, script):
            click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
            if click_match:
                selector = json.loads(click_match.group(1))
                index = int(click_match.group(2))
                if selector == '#place-library':
                    self.showing_downloads = True
                    self.address_focused = False
                elif selector == '#place-browse':
                    self.showing_downloads = False
                    self.browsing = True
                elif selector == '#place-home':
                    self.showing_downloads = False
                    self.browsing = False
                elif selector == '#page-shield':
                    self.shield_open = not self.shield_open
                elif selector == '#settings-button':
                    self.settings_open = not self.settings_open
                elif selector == '#tabstrip .tab .tab__title':
                    self.active_tab = index
                    self.address = self.tabs[index]
                elif selector == '#downloads-narrow .chip':
                    self.chip_pressed = True
                elif selector == '#downloads-narrow .chip[aria-pressed="true"]':
                    self.chip_pressed = False
                elif selector == '#narrow-clear':
                    self.find_value = ''
                return True

            if "document.getElementById('address')?.offsetParent" in script:
                return True
            if script == 'return document.title':
                return 'Chaya'
            if "const field = document.getElementById('address'); field.focus();" in script:
                val_match = re.search(r"field\.value = (\"[^\"]*\")", script)
                url = json.loads(val_match.group(1))
                self.address = url
                if 'youtube.com' not in url and 'pinterest.com' not in url:
                    was_browsing = self.browsing
                    self.browsing = True
                    self.showing_downloads = False
                    if not self.tabs or not was_browsing:
                        self.tabs.append(url)
                        self.active_tab = len(self.tabs) - 1
                    else:
                        self.tabs[self.active_tab] = url
                return True
            if "new KeyboardEvent('keydown', {key: 'l', ctrlKey: true" in script:
                self.showing_downloads = False
                self.address_focused = True
                return 1
            if "new KeyboardEvent('keydown', {key: 'w', ctrlKey: true" in script:
                if close_succeeds and self.tabs:
                    self.tabs.pop(self.active_tab)
                    self.active_tab = max(0, len(self.tabs) - 1) if self.tabs else -1
                return 1
            if "new KeyboardEvent('keydown', {key: 'Escape'" in script:
                self.viewer_hidden = True
                return 1
            if "document.activeElement?.blur()" in script:
                self.address_focused = False
                return 1
            if "library: document.body.classList.contains('showing-downloads')" in script:
                return {'library': self.showing_downloads, 'address': self.address_focused}
            if "!document.body.classList.contains('showing-downloads') && document.activeElement === document.getElementById('address')" in script:
                return (not self.showing_downloads) and self.address_focused
            if "return !document.body.classList.contains('showing-downloads')" in script:
                return not self.showing_downloads
            if "return document.body.classList.contains('showing-downloads')" in script:
                return self.showing_downloads
            if "return !document.body.classList.contains('browsing')" in script:
                return not self.browsing
            if "return document.body.classList.contains('browsing')" in script:
                return self.browsing
            if "document.querySelectorAll('#tabstrip .tab').length" in script:
                return len(self.tabs)
            if "document.querySelectorAll('#tabstrip .tab')].map(t => t.innerText.trim())" in script:
                return list(self.tabs)
            # On Home the open tabs stay in the top row, with none of them shown
            if "document.querySelector('#tabstrip .tab--active')" in script:
                return not self.browsing
            if "document.getElementById('tabstrip').hidden" in script:
                return self.showing_downloads or len(self.tabs) == 0
            if "document.getElementById('place-browse').hidden" in script:
                return len(self.tabs) == 0
            if "document.getElementById('address').value" in script:
                return self.address
            if "document.getElementById('settings-panel').hidden" in script:
                return not self.settings_open
            if "document.getElementById('shield-panel').hidden" in script:
                return not self.shield_open
            if "document.getElementById('downloads-narrow .chip[aria-pressed=\"true\"]')" in script or "#downloads-narrow .chip[aria-pressed=\"true\"]" in script:
                return self.chip_pressed
            if "document.querySelectorAll('#downloads-narrow .chip')].map" in script:
                return ['Videos']
            if "document.querySelectorAll('#download-list .row')].filter(r => !r.hidden).length" in script:
                return 1 if (self.chip_pressed or self.find_value) else 2
            if "document.querySelector('#download-list .row__title')?.textContent" in script:
                return 'A'
            if "document.getElementById('downloads-find-field').hidden" in script:
                return False
            if "const f = document.getElementById('downloads-find'); f.value =" in script:
                val_match = re.search(r"f\.value = (\"[^\"]*\")", script)
                self.find_value = json.loads(val_match.group(1))
                return 1
            if "document.getElementById('downloads-find').value" in script:
                return self.find_value
            if "document.getElementById('downloads-view').hidden" in script:
                return False
            if "document.querySelectorAll('#download-grid .tile').length" in script:
                return 2
            if "document.querySelectorAll('#download-grid .tile img')" in script and "every(i => i.complete)" in script:
                return True
            if "document.querySelectorAll('#download-grid .tile')].map" in script:
                return ['A walk in the park', 'Ask not']
            if "poster-" in script:
                return 2
            if "naturalWidth > 0).length" in script:
                return 2
            if "t.click(); return true;" in script:
                self.viewer_hidden = False
                return True
            if "document.getElementById('viewer').hidden" in script:
                return self.viewer_hidden
            if "document.getElementById('viewer-title').textContent" in script:
                return 'A walk in the park'
            if "document.getElementById('viewer-count').textContent" in script:
                return '1 / 1'
            if "document.getElementById('page-media').hidden" in script:
                return True
            if "document.getElementById('media-panel').hidden" in script:
                return True
            if "document.querySelector('#result .card__state')" in script:
                return True
            if "document.getElementById('result')?.innerText" in script:
                return 'Card'
            if "document.getElementById('page').getBoundingClientRect().top" in script:
                return 48
            if "document.querySelector('.urlbar').getClientRects().length" in script:
                return 0 if self.showing_downloads else 1
            if "return { tab: r('#tabstrip .tab')" in script:
                return {}
            return ''

    t = tour.Tour(FakeRunWindow(), tmp_path)
    tour.run(t, tour.SITES, seeded=None)

    tab_step = next(s for s in t.steps if s.get('step') == 'tab-switch-and-close')
    assert tab_step['tabs before'] == 2
    assert tab_step['tabs left'] == (1 if close_succeeds else 2)
    # Even when a local invariant fails, the tour finishes and saves later screenshots.
    assert any(name.endswith('-downloads-grid.png') for name in shots)
    assert any(name.endswith('-viewer.png') for name in shots)
    assert tour.exit_code(t.steps) == expected_rc


def test_main_prints_failed_invariants_to_stderr_before_returning_one(monkeypatch, tmp_path, capsys):
    class DummyWindow:
        def __init__(self, app, driver):
            pass

        def close(self):
            pass

    recorded_steps = [
        {'step': 'ai-model', 'key_in_ai_json': True, 'key_sent': 0, 'models': []},
        {'step': 'subtitles-undone', 'restored': False},
    ]

    def fake_run(t, sites, seeded):
        t.steps.extend(recorded_steps)

    monkeypatch.setattr(tour, 'WebDriverWindow', DummyWindow)
    monkeypatch.setattr(tour, 'run', fake_run)
    monkeypatch.setattr(tour.sys, 'argv', ['tour.py', '--app', 'chaya.exe', '--out', str(tmp_path), '--via', 'webdriver'])

    rc = tour.main()

    assert rc == 1
    err = capsys.readouterr().err
    assert 'ai-model:' in err
    assert 'ai.json' in err
    assert 'subtitles-undone:' in err


def test_stand_in_service_context_manager_shuts_down_and_closes_socket():
    with tour.StandInService() as service:
        assert service.server.socket.fileno() != -1
        with tour.urllib.request.urlopen(f'{service.address}/models', timeout=5) as resp:
            body = json.loads(resp.read().decode('utf-8'))
        assert body['data'][0]['id'] == 'stand-in-model'
    assert service.server.socket.fileno() == -1

    with pytest.raises(RuntimeError, match='boom'):
        with tour.StandInService() as failing_service:
            assert failing_service.server.socket.fileno() != -1
            raise RuntimeError('boom')
    assert failing_service.server.socket.fileno() == -1


def test_ai_model_cleans_up_key_settings_and_server_on_early_exception(fake_clock, tmp_path, monkeypatch):
    _patch_ai_substeps(monkeypatch)

    class FailingAiWindow(FakeAiWindow):
        def __init__(self, clock):
            super().__init__(clock, remove_after_polls=2)
            self.settings_open = False
            self.popover_hidden = False
            self.service_cleared = False

        def run(self, script):
            click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
            if click_match:
                selector = json.loads(click_match.group(1))
                if selector == '#settings-button':
                    self.settings_open = not self.settings_open
                    return True
                if selector == '#ai-test':
                    raise RuntimeError('test button crashed')
                return True
            if "document.querySelector('#ai-key-note .ai__link')?.click()" in script:
                assert self.settings_open is True, 'Settings panel must remain open to remove key'
            if "document.getElementById(\"ai-service\"); e.value = \"\"" in script:
                self.service_cleared = True
            return super().run(script)

    window = FailingAiWindow(fake_clock)
    t = tour.Tour(window, tmp_path)

    with pytest.raises(RuntimeError, match='test button crashed'):
        tour.ai_model(t, '1')

    service = FakeStandInService.instances[-1]
    assert window.remove_clicked is True
    assert window.key_saved is False
    assert window.service_cleared is True
    assert window.settings_open is False
    assert t.steps[-1] == {'step': 'ai-key-removed', 'removed': True}
    assert service.shutdown_called is True
    assert service.server_close_called is True


def test_ai_model_hides_popover_and_cleans_up_when_exception_occurs_with_popover_open(fake_clock, tmp_path, monkeypatch):
    _patch_ai_substeps(monkeypatch)

    class PopoverFailingAiWindow(FakeAiWindow):
        def __init__(self, clock):
            super().__init__(clock, remove_after_polls=1)
            self.settings_open = False
            self.popover_hidden = False

        def run(self, script):
            click_match = re.search(r"document\.querySelectorAll\((.+?)\)\[(\d+)\].*e\.click\(\)", script)
            if click_match:
                selector = json.loads(click_match.group(1))
                if selector == '#settings-button':
                    self.settings_open = not self.settings_open
                return True
            if "document.getElementById('ai-service-list')?.matches(':popover-open')" in script:
                raise RuntimeError('popover query failed')
            if "hidePopover()" in script:
                self.popover_hidden = True
                return 1
            return super().run(script)

    window = PopoverFailingAiWindow(fake_clock)
    t = tour.Tour(window, tmp_path)

    with pytest.raises(RuntimeError, match='popover query failed'):
        tour.ai_model(t, '1')

    service = FakeStandInService.instances[-1]
    assert window.popover_hidden is True
    assert window.remove_clicked is True
    assert window.settings_open is False
    assert t.steps[-1] == {'step': 'ai-key-removed', 'removed': True}
    assert service.shutdown_called is True
    assert service.server_close_called is True




@pytest.mark.parametrize('note', [
    '',
    '\n\nThese lines are one sentence each, translated as a whole and shared out over the same lines: 1–2.',
])
def test_stand_in_service_translates_the_lines_asked_for(note):
    question = (
        'Video title: Walk\n\nThe transcript, for context (number: line):\n1: This is\n2: a walk: here.\n\n'
        'Translate these lines into French. Answer with {"lines": []}, one item for each of the numbers 1, 2 '
        f'and no others:\n1: This is\n2: a walk: here.{note}'
    )
    with tour.StandInService() as service:
        request = tour.urllib.request.Request(
            f'{service.address}/chat/completions',
            data=json.dumps({'messages': [{'role': 'user', 'content': question}]}).encode(),
        )
        with tour.urllib.request.urlopen(request, timeout=5) as resp:
            answer = json.loads(resp.read())
    assert json.loads(answer['choices'][0]['message']['content']) == {
        'lines': [{'n': 1, 'text': 'FR This is'}, {'n': 2, 'text': 'FR a walk: here.'}],
    }

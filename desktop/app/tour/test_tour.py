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

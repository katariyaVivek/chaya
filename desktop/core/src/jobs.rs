//! Shared per-video run-identity state machines for Windows background jobs (highlights, speech recognition,
//! subtitle translation, and subtitle pipelines).
//!
//! Each coordinator tracks work with monotonic [`RunToken`]s and single-value enum lifecycle states so rapid stop
//! and restart actions release the video ID synchronously without letting an unwinding run remove a newer run's
//! cancel handle, overwrite views or metadata, emit stale `"stopped"` events, or advance a retried pipeline.

use std::collections::{HashMap, VecDeque};

/// Monotonic identity token issued for each job or pipeline stage run.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct RunToken(u64);

impl RunToken {
    /// Raw numeric value of the token.
    pub fn raw(self) -> u64 {
        self.0
    }
}

/// Lifecycle state of a per-video concurrent job (such as highlight discovery).
#[derive(Debug)]
pub enum ConcurrentState<S> {
    Idle,
    Active { token: RunToken, stop: S },
}

/// Tracks concurrent per-video jobs with monotonic run tokens.
///
/// Stopping a video removes its active entry synchronously so an immediate restart registers a fresh token and stop
/// handle that an unwinding prior run cannot remove or overwrite.
#[derive(Debug)]
pub struct ConcurrentJobs<S> {
    next_token: u64,
    states: HashMap<u64, ConcurrentState<S>>,
    latest_token: HashMap<u64, RunToken>,
}

impl<S> Default for ConcurrentJobs<S> {
    fn default() -> Self {
        Self { next_token: 0, states: HashMap::new(), latest_token: HashMap::new() }
    }
}

impl<S> ConcurrentJobs<S> {
    /// Starts a new run for `id`, superseding any active run and returning `(new_token, superseded_stop)`.
    pub fn start(&mut self, id: u64, stop: S) -> (RunToken, Option<S>) {
        self.next_token += 1;
        let token = RunToken(self.next_token);
        self.latest_token.insert(id, token);
        let superseded = match self.states.insert(id, ConcurrentState::Active { token, stop }) {
            Some(ConcurrentState::Active { stop: prev, .. }) => Some(prev),
            _ => None,
        };
        (token, superseded)
    }

    /// Stops the active run for `id` synchronously, returning its stop handle if one was active.
    pub fn stop(&mut self, id: u64) -> Option<S> {
        match self.states.remove(&id) {
            Some(ConcurrentState::Active { stop, .. }) => Some(stop),
            _ => None,
        }
    }

    /// Whether `token` is still the active run for `id`.
    pub fn is_current(&self, id: u64, token: RunToken) -> bool {
        matches!(self.states.get(&id), Some(ConcurrentState::Active { token: active, .. }) if *active == token)
    }

    /// Whether `token` is the most recently issued token for `id` (even if stopped).
    pub fn is_latest(&self, id: u64, token: RunToken) -> bool {
        self.latest_token.get(&id) == Some(&token)
    }

    /// Whether `id` currently has an active run.
    pub fn is_active(&self, id: u64) -> bool {
        matches!(self.states.get(&id), Some(ConcurrentState::Active { .. }))
    }

    /// Completes `(id, token)`. Removes the active entry and returns `true` only if `token` is still current;
    /// otherwise leaves any newer run untouched and returns `false`.
    pub fn finish(&mut self, id: u64, token: RunToken) -> bool {
        if self.is_current(id, token) {
            self.states.remove(&id);
            true
        } else {
            false
        }
    }
}

/// A queued run waiting for the single background worker.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct QueuedRun<P> {
    pub id: u64,
    pub token: RunToken,
    pub payload: P,
}

/// Physical lifecycle state of a single background worker.
#[derive(Debug)]
pub enum WorkerState<P, S> {
    /// No job is executing on the worker.
    Idle,
    /// A job is actively executing and has not been stopped.
    Running { id: u64, token: RunToken, payload: P, stop: S },
    /// A job was stopped and its video ID was released for immediate restarts, while the worker is still physically
    /// unwinding (for example, still reading a speech model file).
    Stopping { id: u64, token: RunToken },
}

impl<P, S> WorkerState<P, S> {
    /// Whether the worker is physically executing or unwinding a job.
    pub fn is_busy(&self) -> bool {
        !matches!(self, WorkerState::Idle)
    }
}

/// Outcome of attempting to enqueue a video on a [`QueuedJobs`] tracker.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EnqueueResult {
    /// The video was enqueued with a new run token.
    Enqueued(RunToken),
    /// The video already has an active (waiting or running) run with this token.
    AlreadyActive(RunToken),
}

/// Outcome of stopping a video on a [`QueuedJobs`] tracker.
#[derive(Debug, PartialEq, Eq)]
pub enum StopOutcome<P, S> {
    /// The video was actively running on the worker; transitioned to `Stopping` and its view was cleared.
    StoppedRunning { token: RunToken, payload: P, stop: S },
    /// The video was waiting in the queue; removed from the queue and its view was cleared.
    RemovedQueued { token: RunToken, payload: P },
    /// The video had only a terminal view (such as `"done"` or `"failed"`); its view was cleared.
    ClearedView,
    /// The video had no queued job, active run, or view (including when an earlier run is already `Stopping`).
    Idle,
}

/// Tracks a single-worker FIFO queue of per-video jobs (such as speech recognition or subtitle translation)
/// with monotonic run tokens, view state, and physical unwind tracking.
#[derive(Debug)]
pub struct QueuedJobs<P, S, V> {
    next_token: u64,
    waiting: VecDeque<QueuedRun<P>>,
    worker: WorkerState<P, S>,
    views: HashMap<u64, V>,
    latest_token: HashMap<u64, RunToken>,
}

impl<P, S, V> Default for QueuedJobs<P, S, V> {
    fn default() -> Self {
        Self {
            next_token: 0,
            waiting: VecDeque::new(),
            worker: WorkerState::Idle,
            views: HashMap::new(),
            latest_token: HashMap::new(),
        }
    }
}

impl<P, S, V> QueuedJobs<P, S, V> {
    /// Enqueues `id` with `payload` and its initial `waiting_view`, unless `id` is already queued or actively
    /// `Running`. A video whose prior run is `Stopping` is not considered busy and enqueues immediately with a new
    /// token.
    pub fn enqueue(&mut self, id: u64, payload: P, waiting_view: V) -> EnqueueResult {
        self.enqueue_or_update(id, payload, waiting_view, |_| {})
    }

    /// Like [`enqueue`](Self::enqueue), but if `id` is already queued or actively `Running`, invokes `update` on the
    /// existing run's payload (for example, to attach a pipeline stage token to a manually started job).
    pub fn enqueue_or_update(
        &mut self,
        id: u64,
        payload: P,
        waiting_view: V,
        update: impl FnOnce(&mut P),
    ) -> EnqueueResult {
        if let Some(existing) = self.waiting.iter_mut().find(|item| item.id == id) {
            update(&mut existing.payload);
            return EnqueueResult::AlreadyActive(existing.token);
        }
        if let WorkerState::Running { id: run_id, token, payload: active_payload, .. } = &mut self.worker {
            if *run_id == id {
                update(active_payload);
                return EnqueueResult::AlreadyActive(*token);
            }
        }
        self.next_token += 1;
        let token = RunToken(self.next_token);
        self.latest_token.insert(id, token);
        self.waiting.push_back(QueuedRun { id, token, payload });
        self.views.insert(id, waiting_view);
        EnqueueResult::Enqueued(token)
    }

    /// Pops the next queued run and transitions the worker from `Idle` to `Running`.
    pub fn start_next<R>(&mut self, make_stop: impl FnOnce() -> (S, R)) -> Option<(QueuedRun<P>, R)>
    where
        P: Clone,
    {
        if self.worker.is_busy() {
            return None;
        }
        let queued = self.waiting.pop_front()?;
        let (stop, receiver) = make_stop();
        self.worker =
            WorkerState::Running { id: queued.id, token: queued.token, payload: queued.payload.clone(), stop };
        Some((queued, receiver))
    }

    /// Stops `id` synchronously: transitions an active `Running` job to `Stopping` (releasing `id` for restarts
    /// while keeping `is_worker_busy()` true), or removes a queued job or stale terminal view.
    pub fn stop(&mut self, id: u64) -> StopOutcome<P, S> {
        let is_running = matches!(&self.worker, WorkerState::Running { id: run_id, .. } if *run_id == id);
        if is_running {
            let prev = std::mem::replace(&mut self.worker, WorkerState::Idle);
            if let WorkerState::Running { id: run_id, token, payload, stop } = prev {
                self.worker = WorkerState::Stopping { id: run_id, token };
                self.views.remove(&id);
                return StopOutcome::StoppedRunning { token, payload, stop };
            }
        }
        if let Some(pos) = self.waiting.iter().position(|item| item.id == id) {
            let removed = self.waiting.remove(pos).expect("index came from position()");
            self.views.remove(&id);
            return StopOutcome::RemovedQueued { token: removed.token, payload: removed.payload };
        }
        if self.views.remove(&id).is_some() {
            return StopOutcome::ClearedView;
        }
        StopOutcome::Idle
    }

    /// Stops `id` synchronously like [`stop`](Self::stop) and forgets its `latest_token` so an unwinding cancelled run
    /// cannot persist partial progress via [`can_persist_on_cancel`](Self::can_persist_on_cancel).
    pub fn stop_and_forget(&mut self, id: u64) -> StopOutcome<P, S> {
        self.latest_token.remove(&id);
        self.stop(id)
    }

    /// Whether `(id, token)` is still the actively `Running` job on the worker.
    pub fn is_current(&self, id: u64, token: RunToken) -> bool {
        matches!(self.worker, WorkerState::Running { id: run_id, token: run_token, .. } if run_id == id && run_token == token)
    }

    /// Whether a cancelled run `(id, token)` may still persist partial progress (true only when no newer run has
    /// been issued for `id`).
    pub fn can_persist_on_cancel(&self, id: u64, token: RunToken) -> bool {
        self.latest_token.get(&id) == Some(&token)
    }

    /// Updates `views[id]` only if `(id, token)` is still the actively `Running` job. Returns whether the view was
    /// updated (and therefore whether the caller should emit a progress event).
    pub fn update_view(&mut self, id: u64, token: RunToken, view: V) -> bool {
        if self.is_current(id, token) {
            self.views.insert(id, view);
            true
        } else {
            false
        }
    }

    /// Marks the worker's physical execution of `(id, token)` as finished and transitions the worker back to `Idle`.
    ///
    /// - If `(id, token)` was still actively `Running`, applies `terminal_view` (`Some` to insert, `None` to remove)
    ///   and returns `Some(payload)` so the caller can emit the terminal event and notify `Pipeline`.
    /// - If `(id, token)` was already `Stopping`, leaves `views` untouched and returns `None` so stale events and
    ///   callbacks are suppressed.
    pub fn finish(&mut self, id: u64, token: RunToken, terminal_view: Option<V>) -> Option<P> {
        match &self.worker {
            WorkerState::Running { id: run_id, token: run_token, .. } if *run_id == id && *run_token == token => {
                let prev = std::mem::replace(&mut self.worker, WorkerState::Idle);
                if let WorkerState::Running { payload, .. } = prev {
                    match terminal_view {
                        Some(view) => {
                            self.views.insert(id, view);
                        }
                        None => {
                            self.views.remove(&id);
                        }
                    }
                    Some(payload)
                } else {
                    None
                }
            }
            WorkerState::Stopping { id: run_id, token: run_token } if *run_id == id && *run_token == token => {
                self.worker = WorkerState::Idle;
                None
            }
            _ => None,
        }
    }

    /// Whether the worker is physically running or unwinding a job (`Running` or `Stopping`).
    pub fn is_worker_busy(&self) -> bool {
        self.worker.is_busy()
    }

    /// Snapshot of all current job views for the window.
    pub fn views(&self) -> Vec<V>
    where
        V: Clone,
    {
        self.views.values().cloned().collect()
    }

    /// Current view for `id`, if any.
    pub fn view(&self, id: u64) -> Option<&V> {
        self.views.get(&id)
    }
}

/// Which background stage a subtitle pipeline is waiting on.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PipelineStageKind {
    Transcribing,
    Translating,
}

/// Per-video active stage run state tracked by `Pipeline`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum PipelineRunState {
    #[default]
    Idle,
    Active {
        stage: PipelineStageKind,
        token: RunToken,
    },
}

/// Outcome of requesting to start a pipeline stage for a video.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PipelineStart {
    /// Started a fresh stage run with `token`.
    Started(RunToken),
    /// The video is already actively waiting on this exact stage with `token`.
    AlreadyActive(RunToken),
}

/// Tracks per-video active stage tokens for `Pipeline` so stale `"done"`, `"stopped"`, or `"failed"` callbacks
/// from earlier or unwinding runs are ignored.
#[derive(Default, Debug)]
pub struct PipelineRuns {
    next_token: u64,
    runs: HashMap<u64, PipelineRunState>,
}

impl PipelineRuns {
    /// Begins `stage` for `id`, issuing a fresh monotonic `RunToken` unless `id` is already active in the same
    /// `stage`.
    pub fn begin(&mut self, id: u64, stage: PipelineStageKind) -> PipelineStart {
        if let Some(PipelineRunState::Active { stage: active_stage, token }) = self.runs.get(&id) {
            if *active_stage == stage {
                return PipelineStart::AlreadyActive(*token);
            }
        }
        self.next_token += 1;
        let token = RunToken(self.next_token);
        self.runs.insert(id, PipelineRunState::Active { stage, token });
        PipelineStart::Started(token)
    }

    /// Clears any active stage run for `id` (transitioning it to `Idle`).
    pub fn clear(&mut self, id: u64) {
        self.runs.remove(&id);
    }

    /// Accepts a completion callback for `(id, stage, token)` only if `id` is currently active in `stage` with the
    /// exact `token`. Transitions `id` to `Idle` and returns `true` on match; returns `false` for stale or
    /// mismatched callbacks.
    pub fn finish(&mut self, id: u64, stage: PipelineStageKind, token: Option<RunToken>) -> bool {
        let Some(token) = token else { return false };
        match self.runs.get(&id) {
            Some(PipelineRunState::Active { stage: active_stage, token: active_token })
                if *active_stage == stage && *active_token == token =>
            {
                self.runs.remove(&id);
                true
            }
            _ => false,
        }
    }

    /// Current tracked stage run state for `id`.
    pub fn state(&self, id: u64) -> PipelineRunState {
        self.runs.get(&id).copied().unwrap_or(PipelineRunState::Idle)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pipeline::{next_action, PipelineAction, PipelineStage, SubtitlePipeline};

    #[test]
    fn highlights_first_start_completes_and_persists() {
        let mut jobs = ConcurrentJobs::default();
        let (t1, prev) = jobs.start(7, "stop-1");
        assert!(prev.is_none());
        assert!(jobs.is_active(7));
        assert!(jobs.is_current(7, t1));
        assert!(jobs.is_latest(7, t1));

        assert!(jobs.finish(7, t1));
        assert!(!jobs.is_active(7));
        assert!(!jobs.is_current(7, t1));
    }

    #[test]
    fn highlights_stop_and_restart_keeps_second_cancel_handle_and_blocks_first_persist() {
        let mut jobs = ConcurrentJobs::default();
        let (t1, _) = jobs.start(42, "stop-1");

        // User stops run 1 and immediately restarts highlights for the same video.
        assert_eq!(jobs.stop(42), Some("stop-1"));
        assert!(!jobs.is_active(42));
        let (t2, superseded) = jobs.start(42, "stop-2");
        assert!(superseded.is_none());
        assert!(t2 > t1);

        // Run 1 unwinds after run 2 started: it must NOT remove run 2's cancel handle or persist.
        assert!(!jobs.finish(42, t1));
        assert!(jobs.is_active(42));
        assert!(jobs.is_current(42, t2));

        // Run 2 remains cancellable.
        assert_eq!(jobs.stop(42), Some("stop-2"));
        assert!(!jobs.is_active(42));
    }

    #[test]
    fn highlights_start_without_stop_supersedes_first_run() {
        let mut jobs = ConcurrentJobs::default();
        let (t1, prev1) = jobs.start(9, "stop-1");
        assert!(prev1.is_none());

        let (t2, prev2) = jobs.start(9, "stop-2");
        assert_eq!(prev2, Some("stop-1"));
        assert!(!jobs.is_current(9, t1));
        assert!(jobs.is_current(9, t2));

        // Unwinding run 1 cannot finish or overwrite run 2.
        assert!(!jobs.finish(9, t1));
        assert!(jobs.finish(9, t2));
        assert!(!jobs.is_active(9));
    }

    #[test]
    fn queued_first_start_runs_updates_view_and_completes() {
        let mut jobs: QueuedJobs<&str, &str, &str> = QueuedJobs::default();
        let EnqueueResult::Enqueued(t1) = jobs.enqueue(1, "p1", "waiting") else {
            panic!("expected Enqueued");
        };
        assert_eq!(jobs.view(1), Some(&"waiting"));
        assert!(!jobs.is_worker_busy());

        let (queued, rx) = jobs.start_next(|| ("stop-1", "rx-1")).expect("should pop");
        assert_eq!(queued.id, 1);
        assert_eq!(queued.token, t1);
        assert_eq!(rx, "rx-1");
        assert!(jobs.is_worker_busy());
        assert!(jobs.is_current(1, t1));

        assert!(jobs.update_view(1, t1, "running"));
        assert_eq!(jobs.view(1), Some(&"running"));

        let finished = jobs.finish(1, t1, Some("done"));
        assert_eq!(finished, Some("p1"));
        assert!(!jobs.is_worker_busy());
        assert_eq!(jobs.view(1), Some(&"done"));
    }

    #[test]
    fn queued_stop_and_restart_while_unwinding_enqueues_and_suppresses_stale_events() {
        let mut jobs: QueuedJobs<&str, &str, &str> = QueuedJobs::default();
        let EnqueueResult::Enqueued(t1) = jobs.enqueue(5, "run-1", "waiting-1") else {
            panic!("expected Enqueued");
        };
        let (q1, _) = jobs.start_next(|| ("stop-1", ())).unwrap();
        assert_eq!(q1.token, t1);

        // Stop while running: video ID is released immediately, worker stays busy while unwinding.
        assert_eq!(jobs.stop(5), StopOutcome::StoppedRunning { token: t1, payload: "run-1", stop: "stop-1" });
        assert!(jobs.is_worker_busy(), "delete_speech_model must stay blocked while unwinding");
        assert_eq!(jobs.view(5), None);
        assert!(!jobs.is_current(5, t1));

        // Double stop while unwinding is a no-op (no duplicate "stopped" event).
        assert_eq!(jobs.stop(5), StopOutcome::Idle);

        // Immediate restart while run 1 is still unwinding succeeds with a fresh token.
        let EnqueueResult::Enqueued(t2) = jobs.enqueue(5, "run-2", "waiting-2") else {
            panic!("restart while unwinding must not be dropped");
        };
        assert!(t2 > t1);
        assert_eq!(jobs.view(5), Some(&"waiting-2"));

        // Stale progress from unwinding run 1 is suppressed and does not clobber run 2's view.
        assert!(!jobs.update_view(5, t1, "stale-progress"));
        assert_eq!(jobs.view(5), Some(&"waiting-2"));

        // Run 1 finishes unwinding: worker becomes idle, run 2's view is untouched, callback suppressed (None).
        assert_eq!(jobs.finish(5, t1, None), None);
        assert!(!jobs.is_worker_busy());
        assert_eq!(jobs.view(5), Some(&"waiting-2"));

        // Worker picks up run 2 and delivers its completion.
        let (q2, _) = jobs.start_next(|| ("stop-2", ())).expect("run 2 must start");
        assert_eq!(q2.id, 5);
        assert_eq!(q2.token, t2);
        assert!(jobs.update_view(5, t2, "running-2"));
        assert_eq!(jobs.finish(5, t2, Some("done-2")), Some("run-2"));
        assert_eq!(jobs.view(5), Some(&"done-2"));
    }

    #[test]
    fn cancelled_translation_persists_partial_only_when_no_newer_run_started() {
        let mut jobs: QueuedJobs<&str, &str, &str> = QueuedJobs::default();

        // Case 1: stopped with no restart -> latest token is still t1, so partial progress may be persisted.
        let EnqueueResult::Enqueued(t1) = jobs.enqueue(10, "tr-1", "waiting") else {
            panic!("expected Enqueued");
        };
        let _ = jobs.start_next(|| ("stop-1", ())).unwrap();
        let _ = jobs.stop(10);
        assert!(!jobs.is_current(10, t1));
        assert!(jobs.can_persist_on_cancel(10, t1));

        // Case 2: a newer run starts before t1 unwinds -> t1 is no longer latest, must NOT persist.
        let EnqueueResult::Enqueued(t2) = jobs.enqueue(10, "tr-2", "waiting-2") else {
            panic!("expected Enqueued");
        };
        assert!(!jobs.can_persist_on_cancel(10, t1));
        assert!(jobs.can_persist_on_cancel(10, t2));

        // Finish unwinding t1, start and stop t2 without restart -> t2 may persist partial lines.
        assert_eq!(jobs.finish(10, t1, None), None);
        let _ = jobs.start_next(|| ("stop-2", ())).unwrap();
        let _ = jobs.stop(10);
        assert!(jobs.can_persist_on_cancel(10, t2));
    }

    #[test]
    fn stop_and_forget_blocks_persist_on_cancel_for_running_queued_and_already_stopping_jobs() {
        let mut jobs: QueuedJobs<&str, &str, &str> = QueuedJobs::default();

        // Running job: stop_and_forget cancels it and clears latest_token so can_persist_on_cancel is false.
        let EnqueueResult::Enqueued(t1) = jobs.enqueue(11, "tr-1", "waiting") else {
            panic!("expected Enqueued");
        };
        let _ = jobs.start_next(|| ("stop-1", ())).unwrap();
        assert_eq!(
            jobs.stop_and_forget(11),
            StopOutcome::StoppedRunning { token: t1, payload: "tr-1", stop: "stop-1" }
        );
        assert!(!jobs.is_current(11, t1));
        assert!(!jobs.can_persist_on_cancel(11, t1));
        assert_eq!(jobs.finish(11, t1, None), None);

        // Queued job: stop_and_forget removes it from the queue and clears latest_token.
        let EnqueueResult::Enqueued(t2) = jobs.enqueue(12, "tr-2", "waiting") else {
            panic!("expected Enqueued");
        };
        assert_eq!(jobs.stop_and_forget(12), StopOutcome::RemovedQueued { token: t2, payload: "tr-2" });
        assert!(!jobs.can_persist_on_cancel(12, t2));
        assert!(jobs.start_next(|| ("unused", ())).is_none());

        // Already-stopping job (manual stop followed by download removal before unwind):
        // stop_and_forget still clears latest_token so the unwinding job cannot recreate metadata.
        let EnqueueResult::Enqueued(t3) = jobs.enqueue(13, "tr-3", "waiting") else {
            panic!("expected Enqueued");
        };
        let _ = jobs.start_next(|| ("stop-3", ())).unwrap();
        assert_eq!(jobs.stop(13), StopOutcome::StoppedRunning { token: t3, payload: "tr-3", stop: "stop-3" });
        assert!(jobs.can_persist_on_cancel(13, t3), "manual stop keeps partial persistence");
        assert_eq!(jobs.stop_and_forget(13), StopOutcome::Idle);
        assert!(!jobs.can_persist_on_cancel(13, t3), "removal clears partial persistence even while unwinding");
        assert_eq!(jobs.finish(13, t3, None), None);
    }

    #[test]
    fn delete_speech_model_stays_blocked_until_unwinding_worker_finishes() {
        let mut jobs: QueuedJobs<(), &str, &str> = QueuedJobs::default();
        assert!(!jobs.is_worker_busy());

        let EnqueueResult::Enqueued(t1) = jobs.enqueue(3, (), "waiting") else {
            panic!("expected Enqueued");
        };
        assert!(!jobs.is_worker_busy(), "queued but not started yet");

        let _ = jobs.start_next(|| ("stop-1", ())).unwrap();
        assert!(jobs.is_worker_busy(), "running worker blocks deletion");

        let _ = jobs.stop(3);
        assert!(jobs.is_worker_busy(), "stopping/unwinding worker still blocks deletion");

        assert_eq!(jobs.finish(3, t1, None), None);
        assert!(!jobs.is_worker_busy(), "idle worker allows deletion");
    }

    #[test]
    fn stop_after_restart_removes_queued_second_run_while_first_still_unwinds() {
        let mut jobs: QueuedJobs<&str, &str, &str> = QueuedJobs::default();
        let EnqueueResult::Enqueued(t1) = jobs.enqueue(8, "r1", "w1") else {
            panic!("expected Enqueued");
        };
        let _ = jobs.start_next(|| ("s1", ())).unwrap();
        let _ = jobs.stop(8);

        let EnqueueResult::Enqueued(t2) = jobs.enqueue(8, "r2", "w2") else {
            panic!("expected Enqueued");
        };
        // Stop again before r1 finishes unwinding: removes queued r2, keeps worker Stopping for r1.
        assert_eq!(jobs.stop(8), StopOutcome::RemovedQueued { token: t2, payload: "r2" });
        assert!(jobs.is_worker_busy());
        assert_eq!(jobs.view(8), None);

        assert_eq!(jobs.finish(8, t1, None), None);
        assert!(!jobs.is_worker_busy());
        assert!(jobs.start_next(|| ("s3", ())).is_none());
    }

    #[test]
    fn pipeline_stop_and_immediate_retry_ignores_stale_stopped_callback_and_advances() {
        let mut pipeline = PipelineRuns::default();
        let mut speech: QueuedJobs<Option<RunToken>, &str, &str> = QueuedJobs::default();
        let mut translate: QueuedJobs<Option<RunToken>, &str, &str> = QueuedJobs::default();

        // First start: download completed with make_subtitles + target_language("es").
        let mut plan = SubtitlePipeline::new(true, Some("es".into()));
        assert_eq!(next_action(&plan, &[]), PipelineAction::Transcribe);
        let PipelineStart::Started(p1) = pipeline.begin(100, PipelineStageKind::Transcribing) else {
            panic!("expected Started");
        };
        plan.stage = PipelineStage::Transcribing;
        let EnqueueResult::Enqueued(s1) = speech.enqueue(100, Some(p1), "waiting") else {
            panic!("expected Enqueued");
        };
        let _ = speech.start_next(|| ("stop-s1", ())).unwrap();

        // User calls stop_pipeline, then immediately retry_pipeline while speech s1 is still unwinding.
        pipeline.clear(100);
        plan.stage = PipelineStage::Done;
        let _ = speech.stop(100);
        let _ = translate.stop(100);

        // retry_pipeline resets stage to Pending and calls advance.
        pipeline.clear(100);
        plan.stage = PipelineStage::Pending;
        assert_eq!(next_action(&plan, &[]), PipelineAction::Transcribe);
        let PipelineStart::Started(p2) = pipeline.begin(100, PipelineStageKind::Transcribing) else {
            panic!("expected Started");
        };
        assert!(p2 > p1);
        plan.stage = PipelineStage::Transcribing;
        let EnqueueResult::Enqueued(s2) = speech.enqueue(100, Some(p2), "waiting-2") else {
            panic!("retry must enqueue speech while s1 unwinds");
        };

        // Even if a stale "stopped" callback from p1 reaches Pipeline directly, it MUST be ignored.
        assert!(!pipeline.finish(100, PipelineStageKind::Transcribing, Some(p1)));
        assert_eq!(pipeline.state(100), PipelineRunState::Active { stage: PipelineStageKind::Transcribing, token: p2 });
        assert_eq!(plan.stage, PipelineStage::Transcribing);

        // Unwinding s1 finishes in Speaking::work -> suppressed (returns None).
        assert_eq!(speech.finish(100, s1, None), None);

        // Retried speech s2 runs and completes -> Pipeline accepts p2 and advances to Translating.
        let (q2, _) = speech.start_next(|| ("stop-s2", ())).unwrap();
        assert_eq!(q2.token, s2);
        let finished_p2 = speech.finish(100, s2, Some("done")).expect("s2 is current");
        assert_eq!(finished_p2, Some(p2));
        assert!(pipeline.finish(100, PipelineStageKind::Transcribing, finished_p2));

        // Now subtitles exist in "en", so advance moves to Translating.
        assert_eq!(
            next_action(&plan, &[Some("en".into())]),
            PipelineAction::Translate { from: Some("en".into()), to: "es".into() }
        );
        let PipelineStart::Started(p3) = pipeline.begin(100, PipelineStageKind::Translating) else {
            panic!("expected Started");
        };
        plan.stage = PipelineStage::Translating;
        let EnqueueResult::Enqueued(tr1) = translate.enqueue(100, Some(p3), "waiting") else {
            panic!("expected Enqueued");
        };
        let _ = translate.start_next(|| ("stop-tr1", ())).unwrap();
        let finished_p3 = translate.finish(100, tr1, Some("done")).expect("tr1 is current");
        assert!(pipeline.finish(100, PipelineStageKind::Translating, finished_p3));
        plan.stage = PipelineStage::Done;
        assert_eq!(pipeline.state(100), PipelineRunState::Idle);
    }

    #[test]
    fn pipeline_restore_after_restart_issues_fresh_stage_token_and_completes() {
        let mut pipeline = PipelineRuns::default();
        let mut translate: QueuedJobs<Option<RunToken>, &str, &str> = QueuedJobs::default();

        // Persisted plan loaded on startup was in Translating before the app closed.
        let mut plan = SubtitlePipeline::new(true, Some("fr".into()));
        plan.stage = PipelineStage::Translating;

        // Pipeline::restore calls advance, which sees source "en" track and queues Translating.
        assert_eq!(
            next_action(&plan, &[Some("en".into())]),
            PipelineAction::Translate { from: Some("en".into()), to: "fr".into() }
        );
        let PipelineStart::Started(p1) = pipeline.begin(55, PipelineStageKind::Translating) else {
            panic!("expected Started on restore");
        };
        let EnqueueResult::Enqueued(tr1) = translate.enqueue(55, Some(p1), "waiting") else {
            panic!("expected Enqueued");
        };

        // Duplicate advance for the same active stage is idempotent and preserves p1.
        assert_eq!(pipeline.begin(55, PipelineStageKind::Translating), PipelineStart::AlreadyActive(p1));

        // Mismatched stage callback (Transcribing instead of Translating) or None token is rejected.
        assert!(!pipeline.finish(55, PipelineStageKind::Transcribing, Some(p1)));
        assert!(!pipeline.finish(55, PipelineStageKind::Translating, None));

        // Real completion finishes cleanly.
        let _ = translate.start_next(|| ("stop-tr1", ())).unwrap();
        let finished = translate.finish(55, tr1, Some("done")).unwrap();
        assert!(pipeline.finish(55, PipelineStageKind::Translating, finished));
        assert_eq!(pipeline.state(55), PipelineRunState::Idle);
    }

    #[test]
    fn enqueue_or_update_attaches_pipeline_token_to_already_running_manual_job() {
        let mut speech: QueuedJobs<Option<RunToken>, &str, &str> = QueuedJobs::default();
        let mut pipeline = PipelineRuns::default();

        // User started transcription manually (pipeline_token = None).
        let EnqueueResult::Enqueued(s1) = speech.enqueue(20, None, "waiting") else {
            panic!("expected Enqueued");
        };
        let _ = speech.start_next(|| ("stop-1", ())).unwrap();

        // Pipeline now attaches stage token p1 to the already-running job.
        let PipelineStart::Started(p1) = pipeline.begin(20, PipelineStageKind::Transcribing) else {
            panic!("expected Started");
        };
        let res = speech.enqueue_or_update(20, Some(p1), "waiting", |active| *active = Some(p1));
        assert_eq!(res, EnqueueResult::AlreadyActive(s1));

        // When the running job finishes, it delivers Some(p1) to Pipeline.
        let finished = speech.finish(20, s1, Some("done")).unwrap();
        assert_eq!(finished, Some(p1));
        assert!(pipeline.finish(20, PipelineStageKind::Transcribing, finished));
    }
}

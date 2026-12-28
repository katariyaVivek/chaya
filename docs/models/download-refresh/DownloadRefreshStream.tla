--------------------------- MODULE DownloadRefreshStream ---------------------------
(* One Android HLS/DASH stream download in DownloadManager + Media3 StreamDownloader:
   - Store-first start (startStream -> storeThenStart -> addDownload with run token in request.data)
   - Async Media3 STATE_STOPPED and STATE_FAILED callbacks carrying the download's run token
   - Atomic pauseDownload and cancelDownload under lockOf(id) before signaling Media3 stopStream/pauseStream
   - Plain stream resume (resumeDownload -> resumeStream with new run token)
   - Denied-stream Try again (retryDeniedStream with startRun, relookup returning fresh or null,
     unconditional persist(id) before starting Media3, and silent return when superseded)
   - Serialized Room writes (persist(id) reading live in-memory state)
   - Process death (Crash) and restore() reconciliation pausing Media3 STATE_QUEUED/STATE_DOWNLOADING
     entries whose Room row satisfies canResume (WAITING_FOR_NETWORK, PAUSED, CANCELLED, or FAILED). *)
EXTENDS Integers, FiniteSets

CONSTANTS MaxRun, MaxCrashes

VARIABLES state,        \* "downloading" | "waiting" | "paused" | "cancelled" | "failed" | "done" | "removed"
          failKind,     \* "none" | "denied" | "other"
          run,          \* runOf(id): 0 until the first pause, cancel, resume, or removal
          mem,          \* address in memory: "old" | "fresh"
          db,           \* address in Room: "none" | "old" | "fresh"
          dbState,      \* state in Room: "none" | "downloading" | "waiting" | "paused" | "cancelled" | "failed" | "done"
          dbFailKind,   \* failure kind in Room: "none" | "denied" | "other"
          m3State,      \* Media3 DownloadIndex state: "none" | "downloading" | "stopped" | "failed" | "completed"
          m3Run,        \* run token stored in Media3 DownloadRequest.data (0..MaxRun)
          m3Addr,       \* address held by Media3: "none" | "old" | "fresh"
          stoppedCbs,   \* queued async Media3 STATE_STOPPED callbacks: {[run |-> r]}
          failedCbs,    \* queued async Media3 STATE_FAILED callbacks: {[run |-> r, denied |-> b]}
          resumers,     \* plain resume taps in flight: {[id, startRun]}
          retries,      \* retryDeniedStream coroutines in flight:
                        \*   [id, startRun, myRun, phase ("take"|"lookup"|"persist"|"start"), fresh (BOOLEAN)]
          writes,       \* Room writes in flight: "now", "copy", or "delete"
          starting,     \* "insert" | "show" | "over"
          removed,      \* ghost: person deleted the download and app has not restarted since
          online,       \* BOOLEAN: validated connectivity availability
          crashes

vars == <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
          stoppedCbs, failedCbs, resumers, retries, writes, starting, removed, online, crashes>>

Resumable == {"waiting", "paused", "cancelled", "failed"}
Now == [kind |-> "now", addr |-> "none", st |-> "none", fk |-> "none"]
Copy == [kind |-> "copy", addr |-> mem, st |-> state, fk |-> failKind]
Delete == [kind |-> "delete", addr |-> "none", st |-> "none", fk |-> "none"]
Writing == \E w \in writes : w.kind = "copy"
Shown == starting = "over"
StillRunning(r) == run = r /\ state = "downloading"

Init == /\ state = "downloading" /\ failKind = "none" /\ run = 0 /\ mem = "old"
        /\ db = "none" /\ dbState = "none" /\ dbFailKind = "none"
        /\ m3State = "none" /\ m3Run = 0 /\ m3Addr = "none"
        /\ stoppedCbs = {} /\ failedCbs = {}
        /\ resumers = {} /\ retries = {} /\ writes = {}
        /\ starting = "insert" /\ removed = FALSE /\ online = TRUE /\ crashes = 0

(* ---- store-first startStream ---- *)
Insert ==
  /\ starting = "insert"
  /\ db' = "old" /\ dbState' = "downloading" /\ dbFailKind' = "none" /\ starting' = "show"
  /\ UNCHANGED <<state, failKind, run, mem, m3State, m3Run, m3Addr, stoppedCbs, failedCbs,
                 resumers, retries, writes, removed, online, crashes>>

StartFirst == \* synchronized(lockOf(id)) { append(task); sd.startStreamDownload(..., run = runOf(id)) }
  /\ starting = "show" /\ starting' = "over"
  /\ m3State' = "downloading" /\ m3Run' = run /\ m3Addr' = "old"
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, stoppedCbs, failedCbs,
                 resumers, retries, writes, removed, online, crashes>>

(* ---- Media3 background outcomes (enqueue async callbacks carrying download.request.data run token) ---- *)
Media3Fail(denied) ==
  /\ m3State = "downloading"
  /\ m3State' = "failed"
  /\ failedCbs' = failedCbs \cup {[run |-> m3Run, denied |-> denied]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3Run, m3Addr, stoppedCbs,
                 resumers, retries, writes, starting, removed, online, crashes>>

Media3Complete ==
  /\ m3State = "downloading"
  /\ m3State' = "completed"
  /\ IF StillRunning(m3Run)
     THEN /\ state' = "done" /\ failKind' = "none" /\ writes' = writes \cup {Now}
     ELSE UNCHANGED <<state, failKind, writes>>
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, m3Run, m3Addr, stoppedCbs, failedCbs,
                 resumers, retries, starting, removed, online, crashes>>

(* ---- Guarded StreamDownloader.Listener callbacks ---- *)
OnStreamFailed(c) == \* onStreamFailed(taskId, reason, cause, run) -> failRun(taskId, run, error)
  /\ c \in failedCbs
  /\ failedCbs' = failedCbs \ {c}
  /\ IF StillRunning(c.run)
     THEN /\ state' = "failed"
          /\ failKind' = IF c.denied THEN "denied" ELSE "other"
          /\ writes' = writes \cup {Now}
     ELSE UNCHANGED <<state, failKind, writes>>
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr, stoppedCbs,
                 resumers, retries, starting, removed, online, crashes>>

OnStreamPaused(c) == \* onStreamPaused(taskId, run): guarded under lockOf(id); never overwrites active/terminal states
  /\ c \in stoppedCbs
  /\ stoppedCbs' = stoppedCbs \ {c}
  \* pauseDownload, cancelDownload, and restore() already commit PAUSED/CANCELLED before signaling Media3,
  \* so onStreamPaused never overwrites DOWNLOADING, CANCELLED, PAUSED, FAILED, or COMPLETED.
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 failedCbs, resumers, retries, writes, starting, removed, online, crashes>>

(* ---- Offline / online connectivity and WAITING_FOR_NETWORK transitions ---- *)
GoOffline ==
  /\ online = TRUE /\ online' = FALSE
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, retries, writes, starting, removed, crashes>>

GoOnline ==
  /\ online = FALSE /\ online' = TRUE
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, retries, writes, starting, removed, crashes>>

StreamWaitForNetwork == \* onStreamWaitingForNetwork / dropped -> waitForNetwork: Media3 stays unpaused in-process
  /\ Shown /\ state = "downloading" /\ ~online /\ m3State = "downloading"
  /\ state' = "waiting" /\ failKind' = "none"
  /\ writes' = writes \cup {Now}
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, retries, starting, removed, online, crashes>>

StreamNativeResume == \* onStreamResumedFromNetwork / onStreamProgress when Media3 is unpaused (in-process or unpaused after crash)
  /\ Shown /\ state = "waiting" /\ online /\ m3State = "downloading"
  /\ state' = "downloading" /\ failKind' = "none"
  /\ writes' = writes \cup {Now}
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, retries, starting, removed, online, crashes>>

ResumeWaiting == \* restore() online auto-resume or resumeWaitingTasks() -> resumeDownloadInternal(onlyIfWaiting = true)
  /\ Shown /\ state = "waiting" /\ online /\ run < MaxRun
  /\ state' = "downloading" /\ failKind' = "none" /\ run' = run + 1
  /\ writes' = writes \cup {Now}
  /\ m3State' = "downloading" /\ m3Run' = run + 1 /\ m3Addr' = mem
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, stoppedCbs, failedCbs, resumers, retries,
                 starting, removed, online, crashes>>

(* ---- User actions: Pause, Cancel, Remove ---- *)
Pause == \* pauseDownloadNow: commit PAUSED & bump run under lockOf(id), then pauseStream (queues STATE_STOPPED)
  /\ Shown /\ state \in {"downloading", "waiting"} /\ run < MaxRun
  /\ state' = "paused" /\ failKind' = "none" /\ run' = run + 1
  /\ writes' = writes \cup {Now}
  /\ IF m3State = "downloading"
     THEN /\ m3State' = "stopped"
          /\ stoppedCbs' = stoppedCbs \cup {[run |-> m3Run]}
     ELSE UNCHANGED <<m3State, stoppedCbs>>
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, m3Run, m3Addr, failedCbs, resumers, retries,
                 starting, removed, online, crashes>>

Cancel == \* cancelDownloadNow: commit CANCELLED & bump run under lockOf(id), then stopStream (queues STATE_STOPPED)
  /\ Shown /\ state \in {"downloading", "waiting"} /\ run < MaxRun
  /\ state' = "cancelled" /\ failKind' = "none" /\ run' = run + 1
  /\ writes' = writes \cup {Now}
  /\ IF m3State = "downloading"
     THEN /\ m3State' = "stopped"
          /\ stoppedCbs' = stoppedCbs \cup {[run |-> m3Run]}
     ELSE UNCHANGED <<m3State, stoppedCbs>>
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, m3Run, m3Addr, failedCbs, resumers, retries,
                 starting, removed, online, crashes>>

Remove == \* deleteTask: remove immediately, bump run, deleteStream, enqueue Room delete
  /\ Shown /\ state # "removed" /\ run < MaxRun
  /\ state' = "removed" /\ failKind' = "none" /\ run' = run + 1 /\ removed' = TRUE
  /\ m3State' = "none" /\ m3Addr' = "none" /\ m3Run' = 0
  /\ writes' = writes \cup {Delete}
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, stoppedCbs, failedCbs, resumers, retries,
                 starting, online, crashes>>

(* ---- Plain stream resume (non-denied or paused/cancelled/waiting) ---- *)
TapResume(k) ==
  /\ Shown /\ run < MaxRun /\ state \in Resumable /\ ~(state = "failed" /\ failKind = "denied")
  /\ ~\E x \in resumers : x.id = k
  /\ resumers' = resumers \cup {[id |-> k, startRun |-> run]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, retries, writes, starting, removed, online, crashes>>

DirectResume(x) == \* synchronized(lockOf(id)): check startRun & canResume, bump run, apply DOWNLOADING, resumeStream(run)
  /\ x \in resumers
  /\ resumers' = resumers \ {x}
  /\ IF run = x.startRun /\ state \in Resumable /\ run < MaxRun
     THEN /\ state' = "downloading" /\ failKind' = "none" /\ run' = run + 1
          /\ writes' = writes \cup {Now}
          /\ m3State' = "downloading" /\ m3Run' = run + 1 /\ m3Addr' = mem
     ELSE UNCHANGED <<state, failKind, run, writes, m3State, m3Run, m3Addr>>
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, stoppedCbs, failedCbs, retries, starting, removed, online, crashes>>

(* ---- Denied stream Try again (retryDeniedStream) ---- *)
TapRetryDenied(k) ==
  /\ Shown /\ run < MaxRun /\ state = "failed" /\ failKind = "denied"
  /\ ~\E r \in retries : r.id = k
  /\ retries' = retries \cup {[id |-> k, startRun |-> run, myRun |-> 0, phase |-> "take", fresh |-> FALSE]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, writes, starting, removed, online, crashes>>

RetryTake(r) == \* synchronized(lockOf(t.id)): check startRun & canResume, apply DOWNLOADING, bump run
  /\ r \in retries /\ r.phase = "take"
  /\ IF run = r.startRun /\ state \in Resumable /\ run < MaxRun
     THEN /\ state' = "downloading" /\ failKind' = "none" /\ run' = run + 1
          /\ retries' = (retries \ {r}) \cup {[r EXCEPT !.phase = "lookup", !.myRun = run + 1]}
     ELSE /\ retries' = retries \ {r}
          /\ UNCHANGED <<state, failKind, run>>
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr, stoppedCbs, failedCbs,
                 resumers, writes, starting, removed, online, crashes>>

RetryLookup(r, gotFresh) == \* relookup?.findStream(source), then withRun(t.id, run) { apply fresh if present }
  /\ r \in retries /\ r.phase = "lookup"
  /\ IF StillRunning(r.myRun)
     THEN /\ mem' = IF gotFresh THEN "fresh" ELSE mem
          /\ retries' = (retries \ {r}) \cup {[r EXCEPT !.phase = "persist", !.fresh = gotFresh]}
     ELSE \* Superseded: return immediately without changing state (no PAUSED fallback)
          /\ retries' = retries \ {r}
          /\ UNCHANGED mem
  /\ UNCHANGED <<state, failKind, run, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, writes, starting, removed, online, crashes>>

RetryPersist(r) == \* Unconditional persist(t.id) (reads live state) before starting Media3, even when fresh == null
  /\ r \in retries /\ r.phase = "persist" /\ ~Writing
  /\ IF db # "none" /\ state # "removed"
     THEN /\ db' = mem /\ dbState' = state /\ dbFailKind' = failKind
     ELSE UNCHANGED <<db, dbState, dbFailKind>>
  /\ retries' = (retries \ {r}) \cup {[r EXCEPT !.phase = "start"]}
  /\ UNCHANGED <<state, failKind, run, mem, m3State, m3Run, m3Addr, stoppedCbs, failedCbs,
                 resumers, writes, starting, removed, online, crashes>>

RetryStart(r) == \* withRun(t.id, run) { sd.startStreamDownload(..., run = run) }
  /\ r \in retries /\ r.phase = "start"
  /\ retries' = retries \ {r}
  /\ IF StillRunning(r.myRun)
     THEN /\ m3State' = "downloading" /\ m3Run' = r.myRun /\ m3Addr' = mem
     ELSE UNCHANGED <<m3State, m3Run, m3Addr>>
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, stoppedCbs, failedCbs,
                 resumers, writes, starting, removed, online, crashes>>

(* ---- Room serialized writes ---- *)
Snap(w) ==
  /\ w \in writes /\ w.kind = "now" /\ ~Writing
  /\ writes' = IF state = "removed" THEN writes \ {w} ELSE (writes \ {w}) \cup {Copy}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, m3State, m3Run, m3Addr,
                 stoppedCbs, failedCbs, resumers, retries, starting, removed, online, crashes>>

DbWrite(w) ==
  /\ w \in writes /\ w.kind # "now" /\ writes' = writes \ {w}
  /\ db' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.addr
  /\ dbState' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.st
  /\ dbFailKind' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.fk
  /\ UNCHANGED <<state, failKind, run, mem, m3State, m3Run, m3Addr, stoppedCbs, failedCbs,
                 resumers, retries, starting, removed, online, crashes>>

(* ---- Process death & restore() reconciliation ---- *)
Crash ==
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1
  /\ LET restoredState == IF db = "none" THEN "removed"
                          ELSE IF dbState = "downloading" THEN "paused"
                          ELSE dbState
         restoredFail  == IF db = "none" \/ dbState # "failed" THEN "none" ELSE dbFailKind
         reconciledM3  == IF db = "none" THEN "none"
                          ELSE IF restoredState \in Resumable /\ m3State = "downloading"
                          THEN "stopped"
                          ELSE m3State
     IN /\ state' = restoredState
        /\ failKind' = restoredFail
        /\ mem' = IF db = "none" THEN mem ELSE db
        /\ dbState' = IF db = "none" THEN "none" ELSE restoredState
        /\ dbFailKind' = IF db = "none" THEN "none" ELSE restoredFail
        /\ m3State' = reconciledM3
        /\ m3Addr' = IF reconciledM3 = "none" THEN "none" ELSE m3Addr
        /\ m3Run' = IF reconciledM3 = "none" THEN 0 ELSE m3Run
        /\ run' = 0 /\ stoppedCbs' = {} /\ failedCbs' = {}
        /\ resumers' = {} /\ retries' = {} /\ writes' = {}
        /\ starting' = "over" /\ removed' = FALSE
  /\ UNCHANGED <<db, online>>

Step ==
  \/ Insert \/ StartFirst
  \/ \E denied \in BOOLEAN : Media3Fail(denied)
  \/ Media3Complete
  \/ \E c \in failedCbs : OnStreamFailed(c)
  \/ \E c \in stoppedCbs : OnStreamPaused(c)
  \/ GoOffline \/ GoOnline \/ StreamWaitForNetwork \/ StreamNativeResume \/ ResumeWaiting
  \/ Pause \/ Cancel \/ Remove
  \/ \E k \in 1..2 : TapResume(k) \/ TapRetryDenied(k)
  \/ \E x \in resumers : DirectResume(x)
  \/ \E r \in retries : RetryTake(r) \/ (\E b \in BOOLEAN : RetryLookup(r, b)) \/ RetryPersist(r) \/ RetryStart(r)
  \/ \E w \in writes : Snap(w) \/ DbWrite(w)
  \/ Crash

(* ---- Invariants ---- *)
PauseStands == state = "paused" => m3State # "downloading"
CancelStands == state = "cancelled" => m3State # "downloading"
NoFailedActiveStream == state = "failed" => m3State # "downloading"
NoHiddenTransfer == state \in {"paused", "cancelled", "failed", "done", "removed"} => m3State # "downloading"
NeverStuck ==
  (state = "downloading" /\ starting = "over") =>
    (m3State = "downloading" \/
     (\E c \in failedCbs : c.run = run) \/
     (\E r \in retries : r.phase \in {"lookup", "persist", "start"} /\ r.myRun = run))
ResumeMatchesStartRun ==
  \A r \in retries : r.phase \in {"lookup", "persist", "start"} => r.myRun = r.startRun + 1
RemovedStaysGone == (removed /\ writes = {} /\ starting = "over") => (db = "none" /\ m3State = "none")
StreamDbNotFailedWhileMedia3Active ==
  (m3State = "downloading" /\ writes = {} /\ db # "none") => dbState # "failed"

RunBound == run <= MaxRun
=============================================================================

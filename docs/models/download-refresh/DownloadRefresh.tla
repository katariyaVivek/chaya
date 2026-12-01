------------------------------ MODULE DownloadRefresh ------------------------------
(* One looked-up download on the phone (PR #169's DownloadManager): its runs, transfers, the refresh after a 403,
   pause, resume and Try again (tapped twice), Room writes, and the app being killed at any point.
   One track only; "old" and "fresh" are two different files, the worst case. *)
EXTENDS Naturals, FiniteSets

CONSTANTS MaxRun, MaxCrashes

VARIABLES state,     \* "downloading" | "paused" | "failed" | "done"
          run,       \* runOf(id): 0 until the first pause or resume
          mem,       \* the address (and identity) the task holds in memory
          db,        \* the address stored in Room
          disk,      \* what the partial file holds: "none" | "old" | "fresh" | "mixed"
          xfers,     \* transfers running: [run, addr]
          cbs,       \* runs whose transfer was refused and whose callback has not run yet
          refreshes, \* refreshAddresses in flight
          resumers,  \* resumeDownload coroutines in flight
          handover,  \* fresh addresses published in memory, not yet stored
          refreshed, \* the one automatic refresh of this run is used
          dbWrite,   \* a write of the in-memory task to Room is queued
          crashes

vars == <<state, run, mem, db, disk, xfers, cbs, refreshes, resumers, handover, refreshed, dbWrite, crashes>>

Resumable == {"paused", "failed"}

Init == /\ state = "downloading" /\ run = 0
        /\ mem = "old" /\ db = "old" /\ disk = "none"
        /\ xfers = {[run |-> 0, addr |-> "old"]}
        /\ cbs = {} /\ refreshes = {} /\ resumers = {}
        /\ handover = FALSE /\ refreshed = FALSE /\ dbWrite = FALSE /\ crashes = 0

StillRunning(r) == run = r /\ state = "downloading"
\* HttpDownloader.start: transfers.put(taskId, ...)?.cancel() -- a new transfer replaces the one before it
Started(r, a) == {[run |-> r, addr |-> a]}
Appended(d, a) == IF d = "none" \/ d = a THEN a ELSE "mixed"

(* ---- the site ---- *)
Write(t) == /\ t \in xfers
            /\ disk' = Appended(disk, t.addr)
            /\ UNCHANGED <<state, run, mem, db, xfers, cbs, refreshes, resumers, handover, refreshed, dbWrite, crashes>>

Refused(t) == /\ t \in xfers
              /\ xfers' = xfers \ {t}
              /\ cbs' = cbs \cup {t.run}
              /\ UNCHANGED <<state, run, mem, db, disk, refreshes, resumers, handover, refreshed, dbWrite, crashes>>

Finish(t) == /\ t \in xfers /\ disk = t.addr          \* completeTask: no run check
             /\ state' = "done" /\ xfers' = xfers \ {t} /\ refreshed' = FALSE /\ dbWrite' = TRUE
             /\ UNCHANGED <<run, mem, db, disk, cbs, refreshes, resumers, handover, crashes>>

(* ---- transferFailed(id, run, error) ---- *)
Callback(r) ==
  /\ r \in cbs
  /\ cbs' = cbs \ {r}
  /\ IF run # r
     THEN UNCHANGED <<state, run, mem, db, disk, xfers, refreshes, resumers, handover, refreshed, dbWrite, crashes>>
     ELSE IF refreshed
     THEN /\ state' = IF StillRunning(r) THEN "failed" ELSE state          \* failRun: RefusedAgain
          /\ dbWrite' = (dbWrite \/ StillRunning(r))
          /\ UNCHANGED <<run, mem, db, disk, xfers, refreshes, resumers, handover, refreshed, crashes>>
     ELSE /\ refreshed' = TRUE
          /\ refreshes' = refreshes \cup {[run |-> r, phase |-> "lookup", retry |-> FALSE, addr |-> mem, keep |-> TRUE]}
          /\ UNCHANGED <<state, run, mem, db, disk, xfers, resumers, handover, dbWrite, crashes>>

(* ---- refreshAddresses(t, run) ---- *)
LookupAnswers(f, found) ==   \* the lookup returns; then the stillRunning check and the byte check
  /\ f \in refreshes /\ f.phase = "lookup"
  /\ IF ~StillRunning(f.run)
     THEN /\ refreshes' = refreshes \ {f}
          /\ UNCHANGED <<state, run, mem, db, disk, xfers, cbs, resumers, handover, refreshed, dbWrite, crashes>>
     ELSE IF ~found
     THEN /\ refreshes' = refreshes \ {f}
          /\ IF f.retry
             THEN /\ xfers' = Started(f.run, f.addr)   \* Unavailable: withRun { transfer(resumed) }
                  /\ UNCHANGED <<state, dbWrite>>
             ELSE /\ state' = "failed" /\ dbWrite' = TRUE                      \* Unavailable: failRun
                  /\ UNCHANGED xfers
          /\ UNCHANGED <<run, mem, db, disk, cbs, resumers, handover, refreshed, crashes>>
     ELSE /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "checked", !.keep = (disk \in {"none", "fresh"})]}
          /\ UNCHANGED <<state, run, mem, db, disk, xfers, cbs, resumers, handover, refreshed, dbWrite, crashes>>

Publish(f) ==   \* withRun: discard rejected bytes, apply the fresh task, set the hand-over marker
  /\ f \in refreshes /\ f.phase = "checked"
  /\ IF StillRunning(f.run)
     THEN /\ disk' = IF f.keep THEN disk ELSE "none"
          /\ mem' = "fresh" /\ handover' = TRUE
          /\ refreshed' = (refreshed \/ f.retry)
          /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "published"]}
     ELSE /\ refreshes' = refreshes \ {f}
          /\ UNCHANGED <<disk, mem, handover, refreshed>>
  /\ UNCHANGED <<state, run, db, xfers, cbs, resumers, dbWrite, crashes>>

Store(f) ==     \* dao.update(find(id)), then the marker is completed
  /\ f \in refreshes /\ f.phase = "published"
  /\ db' = mem /\ handover' = FALSE
  /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "stored"]}
  /\ UNCHANGED <<state, run, mem, disk, xfers, cbs, resumers, refreshed, dbWrite, crashes>>

StartFresh(f) == \* withRun { transfer(find(id)) }
  /\ f \in refreshes /\ f.phase = "stored"
  /\ refreshes' = refreshes \ {f}
  /\ xfers' = IF StillRunning(f.run) THEN Started(f.run, mem) ELSE xfers
  /\ UNCHANGED <<state, run, mem, db, disk, cbs, resumers, handover, refreshed, dbWrite, crashes>>

(* ---- the person ---- *)
Pause == /\ state = "downloading"
         /\ run' = run + 1 /\ xfers' = {} /\ state' = "paused" /\ dbWrite' = TRUE
         /\ UNCHANGED <<mem, db, disk, cbs, refreshes, resumers, handover, refreshed, crashes>>

TapResume(k) ==  \* resumeDownload: canResume checked, a coroutine launched; Try again when FAILED
  /\ state \in Resumable
  /\ ~\E x \in resumers : x.id = k
  /\ resumers' = resumers \cup {[id |-> k, phase |-> "await", retry |-> (state = "failed"), addr |-> mem, myRun |-> 0]}
  /\ UNCHANGED <<state, run, mem, db, disk, xfers, cbs, refreshes, handover, refreshed, dbWrite, crashes>>

ResumeTake(x) == \* resumeEngineTask: under lockOf(id), check canResume, apply DOWNLOADING and newRun as one step
  /\ x \in resumers /\ x.phase = "await" /\ ~handover
  /\ IF state \in Resumable
     THEN /\ state' = "downloading" /\ run' = run + 1 /\ refreshed' = FALSE
          /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "ran", !.addr = mem, !.myRun = run + 1]}
     ELSE /\ resumers' = resumers \ {x}
          /\ UNCHANGED <<state, run, refreshed>>
  /\ UNCHANGED <<mem, db, disk, xfers, cbs, refreshes, handover, dbWrite, crashes>>

ResumeGo(x) ==   \* Try again looks up first; Resume transfers within its run
  /\ x \in resumers /\ x.phase = "ran"
  /\ resumers' = resumers \ {x}
  /\ IF x.retry
     THEN /\ refreshes' = refreshes \cup {[run |-> x.myRun, phase |-> "lookup", retry |-> TRUE, addr |-> x.addr, keep |-> TRUE]}
          /\ UNCHANGED xfers
     ELSE /\ xfers' = IF StillRunning(x.myRun) THEN Started(x.myRun, x.addr) ELSE xfers
          /\ UNCHANGED refreshes
  /\ UNCHANGED <<state, run, mem, db, disk, cbs, handover, refreshed, dbWrite, crashes>>

(* ---- Room, and Android ending the app ---- *)
DbWrite == /\ dbWrite /\ db' = mem /\ dbWrite' = FALSE
           /\ UNCHANGED <<state, run, mem, disk, xfers, cbs, refreshes, resumers, handover, refreshed, crashes>>

Crash == /\ crashes < MaxCrashes /\ crashes' = crashes + 1
         /\ mem' = db                                          \* restore() reads Room
         /\ state' = IF state = "downloading" THEN "paused" ELSE state
         /\ run' = 0 /\ xfers' = {} /\ cbs' = {} /\ refreshes' = {} /\ resumers' = {}
         /\ handover' = FALSE /\ refreshed' = FALSE /\ dbWrite' = FALSE
         /\ UNCHANGED <<db, disk>>

Next == \/ \E t \in xfers : Write(t) \/ Refused(t) \/ Finish(t)
        \/ \E r \in cbs : Callback(r)
        \/ \E f \in refreshes : (\E b \in BOOLEAN : LookupAnswers(f, b)) \/ Publish(f) \/ Store(f) \/ StartFresh(f)
        \/ Pause
        \/ \E k \in 1..2 : TapResume(k)
        \/ \E x \in resumers : ResumeTake(x) \/ ResumeGo(x)
        \/ DbWrite
        \/ Crash

(* ---- the rules ---- *)
NeverMixed       == disk # "mixed"                    \* a file never holds bytes of two files
PauseStands      == state # "downloading" => xfers = {} \* paused, failed or done: nothing is fetched
OneTransfer      == Cardinality(xfers) <= 1
DiskMatchesStore == disk \in {"none", db}             \* a restart resumes these bytes from the stored address

RunBound == run <= MaxRun
=============================================================================

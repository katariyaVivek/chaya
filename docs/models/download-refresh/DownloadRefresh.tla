------------------------------ MODULE DownloadRefresh ------------------------------
(* One looked-up download on the phone (DownloadManager): its first store, its runs and transfers, the refresh after
   a 403, pause, resume and Try again (tapped twice), removal, Room writes (address and state), two-phase completion
   (commit COMPLETED in memory, persist to Room before deleting intermediate tracks, then async gallery export), and
   the app being killed at any point.
   Tracks is {"pic"} for a single file, or {"pic", "snd"} for a picture and a sound fetched one after the other into
   ".part" files, each renamed once whole, then joined. "old" and "fresh" are two different files, the worst case. *)
EXTENDS Naturals, FiniteSets

CONSTANTS MaxRun, MaxCrashes, Tracks

TwoTracks == "snd" \in Tracks

VARIABLES state,      \* "downloading" | "paused" | "failed" | "done" | "removed"
          run,        \* runOf(id): 0 until the first pause, resume or removal
          mem,        \* the address (and identity) the task holds in memory
          db,         \* the address stored in Room, or "none" while there is no row
          dbState,    \* the state stored in Room: "none" | "downloading" | "paused" | "failed" | "done"
          disk,       \* per track, what its bytes are: "none" | "old" | "fresh" | "mixed"
          full,       \* per track, every byte of the file its bytes belong to is there
          whole,      \* per track, its ".part" has been renamed to the whole file (picture.exists())
          xfers,      \* transfers running: [run, tr, addr]
          cbs,        \* runs whose transfer was refused and whose callback has not run yet
          done,       \* success callbacks of finished transfers not yet run: [run, tr]
          joining,    \* the join under way, or {}: {[run that last asked for it, gen and tracks it read]}
          gen,        \* bumped whenever track files are thrown away (a refresh rejected them, or a removal)
          output,     \* per track, what the finished file was joined from ("none" before a join is kept)
          refreshes,  \* refreshAddresses in flight
          resumers,   \* resumeDownload coroutines in flight
          handover,   \* fresh addresses published in memory, not yet stored
          refreshed,  \* the one automatic refresh of this run is used
          writes,     \* Room writes launched, not landed yet, in any order: persist(id) before it reads the task
                      \* ("now"), persist(id) once it has read it and holds the write lock ("copy"), or the removal
          starting,   \* the first start: "insert" (not stored, not shown), "show" (stored, not shown), "over"
          removed,    \* ghost: the person removed it, and the app has not been restarted since
          crashes,
          completing, \* TRUE between commitCompletedLocked and the awaited persist(id) + cleanup + launchGalleryExport
          exporting,  \* post-commit gallery export coroutine: "none" | "active" | "cancelled"
          gallery,    \* whether a MediaStore entry currently exists in public storage
          exported    \* whether exportedUri is set on the task (and stored in Room)

vars == <<state, run, mem, db, dbState, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes, resumers,
          handover, refreshed, writes, starting, removed, crashes, completing, exporting, gallery, exported>>

Resumable == {"paused", "failed"}
None == [tr \in Tracks |-> "none"]
No == [tr \in Tracks |-> FALSE]
Now == [kind |-> "now", addr |-> "none", st |-> "none"]   \* persist(id): stores the task as it is under rowWrites
Copy == [kind |-> "copy", addr |-> mem, st |-> state]     \* what such a write read, on its way to Room
Writing == \E w \in writes : w.kind = "copy"              \* a write holds rowWrites: it has read, not landed
Delete == [kind |-> "delete", addr |-> "none", st |-> "none"]

Init == /\ state = "downloading" /\ run = 0
        /\ mem = "old" /\ db = "none" /\ dbState = "none" /\ disk = None /\ full = No /\ whole = No
        /\ xfers = {} /\ cbs = {} /\ done = {} /\ joining = {} /\ gen = 0 /\ output = None
        /\ refreshes = {} /\ resumers = {}
        /\ handover = FALSE /\ refreshed = FALSE /\ writes = {}
        /\ starting = "insert" /\ removed = FALSE /\ crashes = 0
        /\ completing = FALSE /\ exporting = "none" /\ gallery = FALSE /\ exported = FALSE

StillRunning(r) == run = r /\ state = "downloading"
Appended(d, a) == IF d = "none" \/ d = a THEN a ELSE "mixed"
FinishedFileExists == IF TwoTracks THEN output["pic"] # "none" ELSE disk["pic"] # "none"

(* transfer(t): one file, or runTracks, which reads the task again (find(id)) and works out the next step from which
   files exist. HttpDownloader.start: transfers.put(taskId, ...)?.cancel() -- a new transfer replaces the one before. *)
Next(r, given, w) ==   \* w: which tracks are whole files
  LET a == IF TwoTracks THEN mem ELSE given IN
  IF ~TwoTracks THEN [go |-> {[run |-> r, tr |-> "pic", addr |-> a]}, join |-> FALSE]
  ELSE IF ~w["pic"] THEN [go |-> {[run |-> r, tr |-> "pic", addr |-> a]}, join |-> FALSE]
  ELSE IF ~w["snd"] THEN [go |-> {[run |-> r, tr |-> "snd", addr |-> a]}, join |-> FALSE]
  ELSE [go |-> xfers, join |-> TRUE]
\* joinTracks: a join is started reading the tracks there now, or the one under way carries on, asked for by run r
JoinAsk(r, js) == IF js = {} THEN {[run |-> r, gen |-> gen, reads |-> disk]} ELSE {[j EXCEPT !.run = r] : j \in js}
GoWith(r, given, w, js) == /\ xfers' = Next(r, given, w).go
                           /\ joining' = IF Next(r, given, w).join THEN JoinAsk(r, js) ELSE js
Go(r, given, w) == GoWith(r, given, w, joining)
NoGo == UNCHANGED <<xfers, joining>>

(* ---- startDownload(request): dao.insert, then append (shown) and transfer(task) as one step under lockOf(id) ---- *)
Shown == starting = "over"   \* the person can only pause, resume or remove what is listed

Insert == /\ starting = "insert"
          /\ db' = "old" /\ dbState' = "downloading" /\ starting' = "show"
          /\ UNCHANGED <<state, run, mem, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes, resumers,
                         handover, refreshed, writes, removed, crashes, completing, exporting, gallery, exported>>

StartFirst == \* synchronized(lockOf(id)) { append(task); transfer(task) }
  /\ starting = "show" /\ starting' = "over"
  /\ Go(run, "old", whole)
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, cbs, done, gen, output, refreshes, resumers, handover,
                 refreshed, writes, removed, crashes, completing, exporting, gallery, exported>>

(* ---- the site ---- *)
Write(t) == /\ t \in xfers /\ ~full[t.tr]
            /\ disk' = [disk EXCEPT ![t.tr] = Appended(@, t.addr)]
            /\ UNCHANGED <<state, run, mem, db, dbState, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                           resumers, handover, refreshed, writes, starting, removed, crashes, completing, exporting, gallery,
                           exported>>

Refused(t) == /\ t \in xfers
              /\ xfers' = xfers \ {t}
              /\ cbs' = cbs \cup {t.run}
              /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, done, joining, gen, output, refreshes,
                             resumers, handover, refreshed, writes, starting, removed, crashes, completing, exporting,
                             gallery, exported>>

Finish(t) == \* every byte is there; HttpDownloader calls onComplete(success) after its last cancel check
  /\ t \in xfers /\ disk[t.tr] = t.addr
  /\ xfers' = xfers \ {t} /\ full' = [full EXCEPT ![t.tr] = TRUE]
  /\ done' = done \cup {[run |-> t.run, tr |-> t.tr]}
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, whole, cbs, joining, gen, output, refreshes, resumers, handover,
                 refreshed, writes, starting, removed, crashes, completing, exporting, gallery, exported>>

(* ---- onSuccess: withRun(id, run) under lockOf(id), for both single-file completion and two-track fetchTrack ---- *)
TrackDone(c) ==
  /\ c \in done /\ done' = done \ {c}
  /\ IF ~StillRunning(c.run)
     THEN /\ NoGo /\ UNCHANGED <<state, writes, whole, refreshed, completing>>
     ELSE IF ~TwoTracks
     THEN /\ state' = "done" /\ refreshed' = FALSE /\ completing' = TRUE
          /\ NoGo /\ UNCHANGED <<writes, whole>>
     ELSE IF whole[c.tr] \/ disk[c.tr] = "none"
     THEN /\ state' = "failed" /\ writes' = writes \cup {Now} /\ NoGo  \* no ".part" to rename: failTask
          /\ UNCHANGED <<whole, refreshed, completing>>
     ELSE /\ whole' = [whole EXCEPT ![c.tr] = TRUE]
          /\ Go(c.run, mem, whole')
          /\ UNCHANGED <<state, writes, refreshed, completing>>
  /\ UNCHANGED <<run, mem, db, dbState, disk, full, cbs, gen, output, refreshes, resumers, handover, starting, removed,
                 crashes, exporting, gallery, exported>>

Join == \* joinNow, then under lockOf(id): keep the result only for the run that last asked for the join and only if the
        \* tracks it read are still there (same gen); commit COMPLETED in memory first, keeping tracks until persist lands
  /\ \E j \in joining :
       IF StillRunning(j.run) /\ j.gen = gen
       THEN /\ state' = "done" /\ refreshed' = FALSE /\ output' = j.reads /\ completing' = TRUE
            /\ joining' = {} /\ UNCHANGED <<xfers, writes>>
       ELSE IF StillRunning(j.run)
       THEN /\ GoWith(j.run, mem, whole, {})           \* runTracks: join what is there now
            /\ UNCHANGED <<state, writes, refreshed, output, completing>>
       ELSE /\ joining' = {} /\ UNCHANGED <<xfers, state, writes, refreshed, output, completing>>
  /\ UNCHANGED <<run, mem, db, dbState, disk, full, whole, cbs, done, gen, refreshes, resumers, handover, starting,
                 removed, crashes, exporting, gallery, exported>>

CompletePersist == \* awaited persist(id) after commitCompletedLocked, then intermediate cleanup and launchGalleryExport
  /\ completing /\ ~Writing
  /\ completing' = FALSE
  /\ IF state = "done" /\ db # "none"
     THEN /\ db' = mem /\ dbState' = "done"
          /\ disk' = IF TwoTracks THEN None ELSE disk
          /\ full' = IF TwoTracks THEN No ELSE full
          /\ whole' = IF TwoTracks THEN No ELSE whole
          /\ exporting' = IF ~exported /\ exporting = "none" THEN "active" ELSE exporting
     ELSE UNCHANGED <<db, dbState, disk, full, whole, exporting>>
  /\ UNCHANGED <<state, run, mem, xfers, cbs, done, joining, gen, output, refreshes, resumers, handover, refreshed,
                 writes, starting, removed, crashes, gallery, exported>>

ExportFinish == \* post-commit gallery export returns a MediaStore Uri and checks lockOf(id)
  /\ exporting \in {"active", "cancelled"}
  /\ exporting' = "none"
  /\ IF exporting = "active" /\ state = "done"
     THEN /\ gallery' = TRUE /\ exported' = TRUE
     ELSE /\ gallery' = gallery /\ exported' = exported \* deleted or cancelled: returned Uri is deleted immediately
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                 resumers, handover, refreshed, writes, starting, removed, crashes, completing>>

(* ---- transferFailed(id, run, error) ---- *)
Callback(r) ==
  /\ r \in cbs
  /\ cbs' = cbs \ {r}
  /\ IF run # r
     THEN UNCHANGED <<state, refreshes, refreshed, writes>>
     ELSE IF refreshed
     THEN /\ state' = IF StillRunning(r) THEN "failed" ELSE state          \* failRun: RefusedAgain
          /\ writes' = IF StillRunning(r) THEN writes \cup {Now} ELSE writes
          /\ UNCHANGED <<refreshes, refreshed>>
     ELSE /\ refreshed' = TRUE
          /\ refreshes' = refreshes \cup {[run |-> r, phase |-> "lookup", retry |-> FALSE, addr |-> mem, keep |-> No]}
          /\ UNCHANGED <<state, writes>>
  /\ UNCHANGED <<run, mem, db, dbState, disk, full, whole, xfers, done, joining, gen, output, resumers, handover,
                 starting, removed, crashes, completing, exporting, gallery, exported>>

(* ---- refreshAddresses(t, run) ---- *)
LookupAnswers(f, found) ==   \* the lookup returns; then the stillRunning check and, per track, the byte check
  /\ f \in refreshes /\ f.phase = "lookup"
  /\ IF ~StillRunning(f.run)
     THEN /\ refreshes' = refreshes \ {f}
          /\ UNCHANGED <<state, xfers, joining, writes>>
     ELSE IF ~found
     THEN /\ refreshes' = refreshes \ {f}
          /\ IF f.retry
             THEN /\ Go(f.run, f.addr, whole)                 \* Unavailable: withRun { transfer(resumed) }
                  /\ UNCHANGED <<state, writes>>
             ELSE /\ state' = "failed" /\ writes' = writes \cup {Now}          \* Unavailable: failRun
                  /\ NoGo
     ELSE /\ refreshes' = (refreshes \ {f}) \cup
                {[f EXCEPT !.phase = "checked", !.keep = [tr \in Tracks |-> disk[tr] \in {"none", "fresh"}]]}
          /\ UNCHANGED <<state, xfers, joining, writes>>
  /\ UNCHANGED <<gen, output, run, mem, db, dbState, disk, full, whole, cbs, done, resumers, handover, refreshed,
                 starting, removed, crashes, completing, exporting, gallery, exported>>

Publish(f) ==   \* withRun: discard each rejected track (its whole file and its part), apply the fresh task, mark it
  /\ f \in refreshes /\ f.phase = "checked"
  /\ IF StillRunning(f.run)
     THEN /\ disk' = [tr \in Tracks |-> IF f.keep[tr] THEN disk[tr] ELSE "none"]
          /\ full' = [tr \in Tracks |-> f.keep[tr] /\ full[tr]]
          /\ whole' = [tr \in Tracks |-> f.keep[tr] /\ whole[tr]]
          /\ mem' = "fresh" /\ handover' = TRUE
          /\ gen' = IF \E tr \in Tracks : ~f.keep[tr] THEN gen + 1 ELSE gen
          /\ refreshed' = (refreshed \/ f.retry)
          /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "published"]}
     ELSE /\ refreshes' = refreshes \ {f}
          /\ UNCHANGED <<disk, full, whole, mem, handover, refreshed, gen>>
  /\ UNCHANGED <<state, run, db, dbState, xfers, cbs, done, joining, output, resumers, writes, starting, removed,
                 crashes, completing, exporting, gallery, exported>>

Store(f) ==     \* persist(id), waited for, then the marker is completed
  /\ f \in refreshes /\ f.phase = "published" /\ ~Writing
  /\ IF db # "none" /\ state # "removed"
     THEN /\ db' = mem /\ dbState' = state
     ELSE UNCHANGED <<db, dbState>>
  /\ handover' = FALSE
  /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "stored"]}
  /\ UNCHANGED <<state, run, mem, disk, full, whole, xfers, cbs, done, joining, gen, output, resumers, refreshed, writes,
                 starting, removed, crashes, completing, exporting, gallery, exported>>

StartFresh(f) == \* withRun { transfer(find(id)) }
  /\ f \in refreshes /\ f.phase = "stored"
  /\ refreshes' = refreshes \ {f}
  /\ IF StillRunning(f.run) THEN Go(f.run, mem, whole) ELSE NoGo
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, cbs, done, gen, output, resumers, handover, refreshed,
                 writes, starting, removed, crashes, completing, exporting, gallery, exported>>

(* ---- the person ---- *)
Pause == /\ Shown /\ state = "downloading"
         /\ run' = run + 1 /\ xfers' = {} /\ state' = "paused" /\ writes' = writes \cup {Now}
         /\ UNCHANGED <<mem, db, dbState, disk, full, whole, cbs, done, joining, gen, output, refreshes, resumers,
                        handover, refreshed, starting, removed, crashes, completing, exporting, gallery, exported>>

Remove == \* deleteTask: a new run, cancel transfer & in-flight gallery export, delete files & exportedUri, delete row
  /\ Shown /\ state # "removed"
  /\ state' = "removed" /\ run' = run + 1 /\ xfers' = {} /\ writes' = writes \cup {Delete} /\ removed' = TRUE
  /\ disk' = None /\ full' = No /\ whole' = No /\ gen' = gen + 1 /\ output' = None
  /\ exporting' = IF exporting = "active" THEN "cancelled" ELSE exporting
  /\ gallery' = IF exported THEN FALSE ELSE gallery
  /\ exported' = FALSE
  /\ UNCHANGED <<mem, db, dbState, cbs, done, joining, refreshes, resumers, handover, refreshed, starting, crashes,
                 completing>>

TapResume(k) ==  \* resumeDownload: canResume checked, a coroutine launched; Try again when FAILED
  /\ Shown /\ state \in Resumable
  /\ ~\E x \in resumers : x.id = k
  /\ resumers' = resumers \cup {[id |-> k, phase |-> "await", retry |-> (state = "failed"), addr |-> mem, myRun |-> 0]}
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                 handover, refreshed, writes, starting, removed, crashes, completing, exporting, gallery, exported>>

ResumeAwait(x) == \* takeForResume: handovers[id]?.await(), outside the lock
  /\ x \in resumers /\ x.phase = "await" /\ ~handover
  /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "take"]}
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                 handover, refreshed, writes, starting, removed, crashes, completing, exporting, gallery, exported>>

ResumeTake(x) == \* then under lockOf(id): not resumable, it stops; addresses handed over since the wait send it back to
                 \* wait; otherwise it is marked downloading, a run begins, and Room is told (persist), as one step
  /\ x \in resumers /\ x.phase = "take"
  /\ IF state \notin Resumable
     THEN /\ resumers' = resumers \ {x}
          /\ UNCHANGED <<state, run, refreshed, writes>>
     ELSE IF handover
     THEN /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "await"]}
          /\ UNCHANGED <<state, run, refreshed, writes>>
     ELSE /\ state' = "downloading" /\ run' = run + 1 /\ refreshed' = FALSE /\ writes' = writes \cup {Now}
          /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "ran", !.addr = mem, !.myRun = run + 1]}
  /\ UNCHANGED <<mem, db, dbState, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes, handover,
                 starting, removed, crashes, completing, exporting, gallery, exported>>

ResumeGo(x) ==   \* Try again looks up first; Resume transfers within its run
  /\ x \in resumers /\ x.phase = "ran"
  /\ resumers' = resumers \ {x}
  /\ IF x.retry
     THEN /\ refreshes' = refreshes \cup {[run |-> x.myRun, phase |-> "lookup", retry |-> TRUE, addr |-> x.addr, keep |-> No]}
          /\ NoGo
     ELSE /\ IF StillRunning(x.myRun) THEN Go(x.myRun, x.addr, whole) ELSE NoGo
          /\ UNCHANGED refreshes
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, cbs, done, gen, output, handover, refreshed, writes,
                 starting, removed, crashes, completing, exporting, gallery, exported>>

(* ---- Room, and Android ending the app ---- *)
Snap(w) == \* persist(id): under its lock, one write at a time, the task is read (find(id)); a removed task is skipped
  /\ w \in writes /\ w.kind = "now" /\ ~Writing
  /\ writes' = IF state = "removed" THEN writes \ {w} ELSE (writes \ {w}) \cup {Copy}
  /\ UNCHANGED <<state, run, mem, db, dbState, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                 resumers, handover, refreshed, starting, removed, crashes, completing, exporting, gallery, exported>>

DbWrite(w) == \* dao.update or dao.delete lands; an update of a row that is not there changes nothing
  /\ w \in writes /\ w.kind # "now" /\ writes' = writes \ {w}
  /\ db' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.addr
  /\ dbState' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.st
  /\ UNCHANGED <<state, run, mem, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes, resumers,
                 handover, refreshed, starting, removed, crashes, completing, exporting, gallery, exported>>

Crash == \* Android kills the app; restore() reads Room (db, dbState), moves active rows to PAUSED, cleans leftover
         \* work files for completed rows, and launches pending gallery export when the finished file exists.
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1
  /\ mem' = IF db = "none" THEN mem ELSE db
  /\ state' = IF db = "none" THEN "removed"
              ELSE IF dbState = "downloading" THEN "paused" ELSE dbState
  /\ dbState' = IF db = "none" THEN "none"
                ELSE IF dbState = "downloading" THEN "paused" ELSE dbState
  /\ disk' = IF db # "none" /\ dbState = "done" /\ TwoTracks THEN None ELSE disk
  /\ full' = IF db # "none" /\ dbState = "done" /\ TwoTracks THEN No ELSE full
  /\ whole' = IF db # "none" /\ dbState = "done" /\ TwoTracks THEN No ELSE whole
  /\ exporting' = IF db # "none" /\ dbState = "done" /\ ~exported /\ FinishedFileExists THEN "active" ELSE "none"
  /\ run' = 0 /\ xfers' = {} /\ cbs' = {} /\ done' = {} /\ joining' = {}
  /\ refreshes' = {} /\ resumers' = {}
  /\ handover' = FALSE /\ refreshed' = FALSE /\ writes' = {} /\ starting' = "over" /\ removed' = FALSE
  /\ completing' = FALSE
  /\ UNCHANGED <<db, gen, output, gallery, exported>>

Step == \/ Insert \/ StartFirst
        \/ \E t \in xfers : Write(t) \/ Refused(t) \/ Finish(t)
        \/ \E c \in done : TrackDone(c)
        \/ Join
        \/ CompletePersist
        \/ ExportFinish
        \/ \E r \in cbs : Callback(r)
        \/ \E f \in refreshes : (\E b \in BOOLEAN : LookupAnswers(f, b)) \/ Publish(f) \/ Store(f) \/ StartFresh(f)
        \/ Pause \/ Remove
        \/ \E k \in 1..2 : TapResume(k)
        \/ \E x \in resumers : ResumeAwait(x) \/ ResumeTake(x) \/ ResumeGo(x)
        \/ \E w \in writes : Snap(w) \/ DbWrite(w)
        \/ Crash

(* ---- the rules ---- *)
NeverMixed       == \A tr \in Tracks : disk[tr] # "mixed"        \* a file never holds bytes of two files
PauseStands      == state # "downloading" => xfers = {}          \* paused, failed, done or removed: nothing is fetched
OneTransfer      == Cardinality(xfers) <= 1
DiskMatchesStore == \A tr \in Tracks : disk[tr] \in {"none", db} \* a restart resumes these bytes from the stored address
WholeIsWhole     == \A tr \in Tracks : whole[tr] => full[tr]     \* a track is renamed whole only once all of it is there
RemovedStaysGone == (removed /\ writes = {} /\ starting = "over") => db = "none" \* a removed download does not come back
\* A finished download's file is joined from the tracks of the address it holds (whenever the finished file is on disk).
JoinedIsCurrent  == (TwoTracks /\ state = "done" /\ FinishedFileExists) => \A tr \in Tracks : output[tr] = mem

\* A downloading download always has something under way that will move it on: never stuck on "Joining" or "Fetching".
NeverStuck       == (state = "downloading" /\ starting = "over") =>
                      (xfers # {} \/ done # {} \/ joining # {} \/ cbs # {} \/ refreshes # {} \/ \E x \in resumers : x.phase = "ran")

\* Intermediate tracks are never deleted before COMPLETED is persisted in Room.
ArtifactsKeptUntilPersisted ==
  (TwoTracks /\ state = "done" /\ dbState # "done") => \A tr \in Tracks : whole[tr] /\ disk[tr] # "none"

\* Removing a download never leaves a leaked MediaStore gallery entry once any in-flight export settles.
NoLeakedGallery == (removed /\ exporting = "none") => ~gallery

RunBound == run <= MaxRun
=============================================================================

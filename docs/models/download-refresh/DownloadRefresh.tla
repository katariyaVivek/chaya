------------------------------ MODULE DownloadRefresh ------------------------------
(* One looked-up download on the phone (DownloadManager): its first store, its runs and transfers, denied (401/403)
   versus non-denied (network/500/CouldNotCombine) failures, gated retry relookups and join-only retries, atomic
   run-bound refresh claiming, same-run metadata updates (such as subtitlePipeline) during in-flight refreshes, pause,
   resume and Try again (tapped twice), removal, Room writes (address, state, error kind, metadata), two-phase
   completion (commit COMPLETED in memory, persist to Room before deleting intermediate tracks, then async gallery
   export), and the app being killed at any point.
   Tracks is {"pic"} for a single file, or {"pic", "snd"} for a picture and a sound fetched one after the other into
   ".part" files, each renamed once whole, then joined. "old" and "fresh" are two different files, the worst case. *)
EXTENDS Integers, FiniteSets

CONSTANTS MaxRun, MaxCrashes, Tracks

TwoTracks == "snd" \in Tracks
NoRun == -1

VARIABLES state,        \* "downloading" | "waiting" | "paused" | "failed" | "done" | "removed"
          failKind,     \* "none" | "denied" | "other" (only non-"none" when state = "failed")
          run,          \* runOf(id): 0 until the first pause, cancel, resume or removal
          mem,          \* the address (and identity) the task holds in memory
          db,           \* the address stored in Room, or "none" while there is no row
          dbState,      \* the state stored in Room: "none" | "downloading" | "waiting" | "paused" | "failed" | "done"
          dbFailKind,   \* the failure kind stored in Room: "none" | "denied" | "other"
          disk,         \* per track, what its bytes are: "none" | "old" | "fresh" | "mixed"
          full,         \* per track, every byte of the file its bytes belong to is there
          whole,        \* per track, its ".part" has been renamed to the whole file (picture.exists())
          xfers,        \* transfers running: [run, tr, addr]
          cbs,          \* failure callbacks not yet run: [run, denied]
          done,         \* success callbacks of finished transfers not yet run: [run, tr]
          joining,      \* the join under way, or {}: {[run that last asked for it, gen and tracks it read]}
          gen,          \* bumped whenever track files are thrown away (a refresh rejected them, or a removal)
          output,       \* per track, what the finished file was joined from ("none" before a join is kept)
          refreshes,    \* refreshAddresses in flight
          resumers,     \* resumeDownload coroutines in flight
          handover,     \* fresh addresses published in memory, not yet stored
          refreshedRun, \* run ID that claimed this download's one automatic refresh, or NoRun (-1)
          writes,       \* Room writes launched, not landed yet, in any order: persist(id) before it reads the task
                        \* ("now"), persist(id) once it has read it and holds the write lock ("copy"), or the removal
          starting,     \* the first start: "insert" (not stored, not shown), "show" (stored, not shown), "over"
          removed,      \* ghost: the person removed it, and the app has not been restarted since
          crashes,
          completing,   \* TRUE between commitCompletedLocked and the awaited persist(id) + cleanup + launchGalleryExport
          exporting,    \* post-commit gallery export coroutine: "none" | "active" | "cancelled"
          gallery,      \* whether a MediaStore entry currently exists in public storage
          exported,     \* whether exportedUri is set on the task (and stored in Room)
          meta,         \* same-run metadata (e.g. subtitlePipeline): 0 | 1
          dbMeta,       \* metadata stored in Room: 0 | 1
          metaSet,      \* ghost: same-run metadata was updated since start/restore and task has not been removed
          retries,      \* scheduled run-bound multi-step continuations (e.g. archive retry timers / listing callbacks)
          retiring,     \* cancelled transfers whose I/O writers have not yet closed their files and exited
          pendingDelete \* TRUE after Remove until retiring = {} and DeleteCleanup deletes files and enqueues Delete

vars == <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
          output, refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes, completing,
          exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

Resumable == {"paused", "failed", "waiting"}
None == [tr \in Tracks |-> "none"]
No == [tr \in Tracks |-> FALSE]
Now == [kind |-> "now", addr |-> "none", st |-> "none", fk |-> "none", mt |-> 0]
Copy == [kind |-> "copy", addr |-> mem, st |-> state, fk |-> failKind, mt |-> meta]
Writing == \E w \in writes : w.kind = "copy"              \* a write holds rowWrites: it has read, not landed
Delete == [kind |-> "delete", addr |-> "none", st |-> "none", fk |-> "none", mt |-> 0]

Init == /\ state = "downloading" /\ failKind = "none" /\ run = 0
        /\ mem = "old" /\ db = "none" /\ dbState = "none" /\ dbFailKind = "none"
        /\ disk = None /\ full = No /\ whole = No
        /\ xfers = {} /\ cbs = {} /\ done = {} /\ joining = {} /\ gen = 0 /\ output = None
        /\ refreshes = {} /\ resumers = {}
        /\ handover = FALSE /\ refreshedRun = NoRun /\ writes = {}
        /\ starting = "insert" /\ removed = FALSE /\ crashes = 0
        /\ completing = FALSE /\ exporting = "none" /\ gallery = FALSE /\ exported = FALSE
        /\ meta = 0 /\ dbMeta = 0 /\ metaSet = FALSE /\ retries = {}
        /\ retiring = {} /\ pendingDelete = FALSE

StillRunning(r) == run = r /\ state = "downloading"
Appended(d, a) == IF d = "none" \/ d = a THEN a ELSE "mixed"
FinishedFileExists == IF TwoTracks THEN output["pic"] # "none" ELSE disk["pic"] # "none"
HasMissingTrack(w) == \E tr \in Tracks : ~w[tr]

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

(* ---- store-first starters (startDownload, startHttp, startStream, startArchive, addOwnVideo):
        dao.insert finishes before synchronized(lockOf(id)) appends (shown) and starts transfer ---- *)
Shown == starting = "over"   \* the person can only pause, resume or remove what is listed

Insert == /\ starting = "insert"
          /\ db' = "old" /\ dbState' = "downloading" /\ dbFailKind' = "none" /\ dbMeta' = 0 /\ starting' = "show"
          /\ UNCHANGED <<state, failKind, run, mem, disk, full, whole, xfers, cbs, done, joining, gen, output,
                         refreshes, resumers, handover, refreshedRun, writes, removed, crashes, completing, exporting,
                         gallery, exported, meta, metaSet, retries, retiring, pendingDelete>>

StartFirst == \* synchronized(lockOf(id)) { append(task); transfer(task) }
  /\ starting = "show" /\ starting' = "over"
  /\ Go(run, "old", whole)
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, gen, output,
                 refreshes, resumers, handover, refreshedRun, writes, removed, crashes, completing, exporting, gallery,
                 exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

(* ---- the site ---- *)
Write(t) == /\ t \in xfers /\ ~full[t.tr]
            /\ disk' = [disk EXCEPT ![t.tr] = Appended(@, t.addr)]
            /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, full, whole, xfers, cbs, done, joining,
                           gen, output, refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes,
                           completing, exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

RetireWrite(t) == \* cancelled writer still in flight writes its final chunk before closing its file
  /\ t \in retiring /\ ~full[t.tr]
  /\ disk' = [disk EXCEPT ![t.tr] = Appended(@, t.addr)]
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, full, whole, xfers, cbs, done, joining,
                 gen, output, refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes,
                 completing, exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

RetireExit(t) == \* cancelled writer closes its file handles and signals quiescence
  /\ t \in retiring
  /\ retiring' = retiring \ {t}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining,
                 gen, output, refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes,
                 completing, exporting, gallery, exported, meta, dbMeta, metaSet, retries, pendingDelete>>

Refused(t) == /\ t \in xfers
              /\ xfers' = xfers \ {t}
              /\ cbs' = cbs \cup {[run |-> t.run, denied |-> TRUE]}
              /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, done, joining, gen,
                             output, refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes,
                             completing, exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

OtherFail(t) == \* non-denied transfer failure (Network, StorageFull, HTTP 500)
  /\ t \in xfers
  /\ xfers' = xfers \ {t}
  /\ cbs' = cbs \cup {[run |-> t.run, denied |-> FALSE]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, done, joining, gen, output,
                 refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting,
                 gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

Finish(t) == \* every byte is there; HttpDownloader calls onComplete(success) after its last cancel check
  /\ t \in xfers /\ disk[t.tr] = t.addr
  /\ xfers' = xfers \ {t} /\ full' = [full EXCEPT ![t.tr] = TRUE]
  /\ done' = done \cup {[run |-> t.run, tr |-> t.tr]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, whole, cbs, joining, gen, output, refreshes,
                 resumers, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting, gallery,
                 exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

(* ---- onSuccess: withRun(id, run) under lockOf(id), for both single-file completion and two-track fetchTrack ---- *)
TrackDone(c) ==
  /\ c \in done /\ done' = done \ {c}
  /\ IF ~StillRunning(c.run)
     THEN /\ NoGo /\ UNCHANGED <<state, failKind, writes, whole, refreshedRun, completing>>
     ELSE IF ~TwoTracks
     THEN /\ state' = "done" /\ failKind' = "none" /\ refreshedRun' = NoRun /\ completing' = TRUE
          /\ NoGo /\ UNCHANGED <<writes, whole>>
     ELSE IF whole[c.tr] \/ disk[c.tr] = "none"
     THEN /\ state' = "failed" /\ failKind' = "other" /\ writes' = writes \cup {Now} /\ NoGo  \* no ".part" to rename
          /\ UNCHANGED <<whole, refreshedRun, completing>>
     ELSE /\ whole' = [whole EXCEPT ![c.tr] = TRUE]
          /\ Go(c.run, mem, whole')
          /\ UNCHANGED <<state, failKind, writes, refreshedRun, completing>>
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, disk, full, cbs, gen, output, refreshes, resumers, handover,
                 starting, removed, crashes, exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

Join == \* joinNow, then under lockOf(id): keep the result only for the run that last asked for the join and only if the
        \* tracks it read are still there (same gen); commit COMPLETED in memory first, keeping tracks until persist lands
  /\ \E j \in joining :
       IF StillRunning(j.run) /\ j.gen = gen
       THEN /\ state' = "done" /\ failKind' = "none" /\ refreshedRun' = NoRun /\ output' = j.reads /\ completing' = TRUE
            /\ joining' = {} /\ UNCHANGED <<xfers, writes>>
       ELSE IF StillRunning(j.run)
       THEN /\ GoWith(j.run, mem, whole, {})           \* runTracks: join what is there now
            /\ UNCHANGED <<state, failKind, writes, refreshedRun, output, completing>>
       ELSE /\ joining' = {} /\ UNCHANGED <<xfers, state, failKind, writes, refreshedRun, output, completing>>
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, gen, refreshes, resumers, handover,
                 starting, removed, crashes, exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

JoinFail == \* joinNow fails with CouldNotCombine: both tracks stay whole on disk, so Try again only repeats the join
  /\ \E j \in joining :
       /\ StillRunning(j.run) /\ j.gen = gen
       /\ state' = "failed" /\ failKind' = "other" /\ writes' = writes \cup {Now}
       /\ joining' = {}
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, gen, output, refreshes,
                 resumers, handover, refreshedRun, starting, removed, crashes, completing, exporting, gallery, exported,
                 meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

CompletePersist == \* awaited persist(id) after commitCompletedLocked, then intermediate cleanup and launchGalleryExport
  /\ completing /\ ~Writing
  /\ completing' = FALSE
  /\ IF state = "done" /\ db # "none"
     THEN /\ db' = mem /\ dbState' = "done" /\ dbFailKind' = "none" /\ dbMeta' = meta
          /\ disk' = IF TwoTracks THEN None ELSE disk
          /\ full' = IF TwoTracks THEN No ELSE full
          /\ whole' = IF TwoTracks THEN No ELSE whole
          /\ exporting' = IF ~exported /\ exporting = "none" THEN "active" ELSE exporting
     ELSE UNCHANGED <<db, dbState, dbFailKind, dbMeta, disk, full, whole, exporting>>
  /\ UNCHANGED <<state, failKind, run, mem, xfers, cbs, done, joining, gen, output, refreshes, resumers, handover,
                 refreshedRun, writes, starting, removed, crashes, gallery, exported, meta, metaSet, retries, retiring, pendingDelete>>

ExportFinish == \* post-commit gallery export returns a MediaStore Uri and checks lockOf(id)
  /\ exporting \in {"active", "cancelled"}
  /\ exporting' = "none"
  /\ IF exporting = "active" /\ state = "done"
     THEN /\ gallery' = TRUE /\ exported' = TRUE
     ELSE /\ gallery' = gallery /\ exported' = exported \* deleted or cancelled: returned Uri is deleted immediately
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
                 output, refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes, completing,
                 meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

(* ---- transferFailed / afterArchiveFileFailed: atomic run check, state check, and refresh/retry claim under lockOf(id) ---- *)
Callback(c) ==
  /\ c \in cbs
  /\ cbs' = cbs \ {c}
  /\ IF ~StillRunning(c.run)
     THEN UNCHANGED <<state, failKind, refreshes, refreshedRun, writes, retries>>
     ELSE IF ~c.denied
     THEN \/ /\ state' = "failed" /\ failKind' = "other" /\ writes' = writes \cup {Now}
             /\ UNCHANGED <<refreshes, refreshedRun, retries>>
          \/ \* network drop: waitForNetwork(id, run) moves DOWNLOADING -> WAITING_FOR_NETWORK without bumping run
             /\ state' = "waiting" /\ failKind' = "none" /\ writes' = writes \cup {Now}
             /\ UNCHANGED <<refreshes, refreshedRun, retries>>
          \/ \* multi-step archive continuation: schedule a run-bound delayed retry while staying DOWNLOADING
             /\ ~TwoTracks /\ retries = {}
             /\ retries' = retries \cup {c.run}
             /\ UNCHANGED <<state, failKind, refreshes, refreshedRun, writes>>
     ELSE IF refreshedRun = c.run
     THEN /\ state' = "failed" /\ failKind' = "denied" /\ writes' = writes \cup {Now}  \* failRun: RefusedAgain
          /\ UNCHANGED <<refreshes, refreshedRun, retries>>
     ELSE /\ refreshedRun' = c.run
          /\ refreshes' = refreshes \cup {[run |-> c.run, phase |-> "queued", retry |-> FALSE, keep |-> No, cancelled |-> FALSE]}
          /\ UNCHANGED <<state, failKind, writes, retries>>
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, done, joining, gen, output, resumers,
                 handover, starting, removed, crashes, completing, exporting, gallery, exported, meta, dbMeta, metaSet,
                 retiring, pendingDelete>>

RetryContinue(r) == \* archive retry timer / listing continuation: withRun(id, r) { runArchive(id, r) }
  /\ r \in retries
  /\ (~StillRunning(r) \/ retiring = {})
  /\ retries' = retries \ {r}
  /\ IF StillRunning(r) THEN Go(r, mem, whole) ELSE NoGo
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, gen, output,
                 refreshes, resumers, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting,
                 gallery, exported, meta, dbMeta, metaSet, retiring, pendingDelete>>

(* ---- refreshAddresses(t, run) & Lookups::turn / CancelFlag ---- *)
AcquireTurn(f) == \* Lookups::answer: check CancelFlag before/after acquiring Lookups::turn
  /\ f \in refreshes /\ f.phase = "queued"
  /\ IF f.cancelled
     THEN \* Cancelled before spawning Python: exit immediately without holding Lookups::turn
          refreshes' = refreshes \ {f}
     ELSE /\ ~\E g \in refreshes : g.phase = "lookup"
          /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "lookup"]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining,
                 gen, output, resumers, handover, refreshedRun, writes, starting, removed, crashes, completing,
                 exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

CancelLookup(f) == \* wait_at_most observes CancelFlag, kills & reaps Python, and releases Lookups::turn
  /\ f \in refreshes /\ f.phase = "lookup" /\ f.cancelled
  /\ refreshes' = refreshes \ {f}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining,
                 gen, output, resumers, handover, refreshedRun, writes, starting, removed, crashes, completing,
                 exporting, gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

LookupAnswers(f, found) ==   \* the lookup returns; then the stillRunning check, quiescence barrier, and per-track byte check
  /\ f \in refreshes /\ f.phase = "lookup"
  /\ (~StillRunning(f.run) \/ retiring = {})
  /\ IF ~StillRunning(f.run)
     THEN /\ refreshes' = refreshes \ {f}
          /\ UNCHANGED <<state, failKind, xfers, joining, writes>>
     ELSE IF ~found
     THEN /\ refreshes' = refreshes \ {f}
          /\ IF f.retry
             THEN /\ Go(f.run, mem, whole)                 \* Unavailable: withRun { transfer(find(id) ?: resumed) }
                  /\ UNCHANGED <<state, failKind, writes>>
             ELSE /\ state' = "failed" /\ failKind' = "denied" /\ writes' = writes \cup {Now}  \* Unavailable: failRun
                  /\ NoGo
     ELSE /\ refreshes' = (refreshes \ {f}) \cup
                {[f EXCEPT !.phase = "checked", !.keep = [tr \in Tracks |-> disk[tr] \in {"none", "fresh"}]]}
          /\ UNCHANGED <<state, failKind, xfers, joining, writes>>
  /\ UNCHANGED <<gen, output, run, mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, resumers, handover,
                 refreshedRun, starting, removed, crashes, completing, exporting, gallery, exported, meta, dbMeta, metaSet,
                 retries, retiring, pendingDelete>>

Publish(f) ==   \* withRun: discard rejected tracks, read live find(t.id) (preserving meta), apply fresh task, mark run
  /\ f \in refreshes /\ f.phase = "checked"
  /\ IF StillRunning(f.run)
     THEN /\ disk' = [tr \in Tracks |-> IF f.keep[tr] THEN disk[tr] ELSE "none"]
          /\ full' = [tr \in Tracks |-> f.keep[tr] /\ full[tr]]
          /\ whole' = [tr \in Tracks |-> f.keep[tr] /\ whole[tr]]
          /\ mem' = "fresh" /\ handover' = TRUE
          /\ gen' = IF \E tr \in Tracks : ~f.keep[tr] THEN gen + 1 ELSE gen
          /\ refreshedRun' = IF f.retry THEN f.run ELSE refreshedRun
          /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "published"]}
     ELSE /\ refreshes' = refreshes \ {f}
          /\ UNCHANGED <<disk, full, whole, mem, handover, refreshedRun, gen>>
  /\ UNCHANGED <<state, failKind, run, db, dbState, dbFailKind, xfers, cbs, done, joining, output, resumers, writes,
                 starting, removed, crashes, completing, exporting, gallery, exported, meta, dbMeta, metaSet, retries,
                 retiring, pendingDelete>>

Store(f) ==     \* persist(id), waited for, then the marker is completed
  /\ f \in refreshes /\ f.phase = "published" /\ ~Writing
  /\ IF db # "none" /\ state # "removed"
     THEN /\ db' = mem /\ dbState' = state /\ dbFailKind' = failKind /\ dbMeta' = meta
     ELSE UNCHANGED <<db, dbState, dbFailKind, dbMeta>>
  /\ handover' = FALSE
  /\ refreshes' = (refreshes \ {f}) \cup {[f EXCEPT !.phase = "stored"]}
  /\ UNCHANGED <<state, failKind, run, mem, disk, full, whole, xfers, cbs, done, joining, gen, output, resumers,
                 refreshedRun, writes, starting, removed, crashes, completing, exporting, gallery, exported, meta,
                 metaSet, retries, retiring, pendingDelete>>

StartFresh(f) == \* awaitStopped(id), then withRun { transfer(find(id)) }
  /\ f \in refreshes /\ f.phase = "stored"
  /\ (~StillRunning(f.run) \/ retiring = {})
  /\ refreshes' = refreshes \ {f}
  /\ IF StillRunning(f.run) THEN Go(f.run, mem, whole) ELSE NoGo
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, gen, output,
                 resumers, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting, gallery,
                 exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

(* ---- same-run metadata update (e.g. updateSubtitlePipeline) during an in-flight refresh ---- *)
UpdateMeta ==
  /\ Shown /\ state # "removed" /\ refreshes # {} /\ meta = 0
  /\ meta' = 1 /\ metaSet' = TRUE /\ writes' = writes \cup {Now}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
                 output, refreshes, resumers, handover, refreshedRun, starting, removed, crashes, completing, exporting,
                 gallery, exported, dbMeta, retries, retiring, pendingDelete>>

(* ---- the person ---- *)
Pause == \* atomic under lockOf(id): commit PAUSED (or CANCELLED) and bump run, then cancel non-blockingly (writers retire)
  /\ Shown /\ state \in {"downloading", "waiting"}
  /\ run' = run + 1 /\ retiring' = retiring \cup {[tr |-> t.tr, addr |-> t.addr] : t \in xfers} /\ xfers' = {} /\ state' = "paused" /\ failKind' = "none" /\ writes' = writes \cup {Now}
  \* Dropping the refresh future flips CancelOnDrop for in-flight/queued lookups.
  /\ refreshes' = {[f EXCEPT !.cancelled = IF f.phase \in {"queued", "lookup"} THEN TRUE ELSE f.cancelled] : f \in refreshes}
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, joining, gen, output,
                 resumers, handover, refreshedRun, starting, removed, crashes, completing, exporting, gallery,
                 exported, meta, dbMeta, metaSet, retries, pendingDelete>>

CancelAll == \* WindowEvent::CloseRequested: pause_all() + ProcessRegistry::cancel_all()
  /\ Shown /\ run < MaxRun
  /\ (state \in {"downloading", "waiting"} \/ \E f \in refreshes : f.phase \in {"queued", "lookup"} /\ ~f.cancelled)
  /\ IF state \in {"downloading", "waiting"}
     THEN /\ run' = run + 1 /\ retiring' = retiring \cup {[tr |-> t.tr, addr |-> t.addr] : t \in xfers} /\ xfers' = {} /\ state' = "paused" /\ failKind' = "none" /\ writes' = writes \cup {Now}
     ELSE UNCHANGED <<run, xfers, retiring, state, failKind, writes>>
  /\ refreshes' = {[f EXCEPT !.cancelled = IF f.phase \in {"queued", "lookup"} THEN TRUE ELSE f.cancelled] : f \in refreshes}
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, joining, gen, output,
                 resumers, handover, refreshedRun, starting, removed, crashes, completing, exporting, gallery,
                 exported, meta, dbMeta, metaSet, retries, pendingDelete>>

Remove == \* deleteTask: remove from UI immediately, bump run, cancel non-blockingly; file & DB delete waits if writers are retiring
  /\ Shown /\ state # "removed"
  /\ LET nextRet == retiring \cup {[tr |-> t.tr, addr |-> t.addr] : t \in xfers} IN
     /\ state' = "removed" /\ failKind' = "none" /\ run' = run + 1 /\ refreshedRun' = NoRun
     /\ retiring' = nextRet /\ xfers' = {} /\ removed' = TRUE
     /\ gen' = gen + 1
     /\ exporting' = IF exporting = "active" THEN "cancelled" ELSE exporting
     /\ gallery' = IF exported THEN FALSE ELSE gallery
     /\ exported' = FALSE
     /\ meta' = 0 /\ metaSet' = FALSE
     /\ refreshes' = {[f EXCEPT !.cancelled = IF f.phase \in {"queued", "lookup"} THEN TRUE ELSE f.cancelled] : f \in refreshes}
     /\ IF nextRet = {}
        THEN /\ pendingDelete' = FALSE
             /\ disk' = None /\ full' = No /\ whole' = No /\ output' = None /\ writes' = writes \cup {Delete}
        ELSE /\ pendingDelete' = TRUE
             /\ UNCHANGED <<disk, full, whole, output, writes>>
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, cbs, done, joining, resumers, handover,
                 starting, crashes, completing, dbMeta, retries>>

DeleteCleanup == \* off main thread after awaitIdle(id): delete files and enqueue dao.delete(id)
  /\ pendingDelete /\ retiring = {}
  /\ pendingDelete' = FALSE
  /\ disk' = None /\ full' = No /\ whole' = No /\ gen' = gen + 1 /\ output' = None
  /\ writes' = writes \cup {Delete}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, xfers, cbs, done, joining, refreshes, resumers,
                 handover, refreshedRun, starting, removed, crashes, completing, exporting, gallery, exported, meta,
                 dbMeta, metaSet, retries, retiring>>

TapResume(k) ==  \* engine resumeDownload / auto-resume: canResume checked and startRun recorded; retry deferred to ResumeTake
  /\ Shown /\ run < MaxRun /\ state \in Resumable
  /\ ~\E x \in resumers : x.id = k
  /\ resumers' = resumers \cup {[id |-> k, phase |-> "await", retry |-> FALSE, myRun |-> 0, startRun |-> run]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
                 output, refreshes, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting,
                 gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

TapDirectResume(k) == \* non-engine resumeDownload (plain HTTP, stream, archive): canResume checked, startRun recorded
  /\ Shown /\ run < MaxRun /\ state \in Resumable /\ ~TwoTracks /\ ~handover /\ refreshes = {}
  /\ ~\E x \in resumers : x.id = k
  /\ resumers' = resumers \cup {[id |-> k, phase |-> "direct", retry |-> FALSE, myRun |-> 0, startRun |-> run]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
                 output, refreshes, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting,
                 gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

StorageFullFail(x) == \* checkStorageForResume on low disk: fails only if run = x.startRun and state is still Resumable
  /\ x \in resumers /\ x.phase \in {"await", "direct"}
  /\ (run # x.startRun \/ state \in {"waiting", "paused"})
  /\ resumers' = resumers \ {x}
  /\ IF run = x.startRun /\ state \in Resumable
     THEN /\ state' = "failed" /\ failKind' = "other" /\ writes' = writes \cup {Now}
     ELSE UNCHANGED <<state, failKind, writes>>
  /\ UNCHANGED <<run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen, output,
                 refreshes, handover, refreshedRun, starting, removed, crashes, completing, exporting, gallery,
                 exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

DirectResume(x) == \* non-engine resume: awaitStopped(id) off-lock, then under lockOf(id) require startRun & Resumable, start transfer
  /\ x \in resumers /\ x.phase = "direct" /\ ~handover /\ retiring = {}
  /\ resumers' = resumers \ {x}
  /\ IF run # x.startRun \/ state \notin Resumable
     THEN /\ NoGo /\ UNCHANGED <<state, failKind, run, refreshedRun, writes>>
     ELSE /\ state' = "downloading" /\ failKind' = "none" /\ run' = run + 1 /\ refreshedRun' = NoRun
          /\ writes' = writes \cup {Now}
          /\ Go(run + 1, mem, whole)
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, gen, output, refreshes,
                 handover, starting, removed, crashes, completing, exporting, gallery, exported, meta, dbMeta, metaSet,
                 retries, retiring, pendingDelete>>

ResumeAwait(x) == \* takeForResume: handovers[id]?.await() and downloader.awaitStopped(id), outside the lock
  /\ x \in resumers /\ x.phase = "await" /\ ~handover /\ retiring = {}
  /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "take"]}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
                 output, refreshes, handover, refreshedRun, writes, starting, removed, crashes, completing, exporting,
                 gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

ResumeTake(x) == \* under lockOf(id): require run = x.startRun and Resumable; compute lookUpFirst from pre-resume state
  /\ x \in resumers /\ x.phase = "take"
  /\ IF run # x.startRun \/ state \notin Resumable
     THEN /\ resumers' = resumers \ {x}
          /\ UNCHANGED <<state, failKind, run, refreshedRun, writes>>
     ELSE IF handover \/ retiring # {}
     THEN /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "await"]}
          /\ UNCHANGED <<state, failKind, run, refreshedRun, writes>>
     ELSE LET willRetry == state = "failed" /\ failKind = "denied" /\ HasMissingTrack(whole) IN
          /\ state' = "downloading" /\ failKind' = "none" /\ run' = run + 1 /\ refreshedRun' = NoRun
          /\ writes' = writes \cup {Now}
          /\ resumers' = (resumers \ {x}) \cup {[x EXCEPT !.phase = "ran", !.retry = willRetry, !.myRun = run + 1]}
  /\ UNCHANGED <<mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                 handover, starting, removed, crashes, completing, exporting, gallery, exported, meta, dbMeta, metaSet,
                 retries, retiring, pendingDelete>>

ResumeGo(x) ==   \* Gated Try again looks up first; otherwise awaitStopped(id) and transfer (or join) within its run using live mem
  /\ x \in resumers /\ x.phase = "ran"
  /\ (x.retry \/ ~StillRunning(x.myRun) \/ retiring = {})
  /\ resumers' = resumers \ {x}
  /\ IF x.retry
     THEN /\ refreshes' = refreshes \cup {[run |-> x.myRun, phase |-> "queued", retry |-> TRUE, keep |-> No, cancelled |-> ~StillRunning(x.myRun)]}
          /\ NoGo
     ELSE /\ IF StillRunning(x.myRun) THEN Go(x.myRun, mem, whole) ELSE NoGo
          /\ UNCHANGED refreshes
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, cbs, done, gen, output,
                 handover, refreshedRun, writes, starting, removed, crashes, completing, exporting, gallery, exported,
                 meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

(* ---- Room, and Android ending the app ---- *)
Snap(w) == \* persist(id): under its lock, one write at a time, the task is read (find(id)); a removed task is skipped
  /\ w \in writes /\ w.kind = "now" /\ ~Writing
  /\ writes' = IF state = "removed" THEN writes \ {w} ELSE (writes \ {w}) \cup {Copy}
  /\ UNCHANGED <<state, failKind, run, mem, db, dbState, dbFailKind, disk, full, whole, xfers, cbs, done, joining, gen,
                 output, refreshes, resumers, handover, refreshedRun, starting, removed, crashes, completing, exporting,
                 gallery, exported, meta, dbMeta, metaSet, retries, retiring, pendingDelete>>

DbWrite(w) == \* dao.update or dao.delete lands; an update of a row that is not there changes nothing
  /\ w \in writes /\ w.kind # "now" /\ writes' = writes \ {w}
  /\ db' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.addr
  /\ dbState' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.st
  /\ dbFailKind' = IF db = "none" \/ w.kind = "delete" THEN "none" ELSE w.fk
  /\ dbMeta' = IF db = "none" \/ w.kind = "delete" THEN 0 ELSE w.mt
  /\ UNCHANGED <<state, failKind, run, mem, disk, full, whole, xfers, cbs, done, joining, gen, output, refreshes,
                 resumers, handover, refreshedRun, starting, removed, crashes, completing, exporting, gallery, exported,
                 meta, metaSet, retries, retiring, pendingDelete>>

Crash == \* Android kills the app; restore() reads Room (db, dbState, dbFailKind, dbMeta), moves active rows to PAUSED,
         \* cleans leftover work files for completed rows, and launches pending gallery export when finished file exists.
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1
  /\ mem' = IF db = "none" THEN mem ELSE db
  /\ state' = IF db = "none" THEN "removed"
              ELSE IF dbState = "downloading" THEN "paused" ELSE dbState
  /\ failKind' = IF db = "none" \/ dbState # "failed" THEN "none" ELSE dbFailKind
  /\ dbState' = IF db = "none" THEN "none"
                ELSE IF dbState = "downloading" THEN "paused" ELSE dbState
  /\ dbFailKind' = IF db = "none" \/ dbState # "failed" THEN "none" ELSE dbFailKind
  /\ disk' = IF db # "none" /\ dbState = "done" /\ TwoTracks THEN None ELSE disk
  /\ full' = IF db # "none" /\ dbState = "done" /\ TwoTracks THEN No ELSE full
  /\ whole' = IF db # "none" /\ dbState = "done" /\ TwoTracks THEN No ELSE whole
  /\ exporting' = IF db # "none" /\ dbState = "done" /\ ~exported /\ FinishedFileExists THEN "active" ELSE "none"
  /\ meta' = IF db = "none" THEN 0 ELSE dbMeta
  /\ metaSet' = (db # "none" /\ dbMeta = 1)
  /\ run' = 0 /\ xfers' = {} /\ retiring' = {} /\ pendingDelete' = FALSE /\ cbs' = {} /\ done' = {} /\ joining' = {} /\ retries' = {}
  /\ refreshes' = {} /\ resumers' = {}
  /\ handover' = FALSE /\ refreshedRun' = NoRun /\ writes' = {} /\ starting' = "over" /\ removed' = FALSE
  /\ completing' = FALSE
  /\ UNCHANGED <<db, dbMeta, gen, output, gallery, exported>>

Step == \/ Insert \/ StartFirst
        \/ \E t \in xfers : Write(t) \/ Refused(t) \/ OtherFail(t) \/ Finish(t)
        \/ \E t \in retiring : RetireWrite(t) \/ RetireExit(t)
        \/ \E c \in done : TrackDone(c)
        \/ Join \/ JoinFail
        \/ CompletePersist
        \/ ExportFinish
        \/ \E c \in cbs : Callback(c)
        \/ \E r \in retries : RetryContinue(r)
        \/ \E f \in refreshes : AcquireTurn(f) \/ CancelLookup(f) \/ (\E b \in BOOLEAN : LookupAnswers(f, b)) \/ Publish(f) \/ Store(f) \/ StartFresh(f)
        \/ UpdateMeta
        \/ Pause \/ CancelAll \/ Remove \/ DeleteCleanup
        \/ \E k \in 1..2 : TapResume(k) \/ TapDirectResume(k)
        \/ \E x \in resumers : StorageFullFail(x) \/ ResumeAwait(x) \/ ResumeTake(x) \/ ResumeGo(x) \/ DirectResume(x)
        \/ \E w \in writes : Snap(w) \/ DbWrite(w)
        \/ Crash

(* ---- the rules ---- *)
NeverMixed       == \A tr \in Tracks : disk[tr] # "mixed"        \* a file never holds bytes of two files
PauseStands      == state # "downloading" => xfers = {}          \* paused, failed, done or removed: nothing is fetched
OneTransfer      == Cardinality(xfers) <= 1
QuiescentBeforeStart == (retiring # {}) => (xfers = {})          \* no new transfer starts while a retiring writer is still active
DiskMatchesStore == \A tr \in Tracks : disk[tr] \in {"none", db} \* a restart resumes these bytes from the stored address
WholeIsWhole     == \A tr \in Tracks : whole[tr] => full[tr]     \* a track is renamed whole only once all of it is there
RemovedStaysGone == (removed /\ ~pendingDelete /\ writes = {} /\ starting = "over") => db = "none" \* a removed download does not come back
RemovedFilesGone == (removed /\ ~pendingDelete /\ retiring = {}) => disk = None \* once delete cleanup finishes, no writer recreates files
\* A finished download's file is joined from the tracks of the address it holds (whenever the finished file is on disk).
JoinedIsCurrent  == (TwoTracks /\ state = "done" /\ FinishedFileExists) => \A tr \in Tracks : output[tr] = mem

\* A downloading download always has something under way that will move it on: never stuck on "Joining" or "Fetching".
NeverStuck       == (state = "downloading" /\ starting = "over") =>
                      (xfers # {} \/ done # {} \/ joining # {} \/ cbs # {} \/ refreshes # {} \/ run \in retries \/
                       \E x \in resumers : x.phase = "ran")

\* Intermediate tracks are never deleted before COMPLETED is persisted in Room.
ArtifactsKeptUntilPersisted ==
  (TwoTracks /\ state = "done" /\ dbState # "done") => \A tr \in Tracks : whole[tr] /\ disk[tr] # "none"

\* Removing a download never leaves a leaked MediaStore gallery entry once any in-flight export settles.
NoLeakedGallery == (removed /\ exporting = "none") => ~gallery

\* Run-scoped refresh claim is always either unset or bound to a run <= current run.
RefreshedRunValid == refreshedRun = NoRun \/ (refreshedRun >= 0 /\ refreshedRun <= run)

\* Same-run metadata updates (such as subtitlePipeline) survive in-flight refreshes.
MetaPreserved == (state # "removed" /\ metaSet) => meta = 1

\* At most one refresh holds Lookups::turn at a time.
AtMostOneLookupTurn == Cardinality({f \in refreshes : f.phase = "lookup"}) <= 1

\* Any refresh whose run is no longer active has its CancelFlag set so it cannot hold Lookups::turn indefinitely.
NoUnsignaledStaleLookup == \A f \in refreshes : (f.phase \in {"queued", "lookup"} /\ ~StillRunning(f.run)) => f.cancelled

\* Every resume that claims the download must advance directly from the startRun it observed (no stale resurrection).
ResumeMatchesStartRun == \A x \in resumers : x.phase = "ran" => x.myRun = x.startRun + 1

RunBound == run <= MaxRun
=============================================================================

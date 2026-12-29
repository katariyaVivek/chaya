------------------------------ MODULE ArchivePack ------------------------------
(* One ZIP archive download on the phone (DownloadManager): store-first startArchive,
   listing with askedBy adoption, per-entry transfers with late onSuccess/onFailure
   callbacks and run-bound retry timers, packs table with askedBy adoption over a
   single <output>.zipping file, two-phase completion (commit COMPLETED in memory,
   persist to Room before deleting .items/), concurrent Resume / reconnect races,
   Pause / Cancel / Delete, Room write reordering, and process kill + restore(). *)
EXTENDS Integers, FiniteSets

CONSTANTS MaxRun, MaxCrashes

VARIABLES state,      \* "downloading" | "waiting" | "paused" | "cancelled" | "failed" | "done" | "removed"
          run,        \* runOf(id): 0 until first pause, cancel, resume or delete
          dbState,    \* state stored in Room: "none" | "downloading" | "waiting" | "paused" | "cancelled" | "failed" | "done"
          starting,   \* "insert" (not stored, not shown) | "show" (stored, not shown) | "over"
          listed,     \* TRUE once archive.list exists in .items/
          freshness,  \* "initial" | "refreshed" (per-run list freshness for 401/403 auto-relist)
          listing,    \* in-flight listArchive coroutine: {} or {[askedBy |-> r, ..., refresh |-> b]}
          fetched,    \* TRUE once all entries exist in .items/
          xfers,      \* in-flight HTTP entry transfers: {[run |-> r]}
          done,       \* pending onSuccess callbacks: {[run |-> r]}
          cbs,        \* pending onFailure callbacks: {[run |-> r]}
          retries,    \* pending run-bound retry timers: subset of 0..MaxRun
          packs,      \* in-flight packNow coroutines: {[askedBy |-> r, phase |-> "writing" | "written" | "failed"]}
          zipping,    \* <output>.zipping on disk: "none" | "clean" | "corrupt"
          items,      \* TRUE while .items/ folder exists on disk
          output,     \* <output>.zip on disk: "none" | "valid" | "corrupt"
          completing, \* TRUE between commitCompletedLocked and awaited persist(id) + folder.deleteRecursively()
          resumers,   \* in-flight resumeDownload / resumeWaitingTasks coroutines: {[id |-> k, startRun |-> r]}
          writes,     \* pending Room writes: "now", [kind |-> "copy", st |-> ...], or "delete"
          deleting,   \* TRUE while deleteTaskNow's cleanup coroutine awaits active packs before releasing reservedPaths
          pathReserved, \* TRUE while task 1's filename is held in reservedPaths during deletion
          secondTask, \* a second download with the same title after DeleteTask: "none" | "samePath" | "otherPath"
          removed,    \* ghost: task was deleted and app has not restarted since
          crashes

vars == <<state, run, dbState, starting, listed, freshness, listing, fetched, xfers, done, cbs, retries, packs,
          zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

Resumable == {"paused", "failed", "cancelled", "waiting"}
Underway  == {"downloading", "waiting"}
Now       == [kind |-> "now", st |-> "none"]
Copy      == [kind |-> "copy", st |-> state]
Delete    == [kind |-> "delete", st |-> "none"]
Writing   == \E w \in writes : w.kind = "copy"

Init == /\ state = "downloading" /\ run = 0 /\ dbState = "none" /\ starting = "insert"
        /\ listed = FALSE /\ freshness = "initial" /\ listing = {} /\ fetched = FALSE
        /\ xfers = {} /\ done = {} /\ cbs = {} /\ retries = {} /\ packs = {}
        /\ zipping = "none" /\ items = FALSE /\ output = "none" /\ completing = FALSE
        /\ resumers = {} /\ writes = {} /\ deleting = FALSE /\ pathReserved = FALSE /\ secondTask = "none"
        /\ removed = FALSE /\ crashes = 0

StillRunning(r) == run = r /\ state = "downloading"
Shown == starting = "over"

(* runArchive(id, r): called inside withRun(id, r) under lockOf(id).
   Determines next step from .items/ contents: listArchive, fetchArchiveEntry, or packArchive.
   Adopts an existing listing or pack by updating askedBy = r instead of launching a second coroutine. *)
RunArchive(r, isListed, isFetched) ==
  IF ~isListed \/ listing # {} THEN
    /\ listing' = IF listing = {} THEN {[askedBy |-> r, stopFile |-> FALSE, cancelFlag |-> FALSE, deleteFolder |-> FALSE, refresh |-> isListed]}
                  ELSE {[l EXCEPT !.askedBy = r] : l \in listing}
    /\ UNCHANGED <<xfers, packs>>
  ELSE IF ~isFetched THEN
    /\ xfers' = {[run |-> r]}
    /\ UNCHANGED <<listing, packs>>
  ELSE
    /\ packs' = IF packs = {} THEN {[askedBy |-> r, phase |-> "writing"]}
                ELSE {[p EXCEPT !.askedBy = r] : p \in packs}
    /\ UNCHANGED <<listing, xfers>>

(* ---- store-first startArchive: dao.insert before synchronized(lockOf(id)) { append; runArchive } ---- *)
Insert ==
  /\ starting = "insert"
  /\ dbState' = "downloading" /\ starting' = "show"
  /\ UNCHANGED <<state, run, listed, freshness, listing, fetched, xfers, done, cbs, retries, packs,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

StartFirst ==
  /\ starting = "show" /\ starting' = "over"
  /\ items' = TRUE
  /\ RunArchive(run, listed, fetched)
  /\ UNCHANGED <<state, run, dbState, listed, freshness, fetched, done, cbs, retries,
                 zipping, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

(* ---- listArchive & stop-file -> CancelFlag escalation ---- *)
EscalateListingCancel(l) == \* After 2 s grace on folder/stop, Manager::list_account flips CancelFlag
  /\ l \in listing /\ l.stopFile /\ ~l.cancelFlag
  /\ listing' = (listing \ {l}) \cup {[l EXCEPT !.cancelFlag = TRUE]}
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, fetched, xfers, done, cbs, retries, packs,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

ListCancelled(l) == \* wait_at_most observes CancelFlag, kills Python, returns Ok(Listed::Stopped)
  /\ l \in listing /\ l.cancelFlag
  /\ IF l.deleteFolder
     THEN /\ listing' = {}
          /\ items' = FALSE /\ listed' = FALSE /\ fetched' = FALSE /\ freshness' = "initial"
          /\ pathReserved' = IF deleting THEN pathReserved ELSE FALSE
          /\ UNCHANGED <<xfers, packs>>
     ELSE IF StillRunning(l.askedBy)
     THEN /\ listed' = listed /\ items' = items /\ fetched' = fetched /\ freshness' = freshness /\ pathReserved' = pathReserved
          /\ listing' = {[askedBy |-> l.askedBy, stopFile |-> FALSE, cancelFlag |-> FALSE, deleteFolder |-> FALSE, refresh |-> l.refresh]}
          /\ UNCHANGED <<xfers, packs>>
     ELSE /\ listing' = {}
          /\ UNCHANGED <<listed, items, fetched, freshness, pathReserved, xfers, packs>>
  /\ UNCHANGED <<state, run, dbState, starting, done, cbs, retries,
                 zipping, output, completing, resumers, writes, deleting, secondTask, removed, crashes>>

ListFinish(l, stopped) ==
  /\ l \in listing
  /\ IF l.deleteFolder
     THEN /\ listing' = {}
          /\ items' = FALSE /\ listed' = FALSE /\ fetched' = FALSE /\ freshness' = "initial"
          /\ pathReserved' = IF deleting THEN pathReserved ELSE FALSE
          /\ UNCHANGED <<xfers, packs>>
     ELSE IF ~stopped /\ StillRunning(l.askedBy)
     THEN /\ listing' = {}
          /\ listed' = TRUE /\ items' = TRUE /\ fetched' = fetched /\ pathReserved' = pathReserved
          /\ freshness' = IF l.refresh THEN "refreshed" ELSE freshness
          /\ xfers' = {[run |-> l.askedBy]}
          /\ UNCHANGED <<packs>>
     ELSE IF stopped /\ StillRunning(l.askedBy)
     THEN /\ listed' = listed /\ items' = items /\ fetched' = fetched /\ freshness' = freshness /\ pathReserved' = pathReserved
          /\ listing' = {[askedBy |-> l.askedBy, stopFile |-> FALSE, cancelFlag |-> FALSE, deleteFolder |-> FALSE, refresh |-> l.refresh]}
          /\ UNCHANGED <<xfers, packs>>
     ELSE /\ listing' = {}
          /\ UNCHANGED <<listed, items, fetched, freshness, pathReserved, xfers, packs>>
  /\ UNCHANGED <<state, run, dbState, starting, done, cbs, retries,
                 zipping, output, completing, resumers, writes, deleting, secondTask, removed, crashes>>

ListFail(l) ==
  /\ l \in listing
  /\ listing' = {}
  /\ IF l.deleteFolder
     THEN /\ items' = FALSE /\ listed' = FALSE /\ fetched' = FALSE /\ freshness' = "initial"
          /\ pathReserved' = IF deleting THEN pathReserved ELSE FALSE
          /\ UNCHANGED <<state, writes>>
     ELSE IF StillRunning(l.askedBy)
     THEN /\ state' = "failed" /\ writes' = writes \cup {Now} /\ freshness' = "initial"
          /\ UNCHANGED <<items, listed, fetched, pathReserved>>
     ELSE /\ UNCHANGED <<state, writes, items, listed, fetched, freshness, pathReserved>>
  /\ UNCHANGED <<run, dbState, starting, xfers, done, cbs, retries, packs,
                 zipping, output, completing, resumers, deleting, secondTask, removed, crashes>>

(* ---- fetchArchiveEntry ---- *)
XferSuccess(t) ==
  /\ t \in xfers
  /\ xfers' = xfers \ {t}
  /\ done' = done \cup {[run |-> t.run]}
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, listing, fetched, cbs, retries, packs,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

XferFail(t) ==
  /\ t \in xfers
  /\ xfers' = xfers \ {t}
  /\ cbs' = cbs \cup {[run |-> t.run]}
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, listing, fetched, done, retries, packs,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

EntryDone(c) == \* onSuccess: withRun(id, run) { rename part -> whole; runArchive(id, run) }
  /\ c \in done /\ done' = done \ {c}
  /\ IF StillRunning(c.run)
     THEN /\ fetched' = TRUE
          /\ RunArchive(c.run, listed, TRUE)
     ELSE /\ UNCHANGED <<fetched, listing, xfers, packs>>
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, cbs, retries,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

EntryFail(c) == \* afterArchiveFileFailed: failRun, waitForNetwork, schedule retry, or relist on 401/403
  /\ c \in cbs /\ cbs' = cbs \ {c}
  /\ IF ~StillRunning(c.run)
     THEN UNCHANGED <<state, writes, retries, listing, freshness, xfers, fetched, packs>>
     ELSE \/ /\ state' = "failed" /\ writes' = writes \cup {Now} /\ freshness' = "initial"
             /\ UNCHANGED <<retries, listing, xfers, fetched, packs>>
          \/ /\ state' = "waiting" /\ writes' = writes \cup {Now} /\ freshness' = "initial"
             /\ UNCHANGED <<retries, listing, xfers, fetched, packs>>
          \/ /\ retries = {} /\ retries' = retries \cup {c.run}
             /\ UNCHANGED <<state, writes, listing, freshness, xfers, fetched, packs>>
          \/ /\ freshness = "initial" /\ listing = {}
             /\ listing' = {[askedBy |-> c.run, stopFile |-> FALSE, cancelFlag |-> FALSE, deleteFolder |-> FALSE, refresh |-> TRUE]}
             /\ UNCHANGED <<state, writes, retries, freshness, xfers, fetched, packs>>
          \/ /\ freshness = "refreshed"
             /\ \/ /\ xfers' = {[run |-> c.run]}
                   /\ UNCHANGED <<state, writes, retries, listing, freshness, fetched, packs>>
                \/ /\ fetched' = TRUE
                   /\ RunArchive(c.run, listed, TRUE)
                   /\ UNCHANGED <<state, writes, retries, freshness>>
  /\ UNCHANGED <<run, dbState, starting, listed, done,
                 zipping, items, output, completing, resumers, deleting, pathReserved, secondTask, removed, crashes>>

RetryFire(r) == \* retry coroutine: withRun(id, r) { runArchive(id, r) }
  /\ r \in retries /\ retries' = retries \ {r}
  /\ IF StillRunning(r) THEN RunArchive(r, listed, fetched) ELSE UNCHANGED <<listing, xfers, packs>>
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, fetched, done, cbs,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

(* ---- packNow: writes <output>.zipping, then finalizes atomically under lockOf(id) ---- *)
PackWrite(p, ok) ==
  /\ p \in packs /\ p.phase = "writing"
  /\ zipping' = IF zipping = "none" /\ secondTask # "samePath" THEN "clean" ELSE "corrupt"
  /\ packs' = (packs \ {p}) \cup {[p EXCEPT !.phase = IF ok THEN "written" ELSE "failed"]}
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, listing, fetched, xfers, done, cbs, retries,
                 items, output, completing, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

PackFinalize(p) ==
  /\ p \in packs /\ p.phase \in {"written", "failed"}
  /\ packs' = packs \ {p}
  /\ IF ~StillRunning(p.askedBy)
     THEN \* Paused, cancelled, deleted, or superseded: delete .zipping, keep .items/ intact.
          /\ zipping' = "none"
          /\ UNCHANGED <<state, output, completing, writes, freshness>>
     ELSE IF p.phase = "failed"
     THEN \* Pack threw IOException while still active: delete .zipping, failRun, keep .items/.
          /\ zipping' = "none"
          /\ state' = "failed" /\ writes' = writes \cup {Now} /\ freshness' = "initial"
          /\ UNCHANGED <<output, completing>>
     ELSE \* Still active and pack succeeded: rename .zipping -> output, commitCompletedLocked.
          /\ zipping' = "none"
          /\ output' = IF zipping = "clean" THEN "valid" ELSE "corrupt"
          /\ state' = "done" /\ completing' = TRUE /\ freshness' = "initial"
          /\ UNCHANGED writes
  /\ UNCHANGED <<run, dbState, starting, listed, listing, fetched, xfers, done, cbs, retries,
                 items, resumers, deleting, pathReserved, secondTask, removed, crashes>>

CompletePersist == \* awaited persist(id) after commitCompletedLocked, then folder.deleteRecursively()
  /\ completing /\ ~Writing
  /\ completing' = FALSE
  /\ IF state = "done" /\ dbState # "none"
     THEN /\ dbState' = "done" /\ items' = FALSE /\ listed' = FALSE /\ fetched' = FALSE /\ freshness' = "initial"
     ELSE UNCHANGED <<dbState, items, listed, fetched, freshness>>
  /\ UNCHANGED <<state, run, starting, listing, xfers, done, cbs, retries, packs,
                 zipping, output, resumers, writes, deleting, pathReserved, secondTask, removed, crashes>>

(* ---- user and reconnect actions ---- *)
Pause ==
  /\ Shown /\ state \in Underway /\ run < MaxRun
  /\ run' = run + 1 /\ state' = "paused" /\ xfers' = {} /\ retries' = {} /\ freshness' = "initial"
  /\ listing' = {[l EXCEPT !.stopFile = TRUE] : l \in listing}
  /\ writes' = writes \cup {Now}
  /\ UNCHANGED <<dbState, starting, listed, fetched, done, cbs, packs,
                 zipping, items, output, completing, resumers, deleting, pathReserved, secondTask, removed, crashes>>

CancelAll == \* WindowEvent::CloseRequested: pause_all() + ProcessRegistry::cancel_all()
  /\ Shown /\ run < MaxRun
  /\ (state \in Underway \/ \E l \in listing : ~l.cancelFlag)
  /\ IF state \in Underway
     THEN /\ run' = run + 1 /\ state' = "paused" /\ xfers' = {} /\ retries' = {} /\ freshness' = "initial" /\ writes' = writes \cup {Now}
     ELSE UNCHANGED <<run, state, xfers, retries, freshness, writes>>
  /\ listing' = {[l EXCEPT !.cancelFlag = TRUE] : l \in listing}
  /\ UNCHANGED <<dbState, starting, listed, fetched, done, cbs, packs,
                 zipping, items, output, completing, resumers, deleting, pathReserved, secondTask, removed, crashes>>

Cancel ==
  /\ Shown /\ state \in Underway /\ run < MaxRun
  /\ run' = run + 1 /\ state' = "cancelled" /\ xfers' = {} /\ retries' = {} /\ freshness' = "initial"
  /\ listing' = {[l EXCEPT !.stopFile = TRUE] : l \in listing}
  /\ writes' = writes \cup {Now}
  /\ UNCHANGED <<dbState, starting, listed, fetched, done, cbs, packs,
                 zipping, items, output, completing, resumers, deleting, pathReserved, secondTask, removed, crashes>>

DeleteTask ==
  /\ Shown /\ state # "removed" /\ run < MaxRun
  /\ run' = run + 1 /\ state' = "removed" /\ removed' = TRUE /\ freshness' = "initial"
  /\ xfers' = {} /\ retries' = {}
  /\ output' = "none" /\ zipping' = "none"
  /\ pathReserved' = TRUE /\ deleting' = TRUE
  /\ IF listing # {}
     THEN /\ listing' = {[l EXCEPT !.stopFile = TRUE, !.deleteFolder = TRUE] : l \in listing}
          /\ UNCHANGED <<items, listed, fetched>>
     ELSE /\ listing' = {}
          /\ items' = FALSE /\ listed' = FALSE /\ fetched' = FALSE
  /\ writes' = writes \cup {Delete}
  /\ UNCHANGED <<dbState, starting, done, cbs, packs,
                 completing, resumers, secondTask, crashes>>

DeleteFinish == \* deleteTaskNow cleanup coroutine: awaits active packs, runs final deleteFilesOf, releases reservedPaths
  /\ deleting /\ packs = {}
  /\ deleting' = FALSE
  /\ output' = "none" /\ zipping' = "none"
  /\ IF listing = {}
     THEN /\ items' = FALSE /\ listed' = FALSE /\ fetched' = FALSE
          /\ pathReserved' = FALSE
     ELSE UNCHANGED <<items, listed, fetched, pathReserved>>
  /\ UNCHANGED <<state, run, dbState, starting, freshness, listing, xfers, done, cbs, retries, packs,
                 completing, resumers, writes, secondTask, removed, crashes>>

StartSecondTask == \* A second download with the same title calls reserveFileName after DeleteTask
  /\ state = "removed" /\ secondTask = "none"
  /\ secondTask' = IF pathReserved \/ zipping # "none" \/ output # "none" \/ items
                   THEN "otherPath" ELSE "samePath"
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, listing, fetched, xfers, done, cbs, retries, packs,
                 zipping, items, output, completing, resumers, writes, deleting, pathReserved, removed, crashes>>

TapResume(k) == \* manual Resume / Try again OR reconnect resumeWaitingTasks (up to 2 racing)
  /\ Shown /\ state \in Resumable
  /\ ~\E x \in resumers : x.id = k
  /\ resumers' = resumers \cup {[id |-> k, startRun |-> run]}
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, listing, fetched, xfers, done, cbs, retries, packs,
                 zipping, items, output, completing, writes, deleting, pathReserved, secondTask, removed, crashes>>

ResumeTake(x) == \* synchronized(lockOf(id)) in resumeDownload for t.isArchive
  /\ x \in resumers /\ resumers' = resumers \ {x}
  /\ IF run # x.startRun \/ state \notin Resumable \/ run >= MaxRun
     THEN UNCHANGED <<state, run, items, freshness, listing, xfers, packs, writes>>
     ELSE /\ run' = run + 1
          /\ state' = "downloading"
          /\ items' = TRUE
          /\ freshness' = "initial"
          /\ writes' = writes \cup {Now}
          /\ \/ RunArchive(run + 1, listed, fetched)
             \/ \* Try again after RefusedAgain / listing error forces a fresh relist
                /\ state = "failed" /\ listed /\ ~fetched
                /\ listing' = IF listing = {} THEN {[askedBy |-> run + 1, stopFile |-> FALSE, cancelFlag |-> FALSE, deleteFolder |-> FALSE, refresh |-> TRUE]}
                              ELSE {[l EXCEPT !.askedBy = run + 1] : l \in listing}
                /\ UNCHANGED <<xfers, packs>>
  /\ UNCHANGED <<dbState, starting, listed, fetched, done, cbs, retries,
                 zipping, output, completing, deleting, pathReserved, secondTask, removed, crashes>>

(* ---- Room writes and process kill + restore() ---- *)
Snap(w) ==
  /\ w \in writes /\ w.kind = "now" /\ ~Writing
  /\ writes' = IF state = "removed" THEN writes \ {w} ELSE (writes \ {w}) \cup {Copy}
  /\ UNCHANGED <<state, run, dbState, starting, listed, freshness, listing, fetched, xfers, done, cbs, retries, packs,
                 zipping, items, output, completing, resumers, deleting, pathReserved, secondTask, removed, crashes>>

DbWrite(w) ==
  /\ w \in writes /\ w.kind # "now" /\ writes' = writes \ {w}
  /\ dbState' = IF dbState = "none" \/ w.kind = "delete" THEN "none" ELSE w.st
  /\ UNCHANGED <<state, run, starting, listed, freshness, listing, fetched, xfers, done, cbs, retries, packs,
                 zipping, items, output, completing, resumers, deleting, pathReserved, secondTask, removed, crashes>>

Crash == \* Process kill + restore(): DOWNLOADING -> PAUSED, cleans leftover .items/.zipping for COMPLETED
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1
  /\ state' = IF dbState = "none" THEN "removed"
              ELSE IF dbState = "downloading" THEN "paused" ELSE dbState
  /\ dbState' = IF dbState = "none" THEN "none"
                ELSE IF dbState = "downloading" THEN "paused" ELSE dbState
  /\ items' = IF dbState = "none" \/ dbState = "done" THEN FALSE ELSE items
  /\ listed' = IF dbState = "none" \/ dbState = "done" THEN FALSE ELSE listed
  /\ fetched' = IF dbState = "none" \/ dbState = "done" THEN FALSE ELSE fetched
  /\ freshness' = "initial"
  /\ zipping' = "none"
  /\ run' = 0 /\ listing' = {} /\ xfers' = {} /\ done' = {} /\ cbs' = {} /\ retries' = {} /\ packs' = {}
  /\ resumers' = {} /\ writes' = {} /\ starting' = "over" /\ deleting' = FALSE /\ pathReserved' = FALSE
  /\ secondTask' = "none" /\ removed' = FALSE /\ completing' = FALSE
  /\ UNCHANGED <<output>>

Step == \/ Insert \/ StartFirst
        \/ \E l \in listing : EscalateListingCancel(l) \/ ListCancelled(l) \/ (\E s \in BOOLEAN : ListFinish(l, s)) \/ ListFail(l)
        \/ \E t \in xfers : XferSuccess(t) \/ XferFail(t)
        \/ \E c \in done : EntryDone(c)
        \/ \E c \in cbs : EntryFail(c)
        \/ \E r \in retries : RetryFire(r)
        \/ \E p \in packs : (\E ok \in BOOLEAN : PackWrite(p, ok)) \/ PackFinalize(p)
        \/ CompletePersist
        \/ Pause \/ CancelAll \/ Cancel \/ DeleteTask \/ DeleteFinish \/ StartSecondTask
        \/ \E k \in 1..2 : TapResume(k)
        \/ \E x \in resumers : ResumeTake(x)
        \/ \E w \in writes : Snap(w) \/ DbWrite(w)
        \/ Crash

(* ---- invariants ---- *)
AtMostOnePacker         == Cardinality(packs) <= 1
AtMostOneLister         == Cardinality(listing) <= 1
OneTransfer             == Cardinality(xfers) <= 1
PauseStands             == state # "downloading" => xfers = {}
NoCorruptZip            == zipping # "corrupt" /\ output # "corrupt"
ItemsKeptUntilPersisted == (state = "done" /\ dbState # "done") => (items /\ fetched /\ listed)
NoOrphanZipping         == (state \in {"paused", "cancelled", "failed", "done", "removed"} /\ packs = {}) => zipping = "none"
RemovedStaysGone        == (removed /\ writes = {} /\ starting = "over") => dbState = "none"
CompletedHasValidZip    == (state = "done" /\ (output # "none" \/ crashes = 0)) => output = "valid"
NeverStuck              == (state = "downloading" /\ starting = "over") =>
                             (listing # {} \/ xfers # {} \/ done # {} \/ cbs # {} \/ run \in retries \/ packs # {})
StoppedListingSignaled  == (state # "downloading") => \A l \in listing : (l.stopFile \/ l.cancelFlag)
StopFileIntactWhileListing == \A l \in listing : l.stopFile => items
NoOrphanItemsAfterDelete == (state = "removed" /\ listing = {}) => ~items
NoListerDuringXfer       == listing = {} \/ xfers = {}
ReservedUntilPackDrains  == (state = "removed" /\ (packs # {} \/ listing # {})) => pathReserved
NoCrossTaskPathCollision == (secondTask = "samePath") => (packs = {} /\ listing = {} /\ ~deleting)

RunBound == run <= MaxRun
=============================================================================

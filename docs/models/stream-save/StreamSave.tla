------------------------------ MODULE StreamSave ------------------------------
(* Android stream MP4 export lifecycle in DownloadManager:
   - Per-task Saving handle synchronized under lockOf(id) with single-value
     ExportPhase ("running" | "stopping" | "deleting")
   - Double pause / double cancel during SavingAsMp4 (never falls through to
     PAUSED or CANCELLED in memory or Room)
   - Stop followed by immediate Save as MP4 retry (waits for unwind, unique
     task-scoped partial file token, at most one active exporter)
   - Delete during SavingAsMp4 (marks DELETING, removes from _downloads, waits
     for export job teardown before deleting exact partial file and Media3 cache)
   - Same-title sibling stream isolation under delete (no wildcard sibling sweep)
   - Two-phase completion: commit COMPLETED + filePath in memory, persist to Room
     before removing cached stream pieces. *)
EXTENDS Integers, FiniteSets

CONSTANTS MaxToken

VARIABLES state,                    \* "downloading" | "completed" | "paused" | "cancelled" | "removed"
          step,                     \* "none" | "saving"
          filePath,                 \* "none" | "mp4"
          dbState,                  \* "downloading" | "completed" | "paused" | "cancelled" | "removed"
          dbFilePath,               \* "none" | "mp4"
          cached,                   \* TRUE while Media3 cached stream pieces exist for task 1
          handle,                   \* "none" | [phase |-> "running" | "stopping" | "deleting", token |-> 1..MaxToken, hasPartial |-> BOOLEAN]
          exporters,                \* active saveStreamAsFile coroutines: {[token |-> t, stage |-> "init" | "running" | "exported" | "persisting"]}
          stoppers,                 \* active stopSavingAsFile unwind coroutines: {[token |-> t]}
          retryWaiting,             \* TRUE while a saveAsFile retry awaits stopJob.join()
          deleting,                 \* TRUE while deleteTaskNow awaits activeSaving.job.join()
          nextToken,                \* monotonic per-export partial token (0..MaxToken)
          partials,                 \* set of task 1 partial file tokens currently on disk
          partialCollision,         \* ghost: TRUE if two writers ever target the same partial token
          cacheDeletedDuringExport, \* ghost: TRUE if deleteStream(1) runs while an exporter is active
          siblingExporting,         \* TRUE while same-title sibling stream (task 2) is exporting
          siblingPartial,           \* TRUE while sibling task 2's partial file is on disk
          pendingPersist            \* TRUE when a background persist(1) is queued on rowWrites

vars == <<state, step, filePath, dbState, dbFilePath, cached, handle, exporters, stoppers,
          retryWaiting, deleting, nextToken, partials, partialCollision, cacheDeletedDuringExport,
          siblingExporting, siblingPartial, pendingPersist>>

NoHandle == [phase |-> "none", token |-> 0, hasPartial |-> FALSE]

Init ==
  /\ state = "completed"
  /\ step = "none"
  /\ filePath = "none"
  /\ dbState = "completed"
  /\ dbFilePath = "none"
  /\ cached = TRUE
  /\ handle = NoHandle
  /\ exporters = {}
  /\ stoppers = {}
  /\ retryWaiting = FALSE
  /\ deleting = FALSE
  /\ nextToken = 0
  /\ partials = {}
  /\ partialCollision = FALSE
  /\ cacheDeletedDuringExport = FALSE
  /\ siblingExporting = TRUE
  /\ siblingPartial = TRUE
  /\ pendingPersist = FALSE

IsOwnerRunning(t) ==
  handle.phase = "running" /\ handle.token = t

(* ---- StartSaving: streamCompleted(1) or saveAsFile(1) ---- *)
StartSavingFresh ==
  /\ state \in {"downloading", "completed"}
  /\ filePath = "none"
  /\ handle = NoHandle
  /\ nextToken < MaxToken
  /\ LET tok == nextToken + 1 IN
     /\ nextToken' = tok
     /\ handle' = [phase |-> "running", token |-> tok, hasPartial |-> FALSE]
     /\ exporters' = exporters \cup {[token |-> tok, stage |-> "init"]}
  /\ UNCHANGED <<state, step, filePath, dbState, dbFilePath, cached, stoppers, retryWaiting,
                 deleting, partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial, pendingPersist>>

(* saveAsFile(1) called while handle is STOPPING: queues waiter on stopJob.join() *)
QueueRetryWhileStopping ==
  /\ state # "removed"
  /\ filePath = "none"
  /\ handle.phase = "stopping"
  /\ ~retryWaiting
  /\ retryWaiting' = TRUE
  /\ UNCHANGED <<state, step, filePath, dbState, dbFilePath, cached, handle, exporters, stoppers,
                 deleting, nextToken, partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial, pendingPersist>>

(* Retry waiter wakes after stopJob completes and handle is cleared *)
AdmitQueuedRetry ==
  /\ retryWaiting
  /\ stoppers = {}
  /\ IF state # "removed" /\ filePath = "none" /\ handle = NoHandle /\ nextToken < MaxToken
     THEN LET tok == nextToken + 1 IN
          /\ nextToken' = tok
          /\ handle' = [phase |-> "running", token |-> tok, hasPartial |-> FALSE]
          /\ exporters' = exporters \cup {[token |-> tok, stage |-> "init"]}
          /\ retryWaiting' = FALSE
     ELSE /\ retryWaiting' = FALSE
          /\ UNCHANGED <<nextToken, handle, exporters>>
  /\ UNCHANGED <<state, step, filePath, dbState, dbFilePath, cached, stoppers, deleting,
                 partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial, pendingPersist>>

(* ---- saveStreamAsFile stages ---- *)
EnterSaving(e) ==
  /\ e \in exporters /\ e.stage = "init"
  /\ IF IsOwnerRunning(e.token) /\ state # "removed"
     THEN /\ state' = "downloading"
          /\ step' = "saving"
          /\ handle' = [handle EXCEPT !.hasPartial = TRUE]
          /\ partialCollision' = (partialCollision \/ (e.token \in partials))
          /\ partials' = partials \cup {e.token}
          /\ exporters' = (exporters \ {e}) \cup {[e EXCEPT !.stage = "running"]}
     ELSE /\ exporters' = exporters \ {e}
          /\ handle' = IF handle.token = e.token /\ handle.phase = "running"
                       THEN NoHandle ELSE handle
          /\ UNCHANGED <<state, step, partials, partialCollision>>
  /\ UNCHANGED <<filePath, dbState, dbFilePath, cached, stoppers, retryWaiting, deleting,
                 nextToken, cacheDeletedDuringExport, siblingExporting, siblingPartial, pendingPersist>>

(* onProgress callback: guarded under lockOf(id) by ownership and phase == RUNNING *)
ProgressUpdate(e) ==
  /\ e \in exporters /\ e.stage = "running"
  /\ IF IsOwnerRunning(e.token) /\ step = "saving"
     THEN UNCHANGED vars
     ELSE UNCHANGED vars

(* Active export finishes writing & verifying partial file *)
ExportComplete(e) ==
  /\ e \in exporters /\ e.stage = "running"
  /\ exporters' = (exporters \ {e}) \cup {[e EXCEPT !.stage = "exported"]}
  /\ UNCHANGED <<state, step, filePath, dbState, dbFilePath, cached, handle, stoppers, retryWaiting,
                 deleting, nextToken, partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial, pendingPersist>>

(* Export cancelled (by stopSavingAsFile or deleteTaskNow): deletes its own partial and exits *)
ExportCancelled(e) ==
  /\ e \in exporters /\ e.stage \in {"init", "running", "exported"}
  /\ handle.token = e.token /\ handle.phase \in {"stopping", "deleting"}
  /\ partials' = partials \ {e.token}
  /\ exporters' = exporters \ {e}
  /\ UNCHANGED <<state, step, filePath, dbState, dbFilePath, cached, handle, stoppers, retryWaiting,
                 deleting, nextToken, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial, pendingPersist>>

(* Export fails with StreamExportException: deletes partial, keeps cache if still RUNNING *)
ExportFailed(e) ==
  /\ e \in exporters /\ e.stage = "running"
  /\ partials' = partials \ {e.token}
  /\ exporters' = exporters \ {e}
  /\ IF IsOwnerRunning(e.token) /\ state # "removed"
     THEN /\ state' = "completed"
          /\ step' = "none"
          /\ handle' = NoHandle
          /\ pendingPersist' = TRUE
     ELSE UNCHANGED <<state, step, handle, pendingPersist>>
  /\ UNCHANGED <<filePath, dbState, dbFilePath, cached, stoppers, retryWaiting, deleting,
                 nextToken, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial>>

(* Finalize under lockOf(id): commit COMPLETED + filePath if still RUNNING, else discard partial *)
CommitExport(e) ==
  /\ e \in exporters /\ e.stage = "exported"
  /\ IF IsOwnerRunning(e.token) /\ state # "removed"
     THEN /\ state' = "completed"
          /\ step' = "none"
          /\ filePath' = "mp4"
          /\ partials' = partials \ {e.token}
          /\ handle' = NoHandle
          /\ exporters' = (exporters \ {e}) \cup {[e EXCEPT !.stage = "persisting"]}
     ELSE /\ partials' = partials \ {e.token}
          /\ exporters' = exporters \ {e}
          /\ handle' = IF handle.token = e.token /\ handle.phase = "running"
                       THEN NoHandle ELSE handle
          /\ UNCHANGED <<state, step, filePath>>
  /\ UNCHANGED <<dbState, dbFilePath, cached, stoppers, retryWaiting, deleting, nextToken,
                 partialCollision, cacheDeletedDuringExport, siblingExporting, siblingPartial, pendingPersist>>

(* Two-phase completion: persist COMPLETED + filePath to Room, then removeCached(1) *)
PersistAndRemoveCache(e) ==
  /\ e \in exporters /\ e.stage = "persisting"
  /\ IF state # "removed"
     THEN /\ dbState' = state
          /\ dbFilePath' = filePath
          /\ cached' = FALSE
          /\ pendingPersist' = FALSE
     ELSE UNCHANGED <<dbState, dbFilePath, cached, pendingPersist>>
  /\ exporters' = exporters \ {e}
  /\ UNCHANGED <<state, step, filePath, handle, stoppers, retryWaiting, deleting, nextToken,
                 partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial>>

(* ---- pauseDownload / cancelDownload ---- *)
(* If a Saving handle is present (RUNNING, STOPPING, or DELETING), stopSavingAsFile returns TRUE
   so pauseDownload/cancelDownload never falls through. If handle were prematurely removed while
   state = "downloading", this action would fall through to PAUSED and violate NoPausedOrCancelledInRoom. *)
PauseOrCancel ==
  /\ state = "downloading" \/ handle # NoHandle
  /\ IF handle # NoHandle
     THEN IF handle.phase = "running"
          THEN /\ handle' = [handle EXCEPT !.phase = "stopping"]
               /\ stoppers' = stoppers \cup {[token |-> handle.token]}
               /\ UNCHANGED <<state, step, pendingPersist>>
          ELSE UNCHANGED <<state, step, handle, stoppers, pendingPersist>>
     ELSE /\ state' = "paused"
          /\ step' = "none"
          /\ pendingPersist' = TRUE
          /\ UNCHANGED <<handle, stoppers>>
  /\ UNCHANGED <<filePath, dbState, dbFilePath, cached, exporters, retryWaiting,
                 deleting, nextToken, partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial>>

(* stopJob finishes after handle.job.join(): single lockOf(id) check, keepInCache, remove handle *)
StopFinish(s) ==
  /\ s \in stoppers
  /\ ~\E e \in exporters : e.token = s.token /\ e.stage # "persisting"
  /\ stoppers' = stoppers \ {s}
  /\ IF handle.token = s.token /\ handle.phase = "stopping"
     THEN /\ IF state # "removed" /\ ~(state = "completed" /\ filePath = "mp4")
             THEN /\ state' = "completed"
                  /\ step' = "none"
                  /\ pendingPersist' = TRUE
             ELSE UNCHANGED <<state, step, pendingPersist>>
          /\ handle' = NoHandle
     ELSE UNCHANGED <<state, step, handle, pendingPersist>>
  /\ UNCHANGED <<filePath, dbState, dbFilePath, cached, exporters, retryWaiting, deleting,
                 nextToken, partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial>>

(* Background persist(1) on rowWrites: skips when step = "saving" *)
RunPendingPersist ==
  /\ pendingPersist
  /\ pendingPersist' = FALSE
  /\ IF state # "removed" /\ step # "saving"
     THEN /\ dbState' = state
          /\ dbFilePath' = filePath
     ELSE UNCHANGED <<dbState, dbFilePath>>
  /\ UNCHANGED <<state, step, filePath, cached, handle, exporters, stoppers, retryWaiting,
                 deleting, nextToken, partials, partialCollision, cacheDeletedDuringExport,
                 siblingExporting, siblingPartial>>

(* ---- deleteTaskNow(1) ---- *)
DeleteTask ==
  /\ state # "removed"
  /\ state' = "removed"
  /\ step' = "none"
  /\ dbState' = "removed"
  /\ dbFilePath' = "none"
  /\ pendingPersist' = FALSE
  /\ IF handle # NoHandle
     THEN /\ handle' = [handle EXCEPT !.phase = "deleting"]
          /\ deleting' = TRUE
          /\ UNCHANGED <<cached, partials, cacheDeletedDuringExport>>
     ELSE /\ deleting' = FALSE
          /\ cached' = FALSE
          /\ partials' = {}
          /\ cacheDeletedDuringExport' = (cacheDeletedDuringExport \/ (\E e \in exporters : e.stage # "persisting"))
          /\ UNCHANGED handle
  /\ UNCHANGED <<filePath, exporters, stoppers, retryWaiting, nextToken, partialCollision,
                 siblingExporting, siblingPartial>>

(* deleteTaskNow awaits activeSaving.job.join(), then deletes exact partial, clears handle, deletes cache.
   Never touches siblingPartial! *)
DeleteFinish ==
  /\ deleting
  /\ handle.phase = "deleting"
  /\ ~\E e \in exporters : e.token = handle.token /\ e.stage # "persisting"
  /\ cacheDeletedDuringExport' = (cacheDeletedDuringExport \/ (\E e \in exporters : e.stage # "persisting"))
  /\ partials' = partials \ {handle.token}
  /\ handle' = NoHandle
  /\ cached' = FALSE
  /\ deleting' = FALSE
  /\ UNCHANGED <<state, step, filePath, dbState, dbFilePath, exporters, stoppers, retryWaiting,
                 nextToken, partialCollision, siblingExporting, siblingPartial, pendingPersist>>

Next ==
  \/ StartSavingFresh
  \/ QueueRetryWhileStopping
  \/ AdmitQueuedRetry
  \/ \E e \in exporters : EnterSaving(e)
  \/ \E e \in exporters : ProgressUpdate(e)
  \/ \E e \in exporters : ExportComplete(e)
  \/ \E e \in exporters : ExportCancelled(e)
  \/ \E e \in exporters : ExportFailed(e)
  \/ \E e \in exporters : CommitExport(e)
  \/ \E e \in exporters : PersistAndRemoveCache(e)
  \/ PauseOrCancel
  \/ \E s \in stoppers : StopFinish(s)
  \/ RunPendingPersist
  \/ DeleteTask
  \/ DeleteFinish

Spec == Init /\ [][Next]_vars

(* ---- Invariants ---- *)
ActiveWriters == {e \in exporters : e.stage # "persisting"}

AtMostOneExporter ==
  Cardinality(ActiveWriters) <= 1

NoPausedOrCancelledInRoom ==
  /\ state \notin {"paused", "cancelled"}
  /\ dbState \notin {"paused", "cancelled"}

NoPartialFileCollision ==
  ~partialCollision

CacheKeptUntilPersisted ==
  /\ (state # "removed" /\ dbFilePath = "none") => cached = TRUE
  /\ ~cacheDeletedDuringExport

SiblingIsolatedUnderDelete ==
  siblingExporting => siblingPartial = TRUE

NoOrphanHandleWhenIdle ==
  (ActiveWriters = {} /\ stoppers = {} /\ ~deleting) => handle = NoHandle

NoPartialLeftAfterDelete ==
  (state = "removed" /\ ~deleting /\ ActiveWriters = {}) => (partials = {} /\ ~cached)

=============================================================================

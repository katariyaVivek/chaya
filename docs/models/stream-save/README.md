# Model: Android stream MP4 export (`savingAsFile`) and delete teardown

`StreamSave.tla` models `DownloadManager`'s Android stream MP4 export lifecycle (`SavingAsMp4`) with a single per-task `Saving` state handle synchronized under `lockOf(id)`:

- Single-value `ExportPhase` (`RUNNING`, `STOPPING`, `DELETING`) held in `savingAsFile` until `job.join()` finishes
- Double `pauseDownload` / `cancelDownload` during `SavingAsMp4` (never falls through to `PAUSED` or `CANCELLED` in memory or Room)
- Stop followed by immediate `saveAsFile` retry (awaits unwind before admitting a fresh `RUNNING` handle, with unique task-scoped `<base>.task-<id>-<token>.mp4.saving` partial files)
- `deleteTaskNow` marking `DELETING`, removing the task from `_downloads`, and waiting for `activeSaving.job.join()` before removing its exact partial file and calling `deleteStream(id)`
- Same-title sibling stream isolation under delete (no numbered sibling wildcard sweep)
- Two-phase completion (`commitCompletedLocked` -> awaited `persist(id)` -> `removeCached(id)`)

## Invariants checked

| Rule | Meaning |
|---|---|
| `AtMostOneExporter` | At most one active `saveStreamAsFile` writer coroutine runs per task |
| `NoPausedOrCancelledInRoom` | A stream in `SavingAsMp4` is never persisted as `PAUSED` or `CANCELLED` in memory or Room |
| `NoPartialFileCollision` | Two export attempts never write to the same partial `.saving` file |
| `CacheKeptUntilPersisted` | Media3 cached pieces stay intact until Room persists `COMPLETED` with `filePath`, and `deleteStream` never runs while an exporter is active |
| `SiblingIsolatedUnderDelete` | Deleting a stream never removes a same-title sibling stream's active partial file |
| `NoOrphanHandleWhenIdle` | Once all writers, stoppers, and deletes settle, `savingAsFile[id]` is empty |
| `NoPartialLeftAfterDelete` | After `deleteTaskNow` settles, the task's partial files and cached stream are gone |

## Running TLC

```sh
curl -fsSLO https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  tla2tools.jar" | sha256sum -c -
java -cp tla2tools.jar tlc2.TLC -deadlock -workers auto -metadir /tmp/tlc-stream-save -config StreamSave.cfg StreamSave.tla
```

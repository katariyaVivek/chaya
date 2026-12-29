# Model: ZIP archive runs, packing (`packs`), and crash recovery (Android)

`ArchivePack.tla` is a companion TLA+ model to `../download-refresh/DownloadRefresh.tla` focused on
`DownloadManager`'s ZIP archive lifecycle:

- `storeThenStart` in `startArchive` (`Insert` + `StartFirst`)
- `listArchive` with `askedBy` adoption across pause/resume, plus automatic one-time relist on HTTP 401/403 (`freshness`) and `Try again` forced relist
- `fetchArchiveEntry` transfers, late `onSuccess`/`onFailure` callbacks, run-bound retry timers, deferred post-refresh refusals, and `failRun`
- `packs` table (`Pack(askedBy)`) ensuring at most one coroutine writes `<output>.zipping` at a time, adopting an active
  pack on pause+resume, and deleting `<output>.zipping` while keeping `.items/` intact when stopped
- Two-phase completion (`commitCompletedLocked` -> awaited `persist(id)` -> `folder.deleteRecursively()`)
- Concurrent `resumeDownload` / `resumeWaitingTasks` races under `lockOf(id)`
- `Pause`, `Cancel`, `DeleteTask` / `DeleteFinish` (holding `reservedPaths` until active `packs` and deferred `listing` drains), `StartSecondTask` (a second same-named download claiming a path via `reserveFileName`), arbitrary Room write ordering, and process kill + `restore()`

## Invariants checked

| Rule | Meaning |
|---|---|
| `AtMostOnePacker` | At most one `packNow` coroutine runs per archive task |
| `AtMostOneLister` | At most one `listArchive` coroutine runs per archive task |
| `OneTransfer` | At most one entry HTTP transfer runs per archive task |
| `PauseStands` | Paused, cancelled, waiting, failed, completed, or removed archives have no active transfer |
| `NoCorruptZip` | `<output>.zipping` and `<output>.zip` are never corrupted by overlapping writers |
| `ItemsKeptUntilPersisted` | `.items/` stays intact until `COMPLETED` is persisted to Room |
| `NoOrphanZipping` | Once stopped/completed/deleted and any in-flight packer settles, `<output>.zipping` is gone |
| `RemovedStaysGone` | A deleted archive does not reappear in Room |
| `CompletedHasValidZip` | Any `COMPLETED` archive has a valid `<output>.zip` on disk |
| `NeverStuck` | A `DOWNLOADING` archive always has active work (listing, transfer, callback, retry, or pack) |
| `ReservedUntilPackDrains` | A deleted archive keeps its filename in `reservedPaths` while any `packs` or `listing` coroutine is still running |
| `NoCrossTaskPathCollision` | A second download with the same title never claims the deleted archive's path while `packs`, `listing`, or `deleteTaskNow` cleanup is still active |

## Running TLC

```sh
curl -fsSLO https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  tla2tools.jar" | sha256sum -c -
java -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-archive -config ArchivePack.cfg ArchivePack.tla
```

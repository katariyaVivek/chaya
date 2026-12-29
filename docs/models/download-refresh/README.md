# Model: a looked-up download's refresh, pause and resume (Android)

`DownloadRefresh.tla` is a TLA+ model of a looked-up download in `DownloadManager`: its first store, its runs, denied
(401/403) versus non-denied (network/500/`CouldNotCombine`) failures, gated retry relookups and join-only retries,
atomic run-bound refresh claiming, same-run metadata updates (such as `subtitlePipeline`) during in-flight refreshes,
the step from a finished picture to its sound and on to the join, two-phase completion (committing `COMPLETED` in
memory, persisting to Room before deleting intermediate tracks, and exporting to the gallery asynchronously), while the
person pauses, resumes, taps Try again (twice) or removes it, late successes and failures arrive, Room's writes
(address, state, error kind, metadata) land in any order, and Android ends the app at any point. TLC checks every
interleaving against fifteen rules, for one file (`DownloadRefresh.cfg`) and for a picture and a sound
(`DownloadRefreshTracks.cfg`):

| Rule | What it means for the person |
|---|---|
| `NeverMixed` | a partial file never holds bytes of two different files |
| `PauseStands` | paused, failed, finished or removed, nothing is being fetched |
| `OneTransfer` | one transfer at a time per download |
| `QuiescentBeforeStart` | no new transfer starts while a retiring writer is still active |
| `DiskMatchesStore` | the bytes on disk belong to the address stored in Room, so a restart resumes the right file |
| `WholeIsWhole` | a track's `.part` is renamed to the whole file only once all of it is there |
| `RemovedStaysGone` | a removed download does not come back after a restart |
| `RemovedFilesGone` | once post-quiescence delete cleanup finishes, no retiring writer recreates deleted files |
| `JoinedIsCurrent` | a finished picture-and-sound download holds the file joined from the tracks of the address it has |
| `NeverStuck` | a download that says it is downloading always has a transfer, a callback, a lookup or a join under way |
| `ArtifactsKeptUntilPersisted` | intermediate tracks are never deleted before `COMPLETED` is persisted in Room |
| `NoLeakedGallery` | removing a download never leaves a leaked MediaStore gallery entry once any in-flight export settles |
| `RefreshedRunValid` | the run-scoped refresh claim is always unset or bound to a run no newer than the current run |
| `MetaPreserved` | same-run metadata updates (such as `subtitlePipeline`) survive in-flight link refreshes |
| `ResumeMatchesStartRun` | every resume that claims the download advances directly from the `startRun` it observed (no stale resurrection) |

Run it after changing the run, refresh, pause, resume or completion code, and change the model with the code:

```sh
curl -fsSLO https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  tla2tools.jar" | sha256sum -c -
java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-states -config DownloadRefresh.cfg DownloadRefresh.tla
java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-tracks -config DownloadRefreshTracks.cfg DownloadRefresh.tla
java -XX:+UseParallelGC -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-stream -config DownloadRefreshStream.cfg DownloadRefreshStream.tla
```

`DownloadRefreshStream.tla` (`DownloadRefreshStream.cfg`) models Android HLS/DASH streams across `DownloadManager` and
Media3's `StreamDownloader`: run-tagged `DownloadRequest.data`, async Media3 `STATE_STOPPED` and `STATE_FAILED`
callbacks, offline/online `WAITING_FOR_NETWORK` transitions, atomic `pauseDownload` and `cancelDownload` before
signaling Media3, `retryDeniedStream` (with `startRun`, both `fresh != null` and `fresh == null`, unconditional
`persist(id)` before starting Media3, and silent return when superseded), and `restore()` reconciliation pausing active
Media3 entries whose Room row satisfies `canResume` (`WAITING_FOR_NETWORK`, `PAUSED`, `CANCELLED`, or `FAILED`). It
checks `PauseStands`, `CancelStands`, `NoFailedActiveStream`, `NoHiddenTransfer`, `NeverStuck`,
`ResumeMatchesStartRun`, `RemovedStaysGone`, and `StreamDbNotFailedWhileMedia3Active`.

Each ends with "No error has been found" (about 9,550,000 and 12,375,000 distinct states, ~3.5 min and ~5 min). A rule that
breaks prints the shortest sequence of steps that breaks it; replay that against the code before trusting either.

Modelled retry, refresh, completion and recovery actions:
- `Insert` + `StartFirst`: store-first starter ordering (`startDownload`, `startHttp`, `startStream`, `startArchive`,
  and `addOwnVideo`): `dao.insert` finishes before `synchronized(lockOf(id))` appends the task and starts its transfer.
- `Refused`, `OtherFail`, `JoinFail` + `Callback` + `RetryContinue`: transfers can fail with either a denied error
  (401/403) or a non-denied error (network/500), and joins can fail with `CouldNotCombine` while keeping both whole
  tracks on disk. `Callback` atomically checks `StillRunning(c.run)` and claims the run's refresh budget
  (`refreshedRun' = c.run`) or schedules a run-bound multi-step continuation (`retries`, modelling archive retry timers
  and listing continuations) under `lockOf(id)`, so a stale callback or timer never restarts a stopped or deleted task.
- `ResumeTake` + `ResumeGo`, `TapDirectResume` + `DirectResume`, and `StorageFullFail`: every resume tap records
  `startRun = run` before leaving `lockOf(id)` and requires `run = x.startRun` before claiming the download or failing
  it for low disk space (`checkStorageForResume`), so a stale tap or low-disk check cannot resurrect or overwrite a
  paused or cancelled download. `Pause` and `CancelAll` transition both `downloading` and `waiting`
  (`WAITING_FOR_NETWORK`) atomically under `lockOf(id)` while bumping `run`. Engine resumes compute the eager relookup
  decision under `lockOf(id)` from pre-resume state, failure kind, and whether any track is still missing on disk
  (`failKind = "denied" /\ HasMissingTrack(whole)`), so non-denied failures and join-only retries skip
  `refreshAddresses`. Non-engine resumes (plain HTTP, stream, archive) skip `handovers` and atomically recheck
  `startRun` and `canResume`, bump `run`, apply `DOWNLOADING`, and start the transfer under `lockOf(id)`.
- `UpdateMeta` + `Publish`: same-run metadata updates (such as `updateSubtitlePipeline`) during an in-flight refresh
  survive `Publish` because `refreshAddresses` reads the live task under `lockOf(id)` rather than copying a stale
  snapshot.
- `Finish` + `TrackDone`: both single-file and two-track successes enqueue a callback guarded by `StillRunning(c.run)`.
- `Join` + `CompletePersist`: `Join` (and single-file `TrackDone`) commits `COMPLETED` in memory first while keeping
  intermediate tracks on disk; `CompletePersist` awaits Room persistence (`dbState' = "done"`), deletes intermediate
  tracks afterwards, and launches post-commit gallery export (`exporting' = "active"`).
- `ExportFinish` + `Remove`: `Remove` cancels any in-flight gallery export and deletes an already-exported gallery
  entry; an export that finishes after cancellation or removal deletes its returned MediaStore entry immediately.
- `Crash`: restores both `mem` and `state` from Room (`db`, `dbState`), moves active rows to `paused`, cleans leftover
  work files for completed rows, and restarts pending gallery export when the finished file exists on disk.

Left out: a failure to delete rejected bytes, to join or to write to Room, cancel (removal stands in for it), and
stream-specific Media3 internals.
Bounds: three runs, one ended app, two taps of Resume or Try again in flight.

What the model takes as one step that the code does not yet do in one:

- The 416 that finishes a whole `.part` asked for again is assumed to behave.

Not modelled: a Room write that throws ends the app.

Found with it: two taps of Try again could both take the download, and the later one could write its older copy,
with the expired address, over the fresh address the first had just stored; a restart then resumed fresh bytes from
the expired address. `resumeEngineTask` now takes the download in one step under its lock.

Found when the first store and the two tracks were added (each path replayed in `DownloadManagerRacesTest`):

- A new download was listed before its row was stored. Paused or removed in that moment, it was fetched anyway, and a
  removal could reach Room before the insert, so the download came back after a restart. It is now stored first, then
  listed and started in one step.
- A finished picture went on to its sound after checking that the download was downloading, not that it was still the
  same run. A pause in between fetched the sound while paused; a success from before a pause and resume started the
  sound beside the resumed picture, which then failed, and with a refresh and a restart in between mixed two files.
  The success now renames and moves on in one step, only in its own run.
- A join started before a pause kept its result after a later Try again had looked the link up and started the fresh
  files, finishing the download while they were fetched. A join now keeps its result only for the run that last asked
  for it, and only if the tracks it read are still the ones there; otherwise the tracks there now get their own join.
  (Codex's review found the second half, with fresh tracks that finish while the old join still runs; `JoinedIsCurrent`
  now catches it.)

Found when the resume's wait and Room's writes were modelled as the code has them (#173, each replayed in
`DownloadManagerRacesTest`):

- A resume waited for fresh addresses to be stored, then took the download's lock in a separate step. Two taps of
  Resume both got past the wait; the first resumed, was refused, and its refresh handed the fresh address over; the
  person paused; the second then resumed it and fetched the fresh file while Room still held the expired address. (Two
  taps of Try again did the same when the second lookup found nothing.) A resume now looks for addresses waiting to be
  stored under the lock, and waits again if there are; one that finds another tap's run going stops, as before, rather
  than waiting and resuming the download over a pause or cancel that came later (Codex's review). A resume is stored
  as it takes the download, so a restart lists it as paused, not as the failure it was (with no Try again when the
  failure was a full phone).
- Room's writes were launched coroutines that landed in any order, and `failRun` stored the copy it had made. A
  failure's write that landed after Try again had stored the fresh address put the expired one back; a pause's write
  did the same, and Resume after a restart then fetched the expired file onto fresh bytes. Every write of a download
  now stores it as it is in memory, read and written one at a time (`persist`), the refresh's store too. Storing what
  is in memory made three more things matter, each found by Codex's review and replayed: a pause or cancel now changes
  the download as it is once its transfer is stopped (a success then may have renamed the file), a tap that finds no
  space fails the download as it is and only if no other tap has resumed it, and a download being saved as MP4 is not
  stored until the saving ends (its row keeps what it was). Not in the model: a cancel's write landing after the
  download finished, now covered by the same change.

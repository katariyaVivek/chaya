# Model: a looked-up download's refresh, pause and resume (Android)

`DownloadRefresh.tla` is a TLA+ model of a looked-up download in `DownloadManager`: its first store, its runs, the
fresh addresses it is handed after a 403, the step from a finished picture to its sound and on to the join, while the
person pauses, resumes, taps Try again (twice) or removes it, late successes and refusals arrive, Room is written, and
Android ends the app at any point. TLC checks every interleaving against eight rules, for one file
(`DownloadRefresh.cfg`) and for a picture and a sound (`DownloadRefreshTracks.cfg`):

| Rule | What it means for the person |
|---|---|
| `NeverMixed` | a partial file never holds bytes of two different files |
| `PauseStands` | paused, failed, finished or removed, nothing is being fetched |
| `OneTransfer` | one transfer at a time per download |
| `DiskMatchesStore` | the bytes on disk belong to the address stored in Room, so a restart resumes the right file |
| `WholeIsWhole` | a track's `.part` is renamed to the whole file only once all of it is there |
| `RemovedStaysGone` | a removed download does not come back after a restart |
| `JoinedIsCurrent` | a finished picture-and-sound download holds the file joined from the tracks of the address it has |
| `NeverStuck` | a download that says it is downloading always has a transfer, a callback, a lookup or a join under way |

Run it after changing the run, refresh, pause or resume code, and change the model with the code:

```sh
curl -fsSLO https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  tla2tools.jar" | sha256sum -c -
java -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-states -config DownloadRefresh.cfg DownloadRefresh.tla
java -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-tracks -config DownloadRefreshTracks.cfg DownloadRefresh.tla
```

Each ends with "No error has been found" (about 54,000 and 150,000 distinct states, a few seconds each). A rule that breaks prints the
shortest sequence of steps that breaks it; replay that against the code before trusting either.

Left out: a failure to delete rejected bytes or to join, cancel (removal stands in for it), streams and archives.
Bounds: three runs, one ended app, two taps of Resume or Try again in flight.

What the model takes as one step that the code does not yet do in one (found in review of #172; each is its own piece
of work, and the model should lose the simplification when the code is fixed):

- `ResumeTake` checks the hand-over marker and takes the run at once; `resumeEngineTask` awaits the marker before it
  takes the lock, so a resume can slip in between.
- A queued Room write stores the task as it is when it runs; `failRun` and others store a copy made earlier.
- A pause stops a transfer at once; `HttpDownloader` can still write the buffer it had read, and a 206 for the wrong
  range starts the transfer again from inside the old one.
- Finishing (`completeTask`) is part of the join's step; in the code it is a coroutine (the gallery copy, then Room),
  and a restart restores from the row, while the model restores the state in memory.
- A single file's success, and the 416 that finishes a whole `.part` asked for again, are assumed to behave.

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

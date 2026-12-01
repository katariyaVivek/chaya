# Model: a looked-up download's refresh, pause and resume (Android)

`DownloadRefresh.tla` is a TLA+ model of how `DownloadManager` hands a download fresh addresses after a 403, while
the person pauses, resumes or taps Try again (twice), late refusals arrive, Room is written, and Android ends the app
at any point. TLC checks every interleaving against four rules:

| Rule | What it means for the person |
|---|---|
| `NeverMixed` | a partial file never holds bytes of two different files |
| `PauseStands` | paused, failed or finished, nothing is being fetched |
| `OneTransfer` | one transfer at a time per download |
| `DiskMatchesStore` | the bytes on disk belong to the address stored in Room, so a restart resumes the right file |

Run it after changing the run, refresh, pause or resume code, and change the model with the code:

```sh
curl -fsSLO https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  tla2tools.jar" | sha256sum -c -
java -cp tla2tools.jar tlc2.TLC -deadlock -workers 4 -metadir /tmp/tlc-states -config DownloadRefresh.cfg DownloadRefresh.tla
```

It ends with "No error has been found" (about 26,000 distinct states, a few seconds). A rule that breaks prints the
shortest sequence of steps that breaks it; replay that against the code before trusting either.

Left out: the picture and sound of a joined download (one track is modelled), a failure to delete rejected bytes, and
races older than the refresh work (a pause while a new download is first stored, and the step from a finished
picture to its sound). Bounds: three runs, one ended app, two taps of Resume or Try again in flight.

Found with it: two taps of Try again could both take the download, and the later one could write its older copy,
with the expired address, over the fresh address the first had just stored; a restart then resumed fresh bytes from
the expired address. `resumeEngineTask` now takes the download in one step under its lock.

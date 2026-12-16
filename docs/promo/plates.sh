#!/usr/bin/env bash
# Clean screens of each scene's app, flat and full-window, for the wall of screens. Runs three at a time.
cd "$(dirname "$0")" || exit
shot() { node render.cjs --only "$1" --flat --stills plates/_ --shots "$2" --events "plates/$1.json" > "plates/$1.log" 2>&1; echo "plates: $1 done"; }
mkdir -p plates
shot player 7.0:transcript,10.6:subtitles,13.0:twolang,17.8:highlights,22.0:clip,24.5:timeline,28.6:export &
shot paste 0.4:home,4.2:card &
shot browse 3.0:found,5.2:browse &
wait
shot downloads 3.0:list &
shot grid 4.0:grid &
shot account 3.5:account &
wait
shot search 3.5:search &
shot copied 3.0:copied &
wait
ls plates/*.png | wc -l

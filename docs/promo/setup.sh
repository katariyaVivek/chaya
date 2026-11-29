#!/usr/bin/env bash
# Puts together what the promo is rendered from: the real window (desktop/app/ui and the design system) with a stand-in
# for the app's Rust side, open films for its library, and the title font. Run once; everything it fetches is gitignored.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
cd "$here"

# The window, exactly as the app ships it, with the stand-in loaded before its own script
node "$repo/desktop/app/scripts/assemble-ui.mjs"
rm -rf app && cp -r "$repo/desktop/app/dist" app
sed -i 's#<script type="module" src="main.js"></script>#<script src="/promo-boot.js"></script><script src="/data.js"></script><script src="/mock.js"></script>\n<script type="module" src="main.js"></script>#' app/index.html

# Cabinet Grotesk for titles: its licence keeps it out of git, so each builder downloads it (desktop/design/fonts/README.md)
if [ ! -f fonts/CabinetGrotesk-Variable.ttf ]; then
  mkdir -p fonts && curl -sL -o fonts/cabinet.zip "https://api.fontshare.com/v2/fonts/download/cabinet-grotesk"
  unzip -o -q -j fonts/cabinet.zip '*/TTF/CabinetGrotesk-Variable.ttf' -d fonts
fi
cp fonts/CabinetGrotesk-Variable.ttf app/design/fonts/

# Films from the Blender Foundation (CC BY 3.0), their subtitles, and photos from Unsplash via picsum.photos
mkdir -p media/pics
B=https://download.blender.org
[ -f media/tos.mp4 ] || { curl -sL -o media/tos720.mov "$B/demo/movies/ToS/tears_of_steel_720p.mov"
  ffmpeg -v error -y -i media/tos720.mov -c:v copy -c:a aac -b:a 160k -movflags +faststart media/tos.mp4; }
for l in en es; do [ -f "media/TOS-$l.srt" ] || curl -sL -o "media/TOS-$l.srt" "$B/demo/movies/ToS/subtitles/TOS-$l.srt"; done
for t in 36 118 131 330; do [ -f "media/tos_$t.jpg" ] || ffmpeg -v error -y -ss $t -i media/tos.mp4 -frames:v 1 -vf scale=1280:-2 -q:v 3 "media/tos_$t.jpg"; done
[ -f media/sintel_40.jpg ] || ffmpeg -v error -i "$B/durian/movies/Sintel.2010.1080p.mkv" -map 0:v:0 -vf "fps=1/20,scale=960:-2" -frames:v 40 media/sintel_%02d.jpg
for i in 1015 1025 1036 1043 1044 1069 1074 1080 1084 250; do [ -f "media/pics/p$i.jpg" ] || curl -sL -o "media/pics/p$i.jpg" "https://picsum.photos/id/$i/900/900"; done

# The subtitles, highlights, clips, chapters and sound peaks the stand-in serves
ffmpeg -v error -y -i media/tos.mp4 -vn -ac 1 -ar 8000 -f s16le audio_8k.raw
python3 mkdata.py
echo "Ready. Start the server (node serve.cjs), then: ./plates.sh && node all.cjs && ./finish.sh"

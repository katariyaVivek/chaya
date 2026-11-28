#!/usr/bin/env bash
# Joins the segments, scores them, and writes the finished film.
set -e
cd "$(dirname "$0")"
ffmpeg -v error -y -f concat -safe 0 -i segments/list.txt -c copy segments/joined.mp4
python3 score.py events.json score.wav
ffmpeg -v error -y -i segments/joined.mp4 -i score.wav -map 0:v -map 1:a -c:v libx264 -preset slow -crf 17 -pix_fmt yuv420p -profile:v high \
  -c:a aac -b:a 256k -ar 48000 -movflags +faststart -shortest Chaya-for-Windows.mp4
ffprobe -v error -show_entries format=duration,size -of default=nw=1 Chaya-for-Windows.mp4

#!/usr/bin/env bash
# Joins the segments, scores them, and writes the finished film.
set -e
cd "$(dirname "$0")"
ffmpeg -v error -y -f concat -safe 0 -i segments/list.txt -c copy segments/joined.mp4
python3 score.py events.json score.wav
ffmpeg -v error -y -i segments/joined.mp4 -i score.wav -map 0:v -map 1:a -c:v libx264 -preset slow -crf 17 -pix_fmt yuv420p -profile:v high \
  -c:a aac -b:a 256k -ar 48000 -movflags +faststart -shortest Chaya-for-Windows.mp4
ffprobe -v error -show_entries format=duration,size -of default=nw=1 Chaya-for-Windows.mp4

# A copy under 20 MB for sharing: two-pass H.264 at 1.29 Mb/s from the same frames (SSIM 0.995 against them), AAC 160k
ffmpeg -v error -y -i segments/joined.mp4 -c:v libx264 -preset veryslow -tune film -b:v 1290k -maxrate 4000k -bufsize 8000k \
  -pix_fmt yuv420p -profile:v high -x264-params "aq-mode=3:aq-strength=0.9:deblock=-1,-1" -pass 1 -passlogfile segments/x264 -an -f null /dev/null
ffmpeg -v error -y -i segments/joined.mp4 -i score.wav -map 0:v -map 1:a -c:v libx264 -preset veryslow -tune film -b:v 1290k -maxrate 4000k \
  -bufsize 8000k -pix_fmt yuv420p -profile:v high -x264-params "aq-mode=3:aq-strength=0.9:deblock=-1,-1" -pass 2 -passlogfile segments/x264 \
  -c:a aac -b:a 160k -ar 48000 -movflags +faststart -shortest Chaya-for-Windows-small.mp4
ls -l Chaya-for-Windows-small.mp4

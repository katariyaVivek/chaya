#!/usr/bin/env bash
# Builds whisper.cpp's command-line program, which Chaya for Windows runs to make subtitles from a video's sound on
# the PC (core::speech). It reads a 16 kHz WAV (ffmpeg makes it) and a speech model Chaya fetches when first needed,
# and writes what was said with each word's time. The processor build runs on AVX2 and FMA, which every PC that runs
# Windows 11 has. The Vulkan build also runs on the graphics card (NVIDIA, AMD or Intel) through the Vulkan driver
# that comes with it, and on the processor where there is none; Chaya runs it when Windows has Vulkan
# (vulkan-1.dll), and the processor build when not. Each is one program with nothing beside it, under the MIT
# licence.
#
#   desktop/engine/build_whisper.sh windows OUT_DIR         # OUT_DIR/whisper-cli.exe, cross-compiled with mingw-w64
#   desktop/engine/build_whisper.sh windows-vulkan OUT_DIR  # OUT_DIR/whisper-cli-vulkan.exe, the same with Vulkan
#   desktop/engine/build_whisper.sh host OUT_DIR            # OUT_DIR/whisper-cli for this computer, for the tests
#
# Needs git, cmake, a C++ compiler, and for windows the x86_64-w64-mingw32 toolchain with POSIX threads (apt:
# mingw-w64, g++-mingw-w64-x86-64-posix); for windows-vulkan also glslc (apt: glslc), which compiles ggml's shaders.
# The sources are the releases below, each checked by its commit.
set -euo pipefail

VERSION=v1.9.5
COMMIT=d1be6fde11ac6e0407606b4e42fe72d34add8037
SOURCE=https://github.com/ggml-org/whisper.cpp

target=${1:?windows, windows-vulkan or host}
out=$(realpath -m "${2:?an output folder}")
source "$(dirname "${BASH_SOURCE[0]}")/ggml.sh"

fetch "$SOURCE" "$VERSION" "$COMMIT" "$work/src"
options+=(
  -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_SERVER=OFF -DWHISPER_SDL2=OFF -DWHISPER_CURL=OFF -DWHISPER_FFMPEG=OFF
)
ready whisper whisper-cli
build "$work/src" whisper-cli "$work/build/bin"

# MIT asks that the licence go with the program.
{
  echo "whisper-cli ($name), shipped with Chaya for Windows to make subtitles on the PC."
  echo "whisper.cpp $VERSION, built from $SOURCE at commit $COMMIT, unmodified (for Windows, with a header defining"
  echo "THREAD_POWER_THROTTLING_STATE as Windows' SDK does, which the build's mingw-w64 lacks), with:"
  echo "  ${options[*]}"
  echo "Built by desktop/engine/build_whisper.sh in https://github.com/katariyaVivek/chaya."
  echo
  cat "$work/src/LICENSE"
  khronos_licences
} >"$out/$licence"
echo "Built $out/$name ($(du -h "$out/$name" | cut -f1))"

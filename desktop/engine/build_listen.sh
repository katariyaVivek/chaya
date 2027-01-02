#!/usr/bin/env bash
# Builds chaya-listen (desktop/engine/listen), which Chaya for Windows runs to make subtitles with Cohere Transcribe on
# the PC (core::speech), on transcribe.cpp, which is built into it. It takes the same arguments as chaya-listen and
# writes the same JSON. As with chaya-listen (build_whisper.sh), the processor build runs on AVX2 and FMA, and the
# Vulkan build also runs on the graphics card, and is run only when Windows has Vulkan (vulkan-1.dll). Each is one
# program with nothing beside it, under the MIT licence.
#
#   desktop/engine/build_listen.sh windows OUT_DIR         # OUT_DIR/chaya-listen.exe, cross-compiled with mingw-w64
#   desktop/engine/build_listen.sh windows-vulkan OUT_DIR  # OUT_DIR/chaya-listen-vulkan.exe, the same with Vulkan
#   desktop/engine/build_listen.sh host OUT_DIR            # OUT_DIR/chaya-listen for this computer, for the tests
#
# Needs what build_whisper.sh needs: git, cmake, ninja, a C++ compiler, and for windows mingw-w64 with POSIX threads;
# for windows-vulkan also glslc. The sources are the releases below, each checked by its commit.
set -euo pipefail

VERSION=v0.6.0
COMMIT=fcdf11ce393741db1bf7a84c9d3b6d74c6684866
SOURCE=https://github.com/handy-computer/transcribe.cpp

target=${1:?windows, windows-vulkan or host}
out=$(realpath -m "${2:?an output folder}")
source "$(dirname "${BASH_SOURCE[0]}")/ggml.sh"
listen=$(realpath "$(dirname "${BASH_SOURCE[0]}")/listen")

fetch "$SOURCE" "$VERSION" "$COMMIT" "$work/src"
options+=("-DTRANSCRIBE_SOURCE=$work/src")
if [ "$target" = windows-vulkan ]; then options+=(-DTRANSCRIBE_VULKAN=ON); fi
ready listen chaya-listen
build "$listen" chaya-listen "$work/build/out"

# MIT asks that the licences go with the program.
{
  echo "chaya-listen ($name), shipped with Chaya for Windows to make subtitles on the PC."
  echo "Chaya's own (desktop/engine/listen in https://github.com/katariyaVivek/chaya), on"
  echo "transcribe.cpp $VERSION, built from $SOURCE at commit $COMMIT, unmodified (for Windows, with a header defining"
  echo "THREAD_POWER_THROTTLING_STATE as Windows' SDK does, which the build's mingw-w64 lacks), with:"
  echo "  ${options[*]}"
  echo "Built by desktop/engine/build_listen.sh."
  echo
  cat "$work/src/LICENSE"
  echo
  cat "$work/src/THIRD-PARTY-LICENSES.md"
  khronos_licences
} >"$out/$licence"
echo "Built $out/$name ($(du -h "$out/$name" | cut -f1))"

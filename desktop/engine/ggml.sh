# What build_whisper.sh and build_listen.sh share: programs built on ggml, for this computer or cross-compiled for
# Windows, for the processor or with Vulkan. Sourced by them with $target and $out set; not run by itself.

# For windows-vulkan, Khronos' headers for Vulkan and SPIR-V, and the list of what vulkan-1.dll exports (from its
# loader's source), which mingw-w64's dlltool makes the import library from: nothing of them but the headers is in
# the program, and vulkan-1.dll is Windows' own, installed with the graphics driver.
VULKAN=v1.4.309
VULKAN_HEADERS=952f776f6573aafbb62ea717d871cd1d6816c387
VULKAN_LOADER=809941a4ca137df69dc9c6e8eb456bd70309197c
SPIRV=vulkan-sdk-1.4.309.0
SPIRV_HEADERS=09913f088a1197aba4aefd300a876b2ebbaa3391
KHRONOS=https://github.com/KhronosGroup

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Clones repository $1 at tag $2 into $4, and checks it is commit $3.
fetch() {
  git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$2" "$1" "$4"
  local actual
  actual=$(git -C "$4" rev-parse HEAD)
  if [ "$actual" != "$3" ]; then
    echo "$1 $2 is commit $actual, expected $3. Not building it." >&2
    exit 1
  fi
}

options=(
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF
  # Not this computer's processor but every one since 2013: AVX2, FMA and F16C. ggml's own threads, not OpenMP's,
  # so nothing else needs to come with it.
  -DGGML_NATIVE=OFF -DGGML_AVX=ON -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON -DGGML_OPENMP=OFF
)

# Readies $options for $target and, for program $2 ("whisper-cli"), sets $program and $name, its file as it is built and
# as it is shipped, $strip, and $licence, the name of its licence's file, from $1 ("whisper").
ready() {
  program=$2
  case "$target" in
    windows | windows-vulkan)
      # Ubuntu's mingw-w64 headers predate the Windows 11 hint ggml gives its threads so Windows does not park them on a
      # few cores (THREAD_POWER_THROTTLING_STATE). Its definition, as Windows' SDK has it, comes in ahead of ggml's C.
      cat >"$work/compat.h" <<'HEADER'
#if defined(_WIN32)
#include <windows.h>
#ifndef THREAD_POWER_THROTTLING_CURRENT_VERSION
typedef struct _THREAD_POWER_THROTTLING_STATE {
  ULONG Version;
  ULONG ControlMask;
  ULONG StateMask;
} THREAD_POWER_THROTTLING_STATE;
#define THREAD_POWER_THROTTLING_CURRENT_VERSION 1
#define THREAD_POWER_THROTTLING_EXECUTION_SPEED 0x1
#endif
#endif
HEADER
      options+=(-DCMAKE_SYSTEM_NAME=Windows -DCMAKE_SYSTEM_PROCESSOR=x86_64 "-DCMAKE_C_FLAGS=-include $work/compat.h"
        -DCMAKE_C_COMPILER=x86_64-w64-mingw32-gcc-posix -DCMAKE_CXX_COMPILER=x86_64-w64-mingw32-g++-posix
        -DCMAKE_RC_COMPILER=x86_64-w64-mingw32-windres
        "-DCMAKE_EXE_LINKER_FLAGS=-static -static-libgcc -static-libstdc++")
      program=$program.exe
      strip=x86_64-w64-mingw32-strip
      name=$program
      licence=$1-LICENSE.txt
      if [ "$target" = windows-vulkan ]; then
        fetch "$KHRONOS/Vulkan-Headers" "$VULKAN" "$VULKAN_HEADERS" "$work/vulkan-headers"
        fetch "$KHRONOS/Vulkan-Loader" "$VULKAN" "$VULKAN_LOADER" "$work/vulkan-loader"
        fetch "$KHRONOS/SPIRV-Headers" "$SPIRV" "$SPIRV_HEADERS" "$work/spirv-headers"
        mkdir -p "$work/vulkan/include" "$work/vulkan/lib"
        cp -r "$work/vulkan-headers/include/." "$work/spirv-headers/include/." "$work/vulkan/include/"
        x86_64-w64-mingw32-dlltool -d "$work/vulkan-loader/loader/vulkan-1.def" -D vulkan-1.dll \
          -l "$work/vulkan/lib/libvulkan-1.a"
        # ggml looks for SPIR-V's headers by their CMake package, which installing them writes.
        cmake -S "$work/spirv-headers" -B "$work/spirv-build" -DCMAKE_INSTALL_PREFIX="$work/spirv" \
          -DSPIRV_HEADERS_ENABLE_TESTS=OFF >"$work/log" 2>&1 && cmake --install "$work/spirv-build" >>"$work/log" 2>&1 ||
          { tail -n 30 "$work/log" >&2; exit 1; }
        options+=(-DGGML_VULKAN=ON "-DVulkan_INCLUDE_DIR=$work/vulkan/include"
          "-DVulkan_LIBRARY=$work/vulkan/lib/libvulkan-1.a" "-DVulkan_GLSLC_EXECUTABLE=$(command -v glslc)"
          "-DSPIRV-Headers_DIR=$work/spirv/share/cmake/SPIRV-Headers")
        name=${program%.exe}-vulkan.exe
        licence=$1-vulkan-LICENSE.txt
      fi
      ;;
    host)
      strip=strip
      name=$program
      licence=$1-LICENSE.txt
      ;;
    *)
      echo "Build for windows, windows-vulkan or host, not $target." >&2
      exit 1
      ;;
  esac
}

# Builds CMake target $2 of the sources in $1, quiet unless it fails, then with the end of what it said, and puts the
# program, found in $3, in $out.
build() {
  cmake -S "$1" -B "$work/build" -G Ninja "${options[@]}" >"$work/log" 2>&1 &&
    cmake --build "$work/build" --target "$2" -j"$(nproc)" >>"$work/log" 2>&1 ||
    { tail -n 60 "$work/log" >&2; exit 1; }
  mkdir -p "$out"
  cp "$3/$program" "$out/$name"
  "$strip" "$out/$name"
}

# The Khronos headers' licences, for the Vulkan build's licence file.
khronos_licences() {
  [ "$target" = windows-vulkan ] || return 0
  echo
  echo "With the headers of Khronos' Vulkan-Headers $VULKAN ($KHRONOS/Vulkan-Headers, commit $VULKAN_HEADERS) and"
  echo "SPIRV-Headers $SPIRV ($KHRONOS/SPIRV-Headers, commit $SPIRV_HEADERS), under these licences:"
  echo
  cat "$work/vulkan-headers/LICENSE.md"
  echo
  cat "$work/spirv-headers/LICENSE"
}

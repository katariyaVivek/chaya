# What listens for Chaya's "Make subtitles", on the phone's processor only: transcribe.cpp, which runs Cohere Transcribe
# and Parakeet, at the version Chaya for Windows uses (desktop/engine/build_listen.sh), fetched by its commit, with
# one patch (patches/) and a small bridge (chaya_transcribe.c); and TinyASR (tinyasr.cmake).
cmake_minimum_required(VERSION 3.22.1)
project(chaya_speech C CXX)

# The patch makes the models nearly twice as fast on ARM: a matrix is laid out for ggml's ARM matrix code as it is read,
# which transcribe.cpp doesn't ask for, and attention over a length that isn't a multiple of four uses the quick code too.
# The sources are named after the patch, so a changed patch is applied to fresh ones, once.
set(TRANSCRIBE_PATCH ${CMAKE_CURRENT_SOURCE_DIR}/patches/transcribe-fast-weights.patch)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${TRANSCRIBE_PATCH})
file(SHA256 ${TRANSCRIBE_PATCH} PATCH_SUM)
string(SUBSTRING ${PATCH_SUM} 0 8 PATCH_SUM)
set(SOURCES transcribe-${PATCH_SUM})

include(FetchContent)
FetchContent_Declare(
    ${SOURCES}
    UPDATE_DISCONNECTED ON
    PATCH_COMMAND git apply --whitespace=nowarn ${TRANSCRIBE_PATCH}
    GIT_REPOSITORY https://github.com/handy-computer/transcribe.cpp
    # v0.6.0
    GIT_TAG fcdf11ce393741db1bf7a84c9d3b6d74c6684866
    GIT_SHALLOW FALSE
)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
FetchContent_GetProperties(${SOURCES})
if(NOT ${SOURCES}_POPULATED)
    FetchContent_Populate(${SOURCES})
endif()
set(transcribe_SOURCE_DIR ${${SOURCES}_SOURCE_DIR})
set(transcribe_BINARY_DIR ${${SOURCES}_BINARY_DIR})
# It looks for its headers under the top of the build, which here is this folder
include_directories(${transcribe_SOURCE_DIR}/include)
add_subdirectory(${transcribe_SOURCE_DIR} ${transcribe_BINARY_DIR} EXCLUDE_FROM_ALL)

# Only the bridge's own functions are left visible, so the linker drops what Chaya doesn't call; and 16 KB pages
# (Android 15 and newer phones)
set(SMALL "-Wl,--exclude-libs,ALL" "-Wl,--gc-sections" "-Wl,-z,max-page-size=16384")

add_library(chaya_transcribe SHARED chaya_transcribe.c)
target_link_libraries(chaya_transcribe PRIVATE transcribe log)
set_target_properties(chaya_transcribe PROPERTIES LINKER_LANGUAGE CXX)
target_link_options(chaya_transcribe PRIVATE ${SMALL})

# The same transcribe.cpp built a second time for phones whose cores do half-precision arithmetic and dot products
# (ARMv8.2: every Cortex-A55, A75 and newer): its fast paths are compiled in only when the target says so, and it does
# no choosing at run time without loading its parts from files, which an APK's uncompressed libraries are not. The
# baseline above stays for older phones (Cortex-A53 alone). Transcriber.kt picks one by the phone's /proc/cpuinfo. Built
# as a separate CMake project so the two never share targets.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    include(ExternalProject)
    set(FAST_DIR ${CMAKE_BINARY_DIR}/transcribe-fp16)
    set(FAST_LIBS
        ${FAST_DIR}/src/libtranscribe.a
        ${FAST_DIR}/ggml/src/libggml.a
        ${FAST_DIR}/ggml/src/libggml-cpu.a
        ${FAST_DIR}/ggml/src/libggml-base.a)
    ExternalProject_Add(transcribe_fp16
        SOURCE_DIR ${transcribe_SOURCE_DIR}
        BINARY_DIR ${FAST_DIR}
        DOWNLOAD_COMMAND ""
        CMAKE_GENERATOR ${CMAKE_GENERATOR}
        CMAKE_ARGS
            -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}
            -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}
            -DANDROID_ABI=${ANDROID_ABI}
            -DANDROID_PLATFORM=${ANDROID_PLATFORM}
            -DANDROID_STL=${ANDROID_STL}
            -DCMAKE_BUILD_TYPE=Release
            -DCMAKE_C_FLAGS=${CMAKE_C_FLAGS}
            -DCMAKE_CXX_FLAGS=${CMAKE_CXX_FLAGS}
            -DTRANSCRIBE_BUILD_EXAMPLES=OFF
            -DTRANSCRIBE_BUILD_TESTS=OFF
            -DTRANSCRIBE_INSTALL=OFF
            -DBUILD_SHARED_LIBS=OFF
            -DGGML_OPENMP=OFF
            -DGGML_NATIVE=OFF
            -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16
        INSTALL_COMMAND ""
        BUILD_BYPRODUCTS ${FAST_LIBS})

    add_library(chaya_transcribe_fp16 SHARED chaya_transcribe.c)
    add_dependencies(chaya_transcribe_fp16 transcribe_fp16)
    target_compile_definitions(chaya_transcribe_fp16 PRIVATE TRANSCRIBE_STATIC)
    target_link_libraries(chaya_transcribe_fp16 PRIVATE ${FAST_LIBS} log m)
    # transcribe.cpp is C++: linked with the C++ library, as the baseline's target brings it
    set_target_properties(chaya_transcribe_fp16 PROPERTIES LINKER_LANGUAGE CXX)
    target_link_options(chaya_transcribe_fp16 PRIVATE ${SMALL})
endif()

include(tinyasr.cmake)

# TinyASR (https://github.com/dkaraush/tinyasr, Apache-2.0) for Chaya's "Make subtitles": a Rust library with no
# dependencies of its own, fetched by its commit and built unmodified as a static library, with a small bridge
# (chaya_tinyasr.c). It picks its fast paths for the phone's cores as it runs, so one build does for every phone.
#
# By commit, not from crates.io: the version published there is older, with another API, and was not the one tried.
set(TINYASR_COMMIT 82df8aaa266baacd80f54f80459028dd24e55b31)
set(TINYASR_DIR ${CMAKE_BINARY_DIR}/tinyasr-src)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(TINYASR_TARGET aarch64-linux-android)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(TINYASR_TARGET x86_64-linux-android)
else()
    message(FATAL_ERROR "TinyASR is not set up for ${ANDROID_ABI}")
endif()

# An IDE's build may not have cargo on its PATH
find_program(CARGO cargo HINTS $ENV{CARGO_HOME}/bin $ENV{HOME}/.cargo/bin NO_CMAKE_FIND_ROOT_PATH)
find_program(RUSTC rustc HINTS $ENV{CARGO_HOME}/bin $ENV{HOME}/.cargo/bin NO_CMAKE_FIND_ROOT_PATH)
if(CARGO AND RUSTC)
    execute_process(COMMAND ${RUSTC} --print target-libdir --target ${TINYASR_TARGET}
        OUTPUT_VARIABLE TINYASR_STD OUTPUT_STRIP_TRAILING_WHITESPACE ERROR_QUIET)
endif()
if(NOT TINYASR_STD OR NOT EXISTS "${TINYASR_STD}")
    message(FATAL_ERROR "Chaya for Android needs Rust for ${TINYASR_TARGET} (https://rustup.rs), then: "
        "rustup target add aarch64-linux-android x86_64-linux-android")
endif()

# Only its source: the repository also holds 1.3 GB of models, which git leaves behind here
find_program(GIT git REQUIRED NO_CMAKE_FIND_ROOT_PATH)
function(tinyasr_git)
    execute_process(COMMAND ${GIT} -C ${TINYASR_DIR} ${ARGN} RESULT_VARIABLE failed ERROR_VARIABLE why OUTPUT_QUIET)
    if(failed)
        message(FATAL_ERROR "TinyASR's source could not be fetched (git ${ARGN}): ${why}")
    endif()
endfunction()
set(TINYASR_FETCHED ${TINYASR_DIR}/.chaya-${TINYASR_COMMIT})
if(NOT EXISTS ${TINYASR_FETCHED})
    file(REMOVE_RECURSE ${TINYASR_DIR})
    file(MAKE_DIRECTORY ${TINYASR_DIR})
    tinyasr_git(init --quiet)
    tinyasr_git(remote add origin https://github.com/dkaraush/tinyasr.git)
    tinyasr_git(config remote.origin.promisor true)
    tinyasr_git(config remote.origin.partialclonefilter blob:none)
    tinyasr_git(config core.sparseCheckout true)
    file(WRITE ${TINYASR_DIR}/.git/info/sparse-checkout "/src/\n/include/\n/Cargo.toml\n/LICENSE\n")
    tinyasr_git(fetch --quiet --depth 1 --filter=blob:none origin ${TINYASR_COMMIT})
    tinyasr_git(checkout --quiet --detach ${TINYASR_COMMIT})
    file(TOUCH ${TINYASR_FETCHED})
endif()

set(TINYASR_BUILD ${CMAKE_BINARY_DIR}/tinyasr-build)
set(TINYASR_LIB ${TINYASR_BUILD}/${TINYASR_TARGET}/release/libtinyasr.a)
add_custom_command(
    OUTPUT ${TINYASR_LIB}
    # Offline: it has no dependencies to fetch, so one added there would stop the build here
    COMMAND ${CMAKE_COMMAND} -E env CARGO_TARGET_DIR=${TINYASR_BUILD}
        ${CARGO} rustc --release --offline --quiet --lib --crate-type staticlib --features c-api
        --target ${TINYASR_TARGET} --manifest-path ${TINYASR_DIR}/Cargo.toml
    DEPENDS ${TINYASR_FETCHED}
    COMMENT "Building TinyASR for ${TINYASR_TARGET}"
    VERBATIM)
add_custom_target(tinyasr_static DEPENDS ${TINYASR_LIB})

add_library(chaya_tinyasr SHARED chaya_tinyasr.c)
add_dependencies(chaya_tinyasr tinyasr_static)
target_include_directories(chaya_tinyasr PRIVATE ${TINYASR_DIR}/include)
# Only the bridge's own functions are left visible, so the linker drops what Chaya doesn't call
target_link_libraries(chaya_tinyasr PRIVATE ${TINYASR_LIB} log m dl)
target_link_options(chaya_tinyasr PRIVATE "-Wl,--exclude-libs,ALL" "-Wl,--gc-sections" "-Wl,-z,max-page-size=16384")

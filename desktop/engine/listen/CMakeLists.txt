# chaya-listen and the transcribe.cpp it is built on, whose source build_listen.sh fetches and names in
# TRANSCRIBE_SOURCE.
cmake_minimum_required(VERSION 3.22)
project(chaya_listen C CXX)
set(TRANSCRIBE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
# transcribe.cpp looks for its headers under the top of the build, which here is this folder.
include_directories(${TRANSCRIBE_SOURCE}/include)
add_subdirectory(${TRANSCRIBE_SOURCE} transcribe EXCLUDE_FROM_ALL)
add_executable(chaya-listen chaya-listen.c)
target_link_libraries(chaya-listen PRIVATE transcribe)
set_target_properties(chaya-listen PROPERTIES
    C_STANDARD 11 LINKER_LANGUAGE CXX RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/out)
if(CMAKE_C_COMPILER_ID MATCHES "GNU|Clang")
    target_compile_options(chaya-listen PRIVATE -Wall -Wextra -Werror)
endif()

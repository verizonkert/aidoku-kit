cmake_minimum_required(VERSION 3.22.1)
cmake_policy(SET CMP0054 NEW)
project(aidoku_wamr_jni LANGUAGES C CXX ASM)

include(FetchContent)

set(LOCAL_THIRD_PARTY_DIR "${CMAKE_CURRENT_LIST_DIR}/../../../.cxx/third_party")
if(EXISTS "${LOCAL_THIRD_PARTY_DIR}/wamr/CMakeLists.txt")
    set(FETCHCONTENT_SOURCE_DIR_WAMR "${LOCAL_THIRD_PARTY_DIR}/wamr" CACHE PATH "" FORCE)
endif()
if(EXISTS "${LOCAL_THIRD_PARTY_DIR}/lexbor/CMakeLists.txt")
    set(FETCHCONTENT_SOURCE_DIR_LEXBOR "${LOCAL_THIRD_PARTY_DIR}/lexbor" CACHE PATH "" FORCE)
endif()

# Map Android ABI to WAMR target architecture & Fast JIT support
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(WAMR_BUILD_TARGET "AARCH64")
    set(WAMR_ENABLE_FAST_JIT_FLAG 0)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(WAMR_BUILD_TARGET "ARMV7A")
    set(WAMR_ENABLE_FAST_JIT_FLAG 0)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(WAMR_BUILD_TARGET "X86_64")
    set(WAMR_ENABLE_FAST_JIT_FLAG 0)
elseif(ANDROID_ABI STREQUAL "x86")
    set(WAMR_BUILD_TARGET "X86_32")
    set(WAMR_ENABLE_FAST_JIT_FLAG 0)
else()
    message(FATAL_ERROR "Unsupported ANDROID_ABI for WAMR: ${ANDROID_ABI}")
endif()

set(WAMR_BUILD_PLATFORM "android")
set(WAMR_BUILD_INTERP 1)
set(WAMR_BUILD_FAST_INTERP 1)
set(WAMR_BUILD_FAST_JIT ${WAMR_ENABLE_FAST_JIT_FLAG})
set(WAMR_BUILD_AOT 0)
set(WAMR_BUILD_JIT 0)
set(WAMR_BUILD_LIBC_BUILTIN 1)
set(WAMR_BUILD_LIBC_WASI 0)
set(WAMR_BUILD_MULTI_MODULE 0)
set(WAMR_BUILD_REF_TYPES 1)
set(WAMR_BUILD_MEMORY_PROFILING 0)
set(WAMR_DISABLE_HW_BOUND_CHECK 1)
set(WAMR_DISABLE_STACK_HW_BOUND_CHECK 1)

FetchContent_Declare(
    wamr
    GIT_REPOSITORY https://github.com/bytecodealliance/wasm-micro-runtime.git
    GIT_TAG        WAMR-2.2.0
    GIT_SHALLOW    TRUE
)
FetchContent_MakeAvailable(wamr)

# Lexbor: fast C HTML5 parser + CSS selector engine (runs 100% in C++, zero JNI round-trips)
set(LEXBOR_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(LEXBOR_BUILD_STATIC ON CACHE BOOL "" FORCE)
set(LEXBOR_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LEXBOR_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LEXBOR_BUILD_SEPARATELY OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    lexbor
    GIT_REPOSITORY https://github.com/lexbor/lexbor.git
    GIT_TAG        v2.4.0
    GIT_SHALLOW    TRUE
)
FetchContent_MakeAvailable(lexbor)

set(WAMR_ROOT_DIR "${wamr_SOURCE_DIR}")
include("${WAMR_ROOT_DIR}/build-scripts/runtime_lib.cmake")

add_library(vmlib STATIC ${WAMR_RUNTIME_LIB_SOURCE})
target_include_directories(vmlib PUBLIC
    "${WAMR_ROOT_DIR}/core/iwasm/include"
    "${WAMR_ROOT_DIR}/core/shared/utils"
)
target_compile_options(vmlib PRIVATE -O3)

if(TARGET lexbor_static)
    target_compile_options(lexbor_static PRIVATE -O3)
endif()

add_library(aidoku-wamr-jni SHARED
    aidoku_wamr_jni.cpp
    aidoku_html_lexbor.cpp
)

target_include_directories(aidoku-wamr-jni PRIVATE
    "${WAMR_ROOT_DIR}/core/iwasm/include"
    "${lexbor_SOURCE_DIR}/source"
)
target_compile_options(aidoku-wamr-jni PRIVATE -O3)

find_library(log-lib log)

if(TARGET iwasm_shared)
    target_link_libraries(iwasm_shared PRIVATE ${log-lib})
    target_compile_options(iwasm_shared PRIVATE -O3)
endif()

target_link_libraries(aidoku-wamr-jni
    PRIVATE
    vmlib
    lexbor_static
    ${log-lib}
)

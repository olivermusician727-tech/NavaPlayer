cmake_minimum_required(VERSION 3.22.1)
project(rubberband_jni CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Rubber Band Library (GPL v2 or later). A copy placed in ./rubberband is used if present;
# otherwise v4.0.0 is fetched, pinned by commit.
set(RUBBERBAND_DIR "${CMAKE_CURRENT_SOURCE_DIR}/rubberband")
if(NOT EXISTS "${RUBBERBAND_DIR}/single/RubberBandSingle.cpp")
  include(FetchContent)
  FetchContent_Declare(rubberband
    GIT_REPOSITORY https://github.com/breakfastquay/rubberband.git
    GIT_TAG 1d95888bec3ae0a17c0c4af791810d5a63f6bc35
    SOURCE_SUBDIR do-not-build) # download only, we compile the single file ourselves
  FetchContent_MakeAvailable(rubberband)
  set(RUBBERBAND_DIR "${rubberband_SOURCE_DIR}")
endif()

add_library(rubberband_jni SHARED
  RubberBandWrapper.cpp
  "${RUBBERBAND_DIR}/single/RubberBandSingle.cpp")
target_include_directories(rubberband_jni PRIVATE "${RUBBERBAND_DIR}")
target_compile_definitions(rubberband_jni PRIVATE USE_BUILTIN_FFT NO_THREADING)
# -O3 in debug builds too: unoptimised DSP stutters.
target_compile_options(rubberband_jni PRIVATE -O3)
if(ANDROID)
  target_link_options(rubberband_jni PRIVATE -Wl,-z,max-page-size=16384)
endif()

cmake_minimum_required(VERSION 3.22.1)
project(rubberband_jni CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Signalsmith Stretch and Signalsmith Linear (both MIT, header only), pinned by commit.
include(FetchContent)
FetchContent_Declare(signalsmith_stretch
  GIT_REPOSITORY https://github.com/Signalsmith-Audio/signalsmith-stretch.git
  GIT_TAG a670068d9aeb64913331d5cc29337b19a457a7df # 1.4.0
  SOURCE_SUBDIR do-not-build) # download only
FetchContent_Declare(signalsmith_linear
  GIT_REPOSITORY https://github.com/Signalsmith-Audio/linear.git
  GIT_TAG de55e6a50ffcf6f8f43f649692d94691c7025151 # 0.6.4, the version Stretch 1.4.0 uses
  SOURCE_SUBDIR do-not-build)
FetchContent_MakeAvailable(signalsmith_stretch signalsmith_linear)

# The library keeps its old name because the Kotlin code loads "rubberband_jni".
add_library(rubberband_jni SHARED RubberBandWrapper.cpp)
target_include_directories(rubberband_jni PRIVATE
  "${signalsmith_stretch_SOURCE_DIR}"
  "${signalsmith_linear_SOURCE_DIR}/include")
# -O3 in debug builds too: unoptimised DSP stutters.
target_compile_options(rubberband_jni PRIVATE -O3)
if(ANDROID)
  target_link_options(rubberband_jni PRIVATE -Wl,-z,max-page-size=16384)
endif()

cmake_minimum_required(VERSION 3.22.1)

project(hdr_lut_camera LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(hdr_lut_camera SHARED
    raw_pipeline.cpp
    jni_bridge.cpp)

target_compile_options(hdr_lut_camera PRIVATE -O3 -Wall -Wextra -Wpedantic)

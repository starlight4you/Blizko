# Copyright © 2026 Starlight
# SPDX-License-Identifier: Apache-2.0
cmake_minimum_required(VERSION 3.22.1)
project(blizko_decoder CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(FFMPEG_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/ffmpeg/${ANDROID_ABI}")

add_library(avcodec STATIC IMPORTED)
set_target_properties(avcodec PROPERTIES IMPORTED_LOCATION "${FFMPEG_ROOT}/lib/libavcodec.a")
add_library(avutil STATIC IMPORTED)
set_target_properties(avutil PROPERTIES IMPORTED_LOCATION "${FFMPEG_ROOT}/lib/libavutil.a")
add_library(swscale STATIC IMPORTED)
set_target_properties(swscale PROPERTIES IMPORTED_LOCATION "${FFMPEG_ROOT}/lib/libswscale.a")

add_library(blizko_decoder SHARED decoder.cpp srtp_native.cpp)
target_include_directories(blizko_decoder PRIVATE "${FFMPEG_ROOT}/include")
target_compile_options(blizko_decoder PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)
target_link_options(blizko_decoder PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
target_link_libraries(blizko_decoder
    avcodec swscale avutil
    GLESv3 EGL android log z m)

add_library(blizko_tsnet SHARED IMPORTED)
set_target_properties(blizko_tsnet PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libblizko_tsnet.so")

add_library(blizko_tsnet_jni SHARED tsnet_jni.cpp)
target_include_directories(blizko_tsnet_jni PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
target_compile_options(blizko_tsnet_jni PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)
target_link_options(blizko_tsnet_jni PRIVATE -Wl,--gc-sections)
target_link_libraries(blizko_tsnet_jni blizko_tsnet log)

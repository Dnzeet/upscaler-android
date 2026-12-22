cmake_minimum_required(VERSION 3.22.1)
project(upscaler_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(ncnn_DIR "${CMAKE_CURRENT_SOURCE_DIR}/ncnn-android-vulkan/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

add_library(upscaler_native SHARED
    realesrgan_engine.cpp
    jni_bridge.cpp
)

find_library(android-lib android)
find_library(jnigraphics-lib jnigraphics)
find_library(log-lib log)

target_link_libraries(upscaler_native
    ncnn
    ${android-lib}
    ${jnigraphics-lib}
    ${log-lib}
)

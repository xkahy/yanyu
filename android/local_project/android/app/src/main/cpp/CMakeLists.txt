cmake_minimum_required(VERSION 3.18.1)
project(playerinterp CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 1.5.64：ncnn-20261020-android-vulkan 预编译包解压出的 arm64-v8a（静态 libncnn.a + glslang/SPIRV + include + cmake 配置）
# 位于 android/app/src/main/cpp/ncnn/arm64-v8a
set(NCNN_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/ncnn/arm64-v8a)
set(ncnn_DIR ${NCNN_ROOT}/lib/cmake/ncnn)
list(APPEND CMAKE_PREFIX_PATH ${NCNN_ROOT})
# Android NDK 工具链默认把 package 查找限制在 NDK sysroot（ONLY）→ 放开才能找到工程内的 ncnnConfig.cmake
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY BOTH)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE BOTH)

find_package(ncnn REQUIRED)

add_library(playerinterp SHARED player_interp.cpp rife/warp.cpp)
target_include_directories(playerinterp PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/rife)
target_link_libraries(playerinterp
        ncnn
        android
        log
        jnigraphics)
target_compile_options(playerinterp PRIVATE -O2)

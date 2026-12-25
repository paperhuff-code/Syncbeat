cmake_minimum_required(VERSION 3.22.1)

project(syncbeat_audio LANGUAGES CXX)

find_package(oboe REQUIRED CONFIG)

add_library(syncbeat_audio SHARED
    AudioEngine.cpp
    jni_bridge.cpp
)

target_compile_features(syncbeat_audio PRIVATE cxx_std_17)

target_compile_options(syncbeat_audio PRIVATE
    -Wall
    -Wextra
    -Werror=return-type
)

target_link_options(syncbeat_audio PRIVATE
    -Wl,-z,max-page-size=16384
)

target_link_libraries(syncbeat_audio
    oboe::oboe
    log
)

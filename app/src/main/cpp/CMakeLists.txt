cmake_minimum_required(VERSION 3.22.1)
project("gameloader_native")

add_library(
    gameloader_native
    SHARED
    native_bridge.c
)

find_library(log-lib log)
target_link_libraries(gameloader_native ${log-lib})

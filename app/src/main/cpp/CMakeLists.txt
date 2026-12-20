cmake_minimum_required(VERSION 3.22.1)
project("gameloader_native")

file(GLOB PICOC_CORE_SRCS "picoc/*.c")
# Exclude standalone CLI main & non-UNIX platforms
list(FILTER PICOC_CORE_SRCS EXCLUDE REGEX ".*(picoc\\.c|platform_ffox\\.c|platform_surveyor\\.c|platform_msvc\\.c)$")

file(GLOB PICOC_STDLIB_SRCS "picoc/cstdlib/*.c")

add_library(
    gameloader_native
    SHARED
    native_bridge.c
    android_stubs.c
    ${PICOC_CORE_SRCS}
    ${PICOC_STDLIB_SRCS}
)

target_include_directories(gameloader_native PRIVATE picoc)
target_compile_definitions(gameloader_native PRIVATE UNIX_HOST)
target_compile_options(gameloader_native PRIVATE -Wno-everything -fPIC)

find_library(log-lib log)
find_library(m-lib m)
find_library(android-lib android)
find_library(jnigraphics-lib jnigraphics)
find_library(egl-lib EGL)
find_library(glesv3-lib GLESv3)
target_link_libraries(gameloader_native ${log-lib} ${m-lib} ${android-lib} ${jnigraphics-lib} ${egl-lib} ${glesv3-lib})

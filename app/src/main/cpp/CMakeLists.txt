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

# Optional Rust kernels staticlib (built by cargo when available).
set(GL_RUST_LIB "${CMAKE_SOURCE_DIR}/../../../../rust/kernels/target/${ANDROID_ABI}/libgl_kernels.a")
if(EXISTS ${GL_RUST_LIB})
    add_library(gl_kernels STATIC IMPORTED)
    set_target_properties(gl_kernels PROPERTIES IMPORTED_LOCATION ${GL_RUST_LIB})
    target_link_libraries(gameloader_native gl_kernels dl m)
    target_compile_definitions(gameloader_native PRIVATE GL_HAS_RUST=1)
    message(STATUS "Rust kernels linked: ${GL_RUST_LIB}")
elseif(DEFINED ENV{CI})
    message(FATAL_ERROR "Rust kernels NOT found at ${GL_RUST_LIB} in CI; refusing to ship without Rust")
else()
    message(WARNING "Rust kernels NOT found at ${GL_RUST_LIB}; building without Rust (bridge reports available:false)")
endif()

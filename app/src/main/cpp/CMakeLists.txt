cmake_minimum_required(VERSION 3.22)
project(mumuru C)

include(FetchContent)
foreach(option BUILD_CXXLIBS BUILD_PROGRAMS BUILD_EXAMPLES BUILD_TESTING BUILD_DOCS
               BUILD_SHARED_LIBS WITH_OGG ENABLE_MULTITHREADING INSTALL_MANPAGES
               INSTALL_PKGCONFIG_MODULES INSTALL_CMAKE_CONFIG_MODULE)
    set(${option} OFF CACHE BOOL "" FORCE)
endforeach()
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
FetchContent_Declare(flac
    URL https://downloads.xiph.org/releases/flac/flac-1.5.0.tar.xz
    URL_HASH SHA256=f2c1c76592a82ffff8413ba3c4a1299b6c7ab06c734dee03fd88630485c2b920
    TLS_VERIFY ON)
FetchContent_MakeAvailable(flac)
# The legacy NDK toolchain reports a lower CMAKE_SYSTEM_VERSION than the
# actual target. API 34 exposes fseeko via a large-file alias on 32-bit ABIs.
target_compile_definitions(FLAC PRIVATE HAVE_FSEEKO=1)

add_library(mumuru_flac SHARED flac.c encode.c)
target_compile_options(mumuru_flac PRIVATE -Wall -Wextra -Werror)
target_link_options(mumuru_flac PRIVATE -Wl,--exclude-libs,ALL)
target_link_libraries(mumuru_flac PRIVATE FLAC::FLAC)

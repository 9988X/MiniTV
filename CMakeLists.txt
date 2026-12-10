cmake_minimum_required(VERSION 3.25)

set(MINITV_VERSION 1.0.0 CACHE STRING "MiniTV release version (MAJOR.MINOR.PATCH)")
if(NOT MINITV_VERSION MATCHES "^[0-9]+\\.[0-9]+\\.[0-9]+$")
    message(FATAL_ERROR "MINITV_VERSION must use MAJOR.MINOR.PATCH")
endif()

project(MiniTV VERSION ${MINITV_VERSION} LANGUAGES C CXX RC)
if(NOT MSVC OR NOT CMAKE_SIZEOF_VOID_P EQUAL 8 OR
   NOT CMAKE_CXX_COMPILER_ARCHITECTURE_ID STREQUAL "x64")
    message(FATAL_ERROR "Build MiniTV with the MSVC x64 toolchain and the Windows SDK")
endif()

set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
include(FetchContent)
set(ZLIB_BUILD_STATIC ON)
set(ZLIB_BUILD_SHARED OFF)
set(ZLIB_BUILD_TESTING OFF)
set(ZLIB_INSTALL OFF)
FetchContent_Declare(zlib
    URL https://zlib.net/fossils/zlib-1.3.2.tar.gz
    URL_HASH SHA256=bb329a0a2cd0274d05519d61c667c062e06990d72e125ee2dfa8de64f0119d16
)
FetchContent_MakeAvailable(zlib)

add_library(MiniTVCore STATIC
    src/MiniTV/Library.cpp
    src/MiniTV/Network.cpp
    src/MiniTV/Playlist.cpp
    src/MiniTV/ProgrammeGuide.cpp
    src/MiniTV/LiveInput.cpp
    src/MiniTV/RtspInput.cpp
    src/MiniTV/TransportStream.cpp
    src/MiniTV/LiveTsReader.cpp
)
target_include_directories(MiniTVCore PUBLIC src/MiniTV)
target_compile_features(MiniTVCore PUBLIC cxx_std_20)
target_compile_definitions(MiniTVCore PUBLIC UNICODE _UNICODE WIN32_LEAN_AND_MEAN NOMINMAX _WIN32_WINNT=0x0A00)
target_compile_options(MiniTVCore PUBLIC $<$<COMPILE_LANGUAGE:CXX>:/W4;/utf-8;/permissive-;/MP>)
target_link_libraries(MiniTVCore PUBLIC windowsapp ws2_32 shlwapi ole32 PRIVATE normaliz xmllite ZLIB::ZLIBSTATIC)

configure_file(src/MiniTV/MiniTV.rc.in MiniTV.rc @ONLY)
add_executable(MiniTV WIN32
    src/MiniTV/MainWindow.cpp
    src/MiniTV/Playback.cpp
    src/MiniTV/VideoView.cpp
    "${CMAKE_CURRENT_BINARY_DIR}/MiniTV.rc"
)
target_link_libraries(MiniTV PRIVATE MiniTVCore comctl32 comdlg32 shell32 dwmapi d3d11 dxgi coremessaging msimg32 uxtheme)
target_link_options(MiniTV PRIVATE /MANIFEST:NO)
set_property(SOURCE "${CMAKE_CURRENT_BINARY_DIR}/MiniTV.rc" PROPERTY OBJECT_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/src/MiniTV/MiniTV.ico;${CMAKE_CURRENT_SOURCE_DIR}/src/MiniTV/app.manifest")

include(CTest)
if(BUILD_TESTING)
    add_executable(MiniTVTests tests/MiniTV.Tests/CoreTests.cpp)
    target_link_libraries(MiniTVTests PRIVATE MiniTVCore)
    add_test(NAME MiniTVCore COMMAND MiniTVTests)
endif()

cmake_minimum_required(VERSION 3.22)
project(oss32 C CXX)

# Harden the release library (set by the release Gradle build): strip symbols, drop the log/giveaway
# strings (CP_RELEASE), map away source paths, and — when the O-MVLL plugin is available (env OMVLL_PLUGIN)
# — obfuscate control flow + encrypt strings. Debug builds leave this OFF so symbols/logs stay for us.
option(CP_HARDEN "Harden the engine for release" OFF)

# Our CarPlay engine as ONE 64-bit library for the app (libcarplay_engine64.so), fdk-aac linked in statically.
# (The directory name is historical: it once built 32-bit replacements for the box's libraries.)

include(FetchContent)

# Fraunhofer FDK AAC v0.1.6 (the box's generation: decoder 2.5.17, encoder 3.4.22).
FetchContent_Declare(fdkaac
    URL https://github.com/mstorsjo/fdk-aac/archive/refs/tags/v0.1.6.tar.gz
    URL_HASH SHA256=adbcd793e406e1b88b3c1c41382d49f8c27371485b823c0fdab69c9124fd2ce3)
FetchContent_GetProperties(fdkaac)
if(NOT fdkaac_POPULATED)
    FetchContent_Populate(fdkaac)
endif()

set(FDK_MODULES libAACdec libAACenc libFDK libMpegTPDec libMpegTPEnc libPCMutils libSBRdec libSBRenc libSYS)
set(FDK_SOURCES "")
set(FDK_INCLUDES "")
foreach(m ${FDK_MODULES})
    file(GLOB s "${fdkaac_SOURCE_DIR}/${m}/src/*.cpp")
    list(APPEND FDK_SOURCES ${s})
    list(APPEND FDK_INCLUDES "${fdkaac_SOURCE_DIR}/${m}/include")
endforeach()
add_library(AAC STATIC ${FDK_SOURCES})
set_target_properties(AAC PROPERTIES POSITION_INDEPENDENT_CODE ON CXX_STANDARD 11)
target_include_directories(AAC PRIVATE ${FDK_INCLUDES})
# 2016-era code: no exceptions/RTTI, and the newer compiler's warnings about it are noise here.
target_compile_options(AAC PRIVATE -O2 -fno-exceptions -fno-rtti -Wno-everything)

# The engine (docs/ALTERNATIVE_ENGINE.md), replacing the box's libSharkCarPlay/CoreUtils/iap2CPP/AppStub.
# Crypto is Monocypher + libtommath (vendored); AAC is the fdk-aac library above.
file(GLOB CP_ENGINE_SRC carplay/*.c)
# cp_desk.c is the host CLI; the AAC impl is chosen per build (fdk on device, stub on host), so exclude
# both codec files from the glob and add the device one explicitly below.
list(REMOVE_ITEM CP_ENGINE_SRC
    ${CMAKE_CURRENT_SOURCE_DIR}/carplay/cp_desk.c
    ${CMAKE_CURRENT_SOURCE_DIR}/carplay/cp_aac_fdk.c
    ${CMAKE_CURRENT_SOURCE_DIR}/carplay/cp_aac_stub.c)
file(GLOB CP_LTM_SRC carplay/third_party/libtommath/*.c)
if(CP_ENGINE_SRC)
    add_library(carplay_engine SHARED
        ${CP_ENGINE_SRC}
        carplay/cp_aac_fdk.c                        # AAC over fdk-aac (libAAC.so)
        carplay/third_party/monocypher/monocypher.c
        carplay/third_party/monocypher/monocypher-ed25519.c
        ${CP_LTM_SRC})
    target_include_directories(carplay_engine PRIVATE carplay ${FDK_INCLUDES})
    target_compile_options(carplay_engine PRIVATE -O2 -Wall -Wno-unused-result -fvisibility=hidden)
    if(CP_HARDEN)
        # Tier 1: drop the giveaway log strings, map away source paths, gc unused code, strip the result.
        target_compile_options(carplay_engine PRIVATE
            -DCP_RELEASE
            -ffunction-sections -fdata-sections
            -ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=cp
            -fvisibility-inlines-hidden)
        target_link_options(carplay_engine PRIVATE -s -Wl,--gc-sections -Wl,--exclude-libs,ALL)
        # Tier 2: O-MVLL (clang plugin) — control-flow flattening + string encryption on the sensitive
        # files, via omvll_config.py. Enabled only when the matching plugin is provided (env OMVLL_PLUGIN).
        if(DEFINED ENV{OMVLL_PLUGIN} AND EXISTS "$ENV{OMVLL_PLUGIN}")
            message(STATUS "CP_HARDEN: O-MVLL obfuscation ON ($ENV{OMVLL_PLUGIN})")
            target_compile_options(carplay_engine PRIVATE
                "SHELL:-fpass-plugin=$ENV{OMVLL_PLUGIN}"
                "SHELL:-Xclang -load -Xclang $ENV{OMVLL_PLUGIN}")
            set_target_properties(carplay_engine PROPERTIES
                C_COMPILER_LAUNCHER "${CMAKE_COMMAND};-E;env;OMVLL_CONFIG=${CMAKE_CURRENT_SOURCE_DIR}/omvll_config.py")
        else()
            message(STATUS "CP_HARDEN: Tier 1 only (O-MVLL plugin not provided via OMVLL_PLUGIN)")
        endif()
    endif()
    find_library(log-lib log)
    target_link_libraries(carplay_engine AAC ${log-lib})   # the fdk-aac target built above
    set_target_properties(carplay_engine PROPERTIES OUTPUT_NAME "carplay_engine64")
endif()

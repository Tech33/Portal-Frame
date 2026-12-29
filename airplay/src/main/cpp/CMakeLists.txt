cmake_minimum_required(VERSION 3.22.1)
project(airplay_jni LANGUAGES C CXX)

set(TP ${CMAKE_CURRENT_SOURCE_DIR}/third_party)
set(UX ${TP}/uxplay/lib)
set(DEPS ${TP}/deps)

# Keep absolute build-machine paths out of __FILE__ strings and debug info.
add_compile_options(-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=.)

# UxPlay core (GPLv3/LGPLv2.1+) with bundled llhttp, playfair, and internal mdnsd.
# Video/mirroring callbacks are rejected at runtime in airplay_jni.cpp; no GStreamer,
# no OpenGL, no MediaCodec video surface, and no dns_sd daemon required.
file(GLOB UX_SOURCES CONFIGURE_DEPENDS
    ${UX}/*.c
    ${UX}/llhttp/*.c
    ${UX}/playfair/*.c
    ${UX}/mdnsd/*.c
)

add_library(uxplay_core STATIC ${UX_SOURCES})
target_include_directories(uxplay_core PUBLIC
    ${UX}
    ${UX}/llhttp
    ${UX}/playfair
    ${UX}/mdnsd
    ${DEPS}/openssl/include
    ${DEPS}/plist/include
)
target_compile_definitions(uxplay_core PRIVATE
    STANDALONE
    NOHOLD
    TARGET_POSIX
    _REENTRANT
    __STDC_CONSTANT_MACROS
    __STDC_LIMIT_MACROS
    _LARGEFILE64_SOURCE
    _FILE_OFFSET_BITS=64
    PLIST_210
    PLIST_230
    OPENSSL_API_COMPAT=0x10101000L
)
target_compile_options(uxplay_core PRIVATE -w)

# Clean-room ALAC decoder (GPLv3) -> 16-bit stereo 44.1 kHz PCM.
add_library(alac_decoder STATIC ${TP}/alac/alac_decoder.c)
target_include_directories(alac_decoder PUBLIC ${TP}/alac)

# Minimal DMAP/DAAP metadata parser (GPLv3).
add_library(dmap_parser STATIC ${TP}/dmap/dmap.c)
target_include_directories(dmap_parser PUBLIC ${TP}/dmap)

add_library(airplay_jni SHARED airplay_jni.cpp)
target_compile_features(airplay_jni PRIVATE cxx_std_17)
target_include_directories(airplay_jni PRIVATE
    ${UX}
    ${TP}/alac
    ${TP}/dmap
    ${DEPS}/openssl/include
    ${DEPS}/plist/include
)

find_library(log-lib log)

target_link_libraries(airplay_jni
    alac_decoder
    dmap_parser
    uxplay_core
    ${DEPS}/plist/lib/${ANDROID_ABI}/libplist-2.0.a
    ${DEPS}/openssl/lib/${ANDROID_ABI}/libcrypto.a
    ${log-lib}
)

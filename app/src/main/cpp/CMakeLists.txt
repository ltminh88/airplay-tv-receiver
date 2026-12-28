cmake_minimum_required(VERSION 3.22.1)
project(airplay_native C CXX)

set(CMAKE_C_STANDARD 17)
set(CMAKE_CXX_STANDARD 17)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -ffile-prefix-map=${CMAKE_SOURCE_DIR}=. -ffile-prefix-map=${CMAKE_BINARY_DIR}=. -ffile-prefix-map=${ANDROID_NDK}=.")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -ffile-prefix-map=${CMAKE_SOURCE_DIR}=. -ffile-prefix-map=${CMAKE_BINARY_DIR}=. -ffile-prefix-map=${ANDROID_NDK}=.")

set(UXPLAY_LIB third_party/UxPlay/lib)

# ---------- OpenSSL (built from source via openssl-cmake) ----------
set(BUILD_OPENSSL ON CACHE BOOL "" FORCE)
set(OPENSSL_BUILD_VERSION "3.4.4" CACHE STRING "" FORCE)
set(CROSS_ANDROID ON CACHE BOOL "" FORCE)
# OpenSSL picks its own Android API level unless told: keep it on the app's minSdk.
string(REGEX MATCH "[0-9]+" AIRPLAY_ANDROID_API "${ANDROID_PLATFORM}")
set(OPENSSL_PARAMS "-D__ANDROID_API__=${AIRPLAY_ANDROID_API}" CACHE STRING "" FORCE)
set(FORWARD_ANDROID_NDK_ROOT "${ANDROID_NDK}" CACHE STRING "" FORCE) # CI

list(PREPEND CMAKE_MODULE_PATH ${CMAKE_CURRENT_SOURCE_DIR}/cmake)
add_subdirectory(third_party/openssl-cmake)

# ---------- libplist (built from submodule source) ----------
set(PLIST_SRC third_party/libplist/src)
set(PLIST_CNARY third_party/libplist/libcnary)

add_library(plist STATIC
    ${PLIST_SRC}/base64.c
    ${PLIST_SRC}/bplist.c
    ${PLIST_SRC}/bytearray.c
    ${PLIST_SRC}/hashtable.c
    ${PLIST_SRC}/jplist.c
    ${PLIST_SRC}/jsmn.c
    ${PLIST_SRC}/oplist.c
    ${PLIST_SRC}/out-default.c
    ${PLIST_SRC}/out-limd.c
    ${PLIST_SRC}/out-plutil.c
    ${PLIST_SRC}/plist.c
    ${PLIST_SRC}/ptrarray.c
    ${PLIST_SRC}/time64.c
    ${PLIST_SRC}/xplist.c
    ${PLIST_CNARY}/cnary.c
    ${PLIST_CNARY}/node.c
    ${PLIST_CNARY}/node_list.c
)
target_include_directories(plist
    PUBLIC third_party/libplist/include
    PRIVATE ${PLIST_SRC} ${PLIST_CNARY}/include
)
target_compile_definitions(plist PRIVATE
    _GNU_SOURCE
    HAVE_STRNDUP
    PACKAGE_VERSION="2.6.0"
)

# ---------- llhttp (embedded in UxPlay) ----------
add_library(llhttp STATIC
    ${UXPLAY_LIB}/llhttp/api.c
    ${UXPLAY_LIB}/llhttp/http.c
    ${UXPLAY_LIB}/llhttp/llhttp.c
)
target_include_directories(llhttp PUBLIC ${UXPLAY_LIB}/llhttp)

# ---------- playfair (embedded in UxPlay) ----------
add_library(playfair STATIC
    ${UXPLAY_LIB}/playfair/hand_garble.c
    ${UXPLAY_LIB}/playfair/modified_md5.c
    ${UXPLAY_LIB}/playfair/omg_hax.c
    ${UXPLAY_LIB}/playfair/playfair.c
    ${UXPLAY_LIB}/playfair/sap_hash.c
)
target_include_directories(playfair PUBLIC ${UXPLAY_LIB}/playfair)

# ---------- UxPlay fixes, applied at configure time ----------
# The submodule pins a public UxPlay tag, so its sources are patched here instead of carrying a
# local-only submodule commit. Each patched copy is compiled in place of the submodule file, is
# regenerated when that file changes, and stops the build if the text to patch is no longer there.
# After OUT_VAR and FILE_NAME come the fixes for that file, three arguments each: FIND REPLACEMENT WHAT.
# The arguments are read by position (ARGV<n>), which keeps the semicolons of C code intact.
function(uxplay_patched_source OUT_VAR FILE_NAME)
    set(source ${UXPLAY_LIB}/${FILE_NAME})
    set(patched ${CMAKE_CURRENT_BINARY_DIR}/uxplay_patched/${FILE_NAME})
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${source})
    math(EXPR leftover "(${ARGC} - 2) % 3")
    if(ARGC LESS 5 OR NOT leftover EQUAL 0)
        message(FATAL_ERROR "uxplay_patched_source(${FILE_NAME}): each fix is FIND REPLACEMENT WHAT")
    endif()
    file(READ ${source} text)
    math(EXPR last "${ARGC} - 1")
    foreach(find_at RANGE 2 ${last} 3)
        math(EXPR replacement_at "${find_at} + 1")
        math(EXPR what_at "${find_at} + 2")
        string(REPLACE "${ARGV${find_at}}" "${ARGV${replacement_at}}" fixed "${text}")
        if(fixed STREQUAL text)
            message(FATAL_ERROR "UxPlay ${FILE_NAME} changed: the ${ARGV${what_at}} fix no longer applies, review it")
        endif()
        set(text "${fixed}")
    endforeach()
    # write only on a real change, so an unrelated re-configure does not recompile and relink the library
    set(on_disk "")
    if(EXISTS ${patched})
        file(READ ${patched} on_disk)
    endif()
    if(NOT on_disk STREQUAL text)
        file(WRITE ${patched} "${text}")
    endif()
    set(${OUT_VAR} ${patched} PARENT_SCOPE)
endfunction()

# Reset the mirror decrypt state on re-key. mirror_buffer_init_aes() runs again whenever the client
# re-SETUPs the mirror stream on a live connection, but it leaves nextDecryptCount (the AES-CTR keystream
# offset) from the previous stream in place: every packet of the new stream then decrypts to garbage, so
# the decoder is fed (fed/s > 0) and never emits a frame (out/s = 0).
# The previous AES context is deliberately NOT freed here (a few hundred bytes per re-key): this runs on
# the httpd thread, and if a client re-keys without a TEARDOWN first the mirror thread may still be
# decrypting with it.
uxplay_patched_source(MIRROR_BUFFER_PATCHED mirror_buffer.c
    "mirror_buffer->aes_ctx = aes_ctr_init(aeskey_video, aesiv_video);"
    "mirror_buffer->aes_ctx = aes_ctr_init(aeskey_video, aesiv_video);\n    mirror_buffer->nextDecryptCount = 0;"
    "re-key")

# Keep the mirror stream when it opens suspended. A codec packet without payload is taken by UxPlay as
# "the client wants a codec we did not advertise", and it closes the mirror stream for good: black screen
# with sound until the user reconnects. An iPhone also sends exactly that packet, flagged "stream stops",
# as its first one when mirroring starts while it has no picture to send (seen on the box, 2026-12-25).
# That one is now skipped and the stream waits for the client to resume. UxPlay master still has the
# unpatched check (read 2026-12-25), so updating the submodule does not bring this fix.
uxplay_patched_source(RAOP_RTP_MIRROR_PATCHED raop_rtp_mirror.c
    "if (payload_size == 0) {"
    "if (payload_size == 0 && video_stream_suspended) {\n                    break;   /* patched in CMakeLists.txt: empty \"stream stops\" marker, wait for the resume */\n                }\n                if (payload_size == 0) {"
    "suspended-start"
    # A signal that lands on this thread (Android sends one to every thread when it writes the
    # process's stack traces, for instance while collecting an ANR report) makes select() and recv()
    # return EINTR. UxPlay takes that for a failure and ends the thread: the picture stops for good.
    "int sock_err = SOCKET_GET_ERROR();\n            logger_log(raop_rtp_mirror->logger, LOGGER_ERR,\n                       \"raop_rtp_mirror error in select"
    "int sock_err = SOCKET_GET_ERROR();\n            if (sock_err == EINTR) continue;   /* patched in CMakeLists.txt: a signal is not a failure */\n            logger_log(raop_rtp_mirror->logger, LOGGER_ERR,\n                       \"raop_rtp_mirror error in select"
    "interrupted wait"
    "if (sock_err == SOCKET_ERRORNAME(EAGAIN) || sock_err == SOCKET_ERRORNAME(EWOULDBLOCK)) continue;"
    "if (sock_err == SOCKET_ERRORNAME(EAGAIN) || sock_err == SOCKET_ERRORNAME(EWOULDBLOCK) || sock_err == EINTR) continue;"
    "interrupted read"
    # Report every hard error on the stream as a lost sender, not only "connection reset". A phone that
    # leaves the network without closing gives "110 Connection timed out" (the keep-alive got no
    # answer): UxPlay then ended the stream quietly and kept the session, so the last picture stayed on
    # the TV until TCP gave up on the control connection, about ten minutes (seen on the box, 2026-12-26).
    "if (sock_err == SOCKET_ERRORNAME(ECONNRESET)) conn_reset = true;"
    "conn_reset = true;   /* patched in CMakeLists.txt: any hard error means the sender is gone */"
    "lost sender (header)"
    "if (errno == SOCKET_ERRORNAME(ECONNRESET)) conn_reset = true;"
    "conn_reset = true;   /* patched in CMakeLists.txt: any hard error means the sender is gone */"
    "lost sender (payload)")

# The same EINTR handling for the two other threads that wait in select(). In httpd.c it ended the
# server thread: the app stayed alive and advertised, with nothing listening on the port.
uxplay_patched_source(HTTPD_PATCHED httpd.c
    "} else if (nfds_set == -1) {\n            int sock_err = SOCKET_GET_ERROR();"
    "} else if (nfds_set == -1) {\n            int sock_err = SOCKET_GET_ERROR();\n            if (sock_err == EINTR) continue;   /* patched in CMakeLists.txt: a signal is not a failure */"
    "interrupted wait")
uxplay_patched_source(RAOP_RTP_PATCHED raop_rtp.c
    "int sock_err = SOCKET_GET_ERROR();\n            logger_log(raop_rtp->logger, LOGGER_ERR,\n                       \"raop_rtp error in select"
    "int sock_err = SOCKET_GET_ERROR();\n            if (sock_err == EINTR) continue;   /* patched in CMakeLists.txt: a signal is not a failure */\n            logger_log(raop_rtp->logger, LOGGER_ERR,\n                       \"raop_rtp error in select"
    "interrupted wait")

# ---------- UxPlay core (all .c except dnssd.c, replaced by our shim) ----------
set(AIRPLAY_SOURCES
    ${UXPLAY_LIB}/airplay_video.c
    ${UXPLAY_LIB}/byteutils.c
    ${UXPLAY_LIB}/compat.c
    ${UXPLAY_LIB}/crypto.c
    ${UXPLAY_LIB}/fairplay_playfair.c
    ${UXPLAY_LIB}/http_request.c
    ${UXPLAY_LIB}/http_response.c
    ${HTTPD_PATCHED}
    ${UXPLAY_LIB}/logger.c
    ${MIRROR_BUFFER_PATCHED}
    ${UXPLAY_LIB}/netutils.c
    ${UXPLAY_LIB}/pairing.c
    ${UXPLAY_LIB}/raop.c
    ${UXPLAY_LIB}/raop_buffer.c
    ${UXPLAY_LIB}/raop_ntp.c
    ${RAOP_RTP_PATCHED}
    ${RAOP_RTP_MIRROR_PATCHED}
    ${UXPLAY_LIB}/srp.c
    ${UXPLAY_LIB}/utils.c
)

# ---------- Apple ALAC reference decoder (Apache 2.0) ----------
set(ALAC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/alac/codec)
set(ALAC_SOURCES
    ${ALAC_DIR}/ALACDecoder.cpp
    ${ALAC_DIR}/ALACBitUtilities.c
    ${ALAC_DIR}/ag_dec.c
    ${ALAC_DIR}/dp_dec.c
    ${ALAC_DIR}/matrix_dec.c
    ${ALAC_DIR}/EndianPortable.c
)

# ---------- Android JNI bridge + dnssd shim ----------
set(BRIDGE_SOURCES
    ${CMAKE_CURRENT_SOURCE_DIR}/android_dnssd_shim.c
    ${CMAKE_CURRENT_SOURCE_DIR}/android_raop_callbacks.c
    ${CMAKE_CURRENT_SOURCE_DIR}/native_bridge.cpp
)

# ---------- Final shared library ----------
add_library(airplay_native SHARED
    ${AIRPLAY_SOURCES}
    ${ALAC_SOURCES}
    ${BRIDGE_SOURCES}
)

target_include_directories(airplay_native PRIVATE
    ${UXPLAY_LIB}
    ${UXPLAY_LIB}/llhttp
    ${UXPLAY_LIB}/playfair
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${ALAC_DIR}
)

target_compile_definitions(airplay_native PRIVATE
    ANDROID
    __STDC_CONSTANT_MACROS
    PLIST_210
    TARGET_RT_LITTLE_ENDIAN=1
)

target_link_libraries(airplay_native
    llhttp
    playfair
    crypto
    plist
    log
    android
)

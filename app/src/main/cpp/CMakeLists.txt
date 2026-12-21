# SPDX-License-Identifier: GPL-2.0-or-later
#
# Native part of rtltcpserver: libusb + librtlsdr (rtl-sdr-blog fork) as
# static libraries, linked into librtltcpserver.so together with the JNI glue.

cmake_minimum_required(VERSION 3.22.1)
project(rtltcpserver C)

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
set(THIRD_PARTY "${REPO_ROOT}/third_party")
set(LIBUSB_DIR "${THIRD_PARTY}/libusb")
set(RTLSDR_DIR "${THIRD_PARTY}/rtl-sdr-blog")

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# -O2 for every build type (added after CMAKE_C_FLAGS_<CONFIG>, so it wins over
# the -O0 of Debug). No build-machine paths in the binaries.
add_compile_options(
    -O2
    "-ffile-prefix-map=${REPO_ROOT}=."
)
if(ANDROID_NDK)
    add_compile_options("-ffile-prefix-map=${ANDROID_NDK}=/ndk")
endif()

# ---------------------------------------------------------------- libusb ----
add_library(usb1 STATIC
    ${LIBUSB_DIR}/libusb/core.c
    ${LIBUSB_DIR}/libusb/descriptor.c
    ${LIBUSB_DIR}/libusb/hotplug.c
    ${LIBUSB_DIR}/libusb/io.c
    ${LIBUSB_DIR}/libusb/sync.c
    ${LIBUSB_DIR}/libusb/strerror.c
    ${LIBUSB_DIR}/libusb/os/linux_usbfs.c
    ${LIBUSB_DIR}/libusb/os/linux_netlink.c
    ${LIBUSB_DIR}/libusb/os/events_posix.c
    ${LIBUSB_DIR}/libusb/os/threads_posix.c
)
target_include_directories(usb1
    PUBLIC  ${LIBUSB_DIR}/libusb
    PRIVATE ${LIBUSB_DIR}/libusb/os ${LIBUSB_DIR}/android
)
target_compile_options(usb1 PRIVATE -w)
target_link_libraries(usb1 PUBLIC log)

# -------------------------------------------------------------- librtlsdr ---
add_library(rtlsdr STATIC
    ${RTLSDR_DIR}/src/librtlsdr.c
    ${RTLSDR_DIR}/src/tuner_e4k.c
    ${RTLSDR_DIR}/src/tuner_fc0012.c
    ${RTLSDR_DIR}/src/tuner_fc0013.c
    ${RTLSDR_DIR}/src/tuner_fc2580.c
    ${RTLSDR_DIR}/src/tuner_r82xx.c
)
target_include_directories(rtlsdr PUBLIC ${RTLSDR_DIR}/include)
# rtlsdr_STATIC: as the fork's own CMake does for its static variant.
# DETACH_KERNEL_DRIVER: the fork's -DDETACH_KERNEL_DRIVER=ON option, so a bound
# dvb_usb_rtl28xxu kernel driver (present on some Android TV kernels) does not
# make claiming interface 0 fail.
target_compile_definitions(rtlsdr PUBLIC rtlsdr_STATIC PRIVATE DETACH_KERNEL_DRIVER=1)
target_compile_options(rtlsdr PRIVATE -w)
target_link_libraries(rtlsdr PUBLIC usb1)

# ------------------------------------------------------------ JNI library ---
add_library(rtltcpserver SHARED rtl_jni.c)
target_compile_options(rtltcpserver PRIVATE -Wall -Wextra)
target_link_libraries(rtltcpserver PRIVATE rtlsdr usb1 log)
# Export only the JNI entry points, not the libusb API of the static archives.
target_link_options(rtltcpserver PRIVATE "-Wl,--exclude-libs,ALL")
# Reproducible builds: the build id depends on the path of the checkout (through the debug
# info), the hash style on the linker's platform, and .comment holds a compiler version string
# that differs between the macOS and Linux NDKs.
target_link_options(rtltcpserver PRIVATE "-Wl,--build-id=none" "-Wl,--hash-style=gnu")
add_custom_command(TARGET rtltcpserver POST_BUILD
    COMMAND "${CMAKE_OBJCOPY}" --remove-section .comment "$<TARGET_FILE:rtltcpserver>"
    VERBATIM)

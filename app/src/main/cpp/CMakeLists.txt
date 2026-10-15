cmake_minimum_required(VERSION 3.22.1)
project(wristai_qjs C)

add_library(wristai_qjs SHARED
    qjs_jni.c
    quickjs/quickjs.c
    quickjs/cutils.c
    quickjs/libregexp.c
    quickjs/libunicode.c
    quickjs/dtoa.c
)

target_include_directories(wristai_qjs PRIVATE quickjs)
target_compile_definitions(wristai_qjs PRIVATE CONFIG_VERSION="2025-04-26" _GNU_SOURCE)
target_compile_options(wristai_qjs PRIVATE -O2 -funsigned-char -Wno-unused-parameter -Wno-sign-compare)
target_link_libraries(wristai_qjs m)

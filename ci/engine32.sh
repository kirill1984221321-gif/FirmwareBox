#!/bin/sh
# runs inside an emulated armv7 Alpine container
set -e
apk add -q build-base python3 py3-setuptools ninja pkgconf glib-dev glib-static zlib-dev zlib-static pcre2-static gettext-static bash flex bison linux-headers git curl xz
OUT=$PWD/out32/jniLibs/armeabi-v7a; mkdir -p $OUT
curl -sSfL https://download.qemu.org/qemu-10.0.2.tar.xz | tar xJ -C /tmp
cd /tmp/qemu-10.0.2
./configure --target-list=aarch64-softmmu --static --without-default-features --enable-tcg --enable-fdt=internal --enable-vvfat
ninja -C build qemu-system-aarch64
strip -o $OUT/libqemu.so build/qemu-system-aarch64
$OUT/libqemu.so --version

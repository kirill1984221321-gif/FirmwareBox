#!/bin/sh
# Build the SENSES qemu-user engine for a native 64-bit ARM Android host.
# The runner/container are aarch64; the guest remains 32-bit ARM (Android 2.3).
set -eu
apk add -q build-base clang lld llvm python3 py3-setuptools ninja meson pkgconf glib-dev glib-static zlib-dev zlib-static pcre2-static gettext-static bash flex bison git curl xz patch
W=$PWD
O=$W/out-senses/jniLibs/arm64-v8a
mkdir -p "$O"
git clone -q --depth 1 https://github.com/Istratii-tech/SENSES.git /tmp/senses
git -C /tmp/senses fetch -q --depth 1 origin 0ec68b7a6733e01174f9a768a0c2410a0871fd67
git -C /tmp/senses checkout -q FETCH_HEAD
cd /tmp
curl -sSfLO https://download.qemu.org/qemu-8.2.4.tar.xz
echo "ecf5537feab92641b99d7482f551f2195d3a5bd34acef9d52bfbff353a607397  qemu-8.2.4.tar.xz" | sha256sum -c
tar xf qemu-8.2.4.tar.xz
cd qemu-8.2.4
for p in /tmp/senses/qemu/patches/*.patch; do
  patch -p1 -N < "$p" >/dev/null || { echo "error: patch $p"; exit 1; }
done
cp /tmp/senses/qemu/src/* linux-user/
./configure --static --disable-pie --target-list=arm-linux-user --disable-system --disable-tools --without-default-features --disable-werror --extra-cflags=-O3
ninja -C build qemu-arm
llvm-strip -o "$O/libqemu_senses.so" build/qemu-arm
# Execute an ARMv7 userspace test under the aarch64 SENSES binary.
mkdir -p /tmp/armroot
curl -sSfL https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/armv7/alpine-minirootfs-3.22.0-armv7.tar.gz | tar xz -C /tmp/armroot
"$O/libqemu_senses.so" -L /tmp/armroot /tmp/armroot/bin/busybox echo SENSES-ARM64-OK >/tmp/senses-arm64.log 2>&1
grep -q SENSES-ARM64-OK /tmp/senses-arm64.log
file "$O/libqemu_senses.so"

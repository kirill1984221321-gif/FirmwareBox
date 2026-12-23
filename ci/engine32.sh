#!/bin/sh
# cross-compiles on x86_64 Alpine against an armv7 musl sysroot: no emulated compiler
set -e
apk add -q build-base clang lld llvm python3 py3-setuptools ninja pkgconf glib-dev bash flex bison git curl xz qemu-arm
S=/sys32
mkdir -p $S/etc/apk && cp -r /etc/apk/keys /etc/apk/repositories $S/etc/apk/
apk -q --root $S --arch armv7 --initdb --no-scripts --update-cache --repositories-file /etc/apk/repositories --keys-dir /usr/share/apk/keys/armv7 add musl-dev linux-headers gcc glib-dev glib-static zlib-dev zlib-static pcre2-static gettext-static busybox-static
OUT=$PWD/out32/jniLibs/armeabi-v7a; mkdir -p $OUT
curl -sSfL https://download.qemu.org/qemu-9.2.4.tar.xz | tar xJ -C /tmp
cd /tmp/qemu-9.2.4
export PKG_CONFIG=pkg-config PKG_CONFIG_LIBDIR=$S/usr/lib/pkgconfig PKG_CONFIG_SYSROOT_DIR=$S
T="--target=armv7-alpine-linux-musleabihf --sysroot=$S"
./configure --cross-prefix=llvm- --cc="clang $T" --host-cc=gcc --target-list=aarch64-softmmu --static --disable-pie --without-default-features --enable-tcg --enable-fdt=internal --enable-vvfat --disable-werror --extra-ldflags=-fuse-ld=lld
ninja -C build qemu-system-aarch64
llvm-strip -o $OUT/libqemu.so build/qemu-system-aarch64
cp $S/bin/busybox.static $OUT/libbusybox32.so
qemu-arm $OUT/libqemu.so --version
qemu-arm $OUT/libqemu.so -M virt -cpu cortex-a57 -m 128 -accel tcg,tb-size=32 -nographic -nic none -monitor none -S </dev/null & P=$!
sleep 20; kill -0 $P; kill $P

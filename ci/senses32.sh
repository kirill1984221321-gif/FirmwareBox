#!/bin/sh
# SENSES engine (GPL-2.0, binder inside qemu-user) cross-compiled for a 32-bit ARM host
set -e
apk add -q build-base clang lld llvm python3 py3-setuptools ninja meson pkgconf glib-dev bash flex bison git curl xz patch qemu-arm
S=/sys32; mkdir -p $S/etc/apk
apk -q --root $S --arch armv7 --initdb --no-scripts --update-cache --repositories-file /etc/apk/repositories --keys-dir /usr/share/apk/keys/armv7 add musl-dev linux-headers gcc glib-dev glib-static zlib-dev zlib-static pcre2-static gettext-static
W=$PWD; O=$W/out-ae32/jniLibs/armeabi-v7a; mkdir -p $O
git clone -q --depth 1 https://github.com/Istratii-tech/SENSES.git /tmp/senses
git -C /tmp/senses fetch -q --depth 1 origin 0ec68b7a6733e01174f9a768a0c2410a0871fd67
git -C /tmp/senses checkout -q FETCH_HEAD
cd /tmp
curl -sSfLO https://download.qemu.org/qemu-8.2.4.tar.xz
echo "ecf5537feab92641b99d7482f551f2195d3a5bd34acef9d52bfbff353a607397  qemu-8.2.4.tar.xz" | sha256sum -c
tar xf qemu-8.2.4.tar.xz; cd qemu-8.2.4
for p in /tmp/senses/qemu/patches/*.patch; do patch -p1 -N <$p >/dev/null || { echo "error: patch $p"; exit 1; }; done
cp /tmp/senses/qemu/src/* linux-user/
# 32-bit hosts run with guest_base != 0, so guest pointers need g2h (on arm64 it is 0 and raw casts worked)
B=linux-user/guest_binder.c
for f in tr-\>data.ptr.buffer tr-\>data.ptr.offsets bwr-\>write_buffer bwr-\>read_buffer; do
  grep -q "(uintptr_t)$(echo "$f" | tr -d '\\')" $B || { echo "error: $f not found"; exit 1; }
  sed -i "s/(uintptr_t)$f/(uintptr_t)g2h_untagged($f)/g" $B
done
python3 $W/ci/time32.py
export PKG_CONFIG=pkg-config PKG_CONFIG_LIBDIR=$S/usr/lib/pkgconfig PKG_CONFIG_SYSROOT_DIR=$S
./configure --cross-prefix=llvm- --cc="clang --target=armv7-alpine-linux-musleabihf --sysroot=$S" --host-cc=gcc --static --disable-pie --target-list=arm-linux-user --disable-system --disable-tools --without-default-features --disable-werror --extra-cflags=-O3 --extra-ldflags=-fuse-ld=lld
ninja -C build qemu-arm
llvm-strip -o $O/libqemu_senses32.so build/qemu-arm
qemu-arm $O/libqemu_senses32.so $S/bin/busybox.static echo SENSES-OK >/tmp/t.log 2>&1 || true
apk -q --root $S --arch armv7 --no-scripts --repositories-file /etc/apk/repositories --keys-dir /usr/share/apk/keys/armv7 add busybox-static
qemu-arm $O/libqemu_senses32.so $S/bin/busybox.static echo SENSES-OK >/tmp/t.log 2>&1 || true
grep -q SENSES-OK /tmp/t.log && echo "::notice::SENSES arm32 ran a test program" || echo "::warning::SENSES arm32 test: $(tail -c 250 /tmp/t.log | tr '\n' ' ')"

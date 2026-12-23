#!/bin/bash
# experiment: AEmulator Plus patched qemu-user, rebuilt for a 32-bit ARM host
set -e
git clone -q --depth 1 --branch v0.0.0.3.23 https://github.com/somerandomusernam2/AEmulator-Plus.git ae
S=ae/native/qemu_kk_new_aemuplus/build_linuxaarch64_zig.sh
sed -i "s/^TRIPLE=.*/TRIPLE=arm-linux-musleabihf/; s/^cpu_family = 'aarch64'/cpu_family = 'arm'/; s/^cpu = 'aarch64'/cpu = 'armv7a'/; s/^wrap gcc cc -target \$TRIPLE/wrap gcc cc -target \$TRIPLE/; s/^wrap g++ c++ -target \$TRIPLE/wrap g++ c++ -target \$TRIPLE/; s/ARM aarch64\.\*static-pie linked/ELF 32-bit.*ARM/" $S
O=$PWD/out-ae32/jniLibs/armeabi-v7a; mkdir -p $O; OUT_DIR=$O bash $S
file $O/*
# helpers that have sources, built with the NDK
CC="$(ls -d $ANDROID_NDK_LATEST_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin)/clang --target=armv7a-linux-androideabi26 -O2"
N=ae/native
$CC -fPIC -shared -o $O/libaemuhost.so $N/hostjni/hostjni.c || echo "FAILED hostjni"
$CC -fPIC -shared -o $O/libglbuf.so $N/glbuf/glbuf.c || echo "FAILED glbuf"
(cd $N/tund && $CC -o $O/libtund64.so tund.c engines.c stack.c) || echo "FAILED tund"
# smoke test: the engine runs a 32-bit ARM program
mkdir -p /tmp/root
curl -sSfL https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/armv7/alpine-minirootfs-3.22.0-armv7.tar.gz | tar xz -C /tmp/root
qemu-arm $O/libqemu_aemuplus_arm.so -L /tmp/root /tmp/root/bin/busybox echo ENGINE-OK >t.log 2>&1 || true
grep -q ENGINE-OK t.log && echo "::notice::arm32 engine ran a test program" || echo "::warning::arm32 engine did not run the test program: $(tail -c 300 t.log | tr "\n" " ")"
echo "::notice::built: $(ls $O | tr '\n' ' ')"

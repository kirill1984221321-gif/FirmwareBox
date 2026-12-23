#!/bin/bash
# experiment: AEmulator Plus patched qemu-user, rebuilt for a 32-bit ARM host
set -e
git clone -q --depth 1 --branch v0.0.0.3.23 https://github.com/somerandomusernam2/AEmulator-Plus.git ae
S=ae/native/qemu_kk_new_aemuplus/build_linuxaarch64_zig.sh
sed -i "s/^TRIPLE=.*/TRIPLE=arm-linux-musleabihf/; s/^cpu_family = 'aarch64'/cpu_family = 'arm'/; s/^cpu = 'aarch64'/cpu = 'armv7a'/; s/^wrap gcc cc -target \$TRIPLE/wrap gcc cc -target \$TRIPLE -mcpu=cortex_a7/; s/^wrap g++ c++ -target \$TRIPLE/wrap g++ c++ -target \$TRIPLE -mcpu=cortex_a7/; s/ARM aarch64\.\*static-pie linked/ELF 32-bit.*ARM/" $S
OUT_DIR=$PWD/out-ae32 bash $S
file out-ae32/*

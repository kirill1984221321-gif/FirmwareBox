#!/bin/sh
# runs inside an arm64 Alpine container
set -e
apk add -q build-base python3 py3-setuptools ninja pkgconf glib-dev glib-static zlib-dev zlib-static pcre2-static gettext-static bash flex bison linux-headers git curl xz linux-virt busybox-static kmod cpio
W=$PWD; OUT=$W/out; mkdir -p $OUT/jniLibs/arm64-v8a $OUT/assets/test
curl -sSfL https://download.qemu.org/qemu-10.0.2.tar.xz | tar xJ -C /tmp
cd /tmp/qemu-10.0.2
./configure --target-list=aarch64-softmmu --static --without-default-features --enable-tcg --enable-fdt=internal --enable-vvfat --extra-ldflags=-Wl,-z,max-page-size=16384
ninja -C build qemu-system-aarch64
strip -o $OUT/jniLibs/arm64-v8a/libqemu.so build/qemu-system-aarch64
# test guest: Alpine kernel + busybox initramfs
K=$(ls /lib/modules | head -1); R=/tmp/rd
mkdir -p $R/bin $R/proc $R/sys $R/dev $R/shared
cp /bin/busybox.static $R/bin/busybox
M="virtio_mmio virtio_blk vfat nls_cp437 nls_iso8859-1 nls_utf8"
for m in $M; do modprobe -S $K --show-depends $m | awk '/^insmod/{print $2}'; done | sort -u | while read f; do mkdir -p $R$(dirname $f); cp $f $R$f; done
cp /lib/modules/$K/modules.* $R/lib/modules/$K/
cat >$R/init <<EOF
#!/bin/busybox sh
/bin/busybox --install -s /bin
mount -t proc proc /proc; mount -t sysfs sys /sys; mount -t devtmpfs dev /dev
for m in $M; do modprobe \$m; done
for d in /dev/vd?1; do mount -t vfat -o ro \$d /shared && break; done
echo FWBOX-READY; echo "Shared files: /shared"
while true; do sh -i; done
EOF
chmod +x $R/init
(cd $R && find . | cpio -o -H newc | gzip -9) >$OUT/assets/test/ramdisk.img
cp /boot/vmlinuz-virt $OUT/assets/test/kernel
# smoke test with the same flags the app uses
mkdir -p /tmp/sh; echo hi >/tmp/sh/a.txt
(sleep 60; echo 'ls /shared; poweroff -f') | timeout 200 $OUT/jniLibs/arm64-v8a/libqemu.so -M virt -cpu cortex-a57 -accel tcg,thread=multi,tb-size=256 -smp 4 -m 512 -nographic -nic none -monitor none -serial stdio -kernel $OUT/assets/test/kernel -initrd $OUT/assets/test/ramdisk.img -append "console=ttyAMA0 quiet loglevel=3" -drive if=none,format=raw,readonly=on,file=fat:/tmp/sh,id=sh -device virtio-blk-device,drive=sh 2>&1 | tee /tmp/boot.log
grep -q FWBOX-READY /tmp/boot.log && grep -q a.txt /tmp/boot.log

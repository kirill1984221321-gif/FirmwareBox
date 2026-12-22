#!/bin/bash
set -e
apt-get install -y -q busybox-static cpio >/dev/null
O=$PWD/out; L=$O/jniLibs/arm64-v8a; A=$O/assets; mkdir -p $L $A/uml $A/alpine /tmp/u /tmp/ui/{bin,proc,sys,dev,n,h}
U=https://github.com/zalexdev/linux-um-arm64/releases/download/prebuilt-20260816
for f in linux stub_exe umnet passt SHA256SUMS; do curl -sSfL $U/$f -o /tmp/u/$f; done
(cd /tmp/u && sha256sum -c --ignore-missing SHA256SUMS)
cp /tmp/u/linux $L/libuml.so; cp /tmp/u/stub_exe $L/libstub.so; cp /tmp/u/umnet $L/libumnet.so; cp /tmp/u/passt $L/libpasst.so
curl -sSfL https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.0-aarch64.tar.gz -o $A/alpine/rootfs.tgz
truncate -s 2G /tmp/blank; mkfs.ext4 -q -F /tmp/blank; gzip -9 -c /tmp/blank >$A/uml/blank
cp /bin/busybox /tmp/ui/bin/
cat >/tmp/ui/udhcpc.sh <<'X'
#!/bin/sh
[ "$1" = bound ] || exit 0
ip addr add $ip/${mask:-24} dev $interface; ip route add default via ${router%% *}
X
cat >/tmp/ui/init <<'X'
#!/bin/busybox sh
/bin/busybox --install -s /bin
mount -t proc proc /proc; mount -t sysfs sys /sys; mount -t devtmpfs dev /dev
mount /dev/ubda /n
if [ -n "$fwtar" ] && [ ! -f /n/.fwbox ]; then
  echo "Unpacking rootfs..."; mount -t hostfs -o "${fwtar%/*}" none /h
  tar xzf "/h/${fwtar##*/}" -C /n; echo "Unpacked, code $?"; [ -e /n/bin/sh ] && touch /n/.fwbox
fi
for i in /sys/class/net/*; do i=${i##*/}; case $i in vec*|eth*) ;; *) continue;; esac; ip link set $i up; udhcpc -i $i -q -n -s /udhcpc.sh; done
mkdir -p /n/etc /n/proc /n/sys /n/dev /n/shared
rm -f /n/etc/resolv.conf; echo "nameserver 1.1.1.1" >/n/etc/resolv.conf
[ -n "$fwshare" ] && mount -t hostfs -o "$fwshare" none /n/shared
chroot /n wget -q -O /dev/null http://dl-cdn.alpinelinux.org/alpine/ && echo FWBOX-NET-OK
for d in proc sys dev; do mount -o move /$d /n/$d; done
echo FWBOX-UML-READY
exec switch_root /n /bin/sh -l
X
chmod +x /tmp/ui/init /tmp/ui/udhcpc.sh $L/*.so
(cd /tmp/ui && find . | cpio -o -H newc | gzip -9) >$A/uml/initrd
# smoke test
sysctl -qw kernel.apparmor_restrict_unprivileged_userns=0 || true
cp /tmp/blank /tmp/disk; mkdir -p /tmp/share /tmp/t; echo hi >/tmp/share/a.txt
(sleep 60; echo 'ls /shared; poweroff -f') | TMPDIR=/tmp/t HOME=/tmp/t timeout 250 $L/libumnet.so --passt $L/libpasst.so --dns 1.1.1.1 -- $L/libuml.so mem=512M ubd0=/tmp/disk fwtar=$A/alpine/rootfs.tgz initrd=$A/uml/initrd rdinit=/init stub_exe=$L/libstub.so panic=-1 con=null con0=fd:0,fd:1 fwshare=/tmp/share >/tmp/uml.log 2>&1 || true
pkill -9 -f "libuml|libpasst|libstub" || true
cat /tmp/uml.log
grep -q FWBOX-UML-READY /tmp/uml.log && grep -q FWBOX-NET-OK /tmp/uml.log

python3 - <<'P'
src = open('ci/guest23.py').read()
src = src[:src.index('def run(t')]
exec(compile(src, 'unpack', 'exec'), {'__name__': 'x'})
P
R=/tmp/g S=/tmp/g/system/bin
say() { echo "::notice::$1 rc=$2%0A$(tr -cd '\11\12\40-\176' <o.log | tail -${3:-12} | cut -c1-130 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}')"; }
qemu-arm --version >o.log 2>&1; say version $?
strace -f -o o.log qemu-arm -L $R -E LD_LIBRARY_PATH=/system/lib $S/sh -c 'echo X' >/dev/null 2>&1; say host-strace $? 18
qemu-arm -d in_asm,int -D o.log -L $R $S/sh -c 'echo X' >/dev/null 2>&1; rc=$?; grep -cE "^IN:" o.log >n; say "guest-blocks=$(cat n)" $rc 10
script -qec "qemu-arm -L $R -E LD_LIBRARY_PATH=/system/lib $S/sh -c 'echo X'" o.log >/dev/null 2>&1; say tty-sh $?
script -qec "qemu-arm -B 0x10000000 -L $R -E LD_LIBRARY_PATH=/system/lib $S/sh -c 'echo X'" o.log >/dev/null 2>&1; say tty-sh-base $?
for f in bin/sh bin/linker lib/libc.so; do debugfs -R "dump /$f /tmp/ref" $R/system.img >/dev/null 2>&1; echo "$f ours=$(md5sum <$R/system/$f | cut -c1-8) debugfs=$(md5sum </tmp/ref | cut -c1-8)"; done >o.log; say compare 0
for f in sh linker; do readelf -hlW $S/$f | grep -E "Type:|Entry|LOAD|INTERP|interpreter|Flags:" ; done >o.log 2>&1; say elf 0 16
sudo sysctl -w vm.mmap_min_addr=4096 >/dev/null
script -qec "qemu-arm -L $R -E LD_LIBRARY_PATH=/system/lib $S/sh -c 'echo GUEST-SH-OK'" o.log >/dev/null 2>&1; say low-stock $?
# the SENSES engine from the last APK build (itself run under emulation here)
RUN=$(gh run list -w apk -s success -L1 --json databaseId -q '.[0].databaseId'); gh run download $RUN -n ae32 -D ae32
E32=$(find ae32 -name libqemu_senses32.so)
script -qec "qemu-arm $E32 -L $R -E LD_LIBRARY_PATH=/system/lib $S/sh -c 'echo GUEST-SH-OK; ls /system/bin/servicemanager'" o.log >/dev/null 2>&1; say low-senses $?
script -qec "timeout -s KILL 15 qemu-arm $E32 -L $R -E LD_LIBRARY_PATH=/system/lib $S/servicemanager" o.log >/dev/null 2>&1; say low-servicemanager $?; pkill -9 -f libqemu_senses32 || true
# executable bits are preserved by Ext4.kt
O="-L $R -E PATH=/system/bin -E LD_LIBRARY_PATH=/system/lib"
script -qec "timeout -s KILL 20 qemu-arm $E32 $O $S/sh -c 'ls /system/bin/servicemanager && echo LS-OK'" o.log >/dev/null 2>&1; say low-ls $?
script -qec "timeout -s KILL 15 qemu-arm $E32 $O $S/servicemanager" o.log >/dev/null 2>&1; rc=$?; pkill -9 -f libqemu_senses32
grep -iE -m12 "signal|fault|abort|addr|binder|error" o.log >h; mv h o.log; say low-sm-head $rc

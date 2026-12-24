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

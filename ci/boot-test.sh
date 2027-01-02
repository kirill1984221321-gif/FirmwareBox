# Android 2.3 first boot: sh, binderd, servicemanager, "service list". Fails the build if they break.
set -u
python3 - <<'P'
src = open('ci/guest23.py').read()
exec(compile(src[:src.index('def run(t')], 'unpack', 'exec'))
P
R=/tmp/g; S=$R/system/bin; E32=$PWD/app/src/main/jniLibs/armeabi-v7a/libqemu_senses32.so
chmod +x "$E32"   # artifacts drop the executable bit
gcc -O1 -Wall -I /tmp/senses/qemu/src native/binderd.c -o /tmp/binderd || exit 1
sudo sysctl -qw vm.mmap_min_addr=4096
BINDERD_TRACE=1 /tmp/binderd /tmp/b.sock >/tmp/bd.log 2>&1 &
export GUEST_BINDER=/tmp/b.sock
O="-L $R -E PATH=/system/bin -E LD_LIBRARY_PATH=/system/lib"
script -qec "timeout -s KILL 300 qemu-arm $E32 $O $S/servicemanager" /tmp/sm.log >/dev/null 2>&1 &
sleep 8
script -qec "timeout -s KILL 40 qemu-arm $E32 $O $S/service list" /tmp/svc.log >/dev/null 2>&1
rc=$?
msg() { tr -cd '\11\12\40-\176' <$1 | grep -v '^Script ' | head -12 | cut -c1-150 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}'; }
echo "::notice::service list rc=$rc%0A$(msg /tmp/svc.log)"
# graphics stage (reported, not yet required): software SurfaceFlinger draws into a plain file
mkdir -p $R/dev/log $R/dev/graphics; for f in main system events radio; do : >$R/dev/log/$f; done
truncate -s 768000 $R/dev/graphics/fb0
echo "0 0 android" >$R/system/lib/egl/egl.cfg   # software OpenGL instead of the SDK emulator host GPU
# init.rc and default.prop live in the ramdisk of the same image
python3 - <<'P'
import gzip, io, urllib.request, zipfile
z = zipfile.ZipFile(io.BytesIO(urllib.request.urlopen('https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip').read()))
d = gzip.decompress(z.read(next(n for n in z.namelist() if n.endswith('ramdisk.img')))); o = 0
while d[o:o+6] == b'070701':
    size, ns = int(d[o+54:o+62], 16), int(d[o+94:o+102], 16); name = d[o+110:o+109+ns].decode()
    start = (o + 110 + ns + 3) & ~3
    if name in ('init.rc', 'init.goldfish.rc', 'default.prop'): open('/tmp/g/' + name, 'wb').write(d[start:start+size])
    if name == 'TRAILER!!!': break
    o = (start + size + 3) & ~3
P
NDKBIN=$(ls -d $ANDROID_NDK_LATEST_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin)
$NDKBIN/clang --target=armv7a-linux-androideabi21 -static -O1 ci/futex.c -o $R/futex-test
script -qec "timeout -s KILL 60 qemu-arm $E32 -L $R $R/futex-test" /tmp/fx.log >/dev/null 2>&1
echo "::notice::futex%0A$(msg /tmp/fx.log)"
gcc -O1 -Wall native/init.c -o /tmp/init || exit 1
printf '#!/bin/sh\nexec %s %s "$@"\n' $(command -v qemu-arm) $E32 >/tmp/engine; chmod +x /tmp/engine
timeout -s KILL 260 /tmp/init $R /tmp/engine vold netd installd media zygote >/tmp/init.log 2>&1 &
sleep 45
: >/tmp/sums; best=0
for i in $(seq 1 30); do sleep 5
  md5sum <$R/dev/graphics/fb0 >>/tmp/sums
  n=$(tr -d '\0' <$R/dev/graphics/fb0 | wc -c); [ $n -gt $best ] && best=$n && cp $R/dev/graphics/fb0 /tmp/best.fb
done
echo "::notice::frames different=$(sort -u /tmp/sums | wc -l) of 30, best_nonzero=$best"
[ -f /tmp/best.fb ] && echo "::notice::shot $(python3 ci/shot.py /tmp/best.fb)"
script -qec "timeout -s KILL 30 qemu-arm $E32 $O $S/service list" /tmp/svc2.log >/dev/null 2>&1
alive=$(pgrep -fc "bin/surfaceflinger"); pixels=$(tr -d '\0' <$R/dev/graphics/fb0 | wc -c)
cat $R/dev/log/main $R/dev/log/system >/tmp/all.bin 2>/dev/null
python3 ci/logcat.py /tmp/all.bin 400 | grep -v "Waiting for service" | tail -22 >/tmp/lc.log
for n in sf ba; do grep -a -vE "^(R[0-9]|PSR)" /tmp/$n.log | grep -a -iE "qemu|signal|abort|fault|assert|error" | head -11 >/tmp/$n.crash; done
grep -a -E "^(R0|R1|PSR)" /tmp/sf.log | head -5 >/tmp/reg.log
tail -12 /tmp/bd.log >/tmp/bdt.log
grep -a -E "PC=|LR=|=0x" /tmp/sf.log >/tmp/bt.log
python3 ci/symbolize.py /tmp/bt.log >/tmp/sym.log 2>&1 || true
grep -a -E "PC=|LR=" "$R/zygote.log" >/tmp/zt.bt 2>/dev/null || true
python3 ci/symbolize.py /tmp/zt.bt >/tmp/zt.sym.log 2>&1 || true
echo "::notice::zygote-symbols%0A$(msg /tmp/zt.sym.log)"
for f in "$R"/binder-*.log; do
  [ -f "$f" ] || continue
  grep -a -iE "warn|invalid|failed|mismatch|not our|unmatched" "$f" | tail -12 >>/tmp/binder-warnings.log
done
[ ! -f /tmp/binder-warnings.log ] || echo "::notice::binder-warnings%0A$(msg /tmp/binder-warnings.log)"
echo "::notice::graphics surfaceflinger=$alive fb_nonzero_bytes=$pixels%0A$(msg /tmp/svc2.log)"
python3 ci/logcat.py /tmp/all.bin 600 | grep -E "^[EWF]/" | grep -iE "heap|memory|ashmem|fd|boot|fatal" | head -14 >/tmp/err.log
grep -a "^init:" /tmp/init.log | head -14 >/tmp/i.log
for n in surfaceflinger zygote; do grep -a -vE "^(R[0-9]|PSR)" $R/$n.log | grep -av "^$" | head -9 | sed "s/^/$n: /"; done >/tmp/s.log 2>&1
echo "::notice::svclog%0A$(msg /tmp/s.log)"
echo "::notice::init%0A$(msg /tmp/i.log)"
python3 ci/logcat.py $R/dev/log/main 3000 | grep -iE "^[EF]/|AndroidRuntime|SystemServer|ActivityManager: (Start|System)|Exception|boot_progress|Launcher" | grep -vE "Waiting for|tty0|fb_sleep" | head -12 >/tmp/zl.log
python3 ci/logcat.py $R/dev/log/main 3000 | grep -E "^E/(AndroidRuntime|Zygote)|Exception|Error:|system_server" | head -9 >/tmp/ex.log
echo "::notice::exception%0A$(sed 's/%/%25/g' /tmp/ex.log | awk '{printf "%s%%0A", $0}')"
echo "::notice::system_server%0A$(sed 's/%/%25/g' /tmp/zl.log | awk '{printf "%s%%0A", $0}')"

# A green boot must mean the guest stayed alive and actually redrew frames.
frames=$(sort -u /tmp/sums | wc -l)
if [ "$alive" -le 0 ]; then
  echo "::error::SurfaceFlinger is not alive after the boot window"
  [ ! -f "$R/surfaceflinger.log" ] || tail -80 "$R/surfaceflinger.log"
  exit 1
fi
if [ "$frames" -le 1 ]; then
  echo "::error::Framebuffer did not change across 30 samples (frames=$frames)"
  exit 1
fi
for crashlog in "$R/zygote.log" "$R/surfaceflinger.log" "$R/bootanimation.log"; do
  if [ -f "$crashlog" ] && grep -aEq "uncaught target signal 11|Segmentation fault|SIGSEGV" "$crashlog"; then
    echo "::error::Guest process crashed: $crashlog"
    tail -80 "$crashlog"
    exit 1
  fi
done
grep -q "Found [1-9][0-9]* services" /tmp/svc2.log || {
  echo "::error::service list did not return a non-empty service registry"
  tail -60 /tmp/svc2.log
  exit 1
}
pkill -9 -f libqemu_senses32 || true
pkill binderd || true

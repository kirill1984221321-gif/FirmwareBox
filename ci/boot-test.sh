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
/tmp/binderd /tmp/b.sock >/tmp/bd.log 2>&1 &
export GUEST_BINDER=/tmp/b.sock
O="-L $R -E PATH=/system/bin -E LD_LIBRARY_PATH=/system/lib"
script -qec "timeout -s KILL 90 qemu-arm $E32 $O $S/servicemanager" /tmp/sm.log >/dev/null 2>&1 &
sleep 8
script -qec "timeout -s KILL 40 qemu-arm $E32 $O $S/service list" /tmp/svc.log >/dev/null 2>&1
rc=$?
msg() { tr -cd '\11\12\40-\176' <$1 | grep -v '^Script ' | head -12 | cut -c1-150 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}'; }
echo "::notice::service list rc=$rc%0A$(msg /tmp/svc.log)"
echo "::notice::servicemanager%0A$(msg /tmp/sm.log)"
echo "::notice::binderd%0A$(msg /tmp/bd.log)"
pkill -9 -f libqemu_senses32; pkill binderd
grep -q "Found [0-9]* services" /tmp/svc.log

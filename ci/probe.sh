python3 - <<'P'
src = open('ci/guest23.py').read()
src = src[:src.index('def run(t')]
exec(compile(src, 'unpack', 'exec'), {'__name__': 'x'})
P
R=/tmp/g S=/tmp/g/system/bin
say() { echo "::notice::$1 rc=$2%0A$(tr -cd '\11\12\40-\176' <o.log | tail -${3:-12} | cut -c1-130 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}')"; }
RUN=$(gh run list -w apk -s success -L1 --json databaseId -q '.[0].databaseId'); gh run download $RUN -n ae32 -D ae32
E32=$(find ae32 -name libqemu_senses32.so)
O="-L $R -E PATH=/system/bin -E LD_LIBRARY_PATH=/system/lib"
script -qec "timeout -s KILL 20 qemu-arm $E32 $O $S/sh -c 'ls /system/bin/servicemanager && echo LS-OK'" o.log >/dev/null 2>&1; say low-ls $?
script -qec "timeout -s KILL 15 qemu-arm $E32 $O $S/servicemanager" o.log >/dev/null 2>&1; rc=$?; pkill -9 -f libqemu_senses32
grep -iE -m12 "signal|fault|abort|addr|binder|error" o.log >h; mv h o.log; say low-sm-head $rc

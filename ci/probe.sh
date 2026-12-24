python3 - <<'P'
src = open('ci/guest23.py').read()
src = src[:src.index('def run(t')]
exec(compile(src, 'unpack', 'exec'), {'__name__': 'x'})
P
R=/tmp/g S=/tmp/g/system/bin
say() { echo "::notice::$1 rc=$2%0A$(tr -cd '\11\12\40-\176' <o.log | tail -${3:-12} | cut -c1-130 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}')"; }
RUN=$(gh run list -w apk -s success -L1 --json databaseId -q '.[0].databaseId'); gh run download $RUN -n ae32 -D ae32
E32=$(find ae32 -name libqemu_senses32.so)
git clone -q --depth 1 https://github.com/Istratii-tech/SENSES.git /tmp/senses
gcc -O1 -g -Wall -I /tmp/senses/qemu/src native/binderd.c -o /tmp/binderd 2>o.log; say low-cc $?
/tmp/binderd /tmp/b.sock >bd.log 2>&1 &
export GUEST_BINDER=/tmp/b.sock
O="-L $R -E PATH=/system/bin -E LD_LIBRARY_PATH=/system/lib"
script -qec "timeout -s KILL 60 qemu-arm $E32 $O $S/servicemanager" sm.log >/dev/null 2>&1 &
sleep 8
script -qec "timeout -s KILL 25 qemu-arm $E32 $O $S/service list" o.log >/dev/null 2>&1; say low-service-list $?
pgrep -f "servicemanager" >/dev/null; alive=$?
grep -v "^ *$" sm.log | head -14 >o.log; say low-sm "alive=$alive"
cp bd.log o.log; say low-binderd 0
pkill -9 -f libqemu_senses32; pkill binderd; true

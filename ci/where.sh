python3 - <<'P'
import io, urllib.request, zipfile
z = zipfile.ZipFile(io.BytesIO(urllib.request.urlopen('https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip').read()))
open('/tmp/system.img', 'wb').write(z.read(next(n for n in z.namelist() if n.endswith('system.img'))))
P
debugfs -R "rdump /lib /tmp" /tmp/system.img >/dev/null 2>&1
python3 - <<'P'
import glob, subprocess
libs = []
for f in glob.glob('/tmp/lib/**/*.so', recursive=True):
    d = open(f, 'rb').read()
    if d[-4:] == b'PRE ': libs.append((int.from_bytes(d[-8:-4], 'little'), len(d), f))
for a in (0xac714a7e, 0xafd10f84):
    hit = [l for l in libs if l[0] <= a < l[0] + l[1] + 0x100000]
    if not hit: print('::notice::%x not in a library' % a); continue
    base, size, f = max(hit)
    syms = sorted((int(l.split()[0], 16), l.split(' ', 2)[2]) for l in subprocess.run(['nm', '-D', '--defined-only', '-C', f], capture_output=True, text=True).stdout.splitlines() if len(l.split()) > 2)
    off = a if syms[-1][0] >= base else a - base
    s = [x for x in syms if x[0] <= off]
    print('::notice::%x %s base=%x size=%x %s +%d' % (a, f.split('/')[-1], base, size, s[-1][1][:120], off - s[-1][0]))
P

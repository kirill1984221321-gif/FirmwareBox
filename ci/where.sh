# which library and function do crash addresses of the prelinked 2.3 image belong to
python3 - <<'P'
import io, urllib.request, zipfile
z = zipfile.ZipFile(io.BytesIO(urllib.request.urlopen('https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip').read()))
open('/tmp/system.img', 'wb').write(z.read(next(n for n in z.namelist() if n.endswith('system.img'))))
P
debugfs -R "rdump /lib /tmp" /tmp/system.img >/dev/null 2>&1
python3 - <<'P'
import glob, re, subprocess
libs = []
for f in glob.glob('/tmp/lib/*.so'):
    d = open(f, 'rb').read()
    if d[-4:] == b'PRE ':   # Android prelinker: load address is stored at the end of the file
        libs.append((int.from_bytes(d[-8:-4], 'little'), len(d), f))
print('::notice::libraries %d prelinked %d' % (len(glob.glob('/tmp/lib/*.so')), len(libs)))
for a in (0xa8114cca, 0xa8216666):
    for base, size, f in libs:
        if base <= a < base + size:
            syms = sorted((int(l.split()[0], 16), l.split(' ', 2)[2]) for l in subprocess.run(['nm', '-D', '--defined-only', '-C', f], capture_output=True, text=True).stdout.splitlines() if len(l.split()) > 2)
            off = a if syms[-1][0] >= base else a - base
            s = [x for x in syms if x[0] <= off]
            print('::notice::%x %s base=%x %s +%d' % (a, f.split('/')[-1], base, s[-1][1][:110] if s else '?', off - s[-1][0] if s else 0))
P

# CI check: the same image and commands the app uses, run under emulation
import hashlib, io, os, struct, subprocess, sys, urllib.request, zipfile
data = urllib.request.urlopen('https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip').read()
assert hashlib.sha1(data).hexdigest() == '8537616a7add47cce24c60f18bc2429e3dc90ae3'
z = zipfile.ZipFile(io.BytesIO(data)); img = z.read(next(n for n in z.namelist() if n.endswith('system.img')))
print('::notice::size %d; ' % len(img) + ' | '.join('spare=%s type=%s name=%s' % (img[o+2048:o+2064].hex(), img[o:o+8].hex(), img[o+10:o+22].hex()) for o in range(0, 5*2112, 2112)))
root = '/tmp/g'; paths = {1: root + '/system'}; os.makedirs(paths[1])
for o in range(0, len(img) - 2111, 2112):
    p = img[o:o+2112]; oid, chunk, n = struct.unpack_from('<III', p, 2052)
    if chunk == 0 and oid != 1:  # 1 is the root itself, its name is unset
        typ, parent = struct.unpack_from('<II', p); name = p[10:265].split(b'\0')[0].decode()
        if not name or parent not in paths: continue
        f = paths[oid] = os.path.join(paths[parent], name)
        if typ == 1: open(f, 'wb').close()
        elif typ == 2: os.symlink(p[300:459].split(b'\0')[0].decode(), f)
        elif typ == 3: os.makedirs(f, exist_ok=True)
    elif chunk and oid in paths:
        with open(paths[oid], 'r+b') as h: h.seek((chunk-1)*2048); h.write(p[:n])
def run(t, *cmd):
    a = ['qemu-arm', sys.argv[1], '-L', root, '-E', 'PATH=/system/bin', '-E', 'LD_LIBRARY_PATH=/system/lib', root + cmd[0], *cmd[1:]]
    try: r = subprocess.run(a, capture_output=True, timeout=t); res = f'exit {r.returncode}: ' + (r.stdout + r.stderr)[-300:].decode(errors='replace')
    except subprocess.TimeoutExpired as e: res = f'alive after {t}s: ' + ((e.stdout or b'') + (e.stderr or b''))[-300:].decode(errors='replace')
    print('::notice::' + cmd[0] + ' -> ' + res.replace('%', '%25').replace('\r', '').replace('\n', '%0A'))
run(60, '/system/bin/sh', '-c', 'echo GUEST-SH-OK; ls /system/bin/servicemanager')
run(20, '/system/bin/servicemanager')

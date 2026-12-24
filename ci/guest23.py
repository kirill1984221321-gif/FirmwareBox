# CI check: the same image and commands the app uses, run under emulation
import hashlib, io, os, struct, subprocess, sys, urllib.request, zipfile
data = urllib.request.urlopen('https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip').read()
assert hashlib.sha1(data).hexdigest() == '8537616a7add47cce24c60f18bc2429e3dc90ae3'
z = zipfile.ZipFile(io.BytesIO(data)); img = z.read(next(n for n in z.namelist() if n.endswith('system.img')))
root = '/tmp/g'; os.makedirs(root)
open(root + '/system.img', 'wb').write(img)
# unpack with the very same code the app uses
open('/tmp/Main.kt', 'w').write('fun main(a: Array<String>) = java.io.RandomAccessFile(a[0], "r").use { dev.fwbox.Ext4(it).extract(java.io.File(a[1])) }')
subprocess.run(['kotlinc', 'app/src/main/java/dev/fwbox/Ext4.kt', '/tmp/Main.kt', '-include-runtime', '-d', '/tmp/e.jar'], check=True)
subprocess.run(['java', '-jar', '/tmp/e.jar', root + '/system.img', root + '/system'], check=True)
def run(t, *cmd):
    a = ['qemu-arm', sys.argv[1], '-L', root, '-E', 'PATH=/system/bin', '-E', 'LD_LIBRARY_PATH=/system/lib', root + cmd[0], *cmd[1:]]
    try: r = subprocess.run(a, capture_output=True, timeout=t); res = f'exit {r.returncode}: ' + (r.stdout + r.stderr)[-300:].decode(errors='replace')
    except subprocess.TimeoutExpired as e: res = f'alive after {t}s: ' + ((e.stdout or b'') + (e.stderr or b''))[-300:].decode(errors='replace')
    print('::notice::' + cmd[0] + ' -> ' + res.replace('%', '%25').replace('\r', '').replace('\n', '%0A'))
run(60, '/system/bin/sh', '-c', 'echo GUEST-SH-OK; ls /system/bin/servicemanager')
run(20, '/system/bin/servicemanager')
run(60, '/system/bin/sh', '-c', 'echo X')
a = ['qemu-arm', sys.argv[1], '-strace', '-L', root, '-E', 'LD_LIBRARY_PATH=/system/lib', root + '/system/bin/sh', '-c', 'echo X']
r = subprocess.run(a, capture_output=True, timeout=60)
t = (r.stdout + r.stderr).decode(errors='replace').splitlines()
print('::notice::trace ' + str(len(t)) + '%0A' + '%0A'.join(x[:110].replace('%', '%25') for x in t[-28:]))

# names for the addresses in a qemu crash report (the 2.3 libraries are prelinked and export symbols)
import re, subprocess, sys
out = []
for addr, lib in re.findall(r'(?:PC=|LR=|=)(0x[0-9a-f]{6,}).*?(/tmp/g/\S+\.so)', open(sys.argv[1], errors='replace').read()):
    syms = subprocess.run(['nm', '-D', '--defined-only', '-C', lib], capture_output=True, text=True).stdout
    table = sorted((int(l.split()[0], 16), l.split(' ', 2)[2]) for l in syms.splitlines() if l.split()[1] in 'TtWw')
    a = int(addr, 16)
    base = a & 0xfff00000
    off = a if table and table[-1][0] > 0x10000000 else a - base
    best = [s for s in table if s[0] <= off]
    out.append(lib.split('/')[-1] + ' ' + (best[-1][1][:90] + ' +%d' % (off - best[-1][0]) if best else addr))
print('\n'.join(out[:10]))

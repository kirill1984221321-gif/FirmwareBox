# names for the addresses in a qemu crash report (the 2.3 libraries are prelinked and export symbols)
import re, subprocess, sys
out = []
text = open(sys.argv[1], errors='replace').read()
for line in text.splitlines():
    m = re.search(r'(?:PC=|LR=)(0x[0-9a-f]{6,}) \(\+?(0x[0-9a-f]+)\).*?(/tmp/g/\S+\.so)', line)
    if not m:
        continue
    addr, relative, lib = m.groups()
    syms = subprocess.run(['nm', '-D', '--defined-only', '-C', lib], capture_output=True, text=True).stdout
    table = sorted((int(l.split()[0], 16), l.split(' ', 2)[2]) for l in syms.splitlines() if len(l.split()) >= 3 and l.split()[1] in 'TtWw')
    off = int(relative, 16)
    best = [sym for sym in table if sym[0] <= off]
    out.append(lib.split('/')[-1] + ' ' + (best[-1][1][:90] + ' +%d' % (off - best[-1][0]) if best else addr))
print('\n'.join(out[:20]))

# RGB565 480x800 framebuffer -> small PNG, printed as base64
import base64, struct, sys, zlib
d = open(sys.argv[1], 'rb').read()[:768000]
rows = b''
for y in range(0, 800, 4):
    rows += b'\0'
    for x in range(0, 480, 4):
        v = d[(y*480+x)*2] | d[(y*480+x)*2+1] << 8
        rows += bytes(((v >> 11) * 255 // 31, (v >> 5 & 63) * 255 // 63, (v & 31) * 255 // 31))
chunk = lambda t, b: struct.pack('>I', len(b)) + t + b + struct.pack('>I', zlib.crc32(t + b))
png = b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 120, 200, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(rows, 9)) + chunk(b'IEND', b'')
print(base64.b64encode(png).decode())

# /dev/log/* are plain files of records: priority byte, tag\0, message\0
import re, sys
for p, tag, text in re.findall(rb'([\x02-\x07])([ -~]{1,40})\x00([^\x00]*)\x00', open(sys.argv[1], 'rb').read())[-int(sys.argv[2]):]:
    print('?.VDIWEF'[p[0]] + '/' + tag.decode() + ': ' + text.decode('utf-8', 'replace').strip()[:120])

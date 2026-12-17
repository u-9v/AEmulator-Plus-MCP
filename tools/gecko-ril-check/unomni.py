# Added for AEmulator Plus, 2026-12-16. GPL-3.0; see LICENSE.
# Extracts files from a Firefox OS omni.ja (an "optimized" jar: unzip and zipfile refuse it); usage: unomni.py omni.ja outdir [regex]
import sys,struct,zlib,os,re
data=open(sys.argv[1],'rb').read(); out=sys.argv[2]; pat=re.compile(sys.argv[3]) if len(sys.argv)>3 else None
i=0; n=0
while True:
    i=data.find(b'PK\x03\x04',i)
    if i<0: break
    (ver,flag,meth,mt,md,crc,cs,us,nl,el)=struct.unpack('<HHHHHIIIHH',data[i+4:i+30])
    name=data[i+30:i+30+nl].decode('utf8','replace'); ds=i+30+nl+el
    if flag&8 or (cs==0 and meth==8 and us>0): i+=4; continue
    raw=data[ds:ds+cs]; i=ds+cs
    if name.endswith('/'): continue
    if pat and not pat.search(name): continue
    try: body=zlib.decompress(raw,-15) if meth==8 else raw
    except Exception as e: continue
    p=os.path.join(out,name); os.makedirs(os.path.dirname(p),exist_ok=True); open(p,'wb').write(body); n+=1
print('extracted',n)

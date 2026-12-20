import sys, struct, glob, os, numpy as np
src, dst = sys.argv[1], sys.argv[2]
for p in sorted(glob.glob(f"{src}/*/*/*.cube")):
    rows=[l.split() for l in open(p) if l[:1] in '0123456789' and len(l.split())==3]
    a=np.array(rows,float); n=round(len(a)**(1/3)); assert n**3==len(a)
    rel=os.path.relpath(p,src)[:-5]+".lut"; o=os.path.join(dst,rel); os.makedirs(os.path.dirname(o),exist_ok=True)
    q=np.clip(np.round(a*65535),0,65535).astype('<u2')
    with open(o,'wb') as f: f.write(b'SFL3'+struct.pack('<iff',n,-7.0,6.0)+q.tobytes())
    print(rel, os.path.getsize(o))

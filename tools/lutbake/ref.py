import sys, numpy as np, colour
from colour.algebra import table_interpolation_tetrahedral
cube, ref = sys.argv[1], sys.argv[2]
L = colour.read_LUT(cube)
def tet(x): return L.apply(np.array(x, float), interpolator=table_interpolation_tetrahedral)
def dec(c): c=np.asarray(c,float); return np.where(c<=0.04045,c/12.92,((c+0.055)/1.055)**2.4)
LO,HI=-7.0,6.0; TL=0.18*2**(LO+1)
def encin(l):
    l=np.asarray(l,float)
    lg=np.clip((np.log2(np.maximum(l,TL)/0.18)-LO)/(HI-LO),0,1)
    return np.where(l<TL, np.maximum(l,0)/TL/(HI-LO), lg)
out=[]
for line in open(ref).read().splitlines():
    p=line.split()
    if p[0]=='T':
        x=[float(v) for v in p[1:4]]; o=tet(x)
        out.append("T %.8f %.8f %.8f %.8f %.8f %.8f"%(*x,*o))
    elif p[0]=='P':
        ev=float(p[1]); rgb=[int(v) for v in p[2:5]]
        e=encin(dec(np.array(rgb)/255.0)*2**ev); o=tet(e)
        out.append(f"P {p[1]} {p[2]} {p[3]} {p[4]} "+" ".join("%.8f"%v for v in o))
    else: out.append(line)
open(ref,'w').write("\n".join(out)+"\n")

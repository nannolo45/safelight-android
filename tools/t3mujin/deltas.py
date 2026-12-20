import numpy as np, sys
from PIL import Image
D='/tmp/ext/t3m/haldcluts/t3mujinpack - '
STOPS=list(range(-7,4))
CC=[(115,82,68),(194,150,130),(98,122,157),(87,108,67),(133,128,177),(103,189,170),(214,126,44),(80,91,166),(193,90,99),(94,60,108),(157,188,64),(224,163,46),(56,61,150),(70,148,73),(175,54,60),(231,199,31),(187,86,149),(8,133,161)]
def enc(l):
    l=min(max(l,0),1); return l*12.92 if l<=0.0031308 else 1.055*l**(1/2.4)-0.055
def lin(c): return c/12.92 if c<=0.04045 else ((c+0.055)/1.055)**2.4
patches=[(enc(0.18*2**s),)*3 for s in STOPS]+[tuple(c/255 for c in p) for p in CC]
cache={}
def hald(name):
    if name not in cache:
        a=np.asarray(Image.open(D+name+'.png').convert('RGB'),dtype=np.float64)/255
        cache[name]=a.reshape(144,144,144,3) # [b][g][r]
    return cache[name]
def apply(name,rgb):
    c=hald(name); x=np.array(rgb)*143; i0=np.floor(x).astype(int).clip(0,142); f=x-i0
    out=np.zeros(3)
    for db in (0,1):
        for dg in (0,1):
            for dr in (0,1):
                w=(f[2] if db else 1-f[2])*(f[1] if dg else 1-f[1])*(f[0] if dr else 1-f[0])
                out+=w*c[i0[2]+db,i0[1]+dg,i0[0]+dr]
    return out
def lab(rgb):
    R,G,B=[lin(v) for v in rgb]
    x=(0.4124*R+0.3576*G+0.1805*B)/0.95047; y=0.2126*R+0.7152*G+0.0722*B; z=(0.0193*R+0.1192*G+0.9505*B)/1.08883
    f=lambda t: t**(1/3) if t>0.008856 else 7.787*t+16/116
    return np.array([116*f(y)-16,500*(f(x)-f(y)),200*(f(y)-f(z))])
# check identity
ident=np.asarray(Image.open('/tmp/ext/t3m/haldcluts/Hald_CLUT_Identity.tif').convert('RGB')) if False else None
jobs=[l.split('|') for l in sys.argv[1:]]
for name,base,refs,x,ref in jobs:
    d=[ (lab(apply(x,p))-lab(apply(ref,p))) for p in patches]
    print(name+'\t'+base+'\t'+refs+'\t'+';'.join('%.2f,%.2f,%.2f'%tuple(v) for v in d))

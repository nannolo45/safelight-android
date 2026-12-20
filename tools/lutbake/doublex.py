import sys, numpy as np
exec(open('/tmp/scripts/cmp.py').read().split('old,no=load')[0])
LO,HI=-7.0,6.0; N=33
def dec_s(c): return np.where(c<=0.04045,c/12.92,((c+0.055)/1.055)**2.4)
for src,dst,scan in [(a.split(',')[0],a.split(',')[1],a.split(',')[2]) for a in sys.argv[1:]]:
    L,n=load(src)
    c=np.linspace(0,1,N); b,g,r=np.meshgrid(c,c,c,indexing='ij'); code=np.stack([r,g,b],-1).reshape(-1,3)
    TOE=1/(HI-LO); XB=0.18*2**(LO+1)
    lin=np.where(code<TOE, code/TOE*XB, 0.18*2**(LO+code*(HI-LO)))
    def old(l): return tri(L,n,enc(l/2.88))
    if scan=='scan':
        # 1.3.10 lab-scan finish, as tools/lutbake/bake_scan2.py: per-channel black -> 0.085, +3 stops -> white (soft knee), mid-grey -> 0.50
        W=np.array([0.2126,0.7152,0.0722]); bl=dec_s(0.085)
        Ob=dec_s(old(np.zeros((1,3))))[0]; Yb=Ob@W
        def knee(x,t=0.88): return np.where(x>t, t+(1-t)*np.tanh((x-t)/(1-t)), x)
        best=None
        for lk in np.linspace(-2,1,601):
            k=2**lk; Yw=dec_s(old(np.full((1,3),0.18*8*k)))[0]@W
            m=(dec_s(old(np.full((1,3),0.18*k)))[0]@W-Yb)/(Yw-Yb)*(1-bl)+bl
            e=abs(m-dec_s(0.50))
            if best is None or e<best[0]: best=(e,k,Yw)
        _,k,Yw=best; print('exposure k',k)
        out=enc(np.clip(knee((dec_s(old(lin*k))-Ob)/(Yw-Yb)*(1-bl)+bl),0,1))
    else: out=old(lin)
    with open(dst,'w') as f:
        f.write(f"# Safelight: spektrafilm 0.3.3 kodak_doublex/kodak_2302 LUT resampled to log input; {'lab-scan finish (black 0.085, white at +3 stops, mid 0.50)' if scan=='scan' else 'print finish'}\n")
        f.write(f"# Input: linear sRGB primaries, code = (log2(x/0.18) - ({LO})) / ({HI-LO}) above x = 0.18*2^({LO}+1), linear to 0 below\nTITLE \"doublex\"\nLUT_3D_SIZE {N}\n")
        for v in out: f.write("%.6f %.6f %.6f\n"%tuple(v))

import sys, numpy as np
sys.path.insert(0,'/tmp/scripts'); from lutio import tri, load4
import struct
def enc(x): 
    TOE=1/13; XB=0.18*2**-6
    return np.where(x<XB, x/XB*TOE, (np.log2(np.maximum(x,1e-9)/0.18)+7)/13)
for f in sys.argv[1:]:
    n,F,P=load4(f)
    st=np.arange(-6,5.01,1.0); x=0.18*2**st; c=np.repeat(enc(x)[:,None],3,1)
    d=tri(F,n,c); base=tri(F,n,np.zeros((1,3)))[0]
    o=tri(P,n,d); L=np.array([.2126,.7152,.0722])
    eps=0.004
    slope=(tri(P,n,d+eps)@L - tri(P,n,d-eps)@L)/(2*eps)
    dn=np.clip((d-base)@np.array([1/3]*3),0,None)
    print(f.split('/')[-3:], 'base', base.round(3))
    for s,dd,dnn,sl,oo in zip(st,d.mean(1),dn,slope,o@L): print(' %+.0f st  dens %.3f  above base %.3f  slope %.2f  out %.3f'%(s,dd,dnn,sl,oo))

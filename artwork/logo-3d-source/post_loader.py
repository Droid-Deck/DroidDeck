import sys,os,numpy as np
from post import *
od=sys.argv[-1]; os.makedirs(od,exist_ok=True)
for p in sys.argv[1:-1]:
    im=load(p); a=np.clip(im[...,3:4],0,1); c=np.maximum(im[...,:3],0)*1.28
    c=np.where(a>1e-3,c/np.maximum(a,1e-3),0); o=np.dstack([srgb(tone(c)),a]); Image.fromarray((np.clip(o,0,1)*255+.5).astype('u1'),'RGBA').save(f'{od}/{os.path.basename(p)[:-4]}.png')

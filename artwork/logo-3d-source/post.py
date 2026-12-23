# python3 post.py IN.exr... OUTDIR : exposure, soft shoulder, bloom, vignette to pure black, dither -> png
import sys,subprocess,numpy as np,os
from PIL import Image,ImageFilter
import OpenImageIO as oiio
from oidn import denoise
def load(p,dn=True):
    f=oiio.ImageInput.open(p); n=[]; D=[]; i=0
    while f.seek_subimage(i,0):
        sp=f.spec(); D.append(f.read_image(i,0,0,sp.nchannels,'float')); n+=list(sp.channelnames); i+=1
    f.close(); d=np.concatenate(D,-1)
    def ch(tag,cs): return np.stack([d[...,[i for i,x in enumerate(n) if tag in x and x.endswith('.'+c)][0]] for c in cs],-1)
    try: rgba=ch('Combined','RGBA')
    except IndexError: rgba=np.stack([d[...,n.index(c)] for c in 'RGBA'],-1)
    ALB=sorted({x.split('.')[1] for x in n if 'Col' in x and x.split('.')[1]!='Combined'})
    if dn: rgba=np.dstack([denoise(rgba,np.clip(sum(ch(t,'RGB') for t in ALB),0,1),ch('Normal','XYZ')),rgba[...,3]])
    return rgba
def blur(x,s):
    k=max(1,int(s/3)); h,w=x.shape[:2]
    out=[]
    for c in range(3):
        im=Image.fromarray(x[...,c].astype('f4')); im=im.resize((max(2,w//k),max(2,h//k)),Image.BOX)
        v=np.asarray(im); n=int(3*s/k)+1; t=np.arange(-n,n+1); g=np.exp(-.5*(t*k/s)**2); g/=g.sum()
        v=np.apply_along_axis(lambda m:np.convolve(m,g,'same'),0,v); v=np.apply_along_axis(lambda m:np.convolve(m,g,'same'),1,v)
        out.append(np.asarray(Image.fromarray(v.astype('f4')).resize((w,h),Image.BICUBIC)))
    return np.stack(out,-1)
def tone(x):  # linear up to .7, soft shoulder to 1
    k=.62; y=np.where(x<k,x,k+(1-k)*(1-np.exp(-(x-k)/(1-k)))); return y
def srgb(x): x=np.clip(x,0,1); return np.where(x<=.0031308,12.92*x,1.055*x**(1/2.4)-.055)
def grade(im,vig=True,exp=1.0):
    h,w=im.shape[:2]; c=im[...,:3]*exp
    hi=np.clip(c-.75,0,4); u=h/720
    c=c+.10*blur(hi,5*u)+.09*blur(hi,18*u)+.07*blur(hi,60*u)
    blue=np.clip(c[...,2:3]-1.6*c[...,0:1]-.12,0,3)*np.array([.02,.36,1]); c=c+.10*blur(blue,24*u)+.10*blur(blue,70*u)
    if vig:
        y,x=np.mgrid[0:h,0:w]; X=np.abs(x-w/2+.5)/(w/2); Y=np.abs(y-h/2+.5)/(h/2)
        s=lambda v,a,b:(lambda t:t*t*(3-2*t))(np.clip((v-a)/(b-a),0,1)); c=c*((1-s(X,.55,.97))*(1-s(Y,.80,1.0)))[...,None]
    return srgb(tone(np.maximum(c,0)))
if __name__=='__main__':
    od=sys.argv[-1]; os.makedirs(od,exist_ok=True); rng=np.random.default_rng(1)
    for p in sys.argv[1:-1]:
        g=grade(load(p)); n=(rng.random(g.shape[:2]+(1,))-.5)*(g.max(-1,keepdims=True)>.004)
        Image.fromarray(np.clip(g*255+n+.5,0,255).astype('u1')).save(f'{od}/{os.path.basename(p)[:-4]}.png',compress_level=3)

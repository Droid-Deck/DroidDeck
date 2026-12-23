# pack.py PNGDIR OUTDIR : picture 0 = frame 0, then frames 12..102
import sys,os
from PIL import Image
from concurrent.futures import ThreadPoolExecutor
S,O=sys.argv[1:3]; ids=[0]+list(range(12,103)); os.makedirs(O,exist_ok=True)
def go(a):
    n,i=a; im=Image.open(f'{S}/f{i:05d}.png').convert('RGBA')
    if im.width!=840: im=im.resize((840,768),Image.LANCZOS)
    p=f'{O}/{n:02d}.webp'; im.save(p,'WEBP',quality=90,alpha_quality=95,method=6,exact=False); return os.path.getsize(p)
with ThreadPoolExecutor(4) as e: print(sum(e.map(go,enumerate(ids)))//1024,'KB')

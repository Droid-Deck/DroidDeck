# blender -b -P loader.py -- OUTDIR W H SPP frames ; motion = Throbber.kt (1.9 s loop, 114 frames at 60 fps)
import sys,os,math; sys.path.insert(0,os.path.dirname(os.path.abspath(__file__)))
import bpy,time; from scene import *
a=sys.argv[sys.argv.index('--')+1:]; OUT,W,H,SPP=a[0],int(a[1]),int(a[2]),int(a[3]); os.makedirs(OUT,exist_ok=True)
fr=list(range(*[int(x) for x in a[4].split(':')])) if ':' in a[4] else [int(x) for x in a[4].split(',')]
def bez(x1,y1,x2,y2):
    def f(x):
        if x<=0:return 0.
        if x>=1:return 1.
        lo,hi=0.,1.
        for _ in range(40):
            m=(lo+hi)/2; X=3*(1-m)**2*m*x1+3*(1-m)*m*m*x2+m**3
            if X<x: lo=m
            else: hi=m
        return 3*(1-m)**2*m*y1+3*(1-m)*m*m*y2+m**3
    return f
settle,turnf=bez(.5,0,.3,1),bez(.65,0,.35,1); NF=114
def state(p):
    p%=1
    bend=0. if p<.10 else settle((p-.10)/.14) if p<.24 else 1. if p<.76 else 1-settle((p-.76)/.14) if p<.90 else 0.
    turn=0. if p<.16 or p>.84 else turnf((p-.16)/.68)*2*math.pi
    ball=1. if p<.12 else 1-.2*settle((p-.12)/.18) if p<.30 else .8 if p<.70 else .8+.2*settle((p-.70)/.18) if p<.88 else 1.
    return bend,turn,ball
if __name__=='__main__':
    ob=build(False,W,H,SPP); sc=bpy.context.scene; sc.render.film_transparent=True
    cam=ob['cam'].data; cam.angle=2*math.atan(256*K/2/26.0); ob['pivot'].rotation_euler=(0,0,0)     # 280x256 units around the orb
    glow=ob['core'].data.materials[0].node_tree.nodes['GLOW'].outputs[0]
    pl=bpy.data.lights.new('orbLight','POINT'); pl.color=(.05,.42,1); pl.shadow_soft_size=.56; pl.energy=14; plo=bpy.data.objects.new('orbLight',pl); sc.collection.objects.link(plo); plo.location=(0,-1.1,0)
    sc.render.use_motion_blur=True; sc.render.motion_blur_shutter=.5
    def key(f):
        for d in (-.5,-.25,0,.25,.5):
            b,t,s=state((f+d)/NF)
            q=dict(x=0,y=0,r=t,sx=1,sy=1,b=0,ox=0,oy=0,cx=CX,cy=CY)
            place(ob,'arch',q,0,f+d); place(ob,'dome',q,0,f+d); place(ob,'ball',dict(q,r=0,sx=s,sy=s),0,f+d)
        for w in ('arch','ball','dome'): linear(ob[w]); linear(ob['P_'+w])
    for f in fr:
        out=f'{OUT}/f{f:05d}.exr'
        if os.path.exists(out) and os.path.getsize(out)>1000: continue
        t0=time.time(); b,t,s=state(f/NF)
        for w in ('arch','ball','dome','P_arch','P_ball','P_dome'): ob[w].animation_data_clear()
        key(f); glow.default_value=.20+.55*(1-s)/.2*.6     # the orb concentrates its light while it spins
        update_mesh(ob['arch'].data,left_outline(b)); sc.frame_set(f); sc.render.filepath=out
        bpy.ops.render.render(write_still=True); print('FRAME',f,round(time.time()-t0,1),'s',flush=True)

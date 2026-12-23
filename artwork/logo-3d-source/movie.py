# blender -b -P movie.py -- OUTDIR W H SPP frame,frame|a:b[:step] [noblur]
import sys,os,json,math; sys.path.insert(0,os.path.dirname(os.path.abspath(__file__)))
import bpy; from scene import *
a=sys.argv[sys.argv.index('--')+1:]; OUT,W,H,SPP=a[0],int(a[1]),int(a[2]),int(a[3]); os.makedirs(OUT,exist_ok=True)
fr=list(range(*[int(x) for x in a[4].split(':')])) if ':' in a[4] else [int(x) for x in a[4].split(',')]
ob=build(True,W,H,SPP); sc=bpy.context.scene; M=json.load(open(HERE+'/motion.json'))
# ring of light
bpy.ops.mesh.primitive_torus_add(major_segments=256,minor_segments=12,major_radius=1,minor_radius=.008,rotation=(math.pi/2,0,0)); ring=bpy.context.object
rm,nt,o=newmat('ring'); em=N(nt,'ShaderNodeEmission'); em.inputs[0].default_value=(.008,.27,1,1); nt.links.new(em.outputs[0],o.inputs[0]); ring.data.materials.append(rm)
pl=bpy.data.lights.new('orbLight','POINT'); pl.color=(.05,.42,1); pl.shadow_soft_size=.56; plo=bpy.data.objects.new('orbLight',pl); sc.collection.objects.link(plo)
glow=ob['core'].data.materials[0].node_tree.nodes['GLOW'].outputs[0]
lo,hi=min(fr)-1,max(fr)+1
def elev(t): return 7.0-4.2*smooth(3.95,4.75,t)
for s in M['frames']:
    f=s['f']
    if f<lo or f>hi: continue
    t=s['t']
    for k in ('arch','ball','dome'): place(ob,k,s['p'][k],flight_depth(t) if k!='ball' else 0,f)
for w in ('arch','ball','dome'): linear(ob[w]); linear(ob['P_'+w])
sc.render.use_motion_blur='noblur' not in a; sc.render.motion_blur_shutter=.5
try: sc.render.motion_blur_position='CENTER'
except Exception: pass
bi={round(s['f'],3):s for s in M['frames']}
import time
for f in fr:
    out=f'{OUT}/f{f:05d}.exr'
    if os.path.exists(out) and os.path.getsize(out)>1000: continue
    s=bi[f]; t=s['t']; sC=s['sC']; t0=time.time()
    e=elev(t); ob['pivot'].rotation_euler=(-math.radians(e),0,0)
    # orb: soft inner light, flares when it locks, then stays gently lit
    g=.16+(0 if sC<=0 else .16*smooth(0,.05,sC)+1.05*min(1,sC/.03)*math.exp(-sC/.32))
    glow.default_value=g
    pl.energy=0 if sC<=0 else 60*g; plo.location=(s['O'][0]*K,-1.1,-s['O'][1]*K)
    r=s['ring']; ring.hide_render=not r
    if r:
        ring.location=(r['O']['x']*K,.35,-r['O']['y']*K); ring.scale=((54+274*(1-(1-min(1,sC/.8))**3))*K,)*3; em.inputs[1].default_value=r['a']*12
    sc.frame_set(f); sc.render.filepath=out; bpy.ops.render.render(write_still=True); print('FRAME',f,round(time.time()-t0,1),'s',flush=True)

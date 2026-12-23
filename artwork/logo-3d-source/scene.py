# DroidDeck 3D logo: builds the scene; motion comes 1:1 from the original animation (motion.json) or Throbber.kt.
import bpy, json, math, os, sys
from mathutils import Matrix, Vector
import numpy as np
from shapely.geometry import Polygon
HERE=os.path.dirname(os.path.abspath(__file__))
K=0.01                      # 1 original unit = 1 cm
HALF=27.0; BEV=4.2; FLOOR=150.0; VIEW_H=690.0
L,B,SL,SR,CX,CY,DCX,OUT,INN,BALL=-31.98,223.72,56.055,71.885,63.98,111.86,63.97,111.86,71.81,55.98
BLUE=(0.0103,0.3467,1.0)    # #1A9FFF linear

def arc(cx,cy,r,a,b,n):
    return [(cx+r*math.cos(a+(b-a)*i/(n-1)),cy+r*math.sin(a+(b-a)*i/(n-1))) for i in range(n)]
def rounded(pts,r=3.0):
    p=Polygon(pts).buffer(0)
    p=p.buffer(-r,quad_segs=24).buffer(2*r,quad_segs=24).buffer(-r,quad_segs=24)
    c=np.array(p.exterior.coords)[:-1]
    if Polygon(c).exterior.is_ccw: c=c[::-1]
    return c
def resample(c,n):
    q=np.vstack([c,c[:1]]); d=np.r_[0,np.cumsum(np.hypot(*np.diff(q,axis=0).T))]
    s=np.linspace(0,d[-1],n,endpoint=False)
    return np.c_[np.interp(s,d,q[:,0]),np.interp(s,d,q[:,1])]
def left_outline(bend=0.0):
    if bend<=0:
        dx=SL-CX; hy=math.sqrt(INN**2-dx**2)
        return [(L,0),(SL,0)]+arc(CX,CY,INN,math.atan2(-hy,dx),math.atan2(hy,dx)-2*math.pi,220)+[(SL,B),(L,B)]
    def ang(x,y): return math.atan2(y-CY,x-CX)
    lw=lambda a:a if a<0 else a-2*math.pi
    top,tc,bc,bo=ang(SL,0),ang(L,0),lw(ang(L,B)),lw(ang(SL,B))
    sp=lambda a,b,n:[a+(b-a)*i/(n-1) for i in range(n)]
    rays=sp(top,tc,60)[:-1]+sp(tc,bc,240)[:-1]+sp(bc,bo,60)
    pts=[]
    dy=math.sqrt(OUT**2-(SL-CX)**2)
    for i,a in enumerate(rays):
        c,s=math.cos(a),math.sin(a); h=[]
        if c<-1e-9:h.append((L-CX)/c)
        if s<-1e-9:h.append((0-CY)/s)
        if s>1e-9:h.append((B-CY)/s)
        t=min(h); q=(CX+t*c,CY+t*s); r=(CX+OUT*c,CY+OUT*s)
        if i==0:q,r=(SL,0),(SL,CY-dy)
        if i==len(rays)-1:q,r=(SL,B),(SL,CY+dy)
        pts.append((q[0]+(r[0]-q[0])*bend,q[1]+(r[1]-q[1])*bend))
    dx=SL-CX; hy=math.sqrt(INN**2-dx**2)
    return pts+arc(CX,CY,INN,math.atan2(hy,dx),math.atan2(-hy,dx)+2*math.pi,220)
def right_outline():
    dx=SR-DCX; oy=math.sqrt(OUT**2-dx*dx); dx2=SR-CX; iy=math.sqrt(INN**2-dx2**2)
    return arc(DCX,CY,OUT,math.atan2(-oy,dx),math.atan2(oy,dx),260)+arc(CX,CY,INN,math.atan2(iy,dx2),math.atan2(-iy,dx2),200)

NP=900; RINGS=8
def piece_arrays(outline):
    c=resample(rounded(outline,5.2),NP)
    d=np.roll(c,-1,0)-np.roll(c,1,0); d/=np.linalg.norm(d,axis=1)[:,None]; n=np.c_[-d[:,1],d[:,0]]   # inward for this winding
    if not Polygon(c+n*1.0).within(Polygon(c)): n=-n
    prof=[(BEV*(1-math.sin(t)),HALF-BEV+BEV*math.cos(t)) for t in np.linspace(0,math.pi/2,RINGS)]     # inset, depth: front cap edge -> side
    prof=prof+[(i,-y) for i,y in reversed(prof)]
    v=[]
    for i,y in prof:
        q=c+n*i; v.append(np.c_[q[:,0]*K,-q[:,1]*K,np.full(NP,y*K)])
    return np.vstack(v).astype('f4')
def make_mesh(name,outline,mat):
    v=piece_arrays(outline); R=2*RINGS; f=[]
    for r in range(R-1):
        for i in range(NP):
            j=(i+1)%NP; f.append((r*NP+i,r*NP+j,(r+1)*NP+j,(r+1)*NP+i))
    f.append(tuple(range(NP))[::-1]); f.append(tuple(range((R-1)*NP,R*NP)))
    me=bpy.data.meshes.new(name); me.from_pydata(v.tolist(),[],f)
    sm=np.ones(len(f),bool); sm[-2:]=False; me.polygons.foreach_set('use_smooth',sm)
    import bmesh; bm=bmesh.new(); bm.from_mesh(me); bmesh.ops.recalc_face_normals(bm,faces=bm.faces); bm.to_mesh(me); bm.free()
    me.materials.append(mat); return me
def update_mesh(me,outline): me.vertices.foreach_set('co',piece_arrays(outline).ravel()); me.update()
def piece(name,outline,mat):
    ob=bpy.data.objects.new(name,make_mesh(name,outline,mat)); bpy.context.scene.collection.objects.link(ob); return ob

def N(nt,t,**kw):
    n=nt.nodes.new(t)
    for k,v in kw.items():
        if k.startswith('i_'): n.inputs[k[2:].replace('_',' ')].default_value=v
        else: setattr(n,k,v)
    return n
def newmat(name):
    m=bpy.data.materials.new(name); m.use_nodes=True; nt=m.node_tree; nt.nodes.clear()
    return m,nt,N(nt,'ShaderNodeOutputMaterial')
def ramp(nt,src,a,b,lo,hi):
    r=N(nt,'ShaderNodeMapRange'); r.inputs[1].default_value=a; r.inputs[2].default_value=b; r.inputs[3].default_value=lo; r.inputs[4].default_value=hi
    nt.links.new(src,r.inputs[0]); return r.outputs[0]

def ceramic():
    m,nt,o=newmat('ceramic'); lk=nt.links.new
    tc=N(nt,'ShaderNodeTexCoord')
    p=N(nt,'ShaderNodeBsdfPrincipled'); p.inputs['Base Color'].default_value=(0.86,0.87,0.88,1)
    p.inputs['Coat Weight'].default_value=.8; p.inputs['Coat Roughness'].default_value=.06; p.inputs['Coat IOR'].default_value=1.55; p.inputs['IOR'].default_value=1.5
    n1=N(nt,'ShaderNodeTexNoise'); n1.inputs['Scale'].default_value=2.2; n1.inputs['Detail'].default_value=7; n1.inputs['Roughness'].default_value=.68
    lk(tc.outputs['Object'],n1.inputs['Vector']); lk(ramp(nt,n1.outputs[0],.35,.7,.22,.5),p.inputs['Roughness'])
    lk(ramp(nt,n1.outputs[0],.42,.68,.03,.16),p.inputs['Coat Roughness'])   # handling marks in the glaze
    n2=N(nt,'ShaderNodeTexNoise'); n2.inputs['Scale'].default_value=3.0; n2.inputs['Detail'].default_value=1.5
    lk(tc.outputs['Object'],n2.inputs['Vector'])
    b=N(nt,'ShaderNodeBump'); b.inputs['Strength'].default_value=.12; b.inputs['Distance'].default_value=.02
    lk(n2.outputs[0],b.inputs['Height']); lk(b.outputs[0],p.inputs['Coat Normal'])
    lk(p.outputs[0],o.inputs[0]); return m
def glass():
    m,nt,o=newmat('glass'); lk=nt.links.new
    p=N(nt,'ShaderNodeBsdfPrincipled'); p.inputs['Base Color'].default_value=(.50,.80,1,1); p.inputs['Transmission Weight'].default_value=1
    p.inputs['IOR'].default_value=1.47; p.inputs['Roughness'].default_value=0.0
    p.inputs['Coat Weight'].default_value=.6; p.inputs['Coat Roughness'].default_value=.01
    lk(p.outputs[0],o.inputs[0]); return m
def orb():      # inner body of the orb, seen through the clear shell
    m,nt,o=newmat('orb'); lk=nt.links.new
    p=N(nt,'ShaderNodeBsdfPrincipled'); p.inputs['Roughness'].default_value=.35; p.inputs['IOR'].default_value=1.2
    geo=N(nt,'ShaderNodeNewGeometry'); tc=N(nt,'ShaderNodeTexCoord')
    lw=N(nt,'ShaderNodeLayerWeight'); lw.inputs[0].default_value=.5
    n=N(nt,'ShaderNodeTexNoise'); n.inputs['Scale'].default_value=2.4; n.inputs['Detail'].default_value=5; n.inputs['Distortion'].default_value=1.6; lk(tc.outputs['Object'],n.inputs['Vector'])
    mix=N(nt,'ShaderNodeMix',data_type='RGBA'); mix.inputs[6].default_value=(.008,.36,1,1); mix.inputs[7].default_value=(.002,.10,.62,1)
    lk(lw.outputs['Facing'],mix.inputs[0]); lk(mix.outputs[2],p.inputs['Base Color'])
    dot=N(nt,'ShaderNodeVectorMath',operation='DOT_PRODUCT'); dot.inputs[1].default_value=Vector((.40,-.50,-.76)).normalized()
    lk(geo.outputs['Normal'],dot.inputs[0])
    e=ramp(nt,dot.outputs['Value'],-.1,1,0,1); pw=N(nt,'ShaderNodeMath',operation='POWER'); pw.inputs[1].default_value=1.7; lk(e,pw.inputs[0])
    val=N(nt,'ShaderNodeValue'); val.name='GLOW'; val.outputs[0].default_value=0
    sw=ramp(nt,n.outputs[0],.3,.7,.65,1.25)
    amb=N(nt,'ShaderNodeMath',operation='MULTIPLY'); amb.inputs[1].default_value=.75; lk(pw.outputs[0],amb.inputs[0])
    am2=N(nt,'ShaderNodeMath',operation='MULTIPLY'); lk(amb.outputs[0],am2.inputs[0]); lk(sw,am2.inputs[1])
    add=N(nt,'ShaderNodeMath',operation='ADD'); lk(am2.outputs[0],add.inputs[0]); lk(val.outputs[0],add.inputs[1])
    p.inputs['Emission Color'].default_value=(.012,.36,1,1); lk(add.outputs[0],p.inputs['Emission Strength'])
    lk(p.outputs[0],o.inputs[0]); return m
def floor_mat():
    m,nt,o=newmat('floor'); lk=nt.links.new
    p=N(nt,'ShaderNodeBsdfPrincipled'); p.inputs['Base Color'].default_value=(.011,.013,.016,1); p.inputs['IOR'].default_value=1.5
    tc=N(nt,'ShaderNodeTexCoord')
    n=N(nt,'ShaderNodeTexNoise'); n.inputs['Scale'].default_value=.9; n.inputs['Detail'].default_value=8; n.inputs['Roughness'].default_value=.65
    lk(tc.outputs['Object'],n.inputs['Vector']); lk(ramp(nt,n.outputs[0],.3,.72,.07,.24),p.inputs['Roughness'])
    lk(p.outputs[0],o.inputs[0]); return m

def area(name,loc,target,size,power,color=(1,1,1),sy=None):
    l=bpy.data.lights.new(name,'AREA'); l.energy=power; l.color=color; l.shape='RECTANGLE'; l.size=size; l.size_y=sy or size
    ob=bpy.data.objects.new(name,l); bpy.context.scene.collection.objects.link(ob); ob.location=loc
    ob.rotation_euler=(Vector(target)-Vector(loc)).to_track_quat('-Z','Y').to_euler(); return ob

def build(floor=True,w=1280,h=720,spp=64):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    sc=bpy.context.scene; sc.render.engine='CYCLES'; c=sc.cycles; c.device='CPU'; c.samples=spp; c.use_adaptive_sampling=True; c.adaptive_threshold=.02
    c.use_denoising=False
    c.max_bounces=8; c.diffuse_bounces=2; c.glossy_bounces=4; c.transmission_bounces=6; c.caustics_reflective=False; c.caustics_refractive=False
    c.sample_clamp_indirect=4; sc.render.use_persistent_data=True; sc.render.threads_mode='AUTO'
    sc.render.resolution_x=w; sc.render.resolution_y=h; sc.render.fps=60
    sc.view_settings.view_transform='Standard'; im=sc.render.image_settings
    try: im.media_type='MULTI_LAYER_IMAGE'
    except Exception as ex: print(ex)
    im.file_format='OPEN_EXR_MULTILAYER'; im.color_depth='16'; vl=sc.view_layers[0]; vl.use_pass_normal=vl.use_pass_diffuse_color=vl.use_pass_glossy_color=vl.use_pass_transmission_color=True
    wd=bpy.data.worlds.new('w'); sc.world=wd; wd.use_nodes=True; wd.node_tree.nodes['Background'].inputs[0].default_value=(.02,.03,.045,1) if not floor else (0,0,0,1)
    cer=ceramic(); ob={}
    ob['arch']=piece('arch',left_outline(),cer); ob['dome']=piece('dome',right_outline(),cer)
    bpy.ops.mesh.primitive_uv_sphere_add(segments=128,ring_count=64,radius=BALL*K); b=bpy.context.object; b.name='ball'
    for f in b.data.polygons:f.use_smooth=True
    b.data.materials.append(glass()); ob['ball']=b
    bpy.ops.mesh.primitive_uv_sphere_add(segments=128,ring_count=64,radius=BALL*K*.93); co_=bpy.context.object; co_.name='core'
    for f in co_.data.polygons:f.use_smooth=True
    co_.data.materials.append(orb()); co_.parent=b; ob['core']=co_
    for k in ('arch','dome','ball'):
        e=bpy.data.objects.new('P_'+k,None); sc.collection.objects.link(e); ob['P_'+k]=e; ob[k].parent=e
    if floor:
        bpy.ops.mesh.primitive_plane_add(size=120,location=(0,20,-FLOOR*K)); bpy.context.object.data.materials.append(floor_mat()); bpy.context.object.name='floor'
    # studio: soft key high front-left, long strips behind for edge light, overhead box, gradient card for the glaze
    LT=[area('key',(-4.2,-5.2,5.2),(0,0,.1),2.0,640,(1,.97,.93)),
        area('fill',(7,-9,1.0),(0,0,0),5,150,(.72,.86,1)),
        area('rimL',(-6.5,4.5,2.2),(0,0,0),1.0,520,(.80,.90,1),5.5),
        area('rimR',(6.5,4.5,2.8),(0,0,0),1.0,620,(.70,.85,1),5.5),
        area('top',(0,1.0,7.5),(0,0,0),5.0,330,(1,1,1),1.6)]
    if floor:       # keep the strips from drawing streaks at the picture edges: they skip the floor only
        col=bpy.data.collections.new('noFloor'); 
        for l in LT: l.light_linking.receiver_collection=col
        col.objects.link(bpy.data.objects['floor'])
        for c_ in col.collection_objects: c_.light_linking.link_state='EXCLUDE'
        area('pool',(0,2.5,7),(0,.6,-1.5),1.2,420,(.75,.88,1))
    # gradient card behind the camera: only the glaze and the glass see it
    bpy.ops.mesh.primitive_plane_add(size=1,location=(-3.6,-31,4.6),rotation=(math.pi/2,math.radians(-28),0)); cd=bpy.context.object; cd.scale=(16,3.6,1); cd.name='card'
    m,nt,o=newmat('card'); tc=N(nt,'ShaderNodeTexCoord'); sx=N(nt,'ShaderNodeSeparateXYZ'); nt.links.new(tc.outputs['Generated'],sx.inputs[0])
    em=N(nt,'ShaderNodeEmission'); em.inputs[0].default_value=(1,.985,.96,1); r=N(nt,'ShaderNodeMapRange',interpolation_type='SMOOTHSTEP'); r.inputs[1].default_value=0; r.inputs[2].default_value=1; r.inputs[3].default_value=0; r.inputs[4].default_value=9
    nt.links.new(sx.outputs[1],r.inputs[0]); nt.links.new(r.outputs[0],em.inputs[1]); nt.links.new(em.outputs[0],o.inputs[0]); cd.data.materials.append(m)
    cd.visible_camera=cd.visible_diffuse=cd.visible_transmission=False; cd.visible_shadow=False
    cc=bpy.data.collections.new('cardOnly'); cd.light_linking.receiver_collection=cc; cc.objects.link(ob['arch']); cc.objects.link(ob['dome'])
    cam=bpy.data.cameras.new('cam'); co=bpy.data.objects.new('cam',cam); sc.collection.objects.link(co); sc.camera=co
    piv=bpy.data.objects.new('camPivot',None); sc.collection.objects.link(piv); co.parent=piv
    D=26.0; cam.sensor_fit='VERTICAL'; cam.angle=2*math.atan(VIEW_H*K/2/D); co.location=(0,-D,0); co.rotation_euler=(math.pi/2,0,0); cam.clip_end=200
    cam.dof.use_dof=True; cam.dof.focus_distance=D-.3; cam.dof.aperture_fstop=.55
    ob['pivot']=piv; ob['cam']=co
    return ob

def place(ob,k,q,depth=0.0,frame=None):
    """q = parts from the original: parent T*R*S, child T(o)*R(b)*T(-c); picture plane is XZ, y down -> -Z."""
    e,o=ob['P_'+k],ob[k]
    e.rotation_mode='XYZ'; e.location=(q['x']*K,depth*K,-q['y']*K); e.rotation_euler=(0,q['r'],0); 
    e.scale=(q['sx'],1,q['sy']) if k!='ball' else (q['sx'],q['sx'],q['sy'])
    c,s=math.cos(q['b']),math.sin(q['b'])
    lx=q['ox']+c*-q['cx']-s*-q['cy']; ly=q['oy']+s*-q['cx']+c*-q['cy']
    if k=='ball': o.location=(0 if False else (q['ox'])*K+ (CX-q['cx'])*K,0,-(q['oy']+CY-q['cy'])*K); o.rotation_euler=(0,0,0)
    else:
        o.location=(lx*K,0,-ly*K); o.rotation_mode='XYZ'; o.rotation_euler=(math.pi/2,q['b'],0)
    if frame is not None:
        for t in (e,o):
            t.keyframe_insert('location',frame=frame); t.keyframe_insert('rotation_euler',frame=frame)
        e.keyframe_insert('scale',frame=frame)
def smooth(a,b,x):
    t=min(1,max(0,(x-a)/(b-a))); return t*t*(3-2*t)
def flight_depth(t):  # pieces sweep round behind the orb while they swap sides
    return 92*smooth(4.0,4.17,t)*(1-smooth(4.265,4.43,t))
def linear(idb):
    ad=idb.animation_data
    if not ad or not ad.action: return
    a=ad.action
    fcs=a.fcurves if hasattr(a,'fcurves') else [f for l in a.layers for st in l.strips for cb in st.channelbags for f in cb.fcurves]
    for f in fcs:
        for kp in f.keyframe_points: kp.interpolation='LINEAR'

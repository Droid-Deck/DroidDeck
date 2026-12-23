import ctypes as C,numpy as np,os
# OIDN_DIR holds o/lib (Open Image Denoise 2.x) and t/lib (oneTBB), e.g. unpacked from conda-forge
H=os.environ.get('OIDN_DIR') or os.path.dirname(os.path.abspath(__file__))+'/oidn'
C.CDLL(H+'/t/lib/libtbb.so.12',C.RTLD_GLOBAL); l=C.CDLL(H+'/o/lib/libOpenImageDenoise.so.2')
P=C.c_void_p
for f in 'oidnNewDevice oidnNewFilter oidnNewBuffer oidnGetBufferData'.split(): getattr(l,f).restype=P
D=P(l.oidnNewDevice(0)); l.oidnCommitDevice(D)
def denoise(col,alb=None,nor=None):
    h,w=col.shape[:2]; keep=[]
    f=P(l.oidnNewFilter(D,b'RT'))
    def img(n,a):
        b=P(l.oidnNewBuffer(D,C.c_size_t(a.nbytes))); p=P(l.oidnGetBufferData(b)); C.memmove(p,a.ctypes.data,a.nbytes); keep.append(b)
        l.oidnSetFilterImage(f,n,b,3,C.c_size_t(w),C.c_size_t(h),C.c_size_t(0),C.c_size_t(0),C.c_size_t(0)); return p
    c=lambda a:np.ascontiguousarray(a[...,:3],'f4')
    img(b'color',c(col))
    if alb is not None: img(b'albedo',c(alb))
    if nor is not None: img(b'normal',c(nor))
    o=img(b'output',np.zeros((h,w,3),'f4')); l.oidnSetFilterBool(f,b'hdr',True); l.oidnCommitFilter(f); l.oidnExecuteFilter(f)
    m=P(); e=l.oidnGetDeviceError(D,C.byref(m))
    if e: raise RuntimeError(C.string_at(m))
    r=np.ctypeslib.as_array(C.cast(o,C.POINTER(C.c_float)),(h,w,3)).copy()
    for b in keep:l.oidnReleaseBuffer(b)
    l.oidnReleaseFilter(f); return r

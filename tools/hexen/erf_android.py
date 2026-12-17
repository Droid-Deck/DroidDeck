"""Vectorized float32 erf for the calibration GELU, using Android libm."""
import ctypes
import numpy as np

_kernel = ctypes.CDLL("libhexmath.so").hex_erf
_kernel.argtypes = [ctypes.c_void_p, ctypes.c_size_t]
_kernel.restype = None

def erf(x):
    out = np.array(x, dtype=np.float32, order="C", copy=True)
    _kernel(out.ctypes.data, out.size)
    return out

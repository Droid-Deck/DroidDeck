# Covered intermediate images

The compositor detects opaque coverage before clearing its main render target,
the SDR SurfaceControl pass (`pass_begin_impl`), and the queued T2 pass
(`vkp_pass_begin_generate_t2`). The shared `find_opaque_cover` helper retains
that exact behavior across all three sites.

The HDR mixed image (`compose_hdr`) additionally omits its initial clear only
for one valid, non-blending draw whose computed blit destination is exactly the
whole intermediate image. That draw uses `CmdBlitImage`, which replaces the
target texels rather than reading or blending with their previous contents.

Partial, transparent, multiple-layer and invalid HDR draws retain their clear.
All image transitions, synchronization barriers, blits, shaders, HDR parameters,
black borders and resource lifetimes are unchanged. This does not bypass HDR
encoding or the effect chain.

The command/coverage/content-model regressions compile the renderer's actual C
functions. They compare non-clear commands and modeled image contents with the
baseline, including failure and resize cases. The model does not execute Vulkan
shaders or a real GPU's filtering, color conversion or compression.
The checked-in suite also locks 99 representative command/content hashes to the
upstream `de9c8eded` renderer, in addition to checking clear/blit budgets. The
model includes the current external-client acquire/release pair and the effect
result's transfer-source layout, and records HDR conversion parameters. It
exercises image-backed inputs, not the linear-buffer staging or generated-frame
internals.

One omitted clear command per eligible intermediate frame is not a measured
latency, FPS, physical-memory-bandwidth or VRAM improvement. A driver's fast-clear
implementation can make the benefit small. Device measurements are needed to
quantify it.

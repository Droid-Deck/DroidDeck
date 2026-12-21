# Covered intermediate images

The compositor detects opaque coverage before clearing its main render target,
the SDR SurfaceControl pass (`pass_begin_impl`), and the queued T2 pass
(`vkp_pass_begin_generate_t2`). The shared `find_opaque_cover` helper retains
that exact behavior across all three sites.

The HDR mixed image (`compose_hdr`) also omits its initial clear when opaque
coverage is proven by either one full-scene draw or the union of non-blending
draw rectangles. The union check uses the actual clipped blit destinations,
splits the target into horizontal bands, and verifies every band is covered
without gaps. It uses fixed-size scratch storage and falls back to clearing
when there are more than 64 draws or coverage cannot be proven.

When HDR composition succeeds, the output encoder draws a full-target quad
with blending disabled and a `DONT_CARE` attachment load operation. The
renderer therefore skips the earlier clear of that output image and its
transfer-write barrier. If HDR composition fails, the original clear and
fallback draw path remain in place.

Partial, transparent-only, gapped and invalid scenes retain their clear.
Multiple draws are eligible only when their non-blending rectangles together
cover every pixel; blending can then read initialized pixels regardless of
draw order because every pixel is overwritten by an opaque draw.
All image transitions, synchronization barriers, blits, shaders, HDR parameters,
black borders and resource lifetimes are unchanged. This does not bypass HDR
encoding or the effect chain.

The command/coverage/content-model regressions compile the renderer's actual C
functions. Coverage tests include complete two-rectangle unions, randomized
pixel-oracle comparisons, transparent overlays and one-pixel gaps. They compare
non-clear commands and modeled image contents with the baseline, including
failure and resize cases. The model does not execute Vulkan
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

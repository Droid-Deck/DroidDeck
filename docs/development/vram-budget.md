# Graphics memory limit

Settings > Performance > Graphics memory limit (Off, 2, 3, 4 or 6 GB) caps the video memory every Vulkan program in the
DroidDeck session sees. It is session state, not game configuration: `SessionService` adds `DROIDDECK_VRAM_CAP=1` and
`DROIDDECK_VRAM_CAP_MB` to the guest environment, Steam and everything it starts inherit them, and the implicit layer
`VK_LAYER_DROIDDECK_vram_cap` (`tools/gpuload/src/vk_layer_droiddeck_vramcap.c`) applies them. No `DXVK_CONFIG`,
`dxvk.conf` or VKD3D-Proton option is written, so a game's own configuration cannot drop it. A game profile's
environment applies over the session's, so one game can opt out with `DROIDDECK_VRAM_CAP_DISABLE=1` or set its own
`DROIDDECK_VRAM_CAP_MB`. The SteamVR wrappers turn implicit layers off but keep this one through
`VK_LOADER_LAYERS_ALLOW`.

The layer lowers, in `vkGetPhysicalDeviceMemoryProperties` and `...2`/`...2KHR`:

- the size of each device-local heap, to at most the limit;
- each device-local `VK_EXT_memory_budget` heap budget, to at most the limit and the capped heap. A lower driver budget
  stays lower. Usage figures and memory types are the driver's.

That is what the translation layers read video memory from:

- DXVK's DXGI `DedicatedVideoMemory` is the sum of device-local heap sizes, and on a one-heap GPU `SharedSystemMemory`
  equals it. `QueryVideoMemoryInfo` reports DXVK's budget, which is the driver budget capped by the heap size. VKD3D-Proton
  games use the same DXGI.
- VKD3D-Proton reads the heap sizes and the memory budget directly.
- Zink's GL video memory, and so WineD3D's, comes from the heap size.

Engines that size their texture pools from these figures (Horizon Zero Dawn reports 5.7 GB in use without a limit) stream
fewer resident textures, which on a phone is RAM the rest of the session keeps.

Allocations are never refused. On UMA GPUs the textures, upload buffers and staging memory share the one heap, so refusing
allocations past a total crashes games instead of shrinking them (an earlier per-game version of this layer did). DXVK
enforces its budget only on discrete, non-UMA GPUs, and VKD3D-Proton only skips a single allocation larger than 7/8 of the
heap, so neither fails allocations at these limits on a phone. The driver keeps its real heap for its own checks.

The layer logs `[droiddeck-vram-cap] pid N: device-local memory reported as X MB (driver Y MB)` once per process, in the
game's log. SteamVR sessions disable implicit layers and do not get the limit.

# moto g power (2026): Mali-G57 MC2

Steam and a light DirectX 11 game run on this phone with the Mali bridge. Support stays
experimental: the GPU is small, and the frame rate is low.

Tested on 2026-11-30 with DroidDeck 0.7.11 and runtime ubuntu-r1-rc6.

| | |
|---|---|
| Model | moto g power - 2026 (XT2617V), `vegas26` |
| SoC / GPU | MediaTek MT6835 / Mali-G57 MC2 |
| RAM | 8 GB |
| Android | 16 (API 36) |
| Vendor Vulkan | 1.3.219, driver r38p1, no `shaderInt64` |

## Settings that work

1. Turn on **Disable child process restrictions** in Developer options.
2. In **Settings > Overview**, set **Mali (Venus): off** and **Mali bridge: on**.
3. DroidDeck-Proton must use DXVK 2.6.2 (**Components > DXVK > 2.6.2-linux**). DXVK 3.x
   needs `shaderInt64`, which this driver does not have. Builds with the fix for the bridge's
   DXVK choice select 2.6.2 by themselves; older builds keep the nightly that the component
   updates placed before the bridge was turned on.

## What happens with the other routes

| Route | Result |
|---|---|
| Auto (PanVK kbase pair) | Xwayland crashes in `libgallium` at the first buffer import; gamescope aborts and the session ends with status 134. Similar to [#2475](https://github.com/Droid-Deck/DroidDeck/issues/2475). |
| Mali (Venus) | Steam runs and presents frames, but the screen stays black, as reported for the Moto G67 (also a Mali-G57 MC2) in [#3137](https://github.com/Droid-Deck/DroidDeck/issues/3137). |
| Mali bridge, DXVK 3.x | DXVK logs `Device does not support required feature 'shaderInt64'`, and the game crashes with a page fault. |
| Mali bridge, DXVK 2.6.2 | Works. |

## Performance at 1592x720

| | |
|---|---|
| Steam menu, first minutes | 4–7 fps while shaders compile (each takes about 1 s), similar to [#3347](https://github.com/Droid-Deck/DroidDeck/issues/3347) |
| Steam menu, later | 30–40 fps |
| Cast n Chill (Unity, DirectX 11) | 15–20 fps, mostly 17, with no freeze or crash in 16 minutes |

## Known issues seen in a 16-minute session

- Exiting the game from the Steam overlay left a black screen. Steam logged `Shutdown` and
  `steam exited rc=0`, but the `steamrtarm64/steam` process stayed and the session stayed
  ready. **Back > Stop session** ended it in 4 s.
- On the charger, the battery went from 35 to 40 °C, and the thermal status reached 2
  (moderate) in about 13 minutes.
- Touch had no effect in Cast n Chill; the virtual pad worked. The on-screen controls cover
  the game's button prompts, and hiding them is not kept after a session restart.
- Sound, Quick Access, picture-in-picture from the Home button and the on-screen keyboard worked.

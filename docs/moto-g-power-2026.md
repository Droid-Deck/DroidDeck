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
   DXVK choice select 2.6.2 by themselves, unless you picked another DXVK build yourself or
   turned on keeping the Proton's own DXVK; then pick 2.6.2 by hand. Older builds keep the
   nightly that the component updates placed before the bridge was turned on.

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
| Batman: Arkham Asylum GOTY (Unreal Engine 3, DirectX 9) | 11 fps with its own settings, 19 fps tuned (see below) |

## Batman: Arkham Asylum GOTY

On DroidDeck-Proton 11-14.2 the game stops before its first frame with Unreal's "General
protection fault", and the launcher draws its buttons without text (`FontFamilyNotFound` in the
game's log). Set **Properties > Compatibility** to **Proton Experimental (ARM64)**: the launcher
text then shows, and the game runs.

The game is limited by the GPU and the bridge, not by spare CPU time: closing the screen mirror
lowered the load on the two fast cores without changing the frame rate. Settings are in
`Documents/Square Enix/Batman Arkham Asylum GOTY/BmGame/Config/BmEngine.ini` in the game's
prefix, section `[SystemSettings]`. Measured in the same spot at the start of the story:

| Settings | fps |
|---|---|
| As installed (`DetailMode=2`, shadows, motion blur, depth of field, ambient occlusion, V-sync) | 11.1 |
| `DetailMode=0`; dynamic, light-environment and smoke shadows, motion blur, depth of field, ambient occlusion, high-quality bloom, distortion, lens flares and V-sync off; `MaxAnisotropy=0`; `MaxShadowResolution=256` | 15.5 |
| The above with `ScreenPercentage=70` | 17.6 |
| The above with `ScreenPercentage=50` and `Bloom=False` | 18.8 |

With the last settings, 18 minutes of the opening (walking, running, camera, strikes, pause, the
Home button and back) ran without a crash: 15.0–24.4 fps, about 21 on average, the lowest during
fast camera turns in the large hall. MemAvailable stayed at 1.5–1.9 GB and the battery at
33–34 °C. Fights and later areas were not reached.

## Known issues seen in a 16-minute session

- Exiting the game from the Steam overlay left a black screen. Steam logged `Shutdown` and
  `steam exited rc=0`, but the `steamrtarm64/steam` process stayed and the session stayed
  ready. **Back > Stop session** ended it in 4 s.
- On the charger, the battery went from 35 to 40 °C, and the thermal status reached 2
  (moderate) in about 13 minutes.
- Touch had no effect in Cast n Chill; the virtual pad worked. The on-screen controls cover
  the game's button prompts, and hiding them is not kept after a session restart.
- Sound, Quick Access, picture-in-picture from the Home button and the on-screen keyboard worked.

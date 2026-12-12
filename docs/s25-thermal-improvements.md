# Thermal & Sustained FPS Optimization Notes — Galaxy S25 (SM8750 / Adreno 830)

This document summarizes end-to-end profiling across six test sessions of **Stray (UE4, AppID `1332010`)** on a passively cooled **Samsung Galaxy S25 6.2"** (`SM-S931B`, Snapdragon 8 Elite `QTI SM8750`, Adreno 830 `Adreno830v2`, 10.9 GB RAM), the changes implemented so far, technical pitfalls to avoid, and four follow-up software levers for bringing sustained SoC power below the chassis passive dissipation limit (~3.5–4 W).

---

## 1. End-to-End Results & Implemented Changes

### Session Comparison (Baseline vs. Current Build)

| Session | Key Configuration | Stable Window (~28–30 FPS) | Peak Thermal Status | Behavior After Minute 7 |
| :--- | :--- | :---: | :---: | :--- |
| **Log 1 (`0.6.7`, baseline)** | `Turnip sysmem=true`, 100% copy (`render_scene` up to 50.9 ms), all 8 cores active | ~5 min | Heavy (copy fence stalls) | Drops to `18–25 FPS` |
| **Log 4 (`03-steam`)** | `sysmem=false`, 100% zero-copy, `cpu6,7` still active + `pace-cores` thrashing | ~5.5 min | **`thermal 3` (`SEVERE`)** at 6.7 min (`43.0 °C`) | GPU clamped to **`160–222 MHz`**, collapses to **`14.7–20.6 FPS`** |
| **Log 6 (`06-steam`, latest)** | `sysmem=false`, 100% zero-copy, **`cpu6,7` isolated** (`6:0,1,2,3,4,5`), `60 Hz`, `GameThreadHints` off | **~7 min** (`20:15`–`20:22`, steady `29.8–30.0 FPS`) | **Never reached `thermal 3`** (stayed `thermal 2` over 10.5 min) | Min 7–9.5 GPU holds **`342 MHz`** → **`22–30 FPS`** (avg `25–27 FPS`); drops to `15–20 FPS` only at **min 10** (`44.3 °C`, GPU `222 MHz`) |

### Implemented Changes
1. **4+ GHz Prime-Core Isolation on 6+2 SoCs (`cpu6,7`)**
   - `CpuCores.sustainedCores()` detects 8-core chips with `>= 6` performance cores (`2.8–3.95 GHz`) and `>= 1` prime core `>= 4.0 GHz` (`SM8750`) and returns `"0,1,2,3,4,5"`.
   - `SessionPrefs.effectiveGameCpus()`, `GameEnvironmentStore.publishGameCores()`, `SessionService.addClientEnvironment()`, and `DeviceReport` stay synchronized so `DD_CLIENT_CPUS`, `DD_GAME_CPUS`, and live `/root/.config/droiddeck/game-cores` all resolve to `0,1,2,3,4,5` unless explicitly overridden by the user.
   - Result in Log 6: `WINE_CPU_TOPOLOGY=6:0,1,2,3,4,5`, `p6` (`cpu6,7`) stayed **`90%–100% idle` (`1017 MHz`)**, with **zero** `droiddeck-pace-cores` park/unpark thrashing.
2. **Zero-Copy Compositor & GPU Defaults**
   - `SessionPrefs.defaultTuSysmem()` defaults to `false` on Adreno 8xx and Adreno 730+ to keep tiled GMEM rendering active.
   - Enabled `FEX_DISKCACHE=1`, `DXVK_STATE_CACHE=1`, `DXVK_LOG_LEVEL=none`, and raised `GAMESCOPE_WSI_MIN_IMAGE_COUNT` to `"5"`.
   - Result in Log 6: 100% zero-copy, `render_scene 0.27–0.59 ms`, frame wait `0.05–0.09 ms`.
3. **Closed-Loop Thermal & Refresh Rate Control**
   - `ThermalGovernor` caps panel refresh rate to `60 Hz` from session start via `PerfMode` while leaving `outputFpsLimit()` at `FPS_UNPACED` (`-1`).
   - `GameThreadHints` defaults to `false` on fanless devices (`SOC_MODEL != "CQ8725S"`), stops boosting at `THERMAL_STATUS_LIGHT`, and derives ADPF actual work duration from compositor `contentFps()`.
   - `SessionActivity.onTrimMemory()` releases `pausedFrame` when the session is not suspended.

---

## 2. Technical Pitfalls to Avoid (Lessons Learned)

The following approaches were tested on device and confirmed to cause regressions:

1. **Do not feed panel refresh caps into `outputFpsLimit()`**: Setting `compositorFpsLimit = 60` instead of `-1` (`FPS_UNPACED`) sets `g_release_unpaced = 0` in `compositor.c`, disabling `render_on_commit` (`0 on arrival`) and introducing double-paced buffer release stalls.
2. **Do not call `window.setSustainedPerformanceMode(true)` on Galaxy S25**: Samsung's vendor implementation throttles CPU/GPU ceilings immediately from second zero even while cool.
3. **Do not step the LTPO panel down to `48 Hz` under thermal load**: Switching to `48 Hz` on S25 triggered `SurfaceControl` buffer holds up to `~82 ms`.
4. **Do not pass zero-copy `sceneWorkNanos()` as ADPF `actualWorkDurationNs`**: Zero-copy compositor work is only `0.4–0.6 ms`, misleading ADPF into underclocking the game's CPU threads.
5. **Do not call `PowerManager.getThermalHeadroom(10)` outside `ClockLogComponent`**: Android rate-limits this call to once per second per UID; competing callers receive `NaN`.
6. **Keep `/root/.config/droiddeck/game-cores` synchronized**: `steam-compatibility` (`dd_game_cpus()`) reads this live file and overwrites `DD_GAME_CPUS` back to `0-7` whenever the file exists and is empty (`\n`).

---

## 3. Physical Thermal Limit & Four Follow-Up Software Levers

In Log 6, DroidDeck's own software overhead is effectively eliminated (`render_scene < 0.6 ms`, `p6` idle 90–100%). The remaining battery temperature rise to `43.5–44.3 °C` at minutes 7–10 reflects the passive thermal envelope of a 6.2" fanless phone (~3.5–4 W): running **Stray (UE4 x86_64 → FEX → DXVK → Adreno 830)** at `1560×720` on 6 performance cores (`1.9–2.5 GHz`) plus GPU (`443–525 MHz`) draws ~4.5–5.5 W, eventually triggering Samsung's kernel battery-temperature ceiling (`p0` clamped to `960 MHz`, GPU to `342 → 222 MHz`).

To push total system power below ~3.5 W purely in software, four follow-up levers remain (ordered by expected impact):

### Lever 1 — Lower Render Resolution & Thermal Upscaling (Largest Impact: ~25–40% GPU Power)
- **Context**: `landscape720p` renders `1560×720` (**1.12M pixels**), which is 22% heavier than 16:9 `1280×720` (0.92M px) and ~2x heavier than `540p` (~0.56M px).
- **Proposed Work**:
  - Add lower internal render resolution presets (e.g., `540p` / `600p` or 16:9 `1280×720`) paired with `gamescope` **FSR / NIS** upscaling (instead of `Nearest`).
  - Optionally add a sustained/eco thermal profile that targets ~75% render scale on heavy UE4 titles so Adreno 830 holds 30 FPS at **`342–389 MHz`**, staying playable even after the vendor thermal ceiling engages above `42 °C`.
- **Code Areas**: `SessionPrefs.kt`, `GameResolution.kt`, `gamescope` arguments in `droiddeck-session` / `SessionService.kt`, `ThermalGovernor.kt`.
- **Trade-off**: Slightly softer native pixel sharpness, largely mitigated on a 6.2" panel with FSR/NIS.

### Lever 2 — 4-Core Sustained CPU Profile (`0,1,2,3`) & DXVK Shader Compiler Thread Cap (~15–25% CPU Power)
- **Context**: During minutes 4–5 of Log 6 (`20:19–20:20`), the 6 performance cores (`0..5`) still averaged `2.46–2.52 GHz`.
- **Proposed Work**:
  - Evaluate an optional **4-core (`0,1,2,3`)** sustained topology (`WINE_CPU_TOPOLOGY=4:0,1,2,3`) for fanless phones to curb peak parallel FEX/UE4/DXVK power draw.
  - Set `dxvk.numCompilerThreads = 2` (via `DXVK_CONFIG` in `GameEnvironmentStore.kt` / `SessionService.kt`) so background shader compilation during area transitions does not spike all 6 cores to `2.7–3.5 GHz`.
- **Code Areas**: `CpuCores.kt`, `SessionPrefs.kt`, `GameEnvironmentStore.kt`, `SessionService.kt`.
- **Trade-off**: Slightly longer initial loading and shader compilation; needs validation in CPU-heavy scenes.

### Lever 3 — Suspend Background Steam CEF (`steamwebhelper`) During Active Gameplay (~10–15% Power & RAM/zRAM Relief)
- **Context**: In Log 6, `ThermalGovernor` repeatedly logged `low memory pressure: avail=1130–1327 MB / 11113 MB` from minute 1 onward. Background `steamwebhelper` (Chromium/CEF) stays alive while playing, holding ~1–1.5 GB RAM and driving periodic `zRAM` / `kswapd` work.
- **Proposed Work**:
  - When `gamescope` reports the game has focus (already exposed in `/run/droiddeck-hud/frames` and read by `droiddeck-pace-cores`), send `SIGSTOP` to non-critical `steamwebhelper` renderer processes and automatically `SIGCONT` them when the Steam overlay opens or the game exits.
  - Safer intermediate step: pin `steamwebhelper` to a single core (`cpu0`) with `nice 19` and `ionice -c 3` while a game is focused.
- **Code Areas**: `tools/linuxfs/overlay/usr/local/bin/droiddeck-session`, `tools/linuxfs/overlay/usr/local/bin/droiddeck-pace-cores`.
- **Risk & Mitigation**: Must never stall Steam Input (gamepad), overlay activation, or Cloud Sync on exit; requires guaranteed `SIGCONT` traps on focus change and shutdown.

### Lever 4 — Minor Overhead Reductions (~5–10% Power)
- **Performance HUD (`mangoapp`)**: Disable the HUD overlay for normal play to avoid extra per-frame composition and polling overhead.
- **Vulkan Layer Audit**: `session.log` shows `VK_INSTANCE_LAYERS=VK_LAYER_VALVE_rpo:VK_LAYER_VALVE_fdm_injection` active on every game launch; benchmark disabling unnecessary non-VR layers to reduce CPU draw-call overhead.
- **FEX Preset Tuning**: Evaluate additional UE4-safe FEX flags (`X87ReducedPrecision`, TSO options in `FexPreset.kt`) while verifying stability.

---

## 4. Standard Verification Checklist

To keep thermal comparisons consistent across builds:
1. **Starting battery temperature `<= 33 °C`** (`adb shell dumpsys battery | findstr temperature` reports `<= 330`).
2. **Unplug USB** before starting gameplay (charging adds direct heat to the battery).
3. **Run for at least 10 minutes** in the same in-game area.
4. **Verify logs**:
   - `session.log`: confirm expected `droiddeck-proton: game cores ...` and `Windows sees ...` lines with zero `pace-cores` park/unpark churn.
   - `clocks.log`: record `battery °C/min` slope, `p6` idle percentage, mean `p0` and GPU clocks, and when `thermal` transitions occur.
   - `app.log`: confirm `[perf]` stays `copy 0`, 100% zero-copy, `render_scene < 1 ms`, and `[pacing]` stays `on arrival`.

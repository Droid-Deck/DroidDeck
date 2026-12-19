# Check Chromium WebGL readback on Mali with PanVK

A working WebGL context and a clean GL error flag can coexist with stale or transparent pixels. Use this check to compare Chromium's Vulkan paths when a KDE desktop shows intermittent WebGL corruption. It works with an installed Linux Chromium, Xwayland and Python 3. Run it in a terminal inside the desktop so it inherits the same display and Vulkan driver as other apps.

## Compare both paths

Copy [the probe](../../tools/mali_chromium_webgl.py) into the guest. Keep the desktop visible throughout the run. Leave the desktop resolution, presentation settings and GPU driver unchanged between trials.

```sh
python3 mali_chromium_webgl.py --control
python3 mali_chromium_webgl.py
```

Each command starts a new Chromium process with its own temporary profile, a private debugging pipe and a local blank page. Leave the Chromium sandbox settings alone. The probe needs no network access. Repeat in reverse order to catch startup variability.

Both paths request X11, ANGLE Vulkan and hardware Vulkan compositing. The control explicitly disables `VulkanFromANGLE`. The other command requests the following flags, which can also be tried with a separate Chromium profile for an offline WebGL workload.

```text
--ozone-platform=x11 --use-gl=angle --use-angle=vulkan --use-vulkan=native --enable-features=Vulkan,VulkanFromANGLE
```

## Read the results

The probe clears four strips on a 1280 × 720 WebGL 2 canvas. Colors swap on each animation frame and the check alternates between `gl.finish()` and `gl.flush()`. It checks the first pixel read after each clear. A retry could hide a stale read.

| Exit | Interpretation |
| --- | --- |
| 0 | All 480 reads matched within one RGB level and had opaque alpha. |
| 1 | At least one read failed the color comparison. The JSON includes the first expected and observed RGBA values. |
| 2 | Inconclusive. Check the driver, hardware compositing, context, GPU process and timeout. |

Record the device, Chromium and driver versions, display settings and JSON for both runs. The feature flag in the output describes the request. The backend check independently verifies that Chromium reports ANGLE Vulkan on Mali PanVK with hardware WebGL, Vulkan and GPU compositing enabled. Software fallbacks and Zink are excluded.

A pass covers WebGL readback in this window. Check presentation separately with a real workload before changing a launcher. For example, rotate a 3D chart with a fixed grid and compare frame intervals at the same backing canvas size. A script can update its camera several times between frames that reach the screen. Record both the canvas dimensions and its CSS size, since a twofold scale on each axis quadruples the number of pixels.

The JSON field `timingMs` separates the 60 four-strip batches using `finish` from the 60 using `flush`. Each batch includes the four clears, synchronizations, pixel reads and comparisons. The 119 callback intervals also include time waiting for the next animation callback. Each group reports a count, nearest-rank P95, maximum and count strictly over 100 ms before rounding. These wall-clock measurements include scheduling delays. GPU execution and display scanout require separate measurements. Slow batches do not affect the pixel pass threshold.

On exit 2, check the error for a hidden page, unavailable WebGL 2 context, lost context or failed read. Other browser exceptions keep the generic failure message.

Keep these flags local to the test profile. Native Wayland, Steam's web helper, Electron and other GPUs need separate checks.

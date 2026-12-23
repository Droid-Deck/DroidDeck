# Experimental Android XR support

This contribution adds an Android XR entry while keeping the existing Quest native runtime, Activity, controller path and tracking ABI.

## Boundaries

```text
SessionActivity
  ├─ QuestXrActivity → existing questxr runtime (unchanged)
  └─ AndroidXrActivity → droiddeckandroidxr → xr-core runtime
                                              ├─ OpenXR lifecycle and stereo
                                              ├─ runtime hand actions and joints
                                              └─ existing guest frame transport
SteamVR driver
  ├─ legacy tracking session → existing Quest controller path
  └─ explicit Android XR session → hand input and skeleton sidecars
```

Android XR uses its own native library and Activity. `xr-core` contains the Android XR implementation and portable input contracts; this PR does not migrate Quest to that implementation. Quest startup and tracking/controller files retain their upstream behavior. The normal PadBridge filter remains unchanged; stricter headset-input filtering is opt-in from the Android XR input adapter.

## Entry and lifecycle

System features select Android XR after the existing Quest detection. Capability checks happen inside the Full Space unmanaged Activity. Optional OpenXR-library and hand-tracking declarations do not establish device compatibility.

The Activity defaults to automatic hand/controller selection and preserves an explicit `xr_input=hands|controllers|auto` override. It associates ownership with the current Steam session and starts the guest after the XR session is visible or focused and has published valid tracking with the Android XR session marker. A retiring Activity cannot hide or stop its replacement. Initialization or guest failure returns to the panel. Closing immersive mode stops SteamVR and can interrupt an active game. Native XR devices can launch SteamVR from the Steam home screen without USB glasses or the phone-camera placement check.

Reference spaces prefer STAGE, LOCAL_FLOOR, then LOCAL. No fabricated floor is added to LOCAL. Initial localization changes before the first uploaded guest frame reset the input origin and allow startup to continue. A reference-space change after guest frames have been uploaded ends the Android XR session until a restarted guest can produce matching frame poses.

## Input

The Android XR runtime reads `XR_EXT_hand_interaction` when available. A capability-selected fallback uses `XR_EXT_hand_tracking` with `XR_FB_hand_tracking_aim`. These are runtime extension providers, not separate platform gesture recognizers.

Aim and grip remain distinct. Runtime select/pinch drives existing SteamVR trigger components; runtime grasp drives grip when available. Tracking/focus/session/origin discontinuities release held input and require release before rearming. The runtime does not infer gestures from camera images or invent missing sticks or face buttons.

The 26 OpenXR joints are converted to SteamVR's 31-bone parent-space skeleton. Android XR uses separate tracked-hand and Touch-compatible controller device pairs with input profiles fixed at activation; switching modes disconnects the previous pair. This permits Galaxy XR controllers without rewriting an activated hand device's bindings. Joint tracking depends on permission and actual tracker availability. A Dashboard hand model alone does not prove application skeletal input.

SteamVR's reference gloves are skinned GLB meshes, not ordinary controller OBJ models. Android XR loads the slim left/right gloves from the installed SteamVR resources; Valve assets are not redistributed in the APK. Its GLES renderer updates skin matrices from the same real joints used by the SteamVR skeleton. There are no pinch-driven visual poses in this path. The wrist and finger coordinate bases differ.

The existing `scene-focus.json` controls local glove visibility: only a live SteamVR Dashboard or the background/vrstartup scene shows them. Games keep ownership of their hand graphics and receive both SteamVR skeletal motion ranges. While local gloves own menu/background visuals, an Android XR input flag selects pose-only render models so SteamVR does not draw duplicate static gloves. Games and a failed local model load retain the controller-model fallback, including games that only consume ordinary render models. Tracking loss and focus loss hide local gloves. The guest stream has no depth buffer, so local gloves cannot use guest scene depth for occlusion; menu overlap needs physical acceptance.

Holding both runtime pinch values requests a system-button pulse after releasing trigger/grip. Ordinary gamepads route through PadBridge; View/Select + Menu/Start requests the same pulse. A gamepad does not become a tracked hand, and applications must support gamepad navigation. Orientation, drag and menu recall still need hardware acceptance.

## Flat Steam windows on AURA

On the XREAL AURA puck, Steam defaults to **Follow screen** in both orientations.
DroidDeck uses the game surface inside the Android XR window at launch and updates
the output when the window resizes. Steam's interface scale only changes the size
of the interface. Games that lock their own aspect ratio can still show black bars.

Saved resolutions take priority. To switch an existing setup, choose **Follow screen**
for the relevant orientation in Steam's display settings in DroidDeck, then start
a new session. This works with Smart glasses turned off.

## AURA Joy-Con settings and heading stabilization

The **Joy-Cons as VR controllers** setting controls whether Android XR takes over Joy-Con
input. Turning it off releases the motion sensors and restores ordinary gamepad routing.
With `xr_input=controllers`, Joy-Cons stay on the ordinary gamepad path even when the
setting is on.
The Android XR Joy-Con path is enabled only on the XREAL AURA Android XR puck, matching
`Build.MANUFACTURER=XREAL`, `Build.MODEL=Android XR Puck` and `Build.DEVICE=axrpuck`
(case-insensitively). Other devices retain ordinary Joy-Con gamepad routing. They do not
claim Joy-Cons for XR, subscribe to their IMU sensors, or publish hybrid controller packets,
so hand-based placement, stomach-level fallback, optical heading correction and Joy-Con
controller visuals remain inactive there. This gate does not depend on attached USB glasses.

On AURA, Android Back opens the DroidDeck session menu when the OpenXR runtime supports
`XR_KHR_android_surface_swapchain` and the menu is available. Otherwise, Back can end
the XR session. Closing the menu returns to the immersive view.
The AURA activity has a separate task so opening the menu does not
destroy the native XR session or its Joy-Con orientation state. Other Android XR devices
retain their existing Back behavior.

The puck has an AURA pane in Smart glasses settings. **SteamVR view zoom** defaults to
100% and can magnify the view up to 300%. It applies the same per-eye visual zoom to the
guest image and locally rendered gloves without changing SteamVR resolution settings or
the physical lens field of view. It takes effect live and is independent of Joy-Con mode.

**Experimental Joy-Con 6DoF** and
**Camera-guided calibration** both default to off, including upgrades without saved choices.
With 6DoF off, Joy-Con buttons and IMU aim remain active, and the existing arm model supplies
inferred controller placement relative to the head. Optical hand poses and remembered optical
positions do not influence the controllers. Ordinary hand tracking remains available when
Joy-Cons are disconnected.

With experimental 6DoF on, the controller's IMU supplies aim and OpenXR hands supply position,
with the existing stomach-level fallback when hands are lost. Camera-guided calibration is
a separate opt-in and only takes effect while 6DoF is on. Disabling camera assistance clears
the learned optical reference; enabling it again requires another manual recenter to calibrate.
Manual recenter remains available in either mode, without requiring visible hands.

With both options enabled, look forward, point the Joy-Con forward with the
hand visible, and hold Capture (left) or Home (right) for 0.8 seconds. Keep the hand steady
for another half second. Each side learns its own palm-to-controller orientation from a
500 ms stable tracking window within three seconds of recentering. Recenter still works
without visible hands; in that case optical stabilization stays inactive.

Once calibrated, steady tracked palms and wrists can correct yaw at up to one degree per
second, with a one-degree deadband and five-second response. Pitch, roll, buttons and immediate
IMU motion remain unchanged. Correction pauses during swings, stale sensors, optical loss or
reacquisition. Persistent errors above 30 degrees or inconsistent hand orientation require
another recenter. A changed grip can resemble drift; recalibrate after changing the grip.
The reference is not saved across controller/fusion resets or XR session/origin changes.

Ordinary device metadata changes preserve fusion and heading when controller and sensor
identities match. Diagnostics distinguish manual recenter, sensor reset and missing samples.
The `joyConHeading` entries in `xr-health.json` report reference readiness, heading error,
applied correction, sample age and alignment reason. Optical calibration needs actual tracked
joint poses; inferred hand positions, aiming rays and the stomach-level fallback are not references.

## Protocol and rendering

The existing 296-byte tracking protocol v1 is unchanged. Quest continues to publish `active=1`; Android XR uses `active=4` for the suspend-adjusted guest clock. Guest readers also accept older Android XR packets with `active=3` and use host time for them after an APK rollback. The driver reads input-v2 and skeleton sidecars only in that Android XR session. Sidecars carry session generation, origin epoch and timestamps, with atomic snapshots and single-writer ownership.

If a custom SteamVR helper lacks ordered Stop support, avoid launching SteamVR directly while using the menu. The helper can stop whichever instance is running when it handles Stop. If DroidDeck cannot identify the launch, wait for it to settle and press Stop again. Only helpers that can preserve ordering across retries receive automatic retries.

The packaged SteamVR launcher and the guest agent coordinate starts through
`droiddeck-steamvr/menu.lock` in `XDG_RUNTIME_DIR`. A custom launcher invoked directly
must also take this lock shared before `start.lock` and keep it through startup. The
agent holds `menu.lock` exclusively during legacy Stop so the helper can take
`start.lock` itself. A direct invocation that bypasses this protocol can race Stop.
A detached helper worker should retain its launch environment, session or inherited
launch descriptor. If the agent cannot identify a pending launch, retry Stop after it
settles. Helpers that manage their own lifecycle should support timestamped `stop-before`.

Stop any running SteamVR session before entering Android XR so the new process loads the checked libraries. Quest and Android XR check that the running APK staged the guest agent, SteamVR helper and settings script. If staging failed, restart the Steam session to retry. Android XR also checks the packaged SteamVR driver and capture layer in `/usr/local/lib/droiddeck-vr` before launch. If the guest overrides `DROIDDECK_VR_DIR` or `DROIDDECK_VR_HELPER` with a different path, remove the override and restart the guest before starting Android XR.

Frames use the existing guest transport. The Android XR receiver can acknowledge GPU-buffer completion off its display thread; the Quest receiver remains unchanged. The existing Quest display clock, head-velocity behavior and Vulkan capture implementation are retained.

## Retrying SteamVR preference restoration

If shutdown reports a preference restoration error, close SteamVR and run `droiddeck-steamvr restore-settings` in the guest. The command refuses to run while a SteamVR process is active or a launch holds the lock. Once idle, it retires any leftover display marker. It retries restoration from `~/.local/share/droiddeck/steamvr-quest-settings.json` without starting a headset session. If the helper reports an invalid backup, preserve it and recover a known good copy from the same installation before retrying. A successful restore removes the backup.

## Hardware testing and experimental GPU dependency

The physical test device is **XREAL AURA**, reporting an **Adreno 831** GPU (chip ID `0x44050100`). Testing used a separately built experimental Mesa/Turnip package, `DD-Turnip-AURA831-prototype3`, imported through DroidDeck's driver selection. Its exact-chip entry uses an A830-profile hypothesis; this is not established native or general Adreno 831 support. The GPU changes and binaries are outside this contribution.

On an earlier, broader experimental fork build with that GPU package, the tester confirmed that **Aircar** displayed its city/cockpit, head turning worked and a connected gamepad controlled the application. Right-eye corruption was subsequently reported resolved, but noticeable jitter remains, especially when the SteamVR Dashboard is open. This is limited experimental evidence, not a stable-gameplay or general-compatibility claim.

The reduced contribution has since been packaged, installed and started through Steam and SteamVR on the same device. Both installed SteamVR reference glove models and the skinning shaders loaded. The latest observation had no tracked hands in view: actual animated glove drawing, wrist orientation and pinch dragging still need physical acceptance. Aircar has not been revalidated end to end on this latest reduced source. No other Android XR headset is validated by these observations.

On 2026-10-26, a community tester supplied a recording of the `informalTechCode/DroidDeckXR` `feat/android-xr` build on Samsung Galaxy XR and confirmed using Galaxy XR physical controllers. It shows Steam/SteamVR startup, menu interaction and Ding Dong VR gameplay. This supports the original implementation; this rebased combination still needs Galaxy XR and AURA regression testing. The recording does not establish articulated hand tracking, haptics, every button or sustained performance.

## Validation limits

The main application is the only APK target. Device-specific GPU drivers, per-chip tuning, scheduling experiments, Quest hand/controller switching and unrelated game fixes are excluded.

This reduced contribution needs fresh Android XR end-to-end acceptance. Automated contracts, application compilation and Linux driver checks cannot establish headset behavior or smooth gameplay. Dashboard jitter and application skeletal input remain open acceptance items. See the [runbook](android-xr-runbook.md).

After starting a Steam session and installing SteamVR, a debug build can be checked with:

```sh
python3 tools/test_xr.py --input controllers --serial <serial> --seconds 30
python3 tools/test_xr.py --input hands --serial <serial> --seconds 30
```

Controller validation requires both runtime controllers active in the final sample as well as advancing guest images. It does not prove buttons, haptics or SteamVR input consumption. Automatic mode checks the runtime/image path without certifying a particular input source. Guest-frame stall timing starts when frames arrive; a run with no guest images still fails. A logcat capture error is recorded separately from the validation verdict.

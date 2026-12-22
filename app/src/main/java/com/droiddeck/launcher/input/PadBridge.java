package com.droiddeck.launcher.input;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.droiddeck.launcher.session.SessionState;

import java.io.File;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicIntegerArray;

public final class PadBridge {
    private static final String TAG = "PadBridge";
    public static final int SLOTS = 4;
    public static final int LEFT_STICK = 1;
    public static final int RIGHT_STICK = 2;
    private static final float DEAD_ZONE = 0.12f;
    private float stickDeadZone = DEAD_ZONE;
    private static final int[] JOYSTICK_AXES = {
            MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_RX, MotionEvent.AXIS_RY,
            MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_LTRIGGER,
            MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS
    };
    private static final int[] CONTROLLER_BUTTONS = {
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR,
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2
    };
    private static final int[] ROUTED_PASS_THROUGH = {PadState.GUIDE, PadState.QAM, PadState.SELECT};
    private static final long QAM_GUIDE_LEAD_MIN_MS = 80;
    private static final long QAM_GUIDE_LEAD_MAX_MS = 1500;
    private static final int QAM_GUIDE_LEAD_FRAMES = 8;
    private static final long QAM_A_HOLD_MS = 200;
    static final long CONTROLLER_SETTLE_MS = 300;
    private static final long QAM_GUIDE_TAIL_MS = 200;
    private static final Handler chordHandler;
    static {
        android.os.HandlerThread thread = new android.os.HandlerThread("qam-chord", android.os.Process.THREAD_PRIORITY_DISPLAY);
        thread.start();
        chordHandler = new Handler(thread.getLooper());
    }

    private final File fakeInputDir;
    private final FakeInputWriter writer;
    private final PadState state = new PadState();
    private final SwitchProButtons switchProButtons = new SwitchProButtons();
    private String primaryDevice = "";
    private final int[] owners = new int[SLOTS];
    private final int[] partners = new int[SLOTS];
    private volatile java.util.function.IntPredicate excluded = id -> false;
    private Object xrJoyConOwner;
    private final FakeInputWriter[] playerWriters = new FakeInputWriter[SLOTS];
    private final PadState[] playerStates = new PadState[SLOTS];
    private final boolean[] physicalSelect = new boolean[SLOTS];
    private final boolean[] touchpadSelect = new boolean[SLOTS];
    private final int[] touchpadDevices = new int[SLOTS];
    private final float[][] rawSticks = new float[SLOTS][4];
    private final Map<Integer, Boolean> rightStickLayouts = new HashMap<>();
    private int reinjectedDevice = NO_CONTROLLER;
    private final TriggerKey[][] keyTriggers = TriggerKey.slots(SLOTS);
    private final int[] retainedSticks = new int[SLOTS];
    private final PadState effectiveState = new PadState();
    private final PadState homeGuideReport = new PadState();
    private final PadState combinedState = new PadState();
    private InputRouter inputRouter;
    private final InputRouter.PadSource[] physicalRoutes = new InputRouter.PadSource[SLOTS];
    private final java.util.IdentityHashMap<Object, TouchSource> touchSources = new java.util.IdentityHashMap<>();
    private final Object defaultTouchSource = new Object();

    private static final class TouchSource {
        final PadState raw = new PadState();
        final PadState passthrough = new PadState();
        final InputRole role;
        boolean routed;
        InputRouter.PadSource route;
        TouchSource(InputRole role) { this.role = role; }
    }
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable settledSync = this::controllersSettled;
    private boolean controllersSettling;
    private boolean open;
    private volatile boolean builtinPad = true;
    private TouchRoute touchRoute;
    private boolean touchMouseActive;
    private final PadState routedTouch = new PadState();
    private boolean systemGuidePressed;
    private boolean systemQamPressed;
    private boolean backQamPressed;
    private boolean homeGuidePressed;
    private int homeGuideSlot = -1;
    private final PadState lastBackQamReport = new PadState();
    private final PadState lastWrittenReport = new PadState();
    private final PadState liveReport = new PadState();
    private boolean backQamAxesBlocked;
    private final java.util.Set<Runnable> backQamWrites = new java.util.HashSet<>();
    private final java.util.Map<Runnable, PadState> queuedReports = new java.util.HashMap<>();
    private static final class QueuedTouchpad {
        final int device, mask;
        final boolean physicalSelect;
        QueuedTouchpad(int device, int mask, boolean physicalSelect) {
            this.device = device;
            this.mask = mask;
            this.physicalSelect = physicalSelect;
        }
    }
    private final java.util.Map<Runnable, QueuedTouchpad> queuedTouchpad = new java.util.HashMap<>();
    private final PadState beforeTouchpad = new PadState();
    private int touchpadMask;
    private boolean releaseWithoutLead;
    private long backQamDelayMs, backQamWriteAt;
    private boolean qamChordActive;
    private int chordButton = -1;
    private boolean chordButtonPressed;
    private boolean qamTapPressed;
    private boolean guideTapPressed;
    private int guideTapGeneration;
    private boolean vrStickTapPressed;
    private int vrStickTapGeneration;
    private boolean routedQamPressed;
    private int qamChordGeneration;
    private volatile Runnable onPlayerInput;
    private Runnable onChordInput;
    private final java.util.concurrent.atomic.AtomicBoolean playerInputPosted = new java.util.concurrent.atomic.AtomicBoolean();

    private static final long STATS_WINDOW_MS = 10_000;
    private int statButtons, statAxes, statOnScreen, statDropped;
    private String statDevice;
    private boolean statsScheduled;
    private final java.util.Set<Integer> seenDevices = new java.util.HashSet<>();
    private int lastDeviceId = Integer.MIN_VALUE;

    public static final int NO_CONTROLLER = -1;
    private static volatile int activeControllerId = NO_CONTROLLER;
    private static final AtomicIntegerArray slotControllers = new AtomicIntegerArray(SLOTS);
    private static final AtomicIntegerArray slotJoyCons = new AtomicIntegerArray(SLOTS * 2);
    static {
        for (int slot = 0; slot < SLOTS; slot++) slotControllers.set(slot, NO_CONTROLLER);
        for (int i = 0; i < SLOTS * 2; i++) slotJoyCons.set(i, NO_CONTROLLER);
    }

    public static int activeControllerId() { return activeControllerId; }

    public static int controllerForSlot(int slot) {
        return slot >= 0 && slot < SLOTS ? slotControllers.get(slot) : activeControllerId;
    }

    public static int joyConForSlot(int slot, int side) {
        return slot >= 0 && slot < SLOTS && (side == JoyCon.LEFT || side == JoyCon.RIGHT)
                ? slotJoyCons.get(slot * 2 + side) : NO_CONTROLLER;
    }

    public PadBridge(File fakeInputDir) {
        this.fakeInputDir = fakeInputDir;
        writer = new FakeInputWriter(fakeInputDir.getAbsolutePath(), 0);
        Arrays.fill(owners, NO_CONTROLLER);
        Arrays.fill(partners, NO_CONTROLLER);
        Arrays.fill(touchpadDevices, NO_CONTROLLER);
        for (int slot = 1; slot < SLOTS; slot++) playerStates[slot] = new PadState();
    }

    public synchronized void setInputRouter(InputRouter router) {
        if (inputRouter == router) return;
        for (InputRouter.PadSource route : physicalRoutes) if (route != null) route.close();
        for (TouchSource source : touchSources.values()) if (source.route != null) source.route.close();
        inputRouter = router;
        for (int slot = 0; slot < SLOTS; slot++) physicalRoutes[slot] = router == null ? null : router.pad(InputRole.PHYSICAL, stateFor(slot));
        for (TouchSource source : touchSources.values()) source.route = router == null || source.routed ? null : router.pad(source.role, source.raw);
        clearBackQamWrites();
        if (open) publish();
        for (int slot = 1; slot < SLOTS; slot++) if (playerWriters[slot] != null) publish(slot);
    }

    public synchronized boolean hasInputRouter() { return inputRouter != null; }

    public synchronized InputRouter getInputRouter() { return inputRouter; }

    public synchronized void setInputProfile(InputProfile profile) {
        if (inputRouter == null) return;
        inputRouter.setProfile(profile);
        clearBackQamWrites();
        if (open) publish();
        for (int slot = 1; slot < SLOTS; slot++) if (playerWriters[slot] != null) publish(slot);
    }

    public synchronized void setInputEnabled(boolean enabled) {
        if (inputRouter == null || !inputRouter.setEnabled(enabled)) return;
        if (!enabled) clearBackQamWrites();
        if (open) publish();
        for (int slot = 1; slot < SLOTS; slot++) if (playerWriters[slot] != null) publish(slot);
        DeckControls.INSTANCE.refresh();
    }

    public void setExcluded(java.util.function.IntPredicate devices) {
        excluded = devices;
    }

    public synchronized void claimXrJoyCons(Object owner) {
        xrJoyConOwner = java.util.Objects.requireNonNull(owner);
        for (int id : InputDevice.getDeviceIds()) {
            if (JoyCon.side(InputDevice.getDevice(id)) >= 0) onDeviceRemoved(id);
        }
    }

    public synchronized void releaseXrJoyCons(Object owner) {
        if (xrJoyConOwner == owner) xrJoyConOwner = null;
    }

    private boolean isExcluded(int deviceId) {
        return excluded.test(deviceId) ||
                (xrJoyConOwner != null && JoyCon.side(InputDevice.getDevice(deviceId)) >= 0);
    }

    public synchronized void setBuiltinPad(boolean on) {
        boolean changed = builtinPad != on;
        builtinPad = on;
        if (changed && !on) resetBuiltin();
    }

    private static volatile int firstSlot;

    public static void setFirstSlot(int slot) {
        firstSlot = slot;
    }

    private int firstPlayerSlot() {
        return firstSlot;
    }

    private void resetBuiltin() {
        homeGuidePressed = false;
        clearBackQamWrites();
        routedTouch.clear();
        for (TouchSource source : touchSources.values()) {
            source.raw.clear();
            if (source.route != null) source.route.release();
        }
        systemGuidePressed = false;
        systemQamPressed = false;
        backQamPressed = false;
        qamTapPressed = false;
        guideTapPressed = false;
        guideTapGeneration++;
        vrStickTapPressed = false;
        vrStickTapGeneration++;
        qamChordActive = false;
        chordButtonPressed = false;
        qamChordGeneration++;
        chordHandler.removeCallbacksAndMessages(null);
        clearPlayerState(0);
        publish();
    }

    public synchronized boolean start() {
        if (!open) {
            open = writer.open();
            Log.i(TAG, "ring slot 0" + (open ? " open" : " NOT open"));
        }
        return open;
    }

    public synchronized void stop() {
        controllersSettling = false;
        mainHandler.removeCallbacks(settledSync);
        guideTapPressed = false;
        guideTapGeneration++;
        vrStickTapPressed = false;
        vrStickTapGeneration++;
        if (inputRouter != null) inputRouter.releaseAll();
        for (TouchSource source : touchSources.values()) if (source.route != null) source.route.close();
        touchSources.clear();
        for (InputRouter.PadSource route : physicalRoutes) if (route != null) route.close();
        Arrays.fill(physicalRoutes, null);
        inputRouter = null;
        homeGuidePressed = false;
        homeGuideSlot = -1;
        clearBackQamWrites();
        releaseBackPaddles();
        activeControllerId = NO_CONTROLLER;
        primaryDevice = "";
        rightStickLayouts.clear();
        reinjectedDevice = NO_CONTROLLER;
        for (int slot = 0; slot < SLOTS; slot++) {
            owners[slot] = NO_CONTROLLER;
            partners[slot] = NO_CONTROLLER;
            slotControllers.set(slot, NO_CONTROLLER);
            clearJoyCons(slot);
            if (playerWriters[slot] != null) {
                playerWriters[slot].destroy();
                playerWriters[slot] = null;
            }
            clearPlayerState(slot);
        }
        systemGuidePressed = false;
        systemQamPressed = false;
        backQamPressed = false;
        qamChordActive = false;
        chordButtonPressed = false;
        qamTapPressed = false;
        qamChordGeneration++;
        if (open) {
            clearPlayerState(0);
            writer.writePad(state);
            writer.close();
            open = false;
        }
    }

    static boolean isSystemVirtualInputName(String name) {
        if (name == null) return false;
        String lower = name.trim().toLowerCase(java.util.Locale.ROOT);
        // Xiaomi's "ui-input-xiaomi" is a system uinput device that also reports gamepad sources.
        return lower.startsWith("uinput-") || lower.startsWith("uinput_") || lower.equals("ui-input-xiaomi");
    }

    private static boolean isVirtualInput(InputDevice device) {
        // scrcpy's UHID pad is internal and reports the wired Xbox 360 USB identity.
        return device.isVirtual() || isSystemVirtualInputName(device.getName())
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !device.isExternal()
                && device.getVendorId() == 0x045e && device.getProductId() == 0x028e
                && "Microsoft X-Box 360 Pad".equals(device.getName()));
    }

    private static boolean isDigitizer(InputDevice device) {
        return device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)
                || device.supportsSource(InputDevice.SOURCE_STYLUS)
                || device.supportsSource(InputDevice.SOURCE_BLUETOOTH_STYLUS);
    }

    public static boolean isFromController(InputDevice device) {
        if (device == null) return false;
        if (isVirtualInput(device)) return false;
        if (device.supportsSource(InputDevice.SOURCE_GAMEPAD)) return true;
        // Touch/stylus digitizers (e.g. Xiaomi tablet stylus nodes) can also advertise SOURCE_JOYSTICK.
        if (isDigitizer(device)) return false;
        if (!device.supportsSource(InputDevice.SOURCE_JOYSTICK)) return false;
        if (device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC) return true;
        for (int axis : JOYSTICK_AXES) {
            InputDevice.MotionRange range = device.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK);
            if (range != null && range.getMax() > range.getMin()) return true;
        }
        for (boolean present : device.hasKeys(CONTROLLER_BUTTONS)) {
            if (present) return true;
        }
        return false;
    }

    public static boolean isControllerKeyEvent(KeyEvent event) {
        return isControllerKeyEvent(event, event.getDevice());
    }

    /** For controller keys consumed before {@link #onKeyEvent}: reinjected motion is attributed by them too. */
    public static void noteControllerKey(KeyEvent event) {
        if (isControllerKeyEvent(event)) activeControllerId = event.getDeviceId();
    }

    static boolean isControllerKeyEvent(KeyEvent event, InputDevice device) {
        if (device == null || isVirtualInput(device)) return false;
        if (KeyEvent.isGamepadButton(event.getKeyCode())) {
            return device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                    || (device.supportsSource(InputDevice.SOURCE_JOYSTICK) && !isDigitizer(device));
        }
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_MOVE_HOME:
                if (!isFromController(device)) return false;
                return device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                        || device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC
                        || event.isFromSource(InputDevice.SOURCE_GAMEPAD)
                        || event.isFromSource(InputDevice.SOURCE_JOYSTICK);
            default: return false;
        }
    }

    public static boolean isControllerMotionEvent(MotionEvent event) {
        return isControllerMotionEvent(event, motionDevice(event));
    }

    public static InputDevice motionDevice(MotionEvent event) {
        InputDevice device = event.getDevice();
        if (event.getDeviceId() != KeyCharacterMap.VIRTUAL_KEYBOARD
                || !event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return device;
        // Accessibility input filters (OxygenOS 12 with Accessibility Menu on) reinject joystick
        // motion under the virtual keyboard's id while the pad's key events keep the real id.
        InputDevice active = InputDevice.getDevice(activeControllerId);
        if (isFromController(active) && active.supportsSource(InputDevice.SOURCE_JOYSTICK)) return active;
        InputDevice only = null;
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice candidate = InputDevice.getDevice(id);
            if (!isFromController(candidate) || !candidate.supportsSource(InputDevice.SOURCE_JOYSTICK)) continue;
            if (only != null) return device;
            only = candidate;
        }
        return only != null ? only : device;
    }

    static boolean isControllerMotionEvent(MotionEvent event, InputDevice device) {
        return event.isFromSource(InputDevice.SOURCE_JOYSTICK) && device != null && !isVirtualInput(device)
                && (device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                || (device.supportsSource(InputDevice.SOURCE_JOYSTICK) && !isDigitizer(device)));
    }

    public static boolean isPadKey(int keyCode, int keyboardType) {
        if ((keyCode >= KeyEvent.KEYCODE_BUTTON_A && keyCode <= KeyEvent.KEYCODE_BUTTON_MODE)
                || (keyCode >= KeyEvent.KEYCODE_BUTTON_1 && keyCode <= KeyEvent.KEYCODE_BUTTON_16)) return true;
        if (keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC) return false;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_MENU: return true;
            default: return false;
        }
    }

    public static boolean anyControllerConnected() {
        for (int id : InputDevice.getDeviceIds()) {
            if (isFromController(InputDevice.getDevice(id))) return true;
        }
        return false;
    }

    /** Some vendor input services replace a new controller with a copy within 100 ms. Wine loses a
     *  controller that appears, leaves and returns that fast until the game restarts. */
    public synchronized void controllerAdded() {
        controllersSettling = true;
        resumeDiscovery();
    }

    /** Removals go unheard while the session is paused, so no controller may become a player then. */
    public synchronized void pauseDiscovery() {
        mainHandler.removeCallbacks(settledSync);
    }

    /** @return whether a scan is waiting for new controllers to settle */
    public synchronized boolean resumeDiscovery() {
        if (!controllersSettling) return false;
        mainHandler.removeCallbacks(settledSync);
        mainHandler.postDelayed(settledSync, CONTROLLER_SETTLE_MS);
        return true;
    }

    private synchronized void controllersSettled() {
        controllersSettling = false;
        syncConnectedControllers();
    }

    /** Pairing two Joy-Cons releases what either one holds, so a waiting pair joins before its input counts. */
    private int inputSlotFor(InputDevice device) {
        if (controllersSettling) {
            if (playerSlot(device.getId()) < 0 && earlierControllersFillSlots(device)) return -1;
            pairWaitingJoyCon(device);
        }
        return slotFor(device);
    }

    private void pairWaitingJoyCon(InputDevice device) {
        int side = JoyCon.side(device);
        if (side < 0) return;
        for (int deviceId : InputDevice.getDeviceIds()) {
            InputDevice other = InputDevice.getDevice(deviceId);
            if (!isFromController(other) || JoyCon.side(other) != 1 - side || isExcluded(deviceId) || playerSlot(deviceId) >= 0) continue;
            int slot = slotFor(device);
            if (slot < 0 || partners[slot] != NO_CONTROLLER) return;
            int joined = slotFor(other);
            if (joined >= 0) publish(joined);
        }
    }

    private int waitingSlotFor(InputDevice device) {
        return controllersSettling && !isExcluded(device.getId()) ? inputSlotFor(device) : -1;
    }

    /** Device ids rise in connection order; a Joy-Con shares its slot with one of the other side. */
    private boolean earlierControllersFillSlots(InputDevice device) {
        int free = 0;
        int[] lone = new int[2];
        for (int slot = firstPlayerSlot(); slot < SLOTS; slot++) {
            InputDevice owner = owners[slot] == NO_CONTROLLER ? null : InputDevice.getDevice(owners[slot]);
            InputDevice partner = partners[slot] == NO_CONTROLLER ? null : InputDevice.getDevice(partners[slot]);
            if (owner != null && partner != null) continue;
            InputDevice only = owner != null ? owner : partner;
            if (only == null) free++;
            else if (JoyCon.side(only) >= 0) lone[JoyCon.side(only)]++;
        }
        for (int deviceId : InputDevice.getDeviceIds()) {
            InputDevice other = InputDevice.getDevice(deviceId);
            if (deviceId >= device.getId() || !isFromController(other) || isExcluded(deviceId) || playerSlot(deviceId) >= 0) continue;
            int side = JoyCon.side(other);
            if (side >= 0 && lone[1 - side] > 0) {
                lone[1 - side]--;
                continue;
            }
            if (free == 0) continue;
            free--;
            if (side >= 0) lone[side]++;
        }
        int side = JoyCon.side(device);
        return free == 0 && (side < 0 || lone[1 - side] == 0);
    }

    private static boolean pressesHat(float hatX, float hatY) {
        return Math.abs(hatX) > 0.5f || Math.abs(hatY) > 0.5f;
    }

    private int playerSlot(int deviceId) {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (owners[slot] == deviceId || partners[slot] == deviceId) return slot;
        }
        return -1;
    }

    public synchronized void syncConnectedControllers() {
        syncConnectedControllers(device -> true);
    }

    public synchronized void syncConnectedControllers(java.util.function.Predicate<InputDevice> accepts) {
        for (int deviceId : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(deviceId);
            if (!isFromController(device) || isExcluded(deviceId) || !accepts.test(device)) continue;
            int slot = slotFor(device);
            if (slot >= 0) publish(slot);
        }
    }

    public void setOnPlayerInput(Runnable listener) {
        onPlayerInput = listener;
    }

    public synchronized void setOnChordInput(Runnable listener) {
        onChordInput = listener;
    }

    private void noteChordInput(int slot) {
        if (slot == 0 && onChordInput != null) onChordInput.run();
    }

    private void notePlayerInput() {
        Runnable listener = onPlayerInput;
        if (listener == null || !playerInputPosted.compareAndSet(false, true)) return;
        mainHandler.post(() -> {
            playerInputPosted.set(false);
            listener.run();
        });
    }

    public synchronized void setSwitchProInputDevice(String device) {
        switchProButtons.setSelectedDevice(device);
    }

    public synchronized boolean usesSwitchProButtons(InputDevice device) {
        if (partners[0] != NO_CONTROLLER) return false;
        if (owners[0] != NO_CONTROLLER) {
            return owners[0] == device.getId() && switchProButtons.usesSwap(primaryDevice, state);
        }
        if (switchProButtons.getSelectedDevice().isEmpty()) return false;
        for (int i = 1; i < SLOTS; i++) {
            if (owners[i] == device.getId() || partners[i] == device.getId()) return false;
        }
        return firstPlayerSlot() == 0 && switchProButtons.getSelectedDevice().equals(PhysicalInputKey.Companion.identity(device));
    }

    public synchronized boolean onKeyEvent(KeyEvent event) {
        InputDevice device = event.getDevice();
        if (!isControllerKeyEvent(event, device) || isExcluded(event.getDeviceId())) return false;
        int slot = inputSlotFor(device);
        if (slot < 0) return false;
        int side = JoyCon.side(device);
        if (side >= 0 && partners[slot] != NO_CONTROLLER && JoyCon.isRail(side, event.getScanCode())) return true;
        long timing = InputTiming.begin();
        PadState pad = stateFor(slot);
        boolean pressed = event.getAction() == KeyEvent.ACTION_DOWN;
        switch (switchProButtons.keyCode(event.getKeyCode(), slot, primaryDevice, pad)) {
            case KeyEvent.KEYCODE_BUTTON_A: pad.press(0, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_B: pad.press(1, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_X: pad.press(2, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_Y: pad.press(3, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_L1: pad.press(4, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_R1: pad.press(5, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
            case KeyEvent.KEYCODE_BACK:
                physicalSelect[slot] = pressed;
                pad.press(6, pressed || touchpadSelect[slot]);
                break;
            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_MENU: pad.press(7, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: pad.press(8, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: pad.press(9, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_MODE:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_MOVE_HOME: pad.press(PadState.GUIDE, pressed); break;
            case KeyEvent.KEYCODE_BUTTON_Z:
                if (isPrimary(event)) DeckControls.INSTANCE.setGrip(hasSwappedBackPaddles(device) ? DeckControls.R4 : DeckControls.L4, pressed);
                break;
            case KeyEvent.KEYCODE_BUTTON_C:
                if (isPrimary(event)) DeckControls.INSTANCE.setGrip(hasSwappedBackPaddles(device) ? DeckControls.L4 : DeckControls.R4, pressed);
                break;
            case KeyEvent.KEYCODE_BUTTON_L2:
                pad.leftTrigger = keyTrigger(pad.leftTrigger, pressed, event.getRepeatCount(),
                        analogTrigger(device, event.getDeviceId(), rightStickLayouts, true), keyTriggers[slot], 0);
                break;
            case KeyEvent.KEYCODE_BUTTON_R2:
                pad.rightTrigger = keyTrigger(pad.rightTrigger, pressed, event.getRepeatCount(),
                        analogTrigger(device, event.getDeviceId(), rightStickLayouts, false), keyTriggers[slot], 1);
                break;
            case KeyEvent.KEYCODE_DPAD_UP: pad.up = pressed; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: pad.right = pressed; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: pad.down = pressed; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: pad.left = pressed; break;
            default: return false;
        }
        noteDevice(device, slot);
        if (pressed && event.getRepeatCount() == 0 && !event.isCanceled()) noteChordInput(slot);
        if (pressed) notePlayerInput();
        statButtons++;
        scheduleStats();
        publish(slot);
        InputTiming.end(timing);
        return true;
    }

    public synchronized boolean onTouchpadButton(MotionEvent event) {
        InputDevice pad = event.getDevice();
        if (pad == null || (pad.getSources() & InputDevice.SOURCE_TOUCHPAD) != InputDevice.SOURCE_TOUCHPAD) return false;
        int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_BUTTON_PRESS && action != MotionEvent.ACTION_BUTTON_RELEASE) return false;
        boolean pressed = action == MotionEvent.ACTION_BUTTON_PRESS;
        int slot = pressed ? touchpadSlot(pad) : heldTouchpadSlot(pad.getId());
        if (slot < 0) return false;
        boolean capture = slot == 0 && pressed && !touchpadSelect[0];
        if (capture) beforeTouchpad.copyFrom(liveReport);
        touchpadSelect[slot] = pressed;
        touchpadDevices[slot] = pressed ? pad.getId() : NO_CONTROLLER;
        stateFor(slot).press(6, pressed || physicalSelect[slot]);
        if (pressed) {
            noteChordInput(slot);
            notePlayerInput();
        }
        publish(slot);
        if (capture) {
            touchpadMask = 0;
            for (int i = 0; i < 10; i++) if (liveReport.isDown(i) && !beforeTouchpad.isDown(i)) touchpadMask |= 1 << i;
        }
        return true;
    }

    private int heldTouchpadSlot(int deviceId) {
        for (int slot = 0; slot < SLOTS; slot++) if (touchpadSelect[slot] && touchpadDevices[slot] == deviceId) return slot;
        return -1;
    }

    public synchronized void cancelTouchpadButtons() {
        stripQueuedTouchpad(NO_CONTROLLER);
        for (int slot = 0; slot < SLOTS; slot++) {
            if (!touchpadSelect[slot]) continue;
            touchpadSelect[slot] = false;
            touchpadDevices[slot] = NO_CONTROLLER;
            stateFor(slot).press(6, physicalSelect[slot]);
            publishWithoutLead(slot);
        }
    }

    private void stripQueuedTouchpad(int deviceId) {
        java.util.Iterator<java.util.Map.Entry<Runnable, QueuedTouchpad>> it = queuedTouchpad.entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<Runnable, QueuedTouchpad> entry = it.next();
            QueuedTouchpad held = entry.getValue();
            if (deviceId != NO_CONTROLLER && held.device != deviceId) continue;
            PadState report = queuedReports.get(entry.getKey());
            if (report != null) {
                for (int i = 0; i < 10; i++) {
                    if ((held.mask & (1 << i)) != 0) report.press(i, i == 6 && held.physicalSelect);
                }
            }
            it.remove();
        }
    }

    private void publishWithoutLead(int slot) {
        releaseWithoutLead = true;
        try {
            publish(slot);
        } finally {
            releaseWithoutLead = false;
        }
    }

    static boolean sameControllerFamily(InputDevice pad, InputDevice owner) {
        if (pad.getVendorId() != owner.getVendorId() || pad.getProductId() != owner.getProductId()) return false;
        return controllerName(pad.getName()).equals(controllerName(owner.getName()));
    }

    private static String controllerName(String name) {
        if (name == null) return "";
        String trimmed = name.trim();
        return trimmed.endsWith(" Touchpad") ? trimmed.substring(0, trimmed.length() - " Touchpad".length()) : trimmed;
    }

    private int touchpadSlot(InputDevice pad) {
        boolean combined = isFromController(pad);
        int own = playerSlot(pad.getId());
        if (own >= 0) return own;
        if (combined) return waitingSlotFor(pad);
        int family = 0;
        InputDevice controller = null;
        for (int deviceId : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(deviceId);
            if (device == null || !isFromController(device) || !sameControllerFamily(pad, device)) continue;
            family++;
            controller = device;
        }
        if (family != 1) return -1;
        for (int slot = 0; slot < SLOTS; slot++) {
            for (int member : new int[] {owners[slot], partners[slot]}) {
                if (member == NO_CONTROLLER) continue;
                InputDevice owner = InputDevice.getDevice(member);
                if (owner != null && sameControllerFamily(pad, owner)) return slot;
            }
        }
        return waitingSlotFor(controller);
    }

    public synchronized void setStickDeadZone(int percent) {
        float value = Math.max(0, Math.min(25, percent)) / 100f;
        if (stickDeadZone == value) return;
        stickDeadZone = value;
        for (int slot = 0; slot < SLOTS; slot++) {
            if (retainedSticks[slot] == 0) continue;
            int owner = owners[slot], partner = partners[slot];
            if (owner != NO_CONTROLLER && (InputDevice.getDevice(owner) == null || isExcluded(owner))) leave(slot, owner);
            if (partner != NO_CONTROLLER && (InputDevice.getDevice(partner) == null || isExcluded(partner))) leave(slot, partner);
            if (retainedSticks[slot] == 0) continue;
            projectSticks(slot);
            publish(slot);
        }
    }

    private void retainStick(int slot, int side, float x, float y) {
        rawSticks[slot][side * 2] = x;
        rawSticks[slot][side * 2 + 1] = y;
        retainedSticks[slot] |= 1 << side;
    }

    private void projectSticks(int slot) {
        PadState pad = stateFor(slot);
        for (int side = 0; side < 2; side++) {
            if ((retainedSticks[slot] & (1 << side)) == 0) continue;
            float x = rawSticks[slot][side * 2];
            float y = rawSticks[slot][side * 2 + 1];
            boolean centred = inStickDeadZone(x, y, stickDeadZone);
            if (side == JoyCon.LEFT) {
                pad.leftX = centred ? 0f : x;
                pad.leftY = centred ? 0f : y;
            } else {
                pad.rightX = centred ? 0f : x;
                pad.rightY = centred ? 0f : y;
            }
        }
    }

    private void clearPlayerState(int slot) {
        stateFor(slot).clear();
        physicalSelect[slot] = false;
        touchpadSelect[slot] = false;
        touchpadDevices[slot] = NO_CONTROLLER;
        retainedSticks[slot] = 0;
        Arrays.fill(rawSticks[slot], 0f);
        for (TriggerKey key : keyTriggers[slot]) key.reset();
    }

    private void mutateState(java.util.function.Consumer<PadState> mutation) {
        float lx = state.leftX, ly = state.leftY, rx = state.rightX, ry = state.rightY;
        mutation.accept(state);
        if (state.leftX != lx || state.leftY != ly) retainedSticks[0] &= ~1;
        if (state.rightX != rx || state.rightY != ry) retainedSticks[0] &= ~2;
    }

    static boolean inStickDeadZone(float x, float y, float deadZone) {
        return x * x + y * y < deadZone * deadZone;
    }

    private static boolean hasChordStickInput(float x, float y) {
        return Math.max(Math.abs(x), Math.abs(y)) >= DEAD_ZONE;
    }

    // Reinjected motion names no pad, so the pad it leaves never sees a neutral event.
    private void releaseMotion(int id) {
        int slot = ownedSlot(id);
        InputDevice device = InputDevice.getDevice(id);
        if (slot < 0 || device == null) return;
        int side = JoyCon.side(device);
        if (side >= 0) {
            retainStick(slot, side, 0f, 0f);
            projectSticks(slot);
            publish(slot);
            return;
        }
        PadState pad = stateFor(slot);
        retainStick(slot, JoyCon.LEFT, 0f, 0f);
        retainStick(slot, JoyCon.RIGHT, 0f, 0f);
        projectSticks(slot);
        pad.leftTrigger = axisTrigger(0f, keyTriggers[slot], 0);
        pad.rightTrigger = axisTrigger(0f, keyTriggers[slot], 1);
        if (hasAxis(device, InputDevice.SOURCE_JOYSTICK, MotionEvent.AXIS_HAT_X)) pad.left = pad.right = false;
        if (hasAxis(device, InputDevice.SOURCE_JOYSTICK, MotionEvent.AXIS_HAT_Y)) pad.up = pad.down = false;
        publish(slot);
    }

    private int ownedSlot(int id) {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (owners[slot] == id || partners[slot] == id) return slot;
        }
        return -1;
    }

    synchronized float joyConCaptureDeadZone() {
        return Math.min(stickDeadZone, JoyConControls.STICK_DEADZONE);
    }

    static final class XrCapture {
        static final int LEFT_TRIGGER = 4, RIGHT_TRIGGER = 8;
        private static final int HAT_LEFT = 16, HAT_RIGHT = 32, HAT_UP = 64, HAT_DOWN = 128;
        private int held, blocked;
        private boolean stickReleased;

        boolean stickReleased() { return stickReleased; }
        private final BitSet heldKeys = new BitSet();
        private final BitSet blockedKeys = new BitSet();

        void capture() {
            blocked = held;
            stickReleased = false;
            blockedKeys.or(heldKeys);
        }

        boolean suppressKey(KeyEvent event, boolean menu) {
            int code = event.getKeyCode();
            if (event.getAction() == KeyEvent.ACTION_UP) {
                boolean captured = blockedKeys.get(code);
                heldKeys.clear(code);
                blockedKeys.clear(code);
                return menu || captured;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                heldKeys.set(code);
                if (menu || blocked(axisForKey(code))) blockedKeys.set(code);
            }
            return menu || blockedKeys.get(code);
        }

        // Some pads report the same physical control as both a key and an axis.
        private static int axisForKey(int code) {
            switch (code) {
                case KeyEvent.KEYCODE_BUTTON_L2: return LEFT_TRIGGER;
                case KeyEvent.KEYCODE_BUTTON_R2: return RIGHT_TRIGGER;
                case KeyEvent.KEYCODE_DPAD_LEFT: return HAT_LEFT;
                case KeyEvent.KEYCODE_DPAD_RIGHT: return HAT_RIGHT;
                case KeyEvent.KEYCODE_DPAD_UP: return HAT_UP;
                case KeyEvent.KEYCODE_DPAD_DOWN: return HAT_DOWN;
                default: return 0;
            }
        }

        boolean suppressAxis(int key, boolean active, boolean menu) {
            return suppress(axisForKey(key), active, menu || blockedKeys.get(key));
        }

        boolean suppressHat(int negativeKey, int positiveKey, float value, boolean menu) {
            boolean negative = suppressAxis(negativeKey, value < -.5f, menu);
            boolean positive = suppressAxis(positiveKey, value > .5f, menu);
            return negative || positive;
        }

        boolean blocked(int control) { return (blocked & control) != 0; }

        boolean suppress(int control, boolean active, boolean menu) {
            if (active) {
                held |= control;
                if (menu) {
                    blocked |= control;
                    if (control == LEFT_STICK) stickReleased = false;
                }
            } else {
                if (control == LEFT_STICK && blocked(control)) stickReleased = true;
                held &= ~control;
                blocked &= ~control;
            }
            return blocked(control);
        }

        boolean suppressStick(int stick, float x, float y, float deadZone, boolean menu) {
            return suppress(stick, (x != 0f || y != 0f) && !inStickDeadZone(x, y, deadZone), menu);
        }
    }

    public boolean onMotionEvent(MotionEvent event) {
        return onMotionEvent(event, null, false, true);
    }

    synchronized boolean onMotionEvent(MotionEvent event, XrCapture capture, boolean menu, boolean focused) {
        InputDevice device = motionDevice(event);
        if (!isControllerMotionEvent(event, device) || isExcluded(device.getId())) {
            if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD && event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                    && reinjectedDevice != NO_CONTROLLER) {
                releaseMotion(reinjectedDevice);
                reinjectedDevice = NO_CONTROLLER;
            }
            return false;
        }
        if (event.getAction() != MotionEvent.ACTION_MOVE) return false;
        float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (capture != null) {
            if (capture.suppressHat(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, hatX, menu)) hatX = 0f;
            if (capture.suppressHat(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, hatY, menu)) hatY = 0f;
        }
        boolean waiting = controllersSettling && playerSlot(device.getId()) < 0 && !pressesHat(hatX, hatY);
        boolean captured = capture != null && (menu || !focused);
        int slot = waiting || captured ? -1 : inputSlotFor(device);
        if (slot < 0 && capture == null) return waiting;
        int side = JoyCon.side(device);
        boolean rxRyStick = side < 0 && Boolean.TRUE.equals(rightStickUsesRxRy(event, device, rightStickLayouts, slot >= 0));
        float lx = event.getAxisValue(MotionEvent.AXIS_X);
        float ly = event.getAxisValue(MotionEvent.AXIS_Y);
        float rx = event.getAxisValue(rxRyStick ? MotionEvent.AXIS_RX : MotionEvent.AXIS_Z);
        float ry = event.getAxisValue(rxRyStick ? MotionEvent.AXIS_RY : MotionEvent.AXIS_RZ);
        if (side >= 0) {
            int[] axes = JoyCon.stickAxes(side, device, event.getSource());
            lx = event.getAxisValue(axes[0]);
            ly = event.getAxisValue(axes[1]);
        }
        int source = event.getSource();
        boolean wired = side < 0 && wiredXboxLayout(device, source);
        boolean hasLeft = side < 0 && (signedZTriggers(event, device, wired, rxRyStick, true)
                || hasAxis(device, source, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE));
        boolean hasRight = side < 0 && (signedZTriggers(event, device, wired, rxRyStick, false)
                || hasAxis(device, source, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS));
        float lt = hasLeft ? triggerValue(event, device, wired, rxRyStick, true) : 0f;
        float rt = hasRight ? triggerValue(event, device, wired, rxRyStick, false) : 0f;
        if (capture != null) {
            // A Joy-Con can switch from VR input to PadBridge while its stick is captured.
            float captureDeadZone = side >= 0 ? joyConCaptureDeadZone() : stickDeadZone;
            if (capture.suppressStick(LEFT_STICK, lx, ly, captureDeadZone, menu)) lx = ly = 0f;
            if (side < 0 && capture.suppressStick(RIGHT_STICK, rx, ry, stickDeadZone, menu)) rx = ry = 0f;
            if (hasLeft && capture.suppressAxis(KeyEvent.KEYCODE_BUTTON_L2, lt != 0f, menu)) lt = 0f;
            if (hasRight && capture.suppressAxis(KeyEvent.KEYCODE_BUTTON_R2, rt != 0f, menu)) rt = 0f;
            if (waiting || captured) return true;
        }
        if (slot < 0) return false;
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) {
            if (reinjectedDevice != NO_CONTROLLER && reinjectedDevice != device.getId()) releaseMotion(reinjectedDevice);
            reinjectedDevice = device.getId();
        } else if (reinjectedDevice == device.getId()) {
            reinjectedDevice = NO_CONTROLLER;
        }
        long timing = InputTiming.begin();
        PadState pad = stateFor(slot);
        noteDevice(device, slot);
        statAxes++;
        scheduleStats();
        if (side >= 0) {
            float x = lx;
            float y = ly;
            boolean chordStickInput = hasChordStickInput(x, y);
            retainStick(slot, side, x, y);
            projectSticks(slot);
            if (chordStickInput) noteChordInput(slot);
            if (Math.max(Math.abs(x), Math.abs(y)) > 0.5f) notePlayerInput();
            publish(slot);
            InputTiming.end(timing);
            return true;
        }
        retainStick(slot, JoyCon.LEFT, lx, ly);
        retainStick(slot, JoyCon.RIGHT, rx, ry);
        projectSticks(slot);
        if (hasLeft) {
            lt = axisTrigger(lt, keyTriggers[slot], 0);
            pad.leftTrigger = lt;
        }
        if (hasRight) {
            rt = axisTrigger(rt, keyTriggers[slot], 1);
            pad.rightTrigger = rt;
        }
        if (hasAxis(device, source, MotionEvent.AXIS_HAT_X)) {
            pad.right = hatX > 0.5f;
            pad.left = hatX < -0.5f;
        }
        if (hasAxis(device, source, MotionEvent.AXIS_HAT_Y)) {
            pad.up = hatY < -0.5f;
            pad.down = hatY > 0.5f;
        }
        if (hasChordStickInput(lx, ly) || hasChordStickInput(rx, ry)
                || lt > 0f || rt > 0f || pad.up || pad.right || pad.down || pad.left) noteChordInput(slot);
        if (Math.max(Math.max(Math.abs(pad.leftX), Math.abs(pad.leftY)), Math.max(Math.abs(pad.rightX), Math.abs(pad.rightY))) > 0.5f
                || lt > 0.5f || rt > 0.5f || pad.up || pad.right || pad.down || pad.left) {
            notePlayerInput();
        }
        publish(slot);
        InputTiming.end(timing);
        return true;
    }

    static final class TriggerKey {
        static final float RELEASE_FROM_PEAK = 0.05f;
        boolean held;
        boolean handoff;
        boolean axisLive;
        boolean axisMovedWhilePressed;
        float peak;
        float axis;

        static TriggerKey[][] slots(int count) {
            TriggerKey[][] keys = new TriggerKey[count][2];
            for (TriggerKey[] pair : keys) {
                pair[0] = new TriggerKey();
                pair[1] = new TriggerKey();
            }
            return keys;
        }

        void reset() {
            held = false;
            handoff = false;
            axisLive = false;
            axisMovedWhilePressed = false;
            peak = 0f;
            axis = 0f;
        }
    }

    static float keyTrigger(float current, boolean pressed, int repeatCount, boolean analog, TriggerKey[] keys, int side) {
        TriggerKey key = keys[side];
        if (repeatCount > 0) return current;
        if (!analog) {
            key.held = pressed;
            return pressed ? 1f : 0f;
        }
        if (pressed) {
            key.axisMovedWhilePressed = false;
            if (key.axisLive || current != 0f) return current;
            key.held = true;
            return 1f;
        }
        if (!key.axisMovedWhilePressed) key.axisLive = false;
        if (key.handoff) {
            key.handoff = false;
            return key.axis;
        }
        if (!key.held) return current;
        key.held = false;
        return 0f;
    }

    static float axisTrigger(float value, TriggerKey[] keys, int side) {
        TriggerKey key = keys[side];
        key.axis = value;
        if (value != 0f) {
            key.axisLive = true;
            key.axisMovedWhilePressed = true;
        }
        if (key.held) {
            if (value == 0f) return 1f;
            key.held = false;
            key.handoff = true;
            key.peak = value;
            return 1f;
        }
        if (key.handoff) {
            key.peak = Math.max(key.peak, value);
            if (value > key.peak - TriggerKey.RELEASE_FROM_PEAK) return 1f;
            key.handoff = false;
        }
        return value;
    }

    static boolean analogTrigger(InputDevice device, int deviceId, Map<Integer, Boolean> layouts, boolean left) {
        int source = InputDevice.SOURCE_JOYSTICK;
        int dedicated = left ? MotionEvent.AXIS_LTRIGGER : MotionEvent.AXIS_RTRIGGER;
        int alternate = left ? MotionEvent.AXIS_BRAKE : MotionEvent.AXIS_GAS;
        int signed = left ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RZ;
        boolean hasRxRy = hasAxis(device, source, MotionEvent.AXIS_RX)
                && hasAxis(device, source, MotionEvent.AXIS_RY);
        boolean hasZRz = hasAxis(device, source, MotionEvent.AXIS_Z)
                && hasAxis(device, source, MotionEvent.AXIS_RZ);
        boolean rxRyStick = hasRxRy && (!hasZRz || Boolean.TRUE.equals(layouts.get(deviceId)));
        return wiredXboxLayout(device, source)
                || hasAxis(device, source, dedicated, alternate)
                || (rxRyStick && hasAxis(device, source, signed));
    }

    static boolean hasAxis(InputDevice device, int source, int... axes) {
        if (device == null) return false;
        for (int axis : axes) if (device.getMotionRange(axis, source) != null) return true;
        return false;
    }

    public static Boolean rightStickUsesRxRy(MotionEvent event, InputDevice device, Map<Integer, Boolean> layouts) {
        return rightStickUsesRxRy(event, device, layouts, true);
    }

    private static Boolean rightStickUsesRxRy(MotionEvent event, InputDevice device, Map<Integer, Boolean> layouts,
                                              boolean remember) {
        int source = event.getSource();
        if (wiredXboxLayout(device, source)) return true;
        boolean hasRxRy = hasAxis(device, source, MotionEvent.AXIS_RX)
                && hasAxis(device, source, MotionEvent.AXIS_RY);
        boolean hasZRz = hasAxis(device, source, MotionEvent.AXIS_Z)
                && hasAxis(device, source, MotionEvent.AXIS_RZ);
        if (!hasRxRy) return hasZRz ? false : null;
        if (!hasZRz) return true;
        Boolean cached = layouts.get(device.getId());
        if (cached != null) return cached;
        boolean rxRyEvidence = atMinimum(device, source, event, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ)
                && nearCentre(device, source, event, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY);
        boolean zRzEvidence = atMinimum(device, source, event, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
                && nearCentre(device, source, event, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ);
        if (rxRyEvidence == zRzEvidence) return null;
        boolean useRxRy = rxRyEvidence;
        if (remember) layouts.put(device.getId(), useRxRy);
        return useRxRy;
    }

    static boolean signedZTriggers(MotionEvent event, InputDevice device, boolean wired, boolean rxRyStick, boolean left) {
        if (wired) return true;
        if (!rxRyStick) return false;
        int source = event.getSource();
        int signedAxis = left ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RZ;
        int dedicatedAxis = left ? MotionEvent.AXIS_LTRIGGER : MotionEvent.AXIS_RTRIGGER;
        int alternateAxis = left ? MotionEvent.AXIS_BRAKE : MotionEvent.AXIS_GAS;
        return hasAxis(device, source, signedAxis)
                && !hasAxis(device, source, dedicatedAxis, alternateAxis);
    }

    static float triggerValue(MotionEvent event, InputDevice device, boolean wired, boolean rxRyStick, boolean left) {
        if (signedZTriggers(event, device, wired, rxRyStick, left)) {
            int axis = left ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RZ;
            float value = event.getAxisValue(axis);
            if (!wired && device != null) {
                InputDevice.MotionRange range = device.getMotionRange(axis, event.getSource());
                if (range != null && range.getMax() > range.getMin()) {
                    return Math.max(0f, Math.min(1f,
                            (value - range.getMin()) / (range.getMax() - range.getMin())));
                }
            }
            return Math.max(0f, Math.min(1f, (value + 1f) / 2f));
        }
        int source = event.getSource();
        int axis = left ? MotionEvent.AXIS_LTRIGGER : MotionEvent.AXIS_RTRIGGER;
        int alternate = left ? MotionEvent.AXIS_BRAKE : MotionEvent.AXIS_GAS;
        if (device == null) {
            float value = event.getAxisValue(axis);
            return value != 0f ? value : event.getAxisValue(alternate);
        }
        if (hasAxis(device, source, axis)) {
            float value = event.getAxisValue(axis);
            return value != 0f ? value : event.getAxisValue(alternate);
        }
        if (hasAxis(device, source, alternate)) return event.getAxisValue(alternate);
        return 0f;
    }

    private static float restDistance(InputDevice device, int source, MotionEvent event, int xAxis, int yAxis) {
        return (restDistance(device.getMotionRange(xAxis, source), event.getAxisValue(xAxis))
                + restDistance(device.getMotionRange(yAxis, source), event.getAxisValue(yAxis))) / 2f;
    }

    private static float restDistance(InputDevice.MotionRange range, float value) {
        float span = range.getMax() - range.getMin();
        if (span <= 0f) return 1f;
        return Math.abs(value - (range.getMin() + range.getMax()) / 2f) / span;
    }

    private static boolean atMinimum(InputDevice device, int source, MotionEvent event, int xAxis, int yAxis) {
        return atMinimum(device.getMotionRange(xAxis, source), event.getAxisValue(xAxis))
                && atMinimum(device.getMotionRange(yAxis, source), event.getAxisValue(yAxis));
    }

    private static boolean atMinimum(InputDevice.MotionRange range, float value) {
        float span = range.getMax() - range.getMin();
        return value - range.getMin() <= span * 0.02f;
    }

    private static boolean nearCentre(InputDevice device, int source, MotionEvent event, int xAxis, int yAxis) {
        return restDistance(device.getMotionRange(xAxis, source), event.getAxisValue(xAxis)) <= 0.1f
                && restDistance(device.getMotionRange(yAxis, source), event.getAxisValue(yAxis)) <= 0.1f;
    }

    public interface TouchRoute {
        boolean active();

        void accept(PadState state);
    }

    public synchronized void setTouchRoute(TouchRoute route) {
        touchRoute = route;
        touchMouseActive = false;
        routedTouch.clear();
    }

    public synchronized void applyTouch(java.util.function.Consumer<PadState> mutation) {
        applyTouch(defaultTouchSource, InputRole.PRIMARY, 0, mutation);
    }

    public synchronized void applyTouch(int stickWrites, java.util.function.Consumer<PadState> mutation) {
        applyTouch(defaultTouchSource, InputRole.PRIMARY, stickWrites, mutation);
    }

    public synchronized void applyTouch(Object owner, InputRole role, java.util.function.Consumer<PadState> mutation) {
        applyTouch(owner, role, 0, mutation);
    }

    public synchronized void applyTouch(Object owner, InputRole role, int stickWrites, java.util.function.Consumer<PadState> mutation) {
        if (!builtinPad) return;
        long timing = InputTiming.begin();
        TouchSource source = touchSources.get(owner);
        if (source == null) {
            source = new TouchSource(role);
            if (inputRouter != null) source.route = inputRouter.pad(role);
            touchSources.put(owner, source);
        }
        float lx = source.raw.leftX, ly = source.raw.leftY, rx = source.raw.rightX, ry = source.raw.rightY;
        mutation.accept(source.raw);
        if (inputRouter == null && (touchRoute == null || !touchRoute.active())) {
            if ((stickWrites & LEFT_STICK) != 0 || source.raw.leftX != lx || source.raw.leftY != ly) {
                retainedSticks[0] &= ~LEFT_STICK;
                state.leftX = state.leftY = 0f;
            }
            if ((stickWrites & RIGHT_STICK) != 0 || source.raw.rightX != rx || source.raw.rightY != ry) {
                retainedSticks[0] &= ~RIGHT_STICK;
                state.rightX = state.rightY = 0f;
            }
        }
        activeControllerId = NO_CONTROLLER;
        slotControllers.set(0, NO_CONTROLLER);
        notePlayerInput();
        statOnScreen++;
        scheduleStats();
        publish();
        InputTiming.end(timing);
    }

    public synchronized void releaseTouch(Object owner) {
        TouchSource source = touchSources.remove(owner);
        if (source == null) return;
        if (source.route != null) source.route.close();
        publish();
    }

    public synchronized void applyRoutedTouch(Object owner, InputRole role, java.util.function.Consumer<PadState> mutation) {
        if (!builtinPad) return;
        TouchSource source = touchSources.get(owner);
        if (source == null) {
            source = new TouchSource(role);
            source.routed = true;
            touchSources.put(owner, source);
        }
        mutation.accept(source.raw);
        notePlayerInput();
        publish();
    }

    public synchronized void applyExternal(java.util.function.Consumer<PadState> mutation, boolean changed) {
        mutateState(mutation);
        if (changed) {
            activeControllerId = NO_CONTROLLER;
            notePlayerInput();
            statButtons++;
            scheduleStats();
        }
        publish();
    }

    public synchronized void setSystemButtons(boolean guidePressed, boolean qamPressed) {
        if (!builtinPad) return;
        if (systemGuidePressed == guidePressed && systemQamPressed == qamPressed) return;
        boolean qamStarted = qamPressed && !systemQamPressed;
        systemGuidePressed = guidePressed;
        systemQamPressed = qamPressed;
        if (qamStarted && !nativeQam()) startChord(PadState.A);
        else publish();
    }

    public synchronized void releaseAll() {
        releaseAll(inputRouter == null);
    }

    synchronized void releaseForXrMenu() {
        // XR tracks physical releases itself, so the router won't see captured key-up events.
        releaseAll(true);
    }

    private void releaseAll(boolean clearPhysical) {
        guideTapGeneration++;
        vrStickTapPressed = false;
        vrStickTapGeneration++;
        routedQamPressed = false;
        systemGuidePressed = false;
        systemQamPressed = false;
        guideTapPressed = false;
        qamTapPressed = false;
        qamChordActive = false;
        chordButtonPressed = false;
        qamChordGeneration++;
        if (inputRouter != null) inputRouter.releaseAll();
        if (inputRouter == null) for (TouchSource source : touchSources.values()) source.raw.clear();
        routedTouch.clear();
        DeckControls.INSTANCE.suspend();
        if (clearPhysical) clearPlayerState(0);
        homeGuidePressed = false;
        homeGuideSlot = -1;
        clearBackQamWrites();
        backQamPressed = false;
        if (clearPhysical) releaseBackPaddles();
        publish();
        for (int slot = 1; slot < SLOTS; slot++) {
            if (clearPhysical) clearPlayerState(slot);
            if (playerWriters[slot] == null) continue;
            publish(slot);
        }
    }

    public synchronized void onDeviceRemoved(int deviceId) {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (owners[slot] == deviceId || partners[slot] == deviceId) leave(slot, deviceId);
            if (slot == 0) stripQueuedTouchpad(deviceId);
            if (touchpadSelect[slot] && touchpadDevices[slot] == deviceId) {
                touchpadSelect[slot] = false;
                touchpadDevices[slot] = NO_CONTROLLER;
                stateFor(slot).press(6, physicalSelect[slot]);
                publishWithoutLead(slot);
            }
        }
    }

    private static boolean nativeQam() {
        return SessionState.getDeckPad() && FakeInputWriter.padHasQam();
    }

    public boolean canHoldQam() {
        return builtinPad && nativeQam();
    }

    public synchronized void setHomeGuidePressed(boolean pressed) {
        int slot = pressed ? firstPlayerSlot() : homeGuideSlot;
        if (slot > 0) {
            homeGuideSlot = pressed ? slot : -1;
            publish(slot);
            return;
        }
        if (homeGuidePressed == pressed) return;
        homeGuidePressed = pressed;
        updateHeldModifier(PadState.GUIDE, pressed);
    }

    public synchronized void cancelHomeGuide() {
        int slot = homeGuideSlot;
        if (slot > 0) {
            homeGuideSlot = -1;
            publish(slot);
        }
        if (!homeGuidePressed) return;
        clearBackQamWrites();
        homeGuidePressed = false;
        if (inputRouter == null) clearPlayerState(0);
        else {
            inputRouter.releaseAll();
            DeckControls.INSTANCE.suspend();
        }
        publish();
    }

    public synchronized void setBackQamPressed(boolean pressed) {
        if (pressed && !canHoldQam()) return;
        if (backQamPressed == pressed) return;
        backQamPressed = pressed;
        updateHeldModifier(PadState.QAM, pressed);
    }

    private void updateHeldModifier(int button, boolean pressed) {
        if (pressed && (open || start())) {
            backQamAxesBlocked = false;
            long now = android.os.SystemClock.uptimeMillis();
            long modifierAt = Math.max(now, backQamWriteAt);
            backQamDelayMs = modifierAt - now + QAM_GUIDE_LEAD_MIN_MS;
            PadState modifier = new PadState();
            modifier.copyFrom(lastBackQamReport);
            modifier.press(button, true);
            writeBackQamReport(modifier, modifierAt);
        }
        if (!pressed && !backQamPressed && !homeGuidePressed) {
            backQamAxesBlocked = hasQamAxes();
            if (!backQamWrites.isEmpty()) {
                PadState neutral = new PadState();
                neutral.copyFrom(lastWrittenReport);
                clearAxes(neutral);
                writer.writePad(neutral);
                lastWrittenReport.copyFrom(neutral);
            }
        }
        publish();
    }

    public synchronized void cancelBackQam() {
        if (!backQamPressed && backQamWrites.isEmpty()) return;
        clearBackQamWrites();
        backQamPressed = false;
        if (inputRouter == null) clearPlayerState(0);
        else {
            inputRouter.releaseAll();
            DeckControls.INSTANCE.suspend();
        }
        publish();
    }

    private void clearBackQamWrites() {
        for (Runnable pending : backQamWrites) mainHandler.removeCallbacks(pending);
        backQamWrites.clear();
        queuedReports.clear();
        queuedTouchpad.clear();
        backQamDelayMs = backQamWriteAt = 0;
        lastBackQamReport.clear();
        lastWrittenReport.clear();
        backQamAxesBlocked = false;
    }

    private void writeBackQamReport(PadState report, long at) {
        lastBackQamReport.copyFrom(report);
        if (backQamWrites.isEmpty() && at <= android.os.SystemClock.uptimeMillis()) {
            writeReport(report, false);
            return;
        }
        PadState queued = new PadState();
        queued.copyFrom(report);
        Runnable pending = new Runnable() {
            @Override public void run() {
                synchronized (PadBridge.this) {
                    if (!backQamWrites.remove(this)) return;
                    queuedReports.remove(this);
                    queuedTouchpad.remove(this);
                    writeReport(queued, true);
                    if (backQamWrites.isEmpty() && !hasButtons(lastBackQamReport)) backQamDelayMs = 0;
                }
            }
        };
        backQamWrites.add(pending);
        queuedReports.put(pending, queued);
        if (touchpadSelect[0]) queuedTouchpad.put(pending, new QueuedTouchpad(touchpadDevices[0], touchpadMask, physicalSelect[0]));
        backQamWriteAt = at;
        mainHandler.postAtTime(pending, at);
    }

    private void writePad(PadState report) {
        liveReport.copyFrom(report);
        if (backQamAxesBlocked && !hasQamAxes()) backQamAxesBlocked = false;
        long at = android.os.SystemClock.uptimeMillis();
        if (releaseWithoutLead) at = Math.max(at, backQamWriteAt);
        else if (backQamPressed || homeGuidePressed || !backQamWrites.isEmpty()) at += backQamDelayMs;
        writeBackQamReport(report, at);
    }

    private boolean hasQamAxes() {
        boolean left = (retainedSticks[0] & 1) != 0 && liveReport.leftX == state.leftX && liveReport.leftY == state.leftY
                ? hasChordStickInput(rawSticks[0][0], rawSticks[0][1]) : liveReport.leftX != 0f || liveReport.leftY != 0f;
        boolean right = (retainedSticks[0] & 2) != 0 && liveReport.rightX == state.rightX && liveReport.rightY == state.rightY
                ? hasChordStickInput(rawSticks[0][2], rawSticks[0][3]) : liveReport.rightX != 0f || liveReport.rightY != 0f;
        return left || right || liveReport.leftTrigger != 0f || liveReport.rightTrigger != 0f;
    }

    private static void clearAxes(PadState pad) {
        pad.leftX = pad.leftY = pad.rightX = pad.rightY = pad.leftTrigger = pad.rightTrigger = 0f;
    }

    private static boolean hasButtons(PadState pad) {
        for (int i = 0; i < 10; i++) if (pad.isDown(i)) return true;
        return pad.isDown(PadState.GUIDE) || pad.up || pad.right || pad.down || pad.left;
    }

    private void writeReport(PadState report, boolean queued) {
        if (!queued && !backQamAxesBlocked) {
            lastWrittenReport.copyFrom(report);
            writer.writePad(report);
            return;
        }
        PadState live = new PadState();
        live.copyFrom(report);
        if (queued) {
            live.leftX = liveReport.leftX; live.leftY = liveReport.leftY;
            live.rightX = liveReport.rightX; live.rightY = liveReport.rightY;
            live.leftTrigger = liveReport.leftTrigger; live.rightTrigger = liveReport.rightTrigger;
        }
        boolean held = (backQamPressed && report.isDown(PadState.QAM)) || (homeGuidePressed && report.isDown(PadState.GUIDE));
        if ((queued && !held) || backQamAxesBlocked) clearAxes(live);
        lastWrittenReport.copyFrom(live);
        writer.writePad(live);
    }

    public synchronized void triggerQam() {
        if (!builtinPad) return;
        if (!nativeQam()) {
            startChord(PadState.A);
            return;
        }
        if (qamTapPressed) return;
        qamTapPressed = true;
        int generation = qamChordGeneration;
        publish();
        chordHandler.postDelayed(() -> releaseQamTap(generation), QAM_A_HOLD_MS);
    }

    public synchronized void triggerSteamMenu() {
        if (!builtinPad || guideTapPressed) return;
        guideTapPressed = true;
        int generation = ++guideTapGeneration;
        publish();
        chordHandler.postDelayed(() -> {
            synchronized (PadBridge.this) {
                if (generation != guideTapGeneration) return;
                guideTapPressed = false;
                publish();
            }
        }, 90);
    }

    public synchronized void triggerVrStickSwitch() {
        if (!builtinPad || vrStickTapPressed) return;
        vrStickTapPressed = true;
        int generation = ++vrStickTapGeneration;
        publish();
        chordHandler.postDelayed(() -> {
            synchronized (PadBridge.this) {
                if (generation != vrStickTapGeneration) return;
                vrStickTapPressed = false;
                publish();
            }
        }, 120);
    }

    private synchronized void releaseQamTap(int generation) {
        if (generation != qamChordGeneration || !qamTapPressed) return;
        qamTapPressed = false;
        publish();
    }

    public synchronized void triggerSteamKeyboard() {
        if (!builtinPad) return;
        startChord(PadState.X);
    }

    private void startChord(int button) {
        if (qamChordActive) return;
        qamChordActive = true;
        chordButton = button;
        int generation = ++qamChordGeneration;
        publish();
        chordHandler.postDelayed(() -> pressChordButton(generation), qamGuideLeadMs());
    }

    static long qamGuideLeadMs() {
        long frame = com.droiddeck.launcher.wayland.WaylandCompositor.recentFrameIntervalMs();
        if (frame <= 0) return QAM_GUIDE_LEAD_MIN_MS;
        return Math.max(QAM_GUIDE_LEAD_MIN_MS, Math.min(QAM_GUIDE_LEAD_MAX_MS, frame * QAM_GUIDE_LEAD_FRAMES));
    }

    private synchronized void pressChordButton(int generation) {
        if (generation != qamChordGeneration || !qamChordActive) return;
        chordButtonPressed = true;
        publish();
        chordHandler.postDelayed(() -> releaseChordButton(generation), QAM_A_HOLD_MS);
    }

    private synchronized void releaseChordButton(int generation) {
        if (generation != qamChordGeneration || !qamChordActive) return;
        chordButtonPressed = false;
        publish();
        chordHandler.postDelayed(() -> releaseQamGuide(generation), QAM_GUIDE_TAIL_MS);
    }

    private synchronized void releaseQamGuide(int generation) {
        if (generation != qamChordGeneration || !qamChordActive) return;
        qamChordActive = false;
        publish();
    }

    private int slotFor(InputDevice device) {
        int id = device.getId();
        if (owners[0] == id || partners[0] == id) return 0;
        for (int slot = 1; slot < SLOTS; slot++) {
            if (owners[slot] == id || partners[slot] == id) return slot;
        }
        for (int slot = 0; slot < SLOTS; slot++) {
            if (partners[slot] != NO_CONTROLLER && InputDevice.getDevice(partners[slot]) == null) leave(slot, partners[slot]);
            if (owners[slot] != NO_CONTROLLER && InputDevice.getDevice(owners[slot]) == null) leave(slot, owners[slot]);
        }
        int side = JoyCon.side(device);
        for (int slot = firstPlayerSlot(); side >= 0 && slot < SLOTS; slot++) {
            if (owners[slot] == NO_CONTROLLER || partners[slot] != NO_CONTROLLER) continue;
            InputDevice owner = InputDevice.getDevice(owners[slot]);
            if (JoyCon.side(owner) != 1 - side) continue;
            partners[slot] = id;
            if (slot == 0) primaryDevice = "";
            slotJoyCons.set(slot * 2 + side, id);
            slotJoyCons.set(slot * 2 + 1 - side, owner.getId());
            if (slot == firstPlayerSlot()) releaseBackPaddles();
            if (slot == 0) clearBackQamWrites();
            clearPlayerState(slot);
            if (slot == 0) publish();
            Log.i(TAG, "\"" + device.getName() + "\" (id " + id + ") joins \"" + owner.getName() + "\" as player " + (slot + 1));
            return slot;
        }
        for (int slot = firstPlayerSlot(); slot < SLOTS; slot++) {
            if (owners[slot] != NO_CONTROLLER) continue;
            owners[slot] = id;
            if (slot == 0) primaryDevice = PhysicalInputKey.Companion.identity(device);
            Log.i(TAG, "\"" + device.getName() + "\" (id " + id + ") is player " + (slot + 1));
            return slot;
        }
        return -1;
    }

    private PadState stateFor(int slot) {
        return slot == 0 ? state : playerStates[slot];
    }

    private static boolean hasSwappedBackPaddles(InputDevice device) {
        int vendor = device.getVendorId();
        int product = device.getProductId();
        if ("Retroid Pocket Nova".equalsIgnoreCase(Build.MODEL)) {
            return vendor == 0x2022 && (product == 0x3001 || product == 0x3002);
        }
        if ("Odin3".equalsIgnoreCase(Build.MODEL)) {
            return vendor == 0x2020 && (product == 0x0111 || product == 0x0112);
        }
        return false;
    }

    private boolean isPrimary(KeyEvent event) {
        int id = event.getDeviceId();
        int first = firstPlayerSlot();
        return owners[first] == id || partners[first] == id;
    }

    private void releaseBackPaddles() {
        DeckControls.INSTANCE.setGrip(DeckControls.L4, false);
        DeckControls.INSTANCE.setGrip(DeckControls.R4, false);
    }

    private void leave(int slot, int id) {
        if (slot == 0) clearBackQamWrites();
        if (partners[slot] == NO_CONTROLLER) {
            free(slot);
            return;
        }
        Log.i(TAG, "player " + (slot + 1) + " Joy-Con (id " + id + ") left");
        if (owners[slot] == id) owners[slot] = partners[slot];
        partners[slot] = NO_CONTROLLER;
        clearJoyCons(slot);
        if (slotControllers.get(slot) == id) slotControllers.set(slot, owners[slot]);
        if (activeControllerId == id) activeControllerId = owners[slot];
        if (slot == firstPlayerSlot()) releaseBackPaddles();
        clearPlayerState(slot);
        publish(slot);
    }

    private static void clearJoyCons(int slot) {
        slotJoyCons.set(slot * 2, NO_CONTROLLER);
        slotJoyCons.set(slot * 2 + 1, NO_CONTROLLER);
    }

    private void free(int slot) {
        if (physicalRoutes[slot] != null) physicalRoutes[slot].release();
        Log.i(TAG, "player " + (slot + 1) + " (id " + owners[slot] + ") left");
        if (activeControllerId == owners[slot] || activeControllerId == partners[slot]) {
            activeControllerId = NO_CONTROLLER;
        }
        owners[slot] = NO_CONTROLLER;
        if (slot == 0) primaryDevice = "";
        partners[slot] = NO_CONTROLLER;
        clearJoyCons(slot);
        slotControllers.set(slot, NO_CONTROLLER);
        if (slot == homeGuideSlot) homeGuideSlot = -1;
        if (slot == firstPlayerSlot()) releaseBackPaddles();
        if (slot == 0) {
            clearPlayerState(0);
            publish();
            if (!builtinPad && open) {
                writer.release();
                open = false;
            }
            return;
        }
        clearPlayerState(slot);
        if (playerWriters[slot] != null) {
            playerWriters[slot].destroy();
            playerWriters[slot] = null;
        }
    }

    private void noteDevice(InputDevice device, int slot) {
        activeControllerId = device.getId();
        slotControllers.set(slot, device.getId());
        if (device.getId() == lastDeviceId) return;
        lastDeviceId = device.getId();
        statDevice = device.getName();
        if (seenDevices.add(device.getId())) {
            Log.i(TAG, String.format(java.util.Locale.ROOT, "first input from \"%s\" (%04x:%04x, id %d, sources 0x%x); slot %d, ring %s, deck pad %b",
                    device.getName(), device.getVendorId(), device.getProductId(), device.getId(), device.getSources(),
                    slot, open ? "open" : "not open yet", SessionState.getDeckPad()));
        }
    }

    private void scheduleStats() {
        if (statsScheduled) return;
        statsScheduled = true;
        mainHandler.postDelayed(this::logStats, STATS_WINDOW_MS);
    }

    private synchronized void logStats() {
        statsScheduled = false;
        Log.i(TAG, "[input] last 10 s: pad " + statButtons + " buttons, " + statAxes + " axis events"
                + (statDevice != null ? " (\"" + statDevice + "\")" : "")
                + ", on-screen " + statOnScreen
                + (statDropped > 0 ? ", " + statDropped + " NOT delivered (ring closed)" : "")
                + "; ring " + (open ? "open" : "closed") + ", deck pad " + SessionState.getDeckPad());
        statButtons = statAxes = statOnScreen = statDropped = 0;
    }

    private void publish(int slot) {
        if (slot == 0) {
            publish();
            return;
        }
        PadState output = physicalRoutes[slot] == null ? playerStates[slot] : physicalRoutes[slot].route(playerStates[slot]);
        FakeInputWriter player = playerWriters[slot];
        if (player == null) {
            player = new FakeInputWriter(fakeInputDir.getAbsolutePath(), slot);
            if (!player.open()) {
                statDropped++;
                return;
            }
            playerWriters[slot] = player;
        }
        if (slot == homeGuideSlot) {
            homeGuideReport.copyFrom(output);
            homeGuideReport.press(PadState.GUIDE, true);
            output = homeGuideReport;
        }
        player.writePad(output);
    }

    private void publish() {
        if (!builtinPad && !open && owners[0] == NO_CONTROLLER && partners[0] == NO_CONTROLLER) return;
        PadState output = physicalRoutes[0] == null ? state : physicalRoutes[0].route(state);
        boolean mouseRoute = (!touchSources.isEmpty() || touchMouseActive) && touchRoute != null && touchRoute.active();
        touchMouseActive = mouseRoute && !touchSources.isEmpty();
        if (mouseRoute) routedTouch.clear();
        if (!touchSources.isEmpty()) {
            combinedState.copyFrom(output);
            for (TouchSource source : touchSources.values()) {
                PadState touch = source.route == null ? source.raw : source.route.route(source.raw);
                if (mouseRoute) {
                    routedTouch.merge(touch);
                    source.passthrough.clear();
                    for (int button : ROUTED_PASS_THROUGH) source.passthrough.press(button, touch.isDown(button));
                    combinedState.merge(source.passthrough);
                } else combinedState.merge(touch);
            }
            output = combinedState;
        }
        if (mouseRoute) touchRoute.accept(routedTouch);
        boolean guide = systemGuidePressed || qamChordActive || guideTapPressed || homeGuidePressed;
        boolean routedQam = output.isDown(PadState.QAM);
        boolean routedQamStarted = routedQam && !routedQamPressed;
        routedQamPressed = routedQam;
        if (routedQamStarted && !nativeQam() && !qamChordActive) {
            startChord(PadState.A);
            return;
        }
        boolean qam = nativeQam() && (systemQamPressed || qamTapPressed || backQamPressed);
        if (!open && !start()) {
            statDropped++;
            return;
        }
        if (!guide && !qam && !vrStickTapPressed && (!routedQam || nativeQam())) {
            writePad(output);
            return;
        }
        effectiveState.copyFrom(output);
        if (!nativeQam()) effectiveState.press(PadState.QAM, false);
        if (guide) effectiveState.press(PadState.GUIDE, true);
        if (qam) effectiveState.press(PadState.QAM, true);
        if (chordButtonPressed) effectiveState.press(chordButton, true);
        if (vrStickTapPressed) {
            effectiveState.press(PadState.L3, true);
            effectiveState.press(PadState.R3, true);
        }
        writePad(effectiveState);
    }

    public static boolean wiredXboxLayout(MotionEvent event) {
        return wiredXboxLayout(event.getDevice(), event.getSource());
    }

    static boolean wiredXboxLayout(InputDevice device, int source) {
        return device != null
                && ((device.getVendorId() == 0x20d6 && device.getProductId() == 0x2063)
                || (device.getVendorId() == 0x0e6f && device.getProductId() == 0x02f0))
                && device.getMotionRange(MotionEvent.AXIS_RX, source) != null
                && device.getMotionRange(MotionEvent.AXIS_RY, source) != null
                && device.getMotionRange(MotionEvent.AXIS_Z, source) != null
                && device.getMotionRange(MotionEvent.AXIS_RZ, source) != null;
    }

}

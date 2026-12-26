package com.droiddeck.launcher.wayland;

import android.view.Surface;

public final class WaylandCompositor {
    static {
        System.loadLibrary("droiddeckwayland");
    }

    private WaylandCompositor() {}

    public static native boolean frameWorkerProbeEnabled();
    public static native boolean frameWorkerProbeGrant(int owner, int pid, long expires, String path, long dev, long ino, long startTicks);
    public static native void frameWorkerProbeRevoke(int owner, int pid);

    private static volatile Runnable firstFrameListener;

    public static void setFirstFrameListener(Runnable r) { firstFrameListener = r; }

    public static synchronized void clearFirstFrameListener(Runnable r) {
        if (firstFrameListener == r) firstFrameListener = null;
    }

    @SuppressWarnings("unused")
    static void onFirstFramePresented() {
        Runnable r = firstFrameListener;
        if (r != null) r.run();
    }

    public interface GameListener {
        void onGameSurface(String window, String gpuName);
        default void onCurrentGameSurface(String window, String gpuName) { onGameSurface(window, gpuName); }
        void onGameFrame();
        default void onCompositorFrame() {}
        default void onGameProgram(int pid, String program) {}
    }

    private static volatile GameListener gameListener;

    private static String gameWindow;
    private static String gameGpuName;

    // The compositor reports a surface only when it changes, so a late listener gets the current one.
    public static synchronized void setGameListener(GameListener l) {
        gameListener = l;
        if (l != null) l.onCurrentGameSurface(gameWindow, gameGpuName);
    }

    public static synchronized void clearGameListener(GameListener l) {
        if (gameListener == l) gameListener = null;
    }

    @SuppressWarnings("unused")
    static synchronized void onGameSurface(String window, String gpuName) {
        gameWindow = window;
        gameGpuName = gpuName;
        GameListener l = gameListener;
        if (l != null) l.onGameSurface(window, gpuName);
    }

    private static volatile long lastFrameNanos;
    private static volatile long frameIntervalNanos;
    private static volatile long gameFrames;

    public static long gameFrameCount() { return gameFrames; }

    public static long recentFrameIntervalMs() {
        long last = lastFrameNanos;
        if (last == 0) return -1;
        return Math.max(frameIntervalNanos, System.nanoTime() - last) / 1_000_000;
    }

    @SuppressWarnings("unused")
    static void onGameFrame() {
        long now = System.nanoTime();
        long previous = lastFrameNanos;
        lastFrameNanos = now;
        gameFrames++;
        if (previous != 0) {
            long interval = now - previous;
            long smoothed = frameIntervalNanos;
            frameIntervalNanos = smoothed == 0 ? interval : (smoothed * 3 + interval) / 4;
        }
        GameListener l = gameListener;
        if (l != null) l.onGameFrame();
    }

    @SuppressWarnings("unused")
    static void onCompositorFrame() {
        GameListener l = gameListener;
        if (l != null) l.onCompositorFrame();
    }

    @SuppressWarnings("unused")
    static void onGameProgram(int pid, String program) {
        GameListener l = gameListener;
        if (l != null) l.onGameProgram(pid, program != null ? program : "");
    }

    public interface PointerLockListener {
        void onPointerLock(boolean locked, int x, int y);
    }

    private static volatile PointerLockListener pointerLockListener;

    public static void setPointerLockListener(PointerLockListener l) { pointerLockListener = l; }

    public static void clearPointerLockListener(PointerLockListener l) {
        if (pointerLockListener == l) pointerLockListener = null;
    }

    @SuppressWarnings("unused")
    static void onPointerLock(boolean locked, int x, int y) {
        PointerLockListener l = pointerLockListener;
        if (l != null) l.onPointerLock(locked, x, y);
    }

    public interface OverlayPlanesListener {
        void onOverlayPlanes(int planes);
    }

    private static volatile OverlayPlanesListener overlayPlanesListener;
    private static volatile int overlayPlanes = -1;

    public static synchronized void setOverlayPlanesListener(OverlayPlanesListener l) {
        overlayPlanesListener = l;
        if (l != null) l.onOverlayPlanes(overlayPlanes);
    }

    public static synchronized void clearOverlayPlanesListener(OverlayPlanesListener l) {
        if (overlayPlanesListener == l) overlayPlanesListener = null;
    }

    @SuppressWarnings("unused")
    static synchronized void onOverlayPlanes(int planes) {
        overlayPlanes = planes;
        OverlayPlanesListener l = overlayPlanesListener;
        if (l != null) l.onOverlayPlanes(planes);
    }

    public interface RefreshTargetListener {
        void onRefreshTargetChanged(boolean changed);
    }

    private static final com.droiddeck.launcher.session.GuestRefreshTarget guestRefreshTarget =
            new com.droiddeck.launcher.session.GuestRefreshTarget();
    private static RefreshTargetListener refreshTargetListener;

    public static synchronized void setRefreshTargetListener(RefreshTargetListener l) {
        refreshTargetListener = l;
        if (l != null) {
            boolean flushed = guestRefreshTarget.flushPendingWithdrawal();
            boolean hasTarget = guestRefreshTarget.getRefresh() != 0 || guestRefreshTarget.getFrameRate() != 0;
            if (flushed || hasTarget || guestRefreshTarget.pendingWithdrawalDelayMs() != null) {
                l.onRefreshTargetChanged(flushed || hasTarget);
            }
        }
    }

    public static com.droiddeck.launcher.session.GuestRefreshTarget.Snapshot refreshTargetSnapshot() {
        return guestRefreshTarget.snapshot();
    }

    public static int refreshTargetFrameRate() {
        return guestRefreshTarget.getFrameRate();
    }

    public static void notePanelRefreshTarget(boolean cadenceActive, int selectedHz, int baseHz) {
        guestRefreshTarget.notePanelTarget(cadenceActive, selectedHz, baseHz);
    }

    public static boolean flushPendingRefreshWithdrawal() {
        return guestRefreshTarget.flushPendingWithdrawal();
    }

    public static Long pendingRefreshWithdrawalDelayMs() {
        return guestRefreshTarget.pendingWithdrawalDelayMs();
    }

    public static synchronized void clearRefreshTargetListener(RefreshTargetListener l) {
        if (refreshTargetListener == l) refreshTargetListener = null;
    }

    public interface ContentRateListener {
        void onContentRate(int fps);
    }

    private static volatile ContentRateListener contentRateListener;

    public static void setContentRateListener(ContentRateListener l) {
        contentRateListener = l;
    }

    public static void clearContentRateListener(ContentRateListener l) {
        if (contentRateListener == l) contentRateListener = null;
    }

    @SuppressWarnings("unused")
    static void onContentRate(int fps) {
        ContentRateListener l = contentRateListener;
        if (l != null) l.onContentRate(fps);
    }

    @SuppressWarnings("unused")
    static synchronized void onRefreshTarget(int refresh, int frameRate, int ownerId) {
        boolean hadPending = guestRefreshTarget.pendingWithdrawalDelayMs() != null;
        boolean changed = guestRefreshTarget.update(refresh, frameRate, ownerId);
        RefreshTargetListener l = refreshTargetListener;
        if (l != null && (changed || hadPending || guestRefreshTarget.pendingWithdrawalDelayMs() != null)) {
            l.onRefreshTargetChanged(changed);
        }
    }

    public interface ClipboardListener {
        void onGuestClipboardText(String text);
    }

    private static volatile ClipboardListener clipboardListener;

    public static void setClipboardListener(ClipboardListener l) { clipboardListener = l; }

    public static boolean isClipboardListener(ClipboardListener l) { return clipboardListener == l; }

    public static void clearClipboardListener(ClipboardListener l) {
        if (clipboardListener == l) clipboardListener = null;
    }

    @SuppressWarnings("unused")
    static void onClipboardText(byte[] utf8) {
        ClipboardListener l = clipboardListener;
        if (l != null && utf8 != null) l.onGuestClipboardText(new String(utf8, java.nio.charset.StandardCharsets.UTF_8));
    }

    public interface TextInputListener {
        void onTextInput(boolean enabled, String program, int x, int y, int w, int h);
    }

    private static volatile TextInputListener textInputListener;

    public static void setTextInputListener(TextInputListener l) { textInputListener = l; }

    @SuppressWarnings("unused")
    static void onTextInput(boolean enabled, String program, int x, int y, int w, int h) {
        TextInputListener l = textInputListener;
        if (l != null) l.onTextInput(enabled, program, x, y, w, h);
    }

    public interface TextInputFallbackListener {
        boolean onTextInputFallback(String text, int token);
    }

    private static volatile TextInputFallbackListener textInputFallbackListener;

    public static void setTextInputFallbackListener(TextInputFallbackListener l) { textInputFallbackListener = l; }

    public static boolean isTextInputFallbackListener(TextInputFallbackListener l) { return textInputFallbackListener == l; }

    public static void clearTextInputFallbackListener(TextInputFallbackListener l) {
        if (textInputFallbackListener == l) textInputFallbackListener = null;
    }

    @SuppressWarnings("unused")
    static boolean onTextInputFallback(byte[] utf8, int token) {
        TextInputFallbackListener l = textInputFallbackListener;
        if (l == null || utf8 == null) return false;
        return l.onTextInputFallback(new String(utf8, java.nio.charset.StandardCharsets.UTF_8), token);
    }

    private static byte[] utf8(String s) {
        return s == null ? new byte[0] : s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public static void setClipboardText(String text) { nativeSetClipboardText(utf8(text)); }

    public static void textInputCommit(String text) { if (text != null && !text.isEmpty()) nativeTextInputCommit(utf8(text)); }

    public static void textInputCommitAndSubmit(String text) {
        if (text != null && !text.isEmpty()) nativeTextInputCommitAndSubmit(utf8(text));
    }

    public static void textInputPreedit(String text, int cursor) { nativeTextInputPreedit(utf8(text), cursor, cursor); }

    public static void textInputDelete(int before, int after) { nativeTextInputDelete(before, after); }

    public static final int TEXT_NOT_DELIVERED = 0;
    public static final int TEXT_DELIVERED = 1;
    public static final int TEXT_UNRESOLVED = 2;

    public static void completeTextInputFallback(int token, int result) {
        nativeCompleteTextInputFallback(token, result);
    }

    private static native void nativeSetClipboardText(byte[] utf8);
    private static native void nativeTextInputCommit(byte[] utf8);
    private static native void nativeTextInputCommitAndSubmit(byte[] utf8);
    private static native void nativeTextInputPreedit(byte[] utf8, int cursorBegin, int cursorEnd);
    private static native void nativeTextInputDelete(int before, int after);
    private static native void nativeCompleteTextInputFallback(int token, int result);

    public static native void nativeStart(String xdgRuntimeDir);

    /** Nanoseconds of the compositor's own GPU work while timing is on, or -1 when it is not timed. */
    public static native long nativeGpuBusyNs();
    public static native void nativeSetGpuTiming(boolean on);

    public static native void nativeStartWithSurface(Surface surface, String xdgRuntimeDir,
                                                     String driverPath, String libraryName,
                                                     String nativeLibDir, boolean allowDriverFallback);

    public static native void nativeSetSurface(Surface surface);
    public static native void nativeDisplayRotated();
    public static native boolean nativeWaitSurface(int timeoutMs);

    public static native void nativeSendPointer(int action, int x, int y);

    public static native void nativeSendTouch(int action, int pointerId, int x, int y);

    public static native void nativeSendPen(int flags, int x, int y);

    public static native int nativeCursorSnapshot(int[] out);

    public static native int nativeCursorSerial();

    public static native void nativeSetCursorComposite(boolean on);

    public static final int CURSOR_BUF_INTS = 6 + 256 * 256;

    public static native void nativeSendKey(int evdev, int state);

    // Ordered delivery: key events share the host queue with text commits so keys cannot overtake pending text.
    public static native void nativeSendKeyOrdered(int evdev, int state);
    public static native void nativeSelectGameField(boolean copy);

    public static native boolean nativeFocusTakesTouch();

    public static native boolean nativeCursorInputPos(int[] out);

    public static native void nativeVsync(long frameTimeNanos);

    static native boolean nativeStartVsync();
    static native void nativeStopVsync();

    public static native void nativeFrameTimeline(long presentNanos, long deadlineNanos, long periodNanos);

    public static native void nativeSetClockControl(String path);

    public static native int nativeCompositorTid();

    private static native String nativeCompositorFault();

    private static native String nativeDisplayDriver();

    private static native boolean nativeDisplayDeviceUnusable();

    public static boolean displayDeviceUnusable() {
        try {
            return nativeDisplayDeviceUnusable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Why the compositor cannot present, or "" while it can (or before the library is loaded). */
    public static String compositorFault() {
        try {
            return nativeCompositorFault();
        } catch (Throwable t) {
            return "";
        }
    }

    /** The driver that answered for the display, as it reports itself; "" when not known yet. */
    public static String displayDriver() {
        try {
            return nativeDisplayDriver();
        } catch (Throwable t) {
            return "";
        }
    }

    public static native void nativeSetHideShell(boolean hide);

    public static native void nativeSetOutputRefreshRate(float hz);

    public static native void nativeSetPanelRates(int[] rates);

    public static native void nativeSetZeroCopy(boolean on);

    public static native void nativeSetMirrorCapture(boolean on);

    public static native void nativeSetDisplayBufferDriver(boolean on);

    public static native int nativeZeroCopyFrames();

    public static native int nativeZeroCopyLastFrameAgeMs();

    public static native void nativeSetUbwc(boolean on);

    public static native void nativeSetNoRenderNode(boolean on);

    public static native void nativeSetLayerFrameRate(float hz);

    private static volatile java.io.File sessionLogFile;

    public static void setSessionLogFile(java.io.File file) {
        sessionLogFile = file;
        nativeSetLogFile(file.getPath());
    }

    private static native void nativeSetLogFile(String path);

    public static java.io.File currentLogFile() {
        return sessionLogFile;
    }

    public static native void nativeLogDisplay(String message);

    public static native void nativeLogPerf(String message);

    public static native void nativeSetOutputSize(int width, int height);

    public static native boolean nativeGamePictureRect(float[] out);

    public static native boolean nativeOutputSize(int[] out);

    public static native void nativeResizeOutput(int width, int height);

    public static native void nativeResetFirstFrame();


    public static final int HDR_MODE_OFF = 0, HDR_MODE_ON = 1, HDR_MODE_FORCE = 2, HDR_MODE_TONEMAP = 3;

    public static native void nativeSetHdrRequest(int mode, String source, boolean dxvkHdr, boolean zeroCopyForced);

    public static native void nativeSetHdrDisplay(int displayId, String name, String formats, boolean hdr10,
                                                  float maxLuminance, float maxAverageLuminance, float minLuminance,
                                                  boolean hdrSdrRatioAvailable, float hdrSdrRatio, int apiLevel);

    public static native void nativeHdrSdrRatioSample(float ratio, boolean listener);

    public static native int nativeHdrLastFrameAgeMs();

    public static native int nativeHdrGateState();

    public static native void nativeHdrSessionEnd();

    public static native boolean nativeHdrOnScreen();

    public static native void nativeLogColor(String message);

    public static native void nativeLog(String area, String message);

    public static native void nativeSetHdrSdrWhite(float nits);

    public static native void nativeSetHdrOutput(boolean on);

    public static native boolean nativeHdrOutput();

    public static native boolean nativeHdrToneMappedOnScreen();

    public static native int nativeHdrState();

    public static native void nativeHdrEnvSample(int thermalStatus, float thermalHeadroom, int brightness,
                                                 int brightnessMode);

    public static native void nativeSetHdrHighestRatio(float ratio);

    public static native float nativeHdrScreenHeadroom();

    public static native String nativeHdrScreenHeadroomWhy();

    public static native void nativeHdrNoteHeadroomRequest(float ratio);

    public static native void nativeSetScaleMode(int fullscreenMode, int screenAlignment);
    public static native void nativeSetZoom(float zoom);


    public static native void nativeSetUpscaler(int mode);

    public static native void nativeSetUpscaleSharpness(int sharpness);

    public static native void nativeSetUpscaleFrameGenOrder(int order);

    public static native void nativeSetCas(boolean enabled, int sharpness);

    public static native void nativeSetHdr(boolean enabled);

    public static native void nativeSetDeband(boolean enabled, int strength);

    public static native void nativeSetScreenEffects(float brightness, float contrast, float gamma, float saturation,
                                                     int aaMode, boolean toon, int crtMode, boolean crtCurvature, boolean ntsc);

    public static native void nativeSetLookName(String name);

    public static native void nativeSetCardboard(boolean enabled, int source, float ipdM, float screenDistM,
                                                 float screenWidthM, float k1, float k2, float fovDeg,
                                                 float lensInset, float chroma, boolean mono, float displayHz);

    public static native void nativeSetCardboardPose(float[] rotation, boolean live);
    public static native void nativeSetCardboardSpatialPose(float[] rotation, float[] position, boolean live);
    public static native boolean nativeSetSpatialFile(String path);
    public static native void nativePublishSpatial(java.nio.ByteBuffer snapshot);

    public static native void nativeSetCardboardPoseFile(String path);

    public static native void nativeSetFpsLimit(int fps);

    /** The rate of this window's screen ticks, or 0 when the game is shown on another screen. */
    public static native void nativeSetTickRate(float hz);

    public static native void nativeSetBlackFrameInsertion(boolean on);

    public static native void nativeSetPictureHold(boolean on);

    public static native void nativeSetRenderOnCommit(boolean on);

    public static native void nativeSetGpuTurbo(boolean on);

    public static native int nativeRaisePriority(int tid, int nice);

    public static native void nativeSendSceneInput(int type, int a, int b);

    public static final int SCENE_BUTTON = 3, SCENE_WHEEL = 4, SCENE_POINTER_DELTA = 6, SCENE_AXIS = 11, SCENE_AXIS_FINGER = 12,
        SCENE_POINTER_SCALED = 18;
    public static final int WHEEL_STEP_UNITS = 120, POINTER_DELTA_SCALE = 256;

    public static final int FG_ENGINE_LSFG = 0, FG_ENGINE_DDFG = 1, FG_ENGINE_ZEROFG = 2;

    public static native void nativeSetFrameGenEngine(int kind);

    public static native void nativeSetFrameGenArmed(boolean armed, int multiplier, int targetFps);

    public static native void nativeSetFrameGenPacer(boolean on);

    public static native void nativeSetLsfgCachePath(String path);

    public static native void nativeSetLsfgNpu(boolean on, String dspDir, String paramsDir);

    public static native void nativeSetLsfgNpuHudHold(boolean on);

    public static native void nativeSetFrameGenTuning(float flowScale, float refreshHz);

    public static native void nativeSetDdFgTuning(int model, int perfPreset);
    public static native void nativeSetLsfgModel(int model);

    public static native int nativeFrameGenProblem();
    public static native String nativeFrameGenCapsReason();

    public static native boolean nativeFrameGenActive();
    public static native float[] nativeFrameGenStats();

    public static native long nativeHudFrameTimes(float[] out);

    public static native void nativeStreamMode(boolean on);

    public static native void nativeStreamFrame(android.hardware.HardwareBuffer buffer);

    public static native int nativeStreamFrames();

    public static void sendPointerDelta(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        nativeSendSceneInput(SCENE_POINTER_DELTA, dx * POINTER_DELTA_SCALE, dy * POINTER_DELTA_SCALE);
    }

    private static float pendingDeltaX, pendingDeltaY;

    public static void sendPointerDelta(float dx, float dy) {
        pendingDeltaX += dx * POINTER_DELTA_SCALE;
        pendingDeltaY += dy * POINTER_DELTA_SCALE;
        int x = (int) Math.floor(pendingDeltaX);
        int y = (int) Math.floor(pendingDeltaY);
        if (x == 0 && y == 0) return;
        pendingDeltaX -= x;
        pendingDeltaY -= y;
        nativeSendSceneInput(SCENE_POINTER_DELTA, x, y);
    }
}

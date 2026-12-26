package com.droiddeck.launcher.audio;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import com.droiddeck.launcher.core.CappedLogWriter;
import com.droiddeck.launcher.core.FileUtils;
import com.droiddeck.launcher.core.SessionPart;
import com.droiddeck.launcher.core.HostProcess;
import com.droiddeck.launcher.core.TarZst;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

public class PulseAudioComponent extends SessionPart {
    private static final String TAG = "PulseAudio";
    public static final String SOCKET_NAME = "PS0";
    private static final String MIC_SOURCE = "DirectAudioMic";
    private static final String BUNDLE_STAMP = "2026-10-08-pa13-directaudio-native";



    private final File workingDir;
    private final File deviceControls;
    private File logFile;
    private CappedLogWriter log;
    private final String micFifoPath;
    private final HostLifecycle host = new HostLifecycle(Process::killProcess);

    static final class HostLifecycle {
        static final int MAX_STARTUP_CRASH_RESTARTS = 4;
        private static final long[] STARTUP_RESTART_DELAYS_MS = {250L, 1000L, 2000L, 4000L};

        volatile int pid = -1;
        private long generation;
        private long launches;
        private boolean preferStandardPerformanceMode;
        private boolean sinkReady;
        private int startupCrashRestarts;
        private final IntConsumer terminate;
        final ReentrantReadWriteLock commands = new ReentrantReadWriteLock();

        HostLifecycle(IntConsumer terminate) {
            this.terminate = terminate;
        }

        synchronized long begin() {
            stop();
            preferStandardPerformanceMode = false;
            sinkReady = false;
            startupCrashRestarts = 0;
            return generation;
        }

        synchronized void stop() {
            generation++;
            if (pid > 1) terminate.accept(pid);
            pid = -1;
            sinkReady = false;
        }

        boolean launch(long expected, IntSupplier launch) {
            commands.writeLock().lock();
            try {
                synchronized (this) {
                    if (expected != generation) return false;
                    launches++;
                    sinkReady = false;
                    pid = launch.getAsInt();
                    return true;
                }
            } finally {
                commands.writeLock().unlock();
            }
        }

        <T> T command(long token, Supplier<T> command) {
            commands.readLock().lock();
            try {
                return live(token) ? command.get() : null;
            } finally {
                commands.readLock().unlock();
            }
        }

        synchronized boolean current(long expected) {
            return expected == generation;
        }

        /** The latest launch; a sink guard holds it so it never reconfigures a host started after its own. */
        synchronized long token() {
            return launches;
        }

        synchronized boolean live(long token) {
            return token == launches && pid > 1;
        }

        synchronized boolean preferStandardPerformanceMode() {
            return preferStandardPerformanceMode;
        }

        synchronized void markLowLatencyFailed(long token) {
            if (token == launches && pid > 1) preferStandardPerformanceMode = true;
        }

        synchronized void markSinkReady(long token) {
            if (token == launches && pid > 1) {
                sinkReady = true;
                startupCrashRestarts = 0;
            }
        }

        synchronized boolean exited(long expected) {
            if (expected != generation || pid <= 1) return false;
            pid = -1;
            return true;
        }

        /**
         * Decides whether a dead host should be restarted and after how many milliseconds.
         * Returns 0 for immediate recovery of a host that had a working sink, a positive backoff
         * while falling back to standard AAudio mode after a startup crash, or -1 to stop retrying.
         */
        synchronized long nextRestartDelayMs(long expected) {
            if (expected != generation) return -1L;
            if (sinkReady) {
                sinkReady = false;
                startupCrashRestarts = 0;
                return 0L;
            }
            preferStandardPerformanceMode = true;
            if (startupCrashRestarts >= MAX_STARTUP_CRASH_RESTARTS) return -1L;
            long delay = STARTUP_RESTART_DELAYS_MS[Math.min(startupCrashRestarts, STARTUP_RESTART_DELAYS_MS.length - 1)];
            startupCrashRestarts++;
            return delay;
        }
    }

    public PulseAudioComponent(Context context) {
        this(context, null);
    }

    public PulseAudioComponent(Context context, String micFifoPath) {
        this.workingDir = new File(context.getFilesDir(), "pulseaudio");
        this.deviceControls = com.droiddeck.launcher.runtime.DeviceControlsComponent.directory(
                com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context));
        this.micFifoPath = micFifoPath;
    }

    private String apkIdentity() {
        String sourceDir = app().getApplicationInfo().sourceDir;
        if (sourceDir == null || sourceDir.isEmpty()) return null;
        File apk = new File(sourceDir);
        if (!apk.isFile()) return null;
        return apk.getPath() + " " + apk.length() + " " + apk.lastModified();
    }

    static boolean matchesStamp(File stamp, String expected, File... required) {
        if (expected == null || expected.isEmpty()) return false;
        String have = FileUtils.readString(stamp);
        if (have == null || !expected.equals(have.trim())) return false;
        for (File file : required) {
            if (!file.isFile()) return false;
        }
        return true;
    }

    private String bundleChecksum() {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        byte[] buf = new byte[64 * 1024];
        try (java.io.InputStream in = app().getAssets().open("pulseaudio.tzst")) {
            int n;
            while ((n = in.read(buf)) > 0) crc.update(buf, 0, n);
        } catch (java.io.IOException e) {
            return "?";
        }
        return Long.toHexString(crc.getValue());
    }

    public void setLogFile(File file) {
        this.logFile = file;
    }

    public File socket() {
        return new File(workingDir, SOCKET_NAME);
    }

    @Override
    public void start() {
        start(host.begin());
    }

    private synchronized void start(long generation) {
        // An exit callback's restart can be overtaken by a newer start; it must not touch the newer host's socket.
        if (!host.current(generation)) return;
        if (!workingDir.isDirectory()) {
            workingDir.mkdirs();
            FileUtils.chmod(workingDir, 0771);
        }
        File modulesDir = new File(workingDir, "modules");
        File stamp = new File(modulesDir, ".bundle");
        File fastStamp = new File(modulesDir, ".bundle-apk");
        File aaudioSink = new File(modulesDir, "arm64/module-aaudio-sink.so");
        File directSink = new File(modulesDir, "arm64/module-directaudio-native-sink.so");
        File pactl = new File(workingDir, "pactl");
        String apkId = apkIdentity();
        String fastWant = apkId != null ? BUNDLE_STAMP + "\n" + apkId : null;
        if (!matchesStamp(fastStamp, fastWant, aaudioSink, directSink, pactl)) {
            String have = FileUtils.readString(stamp);
            String want = BUNDLE_STAMP + "-" + bundleChecksum();
            if (!aaudioSink.isFile()
                    || !directSink.isFile()
                    || !pactl.isFile()
                    || have == null || !want.equals(have.trim())) {
                Log.i(TAG, "unpacking pulseaudio.tzst (" + want + "; had " + have + ")");
                FileUtils.delete(modulesDir);
                if (TarZst.extractAsset(app(), "pulseaudio.tzst", workingDir)) {
                    FileUtils.writeString(stamp, want);
                    if (fastWant != null) FileUtils.writeString(fastStamp, fastWant);
                } else {
                    Log.e(TAG, "pulseaudio.tzst did not unpack");
                }
            } else if (fastWant != null) {
                FileUtils.writeString(fastStamp, fastWant);
            }
            if (pactl.isFile()) FileUtils.chmod(pactl, 0771);
        }
        copyFromLibraryDir(apkId);

        socket().delete();
        if (micFifoPath != null && !micFifoPath.isEmpty()) {
            new File(micFifoPath).delete();
        }
        boolean standardMode = host.preferStandardPerformanceMode();
        String initialPerformanceMode = standardMode ? "0" : "1";
        ArrayList<String> config = new ArrayList<>();
        config.add("load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0 socket=\""
                + socket().getAbsolutePath() + "\"");
        config.add(".nofail");
        config.add("load-module module-directaudio-native-sink sink_name=DirectAudio performance_mode="
                + initialPerformanceMode + " adaptive=1 decay=0 limiter=1 watchdog=1 volume=1.0 control_dir=" + deviceControls);
        config.add("set-default-sink DirectAudio");
        // Direct relay clients bypass PulseAudio. Otherwise its idle sink still renders silence to AAudio.
        config.add("load-module module-suspend-on-idle timeout=5");
        config.add(".fail");
        if (micFifoPath != null && !micFifoPath.isEmpty()) {
            config.add("load-module module-pipe-source source_name=" + MIC_SOURCE + " file=\""
                    + micFifoPath + "\" format=s16le rate=48000 channels=1 source_properties=module-suspend-on-idle.timeout=-1");
            config.add("set-default-source " + MIC_SOURCE);
        }
        FileUtils.writeString(new File(workingDir, "default.pa"), String.join("\n", config));

        File modules = new File(workingDir, "modules/arm64");
        ArrayList<String> env = new ArrayList<>();
        env.add("LD_LIBRARY_PATH=/system/lib64:" + modules + ":" + workingDir.getAbsolutePath());
        env.add("HOME=" + workingDir);
        env.add("TMPDIR=" + workingDir);
        // The daemon closes every fd at start but this one; in a worker process it is the binder
        // fd whose closing Android takes for the process's death.
        env.add("PULSE_PASSED_FD=" + com.droiddeck.launcher.runtime.GuestWorker.BINDER_FD_TOKEN);

        String command = String.join(" ", HostProcess.dataExecutable(workingDir.getAbsolutePath() + "/libpulseaudio.so"))
                + " --system=false --disable-shm=true --fail=false"
                + " -n --file=default.pa --daemonize=false --use-pid-file=false --exit-idle-time=-1"
                + " --log-level=info";
        final CappedLogWriter out = openLog();
        if (!host.launch(generation, () -> HostProcess.startUncounted(command, env.toArray(new String[0]), workingDir, status -> {
                    if (host.exited(generation)) {
                        long delayMs = host.nextRestartDelayMs(generation);
                        if (delayMs < 0) {
                            String msg = "audio host exited with status " + status
                                    + " before a client sink came up too many times; not restarting again in this session";
                            Log.w(TAG, msg);
                            note(out, msg);
                            return;
                        }
                        Log.w(TAG, "audio host exited with status " + status + "; restarting"
                                + (host.preferStandardPerformanceMode() ? " with standard AAudio mode" : "")
                                + (delayMs > 0 ? " in " + delayMs + " ms" : ""));
                        if (delayMs > 0) {
                            try {
                                Thread.sleep(delayMs);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                        start(generation);
                    }
                },
                line -> {
                    if (out == null || out.line(line)) Log.i(TAG, line);
                }))) return;
        long token = host.token();
        Thread guard = new Thread(() -> ensureClientSink(out, token), "pulse-sink-guard");
        guard.setDaemon(true);
        guard.start();
    }

    private boolean loadDirectAudioSink(long token, String performanceMode) {
        if ("0".equals(performanceMode)) pactlOk(token, "unload-module", "module-directaudio-native-sink");
        String loaded = pactlFor(token, "load-module", "module-directaudio-native-sink", "sink_name=DirectAudio",
                "performance_mode=" + performanceMode,
                "adaptive=1", "decay=0", "limiter=1", "watchdog=1", "volume=1.0", "control_dir=" + deviceControls);
        if (loaded == null) return false;
        if (pactlOk(token, "set-default-sink", "DirectAudio")) return true;
        String moduleId = loaded.trim();
        pactlOk(token, "unload-module", moduleId.matches("\\d+") ? moduleId : "module-directaudio-native-sink");
        return false;
    }

    private boolean loadPlainAAudioSink(long token, String performanceMode) {
        // The fallback only reopens disconnected streams in its write loop, which a failed resume skips.
        return pactlOk(token, "load-module", "module-aaudio-sink", "sink_name=AAudioSink",
                "sink_properties=module-suspend-on-idle.timeout=-1",
                "performance_mode=" + performanceMode, "adaptive=1", "volume=1.0", "control_dir=" + deviceControls)
                && pactlOk(token, "set-default-sink", "AAudioSink");
    }

    private void ensureClientSink(CappedLogWriter out, long token) {
        try {
            // Nothing that may block (a sink whose AAudio open hangs: a Galaxy S24 FE (US) hung the
            // daemon's start-up loading one from default.pa) is loaded by the daemon itself; the
            // fallbacks are loaded here, after it is up, each pactl call bounded by its timeout.
            long started = System.currentTimeMillis();
            long deadline = started + 30000L;
            String sinks = null;
            boolean socketSeen = false;
            while (System.currentTimeMillis() < deadline && host.live(token)) {
                socketSeen |= socket().exists();
                if (socketSeen && (sinks = pactlFor(token, "list", "short", "sinks")) != null) break;
                try { Thread.sleep(250L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
            note(out, "client sink: daemon " + (sinks != null ? "answered" : "did not answer") + " after "
                    + (System.currentTimeMillis() - started) + " ms (socket " + (socketSeen ? "present" : "never appeared") + ", pactl "
                    + (new File(workingDir, "pactl").isFile() ? "present" : "MISSING") + ", daemon pid " + host.pid + ")");
            String line;
            if (sinks == null) {
                line = "== client sink: the daemon did not answer in 30 s; no fallback attempted";
            } else if (sinks.contains("\tDirectAudio\t") || sinks.startsWith("DirectAudio\t") || sinks.contains("\tDirectAudio\n") || sinks.matches("(?s).*\\bDirectAudio\\b.*")) {
                host.markSinkReady(token);
                line = "== client sink: DirectAudio (module-directaudio-native-sink"
                        + (host.preferStandardPerformanceMode() ? ", standard mode" : "") + ")";
            } else {
                // AAudio can refuse the first open with AAUDIO_ERROR_DISCONNECTED while Android is
                // still switching the output route (Galaxy S24 FE) or when low-latency MMAP output
                // is rejected by the HAL (Samsung One UI). Retry low-latency once if it hasn't been
                // disqualified yet, then fall back to performance_mode=0 (non-MMAP) on DirectAudio
                // before trying the plain AAudio sink.
                String loadedAs = null;
                for (int attempt = 1; attempt <= 5 && loadedAs == null && host.live(token); attempt++) {
                    try { Thread.sleep(2000L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    if (!host.live(token)) break;
                    if (attempt == 1 && !host.preferStandardPerformanceMode()) {
                        if (loadDirectAudioSink(token, "1")) {
                            loadedAs = "DirectAudio on attempt " + attempt;
                            break;
                        }
                        if (!host.live(token)) break;
                        host.markLowLatencyFailed(token);
                    }
                    if (loadDirectAudioSink(token, "0")) {
                        loadedAs = "DirectAudio (standard mode) on attempt " + attempt;
                    } else if (host.live(token) && loadPlainAAudioSink(token, "0")) {
                        loadedAs = "the plain AAudio sink (AAudioSink, standard mode) on attempt " + attempt;
                    }
                }
                if (loadedAs != null) {
                    host.markSinkReady(token);
                    line = "== client sink: DirectAudio did not come up at start; retried and got " + loadedAs;
                } else if (!host.live(token)) {
                    line = "== client sink: audio host exited during sink recovery";
                } else {
                    line = "== client sink: DirectAudio did not come up and the AAudio fallback failed too after 5 retries - no client sound."
                            + " If audio.log shows AAUDIO_ERROR_DISCONNECTED, Android refused the audio output: rebooting the phone usually fixes this";
                }
                Log.w(TAG, line);
            }
            Log.i(TAG, line);
            if (out != null) out.line(line);
        } catch (Throwable t) {
            Log.w(TAG, "ensureClientSink failed", t);
        }
    }

    /** A timestamped line in the session's audio log. */
    private void note(CappedLogWriter out, String what) {
        String line = "== " + new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date()) + " " + what;
        Log.i(TAG, line);
        if (out != null) out.line(line);
    }

    private String pactlFor(long token, String... args) {
        return host.command(token, () -> pactl(true, args));
    }

    private boolean pactlOk(long token, String... args) {
        return host.command(token, () -> pactl(false, args)) != null;
    }

    private static void reap(java.lang.Process process) throws InterruptedException {
        process.destroyForcibly();
        process.waitFor(2, TimeUnit.SECONDS);
    }

    /** Runs pactl against this daemon; its stdout when captured (empty otherwise), or null when it failed or timed out. */
    private String pactl(boolean capture, String... args) {
        File pactl = new File(workingDir, "pactl");
        if (!pactl.isFile() || host.pid <= 1) return null;
        java.lang.Process process = null;
        File output = null;
        try {
            File modules = new File(workingDir, "modules/arm64");
            ArrayList<String> cmd = new ArrayList<>();
            cmd.addAll(HostProcess.dataExecutable(pactl.getAbsolutePath()));
            java.util.Collections.addAll(cmd, args);
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(workingDir);
            builder.redirectErrorStream(true);
            builder.environment().put("LD_LIBRARY_PATH", "/system/lib64:" + modules + ":" + workingDir);
            builder.environment().put("HOME", workingDir.getAbsolutePath());
            builder.environment().put("TMPDIR", workingDir.getAbsolutePath());
            builder.environment().put("PULSE_SERVER", "unix:" + socket().getAbsolutePath());
            if (capture) {
                output = File.createTempFile("pactl", ".out", workingDir);
                builder.redirectOutput(output);
            } else {
                builder.redirectOutput(new File("/dev/null"));
            }
            process = builder.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                reap(process);
                return null;
            }
            if (process.exitValue() != 0) return null;
            return capture ? new String(Files.readAllBytes(output.toPath()), java.nio.charset.StandardCharsets.UTF_8) : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                try {
                    reap(process);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (output != null) output.delete();
        }
    }

    @Override
    public void stop() {
        host.stop();
        closeLog();
    }

    public boolean setSinkSuspended(boolean suspended) {
        return suspend("sink", "@DEFAULT_SINK@", suspended);
    }

    public boolean setMicSuspended(boolean suspended) {
        return micFifoPath == null || micFifoPath.isEmpty() || suspend("source", MIC_SOURCE, suspended);
    }

    private boolean suspend(String kind, String name, boolean suspended) {
        File pactl = new File(workingDir, "pactl");
        if (!pactl.isFile() || host.pid <= 1) {
            Log.w(TAG, "cannot change " + kind + " state: PulseAudio control client or server unavailable");
            return false;
        }
        java.lang.Process process = null;
        try {
            File modules = new File(workingDir, "modules/arm64");
            ArrayList<String> argv = new ArrayList<>(HostProcess.dataExecutable(pactl.getAbsolutePath()));
            argv.addAll(java.util.Arrays.asList("suspend-" + kind, name, Boolean.toString(suspended)));
            ProcessBuilder builder = new ProcessBuilder(argv);
            builder.directory(workingDir);
            builder.redirectErrorStream(true);
            builder.redirectOutput(new File("/dev/null"));
            builder.environment().put("LD_LIBRARY_PATH", "/system/lib64:" + modules + ":" + workingDir);
            builder.environment().put("HOME", workingDir.getAbsolutePath());
            builder.environment().put("TMPDIR", workingDir.getAbsolutePath());
            builder.environment().put("PULSE_SERVER", "unix:" + socket().getAbsolutePath());
            process = builder.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                Log.w(TAG, "timed out changing " + kind + " state to suspended=" + suspended);
                return false;
            }
            int status = process.exitValue();
            if (status != 0) Log.w(TAG, kind + " state change failed with exit " + status);
            return status == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "interrupted changing " + kind + " state", e);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "could not change " + kind + " state", e);
            return false;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private synchronized CappedLogWriter openLog() {
        closeLog();
        if (logFile == null) return null;
        try {
            log = new CappedLogWriter(logFile, true);
            log.line("== PulseAudio daemon starting" + (micFifoPath != null ? " with a microphone source" : ""));
            return log;
        } catch (Exception e) {
            Log.w(TAG, "could not open " + logFile, e);
            return null;
        }
    }

    private synchronized void closeLog() {
        if (log != null) log.close();
        log = null;
    }

    private void copyFromLibraryDir(String apkId) {
        String[] libs = {"libltdl.so", "libpulseaudio.so", "libpulse.so",
                "libpulsecommon-13.0.so", "libpulsecore-13.0.so", "libsndfile.so", "libffi.so"};
        File libsStamp = new File(workingDir, ".libs-apk");
        File[] targets = new File[libs.length];
        for (int i = 0; i < libs.length; i++) targets[i] = new File(workingDir, libs[i]);
        if (matchesStamp(libsStamp, apkId, targets)) return;
        ClassLoader loader = PulseAudioComponent.class.getClassLoader();
        boolean allOk = true;
        for (int i = 0; i < libs.length; i++) {
            String lib = libs[i];
            URL resource = loader != null ? loader.getResource("lib/arm64-v8a/" + lib) : null;
            if (resource == null) {
                Log.w(TAG, lib + " missing from the apk");
                allOk = false;
                continue;
            }
            File destination = targets[i];
            File temp = null;
            try (InputStream in = resource.openStream()) {
                temp = File.createTempFile(lib + ".", ".tmp", workingDir);
                Files.copy(in, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                FileUtils.chmod(temp, 0771);
                try {
                    Files.move(temp.toPath(), destination.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                temp = null;
            } catch (Exception e) {
                allOk = false;
                Log.w(TAG, "copy " + lib, e);
            } finally {
                if (temp != null) temp.delete();
            }
        }
        if (allOk && apkId != null) {
            FileUtils.writeString(libsStamp, apkId);
        } else {
            libsStamp.delete();
        }
    }
}

package com.droiddeck.launcher.audio;

import android.os.Process;
import android.util.Log;

import com.droiddeck.launcher.core.CappedLogWriter;
import com.droiddeck.launcher.core.FileUtils;
import com.droiddeck.launcher.core.SessionPart;
import com.droiddeck.launcher.core.HostProcess;

import java.io.File;
import java.util.ArrayList;

public class DirectAudioRelayComponent extends SessionPart {
    private static final String TAG = "DirectAudioRelay";
    public static final String BINARY = "libdirectaudiorelay.so";

    private final File socketPath;
    private File logFile;
    private volatile CappedLogWriter log;
    private final File micFifoPath;
    private volatile int pid = -1;
    private final Object stateLock = new Object();
    private boolean micHot;
    private boolean outputStopped;
    private final File micControl;
    private final File outputControl;
    public java.util.function.Consumer<Boolean> onMicEnabled;
    public java.util.function.Consumer<String> onOutputLine;

    public DirectAudioRelayComponent(File socketPath, File micFifoPath) {
        this.socketPath = socketPath;
        this.micFifoPath = micFifoPath;
        this.micControl = micFifoPath == null ? null : new File(micFifoPath.getParentFile(), "mic-enabled");
        this.outputControl = new File(socketPath.getParentFile(), "output-enabled");
    }

    public void setLogFile(File file) {
        this.logFile = file;
    }

    @Override
    public void start() {
        stop();
        synchronized (stateLock) {
            micHot = false;
            outputStopped = false;
        }
        outputControl.delete();
        File binary = new File(app().getApplicationInfo().nativeLibraryDir, BINARY);
        if (!binary.isFile()) {
            Log.w(TAG, "helper missing at " + binary + "; DirectAudio will report itself unavailable");
            return;
        }
        File parent = socketPath.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        socketPath.delete();

        if (micFifoPath != null) {
            long deadline = System.currentTimeMillis() + 3000L;
            while (!micFifoPath.exists() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            Log.i(TAG, micFifoPath.exists() ? "microphone pipe made by the daemon; starting helper"
                    : "daemon did not make the microphone pipe in 3 s; helper will make it");
        }

        StringBuilder command = new StringBuilder(binary.getAbsolutePath());
        command.append(" --socket ").append(socketPath.getAbsolutePath());
        command.append(" --log");
        command.append(" --output-control ").append(outputControl.getAbsolutePath());
        final boolean withMic = micFifoPath != null && setMicEnabled(true);
        if (withMic) {
            command.append(" --mic-fifo ").append(micFifoPath.getAbsolutePath());
            command.append(" --mic-control ").append(micControl.getAbsolutePath());
        } else if (micFifoPath != null) {
            Log.w(TAG, "microphone control unavailable; starting with capture disabled");
            command.append(" --mic-control /dev/null");
        }
        ArrayList<String> env = new ArrayList<>();
        env.add("HOME=" + app().getFilesDir());
        CappedLogWriter out = null;
        if (logFile != null) {
            try {
                out = new CappedLogWriter(logFile, true);
                out.line("== DirectAudio relay helper starting"
                        + (withMic ? " with the microphone" : " (no microphone)"));
            } catch (Exception e) {
                Log.w(TAG, "could not open " + logFile, e);
            }
        }
        final CappedLogWriter helperLog = out;
        log = out;
        pid = HostProcess.startUncounted(command.toString(), env.toArray(new String[0]),
                app().getFilesDir(), null,
                line -> {
                    if (helperLog == null || helperLog.line(line)) Log.i(TAG, line);
                    if (onOutputLine != null) onOutputLine.accept(line);
                    trackOutput(line);
                    if (withMic) trackMic(line);
                });
        Log.i(TAG, "started pid=" + pid + " socket=" + socketPath
                + (withMic ? " mic=" + micFifoPath : " (no microphone)"));
    }

    /** Waits up to [timeoutMs] for the helper to accept connections: a thawed game's ring is handed to it at once. */
    public boolean awaitListening(long timeoutMs) {
        if (pid <= 0) return false;
        long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            if (socketPath.exists()) {
                android.net.LocalSocket probe = new android.net.LocalSocket();
                try {
                    probe.connect(new android.net.LocalSocketAddress(socketPath.getAbsolutePath(),
                            android.net.LocalSocketAddress.Namespace.FILESYSTEM));
                    return true;
                } catch (java.io.IOException ignored) {
                } finally {
                    try {
                        probe.close();
                    } catch (java.io.IOException ignored) {
                    }
                }
            }
            if (android.os.SystemClock.elapsedRealtime() >= deadline) return false;
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    public synchronized boolean setMicEnabled(boolean enabled) {
        return micControl != null && writeControl(micControl, enabled);
    }

    public boolean setOutputEnabled(boolean enabled) {
        synchronized (stateLock) {
            outputStopped = false;
        }
        return writeControl(outputControl, enabled);
    }

    private static boolean writeControl(File control, boolean enabled) {
        File next = new File(control.getPath() + ".new");
        return FileUtils.writeString(next, enabled ? "1" : "0") && next.renameTo(control);
    }

    private void trackOutput(String line) {
        if (!line.equals("DA-Relay: output enabled=0")) return;
        synchronized (stateLock) {
            outputStopped = true;
            stateLock.notifyAll();
        }
    }

    private void trackMic(String line) {
        if (line.startsWith("DA-Relay: mic enabled=") && onMicEnabled != null) {
            onMicEnabled.accept(line.equals("DA-Relay: mic enabled=1"));
        }
        boolean start = line.startsWith("DA-Relay: mic start ");
        if (!start && !line.startsWith("DA-Relay: mic stop ")) return;
        synchronized (stateLock) {
            micHot = start;
            stateLock.notifyAll();
        }
    }

    public boolean awaitMicReleased(long timeoutMs) {
        return await(() -> !micHot, timeoutMs);
    }

    public boolean awaitOutputStopped(long timeoutMs) {
        return pid == -1 || await(() -> outputStopped, timeoutMs);
    }

    private boolean await(java.util.function.BooleanSupplier done, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (stateLock) {
            while (!done.getAsBoolean()) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                try {
                    stateLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    @Override
    public void stop() {
        if (pid != -1) {
            Process.killProcess(pid);
            pid = -1;
        }
        CappedLogWriter current = log;
        log = null;
        if (current != null) current.close();
    }

    @Override
    public int suspendPid() {
        return pid;
    }
}

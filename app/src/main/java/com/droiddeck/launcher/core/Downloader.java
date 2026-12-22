package com.droiddeck.launcher.core;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class Downloader {
    private static final String TAG = "Downloader";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int STALL_TIMEOUT_MS = 15_000;
    private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
    private static final long SLOW_BYTES_PER_SECOND = 256 * 1024;
    private static final long SLOW_AFTER_MS = 10_000;
    private static final int PROBE_BYTES = 2 * 1024 * 1024;
    private static final int PROBE_TIMEOUT_MS = 3_000;
    private static final java.util.concurrent.ExecutorService CANCEL_EXECUTOR =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread thread = new Thread(r, "download-cancel");
                thread.setDaemon(true);
                return thread;
            });

    private static final ThreadLocal<String> LAST_FAILURE = new ThreadLocal<>();

    private Downloader() {}

    public static String lastFailure() {
        return LAST_FAILURE.get();
    }

    private static void failed(String url, String reason) {
        String host;
        try { host = new java.net.URI(url).getHost(); } catch (java.net.URISyntaxException e) { host = null; }
        String entry = (host == null ? url : host) + ": " + reason;
        String earlier = LAST_FAILURE.get();
        LAST_FAILURE.set(earlier == null ? entry : earlier + "; " + entry);
    }

    private static String describe(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    public static final class Cancellation implements java.util.function.BooleanSupplier {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<HttpURLConnection> connection = new AtomicReference<>();
        private final AtomicReference<InputStream> input = new AtomicReference<>();
        private final java.util.function.BooleanSupplier external;

        public Cancellation() { this(null); }
        public Cancellation(java.util.function.BooleanSupplier external) { this.external = external; }

        public void cancel() {
            cancelled.set(true);
            HttpURLConnection active = connection.get();
            if (active != null) disconnectAsync(active);
            InputStream activeInput = input.get();
            if (activeInput != null) closeAsync(activeInput);
        }

        private static void disconnectAsync(HttpURLConnection active) {
            CANCEL_EXECUTOR.execute(() -> {
                try { active.disconnect(); } catch (RuntimeException ignored) { }
            });
        }

        private static void closeAsync(InputStream active) {
            CANCEL_EXECUTOR.execute(() -> {
                try { active.close(); } catch (IOException | IllegalStateException ignored) { }
            });
        }

        @Override public boolean getAsBoolean() {
            return cancelled.get() || (external != null && external.getAsBoolean());
        }

        private void attach(HttpURLConnection active) {
            connection.set(active);
            if (getAsBoolean()) disconnectAsync(active);
        }

        private void detach(HttpURLConnection active) { connection.compareAndSet(active, null); }

        private void attach(InputStream active) {
            input.set(active);
            if (getAsBoolean()) closeAsync(active);
        }

        private void detach(InputStream active) { input.compareAndSet(active, null); }
    }

    public static String downloadString(String url) {
        return downloadString(url, null);
    }

    public static String downloadString(String url, java.util.function.BooleanSupplier cancelled) {
        List<String> sources = DownloadSource.INSTANCE.candidates(url);
        LAST_FAILURE.remove();
        for (int i = 0; i < sources.size(); i++) {
            if (isCancelled(cancelled)) return null;
            if (i > 0) Log.i(TAG, "retrying " + url + " via " + sources.get(i));
            Fetch fetch = fetch(sources.get(i), cancelled);
            // A cancelled fetch says nothing about the source, so it must not count as a failure.
            if (isCancelled(cancelled)) return null;
            if (fetch.body != null) {
                LAST_FAILURE.remove();
                DownloadSource.INSTANCE.succeeded(sources.get(i));
                return fetch.body;
            }
            if (fetch.fatal && sources.get(i).equals(url)) return null;
        }
        DownloadSource.INSTANCE.failed();
        return null;
    }

    public static Boolean gone(String url) {
        Fetch fetch = fetch(url);
        if (fetch.body != null) return Boolean.FALSE;
        return fetch.fatal ? Boolean.TRUE : null;
    }

    /** Fetches without the mirror list, for a URL whose body is a digest the payload is checked against. */
    public static String downloadDirect(String url) {
        return downloadDirect(url, null);
    }

    public static String downloadDirect(String url, java.util.function.BooleanSupplier cancelled) {
        LAST_FAILURE.remove();
        if (isCancelled(cancelled)) return null;
        Fetch result = fetch(url, cancelled);
        return isCancelled(cancelled) ? null : result.body;
    }

    public static boolean downloadFile(String url, File destination, boolean resume,
                                       java.util.function.Consumer<Float> progress) {
        return downloadFile(url, destination, resume, null, progress);
    }

    /** Verify each candidate before accepting it, so a bad mirror can fall back. */
    public static boolean downloadFile(String url, File destination, boolean resume, String expectedSha256,
                                       java.util.function.Consumer<Float> progress) {
        return downloadFile(url, destination, resume, expectedSha256, null, progress);
    }

    /** {@code cancelled} is polled while bytes arrive; a cancel stops at once and leaves the partial file for the caller. */
    public static boolean downloadFile(String url, File destination, boolean resume, String expectedSha256,
                                       java.util.function.BooleanSupplier cancelled,
                                       java.util.function.Consumer<Float> progress) {
        if (expectedSha256 != null && !expectedSha256.matches("(?i)[0-9a-f]{64}"))
            throw new IllegalArgumentException("Expected SHA-256 must be 64 hex characters");
        return downloadCandidates(url, sources(url, expectedSha256), destination, resume, expectedSha256, cancelled, progress);
    }

    /** A third-party mirror may only serve bytes that can be checked against a digest from a direct source. */
    static List<String> sources(String url, String expectedSha256) {
        return expectedSha256 == null ? java.util.Collections.singletonList(url) : DownloadSource.INSTANCE.candidates(url);

    }

    // Package-private for the local multi-source HTTP test.
    static boolean downloadCandidates(String original, List<String> sources, File destination, boolean resume,
                                      String expectedSha256, java.util.function.Consumer<Float> progress) {
        return downloadCandidates(original, sources, destination, resume, expectedSha256, null, progress);
    }

    static boolean downloadCandidates(String original, List<String> sources, File destination, boolean resume,
                                      String expectedSha256, java.util.function.BooleanSupplier cancelled,
                                      java.util.function.Consumer<Float> progress) {
        Identity identity = loadIdentity(destination, resume, expectedSha256);
        LAST_FAILURE.remove();
        boolean speedChecked = sources.size() < 2;
        for (int i = 0; i < sources.size(); i++) {
            String source = sources.get(i);
            if (isCancelled(cancelled)) return false;
            if (i > 0) Log.i(TAG, "retrying " + original + " via " + source);
            Outcome outcome = attempt(source, destination, resume, identity, expectedSha256, cancelled, progress,
                    sources.size() > 1 && !speedChecked);
            // A cancel is not a source failure: no other mirror, and no DownloadSource.failed().
            if (outcome == Outcome.CANCELLED) return false;
            if (outcome == Outcome.SLOW && !speedChecked) {
                speedChecked = true;
                Log.i(TAG, source + " is too slow; measuring the sources");
                sources = ranked(sources, cancelled);
                i = -1;
                continue;
            }
            if (outcome == Outcome.DONE) {
                if (expectedSha256 != null) {
                    String actualSha256 = Hashes.sha256(destination);
                    if (isCancelled(cancelled)) return false;
                    if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
                        Log.w(TAG, "checksum mismatch from " + source + "; trying another source");
                        failed(source, "checksum mismatch");
                        if (!discardPartial(destination, identity)) return false;
                        continue;
                    }
                }
                if (isCancelled(cancelled)) return false;
                resumeFile(destination).delete();
                LAST_FAILURE.remove();
                DownloadSource.INSTANCE.succeeded(source);
                if (progress != null) progress.accept(1f);
                return true;
            }
            if (outcome == Outcome.FATAL && source.equals(original)) return false;
        }
        DownloadSource.INSTANCE.failed();
        return false;
    }

    private enum Outcome { DONE, RETRY, FATAL, CANCELLED, SLOW }

    private static boolean isCancelled(java.util.function.BooleanSupplier cancelled) {
        return cancelled != null && cancelled.getAsBoolean();
    }

    private static final class Identity {
        private String source;
        private String etag;
    }

    private static File resumeFile(File dest) {
        return new File(dest.getPath() + ".resume.properties");
    }

    private static boolean strongETag(String value) {
        return value != null && !value.isEmpty() && !value.startsWith("W/");
    }

    /** Only reuse saved bytes when we persisted a strong validator and their source. */
    private static Identity loadIdentity(File dest, boolean resume, String expectedSha256) {
        Identity identity = new Identity();
        File marker = resumeFile(dest);
        if (!resume || !dest.isFile() || dest.length() == 0) {
            marker.delete();
            return identity;
        }
        try (FileInputStream in = new FileInputStream(marker)) {
            Properties p = new Properties();
            p.load(in);
            String source = p.getProperty("source");
            String etag = p.getProperty("etag");
            String expected = p.getProperty("sha256", "");
            if (source != null && source.startsWith("http") && strongETag(etag)
                    && expected.equals(expectedSha256 == null ? "" : expectedSha256.toLowerCase(java.util.Locale.ROOT))) {
                identity.source = source;
                identity.etag = etag;
                return identity;
            }
        } catch (IOException e) {
            // Legacy partials or interrupted metadata writes have no trustworthy identity.
        }
        if (!discardPartial(dest, identity)) Log.w(TAG, "could not discard unidentified partial " + dest);
        return identity;
    }

    private static boolean discardPartial(File dest, Identity identity) {
        identity.source = null;
        identity.etag = null;
        File marker = resumeFile(dest);
        return (!dest.exists() || dest.delete()) && (!marker.exists() || marker.delete());
    }

    private static void saveIdentity(File dest, Identity identity, String expectedSha256) {
        File marker = resumeFile(dest);
        if (!strongETag(identity.etag)) {
            marker.delete();
            return;
        }
        Properties p = new Properties();
        p.setProperty("source", identity.source);
        p.setProperty("etag", identity.etag);
        p.setProperty("sha256", expectedSha256 == null ? "" : expectedSha256.toLowerCase(java.util.Locale.ROOT));
        try (FileOutputStream out = new FileOutputStream(marker)) {
            p.store(out, "DroidDeck partial download validator");
        } catch (IOException e) {
            marker.delete(); // No valid metadata means no future resume.
            Log.w(TAG, "cannot persist download validator", e);
        }
    }

    private static Outcome attempt(String url, File destination, boolean resume, Identity identity,
                                   String expectedSha256, java.util.function.BooleanSupplier cancelled,
                                   java.util.function.Consumer<Float> progress, boolean watchSpeed) {
        if (isCancelled(cancelled)) return Outcome.CANCELLED;
        HttpURLConnection connection = null;
        long have = resume && destination.isFile() ? destination.length() : 0;
        try {
            if (have > 0 && (!url.equals(identity.source) || !strongETag(identity.etag))) {
                // A new source or unvalidated bytes must restart from byte zero.
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                have = 0;
            }
            connection = open(url, STALL_TIMEOUT_MS);
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(connection);
            if (have > 0) {
                connection.setRequestProperty("Range", "bytes=" + have + "-");
                connection.setRequestProperty("If-Range", identity.etag);
            }
            int code = connection.getResponseCode();
            if (have > 0 && code == HTTP_RANGE_NOT_SATISFIABLE) {
                connection.disconnect();
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                return attempt(url, destination, false, identity, expectedSha256, cancelled, progress, watchSpeed);
            }
            if (code / 100 != 2) {
                Log.w(TAG, url + " -> HTTP " + code);
                failed(url, "HTTP " + code);
                return code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE
                        ? Outcome.FATAL : Outcome.RETRY;
            }
            boolean appending = code == HttpURLConnection.HTTP_PARTIAL;
            if (appending && !rangeStartsAt(connection.getHeaderField("Content-Range"), have)) {
                connection.disconnect();
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                return attempt(url, destination, false, identity, expectedSha256, cancelled, progress, watchSpeed);
            }
            String etag = connection.getHeaderField("ETag");
            if (have > 0 && appending && (!strongETag(etag) || !etag.equals(identity.etag))) {
                connection.disconnect();
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                return attempt(url, destination, false, identity, expectedSha256, cancelled, progress, watchSpeed);
            }
            if (!appending && have > 0) {
                // If-Range may legitimately return full 200 when representation changed.
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                have = 0;
            }
            if (!appending) have = 0;
            long length = connection.getContentLengthLong();
            long total = appending ? rangeTotal(connection.getHeaderField("Content-Range")) : -1;
            if (total < 0) total = length < 0 ? -1 : length + have;
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            identity.source = url;
            identity.etag = strongETag(etag) ? etag : null;
            saveIdentity(destination, identity, expectedSha256);
            long written = have;
            InputStream input = connection.getInputStream();
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(input);
            try (InputStream in = new BufferedInputStream(input, 1 << 16);
                 OutputStream out = new FileOutputStream(destination, appending)) {
                byte[] buffer = new byte[1 << 16];
                long lastReport = 0;
                long startedAt = System.currentTimeMillis();
                boolean watched = false;
                for (int read = in.read(buffer); read > 0; read = in.read(buffer)) {
                    out.write(buffer, 0, read);
                    written += read;
                    if (isCancelled(cancelled)) return Outcome.CANCELLED;
                    if (progress != null && written - lastReport > (1 << 20)) {
                        lastReport = written;
                        progress.accept(total > 0 ? written / (float) total : -1f);
                    }
                    if (watchSpeed && !watched && System.currentTimeMillis() - startedAt >= SLOW_AFTER_MS) {
                        watched = true;
                        long moved = written - have;
                        if (moved < SLOW_BYTES_PER_SECOND * SLOW_AFTER_MS / 1000) return Outcome.SLOW;
                    }
                }
            } finally {
                if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(input);
            }
            if (isCancelled(cancelled)) return Outcome.CANCELLED;
            if (total > 0 && written < total) {
                failed(url, "connection closed after " + written + " of " + total + " bytes");
                return Outcome.RETRY;
            }
            return Outcome.DONE;
        } catch (Exception e) {
            if (isCancelled(cancelled)) return Outcome.CANCELLED;
            Log.w(TAG, "download " + url, e);
            failed(url, describe(e));
            return Outcome.RETRY;
        } finally {
            if (connection != null) {
                if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(connection);
                connection.disconnect();
            }
        }
    }

    /** Orders the sources by what they actually move, so the fastest one wins over the first one. */
    private static List<String> ranked(List<String> sources, java.util.function.BooleanSupplier cancelled) {
        Map<String, Long> rates = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(sources.size());
        try {
            List<Future<?>> pending = new ArrayList<>();
            for (String source : sources) {
                pending.add(pool.submit(() -> rates.put(source, measure(source))));
            }
            for (Future<?> probe : pending) {
                try {
                    probe.get(PROBE_TIMEOUT_MS + 2_000L, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    Log.w(TAG, "a source did not finish measuring", e);
                }
                if (isCancelled(cancelled)) return sources;
            }
        } finally {
            pool.shutdownNow();
        }
        List<String> ordered = new ArrayList<>(sources);
        Map<String, Long> snapshot = new java.util.HashMap<>(rates);
        ordered.sort((a, b) -> Long.compare(snapshot.getOrDefault(b, 0L), snapshot.getOrDefault(a, 0L)));
        return ordered;
    }

    private static long measure(String url) {
        HttpURLConnection connection = null;
        long startedAt = System.currentTimeMillis();
        try {
            connection = open(url, PROBE_TIMEOUT_MS);
            connection.setRequestProperty("Range", "bytes=0-" + (PROBE_BYTES - 1));
            if (connection.getResponseCode() / 100 != 2) return 0;
            long read = 0;
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[1 << 16];
                for (int n = in.read(buffer); n > 0; n = in.read(buffer)) {
                    read += n;
                    if (read >= PROBE_BYTES || System.currentTimeMillis() - startedAt >= PROBE_TIMEOUT_MS) break;
                }
            }
            return read * 1000 / Math.max(1, System.currentTimeMillis() - startedAt);
        } catch (Exception e) {
            Log.w(TAG, "probe " + url, e);
            return 0;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** True when a `Content-Range: bytes START-END/TOTAL` header starts exactly at {@code start}. */
    static boolean rangeStartsAt(String contentRange, long start) {
        if (contentRange == null) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*bytes\\s+(\\d+)-\\d+/(?:\\d+|\\*)\\s*$").matcher(contentRange);
        return m.matches() && Long.parseLong(m.group(1)) == start;
    }

    /** The complete length in a `Content-Range` header, or -1 when the header leaves it unknown. */
    static long rangeTotal(String contentRange) {
        if (contentRange == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*bytes\\s+\\d+-\\d+/(\\d+)\\s*$").matcher(contentRange);
        return m.matches() ? Long.parseLong(m.group(1)) : -1;
    }

    private static final class Fetch {
        final String body;
        final boolean fatal;

        Fetch(String body, boolean fatal) {
            this.body = body;
            this.fatal = fatal;
        }
    }

    private static Fetch fetch(String url) {
        return fetch(url, null);
    }

    private static Fetch fetch(String url, java.util.function.BooleanSupplier cancelled) {
        HttpURLConnection connection = null;
        Cancellation token = cancelled instanceof Cancellation ? (Cancellation) cancelled : null;
        try {
            connection = open(url, STALL_TIMEOUT_MS);
            if (token != null) token.attach(connection);
            int code = connection.getResponseCode();
            if (code / 100 != 2) {
                Log.w(TAG, url + " -> HTTP " + code);
                failed(url, "HTTP " + code);
                return new Fetch(null, code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE);
            }
            try (InputStream in = connection.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                FileUtils.copy(in, out);
                return new Fetch(new String(out.toByteArray(), StandardCharsets.UTF_8), false);
            }
        } catch (Exception e) {
            if (isCancelled(cancelled)) return new Fetch(null, false);
            Log.w(TAG, "GET " + url, e);
            failed(url, describe(e));
            return new Fetch(null, false);
        } finally {
            if (connection != null) {
                if (token != null) token.detach(connection);
                connection.disconnect();
            }
        }
    }

    private static HttpURLConnection open(String url, int readTimeoutMs) throws java.io.IOException {
        // An explicit Proxy routes the connection through the app setting instead of the system-wide proxy.
        Proxy proxy = DownloadSource.INSTANCE.httpProxy();
        HttpURLConnection connection = (HttpURLConnection) (proxy != null
                ? new URL(url).openConnection(proxy) : new URL(url).openConnection());
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(readTimeoutMs);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "DroidDeck-Android");
        return connection;
    }
}

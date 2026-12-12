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
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class Downloader {
    private static final String TAG = "Downloader";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int STALL_TIMEOUT_MS = 15_000;
    private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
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

        public void attach(HttpURLConnection active) {
            connection.set(active);
            if (getAsBoolean()) disconnectAsync(active);
        }

        public void detach(HttpURLConnection active) { connection.compareAndSet(active, null); }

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

    public static boolean downloadFile(String url, File destination, boolean resume, String expectedSha256,
                                       java.util.function.Consumer<Float> progress) {
        return downloadFile(url, destination, resume, expectedSha256, null, progress);
    }

    public static boolean downloadFile(String url, File destination, boolean resume, String expectedSha256,
                                       java.util.function.BooleanSupplier cancelled,
                                       java.util.function.Consumer<Float> progress) {
        if (expectedSha256 != null && !expectedSha256.matches("(?i)[0-9a-f]{64}"))
            throw new IllegalArgumentException("Expected SHA-256 must be 64 hex characters");
        return downloadCandidates(url, sources(url, expectedSha256), destination, resume, expectedSha256, cancelled, progress);
    }

    static List<String> sources(String url, String expectedSha256) {
        return expectedSha256 == null ? java.util.Collections.singletonList(url) : DownloadSource.INSTANCE.candidates(url);

    }

    static boolean downloadCandidates(String original, List<String> sources, File destination, boolean resume,
                                      String expectedSha256, java.util.function.Consumer<Float> progress) {
        return downloadCandidates(original, sources, destination, resume, expectedSha256, null, progress);
    }

    static boolean downloadCandidates(String original, List<String> sources, File destination, boolean resume,
                                      String expectedSha256, java.util.function.BooleanSupplier cancelled,
                                      java.util.function.Consumer<Float> progress) {
        Identity identity = loadIdentity(destination, resume, expectedSha256);
        LAST_FAILURE.remove();
        for (int i = 0; i < sources.size(); i++) {
            String source = sources.get(i);
            if (isCancelled(cancelled)) return false;
            if (i > 0) Log.i(TAG, "retrying " + original + " via " + source);
            Outcome outcome = attempt(source, destination, resume, identity, expectedSha256, cancelled, progress);
            if (outcome == Outcome.CANCELLED) return false;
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

    private enum Outcome { DONE, RETRY, FATAL, CANCELLED }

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

    static boolean hasResumablePartial(File destination, String expectedSha256) {
        return destination.isFile() && destination.length() > 0 && readIdentity(destination, expectedSha256).etag != null;
    }

    public static void clearPartial(File destination) {
        destination.delete();
        resumeFile(destination).delete();
    }

    private static boolean strongETag(String value) {
        return value != null && !value.isEmpty() && !value.startsWith("W/");
    }

    private static Identity loadIdentity(File dest, boolean resume, String expectedSha256) {
        if (!resume || !dest.isFile() || dest.length() == 0) {
            resumeFile(dest).delete();
            return new Identity();
        }
        Identity identity = readIdentity(dest, expectedSha256);
        if (identity.etag == null && !discardPartial(dest, identity)) {
            Log.w(TAG, "could not discard unidentified partial " + dest);
        }
        return identity;
    }

    private static Identity readIdentity(File dest, String expectedSha256) {
        Identity identity = new Identity();
        try (FileInputStream in = new FileInputStream(resumeFile(dest))) {
            Properties p = new Properties();
            p.load(in);
            String source = p.getProperty("source");
            String etag = p.getProperty("etag");
            String expected = p.getProperty("sha256", "");
            if (source != null && source.startsWith("http") && strongETag(etag)
                    && expected.equals(expectedSha256 == null ? "" : expectedSha256.toLowerCase(java.util.Locale.ROOT))) {
                identity.source = source;
                identity.etag = etag;
            }
        } catch (IOException | IllegalArgumentException ignored) {
        }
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
            marker.delete();
            Log.w(TAG, "cannot persist download validator", e);
        }
    }

    private static Outcome attempt(String url, File destination, boolean resume, Identity identity,
                                   String expectedSha256, java.util.function.BooleanSupplier cancelled,
                                   java.util.function.Consumer<Float> progress) {
        if (isCancelled(cancelled)) return Outcome.CANCELLED;
        HttpURLConnection connection = null;
        long have = resume && url.equals(identity.source) && strongETag(identity.etag) && destination.isFile()
                ? destination.length() : 0;
        try {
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
                return attempt(url, destination, false, identity, expectedSha256, cancelled, progress);
            }
            if (code / 100 != 2) {
                Log.w(TAG, url + " -> HTTP " + code);
                failed(url, "HTTP " + code);
                return code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE
                        ? Outcome.FATAL : Outcome.RETRY;
            }
            boolean partialResponse = code == HttpURLConnection.HTTP_PARTIAL;
            String contentRange = connection.getHeaderField("Content-Range");
            if (partialResponse && !rangeStartsAt(contentRange, have)) {
                if (have == 0) {
                    failed(url, "unexpected Content-Range");
                    return Outcome.RETRY;
                }
                connection.disconnect();
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                return attempt(url, destination, false, identity, expectedSha256, cancelled, progress);
            }
            boolean appending = partialResponse && have > 0;
            String etag = connection.getHeaderField("ETag");
            if (appending && (!strongETag(etag) || !etag.equals(identity.etag))) {
                connection.disconnect();
                if (!discardPartial(destination, identity)) return Outcome.RETRY;
                return attempt(url, destination, false, identity, expectedSha256, cancelled, progress);
            }
            if (!appending) have = 0;
            long length = connection.getContentLengthLong();
            long total = partialResponse ? rangeTotal(contentRange) : -1;
            if (total < 0) total = length < 0 ? -1 : length + have;
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            long written = have;
            InputStream input = connection.getInputStream();
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(input);
            try (InputStream in = new BufferedInputStream(input, 1 << 16);
                 OutputStream out = new FileOutputStream(destination, appending)) {
                identity.source = url;
                identity.etag = strongETag(etag) ? etag : null;
                saveIdentity(destination, identity, expectedSha256);
                byte[] buffer = new byte[1 << 16];
                long lastReport = 0;
                for (int read = in.read(buffer); read > 0; read = in.read(buffer)) {
                    out.write(buffer, 0, read);
                    written += read;
                    if (isCancelled(cancelled)) return Outcome.CANCELLED;
                    if (progress != null && written - lastReport > (1 << 20)) {
                        lastReport = written;
                        progress.accept(total > 0 ? written / (float) total : -1f);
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

    static boolean rangeStartsAt(String contentRange, long start) {
        if (contentRange == null) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*bytes\\s+(\\d+)-\\d+/(?:\\d+|\\*)\\s*$").matcher(contentRange);
        return m.matches() && Long.parseLong(m.group(1)) == start;
    }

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

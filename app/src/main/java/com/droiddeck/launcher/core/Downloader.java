package com.droiddeck.launcher.core;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class Downloader {
    private static final String TAG = "Downloader";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int STALL_TIMEOUT_MS = 15_000;
    private static final int HTTP_RANGE_NOT_SATISFIABLE = 416;
    private static final int BUFFER_SIZE = 1 << 16;
    private static final int SAME_SOURCE_RETRIES = 2;
    private static final int CHUNK_MAX_RETRIES = 3;
    private static final long MIN_CHUNK_BYTES = 1L << 20;
    private static final long MAX_CHUNK_BYTES = 4L << 20;

    private static final int CHUNK_PENDING = 0;
    private static final int CHUNK_IN_FLIGHT = 1;
    private static final int CHUNK_DONE = 2;

    static volatile long parallelMinBytes = 4L << 20;
    static volatile int parallelWorkers = 8;
    static volatile int maxParallelChunks = 4096;
    static volatile long crawlWarmupMs = 3_000L;
    static volatile long crawlWindowMs = 8_000L;
    static volatile long crawlMinBytesPerSec = 256L * 1024L;
    static volatile long chunkRetryBackoffMs = 200L;
    static volatile long[] recoveryWaitsMs = {2_000L, 5_000L, 10_000L, 20_000L, 30_000L};
    private static final long CHECKPOINT_BYTES = 1L << 20;

    static final AtomicInteger ACTIVE_DOWNLOADS = new AtomicInteger();

    private static final ExecutorService CANCEL_EXECUTOR =
            Executors.newCachedThreadPool(r -> {
                Thread thread = new Thread(r, "download-cancel");
                thread.setDaemon(true);
                return thread;
            });

    private static final ExecutorService RANGE_EXECUTOR = new ThreadPoolExecutor(
            0, 32, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            r -> {
                Thread thread = new Thread(r, "download-range");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());

    static final long ABANDONED_MS = 7L * 24 * 3600_000L;
    private static final ThreadLocal<String> LAST_FAILURE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> LAST_REJECTED = new ThreadLocal<>();

    private Downloader() {}

    public static String lastFailure() {
        return LAST_FAILURE.get();
    }

    /** Whether this thread's last download failed because the original server has no such file or sent one that failed its checksum. */
    public static boolean lastRejected() {
        return Boolean.TRUE.equals(LAST_REJECTED.get());
    }

    /** Whether this thread's last download failed in a way that trying again can fix: not by a bad or missing file or a full disk. */
    public static boolean canContinue(File destination, long size, String expectedSha256) {
        File folder = destination.getParentFile();
        return !lastRejected() && folder != null && folder.getUsableSpace() >= size - completedBytes(destination, expectedSha256);
    }

    /** Deletes what interrupted downloads left in [folder] and nobody continued for a week. */
    public static void sweepAbandoned(File folder) {
        File[] entries = folder.listFiles();
        if (entries == null) return;
        long limit = System.currentTimeMillis() - ABANDONED_MS;
        for (File entry : entries) {
            long touched = entry.lastModified();
            File[] inside = entry.listFiles();
            if (inside != null) for (File file : inside) touched = Math.max(touched, file.lastModified());
            if (touched < limit) FileUtils.delete(entry);
        }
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
        private final Set<HttpURLConnection> connections = ConcurrentHashMap.newKeySet();
        private final Set<InputStream> inputs = ConcurrentHashMap.newKeySet();
        private final java.util.function.BooleanSupplier external;

        public Cancellation() { this(null); }
        public Cancellation(java.util.function.BooleanSupplier external) { this.external = external; }

        public void cancel() {
            cancelled.set(true);
            for (HttpURLConnection active : new ArrayList<>(connections)) {
                disconnectAsync(active);
            }
            for (InputStream activeInput : new ArrayList<>(inputs)) {
                closeAsync(activeInput);
            }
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
            connections.add(active);
            if (getAsBoolean()) disconnectAsync(active);
        }

        private void detach(HttpURLConnection active) { connections.remove(active); }

        private void attach(InputStream active) {
            inputs.add(active);
            if (getAsBoolean()) closeAsync(active);
        }

        private void detach(InputStream active) { inputs.remove(active); }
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
        return downloadFile(url, destination, resume, expectedSha256, cancelled, progress, () -> true);
    }

    /** Once [patient] is false a dropped download fails without waiting for the network, keeping its partial. */
    public static boolean downloadFile(String url, File destination, boolean resume, String expectedSha256,
                                       java.util.function.BooleanSupplier cancelled,
                                       java.util.function.Consumer<Float> progress,
                                       java.util.function.BooleanSupplier patient) {
        if (expectedSha256 != null && !expectedSha256.matches("(?i)[0-9a-f]{64}"))
            throw new IllegalArgumentException("Expected SHA-256 must be 64 hex characters");
        List<String> sources = sources(url, expectedSha256);
        long[] waits = recoveryWaitsMs;
        java.util.function.BooleanSupplier stopWaiting = () -> isCancelled(cancelled) || !patient.getAsBoolean();
        int waited = 0;
        LAST_REJECTED.remove();
        MonotonicProgress reporter = new MonotonicProgress(progress, cancelled);
        long most = resume ? completedBytes(destination, expectedSha256) : 0L;
        while (true) {
            Transfer result = transfer(url, sources, destination, resume, expectedSha256, cancelled, reporter);
            if (result != Transfer.FAILED || !resume) return result == Transfer.DONE;
            long kept = completedBytes(destination, expectedSha256);
            if (kept > most) {
                most = kept;
                waited = 0;
            }
            if (kept > 0L) LAST_REJECTED.remove();
            // Without kept bytes there is nothing to protect, so the caller hears about the failure at once.
            if (kept <= 0L || !patient.getAsBoolean() || waited >= waits.length || !resumeFile(destination).isFile()) return false;
            Log.i(TAG, "waiting " + waits[waited] + " ms to resume " + url + " from " + kept);
            if (!awaitBackoff(waits[waited++], new CountDownLatch(1), new AtomicBoolean(), stopWaiting)) return false;
        }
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
        return transfer(original, sources, destination, resume, expectedSha256, cancelled,
                new MonotonicProgress(progress, cancelled)) == Transfer.DONE;
    }

    private enum Transfer { DONE, FAILED, STOPPED }

    private static boolean finishedEarlier(File destination, String expectedSha256) {
        return expectedSha256 != null && destination.length() > 0L && !resumeFile(destination).exists()
                && destination.isFile() && expectedSha256.equalsIgnoreCase(Hashes.sha256(destination));
    }

    private static Transfer transfer(String original, List<String> sources, File destination, boolean resume,
                                     String expectedSha256, java.util.function.BooleanSupplier cancelled,
                                     MonotonicProgress progressReporter) {
        ACTIVE_DOWNLOADS.incrementAndGet();
        try {
            if (resume && finishedEarlier(destination, expectedSha256)) {
                if (isCancelled(cancelled)) return Transfer.STOPPED;
                LAST_FAILURE.remove();
                progressReporter.complete();
                return Transfer.DONE;
            }
            Identity identity = loadIdentity(destination, resume, expectedSha256);
            LAST_FAILURE.remove();
            boolean hadCrawl = false;
            for (int pass = 0; pass < 2; pass++) {
                List<String> passSources = sources;
                if (identity.source != null && strongETag(identity.etag)
                        && sources.contains(identity.source) && !sources.get(0).equals(identity.source)) {
                    passSources = new ArrayList<>(sources.size());
                    passSources.add(identity.source);
                    for (String s : sources) {
                        if (!s.equals(identity.source)) passSources.add(s);
                    }
                }
                for (int i = 0; i < passSources.size(); i++) {
                    String source = passSources.get(i);
                    if (isCancelled(cancelled)) return Transfer.STOPPED;
                    if (i > 0 || pass > 0) Log.i(TAG, "retrying " + original + " via " + source);
                    int sameSourceRetries = 0;
                    while (true) {
                        // A source that holds a partial is kept even when slow.
                        boolean holdsPartial = source.equals(identity.source) && strongETag(identity.etag);
                        // A fallback that took a partial over must keep up: the source that began it has the same file and may be back.
                        boolean tookOver = resume && expectedSha256 != null && strongETag(identity.etag) && !source.equals(sources.get(0))
                                && sources.contains(identity.begunBy) && !source.equals(identity.begunBy);
                        boolean enforceCrawl = pass == 0 && (tookOver || i < passSources.size() - 1 && !holdsPartial);
                        boolean whole = !resume || destination.length() == 0L;
                        AttemptResult result = attempt(source, destination, resume, identity, expectedSha256,
                                enforceCrawl, tookOver, cancelled, progressReporter);
                        if (result.outcome == Outcome.CANCELLED) return Transfer.STOPPED;
                        if (result.outcome == Outcome.DONE) {
                            if (expectedSha256 != null) {
                                String actualSha256 = result.computedSha256 != null
                                        ? result.computedSha256 : Hashes.sha256(destination);
                                if (isCancelled(cancelled)) return Transfer.STOPPED;
                                if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
                                    Log.w(TAG, "checksum mismatch from " + source + "; trying another source");
                                    failed(source, "checksum mismatch");
                                    if (whole && source.equals(original)) LAST_REJECTED.set(true);
                                    if (!discardPartial(destination, identity)) return Transfer.STOPPED;
                                    break;
                                }
                            }
                            if (isCancelled(cancelled)) return Transfer.STOPPED;
                            resumeFile(destination).delete();
                            resumeTmpFile(destination).delete();
                            LAST_FAILURE.remove();
                            DownloadSource.INSTANCE.succeeded(source);
                            progressReporter.complete();
                            return Transfer.DONE;
                        }
                        if (result.outcome == Outcome.CRAWLING) {
                            hadCrawl = true;
                            if (tookOver) {
                                identity.source = identity.begunBy;
                                saveIdentity(destination, identity, expectedSha256);
                            }
                            break;
                        }
                        if (result.outcome == Outcome.FATAL && source.equals(original)) {
                            LAST_REJECTED.set(true);
                            return Transfer.STOPPED;
                        }
                        if (result.outcome == Outcome.RETRY && sources.size() > 1 && resume
                                && result.progressMade && strongETag(identity.etag)
                                && sameSourceRetries < SAME_SOURCE_RETRIES) {
                            sameSourceRetries++;
                            Log.i(TAG, "resuming " + source + " after transient drop (retry " + sameSourceRetries + ")");
                            continue;
                        }
                        break;
                    }
                }
                if (!hadCrawl) break;
            }
            DownloadSource.INSTANCE.failed();
            return Transfer.FAILED;
        } finally {
            ACTIVE_DOWNLOADS.decrementAndGet();
        }
    }

    private enum Outcome { DONE, RETRY, FATAL, CANCELLED, CRAWLING }

    private static final class AttemptResult {
        final Outcome outcome;
        final boolean progressMade;
        final String computedSha256;

        AttemptResult(Outcome outcome) { this(outcome, false, null); }
        AttemptResult(Outcome outcome, boolean progressMade) { this(outcome, progressMade, null); }
        AttemptResult(Outcome outcome, boolean progressMade, String computedSha256) {
            this.outcome = outcome;
            this.progressMade = progressMade;
            this.computedSha256 = computedSha256;
        }
    }

    private static boolean isCancelled(java.util.function.BooleanSupplier cancelled) {
        return cancelled != null && cancelled.getAsBoolean();
    }

    private static final class Identity {
        String source;
        /** The source whose ETag the partial carries. */
        String begunBy;
        String etag;
        long total = -1L;
        long chunkSize = -1L;
        BitSet doneChunks;
        long[] partialChunks;
    }

    private static File resumeFile(File dest) {
        return new File(dest.getPath() + ".resume.properties");
    }

    private static File resumeTmpFile(File dest) {
        return new File(dest.getPath() + ".resume.properties.tmp");
    }

    private static boolean strongETag(String value) {
        return value != null && !value.isEmpty() && !value.startsWith("W/");
    }

    private static boolean acceptsRanges(HttpURLConnection connection) {
        String value = connection.getHeaderField("Accept-Ranges");
        return value != null && value.toLowerCase(Locale.ROOT).contains("bytes");
    }

    public static long completedBytes(File destination) {
        return completedBytes(destination, null);
    }

    public static long completedBytes(File destination, String expectedSha256) {
        if (destination == null || !destination.isFile()) return 0L;
        long fileLen = destination.length();
        if (fileLen <= 0L) return 0L;
        File marker = resumeFile(destination);
        if (!marker.isFile()) return fileLen;
        try (FileInputStream in = new FileInputStream(marker)) {
            Properties p = new Properties();
            p.load(in);
            String expected = p.getProperty("sha256", "");
            if (!expected.equals(expectedSha256 == null ? "" : expectedSha256.toLowerCase(Locale.ROOT))) return 0L;
            String doneHex = p.getProperty("done");
            if (doneHex == null) return fileLen;
            long total = parseLongOr(p.getProperty("total"), -1L);
            long chunkSize = parseLongOr(p.getProperty("chunkSize"), -1L);
            if (total <= 0L || fileLen != total || chunkSize < MIN_CHUNK_BYTES || chunkSize > MAX_CHUNK_BYTES) {
                return 0L;
            }
            long chunksLong = (total - 1L) / chunkSize + 1L;
            if (chunksLong <= 0L || chunksLong > maxParallelChunks) return 0L;
            BitSet bits = decodeBitSet(doneHex, (int) chunksLong);
            if (bits == null) return 0L;
            long completed = 0L;
            for (int i = bits.nextSetBit(0); i >= 0 && i < (int) chunksLong; i = bits.nextSetBit(i + 1)) {
                completed += chunkLength(i, total, chunkSize);
            }
            long[] partial = decodePartials(p.getProperty("partial"), bits, total, chunkSize);
            for (long bytes : partial) completed += bytes;
            return Math.min(completed, fileLen);
        } catch (IOException | IllegalArgumentException e) {
            return 0L;
        }
    }

    private static Identity loadIdentity(File dest, boolean resume, String expectedSha256) {
        Identity identity = new Identity();
        File marker = resumeFile(dest);
        if (!resume || !dest.isFile() || dest.length() == 0) {
            marker.delete();
            resumeTmpFile(dest).delete();
            return identity;
        }
        try (FileInputStream in = new FileInputStream(marker)) {
            Properties p = new Properties();
            p.load(in);
            String source = p.getProperty("source");
            String etag = p.getProperty("etag");
            String expected = p.getProperty("sha256", "");
            if (source != null && source.startsWith("http") && strongETag(etag)
                    && expected.equals(expectedSha256 == null ? "" : expectedSha256.toLowerCase(Locale.ROOT))) {
                long total = parseLongOr(p.getProperty("total"), -1L);
                long chunkSize = parseLongOr(p.getProperty("chunkSize"), -1L);
                String doneHex = p.getProperty("done");
                if (doneHex != null) {
                    if (expectedSha256 != null && total > 0 && dest.length() == total
                            && chunkSize >= MIN_CHUNK_BYTES && chunkSize <= MAX_CHUNK_BYTES) {
                        long chunksLong = (total - 1L) / chunkSize + 1L;
                        if (chunksLong > 0 && chunksLong <= maxParallelChunks) {
                            BitSet bits = decodeBitSet(doneHex, (int) chunksLong);
                            if (bits != null) {
                                identity.source = source;
                                identity.begunBy = p.getProperty("begunBy", source);
                                identity.etag = etag;
                                identity.total = total;
                                identity.chunkSize = chunkSize;
                                identity.doneChunks = bits;
                                identity.partialChunks = decodePartials(p.getProperty("partial"), bits, total, chunkSize);
                                return identity;
                            }
                        }
                    }
                } else if (total < 0 || dest.length() <= total) {
                    identity.source = source;
                    identity.begunBy = p.getProperty("begunBy", source);
                    identity.etag = etag;
                    if (total > 0) identity.total = total;
                    return identity;
                }
            }
        } catch (IOException | IllegalArgumentException e) {
        }
        if (!discardPartial(dest, identity)) Log.w(TAG, "could not discard unidentified partial " + dest);
        return identity;
    }

    private static long parseLongOr(String value, long fallback) {
        if (value == null || value.isEmpty()) return fallback;
        try { return Long.parseLong(value); } catch (NumberFormatException e) { return fallback; }
    }

    private static int chunkCount(long total, long chunkSize) {
        return (int) ((total - 1L) / chunkSize + 1L);
    }

    private static String encodeBitSet(BitSet bits, int count) {
        int bytes = (count + 7) / 8;
        byte[] raw = new byte[bytes];
        for (int i = bits.nextSetBit(0); i >= 0 && i < count; i = bits.nextSetBit(i + 1)) {
            raw[i / 8] |= (byte) (1 << (i % 8));
        }
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private static BitSet decodeBitSet(String hex, int count) {
        int expectedLen = ((count + 7) / 8) * 2;
        if (hex.length() != expectedLen) return null;
        BitSet bits = new BitSet(count);
        for (int i = 0; i < expectedLen; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            int val = (hi << 4) | lo;
            int base = (i / 2) * 8;
            for (int bit = 0; bit < 8 && base + bit < count; bit++) {
                if ((val & (1 << bit)) != 0) bits.set(base + bit);
            }
        }
        return bits;
    }

    private static String encodePartials(long[] partial, BitSet done) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < partial.length; i++) {
            if (partial[i] <= 0L || done.get(i)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(i).append(':').append(partial[i]);
        }
        return sb.toString();
    }

    private static long[] decodePartials(String value, BitSet done, long total, long chunkSize) {
        long[] partial = new long[chunkCount(total, chunkSize)];
        if (value == null || value.isEmpty()) return partial;
        for (String entry : value.split(",")) {
            int colon = entry.indexOf(':');
            if (colon <= 0) continue;
            long index = parseLongOr(entry.substring(0, colon), -1L);
            long bytes = parseLongOr(entry.substring(colon + 1), -1L);
            if (index < 0L || index >= partial.length || bytes <= 0L || done.get((int) index)) continue;
            if (bytes <= chunkLength((int) index, total, chunkSize)) partial[(int) index] = bytes;
        }
        return partial;
    }

    private static boolean discardPartial(File dest, Identity identity) {
        identity.source = null;
        identity.begunBy = null;
        identity.etag = null;
        identity.total = -1L;
        identity.chunkSize = -1L;
        identity.doneChunks = null;
        identity.partialChunks = null;
        File marker = resumeFile(dest);
        resumeTmpFile(dest).delete();
        return (!dest.exists() || dest.delete()) && (!marker.exists() || marker.delete());
    }

    private static synchronized void saveIdentity(File dest, Identity identity, String expectedSha256, BitSet doneSnapshot) {
        File marker = resumeFile(dest);
        File tmp = resumeTmpFile(dest);
        if (!strongETag(identity.etag)) {
            marker.delete();
            tmp.delete();
            return;
        }
        Properties p = new Properties();
        p.setProperty("source", identity.source);
        p.setProperty("etag", identity.etag);
        if (identity.begunBy != null) p.setProperty("begunBy", identity.begunBy);
        p.setProperty("sha256", expectedSha256 == null ? "" : expectedSha256.toLowerCase(Locale.ROOT));
        if (identity.total > 0) p.setProperty("total", Long.toString(identity.total));
        if (doneSnapshot != null && identity.chunkSize > 0 && identity.total > 0) {
            p.setProperty("chunkSize", Long.toString(identity.chunkSize));
            p.setProperty("done", encodeBitSet(doneSnapshot, chunkCount(identity.total, identity.chunkSize)));
            if (identity.partialChunks != null) p.setProperty("partial", encodePartials(identity.partialChunks, doneSnapshot));
        }
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            p.store(out, "DroidDeck partial download validator");
        } catch (IOException e) {
            tmp.delete();
            Log.w(TAG, "cannot persist download validator", e);
            return;
        }
        if (!tmp.renameTo(marker)) {
            marker.delete();
            if (!tmp.renameTo(marker)) tmp.delete();
        }
    }

    private static void saveIdentity(File dest, Identity identity, String expectedSha256) {
        saveIdentity(dest, identity, expectedSha256, identity.doneChunks);
    }

    private static long chooseChunkSize(long total, int workers) {
        long target = total / Math.max(workers * 2L, 1L);
        long aligned = ((target + 65535L) / 65536L) * 65536L;
        return Math.max(MIN_CHUNK_BYTES, Math.min(MAX_CHUNK_BYTES, aligned));
    }

    private static final class MonotonicProgress {
        private static final float MAX_IN_FLIGHT = 0.9999f;
        private final java.util.function.Consumer<Float> delegate;
        private final java.util.function.BooleanSupplier cancelled;
        private float maxReported = -1f;

        MonotonicProgress(java.util.function.Consumer<Float> delegate,
                          java.util.function.BooleanSupplier cancelled) {
            this.delegate = delegate;
            this.cancelled = cancelled;
        }

        void report(float rawFraction, AtomicBoolean abort) {
            if (delegate == null) return;
            synchronized (this) {
                if ((abort != null && abort.get()) || isCancelled(cancelled)) return;
                if (rawFraction < 0f) {
                    if (maxReported < 0f) delegate.accept(-1f);
                    return;
                }
                float clamped = Math.max(0f, Math.min(MAX_IN_FLIGHT, rawFraction));
                if (clamped <= maxReported) return;
                maxReported = clamped;
                delegate.accept(clamped);
            }
        }

        void complete() {
            if (delegate == null) return;
            synchronized (this) {
                if (isCancelled(cancelled)) return;
                if (maxReported >= 1f) return;
                maxReported = 1f;
                delegate.accept(1f);
            }
        }
    }

    private static final class CrawlWatch {
        private final boolean enabled;
        private final long startNs = System.nanoTime();
        private final long warmupMs = crawlWarmupMs;
        private final long windowMs = crawlWindowMs;
        private final long minBps = crawlMinBytesPerSec;
        private long totalBytes;
        private long windowStartNs;
        private long windowStartBytes;
        private boolean warmed;
        private boolean suspended;
        private boolean passed;

        private final boolean shared;

        /** [shared] also judges a source while other downloads run, by its share of the minimum speed. */
        CrawlWatch(boolean enabled, boolean shared) {
            this.enabled = enabled;
            this.shared = shared;
        }

        synchronized boolean addAndCheck(long bytesRead) {
            totalBytes += bytesRead;
            if (!enabled || passed) return false;
            long now = System.nanoTime();
            if (ACTIVE_DOWNLOADS.get() > 1 && !shared) {
                suspended = true;
                warmed = true;
                windowStartNs = now;
                windowStartBytes = totalBytes;
                return false;
            }
            if (suspended) {
                suspended = false;
                windowStartNs = now;
                windowStartBytes = totalBytes;
                return false;
            }
            long elapsedMs = (now - startNs) / 1_000_000L;
            if (!warmed) {
                if (elapsedMs < warmupMs) return false;
                warmed = true;
                windowStartNs = now;
                windowStartBytes = totalBytes;
                return false;
            }
            long winMs = (now - windowStartNs) / 1_000_000L;
            if (winMs < windowMs) return false;
            long delta = totalBytes - windowStartBytes;
            long bps = (delta * 1000L) / Math.max(winMs, 1L);
            if (bps < minBps / Math.max(1, ACTIVE_DOWNLOADS.get())) return true;
            passed = true;
            return false;
        }
    }

    private static AttemptResult attempt(String url, File destination, boolean resume, Identity identity,
                                         String expectedSha256, boolean enforceCrawl, boolean sharedCrawl,
                                         java.util.function.BooleanSupplier cancelled,
                                         MonotonicProgress progress) {
        if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED);

        // The strong ETag and the final SHA-256 let another source continue the same file.
        boolean continues = identity.source != null && (url.equals(identity.source) || expectedSha256 != null);
        if (resume && expectedSha256 != null && identity.doneChunks != null && continues
                && strongETag(identity.etag) && destination.isFile() && destination.length() == identity.total) {
            int totalChunks = chunkCount(identity.total, identity.chunkSize);
            if (identity.doneChunks.cardinality() >= totalChunks) {
                String actual = Hashes.sha256(destination);
                if (expectedSha256.equalsIgnoreCase(actual)) {
                    return new AttemptResult(Outcome.DONE, false, actual);
                }
                if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
            } else {
                AttemptResult parallelResult = downloadParallel(url, url, destination, identity, expectedSha256,
                        null, null, enforceCrawl, sharedCrawl, cancelled, progress);
                if (parallelResult != null) return parallelResult;
                if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
                return attemptSingleStreamOnly(url, destination, identity, expectedSha256,
                        enforceCrawl, cancelled, progress);
            }
        }

        HttpURLConnection connection = null;
        long have = resume && destination.isFile() && identity.doneChunks == null
                && continues && strongETag(identity.etag) ? destination.length() : 0;
        if (have > 0 && identity.total > 0 && have == identity.total && expectedSha256 != null) {
            String actual = Hashes.sha256(destination);
            if (expectedSha256.equalsIgnoreCase(actual)) {
                return new AttemptResult(Outcome.DONE, false, actual);
            }
            if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
            have = 0;
        }
        try {
            connection = open(url, STALL_TIMEOUT_MS);
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(connection);
            if (have > 0) {
                connection.setRequestProperty("Range", "bytes=" + have + "-");
                connection.setRequestProperty("If-Range", identity.etag);
            }
            int code = connection.getResponseCode();
            if (have > 0 && code == HTTP_RANGE_NOT_SATISFIABLE) {
                disconnectQuietly(connection, cancelled);
                connection = null;
                if (expectedSha256 != null) {
                    String actual = Hashes.sha256(destination);
                    if (expectedSha256.equalsIgnoreCase(actual)) {
                        return new AttemptResult(Outcome.DONE, false, actual);
                    }
                }
                if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
                return attempt(url, destination, false, identity, expectedSha256, enforceCrawl, false, cancelled, progress);
            }
            if (code / 100 != 2) {
                Log.w(TAG, url + " -> HTTP " + code);
                failed(url, "HTTP " + code);
                return new AttemptResult(code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE
                        ? Outcome.FATAL : Outcome.RETRY);
            }
            if (have == 0 && code == HttpURLConnection.HTTP_PARTIAL) {
                Log.w(TAG, url + " -> unsolicited HTTP 206");
                failed(url, "HTTP 206");
                return new AttemptResult(Outcome.RETRY);
            }
            boolean appending = have > 0 && code == HttpURLConnection.HTTP_PARTIAL;
            if (appending && !rangeStartsAt(connection.getHeaderField("Content-Range"), have)) {
                disconnectQuietly(connection, cancelled);
                connection = null;
                if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
                return attempt(url, destination, false, identity, expectedSha256, enforceCrawl, false, cancelled, progress);
            }
            String etag = connection.getHeaderField("ETag");
            if (appending && (!strongETag(etag) || !etag.equals(identity.etag))) {
                disconnectQuietly(connection, cancelled);
                connection = null;
                if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
                return attempt(url, destination, false, identity, expectedSha256, enforceCrawl, false, cancelled, progress);
            }
            if (!appending) {
                if (destination.isFile() || resumeFile(destination).exists() || resumeTmpFile(destination).exists()) {
                    if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
                }
                have = 0;
            }
            long length = connection.getContentLengthLong();
            long total = appending ? rangeTotal(connection.getHeaderField("Content-Range")) : -1;
            if (total < 0) total = length < 0 ? -1 : length + have;
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();

            int workers = parallelWorkers;
            if (!appending && expectedSha256 != null && workers > 1 && total >= parallelMinBytes
                    && acceptsRanges(connection) && strongETag(etag)) {
                String finalUrl = connection.getURL().toString();
                long chunkSize = chooseChunkSize(total, workers);
                long chunksLong = (total - 1L) / chunkSize + 1L;
                if (chunksLong > 1 && chunksLong <= maxParallelChunks) {
                    identity.source = url;
                    identity.etag = etag;
                    identity.begunBy = url;
                    identity.total = total;
                    identity.chunkSize = chunkSize;
                    identity.doneChunks = new BitSet((int) chunksLong);
                    identity.partialChunks = new long[(int) chunksLong];
                    saveIdentity(destination, identity, expectedSha256);
                    InputStream initialStream = connection.getInputStream();
                    HttpURLConnection initialConn = connection;
                    connection = null;
                    AttemptResult parallelResult = downloadParallel(url, finalUrl, destination, identity,
                            expectedSha256, initialConn, initialStream, enforceCrawl, false, cancelled, progress);
                    if (parallelResult != null) return parallelResult;
                    if (!discardPartial(destination, identity)) return new AttemptResult(Outcome.RETRY);
                    return attemptSingleStreamOnly(url, destination, identity, expectedSha256,
                            enforceCrawl, cancelled, progress);
                }
            }

            identity.source = url;
            identity.etag = strongETag(etag) ? etag : null;
            if (have == 0 || identity.begunBy == null) identity.begunBy = url;
            identity.total = total;
            identity.chunkSize = -1L;
            identity.doneChunks = null;
            identity.partialChunks = null;
            saveIdentity(destination, identity, expectedSha256);

            return streamBody(url, connection, destination, have, total, appending, expectedSha256,
                    enforceCrawl, sharedCrawl && appending, cancelled, progress);
        } catch (Exception e) {
            if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED);
            Log.w(TAG, "download " + url, e);
            failed(url, describe(e));
            return new AttemptResult(Outcome.RETRY);
        } finally {
            if (connection != null) {
                if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(connection);
                connection.disconnect();
            }
        }
    }

    private static AttemptResult attemptSingleStreamOnly(String url, File destination, Identity identity,
                                                         String expectedSha256, boolean enforceCrawl,
                                                         java.util.function.BooleanSupplier cancelled,
                                                         MonotonicProgress progress) {
        if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED);
        HttpURLConnection connection = null;
        try {
            connection = open(url, STALL_TIMEOUT_MS);
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(connection);
            int code = connection.getResponseCode();
            if (code / 100 != 2) {
                failed(url, "HTTP " + code);
                return new AttemptResult(code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE
                        ? Outcome.FATAL : Outcome.RETRY);
            }
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                Log.w(TAG, url + " -> unsolicited HTTP 206");
                failed(url, "HTTP 206");
                return new AttemptResult(Outcome.RETRY);
            }
            String etag = connection.getHeaderField("ETag");
            long total = connection.getContentLengthLong();
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            identity.source = url;
            identity.etag = strongETag(etag) ? etag : null;
            identity.begunBy = url;
            identity.total = total;
            identity.chunkSize = -1L;
            identity.doneChunks = null;
            identity.partialChunks = null;
            saveIdentity(destination, identity, expectedSha256);
            return streamBody(url, connection, destination, 0L, total, false, expectedSha256,
                    enforceCrawl, false, cancelled, progress);
        } catch (Exception e) {
            if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED);
            Log.w(TAG, "download " + url, e);
            failed(url, describe(e));
            return new AttemptResult(Outcome.RETRY);
        } finally {
            if (connection != null) {
                if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(connection);
                connection.disconnect();
            }
        }
    }

    private static AttemptResult streamBody(String url, HttpURLConnection connection, File destination,
                                            long have, long total, boolean appending, String expectedSha256,
                                            boolean enforceCrawl, boolean sharedCrawl,
                                            java.util.function.BooleanSupplier cancelled,
                                            MonotonicProgress progress) throws IOException {
        long written = have;
        if (have > 0 && total > 0) progress.report(have / (float) total, null);
        MessageDigest digest = (!appending && expectedSha256 != null) ? sha256Digest() : null;
        CrawlWatch crawl = new CrawlWatch(enforceCrawl, sharedCrawl);
        InputStream input = connection.getInputStream();
        if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(input);
        try (InputStream in = new BufferedInputStream(input, BUFFER_SIZE);
             OutputStream out = new FileOutputStream(destination, appending)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            long lastReport = written;
            for (int read = in.read(buffer); read > 0; read = in.read(buffer)) {
                out.write(buffer, 0, read);
                if (digest != null) digest.update(buffer, 0, read);
                written += read;
                if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED, written > have);
                if (crawl.addAndCheck(read)) {
                    Log.w(TAG, "dropping crawling source " + url);
                    failed(url, "crawling");
                    return new AttemptResult(Outcome.CRAWLING, written > have);
                }
                if (written - lastReport > (1 << 19)) {
                    lastReport = written;
                    progress.report(total > 0 ? written / (float) total : -1f, null);
                }
            }
        } catch (IOException e) {
            if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED, written > have);
            Log.w(TAG, "download " + url, e);
            failed(url, describe(e));
            return new AttemptResult(Outcome.RETRY, written > have);
        } finally {
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(input);
        }
        if (isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED, written > have);
        if (total > 0 && written < total) {
            failed(url, "connection closed after " + written + " of " + total + " bytes");
            return new AttemptResult(Outcome.RETRY, written > have);
        }
        String computed = digest != null ? toHex(digest.digest()) : null;
        return new AttemptResult(Outcome.DONE, written > have, computed);
    }

    private static AttemptResult downloadParallel(String sourceUrl, String initialFinalUrl, File destination,
                                                  Identity identity, String expectedSha256,
                                                  HttpURLConnection initialConn, InputStream initialStream,
                                                  boolean enforceCrawl, boolean sharedCrawl,
                                                  java.util.function.BooleanSupplier cancelled,
                                                  MonotonicProgress progress) {
        long total = identity.total;
        long chunkSize = identity.chunkSize;
        int totalChunks = chunkCount(total, chunkSize);

        try (RandomAccessFile raf = new RandomAccessFile(destination, "rw")) {
            if (raf.length() != total) raf.setLength(total);
        } catch (IOException e) {
            closeQuietly(initialStream);
            disconnectQuietly(initialConn, cancelled);
            failed(sourceUrl, describe(e));
            return new AttemptResult(Outcome.RETRY);
        }

        int[] state = new int[totalChunks];
        long initialDoneBytes = 0L;
        int pendingChunks = 0;
        for (int i = 0; i < totalChunks; i++) {
            if (identity.doneChunks.get(i)) {
                state[i] = CHUNK_DONE;
                initialDoneBytes += chunkLength(i, total, chunkSize);
            } else {
                initialDoneBytes += identity.partialChunks[i];
                pendingChunks++;
            }
        }
        if (pendingChunks == 0) {
            closeQuietly(initialStream);
            disconnectQuietly(initialConn, cancelled);
            return new AttemptResult(Outcome.DONE, false);
        }
        int maxWorkers = Math.min(Math.max(parallelWorkers, 1), pendingChunks);

        final Object queueLock = new Object();
        final AtomicReference<String> activeUrl = new AtomicReference<>(initialFinalUrl);
        final AtomicLong downloaded = new AtomicLong(initialDoneBytes);
        final AtomicLong lastReported = new AtomicLong(initialDoneBytes);
        final AtomicBoolean abort = new AtomicBoolean(false);
        final AtomicBoolean rangeUnsupported = new AtomicBoolean(false);
        final AtomicBoolean rangeAnswered = new AtomicBoolean(false);
        final AtomicBoolean sourceGone = new AtomicBoolean(false);
        final AtomicBoolean crawling = new AtomicBoolean(false);
        final AtomicReference<String> firstError = new AtomicReference<>();
        final CrawlWatch crawl = new CrawlWatch(enforceCrawl, sharedCrawl && initialDoneBytes > 0L);
        final Set<HttpURLConnection> activeConns = ConcurrentHashMap.newKeySet();
        final Set<InputStream> activeStreams = ConcurrentHashMap.newKeySet();
        final CountDownLatch abortLatch = new CountDownLatch(1);
        if (initialConn != null) activeConns.add(initialConn);
        if (initialStream != null) {
            activeStreams.add(initialStream);
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(initialStream);
        }
        final Runnable abortAll = () -> {
            abort.set(true);
            abortLatch.countDown();
            for (HttpURLConnection c : new ArrayList<>(activeConns)) {
                CANCEL_EXECUTOR.execute(() -> { try { c.disconnect(); } catch (RuntimeException ignored) { } });
            }
            for (InputStream s : new ArrayList<>(activeStreams)) {
                CANCEL_EXECUTOR.execute(() -> { try { s.close(); } catch (IOException | IllegalStateException ignored) { } });
            }
        };

        boolean interrupted = false;
        try (RandomAccessFile raf = new RandomAccessFile(destination, "rw");
             FileChannel channel = raf.getChannel()) {

            if (initialDoneBytes > 0) {
                progress.report(initialDoneBytes / (float) total, abort);
            }

            List<Future<?>> futures = new ArrayList<>(maxWorkers);

            for (int w = 0; w < maxWorkers; w++) {
                final boolean isStream0 = (w == 0 && initialConn != null && initialStream != null);
                try {
                    futures.add(RANGE_EXECUTOR.submit(() -> {
                        if (isStream0) {
                            runInitialStreamWorker(sourceUrl, initialConn, initialStream, channel, destination,
                                    identity, expectedSha256, state, queueLock, downloaded,
                                    lastReported, crawl, abort, crawling, activeConns, activeStreams,
                                    abortAll, cancelled, progress);
                        }
                        runRangeWorker(sourceUrl, activeUrl, channel, destination, identity, expectedSha256,
                                state, queueLock, downloaded, lastReported, crawl, abort,
                                abortLatch, rangeUnsupported, rangeAnswered, sourceGone, crawling, firstError, activeConns,
                                activeStreams, abortAll, cancelled, progress);
                    }));
                } catch (RejectedExecutionException e) {
                    if (futures.isEmpty()) return null;
                    break;
                }
            }

            for (Future<?> f : futures) {
                while (true) {
                    try {
                        f.get();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                        abortAll.run();
                    } catch (Exception e) {
                        firstError.compareAndSet(null, describe(e));
                        abortAll.run();
                        break;
                    }
                }
            }
        } catch (IOException e) {
            failed(sourceUrl, describe(e));
            return new AttemptResult(Outcome.RETRY, downloaded.get() > initialDoneBytes);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
            if (initialStream != null && cancelled instanceof Cancellation) {
                ((Cancellation) cancelled).detach(initialStream);
            }
            closeQuietly(initialStream);
            disconnectQuietly(initialConn, cancelled);
        }

        boolean madeProgress = downloaded.get() > initialDoneBytes;
        boolean moved = !sourceUrl.equals(identity.source);
        synchronized (queueLock) {
            if (madeProgress && !rangeUnsupported.get()) identity.source = sourceUrl;
            if (!rangeUnsupported.get()) saveIdentity(destination, identity, expectedSha256, (BitSet) identity.doneChunks.clone());
        }
        if (interrupted || isCancelled(cancelled)) return new AttemptResult(Outcome.CANCELLED, madeProgress);
        if (moved && sourceGone.get()) {
            failed(sourceUrl, "file not found");
            return new AttemptResult(Outcome.RETRY);
        }
        if (rangeUnsupported.get()) return null;
        if (crawling.get()) {
            Log.w(TAG, "dropping crawling source " + sourceUrl);
            failed(sourceUrl, "crawling");
            return new AttemptResult(Outcome.CRAWLING, madeProgress);
        }
        synchronized (queueLock) {
            for (int s : state) {
                if (s != CHUNK_DONE) {
                    if (initialDoneBytes == 0L && !rangeAnswered.get()) return null;
                    failed(sourceUrl, firstError.get() != null ? firstError.get() : "incomplete ranged transfer");
                    return new AttemptResult(Outcome.RETRY, madeProgress);
                }
            }
        }
        return new AttemptResult(Outcome.DONE, madeProgress);
    }

    private static void runInitialStreamWorker(String sourceUrl, HttpURLConnection conn, InputStream rawIn,
                                               FileChannel channel, File destination, Identity identity,
                                               String expectedSha256, int[] state, Object queueLock,
                                               AtomicLong downloaded,
                                               AtomicLong lastReported, CrawlWatch crawl,
                                               AtomicBoolean abort, AtomicBoolean crawling,
                                               Set<HttpURLConnection> activeConns, Set<InputStream> activeStreams,
                                               Runnable abortAll, java.util.function.BooleanSupplier cancelled,
                                               MonotonicProgress progress) {
        long total = identity.total;
        long chunkSize = identity.chunkSize;
        int currentChunk = -1;
        long writtenInCurrent = 0L;
        try (InputStream in = new BufferedInputStream(rawIn, BUFFER_SIZE)) {
            if (abort.get() || isCancelled(cancelled)) {
                if (isCancelled(cancelled)) abortAll.run();
                return;
            }
            byte[] buf = new byte[BUFFER_SIZE];
            int nextIndex = 0;
            while (!abort.get() && !isCancelled(cancelled) && nextIndex < state.length) {
                synchronized (queueLock) {
                    if (state[nextIndex] != CHUNK_PENDING) break;
                    state[nextIndex] = CHUNK_IN_FLIGHT;
                    currentChunk = nextIndex;
                }
                long chunkStart = currentChunk * chunkSize;
                long chunkLen = chunkLength(currentChunk, total, chunkSize);
                long pos = chunkStart;
                long remaining = chunkLen;
                writtenInCurrent = 0L;
                while (remaining > 0 && !abort.get() && !isCancelled(cancelled)) {
                    int want = (int) Math.min(buf.length, remaining);
                    int n = in.read(buf, 0, want);
                    if (n <= 0) throw new IOException("initial stream EOF at offset " + pos);
                    if (abort.get() || isCancelled(cancelled)) {
                        if (isCancelled(cancelled)) abortAll.run();
                        break;
                    }
                    writeFully(channel, buf, n, pos);
                    pos += n;
                    remaining -= n;
                    writtenInCurrent += n;
                    keepChunkBytes(currentChunk, writtenInCurrent, n, identity, destination, expectedSha256, queueLock);
                    long nowBytes = downloaded.addAndGet(n);
                    reportProgress(nowBytes, total, lastReported, progress, abort);
                    if (crawl.addAndCheck(n)) {
                        crawling.set(true);
                        abortAll.run();
                        return;
                    }
                }
                if (remaining == 0 && !abort.get() && !isCancelled(cancelled)) {
                    if (markChunkDone(currentChunk, state, identity, destination, expectedSha256,
                            queueLock, abort, cancelled)) {
                        currentChunk = -1;
                        writtenInCurrent = 0L;
                        nextIndex++;
                    }
                }
            }
        } catch (Exception e) {
            if (!abort.get() && !isCancelled(cancelled)) {
                Log.w(TAG, "initial stream ended early on " + sourceUrl + ": " + describe(e));
            }
        } finally {
            if (currentChunk >= 0) {
                synchronized (queueLock) {
                    if (state[currentChunk] == CHUNK_IN_FLIGHT) state[currentChunk] = CHUNK_PENDING;
                }
            }
            activeStreams.remove(rawIn);
            activeConns.remove(conn);
            if (cancelled instanceof Cancellation) {
                ((Cancellation) cancelled).detach(rawIn);
                ((Cancellation) cancelled).detach(conn);
            }
            try { conn.disconnect(); } catch (RuntimeException ignored) { }
        }
    }

    private static void runRangeWorker(String sourceUrl, AtomicReference<String> activeUrl,
                                       FileChannel channel, File destination, Identity identity,
                                       String expectedSha256, int[] state, Object queueLock,
                                       AtomicLong downloaded,
                                       AtomicLong lastReported, CrawlWatch crawl,
                                       AtomicBoolean abort, CountDownLatch abortLatch,
                                       AtomicBoolean rangeUnsupported, AtomicBoolean rangeAnswered, AtomicBoolean sourceGone,
                                       AtomicBoolean crawling,
                                       AtomicReference<String> firstError,
                                       Set<HttpURLConnection> activeConns, Set<InputStream> activeStreams,
                                       Runnable abortAll, java.util.function.BooleanSupplier cancelled,
                                       MonotonicProgress progress) {
        long total = identity.total;
        long chunkSize = identity.chunkSize;
        byte[] buf = new byte[BUFFER_SIZE];
        while (!abort.get() && !isCancelled(cancelled)) {
            int chunk = claimFromTail(state, queueLock);
            if (chunk < 0) return;

            long start = chunk * chunkSize;
            long len = chunkLength(chunk, total, chunkSize);
            long end = start + len - 1L;
            boolean ok = false;
            boolean skipBackoff = false;

            if (keptBytes(chunk, identity, queueLock) >= len) ok = true;
            for (int retry = 0; !ok && retry <= CHUNK_MAX_RETRIES && !abort.get() && !isCancelled(cancelled); retry++) {
                if (retry > 0 && !skipBackoff) {
                    long delayMs = chunkRetryBackoffMs << (retry - 1);
                    if (delayMs > 0 && !awaitBackoff(delayMs, abortLatch, abort, cancelled)) {
                        if (isCancelled(cancelled)) abortAll.run();
                        break;
                    }
                }
                skipBackoff = false;
                HttpURLConnection conn = null;
                InputStream rawIn = null;
                long kept = keptBytes(chunk, identity, queueLock);
                long from = start + kept;
                String targetUrl = activeUrl.get();
                try {
                    conn = open(targetUrl, STALL_TIMEOUT_MS);
                    activeConns.add(conn);
                    if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(conn);
                    if (abort.get() || isCancelled(cancelled)) {
                        abortAll.run();
                        break;
                    }
                    conn.setRequestProperty("Range", "bytes=" + from + "-" + end);
                    conn.setRequestProperty("If-Range", identity.etag);
                    int code = conn.getResponseCode();
                    if ((code == HttpURLConnection.HTTP_UNAUTHORIZED
                            || code == HttpURLConnection.HTTP_FORBIDDEN
                            || code == HttpURLConnection.HTTP_NOT_FOUND
                            || code == HttpURLConnection.HTTP_GONE)
                            && !targetUrl.equals(sourceUrl)) {
                        // Signed or rotated redirect URLs expire; re-resolve via the original URL.
                        activeUrl.compareAndSet(targetUrl, sourceUrl);
                        skipBackoff = true;
                        continue;
                    }
                    if (code == HttpURLConnection.HTTP_OK
                            || code == HttpURLConnection.HTTP_NOT_FOUND
                            || code == HttpURLConnection.HTTP_GONE
                            || code == HTTP_RANGE_NOT_SATISFIABLE
                            || code == HttpURLConnection.HTTP_PRECON_FAILED) {
                        if (code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE) sourceGone.set(true);
                        rangeUnsupported.set(true);
                        abortAll.run();
                        break;
                    }
                    if (code != HttpURLConnection.HTTP_PARTIAL) {
                        firstError.compareAndSet(null, "HTTP " + code);
                        continue;
                    }
                    String cr = conn.getHeaderField("Content-Range");
                    String etag = conn.getHeaderField("ETag");
                    if (!rangeStartsAt(cr, from) || rangeTotal(cr) != total
                            || (etag != null && !etag.isEmpty() && !etag.equals(identity.etag))) {
                        rangeUnsupported.set(true);
                        abortAll.run();
                        break;
                    }
                    rangeAnswered.set(true);
                    if (targetUrl.equals(sourceUrl)) {
                        String resolved = conn.getURL().toString();
                        if (!resolved.equals(sourceUrl)) activeUrl.compareAndSet(sourceUrl, resolved);
                    }
                    rawIn = conn.getInputStream();
                    activeStreams.add(rawIn);
                    if (cancelled instanceof Cancellation) ((Cancellation) cancelled).attach(rawIn);
                    if (abort.get() || isCancelled(cancelled)) {
                        abortAll.run();
                        break;
                    }
                    try (InputStream in = new BufferedInputStream(rawIn, BUFFER_SIZE)) {
                        long pos = from;
                        long remaining = len - kept;
                        while (remaining > 0 && !abort.get() && !isCancelled(cancelled)) {
                            int want = (int) Math.min(buf.length, remaining);
                            int n = in.read(buf, 0, want);
                            if (n <= 0) throw new IOException("truncated chunk " + chunk + " (" + (pos - start) + "/" + len + ")");
                            if (abort.get() || isCancelled(cancelled)) {
                                if (isCancelled(cancelled)) abortAll.run();
                                break;
                            }
                            writeFully(channel, buf, n, pos);
                            pos += n;
                            remaining -= n;
                            keepChunkBytes(chunk, pos - start, n, identity, destination, expectedSha256, queueLock);
                            long nowBytes = downloaded.addAndGet(n);
                            reportProgress(nowBytes, total, lastReported, progress, abort);
                            if (crawl.addAndCheck(n)) {
                                crawling.set(true);
                                abortAll.run();
                                break;
                            }
                        }
                        if (remaining == 0 && !abort.get() && !isCancelled(cancelled)) {
                            ok = true;
                            break;
                        }
                    }
                } catch (Exception e) {
                    if (!ok && !abort.get() && !isCancelled(cancelled)) {
                        firstError.compareAndSet(null, describe(e));
                    }
                } finally {
                    if (rawIn != null) {
                        activeStreams.remove(rawIn);
                        if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(rawIn);
                        closeQuietly(rawIn);
                    }
                    if (conn != null) {
                        activeConns.remove(conn);
                        if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(conn);
                        try { conn.disconnect(); } catch (RuntimeException ignored) { }
                    }
                }
                if (ok) break;
            }

            if (ok && markChunkDone(chunk, state, identity, destination, expectedSha256,
                    queueLock, abort, cancelled)) {
                continue;
            }
            synchronized (queueLock) {
                if (state[chunk] == CHUNK_IN_FLIGHT) state[chunk] = CHUNK_PENDING;
            }
            if (!abort.get() && !isCancelled(cancelled)) {
                abortAll.run();
            }
            return;
        }
    }

    private static boolean awaitBackoff(long delayMs, CountDownLatch abortLatch, AtomicBoolean abort,
                                        java.util.function.BooleanSupplier cancelled) {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
        while (!abort.get() && !isCancelled(cancelled)) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remainingMs <= 0) return true;
            try {
                if (abortLatch.await(Math.min(remainingMs, 50L), TimeUnit.MILLISECONDS)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static int claimFromTail(int[] state, Object lock) {
        synchronized (lock) {
            for (int i = state.length - 1; i >= 0; i--) {
                if (state[i] == CHUNK_PENDING) {
                    state[i] = CHUNK_IN_FLIGHT;
                    return i;
                }
            }
            return -1;
        }
    }

    private static long keptBytes(int chunk, Identity identity, Object lock) {
        synchronized (lock) {
            return identity.partialChunks[chunk];
        }
    }

    private static void keepChunkBytes(int chunk, long bytes, int added, Identity identity, File destination,
                                       String expectedSha256, Object lock) {
        synchronized (lock) {
            identity.partialChunks[chunk] = bytes;
            if (bytes / CHECKPOINT_BYTES != (bytes - added) / CHECKPOINT_BYTES) {
                saveIdentity(destination, identity, expectedSha256, (BitSet) identity.doneChunks.clone());
            }
        }
    }

    private static boolean markChunkDone(int chunk, int[] state, Identity identity, File destination,
                                         String expectedSha256, Object lock,
                                         AtomicBoolean abort, java.util.function.BooleanSupplier cancelled) {
        synchronized (lock) {
            if (abort.get() || isCancelled(cancelled)) return false;
            state[chunk] = CHUNK_DONE;
            identity.doneChunks.set(chunk);
            saveIdentity(destination, identity, expectedSha256, (BitSet) identity.doneChunks.clone());
            return true;
        }
    }

    private static long chunkLength(int index, long total, long chunkSize) {
        long start = index * chunkSize;
        return Math.min(chunkSize, total - start);
    }

    private static void writeFully(FileChannel channel, byte[] data, int length, long position) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(data, 0, length);
        long pos = position;
        while (bb.hasRemaining()) {
            int n = channel.write(bb, pos);
            if (n <= 0) throw new IOException("short write to FileChannel at " + pos);
            pos += n;
        }
    }

    private static void reportProgress(long nowBytes, long total, AtomicLong lastReported,
                                       MonotonicProgress progress, AtomicBoolean abort) {
        if (total <= 0) return;
        long prev = lastReported.get();
        if (nowBytes - prev >= (1L << 19) && lastReported.compareAndSet(prev, nowBytes)) {
            progress.report(nowBytes / (float) total, abort);
        }
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { return null; }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) try { in.close(); } catch (IOException | RuntimeException ignored) { }
    }

    private static void disconnectQuietly(HttpURLConnection conn, java.util.function.BooleanSupplier cancelled) {
        if (conn != null) {
            if (cancelled instanceof Cancellation) ((Cancellation) cancelled).detach(conn);
            try { conn.disconnect(); } catch (RuntimeException ignored) { }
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

    private static HttpURLConnection open(String url, int readTimeoutMs) throws IOException {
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

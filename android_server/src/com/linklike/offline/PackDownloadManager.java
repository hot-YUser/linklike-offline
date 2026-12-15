package com.linklike.offline;

import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Gigabit-capable multi-segment work-stealing downloader & background SHA-256 verifier.
 *
 * Key optimizations:
 *   - 4 MiB dynamic work-stealing chunks across N parallel HTTP Range workers (default 24)
 *   - Up to 2 active packs pipelined concurrently + 2 dedicated background SHA-256 verifier threads
 *     (zero tail valley between packs and zero network pause during SHA-256 verification)
 *   - 512 KiB in-RAM write buffers using lock-free positioned FileChannel.write() straight to
 *     native internal F2FS/ext4 flash (bypassing Android FUSE overhead)
 *   - Crash-safe .chunks bitmap for zero-loss resume + contiguous .part read-through
 *   - Exact batch byte accounting (batchDoneBytes / batchTotalBytes) & 2-second rolling speed + ETA
 */
public final class PackDownloadManager {
    private static final String TAG = "LinkLikePackDL";
    private static final int CHUNK_SIZE = 4 * 1024 * 1024; // 4 MiB per dynamic chunk
    private static final int WRITE_BUF_SIZE = 512 * 1024;  // 512 KiB buffered positioned write
    private static final int MAX_OVERLAP_PACKS = 4;        // Max packs overlapping during tail drain
    private static final int MAX_CHUNK_RETRIES = 5;
    private static final long STRAGGLER_GRACE_MS = 5500L;
    private static final long STRAGGLER_MIN_BPS = 90_000L; // < ~88 KB/s when aggregate > 1.2 MB/s -> abort & retry

    private static final class SpeedMeter {
        private static final int BUCKETS = 12; // 12 x 250ms = 3.0s smooth rolling window
        private static final long BUCKET_MS = 250L;
        private final long[] bucketIdx = new long[BUCKETS];
        private final long[] bucketBytes = new long[BUCKETS];

        synchronized void addBytes(long n) {
            if (n <= 0) return;
            long b = System.currentTimeMillis() / BUCKET_MS;
            int slot = (int) (b % BUCKETS);
            if (bucketIdx[slot] != b) {
                bucketIdx[slot] = b;
                bucketBytes[slot] = n;
            } else {
                bucketBytes[slot] += n;
            }
        }

        synchronized void reset() {
            for (int i = 0; i < BUCKETS; i++) {
                bucketIdx[i] = 0;
                bucketBytes[i] = 0;
            }
        }

        synchronized double getBytesPerSecond() {
            long nowB = System.currentTimeMillis() / BUCKET_MS;
            long sum = 0L;
            long oldestB = nowB;
            int active = 0;
            for (int i = 0; i < BUCKETS; i++) {
                long b = bucketIdx[i];
                if (b > 0 && nowB - b < BUCKETS) {
                    sum += bucketBytes[i];
                    if (b < oldestB) oldestB = b;
                    active++;
                }
            }
            if (sum <= 0 || active == 0) return 0.0;
            long spanBuckets = Math.max(2L, Math.min(BUCKETS, (nowB - oldestB) + 1L));
            return (sum * 1000.0) / (spanBuckets * BUCKET_MS);
        }
    }

    private static final class ActivePackJob {
        final AssetRouteHandler.PackMeta pm;
        final File dstFile;
        final File partFile;
        final File stateFile;
        final int totalChunks;
        final byte[] chunkStates; // 0=pending, 1=in_flight, 2=done
        final AtomicLong liveDoneBytes = new AtomicLong(0L);
        final AtomicLong verifyDoneBytes = new AtomicLong(0L);
        volatile long contiguousDoneBytes = 0L;
        volatile String state = "downloading"; // downloading | verifying | done | failed
        volatile boolean failed = false;
        volatile String error = "";
        int remainingChunks;
        int nextScanIdx = 0;
        RandomAccessFile raf;
        FileChannel channel;

        ActivePackJob(AssetRouteHandler.PackMeta pm, File dir) throws Exception {
            this.pm = pm;
            this.dstFile = new File(dir, pm.filename);
            this.partFile = new File(dir, pm.filename + ".part");
            this.stateFile = new File(dir, pm.filename + ".chunks");
            this.totalChunks = (int) Math.max(1L, (pm.size + CHUNK_SIZE - 1L) / CHUNK_SIZE);
            this.chunkStates = new byte[this.totalChunks];

            // Load resumable chunk bitmap if matching .part & .chunks exist
            boolean loadedResume = false;
            if (partFile.isFile() && stateFile.isFile() && stateFile.length() == this.totalChunks && partFile.length() <= pm.size) {
                try (FileInputStream fis = new FileInputStream(stateFile)) {
                    int r = fis.read(this.chunkStates);
                    if (r == this.totalChunks) {
                        loadedResume = true;
                        for (int i = 0; i < totalChunks; i++) {
                            if (chunkStates[i] != 2) {
                                chunkStates[i] = 0;
                            } else {
                                long cEnd = Math.min(pm.size, (long) (i + 1) * CHUNK_SIZE);
                                if (partFile.length() < cEnd) {
                                    chunkStates[i] = 0;
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            if (!loadedResume) {
                if (partFile.exists()) partFile.delete();
                if (stateFile.exists()) stateFile.delete();
                for (int i = 0; i < totalChunks; i++) chunkStates[i] = 0;
            }

            long doneBytes = 0L;
            int rem = 0;
            for (int i = 0; i < totalChunks; i++) {
                if (chunkStates[i] == 2) {
                    doneBytes += chunkLength(i);
                } else {
                    rem++;
                }
            }
            this.liveDoneBytes.set(doneBytes);
            this.remainingChunks = rem;
            recomputeContiguous();

            this.raf = new RandomAccessFile(partFile, "rw");
            this.channel = this.raf.getChannel();
            persistState();
        }

        long chunkStart(int idx) {
            return (long) idx * CHUNK_SIZE;
        }

        long chunkLength(int idx) {
            long start = chunkStart(idx);
            return Math.min(CHUNK_SIZE, pm.size - start);
        }

        void recomputeContiguous() {
            int i = 0;
            while (i < totalChunks && chunkStates[i] == 2) i++;
            contiguousDoneBytes = Math.min(pm.size, (long) i * CHUNK_SIZE);
        }

        synchronized void persistState() {
            try (FileOutputStream fos = new FileOutputStream(stateFile)) {
                byte[] copy = new byte[totalChunks];
                for (int i = 0; i < totalChunks; i++) {
                    copy[i] = (chunkStates[i] == 2) ? (byte) 2 : (byte) 0;
                }
                fos.write(copy);
            } catch (Exception ignored) {
            }
        }

        void closeHandles() {
            try {
                if (channel != null) {
                    channel.close();
                    channel = null;
                }
            } catch (Exception ignored) {
            }
            try {
                if (raf != null) {
                    raf.close();
                    raf = null;
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static final class ChunkTask {
        final ActivePackJob job;
        final int chunkIdx;

        ChunkTask(ActivePackJob job, int chunkIdx) {
            this.job = job;
            this.chunkIdx = chunkIdx;
        }
    }

    private final AssetRouteHandler assets;
    private final ConfigStore config;
    private final I18nManager i18n;
    private final File downloadDir;
    private final File legacyExtDir;

    private final Object lock = new Object();
    private final Deque<Integer> queue = new ArrayDeque<>();
    private final List<ActivePackJob> activeJobs = new ArrayList<>();
    private final List<ActivePackJob> verifyingJobs = new ArrayList<>();
    private final Set<Integer> batchPackIds = new LinkedHashSet<>();
    private final Map<Integer, String> packErrors = new HashMap<>();

    private final SpeedMeter speedMeter = new SpeedMeter();
    private final AtomicInteger activeWorkerCount = new AtomicInteger(0);
    private final ExecutorService verifyPool = Executors.newFixedThreadPool(2);

    private volatile boolean cancelRequested = false;
    private volatile boolean userPausedAutoPromote = false;
    private volatile String lastError = "";
    private volatile long sessionGeneration = 0L;
    private int openingPacksCount = 0;

    public PackDownloadManager(AssetRouteHandler assets, ConfigStore config, I18nManager i18n) {
        this.assets = assets;
        this.config = config;
        this.i18n = i18n;
        this.downloadDir = assets.getPrivatePacksDir();
        this.legacyExtDir = assets.getExternalPacksDir();
        if (this.downloadDir != null && !this.downloadDir.exists()) {
            this.downloadDir.mkdirs();
        }
    }

    private String tr(String key, Object... args) {
        return i18n != null ? i18n.t(key, args) : key;
    }

    private boolean isBusyLocked() {
        return openingPacksCount > 0 || !activeJobs.isEmpty() || !verifyingJobs.isEmpty() || !queue.isEmpty();
    }

    private boolean isActiveOrQueuedLocked(int packId) {
        if (queue.contains(packId)) return true;
        for (ActivePackJob j : activeJobs) if (j.pm.id == packId) return true;
        for (ActivePackJob j : verifyingJobs) if (j.pm.id == packId) return true;
        return false;
    }

    public boolean enqueuePack(int packId) {
        synchronized (lock) {
            AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
            if (packId < 0 || packId >= all.length || all[packId] == null) return false;
            AssetRouteHandler.PackMeta pm = all[packId];
            if (assets.findLocalSemanticPack(pm) != null) return true;
            if (!isBusyLocked()) {
                batchPackIds.clear();
                speedMeter.reset();
            }
            batchPackIds.add(packId);
            if (isActiveOrQueuedLocked(packId)) return true;
            packErrors.remove(packId);
            lastError = "";
            cancelRequested = false;
            userPausedAutoPromote = false;
            queue.addLast(packId);
            spawnWorkersLocked();
            return true;
        }
    }

    public int enqueueGroup(String group) {
        synchronized (lock) {
            AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
            if (!isBusyLocked()) {
                batchPackIds.clear();
                speedMeter.reset();
            }
            int added = 0;
            cancelRequested = false;
            userPausedAutoPromote = false;
            lastError = "";
            for (AssetRouteHandler.PackMeta pm : all) {
                if (pm == null) continue;
                boolean match;
                if ("all".equalsIgnoreCase(group)) {
                    match = true;
                } else if ("core_rec".equalsIgnoreCase(group)) {
                    match = pm.coreRecommended;
                } else {
                    match = pm.group.equalsIgnoreCase(group);
                }
                if (!match) continue;
                if (assets.findLocalSemanticPack(pm) != null) continue;
                batchPackIds.add(pm.id);
                if (isActiveOrQueuedLocked(pm.id)) continue;
                packErrors.remove(pm.id);
                queue.addLast(pm.id);
                added++;
            }
            if (added > 0) spawnWorkersLocked();
            return added;
        }
    }

    public boolean enqueueAutoPack(int packId) {
        synchronized (lock) {
            if (userPausedAutoPromote) return false;
            AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
            if (packId < 0 || packId >= all.length || all[packId] == null) return false;
            AssetRouteHandler.PackMeta pm = all[packId];
            if (pm.fileCount < 50) return false; // Never auto-promote sparse large movie packs
            if (assets.findLocalSemanticPack(pm) != null) return false;
            if (isActiveOrQueuedLocked(packId)) return false;
            if (packErrors.containsKey(packId)) return false;
            if (!isBusyLocked()) {
                batchPackIds.clear();
                speedMeter.reset();
            }
            batchPackIds.add(packId);
            cancelRequested = false;
            queue.addFirst(packId);
            spawnWorkersLocked();
            Log.i(TAG, "Auto-promoted burst pack -> " + pm.filename + " (" + pm.fileCount + " files, " + (pm.size / (1024 * 1024)) + " MB)");
            return true;
        }
    }

    public void cancelAll() {
        synchronized (lock) {
            cancelRequested = true;
            userPausedAutoPromote = true;
            sessionGeneration++;
            queue.clear();
            for (ActivePackJob j : activeJobs) {
                j.persistState();
            }
            speedMeter.reset();
            lock.notifyAll();
        }
    }

    public boolean deleteLocalPack(int packId) {
        synchronized (lock) {
            AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
            if (packId < 0 || packId >= all.length || all[packId] == null) return false;
            queue.remove(packId);
            packErrors.remove(packId);
            batchPackIds.remove(packId);
            for (ActivePackJob j : activeJobs) {
                if (j.pm.id == packId) {
                    cancelRequested = true;
                    sessionGeneration++;
                }
            }
            AssetRouteHandler.PackMeta pm = all[packId];
            boolean deleted = false;
            File[] dirs = new File[]{downloadDir, legacyExtDir};
            for (File d : dirs) {
                if (d == null) continue;
                File f = new File(d, pm.filename);
                if (f.isFile() && f.delete()) deleted = true;
                File part = new File(d, pm.filename + ".part");
                if (part.isFile() && part.delete()) deleted = true;
                File st = new File(d, pm.filename + ".chunks");
                if (st.isFile() && st.delete()) deleted = true;
            }
            return deleted;
        }
    }

    public File getReadablePartFile(int packId, long neededEndOffset) {
        if (downloadDir == null || neededEndOffset <= 0) return null;
        synchronized (lock) {
            for (ActivePackJob j : activeJobs) {
                if (j.pm.id == packId && j.contiguousDoneBytes >= neededEndOffset && j.partFile.isFile()) {
                    return j.partFile;
                }
            }
            for (ActivePackJob j : verifyingJobs) {
                if (j.pm.id == packId && j.partFile.isFile() && j.partFile.length() >= neededEndOffset) {
                    return j.partFile;
                }
            }
        }
        return null;
    }

    private void spawnWorkersLocked() {
        int desired = Math.max(4, Math.min(64, config.downloadConcurrency));
        int current = activeWorkerCount.get();
        int toSpawn = Math.max(0, desired - current);
        final long gen = this.sessionGeneration;
        for (int i = 0; i < toSpawn; i++) {
            activeWorkerCount.incrementAndGet();
            Thread t = new Thread(() -> workerLoop(gen), "LinkLike-DL-" + (current + i));
            t.setDaemon(true);
            t.start();
        }
        lock.notifyAll();
    }

    private ChunkTask claimNextChunk(long gen) {
        while (true) {
            AssetRouteHandler.PackMeta packToOpen = null;
            synchronized (lock) {
                if (cancelRequested || gen != sessionGeneration) return null;

                // 1. Claim next pending chunk from any already-active pack (oldest pack first for fast completion)
                for (ActivePackJob job : activeJobs) {
                    if (job.failed) continue;
                    for (int idx = job.nextScanIdx; idx < job.totalChunks; idx++) {
                        if (job.chunkStates[idx] == 0) {
                            job.chunkStates[idx] = 1;
                            job.nextScanIdx = idx + 1;
                            return new ChunkTask(job, idx);
                        }
                    }
                    // Wrap scan in case a retried chunk was reset earlier than nextScanIdx
                    for (int idx = 0; idx < job.nextScanIdx; idx++) {
                        if (job.chunkStates[idx] == 0) {
                            job.chunkStates[idx] = 1;
                            return new ChunkTask(job, idx);
                        }
                    }
                }

                // 2. All currently-open packs have dispatched every chunk (either empty or in tail-drain).
                //    Open the next queued pack immediately with a single opener so idle workers seamlessly
                //    hand off without EVER exiting early or stalling during tail chunks.
                if (openingPacksCount == 0 && activeJobs.size() < MAX_OVERLAP_PACKS && !queue.isEmpty()) {
                    int nextId = queue.removeFirst();
                    AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
                    if (nextId < 0 || nextId >= all.length || all[nextId] == null) continue;
                    AssetRouteHandler.PackMeta pm = all[nextId];
                    if (assets.findLocalSemanticPack(pm) != null) continue;
                    openingPacksCount++;
                    packToOpen = pm;
                } else if (openingPacksCount > 0 || !activeJobs.isEmpty() || !queue.isEmpty()) {
                    // Stay alive while opener resolves 302 or tail chunks finish / retry
                    try {
                        lock.wait(200L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    continue;
                } else {
                    return null;
                }
            }

            // Open job & pre-resolve 302 CDN URL once outside global lock
            if (packToOpen != null) {
                ActivePackJob opened = null;
                String openErr = null;
                try {
                    if (downloadDir == null) throw new Exception(tr("asset.err_download_dir"));
                    if (!downloadDir.exists()) downloadDir.mkdirs();
                    List<String> mirrors = assets.getEffectiveMirrors();
                    if (!mirrors.isEmpty()) {
                        assets.resolveDirectUrl(packToOpen, mirrors.get(0));
                    }
                    opened = new ActivePackJob(packToOpen, downloadDir);
                } catch (Exception e) {
                    openErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    Log.w(TAG, "Failed opening pack job " + packToOpen.filename + ": " + openErr);
                }

                synchronized (lock) {
                    openingPacksCount = Math.max(0, openingPacksCount - 1);
                    if (openErr != null) {
                        packErrors.put(packToOpen.id, openErr);
                        lastError = packToOpen.filename + ": " + openErr;
                        lock.notifyAll();
                        continue;
                    }
                    if (cancelRequested || gen != sessionGeneration) {
                        if (opened != null) opened.closeHandles();
                        lock.notifyAll();
                        return null;
                    }
                    if (opened != null && opened.remainingChunks == 0) {
                        opened.closeHandles();
                        opened.state = "verifying";
                        verifyingJobs.add(opened);
                        final ActivePackJob vJob = opened;
                        verifyPool.execute(() -> verifyAndFinalize(vJob, gen));
                        lock.notifyAll();
                    } else if (opened != null) {
                        activeJobs.add(opened);
                        lock.notifyAll();
                        for (int idx = 0; idx < opened.totalChunks; idx++) {
                            if (opened.chunkStates[idx] == 0) {
                                opened.chunkStates[idx] = 1;
                                opened.nextScanIdx = idx + 1;
                                return new ChunkTask(opened, idx);
                            }
                        }
                    }
                }
            }
        }
    }

    private void workerLoop(long gen) {
        byte[] readBuf = new byte[65536];
        byte[] writeBuf = new byte[WRITE_BUF_SIZE];
        try {
            while (true) {
                ChunkTask task = claimNextChunk(gen);
                if (task == null) break;
                executeChunkTask(task, gen, readBuf, writeBuf);
            }
        } finally {
            int left = activeWorkerCount.decrementAndGet();
            if (left == 0) {
                synchronized (lock) {
                    // Clean up any jobs left over on cancel
                    if (cancelRequested || gen != sessionGeneration) {
                        for (ActivePackJob j : activeJobs) {
                            j.persistState();
                            j.closeHandles();
                        }
                        activeJobs.clear();
                    } else if (!queue.isEmpty()) {
                        // In case new items were enqueued while last worker was exiting
                        spawnWorkersLocked();
                    }
                }
            }
        }
    }

    private void executeChunkTask(ChunkTask task, long gen, byte[] readBuf, byte[] writeBuf) {
        ActivePackJob job = task.job;
        int idx = task.chunkIdx;
        long start = job.chunkStart(idx);
        long len = job.chunkLength(idx);
        long end = start + len - 1L;

        String failReason = "";
        for (int attempt = 1; attempt <= MAX_CHUNK_RETRIES; attempt++) {
            if (cancelRequested || gen != sessionGeneration || job.failed) {
                synchronized (lock) {
                    if (job.chunkStates[idx] == 1) job.chunkStates[idx] = 0;
                }
                return;
            }

            long chunkRecorded = 0L;
            long chunkStartMs = System.currentTimeMillis();
            AssetRouteHandler.RemoteStream rs = assets.openRemoteRangeStream(job.pm, start, end, 10000);
            if (rs == null) {
                failReason = assets.getLastRemoteError();
                if (failReason == null || failReason.isEmpty()) failReason = tr("asset.err_timeout");
                if (attempt >= 2) {
                    for (String m : assets.getEffectiveMirrors()) assets.invalidateDirectUrl(job.pm, m);
                }
                sleepQuietly(250L * attempt);
                continue;
            }

            boolean ok = false;
            try {
                long writePos = start;
                long rem = len;
                int wOff = 0;

                while (rem > 0) {
                    if (cancelRequested || gen != sessionGeneration || job.failed) {
                        rs.abort();
                        job.liveDoneBytes.addAndGet(-chunkRecorded);
                        synchronized (lock) {
                            if (job.chunkStates[idx] == 1) job.chunkStates[idx] = 0;
                            lock.notifyAll();
                        }
                        return;
                    }
                    int toRead = (int) Math.min(readBuf.length, rem);
                    int r = rs.input.read(readBuf, 0, toRead);
                    if (r <= 0) {
                        throw new Exception(tr("asset.err_stream_break", idx));
                    }
                    rem -= r;
                    chunkRecorded += r;
                    job.liveDoneBytes.addAndGet(r);
                    speedMeter.addBytes(r);

                    // Straggler guard: if this single TCP flow gets stuck on a slow CDN route while
                    // aggregate throughput is healthy, abort & reconnect a fresh socket immediately.
                    if (attempt < MAX_CHUNK_RETRIES && rem > 262144L) {
                        long elapsed = System.currentTimeMillis() - chunkStartMs;
                        if (elapsed > STRAGGLER_GRACE_MS) {
                            long chunkBps = (chunkRecorded * 1000L) / elapsed;
                            if (chunkBps < STRAGGLER_MIN_BPS && speedMeter.getBytesPerSecond() > 1_200_000.0) {
                                throw new Exception(tr("asset.err_slow_retry", idx));
                            }
                        }
                    }

                    int srcOff = 0;
                    while (srcOff < r) {
                        int space = WRITE_BUF_SIZE - wOff;
                        int copy = Math.min(space, r - srcOff);
                        System.arraycopy(readBuf, srcOff, writeBuf, wOff, copy);
                        wOff += copy;
                        srcOff += copy;
                        if (wOff == WRITE_BUF_SIZE) {
                            writeFully(job.channel, writeBuf, wOff, writePos);
                            writePos += wOff;
                            wOff = 0;
                        }
                    }
                }
                if (wOff > 0) {
                    writeFully(job.channel, writeBuf, wOff, writePos);
                }
                ok = true;
            } catch (Exception e) {
                failReason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                job.liveDoneBytes.addAndGet(-chunkRecorded);
            } finally {
                if (ok) rs.close();
                else rs.abort();
            }

            if (ok) {
                boolean readyToVerify = false;
                synchronized (lock) {
                    job.chunkStates[idx] = 2;
                    job.remainingChunks--;
                    job.recomputeContiguous();
                    // Persist chunk bitmap every 4 completed chunks or on completion
                    if (job.remainingChunks == 0 || (job.remainingChunks & 3) == 0) {
                        job.persistState();
                    }
                    if (job.remainingChunks == 0) {
                        activeJobs.remove(job);
                        job.closeHandles();
                        job.state = "verifying";
                        verifyingJobs.add(job);
                        readyToVerify = true;
                        lock.notifyAll();
                    }
                }
                if (readyToVerify) {
                    verifyPool.execute(() -> verifyAndFinalize(job, gen));
                }
                return;
            }

            if (attempt >= 2) {
                for (String m : assets.getEffectiveMirrors()) assets.invalidateDirectUrl(job.pm, m);
            }
            sleepQuietly(300L * attempt);
        }

        // All retries exhausted for this chunk -> fail pack cleanly
        synchronized (lock) {
            if (job.chunkStates[idx] == 1) job.chunkStates[idx] = 0;
            job.persistState();
            if (!job.failed) {
                job.failed = true;
                job.state = "failed";
                job.error = failReason.isEmpty() ? tr("asset.err_timeout_retry") : failReason;
                activeJobs.remove(job);
                job.closeHandles();
                packErrors.put(job.pm.id, job.error);
                lastError = job.pm.filename + ": " + job.error;
                Log.w(TAG, "Pack download failed (" + job.pm.filename + "): " + job.error);
            }
            lock.notifyAll();
        }
    }

    private void writeFully(FileChannel ch, byte[] data, int len, long pos) throws Exception {
        ByteBuffer bb = ByteBuffer.wrap(data, 0, len);
        long curPos = pos;
        while (bb.hasRemaining()) {
            int w = ch.write(bb, curPos);
            if (w <= 0) throw new Exception(tr("asset.err_disk_write"));
            curPos += w;
        }
    }

    private void verifyAndFinalize(ActivePackJob job, long gen) {
        try {
            if (job.pm.sha256 != null && job.pm.sha256.length() == 64) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[1024 * 1024]; // 1 MiB read buffer for fast SHA-256
                long verified = 0L;
                try (FileInputStream fis = new FileInputStream(job.partFile)) {
                    int r;
                    while ((r = fis.read(buf)) > 0) {
                        if (cancelRequested || gen != sessionGeneration) return;
                        md.update(buf, 0, r);
                        verified += r;
                        job.verifyDoneBytes.set(verified);
                    }
                }
                byte[] digest = md.digest();
                StringBuilder sb = new StringBuilder(64);
                for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
                if (!job.pm.sha256.equalsIgnoreCase(sb.toString())) {
                    job.partFile.delete();
                    job.stateFile.delete();
                    throw new Exception(tr("asset.err_sha256"));
                }
            }
            if (job.dstFile.exists()) job.dstFile.delete();
            if (!job.partFile.renameTo(job.dstFile)) {
                throw new Exception(tr("asset.err_move_final", job.dstFile.getName()));
            }
            if (job.stateFile.exists()) job.stateFile.delete();
            job.state = "done";
            Log.i(TAG, "Downloaded & verified semantic pack: " + job.pm.filename + " (" + job.pm.size + " B)");
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            Log.w(TAG, "Verify failed (" + job.pm.filename + "): " + msg);
            synchronized (lock) {
                packErrors.put(job.pm.id, msg);
                lastError = job.pm.filename + ": " + msg;
            }
        } finally {
            synchronized (lock) {
                verifyingJobs.remove(job);
                lock.notifyAll();
            }
        }
    }

    private long readSavedPartialBytes(AssetRouteHandler.PackMeta pm) {
        if (downloadDir == null || pm == null) return 0L;
        File part = new File(downloadDir, pm.filename + ".part");
        File state = new File(downloadDir, pm.filename + ".chunks");
        if (!part.isFile()) return 0L;
        int totalChunks = (int) Math.max(1L, (pm.size + CHUNK_SIZE - 1L) / CHUNK_SIZE);
        if (state.isFile() && state.length() == totalChunks) {
            byte[] buf = new byte[totalChunks];
            try (FileInputStream fis = new FileInputStream(state)) {
                if (fis.read(buf) == totalChunks) {
                    long done = 0L;
                    for (int i = 0; i < totalChunks; i++) {
                        if (buf[i] == 2) {
                            long start = (long) i * CHUNK_SIZE;
                            done += Math.min(CHUNK_SIZE, pm.size - start);
                        }
                    }
                    return Math.min(pm.size, done);
                }
            } catch (Exception ignored) {
            }
        }
        return Math.min(pm.size, part.length());
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    public JSONObject buildPacksStatusJson() throws Exception {
        synchronized (lock) {
            AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
            Map<Integer, ActivePackJob> activeMap = new HashMap<>();
            for (ActivePackJob j : activeJobs) activeMap.put(j.pm.id, j);
            Map<Integer, ActivePackJob> verifyMap = new HashMap<>();
            for (ActivePackJob j : verifyingJobs) verifyMap.put(j.pm.id, j);

            boolean busy = isBusyLocked();
            String overallState = !activeJobs.isEmpty() ? "downloading" : (!verifyingJobs.isEmpty() ? "verifying" : "idle");
            double speedBps = !activeJobs.isEmpty() ? speedMeter.getBytesPerSecond() : 0.0;

            int installedCount = 0;
            long installedBytes = 0L;
            long effectiveBytes = 0L;
            long totalBytes = 0L;
            long coreRecBytes = 0L;
            int coreRecCount = 0;

            int batchTotalCount = batchPackIds.size();
            int batchDoneCount = 0;
            long batchTotalBytes = 0L;
            long batchDoneBytes = 0L;

            JSONArray arr = new JSONArray();
            for (AssetRouteHandler.PackMeta pm : all) {
                if (pm == null) continue;
                totalBytes += pm.size;
                if (pm.coreRecommended) {
                    coreRecBytes += pm.size;
                    coreRecCount++;
                }

                File local = assets.findLocalSemanticPack(pm);
                ActivePackJob aj = activeMap.get(pm.id);
                ActivePackJob vj = verifyMap.get(pm.id);
                boolean deletable = (downloadDir != null && new File(downloadDir, pm.filename).isFile())
                    || (legacyExtDir != null && new File(legacyExtDir, pm.filename).isFile());

                String status;
                long doneBytes;
                if (local != null) {
                    status = "installed";
                    doneBytes = pm.size;
                    installedCount++;
                    installedBytes += pm.size;
                } else if (aj != null) {
                    status = "downloading";
                    doneBytes = Math.min(pm.size, Math.max(0L, aj.liveDoneBytes.get()));
                } else if (vj != null) {
                    status = "verifying";
                    doneBytes = pm.size;
                } else if (queue.contains(pm.id)) {
                    status = "queued";
                    doneBytes = readSavedPartialBytes(pm);
                } else {
                    long partial = readSavedPartialBytes(pm);
                    if (partial > 0) {
                        status = "partial";
                        doneBytes = partial;
                    } else {
                        status = "remote";
                        doneBytes = 0L;
                    }
                }
                effectiveBytes += doneBytes;

                if (batchPackIds.contains(pm.id)) {
                    batchTotalBytes += pm.size;
                    batchDoneBytes += doneBytes;
                    if (local != null) batchDoneCount++;
                }

                double pct = pm.size > 0 ? Math.min(100.0, (doneBytes * 100.0) / pm.size) : 0.0;
                JSONObject po = new JSONObject();
                po.put("id", pm.id);
                po.put("filename", pm.filename);
                po.put("group", pm.group);
                po.put("group_label", i18n != null ? i18n.packGroupLabel(pm.group, pm.groupLabel) : pm.groupLabel);
                po.put("title", i18n != null ? i18n.packTitle(pm) : pm.title);
                po.put("core_recommended", pm.coreRecommended);
                po.put("file_count", pm.fileCount);
                po.put("size", pm.size);
                po.put("done_bytes", doneBytes);
                po.put("pct", Math.round(pct * 10.0) / 10.0);
                po.put("status", status);
                po.put("deletable", deletable);
                String err = packErrors.get(pm.id);
                if (err != null && !err.isEmpty()) po.put("error", err);
                arr.put(po);
            }

            // Build active_packs list for multi-pack live breakdown
            JSONArray activeArr = new JSONArray();
            for (ActivePackJob j : activeJobs) {
                long d = Math.min(j.pm.size, Math.max(0L, j.liveDoneBytes.get()));
                JSONObject o = new JSONObject();
                o.put("id", j.pm.id);
                o.put("title", i18n != null ? i18n.packTitle(j.pm) : j.pm.title);
                o.put("filename", j.pm.filename);
                o.put("state", "downloading");
                o.put("done", d);
                o.put("total", j.pm.size);
                o.put("pct", j.pm.size > 0 ? Math.round(Math.min(100.0, (d * 100.0) / j.pm.size) * 10.0) / 10.0 : 0.0);
                activeArr.put(o);
            }
            for (ActivePackJob j : verifyingJobs) {
                long vd = Math.min(j.pm.size, Math.max(0L, j.verifyDoneBytes.get()));
                JSONObject o = new JSONObject();
                o.put("id", j.pm.id);
                o.put("title", i18n != null ? i18n.packTitle(j.pm) : j.pm.title);
                o.put("filename", j.pm.filename);
                o.put("state", "verifying");
                o.put("done", vd);
                o.put("total", j.pm.size);
                o.put("pct", j.pm.size > 0 ? Math.round(Math.min(100.0, (vd * 100.0) / j.pm.size) * 10.0) / 10.0 : 0.0);
                activeArr.put(o);
            }

            long remBytes = Math.max(0L, batchTotalBytes - batchDoneBytes);
            long etaSec = (speedBps > 10240.0 && remBytes > 0) ? Math.round(remBytes / speedBps) : -1L;

            JSONObject out = new JSONObject();
            out.put("is_busy", busy);
            out.put("active_state", overallState);
            out.put("concurrency", config.downloadConcurrency);
            out.put("active_workers", activeWorkerCount.get());
            out.put("speed_bps", speedBps);
            out.put("queue_count", queue.size());

            out.put("batch_total_count", batchTotalCount);
            out.put("batch_done_count", batchDoneCount);
            out.put("batch_total_bytes", batchTotalBytes);
            out.put("batch_done_bytes", Math.min(batchTotalBytes, batchDoneBytes));
            out.put("batch_eta_sec", etaSec);
            out.put("active_packs", activeArr);

            // Backward-compatible summary fields
            out.put("active_pack_id", !activeJobs.isEmpty() ? activeJobs.get(0).pm.id : (!verifyingJobs.isEmpty() ? verifyingJobs.get(0).pm.id : -1));
            out.put("active_done", Math.min(batchTotalBytes, batchDoneBytes));
            out.put("active_total", batchTotalBytes);
            out.put("active_speed_bps", speedBps);

            out.put("last_error", lastError);
            out.put("remote_hits", assets.getRemoteHitCount());
            out.put("remote_bytes", assets.getRemoteBytesDownloaded());
            out.put("last_remote_error", assets.getLastRemoteError());
            out.put("status_summary", assets.getStatusSummary());

            out.put("installed_count", installedCount);
            out.put("total_count", all.length);
            out.put("installed_bytes", installedBytes);
            out.put("effective_bytes", Math.min(totalBytes, effectiveBytes));
            out.put("total_bytes", totalBytes);
            out.put("core_rec_bytes", coreRecBytes);
            out.put("core_rec_count", coreRecCount);
            out.put("packs", arr);
            return out;
        }
    }
}

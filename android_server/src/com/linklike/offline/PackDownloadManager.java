package com.linklike.offline;

import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Background resumable downloader & SHA-256 verifier for semantic .llpack bundles.
 * Stores downloaded packs in App-private files/offline_packs/ so zero extra Android storage
 * permissions are required, while seamlessly switching AssetRouteHandler to 100% local serving.
 */
public final class PackDownloadManager {
    private static final String TAG = "LinkLikePackDL";

    private final AssetRouteHandler assets;
    private final File downloadDir;

    private final Deque<Integer> queue = new ArrayDeque<>();
    private final Map<Integer, String> packErrors = new HashMap<>();
    private Thread workerThread;

    private volatile int activePackId = -1;
    private volatile long activeDoneBytes = 0L;
    private volatile long activeTotalBytes = 0L;
    private volatile double activeSpeedBps = 0.0;
    private volatile String activeState = "idle"; // idle | downloading | verifying
    private volatile String lastError = "";
    private volatile boolean cancelRequested = false;
    private volatile boolean userPausedAutoPromote = false;

    public PackDownloadManager(AssetRouteHandler assets) {
        this.assets = assets;
        this.downloadDir = assets.getPrivatePacksDir();
        if (this.downloadDir != null && !this.downloadDir.exists()) {
            this.downloadDir.mkdirs();
        }
    }

    public synchronized boolean enqueuePack(int packId) {
        AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
        if (packId < 0 || packId >= all.length || all[packId] == null) return false;
        AssetRouteHandler.PackMeta pm = all[packId];
        if (assets.findLocalSemanticPack(pm) != null) return true;
        if (activePackId == packId || queue.contains(packId)) return true;
        packErrors.remove(packId);
        lastError = "";
        cancelRequested = false;
        userPausedAutoPromote = false;
        queue.addLast(packId);
        ensureWorkerStartedLocked();
        return true;
    }

    /**
     * Auto-promotes a multi-file semantic pack into a single high-speed sequential stream when
     * AssetRouteHandler detects a burst of small Range requests (e.g. 5,265 stickers or 1,514 boot files).
     */
    public synchronized boolean enqueueAutoPack(int packId) {
        if (userPausedAutoPromote) return false;
        AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
        if (packId < 0 || packId >= all.length || all[packId] == null) return false;
        AssetRouteHandler.PackMeta pm = all[packId];
        if (pm.fileCount < 50) return false; // Never auto-promote sparse large video packs
        if (assets.findLocalSemanticPack(pm) != null) return false;
        if (activePackId == packId || queue.contains(packId)) return false;
        if (packErrors.containsKey(packId)) return false;
        cancelRequested = false;
        queue.addFirst(packId); // Prioritize the pack the user's active screen is waiting on
        ensureWorkerStartedLocked();
        Log.i(TAG, "Auto-promoted burst pack -> " + pm.filename + " (" + pm.fileCount + " files, " + (pm.size / (1024 * 1024)) + " MiB)");
        return true;
    }

    /**
     * Returns the in-progress .part file if it already contains contiguous bytes [0..neededEndOffset)
     * written sequentially by the active downloader, enabling instant local read-through.
     */
    public File getReadablePartFile(int packId, long neededEndOffset) {
        if (downloadDir == null || neededEndOffset <= 0) return null;
        if (activePackId != packId) return null;
        String st = activeState;
        if (!"downloading".equals(st) && !"verifying".equals(st)) return null;
        if (activeDoneBytes < neededEndOffset) return null;
        AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
        if (packId < 0 || packId >= all.length || all[packId] == null) return null;
        File part = new File(downloadDir, all[packId].filename + ".part");
        if (part.isFile() && part.canRead() && part.length() >= neededEndOffset) {
            return part;
        }
        return null;
    }

    public synchronized int enqueueGroup(String group) {
        AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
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
            if (activePackId == pm.id || queue.contains(pm.id)) continue;
            packErrors.remove(pm.id);
            queue.addLast(pm.id);
            added++;
        }
        if (added > 0) ensureWorkerStartedLocked();
        return added;
    }

    public synchronized void cancelAll() {
        cancelRequested = true;
        userPausedAutoPromote = true;
        queue.clear();
    }

    public synchronized boolean deleteLocalPack(int packId) {
        AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
        if (packId < 0 || packId >= all.length || all[packId] == null) return false;
        if (activePackId == packId) {
            cancelRequested = true;
        }
        queue.remove(packId);
        packErrors.remove(packId);
        if (downloadDir == null) return false;
        AssetRouteHandler.PackMeta pm = all[packId];
        boolean deleted = false;
        File f = new File(downloadDir, pm.filename);
        if (f.isFile() && f.delete()) deleted = true;
        File part = new File(downloadDir, pm.filename + ".part");
        if (part.isFile() && part.delete()) deleted = true;
        return deleted;
    }

    private void ensureWorkerStartedLocked() {
        if (workerThread != null && workerThread.isAlive()) return;
        workerThread = new Thread(this::workerLoop, "LinkLike-PackDL");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    private void workerLoop() {
        while (true) {
            int nextId;
            synchronized (this) {
                if (cancelRequested || queue.isEmpty()) {
                    activePackId = -1;
                    activeDoneBytes = 0L;
                    activeTotalBytes = 0L;
                    activeSpeedBps = 0.0;
                    activeState = "idle";
                    return;
                }
                nextId = queue.removeFirst();
                activePackId = nextId;
            }

            AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
            if (nextId < 0 || nextId >= all.length || all[nextId] == null) continue;
            AssetRouteHandler.PackMeta pm = all[nextId];

            try {
                downloadAndVerifyPack(pm);
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                Log.w(TAG, "Pack download failed (" + pm.filename + "): " + msg);
                synchronized (this) {
                    packErrors.put(pm.id, msg);
                    lastError = pm.filename + ": " + msg;
                }
            } finally {
                synchronized (this) {
                    activePackId = -1;
                    activeSpeedBps = 0.0;
                    if (queue.isEmpty() || cancelRequested) {
                        activeState = "idle";
                    }
                }
            }
        }
    }

    private void downloadAndVerifyPack(AssetRouteHandler.PackMeta pm) throws Exception {
        if (downloadDir == null) throw new Exception("找不到可用的本機儲存目錄");
        if (!downloadDir.exists()) downloadDir.mkdirs();

        if (assets.findLocalSemanticPack(pm) != null) return;

        File dst = new File(downloadDir, pm.filename);
        File part = new File(downloadDir, pm.filename + ".part");
        long existing = part.isFile() ? part.length() : 0L;
        if (existing > pm.size) {
            part.delete();
            existing = 0L;
        }

        activeTotalBytes = pm.size;
        activeDoneBytes = existing;
        activeSpeedBps = 0.0;

        if (existing < pm.size) {
            activeState = "downloading";
            AssetRouteHandler.RemoteStream rs = assets.openRemoteRangeStream(pm, existing, pm.size - 1, 30000);
            if (rs == null) {
                String reason = assets.getLastRemoteError();
                throw new Exception(reason != null && !reason.isEmpty() ? reason : "遠端連線失敗");
            }
            boolean ok = false;
            try (RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
                raf.seek(existing);
                byte[] buf = new byte[65536];
                long done = existing;
                long windowStart = System.currentTimeMillis();
                long windowBytes = 0L;

                while (done < pm.size) {
                    if (cancelRequested) {
                        rs.abort();
                        return;
                    }
                    int toRead = (int) Math.min(buf.length, pm.size - done);
                    int r = rs.input.read(buf, 0, toRead);
                    if (r <= 0) {
                        throw new Exception("串流提前中斷（已載 " + (done / (1024 * 1024)) + " MiB）");
                    }
                    raf.write(buf, 0, r);
                    done += r;
                    windowBytes += r;
                    activeDoneBytes = done;

                    long now = System.currentTimeMillis();
                    long dt = now - windowStart;
                    if (dt >= 500L) {
                        double inst = (windowBytes * 1000.0) / dt;
                        activeSpeedBps = activeSpeedBps <= 0.0 ? inst : (activeSpeedBps * 0.6 + inst * 0.4);
                        windowStart = now;
                        windowBytes = 0L;
                    }
                }
                ok = true;
            } finally {
                if (ok) rs.close();
                else rs.abort();
            }
        }

        if (cancelRequested) return;

        // Verify exact SHA-256 digest when present in manifest
        if (pm.sha256 != null && pm.sha256.length() == 64) {
            activeState = "verifying";
            activeSpeedBps = 0.0;
            String actual = computeSha256(part);
            if (cancelRequested) return;
            if (!pm.sha256.equalsIgnoreCase(actual)) {
                part.delete();
                throw new Exception("SHA-256 校驗失敗，已清除損毀暫存檔");
            }
        }

        if (dst.exists()) dst.delete();
        if (!part.renameTo(dst)) {
            throw new Exception("無法寫入最終檔案 " + dst.getName());
        }
        Log.i(TAG, "Downloaded & verified semantic pack: " + pm.filename + " (" + pm.size + " B)");
    }

    private String computeSha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[262144];
        try (FileInputStream fis = new FileInputStream(f)) {
            int r;
            while ((r = fis.read(buf)) > 0) {
                if (cancelRequested) return "";
                md.update(buf, 0, r);
            }
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    public synchronized JSONObject buildPacksStatusJson() throws Exception {
        AssetRouteHandler.PackMeta[] all = assets.getSemanticPacks();
        JSONObject out = new JSONObject();
        out.put("active_pack_id", activePackId);
        out.put("active_state", activeState);
        out.put("active_done", activeDoneBytes);
        out.put("active_total", activeTotalBytes);
        out.put("active_speed_bps", activeSpeedBps);
        out.put("queue_count", queue.size());
        out.put("last_error", lastError);
        out.put("remote_hits", assets.getRemoteHitCount());
        out.put("remote_bytes", assets.getRemoteBytesDownloaded());
        out.put("last_remote_error", assets.getLastRemoteError());
        out.put("status_summary", assets.getStatusSummary());

        int installedCount = 0;
        long installedBytes = 0L;
        long totalBytes = 0L;
        long coreRecBytes = 0L;
        JSONArray arr = new JSONArray();

        for (AssetRouteHandler.PackMeta pm : all) {
            if (pm == null) continue;
            totalBytes += pm.size;
            if (pm.coreRecommended) coreRecBytes += pm.size;

            File local = assets.findLocalSemanticPack(pm);
            File part = downloadDir != null ? new File(downloadDir, pm.filename + ".part") : null;
            long partLen = (part != null && part.isFile()) ? part.length() : 0L;
            boolean deletable = downloadDir != null && new File(downloadDir, pm.filename).isFile();

            String status;
            if (local != null) {
                status = "installed";
                installedCount++;
                installedBytes += pm.size;
            } else if (activePackId == pm.id) {
                status = activeState;
            } else if (queue.contains(pm.id)) {
                status = "queued";
            } else if (partLen > 0) {
                status = "partial";
            } else {
                status = "remote";
            }

            JSONObject po = new JSONObject();
            po.put("id", pm.id);
            po.put("filename", pm.filename);
            po.put("group", pm.group);
            po.put("group_label", pm.groupLabel);
            po.put("title", pm.title);
            po.put("core_recommended", pm.coreRecommended);
            po.put("file_count", pm.fileCount);
            po.put("size", pm.size);
            po.put("status", status);
            po.put("part_bytes", partLen);
            po.put("deletable", deletable);
            String err = packErrors.get(pm.id);
            if (err != null && !err.isEmpty()) po.put("error", err);
            arr.put(po);
        }

        out.put("installed_count", installedCount);
        out.put("total_count", all.length);
        out.put("installed_bytes", installedBytes);
        out.put("total_bytes", totalBytes);
        out.put("core_rec_bytes", coreRecBytes);
        out.put("packs", arr);
        return out;
    }
}

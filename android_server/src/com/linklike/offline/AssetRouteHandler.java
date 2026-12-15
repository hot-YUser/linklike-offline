package com.linklike.offline;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified multi-source asset router serving /android/{xx}/{name} and /raw/{xx}/{name}:
 *   1. Local semantic .llpack bundles (App-private offline_packs/ or public Download/LinkLikeOffline/)
 *   2. Local legacy 8-volume .llpack bundles (assets.idx + assets_00..07.llpack)
 *   3. Mode B: LAN static asset server (lan_asset_server.py)
 *   4. Mode C: Scattered public rawDir (validated against expected index length)
 *   5. Mode R: On-demand Remote HTTP Range over semantic .llpack mirrors (zero-wait play-while-downloading)
 *
 * NOTE: Never serve Unity's own writable download destination (externalBaseDir/D/) back over HTTP,
 * because Unity streams/retries directly into files/D/ and partial/404 remnants there would otherwise
 * create a permanent self-poisoning retry loop.
 */
public final class AssetRouteHandler {
    private static final String TAG = "LinkLikeAsset";
    private static final int ENTRY_SIZE = 44; // 26B name + 2B vol + 8B offset + 8B length
    private static final long REDIRECT_TTL_MS = 30L * 60L * 1000L; // 30 min (GitHub signed CDN URL TTL is ~60 min)
    private static final String USER_AGENT = "LinkLikeOffline/6.5.4";

    public static final class PackMeta {
        public final int id;
        public final String filename;
        public final String bucket;
        public final String group;
        public final String groupLabel;
        public final String title;
        public final boolean coreRecommended;
        public final int fileCount;
        public final long size;
        public final String sha256;

        public PackMeta(int id, String filename, String bucket, String group, String groupLabel,
                        String title, boolean coreRecommended, int fileCount, long size, String sha256) {
            this.id = id;
            this.filename = filename;
            this.bucket = bucket;
            this.group = group;
            this.groupLabel = groupLabel;
            this.title = title;
            this.coreRecommended = coreRecommended;
            this.fileCount = fileCount;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    private static final class ResolvedUrl {
        final String url;
        final long expiresAtMs;

        ResolvedUrl(String url, long expiresAtMs) {
            this.url = url;
            this.expiresAtMs = expiresAtMs;
        }
    }

    public static final class RemoteStream implements AutoCloseable {
        public final HttpURLConnection conn;
        public final InputStream input;
        public final long contentLength;
        public final String mirrorUsed;

        RemoteStream(HttpURLConnection conn, InputStream input, long contentLength, String mirrorUsed) {
            this.conn = conn;
            this.input = input;
            this.contentLength = contentLength;
            this.mirrorUsed = mirrorUsed;
        }

        @Override
        public void close() {
            try {
                if (input != null) input.close();
            } catch (Exception ignored) {
            }
            // Do NOT call conn.disconnect() on clean completion so HttpURLConnection pools the Keep-Alive TLS socket
        }

        public void abort() {
            try {
                if (input != null) input.close();
            } catch (Exception ignored) {
            }
            try {
                if (conn != null) conn.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    private final Context ctx;
    private final ConfigStore config;
    private final I18nManager i18n;
    private final File externalBaseDir;
    private final File internalPacksDir;
    private final File externalPacksDir;

    // Embedded semantic index & manifest (loaded once from APK assets/offline_init/)
    private byte[] embeddedIdxBytes;
    private int embeddedIdxCount;
    private PackMeta[] semanticPacks = new PackMeta[0];
    private final List<String> manifestDefaultMirrors = new ArrayList<>();

    // External legacy/custom pack index (backward compatibility with assets_00..07.llpack)
    private volatile byte[] legacyIdxBytes;
    private volatile int legacyIdxCount;
    private volatile File legacyPackDir;
    private volatile String[] legacyPackFilenames;
    private volatile long lastPackProbeMs = 0L;

    // Shared pool for parallel single-file on-demand streaming (>= 1 MiB audio/video/bundles)
    private static final int STREAM_CHUNK_BYTES = 1024 * 1024; // 1 MiB per striped slice
    private static final int STREAM_WINDOW = 8;                // 8 concurrent Keep-Alive Range flows (~8 MiB RAM max)
    private final ExecutorService remoteStreamPool = Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "LinkLike-Stream");
        t.setDaemon(true);
        return t;
    });

    // 302 redirect cache (single-flight), auto-promote burst detector & telemetry
    private final ConcurrentHashMap<String, ResolvedUrl> redirectCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> resolveLocks = new ConcurrentHashMap<>();
    private final AtomicLong remoteHitCount = new AtomicLong(0);
    private final AtomicLong remoteBytesDownloaded = new AtomicLong(0);
    private final AtomicLong remoteFailCount = new AtomicLong(0);
    private volatile String lastRemoteError = "";
    private volatile PackDownloadManager packDownloader;
    private final Object burstLock = new Object();
    private long[] burstWindowStart = new long[0];
    private int[] burstCount = new int[0];

    public void setPackDownloader(PackDownloadManager pdm) {
        this.packDownloader = pdm;
    }

    private void recordRemoteBurst(PackMeta pm) {
        PackDownloadManager pdm = this.packDownloader;
        if (pdm == null || !config.autoPromotePacks || pm == null || pm.fileCount < 50) return;
        int id = pm.id;
        long now = System.currentTimeMillis();
        boolean trigger = false;
        synchronized (burstLock) {
            if (burstCount.length <= id) {
                int newLen = Math.max(semanticPacks.length, id + 1);
                burstCount = new int[newLen];
                burstWindowStart = new long[newLen];
            }
            if (now - burstWindowStart[id] > 15000L) {
                burstWindowStart[id] = now;
                burstCount[id] = 1;
            } else {
                burstCount[id]++;
                if (burstCount[id] == 10) {
                    trigger = true;
                }
            }
        }
        if (trigger) {
            pdm.enqueueAutoPack(id);
        }
    }

    public AssetRouteHandler(Context ctx, ConfigStore config, File externalBaseDir, I18nManager i18n) {
        this.ctx = ctx;
        this.config = config;
        this.i18n = i18n;
        this.externalBaseDir = externalBaseDir;
        this.internalPacksDir = ctx != null ? new File(ctx.getFilesDir(), "offline_packs") : null;
        this.externalPacksDir = externalBaseDir != null ? new File(externalBaseDir, "offline_packs") : null;
        if (this.internalPacksDir != null && !this.internalPacksDir.exists()) {
            this.internalPacksDir.mkdirs();
        }
        loadEmbeddedSemanticIndex();
        reloadPackIndex();
    }

    private void loadEmbeddedSemanticIndex() {
        if (ctx == null) return;
        AssetManager am = ctx.getAssets();
        try {
            byte[] idx = readAllAssetBytes(am, "offline_init/assets.idx");
            if (idx.length >= 16 && "LLPKIDX1".equals(new String(idx, 0, 8, StandardCharsets.US_ASCII))) {
                ByteBuffer bb = ByteBuffer.wrap(idx, 8, 8).order(ByteOrder.LITTLE_ENDIAN);
                int count = bb.getInt();
                int vols = bb.getInt();
                if (16 + count * ENTRY_SIZE <= idx.length) {
                    this.embeddedIdxBytes = idx;
                    this.embeddedIdxCount = count;
                    Log.i(TAG, "Loaded embedded semantic assets.idx (" + count + " entries, " + vols + " packs)");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Embedded assets.idx not available: " + e.getMessage());
        }
        try {
            String mfText = new String(readAllAssetBytes(am, "offline_init/pack_manifest.json"), StandardCharsets.UTF_8);
            JSONObject mf = new JSONObject(mfText);
            JSONArray dm = mf.optJSONArray("default_mirrors");
            if (dm != null) {
                for (int i = 0; i < dm.length(); i++) {
                    String u = dm.optString(i, "").trim();
                    while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
                    if (!u.isEmpty()) manifestDefaultMirrors.add(u);
                }
            }
            JSONArray pa = mf.optJSONArray("packs");
            if (pa != null) {
                PackMeta[] arr = new PackMeta[pa.length()];
                for (int i = 0; i < pa.length(); i++) {
                    JSONObject o = pa.getJSONObject(i);
                    int id = o.getInt("id");
                    PackMeta pm = new PackMeta(
                        id,
                        o.getString("filename"),
                        o.optString("bucket", ""),
                        o.optString("group", "core"),
                        o.optString("group_label", ""),
                        o.optString("title", o.getString("filename")),
                        o.optBoolean("core_recommended", false),
                        o.optInt("file_count", 0),
                        o.getLong("size"),
                        o.optString("sha256", "")
                    );
                    if (id >= 0 && id < arr.length) arr[id] = pm;
                }
                this.semanticPacks = arr;
                Log.i(TAG, "Loaded embedded pack_manifest.json (" + arr.length + " semantic packs)");
            }
        } catch (Exception e) {
            Log.w(TAG, "Embedded pack_manifest.json not available: " + e.getMessage());
        }
    }

    private static byte[] readAllAssetBytes(AssetManager am, String path) throws IOException {
        try (InputStream in = am.open(path);
             ByteArrayOutputStream baos = new ByteArrayOutputStream(65536)) {
            byte[] buf = new byte[32768];
            int r;
            while ((r = in.read(buf)) > 0) baos.write(buf, 0, r);
            return baos.toByteArray();
        }
    }

    public PackMeta[] getSemanticPacks() {
        return semanticPacks;
    }

    public File getPrivatePacksDir() {
        // Direct internal F2FS/ext4 flash (zero FUSE overhead -> full UFS write speed)
        return internalPacksDir != null ? internalPacksDir : externalPacksDir;
    }

    public File getExternalPacksDir() {
        return externalPacksDir;
    }

    public boolean needsFirstRunWelcome() {
        if (semanticPacks.length == 0) return false;
        if (countInstalledSemanticPacks() > 0) return false;
        if (legacyIdxBytes != null) return false;
        if (config.lanUrl != null && !config.lanUrl.trim().isEmpty()) return false;
        if (externalBaseDir != null && new File(externalBaseDir, ".preloaded_full").isFile()) return false;
        return true;
    }

    public void clearRedirectCache() {
        redirectCache.clear();
    }

    public long getRemoteHitCount() {
        return remoteHitCount.get();
    }

    public long getRemoteBytesDownloaded() {
        return remoteBytesDownloaded.get();
    }

    public String getLastRemoteError() {
        return lastRemoteError;
    }

    public List<String> getEffectiveMirrors() {
        List<String> list = config.getRemoteMirrorList();
        if (!list.isEmpty()) return list;
        if (!manifestDefaultMirrors.isEmpty()) return new ArrayList<>(manifestDefaultMirrors);
        List<String> fallback = new ArrayList<>();
        fallback.add(ConfigStore.DEFAULT_REMOTE_MIRROR);
        return fallback;
    }

    public File findLocalSemanticPack(PackMeta p) {
        if (p == null || p.filename == null || p.filename.isEmpty()) return null;
        File[] dirs = new File[]{
            internalPacksDir,
            externalPacksDir,
            (config.llpackDir != null && !config.llpackDir.isEmpty()) ? new File(config.llpackDir) : null,
            new File("/sdcard/Download/LinkLikeOffline"),
            new File("/sdcard/LinkLikeOffline")
        };
        for (File d : dirs) {
            if (d == null) continue;
            File f = new File(d, p.filename);
            if (f.isFile() && f.canRead() && f.length() == p.size) {
                return f;
            }
        }
        return null;
    }

    public int countInstalledSemanticPacks() {
        int n = 0;
        for (PackMeta p : semanticPacks) {
            if (p != null && findLocalSemanticPack(p) != null) n++;
        }
        return n;
    }

    public long getInstalledSemanticBytes() {
        long tot = 0L;
        for (PackMeta p : semanticPacks) {
            if (p != null && findLocalSemanticPack(p) != null) tot += p.size;
        }
        return tot;
    }

    public long getTotalSemanticBytes() {
        long tot = 0L;
        for (PackMeta p : semanticPacks) {
            if (p != null) tot += p.size;
        }
        return tot;
    }

    public synchronized String reloadPackIndex() {
        List<File> candidates = new ArrayList<>();
        if (config.llpackDir != null && !config.llpackDir.isEmpty()) {
            candidates.add(new File(config.llpackDir));
        }
        candidates.add(new File("/sdcard/Download/LinkLikeOffline"));
        candidates.add(new File("/sdcard/LinkLikeOffline"));
        if (internalPacksDir != null) {
            candidates.add(internalPacksDir);
        }
        if (externalPacksDir != null) {
            candidates.add(externalPacksDir);
        }

        for (File dir : candidates) {
            File idxFile = new File(dir, "assets.idx");
            if (idxFile.isFile() && idxFile.canRead() && idxFile.length() >= 16) {
                try (FileInputStream fis = new FileInputStream(idxFile)) {
                    byte[] data = new byte[(int) idxFile.length()];
                    int off = 0;
                    while (off < data.length) {
                        int r = fis.read(data, off, data.length - off);
                        if (r <= 0) break;
                        off += r;
                    }
                    String magic = new String(data, 0, 8, StandardCharsets.US_ASCII);
                    if ("LLPKIDX1".equals(magic)) {
                        ByteBuffer bb = ByteBuffer.wrap(data, 8, 8).order(ByteOrder.LITTLE_ENDIAN);
                        int count = bb.getInt();
                        int vols = bb.getInt();
                        if (16 + count * ENTRY_SIZE <= data.length) {
                            String[] fnMap = loadExternalManifestNames(dir, vols);
                            this.legacyIdxBytes = data;
                            this.legacyIdxCount = count;
                            this.legacyPackDir = dir;
                            this.legacyPackFilenames = fnMap;
                            String msg = "Loaded local assets.idx (" + count + " entries, " + vols + " vols) from " + dir;
                            Log.i(TAG, msg);
                            return msg;
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed loading " + idxFile + ": " + e);
                }
            }
        }
        this.legacyIdxBytes = null;
        this.legacyIdxCount = 0;
        this.legacyPackDir = null;
        this.legacyPackFilenames = null;
        this.lastPackProbeMs = System.currentTimeMillis();
        return "No external assets.idx found";
    }

    private static String[] loadExternalManifestNames(File dir, int vols) {
        File mfFile = new File(dir, "pack_manifest.json");
        if (!mfFile.isFile() || !mfFile.canRead()) return null;
        try (FileInputStream fis = new FileInputStream(mfFile)) {
            byte[] buf = new byte[(int) mfFile.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            JSONObject mf = new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
            JSONArray arr = mf.optJSONArray("packs");
            if (arr == null) return null;
            String[] out = new String[Math.max(vols, arr.length())];
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                int id = o.optInt("id", i);
                if (id >= 0 && id < out.length) out[id] = o.optString("filename", null);
            }
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String tr(String key, Object... args) {
        return i18n != null ? i18n.t(key, args) : key;
    }

    public String getStatusSummary() {
        int totalPacks = semanticPacks.length;
        int installedPacks = countInstalledSemanticPacks();
        if (totalPacks > 0 && installedPacks == totalPacks) {
            return tr("asset.summary.llpack_full", installedPacks, totalPacks);
        }
        if (legacyIdxBytes != null && legacyPackDir != null) {
            return "llpack active: " + legacyIdxCount + " entries @ " + legacyPackDir.getAbsolutePath();
        }
        if (config.lanUrl != null && !config.lanUrl.isEmpty() && ("auto".equals(config.assetMode) || "lan".equals(config.assetMode))) {
            return tr("asset.summary.lan", config.lanUrl);
        }
        if (embeddedIdxBytes != null && totalPacks > 0 && config.remoteAutoDownload) {
            String hits = remoteHitCount.get() > 0
                ? tr("asset.summary.cloud_hits",
                     remoteHitCount.get(),
                     String.format(Locale.US, "%.1f", remoteBytesDownloaded.get() / (1024.0 * 1024.0)))
                : "";
            if (installedPacks > 0) {
                return tr("asset.summary.hybrid", installedPacks, totalPacks) + hits;
            }
            return tr("asset.summary.cloud_only", totalPacks) + hits;
        }
        return "Native / no external pack loaded";
    }

    /**
     * Lazily materializes a single catalog asset into files/D/{xx}/{cacheName} from whichever
     * active source (local semantic pack / legacy llpack / LAN / rawDir / remote HTTP Range) holds it.
     * Used by libv65hook.so to play historical Gacha .usm videos on-demand without preloading 4.26 GB.
     */
    public String ensureCachedToDisk(String cacheName, int resourceType) {
        if (cacheName == null || cacheName.length() < 4 || externalBaseDir == null) return "";
        String sub = cacheName.substring(0, 2);
        long[] semLoc = findInIndex(embeddedIdxBytes, embeddedIdxCount, cacheName);
        File dst = new File(externalBaseDir, "D/" + sub + "/" + cacheName);
        if (dst.isFile() && (semLoc != null ? dst.length() == semLoc[2] : dst.length() > 0)) {
            return dst.getAbsolutePath();
        }

        String mode = config.assetMode == null ? "auto" : config.assetMode;

        // 1a. Try Local Semantic .llpack
        if (("auto".equals(mode) || "llpack".equals(mode)) && semLoc != null) {
            PackMeta pm = getSemanticPack((int) semLoc[0]);
            File localPack = findLocalSemanticPack(pm);
            if (localPack != null && extractSliceToFile(localPack, semLoc[1], semLoc[2], dst)) {
                return dst.getAbsolutePath();
            }
        }

        // 1b. Try Local Legacy .llpack
        if ("auto".equals(mode) || "llpack".equals(mode)) {
            if (legacyIdxBytes == null && System.currentTimeMillis() - lastPackProbeMs > 5000L) {
                reloadPackIndex();
            }
            long[] loc = findInIndex(legacyIdxBytes, legacyIdxCount, cacheName);
            if (loc != null && legacyPackDir != null) {
                File volFile = resolveLegacyVolFile((int) loc[0]);
                if (volFile != null && volFile.isFile() && extractSliceToFile(volFile, loc[1], loc[2], dst)) {
                    return dst.getAbsolutePath();
                }
            }
        }

        // 2. Try Mode B (LAN server)
        if (("auto".equals(mode) || "lan".equals(mode)) && config.lanUrl != null && !config.lanUrl.isEmpty()) {
            String base = config.lanUrl.endsWith("/") ? config.lanUrl.substring(0, config.lanUrl.length() - 1) : config.lanUrl;
            String prefix = (resourceType == 1) ? "/android/" : "/raw/";
            if (downloadUrlToFile(base + prefix + sub + "/" + cacheName, dst)) {
                return dst.getAbsolutePath();
            }
        }

        // 3. Try Mode Dir (scattered public directory)
        if ("auto".equals(mode) || "dir".equals(mode)) {
            File src = new File(config.rawDir + "/" + sub + "/" + cacheName);
            if (src.isFile() && src.canRead() && extractSliceToFile(src, 0, src.length(), dst)) {
                return dst.getAbsolutePath();
            }
        }

        // 4. Try Mode R (Remote Semantic .llpack HTTP Range)
        if (("auto".equals(mode) || "remote".equals(mode)) && config.remoteAutoDownload && semLoc != null) {
            PackMeta pm = getSemanticPack((int) semLoc[0]);
            if (pm != null && semLoc[2] > 0) {
                if (downloadRemoteRangeToFile(pm, semLoc[1], semLoc[2], dst)) {
                    return dst.getAbsolutePath();
                }
            }
        }
        return "";
    }

    private PackMeta getSemanticPack(int id) {
        if (id >= 0 && id < semanticPacks.length) return semanticPacks[id];
        return null;
    }

    private File resolveLegacyVolFile(int volId) {
        File dir = legacyPackDir;
        if (dir == null) return null;
        String[] map = legacyPackFilenames;
        if (map != null && volId >= 0 && volId < map.length && map[volId] != null) {
            return new File(dir, map[volId]);
        }
        return new File(dir, String.format(Locale.US, "assets_%02d.llpack", volId));
    }

    private byte[] fetchRemoteSliceBytes(PackMeta pm, long absStart, int len) {
        long absEnd = absStart + len - 1L;
        for (int attempt = 1; attempt <= 3; attempt++) {
            RemoteStream rs = openRemoteRangeStream(pm, absStart, absEnd, 12000);
            if (rs == null) {
                if (attempt >= 2) {
                    for (String m : getEffectiveMirrors()) invalidateDirectUrl(pm, m);
                }
                continue;
            }
            byte[] out = new byte[len];
            int off = 0;
            boolean ok = false;
            try {
                while (off < len) {
                    int r = rs.input.read(out, off, len - off);
                    if (r <= 0) break;
                    off += r;
                }
                ok = (off == len);
            } catch (Exception ignored) {
            } finally {
                if (ok) rs.close();
                else rs.abort();
            }
            if (ok) return out;
            if (attempt >= 2) {
                for (String m : getEffectiveMirrors()) invalidateDirectUrl(pm, m);
            }
        }
        return null;
    }

    private boolean downloadRemoteRangeToFile(PackMeta pm, long offset, long length, File dst) {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(dst.getAbsolutePath() + "." + Thread.currentThread().getId() + ".tmp");
        try {
            if (length >= STREAM_CHUNK_BYTES) {
                List<String> mirrors = getEffectiveMirrors();
                if (!mirrors.isEmpty()) resolveDirectUrl(pm, mirrors.get(0));
                int numChunks = (int) ((length + STREAM_CHUNK_BYTES - 1L) / STREAM_CHUNK_BYTES);
                @SuppressWarnings("unchecked")
                Future<byte[]>[] futures = new Future[numChunks];
                int nextSubmit = 0;
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    while (nextSubmit < Math.min(STREAM_WINDOW, numChunks)) {
                        final int idx = nextSubmit++;
                        final long cStart = offset + (long) idx * STREAM_CHUNK_BYTES;
                        final int cLen = (int) Math.min(STREAM_CHUNK_BYTES, length - (long) idx * STREAM_CHUNK_BYTES);
                        futures[idx] = remoteStreamPool.submit(() -> fetchRemoteSliceBytes(pm, cStart, cLen));
                    }
                    for (int i = 0; i < numChunks; i++) {
                        if (nextSubmit < numChunks) {
                            final int idx = nextSubmit++;
                            final long cStart = offset + (long) idx * STREAM_CHUNK_BYTES;
                            final int cLen = (int) Math.min(STREAM_CHUNK_BYTES, length - (long) idx * STREAM_CHUNK_BYTES);
                            futures[idx] = remoteStreamPool.submit(() -> fetchRemoteSliceBytes(pm, cStart, cLen));
                        }
                        byte[] chunk = futures[i].get();
                        futures[i] = null;
                        if (chunk == null) {
                            for (int k = i + 1; k < numChunks; k++) if (futures[k] != null) futures[k].cancel(true);
                            tmp.delete();
                            return false;
                        }
                        fos.write(chunk);
                    }
                }
            } else {
                try (RemoteStream rs = openRemoteRangeStream(pm, offset, offset + length - 1, 30000)) {
                    if (rs == null) return false;
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[65536];
                        long rem = length;
                        while (rem > 0) {
                            int r = rs.input.read(buf, 0, (int) Math.min(buf.length, rem));
                            if (r <= 0) break;
                            fos.write(buf, 0, r);
                            rem -= r;
                        }
                        if (rem != 0) {
                            rs.abort();
                            tmp.delete();
                            return false;
                        }
                    }
                }
            }
            if (dst.exists()) dst.delete();
            if (tmp.renameTo(dst)) {
                remoteHitCount.incrementAndGet();
                remoteBytesDownloaded.addAndGet(length);
                return true;
            }
            tmp.delete();
            return false;
        } catch (Exception e) {
            Log.w(TAG, "downloadRemoteRangeToFile failed for " + pm.filename + " @" + offset + ": " + e);
            tmp.delete();
            return false;
        }
    }

    private static boolean extractSliceToFile(File src, long offset, long length, File dst) {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(dst.getAbsolutePath() + "." + Thread.currentThread().getId() + ".tmp");
        try (RandomAccessFile raf = new RandomAccessFile(src, "r");
             FileOutputStream fos = new FileOutputStream(tmp)) {
            raf.seek(offset);
            byte[] buf = new byte[65536];
            long rem = length;
            while (rem > 0) {
                int r = raf.read(buf, 0, (int) Math.min(buf.length, rem));
                if (r <= 0) break;
                fos.write(buf, 0, r);
                rem -= r;
            }
            if (rem != 0) {
                tmp.delete();
                return false;
            }
        } catch (Exception e) {
            Log.w(TAG, "extractSliceToFile failed for " + dst + ": " + e);
            tmp.delete();
            return false;
        }
        if (dst.exists()) dst.delete();
        return tmp.renameTo(dst);
    }

    private static boolean downloadUrlToFile(String targetUrl, File dst) {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(dst.getAbsolutePath() + "." + Thread.currentThread().getId() + ".tmp");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(20000);
            if (conn.getResponseCode() != 200) {
                tmp.delete();
                return false;
            }
            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
            }
            if (dst.exists()) dst.delete();
            return tmp.renameTo(dst);
        } catch (Exception e) {
            Log.w(TAG, "downloadUrlToFile failed for " + targetUrl + ": " + e);
            tmp.delete();
            if (conn != null) conn.disconnect();
            return false;
        }
    }

    private static long[] findInIndex(byte[] data, int n, String name) {
        if (data == null || n == 0 || name == null || name.length() != 26) return null;
        byte[] key = name.getBytes(StandardCharsets.US_ASCII);

        int lo = 0, hi = n - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int base = 16 + mid * ENTRY_SIZE;
            int cmp = 0;
            for (int i = 0; i < 26; i++) {
                int a = data[base + i] & 0xFF;
                int b = key[i] & 0xFF;
                if (a != b) {
                    cmp = a - b;
                    break;
                }
            }
            if (cmp == 0) {
                ByteBuffer bb = ByteBuffer.wrap(data, base + 26, 18).order(ByteOrder.LITTLE_ENDIAN);
                int vol = bb.getShort() & 0xFFFF;
                long offset = bb.getLong();
                long len = bb.getLong();
                return new long[]{vol, offset, len};
            } else if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return null;
    }

    /**
     * Single-flight 302 CDN URL resolver: ensures only 1 request hits github.com when
     * 24-32 parallel chunk workers start fetching the same pack concurrently.
     */
    public String resolveDirectUrl(PackMeta pack, String mirror) {
        if (pack == null || mirror == null) return null;
        String origUrl = mirror + "/" + pack.filename;
        long now = System.currentTimeMillis();
        ResolvedUrl cached = redirectCache.get(origUrl);
        if (cached != null && cached.expiresAtMs > now) {
            return cached.url;
        }
        Object lock = resolveLocks.computeIfAbsent(origUrl, k -> new Object());
        synchronized (lock) {
            now = System.currentTimeMillis();
            cached = redirectCache.get(origUrl);
            if (cached != null && cached.expiresAtMs > now) {
                return cached.url;
            }
            String curUrl = origUrl;
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(curUrl).openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(8000);
                    conn.setReadTimeout(12000);
                    conn.setRequestProperty("User-Agent", USER_AGENT);
                    conn.setRequestProperty("Accept-Encoding", "identity");
                    conn.setRequestProperty("Range", "bytes=0-0");
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        drainQuietly(conn);
                        if (loc == null || loc.isEmpty()) return null;
                        curUrl = new URL(new URL(curUrl), loc).toString();
                        continue;
                    }
                    drainQuietly(conn);
                    if (code == 206 || code == 200) {
                        if (!curUrl.equals(origUrl)) {
                            redirectCache.put(origUrl, new ResolvedUrl(curUrl, System.currentTimeMillis() + REDIRECT_TTL_MS));
                        }
                        return curUrl;
                    }
                    lastRemoteError = "HTTP " + code + " on " + origUrl;
                    return null;
                } catch (Exception e) {
                    lastRemoteError = e.getClass().getSimpleName() + ": " + e.getMessage();
                    if (conn != null) conn.disconnect();
                    return null;
                }
            }
            return null;
        }
    }

    public void invalidateDirectUrl(PackMeta pack, String mirror) {
        if (pack == null || mirror == null) return;
        redirectCache.remove(mirror + "/" + pack.filename);
    }

    /**
     * Opens a verified HTTP Range stream [rangeStart..rangeEnd] (inclusive) from the configured
     * remote mirrors with single-flight 302 CDN URL caching, automatic expiry refresh, and failover.
     */
    public RemoteStream openRemoteRangeStream(PackMeta pack, long rangeStart, long rangeEnd, int readTimeoutMs) {
        if (pack == null || rangeStart < 0 || rangeEnd < rangeStart || rangeEnd >= pack.size) return null;
        long expectedLen = rangeEnd - rangeStart + 1;
        String rangeVal = "bytes=" + rangeStart + "-" + rangeEnd;
        List<String> mirrors = getEffectiveMirrors();

        for (String mirror : mirrors) {
            String origUrl = mirror + "/" + pack.filename;
            for (int attempt = 0; attempt < 2; attempt++) {
                String startUrl = (attempt == 0) ? resolveDirectUrl(pack, mirror) : null;
                boolean usedResolved = (startUrl != null && !startUrl.equals(origUrl));
                if (startUrl == null) startUrl = origUrl;

                RemoteStream rs = fetchRangeFollowingRedirects(startUrl, origUrl, pack.size, rangeStart, expectedLen, rangeVal, readTimeoutMs, mirror);
                if (rs != null) {
                    return rs;
                }
                if (usedResolved) {
                    // Cached signed CDN URL likely expired; evict and immediately retry from origUrl
                    redirectCache.remove(origUrl);
                    continue;
                }
                if (attempt == 0) {
                    try {
                        Thread.sleep(300L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
        remoteFailCount.incrementAndGet();
        return null;
    }

    private RemoteStream fetchRangeFollowingRedirects(
        String startUrl, String origUrl, long fullPackSize, long rangeStart, long expectedLen,
        String rangeVal, int readTimeoutMs, String mirrorLabel
    ) {
        String curUrl = startUrl;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(curUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(readTimeoutMs);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setRequestProperty("Range", rangeVal);

                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    drainQuietly(conn);
                    if (loc == null || loc.isEmpty()) {
                        lastRemoteError = "Empty redirect from " + curUrl;
                        return null;
                    }
                    curUrl = new URL(new URL(curUrl), loc).toString();
                    continue;
                }

                boolean okStatus = (code == 206) || (code == 200 && rangeStart == 0 && expectedLen == fullPackSize);
                if (!okStatus) {
                    lastRemoteError = "HTTP " + code + " on " + origUrl;
                    drainQuietly(conn);
                    return null;
                }

                long cl = conn.getContentLengthLong();
                if (cl >= 0 && cl != expectedLen) {
                    lastRemoteError = "Length mismatch (" + cl + " != " + expectedLen + ") on " + origUrl;
                    drainQuietly(conn);
                    conn.disconnect();
                    return null;
                }

                // Cache resolved CDN URL (e.g. release-assets.githubusercontent.com) for 25 min
                if (!curUrl.equals(origUrl)) {
                    redirectCache.put(origUrl, new ResolvedUrl(curUrl, System.currentTimeMillis() + REDIRECT_TTL_MS));
                }
                return new RemoteStream(conn, conn.getInputStream(), cl >= 0 ? cl : expectedLen, mirrorLabel);
            } catch (Exception e) {
                lastRemoteError = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.w(TAG, "Remote range fetch error (" + curUrl + "): " + e);
                if (conn != null) conn.disconnect();
                return null;
            }
        }
        lastRemoteError = "Too many redirects on " + origUrl;
        return null;
    }

    private static void drainQuietly(HttpURLConnection conn) {
        try (InputStream is = conn.getInputStream()) {
            if (is != null) {
                byte[] tmp = new byte[1024];
                while (is.read(tmp) > 0) {}
            }
        } catch (Exception ignored) {
            try (InputStream es = conn.getErrorStream()) {
                if (es != null) {
                    byte[] tmp = new byte[1024];
                    while (es.read(tmp) > 0) {}
                }
            } catch (Exception ignored2) {}
        }
    }

    /**
     * @return 0 = not found, 1 = served with known Content-Length (keep-alive safe), 2 = served with close
     */
    public int handle(String method, String path, String rangeHeader, boolean keepAlive, OutputStream out) throws IOException {
        // path is /android/{xx}/{name} or /raw/{xx}/{name}
        String[] parts = path.split("/");
        if (parts.length < 3) return 0;
        String name = parts[parts.length - 1];
        if (name.length() < 4) return 0;
        boolean headOnly = "HEAD".equalsIgnoreCase(method);
        String sub = name.substring(0, 2);

        String mode = config.assetMode == null ? "auto" : config.assetMode;

        // Look up once in embedded semantic index (O(log N) in-memory).
        // Never serve back Unity's own writable download cache (externalBaseDir/D/): if Unity is
        // issuing an HTTP GET for this asset, its D/ copy is either missing, in-flight, or corrupt
        // and must be replaced from an authoritative read-only source below.
        long[] semLoc = findInIndex(embeddedIdxBytes, embeddedIdxCount, name);

        // 1a. Try Local Semantic .llpack (complete file OR active downloading .part read-through)
        if (("auto".equals(mode) || "llpack".equals(mode)) && semLoc != null) {
            PackMeta pm = getSemanticPack((int) semLoc[0]);
            File localPack = findLocalSemanticPack(pm);
            if (localPack == null && packDownloader != null && pm != null) {
                localPack = packDownloader.getReadablePartFile(pm.id, semLoc[1] + semLoc[2]);
            }
            if (localPack != null) {
                serveFromRandomAccess(localPack, semLoc[1], semLoc[2], rangeHeader, headOnly, keepAlive, out);
                return 1;
            }
        }

        // 1b. Try Local Legacy .llpack (backward compat for assets_00..07.llpack)
        if ("auto".equals(mode) || "llpack".equals(mode)) {
            if (legacyIdxBytes == null) {
                long now = System.currentTimeMillis();
                if (now - lastPackProbeMs > 5000L) {
                    reloadPackIndex();
                }
            }
            long[] loc = findInIndex(legacyIdxBytes, legacyIdxCount, name);
            if (loc != null && legacyPackDir != null) {
                File volFile = resolveLegacyVolFile((int) loc[0]);
                if (volFile != null && volFile.isFile()) {
                    serveFromRandomAccess(volFile, loc[1], loc[2], rangeHeader, headOnly, keepAlive, out);
                    return 1;
                }
            }
        }

        // 2. Try Mode B (LAN server)
        if (("auto".equals(mode) || "lan".equals(mode)) && config.lanUrl != null && !config.lanUrl.isEmpty()) {
            String base = config.lanUrl.endsWith("/") ? config.lanUrl.substring(0, config.lanUrl.length() - 1) : config.lanUrl;
            int res = proxyFromLan(base + path, method, rangeHeader, headOnly, keepAlive, out);
            if (res > 0) return res;
        }

        // 3. Try Mode Dir (scattered public directory, validated against expected length)
        if ("auto".equals(mode) || "dir".equals(mode)) {
            File f = new File(config.rawDir + "/" + sub + "/" + name);
            if (f.isFile() && f.canRead() && (semLoc == null || f.length() == semLoc[2])) {
                serveFromRandomAccess(f, 0, f.length(), rangeHeader, headOnly, keepAlive, out);
                return 1;
            }
        }

        // 4. Try Mode R (On-demand Remote HTTP Range over semantic .llpack mirrors)
        if (("auto".equals(mode) || "remote".equals(mode)) && config.remoteAutoDownload && semLoc != null) {
            PackMeta pm = getSemanticPack((int) semLoc[0]);
            if (pm != null) {
                if (!headOnly) recordRemoteBurst(pm);
                int res = serveFromRemoteRange(pm, semLoc[1], semLoc[2], rangeHeader, headOnly, keepAlive, out);
                if (res > 0) return res;
            }
        }

        return 0;
    }

    private int serveFromRemoteRange(
        PackMeta pm, long baseOffset, long totalLen, String rangeHeader, boolean headOnly, boolean keepAlive, OutputStream out
    ) throws IOException {
        long start = 0;
        long end = totalLen - 1;
        int status = 200;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            try {
                String spec = rangeHeader.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String s1 = spec.substring(0, dash).trim();
                    String s2 = spec.substring(dash + 1).trim();
                    if (!s1.isEmpty()) {
                        start = Long.parseLong(s1);
                        end = s2.isEmpty() ? totalLen - 1 : Math.min(totalLen - 1, Long.parseLong(s2));
                    } else if (!s2.isEmpty()) {
                        long suf = Long.parseLong(s2);
                        start = Math.max(0, totalLen - suf);
                        end = totalLen - 1;
                    }
                    if (start > end || start >= totalLen) {
                        String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + totalLen
                            + "\r\nContent-Length: 0\r\nConnection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return 1;
                    }
                    status = 206;
                }
            } catch (Exception ignored) {
                start = 0;
                end = totalLen - 1;
                status = 200;
            }
        }

        long sliceLen = totalLen == 0 ? 0 : (end - start + 1);

        // HEAD requests can be answered instantly from embedded assets.idx with zero network latency
        if (headOnly || sliceLen == 0) {
            writeAssetHeaders(out, status, start, end, totalLen, sliceLen, keepAlive);
            out.flush();
            return 1;
        }

        // Large remote on-demand files (>= 1 MiB, e.g. BGM/song .awb, MV .usm): striped 8-conn parallel stream
        if (sliceLen >= STREAM_CHUNK_BYTES) {
            return serveLargeRemoteParallel(pm, baseOffset, totalLen, status, start, end, sliceLen, keepAlive, out);
        }

        RemoteStream rs = openRemoteRangeStream(pm, baseOffset + start, baseOffset + end, 25000);
        if (rs == null) return 0;

        boolean completed = false;
        try {
            writeAssetHeaders(out, status, start, end, totalLen, sliceLen, keepAlive);
            byte[] buf = new byte[65536];
            long rem = sliceLen;
            while (rem > 0) {
                int r = rs.input.read(buf, 0, (int) Math.min(buf.length, rem));
                if (r <= 0) {
                    // Truncated upstream response after headers were sent -> must close client socket
                    rs.abort();
                    return 2;
                }
                out.write(buf, 0, r);
                rem -= r;
            }
            out.flush();
            completed = true;
            remoteHitCount.incrementAndGet();
            remoteBytesDownloaded.addAndGet(sliceLen);
            return 1;
        } finally {
            if (completed) {
                rs.close();
            } else {
                rs.abort();
            }
        }
    }

    private int serveLargeRemoteParallel(
        PackMeta pm, long baseOffset, long totalLen, int status, long start, long end,
        long sliceLen, boolean keepAlive, OutputStream out
    ) throws IOException {
        List<String> mirrors = getEffectiveMirrors();
        if (!mirrors.isEmpty()) resolveDirectUrl(pm, mirrors.get(0));

        int numChunks = (int) ((sliceLen + STREAM_CHUNK_BYTES - 1L) / STREAM_CHUNK_BYTES);
        @SuppressWarnings("unchecked")
        Future<byte[]>[] futures = new Future[numChunks];
        int nextSubmit = 0;
        boolean headersSent = false;
        try {
            while (nextSubmit < Math.min(STREAM_WINDOW, numChunks)) {
                final int idx = nextSubmit++;
                final long cStart = baseOffset + start + (long) idx * STREAM_CHUNK_BYTES;
                final int cLen = (int) Math.min(STREAM_CHUNK_BYTES, sliceLen - (long) idx * STREAM_CHUNK_BYTES);
                futures[idx] = remoteStreamPool.submit(() -> fetchRemoteSliceBytes(pm, cStart, cLen));
            }
            for (int i = 0; i < numChunks; i++) {
                if (nextSubmit < numChunks) {
                    final int idx = nextSubmit++;
                    final long cStart = baseOffset + start + (long) idx * STREAM_CHUNK_BYTES;
                    final int cLen = (int) Math.min(STREAM_CHUNK_BYTES, sliceLen - (long) idx * STREAM_CHUNK_BYTES);
                    futures[idx] = remoteStreamPool.submit(() -> fetchRemoteSliceBytes(pm, cStart, cLen));
                }
                byte[] chunk = futures[i].get();
                futures[i] = null;
                if (chunk == null) {
                    for (int k = i + 1; k < numChunks; k++) if (futures[k] != null) futures[k].cancel(true);
                    return headersSent ? 2 : 0;
                }
                if (!headersSent) {
                    writeAssetHeaders(out, status, start, end, totalLen, sliceLen, keepAlive);
                    headersSent = true;
                }
                out.write(chunk);
            }
            out.flush();
            remoteHitCount.incrementAndGet();
            remoteBytesDownloaded.addAndGet(sliceLen);
            return 1;
        } catch (IOException ioe) {
            for (int k = 0; k < numChunks; k++) if (futures[k] != null) futures[k].cancel(true);
            throw ioe;
        } catch (Exception e) {
            for (int k = 0; k < numChunks; k++) if (futures[k] != null) futures[k].cancel(true);
            Log.w(TAG, "Parallel remote stream failed for " + pm.filename + ": " + e);
            return headersSent ? 2 : 0;
        }
    }

    private static void writeAssetHeaders(
        OutputStream out, int status, long start, long end, long totalLen, long len, boolean keepAlive
    ) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(status == 206 ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: application/octet-stream\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        if (status == 206) {
            sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(totalLen).append("\r\n");
        }
        sb.append("Content-Length: ").append(len).append("\r\n");
        sb.append(keepAlive ? "Connection: keep-alive\r\n\r\n" : "Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private void serveFromRandomAccess(File f, long baseOffset, long totalLen, String rangeHeader, boolean headOnly, boolean keepAlive, OutputStream out) throws IOException {
        long start = 0;
        long end = totalLen - 1;
        int status = 200;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            try {
                String spec = rangeHeader.substring(6).split(",")[0].trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String s1 = spec.substring(0, dash).trim();
                    String s2 = spec.substring(dash + 1).trim();
                    if (!s1.isEmpty()) {
                        start = Long.parseLong(s1);
                        end = s2.isEmpty() ? totalLen - 1 : Math.min(totalLen - 1, Long.parseLong(s2));
                    } else if (!s2.isEmpty()) {
                        long suf = Long.parseLong(s2);
                        start = Math.max(0, totalLen - suf);
                        end = totalLen - 1;
                    }
                    if (start > end || start >= totalLen) {
                        String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + totalLen + "\r\nContent-Length: 0\r\nConnection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
                    status = 206;
                }
            } catch (Exception ignored) {
                start = 0;
                end = totalLen - 1;
                status = 200;
            }
        }

        long len = totalLen == 0 ? 0 : (end - start + 1);
        writeAssetHeaders(out, status, start, end, totalLen, len, keepAlive);

        if (!headOnly && len > 0) {
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(baseOffset + start);
                byte[] buf = new byte[65536];
                long rem = len;
                while (rem > 0) {
                    int toRead = (int) Math.min(buf.length, rem);
                    int r = raf.read(buf, 0, toRead);
                    if (r <= 0) break;
                    out.write(buf, 0, r);
                    rem -= r;
                }
            }
        }
        out.flush();
    }

    private int proxyFromLan(String targetUrl, String method, String rangeHeader, boolean headOnly, boolean keepAlive, OutputStream out) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            conn.setRequestMethod(headOnly ? "HEAD" : "GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(15000);
            if (rangeHeader != null) conn.setRequestProperty("Range", rangeHeader);
            int code = conn.getResponseCode();
            if (code == 404) {
                try (InputStream es = conn.getErrorStream()) {
                    if (es != null) while (es.read() != -1) {}
                } catch (Exception ignored) {}
                return 0;
            }
            long len = conn.getContentLengthLong();
            String contentRange = conn.getHeaderField("Content-Range");
            boolean canKeep = keepAlive && len >= 0;

            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content\r\n" : " OK\r\n");
            sb.append("Content-Type: application/octet-stream\r\n");
            sb.append("Accept-Ranges: bytes\r\n");
            if (contentRange != null) sb.append("Content-Range: ").append(contentRange).append("\r\n");
            if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n");
            sb.append(canKeep ? "Connection: keep-alive\r\n\r\n" : "Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));

            if (!headOnly && code >= 200 && code < 300) {
                try (InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        out.write(buf, 0, r);
                    }
                }
            } else {
                try (InputStream in = conn.getInputStream()) {
                    if (in != null) while (in.read() != -1) {}
                } catch (Exception ignored) {}
            }
            out.flush();
            return canKeep ? 1 : 2;
        } catch (Exception e) {
            Log.w(TAG, "LAN proxy failed for " + targetUrl + ": " + e);
            if (conn != null) conn.disconnect();
            return 0;
        }
    }
}

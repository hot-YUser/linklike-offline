package com.linklike.offline;

import android.util.Log;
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

/**
 * Serves /android/{xx}/{name} and /raw/{xx}/{name} using three modes:
 *   Mode A (llpack): O(log N) binary search over assets.idx + RandomAccessFile on assets_XX.llpack
 *   Mode B (lan):    Streaming proxy to PC/NAS lan_asset_server.py
 *   Mode C/Dir:      Direct file read from public scattered D/{xx}/{name} directory (or native files/D)
 */
public final class AssetRouteHandler {
    private static final String TAG = "LinkLikeAsset";
    private static final int ENTRY_SIZE = 44; // 26B name + 2B vol + 8B offset + 8B length

    private final ConfigStore config;
    private final File externalBaseDir;

    private volatile byte[] idxBytes;
    private volatile int idxCount;
    private volatile File activePackDir;
    private volatile long lastPackProbeMs = 0L;

    public AssetRouteHandler(ConfigStore config, File externalBaseDir) {
        this.config = config;
        this.externalBaseDir = externalBaseDir;
        reloadPackIndex();
    }

    public synchronized String reloadPackIndex() {
        List<File> candidates = new ArrayList<>();
        if (config.llpackDir != null && !config.llpackDir.isEmpty()) {
            candidates.add(new File(config.llpackDir));
        }
        candidates.add(new File("/sdcard/Download/LinkLikeOffline"));
        candidates.add(new File("/sdcard/LinkLikeOffline"));
        if (externalBaseDir != null) {
            candidates.add(new File(externalBaseDir, "offline_packs"));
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
                            this.idxBytes = data;
                            this.idxCount = count;
                            this.activePackDir = dir;
                            String msg = "Loaded assets.idx (" + count + " entries, " + vols + " vols) from " + dir;
                            Log.i(TAG, msg);
                            return msg;
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed loading " + idxFile + ": " + e);
                }
            }
        }
        this.idxBytes = null;
        this.idxCount = 0;
        this.activePackDir = null;
        this.lastPackProbeMs = System.currentTimeMillis();
        return "No assets.idx found";
    }

    public String getStatusSummary() {
        if (idxBytes != null && activePackDir != null) {
            return "llpack active: " + idxCount + " entries @ " + activePackDir.getAbsolutePath();
        }
        if (config.lanUrl != null && !config.lanUrl.isEmpty()) {
            return "LAN active: " + config.lanUrl;
        }
        return "Native / no external pack loaded";
    }

    /**
     * Lazily materializes a single catalog asset into files/D/{xx}/{cacheName} from whichever
     * active source (llpack / LAN / scattered rawDir) holds it, returning the absolute local path.
     * Used by libv65hook.so to play historical Gacha .usm videos on-demand without preloading 4.26 GB.
     */
    public synchronized String ensureCachedToDisk(String cacheName, int resourceType) {
        if (cacheName == null || cacheName.length() < 4 || externalBaseDir == null) return "";
        String sub = cacheName.substring(0, 2);
        File dst = new File(externalBaseDir, "D/" + sub + "/" + cacheName);
        if (dst.isFile() && dst.length() > 0) {
            return dst.getAbsolutePath();
        }

        String mode = config.assetMode == null ? "auto" : config.assetMode;

        // 1. Try Mode A (llpack)
        if ("auto".equals(mode) || "llpack".equals(mode)) {
            if (idxBytes == null && System.currentTimeMillis() - lastPackProbeMs > 5000L) {
                reloadPackIndex();
            }
            long[] loc = findInPack(cacheName);
            if (loc != null && activePackDir != null) {
                File volFile = new File(activePackDir, String.format("assets_%02d.llpack", (int) loc[0]));
                if (volFile.isFile() && extractSliceToFile(volFile, loc[1], loc[2], dst)) {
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
        return "";
    }

    private static boolean extractSliceToFile(File src, long offset, long length, File dst) {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(dst.getAbsolutePath() + ".tmp");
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
        File tmp = new File(dst.getAbsolutePath() + ".tmp");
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

    private long[] findInPack(String name) {
        byte[] data = this.idxBytes;
        int n = this.idxCount;
        if (data == null || n == 0 || name.length() != 26) return null;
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
     * @return 0 = not found, 1 = served with known Content-Length (keep-alive safe), 2 = served with close
     */
    public int handle(String method, String path, String rangeHeader, boolean keepAlive, OutputStream out) throws IOException {
        // path is /android/{xx}/{name} or /raw/{xx}/{name}
        String[] parts = path.split("/");
        if (parts.length < 3) return 0;
        String name = parts[parts.length - 1];
        if (name.length() < 4) return 0;
        boolean headOnly = "HEAD".equalsIgnoreCase(method);

        String mode = config.assetMode == null ? "auto" : config.assetMode;

        // 1. Try Mode A (llpack)
        if (("auto".equals(mode) || "llpack".equals(mode))) {
            if (idxBytes == null) {
                long now = System.currentTimeMillis();
                if (now - lastPackProbeMs > 5000L) {
                    reloadPackIndex();
                }
            }
            long[] loc = findInPack(name);
            if (loc != null && activePackDir != null) {
                File volFile = new File(activePackDir, String.format("assets_%02d.llpack", (int) loc[0]));
                if (volFile.isFile()) {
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

        // 3. Try Mode Dir (scattered D/{xx}/{name} in configured public folder or app external D/)
        if ("auto".equals(mode) || "dir".equals(mode)) {
            String sub = name.substring(0, 2);
            File[] candidates = new File[]{
                new File(config.rawDir + "/" + sub + "/" + name),
                externalBaseDir != null ? new File(externalBaseDir, "D/" + sub + "/" + name) : null
            };
            for (File f : candidates) {
                if (f != null && f.isFile() && f.canRead()) {
                    serveFromRandomAccess(f, 0, f.length(), rangeHeader, headOnly, keepAlive, out);
                    return 1;
                }
            }
        }

        return 0;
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
            // Do NOT call conn.disconnect() on normal completion so HttpURLConnection pools the TCP socket!
            return canKeep ? 1 : 2;
        } catch (Exception e) {
            Log.w(TAG, "LAN proxy failed for " + targetUrl + ": " + e);
            if (conn != null) conn.disconnect();
            return 0;
        }
    }
}

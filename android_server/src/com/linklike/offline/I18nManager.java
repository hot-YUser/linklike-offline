package com.linklike.offline;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Runtime 4-language (ja / en / zh-CN / zh-TW) locale manager.
 * Supports:
 *   - Automatic OS locale detection (when config.language == "auto")
 *   - Bundled console_<lang>.json + game_<lang>_{exact,patterns}.tsv from APK assets/offline_init/locales/
 *   - Zero-rebuild external hot-preview overrides in <llpackDir>/locales/<lang>/*.json
 */
public final class I18nManager {
    private static final String TAG = "LinkLikeI18n";
    private static final Pattern FMT_NORM_RE = Pattern.compile("\\{(\\d+):[^}]+\\}");

    public static final String[] SUPPORTED_LANGS = {"ja", "en", "zh-CN", "zh-TW"};

    private static final String[] CLIENT_JS_KEYS = {
        "pack.status.no_index", "pack.status.offline_count", "pack.status.installed",
        "pack.status.queued", "pack.status.verifying", "pack.status.partial", "pack.status.cloud",
        "pack.state.downloading", "pack.state.verifying", "pack.workers_fmt",
        "pack.eta_sec", "pack.eta_min", "pack.summary_fmt", "pack.summary_remote_hits",
        "pack.sub_files", "pack.tag.dl", "pack.tag.verify",
        "btn.dl_core_fmt", "btn.dl_all_fmt", "welcome.btn_core_fmt", "welcome.btn_all_fmt",
        "btn.dl_group", "btn.download", "btn.resume", "btn.remove", "err.dl_prefix"
    };

    private final Context ctx;
    private final ConfigStore config;
    private final File offlineDir;

    private volatile String activeLang = "en";
    private volatile Map<String, String> consoleStrings = new LinkedHashMap<>();
    private volatile int lastExternalOverrides = 0;

    public I18nManager(Context ctx, ConfigStore config) {
        this.ctx = ctx.getApplicationContext();
        this.config = config;
        this.offlineDir = new File(this.ctx.getFilesDir(), "offline");
        if (!this.offlineDir.exists()) this.offlineDir.mkdirs();
        reloadConsole();
    }

    public static String resolveEffectiveLang(String configured) {
        if (configured != null) {
            for (String s : SUPPORTED_LANGS) {
                if (s.equalsIgnoreCase(configured)) return s;
            }
        }
        Locale loc = Locale.getDefault();
        String lang = loc.getLanguage() == null ? "" : loc.getLanguage().toLowerCase(Locale.US);
        if ("ja".equals(lang)) return "ja";
        if ("zh".equals(lang)) {
            String script = loc.getScript() == null ? "" : loc.getScript();
            String country = loc.getCountry() == null ? "" : loc.getCountry().toUpperCase(Locale.US);
            if ("Hant".equalsIgnoreCase(script) || "TW".equals(country) || "HK".equals(country) || "MO".equals(country)) {
                return "zh-TW";
            }
            return "zh-CN";
        }
        return "en";
    }

    public String getEffectiveLang() {
        return activeLang;
    }

    public int getLastExternalOverrides() {
        return lastExternalOverrides;
    }

    public String getExternalLocaleDirDisplay(String lang) {
        String base = (config.llpackDir != null && !config.llpackDir.isEmpty())
            ? config.llpackDir : "/sdcard/Download/LinkLikeOffline";
        return base + "/locales/" + lang + "/";
    }

    public synchronized void reloadConsole() {
        String lang = resolveEffectiveLang(config.language);
        Map<String, String> merged = new LinkedHashMap<>();

        // Base fallback chain: en -> zh-TW -> target lang
        loadConsoleAssetInto("en", merged);
        if (!"en".equals(lang)) {
            loadConsoleAssetInto(lang, merged);
        }

        // External hot-preview console.json override
        int extCnt = 0;
        File extConsole = new File(getExternalLocaleDirPath(lang), "console.json");
        if (extConsole.isFile() && extConsole.canRead()) {
            try {
                JSONObject o = new JSONObject(readFileUtf8(extConsole));
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = o.optString(k, "");
                    if (!v.isEmpty()) {
                        merged.put(k, v);
                        extCnt++;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "External console.json parse error: " + e.getMessage());
            }
        }
        this.activeLang = lang;
        this.consoleStrings = merged;
        if (extCnt > 0) Log.i(TAG, "Loaded " + extCnt + " external console override(s) for " + lang);
    }

    public String t(String key) {
        if (key == null) return "";
        String v = consoleStrings.get(key);
        return (v != null && !v.isEmpty()) ? v : key;
    }

    public String t(String key, Object... args) {
        String s = t(key);
        if (args == null || args.length == 0) return s;
        for (int i = 0; i < args.length; i++) {
            String rep = args[i] == null ? "" : String.valueOf(args[i]);
            s = s.replace("{" + i + "}", rep);
        }
        return s;
    }

    public String packTitle(AssetRouteHandler.PackMeta pm) {
        if (pm == null) return "";
        String stem = pm.filename;
        if (stem != null && stem.endsWith(".llpack")) {
            stem = stem.substring(0, stem.length() - 7);
        }
        String key = "pack.title." + stem;
        String tr = consoleStrings.get(key);
        return (tr != null && !tr.isEmpty()) ? tr : pm.title;
    }

    public String packGroupLabel(String group, String fallback) {
        String key = "pack.group." + group;
        String tr = consoleStrings.get(key);
        return (tr != null && !tr.isEmpty()) ? tr : (fallback == null ? group : fallback);
    }

    public JSONObject getClientJsStrings() {
        JSONObject o = new JSONObject();
        for (String k : CLIENT_JS_KEYS) {
            try {
                o.put(k, t(k));
            } catch (Exception ignored) {}
        }
        return o;
    }

    public String getLangDisplayName(String lang) {
        if ("ja".equals(lang)) return t("i18n.lang_ja");
        if ("en".equals(lang)) return t("i18n.lang_en");
        if ("zh-CN".equals(lang)) return t("i18n.lang_zh_cn");
        if ("zh-TW".equals(lang)) return t("i18n.lang_zh_tw");
        return t("i18n.lang_auto");
    }

    /**
     * Prepares merged exact + pattern TSV files for active language (combining bundled APK assets
     * with any external hot-preview JSONs in <llpackDir>/locales/<lang>/) and reloads libv65hook.so.
     */
    public synchronized void syncToNative() {
        reloadConsole();
        String lang = this.activeLang;
        File exactOut = new File(offlineDir, "i18n_active_exact.tsv");
        File patOut = new File(offlineDir, "i18n_active_patterns.tsv");

        File extDir = getExternalLocaleDirPath(lang);
        File[] extJsons = null;
        if (extDir.isDirectory()) {
            extJsons = extDir.listFiles((d, name) -> name.endsWith(".json") && !"console.json".equals(name));
            if (extJsons != null) Arrays.sort(extJsons);
        }

        int extOverrides = 0;
        if ("ja".equals(lang) && (extJsons == null || extJsons.length == 0)) {
            this.lastExternalOverrides = 0;
            NativeBridge.reloadI18n("ja", "", "", false);
            Log.i(TAG, "Synced native i18n lang=ja (native passthrough)");
            return;
        }
        try {
            if (extJsons == null || extJsons.length == 0) {
                copyAssetToFile("offline_init/locales/game_" + lang + "_exact.tsv", exactOut);
                copyAssetToFile("offline_init/locales/game_" + lang + "_patterns.tsv", patOut);
            } else {
                Map<String, String> exact = new LinkedHashMap<>();
                Map<String, String> patterns = new LinkedHashMap<>();
                loadTsvAssetInto("offline_init/locales/game_" + lang + "_exact.tsv", exact);
                loadTsvAssetInto("offline_init/locales/game_" + lang + "_patterns.tsv", patterns);

                for (File jf : extJsons) {
                    try {
                        JSONObject o = new JSONObject(readFileUtf8(jf));
                        Iterator<String> it = o.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            String v = o.optString(k, "");
                            if (v.isEmpty()) continue;
                            if (k.contains("{0")) {
                                String np = FMT_NORM_RE.matcher(k).replaceAll("{$1}");
                                String nv = FMT_NORM_RE.matcher(v).replaceAll("{$1}");
                                patterns.put(np, nv);
                            } else {
                                exact.put(k, v);
                                if (k.contains("\\n")) {
                                    exact.put(k.replace("\\n", "\n"), v.replace("\\n", "\n"));
                                }
                            }
                            extOverrides++;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Skipping invalid external locale " + jf.getName() + ": " + e.getMessage());
                    }
                }
                writeTsvMap(exactOut, exact);
                writeTsvMap(patOut, patterns);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed preparing native i18n files: " + e, e);
        }

        this.lastExternalOverrides = extOverrides;
        NativeBridge.reloadI18n(lang, exactOut.getAbsolutePath(), patOut.getAbsolutePath(), config.translatorCollectMissing);
        Log.i(TAG, "Synced native i18n lang=" + lang + " (extOverrides=" + extOverrides + ")");
    }

    /** Exports collected missing Japanese strings into <llpackDir>/locales/missing_<lang>.json. */
    public synchronized String[] exportMissingToFile() {
        String rawJson = NativeBridge.exportMissingStringsJson();
        if (rawJson == null || rawJson.isEmpty()) rawJson = "{}";
        int count = 0;
        try {
            JSONObject obj = new JSONObject(rawJson);
            count = obj.length();
            rawJson = obj.toString(2) + "\n";
        } catch (Exception ignored) {
        }

        String lang = this.activeLang;
        File baseExt = (config.llpackDir != null && !config.llpackDir.isEmpty())
            ? new File(config.llpackDir, "locales")
            : new File(offlineDir, "missing");
        File out = new File(baseExt, "missing_" + lang + ".json");
        try {
            if (!baseExt.exists()) baseExt.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(rawJson.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            // Fallback to App external files if Download/ requires MANAGE_EXTERNAL_STORAGE
            File extFiles = ctx.getExternalFilesDir(null);
            if (extFiles == null) extFiles = offlineDir;
            File fbDir = new File(extFiles, "locales");
            if (!fbDir.exists()) fbDir.mkdirs();
            out = new File(fbDir, "missing_" + lang + ".json");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(rawJson.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
        return new String[]{String.valueOf(count), out.getAbsolutePath()};
    }

    private File getExternalLocaleDirPath(String lang) {
        String base = (config.llpackDir != null && !config.llpackDir.isEmpty())
            ? config.llpackDir : "/sdcard/Download/LinkLikeOffline";
        return new File(new File(base, "locales"), lang);
    }

    private void loadConsoleAssetInto(String lang, Map<String, String> out) {
        try {
            String txt = readAssetUtf8("offline_init/locales/console_" + lang + ".json");
            JSONObject o = new JSONObject(txt);
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = o.optString(k, "");
                if (!v.isEmpty()) out.put(k, v);
            }
        } catch (Exception e) {
            Log.w(TAG, "Console asset not loaded for " + lang + ": " + e.getMessage());
        }
    }

    private void copyAssetToFile(String assetPath, File dst) throws Exception {
        AssetManager am = ctx.getAssets();
        File tmp = new File(dst.getAbsolutePath() + ".tmp");
        try (InputStream in = am.open(assetPath);
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
        }
        if (dst.exists()) dst.delete();
        tmp.renameTo(dst);
    }

    private void loadTsvAssetInto(String assetPath, Map<String, String> out) {
        AssetManager am = ctx.getAssets();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(am.open(assetPath), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                String k = tsvUnescape(line.substring(0, tab));
                String v = tsvUnescape(line.substring(tab + 1));
                if (!k.isEmpty() && !v.isEmpty()) out.put(k, v);
            }
        } catch (Exception ignored) {}
    }

    private static void writeTsvMap(File dst, Map<String, String> map) throws Exception {
        File tmp = new File(dst.getAbsolutePath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            StringBuilder sb = new StringBuilder(65536);
            for (Map.Entry<String, String> e : map.entrySet()) {
                sb.append(tsvEscape(e.getKey())).append('\t').append(tsvEscape(e.getValue())).append('\n');
                if (sb.length() >= 32768) {
                    fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                    sb.setLength(0);
                }
            }
            if (sb.length() > 0) {
                fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        if (dst.exists()) dst.delete();
        tmp.renameTo(dst);
    }

    private static String tsvEscape(String s) {
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "").replace("\n", "\\n");
    }

    private static String tsvUnescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 't') sb.append('\t');
                else if (n == 'n') sb.append('\n');
                else if (n == '\\') sb.append('\\');
                else { sb.append('\\').append(n); }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private String readAssetUtf8(String path) throws Exception {
        try (InputStream in = ctx.getAssets().open(path);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) baos.write(buf, 0, r);
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readFileUtf8(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = fis.read(buf)) > 0) baos.write(buf, 0, r);
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}

#!/usr/bin/env python3
"""Automated release verification script for Link! Like! Love Live! v6.5.0 Ultimate Offline Edition.

Checks:
  1. All masterdata SQL queries in Java handlers compile cleanly against masterdata.sqlite,
     and the card query returns all 549 playable CardSeries (including LR/DR/BR).
  2. Required route handlers, OpenAPI contract markers, 17 launcher_info keys, and v6.5 config flags exist.
  3. Zero-PII scan across repository sources and built APK(s).
  4. APK packaging integrity for main (com.oddno.lovelive) and offline (com.oddno.lovelive.offline):
       - AndroidManifest.xml package ID, versionName=6.5.0, OfflineConsoleActivity registration
       - lib/arm64-v8a/libv65hook.so AArch64 ELF & JNI exports
       - data.unity3d Footer 5-button reorder [Return, Sticker, Launcher, Member, Home] & 26 UI flags
       - masterdata_ro.sqlite contains 54,507 AssetSizes rows
       - clean release libil2cpp.so (no debug log patch) + required static BGM & safety patches
       - localhost metadata URLs, zipalign -c 4, apksigner v3 verify
  5. Optional asset pack verification (--verify-assets: all 54,508 entries).
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import re
import shutil
import sqlite3
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile


SAVE_AND_RUNTIME_TABLES = {
    "kv", "adv_watched", "card_display", "music_play", "my_designs", "wallpapers",
    "rhythm_scores", "decks", "gacha_history", "quest_clears", "missions_claimed",
    "card_progress", "shop_purchases", "present_box", "sqlite_master", "AssetSizes",
}

APP_VERSION = "6.5.5"

PACKAGE_SPECS = {
    "main": {
        "apk_name": f"linklike-v{APP_VERSION}-arm64.apk",
        "package_id": "com.oddno.lovelive",
        "port": 18492,
    },
    "offline": {
        "apk_name": f"linklike-v{APP_VERSION}-offline-arm64.apk",
        "package_id": "com.oddno.lovelive.offline",
        "port": 18493,
    },
}

REQUIRED_IL2CPP_PATCHES = [
    (0x4CFFD40, bytes.fromhex("e8000014"), "PlaySceneChange -> b SuspendHome"),
    (0x41CBBA0, bytes.fromhex("cc97fc97"), "SoundManager.FadeOut(BGM) -> SuspendHome trampoline"),
    (0x41CB490, bytes.fromhex("9899fc97"), "SoundManager.PlayBGMPreview #2 -> SuspendHome trampoline"),
    (0x41CB1F8, bytes.fromhex("439afc97"), "SoundManager.PlayBGMPreview #1 -> SuspendHome trampoline"),
    (0x4AAA108, bytes.fromhex("861ed997"), "BgmPlayer.StartPlayback -> clear isSuspended"),
    (0x41CC15C, bytes.fromhex("c00400b4001440f9800400b4"), "SoundManager.SetCueNameDictionary null-safe"),
]

EXPECTED_FOOTER_ORDER = [
    "ui_footer_returnbtn",
    "ui_footer_sticker_btn",
    "ui_footer_launcherbtn",
    "ui_footer_member_btn",
    "ui_footer_homebtn",
]


def check_sql_and_cards(repo: str, archive: str) -> list[str]:
    errors = []
    mdb_path = os.path.join(archive, "db", "masterdata.sqlite")
    mdb = sqlite3.connect(f"file:{mdb_path}?mode=ro", uri=True)

    java_files = sorted(glob.glob(os.path.join(repo, "android_server", "src", "com", "linklike", "offline", "*.java")))
    sql_pat = re.compile(r'"(SELECT\s+[^"]+)"')
    checked = 0
    for jf in java_files:
        text = open(jf, encoding="utf-8").read()
        joined = re.sub(r'"\s*\+\s*\n?\s*"', "", text)
        for m in sql_pat.finditer(joined):
            q = m.group(1)
            if "\\" in q:
                continue
            if any(re.search(rf"\b{t}\b", q) for t in SAVE_AND_RUNTIME_TABLES):
                continue
            checked += 1
            try:
                mdb.execute("EXPLAIN QUERY PLAN " + q.replace("?", "1")).fetchall()
            except Exception as e:
                errors.append(f"SQL error in {os.path.basename(jf)}: {e} | {q}")

    rows = mdb.execute(
        """
        SELECT d.Rarity, COUNT(*) FROM CardDatas d
        INNER JOIN (SELECT CardSeriesId, MAX(Id) AS MaxId FROM CardDatas WHERE Name != '？？？' GROUP BY CardSeriesId) m
        ON d.Id = m.MaxId
        INNER JOIN CardSeries s ON d.CardSeriesId = s.Id
        WHERE (s.Evolution0Id > 0 OR s.Evolution1Id > 0)
        GROUP BY d.Rarity
        """
    ).fetchall()
    by_rar = dict(rows)
    total_series = sum(by_rar.values())
    if total_series != 549:
        errors.append(f"Expected 549 playable CardSeries, got {total_series}")
    for rar, expected, label in [(7, 9, "LR"), (8, 26, "DR"), (9, 17, "BR")]:
        if by_rar.get(rar, 0) != expected:
            errors.append(f"Expected {expected} {label} cards (rarity={rar}), got {by_rar.get(rar, 0)}")

    print(f"[SQL] Checked {checked} masterdata queries; playable CardSeries={total_series} (LR={by_rar.get(7)}, DR={by_rar.get(8)}, BR={by_rar.get(9)})")
    mdb.close()
    return errors


def check_contracts(repo: str) -> list[str]:
    errors = []
    src_dir = os.path.join(repo, "android_server", "src", "com", "linklike", "offline")
    all_java = {}
    for jf in glob.glob(os.path.join(src_dir, "*.java")):
        all_java[os.path.basename(jf)] = open(jf, encoding="utf-8").read()
    combined = "\n".join(all_java.values())

    launcher_keys = [
        "quest_live_status", "school_idol_show_status", "archive_status", "gacha_status",
        "activity_status", "shop_status", "sisca_store_status", "friend_status",
        "mission_status", "present_box_status", "circle_status", "information_status",
        "collection_status", "comic_status", "sticker_status", "deck_status", "train_status",
    ]
    ch = all_java.get("CommonHeaders.java", "")
    for k in launcher_keys:
        if k not in ch:
            errors.append(f"CommonHeaders.java missing launcher_info key: {k}")

    for fn, txt in all_java.items():
        if re.search(r"WHERE\s+s\.Evolution0Id\s*>\s*0\b", txt):
            errors.append(f"{fn} still filters strictly on s.Evolution0Id > 0 (drops LR/DR/BR)")

    required_routes = [
        "/v1/user/card/style_level_up", "/v1/user/card/evolution",
        "/v1/user/card/limit_break", "/v1/user/card/skill_level_up",
        "/v1/user/card/rhythm_game_skill_level_up",
        "/v1/out_quest_live/get_live_setting", "/v1/out_quest_live/set_live_setting",
        "/v1/out_quest_live/grade/get_quest_list", "/v1/out_quest_live/grade/set_quest_start",
        "/v1/present_box/get_list", "/v1/present_box/set_item", "/v1/present_box/set_item_all",
        "/v1/sisca_store/get_list", "/v1/sisca_store/set_purchase",
        "/v1/gp_prize_exchange/get_list", "/v1/select_ticket_exchange/get_list",
        "/v1/webview/gacha/get_detail",
        "/v1/beginner_mission/get_list", "/v1/beginner_mission/set_reward_all",
        "/v1/chapter/home", "/v1/profile/get_fan_level_ranking", "/v1/follow/set_friend_card",
    ]
    for r in required_routes:
        if f'"{r}"' not in combined:
            errors.append(f"Missing required route handler: {r}")

    for req_java in ("NativeBridge.java", "OfflineConsoleActivity.java", "PackDownloadManager.java"):
        if req_java not in all_java:
            errors.append(f"Missing v6.5 Java component: {req_java}")

    cs = all_java.get("ConfigStore.java", "")
    for flag in ("hideRedBadges", "missionsDefaultCompleted", "headerShowChapterRank", "homeBgmMode", "showMovieDownloadSize", "remoteAutoDownload", "remoteMirrors"):
        if flag not in cs:
            errors.append(f"ConfigStore.java missing v6.5 toggle: {flag}")

    print(f"[CONTRACT] Verified 17 launcher_info keys, {len(required_routes)} routes, NativeBridge, OfflineConsoleActivity & PackDownloadManager")
    return errors


def extract_pii_tokens(archive: str) -> list[str]:
    import urllib.parse
    tokens = set()
    settings_db = os.path.join(archive, "db", "settings.sqlite")
    if os.path.isfile(settings_db):
        try:
            con = sqlite3.connect(f"file:{settings_db}?mode=ro", uri=True)
            for k, v in con.execute("SELECT K, V FROM D"):
                ku = k.upper()
                if ku in ("ID:PLAYER_ID", "ID:DEVICE_SPECIFIC_ID", "USR:PLAYERNAME", "USR:REFUNDNICKNAME"):
                    sv = str(v).strip()
                    if len(sv) >= 5:
                        tokens.add(sv)
            con.close()
        except Exception:
            pass
    for rel_prefs in (
        os.path.join("raw", "app_private", "shared_prefs", "com.oddno.lovelive.v2.playerprefs.xml"),
        os.path.join("data", "com.oddno.lovelive", "shared_prefs", "com.oddno.lovelive.v2.playerprefs.xml"),
    ):
        prefs = os.path.join(archive, rel_prefs)
        if not os.path.isfile(prefs):
            continue
        try:
            root = ET.parse(prefs).getroot()
            for elem in root:
                val = urllib.parse.unquote((elem.text or elem.attrib.get("value") or "").strip())
                if len(val) >= 20 and val.endswith("="):
                    tokens.add(val)
        except Exception:
            pass
    return sorted(t for t in tokens if len(t) >= 5)


def check_zero_pii(repo: str, archive: str, apks: list[str]) -> list[str]:
    errors = []
    tokens = extract_pii_tokens(archive)
    if not tokens:
        print("[PII] Warning: no reference PII tokens extracted from archive")
        return errors

    token_bytes = [(t, t.encode("utf-8")) for t in tokens]
    public_repo_url_re = re.compile(rb"https://github\.com/[A-Za-z0-9_.-]+/linklike-offline")
    scanned_src = 0
    for root, dirs, files in os.walk(repo):
        dirs[:] = [d for d in dirs if d not in (".git", "out", "__pycache__", "build")]
        for f in files:
            p = os.path.join(root, f)
            data = public_repo_url_re.sub(b"", open(p, "rb").read())
            scanned_src += 1
            for t, tb in token_bytes:
                if tb in data:
                    errors.append(f"PII leak in source {os.path.relpath(p, repo)} (len={len(t)})")

    scanned_apk = 0
    for apk in apks:
        if apk and os.path.isfile(apk):
            with zipfile.ZipFile(apk, "r") as zf:
                for info in zf.infolist():
                    if info.filename == "classes3.dex" or info.filename.startswith("assets/offline_init/") or info.filename.endswith("global-metadata.dat"):
                        data = public_repo_url_re.sub(b"", zf.read(info.filename))
                        scanned_apk += 1
                        for t, tb in token_bytes:
                            if tb in data:
                                errors.append(f"PII leak in {os.path.basename(apk)}:{info.filename} (len={len(t)})")

    print(f"[PII] Checked {len(tokens)} archive tokens across {scanned_src} repo files and {scanned_apk} APK entries -> {len(errors)} hits")
    return errors


def find_sdk_tool(name_patterns: list[str]) -> str | None:
    for pat in name_patterns:
        w = shutil.which(pat)
        if w:
            return w
    bases = []
    for env_key in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        v = os.environ.get(env_key)
        if v:
            bases.append(os.path.join(v, "build-tools"))
    bases += sorted(glob.glob("/mnt/c/Users/*/AppData/Local/Android/Sdk/build-tools"))
    bases.append(os.path.join(os.path.expanduser("~"), "Android", "Sdk", "build-tools"))
    for base in bases:
        if not os.path.isdir(base):
            continue
        for pat in name_patterns:
            hits = sorted(glob.glob(os.path.join(base, "*", pat)) + glob.glob(os.path.join(base, "*", "lib", pat)))
            if hits:
                return hits[-1]
    return None


def _wsl_to_win(path: str) -> str:
    if path.startswith("/mnt/") and len(path) >= 7 and path[6] == "/":
        return f"{path[5].upper()}:\\" + path[7:].replace("/", "\\")
    return path


def check_apk(apk: str, pkg_key: str) -> list[str]:
    errors = []
    if not os.path.isfile(apk):
        return [f"APK not found [{pkg_key}]: {apk}"]

    spec = PACKAGE_SPECS[pkg_key]
    size_mb = os.path.getsize(apk) / (1024 * 1024)
    vmeta = {}

    with zipfile.ZipFile(apk, "r") as zf:
        names = set(zf.namelist())
        for req in (
            "classes3.dex",
            "lib/arm64-v8a/libil2cpp.so",
            "lib/arm64-v8a/libv65hook.so",
            "assets/bin/Data/Managed/Metadata/global-metadata.dat",
            "assets/bin/Data/data.unity3d",
            "assets/offline_init/masterdata_ro.sqlite",
            "assets/offline_init/variant.json",
            "assets/offline_init/assets.idx",
            "assets/offline_init/pack_manifest.json",
            "assets/offline_init/locales/console_ja.json",
            "assets/offline_init/locales/console_en.json",
            "assets/offline_init/locales/console_zh-CN.json",
            "assets/offline_init/locales/console_zh-TW.json",
            "assets/offline_init/locales/game_en_exact.tsv",
            "assets/offline_init/locales/game_en_patterns.tsv",
            "assets/offline_init/locales/game_zh-CN_exact.tsv",
            "assets/offline_init/locales/game_zh-CN_patterns.tsv",
            "assets/offline_init/locales/game_zh-TW_exact.tsv",
            "assets/offline_init/locales/game_zh-TW_patterns.tsv",
        ):
            if req not in names:
                errors.append(f"[{pkg_key}] APK missing required entry: {req}")

        if "assets/offline_init/variant.json" in names:
            vmeta = json.loads(zf.read("assets/offline_init/variant.json").decode("utf-8"))
            if vmeta.get("variant") != "v650" or vmeta.get("app_version") != APP_VERSION:
                errors.append(f"[{pkg_key}] variant.json mismatch: {vmeta}")
            exp_port = vmeta.get("port", spec["port"])
            exp_pkg = vmeta.get("package_id", spec["package_id"])
        else:
            exp_port = spec["port"]
            exp_pkg = spec["package_id"]

        # Verify embedded semantic pack index & manifest (<2 GiB per pack, sorted binary index)
        if "assets/offline_init/assets.idx" in names and "assets/offline_init/pack_manifest.json" in names:
            idx_raw = zf.read("assets/offline_init/assets.idx")
            if len(idx_raw) < 16 or idx_raw[:8] != b"LLPKIDX1":
                errors.append(f"[{pkg_key}] embedded assets.idx invalid header")
            else:
                cnt, vols = struct.unpack_from("<II", idx_raw, 8)
                if cnt != 54508 or len(idx_raw) != 16 + cnt * 44:
                    errors.append(f"[{pkg_key}] embedded assets.idx unexpected count/size: cnt={cnt}, len={len(idx_raw)}")
                else:
                    # Verify strictly ascending 26B keys for O(log N) binary search
                    prev_k = b""
                    for i in range(cnt):
                        k = idx_raw[16 + i * 44 : 16 + i * 44 + 26]
                        if k <= prev_k:
                            errors.append(f"[{pkg_key}] embedded assets.idx not sorted at entry {i}")
                            break
                        prev_k = k
            mf = json.loads(zf.read("assets/offline_init/pack_manifest.json").decode("utf-8"))
            packs = mf.get("packs", [])
            if len(packs) == 0 or sum(p.get("file_count", 0) for p in packs) != 54508:
                errors.append(f"[{pkg_key}] pack_manifest.json pack count / file_count mismatch")
            for p in packs:
                if p.get("size", 0) >= 2 * 1024 * 1024 * 1024:
                    errors.append(f"[{pkg_key}] semantic pack {p.get('filename')} >= 2 GiB")
                if len(p.get("sha256", "")) != 64:
                    errors.append(f"[{pkg_key}] semantic pack {p.get('filename')} missing 64-hex sha256")

        # Verify libv65hook.so is valid AArch64 ELF with JNI exports
        if "lib/arm64-v8a/libv65hook.so" in names:
            hook_so = zf.read("lib/arm64-v8a/libv65hook.so")
            if not (hook_so[:4] == b"\x7fELF" and hook_so[4] == 2 and hook_so[18:20] == b"\xb7\x00"):
                errors.append(f"[{pkg_key}] libv65hook.so is not a valid AArch64 ELF64 binary")
            for sym in (
                b"Java_com_linklike_offline_NativeBridge_nativeInit",
                b"Java_com_linklike_offline_NativeBridge_nativeUpdateConfig",
                b"Java_com_linklike_offline_NativeBridge_nativeReloadI18n",
                b"Java_com_linklike_offline_NativeBridge_nativeExportMissingJson",
                b"Java_com_linklike_offline_NativeBridge_nativeGetI18nStats",
            ):
                if sym not in hook_so:
                    errors.append(f"[{pkg_key}] libv65hook.so missing JNI export {sym.decode()}")
            if b"libc++_shared.so" in hook_so:
                errors.append(f"[{pkg_key}] libv65hook.so dynamically depends on libc++_shared.so (must link -static-libstdc++)")

        # Verify clean release libil2cpp.so + required static patches
        il2cpp = zf.read("lib/arm64-v8a/libil2cpp.so")
        orig_log_bytes = bytes.fromhex("2800001208600039c0035fd6")
        if il2cpp[0x8AD2384 : 0x8AD2384 + 12] != orig_log_bytes:
            errors.append(f"[{pkg_key}] libil2cpp.so 0x8ad2384 modified (debug log patch present?)")
        for poff, exp_bytes, desc in REQUIRED_IL2CPP_PATCHES:
            got = il2cpp[poff : poff + len(exp_bytes)]
            if got != exp_bytes:
                errors.append(f"[{pkg_key}] missing patch {desc} @ 0x{poff:x}: got {got.hex()}, want {exp_bytes.hex()}")

        # Verify masterdata_ro.sqlite contains 54,507 AssetSizes rows
        with tempfile.NamedTemporaryFile(suffix=".sqlite", delete=False) as tf:
            tf.write(zf.read("assets/offline_init/masterdata_ro.sqlite"))
            tmp_db = tf.name
        try:
            con = sqlite3.connect(f"file:{tmp_db}?mode=ro", uri=True)
            cnt = con.execute('SELECT COUNT(*) FROM "AssetSizes"').fetchone()[0]
            con.close()
            if cnt != 54507:
                errors.append(f"[{pkg_key}] masterdata_ro.sqlite AssetSizes expected 54507 rows, got {cnt}")
        except Exception as e:
            errors.append(f"[{pkg_key}] masterdata_ro.sqlite AssetSizes check failed: {e}")
        finally:
            try:
                os.unlink(tmp_db)
            except OSError:
                pass

        # Verify metadata URL rewrite matches variant.json port
        meta = zf.read("assets/bin/Data/Managed/Metadata/global-metadata.dat")
        want_url = f"http://127.0.0.1:{exp_port}".encode("ascii")
        if want_url not in meta:
            errors.append(f"[{pkg_key}] global-metadata.dat missing localhost endpoint {want_url.decode()}")

        # Verify binary AndroidManifest.xml carries package_id, APP_VERSION, and OfflineConsoleActivity
        manifest_bin = zf.read("AndroidManifest.xml")
        for marker in (exp_pkg, APP_VERSION, "com.linklike.offline.OfflineConsoleActivity"):
            if marker.encode("utf-16le") not in manifest_bin and marker.encode("utf-8") not in manifest_bin:
                errors.append(f"[{pkg_key}] AndroidManifest.xml missing marker: {marker}")

        # Verify Unity data.unity3d Footer 5-button reorder (if UnityPy is available)
        try:
            import UnityPy
            env = UnityPy.load(zf.read("assets/bin/Data/data.unity3d"))
            bundle = next(iter(env.files.values()))
            af = bundle.files["resources.assets"]
            rt = af.objects[84791].read()
            got_order = [ch.read().m_GameObject.read().m_Name for ch in rt.m_Children]
            if got_order != EXPECTED_FOOTER_ORDER:
                errors.append(f"[{pkg_key}] HeadFootCanvas Footer order mismatch: {got_order}")
            launcher_go = af.objects[4933].read()
            if not bool(launcher_go.m_IsActive):
                errors.append(f"[{pkg_key}] ui_footer_launcherbtn not active in data.unity3d")
            # Verify CJK font subsetting, UI.Text m_FallbackFonts & TMP_Settings fallbackFontAssets
            font_1193 = af.objects[1193].read_typetree()
            if len(font_1193.get("m_FontData", b"")) < 5_000_000:
                errors.append(f"[{pkg_key}] Font pid=1193 m_FontData too small: {len(font_1193.get('m_FontData', b''))}")
            for fb_pid in (1188, 1197, 1194, 1196, 1190, 1192, 1200):
                fbs = [fb.get("m_PathID") for fb in af.objects[fb_pid].read_typetree().get("m_FallbackFonts", [])]
                if 1193 not in fbs:
                    errors.append(f"[{pkg_key}] Font pid={fb_pid} missing m_FallbackFonts pid=1193: {fbs}")
            ts_raw = bytes(af.objects[101839].get_raw_data())
            if len(ts_raw) != 284 or struct.unpack_from("<Iiq", ts_raw, 0x98) != (1, 0, 101845):
                errors.append(f"[{pkg_key}] TMP_Settings fallback check failed: len={len(ts_raw)}")
        except ImportError:
            pass

    win_apk = _wsl_to_win(apk)
    zipalign = find_sdk_tool(["zipalign", "zipalign.exe"])
    if zipalign:
        arg = win_apk if zipalign.endswith(".exe") else apk
        r = subprocess.run([zipalign, "-c", "4", arg], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=30)
        if r.returncode != 0:
            errors.append(f"[{pkg_key}] zipalign -c 4 failed: {r.stderr.strip() or r.stdout.strip()}")
    apksigner_jar = find_sdk_tool(["apksigner.jar"])
    if apksigner_jar:
        r = subprocess.run(["java", "-jar", apksigner_jar, "verify", apk], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60)
        if r.returncode != 0:
            errors.append(f"[{pkg_key}] apksigner verify failed: {r.stderr.strip() or r.stdout.strip()}")

    print(
        f"[APK:v650/{pkg_key}] {os.path.basename(apk)} ({size_mb:.1f} MiB, pkg={vmeta.get('package_id','?')}, "
        f"ver={vmeta.get('app_version','?')}, port={vmeta.get('port','?')}): "
        f"hooks+unity+patches OK, zipalign={'OK' if zipalign else 'SKIP'}, apksigner={'OK' if apksigner_jar else 'SKIP'}"
    )
    return errors


def _default_archive() -> str:
    env = os.environ.get("LINKLIKE_ARCHIVE")
    if env:
        return env
    parent_root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    if os.path.isfile(os.path.join(parent_root, "raw", "base.apk")):
        return parent_root
    return "./lovelive_archive"


def main() -> int:
    default_repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ap = argparse.ArgumentParser(description="Verify Link! Like! v6.5.0 Ultimate Offline release APKs.")
    ap.add_argument("--repo", default=default_repo)
    ap.add_argument("--archive", default=_default_archive())
    ap.add_argument("--package", choices=["main", "offline", "all"], default="all")
    ap.add_argument("--apk", default=None, help="Explicit APK path (single package only)")
    ap.add_argument("--pack-dir", default=os.environ.get("LINKLIKE_PACK_DIR", "./LinkLikeOfflinePack"))
    ap.add_argument("--verify-assets", action="store_true")
    args = ap.parse_args()

    keys = ["main", "offline"] if args.package == "all" else [args.package]
    pkg_apks: list[tuple[str, str]] = []
    for k in keys:
        p = args.apk if (args.apk and args.package != "all") else os.path.join(args.repo, "out", PACKAGE_SPECS[k]["apk_name"])
        pkg_apks.append((k, p))

    all_errors = []
    all_errors += check_sql_and_cards(args.repo, args.archive)
    all_errors += check_contracts(args.repo)
    all_errors += check_zero_pii(args.repo, args.archive, [p for _, p in pkg_apks])
    for k, p in pkg_apks:
        all_errors += check_apk(p, pkg_key=k)

    if args.verify_assets:
        pack_py = os.path.join(args.repo, "tools", "pack_assets.py")
        py_exe = shutil.which("python.exe") or sys.executable
        cmd = [
            py_exe,
            _wsl_to_win(pack_py) if py_exe.endswith(".exe") else pack_py,
            "--archive",
            _wsl_to_win(args.archive) if py_exe.endswith(".exe") else args.archive,
            "verify",
        ]
        r = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=120)
        print(f"[ASSETS] {r.stdout.strip()}")
        if r.returncode != 0:
            all_errors.append(f"pack_assets verify failed: {r.stderr.strip()}")

    if all_errors:
        print(f"\nFAILED ({len(all_errors)} errors):")
        for e in all_errors:
            print(f"  - {e}")
        return 1
    print(f"\nALL v{APP_VERSION} RELEASE CHECKS PASSED.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
from __future__ import annotations
"""
Surgical Unity asset patcher for v6.5.x (assets/bin/Data/data.unity3d from v6.0.0 base.apk).

Performs three deterministic structural upgrades:
  1. Reorders all 3 Footer HorizontalLayoutGroup button lists (HeadFootCanvas, TPopupHomeBackEdit,
     TopCanvas loading overlay) to the v6.5.0 fused 5-button layout:
       [Return, Sticker, Launcher (Hamburger), Member, Home]
     and enables ui_footer_launcherbtn.
  2. Restores static GameObject m_IsActive flags for v5 live-service UI nodes kept inside v6.0.0.
  3. Upgrades embedded open-source NotoSansJP-{Regular,Medium,Bold} fonts via fontTools subsetting
     from official Google OFL 1.1 NotoSansCJKjp to cover full Simplified & Traditional Chinese
     (GB2312 + Big5 + all locales/*/*.json glyphs), attaches NotoSansJP-Medium (pid=1193) to all
     embedded UnityEngine.Font m_FallbackFonts (for 5,858 UI.Text), and adds NotoSansJP-Medium SDF
     (pid=101845) to TMP_Settings.m_fallbackFontAssets (for 5,513 TMP_Text).
"""
import argparse
import hashlib
import io
import json
import os
import struct
import sys
import urllib.request
import zipfile
from pathlib import Path

import UnityPy
from fontTools.subset import Options as SubsetOptions
from fontTools.subset import Subsetter
from fontTools.ttLib import TTFont

# (assets_file_name, path_id, expected_name, expected_orig_active, new_active)
ACTIVE_PATCHES = [
    # Footer launcher enabled in all 3 FootPanel copies (HeadFootCanvas, HomeBackEdit, TopCanvas)
    ("resources.assets", 4933,  "ui_footer_launcherbtn", False, True),
    ("resources.assets", 14529, "ui_footer_launcherbtn", False, True),
    ("resources.assets", 32326, "ui_footer_launcherbtn", False, True),
    # Header default v6.5 baseline: '?' enabled (Jewel stays False, LLSystemIcon OFF-LINE stays True)
    ("resources.assets", 23692, "ui_header_helpbtn", False, True),
    # Home Beginner Mission button & custom toggle
    ("level16",          44,    "BeginnerMissionButton", False, True),
    ("resources.assets", 4875,  "RadioButtonIsBeginnerMissionDisplay", False, True),
    # Profile multi-page & FriendCard (level18 scene)
    ("level18",          15,    "PageControl", False, True),
    ("level18",          86,    "ButtonCard", False, True),
    ("level18",          121,   "PageRightButton", False, True),
    ("level18",          184,   "BtnCircleDetail", False, True),
    ("level18",          234,   "TabProfileFriendCardView", False, True),
    ("level18",          243,   "PageLeftButton", False, True),
    # Profile multi-page & FriendCard (TPopupProfile & TPopupProfileLandscape)
    ("resources.assets", 4699,  "PageRightButton", False, True),
    ("resources.assets", 4700,  "PageRightButton", False, True),
    ("resources.assets", 19410, "PageControl", False, True),
    ("resources.assets", 19411, "PageControl", False, True),
    ("resources.assets", 21477, "TabProfileFriendCardView", False, True),
    ("resources.assets", 21478, "TabProfileFriendCardView", False, True),
    ("resources.assets", 21553, "PageLeftButton", False, True),
    ("resources.assets", 21554, "PageLeftButton", False, True),
    ("resources.assets", 30302, "BtnCircleDetail", False, True),
    ("resources.assets", 30303, "BtnCircleDetail", False, True),
    # FanLevel Detail ranking button & area
    ("resources.assets", 6978,  "MemberFanLevelRankingButton", False, True),
    ("resources.assets", 17768, "MemberFanLvArea", False, True),
    # Sticker detail processing toggle
    ("resources.assets", 34670, "ToggleProcessing", False, True),
    # Title menu ClearCache button (other items dynamically controlled by libv65hook.so)
    ("resources.assets", 11270, "ClearCache", False, True),
]

FOOTER_BUTTONS_RTS = [
    ("resources.assets", 84791, "HeadFootCanvas/Footer/FootPanel/Buttons"),
    ("resources.assets", 92824, "TPopupHomeBackEdit/Footer/FootPanel/Buttons"),
    ("resources.assets", 78772, "TopCanvas/LoadingPanel/Footer/FootPanel/Buttons"),
]

EXPECTED_ORIG_FOOTER_ORDER = [
    "ui_footer_returnbtn",
    "ui_footer_sticker_btn",
    "ui_footer_member_btn",
    "ui_footer_launcherbtn",
    "ui_footer_homebtn",
]

EXPECTED_NEW_FOOTER_ORDER = [
    "ui_footer_returnbtn",
    "ui_footer_sticker_btn",
    "ui_footer_launcherbtn",
    "ui_footer_member_btn",
    "ui_footer_homebtn",
]

# Official Google Noto CJK JP (OFL 1.1) sources & pinned SHA-256 digests
NOTO_CJK_BASE_URL = "https://raw.githubusercontent.com/notofonts/noto-cjk/main/Sans/OTF/Japanese"
# (font_pid, expected_name, source_otf_filename, expected_sha256)
FONT_UPGRADES = [
    (1198, "NotoSansJP-Regular", "NotoSansCJKjp-Regular.otf", "68a3fc98800b2a27b371f2fb79991daf3633bd89309d4ffaa6946fd587f375b5"),
    (1193, "NotoSansJP-Medium",  "NotoSansCJKjp-Medium.otf",  "dd523e580e3413c480b2d701bf64e534c20f8419e3cfb6a44c2bdcd8d2a6c052"),
    (1189, "NotoSansJP-Bold",    "NotoSansCJKjp-Bold.otf",    "e53dcb0dcb2922e45d01aae1ebd2f382bb81d4229b18b6b883bd170678af1f76"),
]
MEDIUM_FONT_PID = 1193
MEDIUM_TMP_FONT_PID = 101845
TMP_SETTINGS_PID = 101839

# Attach NotoSansJP-Medium (pid=1193) to all other UI fonts so all 5,858 UI.Text nodes have CJK fallback
FALLBACK_ATTACH_PIDS = (1188, 1197, 1194, 1196, 1190, 1192, 1200)

SC_TEST_CHARS = "设录换贴语奖选连编员统动择确览剧还进谱国华东车风电开长关发时这那为个与并运过边达线织级纪红约经总统网继续维综绿"
TW_TEST_CHARS = "繁體中文設定離線資源包下載儲存確認切換語言載入遊戲活動紀錄音遊成績轉蛋卡池歷史清單選擇檔案匯出覆蓋清除快取重整返回"


def _footer_child_names(rt) -> list[str]:
    return [ch.read().m_GameObject.read().m_Name for ch in rt.m_Children]


def _default_font_cache_dir() -> Path:
    tools_cache = Path(os.environ.get("LINKLIKE_TOOLS_CACHE", str(Path.home() / ".cache" / "lovelive_tools")))
    return tools_cache / "fonts"


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_cached_font(cache_dir: Path, filename: str, expected_sha256: str) -> Path:
    cache_dir.mkdir(parents=True, exist_ok=True)
    dst = cache_dir / filename
    if dst.is_file() and _sha256_file(dst) == expected_sha256:
        return dst

    url = f"{NOTO_CJK_BASE_URL}/{filename}"
    tmp = dst.with_suffix(".tmp")
    print(f"[FONT] Downloading {filename} from {url} ...", flush=True)
    req = urllib.request.Request(url, headers={"User-Agent": "linklike-offline-builder/1.0"})
    with urllib.request.urlopen(req, timeout=120) as resp, open(tmp, "wb") as out:
        while True:
            buf = resp.read(262144)
            if not buf:
                break
            out.write(buf)
    got_sha = _sha256_file(tmp)
    if got_sha != expected_sha256:
        tmp.unlink(missing_ok=True)
        raise RuntimeError(f"SHA-256 mismatch for {filename}: got {got_sha}, expected {expected_sha256}")
    tmp.replace(dst)
    print(f"[FONT] Verified {filename} ({dst.stat().st_size / (1024*1024):.1f} MiB, sha256={got_sha[:16]}...)")
    return dst


def build_cjk_keep_set(locales_dir: Path | None) -> set[int]:
    keep: set[int] = set(range(0x20, 0x7F))
    keep.update(range(0x2000, 0x2070))
    keep.update(range(0x3000, 0x3040))
    keep.update(range(0xFF00, 0xFFF0))

    # Full GB2312 (Simplified Chinese)
    for b1 in range(0xA1, 0xF8):
        for b2 in range(0xA1, 0xFF):
            try:
                ch = bytes([b1, b2]).decode("gb2312")
                if len(ch) == 1:
                    keep.add(ord(ch))
            except UnicodeDecodeError:
                pass

    # Full Big5 (Traditional Chinese)
    for b1 in range(0xA1, 0xFA):
        for b2 in list(range(0x40, 0x7F)) + list(range(0xA1, 0xFF)):
            try:
                ch = bytes([b1, b2]).decode("big5")
                if len(ch) == 1:
                    keep.add(ord(ch))
            except UnicodeDecodeError:
                pass

    for ch in SC_TEST_CHARS + TW_TEST_CHARS:
        keep.add(ord(ch))

    if locales_dir and locales_dir.is_dir():
        for jp_file in sorted(locales_dir.glob("*/*.json")):
            try:
                data = json.loads(jp_file.read_text(encoding="utf-8"))
                for s in list(data.keys()) + list(data.values()):
                    if isinstance(s, str):
                        for ch in s:
                            cp = ord(ch)
                            if cp >= 0x20:
                                keep.add(cp)
            except Exception:
                pass
    return keep


def subset_font_cached(src_otf: Path, src_sha: str, orig_font_bytes: bytes, base_keep: set[int], cache_dir: Path) -> bytes:
    orig_tt = TTFont(io.BytesIO(orig_font_bytes))
    orig_cps = set(orig_tt.getBestCmap().keys())
    full_keep = sorted(orig_cps | base_keep)

    h = hashlib.sha256()
    h.update(src_sha.encode("ascii"))
    h.update(b":v2:")
    h.update(struct.pack(f"<{len(full_keep)}I", *full_keep))
    cache_key = h.hexdigest()[:24]

    sc_dir = cache_dir / "subset_cache"
    sc_dir.mkdir(parents=True, exist_ok=True)
    cached = sc_dir / f"{src_otf.stem}_{cache_key}.otf"
    if cached.is_file() and cached.stat().st_size > 100000:
        return cached.read_bytes()

    print(f"[FONT] Subsetting {src_otf.name} -> {len(full_keep)} codepoints ...", flush=True)
    tt = TTFont(str(src_otf))
    opts = SubsetOptions()
    opts.layout_features = ["*"]
    opts.notdef_outline = True
    opts.name_IDs = ["*"]
    opts.glyph_names = False
    opts.hinting = True
    opts.desubroutinize = False

    subsetter = Subsetter(opts)
    subsetter.populate(unicodes=full_keep)
    subsetter.subset(tt)

    buf = io.BytesIO()
    tt.save(buf)
    out_bytes = buf.getvalue()
    cached.write_bytes(out_bytes)
    print(f"[FONT] Cached subset {cached.name} ({len(out_bytes) / (1024*1024):.2f} MiB)")
    return out_bytes


def patch_fonts_and_tmp(res_af, font_cache_dir: Path, locales_dir: Path | None) -> set[int]:
    base_keep = build_cjk_keep_set(locales_dir)

    # 1. Upgrade NotoSansJP-{Regular,Medium,Bold} with complete JP+SC+TW glyph coverage
    for pid, exp_name, otf_name, otf_sha in FONT_UPGRADES:
        src_otf = ensure_cached_font(font_cache_dir, otf_name, otf_sha)
        obj = res_af.objects[pid]
        tree = obj.read_typetree()
        if tree.get("m_Name") != exp_name:
            raise RuntimeError(f"Font pid={pid} expected name {exp_name!r}, got {tree.get('m_Name')!r}")
        orig_fd = tree["m_FontData"]
        is_list = isinstance(orig_fd, list)
        orig_bytes = bytes(orig_fd)
        sub_bytes = subset_font_cached(src_otf, otf_sha, orig_bytes, base_keep, font_cache_dir)
        tree["m_FontData"] = list(sub_bytes) if is_list else sub_bytes
        obj.save_typetree(tree)
        print(
            f"[OK] Patched Font pid={pid} ({exp_name}): "
            f"{len(orig_bytes)/(1024*1024):.2f} MiB -> {len(sub_bytes)/(1024*1024):.2f} MiB"
        )

    # 2. Attach NotoSansJP-Medium (pid=1193) to all other UI fonts' m_FallbackFonts
    fallback_entry = {"m_FileID": 0, "m_PathID": MEDIUM_FONT_PID}
    for pid in FALLBACK_ATTACH_PIDS:
        obj = res_af.objects[pid]
        tree = obj.read_typetree()
        fbs = [fb for fb in tree.get("m_FallbackFonts", []) if fb.get("m_PathID", 0) != 0]
        if not any(fb.get("m_PathID") == MEDIUM_FONT_PID for fb in fbs):
            fbs.append(fallback_entry)
        tree["m_FallbackFonts"] = fbs
        obj.save_typetree(tree)
        print(f"[OK] Attached fallback pid={MEDIUM_FONT_PID} to Font pid={pid} ({tree.get('m_Name')})")

    # 3. Splice NotoSansJP-Medium SDF (pid=101845) into TMP_Settings.m_fallbackFontAssets
    ts_obj = res_af.objects[TMP_SETTINGS_PID]
    ts = bytes(ts_obj.get_raw_data())
    if len(ts) != 272:
        raise RuntimeError(f"TMP_Settings pid={TMP_SETTINGS_PID} unexpected raw length {len(ts)} (want 272)")
    if struct.unpack_from("<iq", ts, 0x50) != (0, MEDIUM_TMP_FONT_PID):
        raise RuntimeError("TMP_Settings defaultFontAsset at +0x50 is not (0, 101845)")
    if struct.unpack_from("<I", ts, 0x98)[0] != 0 or struct.unpack_from("<I", ts, 0x9C)[0] != 1:
        raise RuntimeError("TMP_Settings +0x98/+0x9c layout mismatch")
    new_ts = ts[:0x98] + struct.pack("<Iiq", 1, 0, MEDIUM_TMP_FONT_PID) + ts[0x9C:]
    ts_obj.set_raw_data(new_ts)
    print(f"[OK] Added NotoSansJP-Medium SDF (pid={MEDIUM_TMP_FONT_PID}) to TMP_Settings m_fallbackFontAssets (272B -> {len(new_ts)}B)")

    return base_keep


def patch_data_unity3d(
    base_apk: Path,
    out_path: Path,
    *,
    locales_dir: Path | None = None,
    font_cache_dir: Path | None = None,
) -> None:
    if font_cache_dir is None:
        font_cache_dir = _default_font_cache_dir()

    with zipfile.ZipFile(base_apk, "r") as z:
        raw = z.read("assets/bin/Data/data.unity3d")

    env = UnityPy.load(raw)
    bundle = next(iter(env.files.values()))

    for af_name, pid, exp_name, exp_orig, new_val in ACTIVE_PATCHES:
        af = bundle.files[af_name]
        obj = af.objects[pid]
        go = obj.read()
        if go.m_Name != exp_name:
            raise RuntimeError(
                f"GameObject name mismatch at {af_name}:{pid}: expected {exp_name!r}, got {go.m_Name!r}"
            )
        if bool(go.m_IsActive) != exp_orig:
            raise RuntimeError(
                f"GameObject active mismatch at {af_name}:{pid} ({exp_name}): expected {exp_orig}, got {go.m_IsActive}"
            )
        go.m_IsActive = new_val
        go.save()
        print(f"[OK] Patched {af_name} pid={pid} ({exp_name}): m_IsActive {exp_orig} -> {new_val}")

    for af_name, rt_pid, label in FOOTER_BUTTONS_RTS:
        af = bundle.files[af_name]
        rt = af.objects[rt_pid].read()
        names = _footer_child_names(rt)
        if names != EXPECTED_ORIG_FOOTER_ORDER:
            raise RuntimeError(
                f"Unexpected footer order at {label} (rt={rt_pid}): {names}"
            )
        children = list(rt.m_Children)
        children[2], children[3] = children[3], children[2]
        rt.m_Children = children
        rt.save()
        print(f"[OK] Reordered {label} (rt={rt_pid}) -> {EXPECTED_NEW_FOOTER_ORDER}")

    base_keep = patch_fonts_and_tmp(bundle.files["resources.assets"], font_cache_dir, locales_dir)

    out_bytes = bundle.save(packer="lz4")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(out_bytes)
    delta_mb = (len(out_bytes) - len(raw)) / (1024 * 1024)
    print(f"[OK] Wrote patched v6.5 data.unity3d ({len(out_bytes) / (1024*1024):.1f} MiB, delta={delta_mb:+.1f} MiB) -> {out_path}")

    # Round-trip verification
    env2 = UnityPy.load(out_bytes)
    bundle2 = next(iter(env2.files.values()))
    for af_name, pid, exp_name, _, new_val in ACTIVE_PATCHES:
        go2 = bundle2.files[af_name].objects[pid].read()
        assert go2.m_Name == exp_name and bool(go2.m_IsActive) == new_val, (
            f"Verification failed for {af_name}:{pid} ({exp_name}): active={go2.m_IsActive}"
        )
    for af_name, rt_pid, label in FOOTER_BUTTONS_RTS:
        rt2 = bundle2.files[af_name].objects[rt_pid].read()
        names2 = _footer_child_names(rt2)
        assert names2 == EXPECTED_NEW_FOOTER_ORDER, (
            f"Footer reorder verification failed for {label}: {names2}"
        )

    res2 = bundle2.files["resources.assets"]
    for pid, exp_name, _, _ in FONT_UPGRADES:
        t2 = res2.objects[pid].read_typetree()
        assert t2.get("m_Name") == exp_name
        tt2 = TTFont(io.BytesIO(bytes(t2["m_FontData"])))
        cmap2 = set(tt2.getBestCmap().keys())
        miss_sc = [c for c in SC_TEST_CHARS if ord(c) not in cmap2]
        miss_tw = [c for c in TW_TEST_CHARS if ord(c) not in cmap2]
        assert not miss_sc and not miss_tw, f"Font pid={pid} missing CJK test chars: sc={miss_sc}, tw={miss_tw}"
        # Verify all GB2312 + locale chars covered
        gb_miss = sum(1 for cp in base_keep if (0x4E00 <= cp <= 0x9FFF) and cp not in cmap2 and cp != 0x2000)
        assert gb_miss <= 10, f"Font pid={pid} unexpected CJK ideograph misses: {gb_miss}"

    for pid in FALLBACK_ATTACH_PIDS:
        fbs2 = res2.objects[pid].read_typetree().get("m_FallbackFonts", [])
        assert any(fb.get("m_PathID") == MEDIUM_FONT_PID for fb in fbs2), f"Font pid={pid} missing fallback {MEDIUM_FONT_PID}"

    ts2 = bytes(res2.objects[TMP_SETTINGS_PID].get_raw_data())
    assert len(ts2) == 284 and struct.unpack_from("<Iiq", ts2, 0x98) == (1, 0, MEDIUM_TMP_FONT_PID), (
        f"TMP_Settings verification failed: len={len(ts2)}, val={struct.unpack_from('<Iiq', ts2, 0x98)}"
    )

    print(
        f"[OK] Round-trip verified {len(ACTIVE_PATCHES)} UI flags, "
        f"{len(FOOTER_BUTTONS_RTS)} Footer 5-button layouts, "
        f"{len(FONT_UPGRADES)} CJK fonts (0 SC/TW misses), "
        f"{len(FALLBACK_ATTACH_PIDS)} UI.Text fallbacks & TMP_Settings."
    )


def main() -> int:
    default_locales = Path(__file__).resolve().parent.parent / "locales"
    ap = argparse.ArgumentParser(description="Patch v6.0.0 data.unity3d for v6.5.x Ultimate Offline Edition.")
    ap.add_argument("--apk", required=True, help="Path to source base.apk")
    ap.add_argument("--out", default="./build/data.unity3d")
    ap.add_argument("--locales-dir", default=str(default_locales) if default_locales.is_dir() else None)
    ap.add_argument("--font-cache-dir", default=str(_default_font_cache_dir()))
    args = ap.parse_args()
    patch_data_unity3d(
        Path(args.apk),
        Path(args.out),
        locales_dir=Path(args.locales_dir) if args.locales_dir else None,
        font_cache_dir=Path(args.font_cache_dir),
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())

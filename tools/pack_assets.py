#!/usr/bin/env python3
from __future__ import annotations
"""
Pack, index, or materialize the complete 54,508 Link! Like! assets (30.52 GiB) from the read-only
lovelive_archive directory (merging data/files/D with cdn/android + cdn/raw, prioritizing
cdn/ for the 52 phone-corrupted files).

Modes:
  pack        -> Build semantic named .llpack bundles (<=2 GiB GitHub-compatible, naturally grouped
                 by official catalog.sqlite K/T categories) + sorted binary index (assets.idx)
                 + pack_manifest.json (with exact SHA-256 per pack) + SHA256SUMS-assets.txt.
                 Pass --layout legacy for old assets_00..07.llpack 4 GiB flat slicing.
  index-only  -> Generate deterministic assets.idx + pack_manifest.json without writing 30.5 GiB
                 (optionally merging SHA-256 digests from an existing --from-manifest).
  merge       -> Materialize merged 54,508 files into a flat D/{xx}/{name} directory.
  verify      -> Verify all 54,507 catalog entries exist on disk and match exact byte size S.
"""
import argparse
import base64
import hashlib
import json
import math
import os
import shutil
import sqlite3
import struct
import sys
import zlib
from collections import defaultdict
from pathlib import Path

IDX_MAGIC = b"LLPKIDX1"
DEFAULT_LEGACY_MAX_VOL_BYTES = 4 * 1024 * 1024 * 1024 - (4 * 1024 * 1024)  # 4 GiB - 4 MiB
DEFAULT_SEMANTIC_MAX_VOL_BYTES = 2044 * 1024 * 1024  # 2 GiB - 4 MiB (GitHub Release <2 GiB safe)
DEFAULT_REMOTE_MIRROR = "https://github.com/hot-YUser/linklike-offline/releases/download/v6.5-assets"
RESOURCE_VERSION = "R2606100"
CATALOG_RAW_NAME = "qm4w3hcxdmojgwnao3zlbbneby"
CATALOG_RAW_SIZE = 1600448


def _default_archive() -> str:
    env = os.environ.get("LINKLIKE_ARCHIVE")
    if env:
        return env
    parent_root = Path(__file__).resolve().parents[2]
    if (parent_root / "raw" / "base.apk").is_file():
        return str(parent_root)
    return "./lovelive_archive"

# Official CRC32-BE directory tags decoded from catalog.sqlite column K / T
_KNOWN_CRC_WORDS = [
    "movie", "videoclips", "gacha", "training", "urgetanime", "activityrecord", "storydigestmovie",
    "schoolidolstage", "musiclyricvideo", "tutorialmovie", "home", "introduction", "feslive",
    "sound", "voice", "card", "bgm", "live", "soundtest", "se", "quest", "adv", "preview",
    "images", "full", "half", "middle", "vertical", "sticker", "pack", "effectbackground", "profpartscustom",
    "modeldata", "publish", "spines", "story", "background", "icon", "shadervariantcollections",
    "3d", "storythumbnail", "spriteassets", "text", "rhythmgame", "masterdata", "prefabs",
    "downloadanimations", "watchdesign",
    "png", "jpg", "usm", "acb", "awb", "controller", "spriteatlas", "prefab", "unity", "mat", "playable", "anim", "asset", "shader",
]
_CRC_TO_NAME = {zlib.crc32(w.encode("ascii")) & 0xFFFFFFFF: w for w in _KNOWN_CRC_WORDS}

# Ordered semantic bundle definitions: (bucket_key, group_id, group_label, title, recommended_core)
SEMANTIC_SPECS: list[tuple[str, str, str, str, bool]] = [
    # 1. Core system & UI
    ("core_system_ui",      "core",  "核心與介面",   "系統 UI・譜面・劇情腳本・主資料", True),
    ("shared_textures",     "core",  "核心與介面",   "共用介面與場景貼圖",             True),
    ("images_ui_misc",      "core",  "核心與介面",   "個人檔案・四格漫畫・介面圖",       True),
    ("images_sticker",      "core",  "核心與介面",   "貼紙圖庫（5,265 種）",             False),
    # 2. Cards, Story visuals & 3D
    ("images_card_ui",      "cards", "卡片與 3D",    "卡片縮圖・半身與豎圖",             True),
    ("images_card_full",    "cards", "卡片與 3D",    "全卡片高清立繪（1,593 檔）",       False),
    ("images_gacha",        "cards", "卡片與 3D",    "215 期卡池橫幅與演出背景",         False),
    ("story_visuals",       "cards", "卡片與 3D",    "活動紀錄背景與章節縮圖",           False),
    ("spines_minichara",    "cards", "卡片與 3D",    "卡片鑑賞 MiniChara Spine",         False),
    ("models_3d",           "cards", "卡片與 3D",    "3D 角色模型與服裝",                False),
    ("shared_3d_prefabs",   "cards", "卡片與 3D",    "3D 共用場景・材質與動作",          False),
    # 3. Music & Voices
    ("sound_bgm_live",      "audio", "音樂與語音",   "236 首完整樂曲（音遊／舞台）",     True),
    ("sound_bgm_system",    "audio", "音樂與語音",   "65 首 Home BGM・劇情配樂與試聽",   True),
    ("sound_se_voice_misc", "audio", "音樂與語音",   "關卡與系統音效",                   True),
    ("sound_voice_card",    "audio", "音樂與語音",   "全卡片語音（538 檔）",             False),
    ("sound_voice_adv",     "audio", "音樂與語音",   "活動紀錄 398 話全語音",            False),
    # 4. Movies & Animations
    ("movie_home",          "movie", "影片與演出",   "主畫面動態卡面影片",               False),
    ("movie_introduction",  "movie", "影片與演出",   "成員自我介紹影片",                 False),
    ("movie_feslive",       "movie", "影片與演出",   "Fes×LIVE 演出影片",               False),
    ("movie_misc",          "movie", "影片與演出",   "教學與系統短片",                   False),
    ("movie_lyric_mv",      "movie", "影片與演出",   "舞台歌詞 MV（58 首）",             False),
    ("movie_story_digest",  "movie", "影片與演出",   "劇情總集篇影片（6 部）",           False),
    ("movie_gacha_urget",   "movie", "影片與演出",   "UR 轉蛋獲得演出動畫",              False),
    ("movie_training",      "movie", "影片與演出",   "卡片特訓演出影片",                 False),
    ("movie_gacha_top",     "movie", "影片與演出",   "歷史卡池宣傳影片",                 False),
]
_SPEC_MAP = {row[0]: row for row in SEMANTIC_SPECS}


def encode_leb128(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            break
    return bytes(out)


def compute_cache_name(c: int, l: int, s: int) -> str:
    # From TECHNICAL.md §3.2: base32(MD5(u64be(C) || u64be(L) || LEB128(S))).lower()
    raw = struct.pack(">QQ", c & 0xFFFFFFFFFFFFFFFF, l & 0xFFFFFFFFFFFFFFFF) + encode_leb128(s)
    return base64.b32encode(hashlib.md5(raw).digest()).decode("ascii").rstrip("=").lower()


def _scan_dir_sizes(root: Path) -> dict[str, tuple[Path, int]]:
    out: dict[str, tuple[Path, int]] = {}
    if not root.is_dir():
        return out
    with os.scandir(root) as it:
        for sub in it:
            if not sub.is_dir():
                continue
            with os.scandir(sub.path) as it2:
                for ent in it2:
                    if ent.is_file():
                        out[ent.name] = (Path(ent.path), ent.stat().st_size)
    return out


def classify_asset(k_blob: bytes | None, t_val: int) -> tuple[str, str]:
    """
    Derive (semantic_bucket, sub_sort_key) deterministically from official catalog.sqlite K & T.
    """
    if not k_blob:
        tname = _CRC_TO_NAME.get(t_val & 0xFFFFFFFF, f"0x{t_val & 0xFFFFFFFF:08x}")
        if tname in ("png", "jpg"):
            return "shared_textures", tname
        return "shared_3d_prefabs", tname

    parts = [
        _CRC_TO_NAME.get(int.from_bytes(k_blob[i : i + 4], "big"), f"0x{int.from_bytes(k_blob[i : i + 4], 'big'):08x}")
        for i in range(0, len(k_blob), 4)
    ]
    k_key = "/".join(parts)
    p0 = parts[0]

    if p0 == "movie":
        sub = "/".join(parts[2:]) if len(parts) >= 3 else "other"
        if sub.startswith("gacha/0xeec2df91"):
            return "movie_gacha_top", k_key
        if sub == "training":
            return "movie_training", k_key
        if sub == "gacha/urgetanime":
            return "movie_gacha_urget", k_key
        if sub == "activityrecord/storydigestmovie":
            return "movie_story_digest", k_key
        if sub == "schoolidolstage/musiclyricvideo":
            return "movie_lyric_mv", k_key
        if sub.startswith("home/"):
            return "movie_home", k_key
        if sub == "introduction":
            return "movie_introduction", k_key
        if sub == "feslive":
            return "movie_feslive", k_key
        return "movie_misc", k_key

    if p0 == "sound":
        sub = "/".join(parts[1:3])
        if sub == "voice/card":
            return "sound_voice_card", k_key
        if sub == "voice/adv":
            return "sound_voice_adv", k_key
        if sub == "bgm/live":
            return "sound_bgm_live", k_key
        if len(parts) >= 2 and parts[1] == "bgm":
            return "sound_bgm_system", k_key
        return "sound_se_voice_misc", k_key

    if p0 == "images":
        sub = "/".join(parts[1:3])
        if sub == "card/full":
            return "images_card_full", k_key
        if len(parts) >= 2 and parts[1] == "card":
            return "images_card_ui", k_key
        if len(parts) >= 2 and parts[1] == "sticker":
            return "images_sticker", k_key
        if len(parts) >= 2 and parts[1] == "gacha":
            return "images_gacha", k_key
        return "images_ui_misc", k_key

    if p0 in ("modeldata", "3d"):
        return "models_3d", k_key
    if p0 == "spines":
        return "spines_minichara", k_key
    if p0 in ("story", "storythumbnail"):
        return "story_visuals", k_key
    return "core_system_ui", k_key


def resolve_all_assets(archive_root: Path) -> list[tuple[str, int, int, Path, str, str]]:
    """
    Returns list of (cache_name, R, expected_size, source_path, semantic_bucket, sub_sort_key)
    for all 54,507 catalog rows + non-catalog CDN manifests (54,508 total).
    Always prefers cdn/ when present (handles the 52 phone-corrupted files automatically).
    """
    cat_db = archive_root / "db" / "catalog.sqlite"
    con = sqlite3.connect(f"file:{cat_db}?mode=ro", uri=True)
    rows = con.execute('SELECT "L", "R", "C", "S", "K", "T" FROM "A"').fetchall()
    con.close()

    data_map = _scan_dir_sizes(archive_root / "data" / "com.oddno.lovelive" / "files" / "D")
    cdn_and_map = _scan_dir_sizes(archive_root / "cdn" / "android")
    cdn_raw_map = _scan_dir_sizes(archive_root / "cdn" / "raw")

    resolved: list[tuple[str, int, int, Path, str, str]] = []
    missing = 0
    bad_size = 0

    for l_val, r_val, c_val, s_val, k_blob, t_val in rows:
        name = compute_cache_name(c_val, l_val, s_val)
        cdn_entry = (cdn_and_map if r_val < 128 else cdn_raw_map).get(name)
        phone_entry = data_map.get(name)

        if cdn_entry and cdn_entry[1] == s_val:
            chosen = cdn_entry[0]
        elif phone_entry and phone_entry[1] == s_val:
            chosen = phone_entry[0]
        elif cdn_entry:
            bad_size += 1
            chosen = cdn_entry[0]
        elif phone_entry:
            bad_size += 1
            chosen = phone_entry[0]
        else:
            missing += 1
            continue

        bucket, sub_key = classify_asset(k_blob, t_val)
        resolved.append((name, r_val, s_val, chosen, bucket, sub_key))

    if missing or bad_size:
        raise RuntimeError(f"Asset integrity failure: missing={missing}, bad_size={bad_size}")

    # Also include any non-catalog CDN manifest files (e.g. cdn/raw/qm/qm4w3hcxdmojgwnao3zlbbneby)
    seen = {x[0] for x in resolved}
    for r_code, cmap in ((0, cdn_and_map), (128, cdn_raw_map)):
        for cname, (cpath, csz) in sorted(cmap.items()):
            if len(cname) == 26 and csz > 0 and cname not in seen:
                resolved.append((cname, r_code, csz, cpath, "core_system_ui", "catalog_manifest"))
                seen.add(cname)

    resolved.sort(key=lambda x: x[0])
    return resolved


def resolve_all_assets_fast_index(archive_root: Path) -> list[tuple[str, int, int, Path, str, str]]:
    """
    Fast O(N) metadata-only resolver for index-only mode: reads catalog.sqlite directly
    (plus the single non-catalog catalog raw manifest) without stat()-ing 82,000 files on disk.
    Produces byte-for-byte identical ordering and sizes to resolve_all_assets().
    """
    cat_db = archive_root / "db" / "catalog.sqlite"
    con = sqlite3.connect(f"file:{cat_db}?mode=ro", uri=True)
    rows = con.execute('SELECT "L", "R", "C", "S", "K", "T" FROM "A"').fetchall()
    con.close()

    resolved: list[tuple[str, int, int, Path, str, str]] = []
    seen: set[str] = set()
    dummy = Path(".")
    for l_val, r_val, c_val, s_val, k_blob, t_val in rows:
        name = compute_cache_name(c_val, l_val, s_val)
        bucket, sub_key = classify_asset(k_blob, t_val)
        resolved.append((name, r_val, s_val, dummy, bucket, sub_key))
        seen.add(name)

    cat_raw = archive_root / "cdn" / "raw" / CATALOG_RAW_NAME[:2] / CATALOG_RAW_NAME
    if CATALOG_RAW_NAME not in seen:
        raw_sz = cat_raw.stat().st_size if cat_raw.is_file() else CATALOG_RAW_SIZE
        resolved.append((CATALOG_RAW_NAME, 128, raw_sz, cat_raw, "core_system_ui", "catalog_manifest"))

    resolved.sort(key=lambda x: x[0])
    return resolved


def plan_semantic_packs(
    items: list[tuple[str, int, int, Path, str, str]],
    max_pack_bytes: int = DEFAULT_SEMANTIC_MAX_VOL_BYTES,
) -> list[dict]:
    """
    Group all assets into deterministic semantic packs:
      - Categories <= max_pack_bytes stay as ONE intact pack (<bucket>.llpack).
      - Categories > max_pack_bytes split evenly into ceil(total / max_pack_bytes) packs
        (<bucket>_01.llpack .. _0N.llpack), keeping sub-folder items adjacent.
    """
    grouped: dict[str, list[tuple[str, int, int, Path, str, str]]] = defaultdict(list)
    for it in items:
        grouped[it[4]].append(it)

    planned: list[dict] = []
    pack_id = 0

    for bucket, group_id, group_label, title, rec_core in SEMANTIC_SPECS:
        b_items = grouped.pop(bucket, [])
        if not b_items:
            continue
        # Keep related chapter/series items contiguous inside the pack
        b_items.sort(key=lambda x: (x[5], x[0]))
        total_sz = sum(x[2] for x in b_items)

        if total_sz <= max_pack_bytes:
            parts = [b_items]
        else:
            n_parts = math.ceil(total_sz / max_pack_bytes)
            # Evenly distribute across n_parts while guaranteeing every part <= max_pack_bytes
            parts = [[] for _ in range(n_parts)]
            rem_bytes = total_sz
            cur_idx = 0
            cur_sz = 0
            for idx_item, it in enumerate(b_items):
                sz = it[2]
                rem_after = rem_bytes - sz
                if cur_idx < n_parts - 1 and cur_sz > 0:
                    parts_left = n_parts - 1 - cur_idx
                    ideal_target = (cur_sz + rem_bytes) / (parts_left + 1)
                    # Advance to next part if adding overflows cap OR would be farther from even split
                    # (as long as remaining items still fit comfortably in remaining parts)
                    must_split = (cur_sz + sz > max_pack_bytes)
                    # Note: compare distance to ideal_target; ensure remaining bytes fit in remaining parts
                    even_split = (
                        (cur_sz + sz > ideal_target)
                        and (abs((cur_sz + sz) - ideal_target) > abs(cur_sz - ideal_target))
                        and (rem_bytes <= parts_left * max_pack_bytes)
                    )
                    if must_split or even_split:
                        cur_idx += 1
                        cur_sz = 0
                parts[cur_idx].append(it)
                cur_sz += sz
                rem_bytes = rem_after

            # Verify no part overflowed (fallback: add 1 part if an extreme huge file forced overflow)
            if any(sum(x[2] for x in p) > max_pack_bytes for p in parts):
                # Re-pack greedily with ceiling n_parts + 1
                parts = []
                cur_part: list[tuple[str, int, int, Path, str, str]] = []
                cur_sz = 0
                for it in b_items:
                    if cur_part and cur_sz + it[2] > max_pack_bytes:
                        parts.append(cur_part)
                        cur_part = []
                        cur_sz = 0
                    cur_part.append(it)
                    cur_sz += it[2]
                if cur_part:
                    parts.append(cur_part)

        part_count = len(parts)
        for p_i, p_items in enumerate(parts, 1):
            p_size = sum(x[2] for x in p_items)
            if p_size > max_pack_bytes:
                raise RuntimeError(f"Pack {bucket} part {p_i} size {p_size} exceeds cap {max_pack_bytes}")
            fname = f"{bucket}.llpack" if part_count == 1 else f"{bucket}_{p_i:02d}.llpack"
            p_title = title if part_count == 1 else f"{title}（{p_i}/{part_count}）"
            planned.append({
                "id": pack_id,
                "filename": fname,
                "bucket": bucket,
                "group": group_id,
                "group_label": group_label,
                "title": p_title,
                "core_recommended": rec_core,
                "file_count": len(p_items),
                "size": p_size,
                "sha256": "",
                "items": p_items,
            })
            pack_id += 1

    if grouped:
        raise RuntimeError(f"Unclassified semantic buckets left over: {list(grouped.keys())}")
    return planned


def write_sorted_index(idx_path: Path, entries: list[tuple[bytes, int, int, int]], vol_count: int) -> None:
    # CRITICAL: AssetRouteHandler performs O(log N) binary search over 26-byte ASCII cache_name
    entries_sorted = sorted(entries, key=lambda e: e[0])
    with idx_path.open("wb") as f:
        f.write(IDX_MAGIC)
        f.write(struct.pack("<II", len(entries_sorted), vol_count))
        for name_b, v_i, v_o, v_s in entries_sorted:
            assert len(name_b) == 26
            f.write(name_b)
            f.write(struct.pack("<HQQ", v_i, v_o, v_s))


def cmd_verify(archive_root: Path) -> int:
    items = resolve_all_assets(archive_root)
    total_bytes = sum(x[2] for x in items)
    packs = plan_semantic_packs(items)
    max_p = max(p["size"] for p in packs)
    print(
        f"[OK] Verified {len(items)} assets (54507 catalog + {len(items) - 54507} cdn extras, "
        f"{total_bytes / (1024**3):.2f} GiB), 0 missing, 0 size mismatch; "
        f"semantic layout = {len(packs)} packs (max={max_p / (1024**2):.1f} MiB)."
    )
    return 0


def cmd_pack_semantic(
    archive_root: Path,
    out_dir: Path,
    max_pack_bytes: int,
    default_mirror: str,
    write_blobs: bool,
    from_manifest: Path | None = None,
) -> int:
    items = resolve_all_assets(archive_root) if write_blobs else resolve_all_assets_fast_index(archive_root)
    packs = plan_semantic_packs(items, max_pack_bytes=max_pack_bytes)
    out_dir.mkdir(parents=True, exist_ok=True)

    existing_sha: dict[str, tuple[int, str]] = {}
    if from_manifest and from_manifest.is_file():
        mf = json.loads(from_manifest.read_text(encoding="utf-8"))
        for p in mf.get("packs", []):
            if p.get("filename") and p.get("sha256"):
                existing_sha[p["filename"]] = (int(p.get("size", -1)), str(p["sha256"]))

    entries: list[tuple[bytes, int, int, int]] = []
    buf_size = 4 * 1024 * 1024
    total_written = 0

    for p in packs:
        pack_id = p["id"]
        fname = p["filename"]
        p_items = p["items"]
        pack_off = 0

        if write_blobs:
            pack_path = out_dir / fname
            h = hashlib.sha256()
            with pack_path.open("wb") as vf:
                for name, _r, sz, src_path, _b, _sk in p_items:
                    entry_off = pack_off
                    with src_path.open("rb") as sf:
                        while True:
                            chunk = sf.read(buf_size)
                            if not chunk:
                                break
                            vf.write(chunk)
                            h.update(chunk)
                            pack_off += len(chunk)
                            total_written += len(chunk)
                    assert pack_off - entry_off == sz, f"Short read on {src_path}"
                    entries.append((name.encode("ascii"), pack_id, entry_off, sz))
            assert pack_off == p["size"], f"Size mismatch on {fname}: {pack_off} vs {p['size']}"
            p["sha256"] = h.hexdigest()
            print(
                f"  [{pack_id + 1:2d}/{len(packs)}] {fname:32s}  {p['file_count']:5d} files  "
                f"{p['size'] / (1024**2):7.1f} MiB  sha256={p['sha256'][:16]}...",
                flush=True,
            )
        else:
            for name, _r, sz, _src_path, _b, _sk in p_items:
                entries.append((name.encode("ascii"), pack_id, pack_off, sz))
                pack_off += sz
            assert pack_off == p["size"]
            prev = existing_sha.get(fname)
            if prev and prev[0] == p["size"]:
                p["sha256"] = prev[1]

    idx_path = out_dir / "assets.idx"
    write_sorted_index(idx_path, entries, len(packs))

    manifest_packs = [
        {
            "id": p["id"],
            "filename": p["filename"],
            "bucket": p["bucket"],
            "group": p["group"],
            "group_label": p["group_label"],
            "title": p["title"],
            "core_recommended": p["core_recommended"],
            "file_count": p["file_count"],
            "size": p["size"],
            "sha256": p["sha256"],
        }
        for p in packs
    ]
    manifest = {
        "format_version": 2,
        "resource_version": RESOURCE_VERSION,
        "total_assets": len(entries),
        "total_bytes": sum(p["size"] for p in packs),
        "default_mirrors": [default_mirror.rstrip("/")],
        "packs": manifest_packs,
    }
    manifest_path = out_dir / "pack_manifest.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    if write_blobs:
        sums_lines = [f"{p['sha256']}  {p['filename']}" for p in packs]
        idx_sha = hashlib.sha256(idx_path.read_bytes()).hexdigest()
        mf_sha = hashlib.sha256(manifest_path.read_bytes()).hexdigest()
        sums_lines.append(f"{idx_sha}  assets.idx")
        sums_lines.append(f"{mf_sha}  pack_manifest.json")
        (out_dir / "SHA256SUMS-assets.txt").write_text("\n".join(sums_lines) + "\n", encoding="utf-8")
        print(
            f"[OK] Packed {len(entries)} files ({total_written / (1024**3):.2f} GiB) into "
            f"{len(packs)} semantic packs + assets.idx + pack_manifest.json + SHA256SUMS-assets.txt"
        )
    else:
        print(
            f"[OK] Generated semantic index ({len(entries)} entries, {len(packs)} packs) -> "
            f"{idx_path} + {manifest_path}"
        )
    return 0


def cmd_pack_legacy(archive_root: Path, out_dir: Path, max_vol_bytes: int, limit: int | None) -> int:
    items = resolve_all_assets(archive_root)
    if limit is not None:
        items = items[:limit]
    out_dir.mkdir(parents=True, exist_ok=True)

    entries: list[tuple[bytes, int, int, int]] = []
    vol_idx = 0
    vol_off = 0
    vol_path = out_dir / f"assets_{vol_idx:02d}.llpack"
    vf = vol_path.open("wb")
    total_written = 0
    buf_size = 4 * 1024 * 1024

    try:
        for i, (name, _r, sz, src_path, _b, _sk) in enumerate(items, 1):
            if vol_off > 0 and vol_off + sz > max_vol_bytes:
                vf.close()
                vol_idx += 1
                vol_off = 0
                vol_path = out_dir / f"assets_{vol_idx:02d}.llpack"
                vf = vol_path.open("wb")

            entry_off = vol_off
            with src_path.open("rb") as sf:
                while True:
                    chunk = sf.read(buf_size)
                    if not chunk:
                        break
                    vf.write(chunk)
                    vol_off += len(chunk)
                    total_written += len(chunk)

            assert vol_off - entry_off == sz, f"Short read on {src_path}"
            entries.append((name.encode("ascii"), vol_idx, entry_off, sz))
            if i % 5000 == 0 or i == len(items):
                print(f"  packed {i}/{len(items)} ({total_written / (1024**3):.2f} GiB, vol={vol_idx})", flush=True)
    finally:
        vf.close()

    vol_count = vol_idx + 1
    idx_path = out_dir / "assets.idx"
    write_sorted_index(idx_path, entries, vol_count)
    print(f"[OK] Packed {len(entries)} files into {vol_count} legacy volumes + {idx_path} ({idx_path.stat().st_size} B)")
    return 0


def cmd_merge(archive_root: Path, out_dir: Path, hardlink: bool) -> int:
    items = resolve_all_assets(archive_root)
    out_dir.mkdir(parents=True, exist_ok=True)
    for i, (name, _r, sz, src_path, _b, _sk) in enumerate(items, 1):
        sub_dir = out_dir / name[:2]
        sub_dir.mkdir(exist_ok=True)
        dst = sub_dir / name
        if dst.is_file() and dst.stat().st_size == sz:
            continue
        if hardlink:
            os.link(src_path, dst)
        else:
            shutil.copyfile(src_path, dst)
        if i % 5000 == 0 or i == len(items):
            print(f"  merged {i}/{len(items)}", flush=True)
    print(f"[OK] Merged {len(items)} files into {out_dir}")
    return 0


def cmd_unpack(pack_dir: Path, out_dir: Path) -> int:
    idx_data = (pack_dir / "assets.idx").read_bytes()
    if not idx_data.startswith(IDX_MAGIC):
        raise RuntimeError(f"Invalid assets.idx magic in {pack_dir}")
    entry_count, vol_count = struct.unpack_from("<II", idx_data, len(IDX_MAGIC))
    mf_path = pack_dir / "pack_manifest.json"
    if mf_path.is_file():
        mf = json.loads(mf_path.read_text(encoding="utf-8"))
        pack_names = {int(p["id"]): str(p["filename"]) for p in mf.get("packs", [])}
    else:
        pack_names = {i: f"assets_{i:02d}.llpack" for i in range(vol_count)}

    by_pack: dict[int, list[tuple[str, int, int]]] = defaultdict(list)
    pos = len(IDX_MAGIC) + 8
    for _ in range(entry_count):
        name_b, pack_id, offset, size = struct.unpack_from("<26sHQQ", idx_data, pos)
        pos += 44
        by_pack[pack_id].append((name_b.decode("ascii"), offset, size))

    out_dir.mkdir(parents=True, exist_ok=True)
    restored = 0
    buf_size = 4 * 1024 * 1024
    for pack_id in sorted(by_pack):
        pack_path = pack_dir / pack_names[pack_id]
        items = sorted(by_pack[pack_id], key=lambda x: x[1])
        with pack_path.open("rb") as pf:
            for name, offset, size in items:
                sub = out_dir / name[:2]
                sub.mkdir(exist_ok=True)
                dst = sub / name
                if dst.is_file() and dst.stat().st_size == size:
                    restored += 1
                    continue
                pf.seek(offset)
                rem = size
                with dst.open("wb") as df:
                    while rem > 0:
                        chunk = pf.read(min(buf_size, rem))
                        if not chunk:
                            raise EOFError(f"Unexpected EOF in {pack_path} for {name}")
                        df.write(chunk)
                        rem -= len(chunk)
                restored += 1
    print(f"[OK] Unpacked {restored}/{entry_count} files into {out_dir}")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="Verify, pack (.llpack), unpack, index, or merge Link! Like! offline assets.")
    ap.add_argument("--archive", default=_default_archive(), help="Read-only lovelive_archive root")
    sub = ap.add_subparsers(dest="cmd", required=True)

    sub.add_parser("verify", help="Verify all 54,507 catalog assets and semantic pack plan")

    p_pack = sub.add_parser("pack", help="Pack into semantic (default) or legacy .llpack bundles + assets.idx")
    p_pack.add_argument("--out-dir", required=True)
    p_pack.add_argument("--layout", choices=["semantic", "legacy"], default="semantic")
    p_pack.add_argument("--max-vol-mb", type=int, default=None, help="Max volume size in MiB (default: 2044 semantic, 4092 legacy)")
    p_pack.add_argument("--default-mirror", default=DEFAULT_REMOTE_MIRROR)
    p_pack.add_argument("--limit", type=int, default=None, help="Legacy mode only: pack first N files")

    p_idx = sub.add_parser("index-only", help="Generate deterministic semantic assets.idx + pack_manifest.json without writing .llpack blobs")
    p_idx.add_argument("--out-dir", required=True)
    p_idx.add_argument("--max-vol-mb", type=int, default=2044)
    p_idx.add_argument("--default-mirror", default=DEFAULT_REMOTE_MIRROR)
    p_idx.add_argument("--from-manifest", default=None, help="Optional existing pack_manifest.json to copy SHA-256 digests from")

    p_merge = sub.add_parser("merge", help="Merge into flat D/{xx}/{name} directory")
    p_merge.add_argument("--out-dir", required=True)
    p_merge.add_argument("--hardlink", action="store_true")

    p_unpack = sub.add_parser("unpack", help="Losslessly extract single D/{xx}/{name} files from .llpack + assets.idx")
    p_unpack.add_argument("--pack-dir", required=True)
    p_unpack.add_argument("--out-dir", required=True)

    args = ap.parse_args()
    if args.cmd == "unpack":
        return cmd_unpack(Path(args.pack_dir), Path(args.out_dir))
    root = Path(args.archive)
    if args.cmd == "verify":
        return cmd_verify(root)
    if args.cmd == "pack":
        if args.layout == "legacy":
            max_b = (args.max_vol_mb * 1024 * 1024) if args.max_vol_mb else DEFAULT_LEGACY_MAX_VOL_BYTES
            return cmd_pack_legacy(root, Path(args.out_dir), max_b, args.limit)
        max_b = (args.max_vol_mb * 1024 * 1024) if args.max_vol_mb else DEFAULT_SEMANTIC_MAX_VOL_BYTES
        return cmd_pack_semantic(root, Path(args.out_dir), max_b, args.default_mirror, write_blobs=True)
    if args.cmd == "index-only":
        max_b = args.max_vol_mb * 1024 * 1024
        fm = Path(args.from_manifest) if args.from_manifest else None
        return cmd_pack_semantic(root, Path(args.out_dir), max_b, args.default_mirror, write_blobs=False, from_manifest=fm)
    if args.cmd == "merge":
        return cmd_merge(root, Path(args.out_dir), args.hardlink)
    return 1


if __name__ == "__main__":
    sys.exit(main())

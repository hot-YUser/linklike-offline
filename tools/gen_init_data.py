#!/usr/bin/env python3
"""
Generate zero-PII, deterministic offline initialization artifacts from read-only lovelive_archive DBs:
  1. Fixed public 256-byte seeds for all 4 LocalDataStorageProvider domains
  2. SQLCipher-encrypted settings / catalog / masterdata DBs using exact game filenames & keys
     (verified: filename = base32(md5(seed)).lower(), raw_key = sha256(seed))
  3. Plaintext read-only masterdata_ro.sqlite for the embedded local HTTP server
  4. Manifest JSON (seeds.json) mapping PlayerPrefs keys -> Base64 seeds & DB filenames
"""
import argparse
import base64
import hashlib
import json
import os
import shutil
import sqlite3
import struct
import sys
from pathlib import Path

try:
    import sqlcipher3
except ImportError:
    sys.stderr.write("ERROR: sqlcipher3 not installed. Install sqlcipher3 in your Python environment.\n")
    sys.exit(1)

# Exact PlayerPrefs keys produced by LocalDataStorageProvider.GenPrefsKeyForDomain(domain)
# Verified against original com.oddno.lovelive.v2.playerprefs.xml and TECHNICAL.md
DOMAIN_PREFS_KEYS = {
    "settings": "y+Bv+i7aGj9up6h6jXWU8u7b6F8=",
    "catalog": "JWbAatNSI1NpHhCdU+gJllY0BTU=",
    "masterdata": "Dr+cmYmVx+1kQ8uTmoYADAduWVk=",
    "delete": "hG1f/EhHSbxWjvWkBSIDPYk9JtE=",
}


def _default_archive() -> str:
    env = os.environ.get("LINKLIKE_ARCHIVE")
    if env:
        return env
    parent_root = Path(__file__).resolve().parents[2]
    if (parent_root / "raw" / "base.apk").is_file():
        return str(parent_root)
    return "./lovelive_archive"

RESOURCE_VERSION = "R2606100@MVUWvzmloZqHgjY6LMlGtcDXYQ=="
MASTER_REVISION = 3
# 9999-12-30T14:59:59Z (23:59 JST / 22:59 UTC+8): overflow-safe across UTC-12..UTC+14 in C# DateTime.ToLocalTime()
OFFLINE_END_TICKS = 3155377787990000000
OFFLINE_START_CLAMP = 639180000000000000  # 2026-06-24 (<= fixed closing-day server time 2026-06-30)
PERMANENT_TICK_THRESHOLD = 640000000000000000  # >= 2029-01 (identifies official long-term/permanent EndTime sentinels)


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
    raw = struct.pack(">QQ", c & 0xFFFFFFFFFFFFFFFF, l & 0xFFFFFFFFFFFFFFFF) + encode_leb128(s)
    return base64.b32encode(hashlib.md5(raw).digest()).decode("ascii").rstrip("=").lower()


def patch_offline_masterdata(db_path: Path) -> None:
    """
    Prepare generated offline masterdata copy (never touching read-only archive DBs):
      1. Extend Gacha / SelectTicket / ExchangePoint / final-era & permanent EndTime windows
         to 9999-12-30T14:59:59Z so the offline app remains fully playable past 2036 & under realtime clock.
      2. Fix the 2 placeholder-2035 StartTime rows (1040401, 1040402) to their true 2024-12 era.
      3. Re-number GachaSeries.OrderId = 1..215 strictly newest -> oldest (StartTime DESC, Id DESC)
         so all 215 historical banners display in clean chronological order instead of duplicated monthly OrderIds.
    """
    con = sqlite3.connect(str(db_path))
    try:
        # 1a. Fix the 2 placeholder-2035 StartTime rows in GachaSeries (2023 Winter Revival released late 2024)
        con.execute(
            'UPDATE "GachaSeries" SET "StartTime" = 638712000000000000 WHERE "StartTime" > ?',
            (OFFLINE_START_CLAMP,),
        )
        # 1b. Re-number GachaSeries.OrderId = 1..N strictly newest -> oldest
        ordered_ids = [
            r[0]
            for r in con.execute('SELECT "Id" FROM "GachaSeries" ORDER BY "StartTime" DESC, "Id" DESC').fetchall()
        ]
        con.executemany(
            'UPDATE "GachaSeries" SET "OrderId" = ? WHERE "Id" = ?',
            [(idx, gid) for idx, gid in enumerate(ordered_ids, start=1)],
        )

        # 2a. Extend all Gacha / SelectTicket / ExchangePoint / Shop / Final-era tables to year 9999
        full_extend = [
            ("GachaSeries", "EndTime"),
            ("ExchangePointRate", "EndTime"),
            ("ExchangePointConvert", "ConvertTime"),
            ("SelectTicketSeries", "EndTime"),
            ("SelectTicketExchangeRate", "EndTime"),
            ("SIsCaStoreDatas", "EndTime"),
            ("SDDisplaySetting", "EndTime"),
        ]
        for tbl, col in full_extend:
            con.execute(f'UPDATE "{tbl}" SET "{col}" = ? WHERE "{col}" < ?', (OFFLINE_END_TICKS, OFFLINE_END_TICKS))

        # 2b. Extend final closing-era rows so realtime clock (2026-12 / 2036+) keeps Chapter/LoginBonus/HomeBGM active
        final_rows = [
            ("ChapterPortalDatas", "EndTime", 100031),
            ("Chapters", "EndTime", 10003),
            ("LoginBonuses", "EndTime", 101002),
            ("Generations", "EndTime", 1059),
            ("HomeBgms", "EndTime", 301024),
            ("Seasons", "EndTime", 10513),
        ]
        for tbl, col, row_id in final_rows:
            con.execute(f'UPDATE "{tbl}" SET "{col}" = ? WHERE "Id" = ?', (OFFLINE_END_TICKS, row_id))

        # 2c. Extend EVERY permanent .NET-tick deadline (>= 2029) across all masterdata tables to year 9999
        #     (strictly filters >= 640000000000000000 so flags like 0/1/2 or ms durations like 15000 are never touched)
        tick_col_keys = (
            "EndTime",
            "CloseTime",
            "ConvertTime",
            "ReleaseEndTime",
            "AvailableEndTime",
            "VariantEndTime",
            "DisplayEndTime",
            "CountEndTime",
            "ShowSeasonFanLvEndTime",
            "CurrentStudentOverrideEndTime",
            "ReleaseDeckEndTime",
        )
        tables = [r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()]
        for tbl in tables:
            cols = [c[1] for c in con.execute(f'PRAGMA table_info("{tbl}")').fetchall()]
            for col in cols:
                if col in tick_col_keys:
                    con.execute(
                        f'UPDATE "{tbl}" SET "{col}" = ? WHERE "{col}" >= ? AND "{col}" < ?',
                        (OFFLINE_END_TICKS, PERMANENT_TICK_THRESHOLD, OFFLINE_END_TICKS),
                    )
        con.commit()
    finally:
        con.close()


def make_fixed_seed(label: str) -> bytes:
    """Deterministically generate a 256-byte public seed (zero PII, reproducible across installs)."""
    chunks = []
    for i in range(8):
        chunks.append(hashlib.sha256(f"LinkLikeOffline::v6.0.0::{label}::{i}".encode("utf-8")).digest())
    seed = b"".join(chunks)
    assert len(seed) == 256
    return seed


def seed_to_filename(seed: bytes) -> str:
    return base64.b32encode(hashlib.md5(seed).digest()).decode("ascii").rstrip("=").lower()


def seed_to_raw_key_hex(seed: bytes) -> str:
    return hashlib.sha256(seed).hexdigest().upper()


def encrypt_sqlite_to_sqlcipher(src_plain: Path, dst_enc: Path, raw_key_hex: str) -> None:
    if dst_enc.exists():
        dst_enc.unlink()
    dst_enc.parent.mkdir(parents=True, exist_ok=True)
    # Use sqlcipher3 sqlcipher_export to preserve exact schema, indexes, types, and rows
    con = sqlcipher3.connect(str(src_plain))
    try:
        con.execute(f"ATTACH DATABASE '{dst_enc}' AS encrypted KEY \"x'{raw_key_hex}'\";")
        con.execute("SELECT sqlcipher_export('encrypted');")
        con.execute("DETACH DATABASE encrypted;")
    finally:
        con.close()


def verify_sqlcipher_db(db_path: Path, raw_key_hex: str, check_sql: str) -> int:
    con = sqlcipher3.connect(str(db_path))
    try:
        con.execute(f"PRAGMA key = \"x'{raw_key_hex}'\";")
        row = con.execute(check_sql).fetchone()
        assert row is not None and row[0] > 0, f"Verification query failed on {db_path}: {row}"
        return int(row[0])
    finally:
        con.close()


def build_clean_settings_plain(dst: Path) -> None:
    if dst.exists():
        dst.unlink()
    con = sqlite3.connect(str(dst))
    try:
        con.execute('CREATE TABLE "D" (\n"K" varchar primary key not null ,\n"V" varchar )')
        # Zero-PII clean default settings; anonymous IDs & exact resource version
        rows = [
            ("ID:PLAYER_ID", "100000001"),
            ("ID:DEVICE_SPECIFIC_ID", "00000000-0000-4000-8000-000000000001"),
            ("CC:RequestedResourceVersion", RESOURCE_VERSION),
            ("CC:CachedResourceVersion", RESOURCE_VERSION),
            ("USR:PlayerName", "蓮ノ空ファン"),
            ("USR:ProfileComment", "よろしくお願いします！"),
            ("USR:renderTextureQuality", "High"),
            ("USR:silentModePlayAudioEnable", "False"),
            ("USR:IsSkillAuto", "False"),
            ("USR:IsHeartAuto", "True"),
            ("USR:RhythmGameMusicSortType", "JapaneseOrder"),
            ("USR:RhythmGameMusicDifficulty", "2"),
            ("USR:RhythmGameSelectedDeckIndex", "0"),
            ("USR:RhythmGameSelectedMusicId", "103103"),
            ("USR:RhythmGameShouldOpenMultiFingerPopup", "False"),
            ("USR:SimpleMovieIsPortrait", "False"),
            ("USR:PlayingHomeBgm", '{"bgmId":1,"playTarget":0,"playMode":2}'),
            ("USR:StaminaMaxPushFlg", "False"),
            ("USR:IsAdjustSendLinkLikeId", "False"),
        ]
        con.executemany('INSERT INTO "D" ("K", "V") VALUES (?, ?)', rows)
        con.commit()
    finally:
        con.close()


def build_clean_catalog_plain(src_catalog: Path, dst: Path, all_downloaded: bool) -> int:
    if dst.exists():
        dst.unlink()
    shutil.copyfile(src_catalog, dst)
    con = sqlite3.connect(str(dst))
    try:
        flag = 1 if all_downloaded else 0
        # For Mode A/B (on-demand via embedded local HTTP server), R=192 (encrypted raw: masterdata/charts/stories)
        # is small (~14 MB total) and can either be fetched on-demand or pre-cached; setting F=flag uniformly is clean.
        con.execute('UPDATE "A" SET "F" = ?', (flag,))
        cnt = con.execute('SELECT COUNT(*) FROM "A"').fetchone()[0]
        con.commit()
        con.execute("VACUUM")
        return cnt
    finally:
        con.close()


def main() -> int:
    ap = argparse.ArgumentParser(description="Generate clean offline SQLCipher DBs and seed manifest.")
    ap.add_argument("--archive", default=_default_archive(), help="Read-only archive root")
    ap.add_argument("--out-dir", default="./build/offline_init", help="Output directory")
    ap.add_argument(
        "--catalog-mode",
        choices=["ondemand", "preloaded"],
        default="ondemand",
        help="ondemand sets catalog F=0 (fetch via local HTTP server); preloaded sets F=1 (direct LoadFromFile)",
    )
    args = ap.parse_args()

    archive = Path(args.archive)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    # Run all heavy SQLite/SQLCipher writes on fast Linux ext4 /tmp, then copy finished files to out_dir
    tmp_dir = Path("/tmp/lovelive_gen_init_tmp")
    shutil.rmtree(tmp_dir, ignore_errors=True)
    (tmp_dir / "M").mkdir(parents=True, exist_ok=True)
    (tmp_dir / "M_preloaded").mkdir(parents=True, exist_ok=True)

    manifest = {
        "resource_version": RESOURCE_VERSION,
        "master_revision": MASTER_REVISION,
        "catalog_mode": args.catalog_mode,
        "domains": {},
    }

    seeds = {}
    for domain, prefs_key in DOMAIN_PREFS_KEYS.items():
        seed = make_fixed_seed(domain)
        fname = seed_to_filename(seed)
        key_hex = seed_to_raw_key_hex(seed)
        seeds[domain] = (seed, fname, key_hex)
        manifest["domains"][domain] = {
            "prefs_key": prefs_key,
            "seed_b64": base64.b64encode(seed).decode("ascii"),
            "db_filename": fname,
            "raw_key_sha256_prefix": key_hex[:12],
        }

    # Copy source DBs to fast /tmp once
    src_cat_tmp = tmp_dir / "src_catalog.sqlite"
    src_mas_tmp = tmp_dir / "src_masterdata.sqlite"
    shutil.copyfile(archive / "db" / "catalog.sqlite", src_cat_tmp)
    shutil.copyfile(archive / "db" / "masterdata.sqlite", src_mas_tmp)

    # 1. Clean settings DB
    settings_plain = tmp_dir / "settings_clean.sqlite"
    build_clean_settings_plain(settings_plain)
    _, s_name, s_key = seeds["settings"]
    s_dst = tmp_dir / "M" / s_name
    encrypt_sqlite_to_sqlcipher(settings_plain, s_dst, s_key)
    s_rows = verify_sqlcipher_db(s_dst, s_key, 'SELECT COUNT(*) FROM "D"')
    print(f"[OK] settings   -> M/{s_name} ({s_rows} rows, {s_dst.stat().st_size} B)")

    # 2. Clean catalog DB (ondemand or preloaded)
    catalog_plain = tmp_dir / "catalog_clean.sqlite"
    build_clean_catalog_plain(src_cat_tmp, catalog_plain, all_downloaded=(args.catalog_mode == "preloaded"))
    _, c_name, c_key = seeds["catalog"]
    c_dst = tmp_dir / "M" / c_name
    encrypt_sqlite_to_sqlcipher(catalog_plain, c_dst, c_key)
    c_rows = verify_sqlcipher_db(c_dst, c_key, 'SELECT COUNT(*) FROM "A"')
    assert c_rows == 54507, f"Expected 54507 catalog rows, got {c_rows}"
    print(f"[OK] catalog    -> M/{c_name} ({c_rows} rows, mode={args.catalog_mode}, {c_dst.stat().st_size} B)")

    # Also build preloaded (F=1) encrypted copy for Mode C instant toggle
    catalog_f1_plain = tmp_dir / "catalog_f1.sqlite"
    build_clean_catalog_plain(src_cat_tmp, catalog_f1_plain, all_downloaded=True)
    c_f1_dst = tmp_dir / "M_preloaded" / c_name
    encrypt_sqlite_to_sqlcipher(catalog_f1_plain, c_f1_dst, c_key)
    verify_sqlcipher_db(c_f1_dst, c_key, 'SELECT COUNT(*) FROM "A" WHERE "F"=1')
    print(f"[OK] catalog_f1 -> M_preloaded/{c_name} (54507 F=1 rows)")

    # 3. Masterdata DB (patch historical Gacha/SelectTicket EndTime in temp copy only!)
    patch_offline_masterdata(src_mas_tmp)
    _, m_name, m_key = seeds["masterdata"]
    m_dst = tmp_dir / "M" / m_name
    encrypt_sqlite_to_sqlcipher(src_mas_tmp, m_dst, m_key)
    m_cards = verify_sqlcipher_db(m_dst, m_key, 'SELECT COUNT(*) FROM "CardDatas"')
    print(f"[OK] masterdata -> M/{m_name} ({m_cards} CardDatas, rev={MASTER_REVISION}, {m_dst.stat().st_size} B)")

    # Copy outputs atomically to out_dir
    (out_dir / "M").mkdir(parents=True, exist_ok=True)
    (out_dir / "M_preloaded").mkdir(parents=True, exist_ok=True)
    shutil.copyfile(s_dst, out_dir / "M" / s_name)
    shutil.copyfile(c_dst, out_dir / "M" / c_name)
    shutil.copyfile(m_dst, out_dir / "M" / m_name)
    shutil.copyfile(c_f1_dst, out_dir / "M_preloaded" / c_name)

    # Enrich plaintext masterdata_ro.sqlite with AssetSizes(L, S, N, R) for exact movie size & lazy .usm lookup
    master_ro_tmp = tmp_dir / "masterdata_ro_v65.sqlite"
    shutil.copyfile(src_mas_tmp, master_ro_tmp)
    con_ro = sqlite3.connect(str(master_ro_tmp))
    try:
        con_ro.execute('DROP TABLE IF EXISTS "AssetSizes"')
        con_ro.execute('CREATE TABLE "AssetSizes" ("L" INTEGER PRIMARY KEY NOT NULL, "S" INTEGER NOT NULL, "N" TEXT NOT NULL, "R" INTEGER NOT NULL)')
        con_cat = sqlite3.connect(str(src_cat_tmp))
        try:
            raw_rows = con_cat.execute('SELECT "L", "C", "S", "R" FROM "A"').fetchall()
        finally:
            con_cat.close()
        rows_lsnr = [(l_val, s_val, compute_cache_name(c_val, l_val, s_val), r_val) for (l_val, c_val, s_val, r_val) in raw_rows]
        con_ro.executemany('INSERT OR REPLACE INTO "AssetSizes" ("L", "S", "N", "R") VALUES (?, ?, ?, ?)', rows_lsnr)
        con_ro.commit()
    finally:
        con_ro.close()
    shutil.copyfile(master_ro_tmp, out_dir / "masterdata_ro.sqlite")
    print(f"[OK] master_ro  -> masterdata_ro.sqlite ({(out_dir / 'masterdata_ro.sqlite').stat().st_size} B, +{len(rows_lsnr)} AssetSizes)")

    # 4. Write manifest JSON
    manifest_path = out_dir / "seeds.json"
    manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"[OK] seeds.json -> {manifest_path}")

    shutil.rmtree(tmp_dir, ignore_errors=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())

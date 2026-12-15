#!/usr/bin/env python3
from __future__ import annotations
"""
Pack or materialize the complete 54,507 Link! Like! assets (30.52 GiB) from the read-only
lovelive_archive directory (merging data/files/D with cdn/android + cdn/raw, prioritizing
cdn/ for the 52 phone-corrupted files).

Modes:
  pack    -> Build uncompressed <=4 GiB volumes (assets_00.llpack ..) + compact binary index
             (assets.idx) for fast USB copy to unrooted Android /sdcard/Download/LinkLikeOffline/
  merge   -> Materialize merged 54,507 files into a directory (e.g. for Mode C / adb push)
  verify  -> Verify all 54,507 catalog entries exist on disk and match exact byte size S
"""
import argparse
import base64
import hashlib
import os
import shutil
import sqlite3
import struct
import sys
from pathlib import Path

IDX_MAGIC = b"LLPKIDX1"
MAX_VOL_BYTES = 4 * 1024 * 1024 * 1024 - (4 * 1024 * 1024)  # 4 GiB - 4 MiB (FAT32-safe)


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


def resolve_all_assets(archive_root: Path) -> list[tuple[str, int, int, Path]]:
    """
    Returns list of (cache_name, R, expected_size, source_path) for all 54,507 catalog rows.
    Always prefers cdn/ when present (handles the 52 phone-corrupted files automatically).
    """
    cat_db = archive_root / "db" / "catalog.sqlite"
    con = sqlite3.connect(f"file:{cat_db}?mode=ro", uri=True)
    rows = con.execute('SELECT "L", "R", "C", "S" FROM "A"').fetchall()
    con.close()

    data_map = _scan_dir_sizes(archive_root / "data" / "com.oddno.lovelive" / "files" / "D")
    cdn_and_map = _scan_dir_sizes(archive_root / "cdn" / "android")
    cdn_raw_map = _scan_dir_sizes(archive_root / "cdn" / "raw")

    resolved: list[tuple[str, int, int, Path]] = []
    missing = 0
    bad_size = 0

    for l_val, r_val, c_val, s_val in rows:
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

        resolved.append((name, r_val, s_val, chosen))

    if missing or bad_size:
        raise RuntimeError(f"Asset integrity failure: missing={missing}, bad_size={bad_size}")

    # Also include any non-catalog CDN manifest files (e.g. cdn/raw/qm/qm4w3hcxdmojgwnao3zlbbneby)
    seen = {x[0] for x in resolved}
    for r_code, cmap in ((0, cdn_and_map), (128, cdn_raw_map)):
        for cname, (cpath, csz) in cmap.items():
            if len(cname) == 26 and csz > 0 and cname not in seen:
                resolved.append((cname, r_code, csz, cpath))
                seen.add(cname)

    resolved.sort(key=lambda x: x[0])
    return resolved


def cmd_verify(archive_root: Path) -> int:
    items = resolve_all_assets(archive_root)
    total_bytes = sum(x[2] for x in items)
    print(f"[OK] Verified {len(items)} assets (54507 catalog + {len(items) - 54507} cdn extras, {total_bytes / (1024**3):.2f} GiB), 0 missing, 0 size mismatch.")
    return 0


def cmd_pack(archive_root: Path, out_dir: Path, max_vol_bytes: int, limit: int | None) -> int:
    items = resolve_all_assets(archive_root)
    if limit is not None:
        items = items[:limit]
    out_dir.mkdir(parents=True, exist_ok=True)

    # Index binary format (sorted by 26-byte ASCII cache_name for O(log N) binary search in Java):
    # Header: 8B magic ("LLPKIDX1") + 4B uint32 entry_count + 4B uint32 vol_count
    # Entry (44 bytes fixed):
    #   26B ASCII cache_name
    #    2B uint16 volume_index
    #    8B uint64 offset_in_volume
    #    8B uint64 byte_length
    entries: list[tuple[bytes, int, int, int]] = []

    vol_idx = 0
    vol_off = 0
    vol_path = out_dir / f"assets_{vol_idx:02d}.llpack"
    vf = vol_path.open("wb")
    total_written = 0
    buf_size = 4 * 1024 * 1024

    try:
        for i, (name, _r, sz, src_path) in enumerate(items, 1):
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
    with idx_path.open("wb") as f:
        f.write(IDX_MAGIC)
        f.write(struct.pack("<II", len(entries), vol_count))
        for name_b, v_i, v_o, v_s in entries:
            assert len(name_b) == 26
            f.write(name_b)
            f.write(struct.pack("<HQQ", v_i, v_o, v_s))

    print(f"[OK] Packed {len(entries)} files into {vol_count} volumes + {idx_path} ({idx_path.stat().st_size} B)")
    return 0


def cmd_merge(archive_root: Path, out_dir: Path, hardlink: bool) -> int:
    items = resolve_all_assets(archive_root)
    out_dir.mkdir(parents=True, exist_ok=True)
    for i, (name, _r, sz, src_path) in enumerate(items, 1):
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


def main() -> int:
    ap = argparse.ArgumentParser(description="Verify, pack (.llpack), or merge Link! Like! offline assets.")
    ap.add_argument("--archive", default=os.environ.get("LINKLIKE_ARCHIVE", "./lovelive_archive"), help="Read-only lovelive_archive root")
    sub = ap.add_subparsers(dest="cmd", required=True)

    sub.add_parser("verify", help="Verify all 54,507 catalog assets")

    p_pack = sub.add_parser("pack", help="Pack into uncompressed <=4 GiB volumes + assets.idx")
    p_pack.add_argument("--out-dir", required=True)
    p_pack.add_argument("--max-vol-mb", type=int, default=4092)
    p_pack.add_argument("--limit", type=int, default=None, help="Pack only first N files (for quick tests)")

    p_merge = sub.add_parser("merge", help="Merge into flat D/{xx}/{name} directory")
    p_merge.add_argument("--out-dir", required=True)
    p_merge.add_argument("--hardlink", action="store_true")

    args = ap.parse_args()
    root = Path(args.archive)
    if args.cmd == "verify":
        return cmd_verify(root)
    if args.cmd == "pack":
        return cmd_pack(root, Path(args.out_dir), args.max_vol_mb * 1024 * 1024, args.limit)
    if args.cmd == "merge":
        return cmd_merge(root, Path(args.out_dir), args.hardlink)
    return 1


if __name__ == "__main__":
    sys.exit(main())

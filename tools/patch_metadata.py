#!/usr/bin/env python3
from __future__ import annotations
"""
In-place patcher for Unity IL2CPP global-metadata.dat (v31).
Rewrites hardcoded Link! Like! server URLs in stringLiteralData to point
to the embedded local loopback server (http://127.0.0.1:18492) without
shifting any section offsets.
"""
import argparse
import hashlib
import struct
import sys
import zipfile
from pathlib import Path

DEFAULT_PORT = 18492


def build_replacements(base_url: str) -> dict[bytes, bytes]:
    base = base_url.rstrip("/").encode("ascii")
    return {
        b"https://api.link-like-lovelive.app": base,
        b"https://assets.link-like-lovelive.app/android": base + b"/android",
        b"https://assets.link-like-lovelive.app/raw": base + b"/raw",
        b"https://assets.link-like-lovelive.app/raw/": base + b"/raw/",
        b"https://assets.link-like-lovelive.app/wiht_fes_images": base + b"/wiht_fes_images",
        b"https://link-like-lovelive.app": base + b"/web",
        b"https://link-like-lovelive.app/app/store": base + b"/web/store",
    }


def patch_metadata_bytes(raw: bytes, base_url: str) -> tuple[bytes, list[tuple[int, str, str]]]:
    magic, version = struct.unpack_from("<II", raw, 0)
    if magic != 0xFAB11BAF:
        raise ValueError(f"Unexpected global-metadata magic: {hex(magic)}")
    if version != 31:
        raise ValueError(f"Unexpected global-metadata version: {version}")

    sl_off, sl_sz, sld_off, sld_sz = struct.unpack_from("<IIII", raw, 8)
    count = sl_sz // 8
    repl = build_replacements(base_url)

    out = bytearray(raw)
    changes: list[tuple[int, str, str]] = []

    for idx in range(count):
        entry_off = sl_off + idx * 8
        length, data_idx = struct.unpack_from("<II", out, entry_off)
        abs_off = sld_off + data_idx
        val = bytes(out[abs_off : abs_off + length])
        if val in repl:
            new_val = repl[val]
            if len(new_val) > length:
                raise ValueError(
                    f"Replacement {new_val!r} ({len(new_val)}B) longer than original {val!r} ({length}B)"
                )
            # Update length in stringLiteral table, overwrite string bytes in-place, zero trailing slack
            struct.pack_into("<II", out, entry_off, len(new_val), data_idx)
            out[abs_off : abs_off + len(new_val)] = new_val
            if len(new_val) < length:
                out[abs_off + len(new_val) : abs_off + length] = b"\x00" * (length - len(new_val))
            changes.append((idx, val.decode("ascii"), new_val.decode("ascii")))

    if len(changes) != len(repl):
        found = {old.encode("ascii") for _, old, _ in changes}
        missing = [k.decode("ascii") for k in repl if k not in found]
        raise RuntimeError(f"Not all expected URLs were found in stringLiteral table: missing={missing}")

    return bytes(out), changes


def verify_metadata_bytes(orig: bytes, patched: bytes, base_url: str) -> None:
    assert len(orig) == len(patched), "Patched size mismatch"
    sl_off, sl_sz, sld_off, sld_sz = struct.unpack_from("<IIII", orig, 8)
    count = sl_sz // 8
    repl = build_replacements(base_url)

    matched = 0
    for idx in range(count):
        o_len, o_idx = struct.unpack_from("<II", orig, sl_off + idx * 8)
        p_len, p_idx = struct.unpack_from("<II", patched, sl_off + idx * 8)
        assert o_idx == p_idx, f"SL[{idx}] data_idx shifted"
        o_val = orig[sld_off + o_idx : sld_off + o_idx + o_len]
        p_val = patched[sld_off + p_idx : sld_off + p_idx + p_len]
        if o_val in repl:
            assert p_val == repl[o_val], f"SL[{idx}] mismatch: {p_val!r} != {repl[o_val]!r}"
            matched += 1
        else:
            assert o_val == p_val, f"SL[{idx}] unexpectedly modified: {o_val!r} -> {p_val!r}"
    assert matched == len(repl), f"Expected {len(repl)} patched entries, got {matched}"


def main() -> int:
    ap = argparse.ArgumentParser(description="Patch global-metadata.dat URLs for local offline server.")
    ap.add_argument("--apk", required=True, help="Path to source base.apk")
    ap.add_argument("--out", required=True, help="Output path for patched global-metadata.dat")
    ap.add_argument("--base-url", default=f"http://127.0.0.1:{DEFAULT_PORT}", help="Target local server base URL")
    args = ap.parse_args()

    with zipfile.ZipFile(args.apk, "r") as z:
        orig = z.read("assets/bin/Data/Managed/Metadata/global-metadata.dat")

    patched, changes = patch_metadata_bytes(orig, args.base_url)
    verify_metadata_bytes(orig, patched, args.base_url)

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(patched)

    print(f"Patched global-metadata.dat -> {out_path} ({len(patched)} bytes, sha256={hashlib.sha256(patched).hexdigest()[:16]}...)")
    for idx, old, new in changes:
        print(f"  SL[{idx:5d}]: {old} -> {new}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

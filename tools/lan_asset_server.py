#!/usr/bin/env python3
from __future__ import annotations
"""
Zero-dependency LAN static asset server for Mode B (zero extra disk usage on PC/NAS).
Serves all 54,507 assets directly from the read-only lovelive_archive directory,
preferring cdn/ over data/files/D so the 52 phone-corrupted files are served cleanly.

Usage:
  python3 lan_asset_server.py --archive /path/to/lovelive_archive --host 0.0.0.0 --port 18494
"""
import argparse
import base64
import hashlib
import http.server
import os
import socketserver
import sqlite3
import struct
import sys
from pathlib import Path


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


def build_asset_map(archive_root: Path) -> dict[str, tuple[Path, int]]:
    cat_db = archive_root / "db" / "catalog.sqlite"
    con = sqlite3.connect(f"file:{cat_db}?mode=ro", uri=True)
    rows = con.execute('SELECT "L", "R", "C", "S" FROM "A"').fetchall()
    con.close()

    data_map = _scan_dir_sizes(archive_root / "data" / "com.oddno.lovelive" / "files" / "D")
    cdn_and_map = _scan_dir_sizes(archive_root / "cdn" / "android")
    cdn_raw_map = _scan_dir_sizes(archive_root / "cdn" / "raw")

    mapping: dict[str, tuple[Path, int]] = {}
    for l_val, r_val, c_val, s_val in rows:
        raw = struct.pack(">QQ", c_val & 0xFFFFFFFFFFFFFFFF, l_val & 0xFFFFFFFFFFFFFFFF) + encode_leb128(s_val)
        name = base64.b32encode(hashlib.md5(raw).digest()).decode("ascii").rstrip("=").lower()
        cdn_e = (cdn_and_map if r_val < 128 else cdn_raw_map).get(name)
        phone_e = data_map.get(name)
        if cdn_e and cdn_e[1] == s_val:
            mapping[name] = cdn_e
        elif phone_e and phone_e[1] == s_val:
            mapping[name] = phone_e

    # Also expose catalog raw file itself if requested
    cat_raw = archive_root / "cdn" / "raw" / "qm" / "qm4w3hcxdmojgwnao3zlbbneby"
    if cat_raw.is_file():
        mapping["qm4w3hcxdmojgwnao3zlbbneby"] = (cat_raw, cat_raw.stat().st_size)

    return mapping


class ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def make_handler(asset_map: dict[str, tuple[Path, int]], verbose: bool = False):
    counter = [0]

    class AssetHandler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt: str, *args) -> None:
            counter[0] += 1
            if verbose or (counter[0] % 500 == 0):
                sys.stdout.write(f"[LAN #{counter[0]}] {self.address_string()} - {fmt % args}\n")
                sys.stdout.flush()

        def _serve(self, head_only: bool) -> None:
            path = self.path.split("?", 1)[0].strip("/")
            if path == "health":
                body = f'{{"ok":true,"assets":{len(asset_map)}}}'.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if not head_only:
                    self.wfile.write(body)
                return

            parts = path.split("/")
            # Accept /android/{xx}/{name}, /raw/{xx}/{name}, or /{xx}/{name}
            name = parts[-1] if parts else ""
            entry = asset_map.get(name)
            if not entry:
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return

            fpath, total_len = entry
            range_hdr = self.headers.get("Range")
            start = 0
            end = total_len - 1
            status = 200

            if range_hdr and range_hdr.startswith("bytes="):
                try:
                    spec = range_hdr[6:].split(",")[0].strip()
                    s_str, e_str = spec.split("-", 1)
                    if s_str:
                        start = int(s_str)
                        end = int(e_str) if e_str else total_len - 1
                    else:
                        suffix = int(e_str)
                        start = max(0, total_len - suffix)
                        end = total_len - 1
                    if start > end or start >= total_len:
                        self.send_response(416)
                        self.send_header("Content-Range", f"bytes */{total_len}")
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                    status = 206
                except Exception:
                    start, end, status = 0, total_len - 1, 200

            length = end - start + 1
            self.send_response(status)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Accept-Ranges", "bytes")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total_len}")
            self.send_header("Content-Length", str(length))
            self.end_headers()

            if head_only:
                return

            with fpath.open("rb") as f:
                if start:
                    f.seek(start)
                rem = length
                while rem > 0:
                    chunk = f.read(min(262144, rem))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    rem -= len(chunk)

        def do_GET(self) -> None:
            self._serve(head_only=False)

        def do_HEAD(self) -> None:
            self._serve(head_only=True)

    return AssetHandler


def main() -> int:
    ap = argparse.ArgumentParser(description="Zero-copy LAN asset server for Link! Like! Offline.")
    ap.add_argument("--archive", default=os.environ.get("LINKLIKE_ARCHIVE", "./lovelive_archive"))
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=18494)
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    asset_map = build_asset_map(Path(args.archive))
    print(f"Indexed {len(asset_map)} assets from {args.archive}", flush=True)
    srv = ThreadingHTTPServer((args.host, args.port), make_handler(asset_map, verbose=args.verbose))
    print(f"Serving on http://{args.host}:{args.port} (Ctrl+C to stop)", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())

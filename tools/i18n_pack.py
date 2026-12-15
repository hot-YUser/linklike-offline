#!/usr/bin/env python3
from __future__ import annotations
"""
Compile locales/{ja,en,zh-CN,zh-TW}/*.json into compact assets/offline_init/locales/
runtime bundles for I18nManager.java and libv65hook.so.
"""
import argparse
import json
import re
import sys
from pathlib import Path

from i18n_check import validate_locales

LANGUAGES = ("ja", "en", "zh-CN", "zh-TW")

# Merge order: highest-priority UI files first (win on key collisions).
GAME_MERGE_ORDER = (
    "ui_system.json",
    "ui_patterns.json",
    "master_characters.json",
    "master_core.json",
    "master_missions.json",
    "master_items.json",
    "master_gacha_stages.json",
    "master_skills_cards.json",
    "master_skills_rhythm.json",
    "master_stickers.json",
    "master_presents_misc.json",
)

FMT_INDEX_NORM_RE = re.compile(r"\{(\d+):[^}]+\}")


def tsv_escape(s: str) -> str:
    return (
        s.replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\r", "")
        .replace("\n", "\\n")
    )


def pack_locales(locales_dir: Path, out_dir: Path) -> None:
    errors, _ = validate_locales(locales_dir)
    if errors:
        raise RuntimeError(f"i18n_check failed before packing ({len(errors)} errors): {errors[0]}")

    out_dir.mkdir(parents=True, exist_ok=True)

    for lang in LANGUAGES:
        ldir = locales_dir / lang

        # 1. Pack compact console_<lang>.json
        console_src = json.loads((ldir / "console.json").read_text(encoding="utf-8"))
        console_out = out_dir / f"console_{lang}.json"
        console_out.write_text(
            json.dumps(console_src, ensure_ascii=False, separators=(",", ":")),
            encoding="utf-8",
        )

        # 2. Pack merged game_<lang>_exact.tsv & game_<lang>_patterns.tsv
        exact_rows: list[str] = []
        pattern_rows: list[str] = []
        seen_exact: set[str] = set()
        seen_pat: set[str] = set()

        if lang != "ja":
            ordered = list(GAME_MERGE_ORDER) + sorted(
                p.name for p in ldir.glob("*.json")
                if p.name != "console.json" and p.name not in GAME_MERGE_ORDER
            )
            for fn in ordered:
                fp = ldir / fn
                if not fp.is_file():
                    continue
                data: dict[str, str] = json.loads(fp.read_text(encoding="utf-8"))
                for k, v in data.items():
                    if not v or v == k:
                        continue
                    if "{0" in k:
                        norm_pat = FMT_INDEX_NORM_RE.sub(r"{\1}", k)
                        norm_val = FMT_INDEX_NORM_RE.sub(r"{\1}", v)
                        if norm_pat not in seen_pat:
                            seen_pat.add(norm_pat)
                            pattern_rows.append(f"{tsv_escape(norm_pat)}\t{tsv_escape(norm_val)}\n")
                    else:
                        if k not in seen_exact:
                            seen_exact.add(k)
                            exact_rows.append(f"{tsv_escape(k)}\t{tsv_escape(v)}\n")
                        # Some masterdata tables (e.g. TextsPlaceHolder) store literal '\\n';
                        # also emit the runtime newline-expanded variant so C# Replace("\\n", "\n") hits too.
                        if "\\n" in k:
                            k_nl = k.replace("\\n", "\n")
                            v_nl = v.replace("\\n", "\n")
                            if k_nl not in seen_exact:
                                seen_exact.add(k_nl)
                                exact_rows.append(f"{tsv_escape(k_nl)}\t{tsv_escape(v_nl)}\n")

        exact_path = out_dir / f"game_{lang}_exact.tsv"
        pat_path = out_dir / f"game_{lang}_patterns.tsv"
        exact_bytes = "".join(exact_rows).encode("utf-8")
        pat_bytes = "".join(pattern_rows).encode("utf-8")
        exact_path.write_bytes(exact_bytes)
        pat_path.write_bytes(pat_bytes)

        print(
            f"[i18n_pack] {lang:<5s}: console={console_out.stat().st_size}B, "
            f"exact={len(exact_rows)} ({len(exact_bytes)}B), patterns={len(pattern_rows)} ({len(pat_bytes)}B)"
        )


def main() -> int:
    repo = Path(__file__).resolve().parent.parent
    ap = argparse.ArgumentParser(description="Compile locales/ into assets/offline_init/locales/.")
    ap.add_argument("--locales-dir", default=str(repo / "locales"))
    ap.add_argument("--out-dir", required=True)
    args = ap.parse_args()
    pack_locales(Path(args.locales_dir), Path(args.out_dir))
    return 0


if __name__ == "__main__":
    sys.exit(main())

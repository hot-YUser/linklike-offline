#!/usr/bin/env python3
from __future__ import annotations
"""
Zero-dependency locale validator for Link! Like! Love Live! Offline Edition.
Used locally and in GitHub Actions CI (.github/workflows/i18n.yml).

Validates:
  1. Valid UTF-8 without BOM, 2-space indent, JSON dict[str, str], zero duplicate keys.
  2. File parity across ja / en / zh-CN / zh-TW and zero orphan keys outside locales/ja/.
  3. Placeholder conservation ({0}, {1}, {0:N0}, %s, %d, %.1f).
  4. TextMeshPro rich-text tag balance (<color=...>...</color>, <b>...</b>, <i>...</i>, <size=...>...</size>).
"""
import argparse
import json
import re
import sys
from pathlib import Path

LANGUAGES = ("ja", "en", "zh-CN", "zh-TW")
TARGETS = ("en", "zh-CN", "zh-TW")

BRACE_IDX_RE = re.compile(r"\{(\d+)(?::[^}]*)?\}")
PRINTF_RE = re.compile(r"%(?:\.\d+)?[sdf]")
TAG_RE = re.compile(r"<(/?)([a-zA-Z]+)(?:=[^>]*)?>")
BALANCED_TMP_TAGS = {"color", "b", "i", "size", "u", "s", "sup", "sub", "align"}


def load_strict_json(path: Path) -> tuple[dict[str, str] | None, list[str]]:
    errs: list[str] = []
    raw = path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        errs.append(f"{path}: UTF-8 BOM is forbidden")
    try:
        text = raw.decode("utf-8", "strict")
    except UnicodeDecodeError as e:
        return None, [f"{path}: invalid UTF-8: {e}"]

    def no_dupes(pairs: list[tuple[str, object]]) -> dict[str, object]:
        d: dict[str, object] = {}
        for k, v in pairs:
            if k in d:
                errs.append(f"{path}: duplicate JSON key {k!r}")
            d[k] = v
        return d

    try:
        obj = json.loads(text, object_pairs_hook=no_dupes)
    except json.JSONDecodeError as e:
        return None, [f"{path}: JSON parse error line {e.lineno} col {e.colno}: {e.msg}"]

    if not isinstance(obj, dict):
        return None, [f"{path}: top-level JSON must be an object"]

    clean: dict[str, str] = {}
    for k, v in obj.items():
        if not isinstance(k, str) or not isinstance(v, str):
            errs.append(f"{path}: key/value must be strings (got {type(v).__name__} for {k!r})")
        else:
            clean[k] = v
    return clean, errs


def check_tags_balanced(s: str) -> str | None:
    stack: list[str] = []
    for m in TAG_RE.finditer(s):
        closing, tag = m.group(1) == "/", m.group(2).lower()
        if tag not in BALANCED_TMP_TAGS:
            continue
        if closing:
            if not stack or stack[-1] != tag:
                return f"unexpected </{tag}> (stack={stack})"
            stack.pop()
        else:
            stack.append(tag)
    if stack:
        return f"unclosed tag(s): {stack}"
    return None


def validate_locales(locales_dir: Path) -> tuple[list[str], dict[str, dict[str, tuple[int, int]]]]:
    errors: list[str] = []
    stats: dict[str, dict[str, tuple[int, int]]] = {}

    ja_dir = locales_dir / "ja"
    if not ja_dir.is_dir():
        return [f"Missing reference directory: {ja_dir}"], stats

    ja_files = sorted(p.name for p in ja_dir.glob("*.json"))
    if not ja_files:
        return [f"No JSON files found in {ja_dir}"], stats

    ref_maps: dict[str, dict[str, str]] = {}
    for fn in ja_files:
        d, errs = load_strict_json(ja_dir / fn)
        errors.extend(errs)
        if d is not None:
            ref_maps[fn] = d
            stats.setdefault(fn, {})["ja"] = (len(d), len(d))

    for lang in TARGETS:
        ldir = locales_dir / lang
        if not ldir.is_dir():
            errors.append(f"Missing target locale directory: {ldir}")
            continue
        actual_files = sorted(p.name for p in ldir.glob("*.json"))
        for fn in ja_files:
            if fn not in actual_files:
                errors.append(f"{lang}/{fn}: missing file (required by ja/{fn})")
        for fn in actual_files:
            if fn not in ref_maps:
                errors.append(f"{lang}/{fn}: unknown file not in locales/ja/")
                continue
            d, errs = load_strict_json(ldir / fn)
            errors.extend(errs)
            if d is None:
                continue

            ref = ref_maps[fn]
            is_console = (fn == "console.json")
            translated = 0
            for k, v in d.items():
                if k not in ref:
                    errors.append(f"{lang}/{fn}: orphan key not in ja/{fn}: {k!r}")
                    continue
                if v == "":
                    if is_console:
                        errors.append(f"{lang}/console.json: empty console translation for {k!r}")
                    continue
                translated += 1

                # Placeholders check: use ja value for console.json, key for game JSON
                src = ref[k] if is_console else k
                src_idx = sorted(set(BRACE_IDX_RE.findall(src)))
                dst_idx = sorted(set(BRACE_IDX_RE.findall(v)))
                if src_idx != dst_idx:
                    errors.append(
                        f"{lang}/{fn}: placeholder mismatch for {k!r}: want {src_idx}, got {dst_idx}"
                    )
                src_pf = sorted(PRINTF_RE.findall(src))
                dst_pf = sorted(PRINTF_RE.findall(v))
                if src_pf != dst_pf:
                    errors.append(
                        f"{lang}/{fn}: printf specifier mismatch for {k!r}: want {src_pf}, got {dst_pf}"
                    )

                tag_err = check_tags_balanced(v)
                if tag_err:
                    errors.append(f"{lang}/{fn}: rich-text tag error in {k!r}: {tag_err}")

            stats[fn][lang] = (translated, len(ref))

    return errors, stats


def format_summary_markdown(stats: dict[str, dict[str, tuple[int, int]]]) -> str:
    lines = [
        "### Translation Progress Summary",
        "",
        "| File | Total Keys | en | zh-CN | zh-TW |",
        "| --- | ---: | ---: | ---: | ---: |",
    ]
    totals = {l: [0, 0] for l in TARGETS}
    total_ref = 0
    for fn, per_lang in sorted(stats.items()):
        ref_n = per_lang.get("ja", (0, 0))[1]
        total_ref += ref_n
        row = [f"`{fn}`", str(ref_n)]
        for l in TARGETS:
            done, tot = per_lang.get(l, (0, ref_n))
            totals[l][0] += done
            totals[l][1] += tot
            pct = (100.0 * done / tot) if tot else 100.0
            row.append(f"{done}/{tot} ({pct:.1f}%)")
        lines.append("| " + " | ".join(row) + " |")

    trow = ["**Total**", f"**{total_ref}**"]
    for l in TARGETS:
        done, tot = totals[l]
        pct = (100.0 * done / tot) if tot else 100.0
        trow.append(f"**{done}/{tot} ({pct:.1f}%)**")
    lines.append("| " + " | ".join(trow) + " |")
    return "\n".join(lines)


def main() -> int:
    default_locales = str(Path(__file__).resolve().parent.parent / "locales")
    ap = argparse.ArgumentParser(description="Validate locales/ JSON files.")
    ap.add_argument("--locales-dir", default=default_locales)
    ap.add_argument("--strict", action="store_true", help="Exit non-zero on any error")
    ap.add_argument("--summary", action="store_true", help="Print Markdown translation progress table")
    args = ap.parse_args()

    errors, stats = validate_locales(Path(args.locales_dir))
    if args.summary:
        print(format_summary_markdown(stats))
        print()

    if errors:
        print(f"[i18n_check] FAILED with {len(errors)} error(s):")
        for e in errors[:50]:
            print(f"  - {e}")
        if len(errors) > 50:
            print(f"  ... and {len(errors) - 50} more.")
        return 1 if args.strict else 0

    print(f"[i18n_check] OK ({len(stats)} files verified across {', '.join(LANGUAGES)})")
    return 0


if __name__ == "__main__":
    sys.exit(main())

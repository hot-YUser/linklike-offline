#!/usr/bin/env python3
from __future__ import annotations
"""
Extract reference Japanese system & masterdata strings for Link! Like! Love Live!
into modular locales/ja/*.json files and optionally sync empty translation slots
to target languages (en, zh-CN, zh-TW).

Note: Requires UnityPy (use /root/.cache/lovelive_tools/venv/bin/python3).
Zero third-party deps are needed by i18n_check.py and i18n_pack.py.
"""
import argparse
import json
import os
import re
import sqlite3
import struct
import sys
import zipfile
from pathlib import Path

import UnityPy

JP_RE = re.compile(r"[\u3040-\u30ff\u3400-\u9fff]")
FMT_RE = re.compile(r"\{0(?::[^}]*)?\}")

SUPPORTED_TARGETS = ("en", "zh-CN", "zh-TW")

# Native hook strings injected at runtime by libv65hook.so
NATIVE_STATIC_UI = [
    "オフライン設定",
    "ローカルパック収録済",
    "※ローカルパック(.llpack)から直接再生されます",
]
NATIVE_PATTERN_UI = [
    "データ容量：約 {0} MB",
]


def _default_archive() -> str:
    env = os.environ.get("LINKLIKE_ARCHIVE")
    if env:
        return env
    parent_root = Path(__file__).resolve().parents[2]
    if (parent_root / "raw" / "base.apk").is_file():
        return str(parent_root)
    return "./lovelive_archive"

# Obvious editor mock / debug-only strings to exclude from translation workload
DEV_SUBSTR_EXCLUDE = (
    "linkedRendererが見つかりません",
    "オブジェくトが見つかりません",
    "基点オブジェクトが見つかりません",
    "基点名が指定されていません",
    "親が見つかりません",
    "親名が指定されていません",
    "名前が重複します",
    "が見つかりません。",
    "が見つかりません:",
    "が見つかりませんでした",
    "にありません。",
    "の中でスキルセットを持つカード",
    "誘発スキル指定(",
    "演出Timeline再生",
    "ｓsssss",
    "スキル説明スキル説明",
    "テキストテキストテキスト",
    "ダミーテキスト",
    "あああああ",
    "フォントサイズ２０ｐｘ",
    "最大に2行まで表示",
    "スキル名５６７８９",
    "アイテム１の説明。",
    "アイテム２の説明。",
    "アイテム３の説明。",
    "アイテム４の説明。",
    "アイテム５の説明。",
    "アイテム６の説明。",
    "アイテム７の説明。",
    "アイテム８の説明。",
    "アイテム９の説明。",
    "アイテム名アイテム名",
    "アイテム内容アイ",
    "アイテム説明文アイテム説明文",
    "アンケートの質問内容",
    "イベント名イベント名",
    "カード名カード名",
    "スキル名スキル名",
    "スキル説明文\nスキル説明文",
    "ここにエラーメッセージ",
    "楽曲名楽曲名",
    "クラス名クラス名",
    "は1つ以上のinputsが必要です",
    "は1つ以上のoutputsが必要です",
    "のinputは",
    "のoutputは",
    "の生成に失敗しました",
    "のコンストラクタ",
    "の実装クラスの取得",
    "の解析に失敗しました",
    "は「I」で始まらないため",
    "はインターフェース「",
    "を実装していません。",
    "コンポーネントがアタッチされていません",
    "トラックに複数種類のオブジェクト",
    "タイムラインの「",
    "型のプレハブが「",
    "にバインドされました。",
    "の追従対象オブジェクトを設定",
    "PureInstance が",
    "buffType = ",
    "GachaExecType=",
    "popupTypeが不正",
    "最大送信数の仕様を確認してください",
    "LiveTimelinesEvol.tsv",
    "アセバンのパス",
    "test_text",
)

DEV_PREFIX_EXCLUDE = (
    "(仮)",
    "※開発用",
    "DEBUG:",
    "DEV:",
    "TODO:",
    "」",
    "\u3040",
    "\u2400",
    "\u0000",
    "[#＃]",
)


def strip_outer_ws(s: str) -> str:
    return s.replace("\r\n", "\n").replace("\r", "\n").strip(" \t\n\u3000")


def is_clean_player_text(s: str, *, allow_long: bool = True) -> bool:
    if not s or not JP_RE.search(s):
        return False
    # Exclude pure Katakana Hiragana block sentinels like '぀゠' or NUL
    if "\u0000" in s or "\u3040" in s or any(ch in s for ch in ("\u0557", "\u0984", "\u0e8b", "\ufd90")):
        return False
    if not allow_long and len(s) > 400:
        return False
    for pfx in DEV_PREFIX_EXCLUDE:
        if s.startswith(pfx):
            return False
    for sub in DEV_SUBSTR_EXCLUDE:
        if sub in s:
            return False
    return True


def _read_str_at(rb: bytes, off: int) -> tuple[str | None, int]:
    if off + 4 > len(rb):
        return None, off
    n = struct.unpack_from("<i", rb, off)[0]
    if n < 0 or off + 4 + n > len(rb):
        return None, off
    s = rb[off + 4 : off + 4 + n].decode("utf-8", "strict")
    nxt = off + 4 + n
    if nxt % 4:
        nxt += 4 - (nxt % 4)
    return s, nxt


def _parse_unity_text_mb(rb: bytes, kind: str) -> str | None:
    try:
        _, off = _read_str_at(rb, 28)
    except UnicodeDecodeError:
        return None
    # Graphic: m_Material(12), m_Color(16), m_RaycastTarget(4), m_RaycastPadding(16), m_Maskable(4)
    off += 52
    if off + 4 > len(rb):
        return None
    calls = struct.unpack_from("<i", rb, off)[0]
    off += 4
    if calls != 0:
        return None
    if kind == "UI.Text":
        off += 56  # FontData fixed size
    try:
        s, _ = _read_str_at(rb, off)
        return s
    except UnicodeDecodeError:
        return None


def extract_unity_static_ui(base_apk: Path) -> list[str]:
    with zipfile.ZipFile(base_apk, "r") as z:
        unity_raw = z.read("assets/bin/Data/data.unity3d")

    env = UnityPy.load(unity_raw)
    bundle = next(iter(env.files.values()))

    script_names: dict[tuple[str, int], str] = {}
    for af_name, af in bundle.files.items():
        if not hasattr(af, "objects"):
            continue
        for pid, obj in af.objects.items():
            if obj.type.name != "MonoScript":
                continue
            try:
                t = obj.read_typetree()
                cn = f"{t.get('m_Namespace', '')}.{t.get('m_ClassName', '')}".lstrip(".")
                if cn in ("UnityEngine.UI.Text", "TMPro.TextMeshProUGUI", "TMPro.TextMeshPro"):
                    script_names[(af_name, pid)] = cn
            except Exception:
                pass

    found: set[str] = set(NATIVE_STATIC_UI)
    for af_name, af in bundle.files.items():
        if not hasattr(af, "objects"):
            continue
        ext_map = {0: af_name}
        for idx, ext in enumerate(getattr(af, "externals", []), 1):
            ext_map[idx] = ext.path.split("/")[-1]
        for obj in af.objects.values():
            if obj.type.name != "MonoBehaviour":
                continue
            rb = bytes(obj.get_raw_data())
            if len(rb) < 96:
                continue
            fid, spid = struct.unpack_from("<iq", rb, 16)
            cn = script_names.get((ext_map.get(fid, ""), spid))
            if not cn:
                continue
            kind = "UI.Text" if cn == "UnityEngine.UI.Text" else "TMP"
            txt = _parse_unity_text_mb(rb, kind)
            if not txt:
                continue
            norm = strip_outer_ws(txt)
            # Exclude 3000-char credit roll blocks from static UI table; handle UI labels cleanly
            if is_clean_player_text(norm, allow_long=False):
                found.add(norm)

    return sorted(found)


def extract_metadata_patterns_and_popups(base_apk: Path) -> tuple[list[str], list[str]]:
    """Returns (plain_metadata_ui, pattern_metadata_ui)."""
    with zipfile.ZipFile(base_apk, "r") as z:
        raw = z.read("assets/bin/Data/Managed/Metadata/global-metadata.dat")

    magic, ver = struct.unpack_from("<II", raw, 0)
    if magic != 0xFAB11BAF or ver != 31:
        raise RuntimeError(f"Unexpected metadata magic/ver: {hex(magic)} v{ver}")

    sl_off, sl_sz, sld_off, _ = struct.unpack_from("<IIII", raw, 8)
    count = sl_sz // 8

    plain: set[str] = set()
    patterns: set[str] = set(NATIVE_PATTERN_UI)

    for idx in range(count):
        length, data_idx = struct.unpack_from("<II", raw, sl_off + idx * 8)
        if length <= 0 or length > 2048:
            continue
        abs_off = sld_off + data_idx
        s = raw[abs_off : abs_off + length].decode("utf-8", "replace")
        norm = strip_outer_ws(s)
        if not is_clean_player_text(norm, allow_long=False):
            continue
        # Skip single-token debug/class markers like "CardDatasRecord..."
        if re.match(r"^[A-Za-z0-9_]+\.[A-Za-z0-9_]+", norm):
            continue
        if "{0" in norm or "%s" in norm or "%d" in norm:
            patterns.add(norm)
        else:
            plain.add(norm)

    return sorted(plain), sorted(patterns)


def extract_masterdata(
    mdb_path: Path,
) -> tuple[dict[str, dict[str, str]], dict[str, str]]:
    """
    Returns (grouped_ja_maps, en_char_auto).
    Deduplicates strictly across masterdata groups so every string lives in exactly one slot.
    """
    con = sqlite3.connect(f"file:{mdb_path}?mode=ro", uri=True)

    def fetch_table_texts(table: str) -> list[str]:
        cols = [c[1] for c in con.execute(f'PRAGMA table_info("{table}")')]
        vals: set[str] = set()
        for col in cols:
            if col.endswith("Ruby") or col == "LatinAlpabetFullName":
                continue
            for (v,) in con.execute(f'SELECT DISTINCT "{col}" FROM "{table}" WHERE typeof("{col}")=\'text\''):
                if not v:
                    continue
                n = strip_outer_ws(v)
                if n and JP_RE.search(n) and n != "？？？":
                    vals.add(n)
        return sorted(vals)

    # 1. Characters (and build deterministic EN LatinAlphabet map)
    char_ja: set[str] = set()
    en_char_auto: dict[str, str] = {}
    for row in con.execute(
        "SELECT NameLast, NameFirst, LatinAlphabetNameLast, LatinAlphabetNameFirst, "
        "DisplayFullName, LatinAlpabetFullName, Introduction, GraduateIntroduction, DisplayGeneration "
        "FROM Characters ORDER BY Id"
    ):
        nl, nf, lnl, lnf, dfn, lfn, intro, gintro, gen = [(x or "").strip() for x in row]
        for jp_val in (nl, nf, dfn, intro, gintro, gen):
            n = strip_outer_ws(jp_val)
            if n and JP_RE.search(n):
                char_ja.add(n)
        if nl and nf:
            char_ja.add(f"{nl} {nf}")
            char_ja.add(f"{nl}{nf}")
        if lnl and lnf:
            full_en = f"{lnf} {lnl}"
            if nl:
                en_char_auto.setdefault(nl, lnl)
            if nf:
                en_char_auto.setdefault(nf, lnf)
            if nl and nf:
                en_char_auto.setdefault(f"{nl} {nf}", full_en)
                en_char_auto.setdefault(f"{nl}{nf}", full_en)
            if dfn:
                en_char_auto.setdefault(dfn, lfn if lfn else full_en)
        elif lnf:
            if nf:
                en_char_auto.setdefault(nf, lnf)
            if dfn:
                en_char_auto.setdefault(dfn, lfn if lfn else lnf)

    all_tables = [
        r[0]
        for r in con.execute("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")
        if r[0] != "AssetSizes"
    ]

    # Classify tables cleanly into Layer 3 / Layer 4 groups
    seen: set[str] = set(char_ja)
    groups: dict[str, list[str]] = {
        "master_characters": sorted(char_ja),
        "master_core": [],
        "master_missions": [],
        "master_items": [],
        "master_gacha_stages": [],
        "master_skills_cards": [],
        "master_skills_rhythm": [],
        "master_stickers": [],
        "master_presents_misc": [],
    }

    mission_tables = {"Missions", "EventMissions", "BeginnerMissions", "MissionSeries"}
    item_tables = {"Items", "SelectTicketSeries", "IconFrame", "CostumeModels", "LiveProps", "CardDatas"}
    gacha_stage_tables = {
        "GachaSeries", "Musics", "LiveStages", "StandardQuestStages",
        "DreamQuestStages", "MusicLearningQuestStages", "MusicLearningQuestSeries",
    }
    card_skill_tables = {"CardSkills", "CardSkillSeries", "CenterSkills", "GradeAddSkills", "SectionSkills"}
    rhythm_skill_tables = {"RhythmGameSkills"}
    sticker_tables = {"Stickers"}
    present_tables = {"PresentTexts"}

    priority_tables = [
        ("master_core", ["TextsPlaceHolder", "Tutorials"]),
        ("master_missions", sorted(mission_tables)),
        ("master_items", sorted(item_tables)),
        ("master_gacha_stages", sorted(gacha_stage_tables)),
        ("master_skills_cards", sorted(card_skill_tables)),
        ("master_skills_rhythm", sorted(rhythm_skill_tables)),
        ("master_stickers", sorted(sticker_tables)),
        ("master_presents_misc", sorted(present_tables)),
    ]
    handled = {"Characters"}

    def add_group_from_tables(gname: str, tlist: list[str]) -> None:
        for t in tlist:
            if t not in all_tables or t in handled:
                continue
            handled.add(t)
            for val in fetch_table_texts(t):
                if val not in seen:
                    seen.add(val)
                    groups[gname].append(val)

    for gname, tlist in priority_tables:
        add_group_from_tables(gname, tlist)

    # Classify remaining tables: small/system (<=100 strings) -> master_core, larger -> master_presents_misc
    for t in all_tables:
        if t in handled:
            continue
        handled.add(t)
        vals = [v for v in fetch_table_texts(t) if v not in seen]
        if not vals:
            continue
        target_grp = "master_missions" if "Mission" in t else ("master_core" if len(vals) <= 100 else "master_presents_misc")
        for v in vals:
            seen.add(v)
            groups[target_grp].append(v)

    con.close()
    result = {k: {s: s for s in sorted(v)} for k, v in groups.items()}
    return result, en_char_auto


def write_json_preserve(path: Path, ref_keys: list[str], auto_fill: dict[str, str] | None = None, *, is_ja: bool = False) -> tuple[int, int]:
    existing: dict[str, str] = {}
    if path.is_file():
        existing = json.loads(path.read_text(encoding="utf-8"))
    out: dict[str, str] = {}
    added = 0
    for k in ref_keys:
        if is_ja:
            out[k] = k
        elif k in existing and existing[k] != "":
            out[k] = existing[k]
        elif auto_fill and k in auto_fill:
            out[k] = auto_fill[k]
            if k not in existing:
                added += 1
        else:
            out[k] = existing.get(k, "")
            if k not in existing:
                added += 1
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return len(out), added


def sync_console_keys(locales_dir: Path) -> None:
    ja_path = locales_dir / "ja" / "console.json"
    if not ja_path.is_file():
        return
    ja_data = json.loads(ja_path.read_text(encoding="utf-8"))
    ref_keys = list(ja_data.keys())
    for lang in SUPPORTED_TARGETS:
        p = locales_dir / lang / "console.json"
        write_json_preserve(p, ref_keys, is_ja=False)


def main() -> int:
    ap = argparse.ArgumentParser(description="Extract Link! Like! JP strings into locales/ja/*.json.")
    ap.add_argument("--archive", default=_default_archive(), help="Read-only archive path")
    ap.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent), help="Repository root")
    ap.add_argument("--sync-targets", action="store_true", help="Sync keys into en / zh-CN / zh-TW JSON files")
    args = ap.parse_args()

    archive = Path(args.archive)
    repo = Path(args.repo)
    locales_dir = repo / "locales"
    base_apk = archive / "raw" / "base.apk"
    mdb_path = archive / "db" / "masterdata.sqlite"

    print(f"[EXTRACT] Reading Unity data.unity3d & global-metadata.dat from {base_apk} ...")
    unity_ui = extract_unity_static_ui(base_apk)
    meta_plain, meta_patterns = extract_metadata_patterns_and_popups(base_apk)

    # Keep static Unity UI in ui_system.json; keep format templates & metadata-only prompts in ui_patterns.json (no duplicate keys)
    ui_system_set = set(unity_ui)
    ui_pattern_set = {s for s in (set(meta_patterns) | set(meta_plain)) if s not in ui_system_set or "{0" in s}

    print(f"[EXTRACT] Reading masterdata tables from {mdb_path} ...")
    master_groups, en_char_auto = extract_masterdata(mdb_path)

    # Also copy any master_core "{0}" templates into ui_patterns for native pattern engine consistency
    for s in list(master_groups["master_core"].keys()):
        if "{0" in s:
            ui_pattern_set.add(s)
    ui_system_keys = sorted(ui_system_set)
    ui_pattern_keys = sorted(ui_pattern_set)

    ja_dir = locales_dir / "ja"
    files_map: dict[str, dict[str, str]] = {
        "ui_system.json": {s: s for s in ui_system_keys},
        "ui_patterns.json": {s: s for s in ui_pattern_keys},
    }
    for gname, gmap in master_groups.items():
        files_map[f"{gname}.json"] = gmap

    for fn, mp in sorted(files_map.items()):
        keys = list(mp.keys())
        write_json_preserve(ja_dir / fn, keys, is_ja=True)
        print(f"  [ja] {fn:<28s}: {len(keys):6d} keys")
        if args.sync_targets:
            for lang in SUPPORTED_TARGETS:
                auto = en_char_auto if (lang == "en" and fn == "master_characters.json") else None
                cnt, added = write_json_preserve(locales_dir / lang / fn, keys, auto_fill=auto, is_ja=False)
                if added:
                    print(f"    -> [{lang}] {fn}: synced {cnt} keys (+{added} new)")

    if args.sync_targets:
        sync_console_keys(locales_dir)

    print("[EXTRACT] Done.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

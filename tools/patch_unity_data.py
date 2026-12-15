#!/usr/bin/env python3
from __future__ import annotations
"""
Surgical Unity asset patcher for v6.5.0 (assets/bin/Data/data.unity3d from v6.0.0 base.apk).

Performs two deterministic structural upgrades:
  1. Reorders all 3 Footer HorizontalLayoutGroup button lists (HeadFootCanvas, TPopupHomeBackEdit,
     TopCanvas loading overlay) to the v6.5.0 fused 5-button layout:
       [Return, Sticker, Launcher (Hamburger), Member, Home]
     and enables ui_footer_launcherbtn.
  2. Restores static GameObject m_IsActive flags for v5 live-service UI nodes kept inside v6.0.0:
       - Header '?' help button (keeping RightContents/Jewel hidden & LLSystemIcon OFF-LINE visible)
       - Home BeginnerMissionButton + custom toggle
       - Profile multi-page controls & TabProfileFriendCardView (Scene + Portrait/Landscape popups)
       - FanLevel MemberFanLevelRankingButton & MemberFanLvArea
       - Sticker ToggleProcessing & TitleMenu ClearCache

Dynamic user toggles (Header buttons, OFF-LINE badge, Jewel, LoginBonus, TitleMenu items,
Movie download size, Home BGM mode, zero red badges) are applied live at runtime by libv65hook.so.
"""
import argparse
import sys
import zipfile
from pathlib import Path

import UnityPy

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

# Footer Buttons RectTransforms to reorder from [Return, Sticker, Member, Launcher, Home]
# to [Return, Sticker, Launcher, Member, Home]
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


def _footer_child_names(rt) -> list[str]:
    return [ch.read().m_GameObject.read().m_Name for ch in rt.m_Children]


def patch_data_unity3d(base_apk: Path, out_path: Path) -> None:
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

    out_bytes = bundle.save(packer="lz4")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(out_bytes)
    print(f"[OK] Wrote patched v6.5 data.unity3d ({len(out_bytes) / (1024*1024):.1f} MiB) -> {out_path}")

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
    print(
        f"[OK] Round-trip verified {len(ACTIVE_PATCHES)} UI flags and "
        f"{len(FOOTER_BUTTONS_RTS)} Footer 5-button layouts."
    )


def main() -> int:
    ap = argparse.ArgumentParser(description="Patch v6.0.0 data.unity3d for v6.5.0 Ultimate Offline Edition.")
    ap.add_argument("--apk", required=True, help="Path to source base.apk")
    ap.add_argument("--out", default="./build/data.unity3d")
    args = ap.parse_args()
    patch_data_unity3d(Path(args.apk), Path(args.out))
    return 0


if __name__ == "__main__":
    sys.exit(main())

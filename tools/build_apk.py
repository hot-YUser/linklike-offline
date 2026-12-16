#!/usr/bin/env python3
from __future__ import annotations
"""
End-to-end unified APK builder for Link! Like! Love Live! v6.5.0 (Ultimate Offline Memorial Edition).

Builds from a read-only archive (<archive>/raw/{base.apk,split_config.arm64_v8a.apk})
with zero external XAPK dependencies, outputting either or both package IDs:
  - main:    com.oddno.lovelive          (port 18492 -> out/linklike-v6.5.0-arm64.apk)
  - offline: com.oddno.lovelive.offline  (port 18493 -> out/linklike-v6.5.0-offline-arm64.apk)

Both APKs carry:
  - app_name = リンクラ, versionName = 6.5.0, versionCode = 116500
  - classes3.dex (embedded HTTP/1.1 server, in-app WebView console, zero-red-badge completed defaults)
  - lib/arm64-v8a/libv65hook.so (zero-dependency AArch64 runtime hook & Header/Footer/v5 fusion engine)
  - data.unity3d (Footer 5-button reorder [Return|Sticker|Launcher|Member|Home] + restored v5 UI nodes)
  - lib/arm64-v8a/libil2cpp.so (core offline stubs + proven universal BGM conflict fix)
"""
import argparse
import glob
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

APP_LABEL = "リンクラ"
APP_VERSION = "6.5.5"
VERSION_CODE = "116505"


def _default_archive() -> str:
    env = os.environ.get("LINKLIKE_ARCHIVE")
    if env:
        return env
    parent_root = Path(__file__).resolve().parents[2]
    if (parent_root / "raw" / "base.apk").is_file():
        return str(parent_root)
    return "./lovelive_archive"


def _detect_sdk_root() -> Path:
    for env_key in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        v = os.environ.get(env_key)
        if v and Path(v).is_dir():
            return Path(v)
    for cand in sorted(Path("/mnt/c/Users").glob("*/AppData/Local/Android/Sdk")):
        if cand.is_dir():
            return cand
    return Path.home() / "Android" / "Sdk"


def _detect_ndk_bin() -> Path:
    cands: list[Path] = []
    for env_key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
        v = os.environ.get(env_key)
        if v:
            cands.append(Path(v) / "toolchains/llvm/prebuilt/linux-x86_64/bin")
    cache_ndk = TOOLS_CACHE / "ndk"
    for p in sorted(glob.glob(str(cache_ndk / "android-ndk-*/toolchains/llvm/prebuilt/linux-x86_64/bin"))):
        cands.append(Path(p))
    for p in sorted(glob.glob(str(SDK_ROOT / "ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin"))):
        cands.append(Path(p))
    for p in sorted(glob.glob("/opt/android-ndk*/toolchains/llvm/prebuilt/linux-x86_64/bin")):
        cands.append(Path(p))
    for c in reversed(cands):
        if (c / "aarch64-linux-android29-clang++").is_file():
            return c
    raise RuntimeError(
        "Android NDK (linux-x86_64) not found. Set ANDROID_NDK_HOME or install android-ndk-r27+ "
        f"into {cache_ndk}."
    )


def _detect_python() -> str:
    venv_py = TOOLS_CACHE / "venv" / "bin" / "python3"
    return str(venv_py) if venv_py.is_file() else sys.executable


TOOLS_CACHE = Path(os.environ.get("LINKLIKE_TOOLS_CACHE", str(Path.home() / ".cache" / "lovelive_tools")))
SDK_ROOT = _detect_sdk_root()
BUILD_TOOLS = (
    sorted((SDK_ROOT / "build-tools").iterdir())[-1]
    if (SDK_ROOT / "build-tools").is_dir()
    else (SDK_ROOT / "build-tools" / "37.0.0")
)
D8_JAR = BUILD_TOOLS / "lib" / "d8.jar"
APKSIGNER_JAR = BUILD_TOOLS / "lib" / "apksigner.jar"
ANDROID_JAR = (
    sorted((SDK_ROOT / "platforms").glob("android-*/android.jar"))[-1]
    if (SDK_ROOT / "platforms").is_dir()
    else (SDK_ROOT / "platforms" / "android-36" / "android.jar")
)
APKTOOL_JAR = Path(os.environ.get("APKTOOL_JAR", str(TOOLS_CACHE / "apktool.jar")))
KEYSTORE_PATH = Path(os.environ.get("LINKLIKE_KEYSTORE", str(TOOLS_CACHE / "offline_release.jks")))
KEYSTORE_ALIAS = os.environ.get("LINKLIKE_KEY_ALIAS", "linklike_offline")
FAST_TMP = Path(os.environ.get("LINKLIKE_BUILD_TMP", "/tmp/lovelive_apk_build"))


def run(cmd: list[str], cwd: Path | None = None, timeout: int = 180) -> None:
    print("+", " ".join(str(c) for c in cmd), flush=True)
    res = subprocess.run([str(c) for c in cmd], cwd=cwd, stdin=subprocess.DEVNULL, timeout=timeout)
    if res.returncode != 0:
        raise RuntimeError(f"Command failed (rc={res.returncode}): {cmd}")


def to_win_path(p: Path) -> str:
    s = str(p.resolve())
    if s.startswith("/mnt/") and len(s) >= 7 and s[6] == "/":
        drive = s[5].upper()
        return f"{drive}:\\" + s[7:].replace("/", "\\")
    return subprocess.check_output(["wslpath", "-w", s], timeout=10).decode().strip()


def ensure_keystore() -> tuple[str, str]:
    pass_file = KEYSTORE_PATH.with_suffix(".pass")
    ks_pass = os.environ.get("LINKLIKE_KS_PASS", "")
    key_pass = os.environ.get("LINKLIKE_KEY_PASS", "") or ks_pass

    if KEYSTORE_PATH.is_file():
        if not ks_pass and pass_file.is_file():
            ks_pass = pass_file.read_text(encoding="utf-8").strip()
            key_pass = key_pass or ks_pass
        if not ks_pass:
            raise RuntimeError(
                f"Keystore exists at {KEYSTORE_PATH}, but LINKLIKE_KS_PASS is not set "
                f"(and {pass_file} not found)."
            )
        return ks_pass, key_pass

    if not ks_pass:
        ks_pass = secrets.token_urlsafe(18)
        key_pass = ks_pass
        KEYSTORE_PATH.parent.mkdir(parents=True, exist_ok=True)
        pass_file.write_text(ks_pass + "\n", encoding="utf-8")
        try:
            os.chmod(pass_file, 0o600)
        except OSError:
            pass
    else:
        KEYSTORE_PATH.parent.mkdir(parents=True, exist_ok=True)

    kt_env = os.environ.copy()
    kt_env["LINKLIKE_KS_PASS"] = ks_pass
    kt_env["LINKLIKE_KEY_PASS"] = key_pass
    kt_cmd = [
        "keytool", "-genkeypair", "-v",
        "-keystore", str(KEYSTORE_PATH),
        "-alias", KEYSTORE_ALIAS,
        "-keyalg", "RSA", "-keysize", "2048",
        "-validity", "36500",
        "-storepass:env", "LINKLIKE_KS_PASS",
        "-keypass:env", "LINKLIKE_KEY_PASS",
        "-dname", "CN=LinkLikeOffline, OU=Archive, O=Community, L=Kanazawa, S=Ishikawa, C=JP",
    ]
    print("+", " ".join(kt_cmd), flush=True)
    res = subprocess.run(kt_cmd, stdin=subprocess.DEVNULL, env=kt_env, timeout=180)
    if res.returncode != 0:
        raise RuntimeError(f"keytool failed (rc={res.returncode})")
    return ks_pass, key_pass


def compile_dex(java_src_dir: Path, work_dir: Path) -> Path:
    classes_dir = work_dir / "classes"
    dex_out = work_dir / "dex"
    shutil.rmtree(classes_dir, ignore_errors=True)
    shutil.rmtree(dex_out, ignore_errors=True)
    classes_dir.mkdir(parents=True)
    dex_out.mkdir(parents=True)

    java_files = sorted(str(p) for p in java_src_dir.rglob("*.java"))
    if not java_files:
        raise RuntimeError(f"No Java sources found in {java_src_dir}")

    run([
        "javac",
        "-source", "11", "-target", "11",
        "-encoding", "UTF-8",
        "-cp", str(ANDROID_JAR),
        "-d", str(classes_dir),
        *java_files,
    ])

    jar_path = work_dir / "offline_server.jar"
    run(["jar", "cf", str(jar_path), "-C", str(classes_dir), "."])

    run([
        "java", "-cp", str(D8_JAR), "com.android.tools.r8.D8",
        "--min-api", "29",
        "--lib", str(ANDROID_JAR),
        "--output", str(dex_out),
        str(jar_path),
    ])

    out_dex = work_dir / "classes3.dex"
    shutil.copyfile(dex_out / "classes.dex", out_dex)
    print(f"[OK] Compiled classes3.dex ({out_dex.stat().st_size} B)")
    return out_dex


def compile_native_hook(native_dir: Path, work_dir: Path) -> Path:
    ndk_bin = _detect_ndk_bin()
    clangxx = ndk_bin / "aarch64-linux-android29-clang++"
    strip_bin = ndk_bin / "llvm-strip"
    out_dir = work_dir / "native"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_so = out_dir / "libv65hook.so"

    run([
        str(clangxx),
        "-std=c++17", "-shared", "-fPIC", "-O2", "-fvisibility=hidden",
        "-fno-exceptions", "-fno-rtti", "-static-libstdc++",
        "-Wall", "-Wextra", "-Werror",
        "-Wl,-z,max-page-size=16384", "-Wl,--gc-sections",
        "-llog", "-ldl",
        "-o", str(out_so),
        str(native_dir / "v65_hook.cpp"),
        str(native_dir / "v65_i18n.cpp"),
    ], timeout=60)

    if strip_bin.is_file():
        run([str(strip_bin), "--strip-unneeded", str(out_so)], timeout=30)

    print(f"[OK] Compiled libv65hook.so ({out_so.stat().st_size} B)")
    return out_so


def patch_manifest_and_res(
    base_apk: Path,
    work_dir: Path,
    package_id: str,
    app_label: str = APP_LABEL,
) -> Path:
    dec_dir = work_dir / "apktool_dec"
    shutil.rmtree(dec_dir, ignore_errors=True)

    run([
        "java", "-jar", str(APKTOOL_JAR),
        "d", "-f", "--no-src", "--no-assets",
        "-o", str(dec_dir),
        str(base_apk),
    ], timeout=120)

    # 0. Bump versionCode / versionName in apktool.yml -> reflected in AndroidManifest.xml & Unity Application.version
    yml_path = dec_dir / "apktool.yml"
    yml = yml_path.read_text(encoding="utf-8")
    yml = re.sub(r"(versionCode:\s*)'?\d+'?", rf"\g<1>{VERSION_CODE}", yml)
    yml = re.sub(r"(versionName:\s*).*", rf"\g<1>{APP_VERSION}", yml)
    yml_path.write_text(yml, encoding="utf-8")

    manifest_path = dec_dir / "AndroidManifest.xml"
    xml = manifest_path.read_text(encoding="utf-8")

    # 1. Remove Split APK requirements & force internalOnly install location
    xml = re.sub(r'\s+android:requiredSplitTypes="[^"]*"', "", xml)
    xml = re.sub(r'\s+android:splitTypes="[^"]*"', "", xml)
    xml = re.sub(r'\s+android:isSplitRequired="[^"]*"', "", xml)
    xml = re.sub(r'android:installLocation="[^"]*"', 'android:installLocation="internalOnly"', xml)
    xml = re.sub(r'<meta-data\s+android:name="com\.android\.vending\.splits(?:\.required)?"[^>]*/>', "", xml)
    xml = re.sub(r'<meta-data\s+android:name="com\.android\.vending\.derived\.apk\.id"[^>]*/>', "", xml)

    # 1b. Side-by-side package ID isolation when building com.oddno.lovelive.offline
    if package_id != "com.oddno.lovelive":
        xml = xml.replace('package="com.oddno.lovelive"', f'package="{package_id}"', 1)
        xml = xml.replace('android:authorities="com.oddno.lovelive.', f'android:authorities="{package_id}.')
        xml = xml.replace('com.oddno.lovelive.permission.C2D_MESSAGE', f'{package_id}.permission.C2D_MESSAGE')
        xml = xml.replace(
            'com.oddno.lovelive.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION',
            f'{package_id}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION',
        )

    # 2. Add storage permissions for shared .llpack in /sdcard/Download/LinkLikeOffline
    extra_perms = []
    for perm in [
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
    ]:
        if perm not in xml:
            extra_perms.append(f'    <uses-permission android:name="{perm}"/>')
    if extra_perms:
        xml = xml.replace("<application", "\n".join(extra_perms) + "\n    <application", 1)

    # 3. Attach OfflineApplication + networkSecurityConfig + usesCleartextTraffic="true"
    def patch_app_tag(m: re.Match) -> str:
        tag = m.group(0)
        if "android:name=" not in tag:
            tag = tag.replace("<application", '<application android:name="com.linklike.offline.OfflineApplication"', 1)
        if "android:networkSecurityConfig=" not in tag:
            tag = tag.replace(
                "<application",
                '<application android:networkSecurityConfig="@xml/network_security_config"',
                1,
            )
        if "android:usesCleartextTraffic=" not in tag:
            tag = tag.replace("<application", '<application android:usesCleartextTraffic="true"', 1)
        return tag

    xml = re.sub(r"<application\b[^>]*>", patch_app_tag, xml, count=1)

    # 3b. Register native in-app WebView OfflineConsoleActivity
    if "com.linklike.offline.OfflineConsoleActivity" not in xml:
        console_act = (
            '        <activity android:name="com.linklike.offline.OfflineConsoleActivity" '
            'android:exported="false" '
            'android:configChanges="orientation|screenSize|keyboardHidden" '
            'android:theme="@android:style/Theme.Material.Light.NoActionBar"/>\n    </application>'
        )
        xml = xml.replace("</application>", console_act, 1)

    manifest_path.write_text(xml, encoding="utf-8")

    # 3c. Set app_name = リンクラ
    strings_xml = dec_dir / "res" / "values" / "strings.xml"
    if strings_xml.is_file():
        st = strings_xml.read_text(encoding="utf-8")
        st_new, n = re.subn(
            r'(<string name="app_name">)[^<]*(</string>)',
            rf"\g<1>{app_label}\g<2>",
            st,
            count=1,
        )
        if n == 1:
            strings_xml.write_text(st_new, encoding="utf-8")

    # 4. Write res/xml/network_security_config.xml
    nsc_dir = dec_dir / "res" / "xml"
    nsc_dir.mkdir(parents=True, exist_ok=True)
    (nsc_dir / "network_security_config.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<network-security-config>\n'
        '    <base-config cleartextTrafficPermitted="true">\n'
        '        <trust-anchors>\n'
        '            <certificates src="system"/>\n'
        '        </trust-anchors>\n'
        '    </base-config>\n'
        '</network-security-config>\n',
        encoding="utf-8",
    )

    rebuilt_res_apk = work_dir / "rebuilt_res.apk"
    run([
        "java", "-jar", str(APKTOOL_JAR),
        "b", "-o", str(rebuilt_res_apk),
        str(dec_dir),
    ], timeout=120)
    return rebuilt_res_apk


# Static core offline safety + proven universal BGM conflict patches for v6.0.0 libil2cpp.so.
# All dynamic v6.5 features (Header fusion, Footer animation, Profile multi-page, FanLevel ranking,
# LoginBonus, BeginnerMission, Home BGM mode, Movie size, Title/Setting menus, zero red badges)
# are driven at runtime by libv65hook.so.
UNITASK_COMPLETED_ARM64 = bytes.fromhex("e0031faae1031faac0035fd6")  # mov x0, xzr; mov x1, xzr; ret
UNITASK_TRUE_ARM64 = bytes.fromhex("e0031faa210080d2c0035fd6")       # mov x0, xzr; mov x1, #1; ret

LIBIL2CPP_PATCHES_V650 = [
    (
        "Tecotec.PushTokenManager$$CheckPushToken",
        0x40F1AB4,  # VA 0x40F5AB4 - 0x4000
        bytes.fromhex("ff8302d1fe6706a9f85f07a9"),
        UNITASK_COMPLETED_ARM64,
    ),
    (
        "Tecotec.Purchase.PurchaseUsecase$$PurchaseInitialize",
        0x429E9C0,  # VA 0x42A29C0 - 0x4000
        bytes.fromhex("ffc301d1fe2300f9f65705a9"),
        UNITASK_COMPLETED_ARM64,
    ),
    (
        "Tecotec.Purchase.PurchaseUsecase$$PurchaseCheckRecovering (prevent Shop stall without Play Billing)",
        0x429EA70,  # VA 0x42A2A70 - 0x4000
        bytes.fromhex("ff4301d1fe5703a9f44f04a9"),
        UNITASK_COMPLETED_ARM64,
    ),
    (
        "Tecotec.ResourceInitializer$$InitialDownload (skip 9.5GB forced login dump -> pure on-demand)",
        0x41B3E00,  # VA 0x41B7E00 - 0x4000
        bytes.fromhex("ff8302d1fe6706a9f85f07a9"),
        UNITASK_TRUE_ARM64,
    ),
    (
        "Tecotec.SoundManager$$SetCueNameDictionary (null-safe on-demand ACB guard)",
        0x41CC15C,  # VA 0x41D015C - 0x4000
        bytes.fromhex("600500b4001440f9200500b4e1031faa134c3d94c00400b4"),
        bytes.fromhex("c00400b4001440f9800400b4e1031faa134c3d94200400b4"),
    ),
    # Universal BGM Player conflict fix (real-device verified on RhythmGame / Gacha / QuestLive / Story)
    (
        "Tecotec.BgmPlayManager$$PlaySceneChange (tail-call SuspendHome for all 24 silent/self-BGM scenes)",
        0x4CFFD40,  # VA 0x4D03D40 - 0x4000: ret -> b 0x4D040E0 (SuspendHome)
        bytes.fromhex("c0035fd6"),
        bytes.fromhex("e8000014"),
    ),
    (
        "Universal BGM SuspendHome trampoline cave (96 B inside CheckPushToken dead body @ VA 0x40F5AD0)",
        0x40F1AD0,
        bytes.fromhex(
            "684a7d3918bb40f9f40302aaf50301aaf60300aac8000037a09702f000b840f9"
            "8d35f49728008052684a3d39f903009133037db200e4006fe00313aae1031faa"
            "ff2b00f9e08301ade08300ade003803d378300916b35f497e00317aae10316aa"
        ),
        bytes.fromhex(
            "9f0a0071c1000054fd7bbfa981393094e00315aae10316aafd7bc1a881630314"
            "fd7bbfa97b393094e00313aafd7bc1a89d580314"
            "fd7bbea9e00701a975393094e00741a9e2031faafd7bc2a895e90314"
            "080340f9085d40f91f150139bde52614"
        ),
    ),
    (
        "Tecotec.SoundManager$$FadeOut (suspend Home BGM before any BGM Stop/FadeOut)",
        0x41CBBA0,  # VA 0x41CFBA0 - 0x4000
        bytes.fromhex("54fbff97"),
        bytes.fromhex("cc97fc97"),
    ),
    (
        "Tecotec.SoundManager$$PlayBGMPreview #2 (suspend Home BGM on all 5 RhythmGame preview call sites)",
        0x41CB490,  # VA 0x41CF490 - 0x4000
        bytes.fromhex("39f2ff97"),
        bytes.fromhex("9899fc97"),
    ),
    (
        "Tecotec.SoundManager$$PlayBGMPreview #1 (suspend Home BGM on timed preview overload)",
        0x41CB1F8,  # VA 0x41CF1F8 - 0x4000
        bytes.fromhex("de830094"),
        bytes.fromhex("439afc97"),
    ),
    (
        "Tecotec.BgmPlayerPlaybackController$$StartPlayback (clear isSuspended after Home BGM starts)",
        0x4AAA108,  # VA 0x4AAE108 - 0x4000
        bytes.fromhex("46040094"),
        bytes.fromhex("861ed997"),
    ),
]

DEBUG_UNITY_LOG_PATCH = (
    "UnityEngine.Logger$$set_logEnabled (DEV ONLY)",
    0x8AD2384,
    bytes.fromhex("2800001208600039c0035fd6"),
    bytes.fromhex("c0035fd6"),
)


def patch_libil2cpp_bytes(raw: bytes, debug_unity_logs: bool = False) -> bytes:
    buf = bytearray(raw)
    patches = list(LIBIL2CPP_PATCHES_V650)
    if debug_unity_logs:
        patches.append(DEBUG_UNITY_LOG_PATCH)
    for name, off, expected, replacement in patches:
        actual = bytes(buf[off : off + len(expected)])
        if actual != expected:
            raise RuntimeError(
                f"libil2cpp.so mismatch at {name} (0x{off:x}): expected {expected.hex()}, got {actual.hex()}"
            )
        buf[off : off + len(replacement)] = replacement
        print(f"[OK] Patched libil2cpp.so {name} @ 0x{off:x} ({len(replacement)} B)")
    return bytes(buf)


def assemble_unified_apk(
    base_apk: Path,
    split_apk: Path,
    rebuilt_res_apk: Path,
    patched_meta: Path,
    patched_unity_data: Path,
    classes3_dex: Path,
    native_hook_so: Path,
    offline_init_dir: Path,
    variant_meta: dict,
    out_unsigned: Path,
    compresslevel: int | None = None,
    debug_unity_logs: bool = False,
) -> None:
    res_override: dict[str, tuple[bytes, int]] = {}
    with zipfile.ZipFile(rebuilt_res_apk, "r") as zr:
        for info in zr.infolist():
            if info.filename in ("AndroidManifest.xml", "resources.arsc") or info.filename.startswith("res/"):
                res_override[info.filename] = (zr.read(info.filename), info.compress_type)

    with zipfile.ZipFile(out_unsigned, "w", compresslevel=compresslevel) as zout:
        written: set[str] = set()

        def write_entry(name: str, data: bytes, compress_type: int) -> None:
            zi = zipfile.ZipInfo(name)
            zi.date_time = (2026, 6, 30, 12, 0, 0)
            zi.compress_type = compress_type
            zi.create_system = 3
            zi.external_attr = 0o100644 << 16
            zout.writestr(zi, data)
            written.add(name)

        # 1. Rebuilt AndroidManifest.xml, resources.arsc (MUST be ZIP_STORED on API 30+), and res/*
        for name, (data, ctype) in res_override.items():
            if name == "resources.arsc":
                ctype = zipfile.ZIP_STORED
            write_entry(name, data, ctype)

        # 2. Remaining entries from base.apk (replacing global-metadata.dat and data.unity3d)
        with zipfile.ZipFile(base_apk, "r") as zb:
            for info in zb.infolist():
                nm = info.filename
                if nm.startswith("META-INF/") or nm == "stamp-cert-sha256" or nm in written:
                    continue
                if nm == "assets/bin/Data/Managed/Metadata/global-metadata.dat":
                    write_entry(nm, patched_meta.read_bytes(), zipfile.ZIP_DEFLATED)
                    continue
                if nm == "assets/bin/Data/data.unity3d":
                    write_entry(nm, patched_unity_data.read_bytes(), info.compress_type)
                    continue
                write_entry(nm, zb.read(nm), info.compress_type)

        # 3. Embedded offline server & in-app WebView console (classes3.dex)
        write_entry("classes3.dex", classes3_dex.read_bytes(), zipfile.ZIP_DEFLATED)

        # 4. Merge all arm64-v8a native libraries + inject libv65hook.so
        with zipfile.ZipFile(split_apk, "r") as zs:
            for info in zs.infolist():
                if info.filename.startswith("lib/arm64-v8a/") and info.filename.endswith(".so"):
                    data = zs.read(info.filename)
                    if info.filename == "lib/arm64-v8a/libil2cpp.so":
                        data = patch_libil2cpp_bytes(data, debug_unity_logs=debug_unity_logs)
                    write_entry(info.filename, data, zipfile.ZIP_DEFLATED)
        write_entry("lib/arm64-v8a/libv65hook.so", native_hook_so.read_bytes(), zipfile.ZIP_DEFLATED)

        # 5. Bundle assets/offline_init/ + variant.json
        for p in sorted(offline_init_dir.rglob("*")):
            if p.is_file():
                rel = p.relative_to(offline_init_dir).as_posix()
                write_entry(f"assets/offline_init/{rel}", p.read_bytes(), zipfile.ZIP_DEFLATED)
        write_entry(
            "assets/offline_init/variant.json",
            json.dumps(variant_meta, indent=2).encode("utf-8"),
            zipfile.ZIP_DEFLATED,
        )

    print(
        f"[OK] Assembled unsigned APK [{variant_meta['package_id']}]: "
        f"{out_unsigned} ({out_unsigned.stat().st_size / (1024*1024):.1f} MiB)"
    )


def align_and_sign(unsigned_apk: Path, final_apk: Path, proj: Path) -> None:
    ks_pass, key_pass = ensure_keystore()
    aligned_apk = unsigned_apk.parent / "aligned.apk"
    signed_apk = unsigned_apk.parent / "signed.apk"

    zipalign_bin = BUILD_TOOLS / "zipalign"
    if zipalign_bin.is_file():
        run([str(zipalign_bin), "-f", "-P", "16", "4", str(unsigned_apk), str(aligned_apk)])
    else:
        win_stage = proj / "build" / "_sign_tmp"
        shutil.rmtree(win_stage, ignore_errors=True)
        win_stage.mkdir(parents=True)
        st_unsigned = win_stage / "unsigned.apk"
        st_aligned = win_stage / "aligned.apk"
        shutil.copyfile(unsigned_apk, st_unsigned)

        run([
            str(BUILD_TOOLS / "zipalign.exe"),
            "-f", "-P", "16", "4",
            to_win_path(st_unsigned),
            to_win_path(st_aligned),
        ])
        shutil.copyfile(st_aligned, aligned_apk)
        shutil.rmtree(win_stage, ignore_errors=True)

    sign_env = os.environ.copy()
    sign_env["LINKLIKE_KS_PASS"] = ks_pass
    sign_env["LINKLIKE_KEY_PASS"] = key_pass
    sign_cmd = [
        "java", "-jar", str(APKSIGNER_JAR), "sign",
        "--ks", str(KEYSTORE_PATH),
        "--ks-key-alias", KEYSTORE_ALIAS,
        "--ks-pass", "env:LINKLIKE_KS_PASS",
        "--key-pass", "env:LINKLIKE_KEY_PASS",
        "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true",
        "--out", str(signed_apk),
        str(aligned_apk),
    ]
    print("+", " ".join(sign_cmd), flush=True)
    res = subprocess.run(sign_cmd, stdin=subprocess.DEVNULL, env=sign_env, timeout=180)
    if res.returncode != 0:
        raise RuntimeError(f"apksigner failed (rc={res.returncode})")

    run([
        "java", "-jar", str(APKSIGNER_JAR), "verify", "--verbose",
        str(signed_apk),
    ])

    final_apk.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(signed_apk, final_apk)
    print(f"[OK] Final signed APK -> {final_apk} ({final_apk.stat().st_size / (1024*1024):.1f} MiB)")


PACKAGE_TARGETS = {
    "main": {
        "package_id": "com.oddno.lovelive",
        "port": 18492,
        "out_name": f"linklike-v{APP_VERSION}-arm64.apk",
    },
    "offline": {
        "package_id": "com.oddno.lovelive.offline",
        "port": 18493,
        "out_name": f"linklike-v{APP_VERSION}-offline-arm64.apk",
    },
}


def build_package(
    pkg_key: str,
    args: argparse.Namespace,
    archive: Path,
    proj: Path,
    classes3_dex: Path,
    native_hook_so: Path,
    patched_unity_data: Path,
    offline_init: Path,
) -> Path:
    spec = PACKAGE_TARGETS[pkg_key]
    package_id = args.package_id or spec["package_id"]
    port = args.port or spec["port"]
    out_apk = Path(args.out) if (args.out and args.package != "all") else (proj / "out" / spec["out_name"])

    base_apk = archive / "raw" / "base.apk"
    split_apk = archive / "raw" / "split_config.arm64_v8a.apk"

    p_tmp = FAST_TMP / f"v650_{pkg_key}"
    p_tmp.mkdir(parents=True, exist_ok=True)

    patched_meta = p_tmp / f"global-metadata-{port}.dat"
    if not (args.fast and patched_meta.is_file()):
        run([
            "python3", str(proj / "tools" / "patch_metadata.py"),
            "--apk", str(base_apk),
            "--out", str(patched_meta),
            "--base-url", f"http://127.0.0.1:{port}",
        ])

    rebuilt_res = p_tmp / "rebuilt_res.apk"
    if not (args.fast and rebuilt_res.is_file()):
        rebuilt_res = patch_manifest_and_res(base_apk, p_tmp, package_id=package_id, app_label=APP_LABEL)

    variant_meta = {
        "variant": "v650",
        "app_version": APP_VERSION,
        "version_code": int(VERSION_CODE),
        "package_id": package_id,
        "port": port,
        "app_label": APP_LABEL,
    }

    unsigned_apk = p_tmp / "unsigned.apk"
    assemble_unified_apk(
        base_apk=base_apk,
        split_apk=split_apk,
        rebuilt_res_apk=rebuilt_res,
        patched_meta=patched_meta,
        patched_unity_data=patched_unity_data,
        classes3_dex=classes3_dex,
        native_hook_so=native_hook_so,
        offline_init_dir=offline_init,
        variant_meta=variant_meta,
        out_unsigned=unsigned_apk,
        compresslevel=1 if args.fast else None,
        debug_unity_logs=args.debug_unity_logs,
    )

    align_and_sign(unsigned_apk, out_apk, proj)
    return out_apk


def main() -> int:
    default_proj = str(Path(__file__).resolve().parent.parent)
    ap = argparse.ArgumentParser(description="Build Link! Like! Love Live! v6.5.0 Ultimate Offline APK.")
    ap.add_argument(
        "--package",
        choices=["main", "offline", "all"],
        default="all",
        help="Target package ID: main (com.oddno.lovelive), offline (com.oddno.lovelive.offline), or all",
    )
    ap.add_argument("--archive", default=_default_archive())
    ap.add_argument("--proj", default=default_proj)
    ap.add_argument("--package-id", default=None, help="Explicit Android package ID override (single target only)")
    ap.add_argument("--port", type=int, default=None, help="Override embedded HTTP server port")
    ap.add_argument("--out", default=None, help="Output APK path (single target only)")
    ap.add_argument("--skip-data-gen", action="store_true")
    ap.add_argument("--pack-meta-dir", default=None, help="Directory with prebuilt assets.idx + pack_manifest.json (with SHA-256)")
    ap.add_argument("--fast", action="store_true", help="Reuse cached metadata/unity/res & fast zip compression")
    ap.add_argument("--debug-unity-logs", action="store_true", help="DEV ONLY: keep UnityEngine.Logger.logEnabled=true")
    args = ap.parse_args()

    archive = Path(args.archive)
    proj = Path(args.proj)
    FAST_TMP.mkdir(parents=True, exist_ok=True)
    py_bin = _detect_python()

    # 1. Generate clean zero-PII DBs + AssetSizes-enriched masterdata_ro.sqlite
    offline_init = FAST_TMP / "offline_init"
    if not (args.skip_data_gen or args.fast) or not (offline_init / "seeds.json").is_file():
        run([
            py_bin,
            str(proj / "tools" / "gen_init_data.py"),
            "--archive", str(archive),
            "--out-dir", str(offline_init),
            "--catalog-mode", "ondemand",
        ])

    # 1b. Embed semantic pack index (assets.idx + pack_manifest.json) for zero-wait remote Range streaming
    if args.pack_meta_dir:
        pm_dir = Path(args.pack_meta_dir)
        shutil.copyfile(pm_dir / "assets.idx", offline_init / "assets.idx")
        shutil.copyfile(pm_dir / "pack_manifest.json", offline_init / "pack_manifest.json")
        print(f"[OK] Embedded prebuilt semantic pack index from {pm_dir}")
    else:
        idx_cmd = [
            "python3",
            str(proj / "tools" / "pack_assets.py"),
            "--archive", str(archive),
            "index-only",
            "--out-dir", str(offline_init),
        ]
        repo_manifest = proj / "tools" / "pack_manifest.json"
        if repo_manifest.is_file():
            idx_cmd += ["--from-manifest", str(repo_manifest)]
        run(idx_cmd)

    # 1c. Validate and compile 4-language locale packs into offline_init/locales/
    run([
        "python3",
        str(proj / "tools" / "i18n_check.py"),
        "--locales-dir", str(proj / "locales"),
        "--strict",
    ])
    run([
        "python3",
        str(proj / "tools" / "i18n_pack.py"),
        "--locales-dir", str(proj / "locales"),
        "--out-dir", str(offline_init / "locales"),
    ])

    # 2. Patch Unity data.unity3d once (shared across both package IDs)
    patched_unity_data = FAST_TMP / "data_v650.unity3d"
    if not (args.fast and patched_unity_data.is_file()):
        run([
            py_bin,
            str(proj / "tools" / "patch_unity_data.py"),
            "--apk", str(archive / "raw" / "base.apk"),
            "--out", str(patched_unity_data),
            "--locales-dir", str(proj / "locales"),
        ])

    # 3. Compile embedded Java server & in-app WebView console -> classes3.dex
    classes3_dex = compile_dex(proj / "android_server" / "src", FAST_TMP)

    # 4. Compile native AArch64 hook engine -> libv65hook.so
    native_hook_so = compile_native_hook(proj / "native_hook", FAST_TMP)

    targets = ["main", "offline"] if args.package == "all" else [args.package]
    for pkg_key in targets:
        print(f"\n==================== Building v6.5.0 ({pkg_key}: {PACKAGE_TARGETS[pkg_key]['package_id']}) ====================", flush=True)
        build_package(pkg_key, args, archive, proj, classes3_dex, native_hook_so, patched_unity_data, offline_init)
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""从仓库内的 v1.228 APK 构建本机签名的 820A 修复包。"""

import argparse
import hashlib
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = Path("com/xiaopeng/qa/camera")
BASE = ROOT / "release" / "P7打灯转向辅助_v1.228_820A.apk"
BASE_SHA256 = "b09192555b571b05468a6afb15b5e9ab8cb42836061d27a7063f6acbe4c1a0c8"
CLASSES = ("AdbClient", "Camera1Preview", "OverlayTouch", "RearMirror", "SideWarning", "SignalGate")


def run(*args, cwd=None):
    subprocess.run([str(arg) for arg in args], cwd=cwd, check=True)


def version(path):
    return tuple(map(int, re.findall(r"\d+", path.name)))


def signing_files(directory, keytool):
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    store = directory / "820a.p12"
    password = directory / "820a.password"
    if not password.exists():
        with os.fdopen(os.open(password, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as stream:
            stream.write(secrets.token_hex(24) + "\n")
    if not store.exists():
        run(keytool, "-genkeypair", "-storetype", "PKCS12", "-keystore", store,
            "-storepass:file", password, "-alias", "p7-820a", "-keyalg", "RSA",
            "-keysize", "3072", "-validity", "10000", "-dname", "CN=P7 ViewAssist 820A")
        os.chmod(store, 0o600)
    return store, password


def build(args):
    if hashlib.sha256(BASE.read_bytes()).hexdigest() != BASE_SHA256:
        raise SystemExit("v1.228 基础 APK 的 SHA-256 与补丁基线不一致")
    sdk = args.sdk.resolve()
    tools = args.build_tools or max((sdk / "build-tools").iterdir(), key=version)
    platform = args.android_jar or max((sdk / "platforms").glob("*/android.jar"),
                                     key=lambda path: version(path.parent))
    suffix = ".exe" if os.name == "nt" else ""
    jdk = args.jdk / "bin" if args.jdk else Path("")
    java, javac, keytool = (jdk / (name + suffix) for name in ("java", "javac", "keytool"))

    with tempfile.TemporaryDirectory(prefix="p7-820a-") as temporary:
        work = Path(temporary)
        decoded = work / "apk"
        java_apktool = [java, "-jar", args.apktool.resolve()]
        run(*java_apktool, "d", "-f", "-o", decoded, BASE)
        run("git", "apply", "--unidiff-zero", ROOT / "tools" / "v1.228.patch", cwd=decoded)

        # 保留资源 ID。新包从资源表与归档中一并移除旧 ADB 私钥。
        (decoded / "res" / "raw" / "adb_key.pem").unlink()
        public = decoded / "res" / "values" / "public.xml"
        public.write_text(re.sub(r'^.*type="raw" name="adb_key".*\n', '',
                                 public.read_text(encoding="utf-8"), flags=re.M), encoding="utf-8")
        metadata = decoded / "apktool.yml"
        metadata.write_text(metadata.read_text(encoding="utf-8")
                            .replace("versionCode: 228", "versionCode: 231")
                            .replace("versionName: 1.228", "versionName: 1.231"), encoding="utf-8")

        sources = ROOT / "src" / PACKAGE
        compiled = work / "classes"
        dex = work / "dex"
        compiled.mkdir()
        dex.mkdir()
        run(javac, "--release", "8", "-encoding", "UTF-8", "-classpath", platform, "-d", compiled,
            *(sources / (name + ".java") for name in (*CLASSES, "OverlayPresets")))
        replacements = []
        for name in CLASSES:
            for source_dex in decoded.glob("smali*"):
                folder = source_dex / PACKAGE
                for old in [folder / (name + ".smali"), *folder.glob(name + "$*.smali")]:
                    old.unlink(missing_ok=True)
            class_dir = compiled / PACKAGE
            replacements.extend([class_dir / (name + ".class"), *sorted(class_dir.glob(name + "$*.class"))])
        run(java, "-cp", tools / "lib" / "d8.jar", "com.android.tools.r8.D8",
            "--min-api", "28", "--lib", platform, "--output", dex, *replacements)

        unsigned = work / "unsigned.apk"
        run(*java_apktool, "b", "-o", unsigned, decoded)
        with zipfile.ZipFile(unsigned, "a", compression=zipfile.ZIP_DEFLATED) as archive:
            if "classes3.dex" in archive.namelist():
                raise SystemExit("基础 APK 出现了意外的 classes3.dex")
            archive.write(dex / "classes.dex", "classes3.dex")
        aligned = work / "aligned.apk"
        run(tools / ("zipalign" + suffix), "-f", "-p", "4", unsigned, aligned)
        store, password = signing_files(args.signing_dir.resolve(), keytool)
        result = work / "signed.apk"
        apksigner = [java, "-jar", tools / "lib" / "apksigner.jar"]
        run(*apksigner, "sign", "--ks", store, "--ks-key-alias", "p7-820a",
            "--ks-pass", "file:" + str(password), "--out", result, aligned)
        run(*apksigner, "verify", "--min-sdk-version", "28", "--print-certs", result)
        run(tools / ("zipalign" + suffix), "-c", "-p", "4", result)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_bytes(result.read_bytes())
        print(f"已生成 {args.output.resolve()}")
        print(f"SHA-256 {hashlib.sha256(args.output.read_bytes()).hexdigest()}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    parser.add_argument("--sdk", type=Path, default=sdk, required=not sdk)
    parser.add_argument("--apktool", type=Path, required=True)
    parser.add_argument("--jdk", type=Path)
    parser.add_argument("--build-tools", type=Path)
    parser.add_argument("--android-jar", type=Path)
    parser.add_argument("--signing-dir", type=Path,
                        default=Path.home() / ".local/share/p7-viewassist-signing")
    parser.add_argument("--output", type=Path, default=ROOT / "out" / "P7_ViewAssist_820A_v1.231.apk")
    build(parser.parse_args())


if __name__ == "__main__":
    main()

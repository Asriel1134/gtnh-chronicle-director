#!/usr/bin/env python3
"""Build the release with official GTNHGradle and validate the finished JAR."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parent
NAME = "GTNH-Chronicle-Director-1.1.0.jar"


def verify(artifact):
    artifact = Path(artifact)
    with zipfile.ZipFile(artifact) as jar:
        if jar.testzip() is not None:
            raise ValueError("Broken JAR entry CRC")
        names = jar.namelist()
        if len(names) != len(set(names)):
            raise ValueError("Duplicate JAR entries")
        entry = "cn/gtnh/chronicle/director/DirectorMod.class"
        if entry not in names:
            raise ValueError("Missing DirectorMod")
        classes = [n for n in names if n.endswith(".class")]
        for name in classes:
            if not name.startswith("cn/gtnh/chronicle/director/"):
                raise ValueError(f"Unexpected bundled bytecode: {name}")
            data = jar.read(name)
            if len(data) < 8 or data[:4] != b"\xca\xfe\xba\xbe" or struct.unpack(">H", data[6:8])[0] != 52:
                raise ValueError(f"Non-Java-8 classfile: {name}")
        manifest = jar.read("META-INF/MANIFEST.MF").decode("utf-8").replace("\r\n ", "").replace("\n ", "")
        for header in ("FMLCorePlugin: cn.gtnh.chronicle.director.asm.DirectorAudioPlugin", "FMLCorePluginContainsFMLMod: true"):
            if header.lower() not in manifest.lower():
                raise ValueError("Missing required coremod discovery header: " + header)
        meta = json.loads(jar.read("mcmod.info"))
        if len(meta) != 1 or meta[0]["modid"] != "chronicle_director" or meta[0]["version"] != "1.1.0":
            raise ValueError("Unexpected mod metadata")
    print("RELEASE_JAR_OK", artifact.name, f"{len(classes)} Java 8 classes",
          artifact.stat().st_size, hashlib.sha256(artifact.read_bytes()).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", type=Path, help="validate existing JAR only")
    parser.add_argument("--offline", action="store_true", help="requires prior dependency cache")
    parser.add_argument("--gradle", type=Path, help="optional installed official Gradle 9.7.1")
    args, extra = parser.parse_known_args()
    if args.verify:
        if extra:
            parser.error("Gradle flags cannot accompany --verify")
        verify(args.verify)
        return
    gradle = [str(args.gradle.resolve())] if args.gradle else (
        ["cmd", "/d", "/c", str(ROOT / "gradlew.bat")] if os.name == "nt" else [str(ROOT / "gradlew")])
    env = os.environ.copy()
    env["VERSION"] = "1.1.0"
    cmd = gradle + ["--no-configuration-cache", "--console=plain", "reobfJar"]
    if args.offline:
        cmd.append("--offline")
    subprocess.run(cmd + extra, cwd=ROOT, env=env, check=True)
    source = ROOT / "build/libs" / NAME
    verify(source)
    dest = ROOT / "dist" / NAME
    dest.parent.mkdir(exist_ok=True)
    shutil.copy2(source, dest)
    verify(dest)


if __name__ == "__main__":
    main()

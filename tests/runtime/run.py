#!/usr/bin/env python3
"""Use actual Forge 1614 and the GTNH 2.9.3 RFB loader on a packaged Director jar.
This is class discovery/disabled event dispatch only, not a gameplay render.
"""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import sys
import urllib.request

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(ROOT))
from build_release import verify

FORGE = "https://maven.minecraftforge.net/net/minecraftforge/forge/1.7.10-10.13.4.1614-1.7.10/forge-1.7.10-10.13.4.1614-1.7.10-universal.jar"
MAVEN = "https://repo.maven.apache.org/maven2/"
PINS = {
    "forge1614.jar": (FORGE, "00d1ca02192c7efb87da95552ebf247021f1e1d642f86d0a03076314def11529"),
    "guava.jar": (MAVEN + "com/google/guava/guava/17.0/guava-17.0.jar", "8c36a80ea613d0b6b8040a17cf837c5bbe3677bc1b06a058a6c174fdb787ebbc"),
    "asm-all.jar": (MAVEN + "org/ow2/asm/asm-all/5.0.3/asm-all-5.0.3.jar", "09d44e6adddaab9fd89ea3164c439f71c755769fa8d3a940352ab3d2003b98ff"),
    "log4j-api.jar": (MAVEN + "org/apache/logging/log4j/log4j-api/2.0-beta9/log4j-api-2.0-beta9.jar", "eb0ca9bdd938f80711152a758d6bc331a8b0d769199d457294dc67ed03f73498"),
    "log4j-core.jar": (MAVEN + "org/apache/logging/log4j/log4j-core/2.0-beta9/log4j-core-2.0-beta9.jar", "dcde6033b205433d6e9855c93740f798951fa3a3f252035a768d9f356fde806d"),
    "forgePatches.jar": ("https://github.com/GTNewHorizons/lwjgl3ify/releases/download/3.1.0/lwjgl3ify-3.1.0-forgePatches.jar", "d23da7c37b2787b7b5581d40eac04df86550a053b1a850f42107115f59d75699"),
}


def prepare(cache, offline):
    cache.mkdir(parents=True, exist_ok=True)
    for name, (url, pin) in PINS.items():
        p = cache / name
        if not p.exists():
            if offline:
                raise FileNotFoundError(p)
            with tempfile.NamedTemporaryFile(dir=cache, delete=False) as tmp:
                path = Path(tmp.name)
                try:
                    with urllib.request.urlopen(url, timeout=60) as response:
                        shutil.copyfileobj(response, tmp)
                    tmp.flush()
                    if hashlib.sha256(path.read_bytes()).hexdigest() != pin:
                        raise RuntimeError(f"Checksum mismatch {name}")
                except Exception:
                    tmp.close()
                    path.unlink()
                    raise
            path.replace(p)
        if hashlib.sha256(p.read_bytes()).hexdigest() != pin:
            raise RuntimeError(f"Checksum mismatch {p}; check cache manually.")
    return {name: cache / name for name in PINS}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--artifact", type=Path, default=ROOT / "dist/GTNH-Chronicle-Director-1.0.4.jar")
    p.add_argument("--cache", type=Path, required=True)
    p.add_argument("--javac", required=True)
    p.add_argument("--java", action="append", required=True, help="Repeat for each Java 17/21/25 runtime")
    p.add_argument("--offline", action="store_true")
    args = p.parse_args()
    jar = args.artifact.resolve()
    verify(jar)
    files = prepare(args.cache.resolve(), args.offline)
    with tempfile.TemporaryDirectory(prefix="director-runtime-") as dirname:
        base = Path(dirname)
        classes = base / "classes"
        # Do not ingest Minecraft's distribution log4j2.xml in this isolated
        # test fixture: it references an unavailable GUI-console appender.
        log_config = base / "log4j2.xml"
        log_config.write_text('<?xml version="1.0" encoding="UTF-8"?>'
                              '<Configuration status="WARN"><Appenders><Console name="Console">'
                              '<PatternLayout pattern="%level %logger: %msg%n"/></Console>'
                              '</Appenders><Loggers><Root level="WARN"><AppenderRef ref="Console"/>'
                              '</Root></Loggers></Configuration>', encoding="utf8")
        log_option = "-Dlog4j.configurationFile=" + log_config.as_uri()
        classic = [jar] + [value for name, value in files.items() if name != "forgePatches.jar"]
        rfb = [files["forgePatches.jar"]] + classic
        cp = os.pathsep.join(map(str, rfb))
        subprocess.run([args.javac, "--release", "17", "-proc:none", "-cp", cp, "-d", str(classes),
                        str(HERE / "ForgeDiscovery.java"), str(HERE / "RfbDiscovery.java")], check=True)
        for java in args.java:
            subprocess.run([java, log_option, "-cp", os.pathsep.join(map(str, classic + [classes])),
                            "audit.ForgeDiscovery", str(jar)], cwd=base, check=True)
            subprocess.run([java, log_option, "-Djava.system.class.loader=com.gtnewhorizons.retrofuturabootstrap.RfbSystemClassLoader",
                            "-cp", cp + os.pathsep + str(classes), "audit.RfbDiscovery", str(jar)], cwd=base, check=True)


if __name__ == "__main__":
    main()

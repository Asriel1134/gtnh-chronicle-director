"""Verify generated timelines with the pinned external ReplayMod's real Java API.

This is a data-level test, not a Minecraft/GPU replay. It never opens a game
world, starts a replay, connects to a server, or renders any frames.
"""
from pathlib import Path
import argparse
import hashlib
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PIN = "00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09"

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--release-jar", type=Path, help="Use existing production mod JAR; compile fixtures only")
    p.add_argument("--replaymod", type=Path, required=True, help="Official pinned V2.0 Java archive")
    p.add_argument("--dependency", type=Path, required=True, action="append",
                   help="Repeat for Gson, Guava, Log4j API/core and official mapped game classpath")
    p.add_argument("--java", type=Path, default=None, help="Java runtime to execute")
    args = p.parse_args()
    if hashlib.sha256(args.replaymod.read_bytes()).hexdigest() != PIN:
        p.error("ReplayMod SHA-256 does not match the supported release")
    bin_name = "javac.exe" if os.name == "nt" else "javac"
    java_name = "java.exe" if os.name == "nt" else "java"
    jdk = Path(os.environ["JAVA_HOME"]) / "bin" if "JAVA_HOME" in os.environ else None
    compiler = str(jdk / bin_name) if jdk else shutil.which(bin_name)
    java = str(args.java) if args.java else str(jdk / java_name) if jdk else shutil.which(java_name)
    if not compiler or not java:
        p.error("Set JAVA_HOME to a JDK 17 or 25")
    cp = [args.replaymod.resolve(strict=True), *(d.resolve(strict=True) for d in args.dependency)]
    home = ROOT / "src/main/java/cn/gtnh/chronicle/director"
    sources = [home/"Json.java",home/"JobSpec.java",home/"Archive.java",home/"ReplayAdapter.java",home/"StartupGate.java",home/"WarmupGate.java",home/"SessionFlag.java",home/"TerrainProbe.java"]
    sources += [home/(name+".java") for name in ("AudioBridge","AudioDecode","OfflineSoundMix","GameSoundCapture")]
    if args.release_jar:
        release = args.release_jar.resolve(strict=True)
        print(f"Testing existing release binary SHA-256: {hashlib.sha256(release.read_bytes()).hexdigest()}", flush=True)
        cp = [release,*cp]
        sources = []
    sources.append(ROOT/"tests/ForkTimelineContract.java")
    with tempfile.TemporaryDirectory(prefix="director-fork-contract-") as tmp:
        subprocess.run([compiler,"--release","8","-encoding","UTF-8","-cp",os.pathsep.join(map(str,cp)),
                        "-d",tmp,*map(str,sources)],check=True)
        subprocess.run([java,"-ea","-cp",os.pathsep.join([*map(str,cp),tmp]),
                        "cn.gtnh.chronicle.director.ForkTimelineContract"],check=True)

if __name__ == "__main__":
    main()

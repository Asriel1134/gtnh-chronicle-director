#!/usr/bin/env python3
"""Verify the release adapter's initial camera pose contract using the pinned ReplayMod binary."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request

ROOT=Path(__file__).resolve().parents[1]
URL="https://github.com/Strawxg/Replaymod-For-GTNH/releases/download/V2.0/Replaymod-2.5.2-GTNH-release2.0.jar"
PIN="00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09"
GSON_URL="https://repo.maven.apache.org/maven2/com/google/code/gson/gson/2.2.4/gson-2.2.4.jar"
GSON_PIN="c0328cd07ca9e363a5acd00c1cf4afe8cf554bd6d373834981ba05cebec687fb"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--release-jar",type=Path)
    p.add_argument("--replaymod-jar",type=Path)
    p.add_argument("--gson-jar",type=Path)
    a=p.parse_args()
    with tempfile.TemporaryDirectory(prefix="director-native-pose-") as folder:
        d=Path(folder)
        replay=a.replaymod_jar.resolve(strict=True) if a.replaymod_jar else d/"ReplayMod.jar"
        if not a.replaymod_jar:
            with urllib.request.urlopen(URL,timeout=90) as resp:
                replay.write_bytes(resp.read(32*1024*1024))
        if hashlib.sha256(replay.read_bytes()).hexdigest()!=PIN:
            raise ValueError("ReplayMod binary SHA256 mismatch")
        gson=a.gson_jar.resolve(strict=True) if a.gson_jar else d/"gson.jar"
        if not a.gson_jar:
            with urllib.request.urlopen(GSON_URL,timeout=60) as resp:
                gson.write_bytes(resp.read(1024*1024))
        if hashlib.sha256(gson.read_bytes()).hexdigest()!=GSON_PIN:
            raise ValueError("Gson dependency SHA256 mismatch")
        java_home=os.environ.get("JAVA_HOME")
        jdk=Path(java_home)/"bin" if java_home else None
        javac=str(jdk/"javac") if jdk and (jdk/"javac").is_file() else shutil.which("javac")
        java=str(jdk/"java") if jdk and (jdk/"java").is_file() else "java"
        compiler=[javac] if javac else [java,"--module","jdk.compiler/com.sun.tools.javac.Main"]
        target=["--release","8"] if javac else ["-source","8","-target","8"]
        source=ROOT/"src/main/java/cn/gtnh/chronicle/director"
        files=[source/(x+".java") for x in ("ReplayAdapter","AudioBridge","AudioDecode","OfflineSoundMix","GameSoundCapture","StartupGate","WarmupGate","TerrainProbe","SessionFlag")]
        cp=[str(replay),str(gson)]
        if a.release_jar:
            cp.insert(0,str(a.release_jar.resolve(strict=True)))
            files=[]
        classes=d/"classes";classes.mkdir()
        subprocess.run([*compiler,*target,"-proc:none","-encoding","UTF-8","-cp",os.pathsep.join(cp),"-d",str(classes),*map(str,files),str(ROOT/"tests/InitialPoseContract.java")],check=True)
        subprocess.run([java,"-ea","-cp",os.pathsep.join([*cp,str(classes)]),"cn.gtnh.chronicle.director.InitialPoseContract"],check=True)
if __name__=="__main__":
    main()

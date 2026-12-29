#!/usr/bin/env python3
"""Compile and exercise the production mixer against real WAV sample values."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT=Path(__file__).resolve().parents[1]
JAVA=ROOT/"src/main/java/cn/gtnh/chronicle/director"

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release-jar",type=Path,help="Use the actual mod release classes rather than compiling source")
    a=parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="director-offline-sound-") as tmp:
        d=Path(tmp)
        classes=d/"classes"
        classes.mkdir()
        fixtures=d/"fixtures"
        fixtures.mkdir()
        jhome=Path(os.environ["JAVA_HOME"])/"bin" if "JAVA_HOME" in os.environ else None
        javac=str(jhome/"javac") if jhome and (jhome/"javac").is_file() else shutil.which("javac")
        java=str(jhome/"java") if jhome and (jhome/"java").is_file() else "java"
        compiler=[javac] if javac else [java,"--module","jdk.compiler/com.sun.tools.javac.Main"]
        target=["--release","8"] if javac else ["-source","8","-target","8"]
        source=[JAVA/"OfflineSoundMix.java"]
        cp=[]
        if a.release_jar:
            cp=[str(a.release_jar.resolve(strict=True))]
            source=[]
        subprocess.run([*compiler,*target,"-encoding","UTF-8","-proc:none",
                        *(["-cp",os.pathsep.join(cp)] if cp else []),"-d",str(classes),
                        *map(str,source),str(ROOT/"tests/OfflineSoundMixContract.java")],check=True)
        subprocess.run([java,"-ea","-cp",os.pathsep.join([*cp,str(classes)]),
                        "cn.gtnh.chronicle.director.OfflineSoundMixContract",str(fixtures)],check=True)

if __name__=="__main__":
    main()

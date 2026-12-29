#!/usr/bin/env python3
"""Check Director's production sound hook against Mojang + Forge binaries, never game recordings/assets."""
import argparse
import hashlib
import lzma
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
ASSETS = {
    "client.jar": ("https://launcher.mojang.com/v1/objects/e80d9b3bf5085002218d4be59e668bac718abbc6/client.jar","a4fc2284657544e0f4bcc964f927c2fda3e3a205178ed1d5d58883aaf9780cce"),
    "mappings.zip": ("https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp/1.7.10/mcp-1.7.10-srg.zip","d49df5c445dcf00ada532ab3b0e4283bf4b05ac13f210647658dfd3cec8b34c2"),
    "forge.jar": ("https://maven.minecraftforge.net/net/minecraftforge/forge/1.7.10-10.13.4.1614-1.7.10/forge-1.7.10-10.13.4.1614-1.7.10-universal.jar","00d1ca02192c7efb87da95552ebf247021f1e1d642f86d0a03076314def11529"),
    "launch.jar": ("https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar","57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f"),
    "asm.jar": ("https://repo.maven.apache.org/maven2/org/ow2/asm/asm-all/5.0.3/asm-all-5.0.3.jar","09d44e6adddaab9fd89ea3164c439f71c755769fa8d3a940352ab3d2003b98ff"),
    "pack200.jar": ("https://repo.maven.apache.org/maven2/org/glavo/pack200/0.3.0/pack200-0.3.0.jar","9b65fae9a51947f8d9bb9f2baf5eeacbddc74423037372fe3d4f62b78f30635d"),
    "Replay.jar": ("https://github.com/Strawxg/Replaymod-For-GTNH/releases/download/V2.0/Replaymod-2.5.2-GTNH-release2.0.jar","00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09"),
}

def fetch(name, url, path):
    for attempt in range(3):
        print(f"ABI dependency {name}: {url} ({attempt+1}/3)", flush=True)
        try:
            request = urllib.request.Request(url, headers={"User-Agent": "Chronicle-Director-ABI-Check/1"})
            with urllib.request.urlopen(request, timeout=90) as r, path.open("wb") as f:
                shutil.copyfileobj(r, f)
            return
        except (urllib.error.URLError, TimeoutError) as exc:
            transient = not isinstance(exc, urllib.error.HTTPError) or exc.code in (408, 429, 500, 502, 503, 504)
            if not transient or attempt == 2:
                raise RuntimeError(f"ABI dependency {name} failed ({url}): {exc}") from exc
            print(f"Transient dependency failure: {exc}; retrying", flush=True)
            time.sleep(5 * (attempt + 1))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--release-jar", type=Path, help="Verify the packaged, reobfuscated artifact, not source")
    p.add_argument("--deps-dir", type=Path, help="Use already downloaded dependencies by the names in ASSETS")
    args = p.parse_args()
    with tempfile.TemporaryDirectory(prefix="chronicle-abi-") as tmp:
        d = Path(tmp)
        sources = args.deps_dir.resolve(strict=True) if args.deps_dir else d
        deps = {}
        for name, (url,digest) in ASSETS.items():
            path = sources / name
            if not args.deps_dir:
                fetch(name, url, path)
            if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
                raise ValueError("Unexpected binary: " + name)
            deps[name] = path
        with ZipFile(deps["forge.jar"]) as z:
            (d/"patch.pack").write_bytes(lzma.decompress(z.read("binpatches.pack.lzma")))
        with ZipFile(deps["mappings.zip"]) as z:
            (d/"joined.srg").write_bytes(z.read("joined.srg"))
        jars = [deps[k] for k in ("asm.jar","forge.jar","launch.jar","pack200.jar")]
        src = ROOT / "src/main/java/cn/gtnh/chronicle/director/asm"
        files = list(src.glob("*.java"))
        release = ""
        if args.release_jar:
            artifact = args.release_jar.resolve(strict=True)
            jars.insert(0,artifact); files = []; release = str(artifact)
        cp = os.pathsep.join(map(str,jars))
        home = Path(os.environ["JAVA_HOME"]) / "bin" if os.environ.get("JAVA_HOME") else None
        java = str(home/"java") if home and (home/"java").exists() else "java"
        compiler = str(home/"javac") if home and (home/"javac").exists() else shutil.which("javac")
        compile_cmd = [compiler,"--release","8"] if compiler else [java,"-m","jdk.compiler/com.sun.tools.javac.Main","-source","8","-target","8"]
        (d/"classes").mkdir()
        subprocess.run([*compile_cmd,"-encoding","UTF-8","-proc:none","-cp",cp,"-d",str(d/"classes"),
                        *map(str,files),str(ROOT/"tests/AudioAbiContract.java")],check=True)
        subprocess.run([java,"-ea","-cp",cp+os.pathsep+str(d/"classes"),"AudioAbiContract",
                        str(deps["client.jar"]),str(d/"patch.pack"),str(d/"joined.srg"),
                        str(deps["Replay.jar"]),release],check=True)

if __name__ == "__main__":
    main()

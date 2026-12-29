"""Build and run actual pure Java validation/archive contracts, no Minecraft stubs."""
import pathlib
import os
import subprocess
import shutil
import sys
import json
import argparse
import hashlib
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
JAVA = ROOT / "src/main/java/cn/gtnh/chronicle/director"

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release-jar", type=pathlib.Path, help="Use existing production mod JAR; compile fixtures only")
    parser.add_argument("runtimes", nargs="*", help="Additional Java executable paths")
    args = parser.parse_args()
    sources = [JAVA / f"{name}.java" for name in ("Json", "JobSpec", "Archive", "Media", "DirectorQueue", "StartupGate", "FrameDriver", "WarmupGate", "SessionFlag")]
    cp = []
    if args.release_jar:
        release = args.release_jar.resolve(strict=True)
        print(f"Testing existing release binary SHA-256: {hashlib.sha256(release.read_bytes()).hexdigest()}", flush=True)
        cp = [str(release)]
        sources = []
    sources += [ROOT / "tests/BridgeContract.java", ROOT / "tests/AudioExportContract.java"]
    with tempfile.TemporaryDirectory(prefix="chronicle-contract-") as tmp:
        d = pathlib.Path(tmp)
        classes = d / "classes"
        fixtures = d / "fixtures"
        classes.mkdir()
        fixtures.mkdir()
        java_home = os.environ.get("JAVA_HOME")
        jdk_bin = pathlib.Path(java_home) / "bin" if java_home else None
        javac = str(jdk_bin / "javac") if jdk_bin and (jdk_bin / "javac").exists() else shutil.which("javac")
        java = str(jdk_bin / "java") if jdk_bin and (jdk_bin / "java").exists() else "java"
        compiler = [javac] if javac else [java, "--module", "jdk.compiler/com.sun.tools.javac.Main"]
        target = ["--release", "8"] if javac else ["-source", "8", "-target", "8"]
        subprocess.run([*compiler, *target, "-encoding", "UTF-8", *(["-cp", os.pathsep.join(cp)] if cp else []), "-d", str(classes), *map(str, sources)], check=True)
        runtimes = [java] + args.runtimes
        for runtime in dict.fromkeys(runtimes):
            runtime_fixture = fixtures / f"runtime-{len(list(fixtures.iterdir()))}"
            runtime_fixture.mkdir()
            subprocess.run([runtime, "-version"], check=True)
            run = [runtime, "-ea", "-cp", os.pathsep.join([*cp, str(classes)]), "cn.gtnh.chronicle.director.BridgeContract"]
            subprocess.run([*run, str(runtime_fixture)], check=True)
            instance = runtime_fixture / "instance"
            # Verify the actual external Python CLI, not merely duplicated schema logic.
            cli = [sys.executable, str(ROOT / "tools/director.py"), "--instance", str(instance)]
            def invoke(*args):
                return json.loads(subprocess.check_output([*cli, *args]))
            ids = invoke("submit", "--replay", "example.mcpr", "--preset", "Travel", "--width", "320", "--height", "180", "--fps", "30")["ids"]
            assert len(ids) == 1
            assert invoke("status", ids[0])["state"] == "queued"
            invoke("arm")
            subprocess.run([*run, "interop", str(instance)], check=True)
            assert invoke("status", ids[0])["state"] == "cancelled"
            assert any(item["id"] == ids[0] and item["state"] == "cancelled" for item in invoke("list"))
            print(f"Python CLI / Java queue interop: OK ({runtime})")


if __name__ == "__main__":
    main()

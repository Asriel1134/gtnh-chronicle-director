#!/usr/bin/env python3
"""Validate a tag and the exact publishable assets; never publish by itself."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
PROJECT = "director"
PREFIX = "GTNH-Chronicle-Director"
VERSION_RE = r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)"


def source_version():
    if PROJECT == "chronicle":
        from build import NAME, VERSION
    else:
        from build_release import NAME
        VERSION = NAME.removeprefix(PREFIX + "-").removesuffix(".jar")
    if not re.fullmatch(VERSION_RE, VERSION) or NAME != f"{PREFIX}-{VERSION}.jar":
        raise ValueError("invalid source version or JAR name")
    return VERSION


def check_tag(tag, version):
    if not re.fullmatch(r"v" + VERSION_RE, tag):
        raise ValueError("release tag must be vMAJOR.MINOR.PATCH")
    if tag != "v" + version:
        raise ValueError(f"tag {tag} does not match source version {version}")


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def checked_zip(path, required):
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        if z.testzip() is not None or len(names) != len(set(names)):
            raise ValueError(f"broken or duplicate ZIP entries: {path.name}")
        for name in names:
            p = PurePosixPath(name)
            if p.is_absolute() or ".." in p.parts or "\\" in name:
                raise ValueError(f"unsafe archive path: {name}")
            if p.suffix.lower() in {".mcpr", ".jsonl", ".mp4", ".key", ".pem"}:
                raise ValueError(f"unexpected local data in archive: {name}")
        absent = set(required) - set(names)
        if absent:
            raise ValueError(f"missing archive members: {sorted(absent)}")
        # Check the upstream Director package manifest as well.
        if PROJECT == "director":
            manifest = "Chronicle-Director/SHA256SUMS.txt"
            rows = z.read(manifest).decode("utf-8").splitlines()
            seen = set()
            for line in rows:
                digest, rel = line.split("  ", 1)
                name = "Chronicle-Director/" + rel
                if name in seen or hashlib.sha256(z.read(name)).hexdigest() != digest:
                    raise ValueError(f"bad internal manifest: {name}")
                seen.add(name)
            if seen != set(names) - {manifest}:
                raise ValueError("internal manifest coverage mismatch")
        return {name: z.read(name) for name in required}


def verify_assets(directory, version):
    jar_name = f"{PREFIX}-{version}.jar"
    if PROJECT == "chronicle":
        names = {jar_name, "Chronicle-Studio.html", f"{PREFIX}-{version}-Source.zip", "checksums.json"}
    else:
        names = {jar_name, "Chronicle-Director-Windows.zip", "Chronicle-Director-Source.zip"}
    actual = {p.name for p in directory.iterdir() if p.name != "SHA256SUMS.txt"}
    if actual != names or any(not (directory / n).is_file() for n in names):
        raise ValueError(f"unexpected asset set: {sorted(actual)}; expected {sorted(names)}")
    jar = directory / jar_name
    if PROJECT == "chronicle":
        from build import verify_jar
        verify_jar(jar)
        embedded = f"{PREFIX}-{version}-Source/dist/{jar_name}"
        source_class = f"{PREFIX}-{version}-Source/src/main/java/dev/chronicle/Chronicle.java"
        content = checked_zip(directory / f"{PREFIX}-{version}-Source.zip", [embedded, source_class])
        if content[embedded] != jar.read_bytes():
            raise ValueError("source bundle JAR differs from published JAR")
        with zipfile.ZipFile(jar) as z:
            if z.read("review.html") != (directory / "Chronicle-Studio.html").read_bytes():
                raise ValueError("standalone viewer differs from JAR")
        checksums = json.loads((directory / "checksums.json").read_text("utf-8"))
        for name in names - {"checksums.json"}:
            p = directory / name
            if checksums[name]["sha256"] != sha256(p) or checksums[name]["size"] != p.stat().st_size:
                raise ValueError(f"packager checksum mismatch: {name}")
    else:
        from build_release import verify
        verify(jar)
        member = "Chronicle-Director/mod/" + jar_name
        files = checked_zip(directory / "Chronicle-Director-Windows.zip",
                            [member, "Chronicle-Director/Director.cmd", "Chronicle-Director/Install-Director.cmd"])
        if files[member] != jar.read_bytes():
            raise ValueError("Windows bundle JAR differs from published JAR")
        checked_zip(directory / "Chronicle-Director-Source.zip",
                    ["Chronicle-Director/src/main/java/cn/gtnh/chronicle/director/DirectorMod.java",
                     "Chronicle-Director/gradle/wrapper/gradle-wrapper.jar"])
    (directory / "SHA256SUMS.txt").write_text(
        "".join(f"{sha256(directory / name)}  {name}\n" for name in sorted(names)), encoding="utf-8")
    print("Validated release assets:", ", ".join(sorted(names)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    tag = sub.add_parser("check-tag")
    tag.add_argument("tag")
    assets = sub.add_parser("verify-assets")
    assets.add_argument("directory", type=Path)
    args = parser.parse_args()
    version = source_version()
    if args.command == "check-tag":
        check_tag(args.tag, version)
        print("Release tag matches source:", args.tag)
    else:
        verify_assets(args.directory, version)


if __name__ == "__main__":
    main()

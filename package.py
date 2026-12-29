#!/usr/bin/env python3
"""Assemble redistributable Director deliverables from a verified release JAR; never package recordings or Gradle caches."""
from __future__ import annotations
import argparse,hashlib,io,zipfile,os,stat
from pathlib import Path
ROOT=Path(__file__).resolve().parent
NAME="GTNH-Chronicle-Director-1.0.3.jar"

def digest(b):return hashlib.sha256(b).hexdigest()
def scoped(files):
    result={}
    for file in files:
        rel=file.relative_to(ROOT).as_posix()
        if not file.is_file() or file.is_symlink() or '__pycache__' in file.parts or file.suffix in ('.class','.pyc','.log'):continue
        if rel in result:raise ValueError('Duplicate path '+rel)
        if file.suffix in ('.jar','.zip','.mcpr','.jsonl','.mp4') and rel!='gradle/wrapper/gradle-wrapper.jar':raise ValueError('Unexpected binary or private data: '+rel)
        result[rel]=file.read_bytes()
    return result
def emit(path,contents):
    if 'SHA256SUMS.txt' in contents:raise ValueError("duplicate manifest")
    contents=dict(contents);contents['SHA256SUMS.txt']=''.join(f'{digest(b)}  {n}\n' for n,b in sorted(contents.items())).encode()
    with zipfile.ZipFile(path,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
        for name,b in sorted(contents.items()):
            i=zipfile.ZipInfo('Chronicle-Director/'+name,date_time=(2026,12,28,0,0,0));i.compress_type=zipfile.ZIP_DEFLATED
            i.external_attr=((0o100755 if name=='gradlew' else 0o100644)<<16);z.writestr(i,b)
    with zipfile.ZipFile(path) as z:assert z.testzip() is None
def main():
    p=argparse.ArgumentParser();p.add_argument('jar',type=Path);p.add_argument('destination',type=Path);a=p.parse_args();a.destination.mkdir(parents=True,exist_ok=True)
    jar=a.jar.read_bytes()
    with zipfile.ZipFile(io.BytesIO(jar)) as z:
        if z.testzip() is not None or 'cn/gtnh/chronicle/director/DirectorMod.class' not in z.namelist():raise ValueError('wrong release JAR')
        for n in z.namelist():
            if n.endswith('.class') and (not n.startswith('cn/gtnh/chronicle/director/') or z.read(n)[:8]!=b'\xca\xfe\xba\xbe\x00\x00\x004'):raise ValueError('unexpected classes or class version')
    top=['README.zh-CN.md','Director.cmd','Install-Director.cmd']; runpaths=[ROOT/n for n in top]
    for sub,pattern in [('docs','*.md'),('tools','*.py'),('examples','*.json')]:runpaths.extend((ROOT/sub).glob(pattern))
    files=scoped(runpaths);run=dict(files);run['mod/'+NAME]=jar
    for n in ['BUILD.md','build_release.py','package.py','build.gradle','settings.gradle','gradle.properties','gradlew','gradlew.bat','repositories.gradle','dependencies.gradle','addon.gradle','.gitignore']:files.update(scoped([ROOT/n]))
    for sub in ['src','tests','gradle','gtnhShared','licenses']:files.update(scoped((ROOT/sub).rglob('*')))
    out=a.destination
    emit(out/'Chronicle-Director-Windows.zip',run);emit(out/'Chronicle-Director-Source.zip',files);(out/NAME).write_bytes(jar)
    for file in [out/'Chronicle-Director-Windows.zip',out/'Chronicle-Director-Source.zip',out/NAME]:print(file.name,file.stat().st_size,digest(file.read_bytes()))
if __name__=='__main__':main()

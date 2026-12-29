"""Verify the release payload and optionally install *only* Director's jar in a chosen local instance."""
from __future__ import annotations
import argparse, hashlib, os
from pathlib import Path
import re, shutil, sys, tempfile, zipfile
from director import DirectorError, child

PIN="00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09"
NAME="GTNH-Chronicle-Director-1.1.0.jar"

def sha(path):
    h=hashlib.sha256()
    with path.open('rb') as f:
        while b:=f.read(1024*1024):h.update(b)
    return h.hexdigest()

def inspect(root, instance):
    root=Path(root).resolve(strict=True);instance=Path(instance).resolve(strict=True)
    if not instance.is_dir():raise DirectorError("选择包含 mods 和 replay_recordings 的游戏实例目录")
    mods=child(instance,"mods",True)
    if not mods.is_dir() or not child(instance,"replay_recordings",True).is_dir():raise DirectorError("所选目录缺少 mods 或 replay_recordings")
    release=root/'mod'/NAME; checks=root/'SHA256SUMS.txt'
    if not release.is_file() or not checks.is_file():raise DirectorError("请在完整安装包中运行，不是源码包")
    lines=checks.read_text(encoding="utf-8").splitlines();matches=[s.split(None,1)[0] for s in lines if re.fullmatch(r"[0-9a-f]{64}  mod/"+re.escape(NAME),s)]
    if len(matches)!=1 or sha(release)!=matches[0]:raise DirectorError("安装包中的 Director JAR 未通过 SHA-256")
    exact=False;dupes=[]
    for parent in (mods,mods/"1.7.10"):
        if not parent.is_dir():continue
        if parent.resolve()!=parent or parent.is_symlink():raise DirectorError("mods 目录不能通过符号链接重定向")
        for m in parent.glob("*.jar"):
            if m.is_symlink():continue
            # Read bounded metadata only; do not load, execute or import any classes.
            try:
                if m.stat().st_size > 512*1024*1024:continue
                with zipfile.ZipFile(m) as z:
                    info=z.getinfo("mcmod.info")
                    if info.file_size>512*1024:continue
                    d=z.read(info).decode("utf-8",errors="replace")
            except (zipfile.BadZipFile,KeyError,OSError):continue
            if re.search(r'"modid"\s*:\s*"replaymod"',d):
                if sha(m)==PIN:exact=True
                else:dupes.append(("unsupported-replay",m.name))
            if re.search(r'"modid"\s*:\s*"chronicle_director"',d):
                if m!=mods/NAME:dupes.append(("duplicate-director",m.name))
    if dupes:raise DirectorError("发现其他版本/重复的 ReplayMod 或 Director；请先在启动器中核对后手动处理。此安装器不删除任何 JAR。")
    if not exact:raise DirectorError("未检测到官方 Strawxg ReplayMod V2.0 指定发行 JAR（仅显示版本号不足以确认）")
    destination=child(mods,NAME)
    if destination.exists() and sha(destination)!=matches[0]:raise DirectorError("目标已有不同内容的同名 JAR，拒绝覆盖")
    return release,destination,matches[0]

def install(root,instance,apply=False):
    release,dest,digest=inspect(root,instance)
    if dest.is_file():return "该版本已安装；无需再复制。"
    if not apply:return "检查通过。已找到正确 ReplayMod；未写入。加 --apply 后才会复制 Director JAR。"
    # Claim using exclusive creation. Never replace an existing or concurrently installed JAR.
    created=False
    try:
        with dest.open('xb') as out:
            created=True
            with release.open('rb') as inp:shutil.copyfileobj(inp,out)
            out.flush();os.fsync(out.fileno())
        if sha(dest)!=digest:raise DirectorError("安装后的文件校验失败")
    except BaseException:
        if created and dest.exists():dest.unlink()
        raise
    return "已安装并核对 Director JAR。请重启客户端并停在主菜单；队列不会由安装器启用。"

def main():
    p=argparse.ArgumentParser(description="仅在你指定的本地实例中安装 Chronicle Director；默认预检，不联网。")
    p.add_argument("--instance",type=Path);p.add_argument("--apply",action="store_true");a=p.parse_args()
    if a.instance is None:
        import tkinter as tk
        from tkinter import filedialog,messagebox
        root=tk.Tk();root.withdraw();s=filedialog.askdirectory(title="选择 GTNH 游戏实例（内含 mods）")
        if not s:print("未选择实例；无更改。");return 0
        a.instance=Path(s)
        result=install(Path(__file__).resolve().parents[1],a.instance,False)
        if result.startswith("该版本"):messagebox.showinfo("Chronicle Director",result);return 0
        if not messagebox.askyesno("安装 Chronicle Director","已核验 ReplayMod。将只复制 Director JAR 到所选实例的 mods，不变更原模组/回放。继续？"):return 0
        a.apply=True
    print(install(Path(__file__).resolve().parents[1],a.instance,a.apply));return 0
if __name__=="__main__":
    try:sys.exit(main())
    except (OSError,ValueError) as e:sys.exit("未安装："+str(e))

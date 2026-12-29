#!/usr/bin/env python3
"""Recoverable local batch receipts: plan -> actual preview -> review -> actual final -> video."""
from __future__ import annotations
import argparse
from contextlib import contextmanager
import hashlib
import html
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import time
import uuid
import director as d
import shots

FIELDS={"schema","mode","instance","playlistSha256","createdMs","shots","integritySha256"}
MAX_RECEIPT=8*1024*1024
MODES=("preview","final")


def safe_path(path):
    path=Path(path).expanduser()
    parent=path.parent.resolve(strict=True)
    target=parent/path.name
    if not parent.is_dir() or target.is_symlink() or target.resolve()!=target:
        d.fail("拒绝不安全的回执或输出路径")
    return target


def read_limited(path,limit):
    with path.open("rb") as f:
        raw=f.read(limit+1)
    if len(raw)>limit:
        d.fail("指定文件过大")
    return raw


@contextmanager
def receipt_lock(path):
    # OS releases on crash. Keep lock inode to avoid simultaneous locks on replacements.
    lock=d.child(path.parent,path.name+".lock")
    with lock.open("a+b") as f:
        if f.tell()==0:
            f.write(b"\0");f.flush()
        f.seek(0)
        if os.name=="nt":
            import msvcrt
            acquire=lambda:msvcrt.locking(f.fileno(),msvcrt.LK_NBLCK,1)
            release=lambda:msvcrt.locking(f.fileno(),msvcrt.LK_UNLCK,1)
        else:
            import fcntl
            acquire=lambda:fcntl.flock(f.fileno(),fcntl.LOCK_EX|fcntl.LOCK_NB)
            release=lambda:fcntl.flock(f.fileno(),fcntl.LOCK_UN)
        try:
            acquire()
        except OSError:
            d.fail("同一回执正被使用，请稍候")
        try:yield
        finally:
            f.seek(0);release()


def normalized_plan(raw,mode,allow_low=False):
    obj=d.decode(raw)
    d.check_keys(obj,{"shots"},{"shots"},"播放列表")
    rows=obj["shots"]
    if not isinstance(rows,list) or not 1<=len(rows)<=shots.MAX_CLIPS:
        d.fail(f"播放列表须包含 1–{shots.MAX_CLIPS} 个镜头（出片工具上限）")
    specs=[];labels=set()
    for i,row in enumerate(rows,1):
        spec=d.validate_spec(row,mode=="preview")
        spec["id"]=str(uuid.uuid4()) # Distinct receipts never reuse preview/final IDs.
        label=spec.setdefault("label",f"镜头 {i:02d}")
        if label in labels:d.fail("镜头标签必须唯一")
        labels.add(label)
        render=spec["render"]
        if mode=="final" and not allow_low and render["width"]<=854 and render["height"]<=480 and render["mbps"]<=3:
            d.fail("正式清单仍使用低清预览规格；请先 promote 或修改正式设置，确需低清正式输出则显式 --allow-low-res-final")
        specs.append(spec)
    return specs


def integrity(data):
    content={k:v for k,v in data.items() if k!="integritySha256"}
    return hashlib.sha256(json.dumps(content,sort_keys=True,ensure_ascii=False,separators=(",",":"),allow_nan=False).encode("utf-8")).hexdigest()


def read_receipt(path,queue):
    data=d.decode(read_limited(path,MAX_RECEIPT))
    d.check_keys(data,FIELDS,FIELDS,"回执")
    if data["integritySha256"]!=integrity(data):d.fail("回执校验和不一致，不可手工修改回执内容")
    digest=data["playlistSha256"]
    if type(data["schema"]) is not int or data["schema"]!=1 or data["mode"] not in MODES or data["instance"]!=str(queue.instance) or not isinstance(digest,str) or len(digest)!=64 or any(c not in "0123456789abcdef" for c in digest):
        d.fail("回执版本、模式、来源或实例不一致")
    d.integer(data["createdMs"],0,4102444800000,"createdMs")
    rows=data["shots"]
    if not isinstance(rows,list) or not 1<=len(rows)<=shots.MAX_CLIPS:d.fail("回执镜头数量无效")
    ids=set();labels=set()
    for row in rows:
        if not isinstance(row,dict) or not {"id","label"}<=row.keys():d.fail("回执缺失镜头 ID 或标签")
        spec=d.validate_spec(row)
        if spec!=row or row["id"] in ids or row["label"] in labels:d.fail("回执含重复或非规范镜头")
        ids.add(row["id"]);labels.add(row["label"])
    return data


def published(queue,spec):
    identifier=spec["id"]
    for _ in range(3):
        occupied=any(queue.path(kind,identifier).exists() for kind in ("pending","running","history","status","cancel"))
        occupied=occupied or queue.output(identifier).exists() or queue.game_dir(identifier).exists()
        if not occupied:return False
        try:original=queue.request(identifier)
        except (FileNotFoundError,d.DirectorError):
            time.sleep(.05);continue
        if original!=spec:d.fail(f"任务 ID 与回执内容不符：{identifier}")
        return True
    d.fail(f"任务 {identifier} 已出现状态/成片但缺少一致请求，拒绝重复提交")


def preflight(queue,specs):
    for spec in specs:
        duration,timelines=queue.archive_info(spec["replay"],"preset" in spec)
        if "preset" in spec:
            if spec["preset"] not in timelines:d.fail(f"录像不存在预设：{spec['preset']}")
            d.validate_timeline(timelines[spec["preset"]],duration,spec["render"]["fps"])
        elif spec["keyframes"][-1]["replayMs"]>duration:d.fail("关键帧超出录像时长")


def start(queue,playlist,receipt,mode,allow_low=False):
    if mode not in MODES:d.fail("必须明确 preview 或 final")
    receipt=safe_path(receipt);source=safe_path(playlist)
    if source==receipt:d.fail("播放列表与回执必须是不同文件")
    raw=read_limited(source,d.MAX_JSON);digest=hashlib.sha256(raw).hexdigest()
    with receipt_lock(receipt):
        if receipt.exists():
            record=read_receipt(receipt,queue)
            if record["mode"]!=mode or record["playlistSha256"]!=digest:
                d.fail("回执绑定另一列表或模式；恢复须使用原始输入，修改请新建回执")
            expected=normalized_plan(raw,mode,allow_low)
            if len(expected)!=len(record["shots"]):d.fail("回执与原始播放列表不一致")
            for a,b in zip(expected,record["shots"]):
                if {k:v for k,v in a.items() if k!="id"}!={k:v for k,v in b.items() if k!="id"}:d.fail("回执与原始播放列表不一致")
        else:
            specs=normalized_plan(raw,mode,allow_low);preflight(queue,specs)
            record={"schema":1,"mode":mode,"instance":str(queue.instance),"playlistSha256":digest,"createdMs":int(time.time()*1000),"shots":specs}
            record["integritySha256"]=integrity(record)
            payload=json.dumps(record,ensure_ascii=False,separators=(",",":"),allow_nan=False).encode("utf-8")
            if len(payload)>MAX_RECEIPT:d.fail("回执过大")
            # Commit immutable IDs BEFORE publishing any pending job.
            d.publish(receipt,payload)
        missing=[s for s in record["shots"] if not published(queue,s)]
        # Mode-specific settings and final UUIDs are already set.
        if missing:queue.submit(missing,preview=False)
        return {"receipt":str(receipt),"mode":mode,"armed":queue.armed(),"newlySubmitted":len(missing),
            "jobs":[{"index":i,"id":s["id"],"label":s["label"]} for i,s in enumerate(record["shots"],1)]}


def checked_success(queue,spec,status):
    mode = spec["render"].get("audio","off")
    path = queue.output(spec["id"],audio_mode=mode)
    expected=path.relative_to(queue.instance).as_posix()
    proof=status.get("video")
    if status.get("output")!=expected or not isinstance(proof,dict):d.fail("完成状态缺少 Java 视频验收证明")
    render=spec["render"]
    if (not path.is_file() or path.stat().st_size<256 or type(proof.get("bytes")) is not int or proof["bytes"]!=path.stat().st_size
            or any(type(proof.get(k)) is not int or proof[k]!=render[k] for k in ("width","height","fps"))
            or type(proof.get("frames")) is not int or proof["frames"]<1
            or not shots.finite(proof.get("durationSeconds")) or not 0<proof["durationSeconds"]<=601):
        d.fail("已完成视频的路径、大小或验收参数与回执不符")
    if "keyframes" in spec:
        duration=spec["keyframes"][-1]["t"];fps=render["fps"]
        if abs(proof["durationSeconds"]-duration/1000)>1.55/fps or abs(proof["frames"]-(duration*fps//1000))>1:d.fail("成片时长或帧数与镜头不符")
    if mode == "game":
        d.checked_audio(queue,spec,status)
    return path


def status_rows(queue,record):
    rows=[]
    for i,spec in enumerate(record["shots"],1):
        base={"index":i,"id":spec["id"],"label":spec["label"]}
        try:
            if not published(queue,spec):
                rows.append({**base,"state":"not_submitted","message":"回执已保存，尚未提交；重跑原 start 命令恢复"});continue
            state=queue.status(spec["id"])
            if state["state"]=="succeeded":checked_success(queue,spec,state)
            rows.append({**state,**base})
        except (OSError,d.DirectorError) as e:rows.append({**base,"state":"unverified","message":str(e)})
    return rows


def status(queue,receipt):
    record=read_receipt(safe_path(receipt),queue)
    return {"mode":record["mode"],"armed":queue.armed(),"client":queue.heartbeat(),"jobs":status_rows(queue,record)}


def wait(queue,receipt,timeout=0,interval=1.5,callback=None):
    if not math.isfinite(timeout) or timeout<0:d.fail("等待时限须为非负有限秒数")
    deadline=time.monotonic()+timeout if timeout else None;previous=None
    while True:
        state=status(queue,receipt);rows=state["jobs"]
        signature=[(r["id"],r["state"],r.get("updatedMs")) for r in rows]
        if callback and signature!=previous:callback(state)
        if any(r["state"] in ("not_submitted","unverified") for r in rows):return state,2
        if all(r["state"] in d.TERMINAL for r in rows):return state,0 if all(r["state"]=="succeeded" for r in rows) else 3
        if deadline is not None and time.monotonic()>=deadline:d.fail("等待超时；未取消任务")
        previous=signature;time.sleep(interval)


def verified_inputs(queue,record,labels,all_required):
    rows=status_rows(queue,record);states={r["id"]:r for r in rows}
    lookup={s["label"]:s for s in record["shots"]}
    if labels:
        if len(set(labels))!=len(labels) or any(label not in lookup for label in labels):d.fail("镜头标签不存在或重复")
        chosen=[lookup[label] for label in labels]
    else:chosen=record["shots"]
    scope=record["shots"] if all_required else chosen
    bad=[f'{s["label"]} ({states[s["id"]]["state"]})' for s in scope if states[s["id"]]["state"]!="succeeded"]
    if bad:d.fail("镜头未通过 Java 完成验收："+"、".join(bad))
    return chosen,[checked_success(queue,s,states[s["id"]]) for s in chosen]


def media_paths(queue,ffmpeg=None,ffprobe=None):
    if ffmpeg is None:
        local=queue.instance/"ffmpeg"/"ffmpeg-9.1-essentials_build"/"bin"/"ffmpeg.exe"
        ffmpeg=str(local) if local.is_file() else "ffmpeg"
    ffmpeg=shots.executable(ffmpeg)
    if ffprobe is None:
        sibling=Path(ffmpeg).with_name("ffprobe.exe" if os.name=="nt" else "ffprobe")
        ffprobe=str(sibling) if sibling.is_file() else "ffprobe"
    return ffmpeg,shots.executable(ffprobe)


def sheet(queue,receipt,output,*,labels=None,frames=3,ffmpeg=None,ffprobe=None):
    record=read_receipt(safe_path(receipt),queue)
    if record["mode"]!="preview":d.fail("抽帧检视仅接受预览回执")
    chosen,paths=verified_inputs(queue,record,labels,False)
    ffmpeg,ffprobe=media_paths(queue,ffmpeg,ffprobe)
    verify_media(queue,chosen,paths,ffprobe)
    root, names = clip_names(queue,paths)
    index=shots.contact_sheet(ffmpeg,ffprobe,root,names,safe_path(output),per_clip=frames)
    page=index.read_text(encoding="utf-8")
    for i,(spec,name) in enumerate(zip(chosen,names),1):
        title=f"{i:02d} · {spec['label']}"
        page=page.replace("<h2>"+html.escape(name)+"</h2>","<h2>"+html.escape(title)+"</h2><p>任务 "+spec["id"]+"</p>",1)
    index.write_text(page,encoding="utf-8")
    return {"page":str(index),"labels":[s["label"] for s in chosen]}


def check_review(review,chosen):
    if review is None:return
    value=shots.read_small_json(review);entries=value.get("shots") if isinstance(value,dict) else None
    if not isinstance(entries,list):d.fail("证据报告缺少镜头记录")
    lookup={}
    for e in entries:
        if not isinstance(e,dict) or not isinstance(e.get("label"),str) or e["label"] in lookup:d.fail("证据报告标签缺失或重复")
        lookup[e["label"]]=e
    for spec in chosen:
        e=lookup.get(spec["label"])
        if not e or e.get("replay")!=spec["replay"] or "keyframes" not in spec:d.fail("证据报告与正式录像或轨迹不一致")
        f=spec["keyframes"]
        if e.get("windowMs")!=[f[0]["replayMs"],f[-1]["replayMs"]]:d.fail("证据报告时间窗与正式镜头不一致")


def clip_names(queue,paths):
    root=d.child(d.child(queue.instance,"replay_videos",True),"chronicle",True)
    return root,[p.relative_to(root).as_posix() for p in paths]


def verify_media(queue,chosen,paths,ffprobe):
    for spec,path in zip(chosen,paths):
        state=queue.status(spec["id"])
        if state["state"]!="succeeded":d.fail("实际终态不再是成功")
        checked_success(queue,spec,state)
        proof=state["video"]
        meta=shots.video_probe(ffprobe,path)
        shots.check_game_track(meta,spec["render"].get("audio","off"))
        if (meta["width"]!=proof["width"] or meta["height"]!=proof["height"] or meta["codec_name"]!="h264"
                or abs(meta["duration"]-proof["durationSeconds"])>0.01 or str(meta["nb_frames"])!=str(proof["frames"])):
            d.fail(f"当前视频与 Java 验收证明不一致：{spec['label']}")


def assemble(queue,receipt,output,*,labels=None,width=1920,height=1080,fps=30,transition="cut",fade_seconds=.3,
             captions=None,review=None,srt_out=None,ffmpeg=None,ffprobe=None):
    record=read_receipt(safe_path(receipt),queue)
    if record["mode"]!="final":d.fail("拒绝使用预览回执制作正式成片；请明确提交正式渲染")
    chosen,paths=verified_inputs(queue,record,labels,True)
    check_review(review,chosen);ffmpeg,ffprobe=media_paths(queue,ffmpeg,ffprobe)
    verify_media(queue,chosen,paths,ffprobe)
    output=safe_path(output)
    root,names=clip_names(queue,paths)
    info=shots.assemble(ffmpeg,ffprobe,root,names,output,width=width,height=height,fps=fps,
        transition=transition,fade_seconds=fade_seconds,subtitles=captions,review=review,verified_wav=True,
        labels=[s["label"] for s in chosen] if review else None,srt_out=safe_path(srt_out) if srt_out else None)
    return {**info,"output":str(output),"labels":[s["label"] for s in chosen]}


def parser():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--instance",type=Path,default=Path(os.environ.get("CHRONICLE_INSTANCE",".")))
    sub=p.add_subparsers(dest="command",required=True)
    a=sub.add_parser("start");a.add_argument("playlist",type=Path);a.add_argument("receipt",type=Path)
    mode=a.add_mutually_exclusive_group(required=True)
    mode.add_argument("--preview",dest="mode",action="store_const",const="preview")
    mode.add_argument("--final",dest="mode",action="store_const",const="final")
    a.add_argument("--allow-low-res-final",action="store_true")
    for name in ("status","wait","sheet","assemble"):
        a=sub.add_parser(name);a.add_argument("receipt",type=Path)
        if name=="wait":a.add_argument("--timeout",type=float,default=0)
        if name in ("sheet","assemble"):
            a.add_argument("output",type=Path);a.add_argument("--label",action="append",help="按顺序显式挑选镜头")
            a.add_argument("--ffmpeg");a.add_argument("--ffprobe")
        if name=="sheet":a.add_argument("--frames",type=int,choices=range(1,6),default=3)
        if name=="assemble":
            a.add_argument("--width",type=int,default=1920);a.add_argument("--height",type=int,default=1080)
            a.add_argument("--fps",type=int,choices=d.FPS,default=30);a.add_argument("--transition",choices=("cut","fade"),default="cut")
            a.add_argument("--fade-seconds",type=float,default=.3)
            subtitle=a.add_mutually_exclusive_group()
            subtitle.add_argument("--captions","--subtitles",dest="captions",type=Path);subtitle.add_argument("--review",type=Path)
            a.add_argument("--srt-out",type=Path)
    return p


def main(argv=None):
    a=parser().parse_args(argv)
    try:
        queue=d.Queue(a.instance);code=0
        if a.command=="start":result=start(queue,a.playlist,a.receipt,a.mode,a.allow_low_res_final)
        elif a.command=="status":result=status(queue,a.receipt)
        elif a.command=="wait":result,code=wait(queue,a.receipt,a.timeout,callback=lambda state:d.out(state,sys.stderr))
        elif a.command=="sheet":result=sheet(queue,a.receipt,a.output,labels=a.label,frames=a.frames,ffmpeg=a.ffmpeg,ffprobe=a.ffprobe)
        else:result=assemble(queue,a.receipt,a.output,labels=a.label,width=a.width,height=a.height,fps=a.fps,
            transition=a.transition,fade_seconds=a.fade_seconds,captions=a.captions,review=a.review,srt_out=a.srt_out,ffmpeg=a.ffmpeg,ffprobe=a.ffprobe)
        d.out(result);return code
    except (OSError,ValueError,RuntimeError,subprocess.SubprocessError) as e:
        print(f"错误：{e}",file=sys.stderr);return 2
    except KeyboardInterrupt:
        print("停止等待，不取消游戏队列。",file=sys.stderr);return 130

if __name__=="__main__":
    if hasattr(sys.stdout,"reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8",errors="backslashreplace")
        sys.stderr.reconfigure(encoding="utf-8",errors="backslashreplace")
    sys.exit(main())

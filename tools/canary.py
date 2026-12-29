#!/usr/bin/env python3
"""Operator-initiated, offline one-shot real-client acceptance check.

Requires an already-installed, running, compatible Minecraft client on its main menu.
Never starts Minecraft, opens a live world, connects to a server, or changes a replay.
"""
from __future__ import annotations

import argparse
from array import array
import hashlib
import json
import math
from pathlib import Path
import sys
import subprocess
import zipfile

from director import Queue, TERMINAL, checked_audio, validate_timeline, DirectorError
from shots import PlanningError, executable, run_media, check_game_track, video_probe, write_new_json


def digest(path):
    before = path.stat()
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(4*1024*1024), b""):
            h.update(block)
    after = path.stat()
    if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
        raise PlanningError("录像在校验期间改变，拒绝继续")
    return h.hexdigest()


def preset_length(queue, replay, preset):
    duration, timelines = queue.archive_info(replay, with_presets=True)
    if preset not in timelines:
        raise PlanningError("请选择已保存的短镜头预设")
    timeline = timelines[preset]
    validate_timeline(timeline,duration,24)
    end = timeline[0]["keyframes"][-1]["time"]
    if not 1000 <= end <= 15000:
        raise PlanningError("验收预设须为 1—15 秒；不会意外提交长镜头")
    return end


def extract_true_frames(ffmpeg, path, frames, output):
    if type(frames) is not int or not 3 <= frames <= 400:
        raise PlanningError("预览帧数异常，拒绝验收")
    indices = (0, frames//2, frames-1)
    # Select exactly known decoded frame indices; no interpolation/near-time approximation.
    f = "+".join(f"eq(n\\,{n})" for n in indices)
    output.mkdir(parents=True,exist_ok=False)
    pattern = output/"frame-%02d.png"
    run_media([ffmpeg,"-hide_banner","-nostdin","-n","-loglevel","error",
               "-protocol_whitelist","file","-f","mov","-enable_drefs","0","-use_absolute_path","0",
               "-i",str(path),"-map","0:v:0","-sn","-dn","-an",
               "-vf","select="+f+",scale=640:360:force_original_aspect_ratio=decrease,pad=640:360:(ow-iw)/2:(oh-ih)/2",
               "-fps_mode","passthrough","-frames:v","3","-threads","1",str(pattern)],120)
    files = [output/f"frame-{n:02d}.png" for n in (1,2,3)]
    if any(not p.is_file() or p.stat().st_size < 64 for p in files):
        raise PlanningError("未能解码真实首、中、末帧")
    cards = "".join(f'<figure><img src="{p.name}" alt="{label}"><figcaption>{label} · #{i}</figcaption></figure>'
                    for p,label,i in zip(files,("首帧","中帧","末帧"),indices))
    (output/"index.html").write_text('<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Chronicle 验收</title><style>body{font:16px system-ui,sans-serif;margin:2rem;background:white;color:#151515}main{display:grid;grid-template-columns:repeat(auto-fit,minmax(240px,1fr));gap:1rem}figure{margin:0}img{width:100%;display:block}figcaption,p{color:#555}</style><h1>Chronicle 真实回放验收</h1><p>以下是实际 ReplayMod 渲染 MP4 的解码帧，不是合成示意。技术检查不证明取景/场景完全符合要求，请观看完整短片。</p><main>'+cards+'</main>',encoding="utf-8")
    return [{"frame": i, "image":p.name} for i,p in zip(indices,files)]


def require_heartbeat(queue):
    status=queue.heartbeat()
    if status.get("stale") or status.get("compatible") is not True or status.get("state")!="paused":
        raise PlanningError("未收到兼容且暂停状态的游戏客户端新鲜心跳；请启动正确客户端，关闭当前回放/退出世界并等待主菜单")


def decoded_audio(ffmpeg, path, duration, proof, *, expect_audible=False):
    # Only the isolated 1–15s canary is decoded to memory.
    proc = subprocess.run([ffmpeg,"-hide_banner","-nostdin","-v","error","-protocol_whitelist","file",
        "-f","mov","-enable_drefs","0","-use_absolute_path","0","-i",str(path),"-map","0:a:0",
        "-t","16","-vn","-sn","-dn","-ac","2","-ar","48000","-f","s16le","pipe:1"],
        stdin=subprocess.DEVNULL,capture_output=True,timeout=90,check=False)
    n=len(proc.stdout)
    if proc.returncode or n%4 or abs(n//4-round(duration*48000))>1024:
        raise PlanningError("实际 AAC 解码失败或采样时长与画面不符")
    samples=array("h");samples.frombytes(proc.stdout)
    if sys.byteorder!="little":samples.byteswap()
    peak=max((abs(s) for s in samples), default=0)
    if proof.get("silent") and peak!=0:
        raise PlanningError("WAV 被标为静默，但实际 AAC 解码有信号")
    if expect_audible and (proof.get("silent") or peak<16):
        raise PlanningError("本段没有可核验的有效声级；请选择有清晰动作声的片段，确认游戏音量后重试")
    return {"decodedFrames":n//4,"peakPcm16":peak,"silent":proof.get("silent"),"expectAudible":expect_audible}


def canary(queue, replay, preset, output, ffmpeg, ffprobe, timeout, *, arm=False, audio="off", expect_audible=False):
    if audio not in ("off","game") or (expect_audible and audio!="game"):
        raise PlanningError("--expect-audible 仅用于 --audio game")
    if not arm:
        raise PlanningError("请先退到游戏主菜单并显式添加 --arm，才会提交短片与启用队列")
    if queue.armed():
        raise PlanningError("验收要求队列先暂停，避免与普通批处理混合")
    require_heartbeat(queue)
    if any(s["state"] not in TERMINAL for s in queue.listing()):
        raise PlanningError("验收要求队列无在途任务；请先处理/取消其它任务")
    output = Path(output)
    if output.exists() or output.is_symlink():
        raise PlanningError("验收输出目录须为新的路径")
    end = preset_length(queue,replay,preset)
    original = queue.replay(replay)
    before = digest(original)
    job = None
    armed = False
    done = False
    try:
        if queue.armed() or any(s["state"] not in TERMINAL for s in queue.listing()):
            raise PlanningError("录像校验期间队列状态变化，验收未启动")
        require_heartbeat(queue)
        job = queue.submit([{"schema":1,"replay":replay,"preset":preset,"label":"Director-canary",
                             "render":{"width":640,"height":360,"fps":24,"mbps":3,**({"audio":"game"} if audio=="game" else {})}}],preview=True)[0]
        print(f"验收任务 ID: {job}",flush=True)
        # This explicit operator action authorizes one isolated render, not unrelated jobs.
        if queue.armed() or any(s["state"] not in TERMINAL and s.get("id")!=job for s in queue.listing()):
            raise PlanningError("发现其它任务，验收未启动")
        require_heartbeat(queue)
        queue.arm()
        armed = True
        status = queue.wait(job,timeout,callback=lambda s:print(s["state"]+": "+s.get("message",""),flush=True))
        done = status["state"] in TERMINAL
        queue.pause()
        armed = False
        if not done or status["state"] != "succeeded":
            raise PlanningError("客户端未报告成功；查看任务状态与游戏本地日志")
        path = queue.output(job, audio_mode=audio)
        video = video_probe(ffprobe,path)
        check_game_track(video,audio)
        sound = {"mode":audio}
        if audio == "game":
            info = checked_audio(queue,queue.request(job),status)
            sound.update(decoded_audio(ffmpeg,path,video["duration"],info["audio"],expect_audible=expect_audible))
            sound["wav"] = info["wav"]
        actual_frames = int(video.get("nb_frames") or "0")
        expected = end*24/1000
        if (video["codec_name"]!="h264" or video["width"]!=640 or video["height"]!=360 or
                abs(video["duration"]-end/1000)>max(.25,2/24) or abs(actual_frames-expected)>2):
            raise PlanningError("实际短片尺寸/时长/帧数校验未通过")
        after = digest(original)
        if before != after:
            raise PlanningError("原录像 SHA-256 与渲染前不同，请停止使用并调查")
        frames = extract_true_frames(ffmpeg,path,actual_frames,output)
        # Local report; no visual content is uploaded.
        report = {"jobId":job,"state":"technical_check_passed_review_visuals",
                  "expectedDurationMs":end,"replayUnchanged":True,"replaySha256":after,
                  "video":video,"frames":frames,"output":str(path),"sound":sound,
                  "note":"实际客户端成功状态、原录像未改变、MP4技术信息及首中末帧通过；画面、动作及所选游戏声音是否符合场景须人工复核。"}
        write_new_json(output/"report.json",report)
        return report
    finally:
        # Only the canary's own marker is cancelled. No unrelated jobs are touched.
        if job and not done:
            try:
                if queue.status(job)["state"] not in TERMINAL:
                    queue.cancel(job)
            except (OSError, ValueError) as e:
                print(f"请手动核对该验收任务并取消: {job} ({type(e).__name__})",file=sys.stderr)
        if armed:
            queue.pause()


def binary(instance, override, name):
    if override:
        return executable(override)
    portable=instance/"ffmpeg"/"ffmpeg-9.1-essentials_build"/"bin"/(name+".exe")
    if portable.is_file():
        return str(portable.resolve())
    return executable(name)


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--instance",required=True,type=Path)
    p.add_argument("--replay",required=True)
    p.add_argument("--preset",required=True)
    p.add_argument("--report",type=Path,required=True,help="新的本地报告目录")
    p.add_argument("--timeout",type=float,default=300)
    p.add_argument("--ffmpeg")
    p.add_argument("--ffprobe")
    p.add_argument("--audio",choices=("off","game"),default="off",help="game=验收真实音轨和独立 WAV")
    p.add_argument("--expect-audible",action="store_true",help="仅用于已知有动作声的片段；静音则不通过")
    p.add_argument("--arm",action="store_true",help="已确认游戏主菜单，授权启动这一个验收任务")
    a=p.parse_args(argv)
    try:
        if not math.isfinite(a.timeout) or not 5<=a.timeout<=1800:
            raise PlanningError("超时范围为5—1800秒")
        if not a.arm:
            raise PlanningError("请确认游戏在主菜单，并添加 --arm")
        q=Queue(a.instance)
        print(json.dumps(canary(q,a.replay,a.preset,a.report,
                    binary(q.instance,a.ffmpeg,"ffmpeg"),binary(q.instance,a.ffprobe,"ffprobe"),
                    a.timeout,arm=a.arm,audio=a.audio,expect_audible=a.expect_audible),ensure_ascii=False))
        return 0
    except KeyboardInterrupt:
        print("已请求取消此验收任务；请确认客户端状态。",file=sys.stderr)
        return 130
    except (OSError,ValueError,RuntimeError,zipfile.BadZipFile,subprocess.SubprocessError) as e:
        print(f"验收未通过: {e}",file=sys.stderr)
        return 2

if __name__=="__main__":
    raise SystemExit(main())

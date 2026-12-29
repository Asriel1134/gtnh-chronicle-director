#!/usr/bin/env python3
"""Local evidence-based shot planning and preview assembly (Python 3.10+ stdlib).

This is not a Minecraft renderer. Camera candidates require ReplayMod previews.
No network, no shell, no modification of existing replays, and no media upload.
"""
from __future__ import annotations

import argparse
import html
import json
import math
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from bisect import bisect_left, bisect_right
from collections import Counter
from pathlib import Path
from director import DirectorError, UUID_PATTERN, replay_name, validate_spec

MAX_EVENTS = 300_000
MAX_ROW = 512 * 1024
MAX_ARCHIVES = 2000
MAX_INT = 2_147_483_647
MAX_CLIPS = 24
# More meaningful observations first. These are editorial cues, not causal claims.
PRIORITY = {
    "bookmark": 100,
    "multiblock_structure_observed": 90,
    "quest_completion_observed": 84,
    "quest_reward_claim_state_observed": 80,
    "notable_item_observed": 76,
    "ore_discovery_observed": 76,
    "range_mining_observed": 72,
    "block_placement_observed": 70,
    "block_removal_observed": 66,
    "multiblock_operation_observed": 80,
    "multiblock_configuration_observed": 64,
    "crafting_transaction_observed": 64,
    "machine_work_state_observed": 62,
    "machine_progress_observed": 60,
    "machine_slot_delta_observed": 54,
    "container_slot_delta_observed": 44,
    "route_sample": 36,
    "biome_observed": 28,
    "location_visit_observed": 24,
}
BREAK_TYPES = {
    "session_start", "session_end", "replay_status",
    "movement_discontinuity_observed", "player_death_observed", "player_respawn_observed",
}
PREF = {"width": 640, "height": 360, "fps": 24, "mbps": 3}


class PlanningError(ValueError):
    pass


def finite(value):
    return (type(value) is int and -10**100 < value < 10**100) or (type(value) is float and math.isfinite(value))


def integer(value, low, high):
    return type(value) is int and low <= value <= high


def obj(value):
    return value if isinstance(value, dict) else {}


def strict_load(raw):
    def no_duplicate_pairs(pairs):
        out = {}
        for k, v in pairs:
            if k in out:
                raise ValueError("duplicate JSON key")
            out[k] = v
        return out

    return json.loads(raw, object_pairs_hook=no_duplicate_pairs,
                      parse_constant=lambda x: (_ for _ in ()).throw(ValueError("non-finite JSON")))


def safe_name(name, suffix):
    # Must be one portable basename: no ADS, Windows reserved characters, URL or symlink.
    if suffix==".mcpr":
        try:
            replay_name(name)
            return True
        except (DirectorError,TypeError):
            return False
    return (isinstance(name, str) and len(name) <= 200 and name.lower().endswith(suffix)
            and name not in (".", "..") and not name.startswith(".")
            and not re.search(r'[\\/:<>|"*?\x00-\x1f\x7f]', name)
            and name.rstrip(". ") == name
            and name.split(".")[0].upper() not in {
                "CON", "PRN", "AUX", "NUL", *(f"COM{i}" for i in range(1, 10)),
                *(f"LPT{i}" for i in range(1, 10))
            })


def safe_child(root: Path, name, suffix):
    if not safe_name(name, suffix):
        raise PlanningError(f"非法本地文件名: {name!r}")
    root = root.resolve(strict=True)
    path = root / name
    if path.is_symlink() or not path.is_file() or path.resolve() != path or path.resolve().parent != root:
        raise PlanningError(f"不是指定目录中的普通文件: {name}")
    return path


def archive_meta(path):
    """Read only small metadata entry, never unpack a replay."""
    with zipfile.ZipFile(path, "r") as z:
        entries = [i for i in z.infolist() if i.filename.lower() == "metadata.json"]
        # ReplayMod must actually have a packet stream (metadata-only ZIPs are not usable).
        if len(entries) != 1 or entries[0].file_size > 1024 * 1024:
            raise PlanningError("缺少唯一有效的 metadata.json")
        if not any(i.filename == "recording.tmcpr" and i.file_size > 0 for i in z.infolist()):
            raise PlanningError("缺少 recording.tmcpr")
        with z.open(entries[0]) as f:
            payload = f.read(1024 * 1024 + 1)
        meta = strict_load(payload)
    if not isinstance(meta, dict) or not integer(meta.get("date"), 1, 2**63-1) or not integer(meta.get("duration"), 1, MAX_INT):
        raise PlanningError("录像日期或长度无效")
    return {"replay": path.name, "epoch": meta["date"], "duration": meta["duration"]}


def scan_archives(root: Path):
    if not root.is_dir():
        raise PlanningError("replay_recordings 路径不存在")
    out, rejected = {}, []
    # Never descend into raw/recording, cache, or trash.
    for p in sorted(root.iterdir(), key=lambda x: x.name):
        if not safe_name(p.name, ".mcpr"):
            continue
        # Ignore active/recovery shadow paths when present. Adapter must independently validate.
        if any((root / (p.name + ext)).exists() for ext in (".raw", ".tmp", ".recording")):
            rejected.append(p.name)
            continue
        try:
            safe_child(root, p.name, ".mcpr")
            out[p.name] = archive_meta(p)
        except (OSError, KeyError, RuntimeError, ValueError, zipfile.BadZipFile, NotImplementedError):
            rejected.append(p.name)
        if len(out) + len(rejected) > MAX_ARCHIVES:
            raise PlanningError("录像文件过多，请使用指定的小目录")
    return out, rejected


def read_events(path: Path):
    events, skipped, seen = [], 0, set()
    if not path.is_file() or path.is_symlink():
        raise PlanningError("events.jsonl 必须是普通本地文件")
    if path.stat().st_size > 256*1024*1024:
        raise PlanningError("事件日志超过256 MiB，请按会话/连续区段裁取本地副本")
    with path.open("rb") as f:
        while True:
            line = f.readline(MAX_ROW + 1)
            if not line:
                break
            if len(line) > MAX_ROW:
                raise PlanningError("事件行超出大小上限")
            try:
                e = strict_load(line)
                if not (isinstance(e, dict) and e.get("v") == 2 and
                        isinstance(e.get("session"), str) and 0 < len(e["session"]) <= 256 and
                        integer(e.get("seq"), 0, 2**63-1) and isinstance(e.get("type"), str)):
                    raise ValueError("unsupported event")
                key = e["session"], e["seq"]
                if key in seen:
                    # Do not silently accept distinct records with identical identities.
                    raise PlanningError("重复的 (session, seq)，请清理源数据副本")
                seen.add(key)
                events.append(e)
                if len(events) > MAX_EVENTS:
                    raise PlanningError("事件超过 300000 条，请分会话规划")
            except (json.JSONDecodeError, UnicodeDecodeError):
                # Chronicle may have a partial final line after interrupted writes.
                skipped += 1
            except PlanningError:
                raise
            except (ValueError, TypeError):
                skipped += 1
    return sorted(events, key=lambda e: (e["session"], e["seq"])), skipped


def pose(e):
    p = obj(e.get("position"))
    if not integer(p.get("dim"), -MAX_INT, MAX_INT):
        return None
    xyz = [p.get(k) for k in ("x", "y", "z")]
    if not all(finite(x) and abs(x) <= 29_999_980 for x in xyz):
        return None
    if not -256 <= xyz[1] <= 4075:
        return None
    return p["dim"], tuple(float(x) for x in xyz)


def event_anchor(e, archives):
    r = obj(e.get("replay"))
    name, ms, epoch = r.get("replay_file"), r.get("replay_ms"), r.get("recording_start_epoch_ms")
    if (r.get("recording") is not True or r.get("method") != "replaymod_last_packet" or
            not isinstance(name, str) or name not in archives or
            not integer(ms, 0, archives[name]["duration"]) or type(epoch) is not int or
            archive_date(archives[name]) != epoch):
        return None
    return name, ms


def archive_date(entry):
    return entry["epoch"]


def manual_anchors(path, archives):
    if path is None:
        return {}
    if path.stat().st_size > 512 * 1024:
        raise PlanningError("校准文件过大")
    raw = strict_load(path.read_bytes())
    if not isinstance(raw, list) or len(raw) > 1000:
        raise PlanningError("校准文件必须是列表")
    out = {}
    for r in raw:
        if not isinstance(r, dict) or set(r) != {"session", "seq", "replay", "replayMs", "startMs", "endMs", "verified"}:
            raise PlanningError("校准必须包含完整字段")
        a = archives.get(r["replay"]) if isinstance(r["replay"], str) else None
        if (not a or not isinstance(r["session"], str) or not integer(r["seq"], 0, 2**63-1) or
            r["verified"] is not True or not integer(r["startMs"], 0, a["duration"]) or
            not integer(r["endMs"], 0, a["duration"]) or
            not integer(r["replayMs"], r["startMs"], r["endMs"]) or
            r["endMs"] - r["startMs"] > 60_000 or r["endMs"] - r["startMs"] < 250):
            raise PlanningError("校准须确认同维度、时间与空间连续的 0.25—60 秒实看窗口")
        key = (r["session"], r["seq"])
        if key in out:
            raise PlanningError("校准存在重复事件")
        out[key] = r
    return out


def continuous_segments(events, archives):
    """Conservative runs of linked observations; never bridge a discontinuity."""
    runs, run = [], []
    for e in events:
        p, anchor = pose(e), event_anchor(e, archives)
        if p is None or anchor is None or e["type"] in BREAK_TYPES:
            if run:
                runs.append(run)
                run = []
            continue
        if run:
            prev, prevp, preva = run[-1]
            dt = anchor[1] - preva[1]
            dist = math.dist(p[1], prevp[1])
            if (e["session"] != prev["session"] or p[0] != prevp[0] or anchor[0] != preva[0]
                    or obj(e.get("data")).get("new_segment") is True
                    or obj(e.get("data")).get("gap") == "discontinuity_or_fast_travel"
                    or (type(e.get("session_ms")) is int and type(prev.get("session_ms")) is int and e["session_ms"] < prev["session_ms"])
                    or dt < 0 or dt > 12_000 or dist > 24 or dist > 6 + 0.025 * dt):
                runs.append(run)
                run = []
        run.append((e, p, anchor))
    if run:
        runs.append(run)
    return runs


def block_target(e, p):
    """Only observed exact block position; never candidate_block_* aliases."""
    d = obj(e.get("data"))
    if (e["type"] != "location_visit_observed" and type(d.get("block_dim")) is int and
            d["block_dim"] == p[0] and all(integer(d.get(f"block_{k}"), -30_000_100, 30_000_100) for k in "xyz")):
        t = tuple(d[f"block_{k}"] + 0.5 for k in "xyz")
        if math.dist(t, p[1]) <= 8:
            return t, "observed_block"
    return (p[1][0], p[1][1]+1.25, p[1][2]), "observer_upper_body"


def look_at(camera, target, old_yaw=None):
    dx, dy, dz = [t-c for c, t in zip(camera, target)]
    horiz = math.hypot(dx, dz)
    if horiz < 1e-8:
        if abs(dy) < 1e-8:
            raise PlanningError("摄像机与目标重合")
        yaw = 0.0 if old_yaw is None else old_yaw
    else:
        yaw = math.degrees(math.atan2(-dx, dz))
    if old_yaw is not None:
        # ReplayMod can interpolate rotations; choose the nearest equivalent angle.
        yaw = old_yaw + ((yaw - old_yaw + 180) % 360 - 180)
    pitch = -math.degrees(math.atan2(dy, horiz))
    return [round(yaw, 5), round(pitch, 5), 0.0]


def candidate_keyframes(event, p, start, end, variant, style="auto", speed=1):
    target, target_source = block_target(event, p)
    # Prefer facing the observed target from the observer's side. For a player
    # target with no relative vector, use their recorded yaw (or fixed north).
    vec = (p[1][0] - target[0], p[1][2] - target[2])
    if math.hypot(*vec) > 0.25:
        angle = math.atan2(vec[1], vec[0])
    else:
        recorded_yaw = obj(event.get("position")).get("yaw")
        angle = math.radians(float(recorded_yaw) if finite(recorded_yaw) else 0) - math.pi/2
    # Three alternatives: gentle lateral travel, closer static angle, elevated view.
    options = ((5.0, 2.3, -0.20, 0.20), (3.5, 1.3, 0.35, 0.35), (7.0, 4.0, -0.4, -0.1))
    if style=="orbit":
        options=((5.5,2.3,-.35,.35),(6.5,2.8,-.5,.5),(7.5,3.4,-.65,.65))
    elif style=="overhead":
        options=((3.5,7.5,-.15,.15),(5.0,10.0,-.2,.2),(6.5,12.0,-.35,.35))
    elif style=="timelapse":
        options=((8,5,0,0),(7,3.5,-.15,.15),(8,7,-.2,.2))
    radius, height, a, b = options[variant]
    frames = []
    old_yaw = None
    for frac in (0.0, 0.5, 1.0):
        theta = angle + a + (b-a)*frac
        cam = [target[0] + radius*math.cos(theta), target[1] + height, target[2] + radius*math.sin(theta)]
        cam = [round(x, 5) for x in cam]
        rotation = look_at(cam, target, old_yaw)
        old_yaw = rotation[0]
        dt = round((end-start)*frac)
        frames.append({"t": round(dt/speed), "replayMs": start+dt, "position": cam, "rotation": rotation})
    return frames, target_source, list(target)



def follow_frames(samples, variant):
    """Candidate trailing camera at *actual* recorded observer poses.

    Never interpolate across unlinked or sparse samples. Geometry is suggestive only;
    world collision, occlusion and actual frame review remain necessary.
    """
    if len(samples)<3:
        raise PlanningError("跟拍至少需要三个不同时间的实录位置样本")
    if any(b[0]-a[0]>2500 for a,b in zip(samples,samples[1:])):
        raise PlanningError("跟拍采样间隔超过2.5秒，不补造缺失路线")
    if math.dist(samples[0][1],samples[-1][1])<2 and sum(math.dist(a[1],b[1]) for a,b in zip(samples,samples[1:]))<3:
        raise PlanningError("跟拍录像内已观察移动不足")
    side,height,distance=((0,2.8,4.5),(1.8,2.3,5.5),(-2.0,4.0,6.5))[variant]
    old_yaw=None
    frames=[]
    for i,(ms,p) in enumerate(samples):
        a=samples[max(0,i-1)][1]
        b=samples[min(len(samples)-1,i+1)][1]
        dx,dz=b[0]-a[0],b[2]-a[2]
        d=math.hypot(dx,dz)
        if d<.05:
            # Find neighboring witnessed travel direction, not an invented route.
            prev=next((q for _,q in reversed(samples[:i]) if math.hypot(p[0]-q[0],p[2]-q[2])>.05),None)
            ahead=next((q for _,q in samples[i+1:] if math.hypot(p[0]-q[0],p[2]-q[2])>.05),None)
            if ahead:
                dx,dz=ahead[0]-p[0],ahead[2]-p[2]
            elif prev:
                dx,dz=p[0]-prev[0],p[2]-prev[2]
            else:
                raise PlanningError("没有可识别的水平实录移动方向")
            d=math.hypot(dx,dz)
        target=[p[0],p[1]+1.25,p[2]]
        cam=[round(v,5) for v in (p[0]-distance*dx/d+side*dz/d,p[1]+height,p[2]-distance*dz/d-side*dx/d)]
        rotation=look_at(cam,target,old_yaw)
        old_yaw=rotation[0]
        frames.append({"t":ms-samples[0][0],"replayMs":ms,"position":cam,"rotation":rotation})
    return frames


def window(anchor, lo, hi, duration, lead):
    """Shift a short real-time window inside the proven bracket, retaining anchor."""
    start = max(lo, min(anchor-lead, hi-duration))
    end = min(hi, start+duration)
    return start, end


def plan(events, archives, manual=None, *, duration=5000, lead=2000, limit=8, variants=1, selections=None, style="auto", speed=1):
    manual = manual or {}
    keys = {(e["session"],e["seq"]) for e in events}
    if not set(manual) <= keys:
        raise PlanningError("人工校准中的事件不存在于输入日志")
    selected = set(selections or [])
    if style not in ("auto","orbit","overhead","follow","timelapse"):
        raise PlanningError("不支持的镜头风格")
    if style=="timelapse":
        if not finite(speed) or not 2<=speed<=8: raise PlanningError("延时倍率须为2—8")
    elif speed!=1:
        raise PlanningError("仅延时镜头可设置倍率")
    if not all(integer(v, 0, 2**63-1) for v in selected):
        raise PlanningError("seq 非法")
    if selected:
        counts = Counter(e["seq"] for e in events if e["seq"] in selected)
        if any(counts.get(s) != 1 for s in selected):
            raise PlanningError("指定 seq 不存在或跨会话不唯一")
    candidates = []
    for run in continuous_segments(events, archives):
        lo, hi = run[0][2][1], run[-1][2][1]
        times = [entry[2][1] for entry in run]
        for e, p, a in run:
            key = e["session"], e["seq"]
            if key in manual:
                continue
            if (selected and e["seq"] not in selected) or (not selected and e["type"] not in PRIORITY):
                continue
            start, end = window(a[1], lo, hi, duration, lead)
            if (end-start)/speed < 250:
                continue
            # Large observed motion within clip means static target candidate unlikely to work.
            first, last = bisect_left(times, start), bisect_right(times, end)
            # Bound work even if thousands of events share a single packet timestamp.
            indexes = {first + k*(last-first-1)//max(1,min(127,last-first-1))
                       for k in range(min(128,last-first))} if last > first else set()
            motion = max((math.dist(run[i][1][1], p[1]) for i in indexes), default=0)
            samples=None
            if style=="follow":
                # Coalesce repeated packet times, retaining an actual current observation.
                if last-first>20000:
                    continue
                pts={}
                for _, q, aa in run[first:last]:
                    pts[aa[1]]=q[1]
                samples=sorted(pts.items())
                if len(samples)>512:
                    samples=[samples[k*(len(samples)-1)//511] for k in range(512)]
                try:
                    follow_frames(samples,0)
                except PlanningError:
                    continue
                start,end=samples[0][0],samples[-1][0]
                if not start<=a[1]<=end:
                    continue
            candidates.append((e,p,a[0],a[1],start,end,motion,"packet_name_epoch_range",
                               PRIORITY.get(e["type"],100 if selected else 0),samples))
    for e in events:
        key = e["session"], e["seq"]
        if style=="follow" or key not in manual or (selected and e["seq"] not in selected):
            continue
        p = pose(e)
        if p is None:
            continue
        m = manual[key]
        start, end = window(m["replayMs"], m["startMs"], m["endMs"], duration, lead)
        if (end-start)/speed < 250:
            continue
        candidates.append((e,p,m["replay"],m["replayMs"],start,end,None,
                           "manually_verified_window",PRIORITY.get(e["type"],100),None))
    # Pick different moments before variations. Avoid ranking rapidly changing positions highly.
    candidates.sort(key=lambda c: (-c[8], (c[6] if c[6] is not None else 6), c[2], c[3], c[0]["seq"]))
    chosen = []
    for c in candidates:
        if not selected and any(c[2] == d[2] and c[4] < d[5] and d[4] < c[5] for d in chosen):
            continue
        # Keep stable geometry candidates small and non-overlapping.
        if style!="follow" and not selected and c[6] is not None and c[6] > 12:
            continue
        chosen.append(c)
        if len(chosen) >= limit:
            break
    if selected and selected != {c[0]["seq"] for c in chosen}:
        missing = sorted(selected-{c[0]["seq"] for c in chosen})
        raise PlanningError(f"选定事件缺少连续回放时间/位置证据，或超过 limit: {missing}")
    if not chosen:
        raise PlanningError("无可用的连续录像时间和位置证据；请检查录像名/日期，或实际核看后提供校准 JSON")
    chosen.sort(key=lambda c: (archives[c[2]]["epoch"], c[3], c[0]["seq"]))
    shots, report = [], []
    for index, c in enumerate(chosen, 1):
        e,p,replay,anchor,start,end,motion,method,_priority,samples = c
        for variant in range(variants):
            if style=="follow":
                frames=follow_frames(samples,variant)
                source,target="observed_observer_route",list(p[1])
            else:
                frames,source,target=candidate_keyframes(e,p,start,end,variant,style,speed)
            label = f"{index:02d}-{variant+1}-{e['seq']}"
            spec={"schema":1,"replay":replay,"keyframes":frames,"label":label,"render":dict(PREF)}
            try:
                validated=validate_spec(spec)
            except DirectorError as e:
                raise PlanningError(f"候选机位超出渲染约束：{label}（{e}）") from e
            validated.pop("id",None)
            shots.append(validated)
            report.append({"label": label, "session": e["session"], "seq": e["seq"],
                           "eventType": e["type"], "replay": replay, "anchorMs": anchor,
                           "windowMs": [start,end], "anchorMethod": method, "dim": p[0],
                           "target": target, "targetSource": source, "sampledMotionMaxBlocks": motion,
                           "candidate": (["gentle_arc","close_static","elevated"][variant] if style=="auto" else style),
                           "anchorFilmMs":round((anchor-start)/speed),"speed":speed,
                           "routeSamples":len(samples) if samples is not None else None,
                           "review": "needs_real_replay_preview",
                           "caveats": ["camera_collision_and_occlusion_unknown", "event_is_observation_not_causality",
                                       "player_movement_between_samples_unknown", "packet_anchor_not_exact_action_time"]})
    return {"shots": shots}, {"schema": 1, "observations": len(events), "shots": report,
                              "unlinkedRows": sum(event_anchor(e,archives) is None for e in events)}



def promote(source, labels, *, width, height, fps, mbps, audio=None):
    """Keep reviewed camera geometry and explicitly choose variants/order."""
    if source.stat().st_size > 2*1024*1024:
        raise PlanningError("播放清单过大")
    data = strict_load(source.read_bytes())
    if not isinstance(data, dict) or set(data) != {"shots"} or not isinstance(data["shots"], list):
        raise PlanningError("播放清单格式错误")
    if not all(integer(n, lo, hi) and n % 2 == 0 for n,lo,hi in ((width,320,3840),(height,180,2160))) or fps not in (24,25,30,48,50,60) or not integer(mbps,1,100):
        raise PlanningError("不支持的正式输出参数")
    lookup = {}
    for shot in data["shots"]:
        if not isinstance(shot,dict) or not isinstance(shot.get("label"),str) or shot["label"] in lookup:
            raise PlanningError("播放清单存在不支持的或重复标签镜头")
        if "keyframes" not in shot:
            raise PlanningError("仅支持对具有精确关键帧的已预览候选进行正式画质转换")
        original = validate_spec(shot)
        settings = {**original["render"], "width":width, "height":height, "fps":fps, "mbps":mbps}
        if audio is not None:
            settings["audio"] = audio
        promoted=dict(shot,render=settings)
        promoted=validate_spec(promoted)
        promoted.pop("id",None)
        lookup[shot["label"]]=promoted
    if not labels or len(set(labels)) != len(labels) or any(label not in lookup for label in labels):
        raise PlanningError("请通过 --label 显式选取已预览且不重复的候选镜头")
    return {"shots":[lookup[label] for label in labels]}


def write_new_json(path, payload):
    with path.open("x", encoding="utf-8", newline="\n") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2, allow_nan=False)
        f.write("\n")


def executable(path):
    # Trusted operator CLI argument (not a job or playlist field).
    exe = shutil.which(str(path))
    if not exe:
        raise PlanningError(f"找不到程序 {path}")
    return str(Path(exe).resolve())


def run_media(argv, timeout):
    p = subprocess.run(argv, capture_output=True, text=True, errors="replace", timeout=timeout,
                       stdin=subprocess.DEVNULL, shell=False, check=False)
    if p.returncode:
        raise PlanningError(f"媒体处理失败 ({p.returncode}): {p.stderr[-2000:]}")
    return p.stdout


def video_probe(ffprobe, path, timeout=30):
    raw = run_media([ffprobe, "-v", "error", "-protocol_whitelist", "file", "-f", "mov", "-enable_drefs", "0", "-use_absolute_path", "0",
                     "-show_entries", "stream=codec_type,codec_name,width,height,duration,nb_frames,sample_rate,channels,start_time:format=duration",
                     "-of", "json", "-i", str(path)], timeout)
    meta = strict_load(raw)
    streams = [v for v in meta.get("streams", []) if v.get("codec_type") == "video"]
    sounds = [v for v in meta.get("streams", []) if v.get("codec_type") == "audio"]
    if len(sounds) > 1:
        raise PlanningError(f"存在多个音轨，无法确定游戏音效：{path.name}")
    if len(streams) != 1:
        raise PlanningError(f"缺少视频流: {path.name}")
    stream = streams[0]
    try:
        dur = float(stream.get("duration") or meta["format"]["duration"])
    except (ValueError, KeyError):
        raise PlanningError(f"无法确认视频长度: {path.name}")
    if not math.isfinite(dur) or not 0 < dur <= 7200:
        raise PlanningError(f"视频长度超出允许范围: {path.name}")
    if not integer(stream.get("width"), 1, 7680) or not integer(stream.get("height"), 1, 4320):
        raise PlanningError(f"视频分辨率超出允许范围: {path.name}")
    audio = None
    if sounds:
        sound = sounds[0]
        try:
            audio = {"codec":sound["codec_name"], "channels":int(sound["channels"]), "sampleRate":int(sound["sample_rate"]),
                     "duration":float(sound["duration"]), "start":float(sound["start_time"])}
        except (KeyError, ValueError, TypeError, OverflowError):
            raise PlanningError(f"无法确认音轨参数：{path.name}")
        if not (math.isfinite(audio["duration"]) and 0 < audio["duration"] <= 7201 and math.isfinite(audio["start"])
                and 0 < audio["channels"] <= 8 and 8000 <= audio["sampleRate"] <= 192000):
            raise PlanningError(f"音轨时长或格式无效：{path.name}")
    return {"duration": dur, "audio":audio, **{k: stream.get(k) for k in ("codec_name", "width", "height", "nb_frames")}}


def check_game_track(meta, mode):
    sound = meta["audio"]
    if mode == "off":
        if sound is not None:
            raise PlanningError("无音轨任务出现了意外音轨")
    elif mode != "game" or not sound or (sound["codec"],sound["sampleRate"],sound["channels"]) != ("aac",48000,2):
        raise PlanningError("应有的 48 kHz 立体声 AAC 音轨缺失或格式不符")
    elif abs(sound["duration"] - meta["duration"]) > .025 or abs(sound["start"]) > .002:
        raise PlanningError("音轨起点或时长与画面不一致")


def clip_path(root, name):
    # Only this exact Director game-mode subpath is an exception to the basename rule.
    if isinstance(name, str) and "/" in name:
        parts = name.split("/")
        if len(parts) == 2 and UUID_PATTERN.fullmatch(parts[0]) and parts[1] == "clip.mp4":
            ref = root.resolve(strict=True) / parts[0]
            if not ref.is_symlink() and ref.resolve() == ref and ref.is_dir():
                return safe_child(ref, "clip.mp4", ".mp4")
    return safe_child(root, name, ".mp4")


def check_clips(root, names, ffprobe):
    if not 1 <= len(names) <= MAX_CLIPS:
        raise PlanningError(f"一次只允许 1—{MAX_CLIPS} 段本地 MP4")
    clips = []
    for name in names:
        path = clip_path(root, name)
        meta = video_probe(ffprobe, path)
        if "/" in name:
            check_game_track(meta, "game")
        clips.append((path, meta))
    if sum(meta["duration"] for _, meta in clips) > 7200:
        raise PlanningError("一次处理的视频总长度上限为两小时")
    return clips


def contact_sheet(ffmpeg, ffprobe, clips_dir, names, out, *, per_clip=3):
    clips = check_clips(clips_dir, names, ffprobe)
    if not integer(per_clip, 1, 5):
        raise PlanningError("每段应抽取 1—5 张画面")
    # Never overwrite a neighboring user image or HTML.
    out.mkdir(parents=True, exist_ok=False)
    rows = []
    for index, (path, meta) in enumerate(clips, 1):
        cards = []
        for j in range(per_clip):
            frac = 0.1 + 0.8*j/(per_clip-1) if per_clip > 1 else 0.5
            ts = meta["duration"]*frac
            name = f"clip-{index:02d}-{j+1:02d}.png"
            dest = out/name
            run_media([ffmpeg, "-hide_banner","-nostdin","-n","-loglevel","error",
                       "-protocol_whitelist","file","-f","mov","-enable_drefs","0","-use_absolute_path","0","-threads","2","-ss",f"{ts:.6f}","-i",str(path),
                       "-map","0:v:0","-an","-sn","-dn","-frames:v","1",
                       "-vf","scale=320:180:force_original_aspect_ratio=decrease,pad=320:180:(ow-iw)/2:(oh-ih)/2",
                       "-threads","1",str(dest)], 90)
            if not dest.is_file() or dest.stat().st_size < 64:
                raise PlanningError(f"画面抽取失败: {path.name} @ {ts:.3f}s")
            cards.append(f'<figure><img src="{name}" alt="ReplayMod 实际渲染画面"><figcaption>{ts:.2f}s</figcaption></figure>')
        rows.append('<section><h2>'+html.escape(names[index-1])+'</h2><p>'+
                    f'{meta["width"]}×{meta["height"]} · {meta["duration"]:.2f}s</p><div class="strip">'+"".join(cards)+"</div></section>")
    page = '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>镜头检视</title><style>body{font:15px system-ui,sans-serif;background:#fff;color:#191919;margin:32px auto;padding:0 24px;max-width:1440px}h1{font-size:25px}h2{font-size:17px;margin:0}section{border-top:1px solid #dedede;padding:20px 0}.strip{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:12px}figure{margin:0}img{display:block;width:100%;aspect-ratio:16/9;background:#111}figcaption,p{color:#505050;font-size:13px;margin:6px 0 14px}aside{background:#f5f5f5;padding:12px 16px;margin-bottom:20px}</style><h1>Chronicle 镜头检视</h1><aside>真实预览抽帧，仅用于检视。请确认取景、遮挡、穿模、光照、人物与事件位置，在正式渲染之前修改路径。抽帧不代表整段都无问题。</aside>'+"".join(rows)+'</html>'
    (out/"index.html").write_text(page, encoding="utf-8")
    return out/"index.html"



EVENT_CN={
    "bookmark":"手动书签","multiblock_structure_observed":"观察到多方块结构状态",
    "multiblock_operation_observed":"观察到多方块机器运行状态",
    "multiblock_configuration_observed":"观察到多方块机器配置",
    "quest_completion_observed":"任务完成状态更新","quest_reward_claim_state_observed":"观察到任务奖励领取状态",
    "notable_item_observed":"观察到重要物品","ore_discovery_observed":"观察到矿物",
    "range_mining_observed":"范围开采相关观察","block_placement_observed":"观察到方块放置",
    "block_removal_observed":"观察到方块移除","crafting_transaction_observed":"观察到合成操作",
    "machine_work_state_observed":"观察到机器工作状态","machine_progress_observed":"观察到机器进度",
    "machine_slot_delta_observed":"观察到机器槽位变化","container_slot_delta_observed":"观察到容器槽位变化",
    "route_sample":"游玩路线采样","biome_observed":"观察到生物群系","location_visit_observed":"区域访问采样",
}


def read_small_json(path):
    if path.stat().st_size>2*1024*1024:
        raise PlanningError("字幕信息超出大小限制")
    return strict_load(path.read_bytes())


def safe_caption(text):
    if not isinstance(text,str) or not 1<=len(text.strip())<=240 or any(c in text for c in ("<",">","{","}","\x00","-->")):
        raise PlanningError("字幕应为1—240字纯文本，不接受标记语言")
    if any((ord(c)<32 and c not in "\n\t") or ord(c)==127 for c in text) or len(text.splitlines())>3 or any(not line.strip() for line in text.strip().splitlines()):
        raise PlanningError("字幕最多三行，且不得包含控制字符")
    return text.strip()


def caption_cues(clips, explicit=None, review=None, labels=None, fps=None):
    """Return SRT cues on the *actual* assembled timeline.

    Explicit cues use clip index and verified clip-relative milliseconds.
    Automatic captions use reviewed event IDs; no invented gameplay claims.
    """
    labels=labels or []
    offsets=[]
    ends=[]
    now=0
    for _,meta in clips:
        offsets.append(round(now*1000/fps) if fps else now)
        now+=meta["assemblyFrames"] if fps else round(meta["duration"]*1000)
        ends.append(round(now*1000/fps) if fps else now)
    cues=[]
    if explicit is not None and review is not None:
        raise PlanningError("显式字幕与自动证据字幕只能选一种")
    if explicit is not None:
        raw=read_small_json(explicit)
        if not isinstance(raw,list) or len(raw)>500:
            raise PlanningError("字幕 JSON 须为至多500条的数组")
        for x in raw:
            if not isinstance(x,dict) or set(x)!={"clip","startMs","endMs","text"} or not integer(x["clip"],1,len(clips)):
                raise PlanningError("字幕字段或镜头序号错误")
            i=x["clip"]-1
            source_end=round(clips[i][1]["duration"]*1000)
            end=ends[i]-offsets[i]
            if not integer(x["startMs"],0,source_end-1) or not integer(x["endMs"],x["startMs"]+1,source_end):
                raise PlanningError("字幕时间超出实际已渲染镜头长度")
            lo,hi=x["startMs"],min(end,x["endMs"])
            if hi<=lo:
                raise PlanningError("字幕在帧率归一化后不再可见")
            cues.append((offsets[i]+lo,offsets[i]+hi,safe_caption(x["text"])))
    elif review is not None:
        data=read_small_json(review)
        rows=obj(data).get("shots")
        if not isinstance(rows,list) or len(labels)!=len(clips) or len(set(labels))!=len(labels):
            raise PlanningError("自动字幕需要按照最终拼接顺序，为每段实际视频提供一个唯一 --label")
        lookup={}
        for row in rows:
            if not isinstance(row,dict) or not isinstance(row.get("label"),str) or row["label"] in lookup:
                raise PlanningError("证据报告的镜头标签无效")
            lookup[row["label"]]=row
        for i,label in enumerate(labels):
            row=lookup.get(label)
            if not row or not integer(row.get("seq"),0,2**63-1) or not isinstance(row.get("eventType"),str):
                raise PlanningError("自动字幕对应证据缺失")
            actual=round(clips[i][1]["duration"]*1000)
            dur=ends[i]-offsets[i]
            interval=row.get("windowMs")
            speed=row.get("speed")
            if not isinstance(interval,list) or len(interval)!=2 or not all(integer(v,0,MAX_INT) for v in interval) or not finite(speed) or not 1<=speed<=8 or abs((interval[1]-interval[0])/speed-actual)>125:
                raise PlanningError("证据报告的镜头时长与输入视频不符")
            anchor=row.get("anchorFilmMs")
            if not integer(anchor,0,dur+100):
                raise PlanningError("证据锚点超出实际成片，可能用了错误预览版本")
            # At most 2.8 s, centered near the verified observation anchor.
            length=min(2800,dur)
            lo=max(0,min(max(0,anchor-400),dur-length))
            text=EVENT_CN.get(row["eventType"],"已记录的游戏观察")+f" · 事件 #{row['seq']}"
            cues.append((offsets[i]+lo,offsets[i]+lo+length,text))
    elif labels:
        raise PlanningError("--label 仅与 --review 配合用于自动字幕")
    cues.sort(key=lambda c:(c[0],c[1]))
    if any(b[0]<a[1] for a,b in zip(cues,cues[1:])):
        raise PlanningError("字幕时间重叠，避免播放器显示多个冲突字幕")
    return cues


def srt_time(ms):
    h,rem=divmod(ms,3600000);m,rem=divmod(rem,60000);s,ms=divmod(rem,1000)
    return f"{h:02d}:{m:02d}:{s:02d},{ms:03d}"


def srt_text(cues):
    return "".join(f"{i}\n{srt_time(start)} --> {srt_time(end)}\n{text}\n\n"
                   for i,(start,end,text) in enumerate(cues,1))


def probe_subtitles(ffprobe,path,expected):
    raw=run_media([ffprobe,"-v","error","-protocol_whitelist","file","-f","mov",
                   "-enable_drefs","0","-use_absolute_path","0","-select_streams","s:0",
                   "-show_entries","stream=codec_name,duration:packet=pts_time,duration_time,size",
                   "-show_packets","-of","json","-i",str(path)],30)
    data=strict_load(raw)
    stream=data.get("streams",[])
    if expected:
        if len(stream)!=1 or stream[0].get("codec_name")!="mov_text":
            raise PlanningError("成片缺少指定的 MP4 文字字幕轨")
        # mov_text inserts empty two-byte samples at gaps. Compare nonempty subtitle packets.
        packets=[]
        for p in data.get("packets",[]):
            try:
                if int(p.get("size",0))>2:
                    start=round(float(p["pts_time"])*1000)
                    end=start+round(float(p["duration_time"])*1000)
                    packets.append((start,end))
            except (ValueError,KeyError,TypeError,OverflowError):
                raise PlanningError("字幕轨时间信息异常")
        if len(packets)!=len(expected) or any(abs(a-c[0])>100 or abs(b-c[1])>100 for (a,b),c in zip(packets,expected)):
            raise PlanningError("实际字幕包时间与预期字幕时码不一致")
    elif stream:
        raise PlanningError("未指定字幕但出现意外字幕轨")
    return len(expected)

def assemble(ffmpeg, ffprobe, clips_dir, names, output, *, width=1920, height=1080, fps=30,
             transition="cut",fade_seconds=.3,subtitles=None,review=None,labels=None,srt_out=None,verified_wav=False):
    clips = check_clips(clips_dir, names, ffprobe)
    if not all(integer(n, lo, hi) and n % 2 == 0 for n,lo,hi in ((width,320,3840),(height,180,2160))) or fps not in (24,25,30,48,50,60):
        raise PlanningError("分辨率须为允许范围内偶数，fps 为 24/25/30/48/50/60")
    if transition not in ("cut","fade") or not finite(fade_seconds) or not .05<=fade_seconds<=2:
        raise PlanningError("转场仅支持硬切或0.05—2秒淡黑过渡")
    for _,meta in clips:
        meta["assemblyFrames"]=max(1,round(meta["duration"]*fps))
    cues=caption_cues(clips,subtitles,review,labels,fps)
    if srt_out is not None and (not cues or srt_out.suffix.lower()!=".srt" or srt_out.exists() or srt_out.is_symlink() or not srt_out.parent.is_dir()):
        raise PlanningError("SRT 导出需要有效字幕及新的 .srt 路径")
    if output.suffix.lower() != ".mp4" or output.exists() or output.is_symlink():
        raise PlanningError("输出必须是新 MP4，禁止覆盖")
    output.parent.mkdir(parents=True, exist_ok=True)
    # Separate -i arguments, no user-controlled filter fragments or ffconcat scripts.
    args = [ffmpeg,"-hide_banner","-nostdin","-loglevel","error","-n"]
    filters = []
    include_audio = any(meta["audio"] for _,meta in clips)
    # Only receipt-based assembly opts into the verified, lossless game.wav.
    # Standalone assembly consumes precisely the MP4s the operator named.
    wavefiles = {}
    if verified_wav:
        for i, (path, meta) in enumerate(clips):
            if meta["audio"]:
                if "/" not in names[i]:
                    raise PlanningError("已核验的音轨应位于独立任务目录内")
                wavefiles[i] = safe_child(path.parent, "game.wav", ".wav")
    wave_index = {i:len(clips)+j for j,i in enumerate(wavefiles)}
    for i,(path,_meta) in enumerate(clips):
        args.extend(["-protocol_whitelist","file","-f","mov","-enable_drefs","0","-use_absolute_path","0","-threads","2","-i",str(path)])
        filterchain=f"[{i}:v:0]setpts=PTS-STARTPTS,scale={width}:{height}:force_original_aspect_ratio=decrease,pad={width}:{height}:(ow-iw)/2:(oh-ih)/2,setsar=1,fps={fps},format=yuv420p"
        frame_count=_meta["assemblyFrames"]
        normalized=frame_count/fps
        # Normalize each stream to a known frame count. Padding is bounded and trimmed;
        # this keeps subtitles synchronized across many clips at mixed FPS.
        filterchain+=f",tpad=stop_mode=clone:stop={frame_count},trim=end_frame={frame_count},setpts=N/({fps}*TB)"
        if transition=="fade":
            fade=min(float(fade_seconds),normalized/2)
            if i>0: filterchain+=f",fade=t=in:st=0:d={fade:.6f}"
            if i<len(clips)-1: filterchain+=f",fade=t=out:st={max(0,normalized-fade):.6f}:d={fade:.6f}"
        filters.append(filterchain+f"[v{i}]")
        if include_audio:
            count = frame_count * 48000 // fps
            sound = _meta["audio"]
            if sound:
                if abs(sound["start"]) > .025 or abs(sound["duration"] - _meta["duration"]) > .050:
                    raise PlanningError(f"镜头音轨长度或起点异常，拒绝用静音掩盖缺失：{path.name}")
                chain = (f"[{wave_index.get(i,i)}:a:0]aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,"
                         f"apad=whole_len={count},atrim=end_sample={count}")
            else:
                # A mixed playlist intentionally has video-only shots. Keep later onsets in place.
                chain = f"anullsrc=channel_layout=stereo:sample_rate=48000,atrim=end_sample={count}"
            chain += ",asetpts=N/SR/TB"
            if transition == "fade":
                if i>0: chain += f",afade=t=in:st=0:d={fade:.6f}"
                if i<len(clips)-1: chain += f",afade=t=out:st={max(0,normalized-fade):.6f}:d={fade:.6f}"
            filters.append(chain+f"[a{i}]")
    filters.append("".join(f"[v{i}]" for i in range(len(clips)))+f"concat=n={len(clips)}:v=1:a=0[joined]")
    filters.append(f"[joined]settb=expr=1/{fps},setpts=N[out]")
    for wav in wavefiles.values():
        args.extend(["-protocol_whitelist","file","-f","wav","-i",str(wav)])
    audio_args = ["-an"]
    if include_audio:
        filters.append("".join(f"[a{i}]" for i in range(len(clips)))+f"concat=n={len(clips)}:v=0:a=1[aout]")
        audio_args = ["-map","[aout]","-c:a","aac","-b:a","192k","-ar","48000","-ac","2"]
    with tempfile.TemporaryDirectory(prefix=".chronicle-assembly-", dir=output.parent) as tmp:
        temp = Path(tmp)/"assembled.mp4"
        subtitle_args=[]
        if cues:
            subtitle=Path(tmp)/"captions.srt"
            subtitle.write_text(srt_text(cues),encoding="utf-8")
            args.extend(["-protocol_whitelist","file","-f","srt","-i",str(subtitle)])
            subtitle_args=["-map",f"{len(clips)+len(wavefiles)}:s:0","-c:s","mov_text","-metadata:s:s:0","language=zho","-disposition:s:0","default"]
        else:
            subtitle_args=["-sn"]
        run_media(args+["-filter_complex_threads","2","-filter_complex",";".join(filters),
                        "-map","[out]",*audio_args,"-dn","-r",str(fps),"-fps_mode","cfr","-c:v","libx264",
                        "-preset","medium","-crf","18","-threads","4","-movflags","+faststart"]
                        +subtitle_args+[str(temp)],14_400)
        meta = video_probe(ffprobe,temp)
        expected = sum(m["assemblyFrames"] for _,m in clips)/fps
        if (meta["width"] != width or meta["height"] != height or
                abs(meta["duration"]-expected) > max(.10,2/fps) or int(meta.get("nb_frames") or "0") != sum(m["assemblyFrames"] for _,m in clips)):
            raise PlanningError("成片长度/尺寸与输入不符")
        check_game_track(meta, "game" if include_audio else "off")
        meta["losslessAudioInputs"] = [i+1 for i in wavefiles]
        meta["silentInputClips"] = [i for i,(_,m) in enumerate(clips,1) if m["audio"] is None]
        meta["subtitleCues"]=probe_subtitles(ffprobe,temp,cues)
        meta["transition"]=transition
        # Atomically publish fully validated bytes, avoiding overwrite races.
        # The temporary file and final path are on the same filesystem.
        try:
            os.link(temp, output)
        except OSError:
            if os.name=="nt" and not output.exists():
                # os.rename on Windows fails if target exists.
                os.rename(temp, output)
            else:
                raise
    if srt_out is not None:
        with srt_out.open("x",encoding="utf-8",newline="\n") as f:
            f.write(srt_text(cues))
    return meta


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("plan", help="依据 Chronicle 的实录证据生成待预览镜头")
    p.add_argument("events", type=Path)
    p.add_argument("replays", type=Path)
    p.add_argument("output", type=Path, help="新的播放清单 JSON")
    p.add_argument("--report", type=Path, help="新的证据/机位检视 JSON（默认 <output>.review.json）")
    p.add_argument("--calibration", type=Path, help="人工验证时间窗 JSON")
    p.add_argument("--audio",choices=("off","game"),help="候选镜头音轨；默认无音轨")
    p.add_argument("--seconds", type=float, default=5)
    p.add_argument("--lead-seconds", type=float, default=2)
    p.add_argument("--limit", type=int, default=8)
    p.add_argument("--variants", type=int, choices=(1,2,3), default=1)
    p.add_argument("--seq", type=int, action="append", default=[])
    p.add_argument("--style",choices=("auto","orbit","overhead","follow","timelapse"),default="auto")
    p.add_argument("--speed",type=float,help="仅延时风格使用，2—8倍；默认4倍")
    x = sub.add_parser("promote",help="显式选择已审看镜头，保存正式渲染清单")
    x.add_argument("playlist",type=Path)
    x.add_argument("output",type=Path)
    x.add_argument("--label",action="append",required=True)
    x.add_argument("--width",type=int,default=1920)
    x.add_argument("--height",type=int,default=1080)
    x.add_argument("--fps",type=int,default=60,choices=(24,25,30,48,50,60))
    x.add_argument("--mbps",type=int,default=20)
    x.add_argument("--audio",choices=("off","game"),help="显式覆盖所选镜头的音轨；默认保留原设置")
    for command in ("sheet","assemble"):
        x = sub.add_parser(command, help="生成真实抽帧检视页" if command=="sheet" else "拼接正式成片（保留游戏音轨）")
        x.add_argument("clips_dir", type=Path)
        x.add_argument("output", type=Path)
        x.add_argument("clips", nargs="+")
        x.add_argument("--ffmpeg", default="ffmpeg")
        x.add_argument("--ffprobe", default="ffprobe")
        if command=="sheet":
            x.add_argument("--frames", type=int, choices=range(1,6), default=3)
        else:
            x.add_argument("--width", type=int, default=1920)
            x.add_argument("--height", type=int, default=1080)
            x.add_argument("--fps", type=int, default=30, choices=(24,25,30,48,50,60))
            x.add_argument("--transition",choices=("cut","fade"),default="cut")
            x.add_argument("--fade-seconds",type=float,default=.3)
            x.add_argument("--subtitles",type=Path,help="显式镜头相对时间字幕 JSON")
            x.add_argument("--review",type=Path,help="证据报告：自动生成非因果断言字幕")
            x.add_argument("--label",action="append",default=[],help="每个实际输入片段对应的候选标签（顺序一致）")
            x.add_argument("--srt-out",type=Path,help="可选新 UTF-8 SRT 文件")
    a = parser.parse_args(argv)
    try:
        if a.command=="plan":
            if not finite(a.seconds) or not 0.25 <= a.seconds <= 60 or not finite(a.lead_seconds) or not 0 <= a.lead_seconds <= a.seconds or not 1 <= a.limit <= 50:
                raise PlanningError("镜头长度须为0.25—60秒，提前量不能超过镜头长度，最多50镜头")
            archive, bad = scan_archives(a.replays)
            events, skipped = read_events(a.events)
            playlist, report = plan(events,archive,manual_anchors(a.calibration,archive),
                                    duration=round(a.seconds*1000),lead=round(a.lead_seconds*1000),
                                    limit=a.limit,variants=a.variants,selections=a.seq,style=a.style,
                                    speed=(a.speed if a.speed is not None else (4 if a.style=="timelapse" else 1)))
            if a.audio is not None:
                for spec in playlist["shots"]:
                    spec["render"]["audio"]=a.audio
            report["skippedMalformedRows"] = skipped
            report["unusableArchives"] = len(bad)
            rpath = a.report or a.output.with_name(a.output.name+".review.json")
            if a.output.resolve()==rpath.resolve() or a.output.exists() or rpath.exists():
                raise PlanningError("播放清单与检视报告须为不同的新文件")
            write_new_json(rpath,report)
            write_new_json(a.output,playlist)
            print(f"候选镜头 {len(playlist['shots'])}，待实际 ReplayMod 预览；清单: {a.output}；证据: {rpath}")
        elif a.command=="promote":
            result = promote(a.playlist,a.label,width=a.width,height=a.height,fps=a.fps,mbps=a.mbps,audio=a.audio)
            write_new_json(a.output,result)
            print(f"正式清单: {a.output} ({len(result['shots'])} 个显式选择的镜头)")
        elif a.command=="sheet":
            print(contact_sheet(executable(a.ffmpeg),executable(a.ffprobe),a.clips_dir,a.clips,a.output,per_clip=a.frames))
        elif a.command=="assemble":
            print(json.dumps(assemble(executable(a.ffmpeg),executable(a.ffprobe),a.clips_dir,a.clips,a.output,width=a.width,height=a.height,fps=a.fps,
                                    transition=a.transition,fade_seconds=a.fade_seconds,subtitles=a.subtitles,
                                    review=a.review,labels=a.label,srt_out=a.srt_out), ensure_ascii=False))
        return 0
    except (OSError,ValueError,RuntimeError,zipfile.BadZipFile,subprocess.SubprocessError) as exc:
        print(f"错误: {exc}",file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())

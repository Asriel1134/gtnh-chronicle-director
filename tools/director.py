#!/usr/bin/env python3
"""Chronicle Director: local file-queue client, Python 3.10+; no game or network automation."""
import argparse
import copy
import json
import math
import os
from pathlib import Path
import re
import sys
import tempfile
import time
import uuid
import zipfile
import wave

MAX_JSON = 2 * 1024 * 1024
TERMINAL = {"succeeded", "failed", "cancelled", "interrupted"}
ACTIVE = {"queued", "preparing", "rendering"}
STATES = TERMINAL | ACTIVE
UUID_PATTERN = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
INVALID = set('\\/:*?"<>|')
FPS = (24, 25, 30, 48, 50, 60)
DEFAULT_RENDER = {"width": 1920, "height": 1080, "fps": 60, "mbps": 16}
VIDEO_SETTINGS = {"width", "height", "fps", "mbps"}
DIRS = ("pending", "running", "status", "cancel", "work", "history")


class DirectorError(ValueError):
    pass


def fail(message):
    raise DirectorError(message)


def check_keys(value, allowed, required, name):
    if not isinstance(value, dict):
        fail(f"{name} 必须是 JSON 对象")
    extra, missing = set(value) - allowed, required - set(value)
    if extra or missing:
        fail(f"{name} 未知字段 {sorted(extra)}，缺少字段 {sorted(missing)}")


def check_text(text, limit, name):
    if not isinstance(text, str) or not text.strip() or len(text.encode("utf-16-le", errors="surrogatepass")) // 2 > limit:
        fail(f"{name} 必须是非空字符串（最多 {limit} 字符）")
    if any(ord(c) < 32 or 127 <= ord(c) <= 159 or 0xD800 <= ord(c) <= 0xDFFF for c in text):
        fail(f"{name} 包含非法字符")
    return text


def job_id(value):
    if not isinstance(value, str) or not UUID_PATTERN.fullmatch(value):
        fail("任务 ID 必须是小写 UUIDv4")
    return value


def replay_name(value):
    check_text(value, 240, "replay")
    if (any(c in INVALID for c in value) or value.endswith((".", " "))
            or not value.lower().endswith(".mcpr") or value.lower().endswith(".mcpr.mcpr")
            or value.startswith((".", "~"))
            or value.split(".")[0].casefold() in {"con", "prn", "nul", "aux","conin$","conout$"} | {f"{p}{i}" for p in ("com", "lpt") for i in "123456789¹²³"}):
        fail("只允许 replay_recordings 根目录中的已关闭 .mcpr 文件名")
    return value


def integer(value, lo, hi, name):
    if type(value) is not int or not lo <= value <= hi:
        fail(f"{name} 必须是 {lo}–{hi} 的整数")
    return value


def vec3(value, limits, name):
    if not isinstance(value, list) or len(value) != 3:
        fail(f"{name} 必须有恰好三个数字")
    for v, limit in zip(value, limits):
        if type(v) not in (int, float) or not (-limit <= v <= limit) or not math.isfinite(v):
            fail(f"{name} 超过允许范围或包含非有限数字")


def validate_spec(spec, preview=False):
    spec = copy.deepcopy(spec)
    check_keys(spec, {"schema", "id", "replay", "preset", "keyframes", "render", "label", "interpolation"},
               {"replay"}, "任务")
    if "schema" in spec and (type(spec["schema"]) is not int or spec["schema"] != 1):
        fail("仅支持 schema 1")
    spec["schema"] = 1
    if "id" in spec:
        job_id(spec["id"])
    else:
        spec["id"] = str(uuid.uuid4())
    replay_name(spec["replay"])
    if "label" in spec:
        check_text(spec["label"], 128, "label")
    if ("preset" in spec) == ("keyframes" in spec):
        fail("必须且只能指定 preset 或 keyframes")
    if "preset" in spec:
        check_text(spec["preset"], 128, "preset")
        if "interpolation" in spec:
            fail("interpolation 只能用于显式关键帧")
    else:
        frames = spec["keyframes"]
        if not isinstance(frames, list) or not 2 <= len(frames) <= 2048:
            fail("keyframes 必须包含 2–2048 帧")
        interpolation = spec.get("interpolation","linear")
        if interpolation not in ("linear","cubic-spline","catmull-rom-spline"):
            fail("插值方式无效")
        smooth=interpolation!="linear"
        if smooth and len(frames)<4:
            fail("曲线插值至少需要四个机位")
        prev_position=None
        prev_t = prev_r = -1
        for j, frame in enumerate(frames):
            check_keys(frame, {"t", "replayMs", "position", "rotation"},
                       {"t", "replayMs", "position", "rotation"}, f"第 {j+1} 个关键帧")
            t = integer(frame["t"], 0, 600000, "t")
            r = integer(frame["replayMs"], 0, 2147483647, "replayMs")
            if (j == 0 and t != 0) or t <= prev_t or r < prev_r:
                fail("t 从 0 严格递增，replayMs 必须非递减")
            prev_t, prev_r = t, r
            vec3(frame["position"], (30000000, 4096, 30000000), "position")
            vec3(frame["rotation"], (36000, 90, 36000), "rotation")
            if smooth and prev_position==frame["position"]:
                fail("相邻曲线机位不能重合")
            prev_position=frame["position"]
    settings = spec.get("render", DEFAULT_RENDER.copy())
    check_keys(settings, VIDEO_SETTINGS | {"audio"}, VIDEO_SETTINGS, "render")
    if settings.get("audio", "off") not in ("off", "game"):
        fail("render.audio 仅支持 off（无音轨）或 game（游戏音效）")
    for k, lo, hi in (("width", 320, 3840), ("height", 180, 2160), ("mbps", 1, 100), ("fps", 24, 60)):
        integer(settings[k], lo, hi, k)
    if settings["fps"] not in FPS or settings["width"] % 2 or settings["height"] % 2:
        fail("fps 必须为 24/25/30/48/50/60，尺寸必须为偶数")
    if preview:
        scale = max(min(1.0, 854/settings["width"], 480/settings["height"]),
                    320/settings["width"], 180/settings["height"])
        settings = {**settings, "width": max(320, int(settings["width"] * scale) // 2 * 2),
                    "height": max(180, int(settings["height"] * scale) // 2 * 2),
                    "fps": min(settings["fps"], 30), "mbps": min(settings["mbps"], 3)}
    if "keyframes" in spec and spec["keyframes"][-1]["t"] * settings["fps"] < 1000:
        fail("镜头短于一帧")
    spec["render"] = settings
    return spec


def validate_timeline(timeline, duration, fps):
    if not isinstance(timeline, list) or len(timeline) != 2:
        fail("预设须包含回放时间轨与自由摄像机位置轨")
    end = None
    for track, path in enumerate(timeline):
        if not isinstance(path, dict):
            fail("预设轨道无效")
        frames, segments, interpolators = (path.get(k) for k in ("keyframes","segments","interpolators"))
        if not isinstance(frames,list) or not 2 <= len(frames) <= 2048:
            fail("预设关键帧数量无效")
        if not isinstance(segments,list) or len(segments)!=len(frames)-1:
            fail("预设缺少连续插值段")
        if not isinstance(interpolators,list) or not 1 <= len(interpolators) <= len(frames):
            fail("预设插值器无效")
        expected={"timestamp"} if track==0 else {"camera:position","camera:rotation"}
        for config in interpolators:
            check_keys(config,{"type","properties"},{"type","properties"},"插值器")
            props=config["properties"]
            if not isinstance(props,list) or not all(isinstance(p,str) for p in props):
                fail("插值器属性和轨道不匹配")
            allowed_sets=[expected] if track==0 else [expected,expected|{"interpolationFixed"}]
            if len(props)!=len(set(props)) or set(props) not in allowed_sets:
                fail("插值器属性和轨道不匹配")
            typ=config["type"]
            valid=typ=="linear" or (track==1 and typ=="cubic-spline")
            if track==1 and isinstance(typ,dict):
                check_keys(typ,{"type","alpha"},{"type","alpha"},"Catmull-Rom 插值")
                a=typ["alpha"]
                valid=typ["type"]=="catmull-rom-spline" and type(a) in (int,float) and 0<=a<=1
            if not valid:
                fail("预设插值器无效，回放时间轨仅支持线性插值")
        for seg in segments:
            integer(seg,0,len(interpolators)-1,"插值器索引")
        prev_t=prev_r=-1
        for i,f in enumerate(frames):
            if not isinstance(f,dict) or not isinstance(f.get("properties"),dict):
                fail("关键帧属性无效")
            t=integer(f.get("time"),0,600000,"预设时间")
            if (i==0 and t!=0) or t<=prev_t:
                fail("两条预设轨道均须从 0 严格递增")
            prev_t=t
            pr=f["properties"]
            allowed_sets=[expected] if track==0 else [expected,expected|{"interpolationFixed"}]
            if set(pr) not in allowed_sets or ("interpolationFixed" in pr and pr["interpolationFixed"] is not None):
                fail("预设含未知或缺失关键帧属性")
            if track==0:
                r=integer(pr.get("timestamp"),0,duration,"回放时间")
                if r<prev_r:
                    fail("不支持倒放")
                prev_r=r
            else:
                if "spectate" in pr or "camera:spectate" in pr:
                    fail("目前只接受自由摄像机位置轨")
                vec3(pr.get("camera:position"), (30000000,4096,30000000),"camera:position")
                vec3(pr.get("camera:rotation"), (36000,90,36000),"camera:rotation")
        if end is not None and end!=prev_t:
            fail("预设两个轨道时长不同")
        end=prev_t
    if end*fps <1000:
        fail("预设短于一帧")


def object_pairs(pairs):
    result = {}
    for k, v in pairs:
        if k in result:
            fail(f"重复 JSON 字段：{k}")
        result[k] = v
    return result


def decode(data):
    try:
        return json.loads(data.decode("utf-8-sig"), object_pairs_hook=object_pairs,
                          parse_constant=lambda c: fail(f"非法 JSON 数字：{c}"))
    except (UnicodeError, ValueError, RecursionError) as e:
        fail(f"JSON 无法读取：{e}")


def load_json(path):
    with open(path, "rb") as f:
        data = f.read(MAX_JSON + 1)
    if len(data) > MAX_JSON:
        fail("JSON 超过大小上限")
    return decode(data)


def json_bytes(data):
    result = (json.dumps(data, ensure_ascii=False, allow_nan=False, indent=2) + "\n").encode("utf-8")
    if len(result) > MAX_JSON:
        fail("JSON 超过大小上限")
    return result


def child(parent, name, directory=False, create=False):
    path = parent / name
    # Junctions on Windows may not count as symlinks. Resolve each segment independently.
    if path.is_symlink() or path.resolve() != path:
        fail(f"拒绝符号链接或重解析路径：{path}")
    if create and directory:
        path.mkdir(exist_ok=True)
    if directory and path.exists() and not path.is_dir():
        fail(f"不是文件夹：{path}")
    if not directory and path.exists() and not path.is_file():
        fail(f"不是普通文件：{path}")
    return path


def publish(path, data=b"", mtime_ns=None, replace=False):
    if path.is_symlink() or path.resolve() != path or (path.exists() and not replace):
        fail(f"拒绝覆盖或重定向文件：{path.name}")
    fd, temp = tempfile.mkstemp(prefix=".director-", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        if mtime_ns is not None:
            os.utime(temp, ns=(mtime_ns, mtime_ns))
        if not replace and path.exists():
            fail(f"文件已存在：{path.name}")
        # Publish fully written payload without a name-collision overwrite.
        # Windows rename fails if destination exists; POSIX rename does not,
        # so link the closed temp file into its final name atomically there.
        if replace:
            os.replace(temp, path)
        elif os.name == "nt":
            os.rename(temp, path)
        else:
            os.link(temp, path)
    finally:
        if os.path.exists(temp):
            os.unlink(temp)


class Queue:
    def __init__(self, instance):
        self.instance = Path(instance).expanduser().resolve(strict=True)
        if not self.instance.is_dir():
            fail("游戏实例路径不是目录")
        self.recordings = child(self.instance, "replay_recordings", True)
        if not self.recordings.is_dir():
            fail("该目录不是 ReplayMod 游戏实例：缺少 replay_recordings")
        self.home = child(self.instance, "gtnh-chronicle", True, True)
        self.root = child(self.home, "director", True, True)
        self.dirs = {name: child(self.root, name, True, True) for name in DIRS}
        self.enabled = child(self.root, "enabled")

    def replay(self, name):
        path = child(self.recordings, replay_name(name))
        if not path.is_file() or not 22 <= path.stat().st_size <= 8 * 1024**3:
            fail(f"录像不存在或尚未完成：{name}")
        return path

    def replays(self):
        names = []
        for p in self.recordings.iterdir():
            try:
                if p.suffix.lower() == ".mcpr":
                    self.replay(p.name)
                    names.append(p.name)
            except (OSError, DirectorError):
                pass
        return sorted(names, key=str.casefold)

    def archive_info(self, replay, with_presets=False):
        path = self.replay(replay)
        try:
            with zipfile.ZipFile(path) as archive:
                entries = archive.infolist()
                if len(entries) > 12000:
                    fail("录像条目过多")
                names = set()
                total = 0
                for info in entries:
                    n = info.filename
                    if len(n) > 512 or n.startswith("/") or "\\" in n or ":" in n or ".." in n.split("/") or n in names:
                        fail("录像包含不安全或重复的条目")
                    names.add(n)
                    total += info.file_size
                    if total > 64 * 1024**3:
                        fail("录像数据超出大小上限")
                if "recording.tmcpr" not in names or archive.getinfo("recording.tmcpr").file_size < 8:
                    fail("录像缺少完整的包记录 recording.tmcpr")
                def read(name, limit):
                    if name not in names or not 1 <= archive.getinfo(name).file_size <= limit:
                        fail(f"无法读取录像条目：{name}")
                    with archive.open(name) as f:
                        b = f.read(limit+1)
                    if len(b)>limit:
                        fail("录像 JSON 过大")
                    return decode(b)
                meta = read("metaData.json", 1024*1024)
                if not isinstance(meta, dict):
                    fail("录像缺少元数据")
                duration = integer(meta.get("duration"),1,2147483647,"录像 duration")
                timelines = {}
                if with_presets and "timelines.json" in names:
                    timelines = read("timelines.json", 8*1024*1024)
                    if not isinstance(timelines, dict):
                        fail("录像预设无效")
                return duration, timelines
        except (zipfile.BadZipFile, RuntimeError, NotImplementedError) as e:
            fail(f"录像 ZIP 无效或尚未关闭：{e}")

    def presets(self, replay):
        _, timelines = self.archive_info(replay, with_presets=True)
        return sorted(k for k in timelines if k.strip())

    def path(self, kind, identifier):
        return child(self.dirs[kind], job_id(identifier) + (".cancel" if kind == "cancel" else ".json"))

    def armed(self):
        return self.enabled.is_file()

    def arm(self):
        if not self.armed():
            publish(self.enabled)

    def pause(self):
        if self.enabled.is_file():
            self.enabled.unlink()

    def ids(self):
        return sorted({p.stem for key in ("pending", "running", "history", "status")
                       for p in self.dirs[key].glob("*.json") if UUID_PATTERN.fullmatch(p.stem)})

    def request(self, identifier, validate=True):
        for kind in ("history", "running", "pending"):
            path = self.path(kind, identifier)
            try:
                value = load_json(path)
            except FileNotFoundError:
                continue
            if not isinstance(value, dict) or value.get("id") != identifier:
                fail("任务文件 ID 不一致")
            return validate_spec(value) if validate else value
        fail("没有找到原始任务；无法重试")

    def status(self, identifier):
        job_id(identifier)
        status_path = self.path("status", identifier)
        try:
            status = load_json(status_path)
        except FileNotFoundError:
            status = None
        if status is not None:
            if (not isinstance(status, dict) or status.get("id") != identifier
                    or not isinstance(status.get("state"),str) or status.get("state") not in STATES
                    or type(status.get("updatedMs")) is not int or not 0 <= status["updatedMs"] <= 4102444800000
                    or not isinstance(status.get("message"),str)):
                fail(f"状态文件无效：{identifier}")
            return status
        for kind in ("pending", "running", "history"):
            path = self.path(kind, identifier)
            try:
                mtime = path.stat().st_mtime_ns // 1000000
            except FileNotFoundError:
                continue
            return {"id": identifier, "state": "queued" if kind == "pending" else "preparing",
                    "message": "等待游戏处理" if kind == "pending" else "等待游戏更新状态",
                    "updatedMs": mtime}
        fail(f"任务不存在：{identifier}")

    def listing(self):
        result = []
        for identifier in self.ids():
            try:
                status = self.status(identifier)
                try:
                    spec = self.request(identifier, validate=False)
                    label = spec.get("label", spec.get("replay", identifier[:8]))
                    if isinstance(label,str):
                        status = {**status, "label": label}
                except (OSError, ValueError):
                    pass
                result.append(status)
            except (OSError, ValueError) as e:
                result.append({"id": identifier, "state": "unreadable", "message": str(e), "updatedMs": 0})
        return sorted(result, key=lambda s: (s.get("updatedMs", 0), s["id"]), reverse=True)

    def submit(self, specs, preview=False):
        if not isinstance(specs,list) or not 1 <= len(specs) <= 200:
            fail("单次提交 1–200 个任务")
        validated = [validate_spec(s, preview) for s in specs]
        if preview:
            # A preview is always a separate immutable output even if the source plan names an ID.
            for spec in validated:
                spec["id"] = str(uuid.uuid4())
        identifiers = [s["id"] for s in validated]
        if len(set(identifiers)) != len(identifiers):
            fail("同批次任务 ID 重复")
        for spec in validated:
            duration, timelines = self.archive_info(spec["replay"], "preset" in spec)
            # Never reinterpret an absent or wrong preset as the default camera.
            if "preset" in spec:
                if spec["preset"] not in timelines:
                    fail(f"录像不存在预设：{spec['preset']}")
                validate_timeline(timelines[spec["preset"]], duration, spec["render"]["fps"])
            elif spec["keyframes"][-1]["replayMs"] > duration:
                fail("关键帧超出录像时长")
            json_bytes(spec)
            for kind in ("pending", "running", "history", "status", "cancel"):
                if self.path(kind, spec["id"]).exists():
                    fail("任务 ID 已使用；请创建新 ID")
            if self.output(spec["id"]).exists() or self.game_dir(spec["id"]).exists():
                fail("输出已存在；请创建新 ID")
        # Choose strictly increasing timestamps so the bridge's mtime + UUID sort preserves
        # order, including on filesystems with coarse timestamp precision.
        mtime = time.time_ns()
        for f in self.dirs["pending"].glob("*.json"):
            try:
                mtime = max(mtime, f.stat().st_mtime_ns + 2000000000)
            except FileNotFoundError:
                pass
        ids = []
        for spec in validated:
            publish(self.path("pending", spec["id"]), json_bytes(spec), mtime_ns=mtime)
            ids.append(spec["id"])
            mtime += 2000000000
        return ids

    def cancel(self, identifier):
        status = self.status(identifier)
        if status["state"] in TERMINAL:
            fail("任务已结束，无需取消")
        marker = self.path("cancel", identifier)
        if not marker.exists():
            publish(marker)
        return {"id": identifier, "cancelRequested": True, "state": status["state"]}

    def retry(self, identifier, preview=False):
        if self.status(identifier)["state"] not in TERMINAL:
            fail("只能重试已经结束的任务")
        spec = self.request(identifier)
        del spec["id"]
        return self.submit([spec], preview)[0]

    def output(self, identifier, *, audio_mode="off"):
        if audio_mode == "game":
            return child(self.game_dir(identifier), "clip.mp4")
        if audio_mode != "off":
            fail("未知音轨模式")
        folder = child(self.instance, "replay_videos", True)
        output = child(folder, "chronicle", True)
        path = child(output, job_id(identifier) + ".mp4")
        return path

    def game_dir(self, identifier):
        root = child(child(self.instance, "replay_videos", True), "chronicle", True)
        return child(root, job_id(identifier), True)

    def outputs(self, identifier):
        spec = self.request(identifier)
        status = self.status(identifier)
        if status.get("state") != "succeeded":
            fail("有效输出尚未产生")
        mode = spec["render"].get("audio", "off")
        video = self.output(identifier, audio_mode=mode)
        if status.get("output") != video.relative_to(self.instance).as_posix() or not video.is_file() or not video.stat().st_size:
            fail("视频未通过路径与文件检查")
        result = {"path": str(video), "size": video.stat().st_size, "audioMode": mode}
        if mode == "game":
            result.update(checked_audio(self, spec, status))
        return result

    def wait(self, identifier, timeout=0, interval=1.5, callback=None):
        deadline = time.monotonic() + timeout if timeout else None
        previous = None
        while True:
            status = self.status(identifier)
            if callback is not None and status != previous:
                callback(status)
            if status["state"] in TERMINAL:
                return status
            if deadline is not None and time.monotonic() >= deadline:
                fail("等待超时；任务未取消，继续由游戏处理")
            previous = status
            time.sleep(interval)

    def heartbeat(self):
        path=child(self.root,"client.json")
        try:
            client=load_json(path)
            if not isinstance(client,dict) or client.get("schema")!=1 or type(client.get("compatible")) is not bool or type(client.get("updatedMs")) is not int or not isinstance(client.get("state"),str):
                fail("游戏心跳格式无效")
            elapsed=(time.time_ns()//1000000-client["updatedMs"])/1000
            client["stale"]=elapsed>15 or elapsed< -5
            client["ageSeconds"]=round(elapsed,1)
            return client
        except FileNotFoundError:
            return {"state":"not_seen","stale":True,"message":"尚未收到游戏客户端心跳"}
        except (DirectorError,OSError) as e:
            return {"state":"unreadable","stale":True,"message":str(e)}

    def diagnose(self):
        ffmpeg = self.instance / "ffmpeg" / "ffmpeg-9.1-essentials_build" / "bin" / "ffmpeg.exe"
        mods = self.instance / "mods"
        return {"instance": str(self.instance), "armed": self.armed(),
                "client": self.heartbeat(), "closedReplays": len(self.replays()), "queued": len(list(self.dirs["pending"].glob("*.json"))),
                "ffmpegPortable": ffmpeg.is_file(), "ffmpegPortablePath": str(ffmpeg),
                "replayModCandidates": sorted(p.name for p in mods.glob("*.jar") if "replay" in p.name.casefold()),
                "directorCandidates": sorted(p.name for p in mods.glob("*.jar") if "director" in p.name.casefold()),
                "note": "仅检查本地文件；不代表游戏已启动、ABI 已确认或 GPU/编码器可工作。"}


def checked_audio(queue, spec, status):
    """The filename and proof must match this immutable request, not an arbitrary path in JSON."""
    wav = child(queue.game_dir(spec["id"]), "game.wav")
    proof = status.get("audio")
    if not isinstance(proof, dict) or status.get("audioOutput") != wav.relative_to(queue.instance).as_posix() or not wav.is_file():
        fail("带声音的任务缺少已验收的独立 WAV")
    frames = proof.get("sampleFrames")
    if (proof.get("codec") != "aac" or proof.get("sampleRate") != 48000 or proof.get("channels") != 2
            or type(proof.get("silent")) is not bool or type(frames) is not int or not 0 < frames <= 601 * 48000
            or type(proof.get("wavBytes")) is not int or wav.stat().st_size != proof["wavBytes"]):
        fail("游戏音轨验收参数无效")
    video = status.get("video", {})
    if (not isinstance(video, dict) or type(video.get("frames")) is not int or
            abs(frames * spec["render"]["fps"] - video["frames"] * 48000) > spec["render"]["fps"]):
        fail("音轨采样数与实际渲染视频帧数不匹配")
    try:
        with wave.open(str(wav), "rb") as f:
            if (f.getnchannels(), f.getsampwidth(), f.getframerate(), f.getnframes(), f.getcomptype()) != (2, 2, 48000, frames, "NONE"):
                fail("独立 WAV 与验收证明不符")
            f.setpos(frames-1)
            if len(f.readframes(1)) != 4:
                fail("独立 WAV 不完整")
    except (wave.Error, EOFError) as exc:
        fail(f"独立 WAV 格式无效：{exc}")
    return {"wav": str(wav), "audio": proof}


def direct_spec(args):
    if args.job:
        if args.replay or args.preset or args.keyframes or args.label or args.interpolation:
            fail("--job 不可与单任务选项混用")
        spec = load_json(Path(args.job))
    else:
        if not args.replay:
            fail("请指定 --replay 或 --job")
        spec = {"replay": args.replay}
        if args.preset is not None:
            spec["preset"] = args.preset
        if args.keyframes is not None:
            spec["keyframes"] = load_json(Path(args.keyframes))
        if args.label is not None:
            spec["label"] = args.label
        if args.interpolation is not None:
            spec["interpolation"]=args.interpolation
    if not isinstance(spec, dict):
        fail("任务必须为 JSON 对象")
    # CLI render flags override preset spec; absent flags leave values untouched.
    settings = spec.get("render", DEFAULT_RENDER.copy())
    for key in VIDEO_SETTINGS | {"audio"}:
        value = getattr(args, key, None)
        if value is not None:
            if not isinstance(settings, dict):
                fail("render 必须为对象")
            settings[key] = value
    spec["render"] = settings
    return spec


def out(obj, file=sys.stdout):
    print(json.dumps(obj, ensure_ascii=False, indent=2), file=file, flush=True)


def parser():
    p = argparse.ArgumentParser(description="Chronicle Director 本地渲染任务队列")
    p.add_argument("--instance", type=Path, default=Path(os.environ.get("CHRONICLE_INSTANCE", ".")),
                   help="游戏版本目录（包含 replay_recordings）；亦可设置 CHRONICLE_INSTANCE")
    sub = p.add_subparsers(dest="command", required=True)
    for name in ("submit", "preview"):
        sp = sub.add_parser(name)
        sp.add_argument("--job", help="任务 JSON")
        sp.add_argument("--replay", help="已关闭录像文件名")
        sp.add_argument("--preset", help="录像中已保存的镜头名称")
        sp.add_argument("--keyframes", help="关键帧数组 JSON 文件")
        sp.add_argument("--label")
        sp.add_argument("--interpolation",choices=["linear","cubic-spline","catmull-rom-spline"])
        sp.add_argument("--audio", choices=("off", "game"), help="off=无音轨；game=导出游戏音效及独立 WAV")
        for field in sorted(VIDEO_SETTINGS):
            sp.add_argument("--" + field, type=int)
    bp = sub.add_parser("batch")
    bp.add_argument("playlist")
    bp.add_argument("--preview", action="store_true")
    for name in ("arm", "pause", "list", "diagnose", "replays", "gui"):
        sub.add_parser(name)
    pr = sub.add_parser("presets")
    pr.add_argument("replay")
    for name in ("status", "wait", "cancel", "retry", "output"):
        sp = sub.add_parser(name)
        sp.add_argument("id")
        if name == "retry":
            sp.add_argument("--preview", action="store_true")
        if name == "wait":
            sp.add_argument("--timeout", type=float, default=0)
    return p


def main(argv=None):
    args = parser().parse_args(argv)
    try:
        if args.command == "gui":
            from director_gui import launch
            launch(args.instance)
            return 0
        queue = Queue(args.instance)
        cmd = args.command
        if cmd in ("submit", "preview"):
            result = {"ids": queue.submit([direct_spec(args)], cmd == "preview"), "armed": queue.armed()}
        elif cmd == "batch":
            obj = load_json(Path(args.playlist))
            check_keys(obj, {"shots"}, {"shots"}, "播放列表")
            if not isinstance(obj["shots"], list):
                fail("shots 必须是数组")
            result = {"ids": queue.submit(obj["shots"], args.preview), "armed": queue.armed()}
        elif cmd == "status":
            result = queue.status(args.id)
        elif cmd == "wait":
            if not math.isfinite(args.timeout) or args.timeout < 0:
                fail("timeout 必须为非负有限时间（秒）")
            result = queue.wait(args.id, args.timeout, callback=lambda s: out(s, sys.stderr))
            out(result)
            return 0 if result["state"] == "succeeded" else 3
        elif cmd == "cancel":
            result = queue.cancel(args.id)
        elif cmd == "retry":
            result = {"ids": [queue.retry(args.id, args.preview)], "armed": queue.armed()}
        elif cmd == "list":
            result = queue.listing()
        elif cmd == "arm":
            queue.arm()
            result = {"armed": True}
        elif cmd == "pause":
            queue.pause()
            result = {"armed": False, "message": "仅暂停启动新任务，不强制停止当前渲染"}
        elif cmd == "replays":
            result = queue.replays()
        elif cmd == "presets":
            result = queue.presets(args.replay)
        elif cmd == "output":
            result = queue.outputs(args.id)
        elif cmd == "diagnose":
            result = queue.diagnose()
        out(result)
        return 0
    except (DirectorError, OSError, zipfile.BadZipFile) as e:
        print(f"错误：{e}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        print("停止等待；不会取消队列中的任务。", file=sys.stderr)
        return 130


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
        sys.stderr.reconfigure(encoding="utf-8", errors="backslashreplace")
    sys.exit(main())

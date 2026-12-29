# Chronicle Director · 本地导演台使用说明

导演台是 **真正的本地渲染任务控制器**，不操作游戏画面，不运行网络服务，不登录服务器。它把镜头、时间轴及输出设置写入本地任务队列，桥接 Mod 在已运行的 Minecraft 客户端、主菜单空闲时读取任务，调用指定 ReplayMod 的实际画面渲染与 FFmpeg 编码。独立预览与正式输出都由此生成；控制台本身不绘制假游戏画面。

## 准备

- 已安装支持的 GTNH 2.9.3、准确版本 ReplayMod-For-GTNH、Director Mod 以及项目要求的本地 FFmpeg。
- Windows 安装 Python 3.10 或更新版本，建议使用 python.org 官方 Windows 安装包，并保留 Tk/Tcl（标准安装默认提供）。命令行及图形界面仅使用 Python 标准库，无额外 pip 包。
- 将发布包解压在便于访问的目录；保留 `Director.cmd` 与 `tools` 文件夹的相对位置。
- 双击 `Director.cmd`。如果命令窗口提示未找到 Python，请检查上述安装。也可运行 `py -3 tools/director.py gui`。
- 点击「浏览…」，选择 **游戏版本目录**（目录内直接包含 `replay_recordings`、`mods`），而不是整个启动器目录。
- 检查环境显示本地文件存在情况与游戏客户端的实际心跳。如显示「未收到游戏心跳」，表示 Mod 尚未报告，而非已经在线。

控制器只接受已封档的 `replay_recordings/*.mcpr`，不允许相对目录、raw/recording 中未封档内容、链接、非法文件名。导出不覆盖原始录像；桥接端复制录像，修改副本中的镜头数据。

## 用图形界面渲染

1. 打开游戏，停留在主菜单（不要在服务器中游玩、不要手工打开其他回放）。
2. 在导演台选择录像及**已保存的命名镜头预设**，填写输出宽高、帧率和码率，若需要声音就勾选「导出游戏音效（MP4 + WAV）」；或者切至「精确镜头 / 批处理 JSON」，直接导入节目脚本。
3. 「生成低清预览 / 提交预览列表」会保留机位和时间轴，仅将输出缩小到约 480p，最多 30 FPS、3 Mbps（极端宽高比时尺寸可能更大，以尽量保留画面比例和最低尺寸）；预览总是使用新任务 ID，不覆盖正式输出。提交之后不会擅自启用队列。
4. 明确点击「启用队列」。游戏处于主菜单时才自动处理有效任务。在队列中检查准备、渲染、完成及错误状态。
5. 双击并非必要：选择完成的任务，点击「查看输出」，在系统默认播放器中打开真实视频。以实际画面检查构图、视线、穿墙、地形、玩家动作及光影。需要修正的相机位置可回到脚本编辑器调整，再次低清预览。
6. 满意后回到**原始脚本或原始命名预设**，用预先设定的正式规格提交，避免把低清预览配置直接当成最终规格。
7. 「暂停队列」不启动后续任务，不强制终止当前渲染；「取消选中」发送安全取消请求，等待 Mod 确认结果；当前渲染可能需要到安全停止点。关闭导演台不等于暂停游戏端队列。
8. 「重新提交」使用原任务参数及新 UUID，不覆盖旧视频。也可载入已结束任务到编辑器，改参数或镜头后另行提交。状态为「失败」或「已中断」时，先阅读错误详情。停止游戏后历史仍保留。

心跳超过 15 秒会显示过期；大录像准备或同步渲染期间可能延迟。因此不能只凭心跳缺失判定失败或重试，更不能据此结束游戏进程。若真正需要停止，使用取消请求、检查游戏状态；游戏正常关闭后由 Mod 的恢复机制处理遗留任务。

## 命令行

在 Windows PowerShell 中可用以下方式设置实例：

```powershell
$env:CHRONICLE_INSTANCE = 'D:\Games\Example\GT New Horizons 2.9.3'
py -3 tools/director.py diagnose
py -3 tools/director.py replays
py -3 tools/director.py presets 'Example.mcpr'
py -3 tools/director.py preview --replay 'Example.mcpr' --preset '01-Intro'
py -3 tools/director.py arm
py -3 tools/director.py list
```

也可对每条命令传入 `--instance "游戏目录"`，须位于子命令前。下述命令中的 `UUID` 为实际返回的任务 ID。

| 命令 | 作用 |
|---|---|
| `submit --job shot.json` | 提交完整镜头，缺少 ID 时自动创建 |
| `submit --replay Example.mcpr --preset 01-Intro --width 1920 --height 1080 --fps 60 --mbps 16` | 提交已保存的命名镜头 |
| `submit --replay Example.mcpr --keyframes frames.json --interpolation catmull-rom-spline` | 提交显式机位，其中 frames.json 是关键帧数组 |
| `preview --job shot.json` | 同一镜头立即创建独立低清渲染任务，保留原始配置文件 |
| `batch playlist.json --preview` | 提交镜头列表预览，按列表顺序入队 |
| `batch playlist.json` | 提交正式渲染列表 |
| `status UUID` / `list` | 检查任务状态 |
| `wait UUID --timeout 600` | 等待任务完成，超时仅停止等待 |
| `output UUID` | 获取已成功且实际存在的视频绝对路径、大小 |
| `cancel UUID` | 发送取消请求，须等游戏确认 |
| `retry UUID` | 重试已结束任务，使用新 ID |
| `retry UUID --preview` | 使用历史任务参数生成新的低清预览 |
| `arm` / `pause` | 显式启用 / 暂停后续任务 |
| `diagnose` | 本地环境、队列、实际心跳、兼容性状态 |
| `gui` | 启动图形导演台 |

成功退出码 0；参数、文件或等待超时错误 2；等待到失败/取消/中断任务 3；Ctrl+C 停止等待 130（不会取消游戏工作）。机器可直接解析标准输出 JSON，无需读取 GUI。wait 同时在标准错误输出中报告状态变化。

### 示例显式镜头 `shot.json`

```json
{
  "schema": 1,
  "replay": "Example.mcpr",
  "label": "01 - 厂房外观示例",
  "interpolation": "linear",
  "keyframes": [
    {"t": 0, "replayMs": 1000, "position": [100.0, 75.0, 200.0], "rotation": [0, 15, 0]},
    {"t": 6000, "replayMs": 7000, "position": [105.0, 75.0, 200.0], "rotation": [20, 10, 0]}
  ],
  "render": {"width": 1920, "height": 1080, "fps": 60, "mbps": 16}
}
```

示例使用虚构坐标、虚构文件名。实际位置、镜头时间与录像需匹配。关键帧 `t` 是输出视频毫秒，从 0 严格递增； `replayMs` 是回放内毫秒，不倒退；`position` 为世界坐标 X/Y/Z；`rotation` 顺序为 yaw/pitch/roll，度数。每个镜头 2–2048 帧（最多 600 秒）；时间轨始终线性，摄像机轨支持 `linear`、`cubic-spline`、`catmull-rom-spline`（显式轨固定 alpha 0.5；曲线至少 4 个机位，相邻位置不重合）。真正的插值由 ReplayMod 执行。几何轨迹及数值并不能证明视野清楚，尤其回放未录制的世界区域可能不存在，因此需查看实际低清渲染。输出分辨率宽320–3840、高180–2160，均为偶数，帧率24/25/30/48/50/60，码率1–100 Mbps。

### 示例列表 `playlist.json`

```json
{"shots":[
  {"replay":"Example.mcpr","preset":"01-Intro","label":"开场","render":{"width":1920,"height":1080,"fps":60,"mbps":16}},
  {"replay":"Example.mcpr","preset":"02-Detail","label":"设备","render":{"width":1920,"height":1080,"fps":60,"mbps":16}}
]}
```

每个镜头只能选择命名预设或显式关键帧之一。批处理最多 200 镜头，先检查所有参数及录像预设，再逐个原子提交。使用一个导演台或单个脚本提交，以保证不同播放列表间的顺序。队列正在执行时提交新列表只排队，不中断当前任务。若需要完全检查后才执行，可先暂停再提交。

## 文件与安全

- `gtnh-chronicle/director/pending`：完整待处理任务文件（原子发布）。
- `running`、`history`、`status`、`cancel`、`work`：使用 Mod 队列机制，不要在运行时手工更改。
- `gtnh-chronicle/director/client.json`：本地游戏 Mod 心跳。
- `replay_videos/chronicle/<任务 UUID>.mp4`：无音轨模式的成片。游戏音效模式改为同级 `<任务 UUID>/clip.mp4` 和 `<任务 UUID>/game.wav`，可通过「打开音轨 WAV」独立试听，详见[音轨指南](AUDIO.md)；有文件不等于任务成功，需同时检查状态。
- 无网络控制接口，不运行用户注入的 FFmpeg 或 shell 命令，不向外部发送录像或日志。Python 端不启动/结束游戏，不编辑原始回放。
- 本地用户拥有游戏目录控制权，目录仅供可信用户与脚本使用；任务 schema 有严格校验，不能将控制器当作跨用户安全沙箱。

## 验证边界

该控制台的 Python CLI 已在云端以虚构录像文件验证命令入口、镜头语法、归档约束、心跳、批量顺序、预览/正式 ID 隔离、取消、重试、输出检查、无效输入处理；测试不会模拟或声称完成真实游戏渲染。GUI 目前已进行代码编译检查，但云执行环境没有可用图形显示，需 Windows 本机做界面验收。实际游戏渲染兼容性由 Mod 与真实 GTNH+ReplayMod 联调实测另行确认。

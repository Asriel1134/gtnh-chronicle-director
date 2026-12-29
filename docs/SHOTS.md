# 自动镜头规划与剪辑

本工具读取 Chronicle 2.2 的本地 `events.jsonl`，为实际回放中的事件提出精确机位。它**不是游戏渲染器**，不会把模型渲染或几何推测当作真实视频。低清和正式镜头均由另一个 Director 任务在 Minecraft/ReplayMod 中渲染。

## 正常流程

在 Director 解压后的目录打开 PowerShell。以下所有路径、文件名、镜头编号均为示例，请换成实际本地文件；不要上传私人事件或录像。本工具使用 Python 3.10+ 标准库，不需要额外 pip 包。

```powershell
$game = "D:\Games\GTNH"
$events = "$game\gtnh-chronicle\sessions\Example\events.jsonl"

# 从实录生成小批量候选清单（每个事件两个角度）
py -3 tools\shots.py plan "$events" "$game\replay_recordings" preview.json --limit 6 --variants 2
# 仅处理某个已知事件，例如 seq=123
py -3 tools\shots.py plan "$events" "$game\replay_recordings" one-preview.json --seq 123 --variants 3

# 交给真正的 ReplayMod 渲染队列，先保存 ID 列表
py -3 tools\director.py --instance "$game" batch preview.json --preview
# 退到游戏主菜单，确认无活动世界/服务器后，启用队列
py -3 tools\director.py --instance "$game" arm
py -3 tools\director.py --instance "$game" list
```

也可在 Director 的本地界面打开 `preview.json`，提交预览列表、启用队列，并查看任务结果。

规划器生成：

- `preview.json`：Director 可直接读取的播放清单；每个镜头记有明确的时间关键帧、录像、三维空间位置、yaw/pitch/roll 以及输出参数。
- `preview.json.review.json`：对应镜头的观察证据 (session, seq)、回放锚点、维度、中心目标、路径候选、采样估算和限制，便于修改机位和复核事实。它不是场景模型，也非自动视觉通过的凭证。

### 真实预览检视与正式渲染

待预览任务成功后，按任务名称与 ID 选出输出。Director 的 MP4 文件以任务 ID 命名，位于实例的 `replay_videos\chronicle` 中。以下示例文件名需换成实际输出。

```powershell
# 每段抽取 10%、50%、90% 三个真实视频帧（可以指定 --frames 5）
py -3 tools\shots.py sheet "$game\replay_videos\chronicle" contact-sheet "preview-id-one.mp4" "preview-id-two.mp4" --ffmpeg "$game\ffmpeg\ffmpeg-9.1-essentials_build\bin\ffmpeg.exe" --ffprobe "$game\ffmpeg\ffmpeg-9.1-essentials_build\bin\ffprobe.exe"
start contact-sheet\index.html
```

检视页包含真实预览画面和实际时间、视频分辨率；它不会读取录像中的渲染状态。对每段还要观看完整预览，检查地形裁切、相机进墙/埋地、未录制区域、光照突变、相机内遮挡；注意目标人物是否在画面内、事件是否确实出现。对不满意的镜头复制清单、修改关键帧（可查看证据目标位置），再送入队列预览。

- `t` 是成片相对时间（毫秒，0 开始）；`replayMs` 是录像原始时间（毫秒，非递减）。
- `position` 为 `[x,y,z]`；Minecraft yaw=0 向 +Z，yaw=-90 向 +X，pitch 正值向下，roll 为相机旋转。
- 候选机位围绕已观察且在玩家附近的目标方块，或观察者身体的已记录位置；自动路径使用线性插值和最短方向角变化。空间坐标与朝向可以精确手工修改，但当时未加载的世界、碰撞/遮挡和实际画面须靠回放确认。

确认要使用的镜头后，**按想要的剪辑顺序**显式挑选 label。下例只是示例；真实 label 从清单/证据报告/任务列表中查看。

```powershell
py -3 tools\shots.py promote preview.json final.json --label "01-2-123" --label "02-1-456" --width 1920 --height 1080 --fps 60 --mbps 25
py -3 tools\director.py --instance "$game" batch final.json
```

`promote` 保留原录像名与全部关键帧，只更新正式画质并按选择顺序建立新清单，不会把预览文件错误地放大当作正式渲染。再次确认正式任务全部成功后，用输出 ID 文件名按同样顺序拼接：

```powershell
py -3 tools\shots.py assemble "$game\replay_videos\chronicle" "Steam-film.mp4" "final-id-one.mp4" "final-id-two.mp4" --width 1920 --height 1080 --fps 60 --ffmpeg "$game\ffmpeg\ffmpeg-9.1-essentials_build\bin\ffmpeg.exe" --ffprobe "$game\ffmpeg\ffmpeg-9.1-essentials_build\bin\ffprobe.exe"
```

拼接器使用本地 FFmpeg、H.264/yuv420p 和固定输出尺寸/帧率；不添加音轨或音乐。仅打开给定目录内实际 MP4 普通文件，不接受 URL、目录穿越、符号链接、任意 ffmpeg 参数或外部链接轨道。每次最多处理24段、2小时素材。输出先验证分辨率与时长，再发布为新文件，绝不覆盖原片。

## 录像时间证据与人工校准

Chronicle 2.2 schema v2 的 `position` 是观察者，而不是默认的操作方块；`utc_ms` 或 `session_ms` 不能直接当作录像时间。因此规划器仅自动接受 **replaymod_last_packet**，且 `recording=true`、录像文件名、录制开始 Epoch、回放毫秒范围与已关闭 mcpr metadata 一致。只扫描回放主目录中的普通 mcpr 文件，不读取 raw/recording 子目录。匹配不意味着已证实事件发生的准确帧。

单条事件前后若缺少位置/时间样本，或遇到改变录像、改变维度、明确移动断点、时间回退、远距离移动和长时间缺样，就停止扩展镜头窗。不从其它会话或墙钟时间补造缺失证据。没有合适的实际观察时间范围时，要求在 ReplayMod 中确认。示例人工校准 JSON 如下：

```json
[
  {
    "session": "Example-Session",
    "seq": 123,
    "replay": "Renamed-Example.mcpr",
    "replayMs": 24000,
    "startMs": 22000,
    "endMs": 27000,
    "verified": true
  }
]
```

这些数值必须由使用者核对实际播放：24 秒为与该事件对应的回放时间，22—27 秒为同一位置/维度附近且连续的已确认窗口。只有确实检查了回放后才设 `verified: true`。

```powershell
py -3 tools\shots.py plan "$events" "$game\replay_recordings" calibrated.json --calibration calibration.json --seq 123
```

工具不会按文件名模糊猜测重命名归属，不会用会话时间减去某个偏移量自动声称帧同步，不会写回录制档案。报告中的 `sampledMotionMaxBlocks` 是最多128个已观察点的抽样位移上限候选，不是连续移动的实测上限。不同事件同一时间戳可分别存在，按会话和序号去重，不按时间去重。没有唯一一对一序号时需要单会话输入。

## 已验证与未验证

- `tests/test_shots.py` 验证真实 Chronicle 事件字段、metadata 匹配、疑似断点、人工校准、Minecraft yaw/pitch 数学约定、路径限制、源文件不覆盖以及正式画质转换与 Director 任务合同。
- FFmpeg 测试生成两段合成纯色 MP4 作为无私人素材的**媒体处理测试夹具**，抽取四张帧图、生成检视页、拼接并通过 ffprobe 验证成片 1 秒/320×180/H.264。这不是 GTNH 实机渲染成功的证据。
- 具体 GTNH 录像是否可见、是否有充分录制范围/客户端区块、是否发生穿模、事件是否呈现在所选真实帧上，仍需实际 ReplayMod 预览确认，不以数学镜头候选代替验收。

## 镜头语言

`plan` 支持五种风格。可在同一段实录上分别输出不同命名的播放清单进行预览比较，不会改变原 mcpr：

| 风格 | 参数 | 行为与限制 |
|---|---|---|
| 自动长镜头候选 | `--style auto` | 近景、短弧形移动、较高视角三种备选 |
| 环绕 | `--style orbit --variants 3` | 围绕观察证据目标，以不同半径和弧度近似环绕 |
| 俯瞰 | `--style overhead --variants 2` | 保持观察目标，选择较高俯视位置 |
| 跟拍 | `--style follow` | 仅根据同一连续录像中的真实观察者位置采样构建后方摄像机轨迹；至少三个不同回放时间且确实移动、相邻采样间隔不超过2.5秒。绝不凭两个相距很远的坐标或缺少位置的事件补造路线。 |
| 延时 | `--style timelapse --seconds 20 --speed 4` | 使用已观察的源时间窗，按4倍回放速度映射到成片关键帧（最多20秒源画面 → 最多5秒短片）；2—8倍可选，不是事后快放输出文件。 |

环绕和俯瞰位置为有限离散关键帧之间的线性路径，跟拍也是已观测位置之间的线性估计，不等于每一帧的真实玩家轨迹。需要真正的 ReplayMod 低清预览来判断取景是否正确。

## 字幕与转场

正式成片可选硬切（默认）或淡黑转场；淡黑转场将每段接缝前后短暂渐暗/渐亮，不重叠片段或缩短片段，适合阶段间的明显过渡。所有片段统一输出帧率，并以归一化后的实际帧数做字幕时间基，避免大批短镜头逐段积累偏移。拼接后还会独立校验总帧数、时长、分辨率和字幕数据包的时码。

### 自动证据字幕

根据已预览通过、对应每个实际成片的候选 label，选用同一份生成的证据报告。自动字幕只写“观察到矿物”等保守事件语义，不把任务同步、库存变化等说成已证实的真实生产/掉落。若重编了镜头时间，应依据新的镜头清单重建或手工调整字幕时间，不能沿用旧锚点。

~~~powershell
py -3 tools\shots.py assemble "$game\replay_videos\chronicle" "Steam-film.mp4" "final-id-one.mp4" "final-id-two.mp4" --fps 60 --transition fade --fade-seconds 0.35 --review preview.json.review.json --label "01-2-123" --label "02-1-456" --srt-out Steam-film.srt
~~~

上例每个 `--label` 对应同顺序的实际输入 MP4。程序检查原报告中的时长和锚点与成片时长相容，但无法凭视频文件名证明标签归属，必须由使用者按队列记录选择正确匹配。

### 显式文字字幕

如要为视频制作自己的中文叙述，可以提供 UTF-8 的纯文本字幕 JSON。每条 `clip` 从1开始，表示实际输入视频顺序；`startMs/endMs` 为该镜头内相对时间。依照 ffprobe 实际视频长度校验，禁止溢出或重叠。例：

~~~json
[
  {"clip":1,"startMs":200,"endMs":2700,"text":"序章 · 蒸汽工业"},
  {"clip":2,"startMs":300,"endMs":3000,"text":"准备下一批材料"}
]
~~~

~~~powershell
py -3 tools\shots.py assemble "$game\replay_videos\chronicle" "Steam-custom-film.mp4" "final-id-one.mp4" "final-id-two.mp4" --transition fade --subtitles captions.json --srt-out Steam-custom-film.srt
~~~

字幕写入 MP4 的标准可选 mov_text 字幕轨（无需依赖某个外部字体），可同时输出标准 UTF-8 SRT，而不是烧录在像素上。支持中文；播放器需要开启字幕，实际显示字形由播放器/系统字体决定。如果播放器不支持 mp4 内嵌文本，可导入 SRT。拼接保留输入片段的游戏音轨；全无音轨的输入不添加声音。详见[游戏音轨指南](AUDIO.md)。

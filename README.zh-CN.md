# Chronicle Director · GTNH 本地回放导演台

把 Chronicle 事件、精确摄像机轨迹和真实 ReplayMod 导出接起来。渲染仍发生在游戏窗口，用的是你安装的材质、模型与光影；固定本地 FFmpeg 编成 H.264。**不是录屏、不是另造一个 MC 渲染器，也不是脱离客户端的后台 GPU 服务。** 不需要 OBS，也不用逐个进入回放点击“加入队列”。

**需要声音？** 在导演台勾选「导出游戏音效（MP4 + WAV）」，先预览有挖掘或开门声的短镜头，再正式出片。批处理与短片验收见[游戏音轨指南](docs/AUDIO.md)。

## 从 1.0.0 升级
先暂停队列并关闭游戏；将旧的 **Director** JAR 移出 `mods`（不要移除 Chronicle 或 ReplayMod），再用下面的安装器安装 1.1.0。原录像、预设和历史任务不用迁移。安装后从主菜单重新提交一次低清预览，旧的失败记录不会被自动重跑。本次改为先正常打开回放、等待世界和摄像机初始化，再导出；Director 在作业期间临时关闭失焦暂停（不保存设置，结束即恢复）；不会自动关掉手动暂停菜单。导出前分段定位、预热首帧区块网格，不会改动镜头起止或输出时长；若渲染组件无法确认网格已就绪，任务会提示检查画面。世界尚未就绪的时间点不能作为镜头起点。

## 第一次使用：只做一个短预览
1. 关闭游戏。解压**完整安装包**到普通目录（不需要解压到游戏目录）。需要能运行 Python 3.10 或以上；图形导演台需要标准安装中的 Tk，不使用 pip，不开网络端口。已有 Chronicle 记录 mod 不替换；仅用预设导出时不要求安装 Chronicle。
2. 安装包中的 `mod/GTNH-Chronicle-Director-1.1.0.jar` 放到 GTNH 2.9.3 实例的 `mods/`，或双击 **Install-Director.cmd**，选含 `mods`、`replay_recordings` 的**版本实例目录**。不要把 ZIP 放入 mods，也不向服务器安装。本工具仅支持 [Strawxg 的 ReplayMod V2.0 官方发行](https://github.com/Strawxg/Replaymod-For-GTNH/releases/tag/V2.0)，识别实际加载的二进制，不凭文件名或“2.5.2”猜版本。
3. 沿用已经能渲染的 FFmpeg。在实例内 `ffmpeg/ffmpeg-9.1-essentials_build/bin/`、`ffmpeg/bin/` 或 `ffmpeg/` 中准备**同目录**的 `ffmpeg.exe` 和 `ffprobe.exe`。不修改全局 PATH，不需要管理员权限。
4. 启动实例，停在 GTNH **主菜单**。双击解压目录内 **Director.cmd**，选相同实例，点“检查环境”。从“录像预设”选择一份**已正常封档**的 `.mcpr` 和已保存的短预设，点“生成低清预览”，再点“启用队列”。默认不会擅自断开服务器、加载存档或关闭你手动打开的回放。
5. 状态“完成”后打开成片，确认**真能看到主体且动作发生在预期时刻**。尺寸/帧数通过不等于构图通过。预览与正式渲染各是一个独立作业；选好镜头后再提交正式渲染。去玩游戏前，点“暂停队列”；不会进入下一个镜头。

如果你想用一个命令完成第一次验收，而不是手动查看任务：先暂停队列、确认没有其它任务，停在游戏主菜单，换入你录像里确实存在的 **1—15 秒**镜头名，再运行：

```powershell
$game = "D:\Games\GTNH-Instance"
py -3 tools\canary.py --instance "$game" --replay "Example-Workshop.mcpr" --preset "Short-camera-test" --report "first-review" --arm --timeout 600
```

成功时打开 `first-review/index.html` 检查真实首、中、末帧，并观看整段短片。详细边界与后续步骤见 [本地验收](docs/CLOUD-VALIDATION.md)。

## 四个常用工作流
|要做的事|入口|
|---|---|
|渲染已经保存的若干命名预设|导演台选择预设；多个镜头可编辑 [示例播单](examples/playlist.json)，用[批次回执](docs/BATCH.md) 按顺序预览、检查、重渲与拼接；无需手抄作业 ID|
|给 Chronicle 事件配镜头|[`docs/SHOTS.md`](docs/SHOTS.md)：先提取有实录依据的事件与时间窗，再给出候选机位；资料不足则提示人工校准|
|按坐标修镜|导演台“精确机位…”；在俯视/侧视投影中拖动控制点，或数值输入 XYZ、yaw/pitch/roll、成片时间和回放时间。光照、遮挡、未加载区块须在真实预览中确认|
|做阶段视频|从成功的低清 MP4 抽取检视帧，正式重渲选好的镜头，然后用本地 FFmpeg 拼接，按需添加中文字幕、硬切或淡黑转场；详见 SHOTS。预览不会被当作高清镜头放大|

### 从命令行控制
在解压目录打开 PowerShell。文件名和坐标均为说明示例：

```powershell
$game = "D:\Games\GTNH-Instance"
py -3 tools\director.py --instance "$game" diagnose
py -3 tools\director.py --instance "$game" replays
py -3 tools\director.py --instance "$game" presets "Example-Workshop.mcpr"
# 编辑 examples\preset.json 的回放名和预设名，使其匹配你的本地录像
py -3 tools\director.py --instance "$game" preview --job examples\preset.json
py -3 tools\director.py --instance "$game" arm
py -3 tools\director.py --instance "$game" list
```

程序化修镜示例：实际预览里看出镜头被栏杆挡住，已从实录确认观察目标坐标为 `12.5, 66, -8.5`。下面只生成新的镜头 JSON，不改原件，也不擅自发布成片：

```powershell
py -3 tools\camera_editor.py examples\camera.json revised.json --target 12.5 66 -8.5 --rise 2 --radius-scale 1.15 --orbit 12
py -3 tools\director.py --instance "$game" preview --job revised.json
```

- 保留拍摄目标、整体抬高 2 格并转 12°；`--keep-rotation` 可保留原朝向。用 `--speed 2` 会压缩成片时轴，而不改变对应的实录起止时刻。播放清单用 `--label` 只改一个镜头。修改镜头不等于预览通过。
- 显式轨迹最长 10 分钟/镜头，2–2048 关键帧。时间轨只用线性以便精确对时；摄像机可用 `linear`、`cubic-spline` 或 `catmull-rom-spline`（后两种显式路径要求至少 4 个连续不重合的位置）。真正的曲线来自该 fork；二维图是控制点连线，不是最终插值轨迹或游戏地形。
- Windows 实例名含空格/中文可以正常用；命令行给路径加引号。没有 Python/Tk 只影响导演台或脚本，不改变游戏回放。脚本不代装依赖或修改系统设置。

## 文件、安全和恢复
- 原录像只读。每次在 `gtnh-chronicle/director/work/<作业ID>/` 创建工作副本，对副本隔离时间轴和回放缓存。仅接受本实例 `replay_recordings/` 顶层已关闭的普通 `.mcpr`；不读正在录制的临时档，不读子目录，不自动扫描私人机盘。
- 无音轨结果在 **`replay_videos/chronicle/<作业ID>.mp4`**；游戏音效模式在同级的 **`<作业ID>/`** 中同时发布 `clip.mp4` 与 `game.wav`。只有 ReplayMod 成功返回、编码器正常退出且 ffprobe 确认 H.264、分辨率、帧率、时长和总帧数与任务一致，才发布。原片/已有结果不会被覆盖。
- “暂停队列”只阻止下一镜头；“取消任务”处理单个任务。正在渲染时，通过客户端自己的帧回调请求取消；窗口暂停/无帧时可能要先让渲染继续，或使用 ReplayMod 原生取消。不会杀游戏进程。磁盘或进程异常后记为中断，不会悄悄重复开工，重试将生成新的任务 ID。若原生渲染器异常退出，桥会保留待处理任务并要求重启。
- 单档上限 8 GiB。大录像的安全副本和更新 ZIP 时间轴通常需要约 **2 倍录像大小的额外可用空间**，另加本次视频空间，同时只处理一个作业。10 秒片段的渲染速度不是所有模组/光影的保证。
- 队列文件只在实例本地，无网络监听、远程控制和自动上传。原版游戏、已安装模组及启动器自己的服务不在本模块控制范围内。导出默认无音轨；可选重渲回放实际触发的游戏音效，不采集桌面或麦克风；不会恢复回放没有记录的 UI、声音、区块或玩家视野。
- 安装器不启用队列；如你以前显式启用过，选择“暂停队列”可关闭。卸载前先暂停，等当前镜头结束，关闭游戏，只移除 Director 的 JAR。结果/回放/Chronicle 事件不会被自动删除。

## 详细说明与验证
[`docs/BATCH.md`](docs/BATCH.md) · [`docs/CONSOLE.md`](docs/CONSOLE.md) · [`docs/CAMERA.md`](docs/CAMERA.md) · [`docs/SHOTS.md`](docs/SHOTS.md) · [`docs/CLOUD-VALIDATION.md`](docs/CLOUD-VALIDATION.md)

云端验证与本机图形验收单列。一个通过验证的本地提交流程不等于在你的显卡上实际导出了新影片；先做上面的短预览。例子不含私人录像或事件。源工程另附官方 GTNHGradle / RetroFuturaGradle 配置、全部程序、测试与构建说明。

**发布验收记录：** [官方构建、Forge/RFB 与主菜单门控](docs/BUILD-VERIFY.md) · [真实回放时间轴、队列与媒体检查](docs/QA.zh-CN.md) · [原生渲染接口](docs/REPLAY_ABI.md)。安装器已在隔离目录用两个正式 JAR 验证预检、安装、重复安装和不覆盖；这不是 Windows 游戏实机验收。

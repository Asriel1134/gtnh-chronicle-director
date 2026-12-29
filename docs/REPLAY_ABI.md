# ReplayMod 接口核验与渲染边界

**兼容对象唯一固定**：Strawxg/Replaymod-For-GTNH [V2.0 正式发行版](https://github.com/Strawxg/Replaymod-For-GTNH/releases/tag/V2.0)，文件 `Replaymod-2.5.2-GTNH-release2.0.jar`，SHA-256 `00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09`。GitHub release API 的 asset digest 与实际下载后的 SHA-256 一致。Mod 在加载时核对现有回放模组的哈希，不静默兼容其他分支或版本，不捆绑 ReplayMod。

## 实际游戏渲染路径

以下方法签名及调用次序通过对上述**实际发布 JAR**执行 `javap -p -c` 核验，不依赖同名新版本文档或未经验证的接口猜测。1.0.1 启动阶段改用该版本交互式回放入口；编码参数另参照其 `com.replaymod.render.gui.GuiRenderQueue.processMultipleReplays` / `processQueue`。

1. 只在玩家主动启动、且 Minecraft 客户端处于空闲主菜单时，在游戏线程执行；校验 `MCVer.isOnMainThread()`，拒绝活跃世界、集成服务器、已有回放、非主菜单界面。
2. 正版 `ReplayMod.openReplay(Path)` 内部会建立 `ZipReplayFile(Studio, File, File, File)`。Director 同样调用这一构造器，但输入、保存目标和缓存都放在受控的独立工作副本目录。原 `.mcpr` 从不传给 ReplayMod。预检 `ReplayFile.getModInfo()` 与 `ModCompat.ModInfoDifference`，不自动忽略缺失或不同版本游戏模组。
3. 使用本版真实 `ReplayFile.getTimelines(PathingRegistry)` 和 `SPTimeline` 注册表读取指定命名预设（或队列在副本中生成的完整时间轨、摄像机轨）。时间轨必须从 `0ms` 开始、递增；回放源时间从不倒退。轨道更新后，逐个输出帧按 ReplayStudio 实际 `Timeline.getValue(Property,long)` 验证插值值，拒绝不存在、非有限或越界值；游戏内摄像机仍由原回放模组驱动，而不是另写播放器。
4. `ReplayModReplay.startReplay(ReplayFile,true,true)`：保持兼容检查，使用与手动打开录像相同的异步启动模式，立即把控制权交还给真实游戏循环。`GuiOpeningReplay.updateScreen`（SRG `func_146269_k`）在普通 tick 中排空嵌入式 NetworkManager，允许 Forge/FML 实际创建世界。Director 在后续真实渲染帧检查是否仍为本作业的 handler、世界与原生 camera 均非空且载入界面已退出；最多等待 120 秒真实时间，可取消，不再在一次 tick 内同步快进回放。就绪后先分离待开工作业（防止原生渲染循环重入），再以 `ReplaySender.setSyncModeAndWait()` 交接给原生确定性时间轴。若渲染预热会倒带至初始载入阶段，会明确提示向后调整镜头起点。使用回放模组的本地 EmbeddedChannel，Director 不连接远程服务器。
5. `RenderSettings(RenderMethod,EncodingPreset,int,int,int,int,File,boolean,boolean,boolean,boolean,ReadableColor,int,int,boolean,boolean,boolean,AntiAliasing,String,String,boolean)`：选择 `DEFAULT`、`MP4_CUSTOM`，尺寸、FPS、码率以任务为准，禁用姓名标签和 yaw/pitch/roll 稳定化；保留镜头三轴实际旋转。使用当前客户端的着色器与资源包。没有替代渲染器，也不承诺跨驱动/着色器的像素级一致。
6. `new VideoRenderer(settings,handler,timeline).renderVideo()` 在 Minecraft 主线程执行真实世界重放、GL 帧捕获及 FFmpeg 写入。该版本 `VideoRenderer.setup()` 按活动轨道最后时间乘 FPS/1000（取整）确定帧数。原生渲染界面仍可使用。`FFmpegWriter` 的固定参数模板以实际 `ProcessBuilder(argv)` 运行，不使用 shell；命令及参数不由任务提供，此阶段使用本地 FFmpeg、H.264/libx264、yuv420p 生成视频流；无音轨任务在校验后发布，游戏音效任务另外捕获 WAV、以视频流复制方式封装 AAC 后发布（见[音轨指南](AUDIO.md)）。当前是显卡驱动游戏画面 + CPU 编码；并不宣称 NVENC/AMF 硬编。`-i pipe:0` 通过标准输入接收真实 BGRA 帧，`-protocol_whitelist file,pipe` 防止额外输入协议，`-n` 不覆盖输出。
7. `renderVideo` 返回值、`getFramesDone()` / `getTotalFrames()` 以及 `FFmpegWriter.process.exitValue()` 均检查；外层队列另用 FFprobe 验证成片视频轨、编码、尺寸、时长与帧数。只有通过后才发布到成片目录。
8. 只调用本任务所打开 `ReplayHandler.endReplay()`。此原生方法保存并关闭**副本**、终止 ReplaySender、释放回放世界、恢复计时器、清除原生 handler。恢复原来实际的游戏主菜单、音量与调试显示状态。不会结束用户别的回放或真实世界。

## V2.0 原生界面与暂存包

`AbstractGuiOverlay.updateUserInputGui()` 在渲染叠加层时可能把其私有 `userInputGuiScreen` 安装到 MC 的 currentScreen。该内部对象由当前任务的 handler.getOverlay() 持有；1.0.2 只接受对象身份相同的叠加层实例或空界面。即使名字相同的其他 GUI 也不能授权渲染。其余 GUI 在原生客户端帧中继续运行，不通过 Director 强制关闭以触发渲染。超时或取消依法清理本任务自己的回放；不会关闭已替换的 handler 或真实游戏世界。

`FullReplaySender.hasWorldLoaded` 在 S08 初始位置包分支置位。GTNH fork 的 `com.gtnh.replaycompat.util.NullWorldGuard.hasDeferred()` 暴露尚待重新排入的网络包。1.0.2 要求真实世界、摄像机、初始位置和未暂存数据且存在后续真实 ClientTickEvent，之后才切换同步渲染。任一条件变化会重置稳定性检查。诊断仅含 GUI 类名、启动状态、时间戳与布尔标记，不打印世界坐标、网络数据或文件路径。

## 1.0.3 首帧预热与失焦

使用原生 `FullReplaySender.sendPacketsTill(int)` 分段、单调推进至原生 VideoRenderer 首段 preroll 之前，每段最多20秒回放时间，段间返回正常客户端帧和 tick。首帧位置/旋转通过原生 CameraProperties.applyToGame 应用；不触及 TimestampProperty，也不修改时间轴、不输出预热帧。最后阶段临时暂停回放时间，使客户端自然绘制帧。渲染前恢复原生速度，再交给原来的 VideoRenderer 继续其 preroll 和所有输出帧。不会强制修改区块构建器或 OpenGL 状态。无法保证镜头开始前最后不足一秒内的维度或大量地形变化都已绘制；仍需实际预览。

Angelica 2.2.53 官方二进制通过 `CeleritasWorldRenderer.getInstanceOrNull/getWorld/getRenderSectionManager` 获取当前渲染世界，验证 `getVisibleChunkCount()`（含实际几何的可见 section）、`isTerrainRenderComplete()` 和 ChunkBuilder.getBusyThreadCount()。只查询这些公开方法，不使工作线程阻塞。队列空闲、可见几何非零且后台线程无任务持续至少750ms 才进入导出。若 API 不可用，等待3秒自然帧后继续并标注视觉检查警告；若20秒仍未稳定，使用明确的警告而非声称所有网格已完整。源录制没有区块数据（例如超出录制范围）仍不可凭空恢复。

游戏 GameSettings.pauseOnLostFocus (SRG field_82881_y，实际 Angelica FlybyRunner 也采用该字段) 仅在自有回放作业中暂时置为 false；不调用保存配置的方法。无关界面出现时释放覆盖，作业结束/异常/取消/失去控制权均恢复原设置，不自动关掉用户手动打开的暂停菜单。

1.0.4 将预热与原有轨迹验证的属性 ID 统一为 `camera:position`、`camera:rotation`。新增 `tests/check_initial_pose.py`：在真实 V2.0 二进制创建原生线性插值时间轴，从发行版 Director 读取首帧属性并执行原生方法的 ReplayHandler 参数类型检查；实际移动摄像机仍需完整游戏客户端。此检查为自动构建必跑项。

## 取消与故障

原生 `VideoRenderer.cancel()` 触发 `FFmpegWriter.abort()` 和 `Pipeline.cancel()`。Director 只从 Minecraft 客户端线程发起取消：`VideoRenderer.updateForNextFrame` 内部调用正常 MC tick；忙碌分支在 FML ClientTickEvent 上报告进度并检测取消信号。信号来自本地文件队列。正常渲染过程中通常在随后的游戏帧生效；如果原生界面暂停、正在处理长时间的单个包或某驱动调用阻塞，不能保证立即生效。此时可用原生界面的取消按钮；任务会在恢复控制时丢弃取消镜头的未完成输出。

本版 `renderVideo()` 的异常路径没有覆盖所有 `setup/finish` 的 `finally`。因此遇到意外的渲染异常，尽力取消此任务自己的编码器、关闭此任务的回放和恢复音量等状态，然后标记客户端需要重启，**不继续批量启动下一镜头**。不通过强制结束整个游戏进程、改写 Minecraft 内部世界或网络对象来假装已经恢复。源回放不受影响，队列保存状态用于后续重试。

## 证据与测试边界

可重跑的 `tests/check_render_settings.py` 使用官方原 JAR 和真实 FFmpeg。验证 `RenderSettings` ABI、`CommandLine.addArguments(...)` 的参数拆分、含空格及中文的工作目录、固定编码参数，以及 24 帧 320×180 @ 24fps 1 秒 H.264 测试视频的 FFprobe 数据。测试使用合成的纯色栅格验证编码链路，**不是 Minecraft 场景渲染成功的证据**。真实时间轴编解码另由 `tests/check_fork_timeline.py` 按该版本 `SPTimeline` 和 `TimelineSerialization` 进行核验。

重新运行编码测试：

```bash
python3 tests/check_render_settings.py --replaymod-jar /path/to/Replaymod-2.5.2-GTNH-release2.0.jar --java-home /path/to/jdk17 --ffmpeg /usr/bin/ffmpeg --ffprobe /usr/bin/ffprobe
```

如果 JVM 缺少该发行包使用的 Guava/Gson/Log4j，可按需多次使用 `--extra-classpath /path/to/dependency.jar`。脚本校验原发行包 SHA-256，使用独立临时目录、成功后自动清理。

实际渲染仍要求完整 GTNH 2.9.3 客户端运行，并具备可用图形上下文与本地 FFmpeg。无头服务器/没有 GPU 上下文的机器不能代替这个流程。时间轴正确不证明真实世界内镜头美观、没有遮挡、所需区块已录入或视觉连续；必须预览真实回放结果后再定稿。

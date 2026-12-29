# 自动批量出片：不再抄 UUID

批量控制器使用本地 JSON 回执记录镜头顺序、标签、确切参数与任务 UUID。它与导演台共用同一队列，**不会启动游戏、进入服务器、自动启用队列或修改原录像**。Minecraft 客户端需运行已安装并兼容的 Director Mod，空闲于主菜单才能真实渲染。

以下命令以 PowerShell 和已设置的游戏版本目录为例。所有输入文件、回执和成片均留在本地。

## 1. 候选镜头 → 批量预览

用镜头规划器生成候选清单 `candidates.json` 和证据报告 `candidates.json.review.json`（或自己准备兼容清单）。然后运行：

```powershell
$env:CHRONICLE_INSTANCE = 'D:\Games\Example\GT New Horizons 2.9.3'
py -3 tools/batch_workflow.py start candidates.json preview.receipt.json --preview
py -3 tools/director.py arm
py -3 tools/batch_workflow.py wait preview.receipt.json --timeout 3600
py -3 tools/batch_workflow.py sheet preview.receipt.json review-sheet
```

最后打开 `review-sheet/index.html`，每一行显示实际游戏渲染视频抽取的画面、原镜头标签及对应任务。抽帧不是完整视频验收；请结合全片看片，确认穿墙、遮挡、构图、光影和动作。

- 只需要检查某几个已完成的预览时，可以使用 `sheet preview.receipt.json selected-sheet --label "01-1-123" --label "02-2-456"`；标签必须对应实际回执。默认顺序与候选清单一致。
- 每个镜头可用 `--frames 1` 至 `--frames 5` 指定抽帧数量，默认 3。
- 任何尚未提交、失败、未完成或文件与 Java 验收证明不一致的所选镜头都会阻止抽帧，避免把假视频当成功。

## 2. 选定并修正镜头 → 正式渲染

根据实际预览选择镜头。若调整机位，请先生成新的候选清单及独立预览回执再复核。对规划器原始候选清单，显式使用所选标签生成正式清单：

```powershell
py -3 tools/shots.py promote candidates.json final-plan.json --label "01-1-123" --label "02-2-456" --width 1920 --height 1080 --fps 60 --mbps 20
py -3 tools/batch_workflow.py start final-plan.json final.receipt.json --final
py -3 tools/batch_workflow.py wait final.receipt.json --timeout 7200
```

正式清单也可在导演台编辑，须确保使用正式输出设置。新的正式回执自动分配新任务，不会重用或覆盖预览文件。

如果正式清单仍使用低清预览规格（宽≤854、高≤480、码率≤3 Mbps），工具会拒绝默认提交，提醒先提升规格。仅在实际需要低清正式成片时明确加 `--allow-low-res-final`。正式批次所有镜头都必须由实际游戏另行渲染成功，才允许成片拼接。

## 3. 自动组成最终视频

```powershell
py -3 tools/batch_workflow.py assemble final.receipt.json film.mp4 --width 1920 --height 1080 --fps 60 --transition fade --fade-seconds 0.3 --review candidates.json.review.json --srt-out film.srt
```

- 默认按正式回执原顺序输出，使用硬切；`--transition fade` 是淡黑转场（0.05–2 秒）。如需改变顺序或只选择正式回执中的部分镜头，可重复传入 `--label "完整镜头标签"`，但原回执所有镜头仍需成功。
- `--review` 依据已核实事件证据自动生成中文文字字幕；会核对镜头标签、录像名称、回放时间窗口及实际片段长度。不会推断未经证实的事件因果。如果修改了回放时间窗，证据也须重新核对，不能沿用不一致的旧报告。
- 可改用 `--captions captions.json` 自定义中文文字字幕，格式示例：`[{"clip":1,"startMs":100,"endMs":1500,"text":"基地建设"}]`。镜头编号从 1 开始，时间为当前片段内的毫秒。字幕使用 MP4 文字轨（支持播放器开关），`--srt-out` 可另存 UTF-8 SRT。自动证据字幕与手动字幕二选一。
- 各镜头按播放清单中的 `render.audio` 导出，无需拆成不同批次；合成保留真实游戏音轨、对明确无音轨的镜头保留对应静音时段，全无音轨的批次不生成音轨。见[游戏音轨指南](AUDIO.md)。
- 如本地配套 FFmpeg 位于游戏实例的标准便携目录，会优先使用；亦可明确提供 `--ffmpeg "本机 ffmpeg 路径"` 与 `--ffprobe "本机 ffprobe 路径"`（不接受放在任务里的任意命令）。
- 该工作流最多 24 段，总媒体时长上限两小时，符合本地抽帧/拼接工具的资源限制。输出路径必须为新文件/新检视目录，不覆盖现有作品。

## 恢复中断与状态

```powershell
py -3 tools/batch_workflow.py status preview.receipt.json
py -3 tools/batch_workflow.py start candidates.json preview.receipt.json --preview
```

回执在第一次提交之前原子保存，包含完整参数与固定 UUID，附完整性校验和。即使控制器中途退出，重复执行**同一条 start 命令**也只会补充未进入队列的任务，绝不为已有任务创建新 UUID。若其中某个已结束但失败或中断，不会自动重跑；应先检查原因，修正后创建新的回执/清单。新回执名意味着新批次。回执旁的 .lock 文件由系统文件锁保护，正常退出或进程崩溃会释放锁；不要在运行中删除它。

`status` / `wait` 检查 Java 真实终态。有 MP4 文件但没有 Java 的成功验收、参数/大小不一致均不视为可用视频。准备拼接或抽帧还会重新使用 ffprobe 对视频轨、尺寸、时长和帧数进行核对。回执的完整性校验用于发现误改，不是防御有本地权限的人伪造文件的数字签名。

等待超时或 Ctrl+C 仅停止等待，不取消任务。启用/暂停仍由 `director.py arm` / `pause` 或导演台操作。正式成片命令不会接受预览回执，因此不会把低清候选悄悄当作正式影片。

**验证边界：** 云端对 CLI、回执幂等/中断恢复、录像隔离、顺序、模式误改、媒体验收与拒绝错误文件进行回归测试；用临时合成的 H.264 测试视频验证真实 FFmpeg 抽帧、拼接、淡黑和中文字幕轨。合成媒体测试不等于 GTNH 的完整游戏端渲染验证。

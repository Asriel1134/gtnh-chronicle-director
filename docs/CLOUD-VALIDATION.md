# 图形运行边界和本地验收

## 云端试验事实

本次工作仅在独立云端 scratch 工程开发，未打开或修改用户本机游戏。

- 云端有 Xorg、Dummy 显示驱动、xdpyinfo；无 Xvfb，无活动 DISPLAY。
- 尝试在临时目录以独立 Xauthority、1440×900 Dummy Screen、Xorg :91、`-nolisten tcp` 启动。实际失败：
  `_XSERVTransSocketOpenCOTSServer: Unable to open socket for local`、
  `Cannot establish any listening sockets`。
- 单独用 Python 创建本地 `socket(AF_UNIX, SOCK_STREAM)`，在授权的升级执行下仍返回 `PermissionError: [Errno 1] Operation not permitted`。补充临时 X11 目录无效。这是该沙箱的限制，不是 Tk、Minecraft 或 ReplayMod 的应用错误。
- 未尝试绕过限制、将图形程序连接外部显示服务、移用私有启动会话或规避 Minecraft 登录。无法从该云端运行实际 Minecraft 图形窗口/GUI、OpenGL framebuffer 导出及本机 GPU 渲染。因此编译、静态 API 校验、队列单元测试及无私人素材的 FFmpeg 测试不能替代端到端真实渲染验收。

## 真实回放的本地最小验收

用户主动执行，不安装依赖、不启动游戏、不连接服务器，也不修改原录像。需要已经安装本 Companion Mod、对应 ReplayMod Fork、本地 FFmpeg/FFprobe，并已经在游戏主菜单。暂停 Director 队列，确认其他任务均已结束。选择一个合法已关闭的回放中**已保存、时长1—15秒的预设**。在 Director 工程目录运行：

```powershell
$game = "D:\Games\GTNH" # 替换为实际的 GTNH 实例目录
py -3 tools\canary.py --instance "$game" --replay "Example.mcpr" --preset "Short-test-shot" --report "canary-review" --arm --timeout 300
```

脚本先要求最新游戏心跳显示兼容且暂停，再验证预设真实存在、自由相机/时间轨及短片时长，流式计算原录像 SHA-256，提交唯一的 640×360 / 24fps / 3Mbps GPU 渲染任务。它只在明确传入 `--arm` 后启用队列；实际 Minecraft 端仍仅主菜单允许开始。等待客户端真实成功状态，然后独立 ffprobe 校验 H.264、尺寸、时长和帧数，再核对原录像 SHA-256 未变。随后从实际输出中按解码帧序号抽取真实首、中、末帧，生成新的本地 `canary-review/index.html` 和 `report.json`。没有成功的录制结果则不生成通过报告。超时/中断仅请求取消本次验收任务并暂停队列，不保证正在进行的 GL 渲染可在任意瞬间停止；请核对实际状态。

打开 `canary-review/index.html` 和相应真实 MP4，检查选景、视角、世界区块、人物/事件、画面连续性是否正确。技术验收通过并不表示视觉验收自动通过。只有通过本步骤，才可以确认当前具体 GTNH 客户端、ReplayMod Fork、GPU/驱动、FFmpeg 和 Companion Mod 配合正常。不要在验收时并行提交其他任务，避免影响队列顺序。

如没有任何符合要求的已保存短预设，先在 ReplayMod 中手工选择已录制范围内1—15秒且包含有效摄像机/时间轨的镜头并保存预设；或者先使用精确关键帧 JSON 的独立普通 Director 任务完成同样的人工核验。

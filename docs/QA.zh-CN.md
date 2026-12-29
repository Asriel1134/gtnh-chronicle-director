# 质量验证与测试边界

## 已通过

### 真实 Java 档案、磁盘队列与媒体验收

在隔离的 Linux 临时目录执行 `tests/check_bridge.py`，以 Temurin 25 JDK 的 `javac --release 8` 编译项目的**实际** Java 源文件，没有替代生产队列。

分别运行 Temurin 8u514、17.0.21.1、Debian OpenJDK 21.0.13.1、Temurin 25.0.5.1：

- 每个运行时 118 项数据、归档、媒体与队列断言通过。覆盖非法字段、时间/分辨率/插值/数值边界、Windows 保留名称、路径逃逸、源归档 SHA-256 不变、只复制选中预设、封档标志、软链接、磁盘队列独占锁、暂停、取消、恢复、重试保留历史、重复 UUID、既有输出保护、全局编码器工具缺失时保留待处理请求且仍可取消等。最后一条由 Linux 测试切换 Media.win() 的分支验证，不声称 Windows 环境已通过实机。
- 每个运行时真实 Python CLI 的 submit/status/arm/list 与真实 Java 磁盘队列 interop 通过。
- FFmpeg 生成的标准色块 H.264 MP4 **只用于测试媒体验收**，通过真实 ffprobe 检查错误的帧率、分辨率、帧数、腐坏文件和正常输出；这些测试文件不是 Minecraft 视频。
- 测试还实际验证了渲染中取消（以完成的测试视频代替已经产生的字节）、出错或中断时不发布不完整输出以及恢复时不重复执行。

复现（官方 JDK 17/25，Linux 安装 FFmpeg 与 ffprobe）：

```bash
python tests/check_bridge.py
# 只编译测试夹具，直接验证实际发布 JAR：
python tests/check_bridge.py --release-jar dist/GTNH-Chronicle-Director-1.0.0.jar
# 可追加其他已安装运行时以执行同一组测试：
JAVA_HOME=/path/to/jdk25 python tests/check_bridge.py /path/to/jdk8/bin/java /path/to/jdk17/bin/java
```

### 真实 ReplayMod V2.0 时间轴与档案接口

实际使用 Strawxg Replaymod-For-GTNH V2.0 官方 JAR（SHA-256 为 `00d7b2ef2f7c70ca2dc0d99028f7eaaeb2787076716406cc9f23d8502cb9bb09`），官方 RFG 生成的真实 SRG Minecraft 1.7.10 二进制，再加真实 Forge 10.13.4.1614、Gson 2.2.4、Guava、Log4j、ASM、Netty。

Temurin 8u514、17.0.21.1、Debian OpenJDK 21.0.13.1、Temurin 25.0.5.1 均在 JVM 正常字节码验证模式下通过 1090 项断言：

- `SPTimeline` / `TimelineSerialization` 实际装载桥接器生成的线性、三次样条、Catmull-Rom 时间轴，再使用官方方法序列化、反序列化。
- 验证每个关键帧的 XYZ、Yaw、Pitch、Roll 与回放时间，50ms 取样、Yaw 穿越 180° 连续、时间线性不受摄像机插值类型影响。
- 调用官方手工创建位置/时间关键帧和设置插值方法，实际获得混合插值 GUI 预设（含 `interpolationFixed:null`），验证桥接器兼容。
- 在暂存区用实际 `ZipReplayFile` 读取桥接器生成的命名与显式预设归档，调用实际 `ReplayAdapter.validateTimeline` 校验每输出帧并核对总帧数；验证原关键帧合法、实际三次样条取样位置/俯仰角超界时拒绝。关闭归档 API 后源档案仍逐字节一致。
- 此测试中的录像包记录仅是未被解码的测试字节；**没有开启世界、不调用 ReplayMod renderVideo、不运行 GL/Shader，也没有声称已通过实际客户端拍片验收**。独立 JVM 的 Minecraft Log4j 配置可能提示缺少未启动的游戏 GUI appender，测试本身正常退出。

复现需要官方 RFG 构建产物与合法取得的外部 ReplayMod JAR/依赖，不应将 Minecraft/ReplayMod 第三方二进制打包进导演桥：

```bash
JAVA_HOME=/path/to/jdk25 python tests/check_fork_timeline.py \
  --release-jar dist/GTNH-Chronicle-Director-1.0.0.jar \
  --replaymod /path/to/Replaymod-2.5.2-GTNH-release2.0.jar \
  --dependency /path/to/srg_merged_minecraft.jar \
  --dependency /path/to/forge-1.7.10-10.13.4.1614-universal.jar \
  --dependency /path/to/gson-2.2.4.jar \
  --dependency /path/to/guava.jar \
  --dependency /path/to/log4j-api.jar \
  --dependency /path/to/log4j-core.jar \
  --dependency /path/to/asm-all.jar \
  --dependency /path/to/netty-all.jar \
  --java /path/to/jdk17/bin/java
```

### 最终实际发布包回归

在 SHA-256 为 `eb33a42547398132387020989eecbcc2ba354ae879b2cdf781b90d3ffead0b94` 的正式 JAR 上再次执行上述两套测试：只编译测试夹具，将已构建的正式 JAR 放在 classpath 第一位，不重新编译生产类。在 Java 8/17/21/25 四个运行时全部通过。测试前后正式包 SHA-256 一致。

## 游戏实机验收

数据与文件接口验证不能替代 GPU 实机。首次部署请先保留正常 GTNH 游戏设置及原录像，选择 1—15 秒已确认可用、相机预设有效的封档录像，在客户端主菜单暂停其他队列，再通过 `tools/canary.py` 生成低清真实验收视频。取首、中、末实际解码帧，并观看完整短片，确认相机位置、方向、光影、场景加载及退出回放恢复正常。之后再增加到多镜头预览、挑选、正式输出。具体安装和操作见主 README 及控制台文档。

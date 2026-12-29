# GTNH Chronicle Director 源码构建

Director 是独立的 GTNH 2.9.3 客户端伴随模组，不替换 Chronicle 记录器，也不把 Minecraft、Forge、ReplayMod 或 FFmpeg 重新打包进发行 JAR。

## 官方 GTNH 开发框架

- Minecraft 1.7.10 / Forge 10.13.4.1614 / MCP stable_12
- 官方 [GTNHGradle 2.0.34](https://github.com/GTNewHorizons/GTNHGradle/tree/2.0.34)，解析 [RetroFuturaGradle 2.0.6](https://github.com/GTNewHorizons/RetroFuturaGradle/tree/2.0.6)。
- Gradle Wrapper 9.7.1，发行 ZIP SHA-256 固定于 gradle/wrapper/gradle-wrapper.properties。
- Java 8 字节码（major 52）；编译需要 JDK 8，冷启动反编译需要 JDK 17，Gradle 9.7.1 及 GTNHGradle 2.0.34 使用 JDK 25。
- 模板来源为 [ExampleMod](https://github.com/GTNewHorizons/ExampleMod1.7.10/tree/bd8e4160b677466de3cfff2c4011a3806fa74942)；Blowdryer 的 LOCAL 格式检查文件为 [0.2.2 tag](https://github.com/GTNewHorizons/ExampleMod1.7.10/tree/0.2.2/gtnhShared) 原文件，没有自制编译器或映射替代。许可证位于 licenses/。
- 运行时严格锁定 Strawxg ReplayMod for GTNH V2.0 官方 JAR；代码通过反射遵照已核验的发布 ABI。若不匹配则禁用，不向服务器要求安装。

## Windows 或 Linux 构建

先准备 JDK 8/17/25，环境变量 JAVA_HOME 指向 JDK 25。Gradle 可自动下载缺少的工具链，但网络不佳时建议自行准备并明确传入路径。

Windows PowerShell:

    $env:JAVA_HOME = "C:\path\to\jdk25"
    $env:VERSION = "1.1.0"
    .\gradlew.bat --no-configuration-cache reobfJar

Linux/macOS:

    export JAVA_HOME=/path/to/jdk25
    VERSION=1.1.0 ./gradlew --no-configuration-cache reobfJar

如 Gradle 无法检测本地其他 JDK，可增加 参数（路径逗号分隔）：

    -Porg.gradle.java.installations.paths=/path/to/jdk8,/path/to/jdk17,/path/to/jdk25

也可运行 `python build_release.py`，它只调用上述官方 **reobfJar**，校验所有类文件、Mod ID、版本、JAR CRC 后复制正式 JAR 至 dist/。不得把 -dev.jar 用在游戏目录。

在官方依赖缓存已齐备时，可以加 --offline；第一次构建需要联网下载公共开发依赖，不会访问游戏账户信息或私人回放。代理若必需，使用 Gradle 文档中的 HTTP/HTTPS proxyHost、proxyPort 配置。

### 独立复核

    python build_release.py --verify dist/GTNH-Chronicle-Director-1.1.0.jar

对 Forge 1614 实际 ASM 发现及禁用状态下 ClientTickEvent 订阅分派，以及 GTNH 2.9.3 lwjgl3ify 3.1.0 内置真实 RFB 1.1.1 类加载器：

    python tests/runtime/run.py --cache /path/to/test-cache --javac /path/to/jdk25/bin/javac --java /path/to/jdk17/bin/java --java /path/to/jdk21/bin/java --java /path/to/jdk25/bin/java

首次运行运行时测试需要下载官方已固定 SHA-256 的所有测试依赖，随后可 --offline。上述测试只证明真实发布版 Forge/RFB 能读取模组注解，并在禁用状态成功调用订阅函数；没有初始化 MC、连接服务器或生成影片。用户实机验收需在已安装 ReplayMod/FFmpeg/Director 的 GTNH 2.9.3 客户端空闲主菜单提交一个预览任务，并确认成片、摄像机、回放时钟和着色器显示。这与 Java 包装层测试、回放时间轴解析测试的证据层级不同，不能互相替代。

### Optional game audio contracts (1.1.0)

CI runs the real patched MC/ReplayMod ABI test against the release JAR, a sample-by-sample mixer test, and real-FFmpeg/decode + renderer/queue integration fixtures. The diagnostic test sounds are generated locally and are not music. Run `python tests/check_audio_abi.py --release-jar <release.jar>`, `python tests/check_offline_sound_mix.py --release-jar <release.jar>` and `python tests/check_game_audio.py --release-jar <release.jar>` with JDK 17+ and FFmpeg. These are not a substitute for the [real client canary](docs/AUDIO.md) on an actual recorded, audible moment.

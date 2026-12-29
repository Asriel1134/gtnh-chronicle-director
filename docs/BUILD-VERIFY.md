# 官方构建与实际类加载验收（2026-12-28 UTC）

## 发行件

| 项目 | 值 |
|---|---|
| 正式模组 | GTNH-Chronicle-Director-1.0.0.jar |
| 大小 | 63,443 bytes |
| SHA-256 | `eb33a42547398132387020989eecbcc2ba354ae879b2cdf781b90d3ffead0b94` |
| 类文件 | 17 个，全部 Java 8 (major 52)，均位于自有包 |
| Forge 序号 | 10.13.4.1614 |
| Mod ID | chronicle_director |
| Minecraft | 1.7.10 |
| FML remote acceptance | *，不要求服务器安装 |

本发行物是实际的官方 GTNHGradle/RFG **reobfJar**，不是简单将测试类打包、不使用编译替代路径。CRC、无重复 ZIP 条目、元数据及 class major 均通过 release verifier。测试代码、开发依赖、回放、Minecraft、第三方模组、FFmpeg 均不打入正式 JAR。

### 实际工具链与固定版本摘要

新建空缓存，重新获取官方发行物，验收 SHA；以下为本次实际取得的二进制：

| 工具或依赖 | SHA-256 |
|---|---|
| GTNHGradle 2.0.34 官方 Nexus JAR | `6f6552ceadbdd7d37c13a9d6006e4a61f2c1ea5da992a32777c116c3333b6d94` |
| RetroFuturaGradle 2.0.6 官方 Nexus JAR | `71cf9b9648ab33617f40c9d96659f0de7e9fbc32d21b032bfba9826ad27ab33d` |
| Gradle 9.7.1 官方 ZIP | `acd53f1edaf02f1a8ff99879f8a34b302661a057d9b063ae9e35b552f804d20a` |
| Gradle Wrapper JAR | `7a9ce74cff467ca1bf60a4fcd9f05185acceda4d0f382434d393e17864262c5d` |
| [Temurin8u514-b01 Linux x64](https://github.com/adoptium/temurin8-binaries/releases/tag/jdk8u514-b01) | `27eda854481d20806d918b30cdd417c6bed4fd15882e24f3595dc8ae7fb5d095` |
| [Temurin17.0.21.1+2 Linux x64](https://github.com/adoptium/temurin17-binaries/releases/tag/jdk-17.0.21.1%2B2) | `0b0ac5eab6db6abaec68c9913bcddb31321e5da411c45073d520d9c125e6f7b4` |
| [Temurin25.0.5.1+2 Linux x64](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2) | `760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0` |
| Forge 1614 universal JAR | `00d1ca02192c7efb87da95552ebf247021f1e1d642f86d0a03076314def11529` |
| GTNH 2.9.3 [lwjgl3ify 3.1.0 forgePatches](https://github.com/GTNewHorizons/lwjgl3ify/releases/download/3.1.0/lwjgl3ify-3.1.0-forgePatches.jar)（实际内置 RFB 1.1.1） | `d23da7c37b2787b7b5581d40eac04df86550a053b1a850f42107115f59d75699` |
| GTNH 2.9.3 [Custom-Main-Menu 1.14.1](https://github.com/GTNewHorizons/Custom-Main-Menu/releases/download/1.14.1/custommainmenu-1.14.1.jar) | `a278b87bfa482f6e9dadfe879ae8b6fc18752fe288d786057ea72dbaab124fff` |
| [GTNH 2.9.3 pack manifest](https://github.com/GTNewHorizons/DreamAssemblerXXL/blob/5774aeded4bf6a8ac3ffe829306475e6bda8ab40/releases/manifests/2.9.3.json) 原文件 | `a5a92c3532d433d37a82c6b535f6327b9ed4076adec322d6c01a40d3ca21ab0e` |

### 官方任务实测

- Gradle 原生 tasks：成功（2m51s）
- 冷构建原生 packagePatchedMc：成功（3m36s），14 个任务全部执行。包括原生 MCP 映射、vanilla JAR 合并、官方 RFG SRG 重映射、JDK17 Fernflower 反编译、Forge/FML 311 patches、官方 generic 注入、JDK8 编译与封装。
- 原生 compileJava / processResources / jar / reobfJar：成功，正式冻结源代码生成上述 63,443 B JAR。
- 在冻结代码上通过 `jar --rerun reobfJar --rerun` 强制再次执行官方封装与重混淆：成功（21s），实际执行 2 个任务。新旧 JAR `cmp` 逐字节一致且 SHA-256 完全相同。不是仅比较 Gradle UP-TO-DATE。
- 本次官方 RFG SRG merged Minecraft SHA-256 `d253f2106b6c42cd09e68e3eb271a05bffc1063ab065ac1a7425f1586d3b5891`，recompiled MCP/Forge patched Minecraft SHA-256 `09e2e4ee7d89587ebaa13a8e0a68789f15fd1f1b68601cb63bcb161a02f721e5`。仅核验本地构建，不随模组分发。

## 实际生产 JAR 的兼容性检查

`tests/runtime/run.py` 的真实依赖加载器强制核验 SHA；测试实际正式 JAR（不重新编译待测模组，不使用假 Forge API）。实际结果：

| JDK 运行时 | 真实 Forge 1614 ASM 扫描 + 生成订阅包装器 ClientTickEvent START/END disabled dispatch | 真实 RFB 1.1.1 child classloader 的同一发现和分派 |
|---|---|---|
| 17.0.21.1 | PASS | PASS |
| 21.0.13.1 | PASS | PASS |
| 25.0.5.1 | PASS | PASS |

所有 17 个发布类文件由真正的 Forge ASMModParser 扫描并 validate；真正注解的 mod ID、版本、remote、MC 范围验证；真实 ASMEventHandler 分派禁用状态的两个 tick 相位。真实 RFB 1.1.1 的兼容加载器、child loader、无命名模块也均核验。运行时提示 CDS 因显式自定义类加载器而关闭是预期提示，不是异常退出。

## 菜单安全门核验

- pack manifest 实际固定 Custom-Main-Menu 1.14.1（CLIENT），正式 JAR 发布 digest 验证。
- 其真实字节码 `CMMEventHandler` 在 vanilla GuiMainMenu 事件调用 `config.getGUI("mainmenu")`，实际检查 `GuiCustom.guiConfig.name.equals("mainmenu")`。Director 的两处门控与它使用相同字段和名称，不接受任意 GuiCustom。
- 真实官方 RFG SRG 二进制的 `field_71441_e`（theWorld）、`field_71462_r`（currentScreen）、`field_71412_D`（mcDataDir）、`func_71410_x`（getMinecraft）、`func_71387_A`（isIntegratedServerRunning）、`func_147108_a`（displayGuiScreen）、`func_152345_ab`（isCallingFromMinecraftThread）的可见性和类型均由实际 class 文件与 stable12 映射核对。
- 额外 `tests/runtime/MenuGate.java` 构造真实的 RFG SRG GuiScreen 与正式 CMM GuiConfig/GuiCustom，调用最终 JAR 两处 gate，而非伪造同名 GUI 类。测试容器只承担 world/display 字段状态，并非一个正在运行的 Minecraft 客户端。分别测试 mainmenu 放行，options/multiplayer/pause/null 名称、普通 GUI、空 GUI 拒绝，并测试 world 非空时入口拒绝。Java17/21/25 均输出 ACTUAL_MC_CMM_MENU_GATE_PASS。未构造真实 vanilla GuiMainMenu 实例，因为其构造器需要已启动的 Minecraft 单例；vanilla 类型校验来自真实类文件。

复验上述 MenuGate 时，在已运行官方 RFG packagePatchedMc 的项目中，准备正式 JAR、官方 RFG `build/rfg/srg_merged_minecraft.jar`、固定的 CMM 生产 JAR，搭配 Gradle 实际 Minecraft 1.7.10 依赖（Forge universal、Guava、Gson、Netty、LWJGL、Authlib、Log4j、Commons、Trove4j、JInput、JUtils、Paulscode、Twitch）作为运行 classpath；将 tests/runtime/MenuGate.java 单独编译到测试目录，并用 `java -cp <该目录及classpaths> audit.MenuGate` 分别使用 JDK17/21/25。依赖不可打包进发行物。

## 不在本验收证据内的内容

上述都在隔离 JVM 中完成。没有启动真实的 GTNH 图形客户端、连接任何服务器、加载用户存档，也没有使用真实 GL shader 画面生成视频。云机器本次受限图形环境无法完成可确认的实机批处理；详见 CLOUD-VALIDATION。最终安装后必须做一次 Windows 实机端到端预览（检查摄像机位置、实际帧内容、时长、着色器和客户端返回主菜单），再把两条作业连续渲染、取消与正式成片作为实际使用验收。此前独立 ReplayMod GUI 试渲染不是本伴随模组的全端验收。

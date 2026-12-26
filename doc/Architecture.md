# MoonCat 架构导航 / Architecture

本页说明代码在哪里、从哪里开始读、改完怎么验证，细节以所链接的代码和说明为准。产品与各核心的角色见[根 README](../README.md)。

Use this guide to trace a profile from the Android UI to a running connection and find the relevant tests. The linked source notes are mostly in Chinese.

## 运行关系 / Runtime overview

1. 界面（`ui/`）经仓库类读写 `database/` 中的节点、分组和规则，订阅由 `group/` 导入。
2. 启动时，`fmt/` 根据设置与数据快照选核、规划代理链。规划通过后才分配本机端口和凭据，提交配置。运行、测速和导出从构建结果取得外核计划。
3. `bg/` 中的服务在 `:bg` 进程运行，经 `bg/proto/` 启动 libcore 里的 sing-box，并按计划启动 Xray 或插件进程。
4. sing-box 经本机 SOCKS 连接外部核心。libcore 需要的平台能力由 `moe/matsuri/nb4a/NativeInterface.kt` 回调提供。

The UI reads profiles through repositories. Configuration generation captures its inputs, selects a core for each hop and plans the chain before allocating ports. The background service runs sing-box inside MoonCatCore and launches external processes as needed. Within a plan, Xray hops share one process.

## 目录分工 / Repository layout

| 路径 | 内容 |
| --- | --- |
| [`app/`](../app/) | Android 应用，唯一的 Gradle 模块 |
| [`libcore/`](../libcore/README.md) | MoonCatCore 的 Go 模块、Android 绑定、构建和跨目录测试，产出 `app/libs/libcore.aar` |
| [`buildScript/`](../buildScript/) | 构建、下载、检查和 Golden 采集脚本，由根目录的 [`run`](../run) 调用。`./run lib core` 执行 `buildScript/lib/core.sh` |
| [`buildSrc/`](../buildSrc/)、[`gradle/`](../gradle/) | Gradle 构建逻辑、依赖版本和应用版本 |
| [`experiments/`](../experiments/) | 手动运行的核心验证工具：[core-probe](../experiments/core-probe/README.md) 探测 Xray 的真实行为，[anytls-compat](../experiments/anytls-compat/README.md) 与 mihomo 对照 AnyTLS |
| [`.github/workflows/`](../.github/workflows/) | 发版用的 libcore 构建与测试、应用检查和 APK 打包 |

`libcore/` 内嵌以下第三方代码。修改前先读对应的补丁记录。

| 路径 | 来源与补丁记录 |
| --- | --- |
| `libcore/sing-box/` | sing-box，[NEKO.md](../libcore/sing-box/NEKO.md)，补丁文件在 [`libcore/patches/`](../libcore/patches/) |
| `libcore/gomobile/` | 绑定工具 gomobile，[PATCHES.md](../libcore/gomobile/PATCHES.md) |
| `libcore/libneko/` | libneko，[PATCHES.md](../libcore/libneko/PATCHES.md) |
| `libcore/stun/` | go-stun，[PATCHES.md](../libcore/stun/PATCHES.md) |
| `libcore/procfs/` | 取自 sing-box 的本地分叉，差异写在 [procfs.go](../libcore/procfs/procfs.go) 文件头，不能整体覆盖 |

## 应用代码 / App packages

应用主包是 [`io/nekohasekai/sagernet/`](../app/src/main/java/io/nekohasekai/sagernet/)。平台回调、sing-box 配置模型和部分协议实现在 [`moe/matsuri/nb4a/`](../app/src/main/java/moe/matsuri/nb4a/)。

| 包 | 职责 | 建议先读 |
| --- | --- | --- |
| `ui/` | 列表、编辑器、设置与页面导航 | [MainActivity.kt](../app/src/main/java/io/nekohasekai/sagernet/ui/MainActivity.kt)、[ProfileSettingsActivity.kt](../app/src/main/java/io/nekohasekai/sagernet/ui/profile/ProfileSettingsActivity.kt) |
| `fmt/` | 协议数据与分享链接、核心能力与选核、代理链规划、sing-box 与外部核心的配置生成 | [ConfigBuilder.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigBuilder.kt)、[ChainPlan.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/ChainPlan.kt)、[CoreSelection.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/CoreSelection.kt)、[ProtocolHandlers.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/ProtocolHandlers.kt) |
| `fmt/` 输入与外核组装 | 采集设置和实体快照、按跳登记外核、合并配置 | [ConfigInputAndroid.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigInputAndroid.kt)、[ConfigInput.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigInput.kt)、[ExternalRunPlan.kt](../app/src/main/java/io/nekohasekai/sagernet/fmt/ExternalRunPlan.kt) |
| `group/` | 订阅下载与解析（分享链接、Clash、sing-box、WireGuard）、节点匹配和分组更新 | [GroupUpdater.kt](../app/src/main/java/io/nekohasekai/sagernet/group/GroupUpdater.kt)、[RawUpdater.kt](../app/src/main/java/io/nekohasekai/sagernet/group/RawUpdater.kt) |
| `database/` | Room 数据库与迁移、设置存储、供界面使用的仓库类、备份与恢复 | [SagerDatabase.kt](../app/src/main/java/io/nekohasekai/sagernet/database/SagerDatabase.kt)、[ProfileRepository.kt](../app/src/main/java/io/nekohasekai/sagernet/database/ProfileRepository.kt)、[DataStore.kt](../app/src/main/java/io/nekohasekai/sagernet/database/DataStore.kt) |
| `bg/` | VPN 与仅代理服务的生命周期、外部进程守护、通知、快捷开关和订阅定时更新 | [BaseService.kt](../app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt)、[VpnService.kt](../app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt) |
| `bg/proto/` | 一次运行或测速的核心实例、外部核心配置文件和流量统计 | [BoxInstance.kt](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/BoxInstance.kt)、[TrafficLooper.kt](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/TrafficLooper.kt) |
| `moe/matsuri/nb4a/` | libcore 的平台回调与系统 DNS、sing-box 配置模型、插件查找、AnyTLS / ShadowTLS / 自定义配置等协议代码，以及部分设置控件和工具函数 | [NativeInterface.kt](../app/src/main/java/moe/matsuri/nb4a/NativeInterface.kt)、[SingBoxOptions.java](../app/src/main/java/moe/matsuri/nb4a/SingBoxOptions.java) |

<a id="build-and-test"></a>

## 构建与验证 / Build and test

环境要求见[根 README](../README.md#构建)。绑定工具如何选择 SDK、设置 Go 版本和生成 AAR 见 [MoonCatCore 构建说明](../libcore/README.md#build-environment)。在仓库根目录准备以下产物，建议为绑定工具单独设置 `GOPATH` 和 `GOBIN`。

Run the three preparation commands from the repository root. Use separate `GOPATH` and `GOBIN` directories for the binding tools.

| 命令 | 作用 |
| --- | --- |
| `./run lib core` | 构建 `libcore.aar`，编译应用前必需。会在 Go 的 bin 目录安装绑定工具 |
| `./run lib assets` | 下载 geo 数据库，任何应用构建和 JVM 测试前必需 |
| `./run lib plugins` | 下载内置 Xray，打包可用的 APK 前需要 |

按改动范围选择验证命令。

| 命令 | 作用 |
| --- | --- |
| `./gradlew app:assembleOssDebug` | 构建调试包 |
| `./gradlew app:testOssDebugUnitTest` | JVM 测试，含 Golden、截图、依赖边界、核心版本、工作流规则和补丁测试包覆盖 |
| `./gradlew app:lintOssRelease` | Android lint，警告视为错误 |
| `./run lib test` | libcore 的 Go 测试，不含内嵌的 sing-box 模块 |
| `./run lib check_versions` | 核对多处固定的版本，并联网比对 sing-box 上游与补丁 |
| `./run lib govulncheck` | 扫描 Go 依赖漏洞，升级 Go 工具链、核心或依赖后运行 |
| `python3 -m unittest discover -s buildScript/tests -v` | 构建脚本测试，含 main / debug 快捷方式与包名检查，以及项目 Markdown 的相对链接和锚点检查。链接目标须在 Git 索引中 |
| `python3 -m unittest discover -s buildScript/golden -v` | Golden 脚本测试 |

完整 Go 验证需把 `NEKO_TEST_GEOIP_DB` 和 `NEKO_TEST_GEOSITE_DB` 指向 `app/src/main/assets/sing-box/` 内两库的绝对路径。libcore 与 sing-box 的竞态测试命令见 [libcore.yml](../.github/workflows/libcore.yml)。

`DependencyBoundaryTest` 从主源码对应的 JVM 类检查界面对 DAO、数据库对后台服务、纯构建对全局状态的直接引用。拆分纯构建文件时同步维护 `pureFiles`。间接调用和运行时行为仍需审查。

`WorkflowPolicyTest` 离线核对工作流触发器、runner、外部 Action 固定版本和脚本中的密钥插值。`test_shortcuts.py` 按构建配置检查目标包，并按快捷方式 ID 比对两份 XML。

The JVM suite checks direct bytecode dependencies, core versions, race package coverage and workflow policy. The Python suite checks shortcut targets and repository links. Run the Go race tests separately.

## 测试资料 / Test data

[三模式 JVM 测试](../app/src/test/java/io/nekohasekai/sagernet/golden/GoldenJvmBuildTest.kt)读取已提交的场景，对照运行、测速和导出结果。[外核接线测试](../app/src/test/java/io/nekohasekai/sagernet/golden/GoldenExternalWiringTest.kt)还会核对入站、出站、路由与本机认证。实际启动前检查是否执行，需要另查设备采集记录。

The JVM tests compare run, test and export results against the committed fixtures and check how external cores are connected. Actual startup checks require separate device evidence.

| 内容 | 说明 |
| --- | --- |
| 配置基线（Golden） | [golden/README.md](../app/src/test/resources/golden/README.md)：在模拟器上采集的配置输出，以及采集、比较方法和目录格式。有意的变化要逐项审查，不能直接覆盖基线 |
| 界面截图 | [screenshots/README.md](../app/src/test/screenshots/README.md)：截图矩阵、比较规则和重录步骤。只在 macOS arm64 上逐像素比较 |
| 序列化样本 | [kryo/README.md](../app/src/test/resources/kryo/README.md)：历史节点数据的兼容样本 |
| 数据库迁移 | [SagerDatabaseMigrationTest.kt](../app/src/test/java/io/nekohasekai/sagernet/database/SagerDatabaseMigrationTest.kt)，表结构在 [`app/schemas/`](../app/schemas/) |

配置变更按[临时采集与比较](../app/src/test/resources/golden/README.md#quick-start)验证。采集会安装调试包并写入测试数据，只对 `ANDROID_SERIAL` 指定的可丢弃模拟器运行。需要观察真实进程启动时，另看[服务实测](../app/src/test/resources/golden/README.md#measure)。

Use a disposable emulator for [Golden collection and comparison](../app/src/test/resources/golden/README.md#quick-start). [Service measurements](../app/src/test/resources/golden/README.md#measure) start the service separately. The Go race checks in CI cover both the main module and selected packages in the nested sing-box module.

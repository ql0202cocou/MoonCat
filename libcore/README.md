# MoonCatCore

[MoonCat](../README.md) 的 Go 组件在这里把 sing-box、本地扩展和 Android 平台接口编成 `libcore.aar`。目录、Go 模块和生成的 Java 包都沿用 `libcore`。当前 APK 单独打包官方 Xray，需要时由应用启动外部进程。

This directory contains the Go component of MoonCat. It packages sing-box, local extensions and Android bindings in `libcore.aar`. The app packages Xray separately and starts it on demand. See the [architecture guide](../doc/Architecture.md) for the Android side.

## 从哪里开始读 / Source map

| 路径 / Path | 用途 / Purpose |
|---|---|
| [go.mod](go.mod) 和根包 `*.go` | 依赖和 gomobile 绑定入口 / Dependencies and binding API |
| [boxapi/](boxapi/) | 流量统计和经实例拨号的 HTTP 客户端 / Traffic statistics and HTTP clients |
| [anytlscompat/](anytlscompat/README.md) | AnyTLS 兼容层，含[来源与许可](anytlscompat/NOTICE.md) / AnyTLS compatibility and provenance |
| [procfs/](procfs/procfs.go) | 从连接查 UID，保留文件头记录的本地改动 / Connection owner lookup with local changes |
| [stun.go](stun.go) | 接入[本地 go-stun 副本](stun/PATCHES.md) / STUN integration |
| [outbound_trial.go](outbound_trial.go) | 单个出站或端点的解析、构造与分类错误 / Outbound and endpoint validation |

### 三项本地替换 / Local module replacements

`go.mod` 的 `replace` 指向下列源码。更新时先阅读各目录的补丁说明。主模块与 sing-box 共用的依赖版本应一致。

| 模块 / Module | 目录 / Source | 维护记录 / Notes |
|---|---|---|
| `github.com/sagernet/sing-box` | [sing-box/](sing-box/) | [NEKO.md](sing-box/NEKO.md) 记录上游提交和[可重放补丁](patches/) |
| `golang.org/x/mobile` | [gomobile/](gomobile/) | [PATCHES.md](gomobile/PATCHES.md) 记录 Android 绑定工具的差异 |
| `github.com/matsuridayo/libneko` | [libneko/](libneko/) | [PATCHES.md](libneko/PATCHES.md) 记录本地改动 |

Each replacement has its own Go module. Check the patch notes before changing a vendored tree. Regenerate the sing-box patch after editing its source and verify that it replays against the recorded upstream commit.

<a id="build-environment"></a>

## 构建 / Build

在仓库根目录运行 [`./run lib core`](../buildScript/lib/core.sh)。[初始化](../buildScript/lib/core/init.sh)调用 [init.sh](init.sh) 安装绑定工具，[编译入口](../buildScript/lib/core/build.sh)调用 [build.sh](build.sh) 生成 `libcore/libcore.aar` 并复制到 `app/libs/libcore.aar`。[应用](../app/build.gradle.kts)从 `fileTree("libs")` 加载依赖，目录内只保留一份绑定。

Run `./run lib core` from the repository root. The script installs `gomobile-matsuri` and `gobind-matsuri`, builds the AAR here and copies it to the Android module. Use a separate checkout and isolated Go tool directories for concurrent builds.

- [绑定工具](gomobile/go.mod)依赖 `godebug gotypesalias=0`。使用 [CI](../.github/workflows/libcore.yml) 中 `go-version` 指定的完整 Go 1.26.x 版本。
- JDK 的 `javac`、`jar` 应在 `PATH` 中。设置 `ANDROID_HOME` 并安装 [env_ndk.sh](../buildScript/init/env_ndk.sh) 固定的 NDK。当前 [SDK 查找逻辑](gomobile/internal/sdkpath/sdkpath.go)在符合要求的整数平台中选择最高版本。仅有 `android-37.0` 时还需为绑定工具准备整数平台，例如 `android-36`。应用的 compileSdk 仍由 [Helpers.kt](../buildSrc/src/main/kotlin/Helpers.kt) 决定。
- [env_gobin.sh](../buildScript/init/env_gobin.sh) 优先用 `GOBIN`，否则使用首个 `GOPATH` 的 `bin`。初始化会重建 GOPATH 中的 gomobile 工具目录，编译会写入本地 `.build/`。不要提交 AAR、工具或中间文件。

Use the Go version pinned in CI, the project NDK and a JDK with `javac` and `jar` on the path. The binding tool selects the highest eligible integer SDK directory. Keep a platform such as `android-36` alongside the app's `android-37.0`.

系统 Go 较新时，在仓库根目录为当前终端选择 CI 使用的工具链，再运行构建或测试命令。
If your installed Go is newer, run this from the repository root before building or testing in the same shell.

```sh
GO_VERSION=$(grep -oE "go-version: '?[0-9.]+" .github/workflows/libcore.yml | grep -oE '[0-9][0-9.]*' | sort -u)
export GOTOOLCHAIN="go$GO_VERSION"
go version
```

[build_tags.sh](build_tags.sh) 为绑定、Go 测试和漏洞检查提供同一组标签。

| 参数 / Setting | 作用 / Purpose |
|---|---|
| `with_gvisor` | TUN 的 gVisor 与 mixed 栈 / Optional TUN stacks |
| `with_quic` | Hysteria、TUIC 等 QUIC 功能 / QUIC support |
| `with_utls` | uTLS、REALITY 客户端等 / uTLS and REALITY client support |
| `-target android/arm64,android/amd64` | `arm64-v8a` 和 `x86_64` 两种 ABI / Both Android ABIs |
| `-androidapi 21` | 绑定 API 级别，应用 minSdk 为 24 / Binding API level, separate from the app minimum |
| `-checklinkname=0` | [certs.go](certs.go) 的链接要求，Go 测试同样需要 / Linker setting shared with tests |
| `-extldflags=-Wl,-z,max-page-size=16384` | JNI 库的 16 KB 加载段对齐 / 16 KB ELF alignment |
| `-trimpath`、`-s -w` | 减少路径和调试信息。Go 构建信息仍可能包含本地替换路径 / Build metadata can still include replacement paths |

## Android 接口 / Android API

AAR 的 `classes.jar` 包含 Java 包 `go` 和 `libcore`，`jni/<ABI>/libgojni.so` 提供原生实现。改动绑定时用 `javap -public -s` 核对类与描述符，用 NDK 的 `llvm-readelf -lW` 检查两个 ABI 的 LOAD 段，再在设备上确认装载和 `Libcore.versionBox()`。

The app initializes the Go runtime through `libcore.Libcore`. Public Java signatures, native library alignment and actual device loading are separate checks.

| 调用方向 / Direction | 代码与职责 / Entry points |
|---|---|
| Android → Go | [SagerNet.kt](../app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt) 调用 `initCore`。应用经 `newSingBoxInstance`、`urlTest` 和 `trialSingBoxOutbound` 创建实例、测速和试建 |
| Go → Android | [platform_java.go](platform_java.go) 的 `BoxPlatformInterface` 和 `NB4AInterface` 由 [NativeInterface.kt](../app/src/main/java/moe/matsuri/nb4a/NativeInterface.kt) 实现，处理 TUN、套接字保护、网络状态、资源和选择器回调 |
| DNS | [BoxInstance.kt](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/BoxInstance.kt) 传入 [LocalResolverImpl](../app/src/main/java/moe/matsuri/nb4a/net/LocalResolverImpl.kt)。[dns_box.go](dns_box.go) 的 `LocalDNSTransport` 和 `ExchangeContext` 传递请求、取消与结果 |

## 测试与跨目录依赖 / Tests across modules

在仓库根目录准备 Geo 数据，再把两个绝对路径传给测试。Run from the repository root with both Geo databases available.

```bash
./run lib assets
NEKO_TEST_GEOIP_DB="$PWD/app/src/main/assets/sing-box/geoip.db" \
NEKO_TEST_GEOSITE_DB="$PWD/app/src/main/assets/sing-box/geosite.db" \
  ./run lib test
./run lib check_versions
```

- [test.sh](../buildScript/lib/test.sh) 运行主模块的 Go 测试。未指定数据库时，依赖它们的测试会跳过。真实 mihomo 对照见[独立说明](../experiments/anytls-compat/README.md)。
- [golden_config_init_test.go](golden_config_init_test.go) 的 `TestGoldenConfigsInitialize` 和 [outbound_trial_test.go](outbound_trial_test.go) 的 `TestTrialGoldenOutbounds` 读取 [Android 三模式样例](../app/src/test/resources/golden/scenarios/)中的运行与测速配置。`TestTrialCorpus` 读取 [JVM 试建语料](../app/src/test/resources/golden-jvm/singbox-trial-corpus.json)。
- [版本检查](../buildScript/lib/check_versions.sh)联网核对补丁、依赖和工具链。[升级检查](../buildScript/lib/check_core_releases.sh)和 [Golden 采集](../buildScript/golden/collect.sh)读取 sing-box 版本。Go 工具链、内核或依赖改变后用 [漏洞检查](../buildScript/lib/govulncheck.sh)覆盖两种 ABI。
- `./run lib test` 不含嵌套模块和竞态检查。[CI](../.github/workflows/libcore.yml)另跑 libcore 和 sing-box 的两组 `go test -race`，后者使用 `with_utls`。补丁新增回归测试时同步维护包清单。

The main Go tests read Android fixtures. CI runs separate race tests for the main module and selected packages in the nested sing-box module. The Kotlin tests below check Go sources, the current patch and CI configuration.

| Kotlin 测试 / Test | 核对范围 / Coverage |
|---|---|
| [CoreCapabilitiesTest](../app/src/test/java/io/nekohasekai/sagernet/fmt/CoreCapabilitiesTest.kt) | [核心表](../README.md#内置核心)的上游版本、[补丁版](sing-box/constant/version.go)、[uTLS](go.mod) 和 [Xray](../buildScript/lib/plugins.sh)，以及[取值名单的依赖版本](sing-box/go.mod) |
| `SingBoxPatchTest` | [当前补丁](sing-box/NEKO.md#current-base)与版本脚本一致。核对补丁涉及的测试包是否在 [CI](../.github/workflows/libcore.yml) 的 sing-box 竞态命令中，包括 `/...` 递归范围 |
| [SingBoxTrialCategoryWireTest](../app/src/test/java/io/nekohasekai/sagernet/fmt/SingBoxTrialCategoryWireTest.kt) | [试建错误类别与路径](outbound_trial.go) |
| [AnyTLSCompatFingerprintWireTest](../app/src/test/java/io/nekohasekai/sagernet/fmt/AnyTLSCompatFingerprintWireTest.kt) | [指纹与 ECH 名单](anytlscompat/fingerprint.go) |

[许可 / License](LICENSE) · [项目架构 / Architecture](../doc/Architecture.md)

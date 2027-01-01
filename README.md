# MoonCat

MoonCat 是支持 VPN 和仅代理模式的 Android 客户端。项目采用 AI 辅助开发，旨在为开发者提供轻量、可扩展的网络代理工具。

MoonCat is an Android proxy client with VPN and proxy-only modes. It manages profiles, subscriptions and routing rules.

[下载 / Download](https://github.com/ql0202cocou/MoonCat/releases) · [架构 / Architecture](doc/Architecture.md) · [构建与测试 / Build and test](doc/Architecture.md#build-and-test)

## 下载与系统要求

* Android 7.0（API 24）及以上，支持 arm64-v8a 和 x86_64。
* 前往[发布页](https://github.com/ql0202cocou/MoonCat/releases)下载通用 APK。
* 版本号带 `-a` 或 `-b` 后缀的是预览版。

Download the universal APK from Releases. It supports Android 7.0 (API 24) and later on `arm64-v8a` and `x86_64`. Versions containing `-a` or `-b` are previews.

## 界面与导航

* 底部提供配置、分组、路由、设置四个入口，支持点击或按住左右拖选；松手切换，拖出导航栏松手则取消。
* 设置分为七个分类，返回首页时恢复原滚动位置，连续切换分类后也会保留。
* 页面采用不透明的左右平移，进入分类与返回方向相反；支持从右向左布局，并遵循系统动画时长设置。

Use the bottom bar to switch between profiles, groups, routes and settings. Tap a destination or drag and release to select it. The app respects system animation settings and supports right-to-left layouts.

## 代理协议与订阅

支持 SOCKS（4/4a/5）、HTTP(S)、SSH、Shadowsocks、VMess、VLESS、Trojan、AnyTLS、ShadowTLS、TUIC、Hysteria 1/2 和 WireGuard。

MoonCat supports SOCKS4, SOCKS4a, SOCKS5, HTTP(S), SSH, Shadowsocks, VMess, VLESS, Trojan, AnyTLS, ShadowTLS, TUIC, Hysteria 1 and 2, and WireGuard.

Trojan-Go、NaïveProxy、Mieru 分别需要安装 `trojan-go-plugin`、`naive-plugin`、`mieru-plugin`；Hysteria 1 的 faketcp / wechat-video 模式也需要外部插件。

支持 Shadowsocks、ClashMeta、v2rayN 等常见订阅格式及 sing-box 出站。仅导入节点，忽略分流规则等其他配置。

Import profiles from Shadowsocks, ClashMeta and v2rayN subscriptions or sing-box outbound definitions. Routing rules are managed separately. Trojan-Go, NaïveProxy, Mieru and the faketcp and wechat-video modes of Hysteria 1 require external plugins.

支持直接导入 sing-box `masque-client` 节点，也可从订阅的 `endpoints` 列表提取。已有单节点无需重新导入。构建时自动将旧字段 `capsule_include_context_id` 取反转换为 `disable_capsule_context_id`，默认开启 `on_demand`，未被选中或其他规则引用的节点不会主动连接。显式设置 `on_demand: false` 可保持常连。完整自定义配置直接交给内核，使用旧字段的请手动改名并取反。

Import a sing-box `masque-client` profile directly or from the `endpoints` list in a subscription. Existing single profiles work without reimporting. MoonCat converts the legacy `capsule_include_context_id` flag to the inverse `disable_capsule_context_id` value at build time. Profiles default to `on_demand: true` so unused selector members stay disconnected. Set `on_demand: false` to keep a connection open. Full custom configurations pass directly to the core. Rename and invert the old flag manually in those configurations.

## 内置核心

MoonCat 负责 Android 界面、数据管理、配置生成和服务生命周期。**MoonCatCore** 是仓库内的 [Go 组件](libcore/)，将 sing-box 和本地扩展编译为 `libcore.aar`。当前 APK 另带官方 Xray 可执行文件。需要 Xray 时，客户端按运行计划启动独立进程，sing-box 经本机 SOCKS 与它连接。

MoonCat manages the Android UI, data, configuration and service lifecycle. **MoonCatCore** builds sing-box and local extensions into `libcore.aar`. The APK also bundles the official Xray executable. When needed, the app starts Xray in a separate process and sing-box connects to it over local SOCKS.

| 核心 / Core | 版本 / Version | 用途 / Role |
| --- | --- | --- |
| [sing-box](https://github.com/SagerNet/sing-box) | v1.15.0-beta.8（本仓库补丁 1.15.0-beta.8-neko-1），uTLS v1.9.0-alpha.1 | 负责 TUN、路由、DNS、多数协议及全部 AnyTLS 节点。 Handles TUN, routing, DNS, most protocols and all AnyTLS profiles. |
| [Xray-core](https://github.com/XTLS/Xray-core) | v26.12.31 | XHTTP 必需，自动选核时优先处理 REALITY 或 `mldsa65Verify`。 Required for XHTTP and preferred for REALITY or `mldsa65Verify`. |

VMess、VLESS 和 Trojan 支持手动指定核心。所选核心不支持节点设置时，应用会列出冲突字段，不会自动切换核心。

For VMess, VLESS and Trojan, you can select a core manually. If your settings conflict with that choice, MoonCat lists the fields that need attention and keeps your selection.

MoonCat 使用随包的 Xray，避免旧版外部插件误读新版配置。Mux.Cool 仅适用于 VMess 和 VLESS。原来使用 Trojan + Mux.Cool 的节点需要手动关闭多路复用。Xray 会把 ID 末尾的 `:` 加四位十六进制数解释为路由后缀，sing-box 则按完整 ID 处理。遇到这种 ID 时，请按服务端设置明确选择核心。

MoonCat uses the bundled Xray to keep the configuration format compatible. Mux.Cool is available for VMess and VLESS. For existing Trojan profiles using Mux.Cool, turn off multiplexing manually. Xray interprets a trailing colon and four hexadecimal digits as a route suffix, while sing-box uses the entire ID. Select the core that matches your server for these IDs.

AnyTLS 支持整证书固定、独立证书信任策略、uTLS 和 ECH。升级迁移、分享链接、订阅更新及导出限制见 [AnyTLS 支持说明](libcore/anytlscompat/README.md)。

AnyTLS supports whole-certificate pinning, separate trust policies, uTLS and ECH. See [AnyTLS compatibility](libcore/anytlscompat/README.md) for migration, sharing and export limits.

## 构建

构建环境 / Build requirements

* JDK 17 及以上。
* Android SDK 平台 37、构建工具 36.0.0，通过 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 指定路径。
* 另装一个目录名为整数的 SDK 平台，例如 `android-36`，供绑定工具使用。
* NDK 25.0.8775105。
* Go 1.26.x。使用 [CI](.github/workflows/libcore.yml) 固定的补丁版本。系统 Go 较新时，先按 [MoonCatCore 构建说明](libcore/README.md#build-environment)选择工具链。

Use JDK 17 or later, Android SDK 37, Build Tools 36.0.0, NDK 25.0.8775105 and the [Go 1.26.x toolchain pinned in CI](libcore/README.md#build-environment). Keep an integer SDK platform such as `android-36` alongside `android-37.0` for the binding tool. Set `ANDROID_HOME` to your SDK directory.

在仓库根目录依次运行以下命令。Run these commands from the repository root.

```bash
./run lib core      # 构建 libcore.aar
./run lib assets    # 下载地理数据库
./run lib plugins   # 下载 Xray 核心
./gradlew app:assembleOssRelease
```

未配置签名时生成未签名的 APK。 Without signing configuration, the release APK is unsigned.

## 开发与测试 / Development and tests

从[代码导航](doc/Architecture.md)查找各模块入口。按[验证说明](doc/Architecture.md#build-and-test)选择对应的 JVM、Go 和脚本测试。

Start with the [code map](doc/Architecture.md) and [verification commands](doc/Architecture.md#build-and-test). Read the test guides for [配置基线 / Golden files](app/src/test/resources/golden/README.md), [截图 / Screenshots](app/src/test/screenshots/README.md), [序列化兼容 / Kryo compatibility](app/src/test/resources/kryo/README.md) and [核心对照 / Core probes](experiments/core-probe/README.md).

## 致谢与许可 / Credits and licensing

* 核心：[SagerNet/sing-box](https://github.com/SagerNet/sing-box)、[XTLS/Xray-core](https://github.com/XTLS/Xray-core)。
* Android 界面：[shadowsocks/shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android)、[SagerNet/SagerNet](https://github.com/SagerNet/SagerNet)。
* 网页仪表板：[Yacd-meta](https://github.com/MetaCubeX/Yacd-meta)。
* [作者与贡献者 / Authors](AUTHORS) · [许可证 / License](LICENSE)

应用、快捷设置磁贴和通知图标取自 [Flaticon](https://www.flaticon.com/) 上 juicy_fish 的黑猫图标：[Black cat icons created by juicy_fish - Flaticon](https://www.flaticon.com/free-icons/black-cat)（应用图标用[手绘版](https://www.flaticon.com/free-icon/black-cat_8592304)，状态栏与磁贴用[线框版](https://www.flaticon.com/free-icon/black-cat_8592333)，缩放并略加粗线条）。这些图标按 [Flaticon 许可](https://www.flaticon.com/legal)使用、须署名，版权归原作者，不随本仓库的 GPL-3.0 授权；仓库其余部分按 [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0) 发布。

The app, Quick Settings tile and notification icons use black cat artwork by [juicy_fish on Flaticon](https://www.flaticon.com/free-icons/black-cat). The Flaticon license applies to that artwork. See [LICENSE](LICENSE) for the project license.

## 项目来源

本项目基于 [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid)，上游长时间不维护后由本人 fork 后独立维护的一个小众分支，未在 GitHub 上建立派生仓库关联。

MoonCat is maintained independently of MatsuriDayo/NekoBoxForAndroid. Names such as `nb4a`, `neko` and `sagernet` remain in package names, file paths and compatibility formats.

## 写在最后
* 本项目主要解决一个矛盾：自建用户更加倾向于 xray-core 和 sing-box，但是代理服务商有意规避 xray-core、sing-box 生态，导致很多客户端不能同时兼容 xray-core 和 sing-box，我创建本项目主要是给自己多了一个在手机上的备用网络加速方案。
* 本项目诞生后主要目的是：这是维护者自己使用的项目，目的是方便在手机上加速访问 GitHub、OpenRouter、Hugging Face 等开发者服务网络访问速度，维护者并不打算推广本项目做成要超过多少多少 star 的项目，维护者也不准备在本应用内加入广告。
* 当这个工具满足维护者自己的使用需求时，维护者不想在本项目中投入太多精力，这种工具能用就差不多就得了，很多事很多风险维护者并不想卷入其中。
* 想要 fork 本项目的开发者请注意：建议去上游 `MatsuriDayo/NekoBoxForAndroid` 处 fork。由于本人全程使用了 AI Coding 开发后直接推送，从不审计本仓库代码，整个仓库全凭 Agent 心情，我还是建议从上游仓库中获得源码。

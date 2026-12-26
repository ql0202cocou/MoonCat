# AnyTLS 兼容对照 / AnyTLS compatibility oracle

[兼容实现](../../libcore/anytlscompat/README.md)由 libcore 注册，供运行、测速和试建共用。本目录提供真实 mihomo 对照的[启动脚本](run.sh)。协议语义与依赖来源见[来源与许可](../../libcore/anytlscompat/NOTICE.md)。

The [implementation](../../libcore/anytlscompat/README.md) lives in libcore. This directory provides the [runner](run.sh) for comparisons against a real mihomo binary. See [provenance and licensing](../../libcore/anytlscompat/NOTICE.md).

| 验证范围 / Scope | 如何判读 / Evidence |
| --- | --- |
| 常规回归 / Local regression | `./run lib test` 在缺少 `MIHOMO_BIN` 时跳过需要真实对端的用例。 A passing local run can include skipped interop cases. |
| 真实对照 / Interoperability | `run.sh` 要求提供 mihomo **v1.19.33**，运行 `./anytlscompat/...`。 The runner requires the pinned binary and exercises the compatibility packages. |
| 注册与运行 / Integration | libcore 根包另测注册、启动、测速、分组 DNS 和试建。 The root package uses the same build tags as the AAR. |

## 真实对照 / Run with mihomo

从仓库根目录执行。用官方发布资产的 SHA-256 核对本机 mihomo，将下方示例替换为二进制的绝对路径。
[运行脚本](run.sh)默认使用 [CI](../../.github/workflows/libcore.yml) 固定的 Go 补丁版本。如果已设置 `GOTOOLCHAIN`，请先[核对工具链](../../libcore/README.md#build-environment)。
服务只监听回环地址，测试期间生成并清理临时证书、私钥和配置。拒绝场景包含重试等待，全套约需数分钟。

Run from the repository root. Verify the native mihomo binary against the official asset SHA-256 and replace the path below.
The runner defaults to the Go patch version pinned in CI and respects an existing `GOTOOLCHAIN`. Fixtures bind to loopback and clean up temporary PKI and configurations.

```sh
export MIHOMO_BIN=/absolute/path/to/mihomo
sh experiments/anytls-compat/run.sh
sh experiments/anytls-compat/run.sh -race \
  -run 'Test(MihomoServerInterop|ConcurrentClose|CancelDuringAuthenticationWrite|ControlledDialDNSAndScope|ECHRefreshAndRecovery|HandshakeCancellation)$'
```

## 根包集成 / Test libcore integration

同一终端中保留 `MIHOMO_BIN`，按[构建说明](../../libcore/README.md#build-environment)选择 Go 版本。
`TestCompatibility*` 覆盖注册和运行，`TestTrial*` 复用出站试建用例。设置 `REQUIRE_MIHOMO=1` 让需要真实对端的用例缺少二进制时明确失败。

Keep `MIHOMO_BIN` set and select the [CI toolchain](../../libcore/README.md#build-environment) in the same shell. The following command runs the root package separately and requires mihomo for the interop cases.

```sh
(
  cd libcore || exit 1
  . ./build_tags.sh
  REQUIRE_MIHOMO=1 go test -race -tags "$LIBCORE_BUILD_TAGS" \
    -ldflags=-checklinkname=0 -run 'Test(Compatibility|Trial(ValidInputsPass|BadInputsClassified|ConcurrentCalls))' .
)
```

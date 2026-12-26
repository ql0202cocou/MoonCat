#!/bin/bash

# libcore 的 Go 构建标签：build.sh（gomobile 出 AAR）与 buildScript/lib/test.sh（go test）共用这一份，
# 测试与 AAR 编进同样的功能，两处不各抄一份。由调用方 source（工作目录为 libcore/）。
# sing-box 1.15 起，with_gvisor 只影响 TUN 的 gvisor / mixed 栈，WireGuard 不再依赖它。
# 应用默认使用 sing-tun 自带的栈，保留此标签供用户显式选择「gVisor（旧）」。
LIBCORE_BUILD_TAGS='with_gvisor,with_quic,with_utls'

#!/bin/bash

# libcore 的 Go 构建标签：build.sh（gomobile 出 AAR）与 buildScript/lib/test.sh（go test）共用这一份，
# 测试与 AAR 编进同样的功能，两处不各抄一份。由调用方 source（工作目录为 libcore/）。
# with_gvisor 从 sing-box 1.15 起只管 TUN 的 gvisor / mixed 协议栈（应用默认用 sing-tun 自带的栈，gvisor 在 1.9.5 测试版里留作退路），WireGuard 不再用它
LIBCORE_BUILD_TAGS='with_gvisor,with_quic,with_utls'

# AnyTLS 内部兼容实现 / Internal AnyTLS implementation

AnyTLS 统一由 sing-box 承载。运行、测速和试建默认使用兼容出站 `neko-anytls`。
只有自定义出站 JSON 和节点设置满足[原生覆写条件][native]时，才使用原生出站 `anytls`。

数据库 v11 曾一次性重置全部 AnyTLS 核心；v12 再把移除 mihomo 前的手动 `core=3` 恢复为自动。
迁移保留独立证书策略、节点材料、流量与链式引用。仍指向旧 mihomo 本地 SOCKS 跳的覆写会明确拒绝，需删除或改写，不会静默改挂到协议出站。
Kryo v5 记录证书策略来源。订阅跟随发布方明确给出的策略，用户手动选择优先。历史 v4 记录来源不明时，遇到显式策略冲突会停止刷新。
AnyTLSBean v4 新增 certificatePolicy；旧 v3 的 compatibilityTest 仅用于识别历史测试节点的固定策略，不再提供测试入口。
旧私有类型 `neko-anytls-compat-experiment` 仍可读取；新生成的配置只使用正式名称。

Sing-box handles all AnyTLS profiles. Runtime, URL tests and trial builds default to `neko-anytls`.
They use the native `anytls` outbound only when the profile settings and custom outbound JSON meet the
[native override conditions][native].

Database v12 resets the former manual mihomo choice to automatic for AnyTLS profiles, preserving
certificate policy, parameters, traffic and references. Overrides targeting the old local SOCKS hop
are rejected until removed or rewritten. Kryo v5 records policy provenance and subscription updates
preserve local edits. AnyTLSBean v4 added `certificatePolicy`. The v3 marker identifies former test
profiles' pinning policy. The old private type remains readable as an alias.

[native]: ../../app/src/main/java/moe/matsuri/nb4a/proxy/anytls/AnyTLSFmt.kt

## 行为 / Behavior

- 新节点默认固定策略：显式整证书 SHA-256 优先，否则 PEM 的第一张证书换算为固定值。叶子命中不再检查域名或有效期；
  非叶子命中仍验证证书链、域名与时间；错误固定不能被 insecure 绕过，与 mihomo v1.19.33 对照。
- 旧原生 sing-box 节点保留信任策略：PEM 全部加入独立根池并替换默认根池，继续校验证书链、域名与有效期；
  服务端无需发送根证书。insecure 的原有含义不变；显式证书指纹仍优先。旧 mihomo 与测试节点保留固定策略。
- 未指定信任证书或固定时使用应用 CertificateStore（缺省为系统根），不内置 mihomo CA 集合；不声称默认信任集合完全相同。
- 独立信任策略始终由 sing-box 承载，不会因字段组合而静默换成固定策略。
- 兼容出站的[指纹名称映射与随机权重](fingerprint.go)取自 mihomo v1.19.33，实际模板由 [go.mod](../go.mod) 固定的 MetaCubeX uTLS 提供。
  保留四个明确拒绝的指纹名，未知名字也拒绝。
  ECH 只开放标准 TLS、chrome、firefox、chrome120、firefox120，拒绝 random 等未经确定支持的组合。
- ECH 自动查询使用 sing-box DNSRouter 与节点的 domain_resolver（含分组 DNS）；没有进程级备用解析器。
  每个新会话重新查询，缓存归 DNSRouter；握手必须实际接受 ECH，失败关闭连接、不降级。
- TCP 和 UoT v2 共用受控 sing-box dialer；detour、网络接口保护和生命周期由既有框架负责。
  构造/trial 不启动会话或拨号；Scope 初始化时启动会话，关闭覆盖拨号、TLS、认证写入和复用连接。
- 固定策略支持普通链接，信任策略及本地 SOCKS 覆写通过 `sn://anytls-v2?` 分享，旧版会拒绝该类型；备份保存独立策略。节点自定义 JSON 与其他内部出站一样参与 trial，未知字段或无效配置会拒绝。
- 信任策略节点可通过原生覆写保留 sing-box 的会话、TLS 和导出行为。固定策略节点只有在未配置固定材料、uTLS 和 ECH 时才可能使用原生覆写。
  显式整证书固定、固定策略的 PEM、兼容出站专用指纹和私有 TLS 字段均由兼容实现处理。
- 使用私有出站的配置不能作为通用 sing-box 配置导出；mihomo 移除后不再提供替代导出路径。
  该限制会拒绝整个导出，包括 AnyTLS 出现在规则目标或其链中时；不会靠删除规则生成一份成功结果。
- 显式 ALPN 写入实际 ClientHello。未填写时使用模板的协议列表。标准 TLS 与 uTLS 握手的默认时限都是 15 秒，并响应调用方更早的取消。

New profiles default to pinning. Explicit whole-certificate SHA-256 takes priority over the first PEM certificate.
Leaf pins accept directly; non-leaf pins still validate the chain, name and time. Insecure never bypasses a pin mismatch.
Former native sing-box profiles retain trust policy: all PEM certificates replace the default root pool, preserving chain,
hostname and validity checks without requiring the server to send its root. Existing insecure behavior is preserved;
explicit fingerprints still take priority. Former mihomo and test profiles retain pinning. Without custom roots
or a pin, the app certificate store supplies trust. Its contents may differ from mihomo’s bundled CA set.
The compatibility outbound takes its [fingerprint mapping and random weights](fingerprint.go) from mihomo v1.19.33.
The MetaCubeX uTLS version pinned in [go.mod](../go.mod) supplies the templates.
ECH requires acceptance and uses the controlled DNS router, including group DNS. Only the five verified TLS
profile choices above are exposed with ECH. An explicit ALPN list overrides the template on the wire. Both TLS paths use a 15-second handshake timeout and honor earlier caller cancellation.
Trust-policy profiles and local SOCKS overrides use the versioned `sn://anytls-v2?` share type. Older versions reject this type. Ordinary pinning profiles support standard links. Backups preserve both policies.
Trial builds validate profile JSON overrides. Trust-policy profiles can use native overrides to preserve
sing-box's session, TLS and export behavior. Pinning-policy profiles can use native overrides only without
pinning material, uTLS or ECH. Whole-certificate pins, compatibility-only fingerprints and private TLS fields
require the compatibility implementation.
Native configurations can be exported. The private extension rejects portable export. Migration does not
remove security fields or relax fingerprint validation.
An unsupported export fails as a whole, including when AnyTLS appears in a rule target or its chain; rules are never dropped to bypass this restriction.

## 验证与边界 / Verification and limits

`box_anytls_compat_test.go` 覆盖正式注册后的 trial、启动、detour、UrlTest、固定拒绝及分组 DNS，
实际 mihomo 由 MIHOMO_BIN 注入。此包还有双向互通、UoT、填充、复用、证书差分、ClientHello 结构、
ECH 和取消/并发关闭测试；入口见 [对照脚本](../../experiments/anytls-compat/README.md)。
`boxadapter/certificate_policy_test.go` 还以旧 sing-box TLS 为对照，验证域名不匹配、过期叶子、未发送根证书、
多个自定义根和 insecure；覆盖标准 TLS、Chrome 与 Firefox uTLS。

The registered integration tests exercise trial, startup, detour, URL testing, pin rejection and group DNS.
Package tests additionally cover bidirectional interoperability, UoT, padding, session reuse, certificate policy,
ClientHello structure, ECH and cancellation. A real mihomo binary is required for the oracle cases.
Trust-policy tests compare against native sing-box TLS for hostname mismatch, expired leaves, roots omitted by the server,
multiple custom roots and insecure mode, using standard TLS and Chrome/Firefox uTLS.

客户端证书、ShadowTLS/Restls/JLS 包装和文件重载不在本次支持范围；trial 仅检查 ECH 容器边界，
密码学参数由握手完整验证。Android AAR 构建和模拟器验证不代表所有真机或供应商节点都已覆盖。

Client certificates, ShadowTLS/Restls/JLS wrappers and file reloads are outside this integration. Trial validates
ECH container boundaries; the handshake validates cryptographic parameters. Android builds and emulator checks
do not establish coverage of every device or provider. [来源与许可 / Licensing](NOTICE.md).

package io.nekohasekai.sagernet.group

import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.filterValidEndpoint
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1Json
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2Json
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteriaPorts
import io.nekohasekai.sagernet.fmt.hysteria.toSingBoxPorts
import io.nekohasekai.sagernet.fmt.requireValidEndpoint
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.ktx.*
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.config.ConfigBean.MASQUE_CLIENT
import org.json.JSONArray
import org.json.JSONObject

internal class InvalidSubscriptionSection(section: String) :
    IllegalArgumentException("Expected an array for $section")

internal fun JSONObject.singBoxOutbound(label: String? = getStr("tag")) = ConfigBean().apply {
    type = 1
    config = toStringPretty()
    name = label
}

// sing-quic 用冒号分隔跳端口范围，右端省略时取 65535。只接受十进制数字，不展开端口列表。
private val hoppingRange = Regex("([0-9]+):([0-9]*)")

private fun validHysteriaRange(value: Any?): Boolean {
    val range = hoppingRange.matchEntire(value as? String ?: return false) ?: return false
    val first = range.groupValues[1].toIntOrNull() ?: return false
    val last = range.groupValues[2].ifEmpty { "65535" }.toIntOrNull() ?: return false
    return first in 1..65535 && last in first..65535
}

// 原始出站也接受旧协议节点的单端口、连字符区间和逗号列表。保留合法的开放区间和原有的单值形式，
// 任意一项损坏时拒绝整个节点，不能让协议解析器兜底到 443 或只留下部分端口。
private fun JSONObject.normalizeHysteriaRanges(): Boolean {
    val ports = opt("server_ports")
    val placeholder = opt("server_port") == 0
    if (ports == null || ports === JSONObject.NULL) {
        // 有效单端口允许显式空范围，保留旧行的 JSON 空值和匹配键。
        require(!placeholder && (ports == null || has("server_port"))) { "Missing Hysteria port" }
        return false
    }
    val ranges = ArrayList<String>()
    var changed = false
    var hasRange = false
    fun add(value: Any?) {
        require(value is String) { "Invalid Hysteria port range" }
        for (item in value.split(',')) {
            val part = item.trim()
            if (':' in part || '-' in part) hasRange = true
            if (validHysteriaRange(part)) {
                ranges += part
                if (part != value) changed = true
            } else {
                ranges += parseHysteriaPorts(part).toSingBoxPorts()
                changed = true
            }
        }
    }
    if (ports is JSONArray) {
        require(ports.length() > 0 || has("server_port")) { "Missing Hysteria port" }
        for (index in 0 until ports.length()) add(ports.opt(index))
    } else add(ports)
    // 完整校验所有项后才移除零占位。空列表或仅有裸单端口不能使零端口合法化。
    if (placeholder) {
        require(hasRange) { "Missing Hysteria port range" }
        remove("server_port")
    }
    if (changed) put("server_ports", if (ports is String && ranges.size == 1) ranges.single() else JSONArray(ranges))
    return changed || placeholder
}

// 历史行或手写出站可能并非合法 JSON，无法确认时维持原文比较。
internal fun ConfigBean.normalizedHysteriaConfig(): String? {
    val raw = config ?: return null
    if (type != 1 || !raw.contains("\"server_ports\"")) return null
    return runCatching {
        val node = JSONObject(raw)
        if (node.getStr("type") == "hysteria2" && node.isNull("realm") && node.normalizeHysteriaRanges()) {
            node.toString()
        } else null
    }.getOrNull()
}

// 出站的显示名：sing-box 写 tag，旧订阅写 remarks。
private fun JSONObject.outboundLabel() = getStr("tag") ?: getStr("remarks")

// remarks 只用来取名，不进出站配置。
private fun JSONObject.copyWithoutRemarks() =
    JSONObject(this, keys().asSequence().toList().toTypedArray()).apply { remove("remarks") }

// 只在副本上归一化旧订阅写法。JSONObject.getInt 会截断小数和溢出的 Long，不能用于这一步。
private fun JSONObject.normalizedOutbound(): JSONObject {
    val copy = copyWithoutRemarks()
    if (has("server_port")) {
        val port = opt("server_port")?.toString()?.toIntOrNull()
        // 仅 Hysteria2 允许暂留零占位，交给 normalizeHysteriaRanges 核对跳端口。
        require(port != null && (port in 1..65535 || port == 0 && getStr("type") == "hysteria2")) {
            "Invalid outbound port"
        }
        copy.put("server_port", port)
    }
    if (getStr("type") == "shadowsocks" && getStr("plugin") == "none") {
        copy.remove("plugin")
        copy.remove("plugin_opts")
    }
    return copy
}

private fun JSONObject.masqueClient(): ConfigBean {
    require(isServerAddress(getStr("server").orEmpty()) && has("server_port")) { "Invalid MASQUE endpoint" }
    return normalizedOutbound().singBoxOutbound(outboundLabel())
}

private val simpleShadowsocksKeys = setOf(
    "type", "tag", "server", "server_port", "method", "password", "plugin", "plugin_opts",
)

// 仅普通字段可由协议节点无损表达。未知选项也走原始出站，防止分享或构建时悄悄丢失。
private fun JSONObject.typedShadowsocks(): AbstractBean {
    val node = normalizedOutbound()
    val bean = node.parseShadowsocks()
    bean.requireValidEndpoint()
    val label = outboundLabel()
    val plugin = node.getStr("plugin")
    if (node.keys().asSequence().any { it !in simpleShadowsocksKeys } ||
        listOf("password", "plugin", "plugin_opts").any { node.has(it) && node.opt(it) !is String } ||
        node.optString("password", "") != bean.password ||
        ';' in plugin.orEmpty() || (plugin == null && node.getStr("plugin_opts") != null)) {
        return node.singBoxOutbound(label)
    }
    bean.name = label.orEmpty()
    return bean
}

private fun JSONObject.rawHysteria2(onHoppingSource: ((ConfigBean, ConfigBean) -> Unit)?): ConfigBean {
    // 与核心按端点值判互斥。旧版完整配置常显式写出零值或 null（核心视同未设置），保留这些字段也能保住无标签节点的默认名。
    if (!isNull("realm")) {
        val realm = getJSONObject("realm")
        require(realm.getStr("server_url") != null && realm.getStr("realm_id") != null &&
            (isNull("server") || opt("server") == "") &&
            (isNull("server_port") || opt("server_port") == 0 || opt("server_port") == 0L) &&
            (isNull("server_ports") || optJSONArray("server_ports")?.length() == 0)) {
            "Invalid Hysteria2 realm endpoint"
        }
        return copyWithoutRemarks().singBoxOutbound(outboundLabel())
    }
    val node = normalizedOutbound()
    val portsChanged = node.normalizeHysteriaRanges()
    // 规范化端口后仍沿用原始出站生成的默认名，避免无标签节点被当作删除再新增。
    val label = outboundLabel()
    val generated = if (label == null && portsChanged) singBoxOutbound().displayName() else null
    val bean = node.parseHysteria2Json()
    bean.requireValidEndpoint()
    if (!node.has("server_ports") && !node.has("server_port")) {
        node.put("server", bean.serverAddress).put("server_port", bean.serverPorts.toInt())
    }
    return node.singBoxOutbound(label ?: generated).also { outbound ->
        // 默认名不代表显式标签。用改写前的原始出站核对旧库，不能拿显示名的短哈希代替来源摘要。
        if (generated != null) onHoppingSource?.invoke(outbound, normalizedOutbound().singBoxOutbound().applyDefaultValues())
    }
}

// 普通 HysteriaBean 只支持单段内联证书。公钥固定与整证书固定也不能相互代替。
private fun JSONObject.needsRawHysteria2(): Boolean {
    if (!isNull("realm")) return true
    val tls = optJSONObject("tls") ?: return false
    return tls.has("certificate_sha256") || tls.has("certificate_public_key_sha256") ||
            tls.has("certificate") && tls.opt("certificate") !is String
}

fun parseJSON(
    json: Any,
    depth: Int = 0,
    onLegacyJson: ((AbstractBean, JSONObject) -> Unit)? = null,
    onHoppingSource: ((ConfigBean, ConfigBean) -> Unit)? = null,
): List<AbstractBean> {
    require(depth <= 32) { "JSON subscription nesting exceeds limit" }
    val proxies = ArrayList<AbstractBean>()

    fun JSONObject.importShadowsocks() = typedShadowsocks().also { onLegacyJson?.invoke(it, this) }
    fun JSONObject.importMasque() = masqueClient().also { onLegacyJson?.invoke(it, this) }

    if (json is JSONObject) {
        when {
            json.getStr("type") == MASQUE_CLIENT -> proxies.add(json.importMasque())
            json.getStr("type") == "masque-server" -> Unit

            // 必须排在 hysteria 1 分支之前：sing-box 的 hysteria2 outbound
            // 同样带 "server"，也可能带 "up_mbps"
            json.getStr("type") == "hysteria2" -> {
                if (json.needsRawHysteria2()) {
                    val outbound = json.rawHysteria2(onHoppingSource)
                    // 只有独立节点曾经转为 HysteriaBean。完整配置中的出站一直保留原文，Realm 没有旧端点。
                    if (json.isNull("realm")) onLegacyJson?.invoke(outbound, json)
                    proxies.add(outbound)
                } else {
                    proxies.add(json.parseHysteria2Json())
                }
            }

            json.getStr("type") == "shadowsocks" -> {
                proxies.add(json.importShadowsocks())
            }

            // hysteria 1 原生客户端配置没有 "type" 键；带 "type" 的是 sing-box 出站
            // （端口在 server_port、TLS 在 tls 对象里），落到后面的自定义出站分支原样保留
            json.getStr("type") == null && json.has("server") && (json.has("up") || json.has("up_mbps")) -> {
                proxies.add(json.parseHysteria1Json())
            }

            json.has("method") -> {
                proxies.add(json.parseShadowsocks())
            }

            // SIP008 在线配置：{"version": 1, "servers": [{server, server_port,
            // password, method, plugin, plugin_opts, remarks}, ...]}
            json.optJSONArray("servers") != null -> {
                proxies.addAll(
                    json.getJSONArray("servers")
                        .filterIsInstance<JSONObject>()
                        .filter { it.has("server") }
                        .mapNotNull { entry -> runCatching { entry.parseShadowsocks() }.getOrNull() }
                )
            }

            json.has("remote_addr") -> {
                proxies.add(json.parseTrojanGo())
            }

            json.has("outbounds") || json.has("endpoints") -> {
                // 已声明的列表必须完整。只解析另一段会把损坏列表里的旧节点当作已撤下。
                val sections = listOf("outbounds", "endpoints").filter(json::has).associateWith {
                    json.optJSONArray(it) ?: throw InvalidSubscriptionSection(it)
                }
                for ((section, nodes) in sections) {
                    for (node in nodes.filterIsInstance<JSONObject>()) {
                        val type = node.getStr("type")
                        if (section == "endpoints" && type != MASQUE_CLIENT) continue
                        runCatching {
                            when (type) {
                                null, "dns", "block", "direct", "selector", "urltest", "masque-server" -> null
                                MASQUE_CLIENT -> node.importMasque()
                                "shadowsocks" -> node.importShadowsocks()
                                "hysteria2" -> if (node.needsRawHysteria2()) node.rawHysteria2(onHoppingSource) else node.singBoxOutbound()
                                else -> node.singBoxOutbound()
                            }
                        }.onFailure { Logs.w("Subscription entry rejected: ${it.javaClass.simpleName}") }
                            .getOrNull()?.let(proxies::add)
                    }
                }
            }

            json.has("server") && json.has("server_port") -> {
                proxies.add(ConfigBean().apply {
                    type = 1
                    config = json.toStringPretty()
                })
            }
        }
    } else if (json is JSONArray) {
        // 标量或坏节点不能拖垮同层的有效节点
        json.forEach { _, entry ->
            if (entry is JSONObject || entry is JSONArray) {
                runCatching { parseJSON(entry, depth + 1, onLegacyJson, onHoppingSource) }
                    .onFailure {
                        if (it is InvalidSubscriptionSection) throw it
                        Logs.w("Subscription entry rejected: ${it.javaClass.simpleName}")
                    }
                    .getOrNull()?.let { proxies.addAll(it) }
            }
        }
    }

    // 单一出口：所有分支的节点统一在这里校验 + 归一化，不再依赖各叶子
    // parser 自觉。嵌套层原样上交，由 depth 0 一次做完；校验必须早于
    // initializeDefaultValues，否则缺省被填成 127.0.0.1:1080 就验不出缺失。
    // 坏节点丢弃后若整批为空，parseRaw 会按「这条策略没解析出东西」继续往
    // 下试，与叶子 parser 直接抛异常的效果一致
    if (depth > 0) return proxies
    val valid = proxies.filterValidEndpoint()
    valid.forEach { it.initializeDefaultValues() }
    return valid
}

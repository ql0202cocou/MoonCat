package io.nekohasekai.sagernet.fmt.wireguard

import com.google.gson.JsonParser
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.listByLineOrComma

// wireguard endpoints (sing-box 1.13+) want the reserved bytes as a JSON array
fun genReservedList(anyStr: String): List<Int>? {
    return try {
        val text = anyStr.trim()
        if (text.startsWith("[") != text.endsWith("]")) return null
        val list = text.removeSurrounding("[", "]").listByLineOrComma().map {
            it.trim().toInt()
        }
        if (list.size == 3 && list.all { it in 0..255 }) list else null
    } catch (e: Exception) {
        null
    }
}

fun buildSingBoxEndpointWireGuardBean(bean: WireGuardBean): SingBoxOptions.Endpoint_WireGuardOptions {
    return SingBoxOptions.Endpoint_WireGuardOptions().apply {
        type = "wireguard"
        address = bean.localAddress.listByLineOrComma()
        private_key = bean.privateKey
        mtu = bean.mtu
        peers = listOf(SingBoxOptions.Endpoint_WireGuardPeer().apply {
            address = bean.serverAddress
            port = bean.serverPort
            public_key = bean.peerPublicKey
            pre_shared_key = bean.peerPreSharedKey
            // 显式范围不能丢失。未限制时交给内核的单 peer 默认路由，避免启用旧路由模式。
            val allowedIps = bean.peerAllowedIps.listByLineOrComma()
            if (!isWireGuardLocalAddressList(bean.peerAllowedIps)) {
                error("WireGuard allowed IPs must be CIDR prefixes (e.g. 0.0.0.0/0)")
            }
            if (allowedIps.isNotEmpty()) {
                allowed_ips = allowedIps
            } else if (!bean.customOutboundJson.isNullOrBlank()) {
                // 旧覆写若追加按地址分流的 peer，内核要求原 peer 也明确给出范围。
                val overrides = JsonParser.parseString(bean.customOutboundJson).asJsonObject
                if (overrides.has("+peers") || overrides.has("peers+")) {
                    allowed_ips = listOf("0.0.0.0/0", "::/0")
                }
            }
            if (bean.peerKeepalive > 0) {
                persistent_keepalive_interval = bean.peerKeepalive
            }
            if (bean.reserved.isNotBlank()) {
                reserved = genReservedList(bean.reserved)
                    ?: error("WireGuard reserved must contain exactly three bytes (0..255)")
            }
        })
    }
}

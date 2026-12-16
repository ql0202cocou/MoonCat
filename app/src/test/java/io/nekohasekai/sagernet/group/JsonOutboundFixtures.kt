package io.nekohasekai.sagernet.group

import org.json.JSONObject
import java.util.Base64

internal object JsonOutboundFixtures {
    const val HOST = "node.example.org"
    val pin = Base64.getEncoder().encodeToString(ByteArray(32))

    private fun node(type: String, tag: String) = JSONObject()
        .put("type", type).put("tag", tag).put("server", HOST).put("server_port", 443).put("password", "test")

    fun ss(tag: String = "ss") = node("shadowsocks", tag).put("method", "aes-128-gcm")

    fun pinned(tag: String = "hy2") = node("hysteria2", tag)
        .put("tls", JSONObject().put("enabled", true).put("certificate_public_key_sha256", pin))
}

package io.nekohasekai.sagernet.group

import org.json.JSONArray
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

    fun realm() = pinned("realm").apply {
        remove("server")
        remove("server_port")
        put("realm", JSONObject().put("server_url", "https://realm.example.org")
            .put("token", "sample").put("realm_id", "example"))
    }

    fun hopping() = pinned("hopping").put("server_port", 0)
        .put("server_ports", JSONArray().put("443:445"))
}

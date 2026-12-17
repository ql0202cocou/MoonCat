package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.fmt.EntityFixtures.socks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// 阻断规则下推到 DNS：只有 DNS 能表达全部条件（应用、域名）时才写 predefined 空应答，
// 带端口、网络、来源或协议条件的只在连接层阻断
class BlockRuleDnsTest {

    private fun build(rule: RuleEntity): JsonObject {
        val main = socks(1, 1)
        val record = ProfileRecord.of(main)
        val source = MemoryConfigDataSource(listOf(ProxyGroup(id = 1)), listOf(main), listOf(rule))
        return JsonParser.parseString(buildConfig(ConfigInput(ConfigBuildMode.RUN, record, testConfigSettings(),
            ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform())).config)
            .asJsonObject
    }

    private fun JsonObject.mentions(section: String, domain: String) =
        getAsJsonObject(section).getAsJsonArray("rules").map { it.asJsonObject }.filter { it.toString().contains(domain) }

    private fun blockRule(edit: RuleEntity.() -> Unit) =
        RuleEntity(id = 1, name = "block", userOrder = 1, enabled = true, domains = "example.org", outbound = -2L).apply(edit)

    @Test
    fun `纯域名阻断同时下推到 DNS`() {
        val config = build(blockRule {})
        assertEquals("reject", config.mentions("route", "example.org").single()["action"].asString)
        assertEquals("predefined", config.mentions("dns", "example.org").single()["action"].asString)
    }

    @Test
    fun `带端口、网络、来源或协议条件的阻断只留在连接层`() {
        val conditions = listOf<RuleEntity.() -> Unit>(
            { port = "443"; network = "udp" },
            { port = "443" },
            { sourcePort = "5000" },
            { network = "udp" },
            { source = "10.0.0.0/8" },
            { protocol = "quic" },
        )
        for ((index, condition) in conditions.withIndex()) {
            val config = build(blockRule(condition))
            val route = config.mentions("route", "example.org").single()
            assertEquals("case $index", "reject", route["action"].asString)
            assertTrue("case $index", config.mentions("dns", "example.org").isEmpty())
        }
    }
}

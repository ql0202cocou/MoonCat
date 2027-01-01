package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.EntityFixtures.chain
import io.nekohasekai.sagernet.fmt.EntityFixtures.socks
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MasqueClientTest {
    private fun client(fields: String, id: Long = 1) =
        ProxyEntity(id = id, groupId = 1).putBean(ConfigBean().apply {
            type = 1
            name = "test-$id"
            config = """{
                "type":"masque-client","tag":"source","server":"192.0.2.1","server_port":8095,
                "protocol":"cf-connect-ip","version":3,"path":"/","http2_connect_mode":"plain",
                "headers":{"Host":"origin.example:443","cf-connect-proto":"cf-connect-ip","User-Agent":""},
                "tls":{"enabled":true,"client_certificate":["CERT-MARKER"],"client_key":["KEY-MARKER"]},
                "address":["192.0.2.2/32"],"mtu":1280,$fields
            }"""
            initializeDefaultValues()
        })

    private fun build(
        main: ProxyEntity, mode: ConfigBuildMode = ConfigBuildMode.RUN, platform: FakeConfigPlatform = FakeConfigPlatform(),
        others: List<ProxyEntity> = emptyList(), selector: Boolean = false,
    ): ConfigBuildResult {
        val record = ProfileRecord.of(main)
        val source = MemoryConfigDataSource(listOf(ProxyGroup(id = 1, isSelector = selector)), listOf(main) + others, emptyList())
        val snapshot = ConfigSnapshot.collect(source, record, mode)
        return buildConfig(ConfigInput(mode, record, testConfigSettings(), snapshot, emptyMap(), platform))
    }

    @Test
    fun storedClientIsAnEndpointInEveryMode() {
        val main = client(""""disable_capsule_context_id":true""")
        val original = main.configBean!!.config
        for (mode in ConfigBuildMode.entries) {
            val platform = FakeConfigPlatform()
            val result = build(main, mode, platform)
            val (kind, json) = platform.trialQueries.single()
            assertEquals(SingBoxTrialKind.ENDPOINT, kind)
            val config = JsonParser.parseString(result.config).asJsonObject
            assertEquals("proxy", config.getAsJsonObject("route")["final"].asString)
            assertTrue(config.getAsJsonArray("outbounds").none { it.asJsonObject["type"].asString == "masque-client" })
            val endpoint = config.getAsJsonArray("endpoints").single().asJsonObject
            assertEquals("proxy", endpoint["tag"].asString)
            assertTrue(endpoint["on_demand"].asBoolean)
            assertTrue(endpoint["disable_capsule_context_id"].asBoolean)
            assertFalse(endpoint.has("capsule_include_context_id"))
            assertEquals(JsonParser.parseString(original).asJsonObject["tls"], endpoint["tls"])
            assertEquals(JsonParser.parseString(original).asJsonObject["headers"], endpoint["headers"])
            endpoint.addProperty("tag", SING_BOX_TRIAL_TAG)
            assertEquals(JsonParser.parseString(json), endpoint)
            assertEquals(original, main.configBean!!.config)
            assertFalse(result.loggableConfig().contains("MARKER"))
            assertEquals("*** ***", result.externalOutputRedactor(emptyList())("KEY-MARKER CERT-MARKER"))
        }
    }

    @Test
    fun selectorSkipsConflictsAndPreservesExplicitOptions() {
        val valid = client(""""disable_capsule_context_id":false,"capsule_include_context_id":true,"on_demand":false""", 2)
        val bad = client(""""disable_capsule_context_id":true,"capsule_include_context_id":true""", 3)
        val result = build(socks(1), others = listOf(valid, bad), selector = true)
        val endpoint = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("endpoints").single().asJsonObject
        assertEquals(result.selectorMemberTags.getValue(2), endpoint["tag"].asString)
        assertFalse(endpoint["disable_capsule_context_id"].asBoolean)
        assertFalse(endpoint["on_demand"].asBoolean)
        assertFalse(result.selectorMemberTags.containsKey(3))
        assertEquals(3L, (result.diagnostics.single() as ConfigBuildDiagnostic.ProfileSkipped).profileId)
        for (invalid in listOf(bad, client(""""disable_capsule_context_id":"BAD-MARKER""""))) {
            val failure = assertThrows(ProfileBuildException::class.java) { build(invalid) }
            assertFalse(failure.message.orEmpty().contains("MARKER"))
        }
    }

    @Test
    fun chainWiresDetourAndMergesOverridesAfterDefaults() {
        val member = client(""""capsule_include_context_id":false""")
        member.requireBean().customOutboundJson = """{"headers":{"X-Test":"present"},"mtu":1400}"""
        val result = build(chain(3, 2, 1), others = listOf(member, socks(2)))
        val config = JsonParser.parseString(result.config).asJsonObject
        val endpoint = config.getAsJsonArray("endpoints").single().asJsonObject
        val socks = config.getAsJsonArray("outbounds").single { it.asJsonObject["type"].asString == "socks" }
        assertEquals(socks.asJsonObject["tag"], endpoint["detour"])
        assertEquals("proxy", endpoint["tag"].asString)
        assertTrue(endpoint["disable_capsule_context_id"].asBoolean)
        assertFalse(endpoint.has("capsule_include_context_id"))
        assertEquals(1400, endpoint["mtu"].asInt)
        assertEquals("origin.example:443", endpoint.getAsJsonObject("headers")["Host"].asString)
        assertEquals("present", endpoint.getAsJsonObject("headers")["X-Test"].asString)
    }

    @Test
    fun nullClearsEitherCapsuleOverrideWithoutChangingTheSource() {
        val legacy = "capsule_include_context_id"
        val current = "disable_capsule_context_id"
        for (source in listOf(""""$legacy":false""", """"$current":true""")) {
            val main = client(source)
            val bean = main.configBean!!
            val original = bean.config
            for (override in listOf("""{"$legacy":null}""", """{"$current":null}""", """{"$legacy":null,"$current":null}""")) {
                bean.customOutboundJson = override
                for (mode in ConfigBuildMode.entries) {
                    val platform = FakeConfigPlatform()
                    val result = build(main, mode, platform)
                    val endpoint = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("endpoints").single().asJsonObject
                    assertFalse(endpoint.has(legacy) || endpoint.has(current))
                    endpoint.addProperty("tag", SING_BOX_TRIAL_TAG)
                    assertEquals(JsonParser.parseString(platform.trialQueries.single().second), endpoint)
                    assertEquals(original, bean.config)
                    assertEquals(override, bean.customOutboundJson)
                }
            }
        }
        for (field in listOf(legacy, current)) {
            assertThrows(ProfileBuildException::class.java) { build(client(""""$field":null""")) }
        }
        val valid = client(""""$legacy":false""", 2)
        valid.requireBean().customOutboundJson = """{"$legacy":null}"""
        val invalid = client(""""$legacy":false""", 3)
        for (override in listOf("""{"$legacy":null,"$current":true}""", """{"$legacy":false,"$current":null}""")) {
            invalid.requireBean().customOutboundJson = override
            val result = build(socks(1), others = listOf(valid, invalid), selector = true)
            assertTrue(result.selectorMemberTags.containsKey(2))
            assertFalse(result.selectorMemberTags.containsKey(3))
            assertEquals(3L, (result.diagnostics.single() as ConfigBuildDiagnostic.ProfileSkipped).profileId)
        }
    }

    @Test
    fun capsuleDefaultsAndOverridesMatchTrialInEveryMode() {
        val main = client(""""on_demand":true""")
        fun endpoint(mode: ConfigBuildMode): JsonObject {
            val platform = FakeConfigPlatform()
            val result = build(main, mode, platform)
            val options = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("endpoints").single().asJsonObject
            options.addProperty("tag", SING_BOX_TRIAL_TAG)
            assertEquals(JsonParser.parseString(platform.trialQueries.single().second), options)
            assertFalse(options.has("capsule_include_context_id"))
            return options
        }
        val bean = main.configBean!!
        assertFalse(endpoint(ConfigBuildMode.RUN).has("disable_capsule_context_id"))
        bean.config = client(""""disable_capsule_context_id":true""").configBean!!.config
        val override = """{"capsule_include_context_id":true,"headers":{"Host":null}}"""
        bean.customOutboundJson = override
        for (mode in ConfigBuildMode.entries) {
            val built = endpoint(mode)
            assertFalse(built["disable_capsule_context_id"].asBoolean)
            assertFalse(built.getAsJsonObject("headers").has("Host"))
            assertEquals(override, bean.customOutboundJson)
        }
        for (invalid in listOf(
            """{"capsule_include_context_id":"BAD-MARKER"}""",
            """{"capsule_include_context_id":true,"disable_capsule_context_id":true}""",
        )) {
            bean.customOutboundJson = invalid
            val error = assertThrows(ProfileBuildException::class.java) { build(main) }
            assertFalse(error.message.orEmpty().contains("BAD-MARKER"))
        }
    }
}

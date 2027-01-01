package io.nekohasekai.sagernet.group

import android.app.Application
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.SilencedLogs
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.ConfigBuildMode
import io.nekohasekai.sagernet.fmt.ConfigInput
import io.nekohasekai.sagernet.fmt.ConfigSnapshot
import io.nekohasekai.sagernet.fmt.FakeConfigPlatform
import io.nekohasekai.sagernet.fmt.MemoryConfigDataSource
import io.nekohasekai.sagernet.fmt.ProfileRecord
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.buildSingBoxOutbound
import io.nekohasekai.sagernet.fmt.fillHostFromServerAddress
import io.nekohasekai.sagernet.fmt.fillSniFromServerAddress
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.putBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.testConfigSettings
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.HOST
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.hopping
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.pin
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.pinned
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.realm
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.ss
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress

// parseJSON 的分派：hysteria 1 原生客户端配置与 sing-box 格式的 hysteria 出站要走不同分支
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RawUpdaterJsonTest {

    @get:Rule val logs = SilencedLogs()

    private fun masque() = JSONObject().put("type", "masque-client").put("tag", "H3")
        .put("server", HOST).put("server_port", 8095).put("disable_capsule_context_id", true)
        .put("tls", JSONObject().put("enabled", true).put("certificate_public_key_sha256", pin))

    @Test
    fun masqueImportKeepsRawOptionsAndOnlyExtractsClients() = runBlocking {
        val node = masque()
        val array = JSONArray().put(node)
        for (input in listOf(node, array, JSONObject().put("outbounds", array), JSONObject().put("endpoints", array))) {
            val bean = RawUpdater.parseRaw(input.toString())!!.single() as ConfigBean
            assertEquals(1, bean.type)
            assertEquals("H3", bean.name)
            assertEquals(JsonParser.parseString(node.toString()), JsonParser.parseString(bean.config))
        }
        val server = masque().put("type", "masque-server")
        val endpoints = JSONArray().put(server).put(ss()).put(masque().put("server_port", 0))
            .put(masque().put("server", " ")).put(masque().put("server_port", 65536))
            .put(masque().apply { remove("server_port") }).put(node)
        val mixed = JSONObject().put("outbounds", JSONArray().put(ss("ss")).put(server)).put("endpoints", endpoints)
        assertEquals(listOf("ss", "H3"), parseJSON(mixed).map { it.name })
        assertTrue(parseJSON(server).isEmpty())
        assertEquals(parseJSON(node).single().comparisonKey(), parseJSON(masque().put("tag", "renamed")).single().comparisonKey())
    }

    @Test
    fun masqueForcedResolutionKeepsSniAndAuthority() {
        fun preserved(node: JSONObject): JSONObject {
            val bean = parseJSON(node).single() as ConfigBean
            fillSniFromServerAddress(bean)
            fillHostFromServerAddress(bean)
            return JSONObject(bean.config)
        }
        val defaults = preserved(masque())
        assertEquals(HOST, defaults.getJSONObject("tls").getString("server_name"))
        assertFalse(defaults.has("headers"))
        val sni = masque().apply { getJSONObject("tls").put("server_name", "other.example") }
        assertFalse(preserved(sni).has("headers"))
        assertEquals("other.example", preserved(sni).getJSONObject("tls").getString("server_name"))
        val plain = masque().apply { remove("tls") }
        assertEquals("$HOST:8095", preserved(plain).getJSONObject("headers").getString("Host"))
        assertEquals(HOST, preserved(plain.put("server_port", 80)).getJSONObject("headers").getString("Host"))
        val blank = masque().put("headers", JSONObject().put("Host", JSONArray().put("")))
        assertEquals("", preserved(blank).getJSONObject("headers").getJSONArray("Host").getString(0))
        val explicit = masque().put("headers", JSONObject().put("host", "edge.example:443"))
        explicit.getJSONObject("tls").put("server_name", "other.example")
        assertEquals(JsonParser.parseString(explicit.toString()), JsonParser.parseString(preserved(explicit).toString()))
    }

    @Test
    fun mixedJsonNormalizesOnlyLegacyFieldsAndKeepsAdvancedOptions() {
        val plain = ss().put("remarks", "old").put("plugin", "none").put("plugin_opts", "ignored")
        val uot = JSONObject(plain.toString()).put("udp_over_tcp", true)
        for (node in listOf(plain, uot, pinned())) {
            node.put("server_port", "443")
            val before = node.toString()
            for (input in listOf(node, JSONObject().put("outbounds", JSONArray().put(node)))) {
                val bean = parseJSON(input).single()
                assertEquals(node.getString("tag"), bean.name)
                val outbound = JSONObject(buildSingBoxOutbound(bean, false).asMap())
                assertTrue(outbound.get("server_port") is Number)
                assertEquals(443, outbound.getInt("server_port"))
                for (key in listOf("remarks", "plugin", "plugin_opts")) assertFalse(outbound.has(key))
                if (node === uot) assertTrue(outbound.getBoolean("udp_over_tcp"))
                if (node.has("tls")) assertEquals(pin, outbound.getJSONObject("tls").getString("certificate_public_key_sha256"))
            }
            assertEquals(before, node.toString())
        }
        plain.remove("tag")
        assertEquals("old", parseJSON(plain).single().name)
        assertOutboundPreserved(ss().put("plugin", "obfs-local").put("plugin_opts", "obfs=http").put("udp_over_tcp", true))
    }

    @Test
    fun realmKeepsTlsPinsWithoutSynthesizingAnEndpoint() {
        assertOutboundPreserved(realm())
        assertOutboundPreserved(realm().apply { getJSONObject("tls").remove("certificate_public_key_sha256") })
        val invalid = JSONArray()
        for (field in listOf("server", "server_port", "server_ports")) {
            invalid.put(realm().put(field, pinned().put("server_ports", JSONArray().put("443:445")).get(field)))
        }
        invalid.put(realm().apply { getJSONObject("realm").remove("server_url") })
        invalid.put(realm().apply { getJSONObject("realm").remove("realm_id") })
        assertTrue(parseJSON(invalid).isEmpty())
    }

    @Test
    fun realmAcceptsEmptyPlaceholdersButRejectsMalformedValues() {
        val node = realm().put("server", "").put("server_port", 0).put("server_ports", JSONArray())
        val before = node.toString()
        for (input in listOf(node, JSONArray().put(node), JSONObject().put("outbounds", JSONArray().put(node)))) {
            val out = JSONObject((parseJSON(input).single() as ConfigBean).config)
            assertEquals(pin, out.getJSONObject("tls").getString("certificate_public_key_sha256"))
            assertEquals("example", out.getJSONObject("realm").getString("realm_id"))
        }
        assertEquals(before, node.toString())
        val nulls = realm().put("server", JSONObject.NULL).put("server_port", JSONObject.NULL).put("server_ports", JSONObject.NULL)
        assertEquals("example", JSONObject((parseJSON(nulls).single() as ConfigBean).config).getJSONObject("realm").getString("realm_id"))
        for ((key, value) in listOf("server" to false, "server" to " ", "server_port" to 0.5,
            "server_port" to false, "server_ports" to "", "server_ports" to JSONArray().put("443:445"))) {
            assertTrue(parseJSON(JSONArray().put(realm().put(key, value))).isEmpty())
        }
    }

    @Test
    fun zeroPortRequiresValidHysteriaHoppingRanges() {
        for (zero in listOf(0, "0")) {
            val node = hopping().put("server_port", zero)
            val expected = JSONObject(node.toString()).apply { remove("server_port") }
            for (input in listOf(node, JSONArray().put(node), JSONObject().put("outbounds", JSONArray().put(node)))) {
                val bean = parseJSON(input).single() as ConfigBean
                assertEquals(JsonParser.parseString(expected.toString()), JsonParser.parseString(bean.config))
            }
            assertTrue(node.has("server_port"))
        }
        val invalid = JSONArray()
        for (ranges in listOf(JSONArray(), JSONArray().put("443"), JSONArray().put("445:443"), JSONArray().put("+443:445"),
            JSONArray().put("0:1"), JSONArray().put("443:65536"), JSONArray().put("443:445").put("bad"))) {
            invalid.put(hopping().put("server_ports", ranges))
        }
        invalid.put(ss().put("server_port", 0).put("server_ports", JSONArray().put("443:445")))
        invalid.put(hopping().put("server_port", -1))
        assertTrue(parseJSON(invalid).isEmpty())
    }

    @Test
    fun zeroHysteriaPortAcceptsLegacyRangesOnlyAfterFullValidation() {
        for (zero in listOf(0, "0")) {
            for (ranges in listOf("443-445", JSONArray().put("443-445"), JSONArray().put("443-445,8443:8445").put("9000:"))) {
                val node = hopping().put("server_port", zero).put("server_ports", ranges)
                val original = node.toString()
                for (input in listOf(node, JSONArray().put(node), JSONObject().put("outbounds", JSONArray().put(node)))) {
                    val out = JSONObject(buildSingBoxOutbound(parseJSON(input).single(), false).asMap())
                    assertFalse(out.has("server_port"))
                    if (ranges is String) assertEquals("443:445", out.getString("server_ports"))
                    else {
                        val ports = out.getJSONArray("server_ports")
                        assertEquals("443:445", ports.getString(0))
                        if (ranges is JSONArray && ranges.length() > 1) {
                            assertEquals("8443:8445", ports.getString(1))
                            assertEquals("9000:", ports.getString(2))
                        }
                    }
                    assertEquals(pin, out.getJSONObject("tls").getString("certificate_public_key_sha256"))
                    assertEquals(original, node.toString())
                }
            }
        }
    }

    @Test
    fun zeroHysteriaPortRejectsMalformedLegacyRangesWithoutFallback() {
        val nodes = JSONArray().put(ss("keep"))
        for (bad in listOf("90-80", "0-1", "443-", "1-65536", "80-82,", "443--445", true, JSONObject.NULL)) {
            nodes.put(hopping().put("server_ports", JSONArray().put("443-445").put(bad)))
        }
        assertEquals(listOf("keep"), parseJSON(nodes).map { it.name })
        assertEquals(listOf("keep"), parseJSON(JSONObject().put("outbounds", nodes)).map { it.name })
    }

    @Test
    fun nullHoppingKeepsValidSinglePortAndPin() {
        val node = pinned().put("server_ports", JSONObject.NULL)
        val before = node.toString()
        for (input in listOf(node, JSONArray().put(node), JSONObject().put("outbounds", JSONArray().put(node)))) {
            val bean = parseJSON(input).single() as ConfigBean
            val out = JSONObject(buildSingBoxOutbound(bean, false).asMap())
            assertEquals(443, out.getInt("server_port"))
            assertTrue(out.isNull("server_ports"))
            assertEquals(pin, out.getJSONObject("tls").getString("certificate_public_key_sha256"))
            assertEquals(before, node.toString())
        }
    }

    @Test
    fun nullHoppingCannotSupplyMissingPortOrHideInvalidElements() {
        val invalid = JSONArray()
        for (port in listOf(null, 0, -1, 65536)) {
            invalid.put(pinned().put("server_port", port).put("server_ports", JSONObject.NULL))
        }
        invalid.put(pinned().put("server_ports", JSONArray().put("80:81").put(JSONObject.NULL)))
        assertTrue(parseJSON(invalid).isEmpty())
    }

    @Test
    fun rawHysteria2NormalizesLegacyHoppingWithoutChangingTlsOrInput() {
        for (field in listOf("certificate_sha256", "certificate_public_key_sha256", "certificate")) {
            val tls = JSONObject().put("enabled", true).put("server_name", "front.example.org")
                .put(field, if (field == "certificate") JSONArray().put("first").put("second") else pin)
            val node = pinned().put("tls", tls).put("hop_interval", "15s")
                .put("server_ports", JSONArray().put("443-445").put("8443").put("9000:").put("80:81")).apply {
                    remove("server_port")
                }
            val before = node.toString()
            val expected = JSONObject(before)
                .put("server_ports", JSONArray().put("443:445").put("8443:8443").put("9000:").put("80:81"))
            for (input in listOf(node, JSONArray().put(node), JSONObject().put("outbounds", JSONArray().put(node)))) {
                val bean = parseJSON(input).single() as ConfigBean
                val out = JSONObject(buildSingBoxOutbound(bean, false).asMap())
                assertEquals(JsonParser.parseString(expected.toString()), JsonParser.parseString(out.toString()))
                assertEquals(before, node.toString())
            }
        }
    }

    @Test
    fun rawHysteria2HandlesScalarAndCommaSeparatedHopping() {
        val node = pinned().apply { remove("server_port") }
        for ((input, expected) in listOf("443" to "443:443", "443-445" to "443:445", "443:" to "443:")) {
            val bean = parseJSON(node.put("server_ports", input)).single() as ConfigBean
            assertEquals(expected, JSONObject(bean.config).getString("server_ports"))
        }
        val combined = parseJSON(node.put("server_ports", JSONArray().put("443, 8443-8445"))).single() as ConfigBean
        val ranges = JSONObject(combined.config).getJSONArray("server_ports")
        assertEquals(2, ranges.length())
        assertEquals("443:443", ranges.getString(0))
        assertEquals("8443:8445", ranges.getString(1))
    }

    @Test
    fun invalidRawHoppingIsRejectedWithoutLosingValidNeighbors() {
        val nodes = JSONArray().put(ss("keep"))
        for (bad in listOf("0", "65536", "90-80", "443-abc", "443::445", "443:65536", " ", "80,", true)) {
            nodes.put(pinned().put("server_ports", JSONArray().put("80:81").put(bad)).apply {
                remove("server_port")
            })
        }
        assertEquals(listOf("keep"), parseJSON(nodes).map { it.name })
        assertEquals(listOf("keep"), parseJSON(JSONObject().put("outbounds", nodes)).map { it.name })
    }

    @Test
    fun invalidTypedPortsNeverGetTruncatedOrDefaulted() {
        for (port in listOf(0, 65536, 443.5, "443.5", "bad", 4294967739L)) {
            val nodes = JSONArray().put(ss().put("server_port", port)).put(pinned().put("server_port", port))
            assertTrue(parseJSON(nodes).isEmpty())
        }
    }

    @Test
    fun outboundComparisonPreservesSecurityRoutingAndFullConfigTags() {
        fun raw(node: JSONObject) = parseJSON(node).single() as ConfigBean
        val first = raw(pinned("first"))
        val second = raw(pinned("second"))
        assertEquals(first.comparisonKey(), second.comparisonKey())
        assertEquals(first.hashCode(), second.hashCode())
        assertNotEquals(first, raw(pinned().put("password", "other")))
        assertNotEquals(first, raw(pinned().apply { getJSONObject("tls").put("certificate_public_key_sha256", "other") }))
        assertNotEquals(first, raw(pinned().put("detour", "other")))
        assertNotEquals(first, raw(pinned().apply { getJSONObject("tls").put("tag", "nested") }))
        assertNotEquals(first, raw(pinned()).apply { customOutboundJson = "{}" })
        first.type = 0
        second.type = 0
        assertNotEquals(first, second)
    }

    @Test
    fun nodeDomainsUseGroupDnsInEveryBuildModeWithoutReplacingExplicitResolver() = runBlocking {
        val resolver = JSONObject().put("server", "explicit")
        for (node in listOf(ss(), ss().put("udp_over_tcp", true), pinned(), pinned().put("domain_resolver", resolver),
            masque(), masque().put("domain_resolver", resolver))) {
            val bean = RawUpdater.parseRaw(node.toString())!!.single()
            val member = ProxyEntity(id = 5, groupId = 1).putBean(bean)
            val group = ProxyGroup(id = 1, proxyServerNameserver = "192.0.2.53")
            val main = ProfileRecord.of(member)
            val source = MemoryConfigDataSource(listOf(group), listOf(member), emptyList())
            for (mode in ConfigBuildMode.entries) {
                val snap = ConfigSnapshot.collect(source, main, mode)
                val platform = FakeConfigPlatform(parse = {
                    if (it == "192.0.2.53") InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 53)) else null
                })
                val result = buildConfig(ConfigInput(mode, main, testConfigSettings(), snap, emptyMap(), platform))
                val config = JSONObject(result.config)
                val outbounds = config.getJSONArray(if (node.getString("type") == "masque-client") "endpoints" else "outbounds")
                val outbound = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
                    .first { it.optString("server") == HOST }
                if (node.has("domain_resolver")) {
                    assertEquals("explicit", outbound.getJSONObject("domain_resolver").getString("server"))
                } else {
                    val rule = config.getJSONObject("dns").getJSONArray("rules").getJSONObject(0)
                    assertEquals(mode.name, "dns-group-0", rule.getString("server"))
                    assertEquals(HOST, rule.getJSONArray("domain").getString(0))
                    if (mode != ConfigBuildMode.EXPORT) {
                        assertEquals("dns-node-1", outbound.getJSONObject("domain_resolver").getString("server"))
                    }
                }
                if (node.has("tls")) assertEquals(pin, outbound.getJSONObject("tls").getString("certificate_public_key_sha256"))
            }
        }
    }

    // 同一出站直接粘贴、数组订阅、完整配置中的 outbounds 都应保留校验与传输语义。
    private fun assertOutboundPreserved(node: JSONObject) {
        val array = JSONArray().put(node)
        for (input in listOf(node, array, JSONObject().put("outbounds", array))) {
            val bean = runBlocking { RawUpdater.parseRaw(input.toString()) }.orEmpty().single() as ConfigBean
            assertEquals(1, bean.type)
            assertEquals(node.getString("tag"), bean.name)
            val expected = JsonParser.parseString(node.toString())
            assertEquals(expected, JsonParser.parseString(bean.config))
            val outbound = buildSingBoxOutbound(bean, globalAllowInsecure = false).asMap()
            assertEquals(expected, JsonParser.parseString(JSONObject(outbound).toString()))
        }
    }

    // 整段 Base64 编码的 Clash 订阅，解码后顶层键带引号：解码文本重跑一次 parseRaw 时同样按 Clash 认出
    @Test
    fun base64ClashWithQuotedProxiesKey() {
        val yaml = "'proxies':\n  - {name: n, type: socks5, server: 192.0.2.1, port: 1080}\n"
        val encoded = java.util.Base64.getEncoder().encodeToString(yaml.toByteArray())
        var clash = false
        val beans = kotlinx.coroutines.runBlocking { RawUpdater.parseRaw(encoded, onClashYaml = { clash = true }) }
        assertEquals(listOf("192.0.2.1"), beans?.map { it.serverAddress })
        assertTrue(clash)
    }

    @Test
    fun hysteria2PreservesPinsAndCertificateLists() {
        val pin = java.util.Base64.getEncoder().encodeToString(ByteArray(32))
        for (key in listOf("certificate_sha256", "certificate_public_key_sha256", "certificate")) {
            val tls = JSONObject().put("enabled", true).put(key,
                if (key == "certificate") JSONArray().put("first").put("second") else JSONArray().put(pin))
            if (key != "certificate") tls.put("insecure", true)
            assertOutboundPreserved(JSONObject().put("type", "hysteria2").put("tag", "hy2")
                .put("server", "example.org").put("server_ports", JSONArray().put("443:445")).put("tls", tls))
        }
    }

    @Test
    fun shadowsocksOutboundIsNotSip008() {
        val node = JSONObject().put("server", "example.org").put("server_port", 443).put("method", "aes-128-gcm")
        assertTrue(parseJSON(node).single() is ShadowsocksBean)
        assertOutboundPreserved(node.put("type", "shadowsocks").put("tag", "ss").put("udp_over_tcp", true))
        node.remove("udp_over_tcp")
        assertOutboundPreserved(node.put("multiplex", JSONObject().put("enabled", true)))
    }

    @Test
    fun invalidRawEndpointsAreStillDroppedAlongsideOrdinaryHysteria2() {
        val node = JSONObject().put("type", "hysteria2").put("server", "example.org").put("server_port", 443)
        val bad = JSONObject(node.toString()).put("server_port", 0)
            .put("tls", JSONObject().put("certificate_sha256", JSONArray().put("pin")))
        val badSs = JSONObject().put("type", "shadowsocks").put("method", "aes-128-gcm").put("server_port", 443)
        val valid = parseJSON(JSONArray().put(bad).put(node).put(badSs)).single() as HysteriaBean
        assertEquals("example.org", valid.serverAddress)
    }

    private val singBoxHysteria = """
        {"type":"hysteria","tag":"hy-node","server":"1.2.3.4","server_port":8443,
         "up_mbps":10,"down_mbps":50,"auth_str":"x",
         "tls":{"enabled":true,"server_name":"a.com","insecure":true}}
    """.trimIndent()

    @Test
    fun `sing-box 的 hysteria 出站作为自定义出站原样保留`() {
        val beans = parseJSON(JSONObject(singBoxHysteria))
        assertEquals(1, beans.size)
        val bean = beans.single() as ConfigBean
        val kept = JSONObject(bean.config)
        assertEquals("hysteria", kept.getString("type"))
        assertEquals(8443, kept.getInt("server_port"))
        assertEquals("a.com", kept.getJSONObject("tls").getString("server_name"))
        assertTrue(kept.getJSONObject("tls").getBoolean("insecure"))
        assertEquals("x", kept.getString("auth_str"))
    }

    @Test
    fun `hysteria 1 原生客户端配置仍解析为 HysteriaBean`() {
        val beans = parseJSON(
            JSONObject(
                """
                {"server":"hy.example.com:8443","up_mbps":10,"down_mbps":50,"auth_str":"pw",
                 "obfs":"o","server_name":"sni.example.com","insecure":true}
                """.trimIndent()
            )
        )
        val bean = beans.single() as HysteriaBean
        assertEquals(1, bean.protocolVersion)
        assertEquals("hy.example.com", bean.serverAddress)
        assertEquals("8443", bean.serverPorts)
        assertEquals(10, bean.uploadMbps)
        assertEquals(50, bean.downloadMbps)
        assertEquals(HysteriaBean.TYPE_STRING, bean.authPayloadType)
        assertEquals("pw", bean.authPayload)
        assertEquals("o", bean.obfuscation)
        assertEquals("sni.example.com", bean.sni)
        assertTrue(bean.allowInsecure)
    }

    @Test
    fun `出站数组里的 hysteria 与其它出站各自按自己的分支处理`() {
        val array = JSONArray(
            "[$singBoxHysteria," +
                """{"type":"trojan","tag":"t","server":"5.6.7.8","server_port":443,"password":"p"},""" +
                """{"server":"hy.example.com:8443","up":"10 Mbps","down":"50 Mbps","auth_str":"pw"}]"""
        )
        val beans = parseJSON(array)
        assertEquals(3, beans.size)
        assertEquals("hysteria", JSONObject((beans[0] as ConfigBean).config).getString("type"))
        assertEquals("trojan", JSONObject((beans[1] as ConfigBean).config).getString("type"))
        assertEquals("hy.example.com", (beans[2] as HysteriaBean).serverAddress)
    }

    // ---- hysteria 1 原生配置里字符串形式的 up / down

    private fun hy1(extra: String): HysteriaBean {
        val json = JSONObject("""{"server":"hy.example.com:8443","auth_str":"pw",$extra}""")
        return parseJSON(json).single().apply { initializeDefaultValues() } as HysteriaBean
    }

    @Test
    fun `up 与 down 字符串按比特与字节单位换算成整 Mbps`() {
        // 比特单位：数字就是 Mbps 数
        hy1(""""up":"100 Mbps","down":"50 Mbps"""").let {
            assertEquals(100, it.uploadMbps)
            assertEquals(50, it.downloadMbps)
        }
        // 字节单位乘 8
        hy1(""""up":"12 MBps","down":"50 MBps"""").let {
            assertEquals(96, it.uploadMbps)
            assertEquals(400, it.downloadMbps)
        }
        // 空格可有可无
        hy1(""""up":"100Mbps","down":"20   Mbps"""").let {
            assertEquals(100, it.uploadMbps)
            assertEquals(20, it.downloadMbps)
        }
        // 前缀按 1000 进位：G 是 1000 Mbps，K 是 0.001 Mbps，T 是 1000000 Mbps
        hy1(""""up":"1 Gbps","down":"2 GBps"""").let {
            assertEquals(1000, it.uploadMbps)
            assertEquals(16000, it.downloadMbps)
        }
        hy1(""""up":"1500 Kbps","down":"1 Tbps"""").let {
            assertEquals(2, it.uploadMbps)
            assertEquals(1_000_000, it.downloadMbps)
        }
        // 不带前缀的 bps / Bps
        hy1(""""up":"8000000 bps","down":"1000000 Bps"""").let {
            assertEquals(8, it.uploadMbps)
            assertEquals(8, it.downloadMbps)
        }
    }

    @Test
    fun `不足 1 Mbps 的正值取 1`() {
        hy1(""""up":"500 Kbps","down":"1 Bps"""").let {
            assertEquals(1, it.uploadMbps)
            assertEquals(1, it.downloadMbps)
        }
    }

    @Test
    fun `up_mbps 与 down_mbps 存在时优先于 up 与 down`() {
        hy1(""""up_mbps":5,"down_mbps":6,"up":"100 Mbps","down":"200 Mbps"""").let {
            assertEquals(5, it.uploadMbps)
            assertEquals(6, it.downloadMbps)
        }
        // 两个方向各自判断
        hy1(""""up_mbps":5,"up":"100 Mbps","down":"200 Mbps"""").let {
            assertEquals(5, it.uploadMbps)
            assertEquals(200, it.downloadMbps)
        }
    }

    @Test
    fun `解析不了的 up 与 down 留空走默认值，不抛异常`() {
        for (bad in listOf("fast", "100 mbps", "100 Mb", "Mbps", "-5 Mbps", "0 Mbps", "0", "30", "1.5 Mbps", "100 MiB", "100 Pbps", "99999999999999999999 Mbps", "")) {
            val bean = hy1(""""up":"$bad","down":"$bad"""")
            assertEquals(bad, 10, bean.uploadMbps)
            assertEquals(bad, 50, bean.downloadMbps)
        }
        // 非字符串的 up 不读
        hy1(""""up":true,"down":["100 Mbps"]""").let {
            assertEquals(10, it.uploadMbps)
            assertEquals(50, it.downloadMbps)
        }
    }

    @Test
    fun `只有 up 没有 down 时 down 走默认值`() {
        hy1(""""up":"100 Mbps"""").let {
            assertEquals(100, it.uploadMbps)
            assertEquals(50, it.downloadMbps)
        }
        hy1(""""down":"30 Mbps","up_mbps":8""").let {
            assertEquals(8, it.uploadMbps)
            assertEquals(30, it.downloadMbps)
        }
    }
}

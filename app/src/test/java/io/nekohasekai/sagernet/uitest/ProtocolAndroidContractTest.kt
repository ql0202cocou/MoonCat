package io.nekohasekai.sagernet.uitest

import android.net.Uri
import android.os.Parcel
import android.util.Base64
import io.nekohasekai.sagernet.bg.proto.BoxInstanceLifecycleTest.ShadowLifecycleLibcore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.*
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.toUri
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.toV2rayN
import io.nekohasekai.sagernet.ktx.parseProxies
import io.nekohasekai.sagernet.ktx.Logs
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.neko.NekoBean
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

/** 补普通 JVM 绕过的 Android Base64 / org.json 路径；仍使用已有、独立审查过的字段预期。 */
class ProtocolAndroidContractTest : UiTestBase() {
    @Test
    fun `SS 和 VMess 完整链接经实际 Base64 与订阅分派往返`() {
        val specs = ProtocolLinkCases.SPECS.filter { it.protocol in setOf("Shadowsocks", "VMess") }
        assertEquals(2, specs.size)
        for (spec in specs) {
            for (case in spec.cases) {
                val bean = case.bean()
                val link = when (bean) {
                    is ShadowsocksBean -> bean.toUri()
                    is VMessBean -> bean.toV2rayN()
                    else -> error("unexpected fixture")
                }
                val parsed = ui.bg { parseProxies(link) { false }.single() }
                assertEquals("${spec.protocol}/${case.id}", emptyList<String>(),
                    ProtocolInventory.diff(case.id, bean, parsed, spec.neverInLink.keys))
            }
        }
    }

    @Test
    fun `VLESS 和 VMess 的路由后缀经普通和转义链接往返均保留`() {
        val id = "00000000-0000-4000-8000-000000000001:aBcd"
        for (scheme in listOf("vless", "vmess")) {
            for (value in listOf(id, id.replace(":", "%3A"))) {
                val parsed = ui.bg { parseProxies("$scheme://$value@node.example.org:443?security=tls").single() } as VMessBean
                assertEquals(scheme == "vless", parsed.isVLESS)
                assertTrue(parsed.uuid == id)
                val shared = standardLink(parsed)
                assertTrue((ui.bg { parseProxies(shared).single() } as VMessBean).uuid == id)
            }
        }
        val kit = Base64.encodeToString("auto:$id@node.example.org:443".toByteArray(), Base64.NO_WRAP)
        assertTrue((ui.bg { parseProxies("vmess://$kit?obfs=ws").single() } as VMessBean).uuid == id)
        assertTrue(ui.bg { parseProxies("vless://test:invalid@node.example.org:443").isEmpty() })
        assertTrue(ui.bg { parseProxies("vmess://test:abcd@node.example.org:443").isEmpty() })
    }

    @Test
    fun `Quantumult VMess 链接经 Base64 和订阅分派保留路径与 Host`() {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val csv = """n = vmess, node.example.org, 8443, auto, "$uuid", over-tls=true, obfs=websocket, """ +
            """obfs-header="Host: cdn.example.org", obfs-path="/ws?ed=2048""""
        val encoded = Base64.encodeToString(csv.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val bean = ui.bg { parseProxies("vmess://$encoded") { false }.single() } as VMessBean

        assertEquals("node.example.org", bean.serverAddress)
        assertEquals("n", bean.name)
        assertEquals(8443, bean.serverPort)
        assertEquals(uuid, bean.uuid)
        assertEquals("tls", bean.security)
        assertEquals("ws", bean.type)
        assertEquals("/ws?ed=2048", bean.path)
        assertEquals("cdn.example.org", bean.host)
    }

    @Test
    fun `普通 VMess JSON 的名称含协议标记时仍走 JSON`() {
        val json = """{"v":"2","ps":"Lab = vmess, 01","add":"node.example.org","port":"443","id":"custom-id","net":"ws","path":"/a,b"}"""
        val encoded = Base64.encodeToString(json.toByteArray(), Base64.NO_WRAP)
        val bean = ui.bg { parseProxies("vmess://$encoded") { false }.single() } as VMessBean
        assertEquals("Lab = vmess, 01", bean.name)
        assertEquals("/a,b", bean.path)
    }

    @Test
    fun `Quantumult 订阅的多行头与 TLS 名称经存储及分享后独立保留`() {
        val csv = """Tokyo, 6" Screen = vmess, 192.0.2.8, 443, chacha20-ietf-poly1305, "custom-id", """ +
            """over-tls=true, tls-host=cert.example.org, obfs=ws, obfs-path="/ws,a?x=y", """ +
            """obfs-header="Host: edge.example.org[Rr][Nn]User-Agent:client, 1""""
        val link = "vmess://" + Base64.encodeToString(csv.toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE)
        val text = Base64.encodeToString(link.toByteArray(), Base64.NO_WRAP)
        val bean = ui.bg { io.nekohasekai.sagernet.group.RawUpdater.parseRaw(text)!!.single() } as VMessBean
        val saved = KryoConverters.deserialize(VMessBean(), KryoConverters.serialize(bean))
        val shared = ui.bg { parseProxies(saved.toV2rayN()) { false }.single() } as VMessBean
        for (profile in listOf(bean, saved, shared)) {
            assertEquals("Tokyo, 6\" Screen", profile.name)
            assertEquals("cert.example.org", profile.sni)
            assertEquals("edge.example.org", profile.host)
            assertEquals("/ws,a?x=y", profile.path)
            assertEquals("chacha20-poly1305", profile.encryption)
        }
    }

    @Test
    fun `Kitsunebi 的 VMess 链接分开读取编码段和 WebSocket 查询参数`() {
        val uuid = "00000000-0000-4000-8000-000000000001"
        val endpoint = "auto:$uuid@node.example.org:8443"
        val encoded = Base64.encodeToString(endpoint.toByteArray(), Base64.NO_WRAP or Base64.NO_PADDING)
        val host = Uri.encode("""{"Host":"cdn.example.org"}""")
        val link = "vmess://$encoded?remarks=Test%20WS&obfs=websocket&obfsParam=$host&path=%2Fws&alterId=3"

        val bean = ui.bg { parseProxies(link) { false }.single() } as VMessBean
        assertEquals("node.example.org", bean.serverAddress)
        assertEquals(8443, bean.serverPort)
        assertEquals(uuid, bean.uuid)
        assertEquals("auto", bean.encryption)
        assertEquals(3, bean.alterId)
        assertEquals("Test WS", bean.name)
        assertEquals("ws", bean.type)
        assertEquals("cdn.example.org", bean.host)
        assertEquals("/ws", bean.path)
    }

    @Test
    fun `全部可分享类型的完整通用链接信封保留现行序列化字段`() {
        var checked = 0
        for (proto in ProtocolInventory.PROTOCOLS.filter { it.type in TypeMap.reversed }) {
            val variants = ProtocolLinkCases.SPECS.filter { it.beanClass == proto.beanClass }.flatMap { it.cases }
                .map { it.bean() }.ifEmpty {
                    listOf(proto.beanClass.getDeclaredConstructor().newInstance().apply {
                        initializeDefaultValues()
                        name = "合成名称 / ? # 😀"
                        serverAddress = "node.example.org"
                        serverPort = 1234
                    })
                }
            for (bean in variants) {
                if (bean is AnyTLSBean) bean.certificatePolicySource = AnyTLSBean.POLICY_PUBLISHED
                if (bean is NekoBean) bean.sharedStorage = JSONObject("""{"nested":{"text":"合成 / + 😀","values":[true,3,null]},"password":"synthetic"}""")
                val bytes = KryoConverters.serialize(bean)
                val parsed = parseUniversal(bean.toUniversalLink()) { fail("现行格式不读取迁移设置"); false }
                assertEquals(proto.beanClass, parsed.javaClass)
                assertArrayEquals(proto.name, bytes, KryoConverters.serialize(parsed))
                checked++
            }
        }
        assertTrue(checked >= TypeMap.reversed.size)
    }

    @Test
    @Config(shadows = [ShadowLifecycleLibcore::class])
    fun `Neko 的 JSON 经实体 Kryo 和 Parcel 深拷贝且损坏 JSON 保持既定降级`() {
        val bean = NekoBean().apply {
            initializeDefaultValues()
            name = "Neko fixture"
            plgId = "fixture.plugin"
            protocolId = "fixture.protocol"
            sharedStorage = JSONObject("""{"array":[1,{"password":"synthetic"}],"empty":null}""")
        }
        val entity = ProxyEntity(id = 42, groupId = 7).putBean(bean)
        val parcel = Parcel.obtain()
        try {
            entity.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val copied = ProxyEntity.CREATOR.createFromParcel(parcel)
            assertEquals(42L, copied.id)
            assertArrayEquals(KryoConverters.serialize(bean), KryoConverters.serialize(copied.requireBean()))
            (copied.requireBean() as NekoBean).sharedStorage.put("only-copy", true)
            assertFalse(bean.sharedStorage.has("only-copy"))
        } finally {
            parcel.recycle()
        }
        val previous = Logs.enabled
        try {
            Logs.enabled = true
            ShadowLifecycleLibcore.log = { fail("纯解码不能调用核心日志") }
            assertEquals(0, NekoBean.tryParseJSON("not json: synthetic secret").length())
        } finally {
            Logs.enabled = previous
            ShadowLifecycleLibcore.reset()
        }
    }
}

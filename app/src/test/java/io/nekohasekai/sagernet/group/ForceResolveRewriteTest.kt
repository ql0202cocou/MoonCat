package io.nekohasekai.sagernet.group

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.serverDomain
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.supportsAddressRewrite
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

// 强制解析的改写入口要在改地址之前把空着的传输 Host 补成原域名（规则见 fillHostFromServerAddress）
class ForceResolveRewriteTest {

    private object Updater : GroupUpdater() {
        override suspend fun doUpdate(
            proxyGroup: ProxyGroup,
            subscription: SubscriptionBean,
            userInterface: GroupManager.Interface?,
            byUser: Boolean,
            startedGeneration: Long,
        ) = error("not used")

        fun rewrite(bean: AbstractBean, address: String) = rewriteAddress(bean, listOf(InetAddress.getByName(address)))
    }

    @Test
    fun pluginEscapingAndLocalOptionsCannotInventTlsHost() {
        fun canRewrite(opts: String, custom: String = "") = supportsAddressRewrite(ShadowsocksBean().apply {
            plugin = "v2ray-plugin;$opts"
            customOutboundJson = custom
        })
        assertEquals(false, canRewrite("""tls;path=/x\;host=ignored"""))
        assertEquals(false, canRewrite("host=;tls;host=ignored"))
        assertEquals(false, canRewrite("tls=0"))
        assertEquals(true, canRewrite("""path=/x\;tls"""))
        assertEquals(true, canRewrite("host=front.example.org;tls"))
        assertEquals(false, canRewrite("tls;host=front.example.org", """{"plugin_opts":"tls"}"""))
        assertEquals(false, canRewrite("tls", """{"domain_resolver":"dns-remote"}"""))
    }

    @Test
    fun rawOutboundsActuallyDialResolvedAddressAndKeepTlsIdentity() {
        for (sni in listOf("", "front.example.org")) {
            val bean = ConfigBean().apply {
                type = 1
                config = """{"type":"hysteria2","server":"node.example.org","server_port":443,
                    "tls":{"enabled":true,"server_name":"$sni","certificate_public_key_sha256":"pin"}}"""
                initializeDefaultValues()
            }
            assertEquals("node.example.org", bean.serverDomain())
            Updater.rewrite(bean, "192.0.2.11")
            assertEquals(null, bean.serverDomain())
            val outbound = JsonParser.parseString(bean.config).asJsonObject
            assertEquals("192.0.2.11", outbound["server"].asString)
            val tls = outbound.getAsJsonObject("tls")
            assertEquals(sni.ifEmpty { "node.example.org" }, tls["server_name"].asString)
            assertEquals("pin", tls["certificate_public_key_sha256"].asString)
        }
        val ss = ConfigBean().apply {
            type = 1
            config = """{"type":"shadowsocks","server":"node.example.org","server_port":443,"udp_over_tcp":true}"""
            initializeDefaultValues()
        }
        assertEquals("node.example.org", ss.serverDomain())
        Updater.rewrite(ss, "192.0.2.12")
        val outbound = JsonParser.parseString(ss.config).asJsonObject
        assertEquals("192.0.2.12", outbound["server"].asString)
        assertEquals(true, outbound["udp_over_tcp"].asBoolean)
    }

    @Test
    fun `ws 无 TLS：改成 IP 后 Host 仍是原域名`() {
        val bean = VMessBean().apply {
            serverAddress = "node.example.com"
            serverPort = 80
            uuid = "00000000-0000-0000-0000-000000000001"
            initializeDefaultValues()
            type = "ws"
            path = "/ws"
        }
        Updater.rewrite(bean, "192.0.2.10")
        assertEquals("192.0.2.10", bean.serverAddress)
        assertEquals("node.example.com", bean.host)
    }
}

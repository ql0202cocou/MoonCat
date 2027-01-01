package io.nekohasekai.sagernet.fmt.v2ray

import io.nekohasekai.sagernet.fmt.ExternalCoreSettings
import moe.matsuri.nb4a.SingBoxOptions.Outbound_VMessOptions
import moe.matsuri.nb4a.SingBoxOptions.V2RayTransportOptions_WebsocketOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class VMessCsvTest {
    private fun parse(options: String) = parseCsvVMess(
        """n = vmess, node.example.org, 443, auto, "00000000-0000-4000-8000-000000000001", obfs=websocket, $options"""
    ).apply { initializeDefaultValues() }

    @Test
    fun `节点名和组名中的标点不改变位置列`() {
        val bean = parseCsvVMess(
            """Tokyo, 6" Screen = vmess, node.example.org, 443, auto, "custom-id", group=6" Screen, over-tls=TRUE, obfs=ws"""
        )
        assertEquals("Tokyo, 6\" Screen", bean.name)
        assertEquals("node.example.org", bean.serverAddress)
        assertEquals("custom-id", bean.uuid)
        assertEquals("tls", bean.security)
        assertEquals("ws", bean.type)
    }

    @Test
    fun `请求头分隔符可混用且 Host 可以位于中间`() {
        for (separator in listOf("[Rr][Nn]", "[rr][nn]", "[CRLF]", "\r\n", "\n")) {
            val bean = parse("""obfs-path="/ws"obfs-header="X-Host:wrong.example${separator}Host: [2001:db8::1]:8443${separator}User-Agent:client, 1"""")
            assertEquals("[2001:db8::1]:8443", bean.host)
            assertEquals("/ws", bean.path)
        }
    }

    @Test
    fun `TLS 与 WebSocket 各用自己的域名且顺序无关`() {
        val header = """obfs-header="Host: ws.example.org[Rr][Nn]Edge: edge.example.org""""
        for (options in listOf("tls-host=tls.example.org, $header", "$header, tls-host=tls.example.org")) {
            val bean = parse("over-tls=true, $options")
            assertEquals("tls.example.org", bean.sni)
            assertEquals("ws.example.org", bean.host)
            val sb = buildSingBoxOutboundStandardV2RayBean(bean, false) as Outbound_VMessOptions
            assertEquals(bean.sni, sb.tls.server_name)
            assertEquals(bean.host, (sb.transport as V2RayTransportOptions_WebsocketOptions).headers["Host"])
            val settings = ExternalCoreSettings(logLevel = 0, ipv6Mode = 0, globalAllowInsecure = false)
            val stream = buildXrayOutbound(bean, "127.0.0.1", 20000, settings)["streamSettings"] as Map<*, *>
            assertEquals(bean.sni, (stream["tlsSettings"] as Map<*, *>)["serverName"])
            assertEquals(bean.host, (stream["wsSettings"] as Map<*, *>)["host"])
        }
        val onlyTls = parse("over-tls=true, tls-host=cert.example.org")
        assertEquals("cert.example.org", onlyTls.sni)
        assertEquals("cert.example.org", onlyTls.host)
    }

    @Test
    fun `转换器加密别名只在 CSV 入口归一化`() {
        val bean = parseCsvVMess(
            """Tokyo = vmess, node.example.org, 443, chacha20-ietf-poly1305, "custom-id", over-tls=true, tls-host=cert.example.org"""
        ).apply { initializeDefaultValues() }
        assertEquals("chacha20-poly1305", bean.encryption)
        val sb = buildSingBoxOutboundStandardV2RayBean(bean, false) as Outbound_VMessOptions
        assertEquals(bean.encryption, sb.security)
        assertEquals("cert.example.org", sb.tls.server_name)
    }

    @Test
    fun `拒绝空必填列错位选项和无法判断的 TLS 值`() {
        for (row in listOf(
            "n = vmess, , 443, auto, demo",
            "n = vmess, node.example.org, 0, auto, demo",
            "n = vmess, node.example.org, 65536, auto, demo",
            "n = vmess, node.example.org, 443, , demo",
            "n = vmess, node.example.org, 443, auto, \"\"",
            "n = vmess, node.example.org, 443, auto, over-tls=true, obfs=ws",
            "n = vmess, node.example.org, 443, auto, \"over-tls=true\", obfs=ws",
            "n = vmess, node.example.org, 443, auto, demo, over-tls=SYNTHETIC",
            "n = vmess, node.example.org, 443, auto, demo, over-tls=",
            "n = vmess, node.example.org, 443, auto, demo, over-tls=true, over-tls=false",
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) { parseCsvVMess(row) }
            assertFalse(error.message.orEmpty().contains("SYNTHETIC"))
        }
        assertEquals("none", parse("over-tls=false").security)
        assertEquals("tls", parse("over-tls=\"True\"").security)
    }

    @Test
    fun `独立的带引号路径只取引号内的值`() {
        val bean = parse("""obfs-path="/ws?key=a=b"""")
        assertEquals("/ws?key=a=b", bean.path)
        assertEquals("", bean.host)
    }

    @Test
    fun `无引号的路径不带字段名也不覆盖已有 Host`() {
        val bean = parse("tls-host=cdn.example.org, obfs-path=/ws")
        assertEquals("/ws", bean.path)
        assertEquals("cdn.example.org", bean.host)
    }

    @Test
    fun `独立的 Host 不要求尾随换行标记也不生成路径`() {
        val bean = parse("""obfs-header="Host: cdn.example.org:8443"""")
        assertEquals("cdn.example.org:8443", bean.host)
        assertEquals("", bean.path)
        assertEquals("cdn.example.org", parse("Host:cdn.example.org[crlf]Cookie:a=b").host)
    }

    @Test
    fun `保留路径和请求头连写的旧格式`() {
        val bean = parse("""obfs-path="/ws"obfs-header="Host:cdn.example.org[crlf]User-Agent:client[crlf]"""")
        assertEquals("/ws", bean.path)
        assertEquals("cdn.example.org", bean.host)
    }

    @Test
    fun `只识别独立的 Host 头并保留 IPv6 方括号`() {
        val bean = parse("""obfs-header="X-Host:wrong.example[crlf]host: [2001:db8::1]:443[crlf]Accept:*/*"""")
        assertEquals("[2001:db8::1]:443", bean.host)
    }

    @Test
    fun `路径中的逗号不能引入新的传输选项或 Host`() {
        val bean = parse("""obfs-path="/ws,obfs=xhttp?next=Host:example.org", over-tls=true""")
        assertEquals("/ws,obfs=xhttp?next=Host:example.org", bean.path)
        assertEquals("ws", bean.type)
        assertEquals("", bean.host)
        assertEquals("tls", bean.security)
    }

    @Test
    fun `缺少必填列或引号未闭合时拒绝且不回显输入`() {
        val invalid = listOf(
            "n = vmess, SYNTHETIC",
            """n = vmess, node.example.org, 443, auto, SYNTHETIC, obfs-path="/ws""",
        )
        for (csv in invalid) {
            val error = assertThrows(IllegalArgumentException::class.java) { parseCsvVMess(csv) }
            assertFalse(error.message.orEmpty().contains("SYNTHETIC"))
        }
    }

    @Test
    fun `两个核心的 WebSocket 配置使用分列导入的路径和 Host`() {
        val bean = parse("""obfs-path="/ws", obfs-header="Host:cdn.example.org"""")
        val singBox = buildSingBoxOutboundStreamSettings(bean) as V2RayTransportOptions_WebsocketOptions
        assertEquals("/ws", singBox.path)
        assertEquals("cdn.example.org", singBox.headers["Host"])

        val settings = ExternalCoreSettings(logLevel = 0, ipv6Mode = 0, globalAllowInsecure = false)
        val stream = buildXrayOutbound(bean, "127.0.0.1", 20000, settings)["streamSettings"] as Map<*, *>
        val ws = stream["wsSettings"] as Map<*, *>
        assertEquals("/ws", ws["path"])
        assertEquals("cdn.example.org", ws["host"])
    }
}

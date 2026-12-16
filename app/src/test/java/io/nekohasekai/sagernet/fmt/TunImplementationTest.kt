package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.TunImplementation
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.EntityFixtures.vless
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.File
import java.util.Random
import javax.xml.parsers.DocumentBuilderFactory

// 「TUN 实现」的取值与 tun 入站的 stack：默认与不认识的取值（2 曾是 Mixed）都不写，用 sing-box 的默认协议栈
class TunImplementationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun stackOf(implementation: Int): String? {
        val main = vless(1)
        val source = MemoryConfigDataSource(listOf(ProxyGroup(id = 1)), listOf(main), emptyList())
        val record = ProfileRecord.of(main)
        val settings = testConfigSettings().copy(tunImplementation = implementation)
        val input = ConfigInput(
            ConfigBuildMode.RUN, record, settings, ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN),
            emptyMap(), FakeConfigPlatform(tempDir = tmp.newFolder()),
        )
        val random = Random(1)
        val config = JsonParser.parseString(buildConfig(input, ArrayList()) { LocalSocksAuth.generate(random) }.config)
        val tun = config.asJsonObject.getAsJsonArray("inbounds").map { it.asJsonObject }
            .single { it.get("type").asString == "tun" }
        return tun.get("stack")?.asString
    }

    @Test
    fun `默认与旧取值不写 stack，其余照写`() {
        assertEquals(null, stackOf(TunImplementation.DEFAULT))
        assertEquals("system", stackOf(TunImplementation.SYSTEM))
        assertEquals("gvisor", stackOf(TunImplementation.GVISOR))
        assertEquals("2 曾是 Mixed", null, stackOf(2))
    }

    @Test
    fun `设置页的取值与常量一致，各有一条文案`() {
        val arrays = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/arrays.xml")).documentElement.getElementsByTagName("string-array")
        fun items(name: String): List<String> {
            val array = (0 until arrays.length).map { arrays.item(it) as Element }.single { it.getAttribute("name") == name }
            val nodes = array.getElementsByTagName("item")
            return (0 until nodes.length).map { nodes.item(it).textContent }
        }
        assertEquals(TunImplementation.CHOICES, items("tun_implementation_value").map { it.toInt() })
        assertEquals(TunImplementation.CHOICES.size, items("tun_implementation").size)
    }
}

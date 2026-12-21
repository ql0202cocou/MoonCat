package io.nekohasekai.sagernet.fmt

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.fmt.EntityFixtures.socks
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

// 按选择器构建的判断（selectorGroupOf）：构建、快照采集与切换检查共用一个，这里核对判断本身，
// 以及构建结果的 selectorGroupId、快照是否采集选择器成员都与它一致
class SelectorGroupTest {

    @Test
    fun `只有运行模式且分组是选择器时按选择器构建`() {
        val selector = ProxyGroup(id = 1, isSelector = true)
        val plain = ProxyGroup(id = 2)
        assertSame(selector, selectorGroupOf(selector, ConfigBuildMode.RUN))
        assertNull(selectorGroupOf(selector, ConfigBuildMode.TEST))
        assertNull(selectorGroupOf(selector, ConfigBuildMode.EXPORT))
        for (mode in ConfigBuildMode.entries) {
            assertNull(selectorGroupOf(plain, mode))
            assertNull(selectorGroupOf(null, mode))
        }
    }

    @Test
    fun `出站按分组顺序排列，同序按 id，默认仍是选中成员`() {
        val group = ProxyGroup(id = 1, isSelector = true)
        val selected = socks(1, 1).apply { userOrder = 2 }
        val first = socks(7, 1).apply { userOrder = 1 }
        val second = socks(9, 1).apply { userOrder = 1 }
        val record = ProfileRecord.of(selected)
        val source = MemoryConfigDataSource(listOf(group), listOf(selected, second, first), emptyList())
        val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, record, testConfigSettings(),
            ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform()))
        val selector = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("outbounds")
            .map { it.asJsonObject }.single { it["type"].asString == "selector" }
        assertEquals(listOf("socks-7", "socks-9", "socks-1"), selector.getAsJsonArray("outbounds").map { it.asString })
        assertEquals("socks-1", selector["default"].asString)
    }

    private fun named(id: Long, name: String, groupId: Long = 1) =
        ProxyEntity(id = id, groupId = groupId, userOrder = id).putBean(SOCKSBean().apply {
            this.name = name
            serverAddress = "192.0.2.$id"
            serverPort = 1080
            initializeDefaultValues()
        })

    @Test
    fun `成员重名的后缀不与分组前置的自动标签相撞`() {
        // 组外的前置节点 id 为 1，全局标签是 g-1；成员里有两个 "g"、一个显式的 "g-1" 和一个 "p-g-1"
        val front = named(1, "front", groupId = 2)
        val group = ProxyGroup(id = 1, isSelector = true, frontProxy = front.id)
        val members = listOf(named(5, "g"), named(6, "g"), named(7, "g-1"), named(8, "p-g-1"))
        val record = ProfileRecord.of(members[0])
        val source = MemoryConfigDataSource(listOf(group, ProxyGroup(id = 2)), members + front, emptyList())
        val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, record, testConfigSettings(),
            ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform()))
        val outbounds = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("outbounds").map { it.asJsonObject }
        val tags = outbounds.map { it["tag"].asString }
        assertEquals("outbound tags must be unique: $tags", tags.size, tags.toSet().size)
        val selector = outbounds.single { it["type"].asString == "selector" }
        val memberTags = selector.getAsJsonArray("outbounds").map { it.asString }
        assertEquals(listOf("g", "p-g-1", "p-g-1-1", "p-g-1-2"), memberTags)
        // 前置仍是唯一的 g-1，每个成员都经它拨出，没有成员 detour 到自己
        val front1 = outbounds.single { it["tag"].asString == "g-1" }
        assertEquals("socks", front1["type"].asString)
        for (tag in memberTags) {
            assertEquals(tag, "g-1", outbounds.single { it["tag"].asString == tag }["detour"].asString)
        }
    }

    @Test
    fun `单跳链别名与成员共享 tag 时回调保留已选别名`() {
        val group = ProxyGroup(id = 1, isSelector = true)
        val member = socks(1, 1)
        val chain = ProxyEntity(id = 2, groupId = 1, userOrder = 2).putBean(ChainBean().apply {
            initializeDefaultValues()
            proxies = listOf(1L)
        })
        val source = MemoryConfigDataSource(listOf(group), listOf(member, chain), emptyList())
        val main = ProfileRecord.of(chain)
        val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, main, testConfigSettings(),
            ConfigSnapshot.collect(source, main, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform()))
        val tag = result.profileTagMap.getValue(1)
        assertEquals(tag, result.profileTagMap.getValue(2))
        assertEquals(2L, result.profileIdForTag(tag, 2))
        assertEquals(1L, result.profileIdForTag(tag, 1))
        assertEquals(1L, result.profileIdForTag(tag, 999))
        assertNull(result.profileIdForTag("missing", 1))
        // 没有匹配别名时也不能由 map 的插入顺序决定。
        val reversed = ConfigBuildResult(result.config, result.externalChains, result.mainEntId,
            result.traffic, result.profileTagMap, result.selectorGroupId,
            selectorMemberTags = linkedMapOf(2L to tag, 1L to tag))
        assertEquals(1L, reversed.profileIdForTag(tag, 999))
    }

    @Test
    fun `选择器回调只匹配本组成员，即使组外规则目标共用标签`() {
        val group = ProxyGroup(id = 1, isSelector = true)
        val selected = socks(7, 1)
        val target = socks(1, 2)
        val chain = ProxyEntity(id = 16, groupId = 1, userOrder = 2).putBean(ChainBean().apply {
            initializeDefaultValues()
            proxies = listOf(target.id)
        })
        val rule = RuleEntity(id = 1, enabled = true, domains = "example.org", outbound = target.id)
        val source = MemoryConfigDataSource(listOf(group, ProxyGroup(id = 2)), listOf(selected, chain, target), listOf(rule))
        val main = ProfileRecord.of(selected)
        val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, main, testConfigSettings(),
            ConfigSnapshot.collect(source, main, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform()))
        val tag = result.profileTagMap.getValue(target.id)
        assertEquals(tag, result.selectorMemberTags.getValue(chain.id))
        assertNull(result.selectorMemberTags[target.id])
        assertEquals(chain.id, result.profileIdForTag(tag, selected.id))
        assertEquals(chain.id, result.profileIdForTag(tag, target.id))
    }

    @Test
    fun `指向选中成员的规则用成员自己的 tag，切换选择器后不跟着走`() {
        val group = ProxyGroup(id = 1, isSelector = true)
        val selected = socks(1, 1)
        val other = socks(2, 1)
        val toSelected = RuleEntity(id = 1, enabled = true, domains = "selected.example.org", outbound = selected.id)
        val toProxy = RuleEntity(id = 2, enabled = true, domains = "proxy.example.org", outbound = 0)
        val source = MemoryConfigDataSource(listOf(group), listOf(selected, other), listOf(toSelected, toProxy))
        val main = ProfileRecord.of(selected)
        // 测速不加用户规则
        for (mode in listOf(ConfigBuildMode.RUN, ConfigBuildMode.EXPORT)) {
            val result = buildConfig(ConfigInput(mode, main, testConfigSettings(),
                ConfigSnapshot.collect(source, main, mode), emptyMap(), FakeConfigPlatform()))
            val rules = JsonParser.parseString(result.config).asJsonObject.getAsJsonObject("route")
                .getAsJsonArray("rules").map { it.asJsonObject }
            fun outboundFor(domain: String) = rules.single { it.toString().contains(domain) }["outbound"].asString
            // 只有运行模式建选择器；导出时选中的节点就是 proxy
            val expected = if (mode == ConfigBuildMode.RUN) "socks-1" else TAG_PROXY
            assertEquals(mode.name, expected, outboundFor("selected.example.org"))
            // 规则选「代理」时仍跟着选择器走
            assertEquals(mode.name, TAG_PROXY, outboundFor("proxy.example.org"))
        }
    }

    private fun vmessMux(id: Long, userOrder: Long) = ProxyEntity(id = id, groupId = 1, userOrder = userOrder)
        .putBean(VMessBean().apply {
            name = "vmess-$id"
            serverAddress = "v$id.example.com"
            serverPort = 443
            uuid = "00000000-0000-0000-0000-0000000000%02x".format(id)
            alterId = 0
            initializeDefaultValues()
            enableMux = true
        })

    @Test
    fun `成员名避开前置节点两种多路复用状态生成的标签`() {
        // SOCKS 出口让前置开启多路复用，VMess 出口自己用了多路复用，前置就不开。后建的前置标签带后缀。
        for (muxFirst in listOf(false, true)) {
            val front = vmessMux(1, 1).apply { groupId = 2 }
            val group = ProxyGroup(id = 1, isSelector = true, frontProxy = front.id)
            val variant = if (muxFirst) "g-1-mux" else "g-1-plain"
            val socks = named(2, variant)
            val vmess = vmessMux(3, userOrder = if (muxFirst) 1 else 3)
            val similar = named(4, "$variant-extra")
            val source = MemoryConfigDataSource(listOf(group, ProxyGroup(id = 2)),
                listOf(front, socks, vmess, similar), emptyList())
            val main = ProfileRecord.of(socks)
            val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, main, testConfigSettings(),
                ConfigSnapshot.collect(source, main, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform()))
            val outbounds = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("outbounds")
            val byTag = outbounds.map { it.asJsonObject }.associateBy { it["tag"].asString }
            assertEquals("标签重复：$variant", outbounds.size(), byTag.size)
            assertEquals("p-$variant", result.selectorMemberTags[socks.id])
            assertEquals("$variant-extra", result.selectorMemberTags[similar.id])

            fun detour(member: ProxyEntity) = byTag.getValue(result.selectorMemberTags.getValue(member.id))["detour"].asString
            assertEquals(if (muxFirst) variant else "g-1", detour(socks))
            assertEquals(if (muxFirst) "g-1" else variant, detour(vmess))
            assertEquals("h2mux", byTag.getValue(detour(socks))["multiplex"].asJsonObject["protocol"].asString)
            assertNull(byTag.getValue(detour(vmess))["multiplex"])
        }
    }

    @Test
    fun `链与单独使用的入口按各自的多路复用建出站，与成员顺序无关`() {
        // A（1）是链 C（3）的入口、B（2）是出口，三者都在同一选择器组里；两种顺序先建链或先建 A
        for (chainFirst in listOf(true, false)) {
            val group = ProxyGroup(id = 1, isSelector = true)
            val entry = vmessMux(1, userOrder = if (chainFirst) 3 else 1)
            val exit = vmessMux(2, userOrder = 2)
            val chain = ProxyEntity(id = 3, groupId = 1, userOrder = if (chainFirst) 1 else 3).putBean(ChainBean().apply {
                initializeDefaultValues()
                proxies = listOf(entry.id, exit.id)
            })
            val source = MemoryConfigDataSource(listOf(group), listOf(entry, exit, chain), emptyList())
            val main = ProfileRecord.of(entry)
            val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, main, testConfigSettings(),
                ConfigSnapshot.collect(source, main, ConfigBuildMode.RUN), emptyMap(), FakeConfigPlatform()))
            val outbounds = JsonParser.parseString(result.config).asJsonObject.getAsJsonArray("outbounds")
                .map { it.asJsonObject }.associateBy { it["tag"].asString }
            fun mux(tag: String) = outbounds.getValue(tag).getAsJsonObject("multiplex")?.get("protocol")?.asString
            val at = "chainFirst=$chainFirst"
            // 单独使用的 A 带多路复用
            assertEquals(at, "h2mux", mux(result.selectorMemberTags.getValue(entry.id)))
            // 链上只有出口带多路复用，入口不带
            val chainExit = outbounds.getValue(result.selectorMemberTags.getValue(chain.id))
            assertEquals(at, "h2mux", mux(chainExit["tag"].asString))
            val chainEntry = chainExit["detour"].asString
            assertNull(at, mux(chainEntry))
            assertEquals(at, "v1.example.com", outbounds.getValue(chainEntry)["server"].asString)
            assertEquals(at, outbounds.size, outbounds.values.map { it["tag"].asString }.distinct().size)
        }
    }

    @Test
    fun `构建结果的 selectorGroupId 与快照采集的成员都跟着同一个判断`() {
        for (isSelector in listOf(true, false)) {
            for (mode in ConfigBuildMode.entries) {
                val group = ProxyGroup(id = 1, isSelector = isSelector)
                val main = socks(1, 1)
                val source = MemoryConfigDataSource(listOf(group), listOf(main, socks(2, 1)), emptyList())
                val record = ProfileRecord.of(main)
                val snapshot = ConfigSnapshot.collect(source, record, mode)
                val settings = testConfigSettings(enableClashAPI = false)
                val result = buildConfig(ConfigInput(mode, record, settings, snapshot, emptyMap(), FakeConfigPlatform()))

                val expected = selectorGroupOf(group, mode)
                val at = "isSelector=$isSelector mode=$mode"
                assertEquals(at, expected?.id ?: -1L, result.selectorGroupId)
                if (expected != null) {
                    // 选择器成员 2 进了引用闭包，也成了选择器里的一项
                    assertEquals(at, 2L, snapshot.profile(2)!!.id)
                    assertEquals(at, setOf(1L, 2L), result.profileTagMap.keys)
                } else {
                    // 不按选择器构建时成员不采集，查它就是采集范围之外
                    assertThrows(at, ConfigInputScopeException::class.java) { snapshot.profile(2) }
                }
            }
        }
    }
}

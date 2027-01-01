package io.nekohasekai.sagernet.group

import android.widget.TextView
import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ClashImportException
import io.nekohasekai.sagernet.fmt.ConfigBuildMode
import io.nekohasekai.sagernet.fmt.ConfigInput
import io.nekohasekai.sagernet.fmt.ConfigSnapshot
import io.nekohasekai.sagernet.fmt.EntityFixtures.socks
import io.nekohasekai.sagernet.fmt.FakeConfigPlatform
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.fmt.MemoryConfigDataSource
import io.nekohasekai.sagernet.fmt.ProfileRecord
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2Json
import io.nekohasekai.sagernet.fmt.selectorMemberUnchanged
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.testConfigSettings
import io.nekohasekai.sagernet.fmt.toUniversalLink
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.HOST
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.hopping
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.pinned
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.realm
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.ss
import io.nekohasekai.sagernet.ktx.SubscriptionFoundException
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.uitest.UiTestBase
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test

class SubscriptionUpdateTest : UiTestBase() {
    @Before
    @After
    fun resetFileProviderRoots() {
        // Robolectric 每例换缓存目录，FileProvider 的静态路径缓存却随沙箱复用。
        (FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as MutableMap<*, *>).clear()
    }

    @Test
    fun streetFooterFollowsSubscriptionRenameWithoutReselecting() {
        DataStore.streetUi = true
        DataStore.rulesFirstCreate = true
        val fixture = SubscriptionUpdateFixture("links", "unique", 1)
        ui.offMain { fixture.prepare() }
        try {
            val id = ui.bg {
                fixture.file.writeText(fixture.text())
                fixture.update()
                ProfileRepository.getProfilesByGroup(fixture.groupId).single().id
            }
            DataStore.selectedGroup = fixture.groupId
            DataStore.selectedProxy = id
            val main = ui.launch<MainActivity>().get()
            val name = main.findViewById<TextView>(R.id.street_profile)
            assertEquals("node-0", name.text.toString())
            // 订阅整批写库，不发逐行 onUpdated。页面不切换，选中 ID 也不变。
            fixture.file.writeText(fixture.text().replace("#node-0", "#renamed"))
            val report = ui.viaWorker { runBlocking { fixture.update() } }
            assertEquals(1, report.updated)
            assertEquals(id, DataStore.selectedProxy)
            assertEquals("renamed", ui.offMain { ProfileRepository.getProfile(id)!!.displayName() })
            assertEquals("renamed", name.text.toString())
        } finally {
            ui.finishActivities()
            ui.offMain { fixture.cleanup() }
        }
    }

    @Test
    fun selectorRebuildsAfterSubscriptionReplacesEndpointInPlace() = ui.bg {
        val fixture = SubscriptionUpdateFixture("yaml", "unique", 2)
        fixture.prepare()
        try {
            fixture.file.writeText(fixture.text())
            fixture.update()
            val group = GroupRepository.getGroup(fixture.groupId)!!.apply { isSelector = true }
            GroupRepository.updateGroup(group)
            val rows = ProfileRepository.getProfilesByGroup(group.id)
            val source = MemoryConfigDataSource(listOf(group), rows, emptyList())
            val record = ProfileRecord.of(rows.first())
            val snapshot = ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN)
            val running = buildConfig(ConfigInput(ConfigBuildMode.RUN, record, testConfigSettings(), snapshot,
                emptyMap(), FakeConfigPlatform()))
            val target = rows.last().id
            assertTrue(running.selectorMemberUnchanged(target))
            fixture.file.writeText(fixture.text(port = 8443))
            fixture.update()
            assertEquals(8443, ProfileRepository.getProfile(target)!!.requireBean().serverPort)
            assertFalse(running.selectorMemberUnchanged(target))
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun importedProfilesSurviveSubscriptionRefreshWhenNoBasicGroupExists() = ui.bg {
        val fixture = SubscriptionUpdateFixture("yaml", "unique", 2)
        fixture.prepare()
        try {
            DataStore.selectedGroup = fixture.groupId
            fixture.file.writeText(fixture.text())
            fixture.update()
            val manual = ProfileRepository.importProfiles(listOf(socks(7).requireBean())).single()
            val target = manual.groupId
            repeat(2) { assertEquals(0, fixture.update().deleted) }
            assertNotNull(ProfileRepository.getProfile(manual.id))
            assertEquals(GroupType.BASIC, GroupRepository.getGroup(target)?.type)
            assertEquals(target, GroupRepository.preferredImportGroupId())
            assertEquals(2, GroupRepository.getAllGroups().size)
            fixture.verify(443)
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun manualSaveRechecksGroupAfterDeletionOrConversionToSubscription() = ui.bg {
        val original = GroupRepository.createGroup(ProxyGroup(name = "original"))
        val second = GroupRepository.createGroup(ProxyGroup(name = "second"))
        DataStore.selectedGroup = second.id
        val preferred = requireNotNull(GroupRepository.preferredImportGroupId())
        assertEquals(second.id, preferred)
        GroupRepository.deleteGroup(preferred)
        val batch = ProfileRepository.importProfiles(listOf(socks(1).requireBean(), socks(2).requireBean()), preferred)
        assertEquals(listOf(original.id, original.id), batch.map { it.groupId })
        GroupRepository.updateGroup(original.apply { type = GroupType.SUBSCRIPTION })
        val saved = ProfileRepository.importProfiles(listOf(socks(3).requireBean()), original.id).single()
        assertEquals(GroupType.BASIC, GroupRepository.getGroup(saved.groupId)?.type)
        assertEquals(2L, ProfileRepository.countProfilesByGroup(original.id))
        assertEquals(2, GroupRepository.getAllGroups().size)
    }

    private fun jsonSubscription(deduplicate: Boolean = false, block: suspend SubscriptionUpdateFixture.() -> Unit) = ui.bg {
        val fixture = SubscriptionUpdateFixture("json", if (deduplicate) "duplicates" else "unique", 2)
        fixture.prepare()
        try {
            fixture.block()
        } finally {
            fixture.cleanup()
        }
    }

    private suspend fun SubscriptionUpdateFixture.selectWithTraffic(row: ProxyEntity) {
        DataStore.selectedProxy = row.id
        SagerDatabase.proxyDao.addTraffic(row.id, 123, 456, row.trafficEpoch)
        SagerDatabase.proxyDao.updateStatus(row.id, 1, 80, null)
        GroupRepository.updateGroup(GroupRepository.getGroup(groupId)!!.copy(frontProxy = row.id))
    }

    private suspend fun SubscriptionUpdateFixture.forceResolve() {
        val group = GroupRepository.getGroup(groupId)!!
        group.subscription!!.forceResolve = true
        GroupRepository.updateGroup(group)
    }

    private fun SubscriptionUpdateFixture.assertSelectedRow(old: ProxyEntity, row: ProxyEntity, ping: Int) {
        assertEquals(old.id, row.id)
        assertEquals(old.id, DataStore.selectedProxy)
        assertEquals(old.id, GroupRepository.getGroup(groupId)!!.frontProxy)
        assertEquals(123L, row.tx)
        assertEquals(456L, row.rx)
        assertEquals(ping, row.ping)
        assertEquals(old.requireBean().customOutboundJson, row.requireBean().customOutboundJson)
        assertEquals(old.requireBean().customConfigJson, row.requireBean().customConfigJson)
    }

    private suspend fun SubscriptionUpdateFixture.builtOutbound(row: ProxyEntity): JSONObject {
        val group = GroupRepository.getGroup(groupId)!!
        val main = ProfileRecord.of(row)
        val source = MemoryConfigDataSource(listOf(group), listOf(row), emptyList())
        val snap = ConfigSnapshot.collect(source, main, ConfigBuildMode.RUN)
        val built = buildConfig(ConfigInput(ConfigBuildMode.RUN, main, testConfigSettings(), snap,
            emptyMap(), FakeConfigPlatform()))
        val outbounds = JSONObject(built.config).getJSONArray("outbounds")
        return (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            .single { it.optString("tag") == "proxy" }
    }

    private fun masqueNode() = JSONObject().put("type", "masque-client")
        .put("server", "192.0.2.10").put("server_port", 443)
        .put("tls", JSONObject().put("enabled", true).put("server_name", "edge.example.org"))

    @Test fun reorderedMasqueTagsKeepSelectedEndpoint() = reorderMasque("tag")

    @Test fun reorderedMasqueRemarksKeepSelectedEndpoint() = reorderMasque("remarks")

    @Test fun explicitMasqueNumberDoesNotBreakOrdinaryEdits() = jsonSubscription {
        val a = masqueNode().put("tag", "Edge")
        val b = masqueNode().put("tag", "Edge (1)").put("server", "192.0.2.11")
        file.writeText("[$a,$b]")
        update()
        val first = ProfileRepository.getProfilesByGroup(groupId).first()
        selectWithTraffic(first)
        a.put("server_port", 8443)
        file.writeText("[$b,$a]")
        assertEquals(0, update().deleted)
        assertSelectedRow(first, ProfileRepository.getProfilesByGroup(groupId).last(), 0)
        a.put("server_port", 443)
        file.writeText("[$a]")
        assertEquals(1, update().deleted)
        assertSelectedRow(first, ProfileRepository.getProfilesByGroup(groupId).single(), 0)
    }

    private fun reorderMasque(label: String) = jsonSubscription {
        val a = masqueNode().put(label, "Edge")
        val b = masqueNode().put(label, "Edge").put("server", "192.0.2.11")
        file.writeText("[$a,$b]")
        update()
        val (first, second) = ProfileRepository.getProfilesByGroup(groupId)
        first.requireBean().customOutboundJson = """{"tcp_fast_open":true}"""
        assertTrue(ProfileRepository.updateProfile(first))
        selectWithTraffic(first)
        assertEquals(0, update().changed)

        file.writeText("[$b,$a]")
        val report = update()
        assertEquals(0, report.added)
        assertEquals(0, report.deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(listOf(second.id, first.id), rows.map { it.id })
        assertEquals("192.0.2.10", JSONObject(rows.last().configBean!!.config).getString("server"))
        assertSelectedRow(first, rows.last(), 80)
        assertEquals(0, update().changed)

        // 撤下排在前面的成员后，保留的节点会失去自动序号。
        file.writeText("[$a]")
        assertEquals(1, update().deleted)
        assertSelectedRow(first, ProfileRepository.getProfilesByGroup(groupId).single(), 80)
    }

    @Test fun masqueRemarksUpgradePreservesLocalState() =
        checkMasqueUpgrade(masqueNode().put("remarks", "Edge"))

    @Test fun masqueQuotedPortUpgradePreservesLocalState() =
        checkMasqueUpgrade(masqueNode().put("server_port", "443").put("tag", "Edge"))

    @Test fun ambiguousMasqueUpgradeLeavesOldDataIntact() = ambiguousMasqueUpgrade("443")

    @Test fun ambiguousMasqueRenameLeavesOldDataIntact() = ambiguousMasqueUpgrade(443)

    private fun ambiguousMasqueUpgrade(port: Any) = jsonSubscription {
        val node = masqueNode().put("server_port", port)
        val a = JSONObject(node.toString()).put("tag", "A")
        val b = JSONObject(node.toString()).put("tag", "B")
        val old = ProfileRepository.createProfile(groupId, a.singBoxOutbound(null))
        selectWithTraffic(old)
        file.writeText(JSONArray().put(b).put(a).toString())
        val before = snapshot()
        assertTrue(runCatching { update() }.exceptionOrNull() is IllegalStateException)
        assertEquals(before, snapshot())
    }

    private fun checkMasqueUpgrade(node: JSONObject) = jsonSubscription {
        // 1.9.5 的独立对象按原文入库，没有把 tag 或 remarks 取作名称。
        val old = ProfileRepository.createProfile(groupId, node.singBoxOutbound(null).apply {
            customOutboundJson = """{"tcp_fast_open":true}"""
            customConfigJson = """{"log":{"disabled":true}}"""
        })
        selectWithTraffic(old)
        file.writeText(node.toString())
        repeat(2) {
            val report = update()
            assertEquals(0, report.added)
            assertEquals(0, report.deleted)
            assertEquals(if (it == 0) 1 else 0, report.updated)
            val row = ProfileRepository.getProfilesByGroup(groupId).single()
            assertSelectedRow(old, row, 0)
            assertEquals("Edge", row.displayName())
            val saved = JSONObject(row.configBean!!.config)
            assertFalse(saved.has("remarks"))
            assertEquals(443, saved.get("server_port"))
            assertEquals("edge.example.org", saved.getJSONObject("tls").getString("server_name"))
        }
    }

    @Test fun brokenOutboundOrEndpointContainersCannotDeleteOtherRows() = jsonSubscription {
        val socks = JSONObject().put("type", "socks").put("tag", "Socks")
            .put("server", "192.0.2.12").put("server_port", 1080)
        val valid = JSONObject().put("outbounds", JSONArray().put(socks))
            .put("endpoints", JSONArray().put(masqueNode().put("tag", "Edge")))
        file.writeText(valid.toString())
        update()
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, rows.size)
        selectWithTraffic(rows.first())
        val before = snapshot()
        for (section in listOf("outbounds", "endpoints")) {
            for (invalid in listOf(socks, JSONObject.NULL, "invalid")) {
                val broken = JSONObject(valid.toString()).put(section, invalid)
                val mixed = JSONArray().put(socks).put(broken)
                for (input in listOf(broken.toString(), mixed.toString(),
                    android.util.Base64.encodeToString(mixed.toString().toByteArray(), android.util.Base64.NO_WRAP))) {
                    file.writeText(input)
                    assertTrue(runCatching { update() }.exceptionOrNull() is InvalidSubscriptionSection)
                    assertEquals(before, snapshot())
                }
            }
        }
        // 容器形态正确时仍跳过单个坏节点。
        valid.getJSONArray("endpoints").put(masqueNode().put("server_port", 0))
        file.writeText(valid.toString())
        assertEquals(0, update().deleted)
    }

    @Test
    fun legacySocksAddressCannotBeClaimedByExplicitTag() = checkSocksTagCollision(true)

    @Test
    fun addingExplicitTagDuringUpgradeKeepsResolvedSocksAccount() = checkSocksTagCollision(false)

    @Test
    fun legacySocksSameResolvedConfigKeepsBothAddressAndExplicitTag() =
        checkSocksTagCollision(alreadyPresent = true, sameAccount = true)

    private fun checkSocksTagCollision(alreadyPresent: Boolean, sameAccount: Boolean = false) = jsonSubscription {
        forceResolve()
        val a = "socks5://one:test@localhost:443"
        val b = if (sameAccount) "socks5://one:test@127.0.0.1:443#127.0.0.1:443"
            else "socks5://two:test@127.0.0.1:8443#127.0.0.1:443"
        // 1.9.4 先把 A 解析成 IP，随后按原顺序给 B 的显式标签追加序号。两行都没有来源摘要。
        val selected = ProfileRepository.createProfile(groupId, parseSOCKS(a).apply { serverAddress = "127.0.0.1" })
        val second = if (alreadyPresent) ProfileRepository.createProfile(groupId, parseSOCKS(b).apply {
            name = "127.0.0.1:443 (1)"
        }) else null
        selectWithTraffic(selected)
        file.writeText("$a\n$b")
        val report = update()
        assertEquals(0, report.deleted)
        assertEquals(if (alreadyPresent) 0 else 1, report.added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, rows.size)
        assertSelectedRow(selected, rows.first(), 80)
        assertEquals(selected.requireBean(), rows.first().requireBean())
        if (second != null) assertEquals(second.id, rows.last().id)
        assertEquals(parseSOCKS(b).applyDefaultValues(), rows.last().requireBean())
        assertEquals(0L, rows.last().tx)
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyAnonymousSocksKeepsLocalOverridesAndStatus() = jsonSubscription {
        forceResolve()
        val link = "socks5://one:test@127.0.0.1:443"
        val old = ProfileRepository.createProfile(groupId, parseSOCKS(link).apply {
            customOutboundJson = """{"tcp_fast_open":true}"""
            customConfigJson = """{"log":{"disabled":true}}"""
        })
        selectWithTraffic(old)
        file.writeText(link)
        repeat(2) {
            assertEquals(0, update().changed)
            val row = ProfileRepository.getProfilesByGroup(groupId).single()
            assertSelectedRow(old, row, 80)
            assertEquals(old.requireBean(), row.requireBean())
            assertNotNull(row.subscriptionSource)
        }
    }

    @Test
    fun legacySocksKeepsPublishedOverridesDistinct() = jsonSubscription {
        forceResolve()
        fun profile(resolver: String) = parseSOCKS("socks5://one:test@127.0.0.1:443").applyDefaultValues().apply {
            customOutboundJson = JSONObject().put("domain_resolver", resolver).toString()
        }
        val a = profile("dns-remote")
        val b = profile("dns-direct")
        val old = ProfileRepository.createProfile(groupId, a)
        selectWithTraffic(old)
        file.writeText("${b.toUniversalLink()}\n${a.toUniversalLink()}")
        assertEquals(1, update().added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertSelectedRow(old, rows.last(), 80)
        assertEquals(b, rows.first().requireBean())
        assertEquals(0, update().changed)
    }

    @Test
    fun legacySocksDoesNotTransferOverridesToAnotherAccount() = jsonSubscription {
        forceResolve()
        val old = ProfileRepository.createProfile(groupId, parseSOCKS("socks5://one:test@127.0.0.1:443").apply {
            customOutboundJson = """{"tcp_fast_open":true}"""
        })
        file.writeText("socks5://two:test@127.0.0.1:443")
        assertEquals(1, update().deleted)
        assertNull(ProfileRepository.getProfile(old.id))
        assertTrue(ProfileRepository.getProfilesByGroup(groupId).single().requireBean().customOutboundJson.isEmpty())
    }

    @Test
    fun forcedAddressCollisionDoesNotMoveSocksSelectionOrTraffic() = jsonSubscription {
        forceResolve()
        file.writeText("socks5://one:test@localhost:443\nsocks5://two:test@127.0.0.1:443")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, old.size)
        // 模拟旧库升级后的首轮，旧行还没有原始地址的摘要。
        old.forEach { SagerDatabase.proxyDao.updateSubscriptionSource(it.id, null) }
        selectWithTraffic(old.first())
        repeat(2) {
            assertEquals(0, update().changed)
            val current = ProfileRepository.getProfilesByGroup(groupId)
            assertEquals(old.map { it.id }, current.map { it.id })
            assertEquals(old.map { it.requireBean() }, current.map { it.requireBean() })
            assertEquals(old.first().id, DataStore.selectedProxy)
            assertEquals(old.first().id, GroupRepository.getGroup(groupId)!!.frontProxy)
            assertEquals(123L, current.first().tx)
            assertEquals(80, current.first().ping)
        }
    }

    @Test
    fun sameResolvedShadowsocksKeepsBothSourcesEvenWhenReordered() = jsonSubscription {
        forceResolve()
        val domain = ss().put("server", "localhost").apply { remove("tag") }
        val literal = JSONObject(domain.toString()).put("server", "127.0.0.1")
        file.writeText("[$domain,$literal]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, old.size)
        selectWithTraffic(old.last())
        assertEquals(0, update().changed)
        file.writeText("[$literal,$domain]")
        assertEquals(0, update().deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.map { it.id }.reversed(), rows.map { it.id })
        assertEquals(123L, rows.first().tx)
        assertEquals(old.last().id, DataStore.selectedProxy)
        assertEquals(0, update().changed)
    }

    @Test
    fun explicitTagCannotClaimPreResolutionNumberOrItsOverrides() = jsonSubscription {
        forceResolve()
        val a = ss().put("server", "localhost").apply { remove("tag") }
        val b = JSONObject(a.toString()).put("password", "test2")
        val c = ss("localhost:443 (1)").put("server", "127.0.0.1").put("server_port", 8443)
        file.writeText("[$a,$b]")
        update()
        val selected = ProfileRepository.getProfilesByGroup(groupId).last()
        selected.requireBean().customOutboundJson = """{"tcp_fast_open":true}"""
        assertTrue(ProfileRepository.updateProfile(selected))
        selectWithTraffic(selected)
        file.writeText("[$a,$b,$c]")
        assertEquals(1, update().added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(selected.id, rows[1].id)
        assertEquals(selected.requireBean(), rows[1].requireBean())
        assertEquals(123L, rows[1].tx)
        assertEquals(80, rows[1].ping)
        assertEquals("localhost:443 (1)", rows.last().displayName())
        assertTrue(rows.last().requireBean().customOutboundJson.isEmpty())
        assertEquals(0, update().changed)
    }

    @Test
    fun firstRefreshAfterUpgradeProtectsNumberedAccountBeforeItHasASourceDigest() = jsonSubscription {
        forceResolve()
        val a = ss().put("server", "localhost").apply { remove("tag") }
        val b = JSONObject(a.toString()).put("password", "test2")
        val c = ss("localhost:443 (1)").put("server", "127.0.0.1").put("server_port", 8443)
        val old = listOf(a, b).mapIndexed { index, node ->
            ProfileRepository.createProfile(groupId, node.parseShadowsocks().apply {
                serverAddress = "127.0.0.1"
                if (index == 1) name = "localhost:443 (1)"
            })
        }
        selectWithTraffic(old.last())
        file.writeText("[$a,$b,$c]")
        assertEquals(1, update().added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.map { it.id }, rows.take(2).map { it.id })
        assertEquals(123L, rows[1].tx)
        assertEquals(80, rows[1].ping)
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyResolvedAccountHonorsLocalResolverOnFirstRefresh() = jsonSubscription {
        forceResolve()
        val node = ss().put("server", "localhost").apply { remove("tag") }
        val old = ProfileRepository.createProfile(groupId, node.parseShadowsocks().apply {
            serverAddress = "127.0.0.1"
            customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        })
        file.writeText("[$node]")
        assertEquals(0, update().deleted)
        assertEquals(0, GroupUpdater.progress[groupId]!!.max)
        assertEquals("localhost", builtOutbound(ProfileRepository.getProfile(old.id)!!).getString("server"))
        assertEquals(0, update().changed)
    }

    @Test
    fun enablingResolutionDoesNotTransferLiteralShadowsocksToAnotherHost() = checkLiteralSource(false)

    @Test
    fun enablingResolutionDoesNotTransferLiteralRawOutboundToAnotherHost() = checkLiteralSource(true)

    private fun checkLiteralSource(raw: Boolean) = jsonSubscription {
        val node = ss().put("server", "192.0.2.70").apply {
            remove("tag")
            if (raw) put("udp_over_tcp", true)
        }
        file.writeText("[$node]")
        update()
        val previous = ProfileRepository.getProfilesByGroup(groupId).single()
        previous.requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(previous))
        selectWithTraffic(previous)
        assertEquals(0, update().changed)

        forceResolve()
        file.writeText("[${node.put("server", "localhost")}]")
        val report = update()
        assertEquals(1, report.deleted)
        assertEquals(1, report.added)
        assertNull(ProfileRepository.getProfile(previous.id))
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals(0L, row.tx)
        assertEquals(0L, DataStore.selectedProxy)
        assertEquals(-1L, GroupRepository.getGroup(groupId)!!.frontProxy)
        assertTrue(row.requireBean().customOutboundJson.isEmpty())
        assertEquals(1, GroupUpdater.progress[groupId]!!.max)
        assertEquals(0, update().changed)
    }

    @Test
    fun enablingResolutionDoesNotMergeLiteralWithDomainResolvingToSameIp() = jsonSubscription {
        val node = ss().put("server", "127.0.0.1").apply { remove("tag") }
        file.writeText("[$node]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        selectWithTraffic(old)
        forceResolve()
        file.writeText("[${node.put("server", "localhost")}]")
        assertEquals(1, update().deleted)
        assertNull(ProfileRepository.getProfile(old.id))
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals("127.0.0.1", row.requireBean().serverAddress)
        assertEquals(0L, row.tx)
    }

    @Test
    fun literalKeepsOwnOverridesWhenResolutionIsToggled() = jsonSubscription {
        val node = ss().put("server", "192.0.2.70").apply { remove("tag") }
        file.writeText("[$node]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        old.requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(old))
        selectWithTraffic(old)
        for (enabled in listOf(true, false, true)) {
            val group = GroupRepository.getGroup(groupId)!!
            group.subscription!!.forceResolve = enabled
            GroupRepository.updateGroup(group)
            assertEquals(0, update().changed)
            assertSelectedRow(old, ProfileRepository.getProfilesByGroup(groupId).single(), 80)
        }
    }

    @Test
    fun sourceSurvivesDisablingResolutionAndDoesNotFollowAnUnrelatedHost() = jsonSubscription {
        forceResolve()
        val node = ss().put("server", "localhost").apply { remove("tag") }
        file.writeText("[$node]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        assertNotNull(old.subscriptionSource)
        val group = GroupRepository.getGroup(groupId)!!
        group.subscription!!.forceResolve = false
        GroupRepository.updateGroup(group)
        assertEquals(0, update().deleted)
        val unforced = ProfileRepository.getProfile(old.id)!!
        assertEquals("localhost", unforced.requireBean().serverAddress)
        assertNull(unforced.subscriptionSource)
        forceResolve()
        assertEquals(0, update().deleted)
        file.writeText("[${node.put("server", "127.0.0.1")}]")
        assertEquals(1, update().deleted)
        assertNull(ProfileRepository.getProfile(old.id))
    }

    @Test
    fun sourceDigestStaysInItsGroupAndOutOfBackupBytes() = jsonSubscription {
        forceResolve()
        val node = ss().put("server", "localhost").apply { remove("tag") }
        file.writeText("[$node]")
        update()
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertNotNull(row.subscriptionSource)
        assertEquals(false, row.outboundJsonLocal)
        assertEquals(false, row.configJsonLocal)
        val restored = KryoConverters.deserialize(ProxyEntity(), KryoConverters.serialize(row))
        assertNull(restored.subscriptionSource)
        assertNull(restored.outboundJsonLocal)
        assertNull(restored.configJsonLocal)
        // 只能移进普通分组
        val other = GroupRepository.createGroup(ProxyGroup(name = "move target"))
        try {
            assertEquals(other.id, ProfileRepository.moveProfile(row.id, other.id)?.groupId)
            val moved = ProfileRepository.getProfile(row.id)!!
            assertNull(moved.subscriptionSource)
            assertNull(moved.outboundJsonLocal)
            assertNull(moved.configJsonLocal)
        } finally {
            GroupRepository.deleteGroup(other.id)
        }
    }

    @Test
    fun universalLinkKeepsItsPublishedOverrideAndIdentity() = jsonSubscription(deduplicate = true) {
        fun link(resolver: String) = ss().parseShadowsocks().apply {
            customOutboundJson = JSONObject().put("domain_resolver", resolver).toString()
        }.toUniversalLink()
        val first = link("dns-remote")
        val second = link("dns-direct")
        file.writeText(first)
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        selectWithTraffic(old)
        repeat(2) { assertEquals(0, update().changed) }
        file.writeText("$second\n$first")
        assertEquals(1, update().added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.id, rows.last().id)
        assertEquals(old.requireBean(), rows.last().requireBean())
        assertNotEquals(rows.first().requireBean(), rows.last().requireBean())
        assertEquals(123L, rows.last().tx)
        assertEquals(0, update().changed)
    }

    @Test
    fun withdrawnTrojanTlsOverrideDoesNotFollowRename() = checkWithdrawnTlsOverride("after")

    @Test
    fun withdrawnTrojanTlsOverrideDoesNotSurviveSameName() = checkWithdrawnTlsOverride("before")

    @Test
    fun legacyTrojanWithUnverifiedOverrideCannotTransferItByRename() =
        checkWithdrawnTlsOverride("after", legacy = true)

    private fun checkWithdrawnTlsOverride(name: String, legacy: Boolean = false) = jsonSubscription {
        val base = "trojan://demo@$HOST:443"
        val published = RawUpdater.parseRaw("$base#before")!!.single().apply {
            customOutboundJson = """{"tls":{"insecure":true}}"""
            customConfigJson = """{"log":{"disabled":true}}"""
        }
        if (legacy) {
            ProfileRepository.createProfile(groupId, published)
        } else {
            file.writeText(published.toUniversalLink())
            update()
            assertEquals(0, update().changed)
        }
        fun row() = ProfileRepository.getProfilesByGroup(groupId).single()
        assertTrue(builtOutbound(row()).getJSONObject("tls").getBoolean("insecure"))
        file.writeText("$base#$name")
        update()
        val current = row()
        val out = builtOutbound(current)
        assertTrue(out.getJSONObject("tls").getBoolean("enabled"))
        assertFalse(out.getJSONObject("tls").optBoolean("insecure"))
        assertTrue(current.requireBean().customOutboundJson.isEmpty())
        assertTrue(current.requireBean().customConfigJson.isEmpty())
        assertEquals(0, update().changed)
    }

    @Test
    fun withdrawnServerOverrideDoesNotFollowRenamedSocksLink() = jsonSubscription {
        val base = "socks5://one:test@192.0.2.5:443"
        val published = parseSOCKS("$base#before").applyDefaultValues().apply {
            customOutboundJson = """{"server":"192.0.2.90","server_port":8443}"""
        }
        file.writeText(published.toUniversalLink())
        update()
        file.writeText("$base#after")
        update()
        val out = builtOutbound(ProfileRepository.getProfilesByGroup(groupId).single())
        assertEquals("192.0.2.5", out.getString("server"))
        assertEquals(443, out.getInt("server_port"))
    }

    @Test
    fun renamedSocksKeepsBothLocalOverridesAndHistory() = jsonSubscription {
        val base = "socks5://one:test@192.0.2.5:443"
        file.writeText("$base#before")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        old.requireBean().customOutboundJson = """{"tcp_fast_open":true}"""
        old.requireBean().customConfigJson = """{"log":{"disabled":true}}"""
        assertTrue(ProfileRepository.updateProfile(old))
        selectWithTraffic(old)
        file.writeText("$base#after")
        assertEquals(0, update().deleted)
        assertSelectedRow(old, ProfileRepository.getProfilesByGroup(groupId).single(), 80)
        assertEquals(0, update().changed)
    }

    @Test
    fun replacingPublishedOutboundDoesNotOverwriteLocalConfig() = jsonSubscription {
        fun link(port: Int) = parseSOCKS("socks5://one:test@192.0.2.5:443#same").applyDefaultValues().apply {
            customOutboundJson = """{"server_port":$port}"""
            customConfigJson = """{"log":{"disabled":true}}"""
        }.toUniversalLink()
        file.writeText(link(8443))
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        old.requireBean().customConfigJson = """{"log":{"level":"warn"}}"""
        assertTrue(ProfileRepository.updateProfile(old))
        file.writeText(link(9443))
        assertEquals(1, update().updated)
        val current = ProfileRepository.getProfile(old.id)!!
        assertEquals(9443, builtOutbound(current).getInt("server_port"))
        assertEquals(old.requireBean().customConfigJson, current.requireBean().customConfigJson)
        assertEquals(0, update().changed)
    }

    @Test
    fun withdrawnPublishedConfigKeepsLocallyEditedOutbound() = jsonSubscription {
        val link = "socks5://one:test@192.0.2.5:443#same"
        val published = parseSOCKS(link).applyDefaultValues().apply {
            customOutboundJson = """{"server_port":8443}"""
            customConfigJson = """{"log":{"disabled":true}}"""
        }
        file.writeText(published.toUniversalLink())
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        old.requireBean().customOutboundJson = """{"server_port":9443}"""
        assertTrue(ProfileRepository.updateProfile(old))
        file.writeText(link)
        assertEquals(1, update().updated)
        val current = ProfileRepository.getProfile(old.id)!!
        assertEquals(9443, builtOutbound(current).getInt("server_port"))
        assertTrue(current.requireBean().customConfigJson.isEmpty())
        assertEquals(0, update().changed)
    }

    @Test
    fun reconfirmedLegacyOverrideFollowsSubscriptionBeforeResolution() = jsonSubscription {
        forceResolve()
        val link = "socks5://one:test@localhost:443#same"
        val published = parseSOCKS(link).applyDefaultValues().apply {
            customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        }
        val old = ProfileRepository.createProfile(groupId, published)
        file.writeText(published.toUniversalLink())
        assertEquals(0, update().changed)
        assertEquals(0, GroupUpdater.progress[groupId]!!.max)
        file.writeText(link)
        assertEquals(1, update().updated)
        assertEquals(1, GroupUpdater.progress[groupId]!!.max)
        val direct = builtOutbound(ProfileRepository.getProfile(old.id)!!)
        assertEquals("127.0.0.1", direct.getString("server"))
        assertNotEquals("dns-remote", direct.optString("domain_resolver"))
        file.writeText(published.toUniversalLink())
        assertEquals(1, update().updated)
        assertEquals(0, GroupUpdater.progress[groupId]!!.max)
        val resolved = builtOutbound(ProfileRepository.getProfile(old.id)!!)
        assertEquals("localhost", resolved.getString("server"))
        assertEquals("dns-remote", resolved.getString("domain_resolver"))
    }

    @Test
    fun deletingPublishedAliasKeepsExactOrdinaryMatchAcrossRename() = checkRemovedAlias(legacy = false)

    @Test
    fun deletingLegacyAliasKeepsExactOrdinaryMatchAcrossRename() = checkRemovedAlias(legacy = true)

    private fun checkRemovedAlias(legacy: Boolean) = jsonSubscription {
        val base = "socks5://one:test@192.0.2.5:443"
        val alias = parseSOCKS("$base#alias").applyDefaultValues().apply {
            customOutboundJson = """{"server":"192.0.2.90"}"""
        }
        if (legacy) {
            ProfileRepository.createProfiles(groupId, listOf(alias, parseSOCKS("$base#keep")))
        } else {
            file.writeText("${alias.toUniversalLink()}\n$base#keep")
            update()
        }
        val (removed, kept) = ProfileRepository.getProfilesByGroup(groupId)
        selectWithTraffic(kept)
        file.writeText("$base#renamed")
        val report = update()
        assertEquals(1, report.deleted)
        assertEquals(0, report.added)
        assertNull(ProfileRepository.getProfile(removed.id))
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals("renamed", row.displayName())
        assertSelectedRow(kept, row, 80)
        assertEquals(0, update().changed)
    }

    private fun implicitPlugin() = ss().put("server", "localhost")
        .put("plugin", "v2ray-plugin").put("plugin_opts", "tls;mode=websocket").apply { remove("tag") }

    @Test
    fun pluginUpgradeRestoresDomainForNativeAndRawWithoutReplacingEitherRow() = jsonSubscription {
        forceResolve()
        val node = implicitPlugin()
        val raw = JSONObject(node.toString()).put("udp_over_tcp", true)
        val nativeRow = ProfileRepository.createProfile(groupId, node.parseShadowsocks().apply {
            serverAddress = "127.0.0.1"
        })
        val oldRaw = JSONObject(raw.toString()).put("server", "127.0.0.1").singBoxOutbound().applyDefaultValues()
        val rawRow = ProfileRepository.createProfile(groupId, oldRaw)
        selectWithTraffic(rawRow)
        file.writeText("[$node,$raw]")
        assertEquals(0, update().deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(listOf(nativeRow.id, rawRow.id), rows.map { it.id })
        assertEquals("localhost", rows.first().requireBean().serverAddress)
        val out = JSONObject((rows.last().requireBean() as ConfigBean).config)
        assertEquals("localhost", out.getString("server"))
        assertTrue(out.getBoolean("udp_over_tcp"))
        assertEquals(rawRow.id, DataStore.selectedProxy)
        assertEquals(rawRow.id, GroupRepository.getGroup(groupId)!!.frontProxy)
        assertEquals(123L, rows.last().tx)
        assertEquals(0, rows.last().ping)
        assertEquals(0, update().changed)
    }

    @Test
    fun pluginUpgradeDoesNotGuessBetweenDomainsOrDifferentCredentials() = jsonSubscription {
        forceResolve()
        val first = implicitPlugin()
        val second = JSONObject(first.toString()).put("server", "other.example.org")
        val third = JSONObject(first.toString()).put("server_port", 8443)
        for (node in listOf(first, third)) {
            ProfileRepository.createProfile(groupId, node.parseShadowsocks().apply { serverAddress = "127.0.0.1" })
        }
        third.put("password", "changed")
        file.writeText("[$first,$second,$third]")
        assertEquals(2, update().deleted)
        assertEquals(0, GroupUpdater.progress[groupId]!!.max)
    }

    @Test
    fun overridingOnlyDialIpRetainsOriginalOrExplicitSniWithoutQuery() = jsonSubscription {
        forceResolve()
        val implicit = pinned("implicit").put("server", "localhost")
        val explicit = pinned("explicit").put("server", "localhost").apply {
            getJSONObject("tls").put("server_name", "front.example.org")
        }
        val inline = pinned("inline").put("server", "localhost").put("domain_resolver", "dns-remote")
        file.writeText("[$implicit,$explicit,$inline]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId)
        for (row in old) {
            row.requireBean().customOutboundJson = """{"server":"127.0.0.1"}"""
            assertTrue(ProfileRepository.updateProfile(row))
        }
        val names = listOf("localhost", "front.example.org", "localhost")
        repeat(2) {
            update()
            assertEquals(0, GroupUpdater.progress[groupId]!!.max)
            val current = ProfileRepository.getProfilesByGroup(groupId)
            assertEquals(names.size, current.size)
            for ((row, name) in current.zip(names)) {
                val out = builtOutbound(row)
                assertEquals("127.0.0.1", out.getString("server"))
                assertEquals(name, out.getJSONObject("tls").getString("server_name"))
            }
        }
    }

    @Test
    fun realmEmptyFieldsKeepSelectedSubscriptionRows() = jsonSubscription {
        fun unpinned(tag: String) = realm().put("tag", tag).apply {
            getJSONObject("tls").remove("certificate_public_key_sha256")
        }
        val nodes = listOf(unpinned("zero").put("server_port", 0), unpinned("empty").put("server", ""),
            unpinned("list").put("server_ports", JSONArray()), unpinned("control"))
        val old = nodes.map { ProfileRepository.createProfile(groupId, it.singBoxOutbound().applyDefaultValues()) }
        selectWithTraffic(old.first())
        file.writeText(JSONObject().put("outbounds", JSONArray(nodes)).toString())
        assertEquals(0, update().deleted)
        assertEquals(old.map { it.id }, ProfileRepository.getProfilesByGroup(groupId).map { it.id })
        assertEquals(old.first().id, DataStore.selectedProxy)
        assertEquals(0, update().changed)
    }

    @Test
    fun numberedSocksLabelKeepsResolverWhenAnotherAddressIsAdded() = checkSocksResolver("two", 8443)

    @Test
    fun numberedSocksLabelDistinguishesAccountsOnTheSamePort() = checkSocksResolver("two", 443)

    @Test
    fun numberedSocksLabelDistinguishesPortsOnTheSameAccount() = checkSocksResolver("one", 8443)

    private fun checkSocksResolver(user: String, port: Int) = jsonSubscription {
        forceResolve()
        val named = "socks5://$user:test@localhost:$port#192.0.2.70:443%20(1)"
        val literal = "socks5://one:test@192.0.2.70:443"
        file.writeText(named)
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals("127.0.0.1", old.requireBean().serverAddress)
        old.requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(old))
        file.writeText("$named\n$literal")
        repeat(2) {
            assertEquals(0, update().deleted)
            assertEquals(0, GroupUpdater.progress[groupId]!!.max)
            val (first, second) = ProfileRepository.getProfilesByGroup(groupId)
            assertEquals(old.id, first.id)
            val out = builtOutbound(first)
            assertEquals("localhost", out.getString("server"))
            assertEquals("dns-remote", out.getString("domain_resolver"))
            assertEquals("192.0.2.70", second.requireBean().serverAddress)
            assertTrue(second.requireBean().customOutboundJson.isEmpty())
        }
    }

    @Test
    fun numberedSocksResolverIsNotBorrowedByAnotherAccount() = jsonSubscription {
        forceResolve()
        val base = "socks5://one:test@127.0.0.1:443"
        val first = ProfileRepository.createProfile(groupId, parseSOCKS(base))
        val second = ProfileRepository.createProfile(groupId, parseSOCKS("socks5://two:test@127.0.0.1:443").apply {
            name = "127.0.0.1:443 (1)"
            customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        })
        selectWithTraffic(second)
        file.writeText("$base\nsocks5://two:test@127.0.0.1:443\nsocks5://third:test@localhost:443#127.0.0.1:443%20(1)")
        assertEquals(1, update().added)
        assertEquals(1, GroupUpdater.progress[groupId]!!.max)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(first.id, rows.first().id)
        assertSelectedRow(second, rows[1], 80)
        assertTrue(rows.last().requireBean().customOutboundJson.isEmpty())
        assertEquals("127.0.0.1", rows.last().requireBean().serverAddress)
    }

    @Test
    fun explicitNumberedTagHonorsResolverAfterItsAddressWasRewritten() = checkNumberedResolver(8443)

    @Test
    fun explicitNumberedTagWithSamePortAndDifferentAccountHonorsResolver() = checkNumberedResolver(443)

    @Test
    fun explicitNumberedAliasHonorsResolverWhenAnonymousAccountHasKnownSource() =
        checkNumberedResolver(443, sameAccount = true)

    @Test
    fun legacyNumberedTagHonorsResolverWithUnconfirmedNeighbor() =
        checkNumberedResolver(8443, legacy = true)

    private fun checkNumberedResolver(port: Int, sameAccount: Boolean = false, legacy: Boolean = false) = jsonSubscription {
        forceResolve()
        val a = ss().put("server", "localhost").apply { remove("tag") }
        val b = ss("localhost:443 (1)").put("server", "localhost").put("server_port", port)
        if (port == 443 && !sameAccount) b.put("password", "second")
        file.writeText("[$a,$b]")
        update()
        val (first, second) = ProfileRepository.getProfilesByGroup(groupId)
        if (legacy) SagerDatabase.proxyDao.updateSubscriptionSource(first.id, null)
        assertEquals("127.0.0.1", second.requireBean().serverAddress)
        second.requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(second))
        // 普通节点仍进解析队列，显式标签节点在首次刷新时就应保留域名。
        repeat(2) {
            assertEquals(0, update().deleted)
            assertEquals(1, GroupUpdater.progress[groupId]!!.max)
            val rows = ProfileRepository.getProfilesByGroup(groupId)
            assertEquals(listOf(first.id, second.id), rows.map { it.id })
            assertEquals("127.0.0.1", rows.first().requireBean().serverAddress)
            assertTrue(rows.first().requireBean().customOutboundJson.isEmpty())
            val outbound = builtOutbound(rows.last())
            assertEquals("localhost", outbound.getString("server"))
            assertEquals("dns-remote", outbound.getString("domain_resolver"))
        }
    }

    @Test
    fun legacyNumberedOverrideCannotBeBorrowedByAnExplicitTagOnAnotherAccount() = jsonSubscription {
        forceResolve()
        val a = ss().put("server", "localhost").apply { remove("tag") }
        val b = JSONObject(a.toString()).put("password", "second")
        val c = ss("localhost:443 (1)").put("server", "localhost").put("server_port", 8443)
        file.writeText("[$a,$b]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId)
        old.forEach { SagerDatabase.proxyDao.updateSubscriptionSource(it.id, null) }
        old.last().requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(old.last()))
        file.writeText("[$a,$b,$c]")
        assertEquals(1, update().added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.last().id, rows[1].id)
        assertEquals("localhost", rows[1].requireBean().serverAddress)
        assertEquals("127.0.0.1", rows[2].requireBean().serverAddress)
        assertTrue(rows[2].requireBean().customOutboundJson.isEmpty())
        assertEquals(2, GroupUpdater.progress[groupId]!!.max)
    }

    @Test
    fun addedLocalResolverPreemptsLookupOfAlreadyResolvedAnonymousAccount() = jsonSubscription {
        forceResolve()
        val node = ss().put("server", "localhost").apply { remove("tag") }
        file.writeText("[$node]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals("127.0.0.1", old.requireBean().serverAddress)
        old.requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(old))
        repeat(2) {
            assertEquals(0, update().deleted)
            assertEquals(0, GroupUpdater.progress[groupId]!!.max)
            val out = builtOutbound(ProfileRepository.getProfile(old.id)!!)
            assertEquals("localhost", out.getString("server"))
            assertEquals("dns-remote", out.getString("domain_resolver"))
        }
    }

    @Test
    fun generatedAddressCannotTakeAnExplicitTagDuringUpgrade() = jsonSubscription {
        val unnamed = ss().apply { remove("tag") }
        val named = ss("$HOST:443").put("server_port", 8443)
        val first = ProfileRepository.createProfile(groupId, unnamed.singBoxOutbound().applyDefaultValues())
        val selected = ProfileRepository.createProfile(groupId, named.singBoxOutbound().applyDefaultValues().apply {
            customOutboundJson = """{"connect_timeout":"3s"}"""
        })
        selectWithTraffic(selected)
        for (text in listOf("[$unnamed,$named]", "[$named,$unnamed]")) {
            file.writeText(text)
            val report = update()
            assertEquals(0, report.added)
            assertEquals(0, report.deleted)
            val current = ProfileRepository.getProfile(DataStore.selectedProxy)!!
            assertEquals(selected.id, current.id)
            assertEquals(selected.id, GroupRepository.getGroup(groupId)!!.frontProxy)
            assertEquals("$HOST:443", current.displayName())
            assertEquals(8443, current.requireBean().serverPort)
            assertEquals(123L, current.tx)
            assertEquals(selected.requireBean().customOutboundJson, current.requireBean().customOutboundJson)
            assertEquals(443, ProfileRepository.getProfile(first.id)!!.requireBean().serverPort)
        }
    }

    @Test
    fun insertingAnExplicitAddressTagDoesNotReplaceTheExistingUnnamedAccount() = jsonSubscription {
        val a = ss().apply { remove("tag") }
        val b = ss("$HOST:443").put("server_port", 8443)
        file.writeText("[$a]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        selectWithTraffic(old)
        file.writeText("[$a,$b]")
        assertEquals(1, update().added)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.id, rows.first().id)
        assertTrue(old.requireBean() == rows.first().requireBean())
        assertEquals(123L, rows.first().tx)
        assertEquals("$HOST:443", rows.last().displayName())
        assertEquals(0L, rows.last().tx)
    }

    @Test
    fun explicitNumberedTagCannotClaimAnExistingGeneratedSuffix() = jsonSubscription {
        val a = ss().apply { remove("tag") }
        val b = JSONObject(a.toString()).put("password", "other-test")
        val c = ss("$HOST:443 (1)").put("server_port", 8443)
        file.writeText("[$a,$b]")
        update()
        val selected = ProfileRepository.getProfilesByGroup(groupId).last()
        selectWithTraffic(selected)
        file.writeText("[$a,$b,$c]")
        update()
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(selected.id, rows[1].id)
        assertTrue(rows[1].requireBean() == selected.requireBean())
        assertEquals("$HOST:443 (1)", rows.last().displayName())
        assertEquals(0L, rows.last().tx)
    }

    @Test
    fun reorderedAnonymousAccountKeepsItsOwnResolverAndTraffic() = jsonSubscription {
        forceResolve()
        val a = ss().put("server", "localhost").apply { remove("tag") }
        val b = JSONObject(a.toString()).put("password", "other-test")
        val old = ProfileRepository.createProfile(groupId, a.parseShadowsocks().apply {
            customOutboundJson = """{"domain_resolver":{"server":"dns-remote"}}"""
        })
        selectWithTraffic(old)
        file.writeText("[$b,$a]")
        update()
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.id, rows.last().id)
        assertEquals(123L, rows.last().tx)
        assertEquals("localhost", rows.last().requireBean().serverAddress)
        assertEquals(old.requireBean().customOutboundJson, rows.last().requireBean().customOutboundJson)
        assertNotEquals("localhost", rows.first().requireBean().serverAddress)
        assertTrue(rows.first().requireBean().customOutboundJson.isEmpty())
        assertEquals(0, update().changed)
    }

    @Test
    fun unnamedShadowsocksKeepsAccountsWhenReorderedInsertedOrRemoved() = jsonSubscription {
        fun account(n: Int) = ss().put("password", "test-$n").apply { remove("tag") }
        val a = account(1)
        val b = account(2)
        val c = account(3)
        file.writeText("[$a,$b]")
        update()
        val (first, second) = ProfileRepository.getProfilesByGroup(groupId)
        selectWithTraffic(first)
        for (text in listOf("[$b,$a]", "[$c,$b,$a]", "[$a,$c]")) {
            file.writeText(text)
            update()
            val current = ProfileRepository.getProfile(DataStore.selectedProxy)!!
            assertEquals(first.id, current.id)
            assertTrue(current.requireBean() == first.requireBean())
            assertEquals(123L, current.tx)
            assertEquals(80, current.ping)
        }
        assertNull(ProfileRepository.getProfile(second.id))
        val remaining = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, remaining.size)
        assertEquals(0L, remaining.last().tx)
        assertTrue((remaining.last().requireBean() as ShadowsocksBean).password == c.getString("password"))
    }

    @Test
    fun unnamedPinnedNodeKeepsIdentityWhenEnablingForceResolve() = jsonSubscription {
        val node = pinned().put("server", "localhost").apply { remove("tag") }
        val old = ProfileRepository.createProfile(groupId, node.singBoxOutbound().applyDefaultValues())
        selectWithTraffic(old)
        forceResolve()
        file.writeText("[$node]")
        assertEquals(0, update().deleted)
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals(old.id, row.id)
        assertEquals(old.id, DataStore.selectedProxy)
        assertEquals(old.id, GroupRepository.getGroup(groupId)!!.frontProxy)
        assertEquals(123L, row.tx)
        assertEquals(0, row.status)
        val raw = JSONObject((row.requireBean() as ConfigBean).config)
        assertNotEquals("localhost", raw.getString("server"))
        assertEquals("localhost", raw.getJSONObject("tls").getString("server_name"))
        assertEquals(0, update().changed)
    }

    @Test
    fun localAndInlineDomainResolversBothPreemptForcedLookup() = jsonSubscription {
        forceResolve()
        val resolver = JSONObject().put("server", "dns-remote")
        val local = pinned("local").put("server", "localhost")
        val inline = pinned("inline").put("server", "localhost").put("domain_resolver", resolver)
        val normal = pinned("normal").put("server", "localhost").put("server_port", 8443)
        val previous = ProfileRepository.createProfile(groupId, local.singBoxOutbound().applyDefaultValues().apply {
            customOutboundJson = JSONObject().put("domain_resolver", resolver).toString()
        })
        file.writeText("[$local,$inline,$normal]")
        update()
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(previous.id, rows.first().id)
        for (row in rows.take(2)) {
            val out = builtOutbound(row)
            assertEquals("localhost", out.getString("server"))
            assertEquals("dns-remote", out.getJSONObject("domain_resolver").getString("server"))
        }
        assertNotEquals("localhost", builtOutbound(rows.last()).getString("server"))
    }

    @Test
    fun taggedResolverFollowsUniquePinnedOutboundWhenRenamed() = jsonSubscription {
        forceResolve()
        val a = pinned("before").put("server", "localhost")
        val old = ProfileRepository.createProfile(groupId, a.singBoxOutbound().applyDefaultValues().apply {
            customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        })
        file.writeText("[${a.put("tag", "after")}]")
        assertEquals(0, update().deleted)
        val current = ProfileRepository.getProfile(old.id)!!
        assertEquals("after", current.displayName())
        assertEquals("localhost", builtOutbound(current).getString("server"))
        assertEquals("dns-remote", builtOutbound(current).getString("domain_resolver"))
    }

    @Test
    fun forceResolvePreservesImplicitPluginTlsNameAndOriginalHostOptions() = jsonSubscription {
        forceResolve()
        fun plugin(name: String, opts: String) = ss(name).put("server", "localhost")
            .put("plugin", "v2ray-plugin").put("plugin_opts", opts)
        val implicit = plugin("implicit", "tls;mode=websocket")
        val complex = plugin("complex", "tls;mode=websocket").put("udp_over_tcp", true)
        val explicit = plugin("explicit", "tls;mode=websocket;host=front.example.org")
        val plain = plugin("plain", "mode=websocket")
        val nodes = listOf(implicit, complex, explicit, plain)
        file.writeText(nodes.joinToString(prefix = "[", postfix = "]"))
        update()
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(nodes.size, rows.size)
        for ((row, node) in rows.zip(nodes)) {
            val out = builtOutbound(row)
            assertEquals(node.getString("plugin_opts"), out.getString("plugin_opts"))
            if (node === implicit || node === complex) assertEquals("localhost", out.getString("server"))
            else assertNotEquals("localhost", out.getString("server"))
        }
    }

    @Test
    fun pinnedHoppingNormalizationKeepsThePreviouslyResolvedSource() = checkHoppingSource(localResolver = false)

    @Test
    fun pinnedHoppingChecksOldSourceBeforeFirstLookup() = checkHoppingSource(localResolver = true)

    @Test
    fun nestedPinnedHoppingChecksOldSourceBeforeFirstLookup() = checkHoppingSource(localResolver = true, nested = true)

    private fun checkHoppingSource(localResolver: Boolean, nested: Boolean = false) = jsonSubscription {
        forceResolve()
        val node = pinned().put("server", "localhost").put("server_ports", JSONArray().put("443-445")).apply {
            remove("server_port")
            remove("tag")
        }
        // 复原上一个版本已做过强制解析的原始出站，摘要来自改写前的配置。
        val original = node.singBoxOutbound().applyDefaultValues()
        val source = "${ProxyEntity.TYPE_CONFIG}:" +
            original.comparisonDigest(java.security.MessageDigest.getInstance("SHA-256")).toHexString()
        val resolved = JSONObject(node.toString()).put("server", "127.0.0.1").apply {
            getJSONObject("tls").put("server_name", "localhost")
        }
        val old = ProfileRepository.createProfile(groupId, resolved.singBoxOutbound(original.displayName()).apply {
            if (localResolver) customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        })
        SagerDatabase.proxyDao.updateSubscriptionSource(old.id, source)
        selectWithTraffic(old)
        file.writeText(if (nested) """{"outbounds":[$node]}""" else "[$node]")
        assertEquals(0, update().deleted)
        assertEquals(if (localResolver) 0 else 1, GroupUpdater.progress[groupId]!!.max)
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertSelectedRow(old, row, 0)
        assertNotNull(row.subscriptionSource)
        val config = JSONObject((row.requireBean() as ConfigBean).config)
        assertEquals("443:445", config.getJSONArray("server_ports").getString(0))
        assertEquals(JsonOutboundFixtures.pin, config.getJSONObject("tls").getString("certificate_public_key_sha256"))
        if (localResolver) {
            assertEquals("localhost", config.getString("server"))
        } else {
            assertEquals("localhost", config.getJSONObject("tls").getString("server_name"))
        }
        assertEquals(0, update().changed)
        assertEquals(if (localResolver) 0 else 1, GroupUpdater.progress[groupId]!!.max)
        assertSelectedRow(old, ProfileRepository.getProfilesByGroup(groupId).single(), 0)
        // 上游也改用规范写法后，继续使用已确认的来源，避免只兼容首次刷新。
        node.put("server_ports", JSONArray().put("443:445"))
        file.writeText(if (nested) """{"outbounds":[$node]}""" else "[$node]")
        assertEquals(0, update().deleted)
        assertEquals(if (localResolver) 0 else 1, GroupUpdater.progress[groupId]!!.max)
        assertSelectedRow(old, ProfileRepository.getProfilesByGroup(groupId).single(), 0)
    }

    @Test
    fun normalizedHoppingDoesNotCopyResolverBetweenDifferentPins() = jsonSubscription {
        forceResolve()
        val node = pinned().put("server", "localhost").put("server_ports", JSONArray().put("443-445")).apply {
            remove("tag")
            remove("server_port")
        }
        file.writeText("[$node]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        old.requireBean().customOutboundJson = """{"domain_resolver":"dns-remote"}"""
        assertTrue(ProfileRepository.updateProfile(old))
        val other = JSONObject(node.toString()).apply {
            getJSONObject("tls").put("certificate_public_key_sha256", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 }))
        }
        file.writeText("[$other,$node]")
        assertEquals(1, update().added)
        assertEquals(1, GroupUpdater.progress[groupId]!!.max)
        val (added, kept) = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.id, kept.id)
        assertEquals("localhost", builtOutbound(kept).getString("server"))
        assertEquals("127.0.0.1", builtOutbound(added).getString("server"))
        assertTrue(added.requireBean().customOutboundJson.isEmpty())
    }

    @Test
    fun untaggedPinnedHoppingKeepsTheOriginalRowAfterNormalization() = jsonSubscription {
        val node = pinned().put("server_ports", JSONArray().put("443-445")).apply {
            remove("server_port")
            remove("tag")
        }
        val old = ProfileRepository.createProfile(groupId, node.singBoxOutbound().applyDefaultValues())
        selectWithTraffic(old)
        file.writeText("[$node]")
        assertEquals(0, update().deleted)
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertSelectedRow(old, row, 0)
        val config = JSONObject((row.requireBean() as ConfigBean).config)
        assertEquals("443:445", config.getJSONArray("server_ports").getString(0))
        assertEquals(0, update().changed)
    }

    @Test
    fun untaggedHoppingUpgradeKeepsExistingRowWhenRemovingPortPlaceholder() = jsonSubscription {
        val node = hopping().apply { remove("tag") }
        val old = ProfileRepository.createProfile(groupId, node.singBoxOutbound().applyDefaultValues())
        selectWithTraffic(old)
        file.writeText("[$node]")
        assertEquals(0, update().deleted)
        assertEquals(old.id, DataStore.selectedProxy)
        val row = ProfileRepository.getProfile(old.id)!!
        assertFalse(JSONObject((row.requireBean() as ConfigBean).config).has("server_port"))
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyHy2WithZeroAndHyphenRangeKeepsSelectedRowInMixedSubscription() = jsonSubscription {
        val node = hopping().put("server_ports", JSONArray().put("443-445"))
        val old = ProfileRepository.createProfile(groupId, node.parseHysteria2Json())
        selectWithTraffic(old)
        file.writeText("[$node,${ss("neighbor")}]")
        assertEquals(0, update().deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, rows.size)
        assertSelectedRow(old, rows.first(), 0)
        val raw = JSONObject((rows.first().requireBean() as ConfigBean).config)
        assertFalse(raw.has("server_port"))
        assertEquals("443:445", raw.getJSONArray("server_ports").getString(0))
        assertEquals(JsonOutboundFixtures.pin, raw.getJSONObject("tls").getString("certificate_public_key_sha256"))
        assertEquals(0, update().changed)
    }

    @Test
    fun mixedRefreshKeepsSinglePortWithNullHoppingAndPin() = jsonSubscription {
        // 模拟旧版完整配置入库。混合订阅中丢掉一行仍会报告更新成功。
        val node = pinned().put("server_ports", JSONObject.NULL)
        val old = ProfileRepository.createProfile(groupId, node.singBoxOutbound().applyDefaultValues())
        selectWithTraffic(old)
        file.writeText("""{"outbounds":[$node,${ss("other")}]}""")
        assertEquals(0, update().deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(2, rows.size)
        assertSelectedRow(old, rows.first(), 80)
        assertEquals(0, update().changed)
    }

    @Test
    fun mixedRefreshKeepsRealmAndHoppingRows() = jsonSubscription {
        val realm = realm()
        val hop = hopping()
        val old = listOf(realm, hop).map { ProfileRepository.createProfile(groupId, it.singBoxOutbound().applyDefaultValues()) }
        selectWithTraffic(old.first())
        file.writeText("""{"outbounds":[$realm,$hop,${ss("other")}]}""")
        val report = update()
        assertEquals(0, report.deleted)
        assertEquals(1, report.added)
        assertEquals(old.first().id, DataStore.selectedProxy)
        assertEquals(old.map { it.id }, ProfileRepository.getProfilesByGroup(groupId).take(2).map { it.id })
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyStandaloneHysteria2KeepsIdentityAndInstallsPin() = jsonSubscription {
        val node = pinned().apply { remove("tag") }
        // 独立 JSON 和数组元素在 1.9.4 都用协议节点保存，公钥固定尚未进入该表示。
        val old = ProfileRepository.createProfile(groupId, node.parseHysteria2Json().apply {
            customOutboundJson = """{"connect_timeout":"3s"}"""
        })
        selectWithTraffic(old)
        file.writeText("[$node]")
        val report = update()
        assertEquals(0, report.deleted)
        assertEquals(1, report.updated)
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertSelectedRow(old, row, 0)
        val tls = JSONObject((row.requireBean() as ConfigBean).config).getJSONObject("tls")
        assertEquals(JsonOutboundFixtures.pin, tls.getString("certificate_public_key_sha256"))
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyResolvedHysteria2RestoresOriginalSniAndSecondPassNumbering() = jsonSubscription {
        forceResolve()
        val a = pinned().put("server", "localhost").apply { remove("tag") }
        val b = JSONObject(a.toString()).put("server", "127.0.0.1").put("password", "second")
        val first = ProfileRepository.createProfile(groupId, a.parseHysteria2Json().apply {
            serverAddress = "127.0.0.1"
            sni = "localhost"
        })
        val second = ProfileRepository.createProfile(groupId, b.parseHysteria2Json().apply {
            name = "127.0.0.1:443 (1)"
        })
        selectWithTraffic(second)
        file.writeText("[$a,$b]")
        assertEquals(0, update().deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(first.id, rows.first().id)
        assertSelectedRow(second, rows.last(), 0)
        val tls = JSONObject((rows.first().requireBean() as ConfigBean).config).getJSONObject("tls")
        assertEquals("localhost", tls.getString("server_name"))
        assertEquals(JsonOutboundFixtures.pin, tls.getString("certificate_public_key_sha256"))
        assertEquals(0, update().changed)
    }

    @Test
    fun hysteria2UpgradeDoesNotChooseBetweenDifferentPinsOrPasswords() = jsonSubscription {
        val a = pinned().apply { remove("tag") }
        val b = JSONObject(a.toString()).apply {
            getJSONObject("tls").put("certificate_public_key_sha256", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 }))
        }
        val c = JSONObject(a.toString()).put("server_port", 8443)
        val old = listOf(a, c).map { ProfileRepository.createProfile(groupId, it.parseHysteria2Json()) }
        c.put("password", "changed")
        file.writeText("[$a,$b,$c]")
        assertEquals(2, update().deleted)
        old.forEach { assertNull(ProfileRepository.getProfile(it.id)) }
        assertEquals(3, ProfileRepository.getProfilesByGroup(groupId).size)
    }

    @Test
    fun legacyAdvancedShadowsocksKeepsNumberedAddressWithNewTags() = checkNumberedShadowsocks(tags = true)

    @Test
    fun legacyAdvancedShadowsocksKeepsNumberedAddressWithoutTags() = checkNumberedShadowsocks(tags = false)

    @Test
    fun legacyAdvancedShadowsocksKeepsNumberedRemarksOnDifferentPorts() =
        checkNumberedShadowsocks(tags = true, remarks = "shared")

    @Test
    fun legacyAdvancedShadowsocksKeepsNumbersAfterReordering() =
        checkNumberedShadowsocks(tags = true, reverse = true)

    @Test
    fun legacyAdvancedShadowsocksTagCannotTakeAnotherAccountsNumber() =
        checkNumberedShadowsocks(tags = true, firstTag = "$HOST:443 (1)")

    @Test
    fun legacySimpleShadowsocksTagCannotTakeAnotherAccountsNumber() =
        checkNumberedShadowsocks(tags = true, firstTag = "$HOST:443 (1)", advanced = false)

    @Test
    fun legacyResolvedAdvancedTagCannotTakeAnotherAccountsNumber() =
        checkNumberedShadowsocks(tags = true, firstTag = "localhost:443 (1)", resolved = true)

    @Test
    fun legacyResolvedSimpleTagCannotTakeAnotherAccountsNumberAfterReorder() =
        checkNumberedShadowsocks(tags = true, firstTag = "localhost:443 (1)", resolved = true, advanced = false, reverse = true)

    @Test
    fun legacyAdvancedTagCannotTakeNumberAssignedAfterResolution() =
        checkNumberedShadowsocks(tags = true, firstTag = "127.0.0.1:443 (1)", resolved = true, numberedAfterResolution = true)

    private fun checkNumberedShadowsocks(
        tags: Boolean, remarks: String? = null, reverse: Boolean = false, firstTag: String = "one",
        advanced: Boolean = true, resolved: Boolean = false, numberedAfterResolution: Boolean = false,
    ) = jsonSubscription {
        val a = ss(firstTag)
        val b = ss("two").put("password", "test2")
        if (resolved) forceResolve()
        if (remarks != null) b.put("server_port", 8443)
        val old = listOf(a, b).mapIndexed { index, node ->
            if (advanced) node.put("udp_over_tcp", true)
            if (resolved) node.put("server", if (index == 0 && numberedAfterResolution) "127.0.0.1" else "localhost")
            if (!tags) node.remove("tag")
            if (remarks != null) node.put("remarks", remarks)
            ProfileRepository.createProfile(groupId, node.parseShadowsocks().apply {
                if (index == 1) {
                    name = if (numberedAfterResolution) "127.0.0.1:443 (1)" else "${displayName()} (1)"
                    customOutboundJson = """{"connect_timeout":"3s"}"""
                }
                // 1.9.4 可能在解析前按域名编号，也可能在解析后按相同 IP 编号。
                if (resolved) serverAddress = "127.0.0.1"
            })
        }
        selectWithTraffic(old.last())
        file.writeText(if (reverse) "[$b,$a]" else "[$a,$b]")
        val report = update()
        assertEquals(0, report.deleted)
        assertEquals(2, report.updated)
        val ordered = ProfileRepository.getProfilesByGroup(groupId)
        val rows = if (reverse) ordered.reversed() else ordered
        assertEquals(old.map { it.id }, rows.map { it.id })
        assertSelectedRow(old.last(), rows.last(), if (advanced) 0 else 80)
        assertEquals(0L, rows.first().tx)
        assertTrue(rows.first().requireBean().customOutboundJson.isEmpty())
        for ((row, node) in rows.zip(listOf(a, b))) {
            if (advanced) {
                val out = JSONObject((row.requireBean() as ConfigBean).config)
                assertTrue(out.getBoolean("udp_over_tcp"))
                assertTrue(out.getString("password") == node.getString("password"))
            } else {
                assertTrue((row.requireBean() as ShadowsocksBean).password == node.getString("password"))
            }
        }
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyShadowsocksNumberingIncludesOrdinarySip008Entries() = jsonSubscription {
        val plain = ss().apply {
            remove("type")
            remove("tag")
        }
        val advanced = ss("advanced").put("udp_over_tcp", true).put("password", "second")
        val first = ProfileRepository.createProfile(groupId, plain.parseShadowsocks())
        val second = ProfileRepository.createProfile(groupId, advanced.parseShadowsocks().apply {
            name = "${displayAddress()} (1)"
        })
        selectWithTraffic(second)
        file.writeText("[$plain,$advanced]")
        assertEquals(0, update().deleted)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(first.id, rows.first().id)
        assertSelectedRow(second, rows.last(), 0)
        assertEquals(0, update().changed)
    }

    @Test
    fun legacyShadowsocksDoesNotTreatAnExplicitSuffixAsGenerated() = jsonSubscription {
        val node = ss("new").put("remarks", "shared").put("udp_over_tcp", true)
        val old = ProfileRepository.createProfile(groupId, node.parseShadowsocks().apply { name = "shared (1)" })
        file.writeText("[$node]")
        assertEquals(1, update().deleted)
        assertNull(ProfileRepository.getProfile(old.id))
    }

    @Test
    fun sameTypedShadowsocksAfterUpgradeKeepsRowSelectionReferencesAndOverrides() = jsonSubscription {
        val simple = ss("simple")
        val advanced = ss("advanced").put("server_port", 8443).put("udp_over_tcp", true)
        val old = listOf(simple, advanced).map { node ->
            val bean = node.parseShadowsocks().apply {
                customOutboundJson = """{"connect_timeout":"3s"}"""
                customConfigJson = """{"log":{"disabled":true}}"""
            }
            ProfileRepository.createProfile(groupId, bean).also {
                SagerDatabase.proxyDao.addTraffic(it.id, 123, 456, it.trafficEpoch)
                SagerDatabase.proxyDao.updateStatus(it.id, 1, 42, null)
            }
        }
        DataStore.selectedProxy = old.first().id
        GroupRepository.updateGroup(GroupRepository.getGroup(groupId)!!.copy(
            frontProxy = old.first().id, landingProxy = old.last().id))
        file.writeText("[$simple,$advanced]")
        val report = update()
        assertEquals(0, report.added)
        assertEquals(0, report.deleted)
        assertEquals(2, report.updated)
        val rows = ProfileRepository.getProfilesByGroup(groupId)
        assertEquals(old.map { it.id }, rows.map { it.id })
        assertEquals(listOf("simple", "advanced"), rows.map { it.displayName() })
        assertEquals(old.first().id, DataStore.selectedProxy)
        val group = GroupRepository.getGroup(groupId)!!
        assertEquals(old.first().id, group.frontProxy)
        assertEquals(old.last().id, group.landingProxy)
        for ((before, after) in old.zip(rows)) {
            assertEquals(123L, after.tx)
            assertEquals(456L, after.rx)
            assertEquals(before.requireBean().customOutboundJson, after.requireBean().customOutboundJson)
            assertEquals(before.requireBean().customConfigJson, after.requireBean().customConfigJson)
        }
        assertEquals(42, rows.first().ping)
        assertEquals(0, rows.last().status)
        assertTrue(JSONObject((rows.last().requireBean() as ConfigBean).config).getBoolean("udp_over_tcp"))
        assertEquals(0, update().updated)
    }

    @Test
    fun untaggedRawSimpleShadowsocksBecomesShareableWithoutLosingItsId() = jsonSubscription {
        val node = ss().apply { remove("tag") }
        val raw = ConfigBean().apply {
            type = 1
            config = node.toString()
            initializeDefaultValues()
            customOutboundJson = """{"connect_timeout":"2s"}"""
        }
        val old = ProfileRepository.createProfile(groupId, raw)
        file.writeText("[$node]")
        val report = update()
        assertEquals(0, report.deleted)
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals(old.id, row.id)
        assertTrue(row.haveStandardLink())
        assertEquals(raw.customOutboundJson, row.requireBean().customOutboundJson)
    }

    @Test
    fun shadowsocksUpgradeDoesNotGuessBetweenTransportsOrChangedPasswords() = jsonSubscription {
        val old = ProfileRepository.createProfile(groupId, ss().parseShadowsocks())
        val other = ProfileRepository.createProfile(groupId, ss().put("server_port", 8443).parseShadowsocks())
        val a = ss("a").put("udp_over_tcp", true)
        val b = ss("b").put("multiplex", JSONObject().put("enabled", true))
        val c = ss("c").put("server_port", 8443).put("password", "changed").put("udp_over_tcp", true)
        file.writeText("[$a,$b,$c]")
        assertEquals(2, update().deleted)
        assertNull(ProfileRepository.getProfile(old.id))
        assertNull(ProfileRepository.getProfile(other.id))
    }

    @Test
    fun pinnedOutboundRenameKeepsTrafficAndTestResult() = jsonSubscription {
        file.writeText("[${pinned("before")}]")
        update()
        val old = ProfileRepository.getProfilesByGroup(groupId).single()
        DataStore.selectedProxy = old.id
        SagerDatabase.proxyDao.addTraffic(old.id, 123, 456, old.trafficEpoch)
        SagerDatabase.proxyDao.updateStatus(old.id, 1, 42, null)
        file.writeText("[${pinned("after")}]")
        val report = update()
        assertEquals(1, report.updated)
        assertEquals(0, report.deleted)
        assertEquals(0, report.added)
        val row = ProfileRepository.getProfilesByGroup(groupId).single()
        assertEquals("after", row.displayName())
        assertEquals("after", JSONObject((row.requireBean() as ConfigBean).config).getString("tag"))
        assertEquals(old.id, row.id)
        assertEquals(old.id, DataStore.selectedProxy)
        assertEquals(123L, row.tx)
        assertEquals(456L, row.rx)
        assertEquals(42, row.ping)
    }

    @Test
    fun deduplicationIgnoresOnlyOutboundLabels() = jsonSubscription(deduplicate = true) {
        val nodes = listOf(ss("first"), ss("alias"), ss("uot").put("udp_over_tcp", true),
            ss("uot-alias").put("udp_over_tcp", true), ss("other").put("udp_over_tcp", false),
            pinned(), pinned("hy-alias"), pinned("routed").put("detour", "hop"), ss("alias-2"))
        file.writeText(nodes.joinToString(prefix = "[", postfix = "]"))
        val report = update()
        assertEquals(listOf("alias (1)", "uot-alias (1)", "hy-alias (1)", "alias-2 (2)"), report.duplicates)
        assertEquals(listOf("first", "uot", "other", "hy2", "routed"),
            ProfileRepository.getProfilesByGroup(groupId).map { it.displayName() })
    }

    @Test
    fun renamedUniqueProfileKeepsItsSelectionTrafficAndTestResult() = ui.bg {
        val fixture = SubscriptionUpdateFixture("links", "unique", 2)
        fixture.prepare()
        try {
            fixture.file.writeText(fixture.text())
            fixture.update()
            val old = SagerDatabase.proxyDao.getByGroup(fixture.groupId).first()
            DataStore.selectedProxy = old.id
            SagerDatabase.proxyDao.addTraffic(old.id, 123, 456, old.trafficEpoch)
            SagerDatabase.proxyDao.updateStatus(old.id, 1, 42, null)
            fixture.file.writeText(fixture.text().replace("#node-0", "#renamed"))
            val report = fixture.update()
            assertEquals(1, report.updated)
            assertEquals(0, report.added)
            assertEquals(0, report.deleted)
            val current = SagerDatabase.proxyDao.getById(old.id)!!
            assertEquals("renamed", current.displayName())
            assertEquals(old.id, DataStore.selectedProxy)
            assertEquals(42, current.ping)
            assertEquals(123L, current.tx)
            assertEquals(456L, current.rx)
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun `更新删除本组引用的节点后前置与落地保持清除`() = ui.bg {
        val fixture = SubscriptionUpdateFixture("links", "unique", 3)
        fixture.prepare()
        try {
            val links = fixture.text().trimEnd().lines()
            fixture.file.writeText(links.joinToString("\n"))
            fixture.update()
            val rows = SagerDatabase.proxyDao.getByGroup(fixture.groupId)
            val group = SagerDatabase.groupDao.getById(fixture.groupId)!!
            group.frontProxy = rows[1].id
            group.landingProxy = rows[2].id
            SagerDatabase.groupDao.updateGroup(group)
            fixture.file.writeText(links.first())
            assertEquals(2, fixture.update().deleted)
            val updated = SagerDatabase.groupDao.getById(fixture.groupId)!!
            assertEquals(-1L, updated.frontProxy)
            assertEquals(-1L, updated.landingProxy)
            // 旧版可能已经写回失效引用。再次更新没有删除项时也能修复，同时保留有效引用。
            updated.frontProxy = rows[1].id
            updated.landingProxy = rows[0].id
            SagerDatabase.groupDao.updateGroup(updated)
            assertEquals(0, fixture.update().deleted)
            val repaired = SagerDatabase.groupDao.getById(fixture.groupId)!!
            assertEquals(-1L, repaired.frontProxy)
            assertEquals(rows[0].id, repaired.landingProxy)
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun ambiguousRenameOrDifferentPasswordGetsNewRows() = ui.bg {
        val fixture = SubscriptionUpdateFixture("links", "unique", 3)
        fixture.prepare()
        try {
            val input = fixture.text().replace("node-1.example.com", "node-0.example.com")
            fixture.file.writeText(input)
            fixture.update()
            val old = SagerDatabase.proxyDao.getIdsByGroup(fixture.groupId).toSet()
            fixture.file.writeText(input.replace("#node-", "#renamed-")
                .replace("scale-test-password@node-2", "another-password@node-2"))
            val report = fixture.update()
            assertEquals(3, report.added)
            assertEquals(3, report.deleted)
            assertEquals(6, report.changed)
            assertTrue(SagerDatabase.proxyDao.getIdsByGroup(fixture.groupId).none { it in old })
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun queuedUpdateSkipsDeletedOrConvertedGroup() = ui.bg {
        val fixture = SubscriptionUpdateFixture("yaml", "unique", 1)
        fixture.prepare()
        val previous = GroupManager.userInterface
        try {
            GroupManager.userInterface = UpdateReport()
            fixture.file.writeText(fixture.text())
            val queued = SagerDatabase.groupDao.getById(fixture.groupId)!!
            SagerDatabase.groupDao.updateGroup(queued.copy(type = GroupType.BASIC))
            assertFalse(GroupUpdater.executeUpdate(queued, byUser = true))
            assertEquals(0L, SagerDatabase.proxyDao.countByGroup(fixture.groupId))
            SagerDatabase.groupDao.deleteById(fixture.groupId)
            assertFalse(GroupUpdater.executeUpdate(queued, byUser = true))
        } finally {
            GroupManager.userInterface = previous
            fixture.cleanup()
        }
    }

    @Test
    fun updatePreservesManualDnsChangedDuringDownload() = ui.bg {
        val fixture = SubscriptionUpdateFixture("yaml", "unique", 1)
        fixture.prepare()
        try {
            val before = SagerDatabase.groupDao.getById(fixture.groupId)!!
            val edited = SagerDatabase.groupDao.getById(fixture.groupId)!!
            edited.proxyServerNameserver = "192.0.2.53"
            SagerDatabase.groupDao.updateGroup(edited)
            fixture.file.writeText("dns:\n  proxy-server-nameserver: [192.0.2.54]\n" + fixture.text())
            RawUpdater.doUpdate(before, before.subscription!!, UpdateReport(), false, SagerDatabase.dataGeneration())
            val after = SagerDatabase.groupDao.getById(fixture.groupId)!!
            assertEquals("192.0.2.53", after.proxyServerNameserver)
            assertEquals(false, after.subscription!!.nameserverFromSubscription)
            fixture.verify(443)
            fixture.update()
            val next = SagerDatabase.groupDao.getById(fixture.groupId)!!
            assertEquals("192.0.2.54", next.proxyServerNameserver)
            assertEquals(true, next.subscription!!.nameserverFromSubscription)
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun `WireGuard 导入验证接口和每个 peer 的有效范围`() {
        val key = "A".repeat(43) + "="
        val iface = "[Interface]\nAddress = 192.0.2.5/32\nPrivateKey = $key\n"
        val peer = "[Peer]\nPublicKey = $key\nEndpoint = 192.0.2.2:51820\n"
        val restricted = peer + "AllowedIPs = 192.0.2.0/24\nAllowedIPs = 2001:db8::/32\n"

        for (bad in listOf(iface.replace("/32", "/99"), iface.replace(key, "invalid"))) {
            assertThrows(IllegalArgumentException::class.java) { parseWireGuard(bad + peer) }
        }
        for (bad in listOf(
            peer.replace(key, "invalid"), peer + "PresharedKey = invalid\n",
            peer + "AllowedIPs = 192.0.2.0/24, invalid\n", peer + "AllowedIPs = ,\n",
        )) {
            assertTrue(runCatching { parseWireGuard(iface + bad) }.isFailure)
            val imported = parseWireGuard(iface + bad + restricted).single()
            assertEquals("192.0.2.0/24,2001:db8::/32", imported.peerAllowedIps)
        }
        assertEquals("", parseWireGuard(iface + peer).single().peerAllowedIps)
    }

    // 原文里有 "proxies:" 却不是 Clash（没有顶层 proxies 列表）：接着按其他格式解析，不整份报错
    @Test
    fun `含 proxies 字样的非 Clash 文本按其他格式导入`() = kotlinx.coroutines.runBlocking {
        val key = "A".repeat(43) + "="
        val conf = "# proxies: none\n[Interface]\nAddress = 192.0.2.5/32\nPrivateKey = $key\n" +
            "[Peer]\nPublicKey = $key\nEndpoint = 192.0.2.2:51820\n"
        assertEquals(1, RawUpdater.parseRaw(conf, "home.conf")!!.size)

        val link = "trojan://pw@t.example.com:443?security=tls#a proxies: 1"
        assertEquals("t.example.com", RawUpdater.parseRaw(link)!!.single().serverAddress)

        // 真有 proxies 键却没有节点列表、其他格式也认不出：仍报「文件里没有节点」
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { RawUpdater.parseRaw("proxy-groups: []\nproxies:") }
        }
        Unit
    }

    // 整段 base64 编码的订阅：解码后与原文同样处理，订阅链接照样报给调用方
    @Test
    fun `base64 整体编码的订阅按解码文本导入`() = kotlinx.coroutines.runBlocking {
        fun encode(text: String) = java.util.Base64.getEncoder().encodeToString(text.toByteArray())

        val links = "trojan://pw@a.example.com:443#a\ntrojan://pw@b.example.com:443#b\n"
        assertEquals(
            listOf("a.example.com", "b.example.com"),
            RawUpdater.parseRaw(encode(links))!!.map { it.serverAddress },
        )

        val yaml = "proxies:\n  - {name: c, type: trojan, server: c.example.com, port: 443, password: pw}\n"
        assertEquals("c.example.com", RawUpdater.parseRaw(encode(yaml))!!.single().serverAddress)

        for (link in listOf(
            "sn://subscription?url=https%3A%2F%2Fsub.example.com%2Fa",
            "clash://install-config?url=https%3A%2F%2Fsub.example.com%2Fb",
        )) {
            val e = assertThrows(SubscriptionFoundException::class.java) {
                kotlinx.coroutines.runBlocking { RawUpdater.parseRaw(encode(link)) }
            }
            assertEquals(link, e.link)
        }
    }

    @Test
    fun `YAML 和链接订阅的首次导入重复更新及批量改动保持节点与本地状态`() = ui.bg {
        for (format in listOf("yaml", "links")) for (pattern in listOf("unique", "same-name", "duplicates")) {
            val fixture = SubscriptionUpdateFixture(format, pattern, 100)
            fixture.prepare()
            try {
                fixture.file.writeText(fixture.text())
                val first = fixture.update()
                assertEquals(fixture.expectedCount, first.added)
                assertEquals(fixture.expectedCount, first.changed)
                assertEquals(if (pattern == "duplicates") 50 else 0, first.duplicates.size)
                fixture.verify(443)
                val ids = SagerDatabase.proxyDao.getIdsByGroup(fixture.groupId).sorted()
                ids.forEach {
                    SagerDatabase.proxyDao.addTraffic(it, 1234, 5678, 0)
                    SagerDatabase.proxyDao.updateStatus(it, 1, 42, "old test error")
                }
                DataStore.selectedProxy = ids.last()
                val unchanged = fixture.update()
                assertEquals(0, unchanged.changed)
                SagerDatabase.proxyDao.getByGroup(fixture.groupId).forEach {
                    assertEquals(1, it.status)
                    assertEquals(42, it.ping)
                    assertEquals("old test error", it.error)
                }
                fixture.file.writeText(fixture.text(8443))
                val changed = fixture.update()
                assertEquals(fixture.expectedCount, changed.updated)
                assertEquals(fixture.expectedCount, changed.changed)
                assertEquals(0, changed.added)
                assertEquals(0, changed.deleted)
                fixture.verify(8443)
                assertEquals(ids, SagerDatabase.proxyDao.getIdsByGroup(fixture.groupId).sorted())
                assertEquals(ids.last(), DataStore.selectedProxy)
                SagerDatabase.proxyDao.getByGroup(fixture.groupId).forEach {
                    assertEquals(1234L, it.tx)
                    assertEquals(5678L, it.rx)
                    assertEquals(0, it.status)
                    assertEquals(0, it.ping)
                    assertNull(it.error)
                }
            } finally {
                fixture.cleanup()
            }
        }
    }

    @Test
    fun `解析失败不会改变已有节点分组及选中状态`() = ui.bg {
        val fixture = SubscriptionUpdateFixture("yaml", "unique", 100)
        fixture.prepare()
        try {
            fixture.file.writeText(fixture.text())
            fixture.update()
            DataStore.selectedProxy = SagerDatabase.proxyDao.getByGroup(fixture.groupId).last().id
            val before = fixture.snapshot()
            for (text in listOf(
                "[Interface]\nAddress = 192.0.2.5/99\nPrivateKey = invalid\n[Peer]\nPublicKey = invalid\nEndpoint = 192.0.2.2:51820",
                "proxies:\n  - {name: broken, type: trojan, server: test.example.com, port: invalid, password: fictional}\n",
                "This file contains no proxy links.",
            )) {
                fixture.file.writeText(text)
                val failure = runCatching { fixture.update() }.exceptionOrNull()
                assertNotNull(failure)
                if (text.startsWith("proxies:")) assertTrue(failure.toString(), failure is ClashImportException)
                assertEquals(before, fixture.snapshot())
            }
        } finally {
            fixture.cleanup()
        }
    }

    @Test
    fun `写入中途失败回滚已插入和已更新节点及订阅时间`() = ui.bg {
        val fixture = SubscriptionUpdateFixture("yaml", "unique", 100)
        fixture.prepare()
        val db = SagerDatabase.instance.openHelper.writableDatabase
        try {
            fixture.file.writeText(fixture.text())
            fixture.update()
            val rows = SagerDatabase.proxyDao.getByGroup(fixture.groupId)
            DataStore.selectedProxy = rows.last().id
            val before = fixture.snapshot()
            val firstBlob = db.query("SELECT hex(trojanBean) FROM proxy_entities WHERE id = ${rows.first().id}").use {
                check(it.moveToFirst())
                it.getString(0)
            }
            // 新节点先插入，随后更新到中间行才报错；触发器同时确认之前的写入确实发生了。
            val added = "  - {name: extra, type: trojan, server: extra.example.com, port: 443, password: fictional}\n"
            fixture.file.writeText(fixture.text(8443).lineSequence()
                .filterNot { "name: 'node-99'" in it }.joinToString("\n") + added)
            db.execSQL("""
                CREATE TRIGGER fail_subscription_update BEFORE UPDATE OF trojanBean ON proxy_entities
                WHEN OLD.id = ${rows[50].id}
                BEGIN
                    SELECT CASE WHEN (SELECT COUNT(*) FROM proxy_entities) = 101
                        AND (SELECT hex(trojanBean) FROM proxy_entities WHERE id = ${rows.first().id}) != '$firstBlob'
                        THEN RAISE(ABORT, 'injected subscription write failure')
                        ELSE RAISE(ABORT, 'unexpected injection state') END;
                END
            """.trimIndent())
            val failure = runCatching { fixture.update() }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure.toString(), failure!!.message.orEmpty().contains("injected subscription write failure"))
            assertEquals(before, fixture.snapshot())
            db.execSQL("DROP TRIGGER fail_subscription_update")
            // 故障解除后同一份订阅可以重试成功。
            val report = fixture.update()
            assertEquals(1, report.added)
            assertEquals(1, report.deleted)
            assertEquals(99, report.updated)
            assertEquals(100L, SagerDatabase.proxyDao.countByGroup(fixture.groupId))
        } finally {
            db.execSQL("DROP TRIGGER IF EXISTS fail_subscription_update")
            fixture.cleanup()
        }
    }
}

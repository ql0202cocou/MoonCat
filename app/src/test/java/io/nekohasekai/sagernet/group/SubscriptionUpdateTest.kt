package io.nekohasekai.sagernet.group

import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ClashImportException
import io.nekohasekai.sagernet.fmt.ConfigBuildMode
import io.nekohasekai.sagernet.fmt.ConfigInput
import io.nekohasekai.sagernet.fmt.ConfigSnapshot
import io.nekohasekai.sagernet.fmt.EntityFixtures.socks
import io.nekohasekai.sagernet.fmt.FakeConfigPlatform
import io.nekohasekai.sagernet.fmt.MemoryConfigDataSource
import io.nekohasekai.sagernet.fmt.ProfileRecord
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.selectorMemberUnchanged
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.testConfigSettings
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.pinned
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.ss
import io.nekohasekai.sagernet.ktx.SubscriptionFoundException
import io.nekohasekai.sagernet.uitest.UiTestBase
import moe.matsuri.nb4a.proxy.config.ConfigBean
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
            pinned(), pinned("hy-alias"), pinned("routed").put("detour", "hop"))
        file.writeText(nodes.joinToString(prefix = "[", postfix = "]"))
        update()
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
                assertEquals(if (pattern == "duplicates") 50 else 0, first.duplicates)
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

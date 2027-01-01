package io.nekohasekai.sagernet.group

import android.util.Base64
import androidx.core.content.FileProvider
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.uitest.UiTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.security.MessageDigest

class VMessCsvSubscriptionTest : UiTestBase() {
    private val server = "192.0.2.10"
    private val user = "00000000-0000-4000-8000-000000000001"
    private val localJson = """{"tcp_fast_open":true}"""
    private val localConfig = """{"log":{"disabled":true}}"""

    @Before @After
    fun resetFileProviderRoots() {
        (FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            .get(null) as MutableMap<*, *>).clear()
    }

    private fun link(csv: String) = "vmess://" + Base64.encodeToString(
        csv.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )

    private fun node(label: String, account: String = user, options: String = "") = link(
        """$label = vmess, $server, 443, auto, "$account", over-tls=true, obfs=ws, obfs-path="/ws", obfs-header="Host: cdn.example.org"$options"""
    )

    private fun subscription(force: Boolean = false, dedup: Boolean = false, block: suspend SubscriptionUpdateFixture.() -> Unit) =
        ui.bg {
            val fixture = SubscriptionUpdateFixture("links", if (dedup) "duplicates" else "unique", 2)
            fixture.prepare()
            try {
                val group = GroupRepository.getGroup(fixture.groupId)!!
                group.subscription!!.forceResolve = force
                GroupRepository.updateGroup(group)
                fixture.block()
            } finally {
                fixture.cleanup()
            }
        }

    // 按 1.9.6-a1 的实际入库字段造旧行，预期值独立于新解析器和兼容代码。
    private suspend fun SubscriptionUpdateFixture.previous(
        account: String = user, force: Boolean = false, name: String = "", address: String = server,
    ): ProxyEntity {
        val bean = VMessBean().apply {
            serverAddress = address
            serverPort = 443
            uuid = account
            security = "tls"
            type = "ws"
            path = "/ws\""
            host = " cdn.example.org\""
            this.name = name
            initializeDefaultValues()
        }
        val row = ProfileRepository.createProfile(groupId, bean)
        if (force) {
            val key = bean.comparisonDigest(MessageDigest.getInstance("SHA-256")).toHexString()
            SagerDatabase.proxyDao.updateSubscriptionSource(row.id, "${row.type}:$key")
        }
        return row
    }

    private suspend fun protect(row: ProxyEntity): Long {
        row.core = ProxyEntity.CORE_XRAY
        row.requireBean().customOutboundJson = localJson
        row.requireBean().customConfigJson = localConfig
        assertTrue(ProfileRepository.updateProfile(row))
        SagerDatabase.proxyDao.addTraffic(row.id, 123, 456, row.trafficEpoch)
        SagerDatabase.proxyDao.updateStatus(row.id, 1, 42, null)
        DataStore.selectedProxy = row.id
        return GroupRepository.createGroup(ProxyGroup(name = "refs", frontProxy = row.id, landingProxy = row.id)).id
    }

    private fun assertProtected(id: Long, groupId: Long, account: String = user) {
        val row = requireNotNull(ProfileRepository.getProfile(id))
        assertEquals(id, DataStore.selectedProxy)
        val group = GroupRepository.getGroup(groupId)!!
        assertEquals(id, group.frontProxy)
        assertEquals(id, group.landingProxy)
        assertEquals(123L, row.tx)
        assertEquals(456L, row.rx)
        assertEquals(ProxyEntity.CORE_XRAY, row.core)
        assertEquals(localJson, row.requireBean().customOutboundJson)
        assertEquals(localConfig, row.requireBean().customConfigJson)
        assertEquals(account, row.vmessBean!!.uuid)
    }

    @Test fun preservesOldRecord() = upgrade(false)

    @Test fun preservesOldRecordWithSourceDigest() = upgrade(true)

    private fun upgrade(force: Boolean) = subscription(force) {
        val row = previous(force = force)
        val refs = protect(row)
        file.writeText(node("Tokyo, 6\" Screen"))
        repeat(2) {
            val report = update()
            assertEquals(0, report.added)
            assertEquals(0, report.deleted)
            assertProtected(row.id, refs)
            val current = ProfileRepository.getProfile(row.id)!!
            assertEquals("Tokyo, 6\" Screen", current.displayName())
            assertEquals("/ws", current.vmessBean!!.path)
            assertEquals("cdn.example.org", current.vmessBean!!.host)
            assertEquals(force, current.subscriptionSource != null)
            assertEquals(0, current.ping)
        }
    }

    @Test fun reorderAccountsAtSameAddress() = subscription(force = true) {
        val other = user.dropLast(1) + "2"
        val first = previous(force = true)
        val second = previous(other, force = true, name = "$server:443 (1)")
        val refs = protect(second)
        file.writeText(node("Second", other) + "\n" + node("First"))
        update()
        assertProtected(second.id, refs, other)
        assertEquals("Second", ProfileRepository.getProfile(second.id)!!.displayName())
        assertEquals("First", ProfileRepository.getProfile(first.id)!!.displayName())
    }

    @Test fun numberedNamesCannotSwapAccountsAfterUpgrade() = subscription {
        val other = user.dropLast(1) + "2"
        val first = previous()
        val second = previous(other, name = "$server:443 (1)")
        val refs = protect(second)
        for (ids in listOf(listOf(user, other), listOf(other, user), listOf(user, other))) {
            file.writeText(ids.joinToString("\n") { node("Same", it) })
            update()
            assertProtected(second.id, refs, other)
            assertEquals(user, ProfileRepository.getProfile(first.id)!!.vmessBean!!.uuid)
        }
    }

    @Test fun ambiguousUpgradeDoesNotAssignLocalSettingsByOrder() = subscription {
        val old = previous()
        val refs = protect(old)
        val before = snapshot()
        file.writeText(node("First") + "\n" + node("Second"))
        assertTrue(runCatching { update() }.isFailure)
        assertEquals(before, snapshot())
        assertProtected(old.id, refs)
    }

    @Test fun unknownManualChangesBlockReplacementOfTheOldAccount() = subscription {
        val row = previous()
        row.vmessBean!!.path = "/local-path"
        assertTrue(ProfileRepository.updateProfile(row))
        val refs = protect(row)
        file.writeText(node("Tokyo"))
        val before = snapshot()
        assertTrue(runCatching { update() }.isFailure)
        assertEquals(before, snapshot())
        assertProtected(row.id, refs)
    }

    @Test fun sourceDigestSurvivesResolvedAddressAndRepeatedUpdates() = subscription(force = true) {
        // 旧版写入域名来源摘要，实际地址已解析成 IP。用本地地址覆写避免网络查询。
        val old = previous(address = "origin.example.org", force = true)
        old.vmessBean!!.apply {
            serverAddress = server
            sni = "origin.example.org"
        }
        val refs = protect(old)
        val local = """{"server":"192.0.2.25"}"""
        old.vmessBean!!.customOutboundJson = local
        assertTrue(ProfileRepository.updateProfile(old))
        file.writeText(link(
            """Tokyo = vmess, origin.example.org, 443, auto, "$user", over-tls=true, obfs=ws, obfs-path="/ws", obfs-header="Host: cdn.example.org""""
        ))
        repeat(2) {
            val report = update()
            assertEquals(0, report.deleted)
            val retained = ProfileRepository.getProfile(old.id)!!
            assertEquals(old.id, DataStore.selectedProxy)
            assertEquals(old.id, GroupRepository.getGroup(refs)!!.frontProxy)
            assertEquals(123L, retained.tx)
            assertEquals(ProxyEntity.CORE_XRAY, retained.core)
            assertEquals(local, retained.requireBean().customOutboundJson)
            assertEquals(localConfig, retained.requireBean().customConfigJson)
            assertEquals("origin.example.org", retained.requireBean().serverAddress)
            assertEquals("cdn.example.org", retained.vmessBean!!.host)
        }
    }

    @Test fun realRemovalOfAnotherAccountStillWorks() = subscription {
        val keep = previous()
        val remove = previous(user.dropLast(1) + "2", name = "$server:443 (1)")
        val refs = protect(keep)
        file.writeText(node("Tokyo"))
        assertEquals(1, update().deleted)
        assertNull(ProfileRepository.getProfile(remove.id))
        assertProtected(keep.id, refs)
    }

    @Test fun deduplicationDoesNotDiscardExistingJsonAlias() = jsonAlias("CSV")

    @Test fun restoredNameCannotTakeExistingJsonAlias() = jsonAlias("Regular")

    @Test fun dedupCannotHideAManuallyEditedOldRow() = jsonAlias("CSV", edited = true)

    private fun jsonAlias(label: String, edited: Boolean = false) = subscription(dedup = true) {
        val old = previous()
        old.vmessBean!!.security = "none"
        if (edited) old.vmessBean!!.path = "/edited"
        ProfileRepository.updateProfile(old)
        val json = link("""{"v":"2","ps":"Regular","add":"$server","port":"443","id":"$user","net":"ws","host":"cdn.example.org","path":"/ws"}""")
        val regular = ProfileRepository.createProfile(groupId, RawUpdater.parseRaw(json)!!.single())
        val refs = protect(regular)
        val csv = link("""$label = vmess, $server, 443, auto, "$user", obfs=ws, obfs-path="/ws", obfs-header="Host: cdn.example.org"""")
        if (edited) {
            file.writeText("$json\n$csv")
            val before = snapshot()
            assertTrue(runCatching { update() }.isFailure)
            assertEquals(before, snapshot())
            assertProtected(regular.id, refs)
            return@subscription
        }
        for (links in listOf(listOf(csv, json), listOf(json, csv))) {
            file.writeText(links.joinToString("\n"))
            val report = update()
            assertEquals(0, report.deleted)
            assertEquals(0, report.added)
            assertProtected(regular.id, refs)
            assertEquals("Regular", ProfileRepository.getProfile(regular.id)!!.displayName())
            assertEquals(if (label == "Regular") "Regular (1)" else label, ProfileRepository.getProfile(old.id)!!.displayName())
        }
    }

    @Test fun invalidEntryCannotEraseAnExistingProfileInMixedFeed() = subscription {
        val row = previous()
        val refs = protect(row)
        val other = node("Other", user.dropLast(1) + "2")
        file.writeText(node("Broken", options = ", over-tls=typo") + "\n" + other)
        val before = snapshot()
        assertTrue(runCatching { update() }.isFailure)
        assertEquals(before, snapshot())
        assertProtected(row.id, refs)
    }

    @Test fun deduplicationRetainsBothExistingProfilesWhenCorrectionMakesThemIdentical() =
        subscription(dedup = true) {
            val old = previous()
            val refs = protect(old)
            val alias = old.vmessBean!!.clone() as VMessBean
            alias.name = "Original"
            alias.path = "/ws"
            alias.host = "cdn.example.org"
            alias.customOutboundJson = ""
            alias.customConfigJson = ""
            val other = ProfileRepository.createProfile(groupId, alias)
            val joined = link("""Original = vmess, $server, 443, auto, "$user", over-tls=true, obfs=ws, obfs-path="/ws"obfs-header="Host:cdn.example.org[crlf]"""")
            for (links in listOf(listOf(joined, node("Tokyo")), listOf(node("Tokyo"), joined))) {
                file.writeText(links.joinToString("\n"))
                val report = update()
                assertEquals(0, report.deleted)
                assertEquals(0, report.added)
                assertProtected(old.id, refs)
                assertEquals("Tokyo", ProfileRepository.getProfile(old.id)!!.displayName())
                assertEquals("Original", ProfileRepository.getProfile(other.id)!!.displayName())
            }
        }

    @Test fun freshFeedStillDeduplicates() = subscription(dedup = true) {
        file.writeText(node("First") + "\n" + node("Alias"))
        repeat(2) {
            update()
            assertEquals("First", ProfileRepository.getProfilesByGroup(groupId).single().displayName())
        }
    }

    @Test fun alreadyDeduplicatedFeedKeepsItsOneOldRow() = subscription(dedup = true) {
        val old = previous()
        val refs = protect(old)
        file.writeText(node("First") + "\n" + node("Alias"))
        repeat(2) {
            val report = update()
            assertEquals(1, report.duplicates.size)
            assertEquals(0, report.deleted)
            assertEquals(0, report.added)
            assertProtected(old.id, refs)
            assertEquals("First", ProfileRepository.getProfile(old.id)!!.displayName())
        }
    }

    @Test fun sameOldFieldsButDifferentNewTlsNamesAreAmbiguousEvenWithDeduplication() =
        subscription(dedup = true) {
            val old = previous()
            val refs = protect(old)
            val before = snapshot()
            fun client(tls: String) = link(
                """Node = vmess, $server, 443, auto, "$user", over-tls=true, tls-host=$tls, obfs=ws, obfs-path="/ws", obfs-header="Host: cdn.example.org""""
            )
            file.writeText(client("one.example.org") + "\n" + client("two.example.org"))
            assertTrue(runCatching { update() }.isFailure)
            assertEquals(before, snapshot())
            assertProtected(old.id, refs)
        }
}

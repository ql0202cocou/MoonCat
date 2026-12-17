package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.bg.proto.ProxyInstance
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.fmt.*
import io.nekohasekai.sagernet.fmt.EntityFixtures.chain
import io.nekohasekai.sagernet.fmt.EntityFixtures.socks
import io.nekohasekai.sagernet.uitest.UiTestBase
import org.junit.Assert.*
import org.junit.Test

class SelectorReloadTest : UiTestBase() {
    private suspend fun selector(block: suspend (ProxyService, ProxyEntity, ProxyEntity, ProxyGroup) -> Unit) {
        val group = GroupRepository.createGroup(ProxyGroup(name = "Selector", isSelector = true))
        val other = GroupRepository.createGroup(ProxyGroup(name = "Other"))
        val hop = ProfileRepository.createProfile(other.id, socks(3).requireBean())
        val main = ProfileRepository.createProfile(group.id, socks(1).requireBean())
        val member = ProfileRepository.createProfile(group.id, socks(2).requireBean())
        val chained = ProfileRepository.createProfile(group.id, chain(4, hop.id).requireBean())
        val source = MemoryConfigDataSource(listOf(group, other), listOf(main, member, chained, hop), emptyList())
        val record = ProfileRecord.of(main)
        val snapshot = ConfigSnapshot.collect(source, record, ConfigBuildMode.RUN)
        val result = buildConfig(ConfigInput(ConfigBuildMode.RUN, record, testConfigSettings(), snapshot, emptyMap(),
            FakeConfigPlatform()))
        val service = ProxyService()
        service.data.proxy = ProxyInstance(main, service, "selector", RunGeneration(SagerDatabase.dataGeneration(), 0)).apply {
            config = result
        }
        service.data.state = BaseService.State.Connected
        assertTrue(service.canReloadSelector(member.id))
        assertTrue(service.canReloadSelector(chained.id))
        block(service, member, chained, group)
    }

    @Test
    fun sameIdNewAddressForcesRestartButRenameAndCountersDoNot() = ui.bg {
        selector { service, member, _, _ ->
            member.requireBean().name = "Renamed"
            ProfileRepository.updateProfile(member)
            SagerDatabase.proxyDao.addTraffic(member.id, 10, 20, member.trafficEpoch)
            assertTrue(service.canReloadSelector(member.id))
            member.requireBean().serverAddress = "192.0.2.77"
            assertTrue(ProfileRepository.updateProfile(member))
            assertFalse(service.canReloadSelector(member.id))
        }
    }

    @Test
    fun changesToChainMemberOrGroupProxiesRequireNewConfig() = ui.bg {
        selector { service, member, chained, group ->
            val hopId = chained.chainBean!!.proxies.single()
            val hop = ProfileRepository.getProfile(hopId)!!
            hop.requireBean().serverAddress = "192.0.2.88"
            ProfileRepository.updateProfile(hop)
            assertFalse(service.canReloadSelector(chained.id))
            assertTrue(service.canReloadSelector(member.id))
            GroupRepository.updateGroup(group.copy(frontProxy = hop.id))
            assertFalse(service.canReloadSelector(member.id))
            GroupRepository.updateGroup(group.copy(landingProxy = hop.id))
            assertFalse(service.canReloadSelector(member.id))
        }
    }

    @Test
    fun missingHopAndDisconnectedServiceDisallowSwitch() = ui.bg {
        selector { service, member, chained, _ ->
            ProfileRepository.deleteProfile(chained.chainBean!!.proxies.single())
            assertFalse(service.canReloadSelector(chained.id))
            assertTrue(service.canReloadSelector(member.id))
            service.data.state = BaseService.State.Connecting
            assertFalse(service.canReloadSelector(member.id))
        }
    }

    @Test
    fun appSelectionIsClaimedByTheSynchronousCallbackOnly() = ui.bg {
        selector { service, member, chained, _ ->
            val proxy = service.data.proxy!!
            val tag = proxy.config.selectorMemberTags.getValue(member.id)
            var unchanged = 0
            // 核心切换时在 selectOutbound 里同步回调：回调取走登记的成员，不另补收尾
            var claimed: Long? = null
            assertTrue(proxy.selectFromApp(tag, member.id, { claimed = proxy.claimAppSelection(it); true }) { unchanged++ })
            assertEquals(member.id, claimed)
            assertEquals(0, unchanged)
            // 同一出站（共用标签的别名）：核心接受但不回调，补上一次收尾
            assertTrue(proxy.selectFromApp(tag, chained.id, { true }) { unchanged++ })
            assertEquals(1, unchanged)
            // 核心拒绝：交给调用方重启，不收尾
            assertFalse(proxy.selectFromApp(tag, member.id, { false }) { unchanged++ })
            assertEquals(1, unchanged)
            // 另一个 tag 的回调与调用之外的回调都来自控制面板
            assertTrue(proxy.selectFromApp(tag, member.id, { assertNull(proxy.claimAppSelection("other")); true }) {
                unchanged++
            })
            assertEquals(2, unchanged)
            assertNull(proxy.claimAppSelection(tag))
        }
    }

    @Test
    fun selectorCallbacksNeverOverrideANewerUserSelection() = ui.bg {
        selector { service, member, chained, _ ->
            val main = service.data.proxy!!.profile
            DataStore.selectedProxy = main.id
            val generation = ProfileManager.selectedProfileForRun()!!.second
            // 应用内切换：界面已依次选了 member、chained，较早的 member 回调此时才落库
            DataStore.selectedProxy = chained.id
            val app = ProfileManager.recordRunningProfile(member.id, generation, selectorChange = false) { true }
            assertNotNull(app)
            assertEquals(chained.id, DataStore.selectedProxy)
            assertEquals(member.id, DataStore.currentProfile)
            // 控制面板切换：回调时读到的选择之后被界面改过，不写回
            val before = DataStore.configurationStore.getPair(Key.PROFILE_ID)!!
            DataStore.selectedProxy = main.id
            assertNotNull(ProfileManager.recordRunningProfile(
                member.id, generation, selectorChange = true, expectedSelection = before) { true })
            assertEquals(main.id, DataStore.selectedProxy)
            assertEquals(member.id, DataStore.currentProfile)
            // 期间没有改过：控制面板的选择写回
            val unchanged = DataStore.configurationStore.getPair(Key.PROFILE_ID)!!
            assertNotNull(ProfileManager.recordRunningProfile(
                chained.id, generation, selectorChange = true, expectedSelection = unchanged) { true })
            assertEquals(chained.id, DataStore.selectedProxy)
            assertEquals(chained.id, DataStore.currentProfile)
        }
    }

    @Test
    fun coreChangeRequiresRestart() = ui.bg {
        selector { service, member, _, _ ->
            member.core = ProxyEntity.CORE_SING_BOX
            ProfileRepository.updateProfile(member)
            assertFalse(service.canReloadSelector(member.id))
        }
    }
}

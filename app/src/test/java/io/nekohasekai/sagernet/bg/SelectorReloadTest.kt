package io.nekohasekai.sagernet.bg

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
    fun coreChangeRequiresRestart() = ui.bg {
        selector { service, member, _, _ ->
            member.core = ProxyEntity.CORE_SING_BOX
            ProfileRepository.updateProfile(member)
            assertFalse(service.canReloadSelector(member.id))
        }
    }
}

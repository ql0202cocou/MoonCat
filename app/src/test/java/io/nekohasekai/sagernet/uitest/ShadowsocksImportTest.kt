package io.nekohasekai.sagernet.uitest

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.group.JsonOutboundFixtures.ss
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class ShadowsocksImportTest : UiTestBase() {
    @Test
    fun typedSimpleNodeSupportsGroupTcpPingAndStandardLink() {
        ServerSocket(0, 5, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            val group = ui.bg {
                val group = GroupRepository.createGroup(ProxyGroup(name = "ping"))
                DataStore.selectedGroup = group.id
                val plain = ss().put("server", "127.0.0.1").put("server_port", server.localPort)
                val advanced = ss("advanced").put("udp_over_tcp", true)
                RawUpdater.parseRaw("[$plain,$advanced]")!!.forEach { ProfileRepository.createProfile(group.id, it) }
                group
            }
            val page = ui.launch<MainActivity>().hostedFragment<ConfigurationFragment>()
            page.onMenuItemClick(page.toolbar.menu.findItem(R.id.action_connection_tcp_ping))
            UiSettle.settle(1000)
            val rows = ui.bg { ProfileRepository.getProfilesByGroup(group.id) }
            assertEquals(1, rows.first().status)
            assertTrue(rows.first().haveStandardLink())
            assertTrue(rows.first().toStdLink().startsWith("ss://"))
            assertFalse(rows.last().haveStandardLink())
        }
    }
}

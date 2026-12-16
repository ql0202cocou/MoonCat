package io.nekohasekai.sagernet.uitest

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.bg.ProxyService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.BackupRestore
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ui.BackupFragment
import io.nekohasekai.sagernet.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServiceModeRestoreTest : UiTestBase() {
    private fun restore(mode: String?) = ui.bg {
        if (mode == null) DataStore.configurationStore.putBoolean(Key.SERVICE_MODE, true)
        else DataStore.configurationStore.putString(Key.SERVICE_MODE, mode)
        val copy = JSONObject(BackupFragment().doBackup(false, false, true))
        DataStore.serviceMode = Key.MODE_VPN
        BackupRestore.decode(copy, false, false, true).also { BackupRestore.commit(it, null) }
    }

    @Test
    fun unknownModeIsSkippedAndMainActivityCanStart() {
        UiFixtures.install()
        val decoded = restore("transproxy")
        assertEquals(1, decoded.skipped)
        assertFalse(decoded.settings!!.any { it.key == Key.SERVICE_MODE })
        assertEquals(Key.MODE_VPN, DataStore.serviceMode)
        ui.destroyNow(ui.launch<MainActivity>())
        ui.launch<MainActivity>()
    }

    @Test
    fun wrongStorageTypeIsSkipped() {
        UiFixtures.install()
        val decoded = restore(null)
        assertEquals(1, decoded.skipped)
        assertFalse(decoded.settings!!.any { it.key == Key.SERVICE_MODE })
        assertEquals(Key.MODE_VPN, DataStore.serviceMode)
    }

    @Test
    fun existingUnknownModeDoesNotPreventStartup() {
        UiFixtures.install()
        DataStore.configurationStore.putString(Key.SERVICE_MODE, "transproxy")
        assertEquals(VpnService::class.java, SagerConnection.serviceClass)
        ui.launch<MainActivity>()
    }

    @Test
    fun knownModesRoundTrip() {
        UiFixtures.install()
        for (mode in listOf(Key.MODE_PROXY, Key.MODE_VPN)) {
            assertEquals(0, restore(mode).skipped)
            assertEquals(mode, DataStore.serviceMode)
            assertEquals(if (mode == Key.MODE_PROXY) ProxyService::class.java else VpnService::class.java,
                SagerConnection.serviceClass)
        }
    }
}

package io.nekohasekai.sagernet.uitest

import androidx.preference.Preference
import io.nekohasekai.sagernet.BootReceiver
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceRegistry
import io.nekohasekai.sagernet.ui.SettingsFragment
import io.nekohasekai.sagernet.ui.SettingsPreferenceFragment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// 「自动连接」只在停机 / 更新前正在运行时生效：连接中改开关立即启用或撤销开机接收器，
// 没在运行时打开不启用，等下一次连接
class AutoConnectSettingTest : UiTestBase() {

    @Test
    fun togglingAutoConnectAppliesImmediatelyOnlyWhileRunning() {
        val main = ui.launchMain().get()
        main.displayFragment(SettingsFragment.section(SettingsPreferenceFragment.KEY_SERVICE))
        UiSettle.settle()
        val pref = main.settingsList().findPreference<Preference>(Key.PERSIST_ACROSS_REBOOT)!!
        BootReceiver.enabled = false
        ServiceRegistry.state = BaseService.State.Connected
        assertTrue(pref.callChangeListener(true))
        assertTrue(BootReceiver.enabled)
        assertTrue(pref.callChangeListener(false))
        assertFalse(BootReceiver.enabled)
        ServiceRegistry.state = BaseService.State.Stopped
        assertTrue(pref.callChangeListener(true))
        assertFalse(BootReceiver.enabled)
    }
}

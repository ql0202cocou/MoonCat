package io.nekohasekai.sagernet.uitest

import androidx.preference.ListPreference
import androidx.preference.SwitchPreferenceCompat
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.v2ray.MUX_COOL
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.profile.TrojanSettingsActivity
import org.junit.Assert.*
import org.junit.Test

class TrojanMuxEditorTest : UiTestBase() {
    private fun editor(core: Int, enabled: Boolean): TrojanSettingsActivity {
        val group = UiFixtures.install().normalGroup
        val bean = TrojanBean().apply {
            serverAddress = "192.0.2.10"
            serverPort = 443
            password = "fixture"
            enableMux = enabled
            muxType = MUX_COOL
        }
        val row = ui.bg { ProfileRepository.createProfile(group.id, bean, core) }
        return ui.launchEditor(TrojanSettingsActivity::class.java, row.id).get()
    }

    @Test fun legacyXrayMuxCanBeTurnedOffButNotSilentlyDropped() {
        val editor = editor(ProxyEntity.CORE_XRAY, true)
        val toggle = editor.child!!.findPreference<SwitchPreferenceCompat>("enableMux")!!
        assertTrue(toggle.isChecked && toggle.isEnabled)
        assertFalse(editor.child!!.findPreference<ListPreference>("muxType")!!.isVisible)
        assertEquals(app.getString(R.string.core_conflict_xray_trojan_mux_cool), toggle.summary)
        assertTrue(toggle.callChangeListener(false))
        toggle.isChecked = false
        assertFalse(toggle.isEnabled)
        assertFalse(toggle.callChangeListener(true))
        val id = editor.proxyEntity!!.id
        saveEditor(editor)
        val saved = ui.bg { ProfileRepository.getProfile(id)!! }
        assertEquals(ProxyEntity.CORE_XRAY, saved.core)
        assertFalse(saved.trojanBean!!.enableMux)
    }

    @Test fun autoTrojanOnlyOffersSingMux() {
        val editor = editor(ProxyEntity.CORE_AUTO, false)
        val choices = editor.child!!.findPreference<ListPreference>("muxType")!!
        assertEquals(listOf("0", "1", "2"), choices.entryValues.map { it.toString() })
        val toggle = editor.child!!.findPreference<SwitchPreferenceCompat>("enableMux")!!
        assertTrue(toggle.callChangeListener(true))
        toggle.isChecked = true
        assertEquals("0", choices.value)
        val core = editor.child!!.findPreference<ListPreference>(Key.PROFILE_CORE)!!
        assertTrue(core.callChangeListener(ProxyEntity.CORE_XRAY.toString()))
        assertFalse(choices.isVisible)
        assertTrue(toggle.isEnabled && toggle.isChecked)
    }
}

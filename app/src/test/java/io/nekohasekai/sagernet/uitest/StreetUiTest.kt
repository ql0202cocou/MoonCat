package io.nekohasekai.sagernet.uitest

import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.descendants
import androidx.preference.Preference
import com.google.android.material.tabs.TabLayout
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.InstallMarker
import io.nekohasekai.sagernet.ui.ConfigurationFragment
import io.nekohasekai.sagernet.ui.GroupFragment
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.RouteFragment
import io.nekohasekai.sagernet.ui.SettingsFragment
import io.nekohasekai.sagernet.ui.SettingsPreferenceFragment
import io.nekohasekai.sagernet.ui.ToolbarFragment
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.utils.isStreet
import io.nekohasekai.sagernet.utils.streetPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDialog
import java.io.File

class StreetUiTest : UiTestBase() {
    // 只操作 Robolectric 为本用例创建的安装标记，配置库由 UiTestRule 清空。
    private fun firstLaunch() {
        val marker = File(SagerNet.application.noBackupFilesDir, "install.id")
        check(!marker.exists() || marker.delete())
        runOffMain { InstallMarker.ensure() }
    }

    @Test fun freshInstallDefaultsToSeaAndAnExistingInstallWithNoFlagStaysClassic() {
        firstLaunch()
        assertTrue(DataStore.streetUi)
        assertEquals(Theme.getTheme(Theme.STREET_SEA), Theme.getTheme())
        DataStore.configurationStore.reset()
        runOffMain { InstallMarker.ensure() }
        assertFalse(DataStore.streetUi)
    }

    @Test fun migratingSettingsAndSwitchingBackRetainsBothPalettes() {
        UiFixtures.install()
        DataStore.appTheme = Theme.BLUE_GREY
        DataStore.pureBlack = true
        firstLaunch()
        assertFalse(DataStore.streetUi)
        val main = ui.launch<MainActivity>()
        main.get().displayFragment(SettingsFragment.section(SettingsPreferenceFragment.KEY_INTERFACE))
        UiSettle.settle()
        fun toggle(street: Boolean) {
            clickRow(main.get().window.decorView, "Sunny Street")
            UiSettle.settle()
            assertEquals(street, DataStore.streetUi)
            assertEquals(street, main.get().isStreet)
            val page = main.get().settingsList()
            assertEquals(!street, page.findPreference<Preference>(Key.APP_THEME)!!.isVisible)
            assertEquals(!street, page.findPreference<Preference>(Key.PURE_BLACK)!!.isVisible)
            assertEquals(street, page.findPreference<Preference>(Key.STREET_THEME)!!.isVisible)
        }
        toggle(true)
        clickRow(main.get().window.decorView, "Daytime theme")
        UiSettle.settle()
        val root = ShadowDialog.getLatestDialog()!!.window!!.decorView as ViewGroup
        val names = Theme.daylight.map { main.get().getString(Theme.nameRes(it)) }
        val swatches = root.descendants.filter { it.contentDescription?.toString() in names }.toList()
        assertEquals(6, swatches.size)
        assertEquals("Sea breeze", swatches.single { it.isSelected }.contentDescription)
        swatches.single { it.contentDescription == "Wisteria" }.performClick()
        UiSettle.settle()
        assertEquals(Theme.STREET_MOON, main.get().streetPalette)
        toggle(false)
        assertEquals(Theme.BLUE_GREY, DataStore.appTheme)
        assertEquals(Theme.STREET_MOON, DataStore.streetTheme)
        assertTrue(DataStore.pureBlack)
        toggle(true)
        assertEquals(Theme.STREET_MOON, main.get().streetPalette)
    }

    @Test fun everyDaytimeThemeSharesOneCharcoalNightSurface() {
        RuntimeEnvironment.setQualifiers("en-rUS-w411dp-h914dp-port-night-xhdpi")
        DataStore.streetUi = true
        DataStore.pureBlack = true
        assertFalse(Theme.STREET_INK in Theme.daylight)
        for (theme in Theme.daylight) {
            DataStore.streetTheme = theme
            val ctx = android.view.ContextThemeWrapper(SagerNet.application, Theme.getTheme())
            Theme.apply(ctx)
            assertEquals(Theme.STREET_INK, ctx.streetPalette)
            assertEquals(Color.rgb(17, 18, 20), ctx.getColor(R.color.profile_list_background))
        }
    }

    private fun MainActivity.page(id: Int) {
        displayFragmentWithId(id)
        UiSettle.settle()
    }

    private fun MainActivity.filter(index: Int) {
        binding.fragmentHolder.descendants.filterIsInstance<TabLayout>().single().getTabAt(index)!!.select()
        UiSettle.settle()
    }

    @Test fun pinnedCardKeepsLastRowReachableAndFollowsProfileSelection() {
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 12).get()
        val config = main.hostedFragment<ConfigurationFragment>()
        val list = config.getCurrentGroupFragment()!!.listViewOrNull!!
        val stats = main.binding.stats
        val name = stats.findViewById<TextView>(R.id.street_profile)
        assertTrue(stats.isShown)
        assertFalse(stats.isClickable)
        assertTrue(main.binding.fab.isClickable)
        assertEquals("Tokyo 01 VMess", name.text.toString())
        DataStore.selectedProxy = UiFixtures.profileIds(DataStore.selectedGroup)[1]
        UiSettle.settle()
        assertEquals("Singapore 02 SS", name.text.toString())
        gapAboveControls(main, list)
        val y = top(stats)
        main.connect()
        assertTrue(stats.isClickable)
        assertTrue(main.binding.fab.isClickable)
        gapAboveControls(main, list)
        assertEquals(y, top(stats))
        assertTrue(config.groupPager.isUserInputEnabled)
        config.groupPager.setCurrentItem(1, false)
        UiSettle.settle()
        assertEquals(1, config.tabLayout.selectedTabPosition)
        assertEquals(config.adapter.groupList[1].id, DataStore.selectedGroup)
    }

    @Test fun powerAndTestAreIndependentAndCatOnlyAppearsOnSuccess() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val stats = main.binding.stats
        val cat = main.findViewById<View>(R.id.street_cat)
        val result = main.findViewById<TextView>(R.id.street_action)
        var tests = 0
        var powerClicks = 0
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                tests++
                return 86
            }
        }
        main.binding.fab.setOnClickListener { powerClicks++ }
        // 走完整触摸分发，确保嵌在卡片里的电源按钮不会同时触发测速。
        fun tap(target: View) {
            val point = IntArray(2)
            target.getLocationInWindow(point)
            val time = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(time, time, action, point[0] + target.width / 2f,
                    point[1] + target.height / 2f, 0)
                try {
                    main.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
            UiSettle.settle()
        }
        main.connect()
        assertFalse(cat.isShown)
        tap(main.binding.fab)
        assertEquals(0, tests)
        tap(stats)
        assertEquals(1, tests)
        assertEquals(1, powerClicks)
        assertEquals("86 ms", result.text.toString())
        assertTrue(cat.isShown)
        DataStore.streetCat = false
        stats.refreshCat()
        assertFalse(cat.isShown)
        main.stateChanged(BaseService.State.Stopped, null, null)
        UiSettle.settle()
        assertTrue(stats.isShown)
        assertFalse(stats.isClickable)
        assertFalse(result.isShown)
        main.connection.service = null
    }

    @Test fun doubleHeaderIsLevelAndFiltersKeepSourceIdentity() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        fun barHeight() = (main.hostedFragment<ToolbarFragment>().toolbar.parent as View).height
        val height = barHeight()
        main.page(R.id.nav_group)
        assertEquals(height, barHeight())
        val groups = main.hostedFragment<GroupFragment>().groupAdapter
        main.filter(1)
        assertEquals(1, groups.itemCount)
        assertEquals(1, groups.sourceIndex(0))
        main.filter(2)
        assertEquals(0, groups.sourceIndex(0))
        main.filter(0)
        assertEquals(2, groups.itemCount)
        main.page(R.id.nav_route)
        assertEquals(height, barHeight())
        val routes = main.hostedFragment<RouteFragment>()
        main.filter(2)
        assertEquals(1, routes.ruleAdapter.itemCount)
        assertEquals(2, routes.ruleAdapter.sourceIndex(0))
        routes.ruleListView.getChildAt(0).performClick()
        UiSettle.settle()
        assertEquals(0, routes.ruleAdapter.itemCount)
        main.filter(1)
        assertEquals(3, routes.ruleAdapter.itemCount)
        main.page(R.id.nav_settings)
        assertEquals(height, barHeight())
        val field = main.findViewById<EditText>(R.id.street_search_input)
        val settings = main.settingsList().listView
        val total = settings.adapter!!.itemCount
        field.setText("no such setting")
        UiSettle.settle()
        assertEquals(0, settings.adapter!!.itemCount)
        assertTrue(main.findViewById<View>(R.id.street_no_results).isShown)
        field.setText("Sunny Street")
        UiSettle.settle()
        assertEquals(1, settings.adapter!!.itemCount)
        assertTrue(settings.isShown)
        field.setText("")
        UiSettle.settle()
        assertEquals(total, settings.adapter!!.itemCount)
    }
}

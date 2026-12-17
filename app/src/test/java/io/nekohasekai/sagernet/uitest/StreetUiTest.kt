package io.nekohasekai.sagernet.uitest

import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.preference.Preference
import com.google.android.material.tabs.TabLayout
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepository
import io.nekohasekai.sagernet.database.InstallMarker
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.database.ProxyGroup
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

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

    // 从窗口分发触摸，覆盖卡片、按钮、底栏留白与下层列表之间的事件分配。
    private fun MainActivity.tap(x: Float, y: Float) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, x, y, 0)
            try {
                dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        UiSettle.settle()
    }

    private fun MainActivity.tap(target: View) {
        val point = IntArray(2)
        target.getLocationInWindow(point)
        tap(point[0] + target.width / 2f, point[1] + target.height / 2f)
    }

    @Test fun footerGapBlocksTouchesOnCoveredProfiles() {
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 12).get()
        val list = main.hostedFragment<ConfigurationFragment>().getCurrentGroupFragment()!!.listViewOrNull!!
        val footer = main.findViewById<View>(R.id.street_footer)
        val before = DataStore.selectedProxy
        fun tapGap() {
            val x = list.width * 0.35f
            val y = (top(footer) + top(main.binding.stats)) / 2f
            assertTrue(y > top(footer))
            val covered = checkNotNull(list.findChildViewUnder(x, y - top(list)))
            assertTrue(list.getChildAdapterPosition(covered) > 0)
            main.tap(x, y)
            assertEquals(before, DataStore.selectedProxy)
        }
        tapGap()
        main.connect()
        tapGap()
    }

    @Test fun confirmedSelectorChangeReplacesNameAndClearsOnlyTheOldTest() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val ids = UiFixtures.profileIds(DataStore.selectedGroup)
        val name = main.findViewById<TextView>(R.id.street_profile)
        val action = main.findViewById<TextView>(R.id.street_action)
        val cat = main.findViewById<View>(R.id.street_cat)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = 42
        }
        main.stateChanged(BaseService.State.Connected, "Tokyo 01 VMess", null)
        UiSettle.settle()
        main.tap(main.binding.stats)
        assertEquals("42 ms", action.text.toString())
        assertTrue(cat.isShown)

        // 主进程先写选择，后台稍后提交运行节点，原地切换没有新的 Connected 回调。
        DataStore.selectedProxy = ids[1]
        UiSettle.settle()
        assertEquals("Tokyo 01 VMess", name.text.toString())
        DataStore.currentProfile = ids[1]
        ui.offMain { main.cbSelectorUpdate(ids[0], ids[1]) }
        UiSettle.settle()
        assertEquals("Singapore 02 SS", name.text.toString())
        assertEquals(main.getString(R.string.street_tap), action.text.toString())
        assertFalse(cat.isShown)

        // 已经测过新节点后，晚到的旧通知不能回滚名称或作废新结果。
        main.tap(main.binding.stats)
        main.cbSelectorUpdate(ids[2], ids[0])
        UiSettle.settle()
        assertEquals("Singapore 02 SS", name.text.toString())
        assertEquals("42 ms", action.text.toString())
        assertTrue(cat.isShown)
        main.connection.service = null
    }

    @Test fun selectorChangeDiscardsInFlightTestWithoutLocalSelectionWrite() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val ids = UiFixtures.profileIds(DataStore.selectedGroup)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return 86
            }
        }
        main.connect()
        // 让旧测速在新名字已显示后才返回，防止仅靠回调顺序碰巧通过。
        val name = main.findViewById<TextView>(R.id.street_profile)
        name.doAfterTextChanged { if (it.toString() == "Singapore 02 SS") release.countDown() }
        try {
            main.binding.stats.testConnection()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // 仪表板切换只从后台进程发来回调，不触发本进程的设置监听。
            DataStore.currentProfile = ids[1]
            main.cbSelectorUpdate(ids[0], ids[1])
            UiSettle.settle()
            assertEquals("Singapore 02 SS", name.text.toString())
        } finally {
            release.countDown()
        }
        assertEquals(main.getString(R.string.street_tap), main.findViewById<TextView>(R.id.street_action).text)
        assertFalse(main.findViewById<View>(R.id.street_cat).isShown)
        main.connection.service = null
    }

    // 阻塞卡片的异步读库，让 B 的测速先开始。切回 A 时，卡片从未显示过中间的 B。
    private fun testWhileProfileRefreshIsPending(switchBack: Boolean) {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val (a, b) = UiFixtures.profileIds(DataStore.selectedGroup)
        DataStore.currentProfile = a
        main.connect()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var tested = 0L
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                tested = DataStore.currentProfile
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return 123
            }
        }
        fun switch(from: Long, to: Long) {
            DataStore.selectedProxy = to
            DataStore.currentProfile = to
            main.cbSelectorUpdate(from, to)
        }
        try {
            IoGate().use {
                switch(a, b)
                main.binding.stats.performClick()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                assertEquals(b, tested)
                if (switchBack) switch(b, a)
            }
        } finally {
            release.countDown()
        }
        UiSettle.settle()
        main.connection.service = null
        assertEquals(if (switchBack) "Tokyo 01 VMess" else "Singapore 02 SS",
            main.findViewById<TextView>(R.id.street_profile).text.toString())
        assertEquals(if (switchBack) main.getString(R.string.street_tap) else "123 ms",
            main.findViewById<TextView>(R.id.street_action).text.toString())
        assertEquals(!switchBack, main.findViewById<View>(R.id.street_cat).isShown)
    }

    @Test fun newProfileTestSurvivesDelayedNameRefresh() = testWhileProfileRefreshIsPending(false)

    @Test fun returningBeforeNameRefreshDiscardsIntermediateProfileTest() = testWhileProfileRefreshIsPending(true)

    // 选择 B 触发的名称查询仍在排队。分别在后台切换前后完成测速，再让名称先于选择器通知到达。
    private fun finishTestDuringSelection(testNewProfile: Boolean) {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val (a, b) = UiFixtures.profileIds(DataStore.selectedGroup)
        main.connect()
        val name = main.findViewById<TextView>(R.id.street_profile)
        val action = main.findViewById<TextView>(R.id.street_action)
        val cat = main.findViewById<View>(R.id.street_cat)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = if (DataStore.currentProfile == a) 77 else 138
        }
        val result = if (testNewProfile) "138 ms" else "77 ms"
        IoGate().use {
            DataStore.selectedProxy = b
            if (testNewProfile) DataStore.currentProfile = b
            main.binding.stats.performClick()
            // IO 被占用，不能等所有工作线程空闲，只推进主线程直到测速结果已经显示。
            val mainLooper = shadowOf(Looper.getMainLooper())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (action.text.toString() != result && System.nanoTime() < deadline) {
                mainLooper.idle()
                LockSupport.parkNanos(1_000_000)
            }
            assertEquals(result, action.text.toString())
            assertTrue(cat.isShown)
            assertEquals("Tokyo 01 VMess", name.text.toString())
            if (!testNewProfile) DataStore.currentProfile = b
        }
        main.connection.service = null
        fun checkSelection() {
            UiSettle.settle()
            assertEquals("Singapore 02 SS", name.text.toString())
            assertEquals(if (testNewProfile) result else main.getString(R.string.street_tap), action.text.toString())
            assertEquals(testNewProfile, cat.isShown)
        }
        checkSelection()
        main.cbSelectorUpdate(a, b)
        checkSelection()
    }

    @Test fun nameChangeClearsOldTestCompletedAfterSelection() = finishTestDuringSelection(false)

    @Test fun nameChangeKeepsNewTestCompletedAfterSelection() = finishTestDuringSelection(true)

    @Test fun testFinishingBeforeSelectorNotificationChecksRunningProfile() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val (a, b) = UiFixtures.profileIds(DataStore.selectedGroup)
        DataStore.currentProfile = a
        main.connect()
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                // 后台已经落库，但选择器通知还没有到达主线程。
                DataStore.currentProfile = b
                return 123
            }
        }
        main.tap(main.binding.stats)
        main.connection.service = null
        assertEquals(b, DataStore.currentProfile)
        assertEquals(main.getString(R.string.street_tap), main.findViewById<TextView>(R.id.street_action).text)
        assertFalse(main.findViewById<View>(R.id.street_cat).isShown)
    }

    private fun renameProfile(id: Long, name: String, port: Int? = null) {
        ui.viaWorker {
            runBlocking {
                val row = ProfileRepository.getProfile(id)!!
                row.requireBean().name = name
                if (port != null) row.requireBean().serverPort = port
                assertTrue(ProfileRepository.updateProfile(row))
                GroupRepository.postReload(row.groupId)
            }
        }
    }

    @Test fun disconnectedCardFollowsOnlyTheSelectedProfileAcrossPages() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val (a, b) = UiFixtures.profileIds(DataStore.selectedGroup)
        val name = main.findViewById<TextView>(R.id.street_profile)
        main.page(R.id.nav_settings)
        renameProfile(a, "First")
        assertEquals("First", name.text.toString())
        DataStore.selectedProxy = b
        UiSettle.settle()
        renameProfile(a, "Old selection")
        assertEquals("Singapore 02 SS", name.text.toString())
        renameProfile(b, "Second")
        assertEquals("Second", name.text.toString())
    }

    @Test fun disconnectedCardResumesWithTheLatestNameAfterReturningToForeground() {
        DataStore.streetUi = true
        val controller = ui.launchMain()
        val name = controller.get().findViewById<TextView>(R.id.street_profile)
        val id = DataStore.selectedProxy
        controller.pause().stop()
        UiSettle.settle()
        renameProfile(id, "While away")
        assertEquals("Tokyo 01 VMess", name.text.toString())
        controller.start().resume()
        UiSettle.settle()
        assertEquals("While away", name.text.toString())
        renameProfile(id, "Visible again")
        assertEquals("Visible again", name.text.toString())
    }

    @Test fun renameWhileConnectedKeepsRunningNameAndLatencyUntilDisconnect() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val name = main.findViewById<TextView>(R.id.street_profile)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = 86
        }
        main.stateChanged(BaseService.State.Connected, "Running", null)
        UiSettle.settle()
        main.tap(main.binding.stats)
        renameProfile(DataStore.selectedProxy, "New name")
        assertEquals("Running", name.text.toString())
        assertEquals("86 ms", main.findViewById<TextView>(R.id.street_action).text.toString())
        assertTrue(main.findViewById<View>(R.id.street_cat).isShown)
        main.stateChanged(BaseService.State.Stopped, null, null)
        UiSettle.settle()
        assertEquals("New name", name.text.toString())
        main.connection.service = null
    }

    @Test fun resumeKeepsRunningProfileAndLatencyAfterSameRowChanges() = checkRunningProfileOnResume(false)

    @Test fun resumeDiscardsLatencyIfServiceReplacedProfileWithSameId() = checkRunningProfileOnResume(true)

    private fun checkRunningProfileOnResume(replaced: Boolean) {
        DataStore.streetUi = true
        val controller = ui.launchMain()
        val main = controller.get()
        val name = main.findViewById<TextView>(R.id.street_profile)
        val action = main.findViewById<TextView>(R.id.street_action)
        val id = DataStore.currentProfile
        var running = "Tokyo 01 VMess"
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = 86
            override fun getProfileName() = running
        }
        main.stateChanged(BaseService.State.Connected, running, null)
        UiSettle.settle()
        main.tap(main.binding.stats)
        assertEquals("86 ms", action.text.toString())
        renameProfile(id, "New endpoint", port = 8443)
        assertEquals(running, name.text.toString())
        controller.pause().stop()
        UiSettle.settle()
        if (replaced) running = "New endpoint"
        controller.start().resume()
        UiSettle.settle()
        assertEquals(id, DataStore.currentProfile)
        assertEquals(running, name.text.toString())
        assertEquals(if (replaced) main.getString(R.string.street_tap) else "86 ms", action.text.toString())
        assertEquals(!replaced, main.findViewById<View>(R.id.street_cat).isShown)
        main.stateChanged(BaseService.State.Stopped, null, null)
        UiSettle.settle()
        assertEquals("New endpoint", name.text.toString())
        main.connection.service = null
    }

    @Test fun sameIdServiceRestartClearsLatencyEvenWhenNameDoesNotChange() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = 86
            override fun getProfileName() = "Running"
        }
        main.connect()
        main.tap(main.binding.stats)
        val result = main.findViewById<TextView>(R.id.street_action)
        assertEquals("86 ms", result.text)
        main.stateChanged(BaseService.State.Connecting, null, null)
        main.stateChanged(BaseService.State.Connected, "Running", null)
        UiSettle.settle()
        assertEquals(main.getString(R.string.street_tap), result.text)
        assertFalse(main.findViewById<View>(R.id.street_cat).isShown)
        main.connection.service = null
    }

    @Test fun changedRunningNameDuringTestDiscardsResultEvenWithSameId() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val id = DataStore.currentProfile
        main.connection.service = object : ISagerNetService.Default() {
            @Volatile var title = "Running"
            override fun getProfileName() = title
            override fun urlTest(): Int {
                title = "Replacement"
                return 86
            }
        }
        main.connect()
        val name = main.findViewById<TextView>(R.id.street_profile)
        assertEquals("Running", name.text.toString())
        main.tap(main.binding.stats)
        assertEquals(id, DataStore.currentProfile)
        assertEquals("Replacement", name.text.toString())
        assertEquals(main.getString(R.string.street_tap), main.findViewById<TextView>(R.id.street_action).text)
        assertFalse(main.findViewById<View>(R.id.street_cat).isShown)
        main.connection.service = null
    }

    @Test fun unavailableServiceTitleKeepsLastConfirmedNameOnlyForSameRunningId() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val (a, b) = UiFixtures.profileIds(DataStore.selectedGroup)
        main.connection.service = object : ISagerNetService.Default() {
            override fun getProfileName(): String = throw android.os.RemoteException()
        }
        main.stateChanged(BaseService.State.Connected, "Running", null)
        UiSettle.settle()
        val name = main.findViewById<TextView>(R.id.street_profile)
        renameProfile(a, "New endpoint")
        main.binding.stats.refreshProfile()
        UiSettle.settle()
        assertEquals("Running", name.text.toString())
        DataStore.currentProfile = b
        main.cbSelectorUpdate(a, b)
        UiSettle.settle()
        assertEquals("Singapore 02 SS", name.text.toString())
        main.connection.service = null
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
        main.connect()
        assertFalse(cat.isShown)
        main.tap(main.binding.fab)
        assertEquals(0, tests)
        main.tap(stats)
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

    private fun MainActivity.applySystemBars(left: Int = 20, right: Int = 0, bottom: Int = 24, top: Int = 24) {
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { _, insets ->
            WindowInsetsCompat.Builder(insets)
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(left * 2, top * 2, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, right * 2, bottom * 2))
                .build()
        }
        ViewCompat.dispatchApplyWindowInsets(content, WindowInsetsCompat.Builder().build())
        UiSettle.settle()
    }

    private fun checkShortWindow(
        widthDp: Int, heightDp: Int, fontScale: Float = 1f, left: Int = 20, bottom: Int = 24, right: Int = 0,
    ) {
        RuntimeEnvironment.setQualifiers("en-rUS-w${widthDp}dp-h${heightDp}dp-land-notnight-xhdpi")
        RuntimeEnvironment.setFontScale(fontScale)
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 12).get()
        main.applySystemBars(left = left, right = right, bottom = bottom)
        val config = main.hostedFragment<ConfigurationFragment>()
        val list = config.getCurrentGroupFragment()!!.listViewOrNull!!
        val footer = main.findViewById<View>(R.id.street_footer)
        val available = top(footer) - top(list)
        assertTrue("列表可见高度仅 ${available}px", available >= 48 * main.resources.displayMetrics.density)
        assertTrue(config.tabLayout.isShown && config.tabLayout.width > 0)
        assertTrue(main.binding.fab.isShown && main.binding.fab.isClickable)
        assertTrue(main.binding.dock.isShown && main.binding.dock.width > 0)
        main.connect()
        for (id in listOf(R.id.street_profile, R.id.street_action)) {
            val text = main.findViewById<TextView>(id)
            assertTrue(text.isShown && text.width > 0 && text.layout.getEllipsisCount(0) < text.length())
        }
        assertTrue(main.binding.dock.width >= 4 * 48 * main.resources.displayMetrics.density)
        assertTrue(top(footer) - top(list) >= 48 * main.resources.displayMetrics.density)
        gapAboveControls(main, list)
        val last = list.getChildAt(list.childCount - 1)
        assertTrue(top(last) + last.height <= top(footer))
        main.tap(main.binding.dock.descendants.single { it.contentDescription == "Settings" })
        assertTrue(main.findViewById<EditText>(R.id.street_search_input).width > 0)
    }

    @Test fun landscapeLeavesRoomForProfiles() = checkShortWindow(640, 320)

    @Test fun splitScreenLeavesRoomForProfiles() = checkShortWindow(640, 250)

    @Test fun narrowSplitScreenKeepsProfileAndActionsVisible() = checkShortWindow(360, 250)

    @Test fun largeTextInSplitScreenStillLeavesTouchSpace() = checkShortWindow(360, 250, 2f)

    @Test fun cutoutInVeryShortWindowLeavesRoomForProfiles() = checkShortWindow(600, 220, left = 32)

    @Test fun cutoutAndLargeTextInVeryShortWindowLeaveRoomForProfiles() = checkShortWindow(600, 220, 1.5f, 32)

    @Test fun cutoutAndLargeTextInSplitScreenLeaveRoomForProfiles() = checkShortWindow(600, 250, 1.5f, 32)

    @Test fun bottomNavigationInSplitScreenLeavesRoomForProfiles() = checkShortWindow(620, 250, left = 28, bottom = 48)

    @Test fun bottomNavigationInShortNarrowWindowLeavesRoomForProfiles() =
        checkShortWindow(500, 220, left = 0, bottom = 48)

    @Test fun bottomNavigationBelowOldSideBySideLimitLeavesRoomForProfiles() =
        checkShortWindow(512, 250, left = 0, bottom = 48)

    @Test fun bottomNavigationAndLargeTextInNarrowWindowKeepControlsUsable() =
        checkShortWindow(480, 220, 2f, left = 24, bottom = 48)

    @Test fun bottomNavigationInPhoneWidthSplitScreenKeepsControlsUsable() =
        checkShortWindow(360, 220, left = 0, bottom = 48)

    @Test fun minimumSingleRowWidthKeepsProfileAndTestReadable() =
        checkShortWindow(360, 220, left = 40, bottom = 48)

    @Test fun minimumWidthWithDoubleFontKeepsBothLabelsReadable() =
        checkShortWindow(360, 220, 2f, left = 40, bottom = 48)

    @Test fun belowMinimumWidthKeepsListAndActionsReachable() =
        checkShortWindow(340, 220, left = 24, bottom = 48)

    @Test fun rightCutoutAndBottomBarInVeryShortWindowKeepListReachable() =
        checkShortWindow(360, 220, left = 0, right = 48, bottom = 48)

    @Test fun narrowWindowWithLargeFontKeepsListAndLabelsUsable() =
        checkShortWindow(360, 250, 2f, left = 48, bottom = 48)

    @Test fun narrowDockWithFullPaddingKeepsListReachable() =
        checkShortWindow(344, 220, 2f, left = 48, bottom = 48)

    @Test fun narrowDockReclaimsPaddingBeforeReducingTouchTargets() =
        checkShortWindow(320, 220, 2f, left = 32, bottom = 48)

    @Test fun cutoutBelowSixTouchTargetsStillLeavesListAndSettingsReachable() {
        RuntimeEnvironment.setQualifiers("en-rUS-w320dp-h220dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 10).get()
        main.applySystemBars(left = 48, bottom = 48)
        val list = main.hostedFragment<ConfigurationFragment>().getCurrentGroupFragment()!!.listViewOrNull!!
        val footer = main.findViewById<View>(R.id.street_footer)
        main.connect()
        assertTrue(top(footer) - top(list) >= 96)
        assertTrue(main.binding.stats.width - main.binding.fab.width >= 96)
        val settings = main.binding.dock.descendants.single { it.contentDescription == "Settings" }
        assertTrue(settings.width >= 88 && settings.height >= 96)
        main.tap(settings)
        assertTrue(main.findViewById<EditText>(R.id.street_search_input).isShown)
    }

    @Test fun stackedLabelsRestoreFontAndKeepIndependentTestAndPowerTargets() {
        RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h500dp-port-notnight-xhdpi")
        RuntimeEnvironment.setFontScale(2f)
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 10).get()
        main.applySystemBars(left = 40, bottom = 48)
        var power = 0
        var tests = 0
        main.binding.fab.setOnClickListener { power++ }
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                tests++
                return 86
            }
        }
        main.connect()
        val name = main.findViewById<TextView>(R.id.street_profile)
        val action = main.findViewById<TextView>(R.id.street_action)
        val sizes = listOf(name.textSize, action.textSize)
        main.resizeHeight(220)
        assertEquals(720, main.binding.root.width)
        assertEquals(main.getString(R.string.street_test_short), action.text)
        assertEquals(0, action.layout.getEllipsisCount(0))
        assertTrue(name.length() - name.layout.getEllipsisCount(0) >= 2)
        assertTrue(top(action) + action.height <= top(name))
        assertTrue(main.binding.stats.width - main.binding.fab.width >= 96)
        assertTrue(main.binding.fab.width >= 96 && main.binding.fab.height >= 96)
        main.tap(main.binding.fab)
        assertEquals(1, power)
        assertEquals(0, tests)
        main.resizeHeight(500)
        assertEquals(main.getString(R.string.street_tap), action.text)
        assertEquals(sizes, listOf(name.textSize, action.textSize))
        main.resizeHeight(220)
        main.tap(action)
        assertEquals(1, tests)
        assertEquals(1, power)
        assertEquals("86 ms", action.text)
        assertFalse(main.findViewById<View>(R.id.street_cat).isShown)
        main.resizeHeight(500)
        assertTrue(main.findViewById<View>(R.id.street_cat).isShown)
        assertEquals("86 ms", action.text)
        assertEquals(sizes, listOf(name.textSize, action.textSize))
        main.connection.service = null
    }

    @Test fun resizingFromSingleRowRestoresSpeedsAndKeepsIndependentActions() {
        RuntimeEnvironment.setQualifiers("en-rUS-w500dp-h414dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 12).get()
        main.applySystemBars(left = 0, bottom = 48)
        var power = 0
        var tests = 0
        main.binding.fab.setOnClickListener { power++ }
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                tests++
                return 86
            }
        }
        main.connect()
        val footer = main.findViewById<View>(R.id.street_footer)
        val list = main.hostedFragment<ConfigurationFragment>().getCurrentGroupFragment()!!.listViewOrNull!!
        val original = footer.height
        repeat(2) { turn ->
            main.resizeHeight(220)
            assertTrue(top(footer) - top(list) >= 96)
            assertFalse(main.findViewById<View>(R.id.tx).isShown)
            assertTrue(main.binding.fab.height >= 96 && main.binding.fab.width >= 96)
            main.tap(main.binding.fab)
            assertEquals(turn + 1, power)
            assertEquals(turn, tests)
            main.tap(main.binding.stats)
            assertEquals(turn + 1, tests)
            assertEquals(turn + 1, power)
            main.resizeHeight(414)
            assertEquals(original, footer.height)
            assertTrue(main.findViewById<View>(R.id.tx).isShown)
            assertEquals("86 ms", main.findViewById<TextView>(R.id.street_action).text.toString())
        }
        main.connection.service = null
    }

    @Test fun extraProfileLineAtFullHeaderHeightLeavesRoomForProfiles() = checkShortWindow(710, 400, 2f, 34)

    @Test fun changingSystemBarsRechecksFooterSpaceWithoutResizingWindow() {
        RuntimeEnvironment.setQualifiers("en-rUS-w600dp-h250dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 12).get()
        main.connect()
        val list = main.hostedFragment<ConfigurationFragment>().getCurrentGroupFragment()!!.listViewOrNull!!
        val footer = main.findViewById<View>(R.id.street_footer)
        fun checkBars(topInset: Int, bottomInset: Int, beside: Boolean) {
            main.applySystemBars(left = 32, top = topInset, bottom = bottomInset)
            assertTrue(top(footer) - top(list) >= 48 * main.resources.displayMetrics.density)
            assertEquals(beside, top(main.binding.dock) < top(main.binding.stats) + main.binding.stats.height)
        }
        checkBars(24, 24, false)
        checkBars(32, 24, true)
        checkBars(24, 24, false)
        checkBars(24, 48, true)
        checkBars(24, 24, false)
    }

    @Test fun sideNavigationBarLeavesReadableProfileName() {
        RuntimeEnvironment.setQualifiers("en-rUS-w600dp-h320dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        main.connect()
        val name = main.findViewById<TextView>(R.id.street_profile)
        fun checkName() {
            assertEquals("Tokyo 01 VMess", name.text.toString())
            assertTrue(name.isShown && name.width > 0)
            assertTrue("节点名全部被省略", name.layout.getEllipsisCount(0) < name.length())
        }
        main.applySystemBars(left = 32, right = 48, bottom = 0)
        checkName()
        main.applySystemBars(left = 0)
        checkName()
        main.applySystemBars(left = 32, right = 48, bottom = 0)
        checkName()
    }

    @Test fun compactToolbarGapLocatesSelectedProfileAndTabsStillSwitch() {
        RuntimeEnvironment.setQualifiers("en-rUS-w640dp-h340dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 20).get()
        val config = main.hostedFragment<ConfigurationFragment>()
        val list = config.getCurrentGroupFragment()!!.listViewOrNull!!
        // 等首次定位完成，再滚到末尾，从窗口发送真实触摸。
        UiSettle.settle(600)
        UiSettle.advanceFrames(15)
        list.scrollBy(0, 1_000_000)
        UiSettle.settle()
        assertTrue(list.firstVisible() > 0)
        val bar = config.toolbar
        main.tap(bar.width * .58f, top(bar) + bar.height / 2f)
        UiSettle.settle(500)
        assertEquals(0, list.firstVisible())
        main.tap(config.tabLayout.getTabAt(1)!!.view)
        UiSettle.settle(500)
        assertEquals(1, config.groupPager.currentItem)
    }

    // 改变实际可用高度，不触发 Activity 重建或重新加载资源。
    private fun MainActivity.resizeHeight(dp: Int) {
        val pixels = (dp * resources.displayMetrics.density).toInt()
        binding.root.updateLayoutParams { height = pixels }
        UiSettle.settle()
        assertEquals(pixels, binding.root.height)
    }

    @Test fun shrinkingToolbarKeepsLastSelectedTabInView() {
        RuntimeEnvironment.setQualifiers("en-rUS-w360dp-h414dp-port-notnight-xhdpi")
        RuntimeEnvironment.setFontScale(1.3f)
        DataStore.streetUi = true
        UiFixtures.install()
        ui.bg {
            GroupRepository.createGroup(ProxyGroup(name = "G3"))
            GroupRepository.createGroup(ProxyGroup(name = "G4"))
        }
        DataStore.selectedGroup = UiFixtures.groupIds().last()
        val main = ui.launch<MainActivity>().get()
        val config = main.hostedFragment<ConfigurationFragment>()
        val tabs = config.tabLayout
        fun checkLastTab() {
            assertEquals(3, config.groupPager.currentItem)
            assertEquals(3, tabs.selectedTabPosition)
            val view = tabs.getTabAt(3)!!.view
            val visible = Rect()
            assertTrue("选中页签已滚出视野", view.getGlobalVisibleRect(visible))
            assertEquals(view.width, visible.width())
        }
        UiSettle.settle(500)
        checkLastTab()
        val wide = tabs.width
        for (height in listOf(365, 414, 365)) {
            main.resizeHeight(height)
            assertEquals(height < 400, tabs.width < wide)
            checkLastTab()
        }
    }

    @Test fun narrowingWindowKeepsSelectedTabVisibleWithoutChangingHeight() =
        checkTabWidthChange(height = 500)

    @Test fun narrowingCompactToolbarKeepsSelectedTabVisible() =
        checkTabWidthChange(height = 320)

    @Test fun narrowingWindowRespectsTabManuallyScrolledOutOfView() =
        checkTabWidthChange(height = 500, scrolledAway = true)

    private fun checkTabWidthChange(height: Int, scrolledAway: Boolean = false) {
        RuntimeEnvironment.setQualifiers("en-rUS-w700dp-h${height}dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        UiFixtures.install()
        ui.bg {
            for (i in 3..8) GroupRepository.createGroup(ProxyGroup(name = "Group $i"))
        }
        val last = UiFixtures.groupIds().last()
        DataStore.selectedGroup = last
        val main = ui.launch<MainActivity>().get()
        val config = main.hostedFragment<ConfigurationFragment>()
        val tabs = config.tabLayout
        UiSettle.settle(600)
        val item = tabs.getTabAt(7)!!.view
        val visible = Rect()
        assertTrue(item.getGlobalVisibleRect(visible))
        val initialWidth = tabs.width
        var selections = 0
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) { selections++ }
            override fun onTabReselected(tab: TabLayout.Tab) { selections++ }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
        })
        if (scrolledAway) {
            tabs.scrollTo(0, 0)
            UiSettle.settle()
            assertFalse(item.getGlobalVisibleRect(visible))
        }
        for (width in listOf(360, 700, 320)) {
            main.binding.root.updateLayoutParams { this.width = width * 2 }
            UiSettle.settle(600)
            assertEquals(height * 2, main.binding.root.height)
            assertEquals(width < 700, tabs.width < initialWidth)
            assertEquals(7, tabs.selectedTabPosition)
            assertEquals(7, config.groupPager.currentItem)
            assertEquals(last, DataStore.selectedGroup)
            assertEquals(0, selections)
            assertEquals(!scrolledAway, item.getGlobalVisibleRect(visible))
            if (scrolledAway) assertEquals(0, tabs.scrollX)
            else assertEquals(item.width, visible.width())
        }
    }

    @Test fun resizingWithoutRecreationReflowsBothBarsInEitherDirection() {
        RuntimeEnvironment.setQualifiers("en-rUS-w640dp-h414dp-land-notnight-xhdpi")
        RuntimeEnvironment.setFontScale(2f)
        DataStore.streetUi = true
        val main = ui.launchMain(extraProfiles = 12).get()
        main.applySystemBars(left = 34)
        main.connect()
        val config = main.hostedFragment<ConfigurationFragment>()
        val list = config.getCurrentGroupFragment()!!.listViewOrNull!!
        val footer = main.findViewById<View>(R.id.street_footer)
        val originalHeight = footer.height
        fun resize(dp: Int): Int {
            main.resizeHeight(dp)
            val available = top(footer) - top(list)
            assertTrue("窗口 ${dp}dp 时列表仅剩 ${available}px", available >= 96)
            assertTrue(config.tabLayout.isShown && config.tabLayout.tabCount == 2)
            val name = main.findViewById<TextView>(R.id.street_profile)
            assertEquals("Tokyo 01 VMess", name.text.toString())
            assertTrue(name.isShown && name.width > 0 && name.layout.getEllipsisCount(0) < name.length())
            assertEquals(dp >= 320, main.findViewById<View>(R.id.status).isShown)
            assertEquals(dp >= 320, main.findViewById<View>(R.id.tx).isShown)
            return available
        }
        val shrunk = resize(361)
        assertTrue(config.toolbar.title.isNullOrEmpty())
        assertTrue(footer.height < originalHeight)
        resize(250)
        assertEquals(shrunk, resize(361))
        resize(414)
        assertEquals(originalHeight, footer.height)
        assertEquals(main.getString(R.string.app_name), config.toolbar.title)
        assertEquals(shrunk, resize(361))
        gapAboveControls(main, list)
    }

    @Test fun resizingKeepsSettingsSearchAndFocus() {
        RuntimeEnvironment.setQualifiers("en-rUS-w640dp-h414dp-land-notnight-xhdpi")
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        main.page(R.id.nav_settings)
        val field = main.findViewById<EditText>(R.id.street_search_input)
        assertTrue(field.requestFocus())
        field.setText("Sunny")
        UiSettle.settle()
        for (height in listOf(361, 414)) {
            main.resizeHeight(height)
            assertTrue(field.isShown && field.isFocused && field.width > 0)
            assertEquals("Sunny", field.text.toString())
            assertEquals(1, main.settingsList().listView.adapter!!.itemCount)
        }
    }

    @Test fun settingsSearchOmitsMeteredOnApi24() = checkMeteredSearch(24, false)

    @Test fun settingsSearchOmitsMeteredOnApi27() = checkMeteredSearch(27, false)

    @Test fun settingsSearchIncludesMeteredOnApi28() = checkMeteredSearch(28, true)

    private fun checkMeteredSearch(sdk: Int, visible: Boolean) {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        // 沿用仓库固定的 SDK 35 运行时，只在加载和搜索偏好时模拟系统版本判断。
        val original = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
            main.page(R.id.nav_settings)
            val field = main.findViewById<EditText>(R.id.street_search_input)
            field.setText(main.getString(R.string.metered))
            UiSettle.settle()
            val hub = main.settingsList()
            assertEquals(if (visible) 1 else 0, hub.listView.adapter!!.itemCount)
            assertEquals(visible, hub.findPreference<Preference>(SettingsPreferenceFragment.KEY_SERVICE)!!.isVisible)
            main.displayFragment(SettingsFragment.section(SettingsPreferenceFragment.KEY_SERVICE))
            UiSettle.settle()
            assertEquals(visible, main.settingsList().findPreference<Preference>(Key.METERED_NETWORK)?.isVisible == true)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", original)
        }
    }

    @Test fun settingsSearchMatchesOnlyVisibleInterfacePreferences() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        main.page(R.id.nav_settings)
        val field = main.findViewById<EditText>(R.id.street_search_input)
        val list = main.settingsList().listView
        field.setText(main.getString(R.string.pure_black))
        UiSettle.settle()
        assertEquals(0, list.adapter!!.itemCount)
        field.setText(main.getString(R.string.street_theme))
        UiSettle.settle()
        assertEquals(1, list.adapter!!.itemCount)
        list.getChildAt(0).performClick()
        UiSettle.settle()
        assertTrue(main.settingsList().findPreference<Preference>(Key.STREET_THEME)!!.isVisible)
        assertFalse(main.settingsList().findPreference<Preference>(Key.PURE_BLACK)!!.isVisible)
    }

    private fun GroupFragment.assertGroupMarks() {
        val holders = groupListView.holders<GroupFragment.GroupHolder>()
        assertEquals(groupAdapter.itemCount, holders.size)
        for (holder in holders) {
            val selected = holder.proxyGroup.id == DataStore.selectedGroup
            assertEquals(selected, holder.itemView.isSelected)
            assertEquals(selected, holder.groupName.compoundDrawablesRelative[2] != null)
        }
    }

    @Test fun deletingSelectedGroupMarksFallbackWithoutLeavingPage() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        main.page(R.id.nav_group)
        val groups = main.hostedFragment<GroupFragment>()
        groups.assertGroupMarks()
        val selected = DataStore.selectedGroup
        ui.viaWorker { runBlocking { GroupRepository.deleteGroup(selected) } }
        assertEquals(1, groups.groupAdapter.itemCount)
        assertEquals(groups.groupAdapter.getItemId(0), DataStore.selectedGroup)
        groups.assertGroupMarks()
    }

    @Test fun deletingSelectedGroupSkipsHiddenEmptyUngroupedRow() {
        DataStore.streetUi = true
        DataStore.rulesFirstCreate = true
        val hidden = ui.bg { GroupRepository.createGroup(ProxyGroup(ungrouped = true)) }
        val selected = ui.bg { GroupRepository.createGroup(ProxyGroup(name = "One")) }
        val fallback = ui.bg { GroupRepository.createGroup(ProxyGroup(name = "Two")) }
        DataStore.selectedGroup = selected.id
        val main = ui.launch<MainActivity>().get()
        main.page(R.id.nav_group)
        val groups = main.hostedFragment<GroupFragment>()
        assertEquals(listOf(selected.id, fallback.id), groups.groupAdapter.currentList.map { it.id })
        ui.viaWorker { runBlocking { GroupRepository.deleteGroup(selected.id) } }
        assertEquals(listOf(fallback.id), groups.groupAdapter.currentList.map { it.id })
        assertEquals(fallback.id, DataStore.selectedGroup)
        groups.assertGroupMarks()
        main.page(R.id.nav_configuration)
        val config = main.hostedFragment<ConfigurationFragment>()
        assertEquals(fallback.id, config.adapter.groupList[config.groupPager.currentItem].id)
        // 空的未分组仍可接收手动导入，删光普通组后也仍能回退到它。
        assertTrue(ui.offMain { GroupRepository.getGroup(hidden.id) }!!.ungrouped)
        main.page(R.id.nav_group)
        ui.viaWorker { runBlocking { GroupRepository.deleteGroup(fallback.id) } }
        assertEquals(hidden.id, DataStore.selectedGroup)
        main.hostedFragment<GroupFragment>().apply {
            assertEquals(listOf(hidden.id), groupAdapter.currentList.map { it.id })
            assertGroupMarks()
        }
    }

    @Test fun swipingCurrentGroupUpdatesFallbackOnlyAfterUndoWindowCloses() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        main.page(R.id.nav_group)
        val groups = main.hostedFragment<GroupFragment>()
        val (first, second) = groups.groupAdapter.groupList
        groups.groupAdapter.remove(0)
        groups.undoManager.remove(0 to first)
        UiSettle.settle()
        assertEquals(first.id, DataStore.selectedGroup)
        groups.assertGroupMarks()
        groups.undoManager.flush()
        UiSettle.settle()
        assertEquals(second.id, DataStore.selectedGroup)
        assertEquals(1, groups.groupAdapter.itemCount)
        groups.assertGroupMarks()
    }

    @Test fun filteredGroupMarksFollowSelectionAndRotateWithoutDuplicateNotifications() {
        DataStore.streetUi = true
        val controller = ui.launchMain()
        controller.get().page(R.id.nav_group)
        controller.rotate()
        val main = controller.get()
        val groups = main.hostedFragment<GroupFragment>()
        val (first, second) = groups.groupAdapter.groupList
        main.filter(1)
        groups.assertGroupMarks()
        val changes = AdapterEvents().also { groups.groupAdapter.registerAdapterDataObserver(it) }
        ui.offMain { DataStore.selectedGroup = second.id }
        UiSettle.settle()
        groups.assertGroupMarks()
        assertEquals(listOf(0), changes.changed.map { it.first })
        main.filter(0)
        changes.clear()
        DataStore.selectedGroup = first.id
        UiSettle.settle()
        groups.assertGroupMarks()
        assertEquals(listOf(0, 1), changes.changed.map { it.first }.sorted())
        assertEquals(2, changes.total)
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

package io.nekohasekai.sagernet.uitest

import android.graphics.Color
import android.view.View
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.drawToBitmap
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService.State
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.formatSpeed
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.uitest.UiSettle.advanceFrames
import io.nekohasekai.sagernet.utils.Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StreetStatusCardTest : UiTestBase() {
    private fun launch(
        scale: Float, qualifiers: String = "zh-rCN-w360dp-h800dp-port-notnight-xhdpi", fontScale: Float = 1f,
    ): MainActivity {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        ui.enableAnimationFrames(scale)
        return main
    }

    private fun View.box(): List<Int> {
        val xy = IntArray(2)
        getLocationInWindow(xy)
        return listOf(xy[0], xy[1], width, height)
    }

    @Test fun japaneseStatusKeepsTheNodeStill() = checkLocalizedRows("ja-rJP")

    @Test fun arabicStatusKeepsTheNodeStill() = checkLocalizedRows("ar-rEG-ldrtl")

    @Test fun enlargedJapaneseKeepsTheCardStill() = checkLocalizedRows("ja-rJP", 2f)

    @Test fun enlargedArabicKeepsTheCardStill() = checkLocalizedRows("ar-rEG-ldrtl", 2f)

    // 未连接、连接和测速结果会使用不同的字体。逐帧检查同一节点的实际位置与文字基线。
    private fun checkLocalizedRows(language: String, fontScale: Float = 1f) {
        val main = launch(1f, "${language}-w390dp-h800dp-port-notnight-xhdpi", fontScale)
        val bar = main.binding.stats
        val profile = main.findViewById<TextView>(R.id.street_profile)
        val dot = main.findViewById<View>(R.id.street_dot)
        val action = main.findViewById<TextView>(R.id.street_action)
        val icon = main.findViewById<View>(R.id.street_test_icon)
        val release = CountDownLatch(1)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                check(release.await(5, TimeUnit.SECONDS))
                return 1234
            }
        }
        fun positions() = listOf(profile, dot, bar, main.binding.fab, main.binding.tx.parent as View)
            .map { it.box() } to profile.baseline
        val before = positions()
        fun checkFrames() {
            repeat(18) {
                advanceFrames(1)
                assertEquals(before, positions())
            }
        }
        fun update(state: State) {
            main.stateChanged(state, null, null)
            UiSettle.settle()
            checkFrames()
        }
        try {
            update(State.Stopped)
            update(State.Connecting)
            update(State.Connected)
            val anchor = icon.box()
            val prompt = action.box()
            bar.performClick()
            checkFrames()
            assertTrue(main.findViewById<View>(R.id.street_wave).isShown)
            assertEquals(anchor, icon.box())
            release.countDown()
            UiSettle.settle()
            checkFrames()
            assertEquals(main.getString(R.string.street_latency, 1234), action.text)
            assertEquals(prompt, action.box())
            assertEquals(anchor, icon.box())
            assertTrue(main.findViewById<View>(R.id.street_cat).isShown)
            update(State.Stopping)
            update(State.Stopped)
        } finally {
            release.countDown()
            main.connection.service = null
        }
    }

    @Test fun moonLatencyStaysReadableOnTheDarkPanel() {
        DataStore.streetTheme = Theme.STREET_MOON
        val main = launch(0f)
        val bar = main.binding.stats
        val action = main.findViewById<TextView>(R.id.street_action)
        var reply = 600
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = reply
        }
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        fun resultColor(): Int {
            bar.performClick()
            UiSettle.settle()
            assertEquals(main.getString(R.string.street_latency, reply), action.text)
            val color = action.currentTextColor
            assertTrue(ColorUtils.calculateContrast(color, bar.cardBackgroundColor.defaultColor) >= 4.5)
            return color
        }
        val fast = resultColor()
        reply++
        assertTrue(fast != resultColor())
        main.connection.service = null
    }

    @Test fun splitScreenRoundingKeepsBothRowsAndProfilePosition() {
        val main = launch(0f, "zh-rCN-w360dp-h300dp-land-notnight-420dpi")
        val bar = main.binding.stats
        val profile = main.findViewById<TextView>(R.id.street_profile)
        val icon = main.findViewById<View>(R.id.street_test_icon)
        val original = main.binding.root.width
        assertEquals(945, original)
        for (pixels in listOf(original, original + 2, original)) {
            main.binding.root.updateLayoutParams { width = pixels }
            main.stateChanged(State.Stopped, null, null)
            UiSettle.settle()
            advanceFrames(3)
            assertEquals(pixels, main.binding.root.width)
            val before = profile.box()
            main.stateChanged(State.Connected, null, null)
            UiSettle.settle()
            bar.updateSpeed(98_760_000, 88_880_000)
            advanceFrames(3)
            assertTrue(main.binding.status.isShown && icon.isShown)
            assertEquals(before, profile.box())
            assertTrue(profile.box()[1] + profile.height <= icon.box()[1])
            for (text in listOf(main.binding.tx, main.binding.rx)) {
                assertTrue(text.isShown)
                assertEquals(0, text.layout.getEllipsisCount(0))
            }
        }
    }

    @Test fun compactCardKeepsTheNodeStill() = checkShortWindow(1.3f)

    @Test fun compactCardKeepsTheFullWidthForLargeLatencyText() = checkShortWindow(2f)

    private fun checkShortWindow(fontScale: Float) {
        val main = launch(0f, "zh-rCN-w320dp-h210dp-land-notnight-xhdpi", fontScale)
        val bar = main.binding.stats
        val profile = main.findViewById<TextView>(R.id.street_profile)
        val before = profile.box()
        val action = main.findViewById<TextView>(R.id.street_action)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest() = 2876
        }
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        bar.performClick()
        UiSettle.settle()
        advanceFrames(3)
        assertEquals(before, profile.box())
        assertTrue(main.binding.status.isShown && main.findViewById<View>(R.id.street_cat).isShown)
        assertTrue(main.binding.dock.box()[1] >= bar.box()[1] + bar.height)
        assertEquals("2876 毫秒", action.text)
        assertEquals(0, action.layout.getEllipsisCount(0))
        main.connection.service = null
    }

    @Test fun longTestPromptFitsWithDoubleTextSize() {
        val main = launch(0f, "ja-rJP-w320dp-h760dp-port-notnight-xhdpi", fontScale = 2f)
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        advanceFrames(3)
        val action = main.findViewById<TextView>(R.id.street_action)
        assertEquals(main.getText(R.string.street_tap), action.text)
        assertTrue(action.isShown)
        assertEquals(0, action.layout.getEllipsisCount(0))
        assertEquals(0, main.binding.status.layout.getEllipsisCount(0))
    }

    @Test fun largeTextKeepsBothSpeedUnitsAtPhoneWidth() {
        val main = launch(0f, "zh-rCN-w320dp-h760dp-port-notnight-xhdpi", fontScale = 2f)
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        advanceFrames(3)
        val bar = main.binding.stats
        val before = bar.box()
        for ((up, down) in listOf(98_760_000L to 88_880_000L, 0L to 1_540_000L, 875_000L to 9_990_000L)) {
            bar.updateSpeed(up, down)
            advanceFrames(4)
            for ((view, rate) in listOf(main.binding.tx to up, main.binding.rx to down)) {
                assertTrue(view.isShown)
                assertEquals(main.formatSpeed(rate), view.text)
                assertEquals(1, view.lineCount)
                assertEquals(0, view.layout.getEllipsisCount(0))
            }
            assertEquals(before, bar.box())
        }
    }

    @Test fun switchingDuringRetestClearsOnlyThePreviousResultBeforeTheWave() {
        val main = launch(1f)
        val bar = main.binding.stats
        val (a, b) = UiFixtures.profileIds(DataStore.selectedGroup)
        val name = main.findViewById<TextView>(R.id.street_profile)
        val action = main.findViewById<TextView>(R.id.street_action)
        val cat = main.findViewById<View>(R.id.street_cat)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        DataStore.currentProfile = a
        main.connection.service = object : ISagerNetService.Default() {
            override fun getProfileName() = if (DataStore.currentProfile == a) "Tokyo" else "Singapore"
            override fun urlTest(): Int {
                if (DataStore.currentProfile == a) return 86
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return 1123
            }
        }
        main.stateChanged(State.Connected, "Tokyo", null)
        UiSettle.settle()
        bar.performClick()
        UiSettle.settle()
        advanceFrames(18)
        assertEquals("86 毫秒", action.text)
        assertTrue(cat.isShown)

        // 名称查询落后于新测速。只空转主线程，不推进 150ms 的等待计时。
        var pending: Pair<String, Boolean>? = null
        name.doAfterTextChanged {
            if (it.toString() == "Singapore") {
                pending = action.text.toString() to cat.isShown
                release.countDown()
            }
        }
        try {
            IoGate().use {
                DataStore.selectedProxy = b
                DataStore.currentProfile = b
                main.cbSelectorUpdate(a, b)
                bar.performClick()
                assertTrue(started.await(5, TimeUnit.SECONDS))
            }
            UiSettle.settle()
            assertEquals(main.getString(R.string.street_testing) to false, pending)
            assertEquals("1123 毫秒", action.text)
            assertTrue(cat.isShown)
        } finally {
            release.countDown()
            main.connection.service = null
        }
    }

    // 在透明背景上按实际绘制的不透明度加权，包含猫尾巴、胡须和子视图的校正偏移。
    private fun View.checkCenter() {
        val bitmap = drawToBitmap()
        var weight = 0.0
        var cx = 0.0
        var cy = 0.0
        for (y in 0 until height) for (x in 0 until width) {
            val alpha = Color.alpha(bitmap.getPixel(x, y))
            weight += alpha
            cx += (x + 0.5) * alpha
            cy += (y + 0.5) * alpha
        }
        assertTrue(weight > 0)
        assertEquals(width / 2.0, cx / weight, 1.0)
        assertEquals(height / 2.0, cy / weight, 1.0)
    }

    @Test fun twoRowsStayStillAsPowerAndLatencyChange() {
        val main = launch(1f)
        val bar = main.binding.stats
        val profile = main.findViewById<TextView>(R.id.street_profile)
        val action = main.findViewById<TextView>(R.id.street_action)
        val icon = main.findViewById<View>(R.id.street_test_icon)
        val wave = main.findViewById<View>(R.id.street_wave)
        val cat = main.findViewById<View>(R.id.street_cat)
        fun header() = listOf(bar, main.binding.status, profile, main.binding.fab).map { it.box() }
        fun lower() = listOf(main.binding.tx, main.binding.rx, icon, action).map { it.box() }
        fun update(state: State) {
            main.stateChanged(state, null, null)
            UiSettle.settle()
            advanceFrames(16)
        }
        update(State.Stopped)
        val before = header()
        update(State.Connecting)
        assertEquals(before, header())
        assertEquals(main.getText(R.string.street_cancel_hint), main.binding.tx.text)
        update(State.Connected)
        bar.updateSpeed(230400L, 1536000L)
        advanceFrames(3)
        assertEquals(before, header())
        assertTrue(main.binding.status.right <= profile.left)
        assertTrue(profile.box()[1] + profile.height <= action.box()[1])
        val speeds = lower()
        val release = CountDownLatch(1)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                check(release.await(5, TimeUnit.SECONDS))
                return 1347
            }
        }
        try {
            bar.performClick()
            advanceFrames(7)
            assertFalse(wave.isShown)
            assertEquals(main.getText(R.string.street_tap), action.text)
            advanceFrames(20)
            assertTrue(wave.isShown)
            assertFalse(cat.isShown)
            assertEquals(main.getText(R.string.street_testing), action.text)
            icon.checkCenter()
            val frame = wave.drawToBitmap()
            advanceFrames(9)
            assertFalse(frame.sameAs(wave.drawToBitmap()))
            assertEquals(before, header())
            assertEquals(speeds, lower())
        } finally {
            release.countDown()
        }
        UiSettle.settle()
        advanceFrames(16)
        assertFalse(wave.isShown)
        assertTrue(cat.isShown)
        icon.checkCenter()
        assertEquals("1347 毫秒", action.text)
        assertEquals(main.getColorAttr(R.attr.streetSlow), action.currentTextColor)
        assertEquals(before, header())
        assertEquals(speeds, lower())
        bar.updateSpeed(98765000L, 101225000L)
        advanceFrames(4)
        for (view in listOf(main.binding.tx, main.binding.rx, action)) {
            assertEquals(1, view.lineCount)
            assertEquals(0, view.layout.getEllipsisCount(0))
        }
        assertEquals(before, header())
        update(State.Stopping)
        assertEquals(before, header())
        assertFalse(cat.isShown)
        update(State.Stopped)
        assertEquals(before, header())
        main.connection.service = null
    }

    @Test fun failedRetestClearsPreviousSuccessAndLateWave() {
        val main = launch(1f)
        val bar = main.binding.stats
        val action = main.findViewById<TextView>(R.id.street_action)
        val cat = main.findViewById<View>(R.id.street_cat)
        var calls = 0
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                if (++calls == 1) return 86
                throw java.io.IOException("timeout")
            }
        }
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        bar.performClick()
        UiSettle.settle()
        advanceFrames(16)
        assertTrue(cat.isShown)
        bar.performClick()
        UiSettle.settle()
        advanceFrames(24)
        assertFalse(cat.isShown)
        assertFalse(main.findViewById<View>(R.id.street_wave).isShown)
        assertEquals(main.getText(R.string.street_tap), action.text)
        assertEquals(main.getColorAttr(R.attr.streetPanelDetail), action.currentTextColor)
        assertEquals(1f, action.alpha)
        main.connection.service = null
    }

    @Test fun quickRetestSkipsWaveAndDisconnectCancelsPendingResult() {
        val main = launch(0f)
        val stats = main.binding.stats
        val action = main.findViewById<TextView>(R.id.street_action)
        val cat = main.findViewById<View>(R.id.street_cat)
        val wave = main.findViewById<View>(R.id.street_wave)
        var release = CountDownLatch(0)
        main.connection.service = object : ISagerNetService.Default() {
            override fun urlTest(): Int {
                check(release.await(5, TimeUnit.SECONDS))
                return 86
            }
        }
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        stats.performClick()
        UiSettle.settle()
        assertTrue(cat.isShown)
        assertEquals(main.getColorAttr(R.attr.streetGood), action.currentTextColor)
        release = CountDownLatch(1)
        try {
            stats.performClick()
            advanceFrames(5)
            assertTrue(cat.isShown)
            assertFalse(wave.isShown)
        } finally {
            release.countDown()
        }
        UiSettle.settle()
        advanceFrames(18)
        assertTrue(cat.isShown)
        assertFalse(wave.isShown)
        assertEquals("86 毫秒", action.text)
        release = CountDownLatch(1)
        try {
            stats.performClick()
            advanceFrames(16)
            assertFalse(cat.isShown)
            assertTrue(wave.isShown)
            val frame = wave.drawToBitmap()
            advanceFrames(10)
            assertTrue(frame.sameAs(wave.drawToBitmap()))
            main.stateChanged(State.Stopped, null, null)
        } finally {
            release.countDown()
        }
        UiSettle.settle()
        main.stateChanged(State.Connected, null, null)
        UiSettle.settle()
        advanceFrames(16)
        assertFalse(cat.isShown)
        assertFalse(wave.isShown)
        assertEquals(main.getText(R.string.street_tap), action.text)
        main.connection.service = null
    }
}

package io.nekohasekai.sagernet.uitest

import android.graphics.Color
import android.view.View
import android.widget.TextView
import androidx.core.view.drawToBitmap
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService.State
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.uitest.UiSettle.advanceFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StreetStatusCardTest : UiTestBase() {
    private fun launch(scale: Float): MainActivity {
        RuntimeEnvironment.setQualifiers("zh-rCN-w360dp-h800dp-port-notnight-xhdpi")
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

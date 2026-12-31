package io.nekohasekai.sagernet.uitest

import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService.State
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.uitest.UiSettle.advanceFrames
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.widget.ServiceButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreetPowerTest : UiTestBase() {
    private fun ServiceButton.frame() = drawable.toBitmap(48, 48)

    // 取弧线左右两端同一高度的笔画，亮段随时间换边，中央的竖线保持不动。
    private fun Bitmap.checkArc(right: Boolean) {
        val leftAlpha = Color.alpha(getPixel(6, 25))
        val rightAlpha = Color.alpha(getPixel(41, 25))
        assertTrue(if (right) rightAlpha > leftAlpha else leftAlpha > rightAlpha)
        assertEquals(255, Color.alpha(getPixel(24, 12)))
    }

    @Test fun progressStaysInsidePowerAndOnlyConnectedLightsTheButton() {
        DataStore.streetUi = true
        DataStore.streetTheme = Theme.STREET_SAKURA
        val main = ui.launchMain().get()
        val button = main.binding.fab
        val active = main.getColorAttr(R.attr.fabColorBackground)
        val power = button.drawable
        val idle = button.backgroundTintList!!.defaultColor
        ui.enableAnimationFrames()
        main.stateChanged(State.Connecting, null, null)
        advanceFrames(16)
        val waiting = button.backgroundTintList!!.defaultColor
        assertTrue(waiting != active && waiting != idle)
        assertTrue(ColorUtils.calculateContrast(button.imageTintList!!.defaultColor, waiting) >= 3.0)
        assertFalse(main.binding.fabProgress.isShown)
        assertTrue(button.isEnabled)
        assertEquals(main.getText(R.string.stop), button.contentDescription)
        button.frame().checkArc(right = true)
        advanceFrames(18)
        button.frame().checkArc(right = false)

        main.stateChanged(State.Connected, null, null)
        assertSame(power, button.drawable)
        assertEquals(active, button.backgroundTintList!!.defaultColor)
        main.stateChanged(State.Stopping, null, null)
        advanceFrames(16)
        assertFalse(main.binding.fabProgress.isShown)
        assertFalse(button.isEnabled)
        assertEquals(waiting, button.backgroundTintList!!.defaultColor)
        button.frame().checkArc(right = false)
        main.stateChanged(State.Stopped, null, null)
        assertSame(power, button.drawable)
        assertEquals(idle, button.backgroundTintList!!.defaultColor)
        assertTrue(button.isEnabled)
        assertEquals(main.getText(R.string.connect), button.contentDescription)
    }

    @Test fun disabledOrHiddenProgressIsStillAndResumesOnlyWhileWaiting() {
        DataStore.streetUi = true
        val main = ui.launchMain().get()
        val button = main.binding.fab
        val footer = main.findViewById<View>(R.id.street_footer)
        val power = button.drawable
        ui.enableAnimationFrames(scale = 0f)
        button.changeState(State.Connecting, false)
        val still = button.frame()
        still.checkArc(right = true)
        advanceFrames(16)
        assertTrue(still.sameAs(button.frame()))

        ui.enableAnimations()
        button.changeState(State.Connecting, false)
        advanceFrames(34)
        button.frame().checkArc(right = false)
        footer.visibility = View.INVISIBLE
        advanceFrames(16)
        assertTrue(still.sameAs(button.frame()))
        footer.visibility = View.VISIBLE
        advanceFrames(34)
        button.frame().checkArc(right = false)

        // Robolectric 把无限重复限制为一次。在第二轮中途取消，后台停止后回来也不能补播。
        advanceFrames(50)
        button.frame().checkArc(right = false)
        button.changeState(State.Stopping, true)
        advanceFrames(17)
        button.frame().checkArc(right = true)
        footer.visibility = View.INVISIBLE
        button.changeState(State.Stopped, true)
        footer.visibility = View.VISIBLE
        advanceFrames(20)
        assertSame(power, button.drawable)
        assertFalse(main.binding.fabProgress.isShown)
    }

    @Test fun classicStillShowsItsDelayedRing() {
        DataStore.streetUi = false
        val main = ui.launchMain().get()
        val button = main.binding.fab
        val ring = main.binding.fabProgress
        button.changeState(State.Connecting, false)
        assertFalse(ring.isShown)
        UiSettle.settle(advanceMs = main.resources.getInteger(R.integer.service_icon_morph_duration) + 1100L)
        assertTrue(ring.isShown)
        button.changeState(State.Connected, false)
        assertFalse(ring.isShown)
    }
}

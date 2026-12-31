package io.nekohasekai.sagernet.widget

import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.Shape
import android.view.animation.LinearInterpolator
import androidx.core.animation.doOnEnd
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withScale
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService.State
import io.nekohasekai.sagernet.ktx.animatorsEnabled
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.motionDuration

/** 晴日街角的电源键。等待时只点亮弧线的一段，连接成功才点亮整个按钮。 */
internal class StreetPower(private val button: ServiceButton) {
    private val context = button.context
    private val power = button.drawable
    private val active = context.getColorAttr(R.attr.fabColorBackground)
    private val onActive = context.getColorAttr(R.attr.fabColorForeground)
    private val detail = context.getColorAttr(R.attr.streetPanelDetail)
    private val waiting = ColorUtils.blendARGB(context.getColorAttr(R.attr.streetPanel), active, 0.16f)
    // 薄樱粉等亮色用作浅底上的细线时对比度不足，改用卡片文字色。
    private val highlight = if (ColorUtils.calculateContrast(active, waiting) >= 3.0) active
        else context.getColorAttr(R.attr.streetOnPanel)

    private var state = State.Idle
    private val busy get() = state == State.Connecting || state == State.Stopping
    private var visible = false
    private var phase = STILL_PHASE
    private val arc = ShapeDrawable(object : Shape() {
        override fun draw(canvas: Canvas, paint: Paint) {
            // 沿用 street_power 的 24dp 坐标，竖线固定，圆弧从右上端顺时针画到左上端。
            canvas.withScale(width / 24f, height / 24f) {
                drawLine(12f, 2.5f, 12f, 11.5f, paint)
                val alpha = paint.alpha
                paint.alpha = (alpha * 0.34f).toInt()
                drawPowerArc(0f, 1f, paint)

                // 亮段占全弧的 44%，两端裁短，经过缺口时不跨过竖线。
                val end = phase * (1f + HIGHLIGHT_LENGTH)
                val start = (end - HIGHLIGHT_LENGTH).coerceAtLeast(0f)
                val length = end.coerceAtMost(1f) - start
                if (length > 0f) {
                    paint.alpha = (alpha * (length / 0.09f).coerceAtMost(1f)).toInt()
                    drawPowerArc(start, length, paint)
                }
                paint.alpha = alpha
            }
        }

        private fun Canvas.drawPowerArc(start: Float, length: Float, paint: Paint) {
            drawArc(3.4f, 4.15f, 20.6f, 21.35f, -52.8f + start * 285.6f, length * 285.6f, false, paint)
        }
    }).apply {
        intrinsicWidth = power.intrinsicWidth
        intrinsicHeight = power.intrinsicHeight
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.2f
        paint.strokeCap = Paint.Cap.ROUND
    }
    private val sweep = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = context.motionDuration(com.google.android.material.R.attr.motionDurationExtraLong2, 800)
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            phase = if (state == State.Stopping) 1f - it.animatedFraction else it.animatedFraction
            arc.invalidateSelf()
        }
        doOnEnd {
            phase = STILL_PHASE
            arc.invalidateSelf()
        }
    }

    fun show(next: State) {
        val changed = state != next
        state = next
        button.backgroundTintList = ColorStateList.valueOf(when {
            busy -> waiting
            state.connected -> active
            else -> ColorUtils.setAlphaComponent(detail, 35)
        })
        button.imageTintList = ColorStateList.valueOf(when {
            busy -> highlight
            state.connected -> onActive
            else -> detail
        })
        button.setImageDrawable(if (busy) arc else power)
        updateSweep(changed)
    }

    fun setVisible(value: Boolean) {
        visible = value
        updateSweep()
    }

    // 重新绑定时也要显示正在进行的连接。中途取消时从当前亮段折返，重复的状态回调不重播。
    private fun updateSweep(stateChanged: Boolean = false) {
        when {
            !visible || !busy || !context.animatorsEnabled() -> sweep.cancel()
            !sweep.isStarted -> sweep.start()
            // reverse() 用总播放时间计算反向起点，第二轮起会停顿。只镜像当前周期的进度。
            stateChanged -> sweep.setCurrentFraction(1f - sweep.animatedFraction)
        }
    }

    private companion object {
        const val STILL_PHASE = 0.34f
        const val HIGHLIGHT_LENGTH = 0.44f
    }
}

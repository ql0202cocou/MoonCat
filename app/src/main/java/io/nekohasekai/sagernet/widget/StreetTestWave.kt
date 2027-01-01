package io.nekohasekai.sagernet.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.animation.doOnEnd
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withScale
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.animatorsEnabled
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ktx.motionDuration
import kotlin.math.PI
import kotlin.math.cos

/** 中心点固定，三对圆弧从内到外依次亮起。隐藏和关闭动画时不再刷新。 */
class StreetTestWave(context: Context, attrs: AttributeSet) : View(context, attrs) {
    internal val ink = context.getColorAttr(R.attr.fabColorBackground).let { color ->
        if (ColorUtils.calculateContrast(color, context.getColorAttr(R.attr.streetPanel)) >= 3.0) color
        else context.getColorAttr(R.attr.streetOnPanel)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        strokeWidth = 3.6f
        strokeCap = Paint.Cap.ROUND
    }
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = context.motionDuration(com.google.android.material.R.attr.motionDurationExtraLong2, 800)
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
        doOnEnd { invalidate() }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible || !context.animatorsEnabled()) pulse.cancel()
        else if (!pulse.isStarted) pulse.start()
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.withScale(width / 68f, height / 42f) {
            translate(34f, 21f)
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            drawCircle(0f, 0f, 3.6f, paint)
            paint.style = Paint.Style.STROKE
            for (i in 0..2) {
                val radius = 10f + 7f * i
                paint.alpha = if (pulse.isRunning) brightness((pulse.animatedFraction + 1f - i / 6f) % 1f)
                    else 255 - i * 75
                drawArc(-radius, -radius, radius, radius, -36.87f, 73.74f, false, paint)
                drawArc(-radius, -radius, radius, radius, 143.13f, 73.74f, false, paint)
            }
        }
    }

    private fun brightness(phase: Float): Int {
        // 前 29% 渐亮，再用 48% 淡回底色，留出短暂间隔。
        val t = if (phase < 0.29f) phase / 0.29f else ((0.77f - phase) / 0.48f).coerceAtLeast(0f)
        return 48 + (207 * (1 - cos(PI * t)) / 2).toInt()
    }
}

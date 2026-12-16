package io.nekohasekai.sagernet.widget

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import com.google.android.material.progressindicator.CircularProgressIndicator
import io.nekohasekai.sagernet.R

class StreetFooter @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val panel by lazy { findViewById<View>(R.id.street_panel_container) }
    private val stats by lazy { findViewById<StatsBar>(R.id.stats) }
    private val dock by lazy { findViewById<NavDock>(R.id.dock) }
    private var compact = false
    private var dockWidth = 0

    // 先让卡片、电源和导航正常分发，空白处的手势也停在这里，避免落到被遮住的节点。
    // 底栏本身没有点击动作，无需给键盘或读屏添加一个空焦点。
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        super.dispatchTouchEvent(event)
        return true
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        // API 28 及以下不能把颜色状态列表直接用作布局背景。
        panel.setBackgroundColor(context.getColor(R.color.profile_list_background))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 底栏贴在全屏容器底部，高度上限就是窗口高度。左右内边距已经避开刘海和侧边导航栏。
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val short = context.shortStreetWindow(height)
        val side = if (short && available >= context.streetDp(600)) {
            minOf(available * 2 / 5, context.streetDp(280))
        } else 0
        if (compact != short || dockWidth != side) {
            compact = short
            dockWidth = side
            arrange()
        }
        stats.arrangeStreet(available - side, height)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrange() {
        val beside = dockWidth > 0
        val narrow = compact && !beside
        orientation = if (beside) HORIZONTAL else VERTICAL
        gravity = if (beside) Gravity.CENTER_VERTICAL else Gravity.TOP or Gravity.START
        panel.updateLayoutParams<LinearLayout.LayoutParams> {
            width = if (beside) 0 else MATCH_PARENT
            weight = if (beside) 1f else 0f
        }
        val x = context.streetDp(if (beside) 4 else 12)
        val y = context.streetDp(if (beside) 4 else if (narrow) 0 else 8)
        panel.setPadding(x, y, x, y)
        val pad = context.streetDp(if (compact) 0 else 8)
        findViewById<View>(R.id.stats_content).apply {
            updatePadding(top = pad, bottom = pad)
            minimumHeight = context.streetDp(if (beside) 64 else if (narrow) 56 else 82)
        }
        val ring = context.streetDp(if (narrow) 56 else 62)
        val power = findViewById<ServiceButton>(R.id.fab)
        power.customSize = context.streetDp(if (narrow) 48 else 52)
        (power.parent as View).updateLayoutParams { height = ring }
        findViewById<CircularProgressIndicator>(R.id.fabProgress).indicatorSize = ring
        dock.updateLayoutParams {
            width = if (beside) dockWidth else MATCH_PARENT
            height = if (narrow) context.streetDp(48) else resources.getDimensionPixelSize(R.dimen.nav_dock_height)
        }
        // 窄分屏放不下大字号标签时保留图标和无障碍名称，窗口放大后恢复标签。
        dock.descendants.filterIsInstance<TextView>().forEach {
            it.visibility = if (narrow && it.lineHeight > context.streetDp(17)) GONE else VISIBLE
        }
    }
}

package io.nekohasekai.sagernet.widget

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.descendants
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import io.nekohasekai.sagernet.R

class StreetFooter @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val panel by lazy { findViewById<View>(R.id.street_panel_container) }
    private val stats by lazy { findViewById<StatsBar>(R.id.stats) }
    private val dock by lazy { findViewById<NavDock>(R.id.dock) }
    private var compact = false
    private var singleRow = false
    private var dockWidth = 0
    private var topInset = 0
    private var tightWidth = -1
    private var tightHeight = -1

    internal fun applySystemBars(insets: Insets) {
        if (topInset != insets.top || paddingBottom != insets.bottom) {
            topInset = insets.top
            tightHeight = -1
            requestLayout()
        }
        setPadding(insets.left, 0, insets.right, insets.bottom)
    }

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
        // 除去状态栏和顶栏，至少留出 48dp 可操作的列表。底栏的测量高度已含底部系统栏。
        val header = context.streetToolbarHeight(short) + if (short) 0 else context.streetDp(48)
        val limit = height - topInset - header - context.streetDp(48)
        val side = minOf(available * 2 / 5, context.streetDp(280))
        // 同一窗口已确认放不下时直接用紧凑布局，避免每次速率刷新都来回移动控件。
        if (tightWidth != available || tightHeight != height) {
            tightHeight = -1
            val beside = short && available >= context.streetDp(600)
            arrange(available, short, if (beside) side else 0)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            if (measuredHeight <= limit) return
            tightWidth = available
            tightHeight = height
        }
        // 三行卡片放不下时，窄屏先保留整行宽度。紧凑卡片和导航纵向只需 56dp + 48dp。
        val maxDock = available - context.streetDp(320)
        val minDock = 4 * context.streetDp(48) + 2 * resources.getDimensionPixelSize(R.dimen.nav_dock_padding)
        val room = limit - paddingBottom
        val vertical = !short || (maxDock < minDock && room >= context.streetDp(56) + context.streetDp(48))
        // 必须并排时优先给测速和电源各留 48dp，导航先收掉边距，再由四项均分。
        val slim = !vertical && (maxDock < minDock || room < context.streetDp(72))
        val width = when {
            vertical -> 0
            slim -> maxOf(side, minOf(minDock, available - 2 * context.streetDp(48)))
            else -> minOf(side, maxDock)
        }
        arrange(available, true, width, slim, tight = short)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrange(available: Int, small: Boolean, side: Int, slim: Boolean = false, tight: Boolean = false) {
        val beside = side > 0
        val x = context.streetDp(if (slim) 0 else if (beside) 4 else 12)
        val start = context.streetDp(if (slim) 4 else 16)
        val buttonWidth = context.streetDp(if (slim) 48 else 78)
        val column = available - side - 2 * x - start - context.streetDp(1) - buttonWidth
        // 窄屏先尝试让节点名独占一行，实测高度不足时才收起速率。
        stats.arrangeStreet(available - side, column, singleRow = slim, tightHeight = tight, beside = beside)
        if (compact == small && dockWidth == side && singleRow == slim) return
        compact = small
        singleRow = slim
        dockWidth = side
        val narrow = compact && !beside
        orientation = if (beside) HORIZONTAL else VERTICAL
        gravity = if (beside) Gravity.CENTER_VERTICAL else Gravity.TOP or Gravity.START
        panel.updateLayoutParams<LinearLayout.LayoutParams> {
            width = if (beside) 0 else MATCH_PARENT
            weight = if (beside) 1f else 0f
        }
        val y = context.streetDp(if (slim || narrow) 0 else if (beside) 4 else 8)
        panel.setPadding(x, y, x, y)
        val pad = context.streetDp(if (compact) 0 else 8)
        findViewById<View>(R.id.stats_content).apply {
            updatePaddingRelative(start = start, top = pad, bottom = pad)
            minimumHeight = context.streetDp(if (slim) 48 else if (beside) 64 else if (narrow) 56 else 82)
        }
        val power = findViewById<ServiceButton>(R.id.fab)
        power.customSize = context.streetDp(if (slim || narrow) 48 else 52)
        (power.parent as View).updateLayoutParams {
            height = context.streetDp(if (slim) 48 else if (narrow) 56 else 62)
            width = buttonWidth
        }
        val padding = resources.getDimensionPixelSize(R.dimen.nav_dock_padding)
        val edge = if (slim) ((dockWidth - 4 * context.streetDp(48)) / 2).coerceIn(0, padding) else padding
        dock.setContentPadding(edge, 0, edge, if (slim) 0 else padding)
        dock.updateLayoutParams {
            width = if (beside) dockWidth else MATCH_PARENT
            height = if (slim || narrow) context.streetDp(48) else resources.getDimensionPixelSize(R.dimen.nav_dock_height)
        }
        // 窄分屏放不下大字号标签时保留图标和无障碍名称，窗口放大后恢复标签。
        dock.descendants.filterIsInstance<TextView>().forEach {
            it.visibility = if ((slim || narrow) && it.lineHeight > context.streetDp(17)) GONE else VISIBLE
        }
    }
}

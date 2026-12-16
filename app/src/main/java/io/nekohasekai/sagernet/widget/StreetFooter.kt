package io.nekohasekai.sagernet.widget

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import com.google.android.material.progressindicator.CircularProgressIndicator
import io.nekohasekai.sagernet.R

// 矮窗口的宽度足以同时容纳卡片和四个导航入口才并排，0 表示导航单独占一行。
internal val Context.streetDockWidthDp: Int
    get() {
        val width = resources.configuration.screenWidthDp
        return if (shortStreetWindow && width >= 600) minOf(width * 2 / 5, 280) else 0
    }

class StreetFooter @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    // 先让卡片、电源和导航正常分发，空白处的手势也停在这里，避免落到被遮住的节点。
    // 底栏本身没有点击动作，无需给键盘或读屏添加一个空焦点。
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        super.dispatchTouchEvent(event)
        return true
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        // API 28 及以下不能把颜色状态列表直接用作布局背景。
        val panel = findViewById<View>(R.id.street_panel_container)
        panel.setBackgroundColor(context.getColor(R.color.profile_list_background))
        if (!context.shortStreetWindow) return

        val dock = findViewById<NavDock>(R.id.dock)
        val content = findViewById<View>(R.id.stats_content)
        val dockWidth = context.streetDockWidthDp
        content.updatePadding(top = 0, bottom = 0)
        if (dockWidth == 0) {
            // 窄分屏上下排，两行仍各有至少 48dp 的触摸范围。
            panel.updatePadding(top = 0, bottom = 0)
            val ring = context.streetDp(56)
            content.minimumHeight = ring
            val power = findViewById<ServiceButton>(R.id.fab)
            power.customSize = context.streetDp(48)
            (power.parent as View).updateLayoutParams { height = ring }
            findViewById<CircularProgressIndicator>(R.id.fabProgress).indicatorSize = ring
            dock.updateLayoutParams { height = context.streetDp(48) }
            // 大字号的标签放不下时只显示图标，各入口仍有完整的无障碍名称。
            dock.descendants.filterIsInstance<TextView>().forEach {
                if (it.lineHeight > context.streetDp(17)) it.visibility = GONE
            }
            return
        }

        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        panel.updateLayoutParams<LinearLayout.LayoutParams> {
            width = 0
            weight = 1f
        }
        val padding = context.streetDp(4)
        panel.setPadding(padding, padding, padding, padding)
        dock.updateLayoutParams { width = context.streetDp(dockWidth) }
        content.minimumHeight = context.streetDp(64)
    }
}

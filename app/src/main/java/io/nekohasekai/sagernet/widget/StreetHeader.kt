package io.nekohasekai.sagernet.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withTranslation
import androidx.core.view.children
import androidx.core.view.doOnNextLayout
import androidx.core.view.updateLayoutParams
import com.google.android.material.tabs.TabLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.utils.streetPalette
import kotlin.math.roundToInt

internal fun Context.streetDp(dp: Int) = (dp * resources.displayMetrics.density).roundToInt()

// 双行顶栏和底栏合计至少 262dp，再留出系统栏和一张节点卡片的高度。
internal fun Context.shortStreetWindow(height: Int) = height in 1 until streetDp(400)

internal fun Context.streetToolbarHeight(short: Boolean) = streetDp(if (short) 48 else 52)

/** 四个一级页面共用标题和操作行。状态栏插入区仍由 InsetAppBarLayout 接管。 */
internal fun Toolbar.streetHeader(art: Int, controls: View) {
    val bar = parent as InsetAppBarLayout
    val ctx = bar.context
    val page = bar.parent as View
    val fullTitle = title
    setTitleTextAppearance(ctx, R.style.TextAppearance_StreetTitle)
    setTitleMarginStart(ctx.streetDp(4))
    setBackgroundColor(android.graphics.Color.TRANSPARENT)
    bar.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
        ctx.getColorAttr(R.attr.appBarColor), ctx.getColorAttr(R.attr.streetSkyEnd)
    ))
    if (controls is TabLayout) {
        controls.background = null
        controls.tabMode = TabLayout.MODE_SCROLLABLE
        controls.tabGravity = TabLayout.GRAVITY_START
        controls.isTabIndicatorFullWidth = false
        controls.setSelectedTabIndicatorColor(ctx.getColorAttr(R.attr.streetTabLine))
        val ink = ctx.getColorAttr(com.google.android.material.R.attr.colorOnPrimaryContainer)
        controls.setTabTextColors(ColorUtils.setAlphaComponent(ink, 227), ink)
        controls.setPaddingRelative(ctx.streetDp(7), 0, 0, 0)
        controls.clipToPadding = false
        // 只改变宽度时不会换行。按旧视口判断选中项原本是否可见，保留用户主动横滑的位置。
        val bounds = Rect()
        controls.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left
            val oldWidth = oldRight - oldLeft
            if (width <= 0 || width >= oldWidth) return@addOnLayoutChangeListener
            val position = controls.selectedTabPosition
            val tab = controls.getTabAt(position)?.view ?: return@addOnLayoutChangeListener
            tab.getDrawingRect(bounds)
            controls.offsetDescendantRectToMyCoords(tab, bounds)
            bounds.offset(-controls.scrollX, 0)
            if (bounds.left < oldWidth && bounds.right > width) {
                controls.setScrollPosition(position, 0f, false)
            }
        }
    }
    val scene = StreetScene(ctx, art)
    val row = object : LinearLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // 长分组名交给可横滑的 TabLayout；窄屏和大字号优先给操作行留位置。
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val reserved = (ctx.streetDp(222) * resources.configuration.fontScale.coerceIn(1f, 1.35f)).roundToInt()
            val space = width - reserved
            scene.layoutParams.width = if (space < ctx.streetDp(75) ||
                (controls.hasFocus() && art == R.drawable.street_wind)) 0
                else minOf(space, ctx.streetDp(156))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    row.gravity = Gravity.CENTER_VERTICAL
    row.addView(scene, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
    var compact: Boolean? = null
    fun arrange(short: Boolean) {
        if (compact == short) return
        if (compact != null && controls is TabLayout) {
            // 页签换行后可用宽度会变。只跟随原本可见的选中项，不干扰手动横滑或再次触发选择。
            val position = controls.selectedTabPosition
            if (controls.getTabAt(position)?.view?.getLocalVisibleRect(Rect()) == true) {
                controls.doOnNextLayout {
                    if (controls.selectedTabPosition == position) controls.setScrollPosition(position, 0f, false)
                }
            }
        }
        compact = short
        val focus = controls.findFocus()
        (controls.parent as? ViewGroup)?.removeView(controls)
        updateLayoutParams { height = ctx.streetToolbarHeight(short) }
        if (short) {
            bar.removeView(row)
            title = null
            // 页签只占实际所需宽度，余下空白仍由工具栏接收点击。搜索框占满剩余空间。
            val width = if (controls is TabLayout) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            addView(controls, Toolbar.LayoutParams(width, ctx.streetDp(48)))
        } else {
            title = fullTitle
            row.addView(controls, 0, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            bar.addView(row, ViewGroup.LayoutParams.MATCH_PARENT, ctx.streetDp(48))
        }
        focus?.requestFocus()
    }
    // 分屏拖动不一定重建页面。复用原来的页签和输入框，保留选择、查询与焦点。
    arrange(ctx.shortStreetWindow(ctx.streetDp(ctx.resources.configuration.screenHeightDp)))
    page.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
        arrange(ctx.shortStreetWindow(bottom - top))
    }
}

internal fun TabLayout.Tab.styleStreetTab() {
    val pad = view.context.streetDp(9)
    view.setPaddingRelative(pad, 0, pad, 0)
    view.minimumWidth = view.context.streetDp(46)
    view.children.filterIsInstance<TextView>().forEach { it.maxLines = 1 }
}

/** 筛选标签位置在保存状态里的键。 */
internal const val STREET_FILTER_STATE = "streetFilter"

/** 筛选只作用于展示的行，数量来自未筛选的完整快照。 */
internal class StreetFilters(toolbar: Toolbar, art: Int, second: Int, third: Int, initial: Int, change: (Int) -> Unit) {
    private val tabs = TabLayout(toolbar.context)
    private val labels = listOf(R.string.street_all, second, third).map { toolbar.context.getString(it) }

    init {
        toolbar.streetHeader(art, tabs)
        labels.forEachIndexed { index, label ->
            tabs.addTab(tabs.newTab().apply { text = label; styleStreetTab() }, index == initial)
        }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = change(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    /** 按当前标签筛出要显示的行，同时刷新各标签上的数量。 */
    fun <T> shown(list: List<T>, filter: Int, first: (T) -> Boolean): List<T> {
        counts(list.size, list.count(first))
        return if (filter == 0) list else list.filter { first(it) == (filter == 1) }
    }

    fun counts(total: Int, first: Int) {
        listOf(total, first, total - first).forEachIndexed { i, n ->
            val label = "${labels[i]} $n"
            tabs.getTabAt(i)?.let { if (it.text != label) it.text = label }
        }
    }
}

/** 天空、街景与前景分层复用矢量路径；视图越窄，插画等比缩小并贴齐底边。 */
private class StreetScene @JvmOverloads constructor(context: Context, art: Int = R.drawable.street_town) : View(context) {
    private val layers = buildList {
        fun layer(id: Int, x: Float = 0f, y: Float = 0f, scale: Float = 1f) {
            val drawable = requireNotNull(AppCompatResources.getDrawable(context, id)).mutate()
            val left = (x * 4).roundToInt()
            val top = (y * 4).roundToInt()
            drawable.setBounds(left, top, left + (672 * scale).roundToInt(), top + (220 * scale).roundToInt())
            add(drawable)
        }
        val palette = context.streetPalette
        val wide = art == R.drawable.street_town || art == R.drawable.street_train
        when (palette) {
            Theme.STREET_INK -> {
                layer(R.drawable.street_lantern_sky)
                layer(R.drawable.street_lantern_moon, when (art) {
                    R.drawable.street_train -> 5f
                    R.drawable.street_coast -> -27f
                    R.drawable.street_wind -> -26f
                    else -> 0f
                })
            }
            Theme.STREET_MOON -> {
                layer(R.drawable.street_moon_hills)
                layer(R.drawable.street_moon_air, when (art) {
                    R.drawable.street_train -> 5f
                    R.drawable.street_coast -> -28f
                    R.drawable.street_wind -> -23f
                    else -> 0f
                })
            }
            Theme.STREET_AMBER -> Unit
            else -> {
                val sky = when (palette) {
                    Theme.STREET_SAKURA -> R.drawable.street_sakura_air
                    Theme.STREET_TEA -> R.drawable.street_tea_air
                    Theme.STREET_SUNSET -> R.drawable.street_sunset_air
                    else -> R.drawable.street_sea_air
                }
                if (wide) layer(sky) else layer(sky, 8f, 2f, .67f)
            }
        }
        layer(art)
        when (palette) {
            Theme.STREET_SAKURA -> layer(R.drawable.street_sakura_petals)
            Theme.STREET_TEA -> layer(R.drawable.street_leaves)
            Theme.STREET_SUNSET -> layer(R.drawable.street_maples)
            Theme.STREET_INK -> when (art) {
                R.drawable.street_coast -> layer(R.drawable.street_lantern_sea)
                R.drawable.street_wind -> layer(R.drawable.street_lantern_fields)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val scale = minOf(width / 672f, height / 220f)
        if (scale <= 0f) return
        canvas.withTranslation(width - scale * 672, height - scale * 220) {
            scale(scale, scale)
            layers.forEach { it.draw(this) }
        }
    }
}

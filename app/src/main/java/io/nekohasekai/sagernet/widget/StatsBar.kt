package io.nekohasekai.sagernet.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.RemoteException
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.google.android.material.behavior.HideBottomViewOnScrollBehavior
import com.google.android.material.card.MaterialCardView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.StatusColors.SLOW_THRESHOLD_MS
import io.nekohasekai.sagernet.ui.StatusColors.latencyColor
import io.nekohasekai.sagernet.utils.isStreet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 主界面的状态卡片：悬浮在 Dock 上方，显示上下行速率与连接状态，点按测试连通性。
 *
 * 晴日街角始终固定在导航栏上。旧版只有已连接时允许出现（[allowShow]），随滚动收放。
 * 收起时整张卡片移到屏幕底边之下（从 Dock 后面滑出），见 [Behavior]。
 */
class StatsBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : MaterialCardView(context, attrs), CoordinatorLayout.AttachedBehavior {
    // 子视图随 layout_main 一起膨胀，首次使用时才查（此时子视图早已就位）
    private val statusText by lazy(LazyThreadSafetyMode.NONE) { findViewById<TextView>(R.id.status) }
    private val txText by lazy(LazyThreadSafetyMode.NONE) { findViewById<TextView>(R.id.tx) }
    private val rxText by lazy(LazyThreadSafetyMode.NONE) { findViewById<TextView>(R.id.rx) }
    private val behavior = Behavior { allowShow }
    private val pinned = context.isStreet
    private val action by lazy { findViewById<TextView>(R.id.street_action) }
    private val profile by lazy { findViewById<TextView>(R.id.street_profile) }
    private val testIcon by lazy { findViewById<View>(R.id.street_test_icon) }
    private val wave by lazy { findViewById<StreetTestWave>(R.id.street_wave) }
    private val cat by lazy { findViewById<View>(R.id.street_cat) }
    private val dot by lazy { findViewById<View>(R.id.street_dot) }
    private var profileJob: Job? = null
    private val observedId = MutableStateFlow<Long?>(null)
    // 每次测速单独记录归属，后台在调用服务前写入，主线程刷新节点时读取。
    private var testProfile: AtomicReference<RunningProfile?>? = null
    // 快速复测会暂时保留上次结果。它的归属和当前请求的归属可能不同。
    private var resultProfile: RunningProfile? = null
    private var displayedProfile: RunningProfile? = null
    private enum class StreetLines {
        NORMAL, SEPARATE_PROFILE, NO_RATES, SINGLE, STACKED;

        val separateProfile get() = this == SEPARATE_PROFILE || this == NO_RATES || this == STACKED
        val compactStatus get() = this == SINGLE || this == STACKED
    }
    private var lines = StreetLines.NORMAL
    private var statusWidth = 0
    private var connectedWidth = 0
    private var headerScale = 1f
    private val inlineProfileParams by lazy { profile.layoutParams as LinearLayout.LayoutParams }
    private val labelSizes by lazy { listOf(profile, action, statusText).associateWith { it.textSize } }
    private val statusLabels by lazy {
        listOf(R.string.not_connected, R.string.street_connecting, R.string.street_connected, R.string.street_stopping)
            .map { context.getString(it) }
    }
    private val testLabels by lazy {
        listOf(
            context.getString(R.string.street_tap), context.getString(R.string.street_test_short),
            context.getString(R.string.street_testing), context.getString(R.string.street_latency, 8888),
        )
    }
    private val lineProbe by lazy {
        TextView(context).apply {
            maxLines = 1
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
    private var connected = false
    private var stopping = false

    /**
     * 卡片收放进度：0 = 收起，1 = 展开，滑动中取卡片的实际位置。Snackbar 用它跟随卡片；列表留白独立于动画进度。
     */
    val clearanceFraction get() = behavior.shownFraction(this)

    /**
     * 卡片顶边是否高过同一父布局里 [other] 的顶边。卡片从 Dock 后面进出屏幕，滑动中有一段整张都在 Dock 顶边以下。
     * 静止时按当前状态的终点算：不播动画时位移要到下一帧才落定。
     */
    fun risesAbove(other: View): Boolean = behavior.shownTop(this) < other.top

    /**
     * 卡片滑动的每一帧和到位时的回调；只有 settled 为真时宿主才更新列表目标留白。
     * 动画被反向打断不算到位，避免在两段动画之间释放留白。
     */
    var onClearanceChanged: ((settled: Boolean) -> Unit)? = null

    /** 只有已连接时为真，由 [changeState] 维护；为假时卡片保持收起 */
    var allowShow = false
        private set

    /** 卡片当前是否展开（已连接且没有被滚动收起） */
    val isExpanded get() = pinned || (allowShow && behavior.isScrolledUp)

    init {
        // 初始收起：此时还没布局，位移由 Behavior.onLayoutChild 补上
        if (!pinned) behavior.slideDown(this, false)
    }

    // 同一字号的日文、阿拉伯文和拉丁文字可能使用不同的回退字体。用单行控件测量实际行高，
    // 既保留字形上下留白，也避免在正在显示的控件上轮换文字。
    private fun TextView.heightFor(labels: List<String>): Int = with(lineProbe) {
        paint.set(this@heightFor.paint)
        includeFontPadding = this@heightFor.includeFontPadding
        labels.maxOf { label ->
            text = label
            measure(0, 0)
            measuredHeight
        }
    }

    private fun reserveLabelHeights(mode: StreetLines) {
        val statusHeight = statusText.heightFor(statusLabels)
        val testHeight = action.heightFor(testLabels)
        statusText.minHeight = statusHeight
        action.minHeight = testHeight
        // 紧凑布局的状态和测速提示共用首行，隐藏其中一项也不改变节点名的位置。
        val base = context.streetDp(if (mode == StreetLines.NO_RATES) 28 else 22)
        (statusText.parent as View).minimumHeight =
            if (mode == StreetLines.NORMAL) base else maxOf(base, statusHeight, testHeight)
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        if (!pinned) return
        // 按当前语言和字号给状态、测速各留一列。切换连接状态或显示四位延迟时，其余文字不挪位。
        fun TextView.widthFor(labels: List<String>) = ceil(labels.maxOf { paint.measureText(it) }).toInt()
        statusWidth = statusText.widthFor(statusLabels)
        statusText.minWidth = statusWidth
        connectedWidth = ceil(statusText.paint.measureText(context.getString(R.string.street_connected))).toInt()
        action.minWidth = maxOf(context.streetDp(57), action.widthFor(testLabels))
        statusText.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        action.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        reserveLabelHeights(lines)
        // 保留系统字号作为上限。大字号时只放宽缩小的下限，让窄屏也能完整显示速率单位。
        val maxSize = txText.textSize
        val minSize = context.streetDp(9)
        if (TextViewCompat.getAutoSizeMinTextSize(txText) > minSize) {
            val step = (resources.displayMetrics.density / 2).roundToInt().coerceAtLeast(1)
            for (label in listOf(txText, rxText)) {
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    label, minSize, maxSize.roundToInt(), step, TypedValue.COMPLEX_UNIT_PX
                )
            }
        }
        // 预留最大字号的一行，避免重新测量时高度随上次字号波动。
        val rateHeight = txText.heightFor(listOf(
            context.formatSpeed(0), context.getString(R.string.street_rate_idle),
            context.getString(R.string.street_connect_hint), context.getString(R.string.street_cancel_hint),
        ))
        (txText.parent as View).minimumHeight = maxOf(context.streetDp(22), ceil(maxSize * 1.6f).toInt(), rateHeight)
    }

    // 宽度已经减去两侧系统栏和并排的导航。跨断点时复用控件，保留测速和连接状态。
    internal fun arrangeStreet(
        width: Int, columnWidth: Int, singleRow: Boolean, tightHeight: Boolean, beside: Boolean,
    ) {
        // 两列速率各留 68dp，列间距 4dp。各段尺寸独立取整的误差由尾部留白吸收。
        val spare = columnWidth - action.minWidth - testIcon.layoutParams.width - context.streetDp(2 * 68 + 4)
        // 底栏并排时，扣除电源、圆点和间距后，两列文字各自可能连省略号都放不下。
        // 改成上下两行，节点名和测速提示共用触摸区，电源保持独立。
        val next = when {
            singleRow && (width < context.streetDp(70) + 6 * labelSizes.getValue(profile) ||
                    columnWidth - context.streetDp(16) < action.minWidth * 2) -> StreetLines.STACKED
            singleRow -> StreetLines.SINGLE
            spare >= context.streetDp(4) && width >= context.streetDp(350) * resources.configuration.fontScale ->
                StreetLines.NORMAL
            tightHeight -> if (beside) StreetLines.SINGLE else StreetLines.NO_RATES
            else -> StreetLines.SEPARATE_PROFILE
        }
        val end = when {
            singleRow -> context.streetDp(2)
            next == StreetLines.NORMAL -> minOf(context.streetDp(10), spare)
            else -> context.streetDp(10)
        }
        val room = columnWidth - end
        // 同样是单行，底栏并排时文字列可能只剩 70dp。先收缩间距，保留节点名和测速文字。
        val margin = context.streetDp(if (singleRow) 2 else 7)
        // 大字号下节点名已独占一行。给圆点和间距留 22dp，按状态和测速的总宽度调整字号。
        val noRates = next == StreetLines.NO_RATES
        val scale = if (next == StreetLines.SEPARATE_PROFILE || noRates) {
            // 双倍字号下，长提示即使缩到 65% 也可能被截断，允许继续缩到常规字号。
            val minScale = minOf(0.65f, 1f / resources.configuration.fontScale)
            ((room - context.streetDp(22)).toFloat() / (connectedWidth + action.minWidth)).coerceIn(minScale, 1f)
        } else 1f
        val row = statusText.parent as LinearLayout
        val column = row.parent as LinearLayout
        if (column.paddingEnd != end) column.updatePaddingRelative(end = end)
        if (next == lines && inlineProfileParams.marginStart == margin && scale == headerScale) return
        val speeds = txText.parent as LinearLayout
        dot.updateLayoutParams<LinearLayout.LayoutParams> {
            marginEnd = context.streetDp(if (singleRow) 2 else 8)
        }
        inlineProfileParams.marginStart = margin
        inlineProfileParams.marginEnd = if (next == StreetLines.NORMAL) 0 else margin
        val stacked = next == StreetLines.STACKED
        if (next != lines || headerScale != scale) {
            headerScale = scale
            for ((text, size) in labelSizes) {
                text.includeFontPadding = !stacked && !noRates
                val scaled = if (text == profile) size else size * scale
                val target = if (noRates) minOf(scaled, context.streetDp(18).toFloat()) else scaled
                text.setTextSize(TypedValue.COMPLEX_UNIT_PX, target)
                if (stacked && text.paint.fontSpacing > context.streetDp(24)) {
                    text.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * context.streetDp(24) / text.paint.fontSpacing)
                }
            }
            reserveLabelHeights(next)
        }
        if (next.separateProfile && !lines.separateProfile) {
            val profileRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            val params = LinearLayout.LayoutParams(inlineProfileParams)
            params.marginStart = 0
            params.marginEnd = 0
            row.removeView(profile)
            speeds.removeView(testIcon)
            profileRow.addView(profile, params)
            profileRow.addView(testIcon)
            column.addView(profileRow, 1)
        } else if (!next.separateProfile && lines.separateProfile) {
            val profileRow = profile.parent as LinearLayout
            profileRow.removeAllViews()
            column.removeView(profileRow)
            row.addView(profile, row.indexOfChild(statusText) + 1, inlineProfileParams)
            speeds.addView(testIcon)
        }
        // 常规宽度：第一行只放状态和节点名，测速跟在速率后。空间不足时复用原来的紧凑布局。
        val actionRow = if (next == StreetLines.NORMAL) speeds else row
        if (action.parent !== actionRow) {
            (action.parent as LinearLayout).removeView(action)
            actionRow.addView(action)
        }
        lines = next
        statusText.minWidth = if (next == StreetLines.NORMAL) statusWidth else 0
        fun textParams(fill: Boolean) = if (fill) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        } else LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        action.layoutParams = textParams(next != StreetLines.NORMAL)
        action.gravity = Gravity.CENTER_VERTICAL or if (stacked) Gravity.START else Gravity.END
        statusText.layoutParams = textParams(next.compactStatus)
        speeds.isVisible = !next.compactStatus && !noRates
        if (resultProfile == null && testJob?.isActive != true) showTestHint()
        refreshCat()
        updateStreetStatus()
    }

    private fun updateStreetStatus() {
        // 极矮分屏保留节点名和连接操作，在线状态由圆点及其无障碍名称表示。
        statusText.isVisible = !connected || !lines.compactStatus
        dot.contentDescription = if (statusText.isVisible) null else statusText.text
        testIcon.isVisible = !lines.compactStatus && (connected || stopping || lines.separateProfile)
        action.visibility = when {
            connected -> VISIBLE
            stopping && lines == StreetLines.NORMAL -> INVISIBLE
            else -> GONE
        }
    }

    override fun onDetachedFromWindow() {
        // 离开窗口时停止动画并落在当前状态的终点，重新挂回时不能保留半途的位置。
        if (!pinned) behavior.stopAnimation(this)
        onClearanceChanged?.invoke(true)
        super.onDetachedFromWindow()
    }

    override fun getBehavior(): Behavior = behavior

    class Behavior(val getAllowShow: () -> Boolean) : HideBottomViewOnScrollBehavior<StatsBar>() {

        private var sliding = false

        private val StatsBar.host get() = context.unwrapTo<MainContentHostOwner>().contentHost

        private fun hiddenY(child: StatsBar): Float =
            (child.measuredHeight + (child.layoutParams as MarginLayoutParams).bottomMargin).toFloat()

        /** 卡片露出的比例：静止时由状态决定，滑动中按实际位移算 */
        internal fun shownFraction(child: StatsBar): Float {
            if (!sliding) return if (isScrolledUp) 1f else 0f
            val hidden = hiddenY(child)
            return if (hidden > 0f) (1f - child.translationY / hidden).coerceIn(0f, 1f) else 0f
        }

        internal fun shownTop(child: StatsBar): Float = child.top + hiddenY(child) * (1f - shownFraction(child))

        // 进度和到位都取自父类驱动卡片的同一个动画；被反向打断时结束动作不会执行，不算到位。
        private fun followAnimation(child: StatsBar, animate: Boolean) {
            sliding = animate && child.context.animatorsEnabled()
            if (!sliding) {
                child.onClearanceChanged?.invoke(true)
                return
            }
            child.animate()
                .setUpdateListener { if (sliding) child.onClearanceChanged?.invoke(false) }
                .withEndAction {
                    sliding = false
                    // 动画期间高度或插入区可能变化，收起完成后才校准到新的底边。
                    if (isScrolledDown) child.translationY = hiddenY(child)
                    child.onClearanceChanged?.invoke(true)
                }
        }

        internal fun stopAnimation(child: StatsBar) {
            child.animate().cancel()
            sliding = false
            child.translationY = if (isScrolledDown) hiddenY(child) else 0f
        }

        override fun onLayoutChild(
            parent: CoordinatorLayout, child: StatsBar, layoutDirection: Int,
        ): Boolean {
            val handled = super.onLayoutChild(parent, child, layoutDirection)
            // 初次布局和收起后的尺寸变化需要校准位置；动画中不能把当前位置改成终点。
            if (isScrolledDown && !sliding) {
                child.translationY = hiddenY(child)
            }
            return handled
        }

        override fun onStartNestedScroll(
            coordinatorLayout: CoordinatorLayout, child: StatsBar, directTargetChild: View,
            target: View, nestedScrollAxes: Int, type: Int,
        ): Boolean {
            val accepted = super.onStartNestedScroll(coordinatorLayout, child, directTargetChild, target, nestedScrollAxes, type)
            if (accepted) child.host.scrollStarted(target, type)
            return accepted
        }

        override fun onStopNestedScroll(coordinatorLayout: CoordinatorLayout, child: StatsBar, target: View, type: Int) {
            super.onStopNestedScroll(coordinatorLayout, child, target, type)
            child.host.scrollStopped(target, type)
        }

        override fun onNestedScroll(
            coordinatorLayout: CoordinatorLayout, child: StatsBar, target: View,
            dxConsumed: Int, dyConsumed: Int, dxUnconsumed: Int, dyUnconsumed: Int,
            type: Int, consumed: IntArray,
        ) {
            // 列表到头后的继续滚动（未消费部分）也算：短列表上同样能收起 / 拉出
            super.onNestedScroll(
                coordinatorLayout,
                child,
                target,
                dxConsumed,
                dyConsumed + dyUnconsumed,
                dxUnconsumed,
                0,
                type,
                consumed
            )
        }

        override fun slideUp(child: StatsBar, animate: Boolean) {
            if (!getAllowShow() || isScrolledUp) return
            super.slideUp(child, animate)
            followAnimation(child, animate)
        }

        override fun slideDown(child: StatsBar, animate: Boolean) {
            if (isScrolledDown) return
            super.slideDown(child, animate)
            // 触摸探索模式可能拒绝收起，只有实际切换了状态才跟踪动画。
            if (isScrolledDown) followAnimation(child, animate)
        }
    }

    private fun performShow(animate: Boolean) = behavior.slideUp(this, animate)

    private fun performHide(animate: Boolean) {
        // 触摸浏览（TalkBack）开启时父类的 slideDown 直接返回，让滚动收不起卡片；断开连接时卡片
        // 必须收起（否则一直显示「未连接」并盖住列表底部），这里临时关掉这条豁免。之后重新连接
        // 照常经 slideUp 展开，滚动收起在触摸浏览下仍不生效
        behavior.disableOnTouchExploration(false)
        behavior.slideDown(this, animate)
        behavior.disableOnTouchExploration(true)
    }

    private fun setStatus(text: CharSequence) {
        statusText.text = text
        TooltipCompat.setTooltipText(this, text)
    }

    private data class RunningProfile(val id: Long, val name: String?) {
        // 服务暂时无法返回名称时仍按运行 ID 判断。连接状态改变由 renderPinned 作废整次测速。
        fun matches(other: RunningProfile) =
            id == other.id && (name == null || other.name == null || name == other.name)
    }

    // 运行中的配置可与同 ID 的数据库行不同。Binder 和设置读取都在后台线程完成。
    private fun MainActivity.runningProfile(serviceName: String? = null): RunningProfile {
        val id = DataStore.currentProfile.takeIf { it > 0 } ?: DataStore.selectedProxy
        val name = serviceName ?: try {
            connection.service?.profileName?.takeIf { it.isNotBlank() }
        } catch (_: RemoteException) {
            null
        }
        return RunningProfile(id, name)
    }

    // 由主界面在可见期间收集。切换节点取消旧查询，连接成功后只显示服务的运行名称。
    internal suspend fun observeSelectedProfile() {
        observedId.collectLatest { id ->
            if (id == null) return@collectLatest
            val names = onIoDispatcher { ProfileRepository.observeProfileName(id) }
            names.collect { name ->
                if (observedId.value == id) showProfile(name)
            }
        }
    }

    fun refreshProfile(serviceName: String? = null) {
        if (!pinned) return
        profileJob?.cancel()
        val activity = context.unwrapTo<MainActivity>()
        if (!connected) {
            profileJob = activity.lifecycleScope.launch {
                observedId.value = onIoDispatcher { DataStore.selectedProxy }
            }
            return
        }
        observedId.value = null
        val test = testProfile?.takeIf { it.get() != null }
        val previous = displayedProfile
        if (serviceName != null) showProfile(serviceName)
        profileJob = activity.lifecycleScope.launch {
            val current = onIoDispatcher {
                val running = activity.runningProfile(serviceName)
                val name = running.name ?: previous?.takeIf { it.id == running.id }?.name ?: try {
                    ProfileRepository.getProfile(running.id)?.displayName()
                } catch (_: IOException) {
                    null
                }
                running.copy(name = name)
            }
            // 测速可能在查询期间才确定归属。若与查到的节点冲突，重新读取运行节点，
            // 避免旧查询清掉新测速，也不能把切换前刚测完的结果挂到新名字上。
            val latest = testProfile
            val tested = latest?.get()
            if (tested != null && !tested.matches(current)) {
                if (latest !== test) {
                    refreshProfile()
                    return@launch
                }
                resetTest()
            } else if (resultProfile?.matches(current) == false) {
                // 新节点已开始测速，名称先于波纹更新。只撤下旧结果，保留新请求。
                showTesting(showWave = false)
            }
            displayedProfile = current
            showProfile(current.name)
        }
    }

    private fun View.canFade() =
        isLaidOut && isShown && windowVisibility == VISIBLE && context.animatorsEnabled()

    private fun View.fadeIn(animate: Boolean, from: Float = 0.15f) {
        animate().cancel()
        if (!animate || !canFade()) {
            alpha = 1f
            return
        }
        alpha = from
        animate().alpha(1f)
            .setDuration(context.motionDuration(com.google.android.material.R.attr.motionDurationShort4, 200))
            .setInterpolator(context.motionEasingStandard()).start()
    }

    private fun showProfile(name: String?) {
        val title = name.orEmpty()
        if (profile.text.toString() == title) return
        val replacing = profile.text.isNotEmpty()
        profile.text = title
        profile.fadeIn(replacing)
    }

    // 复测时波纹与小猫原位交叉淡入淡出。取消、切换节点或断开连接时立即清除，不保留旧结果。
    private fun View.showIcon(show: Boolean, fade: Boolean) {
        animate().cancel()
        when {
            show -> {
                val from = if (isVisible) alpha else 0f
                visibility = VISIBLE
                fadeIn(fade && from < 1f, from)
            }
            fade && canFade() -> animate().alpha(0f)
                .setDuration(context.motionDuration(com.google.android.material.R.attr.motionDurationShort2, 100))
                .withEndAction { visibility = INVISIBLE }.start()
            else -> visibility = INVISIBLE
        }
    }

    fun refreshCat() {
        val passed = resultProfile != null
        if (pinned) cat.showIcon(passed && DataStore.streetCat, fade = passed)
    }

    private fun showTesting(showWave: Boolean) {
        resultProfile = null
        cat.showIcon(false, fade = showWave)
        if (action.text != context.getText(R.string.street_testing)) {
            action.setText(R.string.street_testing)
            action.setTextColor(wave.ink)
            action.fadeIn(true)
        }
        if (showWave) wave.showIcon(true, fade = true)
    }

    // 藤月紫的卡片比节点列表深，列表用色对比度不足时只在卡片上改用浅色。
    private fun panelLatencyColor(elapsed: Int): Int {
        val color = context.latencyColor(elapsed)
        val background = cardBackgroundColor.defaultColor
        if (ColorUtils.calculateContrast(color, background) >= 4.5) return color
        val fallback = context.getColorAttr(
            if (elapsed > SLOW_THRESHOLD_MS) R.attr.fabColorBackground else R.attr.streetPanelDetail
        )
        return if (ColorUtils.calculateContrast(fallback, background) >= 4.5) fallback
            else context.getColorAttr(R.attr.streetOnPanel)
    }

    private fun showTestHint() {
        action.fadeIn(false)
        action.setTextColor(context.getColorAttr(R.attr.streetPanelDetail))
        action.setText(if (lines == StreetLines.STACKED) R.string.street_test_short else R.string.street_tap)
    }

    private fun resetTest() {
        testJob?.cancel()
        testProfile = null
        resultProfile = null
        wave.showIcon(false, fade = false)
        refreshCat()
        showTestHint()
    }

    private fun disconnectedStatus(state: BaseService.State) = when (state) {
        BaseService.State.Connecting -> R.string.connecting
        BaseService.State.Stopping -> R.string.stopping
        else -> R.string.not_connected
    }

    private fun renderPinned(state: BaseService.State, profileName: String?, animate: Boolean) {
        connected = state.connected
        displayedProfile = null
        resetTest()
        isClickable = connected
        isFocusable = connected
        val connecting = state == BaseService.State.Connecting
        stopping = state == BaseService.State.Stopping
        val label = context.getText(when {
            connected -> R.string.street_connected
            connecting -> R.string.street_connecting
            stopping -> R.string.street_stopping
            else -> R.string.not_connected
        })
        val changed = statusText.text != label
        setStatus(label)
        rxText.isVisible = connected || stopping
        updateStreetStatus()
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(when {
                connected -> context.getColorAttr(R.attr.streetOnline)
                connecting || stopping -> wave.ink
                else -> context.getColorAttr(R.attr.streetPanelDetail)
            })
        }
        txText.setCompoundDrawablesRelativeWithIntrinsicBounds(if (connected || stopping) R.drawable.street_up else 0, 0, 0, 0)
        when {
            connected -> updateSpeed(0, 0)
            stopping -> {
                txText.setText(R.string.street_rate_idle)
                rxText.setText(R.string.street_rate_idle)
            }
            connecting -> txText.setText(R.string.street_cancel_hint)
            else -> txText.setText(R.string.street_connect_hint)
        }
        if (changed) {
            statusText.fadeIn(animate)
            dot.fadeIn(animate)
            txText.fadeIn(animate)
            rxText.fadeIn(animate)
            if (connected) action.fadeIn(animate)
        }
        refreshProfile(profileName?.takeIf { connected && it.isNotBlank() })
    }

    /** [animate] 为假时（启动、重建后首次拿到服务状态）直接到位，不播滑动动画 */
    fun changeState(state: BaseService.State, animate: Boolean, profileName: String? = null) {
        if (pinned) return renderPinned(state, profileName, animate)
        val activity = context.unwrapTo<MainActivity>()
        fun postWhenStarted(what: () -> Unit) = activity.lifecycleScope.launch(Dispatchers.Main) {
            delay(100L)
            activity.lifecycle.withStarted { what() }
        }
        allowShow = state.connected
        if (allowShow) {
            postWhenStarted {
                if (allowShow) performShow(animate)
                setStatus(app.getText(R.string.vpn_connected))
            }
        } else {
            postWhenStarted {
                performHide(animate)
            }
            updateSpeed(0, 0)
            setStatus(context.getText(disconnectedStatus(state)))
        }
    }

    @SuppressLint("SetTextI18n")
    fun updateSpeed(txRate: Long, rxRate: Long) {
        if (pinned) {
            if (connected) {
                txText.text = context.formatSpeed(txRate)
                rxText.text = context.formatSpeed(rxRate)
            }
            return
        }
        txText.text = "▲  ${context.formatSpeed(txRate)}"
        rxText.text = "▼  ${context.formatSpeed(rxRate)}"
    }

    // 连通性测试只在状态卡片上显示结果（成功 / 失败文案与失败提示），是页面内的读取加显示：
    // 跟 Activity 的作用域走，页面销毁即取消，销毁后不再碰视图。测试本身是一次只读探测，没有需要做完的写入
    private var testJob: Job? = null

    fun testConnection() {
        val activity = context.unwrapTo<MainActivity>()
        if (pinned) {
            if (!connected || testJob?.isActive == true) return
            action.animate().cancel()
            action.alpha = 0.55f
        } else {
            isEnabled = false
            setStatus(app.getText(R.string.connection_test_testing))
        }
        testJob?.cancel()
        val test = if (pinned) AtomicReference<RunningProfile?>() else null
        testProfile = test
        testJob = activity.lifecycleScope.launch {
            // 只延后显示等待提示，不推迟探测。快速复测直接更新数字，原有小猫不闪烁。
            val waiting = if (pinned) launch {
                delay(150L)
                showTesting(showWave = true)
            } else null
            try {
                val elapsed = withContext(Dispatchers.Default) {
                    if (test == null) return@withContext activity.urlTest()
                    val running = activity.runningProfile()
                    test.set(running)
                    val result = runCatching { activity.urlTest() }
                    ensureActive()
                    // 选择器通知和名称查询都可能晚于测速返回，成功、失败都先核对运行节点。
                    if (running.matches(activity.runningProfile())) result.getOrThrow() else null
                }
                if (elapsed == null) {
                    resetTest()
                    refreshProfile()
                    return@launch
                }
                if (test != null) {
                    wave.showIcon(false, fade = true)
                    action.text = context.getString(R.string.street_latency, elapsed)
                    action.setTextColor(panelLatencyColor(elapsed))
                    action.fadeIn(true)
                    resultProfile = test.get()
                    refreshCat()
                    return@launch
                }
                isEnabled = true
                setStatus(
                    app.getString(
                        if (DataStore.connectionTestURL.startsWith("https://")) {
                            R.string.connection_test_available
                        } else {
                            R.string.connection_test_available_http
                        }, elapsed
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                Logs.w(e.toString())
                isEnabled = true
                // 失败要落回失败文案：重置成「测试中」会让状态栏永久停在错误状态
                val message = app.getString(R.string.connection_test_error, e.readableMessage)
                if (pinned) resetTest() else setStatus(message)
                activity.snackbar(message).show()
            } finally {
                waiting?.cancel()
            }
        }
    }

}

package io.nekohasekai.sagernet.widget

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.card.MaterialCardView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.utils.isStreet

internal fun View.streetList() {
    val pad = context.streetDp(8)
    updatePadding(left = pad, right = pad)
}

internal fun View.streetCard(selected: Boolean) {
    val card = this as MaterialCardView
    card.isSelected = selected
    card.radius = context.streetDp(10).toFloat()
    card.strokeWidth = context.streetDp(1)
    card.strokeColor = if (selected) context.getColorAttr(R.attr.streetSelectionOutline)
    else ColorUtils.setAlphaComponent(context.getColorAttr(com.google.android.material.R.attr.colorOnSurface), 32)
    card.clipToOutline = true
}

internal fun TextView.streetCheck(selected: Boolean) {
    if (!selected) {
        setCompoundDrawablesRelative(null, null, null, null)
        return
    }
    val dot = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(context.getColorAttr(R.attr.streetAccent))
    }
    val tick = requireNotNull(AppCompatResources.getDrawable(context, R.drawable.street_check)).mutate()
    tick.setTint(context.getColorAttr(R.attr.streetOnAccent))
    val mark = LayerDrawable(arrayOf(dot, tick)).apply {
        val gap = context.streetDp(3)
        setLayerInset(1, gap, gap, gap, gap)
        setBounds(0, 0, context.streetDp(17), context.streetDp(17))
    }
    compoundDrawablePadding = context.streetDp(6)
    setCompoundDrawablesRelative(null, null, mark, null)
}

internal fun ImageView.streetAction(icon: Int) {
    setImageResource(icon)
    imageTintList = ColorStateList.valueOf(context.getColorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant))
    val size = context.streetDp(46)
    val padding = context.streetDp(14)
    layoutParams = layoutParams.apply { width = size; height = size }
    setPadding(padding, padding, padding, padding)
}

internal fun View.streetEmpty() {
    if (!context.isStreet || !DataStore.streetCat) return
    val group = this as ViewGroup
    val image = ImageView(context).apply {
        setImageResource(R.drawable.street_sleep)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    group.addView(image, 0, LinearLayout.LayoutParams(
        context.streetDp(82), context.streetDp(54)
    ).apply { gravity = Gravity.CENTER_HORIZONTAL })
}

/** 分组和设置的筛选无结果时保留顶部控件，让用户可以直接重选。 */
internal fun View.showStreetResults(hasResults: Boolean) {
    val container = parent as LinearLayout
    val placeholder = container.findViewById<View>(R.id.street_no_results)
    isVisible = hasResults
    if (placeholder != null) {
        placeholder.isVisible = !hasResults
    } else if (!hasResults) {
        val empty = LinearLayout(context).apply {
            id = R.id.street_no_results
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, context.streetDp(100))
            streetEmpty()
            addView(TextView(context).apply {
                setText(R.string.street_no_results)
                setTextColor(context.getColorAttr(com.google.android.material.R.attr.colorOnSurfaceVariant))
            })
        }
        container.addView(empty, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}

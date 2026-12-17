package io.nekohasekai.sagernet.ui

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceViewHolder
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.utils.Theme
import io.nekohasekai.sagernet.utils.streetPalette
import io.nekohasekai.sagernet.widget.streetDp
import io.nekohasekai.sagernet.widget.streetHeader

internal fun ToolbarFragment.showStreetAppearance() {
    val modes = listOf(0, 2, 1, 3)
    val names = arrayOf(
        getString(R.string.follow_system),
        getString(R.string.street_light) + " · " + getString(Theme.nameRes(Theme.daylightTheme(DataStore.streetTheme))),
        getString(R.string.street_dark) + " · " + getString(R.string.street_ink),
        getString(R.string.auto)
    )
    MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.night_mode)
        .setSingleChoiceItems(names, modes.indexOf(DataStore.nightTheme)) { dialog, index ->
            dialog.dismiss()
            DataStore.nightTheme = modes[index]
            Theme.currentNightMode = modes[index]
            Theme.applyNightTheme()
        }.setNegativeButton(android.R.string.cancel, null).show()
}

internal fun SettingsFragment.streetSearch(filter: (String) -> Unit) {
    val ctx = requireContext()
    toolbar.menu.add(R.string.night_mode).apply {
        val moon = requireNotNull(AppCompatResources.getDrawable(ctx, R.drawable.street_moon_small)).mutate()
        moon.setTint(ctx.getColorAttr(com.google.android.material.R.attr.colorOnPrimaryContainer))
        icon = moon
        setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        setOnMenuItemClickListener { showStreetAppearance(); true }
    }
    val field = AppCompatEditText(ctx).apply {
        id = R.id.street_search_input
        hint = ctx.getString(R.string.street_search)
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        textSize = 14f
        val ink = ctx.getColorAttr(com.google.android.material.R.attr.colorOnPrimaryContainer)
        setTextColor(ink)
        setHintTextColor(ColorUtils.setAlphaComponent(ink, 210))
        val lens = requireNotNull(AppCompatResources.getDrawable(ctx, R.drawable.street_search)).mutate()
        lens.setTint(ink)
        lens.setBounds(0, 0, ctx.streetDp(18), ctx.streetDp(18))
        setCompoundDrawablesRelative(lens, null, null, null)
        compoundDrawablePadding = ctx.streetDp(8)
        background = GradientDrawable().apply {
            cornerRadius = ctx.streetDp(10).toFloat()
            setColor(ColorUtils.setAlphaComponent(ink, 24))
        }
        val pad = ctx.streetDp(12)
        setPaddingRelative(pad, 0, pad, 0)
        doAfterTextChanged { filter(it.toString()) }
        setOnFocusChangeListener { _, _ -> requestLayout() }
    }
    val row = LinearLayout(ctx).apply {
        val pad = ctx.streetDp(6)
        setPaddingRelative(ctx.streetDp(16), pad, pad, pad)
        addView(field, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
    toolbar.streetHeader(R.drawable.street_wind, row)
}

internal val streetSettingsIcons = mapOf(
    SettingsPreferenceFragment.KEY_SERVICE to R.drawable.street_service,
    SettingsPreferenceFragment.KEY_INTERFACE to R.drawable.street_swatch,
    SettingsPreferenceFragment.KEY_NOTIFICATION to R.drawable.street_bell,
    SettingsPreferenceFragment.KEY_ROUTE to R.drawable.street_route,
    SettingsPreferenceFragment.KEY_DNS to R.drawable.street_dns,
    SettingsPreferenceFragment.KEY_INBOUND to R.drawable.street_inbound,
    SettingsPreferenceFragment.KEY_ADVANCED to R.drawable.street_tune,
    SettingsPreferenceFragment.KEY_NAV_LOGS to R.drawable.street_logs,
    SettingsPreferenceFragment.KEY_NAV_TOOLS to R.drawable.street_tool,
    SettingsPreferenceFragment.KEY_NAV_ABOUT to R.drawable.street_info,
)

internal fun Preference.matchesStreetSearch(query: String): Boolean {
    if (query.isBlank() || title?.contains(query, true) == true) return true
    // 一级分类可能被上一次搜索临时隐藏，只检查分类下各项的可见性。
    return this is PreferenceGroup && (0 until preferenceCount).any {
        val child = getPreference(it)
        child.isVisible && child.matchesStreetSearch(query)
    }
}

internal fun streetUtility(key: String?) = key == SettingsPreferenceFragment.KEY_NAV_LOGS ||
    key == SettingsPreferenceFragment.KEY_NAV_TOOLS || key == SettingsPreferenceFragment.KEY_NAV_ABOUT

private fun section(key: String?) = when (key) {
    null -> -1
    SettingsPreferenceFragment.KEY_SERVICE, SettingsPreferenceFragment.KEY_INTERFACE,
    SettingsPreferenceFragment.KEY_NOTIFICATION -> 0
    else -> if (streetUtility(key)) 2 else 1
}

internal fun PreferenceViewHolder.styleStreetSetting(key: String, previous: String?, next: String?) {
    val ctx = itemView.context
    val utility = streetUtility(key)
    val first = section(key) != section(previous)
    val last = section(key) != section(next)
    val gap = ctx.streetDp(10)
    itemView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
        setMargins(0, if (first || utility) gap else 0, 0, 0)
    }
    val round = gap.toFloat()
    val l = if (first) round else 0f
    val r = if (last) round else 0f
    val rtl = itemView.layoutDirection == View.LAYOUT_DIRECTION_RTL
    val corners = when {
        !utility -> floatArrayOf(l,l,l,l,r,r,r,r)
        rtl -> floatArrayOf(r,r,l,l,l,l,r,r)
        else -> floatArrayOf(l,l,r,r,r,r,l,l)
    }
    val surface = GradientDrawable().apply {
        setColor(ctx.getColor(R.color.profile_card_background))
        cornerRadii = corners
    }
    val ripple = MaterialColors.getColor(itemView, android.R.attr.colorControlHighlight)
    itemView.background = RippleDrawable(ColorStateList.valueOf(ripple), surface, null)
    findViewById(R.id.street_chevron)?.isVisible = !utility
    (findViewById(R.id.street_palette_name) as TextView).apply {
        isVisible = key == SettingsPreferenceFragment.KEY_INTERFACE
        if (isVisible) setText(if (ctx.streetPalette == Theme.STREET_INK) R.string.street_ink else Theme.nameRes(ctx.streetPalette))
    }
    (findViewById(android.R.id.title) as TextView).apply {
        textSize = if (utility) 13f else 16f
        updateLayoutParams<LinearLayout.LayoutParams> { marginStart = ctx.streetDp(if (utility) 6 else 12) }
    }
}

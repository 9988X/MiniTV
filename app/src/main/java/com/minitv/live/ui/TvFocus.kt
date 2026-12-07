package com.minitv.live.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.StateSet
import android.view.View
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import com.minitv.live.R

internal val tvFocusedState = intArrayOf(android.R.attr.state_focused)
internal val tvSelectedState = intArrayOf(android.R.attr.state_selected)

internal fun View.enableTvFocus(@ColorInt accent: Int) {
    isFocusableInTouchMode = true
    setTvFocusBackground(accent)
}

internal fun View.setTvFocusBackground(@ColorInt accent: Int, state: IntArray = tvFocusedState) {
    val fill = ContextCompat.getDrawable(context, R.drawable.bg_tv_focus)?.mutate() ?: return
    fill.setTint(accent)
    val idle = background ?: ColorDrawable(Color.TRANSPARENT)
    val start = paddingStart
    val top = paddingTop
    val end = paddingEnd
    val bottom = paddingBottom
    background = null
    background = StateListDrawable().apply {
        addState(state, fill)
        addState(StateSet.WILD_CARD, idle)
    }
    setPaddingRelative(start, top, end, bottom)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) defaultFocusHighlightEnabled = false
}

internal fun View.tvFocusColors(
    @ColorInt idle: Int,
    @ColorInt focused: Int = ContextCompat.getColor(context, R.color.portrait_page),
    @ColorInt selected: Int? = null,
    state: IntArray = tvFocusedState
): ColorStateList = if (selected == null) {
    ColorStateList(arrayOf(state, StateSet.WILD_CARD), intArrayOf(focused, idle))
} else {
    ColorStateList(arrayOf(state, tvSelectedState, StateSet.WILD_CARD), intArrayOf(focused, selected, idle))
}

internal fun TextView.enableTvPrimaryFocus(@ColorInt accent: Int) {
    isFocusableInTouchMode = true
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) defaultFocusHighlightEnabled = false
    backgroundTintList = tvFocusColors(ContextCompat.getColor(context, R.color.portrait_rail_active), focused = accent)
    setTextColor(tvFocusColors(accent))
}

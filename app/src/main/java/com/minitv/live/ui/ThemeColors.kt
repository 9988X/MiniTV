package com.minitv.live.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.StateSet
import androidx.core.content.ContextCompat
import com.minitv.live.R
import com.minitv.live.data.ThemeColor

internal fun ThemeColor.accent(context: Context, portrait: Boolean): Int = when {
    this != ThemeColor.DEFAULT -> Color.parseColor(hex)
    portrait -> ContextCompat.getColor(context, R.color.portrait_blue)
    else -> ContextCompat.getColor(context, R.color.landscape_accent)
}

internal fun landscapeItemColors(context: Context, accent: Int) = ColorStateList(
    arrayOf(
        tvFocusedState,
        intArrayOf(android.R.attr.state_pressed),
        tvSelectedState,
        intArrayOf(android.R.attr.state_activated),
        StateSet.WILD_CARD
    ),
    intArrayOf(accent, accent, accent, accent, ContextCompat.getColor(context, R.color.landscape_text))
)

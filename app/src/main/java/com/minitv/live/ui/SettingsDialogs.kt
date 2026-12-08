package com.minitv.live.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import com.minitv.live.App
import com.minitv.live.R
import com.minitv.live.util.UiForm
import kotlin.math.roundToInt

internal fun Activity.settingsDialog() = AlertDialog.Builder(
    this, if (UiForm.isTv(this)) R.style.TvDialogTheme else R.style.MobileDialogTheme
)

internal fun AlertDialog.Builder.showSettingsDialog(activity: Activity) = create().also {
    it.showSettingsDialog(activity)
}

internal fun AlertDialog.showSettingsDialog(activity: Activity) {
    val dialogWindow = window
    if (dialogWindow == null) {
        show()
        return
    }

    val host = activity.window.decorView
    fun fitWidth() {
        val metrics = activity.resources.displayMetrics
        val available = if (host.width > 0) host.width else metrics.widthPixels
        // 窗口底图包含两侧各 16dp 的透明留白，卡面最大宽度为 440dp。
        val width = minOf(available, (472 * metrics.density).roundToInt())
        dialogWindow.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
    }
    dialogWindow.setSoftInputMode(
        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
    )
    show()
    fitWidth()
    val isTv = UiForm.isTv(activity)
    val accent = (activity.application as App).repo.themeColor.accent(activity, portrait = true)
    for (which in listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) {
        val button = getButton(which) ?: continue
        when {
            !isTv -> {
                button.isFocusable = false
                if (which == DialogInterface.BUTTON_POSITIVE) button.backgroundTintList = ColorStateList.valueOf(accent)
            }
            which == DialogInterface.BUTTON_POSITIVE -> button.enableTvPrimaryFocus(accent)
            else -> {
                button.enableTvFocus(accent)
                button.setTextColor(button.tvFocusColors(button.currentTextColor))
            }
        }
    }
    if (isTv) {
        listView?.setSelector(android.R.color.transparent)
        findViewById<EditText>(R.id.etUrl)?.apply {
            setTvFocusBackground(accent)
            setTextColor(tvFocusColors(currentTextColor))
            setHintTextColor(tvFocusColors(currentHintTextColor))
            requestFocus()
        }
    } else {
        listView?.isFocusable = false
    }
    findViewById<TextView>(android.R.id.message)?.apply {
        textSize = 14f
        setTextColor(ContextCompat.getColor(activity, R.color.text_dim))
    }
    val resize = View.OnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
        if (r - l != oldR - oldL) fitWidth()
    }
    dialogWindow.decorView.doOnAttach { decor ->
        host.addOnLayoutChangeListener(resize)
        decor.doOnDetach { host.removeOnLayoutChangeListener(resize) }
    }
}

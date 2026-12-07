package com.minitv.live.ui

import android.content.Context
import android.text.Layout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.widget.TextView

class ChannelNameTextView(context: Context, attrs: AttributeSet?) : TextView(context, attrs) {
    private val preferredTextSize = textSize
    private val minimumTextSize = preferredTextSize * 10f / 13f
    private val measurementPaint = TextPaint()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var size = preferredTextSize
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec) - compoundPaddingLeft - compoundPaddingRight
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && availableWidth > 0) {
            measurementPaint.set(paint)
            measurementPaint.textSize = preferredTextSize
            val desiredWidth = Layout.getDesiredWidth(text, measurementPaint)
            if (desiredWidth > availableWidth) {
                // 降到可读字号后仍放不下时，交给 TextView 换行。
                size = (preferredTextSize * availableWidth / desiredWidth).coerceAtLeast(minimumTextSize)
            }
        }
        if (textSize != size) setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

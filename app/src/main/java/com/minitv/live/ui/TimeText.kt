package com.minitv.live.ui

import java.util.Calendar

/** `20:05`。节目单 / OSD / 抽屉里到处都是，单独放一份，别在每个类里各写一遍 */
internal fun hhmm(ms: Long): String {
    val c = Calendar.getInstance()
    c.timeInMillis = ms
    return "%02d:%02d".format(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
}

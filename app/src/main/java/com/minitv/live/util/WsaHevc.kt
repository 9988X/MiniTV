package com.minitv.live.util

import android.os.Build

internal object WsaHevc {
    val enabled: Boolean
        get() = Build.VERSION.SDK_INT >= 29 && Build.HARDWARE.startsWith("windows_")

    fun isDecoder(name: String): Boolean = enabled && name == "OMX.android.latte.hevc.decoder"
}

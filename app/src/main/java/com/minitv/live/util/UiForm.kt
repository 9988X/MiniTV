package com.minitv.live.util

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration

/**
 * 电视固定横屏，并启用遥控器焦点。手机和平板根据旋转切换布局。
 * 系统电视模式优先，兼容未上报模式的大屏无触摸盒子。
 */
enum class FormFactor { TV, TABLET, PHONE }

object UiForm {

    @Volatile
    private var cached: FormFactor? = null

    /** 每次进程内只判定一次；配置变化不会改变设备形态。 */
    fun of(context: Context): FormFactor {
        cached?.let { return it }
        val c = context.applicationContext
        val cfg = c.resources.configuration
        val uiModeType = cfg.uiMode and Configuration.UI_MODE_TYPE_MASK
        val uiModeManager = c.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val modeType = try {
            uiModeManager?.currentModeType ?: Configuration.UI_MODE_TYPE_NORMAL
        } catch (e: Throwable) {
            Configuration.UI_MODE_TYPE_NORMAL
        }

        val isTvMode = modeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            uiModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            modeType == Configuration.UI_MODE_TYPE_VR_HEADSET

        val hasTouch = try {
            c.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        } catch (e: Throwable) {
            false
        }
        val swDp = cfg.smallestScreenWidthDp

        val result = when {
            isTvMode -> FormFactor.TV
            !hasTouch && swDp >= 600 -> FormFactor.TV
            swDp >= 600 -> FormFactor.TABLET
            else -> FormFactor.PHONE
        }
        cached = result
        return result
    }

    fun isTv(context: Context): Boolean = of(context) == FormFactor.TV

    fun isMobile(context: Context): Boolean = of(context) != FormFactor.TV

    /** 仅在进程被系统整体回收重建时才会走到；一般无需手动调用。 */
    fun reset() {
        cached = null
    }
}

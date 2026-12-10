package com.minitv.live.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.DialogInterface
import android.content.Intent
import android.view.View
import androidx.core.content.FileProvider
import com.minitv.live.BuildConfig
import com.minitv.live.R
import com.minitv.live.data.GitHubUpdates
import com.minitv.live.util.UiForm
import java.io.File
import kotlin.concurrent.thread

internal class UpdateDialog(private val activity: Activity) {
    private var dialog: AlertDialog? = null
    private var updates: GitHubUpdates? = null

    fun show() {
        if (dialog?.isShowing == true) return
        val updater = GitHubUpdates()
        updates = updater
        val popup = activity.settingsDialog()
            .setTitle("版本更新")
            .setMessage("正在从 GitHub 检查版本…")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("下载并安装", null)
            .create()
        dialog = popup
        popup.setOnDismissListener { if (dialog === popup) close() }
        popup.showSettingsDialog(activity)
        val download = popup.getButton(DialogInterface.BUTTON_POSITIVE)
        download.visibility = View.GONE

        run(popup, "检查更新失败", updater::latest) { release ->
            val current = BuildConfig.VERSION_NAME
            val installed = GitHubUpdates.Version.parse(current)
            when {
                release == null -> popup.setMessage("GitHub Releases 暂无 Android 安装包。")
                installed != null && release.version <= installed -> popup.setMessage("当前已是最新版本（$current）。")
                else -> {
                    popup.setMessage("发现新版本 ${release.version}\n当前版本 $current")
                    download.visibility = View.VISIBLE
                    if (UiForm.isTv(activity)) download.requestFocus()
                    download.setOnClickListener {
                        download.visibility = View.GONE
                        popup.setMessage("正在下载并校验 ${release.version} 安装包…")
                        run(popup, "更新失败", { updater.download(activity.applicationContext, release) }) { apk ->
                            install(popup, apk)
                        }
                    }
                }
            }
        }
    }

    fun close() {
        val popup = dialog
        dialog = null
        updates?.cancel()
        updates = null
        popup?.dismiss()
    }

    private fun <T> run(popup: AlertDialog, error: String, work: () -> T, onSuccess: (T) -> Unit) {
        thread(name = "minitv-update", isDaemon = true) {
            val result = runCatching(work)
            activity.runOnUiThread {
                if (dialog !== popup || !popup.isShowing || activity.isFinishing || activity.isDestroyed) {
                    return@runOnUiThread
                }
                result.onSuccess(onSuccess).onFailure {
                    popup.setMessage("$error。${it.message ?: "请稍后重试。"}")
                }
            }
        }
    }

    private fun install(popup: AlertDialog, apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri(apk.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(intent)
            close()
        } catch (_: ActivityNotFoundException) {
            popup.setMessage("设备没有可用的系统安装器。可在 GitHub Releases 下载 APK 后手动安装。")
        } catch (_: SecurityException) {
            popup.setMessage("系统阻止了安装。请在系统设置中允许 MiniTV 安装未知应用后重试。")
        }
    }
}

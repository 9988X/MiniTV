package com.minitv.live.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.DialogInterface
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.TextView
import com.minitv.live.R
import com.minitv.live.data.Repo
import com.minitv.live.util.SourceDoctor
import com.minitv.live.util.UiForm

/** 添加 / 更换播放源。 */
class AddSourceDialog(
    private val activity: Activity,
    private val repo: Repo,
    private val onPickFile: () -> Unit,
    private val onImported: () -> Unit
) {

    private var dialog: AlertDialog? = null
    private var imported = false
    private var inspection: SourceDoctor.Inspection? = null
    private var inspectionGeneration = 0
    val isShowing: Boolean get() = dialog?.isShowing == true

    fun show() {
        val builder = activity.settingsDialog()
        val view = LayoutInflater.from(builder.context).inflate(R.layout.dialog_mobile_input, null)
        val et = view.findViewById<EditText>(R.id.etUrl).apply { hint = "https://example.com/list.m3u" }
        view.findViewById<TextView>(R.id.dialogInputDescription).apply {
            text = "粘贴播放列表或单频道 HLS 地址，也可选择 M3U、M3U8、TXT 文件。"
            visibility = View.VISIBLE
        }
        val d = builder.setTitle("添加直播源")
            .setView(view)
            .setNeutralButton("从文件导入", null)
            .setNegativeButton("取消", null)
            .setPositiveButton("导入", null)
            .create()
        track(d)
        d.showSettingsDialog(activity)
        val msg = view.findViewById<TextView>(R.id.tvMsg)
        d.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val url = et.text.toString().trim()
            if (url.isEmpty()) {
                showMessage(msg, "请先填写列表地址")
                return@setOnClickListener
            }
            doImport(d, "正在读取直播源…") { repo.import(url, force = true, cb = it) }
        }
        d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            try {
                onPickFile()
            } catch (_: ActivityNotFoundException) {
                val message = if (UiForm.isTv(activity)) {
                    "这台电视没有文件选择器。可扫描设置页的二维码，从手机导入文件。"
                } else {
                    "设备没有可用的文件选择器。"
                }
                showMessage(msg, message)
            }
        }
    }

    fun importFile(uri: Uri?) {
        val d = dialog ?: return
        if (uri?.scheme != ContentResolver.SCHEME_CONTENT) {
            showMessage(d.findViewById(R.id.tvMsg), "无法读取所选文件，请重新选择")
            return
        }
        doImport(d, "正在读取并解析文件…") { repo.importDocument(uri, it) }
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    private fun track(d: AlertDialog) {
        dialog = d
        d.setCanceledOnTouchOutside(true)
        d.setOnDismissListener {
            dialog = null
            inspectionGeneration++
            inspection?.cancel()
            inspection = null
            if (imported && !activity.isDestroyed && !activity.isFinishing) onImported()
        }
    }

    private fun showMessage(view: TextView, message: String) {
        view.text = message
        view.visibility = View.VISIBLE
    }

    private fun doImport(d: AlertDialog, progress: String, start: (Repo.ImportCallback) -> Unit) {
        val msgView = d.findViewById<TextView>(R.id.tvMsg)
        val importUrl = d.getButton(DialogInterface.BUTTON_POSITIVE)
        val importFile = d.getButton(DialogInterface.BUTTON_NEUTRAL)
        showMessage(msgView, progress)
        importUrl.isEnabled = false
        importFile.isEnabled = false

        start { ok, message, _ ->
            if (activity.isDestroyed || activity.isFinishing) return@start
            if (dialog == null) {
                if (ok) onImported()
                return@start
            }
            if (ok) imported = true
            if (!isShowing) return@start
            if (!ok) {
                importUrl.isEnabled = true
                importFile.isEnabled = true
                msgView.text = message
                return@start
            }
            verifySource(message, msgView)
        }
    }

    /**
     * 导入成功后立刻体检。
     *
     * 这一步是整个「播不了」体验的分水岭：列表导入成功只说明文件能下载、能解析，
     * 跟能不能出画面完全是两件事 —— 运营商内网地址、被抹掉的鉴权串，
     * 都是「导入 100% 成功、播放 0% 成功」。与其让用户对着黑屏猜，
     * 不如在这里把结论摊开。
     */
    private fun verifySource(message: String, msgView: TextView) {
        val list = repo.channels
        if (list.isEmpty()) {
            msgView.text = "$message\n列表里没有解析出可用频道。"
            return
        }
        msgView.text = "$message\n正在检查服务器连通性…"
        inspection?.cancel()
        val generation = ++inspectionGeneration
        val task = SourceDoctor.inspect(list) { report ->
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (generation != inspectionGeneration || dialog?.isShowing != true) return@runOnUiThread
                if (report.playableLikely) {
                    msgView.text = "$message\n${report.verdict}"
                    msgView.postDelayed({ dialog?.dismiss() }, 1400)
                } else {
                    msgView.text = "$message\n${report.verdict}"
                    if (UiForm.isMobile(activity)) dialog?.dismiss()
                    activity.settingsDialog()
                        .setTitle("这个源可能播不了")
                        .setMessage(report.text)
                        .setPositiveButton("知道了") { _, _ -> dialog?.dismiss() }
                        .showSettingsDialog(activity)
                }
            }
        }
        inspection = task
    }
}

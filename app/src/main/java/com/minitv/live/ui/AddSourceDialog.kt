package com.minitv.live.ui

import android.app.Activity
import android.app.Dialog
import android.content.DialogInterface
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
    private val onImported: () -> Unit
) {

    private var dialog: Dialog? = null
    private var imported = false
    private var inspection: SourceDoctor.Inspection? = null
    private var inspectionGeneration = 0

    fun show() {
        val builder = activity.settingsDialog()
        val view = LayoutInflater.from(builder.context).inflate(R.layout.dialog_mobile_input, null)
        val et = view.findViewById<EditText>(R.id.etUrl).apply { hint = "https://example.com/list.m3u" }
        view.findViewById<TextView>(R.id.dialogInputDescription).apply {
            text = "输入 m3u / m3u8 / txt 播放列表地址。"
            visibility = View.VISIBLE
        }
        val d = builder.setTitle("添加直播源")
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton("导入", null)
            .create()
        track(d)
        d.showSettingsDialog(activity)
        bindImport(et, view.findViewById(R.id.tvMsg), d.getButton(DialogInterface.BUTTON_POSITIVE))
    }

    private fun track(d: Dialog) {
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

    private fun bindImport(et: EditText, msg: TextView, button: View) {
        button.setOnClickListener {
            val url = et.text.toString().trim()
            msg.visibility = View.VISIBLE
            if (url.isEmpty()) {
                msg.text = "请先填写列表地址"
                return@setOnClickListener
            }
            doImport(url, msg, button)
        }
    }

    private fun doImport(url: String, msgView: TextView, button: View) {
        msgView.text = "正在拉取并解析列表…"
        button.isEnabled = false

        repo.import(url, null, force = true) { ok, message, _ ->
            if (activity.isDestroyed || activity.isFinishing) return@import
            if (dialog == null) {
                if (ok) onImported()
                return@import
            }
            if (ok) imported = true
            if (dialog?.isShowing != true) return@import
            if (!ok) {
                button.isEnabled = true
                msgView.text = message
                return@import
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

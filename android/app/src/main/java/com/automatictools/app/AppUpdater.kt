package com.automatictools.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

class UpdateFileProvider : FileProvider()

internal class AppUpdater(private val activity: Activity) {
    private var checking = false
    private var manualCheck = false
    private var foreground = false
    private var deferred: (() -> Unit)? = null
    private var pendingPermission: AndroidRelease? = null
    private var dialog: AlertDialog? = null
    private var download: Thread? = null

    fun start(state: Bundle?) {
        pendingPermission = state?.getString("updatePermission")?.let { AndroidRelease(it) }
        if (pendingPermission == null) check(manual = false)
    }

    fun saveState(state: Bundle) {
        pendingPermission?.let { state.putString("updatePermission", it.metadata) }
    }

    fun onPause() {
        foreground = false
    }

    fun onResume() {
        foreground = true
        val pending = pendingPermission
        pendingPermission = null
        if (pending != null) {
            if (activity.packageManager.canRequestPackageInstalls()) {
                download(pending)
            } else {
                notifyUser("未允许安装，已取消更新。可在「个人」中重新检查。")
            }
        }
        val action = deferred
        deferred = null
        action?.invoke()
    }

    fun close() {
        download?.interrupt()
        download = null
        deferred = null
        dialog?.dismiss()
    }

    private fun whenVisible(action: () -> Unit) {
        activity.runOnUiThread {
            if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
            if (foreground) action() else deferred = action
        }
    }

    fun check(manual: Boolean) {
        if (download != null || pendingPermission != null || dialog?.isShowing == true) return
        if (manual) {
            manualCheck = true
            notifyUser("正在检查更新…")
        }
        if (checking) return
        checking = true
        thread(name = "version-check") {
            val release = runCatching { AndroidRelease.latest() }.getOrNull()
            whenVisible {
                checking = false
                val showStatus = manualCheck
                manualCheck = false
                when {
                    release == null -> if (showStatus) notifyUser("检查更新失败，请稍后重试")
                    release.code > BuildConfig.VERSION_CODE -> offer(release)
                    showStatus -> notifyUser("已是最新版本 v${BuildConfig.VERSION_NAME}")
                }
            }
        }
    }

    private fun offer(release: AndroidRelease) {
        val size = "%.1f".format(release.size / 1048576.0)
        val message = buildString {
            append("当前版本 v${BuildConfig.VERSION_NAME}　下载大小 $size MB")
            if (release.notes.isNotBlank()) append("\n\n${release.notes}")
            append("\n\n下载完成后，请在系统安装界面确认更新。")
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("发现新版本 v${release.name}")
            .setMessage(message)
            .setNegativeButton("稍后再说", null)
            .setPositiveButton("立即更新") { _, _ ->
                if (activity.packageManager.canRequestPackageInstalls()) download(release)
                else requestPermission(release)
            }.show()
    }

    private fun requestPermission(release: AndroidRelease) {
        dialog = AlertDialog.Builder(activity)
            .setTitle("允许安装更新")
            .setMessage("请在系统设置中允许 AutomaticTools 安装应用，返回后将自动下载本次更新。")
            .setNegativeButton("取消", null)
            .setPositiveButton("去设置") { _, _ ->
                pendingPermission = release
                try {
                    activity.startActivity(Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")
                    ))
                } catch (_: RuntimeException) {
                    pendingPermission = null
                    showFallback("无法打开安装权限设置。")
                }
            }.show()
    }

    private fun download(release: AndroidRelease) {
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        val margin = (24 * activity.resources.displayMetrics.density).toInt()
        bar.setPadding(margin, margin, margin, 0)
        val progress = AlertDialog.Builder(activity)
            .setTitle("正在下载 v${release.name}")
            .setView(bar)
            .setNegativeButton("取消") { d, _ -> d.cancel() }
            .setOnCancelListener {
                download?.interrupt()
                download = null
            }.show()
        dialog = progress
        download = thread(start = false, name = "apk-download") {
            val worker = Thread.currentThread()
            val result = runCatching {
                release.download(activity.applicationContext) { percent ->
                    if (worker.isInterrupted) throw CancellationException()
                    activity.runOnUiThread {
                        if (download === worker) {
                            bar.progress = percent
                            progress.setTitle(if (percent == 100) "正在校验安装包…" else "正在下载更新 $percent%")
                        }
                    }
                }
            }
            whenVisible {
                if (download !== worker) return@whenVisible
                download = null
                progress.dismiss()
                result.fold(::install) { error ->
                    if (error is IllegalArgumentException) notifyUser("安装包校验失败，已停止更新，请稍后重新检查")
                    else notifyUser("更新下载失败，请检查网络和剩余空间后重试")
                }
            }
        }.also { it.start() }
    }

    private fun install(apk: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: RuntimeException) {
            showFallback("无法打开系统安装界面。")
        }
    }

    private fun showFallback(reason: String) {
        dialog = AlertDialog.Builder(activity)
            .setTitle("无法在应用内更新")
            .setMessage("${reason}也可以前往官网下载最新版，手动覆盖安装。")
            .setNegativeButton("取消", null)
            .setPositiveButton("打开官网") { _, _ ->
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ApiClient.BASE_URL)))
                } catch (_: RuntimeException) {
                    notifyUser("请在浏览器访问 ${ApiClient.BASE_URL}")
                }
            }.show()
    }

    private fun notifyUser(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}

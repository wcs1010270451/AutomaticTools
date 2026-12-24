package com.automatictools.app

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.content.Intent
import android.content.res.Configuration
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

class ClickAccessibilityService : AccessibilityService() {
    private var recruitment: RecruitPanel? = null
    private var panelRequest = 0
    private var foregroundPackage: String? = null
    internal val gameVisible get() = isRecruitGame(foregroundPackage)

    private val shortcut = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            if (instance !== this@ClickAccessibilityService) return
            if (OverlayService.expandIfOpen()) return
            fun notice(text: String) = Toast.makeText(this@ClickAccessibilityService, text, Toast.LENGTH_SHORT).show()
            when {
                Build.VERSION.SDK_INT < 30 -> notice("智能招募需要 Android 11 或以上版本")
                !Settings.canDrawOverlays(this@ClickAccessibilityService) -> notice("请先开启工具包的悬浮窗权限")
                !UserManager.isLoggedIn(this@ClickAccessibilityService) -> notice("请先登录工具包")
                recruitment != null -> recruitment?.toggleVisibility()
                !openRecruitment() -> notice("请检查登录和无障碍服务")
            }
        }
    }

    override fun onServiceConnected() {
        instance = this
        isRunning = true
        accessibilityButtonController.registerAccessibilityButtonCallback(shortcut)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (Build.VERSION.SDK_INT >= 30) recruitment?.position()
    }

    override fun onDestroy() {
        accessibilityButtonController.unregisterAccessibilityButtonCallback(shortcut)
        closePanel()
        if (instance === this) {
            instance = null
        }
        isRunning = false
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val foreground = event.packageName?.toString() ?: return
        if (foreground == packageName && event.className != MainActivity::class.java.name) return
        if (foreground == foregroundPackage) return
        val wasInGame = gameVisible
        foregroundPackage = foreground
        if (wasInGame && Build.VERSION.SDK_INT >= 30) recruitment?.leaveGame()
    }

    override fun onInterrupt() = closePanel()

    private fun closePanel() {
        panelRequest++
        if (Build.VERSION.SDK_INT >= 30) recruitment?.close()
        recruitment = null
    }

    private fun tap(x: Int, y: Int, callback: (Boolean) -> Unit): Boolean {
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()

        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    callback(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    callback(false)
                }
            },
            Handler(Looper.getMainLooper()),
        )
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instance: ClickAccessibilityService? = null

        fun performTap(x: Int, y: Int, callback: (Boolean) -> Unit): Boolean {
            val service = instance ?: return false
            return service.tap(x, y, callback)
        }

        internal fun stopRecruitment() {
            instance?.closePanel()
        }

        internal val recruitmentOpen get() = instance?.recruitment != null

        internal fun openRecruitment(): Boolean {
            val service = instance ?: return false
            if (Build.VERSION.SDK_INT < 30) return false
            val token = UserManager.getToken(service) ?: return false
            val request = ++service.panelRequest
            UserManager.verifyEntitlement(service, RECRUIT_CODE) { authorized, message ->
                if (request != service.panelRequest) return@verifyEntitlement
                if (instance !== service || UserManager.getToken(service) != token) return@verifyEntitlement
                if (!authorized) {
                    android.widget.Toast.makeText(service, message, android.widget.Toast.LENGTH_LONG).show()
                    return@verifyEntitlement
                }
                service.stopService(Intent(service, OverlayService::class.java))
                if (service.recruitment?.revealIfHidden(token) == true) return@verifyEntitlement
                service.closePanel()
                service.recruitment = RecruitPanel(service, token)
                service.recruitment?.show()
            }
            return true
        }
    }
}

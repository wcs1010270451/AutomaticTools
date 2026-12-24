package com.automatictools.app

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

@TargetApi(30)
internal class RecruitPanel(
    private val service: ClickAccessibilityService,
    private val token: String,
) {
    private companion object { const val DEFAULT_VERTICAL = 0.22f }

    private val window = service.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val panel = LinearLayout(service)
    private lateinit var params: WindowManager.LayoutParams
    private val rail = LinearLayout(service)
    private val sheet = ScrollView(service)
    private val rules = LinearLayout(service)
    private val target = TextView(service)
    private val refresh = TextView(service)
    private val summary = TextView(service)
    private val counts = TextView(service)
    private val expandButton = TextView(service)
    private val expanded get() = sheet.visibility == View.VISIBLE
    private val status = TextView(service)
    private val button = TextView(service)
    private val pauseButton = TextView(service)
    private var generation = 0
    private var scanning = false
    private var pausedByUser = false
    private var firstTap = true
    private var preview: Scene.Board? = null
    private var previewArea: RecruitArea? = null
    private var waitingFor = "截图"
    private val prefs = service.getSharedPreferences(RECRUIT_CODE, Context.MODE_PRIVATE)
    private var session = RecruitSession(readOptions())
    private var deadline = 0L
    private var lastCapture = 0L
    private val compatible get() = prefs.getBoolean("projection", false)
    private var consent: CaptureRequest? = null
    private var hiddenByUser = false
    private var projection: RecruitProjection? = null
    private var blackFrames = 0
    private var streamRestarts = 0
    private val mode get() = session.options.modeLabel

    private fun readOptions() = RecruitOptions(
        if (prefs.getBoolean("includeOrange", false)) Quality.ORANGE else Quality.RED,
        if (prefs.getBoolean("orangeToken", false)) Quality.ORANGE else Quality.RED,
        prefs.getBoolean("diamonds", false),
    )

    private fun dp(n: Int) = (n * service.resources.displayMetrics.density).toInt()

    fun show() {
        panel.orientation = LinearLayout.HORIZONTAL
        panel.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.rgb(15, 23, 42))
        }
        rail.orientation = LinearLayout.VERTICAL
        rail.gravity = Gravity.CENTER_HORIZONTAL
        rail.setPadding(dp(4), dp(9), dp(4), dp(5))
        panel.addView(rail, LinearLayout.LayoutParams(dp(56), -2))
        rail.addView(View(service).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(Color.rgb(148, 163, 184))
            }
        }, LinearLayout.LayoutParams(dp(24), dp(4)).apply { bottomMargin = dp(7) })
        enableDragging()

        // Keep the buttons stationary when the game changes state or the counters grow.
        fun label(view: TextView, height: Int, size: Int, lines: Int, color: Int) {
            view.gravity = Gravity.CENTER
            view.setTextColor(color)
            view.includeFontPadding = false
            view.maxLines = lines
            view.ellipsize = TextUtils.TruncateAt.END
            view.setAutoSizeTextTypeUniformWithConfiguration(9, size, 1, TypedValue.COMPLEX_UNIT_DIP)
            rail.addView(view, LinearLayout.LayoutParams(-1, dp(height)))
        }
        label(target, 18, 12, 1, Color.rgb(147, 197, 253))
        label(refresh, 16, 11, 1, Color.rgb(203, 213, 225))
        label(summary, 61, 12, 4, Color.WHITE)
        rail.addView(View(service).apply { setBackgroundColor(Color.rgb(51, 65, 85)) },
            LinearLayout.LayoutParams(-1, dp(1)))
        label(counts, 40, 13, 2, Color.rgb(226, 232, 240))

        fun control(view: TextView, label: String, color: Int, action: () -> Unit) {
            view.text = label
            view.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_DIP)
            view.maxLines = 1
            view.setTextColor(Color.WHITE)
            view.gravity = Gravity.CENTER
            view.background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(color)
            }
            view.setOnClickListener { action() }
            rail.addView(view, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(5) })
        }
        control(button, "识别", Color.rgb(37, 99, 235)) { begin() }
        control(pauseButton, "暂停", Color.rgb(180, 83, 9)) {
            if (scanning || projection != null) pause("已暂停", manual = true)
        }
        control(expandButton, "展开", Color.rgb(51, 65, 85)) {
            if (scanning) pause("已暂停", manual = true)
            sheet.visibility = if (expanded) View.GONE else View.VISIBLE
            if (expanded) sheet.scrollTo(0, 0)
            updateControls()
            position()
        }
        buildRules()
        updateControls()
        showStatus("待识别", "点「识别」预览招募操作")
        params = WindowManager.LayoutParams(
            dp(56), -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            setFitInsetsTypes(0)
        }
        position()
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
        try {
            window.addView(panel, params)
        } catch (_: RuntimeException) {
            Toast.makeText(service, "无法显示招募面板，请检查悬浮窗权限", Toast.LENGTH_LONG).show()
            ClickAccessibilityService.stopRecruitment()
        }
    }

    private fun showStatus(message: String, detail: String = "", compact: String = message) {
        summary.text = compact
        counts.text = "${session.draws} 抽\n${session.rounds} 轮"
        status.text = if (detail.isEmpty()) message else "$message\n$detail"
        summary.contentDescription = status.text
    }

    fun toggleVisibility() {
        if (consent != null) return
        hiddenByUser = !hiddenByUser
        updateVisibility()
    }

    fun revealIfHidden(currentToken: String): Boolean {
        if (!hiddenByUser || currentToken != token) return false
        hiddenByUser = false
        updateVisibility()
        return true
    }

    // Keep the window attached so capture and pending actions survive a shortcut tap.
    // The system capture prompt hides it independently of the user's choice.
    private fun updateVisibility() {
        val visible = !hiddenByUser && consent == null
        panel.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (visible) position()
    }

    private var dockRight = prefs.getBoolean("dockRight", false)
    private var vertical = prefs.getFloat("dockVertical", DEFAULT_VERTICAL)
    private var dragX: Int? = null

    // The saved height is relative to the compact rail. Expanding the settings
    // may move it temporarily, but closing them restores the original position.
    fun position(dragY: Int? = null) {
        val metrics = window.currentWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val left = insets.left
        val right = bounds.width() - insets.right
        val available = right - left
        val railWidth = (available * 15 / 100).coerceIn(dp(48), dp(56))
        val width = if (expanded) minOf(dp(380), available) else railWidth
        if (rail.layoutParams.width != railWidth) {
            rail.layoutParams = rail.layoutParams.apply { this.width = railWidth }
        }
        // Keep the control column at the outside edge even when RTL support is disabled.
        val last = if (dockRight) rail else sheet
        if (panel.getChildAt(1) !== last) panel.bringChildToFront(last)
        val newX = (dragX ?: if (dockRight) right - width else left).coerceIn(left, maxOf(left, right - width))
        val height = bounds.height() - insets.top - insets.bottom
        val travel = (height - rail.height).coerceAtLeast(1)
        if (dragY != null) vertical = ((dragY - insets.top).toFloat() / travel).coerceIn(0f, 1f)
        val top = insets.top + (vertical * travel).toInt()
        val bottom = bounds.height() - insets.bottom - panel.height
        val newY = top.coerceIn(insets.top, maxOf(insets.top, bottom))
        if (params.x == newX && params.y == newY && params.width == width) return
        params.width = width
        params.x = newX
        params.y = newY
        if (panel.isAttachedToWindow) window.updateViewLayout(panel, params)
    }

    private fun enableDragging() {
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moving = false
        // Reserve just the handle and status for dragging on gesture-navigation devices.
        rail.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            rail.systemGestureExclusionRects = listOf(Rect(0, 0, rail.width, counts.bottom))
        }
        rail.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moving = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moving && dx * dx + dy * dy > slop * slop) {
                        moving = true
                        if (scanning) pause("移动面板，已暂停", manual = true)
                    }
                    if (moving) {
                        if (!expanded) dragX = startX + dx.toInt()
                        position(startY + dy.toInt())
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (moving) {
                    if (!expanded && event.actionMasked == MotionEvent.ACTION_UP) {
                        dockRight = params.x + params.width / 2 >= window.currentWindowMetrics.bounds.width() / 2
                    }
                    moving = false
                    dragX = null
                    position()
                    prefs.edit().putBoolean("dockRight", dockRight).putFloat("dockVertical", vertical).apply()
                }
            }
            true
        }
    }

    private fun buildRules() {
        rules.orientation = LinearLayout.VERTICAL
        sheet.visibility = View.GONE
        rules.setPadding(dp(6), dp(10), dp(10), dp(10))
        panel.addView(sheet, LinearLayout.LayoutParams(0, -2, 1f))
        sheet.addView(rules)
        rules.addView(status.apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(2), 0, 0, dp(10))
        })
        fun choice(title: String, key: String, first: String, second: String) {
            val row = LinearLayout(service).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(service).apply {
                text = title
                textSize = 12f
                setTextColor(Color.rgb(203, 213, 225))
            }, LinearLayout.LayoutParams(dp(64), -2))
            val group = RadioGroup(service).apply { orientation = RadioGroup.HORIZONTAL }
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            listOf(first, second).forEachIndexed { index, label ->
                val item = RadioButton(service).apply {
                    id = View.generateViewId()
                    text = label
                    textSize = 12f
                    buttonDrawable = null
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 0)
                    setTextColor(ColorStateList(states, intArrayOf(Color.WHITE, Color.rgb(203, 213, 225))))
                    background = StateListDrawable().apply {
                        listOf(Color.rgb(37, 99, 235), Color.rgb(51, 65, 85)).forEachIndexed { i, color ->
                            addState(states[i], GradientDrawable().apply {
                                cornerRadius = dp(8).toFloat()
                                setColor(color)
                            })
                        }
                    }
                }
                group.addView(item, RadioGroup.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(4) })
                if (prefs.getBoolean(key, false) == (index == 1)) group.check(item.id)
            }
            group.setOnCheckedChangeListener { _, id ->
                if (id == View.NO_ID) return@setOnCheckedChangeListener
                val secondSelected = id == group.getChildAt(1).id
                if (prefs.getBoolean(key, false) == secondSelected) return@setOnCheckedChangeListener
                prefs.edit().putBoolean(key, secondSelected).apply()
                if (key == "projection") {
                    pause(if (compatible) "收起后识别并授权录屏" else "已切换到无障碍截图")
                    return@setOnCheckedChangeListener
                }
                val next = readOptions()
                if (session.options == next) return@setOnCheckedChangeListener
                // Invalidate in-flight callbacks, old previews and manual resume before switching.
                pause("规则已更新")
                session = RecruitSession(next)
                updateControls()
                showStatus("规则已更新，请重新识别", next.summary)
            }
            row.addView(group, LinearLayout.LayoutParams(0, -2, 1f))
            rules.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
        choice("招募目标", "includeOrange", "只抽红色", "红橙全抽")
        choice("无红橙时", "orangeToken", "红色刷新令", "橙色刷新令")
        choice("蓝令不足", "diamonds", "暂停招募", "用钻石首抽")
        choice("截图方式", "projection", "无障碍", "录屏兼容")
        rules.addView(TextView(service).apply {
            text = "只抽红色时，遇橙无红只抽一次就换轮。无红橙且距保底 1～2 点时，每轮只首抽一次，省下刷新令。刷新令用完即暂停。\nMuMu 黑屏可选录屏兼容，授权共享整个屏幕。仅本机识别，不保存或上传。暂停即停止共享。"
            textSize = 11f
            setTextColor(Color.rgb(253, 211, 130))
        })
        rules.addView(Button(service).apply {
            text = "关闭面板"
            textSize = 14f
            setTextColor(Color.WHITE)
            backgroundTintList = null
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(Color.rgb(185, 28, 28))
            }
            setOnClickListener { ClickAccessibilityService.stopRecruitment() }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(10) })
    }

    fun close() {
        pause("已关闭")
        worker.shutdown()
        if (panel.isAttachedToWindow) window.removeView(panel)
    }

    fun leaveGame() {
        // The system consent dialog temporarily takes focus. No gestures are allowed until the game returns.
        if (consent == null && (scanning || preview != null || pausedByUser || projection != null)) pause("已离开游戏")
    }

    private fun updateControls() {
        target.text = mode
        refresh.text = "${session.options.refresh.label}令刷新"
        button.text = when {
            scanning -> if (preview == null) "识别中" else "运行中"
            pausedByUser -> "继续"
            preview != null -> "开始"
            else -> "识别"
        }
        expandButton.text = if (expanded) "收起" else "展开"
        button.isEnabled = !scanning && !expanded
        button.alpha = if (button.isEnabled) 1f else .55f
        pauseButton.isEnabled = scanning || projection != null
        pauseButton.alpha = if (pauseButton.isEnabled) 1f else .45f
    }

    private fun pause(reason: String, manual: Boolean = false) {
        generation++
        handler.removeCallbacksAndMessages(null)
        consent?.cancel()
        consent = null
        updateVisibility()
        projection?.onEnded = null
        projection?.end()
        projection = null
        scanning = false
        pausedByUser = manual
        if (manual) {
            session.resetObservations()
        } else {
            preview = null
            previewArea = null
        }
        updateControls()
        showStatus(reason)
    }

    private fun begin() {
        if (scanning || expanded || consent != null) return
        if (!service.gameVisible) return pause("请先切到游戏招募页")
        if (compatible && projection == null) return requestProjection()
        if (!pausedByUser) {
            session = RecruitSession(session.options)
            firstTap = true
        }
        pausedByUser = false
        blackFrames = 0
        generation++
        scanning = true
        updateControls()
        waitingFor = "截图"
        showStatus(if (preview == null) "仅识别，不点击" else "正在复核画面")
        resetTimeout()
        schedule()
    }

    private fun requestProjection() {
        val id = ++generation
        val request = CaptureRequest { active ->
            if (generation != id || !panel.isAttachedToWindow) {
                active?.end()
            } else if (active == null) {
                pause("未获得录屏授权")
            } else {
                projection = active
                active.onEnded = { projection = null; pause("共享已结束，请重新识别") }
                handler.removeCallbacksAndMessages(null)
                val limit = SystemClock.uptimeMillis() + 3500
                fun resumeGame() {
                    if (generation != id) return
                    if (!service.gameVisible && SystemClock.uptimeMillis() < limit) {
                        handler.postDelayed(::resumeGame, 150)
                        return
                    }
                    consent = null
                    updateVisibility()
                    begin()
                }
                handler.postDelayed(::resumeGame, 450)
            }
        }
        consent = request
        handler.postDelayed({ if (consent === request) pause("录屏授权超时") }, 60000)
        request.launch(service)
        if (consent === request) updateVisibility()
    }

    private fun resetTimeout() {
        streamRestarts = 0
        deadline = SystemClock.uptimeMillis() + 12000
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 12000)
    }

    private val timeout = Runnable {
        pause("超时 · $waitingFor", manual = compatible && streamRestarts > 0)
    }

    private fun valid(id: Int): Boolean {
        if (!scanning || generation != id) return false
        if (SystemClock.uptimeMillis() >= deadline) {
            timeout.run()
            return false
        }
        if (!service.gameVisible || UserManager.getToken(service) != token || !panel.isAttachedToWindow) {
            pause("游戏或登录状态变化")
            return false
        }
        return true
    }

    private fun schedule() {
        val id = generation
        handler.postAtTime({ if (valid(id)) capture(id) }, maxOf(lastCapture + 600, SystemClock.uptimeMillis()))
    }

    private fun capture(id: Int) {
        lastCapture = SystemClock.uptimeMillis()
        if (compatible) {
            val source = projection ?: return pause("共享已结束，请重新识别")
            waitingFor = "等待录屏画面"
            val stalled = Runnable { if (valid(id)) recoverStream("录屏无新画面") }
            handler.postDelayed(stalled, 1800)
            source.capture { frame, w, h ->
                handler.removeCallbacks(stalled)
                onFrame(id, frame, w, h)
            }
            return
        }
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onFailure(errorCode: Int) {
                        if (!valid(id)) return
                        if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) schedule()
                        else pause("截图失败 ($errorCode)，请检查权限")
                    }

                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        if (!valid(id)) {
                            buffer.close()
                            return
                        }
                        worker.execute {
                            val w = buffer.width
                            val h = buffer.height
                            val frame = try {
                                buffer.use {
                                    val hardware = Bitmap.wrapHardwareBuffer(it, result.colorSpace)
                                    val bitmap = try {
                                        hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                    } finally {
                                        hardware?.recycle()
                                    }
                                    bitmap?.let { image ->
                                        try {
                                            readRecruitFrame(w, h, image::getPixel)
                                        } finally {
                                            image.recycle()
                                        }
                                    }
                                }
                            } catch (_: RuntimeException) { null }
                            handler.post { onFrame(id, frame, w, h) }
                        }
                    }
                })
        } catch (_: SecurityException) {
            pause("请重新开启无障碍服务")
        }
    }

    private fun recoverStream(reason: String) {
        if (streamRestarts >= 2) return pause("$reason，点继续重新授权", manual = true)
        val active = projection ?: return pause("共享已结束，请重新识别")
        // Keep the outstanding gesture and original deadline. Never retry a tap on capture failure.
        session.resetObservations()
        blackFrames = 0
        streamRestarts++
        active.stopFrames()
        if (!scanning) return
        waitingFor = "$reason，恢复中 $streamRestarts/2"
        showStatus(waitingFor)
        schedule()
    }

    private fun onFrame(id: Int, frame: RecruitFrame?, w: Int, h: Int) {
        if (!valid(id)) return
        if (compatible && frame == null) return recoverStream("读取录屏失败")
        if (frame == null) return pause("无法读取截图")
        if (w >= h) return pause("请切换竖屏 $w×$h")
        blackFrames = if (frame.black) blackFrames + 1 else 0
        if (compatible && blackFrames >= 3) return recoverStream("录屏黑屏")
        if (blackFrames >= 5) return pause("黑屏，展开选录屏兼容")
        process(id, frame, w, h)
    }

    private fun process(id: Int, frame: RecruitFrame, width: Int, height: Int) {
        val (area, scene, issue) = frame
        if (scene is Scene.Board || scene is Scene.Dialog || scene == Scene.AbandonWarning) {
            if (previewArea != null && area != previewArea) return pause("画面范围变化，请重新识别")
            previewArea = area
        }
        val decision = session.observe(scene)
        when (decision) {
            is Decision.Pause -> pause(decision.reason)
            is Decision.Wait -> {
                waitingFor = issue ?: decision.reason
                val detail = if (issue == null) "$mode · ${session.draws} 抽 · ${session.rounds} 轮"
                    else "识别中 · ${area.width}×${area.height}"
                showStatus(waitingFor, detail)
                schedule()
            }
            is Decision.Tap -> {
                val move = decision.move
                if (preview == null) {
                    if (scene !is Scene.Board) return pause("请返回招募界面")
                    preview = scene
                    scanning = false
                    handler.removeCallbacks(timeout)
                    projection?.stopFrames()
                    if (preview == null) return
                    val cards = scene.cards.mapIndexed { i, card ->
                        card.label + if (i in scene.checked) "✓" else ""
                    }.chunked(2).joinToString("\n") { it.joinToString(" ") }
                    val detail = if (move is Move.Draw && move.forLuck) {
                        if (scene.luck == Luck.TWO_LEFT) "保底差2点" else "保底差1点"
                    } else "${session.options.refresh.label}令刷新"
                    showStatus(cards, "$detail · ${move.label}", "$cards\n${move.label}")
                    updateControls()
                    return
                }
                if (firstTap && scene != preview) {
                    return pause("画面已变，请重新识别")
                }
                firstTap = false
                val bounds = window.currentWindowMetrics.bounds
                if (width != bounds.width() || height != bounds.height()) return pause("屏幕尺寸已变")
                val x = area.x(move.x)
                val y = frame.tapY(move)
                val location = IntArray(2)
                panel.getLocationOnScreen(location)
                if (panel.isShown && x in location[0] until location[0] + panel.width &&
                    y in location[1] until location[1] + panel.height) {
                    return pause("请移开面板后继续", manual = true)
                }
                showStatus(move.label)
                waitingFor = move.label + "结果"
                session.sent(move)
                resetTimeout()
                val sent = ClickAccessibilityService.performTap(x, y) { ok ->
                    if (valid(id)) {
                        if (ok) schedule() else pause("手势被取消")
                    }
                }
                if (!sent) pause("无法发送点击手势")
            }
        }
    }

}

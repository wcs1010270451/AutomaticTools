package com.automatictools.app

import android.annotation.TargetApi
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.WindowManager

private const val REQUEST_ID = "requestId"
private const val GRANT = "grant"
private const val STOP = "stop"
private const val CHANNEL = "recruit_capture"

// A closed panel or a cancelled request must never consume a late consent result.
internal class CaptureRequest(private val result: (RecruitProjection?) -> Unit) {
    val id = android.os.SystemClock.elapsedRealtimeNanos()

    fun launch(context: Context) {
        pending = this
        try {
            context.startActivity(Intent(context, RecruitConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(REQUEST_ID, id))
        } catch (_: RuntimeException) {
            complete(null)
        }
    }

    fun cancel() {
        if (pending === this) pending = null
    }

    fun complete(service: RecruitProjection?) {
        if (pending !== this) return
        pending = null
        result(service)
    }

    companion object {
        private var pending: CaptureRequest? = null
        fun find(intent: Intent?) = pending?.takeIf { it.id == intent?.getLongExtra(REQUEST_ID, -1) }
    }
}

@TargetApi(30)
class RecruitConsentActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val request = CaptureRequest.find(intent) ?: return finish()
        if (state != null) return
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val consent = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
            startActivityForResult(consent, 1)
        } catch (_: RuntimeException) {
            request.complete(null)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val request = CaptureRequest.find(intent) ?: return finish()
        try {
            if (resultCode == RESULT_OK && data != null) {
                startForegroundService(Intent(this, RecruitProjection::class.java)
                    .putExtra(REQUEST_ID, request.id).putExtra(GRANT, data))
            } else request.complete(null)
        } catch (_: RuntimeException) {
            request.complete(null)
        } finally {
            finish()
        }
    }
}

/** Keep one output attached while scanning. Detach it during preview or recovery. */
@TargetApi(30)
class RecruitProjection : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private val frameThread = HandlerThread("RecruitFrames").apply { start() }
    private val frames = Handler(frameThread.looper)
    private var stream: Stream? = null
    private var width = 0
    private var height = 0
    internal var onEnded: (() -> Unit)? = null
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = end()
        override fun onCapturedContentResize(w: Int, h: Int) {
            if (w != width || h != height) end()
        }
    }

    override fun onBind(intent: Intent?) = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val request = CaptureRequest.find(intent)
        if (intent?.action == STOP || request == null || projection != null) {
            end()
            request?.complete(null)
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "招募画面识别", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("智能招募 · 录屏兼容")
                .setContentText("仅在本机识别画面，点此停止共享")
                .setContentIntent(stop).setOngoing(true).build()
            startForeground(42, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val grant = requireNotNull(intent?.getParcelableExtra<Intent>(GRANT))
            val session = requireNotNull(getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, grant))
            projection = session
            session.registerCallback(callback, main)
            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            width = bounds.width()
            height = bounds.height()
            require(width in 1 until height)
            display = requireNotNull(session.createVirtualDisplay("Recruit", width, height,
                resources.configuration.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, main))
        } catch (_: RuntimeException) {
            end()
            request.complete(null)
            return START_NOT_STICKY
        }
        request.complete(this)
        return START_NOT_STICKY
    }

    // All image access (including close) runs on the same queue. Drain unused images
    // without reading their pixels, so the producer never stalls between samples.
    private inner class Stream(first: (RecruitFrame?, Int, Int) -> Unit) {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        private var pending: ((RecruitFrame?, Int, Int) -> Unit)? = first
        private var closed = false

        fun request(receive: (RecruitFrame?, Int, Int) -> Unit) {
            frames.post {
                if (closed) return@post
                try {
                    // Frames already queued could predate the last gesture.
                    reader.acquireLatestImage()?.close()
                    pending = receive
                } catch (_: RuntimeException) {
                    deliver(receive, null)
                }
            }
        }

        fun listen() {
            reader.setOnImageAvailableListener({ source ->
                if (closed) return@setOnImageAvailableListener
                val receive = pending
                val frame = try {
                    val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                    image.use {
                        if (receive == null) return@setOnImageAvailableListener
                        val plane = image.planes.first()
                        readRgbaFrame(width, height, plane.buffer, plane.rowStride, plane.pixelStride)
                    }
                } catch (_: RuntimeException) { null }
                if (receive != null) {
                    pending = null
                    deliver(receive, frame)
                }
            }, frames)
        }

        private fun deliver(receive: (RecruitFrame?, Int, Int) -> Unit, frame: RecruitFrame?) {
            main.post { if (stream === this) receive(frame, width, height) }
        }

        fun close() {
            frames.post {
                closed = true
                pending = null
                reader.setOnImageAvailableListener(null, null)
                reader.close()
            }
        }
    }

    internal fun capture(receive: (RecruitFrame?, Int, Int) -> Unit) {
        val target = display ?: return end()
        try {
            val current = stream
            if (current != null) {
                current.request(receive)
                return
            }
            val next = Stream(receive)
            stream = next
            next.listen()
            target.surface = next.reader.surface
        } catch (_: RuntimeException) { end() }
    }

    internal fun stopFrames() {
        val previous = stream ?: return
        stream = null
        try {
            display?.surface = null
        } catch (_: RuntimeException) {
            end()
        } finally {
            previous.close()
        }
    }

    private fun release() {
        val session = projection
        projection = null
        display?.release()
        display = null
        stream?.close()
        stream = null
        session?.unregisterCallback(callback)
        session?.stop()
        val ended = onEnded
        onEnded = null
        ended?.invoke()
    }

    internal fun end() {
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        release()
        frameThread.quitSafely()
        super.onDestroy()
    }
}

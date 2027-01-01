package com.termuxultra.jarvis.bubble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.termuxultra.jarvis.core.JarvisController
import com.termuxultra.jarvis.core.JarvisState
import com.termuxultra.jarvis.ui.JarvisActivity
import com.termuxultra.jarvis.ui.JarvisTheme
import kotlin.math.abs

/**
 * Persistent draggable #000000 minimal floating orb (SYSTEM_ALERT_WINDOW).
 * - Single tap: toggle compact #000000 voice/command sheet
 * - Long press: open full JarvisActivity
 * - Drag to bottom dismiss target: stop bubble cleanly
 */
class JarvisBubbleService : Service() {

    private var wm: WindowManager? = null
    private var orbView: View? = null
    private var sheetView: View? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var sheetParams: WindowManager.LayoutParams? = null
    private var sheetStatusText: TextView? = null

    private val stateListener: (JarvisState, String) -> Unit = { state, detail ->
        sheetStatusText?.post {
            sheetStatusText?.text = "STATE: ${state.label} · $detail"
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        JarvisController.registerKillHook { stopSelf() }
        startBubbleForeground()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        attachOrb()
        JarvisController.addStateListener(stateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startBubbleForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "JARVIS Bubble", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, JarvisActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, JarvisBubbleService::class.java).setAction(ACTION_STOP),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("JARVIS Active")
            .setContentText("Tap orb for quick sheet · Long press to open")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            startForeground(NOTIF_ID, notif)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOrb() {
        val size = JarvisTheme.dp(this, 48)
        val orb = JarvisTheme.monoText(this, "J", 16f, JarvisTheme.ACCENT, bold = true).apply {
            gravity = Gravity.CENTER
            background = JarvisTheme.boxDrawable(JarvisTheme.BG, JarvisTheme.ACCENT, 2, 24, this@JarvisBubbleService)
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = JarvisTheme.dp(this@JarvisBubbleService, 16)
            y = JarvisTheme.dp(this@JarvisBubbleService, 220)
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downTime = 0L

        orb.setOnTouchListener { _, ev ->
            val screenH = resources.displayMetrics.heightPixels
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    downTime = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    wm?.updateViewLayout(orb, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val elapsed = System.currentTimeMillis() - downTime
                    if (ev.rawY > screenH - JarvisTheme.dp(this, 100)) {
                        // Drag to bottom dismiss target
                        stopSelf()
                    } else if (!moved && elapsed > 500L) {
                        // Long press -> open full JarvisActivity
                        val i = Intent(this, JarvisActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(i)
                    } else if (!moved) {
                        toggleSheet()
                    }
                    true
                }
                else -> false
            }
        }

        orbView = orb
        orbParams = params
        try {
            wm?.addView(orb, params)
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun toggleSheet() {
        val existing = sheetView
        if (existing != null) {
            try { wm?.removeView(existing) } catch (_: Exception) {}
            sheetView = null
            return
        }

        val ctx = this
        val sheet = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = JarvisTheme.boxDrawable(JarvisTheme.BG, JarvisTheme.ACCENT, 1, 2, ctx)
            val p = JarvisTheme.dp(ctx, 10)
            setPadding(p, p, p, p)
        }
        val st = JarvisTheme.monoText(ctx, "STATE: ${JarvisController.currentState.label}", 10.5f, JarvisTheme.ACCENT, bold = true).also {
            sheetStatusText = it
        }
        sheet.addView(st)
        val row = JarvisTheme.row(ctx, 8)
        row.addView(JarvisTheme.button(ctx, "OPEN APP", accent = true) {
            toggleSheet()
            startActivity(Intent(ctx, JarvisActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        })
        row.addView(JarvisTheme.button(ctx, "KILL", danger = true) {
            JarvisController.emergencyStop()
            stopSelf()
        })
        row.addView(JarvisTheme.button(ctx, "X") { toggleSheet() })
        sheet.addView(row)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val sp = WindowManager.LayoutParams(
            JarvisTheme.dp(ctx, 240),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (orbParams?.x ?: 16) + JarvisTheme.dp(ctx, 56)
            y = orbParams?.y ?: 220
        }
        sheetView = sheet
        sheetParams = sp
        try { wm?.addView(sheet, sp) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        JarvisController.removeStateListener(stateListener)
        orbView?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        sheetView?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        orbView = null
        sheetView = null
        isRunning = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.termuxultra.jarvis.BUBBLE_STOP"
        private const val CHANNEL_ID = "jarvis_bubble_channel"
        private const val NOTIF_ID = 1441

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}

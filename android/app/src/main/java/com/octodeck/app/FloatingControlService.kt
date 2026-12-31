package com.octodeck.app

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
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * Draggable floating control window. It exposes the same feature switches as
 * the settings page: token acceleration, background keep-alive, link takeover
 * and the floating window itself.
 */
class FloatingControlService : Service() {

    private var windowManager: WindowManager? = null
    private var root: FrameLayout? = null
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null
    private var expanded = false
    private var params: WindowManager.LayoutParams? = null
    private val switches = mutableListOf<Pair<String, Switch>>()
    private var mirrorLabel: TextView? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        addWindow()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            root?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        }
        root = null
        FeatureFlags.set(this, FeatureFlags.FLOATING, false)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val open = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("GitHub Mobile 悬浮控制台")
            .setContentText("令牌加速 / 后台保活 / 链接接管")
            .setOngoing(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun addWindow() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            // NO_LIMITS keeps the expanded panel from being clipped; the drag
            // handler clamps the bubble so it can never leave the screen.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(160)
        }
        params = lp

        val container = FrameLayout(this)
        val bubbleView = TextView(this).apply {
            text = "GH"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1F883D"))
            }
            layoutParams = FrameLayout.LayoutParams(dp(46), dp(46))
        }
        bubble = bubbleView

        val panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#F6F8FA"))
                setStroke(dp(1), Color.parseColor("#D0D7DE"))
            }
            layoutParams = FrameLayout.LayoutParams(dp(248), WindowManager.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(54)
            }
        }
        panelView.addView(TextView(this).apply {
            text = "GitHub Mobile 控制台"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1F2328"))
        })
        panelView.addView(switchRow("令牌加速下载", FeatureFlags.ACCEL))
        panelView.addView(switchRow("镜像加速下载", FeatureFlags.MIRROR_AUTO_KEY))
        mirrorLabel = TextView(this).apply {
            text = mirrorText()
            textSize = 12f
            setTextColor(Color.parseColor("#0969DA"))
            setPadding(0, dp(4), 0, 0)
            setOnClickListener {
                if (!FeatureFlags.mirrorAuto(this@FloatingControlService)) return@setOnClickListener
                if (FeatureFlags.mirror(this@FloatingControlService).isNotEmpty()) return@setOnClickListener
                val current = FeatureFlags.mirrorIndex(this@FloatingControlService)
                // Cycle 自动 → 各内置源 → 回到自动。
                val next = when {
                    current < 0 -> 0
                    current + 1 >= FeatureFlags.MIRRORS.size -> FeatureFlags.AUTO
                    else -> current + 1
                }
                FeatureFlags.setMirrorIndex(this@FloatingControlService, next)
                text = mirrorText()
            }
        }
        panelView.addView(mirrorLabel)
        panelView.addView(switchRow("后台下载保活", FeatureFlags.KEEPALIVE))
        panelView.addView(switchRow("GitHub 链接接管", FeatureFlags.LINKS))
        panelView.addView(switchRow("显示悬浮窗口", FeatureFlags.FLOATING))
        panelView.addView(TextView(this).apply {
            text = "关闭悬浮窗"
            textSize = 13f
            setTextColor(Color.parseColor("#CF222E"))
            setPadding(0, dp(10), 0, 0)
            setOnClickListener { stopSelf() }
        })
        panel = panelView

        container.addView(panelView)
        container.addView(bubbleView)
        root = container

        var downX = 0
        var downY = 0
        var startX = 0
        var startY = 0
        var moved = false
        bubbleView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX.toInt()
                    downY = event.rawY.toInt()
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX.toInt() - downX
                    val dy = event.rawY.toInt() - downY
                    if (abs(dx) > 6 || abs(dy) > 6) moved = true
                    lp.x = clampX(startX + dx)
                    lp.y = clampY(startY + dy)
                    try { wm.updateViewLayout(container, lp) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) togglePanel()
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(container, lp)
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun togglePanel() {
        expanded = !expanded
        if (expanded) refreshSwitches()
        panel?.visibility = if (expanded) View.VISIBLE else View.GONE
    }

    /** The settings page can change the same switches, so re-read them on open. */
    private fun refreshSwitches() {
        for ((key, sw) in switches) {
            val current = FeatureFlags.isEnabled(this, key)
            if (sw.isChecked != current) sw.isChecked = current
        }
        mirrorLabel?.text = mirrorText()
    }

    private fun mirrorText(): String {
        val name = FeatureFlags.mirrorName(this)
        return if (name == "直连") "加速源：直连（点按切换）" else "加速源：$name（点按切换）"
    }

    private fun clampX(value: Int): Int {
        val max = (resources.displayMetrics.widthPixels - dp(46)).coerceAtLeast(0)
        return value.coerceIn(0, max)
    }

    private fun clampY(value: Int): Int {
        val max = (resources.displayMetrics.heightPixels - dp(46)).coerceAtLeast(0)
        return value.coerceIn(0, max)
    }

    private fun switchRow(label: String, key: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.parseColor("#1F2328"))
            layoutParams = LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f)
        })
        @Suppress("UseSwitchCompatOrMaterialCode")
        val sw = Switch(this).apply {
            isChecked = FeatureFlags.isEnabled(this@FloatingControlService, key)
            setOnCheckedChangeListener { _, checked ->
                FeatureFlags.set(this@FloatingControlService, key, checked)
                if (key == FeatureFlags.MIRROR_AUTO_KEY) mirrorLabel?.text = mirrorText()
                if (key == FeatureFlags.FLOATING && !checked) stopSelf()
            }
        }
        switches.add(key to sw)
        row.addView(sw)
        return row
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "悬浮控制台", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val CHANNEL_ID = "github_mobile_floating"
        private const val NOTIFICATION_ID = 4103
        const val ACTION_STOP = "com.octodeck.app.action.FLOATING_STOP"

        fun start(context: Context) {
            val intent = Intent(context, FloatingControlService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingControlService::class.java).setAction(ACTION_STOP))
        }
    }
}

package com.perfmon.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var box: LinearLayout
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var prefs: SharedPreferences
    private lateinit var reader: StatsReader
    private val main = Handler(Looper.getMainLooper())
    private var last: StatsReader.Stats? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var attached = false

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        main.post { applyPrefs() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        reader = StatsReader(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        box = LinearLayout(this).apply {
            val p = dp(8)
            setPadding(p, p, p, p)
        }
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", 40)
            y = prefs.getInt("y", 120)
        }
        box.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = sx + (e.rawX - tx).toInt()
                        lp.y = sy + (e.rawY - ty).toInt()
                        wm.updateViewLayout(box, lp)
                    }
                    MotionEvent.ACTION_UP ->
                        prefs.edit().putInt("x", lp.x).putInt("y", lp.y).apply()
                }
                return true
            }
        })
        applyPrefs()
        wm.addView(box, lp)
        attached = true
        prefs.registerOnSharedPreferenceChangeListener(listener)

        running = true
        thread = Thread {
            while (running) {
                val s = reader.read(prefs.getBoolean("fps", true))
                main.post { last = s; render() }
                try {
                    Thread.sleep(prefs.getInt("interval", 1000).toLong().coerceIn(250, 10000))
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        thread?.interrupt()
        if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(listener)
        if (attached) try { wm.removeView(box) } catch (e: Exception) { }
        super.onDestroy()
    }

    private fun flags(): Int {
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (prefs.getBoolean("locked", false)) f = f or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return f
    }

    private fun applyPrefs() {
        lp.flags = flags()
        val vertical = prefs.getBoolean("vertical", true)
        box.orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        box.background = GradientDrawable().apply {
            setColor(Color.argb(prefs.getInt("opacity", 60) * 255 / 100, 0, 0, 0))
            cornerRadius = dp(10).toFloat()
        }
        render()
        if (attached) wm.updateViewLayout(box, lp)
    }

    private fun render() {
        val s = last
        fun on(k: String) = prefs.getBoolean(k, true)
        val items = ArrayList<String>()
        if (on("fps")) items += "FPS ${s?.fps ?: "--"}"
        if (on("cpu")) items += "CPU ${s?.cpu?.let { "$it%" } ?: "--"}"
        if (on("freq")) items += "FRQ ${s?.freqMhz?.let { "${it}MHz" } ?: "--"}"
        if (on("cput")) {
            items += when {
                s?.cpuTemp != null -> "CPU ${fmt(s.cpuTemp)}°C"
                s != null -> "BAT ${fmt(s.batTemp)}°C"
                else -> "CPU --"
            }
        }
        if (on("gput")) items += "GPU ${s?.gpuTemp?.let { "${fmt(it)}°C" } ?: "--"}"
        if (on("ram")) items += "RAM ${s?.let { "${it.ramUsedMb}/${it.ramTotalMb}MB" } ?: "--"}"
        if (on("bat")) items += "BAT ${s?.let { if (it.batPct >= 0) "${it.batPct}%" else "--" } ?: "--"}"

        while (box.childCount > items.size) box.removeViewAt(0)
        while (box.childCount < items.size) box.addView(TextView(this))
        val size = prefs.getInt("text_size", 12).toFloat()
        val horizontal = box.orientation == LinearLayout.HORIZONTAL
        items.forEachIndexed { i, t ->
            (box.getChildAt(i) as TextView).apply {
                text = t
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
                typeface = Typeface.MONOSPACE
                setPadding(0, 0, if (horizontal) dp(10) else 0, 0)
            }
        }
        box.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun fmt(v: Float) = String.format("%.0f", v)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Performance overlay", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Performance overlay running")
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    companion object {
        const val PREFS = "perfmon"
        const val ACTION_STOP = "com.perfmon.overlay.STOP"
        private const val CHANNEL = "perfmon"
    }
}

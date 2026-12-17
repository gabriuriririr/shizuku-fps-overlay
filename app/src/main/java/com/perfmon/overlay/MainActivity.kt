package com.perfmon.overlay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var p: SharedPreferences

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { refresh() } }
    private val binderListener = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }
    private val deadListener = Shizuku.OnBinderDeadListener { runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        p = getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        mapOf(
            R.id.sw_fps to "fps", R.id.sw_cpu to "cpu", R.id.sw_freq to "freq",
            R.id.sw_cput to "cput", R.id.sw_gput to "gput", R.id.sw_ram to "ram",
            R.id.sw_bat to "bat", R.id.sw_vertical to "vertical"
        ).forEach { (id, key) ->
            findViewById<Switch>(id).apply {
                isChecked = p.getBoolean(key, true)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean(key, c).apply() }
            }
        }

        bindSeek(R.id.sb_size, R.id.tv_size, "text_size", 12, 1) { "Text size: ${it}sp" }
        bindSeek(R.id.sb_opacity, R.id.tv_opacity, "opacity", 60, 1) { "Background opacity: $it%" }
        bindSeek(R.id.sb_interval, R.id.tv_interval, "interval", 1000, 250) { "Update interval: ${it}ms" }

        findViewById<Button>(R.id.btn_shizuku).setOnClickListener {
            try {
                when {
                    !Shizuku.pingBinder() -> {
                        toast("Shizuku is not running. Start it first.")
                        packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            ?.let { startActivity(it) }
                    }
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ->
                        toast("Shizuku permission already granted")
                    else -> Shizuku.requestPermission(100)
                }
            } catch (e: Throwable) {
                toast("Shizuku unavailable")
            }
        }
        findViewById<Button>(R.id.btn_overlay).setOnClickListener {
            if (Settings.canDrawOverlays(this)) toast("Overlay permission already granted")
            else startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        findViewById<Button>(R.id.btn_start).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) toast("Grant overlay permission first")
            else ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
        }
        findViewById<Button>(R.id.btn_stop).setOnClickListener {
            stopService(Intent(this, OverlayService::class.java))
        }
        findViewById<Button>(R.id.btn_lock).setOnClickListener {
            p.edit().putBoolean("locked", !p.getBoolean("locked", false)).apply()
            refresh()
        }

        Shizuku.addRequestPermissionResultListener(permListener)
        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addBinderDeadListener(deadListener)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permListener)
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeBinderDeadListener(deadListener)
        super.onDestroy()
    }

    private fun refresh() {
        val sz = try {
            when {
                !Shizuku.pingBinder() -> "not running"
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> "granted"
                else -> "running, permission not granted"
            }
        } catch (e: Throwable) {
            "unavailable"
        }
        val ov = if (Settings.canDrawOverlays(this)) "granted" else "not granted"
        findViewById<TextView>(R.id.tv_status).text = "Shizuku: $sz\nOverlay permission: $ov"
        findViewById<Button>(R.id.btn_lock).text =
            if (p.getBoolean("locked", false)) "Unlock" else "Lock"
    }

    private fun bindSeek(sbId: Int, tvId: Int, key: String, def: Int, step: Int, label: (Int) -> String) {
        val sb = findViewById<SeekBar>(sbId)
        val tv = findViewById<TextView>(tvId)
        val cur = p.getInt(key, def)
        sb.progress = cur / step
        tv.text = label(cur)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                val v = progress * step
                tv.text = label(v)
                if (fromUser) p.edit().putInt(key, v).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

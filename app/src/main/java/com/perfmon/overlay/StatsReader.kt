package com.perfmon.overlay

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.SystemClock
import rikka.shizuku.Shizuku
import kotlin.math.roundToInt

class StatsReader(private val ctx: Context) {

    data class Stats(
        val fps: Int?, val cpu: Int?, val freqMhz: Int?,
        val cpuTemp: Float?, val gpuTemp: Float?,
        val ramUsedMb: Long, val ramTotalMb: Long,
        val batPct: Int, val batTemp: Float, val shizuku: Boolean
    )

    private var prevTotal = 0L
    private var prevIdle = 0L
    private var gfxPkg: String? = null
    private var gfxFrames = 0L
    private var gfxTime = 0L

    fun shizukuReady(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Throwable) {
        false
    }

    // Shizuku.newProcess is private since API 13, so it is invoked via reflection.
    private val newProcess by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        ).apply { isAccessible = true }
    }

    private fun sh(cmd: String): String = try {
        val p = newProcess.invoke(null, arrayOf("sh", "-c", "($cmd) 2>/dev/null"), null, null) as Process
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (e: Throwable) {
        ""
    }

    fun read(wantFps: Boolean): Stats {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batPct = if (lvl >= 0 && scale > 0) lvl * 100 / scale else -1
        val batTemp = (b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f

        var fps: Int? = null
        var cpu: Int? = null
        var freq: Int? = null
        var ct: Float? = null
        var gt: Float? = null
        val sz = shizukuReady()
        if (sz) {
            var mode = ""
            var maxF = 0L
            for (line in sh(SCRIPT).lineSequence()) {
                if (line.startsWith("@")) {
                    mode = line.trim()
                    continue
                }
                when (mode) {
                    "@s" -> cpu = parseCpu(line) ?: cpu
                    "@f" -> {
                        val f = line.trim().toLongOrNull()
                        if (f != null && f > maxF) maxF = f
                    }
                    "@t" -> {
                        val p = line.split("|")
                        val type = p[0].lowercase()
                        val raw = p.getOrNull(1)?.trim()?.toFloatOrNull() ?: continue
                        val v = if (raw > 1000f) raw / 1000f else raw
                        if (v <= 0f || v > 150f) continue
                        if ("gpu" in type) {
                            gt = maxOf(gt ?: 0f, v)
                        } else if (CPU_KEYS.any { it in type }) {
                            ct = maxOf(ct ?: 0f, v)
                        }
                    }
                }
            }
            freq = if (maxF > 0) (maxF / 1000).toInt() else null
            if (wantFps) fps = readFps()
        }
        return Stats(
            fps, cpu, freq, ct, gt,
            (mi.totalMem - mi.availMem) / 1048576, mi.totalMem / 1048576,
            batPct, batTemp, sz
        )
    }

    private fun parseCpu(line: String): Int? {
        val n = line.trim().split(Regex("\\s+")).drop(1).take(8).mapNotNull { it.toLongOrNull() }
        if (n.size < 5) return null
        val total = n.sum()
        val idle = n[3] + n[4]
        val r = if (prevTotal > 0 && total > prevTotal) {
            (100L * ((total - prevTotal) - (idle - prevIdle)) / (total - prevTotal)).toInt().coerceIn(0, 100)
        } else null
        prevTotal = total
        prevIdle = idle
        return r
    }

    private fun readFps(): Int? {
        val top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n1")
        val pkg = Regex("u\\d+ ([\\w.]+)/").find(top)?.groupValues?.get(1) ?: return null

        // 1) SurfaceFlinger frame timestamps of the foreground app's layer
        val layers = sh("dumpsys SurfaceFlinger --list").lines().map { it.trim() }.filter { pkg in it }
        val layer = layers.firstOrNull { it.startsWith("SurfaceView") }
            ?: layers.firstOrNull { !it.contains("Background") && !it.contains("Bounds") }
        if (layer != null) {
            val ts = sh("dumpsys SurfaceFlinger --latency '$layer'").lines().drop(1)
                .mapNotNull { it.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() }
                .filter { it > 0 && it < Long.MAX_VALUE }
            if (ts.size > 2) {
                val w = ts.filter { it > ts.max() - 1_000_000_000L }
                val span = w.max() - w.min()
                return if (w.size > 1 && span > 0) ((w.size - 1) * 1e9 / span).roundToInt() else 0
            }
        }

        // 2) Fallback: delta of "Total frames rendered" from gfxinfo
        val n = Regex("rendered: (\\d+)").find(sh("dumpsys gfxinfo $pkg"))
            ?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val now = SystemClock.elapsedRealtime()
        val r = if (pkg == gfxPkg && now > gfxTime && n >= gfxFrames) {
            ((n - gfxFrames) * 1000 / (now - gfxTime)).toInt()
        } else null
        gfxPkg = pkg
        gfxFrames = n
        gfxTime = now
        return r
    }

    companion object {
        private val CPU_KEYS = listOf("cpu", "soc", "big", "little", "cluster", "tsens")
        private const val SCRIPT =
            "echo @s; head -n1 /proc/stat; echo @f; cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq; " +
                "echo @t; for z in /sys/class/thermal/thermal_zone*; do echo \"\$(cat \$z/type)|\$(cat \$z/temp)\"; done"
    }
}

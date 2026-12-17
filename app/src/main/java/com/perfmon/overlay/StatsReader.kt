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
        val batPct: Int, val batTemp: Float, val shizuku: Boolean,
        val gpuUsage: String = "N/A"
    )

    private var prevTotal = 0L
    private var prevIdle = 0L

    private var tsEnabled = false
    private var lastFpsAt = 0L
    private var cachedFps: Int? = null

    private var gpuPath: String? = null
    private var gpuRetryAt = 0L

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

    /** Call from the service's onDestroy: turns SurfaceFlinger time stats back off. */
    fun close() {
        if (!tsEnabled) return
        tsEnabled = false
        Thread { sh("dumpsys SurfaceFlinger --timestats -disable") }.start()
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
        var gpu = "N/A"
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
            gpu = readGpu()
        }
        return Stats(
            fps, cpu, freq, ct, gt,
            (mi.totalMem - mi.availMem) / 1048576, mi.totalMem / 1048576,
            batPct, batTemp, sz, gpu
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

    /** FPS via SurfaceFlinger timestats, polled at most once per second (-dump -clear => per-interval stats). */
    private fun readFps(): Int? {
        val now = SystemClock.elapsedRealtime()
        if (!tsEnabled) {
            sh("dumpsys SurfaceFlinger --timestats -clear -enable")
            tsEnabled = true
            lastFpsAt = SystemClock.elapsedRealtime()
            return null
        }
        if (now - lastFpsAt < 1000) return cachedFps

        val dump = sh("dumpsys SurfaceFlinger --timestats -dump -clear")
        lastFpsAt = SystemClock.elapsedRealtime()
        val top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n1")
        val pkg = Regex("u\\d+ ([\\w.]+)/").find(top)?.groupValues?.get(1)

        val layers = ArrayList<Triple<String, Long, Double>>() // layerName, totalFrames, averageFPS
        var name: String? = null
        var total = 0L
        var avg = 0.0
        fun flush() {
            name?.let { layers += Triple(it, total, avg) }
            name = null; total = 0L; avg = 0.0
        }
        for (l in dump.lineSequence()) {
            val m = KV.matchEntire(l.trim()) ?: continue
            val v = m.groupValues[2].trim()
            when (m.groupValues[1]) {
                "layerName" -> { flush(); name = v }
                "totalFrames" -> total = v.toLongOrNull() ?: 0L
                "averageFPS" -> avg = v.toDoubleOrNull() ?: 0.0
            }
        }
        flush()

        val live = layers.filter { it.second > 0 }
        val best = live.filter { pkg != null && pkg in it.first }
            .ifEmpty { live.filter { it.first.startsWith("SurfaceView") } }
            .maxByOrNull { it.second }
        cachedFps = best?.third?.roundToInt()
        return cachedFps
    }

    /** GPU load %, trying known sysfs nodes in order; "N/A" if all are missing or blocked by SELinux. */
    private fun readGpu(): String {
        gpuPath?.let { p ->
            val v = parseGpu(p, sh("cat $p"))
            if (v != null) return "$v%"
            gpuPath = null
        }
        val now = SystemClock.elapsedRealtime()
        if (now < gpuRetryAt) return "N/A"
        for (p in GPU_PATHS) {
            val v = parseGpu(p, sh("cat $p"))
            if (v != null) {
                gpuPath = p
                return "$v%"
            }
        }
        gpuRetryAt = now + 30_000
        return "N/A"
    }

    private fun parseGpu(path: String, out: String): Int? {
        val n = Regex("\\d+").findAll(out).mapNotNull { it.value.toLongOrNull() }.toList()
        if (n.isEmpty()) return null
        val v = if (path.endsWith("gpubusy")) {
            if (n.size < 2 || n[1] == 0L) return null
            n[0] * 100 / n[1]
        } else n[0]
        return v.toInt().coerceIn(0, 100)
    }

    companion object {
        private val CPU_KEYS = listOf("cpu", "soc", "big", "little", "cluster", "tsens")
        private val KV = Regex("(\\w+)\\s*=\\s*(.*)")
        private val GPU_PATHS = listOf(
            "/sys/module/ged/parameters/gpu_loading",
            "/sys/class/misc/mali0/device/utilisation",
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/devfreq/load"
        )
        private const val SCRIPT =
            "echo @s; head -n1 /proc/stat; echo @f; cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq; " +
                "echo @t; for z in /sys/class/thermal/thermal_zone*; do echo \"\$(cat \$z/type)|\$(cat \$z/temp)\"; done"
    }
}

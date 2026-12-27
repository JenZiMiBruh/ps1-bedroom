package com.ps1bedroom.room

import android.content.Context
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer

/**
 * Decides when to draw. The GL view only renders on request, and this asks at most:
 *  - the frame-rate cap (Balanced = 60, Battery saver = 30, or the user's 30 / 60 / 120 choice)
 *  - 30 fps after 12 s untouched and 20 fps after 2 minutes (the HTML's eco idle; 20 / 15 on Battery saver)
 *  - less when Android says the phone is getting warm (the native extra: real thermal status)
 * Nothing at all while the app is in the background.
 */
class FramePacer(context: Context, private val view: GLSurfaceView, private val app: App) : Choreographer.FrameCallback {
    @Volatile var baseCap = 60
    @Volatile var ecoIdle = false
    @Volatile var saver = false
    @Volatile var lastInteractMs = SystemClock.uptimeMillis()
    private var lastFrameNs = 0L
    private var prevVsyncNs = 0L
    private var vsyncNs = 16_666_667L
    private var running = false
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    @Volatile private var thermal = 0
    private val ctx = context
    private var thermalListener: Any? = null

    init {
        if (Build.VERSION.SDK_INT >= 29) {
            thermal = power.currentThermalStatus
            val l = PowerManager.OnThermalStatusChangedListener { s -> thermal = s; app.onThermal(s) }
            thermalListener = l
            power.addThermalStatusListener(l)
            app.onThermal(thermal)
        }
    }

    fun interacted() { lastInteractMs = SystemClock.uptimeMillis() }

    // Android's own Battery Saver counts as our battery-saver caps too
    @Volatile private var osSaver = power.isPowerSaveMode
    private val saverReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: android.content.Intent?) { osSaver = power.isPowerSaveMode }
    }
    init { context.registerReceiver(saverReceiver, android.content.IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)) }

    /** Tells the display how fast we actually draw, so a 90 / 120 Hz panel can drop to 60 or 30 Hz (a big battery win). */
    private var hintedCap = -1
    private fun hintFrameRate(cap: Int) {
        if (Build.VERSION.SDK_INT < 30 || cap == hintedCap) return
        val s = view.holder.surface
        if (s == null || !s.isValid) return
        hintedCap = cap
        try { s.setFrameRate(cap.toFloat(), android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) } catch (e: Exception) { }
    }

    fun currentCap(now: Long): Int {
        var cap = baseCap
        if (osSaver && saver) cap = minOf(cap, 30)
        if (ecoIdle) {
            val idle = now - lastInteractMs
            if (idle > 600_000) cap = minOf(cap, if (saver) 20 else 24)
            else if (idle > 180_000) cap = minOf(cap, if (saver) 24 else 30)
        }
        // Only back off on genuinely hot devices (SEVERE / CRITICAL), not normal warm operation (LIGHT / MODERATE)
        if (Build.VERSION.SDK_INT >= 29) {
            when {
                thermal >= PowerManager.THERMAL_STATUS_CRITICAL -> cap = minOf(cap, 24)
                thermal >= PowerManager.THERMAL_STATUS_SEVERE -> cap = minOf(cap, 30)
            }
        }
        return cap
    }

    fun start() { hintedCap = -1; lastFrameNs = 0L; if (!running) { running = true; Choreographer.getInstance().postFrameCallback(this) } }
    fun stop() { running = false; Choreographer.getInstance().removeFrameCallback(this) }

    /** Unhooks the system listeners so a recreated activity doesn't leak the old one. */
    fun release() {
        stop()
        try { ctx.unregisterReceiver(saverReceiver) } catch (e: Exception) { }
        if (Build.VERSION.SDK_INT >= 29) (thermalListener as? PowerManager.OnThermalStatusChangedListener)?.let { power.removeThermalStatusListener(it) }
        thermalListener = null
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        val cap = currentCap(now)
        hintFrameRate(cap)
        val intervalNs = 1_000_000_000L / maxOf(1, cap)
        // Measure the panel's real vsync period and allow half a vsync of slack. (A fixed 5 ms slack turned a 60 cap
        // into 45 fps on 90 Hz panels: 11.1 ms vsyncs never cleared 16.7 - 5 ms, so every other frame was skipped.)
        if (prevVsyncNs != 0L) { val d = frameTimeNanos - prevVsyncNs; if (d in 4_000_000L..40_000_000L) vsyncNs += (d - vsyncNs) / 8 }
        prevVsyncNs = frameTimeNanos
        if (frameTimeNanos - lastFrameNs >= intervalNs - vsyncNs / 2) {
            lastFrameNs = frameTimeNanos
            view.requestRender()
        }
        Choreographer.getInstance().postFrameCallback(this)
    }
}

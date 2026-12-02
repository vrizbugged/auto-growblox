package com.autogrowblox.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CopyOnWriteArraySet

class HoldMacroAccessibilityService : AccessibilityService() {

    interface StateListener {
        fun onHoldStateChanged(connected: Boolean, holding: Boolean, activeMacroId: Int?)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var holding = false

    @Volatile
    private var currentMacroId: Int? = null

    @Volatile
    private var lastStopFromCancelAtMs: Long = 0L

    @Volatile
    private var lastCancelledMacroId: Int? = null

    private var sessionId = 0L
    private var consumedVolumeDownPress = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        notifyStateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event listening needed; this service only dispatches hold gestures.
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && holding) {
                consumedVolumeDownPress = true
                stopHold()
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && consumedVolumeDownPress) {
                consumedVolumeDownPress = false
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        stopHold()
    }

    override fun onDestroy() {
        stopHold()
        if (instance === this) {
            instance = null
        }
        notifyStateChanged()
        super.onDestroy()
    }

    fun isHolding(): Boolean = holding

    fun getActiveMacroId(): Int? = if (holding) currentMacroId else null

    fun wasRecentlyCancelled(windowMs: Long = 1200L, macroId: Int? = null): Boolean {
        val recent = SystemClock.uptimeMillis() - lastStopFromCancelAtMs < windowMs
        if (!recent) return false
        return macroId == null || lastCancelledMacroId == macroId
    }

    fun startHold(macroId: Int, points: List<PointF>): Boolean {
        if (points.isEmpty()) return false

        val maxStrokes = GestureDescription.getMaxStrokeCount().coerceAtLeast(1)
        val clamped = clampPoints(points.take(maxStrokes))

        sessionId++
        val thisSession = sessionId
        holding = true
        currentMacroId = macroId

        val ok = dispatchFreshHold(thisSession, clamped)
        if (!ok) {
            holding = false
            currentMacroId = null
        }
        notifyStateChanged()
        return ok
    }

    fun stopHold() {
        val wasHolding = holding
        holding = false
        currentMacroId = null
        // Do NOT increment sessionId here so the active short (200ms) slice finishes its
        // onCompleted callback and cleanly lifts all held fingers via continueStroke(..., false).
        if (wasHolding) {
            notifyStateChanged()
        }
    }

    private fun dispatchFreshHold(thisSession: Long, points: List<PointF>): Boolean {
        val strokes = points.map { pt ->
            val path = Path().apply { moveTo(pt.x, pt.y) }
            GestureDescription.StrokeDescription(path, 0L, SLICE_DURATION_MS, true)
        }
        return dispatchStrokes(thisSession, points, strokes)
    }

    private fun dispatchStrokes(
        thisSession: Long,
        points: List<PointF>,
        strokes: List<GestureDescription.StrokeDescription>
    ): Boolean {
        val builder = GestureDescription.Builder()
        for (stroke in strokes) {
            builder.addStroke(stroke)
        }
        val gesture = builder.build()

        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (sessionId != thisSession) return

                if (!holding) {
                    // Cleanly lift every held pointer without injecting any extra ACTION_DOWN tap.
                    val liftBuilder = GestureDescription.Builder()
                    for ((prevStroke, pt) in strokes.zip(points)) {
                        val path = Path().apply { moveTo(pt.x, pt.y) }
                        liftBuilder.addStroke(
                            prevStroke.continueStroke(path, 0L, RELEASE_LIFT_MS, false)
                        )
                    }
                    dispatchGesture(liftBuilder.build(), null, mainHandler)
                    return
                }

                // Continue each active pointer seamlessly without lifting (willContinue = true).
                val continued = strokes.zip(points).map { (prevStroke, pt) ->
                    val path = Path().apply { moveTo(pt.x, pt.y) }
                    prevStroke.continueStroke(path, 0L, SLICE_DURATION_MS, true)
                }
                val continuedOk = dispatchStrokes(thisSession, points, continued)
                if (!continuedOk) {
                    stopHold()
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (sessionId != thisSession) return
                if (holding) {
                    lastStopFromCancelAtMs = SystemClock.uptimeMillis()
                    lastCancelledMacroId = currentMacroId
                    stopHold()
                }
            }
        }, mainHandler)
    }

    private fun clampPoints(points: List<PointF>): List<PointF> {
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - 1).coerceAtLeast(1).toFloat()
        val maxY = (dm.heightPixels - 1).coerceAtLeast(1).toFloat()
        return points.map { PointF(it.x.coerceIn(1f, maxX), it.y.coerceIn(1f, maxY)) }
    }

    companion object {
        private const val SLICE_DURATION_MS = 200L
        private const val RELEASE_LIFT_MS = 10L

        @Volatile
        var instance: HoldMacroAccessibilityService? = null
            private set

        private val listeners = CopyOnWriteArraySet<StateListener>()

        fun isConnected(): Boolean = instance != null

        fun addListener(listener: StateListener) {
            listeners.add(listener)
            val svc = instance
            listener.onHoldStateChanged(
                connected = svc != null,
                holding = svc?.isHolding() == true,
                activeMacroId = svc?.getActiveMacroId()
            )
        }

        fun removeListener(listener: StateListener) {
            listeners.remove(listener)
        }

        private fun notifyStateChanged() {
            val svc = instance
            val connected = svc != null
            val holding = svc?.isHolding() == true
            val macroId = svc?.getActiveMacroId()
            for (listener in listeners) {
                listener.onHoldStateChanged(connected, holding, macroId)
            }
        }
    }
}

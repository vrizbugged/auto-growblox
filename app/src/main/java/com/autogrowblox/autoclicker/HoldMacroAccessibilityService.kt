package com.autogrowblox.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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

    private var sessionId = 0L
    private var activePoints: List<PointF> = emptyList()
    private var gestureInFlight = false
    private var pendingReleaseRunnable: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        notifyStateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event listening needed; this service only dispatches hold gestures.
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

    fun wasRecentlyCancelled(windowMs: Long = 650L): Boolean {
        return SystemClock.uptimeMillis() - lastStopFromCancelAtMs < windowMs
    }

    fun startHold(macroId: Int, points: List<PointF>): Boolean {
        if (points.isEmpty()) return false

        val maxStrokes = GestureDescription.getMaxStrokeCount().coerceAtLeast(1)
        val clamped = clampPoints(points.take(maxStrokes))

        cancelPendingRelease()
        sessionId++
        val thisSession = sessionId
        holding = true
        currentMacroId = macroId
        activePoints = clamped

        val ok = dispatchFreshHold(thisSession, clamped)
        if (!ok) {
            holding = false
            currentMacroId = null
            activePoints = emptyList()
        }
        notifyStateChanged()
        return ok
    }

    fun stopHold(fromCancel: Boolean = false) {
        val wasHolding = holding || gestureInFlight
        cancelPendingRelease()
        sessionId++
        holding = false
        currentMacroId = null

        val releasePoints = activePoints
        activePoints = emptyList()
        val hadInFlight = gestureInFlight
        gestureInFlight = false

        // Dispatch a short non-continuing tap across ALL previously held points so Android cancels
        // any open multi-touch hold and games like Roblox receive a clean ACTION_UP for every button.
        if (releasePoints.isNotEmpty() && (hadInFlight || fromCancel)) {
            if (fromCancel) {
                val releaseTask = Runnable {
                    if (!holding) {
                        dispatchCleanRelease(releasePoints)
                    }
                }
                pendingReleaseRunnable = releaseTask
                mainHandler.postDelayed(releaseTask, RELEASE_AFTER_CANCEL_DELAY_MS)
            } else {
                dispatchCleanRelease(releasePoints)
            }
        }

        if (wasHolding) {
            notifyStateChanged()
        }
    }

    private fun cancelPendingRelease() {
        pendingReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReleaseRunnable = null
    }

    private fun dispatchCleanRelease(points: List<PointF>) {
        if (points.isEmpty()) return
        val builder = GestureDescription.Builder()
        for (p in points) {
            val path = Path().apply { moveTo(p.x, p.y) }
            builder.addStroke(GestureDescription.StrokeDescription(path, 0L, RELEASE_TAP_MS, false))
        }
        dispatchGesture(builder.build(), null, mainHandler)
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
        gestureInFlight = true

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                gestureInFlight = false
                if (!holding || sessionId != thisSession) return

                // Continue each active pointer seamlessly without lifting (willContinue = true).
                val continued = strokes.zip(points).map { (prevStroke, pt) ->
                    val path = Path().apply { moveTo(pt.x, pt.y) }
                    prevStroke.continueStroke(path, 0L, SLICE_DURATION_MS, true)
                }
                val continuedOk = dispatchStrokes(thisSession, points, continued)
                if (!continuedOk) {
                    stopHold(fromCancel = false)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                gestureInFlight = false
                if (!holding || sessionId != thisSession) return

                // Android cancels accessibility gestures when the user physically touches the screen.
                // Stop cleanly instead of fighting the user's Pause/Stop tap.
                lastStopFromCancelAtMs = SystemClock.uptimeMillis()
                stopHold(fromCancel = true)
            }
        }, mainHandler)

        if (!dispatched) {
            gestureInFlight = false
        }
        return dispatched
    }

    private fun clampPoints(points: List<PointF>): List<PointF> {
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - 1).coerceAtLeast(1).toFloat()
        val maxY = (dm.heightPixels - 1).coerceAtLeast(1).toFloat()
        return points.map { PointF(it.x.coerceIn(1f, maxX), it.y.coerceIn(1f, maxY)) }
    }

    companion object {
        private const val SLICE_DURATION_MS = 10_000L
        private const val RELEASE_TAP_MS = 25L
        private const val RELEASE_AFTER_CANCEL_DELAY_MS = 160L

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

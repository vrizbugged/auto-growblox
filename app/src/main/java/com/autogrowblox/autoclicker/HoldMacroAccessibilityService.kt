package com.autogrowblox.autoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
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

    private var sessionId = 0L
    private var activePoints: List<PointF> = emptyList()
    private var gestureInFlight = false

    private val resumeRunnable = Runnable {
        if (holding && activePoints.isNotEmpty()) {
            dispatchFreshHold(sessionId, activePoints)
        }
    }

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

    fun startHold(macroId: Int, points: List<PointF>): Boolean {
        if (points.isEmpty()) return false

        val maxStrokes = GestureDescription.getMaxStrokeCount().coerceAtLeast(1)
        val clamped = clampPoints(points.take(maxStrokes))

        mainHandler.removeCallbacks(resumeRunnable)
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

    fun stopHold() {
        val wasHolding = holding || gestureInFlight
        mainHandler.removeCallbacks(resumeRunnable)
        sessionId++
        holding = false
        currentMacroId = null

        val releasePoints = activePoints
        activePoints = emptyList()

        // If a multi-second slice is still in-flight, dispatch a 1ms tap at the first held point
        // so Android cancels the ongoing hold immediately and lifts all pointers.
        if (gestureInFlight && releasePoints.isNotEmpty()) {
            gestureInFlight = false
            val p = releasePoints.first()
            val path = Path().apply { moveTo(p.x, p.y) }
            val releaseStroke = GestureDescription.StrokeDescription(path, 0L, 1L, false)
            val gesture = GestureDescription.Builder().addStroke(releaseStroke).build()
            dispatchGesture(gesture, null, mainHandler)
        }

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
                    mainHandler.postDelayed(resumeRunnable, RESUME_DELAY_MS)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                gestureInFlight = false
                if (!holding || sessionId != thisSession) return

                // Android cancels accessibility gestures when the user physically touches the screen.
                // Delay briefly so an intentional tap on the Stop button cancels resumeRunnable cleanly.
                mainHandler.removeCallbacks(resumeRunnable)
                mainHandler.postDelayed(resumeRunnable, RESUME_DELAY_MS)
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
        private const val RESUME_DELAY_MS = 350L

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

package com.autogrowblox.autoclicker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.roundToInt

class FloatingHudService : Service(), HoldMacroAccessibilityService.StateListener {

    private lateinit var windowManager: WindowManager
    private lateinit var setup: AppSetup

    private lateinit var hudView: View
    private lateinit var hudParams: WindowManager.LayoutParams

    private lateinit var panelExpanded: View
    private lateinit var panelMinimized: View
    private lateinit var hudDragHandle: View
    private lateinit var btnSaveHud: TextView
    private lateinit var btnHideHud: TextView
    private lateinit var btnCloseOverlay: View
    private lateinit var btnAddTarget: View
    private lateinit var btnAddMacro: View
    private lateinit var targetChipsContainer: LinearLayout
    private lateinit var macroListSection: View
    private lateinit var macroListContainer: LinearLayout
    private lateinit var macroEditorSection: View
    private lateinit var etMacroName: EditText
    private lateinit var editorTargetToggles: LinearLayout
    private lateinit var btnDeleteMacro: View
    private lateinit var btnCancelMacroEdit: View
    private lateinit var btnApplyMacroEdit: View
    private lateinit var btnToggleHold: TextView
    private lateinit var tvAccessibilityHint: TextView
    private lateinit var btnMiniMacro1: TextView
    private lateinit var btnMiniMacro2: TextView
    private lateinit var btnMiniToggleHold: TextView
    private lateinit var btnShowHud: TextView

    private val targetOverlays = linkedMapOf<Int, TargetOverlayHolder>()

    private var isHudHidden = false
    private var editingMacroId: Int? = null
    private val editingSelectedButtonIds = linkedSetOf<Int>()

    private var overlayToScreenOffsetX = 0f
    private var overlayToScreenOffsetY = 0f

    private var targetSizePx = 0
    private var touchSlop = 12

    private data class TargetOverlayHolder(
        val buttonId: Int,
        val view: TextView,
        val params: WindowManager.LayoutParams
    )

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        targetSizePx = dpToPx(48)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        createNotificationChannel()
        startForegroundCompat()

        val (w, h) = getDisplaySize()
        setup = MacroStorage.load(this, w, h)

        initHudOverlay()
        rebuildTargetOverlays()
        renderHud()

        HoldMacroAccessibilityService.addListener(this)
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                HoldMacroAccessibilityService.instance?.stopHold()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_SETUP -> {
                HoldMacroAccessibilityService.instance?.stopHold()
                val (w, h) = getDisplaySize()
                setup = MacroStorage.load(this, w, h)
                closeMacroEditor()
                rebuildTargetOverlays()
                renderHud()
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (w, h) = getDisplaySize()
        val half = targetSizePx / 2f
        val maxParamX = (w - targetSizePx).coerceAtLeast(0)
        val maxParamY = (h - targetSizePx).coerceAtLeast(0)
        for (btn in setup.buttons) {
            targetOverlays[btn.id]?.let { holder ->
                holder.params.x = (btn.x - half).roundToInt().coerceIn(0, maxParamX)
                holder.params.y = (btn.y - half).roundToInt().coerceIn(0, maxParamY)
                if (holder.view.isAttachedToWindow) {
                    windowManager.updateViewLayout(holder.view, holder.params)
                }
            }
        }
        hudParams.x = hudParams.x.coerceIn(0, (w - dpToPx(100)).coerceAtLeast(0))
        hudParams.y = hudParams.y.coerceIn(0, (h - dpToPx(60)).coerceAtLeast(0))
        if (hudView.isAttachedToWindow) {
            windowManager.updateViewLayout(hudView, hudParams)
        }
    }

    override fun onDestroy() {
        isRunning = false
        HoldMacroAccessibilityService.removeListener(this)
        HoldMacroAccessibilityService.instance?.stopHold()
        removeAllTargetOverlays()
        if (::hudView.isInitialized && hudView.isAttachedToWindow) {
            windowManager.removeView(hudView)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onHoldStateChanged(connected: Boolean, holding: Boolean, activeMacroId: Int?) {
        if (!::hudView.isInitialized) return
        hudView.post {
            updateHoldStatusUi(connected, holding, activeMacroId)
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Auto Growblox Floating HUD",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the floating macro controller active over games"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingHudService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Auto Growblox HUD Active")
            .setContentText("Tap to open setup or stop the floating controller")
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop HUD", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun initHudOverlay() {
        hudView = LayoutInflater.from(this).inflate(R.layout.overlay_hud, null)

        panelExpanded = hudView.findViewById(R.id.panelExpanded)
        panelMinimized = hudView.findViewById(R.id.panelMinimized)
        hudDragHandle = hudView.findViewById(R.id.hudDragHandle)
        btnSaveHud = hudView.findViewById(R.id.btnSaveHud)
        btnHideHud = hudView.findViewById(R.id.btnHideHud)
        btnCloseOverlay = hudView.findViewById(R.id.btnCloseOverlay)
        btnAddTarget = hudView.findViewById(R.id.btnAddTarget)
        btnAddMacro = hudView.findViewById(R.id.btnAddMacro)
        targetChipsContainer = hudView.findViewById(R.id.targetChipsContainer)
        macroListSection = hudView.findViewById(R.id.macroListSection)
        macroListContainer = hudView.findViewById(R.id.macroListContainer)
        macroEditorSection = hudView.findViewById(R.id.macroEditorSection)
        etMacroName = hudView.findViewById(R.id.etMacroName)
        editorTargetToggles = hudView.findViewById(R.id.editorTargetToggles)
        btnDeleteMacro = hudView.findViewById(R.id.btnDeleteMacro)
        btnCancelMacroEdit = hudView.findViewById(R.id.btnCancelMacroEdit)
        btnApplyMacroEdit = hudView.findViewById(R.id.btnApplyMacroEdit)
        btnToggleHold = hudView.findViewById(R.id.btnToggleHold)
        tvAccessibilityHint = hudView.findViewById(R.id.tvAccessibilityHint)
        btnMiniMacro1 = hudView.findViewById(R.id.btnMiniMacro1)
        btnMiniMacro2 = hudView.findViewById(R.id.btnMiniMacro2)
        btnMiniToggleHold = hudView.findViewById(R.id.btnMiniToggleHold)
        btnShowHud = hudView.findViewById(R.id.btnShowHud)

        hudParams = createOverlayParams(
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            x = dpToPx(16),
            y = dpToPx(56),
            focusable = false
        )

        attachHudDragListener(hudDragHandle)
        attachDragOrClick(btnShowHud) { setHudHidden(false) }
        attachMiniMacroShortcutListener(btnMiniMacro1, macroIndex = 0)
        attachMiniMacroShortcutListener(btnMiniMacro2, macroIndex = 1)
        attachHoldButtonTouchListener(btnMiniToggleHold, allowDrag = true)

        btnSaveHud.setOnClickListener {
            saveSetup()
            Toast.makeText(this, "Saved layout & macros", Toast.LENGTH_SHORT).show()
        }
        btnHideHud.setOnClickListener { setHudHidden(true) }
        btnCloseOverlay.setOnClickListener {
            saveSetup()
            HoldMacroAccessibilityService.instance?.stopHold()
            stopSelf()
        }

        btnAddTarget.setOnClickListener { addNewTargetButton() }
        btnAddMacro.setOnClickListener { addNewMacro() }

        btnCancelMacroEdit.setOnClickListener { closeMacroEditor() }
        btnApplyMacroEdit.setOnClickListener { applyMacroEditorChanges() }
        btnDeleteMacro.setOnClickListener { deleteEditingMacro() }
        attachHoldButtonTouchListener(btnToggleHold, allowDrag = false)

        windowManager.addView(hudView, hudParams)
    }

    private fun attachHudDragListener(view: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = hudParams.x
                    startY = hudParams.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    moveHudBy(
                        startX + (event.rawX - downRawX).roundToInt(),
                        startY + (event.rawY - downRawY).roundToInt()
                    )
                    true
                }
                else -> false
            }
        }
    }

    private fun attachMiniMacroShortcutListener(view: View, macroIndex: Int) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var blockStartOnThisTap = false

        view.setOnTouchListener { _, event ->
            val targetMacro = setup.macros.getOrNull(macroIndex)
            val svc = HoldMacroAccessibilityService.instance
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = hudParams.x
                    startY = hudParams.y
                    moved = false

                    val targetId = targetMacro?.id
                    val isHoldingThis = svc != null && svc.isHolding() && svc.getActiveMacroId() == targetId
                    val recentlyCancelledThis = svc != null && targetId != null &&
                        svc.wasRecentlyCancelled(macroId = targetId)
                    blockStartOnThisTap = isHoldingThis || recentlyCancelledThis
                    if (isHoldingThis) {
                        svc?.stopHold()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        moveHudBy(startX + dx.roundToInt(), startY + dy.roundToInt())
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && !blockStartOnThisTap && targetMacro != null) {
                        val targetId = targetMacro.id
                        val isHoldingThis = svc != null && svc.isHolding() && svc.getActiveMacroId() == targetId
                        val recentlyCancelledThis = svc != null && svc.wasRecentlyCancelled(macroId = targetId)
                        if (!isHoldingThis && !recentlyCancelledThis) {
                            if (svc == null) {
                                Toast.makeText(
                                    this,
                                    "Enable Accessibility Service in Auto Growblox first",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                setup.selectedMacroId = targetId
                                saveSetup()
                                renderHud()
                                startMacroHold(targetMacro)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    blockStartOnThisTap = true
                    false
                }
                else -> false
            }
        }
    }

    private fun attachHoldButtonTouchListener(view: View, allowDrag: Boolean) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var blockStartOnThisTap = false

        view.setOnTouchListener { _, event ->
            val svc = HoldMacroAccessibilityService.instance
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = hudParams.x
                    startY = hudParams.y
                    moved = false
                    blockStartOnThisTap = svc != null && (svc.isHolding() || svc.wasRecentlyCancelled())
                    if (svc != null && svc.isHolding()) {
                        // Stop immediately on finger-down so Stop/Pause never fights ACTION_UP.
                        svc.stopHold()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (allowDrag) {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            moved = true
                        }
                        if (moved) {
                            moveHudBy(startX + dx.roundToInt(), startY + dy.roundToInt())
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // Never restart if this tap just stopped/cancelled an active hold.
                    if (!moved && !blockStartOnThisTap && svc?.isHolding() != true && svc?.wasRecentlyCancelled() != true) {
                        startSelectedOrShowError()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    blockStartOnThisTap = true
                    false
                }
                else -> false
            }
        }
    }

    private fun attachDragOrClick(view: View, onClick: () -> Unit) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = hudParams.x
                    startY = hudParams.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        moveHudBy(startX + dx.roundToInt(), startY + dy.roundToInt())
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun moveHudBy(newX: Int, newY: Int) {
        val (w, h) = getDisplaySize()
        hudParams.x = newX.coerceIn(0, (w - dpToPx(64)).coerceAtLeast(0))
        hudParams.y = newY.coerceIn(0, (h - dpToPx(40)).coerceAtLeast(0))
        if (hudView.isAttachedToWindow) {
            windowManager.updateViewLayout(hudView, hudParams)
        }
    }

    private fun setHudHidden(hidden: Boolean) {
        if (isHudHidden == hidden) return
        isHudHidden = hidden
        if (hidden) {
            closeMacroEditor()
            updateOverlayScreenOffsetFromVisibleTargets()
            removeAllTargetOverlays()
            panelExpanded.visibility = View.GONE
            panelMinimized.visibility = View.VISIBLE
        } else {
            panelMinimized.visibility = View.GONE
            panelExpanded.visibility = View.VISIBLE
            rebuildTargetOverlays()
        }
    }

    private fun rebuildTargetOverlays() {
        removeAllTargetOverlays()
        if (isHudHidden) return

        val (w, h) = getDisplaySize()
        val maxParamX = (w - targetSizePx).coerceAtLeast(0)
        val maxParamY = (h - targetSizePx).coerceAtLeast(0)
        val selectedIds = getSelectedMacro()?.buttonIds?.toSet() ?: emptySet()
        val half = targetSizePx / 2f

        for (btn in setup.buttons) {
            val view = TextView(this).apply {
                text = btn.label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(
                    if (btn.id in selectedIds) R.drawable.bg_target_active else R.drawable.bg_target_idle
                )
            }

            val params = createOverlayParams(
                width = targetSizePx,
                height = targetSizePx,
                x = (btn.x - half).roundToInt().coerceIn(0, maxParamX),
                y = (btn.y - half).roundToInt().coerceIn(0, maxParamY),
                focusable = false
            )

            attachTargetDragListener(btn, view, params)
            windowManager.addView(view, params)
            targetOverlays[btn.id] = TargetOverlayHolder(btn.id, view, params)
        }
    }

    private fun removeAllTargetOverlays() {
        for (holder in targetOverlays.values) {
            if (holder.view.isAttachedToWindow) {
                windowManager.removeView(holder.view)
            }
        }
        targetOverlays.clear()
    }

    private fun attachTargetDragListener(
        btn: TargetButton,
        view: TextView,
        params: WindowManager.LayoutParams
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startParamX = 0
        var startParamY = 0

        view.setOnTouchListener { _, event ->
            if (isHudHidden) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startParamX = params.x
                    startParamY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (w, h) = getDisplaySize()
                    val maxX = (w - targetSizePx).coerceAtLeast(0)
                    val maxY = (h - targetSizePx).coerceAtLeast(0)
                    params.x = (startParamX + (event.rawX - downRawX).roundToInt()).coerceIn(0, maxX)
                    params.y = (startParamY + (event.rawY - downRawY).roundToInt()).coerceIn(0, maxY)
                    windowManager.updateViewLayout(view, params)

                    val half = targetSizePx / 2f
                    btn.x = params.x + half
                    btn.y = params.y + half
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    updateOverlayScreenOffsetFromView(view, params)
                    saveSetup()
                    true
                }
                else -> false
            }
        }
    }

    private fun updateOverlayScreenOffsetFromVisibleTargets() {
        val first = targetOverlays.values.firstOrNull() ?: return
        updateOverlayScreenOffsetFromView(first.view, first.params)
    }

    private fun updateOverlayScreenOffsetFromView(view: View, params: WindowManager.LayoutParams) {
        if (!view.isAttachedToWindow || view.width == 0) return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        overlayToScreenOffsetX = (loc[0] - params.x).toFloat()
        overlayToScreenOffsetY = (loc[1] - params.y).toFloat()
    }

    private fun addNewTargetButton() {
        val (w, h) = getDisplaySize()
        val id = setup.nextButtonId++
        val offset = ((setup.buttons.size % 5) - 2) * dpToPx(28)
        val btn = TargetButton(
            id = id,
            label = id.toString(),
            x = (w / 2f + offset).coerceIn(targetSizePx.toFloat(), (w - targetSizePx).toFloat()),
            y = (h / 2f + offset).coerceIn(targetSizePx.toFloat(), (h - targetSizePx).toFloat())
        )
        setup.buttons.add(btn)
        saveSetup()
        rebuildTargetOverlays()
        renderHud()
    }

    private fun removeTargetButton(buttonId: Int) {
        if (HoldMacroAccessibilityService.instance?.isHolding() == true) {
            HoldMacroAccessibilityService.instance?.stopHold()
        }
        setup.buttons.removeAll { it.id == buttonId }
        for (macro in setup.macros) {
            macro.buttonIds.removeAll { it == buttonId }
        }
        editingSelectedButtonIds.remove(buttonId)
        saveSetup()
        rebuildTargetOverlays()
        renderHud()
    }

    private fun addNewMacro() {
        val id = setup.nextMacroId++
        val macro = MacroConfig(
            id = id,
            name = "Macro $id",
            buttonIds = mutableListOf()
        )
        setup.macros.add(macro)
        setup.selectedMacroId = id
        saveSetup()
        openMacroEditor(macro)
    }

    private fun openMacroEditor(macro: MacroConfig) {
        editingMacroId = macro.id
        editingSelectedButtonIds.clear()
        editingSelectedButtonIds.addAll(macro.buttonIds)

        etMacroName.setText(macro.name)
        etMacroName.setSelection(macro.name.length)
        setHudFocusable(true)

        macroListSection.visibility = View.GONE
        macroEditorSection.visibility = View.VISIBLE
        renderEditorTargetToggles()
    }

    private fun closeMacroEditor() {
        if (editingMacroId == null && macroEditorSection.visibility != View.VISIBLE) return
        editingMacroId = null
        editingSelectedButtonIds.clear()
        macroEditorSection.visibility = View.GONE
        macroListSection.visibility = View.VISIBLE
        setHudFocusable(false)
        renderHud()
    }

    private fun applyMacroEditorChanges() {
        val macroId = editingMacroId ?: return
        val macro = setup.macros.find { it.id == macroId } ?: return
        val newName = etMacroName.text.toString().trim()
        macro.name = if (newName.isNotEmpty()) newName else "Macro ${macro.id}"
        macro.buttonIds.clear()
        macro.buttonIds.addAll(
            setup.buttons.map { it.id }.filter { it in editingSelectedButtonIds }
        )
        setup.selectedMacroId = macro.id
        saveSetup()
        closeMacroEditor()
        refreshTargetHighlights()
    }

    private fun deleteEditingMacro() {
        val macroId = editingMacroId ?: return
        if (HoldMacroAccessibilityService.instance?.getActiveMacroId() == macroId) {
            HoldMacroAccessibilityService.instance?.stopHold()
        }
        setup.macros.removeAll { it.id == macroId }
        if (setup.selectedMacroId == macroId) {
            setup.selectedMacroId = setup.macros.firstOrNull()?.id
        }
        saveSetup()
        closeMacroEditor()
        refreshTargetHighlights()
    }

    private fun setHudFocusable(focusable: Boolean) {
        val baseFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
        val desiredFlags = if (focusable) {
            baseFlags
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (hudParams.flags != desiredFlags) {
            hudParams.flags = desiredFlags
            if (hudView.isAttachedToWindow) {
                windowManager.updateViewLayout(hudView, hudParams)
            }
        }
    }

    private fun renderHud() {
        renderTargetChips()
        renderMacroList()
        if (editingMacroId != null) {
            renderEditorTargetToggles()
        }
        refreshTargetHighlights()
        val svc = HoldMacroAccessibilityService.instance
        updateHoldStatusUi(
            connected = svc != null,
            holding = svc?.isHolding() == true,
            activeMacroId = svc?.getActiveMacroId()
        )
    }

    private fun renderTargetChips() {
        targetChipsContainer.removeAllViews()
        if (setup.buttons.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No targets yet — tap + Target"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11f
            }
            targetChipsContainer.addView(empty)
            return
        }

        val selectedIds = getSelectedMacro()?.buttonIds?.toSet() ?: emptySet()
        for (btn in setup.buttons) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(
                    if (btn.id in selectedIds) R.drawable.bg_macro_selected else R.drawable.bg_macro_normal
                )
                setPadding(dpToPx(7), dpToPx(3), dpToPx(6), dpToPx(3))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPx(5)
            }

            val labelTv = TextView(this).apply {
                text = "T${btn.label}"
                setTextColor(
                    if (btn.id in selectedIds) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B")
                )
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val delTv = TextView(this).apply {
                text = " ×"
                setTextColor(Color.parseColor("#EF4444"))
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setOnClickListener { removeTargetButton(btn.id) }
            }
            chip.addView(labelTv)
            chip.addView(delTv)
            targetChipsContainer.addView(chip, lp)
        }
    }

    private fun renderMacroList() {
        macroListContainer.removeAllViews()
        if (setup.macros.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No macros yet — tap + Macro to create one"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11f
                setPadding(dpToPx(4), dpToPx(8), dpToPx(4), dpToPx(8))
            }
            macroListContainer.addView(empty)
            return
        }

        val buttonMap = setup.buttons.associateBy { it.id }
        for (macro in setup.macros) {
            val isSelected = macro.id == setup.selectedMacroId
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(
                    if (isSelected) R.drawable.bg_macro_selected else R.drawable.bg_macro_normal
                )
                setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
                setOnClickListener { onMacroPicked(macro) }
            }
            val rowLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpToPx(5)
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val textColLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

            val nameTv = TextView(this).apply {
                text = if (isSelected) "● ${macro.name}" else "○ ${macro.name}"
                setTextColor(if (isSelected) Color.parseColor("#22C55E") else Color.parseColor("#F8FAFC"))
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
            }

            val labels = macro.buttonIds.mapNotNull { buttonMap[it]?.label }
            val subTv = TextView(this).apply {
                text = if (labels.isEmpty()) "No targets assigned" else "Hold together: ${labels.joinToString(" + ")}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 10f
                maxLines = 1
            }

            textCol.addView(nameTv)
            textCol.addView(subTv)

            val editBtn = TextView(this).apply {
                text = "Edit"
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dpToPx(8), dpToPx(4), dpToPx(4), dpToPx(4))
                setOnClickListener { openMacroEditor(macro) }
            }

            row.addView(textCol, textColLp)
            row.addView(editBtn)
            macroListContainer.addView(row, rowLp)
        }
    }

    private fun renderEditorTargetToggles() {
        editorTargetToggles.removeAllViews()
        if (setup.buttons.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Add a target button first (+ Target)"
                setTextColor(Color.parseColor("#F59E0B"))
                textSize = 11f
            }
            editorTargetToggles.addView(tv)
            return
        }

        for (btn in setup.buttons) {
            val checked = btn.id in editingSelectedButtonIds
            val chip = TextView(this).apply {
                text = if (checked) "✓ T${btn.label}" else "T${btn.label}"
                setTextColor(if (checked) Color.parseColor("#22C55E") else Color.parseColor("#CBD5E1"))
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(
                    if (checked) R.drawable.bg_macro_selected else R.drawable.bg_macro_normal
                )
                setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5))
                setOnClickListener {
                    if (btn.id in editingSelectedButtonIds) {
                        editingSelectedButtonIds.remove(btn.id)
                    } else {
                        editingSelectedButtonIds.add(btn.id)
                    }
                    renderEditorTargetToggles()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPx(6)
            }
            editorTargetToggles.addView(chip, lp)
        }
    }

    private fun refreshTargetHighlights() {
        val selectedIds = getSelectedMacro()?.buttonIds?.toSet() ?: emptySet()
        for ((id, holder) in targetOverlays) {
            holder.view.setBackgroundResource(
                if (id in selectedIds) R.drawable.bg_target_active else R.drawable.bg_target_idle
            )
        }
    }

    private fun onMacroPicked(macro: MacroConfig) {
        setup.selectedMacroId = macro.id
        saveSetup()
        renderHud()

        val svc = HoldMacroAccessibilityService.instance
        if (svc != null && svc.isHolding() && svc.getActiveMacroId() != macro.id) {
            startMacroHold(macro)
        }
    }

    private fun startSelectedOrShowError() {
        val svc = HoldMacroAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(
                this,
                "Enable Accessibility Service in Auto Growblox first",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (svc.isHolding()) {
            svc.stopHold()
            return
        }

        val macro = getSelectedMacro()
        if (macro == null) {
            Toast.makeText(this, "Create or select a macro first", Toast.LENGTH_SHORT).show()
            return
        }
        startMacroHold(macro)
    }

    private fun startMacroHold(macro: MacroConfig) {
        val svc = HoldMacroAccessibilityService.instance ?: return
        val buttonMap = setup.buttons.associateBy { it.id }
        val points = macro.buttonIds.mapNotNull { id ->
            val btn = buttonMap[id] ?: return@mapNotNull null
            val holder = targetOverlays[id]
            if (holder != null && holder.view.isAttachedToWindow && holder.view.width > 0) {
                val loc = IntArray(2)
                holder.view.getLocationOnScreen(loc)
                PointF(
                    loc[0] + holder.view.width / 2f,
                    loc[1] + holder.view.height / 2f
                )
            } else {
                PointF(btn.x + overlayToScreenOffsetX, btn.y + overlayToScreenOffsetY)
            }
        }

        if (points.isEmpty()) {
            Toast.makeText(
                this,
                "Assign at least 1 target button to ${macro.name}",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val started = svc.startHold(macro.id, points)
        if (!started) {
            Toast.makeText(this, "Could not start hold gesture", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateHoldStatusUi(connected: Boolean, holding: Boolean, activeMacroId: Int?) {
        if (!connected) {
            tvAccessibilityHint.text = "Accessibility: OFF (enable in app)"
            tvAccessibilityHint.setTextColor(Color.parseColor("#EF4444"))
        } else if (holding) {
            val activeName = setup.macros.find { it.id == activeMacroId }?.name ?: "Macro"
            tvAccessibilityHint.text = "Holding: $activeName (Vol- also stops)"
            tvAccessibilityHint.setTextColor(Color.parseColor("#22C55E"))
        } else {
            tvAccessibilityHint.text = "Ready • Tap HOLD (Vol- stops)"
            tvAccessibilityHint.setTextColor(Color.parseColor("#94A3B8"))
        }

        if (holding) {
            btnToggleHold.text = "■ STOP HOLD"
            btnToggleHold.setTextColor(Color.parseColor("#EF4444"))
            btnToggleHold.setBackgroundResource(R.drawable.bg_macro_normal)
            btnMiniToggleHold.text = "■ Stop"
            btnMiniToggleHold.setTextColor(Color.parseColor("#EF4444"))
        } else {
            val macroName = getSelectedMacro()?.name ?: "No Macro"
            btnToggleHold.text = "▶ HOLD: $macroName"
            btnToggleHold.setTextColor(Color.parseColor("#22C55E"))
            btnToggleHold.setBackgroundResource(R.drawable.bg_macro_selected)
            btnMiniToggleHold.text = "▶ Play"
            btnMiniToggleHold.setTextColor(Color.parseColor("#22C55E"))
        }

        updateMinimizedShortcutsUi(holding, activeMacroId)
    }

    private fun updateMinimizedShortcutsUi(holding: Boolean, activeMacroId: Int?) {
        val m1 = setup.macros.getOrNull(0)
        val m2 = setup.macros.getOrNull(1)

        updateMiniShortcutButton(btnMiniMacro1, m1, "M1", holding, activeMacroId)
        updateMiniShortcutButton(btnMiniMacro2, m2, "M2", holding, activeMacroId)

        val showFallback = setup.macros.isEmpty() ||
            (holding && activeMacroId != m1?.id && activeMacroId != m2?.id)
        btnMiniToggleHold.visibility = if (showFallback) View.VISIBLE else View.GONE
    }

    private fun updateMiniShortcutButton(
        button: TextView,
        macro: MacroConfig?,
        shortTag: String,
        holding: Boolean,
        activeMacroId: Int?
    ) {
        if (macro == null) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        val isActive = holding && activeMacroId == macro.id
        val isSelected = setup.selectedMacroId == macro.id
        if (isActive) {
            button.text = "■ $shortTag"
            button.setTextColor(Color.parseColor("#EF4444"))
            button.setBackgroundResource(R.drawable.bg_macro_normal)
        } else {
            button.text = "▶ $shortTag"
            button.setTextColor(Color.parseColor("#22C55E"))
            button.setBackgroundResource(
                if (isSelected) R.drawable.bg_macro_selected else R.drawable.bg_macro_normal
            )
        }
    }

    private fun getSelectedMacro(): MacroConfig? {
        val selectedId = setup.selectedMacroId
        return setup.macros.find { it.id == selectedId } ?: setup.macros.firstOrNull()
    }

    private fun saveSetup() {
        MacroStorage.save(this, setup)
    }

    private fun createOverlayParams(
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        focusable: Boolean
    ): WindowManager.LayoutParams {
        val baseFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH
        val flags = if (focusable) {
            baseFlags
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun getDisplaySize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    companion object {
        const val ACTION_START = "com.autogrowblox.autoclicker.ACTION_START"
        const val ACTION_STOP_SERVICE = "com.autogrowblox.autoclicker.ACTION_STOP"
        const val ACTION_RELOAD_SETUP = "com.autogrowblox.autoclicker.ACTION_RELOAD"

        private const val CHANNEL_ID = "auto_growblox_hud"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}

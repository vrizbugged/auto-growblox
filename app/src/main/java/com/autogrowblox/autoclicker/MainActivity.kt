package com.autogrowblox.autoclicker

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity(), HoldMacroAccessibilityService.StateListener {

    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnGrantAccessibility: Button
    private lateinit var btnToggleService: Button
    private lateinit var tvSavedSummary: TextView
    private lateinit var btnResetDefault: Button

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        startFloatingHud()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        btnGrantAccessibility = findViewById(R.id.btnGrantAccessibility)
        btnToggleService = findViewById(R.id.btnToggleService)
        tvSavedSummary = findViewById(R.id.tvSavedSummary)
        btnResetDefault = findViewById(R.id.btnResetDefault)

        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnGrantAccessibility.setOnClickListener {
            Toast.makeText(
                this,
                "Find \"Auto Growblox Hold Macro\" and turn it ON",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnToggleService.setOnClickListener {
            if (FloatingHudService.isRunning) {
                stopService(Intent(this, FloatingHudService::class.java))
                btnToggleService.postDelayed({ refreshUi() }, 150)
            } else {
                launchHudWithChecks()
            }
        }

        btnResetDefault.setOnClickListener {
            val (w, h) = getDisplaySize()
            MacroStorage.resetToDefault(this, w, h)
            if (FloatingHudService.isRunning) {
                val reloadIntent = Intent(this, FloatingHudService::class.java).apply {
                    action = FloatingHudService.ACTION_RELOAD_SETUP
                }
                startService(reloadIntent)
            }
            refreshUi()
            Toast.makeText(this, "Reset to default targets & macros", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        HoldMacroAccessibilityService.addListener(this)
        refreshUi()
    }

    override fun onPause() {
        HoldMacroAccessibilityService.removeListener(this)
        super.onPause()
    }

    override fun onHoldStateChanged(connected: Boolean, holding: Boolean, activeMacroId: Int?) {
        runOnUiThread {
            refreshUi()
        }
    }

    private fun launchHudWithChecks() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Please grant Draw Over Other Apps first", Toast.LENGTH_SHORT).show()
            btnGrantOverlay.performClick()
            return
        }

        if (!isAccessibilityServiceEnabled()) {
            Toast.makeText(
                this,
                "Enable Accessibility Service so macros can hold buttons",
                Toast.LENGTH_LONG
            ).show()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        startFloatingHud()
    }

    private fun startFloatingHud() {
        val intent = Intent(this, FloatingHudService::class.java).apply {
            action = FloatingHudService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        btnToggleService.postDelayed({ refreshUi() }, 200)
    }

    private fun refreshUi() {
        val hasOverlay = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (hasOverlay) "Granted" else "Not granted (required for floating HUD)"
        tvOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (hasOverlay) R.color.accent_green else R.color.accent_red)
        )
        btnGrantOverlay.isEnabled = !hasOverlay
        btnGrantOverlay.text = if (hasOverlay) "OK" else "Grant"

        val hasA11y = isAccessibilityServiceEnabled() || HoldMacroAccessibilityService.isConnected()
        tvAccessibilityStatus.text = if (hasA11y) {
            "Enabled & ready to hold gestures"
        } else {
            "Disabled (required to hold buttons)"
        }
        tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(this, if (hasA11y) R.color.accent_green else R.color.accent_red)
        )
        btnGrantAccessibility.text = if (hasA11y) "Settings" else "Enable"

        btnToggleService.text = if (FloatingHudService.isRunning) {
            "Stop Floating HUD"
        } else {
            "Launch Floating HUD"
        }

        val (w, h) = getDisplaySize()
        val setup = MacroStorage.load(this, w, h)
        val macroLines = if (setup.macros.isEmpty()) {
            "No macros saved"
        } else {
            setup.macros.joinToString("\n") { m ->
                val targets = if (m.buttonIds.isEmpty()) "none" else m.buttonIds.joinToString("+") { "T$it" }
                "• ${m.name}: holds [$targets]"
            }
        }
        tvSavedSummary.text = "${setup.buttons.size} target button(s), ${setup.macros.size} macro(s)\n$macroLines"
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedComponent = ComponentName(this, HoldMacroAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val componentName = ComponentName.unflattenFromString(splitter.next())
            if (componentName == expectedComponent) {
                return true
            }
        }
        return false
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
}

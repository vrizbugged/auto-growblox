package com.autogrowblox.autoclicker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object MacroStorage {
    private const val PREFS_NAME = "auto_growblox_prefs"
    private const val KEY_SETUP_JSON = "saved_setup_v1"

    fun load(context: Context, screenWidth: Int, screenHeight: Int): AppSetup {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SETUP_JSON, null)
        if (!raw.isNullOrBlank()) {
            try {
                return fromJson(raw)
            } catch (_: Exception) {
                // Fall back to default setup if stored JSON is corrupted.
            }
        }
        val defaultSetup = createDefaultSetup(screenWidth, screenHeight)
        save(context, defaultSetup)
        return defaultSetup
    }

    fun save(context: Context, setup: AppSetup) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SETUP_JSON, toJson(setup)).apply()
    }

    fun resetToDefault(context: Context, screenWidth: Int, screenHeight: Int): AppSetup {
        val setup = createDefaultSetup(screenWidth, screenHeight)
        save(context, setup)
        return setup
    }

    fun createDefaultSetup(screenWidth: Int, screenHeight: Int): AppSetup {
        val w = screenWidth.coerceAtLeast(720).toFloat()
        val h = screenHeight.coerceAtLeast(720).toFloat()

        // Default starter layout matching typical Roblox mobile controls (move left, move right, punch).
        val buttons = mutableListOf(
            TargetButton(id = 1, label = "1", x = w * 0.14f, y = h * 0.70f),
            TargetButton(id = 2, label = "2", x = w * 0.30f, y = h * 0.70f),
            TargetButton(id = 3, label = "3", x = w * 0.84f, y = h * 0.70f)
        )
        val macros = mutableListOf(
            MacroConfig(id = 1, name = "Macro 1 (Left+Punch)", buttonIds = mutableListOf(1, 3)),
            MacroConfig(id = 2, name = "Macro 2 (Right+Punch)", buttonIds = mutableListOf(2, 3))
        )
        return AppSetup(
            buttons = buttons,
            macros = macros,
            selectedMacroId = 1,
            nextButtonId = 4,
            nextMacroId = 3
        )
    }

    private fun toJson(setup: AppSetup): String {
        val root = JSONObject()
        root.put("selectedMacroId", setup.selectedMacroId ?: JSONObject.NULL)
        root.put("nextButtonId", setup.nextButtonId)
        root.put("nextMacroId", setup.nextMacroId)

        val btnArray = JSONArray()
        for (btn in setup.buttons) {
            val obj = JSONObject()
            obj.put("id", btn.id)
            obj.put("label", btn.label)
            obj.put("x", btn.x.toDouble())
            obj.put("y", btn.y.toDouble())
            btnArray.put(obj)
        }
        root.put("buttons", btnArray)

        val macroArray = JSONArray()
        for (macro in setup.macros) {
            val obj = JSONObject()
            obj.put("id", macro.id)
            obj.put("name", macro.name)
            val ids = JSONArray()
            for (bid in macro.buttonIds) {
                ids.put(bid)
            }
            obj.put("buttonIds", ids)
            macroArray.put(obj)
        }
        root.put("macros", macroArray)

        return root.toString()
    }

    private fun fromJson(raw: String): AppSetup {
        val root = JSONObject(raw)
        val buttons = mutableListOf<TargetButton>()
        val btnArray = root.optJSONArray("buttons") ?: JSONArray()
        var maxBtnId = 0
        for (i in 0 until btnArray.length()) {
            val obj = btnArray.getJSONObject(i)
            val id = obj.getInt("id")
            if (id > maxBtnId) maxBtnId = id
            buttons.add(
                TargetButton(
                    id = id,
                    label = obj.optString("label", id.toString()),
                    x = obj.getDouble("x").toFloat(),
                    y = obj.getDouble("y").toFloat()
                )
            )
        }

        val macros = mutableListOf<MacroConfig>()
        val macroArray = root.optJSONArray("macros") ?: JSONArray()
        var maxMacroId = 0
        for (i in 0 until macroArray.length()) {
            val obj = macroArray.getJSONObject(i)
            val id = obj.getInt("id")
            if (id > maxMacroId) maxMacroId = id
            val idsArray = obj.optJSONArray("buttonIds") ?: JSONArray()
            val buttonIds = mutableListOf<Int>()
            for (j in 0 until idsArray.length()) {
                buttonIds.add(idsArray.getInt(j))
            }
            macros.add(
                MacroConfig(
                    id = id,
                    name = obj.optString("name", "Macro $id"),
                    buttonIds = buttonIds
                )
            )
        }

        val selectedMacroId = if (root.isNull("selectedMacroId")) {
            macros.firstOrNull()?.id
        } else {
            root.optInt("selectedMacroId", -1).takeIf { id -> macros.any { it.id == id } }
                ?: macros.firstOrNull()?.id
        }

        return AppSetup(
            buttons = buttons,
            macros = macros,
            selectedMacroId = selectedMacroId,
            nextButtonId = maxOf(root.optInt("nextButtonId", maxBtnId + 1), maxBtnId + 1),
            nextMacroId = maxOf(root.optInt("nextMacroId", maxMacroId + 1), maxMacroId + 1)
        )
    }
}

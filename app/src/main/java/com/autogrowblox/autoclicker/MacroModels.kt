package com.autogrowblox.autoclicker

data class TargetButton(
    val id: Int,
    var label: String,
    var x: Float,
    var y: Float
)

data class MacroConfig(
    val id: Int,
    var name: String,
    val buttonIds: MutableList<Int>
)

data class AppSetup(
    val buttons: MutableList<TargetButton>,
    val macros: MutableList<MacroConfig>,
    var selectedMacroId: Int?,
    var nextButtonId: Int,
    var nextMacroId: Int
)

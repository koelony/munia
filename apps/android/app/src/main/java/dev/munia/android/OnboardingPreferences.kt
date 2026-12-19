package dev.munia.android

import android.content.Context
import android.content.SharedPreferences

internal class OnboardingPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
    val started get() = prefs.contains("path")
    val complete get() = prefs.getBoolean("complete", false)

    fun restore(cloud: Boolean, bubble: Boolean) = OnboardingFlow(
        cloud, bubble,
        path = prefs.getString("path", null).orEmpty().split(',').mapNotNull { name ->
            OnboardingStep.entries.firstOrNull { it.name == name }
        },
        bubble = prefs.getBoolean("bubble", false),
        keyboard = prefs.getBoolean("keyboard", false),
    )

    fun save(flow: OnboardingFlow) = prefs.edit().writeProgress(flow).apply()

    fun restart(flow: OnboardingFlow) {
        prefs.edit().remove("complete").remove("keyboard-step").writeProgress(flow).apply()
    }

    private fun SharedPreferences.Editor.writeProgress(flow: OnboardingFlow) =
        putString("path", flow.path.joinToString(",") { it.name })
            .putBoolean("bubble", flow.bubble).putBoolean("keyboard", flow.keyboard)

    var keyboardStep: KeyboardGuideStep?
        get() = KeyboardGuideStep.entries.firstOrNull { it.name == prefs.getString("keyboard-step", null) }
        set(value) { prefs.edit().putString("keyboard-step", value?.name).apply() }

    fun finish() {
        prefs.edit().putBoolean("complete", true).remove("path").remove("bubble").remove("keyboard")
            .remove("keyboard-step").apply()
    }
}

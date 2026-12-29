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
    )

    fun save(flow: OnboardingFlow) = prefs.edit().writeProgress(flow).apply()

    fun restart(flow: OnboardingFlow) {
        prefs.edit().remove("complete").writeProgress(flow).apply()
    }

    private fun SharedPreferences.Editor.writeProgress(flow: OnboardingFlow) =
        putString("path", flow.path.joinToString(",") { it.name })

    fun finish() {
        prefs.edit().putBoolean("complete", true).remove("path").apply()
    }
}

package dev.munia.android

import android.media.AudioManager
import android.view.HapticFeedbackConstants
import android.view.View

internal class TypingFeedback(private val settings: TypingSettings) {
    fun tap(view: View) {
        if (settings.sound) view.context.getSystemService(AudioManager::class.java)
            ?.playSoundEffect(AudioManager.FX_KEY_CLICK)
        if (settings.vibration) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }
}

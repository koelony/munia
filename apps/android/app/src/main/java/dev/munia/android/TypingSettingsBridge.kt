package dev.munia.android

import android.content.Context

/** Binds the IME's ephemeral privacy mode and cached settings to its private preferences. */
internal class TypingSettingsBridge(context: Context) {
    private val preferences = TypingPreferences(context)
    private val store get() = preferences.store
    var options = TypingSettings()
        private set
    var incognito = false
        private set

    val shapeWildcard by lazy { store.getBoolean("cangjie_wildcard", false) }
    val learningEnabled get() = store.getBoolean("learn_candidate_order", false)
    val learning by lazy {
        CandidateLearning(
            load = { CandidateLearning.read(store.getString("candidate_counts_v1", "").orEmpty()) },
            save = { store.edit().putString("candidate_counts_v1", CandidateLearning.write(it)).apply() },
            day = { System.currentTimeMillis() / 86_400_000L },
        )
    }

    fun reload(): KeyboardState {
        options = preferences.read()
        learning.invalidate()
        return KeyboardState.restore(
            store.getString("last_manual_mode", null),
            store.getString("last_chinese_layout", null),
            options,
        )
    }

    fun remember(previous: KeyboardState, next: KeyboardState) {
        if (previous.lastManualMode == next.lastManualMode && previous.chineseLayout == next.chineseLayout) return
        store.edit().apply {
            if (previous.lastManualMode != next.lastManualMode) putString("last_manual_mode", next.lastManualMode.name)
            if (previous.chineseLayout != next.chineseLayout) putString("last_chinese_layout", next.chineseLayout.name)
        }.apply()
    }

    fun allowsLearning(editor: KeyboardEditor) = editor.allowsLearning(learningEnabled, incognito)

    fun toggleLearning() {
        preferences.update { it.copy(learning = !it.learning) }
    }

    fun toggleIncognito() { incognito = !incognito }

    fun canShowGestureTip(editor: KeyboardEditor?) =
        editor?.canUseVoice == true && !editor.noPersonalizedLearning && !editor.incognito && !incognito

    fun beginGestureTip(editor: KeyboardEditor?): Boolean {
        if (!canShowGestureTip(editor)) return false
        val seen = store.getInt(GESTURE_TIP_VIEWS, 0)
        if (seen >= 3) return false
        store.edit().putInt(GESTURE_TIP_VIEWS, seen + 1).apply()
        return true
    }

    fun dismissGestureTip() { store.edit().putInt(GESTURE_TIP_VIEWS, 3).apply() }

    fun recentEmoji(editor: KeyboardEditor?) = if (allowsRecents(editor)) readRecents() else emptyList()

    fun rememberEmoji(editor: KeyboardEditor?, emoji: String) {
        if (!allowsRecents(editor)) return
        val recent = EmojiRecents.add(readRecents(), emoji)
        store.edit().putString(EMOJI_RECENTS, recent.joinToString("\n")).apply()
    }

    fun allowsRecents(editor: KeyboardEditor?) = editor?.canLearn == true && !incognito

    private fun readRecents() = EmojiRecents.read(store.getString(EMOJI_RECENTS, null))

    companion object {
        const val GESTURE_TIP_VIEWS = "gesture_tip_views"
        const val EMOJI_RECENTS = "emoji_recents_v1"
    }
}

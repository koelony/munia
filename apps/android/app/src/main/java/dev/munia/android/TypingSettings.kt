package dev.munia.android

import android.content.Context
import android.content.SharedPreferences

internal enum class TypingLayout(val title: String, val chinese: ChineseLayout? = null) {
    ENGLISH("English"), JYUTPING("粵拼", ChineseLayout.JYUTPING),
    CANGJIE("倉頡", ChineseLayout.CANGJIE), QUICK("速成", ChineseLayout.QUICK);

    companion object {
        fun chinese(layout: ChineseLayout) = entries.first { it.chinese == layout }
    }
}

internal data class TypingSettings(
    val enabled: Set<TypingLayout> = TypingLayout.entries.toSet(),
    val default: TypingLayout = TypingLayout.ENGLISH,
    val generation: Int = 5,
    val lazySounds: Boolean = false,
    val toneHints: Boolean = true,
    val associatedPhrases: Boolean = true,
    val learning: Boolean = false,
    val sound: Boolean = false,
    val vibration: Boolean = true,
) {
    val ordered get() = TypingLayout.entries.filter { it in enabled }

    fun toggle(layout: TypingLayout): TypingSettings {
        if (enabled == setOf(layout)) return this
        val next = if (layout in enabled) enabled - layout else enabled + layout
        return copy(enabled = next, default = default.takeIf { it in next } ?: TypingLayout.entries.first { it in next })
    }

    fun preferred(savedMode: String?, savedChinese: String?): TypingLayout {
        val previous = when (savedMode) {
            KeyboardMode.ENGLISH.name -> TypingLayout.ENGLISH
            KeyboardMode.CHINESE.name -> TypingLayout.entries.firstOrNull { it.chinese != null && it.name == savedChinese }
                ?: TypingLayout.JYUTPING
            else -> null
        }
        return previous?.takeIf { it in enabled } ?: default
    }

    fun next(current: TypingLayout) = ordered[(ordered.indexOf(current) + 1) % ordered.size]

    companion object {
        fun restore(enabled: Set<String>?, default: String?, generation: Int): TypingSettings {
            val choices = if (enabled == null) TypingLayout.entries.toSet()
                else TypingLayout.entries.filter { it.name in enabled }.toSet().ifEmpty { setOf(TypingLayout.ENGLISH) }
            return TypingSettings(
                enabled = choices,
                default = choices.firstOrNull { it.name == default } ?: choices.first(),
                generation = if (generation == 3) 3 else 5,
            )
        }
    }
}

internal class TypingPreferences(val store: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("typing_preferences", Context.MODE_PRIVATE))

    fun read() = TypingSettings.restore(
        store.getStringSet("enabled_layouts", null),
        store.getString("default_layout", null),
        store.getInt("shape_generation", 5),
    ).copy(
        lazySounds = store.getBoolean("jyutping_lazy_sounds", false),
        toneHints = store.getBoolean("jyutping_tone_hints", true),
        associatedPhrases = store.getBoolean("associated_phrases", true),
        learning = store.getBoolean("learn_candidate_order", false),
        sound = store.getBoolean("typing_sound", false),
        vibration = store.getBoolean("typing_vibration", true),
    )

    fun save(settings: TypingSettings) {
        store.edit().putStringSet("enabled_layouts", settings.enabled.map { it.name }.toSet())
            .putString("default_layout", settings.default.name)
            .putInt("shape_generation", settings.generation)
            .putBoolean("jyutping_lazy_sounds", settings.lazySounds)
            .putBoolean("jyutping_tone_hints", settings.toneHints)
            .putBoolean("associated_phrases", settings.associatedPhrases)
            .putBoolean("learn_candidate_order", settings.learning)
            .putBoolean("typing_sound", settings.sound)
            .putBoolean("typing_vibration", settings.vibration)
            .apply()
    }

    fun resetLearning() { store.edit().remove("candidate_counts_v1").apply() }
}

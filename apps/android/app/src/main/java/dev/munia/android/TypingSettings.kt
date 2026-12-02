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
    val height: KeyboardHeight = KeyboardHeight.NORMAL,
    val keyHints: Boolean = true,
    val numberRow: Boolean = false,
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
        height = KeyboardHeight.restore(store.getString("typing_height", null)),
        keyHints = store.getBoolean("typing_key_hints", true),
        numberRow = store.getBoolean("typing_number_row", false),
    )

    fun update(change: (TypingSettings) -> TypingSettings): TypingSettings {
        val current = read()
        val next = change(current)
        if (next == current) return current
        store.edit().apply {
            if (next.enabled != current.enabled) putStringSet("enabled_layouts", next.enabled.map { it.name }.toSet())
            if (next.default != current.default) putString("default_layout", next.default.name)
            if (next.generation != current.generation) putInt("shape_generation", next.generation)
            if (next.lazySounds != current.lazySounds) putBoolean("jyutping_lazy_sounds", next.lazySounds)
            if (next.toneHints != current.toneHints) putBoolean("jyutping_tone_hints", next.toneHints)
            if (next.associatedPhrases != current.associatedPhrases) putBoolean("associated_phrases", next.associatedPhrases)
            if (next.learning != current.learning) putBoolean("learn_candidate_order", next.learning)
            if (next.sound != current.sound) putBoolean("typing_sound", next.sound)
            if (next.keyHints != current.keyHints) putBoolean("typing_key_hints", next.keyHints)
            if (next.numberRow != current.numberRow) putBoolean("typing_number_row", next.numberRow)
            if (next.height != current.height) putString("typing_height", next.height.name)
            if (next.vibration != current.vibration) putBoolean("typing_vibration", next.vibration)
        }.apply()
        return next
    }

    fun resetLearning() { store.edit().remove("candidate_counts_v1").apply() }
}

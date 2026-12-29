package dev.munia.android

import android.content.Context
import android.content.res.Configuration
import java.text.Normalizer
import java.util.Locale

internal enum class Appearance(val title: Int, val night: Int) {
    SYSTEM(R.string.appearance_system, Configuration.UI_MODE_NIGHT_UNDEFINED),
    LIGHT(R.string.appearance_light, Configuration.UI_MODE_NIGHT_NO),
    DARK(R.string.appearance_dark, Configuration.UI_MODE_NIGHT_YES),
}

internal enum class TranslationLanguage(val tag: String, val title: String) {
    ENGLISH("en", "English"), CANTONESE("yue-Hant-HK", "Cantonese (Hong Kong)"),
    CHINESE("zh-Hans", "Chinese (Simplified)"), CHINESE_TRADITIONAL("zh-Hant", "Chinese (Traditional)"),
    JAPANESE("ja", "Japanese"), KOREAN("ko", "Korean"), VIETNAMESE("vi", "Vietnamese"),
    THAI("th", "Thai"), INDONESIAN("id", "Indonesian"), SPANISH("es", "Spanish"),
    FRENCH("fr", "French"), GERMAN("de", "German"), ITALIAN("it", "Italian"),
    PORTUGUESE("pt", "Portuguese"), ARABIC("ar", "Arabic"), HINDI("hi", "Hindi"),
}

private val accents = Regex("\\p{M}+")
private fun searchKey(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKD)
    .replace(accents, "").lowercase(Locale.ROOT).trim()

internal fun filterLanguages(languages: List<TranslationLanguage>, query: String): List<TranslationLanguage> {
    val key = searchKey(query)
    return languages.filter { key in searchKey(it.title) || key in searchKey(it.tag) }
}

internal class VoicePreferences(context: Context) {
    private val prefs = context.getSharedPreferences(FloatingBubbleContract.PREFS_NAME, Context.MODE_PRIVATE)

    var appearance: Appearance
        get() = Appearance.entries.firstOrNull { it.name == prefs.getString("appearance", null) } ?: Appearance.SYSTEM
        set(value) { prefs.edit().putString("appearance", value.name).apply() }

    var target: TranslationLanguage
        get() = TranslationLanguage.entries.firstOrNull { it.tag == prefs.getString("target", null) }
            ?: TranslationLanguage.ENGLISH
        set(value) { prefs.edit().putString("target", value.tag).apply() }

    /** Whether the text of a hold is polished after the release (plan `hold-to-talk`). Tap dictation always is. */
    var polishHold: Boolean
        get() = prefs.getBoolean("polish_hold", false)
        set(value) { prefs.edit().putBoolean("polish_hold", value).apply() }

    var floatingBubbleEnabled: Boolean
        get() = prefs.getBoolean(FloatingBubbleContract.KEY_ENABLED, FloatingBubbleContract.DEFAULT_ENABLED)
        set(value) { prefs.edit().putBoolean(FloatingBubbleContract.KEY_ENABLED, value).apply() }

    var floatingBubbleSize: Int
        get() = bubbleSize(prefs.getInt(FloatingBubbleContract.KEY_SIZE, BUBBLE_SIZE_DEFAULT_DP))
        set(value) { prefs.edit().putInt(FloatingBubbleContract.KEY_SIZE, bubbleSize(value)).apply() }

    var floatingBubbleSide: BubbleEdge
        get() = BubbleEdge.entries.firstOrNull { it.name == prefs.getString(FloatingBubbleContract.KEY_SIDE, null) }
            ?: BubbleEdge.RIGHT
        set(value) { prefs.edit().putString(FloatingBubbleContract.KEY_SIDE, value.name).apply() }

    fun floatingBubbleBottomFraction(orientation: Int): Float {
        val default = if (orientation == Configuration.ORIENTATION_LANDSCAPE) BUBBLE_DEFAULT_LANDSCAPE_FRACTION
            else BUBBLE_DEFAULT_PORTRAIT_FRACTION
        return prefs.getFloat(bubbleBottomKey(orientation), default).takeIf { it in 0f..1f } ?: default
    }

    fun saveFloatingBubbleDock(side: BubbleEdge, orientation: Int, bottomFraction: Float) {
        prefs.edit().putString(FloatingBubbleContract.KEY_SIDE, side.name)
            .putFloat(bubbleBottomKey(orientation), bottomFraction).apply()
    }

    private fun bubbleBottomKey(orientation: Int) = if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
        FloatingBubbleContract.KEY_LANDSCAPE_BOTTOM
    } else FloatingBubbleContract.KEY_PORTRAIT_BOTTOM

    var floatingBubbleTapMode: VoiceMode
        get() = VoiceMode.entries.firstOrNull { it.name == prefs.getString("floating_bubble_tap_mode", null) }
            ?: VoiceMode.DICTATE
        set(value) { prefs.edit().putString("floating_bubble_tap_mode", value.name).apply() }

    val favorites: Set<String> get() = prefs.getStringSet("favorites", emptySet()).orEmpty()

    fun toggleFavorite(language: TranslationLanguage) {
        val tags = favorites.toMutableSet()
        if (!tags.add(language.tag)) tags.remove(language.tag)
        prefs.edit().putStringSet("favorites", tags).apply()
    }

    fun orderedLanguages(): List<TranslationLanguage> {
        val saved = favorites
        return TranslationLanguage.entries.sortedWith(
            compareBy<TranslationLanguage> { it.tag !in saved }.thenBy { it.title },
        )
    }
}

internal fun Context.withVoiceAppearance(): Context {
    val appearance = VoicePreferences(this).appearance
    if (appearance == Appearance.SYSTEM) return this
    val override = Configuration().apply { uiMode = appearance.night }
    return createConfigurationContext(override)
}

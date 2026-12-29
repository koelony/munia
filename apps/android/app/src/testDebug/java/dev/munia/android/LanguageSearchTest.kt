package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], qualifiers = "en")
class LanguageSearchTest {
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val languages = TranslationLanguage.entries.reversed()

    @Test fun matchesNormalizedTitlesAndTags() {
        for ((query, language) in listOf(
            "  ＪＡ " to TranslationLanguage.JAPANESE,
            "yuE" to TranslationLanguage.CANTONESE,
            "zh-HANT" to TranslationLanguage.CHINESE_TRADITIONAL,
            "pórtugu" to TranslationLanguage.PORTUGUESE,
        )) {
            assertEquals(listOf(language), context.filterLanguages(languages, query))
        }
    }

    @Test fun preservesOrderAndHandlesEmptyResults() {
        assertEquals(languages, context.filterLanguages(languages, " "))
        assertEquals(languages.filter { context.getString(it.title).startsWith("Chinese") }, context.filterLanguages(languages, "chinese"))
        assertEquals(emptyList<TranslationLanguage>(), context.filterLanguages(languages, "not a language"))
    }
}

package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Test

class LanguageSearchTest {
    private val languages = TranslationLanguage.entries.reversed()

    @Test fun matchesNormalizedTitlesAndTags() {
        for ((query, language) in listOf(
            "  ＪＡ " to TranslationLanguage.JAPANESE,
            "yuE" to TranslationLanguage.CANTONESE,
            "zh-HANT" to TranslationLanguage.CHINESE_TRADITIONAL,
            "pórtugu" to TranslationLanguage.PORTUGUESE,
        )) {
            assertEquals(listOf(language), filterLanguages(languages, query))
        }
    }

    @Test fun preservesOrderAndHandlesEmptyResults() {
        assertEquals(languages, filterLanguages(languages, " "))
        assertEquals(languages.filter { it.title.startsWith("Chinese") }, filterLanguages(languages, "chinese"))
        assertEquals(emptyList<TranslationLanguage>(), filterLanguages(languages, "not a language"))
    }
}

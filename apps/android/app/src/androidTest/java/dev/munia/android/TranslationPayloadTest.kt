package dev.munia.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TranslationPayloadTest {
    @Test fun encodesMultilingualTextAndChosenTarget() {
        val text = "こんにちは\n\"你好\""
        val body = JSONObject(translationPayload(text, TranslationLanguage.CANTONESE).decodeToString())
        assertEquals(1, body.getInt("v"))
        assertEquals("translate", body.getString("kind"))
        assertEquals("yue-Hant-HK", body.getString("target"))
        assertEquals(text, body.getString("text"))
    }
}

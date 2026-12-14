package dev.munia.android

import org.json.JSONObject

internal fun translationPayload(text: String, target: TranslationLanguage, prompt: String? = null): ByteArray =
    JSONObject().put("v", 1).put("kind", "translate").put("target", target.tag).put("text", text)
        .withDictionary(prompt).toString().toByteArray(Charsets.UTF_8)

/** A translation uses the complete recording, including sessions closed at rollover. */
internal class TranslationTake(val target: TranslationLanguage) {
    private val sessions = mutableListOf<String>()
    var failure: RelayFailure? = null
        private set

    fun accept(text: String, gap: RelayFailure?, last: Boolean): String? {
        sessions.add(text)
        if (failure == null) failure = gap
        return if (last) stitch(sessions) else null
    }
}

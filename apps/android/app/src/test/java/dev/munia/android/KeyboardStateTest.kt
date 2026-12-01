package dev.munia.android

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class KeyboardStateTest {
    private val text = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0)

    @Test fun firstEditorStartsInEnglish() {
        val state = KeyboardState.restore(null).start(text)
        assertEquals(KeyboardMode.ENGLISH, state.mode)
        assertEquals(KeyboardPage.LETTERS, state.page)
    }

    @Test fun invalidOrVoicePreferenceFallsBackToEnglish() {
        for (saved in listOf("retired_layout", KeyboardMode.VOICE.name)) {
            assertEquals(KeyboardMode.ENGLISH, KeyboardState.restore(saved).start(text).mode)
        }
    }

    @Test fun manualChoiceSurvivesVoiceVisitAndEditorRestart() {
        val initial = KeyboardState.restore(null).start(text)
        val chinese = initial.select(KeyboardMode.CHINESE)
        val voice = chinese.select(KeyboardMode.VOICE)
        assertEquals(KeyboardMode.VOICE, voice.mode)
        assertEquals(KeyboardMode.CHINESE, voice.lastManualMode)
        assertEquals(chinese, voice.returnToTyping())
        assertEquals(KeyboardMode.CHINESE, voice.finish().start(text).mode)
        assertEquals(KeyboardMode.CHINESE, KeyboardState.restore(voice.lastManualMode.name).start(text).mode)
    }

    @Test fun editorEndRejectsFurtherLayoutActions() {
        val finished = KeyboardState.restore(KeyboardMode.CHINESE.name).start(text).finish()
        assertNull(finished.editor)
        assertSame(finished, finished.select(KeyboardMode.VOICE))
        assertSame(finished, finished.select(KeyboardMode.CHINESE))
    }

    @Test fun textPasswordsForceEnglishAndRetainSavedChoice() {
        val state = KeyboardState.restore(KeyboardMode.CHINESE.name).start(text).select(KeyboardMode.VOICE)
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            val editor = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT or variation, 0)
            assertFalse(editor.canLearn)
            assertFalse(editor.canUseVoice)
            assertFalse(editor.canReadForDeletion)
            val password = state.start(editor)
            assertEquals(KeyboardMode.ENGLISH, password.mode)
            assertEquals(KeyboardPage.LETTERS, password.page)
            assertSame(password, password.select(KeyboardMode.VOICE))
            assertSame(password, password.select(KeyboardMode.CHINESE))
            assertEquals(KeyboardMode.CHINESE, password.lastManualMode)
        }
    }

    @Test fun numbersForceDirectPadWithDeclaredExtras() {
        val editor = KeyboardEditor.from(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL,
            0,
        )
        val voice = KeyboardState.restore(KeyboardMode.CHINESE.name).start(text).select(KeyboardMode.VOICE)
        val state = voice.start(editor)
        assertEquals(KeyboardMode.ENGLISH, state.mode)
        assertEquals(KeyboardMode.CHINESE, state.lastManualMode)
        assertEquals(KeyboardPage.NUMBER_PAD, state.page)
        assertEquals("-.", editor.numericExtras)
        assertFalse(editor.canLearn)
        assertSame(state, state.select(KeyboardMode.VOICE))
        assertSame(state, state.select(KeyboardMode.CHINESE))
    }

    @Test fun numericPasswordUsesOnlyDigits() {
        val editor = KeyboardEditor.from(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD or InputType.TYPE_NUMBER_FLAG_SIGNED,
            0,
        )
        assertEquals(KeyboardPage.NUMBER_PAD, editor.primaryPage)
        assertEquals("", editor.numericExtras)
        assertFalse(editor.canUseVoice)
        assertFalse(editor.canLearn)
    }

    @Test fun addressUsesEnglishAndCanVisitVoiceTemporarily() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
        )) {
            val editor = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT or variation, 0)
            val address = KeyboardState.restore(KeyboardMode.CHINESE.name).start(editor)
            assertEquals(KeyboardMode.ENGLISH, address.mode)
            assertFalse(editor.canLearn)
            assertSame(address, address.select(KeyboardMode.CHINESE))
            assertEquals(address, address.select(KeyboardMode.VOICE).returnToTyping())
            assertEquals(KeyboardMode.CHINESE, address.start(text).mode)
        }
    }

    @Test fun noPersonalizedLearningStillAllowsTypingLayoutsAndVoice() {
        val editor = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertTrue(text.canLearn)
        assertFalse(editor.canLearn)
        assertTrue(editor.canChooseManualLayout)
        assertTrue(editor.canUseVoice)
    }

    @Test fun nullInputTypeHasNoEditorActions() {
        val editor = KeyboardEditor.from(InputType.TYPE_NULL, 0)
        val state = KeyboardState.restore(KeyboardMode.CHINESE.name).start(editor)
        assertFalse(editor.canEdit)
        assertFalse(editor.canLearn)
        assertSame(state, state.select(KeyboardMode.VOICE))
        assertSame(state, state.select(KeyboardMode.CHINESE))
    }
}

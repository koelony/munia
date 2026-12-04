package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBubbleTest {
    // --- FloatingTextInsertion: splice & cursor placement ---

    @Test fun insertsIntoEmptyFieldAndHintPlaceholder() {
        val empty = FloatingTextInsertion.splice(
            existingText = "",
            selectionStart = 0,
            selectionEnd = 0,
            transcript = "  Hello world  ",
        )
        assertEquals("Hello world", empty.fullText)
        assertEquals("Hello world", empty.insertedText)
        assertEquals(11, empty.cursorPosition)

        val hint = FloatingTextInsertion.splice(
            existingText = "Type a message",
            selectionStart = 0,
            selectionEnd = 0,
            transcript = "Hello world",
            isShowingHintText = true,
        )
        assertEquals("Hello world", hint.fullText)
        assertEquals("Hello world", hint.insertedText)
        assertEquals(11, hint.cursorPosition)
    }

    @Test fun appendsAtEndWithSmartSpacing() {
        val result = FloatingTextInsertion.splice(
            existingText = "Hello",
            selectionStart = 5,
            selectionEnd = 5,
            transcript = "world",
        )
        assertEquals("Hello world", result.fullText)
        assertEquals(" world", result.insertedText)
        assertEquals(11, result.cursorPosition)

        val alreadySpaced = FloatingTextInsertion.splice(
            existingText = "Hello ",
            selectionStart = 6,
            selectionEnd = 6,
            transcript = "world",
        )
        assertEquals("Hello world", alreadySpaced.fullText)
        assertEquals("world", alreadySpaced.insertedText)
        assertEquals(11, alreadySpaced.cursorPosition)
    }

    @Test fun insertsInMiddleAtCursorAndAtStart() {
        val middle = FloatingTextInsertion.splice(
            existingText = "Hello world",
            selectionStart = 5,
            selectionEnd = 5,
            transcript = "there",
        )
        assertEquals("Hello there world", middle.fullText)
        assertEquals(" there", middle.insertedText)
        assertEquals(11, middle.cursorPosition)

        val betweenWords = FloatingTextInsertion.splice(
            existingText = "Helloworld",
            selectionStart = 5,
            selectionEnd = 5,
            transcript = "big",
        )
        assertEquals("Hello big world", betweenWords.fullText)
        assertEquals(" big ", betweenWords.insertedText)
        // Caret sits immediately after the dictated text, before the auto-added trailing space.
        assertEquals(9, betweenWords.cursorPosition)

        val atStart = FloatingTextInsertion.splice(
            existingText = "world",
            selectionStart = 0,
            selectionEnd = 0,
            transcript = "Hello",
        )
        assertEquals("Hello world", atStart.fullText)
        assertEquals("Hello ", atStart.insertedText)
        assertEquals(5, atStart.cursorPosition)
    }

    @Test fun replacesActiveSelectionForwardAndReversed() {
        val forward = FloatingTextInsertion.splice(
            existingText = "Hello old world",
            selectionStart = 6,
            selectionEnd = 9,
            transcript = "new",
        )
        assertEquals("Hello new world", forward.fullText)
        assertEquals("new", forward.insertedText)
        assertEquals(9, forward.cursorPosition)

        val reversed = FloatingTextInsertion.splice(
            existingText = "Hello old world",
            selectionStart = 9,
            selectionEnd = 6,
            transcript = "bright",
        )
        assertEquals("Hello bright world", reversed.fullText)
        assertEquals("bright", reversed.insertedText)
        assertEquals(12, reversed.cursorPosition)

        val replaceAll = FloatingTextInsertion.splice(
            existingText = "replace everything",
            selectionStart = 0,
            selectionEnd = 18,
            transcript = "fresh start",
        )
        assertEquals("fresh start", replaceAll.fullText)
        assertEquals("fresh start", replaceAll.insertedText)
        assertEquals(11, replaceAll.cursorPosition)
    }

    @Test fun fallsBackSafelyOnNegativeAndOutOfBoundsSelection() {
        val negativeBoth = FloatingTextInsertion.splice("Hello", -1, -1, "world")
        assertEquals("Hello world", negativeBoth.fullText)
        assertEquals(11, negativeBoth.cursorPosition)

        val negativeStart = FloatingTextInsertion.splice("Hello", -1, 2, "world")
        assertEquals("Hello world", negativeStart.fullText)
        assertEquals(11, negativeStart.cursorPosition)

        val negativeEnd = FloatingTextInsertion.splice("Hello", 2, -1, "world")
        assertEquals("Hello world", negativeEnd.fullText)
        assertEquals(11, negativeEnd.cursorPosition)

        val outOfBounds = FloatingTextInsertion.splice("Hello", 99, 150, "world")
        assertEquals("Hello world", outOfBounds.fullText)
        assertEquals(11, outOfBounds.cursorPosition)

        val partialOutOfBounds = FloatingTextInsertion.splice("Hello old", 6, 999, "new")
        assertEquals("Hello new", partialOutOfBounds.fullText)
        assertEquals(9, partialOutOfBounds.cursorPosition)
    }

    @Test fun appliesCjkJapaneseAndPunctuationSpacingRules() {
        // CJK + CJK -> no spaces.
        val cantonese = FloatingTextInsertion.splice("我聽日", 3, 3, "下晝四點開會")
        assertEquals("我聽日下晝四點開會", cantonese.fullText)
        assertEquals("下晝四點開會", cantonese.insertedText)
        assertEquals(9, cantonese.cursorPosition)

        // Japanese Hiragana / Katakana -> no spaces.
        val japanese = FloatingTextInsertion.splice("こんにちは", 5, 5, "カタカナ")
        assertEquals("こんにちはカタカナ", japanese.fullText)
        assertEquals(9, japanese.cursorPosition)

        // Mixed CJK + Latin and Latin + CJK -> no extra space at CJK boundary.
        val cjkThenLatin = FloatingTextInsertion.splice("我哋開會講", 5, 5, "roadmap")
        assertEquals("我哋開會講roadmap", cjkThenLatin.fullText)
        assertEquals(12, cjkThenLatin.cursorPosition)

        val latinThenCjk = FloatingTextInsertion.splice("send the PR", 11, 11, "之後再傾")
        assertEquals("send the PR之後再傾", latinThenCjk.fullText)
        assertEquals(15, latinThenCjk.cursorPosition)

        // Opening punctuation on left does not add a leading space; closing punctuation on right does not add a trailing space.
        val insideParens = FloatingTextInsertion.splice("()", 1, 1, "note")
        assertEquals("(note)", insideParens.fullText)
        assertEquals("note", insideParens.insertedText)
        assertEquals(5, insideParens.cursorPosition)

        val beforeExclamation = FloatingTextInsertion.splice("Hello!", 5, 5, "world")
        assertEquals("Hello world!", beforeExclamation.fullText)
        assertEquals(" world", beforeExclamation.insertedText)
        assertEquals(11, beforeExclamation.cursorPosition)

        val trailingPunctuation = FloatingTextInsertion.splice("Hello", 5, 5, "?")
        assertEquals("Hello?", trailingPunctuation.fullText)
        assertEquals("?", trailingPunctuation.insertedText)
        assertEquals(6, trailingPunctuation.cursorPosition)

        assertFalse(FloatingTextInsertion.needsSpaceBetween('(', 'a'))
        assertFalse(FloatingTextInsertion.needsSpaceBetween('a', '.'))
        assertFalse(FloatingTextInsertion.needsSpaceBetween(' ', 'a'))
        assertFalse(FloatingTextInsertion.needsSpaceBetween('你', '好'))
        assertTrue(FloatingTextInsertion.needsSpaceBetween('a', 'b'))
    }

    @Test fun blankTranscriptReturnsEmptySpliceAndRefusedPlan() {
        val spliced = FloatingTextInsertion.splice("Keep me", 4, 4, "   \t\n ")
        assertEquals("Keep me", spliced.fullText)
        assertEquals("", spliced.insertedText)
        assertEquals(4, spliced.cursorPosition)

        val plan = FloatingTextInsertion.plan(InsertionTarget(text = "Keep me"), "   ")
        assertFalse(plan.allowed)
        assertEquals(InsertionStrategy.REFUSED, plan.strategy)
        assertEquals(InsertionRefusalReason.EMPTY_TRANSCRIPT, plan.refusalReason)
        assertEquals("", plan.fullText)
        assertEquals("", plan.pasteText)
        assertEquals("", plan.clipboardText)
        assertEquals(0, plan.cursorPosition)
    }

    // --- FloatingTextInsertion: password refusal & strategy routing ---

    @Test fun refusesAllPasswordFieldVariantsStrictly() {
        val passwordTargets = listOf(
            InsertionTarget(isPassword = true),
            InsertionTarget(
                inputType = FloatingTextInsertion.TYPE_CLASS_TEXT or
                    FloatingTextInsertion.TYPE_TEXT_VARIATION_PASSWORD,
            ),
            InsertionTarget(
                inputType = FloatingTextInsertion.TYPE_CLASS_TEXT or
                    FloatingTextInsertion.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            ),
            InsertionTarget(
                inputType = FloatingTextInsertion.TYPE_CLASS_TEXT or
                    FloatingTextInsertion.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            ),
            InsertionTarget(
                inputType = FloatingTextInsertion.TYPE_CLASS_NUMBER or
                    FloatingTextInsertion.TYPE_NUMBER_VARIATION_PASSWORD,
            ),
        )
        for (target in passwordTargets) {
            assertTrue("Expected password guard for $target", FloatingTextInsertion.isPasswordField(target))
            val plan = FloatingTextInsertion.plan(target, "secret123")
            assertFalse(plan.allowed)
            assertEquals(InsertionStrategy.REFUSED, plan.strategy)
            assertEquals(InsertionRefusalReason.PASSWORD_FIELD, plan.refusalReason)
            assertEquals("", plan.fullText)
            assertEquals("", plan.pasteText)
            assertEquals("", plan.clipboardText)
            assertEquals(0, plan.cursorPosition)
        }

        // Ordinary text & number fields must NOT be flagged as password fields.
        assertFalse(FloatingTextInsertion.isPasswordField(false, FloatingTextInsertion.TYPE_CLASS_TEXT))
        assertFalse(FloatingTextInsertion.isPasswordField(false, FloatingTextInsertion.TYPE_CLASS_NUMBER))
        assertFalse(FloatingTextInsertion.isPasswordField(false, 0))
    }

    @Test fun routesInsertionStrategiesAndFallbacks() {
        // 1. Editable + SET_TEXT supported -> SET_TEXT.
        val setTextPlan = FloatingTextInsertion.plan(
            InsertionTarget(text = "Hi", selectionStart = 2, selectionEnd = 2, supportsSetText = true, supportsPaste = true),
            "there",
        )
        assertTrue(setTextPlan.allowed)
        assertEquals(InsertionStrategy.SET_TEXT, setTextPlan.strategy)
        assertEquals("Hi there", setTextPlan.fullText)
        assertEquals(" there", setTextPlan.pasteText)
        assertEquals("there", setTextPlan.clipboardText)
        assertEquals(8, setTextPlan.cursorPosition)
        assertNull(setTextPlan.refusalReason)

        // 2. Editable + SET_TEXT unsupported + paste supported -> PASTE_FALLBACK.
        val pastePlan = FloatingTextInsertion.plan(
            InsertionTarget(text = "Hi", selectionStart = 2, selectionEnd = 2, supportsSetText = false, supportsPaste = true),
            "there",
        )
        assertTrue(pastePlan.allowed)
        assertEquals(InsertionStrategy.PASTE_FALLBACK, pastePlan.strategy)
        assertEquals(" there", pastePlan.pasteText)
        assertEquals("there", pastePlan.clipboardText)

        // 3. Editable + neither SET_TEXT nor paste -> CLIPBOARD_ONLY.
        val clipboardOnlyEditable = FloatingTextInsertion.plan(
            InsertionTarget(text = "Hi", supportsSetText = false, supportsPaste = false),
            "there",
        )
        assertTrue(clipboardOnlyEditable.allowed)
        assertEquals(InsertionStrategy.CLIPBOARD_ONLY, clipboardOnlyEditable.strategy)
        assertEquals("there", clipboardOnlyEditable.clipboardText)

        // 4. Non-editable field -> CLIPBOARD_ONLY.
        val nonEditable = FloatingTextInsertion.plan(
            InsertionTarget(text = "Read only", isEditable = false, supportsSetText = true, supportsPaste = true),
            "copied text",
        )
        assertTrue(nonEditable.allowed)
        assertEquals(InsertionStrategy.CLIPBOARD_ONLY, nonEditable.strategy)
        assertEquals("copied text", nonEditable.clipboardText)

        // 5. Null target -> CLIPBOARD_ONLY.
        val nullTarget = FloatingTextInsertion.plan(null, "  standalone  ")
        assertTrue(nullTarget.allowed)
        assertEquals(InsertionStrategy.CLIPBOARD_ONLY, nullTarget.strategy)
        assertEquals("standalone", nullTarget.clipboardText)

        // 6. Runtime SET_TEXT failure fallback routing.
        assertEquals(
            InsertionStrategy.PASTE_FALLBACK,
            FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.SET_TEXT, supportsPaste = true),
        )
        assertEquals(
            InsertionStrategy.CLIPBOARD_ONLY,
            FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.SET_TEXT, supportsPaste = false),
        )
        assertEquals(
            InsertionStrategy.CLIPBOARD_ONLY,
            FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.PASTE_FALLBACK, supportsPaste = true),
        )
        assertEquals(
            InsertionStrategy.CLIPBOARD_ONLY,
            FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.CLIPBOARD_ONLY, supportsPaste = true),
        )
        assertEquals(
            InsertionStrategy.REFUSED,
            FloatingTextInsertion.fallbackAfterFailure(InsertionStrategy.REFUSED, supportsPaste = true),
        )
    }

    // --- FloatingBubbleStateMachine ---

    @Test fun stateMachineDrivesFullLifecycleAndGuards() {
        val sm = FloatingBubbleStateMachine()
        assertEquals(FloatingBubbleState.HIDDEN, sm.state)
        assertFalse(sm.isVisible)
        assertFalse(sm.isBusy)
        assertFalse(sm.isExpanded)
        assertNull(sm.statusMessage)

        // Cannot start recording, fail, cancel, or hide while hidden.
        assertFalse(sm.startRecording())
        assertFalse(sm.stopRecording())
        assertFalse(sm.cancel())
        assertFalse(sm.hide())
        assertFalse(sm.fail("ignored"))
        assertFalse(sm.finishInserted())
        assertFalse(sm.finishCopied())
        assertFalse(sm.dismissNotice())

        // HIDDEN -> IDLE.
        assertTrue(sm.show())
        assertEquals(FloatingBubbleState.IDLE, sm.state)
        assertTrue(sm.isVisible)
        assertFalse(sm.isBusy)
        assertFalse(sm.isExpanded)
        assertFalse(sm.show())
        assertFalse(sm.cancel())

        // IDLE -> RECORDING -> PROCESSING -> IDLE (happy path).
        assertTrue(sm.startRecording())
        assertEquals(FloatingBubbleState.RECORDING, sm.state)
        assertTrue(sm.isVisible)
        assertTrue(sm.isBusy)
        assertTrue(sm.isExpanded)
        assertFalse(sm.startRecording())
        // Non-forced hide must not abort an active recording.
        assertFalse(sm.hide(force = false))
        assertEquals(FloatingBubbleState.RECORDING, sm.state)

        assertTrue(sm.stopRecording())
        assertEquals(FloatingBubbleState.PROCESSING, sm.state)
        assertTrue(sm.isBusy)
        assertTrue(sm.isExpanded)
        assertFalse(sm.stopRecording())
        // Non-forced hide must not abort in-flight transcription.
        assertFalse(sm.hide(force = false))
        assertEquals(FloatingBubbleState.PROCESSING, sm.state)

        assertTrue(sm.finishInserted())
        assertEquals(FloatingBubbleState.IDLE, sm.state)
        assertFalse(sm.isBusy)
        assertFalse(sm.isExpanded)

        // RECORDING -> PROCESSING -> RESULT_COPIED -> IDLE.
        assertTrue(sm.startRecording())
        assertTrue(sm.stopRecording())
        assertTrue(sm.finishCopied("Copied to clipboard"))
        assertEquals(FloatingBubbleState.RESULT_COPIED, sm.state)
        assertEquals("Copied to clipboard", sm.statusMessage)
        assertTrue(sm.isExpanded)
        assertFalse(sm.isBusy)
        assertTrue(sm.dismissNotice())
        assertEquals(FloatingBubbleState.IDLE, sm.state)
        assertNull(sm.statusMessage)

        // IDLE -> RECORDING -> PROCESSING -> ERROR -> startRecording directly.
        assertTrue(sm.startRecording())
        assertTrue(sm.stopRecording())
        assertTrue(sm.fail("No paired device"))
        assertEquals(FloatingBubbleState.ERROR, sm.state)
        assertEquals("No paired device", sm.statusMessage)
        assertTrue(sm.isExpanded)
        assertTrue(sm.startRecording())
        assertEquals(FloatingBubbleState.RECORDING, sm.state)
        assertNull(sm.statusMessage)

        // Cancel returns RECORDING, PROCESSING, RESULT_COPIED, and ERROR to IDLE.
        assertTrue(sm.cancel())
        assertEquals(FloatingBubbleState.IDLE, sm.state)
        assertTrue(sm.startRecording())
        assertTrue(sm.stopRecording())
        assertTrue(sm.cancel())
        assertEquals(FloatingBubbleState.IDLE, sm.state)

        // Direct finishInserted / finishCopied from RECORDING (before stopRecording).
        assertTrue(sm.startRecording())
        assertTrue(sm.finishInserted())
        assertEquals(FloatingBubbleState.IDLE, sm.state)

        assertTrue(sm.startRecording())
        assertTrue(sm.finishCopied("Copied"))
        assertEquals(FloatingBubbleState.RESULT_COPIED, sm.state)
        assertTrue(sm.startRecording())
        assertEquals(FloatingBubbleState.RECORDING, sm.state)
        assertNull(sm.statusMessage)

        // Forced hide clears even active RECORDING.
        assertTrue(sm.hide(force = true))
        assertEquals(FloatingBubbleState.HIDDEN, sm.state)
        assertFalse(sm.isVisible)
        assertNull(sm.statusMessage)

        // Non-forced hide hides IDLE and transient notices.
        assertTrue(sm.show())
        assertTrue(sm.fail("Mic required"))
        assertTrue(sm.hide(force = false))
        assertEquals(FloatingBubbleState.HIDDEN, sm.state)
        assertNull(sm.statusMessage)

        // Non-default initial state starts immediately visible.
        val startedIdle = FloatingBubbleStateMachine(FloatingBubbleState.IDLE)
        assertTrue(startedIdle.isVisible)
        assertTrue(startedIdle.startRecording())
    }

    // --- BubbleGeometry: edge snap & vertical/horizontal clamp ---

    @Test fun snapsToNearestEdgeAndClampsWithinScreenBounds() {
        val bounds = BubbleBounds(
            screenWidth = 1080,
            screenHeight = 2400,
            bubbleWidth = 160,
            bubbleHeight = 160,
            horizontalMargin = 24,
            safeTop = 120,
            safeBottom = 200,
        )
        assertEquals(24, bounds.minX)
        assertEquals(896, bounds.maxX)
        assertEquals(120, bounds.minY)
        assertEquals(2040, bounds.maxY)

        // Left of center (midpoint = 300 + 80 = 380 < 540) -> LEFT.
        val left = BubbleGeometry.snapToNearestEdge(300, 900, bounds)
        assertEquals(BubblePosition(x = 24, y = 900, edge = BubbleEdge.LEFT), left)

        // Right of center (midpoint = 500 + 80 = 580 >= 540) -> RIGHT.
        val right = BubbleGeometry.snapToNearestEdge(500, 900, bounds)
        assertEquals(BubblePosition(x = 896, y = 900, edge = BubbleEdge.RIGHT), right)

        // Exact tie (midpoint = 460 + 80 = 540 == 540) -> RIGHT.
        val tie = BubbleGeometry.snapToNearestEdge(460, 900, bounds)
        assertEquals(BubblePosition(x = 896, y = 900, edge = BubbleEdge.RIGHT), tie)

        // Vertical clamping above safeTop and below safeBottom.
        assertEquals(BubblePosition(x = 24, y = 120, edge = BubbleEdge.LEFT), BubbleGeometry.snapToNearestEdge(-50, -300, bounds))
        assertEquals(BubblePosition(x = 896, y = 2040, edge = BubbleEdge.RIGHT), BubbleGeometry.snapToNearestEdge(1500, 5000, bounds))

        // Direct clamp checks both axes.
        assertEquals(24 to 120, BubbleGeometry.clamp(-10, 0, bounds))
        assertEquals(896 to 2040, BubbleGeometry.clamp(2000, 3000, bounds))
        assertEquals(400 to 1000, BubbleGeometry.clamp(400, 1000, bounds))

        // Re-docking an expanded pill on the right edge keeps it inside screen bounds.
        val expandedBounds = bounds.copy(bubbleWidth = 520)
        val dockedRight = BubbleGeometry.positionForEdge(BubbleEdge.RIGHT, 900, expandedBounds)
        assertEquals(BubblePosition(x = 536, y = 900, edge = BubbleEdge.RIGHT), dockedRight)

        // Default position clamps fraction to 0..1.
        assertEquals(120, BubbleGeometry.defaultPosition(bounds, BubbleEdge.LEFT, -1f).y)
        assertEquals(2040, BubbleGeometry.defaultPosition(bounds, BubbleEdge.RIGHT, 2f).y)
        val midDefault = BubbleGeometry.defaultPosition(bounds, BubbleEdge.RIGHT, 0.5f)
        assertEquals(BubblePosition(x = 896, y = 1080, edge = BubbleEdge.RIGHT), midDefault)

        // Degenerate oversized bubble never crashes coerceIn (max >= min).
        val tiny = BubbleBounds(screenWidth = 100, screenHeight = 100, bubbleWidth = 300, bubbleHeight = 300, horizontalMargin = 20, safeTop = 40, safeBottom = 40)
        assertEquals(20, tiny.minX)
        assertEquals(20, tiny.maxX)
        assertEquals(40, tiny.minY)
        assertEquals(40, tiny.maxY)
        assertEquals(20 to 40, BubbleGeometry.clamp(50, 50, tiny))
    }

    // --- BubbleTouchTracker: tap vs drag threshold ---

    @Test fun distinguishesTapFromDragUsingTouchSlop() {
        val bounds = BubbleBounds(screenWidth = 1080, screenHeight = 2400, bubbleWidth = 160, bubbleHeight = 160, horizontalMargin = 16, safeTop = 100, safeBottom = 100)
        val tracker = BubbleTouchTracker(touchSlop = 10f)

        // Small jitter within touchSlop -> TAP.
        tracker.onDown(rawX = 500f, rawY = 800f, windowX = 800, windowY = 700)
        assertNull(tracker.onMove(506f, 808f, bounds)) // hypot(6, 8) == 10.0 == touchSlop (not strictly greater)
        assertFalse(tracker.dragging)
        assertEquals(BubbleGestureOutcome.TAP, tracker.onUp(506f, 808f))

        // Diagonal movement exceeding touchSlop -> DRAG, with clamped coordinates.
        tracker.onDown(rawX = 500f, rawY = 800f, windowX = 800, windowY = 700)
        val moved = tracker.onMove(508f, 808f, bounds) // hypot(8, 8) ~= 11.31 > 10
        assertNotNull(moved)
        assertTrue(tracker.dragging)
        assertEquals(808 to 708, moved)

        // Moving back to the touch-down point stays a DRAG (hysteresis).
        val returned = tracker.onMove(500f, 800f, bounds)
        assertEquals(800 to 700, returned)
        assertTrue(tracker.dragging)
        assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(500f, 800f))

        // Direct jump on UP without MOVE still classifies as DRAG.
        tracker.onDown(rawX = 100f, rawY = 100f, windowX = 100, windowY = 100)
        assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(120f, 100f))

        // Cancel clears active state so stray moves are ignored.
        tracker.onDown(rawX = 100f, rawY = 100f, windowX = 100, windowY = 100)
        tracker.cancel()
        assertFalse(tracker.dragging)
        assertNull(tracker.onMove(200f, 200f, bounds))

        // Negative touchSlop is rejected up front.
        val invalid = runCatching { BubbleTouchTracker(-1f) }.exceptionOrNull()
        assertTrue(invalid is IllegalArgumentException)
    }

    // --- FloatingBubbleContract: accessibility service setting parsing & prefs constants ---

    @Test fun parsesEnabledAccessibilityServicesSettingAccurately() {
        assertEquals("voice_preferences", FloatingBubbleContract.PREFS_NAME)
        assertEquals("floating_bubble_enabled", FloatingBubbleContract.KEY_ENABLED)
        assertFalse(FloatingBubbleContract.DEFAULT_ENABLED)

        val pkg = "dev.munia.android"
        val isolatedPkg = "dev.munia.android.clouddev"

        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting(null, pkg))
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting("", pkg))
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting("   ", pkg))
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting("dev.munia.android/dev.munia.android.MuniaFloatingService", ""))

        // Full and shorthand entries for default package.
        assertTrue(FloatingBubbleContract.isServiceEnabledInSetting("dev.munia.android/dev.munia.android.MuniaFloatingService", pkg))
        assertTrue(FloatingBubbleContract.isServiceEnabledInSetting("dev.munia.android/.MuniaFloatingService", pkg))

        // Multiple colon-separated entries and whitespace tolerance.
        assertTrue(
            FloatingBubbleContract.isServiceEnabledInSetting(
                "com.example.other/.Helper : dev.munia.android/.MuniaFloatingService : com.foo/.Bar",
                pkg,
            ),
        )

        // Isolated .clouddev build matches its own package and does not cross-match prod.
        val cloudEntry = "$isolatedPkg/dev.munia.android.MuniaFloatingService"
        assertTrue(FloatingBubbleContract.isServiceEnabledInSetting(cloudEntry, isolatedPkg))
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting(cloudEntry, pkg))
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting("dev.munia.android/.MuniaFloatingService", isolatedPkg))

        // Wrong service class or malformed entries return false cleanly.
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting("dev.munia.android/.MuniaKeyboard", pkg))
        assertFalse(FloatingBubbleContract.isServiceEnabledInSetting("malformed:/slash/:dev.munia.android/", pkg))
    }
}

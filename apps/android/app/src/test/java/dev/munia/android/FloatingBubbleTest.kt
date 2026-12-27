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

    @Test fun blankTranscriptLeavesFieldUntouched() {
        val spliced = FloatingTextInsertion.splice("Keep me", 4, 4, "   \t\n ")
        assertEquals("Keep me", spliced.fullText)
        assertEquals("", spliced.insertedText)
        assertEquals(4, spliced.cursorPosition)

    }

    @Test fun refusesAllPasswordFieldVariantsStrictly() {
        with(FloatingTextInsertion) {
            assertTrue(isPasswordField(true))
            for (variation in listOf(TYPE_TEXT_VARIATION_PASSWORD, TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
                assertTrue(isPasswordField(false, TYPE_CLASS_TEXT or variation))
            }
            assertTrue(isPasswordField(false, TYPE_CLASS_NUMBER or TYPE_NUMBER_VARIATION_PASSWORD))
            assertFalse(isPasswordField(false, TYPE_CLASS_TEXT))
        }
    }

    @Test fun automaticRewriteRejectsRichCustomAndPasswordEditors() {
        val text = FloatingTextInsertion.TYPE_CLASS_TEXT
        assertTrue(FloatingTextInsertion.supportsPlainRewrite("android.widget.EditText", text, false))
        assertFalse(FloatingTextInsertion.supportsPlainRewrite("android.widget.EditText", text, true))
        assertFalse(FloatingTextInsertion.supportsPlainRewrite("android.webkit.WebView", text, false))
        assertFalse(FloatingTextInsertion.supportsPlainRewrite("android.widget.EditText",
            text or FloatingTextInsertion.TYPE_TEXT_VARIATION_WEB_PASSWORD, false))
    }

    @Test fun recognizesChromeTextareaWithoutTreatingOtherMultilineEditorsAsPlain() {
        val editor = "android.widget.EditText"
        fun permits(role: String?, multiline: Boolean = true, children: Int = 0, formatting: Boolean = false) =
            FloatingTextInsertion.supportsPlainRewrite(editor, 0, formatting, role, multiline, children)

        assertTrue(permits("textField"))
        assertFalse(permits("genericContainer"))
        assertFalse(permits(null))
        assertFalse(permits("textField", multiline = false))
        assertFalse(permits("textField", children = 1))
        assertFalse(permits("textField", formatting = true))
    }

    @Test fun aLateTranscriptCannotReplaceAPositionOrTextThatChanged() {
        val original = BubbleEditorSnapshot("Alpha beta", 5, 5)
        val result = BubbleResult()
        for (updated in listOf(original.copy(start = 10, end = 10), original.copy(text = "Alpha gamma"), null)) {
            assertFalse(result.deliver("dictated words") { original.insertion(updated, it) != null })
            assertEquals("dictated words", result.text)
            result.clear()
        }
        assertEquals("Alpha dictated words beta", original.insertion(original, "dictated words")!!.fullText)
        val unknown = original.copy(start = -1, end = -1)
        assertNull(unknown.insertion(unknown, "dictated words"))
    }

    @Test fun failedInsertKeepsRemainingChunksInOrderUntilDismissed() {
        val result = BubbleResult()
        assertTrue(result.deliver("Already inserted") { true })
        assertFalse(result.deliver("Still here") { false })
        assertFalse(result.deliver("too") { error("Cannot redirect later chunks") })
        assertEquals("Still here too", result.text)
        result.clear()
        assertFalse(result.pending)
        assertEquals("", result.text)
    }

    @Test fun textOfEarlierTakesWaitsUntilItIsCleared() {
        val result = BubbleResult()
        assertFalse(result.waiting)
        result.deliver("First,") { false }
        result.deliver("still first.") { false }
        result.startTake()
        assertTrue(result.waiting)
        assertFalse("the new take has no text yet", result.pending)
        assertEquals("First, still first.", result.text)

        assertTrue("earlier text does not hold up the new take", result.deliver("Inserted.") { true })
        result.deliver("Second.") { false }
        assertEquals(listOf("First, still first.", "Second."), result.texts)
        assertEquals("First, still first.\nSecond.", result.text)
        result.dropTake()
        assertEquals("First, still first.", result.text)
        result.startTake()
        assertEquals("First, still first.", result.text)
        result.clear()
        assertFalse(result.waiting)
        assertEquals("", result.text)
    }

    @Test fun aLateLiftDoesNotTurnAnEarlierReleaseIntoADrag() {
        val bounds = BubbleBounds(1080, 2400, 120, 120, 0, 0, 0, 0)
        fun release(dy: Float, liftedAt: Long, releasedAt: Long) = BubbleTouchTracker(10f, 40f, 20f, 100f).run {
            onDown(500f, 500f, 440, 440, 0, canDrag = true)
            onMove(500f, 500f + dy, 90, bounds)
            assertNotNull("the lift ran by the clock", onMove(500f, 500f + dy, liftedAt, bounds))
            onUp(500f, 500f + dy, releasedAt)
        }
        assertEquals(BubbleGestureOutcome.UP, release(-200f, liftedAt = 251, releasedAt = 200))
        assertEquals(BubbleGestureOutcome.TAP, release(0f, liftedAt = 300, releasedAt = 180))
        assertEquals(BubbleGestureOutcome.DRAG, release(-200f, liftedAt = 251, releasedAt = 260))
        assertEquals(BubbleGestureOutcome.DRAG, release(0f, liftedAt = 300, releasedAt = 310))
    }

    @Test fun aSecondCopyOfInsertedTextGoesWithTheNextTake() {
        val result = BubbleResult()
        result.offerCopy("In the field.")
        assertEquals("In the field.", result.text)
        result.startTake()
        assertFalse(result.waiting)

        result.deliver("Not inserted.") { false }
        result.startTake()
        result.offerCopy("In the field.")
        assertEquals(listOf("Not inserted."), result.texts)
    }

    @Test fun focusLossPermanentlyInvalidatesTheOriginalDestination() {
        val start = BubbleField(1, "editor", 12)
        for (other in listOf(start.copy(window = 2), start.copy(owner = "other"), start.copy(node = 13))) {
            val destination = BubbleDestination(start)
            assertTrue(destination.accepts(start.copy()))
            assertFalse(destination.accepts(other))
            assertFalse(destination.accepts(start))
        }
    }

    @Test fun anUnknownFocusDoesNotInvalidateTheFallbackDestination() {
        val field = BubbleField(1, "editor", 12)
        val destination = BubbleDestination(field)
        assertFalse(destination.accepts(null))
        assertTrue(destination.accepts(field))
        destination.invalidate()
        assertFalse(destination.accepts(field))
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
        assertFalse(sm.finishPending())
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

        // RECORDING -> PROCESSING -> RESULT_PENDING -> IDLE.
        assertTrue(sm.startRecording())
        assertTrue(sm.stopRecording())
        assertTrue(sm.finishPending())
        assertEquals(FloatingBubbleState.RESULT_PENDING, sm.state)
        assertNull(sm.statusMessage)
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

        // Cancel returns RECORDING, PROCESSING, RESULT_PENDING, and ERROR to IDLE.
        assertTrue(sm.cancel())
        assertEquals(FloatingBubbleState.IDLE, sm.state)
        assertTrue(sm.startRecording())
        assertTrue(sm.stopRecording())
        assertTrue(sm.cancel())
        assertEquals(FloatingBubbleState.IDLE, sm.state)

        // Direct finishInserted / finishPending from RECORDING (before stopRecording).
        assertTrue(sm.startRecording())
        assertTrue(sm.finishInserted())
        assertEquals(FloatingBubbleState.IDLE, sm.state)

        assertTrue(sm.startRecording())
        assertTrue(sm.finishPending())
        assertEquals(FloatingBubbleState.RESULT_PENDING, sm.state)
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
        val expandedBounds = bounds.copy(bubbleWidth = 520, visibleSize = 520)
        val dockedRight = BubbleGeometry.positionForEdge(BubbleEdge.RIGHT, 900, expandedBounds)
        assertEquals(BubblePosition(x = 536, y = 900, edge = BubbleEdge.RIGHT), dockedRight)

        assertEquals(120, BubbleGeometry.dock(bounds, BubbleEdge.LEFT, 0f).y)
        assertEquals(2040, BubbleGeometry.dock(bounds, BubbleEdge.RIGHT, 1f).y)
        assertEquals(1042, BubbleGeometry.dock(bounds, BubbleEdge.RIGHT, .52f).y)

        // Degenerate oversized bubble never crashes coerceIn (max >= min).
        val tiny = BubbleBounds(screenWidth = 100, screenHeight = 100, bubbleWidth = 300, bubbleHeight = 300, horizontalMargin = 20, safeTop = 40, safeBottom = 40)
        assertEquals(20, tiny.minX)
        assertEquals(20, tiny.maxX)
        assertEquals(40, tiny.minY)
        assertEquals(40, tiny.maxY)
        assertEquals(20 to 40, BubbleGeometry.clamp(50, 50, tiny))
    }

    @Test fun swipesUseTheReleaseDirectionAndReturningToStartDoesNothing() {
        val bounds = BubbleBounds(1080, 2400, 160, 160)
        val tracker = BubbleTouchTracker(10f, 38f, 16f, 88f)
        tracker.onDown(100f, 100f, 50, 60, 0, canDrag = true)
        assertNull(tracker.onMove(106f, 108f, 100, bounds))
        assertEquals(BubbleGestureOutcome.TAP, tracker.onUp(106f, 108f, 200))

        tracker.onDown(100f, 100f, 50, 60, 0, canDrag = true)
        assertNull(tracker.onMove(100f, 160f, 100, bounds))
        assertNull(tracker.onMove(100f, 100f, 520, bounds))
        assertEquals(BubbleGestureOutcome.NONE, tracker.onUp(100f, 100f, 550))

        for ((end, gesture) in listOf(
            (100f to 150f) to BubbleGestureOutcome.DOWN,
            (100f to 50f) to BubbleGestureOutcome.UP,
            (150f to 100f) to BubbleGestureOutcome.RIGHT,
            (50f to 100f) to BubbleGestureOutcome.LEFT,
        )) {
            tracker.onDown(100f, 100f, 50, 60, 0, canDrag = true)
            assertEquals(gesture, tracker.onUp(end.first, end.second, 140))
        }
    }

    @Test fun quickFlicksAndShortSlowSwipesRemainActions() {
        val bounds = BubbleBounds(400, 800, 60, 60)
        val tracker = BubbleTouchTracker(10f, 38f, 16f, 88f)
        tracker.onDown(50f, 50f, 10, 200, 0, canDrag = true)
        assertNull(tracker.onMove(50f, 180f, 220, bounds))
        assertEquals(BubbleGestureOutcome.DOWN, tracker.onUp(50f, 180f, 250))

        tracker.onDown(50f, 50f, 10, 200, 0, canDrag = true)
        assertNull(tracker.onMove(50f, 138f, 350, bounds))
        assertTrue(tracker.revealHints(50f, 138f))
        assertEquals(BubbleGestureOutcome.DOWN, tracker.onUp(50f, 138f, 420))
    }

    @Test fun idlePullBreaksFreeAndNeverFiresAnActionEvenIfItReturnsToStart() {
        val bounds = BubbleBounds(400, 800, 60, 60)
        val tracker = BubbleTouchTracker(10f, 38f, 16f, 88f)
        tracker.onDown(50f, 50f, 10, 200, 0, canDrag = true)
        assertNull(tracker.onMove(150f, 50f, 249, bounds))
        assertEquals(110 to 200, tracker.onMove(150f, 50f, 250, bounds))
        assertFalse(tracker.revealHints(150f, 50f))
        assertEquals(BubbleGestureOutcome.NONE, tracker.selection(150f, 50f))
        val (x, y) = tracker.dropPosition(350f, 90f, bounds)
        assertEquals(BubblePosition(340, 240, BubbleEdge.RIGHT), BubbleGeometry.snapToNearestEdge(x, y, bounds))
        assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(50f, 50f, 400))

        tracker.onDown(50f, 50f, 10, 200, 0, canDrag = true)
        assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(50f, 150f, 300))
    }

    @Test fun idleHoldToleratesSixteenDpOfWobbleButBusyBubbleCannotLift() {
        val bounds = BubbleBounds(400, 800, 60, 60)
        val tracker = BubbleTouchTracker(10f, 38f, 16f, 88f)
        tracker.onDown(50f, 50f, 10, 200, 0, canDrag = true)
        assertNull(tracker.onMove(66f, 50f, 160, bounds))
        assertFalse(tracker.liftIfHeld(299))
        assertTrue(tracker.liftIfHeld(300))
        assertEquals(310 to 240, tracker.onMove(350f, 90f, 310, bounds))
        assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(350f, 90f, 400))

        tracker.onDown(50f, 50f, 10, 200, 0, canDrag = false)
        assertFalse(tracker.liftIfHeld(300))
        assertNull(tracker.onMove(50f, 180f, 450, bounds))
        assertEquals(BubbleGestureOutcome.DOWN, tracker.onUp(50f, 180f, 500))
    }

    @Test fun visualSizeRespectsTheRangeWhileItsSmallTouchTargetsStayAtLeast48Dp() {
        assertEquals(38, bubbleSize(0))
        assertEquals(46, bubbleSize(BUBBLE_SIZE_DEFAULT_DP))
        assertEquals(64, bubbleSize(100))
        assertEquals(48, bubbleTouchDp(38))
        assertEquals(48, bubbleTouchDp(46))
        assertEquals(64, bubbleTouchDp(64))
    }

    @Test fun drawnCircleTouchesTheSafeEdgeAtBothSizesAndFractionalDensity() {
        for (size in listOf(38, 64)) {
            val touch = bubbleTouchDp(size)
            for ((leftInset, rightInset) in listOf(0 to 0, 32 to 0, 0 to 48)) {
                val bounds = BubbleBounds(400, 800, touch, touch,
                    safeLeft = leftInset, safeRight = rightInset, visibleSize = size)
                val left = BubbleGeometry.dock(bounds, BubbleEdge.LEFT, .55f)
                val right = BubbleGeometry.dock(bounds, BubbleEdge.RIGHT, .55f)
                val diameter = size + .25f
                assertEquals(left.y, right.y)
                assertEquals(leftInset.toFloat(), BubbleGeometry.centerX(bounds, BubbleEdge.LEFT, diameter) - diameter / 2)
                assertEquals(400f - rightInset, BubbleGeometry.centerX(bounds, BubbleEdge.RIGHT, diameter) + diameter / 2)
                assertEquals(left.x - 13, bubbleHitX(left, 13))
                assertEquals(right.x + 13, bubbleHitX(right, 13))
            }
        }
    }

    @Test fun defaultBottomIs55PercentInPortraitAnd40InLandscape() {
        val portrait = BubbleBounds(400, 800, 48, 48, safeTop = 28, safeBottom = 24, visibleSize = 46)
        val landscape = BubbleBounds(820, 330, 48, 48, safeTop = 25, safeBottom = 20, visibleSize = 46)
        assertEquals(439, BubbleGeometry.dock(portrait, BubbleEdge.RIGHT, BUBBLE_DEFAULT_PORTRAIT_FRACTION).y + 47)
        assertEquals(139, BubbleGeometry.dock(landscape, BubbleEdge.LEFT, BUBBLE_DEFAULT_LANDSCAPE_FRACTION).y + 47)
        val base = BubbleGeometry.dock(landscape, BubbleEdge.LEFT, .6f)
        assertEquals(25, BubbleGeometry.avoidingKeyboard(base, landscape, bottomLimit = 45).y)
    }

    @Test fun anyOnScreenDropRoundTripsThroughItsFraction() {
        for (nav in listOf(24, 48)) for (size in listOf(38, 64)) {
            val touch = bubbleTouchDp(size)
            val bounds = BubbleBounds(400, 800, touch, touch, safeTop = 28, safeBottom = nav, visibleSize = size)
            for (y in bounds.minY..bounds.maxY) {
                val saved = BubbleGeometry.bottomFraction(bounds, y)
                assertEquals(y, BubbleGeometry.dock(bounds, BubbleEdge.LEFT, saved).y)
            }
        }
    }

    @Test fun closeAndReopenFramesCannotMoveABaseAboveTheKeyboard() {
        val avoidance = BubbleKeyboardAvoidance()
        val closingFrames = listOf(
            BubbleKeyboard.Bottom(1517), BubbleKeyboard.Bottom(1680), BubbleKeyboard.Bottom(1680),
            BubbleKeyboard.Bottom(1860), BubbleKeyboard.Unknown, BubbleKeyboard.Clear,
        )
        var now = 0L
        repeat(20) {
            for (keyboard in closingFrames + closingFrames.reversed()) {
                assertNull(avoidance.observe(keyboard, 1300, 22, now))
                assertNull(avoidance.bottomLimit)
                now += 80
            }
        }
    }

    @Test fun coveredBaseAlwaysReturnsExactlyAfter20CyclesAndAnUncertainFrameCancelsTheCountdown() {
        val avoidance = BubbleKeyboardAvoidance()
        val bounds = BubbleBounds(1080, 2400, 132, 132, safeTop = 72, safeBottom = 72, visibleSize = 126)
        val base = BubbleGeometry.dock(bounds, BubbleEdge.RIGHT, .80f)
        val baseBottom = base.y + bounds.visualBottomOffset
        fun sample(keyboard: BubbleKeyboard, time: Long) =
            avoidance.observe(keyboard, baseBottom, 22, time)
        repeat(20) {
            val now = it * 2_000L
            assertNull(sample(BubbleKeyboard.Bottom(1517), now))
            assertEquals(1495, avoidance.bottomLimit)
            assertEquals(1495, BubbleGeometry.avoidingKeyboard(base, bounds, avoidance.bottomLimit).y + bounds.visualBottomOffset)
            assertEquals(400L, sample(BubbleKeyboard.Clear, now + 80))
            assertNull(sample(BubbleKeyboard.Unknown, now + 479))
            assertEquals(1495, avoidance.bottomLimit)
            assertEquals(400L, sample(BubbleKeyboard.Clear, now + 480))
            assertEquals(1L, sample(BubbleKeyboard.Clear, now + 879))
            assertNull(sample(BubbleKeyboard.Clear, now + 880))
            assertEquals(base, BubbleGeometry.avoidingKeyboard(base, bounds, avoidance.bottomLimit))
        }
    }

    @Test fun tallerKeyboardRaisesImmediatelyAndShorterOneNeeds400MsWithoutTouch() {
        val avoidance = BubbleKeyboardAvoidance()
        assertNull(avoidance.observe(BubbleKeyboard.Bottom(1500), 1800, 22, 0))
        assertNull(avoidance.observe(BubbleKeyboard.Bottom(1250), 1800, 22, 100))
        assertEquals(1228, avoidance.bottomLimit)
        assertEquals(400L, avoidance.observe(BubbleKeyboard.Bottom(1500), 1800, 22, 150))
        avoidance.pause()
        assertEquals(400L, avoidance.observe(BubbleKeyboard.Bottom(1500), 1800, 22, 800))
        assertEquals(1228, avoidance.bottomLimit)
        assertNull(avoidance.observe(BubbleKeyboard.Bottom(1500), 1800, 22, 1200))
        assertEquals(1478, avoidance.bottomLimit)
    }

    @Test fun swipeFeedbackResistsAndMirrorsOnlyTheInwardDirection() {
        val right = bubbleResistedOffset(-92f, 2f, 1f, BubbleEdge.RIGHT, idle = true)
        val left = bubbleResistedOffset(92f, 2f, 1f, BubbleEdge.LEFT, idle = true)
        assertEquals(right.x, -left.x, .001f)
        assertEquals(right.y, left.y, .001f)
        assertTrue(kotlin.math.abs(right.x) < 46f)
        val outward = bubbleResistedOffset(92f, 2f, 1f, BubbleEdge.RIGHT, idle = true)
        assertTrue(outward.x < left.x / 2)
    }

    @Test fun idleGesturesUseTheDefaultModeAndOpenSettingsOnlyInward() {
        val machine = FloatingBubbleStateMachine(FloatingBubbleState.IDLE)
        fun action(gesture: BubbleGestureOutcome, mode: VoiceMode = VoiceMode.DICTATE, edge: BubbleEdge = BubbleEdge.RIGHT) =
            machine.action(gesture, mode, edge)

        assertEquals(BubbleAction.DICTATE, action(BubbleGestureOutcome.TAP))
        assertEquals(BubbleAction.TRANSLATE, action(BubbleGestureOutcome.TAP, VoiceMode.TRANSLATE))
        assertEquals(BubbleAction.DICTATE, action(BubbleGestureOutcome.DOWN, VoiceMode.TRANSLATE))
        assertEquals(BubbleAction.TRANSLATE, action(BubbleGestureOutcome.UP))
        assertEquals(BubbleAction.SETTINGS, action(BubbleGestureOutcome.LEFT))
        assertEquals(BubbleAction.SETTINGS, action(BubbleGestureOutcome.RIGHT, edge = BubbleEdge.LEFT))
        assertNull(action(BubbleGestureOutcome.RIGHT))
        assertNull(action(BubbleGestureOutcome.LEFT, edge = BubbleEdge.LEFT))
        assertNull(action(BubbleGestureOutcome.NONE))
        assertEquals(7, machine.availableActions(polishing = false).size)
    }

    @Test fun everyPopupLeavesTheIdleControlsWorking() {
        val popups = mapOf<FloatingBubbleState, FloatingBubbleStateMachine.() -> Unit>(
            FloatingBubbleState.ERROR to { fail("No speech recognised.") },
            FloatingBubbleState.RESULT_NOTICE to { note("Raw text inserted.") },
            FloatingBubbleState.RESULT_PENDING to { startRecording(); finishPending() },
        )
        val idle = FloatingBubbleStateMachine(FloatingBubbleState.IDLE)
        for ((state, show) in popups) {
            val machine = FloatingBubbleStateMachine(FloatingBubbleState.IDLE).apply(show)
            assertEquals(state, machine.state)
            assertTrue(machine.state.hasPopup && machine.state.isReady && machine.isExpanded)
            for (gesture in BubbleGestureOutcome.entries) for (edge in BubbleEdge.entries) for (mode in VoiceMode.entries) {
                assertEquals("$state $gesture", idle.action(gesture, mode, edge), machine.action(gesture, mode, edge))
            }
            assertEquals(idle.availableActions(polishing = false), machine.availableActions(polishing = false))
            assertTrue("$state", machine.startRecording())
            assertNull(machine.statusMessage)
        }
    }

    @Test fun aTouchKeepsItsMeaningWhenAPopupClosesButNotWhenATakeEnds() {
        val ready = FloatingBubbleState.entries.filter { it.isReady }
        assertEquals(4, ready.size)
        for (before in ready) for (after in ready) assertTrue(after.sameControls(before))
        val others = FloatingBubbleState.entries - ready.toSet()
        for (other in others) {
            assertTrue(other.sameControls(other))
            for (state in ready) assertFalse(other.sameControls(state) || state.sameControls(other))
        }
        assertFalse(FloatingBubbleState.RECORDING.sameControls(FloatingBubbleState.PROCESSING))
    }

    @Test fun waitingTextComesBackHoweverTheNextTakeEnds() {
        var waiting = true
        val machine = FloatingBubbleStateMachine(textWaiting = { waiting })
        fun take(end: FloatingBubbleStateMachine.() -> Unit): Pair<FloatingBubbleState, String?> {
            assertTrue(machine.startRecording())
            machine.end()
            return machine.state to machine.statusMessage
        }
        assertTrue(machine.show())
        assertEquals("shown again after the bubble was hidden", FloatingBubbleState.RESULT_PENDING, machine.state)
        assertEquals(FloatingBubbleState.RESULT_PENDING to null, take { finishInserted() })
        assertEquals(FloatingBubbleState.RESULT_PENDING to "Note", take { finishInserted(); note("Note") })
        assertEquals(FloatingBubbleState.RESULT_PENDING to null, take { cancel() })
        assertEquals(FloatingBubbleState.RESULT_PENDING to "No speech", take { stopRecording(); fail("No speech") })
        assertEquals(FloatingBubbleState.RESULT_PENDING to null, take { finishPending() })
        assertTrue(machine.dismissNotice())
        assertEquals(FloatingBubbleState.IDLE, machine.state)
        waiting = false
        assertEquals(FloatingBubbleState.IDLE to null, take { finishInserted() })
        assertEquals(FloatingBubbleState.ERROR to "No speech", take { fail("No speech") })
    }

    @Test fun recordingAndWorkingGesturesNeverStartADifferentMode() {
        val machine = FloatingBubbleStateMachine(FloatingBubbleState.IDLE)
        fun action(gesture: BubbleGestureOutcome) = machine.action(gesture, VoiceMode.TRANSLATE, BubbleEdge.RIGHT)
        assertTrue(machine.startRecording())
        assertEquals(BubbleAction.FINISH, action(BubbleGestureOutcome.TAP))
        assertEquals(BubbleAction.CANCEL, action(BubbleGestureOutcome.UP))
        assertEquals(BubbleAction.CANCEL, action(BubbleGestureOutcome.DOWN))
        assertNull(action(BubbleGestureOutcome.LEFT))
        assertNull(action(BubbleGestureOutcome.DRAG))
        assertEquals(listOf(BubbleAction.FINISH, BubbleAction.CANCEL), machine.availableActions(polishing = true))

        assertTrue(machine.stopRecording())
        assertNull(action(BubbleGestureOutcome.TAP))
        assertEquals(BubbleAction.CANCEL, action(BubbleGestureOutcome.UP))
        assertEquals(BubbleAction.CANCEL, action(BubbleGestureOutcome.DOWN))
        assertNull(action(BubbleGestureOutcome.LEFT))
        assertEquals(listOf(BubbleAction.CANCEL), machine.availableActions(polishing = false))
        assertEquals(listOf(BubbleAction.CANCEL, BubbleAction.USE_RAW), machine.availableActions(polishing = true))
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

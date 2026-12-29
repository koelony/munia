package dev.munia.android

import android.animation.ValueAnimator
import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BubbleGuideArtTest {
    @Test fun dragHoldsPressureAfterRippleAndReboundsOnlyOnRelease() {
        fun sample(t: Float) = GuidePress(t, .16f, .74f, 5000f)
        assertEquals(1f, sample(.05f).scale, 0f)
        assertTrue(sample(.18f).ripple in 0.1f..0.9f)
        assertEquals(1f, sample(.73f).pressure, 0f)
        assertEquals(.87f, sample(.73f).scale, .001f)
        assertTrue(sample(.765f).scale > 1f)
        assertEquals(0f, sample(.80f).pressure, 0f)
        assertEquals(1f, sample(.80f).scale, .001f)
    }

    @Test fun pageIndicatorsMatchTheOrderAnnouncedToScreenReaders() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val flow = OnboardingFlow(true, true, listOf(OnboardingStep.TALK))
            for (number in 1..5) {
                val page = OnboardingView(activity, OnboardingPageState(flow.step)).build()
                val matches = arrayListOf<View>()
                page.findViewsWithText(matches, activity.getString(R.string.bubble_guide_page, number, 5),
                    View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                assertEquals(5, (matches.single() as ViewGroup).childCount)
                if (flow.step == OnboardingStep.HOLD) {
                    matches.clear()
                    page.findViewsWithText(matches, activity.getString(R.string.hold_to_talk_guide_description),
                        View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    assertTrue(matches.single() is BubbleGuideArt)
                }
                flow.advance()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "zh-rHK")
    fun cantoneseHoldGuideUsesTheCurrentPageCountAndBuildsUpItsExample() {
        Robolectric.buildActivity(Activity::class.java).use { controller ->
            val activity = controller.setup().get()
            val page = OnboardingView(activity, OnboardingPageState(OnboardingStep.HOLD)).build()
            val matches = arrayListOf<View>()
            page.findViewsWithText(matches, "按住講嘢", View.FIND_VIEWS_WITH_TEXT)
            assertTrue(matches.isNotEmpty())
            matches.clear()
            page.findViewsWithText(matches, "浮動掣教學，第 2 頁，共 ${bubbleGuideSteps.size} 頁",
                View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            assertEquals(bubbleGuideSteps.size, (matches.single() as ViewGroup).childCount)
            val drafts = listOf(R.string.guide_hold_start, R.string.guide_hold_more,
                R.string.guide_hold_draft, R.string.guide_hold_settled).map { activity.getString(it) }
            assertTrue(drafts.zipWithNext().all { (before, after) -> after.startsWith(before) && after != before })
            assertEquals("今晚六點見。", drafts.last())
            assertEquals("或者", activity.getString(R.string.guide_hold_extra))
        }
    }

    @Test fun disabledAnimationsKeepEachVisiblePageOnItsStaticFrame() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        fun setScale(scale: Float) = ReflectionHelpers.callStaticMethod<Void>(ValueAnimator::class.java,
            "setDurationScale", ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
        val previous = ValueAnimator.getDurationScale()
        try {
            setScale(0f)
            for ((page, frame) in listOf(OnboardingStep.TALK to .575f, OnboardingStep.HOLD to .26f,
                OnboardingStep.GESTURES to .51f,
                OnboardingStep.MOVE to .65f, OnboardingStep.TROUBLE to .623f)) {
                val guide = BubbleGuideArt(activity.get(), page)
                activity.get().setContentView(guide)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                assertEquals(frame, guide.progress, 0f)
            }
        } finally {
            activity.pause().stop().destroy()
            setScale(previous)
        }
    }
}

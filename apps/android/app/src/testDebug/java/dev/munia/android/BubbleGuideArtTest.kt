package dev.munia.android

import android.animation.ValueAnimator
import android.app.Activity
import android.os.Looper
import java.time.Duration
import org.junit.Assert.assertEquals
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
    @Test fun disabledAnimationsKeepEachVisiblePageOnItsStaticFrame() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        fun setScale(scale: Float) = ReflectionHelpers.callStaticMethod<Void>(ValueAnimator::class.java,
            "setDurationScale", ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
        val previous = ValueAnimator.getDurationScale()
        try {
            setScale(0f)
            for ((page, frame) in listOf(OnboardingStep.TALK to .43f, OnboardingStep.GESTURES to .51f,
                OnboardingStep.MOVE to .76f, OnboardingStep.TROUBLE to .50f)) {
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

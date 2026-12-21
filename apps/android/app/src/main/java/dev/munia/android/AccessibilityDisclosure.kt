package dev.munia.android

import android.content.Context

/**
 * The prominent disclosure for the floating bubble's AccessibilityService. Onboarding and Settings show
 * these paragraphs before Android's Accessibility settings open, with a way to decline.
 */
internal val accessibilityDisclosureParagraphs = listOf(
    R.string.floating_settings_access_explanation,
    R.string.floating_access_stays_local,
    R.string.floating_access_passwords,
)

internal fun accessibilityDisclosure(context: Context): String =
    accessibilityDisclosureParagraphs.joinToString("\n\n") { context.getString(it) }

package dev.munia.android

import android.content.Context

internal data class ReleaseNotes(val version: String?, val changes: List<String>)

/** Newest first. Resolve strings each time Home opens so they follow the app language. */
internal fun Context.androidNews(
    cloud: Boolean = BuildConfig.CLOUD_INTEGRATION,
): List<ReleaseNotes> = listOf(
    ReleaseNotes(
        version = "0.2.2",
        changes = if (cloud) {
            listOf(getString(R.string.news_hold_guide), getString(R.string.news_complete_guide))
        } else {
            listOf(getString(R.string.news_no_changes))
        },
    ),
    ReleaseNotes(
        version = "0.2.1",
        changes = if (cloud) {
            listOf(getString(R.string.news_hold_guide), getString(R.string.news_home))
        } else {
            listOf(getString(R.string.news_no_changes))
        },
    ),
    ReleaseNotes(
        version = "0.2.0",
        changes = buildList {
            if (cloud) {
                add(getString(R.string.news_hold))
                add(getString(R.string.news_polish))
            }
            add(getString(R.string.news_language))
            if (cloud) add(getString(R.string.news_keyboard))
        },
    ),
    ReleaseNotes(
        version = "0.1.1",
        changes = if (cloud) {
            listOf(getString(R.string.news_speed), getString(R.string.news_quota))
        } else {
            listOf(getString(R.string.news_no_changes))
        },
    ),
    ReleaseNotes(
        version = "0.1.0",
        changes = buildList {
            add(getString(R.string.news_dictionary))
            add(getString(R.string.news_appearance))
            if (cloud) add(getString(R.string.news_sync))
        },
    ),
)

// Local builds can still carry an older source version. Never reuse it on the pending page.
internal fun Context.newsVersion(entry: ReleaseNotes, releases: List<ReleaseNotes>): String =
    entry.version ?: BuildConfig.VERSION_NAME.takeUnless { name -> releases.any { it.version == name } }
        ?: getString(R.string.news_unreleased)

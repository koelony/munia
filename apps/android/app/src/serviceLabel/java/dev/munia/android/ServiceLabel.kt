package dev.munia.android

import android.content.Context

/**
 * Gradle compiles this only into Cloud builds that aren't on production, so a test build of Munia
 * against staging can be told apart from the public app. Production builds use the stub.
 */
internal fun serviceNotice(context: Context): ServiceNotice? {
    val staging = BuildConfig.KOEL_ENVIRONMENT == "staging"
    return ServiceNotice(
        badge = context.getString(R.string.service_label_badge),
        title = context.getString(if (staging) R.string.service_label_staging else R.string.service_label_dev),
        detail = context.getString(if (staging) R.string.service_label_staging_detail else R.string.service_label_dev_detail),
    )
}

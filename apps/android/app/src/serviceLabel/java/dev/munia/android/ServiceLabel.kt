package dev.munia.android

import android.content.Context

/**
 * Gradle compiles this only into Cloud builds that aren't on production, so a test build of Munia
 * against staging can be told apart from the public app. Production builds use the stub.
 */
internal fun serviceNotice(context: Context): ServiceNotice? =
    if (BuildConfig.KOEL_ENVIRONMENT == "staging") {
        ServiceNotice(context.getString(R.string.service_label_staging), context.getString(R.string.service_label_staging_detail))
    } else {
        ServiceNotice(context.getString(R.string.service_label_dev), context.getString(R.string.service_label_dev_detail))
    }

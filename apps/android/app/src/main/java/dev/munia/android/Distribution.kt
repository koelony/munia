package dev.munia.android

/** Where people get this build, set by the `distribution` Gradle property. */
internal enum class Distribution(val id: String) {
    /** The open-source APK from GitHub. */
    GHOS("ghos"),

    /** The bundle for Google Play, whose payments policy forbids links to other payment pages. */
    GOOGLE_PLAY("google-play");

    companion object {
        val current = entries.first { it.id == BuildConfig.DISTRIBUTION }
    }
}

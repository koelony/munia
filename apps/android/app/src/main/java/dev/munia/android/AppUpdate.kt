package dev.munia.android

import org.json.JSONObject

/** How far the next version has got on this phone. */
internal enum class UpdateStage { AVAILABLE, DOWNLOADING, READY, FAILED }

/**
 * A newer version than this one. [required] is set when this version is older than the oldest one
 * still supported, and holds that oldest version.
 */
internal data class AppUpdate(
    val stage: UpdateStage = UpdateStage.AVAILABLE,
    val version: String? = null,
    val required: String? = null,
    val percent: Int = 0,
    val source: Distribution = Distribution.current,
)

/** What the website says about Munia's releases: the newest one, and the oldest one still supported. */
internal data class ReleaseVersions(val latest: String, val required: String?)

/** What the app store offers this phone. [key] tells one offered version from the next. */
internal data class StoreUpdate(val stage: UpdateStage, val key: String, val percent: Int = 0)

internal fun readReleaseVersions(body: String): ReleaseVersions? = runCatching {
    val json = JSONObject(body)
    val latest = json.getString("latest")
    val required = json.optString("required").ifEmpty { null }
    ReleaseVersions(latest, required).takeIf { listOfNotNull(latest, required).all(RELEASE_NAME::matches) }
}.getOrNull()

/**
 * The update to show, if any. Google Play decides which version a phone can get, so a required
 * version never locks anyone out while Google still reviews it.
 */
internal fun updateFor(
    installed: String, releases: ReleaseVersions?, store: StoreUpdate?, source: Distribution = Distribution.current,
): AppUpdate? {
    val required = releases?.required?.takeIf { isOlderVersion(installed, it) }
    if (source == Distribution.GOOGLE_PLAY)
        return store?.let { AppUpdate(it.stage, required = required, percent = it.percent, source = source) }
    val latest = releases?.latest?.takeIf { isOlderVersion(installed, it) } ?: return null
    return AppUpdate(version = latest, required = required, source = source)
}

private val RELEASE_NAME = Regex("""\d{1,4}\.\d{1,4}\.\d{1,4}""")

/** Compares release names such as 0.2.10. A name that isn't three numbers is never older. */
internal fun isOlderVersion(version: String, than: String): Boolean {
    fun parts(name: String) = name.takeIf(RELEASE_NAME::matches)?.split('.')?.map(String::toInt)
    val own = parts(version) ?: return false
    val other = parts(than) ?: return false
    return compareValuesBy(own, other, { it[0] }, { it[1] }, { it[2] }) < 0
}

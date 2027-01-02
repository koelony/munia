package dev.munia.android

/** Names the Koel Cloud service of a build that isn't on production. Production builds have none. */
internal data class ServiceNotice(val badge: String, val title: String, val detail: String)

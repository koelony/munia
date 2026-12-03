package dev.munia.android

internal enum class AccountRelayCopy(val title: String, val help: String, val action: String) {
    SIGNED_OUT(
        "Use Koel Cloud for seamless relay",
        "Connect your devices from anywhere.",
        "Open Account",
    ),
    SIGNED_IN(
        "Koel Cloud connected",
        "Manage your connected devices.",
        "Manage account",
    );

    companion object {
        fun forSession(signedIn: Boolean): AccountRelayCopy = if (signedIn) SIGNED_IN else SIGNED_OUT
    }
}

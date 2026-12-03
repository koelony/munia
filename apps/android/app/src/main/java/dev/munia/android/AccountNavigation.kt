package dev.munia.android

internal enum class AccountEntry(val backLabel: String, val requestsPairing: Boolean = false) {
    SETTINGS("Settings"),
    RELAY("Relay devices"),
    PAIRING("Relay devices", requestsPairing = true);

    companion object {
        const val EXTRA = "dev.munia.android.ACCOUNT_ENTRY"

        fun fromExtra(value: String?): AccountEntry = entries.firstOrNull { it.name == value } ?: SETTINGS
    }
}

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

package dev.munia.android

private const val DEFAULT_ACCOUNT_API = "https://api-dev.koelony.com"
private val accountUsername = Regex("[a-z0-9_-]{1,64}")

internal fun accountApi(saved: String?): String = saved ?: DEFAULT_ACCOUNT_API

internal fun accountRelayUrl(saved: String?): String = saved ?: "https://relay-dev.koelony.com"

internal fun validateAccountRegistration(username: String, password: String, inviteCode: String): String? =
    when {
        !accountUsername.matches(username) -> "Use 1–64 lowercase letters, digits, _ or -."
        password.length !in 12..256 -> "Use a password of 12–256 characters."
        inviteCode.isEmpty() -> "Enter your invite code."
        else -> null
    }

internal fun accountAuthError(status: Int): String? = when (status) {
    400 -> "Invalid username or password."
    401 -> "Invalid credentials"
    403 -> "Invite unavailable for this username"
    429 -> "Too many attempts. Try again in five minutes."
    else -> null
}

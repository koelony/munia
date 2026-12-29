package dev.munia.android

private val accountUsername = Regex("[a-z0-9_-]{1,64}")

internal fun validateAccountRegistration(username: String, password: String): Int? =
    when {
        !accountUsername.matches(username) -> R.string.account_user_help
        password.length !in 12..256 -> R.string.account_password_help
        else -> null
    }

internal fun accountAuthError(status: Int): Int? = when (status) {
    400 -> R.string.account_invalid_login
    401 -> R.string.account_invalid_credentials
    409 -> R.string.account_unavailable_name
    429 -> R.string.account_rate
    else -> null
}

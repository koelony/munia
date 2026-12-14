package dev.munia.android

import android.content.Context
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.io.File
import java.util.Base64
import java.security.SecureRandom
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

internal class SpeechSetup(private val context: Context) {
    private val prefs = context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)

    val localRelay: RelayDevice?
        get() = if (BuildConfig.CLOUD_INTEGRATION) {
            prefs.getString("relay", null)?.let { runCatching { RelayDevice.parse(it) }.getOrNull() }
        } else null

    // Keep a saved direct pairing available, but never switch to it on a hosted sign-out.
    var requireHostChoice: Boolean
        get() = prefs.getBoolean("require-host-choice", false)
        set(value) { prefs.edit().putBoolean("require-host-choice", value).apply() }

    var relay: RelayDevice?
        get() = selectedAccountHost(context) ?: if (requireHostChoice) null else localRelay
        set(value) {
            if (!BuildConfig.CLOUD_INTEGRATION) return
            prefs.edit().putString("relay", value?.toJson()).remove("relay_check").apply()
            if (value != null) {
                requireHostChoice = false
                accountPreferences(context).edit().putBoolean("use-account-host", false).apply()
            }
        }

    /** The outcome of the last connection test with the saved device, or null before one. */
    var relayCheck: RelayCheck?
        get() {
            val host = selectedAccountHost(context)?.hostEndpointId
            val saved = if (host == null) {
                prefs.getString("relay_check", null)
            } else if (prefs.getString("account_check_host", null) == host) {
                prefs.getString("account_check", null)
            } else null
            return saved?.let {
                if (it.startsWith("ok:")) RelayCheck(null, it.removePrefix("ok:"))
                else RelayCheck(RelayFailure.entries.firstOrNull { failure -> failure.kind == it } ?: RelayFailure.OTHER, "")
            }
        }
        set(value) {
            val saved = value?.let { it.failure?.kind ?: "ok:${it.path}" }
            val host = selectedAccountHost(context)?.hostEndpointId
            val edit = prefs.edit()
            if (host == null) edit.putString("relay_check", saved)
            else edit.putString("account_check_host", host).putString("account_check", saved)
            edit.apply()
        }
}

/** A connection test result: [failure] is null when the Host admitted this phone. */
internal data class RelayCheck(val failure: RelayFailure?, val path: String)

internal const val MAX_RELAY_JSON_LENGTH = 1024

/** A paired Mac. [hostName] comes from a version 2 code and is only used for display. */
internal data class RelayDevice(
    val locator: String,
    val hostEndpointId: String,
    val hostName: String? = null,
    val extraLocators: List<String> = emptyList(),
) {
    val nativeLocators: String get() = (listOf(locator) + extraLocators).joinToString(",")

    /** Stored as version 1 data: the pairing token is never persisted. */
    fun toJson(): String = JSONObject()
        .put("version", 1).put("transport", "lan").put("locator", locator)
        .apply { if (extraLocators.isNotEmpty()) put("extraLocators", org.json.JSONArray(extraLocators)) }
        .put("hostEndpointId", hostEndpointId).apply { hostName?.let { put("hostName", it) } }.toString()

    /** The name to show for this Mac. */
    val title: String get() = hostName ?: locator

    companion object {
        fun parse(text: String): RelayDevice = RelayPairingPayload.parse(text).device
    }
}

/**
 * Parsed pairing data from the Mac's Relay page. Version 1 carries the Host pin only; version 2
 * adds a one-time [token] for request-to-connect pairing and the Mac's display name. The token
 * lives only in memory and is wiped by [forget]; [toString] never includes it.
 */
internal class RelayPairingPayload(val device: RelayDevice, token: ByteArray?) {
    private var secret: ByteArray? = token?.copyOf()

    val requestsConnection: Boolean get() = secret != null
    val token: ByteArray get() = checkNotNull(secret) { "The pairing code was already used." }.copyOf()

    fun forget() {
        secret?.fill(0)
        secret = null
    }

    override fun toString() = "RelayPairingPayload(${device.locator}, token=${if (secret != null) "present" else "none"})"

    companion object {
        const val TOKEN_BYTES = 16
        const val TOKEN_CHARS = 22

        /** Unpadded base64url, the QR `pairingToken` form sent back to the Host. */
        fun encodeToken(token: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
        private const val MAX_HOST_NAME = 64
        private val pin = Regex("[0-9a-fA-F]{64}")
        private val address = Regex("([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3}):([0-9]{1,5})")
        private val base64Url = Regex("[A-Za-z0-9_-]+")

        fun parse(text: String, preferredLocator: String? = null): RelayPairingPayload {
            require(text.length <= MAX_RELAY_JSON_LENGTH) { "Desktop pairing data is too long." }
            val extraLocators = mutableListOf<String>()
            val data = try {
                readPairingFields(text, extraLocators)
            } catch (error: Exception) {
                if (error !is IOException && error !is IllegalStateException) throw error
                throw IllegalArgumentException("Paste the pairing code copied from Relay on the other device.")
            }
            return fromFields(data, extraLocators, preferredLocator)
        }

        /** Validates fields already read from JSON; separate so it runs in JVM unit tests. */
        internal fun fromFields(
            data: Map<String, String>,
            extraLocators: List<String> = emptyList(),
            preferredLocator: String? = null,
        ): RelayPairingPayload {
            val version = data["version"]
            require((version == "1" || version == "2") && data["transport"] == "lan") {
                "This build accepts version 1 or 2 LAN pairing data."
            }
            val locators = (listOf(data["locator"].orEmpty()) + extraLocators)
                .map(::canonicalLocator).distinct()
            val preferred = preferredLocator?.takeIf(String::isNotBlank)?.let(::canonicalLocator)
            require(preferred == null || preferred in locators) {
                "Enter an address from the pairing code, or leave the address blank."
            }
            val locator = preferred ?: locators.first()
            val extras = locators.filter { it != locator }
            val endpointId = data["hostEndpointId"].orEmpty()
            require(pin.matches(endpointId)) { "The other device’s Endpoint ID must contain 64 hexadecimal characters." }
            val hostName = data["hostName"]?.trim()?.also {
                require(it.length in 1..MAX_HOST_NAME && it.none(Char::isISOControl)) { "The device name is invalid." }
            }
            val token = if (version == "2") {
                require(hostName != null) { "This pairing code is missing the device name." }
                val encoded = data["pairingToken"].orEmpty()
                val bytes = encoded.takeIf { it.length == TOKEN_CHARS && base64Url.matches(it) }?.let {
                    runCatching { Base64.getUrlDecoder().decode(it) }.getOrNull()
                }
                // Canonical only, so re-encoding reproduces the exact string the Host issued.
                require(bytes != null && bytes.size == TOKEN_BYTES && encodeToken(bytes) == encoded) {
                    "This pairing code is invalid. Show a new code on the other device."
                }
                bytes
            } else null
            val device = RelayDevice(locator, endpointId.lowercase(), hostName, extras)
            return RelayPairingPayload(device, token).also { token?.fill(0) }
        }

        private fun canonicalLocator(locator: String): String {
            val parts = address.matchEntire(locator)?.groupValues?.drop(1)?.map(String::toInt)
                ?: throw IllegalArgumentException("Enter a private IPv4 address and UDP port.")
            val (first, second, third, fourth, port) = parts
            require(parts.take(4).all { it <= 255 } && port in 1..65535 &&
                (first == 100 && second in 64..127 || first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168)) {
                "Enter a private IPv4 address and UDP port."
            }
            return "$first.$second.$third.$fourth:$port"
        }

        private fun readPairingFields(text: String, extras: MutableList<String>): Map<String, String> =
            JsonReader(StringReader(text)).use { reader ->
                val fields = mutableMapOf<String, String>()
                var sawExtras = false
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (name == "extraLocators") {
                        check(!sawExtras)
                        sawExtras = true
                        reader.beginArray()
                        while (reader.hasNext()) {
                            check(reader.peek() == JsonToken.STRING)
                            extras.add(reader.nextString())
                        }
                        reader.endArray()
                        continue
                    }
                    val type = when (name) {
                        "version" -> JsonToken.NUMBER
                        "transport", "locator", "hostEndpointId", "hostName", "pairingToken" -> JsonToken.STRING
                        else -> {
                            reader.skipValue()
                            continue
                        }
                    }
                    check(reader.peek() == type && name !in fields)
                    fields[name] = reader.nextString()
                }
                reader.endObject()
                check(reader.peek() == JsonToken.END_DOCUMENT)
                fields
            }
    }
}

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * The phone's persistent Relay identity: a 32-byte Ed25519 seed in app-private, backup-excluded
 * storage. Only the public Endpoint ID ever leaves the phone.
 */
internal object PhoneIdentity {
    @Synchronized fun seed(context: Context): ByteArray {
        val file = AtomicFile(File(context.noBackupFilesDir, "relay-ed25519"))
        if (file.baseFile.exists()) {
            val seed = file.readFully()
            check(seed.size == Ed25519PrivateKeyParameters.KEY_SIZE) { "This device’s saved identity is incomplete." }
            return seed
        }
        return Ed25519PrivateKeyParameters(SecureRandom()).encoded.also { writeSeed(file, it) }
    }

    /**
     * The 64-digit hex Endpoint ID. When the Relay bridge is present, KoelRelay's own derivation
     * must agree with the BouncyCastle one, so the ID shown for approval is the one that connects.
     */
    fun publicId(context: Context): String {
        val seed = seed(context)
        val id = Ed25519PrivateKeyParameters(seed).generatePublicKey().encoded.hex()
        if (RelayNative.available) {
            check(RelayNative.endpointId(seed) == id) { "This device’s identity does not match the Relay bridge." }
        }
        return id
    }

    /** Existing account registrations use the LAN identity until the user replaces a revoked account key. */
    @Synchronized fun accountSeed(context: Context): ByteArray {
        val file = AtomicFile(File(context.noBackupFilesDir, "account-ed25519"))
        return if (file.baseFile.exists()) file.readFully().also { check(it.size == 32) } else seed(context)
    }

    @Synchronized fun replaceAccountKey(context: Context) {
        writeSeed(AtomicFile(File(context.noBackupFilesDir, "account-ed25519")), Ed25519PrivateKeyParameters(SecureRandom()).encoded)
    }

    fun accountId(context: Context) = Ed25519PrivateKeyParameters(accountSeed(context)).generatePublicKey().encoded.hex()

    private fun writeSeed(file: AtomicFile, seed: ByteArray) {
        val output = file.startWrite()
        try {
            output.write(seed)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
}

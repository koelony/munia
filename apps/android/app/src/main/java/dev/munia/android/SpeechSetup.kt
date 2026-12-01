package dev.munia.android

import android.content.Context
import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.io.File
import java.security.SecureRandom
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

internal enum class SpeechBackend(val title: String, val unavailable: String) {
    LOCAL("On-device Whisper", "On-device transcription is not connected yet."),
    RELAY("Relay devices", "No Relay device is paired. Scan the code on the Mac's Relay page in Settings › Speech setup.");

}

internal class SpeechSetup(context: Context) {
    private val prefs = context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)

    var backend: SpeechBackend
        get() = if (prefs.getString("backend", null) == SpeechBackend.RELAY.name) SpeechBackend.RELAY else SpeechBackend.LOCAL
        set(value) { prefs.edit().putString("backend", value.name).apply() }

    var relay: RelayDevice?
        get() = prefs.getString("relay", null)?.let { runCatching { RelayDevice.parse(it) }.getOrNull() }
        set(value) { prefs.edit().putString("relay", value?.toJson()).remove("relay_check").apply() }

    /** The outcome of the last connection test with the saved device, or null before one. */
    var relayCheck: RelayCheck?
        get() = prefs.getString("relay_check", null)?.let { saved ->
            if (saved.startsWith("ok:")) RelayCheck(null, saved.removePrefix("ok:"))
            else RelayCheck(RelayFailure.entries.firstOrNull { it.kind == saved } ?: RelayFailure.OTHER, "")
        }
        set(value) {
            val saved = value?.let { it.failure?.kind ?: "ok:${it.path}" }
            prefs.edit().putString("relay_check", saved).apply()
        }
}

/** A connection test result: [failure] is null when the Host admitted this phone. */
internal data class RelayCheck(val failure: RelayFailure?, val path: String)

internal const val MAX_RELAY_JSON_LENGTH = 1024

internal data class RelayDevice(val locator: String, val hostEndpointId: String) {
    fun toJson(): String = JSONObject()
        .put("version", 1).put("transport", "lan").put("locator", locator)
        .put("hostEndpointId", hostEndpointId).toString()

    companion object {
        private val pin = Regex("[0-9a-fA-F]{64}")
        private val address = Regex("([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3}):([0-9]{1,5})")

        fun parse(text: String): RelayDevice {
            require(text.length <= MAX_RELAY_JSON_LENGTH) { "Desktop pairing data is too long." }
            val data = try {
                readPairingFields(text)
            } catch (error: Exception) {
                if (error !is IOException && error !is IllegalStateException) throw error
                throw IllegalArgumentException("Use pairing details copied from Munia Desktop.")
            }
            require(data["version"] == "1" && data["transport"] == "lan") {
                "This build accepts version 1 LAN pairing data."
            }
            val locator = data["locator"].orEmpty()
            val parts = address.matchEntire(locator)?.groupValues?.drop(1)?.map(String::toInt)
                ?: throw IllegalArgumentException("Enter a private IPv4 address and UDP port.")
            val (first, second, third, fourth, port) = parts
            require(parts.take(4).all { it <= 255 } && port in 1..65535 &&
                (first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168)) {
                "Enter a private IPv4 address and UDP port."
            }
            val endpointId = data["hostEndpointId"].orEmpty()
            require(pin.matches(endpointId)) { "The desktop Endpoint ID must contain 64 hexadecimal characters." }
            return RelayDevice("$first.$second.$third.$fourth:$port", endpointId.lowercase())
        }

        private fun readPairingFields(text: String): Map<String, String> =
            JsonReader(StringReader(text)).use { reader ->
                val fields = mutableMapOf<String, String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    val type = when (name) {
                        "version" -> JsonToken.NUMBER
                        "transport", "locator", "hostEndpointId" -> JsonToken.STRING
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
            check(seed.size == Ed25519PrivateKeyParameters.KEY_SIZE) { "The stored phone identity is incomplete." }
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
            check(RelayNative.endpointId(seed) == id) { "The phone identity does not match the Relay bridge." }
        }
        return id
    }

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

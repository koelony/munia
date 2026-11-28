package dev.munia.android

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

internal enum class SpeechBackend(val title: String, val unavailable: String) {
    LOCAL("On-device Whisper", "On-device transcription is not connected yet."),
    RELAY("Relay devices", "Relay transport is not connected yet.");

    // Captures stay in memory until a backend can return a real transcript.
    fun captureStatus(recording: VoiceRecording): String {
        val duration = String.format(java.util.Locale.ROOT, "%.2f s", recording.milliseconds / 1000.0)
        val signal = if (recording.peak < 32) " · very low input" else ""
        return "Recorded $duration$signal. $unavailable"
    }
}

internal class SpeechSetup(context: Context) {
    private val prefs = context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)

    var backend: SpeechBackend
        get() = if (prefs.getString("backend", null) == SpeechBackend.RELAY.name) SpeechBackend.RELAY else SpeechBackend.LOCAL
        set(value) { prefs.edit().putString("backend", value.name).apply() }

    var relay: RelayDevice?
        get() = prefs.getString("relay", null)?.let { runCatching { RelayDevice.parse(it) }.getOrNull() }
        set(value) { prefs.edit().putString("relay", value?.toJson()).apply() }
}

internal data class RelayDevice(val locator: String, val hostEndpointId: String) {
    fun toJson(): String = JSONObject()
        .put("version", 1).put("transport", "lan").put("locator", locator)
        .put("hostEndpointId", hostEndpointId).toString()

    companion object {
        private val pin = Regex("[0-9a-fA-F]{64}")
        private val address = Regex("([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3}):([0-9]{1,5})")

        fun parse(text: String): RelayDevice {
            require(text.length <= 1024) { "Desktop pairing data is too long." }
            val data = try {
                JSONObject(text)
            } catch (_: org.json.JSONException) {
                throw IllegalArgumentException("Paste the pairing JSON copied from Munia Desktop.")
            }
            require(data.opt("version") == 1 && data.opt("transport") == "lan") {
                "This build accepts version 1 LAN pairing data."
            }
            val locator = data.opt("locator") as? String ?: ""
            val parts = address.matchEntire(locator)?.groupValues?.drop(1)?.map(String::toInt)
                ?: throw IllegalArgumentException("Enter a private IPv4 address and UDP port.")
            val (first, second, third, fourth, port) = parts
            require(parts.take(4).all { it <= 255 } && port in 1..65535 &&
                (first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168)) {
                "Enter a private IPv4 address and UDP port."
            }
            val endpointId = data.opt("hostEndpointId") as? String ?: ""
            require(pin.matches(endpointId)) { "The desktop Endpoint ID must contain 64 hexadecimal characters." }
            return RelayDevice("$first.$second.$third.$fourth:$port", endpointId.lowercase())
        }
    }
}

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Persist the Ed25519 seed so an eventual native Relay client can reopen the same identity. */
internal object PhoneIdentity {
    @Synchronized fun publicId(context: Context): String {
        val file = AtomicFile(File(context.noBackupFilesDir, "relay-ed25519"))
        val key = if (file.baseFile.exists()) {
            val seed = file.readFully()
            check(seed.size == Ed25519PrivateKeyParameters.KEY_SIZE) { "The stored phone identity is incomplete." }
            Ed25519PrivateKeyParameters(seed)
        } else {
            Ed25519PrivateKeyParameters(SecureRandom()).also { writeSeed(file, it.encoded) }
        }
        return key.generatePublicKey().encoded.hex()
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

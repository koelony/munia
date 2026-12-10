package dev.munia.android

internal class ManualPairingAddress(val ip: String, val port: String?, val code: String?) {
    companion object {
        private val address = Regex("""(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5})(?:\?code=(.+))?)?""")
        private val alphabet = Regex("[0-9A-HJKMNP-TV-Z]{12}")

        fun normalizeCode(text: String): String? {
            val code = text.filterNot { it == '-' || it.isWhitespace() }.uppercase()
            return code.takeIf(alphabet::matches)?.chunked(4)?.joinToString("-")
        }

        fun parse(text: String): ManualPairingAddress? {
            val match = address.matchEntire(text.trim()) ?: return null
            val ip = match.groupValues[1]
            if (ip.split('.').any { it.toInt() > 255 }) return null
            val port = match.groups[2]?.value
            if (port != null && port.toInt() !in 1..65535) return null
            val code = match.groups[3]?.value?.let { normalizeCode(it) ?: return null }
            return ManualPairingAddress(ip, port, code)
        }
    }
}

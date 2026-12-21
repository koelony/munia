package dev.munia.android

/** In-memory receipts belong to the active recording and follow its chunk order. */
internal class HostedDictationReceipts(
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : DictationReceipts {
    private val format = Regex("[0-9]{1,12}\\.[a-f0-9]{64}")
    private data class Part(val text: String, val receipt: String)

    private val parts = ArrayDeque<Part>()

    @Synchronized override fun remember(text: String, receipt: String?) {
        if (text.isBlank() || receipt == null || !format.matches(receipt)) return
        if (parts.size == 128) parts.removeFirst()
        parts.addLast(Part(text.trim(), receipt))
    }

    @Synchronized override fun forText(text: String): String? {
        val source = text.trim()
        val now = nowSeconds()
        for (start in parts.indices) {
            if (!source.startsWith(parts[start].text)) continue
            var rest = source
            val covered = mutableListOf<String>()
            for (index in start until parts.size) {
                val (part, receipt) = parts[index]
                // The API measures JavaScript UTF-16 units, as Kotlin String.length does.
                if (receipt.substringBefore('.').toLong() <= now || !rest.startsWith(part)) continue
                covered.add("${part.length}:$receipt")
                rest = rest.removePrefix(part).trimStart()
                if (rest.isEmpty()) return covered.joinToString(",")
            }
        }
        return null
    }
}

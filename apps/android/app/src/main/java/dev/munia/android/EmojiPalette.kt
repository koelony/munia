package dev.munia.android

internal enum class EmojiCategory(val title: String, val icon: String, symbols: String) {
    FACES("Faces", "😀",
        "😀 😃 😄 😁 😆 😅 😂 🤣 🙂 🙃 😉 😊 😇 🥰 😍 😘 😋 😜 🤔 🤭 😐 🙄 😭 😡 😴"),
    GESTURES("Gestures", "👋",
        "👋 👍 👎 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ ✋ 🤚 👏 🙌 👐 🤝 🙏 💪 👀 🫶 👯"),
    NATURE("Animals and nature", "🐱",
        "🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🦋 🐝 🌱 🌸 🌻 🌈 ☀️ 🌙"),
    FOOD("Food and drink", "🍜",
        "🍎 🍌 🍊 🍉 🍓 🍇 🍒 🥑 🌽 🍞 🧀 🍔 🍟 🍕 🍜 🍚 🍣 🥟 🍲 🍦 🍰 🍫 ☕ 🍵 🧋"),
    THINGS("Activities and objects", "🎉",
        "🎉 🎂 🎁 🎈 🎄 🎃 🎵 🎧 🎬 🎮 ⚽ 🏀 🏆 🚗 🚇 ✈️ 🏠 🏖️ 📷 📱 💻 📚 ✏️ 💡 🔑"),
    SYMBOLS("Symbols", "❤️",
        "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 💔 💕 ✨ ⭐ 🔥 💯 ✅ ❌ ⚠️ ❗ ❓ ♻️ 🔴 🟢 🔵 🇭🇰 🏳️");

    val emojis = symbols.split(' ')
}

internal object EmojiRecents {
    const val LIMIT = 12
    private val known = EmojiCategory.entries.flatMap { it.emojis }.toSet()

    fun read(encoded: String?) = encoded.orEmpty().lineSequence()
        .filter { it in known }.distinct().take(LIMIT).toList()

    fun add(current: List<String>, emoji: String) =
        if (emoji in known) (listOf(emoji) + current.filterNot { it == emoji }).take(LIMIT) else current
}

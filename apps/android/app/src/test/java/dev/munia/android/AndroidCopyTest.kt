package dev.munia.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AndroidCopyTest {
    private val source = listOf(File("src"), File("app/src"), File("apps/android/app/src"))
        .first { it.resolve("main/res/values").isDirectory }
    private val format = Regex("""%(?:\d+\$)?[a-zA-Z]""")

    private fun catalog(directory: File): Map<String, List<String>> = buildMap {
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        for (file in directory.listFiles().orEmpty().filter { it.extension == "xml" }) {
            val nodes = parser.parse(file).documentElement.childNodes
            for (index in 0 until nodes.length) {
                val item = nodes.item(index) as? Element ?: continue
                if (item.tagName !in setOf("string", "plurals") || item.getAttribute("translatable") == "false") continue
                val key = item.tagName + "/" + item.getAttribute("name")
                val forms = item.getElementsByTagName("item")
                val text = if (item.tagName == "string") item.textContent else {
                    val entries = (0 until forms.length).map { forms.item(it) as Element }
                    assertTrue("$file: $key", entries.all { it.textContent.isNotBlank() })
                    // Cantonese only has "other". An English singular may spell out "one".
                    entries.single { it.getAttribute("quantity") == "other" }.textContent
                }
                assertTrue("$file: $key", text.isNotBlank())
                val arguments = format.findAll(text).map { it.value }.sorted().toList()
                check(put(key, arguments) == null) { "Duplicate $key in $file" }
            }
        }
    }

    @Test fun eachFeatureHasCompleteCantoneseResources() {
        for (feature in source.listFiles().orEmpty().filter { it.resolve("res").isDirectory }) {
            val english = catalog(feature.resolve("res/values"))
            val cantonese = catalog(feature.resolve("res/values-zh-rHK"))
            if (feature.name == "main") assertTrue(english.isNotEmpty())
            assertEquals(feature.name, english.keys, cantonese.keys)
            english.forEach { (name, arguments) -> assertEquals(name, arguments, cantonese[name]) }
        }
    }

    @Test fun screensDoNotEmbedInterfaceCopy() {
        val builders = "label|displayLabel|brandCard|card|brandPageHeading|button|control|heading|brandEntry|entry|" +
            "section|caption|action|setTitle|setMessage|setText|setHint|setPositiveButton|setNegativeButton|" +
            "idle|busy|showTransientError|settingsSection|field|brandSwitch|setContentText|setContentTitle"
        val properties = "text|hint|contentDescription|stateDescription|tooltipText"
        val literal = Regex(
            """(?:\b(?:$builders)\(\s*|\b(?:$properties)\s*=\s*|Toast\.makeText\([^,]+,\s*)"([\p{L}][^"\n]*)"""",
        )
        val screens = setOf("MainActivity", "AppLanguage", "HomeActions", "OnboardingView", "BubbleGuideArt",
            "AccountPage", "DictionaryPage", "DictionaryAccount", "BottomNavigation", "VoicePanel",
            "RelayQrActivity", "MuniaFloatingService", "TranslationTarget", "TypingTestPage", "SpeedCard")
        val problems = mutableListOf<String>()
        for (file in source.walkTopDown().filter { it.extension == "kt" && it.nameWithoutExtension in screens }) {
            file.readLines().forEachIndexed { line, code ->
                for (match in literal.findAll(code.substringBefore("//"))) {
                    if (match.groupValues[1] !in setOf("Munia", "Koelony Cloud")) problems += "${file.name}:${line + 1}"
                }
            }
        }
        assertTrue("Move UI text to resources at $problems", problems.isEmpty())
    }
}

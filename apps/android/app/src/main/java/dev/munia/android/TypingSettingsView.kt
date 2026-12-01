package dev.munia.android

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.Switch
import android.widget.Toast

internal fun Context.typingSettingsView(preferences: TypingPreferences, dictionaries: TypingDictionaries): View {
    val content = column()
    var settings = preferences.read()
    val statuses = mutableMapOf<Int, DictionaryStatus>()
    val pending = mutableSetOf<Int>()

    fun card(title: String) = column().apply {
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = rounded(brand.surface, 18, brand.line)
        addView(label(title, 19f, strong = true).apply { isAccessibilityHeading = true })
        gap(7)
        if (content.childCount > 0) content.gap(13)
        content.addView(this)
    }

    fun render() {
        content.removeAllViews()
        val generation = settings.generation
        val status = if (!dictionaries.hasImports()) dictionaries.seedStatus() else statuses[generation]
        if (status == null && pending.add(generation)) {
            dictionaries.background({ dictionaries.status(generation) }) {
                statuses[generation] = it
                pending.remove(generation)
                if (settings.generation == generation) render()
            }
        }
        fun update(next: TypingSettings) {
            settings = next
            preferences.save(next)
            render()
        }

        card("Layouts").apply {
            for (layout in TypingLayout.entries) {
                val enabled = layout in settings.enabled
                addView(settingSwitch(layout.title, enabled, !enabled || settings.enabled.size > 1) {
                    update(settings.toggle(layout))
                })
            }
            addView(label("Keep at least one typing layout enabled.", 13f, brand.soft))
            gap(8)
            addView(button("Default layout · ${settings.default.title}", Emphasis.SECONDARY) {
                val enabled = settings.ordered
                AlertDialog.Builder(this@typingSettingsView).setTitle("Default typing layout")
                    .setSingleChoiceItems(enabled.map { it.title }.toTypedArray(), enabled.indexOf(settings.default)) { dialog, index ->
                        dialog.dismiss()
                        update(settings.copy(default = enabled[index]))
                    }
                    .setNegativeButton("Cancel", null).show()
            })
        }

        card("Cangjie and Quick").apply {
            addView(row().apply {
                for (generation in listOf(5, 3)) {
                    weighted(button("Generation $generation",
                        if (settings.generation == generation) Emphasis.SELECTED else Emphasis.SEGMENT,
                    ) { update(settings.copy(generation = generation)) })
                }
            })
            if (status?.hasGeneration3 == false) {
                gap(6)
                addView(label("Generation 3 needs an imported table. Until then, the keyboard uses generation 5.", 14f, brand.soft))
            }
        }

        card("Jyutping").apply {
            addView(settingSwitch("Lazy-sound tolerance", settings.lazySounds) {
                update(settings.copy(lazySounds = it))
            })
            addView(settingSwitch("Show tone-digit hints", settings.toneHints) {
                update(settings.copy(toneHints = it))
            })
        }

        card("Learning").apply {
            addView(settingSwitch("Associated phrases", settings.associatedPhrases) {
                update(settings.copy(associatedPhrases = it))
            })
            addView(settingSwitch("Learn candidate order", settings.learning) {
                update(settings.copy(learning = it))
            })
            addView(label("Learned choices stay on this phone. Password, incognito and private fields are excluded.", 14f, brand.soft))
            gap(7)
            addView(button("Reset learned words", Emphasis.SECONDARY) {
                AlertDialog.Builder(this@typingSettingsView).setTitle("Reset learned words?")
                    .setMessage("This clears the candidate choices learned on this phone.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Reset") { _, _ ->
                        preferences.resetLearning()
                        Toast.makeText(this@typingSettingsView, "Learned words reset", Toast.LENGTH_SHORT).show()
                    }.show()
            })
        }

        card("Key feedback").apply {
            addView(settingSwitch("Key press sound", settings.sound) {
                update(settings.copy(sound = it))
            })
            addView(settingSwitch("Key press vibration", settings.vibration) {
                update(settings.copy(vibration = it))
            })
        }

        card("Dictionaries").apply {
            if (status == null) addView(label("Loading dictionary details…", 14f, brand.soft))
            for ((layout, table) in status?.tables.orEmpty()) {
                gap(5)
                addView(label(layout.title, 16f, strong = true))
                val count = "${table.count} entries"
                val generation = table.generation?.let { ", generation $it" }.orEmpty()
                val description = if (table.imported) "Imported table ($count$generation)" else "Development seed ($count)"
                addView(label("Dictionary · $description", 14f, brand.soft))
                if (table.generation != null && table.generation != settings.generation) {
                    addView(label("Using generation ${table.generation}", 13f, brand.soft))
                }
            }
        }
    }
    render()
    return content
}

@Suppress("DEPRECATION")
private fun Context.settingSwitch(title: String, checked: Boolean, enabled: Boolean = true,
                                  toggle: (Boolean) -> Unit) = Switch(this).apply {
    text = title
    textSize = 15f
    setTextColor(if (enabled) brand.ink else brand.soft)
    minHeight = dp(MIN_TOUCH_DP)
    switchPadding = dp(8)
    isChecked = checked
    isEnabled = enabled
    thumbDrawable = rounded(brand.paper, 12, brand.soft).apply { setSize(dp(22), dp(22)) }
    trackDrawable = rounded(brand.soft, 12).apply { setSize(dp(44), dp(22)) }
    splitTrack = false
    val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    val checkedTrack = if (night) brand.redText else brand.red
    val checkedThumb = if (night) brand.paper else brand.white
    val on = intArrayOf(android.R.attr.state_checked)
    val off = intArrayOf()
    trackTintList = ColorStateList(arrayOf(on, off), intArrayOf(checkedTrack, brand.soft))
    thumbTintList = ColorStateList(arrayOf(on, off), intArrayOf(checkedThumb, brand.paper))
    setOnCheckedChangeListener { _, new -> toggle(new) }
}

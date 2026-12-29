package dev.munia.android

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import android.view.Gravity
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import java.util.Locale

// An empty app list restores the system languages, including future changes.
internal fun Context.appLanguagePicker(): RadioGroup {
    val manager = requireNotNull(getSystemService(LocaleManager::class.java))
    val current = manager.applicationLocales[0]?.language.orEmpty()
    val stacked = resources.configuration.run { screenWidthDp / fontScale < 340 }
    return RadioGroup(this).apply {
        orientation = if (stacked) RadioGroup.VERTICAL else RadioGroup.HORIZONTAL
        background = rounded(brand.surface2, 24)
        setPadding(dp(3), dp(3), dp(3), dp(3))
        for ((tag, label) in listOf(
            "" to R.string.follow_phone,
            "en" to R.string.language_english,
            "zh-HK" to R.string.language_cantonese,
        )) {
            val selected = tag.substringBefore('-') == current
            val option = RadioButton(context).apply {
                id = View.generateViewId()
                setText(label)
                textSize = 14f
                gravity = Gravity.CENTER
                buttonDrawable = null
                minimumHeight = dp(MIN_TOUCH_DP)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setTextColor(if (selected) brand.ink else brand.soft)
                background = if (selected) rounded(brand.surface, 22) else null
                isChecked = selected
                setOnClickListener {
                    if (!selected) manager.applicationLocales = LocaleList.forLanguageTags(tag)
                }
            }
            addView(option, if (stacked) RadioGroup.LayoutParams(-1, -2) else RadioGroup.LayoutParams(0, -2, 1f))
        }
    }
}

private val hongKong = Locale.forLanguageTag("zh-HK")

// Android can keep an unsupported phone locale first while using the default English strings.
internal val Context.interfaceLocale: Locale
    get() {
        val locale = resources.configuration.locales[0]
        return when {
            locale.language == "en" -> locale
            LocaleList.matchesLanguageAndScript(locale, hongKong) -> hongKong
            else -> Locale.ENGLISH
        }
    }

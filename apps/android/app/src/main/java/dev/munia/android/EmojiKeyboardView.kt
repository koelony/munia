package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView

@SuppressLint("ViewConstructor")
internal class EmojiKeyboardView(
    context: Context,
    private val recentEmoji: () -> List<String>,
    private val select: (View, String) -> Unit,
    returnKey: Button,
    spaceKey: Button,
    deleteKey: BackspaceKey,
) : LinearLayout(context) {
    private val recent = context.row()
    private val categories = context.row()
    private val tiles = context.column()
    private val scroll = ScrollView(context).apply {
        addView(tiles)
        isFillViewport = true
    }
    private val width = context.resources.configuration.screenWidthDp
    private val columns = ((width - 28) / MIN_TOUCH_DP).coerceIn(4, 8)
    private val bodyRows = if (context.resources.configuration.screenHeightDp < 480) 2 else 4
    private var category = EmojiCategory.FACES

    private val categoryButtons = EmojiCategory.entries.associateWith { choice ->
        context.button(choice.icon, Emphasis.SEGMENT) {
            category = choice
            showCategory()
        }.apply {
            contentDescription = choice.title
            tooltipText = choice.title
            textSize = 20f
            setPadding(0, 0, 0, 0)
        }
    }

    init {
        orientation = VERTICAL
        for (button in categoryButtons.values) {
            categories.addView(button, LayoutParams(0, context.dp(MIN_TOUCH_DP), 1f))
        }
        addView(categories)
        addView(context.column().apply {
            addView(scroll, LayoutParams(-1, 0, 1f))
            addView(recent, LayoutParams(-1, context.dp(MIN_TOUCH_DP)))
        }, LayoutParams(-1, context.dp(bodyRows * MIN_TOUCH_DP)))
        gap(4)
        addView(context.row().apply {
            weighted(returnKey)
            weighted(spaceKey)
            weighted(deleteKey)
        })
        showCategory()
        showRecents()
    }

    private fun showCategory() {
        for ((choice, button) in categoryButtons) {
            val active = choice == category
            button.isSelected = active
            button.setTextColor(if (active) context.brand.onSlate else context.brand.slate)
            button.background = context.rounded(if (active) context.brand.slate else context.brand.surface, 12)
        }
        tiles.removeAllViews()
        for (items in category.emojis.chunked(columns)) {
            tiles.addView(context.row().apply {
                weightSum = columns.toFloat()
                for (emoji in items) addView(emojiKey(emoji, recentItem = false), LayoutParams(0, context.dp(MIN_TOUCH_DP), 1f))
            })
        }
        scroll.scrollTo(0, 0)
    }

    private fun showRecents() {
        recent.removeAllViews()
        val emojis = recentEmoji()
        recent.visibility = if (emojis.isEmpty()) View.GONE else View.VISIBLE
        if (emojis.isEmpty()) return
        recent.addView(context.label("Recent", 12f, context.brand.soft).apply {
            setPadding(context.dp(4), 0, context.dp(4), 0)
        })
        recent.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(context.row().apply {
                for (emoji in emojis) addView(emojiKey(emoji, recentItem = true),
                    LayoutParams(context.dp(MIN_TOUCH_DP), context.dp(MIN_TOUCH_DP)))
            })
        }, LayoutParams(0, context.dp(MIN_TOUCH_DP), 1f))
    }

    private fun emojiKey(emoji: String, recentItem: Boolean) =
        context.button(emoji, Emphasis.SEGMENT) {}.apply {
            textSize = 24f
            contentDescription = if (recentItem) "Recent $emoji" else emoji
            setPadding(0, 0, 0, 0)
            isSoundEffectsEnabled = false
            setOnClickListener {
                select(this, emoji)
                showRecents()
            }
        }
}

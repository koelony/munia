package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

/** The card at the top of Home. [onUpdate] starts, retries or finishes the update. */
internal fun Context.updateCard(update: AppUpdate, onUpdate: () -> Unit, onLater: () -> Unit): LinearLayout = brandCard().apply {
    val copy = updateCopy(update)
    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    addView(label(copy.title, 16f, strong = true).apply { isAccessibilityHeading = true })
    gap(5)
    addView(label(copy.detail, 14f, brand.soft).apply { tag = UPDATE_DETAIL })
    if (copy.action == null) {
        gap(12)
        addView(updateProgress(update), LinearLayout.LayoutParams(-1, dp(6)))
        gap(4)
        return@apply
    }
    gap(12)
    addView((if (isNarrow) column() else row()).apply {
        addView(button(copy.action, Emphasis.PRIMARY, onUpdate).apply {
            minWidth = dp(112)
            setPadding(dp(18), paddingTop, dp(18), paddingBottom)
        }, LinearLayout.LayoutParams(-2, -2))
        addView(button(getString(R.string.update_later), Emphasis.SEGMENT, onLater).apply {
            setPadding(dp(18), paddingTop, dp(18), paddingBottom)
        }, LinearLayout.LayoutParams(-2, -2).apply { if (!isNarrow) marginStart = dp(6) })
    })
}

/** Fills the window when this version is no longer supported. */
internal fun Context.updateRequiredPage(update: AppUpdate, installed: String, onUpdate: () -> Unit): LinearLayout = column().apply {
    val copy = updateCopy(update)
    setBackgroundColor(brand.paper)
    addView(onboardingHeader(), LinearLayout.LayoutParams(-1, dp(60)))
    addView(ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        addView(column().apply {
            setPadding(dp(22), dp(30), dp(22), dp(18))
            addView(displayLabel(getString(R.string.update_required_title), 30f).apply { isAccessibilityHeading = true })
            gap(8)
            addView(label(getString(R.string.update_required_detail, installed, update.required), 16f, brand.soft))
            gap(24)
            addView(brandCard().apply {
                addView(label(copy.title, 16f, strong = true))
                gap(5)
                addView(label(copy.detail, 14f, brand.soft).apply { tag = UPDATE_DETAIL })
                if (copy.action == null) {
                    gap(12)
                    addView(updateProgress(update), LinearLayout.LayoutParams(-1, dp(6)))
                }
                gap(4)
            })
            gap(14)
            addView(label(getString(R.string.update_required_keeps), 14f, brand.soft))
        }, FrameLayout.LayoutParams(-1, -2))
    }, LinearLayout.LayoutParams(-1, 0, 1f))
    if (copy.action != null) addView(column().apply {
        setPadding(dp(22), dp(8), dp(22), dp(16))
        addView(button(copy.action, Emphasis.PRIMARY, onUpdate), LinearLayout.LayoutParams(-1, -2))
    }, LinearLayout.LayoutParams(-1, -2))
}

/** Moves the progress of a download already on screen. False when [root] shows something else. */
internal fun Context.showDownload(root: View, update: AppUpdate): Boolean {
    if (update.stage != UpdateStage.DOWNLOADING) return false
    val bar = root.findViewWithTag<ProgressBar>(UPDATE_PROGRESS) ?: return false
    bar.progress = update.percent
    root.findViewWithTag<TextView>(UPDATE_DETAIL)?.text = getString(R.string.update_percent, update.percent)
    return true
}

private const val UPDATE_PROGRESS = "update_progress"
private const val UPDATE_DETAIL = "update_detail"

private class UpdateCopy(val title: String, val detail: String, val action: String?)

private fun Context.updateCopy(update: AppUpdate): UpdateCopy = when (update.stage) {
    UpdateStage.AVAILABLE -> if (update.source == Distribution.GOOGLE_PLAY) UpdateCopy(
        getString(R.string.update_available),
        getString(if (update.required == null) R.string.update_play_detail else R.string.update_play_required_detail),
        getString(R.string.update_now),
    ) else UpdateCopy(
        getString(R.string.update_available_version, update.version),
        getString(R.string.update_github_detail),
        getString(R.string.update_open_page),
    )
    UpdateStage.DOWNLOADING -> UpdateCopy(
        getString(R.string.update_downloading), getString(R.string.update_percent, update.percent), null,
    )
    UpdateStage.READY -> UpdateCopy(
        getString(R.string.update_ready), getString(R.string.update_ready_detail), getString(R.string.update_restart),
    )
    UpdateStage.FAILED -> UpdateCopy(
        getString(R.string.update_failed), getString(R.string.update_failed_detail), getString(R.string.update_retry),
    )
}

private fun Context.updateProgress(update: AppUpdate) =
    ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        tag = UPDATE_PROGRESS
        max = 100
        progress = update.percent
        progressDrawable = progressDrawable.mutate()
        progressTintList = ColorStateList.valueOf(brand.slate)
        progressBackgroundTintList = ColorStateList.valueOf(brand.line)
    }

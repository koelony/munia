package dev.munia.android

import android.app.Activity
import android.app.AlertDialog
import android.text.format.DateUtils
import android.view.View
import android.widget.LinearLayout

internal class DictionaryAccount(app: MuniaApp) {
    private val service = AccountService(app)
    private val sync = DictionarySync(app, app.dictionary, service.prefs) { method, body, token ->
        service.rpc(method, body, expectedToken = token)
    }
    fun start() = sync.start()
    fun foreground() = sync.foreground()
    fun signedOut() = sync.stop()

    fun attach(host: Activity, target: LinearLayout, footer: LinearLayout, signIn: () -> Unit): () -> Unit {
        var confirmation: AlertDialog? = null
        fun confirmDelete() {
            confirmation = AlertDialog.Builder(host)
                .setTitle("Delete cloud dictionary?")
                .setMessage("This deletes all cloud entries and pending cloud changes for this account. Your local dictionary stays on this device.")
                .setPositiveButton("Delete") { _, _ -> sync.delete() }
                .setNegativeButton("Cancel", null).show().also { it.ensureDictionaryTouchTargets() }
        }

        fun render() = with(host) {
            confirmation?.dismiss()
            target.removeAllViews()
            footer.removeAllViews()
            target.gap(12)
            if (!sync.signedIn) {
                target.addView(row().apply {
                    weighted(label("Sign in to use a cloud dictionary alongside your local one.", 14f, brand.soft))
                    addView(button("Sign in", Emphasis.SEGMENT, signIn))
                })
                return@with
            }
            val enabled = sync.enabled
            val busy = sync.phase == SyncPhase.WORKING
            val title = "Use cloud dictionary"
            target.addView(row().apply {
                weighted(label(title, 16f, strong = true))
                addView(brandSwitch(title).apply {
                    isChecked = enabled
                    isEnabled = enabled || !busy
                    setOnCheckedChangeListener { _, on -> if (on) sync.enable() else sync.stop() }
                })
            })
            target.addView(label(if (enabled) "Both lists are in use. Local entries take priority."
                else "Only the cloud dictionary syncs across devices. Local entries aren’t copied automatically.", 14f, brand.soft))
            val now = System.currentTimeMillis()
            val retry = sync.phase in listOf(SyncPhase.OFFLINE, SyncPhase.ERROR, SyncPhase.LIMIT, SyncPhase.INVALID)
            val message = when (sync.phase) {
                SyncPhase.WORKING -> if (sync.retryDeletes) "Deleting…" else "Syncing…"
                SyncPhase.OFFLINE -> "Waiting for a connection"
                SyncPhase.ERROR -> "Couldn’t reach your account."
                SyncPhase.INVALID -> "Some changes couldn’t sync. Check your entries."
                SyncPhase.LIMIT -> "The cloud dictionary is full. Remove some entries."
                SyncPhase.RESET -> "The cloud dictionary was deleted. Cloud is off."
                SyncPhase.DELETED -> "Deleted from your account. Your local dictionary is unchanged."
                else -> when {
                    !enabled -> "Cloud is off"
                    sync.lastSync == 0L -> "Waiting to sync"
                    now - sync.lastSync < DateUtils.MINUTE_IN_MILLIS -> "Synced just now"
                    else -> "Synced " + DateUtils.getRelativeTimeSpanString(sync.lastSync, now, DateUtils.MINUTE_IN_MILLIS)
                }
            }
            target.addView(row().apply {
                weighted(label(message, 14f, if (retry) brand.warning else brand.soft).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
                addView(button(if (retry) "Try again" else "Refresh", Emphasis.SEGMENT) {
                    if (sync.retryDeletes) confirmDelete() else sync.refresh()
                }.apply {
                    isEnabled = !busy && (enabled || retry && sync.retryDeletes)
                    if (!isEnabled) setTextColor(brand.soft)
                })
            })
            if (sync.canRestore) {
                target.addView(label("This device had unsynced edits when the cloud dictionary was deleted.", 14f, brand.soft))
                target.addView(button("Restore pending cloud edits", Emphasis.SECONDARY) { sync.restore() }.apply {
                    isEnabled = !busy
                })
            }
            if (!busy && sync.phase !in listOf(SyncPhase.DELETED, SyncPhase.RESET)) {
                footer.gap(16)
                footer.addView(button("Delete from account", Emphasis.SEGMENT) { confirmDelete() })
            }
        }
        val detach = sync.observe(::render)
        return {
            confirmation?.dismiss()
            detach()
        }
    }
}

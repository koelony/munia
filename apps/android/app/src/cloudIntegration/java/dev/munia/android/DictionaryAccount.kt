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

    fun attach(host: Activity, target: LinearLayout, signIn: () -> Unit): () -> Unit {
        var confirmation: AlertDialog? = null
        fun confirmDelete() {
            confirmation = AlertDialog.Builder(host)
                .setTitle("Delete from account?")
                .setMessage("This removes the dictionary from your account and turns off sync. Your words and corrections stay on this device.")
                .setPositiveButton("Delete") { _, _ -> sync.delete() }
                .setNegativeButton("Cancel", null).show().also { it.ensureDictionaryTouchTargets() }
        }

        fun render() = with(host) {
            target.removeAllViews()
            target.gap(12)
            if (!sync.signedIn) {
                confirmation?.dismiss()
                target.addView(row().apply {
                    weighted(label("Sign in to sync your dictionary across devices.", 14f, brand.soft))
                    addView(button("Sign in", Emphasis.SEGMENT, signIn))
                })
                return@with
            }
            val enabled = sync.enabled
            val busy = sync.phase == SyncPhase.WORKING
            val choosing = sync.phase == SyncPhase.CHOOSE
            val title = "Sync with your account"
            target.addView(row().apply {
                weighted(label(title, 16f, strong = true))
                addView(brandSwitch(title).apply {
                    isChecked = enabled
                    isEnabled = enabled || !busy && !choosing
                    setOnCheckedChangeListener { _, on -> if (on) sync.enable() else sync.stop() }
                })
            })
            if (!enabled && !choosing && sync.phase !in listOf(SyncPhase.RESET, SyncPhase.DELETED)) {
                target.addView(label("Your words and corrections are stored in your Koelony account so every device has them. Recordings and dictated text are never stored.", 14f, brand.soft))
            }
            val comparison = sync.comparison
            if (choosing && comparison != null) {
                val count = if (comparison.count == 1) "1 entry" else "${comparison.count} entries"
                target.addView(label("Both dictionaries have entries. Combining keeps entries from both. Using the account’s dictionary replaces $count and all preset choices on this device.", 15f))
                target.gap(10)
                target.addView(button("Combine (recommended)", Emphasis.PRIMARY) { sync.choose(FirstSync.COMBINE) })
                target.gap(8)
                target.addView(button("Use the account’s dictionary", Emphasis.SECONDARY) { sync.choose(FirstSync.ACCOUNT) })
                target.addView(button("Cancel", Emphasis.SEGMENT) { sync.stop() })
                return@with
            }
            val now = System.currentTimeMillis()
            val message = when (sync.phase) {
                SyncPhase.WORKING -> "Syncing…"
                SyncPhase.OFFLINE -> "Waiting for a connection"
                SyncPhase.ERROR -> "Couldn’t reach your account. Try again later."
                SyncPhase.INVALID -> "Some changes couldn’t sync. Check your entries and try again."
                SyncPhase.LIMIT -> "The dictionary is full. Remove some entries and try again."
                SyncPhase.RESET -> "The account dictionary was deleted. Sync is off. Your entries are still here."
                SyncPhase.DELETED -> "Deleted from your account. Your entries are still here."
                else -> when {
                    !enabled -> null
                    sync.lastSync == 0L -> "Waiting to sync"
                    now - sync.lastSync < DateUtils.MINUTE_IN_MILLIS -> "Synced just now"
                    else -> "Synced " + DateUtils.getRelativeTimeSpanString(sync.lastSync, now, DateUtils.MINUTE_IN_MILLIS)
                }
            }
            if (message != null) {
                target.gap(6)
                target.addView(label(message, 14f, brand.soft).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
            }
            if (sync.phase in listOf(SyncPhase.OFFLINE, SyncPhase.ERROR, SyncPhase.LIMIT, SyncPhase.INVALID)) {
                target.addView(button("Try again", Emphasis.SEGMENT) {
                    if (sync.retryDeletes) confirmDelete() else sync.retry()
                })
            }
            if (!busy && sync.phase != SyncPhase.DELETED) {
                target.addView(button("Delete from account", Emphasis.SEGMENT) { confirmDelete() })
            }
        }
        val detach = sync.observe(::render)
        return {
            confirmation?.dismiss()
            detach()
        }
    }
}

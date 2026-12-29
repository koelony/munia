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
                .setTitle(host.getString(R.string.cloud_dictionary_delete_title))
                .setMessage(host.getString(R.string.cloud_dictionary_delete_help))
                .setPositiveButton(host.getString(R.string.dictionary_delete)) { _, _ -> sync.delete() }
                .setNegativeButton(host.getString(R.string.floating_bubble_cancel), null).show().also { it.ensureDictionaryTouchTargets() }
        }

        fun render() = with(host) {
            confirmation?.dismiss()
            target.removeAllViews()
            footer.removeAllViews()
            target.gap(12)
            if (!sync.signedIn) {
                target.addView(row().apply {
                    weighted(label(host.getString(R.string.cloud_dictionary_login), 14f, brand.soft))
                    addView(button(host.getString(R.string.sign_in), Emphasis.SEGMENT, signIn))
                })
                return@with
            }
            val enabled = sync.enabled
            val busy = sync.phase == SyncPhase.WORKING
            val title = host.getString(R.string.cloud_dictionary_use)
            target.addView(row().apply {
                weighted(label(title, 16f, strong = true))
                addView(brandSwitch(title).apply {
                    isChecked = enabled
                    isEnabled = enabled || !busy
                    setOnCheckedChangeListener { _, on -> if (on) sync.enable() else sync.stop() }
                })
            })
            target.addView(label(if (enabled) host.getString(R.string.cloud_dictionary_priority)
                else host.getString(R.string.cloud_dictionary_sync_help), 14f, brand.soft))
            val now = System.currentTimeMillis()
            val retry = sync.phase in listOf(SyncPhase.OFFLINE, SyncPhase.ERROR, SyncPhase.LIMIT, SyncPhase.INVALID)
            val message = when (sync.phase) {
                SyncPhase.WORKING -> if (sync.retryDeletes) host.getString(R.string.cloud_dictionary_deleting) else host.getString(R.string.cloud_dictionary_syncing)
                SyncPhase.OFFLINE -> host.getString(R.string.cloud_dictionary_waiting)
                SyncPhase.ERROR -> host.getString(R.string.cloud_dictionary_error)
                SyncPhase.INVALID -> host.getString(R.string.cloud_dictionary_invalid)
                SyncPhase.LIMIT -> host.getString(R.string.cloud_dictionary_full)
                SyncPhase.RESET -> host.getString(R.string.cloud_dictionary_reset)
                SyncPhase.DELETED -> host.getString(R.string.cloud_dictionary_deleted)
                else -> when {
                    !enabled -> host.getString(R.string.cloud_dictionary_off)
                    sync.lastSync == 0L -> host.getString(R.string.cloud_dictionary_pending)
                    now - sync.lastSync < DateUtils.MINUTE_IN_MILLIS -> host.getString(R.string.cloud_dictionary_now)
                    else -> host.getString(R.string.cloud_dictionary_synced, DateUtils.getRelativeTimeSpanString(sync.lastSync, now, DateUtils.MINUTE_IN_MILLIS))
                }
            }
            target.addView(row().apply {
                weighted(label(message, 14f, if (retry) brand.warning else brand.soft).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
                addView(button(if (retry) host.getString(R.string.try_again) else host.getString(R.string.cloud_dictionary_refresh), Emphasis.SEGMENT) {
                    if (sync.retryDeletes) confirmDelete() else sync.refresh()
                }.apply {
                    isEnabled = !busy && (enabled || retry && sync.retryDeletes)
                    if (!isEnabled) setTextColor(brand.soft)
                })
            })
            if (sync.canRestore) {
                target.addView(label(host.getString(R.string.cloud_dictionary_pending_help), 14f, brand.soft))
                target.addView(button(host.getString(R.string.cloud_dictionary_restore), Emphasis.SECONDARY) { sync.restore() }.apply {
                    isEnabled = !busy
                })
            }
            if (!busy && sync.phase !in listOf(SyncPhase.DELETED, SyncPhase.RESET)) {
                footer.gap(16)
                footer.addView(button(host.getString(R.string.cloud_dictionary_remove), Emphasis.SEGMENT) { confirmDelete() })
            }
        }
        val detach = sync.observe(::render)
        return {
            confirmation?.dismiss()
            detach()
        }
    }
}

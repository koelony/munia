package dev.munia.android

/** Only known log shapes can go to disk. Keep unreviewed log lines in logcat. */
internal object DiagnosticsEvents {
    private val failure = (RelayFailure.entries.map { it.kind } +
        listOf("-", "ok", "closed", "cancelled", "identity", "internal", "no-answer", "protocol",
            "hallucination_guard", "host_no_speech")).joinToString("|", "(?:", ")")
    private val exception = listOf(
        "Exception", "RelayException", "IOException", "InterruptedIOException", "SocketTimeoutException",
        "ConnectException", "NoRouteToHostException", "UnknownHostException", "SocketException",
        "SSLException", "SSLHandshakeException", "SSLPeerUnverifiedException", "ProtocolException",
        "SecurityException", "IllegalArgumentException", "IllegalStateException", "CancellationException",
        "ForegroundServiceStartNotAllowedException", "BackgroundServiceStartNotAllowedException",
        "BadTokenException", "InvalidDisplayException", "DeadObjectException", "RemoteException",
    ).joinToString("|", "(?:", ")")
    private val delivery = listOf(
        "committed_unverified", "committed_confirmed", "committed_different_readback", "confirmed", "readback_unverified",
        "empty", "earlier_section_pending", "own_keyboard", "password", "input_session_unavailable",
        "connection_lost", "commit_failed", "route_changed", "focus_unknown", "editor_not_eligible", "field_changed",
        "fallback_snapshot_unavailable", "text_or_selection_changed", "set_text_rejected", "editor_info_changed",
        "editor_pane_changed", "editor_unknown_after_restart", "editor_window_changed", "editor_window_title_changed",
        "focused_editor_changed", "focused_package_changed", "input_restarted_during_query", "input_session_changed",
        "package_changed", "committed_confirmed_field", "silent_using_field", "no_surrounding_text", "replaced", "kept",
    ).joinToString("|", "(?:", ")")

    private val fields = mapOf(
        "@n" to "[0-9]{1,20}",
        "@s" to "(?:0|[1-5][0-9]{2})",
        "@b" to "(?:true|false)",
        "@p" to "(?:direct|relay|tailscale|unknown)",
        "@f" to failure,
        "@h" to "(?:invalid_request|unauthenticated|plan_required|quota_exhausted|kind_not_available|" +
            "too_large|handler_failed|rate_limited|busy|unavailable)",
        "@e" to exception,
        "@d" to delivery,
        "@t" to "[0-9]{1,2}:[0-9]{2}",
        "@a" to "(?:AuthService/(?:BeginGoogleSignIn|GetSession|Register|SignInWithGoogle|SignInWithPassword|SignOut)|" +
            "DeviceService/(?:Challenge|Heartbeat|List|Register|Remove|Rename|Revoke)|" +
            "DictionaryService/(?:DeleteAll|GetStatus|Sync)|" +
            "PairingService/(?:Get|SelectHost)|" +
            "UsageService/GetCurrent)",
    )

    private const val SUMMARY_PREFIX = "Koel Cloud API hour_summary "
    private const val LINE_LIMIT = 512
    private const val SUMMARY_LIMIT = 16 * 1024

    private fun reviewedPattern(template: String) =
        Regex(fields.entries.fold(template) { pattern, (field, values) -> pattern.replace(field, values) })

    private val summary = reviewedPattern(
        "${SUMMARY_PREFIX}window_ms=@n total=@n counts=(?:-|@a:@s=@n(?:,@a:@s=@n)*+)",
    )

    private val patterns = """
        Relay transport: \Q$RELAY_TRANSPORT_NOTE\E
        Relay (?:speech|polish|translate|quick) path=(?:@p|hosted) outcome=@f reused=@b connect_ms=@n account_cached=(?:@b|n/a) account_ms=@n queue_ms=@n upload_enqueue_ms=-?@n request_ms=@n total_ms=@n
        Relay error: @e kind=@f
        Relay voice outcome=timeout stage=(?:admission|request)
        (?:Relay|Hosted) voice check: duration_ms=@n peak_dbfs=-?@n loud_dbfs=-?@n noise_dbfs=-?@n voiced_ms=@n speech_run_ms=-?@n checked_ms=-?@n check_ms=@n by=(?:detector|loudness) decision=(?:speech|no_speech)
        No words: reason=(?:no_signal|too_short|app_check|service) duration_ms=@n peak_dbfs=-?@n loud_dbfs=-?@n noise_dbfs=-?@n voiced_ms=@n
        Speech detector unavailable: (?:@e|OutOfMemoryError|FileNotFoundException|ArrayIndexOutOfBoundsException|BufferUnderflowException|NoSuchElementException|NumberFormatException)
        Voice transport: hosted HTTPS
        Hosted inference status=@s outcome=(?:@h|@f) total_ms=@n
        Voice connection state=(?:no_host|offline|connecting|speech_down|polish_down|ready)
        Voice route invalidated: active=@b same_device=@b same_account=@b
        Cloud warm path=@p outcome=@f (?:reused=@b account_cached=(?:@b|n/a) account_ms=@n connect_ms=@n )?total_ms=@n
        Cloud admission known_direct=@b initial_path=@p
        Cloud locator lookup (?:outcome=(?:@f|unavailable)|count=@n tailscale=@b updated=@b)
        Cloud session path=@p elapsed_ms=@n
        Cloud session dropped; redialling
        Cloud retry wanted=@b
        Cloud path changed from=@p to=@p elapsed_ms=@n
        Account @a: (?:HTTP [1-5][0-9]{2}|second connection at @nms|transport @e after @nms)
        Koel Cloud API endpoint=@a status=@s duration_ms=@n
        Koel Cloud account transition=(?:session-expired|polling-stopped|polling-resumed)
        Pairing request started
        Pairing error: (?:kind=@f|@e)
        Pairing request ended after @n ms: (?:status=(?:approved|denied|expired|invalid_token|busy|error)|no answer|failed kind=@f)(?: \(cancelled\))?
        Pairing approved: saved host for voice input
        (?:DICTATE|TRANSLATE) start: surface=(?:keyboard|app) backend=(?:RELAY|HOSTED) chunked
        Take finished: @n ms in chunks, lowInput=@b
        Take failed: @e
        Dictation commit: (?:@n chars, )?gaps=@n, last=@b, inserted=@b
        (?:Dictation session|Floating dictation) rollover at @t
        Chunk @n (?:done: @n ms(?:, @n chars)?|failed: @f after @n ms)
        Speech ready @n ms after recording ended, chunks=@n
        IME (?:service (?:created|destroyed)|input view created|window hidden|picker requested)
        keyboard toggle (?:on|off) component=[0-4] enabled=@b selected=@b
        IME cloud input active=@b
        IME input started restarting=@b has_editor=@b
        IME show requested flags=-?@n config_change=@b accepted=@b
        IME input view started restarting=@b voice_allowed=@b elapsed_ms=@n
        IME window shown content_ready=@b
        IME input view finished finishing_input=@b
        IME (?:activity requested cause=microphone_permission|hide and activity requested cause=speech_setup)
        Munia activity IME visibility changed shown=@b
        Munia activity IME hide requested cause=(?:screen_change|voice_start|practice_reset|manual_pairing_collapsed|open_speech_setup)
        MuniaFloatingService (?:connected \(enabled=@b\)|interrupted|unbind|destroy)
        FloatingMicFGS: (?:startForeground(?:Service)? failed \(@e\)|foreground active \(microphone\)|stopped|skipped start \(RECORD_AUDIO not granted\))
        Floating overlay addView failed \(@e\)
        Floating bubble delivery: (?:copy|input_connection|set_text|quick_text) @d
        IME delivery: @d
        Editor readback surface=(?:bubble|keyboard) attempt=[012] outcome=(?:match|missing|mismatch|error|editor_changed|timeout) elapsed_ms=@n
        Bubble IME selection changed own_keyboard=@b overlay=@b
        Bubble input session (?:started restarting=@b active=@b|finished)
        Bubble window event changes=-?@n own_keyboard=@b overlay=@b editor_eligible=@b
        Bubble focus changed eligible=@b node_focused=@b input_session=@b overlay=@b
        Bubble editor action (?:set_text|set_selection) accepted=@b
        Bubble input connection probe surrounding=(?:ok|none)
        Bubble take finished inserted_any=@b copy_offered=@b gaps=@n raw_reason=[a-z_]{1,40} note=@b
        Bubble hold started route=(?:hosted|paired) field=@b metered=@b polish=@b
        Bubble hold ended how=(?:released|limit|cancelled|failed|stopped) recorded_ms=@n first_text_ms=-?@n updates=@n requests=@n failures=@n sent_audio_ms=@n settled=@n
        Bubble hold microphone finger_ms=@n
        Bubble hold part=@n settled audio_ms=@n
        Bubble hold transcribed asr_ms=@n gaps=@n
        Bubble hold finished final_ms=@n inserted=@b
        Live text outcome=[a-z_-]{1,40} ready_ms=-?@n over_ms=-?@n drafts=@n model_ms=-?@n finals=@n fallbacks=@n
        Quick text audio_ms=@n took_ms=@n outcome=(?:ok|empty|failed) interval_ms=@n
        Bubble field fallback unavailable reason=[a-z_]{1,40}
        Bubble field fallback using the take's editor
        Bubble copy tapped copied=@b
        Bubble activity requested cause=(?:microphone_permission|speech_setup)
        Bubble IME dock sample keyboard=(?:bottom|clear|unknown) layout_changed=@b
        Bubble window placement failed \(@e\)
        Bubble window (?:added|remove requested) role=(?:artwork|card|control) reason=(?:editor_focused|ime_visible|ui_update|ui_hidden|card_reopened|card_dismissed|card_closed|voice_opening|drag|appearance|disabled|service_stop|screen_off|munia_ime|password|non_editor_window|no_active_window|no_editable_focus) touchable=@b(?: focusable=false)?
        Bubble window flags changed role=(?:artwork|card|control) touchable=@b focusable=false
        Bubble position animation axis=[xy] cause=(?:appear|idle_tuck|dock|hide|gesture_release) from_px=-?@n to_px=-?@n
        Bubble connection card (?:retry|dismissed|reopened)
        Bubble visibility show=@b reason=(?:screen_off|munia_ime|disabled|editor_focused|ime_visible|password|non_editor_window|no_active_window|no_editable_focus)
    """.trimIndent().lineSequence().map(::reviewedPattern).toList()

    fun forFile(message: String): String {
        val reviewed = if (message.startsWith(SUMMARY_PREFIX)) {
            message.length <= SUMMARY_LIMIT && summary.matches(message)
        } else {
            message.length <= LINE_LIMIT && patterns.any { it.matches(message) }
        }
        return if (reviewed) message else "Unrecognized event omitted"
    }
}

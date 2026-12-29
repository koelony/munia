package dev.munia.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.TextViewCompat
import kotlin.math.roundToInt

/** Search includes disabled sets and never changes their switches. */
internal class DictionaryPage(
    private val host: Activity,
    private val page: LinearLayout,
    private val scroll: ScrollView,
    signIn: () -> Unit,
    private val onSubpageChanged: (Boolean) -> Unit = {},
) : ContextWrapper(host) {
    private val store = (host.application as MuniaApp).dictionary
    private val header = column()
    private val account = column()
    private val accountGap = View(host).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(12))
    }
    private val lists = row()
    private val addSection = column()
    private val body = column()
    private val footer = column()
    private var availableOwner: String? = null
    private var editingOwner: String? = null
    private class EntryList(val type: EntryType, val presetId: String)
    private var subpage: EntryList? = null
    private val notice = column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val compatibility = label(getString(R.string.dictionary_update), 14f, brand.warning)
        .apply { visibility = View.GONE }
    private val search = field(getString(R.string.dictionary_search)).apply {
        contentDescription = getString(R.string.dictionary_search_hint)
    }
    private var expanded: String? = null
    private var undo = emptyList<DictionaryEntry>()
    private var error: String? = null
    private var dialog: AlertDialog? = null
    private val limits = mutableMapOf<String, Int>()
    private var detached = false
    private val stopHealth: (() -> Unit)?
    private val stopObserving: () -> Unit
    private val stopAccount: () -> Unit

    init {
        page.addView(header)
        page.addView(compatibility)
        page.addView(account)
        stopAccount = (host.application as MuniaApp).dictionaryAccount.attach(host, account, footer, signIn)
        if (BuildConfig.CLOUD_INTEGRATION) page.addView(accountGap)
        page.addView(lists)
        page.addView(search)
        page.addView(addSection)
        page.addView(notice)
        page.addView(body)
        page.addView(footer)
        search.onChange {
            limits.clear()
            render()
        }
        stopObserving = store.observe(::render)
        stopHealth = if (!BuildConfig.CLOUD_INTEGRATION) null else RelayHealth.observe(host) {
            compatibility.visibility = if (RelayHealth.dictionarySupport() == false) View.VISIBLE else View.GONE
        }
    }

    fun handleBack(): Boolean {
        if (subpage == null) return false
        setSubpage(null)
        return true
    }

    fun detach() {
        detached = true
        dialog?.dismiss()
        stopHealth?.invoke()
        stopAccount()
        stopObserving()
    }

    private fun field(title: String, initial: String = "") = brandEntry(title, initial = initial).apply {
        isSingleLine = true
        minimumHeight = dp(MIN_TOUCH_DP)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
    }

    private fun EditText.onChange(action: () -> Unit) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = action()
        })
    }

    private fun setSubpage(next: EntryType?, presetId: String = "") {
        // Keep the fields outside the list that search, edits and sync rebuild.
        addSection.removeAllViews()
        subpage = next?.let { EntryList(it, presetId) }
        subpage?.let {
            addSection.gap(14)
            addSection.addView(addForm(it))
        }
        dialog?.dismiss()
        error = null
        undo = emptyList()
        limits.clear()
        onSubpageChanged(next != null)
        if (search.text.isNotEmpty()) search.text.clear() else render()
        scroll.post { scroll.scrollTo(0, 0) }
    }

    private fun select(owner: String?) {
        editingOwner = owner
        expanded = null
        setSubpage(null)
    }

    private fun render() {
        val active = store.activeOwner()
        if (availableOwner != active) {
            availableOwner = active
            if (editingOwner != null) return select(null)
        }
        val activeSubpage = subpage
        val book = store.state?.forEditing(editingOwner)
        val preset = activeSubpage?.presetId?.takeIf { it.isNotEmpty() }?.let { id ->
            // A preset may be removed by another device while this page is open.
            book?.presets?.firstOrNull { it.id == id } ?: return setSubpage(null)
        }
        val hubVisible = if (activeSubpage == null) View.VISIBLE else View.GONE
        account.visibility = hubVisible
        accountGap.visibility = hubVisible
        footer.visibility = hubVisible
        header.removeAllViews()
        when (activeSubpage?.type) {
            EntryType.WORD -> {
                header.brandPageHeading(
                    getString(R.string.dictionary_words),
                    preset?.let { getString(R.string.dictionary_preset, it.text) } ?: getString(R.string.dictionary_personal_help),
                    if (editingOwner != null) getString(R.string.dictionary_cloud) else null,
                )
                search.hint = getString(R.string.dictionary_search_words)
                search.contentDescription = getString(R.string.dictionary_search_words)
            }
            EntryType.CORRECTION -> {
                header.brandPageHeading(
                    getString(R.string.dictionary_corrections),
                    preset?.let { getString(R.string.dictionary_preset, it.text) } ?: getString(R.string.dictionary_corrections_help),
                    if (editingOwner != null) getString(R.string.dictionary_cloud) else null,
                )
                search.hint = getString(R.string.dictionary_search_corrections)
                search.contentDescription = getString(R.string.dictionary_search_corrections)
            }
            else -> {
                header.brandPageHeading(getString(R.string.tab_dictionary), getString(R.string.dictionary_summary))
                val speech = if (BuildConfig.CLOUD_INTEGRATION) getString(R.string.dictionary_cloud_speech)
                    else getString(R.string.dictionary_local_speech)
                header.addView(label(getString(R.string.dictionary_speech, speech), 13f, brand.soft))
                header.gap(4)
                header.addView(label(getString(R.string.dictionary_ai),
                    13f, brand.soft))
                header.gap(12)
                search.hint = getString(R.string.dictionary_search)
                search.contentDescription = getString(R.string.dictionary_search_hint)
            }
        }
        lists.removeAllViews()
        if (activeSubpage == null && active != null) {
            fun option(title: String, owner: String?) {
                val emphasis = if (editingOwner == owner) Emphasis.SELECTED else Emphasis.SEGMENT
                lists.weighted(button(title, emphasis) { if (editingOwner != owner) select(owner) }.apply {
                    contentDescription = getString(R.string.dictionary_edit_list, title)
                })
            }
            option(getString(R.string.dictionary_local), null)
            option(getString(R.string.dictionary_cloud), active)
            lists.setPadding(0, 0, 0, dp(12))
            lists.visibility = View.VISIBLE
        } else {
            lists.setPadding(0, 0, 0, 0)
            lists.visibility = View.GONE
        }
        body.removeAllViews()
        showNotice()
        if (book == null) {
            body.gap(14)
            if (store.loadFailed) {
                body.addView(label(getString(R.string.dictionary_read_failed), 15f, brand.warning))
                body.addView(button(getString(R.string.try_again), Emphasis.SECONDARY) { store.load() })
            } else body.addView(label(getString(R.string.dictionary_opening), 15f, brand.soft))
            return
        }
        val query = search.text.toString().trim()
        fun matches(entries: List<DictionaryEntry>) = if (query.isEmpty()) entries else
            entries.filter { it.text.contains(query, true) || it.extra.contains(query, true) }
        if (activeSubpage != null) {
            val entries = book.contents(activeSubpage.presetId).filter { it.type == activeSubpage.type }
            renderSubpage(activeSubpage.type, matches(entries), query)
            return
        }
        val groups = book.items.filter { it.isContent }.groupBy { it.parent }
        val personalAll = groups[""].orEmpty()
        val personal = matches(personalAll)
        if (query.isEmpty()) {
            val wordCount = personalAll.count { it.type == EntryType.WORD }
            val correctionCount = personalAll.count { it.type == EntryType.CORRECTION }
            body.gap(14)
            body.addView(brandCard(getString(R.string.dictionary_personal)).apply {
                addView(label(getString(R.string.dictionary_always_on), 14f, brand.soft))
                gap(8)
                addSubpageLink(getString(R.string.dictionary_words), wordCount, EntryType.WORD)
                deviceRowDivider()
                addSubpageLink(getString(R.string.dictionary_corrections), correctionCount, EntryType.CORRECTION)
            })
        } else if (personal.isNotEmpty()) {
            body.gap(14)
            body.addView(brandCard(getString(R.string.dictionary_personal)).apply {
                addView(label(getString(R.string.dictionary_always_on), 14f, brand.soft))
                addEntryRows("", personal)
            })
        }
        fun section(name: String) {
            body.gap(20)
            body.addView(displayLabel(name, 21f).apply { isAccessibilityHeading = true })
        }
        val own = book.presets.map { it to matches(groups[it.id].orEmpty()) }
            .filter { (set, rows) -> set.text.contains(query, true) || rows.isNotEmpty() }
        if (query.isEmpty() || own.isNotEmpty()) {
            section(getString(R.string.dictionary_presets))
            for ((preset, rows) in own) addPreset(preset, rows, query)
            body.gap(10)
            body.addView(button(getString(R.string.dictionary_new_preset), Emphasis.SECONDARY) { editor(EntryType.PRESET) })
        }
        if (query.isNotEmpty() && personal.isEmpty() && own.isEmpty()) {
            body.gap(18)
            body.addView(label(getString(R.string.dictionary_no_results), 15f, brand.soft))
            body.addView(button(getString(R.string.dictionary_clear), Emphasis.SEGMENT) { search.text.clear() })
        }
    }

    private fun LinearLayout.addSubpageLink(title: String, count: Int, target: EntryType) {
        val open = { setSubpage(target) }
        addView(row().apply {
            minimumHeight = dp(MIN_TOUCH_DP)
            setOnClickListener { open() }
            weighted(control(title, Color.TRANSPARENT, brand.ink, onClick = open).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                textSize = 16f
                setPadding(0, dp(8), 0, dp(8))
                contentDescription = resources.getQuantityString(R.plurals.dictionary_entries, count, title, count)
            })
            addView(control(count.toString(), Color.TRANSPARENT, brand.soft, onClick = open).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                textSize = 15f
                setPadding(dp(8), dp(8), 0, dp(8))
                compoundDrawablePadding = dp(6)
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_chevron, 0)
                TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(brand.slate))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        })
    }

    private fun addForm(target: EntryList): LinearLayout {
        val destination = editingOwner
        val word = target.type == EntryType.WORD
        val first = field(if (word) getString(R.string.dictionary_word) else getString(R.string.dictionary_replace))
        val second = field(if (word) getString(R.string.dictionary_pronunciation) else getString(R.string.dictionary_with))
        val warning = label("", 14f, brand.warning).apply {
            setPadding(0, dp(6), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        var saving = false
        fun ready() = !saving && first.text.isNotBlank() && (word || second.text.isNotBlank())
        val add = button(if (word) getString(R.string.dictionary_add_word) else getString(R.string.dictionary_add_correction), Emphasis.PRIMARY) {}
        val activeBackground = add.background
        fun updateButton() {
            val enabled = ready()
            if (add.isEnabled == enabled) return
            if (enabled) {
                add.background = activeBackground
                add.setTextColor(brand.white)
                add.isEnabled = true
            } else add.neutralDisabledStyle()
        }
        fun submit() {
            if (!ready() || detached || subpage !== target) return
            val entry = DictionaryEntry(target.type, first.text.toString(), second.text.toString(), target.presetId)
            val query = search.text.toString()
            saving = true
            updateButton()
            store.edit({ it.put(entry) }, destination) { failure ->
                if (detached || subpage !== target) return@edit
                saving = false
                updateButton()
                // A slow write must not erase the next entry being typed.
                if (first.text.toString() != entry.text || second.text.toString() != entry.extra) return@edit
                if (failure != null) {
                    warning.text = failure
                    warning.visibility = View.VISIBLE
                } else {
                    first.text.clear()
                    second.text.clear()
                    if (query.isNotEmpty() && search.text.toString() == query) search.text.clear()
                    if (!search.hasFocus()) first.requestFocus()
                    Toast.makeText(host, if (word) getString(R.string.dictionary_word_added) else getString(R.string.dictionary_correction_added), Toast.LENGTH_SHORT).show()
                }
            }
        }
        add.setOnClickListener { submit() }
        for (input in listOf(first, second)) {
            input.onChange {
                warning.visibility = View.GONE
                updateButton()
            }
        }
        first.imeOptions = first.imeOptions or EditorInfo.IME_ACTION_NEXT
        second.imeOptions = second.imeOptions or EditorInfo.IME_ACTION_DONE
        second.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            submit()
            true
        }
        updateButton()
        return brandCard().apply {
            addView(first)
            gap(8)
            addView(second)
            addView(warning)
            gap(10)
            addView(add)
        }
    }

    private fun renderSubpage(type: EntryType, entries: List<DictionaryEntry>, query: String) {
        val key = "subpage:${type.field}"
        if (entries.isEmpty()) {
            body.gap(16)
            if (query.isNotEmpty()) {
                body.addView(label(if (type == EntryType.WORD) getString(R.string.dictionary_no_words) else getString(R.string.dictionary_no_corrections), 15f, brand.soft))
                body.addView(button(getString(R.string.dictionary_clear), Emphasis.SEGMENT) { search.text.clear() })
            } else {
                body.addView(brandCard().apply {
                    addView(label(
                        if (type == EntryType.WORD) getString(R.string.dictionary_words_hint)
                        else getString(R.string.dictionary_correction_hint),
                        15f,
                        brand.soft,
                    ))
                })
            }
            return
        }
        body.gap(14)
        body.addView(brandCard().apply {
            setPaddingRelative(paddingStart, dp(4), paddingEnd, dp(4))
            addEntryRows(key, entries, leadingDivider = false)
        })
    }

    private fun addPreset(preset: DictionaryEntry, entries: List<DictionaryEntry>, query: String) {
        val title = preset.text
        val key = preset.id
        val open = expanded == key || query.isNotEmpty() && entries.isNotEmpty()
        body.gap(10)
        body.addView(brandCard().apply {
            setPaddingRelative(paddingStart, dp(6), paddingEnd, dp(if (open) 14 else 6))
            addView(row().apply {
                weighted(control(title, Color.TRANSPARENT, brand.ink) {
                    expanded = if (open && query.isEmpty()) null else key
                    if (query.isNotEmpty()) search.text.clear() else render()
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    textSize = 16f
                    setPadding(0, dp(4), 0, dp(4))
                    stateDescription = if (open) getString(R.string.expanded) else getString(R.string.collapsed)
                    contentDescription = getString(R.string.dictionary_preset_description, title)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                        if (open) 0 else R.drawable.ic_settings_chevron, 0)
                    TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(brand.slate))
                })
                addView(brandSwitch(getString(R.string.dictionary_use, title)).apply {
                    isChecked = preset.enabled
                    setOnCheckedChangeListener { _, on ->
                        change { book ->
                            val current = book.presets.firstOrNull { it.id == key }
                            if (current == null) throw InputProblem(R.string.dictionary_preset_changed)
                            book.put(current.copy(enabled = on))
                        }
                    }
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            })
            if (open) {
                addView(button(getString(R.string.dictionary_edit_preset), Emphasis.SEGMENT) { editor(EntryType.PRESET, preset) }.apply {
                    contentDescription = getString(R.string.dictionary_edit_named_preset, title)
                })
                addContents(key, entries)
            }
        })
    }

    private fun LinearLayout.addContents(key: String, entries: List<DictionaryEntry>) {
        if (entries.isEmpty()) {
            gap(8)
            addView(label(getString(R.string.dictionary_add_hint), 14f, brand.soft))
        }
        gap(12)
        addView(row().apply {
            weighted(button(getString(R.string.dictionary_add_word), Emphasis.PRIMARY) { setSubpage(EntryType.WORD, key) })
            addView(View(host), LinearLayout.LayoutParams(dp(8), 1))
            weighted(button(getString(R.string.dictionary_add_correction), Emphasis.SECONDARY) { setSubpage(EntryType.CORRECTION, key) })
        })
        if (entries.isNotEmpty()) gap(12)
        addEntryRows(key, entries)
    }

    private fun TextView.showEntry(entry: DictionaryEntry) {
        if (entry.type != EntryType.CORRECTION) {
            text = if (entry.extra.isEmpty()) entry.text else "${entry.text}\n${entry.extra}"
            contentDescription = getString(R.string.dictionary_edit, text)
            return
        }

        // Keep the entire replacement pair in one touch target and one TalkBack label.
        val prefix = "→\u00a0"
        val start = entry.text.length + 1
        textSize = 16f
        typeface = Typeface.DEFAULT
        setTextColor(if (entry.enabled) brand.ink else brand.soft)
        val indent = paint.measureText(prefix).roundToInt()
        text = SpannableString("${entry.text}\n$prefix${entry.extra}").apply {
            setSpan(ForegroundColorSpan(brand.soft), 0, entry.text.length, SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(0.875f), 0, entry.text.length, SPAN_EXCLUSIVE_EXCLUSIVE)
            val accent = if (entry.enabled) brand.slate else brand.soft
            setSpan(ForegroundColorSpan(accent), start, start + prefix.length, SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), start + prefix.length, length, SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(LeadingMarginSpan.Standard(0, indent), start, length, SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val rule = getString(R.string.dictionary_rule, entry.text, entry.extra)
        contentDescription = getString(R.string.dictionary_edit_rule, rule)
    }

    private fun LinearLayout.addEntryRows(
        key: String,
        entries: List<DictionaryEntry>,
        leadingDivider: Boolean = true,
    ) {
        val limit = limits[key] ?: 20
        for ((index, entry) in entries.take(limit).withIndex()) {
            if (leadingDivider || index > 0) deviceRowDivider()
            addView(row().apply {
                weighted(control("", Color.TRANSPARENT, brand.ink) { editor(entry.type, entry) }.apply {
                    showEntry(entry)
                    setPadding(0, dp(8), 0, dp(8))
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                })
                if (entry.type == EntryType.CORRECTION) {
                    addView(brandSwitch(getString(R.string.dictionary_use_rule, entry.text)).apply {
                        isChecked = entry.enabled
                        setOnCheckedChangeListener { _, on -> change { book ->
                            requireInput(entry in book.items, R.string.dictionary_correction_changed)
                            book.put(entry.copy(enabled = on))
                        } }
                    })
                }
            })
        }
        if (entries.size > limit) {
            addView(button(getString(R.string.dictionary_more), Emphasis.SEGMENT) { limits[key] = limit + 20; render() })
        }
    }

    private fun editor(type: EntryType, original: DictionaryEntry? = null) {
        val destination = editingOwner
        val title = when (type) {
            EntryType.WORD -> getString(R.string.dictionary_edit_word)
            EntryType.CORRECTION -> getString(R.string.dictionary_edit_correction)
            else -> if (original == null) getString(R.string.dictionary_new_preset) else getString(R.string.dictionary_edit_preset)
        }
        val form = column().apply { setPadding(dp(22), dp(8), dp(22), dp(8)) }
        fun input(hint: String, value: String): EditText {
            form.gap(10)
            val field = field(hint, value).apply {
                id = View.generateViewId()
                this.hint = null
            }
            form.addView(label(hint, 14f, brand.ink).apply { labelFor = field.id })
            form.gap(5)
            form.addView(field)
            return field
        }
        val first = input(when (type) {
            EntryType.WORD -> getString(R.string.dictionary_word_limit)
            EntryType.CORRECTION -> getString(R.string.dictionary_replace)
            else -> getString(R.string.dictionary_preset_limit)
        }, original?.text.orEmpty())
        val second = when (type) {
            EntryType.WORD -> input(getString(R.string.dictionary_pronunciation_limit), original?.extra.orEmpty())
            EntryType.CORRECTION -> input(getString(R.string.dictionary_with), original?.extra.orEmpty())
            else -> null
        }
        val help = if (type == EntryType.CORRECTION) getString(R.string.dictionary_field_limit) else ""
        val message = label(help, 14f, brand.soft).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.gap(8)
        form.addView(message)
        val cloud = availableOwner
        val copy = if (destination == null && cloud != null && original?.isContent == true) {
            button(getString(R.string.dictionary_copy), Emphasis.SECONDARY) {}.also { form.addView(it) }
        } else null
        val builder = AlertDialog.Builder(host).setTitle(if (destination == null) title else getString(R.string.dictionary_cloud_title, title))
            .setView(ScrollView(host).apply { addView(form) })
            .setPositiveButton(getString(R.string.dictionary_save), null).setNegativeButton(getString(R.string.floating_bubble_cancel), null)
        if (original != null) builder.setNeutralButton(getString(R.string.dictionary_delete)) { _, _ -> delete(original, destination) }
        val window = builder.show()
        window.ensureDictionaryTouchTargets()
        dialog = window
        val save = window.getButton(AlertDialog.BUTTON_POSITIVE)
        fun submit(copyToCloud: Boolean) {
            val value = first.text.toString()
            val extra = second?.text?.toString().orEmpty()
            val entry = (original ?: DictionaryEntry(type, value)).copy(text = value, extra = extra)
            save.isEnabled = false
            copy?.isEnabled = false
            store.edit({ book ->
                if (copyToCloud) {
                    requireInput(original in checkNotNull(store.state).book.items, R.string.dictionary_reopen_copy)
                    book.copyToPersonal(entry)
                } else {
                    if (original != null) requireInput(original in book.items, R.string.dictionary_reopen_edit)
                    book.put(entry)
                }
            }, if (copyToCloud) checkNotNull(cloud) else destination) { failure ->
                if (detached || !window.isShowing) return@edit
                save.isEnabled = true
                copy?.isEnabled = true
                if (failure != null) {
                    message.setTextColor(brand.warning)
                    message.text = failure
                } else {
                    window.dismiss()
                    if (copyToCloud) {
                        Toast.makeText(host, getString(R.string.dictionary_copied), Toast.LENGTH_SHORT).show()
                        return@edit
                    }
                    if (type == EntryType.PRESET) expanded = entry.id
                    search.text.clear()
                    error = null
                    render()
                }
            }
        }
        save.setOnClickListener { submit(false) }
        copy?.setOnClickListener { submit(true) }
    }

    private fun delete(entry: DictionaryEntry, destination: String?) {
        var removed = emptyList<DictionaryEntry>()
        store.edit({ book ->
            requireInput(entry in book.items, R.string.dictionary_reopen_delete)
            removed = book.items.filter { it.id == entry.id || it.parent == entry.id }
            book.remove(entry.id)
        }, destination) { failure ->
            if (detached || editingOwner != destination) return@edit
            if (failure == null) undo = removed
            error = failure
            showNotice()
            scroll.post { scroll.scrollTo(0, 0) }
        }
    }

    private fun change(edit: (DictionaryBook) -> DictionaryBook) {
        val destination = editingOwner
        store.edit(edit, destination) { failure ->
            if (!detached && editingOwner == destination) {
                error = failure
                render()
                if (error != null) scroll.scrollTo(0, 0)
            }
        }
    }

    private fun showNotice() {
        notice.removeAllViews()
        error?.let { notice.addView(label(it, 14f, brand.warning)) }
        if (undo.isNotEmpty()) {
            val restore = undo
            val destination = editingOwner
            notice.addView(row().apply {
                weighted(label(if (restore.any { it.type == EntryType.PRESET }) getString(R.string.dictionary_preset_deleted) else getString(R.string.dictionary_entry_deleted), 15f))
                addView(button(getString(R.string.dictionary_undo), Emphasis.SEGMENT) {
                    store.edit({ it.copy(items = it.items + restore) }, destination) { failure ->
                        if (detached || editingOwner != destination) return@edit
                        if (failure == null && undo === restore) undo = emptyList()
                        error = failure
                        showNotice()
                    }
                })
            })
        }
    }
}

internal fun AlertDialog.ensureDictionaryTouchTargets() {
    for (id in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_POSITIVE)) {
        getButton(id)?.apply {
            minimumHeight = context.dp(MIN_TOUCH_DP)
            minimumWidth = maxOf(minimumWidth, context.dp(MIN_TOUCH_DP))
        }
    }
}

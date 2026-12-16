import { useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { APP_SLUG } from '../../lib/constants'
import {
  Check,
  CloudUpload,
  Download,
  FileJson,
  FileSpreadsheet,
  Pencil,
  Search,
  Trash2,
  Upload,
  X,
} from 'lucide-react'
import { useAppStore, type CorrectionRule, type DictionaryEntry } from '../../stores/appStore'
import {
  addCorrectionRule,
  addDictionaryEntry,
  commitDictionaryImport,
  exportDictionaryCsv,
  exportDictionaryJson,
  getCorrectionRules,
  getDictionary,
  previewDictionaryImport,
  removeCorrectionRule,
  removeDictionaryEntry,
  setCorrectionRuleEnabled,
  updateCorrectionRule,
  updateDictionaryEntry,
  type CloudDictionary,
  type DictionaryImportFormat,
  type DictionaryImportReport,
} from '../../lib/tauri'
import {
  CloudDictionaryContext,
  cloudEdited,
  dictionaryUpdated,
  onDictionaryUpdate,
} from '../DictionaryPage/dictionaryBook'
import { toast } from '../toast-service'
import { DictionaryImportDialog } from './DictionaryImportDialog'
import { DictionaryAddForm } from './DictionaryAddForm'
import { SegmentedControl } from './shared/SegmentedControl'
import { Toggle } from './shared/Toggle'
import { Group, Row } from '../ui/Group'

const MAX_IMPORT_BYTES = 1024 * 1024

type EditingRow =
  | { kind: 'dictionary'; id: number; word: string; pronunciation: string }
  | {
      kind: 'correction'
      id: number
      pattern: string
      replacement: string
      enabled: boolean
    }
  | null

interface PendingImport {
  fileName: string
  bytes: number[]
  format: DictionaryImportFormat
  report: DictionaryImportReport
}

function importFormat(fileName: string): DictionaryImportFormat | null {
  const extension = fileName.split('.').pop()?.toLowerCase()
  return extension === 'txt' || extension === 'csv' || extension === 'json' ? extension : null
}

function downloadText(content: string, format: 'json' | 'csv') {
  const type = format === 'json' ? 'application/json' : 'text/csv;charset=utf-8'
  const blob = new Blob([content], { type })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${APP_SLUG}-dictionary-${new Date().toISOString().slice(0, 10)}.${format}`
  link.click()
  URL.revokeObjectURL(url)
}

export function DictionaryPane({
  preset,
  cloud,
  readOnly = false,
}: { preset?: string; cloud?: CloudDictionary; readOnly?: boolean } = {}) {
  const availableCloud = useContext(CloudDictionaryContext)
  const copyTarget = cloud ? undefined : availableCloud
  const personal = useAppStore((state) => state.dictionary)
  const setDictionary = useAppStore((state) => state.setDictionary)
  const personalRules = useAppStore((state) => state.correctionRules)
  const setCorrectionRules = useAppStore((state) => state.setCorrectionRules)
  const [entries, setEntries] = useState<typeof personal>([])
  const [rules, setRules] = useState<typeof personalRules>([])
  const dictionary = cloud || preset ? entries : personal
  const correctionRules = cloud || preset ? rules : personalRules
  const { t } = useTranslation()
  const [activeSection, setActiveSection] = useState<'words' | 'corrections'>('words')
  const [search, setSearch] = useState('')
  const [editing, setEditing] = useState<EditingRow>(null)
  const [exportMenuOpen, setExportMenuOpen] = useState(false)
  const [pendingImport, setPendingImport] = useState<PendingImport | null>(null)
  const [committingImport, setCommittingImport] = useState(false)
  const importInputRef = useRef<HTMLInputElement>(null)
  const importButtonRef = useRef<HTMLButtonElement>(null)
  const exportButtonRef = useRef<HTMLButtonElement>(null)

  const query = search.trim().toLocaleLowerCase()
  const filteredDictionary = useMemo(
    () =>
      query
        ? dictionary.filter((entry) =>
            `${entry.word}\n${entry.pronunciation ?? ''}`.toLocaleLowerCase().includes(query),
          )
        : dictionary,
    [dictionary, query],
  )
  const filteredCorrections = useMemo(
    () =>
      query
        ? correctionRules.filter((rule) =>
            `${rule.pattern}\n${rule.replacement}`.toLocaleLowerCase().includes(query),
          )
        : correctionRules,
    [correctionRules, query],
  )

  const mounted = useRef(false)
  const generation = useRef(0)
  const load = useCallback(async () => {
    const request = ++generation.current
    const [nextDictionary, nextCorrections] = await Promise.all([
      getDictionary(preset, cloud),
      getCorrectionRules(preset, cloud),
    ])
    if (!mounted.current || generation.current !== request) return
    if (cloud || preset) {
      setEntries(nextDictionary)
      setRules(nextCorrections)
    } else {
      setDictionary(nextDictionary)
      setCorrectionRules(nextCorrections)
    }
  }, [cloud, preset, setCorrectionRules, setDictionary])
  useEffect(() => {
    mounted.current = true
    const reload = () =>
      void load().catch(() => {
        if (mounted.current) toast.error(t('dictionary.loadFailed'))
      })
    if (cloud || preset !== undefined) reload()
    const unsubscribe = onDictionaryUpdate(cloud, reload)
    return () => {
      mounted.current = false
      unsubscribe()
    }
  }, [cloud, preset, load, t])
  const refreshDictionary = async () => {
    cloudEdited(cloud)
    if (mounted.current) await load()
    else dictionaryUpdated(cloud)
  }

  const closeExportMenu = useCallback(() => {
    setExportMenuOpen(false)
    window.setTimeout(() => exportButtonRef.current?.focus(), 0)
  }, [])

  useEffect(() => {
    if (!exportMenuOpen) return
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return
      event.preventDefault()
      closeExportMenu()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [closeExportMenu, exportMenuOpen])

  const handleRemove = async (id: number) => {
    try {
      await removeDictionaryEntry(id, cloud)
      await refreshDictionary()
    } catch (error) {
      console.error('Failed to remove entry:', error)
      toast.error(t('dictionary.failedToRemove'))
    }
  }

  const handleRemoveCorrection = async (id: number) => {
    try {
      await removeCorrectionRule(id, cloud)
      await refreshDictionary()
    } catch (error) {
      console.error('Failed to remove correction rule:', error)
      toast.error(t('dictionary.failedToRemoveCorrection'))
    }
  }

  const handleToggleCorrection = async (id: number, enabled: boolean) => {
    try {
      await setCorrectionRuleEnabled(id, enabled, cloud)
      await refreshDictionary()
    } catch (error) {
      console.error('Failed to update correction rule:', error)
      toast.error(t('dictionary.failedToUpdateCorrection'))
    }
  }

  const saveEdit = async () => {
    if (!editing) return
    try {
      if (editing.kind === 'dictionary') {
        const nextWord = editing.word.trim()
        if (!nextWord) return
        await updateDictionaryEntry(
          editing.id,
          nextWord,
          editing.pronunciation.trim() || null,
          cloud,
        )
      } else {
        const nextPattern = editing.pattern.trim()
        const nextReplacement = editing.replacement.trim()
        if (!nextPattern || !nextReplacement) return
        await updateCorrectionRule(editing.id, nextPattern, nextReplacement, editing.enabled, cloud)
      }
      setEditing((current) => (current === editing ? null : current))
      await refreshDictionary()
    } catch (error) {
      console.error('Failed to edit dictionary row:', error)
      toast.error(t('dictionary.failedToUpdate'))
    }
  }

  const handleImportFile = async (file: File | undefined) => {
    if (!file) return
    const format = importFormat(file.name)
    if (!format) {
      toast.error(t('dictionary.importUnsupported'))
      return
    }
    if (file.size > MAX_IMPORT_BYTES) {
      toast.error(t('dictionary.importTooLarge'))
      return
    }
    try {
      const bytes = Array.from(new Uint8Array(await file.arrayBuffer()))
      if (!mounted.current) return
      const report = await previewDictionaryImport(bytes, format, preset, cloud)
      setPendingImport({ fileName: file.name, bytes, format, report })
    } catch (error) {
      console.error('Failed to preview dictionary import:', error)
      toast.error(t('dictionary.importFailed'))
    }
  }

  const closeImport = useCallback(() => {
    setPendingImport(null)
    window.setTimeout(() => importButtonRef.current?.focus(), 0)
  }, [])

  const confirmImport = async () => {
    if (!pendingImport) return
    setCommittingImport(true)
    try {
      const report = await commitDictionaryImport(
        pendingImport.bytes,
        pendingImport.format,
        preset,
        cloud,
      )
      await refreshDictionary()
      setPendingImport(null)
      toast.success(t('dictionary.importComplete', { count: report.accepted }))
    } catch (error) {
      console.error('Failed to import dictionary:', error)
      toast.error(t('dictionary.importFailed'))
    } finally {
      setCommittingImport(false)
    }
  }

  const exportContent = async (format: 'json' | 'csv') => {
    try {
      const content =
        format === 'json'
          ? await exportDictionaryJson(preset, cloud)
          : await exportDictionaryCsv(preset, cloud)
      if (!mounted.current) return
      downloadText(content, format)
      closeExportMenu()
    } catch (error) {
      console.error('Failed to export dictionary:', error)
      toast.error(t('dictionary.exportFailed'))
    }
  }

  const iconButton = 'btn-icon h-[26px] w-[26px]'
  const rowField = 'field min-w-0 flex-1 text-[12px]'

  return (
    <div>
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        {!readOnly && (
          <SegmentedControl
            ariaLabel={t('nav.dictionary')}
            options={[
              { value: 'words', label: t('dictionary.words') },
              { value: 'corrections', label: t('dictionary.corrections') },
            ]}
            value={activeSection}
            onChange={(value) => setActiveSection(value as 'words' | 'corrections')}
          />
        )}
        <div className="relative ml-auto min-w-[140px] max-w-[240px] flex-[1_1_140px]">
          <Search
            size={13}
            className="absolute left-2.5 top-1/2 -translate-y-1/2 text-text-tertiary"
          />
          <input
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            placeholder={t('dictionary.searchPlaceholder')}
            className="field w-full pl-7"
          />
        </div>
        {!readOnly && (
          <>
            <button
              ref={importButtonRef}
              type="button"
              onClick={() => importInputRef.current?.click()}
              aria-label={t('dictionary.import')}
              title={t('dictionary.import')}
              className="btn-icon"
            >
              <Upload size={14} />
            </button>
            <input
              ref={importInputRef}
              type="file"
              accept=".txt,.csv,.json,text/plain,text/csv,application/json"
              aria-label={t('dictionary.importFile')}
              className="hidden"
              onChange={(event) => {
                const file = event.target.files?.[0]
                event.target.value = ''
                void handleImportFile(file)
              }}
            />
          </>
        )}
        <div className="relative">
          <button
            ref={exportButtonRef}
            type="button"
            onClick={() => setExportMenuOpen((open) => !open)}
            aria-label={t('dictionary.export')}
            title={t('dictionary.export')}
            aria-haspopup="menu"
            aria-expanded={exportMenuOpen}
            className="btn-icon"
          >
            <Download size={14} />
          </button>
          {exportMenuOpen && (
            <>
              <div className="fixed inset-0 z-30" onClick={closeExportMenu} />
              <div role="menu" className="menu absolute right-0 top-9 z-40 min-w-32 py-1">
                <button
                  type="button"
                  role="menuitem"
                  onClick={() => void exportContent('json')}
                  className="menu-item"
                >
                  <FileJson size={13} />
                  {t('dictionary.exportJson')}
                </button>
                <button
                  type="button"
                  role="menuitem"
                  onClick={() => void exportContent('csv')}
                  className="menu-item"
                >
                  <FileSpreadsheet size={13} />
                  {t('dictionary.exportCsv')}
                </button>
              </div>
            </>
          )}
        </div>
      </div>

      {!readOnly && (
        <DictionaryAddForm
          preset={preset}
          cloud={cloud}
          activeSection={activeSection}
          onAdded={refreshDictionary}
        />
      )}

      {activeSection === 'words' && (
        <>
          <Group label={t('dictionary.wordCount', { count: filteredDictionary.length })}>
            {filteredDictionary.length === 0 ? (
              <Row>
                <p className="py-3 text-center text-[13px] text-text-tertiary">
                  {t('dictionary.noEntries')}
                </p>
              </Row>
            ) : (
              filteredDictionary.map((entry) =>
                editing?.kind === 'dictionary' && editing.id === entry.id ? (
                  <div key={entry.id} className="row flex-nowrap py-2">
                    <input
                      aria-label={t('dictionary.word')}
                      value={editing.word}
                      onChange={(event) => setEditing({ ...editing, word: event.target.value })}
                      className={rowField}
                    />
                    <input
                      aria-label={t('dictionary.pronunciation')}
                      value={editing.pronunciation}
                      onChange={(event) =>
                        setEditing({ ...editing, pronunciation: event.target.value })
                      }
                      className={rowField}
                    />
                    <div className="flex flex-none justify-end">
                      <button
                        type="button"
                        onClick={() => void saveEdit()}
                        aria-label={t('dictionary.saveEdit')}
                        title={t('dictionary.saveEdit')}
                        className={`${iconButton} text-success`}
                      >
                        <Check size={14} />
                      </button>
                      <button
                        type="button"
                        onClick={() => setEditing(null)}
                        aria-label={t('dictionary.cancelEdit')}
                        title={t('dictionary.cancelEdit')}
                        className={iconButton}
                      >
                        <X size={14} />
                      </button>
                    </div>
                  </div>
                ) : (
                  <div key={entry.id} className="row flex-nowrap">
                    <span className="min-w-0 flex-1 truncate text-[13px] text-text-primary">
                      {entry.word}
                    </span>
                    {!readOnly && (
                      <span className="mono-value min-w-0 flex-1 truncate text-right">
                        {entry.pronunciation || '—'}
                      </span>
                    )}
                    {copyTarget && <CopyToCloud cloud={copyTarget} row={entry} />}
                    {!readOnly && (
                      <div className="flex flex-none justify-end">
                        <button
                          type="button"
                          onClick={() =>
                            setEditing({
                              kind: 'dictionary',
                              id: entry.id,
                              word: entry.word,
                              pronunciation: entry.pronunciation ?? '',
                            })
                          }
                          aria-label={`${t('dictionary.editEntry')} ${entry.word}`}
                          title={t('dictionary.editEntry')}
                          className={iconButton}
                        >
                          <Pencil size={13} />
                        </button>
                        <button
                          type="button"
                          onClick={() => void handleRemove(entry.id)}
                          aria-label={t('dictionary.removeEntry')}
                          title={t('dictionary.removeEntry')}
                          className={`${iconButton} hover:text-error`}
                        >
                          <Trash2 size={13} />
                        </button>
                      </div>
                    )}
                  </div>
                ),
              )
            )}
          </Group>
        </>
      )}

      {activeSection === 'corrections' && (
        <>
          <Group label={t('dictionary.correctionCount', { count: filteredCorrections.length })}>
            {filteredCorrections.length === 0 ? (
              <Row>
                <p className="py-3 text-center text-[13px] text-text-tertiary">
                  {t('dictionary.noCorrections')}
                </p>
              </Row>
            ) : (
              filteredCorrections.map((rule) =>
                editing?.kind === 'correction' && editing.id === rule.id ? (
                  <div key={rule.id} className="row flex-nowrap py-2">
                    <Toggle
                      checked={editing.enabled}
                      onChange={() => {}}
                      label={t('dictionary.toggleCorrection')}
                      hideLabel
                      disabled
                    />
                    <input
                      aria-label={t('dictionary.wrongPhrase')}
                      value={editing.pattern}
                      onChange={(event) => setEditing({ ...editing, pattern: event.target.value })}
                      className={rowField}
                    />
                    <input
                      aria-label={t('dictionary.correctPhrase')}
                      value={editing.replacement}
                      onChange={(event) =>
                        setEditing({ ...editing, replacement: event.target.value })
                      }
                      className={rowField}
                    />
                    <div className="flex flex-none justify-end">
                      <button
                        type="button"
                        onClick={() => void saveEdit()}
                        aria-label={t('dictionary.saveEdit')}
                        title={t('dictionary.saveEdit')}
                        className={`${iconButton} text-success`}
                      >
                        <Check size={14} />
                      </button>
                      <button
                        type="button"
                        onClick={() => setEditing(null)}
                        aria-label={t('dictionary.cancelEdit')}
                        title={t('dictionary.cancelEdit')}
                        className={iconButton}
                      >
                        <X size={14} />
                      </button>
                    </div>
                  </div>
                ) : (
                  <div key={rule.id} className="row flex-nowrap">
                    <div className="min-w-0 flex-1">
                      <p className="truncate text-[13px] text-text-primary">{rule.pattern}</p>
                      <p className="row-help truncate">{rule.replacement}</p>
                    </div>
                    {copyTarget && <CopyToCloud cloud={copyTarget} row={rule} />}
                    <Toggle
                      checked={rule.enabled}
                      onChange={(checked) => void handleToggleCorrection(rule.id, checked)}
                      label={t('dictionary.toggleCorrection')}
                      hideLabel
                    />
                    <div className="flex flex-none justify-end">
                      <button
                        type="button"
                        onClick={() =>
                          setEditing({
                            kind: 'correction',
                            id: rule.id,
                            pattern: rule.pattern,
                            replacement: rule.replacement,
                            enabled: rule.enabled,
                          })
                        }
                        aria-label={`${t('dictionary.editCorrection')} ${rule.pattern}`}
                        title={t('dictionary.editCorrection')}
                        className={iconButton}
                      >
                        <Pencil size={13} />
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleRemoveCorrection(rule.id)}
                        aria-label={t('dictionary.removeCorrection')}
                        title={t('dictionary.removeCorrection')}
                        className={`${iconButton} hover:text-error`}
                      >
                        <Trash2 size={13} />
                      </button>
                    </div>
                  </div>
                ),
              )
            )}
          </Group>
        </>
      )}

      {pendingImport && (
        <DictionaryImportDialog
          fileName={pendingImport.fileName}
          destination={availableCloud ? t(cloud ? 'dictSync.cloud' : 'dictSync.local') : undefined}
          report={pendingImport.report}
          committing={committingImport}
          onCancel={closeImport}
          onConfirm={() => void confirmImport()}
        />
      )}
    </div>
  )
}

function CopyToCloud({
  cloud,
  row,
}: {
  cloud: CloudDictionary
  row: DictionaryEntry | CorrectionRule
}) {
  const { t } = useTranslation()
  const [busy, setBusy] = useState(false)
  const copy = async () => {
    setBusy(true)
    try {
      if ('word' in row) await addDictionaryEntry(row.word, row.pronunciation, '', cloud)
      else await addCorrectionRule(row.pattern, row.replacement, '', cloud, row.enabled)
      cloudEdited(cloud)
      dictionaryUpdated(cloud)
      toast.success(t('dictSync.copied'))
    } catch {
      toast.error(t('dictSync.copyFailed'))
    } finally {
      setBusy(false)
    }
  }
  return (
    <button
      type="button"
      className="btn-secondary h-[26px] shrink-0 px-2 text-[12px]"
      title={t('dictSync.copyPersonal')}
      aria-label={`${t('dictSync.copy')} ${'word' in row ? row.word : row.pattern}`}
      onClick={() => void copy()}
      disabled={busy}
    >
      <CloudUpload size={13} />
      {t('dictSync.copy')}
    </button>
  )
}

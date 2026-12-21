import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { DictionaryPane } from '../DictionaryPane'
import * as tauri from '../../../lib/tauri'
import { useAppStore } from '../../../stores/appStore'
import { toast } from '../../toast-service'

vi.mock('../../../lib/tauri')
vi.mock('../../toast-service', () => ({ toast: { error: vi.fn(), success: vi.fn() } }))

vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string) => {
      const translations: Record<string, string> = {
        'dictionary.word': 'Word',
        'dictionary.words': 'Words',
        'dictionary.pronunciation': 'Pronunciation',
        'dictionary.pronunciationOptional': 'Pronunciation optional',
        'dictionary.add': 'Add',
        'dictionary.addCorrection': 'Add correction',
        'dictionary.noEntries': 'No words yet',
        'dictionary.corrections': 'Corrections',
        'dictionary.wrongPhrase': 'Wrong phrase',
        'dictionary.correctPhrase': 'Correct phrase',
        'dictionary.noCorrections': 'No corrections yet',
        'dictionary.searchPlaceholder': 'Search dictionary',
        'dictionary.import': 'Import dictionary',
        'dictionary.importFile': 'Import dictionary file',
        'dictionary.export': 'Export dictionary',
        'dictionary.exportJson': 'Export JSON',
        'dictionary.exportCsv': 'Export CSV',
        'dictionary.editEntry': 'Edit entry',
        'dictionary.editCorrection': 'Edit correction',
        'dictionary.saveEdit': 'Save edit',
        'dictionary.cancelEdit': 'Cancel edit',
        'dictionary.importTitle': 'Import dictionary',
        'dictionary.importAccepted': 'Accepted',
        'dictionary.importDuplicates': 'Duplicates',
        'dictionary.importInvalid': 'Invalid',
        'dictionary.confirmImport': 'Import',
        'common.cancel': 'Cancel',
      }
      return translations[key] || key
    },
  }),
}))

describe('DictionaryPane', () => {
  beforeEach(() => {
    useAppStore.setState(useAppStore.getInitialState(), true)
    vi.clearAllMocks()
    vi.mocked(tauri.getDictionary).mockImplementation(async () => useAppStore.getState().dictionary)
    vi.mocked(tauri.getCorrectionRules).mockImplementation(
      async () => useAppStore.getState().correctionRules,
    )
    vi.mocked(tauri.addDictionaryEntry).mockResolvedValue(undefined)
    vi.mocked(tauri.removeDictionaryEntry).mockResolvedValue(undefined)
    vi.mocked(tauri.addCorrectionRule).mockResolvedValue(undefined)
    vi.mocked(tauri.removeCorrectionRule).mockResolvedValue(undefined)
    vi.mocked(tauri.setCorrectionRuleEnabled).mockResolvedValue(undefined)
    vi.mocked(tauri.updateDictionaryEntry).mockResolvedValue(undefined)
    vi.mocked(tauri.updateCorrectionRule).mockResolvedValue(undefined)
    vi.mocked(tauri.previewDictionaryImport).mockResolvedValue({
      accepted: 0,
      skippedDuplicates: 0,
      skippedInvalid: 0,
      errors: [],
    })
    vi.mocked(tauri.commitDictionaryImport).mockResolvedValue({
      accepted: 0,
      skippedDuplicates: 0,
      skippedInvalid: 0,
      errors: [],
    })
    vi.mocked(tauri.exportDictionaryJson).mockResolvedValue('{}')
    vi.mocked(tauri.exportDictionaryCsv).mockResolvedValue('type,word\n')
  })

  afterEach(() => {
    cleanup()
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('shows words and corrections as separate compact sections', () => {
    render(<DictionaryPane />)

    expect(screen.getByRole('button', { name: 'Words' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Corrections' })).toBeInTheDocument()
    expect(screen.getByPlaceholderText('Pronunciation optional')).toBeInTheDocument()
    expect(screen.queryByPlaceholderText('Wrong phrase')).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))

    expect(screen.getByPlaceholderText('Wrong phrase')).toBeInTheDocument()
    expect(screen.getByPlaceholderText('Correct phrase')).toBeInTheDocument()
    expect(screen.getByText('No corrections yet')).toBeInTheDocument()
    expect(screen.queryByPlaceholderText('Pronunciation optional')).toBeNull()
  })

  it('preserves unfinished drafts when switching sections', () => {
    render(<DictionaryPane />)

    fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'TalkMore' } })
    fireEvent.change(screen.getByPlaceholderText('Pronunciation optional'), {
      target: { value: 'talk more' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))
    fireEvent.change(screen.getByPlaceholderText('Wrong phrase'), {
      target: { value: 'talk more app' },
    })
    fireEvent.change(screen.getByPlaceholderText('Correct phrase'), {
      target: { value: 'TalkMore' },
    })

    fireEvent.click(screen.getByRole('button', { name: 'Words' }))
    expect(screen.getByPlaceholderText('Word')).toHaveValue('TalkMore')
    expect(screen.getByPlaceholderText('Pronunciation optional')).toHaveValue('talk more')

    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))
    expect(screen.getByPlaceholderText('Wrong phrase')).toHaveValue('talk more app')
    expect(screen.getByPlaceholderText('Correct phrase')).toHaveValue('TalkMore')
  })

  it('adds a correction rule and refreshes correction rules', async () => {
    vi.mocked(tauri.getCorrectionRules).mockResolvedValueOnce([
      { id: 1, pattern: '拓肯', replacement: 'Token', enabled: true },
    ])

    render(<DictionaryPane />)
    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))

    fireEvent.change(screen.getByPlaceholderText('Wrong phrase'), {
      target: { value: ' 拓肯 ' },
    })
    fireEvent.change(screen.getByPlaceholderText('Correct phrase'), {
      target: { value: ' Token ' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Add correction' }))

    await waitFor(() => {
      expect(tauri.addCorrectionRule).toHaveBeenCalledWith('拓肯', 'Token', undefined, undefined)
      expect(screen.getByText('拓肯')).toBeInTheDocument()
      expect(screen.getByText('Token')).toBeInTheDocument()
      expect(screen.getByPlaceholderText('Wrong phrase')).toHaveValue('')
      expect(screen.getByPlaceholderText('Correct phrase')).toHaveValue('')
    })
  })

  it.each([
    { pronunciation: ' sea brin ', savedPronunciation: 'sea brin' },
    { pronunciation: '   ', savedPronunciation: null },
  ])(
    'adds a trimmed word with pronunciation $savedPronunciation and refreshes the list',
    async ({ pronunciation, savedPronunciation }) => {
      vi.mocked(tauri.getDictionary).mockResolvedValueOnce([
        { id: 1, word: 'Seabryn', pronunciation: savedPronunciation },
      ])
      render(<DictionaryPane />)
      fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: ' Seabryn ' } })
      fireEvent.change(screen.getByPlaceholderText('Pronunciation optional'), {
        target: { value: pronunciation },
      })
      fireEvent.click(screen.getByRole('button', { name: 'Add' }))

      expect(await screen.findByText('Seabryn')).toBeInTheDocument()
      expect(tauri.addDictionaryEntry).toHaveBeenCalledWith(
        'Seabryn',
        savedPronunciation,
        undefined,
        undefined,
      )
      expect(screen.getByPlaceholderText('Word')).toHaveValue('')
      expect(screen.getByPlaceholderText('Pronunciation optional')).toHaveValue('')
      expect(tauri.getCorrectionRules).toHaveBeenCalledTimes(1)
    },
  )

  it('requires a nonblank word and both nonblank correction fields', () => {
    render(<DictionaryPane />)
    const wordAdd = screen.getByRole('button', { name: 'Add' })
    expect(wordAdd).toBeDisabled()
    fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: '   ' } })
    expect(wordAdd).toBeDisabled()
    fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'Seabryn' } })
    expect(wordAdd).toBeEnabled()

    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))
    const correctionAdd = screen.getByRole('button', { name: 'Add correction' })
    expect(correctionAdd).toBeDisabled()
    fireEvent.change(screen.getByPlaceholderText('Wrong phrase'), {
      target: { value: 'sea brin' },
    })
    fireEvent.change(screen.getByPlaceholderText('Correct phrase'), { target: { value: '   ' } })
    expect(correctionAdd).toBeDisabled()
    fireEvent.change(screen.getByPlaceholderText('Correct phrase'), {
      target: { value: 'Seabryn' },
    })
    expect(correctionAdd).toBeEnabled()
    expect(tauri.addDictionaryEntry).not.toHaveBeenCalled()
    expect(tauri.addCorrectionRule).not.toHaveBeenCalled()
  })

  it.each([
    {
      section: 'Words',
      api: 'addDictionaryEntry' as const,
      fields: ['Word', 'Pronunciation optional'],
      button: 'Add',
      error: 'dictionary.failedToAdd',
    },
    {
      section: 'Corrections',
      api: 'addCorrectionRule' as const,
      fields: ['Wrong phrase', 'Correct phrase'],
      button: 'Add correction',
      error: 'dictionary.failedToAddCorrection',
    },
  ])(
    'retains the $section draft and reports a failed add without refreshing',
    async ({ section, api, fields, button, error }) => {
      vi.spyOn(console, 'error').mockImplementation(() => {})
      vi.mocked(tauri[api]).mockRejectedValueOnce(new Error('Write failed'))
      render(<DictionaryPane />)
      fireEvent.click(screen.getByRole('button', { name: section }))
      fireEvent.change(screen.getByPlaceholderText(fields[0]), {
        target: { value: ' first draft ' },
      })
      fireEvent.change(screen.getByPlaceholderText(fields[1]), {
        target: { value: ' second draft ' },
      })
      fireEvent.click(screen.getByRole('button', { name: button }))

      await waitFor(() => expect(toast.error).toHaveBeenCalledWith(error))
      expect(screen.getByPlaceholderText(fields[0])).toHaveValue(' first draft ')
      expect(screen.getByPlaceholderText(fields[1])).toHaveValue(' second draft ')
      expect(tauri.getDictionary).not.toHaveBeenCalled()
      expect(tauri.getCorrectionRules).not.toHaveBeenCalled()
    },
  )

  it('clears only the submitted draft when the user switches sections before the add finishes', async () => {
    let finishAdd!: () => void
    vi.mocked(tauri.addDictionaryEntry).mockReturnValueOnce(
      new Promise((resolve) => {
        finishAdd = resolve
      }),
    )
    render(<DictionaryPane />)
    fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'Seabryn' } })
    fireEvent.change(screen.getByPlaceholderText('Pronunciation optional'), {
      target: { value: 'sea brin' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Add' }))
    expect(screen.getByPlaceholderText('Word')).toHaveValue('Seabryn')
    expect(tauri.getDictionary).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))
    fireEvent.change(screen.getByPlaceholderText('Wrong phrase'), {
      target: { value: 'sea brin' },
    })
    fireEvent.change(screen.getByPlaceholderText('Correct phrase'), {
      target: { value: 'Seabryn' },
    })

    await act(async () => finishAdd())
    expect(tauri.getDictionary).toHaveBeenCalledTimes(1)
    expect(screen.getByPlaceholderText('Wrong phrase')).toHaveValue('sea brin')
    expect(screen.getByPlaceholderText('Correct phrase')).toHaveValue('Seabryn')
    fireEvent.click(screen.getByRole('button', { name: 'Words' }))
    expect(screen.getByPlaceholderText('Word')).toHaveValue('')
    expect(screen.getByPlaceholderText('Pronunciation optional')).toHaveValue('')
  })

  it('keeps a successfully added draft cleared when refreshing the list fails', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    vi.mocked(tauri.getDictionary).mockRejectedValueOnce(new Error('Read failed'))
    useAppStore.setState({ dictionary: [{ id: 1, word: 'Existing', pronunciation: null }] })
    render(<DictionaryPane />)
    fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'Seabryn' } })
    fireEvent.click(screen.getByRole('button', { name: 'Add' }))

    await waitFor(() => expect(toast.error).toHaveBeenCalledWith('dictionary.failedToAdd'))
    expect(tauri.addDictionaryEntry).toHaveBeenCalledWith('Seabryn', null, undefined, undefined)
    expect(screen.getByPlaceholderText('Word')).toHaveValue('')
    expect(screen.getByText('Existing')).toBeInTheDocument()
  })

  it('searches words, pronunciations, wrong phrases, and replacements locally', () => {
    useAppStore.setState({
      dictionary: [
        { id: 1, word: 'Seabryn', pronunciation: 'sea brin' },
        { id: 2, word: 'MeloLab', pronunciation: 'mee-lo' },
      ],
      correctionRules: [{ id: 3, pattern: 'sea brin', replacement: 'Seabryn', enabled: true }],
    })
    render(<DictionaryPane />)

    fireEvent.change(screen.getByPlaceholderText('Search dictionary'), {
      target: { value: 'mee-lo' },
    })
    expect(screen.getByText('MeloLab')).toBeInTheDocument()
    expect(screen.queryByText('Seabryn')).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))
    fireEvent.change(screen.getByPlaceholderText('Search dictionary'), {
      target: { value: 'sea brin' },
    })
    expect(screen.getByText('sea brin')).toBeInTheDocument()
  })

  it('edits dictionary and correction rows inline', async () => {
    useAppStore.setState({
      dictionary: [{ id: 1, word: 'Token', pronunciation: null }],
      correctionRules: [{ id: 2, pattern: 'sea brin', replacement: 'Seabryn', enabled: true }],
    })
    render(<DictionaryPane />)

    fireEvent.click(screen.getByRole('button', { name: 'Edit entry Token' }))
    fireEvent.change(screen.getByLabelText('Word'), { target: { value: 'TalkMore' } })
    fireEvent.change(screen.getByLabelText('Pronunciation'), {
      target: { value: 'talk more' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Save edit' }))

    await waitFor(() =>
      expect(tauri.updateDictionaryEntry).toHaveBeenCalledWith(
        1,
        'TalkMore',
        'talk more',
        undefined,
      ),
    )

    fireEvent.click(screen.getByRole('button', { name: 'Corrections' }))
    fireEvent.click(screen.getByRole('button', { name: 'Edit correction sea brin' }))
    fireEvent.change(screen.getByLabelText('Wrong phrase'), { target: { value: 'token' } })
    fireEvent.change(screen.getByLabelText('Correct phrase'), { target: { value: 'Token' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save edit' }))

    await waitFor(() =>
      expect(tauri.updateCorrectionRule).toHaveBeenCalledWith(2, 'token', 'Token', true, undefined),
    )
  })

  it('previews and commits the same import bytes before refreshing both lists', async () => {
    vi.mocked(tauri.previewDictionaryImport).mockResolvedValue({
      accepted: 2,
      skippedDuplicates: 1,
      skippedInvalid: 1,
      errors: [{ row: 4, code: 'dictionary_word_too_long' }],
    })
    vi.mocked(tauri.commitDictionaryImport).mockResolvedValue({
      accepted: 2,
      skippedDuplicates: 1,
      skippedInvalid: 1,
      errors: [{ row: 4, code: 'dictionary_word_too_long' }],
    })
    const file = new File(['Seabryn'], 'terms.txt', { type: 'text/plain' })
    const bytes = new TextEncoder().encode('Seabryn')
    Object.defineProperty(file, 'arrayBuffer', {
      value: vi.fn().mockResolvedValue(bytes.buffer),
    })
    render(<DictionaryPane />)

    fireEvent.change(screen.getByLabelText('Import dictionary file'), {
      target: { files: [file] },
    })

    expect(await screen.findByRole('dialog', { name: 'Import dictionary' })).toBeInTheDocument()
    expect(screen.getByText('2')).toBeInTheDocument()
    expect(screen.getAllByText('1')).toHaveLength(2)
    fireEvent.click(screen.getByRole('button', { name: 'Import' }))

    await waitFor(() => {
      expect(tauri.previewDictionaryImport).toHaveBeenCalledWith(
        Array.from(bytes),
        'txt',
        undefined,
        undefined,
      )
      expect(tauri.commitDictionaryImport).toHaveBeenCalledWith(
        Array.from(bytes),
        'txt',
        undefined,
        undefined,
      )
      expect(tauri.getDictionary).toHaveBeenCalled()
      expect(tauri.getCorrectionRules).toHaveBeenCalled()
    })
  })

  it('exports JSON and CSV through the existing compact menu', async () => {
    const createObjectURL = vi.fn().mockReturnValue('blob:test')
    const revokeObjectURL = vi.fn()
    vi.stubGlobal('URL', { createObjectURL, revokeObjectURL })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    render(<DictionaryPane />)

    fireEvent.click(screen.getByRole('button', { name: 'Export dictionary' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Export JSON' }))
    await waitFor(() => expect(tauri.exportDictionaryJson).toHaveBeenCalled())

    fireEvent.click(screen.getByRole('button', { name: 'Export dictionary' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Export CSV' }))
    await waitFor(() => expect(tauri.exportDictionaryCsv).toHaveBeenCalled())
    expect(createObjectURL).toHaveBeenCalledTimes(2)
    expect(click).toHaveBeenCalledTimes(2)

    click.mockRestore()
    vi.unstubAllGlobals()
  })
})

import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { useAppStore } from '../../stores/appStore'
import { translate } from '../../test-utils/i18nMock'
import { toast } from '../toast-service'
import { DictionarySyncProvider } from './DictionarySync'
import { DictionaryPage } from './index'

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: translate, i18n: { language: 'en' } }),
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('../toast-service', () => ({ toast: { error: vi.fn(), success: vi.fn() } }))

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.resetAllMocks()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  localStorage.clear()
  useAppStore.setState(useAppStore.getInitialState())
})

const cloud = { cloudScope: 'account-a' }
const synced = { state: 'on', scope: cloud.cloudScope }
const report = { accepted: 1, skippedDuplicates: 0, skippedInvalid: 0, errors: [] }
const button = (name: string | RegExp) => screen.getByRole('button', { name })
const calls = (name: string) => vi.mocked(invoke).mock.calls.filter(([cmd]) => cmd === name)
const word = (name: string) => ({ id: 1, word: name, pronunciation: 'reading' })
const rule = (name: string) => ({ id: 1, pattern: name, replacement: 'fixed', enabled: false })

type Args = { action?: string; cloudScope?: string; preset?: string }
function setup({
  integration = true,
  signedIn = true,
  respond,
}: {
  integration?: boolean
  signedIn?: boolean
  respond?: (cmd: string, args: Args) => unknown
} = {}) {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', String(integration))
  if (signedIn) localStorage.setItem('account-user', 'alice')
  useAppStore.setState({
    platformCapabilities: { ...useAppStore.getState().platformCapabilities!, accountDev: true },
  })
  vi.mocked(invoke).mockImplementation(async (cmd, payload) => {
    const args = (payload ?? {}) as Args
    const owner = args.cloudScope ?? 'device'
    const value = respond?.(cmd, args)
    if (value !== undefined) return value
    switch (cmd) {
      case 'dictionary_sync':
        return args.action === 'off' ? { state: 'off' } : synced
      case 'dictionary_presets':
        return [{ id: 'shared', name: owner + ' list', ready: false, enabled: true }]
      case 'edit_dictionary_preset':
        return 'shared'
      case 'get_dictionary':
        return [word(owner + (args.preset ? ' preset' : ' word'))]
      case 'get_correction_rules':
        return [rule(owner + ' rule')]
      case 'preview_dictionary_import':
      case 'commit_dictionary_import':
        return report
      case 'export_dictionary_json':
      case 'export_dictionary_csv':
        return 'data'
    }
  })
  render(
    <DictionarySyncProvider open>
      <DictionaryPage />
    </DictionarySyncProvider>,
  )
}

function expectLocalRequests() {
  for (const [, args] of vi.mocked(invoke).mock.calls)
    expect(JSON.parse(JSON.stringify(args ?? {}))).not.toHaveProperty('cloudScope')
}

function chooseFile() {
  const file = new File(['A'], 'terms.txt')
  Object.defineProperty(file, 'arrayBuffer', { value: async () => new Uint8Array([65]).buffer })
  fireEvent.change(screen.getByLabelText('Choose dictionary import file'), {
    target: { files: [file] },
  })
}

it.each([{ integration: false }, { signedIn: false }])(
  'keeps local editing independent with %o',
  async (options) => {
    setup(options)
    await screen.findByText('device word')
    fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'mine' } })
    fireEvent.click(button('Add'))
    await waitFor(() => expect(screen.getByPlaceholderText('Word')).toHaveValue(''))
    expect(invoke).toHaveBeenCalledWith('add_dictionary_entry', {
      preset: '',
      word: 'mine',
      pronunciation: null,
    })
    expect(screen.queryByText('Cloud')).toBeNull()
    expect(screen.queryByText('Copy to Cloud')).toBeNull()
    expect(calls('dictionary_sync')).toHaveLength(0)
    expectLocalRequests()
  },
)

it('keeps local writes local and copies only the chosen rows to Cloud Personal', async () => {
  setup()
  await screen.findByText('Synced just now')
  expect(button('Local')).toHaveAttribute('aria-pressed', 'true')
  vi.useFakeTimers()
  await act(async () => {
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'shared' } })
  })
  fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'draft' } })
  await act(async () => {
    fireEvent.click(button('Add'))
  })
  await act(async () => {
    fireEvent.click(screen.getByRole('switch', { name: 'Enabled' }))
  })
  await act(async () => {
    await vi.advanceTimersByTimeAsync(3000)
  })
  expect(calls('dictionary_sync')).toHaveLength(2)
  expect(calls('add_dictionary_entry')).toHaveLength(1)
  expect(invoke).toHaveBeenCalledWith('add_dictionary_entry', {
    preset: 'shared',
    word: 'draft',
    pronunciation: null,
  })
  expectLocalRequests()
  await act(async () => {
    fireEvent.click(button(/Copy to Cloud device preset/))
  })
  expect(invoke).toHaveBeenCalledWith('add_dictionary_entry', {
    ...cloud,
    preset: '',
    word: 'device preset',
    pronunciation: 'reading',
  })
  fireEvent.click(button('Corrections'))
  await act(async () => {
    fireEvent.click(button(/Copy to Cloud device rule/))
  })
  expect(invoke).toHaveBeenCalledWith('add_correction_rule', {
    ...cloud,
    preset: '',
    pattern: 'device rule',
    replacement: 'fixed',
    enabled: false,
  })
  expect(toast.success).toHaveBeenCalledTimes(2)
  expect(calls('remove_dictionary_entry')).toHaveLength(0)
  expect(calls('remove_correction_rule')).toHaveLength(0)
  await act(async () => {
    await vi.advanceTimersByTimeAsync(2000)
  })
  expect(calls('dictionary_sync')).toHaveLength(3)
})

it('isolates colliding row IDs, presets, drafts, searches, imports and edits between books', async () => {
  setup()
  await screen.findByText('Synced just now')
  await screen.findByText('device word')
  fireEvent.click(button('Edit entry device word'))
  fireEvent.change(screen.getByLabelText('Word'), { target: { value: 'local draft' } })
  fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'local addition' } })
  fireEvent.change(screen.getByPlaceholderText('Search dictionary...'), {
    target: { value: 'device' },
  })
  chooseFile()
  await screen.findByRole('dialog')
  fireEvent.click(button('Cloud'))
  await screen.findByText('account-a word')
  expect(button('Cloud')).toHaveAttribute('aria-pressed', 'true')
  expect(screen.queryByText('Copy to Cloud')).toBeNull()
  expect(screen.queryByRole('dialog')).toBeNull()
  expect(screen.queryByDisplayValue('local draft')).toBeNull()
  expect(screen.getByPlaceholderText('Word')).toHaveValue('')
  expect(screen.getByPlaceholderText('Search dictionary...')).toHaveValue('')
  expect(screen.getByRole('option', { name: 'account-a list' })).toBeVisible()
  expect(useAppStore.getState().dictionary).toEqual([word('device word')])
  expect(useAppStore.getState().correctionRules).toEqual([rule('device rule')])
  expect(invoke).toHaveBeenCalledWith('dictionary_presets', cloud)
  expect(invoke).toHaveBeenCalledWith('get_dictionary', { ...cloud, preset: '' })
  expect(invoke).toHaveBeenCalledWith('get_correction_rules', { ...cloud, preset: '' })
  fireEvent.change(screen.getByRole('combobox'), { target: { value: 'shared' } })
  await screen.findByText('account-a preset')
  fireEvent.click(screen.getByRole('switch', { name: 'Enabled' }))
  await waitFor(() => expect(screen.getByRole('combobox')).toBeEnabled())
  expect(invoke).toHaveBeenCalledWith('edit_dictionary_preset', {
    ...cloud,
    edit: { kind: 'enable', id: 'shared', enabled: false },
  })
  fireEvent.click(button('Edit entry account-a preset'))
  fireEvent.change(screen.getByLabelText('Word'), { target: { value: 'edited' } })
  await act(async () => {
    fireEvent.click(button('Save edit'))
  })
  expect(invoke).toHaveBeenCalledWith('update_dictionary_entry', {
    ...cloud,
    id: 1,
    word: 'edited',
    pronunciation: 'reading',
  })
  await act(async () => {
    fireEvent.click(button('Remove entry'))
  })
  expect(invoke).toHaveBeenCalledWith('remove_dictionary_entry', { ...cloud, id: 1 })
  fireEvent.click(button('Corrections'))
  await act(async () => {
    fireEvent.click(screen.getByRole('switch', { name: 'Enable correction' }))
  })
  expect(invoke).toHaveBeenCalledWith('set_correction_rule_enabled', {
    ...cloud,
    id: 1,
    enabled: true,
  })
  fireEvent.click(button('Edit correction account-a rule'))
  await act(async () => {
    fireEvent.click(button('Save edit'))
  })
  expect(invoke).toHaveBeenCalledWith('update_correction_rule', {
    ...cloud,
    id: 1,
    pattern: 'account-a rule',
    replacement: 'fixed',
    enabled: false,
  })
  await act(async () => {
    fireEvent.click(button('Remove correction'))
  })
  expect(invoke).toHaveBeenCalledWith('remove_correction_rule', { ...cloud, id: 1 })
  fireEvent.click(button('Local'))
  expect(await screen.findByText('device word')).toBeVisible()
  expect(screen.getByRole('combobox')).toHaveValue('')
})

it('uses the selected Cloud preset for additions, both steps of import and both export formats', async () => {
  setup()
  await screen.findByText('Synced just now')
  fireEvent.click(button('Cloud'))
  await screen.findByRole('option', { name: 'account-a list' })
  fireEvent.change(screen.getByRole('combobox'), { target: { value: 'shared' } })
  await screen.findByText('account-a preset')
  const target = { ...cloud, preset: 'shared' }
  fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'word' } })
  await act(async () => {
    fireEvent.click(button('Add'))
  })
  expect(invoke).toHaveBeenCalledWith('add_dictionary_entry', {
    ...target,
    word: 'word',
    pronunciation: null,
  })
  fireEvent.click(button('Corrections'))
  fireEvent.change(screen.getByPlaceholderText('Wrong phrase'), { target: { value: 'before' } })
  fireEvent.change(screen.getByPlaceholderText('Correct phrase'), { target: { value: 'after' } })
  await act(async () => {
    fireEvent.click(button('Add correction'))
  })
  expect(invoke).toHaveBeenCalledWith('add_correction_rule', {
    ...target,
    pattern: 'before',
    replacement: 'after',
  })
  chooseFile()
  await screen.findByRole('dialog')
  expect(screen.getByText('Import dictionary · Cloud')).toBeVisible()
  await act(async () => {
    fireEvent.click(button('Import'))
  })
  for (const cmd of ['preview_dictionary_import', 'commit_dictionary_import'])
    expect(invoke).toHaveBeenCalledWith(cmd, { ...target, bytes: [65], format: 'txt' })
  vi.stubGlobal('URL', { createObjectURL: () => 'blob:test', revokeObjectURL: vi.fn() })
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  for (const format of ['JSON', 'CSV']) {
    fireEvent.click(button('Export dictionary'))
    await act(async () => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'Export ' + format }))
    })
    expect(invoke).toHaveBeenCalledWith('export_dictionary_' + format.toLowerCase(), target)
  }
})

it('drops the selected book and ignores outstanding requests across accounts, even with a reused scope', async () => {
  let resolve!: (value: unknown) => void
  let refresh = false
  const pending = new Promise((done) => {
    resolve = done
  })
  setup({
    respond: (cmd, args) => {
      if (refresh && args.cloudScope && ['get_dictionary', 'dictionary_presets'].includes(cmd))
        return pending
    },
  })
  await screen.findByText('Synced just now')
  fireEvent.click(button('Cloud'))
  await screen.findByText('account-a word')
  fireEvent.click(button('Edit entry account-a word'))
  refresh = true
  await act(async () => {
    fireEvent.click(button('Refresh'))
  })
  localStorage.setItem('account-user', 'bob')
  await act(async () => {
    useAppStore.setState({ accountProfile: { username: 'bob' } })
  })
  expect(button('Local')).toHaveAttribute('aria-pressed', 'true')
  expect(screen.queryByTitle('Save edit')).toBeNull()
  await act(async () => resolve([{ ...word('old'), name: 'old list' }]))
  expect(screen.queryByText('old')).toBeNull()
  expect(screen.queryByText('old list')).toBeNull()
  expect(useAppStore.getState().dictionary).toEqual([word('device word')])
  refresh = false
  fireEvent.click(button('Cloud'))
  await screen.findByText('account-a word')
  fireEvent.click(screen.getByRole('switch', { name: 'Use cloud dictionary' }))
  await screen.findByText('device word')
  expect(screen.queryByText('Cloud')).toBeNull()
  fireEvent.click(screen.getByRole('switch', { name: 'Use cloud dictionary' }))
  expect(await screen.findByText('Local')).toHaveAttribute('aria-pressed', 'true')
})

it('keeps local edits available during refresh and drops a late sync from a signed-out account', async () => {
  let resolve!: (value: unknown) => void
  const pending = new Promise((done) => {
    resolve = done
  })
  setup({
    respond: (cmd, args) => {
      if (cmd === 'dictionary_sync' && args.action === 'sync') return pending
    },
  })
  await screen.findByText('device word')
  expect(button('Refresh')).toBeDisabled()
  fireEvent.change(screen.getByPlaceholderText('Word'), { target: { value: 'draft' } })
  await act(async () => {
    fireEvent.click(button('Add'))
  })
  expect(invoke).toHaveBeenCalledWith('add_dictionary_entry', {
    preset: '',
    word: 'draft',
    pronunciation: null,
  })
  expectLocalRequests()
  localStorage.removeItem('account-user')
  act(() => {
    useAppStore.setState({ accountProfile: null })
  })
  await act(async () => resolve(synced))
  expect(screen.queryByText('Cloud')).toBeNull()
  expect(screen.queryByText('Copy to Cloud')).toBeNull()
  expect(screen.getByText('device word')).toBeVisible()
})

it('ignores older word and preset queries when a manual refresh finishes first', async () => {
  let resolve!: (value: unknown) => void
  const pending = new Promise((done) => {
    resolve = done
  })
  let first = true
  setup({
    respond: (cmd, args) => {
      if (first && args.cloudScope && ['get_dictionary', 'dictionary_presets'].includes(cmd))
        return pending
    },
  })
  await screen.findByText('Synced just now')
  fireEvent.click(button('Cloud'))
  first = false
  fireEvent.click(button('Refresh'))
  await screen.findByText('account-a word')
  await act(async () => resolve([{ ...word('old'), name: 'old list' }]))
  expect(screen.getByRole('option', { name: 'account-a list' })).toBeVisible()
  expect(screen.getByText('account-a word')).toBeVisible()
  expect(screen.queryByText('old')).toBeNull()
})

it('leaves a local word in place and offers another copy attempt after a failure', async () => {
  setup({
    respond: (cmd) => {
      if (cmd === 'add_dictionary_entry') throw new Error('duplicate')
    },
  })
  await screen.findByText('Synced just now')
  const copy = button('Copy to Cloud device word')
  await act(async () => {
    fireEvent.click(copy)
  })
  expect(copy).toBeEnabled()
  expect(toast.error).toHaveBeenCalledWith('Couldn’t copy this entry to the cloud dictionary.')
  expect(screen.getByText('device word')).toBeVisible()
  expect(calls('remove_dictionary_entry')).toHaveLength(0)
})

it.each([true, false])('says what uses the dictionary (Cloud %s)', async (integration) => {
  setup({ integration, signedIn: false })
  const note = await screen.findByText(/Speech recognition: words and pronunciations with/)
  expect(note).toHaveTextContent(
    integration ? 'with Koelony Cloud / Qwen3-ASR,' : 'with Qwen3-ASR,',
  )
  expect(screen.getByText(/with every AI model/)).toBeVisible()
})

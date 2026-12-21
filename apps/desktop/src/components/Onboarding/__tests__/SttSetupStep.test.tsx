import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { openUrl } from '@tauri-apps/plugin-opener'
import { SttSetupStep } from '../SttSetupStep'
import * as tauri from '../../../lib/tauri'
import { BUILTIN_SPEECH_PRESETS, useAppStore, type SpeechPreset } from '../../../stores/appStore'
import { IDLE_SETUP_STATUS, useSpeechSetupStore } from '../../../stores/speechSetupStore'
import { hardwareCheck, installedBuiltin, serverPreset } from '../../../test-utils/speechHardware'

vi.mock('../../../lib/tauri')
vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn() }))

vi.mock('react-i18next', async () => {
  const { translate } = await import('../../../test-utils/i18nMock')
  return { useTranslation: () => ({ t: translate }) }
})

const GUIDE = 'https://github.com/koelony/koeltype/blob/main/docs/guides/speech/README.md'

function config() {
  return useAppStore.getState().config
}

function activePreset() {
  return config().speech_presets.find((preset) => preset.id === config().active_speech_preset_id)
}

function setPresets(speech_presets: SpeechPreset[], active = 'builtin-speech-this-mac') {
  const next = { ...config(), speech_presets, active_speech_preset_id: active }
  useAppStore.getState().setConfig(next)
  useAppStore.getState().setSavedConfig(next)
}

function setStatus(status: Partial<tauri.SpeechSetupStatus>) {
  act(() => {
    useSpeechSetupStore.getState().applyStatus({ ...IDLE_SETUP_STATUS, ...status })
  })
}

function card() {
  return screen.getByTestId('builtin-setup-card')
}

/** The buttons in the card: only one action at a time (plan `two-tab-speech`). */
function cardButtons() {
  return within(card())
    .getAllByRole('button')
    .filter((button) => button.getAttribute('role') !== 'radio')
    .map((button) => button.textContent)
}

async function renderStep(onSkip = vi.fn()) {
  render(<SttSetupStep onSkip={onSkip} />)
  await waitFor(() => expect(useSpeechSetupStore.getState().hardware).not.toBeNull())
  return onSkip
}

beforeEach(() => {
  useAppStore.setState(useAppStore.getInitialState())
  useSpeechSetupStore.setState({ status: IDLE_SETUP_STATUS, models: null, hardware: null })
  setPresets(BUILTIN_SPEECH_PRESETS.map((preset) => ({ ...preset })))
  vi.clearAllMocks()
  vi.mocked(tauri.readCredential).mockResolvedValue(null)
  vi.mocked(tauri.setCredential).mockResolvedValue(undefined)
  vi.mocked(tauri.updateConfig).mockResolvedValue(undefined)
  vi.mocked(tauri.getSpeechSetupStatus).mockResolvedValue(IDLE_SETUP_STATUS)
  vi.mocked(tauri.listSpeechModels).mockResolvedValue([])
  vi.mocked(tauri.getSpeechHardware).mockResolvedValue(hardwareCheck(['large-v3-turbo', 'small']))
  vi.mocked(tauri.startSpeechSetup).mockResolvedValue(undefined)
  vi.mocked(tauri.cancelSpeechSetup).mockResolvedValue(true)
  vi.mocked(openUrl).mockResolvedValue(undefined)
})

afterEach(() => cleanup())

describe('SttSetupStep', () => {
  it('switches between the Relay panel and local model setup', async () => {
    const onRelayTabChange = vi.fn(async (_relay: boolean) => {})
    render(
      <SttSetupStep
        onSkip={vi.fn()}
        relayPanel={<p>Using Studio device — model setup skipped</p>}
        onRelayTabChange={onRelayTabChange}
      />,
    )
    const relay = screen.getByRole('tab', { name: 'Your devices through Relay' })
    fireEvent.click(relay)
    await waitFor(() => expect(relay).toHaveAttribute('aria-selected', 'true'))
    expect(screen.getByRole('tabpanel', { name: 'Your devices through Relay' })).toHaveTextContent(
      'Using Studio device — model setup skipped',
    )
    expect(screen.queryByRole('radiogroup', { name: 'Model' })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('tab', { name: 'Built-in' }))
    expect(await screen.findByRole('radiogroup', { name: 'Model' })).toBeVisible()
    expect(onRelayTabChange.mock.calls).toEqual([[true], [false]])
    expect(tauri.startSpeechSetup).not.toHaveBeenCalled()
  })

  describe('Built-in card', () => {
    it('not set up: model cards, the hardware note and one button, Set up', async () => {
      await renderStep()

      expect(within(card()).getByText('Built-in')).toBeInTheDocument()
      expect(within(card()).getAllByText('Recommended').length).toBeGreaterThan(0)
      expect(within(card()).getByText('Transcribes on this computer.')).toBeInTheDocument()
      const models = within(card()).getByRole('radiogroup', { name: 'Model' })
      expect(within(models).getByRole('radio', { name: /Best accuracy/ })).toHaveAttribute(
        'aria-checked',
        'true',
      )
      expect(within(models).getByRole('radio', { name: /Faster/ })).toHaveAttribute(
        'aria-checked',
        'false',
      )
      expect(
        within(card()).getByText('This computer: Apple M1 Pro, 32 GB memory.'),
      ).toBeInTheDocument()
      expect(cardButtons()).toEqual(['Set up'])
      // No checkmark and no server fields on the step itself.
      expect(screen.queryByLabelText('Address')).not.toBeInTheDocument()

      fireEvent.click(within(models).getByRole('radio', { name: /Faster/ }))
      fireEvent.click(within(card()).getByRole('button', { name: 'Set up' }))
      expect(tauri.startSpeechSetup).toHaveBeenCalledWith('small')
    })

    it('picks and tags Qwen3-ASR for a Cantonese speaker (plan `language-model-suggestions`)', async () => {
      vi.mocked(tauri.getSpeechHardware).mockResolvedValue(
        hardwareCheck(['large-v3-turbo', 'small', 'qwen3-asr-1.7b']),
      )
      useAppStore.getState().setConfig({ ...config(), your_languages: ['en', 'zh-Hant-HK'] })
      await renderStep()

      const models = within(card()).getByRole('radiogroup', { name: 'Model' })
      const qwen = within(models).getByRole('radio', { name: /Qwen3-ASR/ })
      expect(qwen).toHaveAttribute('aria-checked', 'true')
      expect(within(qwen).getByText('Suggested for your languages')).toBeInTheDocument()
      expect(within(models).queryByText('Recommended')).not.toBeInTheDocument()
      expect(within(qwen).getByText('Qwen3-ASR-1.7B-HK-Cantonese · 1.8 GB')).toBeInTheDocument()

      fireEvent.click(within(card()).getByRole('button', { name: 'Set up' }))
      expect(tauri.startSpeechSetup).toHaveBeenCalledWith('qwen3-asr-1.7b')
    })

    it('keeps the standard pick and no tag without a suggested setup', async () => {
      vi.mocked(tauri.getSpeechHardware).mockResolvedValue(
        hardwareCheck(['large-v3-turbo', 'small', 'qwen3-asr-1.7b']),
      )
      useAppStore.getState().setConfig({ ...config(), your_languages: ['en', 'ja'] })
      await renderStep()

      const models = within(card()).getByRole('radiogroup', { name: 'Model' })
      expect(within(models).getByRole('radio', { name: /Best accuracy/ })).toHaveAttribute(
        'aria-checked',
        'true',
      )
      expect(within(models).queryByText('Suggested for your languages')).not.toBeInTheDocument()
    })

    it('offers the server tab and retains Skip for now', async () => {
      const onSkip = await renderStep()

      expect(screen.getByRole('tab', { name: /Your server or API key/ })).toBeInTheDocument()
      fireEvent.click(screen.getByRole('button', { name: 'Skip for now' }))
      expect(onSkip).toHaveBeenCalledTimes(1)
    })

    it('a Mac offered one model still shows it selected', async () => {
      vi.mocked(tauri.getSpeechHardware).mockResolvedValue(
        hardwareCheck(['small'], { memoryBytes: 4 * 1024 ** 3, leftOut: 'needs_memory' }),
      )
      await renderStep()

      const radios = within(within(card()).getByRole('radiogroup')).getAllByRole('radio')
      expect(radios).toHaveLength(1)
      expect(radios[0]).toHaveTextContent('Faster')
      expect(radios[0]).toHaveAttribute('aria-checked', 'true')
      expect(
        within(card()).getByText(
          'This computer: Apple M1 Pro, 4 GB memory. The larger model needs 8 GB of memory.',
        ),
      ).toBeInTheDocument()
      fireEvent.click(within(card()).getByRole('button', { name: 'Set up' }))
      expect(tauri.startSpeechSetup).toHaveBeenCalledWith('small')
    })

    it('with no room for any model, says how much space is needed and has no button', async () => {
      vi.mocked(tauri.getSpeechHardware).mockResolvedValue(
        hardwareCheck([], { freeBytes: 100_000_000, neededBytes: 209_094_035 }),
      )
      await renderStep()

      expect(
        within(card()).getByText('Not enough free space for a model: 0.2 GB needed, 0.1 GB free.'),
      ).toBeInTheDocument()
      // Plan `ai-polish-setup`: no model cards, no status and no Set up button, only the note.
      expect(within(card()).queryByRole('radiogroup')).not.toBeInTheDocument()
      expect(within(card()).queryAllByRole('button')).toEqual([])
    })

    it('downloading: a neutral badge, size, bar, speed and time left, and Cancel', async () => {
      await renderStep()
      setStatus({
        modelId: 'large-v3-turbo',
        phase: 'downloading',
        downloadedBytes: 241_000_000,
        totalBytes: 574_041_195,
        bytesPerSecond: 12_000_000,
      })

      expect(within(card()).getByText('Downloading 41%')).toHaveClass('badge', 'badge-neutral')
      expect(within(card()).getByText('Best accuracy · 241 of 574 MB')).toBeInTheDocument()
      expect(within(card()).getByRole('progressbar')).toHaveAttribute('aria-valuenow', '41')
      expect(within(card()).getByText('12 MB/s · about 28 s left')).toBeInTheDocument()
      expect(cardButtons()).toEqual(['Cancel'])
      fireEvent.click(within(card()).getByRole('button', { name: 'Cancel' }))
      expect(tauri.cancelSpeechSetup).toHaveBeenCalledTimes(1)

      setStatus({
        modelId: 'large-v3-turbo',
        phase: 'verifying',
        totalBytes: 1,
        downloadedBytes: 1,
      })
      expect(within(card()).getByText('Checking the file')).toBeInTheDocument()
      expect(within(card()).getByRole('button', { name: 'Cancel' })).toBeDisabled()
    })

    it('a cancelled download goes back to the model choice', async () => {
      await renderStep()
      setStatus({ modelId: 'small', phase: 'error', error: { code: 'cancelled' } })

      expect(cardButtons()).toEqual(['Set up'])
      expect(within(card()).getByRole('radiogroup', { name: 'Model' })).toBeInTheDocument()
    })

    it('failed: a red badge, "Nothing was installed", the reason and Try again', async () => {
      await renderStep()
      setStatus({
        modelId: 'large-v3-turbo',
        phase: 'error',
        error: { code: 'network', reason: 'connection reset' },
      })

      expect(within(card()).getByText('Download failed')).toHaveClass('badge', 'badge-error')
      expect(within(card()).getByText('Nothing was installed')).toBeInTheDocument()
      expect(
        within(card()).getByText(
          'Could not download the model: connection reset. Check your connection and try again.',
        ),
      ).toBeInTheDocument()
      expect(cardButtons()).toEqual(['Try again'])
      fireEvent.click(within(card()).getByRole('button', { name: 'Try again' }))
      expect(tauri.startSpeechSetup).toHaveBeenCalledWith('large-v3-turbo')
    })

    it('ready: a Ready badge with the model and test time, Change model, and Next can go', async () => {
      await renderStep()
      act(() => {
        useAppStore
          .getState()
          .applyPersistedConfigPatch({ speech_presets: [installedBuiltin('large-v3-turbo', 42)] })
      })
      setStatus({ modelId: 'large-v3-turbo', phase: 'ready', testMs: 1900 })

      expect(within(card()).getByText('Ready')).toHaveClass('badge')
      expect(within(card()).getByText('Best accuracy')).toBeInTheDocument()
      expect(
        within(card()).getByText(
          'Whisper large-v3-turbo · 574 MB · tested on this computer in 1.9 s',
        ),
      ).toBeInTheDocument()
      expect(cardButtons()).toEqual(['Change model'])
      expect(activePreset()?.verified_at).toBe(42)

      fireEvent.click(within(card()).getByRole('button', { name: 'Change model' }))
      expect(cardButtons()).toEqual(['Set up'])
      expect(within(card()).getByRole('radio', { name: /Best accuracy/ })).toHaveAttribute(
        'aria-checked',
        'true',
      )
    })

    it('picks up a download that is already running when the step opens', async () => {
      vi.mocked(tauri.getSpeechSetupStatus).mockResolvedValue({
        ...IDLE_SETUP_STATUS,
        modelId: 'large-v3-turbo',
        phase: 'downloading',
        downloadedBytes: 1_000_000,
        totalBytes: 574_041_195,
      })
      render(<SttSetupStep onSkip={vi.fn()} />)

      expect(await screen.findByRole('progressbar')).toBeInTheDocument()
    })
  })

  describe('Your server or API key tab', () => {
    const serverTab = () => screen.getByRole('tab', { name: /Your server or API key/ })
    const builtinTab = () => screen.getByRole('tab', { name: /Built-in/ })

    const openServer = () => {
      fireEvent.click(serverTab())
      return within(screen.getByRole('tabpanel'))
    }

    it('opens the inline form with keyboard navigation and keeps its draft between tabs', async () => {
      await renderStep()
      builtinTab().focus()
      fireEvent.keyDown(builtinTab(), { key: 'ArrowRight' })
      expect(serverTab()).toHaveFocus()
      expect(serverTab()).toHaveAttribute('aria-selected', 'true')
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
      const panel = screen.getByRole('tabpanel')
      expect(panel).toHaveAttribute('tabindex', '0')
      expect(panel.id).toBe(serverTab().getAttribute('aria-controls'))
      const address = within(panel).getByLabelText('Address')
      expect(address).toHaveAttribute('placeholder', 'https://api.openai.com/v1')
      expect(within(screen.getByRole('tabpanel')).getByLabelText('Model')).toHaveAttribute(
        'placeholder',
        'whisper-1',
      )
      fireEvent.change(address, { target: { value: 'http://192.0.2.10:8000/v1' } })
      expect(screen.getByLabelText('Name')).toHaveValue('192.0.2.10')

      fireEvent.keyDown(serverTab(), { key: 'Home' })
      expect(builtinTab()).toHaveFocus()
      expect(within(card()).getByRole('button', { name: 'Set up' })).toBeVisible()
      expect(panel).toHaveAttribute('hidden')
      expect(openServer().getByLabelText('Address')).toBe(address)
      expect(address).toHaveValue('http://192.0.2.10:8000/v1')
      fireEvent.click(screen.getByRole('button', { name: 'Learn more' }))
      expect(openUrl).toHaveBeenCalledWith(GUIDE)
    })

    it('adds and uses a tested preset with its key', async () => {
      vi.mocked(tauri.testSpeechPreset).mockResolvedValue(1400)
      await renderStep()
      const panel = openServer()

      expect(panel.getByRole('button', { name: 'Save and use' })).toBeDisabled()
      fireEvent.change(panel.getByLabelText('Address'), {
        target: { value: 'https://api.openai.com/v1' },
      })
      fireEvent.change(panel.getByLabelText('Model'), { target: { value: 'whisper-1' } })
      fireEvent.change(panel.getByLabelText('API key'), { target: { value: 'sk-test' } })
      fireEvent.click(panel.getByRole('button', { name: 'Test' }))
      expect(await panel.findByText('Works · 1.4 s')).toBeInTheDocument()
      fireEvent.click(panel.getByRole('button', { name: 'Save and use' }))

      await waitFor(() => expect(activePreset()?.model).toBe('whisper-1'))
      const active = activePreset()!
      expect(active).toMatchObject({
        name: 'api.openai.com',
        base_url: 'https://api.openai.com/v1',
        kind: 'openai_compatible',
        builtin: false,
        verified_at: expect.any(Number),
      })
      expect(tauri.setCredential).toHaveBeenCalledWith('stt', active.id, 'sk-test')
      expect(screen.getByTestId('speech-using-server')).toHaveTextContent('Using “api.openai.com”.')
    })

    it('repairs a saved address in place without replacing its stored key', async () => {
      const host = serverPreset('pc', 'Office speech', 'not a URL', 'whisper-1')
      setPresets([installedBuiltin(), host], host.id)
      vi.mocked(tauri.readCredential).mockResolvedValue('saved-key')
      vi.mocked(tauri.testSpeechPreset).mockRejectedValueOnce('Invalid address')
      vi.mocked(tauri.testSpeechPreset).mockResolvedValueOnce(600)

      await renderStep()
      expect(serverTab()).toHaveAttribute('aria-selected', 'true')
      const panel = within(screen.getByRole('tabpanel'))
      const address = panel.getByLabelText('Address')
      expect(address).toHaveValue('not a URL')
      await waitFor(() => expect(panel.getByLabelText('API key')).toHaveValue('saved-key'))
      fireEvent.click(panel.getByRole('button', { name: 'Test' }))
      expect(await panel.findByText('Invalid address')).toBeInTheDocument()

      fireEvent.change(address, { target: { value: 'http://192.0.2.10:8000/v1' } })
      fireEvent.click(panel.getByRole('button', { name: 'Test' }))
      expect(await panel.findByText('Works · 600 ms')).toBeInTheDocument()
      expect(tauri.testSpeechPreset).toHaveBeenLastCalledWith(
        expect.objectContaining({ id: host.id, base_url: 'http://192.0.2.10:8000/v1' }),
        '',
      )
      fireEvent.click(panel.getByRole('button', { name: 'Save and use' }))
      await waitFor(() => expect(activePreset()?.verified_at).toEqual(expect.any(Number)))
      expect(activePreset()).toMatchObject({ id: host.id, base_url: 'http://192.0.2.10:8000/v1' })
      expect(config().speech_presets).toHaveLength(2)
      expect(tauri.setCredential).not.toHaveBeenCalled()

      fireEvent.click(builtinTab())
      fireEvent.click(within(card()).getByRole('button', { name: 'Use' }))
      await waitFor(() => expect(activePreset()?.id).toBe('builtin-speech-this-mac'))
    })

    it('lets the user pick another preset or start and cancel an addition without switching the active preset', async () => {
      const pc = serverPreset('pc', 'PC', 'http://192.0.2.10:8000/v1')
      const groq = serverPreset('groq', 'Groq', 'https://api.groq.com/openai/v1')
      setPresets([installedBuiltin(), pc, groq], pc.id)
      await renderStep()
      const panel = within(screen.getByRole('tabpanel'))
      const picker = panel.getByRole('combobox', { name: 'Saved presets' })
      fireEvent.change(picker, { target: { value: groq.id } })
      expect(panel.getByLabelText('Address')).toHaveValue(groq.base_url)
      expect(activePreset()?.id).toBe(pc.id)

      fireEvent.change(picker, { target: { value: '__add__' } })
      expect(panel.getByLabelText('Address')).toHaveValue('')
      fireEvent.click(panel.getByRole('button', { name: '← Saved presets' }))
      expect(panel.getByLabelText('Address')).toHaveValue(groq.base_url)
      expect(tauri.updateConfig).not.toHaveBeenCalled()
    })
  })

  it('offers four models and passes the fourth choice to the same setup action', async () => {
    vi.mocked(tauri.getSpeechHardware).mockResolvedValue(
      hardwareCheck(['large-v3-turbo', 'small', 'qwen3-asr-1.7b', 'qwen3-asr-0.6b']),
    )
    useAppStore.getState().setConfig({ ...config(), your_languages: ['en', 'zh-Hant-HK'] })
    await renderStep()
    const models = within(card()).getByRole('radiogroup', { name: 'Model' })
    expect(within(models).getAllByRole('radio')).toHaveLength(4)
    expect(within(models).getByRole('radio', { name: /Best accuracy/ })).toBeVisible()
    expect(within(models).getByRole('radio', { name: /Faster/ })).toBeVisible()
    const family = within(models).getByRole('group', { name: 'Qwen3-ASR for Hong Kong Cantonese' })
    const largerModel = within(family).getByRole('radio', {
      name: /^1\.7B\s+1\.8 GB\s+Suggested/,
    })
    expect(within(largerModel).getByText('Suggested for your languages')).toBeVisible()
    fireEvent.click(within(family).getByRole('radio', { name: /^0\.6B/ }))
    fireEvent.click(within(card()).getByRole('button', { name: 'Set up' }))
    expect(tauri.startSpeechSetup).toHaveBeenCalledWith('qwen3-asr-0.6b')
  })
})

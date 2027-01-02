import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { translate } from '../../../test-utils/i18nMock'
import {
  defaultHoldShortcuts,
  SHORTCUT_TOUR_FIRST_STEP,
  useAppStore,
} from '../../../stores/appStore'
import { IDLE_SETUP_STATUS, useSpeechSetupStore } from '../../../stores/speechSetupStore'
import * as tauri from '../../../lib/tauri'
import en from '../../../i18n/locales/en.json'
import zh from '../../../i18n/locales/zh.json'
import { HomePage } from '../index'

vi.mock('../../../lib/tauri')
vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn().mockResolvedValue(undefined) }))

vi.mock('../../../lib/whatsNew', () => ({
  WHATS_NEW: [
    { version: '9.8.7', changeKeys: ['fixtureFirst', 'fixtureSecond'] },
    { version: '9.8.6', changeKeys: ['fixtureOlder'] },
  ],
}))

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: translate }),
}))

/** Marks the active speech and/or AI preset as tested. */
function setReady(speech: boolean, ai: boolean) {
  const config = useAppStore.getState().config
  useAppStore.setState({
    config: {
      ...config,
      speech_presets: config.speech_presets.map((preset, index) =>
        index === 0 ? { ...preset, verified_at: speech ? 1 : null } : preset,
      ),
      ai_presets: config.ai_presets.map((preset, index) =>
        index === 0 ? { ...preset, verified_at: ai ? 1 : null } : preset,
      ),
    },
  })
}

function setHotkeys(
  partial: Partial<ReturnType<typeof useAppStore.getState>['config']['hotkeys']>,
) {
  const config = useAppStore.getState().config
  useAppStore.setState({ config: { ...config, hotkeys: { ...config.hotkeys, ...partial } } })
}

function hardware(models: string[]): tauri.SpeechHardwareCheck {
  return {
    hardware: {
      chipKind: models.includes('large-v3-turbo') ? 'apple_silicon' : 'intel',
      chipName: 'Apple M1 Pro',
      memoryBytes: 32 * 1024 ** 3,
      freeBytes: 50_000_000_000,
    },
    offer: {
      models: models.map((id, index) => ({
        id,
        sizeBytes: id === 'small' ? 190_085_487 : 574_041_195,
        recommended: index === 0 && models.length > 1,
      })),
      leftOut: models.includes('large-v3-turbo') ? null : 'needs_apple_silicon',
      neededBytes: null,
    },
  }
}

beforeEach(() => {
  useAppStore.setState(useAppStore.getInitialState())
  useSpeechSetupStore.setState({ status: IDLE_SETUP_STATUS, models: null, hardware: null })
  vi.clearAllMocks()
  vi.mocked(tauri.getSpeechHardware).mockResolvedValue(hardware(['large-v3-turbo', 'small']))
  vi.mocked(tauri.getSpeechSetupStatus).mockResolvedValue(IDLE_SETUP_STATUS)
  vi.mocked(tauri.listSpeechModels).mockResolvedValue([])
  vi.mocked(tauri.startSpeechSetup).mockResolvedValue(undefined)
  vi.mocked(tauri.cancelSpeechSetup).mockResolvedValue(true)
  vi.mocked(tauri.getRunTimings).mockResolvedValue([])
})

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
  window.location.hash = ''
})

describe('HomePage', () => {
  describe('Finish setup card', () => {
    it('shows a row per service that is not ready, each opening its Settings tab', async () => {
      render(<HomePage />)

      const card = screen.getByRole('region', { name: 'Finish setup' })
      expect(within(card).getByTestId('finish-setup-speech')).toHaveTextContent('Not set up yet')
      expect(within(card).getByTestId('finish-setup-ai')).toHaveTextContent(
        'Dictate pastes the raw transcript',
      )

      // "Set up" opens Settings for each service; nothing downloads from Home.
      expect(within(card).queryByRole('button', { name: 'Other options' })).toBeNull()
      fireEvent.click(within(card).getByRole('button', { name: 'Set up: Speech recognition' }))
      expect(tauri.startSpeechSetup).not.toHaveBeenCalled()
      expect(window.location.hash).toBe('#/settings?pane=stt')
      fireEvent.click(within(card).getByRole('button', { name: 'Set up: AI polish service' }))
      expect(window.location.hash).toBe('#/settings?pane=llm')
    })

    it('shows the Quick setup progress under the speech row until it is done', async () => {
      vi.mocked(tauri.getSpeechSetupStatus).mockResolvedValue({
        ...IDLE_SETUP_STATUS,
        modelId: 'large-v3-turbo',
        phase: 'downloading',
        downloadedBytes: 287_000_000,
        totalBytes: 574_041_195,
        bytesPerSecond: 10_000_000,
      })
      render(<HomePage />)

      const bar = await screen.findByRole('progressbar', { name: 'Speech model download' })
      expect(bar).toHaveAttribute('aria-valuenow', '49')
      expect(screen.getByText('Downloading 49%')).toBeInTheDocument()
      expect(screen.getByText('Best accuracy · 287 of 574 MB')).toBeInTheDocument()
      expect(screen.getByText('10 MB/s · about 29 s left')).toBeInTheDocument()

      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      expect(tauri.cancelSpeechSetup).toHaveBeenCalled()
    })

    it('shows only the missing service and says when its last test failed', () => {
      setReady(true, false)
      useAppStore.setState({ aiHealth: { presetId: 'builtin-ai-this-mac', ok: false } })
      render(<HomePage />)

      expect(screen.queryByTestId('finish-setup-speech')).not.toBeInTheDocument()
      expect(screen.getByTestId('finish-setup-ai')).toHaveTextContent('The last test failed')
    })

    it('is hidden when both services are ready', () => {
      setReady(true, true)
      render(<HomePage />)
      expect(screen.queryByRole('region', { name: 'Finish setup' })).not.toBeInTheDocument()
    })
  })

  describe('shortcut tour link', () => {
    it('shows while both services work and the tour is not done, and starts the tour', () => {
      setReady(true, true)
      useAppStore.setState({ onboardingCompleted: true })
      render(<HomePage />)

      fireEvent.click(screen.getByRole('button', { name: 'Take the shortcut tour' }))
      expect(useAppStore.getState().onboardingTour).toBe(true)
      expect(useAppStore.getState().onboardingStep).toBe(SHORTCUT_TOUR_FIRST_STEP)
      expect(useAppStore.getState().onboardingCompleted).toBe(false)
    })

    it('is hidden while a service is missing or once the tour is done', () => {
      setReady(true, false)
      const { unmount } = render(<HomePage />)
      expect(screen.queryByText('Take the shortcut tour')).not.toBeInTheDocument()
      unmount()

      setReady(true, true)
      useAppStore.setState({
        config: { ...useAppStore.getState().config, shortcut_tour_completed: true },
      })
      render(<HomePage />)
      expect(screen.queryByText('Take the shortcut tour')).not.toBeInTheDocument()
    })
  })

  it('shows one shortcut row per feature with key caps from the live config', () => {
    setHotkeys({
      dictationBindings: [{ primary: 'End', modifiers: [] }],
      dictation: { primary: 'End', modifiers: [] },
      translateBindings: [{ primary: 'RightShift', modifiers: ['End'] }],
      translate: { primary: 'RightShift', modifiers: ['End'] },
      askBindings: [],
      ask: null,
      editSelection: null,
      switchScene: null,
      openApp: null,
    })
    const config = useAppStore.getState().config
    useAppStore.setState({
      config: { ...config, translation: { ...config.translation, active_target: 'ja' } },
    })

    render(<HomePage />)

    const dictate = screen.getByTestId('shortcut-row-dictate')
    expect(dictate).toHaveTextContent('Dictate')
    expect(Array.from(dictate.querySelectorAll('kbd')).map((kbd) => kbd.textContent)).toEqual([
      'End',
    ])

    const translateRow = screen.getByTestId('shortcut-row-translate')
    expect(translateRow).toHaveTextContent('Translate')
    const translateCaps = Array.from(translateRow.querySelectorAll('kbd'))
    expect(translateCaps.map((kbd) => kbd.getAttribute('title'))).toEqual(['End', 'Right Shift'])

    const ask = screen.getByTestId('shortcut-row-ask')
    expect(ask).toHaveTextContent('Ask anything')
    expect(ask).toHaveTextContent('Not set')
    expect(ask.querySelectorAll('kbd')).toHaveLength(0)

    expect(screen.queryByTestId('shortcut-row-editSelection')).not.toBeInTheDocument()
  })

  it('adds a row for an extra feature only when it has a shortcut', () => {
    setHotkeys({ editSelection: { primary: 'E', modifiers: ['Command', 'Shift'] } })

    render(<HomePage />)

    const row = screen.getByTestId('shortcut-row-editSelection')
    expect(row).toHaveTextContent('Edit selection')
    expect(row.querySelectorAll('kbd').length).toBe(3)
  })

  it('offers Hold to talk between Dictate and Translate, and opens its own page', () => {
    vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('MacIntel')
    render(<HomePage />)

    const rows = screen.getAllByTestId(/^shortcut-row-/).map((row) => row.dataset.testid)
    expect(rows.slice(0, 4)).toEqual([
      'shortcut-row-dictate',
      'shortcut-row-hold',
      'shortcut-row-translate',
      'shortcut-row-ask',
    ])
    const hold = screen.getByTestId('shortcut-row-hold')
    expect(hold).toHaveTextContent('Set up')
    expect(hold).toHaveTextContent('New')
    expect(hold.querySelectorAll('kbd')).toHaveLength(0)

    fireEvent.click(hold)
    expect(useAppStore.getState()).toMatchObject({ holdSetup: true, onboardingCompleted: false })
  })

  it('shows both Hold to talk keys and says which one polishes', () => {
    vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('MacIntel')
    const [plain, polished] = defaultHoldShortcuts()
    setHotkeys({
      holdShortcuts: [
        { ...plain, binding: { primary: 'Fn', modifiers: [] } },
        { ...polished, binding: { primary: 'RightOption', modifiers: [] } },
      ],
    })
    render(<HomePage />)

    const hold = screen.getByTestId('shortcut-row-hold')
    expect(hold.querySelectorAll('kbd')).toHaveLength(2)
    const marked = within(hold).getByTestId('hold-polished-key')
    expect(marked.querySelector('kbd')).toHaveAttribute('title', 'Right Option')
    expect(marked.querySelector('svg')).not.toBeNull()

    const tooltip = screen.getByRole('tooltip', { hidden: true })
    expect(hold).toHaveAttribute('aria-describedby', tooltip.id)
    expect(tooltip).toHaveTextContent('Without polish')
    expect(tooltip).toHaveTextContent('With polish')
    expect(hold).not.toHaveTextContent('New')
  })

  it('shows only the Hold to talk key that is set', () => {
    vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('MacIntel')
    const [plain, polished] = defaultHoldShortcuts()
    setHotkeys({
      holdShortcuts: [plain, { ...polished, binding: { primary: 'RightOption', modifiers: [] } }],
    })
    render(<HomePage />)

    expect(screen.getByTestId('shortcut-row-hold').querySelectorAll('kbd')).toHaveLength(1)
    expect(screen.getByTestId('hold-polished-key')).toBeInTheDocument()
    expect(screen.getByRole('tooltip', { hidden: true })).not.toHaveTextContent('Without polish')
  })

  it('has no Hold to talk tile where the shortcut is not supported', () => {
    vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('Linux x86_64')
    render(<HomePage />)
    expect(screen.queryByTestId('shortcut-row-hold')).toBeNull()
  })

  it('opens Settings → General from the shortcuts panel', () => {
    render(<HomePage />)

    fireEvent.click(screen.getByTestId('shortcut-row-dictate'))
    expect(window.location.hash).toBe('#/settings?pane=general')
  })

  it('lists the current configuration without repeating the shortcuts', () => {
    const config = useAppStore.getState().config
    useAppStore.setState({
      config: {
        ...config,
        input_device: 'USB Mic',
        polish_enabled: false,
        output_mode: 'clipboard',
        speech_presets: [{ ...config.speech_presets[0], name: 'Test speech' }],
        ai_presets: [{ ...config.ai_presets[0], model: 'test-ai' }],
      },
    })

    render(<HomePage />)

    const card = screen.getByRole('region', { name: 'Your setup' })
    expect(within(card).getByTestId('config-row-microphone')).toHaveTextContent('USB Mic')
    expect(within(card).getByTestId('config-row-speech')).toHaveTextContent('Test speech')
    expect(within(card).getByTestId('config-row-ai')).toHaveTextContent('test-ai')
    expect(within(card).getByTestId('config-row-polish')).toHaveTextContent('Disabled')
    expect(within(card).getByTestId('config-row-output')).toHaveTextContent('Paste from clipboard')
    expect(card.querySelectorAll('kbd')).toHaveLength(0)
  })

  it('shows the system default microphone when none is chosen', () => {
    render(<HomePage />)
    expect(screen.getByTestId('config-row-microphone')).toHaveTextContent('System default')
  })

  it.each([
    ['microphone', 'general'],
    ['speech', 'stt'],
    ['ai', 'llm'],
    ['polish', 'llm'],
    ['output', 'general'],
  ])('the %s row opens the %s settings section', (row, pane) => {
    render(<HomePage />)
    fireEvent.click(screen.getByTestId(`config-row-${row}`))
    expect(window.location.hash).toBe(`#/settings?pane=${pane}`)
  })

  it("shows What's New one release at a time, newest first", () => {
    render(<HomePage />)

    const section = screen.getByRole('region', { name: "What's New" })
    const page = () => within(section).getByRole('article')
    expect(within(section).getAllByRole('article')).toHaveLength(1)
    expect(page().getAttribute('aria-label')).toBe('v9.8.7')
    expect(
      within(page())
        .getAllByRole('listitem')
        .map((item) => item.textContent),
    ).toEqual(['whatsNew.fixtureFirst', 'whatsNew.fixtureSecond'])
    const newer = within(section).getByRole('button', { name: 'Newer release' })
    const older = within(section).getByRole('button', { name: 'Older release' })
    expect(newer).toBeDisabled()
    expect(section).toHaveTextContent('1 of 2')

    fireEvent.click(older)
    expect(page().getAttribute('aria-label')).toBe('v9.8.6')
    expect(within(page()).getByRole('listitem')).toHaveTextContent('whatsNew.fixtureOlder')
    expect(older).toBeDisabled()
    fireEvent.click(newer)
    expect(page().getAttribute('aria-label')).toBe('v9.8.7')
  })
})

describe("What's New data", () => {
  it('lists releases newest first, from 1.0.0, with text for every change in both languages', async () => {
    const { WHATS_NEW } =
      await vi.importActual<typeof import('../../../lib/whatsNew')>('../../../lib/whatsNew')
    expect(WHATS_NEW[0].version).toBe('1.5.2')
    expect(WHATS_NEW[WHATS_NEW.length - 1].version).toBe('1.0.0')
    const lookup = (messages: Record<string, unknown>, key: string) =>
      (messages.whatsNew as Record<string, string>)[key]
    for (const entry of WHATS_NEW) {
      for (const key of entry.changeKeys) {
        expect(lookup(en, key), `en ${key}`).toBeTruthy()
        expect(lookup(zh, key), `zh ${key}`).toBeTruthy()
      }
    }
  })
})

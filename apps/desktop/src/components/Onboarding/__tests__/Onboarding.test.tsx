import React from 'react'
import { invoke } from '@tauri-apps/api/core'
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { Onboarding, TOTAL_STEPS, HOLD_STEP } from '../index'
import * as tauri from '../../../lib/tauri'
import { SHORTCUT_TOUR_FIRST_STEP, useAppStore } from '../../../stores/appStore'

vi.mock('../../../lib/tauri')
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))

vi.mock('framer-motion', () => ({
  useReducedMotion: () => false,
  AnimatePresence: ({ children }: { children: React.ReactNode }) => <>{children}</>,
  motion: {
    div: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
  },
}))

vi.mock('react-i18next', async () => {
  const { translate } = await import('../../../test-utils/i18nMock')
  return { useTranslation: () => ({ t: translate }) }
})

vi.mock('../OnboardingLayout', () => ({
  OnboardingLayout: ({
    children,
    onBack,
    onNext,
    totalSteps,
    canNext,
    canBack,
    nextLabel,
    title,
    subtitle,
    onClose,
    onSkip,
    cloudStep,
  }: {
    children: React.ReactNode
    onBack: () => void
    onNext: () => void
    totalSteps: number
    canNext: boolean
    canBack: boolean
    nextLabel: string
    title: string
    subtitle?: string
    onClose?: () => void
    onSkip?: () => void
    cloudStep?: boolean
  }) => (
    <div data-testid="layout" data-total-steps={totalSteps} data-can-next={String(canNext)}>
      <h1>{title}</h1>
      {subtitle && <p data-testid="subtitle">{subtitle}</p>}
      {onClose && (
        <button type="button" onClick={onClose}>
          Close tour
        </button>
      )}
      <button type="button" onClick={onBack} disabled={!canBack}>
        Back
      </button>
      {onSkip && (
        <button type="button" onClick={onSkip}>
          Skip
        </button>
      )}
      {!cloudStep && (
        <button type="button" onClick={onNext} disabled={!canNext}>
          {nextLabel}
        </button>
      )}
      {children}
    </div>
  ),
}))

vi.mock('../WelcomeStep', () => ({
  WelcomeStep: ({ onSkip }: { onSkip: () => void }) => (
    <div>
      Welcome step
      <button type="button" onClick={onSkip}>
        Skip for now
      </button>
    </div>
  ),
}))
vi.mock('../MicrophoneStep', () => ({ MicrophoneStep: () => <div>Microphone step</div> }))
vi.mock('../LanguagesStep', () => ({ LanguagesStep: () => <div>Languages step</div> }))
vi.mock('../SttSetupStep', () => ({
  SttSetupStep: ({ onSkip, relayPanel }: { onSkip: () => void; relayPanel?: React.ReactNode }) => (
    <div>
      Speech step
      {relayPanel}
      <button type="button" onClick={onSkip}>
        Skip speech
      </button>
    </div>
  ),
}))
vi.mock('../LlmSetupStep', () => ({
  LlmSetupStep: ({ onSkip }: { onSkip: () => void }) => (
    <div>
      AI step
      <button type="button" onClick={onSkip}>
        Skip AI
      </button>
    </div>
  ),
}))
vi.mock('../WebSearchStep', () => ({
  WebSearchStep: ({ onSkip }: { onSkip: () => void }) => (
    <div>
      Web search step
      <button type="button" onClick={onSkip}>
        Skip web search
      </button>
    </div>
  ),
}))
vi.mock('../HoldPage', () => ({ HoldPage: () => <div>Hold practice</div> }))
vi.mock('../ShortcutSetupPage', () => ({
  ShortcutSetupPage: ({ role }: { role: string }) => <div>Setup page {role}</div>,
}))
vi.mock('../ExercisePage', () => ({
  ExercisePage: ({ exercise, onPassed }: { exercise: { id: string }; onPassed: () => void }) => (
    <div>
      Exercise page {exercise.id}
      <button type="button" onClick={onPassed}>
        Pass {exercise.id}
      </button>
    </div>
  ),
}))

const CLOUD = 3
const SPEECH = 4
const AI = 5
const WEB = 6

/** Step index of each shortcut page (plan `tutorial-one-page`). */
const PAGE = {
  dictateSetup: SHORTCUT_TOUR_FIRST_STEP,
  correction: SHORTCUT_TOUR_FIRST_STEP + 1,
  fillers: SHORTCUT_TOUR_FIRST_STEP + 2,
  translateSetup: SHORTCUT_TOUR_FIRST_STEP + 3,
  speakTranslate: SHORTCUT_TOUR_FIRST_STEP + 4,
  selectionTranslate: SHORTCUT_TOUR_FIRST_STEP + 5,
  askSetup: SHORTCUT_TOUR_FIRST_STEP + 6,
  question: SHORTCUT_TOUR_FIRST_STEP + 7,
  edit: SHORTCUT_TOUR_FIRST_STEP + 8,
}

function layout() {
  return screen.getByTestId('layout')
}

/** Marks the active speech and/or AI preset as passed a Test. */
function setReady(speech: boolean, ai: boolean) {
  const config = useAppStore.getState().config
  useAppStore.getState().setConfig({
    ...config,
    speech_presets: config.speech_presets.map((preset, index) =>
      index === 0 ? { ...preset, verified_at: speech ? 1 : null } : preset,
    ),
    ai_presets: config.ai_presets.map((preset, index) =>
      index === 0 ? { ...preset, verified_at: ai ? 1 : null } : preset,
    ),
  })
}

function goToStep(step: number) {
  act(() => useAppStore.getState().setOnboardingStep(step))
}

beforeEach(() => {
  useAppStore.setState(useAppStore.getInitialState())
  vi.clearAllMocks()
  vi.mocked(invoke).mockReset()
  vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('MacIntel')
  vi.mocked(tauri.getMicrophonePermission).mockResolvedValue('not_determined')
  vi.mocked(tauri.getAutomationPermission).mockResolvedValue('granted')
  vi.mocked(tauri.checkAccessibilityPermission).mockResolvedValue(true)
  vi.mocked(tauri.getConfig).mockResolvedValue(useAppStore.getState().config)
  vi.mocked(tauri.updateConfig).mockResolvedValue(undefined)
  vi.mocked(tauri.saveOnboardingCompleted).mockResolvedValue(undefined)
  vi.mocked(tauri.setShortcutTourState).mockResolvedValue(undefined)
  window.location.hash = '#/settings'
})

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  localStorage.clear()
})

describe('Onboarding flow', () => {
  it('has the six setup steps (web search optional), then a setup page and two exercise pages per shortcut', () => {
    expect(TOTAL_STEPS).toBe(17)
    render(<Onboarding />)
    expect(layout()).toHaveAttribute('data-total-steps', '16')

    const expected = [
      ['Welcome to Munia', 'Welcome step'],
      ['Voice input', 'Microphone step'],
      ['Your languages', 'Languages step'],
      ['Speech recognition', 'Speech step'],
      ['AI polish', 'AI step'],
      ['Web search', 'Web search step'],
      ['Dictate', 'Setup page dictation'],
      ['Change your mind', 'Exercise page correction'],
      ['Fillers disappear', 'Exercise page fillers'],
      ['Translate', 'Setup page translate'],
      ['Speak and translate', 'Exercise page speakTranslate'],
      ['Translate a selection', 'Exercise page selectionTranslate'],
      ['Ask Anything', 'Setup page ask'],
      ['Ask a question', 'Exercise page question'],
      ['Edit by voice', 'Exercise page edit'],
    ]
    expected.forEach(([title, content], index) => {
      const step = index < CLOUD ? index : index + 1
      goToStep(step)
      expect(screen.getByRole('heading', { name: title })).toBeInTheDocument()
      expect(screen.getByText(content)).toBeInTheDocument()
    })
  })

  it('subtitles each exercise with its shortcut and number', () => {
    useAppStore.setState({ onboardingStep: PAGE.fillers })
    render(<Onboarding />)
    expect(screen.getByTestId('subtitle')).toHaveTextContent('Dictate · exercise 2 of 2')
    goToStep(PAGE.dictateSetup)
    expect(screen.getByTestId('subtitle')).toHaveTextContent(
      'Speak, and get clean text in any app.',
    )
  })

  it('loads the saved config when it opens', async () => {
    const saved = { ...useAppStore.getState().config, input_device: 'USB Mic' }
    vi.mocked(tauri.getConfig).mockResolvedValue(saved)
    render(<Onboarding />)

    await waitFor(() => expect(useAppStore.getState().config.input_device).toBe('USB Mic'))
  })

  it.each([
    ['Win32', 'not_determined', true],
    ['Win32', 'granted', true],
    ['Win32', 'denied', false],
    ['MacIntel', 'not_determined', false],
    ['MacIntel', 'granted', true],
    ['MacIntel', 'denied', false],
  ] as const)('gates Next on %s with microphone %s', async (platform, status, enabled) => {
    vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue(platform)
    vi.mocked(tauri.getMicrophonePermission).mockResolvedValue(status)
    await act(async () => {
      render(<Onboarding />)
    })
    const next = screen.getByRole('button', { name: 'Next' })
    expect(next).toHaveProperty('disabled', !enabled)
    fireEvent.click(next)
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(enabled ? 1 : 0))
  })

  it('"Skip for now" moves on without the permissions', async () => {
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Skip for now' }))

    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(1))
  })

  it('never blocks the microphone step', () => {
    useAppStore.setState({ onboardingStep: 1 })
    render(<Onboarding />)
    expect(layout()).toHaveAttribute('data-can-next', 'true')
  })

  it('never blocks the languages step (plan `language-model-suggestions`)', () => {
    useAppStore.setState({ onboardingStep: 2 })
    render(<Onboarding />)
    expect(screen.getByText('Languages step')).toBeInTheDocument()
    expect(layout()).toHaveAttribute('data-can-next', 'true')
  })

  it('unlocks Next on the service steps once the active preset passed a test', () => {
    useAppStore.setState({ onboardingStep: SPEECH })
    render(<Onboarding />)
    expect(layout()).toHaveAttribute('data-can-next', 'false')
    act(() => setReady(true, false))
    expect(layout()).toHaveAttribute('data-can-next', 'true')

    goToStep(AI)
    expect(layout()).toHaveAttribute('data-can-next', 'false')
    act(() => setReady(true, true))
    expect(layout()).toHaveAttribute('data-can-next', 'true')
  })

  it('"Skip for now" on the speech step moves on to the AI step', async () => {
    useAppStore.setState({ onboardingStep: SPEECH })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Skip speech' }))

    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(AI))
    expect(useAppStore.getState().onboardingCompleted).toBe(false)
  })

  it('skipping the AI step opens the optional web search step (plan `ask-web-search`)', async () => {
    useAppStore.setState({ onboardingStep: AI })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Skip AI' }))

    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(WEB))
    expect(screen.getByText('Web search step')).toBeInTheDocument()
    expect(layout()).toHaveAttribute('data-can-next', 'true')
    expect(useAppStore.getState().onboardingCompleted).toBe(false)
  })

  it('skipping the web search step finishes onboarding and opens Home when AI is not set', async () => {
    useAppStore.setState({ onboardingStep: WEB })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Skip web search' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(tauri.saveOnboardingCompleted).toHaveBeenCalled()
    expect(tauri.updateConfig).toHaveBeenCalled()
    expect(tauri.setShortcutTourState).not.toHaveBeenCalled()
    expect(useAppStore.getState().config.shortcut_tour_completed).toBe(false)
    expect(window.location.hash).toBe('#/')
  })

  it('after the web search step, finishes when speech is not ready even though AI is', async () => {
    act(() => setReady(false, true))
    useAppStore.setState({ onboardingStep: AI })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Next' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(WEB))
    fireEvent.click(screen.getByRole('button', { name: 'Next' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(useAppStore.getState().onboardingStep).toBe(WEB)
  })

  it('after the web search step, continues to the shortcut steps when both are ready', async () => {
    act(() => setReady(true, true))
    useAppStore.setState({ onboardingStep: WEB })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Next' }))

    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(PAGE.dictateSetup))
    expect(useAppStore.getState().onboardingCompleted).toBe(false)
  })

  it('offers "Try it" on a setup page once the shortcut is set', async () => {
    useAppStore.setState({ onboardingStep: PAGE.dictateSetup })
    render(<Onboarding />)
    expect(layout()).toHaveAttribute('data-can-next', 'true')
    expect(screen.queryByRole('button', { name: 'Skip' })).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Try it' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(PAGE.correction))
  })

  it('keeps "Try it" off on the Translate setup page until a language is added', () => {
    useAppStore.getState().updateConfig({ translation: { targets: [], active_target: '' } })
    useAppStore.setState({ onboardingStep: PAGE.translateSetup })
    render(<Onboarding />)
    expect(screen.getByRole('button', { name: 'Try it' })).toBeDisabled()

    act(() =>
      useAppStore
        .getState()
        .updateConfig({ translation: { targets: ['ja'], active_target: 'ja' } }),
    )
    expect(screen.getByRole('button', { name: 'Try it' })).toBeEnabled()
  })

  it('unlocks Next on an exercise once it passed, hides Skip, and keeps it after Back', async () => {
    useAppStore.setState({ onboardingStep: PAGE.correction })
    render(<Onboarding />)
    expect(layout()).toHaveAttribute('data-can-next', 'false')
    expect(screen.getByRole('button', { name: 'Skip' })).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Pass correction' }))
    expect(layout()).toHaveAttribute('data-can-next', 'true')
    expect(screen.queryByRole('button', { name: 'Skip' })).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Next' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(PAGE.fillers))
    expect(layout()).toHaveAttribute('data-can-next', 'false')

    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(PAGE.correction))
    expect(layout()).toHaveAttribute('data-can-next', 'true')
    expect(tauri.updateConfig).toHaveBeenCalled()
  })

  it('Skip moves on to the next page without passing the exercise', async () => {
    useAppStore.setState({ onboardingStep: PAGE.fillers })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Skip' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(HOLD_STEP))
    expect(tauri.setShortcutGate).toHaveBeenLastCalledWith(['hold'])
    expect(screen.getByText('Hold practice')).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Next' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(PAGE.translateSetup))
    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(HOLD_STEP))

    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(PAGE.fillers))
    expect(layout()).toHaveAttribute('data-can-next', 'false')
  })

  it('finishes on the last exercise and marks onboarding completed', async () => {
    useAppStore.setState({ onboardingStep: PAGE.edit })
    render(<Onboarding />)

    const finish = screen.getByRole('button', { name: 'Finish' })
    expect(finish).toBeDisabled()

    fireEvent.click(screen.getByRole('button', { name: 'Pass edit' }))
    fireEvent.click(screen.getByRole('button', { name: 'Finish' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(tauri.saveOnboardingCompleted).toHaveBeenCalled()
    expect(tauri.setShortcutTourState).toHaveBeenCalledWith({ completed: true })
    expect(useAppStore.getState().config.shortcut_tour_completed).toBe(true)
  })

  it('skipping the last exercise also finishes the tour', async () => {
    useAppStore.setState({ onboardingStep: PAGE.edit })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Skip' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(tauri.setShortcutTourState).toHaveBeenCalledWith({ completed: true })
  })

  it('the shortcut tour starts at Dictate, cannot go back, and closes to Home', async () => {
    useAppStore.getState().startShortcutTour()
    render(<Onboarding />)

    expect(screen.getByText('Setup page dictation')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Back' })).toBeDisabled()

    fireEvent.click(screen.getByRole('button', { name: 'Close tour' }))

    expect(useAppStore.getState().onboardingCompleted).toBe(true)
    expect(useAppStore.getState().onboardingTour).toBe(false)
  })

  it('opens Hold to talk on its own from Home, and Done saves without replaying the tour', async () => {
    useAppStore.setState({ onboardingStep: 3 })
    useAppStore.getState().startHoldSetup()
    render(<Onboarding />)

    expect(screen.getByText('Hold practice')).toBeVisible()
    expect(layout()).toHaveAttribute('data-total-steps', '1')
    expect(screen.getByRole('button', { name: 'Back' })).toBeDisabled()
    await waitFor(() => expect(tauri.setShortcutGate).toHaveBeenLastCalledWith(['hold']))

    fireEvent.click(screen.getByRole('button', { name: 'Done' }))
    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(useAppStore.getState()).toMatchObject({ holdSetup: false, onboardingTour: false })
    expect(tauri.setShortcutTourState).toHaveBeenCalledTimes(0)
    expect(window.location.hash).toBe('#/')
  })

  it('shows the error and stays when saving on Finish fails', async () => {
    vi.mocked(tauri.updateConfig).mockRejectedValue('disk full')
    useAppStore.setState({ onboardingStep: PAGE.edit })
    render(<Onboarding />)

    fireEvent.click(screen.getByRole('button', { name: 'Pass edit' }))
    fireEvent.click(screen.getByRole('button', { name: 'Finish' }))

    expect(await screen.findByText('Could not save: disk full')).toBeInTheDocument()
    expect(useAppStore.getState().onboardingCompleted).toBe(false)
  })
})

describe('Onboarding shortcut gate (plan onboarding-shortcut-gate)', () => {
  const lastGate = () => vi.mocked(tauri.setShortcutGate).mock.lastCall?.[0]

  beforeEach(() => {
    vi.mocked(tauri.setShortcutGate).mockResolvedValue(undefined)
  })

  it('allows no shortcut on the welcome, microphone, languages, speech and AI steps', async () => {
    render(<Onboarding />)
    await waitFor(() => expect(tauri.setShortcutGate).toHaveBeenCalledWith([]))
    for (const step of [1, 2, SPEECH, AI]) {
      goToStep(step)
      expect(lastGate()).toEqual([])
    }
    expect(tauri.setShortcutGate).not.toHaveBeenCalledWith('all')
  })

  it('allows only the shortcut each exercise page teaches; setup pages allow none', async () => {
    useAppStore.setState({ onboardingStep: PAGE.correction })
    render(<Onboarding />)
    await waitFor(() => expect(lastGate()).toEqual(['dictation']))

    goToStep(PAGE.fillers)
    expect(lastGate()).toEqual(['dictation'])

    // Plan `tutorial-one-page`: a shortcut's setup page records keys; nothing runs there.
    goToStep(PAGE.translateSetup)
    expect(lastGate()).toEqual([])

    goToStep(PAGE.speakTranslate)
    expect(lastGate()).toEqual(['translate', 'switchLanguage'])

    goToStep(PAGE.askSetup)
    expect(lastGate()).toEqual([])

    goToStep(PAGE.edit)
    expect(lastGate()).toEqual(['ask'])

    // Back to a setup step closes the gate again.
    goToStep(SPEECH)
    expect(lastGate()).toEqual([])
  })

  it('opens every shortcut when onboarding finishes on the last exercise', async () => {
    useAppStore.setState({ onboardingStep: PAGE.edit })
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Pass edit' }))
    fireEvent.click(screen.getByRole('button', { name: 'Finish' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(lastGate()).toBe('all')
    // The finished flag is saved before the gate opens, so a restart starts open too.
    const saved = vi.mocked(tauri.saveOnboardingCompleted).mock.invocationCallOrder[0]
    const order = vi.mocked(tauri.setShortcutGate).mock.invocationCallOrder
    const opened = order[order.length - 1]
    expect(saved).toBeLessThan(opened)
  })

  it('opens every shortcut when the AI step is skipped and onboarding ends early', async () => {
    useAppStore.setState({ onboardingStep: WEB })
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Skip web search' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(lastGate()).toBe('all')
  })

  it('keeps the gate closed when saving on Finish fails', async () => {
    vi.mocked(tauri.updateConfig).mockRejectedValue('disk full')
    useAppStore.setState({ onboardingStep: PAGE.edit })
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Pass edit' }))
    fireEvent.click(screen.getByRole('button', { name: 'Finish' }))

    expect(await screen.findByText('Could not save: disk full')).toBeInTheDocument()
    expect(tauri.setShortcutGate).not.toHaveBeenCalledWith('all')
  })

  it('closes the gate again when the tour is re-run, and opens it when the tour closes', async () => {
    // After a finished onboarding everything was allowed; the tour re-enters onboarding.
    useAppStore.getState().startShortcutTour()
    render(<Onboarding />)
    // The tour opens on the Dictate setup page (nothing allowed), then its first exercise.
    await waitFor(() => expect(lastGate()).toEqual([]))
    goToStep(PAGE.correction)
    expect(lastGate()).toEqual(['dictation'])
    expect(tauri.setShortcutGate).not.toHaveBeenCalledWith('all')

    fireEvent.click(screen.getByRole('button', { name: 'Close tour' }))
    expect(lastGate()).toBe('all')
  })

  it('still finishes when the gate call fails', async () => {
    vi.mocked(tauri.setShortcutGate).mockRejectedValue('no backend')
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    useAppStore.setState({ onboardingStep: WEB })
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Skip web search' }))

    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    consoleError.mockRestore()
  })
})

// Plan `languages-in-general`: Dictate and Ask pick from saved languages only.
describe('Onboarding → Your languages', () => {
  const originalLanguages = Object.getOwnPropertyDescriptor(window.navigator, 'languages')

  beforeEach(() => {
    Object.defineProperty(window.navigator, 'languages', {
      value: ['en-US', 'zh-HK'],
      configurable: true,
    })
    vi.mocked(tauri.setYourLanguages).mockImplementation(async (languages) => ({
      your_languages: languages,
      languages: {},
    }))
  })

  afterEach(() => {
    if (originalLanguages) Object.defineProperty(window.navigator, 'languages', originalLanguages)
  })

  it('Next saves the Mac languages the step showed', async () => {
    useAppStore.setState({ onboardingStep: 2 })
    render(<Onboarding />)
    await waitFor(() => expect(tauri.getConfig).toHaveBeenCalled())

    fireEvent.click(screen.getByRole('button', { name: 'Next' }))

    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(SPEECH))
    expect(tauri.setYourLanguages).toHaveBeenCalledWith(['en', 'zh-Hant-HK'])
    expect(useAppStore.getState().config.your_languages).toEqual(['en', 'zh-Hant-HK'])
  })

  it('Next keeps the languages the user chose', async () => {
    const chosen = { ...useAppStore.getState().config, your_languages: ['ja'] }
    vi.mocked(tauri.getConfig).mockResolvedValue(chosen)
    useAppStore.setState({ onboardingStep: 2, config: chosen })
    render(<Onboarding />)
    await waitFor(() => expect(tauri.getConfig).toHaveBeenCalled())

    fireEvent.click(screen.getByRole('button', { name: 'Next' }))

    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(SPEECH))
    expect(tauri.setYourLanguages).not.toHaveBeenCalled()
    expect(useAppStore.getState().config.your_languages).toEqual(['ja'])
  })
})

describe('Optional Koelony Cloud step', () => {
  beforeEach(() => {
    vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
    useAppStore.setState({
      onboardingStep: CLOUD,
      platformCapabilities: {
        os: 'macos',
        sessionType: 'unknown',
        globalHotkeyReliable: true,
        keyboardOutputReliable: true,
        clipboardAutoPasteReliable: true,
        accountDev: true,
        relayDev: true,
        defaultDeviceName: 'Example workstation',
      },
    })
  })

  it('resumes a saved Cloud step at local Speech setup in an OFF build', () => {
    vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'false')
    localStorage.setItem('account-user', 'fixture-user')
    render(<Onboarding />)
    expect(screen.getByRole('heading', { name: 'Speech recognition' })).toBeVisible()
    expect(screen.queryByRole('heading', { name: 'Koelony Cloud' })).toBeNull()
    expect(invoke).not.toHaveBeenCalledWith('cloud_account', expect.anything())
  })

  it('lets an unsigned user skip to Speech and return', async () => {
    render(<Onboarding />)
    expect(screen.getByRole('heading', { name: 'Koelony Cloud' })).toBeVisible()
    expect(layout()).toHaveAttribute('data-total-steps', '17')
    fireEvent.click(screen.getByRole('button', { name: 'Skip for now' }))
    expect(await screen.findByRole('heading', { name: 'Speech recognition' })).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    expect(await screen.findByRole('button', { name: 'Sign in with Google' })).toBeVisible()
    expect(invoke).not.toHaveBeenCalledWith('cloud_account', expect.anything())
  })

  it('does not change speech if sign-in completes after skipping the step', async () => {
    let resolve!: (value: { username: string }) => void
    const pending = new Promise<{ username: string }>((done) => {
      resolve = done
    })
    vi.mocked(invoke).mockImplementation(async (_command, args) =>
      (args as { action?: string })?.action === 'google' ? pending : { devices: [] },
    )
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Sign in with Google' }))
    fireEvent.click(screen.getByRole('button', { name: 'Skip for now' }))
    await screen.findByText('Speech step')
    await act(async () => resolve({ username: 'late' }))
    expect(invoke).not.toHaveBeenCalledWith('select_cloud_host', expect.anything())
    expect(screen.getByText('Speech step')).toBeVisible()
  })

  it('allows manual setup after Cloud fails and preserves the edited device name', async () => {
    vi.mocked(invoke).mockImplementation(async (_command, args) => {
      const action = (args as { action?: string } | undefined)?.action
      if (_command === 'select_cloud_host') throw { code: 'unavailable' }
      if (action === 'google' || action === 'session') {
        return { username: 'fixture', displayName: 'Example account' }
      }
      return { devices: [] }
    })
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Sign in with Google' }))
    await screen.findByText(/No other hosts yet/)
    const name = screen.getByRole('textbox', { name: 'This device’s name' })
    expect(name).toHaveValue('Example workstation')
    fireEvent.change(name, { target: { value: 'Editing station' } })
    fireEvent.click(screen.getByRole('button', { name: 'Continue model setup' }))
    await screen.findByText('Speech step')
    expect(localStorage.getItem('account-device-name')).toBe('Editing station')
    expect(screen.queryByText(/No other hosts yet/)).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    expect(await screen.findByRole('textbox', { name: 'This device’s name' })).toHaveValue(
      'Editing station',
    )
  })

  it('registers the edited name, verifies the selected host and skips to AI', async () => {
    localStorage.setItem('account-user', 'fixture')
    const seen = Math.floor(Date.now() / 1000)
    vi.mocked(invoke).mockImplementation(async (command, args) => {
      if ((args as { action?: string } | undefined)?.action === 'list') {
        return {
          devices: [
            {
              name: 'Ready station',
              endpoint: 'ready-host',
              role: 'host',
              seen,
              speechReady: true,
            },
            { name: 'Idle station', endpoint: 'idle-host', role: 'host', seen, speechReady: false },
            {
              name: 'Offline station',
              endpoint: 'offline-host',
              role: 'host',
              seen: seen - 120,
              speechReady: true,
            },
          ],
        }
      }
      if ((args as { action?: string })?.action === 'register') return { endpoint: 'this-client' }
      if (command === 'relay_client_request_pairing') return { approvedHostId: 'ready-host' }
      if (command === 'relay_client_test_connection') {
        return { connected: true, hostEndpointId: 'ready-host' }
      }
      if (command === 'relay_client_use_for_speech') return { speechVerified: true }
      return {}
    })
    const config = useAppStore.getState().config
    vi.mocked(tauri.getConfig)
      .mockResolvedValueOnce(config)
      .mockResolvedValue({
        ...config,
        speech_presets: [{ ...config.speech_presets[0], kind: 'relay', verified_at: 1 }],
      })
    render(<Onboarding />)
    const host = await screen.findByRole('radio', { name: /Ready station/ })
    expect(screen.getAllByRole('radio')).toHaveLength(3)
    expect(screen.getByRole('radio', { name: /Offline station/ })).toBeEnabled()
    expect(screen.getByRole('radio', { name: /Idle station/ })).toBeEnabled()
    fireEvent.click(host)
    fireEvent.change(screen.getByRole('textbox', { name: 'This device’s name' }), {
      target: { value: 'Editing station' },
    })
    fireEvent.click(screen.getByRole('button', { name: /Skip speech model setup/ }))
    expect(await screen.findByText('AI step')).toBeVisible()
    expect(layout()).toHaveAttribute('data-total-steps', '16')
    expect(invoke).toHaveBeenCalledWith(
      'cloud_account',
      expect.objectContaining({
        action: 'register',
        fields: expect.objectContaining({ name: 'Editing station' }),
      }),
    )
    expect(invoke).toHaveBeenCalledWith(
      'relay_client_request_pairing',
      expect.objectContaining({ hostEndpointId: 'ready-host' }),
    )
    expect(invoke).toHaveBeenCalledWith('relay_client_test_connection', expect.anything())
    expect(invoke).toHaveBeenCalledWith('relay_client_use_for_speech', { enabled: true })
    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    expect(await screen.findByText('Using Ready station — model setup skipped')).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Continue model setup' }))
    expect(await screen.findByText('Speech step')).toBeVisible()
    expect(layout()).toHaveAttribute('data-total-steps', '17')
  })

  it('activates Cloud directly on a new Google sign-in without waiting for plan metadata', async () => {
    vi.mocked(invoke).mockImplementation(async (cmd, args) => {
      if (cmd === 'select_cloud_host') return
      const action = (args as { action?: string })?.action
      if (action === 'google' || action === 'session') return { username: 'fresh' }
      if (action === 'register') return { endpoint: 'this-device' }
      return { devices: [] }
    })
    const config = useAppStore.getState().config
    vi.mocked(tauri.getConfig)
      .mockResolvedValueOnce(config)
      .mockResolvedValue({
        ...config,
        speech_presets: [
          ...config.speech_presets,
          {
            ...config.speech_presets[0],
            id: 'koel-cloud',
            kind: 'relay',
            base_url: 'koel-cloud',
            model: 'koel-cloud',
            verified_at: 1,
          },
        ],
        active_speech_preset_id: 'koel-cloud',
      })
    render(<Onboarding />)
    fireEvent.click(screen.getByRole('button', { name: 'Sign in with Google' }))
    expect(await screen.findByText('Setup page dictation')).toBeVisible()
    expect(
      vi.mocked(invoke).mock.calls.filter(([name]) => name === 'select_cloud_host'),
    ).toHaveLength(1)
  })

  it('defaults to Cloud with a recent paired host, without changing speech on mount', async () => {
    localStorage.setItem('account-user', 'fixture')
    vi.mocked(invoke).mockImplementation(async (_command, args) => {
      const action = (args as { action?: string } | undefined)?.action
      if (action === 'session') return { username: 'fixture', plan: 'free' }
      if (action === 'list')
        return {
          devices: [
            {
              endpoint: 'online',
              name: 'Online host',
              seen: Math.floor(Date.now() / 1000),
              role: 'host',
              speechReady: true,
            },
          ],
        }
      return {}
    })
    render(<Onboarding />)
    const cloud = await screen.findByRole('radio', { name: /Koelony Cloud/ })
    await waitFor(() => expect(cloud).toBeChecked())
    expect(invoke).not.toHaveBeenCalledWith('select_cloud_host', expect.anything())
    fireEvent.click(screen.getByRole('radio', { name: /My devices/ }))
    expect(await screen.findByRole('option', { name: 'Online host' })).toBeVisible()
    expect(cloud).not.toBeChecked()
  })

  it('choosing Koelony Cloud goes on to the Dictate and Translate pages, without AI setup, web search or Ask', async () => {
    localStorage.setItem('account-user', 'fixture')
    vi.mocked(invoke).mockImplementation(async (_command, args) => {
      const action = (args as { action?: string } | undefined)?.action
      return action === 'session' ? { username: 'fixture', plan: 'lite' } : { devices: [] }
    })
    const config = useAppStore.getState().config
    vi.mocked(tauri.getConfig)
      .mockResolvedValueOnce(config)
      .mockResolvedValue({
        ...config,
        speech_presets: [
          ...config.speech_presets,
          {
            ...config.speech_presets[0],
            id: 'koel-cloud',
            kind: 'relay',
            base_url: 'koel-cloud',
            model: 'koel-cloud',
            verified_at: 1,
          },
        ],
        active_speech_preset_id: 'koel-cloud',
      })
    render(<Onboarding />)
    const cloud = await screen.findByRole('radio', { name: /Koelony Cloud/ })
    fireEvent.click(cloud)
    await waitFor(() => expect(cloud).toBeEnabled())
    fireEvent.submit(cloud.closest('form')!)
    expect(await screen.findByText('Setup page dictation')).toBeVisible()
    expect(screen.queryByText('Web search step')).not.toBeInTheDocument()
    expect(invoke).toHaveBeenCalledWith('select_cloud_host', expect.anything())
    expect(tauri.saveOnboardingCompleted).not.toHaveBeenCalled()
    expect(layout()).toHaveAttribute('data-total-steps', '11')

    // Back returns to the choice, and choosing this device brings its setup steps back.
    fireEvent.click(screen.getByRole('button', { name: 'Back' }))
    const local = await screen.findByRole('radio', { name: /This device/ })
    fireEvent.click(local)
    await waitFor(() => expect(local).toBeEnabled())
    fireEvent.submit(local.closest('form')!)
    await waitFor(() => expect(useAppStore.getState().onboardingStep).toBe(SPEECH))
    expect(useAppStore.getState().config.active_speech_preset_id).toBe(
      config.active_speech_preset_id,
    )
    expect(layout()).toHaveAttribute('data-total-steps', '17')
  })

  it('finishes the tour after Translate on Koelony Cloud', async () => {
    const config = useAppStore.getState().config
    act(() =>
      useAppStore.getState().setConfig({
        ...config,
        speech_presets: [
          {
            ...config.speech_presets[0],
            id: 'koel-cloud',
            kind: 'relay',
            base_url: 'koel-cloud',
            model: 'koel-cloud',
            verified_at: 1,
          },
        ],
        active_speech_preset_id: 'koel-cloud',
      }),
    )
    vi.mocked(tauri.getConfig).mockResolvedValue(useAppStore.getState().config)
    render(<Onboarding />)
    goToStep(PAGE.selectionTranslate)
    fireEvent.click(screen.getByRole('button', { name: 'Pass selectionTranslate' }))
    fireEvent.click(screen.getByRole('button', { name: 'Finish' }))
    await waitFor(() => expect(useAppStore.getState().onboardingCompleted).toBe(true))
    expect(tauri.setShortcutTourState).toHaveBeenCalledWith({ completed: true })
  })

  it('lets a developer preview a choice of two hosts without contacting Relay', async () => {
    render(<Onboarding mockHosts={2} onPreviewClose={() => {}} />)
    expect(screen.getAllByRole('radio')).toHaveLength(2)
    expect(
      screen.queryByRole('button', { name: /Skip speech model setup/ }),
    ).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('radio', { name: /Desk device/ }))
    fireEvent.click(screen.getByRole('button', { name: /Skip speech model setup/ }))
    expect(await screen.findByText('AI step')).toBeVisible()
    expect(invoke).not.toHaveBeenCalled()
  })

  it('ignores preview props in a release build', () => {
    vi.stubEnv('DEV', false)
    render(<Onboarding mockHosts={2} onPreviewClose={() => {}} />)
    expect(screen.getByRole('button', { name: 'Sign in with Google' })).toBeVisible()
    expect(screen.queryByRole('radio')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Close tour' })).not.toBeInTheDocument()
  })
})

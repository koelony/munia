import { act, cleanup, render, renderHook, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useTauriEvents } from '../useTauriEvents'
import { useAppStore } from '../../stores/appStore'
import { toast } from '../../components/toast-service'

const eventListeners = vi.hoisted(() => new Map<string, (event: { payload: unknown }) => void>())

vi.mock('@tauri-apps/api/event', () => ({
  listen: vi.fn((event: string, handler: (event: { payload: unknown }) => void) => {
    eventListeners.set(event, handler)
    return Promise.resolve(vi.fn())
  }),
}))

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}))

vi.mock('../../i18n', () => ({
  default: {
    language: 'en',
    changeLanguage: vi.fn(),
  },
}))

vi.mock('../../lib/tauri', () => ({
  ASK_SELECTION_PREVIEW_EVENT: 'ask:selection_preview',
  ASK_HANDS_FREE_EVENT: 'ask:hands_free',
  ASK_STAGE_EVENT: 'ask:stage',
}))

vi.mock('../../components/toast-service', () => ({
  toast: vi.fn(),
}))

function HookHarness() {
  useTauriEvents()
  return null
}

describe('useTauriEvents', () => {
  beforeEach(() => {
    eventListeners.clear()
    useAppStore.setState({
      hotkeyRegistrationError: null,
      lastContext: null,
      activeVoiceMode: null,
    })
  })

  afterEach(() => {
    cleanup()
    vi.clearAllMocks()
  })

  it('updates live audio and text without rerendering the host window', () => {
    const { result } = renderHook(() => {
      useTauriEvents()
      return {}
    })
    const initialRender = result.current
    act(() => useAppStore.setState({ polishedText: '' }))
    for (const volume of [0.2, 0.5, 0.8]) {
      act(() => eventListeners.get('audio:volume')?.({ payload: volume }))
      act(() => eventListeners.get('llm:chunk')?.({ payload: 'hello ' }))
    }
    expect(useAppStore.getState().audioVolume).toBe(0.8)
    expect(useAppStore.getState().polishedText).toBe('hello hello hello ')
    expect(result.current).toBe(initialRender)
  })

  it('releases streamed output between takes', () => {
    render(<HookHarness />)
    const state = (payload: string) => eventListeners.get('pipeline:state')?.({ payload })
    const chunk = () => eventListeners.get('llm:chunk')?.({ payload: 'fixture' })
    act(() => {
      state('preparing')
      chunk()
      state('idle')
    })
    expect(useAppStore.getState().polishedText).toBe('')
    act(() => {
      chunk()
      state('preparing')
      chunk()
    })
    expect(useAppStore.getState().polishedText).toBe('fixture')
  })

  it('clears hotkey registration errors when the backend reports recovery', async () => {
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('hotkey:registration-failed')).toBe(true)
    })

    act(() => {
      eventListeners.get('hotkey:registration-failed')?.({ payload: 'Shortcut occupied' })
    })
    expect(useAppStore.getState().hotkeyRegistrationError).toBe('Shortcut occupied')

    await waitFor(() => {
      expect(eventListeners.has('hotkey:registration-recovered')).toBe(true)
    })

    act(() => {
      eventListeners.get('hotkey:registration-recovered')?.({ payload: undefined })
    })
    expect(useAppStore.getState().hotkeyRegistrationError).toBeNull()
  })

  it('applies language settings saved by an automatic preset update', async () => {
    const base = useAppStore.getState().config
    const unsaved = { ...base.translation, targets: ['en', 'ja'] }
    useAppStore.setState({ config: { ...base, translation: unsaved }, savedConfig: base })
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('language-library:changed')).toBe(true))

    const languages = {
      'zh-Hant-HK': {
        instructions: null,
        library_preset: { id: 'cantonese-hong-kong', version: 3, sha256: 'b'.repeat(64) },
        auto_update: true,
      },
    }
    act(() => {
      eventListeners.get('language-library:changed')?.({ payload: { languages } })
    })
    const state = useAppStore.getState()
    expect(state.config.translation.languages).toEqual(languages)
    expect(state.savedConfig?.translation.languages).toEqual(languages)
    // Unsaved list edits stay.
    expect(state.config.translation.targets).toEqual(['en', 'ja'])

    // A plain cache change carries no languages and changes nothing.
    act(() => {
      eventListeners.get('language-library:changed')?.({ payload: { languages: null } })
    })
    expect(useAppStore.getState().config.translation.languages).toEqual(languages)
  })

  it('keeps the reset date in Settings after the capsule goes away and clears it with the session', () => {
    vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
    const previous = useAppStore.getState()
    const preset = {
      ...previous.config.speech_presets[0],
      id: 'koel-cloud',
      model: 'koel-cloud',
      base_url: 'koel-cloud',
      kind: 'relay' as const,
    }
    const config = {
      ...previous.config,
      speech_presets: [preset],
      active_speech_preset_id: preset.id,
    }
    useAppStore.setState({
      config,
      savedConfig: config,
      remoteModels: { key: 'cloud', models: null },
    })
    try {
      render(<HookHarness />)
      vi.stubEnv('VITE_KOEL_APP_URL', 'https://app-staging.koelony.com')
      const problem = { code: 'quota_exhausted', resetsAtMs: Date.parse('2026-12-20T16:00:00Z') }
      act(() =>
        eventListeners.get('pipeline:error')?.({
          payload: { code: 'hosted_inference', details: JSON.stringify(problem) },
        }),
      )
      expect(useAppStore.getState().pipelineError).toBe('hosted.quotaReset')
      expect(useAppStore.getState().pipelineErrorAction).toBe('upgrade-cloud')
      expect(useAppStore.getState().remoteModels?.hostedError).toMatchObject(problem)
      act(() => eventListeners.get('cloud-host-cleared')?.({ payload: null }))
      expect(useAppStore.getState().remoteModels).toBeNull()
      expect(useAppStore.getState().chooseModelsAgain).toBe(true)
    } finally {
      useAppStore.setState(previous)
      vi.unstubAllEnvs()
    }
  })

  it('shows a setup message with its Settings pane and leaves the status dots alone', async () => {
    useAppStore.setState({ speechHealth: null })
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('pipeline:error')).toBe(true))

    act(() => {
      eventListeners.get('pipeline:error')?.({
        payload: { code: 'speech_not_ready', details: 'stt', retry_count: 0 },
      })
    })

    expect(useAppStore.getState().pipelineError).toBe('capsule.errors.speech_not_ready')
    expect(useAppStore.getState().pipelineErrorAction).toBe('stt')
    expect(useAppStore.getState().speechHealth).toBeNull()
  })

  it('does not blame the speech server for a microphone that does not respond', async () => {
    useAppStore.setState({ speechHealth: null })
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('pipeline:error')).toBe(true))

    act(() => {
      eventListeners.get('pipeline:error')?.({
        payload: { code: 'microphone_not_responding', details: null, retry_count: 0 },
      })
    })

    const state = useAppStore.getState()
    expect(state.pipelineError).toBe('capsule.errors.microphone_not_responding')
    expect(state.pipelineErrorAction).toBe('restart')
    expect(state.speechHealth).toBeNull()
  })

  // Plan `quiet-no-speech`: no speech is not an error; the pill ends with the calm fade.
  it('ends a run that heard no speech with the calm fade instead of an error', async () => {
    useAppStore.setState({
      pipelineError: null,
      pipelineErrorAction: null,
      quietFade: false,
      speechHealth: null,
      aiHealth: null,
    })
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('pipeline:error')).toBe(true))

    act(() => {
      eventListeners.get('pipeline:error')?.({
        payload: { code: 'stt_no_speech_detected', retry_count: 0 },
      })
    })

    const state = useAppStore.getState()
    expect(state.quietFade).toBe(true)
    expect(state.pipelineError).toBeNull()
    expect(state.pipelineErrorAction).toBeNull()
    // As before, hearing nothing says nothing about the servers.
    expect(state.speechHealth).toBeNull()
    expect(state.aiHealth).toBeNull()

    // An older plain-text payload means the same.
    act(() => {
      useAppStore.setState({ quietFade: false })
      eventListeners.get('pipeline:error')?.({ payload: 'No speech detected' })
    })
    expect(useAppStore.getState().quietFade).toBe(true)
    expect(useAppStore.getState().pipelineError).toBeNull()
  })

  it('clears the calm fade when a new run starts', async () => {
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('pipeline:state')).toBe(true))

    for (const start of ['preparing', 'recording', 'ask_recording']) {
      act(() => {
        useAppStore.setState({ quietFade: true })
        eventListeners.get('pipeline:state')?.({ payload: start })
      })
      expect(useAppStore.getState().quietFade).toBe(false)
    }

    // Reaching idle keeps it: the Ask flow goes idle just before it reports no speech.
    act(() => {
      useAppStore.setState({ quietFade: true })
      eventListeners.get('pipeline:state')?.({ payload: 'idle' })
    })
    expect(useAppStore.getState().quietFade).toBe(true)
  })

  it('still shows other errors in the error pill, without the calm fade', async () => {
    useAppStore.setState({ pipelineError: null, quietFade: false })
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('pipeline:error')).toBe(true))

    act(() => {
      eventListeners.get('pipeline:error')?.({ payload: { code: 'stt_connection_failed' } })
    })

    expect(useAppStore.getState().pipelineError).toBe('capsule.errors.stt_connection_failed')
    expect(useAppStore.getState().quietFade).toBe(false)
  })

  it('mirrors preset test results saved by the backend', async () => {
    render(<HookHarness />)
    await waitFor(() => expect(eventListeners.has('preset:verification')).toBe(true))
    const id = useAppStore.getState().config.speech_presets[0].id

    act(() => {
      eventListeners.get('preset:verification')?.({
        payload: { kind: 'speech', presetId: id, verifiedAt: 99 },
      })
    })

    expect(useAppStore.getState().config.speech_presets[0].verified_at).toBe(99)
  })

  it('clears stale capsule errors when a new pipeline run starts preparing', async () => {
    useAppStore.setState({ pipelineError: 'Previous failure' })
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('pipeline:state')).toBe(true)
    })

    act(() => {
      eventListeners.get('pipeline:state')?.({ payload: 'preparing' })
    })

    expect(useAppStore.getState().pipelineError).toBeNull()
  })

  it('stores only the safe context summary emitted for the completed operation', async () => {
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('pipeline:context')).toBe(true)
    })

    act(() => {
      eventListeners.get('pipeline:context')?.({
        payload: {
          profileId: 'chat.slack',
          family: 'work_chat',
          appLabel: 'Slack',
          iconKey: 'slack',
          overrideId: 'slack',
        },
      })
    })

    expect(useAppStore.getState().lastContext).toEqual({
      profileId: 'chat.slack',
      family: 'work_chat',
      appLabel: 'Slack',
      iconKey: 'slack',
      overrideId: 'slack',
    })
  })

  it('tracks the operation voice mode without inferring it from pipeline state', async () => {
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('pipeline:voice_mode')).toBe(true)
    })

    act(() => {
      eventListeners.get('pipeline:voice_mode')?.({ payload: 'translate' })
    })
    expect(useAppStore.getState().activeVoiceMode).toBe('translate')

    act(() => {
      eventListeners.get('pipeline:voice_mode')?.({ payload: null })
    })
    expect(useAppStore.getState().activeVoiceMode).toBeNull()
  })

  it('remembers what a hands-free run does by default until a dictation starts', async () => {
    // Plan `hands-free-mode`: a request that will be typed shows the Dictate pill.
    render(<HookHarness />)
    await waitFor(() => {
      expect(eventListeners.has('ask:hands_free')).toBe(true)
    })

    act(() => {
      eventListeners.get('ask:hands_free')?.({ payload: 'dictate' })
      eventListeners.get('pipeline:state')?.({ payload: 'ask_recording' })
    })
    expect(useAppStore.getState().askHandsFreeAction).toBe('dictate')

    act(() => {
      eventListeners.get('pipeline:state')?.({ payload: 'recording' })
    })
    expect(useAppStore.getState().askHandsFreeAction).toBeNull()

    // A shortcut Ask run says null.
    act(() => {
      eventListeners.get('ask:hands_free')?.({ payload: 'ask' })
      eventListeners.get('ask:hands_free')?.({ payload: null })
    })
    expect(useAppStore.getState().askHandsFreeAction).toBeNull()
  })

  it('keeps the highlight preview for the Ask pill until a dictation starts', async () => {
    // Plan `ask-panel-above-pill`: the "About …" chip.
    useAppStore.setState({ askSelectionPreview: null })
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('ask:selection_preview')).toBe(true)
    })

    act(() => {
      eventListeners.get('ask:selection_preview')?.({ payload: 'idempotent, so ret…' })
      eventListeners.get('pipeline:state')?.({ payload: 'ask_recording' })
    })
    expect(useAppStore.getState().askSelectionPreview).toBe('idempotent, so ret…')

    // Thinking and the done flash keep it (the flash says "Replaced").
    act(() => {
      eventListeners.get('pipeline:state')?.({ payload: 'ask_thinking' })
      eventListeners.get('pipeline:state')?.({ payload: 'idle' })
    })
    expect(useAppStore.getState().askSelectionPreview).toBe('idempotent, so ret…')

    act(() => {
      eventListeners.get('pipeline:state')?.({ payload: 'preparing' })
    })
    expect(useAppStore.getState().askSelectionPreview).toBeNull()

    act(() => {
      eventListeners.get('ask:selection_preview')?.({ payload: 'x' })
      eventListeners.get('ask:selection_preview')?.({ payload: null })
    })
    expect(useAppStore.getState().askSelectionPreview).toBeNull()
  })

  it('shows deadline warnings and explains an automatic graceful stop', async () => {
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('recording:deadline-warning')).toBe(true)
      expect(eventListeners.has('recording:deadline-reached')).toBe(true)
    })

    const base = {
      sessionId: 7,
      recordingKind: 'dictation',
      effectiveMaxSeconds: 600,
      providerId: 'builtin-speech-local',
      explanationKey: 'recordingLimits.reasons.clientBuffer',
    }
    act(() => {
      eventListeners.get('recording:deadline-warning')?.({
        payload: { ...base, secondsRemaining: 10 },
      })
      eventListeners.get('recording:deadline-reached')?.({ payload: base })
    })

    expect(toast).toHaveBeenNthCalledWith(1, 'recordingLimits.deadlineWarning', 'info')
    expect(toast).toHaveBeenNthCalledWith(2, 'recordingLimits.deadlineReached', 'info')
  })

  it('tracks speech and AI health from dictation runs for the sidebar status', async () => {
    useAppStore.setState({ speechHealth: null, aiHealth: null })
    render(<HookHarness />)

    await waitFor(() => {
      expect(eventListeners.has('pipeline:insert_result')).toBe(true)
    })

    const emit = (event: string, payload: unknown) =>
      act(() => {
        eventListeners.get(event)?.({ payload })
      })

    // A run that polished and inserted text: both endpoints worked.
    emit('pipeline:state', 'recording')
    emit('pipeline:state', 'transcribing')
    emit('pipeline:state', 'polishing')
    emit('pipeline:insert_result', { method: 'clipboard' })
    expect(useAppStore.getState().speechHealth?.ok).toBe(true)
    expect(useAppStore.getState().aiHealth?.ok).toBe(true)

    // A run where the AI failed: speech stays green, AI turns red, even after the raw insert.
    emit('pipeline:state', 'recording')
    emit('pipeline:state', 'polishing')
    emit('pipeline:error', { code: 'llm_failed' })
    emit('pipeline:insert_result', { method: 'clipboard' })
    expect(useAppStore.getState().speechHealth?.ok).toBe(true)
    expect(useAppStore.getState().aiHealth?.ok).toBe(false)

    // A speech server failure.
    emit('pipeline:state', 'recording')
    emit('pipeline:error', { code: 'stt_connection_failed' })
    expect(useAppStore.getState().speechHealth?.ok).toBe(false)
  })
})

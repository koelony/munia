import { accountPlanUrl } from '../lib/cloudAccount'
import { cloudIntegrationEnabled } from '../lib/cloudIntegration'
import { hostedErrorMessage, isCloudHost, pipelineHostedError } from '../lib/hostedInference'
import { useEffect, useRef } from 'react'
import { invoke } from '@tauri-apps/api/core'
import { syncCapsuleSnapshot } from './capsuleSnapshot'
import { listen } from '@tauri-apps/api/event'
import { useTranslation } from 'react-i18next'
import i18n from '../i18n'
import { setSiMode } from '../i18n/siMode'
import { useAppStore } from '../stores/appStore'
import type {
  AppConfig,
  ContextProfileSummary,
  CopyOffer,
  InsertResult,
  PipelineState,
  RecordingDeadlineSnapshot,
  TranslationLanguageSettings,
  VoiceMode,
} from '../stores/appStore'
import { toast } from '../components/toast-service'
import {
  capsuleErrorKeyFromPayload,
  setupPaneForError,
  type PipelineErrorPayload,
} from '../lib/capsuleError'
import { applyVerificationEvent, type PresetVerificationEvent } from '../lib/readiness'
import {
  activeSpeechPreset,
  endpointForError,
  recordAiResult,
  recordSpeechResult,
  recordSearchResult,
} from '../lib/connectionStatus'
import { useSpeechSetupStore } from '../stores/speechSetupStore'
import { useAiSetupStore } from '../stores/aiSetupStore'
import {
  ASK_HANDS_FREE_EVENT,
  ASK_SELECTION_PREVIEW_EVENT,
  ASK_STAGE_EVENT,
  type AskStage,
  type SpeechSetupStatus,
} from '../lib/tauri'
import { TYPING_NUDGE_EVENT } from '../lib/speedStats'

type Unlisten = () => void | Promise<void>

interface RecordingDeadlineNotice {
  sessionId: number
  recordingKind: 'dictation' | 'ask'
  secondsRemaining?: number
  effectiveMaxSeconds: number
  providerId: string
  explanationKey: string
}

function formatDeadlineDuration(seconds: number, t: ReturnType<typeof useTranslation>['t']) {
  if (seconds === 60) return t('recordingLimits.durationMinute', { count: 1 })
  if (seconds > 0 && seconds % 60 === 0) {
    return t('recordingLimits.durationMinutes', { count: seconds / 60 })
  }
  return t('recordingLimits.durationSeconds', { count: seconds })
}

function safeUnlisten(unlisten: Unlisten) {
  try {
    Promise.resolve(unlisten()).catch(() => {})
  } catch {
    // Dev HMR can leave Tauri listener handles stale.
  }
}

export function useTauriEvents(windowLabel: 'main' | 'capsule' = 'main') {
  const { t } = useTranslation()
  // Sidebar connection status for the current dictation run: the AI counts as working only
  // when the run reached "polishing" and then inserted text without an AI error. A ref, so a
  // re-registration of the listeners in the middle of a run keeps what the run has seen.
  const currentRun = useRef({ polished: false, aiFailed: false })

  useEffect(() => {
    // The bridge writes to the store; subscribing here would rerender its entire host
    // window for every microphone level and streamed text chunk.
    const {
      setAudioVolume,
      setPartialTranscript,
      setFinalTranscript,
      appendPolishedChunk,
      setPolishedText,
      setPipelineState,
      setRecordingDeadline,
      setActiveVoiceMode,
      setTargetApp,
      setLastInsertResult,
      setLastContext,
      setCopyOffer,
      setPipelineError,
      setQuietFade,
      setAccessibilityTrusted,
      applyPersistedConfigPatch,
      setHotkeyRegistrationError,
    } = useAppStore.getState()
    let cancelled = false
    const unlisteners: Unlisten[] = []
    const run = currentRun.current

    function addListener<T>(event: string, handler: (payload: T) => void, target?: string) {
      listen<T>(event, (e) => handler(e.payload), { target })
        .then((unlisten) => {
          if (cancelled) {
            safeUnlisten(unlisten)
          } else {
            unlisteners.push(unlisten)
          }
        })
        .catch((err) => {
          console.error(`Failed to register listener for "${event}":`, err)
        })
    }

    addListener<number>('audio:volume', setAudioVolume)
    // Plan `searxng-setup`: the sidebar's Search dot follows real searches.
    addListener<boolean>('search:result', recordSearchResult)
    addListener<string>('stt:partial', setPartialTranscript)
    addListener<string>('stt:final', setFinalTranscript)
    addListener<string>('llm:chunk', appendPolishedChunk)
    function applyPipelineState(state: PipelineState) {
      setPipelineState(state)
      if (state === 'preparing' || state === 'idle') {
        setRecordingDeadline(null)
        setPolishedText('')
      }
      if (state === 'preparing' || state === 'recording') {
        // A dictation or translation run includes no highlight (plan `ask-panel-above-pill`),
        // and is no hands-free request.
        useAppStore.getState().setAskSelectionPreview(null)
        useAppStore.getState().setAskHandsFreeAction(null)
      }
      if (state === 'preparing' || state === 'recording' || state === 'ask_recording') {
        // Clear any previous error, or the calm fade, when starting a new pipeline run
        setPipelineError(null)
        const saved = useAppStore.getState()
        if (
          saved.accountUsage &&
          isCloudHost(activeSpeechPreset(saved.savedConfig ?? saved.config))
        )
          useAppStore.setState({ accountUsage: null })
        const remote = saved.remoteModels
        if (remote?.hostedError && remote.models)
          useAppStore.setState({ remoteModels: { ...remote, hostedError: undefined } })
        setQuietFade(false)
        useAppStore.setState({ askSearched: false })
        run.polished = false
        run.aiFailed = false
      }
      if (state === 'polishing') {
        // Polishing starts only after the speech server returned a transcript.
        recordSpeechResult(true)
        run.polished = true
      }
      // Don't clear pipelineError on 'idle' — CapsuleError auto-resets after 2.5s.
      // Clearing there would swallow errors from failed start() calls that
      // transition Recording → Idle in rapid succession.
    }
    if (windowLabel === 'main') addListener<PipelineState>('pipeline:state', applyPipelineState)
    addListener<RecordingDeadlineSnapshot>('recording:deadline', setRecordingDeadline)
    addListener<RecordingDeadlineNotice>('recording:deadline-warning', (payload) => {
      toast(
        t('recordingLimits.deadlineWarning', {
          seconds: payload.secondsRemaining ?? 10,
        }),
        'info',
      )
    })
    addListener<RecordingDeadlineNotice>('recording:deadline-reached', (payload) => {
      toast(
        t('recordingLimits.deadlineReached', {
          duration: formatDeadlineDuration(payload.effectiveMaxSeconds, t),
          reason: t(payload.explanationKey),
        }),
        'info',
      )
    })
    if (windowLabel === 'main')
      addListener<VoiceMode | null>('pipeline:voice_mode', setActiveVoiceMode)
    addListener<string | null>(ASK_SELECTION_PREVIEW_EVENT, (preview) =>
      useAppStore.getState().setAskSelectionPreview(preview ?? null),
    )
    addListener<'dictate' | 'ask' | null>(ASK_HANDS_FREE_EVENT, (action) =>
      useAppStore.getState().setAskHandsFreeAction(action ?? null),
    )
    // Plan `ask-web-search`: "Searching the web…" while Ask searches.
    addListener<AskStage>(ASK_STAGE_EVENT, (stage) =>
      useAppStore.getState().setAskStage(stage === 'searching' ? 'searching' : 'thinking'),
    )
    addListener<string>('pipeline:target_app', setTargetApp)
    addListener<InsertResult>('pipeline:insert_result', (result) => {
      setLastInsertResult(result)
      recordSpeechResult(true)
      if (run.polished && !run.aiFailed) recordAiResult(true)
    })
    addListener<ContextProfileSummary>('pipeline:context', setLastContext)
    // Plan `copy-when-no-field`: the Copy pill opens with a result, or closes (null, for example on
    // Escape).
    if (windowLabel === 'capsule') {
      addListener<void>('capsule:dismiss_error', () => setPipelineError(null), 'capsule')
    }
    addListener<CopyOffer | null>('pipeline:copy_offer', (offer) => {
      if (
        windowLabel === 'main' ||
        offer ||
        useAppStore.getState().copyOffer?.selectionSession === undefined
      ) {
        setCopyOffer(offer)
      }
    })
    // Plan `typing-speed-and-nudge`: show the typing nudge in the pill.
    addListener<void>(TYPING_NUDGE_EVENT, () => useAppStore.getState().setTypingNudge(true))
    function applyPipelineError(payload: PipelineErrorPayload) {
      if (typeof payload !== 'string' && payload.code === 'hosted_inference') {
        const problem = pipelineHostedError(payload.details)
        const upgrade =
          problem.code === 'quota_exhausted' && cloudIntegrationEnabled() && accountPlanUrl()
        setPipelineError(
          hostedErrorMessage(problem, t, i18n?.language),
          upgrade ? 'upgrade-cloud' : null,
        )
        const state = useAppStore.getState()
        if (
          windowLabel === 'main' &&
          isCloudHost(activeSpeechPreset(state.savedConfig ?? state.config))
        ) {
          if (problem.code === 'unauthenticated') {
            useAppStore.setState({ accountWarning: 'Sign in again' })
          } else if (
            state.remoteModels &&
            ['quota_exhausted', 'plan_required', 'unavailable', 'network', 'busy'].includes(
              problem.code,
            )
          ) {
            useAppStore.setState({ remoteModels: { ...state.remoteModels, hostedError: problem } })
          }
        }
        return
      }
      const capsuleErrorKey = capsuleErrorKeyFromPayload(payload)
      if (capsuleErrorKey === 'stt_no_speech_detected') {
        // Plan `quiet-no-speech`: hearing no speech is not an error. The pill ends with the calm
        // fade (no text, no red) instead of the error pill; nothing is pasted either way.
        setQuietFade(true)
      } else {
        setPipelineError(t(`capsule.errors.${capsuleErrorKey}`), setupPaneForError(capsuleErrorKey))
      }
      const endpoint = endpointForError(capsuleErrorKey)
      if (endpoint === 'speech') recordSpeechResult(false)
      if (endpoint === 'ai') {
        run.aiFailed = true
        recordAiResult(false)
      }
      if (capsuleErrorKey === 'accessibility_required') {
        setAccessibilityTrusted(false)
      }
    }
    if (windowLabel === 'main')
      addListener<PipelineErrorPayload>('pipeline:error', applyPipelineError)
    if (windowLabel === 'capsule') {
      let displayedError: number | null = null
      unlisteners.push(
        useAppStore.subscribe((current, before) => {
          if (displayedError !== null && before.pipelineError && !current.pipelineError) {
            void invoke('dismiss_snapshot_error', { revision: displayedError }).catch(() => {})
            displayedError = null
          }
        }),
      )
      unlisteners.push(
        syncCapsuleSnapshot((next, previous) => {
          if (
            next.state !== previous?.state ||
            useAppStore.getState().pipelineState !== next.state
          ) {
            applyPipelineState(next.state)
          }
          if (next.voiceMode !== previous?.voiceMode) setActiveVoiceMode(next.voiceMode)
          if (next.reviewRevision !== previous?.reviewRevision) {
            if (next.review || useAppStore.getState().copyOffer?.selectionSession !== undefined) {
              setCopyOffer(next.review)
            }
          }
          if (next.errorRevision !== previous?.errorRevision) {
            const hadError = displayedError !== null
            displayedError = null
            if (next.error !== null) {
              applyPipelineError(next.error)
              displayedError = next.errorRevision
            } else if (hadError) {
              setPipelineError(null)
            }
          }
        }),
      )
    }
    addListener<{ code: string; details?: string }>('pipeline:warning', (payload) => {
      const message = t(`errors.${payload.code}`, { details: payload.details ?? '' })
      toast(message, 'info')
    })
    addListener<string>('hotkey:registration-failed', (payload) => {
      setHotkeyRegistrationError(payload)
    })
    addListener<void>('hotkey:registration-recovered', () => {
      setHotkeyRegistrationError(null)
    })
    // Plan `language-prompt-library`: an automatic preset update saved new language settings.
    addListener<{ languages?: Record<string, TranslationLanguageSettings> | null }>(
      'language-library:changed',
      (payload) => {
        if (payload?.languages) {
          useAppStore.getState().applyPersistedTranslationLanguages(payload.languages)
        }
      },
    )
    if (windowLabel === 'main')
      addListener<void>('cloud-host-cleared', () =>
        useAppStore.setState({ chooseModelsAgain: true, remoteModels: null }),
      )
    addListener<Partial<AppConfig>>('config:patch', (patch) => {
      applyPersistedConfigPatch(patch)
      if (patch.si_mode !== undefined) setSiMode(patch.si_mode)
      if (patch.ui_language) {
        i18n.changeLanguage(patch.ui_language)
        localStorage.setItem('ui_language', patch.ui_language)
      }
    })

    addListener<PresetVerificationEvent>('preset:verification', applyVerificationEvent)
    // Plan `quick-speech-setup`: Quick speech setup progress, kept in a store so it survives
    // leaving the step.
    addListener<SpeechSetupStatus>('speech-setup:status', (status) =>
      useSpeechSetupStore.getState().applyStatus(status),
    )
    // Plan `ai-polish-setup`: the same for the Built-in AI setup.
    addListener<SpeechSetupStatus>('ai-setup:status', (status) =>
      useAiSetupStore.getState().applyStatus(status),
    )

    addListener<void>('tray:settings', () => {
      window.location.hash = '#/settings'
    })
    addListener<string>('navigate', (hash) => {
      window.location.hash = hash
    })
    addListener<void>('tray:about', () => {
      window.location.hash = '#/about'
    })

    return () => {
      cancelled = true
      unlisteners.forEach(safeUnlisten)
    }
  }, [t, windowLabel])
}

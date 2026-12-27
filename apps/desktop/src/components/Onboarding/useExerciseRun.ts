import { useEffect, useRef, useState } from 'react'
import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { useTranslation } from 'react-i18next'
import type { InsertResult, PipelineState, VoiceMode } from '../../stores/appStore'
import type { AskDictationResult } from '../../lib/tauri'
import { askErrorText, capsuleErrorKeyFromPayload } from '../../lib/capsuleError'
import type { PipelineErrorPayload } from '../../lib/capsuleError'
import type { RunStage } from './exerciseFlow'
import type {
  AskEditExerciseResult,
  SelectionExerciseResult,
  TranslationExerciseResult,
} from './exercises'

/** Backend events an exercise listens to. */
export const EXERCISE_EVENTS = {
  voiceMode: 'pipeline:voice_mode',
  sttFinal: 'stt:final',
  insertResult: 'pipeline:insert_result',
  pipelineState: 'pipeline:state',
  pipelineError: 'pipeline:error',
  askFinal: 'ask:final',
  askResult: 'ask:result',
  askError: 'ask:error',
} as const

/** Pipeline states after recording, while the result is being made. */
const WRITING_STATES: PipelineState[] = ['transcribing', 'polishing', 'outputting']

/**
 * A run that went idle while writing, without a result or an error, was cancelled; the page goes
 * back to Ready after this long (the insert result can arrive just after the idle state).
 */
export const CANCELLED_AFTER_MS = 1500

export interface ExerciseRun {
  stage: RunStage
  /** Raw transcript of the current run. */
  said: string
  /** Box text when the current run started. */
  before: string
  selection: readonly [number, number]
  awaitingSelectionApply: boolean
  translation: TranslationExerciseResult | null
  edit: AskEditExerciseResult | null
  /** The Ask answer of the current run. */
  answer: string | null
  /**
   * How many characters the run inserted into the box, to wait for before deciding; null when
   * nothing is inserted (the Ask answer opens in its window).
   */
  expectedChars: number | null
  /** The last error, shown with Try again. */
  error: string | null
  /** The run had no speech ("Didn't catch that"). */
  noSpeech: boolean
}

const IDLE_RUN = {
  stage: 'idle' as RunStage,
  awaitingSelectionApply: false,
  translation: null,
  edit: null,
  said: '',
  answer: null,
  expectedChars: null,
  error: null,
  noSpeech: false,
}

type ExerciseSelection = Pick<ExerciseRun, 'before' | 'selection'>

/**
 * Follows one real shortcut run of `mode` for an exercise page, from backend events only:
 * - Dictate follows the pipeline mode, STT and paste events.
 * - Translate starts and lands only on the main window's correlated tutorial events.
 * - Ask: starts at `pipeline:state` = `ask_recording`, collects `ask:final`, writes from
 *   `ask_thinking`, lands at `ask:result`.
 * Kept in memory only; the page unmounts (and forgets it) on Try again, Skip or Next.
 */
export function useExerciseRun(
  mode: VoiceMode,
  readBox: () => ExerciseSelection,
  applySelection?: (result: SelectionExerciseResult, original: ExerciseSelection) => boolean,
): ExerciseRun {
  const { t } = useTranslation()
  const isAskEdit = mode === 'ask' && !!applySelection
  const [run, setRun] = useState<ExerciseRun>(() => ({ ...IDLE_RUN, ...readBox() }))
  const stage = useRef<RunStage>('idle')
  const latest = useRef({ t, readBox, applySelection })

  useEffect(() => {
    latest.current = { t, readBox, applySelection }
  })

  useEffect(() => {
    let disposed = false
    let cancelTimer: ReturnType<typeof setTimeout> | null = null
    let runMode: VoiceMode | null = null
    let waitingForApply = false
    let selectionSession: number | null = null
    const unlisteners: Array<() => void> = []
    const add = <T>(event: string, handler: (payload: T) => void, target?: string) => {
      listen<T>(
        event,
        (e) => {
          if (!disposed) handler(e.payload)
        },
        { target },
      )
        .then((unlisten) => {
          if (disposed) unlisten()
          else unlisteners.push(unlisten)
        })
        .catch((listenError) => console.error(`Failed to listen for ${event}:`, listenError))
    }

    const clearCancelTimer = () => {
      if (cancelTimer) clearTimeout(cancelTimer)
      cancelTimer = null
    }
    const update = (patch: Partial<ExerciseRun>) => {
      if (patch.stage) stage.current = patch.stage
      if (patch.stage && patch.stage !== 'writing') clearCancelTimer()
      setRun((previous) => ({ ...previous, ...patch }))
    }
    let originalSelection: ExerciseSelection
    const startRun = () => {
      originalSelection = latest.current.readBox()
      update({ ...IDLE_RUN, stage: 'listening', ...originalSelection })
    }
    const startWriting = () => {
      if (stage.current === 'listening') update({ stage: 'writing' })
    }
    // Recording cancelled (Esc) or a run that ended without anything: back to Ready.
    const wentIdle = () => {
      if (stage.current === 'listening') {
        selectionSession = null
        update({ stage: 'idle' })
      } else if (stage.current === 'writing' && !waitingForApply && !cancelTimer) {
        cancelTimer = setTimeout(() => {
          cancelTimer = null
          if (stage.current === 'writing') {
            selectionSession = null
            update({ stage: mode === 'translate' ? 'landed' : 'idle' })
          }
        }, CANCELLED_AFTER_MS)
      }
    }

    add<PipelineErrorPayload>(EXERCISE_EVENTS.pipelineError, (payload) => {
      if (mode === 'translate' && stage.current === 'landed') return
      selectionSession = null
      waitingForApply = false
      const key = capsuleErrorKeyFromPayload(payload)
      if (key === 'stt_no_speech_detected') {
        update({ stage: 'idle', awaitingSelectionApply: false, noSpeech: true, error: null })
      } else {
        update({
          stage: 'idle',
          awaitingSelectionApply: false,
          error: latest.current.t(`capsule.errors.${key}`),
        })
      }
    })

    if (mode === 'translate' || isAskEdit) {
      const prefix = isAskEdit ? 'onboarding:ask_edit' : 'onboarding:translation'
      add<number>(
        `${prefix}_preview_ready`,
        (id) => {
          if (id === selectionSession) {
            waitingForApply = true
            clearCancelTimer()
            update({ awaitingSelectionApply: true })
          }
        },
        'main',
      )
      add<number>(
        `${prefix}_cancelled`,
        (id) => {
          if (id === selectionSession) {
            waitingForApply = false
            selectionSession = null
            update({ stage: 'idle', awaitingSelectionApply: false })
          }
        },
        'main',
      )

      add<number>(
        `${prefix}_started`,
        (id) => {
          waitingForApply = false
          selectionSession = id
          runMode = mode
          startRun()
        },
        'main',
      )
      add<SelectionExerciseResult>(
        `${prefix}_result`,
        (result) => {
          if (result.sessionId !== selectionSession || stage.current === 'idle') return
          if ((result.kind === 'ask_edit') !== isAskEdit) return
          if (result.kind !== 'translate_insert') {
            const applied =
              waitingForApply && !!latest.current.applySelection?.(result, originalSelection)
            void invoke('confirm_tutorial_selection_replacement', {
              id: result.sessionId,
              applied,
            }).catch(() => {})
            if (!applied) {
              selectionSession = null
              waitingForApply = false
              update({
                stage: 'idle',
                awaitingSelectionApply: false,
                error: latest.current.t('translate.selectionChanged'),
              })
              return
            }
          }
          selectionSession = null
          waitingForApply = false
          update({
            stage: 'landed',
            awaitingSelectionApply: false,
            ...(result.kind === 'ask_edit' ? { edit: result } : { translation: result }),
            expectedChars: Array.from(result.text).length,
          })
        },
        'main',
      )
    }

    if (mode === 'ask') {
      add<PipelineState>(EXERCISE_EVENTS.pipelineState, (state) => {
        if (state === 'ask_recording' && stage.current !== 'listening') startRun()
        else if (state === 'ask_thinking') startWriting()
        else if (state === 'idle') wentIdle()
      })
      add<string>(EXERCISE_EVENTS.askFinal, (text) => update({ said: text.trim() }))
      add<AskDictationResult>(EXERCISE_EVENTS.askResult, (result) => {
        if (isAskEdit) {
          update({ stage: 'landed', error: null, expectedChars: null })
          return
        }
        update({
          stage: 'landed',
          error: null,
          answer: result.answer ?? '',
          expectedChars: null,
          ...(result.question?.trim() ? { said: result.question.trim() } : {}),
        })
      })
      add<string>(EXERCISE_EVENTS.askError, (message) =>
        update({ stage: 'idle', error: askErrorText(message, latest.current.t) }),
      )
    } else {
      if (mode !== 'translate') {
        add<VoiceMode | null>(EXERCISE_EVENTS.voiceMode, (value) => {
          if (!value) return
          runMode = value
          if (value === mode) startRun()
        })
        add<string>(EXERCISE_EVENTS.sttFinal, (text) => {
          if (runMode === mode) update({ said: text.trim() })
        })
      }
      add<PipelineState>(EXERCISE_EVENTS.pipelineState, (state) => {
        if (runMode !== mode) return
        if (WRITING_STATES.includes(state)) startWriting()
        else if (state === 'idle') wentIdle()
      })
      add<InsertResult>(EXERCISE_EVENTS.insertResult, (result) => {
        if (runMode !== mode || (mode === 'translate' && selectionSession === null)) return
        const { t: translate } = latest.current
        if (result.status === 'failed') {
          selectionSession = null
          waitingForApply = false
          update({
            stage: 'idle',
            awaitingSelectionApply: false,
            error: result.message ?? translate('onboarding.practice.pasteFailed'),
          })
        } else if (result.status === 'heldForCopy' || result.status === 'copiedFallback') {
          selectionSession = null
          waitingForApply = false
          update({
            stage: 'idle',
            awaitingSelectionApply: false,
            error: translate('onboarding.practice.notPasted'),
          })
        } else if (mode !== 'translate') {
          update({ stage: 'landed', expectedChars: result.charsInserted ?? 0 })
        }
      })
    }

    return () => {
      disposed = true
      if (waitingForApply && selectionSession !== null) {
        void invoke('resolve_translation_preview', { id: selectionSession, apply: false }).catch(
          () => {},
        )
      }
      clearCancelTimer()
      unlisteners.forEach((unlisten) => unlisten())
    }
  }, [mode, isAskEdit])

  return run
}

import { openUrl } from '@tauri-apps/plugin-opener'
import { accountPlanUrl } from '../../lib/cloudAccount'
import { useEffect } from 'react'
import { motion } from 'framer-motion'
import { useTranslation } from 'react-i18next'
import { useAppStore, type PipelineErrorAction } from '../../stores/appStore'
import { openSettingsPane } from '../../lib/tauri'

/**
 * How long a plain error stays; a message that tells the user what to do stays longer. A run
 * that heard no speech is not an error: it ends with the calm fade (plan `quiet-no-speech`).
 */
const ERROR_MS = 2500
const ACTION_ERROR_MS = 6000

interface CapsuleErrorProps {
  /**
   * The message and its button's action, as last shown. They stay while the pill
   * hides after the error was cleared (plan `copy-when-no-field`), so the text does not change mid-
   * fade.
   */
  message?: string | null
  lastAction?: PipelineErrorAction | null
}

export function CapsuleError({ message, lastAction }: CapsuleErrorProps = {}) {
  const { t } = useTranslation()
  const pipelineError = useAppStore((s) => s.pipelineError)
  const action = useAppStore((s) => s.pipelineErrorAction)
  const shownMessage = pipelineError ?? message ?? null
  const shownAction = action ?? lastAction ?? null
  const upgrade = shownAction === 'upgrade-cloud'
  const setPipelineError = useAppStore((s) => s.setPipelineError)
  const resetRecording = useAppStore((s) => s.resetRecording)

  useEffect(() => {
    const timer = setTimeout(
      () => {
        setPipelineError(null)
        // Only reset recording state if the pipeline is actually idle.
        // If the user started a new recording during the error window,
        // don't overwrite the active pipeline state.
        const currentState = useAppStore.getState().pipelineState
        if (currentState === 'idle') {
          resetRecording()
        }
      },
      action ? ACTION_ERROR_MS : ERROR_MS,
    )
    return () => clearTimeout(timer)
  }, [setPipelineError, resetRecording, pipelineError, action])

  const handleSetUp = (event: React.MouseEvent) => {
    event.stopPropagation()
    if (!action || action === 'restart') return
    if (action === 'upgrade-cloud') {
      const url = accountPlanUrl()
      if (url) void openUrl(url).catch((error) => console.error('Failed to open plan page:', error))
    } else {
      void openSettingsPane(action).catch((error) =>
        console.error('Failed to open Settings:', error),
      )
    }
    setPipelineError(null)
  }

  return (
    <motion.div
      className="relative z-10 flex items-center gap-2 h-full pl-3.5 pr-3"
      initial={{ opacity: 0, x: -4 }}
      animate={{ opacity: 1, x: 0 }}
      transition={{ duration: 0.3, ease: 'easeOut' }}
    >
      {/* White dot */}
      <motion.div className="w-2 h-2 rounded-full bg-white/80 flex-shrink-0" />
      <p
        className={`flex-1 min-w-0 text-white ${upgrade ? 'text-[12px] leading-[17px] line-clamp-2' : 'text-[10.5px] leading-[14px] truncate'}`}
      >
        {shownMessage || t('capsule.errors.unknown')}
      </p>
      {shownAction && shownAction !== 'restart' && (
        <button
          type="button"
          onPointerUp={(event) => event.stopPropagation()}
          onClick={handleSetUp}
          className={`flex-none cursor-pointer rounded-full border-none bg-[var(--color-pill-chip)] font-medium text-[var(--color-pill-chip-text)] ${upgrade ? 'px-3 py-1 text-[12px]' : 'px-2.5 py-0.5 text-[10.5px]'}`}
        >
          {t(upgrade ? 'cloudPlan.upgrade' : 'capsule.setUp')}
        </button>
      )}
    </motion.div>
  )
}

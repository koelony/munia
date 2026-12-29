import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { listen } from '@tauri-apps/api/event'
import { Mic, CheckCircle2 } from 'lucide-react'
import { useHoldPreview } from '../../hooks/useHoldPreview'
import { useAppStore, type HotkeyConfig } from '../../stores/appStore'
import { HoldShortcuts } from '../Settings/HoldShortcuts'
import { Group } from '../ui/Group'
import { useLiveShortcuts } from './useLiveShortcuts'
import { persistConfig } from './persistConfig'

export function HoldPage() {
  const { t } = useTranslation()
  const live = useLiveShortcuts()
  const preview = useHoldPreview()
  const state = useAppStore((s) => s.pipelineState)
  const recording = state === 'recording' || state === 'preparing'
  const finishing = state === 'transcribing' || state === 'polishing' || state === 'outputting'
  const [result, setResult] = useState('')
  useEffect(() => {
    if (recording) setResult('')
  }, [recording])
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)
  const configured = useAppStore((s) =>
    s.config.hotkeys.holdShortcuts?.some((slot) => slot.binding),
  )
  useEffect(() => {
    const subscription = listen<string>('hold:result', ({ payload }) => setResult(payload))
    return () => {
      void subscription.then((unlisten) => unlisten())
    }
  }, [])
  const save = async (hotkeys: HotkeyConfig) => {
    const { config, updateConfig } = useAppStore.getState()
    setBusy(true)
    setError(false)
    setResult('')
    updateConfig({ hotkeys })
    try {
      await persistConfig()
      live.retry()
    } catch {
      updateConfig({ hotkeys: config.hotkeys })
      setError(true)
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className="flex flex-col gap-3">
      <Group flush>
        <HoldShortcuts
          onChange={(next) => void save(next)}
          disabled={busy || recording || finishing || !!preview}
        />
      </Group>
      <p className="text-[12px] text-text-secondary">{t('hold.share')}</p>
      <div className="tutorial-card flex flex-col items-center gap-3 px-5 py-4 text-center">
        <div className="flex items-center gap-2 font-medium text-[13px]">
          {result && !recording && !finishing ? (
            <CheckCircle2 size={16} />
          ) : (
            <Mic size={16} className={recording ? 'text-error' : ''} />
          )}
          {t(
            finishing
              ? 'hold.finishing'
              : recording || preview
                ? 'hold.release'
                : result
                  ? 'hold.again'
                  : 'hold.try',
          )}
        </div>
        <div
          role="status"
          className="min-h-14 max-h-24 overflow-auto w-full rounded-xl bg-black/5 dark:bg-white/5 px-4 py-3 text-[15px] break-words"
        >
          {preview && (preview.draft || preview.settled) ? (
            <>
              {preview.settled}{' '}
              <span className="underline decoration-dotted underline-offset-4">
                {preview.draft}
              </span>
            </>
          ) : (
            (!recording && !finishing && result) || (
              <span className="text-text-secondary">
                {t(configured ? 'hold.placeholder' : 'hold.choose')}
              </span>
            )
          )}
        </div>
        <p className="text-[12px] text-text-secondary">{t('hold.cancel')}</p>
      </div>
      {(error || live.error) && (
        <p role="alert" className="text-[12px] text-error">
          {error ? t('shortcutCapture.invalid') : live.error}
        </p>
      )}
    </div>
  )
}

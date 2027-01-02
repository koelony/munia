import { useLayoutEffect, useRef } from 'react'
import type { HoldPreview } from '../../hooks/useHoldPreview'
import { useTranslation } from 'react-i18next'
import { motion } from 'framer-motion'
import { Check, X } from 'lucide-react'
import { abortAskDictation, abortRecording } from '../../lib/tauri'
import { Waveform } from './Waveform'
import { useAppStore } from '../../stores/appStore'
import { TranslatePillLanguage } from './TranslatePillLanguage'

interface CapsuleRecordingProps {
  /**
   * Plan `hands-free-mode`: a hands-free request that will be typed shows this pill too. It is
   * an Ask run underneath, so ✕ cancels that, and it never shows a Translate language.
   */
  handsFree?: boolean
  hold?: HoldPreview | null
  /** False while the pill hides; the waveform then stops. */
  active?: boolean
}

export function CapsuleRecording({
  handsFree = false,
  active = true,
  hold,
}: CapsuleRecordingProps) {
  const { t } = useTranslation()
  const translating = useAppStore((state) => !handsFree && state.activeVoiceMode === 'translate')

  const words = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    if (words.current) words.current.scrollLeft = words.current.scrollWidth
  }, [hold])

  const handleCancel = async (e: React.MouseEvent) => {
    e.stopPropagation()
    try {
      await (handsFree ? abortAskDictation() : abortRecording())
    } catch (err) {
      console.error('Failed to abort recording:', err)
    }
  }

  const stopPointerPropagation = (e: React.PointerEvent) => {
    e.stopPropagation()
  }

  return (
    <motion.div
      className={
        hold
          ? 'relative z-10 flex flex-col justify-center gap-0.5 h-full px-5'
          : 'relative z-10 h-full pl-3.5 pr-3'
      }
    >
      <div className={`flex items-center gap-2 ${hold ? 'h-[22px]' : 'h-full'}`}>
        {/* Recording dot — gentle opacity loop (CSS, see `.pill-dot-pulse`) */}
        <div className="pill-dot-pulse w-2 h-2 rounded-full bg-recording flex-shrink-0" />
        <Waveform active={active} />
        {hold && <span className="text-[11px] text-white/85">{t('hold.release')}</span>}
        {translating && <TranslatePillLanguage />}
        <div className="flex-1" />
        <button
          onPointerDown={stopPointerPropagation}
          onPointerUp={stopPointerPropagation}
          onClick={handleCancel}
          aria-label={t('capsule.cancelRecording')}
          title={t('capsule.cancelHint')}
          className="flex-shrink-0 p-1 rounded-full text-white/70 hover:text-white hover:bg-white/15 transition-colors bg-transparent border-none cursor-pointer"
        >
          {hold ? <span className="text-[11px]">{t('capsule.cancelHint')}</span> : <X size={10} />}
        </button>
      </div>
      {hold && (
        <div
          ref={words}
          className="overflow-hidden whitespace-nowrap text-[13px] leading-[20px] text-white"
        >
          {hold.settled}
          {hold.settled && (
            <Check aria-hidden="true" className="mx-1 inline-block text-emerald-300" size={14} />
          )}
          <span className="underline decoration-dotted underline-offset-4">{hold.draft}</span>
          {!hold.settled && !hold.draft && <span className="text-white/70">{t('hold.title')}</span>}
        </div>
      )}
    </motion.div>
  )
}

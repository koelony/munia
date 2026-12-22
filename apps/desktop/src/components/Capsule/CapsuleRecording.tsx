import { useTranslation } from 'react-i18next'
import { motion } from 'framer-motion'
import { X } from 'lucide-react'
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
  /** False while the pill hides; the waveform then stops. */
  active?: boolean
}

export function CapsuleRecording({ handsFree = false, active = true }: CapsuleRecordingProps) {
  const { t } = useTranslation()
  const translating = useAppStore((state) => !handsFree && state.activeVoiceMode === 'translate')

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
    <motion.div className="relative z-10 flex items-center gap-2 h-full pl-3.5 pr-3">
      {/* Recording dot — gentle opacity loop (CSS, see `.pill-dot-pulse`) */}
      <div className="pill-dot-pulse w-2 h-2 rounded-full bg-recording flex-shrink-0" />
      <Waveform active={active} />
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
        <X size={10} />
      </button>
    </motion.div>
  )
}

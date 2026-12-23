import { useLayoutEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { invoke } from '@tauri-apps/api/core'
import { Check, Maximize2, Minimize2, X } from 'lucide-react'
import type { CopyOffer } from '../stores/appStore'
import { targetLanguageLabel } from '../lib/constants'
import { REVIEW_BODY_MAX_HEIGHT } from '../hooks/useCapsuleResize'
import { KeyCap } from './ui/KeyCap'

export function SelectionTranslation({
  offer,
  expanded,
  onToggleExpanded,
  onMeasure,
}: {
  offer: CopyOffer
  expanded: boolean
  onToggleExpanded: () => void
  onMeasure: (height: number) => void
}) {
  const { t } = useTranslation()
  const [busy, setBusy] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const [canExpand, setCanExpand] = useState(false)
  const textRef = useRef<HTMLParagraphElement>(null)
  useLayoutEffect(() => {
    const text = textRef.current
    if (!text || expanded) return
    const measure = () => {
      if (text.offsetHeight === 0) return
      onMeasure(text.offsetHeight)
      setCanExpand(text.offsetHeight > REVIEW_BODY_MAX_HEIGHT)
    }
    measure()
    if (typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(measure)
    observer.observe(text)
    return () => observer.disconnect()
  }, [expanded, onMeasure, offer.text])

  async function resolve(apply: boolean) {
    if (busy || (apply && offer.selectionApplied)) return
    setBusy(true)
    setProblem(null)
    try {
      await invoke('resolve_translation_preview', {
        id: offer.selectionSession,
        apply,
      })
    } catch (error) {
      // The review stays open with its text, so Apply can be pressed again.
      setProblem(
        t(
          error === 'translation_selection_changed'
            ? 'translate.selectionChanged'
            : 'capsule.errors.output_failed',
        ),
      )
    } finally {
      setBusy(false)
    }
  }
  const original = offer.sourceText?.replace(/\s+/g, ' ').trim()
  const resultLabel = offer.targetLang
    ? targetLanguageLabel(offer.targetLang, t)
    : t('translate.replacement')

  return (
    <section
      className="pill-translation-review"
      aria-label={resultLabel}
      onPointerDown={(e) => e.stopPropagation()}
      onPointerUp={(e) => e.stopPropagation()}
      onMouseDown={(e) => {
        if (e.target instanceof Element && e.target.closest('button')) e.preventDefault()
      }}
      onContextMenu={(e) => {
        e.preventDefault()
        e.stopPropagation()
      }}
    >
      <header className="pill-translation-header">
        <span className="ask-glass-question" title={original}>
          {original ? (
            <>
              {t('translate.original')}; <b>{original}</b>
            </>
          ) : (
            resultLabel
          )}
        </span>
        <button
          type="button"
          disabled={busy}
          aria-label={t(offer.selectionApplied ? 'common.close' : 'common.cancel')}
          title={t('askPanel.close')}
          className="ask-glass-close"
          onClick={() => void resolve(false)}
        >
          <X size={13} aria-hidden="true" />
        </button>
      </header>
      <div className="pill-translation-body">
        <p ref={textRef} className="pill-translation-text" lang={offer.targetLang ?? undefined}>
          {offer.text}
        </p>
      </div>
      <footer className="pill-translation-footer">
        {problem ? (
          <span className="pill-translation-problem" role="alert">
            {problem}
          </span>
        ) : (
          <span className="ask-glass-hint">
            <KeyCap name="Escape" className="" /> {t('askPanel.escToClose')}
          </span>
        )}
        {(canExpand || expanded) && (
          <button
            className="ask-glass-close"
            type="button"
            aria-expanded={expanded}
            aria-label={t(expanded ? 'translate.collapsePreview' : 'translate.expandPreview')}
            title={t(expanded ? 'translate.collapsePreview' : 'translate.expandPreview')}
            onClick={onToggleExpanded}
          >
            {expanded ? (
              <Minimize2 size={13} aria-hidden="true" />
            ) : (
              <Maximize2 size={13} aria-hidden="true" />
            )}
          </button>
        )}
        {offer.selectionApplied ? (
          <span
            className="inline-flex items-center gap-1 px-2 text-[11px] text-white/90"
            role="status"
          >
            <Check size={12} aria-hidden="true" /> {t('capsule.replaced')}
          </span>
        ) : (
          <button
            className="pill-copy-button"
            type="button"
            disabled={busy}
            onClick={() => void resolve(true)}
          >
            {t('translate.apply')}
          </button>
        )}
      </footer>
    </section>
  )
}

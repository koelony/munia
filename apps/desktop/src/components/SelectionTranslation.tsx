import { useId, useLayoutEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { invoke } from '@tauri-apps/api/core'
import { Check, Copy, Maximize2, Minimize2, RotateCcw, X } from 'lucide-react'
import type { ApplyProblem, CopyOffer } from '../stores/appStore'
import { targetLanguageLabel } from '../lib/constants'
import { copyOfferToClipboard } from '../lib/tauri'
import { REVIEW_BODY_MAX_HEIGHT } from '../hooks/useCapsuleResize'
import { KeyCap } from './ui/KeyCap'

/** After these the same Apply can still work, so the card offers it again next to Copy. */
const RETRYABLE: ApplyProblem[] = ['selectionChanged', 'otherWindow', 'failed']

/**
 * The review of a replacement for highlighted text. Apply puts it in place of the highlight. When
 * that cannot be done the card says why and the same button copies the result instead, so the
 * clipboard changes only when the user asks.
 */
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
  const [busy, setBusy] = useState<'apply' | 'copy' | 'close' | null>(null)
  const [problem, setProblem] = useState<ApplyProblem | null>(offer.applyProblem ?? null)
  const [copy, setCopy] = useState<'copied' | 'failed' | null>(null)
  const [canExpand, setCanExpand] = useState(false)
  const messageId = useId()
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

  /** Runs one action at a time; the buttons ignore presses meanwhile. */
  async function run(
    name: NonNullable<typeof busy>,
    action: () => Promise<void>,
    failed: (error: unknown) => void,
  ) {
    if (busy) return
    setBusy(name)
    try {
      await action()
    } catch (error) {
      failed(error)
    } finally {
      setBusy(null)
    }
  }

  function apply() {
    return run(
      'apply',
      async () => {
        setCopy(null)
        await invoke('resolve_translation_preview', { id: offer.selectionSession, apply: true })
        setProblem(null)
      },
      // After Escape or a new run the card is already closing.
      (error) => error !== 'expired' && setProblem(error as ApplyProblem),
    )
  }

  function copyResult() {
    return run(
      'copy',
      async () => {
        await copyOfferToClipboard()
        setCopy('copied')
      },
      () => setCopy('failed'),
    )
  }

  function close() {
    return run(
      'close',
      () => invoke('resolve_translation_preview', { id: offer.selectionSession, apply: false }),
      (error) => console.error('Failed to close the review:', error),
    )
  }

  const copied = copy === 'copied'
  // Gone while Munia works, so a screen reader hears it again when the same thing fails twice.
  const message =
    busy === 'apply' || busy === 'copy'
      ? null
      : copy === 'failed'
        ? t('translate.copyFailed')
        : problem && !copied
          ? t(`translate.applyProblem.${problem}`)
          : null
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
          disabled={busy !== null}
          aria-label={t(offer.selectionApplied ? 'common.close' : 'common.cancel')}
          title={t('askPanel.close')}
          className="ask-glass-close"
          onClick={() => void close()}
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
        {message ? (
          <span id={messageId} className="pill-translation-problem" role="alert">
            {message}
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
          <>
            {problem && RETRYABLE.includes(problem) && (
              <button
                className="ask-glass-close"
                type="button"
                aria-disabled={busy !== null}
                aria-label={t('askPanel.tryReplacingAgain')}
                title={t('askPanel.tryReplacingAgain')}
                onClick={() => void apply()}
              >
                <RotateCcw size={13} aria-hidden="true" />
              </button>
            )}
            {/* One button for both actions, so keyboard focus stays on it when Apply becomes Copy.
                Hence `aria-disabled`: a disabled button would lose the focus while it works. */}
            <button
              className={`pill-copy-button ${copied ? 'pill-copy-button-done' : ''}`}
              type="button"
              aria-disabled={busy !== null}
              aria-label={problem ? t(copied ? 'capsule.copied' : 'capsule.copyResult') : undefined}
              aria-describedby={message ? messageId : undefined}
              onKeyDown={(e) => {
                // Holding Enter on Apply must not go on to press Copy.
                if (e.repeat) e.preventDefault()
              }}
              onClick={(e) => {
                if (!problem) void apply()
                // The second half of a double click on Apply must not copy either.
                else if (e.detail < 2) void copyResult()
              }}
            >
              {problem ? (
                <span key={copied ? 'copied' : 'copy'} className="pill-copy-label">
                  {copied ? (
                    <Check size={12} aria-hidden="true" />
                  ) : (
                    <Copy size={12} aria-hidden="true" />
                  )}
                  {t(copied ? 'capsule.copied' : 'capsule.copy')}
                </span>
              ) : (
                t('translate.apply')
              )}
            </button>
            <span className="sr-only" role="status">
              {copied ? t('capsule.copied') : ''}
            </span>
          </>
        )}
      </footer>
    </section>
  )
}

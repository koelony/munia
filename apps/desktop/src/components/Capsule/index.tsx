import { useRef, useCallback, useEffect, useLayoutEffect, useState } from 'react'
import { AnimatePresence, motion, useReducedMotion } from 'framer-motion'
import {
  isWindowsPlatform,
  useAppStore,
  type CopyOffer,
  type PipelineState,
  type PipelineErrorAction,
} from '../../stores/appStore'
import { isMacPlatform } from '../../lib/accessibility'
import { useHoldPreview } from '../../hooks/useHoldPreview'
import { useRecording } from '../../hooks/useRecording'
import {
  CAPSULE_WINDOW_PADDING,
  getCapsuleState,
  getCapsuleVisibility,
  getPillSize,
  useCapsuleResize,
  type CapsuleSize,
} from '../../hooks/useCapsuleResize'
import { SelectionTranslation } from '../SelectionTranslation'
import {
  dismissCopyOffer,
  setCapsuleErrorVisible,
  setCopyPillHitRect,
  stopAskFlow,
} from '../../lib/tauri'
import { CapsulePreparing } from './CapsulePreparing'
import { CapsuleRecording } from './CapsuleRecording'
import { CapsuleProcessing } from './CapsuleProcessing'
import { CapsulePolishing } from './CapsulePolishing'
import { CapsuleDone, CapsulePasting } from './CapsuleComplete'
import { CapsuleError } from './CapsuleError'
import { CapsuleContextMenu } from './CapsuleContextMenu'
import { CapsuleAskRecording } from './CapsuleAskRecording'
import { CapsuleAskThinking } from './CapsuleAskThinking'
import { CapsuleAurora, type AuroraMode } from './CapsuleAurora'
import { CapsuleCopy } from './CapsuleCopy'
import { CapsuleNudge } from './CapsuleNudge'
import { useTranslatePill } from './translatePill'

const DRAG_THRESHOLD = 5
/** How long the done flash stays before the pill hides. */
const DONE_FLASH_MS = 500
/**
 * Plan `quiet-no-speech`: how long the calm fade stays after a run that heard no speech before
 * the pill hides.
 */
export const QUIET_MS = 620
/**
 * Plan `copy-when-no-field` content change: the old content fades out, then the new one fades in.
 * They never overlap: both sit in the same place, so two labels fading at once ("Pasting" over
 * "Done") read as a smudge.
 */
const EASE = [0.2, 0, 0, 1] as const
const CONTENT_EXIT = { duration: 0.1, ease: 'easeIn' as const }
const CONTENT_ENTER = { duration: 0.2, delay: CONTENT_EXIT.duration, ease: EASE }
/** The aurora light fades in quickly and out slowly instead of cutting. */
const AURORA_FADE_IN = { duration: 0.15, ease: 'easeOut' as const }
const AURORA_FADE_OUT = { duration: 0.3, ease: 'easeOut' as const }
/**
 * Plan `quiet-no-speech`: during the calm fade the light that was showing turns grey (no
 * saturation, a little brighter) over 0.3 s and fades to a faint trace over 0.42 s. The trace
 * leaves with the pill.
 */
const AURORA_DRAIN = {
  opacity: 0.2,
  filter: 'saturate(0) brightness(1.35)',
  transition: {
    opacity: { duration: 0.42, ease: 'linear' as const },
    filter: { duration: 0.3, ease: 'linear' as const },
  },
}

/** A distinct key per Copy offer, so a new offer starts with a fresh Copy pill. */
const offerKeys = new WeakMap<CopyOffer, number>()
let nextOfferKey = 1
function offerKey(offer: CopyOffer): number {
  let key = offerKeys.get(offer)
  if (key === undefined) {
    key = nextOfferKey++
    offerKeys.set(offer, key)
  }
  return key
}

/**
 * What the pill last showed while visible; kept while it slides away (plan `copy-when-no-field`).
 */
interface ShownPill {
  state: string
  size: CapsuleSize
  error: string | null
  errorAction: PipelineErrorAction | null
  copyOffer: CopyOffer | null
  /** Plan `quiet-no-speech`: during the calm fade, the light shown just before it, which drains. */
  drainFrom: AuroraMode | null
}

function auroraModeFor(capsuleState: string): AuroraMode | null {
  switch (capsuleState) {
    case 'recording':
    case 'ask_recording':
      return 'listening'
    case 'transcribing':
    case 'polishing':
    case 'outputting':
    case 'ask_thinking':
      return 'working'
    case 'done':
      return 'done'
    default:
      return null
  }
}

/** One light inside the pill; `draining` lights turn grey and fade (plan `quiet-no-speech`). */
interface AuroraLayer {
  mode: AuroraMode
  draining: boolean
}

/**
 * The lights for what the pill shows. The calm fade (plan `quiet-no-speech`) keeps the light
 * shown before it (`drainFrom`: the sweep, or the glow when a recording ended with no speech),
 * drains that to grey and adds a soft grey flash on top. With reduced motion it has no light, so
 * the old light just fades like at any other change.
 */
function auroraLayersFor(
  capsuleState: string,
  drainFrom: AuroraMode | null,
  reducedMotion: boolean,
): AuroraLayer[] {
  if (capsuleState !== 'quiet') {
    const mode = auroraModeFor(capsuleState)
    return mode ? [{ mode, draining: false }] : []
  }
  if (reducedMotion) return []
  const flash: AuroraLayer = { mode: 'quiet', draining: false }
  return drainFrom ? [{ mode: drainFrom, draining: true }, flash] : [flash]
}

/**
 * Plan `quiet-no-speech`: the calm fade ends `QUIET_MS` after it started, so the pill hides; a
 * new run ends it sooner (`useTauriEvents`). Like the end of an error, it then clears what the
 * finished recording left in the store.
 */
function useQuietFadeTimer(quietFade: boolean) {
  useEffect(() => {
    if (!quietFade) return
    const timer = setTimeout(() => {
      const { setQuietFade, resetRecording, pipelineState } = useAppStore.getState()
      setQuietFade(false)
      // A new run may have started meanwhile; leave its recording state alone.
      if (pipelineState === 'idle') resetRecording()
    }, QUIET_MS)
    return () => clearTimeout(timer)
  }, [quietFade])
}

/** States after which reaching idle means the run produced its result. */
const RESULT_STATES = new Set<string>(['transcribing', 'polishing', 'outputting'])

/**
 * True for a moment after a run finished (transcribing, polishing or pasting -> idle without an
 * error), so the pill can show its done flash before it hides. Streaming output can go straight
 * from polishing to idle, so any of those states counts. The first idle render already returns
 * true (from the previous state), so the idle icon never flashes before the done state.
 */
function useDoneFlash(pipelineState: PipelineState, hasError: boolean): boolean {
  const [flash, setFlash] = useState(false)
  const previous = useRef(pipelineState)
  // Only runs that inserted text flash "done"; a cancelled run just hides.
  const lastInsertResult = useAppStore((s) => s.lastInsertResult)
  const inserted = useRef(false)
  const seenInsert = useRef(lastInsertResult)
  if (lastInsertResult !== seenInsert.current) {
    seenInsert.current = lastInsertResult
    inserted.current = lastInsertResult !== null
  }
  if (pipelineState === 'preparing' || pipelineState === 'recording') inserted.current = false
  const finishingNow =
    pipelineState === 'idle' && !hasError && inserted.current && RESULT_STATES.has(previous.current)

  useEffect(() => {
    const finishedPaste =
      RESULT_STATES.has(previous.current) && pipelineState === 'idle' && inserted.current
    previous.current = pipelineState
    if (pipelineState !== 'idle' || hasError) {
      setFlash(false)
      return
    }
    if (!finishedPaste) return
    setFlash(true)
    const timer = setTimeout(() => setFlash(false), DONE_FLASH_MS)
    return () => clearTimeout(timer)
  }, [pipelineState, hasError])

  return flash || finishingNow
}

export function Capsule() {
  const pipelineState = useAppStore((s) => s.pipelineState)
  const pipelineError = useAppStore((s) => s.pipelineError)
  const contextMenuOpen = useAppStore((s) => s.contextMenuOpen)
  const setContextMenuOpen = useAppStore((s) => s.setContextMenuOpen)
  const contextMenuReady = useAppStore((s) => s.contextMenuReady)
  const setContextMenuReady = useAppStore((s) => s.setContextMenuReady)
  const activeVoiceMode = useAppStore((s) => s.activeVoiceMode)
  const errorAction = useAppStore((s) => s.pipelineErrorAction)
  const translatePill = useTranslatePill()
  const capsuleExpanded = useAppStore((s) => s.capsuleExpanded)
  const copyOffer = useAppStore((s) => s.copyOffer)
  const setCopyOffer = useAppStore((s) => s.setCopyOffer)
  const typingNudge = useAppStore((s) => s.typingNudge)
  const setTypingNudge = useAppStore((s) => s.setTypingNudge)
  const quietFade = useAppStore((s) => s.quietFade)
  // Plan `hands-free-mode`: a hands-free request that will be typed looks like Dictate (no Ask
  // icon, no "About …" chip).
  const handsFreeTyping = useAppStore((s) => s.askHandsFreeAction === 'dictate')
  const askSelectionPreview = useAppStore((s) => (handsFreeTyping ? null : s.askSelectionPreview))
  const lastInsertStatus = useAppStore((s) => s.lastInsertResult?.status ?? null)
  const { stopRecording, isRecording } = useRecording()
  const reducedMotion = useReducedMotion()

  const dragStart = useRef<{ x: number; y: number } | null>(null)
  const isDragging = useRef(false)

  const rootRef = useRef<HTMLDivElement>(null)
  const shellRef = useRef<HTMLDivElement>(null)

  const hasError = pipelineError !== null
  const doneFlash = useDoneFlash(pipelineState, hasError)
  useQuietFadeTimer(quietFade)
  const session = copyOffer?.selectionSession
  const [review, setReview] = useState({ session, expanded: false, textHeight: 0 })
  if (review.session !== session) {
    setReview({ session, expanded: false, textHeight: 0 })
  }
  const hold = useHoldPreview()
  const layoutSize = useCapsuleResize(doneFlash, rootRef, review, !!hold)
  const measureReview = useCallback((textHeight: number) => {
    setReview((current) =>
      current.textHeight === textHeight ? current : { ...current, textHeight },
    )
  }, [])
  const toggleReview = useCallback(() => {
    setReview((current) => ({ ...current, expanded: !current.expanded }))
  }, [])
  const askSearching = useAppStore((s) => s.askSearched)
  const askSearchingNow = useAppStore((s) => s.askStage === 'searching')

  const liveState = getCapsuleState(
    pipelineState,
    hasError,
    doneFlash,
    copyOffer !== null,
    typingNudge,
    quietFade,
    copyOffer?.selectionSession !== undefined,
  )
  // Ask's thinking state while it searches the web has the wider pill, as the window does.
  const liveSize =
    (liveState === 'copy' && session !== undefined) || (liveState === 'recording' && hold)
      ? layoutSize
      : getPillSize(
          liveState === 'ask_thinking' && askSearching ? 'ask_searching' : liveState,
          activeVoiceMode,
          errorAction,
          translatePill,
          copyOffer,
          askSelectionPreview !== null,
        )
  // Plan `ask-panel-above-pill`: an Ask edit that replaced the highlight flashes "Replaced".
  const replacedSelection = askSelectionPreview !== null && lastInsertStatus === 'inserted'
  const visible = getCapsuleVisibility({
    contextMenuOpen,
    capsuleExpanded,
    hasError,
    pipelineState,
    doneFlash,
    copyPill: copyOffer !== null,
    typingNudge,
    quietFade,
  })

  // While visible the pill shows the live state. While it hides it keeps what it last showed,
  // so it slides away as it was instead of shrinking to the idle dot.
  const errorVisible = visible && liveState === 'error'
  useEffect(() => {
    if (isWindowsPlatform() || isMacPlatform()) {
      void setCapsuleErrorVisible(errorVisible).catch(console.error)
    }
  }, [errorVisible])

  const shown = useRef<ShownPill>({
    state: liveState,
    size: liveSize,
    error: pipelineError,
    errorAction,
    copyOffer,
    drainFrom: null,
  })
  if (visible) {
    const before = shown.current
    shown.current = {
      state: liveState,
      size: liveSize,
      error: pipelineError,
      errorAction,
      copyOffer,
      drainFrom:
        liveState !== 'quiet'
          ? null
          : before.state === 'quiet'
            ? before.drainFrom
            : auroraModeFor(before.state),
    }
  }
  const capsuleState = shown.current.state
  const capsuleShellSize = shown.current.size
  const showingReview =
    capsuleState === 'copy' && shown.current.copyOffer?.selectionSession !== undefined
  useLayoutEffect(() => {
    const shell = shellRef.current
    const root = rootRef.current
    if (!visible || !showingReview || !shell || !root || typeof ResizeObserver === 'undefined') {
      return
    }
    let last = ''
    const report = () => {
      const { x, y, width, height } = shell.getBoundingClientRect()
      const rect = [x, y, width, height].map(Math.round) as [number, number, number, number]
      const key = rect.join(',')
      if (key === last) return
      last = key
      void setCopyPillHitRect(rect).catch(() => {})
    }
    const observer = new ResizeObserver(report)
    observer.observe(shell)
    observer.observe(root)
    report()
    return () => {
      observer.disconnect()
      void setCopyPillHitRect(null).catch(() => {})
    }
  }, [visible, showingReview])
  const auroraLayers = visible
    ? auroraLayersFor(capsuleState, shown.current.drainFrom, reducedMotion === true)
    : []

  // The render that shows the pill again takes the new size at once; later changes animate. The
  // calm fade (plan `quiet-no-speech`) always narrows from the pill just shown: an Ask run goes
  // idle a moment before it reports no speech, which only starts the hide.
  const committedVisible = useRef(visible)
  const appearing = visible && !committedVisible.current && capsuleState !== 'quiet'
  useEffect(() => {
    committedVisible.current = visible
  }, [visible])

  // Any new run (Ask too) closes the Copy pill.
  useEffect(() => {
    const offer = useAppStore.getState().copyOffer
    if (pipelineState === 'idle' || !offer) return
    // Rust owns selection review lifetime, including dismissal at the start of a run.
    if (offer.selectionSession !== undefined) return
    setCopyOffer(null)
    dismissCopyOffer().catch(() => {})
  }, [pipelineState, setCopyOffer])

  // Plan `typing-speed-and-nudge`: a new run closes the typing nudge too.
  useEffect(() => {
    if (pipelineState === 'idle' || !useAppStore.getState().typingNudge) return
    setTypingNudge(false)
  }, [pipelineState, setTypingNudge])

  const handlePointerDown = useCallback((e: React.PointerEvent) => {
    if (e.button !== 0) return
    dragStart.current = { x: e.clientX, y: e.clientY }
    isDragging.current = false
  }, [])

  const handlePointerMove = useCallback((e: React.PointerEvent) => {
    if (!dragStart.current || isDragging.current) return
    const dx = e.clientX - dragStart.current.x
    const dy = e.clientY - dragStart.current.y
    if (Math.abs(dx) > DRAG_THRESHOLD || Math.abs(dy) > DRAG_THRESHOLD) {
      isDragging.current = true
      dragStart.current = null
      import('@tauri-apps/api/window')
        .then(({ getCurrentWindow }) => {
          getCurrentWindow()
            .startDragging()
            .catch(() => {})
        })
        .catch(() => {})
    }
  }, [])

  const handlePointerUp = useCallback(
    (e: React.PointerEvent) => {
      if (e.button !== 0) return
      if (isDragging.current) {
        isDragging.current = false
        dragStart.current = null
        return
      }
      dragStart.current = null

      if (pipelineState === 'ask_recording') {
        void stopAskFlow().catch((error) => {
          console.error('Failed to stop Ask flow:', error)
        })
      } else if (isRecording && !hold) {
        stopRecording()
      }
    },
    [hold, isRecording, pipelineState, stopRecording],
  )

  const handleContextMenu = (e: React.MouseEvent) => {
    e.preventDefault()
    if (!contextMenuOpen) {
      setContextMenuOpen(true)
    }
  }

  const handleCloseMenu = () => {
    setContextMenuReady(false)
    setContextMenuOpen(false)
  }

  return (
    <div
      ref={rootRef}
      className={`relative flex h-full w-full justify-center ${showingReview ? 'items-end' : 'items-center'}`}
      style={{
        background: 'transparent',
        paddingBottom: showingReview ? CAPSULE_WINDOW_PADDING : undefined,
      }}
      onContextMenu={handleContextMenu}
    >
      {/* Persistent outer shell — the dark glass pill. Its width, height and corners animate
          with CSS (`.pill` in globals.css); hiding slides it down and fades it (`.pill-gone`).
          The root centres the shell horizontally and aligns reviews to the bottom inset,
          so their animated height changes grow upward inside the larger native frame. */}
      <div
        ref={shellRef}
        className={`pill rounded-full pointer-events-auto shrink-0 ${
          capsuleState === 'error' ? 'pill-error' : ''
        } ${capsuleState === 'nudge' ? 'pill-nudge' : ''} ${capsuleState === 'quiet' ? 'pill-quiet' : ''} ${visible ? '' : 'pill-gone'} ${appearing ? 'pill-size-instant' : ''}`}
        style={{
          ...capsuleShellSize,
          borderRadius: showingReview ? 16 : capsuleShellSize.height / 2,
        }}
        data-testid="capsule-shell"
        data-visible={visible}
        onPointerDown={handlePointerDown}
        onPointerMove={handlePointerMove}
        onPointerUp={handlePointerUp}
      >
        {/* The lights, keyed by mode: during the calm fade the light shown before stays the same
            element and drains to grey (plan `quiet-no-speech`). */}
        <AnimatePresence initial={false}>
          {auroraLayers.map(({ mode, draining }) => (
            <motion.div
              key={mode}
              className="absolute inset-0"
              style={{ borderRadius: 'inherit' }}
              initial={{ opacity: 0 }}
              animate={
                draining
                  ? AURORA_DRAIN
                  : {
                      opacity: 1,
                      filter: 'none',
                      // The flashes draw their own fade (CSS), so they start at full strength.
                      transition:
                        mode === 'done' || mode === 'quiet' ? { duration: 0 } : AURORA_FADE_IN,
                    }
              }
              exit={{ opacity: 0, transition: AURORA_FADE_OUT }}
            >
              <CapsuleAurora mode={mode} draining={draining} />
            </motion.div>
          ))}
        </AnimatePresence>
        <AnimatePresence mode="sync" initial={false}>
          <motion.div
            key={
              // Plan `ask-web-search`: "Thinking" and "Searching the web…" cross-fade like
              // any other change; swapping the label in place cut it short for a frame.
              capsuleState === 'ask_thinking' && askSearchingNow ? 'ask_searching' : capsuleState
            }
            className="absolute inset-0"
            initial={reducedMotion ? { opacity: 0 } : { opacity: 0, filter: 'blur(3px)', y: 2 }}
            animate={{
              opacity: 1,
              filter: 'blur(0px)',
              y: 0,
              transition: reducedMotion ? { duration: 0.15 } : CONTENT_ENTER,
            }}
            exit={{
              opacity: 0,
              ...(reducedMotion ? {} : { filter: 'blur(3px)' }),
              transition: CONTENT_EXIT,
            }}
          >
            {capsuleState === 'preparing' && <CapsulePreparing />}
            {capsuleState === 'recording' && <CapsuleRecording active={visible} hold={hold} />}
            {capsuleState === 'transcribing' && <CapsuleProcessing />}
            {capsuleState === 'polishing' && <CapsulePolishing />}
            {capsuleState === 'outputting' && <CapsulePasting />}
            {capsuleState === 'done' && <CapsuleDone replaced={replacedSelection} />}
            {capsuleState === 'ask_recording' &&
              (handsFreeTyping ? (
                <CapsuleRecording handsFree active={visible} />
              ) : (
                <CapsuleAskRecording selectionPreview={askSelectionPreview} active={visible} />
              ))}
            {capsuleState === 'ask_thinking' &&
              (handsFreeTyping ? (
                <CapsuleProcessing cancellable={false} />
              ) : (
                <CapsuleAskThinking searching={askSearchingNow} />
              ))}
            {capsuleState === 'error' && (
              <CapsuleError message={shown.current.error} lastAction={shown.current.errorAction} />
            )}
            {/* 'quiet' (plan `quiet-no-speech`) shows no content: no text and no icon. */}
            {capsuleState === 'nudge' && <CapsuleNudge active={visible} />}
            {capsuleState === 'copy' &&
              shown.current.copyOffer &&
              (shown.current.copyOffer.selectionSession !== undefined ? (
                <SelectionTranslation
                  key={shown.current.copyOffer.selectionSession}
                  offer={shown.current.copyOffer}
                  expanded={review.expanded}
                  onToggleExpanded={toggleReview}
                  onMeasure={measureReview}
                />
              ) : (
                <CapsuleCopy
                  key={offerKey(shown.current.copyOffer)}
                  offer={shown.current.copyOffer}
                  active={visible}
                />
              ))}
          </motion.div>
        </AnimatePresence>
      </div>

      {/* Context menu appears to the right of capsule. Its bottom lines up with the pill's
          bottom and it grows upwards: the pill sits just above the screen's bottom edge, so a
          menu centred on it would run off the screen. */}
      {contextMenuOpen && contextMenuReady && (
        <div
          className="absolute"
          style={{
            // 4 pt left of the centred shell's left edge, as it was beside the left-anchored pill.
            left: `calc(50% - ${capsuleShellSize.width / 2 + 4}px)`,
            bottom: `calc(50% - ${capsuleShellSize.height / 2}px)`,
          }}
        >
          <CapsuleContextMenu onClose={handleCloseMenu} />
        </div>
      )}
    </div>
  )
}

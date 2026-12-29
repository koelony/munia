import { useEffect, useRef, useState, type RefObject } from 'react'
import {
  isWindowsPlatform,
  useAppStore,
  type CopyOffer,
  type PipelineState,
  type VoiceMode,
  type PipelineErrorAction,
} from '../stores/appStore'
import { NAME_MAX_WIDTH, useTranslatePill } from '../components/Capsule/translatePill'
import { WAVEFORM_BARS } from '../lib/waveform'
import {
  reportCapsuleVisibility,
  reportCapsuleShowFailure,
  setCapsuleFrame,
  setOverlayVisible,
} from '../lib/tauri'

export interface CapsuleSize {
  width: number
  height: number
}

// Pill sizes from plan `translate-pill-and-keys` (pill.md). Every state is 32 pt high (plan
// `compact-pill`: 10.5 pt labels, a 13 pt waveform); the widths are unchanged. The window adds
// 12 pt of padding on each side.

/** Height of every pill state. */
export const PILL_HEIGHT = 32

/** Dictate recording: red dot, 18-bar waveform and cancel button. */
export const DICTATION_RECORDING_SIZE: CapsuleSize = { width: 160, height: PILL_HEIGHT }
/** Ask recording: Ask icon, waveform and cancel button. */
export const ASK_RECORDING_SIZE: CapsuleSize = { width: 160, height: PILL_HEIGHT }
/**
 * Plan `ask-panel-above-pill`: Ask recording with highlighted text, which adds the "About …"
 * chip (at most 150 pt, after an 8 pt gap).
 */
export const ASK_RECORDING_WITH_SELECTION_SIZE: CapsuleSize = {
  width: 320,
  height: PILL_HEIGHT,
}

/** Size of each language dot and the space between dots. */
const LANGUAGE_DOT = 5
const LANGUAGE_DOT_GAP = 4
/**
 * The fixed parts of a recording pill: 14 pt left padding, 8 pt dot, the waveform (2 pt bars
 * 2 pt apart), 20 pt cancel button, 12 pt right padding and the 8 pt gaps between them.
 */
const RECORDING_FIXED_WIDTH = 14 + 8 + 8 + (WAVEFORM_BARS * 4 - 2) + 8 + 20 + 12
/** A little air before the cancel button, as the Dictate pill has. */
const TRANSLATE_SLACK = 8

/** What the Translate recording pill's width depends on (plan `translate-pill-and-keys`). */
export interface TranslatePillMetrics {
  /** Natural width of the active language's name; null when no language is chosen. */
  nameWidth: number | null
  /** Number of language dots (0 with fewer than two languages). */
  dots: number
}

export const NO_TRANSLATE_LANGUAGE: TranslatePillMetrics = { nameWidth: null, dots: 0 }

/**
 * The Translate recording pill: the fixed parts, plus the name (at most `NAME_MAX_WIDTH`) and
 * the dots, each after an 8 pt gap. Never narrower than the Dictate pill.
 */
export function translateRecordingSize({ nameWidth, dots }: TranslatePillMetrics): CapsuleSize {
  let width = RECORDING_FIXED_WIDTH + TRANSLATE_SLACK
  if (nameWidth !== null) width += Math.min(Math.ceil(nameWidth), NAME_MAX_WIDTH) + 8
  if (dots > 0) width += dots * LANGUAGE_DOT + (dots - 1) * LANGUAGE_DOT_GAP + 8
  // An even width keeps the centred pill on whole points (half a point is one physical pixel
  // sideways on a Retina screen, each time the name changes).
  width += width % 2
  return { width: Math.max(DICTATION_RECORDING_SIZE.width, width), height: PILL_HEIGHT }
}
/**
 * Working states (preparing, transcribing, polishing, pasting, Ask thinking) and the done
 * flash: a short label over the aurora sweep.
 */
export const WORKING_PILL_SIZE: CapsuleSize = { width: 140, height: PILL_HEIGHT }
/**
 * Plan `ask-web-search`: Ask's "Searching the web…" is longer than the other working labels
 * ("Transcribing", "Thinking"), so the pill is wider while Ask searches.
 */
export const ASK_SEARCHING_PILL_SIZE: CapsuleSize = { width: 176, height: PILL_HEIGHT }
/**
 * Plan `quiet-no-speech`: the calm fade after a run that heard no speech. No content, a little
 * narrower than the working pill it follows.
 */
export const QUIET_PILL_SIZE: CapsuleSize = { width: 104, height: PILL_HEIGHT }
/** An error message (icon and one line). */
export const ERROR_PILL_SIZE: CapsuleSize = { width: 224, height: PILL_HEIGHT }
/**
 * A message that tells the user what to do: a setup message ("Set up speech recognition first")
 * with its "Set up" button, or the longer "The microphone isn't responding. Restart Munia.".
 */
export const SETUP_ERROR_SIZE: CapsuleSize = { width: 320, height: PILL_HEIGHT }
/** The used-up Cloud words message: two larger lines and its "Upgrade" button. */
export const QUOTA_ERROR_SIZE: CapsuleSize = { width: 440, height: 52 }
/**
 * Plan `copy-when-no-field`: the Copy pill (language tag, one-line preview, Copy button) for a
 * short result.
 */
export const COPY_PILL_SHORT_SIZE: CapsuleSize = { width: 308, height: PILL_HEIGHT }
/** The Copy pill for a longer result; its preview ends with an ellipsis. */
export const COPY_PILL_SIZE: CapsuleSize = { width: 368, height: PILL_HEIGHT }
/**
 * Plan `typing-speed-and-nudge`: the typing nudge (icon, one sentence with the Dictate key,
 * "Don't show again" and ✕).
 */
export const NUDGE_PILL_SIZE: CapsuleSize = { width: 440, height: PILL_HEIGHT }
const IDLE_SIZE: CapsuleSize = { width: PILL_HEIGHT, height: PILL_HEIGHT }

/** Up to this visual length (CJK characters count double) a result fits the short Copy pill. */
const COPY_PILL_SHORT_TEXT = 34

/** Rough visual length of `text`: wide (CJK, Hangul, fullwidth) characters count as two. */
function visualLength(text: string, limit = COPY_PILL_SHORT_TEXT * 2): number {
  let length = 0
  for (const char of text) {
    length += (char.codePointAt(0) ?? 0) >= 0x2e80 ? 2 : 1
    if (length > limit) break
  }
  return length
}

/** The Copy pill's size: short results get the narrower pill (the language tag takes room too). */
export function copyPillSize(offer: CopyOffer | null): CapsuleSize {
  if (offer?.selectionSession !== undefined) {
    const lines = offer.text
      .split(/\r?\n/, 5)
      .reduce((count, line) => count + Math.max(1, Math.ceil(visualLength(line, 250) / 55)), 0)
    return selectionReviewSize(lines * REVIEW_LINE_HEIGHT, false, null)
  }
  if (!offer) return COPY_PILL_SIZE
  const tag = offer.targetLang ? 4 : 0
  return visualLength(offer.text.trim()) + tag <= COPY_PILL_SHORT_TEXT
    ? COPY_PILL_SHORT_SIZE
    : COPY_PILL_SIZE
}

/**
 * Plan `copy-when-no-field` transitions. The pill's width, height and corners animate for
 * `PILL_RESIZE_MS`
 * (CSS on `.pill`); hiding slides it down and fades it for `PILL_HIDE_MS`. The window grows at
 * once and shrinks only after the pill has animated narrower, so nothing is clipped.
 */
export const PILL_RESIZE_MS = 280
export const PILL_HIDE_MS = 220
/** The calm fade's slower shrink (`.pill-quiet` in globals.css, plan `quiet-no-speech`). */
export const PILL_QUIET_RESIZE_MS = 400
/** The window outlasts the hide animation by a frame or two, so its last frame is not cut. */
const PILL_HIDE_MARGIN_MS = 40

/**
 * The pill's own size (without the context menu or window padding) for a capsule state.
 * `capsuleState` is the pipeline state, `error`, `done` (the brief flash after pasting), `quiet`
 * (the calm fade after a run that heard no speech), `nudge` or `copy` (the Copy pill, sized by
 * `copyOffer`). `askWithSelection` widens the Ask pill for its highlight chip.
 */
export function getPillSize(
  capsuleState: string,
  activeVoiceMode: VoiceMode | null,
  errorAction: PipelineErrorAction | null,
  translate: TranslatePillMetrics,
  copyOffer: CopyOffer | null = null,
  askWithSelection = false,
): CapsuleSize {
  switch (capsuleState) {
    case 'copy':
      return copyPillSize(copyOffer)
    case 'nudge':
      return NUDGE_PILL_SIZE
    case 'error':
      if (errorAction === 'upgrade-cloud') return QUOTA_ERROR_SIZE
      return errorAction ? SETUP_ERROR_SIZE : ERROR_PILL_SIZE
    case 'quiet':
      return QUIET_PILL_SIZE
    case 'recording':
      if (activeVoiceMode !== 'translate') return DICTATION_RECORDING_SIZE
      return translateRecordingSize(translate)
    case 'ask_recording':
      return askWithSelection ? ASK_RECORDING_WITH_SELECTION_SIZE : ASK_RECORDING_SIZE
    case 'preparing':
    case 'transcribing':
    case 'polishing':
    case 'outputting':
    case 'ask_thinking':
    case 'done':
      return WORKING_PILL_SIZE
    case 'ask_searching':
      return ASK_SEARCHING_PILL_SIZE
    default:
      return IDLE_SIZE
  }
}

export interface CapsuleVisibilityInput {
  contextMenuOpen: boolean
  capsuleExpanded: boolean
  hasError: boolean
  pipelineState: PipelineState
  /** The brief done flash after pasting keeps the pill up a moment longer. */
  doneFlash?: boolean
  /** Plan `copy-when-no-field`: the Copy pill offers a result. */
  copyPill?: boolean
  /** Plan `typing-speed-and-nudge`: the typing nudge shows. */
  typingNudge?: boolean
  /** Plan `quiet-no-speech`: the calm fade after a run that heard no speech. */
  quietFade?: boolean
}

/** The idle capsule is always hidden; it shows only while working, or for an error or menu. */
export function getCapsuleVisibility({
  contextMenuOpen,
  capsuleExpanded,
  hasError,
  pipelineState,
  doneFlash = false,
  copyPill = false,
  typingNudge = false,
  quietFade = false,
}: CapsuleVisibilityInput): boolean {
  return (
    contextMenuOpen ||
    capsuleExpanded ||
    hasError ||
    doneFlash ||
    quietFade ||
    copyPill ||
    typingNudge ||
    pipelineState !== 'idle'
  )
}

/**
 * The state the pill shows: an error first, then the done flash, the calm fade (plan
 * `quiet-no-speech`), the Copy pill or the typing nudge once the pipeline is idle, else the
 * pipeline state. A live run always wins over the idle-only states, so a new run replaces them
 * at once.
 */
export function getCapsuleState(
  pipelineState: string,
  hasError: boolean,
  doneFlash: boolean,
  copyPill = false,
  typingNudge = false,
  quietFade = false,
  selectionReview = false,
): string {
  if (hasError) return 'error'
  if (selectionReview && (pipelineState === 'idle' || pipelineState === 'outputting')) return 'copy'
  if (doneFlash && pipelineState === 'idle') return 'done'
  if (quietFade && pipelineState === 'idle') return 'quiet'
  if (copyPill && pipelineState === 'idle') return 'copy'
  if (typingNudge && pipelineState === 'idle') return 'nudge'
  return pipelineState
}

export async function showCapsuleWindow(
  win: { show(): Promise<void>; isVisible(): Promise<boolean> },
  onWindows: boolean,
) {
  if (onWindows) {
    await setOverlayVisible('capsule', true).catch(() => win.show())
  } else {
    await win.show()
  }
  if (!(await win.isVisible())) throw new Error('Capsule still hidden')
}

export function getCapsuleFocusable(): boolean {
  return false
}

/**
 * Plan `pill-over-full-screen`: space between the pill's bottom edge and the bottom of the
 * screen's work area (the part the Dock does not cover). 16 pt, half the pill's height: the pill
 * reads as resting just above the Dock, or just above the screen's edge where there is no Dock (an external screen, an
 * auto-hidden Dock, a full-screen app), clear of the display's rounded corners, and its 6 pt
 * slide-down when hiding stays on screen. `PILL_BOTTOM_GAP` in `ask_panel.rs` matches.
 */
export const PILL_BOTTOM_GAP = 16
/** Transparent room the capsule window adds around the pill on each side. */
export const CAPSULE_WINDOW_PADDING = 12
/**
 * The capsule window keeps one width for every pill state (the widest pill, the nudge, plus its
 * padding); only the pill inside it changes width. Resizing the window as the pill changed made
 * macOS show one frame of the old picture at the new window position, so the whole pill jumped
 * sideways by half the change (recorded: 10 pt when Ask's pill narrowed for "Thinking", 18 pt
 * when it widened for "Searching the web…"). The empty part of the window is transparent; it
 * takes clicks only while the pill shows.
 */
export const CAPSULE_WINDOW_WIDTH = NUDGE_PILL_SIZE.width + 2 * CAPSULE_WINDOW_PADDING

/** The capsule window's width for a pill (or menu) of `contentWidth`. */
export function capsuleWindowWidth(contentWidth: number): number {
  return Math.max(CAPSULE_WINDOW_WIDTH, contentWidth + 2 * CAPSULE_WINDOW_PADDING)
}
interface MonitorGeometry {
  position: { x: number; y: number }
  size: { width: number; height: number }
  scaleFactor: number
  /**
   * The part of the screen not covered by the menu bar or the Dock (macOS `visibleFrame`), in
   * physical pixels at this monitor's scale. It equals the whole screen with an auto-hidden
   * Dock and in a full-screen Space. Missing: the whole screen is used.
   */
  workArea?: {
    position: { x: number; y: number }
    size: { width: number; height: number }
  }
}

interface LogicalRect {
  x: number
  y: number
  width: number
  height: number
}

/** Left edge and vertical centre of the capsule window, in global logical points. */
/** Where the pill sits on its screen: its centre, which stays fixed as it grows or shrinks. */
export interface CapsuleAnchor {
  centerX: number
  centerY: number
}

// Monitor geometry arrives in physical pixels scaled by that monitor's own factor,
// so each monitor converts with its own scaleFactor to land in one logical space.
export function monitorLogicalRect(monitor: MonitorGeometry): LogicalRect {
  const scale = monitor.scaleFactor || 1
  return {
    x: monitor.position.x / scale,
    y: monitor.position.y / scale,
    width: monitor.size.width / scale,
    height: monitor.size.height / scale,
  }
}

export function pickMonitorForPoint<T extends MonitorGeometry>(
  monitors: T[],
  point: { x: number; y: number },
): T | undefined {
  return monitors.find((monitor) => {
    const rect = monitorLogicalRect(monitor)
    return (
      point.x >= rect.x &&
      point.x < rect.x + rect.width &&
      point.y >= rect.y &&
      point.y < rect.y + rect.height
    )
  })
}

/** The monitor's work area in logical points, converted with the monitor's own scale factor. */
export function monitorWorkAreaRect(monitor: MonitorGeometry): LogicalRect {
  if (!monitor.workArea) return monitorLogicalRect(monitor)
  const scale = monitor.scaleFactor || 1
  const area = monitor.workArea
  return {
    x: area.position.x / scale,
    y: area.position.y / scale,
    width: area.size.width / scale,
    height: area.size.height / scale,
  }
}

/** Identifies a monitor by its logical rectangle (stable while the layout does not change). */
export function monitorKey(monitor: MonitorGeometry): string {
  const rect = monitorLogicalRect(monitor)
  return `${rect.x},${rect.y},${rect.width},${rect.height}`
}

/**
 * The cursor in global logical points. Tauri's `cursorPosition()` is scaled by the primary
 * monitor's factor, whatever monitor the cursor is on.
 */
export function cursorLogicalPoint(
  cursor: { x: number; y: number },
  primaryScale: number | undefined,
): { x: number; y: number } {
  const scale = primaryScale || 1
  return { x: cursor.x / scale, y: cursor.y / scale }
}

/**
 * While the pill is up it follows the cursor's screen. Returns the monitor to move to, or
 * `undefined` to stay: the cursor is still on the anchored monitor, or on no monitor at all
 * (for example in a gap between screens).
 */
export function pickFollowTarget<T extends MonitorGeometry>(
  monitors: T[],
  cursor: { x: number; y: number },
  anchoredMonitorKey: string | null,
): T | undefined {
  const target = pickMonitorForPoint(monitors, cursor)
  if (!target || monitorKey(target) === anchoredMonitorKey) return undefined
  return target
}

/** How often the visible pill checks which screen the cursor is on. */
export const FOLLOW_POLL_MS = 250
/** Each half of the fade when the pill moves to another screen. */
export const FOLLOW_FADE_MS = 120

function prefersReducedMotion(): boolean {
  try {
    return window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false
  } catch {
    return false
  }
}

function fadeTo(element: HTMLElement, opacity: number): Promise<void> {
  element.style.transition = `opacity ${FOLLOW_FADE_MS}ms ease`
  element.style.opacity = String(opacity)
  return new Promise((resolve) => setTimeout(resolve, FOLLOW_FADE_MS))
}

/**
 * Where the capsule window sits on `monitor`: centred on its work area, the pill's bottom edge
 * `PILL_BOTTOM_GAP` above the work area's bottom (so above the Dock when the Dock is on this
 * screen's bottom edge, else near the screen's bottom). The vertical centre is the pill's, so
 * the window grows and shrinks around it.
 */
export function capsuleAnchorForMonitor(monitor: MonitorGeometry): CapsuleAnchor {
  const area = monitorWorkAreaRect(monitor)
  return {
    centerX: Math.round(area.x + area.width / 2),
    centerY: Math.round(area.y + area.height - PILL_BOTTOM_GAP - PILL_HEIGHT / 2),
  }
}

export const REVIEW_LINE_HEIGHT = 19
export const REVIEW_BODY_MAX_HEIGHT = 5 * REVIEW_LINE_HEIGHT
// Header and footer (24 each), vertical padding (14), two gaps (8), and the pill border (2).
const REVIEW_CHROME_HEIGHT = 72
const REVIEW_COMPACT_WIDTH = 428

export function selectionReviewSize(
  textHeight: number,
  expanded: boolean,
  area: LogicalRect | null,
): CapsuleSize {
  if (expanded && area) {
    return {
      width: Math.floor((area.width * 2) / 3),
      height: Math.floor((area.height * 2) / 3),
    }
  }
  const bodyHeight = Math.min(REVIEW_BODY_MAX_HEIGHT, Math.max(REVIEW_LINE_HEIGHT, textHeight))
  return {
    width: Math.min(
      REVIEW_COMPACT_WIDTH,
      area ? area.width - 2 * CAPSULE_WINDOW_PADDING : Infinity,
    ),
    height: REVIEW_CHROME_HEIGHT + bodyHeight,
  }
}

/** Keep the review's bottom edge fixed while its native window grows and shrinks. */
export function selectionReviewOrigin(area: LogicalRect, windowSize: CapsuleSize) {
  const { width, height } = windowSize
  return {
    x: Math.round(area.x + (area.width - width) / 2),
    y: Math.round(area.y + area.height - height - PILL_BOTTOM_GAP + CAPSULE_WINDOW_PADDING),
  }
}

/** The window's top-left for a window of this size, centred on the anchor. */
export function capsuleOrigin(anchor: CapsuleAnchor, windowWidth: number, windowHeight: number) {
  return {
    x: Math.round(anchor.centerX - windowWidth / 2),
    y: Math.round(anchor.centerY - windowHeight / 2),
  }
}

export function getSizeForState(
  /** A pipeline state, or `ask_searching` (Ask thinking while it searches the web). */
  state: PipelineState | 'ask_searching',
  expanded: boolean,
  hasError: boolean,
  contextMenuOpen: boolean,
  activeVoiceMode: VoiceMode | null = null,
  errorAction: PipelineErrorAction | null = null,
  translate: TranslatePillMetrics = NO_TRANSLATE_LANGUAGE,
  doneFlash = false,
  copyOffer: CopyOffer | null = null,
  askWithSelection = false,
  typingNudge = false,
  quietFade = false,
): CapsuleSize {
  if (contextMenuOpen) return { width: 220, height: 220 }
  if (hasError) return getPillSize('error', activeVoiceMode, errorAction, translate)
  if (expanded) return { width: 220, height: 90 }
  const capsuleState = getCapsuleState(
    state,
    false,
    doneFlash,
    copyOffer !== null,
    typingNudge,
    quietFade,
    copyOffer?.selectionSession !== undefined,
  )
  return getPillSize(
    capsuleState,
    activeVoiceMode,
    errorAction,
    translate,
    copyOffer,
    askWithSelection,
  )
}

/**
 * The window size to set first when the window goes from `current` to `next`: any dimension
 * that grows grows at once, one that shrinks keeps its size until the pill has animated
 * smaller. Returns null when nothing shrinks (the next size can be set directly).
 */
export function growFirstSize(current: CapsuleSize, next: CapsuleSize): CapsuleSize | null {
  if (next.width >= current.width && next.height >= current.height) return null
  return {
    width: Math.max(current.width, next.width),
    height: Math.max(current.height, next.height),
  }
}

/**
 * Sizes, places and shows the capsule window. `doneFlash` is true during the done flash.
 * While the pill is visible it follows the cursor to another screen, fading `fadeTarget`
 * out and in around the move. The window grows before the pill animates larger and shrinks
 * after it animated smaller, and it hides only after the pill's hide animation (plan `copy-when-no-
 * field`).
 */
export function useCapsuleResize(
  doneFlash = false,
  fadeTarget?: RefObject<HTMLElement | null>,
  review?: { expanded: boolean; textHeight: number },
  holding = false,
) {
  const pipelineState = useAppStore((s) => s.pipelineState)
  const capsuleExpanded = useAppStore((s) => s.capsuleExpanded)
  const pipelineError = useAppStore((s) => s.pipelineError)
  const errorAction = useAppStore((s) => s.pipelineErrorAction)
  const contextMenuOpen = useAppStore((s) => s.contextMenuOpen)
  const activeVoiceMode = useAppStore((s) => s.activeVoiceMode)
  const setContextMenuReady = useAppStore((s) => s.setContextMenuReady)
  // The Translate pill's width follows the active language's name (plan
  // `translate-pill-and-keys`); switching language resizes the window like any state change.
  const translatePill = useTranslatePill()
  const translateNameWidth = translatePill.nameWidth
  const translateDots = translatePill.dots
  const copyOffer = useAppStore((s) => s.copyOffer)
  // The highlight chip needs the wider pill.
  const askWithSelection = useAppStore(
    // A hands-free request that will be typed shows the Dictate pill, without the chip.
    (s) => s.askSelectionPreview !== null && s.askHandsFreeAction !== 'dictate',
  )
  // Only for the size: Ask's thinking state while it searches the web has the wider pill.
  const askSearching = useAppStore((s) => s.askSearched)
  const sizeState =
    pipelineState === 'ask_thinking' && askSearching ? 'ask_searching' : pipelineState
  const typingNudge = useAppStore((s) => s.typingNudge)
  const quietFade = useAppStore((s) => s.quietFade)
  const anchor = useRef<CapsuleAnchor | null>(null)
  const [workArea, setWorkArea] = useState<LogicalRect | null>(null)
  /** The monitor the pill is anchored to. */
  const anchorMonitor = useRef<string | null>(null)
  const windowHeightNow = useRef(0)
  const windowSizeNow = useRef<CapsuleSize>({ width: 0, height: 0 })
  const visible = useRef(false)
  /** Counts window updates; a waiting update gives up when a newer one was scheduled. */
  const generation = useRef(0)
  /** Ends the current wait early (a newer update is waiting in the queue). */
  const wake = useRef<() => void>(() => {})
  const queue = useRef<Promise<void>>(Promise.resolve())
  const followQueued = useRef(false)
  // Keep the native frame at the full review size. Moving a transparent native window while
  // its WebView repaints can briefly show the previous frame at the new window's top left.
  const framedReview = useRef(false)

  const hasError = pipelineError !== null
  const shouldShow = getCapsuleVisibility({
    contextMenuOpen,
    capsuleExpanded,
    hasError,
    pipelineState,
    doneFlash,
    copyPill: copyOffer !== null,
    typingNudge,
    quietFade,
  })

  const reviewing =
    copyOffer?.selectionSession !== undefined &&
    !hasError &&
    !capsuleExpanded &&
    !contextMenuOpen &&
    (pipelineState === 'idle' || pipelineState === 'outputting')
  const reviewArea = reviewing ? workArea : null
  const reviewExpanded = reviewing && !!review?.expanded
  const size =
    holding && pipelineState === 'recording' && !hasError && !capsuleExpanded && !contextMenuOpen
      ? { width: 420, height: 62 }
      : reviewing
        ? selectionReviewSize(
            review?.textHeight || copyPillSize(copyOffer).height - REVIEW_CHROME_HEIGHT,
            reviewExpanded,
            reviewArea,
          )
        : getSizeForState(
            sizeState,
            capsuleExpanded,
            hasError,
            contextMenuOpen,
            activeVoiceMode,
            errorAction,
            { nameWidth: translateNameWidth, dots: translateDots },
            doneFlash,
            copyOffer,
            askWithSelection,
            typingNudge,
            quietFade,
          )
  const frameSize = reviewing && reviewArea ? selectionReviewSize(0, true, reviewArea) : size
  const windowWidth = reviewing
    ? frameSize.width + 2 * CAPSULE_WINDOW_PADDING
    : capsuleWindowWidth(frameSize.width)
  const windowHeight = frameSize.height + 2 * CAPSULE_WINDOW_PADDING

  useEffect(() => {
    const myGeneration = ++generation.current
    wake.current()

    /** Waits `ms`; false when a newer update arrived meanwhile (it then does the work). */
    const pause = (ms: number) =>
      new Promise<boolean>((resolve) => {
        if (generation.current !== myGeneration) return resolve(false)
        const timer = setTimeout(() => resolve(generation.current === myGeneration), ms)
        wake.current = () => {
          clearTimeout(timer)
          resolve(false)
        }
      })

    const run = async () => {
      if (generation.current !== myGeneration) return
      if (
        reviewing &&
        framedReview.current &&
        windowSizeNow.current.width === windowWidth &&
        windowSizeNow.current.height === windowHeight
      )
        return
      framedReview.current = false
      const {
        getCurrentWindow,
        LogicalSize,
        LogicalPosition,
        availableMonitors,
        primaryMonitor,
        cursorPosition,
      } = await import('@tauri-apps/api/window')
      const win = getCurrentWindow()
      const onWindows = isWindowsPlatform()
      if (!onWindows) {
        await win.setFocusable(getCapsuleFocusable()).catch(() => {})
      }

      // Re-anchor whenever the capsule appears so it follows the screen being worked on.
      let area = reviewArea
      const appearing = shouldShow && !visible.current
      if (!anchor.current || appearing) {
        const monitors = await availableMonitors().catch(() => [])
        const primary = await primaryMonitor().catch(() => null)
        const cursor = await cursorPosition().catch(() => null)
        const target =
          (cursor &&
            pickMonitorForPoint(monitors, cursorLogicalPoint(cursor, primary?.scaleFactor))) ||
          primary ||
          monitors[0]
        if (target) {
          anchor.current = capsuleAnchorForMonitor(target)
          anchorMonitor.current = monitorKey(target)
          area = monitorWorkAreaRect(target)
          setWorkArea(area)
        }
      }

      const applySize = async (width: number, height: number) => {
        windowHeightNow.current = height
        windowSizeNow.current = { width, height }
        if (anchor.current) {
          // Keep the review above its bottom edge and other states centred on the usual anchor.
          // Set size and position together so the window never shows at its old position
          // with its new size.
          const origin =
            reviewing && area
              ? selectionReviewOrigin(area, { width, height })
              : capsuleOrigin(anchor.current, width, height)
          await setCapsuleFrame(origin.x, origin.y, width, height).catch(async () => {
            await win.setSize(new LogicalSize(width, height)).catch(() => {})
            await win.setPosition(new LogicalPosition(origin.x, origin.y)).catch(() => {})
          })
        } else {
          await win.setSize(new LogicalSize(width, height)).catch(() => {})
        }
      }

      // Hiding: keep the window while the pill slides down and fades out, then hide it before
      // it shrinks to the idle size. Shrinking a still-visible window cut the fading pill.
      if (!shouldShow) {
        if (visible.current && !(await pause(PILL_HIDE_MS + PILL_HIDE_MARGIN_MS))) return
        if (onWindows) {
          await setOverlayVisible('capsule', false).catch(async () => {
            await win.hide().catch(() => {})
          })
        } else {
          await win.hide().catch(() => {})
        }
        visible.current = false
        void reportCapsuleVisibility(false).catch(() => {})
        await applySize(windowWidth, windowHeight)
        return
      }

      // Shrinking while visible: grow what grows now, shrink the rest after the pill animated.
      const next = { width: windowWidth, height: windowHeight }
      const first =
        visible.current && !appearing && !prefersReducedMotion()
          ? growFirstSize(windowSizeNow.current, next)
          : null
      if (first) {
        await applySize(first.width, first.height)
        if (!(await pause(quietFade ? PILL_QUIET_RESIZE_MS : PILL_RESIZE_MS))) return
      }
      await applySize(windowWidth, windowHeight)

      // Signal that the window has finished resizing for context menu
      if (contextMenuOpen) {
        setContextMenuReady(true)
      }

      let reportedFailure = false
      while (generation.current === myGeneration) {
        try {
          await showCapsuleWindow(win, onWindows)
          visible.current = true
          void reportCapsuleVisibility(true).catch(() => {})
          break
        } catch {
          visible.current = false
          if (!reportedFailure) {
            reportedFailure = true
            void reportCapsuleVisibility(true).catch(() => {})
            void reportCapsuleShowFailure().catch(() => {})
          }
          if (!(await pause(1000))) return
        }
      }
      if (generation.current === myGeneration)
        framedReview.current = reviewing && reviewArea !== null
    }

    // Serialize window updates; overlapping async resizes interleave setSize/setPosition.
    queue.current = queue.current.then(run).catch(() => {})
    return () => {
      generation.current = myGeneration + 1
      wake.current()
    }
  }, [
    pipelineState,
    capsuleExpanded,
    hasError,
    contextMenuOpen,
    activeVoiceMode,
    errorAction,
    translateNameWidth,
    translateDots,
    doneFlash,
    copyOffer,
    askWithSelection,
    sizeState,
    typingNudge,
    quietFade,
    shouldShow,
    setContextMenuReady,
    reviewing,
    reviewArea,
    windowWidth,
    windowHeight,
  ])

  // While visible, follow the cursor to another screen. Moves go through the same queue as
  // resizes, and the new position comes from the anchor maths only (never read back).
  useEffect(() => {
    // Keep the review still while the user reads or reaches for Apply.
    if (!shouldShow || reviewing) return
    let tracking = true

    const follow = async () => {
      followQueued.current = false
      if (!tracking || !visible.current || !anchor.current) return
      const {
        getCurrentWindow,
        LogicalPosition,
        availableMonitors,
        primaryMonitor,
        cursorPosition,
      } = await import('@tauri-apps/api/window')
      const cursor = await cursorPosition().catch(() => null)
      if (!cursor) return
      const monitors = await availableMonitors().catch(() => [])
      const primary = await primaryMonitor().catch(() => null)
      const target = pickFollowTarget(
        monitors,
        cursorLogicalPoint(cursor, primary?.scaleFactor),
        anchorMonitor.current,
      )
      if (!target || !tracking || !visible.current) return

      const element = fadeTarget?.current ?? null
      const fade = element !== null && !prefersReducedMotion()
      if (fade) await fadeTo(element, 0)
      anchor.current = capsuleAnchorForMonitor(target)
      anchorMonitor.current = monitorKey(target)
      setWorkArea(monitorWorkAreaRect(target))
      const origin = capsuleOrigin(
        anchor.current,
        windowSizeNow.current.width,
        windowHeightNow.current,
      )
      await getCurrentWindow()
        .setPosition(new LogicalPosition(origin.x, origin.y))
        .catch(() => {})
      void reportCapsuleVisibility(true).catch(() => {})
      if (fade) {
        await fadeTo(element, 1)
        element.style.transition = ''
        element.style.opacity = ''
      }
    }

    const timer = setInterval(() => {
      // One check at a time; skip a tick while the previous one is still waiting.
      if (followQueued.current) return
      followQueued.current = true
      queue.current = queue.current.then(follow).catch(() => {})
    }, FOLLOW_POLL_MS)
    return () => {
      tracking = false
      clearInterval(timer)
    }
  }, [shouldShow, fadeTarget, reviewing])

  return size
}

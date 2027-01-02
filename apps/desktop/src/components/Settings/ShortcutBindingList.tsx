import { useCallback, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { listen } from '@tauri-apps/api/event'
import type { UnlistenFn } from '@tauri-apps/api/event'
import { MoreHorizontal, Plus, X } from 'lucide-react'
import {
  bindingFromHotkey,
  bindingKeyNames,
  capturedKeysNeedModifier,
  describeBinding,
  describeHotkey,
  hotkeyBindingIdentity,
  hotkeyFromCapturedKeys,
  isMacPlatform,
  isTypingKeyName,
  isWindowsPlatform,
  shortcutBindingsConflict,
} from '../../stores/appStore'
import type { HotkeyRole, ShortcutCaptureEvent } from '../../lib/tauri'
import type { ShortcutBinding } from '../../stores/appStore'
import {
  pauseHotkey,
  resumeHotkey,
  SHORTCUT_CAPTURE_EVENT,
  startShortcutCapture,
  stopShortcutCapture,
} from '../../lib/tauri'
import { KeyCap } from '../ui/KeyCap'

const STANDALONE_KEYS = new Set([
  'Space',
  'Tab',
  'Enter',
  'Backspace',
  'Escape',
  'Delete',
  'Insert',
  'Home',
  'End',
  'PageUp',
  'PageDown',
  'Up',
  'Down',
  'Left',
  'Right',
  'F1',
  'F2',
  'F3',
  'F4',
  'F5',
  'F6',
  'F7',
  'F8',
  'F9',
  'F10',
  'F11',
  'F12',
])

const MAX_BINDINGS = 3
const WEB_MODIFIER_KEYS = new Set(['Control', 'Shift', 'Alt', 'AltGraph', 'Meta'])

interface HotkeyRecorderProps {
  /**
   * What the field shows when it is not recording, with full key names ("End + Right Shift").
   * With `keycaps` it is only read by screen readers.
   */
  value: string
  onSaved: (hotkey: string, pressOrder?: string[]) => void
  validateHotkey?: (hotkey: string, pressOrder?: string[]) => string | null
  preserveOrder?: boolean
  ordered?: boolean
  disabled?: boolean
  autoStart?: boolean
  onCancel?: () => void
  /**
   * Key names (`["End", "RightShift"]`) to draw the idle value as key caps, one per key
   * (plan `compact-key-labels`). The plain `value` text stays in the field for screen readers.
   */
  keycaps?: string[]
  /**
   * Plan `tutorial-one-page`: a large, centred field with big key caps joined by "+" (the
   * onboarding setup pages).
   */
  large?: boolean
}

/** The field content: key caps when given (idle, or the keys held while recording), else text. */
function IdleValue({
  value,
  keycaps,
  large = false,
  ordered = false,
}: {
  value: string
  keycaps?: string[]
  large?: boolean
  ordered?: boolean
}) {
  if (!keycaps || keycaps.length === 0) return <>{value}</>
  return (
    <>
      <span className="sr-only">{value}</span>
      <span
        aria-hidden="true"
        className={`inline-flex flex-wrap items-center font-sans ${large ? 'gap-2' : 'gap-1'}`}
      >
        {keycaps.map((key, index) => (
          <span key={`${key}-${index}`} className="inline-flex items-center gap-2">
            {index > 0 && (large || ordered) && (
              <span className="text-text-tertiary">{ordered ? '→' : '+'}</span>
            )}
            <KeyCap name={key} className={large ? 'kbd kbd-large' : 'kbd'} />
          </span>
        ))}
      </span>
    </>
  )
}

/** The recorder's button: the Settings field, or the large onboarding field. */
/**
 * Only one shortcut field records at a time. A field that starts recording first cancels the
 * one already recording and waits until its capture has stopped, so that stop cannot land after
 * the new capture started.
 */
let activeRecorder: { cancel: () => Promise<void> } | null = null

function fieldClass(recording: boolean, large: boolean): string {
  if (large) return `keycap-field ${recording ? 'keycap-field-recording' : ''}`
  return `h-7 min-w-0 flex-1 rounded-[6px] border px-2.5 text-left font-mono text-[12px] transition-colors disabled:opacity-40 ${
    recording
      ? 'border-border-focus bg-bg-tertiary text-text-primary ring-2 ring-accent/20'
      : 'border-transparent bg-bg-secondary text-text-primary hover:border-border'
  }`
}

/**
 * A shortcut field. On macOS it records through the native key listener, which sees Fn,
 * End, F13+ and left/right modifiers; elsewhere it falls back to web `keydown` events.
 */
export function HotkeyRecorder(props: HotkeyRecorderProps) {
  return isMacPlatform() ? <NativeHotkeyRecorder {...props} /> : <WebHotkeyRecorder {...props} />
}

interface CaptureSession {
  active: boolean
  unlisten: UnlistenFn | null
  /** This field's entry in `activeRecorder`. */
  owner: { cancel: () => Promise<void> }
}

/**
 * Click → "Press keys…" → hold the combination (shown live) → release all keys to save.
 * Esc, a second click or leaving the window cancels. The Rust side pauses the configured
 * shortcuts while recording; `stopShortcutCapture` always registers them again.
 */
function NativeHotkeyRecorder({
  value,
  onSaved,
  validateHotkey,
  disabled = false,
  autoStart = false,
  onCancel,
  keycaps,
  large = false,
}: HotkeyRecorderProps) {
  const { t } = useTranslation()
  const [recording, setRecording] = useState(false)
  const [live, setLive] = useState<string[]>([])
  const [error, setError] = useState<string | null>(null)
  const sessionRef = useRef<CaptureSession | null>(null)
  const autoStarted = useRef(false)
  const latest = useRef({ onSaved, validateHotkey, onCancel, t })

  useEffect(() => {
    latest.current = { onSaved, validateHotkey, onCancel, t }
  })

  const endSession = useCallback((): Promise<void> => {
    const session = sessionRef.current
    if (!session) return Promise.resolve()
    sessionRef.current = null
    session.active = false
    session.unlisten?.()
    if (activeRecorder === session.owner) activeRecorder = null
    setRecording(false)
    setLive([])
    return Promise.resolve(stopShortcutCapture()).catch((stopError) => setError(String(stopError)))
  }, [])

  const cancel = useCallback((): Promise<void> => {
    if (!sessionRef.current) return Promise.resolve()
    const stopped = endSession()
    setError(null)
    latest.current.onCancel?.()
    return stopped
  }, [endSession])

  const finish = useCallback(
    (keys: string[]) => {
      endSession()
      const { t: translate, validateHotkey: validate, onSaved: save } = latest.current
      if (capturedKeysNeedModifier(keys)) {
        setError(
          keys[0] +
            ' — ' +
            translate('shortcutCapture.needsModifier', { modifier: 'Right Command' }),
        )
        return
      }
      const hotkey = hotkeyFromCapturedKeys(keys)
      if (!hotkey) {
        setError(translate('shortcutCapture.invalid'))
        return
      }
      const validationError = validate?.(hotkey)
      if (validationError) {
        setError(validationError)
        return
      }
      setError(null)
      save(hotkey)
    },
    [endSession],
  )

  const start = useCallback(async () => {
    if (disabled || sessionRef.current) return
    const owner = { cancel: () => cancel() }
    const session: CaptureSession = { active: true, unlisten: null, owner }
    sessionRef.current = session
    setRecording(true)
    setLive([])
    setError(null)
    const previous = activeRecorder
    activeRecorder = owner
    try {
      // Another field was recording: stop it before this one starts listening.
      if (previous) await previous.cancel()
      if (!session.active) return
      const unlisten = await listen<ShortcutCaptureEvent>(SHORTCUT_CAPTURE_EVENT, (event) => {
        if (!session.active) return
        const payload = event.payload
        if (payload.cancelled) cancel()
        else if (payload.finished) finish(payload.held)
        else setLive(payload.held)
      })
      if (!session.active) {
        unlisten()
        return
      }
      session.unlisten = unlisten
      await startShortcutCapture()
    } catch (startError) {
      if (!session.active) return
      endSession()
      setError(latest.current.t('shortcutCapture.failed', { error: String(startError) }))
    }
  }, [cancel, disabled, endSession, finish])

  useEffect(() => {
    if (!recording) return
    window.addEventListener('blur', cancel)
    return () => window.removeEventListener('blur', cancel)
  }, [cancel, recording])

  useEffect(
    () => () => {
      void endSession()
    },
    [endSession],
  )

  useEffect(() => {
    if (!autoStart || autoStarted.current) return
    autoStarted.current = true
    void start()
  }, [autoStart, start])

  const handleClick = () => {
    if (disabled) return
    if (recording) void cancel()
    else void start()
  }

  return (
    <div className="min-w-0">
      <div className={`flex min-w-0 items-center gap-1 ${large ? 'justify-center' : ''}`}>
        <button
          type="button"
          onClick={handleClick}
          disabled={disabled}
          className={fieldClass(recording, large)}
        >
          {recording ? (
            live.length > 0 ? (
              <IdleValue value={describeHotkey(live)} keycaps={live} large={large} />
            ) : (
              t('shortcutCapture.pressKeys')
            )
          ) : (
            <IdleValue value={value} keycaps={keycaps} large={large} />
          )}
        </button>
        {recording && onCancel && (
          <button
            type="button"
            onClick={cancel}
            aria-label={t('common.cancel')}
            title={t('common.cancel')}
            className="btn-icon"
          >
            <X size={14} />
          </button>
        )}
      </div>
      {recording && (
        <p className="mt-1 text-[11px] text-text-tertiary">{t('shortcutCapture.hint')}</p>
      )}
      {error && <p className="mt-1 text-[11px] text-error">{error}</p>}
    </div>
  )
}

interface WindowsCaptureChord {
  held: Map<string, string>
  primary: string | null
  candidate: string | null
  pressOrder: string[]
  releasing: boolean
  cancelled: boolean
}

function emptyWindowsChord(): WindowsCaptureChord {
  return {
    held: new Map(),
    primary: null,
    candidate: null,
    pressOrder: [],
    releasing: false,
    cancelled: false,
  }
}

const WEB_KEY_NAMES: Record<string, string> = {
  Control: 'Ctrl',
  ' ': 'Space',
  ArrowUp: 'Up',
  ArrowDown: 'Down',
  ArrowLeft: 'Left',
  ArrowRight: 'Right',
  '。': '.',
  '?': '/',
}

/** Fallback for Windows/Linux: records web keyboard events (no Fn or side-specific bindings). */
function WebHotkeyRecorder({
  value,
  onSaved,
  validateHotkey,
  disabled = false,
  autoStart = false,
  onCancel,
  keycaps,
  large = false,
  preserveOrder = false,
  ordered = false,
}: HotkeyRecorderProps) {
  const { t } = useTranslation()
  const isMac = isMacPlatform()
  const windows = isWindowsPlatform()
  const [recording, setRecording] = useState(false)
  const [pending, setPending] = useState<string | null>(null)
  const [modifierHint, setModifierHint] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const autoConfirmTimer = useRef<ReturnType<typeof setTimeout> | null>(null)
  const autoStarted = useRef(false)
  const recordingRef = useRef(false)
  const windowsChord = useRef(emptyWindowsChord())

  const clearTimer = useCallback(() => {
    if (!autoConfirmTimer.current) return
    clearTimeout(autoConfirmTimer.current)
    autoConfirmTimer.current = null
  }, [])

  const confirmHotkey = useCallback(
    (hotkey: string, pressOrder?: string[]) => {
      clearTimer()
      recordingRef.current = false
      setRecording(false)
      setModifierHint(null)
      setPending(null)
      const validationError = validateHotkey?.(hotkey, pressOrder)
      if (validationError) {
        setError(validationError)
        resumeHotkey().catch((resumeError) => setError(String(resumeError)))
        return
      }
      setError(null)
      if (pressOrder) onSaved(hotkey, pressOrder)
      else onSaved(hotkey)
      resumeHotkey().catch((resumeError) => setError(String(resumeError)))
    },
    [clearTimer, onSaved, validateHotkey],
  )

  const cancelRecording = useCallback(() => {
    clearTimer()
    recordingRef.current = false
    setRecording(false)
    setPending(null)
    setModifierHint(null)
    setError(null)
    resumeHotkey().catch(() => {})
    onCancel?.()
  }, [clearTimer, onCancel])

  const startRecording = useCallback(() => {
    if (disabled) return
    pauseHotkey().catch(() => {})
    windowsChord.current = emptyWindowsChord()
    recordingRef.current = true
    setRecording(true)
    setPending(null)
    setModifierHint(null)
    setError(null)
  }, [disabled])

  useEffect(() => {
    return () => {
      clearTimer()
      if (!recordingRef.current) return
      recordingRef.current = false
      resumeHotkey().catch(() => {})
    }
  }, [clearTimer])

  useEffect(() => {
    if (!autoStart || autoStarted.current) return
    autoStarted.current = true
    startRecording()
  }, [autoStart, startRecording])

  const handleKeyDown = useCallback(
    (event: KeyboardEvent) => {
      if (!recordingRef.current) return
      event.preventDefault()
      event.stopPropagation()

      const parts: string[] = []
      if (isMac && event.metaKey) parts.push('Command')
      if (event.ctrlKey) parts.push('Ctrl')
      if (event.altKey) parts.push(isMac ? 'Option' : 'Alt')
      if (event.shiftKey) parts.push('Shift')
      if (!isMac && event.metaKey) parts.push('Meta')

      const modifier = WEB_MODIFIER_KEYS.has(event.key)
      const altGraph = event.key === 'AltGraph' || event.getModifierState('AltGraph')
      const chord = windowsChord.current
      let eventName = WEB_KEY_NAMES[event.key] || event.key
      if (eventName.length === 1) eventName = eventName.toUpperCase()
      if (windows) {
        const keyId = event.code || event.key
        if (chord.cancelled || event.repeat || chord.held.has(keyId)) return
        chord.held.set(keyId, eventName)
        if (event.key === 'Escape') {
          chord.cancelled = true
          setPending(null)
          setModifierHint(null)
          return
        }
        if (altGraph || (preserveOrder && event.code === 'AltRight' && event.key === 'Alt')) {
          chord.candidate = null
          chord.releasing = true
          setPending(null)
          setError(t(altGraph ? 'shortcutCapture.modifierOnly' : 'shortcutCapture.useLeftAlt'))
          return
        }
        if (chord.releasing || (chord.primary && !modifier)) return
      }

      if (modifier && (!windows || !chord.primary)) {
        setModifierHint(parts.length > 0 ? `${parts.join('+')}+...` : null)
        return
      }

      setModifierHint(null)
      const keyName = windows && chord.primary ? chord.primary : eventName
      if (windows) chord.primary = keyName
      if (altGraph || (parts.length === 0 && !STANDALONE_KEYS.has(keyName))) {
        clearTimer()
        setPending(null)
        setError(
          altGraph
            ? t('shortcutCapture.modifierOnly')
            : t('shortcutCapture.needsModifier', { modifier: 'Ctrl' }),
        )
        return
      }

      parts.push(keyName)
      const combo = parts.join('+')
      if (windows && preserveOrder) {
        const order = [...new Set(chord.held.values())].filter((key) => parts.includes(key))
        if (order.length > 1 && isTypingKeyName(order[0])) {
          chord.candidate = null
          setPending(null)
          setError(t('shortcutCapture.modifierFirst'))
          return
        }
        chord.pressOrder = order.length > 1 && order.length === parts.length ? order : []
      }
      setError(null)
      setPending(combo)
      if (windows) {
        chord.candidate = combo
        return
      }
      if (autoConfirmTimer.current) clearTimeout(autoConfirmTimer.current)
      autoConfirmTimer.current = setTimeout(() => confirmHotkey(combo), 1500)
    },
    [clearTimer, confirmHotkey, isMac, preserveOrder, t, windows],
  )

  useEffect(() => {
    if (!recording) return
    const handleKeyUp = (event: KeyboardEvent) => {
      if (!recordingRef.current) return
      setModifierHint(null)
      if (windows) {
        const chord = windowsChord.current
        if (!chord.held.delete(event.code || event.key)) return
        event.preventDefault()
        event.stopPropagation()
        // Keep the overlapping chord intact if any of its keys is released first.
        chord.releasing ||= chord.candidate !== null
        if (chord.held.size > 0) return
        const { candidate, pressOrder, cancelled, releasing } = chord
        windowsChord.current = emptyWindowsChord()
        if (cancelled) {
          cancelRecording()
          return
        }
        if (candidate) {
          confirmHotkey(candidate, pressOrder.length ? pressOrder : undefined)
          return
        }
        if (releasing) return
        // A side-specific Shift can be tapped or held. Only accept a lone
        // press after release, so Shift + letter stays a complete chord.
        if (
          preserveOrder &&
          (event.code === 'ShiftRight' || event.code === 'ShiftLeft') &&
          !event.ctrlKey &&
          !event.altKey &&
          !event.metaKey
        ) {
          confirmHotkey(event.code === 'ShiftRight' ? 'RightShift' : 'LeftShift')
          return
        }
      }
      if (
        WEB_MODIFIER_KEYS.has(event.key) &&
        !autoConfirmTimer.current &&
        !event.ctrlKey &&
        !event.altKey &&
        !event.shiftKey &&
        !event.metaKey
      ) {
        setError(t('shortcutCapture.modifierOnly'))
      }
    }
    window.addEventListener('keydown', handleKeyDown, true)
    window.addEventListener('keyup', handleKeyUp, true)
    if (windows) window.addEventListener('blur', cancelRecording)
    return () => {
      window.removeEventListener('keydown', handleKeyDown, true)
      window.removeEventListener('keyup', handleKeyUp, true)
      window.removeEventListener('blur', cancelRecording)
    }
  }, [preserveOrder, cancelRecording, confirmHotkey, handleKeyDown, recording, t, windows])

  const handleClick = () => {
    if (disabled) return
    if (recording && pending && !windows) {
      confirmHotkey(pending)
    } else if (recording) {
      cancelRecording()
    } else {
      startRecording()
    }
  }

  return (
    <div className="min-w-0">
      <div className={`flex min-w-0 items-center gap-1 ${large ? 'justify-center' : ''}`}>
        <button
          type="button"
          onClick={handleClick}
          disabled={disabled}
          className={fieldClass(recording, large)}
        >
          {recording ? (
            pending ? (
              <IdleValue
                value={
                  windows && windowsChord.current.pressOrder.length
                    ? windowsChord.current.pressOrder.map((key) => describeHotkey(key)).join(' → ')
                    : describeHotkey(pending)
                }
                keycaps={
                  windows && windowsChord.current.pressOrder.length
                    ? windowsChord.current.pressOrder
                    : pending.split('+')
                }
                large={large}
                ordered={windows && windowsChord.current.pressOrder.length > 0}
              />
            ) : (
              modifierHint || t('settings.pressKeyCombination')
            )
          ) : (
            <IdleValue value={value} keycaps={keycaps} large={large} ordered={ordered} />
          )}
        </button>
        {recording && onCancel && (
          <button
            type="button"
            onClick={cancelRecording}
            aria-label={t('common.cancel')}
            title={t('common.cancel')}
            className="btn-icon"
          >
            <X size={14} />
          </button>
        )}
      </div>
      {recording && (windows || pending) && (
        <p className="mt-1 text-[11px] text-text-tertiary">
          {t(windows ? 'shortcutCapture.hint' : 'settings.clickToConfirm')}
        </p>
      )}
      {error && (
        <p role="alert" className="mt-1 text-[11px] text-error">
          {error}
        </p>
      )}
    </div>
  )
}

interface ShortcutBindingListProps {
  role: Extract<HotkeyRole, 'dictation' | 'ask' | 'translate'>
  label: string
  bindings: ShortcutBinding[]
  otherBindings: ShortcutBinding[]
  required: boolean
  onChange: (bindings: ShortcutBinding[]) => void
  disabled?: boolean
  trailingAction?: React.ReactNode
  /** One line under the label saying what the shortcut does. */
  description?: string
  /** Draw each binding as key caps (Settings → General). */
  showKeycaps?: boolean
  /**
   * A sub-row (a `.row-sub` element) drawn under this row, in the same block: the hairline goes
   * above the block, never between the row and its sub-row. Settings → General uses it for
   * Translate's Switch language key (plan `general-settings`).
   */
  subRow?: React.ReactNode
}

const bindingIdentity = hotkeyBindingIdentity

export function ShortcutBindingList({
  role,
  label,
  bindings,
  otherBindings,
  required,
  onChange,
  disabled = false,
  trailingAction,
  description,
  showKeycaps = false,
  subRow,
}: ShortcutBindingListProps) {
  const { t } = useTranslation()
  const [adding, setAdding] = useState(false)
  const [menuIndex, setMenuIndex] = useState<number | null>(null)
  const menuButtonRefs = useRef<Array<HTMLButtonElement | null>>([])
  const atLimit = bindings.length >= MAX_BINDINGS

  useEffect(() => {
    if (atLimit) setAdding(false)
  }, [atLimit])

  const closeMenu = useCallback((restoreFocus = false) => {
    setMenuIndex((current) => {
      if (restoreFocus && current !== null) {
        requestAnimationFrame(() => menuButtonRefs.current[current]?.focus())
      }
      return null
    })
  }, [])

  useEffect(() => {
    if (menuIndex === null) return
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return
      event.preventDefault()
      closeMenu(true)
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [closeMenu, menuIndex])

  const validate = (hotkey: string, editingIndex: number | null, pressOrder?: string[]) => {
    const candidate = bindingFromHotkey(hotkey, pressOrder)
    if (!candidate) return t('shortcutCapture.invalid')
    const ownConflicts = bindings.some(
      (binding, index) => index !== editingIndex && shortcutBindingsConflict(binding, candidate),
    )
    const externalConflict = otherBindings.some((binding) =>
      shortcutBindingsConflict(binding, candidate),
    )
    return ownConflicts || externalConflict ? t('shortcutCapture.conflict') : null
  }

  const saveAt = (index: number, hotkey: string, pressOrder?: string[]) => {
    const binding = bindingFromHotkey(hotkey, pressOrder)
    if (!binding) return
    onChange(bindings.map((current, currentIndex) => (currentIndex === index ? binding : current)))
  }

  const makePrimary = (index: number) => {
    if (index <= 0 || index >= bindings.length) return
    onChange([bindings[index], ...bindings.filter((_, currentIndex) => currentIndex !== index)])
  }

  const row = (
    <div data-hotkey-role={role} className="row items-start">
      <div className="row-label pt-1">
        <span>{label}</span>
        {description && <span className="row-help">{description}</span>}
        {atLimit && <span className="row-help">{t('settings.shortcutMax')}</span>}
      </div>

      <div className="flex w-[280px] max-w-full min-w-0 items-start gap-1">
        <div className="min-w-0 flex-1 space-y-1.5">
          {bindings.map((binding, index) => (
            <div
              key={`${bindingIdentity(binding)}-${index}`}
              className="flex min-w-0 items-start gap-1"
            >
              <div className="min-w-0 flex-1">
                <HotkeyRecorder
                  preserveOrder
                  ordered={isWindowsPlatform() && !!binding.pressOrder?.length}
                  value={describeBinding(binding)}
                  keycaps={showKeycaps ? bindingKeyNames(binding) : undefined}
                  disabled={disabled}
                  validateHotkey={(hotkey, order) => validate(hotkey, index, order)}
                  onSaved={(hotkey, order) => saveAt(index, hotkey, order)}
                />
                {bindings.length > 1 && index === 0 && (
                  <p className="mt-0.5 text-[10px] text-text-tertiary">
                    {t('settings.shortcutPrimary')}
                  </p>
                )}
              </div>
              {(bindings.length > 1 || !required) && (
                <div className="relative flex-none">
                  <button
                    ref={(element) => {
                      menuButtonRefs.current[index] = element
                    }}
                    type="button"
                    aria-label={t('settings.shortcutManage')}
                    title={t('settings.shortcutManage')}
                    aria-expanded={menuIndex === index}
                    onClick={() => setMenuIndex((current) => (current === index ? null : index))}
                    disabled={disabled}
                    className="btn-icon"
                  >
                    <MoreHorizontal size={14} />
                  </button>
                  {menuIndex === index && (
                    <>
                      <div className="fixed inset-0 z-30" onClick={() => closeMenu(true)} />
                      <div className="menu absolute right-0 top-8 z-40 min-w-[150px] py-1">
                        {index > 0 && (
                          <button
                            type="button"
                            onClick={() => {
                              closeMenu()
                              makePrimary(index)
                            }}
                            className="menu-item"
                          >
                            {t('settings.shortcutMakePrimary')}
                          </button>
                        )}
                        <button
                          type="button"
                          onClick={() => {
                            closeMenu()
                            onChange(bindings.filter((_, currentIndex) => currentIndex !== index))
                          }}
                          className="menu-item hover:text-error"
                        >
                          {t('settings.shortcutRemove')}
                        </button>
                      </div>
                    </>
                  )}
                </div>
              )}
            </div>
          ))}

          {adding && !atLimit && (
            <HotkeyRecorder
              preserveOrder
              value=""
              disabled={disabled}
              autoStart
              onCancel={() => setAdding(false)}
              validateHotkey={(hotkey, order) => validate(hotkey, null, order)}
              onSaved={(hotkey, order) => {
                const binding = bindingFromHotkey(hotkey, order)
                if (!binding) return
                setAdding(false)
                onChange([...bindings, binding])
              }}
            />
          )}
        </div>

        {trailingAction}
        <button
          type="button"
          aria-label={t('settings.shortcutAdd')}
          title={t('settings.shortcutAdd')}
          disabled={disabled || atLimit || adding}
          onClick={() => setAdding(true)}
          className="btn-icon"
        >
          <Plus size={14} />
        </button>
      </div>
    </div>
  )

  if (!subRow) return row
  return (
    <div className="row-block">
      {row}
      {subRow}
    </div>
  )
}

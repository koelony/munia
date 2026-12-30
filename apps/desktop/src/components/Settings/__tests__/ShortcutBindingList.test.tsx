import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { HoldShortcuts } from '../HoldShortcuts'
import { HotkeyRecorder, ShortcutBindingList } from '../ShortcutBindingList'
import * as tauri from '../../../lib/tauri'
import type { ShortcutCaptureEvent } from '../../../lib/tauri'

vi.mock('../../../lib/tauri', () => ({
  SHORTCUT_CAPTURE_EVENT: 'hotkey:capture',
  pauseHotkey: vi.fn().mockResolvedValue(undefined),
  resumeHotkey: vi.fn().mockResolvedValue(undefined),
  startShortcutCapture: vi.fn().mockResolvedValue(undefined),
  stopShortcutCapture: vi.fn().mockResolvedValue(undefined),
}))

type CaptureListener = (event: { payload: ShortcutCaptureEvent }) => void
const captureListeners: CaptureListener[] = []
const unlisten = vi.fn()

vi.mock('@tauri-apps/api/event', () => ({
  listen: vi.fn(async (_name: string, handler: CaptureListener) => {
    captureListeners.push(handler)
    return unlisten
  }),
}))

vi.mock('react-i18next', () => ({
  useTranslation: () => ({
    t: (key: string, options?: Record<string, string>) =>
      ({
        'settings.pressKeyCombination': 'Press a key combination...',
        'settings.clickToConfirm': 'Click to confirm',
        'settings.shortcutAdd': 'Add shortcut',
        'settings.shortcutRemove': 'Remove shortcut',
        'settings.shortcutManage': 'Manage shortcut',
        'settings.shortcutMakePrimary': 'Make primary',
        'settings.shortcutPrimary': 'Primary',
        'settings.shortcutMax': 'Up to three shortcuts',
        'shortcutCapture.pressKeys': 'Press keys…',
        'shortcutCapture.hint': 'Release to save',
        'shortcutCapture.needsModifier': 'Needs a modifier',
        'shortcutCapture.modifierOnly': 'Add another key',
        'shortcutCapture.conflict': 'Shortcut conflict',
        'shortcutCapture.invalid': 'Invalid shortcut',
        'shortcutCapture.failed': `Capture failed: ${options?.error}`,
        'common.cancel': 'Cancel',
      })[key] || key,
  }),
}))

const ctrlSlash = { primary: '/', modifiers: ['Ctrl'] }
const f8 = { primary: 'F8', modifiers: [] }
const f9 = { primary: 'F9', modifiers: [] }

function setPlatform(platform: string) {
  Object.defineProperty(window.navigator, 'platform', { value: platform, configurable: true })
}

/** Send one `hotkey:capture` event to the recorder, as the Rust listener would. */
function emitCapture(held: string[], finished = false, cancelled = false) {
  act(() => {
    for (const listener of captureListeners) listener({ payload: { held, finished, cancelled } })
  })
}

async function startCaptureOn(buttonName: string) {
  fireEvent.click(screen.getByRole('button', { name: buttonName }))
  await waitFor(() => expect(tauri.startShortcutCapture).toHaveBeenCalled())
}

describe('ShortcutBindingList (macOS native capture)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    captureListeners.length = 0
    setPlatform('MacIntel')
  })
  afterEach(cleanup)

  it('keeps a single required binding visually quiet', () => {
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={vi.fn()}
      />,
    )

    expect(screen.getByRole('button', { name: 'Control + /' })).toBeInTheDocument()
    expect(screen.queryByText('Primary')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Manage shortcut' })).not.toBeInTheDocument()
  })

  it('shows the users End bindings readably', () => {
    render(
      <ShortcutBindingList
        role="ask"
        label="Ask"
        bindings={[{ modifiers: ['End'], primary: 'RightControl' }]}
        otherBindings={[]}
        required={false}
        onChange={vi.fn()}
      />,
    )

    expect(screen.getByRole('button', { name: 'End + Right Control' })).toBeInTheDocument()
  })

  it('starts capture immediately and provides an explicit cancel action', async () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'Add shortcut' }))
    await waitFor(() => expect(tauri.startShortcutCapture).toHaveBeenCalled())
    expect(screen.getByRole('button', { name: 'Press keys…' })).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(screen.queryByRole('button', { name: 'Press keys…' })).not.toBeInTheDocument()
    expect(tauri.stopShortcutCapture).toHaveBeenCalled()
    expect(unlisten).toHaveBeenCalled()
    expect(onChange).not.toHaveBeenCalled()
  })

  it('records one field at a time: a second field stops the first before it starts', async () => {
    const order: string[] = []
    vi.mocked(tauri.startShortcutCapture).mockImplementation(async () => {
      order.push('start')
    })
    vi.mocked(tauri.stopShortcutCapture).mockImplementation(async () => {
      order.push('stop')
    })
    const onDictate = vi.fn()
    const onTranslate = vi.fn()
    render(
      <>
        <ShortcutBindingList
          role="dictation"
          label="Dictate"
          bindings={[ctrlSlash]}
          otherBindings={[]}
          required
          onChange={onDictate}
        />
        <ShortcutBindingList
          role="translate"
          label="Translate"
          bindings={[f8]}
          otherBindings={[]}
          required
          onChange={onTranslate}
        />
      </>,
    )

    const [addDictate, addTranslate] = screen.getAllByRole('button', { name: 'Add shortcut' })
    fireEvent.click(addDictate)
    await waitFor(() => expect(order).toEqual(['start']))
    fireEvent.click(addTranslate)
    await waitFor(() => expect(order).toEqual(['start', 'stop', 'start']))

    // Only the second field is recording now.
    expect(screen.getAllByRole('button', { name: 'Press keys…' })).toHaveLength(1)
    emitCapture(['F9'], true)
    await waitFor(() => expect(onTranslate).toHaveBeenCalled())
    expect(onDictate).not.toHaveBeenCalled()
  })

  it('shows held keys live and saves the chord when all keys are released', async () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="translate"
        label="Translate"
        bindings={[f8]}
        otherBindings={[]}
        required={false}
        onChange={onChange}
      />,
    )

    await startCaptureOn('F8')
    emitCapture(['End'])
    expect(screen.getByRole('button', { name: 'End' })).toBeInTheDocument()
    emitCapture(['End', 'RightShift'])
    expect(screen.getByRole('button', { name: 'End + Right Shift' })).toBeInTheDocument()
    emitCapture(['End', 'RightShift'], true)

    expect(onChange).toHaveBeenCalledWith([{ primary: 'End', modifiers: ['RightShift'] }])
    expect(tauri.stopShortcutCapture).toHaveBeenCalledTimes(1)
  })

  it('saves a single native-only key such as F13', async () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    await startCaptureOn('Control + /')
    emitCapture(['F13'], true)
    expect(onChange).toHaveBeenCalledWith([{ primary: 'F13', modifiers: [] }])
  })

  it.each([
    'RightShift',
    'RightOption',
    'RightControl',
    'RightCommand',
    'LeftShift',
    'LeftOption',
    'LeftControl',
    'LeftCommand',
    'Fn',
  ])('accepts %s alone for dictation', async (key) => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )
    await startCaptureOn('Control + /')
    emitCapture([key], true)
    expect(onChange).toHaveBeenCalledWith([{ primary: key, modifiers: [] }])
  })

  it.each(['RightShift', 'RightOption', 'RightControl', 'RightCommand'])(
    'records %s alone in both hold slots on Mac',
    async (key) => {
      for (const slot of [0, 1]) {
        const save = vi.fn()
        const view = render(<HoldShortcuts onChange={save} />)
        fireEvent.click(screen.getAllByRole('button', { name: 'onboarding.setup.notSet' })[slot])
        await waitFor(() => expect(tauri.startShortcutCapture).toHaveBeenCalledTimes(slot + 1))
        emitCapture([key])
        expect(save).not.toHaveBeenCalled()
        emitCapture([key], true)
        expect(save.mock.calls[0][0].holdShortcuts[slot]).toEqual({
          binding: { primary: key, modifiers: [] },
          polish: slot === 1,
        })
        view.unmount()
      }
    },
  )

  it('asks for a modifier when a single typing key is recorded', async () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    await startCaptureOn('Control + /')
    emitCapture(['A'], true)
    expect(screen.getByText('A — Needs a modifier')).toBeInTheDocument()
    expect(onChange).not.toHaveBeenCalled()
    expect(tauri.stopShortcutCapture).toHaveBeenCalled()
  })

  it('rejects a chord already used by another role, whatever the key order', async () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="ask"
        label="Ask"
        bindings={[f8]}
        otherBindings={[{ modifiers: ['End'], primary: 'RightShift' }]}
        required={false}
        onChange={onChange}
      />,
    )

    await startCaptureOn('F8')
    emitCapture(['End', 'RightShift'], true)
    expect(screen.getByText('Shortcut conflict')).toBeInTheDocument()
    expect(onChange).not.toHaveBeenCalled()
  })

  it('cancels on Escape from the native listener', async () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    await startCaptureOn('Control + /')
    emitCapture(['End'])
    emitCapture(['End'], false, true)
    expect(screen.getByRole('button', { name: 'Control + /' })).toBeInTheDocument()
    expect(tauri.stopShortcutCapture).toHaveBeenCalled()
    expect(onChange).not.toHaveBeenCalled()
  })

  it('shows the error inline when the listener cannot start', async () => {
    vi.mocked(tauri.startShortcutCapture).mockRejectedValueOnce(
      'Failed to create macOS native hotkey EventTap; Accessibility permission may be denied',
    )
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={vi.fn()}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'Control + /' }))
    expect(
      await screen.findByText(/Capture failed: .*Accessibility permission may be denied/),
    ).toBeInTheDocument()
    expect(tauri.stopShortcutCapture).toHaveBeenCalled()
    expect(screen.getByRole('button', { name: 'Control + /' })).toBeInTheDocument()
  })

  it('stops capture when the field unmounts', async () => {
    const { unmount } = render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={vi.fn()}
      />,
    )

    await startCaptureOn('Control + /')
    unmount()
    expect(tauri.stopShortcutCapture).toHaveBeenCalled()
  })

  it('disables adding a fourth binding', () => {
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash, f8, f9]}
        otherBindings={[]}
        required
        onChange={vi.fn()}
      />,
    )
    expect(screen.getByRole('button', { name: 'Add shortcut' })).toBeDisabled()
    expect(screen.getByText('Up to three shortcuts')).toBeInTheDocument()
  })

  it('manages multiple bindings from one restrained menu', () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash, f8]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    expect(screen.getAllByText('Primary')).toHaveLength(1)
    const manageButtons = screen.getAllByRole('button', { name: 'Manage shortcut' })
    expect(manageButtons).toHaveLength(2)

    fireEvent.click(manageButtons[1])
    fireEvent.click(screen.getByRole('button', { name: 'Make primary' }))
    expect(onChange).toHaveBeenCalledWith([f8, ctrlSlash])
  })

  it('allows optional roles to remove their final binding', () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="ask"
        label="Ask"
        bindings={[f8]}
        otherBindings={[]}
        required={false}
        onChange={onChange}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'Manage shortcut' }))
    fireEvent.click(screen.getByRole('button', { name: 'Remove shortcut' }))
    expect(onChange).toHaveBeenCalledWith([])
  })

  it('draws a sub-row in one block with its row, and no block without one (plan general-settings)', () => {
    const props = {
      role: 'translate' as const,
      label: 'Translate',
      bindings: [f8],
      otherBindings: [],
      required: false,
      onChange: vi.fn(),
    }
    const { container, unmount } = render(
      <ShortcutBindingList {...props} subRow={<div className="row-sub">Switch language</div>} />,
    )
    const block = container.firstElementChild as HTMLElement
    expect(block).toHaveClass('row-block')
    expect(block.children).toHaveLength(2)
    expect(block.children[0]).toHaveAttribute('data-hotkey-role', 'translate')
    expect(block.children[1]).toHaveTextContent('Switch language')
    unmount()

    const plain = render(<ShortcutBindingList {...props} subRow={false} />)
    expect(plain.container.firstElementChild).toHaveAttribute('data-hotkey-role', 'translate')
    expect(plain.container.querySelector('.row-block')).toBeNull()
  })
})

describe('ShortcutBindingList (web fallback off macOS)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    captureListeners.length = 0
    setPlatform('Win32')
  })
  afterEach(cleanup)

  it('saves a standalone key as soon as it is released', () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'Add shortcut' }))
    expect(tauri.pauseHotkey).toHaveBeenCalled()
    expect(tauri.startShortcutCapture).not.toHaveBeenCalled()
    fireEvent.keyDown(window, { key: 'F8' })
    expect(onChange).not.toHaveBeenCalled()
    fireEvent.keyUp(window, { key: 'F8' })
    expect(onChange).toHaveBeenCalledWith([ctrlSlash, f8])
    expect(tauri.resumeHotkey).toHaveBeenCalled()
  })

  it('explains why a bare letter is ignored and accepts it with a modifier', () => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[f8]}
        otherBindings={[]}
        required
        onChange={onChange}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'F8' }))
    fireEvent.keyDown(window, { key: 'n' })
    expect(screen.getByRole('alert')).toHaveTextContent('Needs a modifier')
    expect(onChange).not.toHaveBeenCalled()

    fireEvent.keyUp(window, { key: 'n' })
    fireEvent.keyDown(window, { key: 'n', ctrlKey: true })
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    fireEvent.keyUp(window, { key: 'n', ctrlKey: true })
    expect(onChange).toHaveBeenCalledExactlyOnceWith([{ primary: 'N', modifiers: ['Ctrl'] }])
  })

  it.each(['Alt', 'AltGraph'])('keeps %s alone from becoming a shortcut', (key) => {
    const onSaved = vi.fn()
    render(<HotkeyRecorder value="End" onSaved={onSaved} />)

    fireEvent.click(screen.getByRole('button', { name: 'End' }))
    fireEvent.keyDown(window, { key, altKey: true })
    fireEvent.keyUp(window, { key })
    expect(screen.getByRole('alert')).toHaveTextContent('Add another key')
    expect(onSaved).not.toHaveBeenCalled()

    fireEvent.keyDown(window, { key: 'End', ctrlKey: true })
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    fireEvent.keyUp(window, { key: 'End', ctrlKey: true })
    expect(onSaved).toHaveBeenCalledExactlyOnceWith('Ctrl+End')
  })

  it('saves an isolated right Shift on release without changing the other hold', () => {
    const save = vi.fn()
    render(<HoldShortcuts onChange={save} />)
    expect(screen.queryByRole('switch')).not.toBeInTheDocument()
    expect(screen.getByText('hold.plain')).toBeVisible()
    expect(screen.getByText('hold.polished')).toBeVisible()
    fireEvent.click(screen.getAllByRole('button', { name: 'onboarding.setup.notSet' })[0])
    fireEvent.keyDown(window, { key: 'Shift', code: 'ShiftRight', shiftKey: true })
    expect(save).not.toHaveBeenCalled()
    fireEvent.keyUp(window, { key: 'Shift', code: 'ShiftRight' })
    expect(save.mock.calls[0][0].holdShortcuts).toEqual([
      { binding: { primary: 'RightShift', modifiers: [] }, polish: false },
      { binding: null, polish: true },
    ])
  })

  it.each(['ShiftLeft', 'ShiftRight'])('records %s + End as generic Shift+End', (code) => {
    const onChange = vi.fn()
    render(
      <ShortcutBindingList
        role="translate"
        label="Translate"
        bindings={[]}
        otherBindings={[{ primary: 'End', modifiers: ['Ctrl'] }]}
        required={false}
        onChange={onChange}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'Add shortcut' }))
    fireEvent.keyDown(window, { key: 'Shift', code, shiftKey: true })
    fireEvent.keyDown(window, { key: 'End', code: 'End', shiftKey: true })
    fireEvent.keyUp(window, { key: 'End', code: 'End', shiftKey: true })
    expect(onChange).not.toHaveBeenCalled()
    fireEvent.keyUp(window, { key: 'Shift', code })
    expect(onChange).toHaveBeenCalledExactlyOnceWith([
      { primary: 'End', modifiers: ['Shift'], pressOrder: ['Shift', 'End'] },
    ])
  })

  it.each(['End', 'Shift'])('records End first even when %s is released first', (firstUp) => {
    vi.useFakeTimers()
    try {
      const onSaved = vi.fn()
      render(<HotkeyRecorder value="Not set" onSaved={onSaved} preserveOrder />)

      fireEvent.click(screen.getByRole('button', { name: 'Not set' }))
      fireEvent.keyDown(window, { key: 'End', code: 'End' })
      act(() => vi.advanceTimersByTime(1700))
      expect(onSaved).not.toHaveBeenCalled()
      fireEvent.keyDown(window, { key: 'Shift', code: 'ShiftRight', shiftKey: true })
      fireEvent.keyDown(window, { key: 'End', code: 'End', shiftKey: true, repeat: true })
      expect(screen.getByRole('button', { name: 'End → Shift' })).toBeInTheDocument()

      const release = (key: string) =>
        fireEvent.keyUp(window, {
          key,
          code: key === 'Shift' ? 'ShiftRight' : 'End',
          shiftKey: key === 'End' && firstUp === 'End',
        })
      release(firstUp)
      expect(onSaved).not.toHaveBeenCalled()
      release(firstUp === 'End' ? 'Shift' : 'End')
      expect(onSaved).toHaveBeenCalledExactlyOnceWith('Shift+End', ['End', 'Shift'])
    } finally {
      vi.useRealTimers()
    }
  })

  it.each(['dictation', 'translate', 'ask'] as const)(
    'cancels a held %s chord without saving or resuming before release',
    (role) => {
      const onChange = vi.fn()
      render(
        <ShortcutBindingList
          role={role}
          label={role}
          bindings={[f8]}
          otherBindings={[]}
          required={role === 'dictation'}
          onChange={onChange}
        />,
      )
      fireEvent.click(screen.getByRole('button', { name: 'F8' }))
      fireEvent.keyDown(window, { key: 'End' })
      fireEvent.keyDown(window, { key: 'Shift', shiftKey: true })
      fireEvent.keyDown(window, { key: 'Escape', shiftKey: true })
      fireEvent.keyUp(window, { key: 'Escape', shiftKey: true })
      fireEvent.keyUp(window, { key: 'Shift' })
      expect(tauri.resumeHotkey).not.toHaveBeenCalled()
      fireEvent.keyUp(window, { key: 'End' })
      expect(onChange).not.toHaveBeenCalled()
      expect(screen.getByRole('button', { name: 'F8' })).toBeInTheDocument()
      expect(tauri.resumeHotkey).toHaveBeenCalledTimes(1)
    },
  )

  it('resumes global hotkeys when capture is abandoned by unmounting', () => {
    const { unmount } = render(
      <ShortcutBindingList
        role="dictation"
        label="Dictate"
        bindings={[ctrlSlash]}
        otherBindings={[]}
        required
        onChange={vi.fn()}
      />,
    )

    fireEvent.click(screen.getByRole('button', { name: 'Control + /' }))
    expect(tauri.pauseHotkey).toHaveBeenCalled()

    unmount()

    expect(tauri.resumeHotkey).toHaveBeenCalled()
  })
})

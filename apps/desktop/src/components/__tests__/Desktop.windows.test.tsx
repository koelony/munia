import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { emit } from '@tauri-apps/api/event'
import { clearMocks, mockIPC, mockWindows } from '@tauri-apps/api/mocks'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { PermissionStatus } from '../../lib/tauri'
import { useAppStore } from '../../stores/appStore'
import { deferred } from '../../test-utils/deferred'
import { translate } from '../../test-utils/i18nMock'
import { AskPanel } from '../AskPanel/AskPanel'
import { TranslatePillLanguage } from '../Capsule/TranslatePillLanguage'
import { SelectionTranslation } from '../SelectionTranslation'
import { MainWindowChrome } from '../MainWindowChrome'
import { Onboarding } from '../Onboarding'
import { SystemPane } from '../Settings/SystemPane'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))

beforeEach(() => {
  vi.spyOn(navigator, 'platform', 'get').mockReturnValue('Win32')
  mockWindows('main')
  useAppStore.setState(useAppStore.getInitialState())
})

afterEach(async () => {
  await act(async () => cleanup())
  clearMocks()
  vi.restoreAllMocks()
})

function mountOnboarding(initial: PermissionStatus, openStream = async () => {}) {
  let permission = initial
  const invoke = vi.fn(async (cmd: string) => {
    switch (cmd) {
      case 'get_config':
        return useAppStore.getState().config
      case 'get_microphone_permission':
        return permission
      case 'start_mic_level_monitor':
        if (permission === 'denied') throw new Error('Access denied')
        await openStream()
        permission = 'granted'
        return { device_name: 'Test input', requested_device_missing: false }
      case 'list_input_devices':
        return [{ name: 'Test input', is_default: true }]
      case 'plugin:window|is_maximized':
        return false
      case 'set_shortcut_gate':
      case 'stop_mic_level_monitor':
      case 'open_privacy_settings':
      case 'update_config':
        return
      default:
        throw new Error('Unexpected onboarding IPC: ' + cmd)
    }
  })
  mockIPC(invoke, { shouldMockEvents: true })
  render(<Onboarding />)
  return invoke
}

it.each(['granted', 'not_determined'] as const)(
  'can reach the live meter from %s and return to verified consent',
  async (permission) => {
    const user = userEvent.setup()
    const ipc = mountOnboarding(permission)
    await waitFor(() =>
      expect(screen.getByTestId('permission-microphone')).toHaveAttribute(
        'data-status',
        permission,
      ),
    )
    const next = screen.getByRole('button', { name: 'Next' })
    expect(next).toBeEnabled()
    await user.click(next)
    await waitFor(() =>
      expect(ipc).toHaveBeenCalledWith('start_mic_level_monitor', { device: null }),
    )
    await waitFor(() =>
      expect(screen.getByText(/Let desktop apps access your microphone/)).toBeVisible(),
    )
    await act(() => emit('mic:level', 0.1))
    expect(screen.getByRole('meter')).toHaveAttribute('aria-valuenow', '75')

    await user.selectOptions(screen.getByRole('combobox'), 'Test input')
    await waitFor(() =>
      expect(ipc).toHaveBeenCalledWith('start_mic_level_monitor', { device: 'Test input' }),
    )
    expect(ipc).toHaveBeenCalledWith('update_config', {
      config: expect.objectContaining({ input_device: 'Test input' }),
    })
    await user.click(screen.getByRole('button', { name: 'Back' }))
    await waitFor(() =>
      expect(screen.getByTestId('permission-microphone')).toHaveAttribute('data-status', 'granted'),
    )
    // The departing microphone step releases its stream after the exit animation.
    await waitFor(() =>
      expect(ipc.mock.calls.filter(([cmd]) => cmd === 'stop_mic_level_monitor')).toHaveLength(2),
    )
    expect(screen.getByRole('button', { name: 'Next' })).toBeEnabled()
  },
)

it('offers privacy settings while the meter is opening and keeps its hint on a WASAPI denial', async () => {
  const user = userEvent.setup()
  const pending = deferred<void>()
  useAppStore.getState().setOnboardingStep(1)
  const ipc = mountOnboarding('not_determined', () => pending.promise)
  await waitFor(() => expect(ipc).toHaveBeenCalledWith('start_mic_level_monitor', { device: null }))
  const hint = screen.getByText(/Let desktop apps access your microphone/)
  await waitFor(() => expect(hint).toBeVisible())
  await user.click(screen.getByRole('button', { name: 'Open Settings' }))
  expect(ipc).toHaveBeenCalledWith('open_privacy_settings', { pane: 'microphone' })
  vi.spyOn(console, 'error').mockImplementation(() => {})
  await act(async () => pending.reject(new Error('Access denied')))
  expect(await screen.findByText('Could not open the microphone.')).toBeVisible()
  expect(hint).toBeVisible()
})

it('blocks Next and opens microphone privacy settings when Windows denies access', async () => {
  const user = userEvent.setup()
  const ipc = mountOnboarding('denied')
  await waitFor(() =>
    expect(screen.getByTestId('permission-microphone')).toHaveAttribute('data-status', 'denied'),
  )
  expect(screen.getByRole('button', { name: 'Next' })).toBeDisabled()
  await user.click(screen.getByRole('button', { name: 'Open Settings' }))
  expect(ipc).toHaveBeenCalledWith('open_privacy_settings', { pane: 'microphone' })
  expect(ipc.mock.calls.some(([cmd]) => cmd === 'start_mic_level_monitor')).toBe(false)
})

it('operates the main window buttons with Tab and Enter and tracks native resize events', async () => {
  const user = userEvent.setup()
  let maximized = false
  const ipc = vi.fn((cmd: string) => {
    if (cmd === 'plugin:window|is_maximized') return maximized
    if (cmd === 'plugin:window|toggle_maximize') maximized = !maximized
  })
  mockIPC(ipc, { shouldMockEvents: true })
  render(<MainWindowChrome />)
  for (const [name, command] of [
    ['Minimize', 'minimize'],
    ['Maximize', 'toggle_maximize'],
    ['Restore down', 'toggle_maximize'],
    ['Close', 'close'],
  ]) {
    if (name !== 'Restore down') await user.tab()
    expect(screen.getByRole('button', { name })).toHaveFocus()
    await user.keyboard('{Enter}')
    expect(ipc).toHaveBeenCalledWith('plugin:window|' + command, { label: 'main' })
    await act(() => emit('tauri://resize', { width: 800, height: 600 }))
  }
  expect(maximized).toBe(false)
})

it('keeps Launch at login editable alongside the Windows system tray explanation', async () => {
  mockIPC(() => undefined, { shouldMockEvents: true })
  useAppStore.getState().updateConfig({ auto_start: false })
  render(<SystemPane />)
  expect(screen.queryByRole('switch', { name: 'Show in Dock' })).toBeNull()
  expect(screen.getByText(/taskbar notification area/)).toBeVisible()
  const toggle = screen.getByRole('switch', { name: 'Launch at login' })
  expect(toggle).toHaveAttribute('aria-checked', 'false')
  for (const enabled of [true, false]) {
    await userEvent.click(toggle)
    expect(useAppStore.getState().config.auto_start).toBe(enabled)
    expect(toggle).toHaveAttribute('aria-checked', String(enabled))
  }
})

it('keeps the practice selection focused through a target change and applies only its reviewed result', async () => {
  const user = userEvent.setup()
  const targets = ['en', 'ja']
  useAppStore.getState().updateConfig({ translation: { targets, active_target: 'en' } })
  useAppStore.getState().setOnboardingStep(11)
  const ipc = vi.fn((cmd: string) => {
    if (cmd === 'get_config') return useAppStore.getState().config
    if (cmd === 'cycle_translation_target') return { targets, active_target: 'ja' }
  })
  mockIPC(ipc, { shouldMockEvents: true })
  render(<Onboarding />)
  const box = (await screen.findByRole('textbox', {
    name: 'Text to select',
  })) as HTMLTextAreaElement
  const source = box.value
  expect(source.length).toBeGreaterThan(0)
  expect(box.selectionEnd - box.selectionStart).toBe(source.length)
  await act(() => emit('onboarding:translation_started', 7))
  const pill = render(<TranslatePillLanguage />)
  await user.click(screen.getByTestId('translate-pill-name'))
  expect(ipc.mock.calls.filter(([cmd]) => cmd === 'cycle_translation_target')).toHaveLength(1)
  expect(screen.getByTestId('translate-pill-name')).toHaveTextContent('日本語')
  expect(box).toHaveFocus()
  pill.unmount()
  await act(() => emit('pipeline:state', 'polishing'))
  await act(() => emit('onboarding:translation_preview_ready', 7))
  const translated = '会議は午後三時です。'
  render(
    <SelectionTranslation
      offer={{ text: translated, sourceText: source, targetLang: 'ja', selectionSession: 7 }}
      expanded={false}
      onToggleExpanded={vi.fn()}
      onMeasure={vi.fn()}
      onError={vi.fn()}
    />,
  )
  expect(screen.getByText(translated)).toBeVisible()
  expect(box).toHaveValue(source)
  expect(screen.getByRole('button', { name: 'Next' })).toBeDisabled()
  await user.click(screen.getByRole('button', { name: 'Apply' }))
  expect(ipc).toHaveBeenCalledWith('resolve_translation_preview', { id: 7, apply: true })
  const result = { kind: 'translate_selection', source, target: 'ja', text: translated }
  await act(() => emit('onboarding:translation_result', { ...result, sessionId: 6 }))
  expect(box).toHaveValue(source)
  await act(() => emit('onboarding:translation_result', { ...result, sessionId: 7 }))
  expect(box).toHaveValue(translated)
  expect(ipc).toHaveBeenCalledWith('confirm_tutorial_selection_replacement', {
    id: 7,
    applied: true,
  })
  await waitFor(() => expect(screen.getByRole('button', { name: 'Next' })).toBeEnabled())
})

it('presents the Ask card without moving focus, supports keyboard actions and clears on native dismissal', async () => {
  const user = userEvent.setup()
  mockWindows('ask')
  const ipc = vi.fn()
  mockIPC(ipc, { shouldMockEvents: true })
  render(
    <>
      <input aria-label="Editor" />
      <AskPanel />
    </>,
  )
  const editor = screen.getByRole('textbox', { name: 'Editor' })
  editor.focus()
  await waitFor(() =>
    expect(ipc).toHaveBeenCalledWith('take_pending_ask_message', expect.anything()),
  )
  await act(() =>
    emit('ask:result', {
      question: 'Translate',
      answer: 'Bonjour',
      intent: 'translate_selection',
      output: 'translation',
      translationTarget: 'fr',
      usedSelectedText: true,
    }),
  )
  expect(await screen.findByRole('dialog')).toBeVisible()
  expect(editor).toHaveFocus()
  expect(ipc.mock.calls.some(([cmd]) => cmd === 'focus_ask_panel')).toBe(false)
  await user.tab()
  expect(screen.getByRole('button', { name: /close/i })).toHaveFocus()
  await user.tab()
  expect(screen.getByRole('button', { name: /replace the highlight/i })).toHaveFocus()
  await user.tab()
  expect(screen.getByRole('button', { name: 'Copy' })).toHaveFocus()
  await user.keyboard('{Enter}')
  expect(ipc).toHaveBeenCalledWith('copy_ask_text', { text: 'Bonjour' })
  await act(() => emit('ask:panel_closed'))
  expect(screen.queryByRole('dialog')).toBeNull()
})

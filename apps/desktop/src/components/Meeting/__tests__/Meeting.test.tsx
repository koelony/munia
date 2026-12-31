import { cloudIntegrationEnabled } from '../../../lib/cloudIntegration'
import { CLOUD_HOST } from '../../../lib/hostedInference'
import { useAppStore } from '../../../stores/appStore'
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import i18n from '../../../i18n'
import { useRoute } from '../../../lib/router'
import { openPrivacySettings, requestMicrophonePermission } from '../../../lib/tauri'
import { toast } from '../../toast-service'
import { MeetingNav, MeetingProvider, MeetingSettings } from '../index'
import MeetingPage from '../MeetingPage'
import type { Meeting } from '../meeting'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn() }))
vi.mock('@tauri-apps/plugin-clipboard-manager', () => ({ writeText: vi.fn() }))
vi.mock('../../../lib/tauri', () => ({
  openPrivacySettings: vi.fn(),
  requestMicrophonePermission: vi.fn(),
}))
vi.mock('../../toast-service', () => ({ toast: { success: vi.fn(), error: vi.fn() } }))

const idle: Meeting = {
  enabled: true,
  mic: true,
  phase: 'idle',
  elapsedMs: 0,
  lines: [],
  minutes: '',
  error: null,
}
const disabled: Meeting = { ...idle, enabled: false, mic: false }
const result: Meeting = {
  ...idle,
  phase: 'done',
  elapsedMs: 3_606_000,
  minutes: 'Review on Monday.\n• Bring drafts.',
  lines: [
    { mic: false, startMs: 3_600_000, endMs: 3_606_000, text: 'Bring drafts.' },
    { mic: true, speaker: 8, startMs: 2000, endMs: 4800, text: 'Monday.' },
    { mic: false, speaker: 1, startMs: 1000, endMs: 4000, text: 'When?' },
  ],
}
let current: Meeting
const unlisten = vi.fn()

function WindowContent() {
  const { route } = useRoute()
  return (
    <MeetingProvider>
      <MeetingNav />
      {route === 'meeting' ? <MeetingPage /> : <MeetingSettings />}
    </MeetingProvider>
  )
}

async function open(meeting: Meeting, route = 'meeting') {
  current = meeting
  window.location.hash = '#/' + route
  await act(async () => {
    render(<WindowContent />)
  })
}

async function changed(next: Meeting) {
  current = next
  const [event, refresh] = vi.mocked(listen).mock.calls[0]
  expect(event).toBe('meeting-changed')
  await act(async () => {
    refresh({ event, id: 1, payload: undefined })
  })
}

function button(name: string | RegExp) {
  return screen.getByRole('button', { name })
}

async function click(target: HTMLElement) {
  await act(async () => {
    fireEvent.click(target)
  })
}

beforeEach(() => {
  vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('MacIntel')
  vi.mocked(listen).mockResolvedValue(unlisten)
  vi.mocked(invoke).mockImplementation(async () => current)
  vi.mocked(requestMicrophonePermission).mockResolvedValue('granted')
})

afterEach(async () => {
  await act(async () => {
    cleanup()
  })
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.resetAllMocks()
  window.location.hash = ''
  await i18n.changeLanguage('en')
})

it('explains both sources before opt-in and shows the selected input before recording', async () => {
  await open(disabled, 'settings')
  const enable = screen.getByRole('switch')
  expect(enable).toHaveAccessibleName('Enable meeting notes')
  expect(enable).toHaveAttribute('aria-checked', 'false')
  expect(enable).toHaveAccessibleDescription(
    /consent.*microphone and system audio.*other apps.*speech service.*AI service.*memory only.*microphone access first, then system audio/,
  )
  expect(requestMicrophonePermission).not.toHaveBeenCalled()
  expect(screen.queryByRole('button', { name: 'Meeting notes' })).toBeNull()
  expect([...document.querySelectorAll('kbd')].map((k) => k.title)).toEqual([
    'Command',
    'Option',
    'Shift',
    'M',
  ])
  current = idle
  await click(enable)
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: true })
  expect(requestMicrophonePermission).toHaveBeenCalledOnce()
  expect(screen.getByRole('switch')).toHaveAttribute('aria-checked', 'true')
  await click(button('Meeting notes'))
  expect(await screen.findByRole('heading', { name: 'Meeting notes' })).toBeVisible()
  expect(button('Start recording')).toBeEnabled()
  expect(screen.queryByRole('switch')).toBeNull()
  expect(screen.getByText('System audio and microphone')).toBeVisible()
  expect(screen.getByText('Input device: System default')).toBeVisible()
  const config = useAppStore.getState().config
  try {
    act(() => useAppStore.setState({ config: { ...config, input_device: 'USB Headset' } }))
    expect(screen.getByText('Input device: USB Headset')).toBeVisible()
  } finally {
    act(() => useAppStore.setState({ config }))
  }
  expect(screen.getByText(/macOS 13/)).toBeVisible()
  expect(screen.getByText(/selected speech and AI services/)).toBeVisible()
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
})

it('blocks Windows denials but allows access to be determined when capture opens', async () => {
  vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('Win32')
  await open(disabled, 'settings')
  expect([...document.querySelectorAll('kbd')].map((k) => k.title)).toEqual([
    'Control',
    'Alt',
    'Shift',
    'M',
  ])
  expect(screen.getByText('Ctrl')).toBeVisible()
  expect(screen.queryByText(/macOS/)).toBeNull()
  const enable = screen.getByRole('switch')
  vi.mocked(requestMicrophonePermission).mockResolvedValueOnce('denied')
  await click(enable)
  expect(toast.error).toHaveBeenCalledWith(expect.stringContaining('Let desktop apps access'))
  expect(enable).toHaveAttribute('aria-checked', 'false')
  expect(invoke).not.toHaveBeenCalledWith('meeting_configure', expect.anything())
  vi.mocked(requestMicrophonePermission).mockResolvedValueOnce('not_determined')
  current = idle
  await click(enable)
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: true })
  expect(enable).toHaveAttribute('aria-checked', 'true')
  await click(button('Open notes'))
  expect(await screen.findByText('Input device: System default')).toBeVisible()
  expect(screen.queryByRole('switch')).toBeNull()
  expect(screen.queryByText(/macOS/)).toBeNull()
})

it('reflects shortcut events off-page, polls only while active, and releases the listener', async () => {
  vi.useFakeTimers()
  await open(idle, 'settings')
  await changed({ ...idle, phase: 'recording', elapsedMs: 44000 })
  expect(button(/Meeting notes.*Recording.*00:44/)).toBeVisible()
  expect(screen.getByRole('switch')).toBeDisabled()
  current = { ...current, elapsedMs: 45000 }
  await act(async () => vi.advanceTimersByTimeAsync(1000))
  expect(button(/Recording.*00:45/)).toBeVisible()
  await changed(result)
  vi.mocked(invoke).mockClear()
  await act(async () => vi.advanceTimersByTimeAsync(2000))
  expect(invoke).not.toHaveBeenCalled()
  await act(async () => {
    cleanup()
  })
  expect(unlisten).toHaveBeenCalledOnce()
})

it('starts and stops manually, and confirms discarding a pending meeting', async () => {
  await open(idle)
  current = { ...idle, phase: 'starting' }
  await click(button('Start recording'))
  expect(invoke).toHaveBeenCalledWith('meeting_control', { action: 'start' })
  expect(button('Cancel')).toBeEnabled()
  await changed({ ...current, phase: 'recording' })
  current = { ...current, phase: 'processing' }
  await click(button('Stop recording'))
  expect(invoke).toHaveBeenCalledWith('meeting_control', { action: 'stop' })
  await click(button('Cancel'))
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', { action: 'cancel' })
  current = idle
  await click(button('Discard'))
  expect(invoke).toHaveBeenCalledWith('meeting_control', { action: 'cancel' })
  expect(button('Start recording')).toBeVisible()
})

it('keeps results when switched off, copies localized text in time order and requires explicit clear', async () => {
  const storage = vi.spyOn(Storage.prototype, 'setItem')
  await i18n.changeLanguage('zh-Hant')
  await open({ ...result, enabled: false })
  expect(screen.queryByRole('button', { name: '開始錄音' })).toBeNull()
  expect(screen.getAllByRole('listitem').map((li) => li.textContent)).toEqual([
    '講者 100:01–00:04When?',
    '麥克風 800:02–00:04Monday.',
    '系統音訊1:00:00–1:00:06Bring drafts.',
  ])
  expect(writeText).not.toHaveBeenCalled()
  await click(button('複製逐字稿'))
  expect(writeText).toHaveBeenCalledWith(
    '[00:01–00:04] 講者 1 · When?\n[00:02–00:04] 麥克風 8 · Monday.\n[1:00:00–1:00:06] 系統音訊 · Bring drafts.',
  )
  await click(button('複製會議摘要'))
  expect(writeText).toHaveBeenCalledWith(result.minutes)
  await click(button('清除'))
  await click(button('保留'))
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', { action: 'clear' })
  await click(button('清除'))
  current = disabled
  await click(button('清除'))
  expect(invoke).toHaveBeenCalledWith('meeting_control', { action: 'clear' })
  expect(screen.queryByText('When?')).toBeNull()
  expect(storage).not.toHaveBeenCalled()
})

it('does not let a late status response restore cleared content', async () => {
  await open(result)
  let finish!: (value: Meeting) => void
  vi.mocked(invoke).mockReturnValueOnce(
    new Promise((resolve) => {
      finish = resolve
    }),
  )
  fireEvent.focus(window)
  await click(button('Clear'))
  current = idle
  await click(button('Clear'))
  await act(async () => {
    finish(result)
  })
  expect(button('Start recording')).toBeVisible()
  expect(screen.queryByText('Monday.')).toBeNull()
})

it('preserves partial results after a summary error and never shows raw failures', async () => {
  await open({ ...result, phase: 'error', error: 'summary', minutes: '' })
  expect(screen.getByRole('alert')).toHaveTextContent(/AI polish/)
  expect(screen.queryByRole('button', { name: 'Start recording' })).toBeNull()
  vi.mocked(writeText).mockRejectedValueOnce('sensitive response')
  await click(button('Copy transcript'))
  expect(toast.error).toHaveBeenCalledWith('Couldn’t copy to the clipboard.')
  await changed({ ...idle, phase: 'error', error: 'sensitive response' })
  expect(screen.getByRole('alert')).toHaveTextContent('Couldn’t complete this action.')
  vi.mocked(invoke).mockRejectedValueOnce('sensitive response')
  await click(button('Start recording'))
  expect(toast.error).toHaveBeenLastCalledWith('Couldn’t complete this action. Try again.')
  expect(screen.queryByText(/sensitive response/)).toBeNull()
})

it('links remote users to Speech before recording or requesting mic access', async () => {
  const config = useAppStore.getState().config
  const preset = { ...config.speech_presets[0], id: 'cloud-test', kind: 'relay' as const }
  useAppStore.setState({
    config: { ...config, active_speech_preset_id: preset.id, speech_presets: [preset] },
  })
  try {
    await open(idle)
    expect(screen.getByRole('alert')).toHaveTextContent('This device')
    expect(screen.getByRole('link')).toHaveAttribute('href', '#/settings?pane=stt')
    expect(screen.queryByRole('button', { name: 'Start recording' })).toBeNull()
    expect(requestMicrophonePermission).not.toHaveBeenCalled()
  } finally {
    await act(async () => {
      useAppStore.setState({ config })
    })
  }
})

it.runIf(cloudIntegrationEnabled())(
  'allows Cloud with an upfront notice of uploads and limits',
  async () => {
    const config = useAppStore.getState().config
    const preset = {
      ...config.speech_presets[0],
      id: CLOUD_HOST,
      kind: 'relay' as const,
      model: CLOUD_HOST,
      base_url: CLOUD_HOST,
    }
    useAppStore.setState({
      config: { ...config, active_speech_preset_id: preset.id, speech_presets: [preset] },
    })
    try {
      await open(idle)
      expect(button('Start recording')).toBeEnabled()
      expect(screen.getByText(/Account limits apply/)).toHaveTextContent('Cloud')
      expect(screen.queryByRole('alert')).toBeNull()
    } finally {
      await act(async () => {
        useAppStore.setState({ config })
      })
    }
  },
)

it('keeps meetings off until system audio access is granted and lets the user retry', async () => {
  await open(disabled, 'settings')
  const enable = screen.getByRole('switch', { name: 'Enable meeting notes' })
  current = { ...disabled, error: 'access' }
  await click(enable)
  expect(enable).toHaveAttribute('aria-checked', 'false')
  vi.mocked(openPrivacySettings).mockResolvedValue(undefined)
  await click(button(/open.*settings/i))
  expect(openPrivacySettings).toHaveBeenCalledWith('screenRecording')
  current = idle
  await click(enable)
  expect(enable).toHaveAttribute('aria-checked', 'true')
  expect(screen.queryByRole('button', { name: /open.*settings/i })).toBeNull()
  expect(requestMicrophonePermission).toHaveBeenCalledTimes(2)
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
})

it.each(['denied', 'not_determined'] as const)(
  'skips system audio authorization when macOS microphone access is %s',
  async (permission) => {
    await open(disabled)
    const enable = screen.getByRole('switch')
    vi.mocked(requestMicrophonePermission).mockResolvedValueOnce(permission)
    await click(enable)
    expect(enable).toHaveAttribute('aria-checked', 'false')
    expect(enable).toBeEnabled()
    expect(toast.error).toHaveBeenCalledWith(expect.stringContaining('Microphone access'))
    expect(invoke).not.toHaveBeenCalledWith('meeting_configure', expect.anything())
    expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
  },
)

it('waits for the microphone before requesting system audio and disables without prompting', async () => {
  await open(disabled, 'settings')
  const enable = screen.getByRole('switch')
  let grant!: () => void
  vi.mocked(requestMicrophonePermission).mockReturnValueOnce(
    new Promise((resolve) => {
      grant = () => resolve('granted')
    }),
  )
  await click(enable)
  expect(requestMicrophonePermission).toHaveBeenCalledOnce()
  expect(enable).toBeDisabled()
  expect(enable).toHaveAttribute('aria-checked', 'false')
  expect(invoke).not.toHaveBeenCalledWith('meeting_configure', expect.anything())
  current = idle
  await act(async () => grant())
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: true })
  expect(enable).toHaveAttribute('aria-checked', 'true')
  current = disabled
  await click(enable)
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: false })
  expect(enable).toHaveAttribute('aria-checked', 'false')
  expect(requestMicrophonePermission).toHaveBeenCalledOnce()
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
})

it('shows each source independently, even when one track is silent', async () => {
  await open({ ...idle, phase: 'recording', levels: [60, 0] })
  expect(screen.getByRole('meter', { name: 'System audio' })).toHaveAttribute('aria-valuenow', '60')
  expect(screen.getByRole('meter', { name: 'Microphone' })).toHaveAttribute('aria-valuenow', '0')
  const update = vi.mocked(listen).mock.calls.find(([name]) => name === 'meeting-levels')![1]
  await act(async () => update({ event: 'meeting-levels', id: 2, payload: [0, 85] }))
  expect(screen.getByRole('meter', { name: 'Microphone' })).toHaveAttribute('aria-valuenow', '85')
  expect(screen.getByRole('meter', { name: 'System audio' })).toHaveAttribute('aria-valuenow', '0')
})

it('hides possible mic echoes from display and copy until explicitly revealed', async () => {
  const echo = { mic: true, startMs: 1000, endMs: 4000, text: 'A duplicate', echo: true }
  await open({ ...result, lines: [...result.lines, echo] })
  expect(screen.queryByText(echo.text)).toBeNull()
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(expect.not.stringContaining(echo.text))
  await click(button(/Show possible mic echoes/))
  expect(screen.getByText(echo.text)).toBeInTheDocument()
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(expect.stringContaining(echo.text))
  await click(button(/Hide possible mic echoes/))
  expect(screen.queryByText(echo.text)).toBeNull()
})

it('groups only finished turns in time order, splitting at revealed echoes', async () => {
  const lines = [
    { mic: false, speaker: 1, startMs: 5900, endMs: 7000, text: ' model.' },
    { mic: true, speaker: 1, startMs: 1200, endMs: 2900, text: 'Bleed', echo: true },
    { mic: false, speaker: 1, startMs: 3100, endMs: 4500, text: '試下' },
    { mic: false, speaker: 1, startMs: 1100, endMs: 3000, text: '聽日，' },
    { mic: false, speaker: 1, startMs: 4600, endMs: 5700, text: 'the new ' },
    { mic: true, speaker: 1, startMs: 7000, endMs: 8000, text: 'OK' },
    { mic: true, speaker: 1, startMs: 8100, endMs: 9000, text: '，好。' },
  ]
  const original = structuredClone(lines)
  await open({ ...idle, phase: 'recording', lines })
  expect(screen.getAllByRole('listitem')).toHaveLength(6)
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(
    expect.stringContaining('[00:03–00:04] Speaker 1 · 試下'),
  )
  await changed({ ...result, lines })
  expect(screen.getAllByRole('listitem').map((li) => li.textContent)).toEqual([
    'Speaker 100:01–00:07聽日，試下 the new model.',
    'Microphone 100:07–00:09OK，好。',
  ])
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(
    '[00:01–00:07] Speaker 1 · 聽日，試下 the new model.\n[00:07–00:09] Microphone 1 · OK，好。',
  )
  await click(button(/Show possible mic echoes/))
  expect(screen.getAllByRole('listitem')).toHaveLength(4)
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(
    expect.stringContaining(
      '聽日，\n[00:01–00:02] Possible echo · Bleed\n[00:03–00:07] Speaker 1 · 試下 the new model.',
    ),
  )
  expect(lines).toEqual(original)
})

it('regroups around a manually marked echo and restores the interruption on undoing it', async () => {
  const lines = [
    { mic: false, speaker: 2, startMs: 1100, endMs: 5300, text: 'See' },
    { mic: true, speaker: 1, startMs: 1200, endMs: 2000, text: 'See' },
    { mic: false, speaker: 2, startMs: 2200, endMs: 3400, text: 'you.' },
  ]
  await open({ ...result, lines })
  expect(screen.getAllByRole('listitem')).toHaveLength(3)
  await click(button('Review & edit'))
  await click(screen.getByRole('checkbox', { name: 'Possible echo' }))
  await click(button('Done'))
  expect(screen.getByText('See you.')).toBeVisible()
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith('[00:01–00:05] Speaker 2 · See you.')
  await click(button('Review & edit'))
  await click(button(/Show possible mic echoes/))
  await click(screen.getByRole('checkbox', { name: 'Possible echo' }))
  await click(button('Done'))
  expect(screen.getAllByRole('listitem')).toHaveLength(3)
})

it('keeps distinct and unnumbered voices separate even with identical display names', async () => {
  const lines = [1, 2, 1, null, undefined].map((speaker, i) => ({
    mic: false,
    speaker,
    startMs: i * 1000,
    endMs: (i + 1) * 1000,
    text: 'Turn ' + i,
  }))
  await open({ ...result, lines })
  await click(button('Review & edit'))
  for (const name of ['Speaker 1', 'Speaker 2', 'System audio']) {
    fireEvent.change(screen.getByRole('textbox', { name }), { target: { value: 'Alex' } })
  }
  await click(button('Done'))
  expect(screen.getAllByRole('listitem')).toHaveLength(5)
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(
    lines.map((line, i) => '[00:0' + i + '–00:0' + (i + 1) + '] Alex · ' + line.text).join('\n'),
  )
})

it('keeps original turns editable and copies paragraphs after text and speaker corrections', async () => {
  const lines = [
    { mic: true, speaker: 1, startMs: 1450, endMs: 2600, text: 'Please' },
    { mic: true, speaker: 1, startMs: 2750, endMs: 3900, text: 'wait.' },
    { mic: true, speaker: 2, startMs: 4300, endMs: 5800, text: 'until Friday.' },
    { mic: false, speaker: 1, startMs: 6000, endMs: 7100, text: 'Sure.' },
  ]
  await open({ ...result, phase: 'error', error: 'summary', minutes: '', lines })
  expect(screen.getByText('Please wait.')).toBeVisible()
  await click(button('Review & edit'))
  const assign = (name: string, value: string) =>
    fireEvent.change(screen.getByRole('combobox', { name }), { target: { value } })
  fireEvent.change(screen.getByDisplayValue('wait.'), { target: { value: 'hold' } })
  assign('00:02–00:03', 'Microphone 2')
  assign('00:06–00:07', 'Microphone 2')
  expect(screen.getAllByRole('combobox')).toHaveLength(4)
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(
    '[00:01–00:02] Microphone 1 · Please\n[00:02–00:05] Microphone 2 · hold until Friday.\n[00:06–00:07] Microphone 2 · Sure.',
  )
  await click(button('Done'))
  expect(screen.getByText('hold until Friday.')).toBeVisible()
  await click(button('Review & edit'))
  expect(screen.getByDisplayValue('hold')).toHaveAccessibleName('Microphone 2 00:02–00:03')
  expect(screen.getByDisplayValue('until Friday.')).toHaveAccessibleName('Microphone 2 00:04–00:05')
  assign('00:02–00:03', 'Microphone 1')
  await click(button('Done'))
  expect(screen.getByText('Please hold')).toBeVisible()
  expect(lines[1]).toEqual({ mic: true, speaker: 1, startMs: 2750, endMs: 3900, text: 'wait.' })
})

it('keeps separate microphone voices, edits names and terms, and forgets them on clear', async () => {
  const meeting = {
    ...result,
    minutes: 'Speaker 1 and Microphone 1 discussed Oak Lane.',
    lines: [
      { mic: false, speaker: 1, startMs: 1000, endMs: 2000, text: 'Oak Lane' },
      { mic: true, speaker: 1, startMs: 3000, endMs: 4000, text: 'Sure.' },
      { mic: true, speaker: 2, startMs: 5000, endMs: 6000, text: 'Yes.' },
      { mic: true, speaker: 3, startMs: 1000, endMs: 2000, text: 'An echo', echo: true },
    ],
  }
  await open(meeting)
  expect(screen.getByText('Speaker estimate · 3')).toBeVisible()
  await click(button('Review & edit'))
  const input = (name: string, value: string) =>
    fireEvent.change(screen.getByRole('textbox', { name }), { target: { value } })
  input('Speaker 1', 'Robin')
  input('Microphone 1', 'Sam')
  input('Find term', 'Oak Lane')
  input('Replace with', 'Oak Lane Studio')
  await click(button('Replace all (2)'))
  await click(button('Undo'))
  expect(screen.getByDisplayValue('Oak Lane')).toBeVisible()
  input('Find term', 'Oak Lane')
  input('Replace with', 'Oak Lane Studio')
  await click(button('Replace all (2)'))
  await click(button('Add speaker'))
  input('Speaker 2', 'Alex')
  fireEvent.change(screen.getByRole('combobox', { name: '00:05–00:06' }), {
    target: { value: 'Speaker 2' },
  })
  await click(button('Done'))
  await changed(meeting)
  await click(button('Copy minutes'))
  expect(writeText).toHaveBeenLastCalledWith('Robin and Sam discussed Oak Lane Studio.')
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(
    '[00:01–00:02] Robin · Oak Lane Studio\n[00:03–00:04] Sam · Sure.\n[00:05–00:06] Alex · Yes.',
  )
  await click(button('Clear'))
  current = idle
  await click(button('Clear'))
  await changed(meeting)
  expect(screen.queryByText('Robin')).toBeNull()
  expect(screen.getByText('Oak Lane')).toBeVisible()
})

it('expands either document independently and restores the other', async () => {
  // jsdom has no native dialog methods.
  const proto = HTMLDialogElement.prototype
  const original = Object.getOwnPropertyDescriptors(proto)
  Object.defineProperties(proto, {
    showModal: {
      configurable: true,
      value(this: HTMLDialogElement) {
        this.open = true
      },
    },
    close: {
      configurable: true,
      value(this: HTMLDialogElement) {
        this.open = false
      },
    },
  })
  try {
    await open(result)
    for (const index of [0, 1]) {
      await click(screen.getAllByRole('button', { name: 'Expand' })[index])
      expect(screen.getByRole('dialog')).toBeVisible()
      await click(button('Restore'))
      expect(screen.queryByRole('dialog')).toBeNull()
    }
  } finally {
    for (const key of ['showModal', 'close'] as const) {
      if (original[key]) Object.defineProperty(proto, key, original[key])
      else Reflect.deleteProperty(proto, key)
    }
  }
})

it('restores only a selected microphone turn and excludes the remaining echo from copies', async () => {
  const echoes = [1000, 2000].map((startMs, i) => ({
    mic: true,
    speaker: i + 1,
    startMs,
    endMs: startMs + 500,
    echo: true,
    text: 'Voice ' + i,
  }))
  await open({ ...result, lines: [...result.lines, ...echoes] })
  await click(button('Review & edit'))
  await click(button(/Show possible mic echoes/))
  const options = screen.getAllByRole('checkbox', { name: 'Possible echo' })
  await click(options.find((o) => o.hasAttribute('checked'))!)
  await click(button('Done'))
  await click(button(/Hide possible mic echoes/))
  await click(button('Copy transcript'))
  expect(writeText).toHaveBeenLastCalledWith(expect.stringContaining('Voice 0'))
  expect(writeText).toHaveBeenLastCalledWith(expect.not.stringContaining('Voice 1'))
})

it('shows Download recording only once finished with a recording and exports via backend', async () => {
  await open({ ...idle, phase: 'recording', hasRecording: true, lines: result.lines })
  expect(screen.queryByRole('button', { name: 'Download recording' })).toBeNull()

  await changed({ ...result, hasRecording: false })
  expect(screen.queryByRole('button', { name: 'Download recording' })).toBeNull()

  await changed({ ...result, hasRecording: true })
  const download = button('Download recording')
  expect(download).toBeVisible()

  vi.mocked(invoke).mockResolvedValueOnce('meeting-2026-12-31.m4a')
  await click(download)
  expect(invoke).toHaveBeenCalledWith('export_meeting_recording')
  expect(toast.success).toHaveBeenCalledWith('Recording saved.')

  vi.mocked(invoke).mockResolvedValueOnce(null)
  await click(download)
  expect(toast.success).toHaveBeenCalledTimes(1)
  expect(toast.error).not.toHaveBeenCalled()

  vi.mocked(invoke).mockRejectedValueOnce('failed')
  await click(download)
  expect(toast.error).toHaveBeenCalledWith('Couldn’t save the recording.')
})

it('keeps same-speaker turns separate in finished view when separated by more than 10 seconds', async () => {
  const lines = [
    { mic: false, speaker: 1, startMs: 1000, endMs: 4000, text: 'First point.' },
    { mic: false, speaker: 1, startMs: 16_000, endMs: 19_000, text: 'Second point.' },
  ]
  await open({ ...result, lines })
  expect(screen.getAllByRole('listitem').map((li) => li.textContent)).toEqual([
    'Speaker 100:01–00:04First point.',
    'Speaker 100:16–00:19Second point.',
  ])
})

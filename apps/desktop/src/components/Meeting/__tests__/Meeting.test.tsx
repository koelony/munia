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
  mic: false,
  phase: 'idle',
  elapsedMs: 0,
  lines: [],
  minutes: '',
  error: null,
}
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

it('explains collection and retention before opt-in, without starting a meeting or opening the mic', async () => {
  await open({ ...idle, enabled: false }, 'settings')
  const enable = screen.getByRole('switch', { name: 'Enable meeting notes' })
  expect(enable).toHaveAttribute('aria-checked', 'false')
  expect(enable).toHaveAccessibleDescription(
    /consent.*other apps.*microphone.*speech service.*AI service.*memory only/,
  )
  expect(screen.queryByRole('button', { name: 'Meeting notes' })).toBeNull()
  expect([...document.querySelectorAll('kbd')].map((k) => k.title)).toEqual([
    'Command',
    'Option',
    'Shift',
    'M',
  ])
  current = idle
  await click(enable)
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: true, mic: false })
  expect(requestMicrophonePermission).not.toHaveBeenCalled()
  await click(button('Meeting notes'))
  expect(await screen.findByRole('heading', { name: 'Meeting notes' })).toBeVisible()
  expect(button('Start recording')).toBeEnabled()
  expect(screen.getByText(/macOS 13/)).toBeVisible()
  expect(screen.getByText(/selected speech and AI services/)).toBeVisible()
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
})

it('uses Windows key names and only adds the mic after permission', async () => {
  vi.spyOn(window.navigator, 'platform', 'get').mockReturnValue('Win32')
  await open(idle)
  expect([...document.querySelectorAll('kbd')].map((k) => k.title)).toEqual([
    'Control',
    'Alt',
    'Shift',
    'M',
  ])
  expect(screen.getByText('Ctrl')).toBeVisible()
  expect(screen.queryByText(/macOS/)).toBeNull()
  const mic = screen.getByRole('switch', { name: 'Include microphone' })
  vi.mocked(requestMicrophonePermission).mockResolvedValueOnce('denied')
  await click(mic)
  expect(toast.error).toHaveBeenCalled()
  expect(invoke).not.toHaveBeenCalledWith('meeting_configure', expect.anything())
  current = { ...idle, mic: true }
  await click(mic)
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: true, mic: true })
  expect(mic).toHaveAttribute('aria-checked', 'true')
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
    '麥克風00:02–00:04Monday.',
    '系統音訊1:00:00–1:00:06Bring drafts.',
  ])
  expect(writeText).not.toHaveBeenCalled()
  await click(button('複製逐字稿'))
  expect(writeText).toHaveBeenCalledWith(
    '[00:01–00:04] 講者 1 · When?\n[00:02–00:04] 麥克風 · Monday.\n[1:00:00–1:00:06] 系統音訊 · Bring drafts.',
  )
  await click(button('複製會議摘要'))
  expect(writeText).toHaveBeenCalledWith(result.minutes)
  await click(button('清除'))
  await click(button('保留'))
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', { action: 'clear' })
  await click(button('清除'))
  current = { ...idle, enabled: false }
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
  await open({ ...idle, enabled: false }, 'settings')
  const enable = screen.getByRole('switch', { name: 'Enable meeting notes' })
  current = { ...idle, enabled: false, error: 'access' }
  await click(enable)
  expect(enable).toHaveAttribute('aria-checked', 'false')
  vi.mocked(openPrivacySettings).mockResolvedValue(undefined)
  await click(button(/open.*settings/i))
  expect(openPrivacySettings).toHaveBeenCalledWith('screenRecording')
  current = idle
  await click(enable)
  expect(enable).toHaveAttribute('aria-checked', 'true')
  expect(screen.queryByRole('button', { name: /open.*settings/i })).toBeNull()
  expect(requestMicrophonePermission).not.toHaveBeenCalled()
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
})

it('requests the optional microphone before screen authorization and never starts a stream on enable', async () => {
  await open({ ...idle, enabled: false }, 'settings')
  const choose = screen.getByRole('switch', { name: 'Include microphone' })
  vi.mocked(requestMicrophonePermission).mockResolvedValueOnce('denied')
  await click(choose)
  expect(choose).toHaveAttribute('aria-checked', 'false')
  await click(choose)
  expect(choose).toHaveAttribute('aria-checked', 'true')
  expect(invoke).not.toHaveBeenCalledWith('meeting_configure', expect.anything())
  current = { ...idle, mic: true }
  await click(screen.getByRole('switch', { name: 'Enable meeting notes' }))
  expect(invoke).toHaveBeenCalledWith('meeting_configure', { enabled: true, mic: true })
  expect(invoke).not.toHaveBeenCalledWith('meeting_control', expect.anything())
})

it('shows each source independently, even when one track is silent', async () => {
  await open({ ...idle, phase: 'recording', mic: true, levels: [60, 0] })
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

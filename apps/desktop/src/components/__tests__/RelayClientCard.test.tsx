import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { AccountPage } from '../AccountPage'
import { RelayClientCard } from '../RelayClientCard'
import { SpeechEngineChoice } from '../Speech/SpeechEngineChoice'
import { RELAY_SPEECH_PRESET_ID, useAppStore } from '../../stores/appStore'
import type { RelayClientStatus } from '../../lib/relayClient'
import { translate } from '../../test-utils/i18nMock'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn().mockResolvedValue(() => {}) }))
vi.mock('@tauri-apps/plugin-clipboard-manager', () => ({
  writeText: vi.fn().mockResolvedValue(undefined),
}))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))

afterEach(() => {
  cleanup()
  localStorage.clear()
  window.location.hash = ''
  useAppStore.setState(useAppStore.getInitialState())
  vi.mocked(invoke).mockReset()
})

const CLIENT_ID = 'c'.repeat(64)
const HOST_ID = 'a'.repeat(64)

function enableRelayDev(os: 'macos' | 'windows' | 'linux' = 'macos') {
  useAppStore.setState({
    platformCapabilities: {
      os,
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
      relayDev: true,
      accountDev: true,
    },
  })
}

function baseStatus(overrides: Partial<RelayClientStatus> = {}): RelayClientStatus {
  return {
    clientEndpointId: CLIENT_ID,
    registered: false,
    deviceName: null,
    relayUrl: 'https://relay-dev.koelony.com',
    pendingPairingId: null,
    pendingHostId: null,
    pendingHostName: null,
    decision: null,
    approvedHostId: null,
    approvedHostName: null,
    forceRelay: false,
    lastPath: null,
    lastPathLabel: null,
    usingForSpeech: false,
    speechVerified: false,
    ...overrides,
  }
}

it('opens Account for registration and selects a ready host without per-pairing approval', async () => {
  enableRelayDev()
  localStorage.setItem('account-user', 'demo')
  let admit!: () => void
  const admission = new Promise<void>((resolve) => {
    admit = resolve
  })
  let state = baseStatus()
  vi.mocked(invoke).mockImplementation(async (cmd) => {
    if (cmd === 'relay_client_status') return state
    if (cmd === 'cloud_account')
      return {
        devices: [
          {
            endpoint: HOST_ID,
            name: 'Workstation',
            role: 'host',
            seen: Date.now() / 1000,
            speechReady: true,
          },
          { endpoint: CLIENT_ID, name: 'Second client', role: 'client', seen: Date.now() / 1000 },
        ],
      }
    if (cmd === 'relay_client_request_pairing') {
      state = { ...state, approvedHostId: HOST_ID, approvedHostName: 'Workstation' }
      return state
    }
    if (cmd === 'relay_client_test_connection') {
      await admission
      return { hostEndpointId: HOST_ID, pathLabel: 'Connected via Koelony relay' }
    }
    if (cmd === 'relay_client_use_for_speech')
      return { ...state, usingForSpeech: true, speechVerified: true }
    throw Error(String(cmd))
  })
  const first = render(<RelayClientCard />)
  fireEvent.click(await screen.findByRole('button', { name: 'Register this device' }))
  expect(window.location.hash).toBe('#/account')
  first.unmount()
  state = baseStatus({ registered: true })
  render(<RelayClientCard />)
  fireEvent.click(await screen.findByRole('button', { name: 'Use this host' }))
  expect(await screen.findByRole('status')).toHaveTextContent(/^Connecting…$/)
  expect(screen.queryByText('Selected')).toBeNull()
  expect(invoke).not.toHaveBeenCalledWith('relay_client_use_for_speech', { enabled: true })
  admit()
  expect(await screen.findByText('Selected')).toBeVisible()
  expect(screen.queryByText('Second client')).toBeNull()
  expect(screen.queryByRole('switch', { name: 'Force relay' })).toBeNull()
  expect(invoke).toHaveBeenCalledWith(
    'relay_client_request_pairing',
    expect.objectContaining({ hostEndpointId: HOST_ID }),
  )
  expect(invoke).toHaveBeenCalledWith('relay_client_use_for_speech', { enabled: true })
  fireEvent.click(screen.getByRole('button', { name: 'Test connection' }))
  await waitFor(() => expect(screen.getByText('Connected via Koelony relay')).toBeVisible())
})

it('shows active Relay Host status in Speech settings and supports Test connection', async () => {
  const initial = useAppStore.getState().config
  const relayPreset = {
    id: RELAY_SPEECH_PRESET_ID,
    name: 'Workstation',
    kind: 'relay' as const,
    base_url: 'https://relay-dev.koelony.com',
    model: HOST_ID,
    model_file: '',
    language: 'auto',
    builtin: false,
    verified_at: null,
  }
  useAppStore.setState({
    config: {
      ...initial,
      speech_presets: [...initial.speech_presets, relayPreset],
      active_speech_preset_id: RELAY_SPEECH_PRESET_ID,
    },
    savedConfig: {
      ...initial,
      speech_presets: [...initial.speech_presets, relayPreset],
      active_speech_preset_id: RELAY_SPEECH_PRESET_ID,
    },
  })
  vi.mocked(invoke).mockImplementation(async (cmd) => {
    if (cmd === 'test_speech_preset') return 185
    if (cmd === 'get_speech_hardware') {
      return { chip: 'Apple Silicon', memoryGb: 16, gpu: 'metal', hasSufficientRam: true }
    }
    return []
  })

  render(<SpeechEngineChoice />)
  expect(await screen.findByTestId('relay-speech-active')).toBeVisible()
  expect(screen.getByText('Relay Host · Workstation')).toBeVisible()
  expect(screen.getByText('Not tested yet')).toBeVisible()

  fireEvent.click(screen.getByRole('button', { name: 'Test connection' }))
  expect(await screen.findByText('Connected · 185 ms')).toBeVisible()

  fireEvent.click(screen.getByRole('button', { name: 'Manage in Relay' }))
  expect(window.location.hash).toBe('#/relay')
})

it('registers the edited device name from Account and lists it as this device', async () => {
  enableRelayDev()
  localStorage.setItem('account-user', 'demo')
  let name = ''
  vi.mocked(invoke).mockImplementation(async (cmd, args) => {
    if (cmd === 'relay_client_status') return baseStatus({ registered: Boolean(name) })
    const payload = args as { action: string; fields: { name: string } }
    if (payload.action === 'register') {
      name = payload.fields.name
      return { endpoint: CLIENT_ID }
    }
    return {
      localEndpoint: CLIENT_ID,
      devices: name ? [{ endpoint: CLIENT_ID, role: 'client', name }] : [],
    }
  })
  render(<AccountPage />)
  fireEvent.change(await screen.findByLabelText('Device name'), {
    target: { value: 'Studio device' },
  })
  fireEvent.click(screen.getByRole('button', { name: 'Register this device' }))
  expect(await screen.findByText('Studio device')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Register this device' })).toBeNull()
  expect(localStorage.getItem('account-endpoint')).toBe(CLIENT_ID)
})

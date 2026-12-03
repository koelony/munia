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

it('walks through client registration, host pairing, force relay, test connection, and Speech selection', async () => {
  enableRelayDev('macos')
  localStorage.setItem('account-user', 'demo')

  let state = baseStatus()
  vi.mocked(invoke).mockImplementation(async (cmd, args) => {
    const payload = (args ?? {}) as Record<string, unknown>
    if (cmd === 'relay_client_status') return state
    if (cmd === 'cloud_account' && payload.action === 'list') {
      return {
        devices: [
          {
            endpoint: HOST_ID,
            name: 'Workstation',
            platform: 'Windows',
            role: 'host',
            seen: Math.floor(Date.now() / 1000),
          },
          ...(state.registered
            ? [
                {
                  endpoint: CLIENT_ID,
                  name: state.deviceName ?? 'This device',
                  platform: 'macOS',
                  role: 'client',
                  seen: Math.floor(Date.now() / 1000),
                },
              ]
            : []),
        ],
      }
    }
    if (cmd === 'relay_client_register') {
      state = { ...state, registered: true, deviceName: String(payload.name) }
      return state
    }
    if (cmd === 'relay_client_request_pairing') {
      state = {
        ...state,
        pendingPairingId: 'pair-1',
        pendingHostId: String(payload.hostEndpointId),
        pendingHostName: String(payload.hostName),
        decision: 'pending',
      }
      return state
    }
    if (cmd === 'relay_client_check_pairing') {
      state = {
        ...state,
        pendingPairingId: null,
        pendingHostId: null,
        pendingHostName: null,
        decision: 'approved',
        approvedHostId: HOST_ID,
        approvedHostName: 'Workstation',
      }
      return state
    }
    if (cmd === 'relay_client_set_force_relay') {
      state = { ...state, forceRelay: Boolean(payload.forceRelay) }
      return state
    }
    if (cmd === 'relay_client_test_connection') {
      state = {
        ...state,
        lastPath: 'relay',
        lastPathLabel: 'Connected via Koelony relay',
      }
      return {
        connected: true,
        path: 'relay',
        pathLabel: 'Connected via Koelony relay',
        latencyMs: 142,
        hostEndpointId: HOST_ID,
        discoveredLocators: ['192.168.1.20:42179'],
      }
    }
    if (cmd === 'relay_client_use_for_speech') {
      state = {
        ...state,
        usingForSpeech: Boolean(payload.enabled),
        speechVerified: Boolean(payload.enabled),
      }
      return state
    }
    return {}
  })

  render(<RelayClientCard />)

  // 1. Register as Relay Client
  expect(await screen.findByDisplayValue('This device')).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Register as Relay Client' }))
  expect(await screen.findByText('Workstation')).toBeVisible()
  expect(screen.getByText(/Windows · Online/)).toBeVisible()

  // 2. Request pairing -> Waiting for approval…
  fireEvent.click(screen.getByRole('button', { name: 'Request pairing' }))
  expect((await screen.findAllByText('Waiting for approval…')).length).toBeGreaterThan(0)

  // 3. Check approval -> Approved
  fireEvent.click(screen.getByRole('button', { name: 'Check approval' }))
  expect(await screen.findByRole('button', { name: 'Test connection' })).toBeVisible()
  expect(screen.getByRole('button', { name: 'Unpair' })).toBeVisible()

  // 4. Toggle Force relay ON
  const forceToggle = screen.getByRole('switch', { name: 'Force relay' })
  fireEvent.click(forceToggle)
  await waitFor(() => expect(forceToggle).toHaveAttribute('aria-checked', 'true'))

  // 5. Test connection -> Connected via Koelony relay · 142 ms
  fireEvent.click(screen.getByRole('button', { name: 'Test connection' }))
  expect(await screen.findByText('Connected via Koelony relay · 142 ms')).toBeVisible()

  // 6. Enable paired Host for Speech
  const speechToggle = screen.getByRole('switch', { name: 'Use paired Host for Speech' })
  fireEvent.click(speechToggle)
  await waitFor(() => expect(speechToggle).toHaveAttribute('aria-checked', 'true'))
  expect(screen.getByText('Active Speech source · Ready for dictation.')).toBeVisible()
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

it('supports registering as a Relay Client and requesting pairing directly from AccountPage', async () => {
  enableRelayDev('macos')
  localStorage.setItem('account-user', 'demo')

  let clientState = baseStatus()
  vi.mocked(invoke).mockImplementation(async (cmd, args) => {
    const payload = (args ?? {}) as Record<string, unknown>
    if (cmd === 'relay_client_status') return clientState
    if (cmd === 'relay_client_register') {
      clientState = { ...clientState, registered: true, deviceName: String(payload.name) }
      return clientState
    }
    if (cmd === 'relay_client_request_pairing') {
      clientState = {
        ...clientState,
        pendingPairingId: 'pair-2',
        pendingHostId: HOST_ID,
        pendingHostName: 'Workstation',
        decision: 'pending',
      }
      return clientState
    }
    if (cmd === 'cloud_account' && payload.action === 'list') {
      return {
        devices: [
          {
            endpoint: HOST_ID,
            name: 'Workstation',
            platform: 'Windows',
            role: 'host',
            seen: Math.floor(Date.now() / 1000),
          },
          ...(clientState.registered
            ? [
                {
                  endpoint: CLIENT_ID,
                  name: clientState.deviceName ?? 'This device',
                  platform: 'macOS',
                  role: 'client',
                  seen: Math.floor(Date.now() / 1000),
                },
              ]
            : []),
        ],
      }
    }
    return {}
  })

  render(<AccountPage />)
  fireEvent.click(await screen.findByRole('button', { name: 'Register as Relay Client' }))
  expect(await screen.findByRole('button', { name: 'Open Relay' })).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Request pairing' }))
  expect(await screen.findByText('Waiting for approval…')).toBeVisible()
})

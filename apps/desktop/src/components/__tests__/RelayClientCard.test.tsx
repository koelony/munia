import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { AccountPage } from '../AccountPage'
import { RelayClientCard } from '../RelayClientCard'
import { SttPane } from '../Settings/SttPane'
import { LlmPane } from '../Settings/LlmPane'
import { SearchPane } from '../Settings/SearchPane'
import { RELAY_SPEECH_PRESET_ID, useAppStore } from '../../stores/appStore'
import type { RelayClientStatus } from '../../lib/relayClient'
import { translate } from '../../test-utils/i18nMock'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn().mockResolvedValue(() => {}) }))
vi.mock('@tauri-apps/plugin-clipboard-manager', () => ({
  writeText: vi.fn().mockResolvedValue(undefined),
}))
vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: translate, i18n: { language: 'en' } }),
}))

beforeEach(() => {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
})

afterEach(() => {
  vi.unstubAllEnvs()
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
    if (cmd === 'relay_client_use_for_speech') {
      state = { ...state, usingForSpeech: true, speechVerified: true }
      const config = useAppStore.getState().config
      const preset = {
        ...config.speech_presets[0],
        id: RELAY_SPEECH_PRESET_ID,
        kind: 'relay' as const,
        name: 'Workstation',
        model: HOST_ID,
        base_url: 'https://relay.invalid',
      }
      useAppStore.getState().applyPersistedConfigPatch({
        speech_presets: [...config.speech_presets.filter((p) => p.id !== preset.id), preset],
        active_speech_preset_id: preset.id,
      })
      return state
    }
    throw Error(String(cmd))
  })
  const first = render(<RelayClientCard />)
  fireEvent.click(await screen.findByRole('button', { name: 'Register this device' }))
  expect(window.location.hash).toBe('#/account')
  first.unmount()
  state = baseStatus({ registered: true })
  render(<RelayClientCard />)
  fireEvent.click(await screen.findByRole('button', { name: /Workstation/ }))
  expect(await screen.findByRole('status')).toHaveTextContent(/^Connecting…$/)
  expect(screen.queryByText('Selected')).toBeNull()
  expect(invoke).not.toHaveBeenCalledWith('relay_client_use_for_speech', { enabled: true })
  admit()
  await waitFor(() =>
    expect(
      within(screen.getByRole('button', { name: /Workstation/ })).getByRole('img', {
        name: 'In use',
      }),
    ).toBeVisible(),
  )
  expect(screen.getAllByRole('button', { name: /Workstation/ })).toHaveLength(1)
  expect(screen.queryByText('Selected')).toBeNull()
  expect(screen.queryByText('Second client')).toBeNull()
  expect(screen.queryByRole('switch', { name: 'Force relay' })).toBeNull()
  expect(invoke).toHaveBeenCalledWith(
    'relay_client_request_pairing',
    expect.objectContaining({ hostEndpointId: HOST_ID }),
  )
  expect(invoke).toHaveBeenCalledWith('relay_client_use_for_speech', { enabled: true })
  fireEvent.click(screen.getByRole('button', { name: /Workstation/ }))
  await waitFor(() =>
    expect(
      within(screen.getByRole('button', { name: /Workstation/ })).getByRole('img', {
        name: 'In use',
      }),
    ).toBeVisible(),
  )
  expect(
    vi.mocked(invoke).mock.calls.filter(([cmd]) => cmd === 'relay_client_test_connection'),
  ).toHaveLength(2)
})

it('can choose a directly paired host from Speech while signed out', async () => {
  enableRelayDev()
  const initial = useAppStore.getState().config
  const relayPreset = {
    id: RELAY_SPEECH_PRESET_ID,
    name: 'Workstation',
    kind: 'relay' as const,
    base_url: 'lan',
    model: HOST_ID,
    model_file: '',
    language: 'auto',
    builtin: false,
    verified_at: 123,
  }
  useAppStore.setState({
    config: {
      ...initial,
      speech_presets: [...initial.speech_presets, relayPreset],
      active_speech_preset_id: initial.active_speech_preset_id,
    },
  })
  vi.mocked(invoke).mockImplementation(async (cmd) => {
    if (cmd === 'relay_status') return { running: false }
    if (cmd === 'test_speech_preset') return 185
    return null
  })
  render(<SttPane />)
  const picker = await screen.findByRole('combobox', { name: 'Models run on' })
  expect(picker).toHaveValue('this-device')
  expect(screen.getByRole('option', { name: 'Workstation' })).toBeVisible()
  expect(screen.getByRole('link', { name: 'Manage devices in Relay' })).toHaveAttribute(
    'href',
    '#/relay',
  )
  expect(screen.queryByText('Relay Host · Workstation')).toBeNull()
  fireEvent.change(picker, { target: { value: 'local' } })
  await waitFor(() =>
    expect(invoke).toHaveBeenCalledWith('test_speech_preset', { preset: relayPreset, apiKey: '' }),
  )
})

it.each([SttPane, LlmPane, SearchPane])(
  'links to Relay when signed out with only this device',
  async (Pane) => {
    enableRelayDev()
    window.location.hash = '#/settings'
    vi.mocked(invoke).mockImplementation(async (cmd) =>
      cmd === 'relay_status' ? { running: false } : null,
    )
    render(<Pane />)
    const picker = await screen.findByRole('combobox', { name: 'Models run on' })
    expect(within(picker).getAllByRole('option')).toHaveLength(1)
    expect(picker).toHaveValue('this-device')
    const link = screen.getByRole('link', { name: 'Connect a device in Relay' })
    expect(link.parentElement).toHaveTextContent(
      'Used for Speech, Polish and Search. Connect a device in Relay',
    )
    fireEvent.click(link)
    await waitFor(() => expect(window.location.hash).toBe('#/relay'))
  },
)

it('uses the manage link when an account host is in the picker', async () => {
  enableRelayDev()
  localStorage.setItem('account-user', 'demo')
  vi.mocked(invoke).mockImplementation(async (cmd) => {
    if (cmd === 'relay_status') return { running: false }
    if (cmd === 'relay_client_status') return baseStatus({ registered: true })
    if (cmd === 'cloud_account') {
      return {
        devices: [
          {
            endpoint: HOST_ID,
            name: 'Workstation',
            role: 'host',
            seen: Date.now() / 1000,
            speechReady: true,
          },
        ],
      }
    }
    return null
  })
  render(<SttPane />)
  const picker = await screen.findByRole('combobox', { name: 'Models run on' })
  expect(await within(picker).findByRole('option', { name: 'Workstation' })).toBeVisible()
  expect(screen.queryByRole('link', { name: 'Connect a device in Relay' })).toBeNull()
  fireEvent.click(screen.getByRole('link', { name: 'Manage devices in Relay' }))
  await waitFor(() => expect(window.location.hash).toBe('#/relay'))
})

it('hides the picker and links when Relay is unavailable', () => {
  enableRelayDev()
  const capabilities = useAppStore.getState().platformCapabilities!
  useAppStore.setState({ platformCapabilities: { ...capabilities, relayDev: false } })
  render(<SttPane />)
  expect(screen.queryByRole('combobox', { name: 'Models run on' })).toBeNull()
  expect(screen.queryByRole('link', { name: /device.*in Relay/ })).toBeNull()
  expect(screen.getByRole('combobox', { name: 'Spoken language' })).toBeEnabled()
})

it.each([
  [SttPane, 'Speech recognition uses', true],
  [LlmPane, 'AI polish uses', true],
  [SearchPane, 'Search uses', false],
] as const)('keeps %s editable while hosting', async (Pane, group, running) => {
  enableRelayDev()
  localStorage.setItem('account-user', 'demo')
  vi.mocked(invoke).mockImplementation(async (cmd) =>
    cmd === 'relay_status' ? { enabled: true, running } : null,
  )
  render(<Pane />)
  expect(await screen.findByText(/Devices that use this host get these settings/)).toBeVisible()
  const choices = screen.getByRole('radiogroup', { name: group })
  expect(
    within(choices)
      .getAllByRole('radio')
      .some((radio) => !(radio as HTMLButtonElement).disabled),
  ).toBe(true)
  expect(screen.queryByRole('combobox', { name: 'Models run on' })).toBeNull()
  expect(screen.queryByRole('link', { name: /device.*in Relay/ })).toBeNull()
  if (Pane === SttPane) {
    const language = screen.getByRole('combobox', { name: 'Spoken language' })
    fireEvent.change(language, { target: { value: 'fr' } })
    expect(language).toHaveValue('fr')
  }
  if (Pane === LlmPane) {
    const polish = screen.getByRole('switch', { name: 'Clean up dictation' })
    expect(polish).toBeEnabled()
  }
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

it.each([
  [SttPane, 'speech', 'Studio Speech'],
  [LlmPane, 'polish', 'Studio AI'],
] as const)(
  'shows remote model failures without marking the host offline',
  async (Pane, model, name) => {
    enableRelayDev()
    const { config } = useAppStore.getState()
    const preset = {
      ...config.speech_presets[0],
      id: RELAY_SPEECH_PRESET_ID,
      kind: 'relay' as const,
      name: 'Studio',
      model: HOST_ID,
      base_url: 'lan',
    }
    useAppStore.setState({
      config: {
        ...config,
        speech_presets: [...config.speech_presets, preset],
        active_speech_preset_id: preset.id,
      },
      remoteModels: {
        key: JSON.stringify([HOST_ID, 'lan']),
        models: {
          speech: 'Studio Speech',
          polish: 'Studio AI',
          search: null,
          health: { [model]: 'down' },
        },
      },
    })
    vi.mocked(invoke).mockImplementation(async (cmd) =>
      cmd === 'relay_status' ? { running: false } : null,
    )
    render(<Pane />)
    const picker = await screen.findByRole('combobox', { name: 'Models run on' })
    expect(picker).toHaveDisplayValue('Studio')
    const error = screen.getByText(/Not responding/)
    expect(error).toHaveClass('text-error')
    expect(error.parentElement).toHaveTextContent(`${name} · Not responding`)
    expect(screen.queryByText('Offline')).toBeNull()
  },
)

function prepareCloudHost(plan: 'free' | 'lite') {
  enableRelayDev()
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({ accountProfile: { username: 'demo', plan } })
  vi.mocked(invoke).mockImplementation(async (command) => {
    if (command === 'relay_client_status') return baseStatus({ registered: true })
    if (command === 'cloud_account')
      return { devices: [{ endpoint: HOST_ID, name: 'Studio', role: 'host' }] }
    if (command === 'select_cloud_host') {
      const config = useAppStore.getState().config
      const preset = {
        ...config.speech_presets[0],
        id: 'koel-cloud',
        name: 'Koelony Cloud',
        base_url: 'koel-cloud',
        model: 'koel-cloud',
        kind: 'relay' as const,
      }
      useAppStore.getState().applyPersistedConfigPatch({
        speech_presets: [...config.speech_presets, preset],
        active_speech_preset_id: preset.id,
      })
      return undefined
    }
    throw new Error(command)
  })
}

it('lets a Free account choose hosted inference alongside paired hosts', async () => {
  prepareCloudHost('free')
  render(<RelayClientCard />)
  expect(await screen.findByRole('button', { name: 'Studio Desktop' })).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: /Koelony Cloud/ }))
  await waitFor(() =>
    expect(invoke).toHaveBeenCalledWith('select_cloud_host', { api: expect.any(String) }),
  )
  expect(screen.queryByRole('alert')).not.toBeInTheDocument()
})

it.each([
  ['free', '799', false],
  ['free', '800', true],
  ['free', '1000', true],
  ['lite', '1000', false],
] as const)(
  'shows the Relay Lite link only for active Free Cloud at 80%% or above (%s, %s/1000)',
  async (plan, weekUsed, offer) => {
    vi.stubEnv('VITE_KOEL_APP_URL', 'https://app.koelony.com')
    prepareCloudHost(plan)
    useAppStore.setState({
      accountUsage: {
        user: 'demo',
        at: Date.now(),
        usage: { plan: 'free', weekUsed, limit: 1000 },
      },
    })
    render(<RelayClientCard />)
    await screen.findByRole('button', { name: 'Studio Desktop' })
    expect(screen.queryByText('Explore Lite')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Use Koelony Cloud' }))
    await screen.findByText(/web search are unavailable/)
    expect(screen.queryByText('Use Koelony Cloud')).toBeNull()
    const host = screen.getByRole('button', { name: /^Koelony Cloud/ })
    if (plan === 'free') {
      expect(host).toHaveTextContent(`${1000 - Number(weekUsed)} of 1,000 words left this week`)
      if (weekUsed === '1000')
        expect(screen.getByRole('alert')).toHaveTextContent('Weekly Cloud words used up')
    }
    expect(within(host).queryByText('Explore Lite')).toBeNull()
    expect(Boolean(screen.queryByRole('button', { name: 'Explore Lite' }))).toBe(offer)
  },
)

it('does not show a Cloud entry or plan offer for a stale profile', async () => {
  prepareCloudHost('free')
  useAppStore.setState({ accountProfile: { username: 'other', plan: 'free' } })
  render(<RelayClientCard />)
  await screen.findByRole('button', { name: 'Studio Desktop' })
  expect(screen.queryByRole('button', { name: /Koelony Cloud/ })).toBeNull()
  expect(screen.queryByText('Explore Lite')).toBeNull()
})

it('selects Koelony Cloud from the shared Settings picker and explains the unavailable services', async () => {
  prepareCloudHost('lite')
  render(<RelayClientCard compact />)
  const picker = screen.getByRole('combobox', { name: 'Models run on' })
  await screen.findByRole('option', { name: 'Studio' })
  fireEvent.change(picker, { target: { value: 'koel-cloud' } })
  expect(await screen.findByText(/web search are unavailable/)).toBeVisible()
  expect(screen.getByText(/recordings and text to Koelony Cloud/)).toBeVisible()
  expect(picker).toHaveValue('koel-cloud')
  expect(invoke).toHaveBeenCalledWith('select_cloud_host', { api: expect.any(String) })
  expect(invoke).not.toHaveBeenCalledWith('relay_client_use_for_speech', { enabled: true })
})

it.each([
  ['invalid_request', 'could not read this request'],
  ['unauthenticated', 'Sign in to Koelony Cloud again'],
  ['plan_required', 'Check your plan'],
  ['quota_exhausted', 'Weekly Cloud words used up'],
  ['kind_not_available', 'does not offer this feature'],
  ['too_large', 'request is too large'],
  ['handler_failed', 'could not process the request'],
  ['rate_limited', 'Wait 15s before trying again'],
  ['busy', 'is busy'],
  ['unavailable', 'temporarily unavailable'],
  ['network', 'Check your connection'],
])('shows a clear message for %s and retains the current host', async (code, message) => {
  prepareCloudHost('lite')
  const existing = vi.mocked(invoke).getMockImplementation()
  vi.mocked(invoke).mockImplementation((command, args) =>
    command === 'select_cloud_host'
      ? Promise.reject({
          code,
          ...(code === 'rate_limited' ? { retryAfterSeconds: 15 } : {}),
          ...(code === 'quota_exhausted' ? { resetsAtMs: Date.parse('2026-12-20T16:00:00Z') } : {}),
        })
      : existing!(command, args),
  )
  render(<RelayClientCard compact />)
  const picker = screen.getByRole('combobox', { name: 'Models run on' })
  fireEvent.change(picker, { target: { value: 'koel-cloud' } })
  const alert = await screen.findByRole('alert')
  expect(alert).toHaveTextContent(message)
  if (code === 'quota_exhausted') expect(alert).toHaveTextContent(/Mon.*00:00/)
  expect(picker).toHaveValue('this-device')
})

it('offers pairing and lets a Free account select Cloud without devices', async () => {
  prepareCloudHost('free')
  const existing = vi.mocked(invoke).getMockImplementation()
  vi.mocked(invoke).mockImplementation((command, args) => {
    if (command === 'cloud_account')
      return Promise.resolve(
        args && 'action' in args && args.action === 'wordUsage'
          ? { plan: 'free', limit: 2000, weekUsed: '760' }
          : { devices: [] },
      )
    return existing!(command, args)
  })
  render(<RelayClientCard compact sourceChoice />)
  expect(screen.getByText('Current plan · Free')).toBeVisible()
  expect(await screen.findByText('No model download · 2,000 words a week on Free')).toBeVisible()
  fireEvent.click(screen.getByRole('radio', { name: /My devices/ }))
  expect(await screen.findByRole('button', { name: /manual/i })).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Switch to Cloud' }))
  await waitFor(() =>
    expect(invoke).toHaveBeenCalledWith('select_cloud_host', { api: expect.any(String) }),
  )
  expect(await screen.findByText('1,240 of 2,000 words left this week')).toBeVisible()
})

it('requests a new choice after the previous cloud session ended', () => {
  enableRelayDev()
  useAppStore.setState({ chooseModelsAgain: true })
  render(<RelayClientCard compact />)
  expect(screen.queryByRole('option', { name: 'Koelony Cloud' })).toBeNull()
  const picker = screen.getByRole('combobox')
  expect(picker).toHaveDisplayValue('Choose where Munia runs.')
  fireEvent.change(picker, { target: { value: 'this-device' } })
  expect(picker).toHaveValue('this-device')
})

it('hides hosted models in a standard build even with a cached profile', () => {
  prepareCloudHost('free')
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'false')
  render(<RelayClientCard />)
  expect(screen.queryByText('Koelony Cloud')).toBeNull()
  expect(invoke).not.toHaveBeenCalled()
})

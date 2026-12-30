import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import * as relay from '../../lib/relay'
import { translate } from '../../test-utils/i18nMock'
import { RelayPage } from '../RelayPage'
import { useAppStore } from '../../stores/appStore'

beforeEach(() => {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
})

afterEach(() => {
  vi.unstubAllEnvs()
  cleanup()
  vi.useRealTimers()
  useAppStore.setState(useAppStore.getInitialState())
  localStorage.clear()
  window.location.hash = ''
  vi.mocked(invoke).mockReset()
})

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('../../lib/relay')
vi.mock('@tauri-apps/plugin-clipboard-manager', () => ({ writeText: vi.fn() }))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))

it('shows the short code, copies the correct interface, and encodes the full offer in the QR', async () => {
  const off: relay.RelayStatus = {
    tailscale: null,
    allowTailscale: false,
    running: false,
    error: null,
    bind: '192.168.1.20:42179',
    approvedDevices: [],
    pairingConfig: null,
    pairingExpiresInMs: null,
  }
  const payload = JSON.stringify({
    version: 2,
    transport: 'lan',
    locator: off.bind,
    hostEndpointId: 'a'.repeat(64),
    pairingToken: 'A'.repeat(22),
    hostName: 'Fixture host',
  })
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(off)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.setRelayEnabled)
    .mockResolvedValueOnce({
      ...off,
      running: true,
      pairingConfig: payload,
      shortCode: '0123-4567-89AB',
      shortPort: 49152,
      allowTailscale: true,
      tailscale: { ip: '100.64.1.2', dns: null },
      pairingExpiresInMs: 120_000,
    })
    .mockResolvedValueOnce(off)
  vi.mocked(relay.encodeRelayQr).mockResolvedValue('data:image/png;base64,AA==')

  render(<RelayPage />)
  await screen.findByText('Tailscale')
  expect(screen.queryByText('Off')).toBeNull()
  expect(screen.queryByText('Network settings')).toBeNull()
  const toggle = screen.getByRole('switch', { name: 'Use this device as host' })
  fireEvent.click(toggle)
  expect(await screen.findByText('0123-4567-89AB')).toBeVisible()
  expect(screen.queryByText('Copy v1 configuration')).not.toBeInTheDocument()
  expect(screen.queryByLabelText('Device public Endpoint ID')).not.toBeInTheDocument()
  expect(await screen.findByRole('img')).toHaveAttribute('src', 'data:image/png;base64,AA==')
  expect(relay.encodeRelayQr).toHaveBeenCalledWith(payload)
  const wifi = screen.getByRole('button', { name: 'LAN: Copy link' })
  const tailscale = screen.getByRole('button', { name: 'Tailscale: Copy link' })
  const stop = screen.getByRole('button', { name: 'Stop' })
  expect(wifi).toHaveTextContent(/^LAN$/)
  expect(tailscale).toHaveTextContent(/^Tailscale$/)
  expect(wifi).toHaveAttribute('title', '192.168.1.20:49152')
  expect(tailscale).toHaveAttribute('title', '100.64.1.2:49152')
  expect(tailscale.parentElement).toBe(wifi.parentElement)
  expect(stop.parentElement).toBe(wifi.parentElement)
  fireEvent.click(wifi)
  expect(writeText).toHaveBeenLastCalledWith('192.168.1.20:49152?code=0123-4567-89AB')
  await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Copied'))
  expect(wifi).toHaveAccessibleName('LAN: Copy link')
  expect(wifi).toHaveTextContent(/^LAN$/)
  expect(wifi.querySelector('.lucide-check')).not.toBeNull()
  fireEvent.click(tailscale)
  expect(writeText).toHaveBeenLastCalledWith('100.64.1.2:49152?code=0123-4567-89AB')
  await waitFor(() => expect(tailscale.querySelector('.lucide-check')).not.toBeNull())
  expect(tailscale).toHaveAccessibleName('Tailscale: Copy link')
  expect(tailscale).toHaveTextContent(/^Tailscale$/)
  expect(wifi.querySelector('.lucide-copy')).not.toBeNull()

  fireEvent.click(toggle)
  await waitFor(() => expect(toggle).toHaveAttribute('aria-checked', 'false'))
  expect(screen.queryByText('0123-4567-89AB')).not.toBeInTheDocument()
})

it('lets a host turn off while its saved Speech settings are unavailable', async () => {
  const unavailable: relay.RelayStatus = {
    enabled: true,
    running: false,
    error: 'Set up a Speech preset before hosting',
    tailscale: null,
    allowTailscale: false,
    bind: '192.168.1.20:42179',
    approvedDevices: [],
    pairingConfig: null,
    pairingExpiresInMs: null,
  }
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(unavailable)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.setRelayEnabled).mockResolvedValue({
    ...unavailable,
    enabled: false,
    error: null,
  })

  render(<RelayPage />)
  expect(await screen.findByRole('alert')).toHaveTextContent(unavailable.error!)
  expect(screen.getByRole('button', { name: 'Open Speech settings' })).toBeVisible()
  const toggle = screen.getByRole('switch', { name: 'Use this device as host' })
  expect(toggle).toHaveAttribute('aria-checked', 'true')
  fireEvent.click(toggle)
  await waitFor(() => expect(toggle).toHaveAttribute('aria-checked', 'false'))
  expect(relay.setRelayEnabled).toHaveBeenCalledWith(false, unavailable.bind)
})

it('keeps the Serving warning visible during rechecks and clears it after recovery', async () => {
  vi.useFakeTimers()
  const state: relay.RelayStatus = {
    tailscale: null,
    allowTailscale: false,
    running: true,
    error: null,
    bind: null,
    approvedDevices: [],
    pairingConfig: null,
    pairingExpiresInMs: null,
    models: {
      speech: 'Studio Speech',
      polish: 'Studio AI',
      search: null,
      health: { speech: 'down', polish: 'unknown' },
    },
  }
  let finishRecheck!: (status: relay.RelayStatus) => void
  vi.mocked(relay.getRelayStatus)
    .mockClear()
    .mockResolvedValueOnce(state)
    .mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finishRecheck = resolve
        }),
    )
    .mockResolvedValue({
      ...state,
      models: {
        speech: 'Studio Speech',
        polish: 'Studio AI',
        search: null,
        health: { speech: 'ok', polish: 'unknown' },
      },
    })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(state)
  const view = render(<RelayPage />)
  await act(async () => {})
  const error = screen.getByText(/Not responding/)
  expect(error).toHaveClass('text-error')
  expect(error.parentElement).toHaveTextContent('Studio Speech · Not responding')
  expect(screen.getByText('Studio AI').parentElement).not.toHaveTextContent('Not responding')
  expect(screen.getByRole('switch', { name: 'Use this device as host' })).toHaveAttribute(
    'aria-checked',
    'true',
  )
  expect(relay.getRelayStatus).toHaveBeenCalledWith(true)
  await act(() => vi.advanceTimersByTimeAsync(5000))
  expect(relay.getRelayStatus).toHaveBeenCalledTimes(2)
  expect(screen.getByText(/Not responding/)).toBe(error)
  await act(async () => finishRecheck(state))
  expect(screen.getByText(/Not responding/)).toBe(error)
  await act(() => vi.advanceTimersByTimeAsync(5000))
  expect(relay.getRelayStatus).toHaveBeenCalledTimes(3)
  expect(screen.queryByText(/Not responding/)).toBeNull()
  view.unmount()
  await act(() => vi.advanceTimersByTimeAsync(5000))
  expect(relay.getRelayStatus).toHaveBeenCalledTimes(3)
  vi.mocked(relay.getRelayStatus).mockReset()
})

it('lists paired device metadata and removes an approved device', async () => {
  const endpointId = 'b'.repeat(64)
  const state: relay.RelayStatus = {
    tailscale: null,
    allowTailscale: false,
    running: true,
    error: null,
    bind: null,
    pairingConfig: null,
    pairingExpiresInMs: null,
    approvedDevices: [
      { endpointId, deviceName: 'Fixture client', platform: 'android', approvedAt: 1_700_000_000 },
    ],
  }
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(state)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.removeRelayClient).mockResolvedValue({ ...state, approvedDevices: [] })
  render(<RelayPage />)
  await screen.findByText('Fixture client')
  expect(screen.getByText('Mobile')).toBeInTheDocument()
  expect(screen.queryByText('Advanced')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Remove Fixture client' }))
  expect(relay.removeRelayClient).toHaveBeenCalledWith(endpointId)
  expect(await screen.findByText('No devices connected yet.')).toBeInTheDocument()
})

it.each([
  [null, false, 'Not detected', true],
  [{ ip: '100.64.0.10', dns: null }, false, 'Connected · 100.64.0.10', false],
  [{ ip: '100.64.0.10', dns: null }, true, 'Connected · 100.64.0.10', false],
] as const)('explains the available route', async (tailscale, allowTailscale, hint, download) => {
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue({
    tailscale,
    allowTailscale,
    running: true,
    bind: null,
    error: null,
    approvedDevices: [],
    pairingConfig: null,
    pairingExpiresInMs: null,
  })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  render(<RelayPage />)
  await screen.findByText('Devices using this host')
  expect(screen.getByText('Tailscale')).toBeVisible()
  expect(screen.getByText(hint, { exact: false })).toBeVisible()
  expect(screen.getByRole('switch', { name: 'Allow connections over Tailscale' })).toHaveAttribute(
    'aria-checked',
    String(allowTailscale),
  )
  expect(!!screen.queryByRole('button', { name: 'Get Tailscale' })).toBe(download)
})

it.each([
  { user: '', warning: null, label: 'Koelony Cloud · Sign in' },
  { user: 'demo', warning: null, label: 'Koelony Cloud · Connected · Example account' },
  { user: 'demo', warning: 'Sign in again', label: 'Koelony Cloud · Sign in again' },
  { user: 'demo', warning: 'Offline', label: 'Koelony Cloud · Offline' },
])('opens Account from the $label row', async ({ user, warning, label }) => {
  if (user) localStorage.setItem('account-user', user)
  useAppStore.setState({
    platformCapabilities: {
      os: 'macos',
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
      accountDev: true,
    },
    accountWarning: warning,
    accountProfile: user ? { username: user, displayName: 'Example account' } : null,
  })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})

  render(<RelayPage />)
  fireEvent.click(await screen.findByRole('button', { name: label }))
  expect(window.location.hash).toBe('#/account')
})

it('shows same-account clients using the host without an approval prompt', async () => {
  const hostEndpoint = '1'.repeat(64)
  const phoneEndpoint = '2'.repeat(64)
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({
    platformCapabilities: {
      os: 'windows',
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
      accountDev: true,
    },
  })
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue({
    tailscale: null,
    allowTailscale: false,
    running: true,
    error: null,
    bind: '192.168.1.20:42179',
    approvedDevices: [],
    pairingConfig: null,
    pairingExpiresInMs: null,
  })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})

  const approved = true
  vi.mocked(invoke).mockImplementation(async (_cmd, args) => {
    const { action } = args as { action: string }
    if (action === 'status') {
      return {
        warning: null,
        expired: false,
        hostEndpoint,
        cloudRelay: approved,
        approvedClients: approved
          ? [{ endpoint: phoneEndpoint, pairingId: 'pair-1', validated: true }]
          : [],
      }
    }
    if (action === 'pending') {
      return {
        requests: approved ? [] : [{ id: 'pair-1', client: phoneEndpoint }],
      }
    }
    if (action === 'list') {
      return {
        devices: [
          { endpoint: hostEndpoint, name: 'Workstation', platform: 'Windows', role: 'host' },
          {
            endpoint: phoneEndpoint,
            name: 'Fixture client',
            platform: 'android',
            role: 'client',
            seen: Date.now() / 1000,
          },
        ],
      }
    }
    return {}
  })

  vi.useFakeTimers()
  render(<RelayPage />)
  await act(() => vi.advanceTimersByTimeAsync(0))
  expect(screen.getByText('Fixture client')).toBeVisible()
  expect(screen.getByText('Mobile')).toBeVisible()
  expect(screen.queryByRole('img', { name: 'Online' })).toBeNull()
  expect(screen.queryByText('Account device')).toBeNull()
  expect(screen.queryByText('Paired directly')).toBeNull()
  expect(screen.queryByText(/Local network · Koelony relay/)).toBeNull()
  expect(screen.queryByText(/Pairing request/)).not.toBeInTheDocument()
  const listCalls = () =>
    vi
      .mocked(invoke)
      .mock.calls.filter(
        ([cmd, args]) =>
          cmd === 'cloud_account' && (args as { action?: string })?.action === 'list',
      )
  expect(listCalls()).toHaveLength(1)
  await act(() => vi.advanceTimersByTimeAsync(60_000))
  expect(listCalls()).toHaveLength(1)
  vi.useRealTimers()
})

const hosting: relay.RelayStatus = {
  tailscale: null,
  allowTailscale: false,
  running: true,
  error: null,
  bind: '192.168.1.20:42179',
  approvedDevices: [],
  pairingConfig: 'fixture-offer',
  shortCode: '0123-4567-89AB',
  shortPort: 49152,
  pairingExpiresInMs: 120_000,
}

it('puts a single Cloud choice below the account and keeps selection failures beside it', async () => {
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({
    platformCapabilities: {
      os: 'macos',
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
      accountDev: true,
      relayDev: true,
    },
    accountProfile: { username: 'demo', plan: 'free' },
  })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue({ ...hosting, running: false })
  vi.mocked(invoke).mockImplementation(async (command) => {
    if (command === 'relay_client_status') return { registered: true }
    if (command === 'cloud_account') return { devices: [] }
    if (command === 'select_cloud_host') throw { code: 'network' }
    throw new Error(command)
  })
  render(<RelayPage />)
  const account = screen.getByRole('button', { name: /Koelony Cloud · Connected/ })
  const entry = await screen.findByRole('region', { name: /Dictate in the cloud/ })
  const host = screen.getByRole('switch', { name: 'Use this device as host' })
  expect(account.nextElementSibling).toContainElement(entry)
  expect(entry.compareDocumentPosition(host) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  const hosts = screen.getByRole('region', { name: 'Choose a host' })
  expect(within(hosts).queryByText('Koelony Cloud')).toBeNull()
  const action = within(entry).getByRole('button', { name: 'Use Koelony Cloud' })
  expect(action).toHaveAccessibleDescription(/audio and text to Koelony Cloud/)
  fireEvent.click(action)
  expect(await within(entry).findByRole('alert')).toHaveTextContent('Check your connection')
  expect(action).toBeEnabled()
  expect(within(hosts).getByRole('img', { name: 'In use' })).toBeVisible()
  expect(screen.getByRole('switch', { name: 'Use this device as host' })).toBe(host)
})

it('shows Wi-Fi and Stop in the action row when Tailscale is unavailable', async () => {
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(hosting)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.encodeRelayQr).mockResolvedValue('data:image/png;base64,AA==')
  render(<RelayPage />)
  const wifi = await screen.findByRole('button', { name: 'LAN: Copy link' })
  const stop = screen.getByRole('button', { name: 'Stop' })
  expect(wifi.parentElement).toBe(stop.parentElement)
  expect(wifi.parentElement?.querySelectorAll('button')).toHaveLength(2)
})

it.each([true, false])(
  'clears the current offer when Tailscale is switched to %s',
  async (choice) => {
    const tailscale = { ip: '100.64.0.10', dns: null }
    const before = { ...hosting, tailscale, allowTailscale: !choice }
    vi.mocked(relay.refreshRelayNetwork).mockImplementation(async (next) =>
      next == null
        ? before
        : {
            ...before,
            allowTailscale: next,
            pairingConfig: null,
            pairingExpiresInMs: null,
            pairingExpired: false,
            shortCode: null,
            shortPort: null,
          },
    )
    vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
    vi.mocked(relay.refreshRelayPairing).mockClear()
    vi.mocked(relay.encodeRelayQr).mockResolvedValue('data:image/png;base64,AA==')
    render(<RelayPage />)
    await screen.findByRole('button', { name: 'Stop' })
    const toggle = screen.getByRole('switch', { name: 'Allow connections over Tailscale' })
    fireEvent.click(toggle)
    expect(await screen.findByRole('button', { name: 'Generate new code' })).toBeVisible()
    expect(relay.refreshRelayNetwork).toHaveBeenCalledWith(choice)
    expect(toggle).toHaveAttribute('aria-checked', String(choice))
    expect(screen.queryByText('0123-4567-89AB')).toBeNull()
    expect(screen.queryByText('Pairing code expired.')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Stop' })).toBeNull()
    expect(screen.queryByRole('img')).toBeNull()
    expect(relay.refreshRelayPairing).not.toHaveBeenCalled()
  },
)

it('removes the live offer when an automatic network refresh clears it', async () => {
  let refresh!: () => void
  vi.mocked(relay.onRelayPairingChanged).mockImplementation(async (listener) => {
    refresh = listener
    return () => {}
  })
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(hosting)
  vi.mocked(relay.getRelayStatus).mockResolvedValue({
    ...hosting,
    tailscale: { ip: '100.64.0.10', dns: null },
    allowTailscale: true,
    pairingConfig: null,
    pairingExpiresInMs: null,
    pairingExpired: false,
    shortCode: null,
    shortPort: null,
  })
  vi.mocked(relay.encodeRelayQr).mockResolvedValue('data:image/png;base64,AA==')
  render(<RelayPage />)
  await screen.findByRole('button', { name: 'Stop' })
  act(() => refresh())
  expect(await screen.findByRole('button', { name: 'Generate new code' })).toBeVisible()
  expect(screen.queryByText('Pairing code expired.')).toBeNull()
  expect(screen.queryByRole('img')).toBeNull()
})

it('counts down and hides both QR and manual code on expiry', async () => {
  vi.useFakeTimers()
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(hosting)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.encodeRelayQr).mockResolvedValue('data:image/png;base64,AA==')
  await act(async () => {
    render(<RelayPage />)
  })
  expect(screen.getByText('Expires in 2:00')).toBeVisible()
  await act(async () => {
    vi.advanceTimersByTime(1_000)
  })
  expect(screen.getByText('Expires in 1:59')).toBeVisible()
  await act(async () => {
    vi.advanceTimersByTime(119_000)
  })
  expect(screen.getByText('Pairing code expired.')).toBeVisible()
  expect(screen.queryByRole('img')).not.toBeInTheDocument()
  expect(screen.queryByText('0123-4567-89AB')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Generate new code' })).toBeVisible()
})

it('stops the offer with the host command and generates only on request', async () => {
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue(hosting)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.stopRelayPairing).mockResolvedValue({
    ...hosting,
    pairingConfig: null,
    pairingExpiresInMs: null,
  })
  vi.mocked(relay.refreshRelayPairing).mockClear().mockResolvedValue(hosting)
  render(<RelayPage />)
  fireEvent.click(await screen.findByRole('button', { name: 'Stop' }))
  expect(relay.stopRelayPairing).toHaveBeenCalledTimes(1)
  expect(relay.refreshRelayPairing).not.toHaveBeenCalled()
  const generate = await screen.findByRole('button', { name: 'Generate new code' })
  expect(screen.queryByText('0123-4567-89AB')).not.toBeInTheDocument()
  fireEvent.click(generate)
  expect(await screen.findByText('0123-4567-89AB')).toBeVisible()
})

it('hides cloud client controls while signed out and validates manual pairing', async () => {
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue({ ...hosting, running: false })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(invoke).mockResolvedValue({ pathLabel: 'Same Wi-Fi' })
  render(<RelayPage />)
  fireEvent.click(await screen.findByRole('button', { name: 'Pair manually' }))
  expect(screen.queryByText('Choose a host')).not.toBeInTheDocument()
  const ip = screen.getByLabelText('IP address')
  const port = screen.getByLabelText('Port')
  const submit = screen.getByRole('button', { name: 'Pair' })
  fireEvent.change(ip, { target: { value: '999.1.1.1' } })
  fireEvent.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('Enter a valid IPv4 address.')
  fireEvent.change(ip, { target: { value: '192.168.1.20' } })
  fireEvent.change(port, { target: { value: '65536' } })
  fireEvent.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('Enter a port from 1 to 65535.')
  fireEvent.change(port, { target: { value: '42179' } })
  fireEvent.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('Paste the pairing code')
  expect(invoke).not.toHaveBeenCalledWith('relay_client_pair_local', expect.anything())
  fireEvent.change(screen.getByLabelText('Pairing code'), { target: { value: 'fixture offer' } })
  fireEvent.click(submit)
  expect(invoke).toHaveBeenCalledWith('relay_client_pair_local', {
    code: 'fixture offer',
    locator: '192.168.1.20:42179',
  })
  expect(await screen.findByText('Same Wi-Fi')).toBeVisible()
})

it('splits a pasted address without submitting or clearing earlier fields on invalid input', async () => {
  vi.mocked(relay.refreshRelayNetwork).mockResolvedValue({ ...hosting, running: false })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  render(<RelayPage />)
  fireEvent.click(await screen.findByRole('button', { name: 'Pair manually' }))
  const ip = screen.getByLabelText('IP address')
  const port = screen.getByLabelText('Port')
  const code = screen.getByLabelText('Pairing code')
  expect(code.tagName).toBe('INPUT')
  const paste = (text: string) => fireEvent.paste(ip, { clipboardData: { getData: () => text } })
  paste(' 192.168.1.2:9876?code=0123-4567 89ab ')
  expect(ip).toHaveValue('192.168.1.2')
  expect(port).toHaveValue('9876')
  expect(code).toHaveValue('0123-4567-89AB')
  paste('100.64.1.2:7234')
  paste('10.0.0.8')
  for (const bad of [
    'junk',
    '10.0.0.1:',
    '10.0.0.1:0',
    '10.0.0.1:123?code=123',
    '10.0.0.1:123?code=',
  ])
    paste(bad)
  expect(ip).toHaveValue('10.0.0.8')
  expect(port).toHaveValue('7234')
  expect(code).toHaveValue('0123-4567-89AB')
  expect(invoke).not.toHaveBeenCalledWith('relay_client_pair_local', expect.anything())
})

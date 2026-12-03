import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import * as relay from '../../lib/relay'
import { translate } from '../../test-utils/i18nMock'
import { RelayPage } from '../RelayPage'
import { useAppStore } from '../../stores/appStore'

afterEach(() => {
  cleanup()
  useAppStore.setState(useAppStore.getInitialState())
  localStorage.clear()
  window.location.hash = ''
  vi.mocked(invoke).mockReset()
})

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('../../lib/relay')
vi.mock('@tauri-apps/plugin-clipboard-manager', () => ({ writeText: vi.fn() }))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))

it('shows the exact same server payload in the text field, QR and clipboard', async () => {
  const off: relay.RelayStatus = {
    tailscale: null,
    allowTailscale: false,
    running: false,
    error: null,
    bind: '192.168.1.20:42179',
    approvedDevices: [],
    connectionConfig: null,
    pairingConfig: null,
    pairingExpiresInMs: null,
  }
  const payload = JSON.stringify({
    version: 2,
    transport: 'lan',
    locator: off.bind,
    hostEndpointId: 'a'.repeat(64),
    pairingToken: 'A'.repeat(22),
    hostName: 'Mac',
  })
  vi.mocked(relay.refreshRelayPairing).mockResolvedValue(off)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.setRelayEnabled)
    .mockResolvedValueOnce({
      ...off,
      running: true,
      pairingConfig: payload,
      pairingExpiresInMs: 300_000,
    })
    .mockResolvedValueOnce(off)
  vi.mocked(relay.encodeRelayQr).mockResolvedValue('data:image/png;base64,AA==')

  render(<RelayPage />)
  await screen.findByText('Off')
  const toggle = screen.getByRole('switch', { name: 'Relay Host' })
  fireEvent.click(toggle)
  expect(await screen.findByLabelText('Connection configuration')).toHaveValue(payload)
  expect(await screen.findByRole('img')).toHaveAttribute('src', 'data:image/png;base64,AA==')
  expect(relay.encodeRelayQr).toHaveBeenCalledWith(payload)
  fireEvent.click(screen.getByRole('button', { name: 'Copy configuration' }))
  expect(writeText).toHaveBeenCalledWith(payload)

  fireEvent.click(toggle)
  await waitFor(() => expect(toggle).toHaveAttribute('aria-checked', 'false'))
  expect(screen.queryByLabelText('Connection configuration')).not.toBeInTheDocument()
})

it('lists paired device metadata and removes an approved device', async () => {
  const endpointId = 'b'.repeat(64)
  const state: relay.RelayStatus = {
    tailscale: null,
    allowTailscale: false,
    running: false,
    error: null,
    bind: null,
    connectionConfig: null,
    pairingConfig: null,
    pairingExpiresInMs: null,
    approvedDevices: [
      { endpointId, deviceName: 'Test Phone', platform: 'android', approvedAt: 1_700_000_000 },
    ],
  }
  vi.mocked(relay.refreshRelayPairing).mockResolvedValue(state)
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  vi.mocked(relay.removeRelayClient).mockResolvedValue({ ...state, approvedDevices: [] })
  render(<RelayPage />)
  await screen.findByText('Test Phone')
  expect(screen.getByText('Android')).toBeInTheDocument()
  expect(screen.getByText(endpointId.slice(0, 12))).toBeInTheDocument()
  expect(screen.getByText(/Approved on/)).toBeInTheDocument()
  expect(screen.getByLabelText('Device public Endpoint ID').closest('details')).not.toHaveAttribute(
    'open',
  )
  fireEvent.click(screen.getByRole('button', { name: 'Remove Test Phone' }))
  expect(relay.removeRelayClient).toHaveBeenCalledWith(endpointId)
  expect(
    await screen.findByText('Scan the QR code on your phone and approve the request here.'),
  ).toBeInTheDocument()
})

it.each([
  [null, false, 'Without Tailscale', true],
  [{ ip: '100.64.0.10', dns: null }, false, 'Turn on to connect', false],
  [{ ip: '100.64.0.10', dns: null }, true, 'Your phone also needs Tailscale', false],
] as const)('explains the available route', async (tailscale, allowTailscale, hint, download) => {
  vi.mocked(relay.refreshRelayPairing).mockResolvedValue({
    tailscale,
    allowTailscale,
    running: false,
    bind: null,
    error: null,
    approvedDevices: [],
    connectionConfig: null,
    pairingConfig: null,
    pairingExpiresInMs: null,
  })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})
  render(<RelayPage />)
  await screen.findByText('Off')
  await screen.findByText(new RegExp(hint))
  expect(!!screen.queryByRole('button', { name: 'Get Tailscale' })).toBe(download)
})

it.each([
  { user: '', warning: null, title: 'Use Koel Cloud for seamless relay', action: 'Open Account' },
  { user: 'demo', warning: null, title: 'Koel Cloud connected', action: 'Manage account' },
  {
    user: 'demo',
    warning: 'Sign in again',
    title: 'Use Koel Cloud for seamless relay',
    action: 'Open Account',
  },
])(
  'offers $action from Relay (session warning: $warning)',
  async ({ user, warning, title, action }) => {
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
    })
    vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})

    render(<RelayPage />)
    expect(await screen.findByText(title)).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: action }))
    expect(window.location.hash).toBe('#/account')
  },
)

it('lists Koel Cloud approved devices immediately after approving a pairing request', async () => {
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
  vi.mocked(relay.refreshRelayPairing).mockResolvedValue({
    tailscale: null,
    allowTailscale: false,
    running: true,
    error: null,
    bind: '192.168.1.20:42179',
    approvedDevices: [],
    connectionConfig: null,
    pairingConfig: null,
    pairingExpiresInMs: null,
  })
  vi.mocked(relay.onRelayPairingChanged).mockResolvedValue(() => {})

  let approved = false
  vi.mocked(invoke).mockImplementation(async (_cmd, args) => {
    const { action } = args as { action: string }
    if (action === 'status') {
      return {
        warning: null,
        expired: false,
        hostEndpoint,
        cloudRunning: approved,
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
          { endpoint: phoneEndpoint, name: 'Test Phone', platform: 'android', role: 'client' },
        ],
      }
    }
    if (action === 'approve') {
      approved = true
      return {}
    }
    return {}
  })

  render(<RelayPage />)
  expect(await screen.findByText('Pairing request · Test Phone')).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Approve' }))
  expect(await screen.findByText('Approved via Koel Cloud · Active')).toBeVisible()
  expect(screen.getByText('Test Phone')).toBeVisible()
  expect(screen.getByText('Android')).toBeVisible()
  expect(screen.getByText(phoneEndpoint.slice(0, 12))).toBeVisible()
})

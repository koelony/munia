import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { useAppStore } from '../../../stores/appStore'
import { AccountPage } from '../../AccountPage'

import { translate } from '../../../test-utils/i18nMock'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))

beforeEach(() => {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
})

afterEach(() => {
  cleanup()
  localStorage.clear()
  useAppStore.setState(useAppStore.getInitialState())
  vi.resetAllMocks()
  vi.unstubAllEnvs()
})

it('offers sign-in again for the saved account and retains the host registration', async () => {
  localStorage.setItem('account-user', 'demo')
  localStorage.setItem('account-host', 'host-key')
  useAppStore.setState({ accountWarning: 'Sign in again' })
  vi.mocked(invoke).mockImplementation(async (_cmd, args) =>
    (args as { action?: string } | undefined)?.action === 'google'
      ? { username: 'demo' }
      : (args as { action?: string })?.action === 'register'
        ? { endpoint: 'host-key' }
        : { devices: [{ endpoint: 'host-key', name: 'Studio', role: 'host' }] },
  )
  render(<AccountPage />)
  expect(screen.getByText(/Your session ended/)).toBeVisible()
  expect(screen.queryByLabelText('Password')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Sign in with Google' }))
  await waitFor(() => expect(screen.getByText('Signed in as demo')).toBeVisible())
  expect(localStorage.getItem('account-host')).toBe('host-key')
})

it('shows the offline approval warning alongside the cached directory', async () => {
  localStorage.setItem('account-user', 'demo')
  localStorage.setItem(
    'account-devices',
    JSON.stringify([
      { name: 'Phone', endpoint: 'phone-key', role: 'client', seen: Date.now() / 1000 },
    ]),
  )
  useAppStore.setState({
    accountWarning:
      'Account service offline. Cached approvals expire seven days after their last check.',
  })
  vi.mocked(invoke).mockRejectedValue(new Error('Account service unavailable'))
  render(<AccountPage />)
  expect(screen.getByText(/Cached approvals expire seven days/)).toBeVisible()
  await waitFor(() => expect(screen.getByRole('button', { name: 'Revoke' })).toBeDisabled())
})

it('keeps this device and inactive devices out of the active peer list', async () => {
  localStorage.setItem('account-user', 'demo')
  localStorage.setItem('account-host', 'self')
  vi.mocked(invoke).mockResolvedValue({
    localEndpoint: 'self',
    devices: [
      { endpoint: 'self', name: 'Studio', role: 'host', path: 'unknown' },
      {
        endpoint: 'other',
        name: 'Travel phone',
        role: 'client',
        path: 'relay',
        seen: Date.now() / 1000 - 120,
      },
      { endpoint: 'old', name: 'Old phone', role: 'client', revoked: true },
    ],
  })
  render(<AccountPage />)
  await screen.findByText('Studio')
  expect(screen.queryByRole('button', { name: 'Register this device' })).toBeNull()
  expect(screen.getAllByRole('button', { name: 'Revoke' })).toHaveLength(1)
  expect(screen.getByText(/Device · Last seen.*Koelony relay/)).toBeVisible()
  expect(screen.queryByText(/unknown/i)).toBeNull()
  expect(screen.queryByText('Old phone')).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: /Inactive or revoked/ }))
  expect(screen.getByText('Old phone')).toBeVisible()
})

it('shows only Google sign-in by default', () => {
  render(<AccountPage />)
  expect(screen.getByRole('heading', { name: 'Account · Koel Cloud' })).toBeVisible()
  expect(screen.getByText('Connect your devices from anywhere')).toBeVisible()
  expect(screen.getAllByRole('button')).toEqual([
    screen.getByRole('button', { name: 'Sign in with Google' }),
  ])
  expect(screen.queryByLabelText('Username')).not.toBeInTheDocument()
  expect(screen.queryByLabelText('Password')).not.toBeInTheDocument()
  expect(screen.queryByText('Advanced')).not.toBeInTheDocument()
})

it.each([undefined, 'https://relay.example.test'])(
  'uses the build-time relay override or default (%s) and ignores legacy preferences',
  async (override) => {
    vi.stubEnv('VITE_KOEL_RELAY_URL', override)
    vi.stubEnv('VITE_KOEL_API_URL', undefined)
    localStorage.setItem('account-user', 'demo')
    localStorage.setItem('account-api', 'https://old-api.example.test')
    localStorage.setItem('account-relay', 'https://old-relay.example.test')
    vi.mocked(invoke).mockResolvedValue({ endpoint: 'self', devices: [] })
    render(<AccountPage />)
    fireEvent.change(screen.getByLabelText('Device name'), { target: { value: 'Studio' } })
    fireEvent.click(screen.getByRole('button', { name: 'Register this device' }))
    await waitFor(() =>
      expect(invoke).toHaveBeenCalledWith('cloud_account', {
        api: 'https://api-dev.koelony.com',
        action: 'register',
        fields: { name: 'Studio', relay: override ?? 'https://relay-dev.koelony.com' },
      }),
    )
  },
)

it('renames this device without registering it again', async () => {
  localStorage.setItem('account-user', 'demo')
  localStorage.setItem('account-host', 'self')
  const invokeMock = vi.mocked(invoke)
  let name = 'Studio'
  invokeMock.mockImplementation(async (_cmd, args) => {
    const { action, fields } = args as { action: string; fields: Record<string, string> }
    if (action === 'rename') name = fields.name
    return { localEndpoint: 'self', devices: [{ endpoint: 'self', name, role: 'host' }] }
  })
  render(<AccountPage />)
  fireEvent.click(await screen.findByRole('button', { name: 'Rename' }))
  fireEvent.change(screen.getByLabelText('New device name'), { target: { value: 'Kitchen' } })
  fireEvent.click(screen.getByRole('button', { name: 'Save name' }))
  expect(await screen.findByText('Kitchen')).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Revoke' })).toBeNull()
})

function fillAuth(username: string, password: string) {
  fireEvent.change(screen.getByLabelText('Username'), { target: { value: username } })
  fireEvent.change(screen.getByLabelText('Password'), { target: { value: password } })
}

function openCreateAccount() {
  vi.stubEnv('VITE_AGENT_TEST_LOGIN', '1')
  render(<AccountPage />)
  expect(screen.getByText('Test login (agents)')).toBeVisible()
  fireEvent.click(screen.getByRole('button', { name: 'Create a test account' }))
}

it.each([
  ['Demo', 'fixture-passphrase', 'Use 1–64 lowercase letters, digits, _ or -.'],
  ['a'.repeat(65), 'fixture-passphrase', 'Use 1–64 lowercase letters, digits, _ or -.'],
  ['demo', 'short', 'Use a password of 12–256 characters.'],
  ['demo', 'a'.repeat(257), 'Use a password of 12–256 characters.'],
])(
  'validates the registration username and password before submitting',
  (username, password, error) => {
    openCreateAccount()
    fillAuth(username, password)
    fireEvent.click(screen.getByRole('button', { name: 'Create test account' }))
    expect(screen.getByRole('status')).toHaveTextContent(error)
    expect(invoke).not.toHaveBeenCalled()
  },
)

it.each([
  [400, 'Invalid username or password.'],
  [409, 'Username unavailable'],
  [429, 'Too many attempts. Try again in five minutes.'],
])('shows the registration error for HTTP %s', async (status, copy) => {
  vi.mocked(invoke).mockRejectedValue({ status })
  openCreateAccount()
  fillAuth('demo', 'fixture-passphrase')
  fireEvent.click(screen.getByRole('button', { name: 'Create test account' }))
  await screen.findByText(copy)
  expect(invoke).toHaveBeenCalledExactlyOnceWith('cloud_account', {
    api: 'https://api-dev.koelony.com',
    action: 'createAccount',
    fields: { username: 'demo', password: 'fixture-passphrase' },
  })
  expect(screen.getByRole('button', { name: 'Sign in with Google' })).toBeVisible()
})

it('registers and signs in with the agent flag through the build-time API override', async () => {
  const api = 'http://localhost:8787'
  vi.stubEnv('VITE_KOEL_API_URL', api)
  vi.mocked(invoke).mockResolvedValue({})
  openCreateAccount()
  fillAuth('demo_1-a', 'a'.repeat(12))
  fireEvent.click(screen.getByRole('button', { name: 'Create test account' }))
  await screen.findByText('Signed in as demo_1-a')
  expect(invoke).toHaveBeenNthCalledWith(1, 'cloud_account', {
    api,
    action: 'createAccount',
    fields: { username: 'demo_1-a', password: 'a'.repeat(12) },
  })
  expect(invoke).toHaveBeenNthCalledWith(2, 'cloud_account', {
    api,
    action: 'signin',
    fields: { username: 'demo_1-a', password: 'a'.repeat(12) },
  })
})

it('labels a Google session by its verified profile', async () => {
  const username = 'google-' + 'a'.repeat(32)
  vi.mocked(invoke).mockResolvedValue({
    username,
    displayName: 'Example account',
    email: 'profile@example.test',
    devices: [],
  })
  render(<AccountPage />)
  fireEvent.click(screen.getByRole('button', { name: 'Sign in with Google' }))
  expect(
    await screen.findByText('Signed in as Example account · profile@example.test'),
  ).toBeVisible()
  expect(screen.queryByText(username, { exact: false })).not.toBeInTheDocument()
})

it('shows invalid credentials on sign-in and allows retry after registration', async () => {
  vi.mocked(invoke).mockResolvedValueOnce({}).mockRejectedValueOnce({ status: 401 })
  openCreateAccount()
  fillAuth('demo', 'fixture-passphrase')
  fireEvent.click(screen.getByRole('button', { name: 'Create test account' }))
  await screen.findByText('Invalid credentials')
  expect(screen.getByRole('button', { name: 'Sign in with password' })).toBeEnabled()
})

it('shows neutral desktop and mobile device types', async () => {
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
  vi.mocked(invoke).mockResolvedValue({
    localEndpoint: 'win-host',
    devices: [
      {
        endpoint: 'win-host',
        name: 'Workstation',
        platform: 'Windows',
        role: 'host',
        path: 'relay',
        seen: Date.now() / 1000,
      },
      {
        endpoint: 'mac-client',
        name: 'Laptop',
        platform: 'macos',
        role: 'client',
        path: 'lan',
        seen: Date.now() / 1000,
      },
      {
        endpoint: 'android-phone',
        name: 'Pocket Phone',
        platform: 'android',
        role: 'client',
        path: 'relay',
        seen: Date.now() / 1000,
      },
    ],
  })

  render(<AccountPage />)
  expect(await screen.findByText('Workstation')).toBeVisible()
  expect(screen.getByText(/Desktop · Registered · Online · Koelony relay/)).toBeVisible()
  expect(screen.getByText(/Desktop · Online · Same Wi-Fi/)).toBeVisible()
  expect(screen.getByText(/Mobile · Online · Koelony relay/)).toBeVisible()
  expect(screen.getByRole('button', { name: 'Verify this device' })).toBeVisible()
})

it('defaults the registration name to the name of this device', async () => {
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({
    platformCapabilities: {
      os: 'windows',
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
      accountDev: true,
      defaultDeviceName: 'Example workstation',
    },
  })
  vi.mocked(invoke).mockResolvedValue({ devices: [] })

  render(<AccountPage />)
  expect(await screen.findByDisplayValue('Example workstation')).toBeVisible()
  expect(screen.getByRole('button', { name: 'Register this device' })).toBeVisible()
})

it.each(['0', '1'])('shows Link Google account only for agent login (%s)', async (agentLogin) => {
  vi.stubEnv('VITE_AGENT_TEST_LOGIN', agentLogin)
  localStorage.setItem('account-user', 'demo')
  vi.mocked(invoke).mockResolvedValue({ devices: [] })
  render(<AccountPage />)
  await screen.findByRole('button', { name: 'Sign out' })
  expect(Boolean(screen.queryByRole('button', { name: 'Link Google account' }))).toBe(
    agentLogin === '1',
  )
})

it.each([
  [{ plan: 'free', weekUsed: '1240', limit: 2000 }, '760'],
  [{ plan: 'free', weekUsed: '2008', limit: 2000 }, '0'],
  [{ plan: 'lite', limit: 2000 }, 'Unlimited with Lite'],
])('loads cloud words once per signed-in account view', async (usage, expected) => {
  localStorage.setItem('account-user', 'demo')
  vi.mocked(invoke).mockImplementation(async (_command, args) =>
    (args as { action?: string } | undefined)?.action === 'wordUsage' ? usage : { devices: [] },
  )
  render(<AccountPage />)
  expect(await screen.findByText('Words left this week')).toBeVisible()
  expect(screen.getByText(expected, { exact: true })).toBeVisible()
  expect(screen.queryByText('Words in the last 7 days')).toBeNull()
  expect(
    vi
      .mocked(invoke)
      .mock.calls.filter(
        ([, args]) => (args as { action?: string } | undefined)?.action === 'wordUsage',
      ),
  ).toHaveLength(1)
})

it.each([
  ['0', '0'],
  ['3210', '3,210'],
])(
  'shows the optional seven-day total including an explicit zero',
  async (recentWords, formatted) => {
    localStorage.setItem('account-user', 'demo')
    vi.mocked(invoke).mockImplementation(async (_command, args) =>
      (args as { action?: string } | undefined)?.action === 'wordUsage'
        ? { plan: 'free', limit: 2000, recentWords }
        : { devices: [] },
    )
    render(<AccountPage />)
    expect(await screen.findByText('Words in the last 7 days')).toBeVisible()
    expect(screen.getByText(formatted, { exact: true })).toBeVisible()
  },
)

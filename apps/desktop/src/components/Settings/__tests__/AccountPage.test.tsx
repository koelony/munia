import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { useAppStore } from '../../../stores/appStore'
import { AccountPage } from '../../AccountPage'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))

afterEach(() => {
  cleanup()
  localStorage.clear()
  useAppStore.setState(useAppStore.getInitialState())
  vi.resetAllMocks()
})

it('offers sign-in again for the saved account and retains the host registration', async () => {
  localStorage.setItem('account-user', 'demo')
  localStorage.setItem('account-host', 'host-key')
  useAppStore.setState({ accountWarning: 'Sign in again' })
  vi.mocked(invoke).mockResolvedValue({
    devices: [{ endpoint: 'host-key', name: 'Mac', role: 'host' }],
  })
  render(<AccountPage />)
  expect(screen.getByRole('textbox', { name: 'Username' })).toHaveValue('demo')
  fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'fixture' } })
  fireEvent.click(screen.getByRole('button', { name: 'Sign in again' }))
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

it('keeps the local Mac and inactive devices out of the active peer list', async () => {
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
  expect(screen.queryByRole('button', { name: 'Register this Mac' })).toBeNull()
  expect(screen.getAllByRole('button', { name: 'Revoke' })).toHaveLength(1)
  expect(screen.getByText(/Phone · Last seen.*Koelony relay/)).toBeVisible()
  expect(screen.queryByText(/unknown/i)).toBeNull()
  expect(screen.queryByText('Old phone')).toBeNull()
  fireEvent.click(screen.getByRole('button', { name: /Inactive or revoked/ }))
  expect(screen.getByText('Old phone')).toBeVisible()
})

it.each([null, 'https://127.0.0.1:8443'])(
  'registers using the saved relay or its hosted default (%s)',
  async (override) => {
    localStorage.setItem('account-user', 'demo')
    if (override) localStorage.setItem('account-relay', override)
    vi.mocked(invoke).mockResolvedValue({ endpoint: 'self', devices: [] })
    render(<AccountPage />)
    fireEvent.click(screen.getByText('Advanced'))
    fireEvent.change(screen.getByLabelText('Relay URL'), {
      target: { value: 'https://unsaved.example' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Register this Mac' }))
    await waitFor(() =>
      expect(invoke).toHaveBeenCalledWith('cloud_account', {
        api: 'https://api-dev.koelony.com',
        action: 'register',
        fields: { name: 'My Mac', relay: override ?? 'https://relay-dev.koelony.com' },
      }),
    )
  },
)

it('renames the local Mac without registering it again', async () => {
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
  render(<AccountPage />)
  fireEvent.click(screen.getByRole('button', { name: 'Create account' }))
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
    fireEvent.click(screen.getByRole('button', { name: 'Create account' }))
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
  fireEvent.click(screen.getByRole('button', { name: 'Create account' }))
  await screen.findByText(copy)
  expect(invoke).toHaveBeenCalledExactlyOnceWith('cloud_account', {
    api: 'https://api-dev.koelony.com',
    action: 'createAccount',
    fields: { username: 'demo', password: 'fixture-passphrase' },
  })
  expect(screen.getByRole('button', { name: 'Continue with Google' })).toBeVisible()
})

it('registers then signs in through the saved API override', async () => {
  const api = 'http://localhost:8787'
  vi.mocked(invoke).mockResolvedValue({})
  render(<AccountPage />)
  fireEvent.click(screen.getByText('Advanced'))
  expect(screen.getByLabelText('API URL')).toHaveValue('https://api-dev.koelony.com')
  expect(screen.getByLabelText('Relay URL')).toHaveValue('https://relay-dev.koelony.com')
  const relay = 'https://127.0.0.1:8443'
  fireEvent.change(screen.getByLabelText('Relay URL'), { target: { value: relay } })
  fireEvent.change(screen.getByLabelText('API URL'), { target: { value: api } })
  fireEvent.click(screen.getByRole('button', { name: 'Save URLs' }))
  await waitFor(() => expect(screen.getByRole('button', { name: 'Create account' })).toBeEnabled())
  fireEvent.click(screen.getByRole('button', { name: 'Create account' }))
  fillAuth('demo_1-a', 'a'.repeat(12))
  fireEvent.click(screen.getByRole('button', { name: 'Create account' }))
  await screen.findByText('Signed in as demo_1-a')
  expect(localStorage.getItem('account-relay')).toBe(relay)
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

it('shows invalid credentials on sign-in and allows retry after registration', async () => {
  vi.mocked(invoke).mockResolvedValueOnce({}).mockRejectedValueOnce({ status: 401 })
  openCreateAccount()
  fillAuth('demo', 'fixture-passphrase')
  fireEvent.click(screen.getByRole('button', { name: 'Create account' }))
  await screen.findByText('Invalid credentials')
  expect(screen.getByRole('button', { name: 'Sign in to Koelony' })).toBeEnabled()
})

it('renders actual device platforms and Windows registration labels', async () => {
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
  expect(screen.getByText(/Windows · Registered · Online · Koelony relay/)).toBeVisible()
  expect(screen.getByText(/macOS · Online · Same Wi-Fi/)).toBeVisible()
  expect(screen.getByText(/Android · Online · Koelony relay/)).toBeVisible()
  expect(screen.getByRole('button', { name: 'Verify this PC' })).toBeVisible()
})

it('defaults unregistered Windows devices to My PC and Register this PC', async () => {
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
  vi.mocked(invoke).mockResolvedValue({ devices: [] })

  render(<AccountPage />)
  expect(await screen.findByDisplayValue('My PC')).toBeVisible()
  expect(screen.getByRole('button', { name: 'Register this PC' })).toBeVisible()
})

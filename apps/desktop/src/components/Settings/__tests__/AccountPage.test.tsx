import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { openUrl } from '@tauri-apps/plugin-opener'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { useAppStore } from '../../../stores/appStore'
import { AccountPage } from '../../AccountPage'

import { translate } from '../../../test-utils/i18nMock'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn() }))

beforeEach(() => {
  vi.mocked(openUrl).mockResolvedValue(undefined)
  vi.stubEnv('VITE_KOEL_APP_URL', '')
  vi.stubEnv('VITE_KOEL_API_URL', 'https://api-dev.koelony.com')
  vi.stubEnv('VITE_KOEL_RELAY_URL', 'https://relay-dev.koelony.com')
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
  expect(invoke).not.toHaveBeenCalledWith('select_cloud_host', expect.anything())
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
  expect(screen.getByRole('heading', { name: 'Account · Koelony Cloud' })).toBeVisible()
  expect(screen.getByText(/automatically selects Koelony Cloud/i)).toBeVisible()
  expect(screen.queryByRole('checkbox')).toBeNull()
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
    if (override) vi.stubEnv('VITE_KOEL_RELAY_URL', override)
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
  expect(invoke).toHaveBeenCalledWith('select_cloud_host', { api: 'https://api-dev.koelony.com' })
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
  [{ plan: 'free', weekUsed: '45', limit: 120 }, 'Free', '75'],
  [{ plan: 'free', weekUsed: '124', limit: 120 }, 'Free', '0'],
  [{ plan: 'lite', recentWords: '4592' }, 'Lite', '4,592'],
])('shows a single membership and usage display for %o', async (usage, plan, expected) => {
  localStorage.setItem('account-user', 'demo')
  vi.mocked(invoke).mockImplementation(async (_command, args) =>
    (args as { action?: string } | undefined)?.action === 'wordUsage' ? usage : { devices: [] },
  )
  render(<AccountPage />)
  expect(await screen.findByText(plan)).toBeVisible()
  expect(screen.getByText(expected)).toBeVisible()
  expect(screen.queryByRole('button', { name: 'Manage plan' })).toBeNull()
  if (usage.plan === 'free') {
    expect(screen.getByRole('progressbar', { name: 'Weekly Cloud words left' })).toHaveAttribute(
      'value',
      expected,
    )
    expect(screen.queryByText(/Cloud words in the last 7 days/)).toBeNull()
  } else {
    expect(screen.queryByRole('progressbar')).toBeNull()
  }
  expect(
    vi
      .mocked(invoke)
      .mock.calls.filter(
        ([, args]) => (args as { action?: string } | undefined)?.action === 'wordUsage',
      ),
  ).toHaveLength(1)
})

it.each(['answers', 'fails'])('holds the place of usage until the request %s', async (outcome) => {
  vi.stubEnv('VITE_KOEL_APP_URL', 'https://account.example.test')
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({ accountProfile: { username: 'demo', plan: 'free' } })
  let settle!: () => void
  const usage = new Promise((resolve, reject) => {
    settle = () =>
      outcome === 'answers'
        ? resolve({ plan: 'free', weekUsed: '45', limit: 120 })
        : reject(new Error('offline'))
  })
  vi.mocked(invoke).mockImplementation(async (_command, args) =>
    (args as { action?: string } | undefined)?.action === 'wordUsage' ? usage : { devices: [] },
  )
  const first = render(<AccountPage />)
  const loading = () => screen.queryByRole('status', { name: 'Loading your Cloud usage…' })
  expect(loading()).toBeVisible()
  expect(screen.getByText('Free')).toBeVisible()
  expect(screen.getByRole('button', { name: 'Manage plan' })).toBeEnabled()
  await act(async () => settle())
  expect(loading()).toBeNull()
  expect(Boolean(screen.queryByText('75'))).toBe(outcome === 'answers')
  if (outcome === 'answers') {
    first.unmount()
    render(<AccountPage />)
    expect(loading()).toBeNull()
    expect(screen.getByText('75')).toBeVisible()
  }
})

it('stops holding the place when usage also fails after a visit to the website', async () => {
  vi.stubEnv('VITE_KOEL_APP_URL', 'https://account.example.test')
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({ accountProfile: { username: 'demo', plan: 'free' } })
  let requests = 0
  vi.mocked(invoke).mockImplementation(async (_command, args) => {
    if ((args as { action?: string } | undefined)?.action !== 'wordUsage') return { devices: [] }
    requests += 1
    return requests === 1 ? new Promise(() => {}) : Promise.reject(new Error('offline'))
  })
  render(<AccountPage />)
  const loading = () => screen.queryByRole('status', { name: 'Loading your Cloud usage…' })
  expect(loading()).toBeVisible()
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'Manage plan' }))
  })
  await act(async () => {
    window.dispatchEvent(new Event('focus'))
  })
  expect(requests).toBe(2)
  expect(loading()).toBeNull()
})

it.each(['Manage plan', 'Explore Lite'])(
  'refreshes usage after opening %s and returning',
  async (label) => {
    vi.stubEnv('VITE_KOEL_APP_URL', 'https://account.example.test')
    localStorage.setItem('account-user', 'repeat')
    const free = { username: 'repeat', plan: 'free' as const }
    useAppStore.setState({ accountProfile: free })
    let plan = 'free'
    const actions: string[] = []
    vi.mocked(invoke).mockImplementation(async (_command, args) => {
      const action = (args as { action?: string } | undefined)?.action ?? ''
      actions.push(action)
      if (action === 'wordUsage')
        return { plan, limit: 120, recentWords: plan === 'lite' ? '1234' : '0' }
      if (action === 'session') return { ...free, plan, planPeriodEnd: '2099-01-12T12:00:00Z' }
      return { devices: [] }
    })
    const count = (action: string) => actions.filter((name) => name === action).length
    const first = render(<AccountPage />)
    await screen.findByRole('button', { name: 'Manage plan' })
    first.unmount()
    render(<AccountPage />)
    const manage = await screen.findByRole('button', { name: label })
    expect(screen.getByRole('button', { name: 'Explore Lite' })).toBeVisible()
    await act(async () => {
      fireEvent.click(manage)
    })
    expect(openUrl).toHaveBeenCalledWith('https://account.example.test/account')
    expect(count('wordUsage')).toBe(1)
    expect(count('session')).toBe(0)
    plan = 'lite'
    await act(async () => {
      window.dispatchEvent(new Event('focus'))
    })
    expect(await screen.findByText('1,234')).toBeVisible()
    expect(await screen.findByText(/Lite renews/)).toBeVisible()
    expect(screen.queryByRole('button', { name: 'Explore Lite' })).toBeNull()
    expect(count('wordUsage')).toBe(2)
    expect(count('session')).toBe(1)
    window.dispatchEvent(new Event('focus'))
    expect(count('wordUsage')).toBe(2)
  },
)

it('says so when the browser does not open', async () => {
  vi.stubEnv('VITE_KOEL_APP_URL', 'https://account.example.test')
  localStorage.setItem('account-user', 'demo')
  vi.mocked(openUrl).mockRejectedValueOnce(new Error('blocked'))
  vi.mocked(invoke).mockImplementation(async (_command, args) =>
    (args as { action?: string } | undefined)?.action === 'wordUsage'
      ? { plan: 'free', limit: 120 }
      : { devices: [] },
  )
  render(<AccountPage />)
  fireEvent.click(await screen.findByRole('button', { name: 'Manage plan' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('Couldn’t open your browser')
})

it.each(['free', 'lite'])(
  'distinguishes an explicit zero from unavailable recent usage on %s',
  async (plan) => {
    localStorage.setItem('account-user', 'test')
    vi.mocked(invoke).mockImplementation(async (_command, args) =>
      (args as { action?: string } | undefined)?.action === 'wordUsage'
        ? { plan, recentWords: '0' }
        : { devices: [] },
    )
    render(<AccountPage />)
    expect(await screen.findByText('0')).toBeVisible()
    expect(screen.getByText(/Cloud words in the last 7 days/)).toBeVisible()
  },
)

it('uses the server end date and hides a missing total instead of estimating daily usage', async () => {
  localStorage.setItem('account-user', 'test')
  useAppStore.setState({
    accountProfile: {
      username: 'test',
      plan: 'lite',
      planPeriodEnd: '2099-01-12T12:00:00Z',
      planCancelAtPeriodEnd: true,
    },
  })
  vi.mocked(invoke).mockImplementation(async (_command, args) =>
    (args as { action?: string } | undefined)?.action === 'wordUsage'
      ? { plan: 'lite' }
      : { devices: [] },
  )
  render(<AccountPage />)
  expect(await screen.findByText(/Lite ends/)).toHaveTextContent('2099')
  expect(screen.queryByText(/Lite renews/)).toBeNull()
  expect(screen.queryByText(/Cloud words in the last 7 days/)).toBeNull()
})

it('discards an earlier account response after a switch', async () => {
  localStorage.setItem('account-user', 'first')
  let finish!: (usage: unknown) => void
  const pending = new Promise((resolve) => {
    finish = resolve
  })
  vi.mocked(invoke).mockImplementation(async (_command, args) =>
    (args as { action?: string } | undefined)?.action === 'wordUsage' ? pending : { devices: [] },
  )
  const page = render(<AccountPage />)
  page.unmount()
  localStorage.setItem('account-user', 'second')
  await act(async () => finish({ plan: 'lite', recentWords: '10' }))
  expect(useAppStore.getState().accountUsage).toBeNull()
})

it('omits membership and its request with Cloud off', () => {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'false')
  localStorage.setItem('account-user', 'test')
  useAppStore.setState({ accountProfile: { username: 'test', plan: 'lite' } })
  vi.mocked(invoke).mockResolvedValue({ devices: [] })
  render(<AccountPage />)
  expect(screen.queryByText('Lite')).toBeNull()
  expect(invoke).not.toHaveBeenCalledWith(
    'cloud_account',
    expect.objectContaining({ action: 'wordUsage' }),
  )
})

it('requires typed confirmation and clears the saved account when deletion is accepted', async () => {
  const dialog = HTMLDialogElement.prototype
  const showModal = Object.getOwnPropertyDescriptor(dialog, 'showModal')
  const close = Object.getOwnPropertyDescriptor(dialog, 'close')
  Object.defineProperties(dialog, {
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
    localStorage.setItem('account-user', 'demo')
    vi.mocked(invoke).mockImplementation(async (_cmd, args) =>
      (args as { action?: string } | undefined)?.action === 'deleteAccount'
        ? { pending: true }
        : { devices: [] },
    )
    render(<AccountPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Delete account' }))
    const submit = screen.getByRole('button', { name: 'Verify and delete' })
    expect(submit).toBeDisabled()
    fireEvent.change(screen.getByLabelText('Type DELETE to confirm.'), {
      target: { value: 'DELETE' },
    })
    fireEvent.click(submit)
    await waitFor(() =>
      expect(invoke).toHaveBeenCalledWith('cloud_account', {
        api: 'https://api-dev.koelony.com',
        action: 'deleteAccount',
        fields: { confirmation: 'DELETE', attempt: expect.any(String) },
      }),
    )
    expect(await screen.findByText(/Your deletion request was accepted/)).toBeVisible()
    expect(localStorage.getItem('account-user')).toBeNull()
  } finally {
    cleanup()
    if (showModal) Object.defineProperty(dialog, 'showModal', showModal)
    else Reflect.deleteProperty(dialog, 'showModal')
    if (close) Object.defineProperty(dialog, 'close', close)
    else Reflect.deleteProperty(dialog, 'close')
  }
})

it('cancels a pending Google verification for that attempt and closes the dialog', async () => {
  const dialog = HTMLDialogElement.prototype
  const showModal = Object.getOwnPropertyDescriptor(dialog, 'showModal')
  const close = Object.getOwnPropertyDescriptor(dialog, 'close')
  Object.defineProperties(dialog, {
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
    localStorage.setItem('account-user', 'demo')
    let reject: (reason: unknown) => void = () => {}
    vi.mocked(invoke).mockImplementation(async (_cmd, args) => {
      const { action } = (args as { action?: string } | undefined) ?? {}
      if (action === 'deleteAccount')
        return new Promise((_, fail) => {
          reject = fail
        })
      if (action === 'cancelDeleteAccount') {
        reject('cancelled')
        return {}
      }
      return { devices: [] }
    })
    render(<AccountPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Delete account' }))
    fireEvent.change(screen.getByLabelText('Type DELETE to confirm.'), {
      target: { value: 'DELETE' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Verify and delete' }))
    const cancel = await screen.findByRole('button', { name: 'Cancel' })
    await waitFor(() =>
      expect(screen.getByRole('button', { name: 'Waiting for Google…' })).toBeDisabled(),
    )
    expect(cancel).toBeEnabled()
    fireEvent.click(cancel)
    const started = vi
      .mocked(invoke)
      .mock.calls.find(([, args]) => (args as { action?: string }).action === 'deleteAccount')
    const attempt = (started?.[1] as { fields: { attempt: string } }).fields.attempt
    expect(invoke).toHaveBeenCalledWith('cloud_account', {
      api: 'https://api-dev.koelony.com',
      action: 'cancelDeleteAccount',
      fields: { attempt },
    })
    await waitFor(() =>
      expect(screen.queryByRole('heading', { name: 'Delete account' })).toBeNull(),
    )
    expect(screen.queryByRole('alert')).toBeNull()
    expect(localStorage.getItem('account-user')).toBe('demo')
  } finally {
    cleanup()
    if (showModal) Object.defineProperty(dialog, 'showModal', showModal)
    else Reflect.deleteProperty(dialog, 'showModal')
    if (close) Object.defineProperty(dialog, 'close', close)
    else Reflect.deleteProperty(dialog, 'close')
  }
})

it('keeps the new session and registers the device if Cloud selection fails', async () => {
  vi.mocked(invoke).mockImplementation(async (cmd, args) => {
    if (cmd === 'select_cloud_host') throw { code: 'network' }
    const action = (args as { action?: string })?.action
    if (action === 'google') return { username: 'fixture' }
    if (action === 'register') return { endpoint: 'registered' }
    if (action === 'list')
      return {
        localEndpoint: 'registered',
        devices: [{ endpoint: 'registered', role: 'client', name: 'Studio' }],
      }
    return { devices: [] }
  })
  render(<AccountPage />)
  fireEvent.click(screen.getByRole('button', { name: 'Sign in with Google' }))
  expect(await screen.findByText(translate('hosted.errors.network'))).toBeVisible()
  expect(localStorage.getItem('account-host')).toBe('registered')
  expect(localStorage.getItem('account-user')).toBe('fixture')
  expect(
    vi.mocked(invoke).mock.calls.filter(([name]) => name === 'select_cloud_host'),
  ).toHaveLength(1)
})

import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { afterEach, expect, it, vi } from 'vitest'
import '../../i18n'
import { isOnlineSpeechDevice } from '../../lib/cloudSourceChoice'
import { useAppStore } from '../../stores/appStore'
import { CloudSourceChoice } from '../CloudSourceChoice'
import { CloudUpgradeLink } from '../CloudUpgradeLink'

vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn().mockResolvedValue(undefined) }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn().mockRejectedValue(new Error('Offline')) }))

function cacheUsage(weekUsed: string, at = Date.now(), resetsAt?: string) {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
  vi.stubEnv('VITE_KOEL_APP_URL', 'https://app.koelony.com')
  localStorage.setItem('account-user', 'demo')
  useAppStore.setState({
    accountUsage: {
      user: 'demo',
      at,
      usage: { plan: 'free', limit: 2000, weekUsed, resetsAt },
    },
  })
}

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
  vi.clearAllMocks()
  useAppStore.setState({ accountUsage: null })
  localStorage.removeItem('account-user')
})

it.each(['app-dev', 'app-staging', 'app'])(
  'opens the %s plan page without reselecting Cloud at 80% usage',
  async (site) => {
    cacheUsage('1600')
    vi.stubEnv('VITE_KOEL_APP_URL', `https://${site}.koelony.com`)
    const onChange = vi.fn()
    render(
      <CloudSourceChoice
        plan="free"
        source="cloud"
        user="demo"
        onChange={onChange}
        hasDevices={false}
      />,
    )
    expect(screen.getByText('400 of 2,000 words left this week')).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Explore Lite' }))
    await waitFor(() => expect(openUrl).toHaveBeenCalledWith(`https://${site}.koelony.com/account`))
    expect(onChange).not.toHaveBeenCalled()
  },
)

it('puts Cloud first and explains what leaves the device for both ways to switch', () => {
  cacheUsage('1900')
  const choose = vi.fn()
  const props = {
    plan: 'free',
    user: 'demo',
    source: 'local',
    onChange: choose,
    hasDevices: true,
  } as const
  const { rerender } = render(<CloudSourceChoice {...props} />)
  const cloud = screen.getAllByRole('radio')[0]
  expect(cloud).toHaveAccessibleName('Koelony Cloud')
  const action = screen.getByRole('button', { name: 'Switch to Cloud' })
  for (const control of [cloud, action]) {
    expect(control).toHaveAccessibleDescription(
      /No model download.*2,000 words.*Audio and text are sent to the cloud/,
    )
    fireEvent.click(control)
    expect(choose).toHaveBeenCalledExactlyOnceWith('cloud')
    choose.mockClear()
  }
  expect(screen.queryByText('Explore Lite')).toBeNull()
  rerender(<CloudSourceChoice {...props} busy />)
  expect(action).toBeDisabled()
  expect(cloud).toBeDisabled()
})

it('shows the remaining allowance below 80% without an offer and ignores another account’s cache', () => {
  cacheUsage('1599')
  const { rerender } = render(
    <CloudSourceChoice plan="free" user="demo" source="cloud" onChange={vi.fn()} hasDevices />,
  )
  expect(screen.getByText('401 of 2,000 words left this week')).toBeVisible()
  expect(screen.queryByText('Explore Lite')).toBeNull()
  rerender(
    <CloudSourceChoice plan="free" user="another" source="cloud" onChange={vi.fn()} hasDevices />,
  )
  expect(screen.getByText('2,000 words a week')).toBeVisible()
})

it.each([
  ['stale', '1900', 60_000, undefined],
  ['reset', '2000', 0, '2000-01-01T00:00:00Z'],
  ['invalid', 'unknown', 0, undefined],
] as const)('ignores %s balances when deciding whether to offer Lite', (_, used, age, reset) => {
  cacheUsage(used, Date.now() - age, reset)
  render(<CloudSourceChoice plan="free" user="demo" source="cloud" onChange={vi.fn()} hasDevices />)
  expect(screen.getByText('2,000 words a week')).toBeVisible()
  expect(screen.queryByText('Explore Lite')).toBeNull()
  expect(screen.queryByRole('status')).toBeNull()
})

it('keeps the notice on onboarding and never offers Lite to a Lite account', () => {
  cacheUsage('1800')
  const props = { source: 'cloud' as const, user: 'demo', onChange: vi.fn(), hasDevices: true }
  const { rerender } = render(<CloudSourceChoice {...props} plan="free" onboarding />)
  expect(screen.getByRole('radio', { name: 'Koelony Cloud' })).toHaveAccessibleDescription(
    /Audio and text/,
  )
  expect(screen.queryByText('Explore Lite')).toBeNull()
  rerender(<CloudSourceChoice {...props} plan="lite" />)
  expect(screen.getByText('Koelony Lite · In use')).toBeVisible()
  expect(screen.getByText('Selected')).toBeVisible()
  expect(screen.queryByText('Explore Lite')).toBeNull()
  rerender(<CloudSourceChoice {...props} plan="lite" quota={{ code: 'quota_exhausted' }} />)
  expect(screen.getByRole('status')).toHaveTextContent('Weekly Cloud words used up')
  expect(screen.queryByText('Explore Lite')).toBeNull()
})

it('shows exhaustion and keeps the device picker available without an account site', () => {
  cacheUsage('2000')
  vi.stubEnv('VITE_KOEL_APP_URL', '')
  render(<CloudSourceChoice plan="free" user="demo" source="cloud" onChange={vi.fn()} hasDevices />)
  expect(screen.getByRole('status')).toHaveTextContent('Weekly Cloud words used up')
  expect(screen.getByRole('radio', { name: /My devices/ })).toBeEnabled()
  expect(screen.queryByText('Explore Lite')).toBeNull()
})

it('shows the exact 402 reset time and keeps pairing and upgrade available', () => {
  vi.stubEnv('VITE_KOEL_APP_URL', 'https://app-staging.koelony.com')
  const choose = vi.fn()
  render(
    <CloudSourceChoice
      plan="free"
      source="cloud"
      onChange={choose}
      hasDevices
      quota={{ code: 'quota_exhausted', resetsAtMs: Date.parse('2099-01-05T00:00:00Z') }}
    />,
  )
  expect(screen.getByRole('status')).toHaveTextContent(/Weekly Cloud words used up.*Mon.*08:00/)
  expect(screen.getByRole('button', { name: 'Explore Lite' })).toBeVisible()
  fireEvent.click(screen.getByRole('radio', { name: /My devices/ }))
  expect(choose).toHaveBeenCalledWith('devices')
})

it('only reports a successful browser launch after the plan page opens', async () => {
  vi.stubEnv('VITE_KOEL_APP_URL', 'https://app.koelony.com')
  vi.mocked(openUrl).mockRejectedValueOnce(new Error('Failed'))
  const opened = vi.fn()
  render(<CloudUpgradeLink onOpened={opened} />)
  const button = screen.getByRole('button', { name: 'Explore Lite' })
  fireEvent.click(button)
  expect(await screen.findByRole('alert')).toHaveTextContent('Couldn’t open your browser')
  expect(opened).not.toHaveBeenCalled()
  fireEvent.click(button)
  await waitFor(() => expect(opened).toHaveBeenCalledOnce())
  expect(screen.queryByRole('alert')).toBeNull()
})

it('identifies online devices for the paired device picker', () => {
  const now = 1_800_000_000_000
  const seen = now / 1000
  expect(isOnlineSpeechDevice({ seen }, now)).toBe(true)
  expect(isOnlineSpeechDevice({ seen: seen - 60 }, now)).toBe(false)
  expect(isOnlineSpeechDevice({ seen, speechReady: false }, now)).toBe(false)
})

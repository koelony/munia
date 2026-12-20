import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { afterEach, expect, it, vi } from 'vitest'
import '../../i18n'
import { initialCloudSource, isOnlineSpeechDevice } from '../../lib/cloudSourceChoice'
import { useAppStore } from '../../stores/appStore'
import { CloudSourceChoice } from '../CloudSourceChoice'

vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn().mockResolvedValue(undefined) }))

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
  vi.clearAllMocks()
  useAppStore.setState({ accountUsage: null })
  localStorage.removeItem('account-user')
})

it.each(['app-dev', 'app-staging', 'app'])(
  'opens the %s plan page without selecting Cloud',
  async (site) => {
    vi.stubEnv('VITE_KOEL_APP_URL', `https://${site}.koelony.com`)
    const onChange = vi.fn()
    render(<CloudSourceChoice plan="free" source="local" onChange={onChange} hasDevices={false} />)
    expect(screen.getByRole('radio', { name: /Koelony Cloud/ })).toBeEnabled()
    fireEvent.click(screen.getByRole('button', { name: 'Upgrade' }))
    await waitFor(() => expect(openUrl).toHaveBeenCalledWith(`https://${site}.koelony.com/account`))
    expect(onChange).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('radio', { name: /Koelony Cloud/ }))
    expect(onChange).toHaveBeenCalledWith('cloud')
  },
)

it('keeps the Free Cloud card selectable when the account site is unavailable', () => {
  vi.stubEnv('VITE_KOEL_APP_URL', '')
  render(<CloudSourceChoice plan="free" source="local" onChange={vi.fn()} hasDevices={false} />)
  expect(screen.getByText('2,000 words a week')).toBeVisible()
  expect(screen.getByRole('radio', { name: /Koelony Cloud/ })).toBeEnabled()
  expect(screen.queryByRole('button', { name: /Upgrade/ })).toBeNull()
})

it('uses the signed-in account’s word balance and ignores another account’s cache', () => {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', 'true')
  useAppStore.setState({
    accountUsage: {
      user: 'demo',
      at: Date.now(),
      usage: { plan: 'free', limit: 2000, weekUsed: '760' },
    },
  })
  const { rerender } = render(
    <CloudSourceChoice plan="free" user="demo" source="cloud" onChange={vi.fn()} hasDevices />,
  )
  expect(screen.getByText('2,000 words a week · 1,240 left')).toBeVisible()
  rerender(
    <CloudSourceChoice plan="free" user="another" source="cloud" onChange={vi.fn()} hasDevices />,
  )
  expect(screen.getByText('2,000 words a week')).toBeVisible()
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
      quota={{ code: 'quota_exhausted', resetsAtMs: Date.parse('2026-12-21T00:00:00Z') }}
    />,
  )
  expect(screen.getByRole('status')).toHaveTextContent(/Weekly Cloud words used up.*Mon.*08:00/)
  expect(screen.getByRole('button', { name: 'Upgrade' })).toBeVisible()
  fireEvent.click(screen.getByRole('radio', { name: /My devices/ }))
  expect(choose).toHaveBeenCalledWith('devices')
})

it('prefers a recently seen device for both plans and otherwise chooses Cloud', () => {
  const now = 1_800_000_000_000
  const seen = now / 1000
  expect(initialCloudSource(isOnlineSpeechDevice({ seen }, now))).toBe('devices')
  expect(initialCloudSource(isOnlineSpeechDevice({ seen: seen - 60 }, now))).toBe('cloud')
  expect(initialCloudSource(isOnlineSpeechDevice({ seen, speechReady: false }, now))).toBe('cloud')
  expect(initialCloudSource(false)).toBe('cloud')
})

import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { afterEach, expect, it, vi } from 'vitest'
import '../../i18n'
import { initialCloudSource, isOnlineSpeechDevice } from '../../lib/cloudSourceChoice'
import { CloudSourceChoice } from '../CloudSourceChoice'

vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn().mockResolvedValue(undefined) }))

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
  vi.clearAllMocks()
})

it.each(['app-dev', 'app-staging', 'app'])(
  'opens the %s plan page without selecting Cloud',
  async (site) => {
    vi.stubEnv('VITE_KOEL_APP_URL', `https://${site}.koelony.com`)
    const onChange = vi.fn()
    render(<CloudSourceChoice plan="free" source="local" onChange={onChange} hasDevices={false} />)
    expect(screen.queryByRole('radio', { name: /Koelony Cloud/ })).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: /Koelony Cloud.*Upgrade/ }))
    await waitFor(() => expect(openUrl).toHaveBeenCalledWith(`https://${site}.koelony.com/account`))
    expect(onChange).not.toHaveBeenCalled()
  },
)

it('keeps the Free Cloud card inactive when the account site is unavailable', () => {
  vi.stubEnv('VITE_KOEL_APP_URL', '')
  render(<CloudSourceChoice plan="free" source="local" onChange={vi.fn()} hasDevices={false} />)
  expect(screen.getByText('Only upgraded plans can connect.')).toBeVisible()
  expect(screen.queryByRole('radio', { name: /Koelony Cloud/ })).toBeNull()
  expect(screen.queryByRole('button', { name: /Upgrade/ })).toBeNull()
})

it('prefers a recently seen device for Lite and otherwise chooses Cloud', () => {
  const now = 1_800_000_000_000
  const seen = now / 1000
  expect(initialCloudSource('lite', isOnlineSpeechDevice({ seen }, now))).toBe('devices')
  expect(initialCloudSource('lite', isOnlineSpeechDevice({ seen: seen - 60 }, now))).toBe('cloud')
  expect(initialCloudSource('lite', isOnlineSpeechDevice({ seen, speechReady: false }, now))).toBe(
    'cloud',
  )
  expect(initialCloudSource('free', true)).toBe('local')
})

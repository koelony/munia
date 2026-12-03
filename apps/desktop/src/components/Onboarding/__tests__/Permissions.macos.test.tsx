import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { openPrivacySettings, type PermissionStatus } from '../../../lib/tauri'
import { useAppStore } from '../../../stores/appStore'
import { deferred } from '../../../test-utils/deferred'
import { PERMISSION_POLL_MS, usePermissions, type PermissionApi } from '../usePermissions'
import { WelcomeStep } from '../WelcomeStep'

vi.mock('../../../lib/tauri', async (original) => ({
  ...(await original<typeof import('../../../lib/tauri')>()),
  openPrivacySettings: vi.fn(),
}))
vi.mock('react-i18next', async () => {
  const { translate } = await import('../../../test-utils/i18nMock')
  return { useTranslation: () => ({ t: translate }) }
})

function grantedApi() {
  return {
    getMicrophonePermission: vi.fn<() => Promise<PermissionStatus>>().mockResolvedValue('granted'),
    getAutomationPermission: vi.fn<() => Promise<PermissionStatus>>().mockResolvedValue('granted'),
    checkAccessibilityPermission: vi.fn().mockResolvedValue(true),
    requestAccessibilityPermission: vi.fn().mockResolvedValue(false),
    requestMicrophonePermission: vi.fn<() => Promise<PermissionStatus>>(),
    requestAutomationPermission: vi.fn<() => Promise<PermissionStatus>>(),
    resumeHotkey: vi.fn().mockResolvedValue(undefined),
  } satisfies PermissionApi
}

function Welcome({ api }: { api: PermissionApi }) {
  return <WelcomeStep permissions={usePermissions(true, api)} onSkip={() => {}} />
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.spyOn(navigator, 'platform', 'get').mockReturnValue('MacIntel')
  vi.mocked(openPrivacySettings).mockReset().mockResolvedValue(undefined)
  useAppStore.setState(useAppStore.getInitialState())
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.restoreAllMocks()
})

it.each(['microphone', 'automation', 'accessibility'] as const)(
  'refreshes the %s row on revocation and links to its privacy pane',
  async (id) => {
    const api = grantedApi()
    render(<Welcome api={api} />)
    await act(async () => vi.advanceTimersByTimeAsync(0))
    const row = screen.getByTestId('permission-' + id)
    expect(row).toHaveAttribute('data-status', 'granted')
    if (id === 'microphone') api.getMicrophonePermission.mockResolvedValue('denied')
    if (id === 'automation') api.getAutomationPermission.mockResolvedValue('denied')
    if (id === 'accessibility') api.checkAccessibilityPermission.mockResolvedValue(false)
    await act(async () => vi.advanceTimersByTimeAsync(PERMISSION_POLL_MS))
    expect(screen.getByRole('button', { name: 'Skip for now' })).toBeVisible()
    if (id === 'accessibility') {
      expect(useAppStore.getState().accessibilityTrusted).toBe(false)
      expect(row).toHaveAttribute('data-status', 'not_determined')
      await act(async () => {
        fireEvent.click(within(row).getByRole('button', { name: /grant/i }))
      })
    } else {
      expect(row).toHaveAttribute('data-status', 'denied')
    }
    await act(async () => {
      fireEvent.click(within(row).getByRole('button', { name: 'Open Settings' }))
    })
    expect(openPrivacySettings).toHaveBeenCalledWith(id)
    expect(api.resumeHotkey).not.toHaveBeenCalled()
  },
)

it('prevents a second microphone request while the permission reply is pending', async () => {
  const api = grantedApi()
  api.getMicrophonePermission.mockResolvedValue('not_determined')
  const reply = deferred<PermissionStatus>()
  api.requestMicrophonePermission.mockReturnValue(reply.promise)
  render(<Welcome api={api} />)
  await act(async () => vi.advanceTimersByTimeAsync(0))
  const grant = screen.getByRole('button', { name: 'Grant Microphone' })
  fireEvent.click(grant)
  expect(grant).toBeDisabled()
  fireEvent.click(grant)
  expect(api.requestMicrophonePermission).toHaveBeenCalledOnce()
  await act(async () => reply.resolve('denied'))
  expect(
    within(screen.getByTestId('permission-microphone')).getByRole('button', {
      name: 'Open Settings',
    }),
  ).toBeEnabled()
})

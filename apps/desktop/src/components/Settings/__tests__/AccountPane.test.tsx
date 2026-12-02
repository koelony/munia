import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { useAppStore } from '../../../stores/appStore'
import { AccountPane } from '../AccountPane'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))

afterEach(() => {
  cleanup()
  localStorage.clear()
  useAppStore.setState({ accountWarning: null })
  vi.resetAllMocks()
})

it('offers sign-in again for the saved account and retains the host registration', async () => {
  localStorage.setItem('account-user', 'demo')
  localStorage.setItem('account-host', 'host-key')
  useAppStore.setState({ accountWarning: 'Sign in again' })
  vi.mocked(invoke).mockResolvedValue({
    devices: [{ endpoint: 'host-key', name: 'Mac', role: 'host' }],
  })
  render(<AccountPane />)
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
    JSON.stringify([{ name: 'Phone', endpoint: 'phone-key', role: 'client' }]),
  )
  useAppStore.setState({
    accountWarning:
      'Account service offline. Cached approvals expire seven days after their last check.',
  })
  vi.mocked(invoke).mockRejectedValue(new Error('Account service unavailable'))
  render(<AccountPane />)
  expect(screen.getByText(/Cached approvals expire seven days/)).toBeVisible()
  await waitFor(() => expect(screen.getByRole('button', { name: 'Revoke' })).toBeDisabled())
})

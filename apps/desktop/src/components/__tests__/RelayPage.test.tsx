import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import * as relay from '../../lib/relay'
import { translate } from '../../test-utils/i18nMock'
import { RelayPage } from '../RelayPage'

vi.mock('../../lib/relay')
vi.mock('@tauri-apps/plugin-clipboard-manager', () => ({ writeText: vi.fn() }))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))

it('shows the exact same server payload in the text field, QR and clipboard', async () => {
  const off: relay.RelayStatus = {
    running: false,
    error: null,
    bind: '192.168.1.20:42179',
    approvedClients: [],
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

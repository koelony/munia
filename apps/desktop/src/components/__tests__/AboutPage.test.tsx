import { cleanup, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { openUrl } from '@tauri-apps/plugin-opener'
import { afterEach, expect, it, vi } from 'vitest'
import { APP_NAME, APP_VERSION, APP_REPO_URL } from '../../lib/constants'
import { AboutPage } from '../AboutPage'

vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn() }))
vi.mock('react-i18next', async () => {
  const { translate } = await import('../../test-utils/i18nMock')
  return { useTranslation: () => ({ t: translate }) }
})
afterEach(cleanup)

it('shows the installed version and opens the displayed repository with the keyboard', async () => {
  const user = userEvent.setup()
  render(<AboutPage />)
  expect(screen.getByRole('heading', { name: APP_NAME })).toBeVisible()
  expect(screen.getByText(new RegExp(APP_VERSION.replaceAll('.', '\\.')))).toBeVisible()
  await user.tab()
  expect(screen.getByRole('button', { name: /github\.com/ })).toHaveFocus()
  await user.keyboard('{Enter}')
  expect(openUrl).toHaveBeenCalledWith(APP_REPO_URL)
})

import { cleanup, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import { NeedsLiveInfo } from '../NeedsLiveInfo'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }))
afterEach(cleanup)
it.each([
  [null, 'ask.liveBody'],
  ['failed', 'ask.liveBodySearchFailed'],
  ['noResults', 'ask.liveBodyNoResults'],
] as const)('explains %s and lets the user answer or close', async (liveSearch, body) => {
  const props = { onAnswerAnyway: vi.fn(), onClose: vi.fn(), liveSearch }
  const user = userEvent.setup()
  const view = render(<NeedsLiveInfo {...props} />)
  expect(screen.getByText(body)).toBeVisible()
  await user.click(screen.getByRole('button', { name: 'ask.answerAnyway' }))
  expect(props.onAnswerAnyway).toHaveBeenCalledOnce()
  view.rerender(<NeedsLiveInfo {...props} answering />)
  const answer = screen.getByRole('button', { name: 'ask.answerAnyway' })
  expect(answer).toBeDisabled()
  await user.click(answer)
  expect(props.onAnswerAnyway).toHaveBeenCalledOnce()
  await user.click(screen.getByRole('button', { name: 'ask.close' }))
  expect(props.onClose).toHaveBeenCalledOnce()
})

import { cleanup, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import { DictionaryImportDialog } from '../DictionaryImportDialog'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }))
afterEach(cleanup)

function preview(accepted: number, committing = false) {
  const onConfirm = vi.fn()
  const onCancel = vi.fn()
  render(
    <DictionaryImportDialog
      fileName="terms.csv"
      report={{ accepted, skippedInvalid: 0, skippedDuplicates: 0, errors: [] }}
      {...{ committing, onConfirm, onCancel }}
    />,
  )
  return { onConfirm, onCancel }
}

it('focuses confirm, submits with Enter, and moves back to Cancel with Shift+Tab', async () => {
  const { onConfirm, onCancel } = preview(2)
  const user = userEvent.setup()
  expect(screen.getByRole('button', { name: 'dictionary.confirmImport' })).toHaveFocus()
  await user.keyboard('{Enter}')
  expect(onConfirm).toHaveBeenCalledOnce()
  await user.tab({ shift: true })
  expect(screen.getByRole('button', { name: 'common.cancel' })).toHaveFocus()
  await user.keyboard('{Enter}')
  expect(onCancel).toHaveBeenCalledOnce()
})

it('allows escaping an empty import but prevents submitting it', async () => {
  const { onCancel, onConfirm } = preview(0)
  const button = screen.getByRole('button', { name: 'dictionary.confirmImport' })
  expect(button).toBeDisabled()
  await userEvent.click(button)
  await userEvent.keyboard('{Escape}')
  expect(onCancel).toHaveBeenCalledOnce()
  expect(onConfirm).not.toHaveBeenCalled()
})

it('blocks dismissal and repeat confirmation during a commit', async () => {
  const { onConfirm, onCancel } = preview(1, true)
  for (const button of screen.getAllByRole('button')) {
    expect(button).toBeDisabled()
    await userEvent.click(button)
  }
  await userEvent.keyboard('{Escape}')
  expect(onConfirm).not.toHaveBeenCalled()
  expect(onCancel).not.toHaveBeenCalled()
})

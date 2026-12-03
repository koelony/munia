import { cleanup, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { deferred } from '../../test-utils/deferred'
import { SelectionTranslation } from '../SelectionTranslation'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }))
afterEach(() => {
  cleanup()
  vi.resetAllMocks()
})

function preview(applied = false) {
  const onError = vi.fn()
  const onToggleExpanded = vi.fn()
  render(
    <SelectionTranslation
      expanded={false}
      onMeasure={vi.fn()}
      {...{ onError, onToggleExpanded }}
      offer={{
        text: 'Replacement',
        sourceText: '  Selected\nphrase ',
        targetLang: null,
        selectionSession: 34,
        selectionApplied: applied,
      }}
    />,
  )
  return { onError }
}

it.each([true, false])(
  'locks both preview actions until resolve(apply=%s) completes',
  async (apply) => {
    const user = userEvent.setup()
    const reply = deferred<void>()
    vi.mocked(invoke).mockReturnValue(reply.promise)
    const { onError } = preview()
    expect(screen.getByTitle('Selected phrase')).toBeVisible()
    const button = (name: string) => screen.getByRole('button', { name })
    await user.click(button(apply ? 'translate.apply' : 'common.cancel'))
    expect(invoke).toHaveBeenCalledWith('resolve_translation_preview', { id: 34, apply })
    expect(button('translate.apply')).toBeDisabled()
    await user.click(button('common.cancel'))
    expect(invoke).toHaveBeenCalledTimes(1)
    reply.reject(new Error('selection changed'))
    await vi.waitFor(() => expect(onError).toHaveBeenCalledWith('translate.selectionChanged'))
    expect(button('translate.apply')).toBeEnabled()
  },
)

it('only allows closing an already applied preview', async () => {
  vi.mocked(invoke).mockResolvedValue(undefined)
  preview(true)
  expect(screen.getByRole('status')).toHaveTextContent('capsule.replaced')
  expect(screen.queryByRole('button', { name: 'translate.apply' })).toBeNull()
  await userEvent.click(screen.getByRole('button', { name: 'common.close' }))
  expect(invoke).toHaveBeenCalledWith('resolve_translation_preview', { id: 34, apply: false })
})

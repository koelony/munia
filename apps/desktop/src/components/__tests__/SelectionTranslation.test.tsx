import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import type { ApplyProblem } from '../../stores/appStore'
import { deferred } from '../../test-utils/deferred'
import { SelectionTranslation } from '../SelectionTranslation'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }))
afterEach(() => {
  cleanup()
  vi.resetAllMocks()
})

function preview(applied = false, applyProblem?: ApplyProblem) {
  const onToggleExpanded = vi.fn()
  render(
    <SelectionTranslation
      expanded={false}
      onMeasure={vi.fn()}
      onToggleExpanded={onToggleExpanded}
      offer={{
        text: 'Replacement',
        sourceText: '  Selected\nphrase ',
        targetLang: null,
        selectionSession: 34,
        selectionApplied: applied,
        applyProblem,
      }}
    />,
  )
}

const button = (name: string) => screen.getByRole('button', { name })
const calls = (command: string) =>
  vi.mocked(invoke).mock.calls.filter(([name]) => name === command).length

/** Answers Apply with `problem` (null: applied) and Copy with `copyError`. */
function answer(problem: ApplyProblem | null, copyError?: string) {
  vi.mocked(invoke).mockImplementation((command) => {
    const error = command === 'copy_offer_to_clipboard' ? copyError : problem
    return error ? Promise.reject(error) : Promise.resolve()
  })
}

it.each([true, false])(
  'locks both preview actions until resolve(apply=%s) completes',
  async (apply) => {
    const user = userEvent.setup()
    const reply = deferred<void>()
    vi.mocked(invoke).mockReturnValue(reply.promise)
    preview()
    expect(screen.getByTitle('Selected phrase')).toBeVisible()
    await user.click(button(apply ? 'translate.apply' : 'common.cancel'))
    expect(invoke).toHaveBeenCalledWith('resolve_translation_preview', { id: 34, apply })
    expect(button('translate.apply')).toHaveAttribute('aria-disabled', 'true')
    await user.click(button('translate.apply'))
    await user.click(button('common.cancel'))
    expect(invoke).toHaveBeenCalledTimes(1)
    reply.resolve()
    expect(await screen.findByRole('button', { name: 'translate.apply' })).toHaveAttribute(
      'aria-disabled',
      'false',
    )
  },
)

it.each<[ApplyProblem, boolean]>([
  ['selectionChanged', true],
  ['otherWindow', true],
  ['failed', true],
  ['targetClosed', false],
  ['notEditable', false],
  ['noPermission', false],
  ['copyOnly', false],
])('turns Apply into Copy after %s (can retry: %s)', async (problem, canRetry) => {
  answer(problem)
  preview()
  fireEvent.click(button('translate.apply'))
  expect(await screen.findByRole('alert')).toHaveTextContent(`translate.applyProblem.${problem}`)
  expect(screen.queryByRole('button', { name: 'translate.apply' })).toBeNull()
  expect(button('capsule.copyResult')).toHaveAccessibleDescription(
    `translate.applyProblem.${problem}`,
  )
  expect(screen.queryByRole('button', { name: 'askPanel.tryReplacingAgain' }) !== null).toBe(
    canRetry,
  )
  // Nothing is copied before the user asks.
  expect(calls('copy_offer_to_clipboard')).toBe(0)

  fireEvent.click(button('capsule.copyResult'))
  expect(await screen.findByRole('button', { name: 'capsule.copied' })).toBeVisible()
  expect(screen.getByRole('status')).toHaveTextContent('capsule.copied')
  expect(calls('copy_offer_to_clipboard')).toBe(1)
  // The text stays until the user closes the card.
  expect(screen.getByText('Replacement')).toBeVisible()
  expect(calls('resolve_translation_preview')).toBe(1)
})

it('offers Copy at once when Apply can never work', async () => {
  answer(null)
  preview(false, 'copyOnly')
  expect(screen.getByRole('alert')).toHaveTextContent('translate.applyProblem.copyOnly')
  expect(screen.queryByRole('button', { name: 'translate.apply' })).toBeNull()
  fireEvent.click(button('capsule.copyResult'))
  expect(await screen.findByRole('button', { name: 'capsule.copied' })).toBeVisible()
  expect(calls('resolve_translation_preview')).toBe(0)
})

it('applies on a retry after the text is selected again', async () => {
  answer('selectionChanged')
  preview()
  fireEvent.click(button('translate.apply'))
  await screen.findByRole('alert')
  const reply = deferred<void>()
  vi.mocked(invoke).mockReturnValue(reply.promise)
  fireEvent.click(button('askPanel.tryReplacingAgain'))
  expect(invoke).toHaveBeenLastCalledWith('resolve_translation_preview', { id: 34, apply: true })
  // The old reason is gone while Munia tries, and Copy waits for the answer.
  expect(screen.queryByRole('alert')).toBeNull()
  fireEvent.click(button('capsule.copyResult'))
  expect(calls('copy_offer_to_clipboard')).toBe(0)
  reply.resolve()
  expect(await screen.findByRole('button', { name: 'translate.apply' })).toBeVisible()
  expect(screen.queryByRole('alert')).toBeNull()
})

it('says when copying failed and copies on the next press', async () => {
  answer('targetClosed', 'clipboard is busy')
  preview()
  fireEvent.click(button('translate.apply'))
  await screen.findByRole('alert')
  fireEvent.click(button('capsule.copyResult'))
  expect(await screen.findByText('translate.copyFailed')).toHaveAttribute('role', 'alert')
  expect(screen.getByRole('status')).toBeEmptyDOMElement()
  answer('targetClosed')
  fireEvent.click(button('capsule.copyResult'))
  expect(await screen.findByRole('button', { name: 'capsule.copied' })).toBeVisible()
  expect(screen.queryByRole('alert')).toBeNull()
})

it('keeps keyboard focus on the button, whose keys do what it shows', async () => {
  const user = userEvent.setup()
  answer('selectionChanged')
  preview()
  button('translate.apply').focus()
  await user.keyboard('{Enter}')
  await screen.findByRole('alert')
  const copy = button('capsule.copyResult')
  expect(copy).toHaveFocus()
  // While Enter is still held from Apply, its repeats do not press Copy.
  expect(fireEvent.keyDown(copy, { key: 'Enter', repeat: true })).toBe(false)
  await user.keyboard('{Enter}')
  expect(await screen.findByRole('button', { name: 'capsule.copied' })).toHaveFocus()
  expect(calls('copy_offer_to_clipboard')).toBe(1)
  await user.keyboard(' ')
  expect(calls('copy_offer_to_clipboard')).toBe(2)
  expect(calls('resolve_translation_preview')).toBe(1)
})

it('does not copy on the second click of a double click on Apply', async () => {
  answer('selectionChanged')
  preview()
  fireEvent.click(button('translate.apply'), { detail: 1 })
  await screen.findByRole('alert')
  fireEvent.click(button('capsule.copyResult'), { detail: 2 })
  expect(calls('copy_offer_to_clipboard')).toBe(0)
  fireEvent.click(button('capsule.copyResult'), { detail: 1 })
  expect(await screen.findByRole('button', { name: 'capsule.copied' })).toBeVisible()
})

it('changes nothing when the review expired, because the card is closing', async () => {
  answer('expired')
  preview()
  fireEvent.click(button('translate.apply'))
  await vi.waitFor(() =>
    expect(button('translate.apply')).toHaveAttribute('aria-disabled', 'false'),
  )
  expect(screen.queryByRole('alert')).toBeNull()
})

it('only allows closing an already applied preview', async () => {
  vi.mocked(invoke).mockResolvedValue(undefined)
  preview(true)
  expect(screen.getByRole('status')).toHaveTextContent('capsule.replaced')
  expect(screen.queryByRole('button', { name: 'translate.apply' })).toBeNull()
  await userEvent.click(screen.getByRole('button', { name: 'common.close' }))
  expect(invoke).toHaveBeenCalledWith('resolve_translation_preview', { id: 34, apply: false })
})

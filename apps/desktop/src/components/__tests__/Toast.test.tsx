import { act, cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { ToastContainer } from '../Toast'
import { toast, registerToastHandler } from '../toast-service'

vi.mock('framer-motion', () => ({
  AnimatePresence: ({ children }: React.PropsWithChildren) => children,
  motion: {
    div: ({ children, role }: React.HTMLAttributes<HTMLDivElement>) => (
      <div role={role}>{children}</div>
    ),
  },
}))
afterEach(() => {
  cleanup()
  vi.useRealTimers()
})

it('announces concurrent messages and expires each three seconds after arrival', () => {
  vi.useFakeTimers()
  render(<ToastContainer />)
  act(() => toast.success('Saved'))
  act(() => vi.advanceTimersByTime(1000))
  act(() => toast.error('Import failed'))
  expect(screen.getAllByRole('alert').map((el) => el.textContent)).toEqual([
    'Saved',
    'Import failed',
  ])
  act(() => vi.advanceTimersByTime(2000))
  expect(screen.getByRole('alert')).toHaveTextContent('Import failed')
  act(() => vi.advanceTimersByTime(1000))
  expect(screen.queryByRole('alert')).toBeNull()
})

it('keeps the new handler when the previous subscriber unmounts', () => {
  const old = vi.fn(),
    current = vi.fn()
  const unsubscribeOld = registerToastHandler(old)
  const unsubscribe = registerToastHandler(current)
  try {
    unsubscribeOld()
    toast('Ready')
    expect(current).toHaveBeenCalledWith('Ready', 'info')
    expect(old).not.toHaveBeenCalled()
  } finally {
    unsubscribe()
  }
  toast('Closed')
  expect(current).toHaveBeenCalledTimes(1)
})

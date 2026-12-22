import React from 'react'
import { act, cleanup, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useAppStore } from '../../../stores/appStore'
import { Capsule } from '../index'

vi.mock('framer-motion', () => ({
  AnimatePresence: ({ children }: { children: React.ReactNode }) => <>{children}</>,
  motion: new Proxy(
    {},
    {
      get:
        (_target, tag: string) =>
        ({ children, ...props }: React.HTMLAttributes<HTMLElement>) =>
          React.createElement(tag, props, children),
    },
  ),
  useReducedMotion: () => false,
}))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }))
vi.mock('../../../hooks/useCapsuleResize', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../hooks/useCapsuleResize')>()),
  useCapsuleResize: () => ({ width: 160, height: 32 }),
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn().mockResolvedValue(undefined) }))

const frames = new Map<number, FrameRequestCallback>()
let nextFrame = 0

/** Draws one frame and returns how many loops asked for another. */
function drawFrame() {
  const due = [...frames.values()]
  frames.clear()
  act(() => due.forEach((callback) => callback(nextFrame * 16)))
  return frames.size
}

const setStore = (state: Partial<ReturnType<typeof useAppStore.getState>>) =>
  act(() => useAppStore.setState(state))

beforeEach(() => {
  frames.clear()
  useAppStore.setState(useAppStore.getInitialState(), true)
  vi.stubGlobal('requestAnimationFrame', (callback: FrameRequestCallback) => {
    frames.set(++nextFrame, callback)
    return nextFrame
  })
  vi.stubGlobal('cancelAnimationFrame', (id: number) => frames.delete(id))
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

// WebView2 keeps drawing a hidden window's page, so a loop left in the hidden pill runs all day.
describe('hidden pill', () => {
  it.each(['recording', 'ask_recording'] as const)(
    'stops drawing after a cancelled %s and starts again with the next one',
    (pipelineState) => {
      render(<Capsule />)
      setStore({ pipelineState })
      expect(drawFrame()).toBeGreaterThan(0)

      setStore({ pipelineState: 'idle' })
      expect(screen.getByTestId('capsule-shell')).toHaveClass('pill-gone')
      // It slides away as it was, without moving.
      expect(screen.getByTestId('waveform')).toBeInTheDocument()
      expect(drawFrame()).toBe(0)

      setStore({ pipelineState })
      expect(drawFrame()).toBeGreaterThan(0)
    },
  )

  it('stops drawing the countdown of a closed Copy pill', () => {
    render(<Capsule />)
    setStore({ copyOffer: { text: 'Synthetic result', targetLang: null } })
    expect(drawFrame()).toBeGreaterThan(0)

    setStore({ copyOffer: null })
    expect(screen.getByTestId('capsule-copy')).toBeInTheDocument()
    expect(drawFrame()).toBe(0)
  })
})

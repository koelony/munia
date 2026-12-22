import { act, cleanup, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useWindowShown } from '../useWindowShown'

const bridge = vi.hoisted(() => ({
  emit: null as ((shown: boolean) => void) | null,
  answer: null as ((shown: boolean) => void) | null,
  unlisten: vi.fn(),
  windows: true,
}))

vi.mock('@tauri-apps/api/event', () => ({
  listen: vi.fn(async (_event: string, handler: (event: { payload: boolean }) => void) => {
    bridge.emit = (payload) => handler({ payload })
    return bridge.unlisten
  }),
}))
vi.mock('@tauri-apps/api/core', () => ({
  invoke: vi.fn(() => new Promise<boolean>((resolve) => (bridge.answer = resolve))),
}))
vi.mock('../../stores/appStore', () => ({ isWindowsPlatform: () => bridge.windows }))

const hidden = () => document.documentElement.hasAttribute('data-window-hidden')
const settle = () => act(async () => {})

beforeEach(() => {
  bridge.emit = null
  bridge.answer = null
  bridge.windows = true
  bridge.unlisten.mockClear()
})
afterEach(cleanup)

describe('useWindowShown', () => {
  it('marks a window that started in the tray, and clears the mark when it opens', async () => {
    renderHook(() => useWindowShown())
    await settle()
    bridge.answer!(false)
    await settle()
    expect(hidden()).toBe(true)

    bridge.emit!(true)
    expect(hidden()).toBe(false)
    bridge.emit!(false)
    expect(hidden()).toBe(true)
  })

  it('never lets the late first answer freeze a window that was just opened', async () => {
    renderHook(() => useWindowShown())
    await settle()
    bridge.emit!(true)
    bridge.answer!(false)
    await settle()
    expect(hidden()).toBe(false)
  })

  it('stops listening and clears the mark on unmount', async () => {
    const { unmount } = renderHook(() => useWindowShown())
    await settle()
    bridge.emit!(false)
    unmount()
    expect(hidden()).toBe(false)
    expect(bridge.unlisten).toHaveBeenCalledOnce()
  })

  it('leaves other platforms to their own webview', async () => {
    bridge.windows = false
    renderHook(() => useWindowShown())
    await settle()
    expect(bridge.emit).toBeNull()
    expect(bridge.answer).toBeNull()
  })
})

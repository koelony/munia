import { act, cleanup, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { useAppStore } from '../../../stores/appStore'
import { HoldPage } from '../HoldPage'

const { events } = vi.hoisted(() => ({
  events: new Map<string, (data: { payload: string }) => void>(),
}))
vi.mock('@tauri-apps/api/event', () => ({
  listen: async (name: string, callback: (data: { payload: string }) => void) => {
    events.set(name, callback)
    return () => events.delete(name)
  },
}))
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }))
vi.mock('../useLiveShortcuts', () => ({
  useLiveShortcuts: () => ({ error: null, retry: vi.fn() }),
}))

afterEach(() => {
  cleanup()
  useAppStore.setState(useAppStore.getInitialState())
})

it('guides practice even when transcription only arrives on release', () => {
  const { config, setPipelineState } = useAppStore.getState()
  useAppStore.setState({
    config: {
      ...config,
      hotkeys: {
        ...config.hotkeys,
        holdShortcuts: [
          { binding: config.hotkeys.dictation, polish: false },
          { binding: null, polish: true },
        ],
      },
    },
  })
  render(<HoldPage />)
  expect(screen.getByRole('status')).toHaveTextContent('hold.placeholder')
  act(() => setPipelineState('recording'))
  expect(screen.getByText('hold.release')).toBeVisible()
  act(() => setPipelineState('transcribing'))
  expect(screen.getByText('hold.finishing')).toBeVisible()
  act(() => {
    events.get('hold:result')?.({ payload: 'Test phrase.' })
    setPipelineState('idle')
  })
  expect(screen.getByRole('status')).toHaveTextContent('Test phrase.')
  expect(screen.getByText('hold.again')).toBeVisible()
  act(() => setPipelineState('recording'))
  expect(screen.queryByText('Test phrase.')).toBeNull()
  act(() => setPipelineState('idle'))
  expect(screen.getByRole('status')).toHaveTextContent('hold.placeholder')
  expect(screen.queryByText('hold.again')).toBeNull()
})

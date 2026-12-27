import React from 'react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { CapsuleError } from '../CapsuleError'
import * as tauri from '../../../lib/tauri'
import { useAppStore } from '../../../stores/appStore'
import {
  getSizeForState,
  SETUP_ERROR_SIZE,
  ERROR_PILL_SIZE,
  QUOTA_ERROR_SIZE,
} from '../../../hooks/useCapsuleResize'

vi.mock('../../../lib/tauri')
vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn().mockResolvedValue(undefined) }))

vi.mock('framer-motion', () => ({
  motion: {
    div: ({ children, className }: { children?: React.ReactNode; className?: string }) => (
      <div className={className}>{children}</div>
    ),
  },
}))

vi.mock('react-i18next', async () => {
  const { translate } = await import('../../../test-utils/i18nMock')
  return { useTranslation: () => ({ t: translate }) }
})

beforeEach(() => {
  useAppStore.setState(useAppStore.getInitialState())
  vi.clearAllMocks()
  vi.mocked(tauri.openSettingsPane).mockResolvedValue(undefined)
})

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllEnvs()
})

describe('capsule setup messages', () => {
  it('shows "Set up" for a missing service and opens the right Settings pane', () => {
    useAppStore.getState().setPipelineError('Set up speech recognition first', 'stt')
    render(<CapsuleError />)

    expect(screen.getByText('Set up speech recognition first')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Set up' }))

    expect(tauri.openSettingsPane).toHaveBeenCalledWith('stt')
    expect(useAppStore.getState().pipelineError).toBeNull()
    expect(useAppStore.getState().pipelineErrorAction).toBeNull()
  })

  it('opens the current account site from the quota message', () => {
    vi.stubEnv('VITE_KOEL_APP_URL', 'https://app-staging.koelony.com')
    useAppStore
      .getState()
      .setPipelineError('Weekly Cloud words used up. Resets Mon 08:00.', 'upgrade-cloud')
    render(<CapsuleError />)
    expect(screen.getByText(/Resets Mon 08:00/)).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Upgrade' }))
    expect(openUrl).toHaveBeenCalledWith('https://app-staging.koelony.com/account')
  })

  it('has no button for ordinary errors', () => {
    useAppStore.getState().setPipelineError('STT failed')
    render(<CapsuleError />)
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('keeps a setup message longer than an ordinary error', () => {
    vi.useFakeTimers()
    useAppStore.getState().setPipelineError('Set up the AI polish service first', 'llm')
    render(<CapsuleError />)

    act(() => vi.advanceTimersByTime(3000))
    expect(useAppStore.getState().pipelineError).not.toBeNull()
    act(() => vi.advanceTimersByTime(3500))
    expect(useAppStore.getState().pipelineError).toBeNull()
  })

  it('keeps the advice to restart Munia as long, without a button', () => {
    vi.useFakeTimers()
    const message = "The microphone isn't responding. Restart Munia."
    useAppStore.getState().setPipelineError(message, 'restart')
    render(<CapsuleError />)

    expect(screen.getByText(message)).toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
    act(() => vi.advanceTimersByTime(5900))
    expect(useAppStore.getState().pipelineError).not.toBeNull()
    act(() => vi.advanceTimersByTime(200))
    expect(useAppStore.getState().pipelineError).toBeNull()
  })

  // A run that heard no speech no longer comes here: it ends with the calm fade (plan
  // `quiet-no-speech`, CapsuleQuietFade.test.tsx).
  it('hides an ordinary error after 2.5 s', () => {
    vi.useFakeTimers()
    useAppStore.getState().setPipelineError('STT failed')
    render(<CapsuleError />)

    expect(screen.getByText('STT failed')).toBeInTheDocument()
    act(() => vi.advanceTimersByTime(2400))
    expect(useAppStore.getState().pipelineError).not.toBeNull()
    act(() => vi.advanceTimersByTime(200))
    expect(useAppStore.getState().pipelineError).toBeNull()
  })

  it('makes the pill wide enough for the message and the button', () => {
    expect(getSizeForState('idle', false, true, false, null, 'restart')).toEqual(SETUP_ERROR_SIZE)
    expect(getSizeForState('idle', false, true, false, null, 'stt')).toEqual(SETUP_ERROR_SIZE)
    expect(getSizeForState('idle', false, true, false, null, null)).toEqual(ERROR_PILL_SIZE)
    expect(getSizeForState('idle', false, true, false, null, 'upgrade-cloud')).toEqual(
      QUOTA_ERROR_SIZE,
    )
  })
})

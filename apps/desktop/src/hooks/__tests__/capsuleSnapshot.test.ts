import { afterEach, expect, it, vi } from 'vitest'
import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { syncCapsuleSnapshot, type CapsuleSnapshot } from '../capsuleSnapshot'
import { showCapsuleWindow } from '../useCapsuleResize'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn() }))

afterEach(() => {
  vi.useRealTimers()
  vi.clearAllMocks()
})

const recording: CapsuleSnapshot = {
  revision: 2,
  state: 'recording',
  voiceMode: 'dictate',
  error: null,
  errorRevision: 1,
  review: null,
  reviewRevision: 0,
}

it('recovers after registration, ignores an older read and repairs a missed dismissal', async () => {
  vi.useFakeTimers()
  const off = vi.fn()
  vi.mocked(listen).mockResolvedValue(off)
  let initial!: (value: CapsuleSnapshot) => void
  vi.mocked(invoke).mockReturnValueOnce(
    new Promise<CapsuleSnapshot>((resolve) => {
      initial = resolve
    }),
  )
  const apply = vi.fn()
  const stop = syncCapsuleSnapshot(apply)
  await vi.advanceTimersByTimeAsync(0)
  expect(invoke).toHaveBeenCalledWith(
    'get_capsule_snapshot',
    expect.objectContaining({ known: null }),
  )
  const push = vi.mocked(listen).mock.calls[0][1]
  const reviewing: CapsuleSnapshot = {
    ...recording,
    revision: 3,
    state: 'idle',
    reviewRevision: 3,
    review: { selectionSession: 1, text: 'B', sourceText: 'A', targetLang: null },
  }
  push({ event: 'capsule:snapshot', id: 1, payload: reviewing })
  initial(recording)
  await vi.advanceTimersByTimeAsync(0)
  expect(apply).toHaveBeenCalledTimes(1)
  expect(apply).toHaveBeenLastCalledWith(reviewing, undefined)
  const dismissed = { ...reviewing, revision: 4, reviewRevision: 4, review: null }
  vi.mocked(invoke).mockResolvedValueOnce(dismissed)
  await vi.advanceTimersByTimeAsync(3000)
  expect(invoke).toHaveBeenLastCalledWith(
    'get_capsule_snapshot',
    expect.objectContaining({ known: 3 }),
  )
  expect(apply).toHaveBeenLastCalledWith(dismissed, reviewing)
  stop()
  expect(off).toHaveBeenCalledOnce()
})

it('restores an active recording when the capsule page starts', async () => {
  vi.useFakeTimers()
  vi.mocked(listen).mockResolvedValue(vi.fn())
  vi.mocked(invoke).mockResolvedValueOnce(recording)
  const apply = vi.fn()
  const stop = syncCapsuleSnapshot(apply)
  await vi.advanceTimersByTimeAsync(0)
  expect(apply).toHaveBeenCalledWith(recording, undefined)
  stop()
})

it('only reports a successful show for a visible native window', async () => {
  const win = {
    show: vi.fn().mockRejectedValueOnce(new Error()).mockResolvedValue(undefined),
    isVisible: vi.fn().mockResolvedValueOnce(false).mockResolvedValue(true),
  }
  await expect(showCapsuleWindow(win, false)).rejects.toThrow()
  await expect(showCapsuleWindow(win, false)).rejects.toThrow('Capsule still hidden')
  await expect(showCapsuleWindow(win, false)).resolves.toBeUndefined()
})

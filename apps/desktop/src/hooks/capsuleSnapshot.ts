import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import type { CopyOffer, PipelineState, VoiceMode } from '../stores/appStore'
import type { PipelineErrorPayload } from '../lib/capsuleError'

export interface CapsuleSnapshot {
  revision: number
  state: PipelineState
  voiceMode: VoiceMode | null
  reviewRevision: number
  review: CopyOffer | null
  errorRevision: number
  error: PipelineErrorPayload | null
}

let reportedPage = false

/** Register before reading. A delayed read must never undo a newer push. The
 * conditional read also repairs a lost final event while the page remains open. */
export function syncCapsuleSnapshot(
  apply: (next: CapsuleSnapshot, previous?: CapsuleSnapshot) => void,
) {
  let previous: CapsuleSnapshot | undefined
  let closed = false
  let reading = false
  let unlisten: (() => void) | undefined

  function receive(next: CapsuleSnapshot | null) {
    if (!next || closed || (previous && next.revision <= previous.revision)) return
    const before = previous
    apply(next, before)
    previous = next
  }

  async function read() {
    if (closed || reading) return
    reading = true
    try {
      receive(
        await invoke<CapsuleSnapshot | null>('get_capsule_snapshot', {
          known: previous?.revision ?? null,
          page: reportedPage
            ? null
            : (
                performance.getEntriesByType?.('navigation')[0] as
                  | PerformanceNavigationTiming
                  | undefined
              )?.type === 'reload',
        }),
      )
      reportedPage = true
    } catch {
      // The next read retries an unavailable bridge.
    } finally {
      reading = false
    }
  }

  void listen<CapsuleSnapshot>('capsule:snapshot', ({ payload }) => receive(payload), {
    target: 'capsule',
  })
    .then((off) => {
      if (closed) off()
      else unlisten = off
    })
    .catch(() => {})
    .then(read)
  const timer = setInterval(() => void read(), 3000)
  return () => {
    closed = true
    clearInterval(timer)
    unlisten?.()
  }
}

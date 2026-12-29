import { useEffect, useState } from 'react'
import { listen } from '@tauri-apps/api/event'

export interface HoldPreview {
  settled: string
  draft: string
}

// Only the capsule and the practice page keep a transient copy.
export function useHoldPreview() {
  const [preview, setPreview] = useState<HoldPreview | null>(null)
  useEffect(() => {
    if (!('__TAURI_INTERNALS__' in window)) return
    const subscription = listen<HoldPreview | null>('hold:preview', ({ payload }) =>
      setPreview(payload),
    )
    return () => {
      void subscription.then((unlisten) => unlisten())
    }
  }, [])
  return preview
}

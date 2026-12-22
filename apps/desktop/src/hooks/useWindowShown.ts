import { useEffect } from 'react'
import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { isWindowsPlatform } from '../stores/appStore'

/**
 * Marks the main page with `data-window-hidden` while its window is minimized or in the tray, so
 * CSS can pause the endless animations. Windows only: WebView2 keeps rendering a hidden window's
 * page, while WebKit pauses it (`window_shown.rs`).
 */
export function useWindowShown() {
  useEffect(() => {
    if (!isWindowsPlatform()) return
    let closed = false
    let heard = false
    let unlisten: (() => void) | undefined
    const apply = (shown: boolean) =>
      document.documentElement.toggleAttribute('data-window-hidden', !shown)

    const start = async () => {
      const off = await listen<boolean>('window:shown', ({ payload }) => {
        heard = true
        if (!closed) apply(payload)
      })
      if (closed) return off()
      unlisten = off
      const shown = await invoke<boolean>('main_window_shown')
      // An event is newer than this answer.
      if (!closed && !heard) apply(shown)
    }
    // Without an answer the page keeps animating, as in a visible window.
    start().catch(() => {})

    return () => {
      closed = true
      unlisten?.()
      apply(true)
    }
  }, [])
}

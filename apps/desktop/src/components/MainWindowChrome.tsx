import { useEffect, useState } from 'react'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { Copy, Minus, Square, X } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import { isWindowsPlatform } from '../stores/appStore'
import './mainWindowChrome.css'

function reportError(error: unknown) {
  console.error('Window control failed:', error)
}

export function MainWindowChrome({ onClose }: { onClose?: () => void }) {
  return (
    <>
      <div className="drag-strip" data-tauri-drag-region aria-hidden="true" />
      {isWindowsPlatform() && <WindowsWindowControls onClose={onClose} />}
    </>
  )
}

function WindowsWindowControls({ onClose }: { onClose?: () => void }) {
  const { t } = useTranslation()
  const [maximized, setMaximized] = useState(false)

  useEffect(() => {
    const window = getCurrentWindow()
    let active = true
    const syncMaximized = () => {
      void window
        .isMaximized()
        .then((value) => {
          if (active) setMaximized(value)
        })
        .catch(reportError)
    }

    const resize = window.onResized(syncMaximized)
    syncMaximized()
    return () => {
      active = false
      void resize.then((unlisten) => unlisten()).catch(reportError)
    }
  }, [])

  const minimize = t('windowControls.minimize')
  const resize = t(maximized ? 'windowControls.restore' : 'windowControls.maximize')
  const close = t('common.close')

  return (
    <div className="windows-window-controls">
      <button
        type="button"
        aria-label={minimize}
        title={minimize}
        onClick={() => void getCurrentWindow().minimize().catch(reportError)}
      >
        <Minus size={14} aria-hidden="true" />
      </button>
      <button
        type="button"
        aria-label={resize}
        title={resize}
        onClick={() => void getCurrentWindow().toggleMaximize().catch(reportError)}
      >
        {maximized ? (
          <Copy size={12} aria-hidden="true" />
        ) : (
          <Square size={12} aria-hidden="true" />
        )}
      </button>
      <button
        type="button"
        className="windows-window-close"
        aria-label={close}
        title={close}
        onClick={() => {
          if (onClose) onClose()
          else void getCurrentWindow().close().catch(reportError)
        }}
      >
        <X size={15} aria-hidden="true" />
      </button>
    </div>
  )
}

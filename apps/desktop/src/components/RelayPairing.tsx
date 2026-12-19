import { useEffect, useRef, useState } from 'react'
import { Radio } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import {
  decideRelayPairing,
  getRelayPairingPrompt,
  onRelayPairingChanged,
  type RelayPairingPrompt,
} from '../lib/relay'

export function RelayPairing() {
  const [prompt, setPrompt] = useState<RelayPairingPrompt | null>(null)

  useEffect(() => {
    let active = true
    let revision = 0
    function update() {
      const current = ++revision
      void getRelayPairingPrompt().then(
        (next) => {
          if (active && revision === current) setPrompt(next)
        },
        () => {},
      )
    }
    const listener = onRelayPairingChanged(update)
    void listener.then(
      () => {
        if (active) update()
      },
      () => {},
    )
    return () => {
      active = false
      void listener.then(
        (unlisten) => unlisten(),
        () => {},
      )
    }
  }, [])

  return prompt ? <PairingDialog key={prompt.id} prompt={prompt} /> : null
}

function PairingDialog({ prompt }: { prompt: RelayPairingPrompt }) {
  const { t } = useTranslation()
  const dialog = useRef<HTMLDialogElement>(null)
  const deny = useRef<HTMLButtonElement>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(false)

  useEffect(() => {
    const element = dialog.current
    element?.showModal()
    deny.current?.focus()
    return () => element?.close()
  }, [])

  async function answer(allow: boolean) {
    if (busy) return
    setBusy(true)
    setError(false)
    try {
      await decideRelayPairing(prompt.id, allow)
    } catch {
      setError(true)
    } finally {
      setBusy(false)
    }
  }

  return (
    <dialog
      ref={dialog}
      aria-labelledby="pairing-title"
      aria-describedby="pairing-help"
      className="m-auto w-[min(420px,calc(100%-48px))] rounded-2xl border border-hairline bg-bg-secondary p-5 text-text-primary shadow-2xl backdrop:bg-black/50"
      onCancel={(event) => {
        event.preventDefault()
        void answer(false)
      }}
    >
      <Radio size={22} className="mb-3 text-accent" aria-hidden="true" />
      <h2 id="pairing-title" className="break-words text-[17px] font-semibold">
        {t('relay.promptTitle', { device: `\u2068${prompt.deviceName}\u2069` })}
      </h2>
      <p id="pairing-help" className="mt-2 text-[13px] text-text-secondary">
        {t('relay.promptHelp')}
      </p>
      <div className="my-4 rounded-lg border border-hairline px-3 py-2.5">
        <div className="font-mono text-[25px] font-semibold tracking-[0.18em] tabular-nums">
          {prompt.code}
        </div>
        <div className="mt-1 text-[11px] text-text-secondary">
          {t('relay.fingerprint')} <span className="font-mono">{prompt.fingerprint}</span>
        </div>
      </div>
      {error && (
        <p role="alert" className="mb-3 text-[12px] text-error">
          {t('relay.changeError')}
        </p>
      )}
      <div className="flex justify-end gap-2">
        <button
          ref={deny}
          type="button"
          className="btn-secondary"
          disabled={busy}
          onClick={() => void answer(false)}
        >
          {t('relay.deny')}
        </button>
        <button
          type="button"
          className="btn-accent"
          disabled={busy}
          onClick={() => void answer(true)}
        >
          {t('relay.allow')}
        </button>
      </div>
    </dialog>
  )
}

import { useEffect, useRef, useState, type FormEvent } from 'react'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import { Check, Copy } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import {
  approveRelayClient,
  encodeRelayQr,
  getRelayStatus,
  setRelayEnabled,
  type RelayStatus,
} from '../lib/relay'
import { PageFrame } from './PageFrame'
import { Toggle } from './Settings/shared/Toggle'

const fieldClass =
  'min-w-0 rounded-md border border-hairline bg-bg-secondary px-2.5 py-1.5 font-mono text-[12px] text-text-primary focus-visible:outline-2 focus-visible:outline-accent disabled:opacity-60'

function ConnectionCard({ payload, bind }: { payload: string; bind: string | null }) {
  const { t } = useTranslation()
  const [qr, setQr] = useState<string>()
  const [copyState, setCopyState] = useState<'idle' | 'copied' | 'error'>('idle')
  const [qrFailed, setQrFailed] = useState(false)

  useEffect(() => {
    let active = true
    encodeRelayQr(payload).then(
      (image) => {
        if (active) setQr(image)
      },
      () => {
        if (active) setQrFailed(true)
      },
    )
    return () => {
      active = false
    }
  }, [payload])

  async function copy() {
    try {
      await writeText(payload)
      setCopyState('copied')
    } catch {
      setCopyState('error')
    }
  }

  return (
    <section
      aria-labelledby="relay-connect"
      className="rounded-xl border border-hairline bg-bg-secondary/45 p-4"
    >
      <div className="flex flex-wrap items-start gap-x-5 gap-y-4">
        <div className="min-w-[190px] flex-1 space-y-2">
          <h2 id="relay-connect" className="text-[14px] font-semibold">
            {t('relay.connect')}
          </h2>
          {bind && <p className="font-mono text-[12px] text-text-secondary">{bind}</p>}
          <p className="text-[12px] leading-relaxed text-text-secondary">
            {t('relay.connectHelp')}
          </p>
          <button type="button" className="btn-secondary" onClick={() => void copy()}>
            {copyState === 'copied' ? (
              <Check size={13} aria-hidden="true" />
            ) : (
              <Copy size={13} aria-hidden="true" />
            )}
            {t(copyState === 'copied' ? 'relay.copied' : 'relay.copy')}
          </button>
          <div className="sr-only" role="status">
            {copyState === 'copied' ? t('relay.copied') : ''}
          </div>
          {copyState === 'error' && (
            <p role="alert" className="text-[12px] text-error">
              {t('relay.copyError')}
            </p>
          )}
        </div>
        <div className="w-[192px] shrink-0">
          {qr && (
            <img
              width={192}
              height={192}
              src={qr}
              className="rounded-md bg-white [image-rendering:pixelated]"
              alt={t('relay.qrAlt')}
            />
          )}
          {qrFailed && (
            <p role="alert" className="text-[12px] text-error">
              {t('relay.qrError')}
            </p>
          )}
        </div>
      </div>
      <label htmlFor="relay-payload" className="mt-3 block text-[12px] font-medium">
        {t('relay.connectionConfig')}
      </label>
      <textarea
        id="relay-payload"
        rows={3}
        className={`${fieldClass} mt-1 w-full resize-y break-all`}
        spellCheck={false}
        readOnly
        value={payload}
      />
    </section>
  )
}

export function RelayPage() {
  const { t } = useTranslation()
  const [status, setStatus] = useState<RelayStatus>()
  const [error, setError] = useState('')
  const [bindDraft, setBindDraft] = useState<string | null>(null)
  const [endpointId, setEndpointId] = useState('')
  const [pending, setPending] = useState(false)
  const busy = useRef(false)

  useEffect(() => {
    let active = true
    getRelayStatus().then(
      (next) => {
        if (active) setStatus(next)
      },
      () => {
        if (active) setError(t('relay.statusError'))
      },
    )
    return () => {
      active = false
    }
  }, [t])

  const bind = bindDraft ?? status?.bind ?? ''
  const running = status?.running ?? false
  const state = pending
    ? 'working'
    : error || status?.error
      ? 'error'
      : running
        ? 'running'
        : status
          ? 'off'
          : 'working'

  async function apply(change: () => Promise<RelayStatus>, complete?: (next: RelayStatus) => void) {
    if (busy.current) return
    busy.current = true
    setPending(true)
    setError('')
    try {
      const next = await change()
      setStatus(next)
      complete?.(next)
    } catch (problem) {
      setError(typeof problem === 'string' ? problem : t('relay.changeError'))
    } finally {
      busy.current = false
      setPending(false)
    }
  }

  function approve(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    void apply(
      () => approveRelayClient(endpointId),
      () => setEndpointId(''),
    )
  }

  return (
    <PageFrame title={t('nav.relay')} subtitle={t('relay.subtitle')}>
      <div className="max-w-[660px] space-y-5">
        <section
          aria-labelledby="relay-host"
          className="space-y-3 rounded-xl border border-hairline bg-bg-secondary/45 p-4"
        >
          <div className="flex items-center justify-between gap-4">
            <div>
              <h2 id="relay-host" className="text-[14px] font-semibold">
                {t('relay.host')}
              </h2>
              <div
                className="mt-1 flex items-center gap-1.5 text-[12px] text-text-secondary"
                role="status"
              >
                <span
                  className="status-dot"
                  data-state={state === 'running' ? 'ok' : state === 'error' ? 'error' : 'off'}
                  aria-hidden="true"
                />
                {t(`relay.states.${state}`)}
              </div>
            </div>
            <Toggle
              checked={running}
              label={t('relay.host')}
              hideLabel
              disabled={!status || pending || (!running && !bind.trim())}
              onChange={(enabled) =>
                void apply(
                  () => setRelayEnabled(enabled, bind),
                  (next) => {
                    if (next.running) setBindDraft(null)
                  },
                )
              }
            />
          </div>
          {!running && (
            <div>
              <label htmlFor="relay-bind" className="block text-[12px] font-medium">
                {t('relay.lanSocket')}
              </label>
              <input
                id="relay-bind"
                className={`${fieldClass} mt-1 w-full max-w-[245px]`}
                value={bind}
                onChange={(event) => setBindDraft(event.target.value)}
                placeholder="192.168.1.20:42179"
                autoComplete="off"
                spellCheck={false}
                disabled={!status || pending}
              />
            </div>
          )}
          {(error || status?.error) && (
            <p role="alert" className="text-[12px] text-error">
              {error || status?.error}
            </p>
          )}
        </section>

        {status?.connectionConfig && (
          <ConnectionCard
            key={status.connectionConfig}
            payload={status.connectionConfig}
            bind={status.bind}
          />
        )}

        <section aria-labelledby="relay-approved" className="border-t border-hairline pt-4">
          <h2 id="relay-approved" className="text-[14px] font-semibold">
            {t('relay.approvedDevices')}
          </h2>
          <p className="mt-1 text-[12px] leading-relaxed text-text-secondary">
            {t('relay.approveHelp')}
          </p>
          {status?.approvedClients.length ? (
            <ul className="mt-3 divide-y divide-hairline rounded-md border border-hairline">
              {status.approvedClients.map((client) => (
                <li
                  key={client}
                  className="break-all px-2.5 py-1.5 font-mono text-[11px] text-text-secondary"
                >
                  {client}
                </li>
              ))}
            </ul>
          ) : (
            <p className="mt-2 text-[12px] text-text-secondary">{t('relay.noDevices')}</p>
          )}
          <form className="mt-3" onSubmit={approve}>
            <label htmlFor="relay-peer-id" className="block text-[12px] font-medium">
              {t('relay.peerId')}
            </label>
            <div className="mt-1 flex flex-wrap gap-2">
              <input
                id="relay-peer-id"
                className={`${fieldClass} min-w-[180px] flex-1`}
                value={endpointId}
                onChange={(event) => setEndpointId(event.target.value)}
                autoComplete="off"
                spellCheck={false}
                disabled={!status || pending}
              />
              <button
                className="btn-secondary"
                type="submit"
                disabled={!status || pending || !endpointId.trim()}
              >
                {t('relay.approve')}
              </button>
            </div>
          </form>
        </section>
      </div>
    </PageFrame>
  )
}

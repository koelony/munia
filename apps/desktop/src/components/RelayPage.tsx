import { useAppStore } from '../stores/appStore'
import { openSettingsPane } from '../lib/router'
import { AccountHostDevices, AccountRelay } from './AccountPage'
import { LocalRelayPairing, RelayClientCard } from './RelayClientCard'
import { openUrl } from '@tauri-apps/plugin-opener'
import { useEffect, useRef, useState, type FormEvent } from 'react'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import { Check, Copy, Smartphone } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import {
  approveRelayClient,
  encodeRelayQr,
  getRelayStatus,
  onRelayPairingChanged,
  refreshRelayPairing,
  refreshRelayNetwork,
  removeRelayClient,
  type RelayDevice,
  setRelayEnabled,
  stopRelayPairing,
  type RelayStatus,
} from '../lib/relay'
import { PageFrame } from './PageFrame'
import { Toggle } from './Settings/shared/Toggle'

const fieldClass =
  'min-w-0 rounded-md border border-hairline bg-bg-secondary px-2.5 py-1.5 font-mono text-[12px] text-text-primary focus-visible:outline-2 focus-visible:outline-accent disabled:opacity-60'

function ConnectionCard({
  payload,
  bind,
  remaining,
  expired,
  pending,
  renew,
  stop,
}: {
  payload: string | null
  bind: string | null
  remaining: number | null
  expired: boolean
  pending: boolean
  renew: () => void
  stop: () => void
}) {
  const { t } = useTranslation()
  const [qr, setQr] = useState<string>()
  const [copyState, setCopyState] = useState<'idle' | 'copied' | 'error'>('idle')
  const [qrFailed, setQrFailed] = useState(false)
  const [seconds, setSeconds] = useState(() => Math.ceil((remaining ?? 0) / 1000))

  useEffect(() => {
    if (remaining === null) return
    const deadline = performance.now() + remaining
    function tick() {
      setSeconds(Math.max(0, Math.ceil((deadline - performance.now()) / 1000)))
    }
    tick()
    const timer = window.setInterval(tick, 250)
    return () => window.clearInterval(timer)
  }, [remaining])

  useEffect(() => {
    if (!payload) return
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

  if (!payload || seconds === 0) {
    return (
      <section className="cloud-card p-4">
        <h2 className="text-[14px] font-semibold">{t('relay.connect')}</h2>
        {(expired || payload) && <p role="status">{t('relay.codeExpired')}</p>}
        <button type="button" className="btn-secondary mt-2" onClick={renew} disabled={pending}>
          {t('relay.generateCode')}
        </button>
      </section>
    )
  }

  const countdown = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`

  async function copy() {
    if (!payload) return
    try {
      await writeText(payload)
      setCopyState('copied')
    } catch {
      setCopyState('error')
    }
  }

  return (
    <section aria-labelledby="relay-connect" className="cloud-card p-4">
      <div className="flex flex-wrap items-start gap-x-5 gap-y-4">
        <div className="min-w-[190px] flex-1 space-y-2">
          <h2 id="relay-connect" className="text-[14px] font-semibold">
            {t('relay.connect')}
          </h2>
          {bind && <p className="font-mono text-[12px] text-text-secondary">{bind}</p>}
          <p className="text-[12px] leading-relaxed text-text-secondary">
            {t('relay.connectHelp')}
          </p>
          <p className="text-[12px] tabular-nums text-text-secondary">
            {t('relay.codeCountdown', { time: countdown })}
          </p>
          <button
            type="button"
            className="btn-secondary"
            onClick={() => void copy()}
            disabled={pending}
          >
            {copyState === 'copied' ? (
              <Check size={13} aria-hidden="true" />
            ) : (
              <Copy size={13} aria-hidden="true" />
            )}
            {t(copyState === 'copied' ? 'relay.copied' : 'relay.copy')}
          </button>
          <button type="button" className="btn-secondary ml-2" onClick={stop} disabled={pending}>
            {t('relay.stopCode')}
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

const platformNames: ReadonlyMap<string, string> = new Map([
  ['android', 'Android'],
  ['ios', 'iOS'],
  ['macos', 'macOS'],
  ['windows', 'Windows'],
  ['linux', 'Linux'],
])

function DeviceRow({
  device,
  disabled,
  remove,
}: {
  device: RelayDevice
  disabled: boolean
  remove: () => void
}) {
  const { t, i18n } = useTranslation()
  const name = device.deviceName ?? t('relay.unnamedDevice')
  const platform = device.platform
    ? (platformNames.get(device.platform.toLowerCase()) ?? device.platform)
    : t('relay.unknownPlatform')
  const approval = device.approvedAt === null ? null : new Date(device.approvedAt * 1000)
  const date =
    approval && Number.isFinite(approval.getTime())
      ? new Intl.DateTimeFormat(i18n?.language, { dateStyle: 'medium' }).format(approval)
      : null
  return (
    <li className="flex flex-wrap items-center justify-between gap-x-3 gap-y-2 px-3 py-2.5">
      <div className="flex min-w-0 items-center gap-2.5">
        <Smartphone size={17} className="shrink-0 text-text-secondary" aria-hidden="true" />
        <div className="min-w-0">
          <p className="break-words text-[13px] font-medium">
            <bdi>{name}</bdi>
          </p>
          <p className="mt-0.5 flex flex-wrap items-center gap-x-2 text-[11px] text-text-secondary">
            <span>{platform}</span>
            <span className="font-mono" title={device.endpointId}>
              {device.endpointId.slice(0, 12)}
            </span>
            <span>{date ? t('relay.approvedOn', { date }) : t('relay.unknownApprovalDate')}</span>
          </p>
        </div>
      </div>
      <button
        type="button"
        className="btn-secondary"
        aria-label={t('relay.removeNamed', { device: name })}
        disabled={disabled}
        onClick={remove}
      >
        {t('relay.removeDevice')}
      </button>
    </li>
  )
}

export function RelayPage() {
  const { t } = useTranslation()
  const speechName = useAppStore(
    (state) =>
      state.config.speech_presets.find(
        (preset) => preset.id === state.config.active_speech_preset_id,
      )?.name ?? 'Speech',
  )
  const [status, setStatus] = useState<RelayStatus>()
  const [error, setError] = useState('')
  const [bindDraft, setBindDraft] = useState<string | null>(null)
  const [endpointId, setEndpointId] = useState('')
  const [pending, setPending] = useState(false)
  const busy = useRef(false)

  useEffect(() => {
    let active = true
    let revision = 0
    function sync(fetch: () => Promise<RelayStatus>) {
      const current = ++revision
      fetch().then(
        (next) => {
          if (active && current === revision) setStatus(next)
        },
        () => {
          if (active && current === revision) setError(t('relay.statusError'))
        },
      )
    }
    const subscription = onRelayPairingChanged(() => sync(getRelayStatus))
    const load = () => {
      if (active) sync(() => refreshRelayNetwork())
    }
    void subscription.then(load, load)
    return () => {
      active = false
      void subscription.then(
        (unlisten) => unlisten(),
        () => {},
      )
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
        <AccountRelay />
        <section aria-labelledby="relay-host" className="space-y-3 cloud-card p-4">
          <div className="flex items-center justify-between gap-4">
            <div>
              <h2 id="relay-host" className="text-[14px] font-semibold">
                Use this device as host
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
              label="Use this device as host"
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
          {running && (
            <div className="flex items-center justify-between gap-4">
              <div>
                <p className="text-[13px] font-medium">{t('relay.tailnet')}</p>
                <p className="mt-1 text-[12px] text-text-secondary">
                  {status?.tailscale
                    ? t(status.allowTailscale ? 'relay.tailnetOn' : 'relay.tailnetOff')
                    : t('relay.noTailnet')}
                </p>
                {status?.tailscale && (
                  <p className="text-[12px] text-text-secondary">
                    {[status.tailscale.ip, status.tailscale.dns].filter(Boolean).join(' · ')}
                  </p>
                )}
                {status && !status.tailscale && (
                  <button
                    type="button"
                    className="text-[12px] underline"
                    onClick={() =>
                      void openUrl('https://tailscale.com/download').catch(() =>
                        setError(t('relay.changeError')),
                      )
                    }
                  >
                    {t('relay.getTailnet')}
                  </button>
                )}
              </div>
              <Toggle
                checked={!!status?.allowTailscale}
                disabled={!status?.tailscale || pending}
                label={t('relay.tailnet')}
                hideLabel
                onChange={(choice) => void apply(() => refreshRelayNetwork(choice))}
              />
            </div>
          )}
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
            <div className="flex flex-wrap items-center gap-2">
              <p role="alert" className="text-[12px] text-error">
                {error || status?.error}
              </p>
              {error === 'Set up a Speech preset before hosting' && (
                <button
                  className="btn-secondary"
                  type="button"
                  onClick={() => openSettingsPane('stt')}
                >
                  Open Speech settings
                </button>
              )}
            </div>
          )}
        </section>

        {!running && (
          <>
            <RelayClientCard />
            <LocalRelayPairing />
          </>
        )}
        {running && (
          <>
            <section className="cloud-card p-4">
              <h2 className="text-[14px] font-semibold">Devices using this host</h2>
              <p className="text-[13px] text-text-secondary">
                Serving {speechName} · Same Wi-Fi{status?.allowTailscale ? ' · Tailscale' : ''}
              </p>
              <AccountHostDevices />
              <section
                aria-labelledby="relay-approved"
                className="mt-4 border-t border-hairline pt-3"
              >
                <h2 id="relay-approved" className="text-[14px] font-semibold">
                  Paired directly
                </h2>
                {status &&
                  (status.approvedDevices.length ? (
                    <ul className="cloud-card mt-3 divide-y divide-hairline">
                      {status.approvedDevices.map((device) => (
                        <DeviceRow
                          key={device.endpointId}
                          device={device}
                          disabled={pending}
                          remove={() => void apply(() => removeRelayClient(device.endpointId))}
                        />
                      ))}
                    </ul>
                  ) : (
                    <p className="mt-2 text-[12px] text-text-secondary">{t('relay.noDevices')}</p>
                  ))}
                <details className="cloud-card mt-3 p-2.5">
                  <summary className="cursor-pointer text-[13px] font-medium">
                    {t('relay.advanced')}
                  </summary>
                  <p className="mt-2 text-[12px] leading-relaxed text-text-secondary">
                    {t('relay.approveHelp')}
                  </p>
                  {status?.connectionConfig && (
                    <button
                      type="button"
                      className="btn-secondary mt-2"
                      onClick={() => {
                        const config = status.connectionConfig
                        if (config)
                          void writeText(config).catch(() => setError(t('relay.copyError')))
                      }}
                    >
                      {t('relay.copyLegacy')}
                    </button>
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
                </details>
              </section>
            </section>
            <ConnectionCard
              key={status?.pairingConfig ?? 'no-offer'}
              payload={status?.pairingConfig ?? null}
              bind={status?.bind ?? null}
              remaining={status?.pairingExpiresInMs ?? null}
              expired={status?.pairingExpired ?? false}
              pending={pending}
              renew={() => void apply(refreshRelayPairing)}
              stop={() => void apply(stopRelayPairing)}
            />
          </>
        )}
      </div>
    </PageFrame>
  )
}

import { useRelaySources } from '../hooks/useRelaySources'
import { parsePairingAddress } from '../lib/manualPairing'
import { openSettingsPane } from '../lib/router'
import { AccountRelay } from './AccountPage'
import { useAccountHostDevices } from '../hooks/useAccountHostDevices'
import { DeviceRow } from './DeviceRows'
import { modelNotResponding, type RelayCapabilities } from '../lib/relayUi'
import { LocalRelayPairing, RelayClientCard } from './RelayClientCard'
import { openUrl } from '@tauri-apps/plugin-opener'
import { useEffect, useRef, useState } from 'react'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import { Check, Copy } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import {
  encodeRelayQr,
  getRelayStatus,
  onRelayPairingChanged,
  refreshRelayPairing,
  refreshRelayNetwork,
  removeRelayClient,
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
  tailnet,
  code,
  port,
  remaining,
  expired,
  pending,
  renew,
  stop,
}: {
  payload: string | null
  bind: string | null
  tailnet: string | null
  code: string | null
  port: number | null
  remaining: number | null
  expired: boolean
  pending: boolean
  renew: () => void
  stop: () => void
}) {
  const { t } = useTranslation()
  const [qr, setQr] = useState<string>()
  const [copyState, setCopyState] = useState<string | null>(null)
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

  async function copy(address: string) {
    if (!code) return
    try {
      await writeText(`${address}?code=${code}`)
      setCopyState(address)
    } catch {
      setCopyState('error')
    }
  }

  return (
    <section aria-labelledby="relay-connect" className="cloud-card p-4">
      <div className="flex flex-wrap items-stretch gap-x-5 gap-y-4">
        <div className="flex min-w-min flex-1 flex-col gap-3">
          <div className="space-y-2">
            <h2 id="relay-connect" className="text-[14px] font-semibold">
              {t('relay.connect')}
            </h2>
            {code && <p className="select-all font-mono text-lg tracking-wide">{code}</p>}
            <p className="text-[12px] leading-relaxed text-text-secondary">
              {t('relay.connectHelp')}
            </p>
            <p className="text-[12px] tabular-nums text-text-secondary">
              {t('relay.codeCountdown', { time: countdown })}
            </p>
          </div>
          <div className="sr-only" role="status">
            {copyState && copyState !== 'error' ? t('relay.copied') : ''}
          </div>
          {copyState === 'error' && (
            <p role="alert" className="text-[12px] text-error">
              {t('relay.copyError')}
            </p>
          )}
          <div className="mt-auto flex items-center gap-2">
            {port &&
              code &&
              [
                { ip: bind?.split(':')[0], label: 'LAN' },
                { ip: tailnet, label: 'Tailscale' },
              ]
                .filter(({ ip }) => ip)
                .map(({ ip, label }) => {
                  const address = `${ip}:${port}`
                  const copied = copyState === address
                  return (
                    <button
                      key={label}
                      type="button"
                      className="btn-secondary shrink-0"
                      title={address}
                      aria-label={t('relay.copyLink', { network: label })}
                      disabled={pending}
                      onClick={() => void copy(address)}
                    >
                      {copied ? (
                        <Check size={13} aria-hidden="true" />
                      ) : (
                        <Copy size={13} aria-hidden="true" />
                      )}
                      {label}
                    </button>
                  )
                })}
            <button
              type="button"
              className="btn-secondary shrink-0"
              onClick={stop}
              disabled={pending}
            >
              {t('relay.stopCode')}
            </button>
          </div>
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
    </section>
  )
}

function ServingDetails({ models }: { models?: RelayCapabilities | null }) {
  const { t } = useTranslation()
  const rows = [
    ['speech', models?.speech],
    ['polish', models?.polish],
    ['search', models?.search],
  ] as const
  return (
    <section className="border-t border-hairline pt-3 text-[13px]">
      <h3 className="group-label !mx-0">{t('deviceRows.serving')}</h3>
      <dl>
        {rows.map(([label, name]) => (
          <div key={label} className="flex justify-between gap-3 py-1.5">
            <dt className="text-text-secondary">{t(`deviceRows.${label}`)}</dt>
            <dd className="m-0 min-w-0 break-words text-end font-medium">
              <bdi>{name ?? t('deviceRows.notSetUp')}</bdi>
              {modelNotResponding(models, label) && (
                <span className="text-error"> · {t('deviceRows.notResponding')}</span>
              )}
            </dd>
          </div>
        ))}
      </dl>
    </section>
  )
}

function HostedDevices({
  direct,
  pending,
  remove,
}: {
  direct: RelayStatus['approvedDevices']
  pending: boolean
  remove: (endpoint: string) => void
}) {
  const { t } = useTranslation()
  const cloud = useAccountHostDevices()
  return (
    <section className="cloud-card p-4" aria-labelledby="relay-hosted-devices">
      <h2 id="relay-hosted-devices" className="text-[14px] font-semibold">
        {t('deviceRows.hosted')}
      </h2>
      {!cloud.length && !direct.length && (
        <p className="mt-2 text-[12px] text-text-secondary">{t('deviceRows.noPairedDevices')}</p>
      )}
      {cloud.length > 0 && (
        <section aria-label={t('deviceRows.cloud')} className="mt-3">
          <h3 className="group-label !mx-0">{t('deviceRows.cloud')}</h3>
          <ul className="divide-y divide-hairline">
            {cloud.map((device) => (
              <li key={device.endpoint}>
                <DeviceRow name={device.name} platform={device.platform} />
              </li>
            ))}
          </ul>
        </section>
      )}
      {direct.length > 0 && (
        <section aria-label={t('deviceRows.direct')} className="mt-3">
          <h3 className="group-label !mx-0">{t('deviceRows.direct')}</h3>
          <ul className="divide-y divide-hairline">
            {direct.map((device) => {
              const name = device.deviceName ?? t('relay.unnamedDevice')
              return (
                <li key={device.endpointId}>
                  <DeviceRow name={name} platform={device.platform}>
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={pending}
                      aria-label={t('relay.removeNamed', { device: name })}
                      onClick={() => remove(device.endpointId)}
                    >
                      {t('relay.removeDevice')}
                    </button>
                  </DeviceRow>
                </li>
              )
            })}
          </ul>
        </section>
      )}
    </section>
  )
}

export function RelayPage() {
  const { t } = useTranslation()
  const [status, setStatus] = useState<RelayStatus>()
  const [cloudEntryTarget, setCloudEntryTarget] = useState<HTMLDivElement | null>(null)
  const [error, setError] = useState('')
  const [bindDraft, setBindDraft] = useState<string | null>(null)
  const { cloudConnected } = useRelaySources()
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

  const bind =
    bindDraft ?? (status?.suggestedBind === undefined ? status?.bind : status.suggestedBind) ?? ''
  const running = status?.running ?? false
  const hosting = status?.enabled ?? running
  useEffect(() => {
    if (!running) return
    let mounted = true
    let timer: number
    const refresh = async () => {
      try {
        const next = await getRelayStatus(true)
        if (mounted && next?.running) {
          setStatus((current) => (current?.running ? { ...current, models: next.models } : current))
        }
      } catch {
        // A health check is advisory. Leave the Relay controls available.
      } finally {
        if (mounted) timer = window.setTimeout(refresh, 5000)
      }
    }
    void refresh()
    return () => {
      mounted = false
      window.clearTimeout(timer)
    }
  }, [running])
  const address = parsePairingAddress(bind)
  const [first, second] = address?.ip.split('.').map(Number) ?? []
  const validBind = Boolean(
    address?.port &&
    !address.code &&
    (first === 10 ||
      (first === 172 && second >= 16 && second <= 31) ||
      (first === 192 && second === 168)),
  )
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

  return (
    <PageFrame title={t('nav.relay')} subtitle={t('relay.subtitle')}>
      <div className="max-w-[660px] space-y-5">
        <AccountRelay />
        <div ref={setCloudEntryTarget} className="empty:hidden" />
        <section aria-labelledby="relay-host" className="space-y-3 cloud-card p-4">
          <div className="flex items-center justify-between gap-4">
            <h2 id="relay-host" className="text-[14px] font-semibold">
              {t('deviceRows.hostToggle')}
            </h2>
            <Toggle
              checked={hosting}
              label={t('deviceRows.hostToggle')}
              hideLabel
              disabled={!status || pending || (!hosting && !validBind)}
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
          {status && !cloudConnected && (
            <div className="flex items-center justify-between gap-4 border-t border-hairline pt-3">
              <div>
                <p className="text-[13px] font-medium">Tailscale</p>
                <p className="text-[12px] text-text-secondary">
                  {status.tailscale ? (
                    <>
                      {t('deviceRows.connected')} · {status.tailscale.ip}
                    </>
                  ) : (
                    <>
                      {t('deviceRows.notDetected')} ·{' '}
                      <button
                        type="button"
                        className="link-button text-[12px]"
                        onClick={() =>
                          void openUrl('https://tailscale.com/download').catch(() =>
                            setError(t('relay.changeError')),
                          )
                        }
                      >
                        {t('relay.getTailnet')}
                      </button>
                    </>
                  )}
                </p>
              </div>
              {running && (
                <Toggle
                  checked={status.allowTailscale}
                  disabled={!status.tailscale || pending}
                  label={t('relay.tailnet')}
                  hideLabel
                  onChange={(choice) => void apply(() => refreshRelayNetwork(choice))}
                />
              )}
            </div>
          )}
          {status && !running && (!validBind || bindDraft !== null) && (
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
                disabled={pending}
              />
            </div>
          )}
          {running && <ServingDetails models={status?.models} />}
          {(error || status?.error) && (
            <div className="flex flex-wrap items-center gap-2">
              <p role="alert" className="text-[12px] text-error">
                {error || status?.error}
              </p>
              {(error || status?.error) === 'Set up a Speech preset before hosting' && (
                <button
                  className="btn-secondary"
                  type="button"
                  onClick={() => openSettingsPane('stt')}
                >
                  {t('deviceRows.speechSettings')}
                </button>
              )}
            </div>
          )}
        </section>

        {status && !hosting && (
          <>
            <RelayClientCard cloudEntryTarget={cloudEntryTarget} />
            <LocalRelayPairing />
          </>
        )}
        {running && (
          <>
            <HostedDevices
              direct={status?.approvedDevices ?? []}
              pending={pending}
              remove={(endpoint) => void apply(() => removeRelayClient(endpoint))}
            />
            <ConnectionCard
              key={status?.pairingConfig ?? 'no-offer'}
              payload={status?.pairingConfig ?? null}
              bind={status?.bind ?? null}
              tailnet={
                !cloudConnected && status?.allowTailscale ? (status.tailscale?.ip ?? null) : null
              }
              code={status?.shortCode ?? null}
              port={status?.shortPort ?? null}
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

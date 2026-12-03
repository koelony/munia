import { useCallback, useEffect, useRef, useState } from 'react'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import { Check, Copy } from 'lucide-react'
import { accountOrigin, accountRelayUrl, accountRpc } from '../lib/cloudAccount'
import { onRelayPairingChanged } from '../lib/relay'
import {
  checkRelayClientPairing,
  clearRelayClient,
  getRelayClientStatus,
  registerRelayClient,
  requestRelayClientPairing,
  setRelayClientForceRelay,
  setRelayClientUseForSpeech,
  testRelayClientConnection,
  type RelayClientStatus,
  type TestConnectionResult,
} from '../lib/relayClient'
import { useRoute } from '../lib/router'
import { useAppStore } from '../stores/appStore'
import { Toggle } from './Settings/shared/Toggle'

interface DirectoryDevice {
  endpoint: string
  name: string
  platform?: string
  role: string
  revoked?: boolean
  seen?: number
  path?: string
}

const PLATFORM_LABELS: Record<string, string> = {
  windows: 'Windows',
  macos: 'macOS',
  linux: 'Linux',
  android: 'Android',
  ios: 'iOS',
}

function formatPlatform(platform: string | undefined): string {
  const trimmed = platform?.trim()
  if (!trimmed) return 'Desktop'
  return PLATFORM_LABELS[trimmed.toLowerCase()] ?? trimmed
}

function defaultClientName(os: string | undefined): string {
  switch (os) {
    case 'windows':
      return 'My PC'
    case 'linux':
      return 'My Linux PC'
    default:
      return 'My Mac'
  }
}

function hostPresence(device: DirectoryDevice): string {
  if (!device.seen) return 'Offline'
  const ageSeconds = Math.max(0, Date.now() / 1000 - device.seen)
  if (ageSeconds < 60) return 'Online'
  if (ageSeconds < 3600) return `Last seen ${Math.floor(ageSeconds / 60)}m ago`
  if (ageSeconds < 86400) return `Last seen ${Math.floor(ageSeconds / 3600)}h ago`
  return `Last seen ${Math.floor(ageSeconds / 86400)}d ago`
}

export function RelayClientCard() {
  const { navigate } = useRoute()
  const relayDev = useAppStore((s) => s.platformCapabilities?.relayDev)
  const accountDev = useAppStore((s) => s.platformCapabilities?.accountDev)
  const os = useAppStore((s) => s.platformCapabilities?.os)
  const warning = useAppStore((s) => s.accountWarning)
  const available = Boolean(relayDev && accountDev)

  const user = localStorage.getItem('account-user') || ''
  const connected = Boolean(user) && warning !== 'Sign in again'

  const [status, setStatus] = useState<RelayClientStatus | null>(null)
  const [hosts, setHosts] = useState<DirectoryDevice[]>([])
  const [nameDraft, setNameDraft] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [testing, setTesting] = useState(false)
  const [testResult, setTestResult] = useState<TestConnectionResult | null>(null)
  const [error, setError] = useState('')
  const [copiedId, setCopiedId] = useState(false)
  const activeRef = useRef(true)

  const deviceName = nameDraft ?? status?.deviceName ?? defaultClientName(os)

  const refresh = useCallback(async () => {
    if (!available) return
    try {
      const nextStatus = await getRelayClientStatus()
      if (!activeRef.current) return
      setStatus(nextStatus)
      if (connected) {
        const list = await accountRpc<{ devices?: DirectoryDevice[] }>('list').catch(() => null)
        if (!activeRef.current) return
        if (list?.devices) {
          setHosts(
            list.devices.filter(
              (device) =>
                device.role === 'host' &&
                !device.revoked &&
                device.endpoint !== nextStatus.clientEndpointId,
            ),
          )
        }
      } else {
        setHosts([])
      }
    } catch (err) {
      if (activeRef.current) setError(String(err))
    }
  }, [available, connected])

  useEffect(() => {
    activeRef.current = true
    if (!available) return
    void refresh()
    let unlisten: (() => void) | undefined
    void onRelayPairingChanged(() => {
      void refresh()
    }).then((stop) => {
      if (activeRef.current) unlisten = stop
      else stop()
    })
    return () => {
      activeRef.current = false
      unlisten?.()
    }
  }, [available, refresh])

  const pendingPairingId = status?.pendingPairingId ?? null
  useEffect(() => {
    if (!available || !connected || !pendingPairingId) return
    const timer = window.setInterval(() => {
      void checkRelayClientPairing(accountOrigin())
        .then((next) => {
          if (activeRef.current) {
            setStatus(next)
            setError('')
          }
        })
        .catch(() => {})
    }, 3000)
    return () => window.clearInterval(timer)
  }, [available, connected, pendingPairingId])

  if (!available) return null

  async function runAction(action: () => Promise<RelayClientStatus>) {
    if (busy) return
    setBusy(true)
    setError('')
    try {
      const next = await action()
      if (!activeRef.current) return
      setStatus(next)
      await refresh()
    } catch (err) {
      if (activeRef.current) setError(String(err))
    } finally {
      if (activeRef.current) setBusy(false)
    }
  }

  async function handleTestConnection() {
    if (testing || busy) return
    setTesting(true)
    setError('')
    try {
      const result = await testRelayClientConnection(accountOrigin())
      if (!activeRef.current) return
      setTestResult(result)
      await refresh()
    } catch (err) {
      if (activeRef.current) {
        setTestResult(null)
        setError(String(err))
      }
    } finally {
      if (activeRef.current) setTesting(false)
    }
  }

  async function handleCopyClientId() {
    if (!status?.clientEndpointId) return
    try {
      await writeText(status.clientEndpointId)
      setCopiedId(true)
      window.setTimeout(() => {
        if (activeRef.current) setCopiedId(false)
      }, 2000)
    } catch {
      setError('Could not copy the client Endpoint ID.')
    }
  }

  const connectionLabel = testResult?.pathLabel ?? status?.lastPathLabel ?? null

  return (
    <section
      aria-labelledby="relay-client"
      className="space-y-3 rounded-xl border border-hairline bg-bg-secondary/45 p-4"
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h2 id="relay-client" className="text-[14px] font-semibold">
            Relay Client
          </h2>
          <p className="mt-1 text-[12px] text-text-secondary">
            Send this computer’s speech dictation to a paired Relay Host.
          </p>
        </div>
        {status?.clientEndpointId && (
          <div className="flex items-center gap-1.5 text-[12px] text-text-secondary">
            <code
              className="rounded border border-hairline bg-bg-secondary px-1.5 py-0.5 font-mono text-[11px]"
              title={status.clientEndpointId}
            >
              {status.clientEndpointId.slice(0, 12)}
            </code>
            <button
              type="button"
              className="btn-secondary px-2 py-1 text-[11px]"
              onClick={() => void handleCopyClientId()}
            >
              {copiedId ? (
                <Check size={12} aria-hidden="true" />
              ) : (
                <Copy size={12} aria-hidden="true" />
              )}
              {copiedId ? 'Copied ID' : 'Copy ID'}
            </button>
          </div>
        )}
      </div>

      {!connected ? (
        <div className="flex flex-wrap items-center justify-between gap-3 border-t border-hairline pt-3">
          <p className="text-[12px] text-text-secondary">
            Sign in to Koel Cloud to register this computer as a client and pair with a Relay Host.
          </p>
          <button type="button" className="btn-secondary" onClick={() => navigate('account')}>
            Open Account
          </button>
        </div>
      ) : !status?.registered ? (
        <form
          className="space-y-2 border-t border-hairline pt-3"
          onSubmit={(event) => {
            event.preventDefault()
            const trimmed = deviceName.trim()
            if (!trimmed) return
            void runAction(async () => {
              const next = await registerRelayClient(accountOrigin(), trimmed, accountRelayUrl())
              localStorage.removeItem('account-host')
              return next
            })
          }}
        >
          <p className="text-[12px] text-text-secondary">
            Register this computer as a Relay Client on Koel Cloud to pair with an online Host.
          </p>
          <div className="flex flex-wrap items-stretch gap-2">
            <input
              aria-label="Relay client name"
              className="field min-w-[180px] flex-1"
              required
              maxLength={80}
              disabled={busy}
              value={deviceName}
              onChange={(event) => setNameDraft(event.target.value)}
            />
            <button type="submit" className="btn-accent" disabled={busy || !deviceName.trim()}>
              Register as Relay Client
            </button>
          </div>
        </form>
      ) : (
        <div className="space-y-3 border-t border-hairline pt-3">
          <div className="flex flex-wrap items-center justify-between gap-2 text-[12px]">
            <span className="text-text-secondary">
              Registered as{' '}
              <strong className="text-text-primary">{status.deviceName || 'Relay Client'}</strong>
            </span>
            <button
              type="button"
              className="btn-secondary text-[12px]"
              disabled={busy}
              onClick={() => void refresh()}
            >
              Refresh hosts
            </button>
          </div>

          <div className="space-y-2">
            <h3 className="text-[12px] font-medium text-text-secondary">Available Relay Hosts</h3>
            {hosts.length ? (
              <ul className="divide-y divide-hairline rounded-md border border-hairline">
                {hosts.map((host) => {
                  const isApproved = status.approvedHostId === host.endpoint
                  const isPending = status.pendingHostId === host.endpoint
                  return (
                    <li
                      key={host.endpoint}
                      className="flex flex-wrap items-center justify-between gap-3 px-3 py-2"
                    >
                      <div className="min-w-0">
                        <p className="truncate text-[13px] font-medium">{host.name}</p>
                        <p className="text-[12px] text-text-secondary">
                          {formatPlatform(host.platform)} · {hostPresence(host)} ·{' '}
                          <code title={host.endpoint}>{host.endpoint.slice(0, 12)}</code>
                        </p>
                      </div>
                      {isApproved ? (
                        <span className="text-[12px] font-medium text-text-secondary">
                          Approved
                        </span>
                      ) : isPending ? (
                        <span className="text-[12px] text-text-secondary">
                          Waiting for host approval…
                        </span>
                      ) : (
                        <button
                          type="button"
                          className="btn-secondary"
                          disabled={busy}
                          onClick={() =>
                            void runAction(() =>
                              requestRelayClientPairing(accountOrigin(), host.endpoint, host.name),
                            )
                          }
                        >
                          Request pairing
                        </button>
                      )}
                    </li>
                  )
                })}
              </ul>
            ) : (
              <p className="text-[12px] text-text-secondary">
                No active Relay Hosts found on this account yet.
              </p>
            )}
          </div>

          {status.pendingPairingId && (
            <div
              className="flex flex-wrap items-center justify-between gap-3 rounded-md border border-hairline bg-bg-secondary px-3 py-2"
              role="status"
            >
              <div>
                <p className="text-[13px] font-medium">Waiting for host approval…</p>
                <p className="text-[12px] text-text-secondary">
                  Approve the pairing request on{' '}
                  {status.pendingHostName || status.pendingHostId?.slice(0, 12) || 'your Host'}.
                </p>
              </div>
              <button
                type="button"
                className="btn-secondary"
                disabled={busy}
                onClick={() => void runAction(() => checkRelayClientPairing(accountOrigin()))}
              >
                Check approval
              </button>
            </div>
          )}

          {!status.pendingPairingId &&
            (status.decision === 'denied' || status.decision === 'expired') && (
              <p role="status" className="text-[12px] text-text-secondary">
                {status.decision === 'denied'
                  ? 'Pairing request was denied by the Host.'
                  : 'Pairing request expired. Request pairing again.'}
              </p>
            )}

          {status.approvedHostId && (
            <div className="space-y-3 rounded-lg border border-hairline bg-bg-secondary/60 p-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div>
                  <p className="text-[13px] font-semibold">
                    {status.approvedHostName || 'Paired Relay Host'}
                  </p>
                  <p className="text-[12px] text-text-secondary">
                    Approved ·{' '}
                    <code title={status.approvedHostId}>{status.approvedHostId.slice(0, 12)}</code>{' '}
                    · {status.relayUrl}
                  </p>
                </div>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy || testing}
                  onClick={() =>
                    void runAction(async () => {
                      setTestResult(null)
                      return clearRelayClient()
                    })
                  }
                >
                  Unpair
                </button>
              </div>

              <div className="flex items-center justify-between gap-4 border-t border-hairline pt-2.5">
                <div>
                  <p className="text-[13px] font-medium">Force relay</p>
                  <p className="text-[12px] text-text-secondary">
                    Always route through Koelony relay instead of Same Wi-Fi or Tailscale.
                  </p>
                </div>
                <Toggle
                  checked={status.forceRelay}
                  disabled={busy || testing}
                  label="Force relay"
                  hideLabel
                  onChange={(checked) => void runAction(() => setRelayClientForceRelay(checked))}
                />
              </div>

              <div className="flex flex-wrap items-center justify-between gap-3 border-t border-hairline pt-2.5">
                <div className="flex items-center gap-1.5 text-[12px]" role="status">
                  <span
                    className="status-dot"
                    data-state={connectionLabel ? 'ok' : 'off'}
                    aria-hidden="true"
                  />
                  <span>
                    {testing
                      ? 'Testing connection…'
                      : connectionLabel
                        ? testResult
                          ? `${connectionLabel} · ${testResult.latencyMs} ms`
                          : connectionLabel
                        : 'Not tested yet'}
                  </span>
                </div>
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy || testing}
                  onClick={() => void handleTestConnection()}
                >
                  {testing ? 'Testing…' : 'Test connection'}
                </button>
              </div>

              <div className="flex items-center justify-between gap-4 border-t border-hairline pt-2.5">
                <div>
                  <p className="text-[13px] font-medium">Use paired Host for Speech</p>
                  <p className="text-[12px] text-text-secondary">
                    {status.usingForSpeech
                      ? status.speechVerified
                        ? 'Active Speech source · Ready for dictation.'
                        : 'Active Speech source · Run Test connection to verify.'
                      : 'Route desktop dictation through this paired Relay Host.'}
                  </p>
                </div>
                <Toggle
                  checked={status.usingForSpeech}
                  disabled={busy || testing}
                  label="Use paired Host for Speech"
                  hideLabel
                  onChange={(enabled) => void runAction(() => setRelayClientUseForSpeech(enabled))}
                />
              </div>
            </div>
          )}
        </div>
      )}

      {error && (
        <p role="alert" className="text-[12px] text-error">
          {error}
        </p>
      )}
    </section>
  )
}

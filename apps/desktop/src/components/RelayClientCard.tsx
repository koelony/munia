import { useEffect, useState } from 'react'
import { accountOrigin, accountRpc } from '../lib/cloudAccount'
import {
  getRelayClientStatus,
  pairLocalRelay,
  requestRelayClientPairing,
  setRelayClientUseForSpeech,
  testRelayClientConnection,
  type RelayClientStatus,
} from '../lib/relayClient'
import { useRoute } from '../lib/router'
import { useAppStore } from '../stores/appStore'
import { Group, Row } from './ui/Group'

type DirectoryHost = {
  endpoint: string
  name: string
  role: string
  seen?: number
  revoked?: boolean
  speechReady?: boolean
}

function online(host: DirectoryHost) {
  return Boolean(host.seen && Date.now() / 1000 - host.seen < 60)
}

export function RelayClientCard() {
  const accountDev = useAppStore((state) => state.platformCapabilities?.accountDev)
  const warning = useAppStore((state) => state.accountWarning)
  const signedIn = Boolean(
    accountDev && localStorage.getItem('account-user') && warning !== 'Sign in again',
  )
  const { navigate } = useRoute()
  const [status, setStatus] = useState<RelayClientStatus | null>(null)
  const [hosts, setHosts] = useState<DirectoryHost[]>([])
  const [offline, setOffline] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [connected, setConnected] = useState('')

  useEffect(() => {
    if (!signedIn) return
    let active = true
    let timer: number
    async function refresh() {
      try {
        const [current, directory] = await Promise.all([
          getRelayClientStatus(),
          accountRpc<{ devices?: DirectoryHost[] }>('list'),
        ])
        if (!active) return
        setStatus(current)
        const availableHosts = (directory.devices ?? []).filter(
          (device) =>
            device.role === 'host' &&
            !device.revoked &&
            device.endpoint !== current.clientEndpointId,
        )
        setHosts(availableHosts)
        setOffline(false)
        const selectedHost = availableHosts.find((host) => host.endpoint === current.approvedHostId)
        if (selectedHost?.speechReady && online(selectedHost)) {
          try {
            const result = await testRelayClientConnection(accountOrigin(), true)
            if (active) setConnected(result.pathLabel)
          } catch {
            if (active) setConnected('')
          }
        } else {
          setConnected('')
        }
      } catch {
        if (active) setOffline(true)
      } finally {
        if (active) timer = window.setTimeout(() => void refresh(), 4000)
      }
    }
    void refresh()
    return () => {
      active = false
      window.clearTimeout(timer)
    }
  }, [signedIn])

  async function connect(host?: DirectoryHost) {
    if (busy) return
    setBusy(true)
    setNotice('Checking connection…')
    try {
      const api = accountOrigin()
      if (host) setStatus(await requestRelayClientPairing(api, host.endpoint, host.name))
      const limit = Date.now() + 15_000
      for (;;) {
        try {
          const checked = await testRelayClientConnection(api)
          setConnected(checked.pathLabel)
          setStatus(await setRelayClientUseForSpeech(true))
          setNotice('')
          break
        } catch (error) {
          if (!host || Date.now() >= limit) throw error
          await new Promise<void>((resolve) => window.setTimeout(resolve, 1500))
        }
      }
    } catch (error) {
      setConnected('')
      setNotice(String(error))
    } finally {
      setBusy(false)
    }
  }

  const selected = hosts.find((host) => host.endpoint === status?.approvedHostId)
  if (!signedIn) return <LocalRelayPairing />

  return (
    <>
      <Group label="Choose a host">
        {offline ? (
          <Row help="Offline" />
        ) : !status ? (
          <Row help="Checking hosts…" />
        ) : !status.registered ? (
          <Row help="Add this device to your account to choose a host.">
            <button type="button" className="btn-secondary" onClick={() => navigate('account')}>
              Register this device
            </button>
          </Row>
        ) : hosts.length === 0 ? (
          <Row help="No hosts available" />
        ) : (
          hosts.map((host) => {
            const available = online(host) && host.speechReady
            const help = !online(host)
              ? 'Offline'
              : available
                ? 'Online · Ready for speech'
                : 'Speech host unavailable'
            return (
              <Row key={host.endpoint} label={host.name} help={help}>
                {selected?.endpoint === host.endpoint ? (
                  <span>Selected</span>
                ) : (
                  <button
                    type="button"
                    className="btn-secondary"
                    disabled={busy || !available}
                    onClick={() => void connect(host)}
                  >
                    Use this host
                  </button>
                )}
              </Row>
            )
          })
        )}
        {status?.approvedHostId && (
          <Row
            label={selected?.name ?? status.approvedHostName ?? 'Selected host'}
            help={
              offline || !selected?.speechReady || !online(selected)
                ? 'Offline'
                : connected || 'Ready to connect'
            }
          >
            <button
              type="button"
              className="btn-secondary"
              disabled={busy || offline || !selected?.speechReady || !online(selected)}
              onClick={() => void connect()}
            >
              Test connection
            </button>
          </Row>
        )}
        {notice && (
          <Row>
            <p role="status">{notice}</p>
          </Row>
        )}
      </Group>
      <LocalRelayPairing />
    </>
  )
}

function LocalRelayPairing() {
  const [code, setCode] = useState('')
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const active = useAppStore((state) =>
    state.config.speech_presets.find(
      (preset) =>
        preset.id === state.config.active_speech_preset_id &&
        preset.kind === 'relay' &&
        preset.base_url === 'lan',
    ),
  )
  return (
    <Group label="Pair a device">
      {active && <Row label={active.name} help="Using a local pairing for speech" />}
      <Row help="Wi-Fi and Tailscale pairings work without signing in.">
        <details>
          <summary className="cursor-pointer">Pair manually</summary>
          <form
            className="mt-2 flex flex-wrap gap-2"
            onSubmit={(event) => {
              event.preventDefault()
              setBusy(true)
              setNotice('Connecting… Approve on the other device if prompted.')
              void pairLocalRelay(code)
                .then(
                  (result) => {
                    setCode('')
                    setNotice(result.pathLabel)
                  },
                  (error) => setNotice(String(error)),
                )
                .finally(() => setBusy(false))
            }}
          >
            <input
              aria-label="Pairing code"
              className="field min-w-0 flex-1"
              placeholder="Paste the pairing code"
              value={code}
              onChange={(event) => setCode(event.target.value)}
            />
            <button className="btn-secondary" disabled={busy || !code.trim()}>
              Pair
            </button>
          </form>
        </details>
      </Row>
      {notice && (
        <Row>
          <p role="status">{notice}</p>
        </Row>
      )}
    </Group>
  )
}

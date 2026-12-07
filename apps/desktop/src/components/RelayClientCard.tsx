import { parsePairingAddress } from '../lib/manualPairing'
import { useTranslation } from 'react-i18next'
import { useEffect, useRef, useState } from 'react'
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
  const { t } = useTranslation()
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
  const connecting = useRef(false)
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
        if (!active || connecting.current) return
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
    connecting.current = true
    setBusy(true)
    setNotice(t('relayClient.connectingHost'))
    try {
      const api = accountOrigin()
      if (host) await requestRelayClientPairing(api, host.endpoint, host.name)
      const checked = await testRelayClientConnection(api)
      if (host && checked.hostEndpointId !== host.endpoint)
        throw new Error(t('relayClient.unavailable'))
      setStatus(await setRelayClientUseForSpeech(true))
      setConnected(checked.pathLabel)
      setNotice('')
    } catch (error) {
      setConnected('')
      setNotice(String(error))
    } finally {
      connecting.current = false
      setBusy(false)
    }
  }

  const selected = hosts.find((host) => host.endpoint === status?.approvedHostId)
  if (!signedIn) return null

  return (
    <Group label={t('relayClient.choose')}>
      {offline ? (
        <Row help={t('relayClient.offline')} />
      ) : !status ? (
        <Row help={t('relayClient.loading')} />
      ) : !status.registered ? (
        <Row help={t('relayClient.registerHelp')}>
          <button type="button" className="btn-secondary" onClick={() => navigate('account')}>
            {t('relayClient.register')}
          </button>
        </Row>
      ) : hosts.length === 0 ? (
        <Row help={t('relayClient.none')} />
      ) : (
        hosts.map((host) => {
          const available = online(host) && host.speechReady
          const help = !online(host)
            ? t('relayClient.offline')
            : available
              ? t('relayClient.ready')
              : t('relayClient.unavailable')
          return (
            <Row key={host.endpoint} label={host.name} help={help}>
              {selected?.endpoint === host.endpoint && status.speechVerified && !busy ? (
                <span>{t('relayClient.selected')}</span>
              ) : (
                <button
                  type="button"
                  className="btn-secondary"
                  disabled={busy || !available}
                  onClick={() => void connect(host)}
                >
                  {t('relayClient.use')}
                </button>
              )}
            </Row>
          )
        })
      )}
      {status?.approvedHostId && (
        <Row
          label={selected?.name ?? status.approvedHostName ?? t('relayClient.selectedHost')}
          help={
            offline || !selected?.speechReady || !online(selected)
              ? t('relayClient.offline')
              : connected || t('relayClient.connectReady')
          }
        >
          <button
            type="button"
            className="btn-secondary"
            disabled={busy || offline || !selected?.speechReady || !online(selected)}
            onClick={() => void connect()}
          >
            {t('relayClient.test')}
          </button>
        </Row>
      )}
      {notice && (
        <Row>
          <p role="status">{notice}</p>
        </Row>
      )}
    </Group>
  )
}

export function LocalRelayPairing() {
  const { t } = useTranslation()
  const [code, setCode] = useState('')
  const [ip, setIp] = useState('')
  const [port, setPort] = useState('')
  const [expanded, setExpanded] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const active = useAppStore((state) =>
    state.config.speech_presets.find(
      (preset) =>
        preset.id === state.config.active_speech_preset_id &&
        preset.kind === 'relay' &&
        preset.base_url === 'lan',
    ),
  )
  return (
    <Group label={t('relayClient.connect')}>
      {active && <Row label={active.name} help={t('relayClient.usingLocal')} />}
      <Row help={t('relayClient.localHelp')}>
        <button
          type="button"
          className="btn-secondary"
          aria-expanded={expanded}
          aria-controls="local-relay-fields"
          onClick={() => setExpanded(!expanded)}
        >
          {t('relayClient.manual')}
        </button>
      </Row>
      {expanded && (
        <Row>
          <form
            id="local-relay-fields"
            className="w-full space-y-3"
            onSubmit={(event) => {
              event.preventDefault()
              if (busy) return
              setError('')
              setNotice('')
              const address = ip.trim()
              const portNumber = port.trim()
              let locator: string | undefined
              if (address || portNumber) {
                const octets = address.split('.')
                if (
                  octets.length !== 4 ||
                  octets.some((octet) => !/^\d{1,3}$/.test(octet) || Number(octet) > 255)
                ) {
                  setError(t('relayClient.invalidIp'))
                  return
                }
                if (
                  !/^\d{1,5}$/.test(portNumber) ||
                  Number(portNumber) < 1 ||
                  Number(portNumber) > 65535
                ) {
                  setError(t('relayClient.invalidPort'))
                  return
                }
                locator = `${octets.map(Number).join('.')}:${Number(portNumber)}`
              }
              if (!code.trim()) {
                setError(t('relayClient.missingCode'))
                return
              }
              setBusy(true)
              setNotice(t('relayClient.connecting'))
              void pairLocalRelay(code.trim(), locator)
                .then(
                  (result) => {
                    setCode('')
                    setNotice(result.pathLabel)
                  },
                  (problem) => {
                    setNotice('')
                    setError(String(problem))
                  },
                )
                .finally(() => setBusy(false))
            }}
          >
            <p className="text-[12px] text-text-secondary">{t('relayClient.instructions')}</p>
            <div className="grid grid-cols-[2fr_1fr] gap-2">
              <label className="text-[12px]">
                {t('relayClient.ip')}
                <input
                  className="field mt-1 w-full"
                  onPaste={(event) => {
                    event.preventDefault()
                    const pasted = parsePairingAddress(event.clipboardData.getData('text/plain'))
                    if (!pasted) {
                      setError(t('relayClient.invalidIp'))
                      return
                    }
                    setError('')
                    setIp(pasted.ip)
                    if (pasted.port) setPort(pasted.port)
                    if (pasted.code) setCode(pasted.code)
                  }}
                  value={ip}
                  onChange={(event) => setIp(event.target.value)}
                  autoComplete="off"
                  spellCheck={false}
                />
              </label>
              <label className="text-[12px]">
                {t('relayClient.port')}
                <input
                  className="field mt-1 w-full"
                  value={port}
                  onChange={(event) => setPort(event.target.value)}
                  inputMode="numeric"
                  autoComplete="off"
                />
              </label>
            </div>
            <label className="block text-[12px]">
              {t('relayClient.code')}
              <input
                className="field mt-1 w-full"
                value={code}
                onChange={(event) => setCode(event.target.value)}
                autoComplete="off"
                spellCheck={false}
              />
            </label>
            <button className="btn-secondary" disabled={busy}>
              {t('relayClient.pair')}
            </button>
          </form>
        </Row>
      )}
      {error && (
        <Row>
          <p role="alert">{error}</p>
        </Row>
      )}
      {notice && (
        <Row>
          <p role="status">{notice}</p>
        </Row>
      )}
    </Group>
  )
}

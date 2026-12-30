import { LoaderCircle } from 'lucide-react'
import { useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { parsePairingAddress } from '../lib/manualPairing'
import { useTranslation } from 'react-i18next'
import {
  isCloudHost,
  CLOUD_HOST,
  hostedError,
  hostedErrorMessage,
  selectCloudHost,
} from '../lib/hostedInference'
import { accountOrigin, accountRpc } from '../lib/cloudAccount'
import { CloudUpgradeLink } from './CloudUpgradeLink'
import { CloudSourceChoice } from './CloudSourceChoice'
import { useCloudAllowance, type CloudSource } from '../lib/cloudSourceChoice'
import {
  getRelayClientStatus,
  pairLocalRelay,
  requestRelayClientPairing,
  setRelayClientUseForSpeech,
  testRelayClientConnection,
  type RelayClientStatus,
} from '../lib/relayClient'
import { useRoute } from '../lib/router'
import { retryRemoteModels, useRelaySources, useRemoteModels } from '../hooks/useRelaySources'
import { testSpeechPreset } from '../lib/tauri'
import { selectSpeechPreset } from './Speech/saveSpeech'
import { DeviceRow } from './DeviceRows'
import { isRelaySpeech, useAppStore } from '../stores/appStore'
import { activeSpeechPreset } from '../lib/connectionStatus'
import { Group, Row } from './ui/Group'

type DirectoryHost = {
  endpoint: string
  name: string
  role: string
  platform?: string
  seen?: number
  revoked?: boolean
  speechReady?: boolean
  speechPresetName?: string
  polishPresetName?: string
  searchPresetName?: string
}

function OfflineHostStatus({ nextCheckAt }: { nextCheckAt: number }) {
  const { t } = useTranslation()
  const minutesLeft = () => Math.max(1, Math.ceil((nextCheckAt - Date.now()) / 60_000))
  const [minutes, setMinutes] = useState(minutesLeft)
  useEffect(() => {
    const update = () => setMinutes(Math.max(1, Math.ceil((nextCheckAt - Date.now()) / 60_000)))
    update()
    const timer = setInterval(update, 1000)
    return () => clearInterval(timer)
  }, [nextCheckAt])
  return (
    <Row help={t('relayClient.nextCheck', { minutes })}>
      <button type="button" className="btn-secondary" onClick={retryRemoteModels}>
        {t('relayClient.retry')}
      </button>
    </Row>
  )
}

function RelayCloudEntry({
  select,
  pending,
  error,
}: {
  select: () => void
  pending: string | null
  error?: string
}) {
  const { t } = useTranslation()
  const id = useId()
  return (
    <section className="relay-cloud-entry" aria-labelledby={`${id}-title`}>
      <span className="grid size-11 shrink-0 place-items-center rounded-full bg-accent/10 text-accent">
        <svg
          width="28"
          height="28"
          viewBox="0 0 28 28"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.8"
          strokeLinecap="round"
          aria-hidden="true"
        >
          <path d="M6 20a5.5 5.5 0 0 1 0-11 8.3 8.3 0 0 1 15.8 2A4.7 4.7 0 0 1 22 20M10 17v4m4-8v12m4-10v8" />
        </svg>
      </span>
      <div className="min-w-0 flex-[1_1_220px]">
        <h2 id={`${id}-title`} className="text-[16px] font-bold">
          {t('cloudPlan.relayTitle')}
        </h2>
        <p id={`${id}-notice`} className="mt-1 text-[13px] leading-[1.6] text-text-secondary">
          {t('cloudPlan.relayNotice')}
        </p>
        {error && (
          <p role="alert" className="mt-1 text-[13px] text-error">
            {error}
          </p>
        )}
      </div>
      <button
        type="button"
        className="btn-accent cloud-source-switch"
        aria-describedby={`${id}-notice`}
        disabled={pending !== null}
        onClick={select}
      >
        {pending === CLOUD_HOST ? (
          <span role="status">{t('relayClient.connectingHost')}</span>
        ) : (
          t('cloudPlan.useCloud')
        )}
      </button>
    </section>
  )
}

export function RelayClientCard({
  compact = false,
  sourceChoice = false,
  summary,
  cloudEntryTarget,
}: {
  compact?: boolean
  sourceChoice?: boolean
  summary?: ReactNode
  cloudEntryTarget?: HTMLElement | null
}) {
  const { t, i18n } = useTranslation()
  const { signedIn, local, warning } = useRelaySources()
  const active = useAppStore((state) => activeSpeechPreset(state.config))
  const remote = isRelaySpeech(active)
  const chooseAgain = useAppStore((s) => s.chooseModelsAgain)
  const hostedSelected = isCloudHost(active)
  const profile = useAppStore((state) => state.accountProfile)
  const currentProfile =
    signedIn && profile?.username === localStorage.getItem('account-user') ? profile : null
  const plan = currentProfile?.plan
  const showHosted = currentProfile !== null
  const [showDevices, setShowDevices] = useState(false)
  const remoteModels = useRemoteModels()
  const { navigate } = useRoute()
  const [status, setStatus] = useState<RelayClientStatus | null>(null)
  const [hosts, setHosts] = useState<DirectoryHost[]>([])
  const [offline, setOffline] = useState(false)
  const [pending, setPending] = useState<string | null>(null)
  const [notice, setNotice] = useState('')
  const [hostedProblem, setHostedProblem] = useState<ReturnType<typeof hostedError> | null>(null)
  const [reachableHost, setReachableHost] = useState<string | null>(null)
  const [unreachableHost, setUnreachableHost] = useState<string | null>(null)
  const connecting = useRef(false)
  const direct = local

  useEffect(() => {
    if (!signedIn) return
    let active = true
    async function refresh() {
      try {
        const [current, directory] = await Promise.all([
          getRelayClientStatus(),
          accountRpc<{ devices?: DirectoryHost[] }>('list'),
        ])
        if (!active || connecting.current) return
        setStatus(current)
        setHosts(
          (directory.devices ?? []).filter(
            (device) =>
              device.role === 'host' &&
              !device.revoked &&
              device.endpoint !== current.clientEndpointId,
          ),
        )
        setOffline(false)
      } catch {
        if (active) setOffline(true)
      }
    }
    void refresh()
    return () => {
      active = false
    }
  }, [signedIn])

  async function connect(host: DirectoryHost) {
    if (connecting.current) return
    connecting.current = true
    setPending(host.endpoint)
    useAppStore.setState({ chooseModelsAgain: false })
    setNotice('')
    setHostedProblem(null)
    try {
      const api = accountOrigin()
      if (host.endpoint !== status?.approvedHostId) {
        await requestRelayClientPairing(api, host.endpoint, host.name)
      }
      const checked = await testRelayClientConnection(api)
      if (checked.hostEndpointId !== host.endpoint) throw new Error(t('relayClient.unavailable'))
      setReachableHost(host.endpoint)
      setUnreachableHost(null)
      setStatus(await setRelayClientUseForSpeech(true))
    } catch (error) {
      setUnreachableHost(host.endpoint)
      setNotice(String(error))
    } finally {
      connecting.current = false
      setPending(null)
    }
  }

  async function connectDirect() {
    if (!direct || connecting.current) return
    connecting.current = true
    setPending('local')
    useAppStore.setState({ chooseModelsAgain: false })
    setNotice('')
    setHostedProblem(null)
    try {
      await testSpeechPreset(direct, '')
      if (active.id !== direct.id) await selectSpeechPreset(direct.id)
    } catch (error) {
      setNotice(String(error))
    } finally {
      connecting.current = false
      setPending(null)
    }
  }

  async function chooseThisDevice() {
    if (connecting.current) return
    if (!remote) {
      setHostedProblem(null)
      useAppStore.setState({ chooseModelsAgain: false })
      return
    }
    connecting.current = true
    setPending('this-device')
    useAppStore.setState({ chooseModelsAgain: false })
    setNotice('')
    setHostedProblem(null)
    try {
      setStatus(await setRelayClientUseForSpeech(false))
    } catch (error) {
      setNotice(String(error))
    } finally {
      connecting.current = false
      setPending(null)
    }
  }

  async function chooseHosted() {
    if (connecting.current) return
    useAppStore.setState({ chooseModelsAgain: false })
    setNotice('')
    connecting.current = true
    setPending(CLOUD_HOST)
    setHostedProblem(null)
    try {
      await selectCloudHost()
    } catch (error) {
      const problem = hostedError(error)
      setHostedProblem(problem)
      if (problem.code === 'unauthenticated')
        useAppStore.setState({ accountWarning: 'Sign in again' })
    } finally {
      connecting.current = false
      setPending(null)
    }
  }

  const reportedProblem =
    hostedProblem ??
    (hostedSelected
      ? warning === 'Sign in again'
        ? { code: 'unauthenticated' as const }
        : remoteModels?.hostedError
      : null)
  const quota = reportedProblem?.code === 'quota_exhausted' ? reportedProblem : undefined
  const { balance, quotaNotice, showLite } = useCloudAllowance(
    !compact && hostedSelected ? plan : undefined,
    currentProfile?.username,
    quota,
  )
  if (!compact && !signedIn && !direct && !hostedSelected && !chooseAgain && !hostedProblem)
    return null
  const hostedNotice = reportedProblem ?? quotaNotice
  const showEntry = !compact && showHosted && !warning && !hostedSelected
  const sourceCards = compact && sourceChoice && (plan === 'free' || plan === 'lite')
  const hostedFeedback = (
    <>
      {chooseAgain && !compact && !hostedSelected && <Row help={t('hosted.chooseAgain')} />}
      {hostedSelected && <Row help={t('hosted.searchOff')} />}
      {hostedNotice && !showEntry && (!quota || !sourceCards) && (
        <Row>
          <p className="min-w-0 text-[13px]" role="alert">
            {hostedErrorMessage(hostedNotice, t, i18n?.language)}
          </p>
          {hostedSelected && ['busy', 'unavailable', 'network'].includes(hostedNotice.code) && (
            <button
              type="button"
              className="link-button"
              onClick={() => {
                setHostedProblem(null)
                retryRemoteModels()
              }}
            >
              {t('relayClient.retry')}
            </button>
          )}
          {hostedNotice.code === 'unauthenticated' && (
            <button type="button" className="link-button" onClick={() => navigate('account')}>
              {t('nav.account')}
            </button>
          )}
        </Row>
      )}
    </>
  )
  const selected = remote && active.base_url !== 'lan' ? active.model : null
  if (sourceCards) {
    const source: CloudSource =
      showDevices || (remote && !hostedSelected) ? 'devices' : hostedSelected ? 'cloud' : 'local'
    const cloudOffline = offline || warning === 'Offline'
    const hasDevices = Boolean(direct || hosts.length)
    const activeDevice =
      active.id === direct?.id ? 'local' : selected && !hostedSelected ? selected : ''
    return (
      <section className="cloud-source">
        <div className="cloud-source-header">
          <h2>{t('cloudPlan.settingsTitle')}</h2>
          <p>{t('cloudPlan.currentPlan', { plan: plan === 'lite' ? 'Lite' : 'Free' })}</p>
        </div>
        <CloudSourceChoice
          plan={plan}
          user={currentProfile?.username}
          quota={quota}
          source={source}
          hasDevices={hasDevices}
          busy={pending !== null}
          onChange={(choice) => {
            setShowDevices(choice === 'devices')
            if (choice === 'cloud') void chooseHosted()
            else if (choice === 'local') void chooseThisDevice()
          }}
        >
          {hasDevices && (
            <select
              aria-label={t('cloudPlan.chooseDevice')}
              value={activeDevice}
              onChange={(event) => {
                if (event.target.value === 'local') void connectDirect()
                else {
                  const host = hosts.find((item) => item.endpoint === event.target.value)
                  if (host) void connect(host)
                }
              }}
            >
              <option value="" disabled>
                {t('cloudPlan.chooseDevice')}
              </option>
              {direct && <option value="local">{direct.name}</option>}
              {hosts.map((host) => (
                <option key={host.endpoint} value={host.endpoint} disabled={cloudOffline}>
                  {host.name}
                </option>
              ))}
            </select>
          )}
        </CloudSourceChoice>
        {source === 'devices' && !hasDevices && <LocalRelayPairing />}
        {(summary ||
          remoteModels?.nextCheckAt ||
          hostedSelected ||
          hostedNotice ||
          notice ||
          pending) && (
          <Group>
            {summary}
            {pending && (
              <Row>
                <span role="status">{t('relayClient.connectingHost')}</span>
              </Row>
            )}
            {remoteModels?.nextCheckAt && (
              <OfflineHostStatus nextCheckAt={remoteModels.nextCheckAt} />
            )}
            {hostedFeedback}
            {notice && (
              <Row>
                <p role="alert">{notice}</p>
              </Row>
            )}
          </Group>
        )}
      </section>
    )
  }
  if (compact) {
    const cloudOffline = offline || warning === 'Offline'
    const shown =
      pending ??
      (chooseAgain && !remote
        ? ''
        : active.id === direct?.id
          ? 'local'
          : (selected ?? 'this-device'))
    const fallback =
      selected && !hostedSelected && !hosts.some((host) => host.endpoint === selected)
    const hasAnotherDevice = direct || fallback || showHosted || (signedIn && hosts.length > 0)
    const online =
      (shown === CLOUD_HOST && !cloudOffline && Boolean(remoteModels?.models) && !hostedNotice) ||
      (reachableHost === shown && !remoteModels?.offline && unreachableHost !== shown) ||
      (remoteModels &&
        !remoteModels.offline &&
        Boolean(remoteModels.models) &&
        (shown === 'local' || (!cloudOffline && hosts.some((host) => host.endpoint === shown))))
    return (
      <Group>
        <Row
          label={t('deviceRows.modelsRunOn')}
          help={
            <>
              {t(showHosted || hostedSelected ? 'hosted.detail' : 'deviceRows.modelsRunOnHelp')}{' '}
              <a className="link-button inline-block max-w-full" href="#/relay">
                {t(hasAnotherDevice ? 'deviceRows.manageInRelay' : 'deviceRows.connectInRelay')}
              </a>
            </>
          }
          htmlFor="models-run-on"
        >
          {pending ? (
            <span role="status" aria-label={t('relayClient.connectingHost')}>
              <LoaderCircle size={13} className="motion-safe:animate-spin" aria-hidden="true" />
            </span>
          ) : online ? (
            <span
              className="status-dot"
              data-state="ok"
              role="img"
              aria-label={t('deviceRows.inUse')}
            />
          ) : null}
          <select
            id="models-run-on"
            className="popup max-w-[190px]"
            value={shown}
            disabled={pending !== null}
            onChange={(event) => {
              const value = event.currentTarget.value
              if (value === 'this-device') void chooseThisDevice()
              else if (value === 'local') void connectDirect()
              else if (value === CLOUD_HOST) void chooseHosted()
              else {
                const host = hosts.find((device) => device.endpoint === value)
                if (host) void connect(host)
              }
            }}
          >
            {chooseAgain && !remote && (
              <option value="" disabled>
                {t('hosted.chooseAgain')}
              </option>
            )}
            <option value="this-device">{t('deviceRows.thisDevice')}</option>
            {direct && <option value="local">{direct.name}</option>}
            {(showHosted || hostedSelected) && (
              <option value={CLOUD_HOST} disabled={!showHosted}>
                {t('hosted.name')}
              </option>
            )}
            {fallback && (
              <option value={selected} disabled>
                {active.name}
              </option>
            )}
            {signedIn &&
              hosts.map((host) => {
                return (
                  <option key={host.endpoint} value={host.endpoint} disabled={cloudOffline}>
                    {host.name}
                  </option>
                )
              })}
          </select>
        </Row>
        {summary}
        {remoteModels?.nextCheckAt && <OfflineHostStatus nextCheckAt={remoteModels.nextCheckAt} />}
        {hostedFeedback}
        {notice && (
          <Row>
            <p role="alert">{notice}</p>
          </Row>
        )}
      </Group>
    )
  }
  const entry = showEntry && (
    <RelayCloudEntry
      pending={pending}
      select={chooseHosted}
      error={hostedNotice ? hostedErrorMessage(hostedNotice, t, i18n?.language) : undefined}
    />
  )
  return (
    <Group label={t('relayClient.choose')}>
      {entry && cloudEntryTarget ? createPortal(entry, cloudEntryTarget) : entry}
      <button
        type="button"
        className="row w-full !py-0 text-start enabled:hover:bg-bg-secondary"
        disabled={pending !== null}
        onClick={() => void chooseThisDevice()}
      >
        <DeviceRow name={t('deviceRows.thisDevice')} inUse={!remote && !chooseAgain} />
      </button>
      {direct && (
        <button
          type="button"
          className="row w-full !py-0 text-start enabled:hover:bg-bg-secondary"
          disabled={pending !== null}
          onClick={() => void connectDirect()}
        >
          <DeviceRow
            name={direct.name}
            detail={t('deviceRows.direct')}
            inUse={active.id === direct.id}
            connecting={pending === 'local'}
          />
        </button>
      )}
      {!showEntry && (showHosted || hostedSelected) && (
        <div className="row !p-0">
          <button
            type="button"
            className="flex min-w-0 flex-1 px-3.5 text-start enabled:hover:bg-bg-secondary"
            disabled={pending !== null || !showHosted}
            onClick={() => void chooseHosted()}
          >
            <DeviceRow
              name={t('hosted.name')}
              platform="cloud"
              detail={hostedSelected && plan === 'free' ? balance : t('hosted.detail')}
              inUse={hostedSelected && !hostedNotice}
              connecting={pending === CLOUD_HOST}
            />
          </button>
          {showLite && (!hostedNotice || hostedNotice.code === 'quota_exhausted') && (
            <div className="me-4 max-w-[40%]">
              <CloudUpgradeLink />
            </div>
          )}
        </div>
      )}
      {hostedFeedback}
      {signedIn &&
        (offline || warning === 'Offline' ? (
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
          !showHosted && <Row help={t('relayClient.none')} />
        ) : (
          hosts.map((host) => {
            const connected =
              selected === host.endpoint &&
              (reachableHost === host.endpoint || Boolean(remoteModels?.models)) &&
              !remoteModels?.offline &&
              unreachableHost !== host.endpoint
            const failed =
              unreachableHost === host.endpoint ||
              (selected === host.endpoint && remoteModels?.offline)
            return (
              <button
                key={host.endpoint}
                type="button"
                className="row w-full !py-0 text-start enabled:hover:bg-bg-secondary"
                data-host-id={host.endpoint}
                disabled={pending !== null}
                onClick={() => void connect(host)}
              >
                <DeviceRow
                  name={host.name}
                  platform={host.platform}
                  detail={failed ? t('relayClient.offline') : host.speechPresetName}
                  inUse={connected}
                  connecting={pending === host.endpoint}
                  dimmed={failed}
                />
              </button>
            )
          })
        ))}
      {remoteModels?.nextCheckAt && <OfflineHostStatus nextCheckAt={remoteModels.nextCheckAt} />}
      {notice && (
        <Row>
          <p role="alert">{notice}</p>
        </Row>
      )}
    </Group>
  )
}

export function LocalRelayPairing({ onPaired }: { onPaired?: () => void } = {}) {
  const { t } = useTranslation()
  const [code, setCode] = useState('')
  const [ip, setIp] = useState('')
  const [port, setPort] = useState('')
  const [expanded, setExpanded] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const active = useAppStore((state) =>
    state.config.speech_presets?.find(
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
                    onPaired?.()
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

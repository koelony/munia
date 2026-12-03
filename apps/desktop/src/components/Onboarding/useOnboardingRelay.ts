import { useCallback, useEffect, useRef, useState } from 'react'
import {
  accountLabel,
  accountOrigin,
  accountRelayUrl,
  accountRpc,
  registeredDeviceName,
  rememberAccountDeviceName,
  savedAccountDeviceName,
  type AccountProfile,
} from '../../lib/cloudAccount'
import {
  checkRelayClientPairing,
  getRelayClientStatus,
  registerRelayClient,
  requestRelayClientPairing,
  testRelayClientConnection,
} from '../../lib/relayClient'
import { useAppStore } from '../../stores/appStore'

export type MockRelayHosts = 0 | 1 | 2

export type RelayHostChoice = { endpoint: string; name: string }

type Device = RelayHostChoice & {
  role: string
  revoked?: boolean
  seen?: number
  speechReady?: boolean
}

export const isDeviceOnline = (device: Device) =>
  !device.revoked && device.seen != null && Date.now() / 1000 - device.seen < 60

const mockNames = ['Studio device', 'Desk device']

export function useOnboardingRelay(active: boolean, mockHosts?: MockRelayHosts) {
  const mock = import.meta.env.DEV && mockHosts !== undefined
  const relayAvailable = useAppStore((state) => state.platformCapabilities?.relayDev === true)
  const computerName = useAppStore((state) => state.platformCapabilities?.defaultDeviceName)
  const expired = useAppStore((state) => state.accountWarning === 'Sign in again')
  const profile = useAppStore((state) => state.accountProfile)
  const [user, setUser] = useState(() => localStorage.getItem('account-user') || '')
  const [devices, setDevices] = useState<Device[]>([])
  const [localDevice, setLocalDevice] = useState<Device | null>(null)
  const [nameDraft, setName] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [directoryError, setDirectoryError] = useState('')
  const [busy, setBusy] = useState(false)
  const [revision, setRevision] = useState(0)
  const operation = useRef<AbortController | null>(null)
  const signedIn = mock || (Boolean(user) && !expired)
  const name =
    nameDraft ??
    savedAccountDeviceName() ??
    registeredDeviceName(localDevice?.name) ??
    computerName ??
    'This device'
  const validName = Boolean(name.trim()) && new TextEncoder().encode(name.trim()).length <= 80

  const cancel = useCallback(() => {
    operation.current?.abort()
    setBusy(false)
    setNotice('')
    setError('')
  }, [])

  useEffect(() => {
    if (!active) return
    return () => operation.current?.abort()
  }, [active])

  useEffect(() => {
    if (!active || !signedIn || mock) return
    let current = true
    let timer: number
    setLoading(true)
    setDirectoryError('')

    async function refreshDirectory() {
      try {
        const [directory, local, session] = await Promise.all([
          accountRpc<{ devices?: Device[]; localEndpoint?: string }>('list'),
          relayAvailable ? getRelayClientStatus().catch(() => null) : null,
          accountRpc<AccountProfile>('session').catch(() => null),
        ])
        if (!current) return
        if (session?.username === user) useAppStore.setState({ accountProfile: session })
        const rows = directory.devices ?? []
        const localClient = rows.find(
          (device) => device.endpoint === local?.clientEndpointId && !device.revoked,
        )
        const localHost = rows.find(
          (device) => device.endpoint === directory.localEndpoint && !device.revoked,
        )
        setLocalDevice(localClient ?? localHost ?? null)
        setDevices(
          rows.filter(
            (device) =>
              device.endpoint !== directory.localEndpoint &&
              device.endpoint !== local?.clientEndpointId,
          ),
        )
        setDirectoryError('')
      } catch (problem) {
        if (!current) return
        setDevices([])
        if (/401|Sign in again/.test(String(problem))) {
          useAppStore.setState({ accountWarning: 'Sign in again' })
        } else {
          setDirectoryError('Could not load your devices. Try again or continue model setup.')
        }
      } finally {
        if (current) {
          setLoading(false)
          timer = window.setTimeout(() => void refreshDirectory(), 15_000)
        }
      }
    }

    void refreshDirectory()
    return () => {
      current = false
      window.clearTimeout(timer)
    }
  }, [active, mock, relayAvailable, revision, signedIn, user])

  async function run(action: (signal: AbortSignal) => Promise<void>) {
    if (operation.current && !operation.current.signal.aborted) return
    const controller = new AbortController()
    operation.current = controller
    setError('')
    setBusy(true)
    try {
      await action(controller.signal)
    } catch (problem) {
      if (!controller.signal.aborted) {
        const message = problem instanceof Error ? problem.message : problem
        setError(
          typeof message === 'string'
            ? message
            : 'Could not connect. Try again or continue model setup.',
        )
      }
    } finally {
      if (operation.current === controller) operation.current = null
      if (!controller.signal.aborted) {
        setBusy(false)
        setNotice('')
      }
    }
  }

  function signIn() {
    void run(async (signal) => {
      setNotice('Waiting for Google…')
      const session = await accountRpc<AccountProfile>('google')
      if (localStorage.getItem('account-user') !== session.username) {
        for (const key of ['account-devices', 'account-seen', 'account-host', 'account-endpoint']) {
          localStorage.removeItem(key)
        }
      }
      localStorage.setItem('account-user', session.username)
      useAppStore.setState({ accountWarning: null, accountProfile: session })
      if (signal.aborted) return
      setUser(session.username)
      setRevision((value) => value + 1)
    })
  }

  // Keep a name for future registration. Rename an existing device when possible,
  // without making cloud access a prerequisite for continuing model setup.
  function saveName() {
    if (!signedIn || !validName || mock) return
    const displayName = name.trim()
    rememberAccountDeviceName(displayName)
    if (localDevice && localDevice.name !== displayName) {
      void accountRpc('rename', { endpoint: localDevice.endpoint, name: displayName })
        .then(() => setLocalDevice({ ...localDevice, name: displayName }))
        .catch(() => {})
    }
  }

  function useHost(
    device: RelayHostChoice,
    onVerified: (device: RelayHostChoice, mock: boolean) => Promise<void>,
  ) {
    if (!validName) return
    void run(async (signal) => {
      if (mock) {
        await onVerified(device, true)
        return
      }
      const api = accountOrigin()
      setNotice('Connecting…')
      const displayName = name.trim()
      let client = await registerRelayClient(api, displayName, accountRelayUrl())
      if (signal.aborted) return
      rememberAccountDeviceName(displayName)
      setLocalDevice({ endpoint: client.clientEndpointId, name: displayName, role: 'client' })
      if (client.approvedHostId !== device.endpoint) {
        if (client.pendingHostId !== device.endpoint || !client.pendingPairingId) {
          client = await requestRelayClientPairing(api, device.endpoint, device.name)
        }
        if (signal.aborted) return
        setNotice(`Approve the pairing request on ${device.name}.`)
        while (client.pendingHostId === device.endpoint && client.pendingPairingId) {
          await new Promise<void>((resolve) => window.setTimeout(resolve, 3000))
          if (signal.aborted) return
          client = await checkRelayClientPairing(api)
          if (signal.aborted) return
        }
      }
      if (client.approvedHostId !== device.endpoint) {
        setError('Pairing was not approved. Try again or continue model setup.')
        return
      }
      setNotice('Checking the connection…')
      const connection = await testRelayClientConnection(api)
      if (signal.aborted) return
      if (!connection.connected || connection.hostEndpointId !== device.endpoint) {
        setError('Could not connect to the selected device.')
        return
      }
      await onVerified(device, false)
    })
  }

  const rows: Device[] = mock
    ? mockNames.slice(0, mockHosts).map((name, index) => ({
        endpoint: `mock-relay-host-${index + 1}`,
        name,
        role: 'host',
        seen: Date.now() / 1000,
        speechReady: true,
      }))
    : devices
  const hosts = rows.filter(
    (device) =>
      (mock || relayAvailable) &&
      device.role === 'host' &&
      isDeviceOnline(device) &&
      device.speechReady === true,
  )

  return {
    mock,
    signedIn,
    label: mock ? '' : accountLabel(user, profile, true),
    expired: expired && !mock,
    name,
    setName,
    validName,
    hosts,
    rows,
    loading: loading && !mock,
    busy,
    notice,
    error: error || directoryError,
    cancel,
    signIn,
    saveName,
    useHost,
    refresh: () => setRevision((value) => value + 1),
  }
}

export type OnboardingRelay = ReturnType<typeof useOnboardingRelay>

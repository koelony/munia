import { cloudIntegrationEnabled } from '../lib/cloudIntegration'
import { useEffect, useState } from 'react'
import { accountRpc as rpc } from '../lib/cloudAccount'
import { onRelayPairingChanged } from '../lib/relay'
import { useAppStore } from '../stores/appStore'

type Device = {
  endpoint: string
  name: string
  platform?: string
  revoked?: boolean
}
type AccountHostStatus = {
  approvedClients?: { endpoint: string; validated: boolean }[]
}

export function useAccountHostDevices() {
  const available = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.accountDev,
  )
  const warning = useAppStore((s) => s.accountWarning)
  const signedIn = warning !== 'Sign in again' && Boolean(localStorage.getItem('account-user'))
  const [devices, setDevices] = useState<Device[]>([])
  useEffect(() => {
    if (!available || !signedIn) return
    let current = true
    let directory: Device[] = []
    let revision = 0
    async function refreshLocalStatus() {
      const request = ++revision
      try {
        // Status is local IPC. Pairing events must not re-query the account directory.
        const status = await rpc<AccountHostStatus>('status')
        if (!current || request !== revision) return
        const clients = new Set(
          status.approvedClients
            ?.filter((device) => device.validated)
            .map((device) => device.endpoint),
        )
        setDevices(directory.filter((device) => clients.has(device.endpoint) && !device.revoked))
      } catch {
        if (current && request === revision) setDevices([])
      }
    }
    const subscription = onRelayPairingChanged(refreshLocalStatus).catch(() => undefined)
    async function loadDirectory() {
      try {
        const list = await rpc<{ devices?: Device[] }>('list')
        if (!current) return
        directory = list.devices ?? []
        await refreshLocalStatus()
      } catch {
        if (current) setDevices([])
      }
    }
    void loadDirectory()
    return () => {
      current = false
      void subscription.then((unlisten) => unlisten?.())
    }
  }, [available, signedIn])

  return available && signedIn ? devices : []
}

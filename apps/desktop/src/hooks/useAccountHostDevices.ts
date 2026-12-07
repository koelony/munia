import { useEffect, useState } from 'react'
import { accountRpc as rpc } from '../lib/cloudAccount'
import { useAppStore } from '../stores/appStore'

type Device = {
  endpoint: string
  name: string
  platform?: string
  revoked?: boolean
  seen?: number
}
type ApprovedCloudClient = {
  endpoint: string
  pairingId: string
  validated: boolean
}
type AccountHostStatus = {
  warning?: string | null
  expired?: boolean
  hostEndpoint?: string | null
  cloudRelay?: boolean
  cloudDirect?: boolean
  approvedClients?: ApprovedCloudClient[]
}

export function useAccountHostDevices() {
  const available = useAppStore((s) => s.platformCapabilities?.accountDev)
  const signedIn = Boolean(localStorage.getItem('account-user'))
  const [devices, setDevices] = useState<Device[]>([])
  useEffect(() => {
    if (!available || !signedIn) return
    let current = true
    let timer: number
    async function refresh() {
      try {
        const [status, list] = await Promise.all([
          rpc<AccountHostStatus>('status'),
          rpc<{ devices?: Device[] }>('list'),
        ])
        if (!current) return

        const clients = new Set(
          status.approvedClients
            ?.filter((device) => device.validated)
            .map((device) => device.endpoint),
        )
        setDevices(
          list.devices?.filter((device) => clients.has(device.endpoint) && !device.revoked) ?? [],
        )
      } catch {
        if (current) setDevices([])
      } finally {
        if (current) timer = window.setTimeout(() => void refresh(), 3500)
      }
    }
    void refresh()
    return () => {
      current = false
      window.clearTimeout(timer)
    }
  }, [available, signedIn])

  return available && signedIn ? devices : []
}

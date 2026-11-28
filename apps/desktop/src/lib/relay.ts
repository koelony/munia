import { invoke } from '@tauri-apps/api/core'
import { toDataURL } from 'qrcode'

export interface RelayStatus {
  running: boolean
  error: string | null
  bind: string | null
  approvedClients: string[]
  connectionConfig: string | null
}

export function getRelayStatus(): Promise<RelayStatus> {
  return invoke('relay_status')
}

export function setRelayEnabled(enabled: boolean, bind: string): Promise<RelayStatus> {
  return invoke('set_relay_enabled', { enabled, bind })
}

export function approveRelayClient(endpointId: string): Promise<RelayStatus> {
  return invoke('approve_relay_client', { endpointId })
}

export function encodeRelayQr(payload: string): Promise<string> {
  return toDataURL(payload, { errorCorrectionLevel: 'M', margin: 4, width: 240 })
}

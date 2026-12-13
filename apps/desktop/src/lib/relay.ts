import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { toDataURL } from 'qrcode'
import type { RelayCapabilities } from './relayUi'

export interface RelayDevice {
  endpointId: string
  deviceName: string | null
  platform: string | null
  approvedAt: number | null
}

export interface RelayStatus {
  tailscale: { ip: string; dns: string | null } | null
  allowTailscale: boolean
  enabled?: boolean
  running: boolean
  error: string | null
  bind: string | null
  suggestedBind?: string | null
  models?: RelayCapabilities | null
  approvedDevices: RelayDevice[]
  pairingConfig: string | null
  pairingExpiresInMs: number | null
  shortCode?: string | null
  shortPort?: number | null
  pairingExpired?: boolean
}

export function getRelayStatus(checkModels = false): Promise<RelayStatus> {
  return invoke('relay_status', { checkModels })
}

export function setRelayEnabled(enabled: boolean, bind: string): Promise<RelayStatus> {
  return invoke('set_relay_enabled', { enabled, bind })
}

export function removeRelayClient(endpointId: string): Promise<RelayStatus> {
  return invoke('remove_relay_client', { endpointId })
}

export function encodeRelayQr(payload: string): Promise<string> {
  return toDataURL(payload, { errorCorrectionLevel: 'M', margin: 4, width: 240 })
}

export interface RelayPairingPrompt {
  id: string
  deviceName: string
  fingerprint: string
  code: string
}

export function refreshRelayPairing(): Promise<RelayStatus> {
  return invoke('refresh_relay_pairing')
}

export function stopRelayPairing(): Promise<RelayStatus> {
  return invoke('stop_relay_pairing')
}

export function getRelayPairingPrompt(): Promise<RelayPairingPrompt | null> {
  return invoke('relay_pairing_prompt')
}

export function decideRelayPairing(id: string, allow: boolean): Promise<void> {
  return invoke('decide_relay_pairing', { id, allow })
}

export function onRelayPairingChanged(refresh: () => void) {
  return listen('relay-pairing-changed', refresh)
}

export function onRelayModelHealthChanged(refresh: () => void) {
  return listen('relay-model-health-changed', refresh)
}

export function refreshRelayNetwork(choice: boolean | null = null): Promise<RelayStatus> {
  return invoke('refresh_relay_network', { choice })
}

import { invoke } from '@tauri-apps/api/core'

export type RelayClientPath = 'lan' | 'tailscale' | 'relay'

export interface RelayClientStatus {
  clientEndpointId: string
  registered: boolean
  deviceName: string | null
  relayUrl: string
  pendingPairingId: string | null
  pendingHostId: string | null
  pendingHostName: string | null
  decision: string | null
  approvedHostId: string | null
  approvedHostName: string | null
  forceRelay: boolean
  lastPath: RelayClientPath | null
  lastPathLabel: string | null
  usingForSpeech: boolean
  speechVerified: boolean
}

export interface TestConnectionResult {
  connected: boolean
  path: RelayClientPath
  pathLabel: string
  latencyMs: number
  hostEndpointId: string
  discoveredLocators: string[]
}

export function getRelayClientStatus(): Promise<RelayClientStatus> {
  return invoke('relay_client_status')
}

export function registerRelayClient(
  api: string,
  name: string,
  relay: string,
): Promise<RelayClientStatus> {
  return invoke('relay_client_register', { api, name, relay })
}

export function requestRelayClientPairing(
  api: string,
  hostEndpointId: string,
  hostName: string,
): Promise<RelayClientStatus> {
  return invoke('relay_client_request_pairing', { api, hostEndpointId, hostName })
}

export function checkRelayClientPairing(api: string): Promise<RelayClientStatus> {
  return invoke('relay_client_check_pairing', { api })
}

export function setRelayClientForceRelay(forceRelay: boolean): Promise<RelayClientStatus> {
  return invoke('relay_client_set_force_relay', { forceRelay })
}

export function testRelayClientConnection(
  api: string,
  observe = false,
): Promise<TestConnectionResult> {
  return invoke('relay_client_test_connection', { api, observe })
}

export function setRelayClientUseForSpeech(enabled: boolean): Promise<RelayClientStatus> {
  return invoke('relay_client_use_for_speech', { enabled })
}

export function clearRelayClient(): Promise<RelayClientStatus> {
  return invoke('relay_client_clear')
}

export function pairLocalRelay(code: string, locator?: string): Promise<TestConnectionResult> {
  return invoke('relay_client_pair_local', { code, locator })
}

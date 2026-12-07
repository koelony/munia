export type RelayModel = 'speech' | 'polish' | 'search'
export type RelayCapabilities = Record<RelayModel, string | null> & { legacy?: boolean }

export function deviceOnline(seen?: number) {
  return seen != null && Date.now() / 1000 - seen < 60
}

export type RelayModel = 'speech' | 'polish' | 'search'
export type RelayCapabilities = Record<RelayModel, string | null> & {
  legacy?: boolean
  health?: Partial<Record<'speech' | 'polish', 'ok' | 'down' | 'unknown'>>
}

export function modelNotResponding(
  models: RelayCapabilities | null | undefined,
  model: RelayModel,
) {
  return model !== 'search' && Boolean(models?.[model]) && models?.health?.[model] === 'down'
}

export function deviceOnline(seen?: number) {
  return seen != null && Date.now() / 1000 - seen < 60
}

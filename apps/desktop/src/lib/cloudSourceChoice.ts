import type { AccountUsage } from './cloudAccount'

export type CloudSource = 'local' | 'devices' | 'cloud'

export function isOnlineSpeechDevice(
  device: { seen?: number; speechReady?: boolean },
  now = Date.now(),
) {
  const age = now - (device.seen ?? 0) * 1000
  return device.speechReady !== false && Boolean(device.seen) && age >= -5_000 && age < 60_000
}

export function initialCloudSource(hasOnlineDevice: boolean): CloudSource {
  return hasOnlineDevice ? 'devices' : 'cloud'
}

export function freeCloudAllowance(usage?: AccountUsage) {
  const limit = usage?.limit
  if (usage?.plan !== 'free' || limit === undefined || !Number.isSafeInteger(limit) || limit <= 0)
    return { limit: 2000 }
  const used = usage.weekUsed ?? '0'
  if (!/^\d+$/.test(used)) return { limit }
  const left = Math.max(0, limit - Number(used))
  return { limit, left, exhausted: left === 0 && (usage.creditBalance ?? '0') === '0' }
}

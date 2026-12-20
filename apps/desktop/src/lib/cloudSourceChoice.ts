import type { Plan } from '../components/MembershipCard'

export type CloudSource = 'local' | 'devices' | 'cloud'

export function isOnlineSpeechDevice(
  device: { seen?: number; speechReady?: boolean },
  now = Date.now(),
) {
  const age = now - (device.seen ?? 0) * 1000
  return device.speechReady !== false && Boolean(device.seen) && age >= -5_000 && age < 60_000
}

export function initialCloudSource(plan: Plan, hasOnlineDevice: boolean): CloudSource {
  if (plan === 'free') return 'local'
  return hasOnlineDevice ? 'devices' : 'cloud'
}

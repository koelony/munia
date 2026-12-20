import { cloudIntegrationEnabled } from './cloudIntegration'
import { accountOrigin } from './cloudAccount'
import { invoke } from '@tauri-apps/api/core'
import type { TFunction } from 'i18next'
import type { SpeechPreset } from '../stores/appStore'

export const CLOUD_HOST = 'koel-cloud'

export function isCloudHost(preset: Pick<SpeechPreset, 'kind' | 'base_url' | 'model'>) {
  return (
    cloudIntegrationEnabled() &&
    preset.kind === 'relay' &&
    preset.base_url === CLOUD_HOST &&
    preset.model === CLOUD_HOST
  )
}

const errorCodes = [
  'invalid_request',
  'unauthenticated',
  'plan_required',
  'quota_exhausted',
  'kind_not_available',
  'too_large',
  'handler_failed',
  'rate_limited',
  'busy',
  'unavailable',
  'network',
] as const

export type HostedError = {
  code: (typeof errorCodes)[number]
  retryAfterSeconds?: number
  resetsAtMs?: number
}

export function hostedError(error: unknown): HostedError {
  if (error && typeof error === 'object' && 'code' in error) {
    const code = errorCodes.find((code) => code === error.code)
    if (code) {
      const seconds = 'retryAfterSeconds' in error ? Number(error.retryAfterSeconds) : 0
      const reset = 'resetsAtMs' in error ? Number(error.resetsAtMs) : NaN
      return {
        code,
        resetsAtMs: Number.isFinite(new Date(reset).getTime()) ? reset : undefined,
        retryAfterSeconds: Number.isSafeInteger(seconds) && seconds > 0 ? seconds : undefined,
      }
    }
  }
  return { code: 'unavailable' }
}

export function hostedErrorMessage(error: HostedError, t: TFunction, language?: string) {
  if (error.code === 'quota_exhausted' && error.resetsAtMs !== undefined) {
    const day = new Intl.DateTimeFormat(language, {
      weekday: 'short',
      hour: '2-digit',
      minute: '2-digit',
      hourCycle: 'h23',
      month: 'short',
      day: 'numeric',
      timeZone: 'Asia/Hong_Kong',
    }).format(error.resetsAtMs)
    return t('hosted.quotaReset', { day })
  }
  const message = t(`hosted.errors.${error.code}`)
  return error.retryAfterSeconds
    ? `${message} ${t('hosted.retryAfter', { count: error.retryAfterSeconds })}`
    : message
}

export function selectCloudHost() {
  if (!cloudIntegrationEnabled()) return Promise.reject({ code: 'unavailable' })
  return invoke<void>('select_cloud_host', { api: accountOrigin() })
}

export function pipelineHostedError(details?: string): HostedError {
  try {
    return hostedError(JSON.parse(details ?? 'null'))
  } catch {
    return { code: 'unavailable' }
  }
}

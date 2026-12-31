import { invoke } from '@tauri-apps/api/core'
import { useAppStore } from '../stores/appStore'

export type AccountProfile = {
  plan?: 'free' | 'lite'
  planPeriodEnd?: string
  planCancelAtPeriodEnd?: boolean
  joinedAt?: string
  username: string
  displayName?: string | null
  email?: string | null
}

// Connect JSON represents uint64 counts as decimal strings.
export type AccountUsage = {
  plan?: string
  weekUsed?: string
  limit?: number
  resetsAt?: string
  recentWords?: string
  creditBalance?: string
  nextExpiry?: string
}

function accountSiteUrl(path: string) {
  const site = import.meta.env.VITE_KOEL_APP_URL?.trim()
  if (!site) return null
  try {
    const url = new URL(path, site)
    return url.protocol === 'https:' && !url.username && !url.password ? url.href : null
  } catch {
    return null
  }
}

export const accountPlanUrl = () => accountSiteUrl('/account')

/** Accounts are deleted on the website, which checks the Google account and asks to confirm. */
export const accountDeletionUrl = (language: string) =>
  accountSiteUrl(`/delete-account?lang=${/^zh/i.test(language) ? 'zh-hk' : 'en'}`)

const internalGoogleUsername = /^google-[a-f0-9]{32}$/i

export function accountLabel(user: string, profile: AccountProfile | null, showEmail = false) {
  if (profile?.username === user) {
    const name = profile.displayName?.trim()
    const email = profile.email?.trim()
    if (name && email && showEmail) return `${name} · ${email}`
    if (name || email) return name || email
  }
  return internalGoogleUsername.test(user) ? 'Google account' : user
}

export function registeredDeviceName(name?: string | null) {
  return name && !internalGoogleUsername.test(name) ? name : null
}

export function savedAccountDeviceName(): string | null {
  return registeredDeviceName(localStorage.getItem('account-device-name'))
}

export function rememberAccountDeviceName(name: string) {
  localStorage.setItem('account-device-name', name)
}

export function accountOrigin(): string {
  return import.meta.env.VITE_KOEL_API_URL
}

export function accountRelayUrl(): string {
  return import.meta.env.VITE_KOEL_RELAY_URL
}

export function accountRpc<T>(action: string, fields: Record<string, string> = {}) {
  return invoke<T>('cloud_account', { api: accountOrigin(), action, fields }).catch((error) => {
    if (typeof error === 'string' && /401|Sign in again/.test(error)) {
      useAppStore.setState({ accountWarning: 'Sign in again' })
    }
    throw error
  })
}

export function validateAccountRegistration(username: string, password: string) {
  if (!/^[a-z0-9_-]{1,64}$/.test(username)) return 'Use 1–64 lowercase letters, digits, _ or -.'
  if (password.length < 12 || password.length > 256) return 'Use a password of 12–256 characters.'
  return null
}

export function accountAuthError(error: unknown) {
  const status = error && typeof error === 'object' && 'status' in error ? error.status : undefined
  switch (status) {
    case 400:
      return 'Invalid username or password.'
    case 401:
      return 'Invalid credentials'
    case 409:
      return 'Username unavailable'
    case 429:
      return 'Too many attempts. Try again in five minutes.'
    default:
      return 'Account request failed. Try again.'
  }
}

/** Enroll after successful sign-in. A revoked identity is never reused. */
export async function enrollSignedInDevice(name: string) {
  const displayName = name.trim() || 'This device'
  const fields = { name: displayName, relay: accountRelayUrl() }
  try {
    return await accountRpc<{ endpoint: string }>('register', fields)
  } catch (error) {
    if (!String(error).includes('This device has been revoked')) throw error
    await accountRpc('newAccountKey')
    return accountRpc<{ endpoint: string }>('register', fields)
  }
}

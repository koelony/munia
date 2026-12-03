import { invoke } from '@tauri-apps/api/core'

export function accountOrigin(): string {
  return localStorage.getItem('account-api') || 'https://api-dev.koelony.com'
}

export function accountRelayUrl(): string {
  return localStorage.getItem('account-relay') || 'https://relay-dev.koelony.com'
}

export function accountRpc<T>(action: string, fields: Record<string, string> = {}) {
  return invoke<T>('cloud_account', { api: accountOrigin(), action, fields })
}

export function validateAccountRegistration(
  username: string,
  password: string,
  inviteCode: string,
) {
  if (!/^[a-z0-9_-]{1,64}$/.test(username)) return 'Use 1–64 lowercase letters, digits, _ or -.'
  if (password.length < 12 || password.length > 256) return 'Use a password of 12–256 characters.'
  if (!inviteCode) return 'Enter your invite code.'
  return null
}

export function accountAuthError(error: unknown) {
  const status = error && typeof error === 'object' && 'status' in error ? error.status : undefined
  switch (status) {
    case 400:
      return 'Invalid username or password.'
    case 401:
      return 'Invalid credentials'
    case 403:
      return 'Invite unavailable for this username'
    case 429:
      return 'Too many attempts. Try again in five minutes.'
    default:
      return 'Account request failed. Try again.'
  }
}

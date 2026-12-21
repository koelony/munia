import { hostedError, isCloudHost } from '../lib/hostedInference'
import { cloudIntegrationEnabled } from '../lib/cloudIntegration'
import { invoke } from '@tauri-apps/api/core'
import { activeSpeechPreset } from '../lib/connectionStatus'
import type { RelayCapabilities } from '../lib/relayUi'
import { useEffect, useState } from 'react'
import {
  getRelayStatus,
  onRelayModelHealthChanged,
  onRelayPairingChanged,
  type RelayStatus,
} from '../lib/relay'
import { isRelaySpeech, useAppStore } from '../stores/appStore'

export function useRelaySources() {
  const capability = useAppStore((state) => state.platformCapabilities)
  const warning = useAppStore((state) => state.accountWarning)
  const local = useAppStore((state) =>
    state.config.speech_presets?.find(
      (preset) => isRelaySpeech(preset) && preset.base_url === 'lan',
    ),
  )
  const enabled = cloudIntegrationEnabled()
  const hasAccount =
    enabled && Boolean(capability?.accountDev && localStorage.getItem('account-user'))
  const signedIn = hasAccount && warning !== 'Sign in again'
  return {
    signedIn,
    cloudConnected: signedIn && !warning,
    warning: enabled ? warning : null,
    local: enabled ? local : undefined,
    relayDev: enabled && capability?.relayDev,
  }
}

export function useRelayHostStatus() {
  const relayDev = useAppStore(
    (state) => cloudIntegrationEnabled() && state.platformCapabilities?.relayDev,
  )
  const [status, setStatus] = useState<RelayStatus | null>(null)
  useEffect(() => {
    if (!relayDev) return
    let mounted = true
    let revision = 0
    const refresh = () => {
      const current = ++revision
      void getRelayStatus().then(
        (status) => {
          if (mounted && current === revision) setStatus(status)
        },
        () => {
          if (mounted && current === revision) setStatus(null)
        },
      )
    }
    refresh()
    const subscriptions = [onRelayPairingChanged(refresh), onRelayModelHealthChanged(refresh)].map(
      (subscription) => subscription.catch(() => undefined),
    )
    return () => {
      mounted = false
      for (const subscription of subscriptions) {
        void subscription.then((unlisten) => unlisten?.())
      }
    }
  }, [relayDev])
  return status
}

const remoteModelRetries = new EventTarget()

export function retryRemoteModels() {
  remoteModelRetries.dispatchEvent(new Event('retry'))
}

export function useRefreshRemoteModels() {
  const active = useAppStore((s) => activeSpeechPreset(s.savedConfig ?? s.config))
  const relayDev = useAppStore((s) => cloudIntegrationEnabled() && s.platformCapabilities?.relayDev)
  const warning = useAppStore((s) => s.accountWarning)
  const key = relayModelKey(active)
  const cloud = active.base_url !== 'lan'
  const hosted = isCloudHost(active)

  useEffect(() => {
    useAppStore.setState({ remoteModels: null })
    if (hosted && relayDev && warning === 'Sign in again') {
      void invoke('clear_expired_cloud_host').catch(() => {})
    }
    if (!key || !relayDev || (cloud && warning)) return
    const requestKey = key
    let active = true
    let pending = false
    let retryQueued = false
    let timer: ReturnType<typeof setTimeout> | undefined
    async function load(retry = false) {
      if (pending) {
        retryQueued ||= retry
        return
      }
      pending = true
      clearTimeout(timer)
      try {
        const models = await invoke<RelayCapabilities & { retryAfterSeconds?: number }>(
          'relay_client_capabilities',
          { retry },
        )
        if (!active) return
        const wait = models?.retryAfterSeconds
        if (wait) {
          useAppStore.setState({
            remoteModels: { key: requestKey, models: null, nextCheckAt: Date.now() + wait * 1000 },
          })
          timer = setTimeout(() => void load(), wait * 1000)
        } else {
          useAppStore.setState({ remoteModels: { key: requestKey, models } })
        }
      } catch (error) {
        if (!active) return
        const problem = hosted ? hostedError(error) : undefined
        useAppStore.setState({
          remoteModels: { key: requestKey, models: null, hostedError: problem },
          ...(problem?.code === 'unauthenticated' ? { accountWarning: 'Sign in again' } : {}),
        })
      } finally {
        pending = false
        if (active && retryQueued) {
          retryQueued = false
          void load(true)
        }
      }
    }
    const refresh = () => void load()
    const retry = () => void load(true)
    void load()
    remoteModelRetries.addEventListener('retry', retry)
    const subscriptions = hosted
      ? []
      : [onRelayPairingChanged(refresh), onRelayModelHealthChanged(refresh)].map((subscription) =>
          subscription.catch(() => undefined),
        )
    return () => {
      active = false
      clearTimeout(timer)
      remoteModelRetries.removeEventListener('retry', retry)
      for (const subscription of subscriptions) void subscription.then((unlisten) => unlisten?.())
    }
  }, [key, relayDev, cloud, warning, hosted])
}

function relayModelKey(preset: ReturnType<typeof activeSpeechPreset>) {
  return isRelaySpeech(preset) ? JSON.stringify([preset.model, preset.base_url]) : null
}

export function useRemoteModels() {
  const preset = useAppStore((s) => activeSpeechPreset(s.savedConfig ?? s.config))
  const warning = useAppStore((s) => s.accountWarning)
  const result = useAppStore((s) => s.remoteModels)
  const key = relayModelKey(preset)
  if (!cloudIntegrationEnabled() || !key) return null
  const current = result?.key === key ? result : undefined
  return {
    preset,
    models: current?.models,
    nextCheckAt: current?.nextCheckAt,
    hostedError: current?.hostedError,
    offline: Boolean(preset.base_url !== 'lan' && warning) || current?.models === null,
  }
}

export function useModelPlacement() {
  const host = useRelayHostStatus()
  const relayDev = useAppStore(
    (state) => cloudIntegrationEnabled() && state.platformCapabilities?.relayDev,
  )
  const remote = useRemoteModels()
  const hosting = host?.enabled ?? host?.running ?? false
  return {
    hosting,
    choose: Boolean(relayDev) && host !== null && !hosting,
    remote: hosting ? null : remote,
  }
}

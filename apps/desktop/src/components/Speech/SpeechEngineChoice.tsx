import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { recordTestPassed } from '../../lib/readiness'
import { useRoute } from '../../lib/router'
import { noModelSuits } from '../../lib/speechSetup'
import { formatTestTime } from '../../lib/speechTypes'
import { isRelaySpeech, useAppStore, type SpeechPreset } from '../../stores/appStore'
import { useSetupHardware } from '../../hooks/useSpeechSetup'
import { selectPreset } from './saveSpeech'
import { BuiltinSettings } from './BuiltinSettings'
import { LearnMoreLink } from './LearnMoreLink'
import { ServerSettings } from './ServerSettings'
import {
  SPEECH_SERVICE,
  activePresetOf,
  builtinPresetOf,
  serverPresetsOf,
  type EngineService,
} from './services'

type Engine = 'builtin' | 'server' | 'relay'
const ENGINES: Array<'builtin' | 'server'> = ['builtin', 'server']

/**
 * Settings → Speech and → AI (plans `two-tab-speech` and `ai-polish-setup`): "Speech recognition
 * uses" / "AI polish uses" is a choice between two option cards, Built-in and "Your server or API
 * key", with "Learn more" at the right of the header. Picking one makes it the engine in use (saved
 * at once) and shows its details below. With no saved server preset there is nothing to switch to
 * yet, so that card only opens the empty form; saving it makes the new preset the one in use.
 * When no built-in model suits this Mac, the Built-in card is dimmed, reads "Not available on
 * this Mac", cannot be picked, and the page shows the server option.
 */
export function EngineChoice({ service }: { service: EngineService }) {
  const { t } = useTranslation()
  const { navigate } = useRoute()
  const config = useAppStore((s) => s.config)
  const hardware = useSetupHardware(service.store)
  const active = activePresetOf(service, config)
  const activeId = active?.id ?? ''
  const builtinUnavailable = noModelSuits(hardware)
  const relayActive =
    service.id === 'speech' && Boolean(active && isRelaySpeech(active as SpeechPreset))
  const activeEngine: Engine = relayActive
    ? 'relay'
    : active && service.isBuiltin(active) && !builtinUnavailable
      ? 'builtin'
      : 'server'
  const [shown, setShown] = useState<{ engine: Engine; activeId: string }>({
    engine: activeEngine,
    activeId,
  })
  const [error, setError] = useState<string | null>(null)
  const [relayTesting, setRelayTesting] = useState(false)
  const [relayLatencyMs, setRelayLatencyMs] = useState<number | null>(null)
  if (shown.activeId !== activeId) {
    // The preset in use changed (here, by a finished download, or in another window).
    setShown({ engine: activeEngine, activeId })
  }
  const picked = shown.activeId === activeId ? shown.engine : activeEngine
  const engine: Engine = builtinUnavailable && picked === 'builtin' ? 'server' : picked

  const choose = (next: 'builtin' | 'server') => {
    setError(null)
    setShown({ engine: next, activeId })
    if (next === activeEngine) return
    const target =
      next === 'builtin' ? builtinPresetOf(service, config) : serverPresetsOf(service, config)[0]
    if (target) {
      selectPreset(service, target.id).catch((err) => setError(String(err)))
    }
  }

  const testActiveRelay = async () => {
    if (!active || relayTesting) return
    setError(null)
    setRelayTesting(true)
    try {
      const elapsed = await service.test(active, '')
      recordTestPassed(service.id, active)
      service.recordResult(true)
      setRelayLatencyMs(elapsed)
    } catch (err) {
      service.recordResult(false)
      setRelayLatencyMs(null)
      setError(String(err))
    } finally {
      setRelayTesting(false)
    }
  }

  const label = t(`${service.textNs}.engineLabel`)
  return (
    <div>
      <div className="mx-1 mb-[7px] flex flex-wrap items-end justify-between gap-2.5">
        <span className="group-label m-0">{label}</span>
        <LearnMoreLink url={service.guideUrl} />
      </div>
      <div role="radiogroup" aria-label={label} className="option-cards">
        {ENGINES.map((value) => {
          const unavailable = value === 'builtin' && builtinUnavailable
          return (
            <button
              key={value}
              type="button"
              role="radio"
              aria-checked={engine === value}
              disabled={unavailable}
              onClick={() => choose(value)}
              className="option-card"
            >
              <span className="option-card-title">
                {t(`${service.textNs}.engines.${value}.title`)}
              </span>
              <span className="option-card-detail">
                {unavailable
                  ? t('speech.notAvailable')
                  : t(`${service.textNs}.engines.${value}.detail`)}
              </span>
            </button>
          )
        })}
      </div>
      {error && <p className="m-0 mt-2 text-[12px] text-error">{error}</p>}
      {engine === 'relay' && active ? (
        <div
          data-testid="relay-speech-active"
          className="mt-4 space-y-2.5 rounded-xl border border-hairline bg-bg-secondary/45 p-3.5"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <p className="m-0 text-[13px] font-semibold">Relay Host · {active.name}</p>
              <p className="m-0 mt-0.5 text-[12px] text-text-secondary">
                {active.base_url} · <code title={active.model}>{active.model.slice(0, 12)}</code>
              </p>
            </div>
            <div
              className="flex items-center gap-1.5 text-[12px] text-text-secondary"
              role="status"
            >
              <span
                className="status-dot"
                data-state={active.verified_at ? 'ok' : 'off'}
                aria-hidden="true"
              />
              <span>
                {relayLatencyMs !== null
                  ? `Connected · ${formatTestTime(relayLatencyMs)}`
                  : active.verified_at
                    ? 'Ready'
                    : 'Not tested yet'}
              </span>
            </div>
          </div>
          <div className="flex flex-wrap gap-2">
            <button
              type="button"
              className="btn-secondary"
              disabled={relayTesting}
              onClick={() => void testActiveRelay()}
            >
              {relayTesting ? 'Testing…' : 'Test connection'}
            </button>
            <button type="button" className="btn-secondary" onClick={() => navigate('relay')}>
              Manage in Relay
            </button>
          </div>
        </div>
      ) : engine === 'builtin' ? (
        <BuiltinSettings service={service} />
      ) : (
        <ServerSettings service={service} />
      )}
    </div>
  )
}

/** Settings → Speech's engine choice (plan `two-tab-speech`). */
export function SpeechEngineChoice() {
  return <EngineChoice service={SPEECH_SERVICE} />
}

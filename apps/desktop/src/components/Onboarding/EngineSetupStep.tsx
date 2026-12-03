import { useId, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useAppStore } from '../../stores/appStore'
import { BuiltinSetupCard } from '../Speech/BuiltinSetupCard'
import { LearnMoreLink } from '../Speech/LearnMoreLink'
import { selectPreset } from '../Speech/saveSpeech'
import { ServerSettings } from '../Speech/ServerSettings'
import { activePresetOf, builtinPresetOf, type EngineService } from '../Speech/services'

const ENGINE_TABS = ['builtin', 'server'] as const
type EngineTab = (typeof ENGINE_TABS)[number] | 'relay'

export function EngineSetupStep({
  service,
  onSkip,
  relayPanel,
  relaySelected,
  relayApplying,
  onRelayTabChange,
}: {
  service: EngineService
  onSkip: () => void
  relayPanel?: ReactNode
  relaySelected?: boolean
  relayApplying?: boolean
  onRelayTabChange?: (useRelay: boolean) => Promise<void>
}) {
  const { t } = useTranslation()
  const id = useId()
  const active = useAppStore((state) => activePresetOf(service, state.config))
  const builtin = useAppStore((state) => builtinPresetOf(service, state.config))
  const usingRelay = service.id === 'speech' && active?.kind === 'relay'
  const usingServer = Boolean(active && !service.isBuiltin(active) && !usingRelay)
  const initialTab = relayPanel && relaySelected ? 'relay' : usingServer ? 'server' : 'builtin'
  const [chosenTab, setTab] = useState<EngineTab>(initialTab)
  const tab = chosenTab === 'relay' && !relayPanel ? 'builtin' : chosenTab
  const tabs: readonly EngineTab[] = relayPanel ? [...ENGINE_TABS, 'relay'] : ENGINE_TABS
  const [serverVisited, setServerVisited] = useState(initialTab === 'server')
  const [error, setError] = useState<string | null>(null)

  const showTab = (value: EngineTab) => {
    if (value === chosenTab || relayApplying) return
    setError(null)
    const activate = () => {
      setTab(value)
      if (value === 'server') setServerVisited(true)
    }
    if (onRelayTabChange || (value === 'builtin' && usingRelay && builtin)) {
      void (async () => {
        await onRelayTabChange?.(value === 'relay')
        if (value === 'builtin' && usingRelay && builtin) await selectPreset(service, builtin.id)
        activate()
      })().catch((problem) => setError(String(problem)))
    } else {
      activate()
    }
  }

  const useBuiltin = () => {
    if (!builtin) return
    setError(null)
    selectPreset(service, builtin.id).catch((err) => setError(String(err)))
  }

  const tabId = (value: EngineTab) => `${id}-${value}-tab`
  const panelId = (value: EngineTab) => `${id}-${value}-panel`

  return (
    <div className="onboarding-engine">
      <div
        role="tablist"
        aria-label={t(`${service.textNs}.engineLabel`)}
        className={`option-cards ${relayPanel ? 'onboarding-relay-engines' : ''}`}
        onKeyDown={(event) => {
          const { key, currentTarget } = event
          if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(key) || relayApplying) return
          event.preventDefault()
          const current = tabs.indexOf(tab)
          const next =
            key === 'Home'
              ? tabs[0]
              : key === 'End'
                ? tabs[tabs.length - 1]
                : tabs[(current + (key === 'ArrowLeft' ? -1 : 1) + tabs.length) % tabs.length]
          if (next) {
            showTab(next)
            currentTarget.querySelector<HTMLButtonElement>(`[data-engine="${next}"]`)?.focus()
          }
        }}
      >
        {tabs.map((value) => (
          <button
            key={value}
            type="button"
            role="tab"
            id={tabId(value)}
            data-engine={value}
            aria-selected={tab === value}
            aria-controls={panelId(value)}
            tabIndex={tab === value ? 0 : -1}
            disabled={relayApplying}
            onClick={() => showTab(value)}
            className="option-card"
          >
            <span className="option-card-title">
              {value === 'relay'
                ? 'Your devices through Relay'
                : t(`${service.textNs}.engines.${value}.title`)}
            </span>
          </button>
        ))}
      </div>
      <div className="min-h-0">
        <div
          role="tabpanel"
          tabIndex={0}
          className="onboarding-engine-panel"
          id={panelId('builtin')}
          aria-labelledby={tabId('builtin')}
          hidden={tab !== 'builtin'}
        >
          <BuiltinSetupCard
            service={service}
            onUse={usingServer || usingRelay ? useBuiltin : undefined}
          />
        </div>
        <div
          role="tabpanel"
          tabIndex={0}
          className="onboarding-engine-panel"
          id={panelId('server')}
          aria-labelledby={tabId('server')}
          hidden={tab !== 'server'}
        >
          {serverVisited && <ServerSettings service={service} onboarding />}
        </div>
        {relayPanel && tab === 'relay' && (
          <div
            role="tabpanel"
            tabIndex={0}
            className="onboarding-engine-panel"
            id={panelId('relay')}
            aria-labelledby={tabId('relay')}
          >
            {relayPanel}
          </div>
        )}
      </div>
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <LearnMoreLink url={service.guideUrl} />
        {error && (
          <p role="alert" className="m-0 text-[12px] text-error">
            {error}
          </p>
        )}
        {usingServer && active?.verified_at && (
          <p className="status-detail m-0" data-testid={`${service.textNs}-using-server`}>
            {t('speech.usingPreset', { name: active.name })}
          </p>
        )}
        <button
          type="button"
          onClick={onSkip}
          title={service.id === 'ai' ? t('ai.skipHint') : undefined}
          className="link-button link-button-muted ml-auto"
        >
          {t('onboarding.welcome.skipForNow')}
        </button>
      </div>
    </div>
  )
}

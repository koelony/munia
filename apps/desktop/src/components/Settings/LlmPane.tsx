import { useState, useEffect, useCallback, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { isBuiltinAi, useAppStore } from '../../stores/appStore'
import type { PolishStyle } from '../../stores/appStore'
import { activeAiPreset } from '../../lib/connectionStatus'
import { getLatestMappingCandidate, listCustomAppMappings } from '../../lib/tauri'
import type { CustomAppMappingView, MappingCandidateView } from '../../lib/tauri'
import { Group, Row } from '../ui/Group'
import { Toggle } from './shared/Toggle'
import { MoreHorizontal } from 'lucide-react'
import { EngineChoice } from '../Speech/SpeechEngineChoice'
import { AI_SERVICE } from '../Speech/services'
import { AppLogo } from '../AppLogo'
import { ContextAdaptationApps } from './ContextAdaptationApps'
import { AppStyleMappingDialog } from './AppStyleMappingDialog'
import { ModelPlacement } from './ModelPlacement'
import { useModelPlacement } from '../../hooks/useRelaySources'
import { ManageAppMappingsDialog } from './ManageAppMappingsDialog'

const POLISH_STYLES: PolishStyle[] = ['minimal', 'clean', 'structured', 'professional']
const STYLE_KEY: Record<PolishStyle, string> = {
  minimal: 'Minimal',
  clean: 'Clean',
  structured: 'Structured',
  professional: 'Professional',
}

/**
 * Settings → AI (plan `ai-polish-setup`): "AI polish uses" (Built-in or your server or API key,
 * with their details), then Polish (clean-up switch, style cards, match the app, the last app and
 * browser access) and a collapsed Advanced (selected text, custom instructions). The translation
 * languages moved to their own Settings → Translate pane (plan `settings-order`). With Built-in
 * AI in use, a Built-in AI group holds "Fast language switching" (plan `warm-builtin-ai`).
 */
export function LlmPane() {
  const placement = useModelPlacement()
  const config = useAppStore((s) => s.config)
  const updateConfig = useAppStore((s) => s.updateConfig)
  const lastContext = useAppStore((s) => s.lastContext)
  const { t } = useTranslation()

  const polishPromptLength = config.polish_custom_prompt.length
  const hasCustomPolishConfig = config.polish_custom_prompt.trim().length > 0

  const [polishAdvancedOpen, setPolishAdvancedOpen] = useState(hasCustomPolishConfig)
  const [mappingCandidate, setMappingCandidate] = useState<MappingCandidateView | null>(null)
  const [appMappings, setAppMappings] = useState<CustomAppMappingView[]>([])
  const [appStyleMenuOpen, setAppStyleMenuOpen] = useState(false)
  const [appStyleDialogOpen, setAppStyleDialogOpen] = useState(false)
  const [manageMappingsOpen, setManageMappingsOpen] = useState(false)
  const [editingMapping, setEditingMapping] = useState<CustomAppMappingView | null>(null)
  const appStyleMenuButtonRef = useRef<HTMLButtonElement>(null)
  const showBrowserAccessHint = Boolean(
    config.polish_enabled &&
    config.context_adaptation_enabled &&
    lastContext?.profileId === 'general.browser' &&
    lastContext.browserAccessStatus === 'needs_permission',
  )

  const refreshAppMappings = useCallback(async () => {
    const [candidate, mappings] = await Promise.all([
      getLatestMappingCandidate(),
      listCustomAppMappings(),
    ])
    setMappingCandidate(candidate)
    setAppMappings(mappings)
  }, [])

  useEffect(() => {
    if (!lastContext) {
      setMappingCandidate(null)
      setAppMappings([])
      return
    }
    let cancelled = false
    Promise.all([getLatestMappingCandidate(), listCustomAppMappings()])
      .then(([candidate, mappings]) => {
        if (cancelled) return
        setMappingCandidate(candidate)
        setAppMappings(mappings)
      })
      .catch(() => {
        if (cancelled) return
        setMappingCandidate(null)
        setAppMappings([])
      })
    return () => {
      cancelled = true
    }
  }, [lastContext])

  const closeAppStyleMenu = useCallback((restoreFocus = false) => {
    setAppStyleMenuOpen(false)
    if (restoreFocus) requestAnimationFrame(() => appStyleMenuButtonRef.current?.focus())
  }, [])

  useEffect(() => {
    if (!appStyleMenuOpen) return
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return
      event.preventDefault()
      closeAppStyleMenu(true)
    }
    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [appStyleMenuOpen, closeAppStyleMenu])

  useEffect(() => {
    if (hasCustomPolishConfig) setPolishAdvancedOpen(true)
  }, [hasCustomPolishConfig])

  return (
    <div>
      <ModelPlacement placement={placement} model="polish" />
      <fieldset
        disabled={placement.hosting}
        className={
          placement.choose || placement.hosting || placement.remote
            ? '[&>section:first-child]:mt-[22px]'
            : ''
        }
      >
        {!placement.remote && !placement.hosting && (
          <div className="mt-[22px] first:mt-0">
            <EngineChoice service={AI_SERVICE} />
          </div>
        )}

        {!placement.remote && !placement.hosting && isBuiltinAi(activeAiPreset(config)) && (
          <Group label={t('settings.groupBuiltinAi')}>
            <Row
              label={t('settings.fastLanguageSwitching')}
              help={t('settings.fastLanguageSwitchingHelp')}
            >
              <Toggle
                checked={config.builtin_ai_language_slots}
                onChange={(checked) => updateConfig({ builtin_ai_language_slots: checked })}
                label={t('settings.fastLanguageSwitching')}
                hideLabel
              />
            </Row>
          </Group>
        )}

        <Group label={t('settings.groupPolish')}>
          <Row label={t('settings.enableAiPolish')} help={t('settings.enableAiPolishHelp')}>
            <Toggle
              checked={config.polish_enabled}
              onChange={(checked) => updateConfig({ polish_enabled: checked })}
              label={t('settings.enableAiPolish')}
              hideLabel
            />
          </Row>

          {config.polish_enabled && (
            <Row label={t('settings.polishStyle')} layout="stacked">
              <div
                role="radiogroup"
                aria-label={t('settings.polishStyle')}
                className="option-cards option-cards-four w-full"
              >
                {POLISH_STYLES.map((style) => (
                  <button
                    key={style}
                    type="button"
                    role="radio"
                    aria-checked={config.polish_style === style}
                    onClick={() => updateConfig({ polish_style: style })}
                    className="option-card"
                  >
                    <span className="option-card-title">
                      {t(`settings.polishStyle${STYLE_KEY[style]}`)}
                    </span>
                    <span className="option-card-detail">
                      {t(`settings.polishStyle${STYLE_KEY[style]}Detail`)}
                    </span>
                  </button>
                ))}
              </div>
            </Row>
          )}

          <Row
            label={t('settings.contextAdaptation')}
            help={
              <>
                <span className="block">{t('settings.contextAdaptationHelp')}</span>
                <ContextAdaptationApps
                  disabled={!config.polish_enabled || !config.context_adaptation_enabled}
                />
                {appMappings.length > 0 && (
                  <button
                    type="button"
                    onClick={() => setManageMappingsOpen(true)}
                    className="link-button mt-1"
                  >
                    {t('settings.manageAppMappings')}
                  </button>
                )}
              </>
            }
          >
            <Toggle
              checked={config.context_adaptation_enabled}
              disabled={!config.polish_enabled}
              onChange={(checked) => updateConfig({ context_adaptation_enabled: checked })}
              label={t('settings.contextAdaptation')}
              hideLabel
            />
          </Row>

          {lastContext && (
            <Row
              label={t('settings.lastDictationContext')}
              help={
                showBrowserAccessHint ? (
                  <span className="text-warning">{t('settings.browserAccessHint')}</span>
                ) : undefined
              }
            >
              <span className="flex min-w-0 items-center gap-1.5 text-[12px] text-text-secondary">
                <AppLogo iconKey={lastContext.iconKey} family={lastContext.family} />
                <span className="min-w-0 truncate">{lastContext.appLabel}</span>
              </span>
              {(mappingCandidate || appMappings.length > 0) && (
                <div className="relative flex-none">
                  <button
                    ref={appStyleMenuButtonRef}
                    type="button"
                    aria-label={t('settings.appStyleMenu')}
                    title={t('settings.appStyleMenu')}
                    aria-expanded={appStyleMenuOpen}
                    onClick={() => setAppStyleMenuOpen((open) => !open)}
                    className="btn-icon"
                  >
                    <MoreHorizontal size={15} />
                  </button>
                  {appStyleMenuOpen && (
                    <>
                      <div className="fixed inset-0 z-30" onClick={() => closeAppStyleMenu(true)} />
                      <div className="menu absolute right-0 top-8 z-40 min-w-[210px] py-1">
                        {mappingCandidate && (
                          <button
                            type="button"
                            onClick={() => {
                              closeAppStyleMenu()
                              setEditingMapping(null)
                              setAppStyleDialogOpen(true)
                            }}
                            className="menu-item"
                          >
                            {t('settings.useDifferentWritingStyle')}
                          </button>
                        )}
                        {appMappings.length > 0 && (
                          <button
                            type="button"
                            onClick={() => {
                              closeAppStyleMenu()
                              setManageMappingsOpen(true)
                            }}
                            className="menu-item"
                          >
                            {t('settings.manageAppMappings')}
                          </button>
                        )}
                      </div>
                    </>
                  )}
                </div>
              )}
            </Row>
          )}
        </Group>

        <div className="mx-1 mt-4">
          <button
            type="button"
            aria-expanded={polishAdvancedOpen}
            onClick={() => setPolishAdvancedOpen((open) => !open)}
            className="disclosure"
          >
            {t('settings.groupAdvanced')}
          </button>
        </div>
        {polishAdvancedOpen && (
          <Group flush className="mt-2">
            {config.polish_enabled && (
              <Row label={t('settings.cursorContext')} help={t('settings.cursorContextDesc')}>
                <Toggle
                  checked={config.cursor_context_enabled}
                  onChange={(checked) => updateConfig({ cursor_context_enabled: checked })}
                  label={t('settings.cursorContext')}
                  hideLabel
                />
              </Row>
            )}

            {config.polish_enabled && (
              <Row
                label={t('settings.customPolishInstructions')}
                help={t('settings.customPolishInstructionsCount', { count: polishPromptLength })}
                layout="stacked"
              >
                <textarea
                  aria-label={t('settings.customPolishInstructions')}
                  value={config.polish_custom_prompt}
                  onChange={(e) => updateConfig({ polish_custom_prompt: e.target.value })}
                  maxLength={2000}
                  rows={4}
                  placeholder={t('settings.customPolishInstructionsPlaceholder')}
                  className="field w-full resize-y"
                />
              </Row>
            )}
          </Group>
        )}

        {appStyleDialogOpen && lastContext && (
          <AppStyleMappingDialog
            candidate={editingMapping ? null : mappingCandidate}
            mapping={editingMapping}
            context={lastContext}
            config={config}
            onCancel={() => {
              setAppStyleDialogOpen(false)
              setEditingMapping(null)
            }}
            onSaved={async () => {
              await refreshAppMappings()
              setAppStyleDialogOpen(false)
              setEditingMapping(null)
            }}
          />
        )}

        {manageMappingsOpen && (
          <ManageAppMappingsDialog
            mappings={appMappings}
            onCancel={() => setManageMappingsOpen(false)}
            onChanged={refreshAppMappings}
            onEdit={(mapping) => {
              setManageMappingsOpen(false)
              setEditingMapping(mapping)
              setAppStyleDialogOpen(true)
            }}
          />
        )}
      </fieldset>
    </div>
  )
}

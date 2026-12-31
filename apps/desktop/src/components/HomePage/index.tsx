import { useRelayHostStatus, useRemoteModels } from '../../hooks/useRelaySources'
import { HomeFinch } from './HomeScenery'
import { useId, useState } from 'react'
import {
  ChevronLeft,
  AudioLines,
  ChevronRight,
  Globe,
  Mic,
  MessageSquare,
  Sparkles,
  type LucideIcon,
} from 'lucide-react'
import { useTranslation } from 'react-i18next'
import {
  bindingKeyNames,
  defaultHoldShortcuts,
  findActivePreset,
  isMacPlatform,
  isWindowsPlatform,
  useAppStore,
  type HoldShortcut,
  type ShortcutBinding,
} from '../../stores/appStore'
import { settingsPaneHash } from '../../lib/router'
import { WHATS_NEW } from '../../lib/whatsNew'
import { PageFrame } from '../PageFrame'
import { Group } from '../ui/Group'
import { KeyCaps } from '../ui/KeyCap'
import { startShortcutTour, useShortcutTourAvailable } from '../../lib/shortcutTour'
import { FinishSetup } from './FinishSetup'
import { LanguageSetupCard } from './LanguageSetupCard'
import { UpdateBar } from './UpdateBar'
import { SpeedBoard } from './SpeedBoard'
import { tp } from '../../lib/platformText'

type SettingsPane = 'general' | 'stt' | 'llm'

function openSettings(pane: SettingsPane) {
  window.location.hash = settingsPaneHash(pane)
}

/** A binding drawn as key caps: one `<kbd>` per key, in display order. */
function BindingCaps({ binding }: { binding: ShortcutBinding | null }) {
  const { t } = useTranslation()
  if (!binding) {
    return <span className="text-[12px] text-text-tertiary">{t('home.notSet')}</span>
  }
  return (
    <span className="flex flex-none flex-wrap items-center gap-1">
      <KeyCaps keys={bindingKeyNames(binding)} />
    </span>
  )
}

interface ShortcutTile {
  id: string
  name: string
  binding: ShortcutBinding | null
}

interface ShortcutItem extends ShortcutTile {
  description: string
}

/** Tile icon and its per-feature colour token (icon only; the tile itself stays neutral). */
const TILE_LOOK: Record<string, { icon: LucideIcon; color: string }> = {
  dictate: { icon: Mic, color: 'var(--color-feature-dictate)' },
  translate: { icon: Globe, color: 'var(--color-feature-translate)' },
  hold: { icon: AudioLines, color: 'var(--color-success)' },
  ask: { icon: MessageSquare, color: 'var(--color-feature-ask)' },
}

/** Hold to talk's keys on one line. A small star on the corner marks the key that polishes. */
function HoldTileKeys({ slots: [plain, polished] }: { slots: [HoldShortcut, HoldShortcut] }) {
  const { t } = useTranslation()
  if (!plain.binding && !polished.binding) {
    return (
      <span className="flex items-center gap-1.5">
        <span className="btn-accent !py-[2px] !text-[12px]">{t('home.setup.setUp')}</span>
        <span className="badge">{t('home.hold.new')}</span>
      </span>
    )
  }
  return (
    // The tile's own tooltip names the keys, so the caps' native titles stay out of its way.
    <span className="pointer-events-none flex items-center gap-2.5">
      {plain.binding && <BindingCaps binding={plain.binding} />}
      {plain.binding && polished.binding && (
        <span className="h-4 w-px flex-none bg-border" aria-hidden="true" />
      )}
      {polished.binding && (
        <span className="relative" data-testid="hold-polished-key">
          <BindingCaps binding={polished.binding} />
          <Sparkles size={11} className="tile-star" aria-hidden="true" />
        </span>
      )}
    </span>
  )
}

/** Shown while the pointer or the keyboard focus is on the tile: what each key does. */
function HoldTileTooltip({
  id,
  slots: [plain, polished],
}: {
  id: string
  slots: [HoldShortcut, HoldShortcut]
}) {
  const { t } = useTranslation()
  return (
    <div role="tooltip" id={id} className="tile-tooltip">
      {plain.binding && (
        <>
          <BindingCaps binding={plain.binding} />
          <span>
            <strong>{t('hold.plain')}</strong>
            {t('hold.plainHelp')}
          </span>
        </>
      )}
      {polished.binding && (
        <>
          <span className="relative justify-self-start">
            <BindingCaps binding={polished.binding} />
            <Sparkles size={11} className="tile-star" aria-hidden="true" />
          </span>
          <span>
            <strong>{t('hold.polished')}</strong>
            {t('hold.polishedHelp')}
          </span>
        </>
      )}
    </div>
  )
}

function ShortcutTiles() {
  const { t } = useTranslation()
  const hotkeys = useAppStore((s) => s.config.hotkeys)

  // Plan `home-refresh`: a tile is only the icon, the name and the keys; what each shortcut does
  // is explained in Settings → General.
  const tiles: ShortcutTile[] = [
    {
      id: 'dictate',
      name: t('home.shortcuts.dictate'),
      binding: hotkeys.dictationBindings?.[0] ?? hotkeys.dictation ?? null,
    },
    {
      id: 'translate',
      name: t('home.shortcuts.translate'),
      binding: hotkeys.translateBindings?.[0] ?? hotkeys.translate ?? null,
    },
    {
      id: 'ask',
      name: t('home.shortcuts.ask'),
      binding: hotkeys.askBindings?.[0] ?? hotkeys.ask ?? null,
    },
  ]

  const canHold = isMacPlatform() || isWindowsPlatform()
  const holdSlots = hotkeys.holdShortcuts ?? defaultHoldShortcuts()
  const holdSet = holdSlots.some((slot) => slot.binding)
  const holdTooltip = useId()
  if (canHold) tiles.splice(1, 0, { id: 'hold', name: t('hold.title'), binding: null })

  // Secondary features appear only when the user has bound them.
  const extras: ShortcutItem[] = []
  if (hotkeys.editSelection) {
    extras.push({
      id: 'editSelection',
      name: t('home.shortcuts.editSelection'),
      description: t('home.shortcuts.editSelectionDesc'),
      binding: hotkeys.editSelection,
    })
  }
  if (hotkeys.switchScene) {
    extras.push({
      id: 'switchScene',
      name: t('home.shortcuts.switchScene'),
      description: t('home.shortcuts.switchSceneDesc'),
      binding: hotkeys.switchScene,
    })
  }
  if (hotkeys.openApp) {
    extras.push({
      id: 'openApp',
      name: t('home.shortcuts.openApp'),
      description: t('home.shortcuts.openAppDesc'),
      binding: hotkeys.openApp,
    })
  }

  return (
    <section aria-label={t('home.shortcuts.title')}>
      <div
        className={`grid gap-2.5 ${canHold ? 'grid-cols-2 min-[860px]:grid-cols-4' : 'grid-cols-3'}`}
      >
        {tiles.map((tile) => {
          const look = TILE_LOOK[tile.id]
          const Icon = look.icon
          const button = (
            <button
              key={tile.id}
              type="button"
              data-testid={`shortcut-row-${tile.id}`}
              onClick={() =>
                tile.id === 'hold'
                  ? useAppStore.getState().startHoldSetup()
                  : openSettings('general')
              }
              className="tile"
              aria-describedby={tile.id === 'hold' && holdSet ? holdTooltip : undefined}
              style={{ '--tile-color': look.color } as React.CSSProperties}
            >
              <span className="flex min-w-0 items-center gap-2">
                <span className="tile-icon flex-none" aria-hidden="true">
                  <Icon size={15} strokeWidth={2} />
                </span>
                <span className="truncate text-[13.5px] font-semibold" title={tile.name}>
                  {tile.name}
                </span>
              </span>
              {tile.id === 'hold' ? (
                <HoldTileKeys slots={holdSlots} />
              ) : (
                <BindingCaps binding={tile.binding} />
              )}
            </button>
          )
          if (tile.id !== 'hold' || !holdSet) return button
          return (
            <div key={tile.id} className="tile-with-tooltip">
              {button}
              <HoldTileTooltip id={holdTooltip} slots={holdSlots} />
            </div>
          )
        })}
      </div>

      {extras.length > 0 && (
        <div className="row-group mt-2.5">
          {extras.map((row) => (
            <button
              key={row.id}
              type="button"
              data-testid={`shortcut-row-${row.id}`}
              onClick={() => openSettings('general')}
              className="row w-full cursor-pointer border-none bg-transparent text-left"
            >
              <span className="row-label">
                <span>{row.name}</span>
                <span className="row-help truncate">{row.description}</span>
              </span>
              <BindingCaps binding={row.binding} />
            </button>
          ))}
        </div>
      )}
    </section>
  )
}

function SetupGroup() {
  const { t } = useTranslation()
  const config = useAppStore((s) => s.config)
  const speechPreset = findActivePreset(config.speech_presets ?? [], config.active_speech_preset_id)
  const aiPreset = findActivePreset(config.ai_presets ?? [], config.active_ai_preset_id)
  const describePreset = (preset?: { name: string; model: string }) =>
    preset ? `${preset.name} · ${preset.model}` : '—'

  const rows: { id: string; label: string; value: string; pane: SettingsPane }[] = [
    {
      id: 'microphone',
      label: t('home.microphone'),
      value: config.input_device || t('mic.systemDefault'),
      pane: 'general',
    },
    {
      id: 'speech',
      label: t('home.sttProvider'),
      value: describePreset(speechPreset),
      pane: 'stt',
    },
    { id: 'ai', label: t('home.llmProvider'), value: describePreset(aiPreset), pane: 'llm' },
    {
      id: 'polish',
      label: t('home.aiPolish'),
      value: config.polish_enabled ? t('home.enabled') : t('home.disabled'),
      pane: 'llm',
    },
    {
      id: 'output',
      label: t('home.outputMode'),
      value:
        config.output_mode === 'clipboard'
          ? t('settings.clipboardPaste')
          : t('settings.keyboardSimulation'),
      pane: 'general',
    },
  ]

  return (
    <Group label={t('home.currentConfig')} flush className="min-w-0">
      {rows.map((row) => (
        <button
          key={row.id}
          type="button"
          data-testid={`config-row-${row.id}`}
          onClick={() => openSettings(row.pane)}
          title={row.value}
          className="row w-full cursor-pointer flex-nowrap border-none bg-transparent text-left"
        >
          <span className="flex-none text-[13px] text-text-primary">{row.label}</span>
          <span className="flex min-w-0 flex-1 items-center justify-end gap-1">
            <span className="mono-value min-w-0 truncate text-right">{row.value}</span>
            <ChevronRight size={12} className="flex-none text-text-tertiary" />
          </span>
        </button>
      ))}
    </Group>
  )
}

/** What's New, one release at a time: the newest first, with arrows to older releases. */
function WhatsNew() {
  const { t } = useTranslation()
  const [page, setPage] = useState(0)
  const entry = WHATS_NEW[page]
  if (!entry) return null
  const actions =
    WHATS_NEW.length > 1 ? (
      <>
        <button
          type="button"
          className="btn-icon h-[22px] w-[22px]"
          onClick={() => setPage(page - 1)}
          disabled={page === 0}
          aria-label={t('home.whatsNewNewer')}
          title={t('home.whatsNewNewer')}
        >
          <ChevronLeft size={13} aria-hidden="true" />
        </button>
        <span className="mono-value text-[11px] text-text-tertiary" aria-live="polite">
          {t('home.whatsNewPage', { page: page + 1, total: WHATS_NEW.length })}
        </span>
        <button
          type="button"
          className="btn-icon h-[22px] w-[22px]"
          onClick={() => setPage(page + 1)}
          disabled={page === WHATS_NEW.length - 1}
          aria-label={t('home.whatsNewOlder')}
          title={t('home.whatsNewOlder')}
        >
          <ChevronRight size={13} aria-hidden="true" />
        </button>
      </>
    ) : undefined
  return (
    <Group label={t('home.whatsNew')} actions={actions} flush className="min-w-0">
      <article key={entry.version} aria-label={`v${entry.version}`} className="px-3.5 py-2.5">
        <h4 className="m-0 text-[12.5px] font-semibold text-text-primary">{entry.version}</h4>
        <ul className="mt-1.5 mb-0 list-disc space-y-1 pl-4 text-[12.5px] leading-snug text-text-secondary">
          {entry.changeKeys.map((key) => (
            <li key={key}>{tp(t, `whatsNew.${key}`)}</li>
          ))}
        </ul>
      </article>
    </Group>
  )
}

/** A quiet link to the shortcut tour, shown until the tour is done (once both services work). */
function TourLink() {
  const { t } = useTranslation()
  const available = useShortcutTourAvailable()
  if (!available) return null
  return (
    <div className="mt-2 text-right">
      <button
        type="button"
        onClick={startShortcutTour}
        className="cursor-pointer border-none bg-transparent p-0 text-[12px] text-accent hover:underline"
      >
        {t('home.takeTour')}
      </button>
    </div>
  )
}

export function HomePage() {
  const hosting = useRelayHostStatus()?.running
  const remote = useRemoteModels()
  const { t } = useTranslation()

  return (
    <PageFrame
      title={
        <div className="flex items-center justify-between gap-3">
          <h1 className="page-title text-[26px] text-balance">{t('home.headline')}</h1>
          <HomeFinch />
        </div>
      }
      subtitle={t('home.subtitle')}
    >
      <UpdateBar />
      {!hosting && !remote && (
        <>
          <FinishSetup />
          <LanguageSetupCard />
        </>
      )}
      <ShortcutTiles />
      <TourLink />
      <div className="mt-[22px]">
        <SpeedBoard />
      </div>
      <div className="mt-[22px] grid grid-cols-[minmax(0,1.1fr)_minmax(0,1fr)] items-start gap-3">
        <SetupGroup />
        <WhatsNew />
      </div>
    </PageFrame>
  )
}

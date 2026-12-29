import { DictionarySyncProvider } from '../DictionaryPage/DictionarySync'
import { cloudIntegrationEnabled } from '../../lib/cloudIntegration'
import {
  useRefreshRemoteModels,
  useRelayHostStatus,
  useRemoteModels,
} from '../../hooks/useRelaySources'
import { accountRpc, type AccountProfile } from '../../lib/cloudAccount'
import { onRelayPairingChanged } from '../../lib/relay'
import { useEffect } from 'react'
import { Home, Settings, BookOpen, Radio, Info, CircleUserRound } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import { useRoute, type Route } from '../../lib/router'
import { useAppStore } from '../../stores/appStore'
import { modelNotResponding, type RelayModel } from '../../lib/relayUi'
import {
  activeAiPreset,
  activeSpeechPreset,
  endpointState,
  searchState,
  type EndpointState,
} from '../../lib/connectionStatus'
import { MuniaMark } from '../../brand/KoelArtwork'
import { HomeScenery } from '../HomePage/HomeScenery'
import { MeetingNav } from '../Meeting'
import { MainWindowChrome } from '../MainWindowChrome'
import { AccessibilityBanner } from './AccessibilityBanner'

interface NavItem {
  id: Route
  labelKey: string
  icon: typeof Home
}

const baseNavItems: NavItem[] = [
  { id: 'home', labelKey: 'nav.home', icon: Home },
  { id: 'settings', labelKey: 'nav.settings', icon: Settings },
  { id: 'dictionary', labelKey: 'nav.dictionary', icon: BookOpen },
]

/** Pinned to the bottom of the sidebar, apart from the main tabs. */
const bottomNavItem: NavItem = { id: 'about', labelKey: 'nav.about', icon: Info }

const relayNavItem: NavItem = { id: 'relay', labelKey: 'nav.relay', icon: Radio }
const accountNavItem: NavItem = { id: 'account', labelKey: 'nav.account', icon: CircleUserRound }

interface Props {
  children: React.ReactNode
}

function NavButton({
  item,
  active,
  onSelect,
  notice,
}: {
  item: NavItem
  notice?: string
  active: boolean
  onSelect: (id: Route) => void
}) {
  const { t } = useTranslation()
  const { id, labelKey, icon: Icon } = item
  const label = t(labelKey)
  return (
    <button
      type="button"
      onClick={() => onSelect(id)}
      aria-label={notice ? label + ' · ' + notice : label}
      title={notice}
      aria-current={active ? 'page' : undefined}
      className="nav-item"
    >
      <Icon size={15} strokeWidth={2} />
      {label}
      {notice && <span className="status-dot ms-auto" data-state="error" aria-hidden="true" />}
    </button>
  )
}

function StatusLine({ label, state }: { label: string; state: EndpointState }) {
  const { t } = useTranslation()
  const stateText = t(`status.${state}`)
  return (
    <div className="flex min-w-0 items-center gap-[7px]" title={`${label} — ${stateText}`}>
      <span className="status-dot" data-state={state} aria-hidden="true" />
      <span className="truncate">{label}</span>
      <span className="sr-only">{stateText}</span>
    </div>
  )
}

/** Plan `searxng-setup`: "Built-in", your SearXNG's host, or "Off". */
function searchName(
  search: { provider: string; base_url: string } | undefined,
  t: (key: string) => string,
): string {
  if (!search || search.provider === 'none') return t('status.off')
  if (search.provider === 'builtin') return t('webSearch.builtin')
  try {
    return new URL(search.base_url).host || search.base_url
  } catch {
    return search.base_url || t('status.off')
  }
}

/**
 * Speech, AI and web search status: the active preset names, with a green dot after a working
 * Test or run, a red dot after a failure, and a grey dot until either has happened (or, for
 * search, while it is off).
 */
function ConnectionStatus() {
  const { t } = useTranslation()
  const config = useAppStore((s) => s.config)
  const speechHealth = useAppStore((s) => s.speechHealth)
  const aiHealth = useAppStore((s) => s.aiHealth)
  const searchHealth = useAppStore((s) => s.searchHealth)
  const speech = activeSpeechPreset(config)
  const ai = activeAiPreset(config)
  const remote = useRemoteModels()
  const host = useRelayHostStatus()
  const hostedModels = host?.running ? host.models : null
  const remoteLabel = (model: RelayModel) =>
    remote?.models?.[model] ?? (remote?.offline ? t('relayClient.offline') : t('status.off'))
  const modelState = (model: RelayModel, localState: EndpointState): EndpointState => {
    if (modelNotResponding(remote ? remote.models : hostedModels, model)) return 'error'
    if (!remote) return localState
    return remote.offline ? 'error' : remote.models?.[model] ? 'ok' : 'off'
  }

  return (
    <div
      role="group"
      aria-label={t('status.label')}
      data-testid="connection-status"
      className="mx-1 mt-2 mb-1.5 flex flex-col gap-1.5 border-t border-hairline px-1.5 pt-2.5 pb-1 text-[11.5px] text-text-secondary"
    >
      <StatusLine
        label={`${t('status.speech')} · ${remote ? remoteLabel('speech') : speech.name || t('presets.unnamed')}`}
        state={modelState('speech', endpointState(speechHealth, speech.id))}
      />
      <StatusLine
        label={`${t('status.ai')} · ${remote ? remoteLabel('polish') : ai.name || t('presets.unnamed')}`}
        state={modelState('polish', endpointState(aiHealth, ai.id))}
      />
      <StatusLine
        label={`${t('status.search')} · ${remote ? remoteLabel('search') : searchName(config.web_search, t)}`}
        state={modelState('search', searchState(config, searchHealth))}
      />
    </div>
  )
}

export function MainLayout({ children }: Props) {
  useRefreshRemoteModels()
  const { route, navigate } = useRoute()
  const accountDev = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.accountDev,
  )
  const accountWarning = useAppStore((s) => s.accountWarning)
  useEffect(() => {
    if (!accountDev) return
    let active = true
    let sessionRequested: string | null = null
    let pending = false
    async function poll() {
      if (pending) return
      const user = localStorage.getItem('account-user')
      if (!user) {
        sessionRequested = null
        if (active) {
          useAppStore.setState({ accountWarning: null, accountUsage: null, accountProfile: null })
        }
        return
      }
      pending = true
      try {
        // Status reads native state. GetSession is the only Worker call in this effect.
        const status = await accountRpc<{ warning: string | null }>('status')
        if (!active) return
        if (status.warning) {
          useAppStore.setState({ accountWarning: status.warning })
          return
        }
        const current = useAppStore.getState()
        if (current.accountWarning === 'Sign in again') return
        if (sessionRequested === user || current.accountProfile?.username === user) {
          if (current.accountWarning === 'Offline') useAppStore.setState({ accountWarning: null })
          return
        }
        sessionRequested = user
        const profile = await accountRpc<AccountProfile>('session')
        if (active && localStorage.getItem('account-user') === user) {
          useAppStore.setState({
            accountWarning: null,
            accountProfile: profile?.username === user ? profile : null,
          })
        }
      } catch (error) {
        if (active) {
          if (/401|Sign in again/.test(String(error)))
            useAppStore.setState({ accountWarning: 'Sign in again' })
          else if (!/credential access/i.test(String(error)))
            useAppStore.setState({ accountWarning: 'Offline' })
        }
      } finally {
        pending = false
      }
    }
    void poll()
    const subscription = onRelayPairingChanged(poll).catch(() => undefined)
    const timer = setInterval(poll, 30_000)
    return () => {
      active = false
      clearInterval(timer)
      void subscription.then((unlisten) => unlisten?.())
    }
  }, [accountDev])
  const relayAvailable = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.relayDev,
  )
  const cloudPage = (route === 'relay' && relayAvailable) || (route === 'account' && accountDev)
  const { t } = useTranslation()

  return (
    <div className="app-window flex h-full w-full">
      <MainWindowChrome />

      <aside className="sidebar flex w-[208px] shrink-0 flex-col px-2.5 pt-11 pb-3">
        {/* The Munia mark sits beside the product name. */}
        <div
          className="flex items-center gap-[9px] px-2 pb-4 font-display text-[18px] font-bold tracking-[-0.01em]"
          data-testid="sidebar-brand"
        >
          <MuniaMark size={28} />
          {t('app.name')}
        </div>

        <nav className="flex flex-col gap-0.5" aria-label={t('nav.mainNavigation')}>
          {baseNavItems.map((item) => (
            <NavButton key={item.id} item={item} active={route === item.id} onSelect={navigate} />
          ))}
          <MeetingNav />
          {relayAvailable && (
            <NavButton item={relayNavItem} active={route === 'relay'} onSelect={navigate} />
          )}
          {accountDev && (
            <NavButton
              item={accountNavItem}
              active={route === 'account'}
              notice={accountWarning === 'Sign in again' ? accountWarning : undefined}
              onSelect={navigate}
            />
          )}
        </nav>

        <div className="flex-1" />
        <ConnectionStatus />
        <NavButton item={bottomNavItem} active={route === bottomNavItem.id} onSelect={navigate} />
      </aside>

      <main
        className={`content-surface flex min-w-0 flex-1 flex-col ${cloudPage ? 'cloud-content' : ''}`}
      >
        {/* Keeps page content below the drag strip. */}
        <div className="h-7 flex-none" aria-hidden="true" />
        {!cloudPage && <AccessibilityBanner />}
        <div className="relative isolate min-h-0 flex-1">
          {route !== 'about' && !cloudPage && <HomeScenery />}
          <DictionarySyncProvider open={route === 'dictionary'}>{children}</DictionarySyncProvider>
        </div>
      </main>
    </div>
  )
}

import { lazy, Suspense, useEffect, useState } from 'react'
import i18n from './i18n'
import { setSiMode } from './i18n/siMode'
import { useTauriEvents } from './hooks/useTauriEvents'
import { useTheme } from './hooks/useTheme'
import { useWindowShown } from './hooks/useWindowShown'
import { useAppStore } from './stores/appStore'
import { useRoute } from './lib/router'
import {
  loadOnboardingCompleted,
  getConfig,
  getDictionary,
  getCorrectionRules,
  checkAccessibilityPermission,
  getPlatformCapabilities,
  getHotkeyRegistrationError,
} from './lib/tauri'
import { Capsule } from './components/Capsule'
import { Onboarding } from './components/Onboarding'
import type { MockRelayHosts } from './components/Onboarding/useOnboardingRelay'
import { MeetingProvider } from './components/Meeting'
import { MainLayout } from './components/MainLayout'
import { HomePage } from './components/HomePage'
import { AskPanel } from './components/AskPanel'
import { ToastContainer } from './components/Toast'
import { ShortcutTourPrompt } from './components/ShortcutTourPrompt'

const Settings = lazy(() =>
  import('./components/Settings').then(({ Settings }) => ({ default: Settings })),
)

const DictionaryPage = lazy(() =>
  import('./components/DictionaryPage').then(({ DictionaryPage }) => ({ default: DictionaryPage })),
)

const MeetingPage = lazy(() => import('./components/Meeting/MeetingPage'))

const AboutPage = lazy(() =>
  import('./components/AboutPage').then(({ AboutPage }) => ({ default: AboutPage })),
)

// Keep the dedicated Cloud and Relay page chunks out of the standard build.
const cloudIntegration = import.meta.env.MUNIA_CLOUD_INTEGRATION === 'true'
const RelayPage = cloudIntegration
  ? lazy(() => import('./components/RelayPage').then(({ RelayPage }) => ({ default: RelayPage })))
  : () => null

const AccountPage = cloudIntegration
  ? lazy(() =>
      import('./components/AccountPage').then(({ AccountPage }) => ({ default: AccountPage })),
    )
  : () => null

const RelayPairing = cloudIntegration
  ? lazy(() =>
      import('./components/RelayPairing').then(({ RelayPairing }) => ({ default: RelayPairing })),
    )
  : () => null

function CapsuleApp() {
  useTauriEvents('capsule')
  useTheme()

  const setConfig = useAppStore((s) => s.setConfig)

  useEffect(() => {
    // Load config so the capsule knows the translation languages and recording limits
    getConfig()
      .then((config) => {
        setConfig(config)
        setSiMode(config.si_mode ?? false)
        // Restore UI language from config
        if (config.ui_language && config.ui_language !== i18n.language) {
          i18n.changeLanguage(config.ui_language)
          localStorage.setItem('ui_language', config.ui_language)
        }
      })
      .catch((e) => {
        console.error('Failed to load config in capsule:', e)
      })
  }, [setConfig])

  // Window show is handled by useCapsuleResize (setSize → setPosition → show),
  // which works on both Windows and macOS. The previous rAF-based show approach
  // failed on macOS because WKWebView pauses requestAnimationFrame in hidden windows.
  return <Capsule />
}

function AskApp() {
  useTheme()
  const setConfig = useAppStore((s) => s.setConfig)

  useEffect(() => {
    getConfig()
      .then((config) => {
        setConfig(config)
        setSiMode(config.si_mode ?? false)
        if (config.ui_language && config.ui_language !== i18n.language) {
          i18n.changeLanguage(config.ui_language)
          localStorage.setItem('ui_language', config.ui_language)
        }
      })
      .catch((e) => {
        console.error('Failed to load config in Ask app:', e)
      })
  }, [setConfig])

  return (
    <>
      <AskPanel />
      <ToastContainer />
    </>
  )
}

function MainApp() {
  useTauriEvents()
  useTheme()
  useWindowShown()

  const onboardingCompleted = useAppStore((s) => s.onboardingCompleted)
  const setOnboardingCompleted = useAppStore((s) => s.setOnboardingCompleted)
  const setConfig = useAppStore((s) => s.setConfig)
  const setSavedConfig = useAppStore((s) => s.setSavedConfig)
  const setDictionary = useAppStore((s) => s.setDictionary)
  const setCorrectionRules = useAppStore((s) => s.setCorrectionRules)
  const setAccessibilityTrusted = useAppStore((s) => s.setAccessibilityTrusted)
  const setPlatformCapabilities = useAppStore((s) => s.setPlatformCapabilities)
  const relayAvailable = useAppStore((s) => cloudIntegration && s.platformCapabilities?.relayDev)
  const accountAvailable = useAppStore(
    (s) => cloudIntegration && s.platformCapabilities?.accountDev,
  )
  const setHotkeyRegistrationError = useAppStore((s) => s.setHotkeyRegistrationError)
  const [loaded, setLoaded] = useState(false)
  const [loadError, setLoadError] = useState(false)
  const [previewOnboarding, setPreviewOnboarding] = useState<{
    mockHosts?: MockRelayHosts
  } | null>(null)
  const { route } = useRoute()

  useEffect(() => {
    loadOnboardingCompleted().then(async (done) => {
      setOnboardingCompleted(done)
      if (!done) {
        try {
          setPlatformCapabilities(await getPlatformCapabilities())
        } catch (error) {
          console.error('Failed to load platform capabilities:', error)
        }
      } else {
        try {
          const [
            config,
            dictionary,
            correctionRules,
            platformCapabilities,
            hotkeyRegistrationError,
          ] = await Promise.all([
            getConfig(),
            getDictionary(),
            getCorrectionRules(),
            getPlatformCapabilities(),
            getHotkeyRegistrationError(),
          ])
          setConfig(config)
          setSavedConfig(config)
          setDictionary(dictionary)
          setCorrectionRules(correctionRules)
          setPlatformCapabilities(platformCapabilities)
          setHotkeyRegistrationError(hotkeyRegistrationError)
          // Check macOS Accessibility permission
          if (navigator.platform.toUpperCase().indexOf('MAC') >= 0) {
            checkAccessibilityPermission().then((trusted) => {
              setAccessibilityTrusted(trusted)
            })
          }
          setSiMode(config.si_mode ?? false)
          // Restore UI language from config
          if (config.ui_language && config.ui_language !== i18n.language) {
            i18n.changeLanguage(config.ui_language)
            localStorage.setItem('ui_language', config.ui_language)
          }
        } catch (e) {
          console.error('Failed to load initial data:', e)
          setLoadError(true)
        }
      }
      setLoaded(true)
    })
  }, [
    setOnboardingCompleted,
    setConfig,
    setSavedConfig,
    setDictionary,
    setCorrectionRules,
    setAccessibilityTrusted,
    setPlatformCapabilities,
    setHotkeyRegistrationError,
  ])

  if (!loaded)
    return (
      <div className="flex items-center justify-center h-screen">
        <span className="text-text-tertiary text-[13px]">Loading...</span>
      </div>
    )
  if (loadError)
    return (
      <div className="flex flex-col items-center justify-center h-screen gap-3">
        <span className="text-error text-[13px]">Failed to load application data.</span>
        <button
          onClick={() => window.location.reload()}
          className="btn-accent px-4 py-1.5 text-[13px]"
        >
          Retry
        </button>
      </div>
    )
  if (!onboardingCompleted) return <Onboarding />
  if (import.meta.env.DEV && accountAvailable && previewOnboarding) {
    return (
      <Onboarding
        mockHosts={previewOnboarding.mockHosts}
        onPreviewClose={() => setPreviewOnboarding(null)}
      />
    )
  }

  return (
    <MeetingProvider>
      <MainLayout>
        {(route === 'home' ||
          (route === 'relay' && !relayAvailable) ||
          (route === 'account' && !accountAvailable)) && <HomePage />}
        {route === 'account' && accountAvailable && (
          <Suspense>
            <AccountPage />
          </Suspense>
        )}
        {route === 'relay' && relayAvailable && (
          <Suspense>
            <RelayPage />
          </Suspense>
        )}
        {relayAvailable && (
          <Suspense>
            <RelayPairing />
          </Suspense>
        )}
        <Suspense>
          {route === 'settings' && <Settings />}
          {route === 'dictionary' && <DictionaryPage />}
          {route === 'meeting' && <MeetingPage />}
          {route === 'about' && (
            <AboutPage
              onPreviewOnboarding={
                import.meta.env.DEV && accountAvailable
                  ? (mockHosts) => setPreviewOnboarding({ mockHosts })
                  : undefined
              }
            />
          )}
        </Suspense>
        <ShortcutTourPrompt />
        <ToastContainer />
      </MainLayout>
    </MeetingProvider>
  )
}

function App() {
  // Capsule window loads with #capsule hash — detect synchronously, no race condition
  if (window.location.hash === '#capsule') return <CapsuleApp />
  if (window.location.hash === '#ask') return <AskApp />
  return <MainApp />
}

export default App

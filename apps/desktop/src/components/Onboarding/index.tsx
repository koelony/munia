import { CloudPlanSetup } from './CloudPlanSetup'
import { LocalRelayPairing } from '../RelayClientCard'
import {
  selectCloudHost,
  hostedError,
  hostedErrorMessage,
  isCloudHost,
  type HostedError,
} from '../../lib/hostedInference'
import type { CloudSource } from '../../lib/cloudSourceChoice'
import { cloudIntegrationEnabled } from '../../lib/cloudIntegration'
import { useEffect, useRef, useState } from 'react'
import { AnimatePresence, motion, useReducedMotion } from 'framer-motion'
import { useTranslation } from 'react-i18next'
import {
  isMacPlatform,
  isWindowsPlatform,
  SHORTCUT_TOUR_FIRST_STEP,
  useAppStore,
} from '../../stores/appStore'
import {
  getConfig,
  saveOnboardingCompleted,
  setShortcutTourState,
  updateConfig as saveConfig,
} from '../../lib/tauri'
import { activeSpeechPreset } from '../../lib/connectionStatus'
import { isAiReady, isSpeechReady } from '../../lib/readiness'
import { setRelayClientUseForSpeech } from '../../lib/relayClient'
import { effectiveYourLanguages } from '../../lib/yourLanguages'
import { saveYourLanguages } from '../../hooks/useLanguageSetup'
import { OnboardingLayout } from './OnboardingLayout'
import { WelcomeStep } from './WelcomeStep'
import { MicrophoneStep } from './MicrophoneStep'
import { LanguagesStep } from './LanguagesStep'
import { KoelCloudStep, RelayHostPicker } from './KoelCloudStep'
import { useOnboardingRelay, type MockRelayHosts, type RelayHostChoice } from './useOnboardingRelay'
import { SttSetupStep } from './SttSetupStep'
import { LlmSetupStep } from './LlmSetupStep'
import { WebSearchStep } from './WebSearchStep'
import { HoldPage } from './HoldPage'
import { ShortcutSetupPage } from './ShortcutSetupPage'
import { ExercisePage } from './ExercisePage'
import {
  SHORTCUT_PAGES,
  applyShortcutGate,
  setupComplete,
  shortcutGateForRole,
} from './shortcutConfig'
import type { ShortcutPage, ShortcutRole } from './shortcutConfig'
import { skippedStatus } from './exerciseFlow'
import type { ExerciseStatus } from './exerciseFlow'
import type { ExerciseId } from './exercises'
import { usePermissions } from './usePermissions'
import { slideRight } from '../../lib/animations'

/**
 * Welcome + permissions, microphone, the languages the user speaks (plan
 * `language-model-suggestions`), optional Koel Cloud, speech, AI, web search (optional, plan `ask-web-search`), then the
 * shortcut pages (plan `tutorial-one-page`): per shortcut a setup page and one page per exercise.
 */
// Keep the stored page numbers stable. Show the new page after Dictate.
export const HOLD_STEP = SHORTCUT_TOUR_FIRST_STEP + SHORTCUT_PAGES.length
export const TOTAL_STEPS = HOLD_STEP + 1

/** Plan `language-model-suggestions`: the languages step, which picks the suggested models. */
const LANGUAGES_STEP = 2
const KOEL_CLOUD_STEP = 3
const SPEECH_STEP = 4
const AI_STEP = 5
/** Plan `ask-web-search`: the optional web search step, the last step before the shortcut pages. */
const WEB_SEARCH_STEP = 6

/** The shortcut page shown at `step`, if it is one. */
function shortcutPageAt(step: number): ShortcutPage | undefined {
  return step >= SHORTCUT_TOUR_FIRST_STEP
    ? SHORTCUT_PAGES[step - SHORTCUT_TOUR_FIRST_STEP]
    : undefined
}

const ROLE_TITLE: Record<ShortcutRole, { title: string; subtitle: string }> = {
  dictation: { title: 'onboarding.steps.dictate', subtitle: 'onboarding.steps.dictateSub' },
  translate: { title: 'onboarding.steps.translate', subtitle: 'onboarding.steps.translateSub' },
  ask: { title: 'onboarding.steps.ask', subtitle: 'onboarding.steps.askSub' },
}

export function Onboarding({
  onPreviewClose,
  mockHosts,
}: { onPreviewClose?: () => void; mockHosts?: MockRelayHosts } = {}) {
  const { t, i18n } = useTranslation()
  const reducedMotion = useReducedMotion()
  const savedStep = useAppStore((s) => s.onboardingStep)
  const setSavedStep = useAppStore((s) => s.setOnboardingStep)
  const [previewStep, setPreviewStep] = useState(KOEL_CLOUD_STEP)
  const preview = import.meta.env.DEV && onPreviewClose !== undefined
  const cloudAvailable = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.accountDev === true,
  )
  const currentStep = preview ? previewStep : savedStep
  const holdSetup = useAppStore((s) => s.holdSetup) && !preview
  const step = holdSetup
    ? HOLD_STEP
    : !cloudAvailable && currentStep === KOEL_CLOUD_STEP
      ? SPEECH_STEP
      : currentStep
  const setStep = preview ? setPreviewStep : setSavedStep
  const relayStep = step === KOEL_CLOUD_STEP || step === SPEECH_STEP
  const relay = useOnboardingRelay(cloudAvailable && relayStep, mockHosts, activateCloud)
  const [relayChoice, setRelayChoice] = useState<RelayHostChoice | null>(null)
  const [speechRelayTab, setSpeechRelayTab] = useState(false)
  const cloudApplying = useRef(false)
  const [applying, setApplying] = useState(false)
  const [cloudError, setCloudError] = useState('')
  const [speechSkipped, setSpeechSkipped] = useState(false)
  const previousSpeech = useRef<string | null>(null)
  const setOnboardingCompleted = useAppStore((s) => s.setOnboardingCompleted)
  const setConfig = useAppStore((s) => s.setConfig)
  const applyPersistedConfigPatch = useAppStore((s) => s.applyPersistedConfigPatch)
  const tour = useAppStore((s) => s.onboardingTour) && !preview
  const speechReady = useAppStore((s) => isSpeechReady(s.config))
  const aiReady = useAppStore((s) => isAiReady(s.config))
  const cloudHost = useAppStore((s) => isCloudHost(activeSpeechPreset(s.config)))
  const permissions = usePermissions(step === 0)
  const page = shortcutPageAt(step)
  const setupDone = useAppStore((s) =>
    page?.kind === 'setup' ? setupComplete(s.config, page.role) : false,
  )
  // Kept here (not in the page) so Back and Next keep a passed exercise passed.
  const [statuses, setStatuses] = useState<Partial<Record<ExerciseId, ExerciseStatus>>>({})
  const [finishError, setFinishError] = useState<string | null>(null)

  // Start from the saved config, so values saved earlier (or on a previous launch) show up
  // and the Rust defaults (Fn, Fn + Left Shift, Fn + Space) are what the recorders display.
  useEffect(() => {
    let cancelled = false
    getConfig()
      .then((config) => {
        if (!cancelled && config) setConfig(config)
      })
      .catch((error) => console.error('[onboarding] failed to load config', error))
    return () => {
      cancelled = true
    }
  }, [setConfig])

  // Plan `onboarding-shortcut-gate`: until onboarding is finished only the shortcut an exercise
  // page teaches may run; setup pages and the other steps allow none. The backend starts closed,
  // so this only opens it.
  const gateRole = step === HOLD_STEP ? 'hold' : page?.kind === 'exercise' ? page.role : undefined
  useEffect(() => {
    void applyShortcutGate(gateRole === 'hold' ? ['hold'] : shortcutGateForRole(gateRole))
  }, [gateRole])

  useEffect(() => {
    if (preview)
      return () => {
        void applyShortcutGate('all')
      }
  }, [preview])

  // Koelony Cloud runs the AI, so its step is not needed. Ask is not available there, so its
  // pages could never be passed and web search, which only Ask uses, has nothing to set up.
  const visibleSteps = Array.from({ length: HOLD_STEP }, (_, index) => index).filter(
    (index) =>
      (cloudAvailable || index !== KOEL_CLOUD_STEP) &&
      (!speechSkipped || index !== SPEECH_STEP) &&
      (!cloudHost ||
        (index !== AI_STEP && index !== WEB_SEARCH_STEP && shortcutPageAt(index)?.role !== 'ask')),
  )
  if (isMacPlatform() || isWindowsPlatform()) {
    const translate = visibleSteps.findIndex((index) => shortcutPageAt(index)?.role === 'translate')
    visibleSteps.splice(translate, 0, HOLD_STEP)
  }
  if (holdSetup) visibleSteps.splice(0, visibleSteps.length, HOLD_STEP)
  const progressStep = visibleSteps.indexOf(step)
  const isLast = step === visibleSteps[visibleSteps.length - 1]
  const cloudStep = step === KOEL_CLOUD_STEP
  const plan = relay.profile?.plan
  const planProfile =
    relay.signedIn && relay.profile && (plan === 'free' || plan === 'lite')
      ? { ...relay.profile, plan }
      : null
  const planStep = cloudStep && planProfile !== null
  const [planPairing, setPlanPairing] = useState(false)
  const [cloudQuota, setCloudQuota] = useState<HostedError>()
  const sourceForm = 'onboarding-inference-source'
  const exerciseDone = page?.kind === 'exercise' && statuses[page.exercise.id] === 'done'
  // The tour starts at the Dictate step; the earlier steps are already done.
  const firstStep = holdSetup ? HOLD_STEP : tour ? SHORTCUT_TOUR_FIRST_STEP : 0

  const canNext = (() => {
    if (step === HOLD_STEP) return true
    if (page) return page.kind === 'setup' ? setupDone : exerciseDone
    switch (step) {
      case 0:
        return permissions.canContinue
      case 1:
        return true // a device is always chosen; "System default" counts
      case LANGUAGES_STEP:
        return true // the standard models work without a choice
      case SPEECH_STEP:
        return !applying && (speechRelayTab ? Boolean(relayChoice) && !relay.busy : speechReady)
      case AI_STEP:
        return aiReady
      case WEB_SEARCH_STEP:
        return true // optional
      default:
        return false
    }
  })()

  const titles = [
    {
      title: t('onboarding.steps.welcome'),
      subtitle: t(
        isWindowsPlatform() ? 'onboarding.steps.welcomeSubWindows' : 'onboarding.steps.welcomeSub',
      ),
    },
    { title: t('onboarding.steps.microphone'), subtitle: t('onboarding.steps.microphoneSub') },
    { title: t('onboarding.steps.languages'), subtitle: t('onboarding.steps.languagesSub') },
    { title: 'Koelony Cloud', subtitle: undefined },
    {
      title: t('onboarding.steps.speechRecognition'),
      subtitle: t('onboarding.steps.speechRecognitionSub'),
    },
    { title: t('onboarding.steps.aiPolish'), subtitle: t('onboarding.steps.aiPolishSub') },
    { title: t('onboarding.steps.webSearch'), subtitle: t('onboarding.steps.webSearchSub') },
    ...SHORTCUT_PAGES.map((shortcutPage) =>
      shortcutPage.kind === 'setup'
        ? {
            title: t(ROLE_TITLE[shortcutPage.role].title),
            subtitle: t(ROLE_TITLE[shortcutPage.role].subtitle),
          }
        : {
            title: t(`onboarding.exercises.${shortcutPage.exercise.id}.title`),
            subtitle: t('onboarding.exercises.subtitle', {
              role: t(ROLE_TITLE[shortcutPage.role].title),
              n: shortcutPage.number,
              total: shortcutPage.total,
            }),
          },
    ),
    { title: t('hold.title'), subtitle: t('hold.subtitle') },
  ]

  const saveBestEffort = async () => {
    try {
      await saveConfig(useAppStore.getState().config)
    } catch {
      // Each step already saved its own choice; this is only a safety net.
    }
  }

  const goTo = async (next: number) => {
    if (relayStep) relay.cancel()
    await saveBestEffort()
    setStep(next)
  }

  const useRelaySpeech = async (host: RelayHostChoice, mock: boolean) => {
    if (cloudApplying.current) return
    cloudApplying.current = true
    setApplying(true)
    setCloudError('')
    const previous = useAppStore.getState().config.active_speech_preset_id
    try {
      if (!mock) {
        const status = await setRelayClientUseForSpeech(true)
        previousSpeech.current ??= previous
        const configured = await getConfig()
        const { speech_presets, active_speech_preset_id } = configured
        applyPersistedConfigPatch({ speech_presets, active_speech_preset_id })
        if (!status.speechVerified || !isSpeechReady(configured)) {
          throw new Error('The Relay connection could not be verified.')
        }
      }
      setRelayChoice(host)
      if (cloudStep) {
        setSpeechSkipped(true)
        relay.cancel()
        setStep(AI_STEP)
      }
    } finally {
      cloudApplying.current = false
      setApplying(false)
    }
  }

  const restoreLocalSpeech = async () => {
    if (previousSpeech.current != null) {
      const active_speech_preset_id = previousSpeech.current
      await saveConfig({ ...useAppStore.getState().config, active_speech_preset_id })
      applyPersistedConfigPatch({ active_speech_preset_id })
      previousSpeech.current = null
    }
    setRelayChoice(null)
    setSpeechSkipped(false)
  }

  const skipCloud = async () => {
    if (cloudApplying.current) return
    cloudApplying.current = true
    setApplying(true)
    setCloudError('')
    relay.cancel()
    try {
      relay.saveName()
      await restoreLocalSpeech()
      setSpeechRelayTab(false)
      await goTo(SPEECH_STEP)
    } catch {
      setCloudError('Could not restore the previous speech setting. Try again.')
    } finally {
      cloudApplying.current = false
      setApplying(false)
    }
  }

  const finishCloudChoice = async (source: CloudSource, host?: RelayHostChoice) => {
    if (source === 'local') return skipCloud()
    if (source === 'devices') {
      if (host) relay.useHost(host, useRelaySpeech)
      else setPlanPairing(true)
      return
    }
    if (planProfile) await activateCloud()
  }

  async function activateCloud() {
    if (cloudApplying.current) return
    cloudApplying.current = true
    setApplying(true)
    setCloudError('')
    setCloudQuota(undefined)
    const { config } = useAppStore.getState()
    const alreadyCloud = isCloudHost(activeSpeechPreset(config))
    try {
      await selectCloudHost()
      // Going back and choosing this device restores the model used before Koelony Cloud.
      if (!alreadyCloud) previousSpeech.current ??= config.active_speech_preset_id
      const { speech_presets, active_speech_preset_id } = await getConfig()
      applyPersistedConfigPatch({ speech_presets, active_speech_preset_id })
      if (!isCloudHost(activeSpeechPreset(useAppStore.getState().config))) {
        throw new Error('Cloud speech selection was not saved')
      }
      setSpeechSkipped(true)
      relay.cancel()
      setStep(SHORTCUT_TOUR_FIRST_STEP)
    } catch (error) {
      const problem = hostedError(error)
      if (problem.code === 'unauthenticated')
        useAppStore.setState({ accountWarning: 'Sign in again' })
      if (problem.code === 'quota_exhausted') setCloudQuota(problem)
      else setCloudError(hostedErrorMessage(problem, t, i18n?.language))
    } finally {
      cloudApplying.current = false
      setApplying(false)
    }
  }

  const finishDirectPairing = async () => {
    try {
      const { speech_presets, active_speech_preset_id } = await getConfig()
      applyPersistedConfigPatch({ speech_presets, active_speech_preset_id })
      setSpeechSkipped(true)
      setPlanPairing(false)
      setStep(AI_STEP)
    } catch {
      setCloudError(t('relayClient.unavailable'))
    }
  }

  const changeSpeechTab = async (useRelay: boolean) => {
    if (useRelay) {
      setSpeechRelayTab(true)
      return
    }
    relay.cancel()
    cloudApplying.current = true
    setApplying(true)
    try {
      await restoreLocalSpeech()
      setSpeechRelayTab(false)
    } finally {
      cloudApplying.current = false
      setApplying(false)
    }
  }

  /**
   * Ends onboarding and opens Home. `tourDone` is true after the last exercise; the tour flag is
   * saved on its own so a skipped tour can be offered again later.
   */
  const finish = async (tourDone: boolean) => {
    setFinishError(null)
    try {
      await saveConfig(useAppStore.getState().config)
      if (preview) {
        onPreviewClose?.()
        return
      }
      await saveOnboardingCompleted()
      await applyShortcutGate('all')
      if (tourDone) {
        applyPersistedConfigPatch({ shortcut_tour_completed: true })
        await setShortcutTourState({ completed: true }).catch((error) =>
          console.error('[onboarding] failed to save the finished tour', error),
        )
      }
      useAppStore.setState({ onboardingTour: false, holdSetup: false })
      window.location.hash = '#/'
      setOnboardingCompleted(true)
    } catch (error) {
      setFinishError(String(error))
    }
  }

  /**
   * After the web search step (Next or Skip): the shortcut tutorials need both services, so they
   * follow only when both are ready. Otherwise onboarding ends here and Home shows what is
   * left to set up; the tour is offered once both work.
   */
  const leaveSetupSteps = async () => {
    const { config } = useAppStore.getState()
    if (isSpeechReady(config) && isAiReady(config)) {
      await goTo(SHORTCUT_TOUR_FIRST_STEP)
    } else {
      await finish(false)
    }
  }

  /**
   * Plan `languages-in-general`: the languages step shows the Mac's languages until the user
   * changes them. Dictate and Ask pick from saved languages only, so Next saves the shown list.
   */
  const keepShownLanguages = async () => {
    const { your_languages: chosen } = useAppStore.getState().config
    if (chosen != null) return
    try {
      await saveYourLanguages(effectiveYourLanguages(chosen))
    } catch (error) {
      console.error('[onboarding] failed to save your languages', error)
    }
  }

  const handleNext = async () => {
    const next = visibleSteps[progressStep + 1]
    if (isLast) {
      await finish(!holdSetup)
    } else if (step === LANGUAGES_STEP) {
      await keepShownLanguages()
      if (next !== undefined) await goTo(next)
    } else if (step === WEB_SEARCH_STEP) {
      await leaveSetupSteps()
    } else if (next !== undefined) {
      await goTo(next)
    }
  }

  const handleBack = async () => {
    const previous = visibleSteps[progressStep - 1]
    if (!cloudApplying.current && previous !== undefined && previous >= firstStep) {
      await goTo(previous)
    }
  }

  const handleClosePreview = () => {
    if (cloudApplying.current) return
    relay.cancel()
    onPreviewClose?.()
  }

  // Closing the tour goes back to Home; closing first-run onboarding quits (the default).
  const handleCloseTour = () => {
    void applyShortcutGate('all')
    useAppStore.setState({ onboardingTour: false, holdSetup: false })
    setOnboardingCompleted(true)
  }

  const markDone = (id: ExerciseId) =>
    setStatuses((previous) => (previous[id] === 'done' ? previous : { ...previous, [id]: 'done' }))

  // Skip: the exercise counts as skipped (a passed one stays done), and the next page opens.
  const handleSkip = async () => {
    if (page?.kind !== 'exercise') return
    const id = page.exercise.id
    setStatuses((previous) => ({ ...previous, [id]: skippedStatus(previous[id]) }))
    await handleNext()
  }

  const nextLabel = isLast
    ? t(holdSetup ? 'home.hold.done' : 'onboarding.layout.finish')
    : page?.kind === 'setup'
      ? t('onboarding.layout.tryIt')
      : t('onboarding.layout.next')

  const engineStep = step === SPEECH_STEP || step === AI_STEP

  return (
    <OnboardingLayout
      step={progressStep}
      totalSteps={visibleSteps.length}
      title={
        planStep
          ? t(planPairing ? 'cloudPlan.pair' : 'cloudPlan.onboardingTitle')
          : (titles[step]?.title ?? '')
      }
      subtitle={
        planStep
          ? t(planPairing ? 'cloudPlan.pairHelp' : 'cloudPlan.onboardingDetail')
          : titles[step]?.subtitle
      }
      canNext={planStep ? !applying && !relay.busy && !relay.loading : canNext}
      canBack={step > firstStep && !applying}
      nextLabel={planStep ? t('cloudPlan.continue') : nextLabel}
      onNext={handleNext}
      onBack={planStep && planPairing ? () => setPlanPairing(false) : handleBack}
      onSkip={page?.kind === 'exercise' && !exerciseDone ? handleSkip : undefined}
      onClose={preview ? handleClosePreview : tour ? handleCloseTour : undefined}
      engineStep={engineStep}
      cloudStep={cloudStep}
      wideCloudStep={planStep}
      nextForm={planStep && !planPairing ? sourceForm : undefined}
    >
      <AnimatePresence mode="wait">
        <motion.div
          key={step}
          className={engineStep ? 'flex min-h-0 flex-1 flex-col' : undefined}
          variants={slideRight}
          initial={reducedMotion ? false : 'initial'}
          animate="animate"
          exit={reducedMotion ? undefined : 'exit'}
          transition={{ duration: 0.2 }}
        >
          {step === 0 && <WelcomeStep permissions={permissions} onSkip={() => goTo(1)} />}
          {step === 1 && <MicrophoneStep />}
          {step === LANGUAGES_STEP && <LanguagesStep />}
          {planStep && planProfile ? (
            <>
              <CloudPlanSetup
                key={planProfile.username}
                profile={planProfile}
                quota={cloudQuota}
                relay={relay}
                formId={sourceForm}
                hidden={planPairing}
                busy={applying || relay.busy}
                onContinue={finishCloudChoice}
              />
              {planPairing && <LocalRelayPairing onPaired={finishDirectPairing} />}
              {(relay.notice || relay.error || cloudError) && (
                <p className="mt-2 text-[13px]" role={relay.notice ? 'status' : 'alert'}>
                  {cloudError || relay.error || relay.notice}
                </p>
              )}
            </>
          ) : (
            cloudStep && (
              <KoelCloudStep
                relay={relay}
                selected={relayChoice}
                applying={applying}
                skipError={cloudError}
                onUseSpeech={useRelaySpeech}
                onContinue={skipCloud}
              />
            )
          )}
          {step === SPEECH_STEP && (
            <SttSetupStep
              onSkip={() => goTo(AI_STEP)}
              relayPanel={
                relay.signedIn && (relay.hosts.length > 0 || relayChoice) ? (
                  <div className="cloud-content space-y-3">
                    <RelayHostPicker
                      relay={relay}
                      selected={relayChoice}
                      applying={applying}
                      actionLabel="Use for speech"
                      onUseSpeech={useRelaySpeech}
                    />
                  </div>
                ) : undefined
              }
              relaySelected={speechRelayTab}
              relayApplying={applying}
              onRelayTabChange={changeSpeechTab}
            />
          )}
          {step === AI_STEP && <LlmSetupStep onSkip={() => goTo(WEB_SEARCH_STEP)} />}
          {step === WEB_SEARCH_STEP && <WebSearchStep onSkip={leaveSetupSteps} />}
          {step === HOLD_STEP && <HoldPage />}
          {page?.kind === 'setup' && <ShortcutSetupPage role={page.role} />}
          {page?.kind === 'exercise' && (
            <ExercisePage
              role={page.role}
              exercise={page.exercise}
              onPassed={() => markDone(page.exercise.id)}
            />
          )}
          {finishError && (
            <p className="mt-3 text-[12px] text-error">
              {t('onboarding.saveFailed', { error: finishError })}
            </p>
          )}
        </motion.div>
      </AnimatePresence>
    </OnboardingLayout>
  )
}

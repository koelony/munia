import type { HostedError } from '../lib/hostedInference'
import type { RelayCapabilities } from '../lib/relayUi'
import { create } from 'zustand'
import { MAX_TRANSLATION_TARGETS, canonicalTranslationCode } from '../lib/constants'
import { compactKeyLabel, fullKeyLabel } from '../lib/keyLabels'
import type { WebSearchConfig } from '../lib/tauri'
import type { AccountProfile, AccountUsage } from '../lib/cloudAccount'

export type PipelineState =
  | 'idle'
  | 'preparing'
  | 'recording'
  | 'transcribing'
  | 'polishing'
  | 'outputting'
  | 'ask_recording'
  | 'ask_thinking'

export type VoiceMode = 'dictate' | 'ask' | 'translate'

/**
 * How a speech preset runs: an OpenAI-compatible `POST {base_url}/audio/transcriptions`
 * server, whisper.cpp inside the app with a downloaded model (plan `quick-speech-setup`), or Qwen
 * Cloud's own API with the user's key (plan `qwen-cloud-speech`), or ElevenLabs Scribe with the
 * user's key (plan `elevenlabs-speech`).
 */
export type SpeechProviderKind =
  | 'openai_compatible'
  | 'builtin'
  | 'qwen_cloud'
  | 'elevenlabs'
  | 'relay'

/**
 * A named speech-to-text setup. Usually an OpenAI-compatible
 * `POST {base_url}/audio/transcriptions` server (for example whisper.cpp); with
 * `kind: 'builtin'` a model file that Munia runs itself.
 * The API key is not stored here; it lives in the macOS Keychain under ('stt', id).
 */
export interface SpeechPreset {
  id: string
  name: string
  /** Missing in configs from before plan `quick-speech-setup`; means 'openai_compatible'. */
  kind?: SpeechProviderKind
  base_url: string
  model: string
  /** Built-in presets only: the model file in the app's models folder. */
  model_file?: string
  /** 'auto' or an ISO language code such as 'en'. */
  language: string
  /** True for the presets the app ships with. Informational only; they stay editable. */
  builtin: boolean
  /**
   * When this preset last passed a Test (Unix ms), or null. Cleared when its URL, model,
   * language or API key changes. The active preset with a value makes speech "ready".
   */
  verified_at: number | null
}

/**
 * How an AI preset runs: an OpenAI-compatible chat server, or llama.cpp's `llama-server` that
 * Munia starts on this Mac with a downloaded model (plan `ai-polish-setup`).
 */
export type AiProviderKind = 'openai_compatible' | 'builtin'

/**
 * A named AI (chat) endpoint: an OpenAI-compatible `POST {base_url}/chat/completions` server
 * (for example Ollama), or with `kind: 'builtin'` a model file that Munia's own server runs.
 * The API key lives in the macOS Keychain under ('llm', id).
 */
export interface AiPreset {
  id: string
  name: string
  /** Missing in configs from before plan `ai-polish-setup`; means 'openai_compatible'. */
  kind?: AiProviderKind
  /** Empty for the built-in preset: its address is only known while its server runs. */
  base_url: string
  model: string
  /** Built-in preset only: the model file in the app's models folder. */
  model_file?: string
  /** Extra JSON fields merged into every chat request, e.g. { reasoning_effort: 'none' }. */
  extra_request_fields: Record<string, unknown>
  builtin: boolean
  /** When this preset last passed a Test (Unix ms), or null. See `SpeechPreset.verified_at`. */
  verified_at: number | null
}

/**
 * Id of the "Built-in (on-device)" preset (plan `quick-speech-setup`). Every config has it (plan
 * `two-tab-speech`).
 */
export const BUILTIN_WHISPER_PRESET_ID = 'builtin-speech-this-mac'

/** True when whisper.cpp runs this preset inside the app. */
export function isBuiltinSpeech(preset: Pick<SpeechPreset, 'kind'>): boolean {
  return preset.kind === 'builtin'
}

/** Id of the paired Relay Host speech preset (`cloud-integration`). */
export const RELAY_SPEECH_PRESET_ID = 'relay-speech-host'

/** True when this speech preset forwards audio over KoelRelay to a paired desktop host. */
export function isRelaySpeech(preset: Pick<SpeechPreset, 'kind'>): boolean {
  return preset.kind === 'relay'
}

/** Id of the "Built-in (on-device)" AI preset (plan `ai-polish-setup`). Every config has it. */
export const BUILTIN_AI_PRESET_ID = 'builtin-ai-this-mac'

/** True when Munia's own llama-server runs this AI preset. */
export function isBuiltinAi(preset: Pick<AiPreset, 'kind'>): boolean {
  return preset.kind === 'builtin'
}

/**
 * Speech templates of a new config: only the Built-in preset, before a model is downloaded
 * (plan `two-tab-speech`). Mirrors `SpeechPreset::builtin_templates` in the backend.
 */
export const BUILTIN_SPEECH_PRESETS: readonly SpeechPreset[] = [
  {
    id: BUILTIN_WHISPER_PRESET_ID,
    name: 'Built-in (on-device)',
    kind: 'builtin',
    base_url: '',
    model: 'large-v3-turbo',
    model_file: '',
    language: 'auto',
    builtin: true,
    verified_at: null,
  },
]

/**
 * AI templates of a new config: only the Built-in preset, before a model is downloaded
 * (plan `ai-polish-setup`). Mirrors `AiPreset::builtin_templates` in the backend.
 */
export const BUILTIN_AI_PRESETS: readonly AiPreset[] = [
  {
    id: BUILTIN_AI_PRESET_ID,
    name: 'Built-in (on-device)',
    kind: 'builtin',
    base_url: '',
    model: 'qwen3-4b',
    model_file: '',
    extra_request_fields: {},
    builtin: true,
    verified_at: null,
  },
]

/** The Built-in speech preset without a model; the fallback. */
export const BUILTIN_SPEECH_PRESET: SpeechPreset = BUILTIN_SPEECH_PRESETS[0]

/** The Built-in AI preset without a model; the fallback. */
export const BUILTIN_AI_PRESET: AiPreset = BUILTIN_AI_PRESETS[0]

/** Fields whose change makes an earlier Test result void (the API key is handled apart). */
export function sameSpeechConnection(a: SpeechPreset, b: SpeechPreset): boolean {
  return (
    (a.kind ?? 'openai_compatible') === (b.kind ?? 'openai_compatible') &&
    a.base_url === b.base_url &&
    a.model === b.model &&
    (a.model_file ?? '') === (b.model_file ?? '') &&
    // The built-in model and paired Relay host run every language, so only a server's language
    // counts (plan `two-tab-speech`).
    (a.kind === 'builtin' || a.kind === 'relay' || a.language === b.language)
  )
}

export function sameAiConnection(a: AiPreset, b: AiPreset): boolean {
  return (
    (a.kind ?? 'openai_compatible') === (b.kind ?? 'openai_compatible') &&
    (a.model_file ?? '') === (b.model_file ?? '') &&
    a.base_url === b.base_url &&
    a.model === b.model &&
    JSON.stringify(a.extra_request_fields ?? {}) === JSON.stringify(b.extra_request_fields ?? {})
  )
}

/**
 * Clears `verified_at` of presets whose connection changed in an edit, unless the edit set a
 * new `verified_at` itself. The backend applies the same rule when the config is saved.
 */
function invalidateEditedPresets(previous: AppConfig, partial: Partial<AppConfig>) {
  const next = { ...partial }
  if (partial.speech_presets) {
    next.speech_presets = partial.speech_presets.map((preset) => {
      const old = previous.speech_presets.find((p) => p.id === preset.id)
      return old && !sameSpeechConnection(old, preset) && old.verified_at === preset.verified_at
        ? { ...preset, verified_at: null }
        : preset
    })
  }
  if (partial.ai_presets) {
    next.ai_presets = partial.ai_presets.map((preset) => {
      const old = previous.ai_presets.find((p) => p.id === preset.id)
      return old && !sameAiConnection(old, preset) && old.verified_at === preset.verified_at
        ? { ...preset, verified_at: null }
        : preset
    })
  }
  return next
}

/** Returns the preset whose id is `activeId`, or the first one if that id is missing. */
export function findActivePreset<T extends { id: string }>(
  presets: T[],
  activeId: string,
): T | undefined {
  return presets.find((preset) => preset.id === activeId) ?? presets[0]
}

export type OutputMode = 'keyboard' | 'clipboard'
export type PasteShortcut = 'ctrlV' | 'ctrlShiftV' | 'shiftInsert'
export type WindowsSendInputNewlineMode = 'enter' | 'shiftEnter' | 'crlf'
export type InsertionStrategy =
  | 'auto'
  | 'keyboard'
  | 'clipboardPaste'
  | 'clipboardCopyOnly'
  | 'windowsSendInput'
export type InsertStatus =
  | 'inserted'
  | 'copiedFallback'
  | 'failed'
  | 'partiallyInserted'
  /**
   * Plan `copy-when-no-field`: not pasted because no text field had focus; the Copy pill offers it.
   */
  | 'heldForCopy'
export type HotkeyMode = 'hold' | 'toggle'
export type Theme = 'light' | 'dark' | 'system'
export type PolishChineseScript = 'preserve' | 'simplified' | 'traditional'
export type PolishStyle = 'minimal' | 'clean' | 'structured' | 'professional'
export type SceneSource = 'custom' | 'builtin'
export type ContextFamily =
  | 'email'
  | 'work_chat'
  | 'personal_chat'
  | 'document'
  | 'project_management'
  | 'developer_collaboration'
  | 'prompt_or_code'
  | 'support'
  | 'social'
  | 'general'
export type BrowserAccessStatus = 'available' | 'needs_permission' | 'not_applicable' | 'unknown'
export type BrowserTarget = 'safari' | 'chrome' | 'edge' | 'brave' | 'arc'

export interface ShortcutBinding {
  primary: string
  modifiers: string[]
  pressOrder?: string[]
}

export interface HoldShortcut {
  binding: ShortcutBinding | null
  polish: boolean
}

export function defaultHoldShortcuts(): [HoldShortcut, HoldShortcut] {
  return [
    { binding: null, polish: false },
    { binding: null, polish: true },
  ]
}

export interface HotkeyConfig {
  holdShortcuts?: [HoldShortcut, HoldShortcut]
  dictation: ShortcutBinding
  ask: ShortcutBinding | null
  translate: ShortcutBinding | null
  dictationBindings: ShortcutBinding[]
  askBindings: ShortcutBinding[]
  translateBindings: ShortcutBinding[]
  editSelection: ShortcutBinding | null
  switchScene: ShortcutBinding | null
  openApp: ShortcutBinding | null
  dictationMode: HotkeyMode
  /**
   * Switches the language of a running Translate recording; only listened to while one runs
   * (plan `translate-controls`). `Shift` means either Shift key. null turns it off.
   */
  switchLanguage: ShortcutBinding | null
}

export interface PlatformCapabilities {
  os: 'macos' | 'windows' | 'linux' | 'unknown'
  sessionType: 'wayland' | 'x11' | 'unknown'
  globalHotkeyReliable: boolean
  keyboardOutputReliable: boolean
  clipboardAutoPasteReliable: boolean
  /** Legacy IPC names for the account and relay capabilities in any Cloud build. */
  accountDev?: boolean
  defaultDeviceName?: string | null
  relayDev?: boolean
}

export interface ContextProfileSummary {
  profileId: string
  family: ContextFamily
  appLabel: string
  iconKey: string
  overrideId: string | null
  browserAccessStatus?: BrowserAccessStatus
  browserTarget?: BrowserTarget | null
}

export interface InsertResult {
  status: InsertStatus
  strategyUsed: InsertionStrategy
  charsInserted: number
  charsCopied: number
  warningCode: string | null
  message: string | null
}

/** Why a reviewed replacement cannot go over the highlighted text (`ApplyProblem` in Rust). */
export type ApplyProblem =
  | 'expired'
  | 'selectionChanged'
  | 'otherWindow'
  | 'targetClosed'
  | 'notEditable'
  | 'noPermission'
  | 'copyOnly'
  | 'failed'

/**
 * Plan `copy-when-no-field`: a result that was not pasted because no text field had focus. The pill
 * shows it
 * with a Copy button. `targetLang` is the language code of a translation, else null.
 */
export interface CopyOffer {
  selectionSession?: number
  selectionApplied?: boolean
  /** What rules Apply out before it is pressed; the review then offers Copy from the start. */
  applyProblem?: ApplyProblem
  sourceText?: string
  text: string
  targetLang: string | null
}

export interface DictionaryEntry {
  id: number
  word: string
  pronunciation: string | null
}

export interface CorrectionRule {
  id: number
  pattern: string
  replacement: string
  enabled: boolean
}

export interface CustomScene {
  id: string
  name: string
  description: string
  prompt_template: string
  created_at: string
  updated_at: string
}

export interface SystemSceneOverride {
  id: string
  prompt_template: string
}

export interface ActiveScene {
  id: string
  source: SceneSource
  name: string
  prompt_template: string
}

export interface FamilySceneAssignment {
  family: ContextFamily
  scene_id: string
}

export interface VoiceRoutingFlags {
  draft_insert: boolean
  rewrite_selection: boolean
  translate_selection: boolean
  search: boolean
}

/** The library preset a language's instructions are based on (plan `language-prompt-library`). */
export interface LibraryPresetRef {
  id: string
  version: number
  sha256: string
}

/**
 * One chosen language's own settings (plans `translation-language-presets` and
 * `language-prompt-library`). Every field is optional in stored configs; missing = default.
 */
export interface TranslationLanguageSettings {
  /** The user's own text; null = the preset as rendered, or the built-in default. */
  instructions: string | null
  library_preset?: LibraryPresetRef | null
  /** Off: plain translation and no notes in polish. Default true. */
  enabled?: boolean
  /** New preset versions apply by themselves (never over edited text). Default false. */
  auto_update?: boolean
  /** The user's own hint characters or words for the polish router. */
  user_hints?: string[]
}

export interface TranslationConfig {
  targets: string[]
  active_target: string
  /** Per-language settings by language code. Missing in older configs; missing = defaults. */
  languages?: Record<string, TranslationLanguageSettings>
}

/** Longest custom translation instructions for one language (matches the backend). */
export const TRANSLATION_INSTRUCTIONS_MAX_CHARS = 2000

/** Most hints a user can add to one language, and the longest hint (match the backend). */
export const LANGUAGE_USER_HINTS_MAX = 40
export const LANGUAGE_USER_HINT_MAX_CHARS = 24

/** A language's settings with every default filled in. */
export function languageSettings(
  config: AppConfig,
  code: string,
): Required<TranslationLanguageSettings> {
  const stored = config.translation.languages?.[code]
  return {
    instructions: stored?.instructions ?? null,
    library_preset: stored?.library_preset ?? null,
    enabled: stored?.enabled ?? true,
    auto_update: stored?.auto_update ?? false,
    user_hints: stored?.user_hints ?? [],
  }
}

/** True when settings equal the defaults (such an entry is left out of the config). */
export function isDefaultLanguageSettings(settings: TranslationLanguageSettings): boolean {
  return (
    settings.instructions === null &&
    !settings.library_preset &&
    (settings.enabled ?? true) &&
    !(settings.auto_update ?? false) &&
    (settings.user_hints ?? []).length === 0
  )
}

/** Plan `hands-free-mode`: Settings → General → Hands-free mode. */
export interface HandsFreeConfig {
  enabled: boolean
  /** The name after "Hey" ("Sam"). */
  wake_name: string
  sensitivity: 'low' | 'normal' | 'high'
  /** What a request does: type it (default) or ask it. "ask …" / "type …" reach the other. */
  action: 'dictate' | 'ask'
}

export interface AppConfig {
  speech_presets: SpeechPreset[]
  active_speech_preset_id: string
  ai_presets: AiPreset[]
  active_ai_preset_id: string
  polish_enabled: boolean
  context_adaptation_enabled: boolean
  voice_routing_flags: VoiceRoutingFlags
  polish_style: PolishStyle
  polish_custom_prompt: string
  polish_chinese_script: PolishChineseScript
  custom_scenes: CustomScene[]
  system_scene_overrides: SystemSceneOverride[]
  active_scene: ActiveScene | null
  family_scene_assignments: FamilySceneAssignment[]
  /**
   * Never true on disk; only a run's own copy sets it (Translate shortcut). It used to store the
   * removed "Always translate output" switch, and the backend resets it to false on load and
   * save (plan `translation-language-presets`). Kept so the config shape stays the same.
   */
  translate_enabled: boolean
  target_lang: string
  translation: TranslationConfig
  hotkey: string
  ask_hotkey: string
  hotkey_mode: HotkeyMode
  hotkeys: HotkeyConfig
  output_mode: OutputMode
  insertion_strategy: InsertionStrategy
  restore_clipboard_after_paste: boolean
  paste_shortcut: PasteShortcut
  windows_sendinput_newline_mode: WindowsSendInputNewlineMode
  windows_paste_default_migrated?: boolean
  streaming_insert_enabled: boolean
  /** Plan `cursor-context`: Dictate sends the text before the cursor to polish. */
  cursor_context_enabled: boolean
  theme: Theme
  auto_start: boolean
  close_to_tray: boolean
  start_minimized: boolean
  max_recording_seconds: number
  ui_language: string
  /** Plan `si-mode`: show "AI" as "SI" in the interface. */
  si_mode: boolean
  /** Microphone name chosen in Settings → General; '' means "System default". */
  input_device: string
  /** macOS: show the Dock icon (Settings → System). */
  show_in_dock: boolean
  /** Mute the default output device while recording (Settings → General → Audio). */
  mute_output_while_recording: boolean
  /** FireRedAed mVAD filter: ignore music, singing, and non-speech audio (on by default). */
  mvad_enabled: boolean
  /** Plan `auto-update`: check for, download and offer updates by itself (on by default). */
  auto_update: boolean
  /** Plan `hands-free-mode`: say "Hey Sam" instead of pressing a shortcut (off by default). */
  hands_free: HandsFreeConfig
  /**
   * Plan `warm-builtin-ai`: "Fast language switching". Built-in AI keeps one request slot per
   * language, so switching language does not make it read its instructions again (on by default;
   * about 1–2 GB more memory per extra language).
   */
  builtin_ai_language_slots: boolean
  builtin_ai_backend?: string
  builtin_speech_backend?: string
  /** Version of the built-in preset templates in this config (backend migration marker). */
  builtin_presets_version: number
  /** The three-shortcut tour (onboarding Dictate, Translate, Ask steps) was finished. */
  shortcut_tour_completed: boolean
  /** The "try the shortcuts now?" dialog was answered. */
  shortcut_tour_prompt_dismissed: boolean
  /**
   * Plan `typing-speed-and-nudge`: count keystrokes and typing time for typing speed and the
   * typing nudge. Which keys are pressed is never stored.
   */
  measure_typing_speed: boolean
  /**
   * Plan `ask-web-search`: the search provider Ask uses for live questions. Saved by its own
   * section (Settings -> AI polish), not the Save bar.
   */
  web_search: WebSearchConfig
  /**
   * Plan `languages-in-general`: Your languages (Settings → General), the languages the user
   * speaks and dictates in, as written codes like the translation languages (`en`, `zh-Hant-HK`).
   * Dictate and Ask pick from them. Null until chosen (the Mac's languages are shown meanwhile).
   * Saved by their own controls, not the Save bar.
   */
  your_languages: string[] | null
  /** Plan `language-model-suggestions`: the suggested setup whose Home card was hidden. */
  dismissed_language_setup: string | null
}

/** A Settings pane a setup message can open. */
export type SetupPane = 'stt' | 'llm'
/** What an error asks the user to do. `restart` has no button; the message says it. */
export type PipelineErrorAction = SetupPane | 'upgrade-cloud' | 'restart'

export type TestStatus = 'idle' | 'testing' | 'success' | 'error'

/**
 * Last known result for one endpoint (speech or AI), shown as the sidebar status dot. Set by
 * the Test buttons and by pipeline success/error events; never by polling. `presetId` ties the
 * result to the preset it was measured with, so switching presets shows "not checked yet".
 */
export interface EndpointHealth {
  presetId: string
  ok: boolean
}

export interface RecordingDeadlineSnapshot {
  sessionId: number
  recordingKind: 'dictation' | 'ask'
  startedAtUnixMs: number
  deadlineAtUnixMs: number
  effectiveMaxSeconds: number
}

interface AppState {
  // Pipeline
  pipelineState: PipelineState
  setPipelineState: (state: PipelineState) => void
  activeVoiceMode: VoiceMode | null
  setActiveVoiceMode: (mode: VoiceMode | null) => void
  /**
   * Plan `ask-panel-above-pill`: the start of the highlight the current Ask run includes (the
   * pill's "About …" chip), or null. Kept until the next run, so the done flash can say
   * "Replaced".
   */
  askSelectionPreview: string | null
  setAskSelectionPreview: (preview: string | null) => void
  /**
   * Plan `hands-free-mode`: for an Ask run the wake phrase started, what it does by default; null
   * for a shortcut run. A request that will be typed shows the Dictate pill.
   */
  askHandsFreeAction: 'dictate' | 'ask' | null
  setAskHandsFreeAction: (action: 'dictate' | 'ask' | null) => void
  /** Plan `ask-web-search`: what the Ask thinking pill says (searching the web, or thinking). */
  askStage: 'searching' | 'thinking'
  /**
   * Plan `ask-web-search`: this Ask run has searched the web, so the pill keeps the wider
   * "Searching the web…" size until the answer (no shrink back for "Thinking").
   */
  askSearched: boolean
  setAskStage: (stage: 'searching' | 'thinking') => void

  // Recording
  audioVolume: number
  setAudioVolume: (v: number) => void
  partialTranscript: string
  setPartialTranscript: (t: string) => void
  finalTranscript: string
  setFinalTranscript: (t: string) => void
  polishedText: string
  setPolishedText: (t: string) => void
  appendPolishedChunk: (chunk: string) => void
  recordingDuration: number
  setRecordingDuration: (d: number) => void
  recordingDeadline: RecordingDeadlineSnapshot | null
  setRecordingDeadline: (deadline: RecordingDeadlineSnapshot | null) => void
  targetApp: string
  setTargetApp: (app: string) => void
  lastInsertResult: InsertResult | null
  setLastInsertResult: (result: InsertResult | null) => void
  lastContext: ContextProfileSummary | null
  setLastContext: (context: ContextProfileSummary | null) => void
  /**
   * Plan `copy-when-no-field`: the result shown in the Copy pill, or null when the pill offers
   * nothing.
   */
  copyOffer: CopyOffer | null
  setCopyOffer: (offer: CopyOffer | null) => void
  /** Plan `typing-speed-and-nudge`: the typing nudge shows in the pill. */
  typingNudge: boolean
  setTypingNudge: (shown: boolean) => void
  /**
   * Plan `quiet-no-speech`: the run heard no speech, so the pill shows the calm fade (no text, no
   * red; its light drains to grey and it hides) instead of an error. Cleared after `QUIET_MS` or
   * when a new run starts.
   */
  quietFade: boolean
  setQuietFade: (shown: boolean) => void

  // Config
  config: AppConfig
  setConfig: (config: AppConfig) => void
  updateConfig: (partial: Partial<AppConfig>) => void
  applyPersistedConfigPatch: (patch: Partial<AppConfig>) => void
  /**
   * Plan `translation-language-presets`: puts saved per-language settings into both the edited
   * and the saved config, leaving other unsaved translation edits (the language list) alone.
   */
  applyPersistedTranslationLanguages: (
    languages: Record<string, TranslationLanguageSettings>,
  ) => void

  // Dictionary
  dictionary: DictionaryEntry[]
  setDictionary: (d: DictionaryEntry[]) => void
  correctionRules: CorrectionRule[]
  setCorrectionRules: (rules: CorrectionRule[]) => void

  // Onboarding
  onboardingCompleted: boolean
  setOnboardingCompleted: (done: boolean) => void
  onboardingStep: number
  setOnboardingStep: (step: number) => void
  /**
   * True while onboarding is open only for the shortcut tour (started from the "try the three
   * shortcuts" dialog or the Home link). Closing it returns to Home instead of quitting.
   */
  onboardingTour: boolean
  /** Opens onboarding at the Dictate step for the shortcut tour. Earlier choices are kept. */
  startShortcutTour: () => void
  /** The Hold to talk page on its own, opened from Home. */
  holdSetup: boolean
  startHoldSetup: () => void

  // Capsule
  capsuleExpanded: boolean
  setCapsuleExpanded: (expanded: boolean) => void

  // Connection test status
  sttTestStatus: TestStatus
  setSttTestStatus: (s: TestStatus) => void
  llmTestStatus: TestStatus
  setLlmTestStatus: (s: TestStatus) => void

  // Latency benchmark results (ms), null = not yet measured
  sttLatencyMs: number | null
  setSttLatencyMs: (ms: number | null) => void
  llmLatencyMs: number | null
  setLlmLatencyMs: (ms: number | null) => void

  // Last known endpoint health (sidebar status), null = not checked yet
  speechHealth: EndpointHealth | null
  setSpeechHealth: (health: EndpointHealth | null) => void
  aiHealth: EndpointHealth | null
  setAiHealth: (health: EndpointHealth | null) => void
  /** Plan `searxng-setup`: the search provider's last Test or search; `presetId` is its key. */
  searchHealth: EndpointHealth | null
  setSearchHealth: (health: EndpointHealth | null) => void

  // LLM model list cache (persists across tab switches)

  // Pipeline error
  pipelineError: string | null
  /** The Settings pane the capsule's "Set up" button opens, for setup messages only. */
  pipelineErrorAction: PipelineErrorAction | null
  setPipelineError: (error: string | null, action?: PipelineErrorAction | null) => void

  // macOS Accessibility permission
  accessibilityTrusted: boolean
  setAccessibilityTrusted: (trusted: boolean) => void
  accountWarning: string | null
  chooseModelsAgain: boolean
  remoteModels: {
    key: string
    models: RelayCapabilities | null
    nextCheckAt?: number
    hostedError?: HostedError
  } | null
  accountProfile: AccountProfile | null
  accountUsage: { user: string; at: number; usage: AccountUsage } | null
  platformCapabilities: PlatformCapabilities | null
  setPlatformCapabilities: (capabilities: PlatformCapabilities | null) => void
  hotkeyRegistrationError: string | null
  setHotkeyRegistrationError: (error: string | null) => void

  // Context menu
  contextMenuOpen: boolean
  setContextMenuOpen: (open: boolean) => void
  contextMenuReady: boolean
  setContextMenuReady: (ready: boolean) => void

  // Reset recording state
  resetRecording: () => void

  // Config snapshot for dirty detection
  savedConfig: AppConfig | null
  setSavedConfig: (config: AppConfig) => void
  resetConfig: () => void
}

export const isMacPlatform = () =>
  typeof navigator !== 'undefined' && navigator.platform.toUpperCase().indexOf('MAC') >= 0

export const isWindowsPlatform = () =>
  typeof navigator !== 'undefined' && navigator.platform.toUpperCase().indexOf('WIN') >= 0

function defaultDictationHotkey(): string {
  if (isMacPlatform()) return 'Fn'
  return 'Ctrl+/'
}

function defaultDictationHotkeyMode(): HotkeyMode {
  return isMacPlatform() ? 'toggle' : 'hold'
}

function defaultAskHotkey(): string {
  if (isMacPlatform()) return 'Fn+Space'
  return 'Ctrl+.'
}

function defaultTranslateHotkey(): string | null {
  if (isMacPlatform()) return 'Fn+LeftShift'
  return 'Ctrl+Shift+/'
}

/** The default Switch language key: Shift on either side. */
export const DEFAULT_SWITCH_LANGUAGE_HOTKEY = 'Shift'

// Keep in sync with `hotkey_modifier_rank` in src-tauri/src/storage/mod.rs: Fn, End,
// Home/Page keys, F13+, then Command, Control, Option, Shift (generic, left, right).
const modifierOrder = [
  'Fn',
  'RightAlt',
  'End',
  'Home',
  'PageUp',
  'PageDown',
  'F13',
  'F14',
  'F15',
  'F16',
  'F17',
  'F18',
  'F19',
  'F20',
  'Command',
  'Super',
  'LeftCommand',
  'RightCommand',
  'Ctrl',
  'LeftControl',
  'RightControl',
  'Option',
  'Alt',
  'LeftOption',
  'RightOption',
  'Shift',
  'LeftShift',
  'RightShift',
]

/** Keys only the native macOS listener can tell apart; valid as modifier and as primary. */
const nativeKeyNames: Record<string, string> = {
  leftshift: 'LeftShift',
  left_shift: 'LeftShift',
  'left-shift': 'LeftShift',
  shiftleft: 'LeftShift',
  shift_left: 'LeftShift',
  'shift-left': 'LeftShift',
  rightshift: 'RightShift',
  right_shift: 'RightShift',
  'right-shift': 'RightShift',
  shiftright: 'RightShift',
  leftcontrol: 'LeftControl',
  left_control: 'LeftControl',
  leftctrl: 'LeftControl',
  controlleft: 'LeftControl',
  rightcontrol: 'RightControl',
  right_control: 'RightControl',
  rightctrl: 'RightControl',
  controlright: 'RightControl',
  leftoption: 'LeftOption',
  left_option: 'LeftOption',
  optionleft: 'LeftOption',
  rightoption: 'RightOption',
  right_option: 'RightOption',
  optionright: 'RightOption',
  leftcommand: 'LeftCommand',
  left_command: 'LeftCommand',
  leftcmd: 'LeftCommand',
  commandleft: 'LeftCommand',
  metaleft: 'LeftCommand',
  rightcommand: 'RightCommand',
  right_command: 'RightCommand',
  rightcmd: 'RightCommand',
  commandright: 'RightCommand',
  metaright: 'RightCommand',
  home: 'Home',
  pageup: 'PageUp',
  pagedown: 'PageDown',
  f13: 'F13',
  f14: 'F14',
  f15: 'F15',
  f16: 'F16',
  f17: 'F17',
  f18: 'F18',
  f19: 'F19',
  f20: 'F20',
}

function normalizeModifier(value: string): string | null {
  const lower = value.trim().toLowerCase()
  if (nativeKeyNames[lower]) return nativeKeyNames[lower]
  switch (lower) {
    case 'fn':
    case 'function':
      return 'Fn'
    case 'rightalt':
    case 'right_alt':
    case 'right-alt':
    case 'altright':
    case 'alt_right':
    case 'alt-right':
      return 'RightAlt'
    case 'end':
      return 'End'
    case 'cmd':
    case 'command':
      return 'Command'
    case 'meta':
    case 'super':
    case 'win':
      return 'Super'
    case 'ctrl':
    case 'control':
      return 'Ctrl'
    case 'option':
      return 'Option'
    case 'alt':
      return 'Alt'
    case 'shift':
      return 'Shift'
    default:
      return null
  }
}

function normalizePrimary(value: string): string | null {
  const trimmed = value.trim()
  if (!trimmed) return null

  const lower = trimmed.toLowerCase()
  const named: Record<string, string> = {
    space: 'Space',
    tab: 'Tab',
    enter: 'Enter',
    return: 'Enter',
    escape: 'Escape',
    esc: 'Escape',
    backspace: 'Backspace',
    delete: 'Delete',
    insert: 'Insert',
    up: 'Up',
    arrowup: 'Up',
    down: 'Down',
    arrowdown: 'Down',
    left: 'Left',
    arrowleft: 'Left',
    right: 'Right',
    arrowright: 'Right',
    slash: '/',
    '/': '/',
    backslash: '\\',
    '\\': '\\',
    period: '.',
    '.': '.',
    '。': '.',
    comma: ',',
    ',': ',',
    semicolon: ';',
    ';': ';',
    quote: "'",
    "'": "'",
    backquote: '`',
    '`': '`',
    minus: '-',
    '-': '-',
    equal: '=',
    '=': '=',
    bracketleft: '[',
    '[': '[',
    bracketright: ']',
    ']': ']',
  }
  const nativePrimary: Record<string, string> = {
    fn: 'Fn',
    function: 'Fn',
    rightalt: 'RightAlt',
    right_alt: 'RightAlt',
    'right-alt': 'RightAlt',
    altright: 'RightAlt',
    alt_right: 'RightAlt',
    'alt-right': 'RightAlt',
    end: 'End',
    // Bare generic Shift (either side); only the Switch language shortcut can use it.
    shift: 'Shift',
  }
  if (nativeKeyNames[lower]) return nativeKeyNames[lower]
  if (nativePrimary[lower]) return nativePrimary[lower]
  if (named[lower]) return named[lower]
  if (/^f([1-9]|1[0-2])$/.test(lower)) return lower.toUpperCase()
  if (/^[a-z0-9]$/.test(lower)) return lower.toUpperCase()
  return null
}

/** Keys macOS reports through flagsChanged (the native listener never swallows them). */
const NATIVE_MODIFIER_KEYS = new Set([
  'Fn',
  'LeftShift',
  'RightShift',
  'LeftControl',
  'RightControl',
  'LeftOption',
  'RightOption',
  'LeftCommand',
  'RightCommand',
])

/**
 * Keys that type or edit text. Bound on their own they would break typing, so a captured
 * shortcut made of just one of them needs a modifier (mirrors `standalone: false` in
 * src-tauri/src/native_keys.rs).
 */
export function isTypingKeyName(name: string): boolean {
  return (
    /^[A-Z0-9]$/.test(name) ||
    [
      'Space',
      'Enter',
      'Tab',
      'Backspace',
      'Delete',
      'Escape',
      'Up',
      'Down',
      'Left',
      'Right',
    ].includes(name) ||
    /^[/\\.,;'`\-=[\]]$/.test(name)
  )
}

/** A captured key set that is a single typing key (for example just `A`). */
export function capturedKeysNeedModifier(keys: string[]): boolean {
  return keys.length === 1 && isTypingKeyName(keys[0])
}

/**
 * Turn the keys from a native capture (names, press order) into a hotkey string.
 * The primary is the one non-modifier key; with several, the first that is not also a valid
 * modifier name (a typing key), else the last pressed; with none, the first key pressed.
 * The rest become modifiers. Key order does not matter for matching or conflicts.
 */
export function hotkeyFromCapturedKeys(keys: string[]): string | null {
  if (keys.length === 0) return null
  const nonModifiers = keys.filter((key) => !NATIVE_MODIFIER_KEYS.has(key))
  let primary: string
  if (nonModifiers.length === 0) primary = keys[0]
  else if (nonModifiers.length === 1) primary = nonModifiers[0]
  else
    primary =
      nonModifiers.find((key) => normalizeModifier(key) === null) ??
      nonModifiers[nonModifiers.length - 1]
  const rest = keys.filter((key) => key !== primary)
  const binding = bindingFromHotkey([...rest, primary].join('+'))
  return binding ? hotkeyFromBinding(binding) : null
}

function hotkeyKeyNames(value: string | string[]): string[] {
  // A bare "+" key would be split away; hotkeys never use it, so no special case.
  return Array.isArray(value)
    ? value
    : value
        .split('+')
        .map((part) => part.trim())
        .filter(Boolean)
}

/**
 * Plan `compact-key-labels`: a shortcut as short plain text, keeping the key order:
 * `displayHotkey('End+RightShift')` → `End + ⇧R`. Accepts a hotkey string or a list of key
 * names. For accessible names and tooltips use `describeHotkey`.
 */
export function displayHotkey(value: string | string[]): string {
  return hotkeyKeyNames(value).map(compactKeyLabel).join(' + ')
}

/** A shortcut with full key names: `describeHotkey('End+RightShift')` → `End + Right Shift`. */
export function describeHotkey(value: string | string[]): string {
  return hotkeyKeyNames(value).map(fullKeyLabel).join(' + ')
}

/**
 * The key names of a stored binding in rank order (special keys and modifiers first, the
 * typing key last), so `{modifiers: ["End"], primary: "RightShift"}` and
 * `{modifiers: ["RightShift"], primary: "End"}` both give `["End", "RightShift"]`.
 */
export function bindingKeyNames(binding: ShortcutBinding): string[] {
  if (isWindowsPlatform() && binding.pressOrder?.length) return binding.pressOrder
  // Win32 RegisterHotKey expects generic modifiers to be down before the primary key.
  if (
    isWindowsPlatform() &&
    binding.modifiers.every((key) =>
      ['Ctrl', 'Shift', 'Alt', 'Option', 'Super', 'Command'].includes(key),
    )
  ) {
    return [...binding.modifiers, binding.primary]
  }
  const rank = (key: string) => {
    const index = modifierOrder.indexOf(key)
    return index === -1 ? modifierOrder.length : index
  }
  return [...binding.modifiers, binding.primary].sort((a, b) => rank(a) - rank(b))
}

/** A stored binding as short plain text in rank order: `End + ⇧R`. */
export function displayBinding(binding: ShortcutBinding): string {
  if (isWindowsPlatform() && binding.pressOrder?.length) {
    return binding.pressOrder.map(compactKeyLabel).join(' → ')
  }
  return displayHotkey(bindingKeyNames(binding))
}

/** A stored binding with full key names in rank order: `End + Right Shift`. */
export function describeBinding(binding: ShortcutBinding): string {
  if (isWindowsPlatform() && binding.pressOrder?.length) {
    return binding.pressOrder.map(fullKeyLabel).join(' → ')
  }
  return describeHotkey(bindingKeyNames(binding))
}

export function bindingFromHotkey(value: string, pressOrder?: string[]): ShortcutBinding | null {
  const parts = value
    .split('+')
    .map((part) => part.trim())
    .filter(Boolean)
  if (parts.length === 0) return null

  const primary = normalizePrimary(parts[parts.length - 1])
  if (!primary) return null

  const modifiers: string[] = []
  const seen = new Set<string>()
  for (const part of parts.slice(0, -1)) {
    const modifier = normalizeModifier(part)
    if (!modifier) return null
    const semantic = modifier === 'Option' || modifier === 'Alt' ? 'Alt' : modifier
    if (seen.has(semantic) || modifier === primary) return null
    seen.add(semantic)
    modifiers.push(modifier)
  }

  modifiers.sort((a, b) => modifierOrder.indexOf(a) - modifierOrder.indexOf(b))
  if (!pressOrder?.length) return { primary, modifiers }
  const keys = [...modifiers, primary]
  const ordered = pressOrder.map((key) =>
    keys.find((candidate) => bindingKeyIdentity(candidate) === bindingKeyIdentity(key)),
  )
  if (ordered.length !== keys.length || new Set(ordered).size !== keys.length) return null
  const validOrder = ordered.filter((key) => key !== undefined)
  if (validOrder.length !== ordered.length || validOrder.length < 2) return null
  return { primary, modifiers, pressOrder: validOrder }
}

export function hotkeyFromBinding(binding: ShortcutBinding): string {
  return [...binding.modifiers, binding.primary].join('+')
}

const MAX_HOTKEY_BINDINGS_PER_ROLE = 3

function normalizeBinding(binding: ShortcutBinding | null | undefined): ShortcutBinding | null {
  if (!binding) return null
  return bindingFromHotkey(hotkeyFromBinding(binding), binding.pressOrder)
}

function bindingKeyIdentity(key: string): string {
  if (key === 'Option') return 'Alt'
  if (key === 'Command' || key === 'Meta') return 'Super'
  return key
}

/**
 * Identity for duplicate checks, preserving explicit press order when present.
 * Option/Alt and Command/Super are aliases.
 */
export function hotkeyBindingIdentity(binding: ShortcutBinding): string {
  if (binding.pressOrder?.length) return binding.pressOrder.map(bindingKeyIdentity).join('>')
  return [...binding.modifiers, binding.primary].map(bindingKeyIdentity).sort().join('+')
}

export function shortcutBindingsConflict(left: ShortcutBinding, right: ShortcutBinding): boolean {
  const ordered = left.pressOrder?.length ? left : right
  const legacy = ordered === left ? right : left
  if (!ordered.pressOrder?.length || legacy.pressOrder?.length || !isWindowsPlatform()) {
    return hotkeyBindingIdentity(left) === hotkeyBindingIdentity(right)
  }
  const sameKeys =
    hotkeyBindingIdentity({ ...ordered, pressOrder: undefined }) === hotkeyBindingIdentity(legacy)
  if (!sameKeys) return false
  const generic = legacy.modifiers.every((key) =>
    ['Ctrl', 'Shift', 'Alt', 'Super'].includes(bindingKeyIdentity(key)),
  )
  return !generic || ordered.pressOrder[ordered.pressOrder.length - 1] === legacy.primary
}

function normalizeBindingList(bindings: ShortcutBinding[] | null | undefined): ShortcutBinding[] {
  const normalized: ShortcutBinding[] = []
  const seen = new Set<string>()
  for (const binding of Array.isArray(bindings) ? bindings : []) {
    const next = normalizeBinding(binding)
    if (!next) continue
    const identity = hotkeyBindingIdentity(next)
    if (seen.has(identity)) continue
    seen.add(identity)
    normalized.push(next)
    if (normalized.length === MAX_HOTKEY_BINDINGS_PER_ROLE) break
  }
  return normalized
}

function normalizeHotkeyConfig(config: AppConfig, hotkeysValue: HotkeyConfig): HotkeyConfig {
  const hotkeys = hotkeysValue as HotkeyConfig & {
    dictationBindings?: ShortcutBinding[]
    askBindings?: ShortcutBinding[]
    translateBindings?: ShortcutBinding[]
  }
  const scalarDictation = normalizeBinding(hotkeys.dictation)
  const dictationBindings = normalizeBindingList(
    hotkeys.dictationBindings?.length
      ? hotkeys.dictationBindings
      : scalarDictation
        ? [scalarDictation]
        : [],
  )
  if (dictationBindings.length === 0) {
    dictationBindings.push(bindingFromHotkey(defaultDictationHotkey())!)
  }

  const hasAskList = Array.isArray(hotkeys.askBindings)
  const askBindings = normalizeBindingList(
    hasAskList ? hotkeys.askBindings : hotkeys.ask ? [hotkeys.ask] : [],
  )
  const hasTranslateList = Array.isArray(hotkeys.translateBindings)
  const translateBindings = normalizeBindingList(
    hasTranslateList ? hotkeys.translateBindings : hotkeys.translate ? [hotkeys.translate] : [],
  )

  return {
    holdShortcuts: [0, 1].map((index) => {
      const slot = hotkeys.holdShortcuts?.[index]
      return {
        binding: normalizeBinding(slot?.binding ?? null),
        polish: index === 1,
      }
    }) as [HoldShortcut, HoldShortcut],
    dictation: dictationBindings[0],
    ask: askBindings[0] ?? null,
    translate: translateBindings[0] ?? null,
    dictationBindings,
    askBindings,
    translateBindings,
    editSelection: normalizeBinding(hotkeys.editSelection),
    switchScene: normalizeBinding(hotkeys.switchScene),
    openApp: normalizeBinding(hotkeys.openApp),
    dictationMode:
      hotkeys.dictationMode === 'toggle'
        ? 'toggle'
        : hotkeys.dictationMode === 'hold'
          ? 'hold'
          : config.hotkey_mode === 'toggle'
            ? 'toggle'
            : defaultDictationHotkeyMode(),
    // Older configs have no field: they get the default. An explicit null stays off.
    switchLanguage:
      hotkeys.switchLanguage === undefined
        ? bindingFromHotkey(DEFAULT_SWITCH_LANGUAGE_HOTKEY)
        : normalizeBinding(hotkeys.switchLanguage),
  }
}

function hotkeyConfigFromLegacy(config: AppConfig): HotkeyConfig {
  const dictation = bindingFromHotkey(config.hotkey) ?? bindingFromHotkey(defaultDictationHotkey())!
  const ask = config.ask_hotkey.trim()
    ? (bindingFromHotkey(config.ask_hotkey) ?? bindingFromHotkey(defaultAskHotkey()))
    : null
  const existingTranslate =
    config.hotkeys?.translate ??
    (defaultTranslateHotkey() ? bindingFromHotkey(defaultTranslateHotkey()!) : null)
  const translateBindings = normalizeBindingList(
    config.hotkeys?.translateBindings?.length
      ? config.hotkeys.translateBindings
      : existingTranslate
        ? [existingTranslate]
        : [],
  )
  return normalizeHotkeyConfig(config, {
    dictation,
    ask,
    translate: translateBindings[0] ?? null,
    dictationBindings: [dictation],
    askBindings: ask ? [ask] : [],
    translateBindings,
    editSelection: config.hotkeys?.editSelection ?? null,
    switchScene: config.hotkeys?.switchScene ?? null,
    openApp: config.hotkeys?.openApp ?? null,
    // Left undefined for older configs, so normalizeHotkeyConfig fills in the default.
    switchLanguage: config.hotkeys?.switchLanguage as ShortcutBinding | null,
    dictationMode:
      config.hotkey_mode === 'toggle'
        ? 'toggle'
        : config.hotkey_mode === 'hold'
          ? 'hold'
          : defaultDictationHotkeyMode(),
  })
}

function syncLegacyHotkeysToTyped(config: AppConfig): AppConfig {
  return { ...config, hotkeys: hotkeyConfigFromLegacy(config) }
}

function syncTypedHotkeysToLegacy(config: AppConfig): AppConfig {
  const hotkeys = config.hotkeys
    ? normalizeHotkeyConfig(config, config.hotkeys)
    : hotkeyConfigFromLegacy(config)
  return {
    ...config,
    hotkey: hotkeyFromBinding(hotkeys.dictation),
    ask_hotkey: hotkeys.ask ? hotkeyFromBinding(hotkeys.ask) : '',
    hotkey_mode: hotkeys.dictationMode,
    hotkeys,
  }
}

/** Canonical, supported, unique codes, at most three (plain `zh` becomes `zh-Hans`). */
export function normalizeTranslationTargets(targets: string[]): string[] {
  const normalized: string[] = []
  for (const value of targets) {
    const code = canonicalTranslationCode(value)
    if (!code || normalized.includes(code)) continue
    normalized.push(code)
    if (normalized.length === MAX_TRANSLATION_TARGETS) break
  }
  return normalized
}

/**
 * Keeps `translation` and the legacy `target_lang` in step. Plan `tutorial-one-page`: the list may
 * be empty after clearing the targets; the active target is then ''.
 */
function syncTranslationConfig(previous: AppConfig, partial: Partial<AppConfig>): AppConfig {
  const merged = { ...previous, ...partial }
  if (partial.translation) {
    const targets = normalizeTranslationTargets(partial.translation.targets)
    const requestedActive = canonicalTranslationCode(partial.translation.active_target)
    const activeTarget =
      requestedActive && targets.includes(requestedActive) ? requestedActive : (targets[0] ?? '')
    return {
      ...merged,
      target_lang: activeTarget,
      translation: {
        targets,
        active_target: activeTarget,
        languages: partial.translation.languages ?? previous.translation?.languages ?? {},
      },
    }
  }

  if ('target_lang' in partial) {
    const activeTarget =
      canonicalTranslationCode(partial.target_lang ?? '') ??
      canonicalTranslationCode(previous.translation?.active_target ?? '')
    if (!activeTarget) return { ...merged, target_lang: previous.translation?.active_target ?? '' }
    const targets = normalizeTranslationTargets(previous.translation?.targets ?? [activeTarget])
    if (!targets.includes(activeTarget)) {
      if (targets.length === MAX_TRANSLATION_TARGETS) targets[targets.length - 1] = activeTarget
      else targets.push(activeTarget)
    }
    return {
      ...merged,
      target_lang: activeTarget,
      translation: {
        targets,
        active_target: activeTarget,
        languages: previous.translation?.languages ?? {},
      },
    }
  }

  const current = merged.translation
  if (!current) {
    const activeTarget = canonicalTranslationCode(merged.target_lang) ?? ''
    return {
      ...merged,
      target_lang: activeTarget,
      translation: { targets: activeTarget ? [activeTarget] : [], active_target: activeTarget },
    }
  }
  return merged
}

function syncHotkeyConfig(previous: AppConfig, partial: Partial<AppConfig>): AppConfig {
  const merged = syncTranslationConfig(previous, partial)
  if (partial.hotkeys) {
    const hotkeys = { ...partial.hotkeys }
    const listsChanged =
      JSON.stringify(hotkeys.dictationBindings) !==
        JSON.stringify(previous.hotkeys.dictationBindings) ||
      JSON.stringify(hotkeys.askBindings) !== JSON.stringify(previous.hotkeys.askBindings) ||
      JSON.stringify(hotkeys.translateBindings) !==
        JSON.stringify(previous.hotkeys.translateBindings)
    if (!listsChanged) {
      if (JSON.stringify(hotkeys.dictation) !== JSON.stringify(previous.hotkeys.dictation)) {
        hotkeys.dictationBindings = [
          hotkeys.dictation,
          ...(hotkeys.dictationBindings ?? []).slice(1),
        ]
      }
      if (JSON.stringify(hotkeys.ask) !== JSON.stringify(previous.hotkeys.ask)) {
        hotkeys.askBindings = hotkeys.ask
          ? [hotkeys.ask, ...(hotkeys.askBindings ?? []).slice(1)]
          : []
      }
      if (JSON.stringify(hotkeys.translate) !== JSON.stringify(previous.hotkeys.translate)) {
        hotkeys.translateBindings = hotkeys.translate
          ? [hotkeys.translate, ...(hotkeys.translateBindings ?? []).slice(1)]
          : []
      }
    }
    return syncTypedHotkeysToLegacy({ ...merged, hotkeys })
  }
  if ('hotkey' in partial || 'ask_hotkey' in partial) {
    return syncLegacyHotkeysToTyped(merged)
  }
  if ('hotkey_mode' in partial && merged.hotkeys) {
    return syncTypedHotkeysToLegacy({
      ...merged,
      hotkeys: { ...merged.hotkeys, dictationMode: merged.hotkey_mode },
    })
  }
  return merged.hotkeys ? merged : syncLegacyHotkeysToTyped(merged)
}

/** Onboarding step index of the Dictate tutorial, the first step of the shortcut tour. */
export const SHORTCUT_TOUR_FIRST_STEP = 7

const defaultConfig: AppConfig = {
  speech_presets: BUILTIN_SPEECH_PRESETS.map((preset) => ({ ...preset })),
  active_speech_preset_id: BUILTIN_SPEECH_PRESET.id,
  ai_presets: BUILTIN_AI_PRESETS.map((preset) => ({ ...preset, extra_request_fields: {} })),
  active_ai_preset_id: BUILTIN_AI_PRESET.id,
  polish_enabled: true,
  context_adaptation_enabled: true,
  voice_routing_flags: {
    draft_insert: true,
    rewrite_selection: true,
    translate_selection: true,
    search: true,
  },
  polish_style: 'clean',
  polish_custom_prompt: '',
  polish_chinese_script: 'preserve',
  custom_scenes: [],
  system_scene_overrides: [],
  active_scene: null,
  family_scene_assignments: [],
  translate_enabled: false,
  target_lang: 'zh-Hant-HK',
  translation: { targets: ['zh-Hant-HK'], active_target: 'zh-Hant-HK', languages: {} },
  hotkey: defaultDictationHotkey(),
  ask_hotkey: defaultAskHotkey(),
  hotkey_mode: defaultDictationHotkeyMode(),
  hotkeys: {
    dictation: bindingFromHotkey(defaultDictationHotkey())!,
    ask: bindingFromHotkey(defaultAskHotkey()),
    translate: defaultTranslateHotkey() ? bindingFromHotkey(defaultTranslateHotkey()!) : null,
    dictationBindings: [bindingFromHotkey(defaultDictationHotkey())!],
    askBindings: [bindingFromHotkey(defaultAskHotkey())!],
    translateBindings: defaultTranslateHotkey()
      ? [bindingFromHotkey(defaultTranslateHotkey()!)!]
      : [],
    editSelection: null,
    switchScene: null,
    openApp: null,
    dictationMode: defaultDictationHotkeyMode(),
    switchLanguage: bindingFromHotkey(DEFAULT_SWITCH_LANGUAGE_HOTKEY),
  },
  output_mode: isWindowsPlatform() ? 'clipboard' : 'keyboard',
  insertion_strategy: isWindowsPlatform() ? 'clipboardPaste' : 'auto',
  restore_clipboard_after_paste: true,
  paste_shortcut: 'ctrlV',
  windows_sendinput_newline_mode: 'enter',
  windows_paste_default_migrated: isWindowsPlatform(),
  streaming_insert_enabled: false,
  cursor_context_enabled: false,
  theme: 'system',
  auto_start: true,
  close_to_tray: true,
  start_minimized: false,
  max_recording_seconds: 600,
  ui_language: 'en',
  si_mode: false,
  input_device: '',
  show_in_dock: true,
  mute_output_while_recording: false,
  mvad_enabled: true,
  auto_update: true,
  hands_free: { enabled: false, wake_name: 'Sam', sensitivity: 'normal', action: 'dictate' },
  builtin_ai_language_slots: true,
  builtin_ai_backend: 'auto',
  builtin_speech_backend: 'auto',
  builtin_presets_version: 1,
  shortcut_tour_completed: false,
  shortcut_tour_prompt_dismissed: false,
  measure_typing_speed: true,
  web_search: { provider: 'none', base_url: '' },
  your_languages: null,
  dismissed_language_setup: null,
}

export const useAppStore = create<AppState>((set) => ({
  pipelineState: 'idle',
  setPipelineState: (pipelineState) => set({ pipelineState }),
  activeVoiceMode: null,
  setActiveVoiceMode: (activeVoiceMode) => set({ activeVoiceMode }),
  askSelectionPreview: null,
  setAskSelectionPreview: (askSelectionPreview) => set({ askSelectionPreview }),
  askHandsFreeAction: null,
  setAskHandsFreeAction: (askHandsFreeAction) => set({ askHandsFreeAction }),
  askStage: 'thinking',
  askSearched: false,
  setAskStage: (askStage) =>
    set((s) => ({ askStage, askSearched: s.askSearched || askStage === 'searching' })),

  audioVolume: 0,
  setAudioVolume: (audioVolume) => set({ audioVolume }),
  partialTranscript: '',
  setPartialTranscript: (partialTranscript) => set({ partialTranscript }),
  finalTranscript: '',
  setFinalTranscript: (finalTranscript) => set({ finalTranscript }),
  polishedText: '',
  setPolishedText: (polishedText) => set({ polishedText }),
  appendPolishedChunk: (chunk) => set((s) => ({ polishedText: s.polishedText + chunk })),
  recordingDuration: 0,
  setRecordingDuration: (recordingDuration) => set({ recordingDuration }),
  recordingDeadline: null,
  setRecordingDeadline: (recordingDeadline) => set({ recordingDeadline }),
  targetApp: '',
  setTargetApp: (targetApp) => set({ targetApp }),
  lastInsertResult: null,
  setLastInsertResult: (lastInsertResult) => set({ lastInsertResult }),
  lastContext: null,
  setLastContext: (lastContext) => set({ lastContext }),
  copyOffer: null,
  setCopyOffer: (copyOffer) => set({ copyOffer }),
  typingNudge: false,
  setTypingNudge: (typingNudge) => set({ typingNudge }),
  quietFade: false,
  setQuietFade: (quietFade) => set({ quietFade }),

  config: defaultConfig,
  setConfig: (config) => set((s) => ({ config: syncHotkeyConfig(s.config, config) })),
  updateConfig: (partial) =>
    set((s) => ({
      config: syncHotkeyConfig(s.config, invalidateEditedPresets(s.config, partial)),
    })),
  applyPersistedConfigPatch: (patch) =>
    set((s) => ({
      config: syncHotkeyConfig(s.config, patch),
      savedConfig: s.savedConfig ? syncHotkeyConfig(s.savedConfig, patch) : s.savedConfig,
    })),
  applyPersistedTranslationLanguages: (languages) =>
    set((s) => ({
      config: { ...s.config, translation: { ...s.config.translation, languages } },
      savedConfig: s.savedConfig
        ? { ...s.savedConfig, translation: { ...s.savedConfig.translation, languages } }
        : s.savedConfig,
    })),

  dictionary: [],
  setDictionary: (dictionary) => set({ dictionary }),
  correctionRules: [],
  setCorrectionRules: (correctionRules) => set({ correctionRules }),

  onboardingCompleted: false,
  setOnboardingCompleted: (onboardingCompleted) => set({ onboardingCompleted }),
  onboardingStep: 0,
  setOnboardingStep: (onboardingStep) => set({ onboardingStep }),
  onboardingTour: false,
  holdSetup: false,
  startHoldSetup: () =>
    set({
      holdSetup: true,
      onboardingTour: true,
      onboardingCompleted: false,
    }),
  startShortcutTour: () =>
    set({
      holdSetup: false,
      onboardingTour: true,
      onboardingStep: SHORTCUT_TOUR_FIRST_STEP,
      onboardingCompleted: false,
    }),

  capsuleExpanded: false,
  setCapsuleExpanded: (capsuleExpanded) => set({ capsuleExpanded }),

  sttTestStatus: 'idle',
  setSttTestStatus: (sttTestStatus) => set({ sttTestStatus }),
  llmTestStatus: 'idle',
  setLlmTestStatus: (llmTestStatus) => set({ llmTestStatus }),

  sttLatencyMs: null,
  setSttLatencyMs: (sttLatencyMs) => set({ sttLatencyMs }),
  llmLatencyMs: null,
  setLlmLatencyMs: (llmLatencyMs) => set({ llmLatencyMs }),

  speechHealth: null,
  setSpeechHealth: (speechHealth) => set({ speechHealth }),
  aiHealth: null,
  setAiHealth: (aiHealth) => set({ aiHealth }),
  searchHealth: null,
  setSearchHealth: (searchHealth) => set({ searchHealth }),

  pipelineError: null,
  pipelineErrorAction: null,
  setPipelineError: (pipelineError, action = null) =>
    set({ pipelineError, pipelineErrorAction: pipelineError === null ? null : action }),

  accessibilityTrusted: true,
  setAccessibilityTrusted: (accessibilityTrusted) => set({ accessibilityTrusted }),
  accountWarning: null,
  chooseModelsAgain: false,
  remoteModels: null,
  accountProfile: null,
  accountUsage: null,
  platformCapabilities: null,
  setPlatformCapabilities: (platformCapabilities) => set({ platformCapabilities }),
  hotkeyRegistrationError: null,
  setHotkeyRegistrationError: (hotkeyRegistrationError) => set({ hotkeyRegistrationError }),

  contextMenuOpen: false,
  setContextMenuOpen: (contextMenuOpen) => set({ contextMenuOpen }),
  contextMenuReady: false,
  setContextMenuReady: (contextMenuReady) => set({ contextMenuReady }),

  resetRecording: () =>
    set({
      audioVolume: 0,
      partialTranscript: '',
      finalTranscript: '',
      polishedText: '',
      recordingDuration: 0,
      recordingDeadline: null,
    }),

  savedConfig: null,
  setSavedConfig: (savedConfig) => set({ savedConfig }),
  resetConfig: () => set((s) => (s.savedConfig ? { config: { ...s.savedConfig } } : {})),
}))

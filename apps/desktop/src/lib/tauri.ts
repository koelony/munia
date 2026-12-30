import { invoke } from '@tauri-apps/api/core'
import type {
  AppConfig,
  AiPreset,
  SpeechPreset,
  DictionaryEntry,
  CorrectionRule,
  PlatformCapabilities,
  TranslationConfig,
  TranslationLanguageSettings,
  ContextFamily,
  FamilySceneAssignment,
  BrowserAccessStatus,
  BrowserTarget,
} from '../stores/appStore'
import type { RunTiming } from './speed'
import type { SpeedSummary } from './speedStats'

// Pipeline commands
export async function startRecording(): Promise<void> {
  return invoke('start_recording')
}

export async function stopRecording(): Promise<void> {
  return invoke('stop_recording')
}

export async function abortRecording(): Promise<void> {
  return invoke('abort_recording')
}

/** Plan `copy-when-no-field`: the Copy pill's Copy button; puts the held result on the clipboard.
/** */
export async function copyOfferToClipboard(): Promise<void> {
  return invoke('copy_offer_to_clipboard')
}

/** Plan `copy-when-no-field`: the Copy pill closed; the backend drops the held result. */
export async function dismissCopyOffer(): Promise<void> {
  return invoke('dismiss_copy_offer')
}

/**
 * Plans `speed-board` and `speed-by-preset`: the kept runs' step timings (durations only, kept in
 * the app data folder), oldest first, for Insights on Home.
 */
export async function getRunTimings(): Promise<RunTiming[]> {
  return invoke('get_run_timings')
}

/** Plan `speed-by-preset`: Settings → System → "Clear insights data" deletes the kept timings. */
export async function clearRunTimings(): Promise<void> {
  return invoke('clear_run_timings')
}

/** Plan `typing-speed-and-nudge`: speaking and typing speed for Insights. */
export async function getSpeedStats(): Promise<SpeedSummary> {
  return invoke('get_speed_stats')
}

/** Plan `typing-speed-and-nudge`: Settings → "Reset speed stats". */
export async function resetSpeedStats(): Promise<void> {
  return invoke('reset_speed_stats')
}

/**
 * Plan `typing-speed-and-nudge`: the typing nudge closed. With `forever` ("Don't show again") it
 * never shows again.
 */
export async function dismissTypingNudge(forever: boolean): Promise<void> {
  return invoke('dismiss_typing_nudge', { forever })
}

export async function setActiveTranslationTarget(code: string): Promise<TranslationConfig> {
  return invoke('set_active_translation_target', { code })
}

/**
 * Moves a running Translate recording to its next language, like the Switch language key (plan
 * `translate-pill-and-keys`: clicking the language name on the pill).
 */
export async function cycleTranslationTarget(): Promise<TranslationConfig> {
  return invoke('cycle_translation_target')
}

/**
 * Plan `translation-language-presets`: the built-in translation instructions of every language,
 * by code.
 */
export async function getTranslationLanguageDefaults(): Promise<Record<string, string>> {
  return invoke('get_translation_language_defaults')
}

// ─── Plan `language-prompt-library`: language presets from the repository ───

/** One preset in the Browse list. */
export interface PresetListing {
  id: string
  name: string
  tier: 'official' | 'community' | string
  summary: string
  languages: string[]
  /** The regional note used for this language ("notes for en-GB"). */
  variant: string | null
  version: number
  authors: string[]
  model_hint: string | null
  downloaded: boolean
}

export interface PresetList {
  presets: PresetListing[]
  related: string[]
  offline: boolean
}

/** A preset rendered for one language. */
export interface PresetDetail {
  id: string
  name: string
  tier: string
  summary: string
  version: number
  sha256: string
  authors: string[]
  model_hint: string | null
  text: string
  variant: string | null
  detect_codes: string[]
  hints: string[]
  require_hint: boolean
  applies_to: string[]
}

export interface AutoUpdateRecord {
  id: string
  from: number
  to: number
  /** Unix seconds. */
  at: number
}

export interface LibraryStatus {
  latest: Record<string, { version: number; sha256: string }>
  updates: Record<string, AutoUpdateRecord>
}

/** Browse: refreshes the library index and lists the presets for `code`. */
export async function listLanguagePresets(code: string): Promise<PresetList> {
  return invoke('list_language_presets', { code })
}

/** Preview: downloads and verifies preset `id` if needed, rendered for `code`. */
export async function downloadLanguagePreset(id: string, code: string): Promise<PresetDetail> {
  return invoke('download_language_preset', { id, code })
}

/** A stored version of a preset, rendered for `code`; null when missing or damaged. */
export async function loadLanguagePreset(
  id: string,
  sha256: string,
  code: string,
): Promise<PresetDetail | null> {
  return invoke('load_language_preset', { id, sha256, code })
}

/** Newest versions from the cached index and the automatic updates (no network). */
export async function getLanguageLibraryStatus(): Promise<LibraryStatus> {
  return invoke('get_language_library_status')
}

export type AppMatcherType = 'native_bundle_id' | 'native_executable' | 'exact_web_host'

export interface MappingCandidateView {
  generation: number
  matcherType: AppMatcherType
  displayValue: string
  suggestedLabel: string
  currentFamily: ContextFamily
  iconKey: string
}

export interface CustomAppMappingView {
  id: string
  label: string
  matcherType: AppMatcherType
  displayValue: string
  family: ContextFamily
  sceneId: string | null
  enabled: boolean
  iconKey: string
}

export interface SaveCustomAppMappingInput {
  candidateGeneration: number
  label: string
  family: ContextFamily
  sceneId: string | null
}

export interface UpdateCustomAppMappingInput {
  id: string
  label: string
  family: ContextFamily
  sceneId: string | null
  enabled: boolean
}

export async function getLatestMappingCandidate(): Promise<MappingCandidateView | null> {
  return invoke('get_latest_mapping_candidate')
}

export async function listCustomAppMappings(): Promise<CustomAppMappingView[]> {
  return invoke('list_custom_app_mappings')
}

export async function saveCustomAppMapping(
  input: SaveCustomAppMappingInput,
): Promise<CustomAppMappingView> {
  return invoke('save_custom_app_mapping', { input })
}

export async function updateCustomAppMapping(
  input: UpdateCustomAppMappingInput,
): Promise<CustomAppMappingView> {
  return invoke('update_custom_app_mapping', { input })
}

export async function setCustomAppMappingEnabled(id: string, enabled: boolean): Promise<void> {
  return invoke('set_custom_app_mapping_enabled', { id, enabled })
}

export async function deleteCustomAppMapping(id: string): Promise<void> {
  return invoke('delete_custom_app_mapping', { id })
}

export async function resetCustomAppMappings(): Promise<void> {
  return invoke('reset_custom_app_mappings')
}

export async function setFamilySceneAssignment(
  family: ContextFamily,
  sceneId: string | null,
): Promise<FamilySceneAssignment[]> {
  return invoke('set_family_scene_assignment', { input: { family, sceneId } })
}

export async function requestBrowserAccess(target: BrowserTarget): Promise<BrowserAccessStatus> {
  return invoke('request_browser_access', { target })
}

// Config commands
export async function getConfig(): Promise<AppConfig> {
  return invoke('get_config')
}

export async function updateConfig(config: AppConfig): Promise<void> {
  return invoke('update_config', { config })
}

export interface CredentialStatus {
  namespace: string
  provider: string
  hasSecret: boolean
  updatedAt: string | null
  storage: 'unavailable' | 'os-vault' | 'session-only' | 'legacy-warning'
}

export async function getCredentialStatus(
  namespace: 'stt' | 'llm',
  provider: string,
): Promise<CredentialStatus> {
  return invoke('get_credential_status', { namespace, provider })
}

export async function readCredential(
  namespace: 'stt' | 'llm',
  provider: string,
): Promise<string | null> {
  return invoke('read_credential', { namespace, provider })
}

export async function setCredential(
  namespace: 'stt' | 'llm',
  provider: string,
  value: string,
): Promise<void> {
  return invoke('set_credential', { namespace, provider, value })
}

export async function clearCredential(namespace: 'stt' | 'llm', provider: string): Promise<void> {
  return invoke('clear_credential', { namespace, provider })
}

export async function getPlatformCapabilities(): Promise<PlatformCapabilities> {
  return invoke('get_platform_capabilities')
}

export async function getHotkeyRegistrationError(): Promise<string | null> {
  return invoke('get_hotkey_registration_error')
}

export interface HotkeyBindingStatus {
  value: string
  valid: boolean
}

export type HotkeyAdapter = 'tauriGlobalShortcut' | 'nativeHook' | 'unavailable'
export type HotkeyInstallState = 'starting' | 'installed' | 'failed' | 'disabled'
export type HotkeyRole =
  | 'dictation'
  | 'ask'
  | 'translate'
  | 'editSelection'
  | 'switchScene'
  | 'openApp'

export interface HotkeyStatusError {
  code: string
  message: string
}

export interface HotkeyRoleStatus {
  role: HotkeyRole | string
  index: number
  display: string
  backend: HotkeyAdapter
  valid: boolean
  conflictWith: { role: HotkeyRole | string; index: number } | null
  adapter: HotkeyAdapter
  state: HotkeyInstallState
  message: string | null
  lastError: HotkeyStatusError | null
}

export interface HotkeyCapability {
  platform: 'macos' | 'windows' | 'linux' | 'unknown' | string
  sessionType: 'wayland' | 'x11' | 'unknown' | string
  supportsGlobalHotkey: boolean
  supportsHoldMode: boolean
  supportsReleasedEdge: boolean
  supportsSideSpecificModifiers: boolean
  requiresAccessibilityPermission: boolean
  statusHint: string | null
}

export interface HotkeyStatus {
  dictation: HotkeyBindingStatus
  ask: HotkeyBindingStatus
  conflict: boolean
  registration_error: string | null
  roles: HotkeyRoleStatus[]
  capability: HotkeyCapability
}

export async function getHotkeyStatus(): Promise<HotkeyStatus> {
  return invoke('get_hotkey_status')
}

export type DiagnosticStatus = 'ok' | 'warning' | 'error' | 'notApplicable' | 'checking'

export interface DiagnosticRow {
  id: 'microphone' | 'accessibility' | 'hotkey' | 'clipboard' | 'insertion' | 'platform' | string
  status: DiagnosticStatus
  message: string
  action: string | null
  lastCheckedAt: string
}

export interface SystemDiagnosticsReport {
  checkedAt: string
  rows: DiagnosticRow[]
}

export async function getSystemDiagnostics(): Promise<SystemDiagnosticsReport> {
  return invoke('get_system_diagnostics')
}

// Preset tests. Each sends one small real request and returns the round-trip time in
// milliseconds, or rejects with an error string. An empty apiKey makes the backend use the
// key saved in the Keychain for that preset id.
export async function testSpeechPreset(preset: SpeechPreset, apiKey: string): Promise<number> {
  return invoke('test_speech_preset', { preset, apiKey })
}

export async function testAiPreset(preset: AiPreset, apiKey: string): Promise<number> {
  return invoke('test_ai_preset', { preset, apiKey })
}

// ─── Plan `quick-speech-setup`: Quick speech setup (built-in whisper.cpp) ───

export type SpeechSetupPhase = 'idle' | 'downloading' | 'verifying' | 'testing' | 'ready' | 'error'

/** Why a Quick setup stopped. Mirrors `DownloadError` in `stt/models.rs`. */
export type SpeechSetupError =
  | { code: 'network'; reason: string }
  | { code: 'disk_space'; neededBytes: number; availableBytes: number }
  | { code: 'checksum' }
  | { code: 'cancelled' }
  | { code: 'io'; reason: string }
  | { code: 'load'; reason: string }
  /** Plan `ai-polish-setup`: this copy of Munia has no llama-server, so Built-in AI cannot run.
  /** */
  | { code: 'server_missing' }

/** Payload of `speech-setup:status` and the result of `get_speech_setup_status`. */
export interface SpeechSetupStatus {
  modelId: string | null
  phase: SpeechSetupPhase
  downloadedBytes: number
  totalBytes: number
  bytesPerSecond: number
  error: SpeechSetupError | null
  /** How long the automatic test took once the model was ready (ms); null before that. */
  testMs?: number | null
}

export interface SpeechModelInfo {
  id: string
  /** The installed file when the model is installed, else the file a download gets. */
  fileName: string
  sizeBytes: number
  installed: boolean
  /** Plan `faster-cantonese-models`: only an earlier version is installed; Update gets the current one. */
  updateAvailable: boolean
}

export async function getSpeechSetupStatus(): Promise<SpeechSetupStatus> {
  return invoke('get_speech_setup_status')
}

/** Starts the download and setup in the backend; progress arrives as events. */
export async function startSpeechSetup(modelId?: string): Promise<void> {
  return invoke('start_speech_setup', { modelId: modelId ?? null })
}

export async function cancelSpeechSetup(): Promise<boolean> {
  return invoke('cancel_speech_setup')
}

/** Plan `hands-free-mode`: the listener's state, as `hands_free::runtime::ListenerStatus`. */
export type HandsFreeListener = 'off' | 'needsModel' | 'listening' | 'micError' | 'micNotResponding'

/** Result of `get_hands_free_status`. */
export interface HandsFreeStatus {
  listener: HandsFreeListener
  modelInstalled: boolean
  modelSizeBytes: number
  setup: SpeechSetupStatus
}

/** Event with the wake model download's `SpeechSetupStatus`. */
export const HANDS_FREE_SETUP_EVENT = 'hands-free:setup'

export async function getHandsFreeStatus(): Promise<HandsFreeStatus> {
  return invoke('get_hands_free_status')
}

/** Downloads the wake model in the backend; progress arrives as `HANDS_FREE_SETUP_EVENT`. */
export async function downloadHandsFreeModel(): Promise<void> {
  return invoke('download_hands_free_model')
}

export async function cancelHandsFreeModelDownload(): Promise<boolean> {
  return invoke('cancel_hands_free_model_download')
}

export async function listSpeechModels(): Promise<SpeechModelInfo[]> {
  return invoke('list_speech_models')
}

export async function deleteSpeechModel(modelId: string): Promise<void> {
  return invoke('delete_speech_model', { modelId })
}

// ─── Plan `two-tab-speech`: which built-in models this Mac runs well ───

export type ChipKind = 'apple_silicon' | 'intel' | 'windows_gpu' | 'windows_cpu' | 'unknown'

/** Why the larger model is not offered. Mirrors `LeftOutReason` in `stt/hardware.rs`. */
export type ModelLeftOutReason =
  | 'needs_apple_silicon'
  | 'needs_gpu'
  | 'needs_vram'
  | 'needs_memory'
  | 'needs_disk_space'

export interface OfferedModel {
  id: string
  sizeBytes: number
  /** The first of two cards; selected by default. */
  recommended: boolean
}

/** Result of `get_speech_hardware` (and, with `serverAvailable`, of `get_ai_hardware`). */
export interface SpeechHardwareCheck {
  hardware: {
    chipKind: ChipKind
    chipName: string
    memoryBytes: number
    freeBytes: number
    /** Windows only: DXGI adapter description. */
    gpuName?: string
    /** Windows only: DXGI DedicatedVideoMemory in bytes. */
    vramBytes?: number
    /** Windows only: DXGI SharedSystemMemory in bytes. */
    sharedGpuMemoryBytes?: number
  }
  offer: {
    models: OfferedModel[]
    leftOut: ModelLeftOutReason | null
    /** Set when no model fits on the disk: the free space the smallest one needs. */
    neededBytes: number | null
  }
  /** AI only (plan `ai-polish-setup`): false when this copy of Munia has no llama-server. */
  serverAvailable?: boolean
}

/** Reads the chip, memory and free disk space, and the models this Mac is offered. */
export async function getSpeechHardware(): Promise<SpeechHardwareCheck> {
  return invoke('get_speech_hardware')
}

// ─── Plan `ai-polish-setup`: Built-in AI setup (llama-server started by Munia) ───
// Same shapes as the speech setup; progress arrives as `ai-setup:status` events.

export async function getAiSetupStatus(): Promise<SpeechSetupStatus> {
  return invoke('get_ai_setup_status')
}

export async function startAiSetup(modelId?: string): Promise<void> {
  return invoke('start_ai_setup', { modelId: modelId ?? null })
}

export async function cancelAiSetup(): Promise<boolean> {
  return invoke('cancel_ai_setup')
}

export async function listAiModels(): Promise<SpeechModelInfo[]> {
  return invoke('list_ai_models')
}

export async function deleteAiModel(modelId: string): Promise<void> {
  return invoke('delete_ai_model', { modelId })
}

export async function getAiHardware(): Promise<SpeechHardwareCheck> {
  return invoke('get_ai_hardware')
}

// Hotkey
export async function updateHotkey(hotkey: string): Promise<void> {
  return invoke('update_hotkey', { hotkey })
}

export async function updateAskHotkey(hotkey: string): Promise<void> {
  return invoke('update_ask_hotkey', { hotkey })
}

export async function pauseHotkey(): Promise<void> {
  return invoke('pause_hotkey')
}

export async function resumeHotkey(): Promise<void> {
  return invoke('resume_hotkey')
}

/**
 * Shortcut roles the backend lets run (plan `onboarding-shortcut-gate`), named as the backend's
 * `HotkeyRole::as_str` writes them.
 */
export type GatedShortcutRole = 'hold' | 'dictation' | 'translate' | 'switchLanguage' | 'ask'

/** `'all'` for normal use, or the roles the current onboarding page allows (may be empty). */
export type ShortcutGate = 'all' | GatedShortcutRole[]

/** Tells the backend which shortcut roles may run now. Escape to cancel is never gated. */
export async function setShortcutGate(allowed: ShortcutGate): Promise<void> {
  return invoke('set_shortcut_gate', { allowed })
}

// Ask Anything
export async function askAnything(question: string): Promise<string> {
  return invoke('ask_anything', { question: question.trim() })
}

export async function showAskWindow(): Promise<void> {
  return invoke('show_ask_window')
}

export async function startAskFlow(): Promise<void> {
  return invoke('start_ask_flow')
}

export type VoiceIntentKind =
  | 'dictate_insert'
  | 'draft_insert'
  | 'rewrite_selection'
  | 'translate_insert'
  | 'translate_selection'
  | 'ask_selection'
  | 'open_question'
  | 'search'

export type VoiceOutputPlacement =
  | 'insert_at_cursor'
  | 'replace_selection'
  | 'popup_answer'
  | 'open_url'

export type VoiceExecutionFallbackReason =
  | 'feature_disabled'
  | 'empty_output'
  | 'target_changed'
  | 'selection_lost'
  | 'focus_restore_failed'
  | 'output_failed'

export type AskResultOutput =
  | 'popupAnswer'
  | 'openedSearch'
  | 'insertedText'
  | 'selectionReview'
  | 'copiedFallback'
  // Plan `ask-translate-and-live-questions`: the question needs live information; the panel offers
  // Answer anyway.
  | 'needsLiveInfo'
  // Plan `translate-selection-panel`: the highlight's translation, shown in the panel with Copy
  // and Replace the highlight.
  | 'translation'

export interface AskDictationResult {
  question: string
  answer: string
  intent: VoiceIntentKind
  output: AskResultOutput
  usedSelectedText: boolean
  selectedTextTruncated: boolean
  searchProvider: string | null
  requestedPlacement: VoiceOutputPlacement
  actualPlacement: VoiceOutputPlacement | null
  fallbackReason: VoiceExecutionFallbackReason | null
  /** Answered with "Answer anyway" for a live question: may be out of date. */
  mayBeOutOfDate: boolean
  /** Plan `ask-web-search`: the web pages a live answer came from (empty without a search). */
  sources?: AskSource[]
  /** Plan `ask-web-search`: for `needsLiveInfo`, why the web was not used. */
  liveSearch?: LiveSearchState | null
  /**
   * Plan `ask-read-pages`: the web search worked, but no answer could be confirmed from it.
   * `answer` is empty; the panel says so and shows `sources`.
   */
  unconfirmed?: boolean
  /** Plan `translate-selection-panel`: for `translation`, the language code it went into. */
  translationTarget?: string | null
}

/** Plan `ask-web-search`: one web page under an answer; `number` is its `[n]` in the answer. */
export interface AskSource {
  number: number
  title: string
  url: string
  /** The search result's snippet, shown on the source's card. */
  snippet: string
}

/** Plan `ask-web-search`: the largest Ask panel on the current screen, in points. */
export interface AskPanelLimits {
  maxWidth: number
  maxHeight: number
}

export type LiveSearchState = 'notConfigured' | 'failed' | 'noResults'

export interface AskDictationStartResult {
  usedSelectedText: boolean
  selectedTextTruncated: boolean
  /** Plan `ask-panel-above-pill`: the start of the highlight for the pill's chip. */
  selectedTextPreview?: string | null
}

/**
 * Plan `ask-panel-above-pill`: the start of the highlighted text (or null) that the Ask pill shows
 * as a chip while it listens.
 */
export const ASK_SELECTION_PREVIEW_EVENT = 'ask:selection_preview'
/**
 * Plan `hands-free-mode`: sent as an Ask run starts; for a run the wake phrase started, what it
 * does by default ("dictate" or "ask"), else null.
 */
export const ASK_HANDS_FREE_EVENT = 'ask:hands_free'

export type PendingAskMessage =
  | { kind: 'result'; payload: AskDictationResult }
  | { kind: 'recordingStarted'; payload: AskDictationStartResult }
  | { kind: 'error'; payload: string }

export async function startAskDictation(): Promise<AskDictationStartResult> {
  return invoke('start_ask_dictation')
}

/** `stopAskDictation` rejects with this when Escape cancelled Ask while it was thinking. */
export const ASK_CANCELLED_ERROR = 'ask_cancelled'

export async function stopAskDictation(): Promise<AskDictationResult> {
  return invoke('stop_ask_dictation')
}

export async function stopAskFlow(): Promise<void> {
  return invoke('stop_ask_flow')
}

export async function abortAskDictation(): Promise<void> {
  return invoke('abort_ask_dictation')
}

export async function takePendingAskMessage(): Promise<PendingAskMessage | null> {
  return invoke('take_pending_ask_message')
}

/** Plan `ask-web-search`: the thinking pill's stage, `"searching"` or `"thinking"`. */
export const ASK_STAGE_EVENT = 'ask:stage'
export type AskStage = 'searching' | 'thinking'

/** Plan `ask-web-search`: opens one of the answer's source links in the browser. */
/** Plan `ask-hover`: the hand cursor (or the arrow) over the Ask panel. */
export async function setAskCursor(pointer: boolean): Promise<void> {
  return invoke('set_ask_cursor', { pointer })
}

export async function openAskSource(url: string): Promise<void> {
  return invoke('open_ask_source', { url })
}

// Plan `ask-web-search`: the search provider for Ask's live questions.

/** `builtin`: plan `searxng-setup`, the SearXNG Munia sets up and runs on this Mac. */
export type SearchProviderKind = 'none' | 'searxng' | 'builtin'

export interface WebSearchConfig {
  provider: SearchProviderKind
  base_url: string
}

export interface WebSearchStatus {
  config: WebSearchConfig
  /** A key is stored for the provider (never the key itself). */
  hasKey: boolean
}

export async function getWebSearchStatus(): Promise<WebSearchStatus> {
  return invoke('get_web_search_status')
}

/** `apiKey`: undefined keeps the stored key, '' removes it, anything else replaces it. */
/** What `setYourLanguages` stored. */
export interface YourLanguagesSaved {
  /** Your languages as stored (normalized). */
  your_languages: string[]
  /** Every language's settings, with the built-in presets given to added languages. */
  languages: Record<string, TranslationLanguageSettings>
}

/**
 * Plan `languages-in-general`: saves Your languages (written codes). An added language without
 * settings gets its built-in preset at once.
 */
export async function setYourLanguages(languages: string[]): Promise<YourLanguagesSaved> {
  return invoke('set_your_languages', { languages })
}

/** Plan `language-model-suggestions`: "Don't show again" on the Home card of a suggested setup. */
export async function dismissLanguageSetup(setupId: string): Promise<void> {
  return invoke('dismiss_language_setup', { setupId })
}

export async function saveWebSearch(
  provider: SearchProviderKind,
  baseUrl: string,
  apiKey?: string,
): Promise<WebSearchStatus> {
  return invoke('save_web_search', { provider, baseUrl, apiKey: apiKey ?? null })
}

export async function removeWebSearch(): Promise<WebSearchStatus> {
  return invoke('remove_web_search')
}

/** One search for a fixed word; resolves with the result count and time, rejects with a message. */
export async function testWebSearch(
  provider: SearchProviderKind,
  baseUrl: string,
  apiKey?: string,
): Promise<{ results: number; ms: number }> {
  return invoke('test_web_search', { provider, baseUrl, apiKey: apiKey ?? null })
}

// Plan `searxng-setup`: the Built-in search provider.

/** Progress of a Built-in search setup or update. */
export const BUILTIN_SEARCH_PROGRESS_EVENT = 'search:setup_progress'

export type BuiltinSearchStep =
  | 'downloadingUv'
  | 'installingPython'
  | 'downloadingSearxng'
  | 'installingLibraries'
  | 'starting'
  | 'done'

export interface BuiltinSearchProgress {
  step: BuiltinSearchStep
  /** Bytes so far and in all, for download steps. */
  done: number | null
  total: number | null
}

export interface BuiltinSearchInstalled {
  commit: string
  /** The SearXNG commit's date (ISO 8601), shown as its version. */
  commitDate: string
  installedAt: number
}

export interface BuiltinSearchStatus {
  installed: BuiltinSearchInstalled | null
  running: boolean
  port: number | null
  busy: boolean
  /** The last step of a setup or update in progress (started on another page). */
  progress: BuiltinSearchProgress | null
}

export interface BuiltinSearchUpdateCheck {
  latestCommit: string
  latestDate: string
  updateAvailable: boolean
}

export async function builtinSearchStatus(): Promise<BuiltinSearchStatus> {
  return invoke('builtin_search_status')
}

/** Downloads and starts SearXNG; progress arrives as `BUILTIN_SEARCH_PROGRESS_EVENT`. */
export async function installBuiltinSearch(): Promise<BuiltinSearchStatus> {
  return invoke('install_builtin_search')
}

export async function checkBuiltinSearchUpdate(): Promise<BuiltinSearchUpdateCheck> {
  return invoke('check_builtin_search_update')
}

export async function updateBuiltinSearch(): Promise<BuiltinSearchStatus> {
  return invoke('update_builtin_search')
}

/** Stops it and deletes the downloaded files. */
export async function removeBuiltinSearch(): Promise<BuiltinSearchStatus> {
  return invoke('remove_builtin_search')
}

/**
 * Plan `ask-translate-and-live-questions`: answer a live question from the model's own knowledge.
 */
export async function answerAskAnyway(question: string): Promise<AskDictationResult> {
  return invoke('answer_ask_anyway', { question })
}

// Plan `ask-panel-above-pill`: the Ask panel above the pill.

/** Sent to the Ask window when the panel closes (Escape or a new run). */
export const ASK_PANEL_CLOSED_EVENT = 'ask:panel_closed'

/** The panel's ✕ button. */
export async function closeAskPanel(): Promise<void> {
  return invoke('close_ask_panel')
}

/**
 * Plan `ask-panel-select-text`: makes the panel the key window (Munia stays in the
 * background), so ⌘C reaches the page.
 */
export async function focusAskPanel(): Promise<void> {
  return invoke('focus_ask_panel')
}

/** Reports the panel's height; the window keeps its bottom edge above the pill. */
export async function resizeAskPanel(width: number, height: number): Promise<void> {
  return invoke('resize_ask_panel', { width, height })
}

/** The panel's rectangle inside the Ask window; clicks outside it reach the app behind. */
export async function setAskPanelHitRect(
  x: number,
  y: number,
  width: number,
  height: number,
): Promise<void> {
  return invoke('set_ask_panel_hit_rect', { x, y, width, height })
}

/** Plan `ask-web-search`: ⅔ of the screen's work area wide and ½ of it tall (null when closed). */
export async function askPanelLimits(): Promise<AskPanelLimits | null> {
  return invoke('ask_panel_limits')
}

/** Puts `text` on the clipboard (the panel is never focused, so the browser clipboard is not used). */
export async function copyAskText(text: string): Promise<void> {
  return invoke('copy_ask_text', { text })
}

/** Pastes `text` into the frontmost app (replacing a highlight that is still selected). */
export async function insertAskText(text: string): Promise<void> {
  return invoke('insert_ask_text', { text })
}

export type DictionaryPreset = { id: string; name: string; enabled: boolean; ready: boolean }
export type PresetEdit =
  | { kind: 'create'; name: string; copy?: string }
  | { kind: 'rename'; id: string; name: string }
  | { kind: 'enable'; id: string; enabled: boolean }
  | { kind: 'delete'; id: string }

// Only the active account can supply a Cloud book. Tauri omits undefined fields from JSON,
// so local requests never send cloudScope. Keep payload keys explicit for the IPC contract test.
export type CloudDictionary = { cloudScope: string }

export const dictionaryPresets = (cloud?: CloudDictionary) =>
  invoke<DictionaryPreset[]>('dictionary_presets', { cloudScope: cloud?.cloudScope })
export const editDictionaryPreset = (edit: PresetEdit, cloud?: CloudDictionary) =>
  invoke<string>('edit_dictionary_preset', { cloudScope: cloud?.cloudScope, edit })

// Dictionary
export async function getDictionary(
  preset?: string,
  cloud?: CloudDictionary,
): Promise<DictionaryEntry[]> {
  return invoke('get_dictionary', { cloudScope: cloud?.cloudScope, preset })
}

export async function addDictionaryEntry(
  word: string,
  pronunciation: string | null,
  preset?: string,
  cloud?: CloudDictionary,
): Promise<void> {
  return invoke('add_dictionary_entry', {
    cloudScope: cloud?.cloudScope,
    preset,
    word,
    pronunciation,
  })
}

export async function removeDictionaryEntry(id: number, cloud?: CloudDictionary): Promise<void> {
  return invoke('remove_dictionary_entry', { cloudScope: cloud?.cloudScope, id })
}

export async function updateDictionaryEntry(
  id: number,
  word: string,
  pronunciation: string | null,
  cloud?: CloudDictionary,
): Promise<void> {
  return invoke('update_dictionary_entry', {
    cloudScope: cloud?.cloudScope,
    id,
    word,
    pronunciation,
  })
}

export async function getCorrectionRules(
  preset?: string,
  cloud?: CloudDictionary,
): Promise<CorrectionRule[]> {
  return invoke('get_correction_rules', { cloudScope: cloud?.cloudScope, preset })
}

export async function addCorrectionRule(
  pattern: string,
  replacement: string,
  preset?: string,
  cloud?: CloudDictionary,
  enabled?: boolean,
): Promise<void> {
  return invoke('add_correction_rule', {
    cloudScope: cloud?.cloudScope,
    preset,
    pattern,
    replacement,
    enabled,
  })
}

export async function removeCorrectionRule(id: number, cloud?: CloudDictionary): Promise<void> {
  return invoke('remove_correction_rule', { cloudScope: cloud?.cloudScope, id })
}

export async function setCorrectionRuleEnabled(
  id: number,
  enabled: boolean,
  cloud?: CloudDictionary,
): Promise<void> {
  return invoke('set_correction_rule_enabled', { cloudScope: cloud?.cloudScope, id, enabled })
}

export async function updateCorrectionRule(
  id: number,
  pattern: string,
  replacement: string,
  enabled: boolean,
  cloud?: CloudDictionary,
): Promise<void> {
  return invoke('update_correction_rule', {
    cloudScope: cloud?.cloudScope,
    id,
    pattern,
    replacement,
    enabled,
  })
}

export type DictionaryImportFormat = 'txt' | 'csv' | 'json'

export interface DictionaryImportRowError {
  row: number
  code: string
}

export interface DictionaryImportReport {
  accepted: number
  skippedDuplicates: number
  skippedInvalid: number
  errors: DictionaryImportRowError[]
}

export async function previewDictionaryImport(
  bytes: number[],
  format: DictionaryImportFormat,
  preset?: string,
  cloud?: CloudDictionary,
): Promise<DictionaryImportReport> {
  return invoke('preview_dictionary_import', {
    cloudScope: cloud?.cloudScope,
    preset,
    bytes,
    format,
  })
}

export async function commitDictionaryImport(
  bytes: number[],
  format: DictionaryImportFormat,
  preset?: string,
  cloud?: CloudDictionary,
): Promise<DictionaryImportReport> {
  return invoke('commit_dictionary_import', {
    cloudScope: cloud?.cloudScope,
    preset,
    bytes,
    format,
  })
}

export async function exportDictionaryJson(
  preset?: string,
  cloud?: CloudDictionary,
): Promise<string> {
  return invoke('export_dictionary_json', { cloudScope: cloud?.cloudScope, preset })
}

export async function exportDictionaryCsv(
  preset?: string,
  cloud?: CloudDictionary,
): Promise<string> {
  return invoke('export_dictionary_csv', { cloudScope: cloud?.cloudScope, preset })
}

// Auto-start
export async function setAutoStart(enabled: boolean): Promise<void> {
  return invoke('set_auto_start', { enabled })
}

// macOS Accessibility permission
export async function checkAccessibilityPermission(): Promise<boolean> {
  return invoke('check_accessibility_permission')
}

export async function requestAccessibilityPermission(): Promise<boolean> {
  return invoke('request_accessibility_permission')
}

export async function waitForAccessibilityPermission({
  timeoutMs = 60_000,
  intervalMs = 1_000,
}: {
  timeoutMs?: number
  intervalMs?: number
} = {}): Promise<boolean> {
  const deadline = Date.now() + timeoutMs

  while (true) {
    const trusted = await checkAccessibilityPermission()
    if (trusted || Date.now() >= deadline) return trusted
    await new Promise((resolve) => setTimeout(resolve, intervalMs))
  }
}

/** Status reported by the platform privacy check. */
export type PermissionStatus = 'granted' | 'denied' | 'not_determined'

/** Microphone permission, without showing a prompt. */
export async function getMicrophonePermission(): Promise<PermissionStatus> {
  return invoke('get_microphone_permission')
}

/** Shows the macOS Microphone prompt (first time only) and resolves with the answer. */
export async function requestMicrophonePermission(): Promise<PermissionStatus> {
  return invoke('request_microphone_permission')
}

/** Automation permission (Apple Events to System Events), without showing a prompt. */
export async function getAutomationPermission(): Promise<PermissionStatus> {
  return invoke('get_automation_permission')
}

/** Runs a harmless System Events AppleScript so macOS shows the Automation prompt. */
export async function requestAutomationPermission(): Promise<PermissionStatus> {
  return invoke('request_automation_permission')
}

export type PrivacyPane = 'microphone' | 'accessibility' | 'automation'

/** Opens System Settings → Privacy & Security on `pane` (needed after a "Don't Allow"). */
export async function openPrivacySettings(pane: PrivacyPane | 'screenRecording'): Promise<void> {
  return invoke('open_privacy_settings', { pane })
}

/**
 * Saves the shortcut tour flags without touching anything else in the config (so unsaved
 * Settings edits are not saved with them). Leave a flag undefined to keep it.
 */
export async function setShortcutTourState(state: {
  completed?: boolean
  promptDismissed?: boolean
}): Promise<void> {
  return invoke('set_shortcut_tour_state', {
    completed: state.completed ?? null,
    promptDismissed: state.promptDismissed ?? null,
  })
}

/** Shows the main window on a Settings pane (the capsule's "Set up" button). */
export async function openSettingsPane(
  pane: 'stt' | 'llm' | 'search' | 'translate',
): Promise<void> {
  return invoke('open_settings_pane', { pane })
}

// Onboarding persistence via tauri-plugin-store
export async function loadOnboardingCompleted(): Promise<boolean> {
  try {
    const { load } = await import('@tauri-apps/plugin-store')
    const store = await load(await invoke<string>('settings_store_path'))
    const val = await store.get<boolean>('onboarding_completed')
    return val === true
  } catch {
    return false
  }
}

export async function saveOnboardingCompleted(): Promise<void> {
  try {
    const { load } = await import('@tauri-apps/plugin-store')
    const store = await load(await invoke<string>('settings_store_path'))
    await store.set('onboarding_completed', true)
  } catch (e) {
    console.error('Failed to persist onboarding state:', e)
  }
}

// Microphone selection (Settings → General)
export interface InputDeviceInfo {
  name: string
  is_default: boolean
}

export interface MicMonitorInfo {
  device_name: string
  requested_device_missing: boolean
}

export async function listInputDevices(): Promise<InputDeviceInfo[]> {
  return invoke('list_input_devices')
}

/** Opens `device` ('' = system default) and emits `mic:level` (0–1 RMS) about 30 times a second. */
export async function startMicLevelMonitor(device: string): Promise<MicMonitorInfo> {
  return invoke('start_mic_level_monitor', { device: device || null })
}

export async function stopMicLevelMonitor(): Promise<void> {
  return invoke('stop_mic_level_monitor')
}

// Shortcut capture through the native key listener (macOS, Settings → General)
/** Payload of the `hotkey:capture` event. `held` lists key names in press order. */
export interface ShortcutCaptureEvent {
  held: string[]
  finished: boolean
  cancelled: boolean
}

export const SHORTCUT_CAPTURE_EVENT = 'hotkey:capture'

/** Pauses normal shortcuts and starts reporting every key edge as `hotkey:capture`. */
export async function startShortcutCapture(): Promise<void> {
  return invoke('start_shortcut_capture')
}

/** Stops capturing and registers the configured shortcuts again. */
export async function stopShortcutCapture(): Promise<void> {
  return invoke('stop_shortcut_capture')
}

// Plan `auto-update`: in-app updates from GitHub Releases.

/** Sent to every window when the update status changes. */
export const UPDATE_STATUS_EVENT = 'update:status'

export type UpdateStatus =
  | { state: 'idle' }
  | { state: 'checking' }
  | { state: 'upToDate'; checkedAt: number }
  | { state: 'available'; version: string; notes: string }
  | { state: 'downloading'; version: string; downloaded: number; total: number | null }
  | { state: 'ready'; version: string; notes: string }
  | { state: 'failed'; message: string }
  | { state: 'disabled' }
  | { state: 'portable' }

export async function updateStatus(): Promise<UpdateStatus> {
  return invoke('update_status')
}

/** Checks now; with automatic updates on, a newer version is downloaded too. */
export async function checkForUpdate(): Promise<UpdateStatus> {
  return invoke('check_for_update')
}

/** Downloads and installs the newer version; it runs after `restartToUpdate`. */
export async function installUpdate(): Promise<UpdateStatus> {
  return invoke('install_update')
}

export async function restartToUpdate(): Promise<void> {
  return invoke('restart_to_update')
}

/**
 * The pill's window: position and size in one step, in logical points (`set_capsule_frame`), so
 * it never shows at the new size in the old place for a frame.
 */
export async function setCapsuleFrame(
  x: number,
  y: number,
  width: number,
  height: number,
): Promise<void> {
  return invoke('set_capsule_frame', { x, y, width, height })
}

/** The visible part of the review overlay, in logical pixels inside its window. */
export function setCopyPillHitRect(rect: [number, number, number, number] | null): Promise<void> {
  return invoke('set_copy_pill_hit_rect', { rect })
}

export function reportCapsuleVisibility(requested: boolean): Promise<void> {
  return invoke('report_capsule_visibility', { requested })
}

export function reportCapsuleShowFailure(): Promise<void> {
  return invoke('report_capsule_show_failure')
}

export async function setCapsuleErrorVisible(visible: boolean): Promise<void> {
  return invoke('set_capsule_error_visible', { visible })
}

export async function setOverlayVisible(label: 'capsule' | 'ask', visible: boolean): Promise<void> {
  return invoke('set_overlay_visible', { label, visible })
}

export interface LlamaDeviceInfo {
  id: string
  description: string
  totalMib: number
  freeMib: number
}

export interface BuiltinBackendInfo {
  platform: string
  llamaEngine: string
  whisperEngine: string
  devices: LlamaDeviceInfo[]
  autoDeviceId: string | null
  activeAiDevice: string
  activeSpeechLlamaDevice: string
  activeWhisperDevice: string
}

export async function getBuiltinBackendInfo(): Promise<BuiltinBackendInfo> {
  return invoke('get_builtin_backend_info')
}

export async function syncMainWindowBackdrop(dark: boolean): Promise<string> {
  return invoke('sync_main_window_backdrop', { dark })
}

/**
 * Settings 组件测试集
 *
 * 覆盖以下范围：
 * 1. Tab 切换 — 点击侧边栏后正确显示对应 Pane 内容
 * 2. 动画结构 — AnimatePresence wrapper 正常渲染
 * 3. DirtyBar — 配置变更后出现，Reset 后消失
 */

import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act, cleanup, within } from '@testing-library/react'
import React from 'react'
import { useAppStore } from '../../../stores/appStore'

// 每个测试后清理 DOM，防止多次 render 的节点积累导致 getByText 找到多个元素
afterEach(() => {
  cleanup()
})

// ─── Mock framer-motion ───────────────────────────────────────────────────────
// 过滤掉所有 framer-motion 专有 prop，避免 React DOM 警告和 getByText 多元素问题
const MOTION_PROPS = new Set([
  'initial',
  'animate',
  'exit',
  'transition',
  'variants',
  'whileHover',
  'whileTap',
  'whileFocus',
  'whileDrag',
  'whileInView',
  'layoutId',
  'layout',
  'drag',
  'dragConstraints',
  'onAnimationComplete',
])
const motionComponentCache = new Map<string, React.ComponentType<any>>()

vi.mock('framer-motion', () => ({
  AnimatePresence: ({ children }: { children: React.ReactNode }) => <>{children}</>,
  motion: new Proxy(
    {},
    {
      get: (_t, tag: string) => {
        if (!motionComponentCache.has(tag)) {
          motionComponentCache.set(tag, ({ children, ...rest }: any) => {
            const domProps: Record<string, unknown> = {}
            for (const [k, v] of Object.entries(rest)) {
              if (!MOTION_PROPS.has(k)) domProps[k] = v
            }
            return React.createElement(tag as string, { 'data-motion': tag, ...domProps }, children)
          })
        }
        return motionComponentCache.get(tag)
      },
    },
  ),
}))

// ─── Mock react-i18next ───────────────────────────────────────────────────────
vi.mock('react-i18next', async (importOriginal) => {
  const actual = await importOriginal<typeof import('react-i18next')>()
  return {
    ...actual,
    useTranslation: () => ({
      t: (key: string) =>
        ({
          'settings.unsavedChanges': 'Unsaved changes',
          'common.save': 'Save',
          'common.saving': 'Saving...',
          'common.reset': 'Reset',
          'common.connectionFail': 'Connection failed',
        })[key] ?? key,
      i18n: { language: 'en', changeLanguage: vi.fn() },
    }),
  }
})

// ─── Mock Tauri plugins / lib/tauri ──────────────────────────────────────────
// Native shortcut capture sends `hotkey:capture` events; tests feed them through `listen`.
type TauriEventHandler = (event: { event: string; payload: unknown }) => void
const tauriEventListeners: Array<{ name: string; handler: TauriEventHandler }> = []
vi.mock('@tauri-apps/api/event', () => ({
  listen: vi.fn(async (name: string, handler: TauriEventHandler) => {
    const entry = { name, handler }
    tauriEventListeners.push(entry)
    return () => {
      const index = tauriEventListeners.indexOf(entry)
      if (index >= 0) tauriEventListeners.splice(index, 1)
    }
  }),
}))

function emitTauriEvent(name: string, payload: unknown) {
  for (const entry of [...tauriEventListeners]) {
    if (entry.name === name) entry.handler({ event: name, payload })
  }
}

vi.mock('../../../lib/tauri', () => ({
  HANDS_FREE_SETUP_EVENT: 'hands-free:setup',
  getBuiltinBackendInfo: vi.fn().mockResolvedValue(null),
  getHandsFreeStatus: vi.fn().mockResolvedValue({
    listener: 'off',
    modelInstalled: false,
    modelSizeBytes: 59707625,
    setup: {
      modelId: null,
      phase: 'idle',
      downloadedBytes: 0,
      totalBytes: 0,
      bytesPerSecond: 0,
      error: null,
    },
  }),
  downloadHandsFreeModel: vi.fn().mockResolvedValue(undefined),
  cancelHandsFreeModelDownload: vi.fn().mockResolvedValue(true),
  getConfig: vi.fn().mockResolvedValue(null),
  getLanguageLibraryStatus: vi.fn().mockResolvedValue({ latest: {}, updates: {} }),
  loadLanguagePreset: vi.fn().mockResolvedValue(null),
  getSttRecordingCapability: vi.fn().mockResolvedValue({
    capability: {
      registryVersion: 1,
      providerId: 'builtin-whisper-local',
      transport: 'fileUpload',
      recommendedMaxSeconds: 600,
      hardMaxSeconds: 720,
      maxUploadBytes: 24 * 1024 * 1024,
      source: 'clientBuffer',
      explanationKey: 'recordingLimits.reasons.clientBuffer',
    },
    mode: 'auto',
    requestedSeconds: 600,
    effectiveMaxSeconds: 600,
  }),
  updateHotkey: vi.fn().mockResolvedValue(undefined),
  updateAskHotkey: vi.fn().mockResolvedValue(undefined),
  askAnything: vi.fn().mockResolvedValue('A concise answer.'),
  showAskWindow: vi.fn().mockResolvedValue(undefined),
  startAskFlow: vi.fn().mockResolvedValue(undefined),
  startAskDictation: vi.fn().mockResolvedValue(undefined),
  stopAskDictation: vi.fn().mockResolvedValue({
    question: 'What is a sundial?',
    answer: 'A concise answer.',
  }),
  abortAskDictation: vi.fn().mockResolvedValue(undefined),
  pauseHotkey: vi.fn().mockResolvedValue(undefined),
  resumeHotkey: vi.fn().mockResolvedValue(undefined),
  SHORTCUT_CAPTURE_EVENT: 'hotkey:capture',
  startShortcutCapture: vi.fn().mockResolvedValue(undefined),
  stopShortcutCapture: vi.fn().mockResolvedValue(undefined),
  checkAccessibilityPermission: vi.fn().mockResolvedValue(true),
  requestAccessibilityPermission: vi.fn().mockResolvedValue(true),
  waitForAccessibilityPermission: vi.fn().mockResolvedValue(true),
  getPlatformCapabilities: vi.fn().mockResolvedValue({
    os: 'macos',
    sessionType: 'unknown',
    globalHotkeyReliable: true,
    keyboardOutputReliable: true,
    clipboardAutoPasteReliable: true,
  }),
  getHotkeyRegistrationError: vi.fn().mockResolvedValue(null),
  getHotkeyStatus: vi.fn().mockResolvedValue({
    dictation: { value: 'Ctrl+/', valid: true },
    ask: { value: 'Ctrl+.', valid: true },
    conflict: false,
    registration_error: null,
    roles: [
      {
        role: 'dictation',
        index: 0,
        display: 'Ctrl+/',
        backend: 'tauriGlobalShortcut',
        valid: true,
        conflictWith: null,
        adapter: 'tauriGlobalShortcut',
        state: 'installed',
        message: null,
        lastError: null,
      },
      {
        role: 'ask',
        index: 0,
        display: 'Ctrl+.',
        backend: 'tauriGlobalShortcut',
        valid: true,
        conflictWith: null,
        adapter: 'tauriGlobalShortcut',
        state: 'installed',
        message: null,
        lastError: null,
      },
    ],
    capability: {
      platform: 'macos',
      sessionType: 'unknown',
      supportsGlobalHotkey: true,
      supportsHoldMode: true,
      supportsReleasedEdge: true,
      supportsSideSpecificModifiers: false,
      requiresAccessibilityPermission: false,
      statusHint: null,
    },
  }),
  listInputDevices: vi.fn().mockResolvedValue([]),
  startMicLevelMonitor: vi.fn().mockResolvedValue({
    device_name: 'MacBook Pro Microphone',
    requested_device_missing: false,
  }),
  stopMicLevelMonitor: vi.fn().mockResolvedValue(undefined),
  getSystemDiagnostics: vi.fn().mockResolvedValue({
    checkedAt: '2026-07-06T00:00:00',
    rows: [
      {
        id: 'microphone',
        status: 'ok',
        message: 'Built-in microphone / 48000 Hz',
        action: null,
        lastCheckedAt: '2026-07-06T00:00:00',
      },
      {
        id: 'hotkey',
        status: 'warning',
        message: 'Global hotkeys may be limited',
        action: null,
        lastCheckedAt: '2026-07-06T00:00:00',
      },
    ],
  }),
  setAutoStart: vi.fn().mockResolvedValue(undefined),
  testSpeechPreset: vi.fn().mockResolvedValue(1800),
  testAiPreset: vi.fn().mockResolvedValue(150),
  // Plan `ai-polish-setup`: the Built-in AI setup store asks for these when Settings → AI opens.
  getAiSetupStatus: vi.fn().mockResolvedValue(null),
  listAiModels: vi.fn().mockResolvedValue([]),
  getAiHardware: vi.fn().mockResolvedValue(null),
  readCredential: vi.fn().mockResolvedValue(null),
  setCredential: vi.fn().mockResolvedValue(undefined),
  addDictionaryEntry: vi.fn().mockResolvedValue(undefined),
  updateDictionaryEntry: vi.fn().mockResolvedValue(undefined),
  removeDictionaryEntry: vi.fn().mockResolvedValue(undefined),
  getDictionary: vi.fn().mockResolvedValue([]),
  addCorrectionRule: vi.fn().mockResolvedValue(undefined),
  updateCorrectionRule: vi.fn().mockResolvedValue(undefined),
  removeCorrectionRule: vi.fn().mockResolvedValue(undefined),
  setCorrectionRuleEnabled: vi.fn().mockResolvedValue(undefined),
  getCorrectionRules: vi.fn().mockResolvedValue([]),
  previewDictionaryImport: vi.fn().mockResolvedValue({
    accepted: 0,
    skippedDuplicates: 0,
    skippedInvalid: 0,
    errors: [],
  }),
  commitDictionaryImport: vi.fn().mockResolvedValue({
    accepted: 0,
    skippedDuplicates: 0,
    skippedInvalid: 0,
    errors: [],
  }),
  exportDictionaryJson: vi.fn().mockResolvedValue('{}'),
  exportDictionaryCsv: vi.fn().mockResolvedValue(''),
  listCustomAppMappings: vi.fn().mockResolvedValue([]),
  setFamilySceneAssignment: vi.fn().mockResolvedValue([]),
  updateConfig: vi.fn().mockResolvedValue(undefined),
}))

vi.mock('../../../components/toast-service', () => ({
  toast: vi.fn(),
}))

// ─── Mock @tauri-apps/plugin-opener ─────────────────────────────────────────
vi.mock('@tauri-apps/plugin-opener', () => ({ openUrl: vi.fn() }))

// ─── Import components AFTER mocks ───────────────────────────────────────────
import { Settings } from '../index'
import {
  checkAccessibilityPermission,
  getConfig,
  getHotkeyRegistrationError,
  listCustomAppMappings,
  setFamilySceneAssignment,
  setAutoStart,
  startAskFlow,
  updateConfig,
} from '../../../lib/tauri'
import { toast } from '../../../components/toast-service'
import type { HotkeyStatus } from '../../../lib/tauri'

// ─── Helpers ─────────────────────────────────────────────────────────────────
function mockHotkeyStatus(overrides: Partial<HotkeyStatus> = {}): HotkeyStatus {
  return {
    dictation: { value: 'Ctrl+/', valid: true },
    ask: { value: 'Ctrl+.', valid: true },
    conflict: false,
    registration_error: null,
    roles: [
      {
        role: 'dictation',
        index: 0,
        display: 'Ctrl+/',
        backend: 'tauriGlobalShortcut',
        valid: true,
        conflictWith: null,
        adapter: 'tauriGlobalShortcut',
        state: 'installed',
        message: null,
        lastError: null,
      },
      {
        role: 'ask',
        index: 0,
        display: 'Ctrl+.',
        backend: 'tauriGlobalShortcut',
        valid: true,
        conflictWith: null,
        adapter: 'tauriGlobalShortcut',
        state: 'installed',
        message: null,
        lastError: null,
      },
    ],
    capability: {
      platform: 'macos',
      sessionType: 'unknown',
      supportsGlobalHotkey: true,
      supportsHoldMode: true,
      supportsReleasedEdge: true,
      supportsSideSpecificModifiers: false,
      requiresAccessibilityPermission: false,
      statusHint: null,
    },
    ...overrides,
  }
}

function resetStore() {
  useAppStore.setState(useAppStore.getInitialState())
}

function seedSavedConfig() {
  const { config } = useAppStore.getState()
  useAppStore.getState().setSavedConfig(config)
}

function renderSettings() {
  return render(<Settings />)
}

// Settings sections are tabs across the top of the page.
function clickSettingsTab(label: string) {
  fireEvent.click(screen.getByRole('tab', { name: label }))
}

// ─────────────────────────────────────────────────────────────────────────────
// 1. Tab 切换 — 渲染正确 Pane 内容
// ─────────────────────────────────────────────────────────────────────────────
describe('Settings tab 切换', () => {
  beforeEach(() => {
    resetStore()
    seedSavedConfig()
  })

  it('keeps unsaved drafts dirty after leaving and reopening Settings', () => {
    const firstRender = renderSettings()
    act(() => useAppStore.getState().updateConfig({ auto_start: false }))
    expect(screen.getByText('Unsaved changes')).toBeInTheDocument()

    firstRender.unmount()
    renderSettings()

    expect(screen.getByText('Unsaved changes')).toBeInTheDocument()
    expect(useAppStore.getState().savedConfig?.auto_start).toBe(true)
  })

  it('does not mark an unchanged backend config dirty when object key order differs', () => {
    const { config } = useAppStore.getState()
    const backendOrderedConfig = Object.fromEntries(
      Object.entries(config).reverse(),
    ) as typeof config
    useAppStore.getState().setSavedConfig(backendOrderedConfig)

    renderSettings()

    expect(screen.queryByText('Unsaved changes')).toBeNull()
  })

  it('does not show a Wayland limitation while platform capabilities are still loading', () => {
    useAppStore.getState().setPlatformCapabilities(null)

    renderSettings()

    expect(screen.queryByText('settings.waylandHotkeyLimited')).toBeNull()
  })

  it('General pane starts Ask recording from a lightweight Try Ask entry', async () => {
    renderSettings()

    fireEvent.click(screen.getByLabelText('settings.tryAsk'))

    await waitFor(() => {
      expect(startAskFlow).toHaveBeenCalledTimes(1)
    })
  })

  it('General pane leaves macOS Accessibility to the global permission banner', () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'MacIntel',
      configurable: true,
    })
    const mockCheckAccessibilityPermission = vi.mocked(checkAccessibilityPermission)
    mockCheckAccessibilityPermission.mockClear()
    mockCheckAccessibilityPermission.mockResolvedValueOnce(false)

    try {
      renderSettings()

      expect(screen.queryByText('settings.accessibilityPermission')).toBeNull()
      expect(screen.queryByText('settings.accessibilityRequired')).toBeNull()
      expect(screen.queryByText('settings.grantPermission')).toBeNull()
      expect(mockCheckAccessibilityPermission).not.toHaveBeenCalled()
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })

  it('General pane shows compact hotkey conflict status', async () => {
    const { getHotkeyStatus } = await import('../../../lib/tauri')
    vi.mocked(getHotkeyStatus).mockResolvedValueOnce(
      mockHotkeyStatus({
        ask: { value: 'Ctrl+/', valid: true },
        conflict: true,
      }),
    )

    renderSettings()

    expect(await screen.findByText('settings.hotkeyConflict')).toBeDefined()
  })

  it('does not duplicate an Accessibility-limited Fn registration failure', () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'MacIntel',
      configurable: true,
    })
    useAppStore.getState().setAccessibilityTrusted(false)
    useAppStore
      .getState()
      .setHotkeyRegistrationError(
        'Failed to create macOS native hotkey EventTap; Accessibility permission may be denied',
      )

    try {
      renderSettings()

      expect(screen.queryByText('settings.hotkeyRegistrationFailed')).toBeNull()
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })

  it('keeps unrelated shortcut registration failures visible', () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'MacIntel',
      configurable: true,
    })
    useAppStore.getState().setAccessibilityTrusted(false)
    useAppStore.getState().setHotkeyRegistrationError('Shortcut is already registered')

    try {
      renderSettings()

      expect(screen.getByText('settings.hotkeyRegistrationFailed')).toBeDefined()
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })

  it('clears stale shortcut registration failures when current status recovered', async () => {
    const { getHotkeyStatus } = await import('../../../lib/tauri')
    useAppStore.getState().setHotkeyRegistrationError('Shortcut is already registered')
    vi.mocked(getHotkeyStatus).mockResolvedValueOnce(
      mockHotkeyStatus({
        registration_error: null,
      }),
    )

    renderSettings()

    await waitFor(() => {
      expect(useAppStore.getState().hotkeyRegistrationError).toBeNull()
    })
    expect(screen.queryByText('settings.hotkeyRegistrationFailed')).toBeNull()
  })

  it('re-registers failed Fn hotkeys after macOS Accessibility permission is granted', async () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'MacIntel',
      configurable: true,
    })
    const { resumeHotkey } = await import('../../../lib/tauri')
    useAppStore.getState().setAccessibilityTrusted(true)
    useAppStore
      .getState()
      .setHotkeyRegistrationError(
        'Failed to create macOS native hotkey EventTap; Accessibility permission may be denied',
      )

    try {
      renderSettings()

      await waitFor(() => {
        expect(resumeHotkey).toHaveBeenCalled()
      })
      expect(useAppStore.getState().hotkeyRegistrationError).toBeNull()
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })

  it('General pane does not expose the optional Ask hotkey disable action', () => {
    renderSettings()

    expect(screen.queryByLabelText('settings.disableAskHotkey')).toBeNull()
    expect(useAppStore.getState().config.ask_hotkey).toBe('Ctrl+.')
  })

  it('renders native single-key dictation hotkeys without marking them invalid', async () => {
    const { getHotkeyStatus } = await import('../../../lib/tauri')
    vi.mocked(getHotkeyStatus).mockResolvedValueOnce(
      mockHotkeyStatus({
        dictation: { value: 'RightAlt', valid: true },
      }),
    )
    useAppStore.getState().updateConfig({ hotkey: 'RightAlt' })
    seedSavedConfig()

    renderSettings()

    // Once as the field's text for screen readers and once as its key cap.
    expect((await screen.findAllByText('Right Alt')).length).toBeGreaterThan(0)
    expect(screen.queryByText('settings.hotkeyInvalid')).toBeNull()
  })

  it('does not offer Windows RightAlt as a default shortcut chip', async () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'Win32',
      configurable: true,
    })
    useAppStore.getState().setPlatformCapabilities({
      os: 'windows',
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
    })

    try {
      renderSettings()

      fireEvent.click(screen.getByText('Control + .'))
      expect(screen.queryByRole('button', { name: 'Right Alt' })).toBeNull()
      fireEvent.click(screen.getByText('settings.pressKeyCombination'))

      fireEvent.click(screen.getByText('Control + /'))
      expect(screen.queryByRole('button', { name: 'Right Alt' })).toBeNull()
      expect(useAppStore.getState().config.hotkey).toBe('Ctrl+/')
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })

  it('blocks local Ask hotkey drafts that conflict with Dictation', async () => {
    vi.useFakeTimers()
    try {
      renderSettings()
      fireEvent.click(screen.getByText('Control + .'))
      await act(async () => {
        await Promise.resolve()
      })
      fireEvent.keyDown(window, { key: '/', ctrlKey: true })

      await act(async () => {
        await vi.advanceTimersByTimeAsync(1600)
      })

      expect(useAppStore.getState().config.ask_hotkey).toBe('Ctrl+.')
      expect(screen.getByText('shortcutCapture.conflict')).toBeDefined()
      expect(screen.queryByText('Unsaved changes')).toBeNull()
    } finally {
      vi.useRealTimers()
    }
  })

  it('blocks local Dictation hotkey drafts that conflict with Ask', async () => {
    vi.useFakeTimers()
    try {
      renderSettings()
      fireEvent.click(screen.getByText('Control + /'))
      await act(async () => {
        await Promise.resolve()
      })
      fireEvent.keyDown(window, { key: '.', ctrlKey: true })

      await act(async () => {
        await vi.advanceTimersByTimeAsync(1600)
      })

      expect(useAppStore.getState().config.hotkey).toBe('Ctrl+/')
      expect(screen.getByText('shortcutCapture.conflict')).toBeDefined()
      expect(screen.queryByText('Unsaved changes')).toBeNull()
    } finally {
      vi.useRealTimers()
    }
  })

  it('switches every section, labels its panel and unmounts the previous content', () => {
    renderSettings()
    const sections = [
      ['settings.general', 'settings.hotkey'],
      ['settings.prompts', 'scenes.myScenes'],
      ['settings.translatePane', 'settings.groupTranslation'],
      ['settings.search', 'webSearch.group'],
      ['settings.speechRecognition', 'speech.spokenLanguage'],
      ['settings.aiPolish', 'settings.enableAiPolish'],
      ['settings.system', 'settings.launchAtStartup'],
    ]
    // Plan `settings-order`: the tabs follow the three shortcuts, then the shared services.
    expect(screen.getAllByRole('tab').map((tab) => tab.textContent)).toEqual(
      sections.map(([label]) => label),
    )
    expect(screen.getByRole('tab', { name: 'settings.general' })).toHaveAttribute(
      'aria-selected',
      'true',
    )
    // Return to General too: catch stale content when revisiting a mounted section.
    let previousContent: string | undefined
    for (const [label, content] of [...sections, sections[0]]) {
      clickSettingsTab(label)
      const panel = screen.getByRole('tabpanel', { name: label })
      expect(screen.getAllByRole('tabpanel')).toHaveLength(1)
      expect(within(panel).getByText(content)).toBeInTheDocument()
      expect(screen.getAllByRole('tab', { selected: true })).toEqual([
        screen.getByRole('tab', { name: label }),
      ])
      if (previousContent) expect(screen.queryByText(previousContent)).not.toBeInTheDocument()
      previousContent = content
    }
  })

  it('records macOS Ask hotkey as a local draft without immediate persistence', async () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'MacIntel',
      configurable: true,
    })
    try {
      const { resumeHotkey, updateAskHotkey, startShortcutCapture, stopShortcutCapture } =
        await import('../../../lib/tauri')
      const mockUpdateAskHotkey = vi.mocked(updateAskHotkey)
      const mockStopShortcutCapture = vi.mocked(stopShortcutCapture)
      mockUpdateAskHotkey.mockClear()
      mockStopShortcutCapture.mockClear()
      vi.mocked(resumeHotkey).mockClear()
      useAppStore.getState().updateConfig({ ask_hotkey: 'Command+.' })
      seedSavedConfig()

      renderSettings()
      fireEvent.click(screen.getByText('Command + .'))
      await waitFor(() => expect(startShortcutCapture).toHaveBeenCalled())

      act(() => {
        emitTauriEvent('hotkey:capture', {
          held: ['LeftCommand'],
          finished: false,
          cancelled: false,
        })
        emitTauriEvent('hotkey:capture', {
          held: ['LeftCommand', ';'],
          finished: false,
          cancelled: false,
        })
      })
      // The held keys read by full name; the caps show ⌘ with a small L.
      const held = screen.getByText('Left Command + ;')
      expect(held).toHaveClass('sr-only')
      expect(
        held.parentElement!.querySelector('kbd[title="Left Command"] .kbd-side'),
      ).toHaveTextContent('L')
      act(() => {
        emitTauriEvent('hotkey:capture', {
          held: ['LeftCommand', ';'],
          finished: true,
          cancelled: false,
        })
      })

      expect(useAppStore.getState().config.ask_hotkey).toBe('LeftCommand+;')
      expect(mockUpdateAskHotkey).not.toHaveBeenCalled()
      expect(mockStopShortcutCapture).toHaveBeenCalledTimes(1)
      expect(screen.getByText('Unsaved changes')).toBeDefined()
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })

  it('records the Switch language key by pressing keys and can reset it to either Shift', async () => {
    const originalPlatform = window.navigator.platform
    Object.defineProperty(window.navigator, 'platform', {
      value: 'MacIntel',
      configurable: true,
    })
    try {
      const { startShortcutCapture } = await import('../../../lib/tauri')
      seedSavedConfig()
      renderSettings()

      const row = document.querySelector('[data-hotkey-role="switchLanguage"]') as HTMLElement
      expect(row).toBeTruthy()
      // Either Shift: the field reads "Shift" and shows a bare ⇧ cap (plan `compact-key-labels`).
      const field = within(row).getByRole('button', { name: 'Shift' })
      expect(field.querySelector('kbd .kbd-glyph')).toHaveTextContent('⇧')
      expect(field.querySelector('kbd .kbd-side')).toBeNull()
      fireEvent.click(field)
      await waitFor(() => expect(startShortcutCapture).toHaveBeenCalled())
      act(() => {
        emitTauriEvent('hotkey:capture', {
          held: ['RightOption'],
          finished: true,
          cancelled: false,
        })
      })
      expect(useAppStore.getState().config.hotkeys.switchLanguage).toEqual({
        primary: 'RightOption',
        modifiers: [],
      })

      fireEvent.click(within(row).getByRole('button', { name: 'settings.switchLanguageReset' }))
      expect(useAppStore.getState().config.hotkeys.switchLanguage).toEqual({
        primary: 'Shift',
        modifiers: [],
      })
    } finally {
      Object.defineProperty(window.navigator, 'platform', {
        value: originalPlatform,
        configurable: true,
      })
    }
  })
})

describe('Settings Scenes local custom scenes', () => {
  beforeEach(() => {
    resetStore()
    seedSavedConfig()
    vi.mocked(updateConfig).mockClear()
    vi.mocked(listCustomAppMappings).mockReset().mockResolvedValue([])
    vi.mocked(setFamilySceneAssignment).mockReset().mockResolvedValue([])
  })

  it('shows saved app writing assignments and the system default for unassigned families', () => {
    useAppStore.getState().setConfig({
      ...useAppStore.getState().config,
      custom_scenes: [
        {
          id: 'custom_email',
          name: 'Warm Email',
          description: '',
          prompt_template: 'Use a warm email tone.',
          created_at: '',
          updated_at: '',
        },
      ],
      family_scene_assignments: [{ family: 'email', scene_id: 'custom_email' }],
    })
    seedSavedConfig()

    renderSettings()
    clickSettingsTab('settings.prompts')
    fireEvent.click(screen.getByText('scenes.tabApps'))

    expect(listCustomAppMappings).not.toHaveBeenCalled()
    expect(screen.getByText('scenes.appWritingModes')).toBeInTheDocument()
    expect(screen.getByText('contextFamilies.email')).toBeInTheDocument()
    expect(screen.getByText('contextFamilies.work_chat')).toBeInTheDocument()

    const emailSelect = screen.getByLabelText('contextFamilies.email scenes.appWritingScene')
    expect(emailSelect).toHaveValue('custom_email')
    const workChatSelect = screen.getByLabelText(
      'contextFamilies.work_chat scenes.appWritingScene',
    ) as HTMLSelectElement
    expect(workChatSelect).toHaveValue('')
    expect(workChatSelect.selectedOptions[0]?.textContent).toBe('scenes.systemModes.work_chat')
    expect(screen.queryByText('scenes.builtInScenes')).not.toBeInTheDocument()
  })

  it('persists app writing mode scene choices without leaving settings dirty', async () => {
    useAppStore.getState().setConfig({
      ...useAppStore.getState().config,
      custom_scenes: [
        {
          id: 'custom_email',
          name: 'Warm Email',
          description: '',
          prompt_template: 'Use a warm email tone.',
          created_at: '',
          updated_at: '',
        },
      ],
    })
    seedSavedConfig()
    const persistedAssignments = [{ family: 'email' as const, scene_id: 'custom_email' }]
    vi.mocked(setFamilySceneAssignment).mockResolvedValue(persistedAssignments)

    renderSettings()
    clickSettingsTab('settings.prompts')
    fireEvent.click(screen.getByText('scenes.tabApps'))

    fireEvent.change(screen.getByLabelText('contextFamilies.email scenes.appWritingScene'), {
      target: { value: 'custom_email' },
    })

    await waitFor(() => {
      expect(setFamilySceneAssignment).toHaveBeenCalledWith('email', 'custom_email')
      expect(useAppStore.getState().config.family_scene_assignments).toEqual(persistedAssignments)
      expect(useAppStore.getState().savedConfig?.family_scene_assignments).toEqual(
        persistedAssignments,
      )
    })
    expect(screen.queryByText('settings.unsavedChanges')).toBeNull()
  })

  it('switches Prompt Presets between the Prompts and Apps sub-tabs', () => {
    renderSettings()
    clickSettingsTab('settings.prompts')

    fireEvent.click(screen.getByText('scenes.tabPrompts'))
    expect(screen.getByText('scenes.myScenes')).toBeInTheDocument()
    expect(screen.getByText('scenes.newScene')).toBeInTheDocument()
    expect(screen.queryByText('scenes.appWritingModes')).not.toBeInTheDocument()

    fireEvent.click(screen.getByText('scenes.tabApps'))
    expect(screen.getByText('scenes.appWritingModes')).toBeInTheDocument()
    expect(screen.getByLabelText('contextFamilies.email scenes.appWritingScene')).toBeDefined()
    expect(screen.queryByText('scenes.myScenes')).not.toBeInTheDocument()
    expect(screen.queryByText('scenes.newScene')).not.toBeInTheDocument()

    // The chosen sub-tab survives leaving and reopening the section.
    clickSettingsTab('settings.general')
    clickSettingsTab('settings.prompts')
    expect(screen.getByText('scenes.appWritingModes')).toBeInTheDocument()

    fireEvent.click(screen.getByText('scenes.tabPrompts'))
    expect(screen.getByText('scenes.myScenes')).toBeInTheDocument()
  })

  it('lets users edit and reset system scenes from My Scenes', async () => {
    renderSettings()
    clickSettingsTab('settings.prompts')
    fireEvent.click(screen.getByText('scenes.tabPrompts'))

    fireEvent.click(screen.getAllByText('scenes.systemModes.email')[0])
    fireEvent.click(screen.getByText('scenes.edit'))
    expect(screen.queryByLabelText('scenes.sceneName')).not.toBeInTheDocument()
    expect(screen.queryByLabelText('scenes.sceneDescription')).not.toBeInTheDocument()
    fireEvent.change(screen.getByLabelText('scenes.promptTemplate'), {
      target: { value: 'Use a warm email body with concise bullets.' },
    })
    fireEvent.click(screen.getAllByText('Save')[0])

    await waitFor(() => expect(vi.mocked(updateConfig)).toHaveBeenCalledTimes(1))
    expect(useAppStore.getState().config.system_scene_overrides).toEqual([
      {
        id: 'system_email',
        prompt_template: 'Use a warm email body with concise bullets.',
      },
    ])
    expect(screen.queryByText('settings.unsavedChanges')).toBeNull()

    fireEvent.click(await screen.findByText('scenes.resetSystemScene'))

    await waitFor(() => expect(vi.mocked(updateConfig)).toHaveBeenCalledTimes(2))
    expect(useAppStore.getState().config.system_scene_overrides).toEqual([])
  })

  it('creates a local scene without exposing global activation', async () => {
    renderSettings()
    clickSettingsTab('settings.prompts')

    fireEvent.click(screen.getByText('scenes.newScene'))
    fireEvent.change(screen.getByLabelText('scenes.sceneName'), {
      target: { value: 'Meeting Notes' },
    })
    fireEvent.change(screen.getByLabelText('scenes.promptTemplate'), {
      target: { value: 'Rewrite as concise meeting notes.' },
    })
    expect(screen.queryByText('scenes.saveAndActivate')).not.toBeInTheDocument()
    fireEvent.click(screen.getByText('Save'))

    await waitFor(() => {
      expect(vi.mocked(updateConfig)).toHaveBeenCalledTimes(1)
    })

    const { config, savedConfig } = useAppStore.getState()
    expect(config.custom_scenes).toHaveLength(1)
    expect(config.active_scene).toBeNull()
    expect(savedConfig?.custom_scenes).toHaveLength(1)
    expect(savedConfig?.active_scene).toBeNull()
    expect(screen.queryByText('settings.unsavedChanges')).toBeNull()
  })

  it('persists only scene fields and preserves unrelated unsaved settings', async () => {
    renderSettings()
    act(() => useAppStore.getState().updateConfig({ auto_start: false }))
    expect(screen.getByText('Unsaved changes')).toBeInTheDocument()
    clickSettingsTab('settings.prompts')

    fireEvent.click(screen.getByText('scenes.newScene'))
    fireEvent.change(screen.getByLabelText('scenes.sceneName'), {
      target: { value: 'Focused Notes' },
    })
    fireEvent.change(screen.getByLabelText('scenes.promptTemplate'), {
      target: { value: 'Keep the notes concise.' },
    })
    fireEvent.click(screen.getAllByText('Save')[0])

    await waitFor(() => expect(vi.mocked(updateConfig)).toHaveBeenCalledTimes(1))
    const persistedConfig = vi.mocked(updateConfig).mock.calls[0][0]
    expect(persistedConfig.auto_start).toBe(true)
    expect(useAppStore.getState().config.auto_start).toBe(false)
    expect(useAppStore.getState().savedConfig?.auto_start).toBe(true)
    expect(screen.getByText('Unsaved changes')).toBeInTheDocument()
  })

  it('lets existing users clear a legacy globally active scene', async () => {
    useAppStore.getState().setConfig({
      ...useAppStore.getState().config,
      active_scene: {
        id: 'legacy_scene',
        source: 'custom',
        name: 'Legacy Scene',
        prompt_template: 'Keep using the old scene.',
      },
    })
    seedSavedConfig()

    renderSettings()
    clickSettingsTab('settings.prompts')
    fireEvent.click(screen.getByRole('button', { name: 'scenes.clearActive' }))

    await waitFor(() => expect(useAppStore.getState().config.active_scene).toBeNull())
    expect(useAppStore.getState().savedConfig?.active_scene).toBeNull()
  })

  it('keeps the scene editor open when persistence fails', async () => {
    vi.mocked(updateConfig).mockRejectedValueOnce(new Error('disk full'))
    renderSettings()
    clickSettingsTab('settings.prompts')

    fireEvent.click(screen.getByText('scenes.newScene'))
    fireEvent.change(screen.getByLabelText('scenes.sceneName'), {
      target: { value: 'Meeting Notes' },
    })
    fireEvent.change(screen.getByLabelText('scenes.promptTemplate'), {
      target: { value: 'Keep concise notes.' },
    })
    fireEvent.click(screen.getByText('Save'))

    expect(await screen.findByText('scenes.failedToSave')).toBeInTheDocument()
    expect(screen.getByLabelText('scenes.sceneName')).toHaveValue('Meeting Notes')
    expect(screen.getByLabelText('scenes.promptTemplate')).toHaveValue('Keep concise notes.')
  })

  it('removes family assignments that reference a deleted custom scene', async () => {
    const confirmSpy = vi.spyOn(window, 'confirm')
    useAppStore.getState().setConfig({
      ...useAppStore.getState().config,
      custom_scenes: [
        {
          id: 'custom_email',
          name: 'Warm Email',
          description: '',
          prompt_template: 'Use a warm email tone.',
          created_at: '',
          updated_at: '',
        },
      ],
      family_scene_assignments: [{ family: 'email', scene_id: 'custom_email' }],
    })
    seedSavedConfig()

    renderSettings()
    clickSettingsTab('settings.prompts')
    const sceneName = screen
      .getAllByText('Warm Email')
      .find((element) => element.tagName === 'SPAN')
    expect(sceneName).toBeDefined()
    fireEvent.click(sceneName!.closest('button')!)
    fireEvent.click(screen.getByText('scenes.delete'))

    expect(screen.getByText('scenes.deleteConfirm')).toBeInTheDocument()
    expect(confirmSpy).not.toHaveBeenCalled()
    const deleteActions = screen.getAllByText('scenes.delete')
    fireEvent.click(deleteActions[deleteActions.length - 1])

    await waitFor(() => expect(useAppStore.getState().config.custom_scenes).toEqual([]))
    expect(useAppStore.getState().config.family_scene_assignments).toEqual([])
  })

  it('exports local scenes as a compact JSON file', async () => {
    useAppStore.getState().setConfig({
      ...useAppStore.getState().config,
      custom_scenes: [
        {
          id: 'custom_existing',
          name: 'Support Reply',
          description: 'Reply to support tickets',
          prompt_template: 'Write a concise support reply.',
          created_at: '2026-07-01T00:00:00.000Z',
          updated_at: '2026-07-01T00:00:00.000Z',
        },
      ],
    })
    seedSavedConfig()
    const createObjectUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:scene-export')
    const revokeObjectUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    renderSettings()
    clickSettingsTab('settings.prompts')
    fireEvent.click(screen.getByText('scenes.export'))

    expect(createObjectUrl).toHaveBeenCalledTimes(1)
    expect(click).toHaveBeenCalledTimes(1)

    createObjectUrl.mockRestore()
    revokeObjectUrl.mockRestore()
    click.mockRestore()
  })

  it('imports local scenes from JSON without overwriting existing ids', async () => {
    useAppStore.getState().setConfig({
      ...useAppStore.getState().config,
      custom_scenes: [
        {
          id: 'custom_existing',
          name: 'Existing',
          description: '',
          prompt_template: 'Keep as-is.',
          created_at: '2026-07-01T00:00:00.000Z',
          updated_at: '2026-07-01T00:00:00.000Z',
        },
      ],
    })
    seedSavedConfig()

    renderSettings()
    clickSettingsTab('settings.prompts')

    const file = new File(
      [
        JSON.stringify({
          version: 1,
          scenes: [
            {
              id: 'custom_existing',
              name: 'Imported',
              description: 'Imported scene',
              promptTemplate: 'Rewrite as a crisp note.',
            },
          ],
        }),
      ],
      'scenes.json',
      { type: 'application/json' },
    )

    fireEvent.change(screen.getByLabelText('scenes.import'), {
      target: { files: [file] },
    })

    await waitFor(() => {
      expect(vi.mocked(updateConfig)).toHaveBeenCalledTimes(1)
    })

    const { config, savedConfig } = useAppStore.getState()
    expect(config.custom_scenes).toHaveLength(2)
    expect(config.custom_scenes[0].id).toBe('custom_existing')
    expect(config.custom_scenes[1].id).not.toBe('custom_existing')
    expect(config.custom_scenes[1].name).toBe('Imported')
    expect(savedConfig?.custom_scenes).toHaveLength(2)
    expect(screen.queryByText('settings.unsavedChanges')).toBeNull()
  })
})

// ─────────────────────────────────────────────────────────────────────────────
// 6. DirtyBar — 配置变更后出现，Reset 后消失
// ─────────────────────────────────────────────────────────────────────────────
describe('DirtyBar 行为', () => {
  beforeEach(() => {
    resetStore()
    seedSavedConfig()
    vi.mocked(updateConfig).mockReset()
    vi.mocked(updateConfig).mockResolvedValue(undefined)
    vi.mocked(getConfig).mockReset()
    vi.mocked(getConfig).mockResolvedValue(useAppStore.getState().config)
    vi.mocked(getHotkeyRegistrationError).mockReset()
    vi.mocked(getHotkeyRegistrationError).mockResolvedValue(null)
    vi.mocked(setAutoStart).mockReset()
    vi.mocked(setAutoStart).mockResolvedValue(undefined)
    vi.mocked(toast).mockClear()
  })

  it('shows a changed draft and resets it to the saved values without persisting', async () => {
    renderSettings()
    const savedTheme = useAppStore.getState().config.theme
    expect(screen.queryByText('Unsaved changes')).not.toBeInTheDocument()
    act(() => useAppStore.getState().updateConfig({ theme: 'dark' }))
    expect(await screen.findByText('Unsaved changes')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Save' })).toBeEnabled()

    fireEvent.click(screen.getByRole('button', { name: 'Reset' }))

    await waitFor(() => expect(screen.queryByText('Unsaved changes')).not.toBeInTheDocument())
    expect(useAppStore.getState().config.theme).toBe(savedTheme)
    expect(updateConfig).not.toHaveBeenCalled()
  })

  it('saves a draft and uses the saved values as the next reset point', async () => {
    renderSettings()
    act(() => useAppStore.getState().updateConfig({ theme: 'dark' }))
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    await waitFor(() => expect(screen.queryByText('Unsaved changes')).not.toBeInTheDocument())
    expect(updateConfig).toHaveBeenCalledWith(expect.objectContaining({ theme: 'dark' }))
    expect(useAppStore.getState().savedConfig?.theme).toBe('dark')

    act(() => useAppStore.getState().updateConfig({ theme: 'light' }))
    fireEvent.click(screen.getByRole('button', { name: 'Reset' }))
    expect(useAppStore.getState().config.theme).toBe('dark')
  })

  it('saving a server preset writes it to the backend at once, without the DirtyBar', async () => {
    renderSettings()
    clickSettingsTab('settings.speechRecognition')

    fireEvent.click(screen.getByText('speech.engines.server.title'))
    fireEvent.change(screen.getByLabelText('speech.address'), {
      target: { value: 'https://api.groq.com/openai/v1' },
    })
    fireEvent.change(screen.getByLabelText('speech.model'), {
      target: { value: 'whisper-large-v3-turbo' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'speech.save' }))

    await waitFor(() => {
      expect(useAppStore.getState().config.speech_presets).toHaveLength(2)
    })
    const { speech_presets, active_speech_preset_id } = useAppStore.getState().config
    expect(active_speech_preset_id).toBe(speech_presets[1].id)
    expect(speech_presets[1].name).toBe('api.groq.com')
    expect(updateConfig).toHaveBeenCalledWith(
      expect.objectContaining({ speech_presets, active_speech_preset_id }),
    )
    expect(screen.queryByText('Unsaved changes')).toBeNull()
  })

  it('保存失败后从后端配置恢复，避免 UI 与 backend 分叉', async () => {
    const backendConfig = {
      ...useAppStore.getState().config,
      theme: 'system' as const,
    }
    vi.mocked(updateConfig).mockRejectedValueOnce(new Error('Shortcut registration failed'))
    vi.mocked(getConfig).mockResolvedValueOnce(backendConfig)

    renderSettings()
    act(() => {
      useAppStore.getState().updateConfig({ theme: 'dark' })
    })
    await waitFor(() => {
      expect(screen.getByText('Unsaved changes')).toBeDefined()
    })

    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    await waitFor(() => {
      expect(vi.mocked(getConfig)).toHaveBeenCalledTimes(1)
    })
    expect(useAppStore.getState().config.theme).toBe('system')
    expect(useAppStore.getState().savedConfig?.theme).toBe('system')
    expect(toast).toHaveBeenCalledWith('Shortcut registration failed', 'error')
    expect(screen.queryByText('Unsaved changes')).toBeNull()
  })

  it('保存失败后刷新后端 hotkey 注册错误状态', async () => {
    const backendConfig = {
      ...useAppStore.getState().config,
      hotkey: 'Ctrl+/',
    }
    vi.mocked(updateConfig).mockRejectedValueOnce(new Error('Shortcut registration failed'))
    vi.mocked(getConfig).mockResolvedValueOnce(backendConfig)
    vi.mocked(getHotkeyRegistrationError).mockResolvedValueOnce('Shortcut registration failed')

    renderSettings()
    act(() => {
      useAppStore.getState().updateConfig({ hotkey: 'Ctrl+Shift+;' })
    })
    await waitFor(() => {
      expect(screen.getByText('Unsaved changes')).toBeDefined()
    })

    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    await waitFor(() => {
      expect(useAppStore.getState().hotkeyRegistrationError).toBe('Shortcut registration failed')
    })
  })

  it('开机启动系统设置失败时不保存 config，并恢复后端真值', async () => {
    const backendConfig = {
      ...useAppStore.getState().config,
      auto_start: true,
    }
    vi.mocked(setAutoStart).mockRejectedValueOnce(new Error('Login item failed'))
    vi.mocked(getConfig).mockResolvedValueOnce(backendConfig)

    renderSettings()
    act(() => {
      useAppStore.getState().updateConfig({ auto_start: false })
    })
    await waitFor(() => {
      expect(screen.getByText('Unsaved changes')).toBeDefined()
    })

    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    await waitFor(() => {
      expect(vi.mocked(setAutoStart)).toHaveBeenCalledWith(false)
    })
    expect(vi.mocked(updateConfig)).not.toHaveBeenCalled()
    expect(useAppStore.getState().config.auto_start).toBe(true)
    expect(useAppStore.getState().savedConfig?.auto_start).toBe(true)
    expect(toast).toHaveBeenCalledWith('Login item failed', 'error')
  })

  it('config 保存失败时回滚已应用的开机启动系统设置', async () => {
    const backendConfig = {
      ...useAppStore.getState().config,
      auto_start: true,
    }
    vi.mocked(updateConfig).mockRejectedValueOnce(new Error('Shortcut registration failed'))
    vi.mocked(getConfig).mockResolvedValueOnce(backendConfig)

    renderSettings()
    act(() => {
      useAppStore.getState().updateConfig({ auto_start: false })
    })
    await waitFor(() => {
      expect(screen.getByText('Unsaved changes')).toBeDefined()
    })

    fireEvent.click(screen.getByRole('button', { name: 'Save' }))

    await waitFor(() => {
      expect(vi.mocked(setAutoStart)).toHaveBeenCalledWith(false)
    })
    await waitFor(() => {
      expect(vi.mocked(setAutoStart)).toHaveBeenCalledWith(true)
    })
    expect(vi.mocked(setAutoStart).mock.calls).toEqual([[false], [true]])
    expect(useAppStore.getState().config.auto_start).toBe(true)
    expect(useAppStore.getState().savedConfig?.auto_start).toBe(true)
    expect(toast).toHaveBeenCalledWith('Shortcut registration failed', 'error')
  })
})

it('keeps Account out of Settings even with the dev capability enabled', () => {
  useAppStore.setState({
    platformCapabilities: {
      os: 'macos',
      sessionType: 'unknown',
      globalHotkeyReliable: true,
      keyboardOutputReliable: true,
      clipboardAutoPasteReliable: true,
      accountDev: true,
    },
  })
  try {
    render(<Settings />)
    expect(screen.queryByRole('tab', { name: /account/i })).not.toBeInTheDocument()
  } finally {
    cleanup()
    useAppStore.setState({ platformCapabilities: null })
  }
})

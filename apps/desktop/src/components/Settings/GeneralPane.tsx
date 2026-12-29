import { useState, useCallback, useEffect, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import i18n from 'i18next'
import { invoke } from '@tauri-apps/api/core'
import { MessageCircle } from 'lucide-react'
import {
  isMacPlatform,
  isWindowsPlatform,
  shortcutBindingsConflict,
  useAppStore,
} from '../../stores/appStore'
import type { HotkeyMode, OutputMode, ShortcutBinding } from '../../stores/appStore'
import {
  getPlatformCapabilities,
  getHotkeyStatus,
  resumeHotkey,
  startAskFlow,
} from '../../lib/tauri'
import type { HotkeyStatus } from '../../lib/tauri'
import { SegmentedControl } from './shared/SegmentedControl'
import { Toggle } from './shared/Toggle'
import { Group, Row } from '../ui/Group'
import { KeyCap } from '../ui/KeyCap'
import { HoldShortcuts } from './HoldShortcuts'
import { ShortcutBindingList } from './ShortcutBindingList'
import { SwitchLanguageShortcut } from './SwitchLanguageShortcut'
import { switchLanguageVariants } from '../../lib/switchLanguage'
import { tp } from '../../lib/platformText'
import { MicrophonePicker } from './MicrophonePicker'
import { HandsFreeSettings } from './HandsFreeSettings'
import { YourLanguagesGroup } from './YourLanguagesGroup'
import { UI_LANGUAGES } from '../../i18n/languages'
import { MAX_TRANSLATION_TARGETS, targetLanguageLabel } from '../../lib/constants'

const MAC_ACCESSIBILITY_HOTKEY_ERROR = 'Accessibility permission may be denied'

export function GeneralPane() {
  const config = useAppStore((s) => s.config)
  const updateConfig = useAppStore((s) => s.updateConfig)
  const platformCapabilities = useAppStore((s) => s.platformCapabilities)
  const setPlatformCapabilities = useAppStore((s) => s.setPlatformCapabilities)
  const hotkeyRegistrationError = useAppStore((s) => s.hotkeyRegistrationError)
  const setHotkeyRegistrationError = useAppStore((s) => s.setHotkeyRegistrationError)
  const accessibilityTrusted = useAppStore((s) => s.accessibilityTrusted)
  const { t } = useTranslation()
  const isMac = isMacPlatform()
  const [hotkeyStatus, setHotkeyStatus] = useState<HotkeyStatus | null>(null)
  const accessibilityRecoveryAttemptedRef = useRef(false)
  const targetName = targetLanguageLabel(config.translation?.active_target ?? config.target_lang, t)
  // The languages the Switch language key moves through, in its order: the first three, as the
  // pill shows them.
  const translateLanguageNames = (config.translation?.targets ?? [])
    .slice(0, MAX_TRANSLATION_TARGETS)
    .map((code) => targetLanguageLabel(code, t))

  useEffect(() => {
    if (platformCapabilities) return
    getPlatformCapabilities()
      .then(setPlatformCapabilities)
      .catch((err) => {
        console.error('Failed to load platform capabilities:', err)
      })
  }, [platformCapabilities, setPlatformCapabilities])

  useEffect(() => {
    let cancelled = false
    getHotkeyStatus()
      .then((status) => {
        if (!cancelled) {
          setHotkeyStatus(status)
          setHotkeyRegistrationError(status.registration_error)
        }
      })
      .catch((err) => {
        console.error('Failed to load hotkey status:', err)
      })
    return () => {
      cancelled = true
    }
  }, [config.hotkeys, hotkeyRegistrationError, setHotkeyRegistrationError])

  useEffect(() => {
    if (
      !isMac ||
      !accessibilityTrusted ||
      !hotkeyRegistrationError?.includes(MAC_ACCESSIBILITY_HOTKEY_ERROR)
    ) {
      if (!hotkeyRegistrationError) {
        accessibilityRecoveryAttemptedRef.current = false
      }
      return
    }
    if (accessibilityRecoveryAttemptedRef.current) return
    accessibilityRecoveryAttemptedRef.current = true

    resumeHotkey()
      .then(() => {
        setHotkeyRegistrationError(null)
      })
      .catch((err) => {
        const message = err instanceof Error ? err.message : String(err)
        setHotkeyRegistrationError(message)
      })
  }, [accessibilityTrusted, hotkeyRegistrationError, isMac, setHotkeyRegistrationError])

  const handleOpenAsk = useCallback(() => {
    startAskFlow().catch((err) => {
      console.error('Failed to start Ask flow:', err)
    })
  }, [])

  const hotkeyStatusMessage = hotkeyStatus?.conflict
    ? t('settings.hotkeyConflict')
    : hotkeyStatus && (!hotkeyStatus.dictation.valid || !hotkeyStatus.ask.valid)
      ? t('settings.hotkeyInvalid')
      : null
  const registrationErrorCoveredByAccessibilityBanner = Boolean(
    isMac &&
    !accessibilityTrusted &&
    hotkeyRegistrationError?.includes('Accessibility permission may be denied'),
  )
  const dictationBindings = config.hotkeys.dictationBindings?.length
    ? config.hotkeys.dictationBindings
    : [config.hotkeys.dictation]
  const askBindings = config.hotkeys.askBindings ?? (config.hotkeys.ask ? [config.hotkeys.ask] : [])
  const translateBindings =
    config.hotkeys.translateBindings ?? (config.hotkeys.translate ? [config.hotkeys.translate] : [])
  const secondaryBindings = [
    config.hotkeys.editSelection,
    config.hotkeys.switchScene,
    config.hotkeys.openApp,
  ].filter((binding): binding is ShortcutBinding => Boolean(binding))
  // The Switch language key (macOS only) may not be reused as another shortcut either.
  const switchLanguageBindings = isMac ? switchLanguageVariants(config.hotkeys.switchLanguage) : []
  const holds =
    config.hotkeys.holdShortcuts?.flatMap((slot) => (slot.binding ? [slot.binding] : [])) ?? []
  const otherBindingsFor = (role: 'dictation' | 'ask' | 'translate') => [
    ...(role === 'dictation' ? [] : dictationBindings),
    ...(role === 'ask' ? [] : askBindings),
    ...(role === 'translate' ? [] : translateBindings),
    ...secondaryBindings,
    ...(role === 'ask' ? holds : []),
    ...switchLanguageBindings.filter(
      (key) => !holds.some((hold) => shortcutBindingsConflict(hold, key)),
    ),
  ]
  const updateCoreBindings = (
    role: 'dictation' | 'ask' | 'translate',
    bindings: ShortcutBinding[],
  ) => {
    const nextHotkeys = { ...config.hotkeys }
    if (role === 'dictation') {
      if (bindings.length === 0) return
      nextHotkeys.dictationBindings = bindings
      nextHotkeys.dictation = bindings[0]
    } else if (role === 'ask') {
      nextHotkeys.askBindings = bindings
      nextHotkeys.ask = bindings[0] ?? null
    } else {
      nextHotkeys.translateBindings = bindings
      nextHotkeys.translate = bindings[0] ?? null
    }
    updateConfig({ hotkeys: nextHotkeys })
  }

  const notes = [
    platformCapabilities && !platformCapabilities.globalHotkeyReliable
      ? { key: 'wayland', tone: 'warning', text: t('settings.waylandHotkeyLimited') }
      : null,
    hotkeyRegistrationError && !registrationErrorCoveredByAccessibilityBanner
      ? { key: 'registration', tone: 'error', text: t('settings.hotkeyRegistrationFailed') }
      : null,
    hotkeyStatusMessage ? { key: 'status', tone: 'warning', text: hotkeyStatusMessage } : null,
  ].filter((note): note is { key: string; tone: string; text: string } => note !== null)

  // Pasting and Typing map onto the existing output settings (plan `general-settings`).
  const setOutputMode = (outputMode: OutputMode) =>
    updateConfig({
      output_mode: outputMode,
      insertion_strategy: outputMode === 'clipboard' ? 'clipboardPaste' : 'auto',
    })

  // Plan `ui-languages`: moved here from About.
  const currentLang = config.ui_language || i18n.language || 'en'
  const selectLanguage = (value: string) => {
    i18n.changeLanguage(value)
    localStorage.setItem('ui_language', value)
    updateConfig({ ui_language: value })
    invoke('refresh_tray_labels').catch(() => {})
  }

  return (
    <div>
      <Group>
        <Row label={t('settings.language')}>
          <select
            aria-label={t('settings.language')}
            value={currentLang}
            onChange={(event) => selectLanguage(event.target.value)}
            className="popup"
          >
            {UI_LANGUAGES.map((language) => (
              <option key={language.value} value={language.value}>
                {language.label}
              </option>
            ))}
          </select>
        </Row>
      </Group>

      {/* Plan `languages-in-general`: the languages the user speaks, with their presets. */}
      <YourLanguagesGroup />

      <Group
        label={t('settings.hotkey')}
        actions={
          <span className="font-normal normal-case tracking-normal">
            {t('settings.generalPane.shortcutsHint')}
          </span>
        }
      >
        <ShortcutBindingList
          role="dictation"
          label={t('home.shortcuts.dictate')}
          description={t('home.shortcuts.dictateDesc')}
          showKeycaps
          bindings={dictationBindings}
          otherBindings={otherBindingsFor('dictation')}
          required
          onChange={(bindings) => updateCoreBindings('dictation', bindings)}
        />
        <ShortcutBindingList
          role="translate"
          label={t('home.shortcuts.translate')}
          description={
            targetName
              ? t('home.shortcuts.translateDesc', { language: targetName })
              : t('home.shortcuts.translateDescNoLanguage')
          }
          showKeycaps
          bindings={translateBindings}
          otherBindings={otherBindingsFor('translate')}
          required={false}
          onChange={(bindings) => updateCoreBindings('translate', bindings)}
          // Plan `general-settings`: the Switch language key (macOS only) only works while
          // translating, so it sits inside the Translate block rather than as a row of its own.
          subRow={
            isMac && (
              <SwitchLanguageShortcut
                binding={config.hotkeys.switchLanguage ?? null}
                otherBindings={[
                  ...dictationBindings,
                  ...askBindings,
                  ...translateBindings,
                  ...secondaryBindings,
                ]}
                languageNames={translateLanguageNames}
                onChange={(switchLanguage) =>
                  updateConfig({ hotkeys: { ...config.hotkeys, switchLanguage } })
                }
              />
            )
          }
        />
        <ShortcutBindingList
          role="ask"
          label={t('home.shortcuts.ask')}
          description={t('settings.generalPane.askDesc')}
          showKeycaps
          bindings={askBindings}
          otherBindings={otherBindingsFor('ask')}
          required={false}
          onChange={(bindings) => updateCoreBindings('ask', bindings)}
          trailingAction={
            <button
              type="button"
              aria-label={t('settings.tryAsk')}
              title={t('settings.tryAsk')}
              onClick={handleOpenAsk}
              className="btn-icon"
            >
              <MessageCircle size={13} />
            </button>
          }
        />
        {/* Escape is fixed (plan `pill-follows-cursor-and-escape`), so this row only informs. */}
        <Row
          label={t('settings.generalPane.cancel')}
          help={t('settings.generalPane.cancelDesc')}
          testId="shortcut-cancel"
        >
          <KeyCap name="Escape" />
        </Row>
        {notes.length > 0 && (
          <Row>
            <div className="space-y-1 text-[12px] leading-relaxed">
              {notes.map((note) => (
                <p key={note.key} className={note.tone === 'error' ? 'text-error' : 'text-warning'}>
                  {note.text}
                </p>
              ))}
            </div>
          </Row>
        )}
      </Group>

      {(isMac || isWindowsPlatform()) && (
        <Group label={t('hold.title')}>
          <HoldShortcuts onChange={(hotkeys) => updateConfig({ hotkeys })} />
          <Row>
            <p className="row-help">{t('hold.share')}</p>
          </Row>
        </Group>
      )}

      <Group label={t('settings.generalPane.recording')}>
        <Row
          label={t('settings.generalPane.startStop')}
          help={t('settings.generalPane.startStopDesc')}
        >
          <SegmentedControl
            ariaLabel={t('settings.generalPane.startStop')}
            options={[
              { value: 'toggle', label: t('settings.generalPane.pressToggle') },
              { value: 'hold', label: t('settings.generalPane.holdToTalk') },
            ]}
            value={config.hotkey_mode}
            onChange={(v) => updateConfig({ hotkey_mode: v as HotkeyMode })}
          />
        </Row>
        <MicrophonePicker
          label={t('settings.generalPane.microphone')}
          value={config.input_device}
          onChange={(v) => updateConfig({ input_device: v })}
        />
        <Row label={t('settings.muteOutputWhileRecording')} help={tp(t, 'settings.muteOutputHint')}>
          <Toggle
            checked={config.mute_output_while_recording}
            onChange={(checked) => updateConfig({ mute_output_while_recording: checked })}
            label={t('settings.muteOutputWhileRecording')}
            hideLabel
          />
        </Row>
        <Row label={t('settings.mvadFilter')} help={t('settings.mvadFilterHint')}>
          <Toggle
            checked={config.mvad_enabled}
            onChange={(checked) => updateConfig({ mvad_enabled: checked })}
            label={t('settings.mvadFilter')}
            hideLabel
          />
        </Row>
      </Group>

      <HandsFreeSettings />

      <Group label={t('settings.generalPane.output')}>
        <Row
          label={t('settings.generalPane.outputBy')}
          help={
            config.output_mode === 'clipboard' &&
            platformCapabilities &&
            !platformCapabilities.clipboardAutoPasteReliable
              ? t('settings.waylandClipboardCopyOnly')
              : t('settings.generalPane.outputByDesc')
          }
        >
          <SegmentedControl
            ariaLabel={t('settings.generalPane.outputBy')}
            options={[
              { value: 'clipboard', label: t('settings.generalPane.pasting') },
              { value: 'keyboard', label: t('settings.generalPane.typing') },
            ]}
            value={config.output_mode}
            onChange={(v) => setOutputMode(v as OutputMode)}
          />
        </Row>
      </Group>
    </div>
  )
}

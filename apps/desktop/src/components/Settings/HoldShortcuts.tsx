import { activeSpeechPreset } from '../../lib/connectionStatus'
import { isCloudHost } from '../../lib/hostedInference'
import { X } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import {
  bindingFromHotkey,
  bindingKeyNames,
  defaultHoldShortcuts,
  describeBinding,
  isWindowsPlatform,
  shortcutBindingsConflict,
  useAppStore,
  type HoldShortcut,
  type HotkeyConfig,
} from '../../stores/appStore'
import { HotkeyRecorder } from './ShortcutBindingList'
import { Row } from '../ui/Group'

export function HoldShortcuts({
  onChange,
  disabled,
}: {
  onChange: (next: HotkeyConfig) => void
  disabled?: boolean
}) {
  const { t } = useTranslation()
  const hosted = useAppStore((s) => isCloudHost(activeSpeechPreset(s.config)))
  const hotkeys = useAppStore((s) => s.config.hotkeys)
  const slots = hotkeys.holdShortcuts ?? defaultHoldShortcuts()
  const update = (index: number, binding: HoldShortcut['binding']) => {
    const holdShortcuts: [HoldShortcut, HoldShortcut] = [...slots]
    holdShortcuts[index] = { binding, polish: index === 1 }
    onChange({ ...hotkeys, holdShortcuts })
  }

  return (
    <>
      {slots.map(({ binding }, index) => {
        const label = t(index === 0 ? 'hold.plain' : 'hold.polished')
        const others = [
          slots[1 - index].binding,
          ...hotkeys.askBindings,
          hotkeys.editSelection,
          hotkeys.switchScene,
          hotkeys.openApp,
        ]
        return (
          <Row
            help={t(index === 0 ? 'hold.plainHelp' : 'hold.polishedHelp')}
            className="@container [&>div:last-child]:w-[min(280px,46cqw)]"
            key={index}
            label={label}
            testId={'hold-shortcut-' + index}
          >
            <div className="min-w-0 flex-1">
              <HotkeyRecorder
                preserveOrder
                ordered={isWindowsPlatform() && !!binding?.pressOrder?.length}
                disabled={disabled}
                value={binding ? describeBinding(binding) : t('onboarding.setup.notSet')}
                keycaps={binding ? bindingKeyNames(binding) : undefined}
                validateHotkey={(value, order) => {
                  const next = bindingFromHotkey(value, order)
                  if (!next) return t('shortcutCapture.invalid')
                  return others.some((other) => other && shortcutBindingsConflict(other, next))
                    ? t('shortcutCapture.conflict')
                    : null
                }}
                onSaved={(value, order) => update(index, bindingFromHotkey(value, order))}
              />
            </div>
            <button
              type="button"
              disabled={disabled || !binding}
              className={`btn-icon ${!binding ? 'invisible' : ''}`}
              aria-label={t('hold.clear', { action: label })}
              onClick={() => update(index, null)}
            >
              <X size={13} />
            </button>
          </Row>
        )
      })}
      {hosted && (
        <Row>
          <p className="row-help">{t('hold.cloudUsage')}</p>
        </Row>
      )}
    </>
  )
}

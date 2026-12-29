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
import { Toggle } from './shared/Toggle'
import { Row } from '../ui/Group'

export function HoldShortcuts({
  onChange,
  disabled,
}: {
  onChange: (next: HotkeyConfig) => void
  disabled?: boolean
}) {
  const { t } = useTranslation()
  const hotkeys = useAppStore((s) => s.config.hotkeys)
  const slots = hotkeys.holdShortcuts ?? defaultHoldShortcuts()
  const update = (index: number, patch: Partial<HoldShortcut>) => {
    const holdShortcuts: [HoldShortcut, HoldShortcut] = [...slots]
    holdShortcuts[index] = { ...slots[index], ...patch }
    onChange({ ...hotkeys, holdShortcuts })
  }

  return (
    <>
      {slots.map(({ binding, polish }, index) => {
        const label = t('hold.shortcut', { number: index + 1 })
        const others = [
          slots[1 - index].binding,
          ...hotkeys.askBindings,
          hotkeys.editSelection,
          hotkeys.switchScene,
          hotkeys.openApp,
        ]
        return (
          <Row
            className="[&>.row-label]:basis-24"
            key={index}
            label={label}
            testId={'hold-shortcut-' + index}
          >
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
              onSaved={(value, order) =>
                update(index, { binding: bindingFromHotkey(value, order) })
              }
            />
            <button
              type="button"
              disabled={disabled || !binding}
              className={`btn-icon ${!binding ? 'invisible' : ''}`}
              aria-label={t('hold.clear', { number: index + 1 })}
              onClick={() => update(index, { binding: null })}
            >
              <X size={13} />
            </button>
            <span className="text-[12px] text-text-secondary">{t('hold.polish')}</span>
            <Toggle
              checked={polish}
              label={label + ' · ' + t('hold.polish')}
              hideLabel
              disabled={disabled}
              onChange={(value) => update(index, { polish: value })}
            />
          </Row>
        )
      })}
    </>
  )
}

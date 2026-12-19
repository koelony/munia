import { Cloud, LoaderCircle, Monitor, Smartphone } from 'lucide-react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'

export function DeviceRow({
  name,
  platform,
  detail,
  online = false,
  inUse,
  connecting,
  dimmed,
  children,
}: {
  name: string
  platform?: string | null
  detail?: string | null
  online?: boolean
  inUse?: boolean
  connecting?: boolean
  dimmed?: boolean
  children?: ReactNode
}) {
  const { t } = useTranslation()
  const kind = ['android', 'ios'].includes(platform?.toLowerCase() ?? '') ? 'mobile' : 'desktop'
  const Icon = platform === 'cloud' ? Cloud : kind === 'mobile' ? Smartphone : Monitor
  const badge = connecting
    ? t('relayClient.connectingHost')
    : inUse
      ? t('deviceRows.inUse')
      : t('deviceRows.online')
  return (
    <div
      className={`flex min-w-0 flex-1 items-center gap-2.5 py-2.5 ${dimmed ? 'opacity-60' : ''}`}
    >
      <Icon size={17} className="shrink-0 text-text-secondary" aria-hidden="true" />
      <span className="min-w-0 flex-1">
        <bdi className="block break-words text-[13px] font-medium">{name}</bdi>
        <span className="block break-words text-[11px] text-text-secondary">
          {detail || t(`deviceRows.${kind}`)}
        </span>
      </span>
      {connecting ? (
        <span
          role="status"
          className="flex shrink-0 items-center gap-1.5 text-[11px] text-text-secondary"
        >
          <LoaderCircle size={13} className="motion-safe:animate-spin" aria-hidden="true" />
          {badge}
        </span>
      ) : (
        (inUse || online) && (
          <span
            role="img"
            aria-label={badge}
            title={badge}
            className="status-dot shrink-0"
            data-state="ok"
          />
        )
      )}
      {children}
    </div>
  )
}

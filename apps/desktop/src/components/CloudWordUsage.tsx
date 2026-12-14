import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { accountRpc } from '../lib/cloudAccount'
import { Group, Row } from './ui/Group'

type Usage = { plan?: string; weekUsed?: string; limit?: number; recentWords?: string }

export function CloudWordUsage() {
  const { t, i18n } = useTranslation()
  const [usage, setUsage] = useState<Usage | null>(null)
  useEffect(() => {
    let active = true
    void accountRpc<Usage>('wordUsage').then(
      (value) => {
        if (active) setUsage(value)
      },
      () => {},
    )
    return () => {
      active = false
    }
  }, [])

  if (!usage || (usage.plan !== 'free' && usage.plan !== 'lite')) return null
  const left = Math.max(0, (usage.limit ?? 0) - Number(usage.weekUsed ?? 0))
  const recent = usage.recentWords
  return (
    <Group label={t('cloudUsage.label')}>
      <Row label={t('cloudUsage.wordsLeft')}>
        {usage.plan === 'lite'
          ? t('cloudUsage.unlimited')
          : new Intl.NumberFormat(i18n?.language ?? 'en').format(left)}
      </Row>
      {typeof recent === 'string' && /^\d+$/.test(recent) && (
        <Row label={t('cloudUsage.recent')}>
          {new Intl.NumberFormat(i18n?.language ?? 'en').format(BigInt(recent))}
        </Row>
      )}
    </Group>
  )
}

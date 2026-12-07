import { useTranslation } from 'react-i18next'
import type { useModelPlacement } from '../../hooks/useRelaySources'
import { useRoute } from '../../lib/router'
import { modelNotResponding, type RelayModel } from '../../lib/relayUi'
import { RelayClientCard } from '../RelayClientCard'
import { Group, Row } from '../ui/Group'

export function ModelPlacement({
  placement: { hosting, models, choose, remote },
  model,
}: {
  placement: ReturnType<typeof useModelPlacement>
  model: RelayModel
}) {
  const { t } = useTranslation()
  const { navigate } = useRoute()
  const label = t(`deviceRows.${model === 'search' ? 'search' : `${model}Model`}`)
  if (hosting) {
    const value = models?.[model]
    return (
      <Group>
        <Row help={t('deviceRows.hostLocked')}>
          <button type="button" className="link-button" onClick={() => navigate('relay')}>
            {t('deviceRows.openRelay')}
          </button>
        </Row>
        <Row label={label}>
          <span className="text-[13px] text-text-secondary">
            {value || t('deviceRows.notSetUp')}
          </span>
        </Row>
      </Group>
    )
  }
  const summary = remote && (
    <Row label={label}>
      <span className="text-[13px] text-text-secondary" role="status">
        {remote.offline
          ? t('relayClient.offline')
          : remote.models?.legacy && model !== 'speech'
            ? t('deviceRows.hostNeedsUpdate')
            : (remote.models?.[model] ??
              (remote.models
                ? t('deviceRows.notSetUpOn', { device: remote.preset.name })
                : t('deviceRows.checkingModels')))}
        {!remote.offline && modelNotResponding(remote.models, model) && (
          <span className="text-error"> · {t('deviceRows.notResponding')}</span>
        )}
      </span>
    </Row>
  )
  if (choose) return <RelayClientCard compact summary={summary} />
  return summary ? <Group>{summary}</Group> : null
}

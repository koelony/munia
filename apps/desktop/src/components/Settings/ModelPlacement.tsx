import { useTranslation } from 'react-i18next'
import type { useModelPlacement } from '../../hooks/useRelaySources'
import { modelNotResponding, type RelayModel } from '../../lib/relayUi'
import { RelayClientCard } from '../RelayClientCard'
import { isCloudHost } from '../../lib/hostedInference'
import { Group, Row } from '../ui/Group'

export function ModelPlacement({
  placement: { hosting, choose, remote },
  model,
}: {
  placement: ReturnType<typeof useModelPlacement>
  model: RelayModel
}) {
  const { t } = useTranslation()
  if (hosting) {
    return (
      <Group>
        <Row help={t('deviceRows.hostSettings')} />
      </Group>
    )
  }
  const label = t(`deviceRows.${model === 'search' ? 'search' : `${model}Model`}`)
  const summary = remote && !(model === 'search' && isCloudHost(remote.preset)) && (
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
  if (choose) return <RelayClientCard compact sourceChoice={model !== 'search'} summary={summary} />
  return summary ? <Group>{summary}</Group> : null
}

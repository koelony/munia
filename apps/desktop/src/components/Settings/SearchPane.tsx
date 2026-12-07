import { useTranslation } from 'react-i18next'
import { ModelPlacement } from './ModelPlacement'
import { useModelPlacement } from '../../hooks/useRelaySources'
import { Group, Row } from '../ui/Group'
import { WebSearchSetup } from '../WebSearch/WebSearchSetup'

/**
 * Settings → Search (plans `ask-web-search`, `searxng-setup`): the search provider Ask anything
 * uses for questions that need live information: Built-in, or your own SearXNG. Saves by itself,
 * not through the Save bar.
 */
export function SearchPane() {
  const { t } = useTranslation()
  const placement = useModelPlacement()
  return (
    <div>
      <ModelPlacement placement={placement} model="search" />
      {!placement.remote && !placement.hosting && (
        <Group label={t('webSearch.group')}>
          <Row label={t('webSearch.uses')} help={t('webSearch.help')} layout="stacked">
            <WebSearchSetup idPrefix="settings-web-search" />
          </Row>
        </Group>
      )}
    </div>
  )
}

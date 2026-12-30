import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Mic, Monitor, Plus, X } from 'lucide-react'
import { Group } from '../ui/Group'
import { label, type Review } from './review'
import type { Meeting } from './meeting'

export function Participants({
  review: r,
  meeting,
  editing,
  toggle,
}: {
  review: Review
  meeting: Meeting
  editing: boolean
  toggle: () => void
}) {
  const { t } = useTranslation()
  const [find, setFind] = useState('')
  const [replacement, setReplacement] = useState('')
  const { edits, update } = r
  const roster = [...new Map(r.roster.map((key) => [r.name(key), key])).values()]
  const count = find
    ? [r.minutes, ...meeting.lines.map(r.text)].reduce(
        (sum, s) => sum + s.split(find).length - 1,
        0,
      )
    : 0
  const canReplace = !!(
    count &&
    find.trim() &&
    replacement.trim() &&
    find !== replacement &&
    count * replacement.length <= 1000000
  )
  const add = () => {
    const number =
      1 +
      Math.max(
        0,
        ...r.choices.filter((k) => k.startsWith('Speaker ')).map((k) => Number(k.split(' ')[1])),
      )
    update({ extra: [...edits.extra, 'Speaker ' + number] })
  }
  function remove(key: string) {
    update({
      extra: edits.extra.filter((x) => x !== key),
      assignments: Object.fromEntries(
        Object.entries(edits.assignments).filter(([, v]) => v !== key),
      ),
      names: Object.fromEntries(Object.entries(edits.names).filter(([k]) => k !== key)),
    })
  }
  return (
    <Group
      label={t('meeting.voices', { total: roster.length })}
      actions={
        <button className="btn-secondary" aria-expanded={editing} onClick={toggle}>
          {t(editing ? 'meeting.finishReview' : 'meeting.review')}
        </button>
      }
    >
      <div className="space-y-3 px-4 py-3">
        <div className="flex flex-wrap gap-2">
          {(editing ? r.choices : roster).map((key) => {
            const mic = key.startsWith('Microphone')
            const Icon = mic ? Mic : Monitor
            return (
              <div
                key={key}
                className="flex min-w-0 items-center gap-1.5 rounded-lg bg-text-secondary/10 px-2 py-1.5 text-xs"
              >
                <Icon
                  size={13}
                  className={mic ? 'shrink-0 text-feature-dictate' : 'shrink-0 text-accent'}
                />
                <span className="truncate">{editing ? label(key, t) : r.name(key)}</span>
                {editing && (
                  <input
                    autoComplete="off"
                    spellCheck={false}
                    className="field w-32 min-w-0"
                    maxLength={60}
                    aria-label={label(key, t)}
                    placeholder={t('meeting.name')}
                    value={edits.names[key] ?? ''}
                    onChange={(e) => update({ names: { ...edits.names, [key]: e.target.value } })}
                  />
                )}
                {editing && edits.extra.includes(key) && (
                  <button
                    type="button"
                    aria-label={t('meeting.removeVoice', { name: r.name(key) })}
                    onClick={() => remove(key)}
                  >
                    <X size={14} />
                  </button>
                )}
              </div>
            )
          })}
          {editing && (
            <button className="btn-secondary" onClick={add}>
              <Plus size={14} />
              {t('meeting.addVoice')}
            </button>
          )}
        </div>
        <p className="text-xs text-text-secondary">{t('meeting.estimate')}</p>
        {editing && (
          <>
            <p className="text-xs text-text-secondary">{t('meeting.localEdit')}</p>
            <form
              className="flex flex-wrap items-center gap-2"
              onSubmit={(e) => {
                e.preventDefault()
                if (!canReplace) return
                r.replace(find, replacement)
                setFind('')
                setReplacement('')
              }}
            >
              <input
                autoComplete="off"
                spellCheck={false}
                className="field min-w-32 flex-1"
                aria-label={t('meeting.find')}
                placeholder={t('meeting.find')}
                maxLength={120}
                value={find}
                onChange={(e) => setFind(e.target.value)}
              />
              <input
                autoComplete="off"
                spellCheck={false}
                className="field min-w-32 flex-1"
                aria-label={t('meeting.replace')}
                placeholder={t('meeting.replace')}
                maxLength={120}
                value={replacement}
                onChange={(e) => setReplacement(e.target.value)}
              />
              <button type="submit" className="btn-secondary" disabled={!canReplace}>
                {t('meeting.apply', { total: count })}
              </button>
              {r.undo && (
                <button type="button" className="btn-secondary" onClick={r.undo}>
                  {t('meeting.undo')}
                </button>
              )}
            </form>
          </>
        )}
      </div>
    </Group>
  )
}

import { useCallback, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { Pencil, Plus, Trash2 } from 'lucide-react'
import {
  dictionaryPresets,
  editDictionaryPreset,
  type CloudDictionary,
  type DictionaryPreset,
  type PresetEdit,
} from '../../lib/tauri'
import { DictionaryPane } from '../Settings/DictionaryPane'
import { Toggle } from '../Settings/shared/Toggle'
import { toast } from '../toast-service'
import { cloudEdited, dictionaryUpdated, onDictionaryUpdate } from './dictionaryBook'

export function DictionaryPresets({ cloud }: { cloud?: CloudDictionary }) {
  const { t } = useTranslation()
  const [sets, setSets] = useState<DictionaryPreset[]>([])
  const [id, select] = useState('')
  const [mode, setMode] = useState<'new' | 'rename' | 'delete' | null>(null)
  const [name, setName] = useState('')
  const [busy, setBusy] = useState(false)
  const current = sets.find((s) => s.id === id)
  const generation = useRef(0)
  const mounted = useRef(false)
  const load = useCallback(
    async (nextId?: string) => {
      const request = ++generation.current
      try {
        const next = (await dictionaryPresets(cloud)).filter((s) => !s.ready)
        if (!mounted.current || generation.current !== request) return
        setSets(next)
        if (nextId !== undefined) select(nextId)
      } catch {
        if (mounted.current && generation.current === request) toast.error(t('dictSets.failed'))
      }
    },
    [cloud, t],
  )
  useEffect(() => {
    mounted.current = true
    void load()
    const unsubscribe = onDictionaryUpdate(cloud, load)
    return () => {
      mounted.current = false
      unsubscribe()
    }
  }, [cloud, load])
  // A refresh can remove a preset while its rename or delete prompt is open.
  if (id && !current) {
    select('')
    setMode(null)
  }
  async function edit(change: PresetEdit) {
    setBusy(true)
    try {
      const nextId = await editDictionaryPreset(change, cloud)
      cloudEdited(cloud)
      if (!mounted.current) {
        dictionaryUpdated(cloud)
        return
      }
      setMode(null)
      await load(nextId)
    } catch {
      if (mounted.current) toast.error(t('dictSets.failed'))
    } finally {
      setBusy(false)
    }
  }
  const changeName = (action: 'new' | 'rename') => {
    setName(action === 'new' || !current ? '' : current.name)
    setMode(action)
  }
  return (
    <>
      <fieldset disabled={busy} className="mb-4 min-w-0">
        <div className="flex flex-wrap items-center gap-2">
          <select
            className="field min-w-0 max-w-full flex-1 basis-40"
            aria-label={t('dictSets.preset')}
            value={id}
            onChange={(e) => {
              select(e.target.value)
              setMode(null)
            }}
          >
            <option value="">{t('dictSets.personal')}</option>
            {sets.length > 0 && (
              <optgroup label={t('dictSets.yours')}>
                {sets.map((s) => (
                  <option key={s.id} value={s.id}>
                    {s.name}
                  </option>
                ))}
              </optgroup>
            )}
          </select>
          {current && (
            <Toggle
              checked={current.enabled}
              label={t('dictSets.enabled')}
              onChange={(enabled) => void edit({ kind: 'enable', id, enabled })}
            />
          )}
          {current && (
            <>
              <button
                className="btn-icon"
                title={t('dictSets.rename')}
                aria-label={t('dictSets.rename')}
                onClick={() => changeName('rename')}
              >
                <Pencil size={14} />
              </button>
              <button
                className="btn-icon hover:text-error"
                title={t('dictSets.delete')}
                aria-label={t('dictSets.delete')}
                onClick={() => setMode('delete')}
              >
                <Trash2 size={14} />
              </button>
            </>
          )}
          <button className="btn-secondary" onClick={() => changeName('new')}>
            <Plus size={13} />
            {t('dictSets.new')}
          </button>
        </div>
        {!mode && !current && (
          <p className="mt-1.5 text-[12px] text-text-secondary">{t('dictSets.always')}</p>
        )}
        {mode && (
          <form
            className="mt-2 flex flex-wrap items-center gap-2"
            onKeyDown={(e) => {
              if (e.key === 'Escape') setMode(null)
            }}
            onSubmit={(e) => {
              e.preventDefault()
              if (mode === 'delete') void edit({ kind: 'delete', id })
              else if (name.trim())
                void edit(
                  mode === 'rename' ? { kind: 'rename', id, name } : { kind: 'create', name },
                )
            }}
          >
            {mode === 'delete' ? (
              <p className="basis-full break-words text-[13px]">
                {t('dictSets.confirm', { name: current?.name })}
              </p>
            ) : (
              <input
                autoFocus
                className="field min-w-0 flex-1 basis-40"
                value={name}
                placeholder={t('dictSets.name')}
                aria-label={t('dictSets.name')}
                onChange={(e) => setName(e.target.value)}
              />
            )}
            <button type="button" className="btn-secondary" onClick={() => setMode(null)}>
              {t('common.cancel')}
            </button>
            <button
              className="btn-accent"
              disabled={mode !== 'delete' && (!name.trim() || Array.from(name.trim()).length > 40)}
            >
              {t(mode === 'delete' ? 'dictSets.delete' : 'dictSets.save')}
            </button>
          </form>
        )}
      </fieldset>
      <DictionaryPane key={id} preset={id} cloud={cloud} />
    </>
  )
}

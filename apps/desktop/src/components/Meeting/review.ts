import { createContext, useContext, useEffect, useState } from 'react'
import type { Meeting } from './meeting'
import type { TFunction } from 'i18next'

type Line = Meeting['lines'][number]
export function voice(line: Line) {
  const source = line.mic ? 'Microphone' : 'Speaker'
  return line.speaker ? source + ' ' + line.speaker : line.mic ? source : 'System audio'
}
export function label(id: string, t: TFunction) {
  if (id === 'System audio') return t('meeting.system')
  if (id.startsWith('Microphone')) return t('meeting.mic') + id.slice('Microphone'.length)
  return t('meeting.speaker', { number: Number(id.split(' ')[1]) })
}
export const lineKey = (l: Line) => [Number(l.mic), l.startMs, l.endMs].join('-')
type Changes = {
  names: Record<string, string>
  assignments: Record<string, string>
  texts: Record<string, string>
  echoes: Record<string, boolean>
  minutes?: string
  extra: string[]
}
const blank: Changes = { names: {}, assignments: {}, texts: {}, echoes: {}, extra: [] }
export function useChanges(available: boolean) {
  const [edits, set] = useState(blank)
  const [undo, snapshot] = useState<Changes>()
  useEffect(() => {
    if (!available) {
      set(blank)
      snapshot(undefined)
    }
  }, [available])
  function update(change: Partial<Changes>, save = false) {
    snapshot(save ? edits : undefined)
    set({ ...edits, ...change })
  }
  return {
    edits,
    update,
    undo: undo
      ? () => {
          set(undo)
          snapshot(undefined)
        }
      : undefined,
  }
}
export const ChangesContext = createContext<ReturnType<typeof useChanges> | null>(null)

export function useReview(meeting: Meeting, t: TFunction) {
  const { edits, update, undo } = useContext(ChangesContext)!
  const id = (line: Line) => edits.assignments[lineKey(line)] ?? voice(line)
  const name = (key: string) => edits.names[key]?.trim() || label(key, t)
  const text = (line: Line) => edits.texts[lineKey(line)] ?? line.text
  const lines = meeting.lines.map((line) => {
    const echo = edits.echoes[lineKey(line)]
    return echo === undefined ? line : { ...line, echo }
  })
  const turns = lines.filter((l) => !l.echo)
  const sources = [...new Set(turns.map(voice))]
  const choices = [...sources, ...edits.extra]
  const roster = [...new Set([...turns.map(id), ...edits.extra])].filter(
    (key) => / \d+$/.test(key) || edits.names[key]?.trim(),
  )
  const minutes = edits.minutes ?? meeting.minutes
  // Keep provider labels in editable text so renaming twice still works.
  const displayMinutes = minutes.replace(
    /\b(?:Speaker \d+|Microphone(?: \d+)?|System audio)\b/g,
    (key) => (choices.includes(key) ? name(key) : key),
  )
  function replace(from: string, to: string) {
    const texts = { ...edits.texts }
    for (const line of meeting.lines) {
      const value = text(line)
      if (value.includes(from)) texts[lineKey(line)] = value.split(from).join(to)
    }
    update({ texts, minutes: minutes.split(from).join(to) }, true)
  }
  return {
    lines,
    edits,
    update,
    undo,
    id,
    name,
    text,
    choices,
    roster,
    minutes,
    displayMinutes,
    replace,
  }
}
export type Review = ReturnType<typeof useReview>

import { createContext } from 'react'

export interface Meeting {
  enabled: boolean
  mic: boolean
  phase: 'idle' | 'starting' | 'recording' | 'processing' | 'done' | 'error'
  elapsedMs: number
  levels?: [number, number]
  lines: {
    echo?: boolean
    mic: boolean
    speaker?: number | null
    startMs: number
    endMs: number
    text: string
  }[]
  minutes: string
  hasRecording?: boolean
  error: string | null
}

export type MeetingAction = 'start' | 'stop' | 'cancel' | 'clear'

export const MeetingContext = createContext<{
  meeting: Meeting | null
  pending: boolean
  active: boolean
  configure: (enabled: boolean) => void
  control: (action: MeetingAction) => void
} | null>(null)

export function hasResult(meeting: Meeting) {
  return meeting.phase === 'done' || meeting.lines.length > 0 || !!meeting.minutes
}

export function meetingTime(ms: number) {
  const seconds = Math.floor(ms / 1000)
  const hours = Math.floor(seconds / 3600)
  const pad = (n: number) => String(n).padStart(2, '0')
  return (hours ? hours + ':' : '') + pad(Math.floor(seconds / 60) % 60) + ':' + pad(seconds % 60)
}

// Never interpolate an IPC failure or provider response into the UI.
const errors = new Set([
  'capture',
  'access',
  'speech',
  'cloud',
  'remote',
  'setup',
  'summary',
  'backlog',
  'empty',
  'busy',
  'shortcut',
  'unsupported',
  'limit',
  'interrupted',
])

export function meetingErrorKey(error: unknown) {
  return typeof error === 'string' && errors.has(error)
    ? 'meeting.errors.' + error
    : 'meeting.errors.failed'
}

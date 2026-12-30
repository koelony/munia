import { listen } from '@tauri-apps/api/event'
import { memo, useContext, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { writeText } from '@tauri-apps/plugin-clipboard-manager'
import { Circle, Copy, Mic, Monitor, Square, Trash2 } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import { isCloudHost } from '../../lib/hostedInference'
import { activeSpeechPreset } from '../../lib/connectionStatus'
import { settingsPaneHash } from '../../lib/router'
import { isMacPlatform, isRelaySpeech, useAppStore } from '../../stores/appStore'
import { PageFrame } from '../PageFrame'
import { Toggle } from '../Settings/shared/Toggle'
import { toast } from '../toast-service'
import { Group, Row } from '../ui/Group'
import { MeetingSettings, MeetingShortcut, MeetingPermissionButton } from './index'
import { hasResult, MeetingContext, meetingErrorKey, meetingTime, type Meeting } from './meeting'

function CopyButton({ label, text }: { label: string; text: () => string }) {
  const { t } = useTranslation()
  async function copy() {
    try {
      await writeText(text())
      toast.success(t('capsule.copied'))
    } catch {
      toast.error(t('meeting.copyFailed'))
    }
  }
  return (
    <button
      type="button"
      className="btn-secondary tracking-normal"
      onClick={copy}
      aria-label={label}
    >
      <Copy size={13} aria-hidden="true" />
      {t('capsule.copy')}
    </button>
  )
}

function AudioMeters({ mic, initial }: { mic: boolean; initial: Meeting['levels'] }) {
  const { t } = useTranslation()
  const [live, setLive] = useState<Meeting['levels']>()
  useEffect(() => {
    const subscription = listen<[number, number]>('meeting-levels', ({ payload }) =>
      setLive(payload),
    ).catch(() => undefined)
    return () => {
      void subscription.then((stop) => stop?.())
    }
  }, [])
  return (
    <div className="flex flex-wrap gap-x-6 gap-y-2 px-4 pt-1 pb-3">
      {(mic ? ['system', 'mic'] : ['system']).map((key, index) => {
        const label = t(key === 'mic' ? 'meeting.mic' : 'meeting.system')
        const Icon = key === 'mic' ? Mic : Monitor
        const level = (live ?? initial)?.[index] ?? 0
        return (
          <div key={key} className="flex min-w-48 flex-1 items-center gap-2 text-xs">
            <Icon
              size={14}
              className={key === 'mic' ? 'shrink-0 text-feature-dictate' : 'shrink-0 text-accent'}
            />
            <span>{label}</span>
            <div
              role="meter"
              aria-label={label}
              aria-valuemin={0}
              aria-valuemax={100}
              aria-valuenow={level}
              className="ml-1 flex h-2.5 min-w-20 flex-1 gap-0.5"
            >
              {Array.from({ length: 24 }, (_, i) => (
                <span
                  key={i}
                  className={`flex-1 rounded-sm motion-safe:transition-colors motion-safe:duration-100 ${i * 100 >= level * 24 ? 'bg-text-secondary/20' : key === 'mic' ? 'bg-feature-dictate' : 'bg-accent'}`}
                />
              ))}
            </div>
          </div>
        )
      })}
    </div>
  )
}

function MeetingActions({ remote }: { remote: boolean }) {
  const { t } = useTranslation()
  const { pending, control, active, meeting } = useContext(MeetingContext)!
  const [confirm, setConfirm] = useState(false)
  if (!meeting) return null
  if (!active && !hasResult(meeting)) {
    if (remote) {
      return (
        <a className="btn-accent" href={settingsPaneHash('stt')}>
          {t('deviceRows.speechSettings')}
        </a>
      )
    }
    return (
      <button
        type="button"
        className="btn-accent"
        disabled={pending || !meeting.enabled}
        onClick={() => control('start')}
      >
        <Circle size={10} fill="currentColor" aria-hidden="true" />
        {t('meeting.start')}
      </button>
    )
  }
  if (confirm) {
    return (
      <div
        className="flex flex-wrap items-center justify-end gap-2"
        onKeyDown={(event) => {
          if (event.key === 'Escape') setConfirm(false)
        }}
      >
        <span role="alert" className="text-[12px]">
          {t(active ? 'meeting.confirmCancel' : 'meeting.confirmClear')}
        </span>
        <button type="button" className="btn-secondary" autoFocus onClick={() => setConfirm(false)}>
          {t('meeting.keep')}
        </button>
        <button
          type="button"
          className="btn-accent"
          disabled={pending}
          onClick={() => control(active ? 'cancel' : 'clear')}
        >
          {t(active ? 'meeting.discard' : 'meeting.clear')}
        </button>
      </div>
    )
  }
  return (
    <>
      <button
        type="button"
        className="btn-secondary"
        disabled={pending}
        onClick={() => setConfirm(true)}
      >
        {!active && <Trash2 size={13} aria-hidden="true" />}
        {t(active ? 'common.cancel' : 'meeting.clear')}
      </button>
      {meeting.phase === 'recording' && (
        <button
          type="button"
          className="btn-accent"
          disabled={pending}
          onClick={() => control('stop')}
        >
          <Square size={10} fill="currentColor" aria-hidden="true" />
          {t('meeting.stop')}
        </button>
      )}
    </>
  )
}

const Transcript = memo(
  function Transcript({ lines }: { lines: Meeting['lines'] }) {
    const { t } = useTranslation()
    const [showEchoes, setShowEchoes] = useState(false)
    const count = lines.filter((line) => line.echo).length
    const sorted = lines
      .filter((line) => showEchoes || !line.echo)
      .sort((a, b) => a.startMs - b.startMs || a.endMs - b.endMs)
    const source = (line: Meeting['lines'][number]) => {
      if (line.mic) return t('meeting.mic')
      return line.speaker == null
        ? t('meeting.system')
        : t('meeting.speaker', { number: line.speaker })
    }
    const range = (line: Meeting['lines'][number]) =>
      meetingTime(line.startMs) + '–' + meetingTime(line.endMs)
    const text = () =>
      sorted.map((line) => '[' + range(line) + '] ' + source(line) + ' · ' + line.text).join('\n')

    return (
      <Group
        label={t('meeting.transcript')}
        actions={<CopyButton label={t('meeting.copyTranscript')} text={text} />}
      >
        {count > 0 && (
          <button
            type="button"
            aria-pressed={showEchoes}
            className="px-4 py-2 text-xs text-accent hover:underline"
            onClick={() => setShowEchoes((value) => !value)}
          >
            {t(showEchoes ? 'meeting.hideEchoes' : 'meeting.showEchoes', { total: count })}
          </button>
        )}
        <ol className="divide-y divide-hairline select-text">
          {sorted.map((line) => {
            const Icon = line.mic ? Mic : Monitor
            return (
              <li
                key={Number(line.mic) + '-' + line.startMs + '-' + line.endMs}
                className="flex items-start gap-4 px-4 py-3"
              >
                <div className="w-32 shrink-0 text-[12px]">
                  <span
                    className={`flex items-center gap-1.5 font-medium ${line.mic ? 'text-feature-dictate' : 'text-accent'}`}
                  >
                    <Icon size={13} aria-hidden="true" />
                    {line.echo ? t('meeting.echo') : source(line)}
                  </span>
                  <span className="text-[11px] whitespace-nowrap text-text-secondary tabular-nums">
                    {range(line)}
                  </span>
                </div>
                <p
                  dir="auto"
                  className="min-w-0 text-[14px] leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]"
                >
                  {line.text}
                </p>
              </li>
            )
          })}
        </ol>
      </Group>
    )
  },
  (prev, next) => {
    // Elapsed time changes every second. Avoid rebuilding the entire transcript with each tick.
    return (
      prev.lines.length === next.lines.length &&
      prev.lines.every((line, index) => {
        const other = next.lines[index]
        return (
          line.startMs === other.startMs &&
          line.endMs === other.endMs &&
          line.mic === other.mic &&
          line.echo === other.echo &&
          line.speaker === other.speaker &&
          line.text === other.text
        )
      })
    )
  },
)

export default function MeetingPage() {
  const session = useContext(MeetingContext)
  const { t } = useTranslation()
  const scroller = useRef<HTMLDivElement>(null)
  const follow = useRef(true)
  const input = useAppStore((s) => s.config.input_device)
  const speech = useAppStore((s) => activeSpeechPreset(s.config))
  const cloud = isCloudHost(speech)
  const remote = isRelaySpeech(speech) && !cloud
  const meeting = session?.meeting
  const active = session?.active

  useLayoutEffect(() => {
    const node = scroller.current
    if (!node) return
    const onScroll = () => {
      follow.current = node.scrollHeight - node.scrollTop - node.clientHeight < 30
    }
    node.addEventListener('scroll', onScroll)
    return () => node.removeEventListener('scroll', onScroll)
  }, [])

  useLayoutEffect(() => {
    const node = scroller.current
    if (!node) return
    if (!active) node.scrollTop = 0
    else if (follow.current) node.scrollTop = node.scrollHeight
  }, [active, meeting?.lines.length])

  if (!meeting || (!meeting.enabled && !hasResult(meeting) && !active)) {
    return (
      <PageFrame ref={scroller} title={t('meeting.title')}>
        <MeetingSettings />
      </PageFrame>
    )
  }
  const result = !active && hasResult(meeting)
  const ready = !active && !result
  const withMic = meeting.mic || (result && meeting.lines.some((line) => line.mic))
  return (
    <PageFrame
      ref={scroller}
      title={t('meeting.title')}
      subtitle={t(result ? 'meeting.resultHint' : 'meeting.recordHint')}
      toolbar={
        <Group>
          <Row
            label={
              <span className="flex flex-wrap items-center gap-2 font-medium">
                {meeting.phase === 'recording' && (
                  <span className="size-2 rounded-full bg-feature-dictate" />
                )}
                <span role="status">
                  {ready && remote ? t('deviceRows.notSetUp') : t('meeting.phase.' + meeting.phase)}
                </span>
                {!ready && <span className="tabular-nums">{meetingTime(meeting.elapsedMs)}</span>}
              </span>
            }
            help={ready ? undefined : t(withMic ? 'meeting.both' : 'meeting.system')}
          >
            <div className="flex flex-wrap items-center justify-end gap-2">
              {((ready && !remote) || meeting.phase === 'recording') && <MeetingShortcut />}
              <MeetingActions key={meeting.phase} remote={remote} />
            </div>
          </Row>
          {meeting.phase === 'recording' && (
            <AudioMeters mic={meeting.mic} initial={meeting.levels} />
          )}
          {ready && !remote && (
            <Row
              label={t('meeting.includeMic')}
              help={t('meeting.systemHint', { device: input || t('mic.systemDefault') })}
            >
              <Toggle
                hideLabel
                label={t('meeting.includeMic')}
                checked={meeting.mic}
                disabled={session.pending}
                onChange={(mic) => session.configure(true, mic)}
              />
            </Row>
          )}
        </Group>
      }
    >
      {ready && remote ? (
        <p role="alert" className="mb-4 text-[13px] text-text-primary">
          {t('meeting.errors.remote', { local: t('cloudPlan.local') })}
        </p>
      ) : (
        meeting.error &&
        meeting.error !== 'remote' && (
          <p role="alert" className="mb-4 text-[13px] text-error">
            {t(meetingErrorKey(meeting.error))}
            {meeting.error === 'access' && <MeetingPermissionButton />}
            {ready && ['setup', 'speech'].includes(meeting.error) && (
              <a className="ml-2 underline" href={settingsPaneHash('stt')}>
                {t('deviceRows.speechSettings')}
              </a>
            )}
          </p>
        )
      )}
      {meeting.minutes && (
        <Group
          label={t('meeting.minutes')}
          actions={<CopyButton label={t('meeting.copyMinutes')} text={() => meeting.minutes} />}
        >
          <p
            dir="auto"
            className="p-4 text-[14px] leading-relaxed whitespace-pre-wrap select-text [overflow-wrap:anywhere]"
          >
            {meeting.minutes}
          </p>
        </Group>
      )}
      {meeting.lines.length > 0 && <Transcript lines={meeting.lines} />}
      {!meeting.lines.length && !meeting.minutes && (
        <div className="mx-1 space-y-1.5 text-[13px] text-text-secondary">
          {active ? (
            <p>{t('meeting.waiting')}</p>
          ) : (
            <>
              {!remote && (
                <p>
                  {cloud
                    ? t('meeting.cloudNotice', { cloud: t('hosted.name') })
                    : t('meeting.providers')}
                </p>
              )}
              {isMacPlatform() && <p>{t('meeting.macAccess')}</p>}
              <p>{t('meeting.retention')}</p>
            </>
          )}
        </div>
      )}
    </PageFrame>
  )
}

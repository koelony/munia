import { useCallback, useContext, useEffect, useId, useRef, useState, type ReactNode } from 'react'
import { invoke } from '@tauri-apps/api/core'
import { listen } from '@tauri-apps/api/event'
import { NotebookPen } from 'lucide-react'
import { useTranslation } from 'react-i18next'
import { openPrivacySettings, requestMicrophonePermission } from '../../lib/tauri'
import { useRoute } from '../../lib/router'
import { isCloudHost } from '../../lib/hostedInference'
import { activeSpeechPreset } from '../../lib/connectionStatus'
import { isMacPlatform, isWindowsPlatform, useAppStore } from '../../stores/appStore'
import { Toggle } from '../Settings/shared/Toggle'
import { toast } from '../toast-service'
import { Group, Row } from '../ui/Group'
import { KeyCaps } from '../ui/KeyCap'
import { hasResult, MeetingContext, meetingErrorKey, meetingTime, type Meeting } from './meeting'

// Main window only. The backend owns the session, including shortcut changes while hidden.
export function MeetingProvider({ children }: { children: ReactNode }) {
  const { t } = useTranslation()
  const [meeting, setMeeting] = useState<Meeting | null>(null)
  const [pending, setPending] = useState(false)
  const revision = useRef(0)
  const active =
    meeting?.phase === 'starting' ||
    meeting?.phase === 'recording' ||
    meeting?.phase === 'processing'

  const refresh = useCallback(async () => {
    const request = ++revision.current
    try {
      const next = await invoke<Meeting>('meeting_status')
      if (request === revision.current) setMeeting(next)
    } catch {
      // Keep the last recording indicator and controls on a transient status failure.
    }
  }, [])

  useEffect(() => {
    let closed = false
    const subscription = listen('meeting-changed', refresh).catch(() => undefined)
    void subscription.then(() => {
      if (!closed) void refresh()
    })
    window.addEventListener('focus', refresh)
    return () => {
      closed = true
      window.removeEventListener('focus', refresh)
      void subscription.then((stop) => stop?.())
    }
  }, [refresh])

  useEffect(() => {
    if (!active) return
    const timer = window.setInterval(refresh, 1000)
    return () => window.clearInterval(timer)
  }, [active, refresh])

  async function run(command: () => Promise<Meeting>, checkMic = false) {
    if (pending) return
    setPending(true)
    try {
      if (checkMic) {
        const permission = await requestMicrophonePermission()
        if (permission !== 'granted' && !(isWindowsPlatform() && permission === 'not_determined')) {
          toast.error(t(isWindowsPlatform() ? 'mic.windowsPrivacyHint' : 'mic.monitorFailed'))
          return
        }
      }
      const request = ++revision.current
      const next = await command()
      // A delayed poll must never bring back a cleared transcript or hide a new recording.
      if (request === revision.current) setMeeting(next)
      else void refresh()
    } catch (error) {
      toast.error(t(meetingErrorKey(error)))
      void refresh()
    } finally {
      setPending(false)
    }
  }

  return (
    <MeetingContext.Provider
      value={{
        meeting,
        active,
        pending,
        configure: (enabled, mic) =>
          run(() => invoke<Meeting>('meeting_configure', { enabled, mic }), mic),
        control: (action) => run(() => invoke<Meeting>('meeting_control', { action })),
      }}
    >
      {children}
    </MeetingContext.Provider>
  )
}

export function MeetingShortcut() {
  return (
    <span className="inline-flex items-center gap-1">
      <KeyCaps
        keys={
          isWindowsPlatform() ? ['Ctrl', 'Alt', 'Shift', 'M'] : ['Command', 'Option', 'Shift', 'M']
        }
      />
    </span>
  )
}

export function MeetingNav() {
  const { t } = useTranslation()
  const { route, navigate } = useRoute()
  const session = useContext(MeetingContext)
  const meeting = session?.meeting
  if (!meeting || (!meeting.enabled && !hasResult(meeting) && !session.active)) return null

  return (
    <button
      type="button"
      className="nav-item"
      aria-current={route === 'meeting' ? 'page' : undefined}
      onClick={() => navigate('meeting')}
    >
      <NotebookPen size={15} aria-hidden="true" />
      <span>
        {t('meeting.title')}
        {session.active && (
          <span className="mt-0.5 flex flex-wrap items-center gap-x-1.5 text-[11.5px] font-medium text-text-secondary">
            <span
              className={
                meeting.phase === 'processing'
                  ? 'status-dot'
                  : 'size-2 rounded-full bg-feature-dictate'
              }
            />
            <span role="status">{t('meeting.phase.' + meeting.phase)}</span>
            <span className="tabular-nums">{meetingTime(meeting.elapsedMs)}</span>
          </span>
        )}
      </span>
    </button>
  )
}

export function MeetingPermissionButton() {
  const { t } = useTranslation()
  return (
    <button
      type="button"
      className="btn-secondary"
      onClick={() =>
        void openPrivacySettings('screenRecording').catch(() =>
          toast.error(t('meeting.errors.access')),
        )
      }
    >
      {t('onboarding.permissions.openSettings')}
    </button>
  )
}

export function MeetingSettings() {
  const disclosure = useId()
  const [includeMic, setIncludeMic] = useState(false)
  const [checkingMic, setCheckingMic] = useState(false)
  const input = useAppStore((s) => s.config.input_device)
  const session = useContext(MeetingContext)
  const { t } = useTranslation()
  const { navigate } = useRoute()
  const cloud = useAppStore((s) => isCloudHost(activeSpeechPreset(s.config)))
  async function chooseMic(value: boolean) {
    if (!value) return setIncludeMic(false)
    setCheckingMic(true)
    try {
      if ((await requestMicrophonePermission()) === 'granted') setIncludeMic(true)
      else toast.error(t('mic.monitorFailed'))
    } catch {
      toast.error(t('mic.monitorFailed'))
    } finally {
      setCheckingMic(false)
    }
  }
  if (!session?.meeting) return null
  const { meeting, active, pending, configure } = session
  return (
    <Group label={t('meeting.experimental')}>
      <Row
        label={t('meeting.title')}
        help={
          <span id={disclosure}>
            {t('meeting.disclosure')}{' '}
            {cloud && (
              <span className="mt-1 block">
                {t('meeting.cloudNotice', { cloud: t('hosted.name') })}
              </span>
            )}
            <span className="mt-1 block">{t('meeting.retention')}</span>
          </span>
        }
      >
        <MeetingShortcut />
      </Row>
      {isMacPlatform() && !active && !hasResult(meeting) && (
        <Row
          label={t('meeting.includeMic')}
          help={
            meeting.enabled
              ? t('meeting.systemHint', { device: input || t('mic.systemDefault') })
              : t('meeting.permissions')
          }
        >
          <div className="flex items-center gap-2">
            <span className="max-w-40 truncate text-xs">{input || t('mic.systemDefault')}</span>
            <Toggle
              hideLabel
              label={t('meeting.includeMic')}
              checked={meeting.enabled ? meeting.mic : includeMic}
              disabled={pending || active || checkingMic}
              onChange={meeting.enabled ? (mic) => configure(true, mic) : chooseMic}
            />
          </div>
        </Row>
      )}
      <Row
        label={t('meeting.enable')}
        help={
          meeting.enabled && !active && hasResult(meeting)
            ? t('meeting.resultHint')
            : t('meeting.session')
        }
      >
        {(meeting.enabled || hasResult(meeting)) && (
          <button type="button" className="btn-secondary" onClick={() => navigate('meeting')}>
            {t('meeting.open')}
          </button>
        )}
        <Toggle
          label={t('meeting.enable')}
          hideLabel
          describedBy={disclosure}
          checked={meeting.enabled}
          disabled={pending || active || checkingMic}
          onChange={(enabled) => {
            if (!enabled) setIncludeMic(false)
            configure(enabled, enabled && includeMic)
          }}
        />
      </Row>
      {!meeting.enabled && meeting.error && (
        <Row>
          <p role="alert" className="text-[12px] text-error">
            {t(meetingErrorKey(meeting.error))}
          </p>
          {meeting.error === 'access' && <MeetingPermissionButton />}
        </Row>
      )}
    </Group>
  )
}

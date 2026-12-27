import { describe, expect, it } from 'vitest'
import { actionForError, askErrorText, capsuleErrorKeyFromPayload } from '../capsuleError'

describe('capsuleErrorKeyFromPayload', () => {
  it('keeps structured STT quota errors short', () => {
    expect(
      capsuleErrorKeyFromPayload({
        code: 'stt_quota_exceeded',
        details: 'limit hit',
        retry_count: 0,
      }),
    ).toBe('stt_quota_exceeded')
  })

  it.each(['relay_host_busy', 'relay_host_update'] as const)(
    'shows a specific capsule message for %s',
    (code) => {
      expect(capsuleErrorKeyFromPayload({ code })).toBe(code)
      expect(actionForError(code)).toBeNull()
    },
  )

  it('keeps structured LLM quota errors short', () => {
    expect(
      capsuleErrorKeyFromPayload({
        code: 'llm_quota_exceeded',
        details: 'limit hit',
        retry_count: 0,
      }),
    ).toBe('llm_quota_exceeded')
  })

  it('keeps structured Wayland clipboard copy-only warnings short', () => {
    expect(
      capsuleErrorKeyFromPayload({
        code: 'output_wayland_clipboard_copy_only',
        retry_count: 0,
      }),
    ).toBe('output_wayland_clipboard_copy_only')
  })

  it('maps missing STT setup strings to a setup label', () => {
    expect(
      capsuleErrorKeyFromPayload(
        'STT API key is not configured. Please set it in Settings -> Speech Recognition.',
      ),
    ).toBe('stt_not_configured')
  })

  it('maps custom Whisper setup strings to a setup label', () => {
    expect(capsuleErrorKeyFromPayload('Local / Custom Whisper is missing base URL or model')).toBe(
      'stt_not_configured',
    )
  })

  it('maps accessibility errors to the short permission label', () => {
    expect(capsuleErrorKeyFromPayload('ACCESSIBILITY_REQUIRED')).toBe('accessibility_required')
  })

  it('maps wrapped accessibility output failures to the permission label', () => {
    expect(capsuleErrorKeyFromPayload('Output failed: ACCESSIBILITY_REQUIRED')).toBe(
      'accessibility_required',
    )
  })

  it('keeps structured accessibility errors short', () => {
    expect(
      capsuleErrorKeyFromPayload({
        code: 'accessibility_required',
        retry_count: 0,
      }),
    ).toBe('accessibility_required')
  })

  it('maps output failures to a short output label', () => {
    expect(capsuleErrorKeyFromPayload('Output failed: permission denied')).toBe('output_failed')
  })

  it('falls back safely for unknown structured errors', () => {
    expect(
      capsuleErrorKeyFromPayload({
        code: 'new_backend_error',
        retry_count: 0,
      }),
    ).toBe('unknown')
  })
})

describe('a microphone that does not start in time', () => {
  it('has its own message, and the speech server keeps its own', () => {
    const key = capsuleErrorKeyFromPayload({ code: 'microphone_not_responding' })
    expect(key).toBe('microphone_not_responding')
    expect(actionForError(key)).toBe('restart')
    expect(
      capsuleErrorKeyFromPayload('Recording startup timed out after 30 seconds. Please try again.'),
    ).toBe('stt_timeout')
  })

  it('is translated for Ask, which shows its other errors as they are', () => {
    const t = (key: string) => `translated ${key}`
    expect(askErrorText('microphone_not_responding', t)).toBe(
      'translated capsule.errors.microphone_not_responding',
    )
    expect(askErrorText('AI endpoint quota exceeded.', t)).toBe('AI endpoint quota exceeded.')
  })
})

describe('setup messages', () => {
  it('maps the backend readiness codes to their Settings panes', () => {
    const speech = capsuleErrorKeyFromPayload({ code: 'speech_not_ready', details: 'stt' })
    const ai = capsuleErrorKeyFromPayload({ code: 'ai_not_ready', details: 'llm' })
    expect(speech).toBe('speech_not_ready')
    expect(ai).toBe('ai_not_ready')
    expect(actionForError(speech)).toBe('stt')
    expect(actionForError(ai)).toBe('llm')
    expect(actionForError('stt_failed')).toBeNull()
  })
})

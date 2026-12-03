import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ExercisePage } from '../ExercisePage'
import { EXERCISES } from '../exercises'
import type { ExerciseId, TranslationExerciseResult } from '../exercises'
import { CANCELLED_AFTER_MS } from '../useExerciseRun'
import type { ShortcutRole } from '../shortcutConfig'
import * as tauri from '../../../lib/tauri'
import { bindingFromHotkey, useAppStore } from '../../../stores/appStore'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn().mockResolvedValue(undefined) }))
vi.mock('../../../lib/tauri', () => ({ resumeHotkey: vi.fn() }))

type Listener = (event: { payload: unknown }) => void
const listeners = new Map<string, Listener[]>()

vi.mock('@tauri-apps/api/event', () => ({
  listen: vi.fn(async (name: string, handler: Listener) => {
    listeners.set(name, [...(listeners.get(name) ?? []), handler])
    return () => {
      listeners.set(
        name,
        (listeners.get(name) ?? []).filter((listener) => listener !== handler),
      )
    }
  }),
}))

vi.mock('react-i18next', async () => {
  const { translate } = await import('../../../test-utils/i18nMock')
  return { useTranslation: () => ({ t: translate }) }
})

/** Send a backend event, as Rust would. */
function emit(name: string, payload: unknown) {
  act(() => {
    for (const listener of listeners.get(name) ?? []) listener({ payload })
  })
}

function startTranslation(sessionId = 1) {
  emit('onboarding:translation_started', sessionId)
}

function finishTranslation(
  translation: Omit<TranslationExerciseResult, 'sessionId'>,
  sessionId = 1,
) {
  emit('onboarding:translation_result', { sessionId, ...translation })
}

const sleep = (ms: number) => act(() => new Promise((resolve) => setTimeout(resolve, ms)))

/** Text content, whitespace collapsed (key caps are separate elements). */
// Text as a screen reader reads it: a key cap's visible symbol (aria-hidden) is left out, so a
// cap reads by its full name (plan `compact-key-labels`).
const text = (element: Element | null | undefined) => {
  if (!element) return ''
  const copy = element.cloneNode(true) as Element
  copy.querySelectorAll('kbd > [aria-hidden="true"]').forEach((node) => node.remove())
  return copy.textContent?.replace(/\s+/g, ' ').trim() ?? ''
}

const ROLE_OF: Record<ExerciseId, ShortcutRole> = {
  correction: 'dictation',
  fillers: 'dictation',
  speakTranslate: 'translate',
  selectionTranslate: 'translate',
  question: 'ask',
  edit: 'ask',
}

async function renderExercise(id: ExerciseId, onPassed = vi.fn()) {
  const role = ROLE_OF[id]
  const exercise = EXERCISES[role].find((item) => item.id === id)!
  const view = render(<ExercisePage role={role} exercise={exercise} onPassed={onPassed} />)
  await waitFor(() => expect(listeners.get('pipeline:error')?.length).toBe(1))
  return { ...view, onPassed }
}

const box = () => screen.getByRole('textbox') as HTMLTextAreaElement
const line = () => screen.getByTestId('result-line')
const resultCard = () => screen.queryByTestId('result-card')
/** The instruction line above the top card. */
const instruction = () => document.querySelector('.flex.flex-col.gap-3 > p')

function paste(value: string) {
  fireEvent.change(box(), { target: { value } })
}

function setTargets(targets: string[], active = targets[0] ?? '') {
  useAppStore.getState().updateConfig({ translation: { targets, active_target: active } })
}

beforeEach(() => {
  useAppStore.setState(useAppStore.getInitialState())
  listeners.clear()
  vi.clearAllMocks()
  Object.defineProperty(window.navigator, 'platform', { value: 'MacIntel', configurable: true })
  vi.mocked(tauri.resumeHotkey).mockResolvedValue(undefined)
  const end = bindingFromHotkey('End')!
  const fnShift = bindingFromHotkey('Fn+LeftShift')!
  const fnSpace = bindingFromHotkey('Fn+Space')!
  const hotkeys = useAppStore.getState().config.hotkeys
  useAppStore.getState().updateConfig({
    hotkeys: {
      ...hotkeys,
      dictation: end,
      dictationBindings: [end],
      translate: fnShift,
      translateBindings: [fnShift],
      ask: fnSpace,
      askBindings: [fnSpace],
      dictationMode: 'toggle',
      switchLanguage: bindingFromHotkey('Shift'),
    },
  })
  setTargets(['en'])
})

afterEach(() => cleanup())

describe('Exercise page states (plan tutorial-one-page)', () => {
  it('goes Ready → Listening → Writing → Success, and shows success only after the paste landed', async () => {
    const { onPassed } = await renderExercise('correction')

    // Ready: instruction with inline key caps, the line to read, an empty focused box.
    expect(text(instruction())).toBe('Press End, read the line, press End again.')
    expect(instruction()!.querySelectorAll('kbd')).toHaveLength(2)
    expect(screen.getByText('Read this')).toBeInTheDocument()
    expect(screen.getByText("Let's have lunch at 1… oh no, let's do it at 2.")).toBeInTheDocument()
    expect(document.activeElement).toBe(box())
    expect(box()).toHaveAttribute('placeholder', 'Your text appears here')
    expect(line()).toHaveAttribute('data-view', 'ready')
    expect(text(line())).toBe('')

    emit('pipeline:voice_mode', 'dictate')
    expect(line()).toHaveAttribute('data-view', 'listening')
    expect(text(line())).toBe('Listening… press End again when you finish.')

    emit('stt:final', "Let's have lunch at 1 oh no let's do it at 2")
    emit('pipeline:state', 'transcribing')
    expect(text(line())).toBe('Munia is writing…')

    // The insert result arrives before the keystrokes reached the box: keep writing.
    const result = "Let's have lunch at 2."
    emit('pipeline:insert_result', { status: 'inserted', charsInserted: result.length })
    await sleep(250)
    expect(line()).toHaveAttribute('data-view', 'writing')
    expect(resultCard()).toBeNull()

    // Half of it typed: still writing.
    paste("Let's have lunch")
    await sleep(300)
    expect(line()).toHaveAttribute('data-view', 'writing')
    expect(onPassed).not.toHaveBeenCalled()

    // All of it: success once the box settled.
    paste(result)
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    const card = resultCard()!
    expect(within(card).getByText('Only your correction was kept.')).toBeInTheDocument()
    expect(card.querySelector('del')).not.toBeNull()
    expect(text(card)).toContain("Let's have lunch")
    expect(box()).toHaveClass('tutorial-box-done')
    expect(screen.queryByText('Read this')).toBeNull()
    expect(onPassed).toHaveBeenCalledTimes(1)
  })

  it('shows "Not quite" for a run that kept "at 1", and Try again starts afresh', async () => {
    const { onPassed } = await renderExercise('correction')

    emit('pipeline:voice_mode', 'dictate')
    emit('stt:final', 'lunch at 1')
    paste("Let's have lunch at 1.")
    emit('pipeline:insert_result', { status: 'inserted', charsInserted: 22 })

    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'miss'))
    expect(text(line())).toBe('Not quite what we expected.Try again')
    expect(onPassed).not.toHaveBeenCalled()

    fireEvent.click(within(line()).getByRole('button', { name: 'Try again' }))
    expect(box()).toHaveValue('')
    expect(line()).toHaveAttribute('data-view', 'ready')
    await waitFor(() => expect(listeners.get('stt:final')?.length).toBe(1))
  })

  it('shows "Didn\'t catch that" when there was no speech', async () => {
    await renderExercise('fillers')

    emit('pipeline:voice_mode', 'dictate')
    emit('pipeline:error', { code: 'stt_no_speech_detected' })
    expect(line()).toHaveAttribute('data-view', 'noSpeech')
    expect(text(line())).toBe("Didn't catch that.Try again")
  })

  it('shows a failed paste, a paste held for Copy, and pipeline errors', async () => {
    await renderExercise('fillers')

    emit('pipeline:voice_mode', 'dictate')
    emit('pipeline:insert_result', { status: 'failed', message: 'paste blocked' })
    expect(text(line())).toBe('That did not work (paste blocked).Try again')

    emit('pipeline:voice_mode', 'dictate')
    emit('pipeline:insert_result', { status: 'heldForCopy', charsInserted: 0 })
    expect(text(line())).toContain('The text was not pasted into the box')

    emit('pipeline:error', { code: 'stt_connection_failed' })
    expect(text(line())).toBe('That did not work (STT offline).Try again')
  })

  it('ignores runs of another mode, and goes back to Ready when a recording is cancelled', async () => {
    await renderExercise('correction')

    emit('pipeline:voice_mode', 'translate')
    expect(line()).toHaveAttribute('data-view', 'ready')

    emit('pipeline:voice_mode', 'dictate')
    expect(line()).toHaveAttribute('data-view', 'listening')
    emit('pipeline:state', 'idle')
    expect(line()).toHaveAttribute('data-view', 'ready')
  })

  it('uses hold wording when Settings chose hold-to-talk', async () => {
    const hotkeys = useAppStore.getState().config.hotkeys
    useAppStore.getState().updateConfig({ hotkeys: { ...hotkeys, dictationMode: 'hold' } })
    await renderExercise('fillers')

    expect(text(instruction())).toBe('Hold End, read the line, then let go.')
    emit('pipeline:voice_mode', 'dictate')
    expect(text(line())).toBe('Listening… let go of End when you finish.')
  })
})

describe('Translate exercises', () => {
  it('shows the modifier first and repeats the full Translate chord on Windows', async () => {
    Object.defineProperty(window.navigator, 'platform', { value: 'Win32', configurable: true })
    const { hotkeys } = useAppStore.getState().config
    const shiftEnd = bindingFromHotkey('Shift+End')!
    useAppStore.getState().updateConfig({
      hotkeys: { ...hotkeys, translate: shiftEnd, translateBindings: [shiftEnd] },
    })
    setTargets(['en', 'ja'])
    await renderExercise('speakTranslate')

    expect(text(instruction())).toBe('Press Shift + End, read the line, press Shift + End again.')
    expect(screen.queryByTestId('legend-switch')).not.toBeInTheDocument()
    startTranslation()
    expect(text(line())).toBe('Listening… press Shift + End again when you finish.')
  })

  it.each([
    ['End', 'Shift'],
    ['Shift', 'End'],
  ])('shows %s as the stop key for an ordered Windows Toggle', async (first, second) => {
    Object.defineProperty(window.navigator, 'platform', { value: 'Win32', configurable: true })
    const { hotkeys } = useAppStore.getState().config
    const binding = bindingFromHotkey('Shift+End', [first, second])!
    useAppStore.getState().updateConfig({
      hotkeys: {
        ...hotkeys,
        dictationMode: 'toggle',
        translate: binding,
        translateBindings: [binding],
      },
    })
    await renderExercise('speakTranslate')
    expect(text(screen.getByTestId('translate-legend'))).toBe(
      `${first} → ${second} Start·Shift Switch language·${first} Stop`,
    )
    startTranslation()
    expect(text(line())).toBe(`Listening… press ${first} to stop.`)
  })

  it('shows the Start · Switch language · Stop legend and a Cantonese line for English', async () => {
    const { onPassed } = await renderExercise('speakTranslate')

    const legend = screen.getByTestId('translate-legend')
    expect(text(legend)).toBe('Fn + Left Shift Start·Shift Switch language·Fn Stop')
    // The caps show symbols: ⇧ with a small L for Left Shift, a bare ⇧ for either Shift.
    const caps = Array.from(legend.querySelectorAll('kbd'))
    expect(caps.map((kbd) => kbd.getAttribute('title'))).toEqual([
      'Fn',
      'Left Shift',
      'Shift',
      'Fn',
    ])
    expect(caps[1].querySelector('.kbd-glyph')).toHaveTextContent('⇧')
    expect(caps[1].querySelector('.kbd-side')).toHaveTextContent('L')
    expect(caps[2].querySelector('.kbd-glyph')).toHaveTextContent('⇧')
    expect(caps[2].querySelector('.kbd-side')).toBeNull()
    // One language: switching is dimmed, with a tooltip.
    const switchItem = screen.getByTestId('legend-switch')
    expect(switchItem).toHaveClass('tutorial-legend-off')
    expect(switchItem).toHaveAttribute('title', 'Add a second language to switch')
    expect(
      screen.getByText('Say this in your own language, or anything you like'),
    ).toBeInTheDocument()
    expect(screen.getByText('早晨，我哋聽日下晝可唔可以見面？')).toBeInTheDocument()

    startTranslation()
    expect(text(line())).toBe('Listening… press Fn to stop.')

    const result = 'Good morning, can we meet tomorrow afternoon?'
    finishTranslation({
      kind: 'translate_insert',
      source: '早晨，我哋聽日下晝可唔可以見面？',
      text: result,
      target: 'en',
    })
    paste(result)
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    expect(
      within(resultCard()!).getByText('Result for English. Check the wording.'),
    ).toBeInTheDocument()
    expect(text(resultCard())).toContain('早晨，我哋聽日下晝可唔可以見面？→Good morning')
    expect(onPassed).toHaveBeenCalledTimes(1)
  })

  it('uses the active Japanese target after English and names the Switch key while listening', async () => {
    setTargets(['en', 'ja'], 'ja')
    const { onPassed } = await renderExercise('speakTranslate')

    expect(screen.getByText('Good morning, can we meet tomorrow afternoon?')).toBeInTheDocument()
    expect(screen.getByTestId('legend-switch')).not.toHaveClass('tutorial-legend-off')
    startTranslation()
    expect(text(line())).toBe('Listening… press Fn to stop, Shift to switch language.')
    const translated = '明日の午後に会えますか？'
    finishTranslation({
      kind: 'translate_insert',
      source: 'Can we meet tomorrow afternoon?',
      text: translated,
      target: 'ja',
    })
    paste(translated)
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    expect(
      within(resultCard()!).getByText('Result for 日本語. Check the wording.'),
    ).toBeInTheDocument()
    expect(onPassed).toHaveBeenCalledOnce()
  })

  it('shows the actual spoken source for the default Cantonese target', async () => {
    setTargets(['zh-Hant-HK'])
    const { onPassed } = await renderExercise('speakTranslate')
    const sample = 'Good morning, can we meet tomorrow afternoon?'
    expect(screen.getByText(sample)).toBeInTheDocument()
    const source = 'I will send the file at noon.'
    const translated = '我晏晝十二點會寄份檔案畀你。'

    startTranslation(2)
    emit('pipeline:state', 'transcribing')
    finishTranslation({ kind: 'translate_insert', source, text: translated, target: 'zh-Hant-HK' })
    paste(translated)
    expect(line()).toHaveAttribute('data-view', 'writing')
    expect(onPassed).not.toHaveBeenCalled()

    finishTranslation(
      { kind: 'translate_insert', source, text: translated, target: 'zh-Hant-HK' },
      2,
    )
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    expect(resultCard()?.querySelector('del')).toHaveTextContent(source)
    expect(resultCard()).not.toHaveTextContent(sample)
    expect(onPassed).toHaveBeenCalledOnce()
  })

  it('does not complete on a generic paste or show the demo as recognized speech', async () => {
    const { onPassed } = await renderExercise('speakTranslate')
    vi.useFakeTimers()
    try {
      startTranslation()
      emit('pipeline:state', 'transcribing')
      const text = 'Qwen ASR 1.7B HK Cantonese'
      paste(text)
      emit('pipeline:insert_result', { status: 'inserted', charsInserted: text.length })
      emit('pipeline:state', 'idle')
      await act(() => vi.advanceTimersByTimeAsync(CANCELLED_AFTER_MS))
      await act(() => vi.runOnlyPendingTimersAsync())
      expect(line()).toHaveAttribute('data-view', 'miss')
      expect(line()).toHaveTextContent('Couldn’t confirm the translation.')
      expect(resultCard()).toBeNull()
      expect(onPassed).not.toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  })

  it('dims Switch language when the key is off', async () => {
    setTargets(['ja', 'en'], 'ja')
    const hotkeys = useAppStore.getState().config.hotkeys
    useAppStore.getState().updateConfig({ hotkeys: { ...hotkeys, switchLanguage: null } })
    await renderExercise('speakTranslate')

    const switchItem = screen.getByTestId('legend-switch')
    expect(switchItem).toHaveClass('tutorial-legend-off')
    expect(switchItem).toHaveAttribute('title', 'Set a Switch language key in Settings')
    expect(text(switchItem)).toBe('— Switch language')
  })

  it('waits for the capsule to apply a selection translation', async () => {
    const { onPassed } = await renderExercise('selectionTranslate')

    const block = screen.getByRole('textbox', { name: 'Text to select' }) as HTMLTextAreaElement
    expect(block).toHaveClass('tutorial-box-block')
    expect(block).toHaveValue('今天下午三点开会')
    expect(document.activeElement).toBe(block)
    expect(block.selectionStart).toBe(0)
    expect(block.selectionEnd).toBe('今天下午三点开会'.length)
    expect(text(line())).toBe('The text above is highlighted for you.')
    expect(screen.getByText('What happens')).toBeInTheDocument()
    expect(
      screen.getByText(
        'Review the translation, then choose Apply to replace the highlighted text.',
      ),
    ).toBeInTheDocument()
    expect(text(screen.getByTestId('legend-switch'))).toContain('Switch language')
    startTranslation()
    const result = 'The meeting is at three this afternoon.'
    emit('pipeline:state', 'polishing')
    emit('onboarding:translation_preview_ready', 1)
    emit('pipeline:state', 'idle')
    expect(block).toHaveValue('今天下午三点开会')
    expect(onPassed).not.toHaveBeenCalled()
    expect(screen.queryByRole('button', { name: 'Apply' })).toBeNull()
    expect(line()).toHaveAttribute('hidden')
    finishTranslation({
      kind: 'translate_selection',
      source: '今天下午三点开会',
      text: result,
      target: 'en',
    })
    expect(block).toHaveValue(result)
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    expect(
      within(resultCard()!).getByText('Result for English. Check the wording.'),
    ).toBeInTheDocument()
    expect(text(resultCard())).toContain('今天下午三点开会→The meeting')
    expect(onPassed).toHaveBeenCalledTimes(1)
  })

  it('leaves a changed practice selection untouched when the capsule applies', async () => {
    const { onPassed } = await renderExercise('selectionTranslate')
    const block = box()
    const source = block.value
    startTranslation()
    emit('pipeline:state', 'polishing')
    emit('onboarding:translation_preview_ready', 1)
    block.setSelectionRange(1, source.length)
    finishTranslation({
      kind: 'translate_selection',
      source,
      target: 'en',
      text: 'The meeting starts at three.',
    })
    expect(block).toHaveValue(source)
    expect(line()).toHaveTextContent(
      'Selection changed or unavailable. Select the text and try again.',
    )
    expect(onPassed).not.toHaveBeenCalled()
  })

  it('pre-fills English for another first language, and fails an untranslated block', async () => {
    setTargets(['ja'])
    await renderExercise('selectionTranslate')

    expect(box()).toHaveValue('The meeting starts at three this afternoon.')
    startTranslation()
    emit('onboarding:translation_preview_ready', 1)
    const same = 'The meeting starts at 3 this afternoon.'
    finishTranslation({
      kind: 'translate_selection',
      source: 'The meeting starts at three this afternoon.',
      text: same,
      target: 'ja',
    })
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'miss'))
  })
})

describe('Ask exercises', () => {
  it('asks a question with no box; the answer opens in the Ask window', async () => {
    const { onPassed } = await renderExercise('question')

    expect(screen.queryByRole('textbox')).toBeNull()
    expect(text(instruction())).toBe('Press Fn + Space, read the line, press Fn + Space again.')
    emit('pipeline:state', 'ask_recording')
    expect(text(line())).toBe('Listening… press Fn + Space again when you finish.')
    emit('ask:final', 'What is fifteen percent of two hundred forty?')
    emit('pipeline:state', 'ask_thinking')
    expect(text(line())).toBe('Thinking…')
    emit('ask:result', {
      question: 'What is 15% of 240?',
      answer: '15% of 240 is 36.',
      output: 'popupAnswer',
    })

    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    expect(within(resultCard()!).getByText('Answered in the Ask window.')).toBeInTheDocument()
    expect(text(resultCard())).toContain('What is 15% of 240?→15% of 240 is 36.')
    expect(onPassed).toHaveBeenCalledTimes(1)
  })

  it('preserves the original until Apply and only passes the current reviewed edit', async () => {
    const { onPassed } = await renderExercise('edit')
    const source = box().value
    const replacement = 'Did you get a chance to look at my draft? No rush.'
    const review = { sessionId: 42, kind: 'ask_edit', source, text: replacement }
    box().setSelectionRange(0, source.length)

    emit('onboarding:ask_edit_started', 42)
    emit('pipeline:state', 'ask_recording')
    emit('ask:final', 'Make this shorter.')
    emit('pipeline:state', 'ask_thinking')
    emit('onboarding:ask_edit_preview_ready', 42)
    emit('pipeline:state', 'idle')
    emit('onboarding:ask_edit_result', { ...review, sessionId: 41 })
    expect(box()).toHaveValue(source)
    expect(onPassed).not.toHaveBeenCalled()
    expect(
      screen.getByText('Review the shorter version in the capsule, then choose Apply.'),
    ).toBeInTheDocument()

    emit('onboarding:ask_edit_result', review)
    await waitFor(() => expect(line()).toHaveAttribute('data-view', 'success'))
    expect(box()).toHaveValue(replacement)
    expect(invoke).toHaveBeenCalledWith('confirm_tutorial_selection_replacement', {
      id: 42,
      applied: true,
    })
    expect(resultCard()).toHaveTextContent(source)
    expect(onPassed).toHaveBeenCalledTimes(1)
  })

  it('cancels without replacing the original and rejects a changed selection on Apply', async () => {
    const { onPassed } = await renderExercise('edit')
    const source = box().value
    box().setSelectionRange(0, source.length)
    emit('onboarding:ask_edit_started', 42)
    emit('onboarding:ask_edit_preview_ready', 42)
    emit('onboarding:ask_edit_cancelled', 42)
    expect(box()).toHaveValue(source)

    emit('onboarding:ask_edit_started', 43)
    emit('onboarding:ask_edit_preview_ready', 43)
    box().setSelectionRange(1, source.length)
    emit('onboarding:ask_edit_result', {
      sessionId: 43,
      kind: 'ask_edit',
      source,
      text: 'Seen my draft?',
    })
    expect(box()).toHaveValue(source)
    expect(invoke).toHaveBeenCalledWith('confirm_tutorial_selection_replacement', {
      id: 43,
      applied: false,
    })
    expect(onPassed).not.toHaveBeenCalled()
  })
})

it('tracks only the current capsule review and closes it when the exercise unmounts', async () => {
  const page = await renderExercise('selectionTranslate')
  startTranslation(42)
  emit('pipeline:state', 'polishing')
  emit('onboarding:translation_preview_ready', 41)
  expect(line()).not.toHaveAttribute('hidden')
  emit('onboarding:translation_preview_ready', 42)
  expect(line()).toHaveAttribute('hidden')
  expect(page.onPassed).not.toHaveBeenCalled()
  page.unmount()
  expect(invoke).toHaveBeenCalledWith('resolve_translation_preview', { id: 42, apply: false })
  await renderExercise('selectionTranslate')
  emit('onboarding:translation_preview_ready', 42)
  expect(line()).not.toHaveAttribute('hidden')
})

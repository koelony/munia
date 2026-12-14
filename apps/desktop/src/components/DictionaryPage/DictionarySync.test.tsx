import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { translate } from '../../test-utils/i18nMock'
import { useAppStore } from '../../stores/appStore'
import { DictionarySync, DictionarySyncProvider } from './DictionarySync'

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: translate, i18n: { language: 'en' } }),
}))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllEnvs()
  vi.resetAllMocks()
  localStorage.clear()
  useAppStore.setState(useAppStore.getInitialState())
})
function setup(enabled = true, signedIn = true) {
  vi.stubEnv('MUNIA_CLOUD_INTEGRATION', String(enabled))
  if (signedIn) localStorage.setItem('account-user', 'fixture')
  useAppStore.setState({
    platformCapabilities: { ...useAppStore.getState().platformCapabilities!, accountDev: true },
  })
  return render(
    <DictionarySyncProvider open={true}>
      <DictionarySync />
    </DictionarySyncProvider>,
  )
}
const actions = () =>
  vi.mocked(invoke).mock.calls.map(([, arg]) => (arg as { action: string }).action)
const on = { state: 'on', last: Math.floor(Date.now() / 1000) }
it('makes no account or sync calls in a local build', () => {
  const { container } = setup(false)
  for (const event of ['online', 'dictionary-edited', 'focus'])
    window.dispatchEvent(new Event(event))
  expect(container).toBeEmptyDOMElement()
  expect(invoke).not.toHaveBeenCalled()
})
it('only offers sign-in while signed out', () => {
  setup(true, false)
  expect(screen.getByText('Sign in')).toBeVisible()
  expect(screen.queryByRole('switch')).toBeNull()
  expect(invoke).not.toHaveBeenCalled()
})
it('checks local state only until enabled and confirms the number being replaced', async () => {
  vi.mocked(invoke)
    .mockResolvedValueOnce({ state: 'off' })
    .mockResolvedValueOnce({ state: 'choice', local: 4 })
    .mockResolvedValueOnce(on)
  setup()
  fireEvent.click(await screen.findByRole('switch'))
  expect(await screen.findByText(/replace all entries.*4/)).toBeVisible()
  expect(actions()).toEqual(['state', 'enable'])
  fireEvent.click(screen.getByText('Use the account’s dictionary'))
  expect(await screen.findByText('Synced just now')).toBeVisible()
  expect(invoke).toHaveBeenLastCalledWith(
    'dictionary_sync',
    expect.objectContaining({ confirmed: 4, action: 'replace' }),
  )
})
it('debounces edits, throttles focus, refreshes after reconnect and stops after expiry', async () => {
  vi.useFakeTimers()
  vi.mocked(invoke).mockResolvedValue(on)
  await act(async () => {
    setup()
  })
  const send = async (event: string) =>
    act(async () => {
      window.dispatchEvent(new Event(event))
    })
  const advance = async (ms: number) =>
    act(async () => {
      await vi.advanceTimersByTimeAsync(ms)
    })
  await send('focus')
  await send('dictionary-edited')
  await advance(1800)
  await send('dictionary-edited')
  await advance(1999)
  expect(actions()).toEqual(['state', 'sync'])
  await advance(1)
  await advance(300000)
  expect(actions()).toEqual(['state', 'sync', 'sync'])
  await send('focus')
  await send('online')
  await send('dictionary-open')
  expect(actions()).toHaveLength(6)
  await act(async () => {
    useAppStore.setState({ accountWarning: 'Sign in again' })
  })
  await send('online')
  await send('dictionary-edited')
  await advance(3000)
  expect(actions().slice(6)).toEqual(['off'])
  expect(screen.getByText('Sign in')).toBeVisible()
})
it('requires confirmation again instead of replaying DeleteAll on reconnect', async () => {
  vi.mocked(invoke).mockImplementation(async (_, arg) => {
    if ((arg as { action: string }).action === 'delete') throw 'waiting'
    return on
  })
  setup()
  fireEvent.click(await screen.findByText('Delete from account'))
  expect(actions()).toEqual(['state', 'sync'])
  fireEvent.click(screen.getByText('Delete from account'))
  await waitFor(() => expect(screen.getByText('Try again')).toBeVisible())
  fireEvent.click(screen.getByText('Try again'))
  expect(screen.getByText(/Delete the account copy/)).toBeVisible()
  await act(async () => {
    window.dispatchEvent(new Event('online'))
  })
  expect(actions().filter((a) => a === 'delete')).toHaveLength(1)
})

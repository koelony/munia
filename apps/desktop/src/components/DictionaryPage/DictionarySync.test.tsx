import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { translate } from '../../test-utils/i18nMock'
import { useAppStore } from '../../stores/appStore'
import { DictionarySync, DictionarySyncProvider } from './DictionarySync'
import { CloudDictionaryContext, cloudEdited } from './dictionaryBook'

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
      <CloudDictionaryContext.Consumer>
        {(cloud) => cloud && <button onClick={() => cloudEdited(cloud)}>Cloud edit</button>}
      </CloudDictionaryContext.Consumer>
    </DictionarySyncProvider>,
  )
}
const actions = () =>
  vi.mocked(invoke).mock.calls.map(([, arg]) => (arg as { action: string }).action)
const on = { state: 'on', scope: 'test-scope', last: Math.floor(Date.now() / 1000) }
it('keeps pending edits after a remote reset out of automatic refresh', async () => {
  vi.mocked(invoke).mockImplementation(async (_, args) =>
    (args as { action: string }).action === 'restore' ? on : { ...on, recoverable: true },
  )
  setup()
  const restore = await screen.findByRole('button', { name: 'Restore pending cloud edits' })
  await waitFor(() => expect(restore).toBeEnabled())
  expect(actions()).toEqual(['state', 'sync'])
  fireEvent.click(restore)
  await waitFor(() => expect(restore).not.toBeInTheDocument())
  expect(actions()).toEqual(['state', 'sync', 'restore'])
})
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
it('enables only on request, without combining, replacing or sending counts', async () => {
  vi.mocked(invoke)
    .mockResolvedValueOnce({ state: 'off', enabled: true, scope: '' })
    .mockResolvedValueOnce(on)
    .mockResolvedValueOnce({ state: 'off' })
  setup()
  const toggle = await screen.findByRole('switch', { name: 'Use cloud dictionary' })
  expect(toggle).not.toBeChecked()
  expect(actions()).toEqual(['state'])
  fireEvent.click(toggle)
  expect(await screen.findByText('Synced just now')).toBeVisible()
  expect(toggle).toBeChecked()
  expect(invoke).toHaveBeenLastCalledWith('dictionary_sync', {
    action: 'enable',
    username: 'fixture',
    api: expect.any(String),
  })
  fireEvent.click(toggle)
  await waitFor(() => expect(toggle).not.toBeChecked())
  expect(screen.queryByText('Refresh')).toBeNull()
  expect(actions()).toEqual(['state', 'enable', 'off'])
})
it('does not activate without a scope even if the old enabled flag is set', async () => {
  vi.mocked(invoke).mockResolvedValue({ state: 'on', enabled: true, scope: '' })
  setup()
  expect(await screen.findByRole('switch')).not.toBeChecked()
  expect(screen.queryByText('Cloud edit')).toBeNull()
  expect(screen.queryByText('Refresh')).toBeNull()
  expect(actions()).toEqual(['state'])
})
it('uses the cached scope while the initial sync is pending, offline or rejected', async () => {
  let reject!: (reason: string) => void
  vi.mocked(invoke)
    .mockResolvedValueOnce(on)
    .mockReturnValueOnce(
      new Promise((_, fail) => {
        reject = fail
      }),
    )
    .mockResolvedValueOnce({ ...on, state: 'rejected' })
    .mockResolvedValueOnce({ state: 'reset', scope: '' })
  setup()
  const refresh = await screen.findByText('Refresh')
  expect(refresh).toBeDisabled()
  expect(screen.getByText('Cloud edit')).toBeVisible()
  expect(screen.getByRole('switch')).toBeChecked()
  fireEvent.click(refresh)
  expect(actions()).toEqual(['state', 'sync'])
  await act(async () => reject('waiting'))
  expect(screen.getByText('Waiting for a connection')).toBeVisible()
  expect(refresh).toBeEnabled()
  fireEvent.click(refresh)
  expect(await screen.findByText(/Some entries couldn’t sync/)).toBeVisible()
  expect(screen.getByRole('switch')).toBeChecked()
  fireEvent.click(refresh)
  expect(await screen.findByText(/cloud dictionary was deleted/)).toBeVisible()
  expect(screen.getByRole('switch')).not.toBeChecked()
  expect(screen.queryByText('Cloud edit')).toBeNull()
  expect(actions()).toEqual(['state', 'sync', 'sync', 'sync'])
})
it('recovers a saved scope after enable fails and retries sync on reconnect', async () => {
  vi.mocked(invoke)
    .mockResolvedValueOnce({ state: 'off' })
    .mockRejectedValueOnce('waiting')
    .mockResolvedValueOnce(on)
    .mockResolvedValueOnce(on)
  setup()
  fireEvent.click(await screen.findByRole('switch'))
  expect(await screen.findByText('Waiting for a connection')).toBeVisible()
  expect(screen.getByRole('switch')).toBeChecked()
  await act(async () => {
    window.dispatchEvent(new Event('online'))
  })
  expect(actions()).toEqual(['state', 'enable', 'state', 'sync'])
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
  await advance(2000)
  fireEvent.click(screen.getByText('Cloud edit'))
  await advance(1800)
  fireEvent.click(screen.getByText('Cloud edit'))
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
  await screen.findByText('Synced just now')
  fireEvent.click(screen.getByText('Delete from account'))
  expect(actions()).toEqual(['state', 'sync'])
  fireEvent.click(screen.getByText('Delete from account'))
  await waitFor(() => expect(screen.getByText('Try again')).toBeVisible())
  fireEvent.click(screen.getByText('Try again'))
  expect(screen.getByText(/Delete the cloud dictionary/)).toBeVisible()
  await act(async () => {
    window.dispatchEvent(new Event('online'))
  })
  expect(actions().filter((a) => a === 'delete')).toHaveLength(1)
})

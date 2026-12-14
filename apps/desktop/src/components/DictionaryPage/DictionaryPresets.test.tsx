import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { translate } from '../../test-utils/i18nMock'
import { DictionaryPresets } from './DictionaryPresets'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
afterEach(cleanup)
it('offers an editable copy without permitting changes to the catalogue', async () => {
  const sets = [{ id: 'hk-mtr', name: '', ready: true, enabled: false }]
  vi.mocked(invoke).mockImplementation(async (cmd, args) => {
    if (cmd === 'dictionary_presets') return [...sets]
    if (cmd === 'edit_dictionary_preset') {
      sets.unshift({ id: 'copy', name: 'Train', ready: false, enabled: true })
      return 'copy'
    }
    if (cmd === 'get_dictionary' && (args as { preset?: string })?.preset)
      return [{ id: 1, word: '鰂魚涌' }]
    return []
  })
  render(<DictionaryPresets />)
  await screen.findByRole('option', { name: 'Hong Kong MTR stations' })
  const selector = screen.getByRole('combobox')
  fireEvent.change(selector, { target: { value: 'hk-mtr' } })
  expect(await screen.findByText('鰂魚涌')).toBeVisible()
  expect(screen.queryByPlaceholderText('Word')).toBeNull()
  expect(screen.queryByTitle('Delete preset')).toBeNull()
  fireEvent.click(screen.getByText('Make a copy'))
  fireEvent.change(screen.getByPlaceholderText('Preset name'), { target: { value: 'Train' } })
  fireEvent.click(screen.getByText('Save'))
  await waitFor(() => expect(selector).toHaveValue('copy'))
  expect(screen.getByTitle('Delete preset')).toBeVisible()
  expect(invoke).toHaveBeenCalledWith('edit_dictionary_preset', {
    edit: { kind: 'create', name: 'Train', copy: 'hk-mtr' },
  })
})

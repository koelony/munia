import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { invoke } from '@tauri-apps/api/core'
import { afterEach, expect, it, vi } from 'vitest'
import { translate } from '../../test-utils/i18nMock'
import { DictionaryPresets } from './DictionaryPresets'

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: translate }) }))
vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
afterEach(cleanup)

it('manages Personal and user presets without showing ready-made presets', async () => {
  const sets = [
    { id: 'work', name: 'Work terms', ready: false, enabled: true },
    // Even if a legacy payload includes a ready-made preset, the UI excludes it.
    { id: 'hk-mtr', name: '', ready: true, enabled: false },
  ]
  vi.mocked(invoke).mockImplementation(async (cmd, args) => {
    if (cmd === 'dictionary_presets') return [...sets]
    if (cmd === 'edit_dictionary_preset') {
      const edit = (
        args as { edit: { kind: string; id?: string; name?: string; enabled?: boolean } }
      ).edit
      if (edit.kind === 'create') {
        sets.push({ id: 'project', name: edit.name!, ready: false, enabled: true })
        return 'project'
      }
      if (edit.kind === 'rename') {
        const target = sets.find((s) => s.id === edit.id)
        if (target) target.name = edit.name!
        return edit.id
      }
      if (edit.kind === 'enable') {
        const target = sets.find((s) => s.id === edit.id)
        if (target) target.enabled = edit.enabled!
        return edit.id
      }
      if (edit.kind === 'delete') {
        const index = sets.findIndex((s) => s.id === edit.id)
        if (index >= 0) sets.splice(index, 1)
        return ''
      }
    }
    if (cmd === 'get_dictionary' && (args as { preset?: string })?.preset === 'work')
      return [{ id: 1, word: 'OpenTofu' }]
    return []
  })

  render(<DictionaryPresets />)
  await screen.findByRole('option', { name: 'Work terms' })
  expect(screen.getByRole('option', { name: 'Personal' })).toBeInTheDocument()
  expect(screen.queryByRole('option', { name: 'Hong Kong MTR stations' })).toBeNull()
  expect(screen.queryByText('Ready-made presets')).toBeNull()
  expect(screen.queryByText('Make a copy')).toBeNull()

  const selector = screen.getByRole('combobox')
  fireEvent.change(selector, { target: { value: 'work' } })
  expect(await screen.findByText('OpenTofu')).toBeVisible()
  expect(screen.getByPlaceholderText('Word')).toBeVisible()
  expect(screen.getByTitle('Rename preset')).toBeVisible()
  expect(screen.getByTitle('Delete preset')).toBeVisible()

  fireEvent.click(screen.getByText('New preset'))
  fireEvent.change(screen.getByPlaceholderText('Preset name'), { target: { value: 'Project' } })
  fireEvent.click(screen.getByText('Save'))
  await waitFor(() => expect(selector).toHaveValue('project'))
  expect(invoke).toHaveBeenCalledWith('edit_dictionary_preset', {
    edit: { kind: 'create', name: 'Project' },
  })

  fireEvent.click(screen.getByTitle('Rename preset'))
  fireEvent.change(screen.getByPlaceholderText('Preset name'), { target: { value: 'Project X' } })
  fireEvent.click(screen.getByText('Save'))
  await screen.findByRole('option', { name: 'Project X' })

  fireEvent.click(screen.getByTitle('Delete preset'))
  fireEvent.click(screen.getByText('Delete preset'))
  await waitFor(() => expect(selector).toHaveValue(''))
  expect(screen.queryByRole('option', { name: 'Project X' })).toBeNull()
})

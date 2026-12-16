import { createContext } from 'react'
import type { CloudDictionary } from '../../lib/tauri'

// The object is stable for one activation only, even if a later session gets the same token.
export const CloudDictionaryContext = createContext<CloudDictionary | undefined>(undefined)

export function cloudEdited(cloud: CloudDictionary | undefined) {
  if (cloud) window.dispatchEvent(new CustomEvent('dictionary-edited', { detail: cloud }))
}

export function dictionaryUpdated(cloud: CloudDictionary | undefined) {
  window.dispatchEvent(new CustomEvent('dictionary-updated', { detail: cloud }))
}

export function onDictionaryUpdate(cloud: CloudDictionary | undefined, load: () => void) {
  const reload = (event: Event) => {
    if (((event as CustomEvent).detail ?? undefined) === cloud) load()
  }
  window.addEventListener('dictionary-updated', reload)
  return () => window.removeEventListener('dictionary-updated', reload)
}

/** The Vite build mode is selected by the same Tauri configuration as the Cargo feature. */
export function cloudIntegrationEnabled(): boolean {
  return import.meta.env.MUNIA_CLOUD_INTEGRATION === 'true'
}

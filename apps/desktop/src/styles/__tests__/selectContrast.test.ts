import { describe, expect, it } from 'vitest'
import css from '../globals.css?raw'

function ruleBody(selectorPattern: RegExp): string {
  const match = css.match(selectorPattern)
  expect(match, `missing CSS rule matching ${selectorPattern}`).not.toBeNull()
  return match![1]
}

describe('dark mode select contrast & Windows backdrop CSS tokens', () => {
  it('propagates light and dark color-scheme onto html and select controls', () => {
    expect(css).toMatch(/html\s*\{\s*color-scheme:\s*light;\s*\}/)
    expect(css).toMatch(/html\.dark\s*\{\s*color-scheme:\s*dark;\s*\}/)
    expect(css).toMatch(/\.dark select\s*\{\s*color-scheme:\s*dark;\s*\}/)
  })

  it('uses an opaque dark surface and light ink for dark selects on Windows only', () => {
    const darkBody = ruleBody(/\.dark \.popup,\s*\.dark select\.field\s*\{([^}]*)\}/)
    expect(darkBody).toContain('color-scheme: dark')
    expect(darkBody).not.toContain('background-color')

    // macOS keeps the translucent fill over its window glass.
    const macPopup = ruleBody(/\n {2}\.dark \.popup\s*\{([^}]*)\}/)
    expect(macPopup).toContain('background-color: var(--color-bg-tertiary)')

    const windowsBody = ruleBody(
      /html\.dark\[data-windows-backdrop\] \.popup,\s*html\.dark\[data-windows-backdrop\] select\.field\s*\{([^}]*)\}/,
    )
    expect(windowsBody).toContain('background-color: var(--koel-surface-2)')
    expect(windowsBody).toContain('color: var(--koel-ink)')
    expect(windowsBody).not.toContain('--color-bg-tertiary')

    const windowsOptions = ruleBody(
      /html\.dark\[data-windows-backdrop\] :is\(select option, select optgroup\)\s*\{([^}]*)\}/,
    )
    expect(windowsOptions).toContain('background-color: var(--koel-surface)')
    expect(windowsOptions).toContain('color: var(--koel-ink)')
  })

  it('explicitly styles <option> and <optgroup> backgrounds and text in light and dark modes', () => {
    const lightOptions = ruleBody(/select option,\s*select optgroup\s*\{([^}]*)\}/)
    expect(lightOptions).toMatch(/background-color:\s*#ffffff/)
    expect(lightOptions).toMatch(/color:\s*#1d1d1f/)

    const darkOptions = ruleBody(/\.dark select option,\s*\.dark select optgroup\s*\{([^}]*)\}/)
    expect(darkOptions).toMatch(/background-color:\s*#1c2434/)
    expect(darkOptions).toMatch(/color:\s*#f1f6ff/)
  })

  it('keeps the light Windows backdrop treatments scoped to light mode', () => {
    const solidLight = ruleBody(/html:not\(\.dark\)\[data-windows-backdrop='solid'\]\s*\{([^}]*)\}/)
    expect(solidLight).toMatch(/--color-glass:\s*#[0-9a-fA-F]{6}/)
    expect(solidLight).toMatch(/--color-content:\s*#[0-9a-fA-F]{6}/)
    expect(css).toContain("html:not(.dark)[data-windows-backdrop='mica']")
  })

  it('uses shared dark Warm Slate, with opaque surfaces for the fallback and reduced transparency', () => {
    const solidDark = ruleBody(/html\.dark\[data-windows-backdrop='solid'\]\s*\{([^}]*)\}/)
    const reducedMica = ruleBody(
      /@media \(prefers-reduced-transparency: reduce\)\s*\{\s*html\.dark\[data-windows-backdrop='mica'\]\s*\{([^}]*)\}/,
    )
    expect(css.match(/html\.dark\[data-windows-backdrop='mica'\]/g)).toHaveLength(1)
    expect(css).toContain('--color-glass: var(--koel-panel)')
    expect(css).toContain('--color-content: var(--koel-sheet)')
    for (const opaque of [solidDark, reducedMica]) {
      expect(opaque).toContain('--color-glass: var(--koel-surface)')
      expect(opaque).toContain('--color-content: var(--koel-paper)')
    }
  })
})

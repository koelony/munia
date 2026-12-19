import { readFileSync } from 'node:fs'
import ts from 'typescript'
import { parser } from '@lezer/rust'
import { describe, expect, it } from 'vitest'

const read = (path) => readFileSync(path, 'utf8')
// Include commands from every feature. A cfg attribute can itself contain commas
// and a closing bracket, so strip it before splitting the handler list.
const registry = read('src-tauri/src/lib.rs')
  .replace(/#\[cfg\([^\]]*\)\]/g, '')
  .match(/tauri::generate_handler!\[([^\]]+)\]/s)[1]
const registered = new Set(registry.split(',').map((path) => path.trim().split('::').at(-1)))

// Tauri supplies runtime handles and managed State. All other arguments are
// serialized at the top level of the invoke body, with camelCase keys.
const signatures = new Map()
for (const path of ts.sys.readDirectory('src-tauri/src', ['.rs'])) {
  const source = read(path)
  if (!source.includes('#[tauri::command')) continue
  const text = (node) => source.slice(node.from, node.to)
  parser.parse(source).iterate({
    enter(ref) {
      if (ref.name !== 'AttributeItem') return
      const item = ref.node
      const attrs = item.getChildren('Attribute')
      if (!attrs.some((attr) => text(attr) === '#[tauri::command]')) return
      const fn = item.getChild('FunctionItem')
      if (!fn) throw new Error('Unrecognized Tauri command in ' + path)
      const keys = []
      for (const param of fn.getChild('ParamList').getChildren('Parameter')) {
        const type = text(param.lastChild).split('<')[0].split('::').at(-1)
        if (['State', 'AppHandle', 'WebviewWindow', 'Window'].includes(type)) continue
        const key = text(param.getChild('BoundIdentifier'))
        keys.push(key.replace(/_([a-z])/g, (_, letter) => letter.toUpperCase()))
      }
      signatures.set(text(fn.getChild('BoundIdentifier')), keys.sort())
      return false
    },
  })
}

const calls = []
for (const path of ts.sys.readDirectory(
  'src',
  ['.ts', '.tsx'],
  ['**/__tests__/**', '**/*.test.*'],
)) {
  const source = ts.createSourceFile(path, read(path), ts.ScriptTarget.Latest, true)
  function visit(node) {
    if (ts.isCallExpression(node) && node.expression.getText(source) === 'invoke') {
      const [name, body] = node.arguments
      if (!ts.isStringLiteral(name)) throw new Error('Expected a literal invoke name in ' + path)
      if (!name.text.startsWith('plugin:')) {
        if (body && !ts.isObjectLiteralExpression(body))
          throw new Error('Expected a literal payload for ' + name.text)
        const keys = body?.properties.map((property) => property.name.getText(source)) ?? []
        calls.push([name.text, path, keys.sort()])
      }
    }
    ts.forEachChild(node, visit)
  }
  visit(source)
}

describe('desktop IPC', () => {
  it('discovers the native bridge', () => {
    expect(calls.some(([name]) => name === 'get_config')).toBe(true)
  })
  it.each(calls)('%s in %s matches the registered Rust command', (name, _path, keys) => {
    expect(registered.has(name)).toBe(true)
    expect(keys).toEqual(signatures.get(name))
  })
})

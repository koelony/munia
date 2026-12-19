const assert = require('node:assert/strict')
const { test } = require('node:test')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const { createRequire } = require('node:module')
const Ajv = createRequire(join(__dirname, '../../apps/desktop/package.json'))('ajv')
const validate = new Ajv().compile(require('./schema.json'))

for (const slug of ['hk-places', 'hk-mtr', 'tech-terms']) {
  test(slug, () => {
    const data = JSON.parse(readFileSync(join(__dirname, slug + '.json'), 'utf8'))
    assert.ok(validate(data), JSON.stringify(validate.errors))
    assert.equal(data.slug, slug)
    const seen = new Set()
    for (const word of data.words) {
      assert.equal(word, word.normalize().trim())
      assert.doesNotMatch(word, /[\p{Cc}\p{Bidi_Control}]/u)
      const key = word.normalize('NFKC').toLowerCase()
      assert.ok(!seen.has(key), 'duplicate spelling')
      seen.add(key)
    }
    assert.ok(data.sources.some(source => source.includes('https://')))
  })
}

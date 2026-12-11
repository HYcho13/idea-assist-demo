import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { suggestNames } from '../src/demo/domain.js'

const idea = { used_words: ['감자', '캠핑', '노을'] }

test('every name tone returns four unique candidates and regeneration changes their order', () => {
  for (const tone of ['base', 'cute', 'hip', 'premium']) {
    const first = suggestNames(idea, tone, 0)
    const second = suggestNames(idea, tone, 1)
    assert.equal(first.length, 4)
    assert.equal(new Set(first).size, 4)
    assert.notDeepEqual(second, first)
  }
})

test('result screen exposes tone selection, generation, selection and regeneration', () => {
  const app = readFileSync(new URL('../src/demo-main.jsx', import.meta.url), 'utf8')
  const result = app.slice(app.indexOf("{screen === 'result' &&"), app.indexOf("{screen === 'elaborate' &&"))
  assert.match(result, /이름 만들기/)
  assert.match(result, /담백하게.*귀엽게.*힙하게.*고급스럽게/)
  assert.match(result, /createNames\(generatedNames\.length > 0\)/)
  assert.match(result, /chooseName\(candidate\)/)
  assert.match(result, /다른 이름 다시 만들기/)
})
